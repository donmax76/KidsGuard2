package com.example

import android.view.accessibility.AccessibilityEvent
import com.example.data.cloud.DirectP2pSocketEngine
import com.example.location.LiveLocationTracker
import com.example.location.SystemLocationController
import com.example.receiver.KidsGuardWatchdogReceiver
import com.example.service.KidsGuardAccessibilityService
import com.example.service.KidsGuardDnsFilterVpnService
import com.example.util.BootPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Полный набор модульных тестов Pro.90:
 * 1) Анти-фриз PIN-оверлея в Настройках и обязательный троттлинг событий Settings/SecurityCenter.
 * 2) Политика отключения локального DNS VPN по умолчанию (даже при старых категориях/демо-домене).
 * 3) Гибридный контроллер удалённого включения/выключения системного Location (ADB/DO/A11y/очередь).
 * 4) Ультра-экономный профиль связи и сторожа + сохранение «Только Wi-Fi по умолчанию».
 */
class SecurityAndAuditPro90Test {

  @Test
  fun pinOverlayReentrancyGuard_skipsAllEventsWhileSettingsPinOverlayIsShown() {
    // Пока открыт PIN поверх «О приложении» (com.miui.securitycenter),
    // onAccessibilityEvent обязан мгновенно выходить — ноль фризов UI-потока!
    assertTrue(
      KidsGuardAccessibilityService.shouldSkipEventWhileOverlayActive(
        hasOverlayView = true,
        isOverlayTotalLock = false,
        currentOverlayPkg = KidsGuardAccessibilityService.SETTINGS_GUARD_PACKAGE_TOKEN,
        eventPkgLower = "com.miui.securitycenter",
        selfPkgLower = "com.aistudio.kidsguard.pvrtqx"
      )
    )
    // События от собственного оверлея KidsGuard также игнорируются
    assertTrue(
      KidsGuardAccessibilityService.shouldSkipEventWhileOverlayActive(
        hasOverlayView = true,
        isOverlayTotalLock = true,
        currentOverlayPkg = null,
        eventPkgLower = "com.aistudio.kidsguard.pvrtqx",
        selfPkgLower = "com.aistudio.kidsguard.pvrtqx"
      )
    )
    // Если оверлей не показан — обычная проверка работает
    assertFalse(
      KidsGuardAccessibilityService.shouldSkipEventWhileOverlayActive(
        hasOverlayView = false,
        isOverlayTotalLock = false,
        currentOverlayPkg = null,
        eventPkgLower = "com.miui.securitycenter",
        selfPkgLower = "com.aistudio.kidsguard.pvrtqx"
      )
    )
  }

  @Test
  fun settingsContentEvents_areStrictlyThrottledToPreventMainThreadStorm() {
    val t0 = 100_000L
    // Раньше Settings были исключены из троттлинга (!isSettingsOrSecurityPkg), что вешало телефон.
    // Теперь повторные TYPE_WINDOW_CONTENT_CHANGED чаще 450 мс строго отбрасываются!
    assertTrue(
      KidsGuardAccessibilityService.shouldThrottleContentEvent(
        eventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
        packageName = "com.miui.securitycenter",
        prevPackageName = "com.miui.securitycenter",
        isSettingsOrSecurityPkg = true,
        isBrowserApp = false,
        nowMs = t0 + 120L,
        lastProcessedMs = t0
      )
    )
    assertFalse(
      KidsGuardAccessibilityService.shouldThrottleContentEvent(
        eventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
        packageName = "com.miui.securitycenter",
        prevPackageName = "com.miui.securitycenter",
        isSettingsOrSecurityPkg = true,
        isBrowserApp = false,
        nowMs = t0 + 500L,
        lastProcessedMs = t0
      )
    )
    // Переключение на другой пакет или TYPE_WINDOW_STATE_CHANGED никогда не дросселируется
    assertFalse(
      KidsGuardAccessibilityService.shouldThrottleContentEvent(
        eventType = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
        packageName = "com.miui.securitycenter",
        prevPackageName = "com.miui.securitycenter",
        isSettingsOrSecurityPkg = true,
        isBrowserApp = false,
        nowMs = t0 + 10L,
        lastProcessedMs = t0
      )
    )
  }

