$ErrorActionPreference = 'Stop'

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$binDir = Join-Path $scriptDir 'bin'
$objDir = Join-Path $scriptDir 'obj'
New-Item -ItemType Directory -Force -Path $binDir, $objDir | Out-Null

# Locate MSVC cl.exe:
# 1) Already configured on PATH (e.g. GitHub Actions ilammy/msvc-dev-cmd or VS Developer Prompt)
# 2) Optional portable MSVC toolchain via $env:PANGDU_CPP_ROOT
# 3) Standard Visual Studio / Build Tools discovery via vswhere.exe
if (-not (Get-Command cl.exe -ErrorAction SilentlyContinue)) {
    $cppRoot = $env:PANGDU_CPP_ROOT
    if ($cppRoot -and (Test-Path -LiteralPath "$cppRoot\toolset\VC\Tools\MSVC")) {
        $msvcVer = Get-ChildItem -Directory "$cppRoot\toolset\VC\Tools\MSVC" | Sort-Object Name -Descending | Select-Object -First 1
        $sdkRoot = "$cppRoot\toolset\sdk"
        $sdkVerDir = Get-ChildItem -Directory "$sdkRoot\Include" | Sort-Object Name -Descending | Select-Object -First 1
        if ($msvcVer -and $sdkVerDir) {
            $msvc = $msvcVer.FullName
            $sdkVer = $sdkVerDir.Name
            $env:Path = "$msvc\bin\Hostx64\x64;$sdkRoot\bin\$sdkVer\x64;$env:Path"
            $env:INCLUDE = "$msvc\include;$sdkRoot\Include\$sdkVer\ucrt;$sdkRoot\Include\$sdkVer\um;$sdkRoot\Include\$sdkVer\shared;$sdkRoot\Include\$sdkVer\winrt"
            $env:LIB = "$msvc\lib\x64;$sdkRoot\Lib\$sdkVer\ucrt\x64;$sdkRoot\Lib\$sdkVer\um\x64"
        }
    }
}

if (-not (Get-Command cl.exe -ErrorAction SilentlyContinue)) {
    $vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
    if (Test-Path -LiteralPath $vswhere) {
        $vsPath = & $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
        $vcvars = if ($vsPath) { Join-Path $vsPath 'VC\Auxiliary\Build\vcvars64.bat' } else { '' }
        if ($vcvars -and (Test-Path -LiteralPath $vcvars)) {
            $envDump = cmd.exe /c "`"$vcvars`" >nul && set"
            foreach ($line in $envDump) {
                $idx = $line.IndexOf('=')
                if ($idx -gt 0) {
                    $k = $line.Substring(0, $idx)
                    $v = $line.Substring($idx + 1)
                    [System.Environment]::SetEnvironmentVariable($k, $v, 'Process')
                }
            }
        }
    }
}

if (-not (Get-Command cl.exe -ErrorAction SilentlyContinue)) {
    throw 'MSVC cl.exe not found. Run inside a Visual Studio x64 Developer Prompt, install VS C++ Build Tools, or set PANGDU_CPP_ROOT.'
}

$srcFile = Join-Path $scriptDir 'main.cpp'
$outExe = Join-Path $binDir 'pangdu-stream-cap.exe'
$objFile = Join-Path $objDir 'main.obj'

$libs = @(
    'd3d11.lib',
    'dxgi.lib',
    'mfplat.lib',
    'mfreadwrite.lib',
    'mfuuid.lib',
    'mf.lib',
    'evr.lib',
    'ole32.lib',
    'user32.lib',
    'gdi32.lib',
    'dwmapi.lib',
    'imm32.lib',
    'avrt.lib',
    'strmiids.lib',
    'propsys.lib'
)

Write-Host "[build.ps1] Compiling $srcFile -> $outExe"
& cl.exe /nologo /O2 /EHsc /std:c++17 /W3 /MT /utf-8 `
    /DUNICODE /D_UNICODE /DNOMINMAX `
    /Fo"$objFile" `
    "$srcFile" `
    /Fe"$outExe" `
    /link /NOLOGO /OPT:REF /OPT:ICF @libs

if ($LASTEXITCODE -ne 0) {
    throw "cl.exe failed with exit code $LASTEXITCODE"
}

$info = Get-Item $outExe
Write-Host ("[build.ps1] SUCCESS: {0} ({1:N0} bytes)" -f $info.FullName, $info.Length)
