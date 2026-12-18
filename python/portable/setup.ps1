<#
.SYNOPSIS
  Sets Handy up inside this folder. No installer, no admin rights, nothing outside this folder.

.DESCRIPTION
  1. Finds Python 3.10-3.13: a portable runtime\ already in this folder, the -Python you pass,
     the "py" launcher, or python on PATH. With none (or with -DownloadPython) it downloads the
     official "embeddable" Python zip from python.org into runtime\ (just unzipped, not installed).
  2. Installs Handy's libraries into lib\ with pip (--target, so no virtualenv and no admin).
  3. Remembers which Python to use; Handy.cmd starts the app with it.

  Run it again any time to update the libraries. Afterwards the whole folder can be zipped
  (Make-Zip.cmd) and copied to another Windows PC with the same Python version.

.EXAMPLE
  .\Setup.cmd
  .\Setup.cmd -DownloadPython
  .\Setup.cmd -Python "C:\Tools\Python312\python.exe"
#>
param(
    [string]$Python = "",
    [switch]$DownloadPython,
    [string]$PythonVersion = "3.12.10",
    [string]$ProxyUrl = ""
)

$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"   # Invoke-WebRequest is very slow with the progress bar
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$Here    = $PSScriptRoot
$Project = Split-Path $Here -Parent        # the folder with pyproject.toml
$Lib     = Join-Path $Here "lib"
$Runtime = Join-Path $Here "runtime"
$PyFile  = Join-Path $Here "python.txt"

function Say($msg)  { Write-Host "==> $msg" -ForegroundColor Cyan }
function Warn($msg) { Write-Host "    $msg" -ForegroundColor Yellow }

if ($ProxyUrl) { $env:HTTPS_PROXY = $ProxyUrl; $env:HTTP_PROXY = $ProxyUrl }

# Returns "3.12" for a usable 64-bit Python 3.10-3.13, otherwise $null.
function Test-Python([string[]]$cmd) {
    try {
        $exe = $cmd[0]
        $rest = @()
        if ($cmd.Length -gt 1) { $rest = $cmd[1..($cmd.Length - 1)] }
        $out = & $exe @rest -c "import sys,struct;print('%d.%d %d' % (sys.version_info[0], sys.version_info[1], struct.calcsize('P')*8))" 2>$null
        if ($LASTEXITCODE -ne 0 -or -not $out) { return $null }
        $ver, $bits = ($out | Select-Object -Last 1).Trim().Split(" ")
        $minor = [int]$ver.Split(".")[1]
        if ($ver.StartsWith("3.") -and $minor -ge 10 -and $minor -le 13 -and $bits -eq "64") { return $ver }
    } catch { }
    return $null
}

# Full path of the interpreter a command runs (resolves the "py" launcher).
function Resolve-PythonExe([string[]]$cmd) {
    $exe = $cmd[0]
    $rest = @()
    if ($cmd.Length -gt 1) { $rest = $cmd[1..($cmd.Length - 1)] }
    return (& $exe @rest -c "import sys;print(sys.executable)").Trim()
}

function Install-EmbeddedPython {
    Say "Downloading portable Python $PythonVersion from python.org (about 11 MB)"
    $zip = Join-Path $env:TEMP "python-$PythonVersion-embed-amd64.zip"
    Invoke-WebRequest "https://www.python.org/ftp/python/$PythonVersion/python-$PythonVersion-embed-amd64.zip" -OutFile $zip -UseBasicParsing
    if (Test-Path $Runtime) { Remove-Item $Runtime -Recurse -Force }
    Expand-Archive $zip $Runtime
    Remove-Item $zip

    # The embeddable Python ignores PYTHONPATH; its ._pth file decides sys.path.
    $pth = Get-ChildItem $Runtime -Filter "python3*._pth" | Select-Object -First 1
    $zipName = (Get-ChildItem $Runtime -Filter "python3*.zip" | Select-Object -First 1).Name
    Set-Content $pth.FullName -Encoding ASCII -Value @(
        $zipName, ".", "Lib\site-packages", "..\lib", "..\..\src", "import site"
    )

    Say "Installing pip into the portable Python"
    $getpip = Join-Path $Runtime "get-pip.py"
    Invoke-WebRequest "https://bootstrap.pypa.io/get-pip.py" -OutFile $getpip -UseBasicParsing
    & (Join-Path $Runtime "python.exe") $getpip --no-warn-script-location
    if ($LASTEXITCODE -ne 0) { throw "get-pip failed" }
    Remove-Item $getpip
}

