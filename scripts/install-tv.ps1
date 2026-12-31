<#
.SYNOPSIS
    Quick ADB installer for Ambient Home launcher on Android TV / Google TV.
.DESCRIPTION
    Connects to a TV device IP[:port], installs AmbientHome.apk, runs AOT speed compilation, and optionally grants NotificationListener ("Now Playing") and sets Ambient Home as the default HOME launcher.
.PARAMETER Device
    Target TV IP[:port] (aliases: Host_, Target, Ip; falls back to $env:HK1_HOST).
.PARAMETER ApkPath
    Optional explicit path to AmbientHome APK (auto-discovers newest signed APK if omitted).
.PARAMETER NowPlaying
    Grant NotificationListener permission for the Now Playing pill.
.PARAMETER SetHome
    Set Ambient Home as the default HOME activity (requires Android TV leanback/television feature unless -ForceNonTv is passed; prints rollback command).
.PARAMETER SkipAot
    Skip cmd package compile -m speed -f after installation.
.PARAMETER AllowPublicTarget
    Permit public unicast IPv4 targets in addition to RFC 1918, RFC 6598, and loopback unicast LAN targets.
.PARAMETER ForceNonTv
    Allow -SetHome even if the target device does not advertise android.software.leanback or android.hardware.type.television.
.EXAMPLE
    .\install-tv.ps1 -Device 192.168.1.50 -NowPlaying -SetHome
.EXAMPLE
    $env:HK1_HOST = '192.168.1.50:5555'; .\install-tv.ps1 -WhatIf
#>
[CmdletBinding(SupportsShouldProcess = $true)]
param(
    [Alias('Host_', 'Target', 'Ip')]
    [string]$Device = $(if (-not [string]::IsNullOrWhiteSpace($env:HK1_HOST)) { $env:HK1_HOST } else { '' }),

    [string]$ApkPath = "",

    [switch]$NowPlaying,

    [switch]$SetHome,

    [switch]$SkipAot,

    [switch]$AllowPublicTarget,

    [switch]$ForceNonTv
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($Device)) {
    throw "Missing -Device (pass -Device <ip[:port]> or set `$env:HK1_HOST, e.g. 192.168.1.50:5555)."
}

function Assert-NoInstallerUncPath {
    param([Parameter(Mandatory = $true)][string]$PathText, [string]$ParamName = '-ApkPath')
    $pTrim = $PathText.Trim()
    if ($pTrim -match '^(?:[\\/]{2}\?[\\/]UNC[\\/]|[\\/]{2}(?![?.][\\/][A-Za-z]:[\\/])|[A-Za-z0-9_.-]+::[\\/]{2})') {
        throw "Refusing UNC/Win32 device network path for ${ParamName}: $PathText"
    }
}

