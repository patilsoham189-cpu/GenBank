@echo off
title GenBank - Automated Full-Stack Test Runner
cd /d "%~dp0"

echo ======================================================================
echo                GENBANK AUTOMATED TEST SUITE RUNNER
echo ======================================================================
echo.

:: Detect active Python runtime
set "PY_CMD=python"
if exist "%LOCALAPPDATA%\Python\bin\python.exe" set "PY_CMD=%LOCALAPPDATA%\Python\bin\python.exe"
if exist "%LOCALAPPDATA%\Python\pythoncore-3.14-64\python.exe" set "PY_CMD=%LOCALAPPDATA%\Python\pythoncore-3.14-64\python.exe"

echo [1/2] Running FastAPI OTP Microservice Tests (pytest)...
pushd Auth-Service
"%PY_CMD%" -m pytest -v
set "PY_STATUS=%ERRORLEVEL%"
popd
if %PY_STATUS% NEQ 0 (
    echo.
    echo [FAILED] Python OTP Microservice tests failed with exit code %PY_STATUS%.
    if /I not "%~1"=="--no-pause" pause
    exit /b %PY_STATUS%
)

echo.
echo [2/2] Running Spring Boot Unit, Security ^& MockMvc Integration Tests...
call mvnw.cmd test
set "JAVA_STATUS=%ERRORLEVEL%"
if %JAVA_STATUS% NEQ 0 (
    echo.
    echo [FAILED] Spring Boot test suite failed with exit code %JAVA_STATUS%.
    if /I not "%~1"=="--no-pause" pause
    exit /b %JAVA_STATUS%
)

echo.
echo ======================================================================
echo   ALL AUTOMATED TESTS PASSED (FastAPI OTP + Spring Boot Core Bank)
echo ======================================================================
if /I not "%~1"=="--no-pause" pause
exit /b 0
