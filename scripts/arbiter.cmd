@echo off
setlocal enabledelayedexpansion

for %%I in ("%~dp0..") do set "REPO_ROOT=%%~fI"

if defined ARBITER_JAR (
    set "JAR_PATH=%ARBITER_JAR%"
) else (
    set "JAR_PATH="
    for /f "delims=" %%F in ('dir /b /a-d /o-d "%REPO_ROOT%\target\arbiter-*.jar" 2^>nul') do (
        echo %%F | findstr /i /e "\.original" >nul
        if errorlevel 1 (
            if not defined JAR_PATH set "JAR_PATH=%REPO_ROOT%\target\%%F"
        )
    )
)

if not defined JAR_PATH (
    echo Error: Executable Arbiter JAR not found in "%REPO_ROOT%\target". 1>&2
    echo Run mvnw.cmd package -DskipTests from "%REPO_ROOT%" first. 1>&2
    exit /b 1
)

if not exist "%JAR_PATH%" (
    echo Error: ARBITER_JAR does not exist: "%JAR_PATH%" 1>&2
    echo Run mvnw.cmd package -DskipTests from "%REPO_ROOT%" first. 1>&2
    exit /b 1
)

if defined JAVA_HOME (
    if exist "%JAVA_HOME%\bin\java.exe" (
        set "JAVA_BIN=%JAVA_HOME%\bin\java.exe"
    ) else (
        set "JAVA_BIN=java"
    )
) else (
    set "JAVA_BIN=java"
)

"%JAVA_BIN%" -jar "%JAR_PATH%" %*
exit /b %ERRORLEVEL%
