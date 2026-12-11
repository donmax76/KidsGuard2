@echo off
setlocal enabledelayedexpansion
cd /d "%~dp0"

if exist "dist\KidsGuardParent.exe" (
    start "" "dist\KidsGuardParent.exe"
    exit /b 0
)

set "PY_EXE="
where pythonw >nul 2>&1
if not errorlevel 1 (
    set "PY_EXE=pythonw"
    goto :launch_py
)

where python >nul 2>&1
if not errorlevel 1 (
    set "PY_EXE=python"
    goto :launch_py
)

for %%V in (313 312 311 310 39) do (
    if exist "%LOCALAPPDATA%\Programs\Python\Python%%V\pythonw.exe" (
        set "PY_EXE=%LOCALAPPDATA%\Programs\Python\Python%%V\pythonw.exe"
        goto :launch_py
    )
    if exist "%LOCALAPPDATA%\Programs\Python\Python%%V\python.exe" (
        set "PY_EXE=%LOCALAPPDATA%\Programs\Python\Python%%V\python.exe"
        goto :launch_py
    )
)

echo [ERROR] Python not found. Run build_windows_exes.bat first to install Python and build KidsGuardParent.exe.
pause
exit /b 1

:launch_py
start "" "%PY_EXE%" "%~dp0kidsguard_parent.py"
exit /b 0
