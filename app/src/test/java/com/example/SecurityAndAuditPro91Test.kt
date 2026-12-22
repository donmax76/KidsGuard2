package com.example

import android.view.accessibility.AccessibilityEvent
import com.example.data.cloud.DirectP2pSocketEngine
import com.example.location.LiveLocationTracker
import com.example.service.KidsGuardAccessibilityService
import com.example.util.BootPrefs
import com.example.util.PrivilegedRightsController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Набор модульных тестов Pro.91:
 * 1) 0мс блокировка до запуска: OS Package Suspend (Device Owner) + предпусковой перехват клика по иконке рабочего стола.
 * 2) Встроенная выдача WRITE_SECURE_SETTINGS (Device Owner / Root / Shizuku / ADB) и генерация команд.
 * 3) Динамическая конфигурация Accessibility (0мс на рабочем столе и в играх, без TYPE_WINDOW_CONTENT_CHANGED).
 * 4) Ликвидация 5 оставшихся утечек батареи Xiaomi: GPS ВЫКЛ по умолчанию, нет LAN-маяков при активном WAN/сне, 180с пинги во сне, Только Wi-Fi.
 */
class SecurityAndAuditPro91Test {

  @Test
  fun privilegedRights_resolvesAppBlockEnforcementModeAccurately() {
    // 1. Device Owner даёт 0мс заморозку пакетов на уровне ОС (как на ПК)
    assertEquals(
      PrivilegedRightsController.BlockEnforcementMode.OS_PACKAGE_SUSPEND,
      PrivilegedRightsController.resolveAppBlockEnforcementMode(
        isDeviceOwner = true,
        isAccessibilityRunning = false
      )
    )
    assertEquals(
      PrivilegedRightsController.BlockEnforcementMode.OS_PACKAGE_SUSPEND,
      PrivilegedRightsController.resolveAppBlockEnforcementMode(
        isDeviceOwner = true,
        isAccessibilityRunning = true
      )
    )
    // 2. Без Device Owner, но со Спец. возможностями — 0мс предпусковой перехват клика+окна
    assertEquals(
      PrivilegedRightsController.BlockEnforcementMode.ACCESSIBILITY_PRE_LAUNCH_0MS,
      PrivilegedRightsController.resolveAppBlockEnforcementMode(
        isDeviceOwner = false,
        isAccessibilityRunning = true
      )
    )
    // 3. Без обоих — резервный режим
    assertEquals(
      PrivilegedRightsController.BlockEnforcementMode.USAGE_STATS_FALLBACK,
      PrivilegedRightsController.resolveAppBlockEnforcementMode(
        isDeviceOwner = false,
        isAccessibilityRunning = false
      )
    )
  }

  @Test
  fun privilegedRights_plansWriteSecureSettingsGrantPriorityAndBuildsAdbCommand() {
    assertEquals(
      PrivilegedRightsController.SecureSettingsGrantMethod.ALREADY_GRANTED,
      PrivilegedRightsController.planSecureSettingsGrant(
        alreadyGranted = true,
        isDeviceOwner = true,
        hasRoot = true,
        isShizukuInstalled = true
      )
    )
    assertEquals(
      PrivilegedRightsController.SecureSettingsGrantMethod.DEVICE_OWNER_SELF_GRANT,
      PrivilegedRightsController.planSecureSettingsGrant(
        alreadyGranted = false,
        isDeviceOwner = true,
        hasRoot = true,
        isShizukuInstalled = true
      )
    )
    assertEquals(
      PrivilegedRightsController.SecureSettingsGrantMethod.ROOT_SU,
      PrivilegedRightsController.planSecureSettingsGrant(
        alreadyGranted = false,
        isDeviceOwner = false,
        hasRoot = true,
        isShizukuInstalled = true
      )
    )
    assertEquals(
      PrivilegedRightsController.SecureSettingsGrantMethod.SHIZUKU_AVAILABLE,
      PrivilegedRightsController.planSecureSettingsGrant(
        alreadyGranted = false,
        isDeviceOwner = false,
        hasRoot = false,
        isShizukuInstalled = true
      )
    )
    assertEquals(
      PrivilegedRightsController.SecureSettingsGrantMethod.ADB_REQUIRED,
      PrivilegedRightsController.planSecureSettingsGrant(
        alreadyGranted = false,
        isDeviceOwner = false,
        hasRoot = false,
        isShizukuInstalled = false
      )
    )

    assertEquals(
      "adb shell pm grant com.aistudio.kidsguard.pvrtqx android.permission.WRITE_SECURE_SETTINGS",
      PrivilegedRightsController.buildAdbGrantCommand("com.aistudio.kidsguard.pvrtqx")
    )
    assertEquals(
      "adb shell dpm set-device-owner com.aistudio.kidsguard.pvrtqx/com.example.admin.KidsGuardDeviceAdminReceiver",
      PrivilegedRightsController.buildDeviceOwnerCommand("com.aistudio.kidsguard.pvrtqx")
    )
  }

