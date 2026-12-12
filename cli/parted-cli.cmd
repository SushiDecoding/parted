@echo off
setlocal
chcp 65001 >nul 2>&1
set "ROOT=%~dp0.."
set "JAR=%ROOT%\resources\parted-core.jar"
if not exist "%JAR%" set "JAR=%ROOT%\core\build\parted-core.jar"
if not exist "%JAR%" (
  echo parted-cli: parted-core.jar not found 1>&2
  exit /b 1
)
set "JAVA=%ROOT%\resources\runtime\bin\java.exe"
if not exist "%JAVA%" set "JAVA=java"
"%JAVA%" -Dfile.encoding=UTF-8 -jar "%JAR%" cli %*
exit /b %ERRORLEVEL%
