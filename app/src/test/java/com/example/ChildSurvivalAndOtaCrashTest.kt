package com.example

import android.app.Service
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.example.data.cloud.FirestoreCloudBridge
import com.example.receiver.BootCompletedReceiver
import com.example.receiver.KidsGuardWatchdogReceiver
import com.example.service.KidsGuardAccessibilityService
import com.example.service.KidsGuardBackgroundService
import com.example.util.ApkUpdateInstaller
import com.example.util.BootPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Pro 43: Комплексная эмуляция и краш-тест устройства ребёнка на Android 16 (HyperOS 3 / SDK 36):
 * 1) Проверка отсутствия утечки WIFI_MODE_FULL_LOW_LATENCY в фоне/сне (главная причина килла PowerKeeper);
 * 2) Живой жизненный цикл KidsGuardBackgroundService (холодный старт, принудительное пробуждение при
 *    открытии приложения, смахивание из Recents onTaskRemoved, выгрузка системой onDestroy);
 * 3) Пробуждение через WatchdogReceiver и BootCompletedReceiver (BOOT, MY_PACKAGE_REPLACED, POWER, UNLOCK);
 * 4) Автономное удалённое обновление ребёнка (PackageInstaller + автокликер HyperOS 3 + 7-дневный TTL);
 * 5) Защита Direct Boot (Device Protected Storage до разблокировки).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChildSurvivalAndOtaCrashTest {

  @Test
  fun pro43_hyperOsWifiLockNeverHeldWhileIdleOrScreenOff() {
    // Экран выключен -> WifiLock ВСЕГДА снят (чтобы HyperOS PowerKeeper не убивал процесс!)
    assertFalse(
      KidsGuardBackgroundService.shouldHoldChildWifiLockNow(
        screenInteractive = false,
        liveStreamActive = false
      )
    )
    assertFalse(
      KidsGuardBackgroundService.shouldHoldChildWifiLockNow(
        screenInteractive = false,
        liveStreamActive = true
      )
    )
    // Экран включён, но живой просмотр экрана НЕ активен -> WifiLock НЕ держим!
    assertFalse(
      KidsGuardBackgroundService.shouldHoldChildWifiLockNow(
        screenInteractive = true,
        liveStreamActive = false
      )
    )
    // Только при активной LIVE-трансляции при включённом экране
    assertTrue(
      KidsGuardBackgroundService.shouldHoldChildWifiLockNow(
        screenInteractive = true,
        liveStreamActive = true
      )
    )
  }

  @Test
  fun pro43_childBackgroundServiceLifecycleWakeSwipeAndDestroyCrashTest() {
    val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    BootPrefs.save(
      context = app,
      role = "CHILD",
      childId = 2L,
      allowMobileData = false,
      familyId = "FAM-122394",
      permanentHardwareRole = "CHILD",
      masterPin = "8520",
      pairingCode = "122-394"
    )

    val controller = Robolectric.buildService(KidsGuardBackgroundService::class.java)
    val service = controller.create().get()
    try {
      assertTrue("FGS must be marked running after onCreate", KidsGuardBackgroundService.isRunning)
      assertTrue("FGS coroutine scope must be alive after onCreate", KidsGuardBackgroundService.isScopeActive())
      assertNotNull(
        "FGS must promote itself to foreground notification immediately in onCreate",
        shadowOf(service).lastForegroundNotification
      )

      // Эмуляция повторного открытия KidsGuard на «замороженном» телефоне ребёнка:
      val wakeIntent = Intent(app, KidsGuardBackgroundService::class.java).apply {
        putExtra("CHILD_ID", 2L)
        putExtra("ENABLE_PROJECTION_FGS", false)
        putExtra("KEEPALIVE_PULSE", true)
        putExtra("FORCE_FOREGROUND_WAKE", true)
      }
      val startResult = service.onStartCommand(wakeIntent, 0, 1)
      assertEquals(Service.START_STICKY, startResult)
      assertNotNull(
        "onStartCommand must always keep foreground notification active on Android 14-16",
        shadowOf(service).lastForegroundNotification
      )
      assertTrue("FGS scope must stay alive after force-wake", KidsGuardBackgroundService.isScopeActive())

      // Эмуляция смахивания KidsGuard из меню недавних приложений (Recents swipe-kill)
      service.onTaskRemoved(Intent(Intent.ACTION_MAIN))
      assertTrue("FGS must survive onTaskRemoved without crashing", KidsGuardBackgroundService.isRunning)
    } finally {
      controller.destroy()
    }
    assertFalse("FGS isRunning must reset cleanly after onDestroy", KidsGuardBackgroundService.isRunning)
    assertFalse("FGS scope must be inactive after onDestroy", KidsGuardBackgroundService.isScopeActive())
  }

  @Test
  fun pro43_watchdogAndBootReceiversReviveChildWithoutCrashing() {
    val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    BootPrefs.save(
      context = app,
      role = "CHILD",
      childId = 2L,
      allowMobileData = false,
      familyId = "FAM-122394",
      permanentHardwareRole = "CHILD",
      masterPin = "8520",
      pairingCode = "122-394"
    )

    // 1. Watchdog срабатывает, когда FGS был убит системой (isRunning=false)
    val watchdog = KidsGuardWatchdogReceiver()
    watchdog.onReceive(app, Intent(KidsGuardWatchdogReceiver.ACTION_WATCHDOG_PULSE))

    // 2. Системные события восстановления (перезагрузка, автообновление APK, зарядка, разблокировка)
    val bootReceiver = BootCompletedReceiver()
    val recoveryActions = listOf(
      Intent.ACTION_BOOT_COMPLETED,
      Intent.ACTION_MY_PACKAGE_REPLACED,
      Intent.ACTION_POWER_CONNECTED,
      Intent.ACTION_USER_PRESENT
    )
    for (act in recoveryActions) {
      bootReceiver.onReceive(app, Intent(act))
    }

    // 3. Direct Boot барьер: до разблокировки хранилища Firebase SQLite строго заблокирован
    assertFalse(FirestoreCloudBridge.canOpenFirestoreInCurrentStorageState(isUserUnlocked = false))
    assertTrue(FirestoreCloudBridge.canOpenFirestoreInCurrentStorageState(isUserUnlocked = true))

    // BootPrefs в Device Protected Storage сохранил все данные ребёнка
    val loaded = BootPrefs.load(app)
    assertEquals("CHILD", loaded.permanentHardwareRole)
    assertEquals(2L, loaded.childId)
    assertEquals("122-394", loaded.pairingCode)
    assertEquals("8520", loaded.masterPin)
  }

  @Test
  fun pro43_handsFreeChildOtaStrategyHyperOsClickerAnd7DayTtl() {
    // 1. Матрица выбора стратегии установки на телефоне ребёнка
    assertEquals(
      ApkUpdateInstaller.ChildOtaInstallStrategy.SILENT_DEVICE_OWNER_SESSION,
      ApkUpdateInstaller.resolveChildOtaInstallStrategy(
        isDeviceOwner = true,
        isAccessibilityLive = false,
        canRequestInstalls = false,
        isScreenInteractive = false
      )
    )
    assertEquals(
      ApkUpdateInstaller.ChildOtaInstallStrategy.AUTO_SESSION_WITH_A11Y_CLICKER,
      ApkUpdateInstaller.resolveChildOtaInstallStrategy(
        isDeviceOwner = false,
        isAccessibilityLive = true,
        canRequestInstalls = true,
        isScreenInteractive = true
      )
    )
    assertEquals(
      ApkUpdateInstaller.ChildOtaInstallStrategy.DEFER_UNTIL_UNLOCK_AUTO_INSTALL,
      ApkUpdateInstaller.resolveChildOtaInstallStrategy(
        isDeviceOwner = false,
        isAccessibilityLive = true,
        canRequestInstalls = true,
        isScreenInteractive = false
      )
    )
    assertEquals(
      ApkUpdateInstaller.ChildOtaInstallStrategy.MANUAL_PROMPT_OVERLAY,
      ApkUpdateInstaller.resolveChildOtaInstallStrategy(
        isDeviceOwner = false,
        isAccessibilityLive = false,
        canRequestInstalls = true,
        isScreenInteractive = true
      )
    )

    // 2. APP_UPDATE живёт в облачной очереди Firebase 7 дней (переживает долгий офлайн!)
    assertEquals(7L * 24L * 3600_000L, FirestoreCloudBridge.resolveCommandMaxAgeMs("APP_UPDATE"))
    assertEquals(7L * 24L * 3600_000L, FirestoreCloudBridge.resolveCommandMaxAgeMs("UPDATE_APP"))
    assertEquals(24L * 3600_000L, FirestoreCloudBridge.resolveCommandMaxAgeMs("BLOCK_APP"))
    assertEquals(3L * 60_000L, FirestoreCloudBridge.resolveCommandMaxAgeMs("PING"))

    // 3. Автокликер HyperOS 3 / Android 16: точное попадание по русским/английским кнопкам установщика и Play Protect
    assertEquals(
      "продолжить установку",
      KidsGuardAccessibilityService.resolveOtaAutoClickActionLabel(
        isPlayProtectDialog = false,
        windowTextLower = "обновить приложение kidsguard?",
        clickableLabelsLower = listOf("отмена", "продолжить установку")
      )
    )
    assertEquals(
      "обновить (25 мб)",
      KidsGuardAccessibilityService.resolveOtaAutoClickActionLabel(
        isPlayProtectDialog = false,
        windowTextLower = "установка пакета",
        clickableLabelsLower = listOf("отмена", "обновить (25 мб)")
      )
    )
    assertEquals(
      "подробнее",
      KidsGuardAccessibilityService.resolveOtaAutoClickActionLabel(
        isPlayProtectDialog = true,
        windowTextLower = "google play защита: небезопасное приложение заблокировано",
        clickableLabelsLower = listOf("ок", "подробнее")
      )
    )
    assertEquals(
      "всё равно установить",
      KidsGuardAccessibilityService.resolveOtaAutoClickActionLabel(
        isPlayProtectDialog = true,
        windowTextLower = "google play защита",
        clickableLabelsLower = listOf("ок", "всё равно установить")
      )
    )
    // Защита от ошибочного нажатия на «Отмена» или «Удалить»
    assertNull(
      KidsGuardAccessibilityService.resolveOtaAutoClickActionLabel(
        isPlayProtectDialog = false,
        windowTextLower = "установка",
        clickableLabelsLower = listOf("отмена", "удалить", "cancel", "uninstall")
      )
    )

    // 4. Pro 44: Android 16 / HyperOS 3 Google Play Protect Compose dialog (новый текст «Неизвестный разработчик»)
    //    НЕ блокируется во время активного OTA, а витрина Google Play по-прежнему строго заблокирована!
    assertTrue(
      KidsGuardAccessibilityService.isOtaPlayProtectVerificationWindow(
        pkgLower = "com.android.vending",
        className = "androidx.compose.ui.platform.ComposeView",
        windowTextSample = "Неизвестный разработчик. Приложение не распознано."
      )
    )
    assertEquals(
      "подробнее",
      KidsGuardAccessibilityService.resolveOtaAutoClickActionLabel(
        isPlayProtectDialog = true,
        windowTextLower = "Неизвестный разработчик. Приложение не распознано.",
        clickableLabelsLower = listOf("ок", "подробнее")
      )
    )
    assertFalse(
      KidsGuardAccessibilityService.isOtaPlayProtectVerificationWindow(
        pkgLower = "com.android.vending",
        className = "com.android.vending.AssetBrowserActivity",
        windowTextSample = "Поиск игр Приложения и игры Для вас"
      )
    )
  }

  @Test
  fun pro45_childRecentsExclusionAndRedundantNetworkResetThrottle() {
    // 1. Pro 49: Keep task visible in Recents so parent can lock KidsGuard with Xiaomi 🔒 padlock (ProcessManager.lockedApps)
    assertFalse(MainActivity.shouldExcludeTaskFromRecents("CHILD", ""))
    assertFalse(MainActivity.shouldExcludeTaskFromRecents("", "CHILD"))
    assertFalse(MainActivity.shouldExcludeTaskFromRecents("PARENT", "CHILD"))
    assertFalse(MainActivity.shouldExcludeTaskFromRecents("PARENT", "PARENT"))
    assertFalse(MainActivity.shouldExcludeTaskFromRecents("", ""))

    // 2. Duplicate net_avail callbacks on the SAME Wi-Fi within 30s must NOT thrash sockets
    val now = 1_766_900_000_000L
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldForceResetOnRedundantNetworkCallback(
        wasAny = true,
        hasAny = true,
        wasWifi = true,
        hasWifi = true,
        networkSwitched = false,
        wanUnhealthy = true,
        nowMs = now,
        lastResetMs = now - 12_000L
      )
    )
    // After 30s cooldown, unhealthy WAN is allowed to reset
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.shouldForceResetOnRedundantNetworkCallback(
        wasAny = true,
        hasAny = true,
        wasWifi = true,
        hasWifi = true,
        networkSwitched = false,
        wanUnhealthy = true,
        nowMs = now,
        lastResetMs = now - 35_000L
      )
    )
    // Genuine network switch or Wi-Fi recovery ALWAYS resets immediately
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.shouldForceResetOnRedundantNetworkCallback(
        wasAny = true,
        hasAny = true,
        wasWifi = true,
        hasWifi = true,
        networkSwitched = true,
        wanUnhealthy = true,
        nowMs = now,
        lastResetMs = now - 5_000L
      )
    )
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.shouldForceResetOnRedundantNetworkCallback(
        wasAny = false,
        hasAny = true,
        wasWifi = false,
        hasWifi = true,
        networkSwitched = false,
        wanUnhealthy = true,
        nowMs = now,
        lastResetMs = now - 5_000L
      )
    )
  }

  @Test
  fun pro46_chargingAndBatteryRecoveryJobWakeAndFastHttpsRestCircuitBreaker() {
    // 1. Persisted JobScheduler charging & battery-recovery arming thresholds (Android 8–16 / HyperOS <20%)
    assertTrue(com.example.service.KidsGuardBootJobService.shouldArmChargingWakeJob(isChargingNow = false))
    assertFalse(com.example.service.KidsGuardBootJobService.shouldArmChargingWakeJob(isChargingNow = true))

    assertTrue(com.example.service.KidsGuardBootJobService.shouldArmBatteryRecoveryJob(batteryPct = 17, powerSaveMode = false))
    assertTrue(com.example.service.KidsGuardBootJobService.shouldArmBatteryRecoveryJob(batteryPct = 22, powerSaveMode = false))
    assertFalse(com.example.service.KidsGuardBootJobService.shouldArmBatteryRecoveryJob(batteryPct = 25, powerSaveMode = false))
    assertTrue(com.example.service.KidsGuardBootJobService.shouldArmBatteryRecoveryJob(batteryPct = 55, powerSaveMode = true))

    // Verify scheduling persisted charging & battery-recovery jobs works cleanly on Robolectric Android 16 (SDK 36)
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    com.example.service.KidsGuardBootJobService.scheduleChargingWake(context)
    com.example.service.KidsGuardBootJobService.scheduleBatteryRecoveryWake(context)
    val js = context.getSystemService(android.content.Context.JOB_SCHEDULER_SERVICE) as android.app.job.JobScheduler
    val chargingJob = js.getPendingJob(com.example.service.KidsGuardBootJobService.JOB_ID_CHARGING_WAKE)
    val recoveryJob = js.getPendingJob(com.example.service.KidsGuardBootJobService.JOB_ID_BATTERY_RECOVERY_WAKE)
    assertTrue("Charging wake job must be scheduled & require charging", chargingJob != null && chargingJob.isRequireCharging)
    assertTrue("Battery recovery job must be scheduled & require battery-not-low", recoveryJob != null && recoveryJob.isRequireBatteryNotLow)

    // 2. Fast-HTTPS REST circuit breaker skips 4.5s gRPC timeouts for 5 min after repeated stalls
    val now = 1_767_200_000_000L
    assertFalse(
      FirestoreCloudBridge.shouldPreferFastHttpsRestForPulse(
        nowMs = now,
        preferUntilMs = 0L,
        fastWatchdogMode = false,
        powerSaveMode = false
      )
    )
    assertTrue(
      FirestoreCloudBridge.shouldPreferFastHttpsRestForPulse(
        nowMs = now,
        preferUntilMs = now + 60_000L,
        fastWatchdogMode = false,
        powerSaveMode = false
      )
    )
    assertFalse(
      FirestoreCloudBridge.shouldPreferFastHttpsRestForPulse(
        nowMs = now,
        preferUntilMs = now - 1_000L,
        fastWatchdogMode = false,
        powerSaveMode = false
      )
    )
    assertTrue(
      FirestoreCloudBridge.shouldPreferFastHttpsRestForPulse(
        nowMs = now,
        preferUntilMs = 0L,
        fastWatchdogMode = true,
        powerSaveMode = true
      )
    )

    // 3. Xiaomi <20% auto-power-saver diagnostic message clearly explains temporary battery restriction
    val lowBattSnap = com.example.util.XiaomiDiagnosticsHelper.DeviceHealthSnapshot(
      isXiaomi = true,
      batteryOptIgnored = false,
      powerSaveMode = false,
      a11yEnabled = true,
      networkType = "WIFI",
      batteryPct = 17
    )
    val errSummary = com.example.util.XiaomiDiagnosticsHelper.buildXiaomiProtectionErrorSummary(lowBattSnap, 2L)
    assertTrue(errSummary != null && errSummary.second.contains("авто-экономия Xiaomi при 17%"))
  }

  @Test
  fun pro47_antiLmkLeanMemoryAndThreadGuardsAndSmartWakeScheduling() {
    // 1. Calling trimHdMapTileMemoryCache on Child (during onLowMemory) must NOT initialize HdMapTileRepository / 6-thread pool
    com.example.ui.components.trimHdMapTileMemoryCache(aggressive = true)
    assertFalse(
      "trimHdMapTileMemoryCache must remain lazy and never allocate map cache/threads on Child",
      com.example.ui.components.isHdMapTileCacheInitializedForTest()
    )

    // 2. Child OkHttp thread pool cap is lean (5 threads vs 14 on Parent) and Firestore cache is compact (10 MB vs 40 MB)
    assertEquals(5, com.example.data.cloud.DirectP2pSocketEngine.computeOkHttpMaxThreadsForRole("CHILD"))
    assertEquals(14, com.example.data.cloud.DirectP2pSocketEngine.computeOkHttpMaxThreadsForRole("PARENT"))
    assertEquals(10L * 1024L * 1024L, FirestoreCloudBridge.computeFirestoreCacheSizeBytes(isChild = true))
    assertEquals(40L * 1024L * 1024L, FirestoreCloudBridge.computeFirestoreCacheSizeBytes(isChild = false))

    // 3. Android 16 Expedited Job quota is preserved when FGS is alive AND cloud pulse is fresh
    assertFalse(
      com.example.service.KidsGuardBootJobService.shouldScheduleExpeditedWakeNow(
        fgsScopeActive = true,
        cloudPulseFresh = true
      )
    )
    assertTrue(
      com.example.service.KidsGuardBootJobService.shouldScheduleExpeditedWakeNow(
        fgsScopeActive = false,
        cloudPulseFresh = true
      )
    )
    assertTrue(
      com.example.service.KidsGuardBootJobService.shouldScheduleExpeditedWakeNow(
        fgsScopeActive = true,
        cloudPulseFresh = false
      )
    )

    // 4. Watchdog default delay automatically adapts to screen state (3m on / 9m off)
    assertEquals(
      KidsGuardWatchdogReceiver.INTERVAL_SCREEN_ON_MS,
      KidsGuardWatchdogReceiver.resolveDefaultWatchdogDelayMs(screenInteractive = true)
    )
    assertEquals(
      KidsGuardWatchdogReceiver.INTERVAL_SCREEN_OFF_MS,
      KidsGuardWatchdogReceiver.resolveDefaultWatchdogDelayMs(screenInteractive = false)
    )
  }

  @Test
  fun pro48_githubReleaseAutoUpdaterManifestAndPolicy() {
    // 1. Valid latest-release.json parses versionCode, versionName, and trusted GitHub Releases URL
    val validJson = """
      {
        "versionCode": 10248,
        "versionName": "3.3.37 Pro 48",
        "build": 48,
        "apkUrl": "https://github.com/donmax76/KidsGuard2/releases/download/latest/KidsGuard-latest.apk",
        "publishedAt": "2027-01-02T10:55:00Z"
      }
    """.trimIndent()
    val parsed = ApkUpdateInstaller.parseGitHubReleaseManifest(validJson)
    assertNotNull(parsed)
    assertEquals(10248, parsed!!.versionCode)
    assertEquals("3.3.37 Pro 48", parsed.versionName)
    assertEquals(ApkUpdateInstaller.PERMANENT_GITHUB_APK_URL, parsed.apkUrl)

    // 2. Untrusted apkUrl in manifest falls back safely to official PERMANENT_GITHUB_APK_URL
    val evilJson = """{"versionCode":10249,"versionName":"3.3.37 Pro 49","apkUrl":"https://evil.example.com/fake.apk"}"""
    val parsedSafe = ApkUpdateInstaller.parseGitHubReleaseManifest(evilJson)
    assertNotNull(parsedSafe)
    assertEquals(ApkUpdateInstaller.PERMANENT_GITHUB_APK_URL, parsedSafe!!.apkUrl)

    // 3. Version comparison strictly triggers ONLY when remote is newer
    assertTrue(ApkUpdateInstaller.isRemoteReleaseNewer(10247, "3.3.37 Pro 47", 10248, "3.3.37 Pro 48"))
    assertFalse(ApkUpdateInstaller.isRemoteReleaseNewer(10248, "3.3.37 Pro 48", 10248, "3.3.37 Pro 48"))
    assertFalse(ApkUpdateInstaller.isRemoteReleaseNewer(10248, "3.3.37 Pro 48", 10247, "3.3.37 Pro 47"))

    // 4. Cooldown (30m) & retry backoff (20m) prevent spam/loops while allowing immediate check on first launch
    val now = 1_767_350_000_000L
    assertTrue(ApkUpdateInstaller.shouldRunAutoGitHubReleaseCheck(now, lastCheckMs = 0L, isOtaActive = false))
    assertFalse(ApkUpdateInstaller.shouldRunAutoGitHubReleaseCheck(now, lastCheckMs = now - 60_000L, isOtaActive = false))
    assertTrue(ApkUpdateInstaller.shouldRunAutoGitHubReleaseCheck(now, lastCheckMs = now - 31L * 60_000L, isOtaActive = false))
    assertFalse(ApkUpdateInstaller.shouldRunAutoGitHubReleaseCheck(now, lastCheckMs = 0L, isOtaActive = true))

    assertTrue(ApkUpdateInstaller.shouldAttemptAutoInstallForRemoteVersion(10248, lastAttemptedCode = 0, lastAttemptedAtMs = 0L, nowMs = now))
    assertFalse(ApkUpdateInstaller.shouldAttemptAutoInstallForRemoteVersion(10248, lastAttemptedCode = 10248, lastAttemptedAtMs = now - 5L * 60_000L, nowMs = now))
    assertTrue(ApkUpdateInstaller.shouldAttemptAutoInstallForRemoteVersion(10249, lastAttemptedCode = 10248, lastAttemptedAtMs = now - 5L * 60_000L, nowMs = now))
    assertTrue(ApkUpdateInstaller.shouldAttemptAutoInstallForRemoteVersion(10248, lastAttemptedCode = 10248, lastAttemptedAtMs = now - 25L * 60_000L, nowMs = now))
  }

  @Test
  fun pro49_xiaomiAntiMilletAlarmClockWatchdogAndRecentsLockability() {
    // 1. Xiaomi Child devices with exact alarm capability use kernel-whitelisted AlarmManager.setAlarmClock()
    assertTrue(
      KidsGuardWatchdogReceiver.shouldUseAlarmClockForOemSurvival(
        isChildRole = true,
        isXiaomiDevice = true,
        canScheduleExactAlarms = true
      )
    )
    assertFalse(
      KidsGuardWatchdogReceiver.shouldUseAlarmClockForOemSurvival(
        isChildRole = false,
        isXiaomiDevice = true,
        canScheduleExactAlarms = true
      )
    )
    assertFalse(
      KidsGuardWatchdogReceiver.shouldUseAlarmClockForOemSurvival(
        isChildRole = true,
        isXiaomiDevice = false,
        canScheduleExactAlarms = true
      )
    )
    assertFalse(
      KidsGuardWatchdogReceiver.shouldUseAlarmClockForOemSurvival(
        isChildRole = true,
        isXiaomiDevice = true,
        canScheduleExactAlarms = false
      )
    )

    // 2. Verify scheduleWatchdog executes cleanly on Robolectric Android 16 (SDK 36) without throwing
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    BootPrefs.save(context, role = "CHILD", childId = 2L, allowMobileData = false, permanentHardwareRole = "CHILD")
    KidsGuardWatchdogReceiver.scheduleWatchdog(context, 180_000L)
    val am = context.getSystemService(android.content.Context.ALARM_SERVICE) as android.app.AlarmManager
    assertNotNull("AlarmManager must have a scheduled watchdog alarm", shadowOf(am).nextScheduledAlarm)
  }

  @Test
  fun pro50_parentBalSafeActivityPendingIntentAndFastCooldown() {
    // 1. Parent uses fast 60s GitHub release check cooldown (vs 10m battery-saving cooldown on Child)
    assertEquals(60_000L, ApkUpdateInstaller.resolveAutoReleaseCheckCooldownMs(isChildRole = false))
    assertEquals(10L * 60_000L, ApkUpdateInstaller.resolveAutoReleaseCheckCooldownMs(isChildRole = true))
    assertEquals(3L * 60_000L, ApkUpdateInstaller.resolveAutoReleaseRetryBackoffMs(isChildRole = false))
    assertEquals(15L * 60_000L, ApkUpdateInstaller.resolveAutoReleaseRetryBackoffMs(isChildRole = true))

    // 2. Parent (with or without A11y) ALWAYS uses PendingIntent.getActivity(MainActivity) to bypass Android 14-16 BAL block
    assertTrue(
      ApkUpdateInstaller.shouldUseActivityPendingIntentForSession(
        isSilentChild = false,
        isDeviceOwner = false,
        isA11yLive = false
      )
    )
    assertTrue(
      ApkUpdateInstaller.shouldUseActivityPendingIntentForSession(
        isSilentChild = false,
        isDeviceOwner = false,
        isA11yLive = true
      )
    )
    // Child or DeviceOwner continues using BroadcastReceiver + auto-clicker
    assertFalse(
      ApkUpdateInstaller.shouldUseActivityPendingIntentForSession(
        isSilentChild = true,
        isDeviceOwner = false,
        isA11yLive = false
      )
    )
    assertFalse(
      ApkUpdateInstaller.shouldUseActivityPendingIntentForSession(
        isSilentChild = false,
        isDeviceOwner = true,
        isA11yLive = false
      )
    )
  }

  @Test
  fun pro52_installerPositiveViewIdFallbackAndFastChildReleaseCheck() {
    // Positive AlertDialog/PackageInstaller buttons match on install/update windows
    assertTrue(
      KidsGuardAccessibilityService.isSafePositiveInstallerButtonViewId(
        viewIdLower = "android:id/button1",
        windowTextLower = "обновить приложение kidsguard?"
      )
    )
    assertTrue(
      KidsGuardAccessibilityService.isSafePositiveInstallerButtonViewId(
        viewIdLower = "com.miui.global.packageinstaller:id/btn_install",
        windowTextLower = ""
      )
    )
    // NEVER matches Cancel (button2) or Uninstall dialogs
    assertFalse(
      KidsGuardAccessibilityService.isSafePositiveInstallerButtonViewId(
        viewIdLower = "android:id/button2",
        windowTextLower = "обновить приложение kidsguard?"
      )
    )
    assertFalse(
      KidsGuardAccessibilityService.isSafePositiveInstallerButtonViewId(
        viewIdLower = "android:id/button1",
        windowTextLower = "удалить приложение kidsguard?"
      )
    )
  }

  @Test
  fun pro53_debuggerInitIsIdempotentAndPreservesFreshInMemoryLogs() {
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    com.example.util.DeviceControlDebugger.init(context)
    com.example.util.DeviceControlDebugger.clearLogs()
    com.example.util.DeviceControlDebugger.logEvent(
      action = "OTA_СКАЧИВАНИЕ",
      details = "Тестовая свежая запись в RAM",
      status = "INFO",
      source = "PARENT"
    )
    assertTrue(
      "Fresh in-memory log must exist before repeated init()",
      com.example.util.DeviceControlDebugger.logs.value.any { it.action == "OTA_СКАЧИВАНИЕ" }
    )
    // Repeated init() (as called by DirectP2pSocketEngine.startEngine on onResume) MUST NOT wipe RAM logs!
    com.example.util.DeviceControlDebugger.init(context)
    assertTrue(
      "Repeated DeviceControlDebugger.init() must NOT overwrite fresh in-memory logs with stale disk file",
      com.example.util.DeviceControlDebugger.logs.value.any { it.action == "OTA_СКАЧИВАНИЕ" }
    )
  }
}
