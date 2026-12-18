@echo off
rem Double-click to set Handy up in this folder (no admin needed).
rem Options are passed on, e.g.  Setup.cmd -DownloadPython   or   Setup.cmd -ProxyUrl http://proxy:8080
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0setup.ps1" %*
echo.
pause
