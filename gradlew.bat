@echo off
rem Gradle 启动脚本（Windows）。
setlocal
set DIRNAME=%~dp0

if defined JAVA_HOME (
  set JAVA_BIN=%JAVA_HOME%\bin\java.exe
) else (
  set JAVA_BIN=java
)

"%JAVA_BIN%" -classpath "%DIRNAME%gradle\wrapper\gradle-wrapper.jar" org.gradle.wrapper.GradleWrapperMain %*
endlocal
