#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
test_dir=$(mktemp -d)
trap 'rm -rf "$test_dir"' EXIT HUP INT TERM
java com.sun.tools.javac.Main -source 17 -target 17 -d "$test_dir" \
  app/src/main/java/org/gigaview/android/Scene.java \
  app/src/test/java/org/gigaview/android/SceneTest.java
java -cp "$test_dir" org.gigaview.android.SceneTest
