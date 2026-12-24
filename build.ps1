# build.ps1 — сборка Ambient Home 3.2.1 (Kotlin unit tests + PackDexTest + Pure Kotlin 2.1.10 + R8 shrinking + aapt2 + deterministic STORED DEX + THIRD_PARTY_NOTICES + zipalign + apksigner v2+v3).
[CmdletBinding()]
param(
    [switch]$SkipTests,
    [switch]$Unsigned
)
$ErrorActionPreference = 'Stop'

$root = $PSScriptRoot
$tc = $null
if (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_TOOLCHAIN_ROOT)) {
    if (-not (Test-Path -LiteralPath $env:AMBIENT_TOOLCHAIN_ROOT -PathType Container)) {
        throw "AMBIENT_TOOLCHAIN_ROOT не существует: $($env:AMBIENT_TOOLCHAIN_ROOT)"
    }
    $tc = (Resolve-Path -LiteralPath $env:AMBIENT_TOOLCHAIN_ROOT).Path
} else {
    foreach ($cand in @((Join-Path $root 'tools\android-build'), (Join-Path $root '..\tools\android-build'))) {
        if (Test-Path -LiteralPath $cand -PathType Container) {
            $tc = (Resolve-Path -LiteralPath $cand).Path
            break
        }
    }
}

# Precedence: explicit AMBIENT_JAVA_HOME -> pinned toolchain $tc\jdk (JDK 17) -> ambient JAVA_HOME
$bt  = if (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_BUILD_TOOLS)) { $env:AMBIENT_BUILD_TOOLS } elseif ($tc) { Join-Path $tc 'build-tools' } else { '' }
$jdk = if (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_JAVA_HOME)) {
    $env:AMBIENT_JAVA_HOME
} elseif ($tc -and (Test-Path -LiteralPath (Join-Path $tc 'jdk\bin\javac.exe') -PathType Leaf)) {
    Join-Path $tc 'jdk'
} elseif (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME) -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin\javac.exe') -PathType Leaf)) {
    $env:JAVA_HOME
} else {
    ''
}
$kt  = if (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_KOTLIN_HOME)) { $env:AMBIENT_KOTLIN_HOME } elseif ($tc) { Join-Path $tc 'kotlinc' } else { '' }
$jar = if (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_ANDROID_JAR)) { $env:AMBIENT_ANDROID_JAR } elseif ($tc) { Join-Path $tc 'platform\android.jar' } else { '' }
if ([string]::IsNullOrWhiteSpace($bt) -or [string]::IsNullOrWhiteSpace($jdk) -or [string]::IsNullOrWhiteSpace($kt) -or [string]::IsNullOrWhiteSpace($jar)) {
    throw "Не найден toolchain android-build. Запустите .\fetch-toolchain.ps1 или задайте AMBIENT_TOOLCHAIN_ROOT (либо AMBIENT_JAVA_HOME/JAVA_HOME/AMBIENT_KOTLIN_HOME/AMBIENT_BUILD_TOOLS/AMBIENT_ANDROID_JAR)."
}

$out = Join-Path $root 'build'
$apksignerJar = Join-Path $bt 'lib\apksigner.jar'
$packJava = Join-Path $root 'scripts\build\PackDex.java'
$noticesFile = Join-Path $root 'THIRD_PARTY_NOTICES.txt'
$pgConf = Join-Path $root 'proguard-rules.pro'

$origJavaHome = $env:JAVA_HOME
$hadJavaHome = Test-Path -LiteralPath 'Env:JAVA_HOME'
$origPath = $env:PATH
$origOutputEncoding = $OutputEncoding
$origConsoleOut = $null
$origConsoleIn = $null
$finalTmp = $null
$finalTmpPromoted = $false
$debugKsTmp = $null
$debugKsTmpPromoted = $false
$buildMutex = $null
$buildMutexOwned = $false

function Invoke-NativeCapture {
    param(
        [Parameter(Mandatory = $true)][string]$Exe,
        [Parameter(Mandatory = $true)][string[]]$NativeArgs
    )
    if (-not (Test-Path -LiteralPath $Exe -PathType Leaf)) {
        return @{ Lines = @("Executable not found: $Exe"); Output = "Executable not found: $Exe"; ExitCode = 127 }
    }
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $Exe
    $psi.Arguments = (@($NativeArgs | ForEach-Object {
        $v = [string]$_
        if ([string]::IsNullOrEmpty($v)) { '""' }
        elseif ($v -notmatch '[\s"]') { $v }
        else { '"' + ($v -replace '(\\*)"', '$1$1\"' -replace '(\\+)$', '$1$1') + '"' }
    }) -join ' ')
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.CreateNoWindow = $true
    $utf8 = New-Object System.Text.UTF8Encoding($false)
    $psi.StandardOutputEncoding = $utf8
    $psi.StandardErrorEncoding = $utf8
    $proc = [System.Diagnostics.Process]::Start($psi)
    try {
        $outTask = $proc.StandardOutput.ReadToEndAsync()
        $errTask = $proc.StandardError.ReadToEndAsync()
        $proc.WaitForExit()
        [void]$outTask.Wait(10000)
        [void]$errTask.Wait(10000)
        $so = if ($outTask.IsCompleted) { $outTask.Result } else { '' }
        $se = if ($errTask.IsCompleted) { $errTask.Result } else { '' }
        $combined = (@($so, $se) | Where-Object { -not [string]::IsNullOrEmpty($_) }) -join "`n"
        $lines = if ([string]::IsNullOrEmpty($combined)) { @() } else { @($combined -split "`r?`n") }
        return @{ Lines = $lines; Output = ($lines -join "`n"); ExitCode = $proc.ExitCode }
    } finally {
        $proc.Dispose()
    }
}

