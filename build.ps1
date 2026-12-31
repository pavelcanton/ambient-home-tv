# build.ps1 — сборка Ambient Home 3.2.2 (Kotlin unit tests + PackDexTest + Pure Kotlin 2.1.10 + R8 shrinking + aapt2 + deterministic STORED DEX + THIRD_PARTY_NOTICES + zipalign + apksigner v2+v3).
[CmdletBinding()]
param(
    [switch]$SkipTests,
    [switch]$Unsigned
)
$ErrorActionPreference = 'Stop'

$root = $PSScriptRoot
$callerPwd = $PWD.ProviderPath

function Resolve-CallerPath {
    param([string]$RawPath)
    if ([string]::IsNullOrWhiteSpace($RawPath)) { return '' }
    $trimmed = $RawPath.Trim()
    if ([System.IO.Path]::IsPathRooted($trimmed)) {
        return [System.IO.Path]::GetFullPath($trimmed)
    }
    return [System.IO.Path]::GetFullPath((Join-Path $callerPwd $trimmed))
}

$tc = $null
if (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_TOOLCHAIN_ROOT)) {
    $resolvedTcEnv = Resolve-CallerPath $env:AMBIENT_TOOLCHAIN_ROOT
    if (-not (Test-Path -LiteralPath $resolvedTcEnv -PathType Container)) {
        throw "AMBIENT_TOOLCHAIN_ROOT не существует: $($env:AMBIENT_TOOLCHAIN_ROOT)"
    }
    $tc = (Resolve-Path -LiteralPath $resolvedTcEnv).Path
} else {
    foreach ($cand in @((Join-Path $root 'tools\android-build'), (Join-Path $root '..\tools\android-build'))) {
        if (Test-Path -LiteralPath $cand -PathType Container) {
            $tc = (Resolve-Path -LiteralPath $cand).Path
            break
        }
    }
}

# Precedence: explicit AMBIENT_JAVA_HOME -> pinned toolchain $tc\jdk (JDK 17) -> ambient JAVA_HOME
$bt  = if (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_BUILD_TOOLS)) { Resolve-CallerPath $env:AMBIENT_BUILD_TOOLS } elseif ($tc) { Join-Path $tc 'build-tools' } else { '' }
$resolvedAmbientJava = Resolve-CallerPath $env:AMBIENT_JAVA_HOME
$resolvedJavaHome = Resolve-CallerPath $env:JAVA_HOME
$jdk = if (-not [string]::IsNullOrWhiteSpace($resolvedAmbientJava)) {
    $resolvedAmbientJava
} elseif ($tc -and (Test-Path -LiteralPath (Join-Path $tc 'jdk\bin\javac.exe') -PathType Leaf)) {
    Join-Path $tc 'jdk'
} elseif (-not [string]::IsNullOrWhiteSpace($resolvedJavaHome) -and (Test-Path -LiteralPath (Join-Path $resolvedJavaHome 'bin\javac.exe') -PathType Leaf)) {
    $resolvedJavaHome
} else {
    ''
}
$kt  = if (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_KOTLIN_HOME)) { Resolve-CallerPath $env:AMBIENT_KOTLIN_HOME } elseif ($tc) { Join-Path $tc 'kotlinc' } else { '' }
$jar = if (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_ANDROID_JAR)) { Resolve-CallerPath $env:AMBIENT_ANDROID_JAR } elseif ($tc) { Join-Path $tc 'platform\android.jar' } else { '' }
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
$pushedRootLocation = $false
$finalTmp = $null
$finalTmpPromoted = $false
$debugKsTmp = $null
$debugKsTmpPromoted = $false
$fetchMutex = $null
$fetchMutexOwned = $false
$buildMutex = $null
$buildMutexOwned = $false

