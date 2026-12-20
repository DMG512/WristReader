@echo off
setlocal
set "APP_HOME=%~dp0"
set "BOOTSTRAP_DIR=%APP_HOME%.gradle-bootstrap"
if not exist "%BOOTSTRAP_DIR%" mkdir "%BOOTSTRAP_DIR%"
javac --release 17 -d "%BOOTSTRAP_DIR%" "%APP_HOME%tools\GradleWrapperMain.java"
if errorlevel 1 exit /b %errorlevel%
java -cp "%BOOTSTRAP_DIR%" org.gradle.wrapper.GradleWrapperMain %*
exit /b %errorlevel%