function Move-FileWithLockRetry {
    param(
        [Parameter(Mandatory = $true)][string]$SourcePath,
        [Parameter(Mandatory = $true)][string]$DestinationPath,
        [int]$MaxAttempts = 6
    )
    for ($attempt = 1; $attempt -le $MaxAttempts; $attempt++) {
        try {
            Move-Item -LiteralPath $SourcePath -Destination $DestinationPath -Force
            return
        } catch [System.IO.IOException], [System.UnauthorizedAccessException] {
            if ($attempt -ge $MaxAttempts) { throw }
            Start-Sleep -Milliseconds ([int](50 * [math]::Pow(2, $attempt - 1)))
        }
    }
}

function Copy-FileToStagingDurable {
    param(
        [Parameter(Mandatory = $true)][string]$SourcePath,
        [Parameter(Mandatory = $true)][string]$StagingPath
    )
    $srcStream = [System.IO.File]::OpenRead($SourcePath)
    try {
        $dstStream = New-Object System.IO.FileStream($StagingPath, [System.IO.FileMode]::Create, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
        try {
            $srcStream.CopyTo($dstStream)
            $dstStream.Flush($true)
        } finally {
            $dstStream.Dispose()
        }
    } finally {
        $srcStream.Dispose()
    }
}

function Write-Utf8NoBomDurable {
    param(
        [Parameter(Mandatory = $true)][string]$DestinationPath,
        [Parameter(Mandatory = $true)][string]$Content
    )
    $tmpPath = "$DestinationPath.tmp.$PID.$([guid]::NewGuid().ToString('N'))"
    $bytes = (New-Object System.Text.UTF8Encoding($false)).GetBytes($Content)
    $promoted = $false
    try {
        $fs = New-Object System.IO.FileStream($tmpPath, [System.IO.FileMode]::Create, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
        try {
            $fs.Write($bytes, 0, $bytes.Length)
            $fs.Flush($true)
        } finally {
            $fs.Dispose()
        }
        Move-FileWithLockRetry -SourcePath $tmpPath -DestinationPath $DestinationPath
        $promoted = $true
    } finally {
        if (-not $promoted -and (Test-Path -LiteralPath $tmpPath)) {
            Remove-Item -LiteralPath $tmpPath -Force -ErrorAction SilentlyContinue
        }
    }
}

function Write-Utf8ArgFile {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)][string[]]$Items
    )
    $escaped = @($Items | ForEach-Object {
        $s = ($_ -replace '\\', '\\') -replace '"', '\"'
        '"' + $s + '"'
    })
    Write-Utf8NoBomDurable -DestinationPath $Path -Content (($escaped -join "`n") + "`n")
}

function Get-SortedPathsOrdinal {
    param([string[]]$Paths)
    $arr = [string[]]@($Paths)
    [System.Array]::Sort($arr, [System.Comparison[string]]{
        param($a, $b)
        $na = ($a -replace '\\', '/')
        $nb = ($b -replace '\\', '/')
        return [System.StringComparer]::Ordinal.Compare($na, $nb)
    })
    return $arr
}

