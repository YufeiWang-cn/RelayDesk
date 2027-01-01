#!/bin/sh
set -eu
CDPATH='' cd -P "$(dirname "$0")"
if ! node -e "require('node:timers/promises')" >/dev/null 2>&1; then
  cat ./scripts/node-required.txt >&2
  exit 1
fi
exec node ./scripts/start.mjs "$@"