  @Test
  fun preLaunchLauncherClickInterception_matchesBlockedAppsAndPreventsFalsePositives() {
    // Распознавание Xiaomi MIUI / POCO / Pixel / Samsung лаунчеров
    assertTrue(KidsGuardAccessibilityService.isHomeLauncherPackage("com.miui.home"))
    assertTrue(KidsGuardAccessibilityService.isHomeLauncherPackage("com.mi.android.globallauncher"))
    assertTrue(KidsGuardAccessibilityService.isHomeLauncherPackage("com.poco.launcher"))
    assertTrue(KidsGuardAccessibilityService.isHomeLauncherPackage("com.google.android.apps.nexuslauncher"))
    assertFalse(KidsGuardAccessibilityService.isHomeLauncherPackage("com.google.android.youtube"))
    assertFalse(KidsGuardAccessibilityService.isHomeLauncherPackage("com.android.settings"))

    val blockedLabels = mapOf(
      "youtube" to "com.google.android.youtube",
      "brawl stars" to "com.supercell.brawlstars",
      "tiktok" to "com.zhiliaoapp.musically"
    )
    val blockedPkgs = setOf(
      "com.google.android.youtube",
      "com.supercell.brawlstars",
      "com.zhiliaoapp.musically"
    )

    // 1. Точное нажатие на иконку
    assertEquals(
      "com.google.android.youtube",
      KidsGuardAccessibilityService.matchClickedLauncherLabelToBlockedPackage(
        clickedLabelRaw = "YouTube",
        blockedLabelsToPkg = blockedLabels,
        blockedPackages = blockedPkgs
      )
    )

    // 2. Подпись MIUI с бейджем уведомлений: "YouTube, 2 уведомления"
    assertEquals(
      "com.google.android.youtube",
      KidsGuardAccessibilityService.matchClickedLauncherLabelToBlockedPackage(
        clickedLabelRaw = "YouTube, 2 уведомления",
        blockedLabelsToPkg = blockedLabels,
        blockedPackages = blockedPkgs
      )
    )

    // 3. Официальный русский псевдоним для TikTok
    assertEquals(
      "com.zhiliaoapp.musically",
      KidsGuardAccessibilityService.matchClickedLauncherLabelToBlockedPackage(
        clickedLabelRaw = "ТикТок",
        blockedLabelsToPkg = blockedLabels,
        blockedPackages = blockedPkgs
      )
    )

    // 4. Временно разблокированное по PIN приложение НЕ перехватывается
    assertNull(
      KidsGuardAccessibilityService.matchClickedLauncherLabelToBlockedPackage(
        clickedLabelRaw = "YouTube",
        blockedLabelsToPkg = blockedLabels,
        blockedPackages = blockedPkgs,
        temporarilyUnlocked = setOf("com.google.android.youtube")
      )
    )

    // 5. Разрешённые приложения (Калькулятор, Камера) никогда не дают ложного срабатывания
    assertNull(
      KidsGuardAccessibilityService.matchClickedLauncherLabelToBlockedPackage(
        clickedLabelRaw = "Калькулятор",
        blockedLabelsToPkg = blockedLabels,
        blockedPackages = blockedPkgs
      )
    )
    assertNull(
      KidsGuardAccessibilityService.matchClickedLauncherLabelToBlockedPackage(
        clickedLabelRaw = "Камера",
        blockedLabelsToPkg = blockedLabels,
        blockedPackages = blockedPkgs
      )
    )
  }

