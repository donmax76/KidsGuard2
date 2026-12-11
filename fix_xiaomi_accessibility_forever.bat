@echo off
chcp 65001 >nul
title KidsGuard Pro — Вечная защита «Спец. возможностей» Xiaomi после перезагрузки
echo ===========================================================================
echo   KidsGuard Pro — 1-разовая настройка Xiaomi / HyperOS / MIUI (по USB)
echo ===========================================================================
echo.
echo Этот скрипт один раз выдает KidsGuard системное право WRITE_SECURE_SETTINGS,
echo благодаря которому KidsGuard САМ автоматически включает «Спец. возможности»
echo обратно после КАЖДОЙ перезагрузки или разряда телефона Xiaomi!
echo.
echo Подготовка на телефоне ребенка (1 минута):
echo   1. Настройки ^> О телефоне ^> нажмите 7 раз на «Версия MIUI / OS».
echo   2. Настройки ^> Расширенные настройки ^> Для разработчиков:
echo      - Включите «Отладка по USB»
echo      - Включите «Отладка по USB (Настройки безопасности)» (для Xiaomi)
echo   3. Подключите телефон к ПК кабелем USB и нажмите «Разрешить» на экране.
echo.
pause

where adb >nul 2>&1
if errorlevel 1 (
    echo [ОШИБКА] Утилита ADB не найдена в PATH.
    echo Скачайте официальный Android Platform Tools (platform-tools):
    echo https://developer.android.com/tools/releases/platform-tools
    echo Распакуйте его и положите этот файл в папку с adb.exe, затем запустите снова.
    pause
    exit /b 1
)

echo.
echo [1/4] Проверка подключенного телефона...
adb devices
echo.
echo [2/6] Выдача системного права WRITE_SECURE_SETTINGS (тихий GPS и Спецвозможности)...
adb shell pm grant com.aistudio.kidsguard.pvrtqx android.permission.WRITE_SECURE_SETTINGS
if errorlevel 1 (
    echo [ВНИМАНИЕ] Не удалось выдать право! Проверьте, что на Xiaomi включена
    echo «Отладка по USB (Настройки безопасности)» и вы подтвердили запрос на экране.
    pause
    exit /b 1
)

echo [3/6] Выдача разрешений геолокации (GPS + мобильная сеть / Wi-Fi в фоне)...
adb shell pm grant com.aistudio.kidsguard.pvrtqx android.permission.ACCESS_FINE_LOCATION 2>nul
adb shell pm grant com.aistudio.kidsguard.pvrtqx android.permission.ACCESS_COARSE_LOCATION 2>nul
adb shell pm grant com.aistudio.kidsguard.pvrtqx android.permission.ACCESS_BACKGROUND_LOCATION 2>nul

echo [4/6] Исключение KidsGuard из спящего режима Doze...
adb shell dumpsys deviceidle whitelist +com.aistudio.kidsguard.pvrtqx

echo [5/6] Принудительное включение «Спец. возможностей» прямо сейчас...
adb shell settings put secure enabled_accessibility_services com.aistudio.kidsguard.pvrtqx/com.example.service.KidsGuardAccessibilityService
adb shell settings put secure accessibility_enabled 1

echo [6/6] (Опционально) Включение Device Owner для 0 мс заморозки программ на уровне ОС...
echo       Работает, если на телефоне временно удалены Google/Mi аккаунты.
adb shell dpm set-device-owner com.aistudio.kidsguard.pvrtqx/com.example.admin.KidsGuardDeviceAdminReceiver 2>nul
if errorlevel 1 (
    echo       [ИНФО] Device Owner пропущен (на телефоне есть аккаунты) — работает предпусковой перехват 0 мс.
) else (
    echo       [OK] Device Owner АКТИВИРОВАН! Запрещённые программы замораживаются самой ОС Android!
)

echo.
echo ===========================================================================
echo   ГОТОВО! Теперь KidsGuard будет САМ:
echo   - тихо включать и выключать GPS физически (даже при выключенном экране);
echo   - определять координаты по мобильной сети / Wi-Fi, когда спутники недоступны;
echo   - восстанавливать «Спец. возможности» после перезагрузки Xiaomi;
echo   - блокировать запрещённые программы мгновенно (0 мс).
echo   Отладку по USB можно выключить обратно.
echo ===========================================================================
pause