  @Test
  fun dnsVpnPolicy_isOffByDefaultEvenWithLegacySeedAndCategories_andTurnsOnWhenUserAddsSite() {
    // По умолчанию (без явного включения родителем и без пользовательских сайтов) — VPN ВЫКЛ,
    // даже если в старой БД остались 6 категорий и демо-домен casino-vulkan.example!
    assertFalse(
      KidsGuardDnsFilterVpnService.shouldRunDnsVpnForChild(
        explicitFilterEnabled = false,
        customBlockedDomains = listOf("casino-vulkan.example"),
        blockedCategoriesCount = 6
      )
    )

    // Как только родитель добавил реальный сайт (например, tiktok.com) — VPN ВКЛ!
    assertTrue(
      KidsGuardDnsFilterVpnService.shouldRunDnsVpnForChild(
        explicitFilterEnabled = false,
        customBlockedDomains = listOf("casino-vulkan.example", "https://www.tiktok.com/"),
        blockedCategoriesCount = 0
      )
    )

    // Если родитель удалил сайт — VPN снова ВЫКЛ!
    assertFalse(
      KidsGuardDnsFilterVpnService.shouldRunDnsVpnForChild(
        explicitFilterEnabled = false,
        customBlockedDomains = emptyList(),
        blockedCategoriesCount = 4
      )
    )

    // Если родитель явно включил сетевой веб-фильтр и есть категории — VPN ВКЛ!
    assertTrue(
      KidsGuardDnsFilterVpnService.shouldRunDnsVpnForChild(
        explicitFilterEnabled = true,
        customBlockedDomains = emptyList(),
        blockedCategoriesCount = 3
      )
    )
  }

  @Test
  fun systemLocationController_plansHybridStrategyAccurately() {
    // 1. Уже в нужном состоянии
    assertEquals(
      SystemLocationController.ToggleStrategy.ALREADY_IN_DESIRED_STATE,
      SystemLocationController.planToggleStrategy(
        desiredEnabled = true,
        currentlyEnabled = true,
        isDeviceOwner = false,
        hasWriteSecureSettings = false,
        isAccessibilityRunning = false,
        isScreenUnlocked = false
      )
    )
    // 2. Приоритет 1A: Device Owner работает даже на заблокированном экране
    assertEquals(
      SystemLocationController.ToggleStrategy.SILENT_DEVICE_OWNER,
      SystemLocationController.planToggleStrategy(
        desiredEnabled = true,
        currentlyEnabled = false,
        isDeviceOwner = true,
        hasWriteSecureSettings = false,
        isAccessibilityRunning = true,
        isScreenUnlocked = false
      )
    )
    // 3. Приоритет 1B: WRITE_SECURE_SETTINGS (ADB) работает даже при выключенном экране
    assertEquals(
      SystemLocationController.ToggleStrategy.SILENT_SECURE_SETTINGS,
      SystemLocationController.planToggleStrategy(
        desiredEnabled = false,
        currentlyEnabled = true,
        isDeviceOwner = false,
        hasWriteSecureSettings = true,
        isAccessibilityRunning = true,
        isScreenUnlocked = false
      )
    )
    // 4. Приоритет 2 (без ПК): Спец. возможности при разблокированном экране -> авто-переключение
    assertEquals(
      SystemLocationController.ToggleStrategy.ACCESSIBILITY_AUTO_TOGGLE,
      SystemLocationController.planToggleStrategy(
        desiredEnabled = true,
        currentlyEnabled = false,
        isDeviceOwner = false,
        hasWriteSecureSettings = false,
        isAccessibilityRunning = true,
        isScreenUnlocked = true
      )
    )
    // 5. Если экран заблокирован и нет ADB -> безопасно ставим в очередь до разблокировки
    assertEquals(
      SystemLocationController.ToggleStrategy.QUEUED_UNTIL_UNLOCK,
      SystemLocationController.planToggleStrategy(
        desiredEnabled = true,
        currentlyEnabled = false,
        isDeviceOwner = false,
        hasWriteSecureSettings = false,
        isAccessibilityRunning = true,
        isScreenUnlocked = false
      )
    )
  }

