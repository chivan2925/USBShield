#requires -Version 7.6
<#
.SYNOPSIS
    Canonical USBShield Windows verification: executable Central JAR, native Desktop/API,
    source contracts and (unless -AdminOnly) Agent + Windows-built DEB.
.DESCRIPTION
    Central integration tests use PostgreSQL usbshield_test with random schemas.
    Desktop tests load the FXML and exercise the HTTPS client with a synthetic loopback fixture.
    The live gate runs the packaged launcher, Central and Nginx on loopback.
.EXAMPLE
    .\packaging\tests\verify-windows.ps1
.EXAMPLE
    .\packaging\tests\verify-windows.ps1 -AdminOnly
.EXAMPLE
    .\packaging\tests\verify-windows.ps1 -SkipBundle
#>
[CmdletBinding()]
param(
    [switch]$SkipTests,
    [switch]$SkipBundle,
    [switch]$SkipLive,
    [switch]$SkipDebBuild,
    [switch]$AdminOnly,
    [string]$NginxPath = 'C:/nginx/nginx.exe',
    [string]$OpenSslPath = 'C:/Program Files/Git/usr/bin/openssl.exe',
    [string]$PsqlPath = 'C:/Program Files/PostgreSQL/18/bin/psql.exe',
    [string]$RevokeHelperPath,
    [string]$FileMonitorPath
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
if (-not $IsWindows -or $PSVersionTable.PSEdition -ne 'Core') {
    throw 'Run with PowerShell 7.6+ on Windows.'
}
$root = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
if (-not $RevokeHelperPath) { $RevokeHelperPath = Join-Path $root 'target/usbshield-revoke-helper/usbshield-revoke-helper' }
if (-not $FileMonitorPath) { $FileMonitorPath = Join-Path $root 'target/usbshield-file-monitor/usbshield-file-monitor' }
$serverJar = Join-Path $root 'admin-server/target/usbshield-admin-server.jar'
$builder = Join-Path $root 'packaging/scripts/build-deb.ps1'
$debManifest = Join-Path $root 'packaging/dist/usbshield-agent.release.json'
$phase = 'startup'
$results = [System.Collections.Generic.List[string]]::new()
$savedProdVars = @{}

function Set-Phase([string]$Name) {
    $script:phase = $Name
    Write-Host "`n=== $Name ===" -ForegroundColor Cyan
    $script:results.Add($Name)
}
function Assert-True([bool]$Condition, [string]$Description) {
    if (-not $Condition) { throw "FAIL: $Description" }
    Write-Host "[OK] $Description" -ForegroundColor Green
}
function Require-Command([string[]]$Names) {
    foreach ($name in $Names) {
        $command = Get-Command -Name $name -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($null -ne $command) { return $command.Source }
    }
    throw "Required executable missing: $($Names -join ', ')"
}
function Invoke-Checked([string]$Name, [string]$Executable, [string[]]$Arguments) {
    Set-Phase $Name
    Push-Location -LiteralPath $root
    try {
        $global:LASTEXITCODE = 0
        & $Executable @Arguments
        if ($LASTEXITCODE -ne 0) { throw "$Name returned exit code $LASTEXITCODE" }
    } finally { Pop-Location }
}
function Source-Contains([string]$Relative, [string]$Fragment) {
    $path = Join-Path $root $Relative
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "Missing required source: $Relative" }
    if (-not [System.IO.File]::ReadAllText($path).Contains($Fragment)) {
        throw "Source contract $Relative missing expected fragment: $Fragment"
    }
}
function Protect-ProductionDb() {
    # Tests must never inherit a prod datasource through a PowerShell shell.
    foreach ($item in (Get-ChildItem Env:)) {
        if ($item.Name -match '^(USBSHIELD_DB_|SPRING_DATASOURCE_|SPRING_FLYWAY_|SPRING_JPA_|SPRING_SQL_|SPRING_PROFILES_ACTIVE$|SPRING_CONFIG_|SPRING_APPLICATION_JSON$|FLYWAY_)') {
            $script:savedProdVars[$item.Name] = $item.Value
            [System.Environment]::SetEnvironmentVariable($item.Name, $null, 'Process')
        }
    }
}
function Assert-TestDbSettings() {
    Assert-True ($env:USBSHIELD_TEST_DB_USERNAME -ceq 'usbshield_test') 'Isolated test DB role is usbshield_test'
    Assert-True (-not [string]::IsNullOrWhiteSpace($env:USBSHIELD_TEST_DB_PASSWORD) -and
        $env:USBSHIELD_TEST_DB_PASSWORD -cne 'REPLACE_WITH_YOUR_TEST_PASSWORD') 'USBSHIELD_TEST_DB_PASSWORD provided'
    $hostName = if ($env:USBSHIELD_TEST_DB_HOST) { $env:USBSHIELD_TEST_DB_HOST } else { '127.0.0.1' }
    $port = if ($env:USBSHIELD_TEST_DB_PORT) { $env:USBSHIELD_TEST_DB_PORT } else { '5432' }
    Assert-True ($hostName -match '^[A-Za-z0-9_.-]+$' -and $port -match '^\d{1,5}$' -and
        [int]$port -ge 1 -and [int]$port -le 65535) 'Test PostgreSQL host and port format'
}
function Assert-JarContents([string]$JarPath, [string]$JarTool) {
    Assert-True (Test-Path -LiteralPath $JarPath -PathType Leaf) 'Admin executable JAR exists'
    $global:LASTEXITCODE = 0
    $items = @(& $JarTool tf $JarPath)
    if ($LASTEXITCODE -ne 0) { throw 'jar tf failed' }
    foreach ($required in @(
        'org/springframework/boot/loader/launch/JarLauncher.class',
        'BOOT-INF/classes/com/group/usbshield/server/UsbShieldServerApplication.class',
        'BOOT-INF/classes/db/migration/V1__initial_postgresql_schema.sql',
        'BOOT-INF/classes/db/migration/V2__admin_session_and_usbguard_health.sql',
        'BOOT-INF/classes/db/migration/V3__workspace_boundary.sql',
        'BOOT-INF/classes/db/migration/V10__remove_file_activity.sql',
        'BOOT-INF/classes/db/migration/V11__link_usb_events_to_revoke_obligations.sql'
    )) {
        Assert-True ($items -ccontains $required) "JAR includes $required"
    }
    $webAssets = @($items | Where-Object { $_ -like 'BOOT-INF/classes/static/*' -or $_ -like '*swagger-ui-*.jar' })
    Assert-True ($webAssets.Count -eq 0) 'Admin JAR has no Web UI assets'
}
function Get-ArEntries([string]$File) {
    $entries = @{}
    $reader = [System.IO.BinaryReader]::new([System.IO.File]::OpenRead($File))
    try {
        $magic = [System.Text.Encoding]::ASCII.GetString($reader.ReadBytes(8))
        if ($magic -cne "!<arch>`n") { throw 'Invalid Debian ar header' }
        while ($reader.BaseStream.Position -lt $reader.BaseStream.Length) {
            $head = $reader.ReadBytes(60)
            if ($head.Length -ne 60) { throw 'Truncated .deb ar header' }
            $header = [System.Text.Encoding]::ASCII.GetString($head)
            if (-not $header.EndsWith('`' + "`n")) { throw 'Invalid ar record terminator' }
            $name = $header.Substring(0, 16).Trim().TrimEnd('/')
            [long]$size = 0
            if (-not [long]::TryParse($header.Substring(48, 10).Trim(), [ref]$size) -or $size -lt 0 -or $size -gt 512MB) {
                throw 'Invalid ar member size'
            }
            if ($entries.ContainsKey($name)) { throw 'Duplicate ar entry' }
            $bytes = $reader.ReadBytes([int]$size)
            if ($bytes.Length -ne $size) { throw 'Truncated ar entry' }
            $entries[$name] = $bytes
            if ($size % 2 -ne 0 -and $reader.ReadByte() -ne 10) { throw 'Bad ar alignment padding' }
        }
    } finally { $reader.Dispose() }
    $memberNames = @($entries.Keys | Sort-Object)
    Assert-True (($memberNames -join ',') -ceq 'control.tar.gz,data.tar.gz,debian-binary') 'DEB required archive members'
    Assert-True ([System.Text.Encoding]::ASCII.GetString($entries['debian-binary']) -ceq "2.0`n") 'Debian format 2.0'
    return $entries
}
function Get-TarEntries([byte[]]$Compressed) {
    $files = @{}
    $memory = [System.IO.MemoryStream]::new($Compressed, $false)
    $gzip = [System.IO.Compression.GZipStream]::new($memory, [System.IO.Compression.CompressionMode]::Decompress)
    $tar = [System.Formats.Tar.TarReader]::new($gzip)
    try {
        while ($null -ne ($entry = $tar.GetNextEntry())) {
            if ($entry.EntryType -eq [System.Formats.Tar.TarEntryType]::Directory) { continue }
            $path = $entry.Name -replace '^\./', ''
            if ($path -match '(^/|^\.\.|/\.\./|\\|^[A-Za-z]:)' -or $files.ContainsKey($path)) {
                throw "Unsafe or duplicate tar path: $path"
            }
            if ($entry.Uid -ne 0 -or $entry.Gid -ne 0) { throw "Non-root package ownership: $path" }
            $content = [System.IO.MemoryStream]::new()
            if ($null -eq $entry.DataStream) { throw "Missing tar content: $path" }
            $entry.DataStream.CopyTo($content)
            $files[$path] = [pscustomobject]@{
                Bytes = $content.ToArray()
                Mode = ([int]$entry.Mode -band 0x0FFF)
            }
            $content.Dispose()
        }
    } finally { $tar.Dispose(); $gzip.Dispose(); $memory.Dispose() }
    return $files
}
function Expected-DebBytes([string]$Source, [bool]$Text, [string]$Version) {
    $path = if ([IO.Path]::IsPathFullyQualified($Source)) { $Source } else { Join-Path $root $Source }
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "Missing DEB input: $Source" }
    if (-not $Text) { return ,([System.IO.File]::ReadAllBytes($path)) }
    $value = [System.IO.File]::ReadAllText($path).Replace("`r`n", "`n").Replace("`r", "`n")
    if ($Source -eq 'packaging/agent-deb/DEBIAN/control') {
        $value = $value.Replace('Version: 1.0.0', "Version: $Version")
    }
    return ,([System.Text.UTF8Encoding]::new($false).GetBytes($value))
}
function Assert-DebSource([hashtable]$Archive, [string]$Entry, [string]$Source, [string]$Mode,
                           [bool]$IsText, [string]$Version) {
    Assert-True ($Archive.ContainsKey($Entry)) "Archive has $Entry"
    Assert-True ($Archive[$Entry].Mode -eq [Convert]::ToInt32($Mode, 8)) "Archive mode $Entry = $Mode"
    $expected = Expected-DebBytes $Source $IsText $Version
    $actual = $Archive[$Entry].Bytes
    Assert-True ($actual.Length -eq $expected.Length -and
        [Convert]::ToHexString([System.Security.Cryptography.SHA256]::HashData($actual)) -ceq
        [Convert]::ToHexString([System.Security.Cryptography.SHA256]::HashData($expected))) "Archive payload matches source $Entry"
}
function Assert-DebPackage() {
    Set-Phase 'Inspect Windows-built Agent DEB'
    Assert-True (Test-Path -LiteralPath $debManifest -PathType Leaf) 'Agent release manifest exists'
    $manifest = Get-Content -LiteralPath $debManifest -Raw | ConvertFrom-Json
    Assert-True ($manifest.version -match '^1\.0\.0\+build[0-9]{17}$') 'Agent release version format'
    Assert-True ($manifest.filename -ceq "usbshield-agent_$($manifest.version)_amd64.deb" -and
        $manifest.filename -notmatch '[/\\]') 'Agent release filename is safe and matches version'
    $deb = Join-Path $root "packaging/dist/$($manifest.filename)"
    Assert-True (Test-Path -LiteralPath $deb -PathType Leaf) 'Agent .deb exists'
    Assert-True ((Get-FileHash -LiteralPath $deb -Algorithm SHA256).Hash.ToLowerInvariant() -ceq
        ([string]$manifest.sha256).ToLowerInvariant()) 'Agent .deb SHA-256 matches manifest'
    $git = Require-Command @('git.exe','git')
    $head = (& $git -C $root rev-parse HEAD).Trim()
    if ($LASTEXITCODE -ne 0) { throw 'Unable to determine Git HEAD' }
    Assert-True ($manifest.gitHead -ceq $head) 'Agent manifest commit matches checkout'
    $ar = Get-ArEntries $deb
    $control = Get-TarEntries $ar['control.tar.gz']
    $data = Get-TarEntries $ar['data.tar.gz']
    # Keep the original verifier's exact-content and mode guarantees.
    $controlExpected = @(
        @('control','packaging/agent-deb/DEBIAN/control','0644',$true),
        @('postinst','packaging/agent-deb/DEBIAN/postinst','0755',$true),
        @('prerm','packaging/agent-deb/DEBIAN/prerm','0755',$true),
        @('postrm','packaging/agent-deb/DEBIAN/postrm','0755',$true)
    )
    $dataExpected = @(
        @('opt/usbshield-agent/usbshield-agent.jar','client-agent/target/usbshield-agent.jar','0755',$false),
        @('opt/usbshield-agent/usbshield-notifier-launcher.sh','packaging/desktop/usbshield-notifier-launcher.sh','0755',$true),
        @('etc/usbshield-agent/application.yml','packaging/agent-deb/etc/usbshield-agent/application.yml','0640',$true),
        @('etc/usbshield-agent/rules-v0.1.conf','packaging/usbguard/rules-v0.1.conf','0644',$true),
        @('usr/lib/systemd/system/usbshield-agent.service','packaging/systemd/usbshield-agent.service','0644',$true),
        @('usr/libexec/usbshield/usbshield-revoke-helper',$RevokeHelperPath,'0755',$false),
        @('usr/libexec/usbshield/usbshield-file-monitor',$FileMonitorPath,'0755',$false),
        @('usr/lib/systemd/system/usbshield-file-monitor.service','packaging/file-monitor/usbshield-file-monitor.service','0644',$true),
        @('usr/lib/tmpfiles.d/usbshield-file-monitor.conf','packaging/file-monitor/usbshield-file-monitor.conf','0644',$true),
        @('usr/libexec/usbshield/usbshield-revoke-check','packaging/revoke-helper/usbshield-revoke-check.sh','0755',$true),
        @('usr/libexec/usbshield/usbshield-revoke.acl','packaging/revoke-helper/usbshield-revoke.acl','0644',$true),
        @('usr/lib/systemd/system/usbshield-revoke.socket','packaging/revoke-helper/usbshield-revoke.socket','0644',$true),
        @('usr/lib/systemd/system/usbshield-revoke@.service','packaging/revoke-helper/usbshield-revoke@.service','0644',$true),
        @('usr/libexec/usbshield/usbshield-boot-policy','packaging/usbguard/prepare-boot-policy.sh','0755',$true),
        @('usr/lib/systemd/system/usbguard.service.d/40-usbshield-boot-policy.conf','packaging/usbguard/40-usbshield-boot-policy.conf','0644',$true),
        @('etc/xdg/autostart/usbshield-notifier.desktop','packaging/desktop/usbshield-notifier.desktop','0644',$true)
    )
    Assert-True ($control.Count -eq $controlExpected.Count + 1) 'Control archive has exact expected number of entries'
    Assert-True ($data.Count -eq $dataExpected.Count) 'Data archive has exact expected number of entries'
    foreach ($item in $controlExpected) {
        Assert-DebSource $control $item[0] $item[1] $item[2] $item[3] $manifest.version
    }
    foreach ($item in $dataExpected) {
        Assert-DebSource $data $item[0] $item[1] $item[2] $item[3] $manifest.version
    }
    foreach ($path in @('control', 'postinst', 'prerm', 'postrm', 'md5sums')) {
        Assert-True ($control.ContainsKey($path)) "Control archive contains $path"
    }
    foreach ($path in @(
        'opt/usbshield-agent/usbshield-agent.jar',
        'etc/usbshield-agent/application.yml',
        'etc/usbshield-agent/rules-v0.1.conf',
        'usr/lib/systemd/system/usbshield-agent.service',
        'etc/xdg/autostart/usbshield-notifier.desktop'
    )) {
        Assert-True ($data.ContainsKey($path)) "Data archive contains $path"
    }
    foreach ($path in @('postinst','prerm','postrm')) {
        Assert-True ($control[$path].Mode -eq [Convert]::ToInt32('0755', 8)) "$path is executable"
    }
    $md5Map = @{}
    foreach ($line in ([System.Text.Encoding]::UTF8.GetString($control['md5sums'].Bytes) -split "`n")) {
        if (-not $line.Trim()) { continue }
        if ($line -notmatch '^([a-fA-F0-9]{32})  (.+)$') { throw 'Malformed package md5sums' }
        $md5Map[$Matches[2]] = $Matches[1].ToLowerInvariant()
    }
    Assert-True ($md5Map.Count -eq $data.Count) 'DEB md5sums covers all data files'
    foreach ($path in $data.Keys) {
        $actual = [Convert]::ToHexString([System.Security.Cryptography.MD5]::HashData($data[$path].Bytes)).ToLowerInvariant()
        Assert-True ($md5Map.ContainsKey($path) -and $md5Map[$path] -ceq $actual) "DEB integrity: $path"
    }
}

