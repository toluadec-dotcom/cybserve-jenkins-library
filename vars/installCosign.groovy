// cosign v2 (pinned) into the tools container. The binary is checked against a hash kept
// in this repo, reviewed when it was pinned, rather than a checksum file from the same
// download (which an attacker who could swap the binary could swap too).
// v2 is used on purpose: v3 changes the signature format and transparency-log defaults.
// To upgrade: download the new release, check it, and change both values together.
def call(String version = 'v2.6.6',
         String sha256 = '5fa3aa8eb78b8bdb29f129ee080a7581b411fa2240e270174f8b0ce18ef78905') {
  sh """
    set -eu
    if ! command -v cosign >/dev/null 2>&1; then
      cd /tmp
      curl -fsSLO https://github.com/sigstore/cosign/releases/download/${version}/cosign-linux-amd64
      echo '${sha256}  cosign-linux-amd64' | sha256sum -c -
      install -m 0755 cosign-linux-amd64 /usr/local/bin/cosign
    fi
    cosign version 2>/dev/null | grep GitVersion
  """
}
