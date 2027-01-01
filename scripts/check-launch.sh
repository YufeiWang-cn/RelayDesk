#!/bin/bash
# CI only. Exercise the committed entry point in a disposable copy, never the user's H2 database.
set -euo pipefail
project=$(mktemp -d "${RUNNER_TEMP:?}/RelayDesk 启动.XXXXXX")
git archive HEAD | tar -xf - -C "$project"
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
    if curl -fs --max-time 2 "$base/api/readiness" | grep -q '"ready":true'; then return; fi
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
curl -fsS "$base/" | grep -iq '<!doctype html>'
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
