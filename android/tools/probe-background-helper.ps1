param(
    [ValidateSet('status','create','launch','screenshot','tap','back','release','shutdown','reject-token','reject-operation')][string]$Operation='status',
    [string]$TargetPackage,
    [int]$X=0,[int]$Y=0,
    [int]$ExpectedDisplayId=-1,
    [string]$OutputPath,
    [string]$Serial,
    [string]$Package='cn.pocket.assistant',
    [string]$AndroidRoot=(Split-Path -Parent $PSScriptRoot)
)
$ErrorActionPreference='Stop'
if ($Serial -and $Serial -notmatch '^[A-Za-z0-9._:-]+$') { throw 'Invalid ADB serial.' }
if ($Package -notmatch '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$') { throw 'Invalid app package.' }
$adb=Join-Path $AndroidRoot 'tools/sdk/platform-tools/adb.exe'
$adbArgs=@(); if($Serial){$adbArgs=@('-s',$Serial)}
$appUid=(& $adb @adbArgs shell run-as $Package id -u 2>&1 | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $appUid -notmatch '^\d+$') { throw 'The debug App is not installed or ADB is not authorized.' }
$remoteDir="/data/local/tmp/pangdu-background-$appUid"
$extra=''
if ($Operation -eq 'launch') {
    if ($TargetPackage -notmatch '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$') { throw 'Specify an allowed -TargetPackage.' }
    $extra=" '$TargetPackage'"
}
if ($Operation -eq 'tap') { $extra=" $X $Y" }
if ($Operation -eq 'back') {
    if ($ExpectedDisplayId -le 0) { throw 'BACK requires a positive -ExpectedDisplayId from the current task.' }
    $extra=" $ExpectedDisplayId"
}
if ($Operation -eq 'screenshot') {
    if (!$OutputPath) { $OutputPath=Join-Path $AndroidRoot 'background-helper/build/offscreen.png' }
    $extra=" '$remoteDir/screenshot.png'"
}
& $adb @adbArgs shell "CLASSPATH='$remoteDir/helper.jar' app_process /system/bin cn.pocket.assistant.helper.ProbeMain '$remoteDir/bridge.json' '$Operation'$extra"
if ($LASTEXITCODE -ne 0) { throw 'Probe failed; inspect the returned code. No foreground fallback was attempted.' }
if ($Operation -eq 'screenshot') {
    & $adb @adbArgs pull "$remoteDir/screenshot.png" $OutputPath
    if ($LASTEXITCODE -ne 0) { throw 'Screenshot pull failed.' }
}
