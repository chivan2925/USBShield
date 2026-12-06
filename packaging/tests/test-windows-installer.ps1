#requires -Version 7.4
[CmdletBinding()]
param([ValidateSet('All','Parse','Policy')][string]$Mode = 'All')

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$windowsPackaging = Join-Path $PSScriptRoot '../windows'
$installer = Join-Path $windowsPackaging 'Install-USBShield.ps1'
$pwsh = Join-Path $PSHOME 'pwsh.exe'

function Invoke-SetupProbe([Diagnostics.ProcessStartInfo]$StartInfo) {
    $StartInfo.UseShellExecute = $false
    $StartInfo.RedirectStandardInput = $true
    $StartInfo.RedirectStandardOutput = $true
    $StartInfo.RedirectStandardError = $true
    $process = [Diagnostics.Process]::Start($StartInfo)
    try {
        # Keep the redirected pipe open so a stray Read-Host hits the timeout.
        $output = $process.StandardOutput.ReadToEndAsync()
        $errors = $process.StandardError.ReadToEndAsync()
        if (-not $process.WaitForExit(60000)) {
            $process.Kill($true)
            $process.WaitForExit()
            throw 'Windows installer probe timed out after 60 seconds.'
        }
        [pscustomobject]@{ ExitCode = $process.ExitCode; Output = $output.Result; Errors = $errors.Result }
    } finally {
        $process.StandardInput.Dispose()
        $process.Dispose()
    }
}

if ($Mode -ne 'Policy') {
    foreach ($name in @('Install-USBShield.ps1','New-USBShieldAdmin.ps1','Build-USBShieldInstaller.ps1')) {
        $tokens = $null
        $errors = $null
        $ast = [Management.Automation.Language.Parser]::ParseFile(
            (Join-Path $windowsPackaging $name), [ref]$tokens, [ref]$errors)
        if ($errors.Count -ne 0) { throw "PowerShell syntax failed for ${name}: $($errors[0].Message)" }
        if ($name -eq 'Install-USBShield.ps1') {
            $parameters = $ast.ParamBlock.Parameters.Name.VariablePath.UserPath
            if ('LogId' -notin $parameters -or 'PauseOnExit' -notin $parameters) {
                throw 'The installer must expose LogId and PauseOnExit.'
            }
        }
    }
    Write-Host 'Windows installer scripts passed PowerShell parsing and parameter checks.'
}
if ($Mode -eq 'Parse') { return }

if ($Mode -eq 'All') {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    try {
        $principal = [Security.Principal.WindowsPrincipal]::new($identity)
        if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
            throw 'The missing-payload probe requires an elevated Windows runner.'
        }
    } finally { $identity.Dispose() }
    if (Test-Path -LiteralPath (Join-Path $windowsPackaging 'payload')) {
        throw 'The missing-payload probe requires a checkout without a payload.'
    }
    $logId = [guid]::NewGuid().ToString('D')
    $log = Join-Path ([Environment]::GetFolderPath('CommonApplicationData')) "USBShield-setup-logs/setup-$logId.log"
    $start = [Diagnostics.ProcessStartInfo]::new($pwsh)
    foreach ($argument in @('-NoProfile','-File',$installer,'-CentralAddress','203.0.113.1',
                            '-AgentCidr','203.0.113.0/24','-LogId',$logId,'-PauseOnExit')) {
        $start.ArgumentList.Add($argument)
    }
    try {
        $probe = Invoke-SetupProbe $start
        if ($probe.ExitCode -ne 10) { throw "Expected missing payload exit 10, observed $($probe.ExitCode)." }
        if (-not (Test-Path -LiteralPath $log -PathType Leaf) -or
                (Get-Content -LiteralPath $log -Raw) -notmatch 'ERROR: [^\r\n]*payload') {
            throw 'Expected a transcript containing the missing payload error.'
        }
        Write-Host 'Elevated missing-payload probe passed (exit 10, redirected input, error logged).'
    } finally {
        if (Test-Path -LiteralPath $log -PathType Leaf) { Remove-Item -LiteralPath $log }
    }
}

$work = [IO.Directory]::CreateTempSubdirectory('usbshield-installer-test-').FullName
$copy = Join-Path $work 'Install-USBShield.ps1'
$launcher = Join-Path $work 'Install-USBShield.cmd'
$payload = Join-Path $work 'payload'
$tools = Join-Path $payload 'tools'
$pwshJunction = Join-Path $tools 'powershell'
try {
    Copy-Item -LiteralPath $installer -Destination $copy
    Copy-Item -LiteralPath (Join-Path $windowsPackaging 'Install-USBShield.cmd') -Destination $launcher
    Set-Content -LiteralPath $copy -Stream Zone.Identifier -Value "[ZoneTransfer]`r`nZoneId=3"
    $start = [Diagnostics.ProcessStartInfo]::new($pwsh)
    foreach ($argument in @('-NoProfile','-ExecutionPolicy','RemoteSigned','-File',$copy)) {
        $start.ArgumentList.Add($argument)
    }
    $policyProbe = Invoke-SetupProbe $start
    Write-Host "RemoteSigned pwsh -File exit code = $($policyProbe.ExitCode)"
    if ($policyProbe.ExitCode -ne 1 -or $policyProbe.Errors -notmatch 'SecurityError|PSSecurityException|UnauthorizedAccess') {
        throw 'Expected RemoteSigned to block the ZoneId=3 script with exit 1.'
    }

    New-Item -ItemType Directory -Path $tools -Force | Out-Null
    New-Item -ItemType Junction -Path $pwshJunction -Target $PSHOME | Out-Null
    $start = [Diagnostics.ProcessStartInfo]::new($env:ComSpec)
    $start.Arguments = '/d /s /c ""{0}" < NUL"' -f $launcher
    $start.Environment['PSExecutionPolicyPreference'] = 'RemoteSigned'
    $start.Environment['ERRORLEVEL'] = '0'
    $cmdProbe = Invoke-SetupProbe $start
    if ($cmdProbe.ExitCode -ne $policyProbe.ExitCode -or $cmdProbe.Output -notmatch 'checksum.*unblock') {
        throw "Launcher did not retain the execution policy status and guidance (exit $($cmdProbe.ExitCode)).`n$($cmdProbe.Output)$($cmdProbe.Errors)"
    }
    Write-Host 'Launcher preserved exit 1 and showed checksum/unblock guidance.'

    Remove-Item -LiteralPath $copy -Stream Zone.Identifier
    $start.StandardOutputEncoding = [Text.Encoding]::UTF8
    $expectedMessages = @{
        3 = 'Đã hủy xác nhận quyền Windows'
        4 = 'checksum.*unblock'
        10 = 'Xem log ở đường dẫn phía trên'
    }
    foreach ($code in @(3,4,10)) {
        Set-Content -LiteralPath $copy -Value "exit $code"
        $cmdProbe = Invoke-SetupProbe $start
        if ($cmdProbe.ExitCode -ne $code -or $cmdProbe.Output -notmatch $expectedMessages[$code]) {
            throw "Launcher did not retain exit $code and its guidance (exit $($cmdProbe.ExitCode)).`n$($cmdProbe.Output)$($cmdProbe.Errors)"
        }
    }
    Write-Host 'Launcher preserved synthetic exits 3, 4 and 10 and showed the corresponding guidance.'
} finally {
    foreach ($path in @($pwshJunction,$tools,$payload,$launcher,$copy,$work)) {
        if (Test-Path -LiteralPath $path) { Remove-Item -LiteralPath $path }
    }
}
