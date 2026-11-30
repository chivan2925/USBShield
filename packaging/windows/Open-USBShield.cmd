@echo off
"%~dp0tools\powershell\pwsh.exe" -NoProfile -File "%~dp0Start-USBShield.ps1" -CaFile "%ProgramData%\USBShield\pki\central-ca.pem"
if errorlevel 1 pause
