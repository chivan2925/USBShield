@echo off
setlocal
"%~dp0payload\tools\powershell\pwsh.exe" -NoProfile -File "%~dp0Install-USBShield.ps1" %*
if errorlevel 1 pause
