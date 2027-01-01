#!/bin/sh
set -eu
# Minimal Linux images may use ASCII. Java 17 and Maven need UTF-8 for non-ASCII project paths.
if [ "$(uname -s)" = Linux ]; then
  case "${LC_ALL:-${LC_CTYPE:-${LANG:-C}}}" in
    C|POSIX) export LC_ALL=C.UTF-8 ;;
  esac
fi
CDPATH='' cd -P "$(dirname "$0")"
if ! node -e "require('node:timers/promises')" >/dev/null 2>&1; then
  cat ./scripts/node-required.txt >&2
  exit 1
fi
exec node ./scripts/start.mjs "$@"
