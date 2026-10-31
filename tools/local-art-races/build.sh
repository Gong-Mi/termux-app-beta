#!/bin/sh
# Freeze exact production blobs and build into a NEW output directory. Never clean an existing output.
# usage: sh build.sh [NEW_OUT_DIR]
set -eu
HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
if [ "$#" -gt 1 ]; then
    printf '%s\n' 'usage: build.sh [NEW_OUT_DIR]' >&2
    exit 2
fi
if [ "$#" -eq 1 ]; then
    exec python3 "$HERE/run.py" --build-only --out "$1"
else
    exec python3 "$HERE/run.py" --build-only
fi
