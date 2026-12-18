@echo off
rem Handy's command line in this console, e.g.
rem   handy-cli.cmd transcribe memo.m4a --language en --language hu
rem   handy-cli.cmd models list
rem   handy-cli.cmd --debug            (run the app with its log in this window)
setlocal
call "%~dp0_env.cmd" || exit /b 1
"%PYEXE%" -m handy %*
