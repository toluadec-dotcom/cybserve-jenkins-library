// The one pipeline every service uses. A service's Jenkinsfile is a few lines of settings;
// the stages, the security gates and the release rules live here and are reviewed once.
//
// Flow: secrets scan -> code, dependency and config scans -> tests -> build image ->
//       image scan + SBOM -> sign -> deploy to dev (GitOps) -> k6 performance gate ->
//       approval -> verify signature -> promote the same digest to prod (GitOps) ->
//       tag the released digest prod-<build> in ECR.
//
// Builds of one job may run at the same time. Order is kept in two places:
//   - Milestones (10 before dev, 20 before approval, 30 after approval). When a newer
//     build passes one, older builds between the previous milestone and this one are
//     stopped, so approving a newer release cancels older ones still waiting. A build
//     that has passed approval is never stopped by a newer build.
//   - gitopsPromote refuses to move an environment back to an older build, so two
//     releases racing to the GitOps repository can't leave the older one running.
//
// Settings:
//   app          service name; also the Kubernetes Service name and the GitOps folder (required)
//   ecrRepo      ECR repository name, e.g. "lab02/app" (required)
//   gitopsRepo   SSH URL of the GitOps repository (required)
//   cosignKey    KMS key reference for signing, e.g. "awskms:///alias/lab02-cosign" (required)
//   k6Script     k6 script in the service repo (default "perf/load.js")
//   region       AWS region (default "eu-west-2")

