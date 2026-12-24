# fetch-toolchain.ps1 — downloads portable JDK 17, Kotlin 2.1.10, and Android build-tools/platform.
# Installs nothing system-wide: everything extracts into .\tools\android-build by default.
[CmdletBinding(SupportsShouldProcess = $true)]
param(
    [string]$Root = ""
)
$ErrorActionPreference = "Stop"
$tls = [Net.SecurityProtocolType]::Tls12
if ([Enum]::GetNames([Net.SecurityProtocolType]) -contains 'Tls13') { $tls = $tls -bor [Net.SecurityProtocolType]::Tls13 }
[Net.ServicePointManager]::SecurityProtocol = $tls

function Assert-NoToolchainReservedDeviceName {
    param([Parameter(Mandatory = $true)][string]$PathText)
    $cleaned = $PathText -replace '^\\\\[?.]\\', ''
    $segs = $cleaned -split '[\\/]'
    for ($i = 0; $i -lt $segs.Count; $i++) {
        $seg = $segs[$i]
        if ([string]::IsNullOrWhiteSpace($seg)) { continue }
        if ($i -eq 0 -and $seg -match '^[A-Za-z]:\z') { continue }
        $checkSeg = $seg
        if ($i -eq 0 -and $seg -match '^[A-Za-z]:(.+)\z') {
            $checkSeg = $Matches[1]
        }
        if ($checkSeg.IndexOf(':') -ge 0) {
            throw "Refusing colon/NTFS alternate data stream segment '$seg' in path: $PathText"
        }
        $base = (($checkSeg.TrimEnd(' ', '.')) -split '\.', 2)[0].TrimEnd(' ')
        if ($base -match '^(?i)(?:CON|CONIN\$|CONOUT\$|PRN|AUX|NUL|COM[0-9\u00B9\u00B2\u00B3]|LPT[0-9\u00B9\u00B2\u00B3])\z') {
            throw "Refusing Windows reserved device name segment '$seg' in path: $PathText"
        }
    }
}