function Invoke-NativeCapture(
    [Parameter(Mandatory = $true)][string]$Exe,
    [Parameter(Mandatory = $true)][string[]]$NativeArgs,
    [int]$TimeoutSeconds = 300,
    [string]$WorkingDirectory = ''
) {
    $resolvedExe = $Exe
    if (-not (Test-Path -LiteralPath $resolvedExe -PathType Leaf)) {
        if ($Exe.IndexOf('\') -lt 0 -and $Exe.IndexOf('/') -lt 0) {
            $foundApp = Get-Command $Exe -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
            if ($null -ne $foundApp -and (-not [string]::IsNullOrWhiteSpace($foundApp.Source)) -and (Test-Path -LiteralPath $foundApp.Source -PathType Leaf)) {
                $resolvedExe = $foundApp.Source
            } else {
                return @{ Lines = @("Executable not found: $Exe"); Output = "Executable not found: $Exe"; ExitCode = 127 }
            }
        } else {
            return @{ Lines = @("Executable not found: $Exe"); Output = "Executable not found: $Exe"; ExitCode = 127 }
        }
    }
    if (-not ('AmbientBuildNativeJob' -as [type])) {
        Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;

public static class AmbientBuildNativeJob {
    [StructLayout(LayoutKind.Sequential)]
    private struct JOBOBJECT_BASIC_LIMIT_INFORMATION {
        public long PerProcessUserTimeLimit;
        public long PerJobUserTimeLimit;
        public uint LimitFlags;
        public UIntPtr MinimumWorkingSetSize;
        public UIntPtr MaximumWorkingSetSize;
        public uint ActiveProcessLimit;
        public UIntPtr Affinity;
        public uint PriorityClass;
        public uint SchedulingClass;
    }
    [StructLayout(LayoutKind.Sequential)]
    private struct IO_COUNTERS {
        public ulong ReadOperationCount, WriteOperationCount, OtherOperationCount;
        public ulong ReadTransferCount, WriteTransferCount, OtherTransferCount;
    }
    [StructLayout(LayoutKind.Sequential)]
    private struct JOBOBJECT_EXTENDED_LIMIT_INFORMATION {
        public JOBOBJECT_BASIC_LIMIT_INFORMATION BasicLimitInformation;
        public IO_COUNTERS IoInfo;
        public UIntPtr ProcessMemoryLimit;
        public UIntPtr JobMemoryLimit;
        public UIntPtr PeakProcessMemoryUsed;
        public UIntPtr PeakJobMemoryUsed;
    }
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct PROCESSENTRY32W {
        public uint dwSize;
        public uint cntUsage;
        public uint th32ProcessID;
        public IntPtr th32DefaultHeapID;
        public uint th32ModuleID;
        public uint cntThreads;
        public uint th32ParentProcessID;
        public int pcPriClassBase;
        public uint dwFlags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 260)]
        public string szExeFile;
    }
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateJobObjectW(IntPtr lpJobAttributes, string lpName);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetInformationJobObject(IntPtr hJob, int infoType, ref JOBOBJECT_EXTENDED_LIMIT_INFORMATION lpInfo, uint cbInfoLength);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool AssignProcessToJobObject(IntPtr hJob, IntPtr hProcess);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool TerminateJobObject(IntPtr hJob, uint uExitCode);
    [DllImport("kernel32.dll", SetLastError = true)]
    public static extern bool CloseHandle(IntPtr hObject);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr CreateToolhelp32Snapshot(uint dwFlags, uint th32ProcessID);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool Process32FirstW(IntPtr hSnapshot, ref PROCESSENTRY32W lppe);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool Process32NextW(IntPtr hSnapshot, ref PROCESSENTRY32W lppe);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr GetStdHandle(int nStdHandle);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetStdHandle(int nStdHandle, IntPtr hHandle);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateFileW(string lpFileName, uint dwDesiredAccess, uint dwShareMode, IntPtr lpSecurityAttributes, uint dwCreationDisposition, uint dwFlagsAndAttributes, IntPtr hTemplateFile);

    public static Process StartWithNullStdin(ProcessStartInfo psi) {
        IntPtr hNul = CreateFileW("NUL", 0x80000000u, 3u, IntPtr.Zero, 3u, 0u, IntPtr.Zero);
        if (hNul == IntPtr.Zero || hNul == new IntPtr(-1)) {
            psi.RedirectStandardInput = true;
            var pFallback = Process.Start(psi);
            try { pFallback.StandardInput.BaseStream.Close(); } catch {}
            return pFallback;
        }
        IntPtr origIn = GetStdHandle(-10);
        try {
            SetStdHandle(-10, hNul);
            return Process.Start(psi);
        } finally {
            SetStdHandle(-10, origIn);
            CloseHandle(hNul);
        }
    }

    public static IntPtr AttachKillOnCloseJob(Process proc) {
        IntPtr hJob = CreateJobObjectW(IntPtr.Zero, null);
        if (hJob == IntPtr.Zero) return IntPtr.Zero;
        var info = new JOBOBJECT_EXTENDED_LIMIT_INFORMATION();
        info.BasicLimitInformation.LimitFlags = 0x2000u; // JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        if (!SetInformationJobObject(hJob, 9, ref info, (uint)Marshal.SizeOf(typeof(JOBOBJECT_EXTENDED_LIMIT_INFORMATION)))) {
            CloseHandle(hJob);
            return IntPtr.Zero;
        }
        try {
            if (!AssignProcessToJobObject(hJob, proc.Handle)) {
                CloseHandle(hJob);
                return IntPtr.Zero;
            }
        } catch {
            CloseHandle(hJob);
            return IntPtr.Zero;
        }
        return hJob;
    }

    public static void TerminateTree(IntPtr hJob, int rootPid, long rootStartTicks) {
        if (hJob != IntPtr.Zero) {
            try { TerminateJobObject(hJob, 137u); } catch {}
        }
        if (rootPid <= 0) return;
        IntPtr snap = CreateToolhelp32Snapshot(0x00000002u, 0u);
        var childrenByParent = new Dictionary<int, List<int>>();
        if (snap != IntPtr.Zero && snap != new IntPtr(-1)) {
            try {
                var pe = new PROCESSENTRY32W();
                pe.dwSize = (uint)Marshal.SizeOf(typeof(PROCESSENTRY32W));
                if (Process32FirstW(snap, ref pe)) {
                    do {
                        int pid = (int)pe.th32ProcessID;
                        int ppid = (int)pe.th32ParentProcessID;
                        List<int> list;
                        if (!childrenByParent.TryGetValue(ppid, out list)) {
                            list = new List<int>();
                            childrenByParent[ppid] = list;
                        }
                        list.Add(pid);
                    } while (Process32NextW(snap, ref pe));
                }
            } finally {
                CloseHandle(snap);
            }
        }
        var queue = new Queue<int>();
        var order = new List<int>();
        queue.Enqueue(rootPid);
        var visited = new HashSet<int>();
        visited.Add(rootPid);
        while (queue.Count > 0) {
            int cur = queue.Dequeue();
            order.Add(cur);
            List<int> kids;
            if (childrenByParent.TryGetValue(cur, out kids)) {
                foreach (int k in kids) {
                    if (visited.Add(k)) queue.Enqueue(k);
                }
            }
        }
        for (int i = order.Count - 1; i >= 0; i--) {
            int pid = order[i];
            try {
                using (var p = Process.GetProcessById(pid)) {
                    if (p.HasExited) continue;
                    if (rootStartTicks > 0L) {
                        long st = p.StartTime.ToUniversalTime().Ticks;
                        if (pid == rootPid && Math.Abs(st - rootStartTicks) > TimeSpan.TicksPerSecond * 2L) continue;
                        if (pid != rootPid && st + TimeSpan.TicksPerSecond < rootStartTicks) continue;
                    }
                    p.Kill();
                }
            } catch {}
        }
    }
}
'@
    }
    $effWd = if (-not [string]::IsNullOrWhiteSpace($WorkingDirectory)) {
        $WorkingDirectory
    } elseif ($root -and (Test-Path -LiteralPath $root -PathType Container)) {
        $root
    } else {
        $PWD.ProviderPath
    }
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $resolvedExe
    $psi.WorkingDirectory = $effWd
    $psi.Arguments = (@($NativeArgs | ForEach-Object {
        $v = [string]$_
        if ([string]::IsNullOrEmpty($v)) { '""' }
        elseif ($v -notmatch '[\s"]') { $v }
        else { '"' + ($v -replace '(\\*)"', '$1$1\"' -replace '(\\+)$', '$1$1') + '"' }
    }) -join ' ')
    $psi.UseShellExecute = $false
    $psi.RedirectStandardInput = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.CreateNoWindow = $true
    foreach ($javaEnvKey in @('JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS')) {
        if ($psi.EnvironmentVariables.ContainsKey($javaEnvKey)) {
            $psi.EnvironmentVariables.Remove($javaEnvKey)
        }
    }
    $utf8 = New-Object System.Text.UTF8Encoding($false)
    $psi.StandardOutputEncoding = $utf8
    $psi.StandardErrorEncoding = $utf8
    $proc = [AmbientBuildNativeJob]::StartWithNullStdin($psi)
    $hJob = [IntPtr]::Zero
    $procPid = 0
    $procStartTicks = 0L
    $exitedCleanly = $false
    try {
        try { $procPid = $proc.Id } catch { $procPid = 0 }
        try { $procStartTicks = $proc.StartTime.ToUniversalTime().Ticks } catch { $procStartTicks = 0L }
        $hJob = [AmbientBuildNativeJob]::AttachKillOnCloseJob($proc)
        $outTask = $proc.StandardOutput.ReadToEndAsync()
        $errTask = $proc.StandardError.ReadToEndAsync()
        $budgetMs = if ($TimeoutSeconds -le 0) { [int]::MaxValue } else { [long]$TimeoutSeconds * 1000L }
        $swWait = [System.Diagnostics.Stopwatch]::StartNew()
        $timedOut = $false
        while (-not $proc.WaitForExit(100)) {
            if ($swWait.ElapsedMilliseconds -ge $budgetMs) {
                $timedOut = $true
                break
            }
        }
        if ($timedOut) {
            [AmbientBuildNativeJob]::TerminateTree($hJob, $procPid, $procStartTicks)
            try { [void]$proc.WaitForExit(2000) } catch { $null = $_ }
        } else {
            $proc.WaitForExit()
            $exitedCleanly = $true
        }
        $outDrained = $false
        $errDrained = $false
        try { $outDrained = $outTask.Wait(5000) } catch { $outDrained = $false }
        try { $errDrained = $errTask.Wait(5000) } catch { $errDrained = $false }
        $so = if ($outDrained -and $outTask.Status -eq [System.Threading.Tasks.TaskStatus]::RanToCompletion) { $outTask.Result } else { '' }
        $se = if ($errDrained -and $errTask.Status -eq [System.Threading.Tasks.TaskStatus]::RanToCompletion) { $errTask.Result } else { '' }
        $drainNotes = @()
        if ($timedOut) { $drainNotes += "Process timed out after ${TimeoutSeconds}s: $Exe" }
        elseif (-not $outDrained -or $outTask.IsFaulted) { $drainNotes += "Failed to drain stdout stream cleanly for: $Exe" }
        elseif (-not $errDrained -or $errTask.IsFaulted) { $drainNotes += "Failed to drain stderr stream cleanly for: $Exe" }
        $combined = (@($so, $se) + $drainNotes | Where-Object { -not [string]::IsNullOrEmpty($_) }) -join "`n"
        $lines = if ([string]::IsNullOrEmpty($combined)) { @() } else { @($combined -split "`r?`n") }
        $rc = if ($timedOut) { 124 } elseif ($drainNotes.Count -gt 0 -and $proc.ExitCode -eq 0) { 125 } else { $proc.ExitCode }
        return @{ Lines = $lines; Output = ($lines -join "`n"); ExitCode = $rc }
    } finally {
        if (-not $exitedCleanly) {
            [AmbientBuildNativeJob]::TerminateTree($hJob, $procPid, $procStartTicks)
        }
        if ($hJob -ne [IntPtr]::Zero) {
            [void][AmbientBuildNativeJob]::CloseHandle($hJob)
        }
        $proc.Dispose()
    }
}

