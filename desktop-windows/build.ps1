[CmdletBinding()]
param(
    [switch] $Package,
    [switch] $OpenSource,
    [switch] $AllowMissingStreamBinaries,
    [string] $JavaHome = $env:JAVA_HOME,
    [string] $ZxingJar = "",
    [string] $QrLibrary = "",
    [string] $Delivery = "",
    [string] $PortalBaseUrl = "",
    [string] $ControlRelayUrl = "",
    [string] $WindowsUpdateRoot = "",
    [string] $StreamHostExe = "",
    [string] $StreamCapExe = ""
)
Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"
$root = if (Test-Path -LiteralPath (Join-Path $PSScriptRoot "..\LICENSE")) {
    (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot "..")).Path
} else {
    (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot "..\..")).Path
}
$build = Join-Path $PSScriptRoot "build"
$fixtures = Join-Path $build "tests"
$csc = Join-Path $env:WINDIR "Microsoft.NET\Framework64\v4.0.30319\csc.exe"
if (!$QrLibrary) { $QrLibrary = Join-Path $root "android\tools\dev-v014\qr\lib\net40\QRCoder.dll" }
if (!$ZxingJar) {
    $cache = Join-Path $HOME ".gradle\caches\modules-2\files-2.1\com.google.zxing\core\3.5.3"
    $ZxingJar = Join-Path $cache "ca1349214a356cd7958651b2d5a0e1f3811a9c4b\core-3.5.3.jar"
}
if (!$JavaHome) { $JavaHome = Join-Path $HOME ".jdks\jbr-17.0.14" }
if (!$Delivery) { $Delivery = Join-Path $root ([string][char]0x4EA4 + [char]0x4ED8) }

function Assert-DependencyHash([string]$File, [string]$Expected) {
    if ((Get-FileHash -LiteralPath $File -Algorithm SHA256).Hash -ne $Expected) {
        throw "Unexpected SHA-256 for $File"
    }
}
Assert-DependencyHash $QrLibrary "5AE2792C76262943A4E34140BBD64B2AA7D9ED5C5822680C00D9EAA322412680"
Assert-DependencyHash $ZxingJar "8D8064C1636FDAEF7189DD9055C7D59950A8940A12F2293956446EC3C109FD82"
New-Item -ItemType Directory -Path $build, $fixtures -Force | Out-Null

# Resolve build-time brand endpoints (always blank/example in -OpenSource builds so zero private domains live in source)
if (!$OpenSource) {
    $brandCfgPaths = @(
        (Join-Path $PSScriptRoot "BrandConfig.local.json"),
        (Join-Path $HOME ".pangdu-update-keys\brand-config.json")
    )
    foreach ($bp in $brandCfgPaths) {
        if (Test-Path -LiteralPath $bp) {
            $cfg = Get-Content -LiteralPath $bp -Raw -Encoding UTF8 | ConvertFrom-Json
            if (!$PortalBaseUrl -and $cfg.portalBaseUrl) { $PortalBaseUrl = [string]$cfg.portalBaseUrl }
            if (!$ControlRelayUrl -and $cfg.controlRelayUrl) { $ControlRelayUrl = [string]$cfg.controlRelayUrl }
            if (!$WindowsUpdateRoot -and $cfg.windowsUpdateRoot) { $WindowsUpdateRoot = [string]$cfg.windowsUpdateRoot }
            break
        }
    }
} else {
    $PortalBaseUrl = ""
    $ControlRelayUrl = ""
    if (!$WindowsUpdateRoot) { $WindowsUpdateRoot = "https://updates.example.com/updates/windows/" }
}
if (!$WindowsUpdateRoot) { $WindowsUpdateRoot = "https://updates.example.com/updates/windows/" }
$PortalHintUrl = if ($PortalBaseUrl) { $PortalBaseUrl } else { "https://portal.example.com/pangdu" }
$RelayHintUrl = if ($ControlRelayUrl) { $ControlRelayUrl } else { "https://relay.example.com/pangdu-relay" }

function Escape-CsString([string]$s) {
    return ($s -replace '\\', '\\' -replace '"', '\"')
}

