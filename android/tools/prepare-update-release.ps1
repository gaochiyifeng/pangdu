<#
.SYNOPSIS
Validate an already signed APK and prepare a local static HTTPS update directory.
.DESCRIPTION
Reads APK metadata and public signing certificates only. Does not build, sign,
upload, contact a server, open SSH configuration, or read a signing private key.
The output directory must be new or empty. Stable builds emit unsigned metadata
and an offline signing request. Finalize via stable_manifest.py after signing.
LegacyArchive is restricted to the old signer and old version range.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$ApkPath,
    [Parameter(Mandatory = $true)][string]$PreviousApkPath,
    [Parameter(Mandatory = $true)][string]$BaseUrl,
    [Parameter(Mandatory = $true)][string]$NotesPath,
    [Parameter(Mandatory = $true)][string]$OutputDirectory,
    [ValidateSet('Stable','LegacyArchive')][string]$Channel = 'Stable',
    [switch]$FirstStableInstall,
    [string]$Python = 'python',
    [string]$ExpectedPackageName = 'cn.pocket.assistant',
    [string]$JdkPath = 'C:/Users/pangdu-user/.jdks/jbr-17.0.14',
    [string]$AndroidRoot = (Split-Path -Parent $PSScriptRoot)
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

function Resolve-InputFile([string]$Path, [string]$Label) {
    $item = Get-Item -LiteralPath $Path -ErrorAction Stop
    if ($item.PSIsContainer) { throw "$Label must be a file." }
    return $item.FullName
}

$apkFile = Resolve-InputFile $ApkPath 'APK'
$previousFile = Resolve-InputFile $PreviousApkPath 'Previous APK'
$notesFile = Resolve-InputFile $NotesPath 'Release notes'
if ($ExpectedPackageName -notmatch '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$') {
    throw 'ExpectedPackageName is invalid.'
}

$publicBase = $null
if (-not [Uri]::TryCreate($BaseUrl, [UriKind]::Absolute, [ref]$publicBase) -or
    $publicBase.Scheme -ne 'https' -or [string]::IsNullOrWhiteSpace($publicBase.Host) -or
    $publicBase.UserInfo -or $publicBase.Query -or $publicBase.Fragment -or
    $publicBase.IsLoopback -or $publicBase.HostNameType -ne [UriHostNameType]::Dns -or
    -not $publicBase.Host.Contains('.') -or $publicBase.Host.EndsWith('.local') -or
    $publicBase.Host.EndsWith('.localhost')) {
    throw 'BaseUrl must be a public HTTPS domain directory without credentials, query or fragment.'
}
$base = $publicBase.AbsoluteUri.TrimEnd('/') + '/'
$policy = ConvertFrom-StringData -StringData ([IO.File]::ReadAllText((Join-Path $PSScriptRoot 'release-policy.properties')))
if ($Channel -eq 'Stable') {
    if ($ExpectedPackageName -cne 'cn.pocket.assistant' -or ($base + 'latest.json') -cne $policy.stableFeed) {
        throw 'Stable release channel does not match the registered application and feed.'
    }
    if ($policy.approvedSha256 -cnotmatch '^[0-9a-f]{64}$' -or $policy.approvedSha256 -ceq $policy.legacyDebugSha256) {
        throw 'No approved release certificate. The legacy debug and unapproved candidate identities cannot publish.'
    }
    if ($policy.highestPublishedCode -notmatch '^[0-9]+$' -or [long]$policy.highestPublishedCode -lt 13) {
        throw 'The highest published version code has not been confirmed.'
    }
} elseif ($FirstStableInstall -or $base -cne 'https://legacy.example.com/pangdu-updates/' -or $ExpectedPackageName -cne 'cn.pocket.assistant') {
    throw 'Legacy archives use the old application and origin only.'
}

$utf8 = [Text.UTF8Encoding]::new($false, $true)
$notesInfo = Get-Item -LiteralPath $notesFile
if ($notesInfo.Length -gt 48KB) { throw 'Release notes must fit within 48 KiB of UTF-8.' }
$notes = [IO.File]::ReadAllText($notesFile, $utf8).Trim()
if ([string]::IsNullOrWhiteSpace($notes)) { throw 'Release notes are empty.' }
$apkInfo = Get-Item -LiteralPath $apkFile
if ($apkInfo.Length -lt 1 -or $apkInfo.Length -gt 400MB) { throw 'APK must be between 1 byte and 400 MiB.' }

