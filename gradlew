#!/usr/bin/env sh
# Small Gradle bootstrap: compiles the checked-in Java launcher with the local JDK.
set -eu
APP_HOME=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
BOOTSTRAP_DIR="$APP_HOME/.gradle-bootstrap"
mkdir -p "$BOOTSTRAP_DIR"
javac --release 17 -d "$BOOTSTRAP_DIR" "$APP_HOME/tools/GradleWrapperMain.java"
exec java -cp "$BOOTSTRAP_DIR" org.gradle.wrapper.GradleWrapperMain "$@"
