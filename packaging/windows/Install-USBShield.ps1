#requires -Version 7.4
[CmdletBinding()]
param(
    [string]$CentralAddress,
    [string]$AgentCidr,
    [ValidatePattern('\A[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\z')]
    [string]$LogId,
    [switch]$PauseOnExit
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

function Quote-Argument([string]$Value) {
    '"' + $Value.Replace('"','\"') + '"'
}

function Assert-SetupLogDirectory([string]$Path) {
    $entry = Get-Item -LiteralPath $Path -Force
    if (-not $entry.PSIsContainer -or $entry.Attributes.HasFlag([IO.FileAttributes]::ReparsePoint)) {
        throw "Setup log directory is not a regular directory: $Path"
    }
    $administrators = 'S-1-5-32-544'
    $system = 'S-1-5-18'
    $acl = Get-Acl -LiteralPath $Path
    $descriptor = [Security.AccessControl.RawSecurityDescriptor]::new($acl.GetSecurityDescriptorBinaryForm(), 0)
    if ($descriptor.Owner.Value -notin @($administrators,$system) -or $null -eq $descriptor.DiscretionaryAcl) {
        throw "Setup log directory must be owned by Administrators or SYSTEM and have a DACL: $Path"
    }
    $writeRights = [Security.AccessControl.FileSystemRights]'Write,Delete,DeleteSubdirectoriesAndFiles,ChangePermissions,TakeOwnership'
    # Include unmapped GENERIC_WRITE and GENERIC_ALL in the raw access mask.
    $writeMask = [int]$writeRights -bor 0x50000000
    foreach ($ace in $descriptor.DiscretionaryAcl) {
        if ($ace -isnot [Security.AccessControl.QualifiedAce] -or
                ($ace.AceQualifier -eq 'AccessAllowed' -and
                 ($ace.AccessMask -band $writeMask) -ne 0 -and
                 $ace.SecurityIdentifier.Value -notin @($administrators,$system))) {
            throw "Setup log directory has an unsafe access rule: $Path"
        }
    }
}

function New-SetupLog([string]$Path) {
    $directory = [IO.FileInfo]::new($Path).Directory
    if (-not $directory.Exists) {
        $acl = [Security.AccessControl.DirectorySecurity]::new()
        $acl.SetAccessRuleProtection($true, $false)
        $administrators = [Security.Principal.SecurityIdentifier]::new('S-1-5-32-544')
        $system = [Security.Principal.SecurityIdentifier]::new('S-1-5-18')
        $users = [Security.Principal.SecurityIdentifier]::new('S-1-5-32-545')
        $acl.SetOwner($administrators)
        $inherit = [Security.AccessControl.InheritanceFlags]'ContainerInherit,ObjectInherit'
        foreach ($account in @($administrators,$system)) {
            $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($account,'FullControl',$inherit,'None','Allow'))
        }
        $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($users,'ReadAndExecute',$inherit,'None','Allow'))
        [IO.FileSystemAclExtensions]::Create($directory, $acl)
    }
    if (-not ('USBShield.SetupLogPath' -as [type])) {
        Add-Type -TypeDefinition @'
using System;
using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Win32.SafeHandles;

namespace USBShield {
    public static class SetupLogPath {
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern SafeFileHandle CreateFile(string path, uint access, uint share,
            IntPtr security, uint disposition, uint flags, IntPtr template);

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern uint GetFinalPathNameByHandle(
            SafeFileHandle handle, StringBuilder path, uint length, uint flags);

        public static SafeFileHandle PinDirectory(string path) {
            const uint listDirectoryReadControlAndAttributes = 0x00020081;
            const uint shareRead = 1;
            const uint openExisting = 3;
            const uint backupSemanticsAndOpenReparsePoint = 0x02200000;
            var handle = CreateFile(path, listDirectoryReadControlAndAttributes, shareRead, IntPtr.Zero,
                openExisting, backupSemanticsAndOpenReparsePoint, IntPtr.Zero);
            if (handle.IsInvalid) {
                int error = Marshal.GetLastWin32Error();
                handle.Dispose();
                throw new Win32Exception(error);
            }
            return handle;
        }

        public static string FromHandle(SafeFileHandle handle) {
            var path = new StringBuilder(512);
            uint length = GetFinalPathNameByHandle(handle, path, (uint)path.Capacity, 0);
            if (length >= path.Capacity) {
                path.EnsureCapacity(checked((int)length + 1));
                length = GetFinalPathNameByHandle(handle, path, (uint)path.Capacity, 0);
            }
            if (length == 0) {
                throw new Win32Exception(Marshal.GetLastWin32Error());
            }
            if (length >= path.Capacity) {
                throw new InvalidOperationException("Could not resolve the setup log path.");
            }
            return path.ToString();
        }
    }
}
'@
    }

    # Keep the checked directory pinned through transcript close. Start-Transcript opens by path.
    $directoryHandle = [USBShield.SetupLogPath]::PinDirectory($directory.FullName)
    try {
        Assert-SetupLogDirectory $directory.FullName
        $file = [IO.File]::Open($Path, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
        try {
            $actualPath = [USBShield.SetupLogPath]::FromHandle($file.SafeFileHandle)
            if (-not $actualPath.Equals(('\\?\' + $Path), [StringComparison]::OrdinalIgnoreCase)) {
                throw "Setup log handle resolved outside its expected location: $Path"
            }
        } finally { $file.Dispose() }
        return $directoryHandle
    } catch {
        $directoryHandle.Dispose()
        throw
    }
}

function Invoke-Checked([string]$Executable, [string[]]$NativeArguments) {
    & $Executable @NativeArguments
    if ($LASTEXITCODE -ne 0) { throw "$([IO.Path]::GetFileName($Executable)) failed with exit $LASTEXITCODE." }
}

function Assert-LocalPayloadScripts([IO.FileInfo[]]$Files) {
    foreach ($file in $Files) {
        if ($file.Extension -notin @('.ps1','.psm1','.psd1')) { continue }
        $zone = Get-Item -LiteralPath $file.FullName -Stream Zone.Identifier -ErrorAction SilentlyContinue
        if (!$zone) { continue }
        $metadata = Get-Content -LiteralPath $file.FullName -Stream Zone.Identifier -Raw
        $ids = [regex]::Matches($metadata, '(?m)^[ \t]*ZoneId[ \t]*=[ \t]*([^\r\n]*)\r?$')
        if ($ids.Count -ne 1 -or $ids[0].Groups[1].Value.Trim() -notin @('0','1','2')) {
            $message = "Bundle script $($file.Name) is marked as downloaded. Verify the release ZIP SHA-256, unblock the verified ZIP in Properties, extract it to a new folder, and rerun setup."
            throw [Management.Automation.ErrorRecord]::new([IO.InvalidDataException]::new($message),
                'USBShieldDownloadedPayloadScript', [Management.Automation.ErrorCategory]::SecurityError, $file.Name)
        }
    }
}

function Assert-IPv4([string]$Value) {
    $parsed = $null
    if (-not [Net.IPAddress]::TryParse($Value, [ref]$parsed) -or
        $parsed.AddressFamily -ne [Net.Sockets.AddressFamily]::InterNetwork -or
        $parsed.ToString() -cne $Value -or [Net.IPAddress]::IsLoopback($parsed) -or
        $parsed.Equals([Net.IPAddress]::Any)) { throw "Invalid LAN IPv4 address: $Value." }
}

function Install-Central {
    if (-not $IsWindows -or [Runtime.InteropServices.RuntimeInformation]::OSArchitecture -ne 'X64' -or
            [Environment]::OSVersion.Version.Build -lt 22000) {
        throw 'USBShield Central setup requires Windows 11 x64.'
    }
    if ($CentralAddress) { Assert-IPv4 $CentralAddress }
    if ($AgentCidr -and $AgentCidr -notmatch '^(?:[0-9]{1,3}\.){3}[0-9]{1,3}/(?:[1-9]|[12][0-9]|3[0-2])$') {
        throw 'Use an IPv4 CIDR such as 192.168.23.0/24.'
    }

    $source = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'payload')).Path
    $manifest = @(Get-Content -LiteralPath (Join-Path $PSScriptRoot 'payload-manifest.json') -Raw | ConvertFrom-Json)
    $manifestPaths = [Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    foreach ($file in $manifest) {
        $path = [IO.Path]::GetFullPath((Join-Path $source $file.path))
        if (-not $path.StartsWith("$source\", [StringComparison]::OrdinalIgnoreCase) -or
                -not $manifestPaths.Add($path) -or
                (Get-FileHash -LiteralPath $path).Hash -ine $file.sha256) {
            throw 'Installer payload integrity check failed.'
        }
    }
    $payloadFiles = @(Get-ChildItem -LiteralPath $source -File -Recurse)
    if ($payloadFiles.Count -ne $manifestPaths.Count -or
            @($payloadFiles | Where-Object { -not $manifestPaths.Contains($_.FullName) }).Count) {
        throw 'Installer payload has unlisted files.'
    }
    Assert-LocalPayloadScripts $payloadFiles

    $app = Join-Path $env:ProgramFiles 'USBShield'
    $storage = Join-Path $env:ProgramData 'USBShield'
    $bootstrap = Join-Path $storage 'database/bootstrap.pw'
    $databaseService = 'USBShieldPostgreSQL'
    $serverService = 'USBShieldServer'
    $proxyService = 'USBShieldProxy'
    $services = @($databaseService,$serverService,$proxyService)
    $shortcutPath = Join-Path ([Environment]::GetFolderPath('CommonPrograms')) 'USBShield.lnk'
    if ((Test-Path -LiteralPath $app) -or (Test-Path -LiteralPath $storage) -or
            (Test-Path -LiteralPath $shortcutPath) -or
            @(Get-Service -Name $services -ErrorAction SilentlyContinue).Count) {
        throw 'An existing installation or data directory was found. Preserve the data and use the upgrade or recovery runbook.'
    }
    if (@(Get-NetTCPConnection -State Listen -ErrorAction Stop |
            Where-Object LocalPort -in @(443,15432,18080)).Count) {
        throw 'Close the USBShield preview or free ports 443, 15432 and 18080 before setup.'
    }

    if (-not $CentralAddress) { $CentralAddress = Read-Host 'IPv4 của máy Central trên LAN hoặc adapter VMware Host-only' }
    Assert-IPv4 $CentralAddress
    if (-not @(Get-NetIPAddress -AddressFamily IPv4 -ErrorAction Stop | Where-Object IPAddress -eq $CentralAddress).Count) {
        throw 'CentralAddress is not assigned to this Windows host.'
    }
    if (-not $AgentCidr) { $AgentCidr = Read-Host 'Mạng IPv4 của Ubuntu Agent, ví dụ 192.168.23.0/24' }
    if ($AgentCidr -notmatch '^((?:[0-9]{1,3}\.){3}[0-9]{1,3})/(?:[1-9]|[12][0-9]|3[0-2])$') { throw 'Invalid Agent CIDR.' }
    Assert-IPv4 $Matches[1]
    function Protect-Directory([string]$Path, [string]$Service, [switch]$Public) {
        New-Item -ItemType Directory -Path $Path -Force | Out-Null
        $acl = [Security.AccessControl.DirectorySecurity]::new()
        $acl.SetAccessRuleProtection($true, $false)
        $inherit = [Security.AccessControl.InheritanceFlags] 'ContainerInherit,ObjectInherit'
        $admin = [Security.Principal.SecurityIdentifier]::new('S-1-5-32-544')
        $system = [Security.Principal.SecurityIdentifier]::new('S-1-5-18')
        foreach ($account in @($admin,$system)) {
            $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($account,'FullControl',$inherit,'None','Allow'))
        }
        if ($Service) {
            $account = [Security.Principal.NTAccount]::new("NT SERVICE\$Service")
            $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($account,'Modify',$inherit,'None','Allow'))
        }
        if ($Public) {
            $users = [Security.Principal.SecurityIdentifier]::new('S-1-5-11')
            $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($users,'ReadAndExecute',$inherit,'None','Allow'))
        } else {
            # Permit traversal of the installation data root, while per-service directories protect their contents.
            $users = [Security.Principal.SecurityIdentifier]::new('S-1-5-11')
            $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($users,'Traverse','None','None','Allow'))
        }
        Set-Acl -LiteralPath $Path -AclObject $acl
    }

    function New-TlsFiles([string]$PublicPath,[string]$ProxyPath) {
        $key = [Security.Cryptography.RSA]::Create(3072)
        $caKey = [Security.Cryptography.RSA]::Create(3072)
        try {
            $hash = [Security.Cryptography.HashAlgorithmName]::SHA256
            $padding = [Security.Cryptography.RSASignaturePadding]::Pkcs1
            $issuer = [Security.Cryptography.X509Certificates.CertificateRequest]::new('CN=USBShield Lab CA',$caKey,$hash,$padding)
            $issuer.CertificateExtensions.Add([Security.Cryptography.X509Certificates.X509BasicConstraintsExtension]::new($true,$false,0,$true))
            $issuer.CertificateExtensions.Add([Security.Cryptography.X509Certificates.X509KeyUsageExtension]::new('KeyCertSign,CrlSign',$true))
            $start = [DateTimeOffset]::UtcNow.AddMinutes(-5)
            $ca = $issuer.CreateSelfSigned($start,$start.AddYears(5))
            try {
                $request = [Security.Cryptography.X509Certificates.CertificateRequest]::new('CN=usbshield.lab',$key,$hash,$padding)
                $request.CertificateExtensions.Add([Security.Cryptography.X509Certificates.X509BasicConstraintsExtension]::new($false,$false,0,$true))
                $request.CertificateExtensions.Add([Security.Cryptography.X509Certificates.X509KeyUsageExtension]::new('DigitalSignature,KeyEncipherment',$true))
                $usage = [Security.Cryptography.OidCollection]::new()
                [void]$usage.Add([Security.Cryptography.Oid]::new('1.3.6.1.5.5.7.3.1'))
                $request.CertificateExtensions.Add([Security.Cryptography.X509Certificates.X509EnhancedKeyUsageExtension]::new($usage,$false))
                $san = [Security.Cryptography.X509Certificates.SubjectAlternativeNameBuilder]::new()
                $san.AddDnsName('usbshield.lab')
                $san.AddIpAddress([Net.IPAddress]::Loopback)
                $request.CertificateExtensions.Add($san.Build())
                $leaf = $request.Create($ca,$start,$start.AddYears(2),[Security.Cryptography.RandomNumberGenerator]::GetBytes(16))
                try {
                    [IO.File]::WriteAllText((Join-Path $PublicPath 'central-ca.pem'),$ca.ExportCertificatePem())
                    [IO.File]::WriteAllText((Join-Path $ProxyPath 'central.pem'),$leaf.ExportCertificatePem())
                    [IO.File]::WriteAllText((Join-Path $ProxyPath 'central-key.pem'),$key.ExportPkcs8PrivateKeyPem())
                } finally { $leaf.Dispose() }
            } finally { $ca.Dispose() }
        } finally { $key.Dispose(); $caKey.Dispose() }
    }

    $attemptedServices = [Collections.Generic.List[object]]::new()
    $firewallAdded = $false
    $shortcutAdded = $false
    $storageCreated = $false
    $appCreated = $false

    function Archive-IncompleteDirectory([string]$Directory,[string]$Parent) {
        $item = Get-Item -LiteralPath $Directory
        if (-not $item.PSIsContainer -or $item.Attributes.HasFlag([IO.FileAttributes]::ReparsePoint) -or
                $item.FullName -ine (Join-Path $Parent 'USBShield')) {
            throw 'Unexpected setup directory. Retain it for administrator review.'
        }
        $name = 'USBShield-recovery-' + [guid]::NewGuid().ToString('N')
        Rename-Item -LiteralPath $item.FullName -NewName $name
        Write-Warning "Preserved partial installation in $(Join-Path $Parent $name)"
    }
    function Add-ServiceWrapper([string]$Name, [string]$Description, [string]$Directory, [string]$Executable,
            [string]$Arguments, [string]$Dependency, [string]$StopExecutable, [string]$StopArguments, [hashtable]$Environment) {
        Protect-Directory $Directory
        $wrapper = Join-Path $Directory "$Name.exe"
        Copy-Item -LiteralPath (Join-Path $app 'tools/WinSW.exe') -Destination $wrapper
        $xml = [xml]'<service/>'
        $values = [ordered]@{ id=$Name; name=$Name; description=$Description; executable=$Executable; workingdirectory=$Directory;
            startmode='Manual'; stoptimeout='30sec'; logpath=$Directory }
        if ($StopArguments) {
            $values.startarguments = $Arguments
            $values.stopexecutable = $StopExecutable
            $values.stoparguments = $StopArguments
        } else { $values.arguments = $Arguments }
        if ($Dependency) { $values.depend = $Dependency }
        foreach ($entry in $values.GetEnumerator()) {
            $element = $xml.CreateElement($entry.Key)
            $element.InnerText = $entry.Value
            [void]$xml.DocumentElement.AppendChild($element)
        }
        foreach ($entry in $Environment.GetEnumerator()) {
            $element = $xml.CreateElement('env')
            $element.SetAttribute('name',$entry.Key)
            $element.SetAttribute('value',$entry.Value)
            [void]$xml.DocumentElement.AppendChild($element)
        }
        $log = $xml.CreateElement('log')
        $log.SetAttribute('mode','roll')
        [void]$xml.DocumentElement.AppendChild($log)
        $restart = $xml.CreateElement('onfailure')
        $restart.SetAttribute('action','restart')
        $restart.SetAttribute('delay','10sec')
        [void]$xml.DocumentElement.AppendChild($restart)
        $xml.Save((Join-Path $Directory "$Name.xml"))
        # WinSW can create the SCM entry and then fail while configuring it.
        $attemptedServices.Add([pscustomobject]@{ Name=$Name; Wrapper=$wrapper })
        Invoke-Checked $wrapper @('install')
        Invoke-Checked sc.exe @('sidtype',$Name,'unrestricted')
        Invoke-Checked sc.exe @('config',$Name,'obj=','NT AUTHORITY\LocalService')
        Protect-Directory $Directory $Name
        # Protect wrapper and config from changes by the service; writable data uses separate children.
        foreach ($file in @($wrapper,(Join-Path $Directory "$Name.xml"))) {
            $acl = [Security.AccessControl.FileSecurity]::new()
            $acl.SetAccessRuleProtection($true,$false)
            foreach ($sid in @('S-1-5-32-544','S-1-5-18')) {
                $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new(
                    [Security.Principal.SecurityIdentifier]::new($sid),'FullControl','Allow'))
            }
            $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new(
                [Security.Principal.NTAccount]::new("NT SERVICE\$Name"),'ReadAndExecute','Allow'))
            Set-Acl -LiteralPath $file -AclObject $acl
        }
    }

    try {
        $vc = Join-Path $source 'tools/vc_redist.x64.exe'
        $signature = Get-AuthenticodeSignature -LiteralPath $vc
        if ($signature.Status -ne 'Valid' -or $signature.SignerCertificate.Subject -notmatch '(?:^|, )O=Microsoft Corporation(?:,|$)') {
            throw 'The bundled Microsoft Visual C++ runtime failed signature validation.'
        }
        $runtimeSetup = Start-Process -FilePath $vc -ArgumentList '/install /quiet /norestart' -WindowStyle Hidden -Wait -PassThru
        if ($runtimeSetup.ExitCode -eq 3010 -or $runtimeSetup.ExitCode -eq 1641) {
            throw 'Restart Windows to finish installing the Visual C++ runtime, then rerun setup.'
        }
        if ($runtimeSetup.ExitCode -notin @(0,1638)) { throw "Visual C++ runtime setup failed with exit $($runtimeSetup.ExitCode)." }
        New-Item -ItemType Directory -Path $storage | Out-Null
        $storageCreated = $true
        Protect-Directory $storage -Public
        Protect-Directory (Join-Path $storage 'maintenance')
        New-Item -ItemType Directory -Path $app | Out-Null
        $appCreated = $true
        foreach ($item in Get-ChildItem -LiteralPath $source) {
            Copy-Item -LiteralPath $item.FullName -Destination $app -Recurse
        }
        $tools = Join-Path $app 'tools'
        $pwsh = Join-Path $tools 'powershell/pwsh.exe'
        $bin = Join-Path $tools 'postgres/bin'
        $database = Join-Path $storage 'database'
        $pgData = Join-Path $database 'data'
        $backend = Join-Path $storage 'backend'
        $proxy = Join-Path $storage 'proxy'
        $pki = Join-Path $storage 'pki'
        $pgPassword = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
        $dbPassword = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
        $dbArgs = "-NoProfile -File $(Quote-Argument (Join-Path $app 'Start-Database.ps1')) -Bin $(Quote-Argument $bin) -Data $(Quote-Argument $pgData) -BootstrapPasswordFile $(Quote-Argument $bootstrap)"
        Add-ServiceWrapper $databaseService 'USBShield Central PostgreSQL database' $database $pwsh $dbArgs '' `
            (Join-Path $bin 'pg_ctl.exe') "-D $(Quote-Argument $pgData) -m fast -w stop" @{}
        [IO.File]::WriteAllText($bootstrap,$pgPassword + "`n")
        Start-Service $databaseService
        $postgresReady = $false
        for ($i=0; $i -lt 60; $i++) {
            & (Join-Path $bin 'pg_isready.exe') -q -h 127.0.0.1 -p 15432
            if ($LASTEXITCODE -eq 0) { $postgresReady = $true; break }
            Start-Sleep -Seconds 1
        }
        if (-not $postgresReady) {
            $databaseStatus = (Get-Service -Name $databaseService).Status
            throw "Bundled PostgreSQL did not become ready (service: $databaseStatus). Check the database service logs in the recovered ProgramData directory."
        }
        $env:PGPASSWORD = $pgPassword
        @"
CREATE ROLE usbshield LOGIN PASSWORD '$dbPassword' NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE DATABASE usbshield OWNER usbshield;
ALTER ROLE usbshield_bootstrap NOLOGIN;
"@ | & (Join-Path $bin 'psql.exe') -X -q -w -v ON_ERROR_STOP=1 -h 127.0.0.1 -p 15432 -U usbshield_bootstrap -d postgres 2>&1 | Out-Null
        if ($LASTEXITCODE -ne 0) { throw 'Could not create the application database and role.' }
        Remove-Item -LiteralPath $bootstrap
        Remove-Item Env:PGPASSWORD

        $java = Join-Path $tools 'java/bin/java.exe'
        $jar = Join-Path $app 'usbshield-admin-server.jar'
        $serverEnv = @{USBSHIELD_DB_URL='jdbc:postgresql://127.0.0.1:15432/usbshield'; USBSHIELD_DB_USERNAME='usbshield';
            USBSHIELD_DB_PASSWORD=$dbPassword}
        Add-ServiceWrapper $serverService 'USBShield Central API' $backend $java `
            "-jar $(Quote-Argument $jar) --spring.profiles.active=prod --server.port=18080" $databaseService '' '' $serverEnv
        Start-Service $serverService

        $nginx = Join-Path $tools 'nginx/nginx.exe'
        $prefix = $proxy.Replace('\','/') + '/'
        $nginxArgs = "-p $(Quote-Argument $prefix) -c nginx.conf"
        Add-ServiceWrapper $proxyService 'USBShield Central HTTPS proxy' $proxy $nginx $nginxArgs $serverService $nginx "$nginxArgs -s quit" @{}
        Protect-Directory $pki -Public
        New-TlsFiles $pki $proxy
        New-Item -ItemType Directory -Path (Join-Path $proxy 'logs'),(Join-Path $proxy 'temp') | Out-Null
        $serverBlocks = Get-Content -LiteralPath (Join-Path $app 'usbshield-https-acl.conf.example') -Raw
        $serverBlocks = $serverBlocks.Replace('@@CENTRAL_LAN_IPV4@@',$CentralAddress).Replace('@@CLIENT_CIDR@@',$AgentCidr).
            Replace('@@USBSHIELD_DNS_NAME@@','usbshield.lab').
            Replace('@@FULLCHAIN_PEM_PATH@@',('"' + $prefix + 'central.pem"')).
            Replace('@@PRIVATE_KEY_PEM_PATH@@',('"' + $prefix + 'central-key.pem"'))
        [IO.File]::WriteAllText((Join-Path $proxy 'nginx.conf'),"worker_processes 1;`npid logs/nginx.pid;`nevents { worker_connections 1024; }`nhttp {`n$serverBlocks`n}")
        Invoke-Checked $nginx @('-p',$prefix,'-c','nginx.conf','-t')
        Start-Service $proxyService
        $env:USBSHIELD_DESKTOP_CA = Join-Path $pki 'central-ca.pem'
        $env:USBSHIELD_CENTRAL_URL = 'https://127.0.0.1'
        $check = Join-Path $app 'USBShield/USBShieldCheck.exe'
        $ready = $false
        for ($i=0; $i -lt 25; $i++) {
            & $check
            if ($LASTEXITCODE -eq 0) { $ready = $true; break }
            if ($LASTEXITCODE -eq 2) { throw 'Central HTTPS CA or SAN is invalid.' }
            Start-Sleep -Seconds 1
        }
        if (-not $ready) { throw 'Central did not pass the Desktop HTTPS readiness check.' }
        if (Get-NetFirewallRule -Name 'USBShield-Central-Agent' -ErrorAction SilentlyContinue) {
            throw 'Firewall rule USBShield-Central-Agent already exists.'
        }
        New-NetFirewallRule -Name 'USBShield-Central-Agent' -DisplayName 'USBShield Agent HTTPS' -Direction Inbound `
            -Action Allow -Protocol TCP -LocalAddress $CentralAddress -LocalPort 443 -RemoteAddress $AgentCidr -Program $nginx | Out-Null
        $firewallAdded = $true
        foreach ($service in $services) { Set-Service -Name $service -StartupType Automatic }
        $shortcut = (New-Object -ComObject WScript.Shell).CreateShortcut($shortcutPath)
        $shortcut.TargetPath = Join-Path $app 'Open-USBShield.cmd'
        $shortcut.IconLocation = (Join-Path $app 'USBShield/USBShield.exe') + ',0'
        $shortcut.WorkingDirectory = $app
        $shortcut.Save()
        $shortcutAdded = $true
        @{ centralAddress=$CentralAddress; agentCidr=$AgentCidr; dnsName='usbshield.lab' } | ConvertTo-Json |
            Set-Content -LiteralPath (Join-Path $storage 'site.json') -Encoding utf8NoBOM
        Write-Host 'USBShield Central is ready. Open USBShield from Start Menu and choose Tạo tài khoản.'
        Write-Host ('Ubuntu deployment: ' + (Join-Path $app 'agent/Deploy-USBShieldAgent.ps1'))
    } catch {
        Remove-Item Env:PGPASSWORD -ErrorAction SilentlyContinue
        if ($firewallAdded) { Remove-NetFirewallRule -Name 'USBShield-Central-Agent' -ErrorAction SilentlyContinue }
        if ($shortcutAdded) { Remove-Item -LiteralPath $shortcutPath -ErrorAction SilentlyContinue }
        for ($i=$attemptedServices.Count - 1; $i -ge 0; $i--) {
            $attempt = $attemptedServices[$i]
            $service = Get-CimInstance Win32_Service -Filter "Name='$($attempt.Name)'" -ErrorAction SilentlyContinue
            if ($service -and $service.PathName -ieq (Quote-Argument $attempt.Wrapper)) {
                Stop-Service -Name $attempt.Name -ErrorAction SilentlyContinue
                & sc.exe delete $attempt.Name | Out-Null
                if ($LASTEXITCODE -ne 0) { Write-Warning "Could not remove partial service $($attempt.Name)." }
            }
        }
        if ($storageCreated -and (Test-Path -LiteralPath $bootstrap)) {
            Remove-Item -LiteralPath $bootstrap
        }
        if (-not @(Get-Service -Name $services -ErrorAction SilentlyContinue).Count) {
            if ($appCreated) { Archive-IncompleteDirectory $app $env:ProgramFiles }
            if ($storageCreated) { Archive-IncompleteDirectory $storage $env:ProgramData }
        }
        Write-Warning 'Setup stopped. Protected data and logs are retained for recovery.'
        throw
    }
}

$exitCode = 10
$isAdministrator = $false
$logDirectoryHandle = $null
$transcribing = $false
try {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    try {
        $principal = [Security.Principal.WindowsPrincipal]::new($identity)
        $isAdministrator = $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
    } finally { $identity.Dispose() }

    if (-not $isAdministrator -or -not $LogId) { $LogId = [guid]::NewGuid().ToString('D') }
    $logDirectory = Join-Path ([Environment]::GetFolderPath('CommonApplicationData')) 'USBShield-setup-logs'
    $logPath = Join-Path $logDirectory "setup-$LogId.log"
    if (-not $isAdministrator) {
        $start = [Diagnostics.ProcessStartInfo]::new((Join-Path $PSHOME 'pwsh.exe'))
        $start.UseShellExecute = $true
        $start.Verb = 'runas'
        foreach ($argument in @('-NoProfile','-File',$PSCommandPath,"-LogId:$LogId",'-PauseOnExit')) {
            $start.ArgumentList.Add($argument)
        }
        if ($CentralAddress) { $start.ArgumentList.Add("-CentralAddress:$CentralAddress") }
        if ($AgentCidr) { $start.ArgumentList.Add("-AgentCidr:$AgentCidr") }
        try {
            $setup = [Diagnostics.Process]::Start($start)
        } catch [ComponentModel.Win32Exception] {
            if ($_.Exception.NativeErrorCode -eq 1223) { exit 3 }
            throw
        }
        try {
            $setup.WaitForExit()
            $childExit = $setup.ExitCode
        } finally { $setup.Dispose() }
        Write-Host "Setup log: $logPath"
        try {
            Assert-SetupLogDirectory $logDirectory
            $log = Get-Item -LiteralPath $logPath -Force
            if ($log.PSIsContainer -or $log.Attributes.HasFlag([IO.FileAttributes]::ReparsePoint)) {
                throw 'Unexpected setup log file type.'
            }
            Get-Content -LiteralPath $logPath -Tail 20
        } catch {
            Write-Warning "Could not read the elevated setup log: $($_.Exception.Message)"
        }
        if ($childExit -in @(0,1,3,4,10)) { exit $childExit }
        throw "Elevated setup returned unexpected exit code $childExit."
    }

    $logDirectoryHandle = New-SetupLog $logPath
    Start-Transcript -LiteralPath $logPath -Append | Out-Null
    $transcribing = $true
    Write-Host "Setup log: $logPath"
    Install-Central
    $exitCode = 0
} catch {
    if ($_.FullyQualifiedErrorId -eq 'USBShieldDownloadedPayloadScript') { $exitCode = 4 }
    Write-Host "ERROR: $($_.Exception.Message)" -ForegroundColor Red
} finally {
    try {
        if ($transcribing) { Stop-Transcript | Out-Null }
    } catch {
        if ($exitCode -eq 0) { $exitCode = 10 }
        Write-Host "ERROR: Could not close setup transcript: $($_.Exception.Message)" -ForegroundColor Red
    } finally {
        if ($logDirectoryHandle) { $logDirectoryHandle.Dispose() }
        if ($isAdministrator -and $PauseOnExit -and -not [Console]::IsInputRedirected) {
            [void](Read-Host 'Nhấn Enter để đóng')
        }
    }
}
exit $exitCode