$java = Join-Path $JdkPath 'bin/java.exe'
if (-not (Test-Path -LiteralPath $java -PathType Leaf)) { throw 'Set -JdkPath to an installed JDK 17 or newer.' }
$buildToolsRoot = Join-Path $AndroidRoot 'tools/sdk/build-tools'
$candidates = @(Get-ChildItem -LiteralPath $buildToolsRoot -Directory |
    Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' } |
    Sort-Object { [version]$_.Name } -Descending)
if ($candidates.Count -eq 0) { throw 'No stable Android SDK build-tools installation found.' }
$aapt = Join-Path $candidates[0].FullName 'aapt2.exe'
$signer = Join-Path $candidates[0].FullName 'lib/apksigner.jar'
if (-not (Test-Path -LiteralPath $aapt -PathType Leaf) -or -not (Test-Path -LiteralPath $signer -PathType Leaf)) {
    throw 'aapt2 and apksigner.jar are required in Android SDK build-tools.'
}

function Read-ApkMetadata([string]$Path) {
    $badging = (& $aapt dump badging $Path 2>&1 | Out-String)
    if ($LASTEXITCODE -ne 0) { throw 'aapt2 could not read APK metadata.' }
    $package = [regex]::Match($badging, "(?m)^package: name='([^']+)' versionCode='(\d+)' versionName='([^']*)'([^\r\n]*)")
    $sdk = [regex]::Match($badging, "(?m)^(?:minSdkVersion|sdkVersion):'(\d+)'\s*$")
    if (-not $package.Success -or -not $sdk.Success) { throw 'APK package/version/minSdk metadata is incomplete.' }
    [long]$code = 0
    if (-not [long]::TryParse($package.Groups[2].Value, [ref]$code) -or $code -lt 1) { throw 'APK versionCode must be a positive integer.' }
    $major = [regex]::Match($package.Groups[4].Value, "versionCodeMajor='(\d+)'")
    if ($major.Success -and $major.Groups[1].Value -ne '0') {
        throw 'versionCodeMajor is not supported by this release script; do not truncate a long version.'
    }
    [int]$minSdk = 0
    if (-not [int]::TryParse($sdk.Groups[1].Value, [ref]$minSdk) -or $minSdk -lt 1) { throw 'APK minSdk is invalid.' }
    if ([string]::IsNullOrWhiteSpace($package.Groups[3].Value)) { throw 'APK versionName is empty.' }
    $verification = (& $java -jar $signer verify --print-certs $Path 2>&1 | Out-String)
    if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
    $certificates = @([regex]::Matches($verification, '(?m)^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})\s*$') |
        ForEach-Object { $_.Groups[1].Value.ToLowerInvariant() } | Sort-Object -Unique)
    if ($certificates.Count -eq 0) { throw 'No verified APK signer certificate found.' }
    if ($Channel -eq 'Stable' -and $Path -cne $previousFile) {
        if ($badging -match '(?m)^application-debuggable\s*$' -or $badging -notmatch "(?m)^native-code:\s*'arm64-v8a'\s*$") {
            throw 'Public release requires a non-debuggable ARM64-only APK.'
        }
    }
    return [pscustomobject]@{
        PackageName = $package.Groups[1].Value
        VersionCode = $code
        VersionName = $package.Groups[3].Value
        MinSdk = $minSdk
        Signers = ($certificates -join ',')
    }
}

