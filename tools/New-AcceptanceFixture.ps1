#requires -Version 7.2
# Creates a new local, disposable SAF fixture. Does not use adb or SMB.
[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $OutputDirectory,
    [ValidateRange(0, 4096)] [int] $LargeFileMiB = 0
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

# Resolve the existing parent literally; do not overwrite or reuse an existing fixture.
$fullPath = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputDirectory)
if ($IsWindows -and ($fullPath -notmatch '^[A-Za-z]:[\\/]' -or
    [System.IO.DriveInfo]::new([System.IO.Path]::GetPathRoot($fullPath)).DriveType -eq 'Network')) {
    throw 'Choose a directory on a local drive, not a network share.'
}
$fullPath = [System.IO.Path]::TrimEndingDirectorySeparator($fullPath)
$parent = [System.IO.Path]::GetDirectoryName($fullPath)
if (-not $parent -or -not (Test-Path -LiteralPath $parent -PathType Container)) {
    throw 'The output directory must have an existing parent.'
}
if (Test-Path -LiteralPath $fullPath) { throw 'The output directory already exists.' }
$null = New-Item -Path $fullPath -ItemType Directory

function Get-Entry([string] $RelativePath) {
    $file = Join-Path $fullPath $RelativePath
    $item = Get-Item -LiteralPath $file
    [pscustomobject]@{
        Path = $RelativePath
        Bytes = $item.Length
        SHA256 = (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash
    }
}

$extensions = @('jpg', 'mp4', 'pdf', 'zip', 'xmp', '')
$manifest = @(
    foreach ($source in @('Acceptance-A', 'Acceptance-B')) {
        $groupCount = if ($source -eq 'Acceptance-A') { 80 } else { 20 }
        for ($group = 0; $group -lt $groupCount; $group++) {
            $directory = '{0}/group-{1:D2}/样本' -f $source, $group
            $null = [System.IO.Directory]::CreateDirectory((Join-Path $fullPath $directory))
            for ($index = 0; $index -lt 100; $index++) {
                $extension = $extensions[$index % $extensions.Count]
                $suffix = if ($extension) { ".$extension" } else { '' }
                $relative = '{0}/样本-{1:D3}{2}' -f $directory, $index, $suffix
                $bytes = [System.Text.Encoding]::UTF8.GetBytes("MiruSync fixture: $relative`n")
                $file = [System.IO.File]::Open((Join-Path $fullPath $relative), [System.IO.FileMode]::CreateNew)
                try { $file.Write($bytes, 0, $bytes.Length) } finally { $file.Dispose() }
                Get-Entry $relative
            }
        }
    }
    if ($LargeFileMiB -gt 0) {
        $relative = 'Acceptance-A/large-sample.bin'
        $file = [System.IO.File]::Open((Join-Path $fullPath $relative), [System.IO.FileMode]::CreateNew)
        try {
            $buffer = [byte[]]::new(1MB)
            $random = [System.Random]::new(5123)
            for ($i = 0; $i -lt $LargeFileMiB; $i++) {
                $random.NextBytes($buffer)
                $file.Write($buffer, 0, $buffer.Length)
            }
        } finally { $file.Dispose() }
        Get-Entry $relative
    }
)
$manifest | Export-Csv -LiteralPath (Join-Path $fullPath 'manifest.csv') -Encoding utf8 -NoClobber
Write-Output "Created $($manifest.Count) files in two fixture source trees. Keep manifest.csv outside the selected sources."
