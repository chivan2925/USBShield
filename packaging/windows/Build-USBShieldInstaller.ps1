#requires -Version 7.4
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$CentralBundleDirectory,
    [Parameter(Mandatory)][string]$WinSwExe,
    [Parameter(Mandatory)][ValidatePattern('^[0-9a-fA-F]{64}$')][string]$WinSwSha256,
    [Parameter(Mandatory)][string]$WinSwLicense,
    [Parameter(Mandatory)][string]$VcRedistExe,
    [string]$PostgresHome = 'C:\Program Files\PostgreSQL\18',
    [string]$NginxHome = 'C:\nginx',
    [string]$PowerShellHome = $PSHOME,
    [string]$JdkHome = $env:JAVA_HOME,
    [string]$AgentManifest,
    [string]$OutputDirectory
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
if (-not $AgentManifest) { $AgentManifest = Join-Path $root 'packaging/dist/usbshield-agent.release.json' }
if (-not $OutputDirectory) { $OutputDirectory = Join-Path $root 'target/r1-installer' }
$agentReceipt = Get-Item -LiteralPath $AgentManifest
$agent = Get-Content -LiteralPath $agentReceipt.FullName -Raw | ConvertFrom-Json
if ($agent.filename -cnotmatch '^usbshield-agent_1\.0\.0\+build[0-9]{17}_amd64\.deb$') { throw 'Invalid Agent release filename.' }
$agentPackage = Join-Path $agentReceipt.DirectoryName $agent.filename
if ((Get-FileHash -LiteralPath $agentPackage).Hash -ine $agent.sha256) { throw 'Wrong Agent package checksum.' }
if ((Get-FileHash -LiteralPath $WinSwExe).Hash -ine $WinSwSha256) { throw 'Wrong WinSW checksum.' }
$vcRuntime = Get-AuthenticodeSignature -LiteralPath $VcRedistExe
if ($vcRuntime.Status -ne 'Valid' -or $vcRuntime.SignerCertificate.Subject -notmatch '(?:^|, )O=Microsoft Corporation(?:,|$)') {
    throw 'Supply the signed Microsoft Visual C++ x64 Redistributable.'
}
if (-not $JdkHome) { throw 'Set -JdkHome to a full JDK 21.' }
if ((Get-Content -LiteralPath (Join-Path $JdkHome 'release') -Raw) -notmatch '(?m)^JAVA_VERSION="21[."]') { throw 'JDK 21 required.' }

$stamp = [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssfffZ')
$installer = Join-Path $OutputDirectory "USBShield-R1-$stamp"
$payload = Join-Path $installer 'payload'
$tools = Join-Path $payload 'tools'
$licenses = Join-Path $payload 'licenses'
New-Item -ItemType Directory -Path $payload,$tools,$licenses | Out-Null

foreach ($item in @('USBShield','usbshield-admin-server.jar','Start-USBShield.ps1','usbshield-https-acl.conf.example')) {
    Copy-Item -LiteralPath (Join-Path $CentralBundleDirectory $item) -Destination $payload -Recurse
}
foreach ($item in @('Open-USBShield.cmd','Start-Database.ps1','New-USBShieldAdmin.ps1')) {
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot $item) -Destination $payload
}
foreach ($item in @('Install-USBShield.cmd','Install-USBShield.ps1')) {
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot $item) -Destination $installer
}
$postgres = Join-Path $tools 'postgres'
$nginx = Join-Path $tools 'nginx'
$powershell = Join-Path $tools 'powershell'
New-Item -ItemType Directory -Path $postgres,$nginx | Out-Null
foreach ($item in @('bin','lib','share')) {
    Copy-Item -LiteralPath (Join-Path $PostgresHome $item) -Destination $postgres -Recurse
}
Copy-Item -LiteralPath (Join-Path $PostgresHome 'server_license.txt') -Destination (Join-Path $licenses 'PostgreSQL.txt')
Copy-Item -LiteralPath (Join-Path $NginxHome 'nginx.exe') -Destination $nginx
Copy-Item -LiteralPath (Join-Path $NginxHome 'docs/LICENSE') -Destination (Join-Path $licenses 'Nginx.txt')
Copy-Item -LiteralPath $PowerShellHome -Destination $powershell -Recurse
Copy-Item -LiteralPath $WinSwExe -Destination (Join-Path $tools 'WinSW.exe')
Copy-Item -LiteralPath $VcRedistExe -Destination (Join-Path $tools 'vc_redist.x64.exe')
Copy-Item -LiteralPath $WinSwLicense -Destination (Join-Path $licenses 'WinSW.txt')
& (Join-Path $JdkHome 'bin/jlink.exe') --add-modules java.se,jdk.crypto.ec,jdk.management,jdk.unsupported `
    --no-header-files --no-man-pages --strip-debug --output (Join-Path $tools 'java')
if ($LASTEXITCODE -ne 0) { throw 'Could not build the Central Java runtime.' }

$client = Join-Path $payload 'agent'
New-Item -ItemType Directory -Path $client | Out-Null
Copy-Item -LiteralPath $agentPackage -Destination $client
Copy-Item -LiteralPath $agentReceipt.FullName -Destination (Join-Path $client 'usbshield-agent.release.json')
foreach ($item in @('Deploy-USBShieldAgent.ps1','deploy-agent.sh')) {
    Copy-Item -LiteralPath (Join-Path $root "packaging/scripts/$item") -Destination $client
}
$files = Get-ChildItem -LiteralPath $payload -File -Recurse | Sort-Object FullName | ForEach-Object {
    [ordered]@{ path = [IO.Path]::GetRelativePath($payload, $_.FullName); sha256 = (Get-FileHash -LiteralPath $_.FullName).Hash }
}
$files | ConvertTo-Json -Depth 3 | Set-Content -LiteralPath (Join-Path $installer 'payload-manifest.json') -Encoding utf8NoBOM
$zip = "$installer.zip"
[IO.Compression.ZipFile]::CreateFromDirectory($installer, $zip, 'Optimal', $true)
(Get-FileHash -LiteralPath $zip).Hash | Set-Content -LiteralPath "$zip.sha256" -Encoding ascii
Write-Host "Installer: $zip"
