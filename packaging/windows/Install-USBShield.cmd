@echo off
setlocal
set "ERRORLEVEL="
"%~dp0payload\tools\powershell\pwsh.exe" -NoProfile -File "%~dp0Install-USBShield.ps1" %*
set "setupExit=%ERRORLEVEL%"
if "%setupExit%"=="0" exit /b 0

if "%setupExit%"=="1" goto blocked
if "%setupExit%"=="4" goto blocked
set "setupCodePage="
for /f "tokens=2 delims=:" %%C in ('"%SystemRoot%\System32\chcp.com"') do for /f %%P in ("%%C") do set "setupCodePage=%%P"
"%SystemRoot%\System32\chcp.com" 65001 >nul
if "%setupExit%"=="3" echo Đã hủy xác nhận quyền Windows
if "%setupExit%"=="10" echo Xem log ở đường dẫn phía trên
if defined setupCodePage "%SystemRoot%\System32\chcp.com" "%setupCodePage%" >nul
goto wait

:blocked
echo If Windows blocked a downloaded script, verify the ZIP checksum, unblock the ZIP in Properties, then extract it to a new folder.

:wait
pause
exit /b %setupExit%
