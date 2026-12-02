#!/bin/sh
set -eu
cd "$(dirname "$0")/.."

# Gradle needs a full JDK even when java can run the wrapper successfully.
if [ -n "${JAVA_HOME:-}" ]; then
    release_javac="$JAVA_HOME/bin/javac"
else
    release_javac=$(command -v javac || true)
fi
if [ -z "$release_javac" ] || [ ! -x "$release_javac" ]; then
    cat >&2 <<'MESSAGE'
A full JDK with bin/javac is required to build the APK.
The selected Java runtime does not provide it.

On Ubuntu/Debian, install the compiler for the selected Java 21 installation:
  sudo apt install openjdk-21-jdk-headless
  export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
  export PATH="$JAVA_HOME/bin:$PATH"

Then rerun:
  sh scripts/build-release.sh

If another full JDK is already installed, set JAVA_HOME to that JDK instead.
MESSAGE
    exit 1
fi

if [ -f .signing/credentials.env ]; then
    . ./.signing/credentials.env
fi
: "${GIGAVIEW_KEYSTORE:?Set release keystore or generate it with python3 scripts/generate-release-key.py}"
: "${GIGAVIEW_STORE_PASSWORD:?Set release store password}"
: "${GIGAVIEW_KEY_ALIAS:?Set release key alias}"
: "${GIGAVIEW_KEY_PASSWORD:?Set release key password}"

./gradlew :app:assembleRelease :app:lintRelease --no-daemon "$@"
mkdir -p dist
cp app/build/outputs/apk/release/app-release.apk dist/gigaview-release.apk
printf '%s\n' 'Signed release APK: dist/gigaview-release.apk'