$current = Read-ApkMetadata $apkFile
$previous = Read-ApkMetadata $previousFile
if ($current.PackageName -cne $ExpectedPackageName -or $previous.PackageName -cne $ExpectedPackageName) {
    throw 'Both APKs must use the expected package name.'
}
if ($current.VersionCode -le $previous.VersionCode) { throw 'New APK versionCode must be greater than the previous installed/released APK.' }
if ($Channel -eq 'Stable') {
    if ($current.Signers -cne $policy.approvedSha256 -or $current.VersionCode -le [long]$policy.highestPublishedCode) {
        throw 'Stable APK signer or allocated version failed release policy.'
    }
    if ($FirstStableInstall) {
        if ($previous.Signers -cne $policy.legacyDebugSha256 -or $previous.VersionCode -ne [long]$policy.highestPublishedCode) {
            throw 'Initial installation requires the registered last legacy baseline.'
        }
        Write-Warning 'New identity, clean installation only. This is not an in-place upgrade for legacy users.'
    } elseif ($current.Signers -cne $previous.Signers) {
        throw 'APK signing certificates differ. Keep the previous install and user data intact.'
    }
} elseif ($current.Signers -cne $previous.Signers -or $current.Signers -cne $policy.legacyDebugSha256 -or $current.VersionCode -gt 13) {
    throw 'Legacy archive may only reconstruct historical packages through version 13.'
}

$hash = (Get-FileHash -LiteralPath $apkFile -Algorithm SHA256).Hash.ToLowerInvariant()
$versionSlug = [regex]::Replace($current.VersionName, '[^A-Za-z0-9._-]', '_')
if ($versionSlug.Length -gt 80) { $versionSlug = $versionSlug.Substring(0, 80) }
$apkName = 'pangdu-{0}-{1}-{2}.apk' -f $versionSlug, $current.VersionCode, $hash.Substring(0, 12)
$manifest = [ordered]@{
    packageName = $current.PackageName
    versionCode = $current.VersionCode
    versionName = $current.VersionName
    minSdk = $current.MinSdk
    apkUrl = $base + 'apks/' + $apkName
    sha256 = $hash
    sizeBytes = [long]$apkInfo.Length
    notes = $notes
}
$json = ($manifest | ConvertTo-Json -Depth 4) + "`n"
if ($utf8.GetByteCount($json) -gt 64KB) { throw 'latest.json exceeds the app limit of 64 KiB.' }

$outputRoot = [IO.Path]::GetFullPath($OutputDirectory)
if (Test-Path -LiteralPath $outputRoot) {
    $outputInfo = Get-Item -LiteralPath $outputRoot
    if (-not $outputInfo.PSIsContainer -or ($outputInfo.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw 'OutputDirectory must be a normal directory, not a file or junction/symlink.'
    }
    if (@(Get-ChildItem -LiteralPath $outputRoot -Force).Count -ne 0) { throw 'OutputDirectory must be new or empty; existing release files are never overwritten.' }
}
New-Item -ItemType Directory -Path $outputRoot -Force | Out-Null
$apkDirectory = Join-Path $outputRoot 'apks'
New-Item -ItemType Directory -Path $apkDirectory | Out-Null
$copiedApk = Join-Path $apkDirectory $apkName
Copy-Item -LiteralPath $apkFile -Destination $copiedApk
if ((Get-Item -LiteralPath $copiedApk).Length -ne $apkInfo.Length -or
    (Get-FileHash -LiteralPath $copiedApk -Algorithm SHA256).Hash.ToLowerInvariant() -cne $hash) {
    throw 'APK changed during preparation. No latest.json was written; use a new empty output directory and retry.'
}
$copied = Read-ApkMetadata $copiedApk
if ($copied.PackageName -cne $current.PackageName -or $copied.VersionCode -ne $current.VersionCode -or
    $copied.VersionName -cne $current.VersionName -or $copied.MinSdk -ne $current.MinSdk -or
    $copied.Signers -cne $current.Signers) {
    throw 'Copied APK metadata changed during preparation. No latest.json was written.'
}
if ($Channel -eq 'Stable') {
    $request = Join-Path $outputRoot 'unsigned.json'
    [IO.File]::WriteAllText($request, $json, $utf8)
    & $Python -B (Join-Path $PSScriptRoot 'stable_manifest.py') prepare $request
    if ($LASTEXITCODE -ne 0) { throw 'Manifest preparation failed. No stable feed was emitted.' }
} else {
    [IO.File]::WriteAllText((Join-Path $outputRoot 'latest.json'), $json, $utf8)
}
Write-Output "Prepared locally: $outputRoot"
Write-Output "Package: $($current.PackageName); version: $($current.VersionName) ($($current.VersionCode)); minSdk: $($current.MinSdk)"
Write-Output "APK: $apkName; sizeBytes: $($apkInfo.Length); sha256: $hash"
Write-Output 'Local preparation only. No files were uploaded or signed.'
