@echo off
setlocal enabledelayedexpansion
cd /d "%~dp0"

echo ====================================================================
echo   KidsGuard Pro v6.1 - Windows .exe Builder (PC Agent + Parent PC)
echo ====================================================================
echo.

set "PY_EXE="
set "PY_ARGS="

where python >nul 2>&1
if not errorlevel 1 (
    python -c "import sys; raise SystemExit(0 if sys.version_info >= (3,9) else 1)" >nul 2>&1
    if not errorlevel 1 (
        set "PY_EXE=python"
        goto :found_python
    )
)

where py >nul 2>&1
if not errorlevel 1 (
    py -3 -c "import sys; raise SystemExit(0 if sys.version_info >= (3,9) else 1)" >nul 2>&1
    if not errorlevel 1 (
        set "PY_EXE=py"
        set "PY_ARGS=-3"
        goto :found_python
    )
)

for %%V in (313 312 311 310 39) do (
    if exist "%LOCALAPPDATA%\Programs\Python\Python%%V\python.exe" (
        set "PY_EXE=%LOCALAPPDATA%\Programs\Python\Python%%V\python.exe"
        goto :found_python
    )
    if exist "%ProgramFiles%\Python%%V\python.exe" (
        set "PY_EXE=%ProgramFiles%\Python%%V\python.exe"
        goto :found_python
    )
)

echo [0/4] Python 3.9+ not found. Trying to install Python 3.12 via winget...
where winget >nul 2>&1
if not errorlevel 1 (
    winget install -e --id Python.Python.3.12 --accept-package-agreements --accept-source-agreements --silent
    for %%V in (312 313 311 310) do (
        if exist "%LOCALAPPDATA%\Programs\Python\Python%%V\python.exe" (
            set "PY_EXE=%LOCALAPPDATA%\Programs\Python\Python%%V\python.exe"
            goto :found_python
        )
    )
    where python >nul 2>&1
    if not errorlevel 1 set "PY_EXE=python"
)

:found_python
if "%PY_EXE%"=="" (
    echo [ERROR] Python 3.9+ could not be found or installed automatically.
    echo Please install Python 3.12 from https://www.python.org/downloads/
    echo Make sure to check "Add Python to PATH" and run this script again.
    pause
    exit /b 1
)

echo Found Python: "%PY_EXE%" %PY_ARGS%
echo.

echo [1/4] Installing build dependencies (pillow, pywebview, pyinstaller)...
"%PY_EXE%" %PY_ARGS% -m pip install --upgrade pip
"%PY_EXE%" %PY_ARGS% -m pip install pillow pywebview pyinstaller
if errorlevel 1 (
    echo [ERROR] Failed to install dependencies via pip. Check internet connection.
    pause
    exit /b 1
)

echo.
echo [2/4] Building hosts_blocker.exe (Child PC Agent v6.1)...
echo NOTE: Built without --uac-admin so per-session startup runs silently with no UAC prompts.
"%PY_EXE%" %PY_ARGS% -m PyInstaller --noconfirm --clean --noconsole --onefile --name hosts_blocker hosts_blocker.py
if errorlevel 1 (
    echo [ERROR] Failed to build hosts_blocker.exe.
    pause
    exit /b 1
)

echo.
echo [3/4] Building KidsGuardParent.exe (Parent PC App)...
"%PY_EXE%" %PY_ARGS% -m PyInstaller --noconfirm --clean --noconsole --onefile --name KidsGuardParent kidsguard_parent.py
if errorlevel 1 (
    echo [ERROR] Failed to build KidsGuardParent.exe.
    pause
    exit /b 1
)

powershell -NoProfile -ExecutionPolicy Bypass -Command "Get-ChildItem -Path 'dist\*.exe' -ErrorAction SilentlyContinue | Unblock-File" >nul 2>&1

echo.
echo ====================================================================
echo [4/4] DONE! Both .exe files are ready in the dist\ folder:
if exist "dist\hosts_blocker.exe"   echo   1. dist\hosts_blocker.exe     (Child PC - run once as Administrator)
if exist "dist\KidsGuardParent.exe" echo   2. dist\KidsGuardParent.exe   (Parent PC - normal run)
echo ====================================================================
echo.
if exist "dist" start "" explorer "%~dp0dist"
pause
