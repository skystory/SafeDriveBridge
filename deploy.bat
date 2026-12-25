@echo off
rem SafeDriveBridge deploy (double-click or: deploy.bat -Version 1.0.1 -Release)
chcp 65001 >nul
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0deploy.ps1" %*
if errorlevel 1 pause