try {
    Set-Phase 'Windows prerequisites and source checks'
    Assert-True ('System.Formats.Tar.TarReader' -as [type] -ne $null) 'PowerShell TarReader available'
    $git = Require-Command @('git.exe','git')
    $mvn = Require-Command @('mvn.cmd','mvn')
    $jar = Require-Command @('jar.exe','jar')
    $java = Require-Command @('java.exe','java')
    $global:LASTEXITCODE = 0
    & $java -version
    if ($LASTEXITCODE -ne 0) { throw 'Java runtime failed.' }
    Invoke-Checked 'Unstaged whitespace check' $git @('-c','core.safecrlf=false','diff','--check')
    Invoke-Checked 'Staged whitespace check' $git @('-c','core.safecrlf=false','diff','--cached','--check')
    foreach ($private in @('.env','.env.e2e.local')) {
        $global:LASTEXITCODE = 0
        $tracked = @(& $git -C $root ls-files -- $private)
        if ($LASTEXITCODE -ne 0) { throw 'Git ls-files failed.' }
        Assert-True ($tracked.Count -eq 0) "$private is not committed"
    }
    Source-Contains 'admin-server/src/main/resources/application.yml' 'ddl-auto: validate'
    Source-Contains 'admin-server/src/main/resources/application.yml' 'baseline-on-migrate: false'
    Source-Contains 'admin-server/src/main/resources/application-prod.yml' 'USBSHIELD_DB_URL'
    Source-Contains 'admin-desktop/pom.xml' 'javafx-fxml'
    Source-Contains 'packaging/nginx/usbshield-https-acl.conf.example' 'listen 127.0.0.1:443 ssl bind;'
    Source-Contains 'packaging/windows/Install-USBShield.ps1' 'worker_connections 1024;'
    $nginxTemplate = 'packaging/nginx/usbshield-https-acl.conf.example'
    foreach ($fragment in @(
        'upstream usbshield_backend {',
        'server 127.0.0.1:18080;',
        'keepalive 32;',
        'proxy_http_version 1.1;',
        'proxy_set_header Connection "";',
        'keepalive_timeout 15s;',
        'client_max_body_size 1m;',
        'proxy_pass http://usbshield_backend/api/auth/;',
        'proxy_pass http://usbshield_backend/api/admin/;',
        'proxy_pass http://usbshield_backend/api/agent/;'
    )) { Source-Contains $nginxTemplate $fragment }
    $nginxSource = [IO.File]::ReadAllText((Join-Path $root $nginxTemplate))
    $agentLocation = [regex]::Match($nginxSource, '(?s)location \^~ /api/agent/ \{([^}]+)\}').Groups[1].Value
    Assert-True ($agentLocation.Contains('proxy_set_header X-Real-IP $remote_addr;')) 'Agent proxy overwrites X-Real-IP'
    Assert-True ($agentLocation -match '(?s)allow @@CLIENT_CIDR@@;\s*deny all;') 'Agent proxy retains the CIDR ACL'
    if (-not $AdminOnly) {
        $contracts = @{
            'packaging/systemd/usbshield-agent.service' = @(
                'User=usbshield', 'Group=usbshield', 'Requires=usbguard.service',
                'After=network-online.target usbguard.service', 'Restart=on-failure',
                'ProtectSystem=full', 'ProtectHome=read-only', 'NoNewPrivileges=true',
                '--spring.profiles.active=live', 'EnvironmentFile=-/etc/usbshield-agent/agent.env'
            )
            'packaging/agent-deb/DEBIAN/control' = @(
                'Package: usbshield-agent', 'Version: 1.0.0', 'Architecture: amd64',
                'openjdk-21-jre-headless', 'usbguard', 'libnotify-bin', 'acl'
            )
            'packaging/agent-deb/DEBIAN/postinst' = @(
                'groupadd --system usbshield', 'useradd --system --gid usbshield',
                'chmod 750 /etc/usbshield-agent', 'chmod 700 /var/lib/usbshield-agent',
                'ImplicitPolicyTarget=block', 'IPCAccessControlFiles=',
                'Devices=list,listen', 'Policy=list,modify', 'Parameters=list',
                'runuser -u usbshield -- usbguard list-rules',
                'runuser -u usbshield -- usbguard list-devices',
                'systemctl enable usbshield-agent.service'
            )
            'packaging/agent-deb/DEBIAN/prerm' = @(
                'ACTION="${1:-remove}"', 'systemctl stop usbshield-agent.service',
                'systemctl disable usbshield-agent.service'
            )
            'packaging/agent-deb/etc/usbshield-agent/application.yml' = @(
                'data-dir: /var/lib/usbshield-agent', 'config-dir: /etc/usbshield-agent',
                'require-https: true', 'simulation-enabled: false',
                'notification-enabled: true', 'server-url: ${USBSHIELD_SERVER_URL:}'
            )
            'packaging/usbguard/rules-v0.1.conf' = @('allow with-interface none-of { 08:*:* }')
            'packaging/desktop/usbshield-notifier.desktop' = @(
                'Exec=/opt/usbshield-agent/usbshield-notifier-launcher.sh',
                'X-GNOME-Autostart-enabled=true'
            )
            'packaging/desktop/usbshield-notifier-launcher.sh' = @(
                '#!/usr/bin/env bash', 'XDG_RUNTIME_DIR',
                'org.springframework.boot.loader.launch.PropertiesLauncher',
                'com.group.usbshield.agent.notification.DesktopNotificationClientMain',
                '-Dloader.home=/opt/usbshield-agent'
            )
            'client-agent/src/main/java/com/group/usbshield/agent/notification/NotifierSocketPaths.java' = @('notice.sock')
            'client-agent/src/main/java/com/group/usbshield/agent/notification/DesktopNotificationClient.java' = @('u:usbshield:rw-')
            'client-agent/src/main/java/com/group/usbshield/agent/notification/UnixSocketNotificationPublisher.java' = @('SO_PEERCRED')
            'client-agent/src/main/resources/application-live.yml' = @(
                'simulation-enabled: false', '/var/lib/usbshield-agent'
            )
        }
        foreach ($relative in $contracts.Keys) {
            foreach ($fragment in $contracts[$relative]) { Source-Contains $relative $fragment }
        }
        foreach ($forbidden in @(
            @('packaging/agent-deb/DEBIAN/postinst', 'chmod 1777 /run/usbshield-notifier'),
            @('packaging/agent-deb/DEBIAN/postinst', 'usermod -aG usbguard usbshield'),
            @('packaging/agent-deb/DEBIAN/prerm', 'rm -rf /var/lib/usbshield-agent'),
            @('packaging/agent-deb/etc/usbshield-agent/application.yml', 'default-enrollment-secret')
        )) {
            $text = [System.IO.File]::ReadAllText((Join-Path $root $forbidden[0]))
            Assert-True (-not $text.Contains($forbidden[1])) "Forbidden source fragment absent in $($forbidden[0])"
        }
    }
    foreach ($scriptPath in @('admin-server/build-release.ps1','packaging/windows/Start-USBShield.ps1',
                              'packaging/windows/Install-USBShield.ps1','packaging/windows/New-USBShieldAdmin.ps1',
                              'packaging/windows/Build-USBShieldInstaller.ps1',
                              'packaging/tests/verify-windows.ps1','packaging/tests/verify-central-live.ps1')) {
        $tokens = $null; $parseErrors = $null
        [void][System.Management.Automation.Language.Parser]::ParseFile(
            (Join-Path $root $scriptPath), [ref]$tokens, [ref]$parseErrors)
        Assert-True ($parseErrors.Count -eq 0) "$scriptPath has valid PowerShell syntax"
    }

    if (-not $SkipTests) {
        Protect-ProductionDb
        Assert-TestDbSettings
        Invoke-Checked 'Admin Maven tests/package (isolated PostgreSQL)' $mvn @('-f','admin-server/pom.xml','clean','package')
        if (-not $AdminOnly) {
            Invoke-Checked 'Client Agent Maven tests (Windows applicable)' $mvn @('-f','client-agent/pom.xml','clean','test')
        }
        Invoke-Checked 'Desktop tests (JavaFX and loopback TLS)' $mvn @('-f','admin-desktop/pom.xml','clean','package')
    } else {
        Write-Warning 'Unit/build tests skipped. Only inspecting existing artifacts.'
    }

    Set-Phase 'Verify packaged Admin API JAR and Flyway'
    Assert-JarContents $serverJar $jar

    if (-not $SkipTests -and -not $SkipBundle) {
        $pwsh = Join-Path $PSHOME 'pwsh.exe'
        $bundleOutput = Join-Path $root ('target/verify-p2-' + [guid]::NewGuid().ToString('N'))
        Invoke-Checked 'Build native Windows Central bundle' $pwsh @(
            '-NoProfile','-NonInteractive','-File',(Join-Path $root 'admin-server/build-release.ps1'),
            '-SkipTests','-AllowDirtyTree','-OutputDirectory',$bundleOutput)
        if (-not $SkipLive) {
            $bundles = @(Get-ChildItem -LiteralPath $bundleOutput -File -Filter '*.zip')
            Assert-True ($bundles.Count -eq 1) 'Exactly one built Central ZIP'
            Invoke-Checked 'Live packaged Central, Desktop readiness and split HTTPS listeners' $pwsh @(
                '-NoProfile','-NonInteractive','-File',(Join-Path $root 'packaging/tests/verify-central-live.ps1'),
                '-BundleZip',$bundles[0].FullName,'-NginxPath',$NginxPath,'-OpenSslPath',$OpenSslPath,'-PsqlPath',$PsqlPath)
        } else {
            Write-Warning 'Live packaged Central fixture skipped.'
        }
    } else {
        Write-Warning 'Windows Central bundle build skipped.'
    }

    if (-not $AdminOnly) {
        if (-not $SkipDebBuild) {
            $pwsh = Join-Path $PSHOME 'pwsh.exe'
            Invoke-Checked 'Build Windows-native Agent .deb' $pwsh @(
                '-NoProfile','-NonInteractive','-File',$builder,'-RevokeHelperPath',$RevokeHelperPath,'-FileMonitorPath',$FileMonitorPath)
        } else {
            Write-Warning 'DEB build skipped; inspecting existing package only.'
        }
        Assert-DebPackage
    } else {
        Write-Host '[SKIP] Agent/DEB packaging: -AdminOnly' -ForegroundColor Yellow
    }

    Write-Host "`nRESULT: PASS for executed Windows verification gates." -ForegroundColor Green
    Write-Host "Admin JAR: $serverJar"
    if (-not $AdminOnly) { Write-Host "Agent manifest: $debManifest" }
    Write-Host 'Windows tests do not replace HTTPS/LAN or native Ubuntu USBGuard E2E.' -ForegroundColor Yellow
    if ($SkipTests -or $SkipBundle -or $SkipLive -or $SkipDebBuild) {
        Write-Warning 'One or more gates were skipped. Do not present this as a full Windows PASS.'
    }
} catch {
    [Console]::Error.WriteLine("FAILED [$phase]: $($_.Exception.Message)")
    exit 1
} finally {
    foreach ($key in $savedProdVars.Keys) {
        [System.Environment]::SetEnvironmentVariable($key, $savedProdVars[$key], 'Process')
    }
}
