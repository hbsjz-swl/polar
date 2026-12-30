@echo off
chcp 65001 >nul 2>&1
setlocal
REM Polar - Local AI Coding Agent

if "%DLC_HOME%"=="" set DLC_HOME=%USERPROFILE%\.dlc
set DLC_JAR=%DLC_HOME%\dlc.jar

if /i "%~1"=="upgrade" goto :upgrade

if not exist "%DLC_JAR%" (
    echo Error: dlc.jar not found at %DLC_JAR%
    echo Run the install script first.
    exit /b 1
)
if "%DLC_WORKSPACE%"=="" set DLC_WORKSPACE=%cd%
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar "%DLC_JAR%" %*
exit /b %errorlevel%

:upgrade
echo   Upgrading Polar...
set RELEASE_REPO=hbsjz-swl/dlc-cli
set RELEASE_ASSET_URL=https://github.com/%RELEASE_REPO%/releases/latest/download/dlc.jar
set RAW_BASE_URL=https://raw.githubusercontent.com/%RELEASE_REPO%/main
set GIT_REPO_URL=https://github.com/%RELEASE_REPO%.git
set TEMP_DIR=%TEMP%\polar-upgrade-%RANDOM%-%RANDOM%
set SOURCE=GitHub Release
mkdir "%TEMP_DIR%" 2>nul

powershell -NoProfile -Command "try { Invoke-WebRequest -Uri '%RELEASE_ASSET_URL%' -OutFile '%TEMP_DIR%\dlc.jar' -UseBasicParsing } catch { exit 1 }"
if exist "%TEMP_DIR%\dlc.jar" goto :release_asset

set SOURCE=legacy repository bootstrap
where git >nul 2>&1
if errorlevel 1 goto :all_failed
git clone --depth 1 "%GIT_REPO_URL%" "%TEMP_DIR%\repository" -q
if errorlevel 1 goto :all_failed
if not exist "%TEMP_DIR%\repository\dlc.jar" goto :all_failed
copy /Y "%TEMP_DIR%\repository\dlc.jar" "%TEMP_DIR%\dlc.jar" >nul
if not exist "%TEMP_DIR%\repository\bin\polar.cmd" goto :install
copy /Y "%TEMP_DIR%\repository\bin\polar.cmd" "%TEMP_DIR%\polar.cmd" >nul
if exist "%TEMP_DIR%\repository\bin\dlc.cmd" copy /Y "%TEMP_DIR%\repository\bin\dlc.cmd" "%TEMP_DIR%\dlc.cmd" >nul
goto :install

:release_asset
powershell -NoProfile -Command "try { Add-Type -AssemblyName System.IO.Compression.FileSystem; $z=[System.IO.Compression.ZipFile]::OpenRead('%TEMP_DIR%\dlc.jar'); $z.Dispose() } catch { exit 1 }"
if errorlevel 1 goto :asset_bad
curl -fsSL -o "%TEMP_DIR%\polar.cmd" "%RAW_BASE_URL%/bin/polar.cmd" 2>nul
curl -fsSL -o "%TEMP_DIR%\dlc.cmd" "%RAW_BASE_URL%/bin/dlc.cmd" 2>nul
goto :install

:asset_bad
del /Q "%TEMP_DIR%\dlc.jar" 2>nul
if exist "%TEMP_DIR%\repository\dlc.jar" goto :bootstrap_retry
where git >nul 2>&1
if errorlevel 1 goto :all_failed
git clone --depth 1 "%GIT_REPO_URL%" "%TEMP_DIR%\repository" -q
if errorlevel 1 goto :all_failed
if not exist "%TEMP_DIR%\repository\dlc.jar" goto :all_failed

:bootstrap_retry
copy /Y "%TEMP_DIR%\repository\dlc.jar" "%TEMP_DIR%\dlc.jar" >nul
set SOURCE=legacy repository bootstrap
if exist "%TEMP_DIR%\repository\bin\polar.cmd" copy /Y "%TEMP_DIR%\repository\bin\polar.cmd" "%TEMP_DIR%\polar.cmd" >nul
if exist "%TEMP_DIR%\repository\bin\dlc.cmd" copy /Y "%TEMP_DIR%\repository\bin\dlc.cmd" "%TEMP_DIR%\dlc.cmd" >nul
goto :install

:install
if not exist "%DLC_HOME%\bin" mkdir "%DLC_HOME%\bin"
copy /Y "%TEMP_DIR%\dlc.jar" "%DLC_JAR%" >nul
if errorlevel 1 goto :all_failed
if exist "%TEMP_DIR%\polar.cmd" copy /Y "%TEMP_DIR%\polar.cmd" "%DLC_HOME%\bin\polar.cmd" >nul
if exist "%TEMP_DIR%\dlc.cmd" copy /Y "%TEMP_DIR%\dlc.cmd" "%DLC_HOME%\bin\dlc.cmd" >nul
for %%A in ("%DLC_JAR%") do echo   Done. %%~zA bytes (%SOURCE%).
if "%SOURCE%"=="legacy repository bootstrap" echo   Run 'polar upgrade' once more to install the GitHub Release asset.
rmdir /S /Q "%TEMP_DIR%" 2>nul
exit /b 0

:all_failed
echo   Error: Could not download a GitHub Release asset or bootstrap JAR.
if exist "%TEMP_DIR%" rmdir /S /Q "%TEMP_DIR%" 2>nul
exit /b 1
