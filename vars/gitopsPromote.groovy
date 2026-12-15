// Records a release in the GitOps repository: envs/<env>/image.yaml gets the image digest.
// Argo CD sees the commit and rolls the environment. The pipeline owns image.yaml only;
// people own values.yaml. Deploying by digest means the exact bytes that were scanned
// and signed are the ones that run.
def call(String repo, String app, String envName, String image, String digest, String sha, String tag) {
  writeFile file: '.known_hosts', text: libraryResource('github_known_hosts')
  withCredentials([sshUserPrivateKey(credentialsId: 'gitops-deploy-key', keyFileVariable: 'DEPLOY_KEY')]) {
    sh """
      set -eu
      export GIT_SSH_COMMAND="ssh -i \$DEPLOY_KEY -o IdentitiesOnly=yes -o UserKnownHostsFile=\$WORKSPACE/.known_hosts -o StrictHostKeyChecking=yes"
      rm -rf gitops && git clone --quiet --depth 20 '${repo}' gitops
      cd gitops
      git config user.name 'Jenkins (lab02)'
      git config user.email 'jenkins@lab.cybserve.co.uk'
      mkdir -p envs/${envName}
      cat > envs/${envName}/image.yaml <<YAML
# Written by Jenkins build ${env.BUILD_NUMBER}. Do not edit by hand.
image:
  repository: ${image}
  tag: "${tag}"
  digest: "${digest}"
YAML
      git add envs/${envName}/image.yaml
      if git diff --cached --quiet; then echo "${envName} already at ${digest}"; exit 0; fi
      git commit --quiet -m "${app}: release ${sha} to ${envName}" -m "Digest: ${digest}" -m "Build: ${env.BUILD_URL}"
      for i in 1 2 3; do
        git push --quiet origin HEAD:main && exit 0
        git pull --quiet --rebase origin main
      done
      echo "push to GitOps repo failed"; exit 1
    """
  }
}
