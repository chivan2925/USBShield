#requires -Version 7.4
[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [ValidatePattern('^[a-z_][a-z0-9_-]*@[A-Za-z0-9][A-Za-z0-9.-]*$')]
    [string]$SshTarget,
    [string]$ReleaseManifest,
    [string]$CaFile = (Join-Path $env:ProgramData 'USBShield/pki/central-ca.pem'),
    [string]$CentralAddress
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

if (-not $ReleaseManifest) {
    $beside = Join-Path $PSScriptRoot 'usbshield-agent.release.json'
    $ReleaseManifest = if (Test-Path -LiteralPath $beside) { $beside }
        else { Join-Path $PSScriptRoot '../dist/usbshield-agent.release.json' }
}
$deploy = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'deploy-agent.sh')).Path
$ca = (Resolve-Path -LiteralPath $CaFile).Path
$receipt = Get-Item -LiteralPath $ReleaseManifest
$release = Get-Content -LiteralPath $receipt.FullName -Raw | ConvertFrom-Json
if ($release.filename -cnotmatch '^usbshield-agent_1\.0\.0\+build[0-9]{17}_amd64\.deb$' -or
        $release.sha256 -notmatch '^[0-9a-f]{64}$') {
    throw 'Agent release manifest is invalid.'
}
$package = Join-Path $receipt.DirectoryName $release.filename
$digest = (Get-FileHash -LiteralPath $package -Algorithm SHA256).Hash.ToLowerInvariant()
if ($digest -cne $release.sha256.ToLowerInvariant()) { throw 'Agent package SHA-256 differs from the manifest.' }

if (-not $CentralAddress) {
    $site = Join-Path $env:ProgramData 'USBShield/site.json'
    if (Test-Path -LiteralPath $site) {
        $CentralAddress = (Get-Content -LiteralPath $site -Raw | ConvertFrom-Json).centralAddress
    }
}
if ($CentralAddress) {
    $parsed = $null
    if (-not [Net.IPAddress]::TryParse($CentralAddress, [ref]$parsed) -or
            $parsed.AddressFamily -ne [Net.Sockets.AddressFamily]::InterNetwork -or
            $parsed.ToString() -cne $CentralAddress -or [Net.IPAddress]::IsLoopback($parsed) -or
            $parsed.Equals([Net.IPAddress]::Any)) {
        throw 'CentralAddress must be the Central LAN IPv4 address.'
    }
} else {
    $CentralAddress = '-'
}

$ssh = (Get-Command ssh.exe -CommandType Application | Select-Object -First 1).Source
$scp = (Get-Command scp.exe -CommandType Application | Select-Object -First 1).Source
$sshOptions = @('-o','StrictHostKeyChecking=ask','-o','ConnectTimeout=10')
$folder = (& $ssh @sshOptions $SshTarget 'mktemp -d /tmp/usbshield-deploy.XXXXXXXX' | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $folder -cnotmatch '^/tmp/usbshield-deploy\.[A-Za-z0-9]+$') {
    throw 'Could not create a private upload directory on Ubuntu.'
}
try {
    $uploads = @{
        'usbshield-agent.deb' = $package
        'central-ca.pem' = $ca
        'deploy-agent.sh' = $deploy
    }
    foreach ($upload in $uploads.GetEnumerator()) {
        & $scp @sshOptions $upload.Value ("${SshTarget}:${folder}/" + $upload.Key)
        if ($LASTEXITCODE -ne 0) { throw "Failed to upload $($upload.Key)." }
    }
    # Keep stdout attached to the terminal so sudo and enrollment prompts show immediately.
    & $ssh @sshOptions -tt $SshTarget "sudo /bin/bash '$folder/deploy-agent.sh' deploy '$folder' '$CentralAddress' '$digest'"
    if ($LASTEXITCODE -ne 0) { throw 'Ubuntu Agent installation or verification failed.' }
} finally {
    & $ssh @sshOptions $SshTarget "rm -f -- '$folder/usbshield-agent.deb' '$folder/central-ca.pem' '$folder/deploy-agent.sh'; rmdir -- '$folder'"
}
