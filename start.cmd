@echo off
setlocal EnableExtensions DisableDelayedExpansion
pushd "%~dp0" || exit /b 1
where.exe node.exe >nul 2>nul
if errorlevel 1 (
  echo Please install Node.js 22.12 or later and reopen start.cmd.
  set "result=1"
  goto done
)
node.exe scripts\start.mjs %*
set "result=%errorlevel%"
:done
popd
if not "%result%"=="0" if not defined CI pause
exit /b %result%
