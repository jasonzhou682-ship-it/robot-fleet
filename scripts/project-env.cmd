@echo off
rem Called inside setlocal by jdk21.cmd and the Windows wrapper.
for %%I in ("%~dp0..\..\.tools") do set "FLEET_TOOLS=%%~fI"
set "JAVA_HOME=%FLEET_TOOLS%\temurin-21"
if not exist "%JAVA_HOME%\bin\javac.exe" (
    echo Project JDK missing at "%JAVA_HOME%" 1>&2
    exit /b 1
)
set "MAVEN_USER_HOME=%FLEET_TOOLS%\maven"
set "TEMP=%FLEET_TOOLS%\tmp"
set "TMP=%TEMP%"
set "TMPDIR=%TEMP%"
for %%D in ("%TEMP%" "%MAVEN_USER_HOME%\repository" "%FLEET_TOOLS%\home") do (
    if not exist "%%~D\" mkdir "%%~D"
    if not exist "%%~D\" exit /b 1
)
if defined FLEET_ENV_READY exit /b 0
set "PATH=%JAVA_HOME%\bin;%PATH%"
set JDK_JAVA_OPTIONS=%JDK_JAVA_OPTIONS% "-Duser.home=%FLEET_TOOLS%\home" "-Djava.io.tmpdir=%TEMP%" "-Dmaven.repo.local=%MAVEN_USER_HOME%\repository"
set "FLEET_ENV_READY=1"
exit /b 0