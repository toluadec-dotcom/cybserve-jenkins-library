// cosign v2 (pinned) into the tools container, checked against the release checksums.
// v2 is used on purpose: v3 changes the signature format and transparency-log defaults.
def call(String version = 'v2.6.6') {
  sh """
    set -eu
    if ! command -v cosign >/dev/null 2>&1; then
      cd /tmp
      curl -fsSLO https://github.com/sigstore/cosign/releases/download/${version}/cosign-linux-amd64
      curl -fsSLO https://github.com/sigstore/cosign/releases/download/${version}/cosign_checksums.txt
      grep ' cosign-linux-amd64\$' cosign_checksums.txt | sha256sum -c -
      install -m 0755 cosign-linux-amd64 /usr/local/bin/cosign
    fi
    cosign version 2>/dev/null | grep GitVersion
  """
}