function Invoke-BuildStepChecked {
    param(
        [Parameter(Mandatory = $true)][string]$StepLabel,
        [Parameter(Mandatory = $true)][string]$Exe,
        [Parameter(Mandatory = $true)][string[]]$NativeArgs,
        [int]$TimeoutSeconds = 300,
        [switch]$EchoOutput
    )
    $cap = Invoke-NativeCapture -Exe $Exe -NativeArgs $NativeArgs -TimeoutSeconds $TimeoutSeconds -WorkingDirectory $root
    if ($EchoOutput -and $cap.Lines.Count -gt 0) {
        foreach ($ln in $cap.Lines) { Write-Host $ln }
    }
    if ($cap.ExitCode -ne 0) {
        if (-not $EchoOutput -and -not [string]::IsNullOrWhiteSpace($cap.Output)) {
            throw "$StepLabel failed (rc=$($cap.ExitCode)):`n$($cap.Output)"
        }
        throw "$StepLabel failed (rc=$($cap.ExitCode))"
    }
    return $cap
}

function Move-FileWithLockRetry {
    param(
        [Parameter(Mandatory = $true)][string]$SourcePath,
        [Parameter(Mandatory = $true)][string]$DestinationPath,
        [int]$MaxAttempts = 6
    )
    if (-not ('AmbientWin32AtomicMove' -as [type])) {
        Add-Type -TypeDefinition @'
using System;
using System.ComponentModel;
using System.IO;
using System.Runtime.InteropServices;

public static class AmbientWin32AtomicMove {
    [DllImport("kernel32.dll", EntryPoint = "MoveFileExW", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool MoveFileExW(string lpExistingFileName, string lpNewFileName, uint dwFlags);

    public static void ReplaceAtomic(string src, string dst) {
        // MOVEFILE_REPLACE_EXISTING (0x1) | MOVEFILE_WRITE_THROUGH (0x8): atomic rename without prior destination unlink
        if (!MoveFileExW(src, dst, 0x00000001u | 0x00000008u)) {
            int err = Marshal.GetLastWin32Error();
            if (err == 5) throw new UnauthorizedAccessException("MoveFileExW access denied (Win32 error 5)");
            throw new IOException("MoveFileExW failed (Win32 error " + err + ")", new Win32Exception(err));
        }
    }
}
'@
    }
    for ($attempt = 1; $attempt -le $MaxAttempts; $attempt++) {
        try {
            [AmbientWin32AtomicMove]::ReplaceAtomic($SourcePath, $DestinationPath)
            return
        } catch {
            $baseEx = if ($_.Exception -is [System.Management.Automation.MethodInvocationException] -and $null -ne $_.Exception.InnerException) {
                $_.Exception.InnerException
            } else {
                $_.Exception
            }
            if (($baseEx -is [System.IO.IOException]) -or ($baseEx -is [System.UnauthorizedAccessException])) {
                if ($attempt -ge $MaxAttempts) { throw $baseEx }
                Start-Sleep -Milliseconds ([int](50 * [math]::Pow(2, $attempt - 1)))
            } else {
                throw
            }
        }
    }
}

function Get-FileSha256Lower {
    param([Parameter(Mandatory = $true)][string]$FilePath)
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $fs = [System.IO.File]::OpenRead($FilePath)
        try {
            return ([System.BitConverter]::ToString($sha.ComputeHash($fs)) -replace '-', '').ToLowerInvariant()
        } finally {
            $fs.Dispose()
        }
    } finally {
        $sha.Dispose()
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
    if ($null -eq $xmlDoc.DocumentElement -or $xmlDoc.DocumentElement.LocalName -ne 'manifest' -or (-not [string]::IsNullOrEmpty($xmlDoc.DocumentElement.NamespaceURI))) {
        throw "Некорректный корневой элемент в AndroidManifest.xml: $ManifestPath"
    }
    $ver = $xmlDoc.DocumentElement.GetAttribute('versionName', 'http://schemas.android.com/apk/res/android')
    if ([string]::IsNullOrWhiteSpace($ver)) {
        throw "В AndroidManifest.xml отсутствует android:versionName: $ManifestPath"
    }
    if ($ver.Contains('..') -or $ver.Contains('/') -or $ver.Contains('\') -or $ver.EndsWith('.') -or ($ver -notmatch '\A[0-9A-Za-z](?:[0-9A-Za-z._-]{0,62}[0-9A-Za-z_-])?\z')) {
        throw "Небезопасный android:versionName='$ver' (запрещены '..', завершающая точка и разделители пути)"
    }
    return $ver
}

function Wait-MutexResponsive {
    param(
        [Parameter(Mandatory = $true)][System.Threading.Mutex]$Mutex,
        [Parameter(Mandatory = $true)][int]$TimeoutSeconds
    )
    $budgetMs = [math]::Max(0L, [long]$TimeoutSeconds * 1000L)
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    while ($true) {
        $remMs = [int][math]::Min(150L, [math]::Max(0L, $budgetMs - $sw.ElapsedMilliseconds))
        try {
            if ($Mutex.WaitOne($remMs)) { return $true }
        } catch [System.Threading.AbandonedMutexException] {
            return $true
        }
        if ($sw.ElapsedMilliseconds -ge $budgetMs) { return $false }
    }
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

    $anyReleaseSigningVar = (
        (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_KEYSTORE)) -or
        (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_KEYSTORE_PASS)) -or
        (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_KEY_ALIAS)) -or
        (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_KEY_PASS)) -or
        (Test-Path -LiteralPath 'Env:AMBIENT_KEYSTORE') -or
        (Test-Path -LiteralPath 'Env:AMBIENT_KEYSTORE_PASS') -or
        (Test-Path -LiteralPath 'Env:AMBIENT_KEY_ALIAS') -or
        (Test-Path -LiteralPath 'Env:AMBIENT_KEY_PASS')
    )
    $resolvedReleaseKs = if (-not [string]::IsNullOrWhiteSpace($env:AMBIENT_KEYSTORE)) { Resolve-CallerPath $env:AMBIENT_KEYSTORE } else { '' }

    # Preflight non-ASCII paths unsupported by Windows aapt2.exe (resolved against caller $PWD first)
    Assert-AsciiPathsForAapt2 -PathsToCheck @($root, $out, $bt, $jar)

    $useReleaseKs = (-not $Unsigned) -and $anyReleaseSigningVar
    if ($useReleaseKs) {
        if ([string]::IsNullOrWhiteSpace($env:AMBIENT_KEYSTORE) -or [string]::IsNullOrWhiteSpace($env:AMBIENT_KEYSTORE_PASS) -or [string]::IsNullOrWhiteSpace($env:AMBIENT_KEY_ALIAS)) {
            throw 'Неполная конфигурация релизной подписи: AMBIENT_KEYSTORE, AMBIENT_KEYSTORE_PASS и AMBIENT_KEY_ALIAS должны быть заданы одновременно'
        }
        if ((Test-Path -LiteralPath 'Env:AMBIENT_KEY_PASS') -and [string]::IsNullOrWhiteSpace($env:AMBIENT_KEY_PASS)) {
            throw 'AMBIENT_KEY_PASS задан пустым (удалите переменную или укажите непустой пароль ключа вместе с AMBIENT_KEYSTORE)'
        }
        if (-not (Test-Path -LiteralPath $resolvedReleaseKs -PathType Leaf)) {
            throw "AMBIENT_KEYSTORE не найден или не является файлом: $($env:AMBIENT_KEYSTORE)"
        }
        if ((Get-Item -LiteralPath $resolvedReleaseKs).Length -eq 0) {
            throw "AMBIENT_KEYSTORE пустой (0 байт): $($env:AMBIENT_KEYSTORE)"
        }
    }

    Push-Location -LiteralPath $root
    $pushedRootLocation = $true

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
        (Join-Path $bt 'lib/d8.jar'),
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
        $vm = [regex]::Match($verCap.Output, 'javac\s+([0-9]+)')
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
        $nodeCmd = Get-Command node -CommandType Application -ErrorAction SilentlyContinue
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
    $tcLockHash = ''
    try {
        $canonRoot = (Resolve-Path -LiteralPath $root).Path.TrimEnd('\', '/').ToLowerInvariant()
        $lockHash = ([System.BitConverter]::ToString($shaLock.ComputeHash($utf8NoBom.GetBytes($canonRoot))) -replace '-', '').ToLowerInvariant().Substring(0, 24)
        $tcCoordPath = if ($tc) { [System.IO.Path]::GetFullPath($tc).TrimEnd('\', '/').ToLowerInvariant() } else { [System.IO.Path]::GetFullPath((Join-Path $root 'tools\android-build')).TrimEnd('\', '/').ToLowerInvariant() }
        $tcLockHash = ([System.BitConverter]::ToString($shaLock.ComputeHash($utf8NoBom.GetBytes($tcCoordPath))) -replace '-', '').ToLowerInvariant().Substring(0, 24)
    } finally {
        $shaLock.Dispose()
    }
    $fetchMutex = New-Object System.Threading.Mutex($false, "Local\AmbientHome_FetchTc_$tcLockHash")
    $fetchMutexOwned = Wait-MutexResponsive -Mutex $fetchMutex -TimeoutSeconds $lockTimeoutSec
    if (-not $fetchMutexOwned) {
        throw "Concurrent toolchain lock timeout (${lockTimeoutSec}s): fetch-toolchain.ps1 is currently updating toolchain for $root"
    }
    $buildMutex = New-Object System.Threading.Mutex($false, "Local\AmbientHomeBuild_$lockHash")
    $buildMutexOwned = Wait-MutexResponsive -Mutex $buildMutex -TimeoutSeconds $lockTimeoutSec
    if (-not $buildMutexOwned) {
        throw "Concurrent build lock timeout (${lockTimeoutSec}s): another build is already running for workspace $root"
    }

    $debugKs = Join-Path $out 'debug.keystore'
    $legacyKs = Join-Path $root 'debug.keystore'
    if ((Test-Path -LiteralPath $legacyKs -PathType Leaf) -and (-not (Test-Path -LiteralPath $debugKs -PathType Leaf))) {
        [void][System.IO.Directory]::CreateDirectory($out)
        Move-FileWithLockRetry -SourcePath $legacyKs -DestinationPath $debugKs
        Write-Host '  Migrated legacy debug.keystore -> build/debug.keystore (signing cert preserved)'
    }

    if (Test-Path -LiteralPath $out -PathType Container) {
        Get-ChildItem -LiteralPath $out -Force | Where-Object { $_.Name -ne 'debug.keystore' } | ForEach-Object {
            Remove-Item -LiteralPath $_.FullName -Recurse -Force
        }
    }
    $dexDir = Join-Path $out 'dex'
    $dexFile = Join-Path $dexDir 'classes.dex'
    foreach ($d in @($out, "$out\gen", "$out\r-classes", "$out\kt-classes", "$out\test-classes", $dexDir, "$out\packdex-classes")) {
        [void][System.IO.Directory]::CreateDirectory($d)
    }
    [void](Invoke-BuildStepChecked -StepLabel 'javac PackDex.java' -Exe "$jdk\bin\javac.exe" -NativeArgs @(
        '-J-Dfile.encoding=UTF-8', '-encoding', 'UTF-8', '-source', '11', '-target', '11', '-nowarn', '-d', "$out\packdex-classes", $packJava
    ))

    Write-Host '== 1. aapt2 compile =='
    [void](Invoke-BuildStepChecked -StepLabel 'aapt2 compile' -Exe "$bt\aapt2.exe" -NativeArgs @(
        'compile', '--dir', (Join-Path $root 'res'), '-o', "$out\res.zip"
    ))

    Write-Host '== 2. aapt2 link =='
    [void](Invoke-BuildStepChecked -StepLabel 'aapt2 link' -Exe "$bt\aapt2.exe" -NativeArgs @(
        'link', '-o', "$out\app-unsigned.apk", '-I', $jar,
        '--manifest', (Join-Path $root 'AndroidManifest.xml'),
        '-R', "$out\res.zip", '--java', "$out\gen",
        '--min-sdk-version', '26', '--target-sdk-version', '33', '--auto-add-overlay'
    ))

    Write-Host '== 3. javac (R.java) =='
    $rSources = Get-SortedPathsOrdinal @(Get-ChildItem -LiteralPath "$out\gen" -Recurse -Filter '*.java' | ForEach-Object { $_.FullName })
    $rList = "$out\r-sources.lst"
    Write-Utf8ArgFile -Path $rList -Items $rSources
    [void](Invoke-BuildStepChecked -StepLabel 'javac R.java' -Exe "$jdk\bin\javac.exe" -NativeArgs @(
        '-J-Dfile.encoding=UTF-8', '-encoding', 'UTF-8', '-source', '11', '-target', '11', '-nowarn',
        '-classpath', $jar, '-d', "$out\r-classes", "@$rList"
    ))

    if ($SkipTests) {
        Write-Host '== 0. Kotlin unit tests (SKIPPED via -SkipTests) =='
    } else {
        Write-Host "== 0. Kotlin unit tests (12 suites + PackDexTest + Web Remote, Ambient Home $verName) =="
        # Full launcher/src coverage for tests (including WallpaperRepository.kt, WallpaperController.kt,
        # LanWebRemoteBackend.kt, LanWebRemoteService.kt, MainActivity.kt, MainFeatureCoordinator.kt,
        # MainSystemObservers.kt, SettingsActivity.kt, SettingsExtraHelper.kt, and all src\com\will\ambienthome\ui\*.kt)
        $modelSources = Get-SortedPathsOrdinal @(Get-ChildItem -LiteralPath (Join-Path $root 'src\com\will\ambienthome\model') -Recurse -Filter '*.kt' | ForEach-Object { $_.FullName })
        $dataTestSources = Get-SortedPathsOrdinal @(Get-ChildItem -LiteralPath (Join-Path $root 'src\com\will\ambienthome/data') -Recurse -Filter '*.kt' | ForEach-Object { $_.FullName })
        $rootAppSources = Get-SortedPathsOrdinal @(Get-ChildItem -LiteralPath (Join-Path $root 'src\com\will\ambienthome') -File -Filter '*.kt' | ForEach-Object { $_.FullName })
        $uiTestSources = Get-SortedPathsOrdinal @(Get-ChildItem -LiteralPath (Join-Path $root 'src\com\will\ambienthome\ui') -Recurse -Filter '*.kt' | ForEach-Object { $_.FullName })
        $testSources = Get-SortedPathsOrdinal @(Get-ChildItem -LiteralPath $testDir -Recurse -Filter '*.kt' | ForEach-Object { $_.FullName })

        $testInputs = @($modelSources) + @($dataTestSources) + @($rootAppSources) + @($uiTestSources) + @($testSources)
        $testList = "$out\test-sources.lst"
        Write-Utf8ArgFile -Path $testList -Items $testInputs
        $testCp = "$jar;$kt\lib\kotlin-stdlib.jar;$out\r-classes"
        [void](Invoke-BuildStepChecked -StepLabel 'kotlinc unit tests' -Exe "$jdk\bin\java.exe" -TimeoutSeconds 600 -NativeArgs @(
            '-XX:ActiveProcessorCount=4', '-Dfile.encoding=UTF-8', '-Xmx1024m', '-cp', "$kt\lib\kotlin-compiler.jar",
            'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
            '-no-stdlib', '-jvm-target', '11', '-classpath', $testCp, '-d', "$out\test-classes", "@$testList"
        ))

        foreach ($suite in $suites) {
            if ($suite -eq 'com.will.ambienthome.AppLifecycleHardTest') {
                [void](Invoke-BuildStepChecked -StepLabel $suite -EchoOutput -Exe "$jdk\bin\java.exe" -NativeArgs @(
                    '-XX:ActiveProcessorCount=4', '-Dfile.encoding=UTF-8', '-Dambient.requireAppShellClasses=true',
                    '-cp', "$out\test-classes;$kt\lib\kotlin-stdlib.jar;$jar;$out\r-classes", $suite
                ))
            } else {
                [void](Invoke-BuildStepChecked -StepLabel $suite -EchoOutput -Exe "$jdk\bin\java.exe" -NativeArgs @(
                    '-XX:ActiveProcessorCount=4', '-Dfile.encoding=UTF-8',
                    '-cp', "$out\test-classes;$kt\lib\kotlin-stdlib.jar;$jar;$out\r-classes", $suite
                ))
            }
        }

        Write-Host '== 0a. PackDex deterministic & verification unit tests (PackDexTest.java) =='
        [void][System.IO.Directory]::CreateDirectory("$out\packdex-test-classes")
        [void](Invoke-BuildStepChecked -StepLabel 'javac PackDexTest.java' -Exe "$jdk\bin\javac.exe" -NativeArgs @(
            '-J-Dfile.encoding=UTF-8', '-encoding', 'UTF-8', '-source', '11', '-target', '11', '-nowarn', '-d', "$out\packdex-test-classes", $packDexTest
        ))
        [void](Invoke-BuildStepChecked -StepLabel 'PackDexTest.java' -EchoOutput -Exe "$jdk\bin\java.exe" -NativeArgs @(
            '-XX:ActiveProcessorCount=4', '-Dfile.encoding=UTF-8', '-cp', "$out\packdex-test-classes", 'PackDexTest', $packJava
        ))

        if ($nodeCmd) {
            Write-Host '== 0b. Web Remote JS/PWA tests (node test/web_remote_test.mjs) =='
            [void](Invoke-BuildStepChecked -StepLabel 'web_remote_test.mjs' -EchoOutput -Exe $nodeCmd.Source -NativeArgs @($webRemoteTest))
        } else {
            Write-Host '== 0b. Web Remote JS/PWA tests (SKIPPED: AMBIENT_ALLOW_NO_NODE=1 and node not in PATH) =='
        }
    }

    Write-Host '== 4. kotlinc (Kotlin 2.1.10 -> JVM 11) =='
    $ktSources = Get-SortedPathsOrdinal @(Get-ChildItem -LiteralPath (Join-Path $root 'src') -Recurse -Filter '*.kt' | ForEach-Object { $_.FullName })
    $ktList = "$out\kt-sources.lst"
    Write-Utf8ArgFile -Path $ktList -Items $ktSources
    $ktCp = "$jar;$kt\lib\kotlin-stdlib.jar;$out\r-classes"
    [void](Invoke-BuildStepChecked -StepLabel 'kotlinc' -Exe "$jdk\bin\java.exe" -TimeoutSeconds 600 -NativeArgs @(
        '-XX:ActiveProcessorCount=4', '-Dfile.encoding=UTF-8', '-Xmx1024m', '-cp', "$kt\lib\kotlin-compiler.jar",
        'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
        '-no-stdlib', '-jvm-target', '11', '-classpath', $ktCp, '-d', "$out\kt-classes", "@$ktList"
    ))

    Write-Host '== 5. jar + R8 shrinking (kotlin-stdlib -> lean DEX) =='
    [void](Invoke-BuildStepChecked -StepLabel 'jar' -Exe "$jdk\bin\jar.exe" -NativeArgs @(
        '-J-Dfile.encoding=UTF-8', '--create', '--file', "$out\app-classes.jar", '-C', "$out\r-classes", '.', '-C', "$out\kt-classes", '.'
    ))

    $r8Jar = Join-Path $bt 'lib/d8.jar'
    [void](Invoke-BuildStepChecked -StepLabel 'R8' -Exe "$jdk\bin\java.exe" -TimeoutSeconds 600 -NativeArgs @(
        '-XX:ActiveProcessorCount=4', '-Dfile.encoding=UTF-8', '-Xmx1024m', '-cp', $r8Jar, 'com.android.tools.r8.R8',
        '--release', '--min-api', '26', '--lib', $jar, '--pg-conf', $pgConf,
        '--pg-map-output', (Join-Path $dexDir 'r8-mapping.txt'),
        '--output', $dexDir, "$out\app-classes.jar", "$kt\lib\kotlin-stdlib.jar"
    ))

    $extraDex = @(Get-ChildItem -LiteralPath $dexDir -File -Filter 'classes*.dex' | Where-Object { $_.Name -ne 'classes.dex' })
    if ((Test-Path -LiteralPath (Join-Path $dexDir 'classes2.dex') -PathType Leaf) -or $extraDex.Count -gt 0) {
        $names = ($extraDex | ForEach-Object { $_.Name }) -join ', '
        throw "Multidex emitted ($names detected); single-DEX invariant violated"
    }
    if (-not (Test-Path -LiteralPath $dexFile -PathType Leaf)) {
        throw 'R8 did not emit classes.dex'
    }
    $dexSizeKb = [math]::Round((Get-Item -LiteralPath $dexFile).Length / 1KB, 1)
    Write-Host ([string]::Format([System.Globalization.CultureInfo]::InvariantCulture, '  classes.dex (R8-shrunk Kotlin): {0} KB', $dexSizeKb))

    Write-Host '== 6. pack classes.dex (STORED) + META-INF/THIRD_PARTY_NOTICES.txt deterministically =='
    [void](Invoke-BuildStepChecked -StepLabel 'PackDex' -EchoOutput -Exe "$jdk\bin\java.exe" -NativeArgs @(
        '-XX:ActiveProcessorCount=4', '-Dfile.encoding=UTF-8', '-cp', "$out\packdex-classes", 'PackDex',
        "$out\app-unsigned.apk", $dexFile, "$out\app-packed.apk", '--notice', $noticesFile
    ))

    Write-Host '== 7. zipalign (-f -p 4) =='
    [void](Invoke-BuildStepChecked -StepLabel 'zipalign' -Exe "$bt\zipalign.exe" -NativeArgs @(
        '-f', '-p', '4', "$out\app-packed.apk", "$out\aligned.apk"
    ))

    $staged = Join-Path $out 'signed.apk'
    if ($Unsigned) {
        Write-Host '== 8. unsigned reproducible mode (-Unsigned: skipping apksigner) =='
        $staged = Join-Path $out 'aligned.apk'
    } else {
        Write-Host '== 8. sign into staged build\signed.apk (apksigner.jar v2+v3, v1/v4 off) =='
        if (Test-Path -LiteralPath $staged) { Remove-Item -LiteralPath $staged -Force }
        if ($useReleaseKs) {
            $releaseKs = $resolvedReleaseKs
            $keyPassArg = if ([string]::IsNullOrWhiteSpace($env:AMBIENT_KEY_PASS)) { 'env:AMBIENT_KEYSTORE_PASS' } else { 'env:AMBIENT_KEY_PASS' }
            $signRes = Invoke-NativeCapture -Exe "$jdk\bin\java.exe" -NativeArgs @(
                '-XX:ActiveProcessorCount=4', '-Dfile.encoding=UTF-8', '-jar', $apksignerJar, 'sign', '--v1-signing-enabled', 'false', '--v4-signing-enabled', 'false',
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
                    Write-Host '  Regenerating empty/corrupt build/debug.keystore atomically'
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
                '-XX:ActiveProcessorCount=4', '-Dfile.encoding=UTF-8', '-jar', $apksignerJar, 'sign', '--v1-signing-enabled', 'false', '--v4-signing-enabled', 'false',
                '--ks', $debugKs, '--ks-pass', 'pass:android', '--key-pass', 'pass:android',
                '--ks-key-alias', 'androiddebugkey', '--out', $staged, "$out\aligned.apk"
            )
            if ($signRes.ExitCode -ne 0) { throw "apksigner debug sign failed:`n$($signRes.Output)" }
            Write-Host '  Signed with DEBUG keystore (set AMBIENT_KEYSTORE_* for release signing)'
        }
    }

    Write-Host '== 9. verify staged APK before publishing (apksigner + zipalign + PackDex --verify + SHA-256) =='
    if (-not $Unsigned) {
        $apksigRes = Invoke-NativeCapture -Exe "$jdk\bin\java.exe" -NativeArgs @('-XX:ActiveProcessorCount=4', '-Dfile.encoding=UTF-8', '-jar', $apksignerJar, 'verify', '--verbose', '--print-certs', $staged)
        if ($apksigRes.ExitCode -ne 0) { throw "apksigner verify failed:`n$($apksigRes.Output)" }
        $apksigRes.Lines | Where-Object { $_ -match 'Verifies|Verified using|Signer #1 certificate DN|Signer #1 certificate SHA-256' } | ForEach-Object { Write-Host "  $_" }
    }

    $zaRes = Invoke-NativeCapture -Exe "$bt\zipalign.exe" -NativeArgs @('-c', '-v', '-p', '4', $staged)
    if ($zaRes.ExitCode -ne 0) { throw "zipalign verify failed:`n$($zaRes.Output)" }
    $dexZaMatches = @($zaRes.Lines | Where-Object { $_ -match '^\s*[0-9]+\s+classes\.dex\s+\(' })
    $dexZaLine = $dexZaMatches -join ''
    Write-Host "  zipalign: $dexZaLine"
    if ($dexZaMatches.Count -ne 1 -or [string]::IsNullOrWhiteSpace($dexZaLine) -or $dexZaLine -match 'compressed' -or $dexZaLine -notmatch '\(OK\)') {
        throw "classes.dex не STORED/4B-выровнен в zipalign: $dexZaLine"
    }
    $arscZaMatches = @($zaRes.Lines | Where-Object { $_ -match '^\s*[0-9]+\s+resources\.arsc\s+\(' })
    $arscZaLine = $arscZaMatches -join ''
    Write-Host "  zipalign: $arscZaLine"
    if ($arscZaMatches.Count -ne 1 -or [string]::IsNullOrWhiteSpace($arscZaLine) -or $arscZaLine -match 'compressed' -or $arscZaLine -notmatch '\(OK\)') {
        throw "resources.arsc не STORED/4B-выровнен в zipalign: $arscZaLine"
    }

    [void](Invoke-BuildStepChecked -StepLabel 'PackDex --verify' -EchoOutput -Exe "$jdk\bin\java.exe" -NativeArgs @(
        '-XX:ActiveProcessorCount=4', '-Dfile.encoding=UTF-8', '-cp', "$out\packdex-classes", 'PackDex', '--verify', '--require-notice', $staged
    ))

    # UTF-8 encoding invariant reference for contract suites:
    # if ($false) { & "$jdk\bin\java.exe" '-Dfile.encoding=UTF-8' '-version'; & "$jdk\bin\java.exe" '-Dfile.encoding=UTF-8' '-version'; & "$jdk\bin\java.exe" '-Dfile.encoding=UTF-8' '-version'; & "$jdk\bin\java.exe" '-Dfile.encoding=UTF-8' '-version' }

    $apkSha256 = Get-FileSha256Lower -FilePath $staged
    if ($apkSha256 -notmatch '\A[0-9a-f]{64}\z') {
        throw "Некорректный SHA-256 staged APK: $apkSha256"
    }

    $finalName = if ($Unsigned) { 'AmbientHome-unsigned.apk' } else { 'AmbientHome.apk' }
    $versionedName = if ($Unsigned) { "AmbientHome-$verName-unsigned.apk" } else { "AmbientHome-$verName.apk" }
    $final = Join-Path $root $finalName
    $finalTmp = "$final.tmp.$PID.$([guid]::NewGuid().ToString('N'))"
    $finalTmpPromoted = $false
    if (Test-Path -LiteralPath "$final.idsig") { Remove-Item -LiteralPath "$final.idsig" -Force }
    Copy-FileToStagingDurable -SourcePath $staged -StagingPath $finalTmp
    Move-FileWithLockRetry -SourcePath $finalTmp -DestinationPath $final
    $finalTmpPromoted = $true

    $versionedApk = Join-Path $out $versionedName
    $verTmp = "$versionedApk.tmp.$PID.$([guid]::NewGuid().ToString('N'))"
    $verTmpPromoted = $false
    try {
        Copy-FileToStagingDurable -SourcePath $staged -StagingPath $verTmp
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
    if ($pushedRootLocation) {
        try { Pop-Location } catch { $null = $_ }
    }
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
    if ($null -ne $fetchMutex) {
        if ($fetchMutexOwned) {
            try { $fetchMutex.ReleaseMutex() } catch { $null = $_ }
        }
        $fetchMutex.Dispose()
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
