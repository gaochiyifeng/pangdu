param(
    [ValidateSet('arm64-v8a', 'x86_64')][string]$Abi = 'arm64-v8a',
    [ValidateRange(14, 2100000000)][int]$VersionCode,
    [switch]$SmokeTests,
    [switch]$Checks
)
$ErrorActionPreference = 'Stop'
if (-not $PSBoundParameters.ContainsKey('VersionCode')) {
    throw 'Specify the approved -VersionCode for release. Run build-debug.ps1 for local testing.'
}
$buildTasks = @(':app:assembleRelease', '-Ppangdu.releaseSigning=true', ('-Ppangdu.versionCode=' + $VersionCode), ('-Ppangdu.releaseAbi=' + $Abi), '--max-workers=1')
if ($SmokeTests) {
    $buildTasks += @('-Ppangdu.releaseTests=true', ':app:assembleReleaseAndroidTest')
}
if ($Checks) {
    $buildTasks += @(':app:testReleaseUnitTest', ':mika-control-core:test', ':app:lintRelease')
}
& (Join-Path $PSScriptRoot 'build-debug.ps1') -Tasks $buildTasks
