#!/bin/sh
# Offline fallback for environments where Gradle's local daemon socket is unavailable.
set -eu
cd "$(dirname "$0")/.."
if [ -f .signing/credentials.env ]; then
    . ./.signing/credentials.env
fi
exec python3 scripts/build-release-sdk.py "$@"