def call(Map cfg) {
  ['app', 'ecrRepo', 'gitopsRepo', 'cosignKey'].each { k ->
    if (!cfg[k]) { error "cybservePipeline: setting '${k}' is required" }
  }
  def app        = cfg.app
  def ecrRepo    = cfg.ecrRepo
  def gitopsRepo = cfg.gitopsRepo
  def cosignKey  = cfg.cosignKey
  def k6Script   = cfg.get('k6Script', 'perf/load.js')
  def region     = cfg.get('region', 'eu-west-2')
  def podYaml    = libraryResource('podTemplates/build.yaml')

  pipeline {
    agent none
    options {
      timestamps()
      // The code is checked out once, in the jnlp container, which has git. The default
      // checkout would run in the "tools" container, which has no git at that point.
      skipDefaultCheckout()
      buildDiscarder(logRotator(numToKeepStr: '30'))
    }
    environment {
      AWS_REGION         = "${region}"
      AWS_DEFAULT_REGION = "${region}"
    }
    stages {
      stage('Build, scan, deploy to dev') {
        agent { kubernetes { yaml podYaml; defaultContainer 'tools' } }
        // Time limits sit on the stages that hold a build pod, not on the whole run, so
        // the approval below can wait for hours without tying anything up.
        options { timeout(time: 60, unit: 'MINUTES') }
        stages {
          stage('Prepare') {
            steps {
              container('jnlp') { checkout scm }
              container('aws') {
                script { env.ACCOUNT = sh(returnStdout: true, script: 'aws sts get-caller-identity --query Account --output text').trim() }
              }
              script {
                sh 'apk add --no-cache --quiet git openssh-client curl && git config --global --add safe.directory "*"'
                env.GIT_SHA  = sh(returnStdout: true, script: 'git rev-parse --short=12 HEAD').trim()
                env.REGISTRY = "${env.ACCOUNT}.dkr.ecr.${region}.amazonaws.com"
                env.IMAGE    = "${env.REGISTRY}/${ecrRepo}"
                // ECR tags are immutable: one tag per build, so a re-run of the same
                // commit can still push. The digest is what gets deployed.
                env.IMAGE_TAG = "build-${env.BUILD_NUMBER}-${env.GIT_SHA}"
                currentBuild.displayName = "#${env.BUILD_NUMBER} ${env.GIT_SHA}"
              }
            }
          }
          stage('Secrets scan: gitleaks') {
            steps {
              container('gitleaks') {
                sh 'git config --global --add safe.directory "*"; gitleaks git --redact --exit-code 1 --report-path gitleaks.json .'
              }
            }
          }
          stage('Code, dependency and config scans') {
            parallel {
              stage('SAST: Bandit') {
                steps { container('python') { sh 'pip install --quiet --no-cache-dir bandit==1.9.4 && bandit -r app -ll' } }
              }
              stage('SAST: Semgrep') {
                steps { container('semgrep') { sh 'semgrep scan --config p/python --error --metrics off app' } }
              }
              stage('Dependencies: pip-audit') {
                steps { container('python') { sh 'pip install --quiet --no-cache-dir pip-audit==2.10.1 && pip-audit -r requirements.txt' } }
              }
              stage('Dockerfile: Trivy config') {
                steps { container('trivy') { sh 'trivy config --exit-code 1 --severity HIGH,CRITICAL Dockerfile' } }
              }
            }
          }
          stage('Unit tests') {
            steps {
              container('python') {
                sh '''
                  # Two installs: a hash-locked requirements.txt can't be mixed with an
                  # unhashed file in one pip command.
                  pip install --quiet --no-cache-dir -r requirements.txt
                  pip install --quiet --no-cache-dir -r requirements-dev.txt
                  python -m pytest -q --junitxml=test-results.xml --cov=app --cov-fail-under=80
                '''
              }
            }
            post { always { junit testResults: 'test-results.xml' } }
          }
          stage('Build and push image') {
            steps {
              script { ecrLogin() }
              container('buildkit') {
                sh '''
                  export DOCKER_CONFIG="$WORKSPACE/.docker"
                  buildctl-daemonless.sh build \
                    --frontend dockerfile.v0 --local context=. --local dockerfile=. \
                    --opt build-arg:APP_VERSION="$GIT_SHA" \
                    --output type=image,name="$IMAGE:$IMAGE_TAG",push=true \
                    --metadata-file build-metadata.json
                '''
              }
              script {
                env.DIGEST = readJSON(file: 'build-metadata.json')['containerimage.digest']
                echo "Pushed ${env.IMAGE}@${env.DIGEST}"
              }
            }
          }
          stage('Image scan and SBOM: Trivy') {
            steps {
              container('trivy') {
                sh '''
                  export DOCKER_CONFIG="$WORKSPACE/.docker"
                  trivy image --exit-code 1 --severity HIGH,CRITICAL --ignore-unfixed "$IMAGE@$DIGEST"
                  trivy image --format cyclonedx --output sbom.cdx.json "$IMAGE@$DIGEST"
                '''
              }
              archiveArtifacts artifacts: 'sbom.cdx.json, gitleaks.json', fingerprint: true
            }
          }
          stage('Sign image: cosign + KMS') {
            // Only an image that passed every gate above is signed, and only a signed
            // digest is promoted. The private key never leaves KMS.
            steps {
              script { installCosign() }
              sh "DOCKER_CONFIG=\"\$WORKSPACE/.docker\" cosign sign --yes --tlog-upload=false --key '${cosignKey}' \"\$IMAGE@\$DIGEST\""
            }
          }
          stage('Deploy to dev') {
            steps {
              milestone(ordinal: 10, label: 'Deploy to dev')
              script { gitopsPromote(gitopsRepo, app, 'dev', env.IMAGE, env.DIGEST, env.GIT_SHA, env.IMAGE_TAG) }
              script { waitForVersion("http://${app}.lab-dev.svc.cluster.local:5000/api/live", env.GIT_SHA, 10) }
            }
          }
          stage('Performance gate: k6') {
            steps {
              container('k6') {
                sh "k6 run --summary-export k6-summary.json -e BASE_URL=http://${app}.lab-dev.svc.cluster.local:5000 -e EXPECTED_VERSION=${env.GIT_SHA} ${k6Script}"
              }
              archiveArtifacts artifacts: 'k6-summary.json', fingerprint: true
              // If a newer build reached dev during the load test, the results above are
              // mixed and this build stops here.
              script { waitForVersion("http://${app}.lab-dev.svc.cluster.local:5000/api/live", env.GIT_SHA, 1) }
            }
          }
        }
      }
      stage('Approve prod') {
        agent none
        steps {
          milestone(ordinal: 20, label: 'Waiting for approval')
          timeout(time: 4, unit: 'HOURS') {  // waits without holding an agent pod
            input message: "Promote ${env.GIT_SHA} to prod? Digest ${env.DIGEST}", ok: 'Promote'
          }
          // Approving this build stops older builds still waiting here, and an older
          // build approved after this one stops at this line.
          milestone(ordinal: 30, label: 'Approved')
        }
      }
      stage('Deploy to prod') {
        agent { kubernetes { yaml podYaml; defaultContainer 'tools' } }
        options { timeout(time: 30, unit: 'MINUTES') }
        steps {
          sh 'apk add --no-cache --quiet git openssh-client curl && git config --global --add safe.directory "*"'
          script { ecrLogin() }
          script { installCosign() }
          // Check the signature again at the point of release, on the exact digest.
          sh "DOCKER_CONFIG=\"\$WORKSPACE/.docker\" cosign verify --insecure-ignore-tlog=true --key '${cosignKey}' \"\$IMAGE@\$DIGEST\" > /dev/null && echo 'signature verified'"
          script { gitopsPromote(gitopsRepo, app, 'prod', env.IMAGE, env.DIGEST, env.GIT_SHA, env.IMAGE_TAG) }
          script { waitForVersion("http://${app}.lab-prod.svc.cluster.local:5000/api/live", env.GIT_SHA, 10) }
          // Tag the digest prod is now serving "prod-<build>". ECR's clean-up keeps prod
          // releases apart from builds, so it can't remove what prod runs. Safe to re-run:
          // if the tag is already on this digest, nothing changes. Prod is already
          // released at this point, so a failure here marks the build unstable, not failed.
          catchError(buildResult: 'UNSTABLE', stageResult: 'UNSTABLE', message: 'Released, but the prod-<build> tag was not added') {
            container('aws') {
              sh '''
                set -eu
                REPO="${IMAGE#*/}"
                TAG="prod-$BUILD_NUMBER"
                ON=$(aws ecr describe-images --repository-name "$REPO" --image-ids imageTag="$TAG" \
                  --query 'imageDetails[0].imageDigest' --output text 2>/dev/null || true)
                if [ "$ON" = "$DIGEST" ]; then echo "$TAG is already on $DIGEST"; exit 0; fi
                if [ -n "$ON" ]; then echo "$TAG is already on another image ($ON)"; exit 1; fi
                MANIFEST=$(aws ecr batch-get-image --repository-name "$REPO" --image-ids imageDigest="$DIGEST" \
                  --accepted-media-types application/vnd.oci.image.manifest.v1+json application/vnd.oci.image.index.v1+json application/vnd.docker.distribution.manifest.v2+json \
                  --query 'images[0].imageManifest' --output text)
                aws ecr put-image --repository-name "$REPO" --image-tag "$TAG" \
                  --image-manifest "$MANIFEST" --image-digest "$DIGEST" > /dev/null
                echo "tagged $DIGEST as $TAG"
              '''
            }
          }
        }
      }
    }
    post {
      success { echo "Released ${env.GIT_SHA} (${env.DIGEST}) to prod" }
    }
  }
}
