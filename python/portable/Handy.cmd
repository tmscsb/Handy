@echo off
rem Starts Handy (tray app). Extra options go to Handy, e.g.  Handy.cmd --toggle-transcription
setlocal
call "%~dp0_env.cmd" || (pause & exit /b 1)
start "" "%PYWEXE%" -m handy %*
