// Writes a short-lived ECR login (12 hours) into the workspace, for BuildKit, Trivy and
// cosign. Credentials come from EKS Pod Identity on the jenkins-agent service account.
def call() {
  container('aws') {
    sh '''
      set -eu
      mkdir -p "$WORKSPACE/.docker"
      TOKEN=$(aws ecr get-login-password)
      AUTH=$(printf 'AWS:%s' "$TOKEN" | base64 -w0)
      printf '{"auths":{"%s":{"auth":"%s"}}}' "$REGISTRY" "$AUTH" > "$WORKSPACE/.docker/config.json"
      # BuildKit runs as uid 1000; keep the file private to that user.
      chown -R 1000:1000 "$WORKSPACE/.docker"
      chmod 700 "$WORKSPACE/.docker"
      chmod 600 "$WORKSPACE/.docker/config.json"
    '''
  }
}
