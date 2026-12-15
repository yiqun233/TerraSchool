#!/bin/sh
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
if [ "$#" -eq 0 ]; then set -- start; fi
exec python3 -B -X utf8 "$root/tools/dev/run.py" "$@"
