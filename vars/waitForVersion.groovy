// Waits until a service reports the expected version on /api/live, 20 times in a row,
// or fails after the given number of minutes. One good answer isn't enough: during a
// rolling update the Service still has old pods behind it. Twenty in a row means the
// old pods are almost certainly gone before the next step (k6, or the end of a release).
def call(String url, String version, int minutes, int inARow = 20) {
  container('python') {
    sh """
      python3 - <<'PY'
import json, time, urllib.request
url, want, deadline, need = '${url}', '${version}', time.time() + ${minutes} * 60, ${inARow}
streak, last = 0, None
while time.time() < deadline:
    try:
        with urllib.request.urlopen(url, timeout=5) as r:
            last = json.load(r).get('version')
    except Exception as e:
        last = f'error: {e}'
    if last == want:
        streak += 1
        if streak >= need:
            print(f'{url} served {want} {need} times in a row')
            raise SystemExit(0)
        time.sleep(0.5)
    else:
        streak = 0
        time.sleep(5)
raise SystemExit(f'{url} never served {want} {need} times in a row (last seen: {last})')
PY
    """
  }
}
