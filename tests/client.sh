#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
api=${ANDROID_JAR:-"$ANDROID_HOME/platforms/android-34/android.jar"}
out=$(mktemp -d)
javac --release 17 -cp "$api" -sourcepath app/src/main/java -d "$out" tests/ClientRegression.java
java -ea -cp "$out:$api" com.miracle.stream.ClientRegression
