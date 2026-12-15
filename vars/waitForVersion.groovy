// Waits until a service reports the expected version on /api/live (Argo CD has synced and
// the new pods are serving), or fails after the given number of minutes.
def call(String url, String version, int minutes) {
  container('python') {
    sh """
      python3 - <<'PY'
import json, time, urllib.request
url, want, deadline = '${url}', '${version}', time.time() + ${minutes} * 60
last = None
while time.time() < deadline:
    try:
        with urllib.request.urlopen(url, timeout=5) as r:
            last = json.load(r).get('version')
        if last == want:
            print(f'{url} is serving {want}')
            raise SystemExit(0)
    except SystemExit:
        raise
    except Exception as e:
        last = f'error: {e}'
    time.sleep(10)
raise SystemExit(f'{url} never served {want} (last seen: {last})')
PY
    """
  }
}
