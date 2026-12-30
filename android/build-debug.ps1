param(
    [string[]]$Tasks = @('assembleDebug', 'testDebugUnitTest', 'lintDebug'),
    [string]$JdkPath = 'C:/Users/pangdu-user/.jdks/jbr-17.0.14'
)
$ErrorActionPreference = 'Stop'
$projectRoot = $PSScriptRoot
$buildRoot = $projectRoot
if ($projectRoot -match '[^\x00-\x7F]') {
    # Java 17's Windows launcher reads @argument files in the native code page.
    # Use an ASCII junction so Gradle worker classpaths stay portable; all real
    # files remain in the user's chosen project directory.
    $buildRoot = Join-Path ([System.IO.Path]::GetPathRoot($projectRoot)) 'pocket-assistant-android'
    if (Test-Path -LiteralPath $buildRoot) {
        $existingLink = Get-Item -LiteralPath $buildRoot
        $expectedTarget = [System.IO.Path]::GetFullPath($projectRoot).TrimEnd('\', '/')
        $actualTarget = if ($existingLink.Target) { [System.IO.Path]::GetFullPath([string]@($existingLink.Target)[0]).TrimEnd('\', '/') } else { '' }
        if ($existingLink.LinkType -ne 'Junction' -or $actualTarget -ne $expectedTarget) {
            throw "The build alias $buildRoot already exists and does not point to this project. It has not been changed."
        }
    } else {
        New-Item -ItemType Junction -Path $buildRoot -Target $projectRoot | Out-Null
    }
}
$savedJavaHome = $env:JAVA_HOME
$savedSdkRoot = $env:ANDROID_HOME
$savedGradleCache = $env:GRADLE_USER_HOME
$savedJavaOptions = $env:JAVA_TOOL_OPTIONS
try {
    if (-not (Test-Path -LiteralPath (Join-Path $JdkPath 'bin/java.exe'))) {
        throw 'A JDK 17 installation is required. Pass -JdkPath with its directory.'
    }
    $env:JAVA_HOME = $JdkPath
    $env:ANDROID_HOME = Join-Path $buildRoot 'tools/sdk'
    $env:GRADLE_USER_HOME = Join-Path $buildRoot 'tools/gradle-cache'
    # Some Windows JDK 17 builds fail when opening their internal UNIX-domain
    # socket pipe. An unavailable directory makes the JDK use TCP loopback.
    # This setting and the proxy below apply only to this build process.
    $unavailableSocketDirectory = Join-Path ([System.IO.Path]::GetTempPath()) ('pocket-tcp-fallback-' + [Guid]::NewGuid().ToString('N'))
    $javaOptions = @($savedJavaOptions, ('-Djdk.net.unixdomain.tmpdir="' + $unavailableSocketDirectory + '"'))
    $proxySettings = Get-ItemProperty -LiteralPath 'HKCU:/Software/Microsoft/Windows/CurrentVersion/Internet Settings' -ErrorAction SilentlyContinue
    if ($null -ne $proxySettings -and $proxySettings.ProxyEnable -eq 1 -and $proxySettings.ProxyServer) {
        $proxyServers = [string]$proxySettings.ProxyServer
        foreach ($protocol in @('http', 'https')) {
            $proxyAddress = $proxyServers
            if ($proxyServers.Contains('=')) {
                $proxyAddress = ($proxyServers.Split(';') | Where-Object { $_.StartsWith($protocol + '=') } | Select-Object -First 1) -replace '^[^=]+=', ''
            }
            if ($proxyAddress) {
                if ($proxyAddress -notmatch '^https?://') { $proxyAddress = 'http://' + $proxyAddress }
                $proxyUri = [Uri]$proxyAddress
                if ($proxyUri.Host -and -not $proxyUri.UserInfo) {
                    $javaOptions += "-D$protocol.proxyHost=$($proxyUri.Host)"
                    $javaOptions += "-D$protocol.proxyPort=$($proxyUri.Port)"
                }
            }
        }
        $javaOptions += '-Dhttp.nonProxyHosts=localhost|127.*|[::1]'
    }
    $env:JAVA_TOOL_OPTIONS = ($javaOptions | Where-Object { $_ }) -join ' '
    $localGradle = Join-Path $projectRoot 'tools/gradle-8.11.1/bin/gradle.bat'
    Push-Location -LiteralPath $buildRoot
    try {
        if (Test-Path -LiteralPath $localGradle) {
            & $localGradle @Tasks --no-daemon --console=plain
        } else {
            & (Join-Path $projectRoot 'gradlew.bat') @Tasks --no-daemon --console=plain
        }
        if ($LASTEXITCODE -ne 0) { throw "Gradle failed with exit code $LASTEXITCODE" }
    } finally { Pop-Location }
} finally {
    $env:JAVA_HOME = $savedJavaHome
    $env:ANDROID_HOME = $savedSdkRoot
    $env:GRADLE_USER_HOME = $savedGradleCache
    $env:JAVA_TOOL_OPTIONS = $savedJavaOptions
}
