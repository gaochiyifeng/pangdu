param(
    [Parameter(Mandatory=$true)][string[]]$AllowedPackages,
    [string]$Serial,
    [string]$Package = 'cn.pocket.assistant',
    [string]$AndroidRoot = (Split-Path -Parent $PSScriptRoot)
)
$ErrorActionPreference = 'Stop'
if ($Serial -and $Serial -notmatch '^[A-Za-z0-9._:-]+$') { throw 'Invalid ADB serial.' }
if ($Package -notmatch '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$') { throw 'Invalid app package.' }
if ($AllowedPackages.Count -lt 1 -or $AllowedPackages.Count -gt 20) { throw 'Choose 1 to 20 packages.' }
foreach ($name in $AllowedPackages) { if ($name -notmatch '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$') { throw 'Invalid allowed package.' } }
$adb = Join-Path $AndroidRoot 'tools/sdk/platform-tools/adb.exe'
$adbArgs = @(); if ($Serial) { $adbArgs = @('-s',$Serial) }
$artifact = Join-Path $AndroidRoot 'background-helper/build/pangdu-background-helper.jar'
if (!(Test-Path -LiteralPath $artifact)) { throw 'Run tools/build-background-helper.ps1 first.' }
$state = (& $adb @adbArgs get-state 2>&1 | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $state -ne 'device') { throw 'Authorize this computer in the phone USB-debugging dialog first. Select -Serial if multiple devices are connected.' }
$debugUid = (& $adb @adbArgs shell run-as $Package id -u 2>&1 | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $debugUid -notmatch '^\d+$') { throw 'This prototype requires the installed debug APK; release pairing is not implemented.' }
$appUid = [int]$debugUid
if ($appUid -lt 10000 -or $appUid -ge 100000) { throw 'This prototype supports the owner profile only.' }
$packagePath = (& $adb @adbArgs shell pm path $Package 2>&1 | Out-String).Trim()
$apkMatch = [regex]::Match($packagePath, '(?m)^package:(/data/app/[A-Za-z0-9_./=+~-]+/base\.apk)\s*$')
if ($LASTEXITCODE -ne 0 -or !$apkMatch.Success) { throw 'Could not pin the installed base APK path.' }
$appApk = $apkMatch.Groups[1].Value
$apkHashOutput = (& $adb @adbArgs shell "sha256sum '$appApk'" 2>&1 | Out-String).Trim()
$appApkSha256 = ($apkHashOutput -split '\s+')[0]
if ($LASTEXITCODE -ne 0 -or $appApkSha256 -notmatch '^[a-f0-9]{64}$') { throw 'Could not pin the installed APK digest.' }
$remoteDir = "/data/local/tmp/pangdu-background-$appUid"
$remoteJar = "$remoteDir/helper.jar"
$nextJar = "$remoteDir/helper-next.jar"
$remoteConfig = "$remoteDir/bridge.json"
& $adb @adbArgs shell "mkdir -p '$remoteDir' && chmod 700 '$remoteDir' && if [ -f '$nextJar' ]; then chmod 600 '$nextJar'; fi"
if ($LASTEXITCODE -ne 0) { throw 'Cannot create shell-owned helper directory.' }
# Always use the new probe implementation to stop an older helper. Its old client may be broken.
& $adb @adbArgs push $artifact $nextJar | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'Helper upload failed.' }
& $adb @adbArgs shell "chmod 400 '$nextJar'"
if ($LASTEXITCODE -ne 0) { throw 'Cannot protect helper code.' }
$previous = (& $adb @adbArgs shell "if [ -f '$remoteConfig' ]; then CLASSPATH='$nextJar' app_process /system/bin cn.pocket.assistant.helper.ProbeMain '$remoteConfig' shutdown; fi" 2>&1 | Out-String).Trim()
if ($previous -match '"code":"unauthorized"') { throw 'Existing helper rejected its saved token; activation stopped without killing unrelated processes.' }
if ($previous -match '"stopped":true') { Start-Sleep -Milliseconds 700 }
& $adb @adbArgs shell "mv -f '$nextJar' '$remoteJar'"
if ($LASTEXITCODE -ne 0) { throw 'Could not install protected helper code.' }
$bytes = New-Object byte[] 64
$random = [Security.Cryptography.RandomNumberGenerator]::Create(); $random.GetBytes($bytes); $random.Dispose()
$token = [Convert]::ToBase64String([byte[]]$bytes[0..31]).TrimEnd('=').Replace('+','-').Replace('/','_')
$handoffNonce = [Convert]::ToBase64String([byte[]]$bytes[32..63]).TrimEnd('=').Replace('+','-').Replace('/','_')
$config = @{version=2; appUid=$appUid; appPackage=$Package; appApk=$appApk; appApkSha256=$appApkSha256; helperJar=$remoteJar; socket="pangdu_bg_$appUid"; token=$token; handoffNonce=$handoffNonce; allowedPackages=@($AllowedPackages)} | ConvertTo-Json -Compress
$temporary = Join-Path ([IO.Path]::GetTempPath()) ("pangdu-bridge-" + [guid]::NewGuid().ToString('N') + '.json')
try {
    [IO.File]::WriteAllText($temporary,$config,[Text.UTF8Encoding]::new($false))
    & $adb @adbArgs push $temporary $remoteConfig | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Config upload failed.' }
    & $adb @adbArgs shell "chmod 600 '$remoteConfig' && chmod 400 '$remoteJar'"
    # Data is sent to a child stdin. No key is interpolated into shell command text or printed.
    $start = [Diagnostics.ProcessStartInfo]::new()
    $start.FileName = $adb
    $remoteWrite = "run-as $Package sh -c 'mkdir -p no_backup && cat > no_backup/pangdu-background-bridge.json && chmod 600 no_backup/pangdu-background-bridge.json'"
    $start.Arguments = ((@($adbArgs) + @('shell')) -join ' ') + ' "' + $remoteWrite + '"'
    $start.RedirectStandardInput=$true; $start.RedirectStandardOutput=$true; $start.RedirectStandardError=$true; $start.UseShellExecute=$false; $start.CreateNoWindow=$true
    $writer = [Diagnostics.Process]::Start($start)
    $writer.StandardInput.Write($config); $writer.StandardInput.Close(); $writer.WaitForExit()
    if ($writer.ExitCode -ne 0) { throw 'Could not store activation in App-private no_backup storage.' }
    $writer.Dispose()
    & $adb @adbArgs shell "CLASSPATH='$remoteJar' nohup app_process /system/bin cn.pocket.assistant.helper.HelperMain '$remoteConfig' >'$remoteDir/helper.log' 2>&1 </dev/null &"
    if ($LASTEXITCODE -ne 0) { throw 'Helper launch failed.' }
    $ready = $false
    for ($attempt = 0; $attempt -lt 24; $attempt++) {
        $probe = (& $adb @adbArgs shell "CLASSPATH='$remoteJar' app_process /system/bin cn.pocket.assistant.helper.ProbeMain '$remoteConfig' status" 2>&1 | Out-String).Trim()
        if ($LASTEXITCODE -eq 0) {
            try { $status = $probe | ConvertFrom-Json; $ready = $status.ok -eq $true -and $status.uid -eq 2000 -and $status.transport -eq 'binder' -and $status.appBound -eq $true } catch { $ready = $false }
        }
        if ($ready) { break }
        Start-Sleep -Milliseconds 250
    }
    if (!$ready) { throw "Helper Binder handoff did not pass readiness checks ($($status.handoffError)). Open Pangdu once if force-stopped, verify the current APK/provider, then activate again. Inspect $remoteDir/helper.log. No foreground fallback was attempted." }
    Write-Output "Binder activation verified for App UID $appUid. Tokens omitted. Focus isolation supported: $($status.focusIsolationSupported)."
} finally {
    if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary }
    $token=$null; $handoffNonce=$null; $config=$null; [Array]::Clear($bytes,0,$bytes.Length)
}
