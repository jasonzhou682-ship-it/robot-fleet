@echo off
setlocal EnableExtensions DisableDelayedExpansion
rem Robot Fleet only. The parent shell keeps its Java configuration.
call "%~dp0scripts\project-env.cmd"
if errorlevel 1 exit /b 1
if "%~1"=="" (
    "%JAVA_HOME%\bin\java.exe" -version
    echo Usage: jdk21.cmd java -version
    echo        jdk21.cmd javac -version
    echo        jdk21.cmd mvn -v
    exit /b 0
)
%*
exit /b %ERRORLEVEL%