function Assert-NoInstallerReservedDeviceName {
    param([Parameter(Mandatory = $true)][string]$PathText)
    Assert-NoInstallerUncPath -PathText $PathText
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

function Assert-NoInstallerPathReparsePoint {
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

$trimmed = $Device.Trim()
if ($trimmed -notmatch '^(?:[0-9]{1,3}(?:\.[0-9]{1,3}){3}|[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(?:\.[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*)(?::[1-9][0-9]{0,4})?\z') {
    throw "Invalid -Device format '$Device'. Expected <ip> or <ip:port> (e.g. 192.168.1.50:5555)."
}

$hostPart = $trimmed
$portPart = 5555
if ($trimmed -match '^(.+):([0-9]+)\z') {
    $hostPart = $Matches[1]
    $portPart = [int]$Matches[2]
    if ($portPart -lt 1 -or $portPart -gt 65535) {
        throw "Invalid port in -Device: $portPart (must be 1..65535)"
    }
}
if ($hostPart.Length -gt 253) {
    throw "Invalid RFC 1123 hostname in -Device (length $($hostPart.Length) > 253): $hostPart"
}
$isCanonIp = ($hostPart -match '^([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\z')
if ($isCanonIp) {
    $octs = New-Object int[] 4
    foreach ($idx in 1..4) {
        $octStr = $Matches[$idx]
        if (($octStr.Length -gt 1 -and $octStr.StartsWith('0')) -or [int]$octStr -lt 0 -or [int]$octStr -gt 255) {
            throw "Invalid IPv4 octet in -Device: $hostPart"
        }
        $octs[$idx - 1] = [int]$octStr
    }
    $o1 = $octs[0]; $o2 = $octs[1]; $o3 = $octs[2]; $o4 = $octs[3]
    if ($o1 -eq 0 -or $o1 -ge 224) {
        throw "Refusing special/multicast/broadcast IPv4 address in -Device: $hostPart"
    }
    if ($o4 -eq 255 -or ($o1 -eq 127 -and $o2 -eq 0 -and $o3 -eq 0 -and $o4 -eq 0) -or ($o1 -eq 10 -and $o2 -eq 0 -and $o3 -eq 0 -and $o4 -eq 0) -or ($o1 -eq 172 -and $o2 -eq 16 -and $o3 -eq 0 -and $o4 -eq 0) -or ($o1 -eq 192 -and $o2 -eq 168 -and $o4 -eq 0) -or ($o1 -eq 100 -and $o2 -eq 64 -and $o3 -eq 0 -and $o4 -eq 0)) {
        throw "Refusing network/broadcast IPv4 address in -Device: $hostPart"
    }
    if (-not $AllowPublicTarget) {
        $isRfc1918 = ($o1 -eq 10) -or ($o1 -eq 172 -and $o2 -ge 16 -and $o2 -le 31) -or ($o1 -eq 192 -and $o2 -eq 168)
        $isRfc6598 = ($o1 -eq 100 -and $o2 -ge 64 -and $o2 -le 127)
        $isLoopback = ($o1 -eq 127)
        if (-not ($isRfc1918 -or $isRfc6598 -or $isLoopback)) {
            throw "Refusing non-LAN IPv4 target in -Device: $hostPart (only RFC 1918, RFC 6598, or loopback unicast allowed; pass -AllowPublicTarget to override)"
        }
    }
} else {
    $parsedIp = $null
    if (($hostPart -match '^[0-9.]+\z') -or ($hostPart -match '(?i)^(?:[0-9]+|0x[0-9a-f]+)(?:\.(?:[0-9]+|0x[0-9a-f]+)){0,3}\z') -or [System.Net.IPAddress]::TryParse($hostPart, [ref]$parsedIp)) {
        throw "Invalid or non-canonical IPv4 literal in -Device: $hostPart"
    }
    $labels = $hostPart -split '\.'
    if ($labels[$labels.Count - 1] -match '^[0-9]+\z') {
        throw "Invalid numeric TLD hostname in -Device: $hostPart"
    }
    if (-not $AllowPublicTarget -and ($labels.Count -gt 1) -and ($hostPart -notmatch '(?i)\.(?:local|lan|home\.arpa|internal|intranet|localdomain)\z')) {
        throw "Refusing non-LAN hostname in -Device: $hostPart (pass -AllowPublicTarget to override)"
    }
}
$target = "${hostPart}:${portPart}"

function Format-NumericSortSegment {
    param([string]$Digits)
    if ([string]::IsNullOrEmpty($Digits)) { return '000001:0' }
    $norm = $Digits.TrimStart('0')
    if ([string]::IsNullOrEmpty($norm)) { $norm = '0' }
    return ('{0:D6}:{1}' -f $norm.Length, $norm)
}

function Get-ApkSemverSortKey {
    param([string]$FileName)
    if ($FileName -match '([0-9]+)(?:\.([0-9]+))?(?:\.([0-9]+))?') {
        $maj = Format-NumericSortSegment -Digits $Matches[1]
        $min = if ($Matches[2]) { Format-NumericSortSegment -Digits $Matches[2] } else { '000001:0' }
        $pat = if ($Matches[3]) { Format-NumericSortSegment -Digits $Matches[3] } else { '000001:0' }
        return "$maj.$min.$pat"
    }
    return '000001:0.000001:0.000001:0'
}

if (-not [string]::IsNullOrWhiteSpace($ApkPath)) {
    Assert-NoInstallerUncPath -PathText $ApkPath
}

if ([string]::IsNullOrWhiteSpace($ApkPath)) {
    $launcherRoot = Split-Path -Parent $PSScriptRoot
    $defaultApk = Join-Path $launcherRoot 'AmbientHome.apk'
    if (Test-Path -LiteralPath $defaultApk -PathType Leaf) {
        $ApkPath = $defaultApk
    } else {
        $found = @(
            Get-ChildItem -LiteralPath $launcherRoot -Filter 'AmbientHome*.apk' -File -ErrorAction SilentlyContinue
            Get-ChildItem -LiteralPath (Join-Path $launcherRoot 'build') -Filter 'AmbientHome*.apk' -File -ErrorAction SilentlyContinue
        ) | Where-Object { $_.Name -notlike '*-unsigned.apk' } |
            Sort-Object -Property @(
                @{ Expression = { $_.LastWriteTimeUtc }; Descending = $true },
                @{ Expression = { Get-ApkSemverSortKey -FileName $_.Name }; Descending = $true },
                @{ Expression = { $_.Name }; Descending = $true }
            ) | Select-Object -First 1
        $ApkPath = if ($found) { $found.FullName } else { $defaultApk }
    }
}
if ($null -ne $ExecutionContext -and $null -ne $ExecutionContext.SessionState -and ($ApkPath -notmatch '^\\\\[?.]\\')) {
    $prov = $null; $drv = $null
    try {
        $resolvedApk = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($ApkPath, [ref]$prov, [ref]$drv)
    } catch [System.Management.Automation.DriveNotFoundException] {
        Assert-NoInstallerReservedDeviceName -PathText $ApkPath
        throw
    }
    if ($null -eq $prov -or $prov.Name -ne 'FileSystem') {
        $pName = if ($null -ne $prov) { $prov.Name } else { 'unknown' }
        throw "Refusing non-FileSystem PSProvider '$pName' for -ApkPath: $ApkPath"
    }
    Assert-NoInstallerReservedDeviceName -PathText $ApkPath
    Assert-NoInstallerReservedDeviceName -PathText $resolvedApk
    $ApkPath = $resolvedApk
} else {
    Assert-NoInstallerReservedDeviceName -PathText $ApkPath
    $ApkPath = if ([System.IO.Path]::IsPathRooted($ApkPath)) {
        [System.IO.Path]::GetFullPath($ApkPath)
    } else {
        [System.IO.Path]::GetFullPath((Join-Path $PWD.ProviderPath $ApkPath))
    }
    Assert-NoInstallerReservedDeviceName -PathText $ApkPath
}
Assert-NoInstallerPathReparsePoint -Path $ApkPath
if (-not (Test-Path -LiteralPath $ApkPath -PathType Leaf)) {
    throw "APK not found: $ApkPath (build with .\build.ps1 or download from GitHub Releases)"
}

$cwdNorm = ''
try {
    $cf = [System.IO.Path]::GetFullPath($PWD.ProviderPath)
    $cr = [System.IO.Path]::GetPathRoot($cf)
    $cwdNorm = if (-not [string]::IsNullOrEmpty($cr) -and $cf.Length -gt $cr.Length) { $cf.TrimEnd('\', '/') } else { $cf }
} catch { $cwdNorm = '' }
$adbCmd = @(Get-Command -Name 'adb' -CommandType Application -All -ErrorAction SilentlyContinue) | Where-Object {
    $src = $_.Source
    if ([string]::IsNullOrWhiteSpace($src) -or $src -notmatch '^[A-Za-z]:\\' -or $src -match '[<>"|?*]') { return $false }
    try {
        $full = [System.IO.Path]::GetFullPath($src)
        $par = Split-Path -Parent $full
        $pr = [System.IO.Path]::GetPathRoot($par)
        $dir = if (-not [string]::IsNullOrEmpty($pr) -and $par.Length -gt $pr.Length) { $par.TrimEnd('\', '/') } else { $par }
        if ($cwdNorm.Length -gt 0 -and $dir.Equals($cwdNorm, [System.StringComparison]::OrdinalIgnoreCase)) { return $false }
        return (Test-Path -LiteralPath $full -PathType Leaf)
    } catch { return $false }
} | Select-Object -First 1
if (-not $adbCmd) {
    throw "adb not found in PATH (excluding CWD/UNC). Install Android Platform-Tools first."
}

function ConvertTo-NativeArgString {
    param(
        [string[]]$ArgList,
        [switch]$ForCmdBatch
    )
    $quotePat = if ($ForCmdBatch) { '[\s"&|<>^()%!,;=]' } else { '[\s"&|<>^()%!]' }
    $parts = foreach ($a in $ArgList) {
        if ($null -eq $a -or $a.Length -eq 0) {
            '""'
        } else {
            if ($a -match '[\r\n\0]') {
                throw "Control characters (CR/LF/NUL) are not permitted in adb argument"
            }
            if ($ForCmdBatch -and $a.IndexOf('"') -ge 0) {
                throw "Double quotes are not permitted in .cmd/.bat adb argument"
            }
            if ($a -match $quotePat) {
                $escaped = ($a -replace '(\\*)"', '$1$1\"' -replace '(\\+)$', '$1$1')
                if ($ForCmdBatch) {
                    $escaped = $escaped.Replace('%', '%_HK1_PCT%')
                }
                '"' + $escaped + '"'
            } else {
                $a
            }
        }
    }
    return ($parts -join ' ')
}

function Invoke-KillProcessTreeSafe {
    param([System.Diagnostics.Process]$Process)
    if (-not ([System.Management.Automation.PSTypeName]'Hk1InstallerTreeGuard').Type) {
        Add-Type -TypeDefinition @'
using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.Runtime.InteropServices;

public static class Hk1InstallerTreeGuard {
    private const uint TH32CS_SNAPPROCESS = 0x00000002;
    private const uint PROCESS_TERMINATE = 0x0001;
    private const uint PROCESS_QUERY_LIMITED_INFORMATION = 0x1000;
    private const uint JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x00002000;
    private const int JobObjectExtendedLimitInformation = 9;
    private const uint STILL_ACTIVE = 259;

    private static readonly ConcurrentDictionary<string, IntPtr> Jobs = new ConcurrentDictionary<string, IntPtr>();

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
        public ulong ReadOperationCount;
        public ulong WriteOperationCount;
        public ulong OtherOperationCount;
        public ulong ReadTransferCount;
        public ulong WriteTransferCount;
        public ulong OtherTransferCount;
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

    [StructLayout(LayoutKind.Sequential)]
    private struct FILETIME {
        public uint dwLowDateTime;
        public uint dwHighDateTime;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct STARTUPINFOW {
        public int cb;
        public string lpReserved, lpDesktop, lpTitle;
        public int dwX, dwY, dwXSize, dwYSize, dwXCountChars, dwYCountChars, dwFillAttribute, dwFlags;
        public short wShowWindow, cbReserved2;
        public IntPtr lpReserved2, hStdInput, hStdOutput, hStdError;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct PROCESS_INFORMATION {
        public IntPtr hProcess, hThread;
        public uint dwProcessId, dwThreadId;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool CreateProcessW(string app, string cmd, IntPtr pa, IntPtr ta, bool inh, uint fl, IntPtr env, string dir, ref STARTUPINFOW si, out PROCESS_INFORMATION pi);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern uint WaitForSingleObject(IntPtr hHandle, uint dwMilliseconds);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateJobObjectW(IntPtr lpJobAttributes, string lpName);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetInformationJobObject(IntPtr hJob, int infoType, ref JOBOBJECT_EXTENDED_LIMIT_INFORMATION lpJobObjectInfo, uint cbJobObjectInfoLength);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool AssignProcessToJobObject(IntPtr hJob, IntPtr hProcess);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool TerminateJobObject(IntPtr hJob, uint uExitCode);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr CreateToolhelp32Snapshot(uint dwFlags, uint th32ProcessID);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool Process32FirstW(IntPtr hSnapshot, ref PROCESSENTRY32W lppe);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool Process32NextW(IntPtr hSnapshot, ref PROCESSENTRY32W lppe);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr OpenProcess(uint dwDesiredAccess, bool bInheritHandle, uint dwProcessId);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GetProcessTimes(IntPtr hProcess, out FILETIME creation, out FILETIME exit, out FILETIME kernel, out FILETIME user);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GetExitCodeProcess(IntPtr hProcess, out uint lpExitCode);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool TerminateProcess(IntPtr hProcess, uint uExitCode);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool CloseHandle(IntPtr hObject);

    private static long ToInt64(FILETIME ft) {
        return ((long)ft.dwHighDateTime << 32) | (uint)ft.dwLowDateTime;
    }

    private static string MakeKey(int pid, long startFt) {
        return pid.ToString() + ":" + startFt.ToString();
    }

    private static bool TryGetCreationTime(uint pid, out long creationFt) {
        creationFt = 0;
        IntPtr h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid);
        if (h == IntPtr.Zero) return false;
        try {
            FILETIME c, e, k, u;
            if (!GetProcessTimes(h, out c, out e, out k, out u)) return false;
            creationFt = ToInt64(c);
            return creationFt > 0;
        } finally {
            CloseHandle(h);
        }
    }

    public static bool IsSameProcessAlive(int pid, long expectedStartFt) {
        if (pid <= 0) return false;
        IntPtr h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, (uint)pid);
        if (h == IntPtr.Zero) return false;
        try {
            uint code;
            if (!GetExitCodeProcess(h, out code) || code != STILL_ACTIVE) return false;
            if (expectedStartFt <= 0) return true;
            FILETIME c, e, k, u;
            if (!GetProcessTimes(h, out c, out e, out k, out u)) return false;
            return ToInt64(c) == expectedStartFt;
        } finally {
            CloseHandle(h);
        }
    }

    public static bool AttachJob(Process proc) {
        if (proc == null) return false;
        int pid;
        long startFt;
        IntPtr handle;
        try {
            pid = proc.Id;
            startFt = proc.StartTime.ToFileTimeUtc();
            handle = proc.Handle;
        } catch {
            return false;
        }
        string key = MakeKey(pid, startFt);
        if (Jobs.ContainsKey(key)) return true;
        IntPtr job = CreateJobObjectW(IntPtr.Zero, null);
        if (job == IntPtr.Zero) return false;
        JOBOBJECT_EXTENDED_LIMIT_INFORMATION info = new JOBOBJECT_EXTENDED_LIMIT_INFORMATION();
        info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
        if (!SetInformationJobObject(job, JobObjectExtendedLimitInformation, ref info, (uint)Marshal.SizeOf(info))) {
            CloseHandle(job);
            return false;
        }
        if (!AssignProcessToJobObject(job, handle)) {
            CloseHandle(job);
            return false;
        }
        if (!Jobs.TryAdd(key, job)) {
            CloseHandle(job);
        }
        return true;
    }

    public static void KillTree(int rootPid, long rootStartFt, long rootExitFt) {
        if (rootPid <= 0) return;
        IntPtr job;
        if (Jobs.TryRemove(MakeKey(rootPid, rootStartFt), out job) && job != IntPtr.Zero) {
            try { TerminateJobObject(job, 1); } catch { }
            try { CloseHandle(job); } catch { }
        }
        IntPtr snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
        if (snap == IntPtr.Zero || snap == new IntPtr(-1)) return;
        List<uint[]> edges = new List<uint[]>();
        try {
            PROCESSENTRY32W entry = new PROCESSENTRY32W();
            entry.dwSize = (uint)Marshal.SizeOf(typeof(PROCESSENTRY32W));
            if (Process32FirstW(snap, ref entry)) {
                do {
                    edges.Add(new uint[] { entry.th32ProcessID, entry.th32ParentProcessID });
                    entry.dwSize = (uint)Marshal.SizeOf(typeof(PROCESSENTRY32W));
                } while (Process32NextW(snap, ref entry));
            }
        } finally {
            CloseHandle(snap);
        }
        HashSet<uint> visited = new HashSet<uint>();
        visited.Add((uint)rootPid);
        Queue<long[]> q = new Queue<long[]>();
        q.Enqueue(new long[] { (long)rootPid, rootStartFt, rootExitFt });
        List<long[]> toKill = new List<long[]>();
        while (q.Count > 0) {
            long[] cur = q.Dequeue();
            uint pPid = (uint)cur[0];
            long pStart = cur[1];
            long pExit = cur[2];
            for (int i = 0; i < edges.Count; i++) {
                uint cPid = edges[i][0];
                if (edges[i][1] != pPid || visited.Contains(cPid)) continue;
                long cStart;
                if (!TryGetCreationTime(cPid, out cStart)) continue;
                if (pStart > 0 && cStart < pStart) continue;
                if (pExit > 0 && cStart > pExit + 100000000L) continue;
                visited.Add(cPid);
                toKill.Add(new long[] { (long)cPid, cStart });
                q.Enqueue(new long[] { (long)cPid, cStart, 0L });
            }
        }
        for (int i = toKill.Count - 1; i >= 0; i--) {
            TerminateVerified((uint)toKill[i][0], toKill[i][1]);
        }
        if (rootStartFt > 0) {
            TerminateVerified((uint)rootPid, rootStartFt);
        }
    }

    private static void TerminateVerified(uint pid, long expectedStartFt) {
        IntPtr h = OpenProcess(PROCESS_TERMINATE | PROCESS_QUERY_LIMITED_INFORMATION, false, pid);
        if (h == IntPtr.Zero) return;
        try {
            uint code;
            if (!GetExitCodeProcess(h, out code) || code != STILL_ACTIVE) return;
            if (expectedStartFt > 0) {
                FILETIME c, e, k, u;
                if (!GetProcessTimes(h, out c, out e, out k, out u)) return;
                if (ToInt64(c) != expectedStartFt) return;
            }
            TerminateProcess(h, 1);
        } finally {
            CloseHandle(h);
        }
    }

    public static void StartDetachedNoInherit(string exe, string args, int waitMs) {
        STARTUPINFOW si = new STARTUPINFOW();
        si.cb = Marshal.SizeOf(typeof(STARTUPINFOW));
        PROCESS_INFORMATION pi;
        string cmd = "\"" + exe + "\" " + args;
        if (!CreateProcessW(exe, cmd, IntPtr.Zero, IntPtr.Zero, false, 0x08000000u, IntPtr.Zero, null, ref si, out pi)) return;
        try {
            if (WaitForSingleObject(pi.hProcess, (uint)(waitMs > 0 ? waitMs : 8000)) == 258u) TerminateProcess(pi.hProcess, 1u);
        } finally {
            CloseHandle(pi.hThread);
            CloseHandle(pi.hProcess);
        }
    }
}
'@ -ErrorAction Stop
    }
    if ($null -eq $Process) { return }
    $hadExit = Test-Path variable:global:LASTEXITCODE
    $savedExit = if ($hadExit) { $global:LASTEXITCODE } else { $null }
    try {
        $pidVal = 0; $startFt = 0L; $exitFt = 0L
        try { $pidVal = $Process.Id } catch { $pidVal = 0 }
        try { $startFt = $Process.StartTime.ToFileTimeUtc() } catch { $startFt = 0L }
        try { if ($Process.HasExited) { $exitFt = $Process.ExitTime.ToFileTimeUtc() } } catch { $exitFt = 0L }
        if ($pidVal -gt 0) {
            try { [Hk1InstallerTreeGuard]::KillTree($pidVal, $startFt, $exitFt) } catch { $null = $_ }
        }
        try { if (-not $Process.HasExited) { [void]$Process.WaitForExit(200) } } catch { $null = $_ }
        if (-not $Process.HasExited) {
            try {
                if ($pidVal -gt 0 -and [Hk1InstallerTreeGuard]::IsSameProcessAlive($pidVal, $startFt)) {
                    $tkExe = Join-Path ([System.Environment]::SystemDirectory) 'taskkill.exe'
                    if (Test-Path -LiteralPath $tkExe -PathType Leaf) {
                        & $tkExe /T /F /PID $pidVal 2>&1 | Out-Null
                    }
                }
            } catch { $null = $_ }
            try { if (-not $Process.HasExited) { $Process.Kill() } } catch { $null = $_ }
            try { [void]$Process.WaitForExit(1500) } catch { $null = $_ }
        }
    } catch {
        $null = $_
    } finally {
        if ($hadExit) { $global:LASTEXITCODE = $savedExit } else { Remove-Variable -Name LASTEXITCODE -Scope Global -ErrorAction SilentlyContinue }
    }
}

function Initialize-AdbServerPrewarmed {
    param([string]$AdbExe, [string[]]$AdbArgs)
    if ([string]::IsNullOrWhiteSpace($AdbExe) -or ($AdbExe -match '\.(?:cmd|bat)\z') -or ([System.IO.Path]::GetFileName($AdbExe) -notmatch '^(?i)adb(?:\.exe)?\z') -or -not (Test-Path -LiteralPath $AdbExe -PathType Leaf)) { return }
    $srvPort = 5037; $hasCliPort = $false; $subCmd = ''; $nArgs = if ($null -ne $AdbArgs) { $AdbArgs.Count } else { 0 }
    for ($ai = 0; $ai -lt $nArgs; $ai++) {
        $tok = [string]$AdbArgs[$ai]
        if ($tok -eq '-P') {
            $tmpP = 0
            if (($ai + 1) -ge $nArgs -or -not ([int]::TryParse($AdbArgs[$ai + 1], [ref]$tmpP) -and $tmpP -ge 1 -and $tmpP -le 65535)) { return }
            $srvPort = $tmpP; $hasCliPort = $true; $ai++; continue
        }
        if ($tok -in @('-H', '-L')) { return }
        if ($tok -in @('-s', '-t') -and ($ai + 1) -lt $nArgs) { $ai++; continue }
        if ($tok -in @('-a', '-d', '-e')) { continue }
        if ([string]::IsNullOrEmpty($subCmd) -and -not $tok.StartsWith('-')) { $subCmd = $tok }
    }
    if ($subCmd -in @('kill-server', 'version', 'help') -or ($AdbArgs -contains '--version') -or ($AdbArgs -contains '--help') -or ($AdbArgs -contains '-h')) { return }
    if (-not $hasCliPort -and -not [string]::IsNullOrWhiteSpace($env:ANDROID_ADB_SERVER_PORT)) { $envP = 0; if ([int]::TryParse($env:ANDROID_ADB_SERVER_PORT.Trim(), [ref]$envP) -and $envP -ge 1 -and $envP -le 65535) { $srvPort = $envP } }
    $up = $false; $cli = New-Object System.Net.Sockets.TcpClient
    try { $ar = $cli.BeginConnect('127.0.0.1', $srvPort, $null, $null); if ($ar.AsyncWaitHandle.WaitOne(120)) { $cli.EndConnect($ar); $up = $true } } catch { $up = $false } finally { $cli.Close() }
    if ($up) { return }
    try { Invoke-KillProcessTreeSafe -Process $null; [Hk1InstallerTreeGuard]::StartDetachedNoInherit($AdbExe, "-P $srvPort start-server", 8000) } catch { $null = $_ }
}

function Invoke-AdbCapture {
    param(
        [string[]]$AdbArgs,
        [int]$TimeoutSec = 30,
        [int]$MaxOutputBytes = 16777216
    )
    if ($TimeoutSec -le 0 -or $TimeoutSec -gt 86400) {
        throw "TimeoutSec must be in 1..86400 (got $TimeoutSec)"
    }
    if ($adbCmd.Source -match '[\r\n\0]') {
        throw "Unsafe control character in adb path: $($adbCmd.Source)"
    }
    try { Invoke-KillProcessTreeSafe -Process $null; Initialize-AdbServerPrewarmed -AdbExe $adbCmd.Source -AdbArgs $AdbArgs } catch { $null = $_ }
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    if ($adbCmd.Source -match '\.(?:cmd|bat)\z') {
        if ($adbCmd.Source.IndexOf('"') -ge 0) {
            throw "Unsafe character in adb batch path: $($adbCmd.Source)"
        }
        $exeEsc = $adbCmd.Source.Replace('%', '%_HK1_PCT%')
        $argStr = ConvertTo-NativeArgString -ArgList $AdbArgs -ForCmdBatch
        $sysCmd = Join-Path ([System.Environment]::SystemDirectory) 'cmd.exe'
        $psi.FileName = if (Test-Path -LiteralPath $sysCmd -PathType Leaf) { $sysCmd } elseif ($env:ComSpec) { $env:ComSpec } else { 'cmd.exe' }
        $cmdLine = if ([string]::IsNullOrEmpty($argStr)) { "`"$exeEsc`"" } else { "`"$exeEsc`" $argStr" }
        $psi.Arguments = "/d /v:off /c `"$cmdLine`""
        $psi.EnvironmentVariables['_HK1_PCT'] = '%'
    } else {
        $argStr = ConvertTo-NativeArgString -ArgList $AdbArgs
        $psi.FileName = $adbCmd.Source
        $psi.Arguments = $argStr
    }
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.CreateNoWindow = $true
    $psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8
    $psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8

    $timeoutMs = $TimeoutSec * 1000
    $proc = New-Object System.Diagnostics.Process
    $proc.StartInfo = $psi
    try {
        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        Invoke-KillProcessTreeSafe -Process $null
        [void]$proc.Start()
        try { [void][Hk1InstallerTreeGuard]::AttachJob($proc) } catch { $null = $_ }
        $utf8 = [System.Text.Encoding]::UTF8
        $outBuf = New-Object char[] 8192
        $errBuf = New-Object char[] 8192
        $outSb = New-Object System.Text.StringBuilder
        $errSb = New-Object System.Text.StringBuilder
        $outBytes = 0L; $errBytes = 0L
        $outRead = $proc.StandardOutput.ReadAsync($outBuf, 0, $outBuf.Length)
        $errRead = $proc.StandardError.ReadAsync($errBuf, 0, $errBuf.Length)
        $postIdleSw = $null
        $postTotalSw = $null
        while ($true) {
            $progressed = $false
            while ($null -ne $outRead -and $outRead.IsCompleted) {
                $n = 0; try { $n = $outRead.GetAwaiter().GetResult() } catch { $n = 0 }
                if ($n -gt 0) {
                    if ($outBytes -lt $MaxOutputBytes) {
                        $cb = $utf8.GetByteCount($outBuf, 0, $n)
                        if (($outBytes + $cb) -le $MaxOutputBytes) {
                            [void]$outSb.Append($outBuf, 0, $n)
                            $outBytes += $cb
                        } else {
                            $avail = [int]($MaxOutputBytes - $outBytes)
                            $fit = 0; $acc = 0
                            while ($fit -lt $n) {
                                $step = if ([char]::IsHighSurrogate($outBuf[$fit]) -and ($fit + 1) -lt $n) { 2 } else { 1 }
                                $b1 = $utf8.GetByteCount($outBuf, $fit, $step)
                                if (($acc + $b1) -gt $avail) { break }
                                $acc += $b1; $fit += $step
                            }
                            if ($fit -gt 0) { [void]$outSb.Append($outBuf, 0, $fit) }
                            $outBytes = $MaxOutputBytes
                        }
                    }
                    $outRead = $proc.StandardOutput.ReadAsync($outBuf, 0, $outBuf.Length); $progressed = $true
                } else { $outRead = $null }
            }
            while ($null -ne $errRead -and $errRead.IsCompleted) {
                $n = 0; try { $n = $errRead.GetAwaiter().GetResult() } catch { $n = 0 }
                if ($n -gt 0) {
                    if ($errBytes -lt $MaxOutputBytes) {
                        $cb = $utf8.GetByteCount($errBuf, 0, $n)
                        if (($errBytes + $cb) -le $MaxOutputBytes) {
                            [void]$errSb.Append($errBuf, 0, $n)
                            $errBytes += $cb
                        } else {
                            $avail = [int]($MaxOutputBytes - $errBytes)
                            $fit = 0; $acc = 0
                            while ($fit -lt $n) {
                                $step = if ([char]::IsHighSurrogate($errBuf[$fit]) -and ($fit + 1) -lt $n) { 2 } else { 1 }
                                $b1 = $utf8.GetByteCount($errBuf, $fit, $step)
                                if (($acc + $b1) -gt $avail) { break }
                                $acc += $b1; $fit += $step
                            }
                            if ($fit -gt 0) { [void]$errSb.Append($errBuf, 0, $fit) }
                            $errBytes = $MaxOutputBytes
                        }
                    }
                    $errRead = $proc.StandardError.ReadAsync($errBuf, 0, $errBuf.Length); $progressed = $true
                } else { $errRead = $null }
            }
            if ($proc.HasExited) {
                if ($null -eq $outRead -and $null -eq $errRead) { break }
                if ($null -eq $postTotalSw) {
                    $postTotalSw = [System.Diagnostics.Stopwatch]::StartNew()
                    $postIdleSw = [System.Diagnostics.Stopwatch]::StartNew()
                }
                if ($progressed) { $postIdleSw.Restart() }
                if ($postIdleSw.ElapsedMilliseconds -ge 200 -or $postTotalSw.ElapsedMilliseconds -ge 1500) { break }
            } elseif ($sw.ElapsedMilliseconds -ge $timeoutMs) {
                Invoke-KillProcessTreeSafe -Process $proc
                throw "adb $($AdbArgs -join ' ') timed out after ${TimeoutSec}s"
            }
            $slice = if ($proc.HasExited) { 30 } else { [math]::Min(50, [math]::Max(1, $timeoutMs - [int]$sw.ElapsedMilliseconds)) }
            $tasks = New-Object System.Collections.Generic.List[System.Threading.Tasks.Task]
            if ($null -ne $outRead) { $tasks.Add($outRead) }
            if ($null -ne $errRead) { $tasks.Add($errRead) }
            if ($tasks.Count -gt 0) { [void][System.Threading.Tasks.Task]::WaitAny($tasks.ToArray(), $slice) }
            else { [void]$proc.WaitForExit($slice) }
        }
        $stdout = (($outSb.ToString() -replace "`r`n", "`n") -replace "`r", "`n").Trim()
        $stderr = (($errSb.ToString() -replace "`r`n", "`n") -replace "`r", "`n").Trim()
        $rc = $proc.ExitCode
        $combined = (@($stdout, $stderr) | Where-Object { -not [string]::IsNullOrWhiteSpace($_) }) -join "`n"
        $outVal = if ($rc -eq 0) { $stdout } else { $combined }
        return @{ Output = $outVal; Stdout = $stdout; Stderr = $stderr; ExitCode = $rc }
    } finally {
        Invoke-KillProcessTreeSafe -Process $proc
        $proc.Dispose()
    }
}

function Invoke-Adb {
    param(
        [string[]]$AdbArgs,
        [int]$TimeoutSec = 60
    )
    $res = Invoke-AdbCapture -AdbArgs $AdbArgs -TimeoutSec $TimeoutSec
    if (-not [string]::IsNullOrWhiteSpace($res.Output)) {
        Write-Host $res.Output
    }
    if ($res.ExitCode -ne 0) {
        throw "adb $($AdbArgs -join ' ') failed (rc=$($res.ExitCode))"
    }
    return $res
}

Write-Host "== 1. Connecting to $target =="
if ($PSCmdlet.ShouldProcess($target, 'adb connect and verify device state')) {
    $connRes = Invoke-AdbCapture -AdbArgs @('connect', $target) -TimeoutSec 15
    $connOut = $connRes.Output
    $connAll = (@($connRes.Stdout, $connRes.Stderr) | Where-Object { -not [string]::IsNullOrWhiteSpace($_) }) -join "`n"
    Write-Host "  $connOut"
    if ($connRes.ExitCode -ne 0 -or $connAll -match '(?i)unable to connect|failed to connect|cannot connect|cannot resolve|refused') {
        throw "adb connect $target failed: $connAll"
    }
    $stateRes = Invoke-AdbCapture -AdbArgs @('-s', $target, 'get-state') -TimeoutSec 10
    $devState = if (-not [string]::IsNullOrWhiteSpace($stateRes.Stdout)) { $stateRes.Stdout } else { $stateRes.Output }
    if ($stateRes.ExitCode -ne 0 -or $stateRes.Stdout -ne 'device') {
        $stAll = ($devState + ' ' + $stateRes.Stderr).Trim()
        if ($stAll -match '(?i)unauthorized') {
            throw "Device $target is unauthorized (get-state='$devState'). Accept USB/ADB prompt on TV."
        } elseif ($stAll -match '(?i)offline') {
            throw "Device $target is offline (get-state='$devState'). Check TV power/Wi-Fi, run 'adb disconnect $target' and retry, or Accept USB/ADB prompt on TV."
        }
        throw "Device $target is not ready (get-state='$devState'). Accept USB/ADB prompt on TV."
    }
}

Write-Host "== 2. Installing $(Split-Path -Leaf $ApkPath) =="
if ($PSCmdlet.ShouldProcess($target, "adb install -r $(Split-Path -Leaf $ApkPath)")) {
    $instRes = Invoke-Adb -AdbArgs @('-s', $target, 'install', '-r', $ApkPath) -TimeoutSec 120
    $instAll = (@($instRes.Stdout, $instRes.Stderr) | Where-Object { -not [string]::IsNullOrWhiteSpace($_) }) -join "`n"
    if ($instAll -match '(?i)Failure\s*\[') {
        throw "adb install failed on ${target}: $instAll"
    }
}

if (-not $SkipAot) {
    Write-Host "== 3. Running AOT speed compilation (com.will.ambienthome) =="
    if ($PSCmdlet.ShouldProcess($target, 'cmd package compile -m speed -f com.will.ambienthome')) {
        [void](Invoke-Adb -AdbArgs @('-s', $target, 'shell', 'cmd', 'package', 'compile', '-m', 'speed', '-f', 'com.will.ambienthome') -TimeoutSec 180)
    }
} else {
    Write-Host "== 3. Skipping AOT compilation (-SkipAot) =="
}

if ($NowPlaying) {
    Write-Host "== 4. Granting NotificationListener (Now Playing pill) =="
    if ($PSCmdlet.ShouldProcess($target, 'cmd notification allow_listener AmbientNotificationListener')) {
        [void](Invoke-Adb -AdbArgs @('-s', $target, 'shell', 'cmd', 'notification', 'allow_listener', 'com.will.ambienthome/com.will.ambienthome.data.AmbientNotificationListener') -TimeoutSec 15)
    }
}

if ($SetHome) {
    Write-Host "== 5. Setting Ambient Home as default HOME launcher =="
    if ($PSCmdlet.ShouldProcess($target, 'cmd package set-home-activity com.will.ambienthome/.MainActivity')) {
        if (-not $ForceNonTv) {
            $featRes = Invoke-AdbCapture -AdbArgs @('-s', $target, 'shell', 'pm', 'list', 'features') -TimeoutSec 15
            $featText = ($featRes.Stdout + "`n" + $featRes.Stderr)
            if ($featRes.ExitCode -ne 0 -or $featText -notmatch '(?m)^feature:(?:android\.software\.leanback|android\.hardware\.type\.television)\s*$') {
                throw "Refusing -SetHome on non-Android-TV device $target (missing feature:android.software.leanback / feature:android.hardware.type.television; pass -ForceNonTv to override)"
            }
        }
        $homeRes = Invoke-AdbCapture -AdbArgs @('-s', $target, 'shell', 'cmd', 'package', 'resolve-activity', '--brief', '-a', 'android.intent.action.MAIN', '-c', 'android.intent.category.HOME') -TimeoutSec 15
        $prevHome = (($homeRes.Stdout -split "`r?`n") | Select-Object -Last 1).Trim()
        if (-not [string]::IsNullOrWhiteSpace($prevHome) -and $prevHome -match '^[a-zA-Z0-9._]+/[a-zA-Z0-9._$]+\z') {
            Write-Host "  Rollback hint: adb -s $target shell cmd package set-home-activity $prevHome" -ForegroundColor Yellow
        }
        [void](Invoke-Adb -AdbArgs @('-s', $target, 'shell', 'cmd', 'package', 'set-home-activity', 'com.will.ambienthome/.MainActivity') -TimeoutSec 15)
    }
}

Write-Host ''
Write-Host "INSTALL COMPLETE on $target" -ForegroundColor Green
Write-Host "  LAN Web Remote URL: http://${hostPart}:8765"
Write-Host "  (Find the 6-digit PIN in Ambient Home -> Quick Controls or Settings -> LAN Web Remote)"
