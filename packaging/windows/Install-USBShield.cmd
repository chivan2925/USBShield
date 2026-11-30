@echo off
setlocal
"%~dp0payload\tools\powershell\pwsh.exe" -NoProfile -File "%~dp0Install-USBShield.ps1" %*
if errorlevel 1 (
    echo If Windows blocked a downloaded script, verify the ZIP checksum, unblock the ZIP in Properties, then extract it to a new folder.
    pause
    exit /b 1
)