function Assert-NoToolchainReparsePoint {
    param([Parameter(Mandatory = $true)][string]$Path)
    $cur = [System.IO.Path]::GetFullPath($Path)
    while (-not [string]::IsNullOrEmpty($cur)) {
        $item = Get-Item -LiteralPath $cur -Force -ErrorAction SilentlyContinue
        if ($null -ne $item -and ([int]$item.Attributes -ne -1) -and (($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0)) {
            throw "Refusing symlink/reparse point in path: $cur"
        }
        $parent = Split-Path -Parent $cur
        if ([string]::IsNullOrEmpty($parent) -or $parent -eq $cur) { break }
        $cur = $parent
    }
}

if ([string]::IsNullOrWhiteSpace($Root)) {
    $Root = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot "tools\android-build"))
} else {
    if ($null -ne $ExecutionContext -and $null -ne $ExecutionContext.SessionState -and ($Root -notmatch '^\\\\[?.]\\')) {
        $prov = $null; $drv = $null
        try {
            $resolvedRoot = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Root, [ref]$prov, [ref]$drv)
        } catch [System.Management.Automation.DriveNotFoundException] {
            Assert-NoToolchainReservedDeviceName -PathText $Root
            throw
        }
        if ($null -eq $prov -or $prov.Name -ne 'FileSystem') {
            $pName = if ($null -ne $prov) { $prov.Name } else { 'unknown' }
            throw "Refusing non-FileSystem PSProvider '$pName' for -Root: $Root"
        }
        Assert-NoToolchainReservedDeviceName -PathText $Root
        Assert-NoToolchainReservedDeviceName -PathText $resolvedRoot
        $Root = [System.IO.Path]::GetFullPath($resolvedRoot)
    } else {
        Assert-NoToolchainReservedDeviceName -PathText $Root
        if ([System.IO.Path]::IsPathRooted($Root)) {
            $Root = [System.IO.Path]::GetFullPath($Root)
        } else {
            $Root = [System.IO.Path]::GetFullPath((Join-Path $PWD.ProviderPath $Root))
        }
        Assert-NoToolchainReservedDeviceName -PathText $Root
    }
}
$rootDrive = [System.IO.Path]::GetPathRoot($Root)
if (-not [string]::IsNullOrEmpty($rootDrive) -and $Root.Length -gt $rootDrive.Length) {
    $Root = $Root.TrimEnd('\', '/')
}
Assert-NoToolchainReservedDeviceName -PathText $Root
Assert-NoToolchainReparsePoint -Path $Root

$dlDir = Join-Path $Root "dl"
Assert-NoToolchainReservedDeviceName -PathText $dlDir
Assert-NoToolchainReparsePoint -Path $dlDir

foreach ($dirPath in @($Root, $dlDir)) {
    if (Test-Path -LiteralPath $dirPath -PathType Leaf) {
        throw "Refusing existing regular file where toolchain directory is required: $dirPath"
    }
}

$items = @(
    @{
        name   = "jdk17.zip"
        url    = "https://github.com/adoptium/temurin17-binaries/releases/download/jdk-17.0.20.1%2B1/OpenJDK17U-jdk_x64_windows_hotspot_17.0.20.1_1.zip"
        sha256 = "e53a79c3c3d86865bd7e787903884331068e71321714ffd44f145785affc7cb0"
    },
    @{
        name   = "kotlin-2.1.10.zip"
        url    = "https://github.com/JetBrains/kotlin/releases/download/v2.1.10/kotlin-compiler-2.1.10.zip"
        sha256 = "c6e9e2636889828e19c8811d5ab890862538c89dc2a3101956dfee3c2a8ba6b1"
    },
    @{
        name   = "build-tools.zip"
        url    = "https://dl.google.com/android/repository/build-tools_r34-windows.zip"
        sha256 = "9be665ad74ef22bf0e489b37db465074484df79b95f26d759945d5c25a47b326"
    },
    @{
        name   = "platform-34-ext7.zip"
        url    = "https://dl.google.com/android/repository/platform-34-ext7_r03.zip"
        sha256 = "16fdb74c55e59ae3ef52def135aec713508467bd56d7dabcd8c9be31fa8b20f3"
    }
)

function Get-ArchiveSha256([string]$Path) {
    $sha = [System.Security.Cryptography.SHA256]::Create()
    $stream = $null
    try {
        $stream = [System.IO.File]::OpenRead($Path)
        $hashBytes = $sha.ComputeHash($stream)
        return ([System.BitConverter]::ToString($hashBytes) -replace '-', '').ToLowerInvariant()
    } finally {
        if ($null -ne $stream) { $stream.Dispose() }
        $sha.Dispose()
    }
}

function Invoke-HttpsDownload {
    param(
        [Parameter(Mandatory = $true)][string]$Uri,
        [Parameter(Mandatory = $true)][string]$DestinationPath,
        [int64]$MaxBytes = 536870912,
        [int]$TimeoutMs = 1800000,
        [int]$MaxRedirects = 10
    )
    $currentUri = New-Object System.Uri($Uri)
    if ($currentUri.Scheme -cne 'https') {
        throw "Refusing non-HTTPS download URL: $currentUri"
    }
    for ($hop = 0; $hop -le $MaxRedirects; $hop++) {
        $req = [System.Net.HttpWebRequest]::Create($currentUri)
        $req.AllowAutoRedirect = $false
        $req.Timeout = $TimeoutMs
        $req.ReadWriteTimeout = $TimeoutMs
        $req.UserAgent = 'AmbientHome-FetchToolchain/1.0'
        $resp = $null
        try {
            $resp = [System.Net.HttpWebResponse]$req.GetResponse()
            $code = [int]$resp.StatusCode
            if ($code -in @(301, 302, 303, 307, 308)) {
                $loc = $resp.Headers['Location']
                if ([string]::IsNullOrWhiteSpace($loc)) {
                    throw "Redirect ($code) missing Location header from $currentUri"
                }
                $nextUri = New-Object System.Uri($currentUri, $loc)
                if ($nextUri.Scheme -cne 'https') {
                    throw "Refusing insecure non-HTTPS redirect from $currentUri to $nextUri"
                }
                if ($hop -ge $MaxRedirects) {
                    throw "Too many HTTPS redirects (> $MaxRedirects) for $Uri"
                }
                $currentUri = $nextUri
                continue
            }
            if ($code -lt 200 -or $code -ge 300) {
                throw "HTTP $code downloading $currentUri"
            }
            if ($resp.ContentLength -gt $MaxBytes) {
                throw "Download Content-Length ($($resp.ContentLength)) exceeds MaxBytes ($MaxBytes) for $currentUri"
            }
            $respStream = $resp.GetResponseStream()
            $outStream = New-Object System.IO.FileStream($DestinationPath, [System.IO.FileMode]::Create, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
            try {
                $buf = New-Object byte[] 65536
                [int64]$totalRead = 0L
                while ($true) {
                    $n = $respStream.Read($buf, 0, $buf.Length)
                    if ($n -le 0) { break }
                    $totalRead += $n
                    if ($totalRead -gt $MaxBytes) {
                        throw "Download exceeded MaxBytes ($MaxBytes) for $currentUri"
                    }
                    $outStream.Write($buf, 0, $n)
                }
                $outStream.Flush($true)
            } finally {
                $outStream.Dispose()
                if ($null -ne $respStream) { $respStream.Dispose() }
            }
            return
        } finally {
            if ($null -ne $resp) { $resp.Dispose() }
        }
    }
    throw "Failed to complete download after redirect loop: $Uri"
}

function Install-Archive {
    [CmdletBinding(SupportsShouldProcess = $true)]
    param(
        [string]$ZipPath,
        [string]$TargetDir,
        [string]$ExpectedSha256,
        [string[]]$RequiredRelativeFiles = @()
    )
    function Assert-LocalReservedName {
        param([Parameter(Mandatory = $true)][string]$PathText)
        $cleaned = $PathText -replace '^\\\\[?.]\\', ''
        $segs = $cleaned -split '[\\/]'
        for ($i = 0; $i -lt $segs.Count; $i++) {
            $seg = $segs[$i]
            if ([string]::IsNullOrWhiteSpace($seg)) { continue }
            if ($i -eq 0 -and $seg -match '^[A-Za-z]:\z') { continue }
            $checkSeg = $seg
            if ($i -eq 0 -and $seg -match '^[A-Za-z]:(.+)\z') {
                $checkSeg = $Matches[1]
            }
            if ($checkSeg.IndexOf(':') -ge 0) {
                throw "Refusing colon/NTFS alternate data stream segment '$seg' in path: $PathText"
            }
            $base = (($checkSeg.TrimEnd(' ', '.')) -split '\.', 2)[0].TrimEnd(' ')
            if ($base -match '^(?i)(?:CON|CONIN\$|CONOUT\$|PRN|AUX|NUL|COM[0-9\u00B9\u00B2\u00B3]|LPT[0-9\u00B9\u00B2\u00B3])\z') {
                throw "Refusing Windows reserved device name segment '$seg' in path: $PathText"
            }
        }
    }

    function Get-LocalFileSha256 {
        param([Parameter(Mandatory = $true)][string]$FilePath)
        $sha = [System.Security.Cryptography.SHA256]::Create()
        $st = $null
        try {
            $st = [System.IO.File]::OpenRead($FilePath)
            $hb = $sha.ComputeHash($st)
            return ([System.BitConverter]::ToString($hb) -replace '-', '').ToLowerInvariant()
        } finally {
            if ($null -ne $st) { $st.Dispose() }
            $sha.Dispose()
        }
    }

    function Move-DirAtomicWithRetry {
        param(
            [Parameter(Mandatory = $true)][string]$SourcePath,
            [Parameter(Mandatory = $true)][string]$DestinationPath,
            [int]$MaxAttempts = 6
        )
        for ($mvTry = 1; $mvTry -le $MaxAttempts; $mvTry++) {
            try {
                [System.IO.Directory]::Move($SourcePath, $DestinationPath)
                return
            } catch {
                $ex = $_.Exception
                while ($ex -is [System.Management.Automation.MethodInvocationException] -and $null -ne $ex.InnerException) {
                    $ex = $ex.InnerException
                }
                $isNotFound = ($ex -is [System.IO.DirectoryNotFoundException]) -or ($ex -is [System.IO.FileNotFoundException]) -or ($ex -is [System.IO.PathTooLongException])
                $isRetryable = (-not $isNotFound) -and (($ex -is [System.IO.IOException]) -or ($ex -is [System.UnauthorizedAccessException]))
                if (-not $isRetryable -or $mvTry -ge $MaxAttempts) { throw }
                Start-Sleep -Milliseconds ([int](50 * [math]::Pow(2, $mvTry - 1)))
            }
        }
    }

    if ([string]::IsNullOrWhiteSpace($TargetDir)) { throw "TargetDir must not be empty" }
    if ([string]::IsNullOrWhiteSpace($ZipPath)) { throw "ZipPath must not be empty" }
    Assert-LocalReservedName -PathText $TargetDir
    Assert-LocalReservedName -PathText $ZipPath
    $TargetDir = [System.IO.Path]::GetFullPath($TargetDir)
    $tdPathRoot = [System.IO.Path]::GetPathRoot($TargetDir)
    if (-not [string]::IsNullOrEmpty($tdPathRoot) -and $TargetDir.Length -gt $tdPathRoot.Length) {
        $TargetDir = $TargetDir.TrimEnd('\', '/')
    }
    $ZipPath = [System.IO.Path]::GetFullPath($ZipPath)
    Assert-LocalReservedName -PathText $TargetDir
    Assert-LocalReservedName -PathText $ZipPath
    Assert-NoToolchainReparsePoint -Path $TargetDir
    Assert-NoToolchainReparsePoint -Path $ZipPath
    if (Test-Path -LiteralPath $TargetDir -PathType Leaf) {
        throw "Refusing existing regular file where toolchain extraction directory is required: $TargetDir"
    }

    $shaKey = [System.Security.Cryptography.SHA256]::Create()
    try {
        $tdHex = ([System.BitConverter]::ToString($shaKey.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($TargetDir.ToLowerInvariant()))) -replace '-', '').ToLowerInvariant()
    } finally {
        $shaKey.Dispose()
    }
    $extractMutex = New-Object System.Threading.Mutex($false, ('Local\AmbientHome_Extract_' + $tdHex.Substring(0, 24)))
    $extractMutexHeld = $false
    try {
        $mwSw = [System.Diagnostics.Stopwatch]::StartNew()
        while (-not $extractMutexHeld) {
            $rem = 300000 - [int]$mwSw.ElapsedMilliseconds
            if ($rem -le 0) { throw "Timed out waiting for toolchain extraction mutex on $TargetDir" }
            try {
                if ($extractMutex.WaitOne([math]::Min(200, $rem))) { $extractMutexHeld = $true }
            } catch [System.Threading.AbandonedMutexException] {
                $extractMutexHeld = $true
            }
        }

        if (Test-Path -LiteralPath $TargetDir -PathType Leaf) {
            throw "Refusing existing regular file where toolchain extraction directory is required: $TargetDir"
        }
        $stampFile = Join-Path $TargetDir '.installed_sha256'
        $expNorm = if ($ExpectedSha256) { $ExpectedSha256.Trim().ToLowerInvariant() } else { '' }
        if ($expNorm -and $expNorm -cnotmatch '^[0-9a-f]{64}\z') {
            throw "Invalid ExpectedSha256 format: '$ExpectedSha256'"
        }
        $hadExisting = Test-Path -LiteralPath $TargetDir
        if ($hadExisting) {
            if ($expNorm -and (Test-Path -LiteralPath $stampFile -PathType Leaf)) {
                Assert-NoToolchainReparsePoint -Path $stampFile
                $curStamp = ([System.IO.File]::ReadAllText($stampFile, [System.Text.Encoding]::UTF8)).Trim().ToLowerInvariant()
                if ($curStamp -ceq $expNorm) {
                    $allReqOk = $true
                    foreach ($reqRel in $RequiredRelativeFiles) {
                        if (-not (Test-Path -LiteralPath (Join-Path $TargetDir $reqRel) -PathType Leaf)) {
                            $allReqOk = $false
                            break
                        }
                    }
                    if ($allReqOk) { return }
                    Write-Warning "Re-extracting $TargetDir (required binary missing despite matching .installed_sha256 stamp)"
                } else {
                    Write-Warning "Re-extracting $TargetDir (mismatched .installed_sha256 stamp)"
                }
            } else {
                Write-Warning "Re-extracting $TargetDir (missing .installed_sha256 stamp)"
            }
            if (-not $PSCmdlet.ShouldProcess($TargetDir, "Replace stale extraction with $ZipPath")) {
                if (-not $WhatIfPreference) {
                    throw "Aborted: extraction replacement declined for $TargetDir"
                }
                return
            }
        } elseif (-not $PSCmdlet.ShouldProcess($TargetDir, "Extract $ZipPath")) {
            if (-not $WhatIfPreference) {
                throw "Aborted: extraction declined for $TargetDir"
            }
            return
        }

        Assert-NoToolchainReparsePoint -Path $ZipPath
        if (-not (Test-Path -LiteralPath $ZipPath -PathType Leaf)) {
            throw "Archive file not found for extraction: $ZipPath"
        }
        $stageTag = "$PID.$([guid]::NewGuid().ToString('N'))"
        $tmpDir = "${TargetDir}_tmp_$stageTag"
        $bakDir = "${TargetDir}_bak_$stageTag"
        $tmpZip = "${TargetDir}_zip_$stageTag.zip"
        Assert-NoToolchainReparsePoint -Path $tmpDir
        Assert-NoToolchainReparsePoint -Path $bakDir
        Assert-NoToolchainReparsePoint -Path $tmpZip
        if (Test-Path -LiteralPath $tmpDir) { Remove-Item -LiteralPath $tmpDir -Recurse -Force }
        if (Test-Path -LiteralPath $bakDir) { Remove-Item -LiteralPath $bakDir -Recurse -Force }
        if (Test-Path -LiteralPath $tmpZip) { Remove-Item -LiteralPath $tmpZip -Force }
        $movedBackup = $false
        $committed = $false
        try {
            # Stage archive copy & verify SHA-256 BEFORE Expand-Archive (closes TOCTOU and tampered cache reuse)
            $srcZipFs = [System.IO.File]::OpenRead($ZipPath)
            try {
                $dstZipFs = New-Object System.IO.FileStream($tmpZip, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
                try {
                    $srcZipFs.CopyTo($dstZipFs)
                    $dstZipFs.Flush($true)
                } finally {
                    $dstZipFs.Dispose()
                }
            } finally {
                $srcZipFs.Dispose()
            }
            if ($expNorm) {
                $actualZipSha = Get-LocalFileSha256 -FilePath $tmpZip
                if ($actualZipSha -cne $expNorm) {
                    throw "SHA-256 verification failed before extraction for ${ZipPath}: got $actualZipSha, expected $expNorm"
                }
            }

            # Extract & validate layout in unique temp dir BEFORE touching any existing working TargetDir
            Expand-Archive -LiteralPath $tmpZip -DestinationPath $tmpDir -Force
            $inner = Get-ChildItem -LiteralPath $tmpDir -Directory | Select-Object -First 1
            if (-not $inner) { throw "Unexpected archive layout in $ZipPath (no top-level directory)" }
            foreach ($reqRel in $RequiredRelativeFiles) {
                if (-not (Test-Path -LiteralPath (Join-Path $inner.FullName $reqRel) -PathType Leaf)) {
                    throw "Extracted archive $ZipPath missing required file: $reqRel"
                }
            }
            $innerStamp = Join-Path $inner.FullName '.installed_sha256'
            if (Test-Path -LiteralPath $innerStamp -PathType Container) {
                throw "Extracted archive $ZipPath contains forbidden directory at .installed_sha256"
            }
            # Write durable .installed_sha256 inside staged $inner BEFORE atomic swap into $TargetDir
            if ($expNorm) {
                Assert-NoToolchainReparsePoint -Path $innerStamp
                $stampBytes = (New-Object System.Text.UTF8Encoding($false)).GetBytes("$expNorm`n")
                $fs = New-Object System.IO.FileStream($innerStamp, [System.IO.FileMode]::Create, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
                try {
                    $fs.Write($stampBytes, 0, $stampBytes.Length)
                    $fs.Flush($true)
                } finally {
                    $fs.Dispose()
                }
            }
            if ($hadExisting -and (Test-Path -LiteralPath $TargetDir)) {
                Move-DirAtomicWithRetry -SourcePath $TargetDir -DestinationPath $bakDir
                $movedBackup = $true
            }
            Move-DirAtomicWithRetry -SourcePath $inner.FullName -DestinationPath $TargetDir
            $committed = $true
            if ($movedBackup -and (Test-Path -LiteralPath $bakDir)) {
                $bakRemoved = $false
                for ($rmTry = 1; $rmTry -le 5; $rmTry++) {
                    try {
                        Remove-Item -LiteralPath $bakDir -Recurse -Force -ErrorAction Stop
                        $bakRemoved = $true
                        break
                    } catch {
                        if ($rmTry -lt 5) {
                            Start-Sleep -Milliseconds ([int](50 * [math]::Pow(2, $rmTry - 1)))
                        }
                    }
                }
                if (-not $bakRemoved -and (Test-Path -LiteralPath $bakDir)) {
                    Write-Warning "Failed to clean up backup directory $bakDir after extraction"
                }
            }
        } finally {
            if (-not $committed -and ($movedBackup -or ((Test-Path -LiteralPath $bakDir -PathType Container) -and -not (Test-Path -LiteralPath $TargetDir))) -and (Test-Path -LiteralPath $bakDir)) {
                if (Test-Path -LiteralPath $TargetDir) {
                    Remove-Item -LiteralPath $TargetDir -Recurse -Force -ErrorAction SilentlyContinue
                }
                if (-not (Test-Path -LiteralPath $TargetDir)) {
                    try {
                        Move-DirAtomicWithRetry -SourcePath $bakDir -DestinationPath $TargetDir
                    } catch {
                        Write-Warning "Rollback could not restore $bakDir to ${TargetDir}: $($_.Exception.Message)"
                    }
                } else {
                    Write-Warning "Rollback could not remove partial $TargetDir; backup preserved at $bakDir"
                }
            }
            if (Test-Path -LiteralPath $tmpZip) { Remove-Item -LiteralPath $tmpZip -Force -ErrorAction SilentlyContinue }
            if (Test-Path -LiteralPath $tmpDir) { Remove-Item -LiteralPath $tmpDir -Recurse -Force -ErrorAction SilentlyContinue }
        }
    } finally {
        if ($extractMutexHeld) {
            try { $extractMutex.ReleaseMutex() } catch { $null = $_ }
        }
        $extractMutex.Dispose()
    }
}

$rootSha = [System.Security.Cryptography.SHA256]::Create()
try {
    $rootKeyHex = ([System.BitConverter]::ToString($rootSha.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($Root.ToLowerInvariant()))) -replace '-', '').ToLowerInvariant()
} finally {
    $rootSha.Dispose()
}
$rootMutex = New-Object System.Threading.Mutex($false, ('Local\AmbientHome_FetchTc_' + $rootKeyHex.Substring(0, 24)))
$rootMutexHeld = $false
try {
    $rmSw = [System.Diagnostics.Stopwatch]::StartNew()
    while (-not $rootMutexHeld) {
        $remWait = 300000 - [int]$rmSw.ElapsedMilliseconds
        if ($remWait -le 0) { throw "Timed out waiting for toolchain root mutex on $Root" }
        try {
            if ($rootMutex.WaitOne([math]::Min(200, $remWait))) { $rootMutexHeld = $true }
        } catch [System.Threading.AbandonedMutexException] {
            $rootMutexHeld = $true
        }
    }

    foreach ($dirPath in @($Root, $dlDir)) {
        if (Test-Path -LiteralPath $dirPath -PathType Leaf) {
            throw "Refusing existing regular file where toolchain directory is required: $dirPath"
        }
        if (-not (Test-Path -LiteralPath $dirPath)) {
            if ($PSCmdlet.ShouldProcess($dirPath, "Create directory")) {
                New-Item -ItemType Directory -Force -Path $dirPath | Out-Null
            } elseif (-not $WhatIfPreference) {
                throw "Aborted: directory creation declined for $dirPath"
            }
        }
    }

    foreach ($it in $items) {
        $dst = Join-Path $dlDir $it.name
        $part = "$dst.part.$PID.$([guid]::NewGuid().ToString('N'))"
        $expected = $it.sha256.ToLowerInvariant()
        Assert-NoToolchainReservedDeviceName -PathText $dst
        Assert-NoToolchainReparsePoint -Path $dst
        Assert-NoToolchainReparsePoint -Path $part

        if (Test-Path -LiteralPath $dst -PathType Container) {
            throw "Cached archive path is a directory, not a file: $dst"
        }
        if (Test-Path -LiteralPath $dst -PathType Leaf) {
            $cachedHash = Get-ArchiveSha256 $dst
            if ($cachedHash -eq $expected) {
                Write-Host "skip $($it.name) (sha256 ok)"
                continue
            }
            Write-Warning "cached $($it.name) sha256 mismatch (got $cachedHash, expected $expected) — re-downloading"
            if ($PSCmdlet.ShouldProcess($dst, "Remove mismatched cached archive")) {
                Remove-Item -LiteralPath $dst -Force
            } elseif (-not $WhatIfPreference) {
                throw "Aborted: refused removal of SHA-256 mismatched cached archive: $dst"
            } else {
                continue
            }
        }

        if ($PSCmdlet.ShouldProcess($dst, "Download $($it.url) -> staged .part, verify SHA-256, and move atomically")) {
            Write-Host "download $($it.name) ..."
            $prevProgress = $ProgressPreference
            $ProgressPreference = 'SilentlyContinue'
            $maxAttempts = 3
            $downloaded = $false
            try {
                for ($attempt = 1; $attempt -le $maxAttempts; $attempt++) {
                    try {
                        if (Test-Path -LiteralPath $part) { Remove-Item -LiteralPath $part -Force }
                        Invoke-HttpsDownload -Uri $it.url -DestinationPath $part -MaxBytes 536870912 -TimeoutMs 1800000
                        $actual = Get-ArchiveSha256 $part
                        if ($actual -ne $expected) {
                            throw "SHA-256 mismatch for $($it.name): got $actual, expected $expected"
                        }
                        for ($mvTry = 1; $mvTry -le 6; $mvTry++) {
                            try {
                                Move-Item -LiteralPath $part -Destination $dst -Force
                                break
                            } catch [System.IO.IOException], [System.UnauthorizedAccessException] {
                                if ($mvTry -ge 6) { throw }
                                Start-Sleep -Milliseconds ([int](50 * [math]::Pow(2, $mvTry - 1)))
                            }
                        }
                        $downloaded = $true
                        break
                    } catch {
                        if (Test-Path -LiteralPath $part) { Remove-Item -LiteralPath $part -Force -ErrorAction SilentlyContinue }
                        if ($attempt -ge $maxAttempts) { throw }
                        Write-Warning "download attempt $attempt/$maxAttempts failed for $($it.name): $($_.Exception.Message) — retrying"
                        Start-Sleep -Seconds ($attempt * 2)
                    }
                }
            } finally {
                if (Test-Path -LiteralPath $part) { Remove-Item -LiteralPath $part -Force -ErrorAction SilentlyContinue }
                $ProgressPreference = $prevProgress
            }
            if ($downloaded) {
                $mb = [math]::Round((Get-Item -LiteralPath $dst).Length / 1MB, 1)
                Write-Host ([string]::Format([System.Globalization.CultureInfo]::InvariantCulture, '  {0} MB (sha256 ok)', $mb))
            }
        } elseif (-not $WhatIfPreference) {
            throw "Aborted: download declined for required toolchain archive: $dst"
        }
    }

    Write-Host "extract jdk"
    Install-Archive -ZipPath (Join-Path $dlDir "jdk17.zip") -TargetDir (Join-Path $Root "jdk") -ExpectedSha256 $items[0].sha256 -RequiredRelativeFiles @('bin\java.exe', 'bin\javac.exe')

    Write-Host "extract kotlinc"
    Install-Archive -ZipPath (Join-Path $dlDir "kotlin-2.1.10.zip") -TargetDir (Join-Path $Root "kotlinc") -ExpectedSha256 $items[1].sha256 -RequiredRelativeFiles @('lib\kotlin-compiler.jar', 'lib\kotlin-stdlib.jar')

    Write-Host "extract build-tools"
    Install-Archive -ZipPath (Join-Path $dlDir "build-tools.zip") -TargetDir (Join-Path $Root "build-tools") -ExpectedSha256 $items[2].sha256 -RequiredRelativeFiles @('aapt2.exe', 'zipalign.exe', 'lib\d8.jar', 'lib\apksigner.jar')

    Write-Host "extract platform"
    Install-Archive -ZipPath (Join-Path $dlDir "platform-34-ext7.zip") -TargetDir (Join-Path $Root "platform") -ExpectedSha256 $items[3].sha256 -RequiredRelativeFiles @('android.jar')
} finally {
    if ($rootMutexHeld) {
        try { $rootMutex.ReleaseMutex() } catch { $null = $_ }
    }
    $rootMutex.Dispose()
}

Write-Host "== verify =="
if ($WhatIfPreference) {
    Write-Host "WhatIf: skipping binary verification in $Root"
    return
}
$requiredArtifacts = @(
    'jdk\bin\java.exe',
    'kotlinc\lib\kotlin-compiler.jar',
    'kotlinc\lib\kotlin-stdlib.jar',
    'build-tools\aapt2.exe',
    'build-tools\zipalign.exe',
    'build-tools\lib\d8.jar',
    'build-tools\lib\apksigner.jar',
    'platform\android.jar'
)
foreach ($relArt in $requiredArtifacts) {
    $artPath = Join-Path $Root $relArt
    if (-not (Test-Path -LiteralPath $artPath -PathType Leaf)) {
        throw "Required toolchain artifact missing: $artPath"
    }
}
$prevPref = $ErrorActionPreference
$javaRc = 0
$javaLines = @()
$ErrorActionPreference = "Continue"
try {
    $global:LASTEXITCODE = 0
    $rawJavaOut = & "$Root\jdk\bin\java.exe" -version 2>&1
    $javaRc = $LASTEXITCODE
    foreach ($entry in @($rawJavaOut)) {
        if ($entry -is [System.Management.Automation.ErrorRecord]) {
            $javaLines += $entry.ToString()
        } elseif ($null -ne $entry) {
            $javaLines += [string]$entry
        }
    }
} finally {
    $ErrorActionPreference = $prevPref
}
foreach ($line in $javaLines) {
    if (-not [string]::IsNullOrWhiteSpace($line)) { Write-Host $line }
}
if ($javaRc -ne 0) { throw "java -version failed (rc=$javaRc)" }
Write-Host "TOOLCHAIN OK: $Root"
