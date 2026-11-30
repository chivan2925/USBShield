#requires -Version 7.4
param([Parameter(Mandatory)][string]$Bin, [Parameter(Mandatory)][string]$Data,
      [Parameter(Mandatory)][string]$BootstrapPasswordFile)
$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath (Join-Path $Data 'PG_VERSION'))) {
    & (Join-Path $Bin 'initdb.exe') -D $Data -U usbshield_bootstrap -A scram-sha-256 -E UTF8 --locale=C "--pwfile=$BootstrapPasswordFile"
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}
& (Join-Path $Bin 'postgres.exe') -D $Data -h 127.0.0.1 -p 15432
exit $LASTEXITCODE
