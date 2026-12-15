// Records a release in the GitOps repository: envs/<env>/image.yaml gets the image digest.
// Argo CD sees the commit and rolls the environment. The pipeline owns image.yaml only;
// people own values.yaml. Deploying by digest means the exact bytes that were scanned
// and signed are the ones that run.
//
// Builds can run at the same time, so this never moves an environment back to an older
// build: the build number is read from the tag already in image.yaml
// (build-<number>-<commit>) and compared with this build's. Each attempt starts from the
// latest commit on main, so a retry after a rejected push repeats that check.
def call(String repo, String app, String envName, String image, String digest, String sha, String tag) {
  writeFile file: '.known_hosts', text: libraryResource('github_known_hosts')
  def rc
  withCredentials([sshUserPrivateKey(credentialsId: 'gitops-deploy-key', keyFileVariable: 'DEPLOY_KEY')]) {
    rc = sh(returnStatus: true, script: """
      set -eu
      export GIT_SSH_COMMAND="ssh -i \$DEPLOY_KEY -o IdentitiesOnly=yes -o UserKnownHostsFile=\$WORKSPACE/.known_hosts -o StrictHostKeyChecking=yes"
      rm -rf gitops && git clone --quiet --depth 20 '${repo}' gitops
      cd gitops
      git config user.name 'Jenkins (lab02)'
      git config user.email 'jenkins@lab.cybserve.co.uk'
      f=envs/${envName}/image.yaml
      for i in 1 2 3; do
        git fetch --quiet origin main
        git reset --quiet --hard origin/main
        current=\$(sed -n 's/^  tag: "build-\\([0-9][0-9]*\\)-.*/\\1/p' "\$f" 2>/dev/null || true)
        if [ -n "\$current" ] && [ "\$current" -gt ${env.BUILD_NUMBER} ]; then
          echo "${envName} already runs build \$current, which is newer than build ${env.BUILD_NUMBER}"
          exit 3
        fi
        mkdir -p envs/${envName}
        cat > "\$f" <<YAML
# Written by Jenkins build ${env.BUILD_NUMBER}. Do not edit by hand.
image:
  repository: ${image}
  tag: "${tag}"
  digest: "${digest}"
YAML
        git add "\$f"
        if git diff --cached --quiet; then echo "${envName} already at ${digest}"; exit 0; fi
        git commit --quiet -m "${app}: release ${sha} to ${envName}" -m "Digest: ${digest}" -m "Build: ${env.BUILD_URL}"
        if git push --quiet origin HEAD:main; then exit 0; fi
        echo "push rejected (main moved on); trying again from the latest commit"
      done
      echo "push to GitOps repo failed"; exit 1
    """)
  }
  if (rc == 3) { error("Not released to ${envName}: a newer build is already there") }
  if (rc != 0) { error("GitOps update for ${envName} failed (exit ${rc})") }
}
