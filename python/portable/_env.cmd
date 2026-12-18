@echo off
rem Shared by Handy.cmd and handy-cli.cmd: finds the Python chosen by Setup.cmd and
rem keeps settings, history and models inside this folder.
set "HERE=%~dp0"
set "HANDY_CONFIG_DIR=%HERE%data\config"
set "HANDY_DATA_DIR=%HERE%data"
set "HF_HOME=%HERE%data\huggingface"
set "PYTHONNOUSERSITE=1"
set "PYTHONPATH=%HERE%..\src;%HERE%lib"
set "PYEXE="
if not exist "%HERE%python.txt" goto :nosetup
set /p PYEXE=<"%HERE%python.txt"
if "%PYEXE%"=="runtime" set "PYEXE=%HERE%runtime\python.exe"
if not exist "%PYEXE%" goto :missing
for %%I in ("%PYEXE%") do set "PYWEXE=%%~dpIpythonw.exe"
if not exist "%PYWEXE%" set "PYWEXE=%PYEXE%"
exit /b 0

:nosetup
echo Handy is not set up yet. Double-click Setup.cmd first.
exit /b 1

:missing
echo The Python that Setup.cmd used is gone: %PYEXE%
echo Run Setup.cmd again (add -DownloadPython to keep Python inside this folder).
exit /b 1
