@echo off
title GenBank - Live Pre-Deploy Smoke Test
cd /d "%~dp0"

set "PY_CMD=python"
if exist "%LOCALAPPDATA%\Python\bin\python.exe" set "PY_CMD=%LOCALAPPDATA%\Python\bin\python.exe"
if exist "%LOCALAPPDATA%\Python\pythoncore-3.14-64\python.exe" set "PY_CMD=%LOCALAPPDATA%\Python\pythoncore-3.14-64\python.exe"

set "NO_PAUSE="
set "ARGS="
for %%A in (%*) do (
    if /I "%%~A"=="--no-pause" (
        set "NO_PAUSE=1"
    ) else (
        set "ARGS=%ARGS% %%A"
    )
)

"%PY_CMD%" smoke_test_live.py %ARGS%
set "EXIT_CODE=%ERRORLEVEL%"

if not defined NO_PAUSE pause
exit /b %EXIT_CODE%