$brandCs = Join-Path $build "GeneratedBrandDefaults.cs"
$brandContent = @"
// Auto-generated at compile time by build.ps1. Never commit private URLs into source control.
namespace Pangdu.Link
{
    internal static class BrandDefaults
    {
        internal const string PortalBaseUrl = "$(Escape-CsString $PortalBaseUrl)";
        internal const string ControlRelayUrl = "$(Escape-CsString $ControlRelayUrl)";
        internal const string WindowsUpdateRoot = "$(Escape-CsString $WindowsUpdateRoot)";
        internal const string PortalHintUrl = "$(Escape-CsString $PortalHintUrl)";
        internal const string RelayHintUrl = "$(Escape-CsString $RelayHintUrl)";
    }
}
"@
[System.IO.File]::WriteAllText($brandCs, $brandContent, (New-Object System.Text.UTF8Encoding($false)))

$exe = Join-Path $build "pangdu-link.exe"
$checks = Join-Path $build "LinkChecks.exe"
$inputs = @(
    "/nologo", "/codepage:65001", "/optimize+", "/warnaserror+",
    "/r:System.Drawing.dll", "/r:System.Windows.Forms.dll", "/r:System.Web.Extensions.dll", "/r:System.Security.dll",
    "/r:System.ServiceProcess.dll", "/r:System.IO.Compression.dll", "/r:Microsoft.CSharp.dll", "/r:$QrLibrary", "/resource:$QrLibrary,QRCoder.dll",
    $brandCs,
    (Join-Path $PSScriptRoot "Program.cs"), (Join-Path $PSScriptRoot "ConnectionCard.cs"),
    (Join-Path $PSScriptRoot "DeviceHome.cs"), (Join-Path $PSScriptRoot "PhoneSetup.cs"),
    (Join-Path $PSScriptRoot "PhoneLoginStore.cs"), (Join-Path $PSScriptRoot "PhonePairing.cs"), (Join-Path $PSScriptRoot "PhonePairingPanel.cs"),
    (Join-Path $PSScriptRoot "Presence.cs"), (Join-Path $PSScriptRoot "PresencePanel.cs"),
    (Join-Path $PSScriptRoot "PresencePreferences.cs"),
    (Join-Path $PSScriptRoot "FileTransfer.cs"), (Join-Path $PSScriptRoot "FileTransferWindow.cs"),
    (Join-Path $PSScriptRoot "LanDiscovery.cs"), (Join-Path $PSScriptRoot "LanDiscoveryPanel.cs"),
    (Join-Path $PSScriptRoot "LocalInfo.cs"), (Join-Path $PSScriptRoot "AgentFrames.cs"),
    (Join-Path $PSScriptRoot "AgentCatalog.cs"), (Join-Path $PSScriptRoot "AgentHost.cs"), (Join-Path $PSScriptRoot "CliSession.cs"),
    (Join-Path $PSScriptRoot "AgentPanel.cs"), (Join-Path $PSScriptRoot "DesktopPanel.cs"),
    (Join-Path $PSScriptRoot "DesktopPreferences.cs"), (Join-Path $PSScriptRoot "DesktopConsole.cs"),
    (Join-Path $PSScriptRoot "TerminalView.cs"), (Join-Path $PSScriptRoot "TerminalWindow.cs"),
    (Join-Path $PSScriptRoot "WindowsRelease.cs"), (Join-Path $PSScriptRoot "PortalBetaClient.cs"), (Join-Path $PSScriptRoot "UpdatePanel.cs"),
    (Join-Path $PSScriptRoot "SessionJournal.cs"), (Join-Path $PSScriptRoot "SessionDetails.cs"),
    (Join-Path $PSScriptRoot "LanNetwork.cs"), (Join-Path $PSScriptRoot "LanBeacon.cs"),
    (Join-Path $PSScriptRoot "PhysicalBypass.cs"),
    (Join-Path $PSScriptRoot "HostIdentity.cs"),
    (Join-Path $PSScriptRoot "TunnelCrypto.cs"), (Join-Path $PSScriptRoot "TunnelPreferences.cs"),
    (Join-Path $PSScriptRoot "RelayNodePool.cs"), (Join-Path $PSScriptRoot "NativeRemoteBridge.cs"),
    (Join-Path $PSScriptRoot "PangduStreamHostBridge.cs"),
    (Join-Path $PSScriptRoot "PhoneRemoteProtocol.cs"), (Join-Path $PSScriptRoot "PhoneRemoteWindow.cs"),
    (Join-Path $PSScriptRoot "AiScreenCapture.cs"), (Join-Path $PSScriptRoot "CommanderHub.cs"),
    (Join-Path $PSScriptRoot "LiveAgentHub.cs"), (Join-Path $PSScriptRoot "TunnelExec.cs"),
    (Join-Path $PSScriptRoot "TunnelServer.cs"),
    (Join-Path $PSScriptRoot "TunnelPanel.cs"), (Join-Path $PSScriptRoot "PeerConnector.cs"),
    (Join-Path $PSScriptRoot "ModernDesktopShell.cs")
)
$dogPng = Join-Path $PSScriptRoot "pangdu-dog.png"
if (Test-Path -LiteralPath $dogPng) { $inputs += @("/resource:$dogPng,pangdu-dog.png") }
$icon = Join-Path $PSScriptRoot "pangdu-dog.ico"
$manifest = Join-Path $PSScriptRoot "pangdu-link.manifest"
$exeInputs = @() + $inputs
if ($OpenSource) { $exeInputs += @("/define:PANGDU_OPENSOURCE") }
if (Test-Path -LiteralPath $icon) { $exeInputs += @("/win32icon:$icon") }
if (Test-Path -LiteralPath $manifest) { $exeInputs += @("/win32manifest:$manifest") }
& $csc "/target:winexe" "/out:$exe" @exeInputs
if ($LASTEXITCODE) { throw "Desktop compilation failed" }
& $csc /nologo /target:exe /codepage:65001 "/out:$fixtures\codex-acp.exe" (Join-Path $PSScriptRoot "tests\Fixture.cs")
if ($LASTEXITCODE) { throw "Test fixture compilation failed" }
& $csc /nologo /target:exe /codepage:65001 "/out:$fixtures\terminal-fixture.exe" (Join-Path $PSScriptRoot "tests\TerminalFixture.cs")
if ($LASTEXITCODE) { throw "Terminal fixture compilation failed" }
$checkDefines = if ($OpenSource) { "/define:TERMINAL_TESTS;PANGDU_OPENSOURCE" } else { "/define:TERMINAL_TESTS" }
& $csc "/target:exe" $checkDefines "/out:$checks" "/main:Pangdu.Link.Checks" @inputs (Join-Path $PSScriptRoot "tests\Checks.cs") (Join-Path $PSScriptRoot "tests\LanDiscoveryChecks.cs") (Join-Path $PSScriptRoot "tests\AgentChecks.cs") (Join-Path $PSScriptRoot "tests\TerminalChecks.cs") (Join-Path $PSScriptRoot "tests\UpdateChecks.cs") (Join-Path $PSScriptRoot "tests\NativeAndCommanderChecks.cs") (Join-Path $PSScriptRoot "tests\PhoneLoginStoreChecks.cs") (Join-Path $PSScriptRoot "tests\PhonePairingChecks.cs") (Join-Path $PSScriptRoot "tests\PhoneSetupChecks.cs") (Join-Path $PSScriptRoot "tests\FileTransferChecks.cs") (Join-Path $PSScriptRoot "tests\PresenceChecks.cs") (Join-Path $PSScriptRoot "tests\TunnelChecks.cs")
if ($LASTEXITCODE) { throw "Test compilation failed" }
& $checks $fixtures
if ($LASTEXITCODE) { throw "Desktop test failure" }
& (Join-Path $JavaHome "bin\javac.exe") -encoding UTF-8 -classpath $ZxingJar -d $fixtures (Join-Path $PSScriptRoot "tests\Decode.java")
if ($LASTEXITCODE) { throw "QR decoder test compilation failed" }
& (Join-Path $JavaHome "bin\java.exe") "-Djava.awt.headless=true" -classpath "$fixtures;$ZxingJar" Decode $fixtures
if ($LASTEXITCODE) { throw "QR decode failed" }

