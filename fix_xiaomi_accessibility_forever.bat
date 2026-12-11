@echo off
title KidsGuard Pro - Xiaomi / Android 1-Time USB Setup (Silent GPS + Accessibility)
echo ===========================================================================
echo   KidsGuard Pro - 1-Time USB Setup for Child Phone (Xiaomi / HyperOS / MIUI)
echo ===========================================================================
echo.
echo This script grants KidsGuard WRITE_SECURE_SETTINGS and background location
echo permissions once over USB, so KidsGuard can:
echo   - Silently toggle physical GPS ON/OFF even when screen is locked;
echo   - Auto-restore Accessibility Service after every Xiaomi reboot;
echo   - Track via GPS + mobile network / Wi-Fi indoors.
echo.
echo Preparation on the child phone (1 minute):
echo   1. Settings ^> About phone ^> tap MIUI / HyperOS version 7 times.
echo   2. Settings ^> Additional settings ^> Developer options:
echo      - Enable "USB debugging"
echo      - Enable "USB debugging (Security settings)" (Xiaomi required)
echo   3. Connect the phone via USB cable and tap "Allow" on the phone screen.
echo.
pause

where adb >nul 2>&1
if errorlevel 1 (
    echo [ERROR] adb.exe not found in PATH.
    echo Download Android Platform Tools from:
    echo https://developer.android.com/tools/releases/platform-tools
    echo Extract it, put this .bat file in the folder with adb.exe, and run again.
    pause
    exit /b 1
)

echo.
echo [1/6] Checking connected phone...
adb devices
echo.
echo [2/6] Granting WRITE_SECURE_SETTINGS (silent GPS toggle + Accessibility recovery)...
adb shell pm grant com.aistudio.kidsguard.pvrtqx android.permission.WRITE_SECURE_SETTINGS
if errorlevel 1 (
    echo [WARNING] Failed to grant WRITE_SECURE_SETTINGS.
    echo Check that "USB debugging (Security settings)" is enabled on Xiaomi
    echo and you tapped Allow on the phone screen.
    pause
    exit /b 1
)

echo [3/6] Granting location permissions (GPS + Mobile Network / Wi-Fi in background)...
adb shell pm grant com.aistudio.kidsguard.pvrtqx android.permission.ACCESS_FINE_LOCATION 2>nul
adb shell pm grant com.aistudio.kidsguard.pvrtqx android.permission.ACCESS_COARSE_LOCATION 2>nul
adb shell pm grant com.aistudio.kidsguard.pvrtqx android.permission.ACCESS_BACKGROUND_LOCATION 2>nul

echo [4/6] Whitelisting KidsGuard from Doze battery sleep...
adb shell dumpsys deviceidle whitelist +com.aistudio.kidsguard.pvrtqx

echo [5/6] Enabling KidsGuard Accessibility Service right now...
adb shell settings put secure enabled_accessibility_services com.aistudio.kidsguard.pvrtqx/com.example.service.KidsGuardAccessibilityService
adb shell settings put secure accessibility_enabled 1

echo [6/6] (Optional) Attempting Device Owner activation (only works if no accounts)...
adb shell dpm set-device-owner com.aistudio.kidsguard.pvrtqx/com.example.admin.KidsGuardDeviceAdminReceiver 2>nul
if errorlevel 1 (
    echo       [INFO] Device Owner skipped (accounts present on device) - standard mode active.
) else (
    echo       [OK] Device Owner ACTIVATED!
)

echo.
echo ===========================================================================
echo   DONE! KidsGuard will now automatically:
echo   - Silently switch physical GPS ON/OFF remotely (even with screen off);
echo   - Use mobile network / Wi-Fi positioning when satellites are unavailable;
echo   - Keep Accessibility Service enabled across Xiaomi reboots.
echo   You can safely turn off USB debugging now.
echo ===========================================================================
pause