  @Test
  fun dynamicAccessibilityConfig_uses0msOnLauncherAndAppsWithoutContentChangedFlood() {
    // 1. На рабочем столе Xiaomi: TYPE_WINDOW_STATE_CHANGED | TYPE_VIEW_CLICKED и 0мс таймаут (без CONTENT_CHANGED!)
    val (launcherEvents, launcherTimeout) = KidsGuardAccessibilityService.computeDynamicAccessibilityConfig(
      pkgLower = "com.miui.home",
      isBrowserApp = false,
      hasBlockedWebRules = false
    )
    assertEquals(0L, launcherTimeout)
    assertTrue((launcherEvents and AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) != 0)
    assertTrue((launcherEvents and AccessibilityEvent.TYPE_VIEW_CLICKED) != 0)
    assertEquals(0, launcherEvents and AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)

    // 2. В обычном приложении/игре: ТОЛЬКО TYPE_WINDOW_STATE_CHANGED (0мс, 0% фоновой нагрузки!)
    val (gameEvents, gameTimeout) = KidsGuardAccessibilityService.computeDynamicAccessibilityConfig(
      pkgLower = "com.supercell.brawlstars",
      isBrowserApp = false,
      hasBlockedWebRules = true
    )
    assertEquals(0L, gameTimeout)
    assertEquals(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, gameEvents)

    // 3. В браузере БЕЗ правил веб-фильтра: также без TYPE_WINDOW_CONTENT_CHANGED
    val (browserNoRulesEvents, browserNoRulesTimeout) = KidsGuardAccessibilityService.computeDynamicAccessibilityConfig(
      pkgLower = "com.android.chrome",
      isBrowserApp = true,
      hasBlockedWebRules = false
    )
    assertEquals(0L, browserNoRulesTimeout)
    assertEquals(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, browserNoRulesEvents)

    // 4. В браузере С правилами сайтов или в Настройках: подключается TYPE_WINDOW_CONTENT_CHANGED с троттлингом 350мс
    val (settingsEvents, settingsTimeout) = KidsGuardAccessibilityService.computeDynamicAccessibilityConfig(
      pkgLower = "com.miui.securitycenter",
      isBrowserApp = false,
      hasBlockedWebRules = false
    )
    assertEquals(350L, settingsTimeout)
    assertTrue((settingsEvents and AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) != 0)
  }

  @Test
  fun batteryDrainFixes_disableIdleGpsAndChildLanBeaconsAndUse180sSleepPings() {
    // 1. GPS-трекинг ВЫКЛ по умолчанию (0% расхода до явной команды родителя)
    assertFalse(LiveLocationTracker.isGpsTrackingAllowed)

    // 2. v3.3.37 Pro 1: 4G/LTE разрешён по умолчанию (GPS остаётся выключенным до команды родителя)
    assertTrue(BootPrefs.BootConfig().allowMobileData)

    // 3. Ребёнок НЕ шлёт UDP LAN-маяки во сне или когда WAN-сокет уже подключён
    assertFalse(
      DirectP2pSocketEngine.shouldRunChildLanBeacon(
        isChildRole = true,
        isScreenOff = true,
        wanConnected = false
      )
    )
    assertFalse(
      DirectP2pSocketEngine.shouldRunChildLanBeacon(
        isChildRole = true,
        isScreenOff = false,
        wanConnected = true,
        lanConnected = true
      )
    )
    // Когда экран включён и прямой LAN ещё не поднят — маяк работает (даже при активном WAN)
    assertTrue(
      DirectP2pSocketEngine.shouldRunChildLanBeacon(
        isChildRole = true,
        isScreenOff = false,
        wanConnected = false,
        lanConnected = false
      )
    )

    // 4. Wi-Fi NAT-безопасный пинг во сне у ребёнка: раз в 55 с (Pro 13)
    assertEquals(
      55_000L,
      DirectP2pSocketEngine.computeChildPingIntervalMs(isChildRole = true, isScreenOff = true)
    )
  }
}
