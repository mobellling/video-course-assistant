@echo off
setlocal
pushd "%~dp0desktop-app" || goto missing_project

echo Starting Video Course Assistant...
set "GRADLE_CACHE=%GRADLE_USER_HOME%"
if not defined GRADLE_CACHE set "GRADLE_CACHE=%USERPROFILE%\.gradle"
set "GRADLE_CMD="
if exist "%GRADLE_CACHE%\wrapper\dists\gradle-9.6.1-bin\" (
    for /r "%GRADLE_CACHE%\wrapper\dists\gradle-9.6.1-bin" %%F in (gradle.bat) do (
        if exist "%%F" set "GRADLE_CMD=%%F"
    )
)

if not defined GRADLE_CMD goto use_wrapper
call "%GRADLE_CMD%" run --offline
goto finish

:use_wrapper
call "%CD%\gradlew.bat" run

:finish
set "LAUNCH_EXIT=%ERRORLEVEL%"
popd
if "%LAUNCH_EXIT%"=="0" exit /b 0
echo.
echo Startup failed with exit code %LAUNCH_EXIT%. See the error above.
pause
exit /b %LAUNCH_EXIT%

:missing_project
echo Unable to open the desktop-app folder next to this launcher.
pause
exit /b 1
