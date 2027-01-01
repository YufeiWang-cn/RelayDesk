#!/bin/sh
# Finder may start Terminal without Homebrew's PATH.
PATH="${PATH}:/opt/homebrew/bin:/usr/local/bin"
export PATH
exec /bin/sh "$(dirname "$0")/start.sh" "$@"