# ---- 1. pick a Python -------------------------------------------------------
$pyCmd = $null
$runtimeExe = Join-Path $Runtime "python.exe"
if ($DownloadPython) {
    Install-EmbeddedPython
    $pyCmd = @($runtimeExe)
} elseif ($Python) {
    $pyCmd = @($Python)
} elseif (Test-Path $runtimeExe) {
    $pyCmd = @($runtimeExe)
} else {
    $candidates = @(@("py", "-3.12"), @("py", "-3.13"), @("py", "-3.11"), @("py", "-3.10"),
                    @("python"), @("python3"))
    foreach ($c in $candidates) {
        if (Test-Python $c) { $pyCmd = $c; break }
    }
    if (-not $pyCmd) {
        Warn "No usable Python 3.10-3.13 (64-bit) found on this PC."
        $answer = Read-Host "    Download a portable Python $PythonVersion into this folder? [Y/n]"
        if ($answer -and $answer -notmatch "^[Yy]") {
            throw "Install Python 3.12 for your user (python.org, no admin needed) or pass -Python <path>."
        }
        Install-EmbeddedPython
        $pyCmd = @($runtimeExe)
    }
}

$ver = Test-Python $pyCmd
if (-not $ver) { throw "$($pyCmd -join ' ') is not a 64-bit Python 3.10-3.13." }
$pyExe = Resolve-PythonExe $pyCmd
Say "Using Python $ver at $pyExe"

# ---- 2. libraries into lib\ ---------------------------------------------------
& $pyExe -m pip --version *> $null
if ($LASTEXITCODE -ne 0) {
    Say "pip is missing; bootstrapping it"
    & $pyExe -m ensurepip --user
    if ($LASTEXITCODE -ne 0) { throw "This Python has no pip. Run Setup.cmd -DownloadPython instead." }
}

Say "Installing Handy's libraries into lib\ (a few hundred MB, takes a few minutes)"
if (Test-Path $Lib) { Remove-Item $Lib -Recurse -Force }
$pipArgs = @("-m", "pip", "install", "--target", $Lib, "--upgrade", "--no-warn-script-location",
             "--disable-pip-version-check", "--only-binary", ":all:",
             "-r", (Join-Path $Here "requirements.txt"))
if ($ProxyUrl) { $pipArgs += @("--proxy", $ProxyUrl) }
& $pyExe @pipArgs
if ($LASTEXITCODE -ne 0) {
    throw "pip install failed. Behind a company proxy? Run: .\Setup.cmd -ProxyUrl http://proxy:port"
}
# Handy itself runs straight from ..\src, so editing or updating it needs no reinstall.
if (Test-Path (Join-Path $Lib "bin")) { Remove-Item (Join-Path $Lib "bin") -Recurse -Force }

# ---- 3. remember the interpreter ------------------------------------------------
if ($pyExe.StartsWith($Runtime, [StringComparison]::OrdinalIgnoreCase)) {
    Set-Content $PyFile -Encoding ASCII -Value "runtime"       # relative: survives zipping
} else {
    Set-Content $PyFile -Encoding ASCII -Value $pyExe
}
Set-Content (Join-Path $Here "python-version.txt") -Encoding ASCII -Value $ver

Say "Checking that everything imports"
$env:PYTHONPATH = "$Project\src;$Lib"
& $pyExe -c "import faster_whisper, PySide6, sounddevice, pynput, handy; print('ok')"
if ($LASTEXITCODE -ne 0) { throw "Import check failed (see the error above)." }

Write-Host ""
Say "Done. Start Handy with Handy.cmd (double-click it)."
Write-Host "    Settings, history and models stay in $Here\data"
