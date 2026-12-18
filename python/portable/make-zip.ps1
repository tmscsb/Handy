<#
.SYNOPSIS
  Zips Handy, ready to run: unzip anywhere and double-click portable\Handy.cmd.
  Run Setup.cmd first so lib\ (and runtime\, if you chose -DownloadPython) are filled.
#>
param([switch]$IncludeModels, [string]$Output = "")

$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem

$Here    = $PSScriptRoot
$Project = Split-Path $Here -Parent
if (-not (Test-Path (Join-Path $Here "lib"))) { throw "Run Setup.cmd first." }
if (-not $Output) {
    $ver = "py"
    $verFile = Join-Path $Here "python-version.txt"
    if (Test-Path $verFile) { $ver = "py" + (Get-Content $verFile).Trim().Replace(".", "") }
    $kind = "system-python"
    if (Test-Path (Join-Path $Here "runtime\python.exe")) { $kind = "with-python" }
    $Output = Join-Path (Split-Path $Project -Parent) "Handy-portable-win64-$ver-$kind.zip"
}
if (Test-Path $Output) { Remove-Item $Output }

$skipDirs = @(".venv", ".git", "__pycache__", ".pytest_cache", "dist", "build")
if (-not $IncludeModels) { $skipDirs += "data" }

$root = (Resolve-Path $Project).Path.TrimEnd("\")
$zip = [System.IO.Compression.ZipFile]::Open($Output, "Create")
$count = 0
try {
    Get-ChildItem $root -Recurse -File -Force | ForEach-Object {
        $rel = $_.FullName.Substring($root.Length + 1)
        foreach ($part in $rel.Split("\")) { if ($skipDirs -contains $part) { return } }
        if ($rel -like "*.egg-info*") { return }
        [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $zip, $_.FullName, "Handy\" + $rel, "Optimal")
        $count++
    }
} finally { $zip.Dispose() }

$size = [math]::Round((Get-Item $Output).Length / 1MB)
Write-Host "==> $Output ($count files, $size MB)" -ForegroundColor Cyan
Write-Host "    On the other PC: unzip it and double-click Handy\portable\Handy.cmd"
if (-not (Test-Path (Join-Path $Here "runtime\python.exe"))) {
    Write-Host "    That PC needs the same Python version installed (see portable\python-version.txt)," -ForegroundColor Yellow
    Write-Host "    or run Setup.cmd there once. Use Setup.cmd -DownloadPython here to bundle Python." -ForegroundColor Yellow
}
