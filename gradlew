#!/usr/bin/env sh
#
# Gradle 启动脚本（POSIX）。CI 与 Linux/macOS 下通过 ./gradlew 调用。
# 真实下载与启动逻辑由 gradle/wrapper/gradle-wrapper.jar 完成。
#

set -e

APP_HOME=$(cd "$(dirname "$0")" && pwd)
CLASSPATH="$APP_HOME/gradle/wrapper/gradle-wrapper.jar"

if [ -z "$JAVA_HOME" ]; then
  JAVA_BIN=java
else
  JAVA_BIN="$JAVA_HOME/bin/java"
fi

exec "$JAVA_BIN" -classpath "$CLASSPATH" org.gradle.wrapper.GradleWrapperMain "$@"