function Read-ManifestVersionNameSafe {
    param([Parameter(Mandatory = $true)][string]$ManifestPath)
    $settings = New-Object System.Xml.XmlReaderSettings
    $settings.DtdProcessing = [System.Xml.DtdProcessing]::Prohibit
    $settings.XmlResolver = $null
    $settings.IgnoreComments = $true
    $xmlDoc = New-Object System.Xml.XmlDocument
    $xmlDoc.XmlResolver = $null
    $reader = [System.Xml.XmlReader]::Create($ManifestPath, $settings)
    try {
        $xmlDoc.Load($reader)
    } finally {
        $reader.Dispose()
    }
    if ($null -eq $xmlDoc.DocumentElement -or $xmlDoc.DocumentElement.LocalName -ne 'manifest') {
        throw "Некорректный корневой элемент в AndroidManifest.xml: $ManifestPath"
    }
    $ver = $xmlDoc.DocumentElement.GetAttribute('versionName', 'http://schemas.android.com/apk/res/android')
    if ([string]::IsNullOrWhiteSpace($ver)) {
        throw "В AndroidManifest.xml отсутствует android:versionName: $ManifestPath"
    }
    if ($ver.Contains('..') -or $ver.Contains('/') -or $ver.Contains('\') -or ($ver -notmatch '^[0-9A-Za-z][0-9A-Za-z._-]{0,63}$')) {
        throw "Небезопасный android:versionName='$ver' (запрещены '..' и разделители пути)"
    }
    return $ver
}

function Assert-AsciiPathsForAapt2 {
    param([Parameter(Mandatory = $true)][string[]]$PathsToCheck)
    foreach ($p in $PathsToCheck) {
        if (-not [string]::IsNullOrEmpty($p) -and ($p -match '[^\x00-\x7F]')) {
            throw "Windows aapt2.exe does not support non-ASCII paths: '$p'. Move the workspace/toolchain to an ASCII-only directory and retry."
        }
    }
}

try {
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    $OutputEncoding = $utf8NoBom
    try {
        $origConsoleOut = [Console]::OutputEncoding
        $origConsoleIn = [Console]::InputEncoding
        [Console]::OutputEncoding = $utf8NoBom
        [Console]::InputEncoding = $utf8NoBom
    } catch {
        $null = $_
    }

    $env:JAVA_HOME = $jdk
    $env:PATH = "$jdk\bin;$bt;$kt\bin;$env:PATH"

    # Preflight non-ASCII paths unsupported by Windows aapt2.exe
    Assert-AsciiPathsForAapt2 -PathsToCheck @($root, $out, $bt, $jar)

    $useReleaseKs = (-not $Unsigned) -and (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_KEYSTORE))
    if ($useReleaseKs) {
        if (-not (Test-Path -LiteralPath $env:AMBIENT_KEYSTORE -PathType Leaf)) {
            throw "AMBIENT_KEYSTORE не найден или не является файлом: $($env:AMBIENT_KEYSTORE)"
        }
        if ((Get-Item -LiteralPath $env:AMBIENT_KEYSTORE).Length -eq 0) {
            throw "AMBIENT_KEYSTORE пустой (0 байт): $($env:AMBIENT_KEYSTORE)"
        }
        if ([string]::IsNullOrWhiteSpace($env:AMBIENT_KEYSTORE_PASS) -or [string]::IsNullOrWhiteSpace($env:AMBIENT_KEY_ALIAS)) {
            throw 'AMBIENT_KEYSTORE задан, но не заданы AMBIENT_KEYSTORE_PASS и/или AMBIENT_KEY_ALIAS'
        }
    }

    # Complete upfront toolchain preflight (apksigner.jar and keytool.exe skipped in -Unsigned mode)
    $requiredDirs = @($bt)
    foreach ($d in $requiredDirs) {
        if (-not (Test-Path -LiteralPath $d -PathType Container)) { throw "Не найден каталог toolchain: $d" }
    }
    $requiredFiles = @(
        $jar,
        $packJava,
        $noticesFile,
        $pgConf,
        (Join-Path $bt 'aapt2.exe'),
        (Join-Path $bt 'zipalign.exe'),
        (Join-Path $bt 'lib\d8.jar'),
        (Join-Path $jdk 'bin\javac.exe'),
        (Join-Path $jdk 'bin\java.exe'),
        (Join-Path $jdk 'bin\jar.exe'),
        (Join-Path $kt 'lib\kotlin-compiler.jar'),
        (Join-Path $kt 'lib\kotlin-stdlib.jar')
    )
    if (-not $Unsigned) {
        $requiredFiles += $apksignerJar
        if (-not $useReleaseKs) {
            $requiredFiles += (Join-Path $jdk 'bin\keytool.exe')
        }
    }
    foreach ($p in $requiredFiles) {
        if (-not (Test-Path -LiteralPath $p -PathType Leaf)) { throw "Не найден компонент toolchain: $p" }
    }
    if ((Get-Item -LiteralPath $noticesFile).Length -eq 0) {
        throw "Файл лицензионных уведомлений пуст: $noticesFile"
    }

    # Validate JDK major version (pin to JDK 17 unless AMBIENT_ALLOW_UNVERIFIED_JDK=1)
    if ($env:AMBIENT_ALLOW_UNVERIFIED_JDK -ne '1') {
        $verCap = Invoke-NativeCapture -Exe (Join-Path $jdk 'bin\javac.exe') -NativeArgs @('-J-Dfile.encoding=UTF-8', '-version')
        if ($verCap.ExitCode -ne 0) { throw "Не удалось определить версию JDK ($jdk): $($verCap.Output)" }
        $vm = [regex]::Match($verCap.Output, 'javac\s+(\d+)')
        if (-not $vm.Success -or ([int]$vm.Groups[1].Value) -ne 17) {
            throw "Требуется JDK 17 (обнаружен: '$($verCap.Output.Trim())' в $jdk). Используйте pinned tools\android-build\jdk или задайте AMBIENT_ALLOW_UNVERIFIED_JDK=1."
        }
    }

    $verName = Read-ManifestVersionNameSafe -ManifestPath (Join-Path $root 'AndroidManifest.xml')

    # Fail-fast test prerequisites upfront when tests are enabled
    $testDir = Join-Path $root 'test'
    $packDexTest = Join-Path $testDir 'PackDexTest.java'
    $webRemoteTest = Join-Path $testDir 'web_remote_test.mjs'
    $nodeCmd = $null
    $suites = @(
        'com.will.ambienthome.model.HomeLogicTest',
        'com.will.ambienthome.model.HomeNavigationTest',
        'com.will.ambienthome.model.AmbientFeaturesTest',
        'com.will.ambienthome.data.LauncherStoreTest',
        'com.will.ambienthome.data.DataServicesHardTest',
        'com.will.ambienthome.data.DataAndRemoteTest',
        'com.will.ambienthome.data.LanWebRemoteTest',
        'com.will.ambienthome.data.WallpaperMediaTest',
        'com.will.ambienthome.LanWebRemoteBackendTest',
        'com.will.ambienthome.AppLifecycleHardTest',
        'com.will.ambienthome.ui.UiGeometryHardTest',
        'com.will.ambienthome.ui.UiRendererDialogsTest'
    )
    if (-not $SkipTests) {
        if (-not (Test-Path -LiteralPath $testDir -PathType Container)) { throw "Каталог unit-тестов не найден: $testDir" }
        if (-not (Test-Path -LiteralPath $packDexTest -PathType Leaf)) { throw "Обязательный тест PackDexTest.java отсутствует: $packDexTest" }
        if (-not (Test-Path -LiteralPath $webRemoteTest -PathType Leaf)) { throw "Обязательный тест web_remote_test.mjs отсутствует: $webRemoteTest" }
        $nodeCmd = Get-Command node -ErrorAction SilentlyContinue
        if (-not $nodeCmd -and -not ($env:AMBIENT_ALLOW_NO_NODE -eq '1' -and $env:AMBIENT_REQUIRE_NODE -ne '1')) {
            throw 'node не найден в PATH для web_remote_test.mjs (установите Node.js или явно задайте AMBIENT_ALLOW_NO_NODE=1)'
        }
        $preTestSources = Get-SortedPathsOrdinal @(Get-ChildItem -LiteralPath $testDir -Recurse -Filter '*.kt' | ForEach-Object { $_.FullName })
        if ($preTestSources.Count -eq 0) { throw "В $testDir не найдено файлов unit-тестов (*.kt)" }
        $discoveredTestSuites = @()
        foreach ($tf in $preTestSources) {
            $baseName = [System.IO.Path]::GetFileNameWithoutExtension($tf)
            if ($baseName -like '*Test') {
                $tfTxt = [System.IO.File]::ReadAllText($tf, [System.Text.Encoding]::UTF8)
                $pm = [regex]::Match($tfTxt, '(?m)^\s*package\s+([A-Za-z0-9_.]+)')
                $fqcn = if ($pm.Success) { "$($pm.Groups[1].Value).$baseName" } else { $baseName }
                $discoveredTestSuites += $fqcn
            }
        }
        $missingFromRun = @($discoveredTestSuites | Where-Object { $_ -notin $suites })
        if ($missingFromRun.Count -gt 0) {
            throw ("Незарегистрированные *Test.kt файлы не включены в прогон build.ps1: " + ($missingFromRun -join ', '))
        }
        $missingOnDisk = @($suites | Where-Object { $_ -notin $discoveredTestSuites })
        if ($missingOnDisk.Count -gt 0) {
            throw ("Заявленные тестовые сьюты отсутствуют на диске: " + ($missingOnDisk -join ', '))
        }
    }

    # Acquire exclusive per-workspace build lock BEFORE touching/cleaning build/
    $lockTimeoutSec = 300
    if (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_BUILD_LOCK_TIMEOUT_SEC)) {
        $parsedSec = 0
        if (-not [int]::TryParse($env:AMBIENT_BUILD_LOCK_TIMEOUT_SEC, [ref]$parsedSec) -or $parsedSec -lt 0) {
            throw "Invalid AMBIENT_BUILD_LOCK_TIMEOUT_SEC: $($env:AMBIENT_BUILD_LOCK_TIMEOUT_SEC)"
        }
        $lockTimeoutSec = $parsedSec
    }
    $shaLock = [System.Security.Cryptography.SHA256]::Create()
    try {
        $canonRoot = (Resolve-Path -LiteralPath $root).Path.TrimEnd('\', '/').ToLowerInvariant()
        $lockHash = ([System.BitConverter]::ToString($shaLock.ComputeHash($utf8NoBom.GetBytes($canonRoot))) -replace '-', '').ToLowerInvariant().Substring(0, 24)
    } finally {
        $shaLock.Dispose()
    }
    $buildMutex = New-Object System.Threading.Mutex($false, "Local\AmbientHomeBuild_$lockHash")
    try {
        $buildMutexOwned = $buildMutex.WaitOne([TimeSpan]::FromSeconds($lockTimeoutSec))
    } catch [System.Threading.AbandonedMutexException] {
        $buildMutexOwned = $true
    }
    if (-not $buildMutexOwned) {
        throw "Concurrent build lock timeout (${lockTimeoutSec}s): another build is already running for workspace $root"
    }

    $debugKs = Join-Path $out 'debug.keystore'
    $legacyKs = Join-Path $root 'debug.keystore'
    if ((Test-Path -LiteralPath $legacyKs -PathType Leaf) -and (-not (Test-Path -LiteralPath $debugKs -PathType Leaf))) {
        [void][System.IO.Directory]::CreateDirectory($out)
        Move-Item -LiteralPath $legacyKs -Destination $debugKs
        Write-Host '  Migrated legacy debug.keystore -> build\debug.keystore (signing cert preserved)'
    }

    if (Test-Path -LiteralPath $out -PathType Container) {
        Get-ChildItem -LiteralPath $out -Force | Where-Object { $_.Name -ne 'debug.keystore' } | ForEach-Object {
            Remove-Item -LiteralPath $_.FullName -Recurse -Force
        }
    }
    foreach ($d in @($out, "$out\gen", "$out\r-classes", "$out\kt-classes", "$out\test-classes", "$out\dex")) {
        [void][System.IO.Directory]::CreateDirectory($d)
    }

    Write-Host '== 1. aapt2 compile =='
    & "$bt\aapt2.exe" compile --dir (Join-Path $root 'res') -o "$out\res.zip"
    if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile failed' }

    Write-Host '== 2. aapt2 link =='
    & "$bt\aapt2.exe" link -o "$out\app-unsigned.apk" -I $jar `
        --manifest (Join-Path $root 'AndroidManifest.xml') `
        -R "$out\res.zip" --java "$out\gen" `
        --min-sdk-version 26 --target-sdk-version 33 --auto-add-overlay
    if ($LASTEXITCODE -ne 0) { throw 'aapt2 link failed' }

    Write-Host '== 3. javac (R.java) =='
    $rSources = Get-SortedPathsOrdinal @(Get-ChildItem -LiteralPath "$out\gen" -Recurse -Filter '*.java' | ForEach-Object { $_.FullName })
    $rList = "$out\r-sources.lst"
    Write-Utf8ArgFile -Path $rList -Items $rSources
    & "$jdk\bin\javac.exe" '-J-Dfile.encoding=UTF-8' -encoding UTF-8 -source 11 -target 11 -nowarn `
        -classpath $jar -d "$out\r-classes" "@$rList"
    if ($LASTEXITCODE -ne 0) { throw 'javac R.java failed' }

    if ($SkipTests) {
        Write-Host '== 0. Kotlin unit tests (SKIPPED via -SkipTests) =='
    } else {
        Write-Host "== 0. Kotlin unit tests (12 suites + PackDexTest + Web Remote, Ambient Home $verName) =="
        # Full launcher/src coverage for tests (including WallpaperRepository.kt, WallpaperController.kt,
        # LanWebRemoteBackend.kt, LanWebRemoteService.kt, MainActivity.kt, MainFeatureCoordinator.kt,
        # MainSystemObservers.kt, SettingsActivity.kt, SettingsExtraHelper.kt, and all src\com\will\ambienthome\ui\*.kt)
        $modelSources = Get-SortedPathsOrdinal @(Get-ChildItem -LiteralPath (Join-Path $root 'src\com\will\ambienthome\model') -Recurse -Filter '*.kt' | ForEach-Object { $_.FullName })
        $dataTestSources = Get-SortedPathsOrdinal @(Get-ChildItem -LiteralPath (Join-Path $root 'src\com\will\ambienthome\data') -Recurse -Filter '*.kt' | ForEach-Object { $_.FullName })
        $rootAppSources = Get-SortedPathsOrdinal @(Get-ChildItem -LiteralPath (Join-Path $root 'src\com\will\ambienthome') -File -Filter '*.kt' | ForEach-Object { $_.FullName })
        $uiTestSources = Get-SortedPathsOrdinal @(Get-ChildItem -LiteralPath (Join-Path $root 'src\com\will\ambienthome\ui') -Recurse -Filter '*.kt' | ForEach-Object { $_.FullName })
        $testSources = Get-SortedPathsOrdinal @(Get-ChildItem -LiteralPath $testDir -Recurse -Filter '*.kt' | ForEach-Object { $_.FullName })

        $testInputs = @($modelSources) + @($dataTestSources) + @($rootAppSources) + @($uiTestSources) + @($testSources)
        $testList = "$out\test-sources.lst"
        Write-Utf8ArgFile -Path $testList -Items $testInputs
        $testCp = "$jar;$kt\lib\kotlin-stdlib.jar;$out\r-classes"
        & "$jdk\bin\java.exe" '-Dfile.encoding=UTF-8' -Xmx1024m -cp "$kt\lib\kotlin-compiler.jar" `
            org.jetbrains.kotlin.cli.jvm.K2JVMCompiler `
            -no-stdlib -jvm-target 11 -classpath $testCp -d "$out\test-classes" "@$testList"
        if ($LASTEXITCODE -ne 0) { throw 'kotlinc unit tests failed' }

        foreach ($suite in $suites) {
            if ($suite -eq 'com.will.ambienthome.AppLifecycleHardTest') {
                & "$jdk\bin\java.exe" '-Dfile.encoding=UTF-8' '-Dambient.requireAppShellClasses=true' -cp "$out\test-classes;$kt\lib\kotlin-stdlib.jar;$jar;$out\r-classes" $suite
            } else {
                & "$jdk\bin\java.exe" '-Dfile.encoding=UTF-8' -cp "$out\test-classes;$kt\lib\kotlin-stdlib.jar;$jar;$out\r-classes" $suite
            }
            if ($LASTEXITCODE -ne 0) { throw "$suite failed" }
        }

        Write-Host '== 0a. PackDex deterministic & verification unit tests (PackDexTest.java) =='
        & "$jdk\bin\java.exe" '-Dfile.encoding=UTF-8' $packDexTest $packJava
        if ($LASTEXITCODE -ne 0) { throw 'PackDexTest.java failed' }

        if ($nodeCmd) {
            Write-Host '== 0b. Web Remote JS/PWA tests (node test/web_remote_test.mjs) =='
            & $nodeCmd.Source $webRemoteTest
            if ($LASTEXITCODE -ne 0) { throw 'web_remote_test.mjs failed' }
        } else {
            Write-Host '== 0b. Web Remote JS/PWA tests (SKIPPED: AMBIENT_ALLOW_NO_NODE=1 and node not in PATH) =='
        }
    }

    Write-Host '== 4. kotlinc (Kotlin 2.1.10 -> JVM 11) =='
    $ktSources = Get-SortedPathsOrdinal @(Get-ChildItem -LiteralPath (Join-Path $root 'src') -Recurse -Filter '*.kt' | ForEach-Object { $_.FullName })
    $ktList = "$out\kt-sources.lst"
    Write-Utf8ArgFile -Path $ktList -Items $ktSources
    $ktCp = "$jar;$kt\lib\kotlin-stdlib.jar;$out\r-classes"
    & "$jdk\bin\java.exe" '-Dfile.encoding=UTF-8' -Xmx1024m -cp "$kt\lib\kotlin-compiler.jar" `
        org.jetbrains.kotlin.cli.jvm.K2JVMCompiler `
        -no-stdlib -jvm-target 11 -classpath $ktCp -d "$out\kt-classes" "@$ktList"
    if ($LASTEXITCODE -ne 0) { throw 'kotlinc failed' }

    Write-Host '== 5. jar + R8 shrinking (kotlin-stdlib -> lean DEX) =='
    & "$jdk\bin\jar.exe" '-J-Dfile.encoding=UTF-8' --create --file "$out\app-classes.jar" -C "$out\r-classes" . -C "$out\kt-classes" .
    if ($LASTEXITCODE -ne 0) { throw 'jar failed' }

    $r8Jar = Join-Path $bt 'lib\d8.jar'
    & "$jdk\bin\java.exe" '-Dfile.encoding=UTF-8' -Xmx1024m -cp $r8Jar com.android.tools.r8.R8 `
        --release --min-api 26 --lib $jar --pg-conf $pgConf `
        --pg-map-output "$out\dex\r8-mapping.txt" `
        --output "$out\dex" "$out\app-classes.jar" "$kt\lib\kotlin-stdlib.jar"
    if ($LASTEXITCODE -ne 0) { throw 'R8 failed' }

    $extraDex = @(Get-ChildItem -LiteralPath "$out\dex" -File -Filter 'classes*.dex' | Where-Object { $_.Name -ne 'classes.dex' })
    if ((Test-Path -LiteralPath "$out\dex\classes2.dex" -PathType Leaf) -or $extraDex.Count -gt 0) {
        $names = ($extraDex | ForEach-Object { $_.Name }) -join ', '
        throw "Multidex emitted ($names detected); single-DEX invariant violated"
    }
    if (-not (Test-Path -LiteralPath "$out\dex\classes.dex" -PathType Leaf)) {
        throw 'R8 did not emit classes.dex'
    }
    $dexSizeKb = [math]::Round((Get-Item -LiteralPath "$out\dex\classes.dex").Length / 1KB, 1)
    Write-Host ([string]::Format([System.Globalization.CultureInfo]::InvariantCulture, '  classes.dex (R8-shrunk Kotlin): {0} KB', $dexSizeKb))

    Write-Host '== 6. pack classes.dex (STORED) + META-INF/THIRD_PARTY_NOTICES.txt deterministically =='
    & "$jdk\bin\java.exe" '-Dfile.encoding=UTF-8' $packJava "$out\app-unsigned.apk" "$out\dex\classes.dex" "$out\app-packed.apk" --notice $noticesFile
    if ($LASTEXITCODE -ne 0) { throw 'PackDex failed' }

    Write-Host '== 7. zipalign (-f -p 4) =='
    & "$bt\zipalign.exe" -f -p 4 "$out\app-packed.apk" "$out\aligned.apk"
    if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

    $staged = Join-Path $out 'signed.apk'
    if ($Unsigned) {
        Write-Host '== 8. unsigned reproducible mode (-Unsigned: skipping apksigner) =='
        $staged = Join-Path $out 'aligned.apk'
    } else {
        Write-Host '== 8. sign into staged build\signed.apk (apksigner.jar v2+v3, v1/v4 off) =='
        if (Test-Path -LiteralPath $staged) { Remove-Item -LiteralPath $staged -Force }
        if ($useReleaseKs) {
            $releaseKs = $env:AMBIENT_KEYSTORE
            $keyPassArg = if ([string]::IsNullOrWhiteSpace($env:AMBIENT_KEY_PASS)) { 'env:AMBIENT_KEYSTORE_PASS' } else { 'env:AMBIENT_KEY_PASS' }
            $signRes = Invoke-NativeCapture -Exe "$jdk\bin\java.exe" -NativeArgs @(
                '-Dfile.encoding=UTF-8', '-jar', $apksignerJar, 'sign', '--v1-signing-enabled', 'false', '--v4-signing-enabled', 'false',
                '--ks', $releaseKs, '--ks-pass', 'env:AMBIENT_KEYSTORE_PASS', '--key-pass', $keyPassArg,
                '--ks-key-alias', $env:AMBIENT_KEY_ALIAS, '--out', $staged, "$out\aligned.apk"
            )
            if ($signRes.ExitCode -ne 0) { throw "apksigner release sign failed:`n$($signRes.Output)" }
            Write-Host "  Signed with RELEASE keystore (alias: $($env:AMBIENT_KEY_ALIAS))"
        } else {
            $needDebugKs = $true
            if ((Test-Path -LiteralPath $debugKs -PathType Leaf) -and ((Get-Item -LiteralPath $debugKs).Length -gt 0)) {
                $ksCheck = Invoke-NativeCapture -Exe "$jdk\bin\keytool.exe" -NativeArgs @(
                    '-J-Dfile.encoding=UTF-8', '-list', '-keystore', $debugKs, '-storepass', 'android', '-alias', 'androiddebugkey'
                )
                if ($ksCheck.ExitCode -eq 0) { $needDebugKs = $false }
            }
            if ($needDebugKs) {
                if (Test-Path -LiteralPath $debugKs) {
                    Write-Host '  Regenerating empty/corrupt build\debug.keystore atomically'
                }
                $debugKsTmp = "$debugKs.tmp.$PID.$([guid]::NewGuid().ToString('N'))"
                $debugKsTmpPromoted = $false
                $ktRes = Invoke-NativeCapture -Exe "$jdk\bin\keytool.exe" -NativeArgs @(
                    '-J-Dfile.encoding=UTF-8', '-genkeypair', '-keystore', $debugKsTmp, '-alias', 'androiddebugkey',
                    '-storepass', 'android', '-keypass', 'android', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000',
                    '-dname', 'CN=Android Debug,O=Android,C=US'
                )
                if ($ktRes.ExitCode -ne 0) { throw "keytool failed (rc=$($ktRes.ExitCode)):`n$($ktRes.Output)" }
                Move-FileWithLockRetry -SourcePath $debugKsTmp -DestinationPath $debugKs
                $debugKsTmpPromoted = $true
            }
            $signRes = Invoke-NativeCapture -Exe "$jdk\bin\java.exe" -NativeArgs @(
                '-Dfile.encoding=UTF-8', '-jar', $apksignerJar, 'sign', '--v1-signing-enabled', 'false', '--v4-signing-enabled', 'false',
                '--ks', $debugKs, '--ks-pass', 'pass:android', '--key-pass', 'pass:android',
                '--ks-key-alias', 'androiddebugkey', '--out', $staged, "$out\aligned.apk"
            )
            if ($signRes.ExitCode -ne 0) { throw "apksigner debug sign failed:`n$($signRes.Output)" }
            Write-Host '  Signed with DEBUG keystore (set AMBIENT_KEYSTORE_* for release signing)'
        }
    }

    Write-Host '== 9. verify staged APK before publishing (apksigner + zipalign + PackDex --verify + SHA-256) =='
    if (-not $Unsigned) {
        $apksigRes = Invoke-NativeCapture -Exe "$jdk\bin\java.exe" -NativeArgs @('-Dfile.encoding=UTF-8', '-jar', $apksignerJar, 'verify', '--verbose', '--print-certs', $staged)
        if ($apksigRes.ExitCode -ne 0) { throw "apksigner verify failed:`n$($apksigRes.Output)" }
        $apksigRes.Lines | Where-Object { $_ -match 'Verifies|Verified using|Signer #1 certificate DN|Signer #1 certificate SHA-256' } | ForEach-Object { Write-Host "  $_" }
    }

    $zaRes = Invoke-NativeCapture -Exe "$bt\zipalign.exe" -NativeArgs @('-c', '-v', '-p', '4', $staged)
    if ($zaRes.ExitCode -ne 0) { throw "zipalign verify failed:`n$($zaRes.Output)" }
    $dexZaLine = ($zaRes.Lines | Where-Object { $_ -match '\bclasses\.dex\b' }) -join ''
    Write-Host "  zipalign: $dexZaLine"
    if ([string]::IsNullOrWhiteSpace($dexZaLine) -or $dexZaLine -match 'compressed' -or $dexZaLine -notmatch '\(OK\)') {
        throw "classes.dex не STORED/4B-выровнен в zipalign: $dexZaLine"
    }
    $arscZaLine = ($zaRes.Lines | Where-Object { $_ -match '\bresources\.arsc\b' }) -join ''
    Write-Host "  zipalign: $arscZaLine"
    if ([string]::IsNullOrWhiteSpace($arscZaLine) -or $arscZaLine -match 'compressed' -or $arscZaLine -notmatch '\(OK\)') {
        throw "resources.arsc не STORED/4B-выровнен в zipalign: $arscZaLine"
    }

    & "$jdk\bin\java.exe" '-Dfile.encoding=UTF-8' $packJava --verify --require-notice $staged
    if ($LASTEXITCODE -ne 0) { throw 'PackDex --verify failed' }

    $finalName = if ($Unsigned) { 'AmbientHome-unsigned.apk' } else { 'AmbientHome.apk' }
    $versionedName = if ($Unsigned) { "AmbientHome-$verName-unsigned.apk" } else { "AmbientHome-$verName.apk" }
    $final = Join-Path $root $finalName
    $finalTmp = "$final.tmp.$PID.$([guid]::NewGuid().ToString('N'))"
    $finalTmpPromoted = $false
    if (Test-Path -LiteralPath "$final.idsig") { Remove-Item -LiteralPath "$final.idsig" -Force }
    Copy-FileToStagingDurable -SourcePath $staged -StagingPath $finalTmp
    Move-FileWithLockRetry -SourcePath $finalTmp -DestinationPath $final
    $finalTmpPromoted = $true

    $apkSha256 = (Get-FileHash -LiteralPath $final -Algorithm SHA256).Hash.ToLowerInvariant()
    $versionedApk = Join-Path $out $versionedName
    $verTmp = "$versionedApk.tmp.$PID.$([guid]::NewGuid().ToString('N'))"
    $verTmpPromoted = $false
    try {
        Copy-FileToStagingDurable -SourcePath $final -StagingPath $verTmp
        Move-FileWithLockRetry -SourcePath $verTmp -DestinationPath $versionedApk
        $verTmpPromoted = $true
    } finally {
        if (-not $verTmpPromoted -and (Test-Path -LiteralPath $verTmp)) {
            Remove-Item -LiteralPath $verTmp -Force -ErrorAction SilentlyContinue
        }
    }
    $shaFile = Join-Path $out "$versionedName.sha256"
    Write-Utf8NoBomDurable -DestinationPath $shaFile -Content "$apkSha256  $versionedName`n"
    Write-Host "  SHA-256: $apkSha256 -> $shaFile"

    $size = [math]::Round((Get-Item -LiteralPath $final).Length / 1MB, 2)
    Write-Host ([string]::Format([System.Globalization.CultureInfo]::InvariantCulture, 'OK: {0} ({1} MB, DEX {2} KB)', $final, $size, $dexSizeKb))
} finally {
    if (-not $finalTmpPromoted -and $finalTmp -and (Test-Path -LiteralPath $finalTmp)) {
        Remove-Item -LiteralPath $finalTmp -Force -ErrorAction SilentlyContinue
    }
    if (-not $debugKsTmpPromoted -and $debugKsTmp -and (Test-Path -LiteralPath $debugKsTmp)) {
        Remove-Item -LiteralPath $debugKsTmp -Force -ErrorAction SilentlyContinue
    }
    if ($null -ne $buildMutex) {
        if ($buildMutexOwned) {
            try { $buildMutex.ReleaseMutex() } catch { $null = $_ }
        }
        $buildMutex.Dispose()
    }
    if ($hadJavaHome) {
        $env:JAVA_HOME = $origJavaHome
    } else {
        Remove-Item -LiteralPath 'Env:JAVA_HOME' -ErrorAction SilentlyContinue
    }
    $env:PATH = $origPath
    $OutputEncoding = $origOutputEncoding
    if ($null -ne $origConsoleOut) { try { [Console]::OutputEncoding = $origConsoleOut } catch { $null = $_ } }
    if ($null -ne $origConsoleIn) { try { [Console]::InputEncoding = $origConsoleIn } catch { $null = $_ } }
}
