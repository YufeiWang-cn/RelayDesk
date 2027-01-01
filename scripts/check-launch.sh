#!/bin/bash
# CI only. Exercise the committed entry point in a disposable copy, never the user's H2 database.
set -euo pipefail
if [[ $(uname) == Linux ]]; then
  case "${RUNNER_ARCH:?}" in
    X64)   kernel=x86_64; node_arch=x64; java_arch=amd64 ;;
    ARM64) kernel=aarch64; node_arch=arm64; java_arch=aarch64 ;;
    *) echo "Unsupported runner architecture: $RUNNER_ARCH" >&2; exit 1 ;;
  esac
  actual_node=$(node -p 'process.arch')
  actual_java=$(java -XshowSettings:properties -version 2>&1 | awk '$1 == "os.arch" {print $3}')
  echo "Runner $RUNNER_ARCH, Linux $(uname -m), Node.js $actual_node, Java $actual_java"
  [[ $(uname -m) == "$kernel" && $actual_node == "$node_arch" && $actual_java == "$java_arch" ]]
fi
project=$(mktemp -d "${RUNNER_TEMP:?}/RelayDesk 启动.XXXXXX")
git -c safe.directory="$PWD" archive HEAD | tar -xf - -C "$project"
entry="$project/start.sh"
opener=xdg-open
if [[ $(uname) == Darwin ]]; then
  entry="$project/start.command"
  opener=open
fi
echo "Testing $entry on $(uname -sm)"
"$entry" --build-only --lang=en
marker="$project/server/target/.relaydesk-launch"
before=$(node -p 'require("node:fs").statSync(process.argv[1]).mtimeMs' "$marker")

# Capture the URL instead of opening a desktop session on a runner.
mkdir "$project/bin"
printf '%s\n' '#!/bin/sh' 'printf "%s" "$1" > "$BROWSER_URL"' > "$project/bin/$opener"
chmod +x "$project/bin/$opener"
export BROWSER_URL="$project/url"
export PATH="$project/bin:$PATH"
port=18483
base="http://127.0.0.1:$port"
pid=''
trap 'if [[ -n $pid ]]; then kill -TERM "$pid" || true; fi' EXIT
start() {
  "$entry" --port="$port" "$@" &
  pid=$!
  for ((i=0; i<90; i++)); do
    kill -0 "$pid"
    if curl -fs --max-time 2 "$base/api/readiness" -o "$project/readiness.json" &&
       node -e 'const r = require(process.argv[1]); process.exit(r.application === "RelayDesk" && r.ready === true ? 0 : 1)' "$project/readiness.json"; then
      cat "$project/readiness.json"
      return
    fi
    sleep 1
  done
  echo 'RelayDesk did not become ready' >&2
  exit 1
}
stop() {
  kill -TERM "$pid"
  wait "$pid"
  pid=''
}

start --lang=en
curl -fsS "$base/?lang=en" -o "$project/home.html"
grep -iq '<!doctype html>' "$project/home.html"
grep -q 'RelayDesk' "$project/home.html"
grep -q 'id="app"' "$project/home.html"
curl -fsS -H 'Content-Type: application/json' -H 'X-Relay-Actor: AUTHOR' \
  -d '{"name":"Launch check","recipients":["demo-001"]}' "$base/api/groups"
for ((i=0; i<10; i++)); do [[ -s $BROWSER_URL ]] && break; sleep 1; done
[[ $(cat "$BROWSER_URL") == "$base/?lang=en" ]]
stop
test -s "$project/data/relaydesk.mv.db"
start --no-browser --lang=zh
curl -fsS "$base/api/groups" | grep -q 'Launch check'
stop
[[ $(cat "$BROWSER_URL") == "$base/?lang=en" ]]
[[ $(node -p 'require("node:fs").statSync(process.argv[1]).mtimeMs' "$marker") == "$before" ]]
