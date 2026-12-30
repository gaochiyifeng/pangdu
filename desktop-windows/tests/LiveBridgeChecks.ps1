[CmdletBinding()]
param([string] $JavaHome = $env:JAVA_HOME, [string] $ZxingJar = "", [string] $QrLibrary = "")
Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot "..")).Path
$build = Join-Path $root "build\live-bridge-test"
$csc = Join-Path $env:WINDIR "Microsoft.NET\Framework64\v4.0.30319\csc.exe"
if (!$JavaHome) { $JavaHome = Join-Path $HOME ".jdks\jbr-17.0.14" }
if (!$QrLibrary) { $QrLibrary = Join-Path $root "..\..\android\tools\dev-v014\qr\lib\net40\QRCoder.dll" }
if (!$ZxingJar) {
    $cache = Join-Path $HOME ".gradle\caches\modules-2\files-2.1\com.google.zxing\core\3.5.3"
    $ZxingJar = Join-Path $cache "ca1349214a356cd7958651b2d5a0e1f3811a9c4b\core-3.5.3.jar"
}
if ((Get-FileHash -LiteralPath $QrLibrary).Hash -ne "5AE2792C76262943A4E34140BBD64B2AA7D9ED5C5822680C00D9EAA322412680") {
    throw "Unexpected QRCoder hash"
}
if ((Get-FileHash -LiteralPath $ZxingJar).Hash -ne "8D8064C1636FDAEF7189DD9055C7D59950A8940A12F2293956446EC3C109FD82") {
    throw "Unexpected ZXing hash"
}
New-Item -ItemType Directory -Path $build -Force | Out-Null
$inputs = @(
    "/nologo", "/codepage:65001", "/langversion:5", "/optimize+", "/warnaserror+", "/platform:x64",
    "/r:System.Drawing.dll", "/r:System.Windows.Forms.dll", "/r:System.Web.Extensions.dll", "/r:System.Security.dll",
    "/r:System.ServiceProcess.dll", "/r:System.IO.Compression.dll", "/r:Microsoft.CSharp.dll",
    "/r:$QrLibrary", "/resource:$QrLibrary,QRCoder.dll"
) + @((Get-ChildItem -LiteralPath $root -File -Filter "*.cs").FullName)
$exe = Join-Path $build "QA.exe"
& $csc /main:Pangdu.Live.Shell /define:PANGDU_LIVE_UNIFIED /target:exe "/out:$exe" @inputs (Join-Path $PSScriptRoot "LiveBridgeChecks.cs")
if ($LASTEXITCODE) { throw "Bridge test compilation failed" }
$results = @(& $exe $build)
if ($LASTEXITCODE) { throw "Bridge test failure" }

# Reuse the ordinary QR decoder with only the bridge's own image and JSON.
$decoder = Get-Content -LiteralPath (Join-Path $PSScriptRoot "Decode.java") -Raw -Encoding UTF8
$names = '"lan", "pinned", "ipv6", "dns", "screen", "desktop", "native-home"'
if (!$decoder.Contains($names)) { throw "Decoder fixture list changed" }
$decoder.Replace($names, '"live"') | Set-Content -LiteralPath "$build\Decode.java" -Encoding UTF8
& (Join-Path $JavaHome "bin\javac.exe") -encoding UTF-8 -classpath $ZxingJar -d $build "$build\Decode.java"
if ($LASTEXITCODE) { throw "QR decoder test compilation failed" }
$results += @(& (Join-Path $JavaHome "bin\java.exe") "-Djava.awt.headless=true" -classpath "$build;$ZxingJar" Decode $build)
if ($LASTEXITCODE) { throw "Bridge QR decoding failed" }
$results | Set-Content -LiteralPath "$build\results.txt" -Encoding UTF8
$results
