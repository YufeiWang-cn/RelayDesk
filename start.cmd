@echo off
setlocal EnableExtensions DisableDelayedExpansion
pushd "%~dp0" || exit /b 1
node.exe -e "require('node:timers/promises')" >nul 2>nul
if errorlevel 1 goto missing
node.exe scripts\start.mjs %*
set "result=%errorlevel%"
goto done
:missing
for /f "tokens=2 delims=:" %%C in ('chcp') do set "page=%%C"
chcp 65001 >nul
type scripts\node-required.txt 1>&2
if defined page chcp %page% >nul
set "result=1"
:done
popd
if not "%result%"=="0" if not defined CI pause
exit /b %result%
