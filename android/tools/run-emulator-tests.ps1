param(
    [string]$Serial = 'emulator-5554',
    [Parameter(Mandatory=$true)][string[]]$Classes,
    [Parameter(Mandatory=$true)][string]$ReportPath
)
$ErrorActionPreference = 'Stop'
$adb = Join-Path $PSScriptRoot 'sdk/platform-tools/adb.exe'
if ($Serial -notmatch '^emulator-[0-9]+$') { throw 'This harness is restricted to a dedicated emulator.' }
$isEmulator = & $adb -s $Serial shell getprop ro.kernel.qemu
if ($LASTEXITCODE -ne 0 -or $isEmulator.Trim() -ne '1') { throw 'A running dedicated emulator is required.' }
foreach ($name in $Classes) {
    if ($name -notmatch '^cn\.pocket\.assistant\.[A-Za-z0-9_.]+(?:#[A-Za-z0-9_]+)?$') { throw 'Unexpected test class name.' }
}
$absoluteReport = [IO.Path]::GetFullPath($ReportPath)
New-Item -ItemType Directory -Path ([IO.Path]::GetDirectoryName($absoluteReport)) -Force | Out-Null
foreach ($permission in @('android.permission.POST_NOTIFICATIONS','android.permission.RECORD_AUDIO','android.permission.CAMERA')) {
    & $adb -s $Serial shell pm grant cn.pocket.assistant $permission
    if ($LASTEXITCODE -ne 0) { throw "Could not grant emulator test permission: $permission" }
}
& $adb -s $Serial shell am instrument -w -r -e class ($Classes -join ',') cn.pocket.assistant.test/androidx.test.runner.AndroidJUnitRunner 2>&1 | Tee-Object -FilePath $absoluteReport
$instrumentationExitCode = $LASTEXITCODE
$raw = Get-Content -LiteralPath $absoluteReport
$text = $raw -join "`n"
if ($instrumentationExitCode -ne 0 -or $text -notmatch 'OK \(\d+ tests?\)' -or $text -match 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed|INSTRUMENTATION_STATUS_CODE: -[1-4]') {
    throw "Instrumentation did not pass. See $absoluteReport"
}
