param(
    [string]$JdkPath = $(if ($env:JAVA_HOME) { $env:JAVA_HOME } else { Join-Path $HOME '.jdks/jbr-17.0.14' }),
    [string]$AndroidRoot = (Split-Path -Parent $PSScriptRoot)
)
$ErrorActionPreference = 'Stop'
$module = Join-Path $AndroidRoot 'background-helper'
$sdk = Join-Path $AndroidRoot 'tools/sdk'
$platform = Join-Path $sdk 'platforms/android-35/android.jar'
$d8 = Join-Path $sdk 'build-tools/35.0.0/lib/d8.jar'
$classes = Join-Path $module 'build/classes'
$dex = Join-Path $module 'build/dex'
$artifact = Join-Path $module 'build/pangdu-background-helper.jar'
New-Item -ItemType Directory -Force -Path $classes,$dex | Out-Null
$sources = @(Get-ChildItem -LiteralPath (Join-Path $module 'src') -Filter '*.java' -Recurse | ForEach-Object FullName)
$sources += Join-Path $AndroidRoot 'app/src/main/java/cn/pocket/assistant/background/BackgroundBinderContract.java'
& (Join-Path $JdkPath 'bin/javac.exe') -encoding UTF-8 -source 8 -target 8 -classpath $platform -d $classes @sources
if ($LASTEXITCODE -ne 0) { throw 'Helper Java compilation failed.' }
$classFiles = @(Get-ChildItem -LiteralPath $classes -Filter '*.class' -Recurse | ForEach-Object FullName)
& (Join-Path $JdkPath 'bin/java.exe') -cp $d8 com.android.tools.r8.D8 --min-api 34 --lib $platform --output $dex @classFiles
if ($LASTEXITCODE -ne 0) { throw 'Helper DEX compilation failed.' }
& (Join-Path $JdkPath 'bin/jar.exe') cf $artifact -C $dex classes.dex -C $module LICENSE -C $module NOTICE
if ($LASTEXITCODE -ne 0) { throw 'Helper packaging failed.' }
Get-Item -LiteralPath $artifact | Select-Object FullName,Length
