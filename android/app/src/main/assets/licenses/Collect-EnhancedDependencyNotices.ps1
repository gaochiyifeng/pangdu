# Reproduce the v0.009 notices from fixed upstream revisions. No application code is changed.
$ErrorActionPreference = 'Stop'
$noticeRoot = $PSScriptRoot
$sourceRoot = Join-Path $noticeRoot 'sources'
New-Item -ItemType Directory -Force -Path $sourceRoot | Out-Null
$downloads = @(
    @{file='libadb-3.1.1-COPYING.txt';url='https://raw.githubusercontent.com/MuntashirAkon/libadb-android/c849886ebc6d48e7b46d967e78a6bb65c90c3b74/COPYING'},
    @{file='libadb-3.1.1-Apache-2.0.txt';url='https://raw.githubusercontent.com/MuntashirAkon/libadb-android/c849886ebc6d48e7b46d967e78a6bb65c90c3b74/LICENSES/Apache-2.0'},
    @{file='libadb-3.1.1-BSD-3-Clause.txt';url='https://raw.githubusercontent.com/MuntashirAkon/libadb-android/c849886ebc6d48e7b46d967e78a6bb65c90c3b74/LICENSES/BSD-3-Clause'},
    @{file='libadb-3.1.1-MIT.txt';url='https://raw.githubusercontent.com/MuntashirAkon/libadb-android/c849886ebc6d48e7b46d967e78a6bb65c90c3b74/LICENSES/MIT'},
    @{file='libsu-6.0.0-LICENSE.txt';url='https://raw.githubusercontent.com/topjohnwu/libsu/8c3e80ffe466b89ff875471e542d77e6a1b480c5/LICENSE'},
    @{file='Shizuku-API-13.1.5-LICENSE.txt';url='https://raw.githubusercontent.com/RikkaApps/Shizuku-API/fc653fa67b73388be5643763d30a5b11fec2c7cb/LICENSE'},
    @{file='Conscrypt-2.5.3-LICENSE.txt';url='https://raw.githubusercontent.com/google/conscrypt/fd209de6167201e4f3bca5b99c6db9f08d1843c6/LICENSE'},
    @{file='Conscrypt-2.5.3-NOTICE.txt';url='https://raw.githubusercontent.com/google/conscrypt/fd209de6167201e4f3bca5b99c6db9f08d1843c6/NOTICE'},
    @{file='Conscrypt-2.5.3-Harmony-LICENSE.txt';url='https://raw.githubusercontent.com/google/conscrypt/fd209de6167201e4f3bca5b99c6db9f08d1843c6/licenses/LICENSE.harmony.txt'},
    @{file='Conscrypt-2.5.3-Netty-LICENSE.txt';url='https://raw.githubusercontent.com/google/conscrypt/fd209de6167201e4f3bca5b99c6db9f08d1843c6/licenses/LICENSE.netty.txt'},
    @{file='Conscrypt-BoringSSL-49f0329-LICENSE.txt';url='https://raw.githubusercontent.com/google/boringssl/49f0329110a1d93a5febc2bceceedc655d995420/LICENSE'},
    @{file='BouncyCastle-1.81-LICENSE.html';url='https://raw.githubusercontent.com/bcgit/bc-java/228211ecb973fe87fdd0fc4ab16ba0446ec1a29c/LICENSE.html'},
    @{file='SPAKE2-LGPL-3.0.txt';url='https://raw.githubusercontent.com/MuntashirAkon/spake2-java/7615ddd680b990e14513ebb66eac4cb0dbf82464/LICENSE'},
    @{file='GPL-3.0.txt';url='https://www.gnu.org/licenses/gpl-3.0.txt'},
    @{file='sources/spake2-java-2.2.1-7615ddd.zip';url='https://codeload.github.com/MuntashirAkon/spake2-java/zip/7615ddd680b990e14513ebb66eac4cb0dbf82464'},
    @{file='sources/spake2-c-0d15933.zip';url='https://codeload.github.com/MuntashirAkon/spake2-c/zip/0d15933e5ba3e662cb01245a7ac0dc9fca3eac31'},
    @{file='sources/libadb-android-3.1.1-c849886.zip';url='https://codeload.github.com/MuntashirAkon/libadb-android/zip/c849886ebc6d48e7b46d967e78a6bb65c90c3b74'},
    @{file='sources/libsu-6.0.0-8c3e80f.zip';url='https://codeload.github.com/topjohnwu/libsu/zip/8c3e80ffe466b89ff875471e542d77e6a1b480c5'},
    @{file='sources/documentfile-1.0.1-sources.jar';url='https://dl.google.com/dl/android/maven2/androidx/documentfile/documentfile/1.0.1/documentfile-1.0.1-sources.jar'},
    @{file='sources/shizuku-api-13.1.5-sources.jar';url='https://repo.maven.apache.org/maven2/dev/rikka/shizuku/api/13.1.5/api-13.1.5-sources.jar'},
    @{file='sources/shizuku-provider-13.1.5-sources.jar';url='https://repo.maven.apache.org/maven2/dev/rikka/shizuku/provider/13.1.5/provider-13.1.5-sources.jar'},
    @{file='sources/shizuku-aidl-13.1.5-sources.jar';url='https://repo.maven.apache.org/maven2/dev/rikka/shizuku/aidl/13.1.5/aidl-13.1.5-sources.jar'},
    @{file='sources/shizuku-shared-13.1.5-sources.jar';url='https://repo.maven.apache.org/maven2/dev/rikka/shizuku/shared/13.1.5/shared-13.1.5-sources.jar'}
)
$manifest = @()
foreach ($item in $downloads) {
    $target = Join-Path $noticeRoot $item.file
    Invoke-WebRequest -Uri $item.url -OutFile $target
    if ((Get-Item -LiteralPath $target).Length -eq 0) { throw "Empty upstream file: $($item.file)" }
    $manifest += [ordered]@{file=$item.file; url=$item.url; bytes=(Get-Item -LiteralPath $target).Length; sha256=(Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash.ToLowerInvariant()}
}

# Keep actual original copyright/permission headers, not only generic license templates.
Add-Type -AssemblyName System.IO.Compression.FileSystem
function Export-Headers([string]$archiveName, [string]$outputName, [string]$entryFilter) {
    $zip = [System.IO.Compression.ZipFile]::OpenRead((Join-Path $noticeRoot $archiveName))
    try {
        $sections = @()
        foreach ($entry in $zip.Entries) {
            if ($entry.FullName -notmatch $entryFilter) { continue }
            $reader = [System.IO.StreamReader]::new($entry.Open())
            try { $body = $reader.ReadToEnd() } finally { $reader.Dispose() }
            $comments = [regex]::Matches($body, '(?s)/\*.*?\*/|//[^\r\n]*') | ForEach-Object { $_.Value } | Where-Object { $_ -match 'Copyright|SPDX|[Ll]icens|[Pp]ublic [Dd]omain|Permission to' } | Select-Object -Unique
            if ($comments) { $sections += "FILE: $($entry.FullName)`n$($comments -join "`n")" }
        }
        [System.IO.File]::WriteAllText((Join-Path $noticeRoot $outputName), ($sections -join "`n`n------------------------------------------------------------`n`n"), [System.Text.UTF8Encoding]::new($false))
    } finally { $zip.Dispose() }
}
Export-Headers 'sources/libadb-android-3.1.1-c849886.zip' 'libadb-3.1.1-SOURCE-NOTICES.txt' '/libadb/src/main/.*\.(java|kt)$'
Export-Headers 'sources/libsu-6.0.0-8c3e80f.zip' 'libsu-6.0.0-SOURCE-NOTICES.txt' '/(core|service)/src/main/.*\.(java|kt|c|cpp|h)$'
Export-Headers 'sources/spake2-java-2.2.1-7615ddd.zip' 'SPAKE2-Android-SOURCE-NOTICES.txt' '/android/src/main/.*\.(java|cpp|h)$'
Export-Headers 'sources/spake2-c-0d15933.zip' 'SPAKE2-C-SOURCE-NOTICES.txt' '\.(c|h)$'
Export-Headers 'sources/documentfile-1.0.1-sources.jar' 'DocumentFile-1.0.1-SOURCE-NOTICES.txt' '\.java$'
[System.IO.File]::WriteAllText((Join-Path $noticeRoot 'ENHANCED-SOURCE-MANIFEST.json'), ([ordered]@{checked='2026-11-07'; files=$manifest} | ConvertTo-Json -Depth 6), [System.Text.UTF8Encoding]::new($false))
$manifest | ForEach-Object { [pscustomobject]@{file=$_.file; bytes=$_.bytes; sha256=$_.sha256} } | ConvertTo-Json -Depth 3
