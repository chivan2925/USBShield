#requires -Version 7.4
[CmdletBinding()]
param([switch]$OpenForm)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$env:PSModulePath = Join-Path $PSHOME 'Modules'

try {
    $app = Join-Path ([Environment]::GetFolderPath('ProgramFiles')) 'USBShield'
    if ($PSScriptRoot -ine $app) { exit 10 }
    if ($OpenForm) {
        Start-Process -FilePath (Join-Path $app 'USBShield/USBShield.exe') -Verb RunAs `
            -ArgumentList '--create-admin' -WorkingDirectory $app
        exit 0
    }

    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    try {
        $principal = [Security.Principal.WindowsPrincipal]::new($identity)
        if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { exit 10 }
    } finally { $identity.Dispose() }

    $storage = Join-Path ([Environment]::GetFolderPath('CommonApplicationData')) 'USBShield'
    $backend = Join-Path $storage 'backend'
    $maintenance = Get-Item -LiteralPath (Join-Path $storage 'maintenance') -ErrorAction SilentlyContinue
    if (-not $maintenance -or -not $maintenance.PSIsContainer -or
            $maintenance.Attributes.HasFlag([IO.FileAttributes]::ReparsePoint)) { exit 12 }
    if ((Get-Service -Name USBShieldPostgreSQL,USBShieldServer | Where-Object Status -ne Running)) { exit 12 }
    [xml]$server = Get-Content -LiteralPath (Join-Path $backend 'USBShieldServer.xml') -Raw
    $database = @{}
    foreach ($entry in $server.service.env) { $database[$entry.name] = $entry.value }
    if ($database.USBSHIELD_DB_URL -cne 'jdbc:postgresql://127.0.0.1:15432/usbshield' -or
            $database.USBSHIELD_DB_USERNAME -cne 'usbshield' -or
            $database.USBSHIELD_DB_PASSWORD -cnotmatch '^[0-9A-F]{64}$') { exit 12 }

    [Console]::InputEncoding = [Text.Encoding]::UTF8
    $request = [Console]::In.ReadToEnd() | ConvertFrom-Json -Depth 3
    if ($request.username -isnot [string] -or $request.password -isnot [string]) { exit 1 }

    # The existing non-web maintenance profile owns the transaction and credential validation.
    $processInfo = [Diagnostics.ProcessStartInfo]::new((Join-Path $app 'tools/java/bin/java.exe'))
    $processInfo.WorkingDirectory = $maintenance.FullName
    $processInfo.UseShellExecute = $false
    $processInfo.CreateNoWindow = $true
    foreach ($argument in @('-jar',(Join-Path $app 'usbshield-admin-server.jar'),
            '--spring.profiles.active=prod,admin-provision','--spring.config.location=classpath:/')) {
        [void]$processInfo.ArgumentList.Add($argument)
    }
    $processInfo.Environment.Clear()
    $processInfo.Environment['SystemRoot'] = [Environment]::GetFolderPath('Windows')
    $processInfo.Environment['TEMP'] = $maintenance.FullName
    $processInfo.Environment['TMP'] = $maintenance.FullName
    foreach ($key in @('USBSHIELD_DB_URL','USBSHIELD_DB_USERNAME','USBSHIELD_DB_PASSWORD')) {
        $processInfo.Environment[$key] = $database[$key]
    }
    $processInfo.Environment['USBSHIELD_ADMIN_PROVISION_USERNAME'] = $request.username
    $processInfo.Environment['USBSHIELD_ADMIN_PROVISION_PASSWORD'] = $request.password
    $process = [Diagnostics.Process]::Start($processInfo)
    try {
        if (-not $process.WaitForExit(65000)) {
            $process.Kill($true)
            exit 13
        }
        exit $process.ExitCode
    } finally {
        $process.Dispose()
        $processInfo.Environment.Clear()
    }
} catch {
    exit 1
}
