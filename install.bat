@echo off
chcp 65001 >nul 2>&1
setlocal
REM Polar Installer for Windows
REM Usage: git clone https://github.com/hbsjz-swl/dlc-cli.git && cd dlc-cli && install.bat

set APP_HOME=%DLC_HOME%
if "%APP_HOME%"=="" set APP_HOME=%USERPROFILE%\.dlc
set RELEASE_REPO=hbsjz-swl/dlc-cli
set RELEASE_ASSET_URL=https://github.com/%RELEASE_REPO%/releases/latest/download/dlc.jar
set RAW_BASE_URL=https://raw.githubusercontent.com/%RELEASE_REPO%/main
set TEMP_DIR=%TEMP%\polar-install-%RANDOM%-%RANDOM%
mkdir "%TEMP_DIR%" 2>nul

echo.
echo   Installing Polar - Local AI Coding Agent ...
echo   Install dir: %APP_HOME%
echo.

powershell -NoProfile -Command "try { Invoke-WebRequest -Uri '%RELEASE_ASSET_URL%' -OutFile '%TEMP_DIR%\dlc.jar' -UseBasicParsing } catch { exit 1 }"
if exist "%TEMP_DIR%\dlc.jar" goto :jar_ready

if exist "dlc.jar" (
    copy /Y "dlc.jar" "%TEMP_DIR%\dlc.jar" >nul
) else (
    echo   Error: Could not download the GitHub Release JAR or find dlc.jar.
    rmdir /S /Q "%TEMP_DIR%" 2>nul
    exit /b 1
)

:jar_ready
powershell -NoProfile -Command "try { Add-Type -AssemblyName System.IO.Compression.FileSystem; $z=[System.IO.Compression.ZipFile]::OpenRead('%TEMP_DIR%\dlc.jar'); $z.Dispose() } catch { exit 1 }"
if errorlevel 1 (
    echo   Error: The downloaded dlc.jar is invalid.
    rmdir /S /Q "%TEMP_DIR%" 2>nul
    exit /b 1
)

if not exist "%APP_HOME%\bin" mkdir "%APP_HOME%\bin"
copy /Y "%TEMP_DIR%\dlc.jar" "%APP_HOME%\dlc.jar" >nul
if errorlevel 1 goto :install_failed

if exist "bin\polar.cmd" (
    copy /Y "bin\polar.cmd" "%TEMP_DIR%\polar.cmd" >nul
) else (
    powershell -NoProfile -Command "try { Invoke-WebRequest -Uri '%RAW_BASE_URL%/bin/polar.cmd' -OutFile '%TEMP_DIR%\polar.cmd' -UseBasicParsing } catch { exit 1 }"
)
if errorlevel 1 goto :install_failed
copy /Y "%TEMP_DIR%\polar.cmd" "%APP_HOME%\bin\polar.cmd" >nul
if exist "bin\dlc.cmd" copy /Y "bin\dlc.cmd" "%APP_HOME%\bin\dlc.cmd" >nul

echo %PATH% | findstr /i ".dlc\bin" >nul 2>&1
if errorlevel 1 (
    powershell -NoProfile -Command "[Environment]::SetEnvironmentVariable('PATH', [Environment]::GetEnvironmentVariable('PATH', 'User') + ';%APP_HOME%\bin', 'User')"
)

echo.
echo   Polar installed successfully!
echo   Close and reopen your terminal, then run polar.
echo.
rmdir /S /Q "%TEMP_DIR%" 2>nul
exit /b 0

:install_failed
echo   Error: Could not install Polar into %APP_HOME%.
rmdir /S /Q "%TEMP_DIR%" 2>nul
exit /b 1
