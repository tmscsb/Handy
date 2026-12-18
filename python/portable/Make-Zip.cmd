@echo off
rem Packs this folder (Python libraries included) into a zip you can copy to another PC.
rem   Make-Zip.cmd                  without downloaded models
rem   Make-Zip.cmd -IncludeModels   with models, settings and history
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0make-zip.ps1" %*
echo.
pause
