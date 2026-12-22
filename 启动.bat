@echo off
rem Thin launcher: keep this file pure ASCII, all logic lives in start.ps1 (UTF-8)
setlocal
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "start.ps1" %*
if errorlevel 1 pause