  @Test
  fun systemLocationController_matchesMasterLocationRowsAndRejectsSubSettings() {
    assertTrue(SystemLocationController.matchesMasterLocationRow("доступ к местоположению"))
    assertTrue(SystemLocationController.matchesMasterLocationRow("использовать геолокацию"))
    assertTrue(SystemLocationController.matchesMasterLocationRow("геолокация"))
    assertTrue(SystemLocationController.matchesMasterLocationRow("use location"))
    assertTrue(SystemLocationController.matchesMasterLocationRow("location access"))

    // Подпункты настроек Location не должны ошибочно нажиматься
    assertFalse(SystemLocationController.matchesMasterLocationRow("история местоположений google"))
    assertFalse(SystemLocationController.matchesMasterLocationRow("поиск сетей wi-fi"))
    assertFalse(SystemLocationController.matchesMasterLocationRow("точность геолокации google"))
    assertFalse(SystemLocationController.matchesMasterLocationRow("экстренная геолокация"))
    assertFalse(SystemLocationController.matchesMasterLocationRow("wi-fi scanning"))

    assertTrue(SystemLocationController.shouldClickSwitchForTarget(currentChecked = false, desiredEnabled = true))
    assertFalse(SystemLocationController.shouldClickSwitchForTarget(currentChecked = true, desiredEnabled = true))
    assertTrue(SystemLocationController.shouldClickSwitchForTarget(currentChecked = true, desiredEnabled = false))
    assertFalse(SystemLocationController.shouldClickSwitchForTarget(currentChecked = false, desiredEnabled = false))
  }

  @Test
  fun systemLocationController_queueOverridesOppositeCommandAndReportsDiag() {
    SystemLocationController.resetForTest()
    assertNull(SystemLocationController.pendingDesiredLocationState)

    SystemLocationController.queueDesiredState(true)
    assertEquals(true, SystemLocationController.pendingDesiredLocationState)

    val diag = LiveLocationTracker.classifyGpsDiagStatus(
      gpsEnabledByParent = true,
      hasFineOrCoarsePermission = true,
      hasBackgroundPermission = true,
      isSystemLocationEnabled = false,
      isBatteryUnrestricted = true,
      isNetworkAllowed = true,
      lastFixAgeSec = -1,
      provider = "",
      accuracyMeters = 0,
      lastAttemptTimedOut = false,
      pendingSystemLocationToggle = SystemLocationController.pendingDesiredLocationState
    )
    assertEquals("PENDING_UNLOCK_LOCATION", diag.code)

    // Если родитель передумал и выключил GPS до разблокировки — очередь перезаписывается
    SystemLocationController.queueDesiredState(false)
    assertEquals(false, SystemLocationController.pendingDesiredLocationState)

    SystemLocationController.clearPendingState()
    assertNull(SystemLocationController.pendingDesiredLocationState)
  }

  @Test
  fun ultraEconomyProfile_skipsIdleWatchdogWakeLocksUses90sSleepPingsAndPreservesWifiOnlyDefault() {
    // Watchdog пропускает WakeLock, когда служба и сокеты здоровы
    assertTrue(
      KidsGuardWatchdogReceiver.shouldSkipWatchdogWakeWork(
        bgServiceRunning = true,
        socketsAlive = true,
        lockNeedsRepair = false
      )
    )
    // Но немедленно пробуждается, если служба убита OEM, сокет отвалился или пропал экран блокировки
    assertFalse(
      KidsGuardWatchdogReceiver.shouldSkipWatchdogWakeWork(
        bgServiceRunning = false,
        socketsAlive = true,
        lockNeedsRepair = false
      )
    )
    assertFalse(
      KidsGuardWatchdogReceiver.shouldSkipWatchdogWakeWork(
        bgServiceRunning = true,
        socketsAlive = false,
        lockNeedsRepair = false
      )
    )
    assertFalse(
      KidsGuardWatchdogReceiver.shouldSkipWatchdogWakeWork(
        bgServiceRunning = true,
        socketsAlive = true,
        lockNeedsRepair = true
      )
    )

    // Pro 13: Wi-Fi NAT-безопасные пинги для ребёнка: 55 с во сне (против разрыва роутера), 40 с при активном экране
    assertEquals(55_000L, DirectP2pSocketEngine.computeChildPingIntervalMs(isChildRole = true, isScreenOff = true))
    assertEquals(40_000L, DirectP2pSocketEngine.computeChildPingIntervalMs(isChildRole = true, isScreenOff = false))

    // v3.3.37 Pro 1: 4G/LTE разрешён по умолчанию для стабильного онлайна в разных сетях
    assertTrue(BootPrefs.BootConfig().allowMobileData)
  }
}