if ($Package) {
    if (!$StreamHostExe) {
        foreach ($cand in @(
            (Join-Path $root "stream-engine\net-engine\bin\pangdu-stream-host.exe"),
            (Join-Path $root "pangdu-stream\net-engine\bin\pangdu-stream-host.exe"),
            (Join-Path $PSScriptRoot "..\..\pangdu-stream\net-engine\bin\pangdu-stream-host.exe")
        )) { if (Test-Path -LiteralPath $cand) { $StreamHostExe = (Resolve-Path -LiteralPath $cand).Path; break } }
    }
    if (!$StreamCapExe) {
        foreach ($cand in @(
            (Join-Path $root "stream-engine\win-capture\bin\pangdu-stream-cap.exe"),
            (Join-Path $root "pangdu-stream\win-capture\bin\pangdu-stream-cap.exe"),
            (Join-Path $PSScriptRoot "..\..\pangdu-stream\win-capture\bin\pangdu-stream-cap.exe")
        )) { if (Test-Path -LiteralPath $cand) { $StreamCapExe = (Resolve-Path -LiteralPath $cand).Path; break } }
    }
    if (!$AllowMissingStreamBinaries) {
        if (!$StreamHostExe -or !(Test-Path -LiteralPath $StreamHostExe)) { throw "Missing required 60FPS engine binary: pangdu-stream-host.exe (pass -StreamHostExe or build stream-engine/net-engine first)" }
        if (!$StreamCapExe -or !(Test-Path -LiteralPath $StreamCapExe)) { throw "Missing required 60FPS capture binary: pangdu-stream-cap.exe (pass -StreamCapExe or build stream-engine/win-capture first)" }
    }

    New-Item -ItemType Directory -Path $Delivery -Force | Out-Null
    $zip = Join-Path $Delivery "pangdu-link-v0.014-windows.zip"
    if (Test-Path -LiteralPath $zip) { Remove-Item -LiteralPath $zip -Force }

    $stageDir = Join-Path $build "pkg-stage"
    if (Test-Path -LiteralPath $stageDir) { Remove-Item -LiteralPath $stageDir -Recurse -Force }
    New-Item -ItemType Directory -Path $stageDir -Force | Out-Null

    foreach ($f in @(
        $exe,
        (Join-Path $PSScriptRoot "INSTALL.txt"),
        (Join-Path $PSScriptRoot "THIRD_PARTY_NOTICES.txt"),
        (Join-Path $root "LICENSE"),
        (Join-Path $root "NOTICE")
    )) {
        Copy-Item -LiteralPath $f -Destination (Join-Path $stageDir ([IO.Path]::GetFileName($f))) -Force
    }

    if ($StreamHostExe -and $StreamCapExe) {
        $rtDir = Join-Path $stageDir ".runtime\stream"
        New-Item -ItemType Directory -Path $rtDir -Force | Out-Null
        Copy-Item -LiteralPath $StreamHostExe -Destination (Join-Path $rtDir "pangdu-stream-host.exe") -Force
        Copy-Item -LiteralPath $StreamCapExe -Destination (Join-Path $rtDir "pangdu-stream-cap.exe") -Force
    }

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [System.IO.Compression.ZipFile]::CreateFromDirectory($stageDir, $zip, [System.IO.Compression.CompressionLevel]::Optimal, $false)

    # Verify ZIP manifest contains all expected files including native stream binaries
    $zf = [System.IO.Compression.ZipFile]::OpenRead($zip)
    try {
        $entries = @($zf.Entries | ForEach-Object { $_.FullName.Replace('\', '/') })
    } finally { $zf.Dispose() }
    $expected = @("pangdu-link.exe", "INSTALL.txt", "THIRD_PARTY_NOTICES.txt", "LICENSE", "NOTICE")
    if (!$AllowMissingStreamBinaries) {
        $expected += @(".runtime/stream/pangdu-stream-host.exe", ".runtime/stream/pangdu-stream-cap.exe")
    }
    foreach ($req in $expected) {
        if ($entries -notcontains $req) { throw "Release ZIP manifest check failed: missing $req (found: $($entries -join ', '))" }
    }

    $hash = (Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash
    Set-Content -LiteralPath "$zip.sha256" -Value "$hash  $([IO.Path]::GetFileName($zip))" -Encoding Ascii
    Write-Output "Package $zip ($hash) entries=$($entries.Count)"
}
