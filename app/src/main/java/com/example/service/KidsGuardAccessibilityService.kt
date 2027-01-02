package com.example.service

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.example.MainActivity
import com.example.data.cloud.CloudSyncManager
import com.example.data.local.KidsGuardDatabase
import com.example.util.ApkUpdateInstaller
import com.example.util.DeviceControlDebugger
import com.example.util.DeviceSecurityPermissionHelper
import com.example.util.DeviceTotalLockManager
import com.example.util.DeviceUsageTracker
import com.example.util.ScreenShotManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val TAG = "KidsGuardA11yService"

class KidsGuardAccessibilityService : AccessibilityService() {

  companion object {
    @Volatile
    var instance: KidsGuardAccessibilityService? = null
      private set

    @Volatile
    var isLiveStreamingToParent: Boolean = false

    @Volatile
    var liveStreamRequestedUntilMs: Long = 0L

    // Защита от «залипшего» просмотра: одна сессия не более 10 минут, плюс
    // аварийное отключение при низком заряде/нагреве (проверка раз в 30 с).
    private const val LIVE_SESSION_MAX_MS = 10 * 60_000L
    @Volatile private var liveSessionStartedMs: Long = 0L
    @Volatile private var lastGuardCheckMs: Long = 0L
    @Volatile private var guardBlocked: Boolean = false
    @Volatile private var lastActiveSelfHealMs: Long = 0L

    /**
     * Pro 23: Быстрая O(1)-проверка во время активного использования телефона ребёнком (раз в 60с).
     * Если MIUI остановила фоновую службу, упал локальный LAN-сервер или устарел пульс Firebase/MQTT —
     * Служба спецвозможностей немедленно восстанавливает связь, не дожидаясь открытия KidsGuard.
     */
    internal fun shouldTriggerActiveA11ySelfHeal(
      nowMs: Long,
      lastCheckMs: Long,
      bgServiceRunning: Boolean,
      cloudPulseFresh: Boolean,
      wanHealthy: Boolean,
      hasWifi: Boolean,
      lanServerActive: Boolean
    ): Boolean {
      if (lastCheckMs > 0L && (nowMs - lastCheckMs) < 60_000L) return false
      return !bgServiceRunning || !cloudPulseFresh || !wanHealthy || (hasWifi && !lanServerActive)
    }

    private val liveStreamWakeChannel = kotlinx.coroutines.channels.Channel<Unit>(
      kotlinx.coroutines.channels.Channel.CONFLATED
    )

    internal fun signalLiveStreamWake() {
      liveStreamWakeChannel.trySend(Unit)
    }

    internal suspend fun awaitLiveStreamActivation() {
      liveStreamWakeChannel.receive()
    }

    @Volatile
    private var lastImmediateCaptureRequestMs: Long = 0L

    internal const val SINGLE_SHOT_CAPTURE_COOLDOWN_MS = 2_500L
    internal const val LIVE_LOOP_CAPTURE_COOLDOWN_MS = 850L

    internal fun shouldAllowImmediateCapture(
      nowMs: Long,
      lastCaptureMs: Long,
      isLiveStreaming: Boolean
    ): Boolean {
      if (lastCaptureMs <= 0L) return true
      val minGap = if (isLiveStreaming) LIVE_LOOP_CAPTURE_COOLDOWN_MS else SINGLE_SHOT_CAPTURE_COOLDOWN_MS
      return (nowMs - lastCaptureMs) >= minGap
    }

    internal fun shouldTriggerCaptureOnCommand(command: String): Boolean {
      return command == "TAKE_SCREENSHOT" || command == "START_LIVE_STREAM"
    }

    fun activateLiveStreamingWindow(durationMs: Long = 60_000L) {
      val now = System.currentTimeMillis()
      if (!isLiveStreamingToParent || liveSessionStartedMs == 0L || (now - liveSessionStartedMs > LIVE_SESSION_MAX_MS)) {
        liveSessionStartedMs = now
      }
      guardBlocked = false
      lastGuardCheckMs = now
      isLiveStreamingToParent = true
      liveStreamRequestedUntilMs = now + durationMs
      signalLiveStreamWake()
      // Сразу подключаем реальную отдачу кадров MediaProjection и делаем мгновенный снимок.
      com.example.util.ScreenShotManager.setLiveCaptureActive(true)
      instance?.triggerImmediateCaptureNow()
    }

    fun stopLiveStreamingWindow() {
      isLiveStreamingToParent = false
      liveStreamRequestedUntilMs = 0L
      liveSessionStartedMs = 0L
      guardBlocked = false
      lastGuardCheckMs = 0L
      // Отцепляем зеркало экрана: телефон перестаёт кодировать кадры и греться.
      com.example.util.ScreenShotManager.setLiveCaptureActive(false)
    }

    private fun batteryLowOrHot(): Boolean {
      val ctx = instance?.applicationContext
        ?: com.example.data.cloud.DirectP2pSocketEngine.appContext ?: return false
      return try {
        val bm = ctx.getSystemService(android.os.BatteryManager::class.java)
        val level = bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val sticky = ctx.registerReceiver(
          null,
          android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
        )
        val status = sticky?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
          status == android.os.BatteryManager.BATTERY_STATUS_FULL
        if (level in 1..5 && !charging) return true
        if (android.os.Build.VERSION.SDK_INT >= 29) {
          val pm = ctx.getSystemService(android.os.PowerManager::class.java)
          if (pm != null &&
            pm.currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_CRITICAL
          ) {
            return true
          }
        }
        false
      } catch (_: Exception) {
        false
      }
    }

    fun isLiveStreamingActiveNow(): Boolean {
      if (!isLiveStreamingToParent) return false
      val now = System.currentTimeMillis()
      if (now > liveStreamRequestedUntilMs) {
        isLiveStreamingToParent = false
        liveSessionStartedMs = 0L
        return false
      }
      if (liveSessionStartedMs > 0L && now - liveSessionStartedMs > LIVE_SESSION_MAX_MS) {
        stopLiveStreamingWindow()
        return false
      }
      if (now - lastGuardCheckMs > 30_000L) {
        lastGuardCheckMs = now
        guardBlocked = batteryLowOrHot()
      }
      if (guardBlocked) {
        stopLiveStreamingWindow()
        return false
      }
      return true
    }

    fun isAccessibilityEnabled(): Boolean = instance != null

    const val SETTINGS_GUARD_PACKAGE_TOKEN = "__settings_guard__"

    @Volatile
    private var settingsGuardPassUntilMs: Long = 0L

    private val sharedTemporaryPinUnlockedPackages = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun grantTemporaryPinUnlock(packageName: String, durationMs: Long = 15L * 60_000L) {
      val cleanPkg = packageName.trim().lowercase()
      if (cleanPkg.isBlank()) return
      if (cleanPkg == SETTINGS_GUARD_PACKAGE_TOKEN) {
        grantSettingsGuardPass(5L * 60_000L)
        instance?.dismissOverlayFromGatekeeperActivity()
        return
      }
      sharedTemporaryPinUnlockedPackages[cleanPkg] = System.currentTimeMillis() + durationMs
      instance?.grantTemporaryPinUnlockForPackage(cleanPkg, durationMs)
    }

    /**
     * Pro 39: Разовое разрешение на программу от родителя (не меняет дневной лимит и блокировку,
     * после окончания автоматически обнуляется и возвращает обычные правила).
     */
    fun applyRemoteOneTimeAppAllow(context: Context, packageName: String, minutes: Int): Long {
      val cleanPkg = packageName.trim().lowercase()
      if (cleanPkg.isBlank() || DeviceUsageTracker.isWhitelistedCoreMdmPackage(context, cleanPkg)) return 0L
      val nowMs = System.currentTimeMillis()
      val untilMs = com.example.util.BootPrefs.computeOneTimeAppAllowUntilMs(minutes, nowMs)
      com.example.util.BootPrefs.saveOneTimeAppAllow(context, cleanPkg, untilMs, nowMs)
      val friendly = DeviceUsageTracker.getFriendlyAppLabel(context, cleanPkg)
      if (untilMs > 0L) {
        val durMs = (untilMs - nowMs).coerceAtLeast(60_000L)
        sharedTemporaryPinUnlockedPackages[cleanPkg] = untilMs
        com.example.util.PrivilegedRightsController.applyOsPackageSuspension(
          context = context,
          packageName = packageName.trim(),
          suspend = false
        )
        instance?.grantTemporaryPinUnlockForPackage(cleanPkg, durMs)
        DeviceControlDebugger.logEvent(
          "РАЗОВОЕ_РАЗРЕШЕНИЕ",
          "Выдано разовое разрешение от родителя для «$friendly» ($cleanPkg) на ${minutes.coerceIn(1, 240)} мин (после истечения обнулится, дневной лимит не изменён)",
          "SUCCESS",
          "CHILD"
        )
      } else {
        sharedTemporaryPinUnlockedPackages.remove(cleanPkg)
        instance?.revokeTemporaryUnlockForPackage(cleanPkg)
        if (com.example.util.BootPrefs.isPackageBlocked(context, cleanPkg)) {
          com.example.util.PrivilegedRightsController.applyOsPackageSuspension(
            context = context,
            packageName = packageName.trim(),
            suspend = true
          )
        }
        DeviceControlDebugger.logEvent(
          "РАЗОВОЕ_РАЗРЕШЕНИЕ_ОТМЕНЕНО",
          "Разовое разрешение для «$friendly» ($cleanPkg) отменено родителем — восстановлены обычные правила",
          "INFO",
          "CHILD"
        )
      }
      return untilMs
    }

    fun pruneExpiredOneTimeAllows(context: Context) {
      val expired = com.example.util.BootPrefs.pruneExpiredOneTimeAppAllows(context)
      if (expired.isEmpty()) return
      for (cleanPkg in expired) {
        sharedTemporaryPinUnlockedPackages.remove(cleanPkg)
        instance?.revokeTemporaryUnlockForPackage(cleanPkg)
        if (com.example.util.BootPrefs.isPackageBlocked(context, cleanPkg)) {
          com.example.util.PrivilegedRightsController.applyOsPackageSuspension(
            context = context,
            packageName = cleanPkg,
            suspend = true
          )
        }
        val friendly = DeviceUsageTracker.getFriendlyAppLabel(context, cleanPkg)
        DeviceControlDebugger.logEvent(
          "РАЗОВОЕ_РАЗРЕШЕНИЕ_ИСТЕКЛО",
          "Разовое разрешение для «$friendly» ($cleanPkg) истекло и автоматически обнулилось — восстановлены обычные правила",
          "INTERCEPTED",
          "CHILD"
        )
      }
    }

    fun isPackageTemporarilyUnlocked(packageName: String?, context: Context? = null): Boolean {
      val cleanPkg = packageName?.trim()?.lowercase().orEmpty()
      if (cleanPkg.isBlank()) return false
      val now = System.currentTimeMillis()
      val until = sharedTemporaryPinUnlockedPackages[cleanPkg] ?: 0L
      if (until > 0L) {
        if (now <= until) return true
        sharedTemporaryPinUnlockedPackages.remove(cleanPkg)
      }
      val ctx = context ?: instance?.applicationContext ?: com.example.data.cloud.DirectP2pSocketEngine.appContext
      val persistedUntil = com.example.util.BootPrefs.getOneTimeAppAllowUntilMs(ctx, cleanPkg, now)
      if (persistedUntil > 0L) {
        sharedTemporaryPinUnlockedPackages[cleanPkg] = persistedUntil
        return true
      }
      return false
    }

    fun grantSettingsGuardPass(durationMs: Long = 5L * 60_000L) {
      val target = System.currentTimeMillis() + durationMs
      if (target > settingsGuardPassUntilMs) {
        settingsGuardPassUntilMs = target
      }
    }

    fun isSettingsGuardPassActive(nowMs: Long = System.currentTimeMillis()): Boolean {
      return nowMs <= settingsGuardPassUntilMs
    }

    fun shouldBypassSettingsGuard(
      isSettingUpPermissions: Boolean,
      nowMs: Long = System.currentTimeMillis()
    ): Boolean {
      return isSettingUpPermissions || nowMs <= settingsGuardPassUntilMs
    }

    fun resetSettingsGuardPassForTest() {
      settingsGuardPassUntilMs = 0L
    }

    /**
     * Защита от полного зависания UI при открытом PIN-оверлее (Pro.90):
     * Пока поверх Настроек открыт экран ввода PIN родителя, запрещаем повторный вход
     * обработчика Accessibility (0 вызовов rootInActiveWindow / Binder IPC на главном потоке!).
     */
    internal fun shouldSkipEventWhileOverlayActive(
      hasOverlayView: Boolean,
      isOverlayTotalLock: Boolean,
      currentOverlayPkg: String?,
      eventPkgLower: String,
      selfPkgLower: String
    ): Boolean {
      if (!hasOverlayView) return false
      if (!isOverlayTotalLock && currentOverlayPkg == SETTINGS_GUARD_PACKAGE_TOKEN) {
        return true
      }
      if (eventPkgLower.isNotBlank() && eventPkgLower == selfPkgLower) {
        return true
      }
      return false
    }

    /**
     * Жёсткий троттлинг событий TYPE_WINDOW_CONTENT_CHANGED для ВСЕХ пакетов,
     * включая Настройки и MIUI SecurityCenter (никогда не отключаем троттлинг для Settings!).
     */
    internal fun shouldThrottleContentEvent(
      eventType: Int,
      packageName: String,
      prevPackageName: String?,
      isSettingsOrSecurityPkg: Boolean,
      isBrowserApp: Boolean,
      nowMs: Long,
      lastProcessedMs: Long
    ): Boolean {
      if (eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return false
      if (packageName != prevPackageName) return false
      val minIntervalMs = when {
        isSettingsOrSecurityPkg -> 450L
        isBrowserApp -> 1_000L
        else -> 4_000L
      }
      return (nowMs - lastProcessedMs) < minIntervalMs
    }

    private val blockedAppShadeAliases: Map<String, List<String>> = mapOf(
      "com.zhiliaoapp.musically" to listOf("tiktok", "тикток", "тик ток"),
      "com.ss.android.ugc.trill" to listOf("tiktok", "тикток", "тик ток"),
      "com.ss.android.ugc.aweme" to listOf("tiktok", "douyin", "тикток"),
      "org.telegram.messenger" to listOf("telegram", "телеграм"),
      "org.telegram.messenger.web" to listOf("telegram", "телеграм"),
      "org.thunderdog.challegram" to listOf("telegram", "телеграм"),
      "com.whatsapp" to listOf("whatsapp", "ватсап", "вотсап"),
      "com.whatsapp.w4b" to listOf("whatsapp", "ватсап"),
      "com.instagram.android" to listOf("instagram", "инстаграм"),
      "com.vkontakte.android" to listOf("вконтакте", "vk мессенджер", "vkontakte"),
      "com.vk.im" to listOf("vk мессенджер", "вконтакте"),
      "com.snapchat.android" to listOf("snapchat", "снапчат"),
      "com.google.android.youtube" to listOf("youtube", "ютуб"),
      "com.discord" to listOf("discord", "дискорд"),
      "com.viber.voip" to listOf("viber", "вайбер"),
      "video.like" to listOf("likee", "лайки"),
      "com.roblox.client" to listOf("roblox", "роблокс"),
      "com.supercell.brawlstars" to listOf("brawl stars", "бравл старс")
    )

    /**
     * Проверяет, содержит ли открытая шторка уведомлений (или быстрый ответ в уведомлении)
     * текст/заголовок какого-либо заблокированного приложения.
     */
    fun isBlockedAppMentionedInShadeSample(
      sampleLower: String,
      blockedLabelsToPkg: Map<String, String>,
      blockedPackages: Set<String> = emptySet(),
      temporarilyUnlocked: Set<String> = emptySet()
    ): String? {
      if (sampleLower.isBlank()) return null
      // 1. Проверяем известные псевдонимы популярных мессенджеров и соцсетей для заблокированных пакетов
      for (pkg in blockedPackages) {
        val lowPkg = pkg.trim().lowercase()
        if (lowPkg.isBlank() || lowPkg in temporarilyUnlocked) continue
        val aliases = blockedAppShadeAliases[lowPkg] ?: continue
        for (alias in aliases) {
          if (alias.length >= 4 && sampleLower.contains(alias)) {
            return lowPkg
          }
        }
      }
      // 2. Проверяем точные названия заблокированных программ из списка установленных приложений
      for ((label, pkg) in blockedLabelsToPkg) {
        val lowPkg = pkg.trim().lowercase()
        if (lowPkg.isBlank() || lowPkg in temporarilyUnlocked) continue
        val cleanLabel = label.trim().lowercase()
        if (cleanLabel.length < 4) continue
        if (sampleLower.contains(cleanLabel)) {
          return lowPkg
        }
      }
      return null
    }

    /**
     * Pro 18: Строго отличает панель громкости (Volume Dialog / SeekBar / кнопки + и −),
     * строку состояния (Status Bar), навигационную панель и системные диалоги от раскрытой шторки уведомлений.
     * Защищает ВСЕ разрешённые приложения и главный экран от ложных срабатываний SystemUI при регулировке звука!
     */
    internal fun isSystemUiVolumeOrNonShadeEvent(
      eventClassName: String,
      eventTexts: List<String> = emptyList(),
      eventContentDesc: String? = null
    ): Boolean {
      val clsLow = eventClassName.trim().lowercase()
      val nonShadeClassMarkers = listOf(
        "volume", "sound", "audio", "ringer", "seekbar", "slider", "loudness",
        "recent", "overview", "taskview", "navigationbar", "navbar",
        "statusbar", "toast", "keyguard", "lockscreen", "globalactions",
        "powerdialog", "screenshot", "clipboard", "biometric", "fingerprint",
        "magnification", "pip", "bubble"
      )
      if (nonShadeClassMarkers.any { clsLow.contains(it) }) {
        return true
      }
      val combinedText = buildString {
        for (t in eventTexts) {
          if (t.isNotBlank()) append(' ').append(t.trim().lowercase())
        }
        if (!eventContentDesc.isNullOrBlank()) {
          append(' ').append(eventContentDesc.trim().lowercase())
        }
      }
      if (combinedText.isNotBlank()) {
        val volumeTextMarkers = listOf(
          "volume", "media volume", "ring volume", "alarm volume", "call volume",
          "notification volume", "mute", "unmute", "silent mode", "vibrate",
          "громкост", "регулировка громкост", "уровень громкост",
          "мультимедиа", "без звука", "вибрация", "звук мультимедиа",
          "звук вызова", "звук звонка", "звук будильника", "звук уведомлен"
        )
        if (volumeTextMarkers.any { combinedText.contains(it) }) {
          return true
        }
      }
      return false
    }

    /**
     * Pro 18: Проверяет геометрию окна SystemUI, чтобы сканировать ТОЛЬКО реально раскрытую
     * шторку уведомлений (и никогда не сканировать тонкую верхнюю строку состояния,
     * панель навигации или компактный ползунок громкости).
     */
    internal fun isExpandedNotificationShadeWindowBounds(
      left: Int,
      top: Int,
      right: Int,
      bottom: Int,
      screenWidth: Int,
      screenHeight: Int
    ): Boolean {
      if (screenWidth <= 0 || screenHeight <= 0) return false
      val w = (right - left).coerceAtLeast(0)
      val h = (bottom - top).coerceAtLeast(0)
      if (w == 0 || h == 0) return false
      return w >= (screenWidth * 0.55f) && h >= (screenHeight * 0.28f)
    }

    internal fun isHomeLauncherPackage(pkgLower: String): Boolean {
      if (pkgLower.isBlank()) return false
      return pkgLower == "com.miui.home" ||
        pkgLower == "com.mi.android.globallauncher" ||
        pkgLower == "com.poco.launcher" ||
        pkgLower.contains("launcher") ||
        pkgLower == "com.google.android.apps.nexuslauncher" ||
        pkgLower == "com.sec.android.app.launcher" ||
        pkgLower == "com.huawei.android.launcher" ||
        pkgLower == "com.oppo.launcher" ||
        pkgLower == "com.coloros.launcher" ||
        pkgLower == "com.bbk.launcher2" ||
        pkgLower == "com.transsion.hilauncher" ||
        pkgLower == "com.transsion.xoslauncher" ||
        pkgLower == "com.teslacoilsw.launcher" ||
        pkgLower == "com.microsoft.launcher"
    }

    /**
     * Предпусковой перехват нажатия на иконку рабочего стола (0 мс до старта Activity):
     * Строгое совпадение имени иконки с заблокированной программой или её официальным псевдонимом,
     * чтобы мгновенно показать сообщение-блокировку и НЕ дать приложению даже начать запуск.
     */
    internal fun matchClickedLauncherLabelToBlockedPackage(
      clickedLabelRaw: String,
      blockedLabelsToPkg: Map<String, String>,
      blockedPackages: Set<String>,
      temporarilyUnlocked: Set<String> = emptySet()
    ): String? {
      val clean = clickedLabelRaw
        .trim()
        .lowercase()
        .replace('\u00A0', ' ')
        .replace(Regex("\\s+"), " ")
      if (clean.length < 2 || clean.length > 64) return null

      // 1. Точное совпадение с названием заблокированной программы
      val exactPkg = blockedLabelsToPkg[clean]?.trim()?.lowercase()
      if (!exactPkg.isNullOrBlank() && exactPkg !in temporarilyUnlocked) {
        return exactPkg
      }

      // 2. Совпадение с MIUI-подписью вида "YouTube, 2 уведомления" или "TikTok — открыть"
      val firstSegment = clean.substringBefore(',').substringBefore('·').substringBefore(" —").trim()
      if (firstSegment.length >= 2 && firstSegment != clean) {
        val segPkg = blockedLabelsToPkg[firstSegment]?.trim()?.lowercase()
        if (!segPkg.isNullOrBlank() && segPkg !in temporarilyUnlocked) {
          return segPkg
        }
      }

      // 3. Проверка известных псевдонимов популярных приложений
      for (pkg in blockedPackages) {
        val lowPkg = pkg.trim().lowercase()
        if (lowPkg.isBlank() || lowPkg in temporarilyUnlocked) continue
        val aliases = blockedAppShadeAliases[lowPkg] ?: continue
        if (aliases.any { it == clean || it == firstSegment }) {
          return lowPkg
        }
      }
      return null
    }

    /**
     * Pro 40: Единый список системных пакетов Настроек, Установщиков, Прав и OEM-центров безопасности
     * (Xiaomi HyperOS/MIUI SecurityCenter/PowerKeeper/MiSettings/CleanMaster, Samsung, Huawei, Oppo/Realme, Vivo),
     * внутри которых ребёнок мог бы остановить, удалить или отключить интернет/спецвозможности KidsGuard.
     */
    internal fun isSettingsOrSecurityPackage(pkgLower: String): Boolean {
      if (pkgLower.isBlank()) return false
      return pkgLower == "com.android.settings" ||
        pkgLower == "com.xiaomi.misettings" ||
        pkgLower.contains("packageinstaller") ||
        pkgLower.contains("apkinstaller") ||
        pkgLower.contains("permissioncontroller") ||
        pkgLower.contains("miui.securitycenter") ||
        pkgLower.contains("miui.powerkeeper") ||
        pkgLower.contains("miui.permcenter") ||
        pkgLower.contains("miui.cleanmaster") ||
        pkgLower.contains("miui.guardprovider") ||
        pkgLower.contains("vpndialogs") ||
        pkgLower.contains("samsung.android.lool") ||
        pkgLower.contains("huawei.systemmanager") ||
        pkgLower.contains("oplus.safecenter") ||
        pkgLower.contains("coloros.safecenter") ||
        pkgLower.contains("vivo.permissionmanager")
    }

    /**
     * Pro 40: Усиленный детектор попыток ребёнка остановить процесс KidsGuard, отключить Спец. возможности,
     * обрезать Wi-Fi/фон в «Сетевых подключениях» Xiaomi, снять замок в «Ускорении» или удалить приложение.
     */
    internal fun detectSensitiveSettingsTamper(sampleRaw: String, pkgLower: String): String? {
      val sample = sampleRaw.lowercase()
      if (sample.isBlank()) return null

      // 1. Любой экран Настроек / Безопасности / Прав / Установщика, где упоминается сам KidsGuard
      // (О приложении, Закрыть/Остановить, Удалить, Сетевые подключения, Батарея, Разрешения, Спец. возможности) —
      // ребёнку незачем открывать карточку KidsGuard в Настройках; для родителя есть PIN-пропуск на 5 мин!
      if (sample.contains("kidsguard") || sample.contains("кидсгард")) {
        return "Защита KidsGuard от остановки, отключения или удаления"
      }

      // 2. Раздел «Специальные возможности / Accessibility»
      if (sample.contains("специальные возможности") || sample.contains("спец. возможности") ||
          sample.contains("установленные сервисы") || sample.contains("скачанные приложения") ||
          sample.contains("downloaded apps") || sample.contains("installed services") ||
          sample.contains("accessibilitysettings") ||
          (sample.contains("accessibility") && (sample.contains("service") || sample.contains("shortcut") || sample.contains("installed")))) {
        return "Специальные возможности (Accessibility)"
      }

      // 3. Администраторы устройства
      if (sample.contains("администраторы устройства") || sample.contains("приложения-администраторы") ||
          sample.contains("device admin") || sample.contains("deviceadminadd")) {
        return "Администраторы устройства"
      }

      // 4. Поверх других окон и Доступ к данным об использовании
      if (sample.contains("поверх других окон") || sample.contains("поверх других приложений") ||
          sample.contains("display over other apps") || sample.contains("appear on top") ||
          sample.contains("доступ к данным об использовании") || sample.contains("доступ к истории использования") ||
          sample.contains("usage access")) {
        return "Критические разрешения (Overlay / Usage Access)"
      }

      // 5. Изменение даты и времени (обход дневных лимитов)
      if (sample.contains("дата и время") || sample.contains("установить дату") ||
          sample.contains("установить время") || sample.contains("date & time") ||
          sample.contains("date and time") || sample.contains("set date") ||
          sample.contains("set time") || sample.contains("datetime")) {
        return "Изменение даты и времени"
      }

      // 6. Второе пространство / Клоны / Защищённая папка / Гость / Сброс до заводских
      if (sample.contains("второе пространство") || sample.contains("second space") ||
          sample.contains("клонирование приложений") || sample.contains("двойные приложения") ||
          sample.contains("dual apps") || sample.contains("app cloner") ||
          sample.contains("защищённая папка") || sample.contains("защищенная папка") ||
          sample.contains("secure folder") || sample.contains("несколько пользователей") ||
          sample.contains("добавить пользователя") || sample.contains("гостевой режим") ||
          sample.contains("сброс настроек") || sample.contains("сбросить все настройки") ||
          sample.contains("factory reset") || sample.contains("erase all data")) {
        return "Клоны / Второе пространство / Пользователи / Сброс"
      }

      // 7. Частный DNS / Private DNS (обход сетевого веб-фильтра сайтов)
      if (sample.contains("частный dns") || sample.contains("частный днс") ||
          sample.contains("персональный dns") || sample.contains("private dns") ||
          sample.contains("private_dns") || sample.contains("имя хоста поставщика") ||
          sample.contains("dns-сервер") || sample.contains("dns сервер")) {
        return "Частный DNS (защита от обхода веб-фильтра)"
      }

      // 8. Настройки VPN (попытка отключить KidsGuard Веб-фильтр или включить сторонний VPN)
      if (pkgLower.contains("vpndialogs") ||
          sample.contains("отключить vpn") || sample.contains("disconnect vpn") ||
          sample.contains("постоянная vpn") || sample.contains("always-on vpn") ||
          (sample.contains("vpn") && (sample.contains("отключ") || sample.contains("удалить профиль") ||
              sample.contains("забыть") || sample.contains("добавить vpn") ||
              sample.contains("disconnect") || sample.contains("forget vpn") || sample.contains("add vpn")))) {
        return "Настройки VPN (защита веб-фильтра)"
      }

      // 9. Параметры разработчика и Отладка по USB (обход защиты через ADB/остановку служб)
      if (sample.contains("для разработчиков") || sample.contains("параметры разработчика") ||
          sample.contains("developer options") || sample.contains("отладка по usb") ||
          sample.contains("usb debugging") || sample.contains("беспроводная отладка") ||
          sample.contains("wireless debugging") || sample.contains("разблокировка oem") ||
          sample.contains("oem unlocking")) {
        return "Параметры разработчика / Отладка USB"
      }

      // 10. Автозапуск, Контроль активности и Экономия/Ультраэкономия (убийцы фоновых служб Xiaomi / HyperOS / OEM)
      if (sample.contains("контроль активности") || sample.contains("автозапуск в фоне") ||
          sample.contains("фоновый автозапуск") || sample.contains("background autostart") ||
          sample.contains("жёсткое ограничение") || sample.contains("жесткое ограничение") ||
          sample.contains("мягкое ограничение") || sample.contains("ограничение фоновой работы") ||
          sample.contains("ограничить работу в фоне") || sample.contains("ограничить фоновую") ||
          sample.contains("ультраэкономия") || sample.contains("ultra battery") ||
          sample.contains("спящие приложения") || sample.contains("глубокий сон") ||
          sample.contains("sleeping apps") || sample.contains("deep sleeping apps") ||
          sample.contains("restrict background")) {
        return "Автозапуск / Контроль активности (защита фона)"
      }

      // 11. Pro 40: Сетевые подключения / Ограничение Wi-Fi в Xiaomi Security (обход «офлайн при рабочем Wi-Fi»)
      if (sample.contains("сетевые подключения") || sample.contains("фоновые подключения") ||
          sample.contains("ограничение трафика") || sample.contains("передача данных приложений") ||
          sample.contains("restrict data usage") || sample.contains("network connections")) {
        return "Сетевые подключения / Доступ в интернет (защита связи)"
      }

      // 12. Pro 40: Закрепление приложений / Ускорение / Очистка памяти в Xiaomi Security (снятие замка 🔒)
      if (sample.contains("закрепить приложения") || sample.contains("lock apps") ||
          sample.contains("защищённые приложения") || sample.contains("защищенные приложения") ||
          sample.contains("protected apps") || sample.contains("глубокая очистка")) {
        return "Закрепление приложений / Защита от выгрузки"
      }

      // 13. Pro 40: Диалоги принудительной остановки / удаления приложения
      if (sample.contains("принудительно остановить") || sample.contains("остановить приложение") ||
          sample.contains("завершить работу приложения") || sample.contains("force stop") ||
          sample.contains("удалить это приложение") || sample.contains("хотите удалить") ||
          sample.contains("uninstall this app") || sample.contains("do you want to uninstall")) {
        return "Остановка или удаление приложения"
      }

      return null
    }

    /**
     * Вычисляет минимально необходимый набор событий Accessibility и таймаут:
     * - На рабочем столе: TYPE_WINDOW_STATE_CHANGED | TYPE_VIEW_CLICKED с таймаутом 0 мс (мгновенный перехват иконки!)
     * - В браузере (если есть правила сайтов) / Настройках / Безопасности OEM: добавляем TYPE_WINDOW_CONTENT_CHANGED (300 мс)
     * - В обычных программах/играх: ТОЛЬКО TYPE_WINDOW_STATE_CHANGED (0 мс, 0% фоновой нагрузки!)
     */
    internal fun computeDynamicAccessibilityConfig(
      pkgLower: String,
      isBrowserApp: Boolean,
      hasBlockedWebRules: Boolean
    ): Pair<Int, Long> {
      val isSettingsLike = isSettingsOrSecurityPackage(pkgLower)
      val needsContent = isSettingsLike || (isBrowserApp && hasBlockedWebRules)
      return when {
        needsContent -> Pair(
          AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
          350L
        )
        isHomeLauncherPackage(pkgLower) || pkgLower == "com.android.systemui" -> Pair(
          AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_VIEW_CLICKED,
          0L
        )
        else -> Pair(
          AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
          0L
        )
      }
    }

    /**
     * Pro.95: При активной блокировке конкретного пакета НИКОГДА не пропускаем повторный выброс
     * из-за 550-мс паузы (иначе окно, открывшееся через 100–250 мс после перехвата нажатия на иконку,
     * успевало проскочить на 1–2 секунды со звуком!).
     */
    internal fun shouldBypassEjectThrottleForBlockedApp(
      blockedPkgLower: String,
      nowMs: Long,
      lastEjectMs: Long,
      needAggressiveExit: Boolean
    ): Boolean {
      if (blockedPkgLower.isNotBlank()) {
        return (nowMs - lastEjectMs) >= 60L
      }
      val minGapMs = if (needAggressiveExit) 200L else 450L
      return (nowMs - lastEjectMs) >= minGapMs
    }

    /**
     * Pro.95: Проверяет, открыта ли заблокированная родителем программа прямо сейчас на телефоне ребёнка,
     * по всем 5 источникам (чтобы клавиатура, тост или шторка SystemUI никогда не мешали мгновенно закрыть её).
     */
    internal fun shouldEjectCurrentlyOpenAppOnRemoteBlock(
      blockedPkgLower: String,
      currentForegroundPkg: String?,
      lastRealUserPkg: String?,
      rootWindowPkg: String?,
      usageStatsTopPkg: String?,
      visibleWindowPkgs: Collection<String> = emptyList()
    ): Boolean {
      val target = blockedPkgLower.trim().lowercase()
      if (target.isBlank()) return false
      if (currentForegroundPkg?.trim()?.lowercase() == target) return true
      if (lastRealUserPkg?.trim()?.lowercase() == target) return true
      if (rootWindowPkg?.trim()?.lowercase() == target) return true
      if (usageStatsTopPkg?.trim()?.lowercase() == target) return true
      return visibleWindowPkgs.any { it.trim().lowercase() == target }
    }

    /**
     * Pro.95: Очищает и объединяет текстовые подписи нажатой иконки рабочего стола/папки
     * (включая дочерние TextView внутри контейнера иконки MIUI/HyperOS/OneUI).
     */
    internal fun extractClickedLauncherLabelCandidates(
      eventTexts: List<String>,
      eventContentDesc: String?,
      nodeTexts: List<String>
    ): List<String> {
      val out = LinkedHashSet<String>()
      for (t in eventTexts) {
        val c = t.trim()
        if (c.isNotBlank()) out.add(c)
      }
      eventContentDesc?.trim()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
      for (t in nodeTexts) {
        val c = t.trim()
        if (c.isNotBlank()) out.add(c)
      }
      return out.toList()
    }

    fun syncSinglePackageBlockState(context: Context, packageName: String, isBlocked: Boolean) {
      val inst = instance
      if (inst != null) {
        inst.setPackageBlockedImmediate(packageName, isBlocked)
      } else {
        com.example.util.BootPrefs.saveBlockedPackage(context.applicationContext, packageName, isBlocked)
      }
    }

    fun isTotalLockOverlayShowing(): Boolean {
      val inst = instance ?: return false
      val v = inst.overlayView ?: return false
      return inst.isOverlayForTotalDeviceLock && (v.isAttachedToWindow || v.parent != null)
    }

    /** Текущая открытая программа — для короткого CHILD_PONG родителю. */
    fun currentForegroundApp(): String =
      instance?.currentForegroundAppLabel?.takeIf { it.isNotBlank() } ?: "Главный экран Android"

    private val audioFocusLock = Any()
    private var activeTransientAudioFocusRequest: Any? = null
    private var abandonAudioFocusRunnable: Runnable? = null

    @Volatile
    private var lastMediaPauseDispatchMs: Long = 0L

    /**
     * Pro 18: Безопасная остановка запрещённой программы БЕЗ вмешательства в системную громкость!
     * - НИКОГДА не вызывает ADJUST_MUTE / ADJUST_UNMUTE на STREAM_MUSIC (исключает мерцание и скачки громкости).
     * - НИКОГДА не удерживает постоянный AUDIOFOCUS_GAIN (не конфликтует с разрешёнными программами).
     * - Только при pauseMediaPlayback = true (реально открытая запрещённая программа) отправляет мягкую
     *   паузу плеера + кратковременный AUDIOFOCUS_GAIN_TRANSIENT с гарантированным освобождением через 350 мс.
     * - При фоновых вызовах (шторка, карусель Недавних, удалённая блокировка неактивного пакета) —
     *   ТОЛЬКО выгружает процессы приложения, не трогая звук и плеер открытых разрешённых программ!
     */
    fun killBlockedPackageCompletely(
      context: Context,
      packageName: String,
      pauseMediaPlayback: Boolean = true
    ) {
      val cleanPkg = packageName.trim()
      if (cleanPkg.isBlank()) return
      val appCtx = context.applicationContext

      if (pauseMediaPlayback) {
        val nowMs = System.currentTimeMillis()
        if ((nowMs - lastMediaPauseDispatchMs) >= 600L) {
          lastMediaPauseDispatchMs = nowMs
          try {
            val audioManager = appCtx.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            if (audioManager != null) {
              // 1. Мягкие команды паузы/остановки активного медиаплеера (системную громкость НЕ трогаем!)
              try {
                val downPause = android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE)
                val upPause = android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE)
                val downStop = android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_STOP)
                val upStop = android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_STOP)
                audioManager.dispatchMediaKeyEvent(downPause)
                audioManager.dispatchMediaKeyEvent(upPause)
                audioManager.dispatchMediaKeyEvent(downStop)
                audioManager.dispatchMediaKeyEvent(upStop)
              } catch (_: Exception) {}

              // 2. Кратковременный AUDIOFOCUS_GAIN_TRANSIENT с гарантированным освобождением через 350 мс
              try {
                val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
                synchronized(audioFocusLock) {
                  abandonAudioFocusRunnable?.let { mainHandler.removeCallbacks(it) }
                  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    (activeTransientAudioFocusRequest as? android.media.AudioFocusRequest)?.let { prev ->
                      try { audioManager.abandonAudioFocusRequest(prev) } catch (_: Exception) {}
                    }
                    val attrs = android.media.AudioAttributes.Builder()
                      .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                      .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                      .build()
                    val req = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                      .setAudioAttributes(attrs)
                      .setAcceptsDelayedFocusGain(false)
                      .setWillPauseWhenDucked(true)
                      .setOnAudioFocusChangeListener { /* временный фокус освобождается автоматически */ }
                      .build()
                    activeTransientAudioFocusRequest = req
                    audioManager.requestAudioFocus(req)
                    val releaseTask = Runnable {
                      synchronized(audioFocusLock) {
                        if (activeTransientAudioFocusRequest === req) {
                          try { audioManager.abandonAudioFocusRequest(req) } catch (_: Exception) {}
                          activeTransientAudioFocusRequest = null
                        }
                        abandonAudioFocusRunnable = null
                      }
                    }
                    abandonAudioFocusRunnable = releaseTask
                    mainHandler.postDelayed(releaseTask, 350L)
                  } else {
                    val listener = android.media.AudioManager.OnAudioFocusChangeListener { }
                    @Suppress("DEPRECATION")
                    audioManager.requestAudioFocus(
                      listener,
                      android.media.AudioManager.STREAM_MUSIC,
                      android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                    )
                    val releaseTask = Runnable {
                      synchronized(audioFocusLock) {
                        try {
                          @Suppress("DEPRECATION")
                          audioManager.abandonAudioFocus(listener)
                        } catch (_: Exception) {}
                        abandonAudioFocusRunnable = null
                      }
                    }
                    abandonAudioFocusRunnable = releaseTask
                    mainHandler.postDelayed(releaseTask, 350L)
                  }
                }
              } catch (_: Exception) {}
            }
          } catch (_: Exception) {}
        }
      }

      try {
        val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        am?.killBackgroundProcesses(cleanPkg)
        CoroutineScope(Dispatchers.IO).launch {
          for (waitMs in listOf(60L, 140L, 280L, 550L, 1_100L)) {
            delay(waitMs)
            try { am?.killBackgroundProcesses(cleanPkg) } catch (_: Exception) {}
          }
        }
      } catch (_: Exception) {}
    }

    /**
     * Pro 25: Отличает системный диалог проверки Google Play Защиты (Play Protect) внутри `com.android.vending`
     * от витрины магазина Google Play. Во время активного окна OTA-обновления KidsGuard разрешается
     * ТОЛЬКО диалог проверки Play Protect, а каталог магазина остаётся заблокированным.
     */
    internal fun isOtaPlayProtectVerificationWindow(
      pkgLower: String,
      className: String?,
      windowTextSample: String?
    ): Boolean {
      val cleanPkg = pkgLower.trim().lowercase()
      if (cleanPkg != "com.android.vending") return false
      val clsLow = className.orEmpty().trim().lowercase()
      val textLow = windowTextSample.orEmpty().trim().lowercase()

      val hasPlayProtectText = textLow.contains("play защита") ||
        textLow.contains("play protect") ||
        textLow.contains("небезопасн") ||
        textLow.contains("вредоносн") ||
        textLow.contains("заблокировано play") ||
        textLow.contains("blocked by play protect") ||
        textLow.contains("unsafe app blocked") ||
        textLow.contains("отправить приложение на проверку") ||
        textLow.contains("отправить на проверку") ||
        textLow.contains("send app for scanning") ||
        textLow.contains("не отправлять") ||
        textLow.contains("don't send") ||
        textLow.contains("всё равно установить") ||
        textLow.contains("все равно установить") ||
        textLow.contains("установить всё равно") ||
        textLow.contains("установить все равно") ||
        textLow.contains("install anyway") ||
        textLow.contains("установить без проверки") ||
        textLow.contains("install without scanning") ||
        textLow.contains("проверка безопасности") ||
        (textLow.contains("проверк") && (textLow.contains("приложен") || textLow.contains("установ") || textLow.contains("безопасн"))) ||
        textLow.contains("kidsguard")
      if (hasPlayProtectText) return true

      // Витрина магазина Google Play всегда блокируется даже во время OTA
      val isStorefrontClass = clsLow.contains("assetbrowseractivity") ||
        clsLow.contains("finsky.activities.mainactivity") ||
        clsLow.endsWith(".mainactivity") ||
        clsLow.contains("storeactivity") ||
        clsLow.contains("searchactivity") ||
        clsLow.contains("detailsactivity")
      if (isStorefrontClass) return false

      val isStorefrontText = textLow.contains("поиск приложений") ||
        textLow.contains("поиск игр") ||
        textLow.contains("приложения и игры") ||
        textLow.contains("лучшие чарты") ||
        textLow.contains("для вас") ||
        textLow.contains("search apps") ||
        textLow.contains("top charts") ||
        textLow.contains("for you") ||
        (textLow.contains("книги") && textLow.contains("игры"))
      if (isStorefrontText) return false

      // Pro 44: На Android 15–16 (HyperOS 3) системный диалог Play Protect внутри com.android.vending
      // часто рендерится через Compose / прозрачную Activity с новым текстом («Неизвестный разработчик»,
      // «Приложение не распознано», «Сканирование»). Поскольку мы уже строго отсекли витрину магазина
      // выше, любое НЕ-витринное окно com.android.vending в 90-секундное окно активного OTA — это
      // системная проверка установки Play Protect; НЕ блокируем её, иначе PackageInstaller падает с
      // INSTALL_FAILED_VERIFICATION_FAILURE!
      return true
    }

    /**
     * Pro 25 / Pro 44: Двухшаговый выбор кнопки автоподтверждения при OTA:
     * - В диалоге Google Play Защиты: приоритет прямым кнопкам («Всё равно установить» / «Не отправлять»),
     *   а если кнопка скрыта в свёрнутом предупреждении — шаг 1 «Подробнее» / «More details».
     * - В системном установщике Android/MIUI: «Обновить» / «Установить» / «Продолжить» / «Разрешить».
     */
    internal fun resolveOtaAutoClickActionLabel(
      isPlayProtectDialog: Boolean,
      windowTextLower: String,
      clickableLabelsLower: List<String>
    ): String? {
      if (clickableLabelsLower.isEmpty()) return null
      val normalized = clickableLabelsLower.map { it.trim().lowercase() }.filter { it.isNotBlank() }
      if (normalized.isEmpty()) return null

      if (isPlayProtectDialog) {
        val directBypassLabels = listOf(
          "всё равно установить",
          "все равно установить",
          "установить всё равно",
          "установить все равно",
          "install anyway",
          "установить без проверки",
          "install without scanning",
          "не отправлять",
          "don't send",
          "dont send",
          "продолжить установку",
          "разрешить",
          "allow"
        )
        for (target in directBypassLabels) {
          val match = normalized.firstOrNull { it == target || it.contains(target) }
          if (match != null) return match
        }
        val textLow = windowTextLower.trim().lowercase()
        val isWarningDialog = textLow.contains("play защита") ||
          textLow.contains("play protect") ||
          textLow.contains("небезопасн") ||
          textLow.contains("вредоносн") ||
          textLow.contains("заблокировано") ||
          textLow.contains("blocked") ||
          textLow.contains("unsafe") ||
          textLow.contains("проверк") ||
          textLow.contains("не распознан") ||
          textLow.contains("неизвестн") ||
          textLow.contains("разработчик") ||
          textLow.contains("сканир") ||
          textLow.contains("безопасн") ||
          textLow.contains("отправить") ||
          textLow.contains("unrecognized") ||
          textLow.contains("unknown") ||
          textLow.contains("developer") ||
          textLow.contains("scan")
        if (isWarningDialog) {
          val expandLabels = listOf("подробнее", "more details", "детали", "details")
          for (target in expandLabels) {
            val match = normalized.firstOrNull { it == target || it.startsWith(target) }
            if (match != null) return match
          }
        }
        return null
      }

      val installerLabels = listOf(
        "обновить",
        "обновить приложение",
        "обновить сейчас",
        "установить",
        "установить сейчас",
        "установить всё равно",
        "установить все равно",
        "всё равно установить",
        "все равно установить",
        "продолжить установку",
        "продолжить",
        "разрешить установку",
        "разрешить",
        "готово",
        "открыть",
        "update",
        "update now",
        "install",
        "install now",
        "install anyway",
        "continue",
        "allow",
        "done",
        "open"
      )
      val forbiddenFragments = listOf("отмен", "cancel", "удал", "uninstall", "запрет", "deny", "не уст")
      for (target in installerLabels) {
        val exact = normalized.firstOrNull { it == target }
        if (exact != null) return exact
      }
      for (target in installerLabels) {
        val prefixed = normalized.firstOrNull { label ->
          label.startsWith("$target ") || label.startsWith("$target(") || label.startsWith("$target·")
        }
        if (prefixed != null && forbiddenFragments.none { prefixed.contains(it) }) {
          return prefixed
        }
      }
      return null
    }

    /**
     * Pro 52: Безопасное определение положительной кнопки установщика по resource viewId
     * (`android:id/button1`, `ok_button`, `install_button`, `update_button`), если Android 16 / HyperOS 3
     * скрыл текст кнопки через `ACCESSIBILITY_DATA_SENSITIVE`. Никогда не срабатывает на окнах удаления!
     */
    internal fun isSafePositiveInstallerButtonViewId(
      viewIdLower: String,
      windowTextLower: String
    ): Boolean {
      val id = viewIdLower.trim().lowercase()
      if (id.isBlank()) return false
      val text = windowTextLower.trim().lowercase()
      if (text.contains("удал") || text.contains("uninstall") || text.contains("remove")) {
        return false
      }
      val isPositiveId = id == "android:id/button1" ||
        id.endsWith(":id/button1") ||
        id.endsWith(":id/ok_button") ||
        id.endsWith(":id/btn_ok") ||
        id.endsWith(":id/install_button") ||
        id.endsWith(":id/update_button") ||
        id.endsWith(":id/confirm_button") ||
        id.endsWith(":id/btn_install") ||
        id.endsWith(":id/btn_update")
      if (!isPositiveId) return false
      // Если текст окна не скрыт — требуем явный контекст установки/обновления/KidsGuard
      if (text.isNotBlank()) {
        val looksLikeInstall = text.contains("kidsguard") ||
          text.contains("обнов") ||
          text.contains("установ") ||
          text.contains("update") ||
          text.contains("install") ||
          text.contains("пакет") ||
          text.contains("приложен")
        return looksLikeInstall
      }
      return true
    }
  }

  private val serviceExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
    Log.e(TAG, "Recovered uncaught AccessibilityService coroutine error: ${throwable.message}")
  }
  private val serviceScope = CoroutineScope(
    Dispatchers.Main + kotlinx.coroutines.SupervisorJob() + serviceExceptionHandler
  )
  // Pro 30: Ограниченный пул IO-корутин (3 потока вместо 64) — исключает всплески потоков 79–105 и onLowMemory на Xiaomi.
  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  private val a11yIoDispatcher = Dispatchers.IO.limitedParallelism(3)
  private var windowManager: WindowManager? = null
  private var overlayView: View? = null

  @Volatile
  private var isDeviceLocked = false

  @Volatile
  private var isOverlayForTotalDeviceLock: Boolean = false

  @Volatile
  private var currentBlockedOverlayPackage: String? = null

  @Volatile
  private var isAutomatingSystemLocationToggle: Boolean = false

  private val mainUiHandler = android.os.Handler(android.os.Looper.getMainLooper())
  private var keepScreenOnClearRunnable: Runnable? = null

  @Volatile
  private var lastContentEventProcessedMs: Long = 0L

  @Volatile
  private var lastRecentsCheckMs: Long = 0L

  @Volatile
  private var lastRecentsSwipeMs: Long = 0L

  @Volatile
  private var lastPingCaptureA11yMs: Long = 0L

  @Volatile
  private var lastBlockedAppEjectMs: Long = 0L

  @Volatile
  private var lastBlockedEjectedAtMs: Long = 0L

  @Volatile
  private var lastShadeCollapseMs: Long = 0L

  @Volatile
  private var lastMultiWindowScanMs: Long = 0L

  @Volatile
  private var lastGuardedSettingsPkg: String? = null

  @Volatile
  private var isContentEventsEnabledInServiceInfo: Boolean = true

  @Volatile
  private var lastBrowserUrlScanMs: Long = 0L

  @Volatile
  private var lastLoggedBrowserDomain: String = ""

  @Volatile
  private var lastLoggedBrowserDomainMs: Long = 0L

  @Volatile
  private var lastWebRedirectAtMs: Long = 0L

  private var webFilterBannerView: View? = null
  private var webFilterBannerHideJob: Job? = null

  private var otaAutoClickWatcherJob: kotlinx.coroutines.Job? = null

  @Volatile
  private var lastOtaAutoClickMs: Long = 0L

  @Volatile
  private var isChildDeviceRole = false

  // Последняя реальная пользовательская программа (не сбивается клавиатурой/шторкой SystemUI) — для 0-мс закрытия при удалённой блокировке
  @Volatile
  private var lastRealUserForegroundPackage: String? = null

  @Volatile
  private var blockedPackageNames = setOf<String>()

  // Карта (lowercase название программы -> packageName) для мгновенного распознавания карточек в списке Недавних окон
  @Volatile
  private var blockedAppLabelsToPkg = mapOf<String, String>()

  // Набор заблокированных пакетов, которые ребёнок пытался открыть и которые могут оставаться в карусели Недавних окон
  private val dirtyRecentsBlockedPackages = java.util.concurrent.ConcurrentHashMap<String, Long>()

  // Временный пропуск после ввода PIN-кода родителя для конкретного пакета (pkg -> validUntilMs)
  private val temporaryPinUnlockedPackages = java.util.concurrent.ConcurrentHashMap<String, Long>()

  @Volatile
  private var appLimitsMap = mapOf<String, Pair<Int, Int>>() // pkg -> (limitMinutes, usedMinutes)

  @Volatile
  private var dailyScreenLimitMinutesCached: Int = 0

  @Volatile
  private var dailyScreenUsedMinutesCached: Int = 0

  fun updateDailyScreenLimitImmediate(limitMinutes: Int) {
    dailyScreenLimitMinutesCached = limitMinutes.coerceAtLeast(0)
  }

  @Volatile
  private var blockedDomainsList = listOf<String>()

  @Volatile
  private var blockedKeywordsList = listOf<String>()

  @Volatile
  private var blockedCategoriesSet = setOf<String>()

  private var activeChildId: Long = 0L
  private var currentForegroundPackage: String? = null
  private var currentForegroundAppLabel: String = "Главный экран Android"
  private var lastContentPushTimeMs: Long = 0L
  private var lastPushedContentSummary: String = ""

  // Кэш описания экрана для частых запросов «снимок сейчас»: обход дерева
  // AccessibilityNodeInfo — дорогая операция, а в живом просмотре запросы идут каждые 1.5–2 с.
  @Volatile
  private var cachedCaptureSummary: String = ""

  @Volatile
  private var cachedCaptureSummaryMs: Long = 0L

  private var isScreenPowerReceiverRegistered = false

  private val screenAndPowerWakeReceiver = object : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      if (!isChildDeviceRole || com.example.location.LiveLocationTracker.isEmulator()) return
      when (intent?.action) {
        Intent.ACTION_SCREEN_OFF -> {
          stopLiveStreamingWindow()
          // Pro.94: При выключении экрана мгновенно останавливаем DNS VPN (0% фоновой нагрузки!)
          KidsGuardDnsFilterVpnService.onBrowserForegroundStateChanged(
            context = applicationContext,
            isBrowserActive = false,
            immediateStop = true
          )
          acquireShortWakeLockAndPulse(reason = "SCREEN_OFF", captureScreenAfter = false)
        }
        Intent.ACTION_SCREEN_ON,
        Intent.ACTION_USER_PRESENT -> {
          // Pro 15 / Pro 28: Не удаляем отложенное OTA-обновление, скачанное при выключенном экране!
          acquireShortWakeLockAndPulse(reason = "SCREEN_ON", captureScreenAfter = false)
        }
        Intent.ACTION_POWER_CONNECTED,
        Intent.ACTION_POWER_DISCONNECTED -> {
          acquireShortWakeLockAndPulse(reason = "POWER_CHANGED", captureScreenAfter = false)
        }
      }
    }
  }

  private fun registerScreenAndPowerWakeReceiver() {
    if (isScreenPowerReceiverRegistered) return
    try {
      val filter = android.content.IntentFilter().apply {
        addAction(Intent.ACTION_SCREEN_OFF)
        addAction(Intent.ACTION_SCREEN_ON)
        addAction(Intent.ACTION_USER_PRESENT)
        addAction(Intent.ACTION_POWER_CONNECTED)
        addAction(Intent.ACTION_POWER_DISCONNECTED)
      }
      androidx.core.content.ContextCompat.registerReceiver(
        applicationContext,
        screenAndPowerWakeReceiver,
        filter,
        androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
      )
      isScreenPowerReceiverRegistered = true
    } catch (_: Exception) {}
  }

  private fun acquireShortWakeLockAndPulse(reason: String, captureScreenAfter: Boolean) {
    // Pro.91: НЕ берём лишний PARTIAL_WAKE_LOCK в AccessibilityService (раньше он удерживался 4.5 с
    // без release() при каждом включении/выключении экрана, раздувая процент питания на Xiaomi!).
    serviceScope.launch(a11yIoDispatcher) {
      try {
        val dao = KidsGuardDatabase.getDatabase(applicationContext).kidsGuardDao()
        val bootCfg = com.example.util.BootPrefs.load(applicationContext)
        val cfg = dao.getFamilyConfigOnce()
        if (cfg?.selectedRole != "CHILD" && bootCfg.permanentHardwareRole != "CHILD") return@launch
        val cid = activeChildId.takeIf { it > 0 }
          ?: cfg?.thisDeviceChildId?.takeIf { it > 0 }
          ?: bootCfg.childId.takeIf { it > 0 }
          ?: cfg?.currentActiveChildId?.takeIf { it > 0 }
          ?: 1L
        activeChildId = cid

        com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
        com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(bootCfg.allowMobileData, "A11Y_WAKE")
        com.example.data.cloud.DirectP2pSocketEngine.startEngine("CHILD", cid)
        if (!com.example.service.KidsGuardBackgroundService.isRunning) {
          try {
            com.example.service.KidsGuardBackgroundService.start(applicationContext, cid, enableProjectionFgs = false)
          } catch (_: Exception) {}
        }

        if (com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
          if (!com.example.data.cloud.DirectP2pSocketEngine.hasHealthyLiveWan(maxSilentMs = 180_000L)) {
            com.example.data.cloud.DirectP2pSocketEngine.probeOrReconnectWanForWake(
              maxProbeWaitMs = 3_500L,
              maxReconnectWaitMs = 8_000L
            )
          }
          val batt = com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(applicationContext)
          if (batt in 1..100) {
            dao.updateChildBattery(cid, batt)
            CloudSyncManager(applicationContext).upsertBatteryLevel(cid, batt)
          }
          com.example.data.cloud.RealtimeCloudRelay.publishChildPong(cid)
        } else {
          com.example.service.KidsGuardBootJobService.scheduleWaitForNetworkReturn(
            applicationContext,
            wifiOnly = !bootCfg.allowMobileData
          )
        }

        val batt = com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(applicationContext)
        val isInteractive = DeviceUsageTracker.isInteractive(applicationContext)
        if (!isInteractive) {
          val isCharging = com.example.util.AppEnergyMeter.isCharging(applicationContext)
          val statusTitle = if (isCharging) {
            "Экран выключен (на зарядке • ${if (batt in 1..100) "$batt%" else "зарядка"})"
          } else {
            "Экран выключен (телефон заблокирован)"
          }
          CloudSyncManager(applicationContext).updateActiveAppOnly(cid, statusTitle)
        } else if (captureScreenAfter) {
          delay(550L)
          triggerImmediateCaptureNow()
        }
      } catch (_: Exception) {}
    }
  }

  private fun isDeviceStorageUnlocked(): Boolean {
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        val um = getSystemService(Context.USER_SERVICE) as? android.os.UserManager
        um?.isUserUnlocked != false
      } else true
    } catch (_: Exception) {
      true
    }
  }

  override fun onCreate() {
    super.onCreate()
    instance = this
    com.example.util.DeviceSecurityPermissionHelper.recordAccessibilityStateBeforeOta(applicationContext, forceEnabled = true)
    LockOverlayService.hideA11yTamperShield(applicationContext)
    com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
    windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    // Мгновенно (0 мс) загружаем список заблокированных программ и лимитов из защищённого хранилища ещё до старта Room
    val bootBlocked = com.example.util.BootPrefs.getBlockedPackages(applicationContext)
      .map { it.trim().lowercase() }
      .toSet()
    blockedPackageNames = bootBlocked
    val bootDomains = com.example.util.BootPrefs.getBlockedDomains(applicationContext)
    if (bootDomains.isNotEmpty()) {
      blockedDomainsList = bootDomains.toList()
    }
    val todayIsoInit = DeviceUsageTracker.currentDateIso()
    val bootLimits = com.example.util.BootPrefs.getAppLimitsMap(applicationContext)
    val bootUsedTodayInit = com.example.util.BootPrefs.getAppUsedMinutesTodayMap(applicationContext, todayIsoInit)
    if (bootLimits.isNotEmpty() && appLimitsMap.isEmpty()) {
      appLimitsMap = bootLimits.mapValues { (pkg, lim) -> Pair(lim, bootUsedTodayInit[pkg] ?: 0) }
    }
    dailyScreenLimitMinutesCached = com.example.util.BootPrefs.getDailyScreenLimitMinutes(applicationContext)
    dailyScreenUsedMinutesCached = com.example.util.BootPrefs.getDailyScreenUsedMinutesToday(applicationContext, todayIsoInit)
    rebuildBlockedLabelsIndex()

    val bootCfg = com.example.util.BootPrefs.load(applicationContext)
    if (bootCfg.permanentHardwareRole == "CHILD" ||
        bootCfg.role == "CHILD" ||
        (bootCfg.permanentHardwareRole != "PARENT" && (bootBlocked.isNotEmpty() || bootCfg.pairingCode.length >= 6))) {
      isChildDeviceRole = true
      activeChildId = bootCfg.childId.takeIf { it > 0L } ?: 1L
      // Мгновенно (0 мс) восстанавливаем сохранённую блокировку экрана после перезагрузки/рестарта!
      if (com.example.util.BootPrefs.isDeviceLocked(applicationContext)) {
        isDeviceLocked = true
        com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(activeChildId, true)
        serviceScope.launch(Dispatchers.Main) {
          enforceTotalLockFromService(com.example.util.BootPrefs.getDeviceLockReason(applicationContext))
        }
      }
      if (!com.example.location.LiveLocationTracker.isEmulator()) {
        try {
          com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(bootCfg.allowMobileData, "A11Y_ON_CREATE")
          if (bootCfg.pairingCode.length >= 6) {
            com.example.data.cloud.DirectP2pSocketEngine.updateBoundPairingCode(bootCfg.pairingCode)
          }
          com.example.data.cloud.DirectP2pSocketEngine.startEngine("CHILD", activeChildId)
          com.example.receiver.KidsGuardWatchdogReceiver.scheduleWatchdog(applicationContext)
          KidsGuardBootJobService.scheduleAll(applicationContext)
          if (!KidsGuardBackgroundService.isRunning) {
            startBackgroundServiceFromAccessibility(activeChildId)
          }
          if (isDeviceStorageUnlocked()) {
            KidsGuardDnsFilterVpnService.startOrSyncIfPrepared(applicationContext)
          }
          // Сразу проверяем реальную проходимость канала и отправляем CHILD_PONG (не дожидаясь открытия окна KidsGuard!)
          val startCid = activeChildId
          serviceScope.launch(a11yIoDispatcher) {
            try {
              if (com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
                val ok = com.example.data.cloud.DirectP2pSocketEngine.probeOrReconnectWanForWake(
                  forceResetFirst = false,
                  maxProbeWaitMs = 3_500L,
                  maxReconnectWaitMs = 9_000L
                )
                if (ok) {
                  com.example.data.cloud.RealtimeCloudRelay.publishChildPong(startCid)
                }
              } else {
                KidsGuardBootJobService.scheduleWaitForNetworkReturn(
                  applicationContext,
                  wifiOnly = !bootCfg.allowMobileData
                )
              }
            } catch (_: Exception) {}
          }
        } catch (_: Exception) {}
      }
    }
    registerScreenAndPowerWakeReceiver()
    observeSecurityAndCloud()
    startMinuteUsageTicking()
  }

  /**
   * На Android 12–16 активная AccessibilityService имеет системное исключение для запуска
   * Foreground-службы из фона (в отличие от BroadcastReceiver, который может получить
   * ForegroundServiceStartNotAllowedException после обновления APK или при энергосбережении).
   */
  fun startBackgroundServiceFromAccessibility(childId: Long): Boolean {
    return try {
      val intent = Intent(this, KidsGuardBackgroundService::class.java).apply {
        putExtra("CHILD_ID", childId)
        putExtra("ENABLE_PROJECTION_FGS", false)
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        startForegroundService(intent)
      } else {
        startService(intent)
      }
      true
    } catch (e: Exception) {
      Log.w(TAG, "startBackgroundServiceFromAccessibility failed: ${e.message}")
      false
    }
  }

  private fun rebuildBlockedLabelsIndex() {
    val map = mutableMapOf<String, String>()
    val pm = applicationContext.packageManager
    for (pkg in blockedPackageNames) {
      val cleanPkg = pkg.trim()
      if (cleanPkg.isBlank()) continue
      val label = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, cleanPkg).trim().lowercase()
      if (label.length >= 2) {
        map[label] = cleanPkg
      }
      // Pro.95: Индексируем реальные подписи всех ярлыков рабочего стола (Launcher Activity),
      // чтобы предпусковой перехват 0 мс распознавал любые локализованные/короткие подписи иконок!
      try {
        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
          addCategory(Intent.CATEGORY_LAUNCHER)
          setPackage(cleanPkg)
        }
        val activities = pm.queryIntentActivities(launcherIntent, 0)
        for (ri in activities) {
          val riLabel = ri.loadLabel(pm)?.toString()?.trim()?.lowercase().orEmpty()
          if (riLabel.length >= 2) map[riLabel] = cleanPkg
          val actLabel = ri.activityInfo?.loadLabel(pm)?.toString()?.trim()?.lowercase().orEmpty()
          if (actLabel.length >= 2) map[actLabel] = cleanPkg
        }
      } catch (_: Exception) {}
      val lowPkg = cleanPkg.lowercase()
      when {
        lowPkg == "com.android.vending" || lowPkg.contains("vending") -> {
          map["google play"] = cleanPkg
          map["play маркет"] = cleanPkg
          map["play market"] = cleanPkg
          map["плей маркет"] = cleanPkg
          map["google play маркет"] = cleanPkg
        }
        lowPkg.contains("musically") || lowPkg.contains("trill") || lowPkg.contains("tiktok") -> {
          map["tiktok"] = cleanPkg
          map["тикток"] = cleanPkg
          map["тик ток"] = cleanPkg
        }
        lowPkg.contains("instagram") -> {
          map["instagram"] = cleanPkg
          map["инстаграм"] = cleanPkg
        }
        lowPkg.contains("youtube") -> {
          map["youtube"] = cleanPkg
          map["ютуб"] = cleanPkg
        }
        lowPkg.contains("telegram") -> {
          map["telegram"] = cleanPkg
          map["телеграм"] = cleanPkg
        }
        lowPkg.contains("whatsapp") -> {
          map["whatsapp"] = cleanPkg
          map["ватсап"] = cleanPkg
        }
      }
    }
    blockedAppLabelsToPkg = map
  }

  fun setDomainBlockedImmediate(domain: String, isBlocked: Boolean) {
    val cleanDomain = com.example.util.BootPrefs.normalizeDomain(domain)
    if (cleanDomain.isBlank() || !cleanDomain.contains(".")) return
    com.example.util.BootPrefs.saveBlockedDomain(applicationContext, cleanDomain, isBlocked)
    blockedDomainsList = if (isBlocked) {
      (blockedDomainsList + cleanDomain).distinct()
    } else {
      blockedDomainsList.filter { it != cleanDomain }
    }
    // Синхронизируем локальный DNS-фильтр (Слой 1), если выдано разрешение VPN
    if (isChildDeviceRole) {
      KidsGuardDnsFilterVpnService.updateBlockedRules(blockedDomainsList, blockedCategoriesSet)
      KidsGuardDnsFilterVpnService.startOrSyncIfPrepared(applicationContext)
    }
    // Слой 2: НЕ блокируем сам браузер! Только уводим активную вкладку с запрещённого сайта на безопасную страницу.
    if (isBlocked && isChildDeviceRole) {
      val activePkg = currentForegroundPackage.orEmpty()
      if (isUniversalBrowserPackage(activePkg) &&
          (lastLoggedBrowserDomain == cleanDomain || lastLoggedBrowserDomain.endsWith(".$cleanDomain"))) {
        serviceScope.launch(Dispatchers.Main) {
          redirectBlockedBrowserTab(
            browserPackage = activePkg,
            reasonText = "Сайт $cleanDomain заблокирован родителем",
            blockedDomain = cleanDomain
          )
        }
      }
    }
  }

  fun grantTemporaryPinUnlockForPackage(packageName: String, durationMs: Long = 15L * 60_000L) {
    val cleanPkg = packageName.trim().lowercase()
    if (cleanPkg.isBlank()) return
    if (cleanPkg == SETTINGS_GUARD_PACKAGE_TOKEN) {
      grantSettingsGuardPass(5L * 60_000L)
      if (currentBlockedOverlayPackage?.lowercase() == SETTINGS_GUARD_PACKAGE_TOKEN) {
        currentBlockedOverlayPackage = null
      }
      serviceScope.launch(Dispatchers.Main) {
        if (!isDeviceLocked && !isOverlayForTotalDeviceLock) {
          hideLockOverlay()
          DeviceTotalLockManager.activeLockActivityCloser?.invoke()
        }
      }
      return
    }
    val until = System.currentTimeMillis() + durationMs
    temporaryPinUnlockedPackages[cleanPkg] = until
    sharedTemporaryPinUnlockedPackages[cleanPkg] = until
    dirtyRecentsBlockedPackages.remove(cleanPkg)
    if (currentBlockedOverlayPackage?.lowercase() == cleanPkg) {
      currentBlockedOverlayPackage = null
    }
    serviceScope.launch(Dispatchers.Main) {
      if (!isDeviceLocked && !isOverlayForTotalDeviceLock) {
        hideLockOverlay()
      }
    }
  }

  fun revokeTemporaryUnlockForPackage(packageName: String) {
    val cleanPkg = packageName.trim().lowercase()
    if (cleanPkg.isBlank()) return
    temporaryPinUnlockedPackages.remove(cleanPkg)
    sharedTemporaryPinUnlockedPackages.remove(cleanPkg)
  }

  fun isPackageTemporarilyUnlockedByPin(packageName: String): Boolean {
    val cleanPkg = packageName.trim().lowercase()
    if (isPackageTemporarilyUnlocked(cleanPkg, applicationContext)) return true
    val until = temporaryPinUnlockedPackages[cleanPkg] ?: return false
    if (System.currentTimeMillis() <= until) return true
    temporaryPinUnlockedPackages.remove(cleanPkg)
    return false
  }

  fun dismissOverlayFromGatekeeperActivity() {
    serviceScope.launch(Dispatchers.Main) {
      if (!isDeviceLocked) {
        hideLockOverlay()
      }
    }
  }

  fun getCurrentBlockedOverlayPackage(): String? = currentBlockedOverlayPackage

  fun setPackageBlockedImmediate(packageName: String, isBlocked: Boolean) {
    val cleanPkg = packageName.trim().lowercase()
    if (cleanPkg.isBlank() || DeviceUsageTracker.isWhitelistedCoreMdmPackage(applicationContext, cleanPkg)) return
    com.example.util.BootPrefs.saveBlockedPackage(applicationContext, cleanPkg, isBlocked, explicit = true)
    // Уровень 1 (как на ПК): если KidsGuard является Device Owner — мгновенно замораживаем/размораживаем пакет на уровне ОС!
    com.example.util.PrivilegedRightsController.applyOsPackageSuspension(
      context = applicationContext,
      packageName = packageName.trim(),
      suspend = isBlocked
    )
    if (isBlocked) {
      temporaryPinUnlockedPackages.remove(cleanPkg)
      sharedTemporaryPinUnlockedPackages.remove(cleanPkg)
      blockedPackageNames = blockedPackageNames + cleanPkg
      rebuildBlockedLabelsIndex()
      dirtyRecentsBlockedPackages[cleanPkg] = System.currentTimeMillis()
      // Pro 18: при фоновой установке правила блокировки не ставим на паузу звук открытой разрешённой программы;
      // если же заблокированная программа открыта прямо сейчас — паузу отправит interceptAndGateBlockedApp ниже.
      killBlockedPackageCompletely(applicationContext, packageName.trim(), pauseMediaPlayback = false)
      val bootCfgNow = com.example.util.BootPrefs.load(applicationContext)
      val effectiveChildRole = isChildDeviceRole ||
        bootCfgNow.permanentHardwareRole == "CHILD" ||
        bootCfgNow.role == "CHILD"
      if (effectiveChildRole) {
        serviceScope.launch(Dispatchers.Main) {
          val rootPkg = try { rootInActiveWindow?.packageName?.toString()?.trim()?.lowercase() } catch (_: Exception) { null }
          val visiblePkgs = try {
            windows?.mapNotNull { w ->
              try { w.root?.packageName?.toString()?.trim()?.lowercase() } catch (_: Exception) { null }
            }.orEmpty()
          } catch (_: Exception) { emptyList() }
          val usageTop = kotlinx.coroutines.withContext(a11yIoDispatcher) {
            try { DeviceUsageTracker.resolveCurrentForegroundPackage(applicationContext) } catch (_: Exception) { null }
          }
          if (shouldEjectCurrentlyOpenAppOnRemoteBlock(
              blockedPkgLower = cleanPkg,
              currentForegroundPkg = currentForegroundPackage,
              lastRealUserPkg = lastRealUserForegroundPackage,
              rootWindowPkg = rootPkg,
              usageStatsTopPkg = usageTop,
              visibleWindowPkgs = visiblePkgs
            )) {
            if (cleanPkg == "com.android.vending" && ApkUpdateInstaller.isOtaInstallWindowActive()) {
              val rootSample = collectNodeTreeTextSample(try { rootInActiveWindow } catch (_: Exception) { null }, maxNodes = 45)
              if (isOtaPlayProtectVerificationWindow("com.android.vending", null, rootSample)) {
                DeviceControlDebugger.logEvent(
                  "OTA_PLAY_PROTECT_ПРОПУСК",
                  "Правило блокировки Google Play сохранено, но активный диалог проверки Play Protect пропущен на время OTA",
                  "INFO"
                )
                return@launch
              }
            }
            val friendly = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, packageName.trim())
            DeviceControlDebugger.logEvent(
              "ЗАКРЫТИЕ_В_РЕАЛЬНОМ_ВРЕМЕНИ",
              "Родитель заблокировал открытую программу «$friendly» — немедленное закрытие и окно блокировки",
              "BLOCKED"
            )
            interceptAndGateBlockedApp(
              packageName = cleanPkg,
              reasonText = "Программа «$friendly» заблокирована родителем.\nВведите PIN-код родителя, чтобы открыть программу.",
              forceMultiWindowExit = true
            )
          }
        }
      }
    } else {
      blockedPackageNames = blockedPackageNames - cleanPkg
      rebuildBlockedLabelsIndex()
      dirtyRecentsBlockedPackages.remove(cleanPkg)
      temporaryPinUnlockedPackages.remove(cleanPkg)
      sharedTemporaryPinUnlockedPackages.remove(cleanPkg)
      if (currentBlockedOverlayPackage?.lowercase() == cleanPkg) {
        currentBlockedOverlayPackage = null
      }
      serviceScope.launch(Dispatchers.Main) {
        if (!isDeviceLocked && !isOverlayForTotalDeviceLock) {
          hideLockOverlay()
          DeviceTotalLockManager.activeLockActivityCloser?.invoke()
        }
      }
    }
  }

  fun unblockPackageLocallyByPin(packageName: String) {
    val cleanPkg = packageName.trim().lowercase()
    if (cleanPkg.isNotBlank()) {
      grantTemporaryPinUnlockForPackage(cleanPkg, 15L * 60_000L)
    }
    if (currentBlockedOverlayPackage?.lowercase() == cleanPkg) {
      currentBlockedOverlayPackage = null
    }
    serviceScope.launch(Dispatchers.Main) {
      if (!isDeviceLocked) {
        hideLockOverlay()
        DeviceTotalLockManager.activeLockActivityCloser?.invoke()
      }
    }
  }

  fun prepareForSilentUpdate() {
    ApkUpdateInstaller.markOtaInstallWindowActive()
    serviceScope.launch(Dispatchers.Main) {
      if (overlayView != null) hideLockOverlay()
      startOtaAutoClickWatcher(45_000L)
    }
  }

  /**
   * Запускает системное окно подтверждения установки PackageInstaller напрямую из привилегированного
   * контекста активной AccessibilityService (в обход ограничения Android 10–15 Background Activity Launch,
   * которое блокирует запуск Activity из BroadcastReceiver при закрытом приложении KidsGuard)
   * и включает 45-секундный активный автокликер для PackageInstaller и Google Play Защиты (Play Protect).
   */
  fun launchInstallerIntentFromAccessibility(installIntent: Intent): Boolean {
    return try {
      ApkUpdateInstaller.markOtaInstallWindowActive()
      serviceScope.launch(Dispatchers.Main) {
        if (overlayView != null) hideLockOverlay()
        DeviceTotalLockManager.activeLockActivityCloser?.invoke()
      }
      installIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
      startActivity(installIntent)
      startOtaAutoClickWatcher(45_000L)
      Log.i(TAG, "Launched PackageInstaller confirmation directly from AccessibilityService context")
      true
    } catch (e: Exception) {
      Log.e(TAG, "launchInstallerIntentFromAccessibility failed: ${e.message}", e)
      false
    }
  }

  fun startOtaAutoClickWatcher(durationMs: Long = 45_000L) {
    otaAutoClickWatcherJob?.cancel()
    otaAutoClickWatcherJob = serviceScope.launch(Dispatchers.Main) {
      val deadline = System.currentTimeMillis() + durationMs
      while (isActive && ApkUpdateInstaller.isOtaInstallWindowActive() && System.currentTimeMillis() < deadline) {
        if (overlayView != null) hideLockOverlay()
        try {
          val activeRoot = try { rootInActiveWindow } catch (_: Exception) { null }
          val activePkgLow = activeRoot?.packageName?.toString()?.trim()?.lowercase().orEmpty()
          if (activeRoot != null) {
            if (activePkgLow == "com.android.vending") {
              val sample = collectNodeTreeTextSample(activeRoot, maxNodes = 45)
              if (isOtaPlayProtectVerificationWindow(activePkgLow, null, sample)) {
                autoConfirmPackageInstallerUpdate(activeRoot, isPlayProtectDialog = true)
              }
            } else if (activePkgLow.contains("packageinstaller") ||
              activePkgLow.contains("securitycenter") ||
              activePkgLow.contains("apkinstaller")
            ) {
              autoConfirmPackageInstallerUpdate(activeRoot, isPlayProtectDialog = false)
            }
          }
          for (win in windows) {
            val wRoot = try { win.root } catch (_: Exception) { null } ?: continue
            val wPkgLow = wRoot.packageName?.toString()?.trim()?.lowercase().orEmpty()
            if (wPkgLow.contains("packageinstaller") ||
              wPkgLow.contains("securitycenter") ||
              wPkgLow.contains("apkinstaller")
            ) {
              autoConfirmPackageInstallerUpdate(wRoot, isPlayProtectDialog = false)
            } else if (wPkgLow == "com.android.vending") {
              val wSample = collectNodeTreeTextSample(wRoot, maxNodes = 45)
              if (isOtaPlayProtectVerificationWindow(wPkgLow, null, wSample)) {
                autoConfirmPackageInstallerUpdate(wRoot, isPlayProtectDialog = true)
              }
            }
          }
        } catch (_: Exception) {}
        delay(220L)
      }
    }
  }

  private fun collapseNotificationShadeAction() {
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
      } else {
        performGlobalAction(GLOBAL_ACTION_BACK)
      }
    } catch (_: Exception) {}
  }

  /**
   * Пытается программно закрыть плавающее окно (MIUI Freeform / HyperOS / Split-Screen)
   * с заблокированным приложением, чтобы оно не оставалось висеть поверх рабочего стола.
   */
  private fun tryCloseFloatingWindowControls(blockedPackage: String?) {
    val cleanLow = blockedPackage?.trim()?.lowercase().orEmpty()
    if (cleanLow.isBlank()) return
    try {
      val closeMarkers = listOf(
        "freeform_close", "close_freeform", "btn_close", "close_btn", "close_window",
        "exit_freeform", "miui_freeform_close", "закрыть окно", "закрыть плавающее", "close window"
      )
      for (win in windows) {
        val root = try { win.root } catch (_: Exception) { null } ?: continue
        val wPkg = root.packageName?.toString()?.trim()?.lowercase().orEmpty()
        if (wPkg != cleanLow && !wPkg.startsWith("com.android.systemui") && !wPkg.contains("miui.freeform")) continue
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 60) {
          val node = queue.removeFirst()
          visited++
          val vid = node.viewIdResourceName?.lowercase().orEmpty()
          val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
          if (closeMarkers.any { vid.contains(it) || desc.contains(it) }) {
            if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
              Log.d(TAG, "Clicked floating window close control for $cleanLow ($vid)")
              return
            }
          }
          val cnt = node.childCount.coerceAtMost(12)
          for (i in 0 until cnt) {
            node.getChild(i)?.let { queue.add(it) }
          }
        }
      }
    } catch (_: Exception) {}
  }

  private fun isPackageVisibleInAnyWindow(pkgLower: String): Boolean {
    if (pkgLower.isBlank()) return false
    return try {
      windows.any { win ->
        val wPkg = try { win.root?.packageName?.toString()?.trim()?.lowercase().orEmpty() } catch (_: Exception) { "" }
        wPkg == pkgLower
      }
    } catch (_: Exception) {
      false
    }
  }

  private fun ejectBlockedAppToHome(blockedPackage: String? = null, forceMultiWindowExit: Boolean = false) {
    val nowMs = System.currentTimeMillis()
    val cleanPkg = blockedPackage?.trim().orEmpty()
    val cleanLow = cleanPkg.lowercase()
    if (cleanPkg.isNotBlank()) {
      killBlockedPackageCompletely(applicationContext, cleanPkg)
    }
    // Сразу сворачиваем верхнюю шторку уведомлений, чтобы ребёнок не мог читать/отвечать через неё
    collapseNotificationShadeAction()

    val hasMultipleWindows = try { windows.size > 1 } catch (_: Exception) { false }
    val needAggressiveExit = forceMultiWindowExit || (cleanLow.isNotBlank() && hasMultipleWindows && isPackageVisibleInAnyWindow(cleanLow))

    if (needAggressiveExit && cleanLow.isNotBlank()) {
      tryCloseFloatingWindowControls(cleanLow)
    }

    if (!shouldBypassEjectThrottleForBlockedApp(cleanLow, nowMs, lastBlockedAppEjectMs, needAggressiveExit)) {
      return
    }
    lastBlockedAppEjectMs = nowMs

    try {
      val movedHome = performGlobalAction(GLOBAL_ACTION_HOME)
      if (!movedHome || needAggressiveExit || cleanLow.isNotBlank()) {
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
          addCategory(Intent.CATEGORY_HOME)
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
            Intent.FLAG_ACTIVITY_NO_ANIMATION
        }
        startActivity(homeIntent)
      }
    } catch (_: Exception) {}

    // Повторная зачистка через 140 мс, 420 мс и 970 мс: если запуск тяжёлой Activity (TikTok/игры) от нажатия на иконку
    // или плавающее окно MIUI попытались пробиться после предпускового перехвата — немедленно добиваем!
    if (cleanLow.isNotBlank()) {
      serviceScope.launch(Dispatchers.Main) {
        for (waitMs in listOf(140L, 280L, 550L)) {
          delay(waitMs)
          try {
            if (isPackageTemporarilyUnlockedByPin(cleanLow)) break
            val rootNow = try { rootInActiveWindow?.packageName?.toString()?.trim()?.lowercase() } catch (_: Exception) { "" }
            val stillVisible = rootNow == cleanLow || isPackageVisibleInAnyWindow(cleanLow)
            if (stillVisible) {
              tryCloseFloatingWindowControls(cleanLow)
              collapseNotificationShadeAction()
              performGlobalAction(GLOBAL_ACTION_HOME)
              killBlockedPackageCompletely(applicationContext, cleanPkg)
            }
          } catch (_: Exception) {}
        }
      }
    }
  }

  /**
   * Проверяет, соответствует ли текст или описание узла точному заголовку заблокированной программы
   * (без опасного substring-поиска contains(), который мог зацепить соседние разрешённые программы или весь список карусели).
   */
  private fun isExactBlockedRecentsCardLabel(rawCandidate: String, blockedLabel: String): Boolean {
    if (rawCandidate.isBlank() || blockedLabel.length < 2) return false
    if (rawCandidate == blockedLabel) return true
    // Оболочки Android (OneUI / MIUI / Pixel Launcher) часто формируют contentDescription карточки
    // в формате: "TikTok, недавнее приложение" или "Google Play, закрыть"
    if (rawCandidate.startsWith("$blockedLabel,") ||
        rawCandidate.startsWith("$blockedLabel ") ||
        rawCandidate.startsWith("$blockedLabel.") ||
        rawCandidate.startsWith("$blockedLabel:")) {
      return true
    }
    return false
  }

  /**
   * Мгновенно (0 мс) перекрывает экран непрозрачным PIN-шлюзом ПЕРЕД сворачиванием,
   * чтобы запрещённая программа не показывала даже свой логотип на 1 секунду,
   * и полностью уводит её с экрана (включая плавающие окна, разделение экрана и шторки).
   */
  private fun interceptAndGateBlockedApp(
    packageName: String,
    reasonText: String,
    forceMultiWindowExit: Boolean = false
  ) {
    val cleanPkg = packageName.trim()
    val cleanLow = cleanPkg.lowercase()
    if (cleanLow.isNotBlank()) {
      val now = System.currentTimeMillis()
      lastBlockedEjectedAtMs = now
      dirtyRecentsBlockedPackages[cleanLow] = now
    }
    // 1. ПЕРВЫМ ДЕЛОМ (0 мс) синхронно накрываем экран непрозрачным системным оверлеем высшего слоя доступности!
    showLockOverlay(
      reasonText = reasonText,
      isDeviceTotalLock = false,
      blockedPackageName = cleanPkg.ifBlank { null }
    )
    // 2. Останавливаем процесс, закрываем плавающее/разделённое окно, сворачиваем шторку и уводим на чистый рабочий стол
    ejectBlockedAppToHome(cleanPkg.ifBlank { null }, forceMultiWindowExit = forceMultiWindowExit)
    if (cleanPkg.isNotBlank() && overlayView == null && !Settings.canDrawOverlays(applicationContext)) {
      com.example.ui.screens.ChildLockScreenActivity.launch(
        context = this,
        reason = reasonText,
        isDeviceTotalLock = false,
        blockedPackageName = cleanPkg
      )
    }
  }

  fun enforceTotalLockFromService(reason: String) {
    val wasAlreadyShowingTotal = overlayView != null && isOverlayForTotalDeviceLock
    isDeviceLocked = true
    serviceScope.launch(Dispatchers.Main) {
      if (!wasAlreadyShowingTotal) {
        ejectBlockedAppToHome(null)
      }
      showLockOverlay(reason, isDeviceTotalLock = true, blockedPackageName = null)
    }
  }

  fun enforceAppOrLimitBlockFromService(reason: String, blockedPackage: String? = null) {
    serviceScope.launch(Dispatchers.Main) {
      interceptAndGateBlockedApp(
        packageName = blockedPackage.orEmpty(),
        reasonText = reason
      )
    }
  }

  fun releaseTotalLockFromService() {
    isDeviceLocked = false
    serviceScope.launch(Dispatchers.Main) {
      hideLockOverlay()
    }
  }

  override fun onServiceConnected() {
    super.onServiceConnected()
    instance = this
    com.example.util.BootPrefs.recordBackgroundStartupForVersion(
      applicationContext,
      com.example.BuildConfig.VERSION_CODE,
      "ACCESSIBILITY_SERVICE"
    )
    // Программно фиксируем флаги AccessibilityService после рестарта телефона:
    // мгновенный перехват окон (FLAG_RETRIEVE_INTERACTIVE_WINDOWS) БЕЗ спама FLAG_INCLUDE_NOT_IMPORTANT_VIEWS!
    try {
      val info = serviceInfo
      if (info != null) {
        // Pro.91 / Pro 28: Оставляем FLAG_RETRIEVE_INTERACTIVE_WINDOWS для перехвата плавающих окон MIUI,
        // сплит-экрана, шторки и OTA, но держим отключёнными тяжёлые TYPE_WINDOW_CONTENT_CHANGED и FLAG_INCLUDE_NOT_IMPORTANT_VIEWS!
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
          AccessibilityEvent.TYPE_VIEW_CLICKED
        info.flags = (info.flags or
          android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
          android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) and
          android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS.inv()
        info.notificationTimeout = 0L
        serviceInfo = info
        isContentEventsEnabledInServiceInfo = false
      }
    } catch (_: Exception) {}

    com.example.util.BootPrefs.clearStalePro95PinLockoutOnce(applicationContext)
    if (!com.example.location.LiveLocationTracker.isEmulator()) {
      val bootBlocked = com.example.util.BootPrefs.getBlockedPackages(applicationContext)
      if (bootBlocked.isNotEmpty()) {
        blockedPackageNames = blockedPackageNames + bootBlocked
        rebuildBlockedLabelsIndex()
      }
      val bootCfg = com.example.util.BootPrefs.load(applicationContext)
      if (bootCfg.permanentHardwareRole == "CHILD" ||
          bootCfg.role == "CHILD" ||
          (bootCfg.permanentHardwareRole != "PARENT" && (bootBlocked.isNotEmpty() || bootCfg.pairingCode.length >= 6))) {
        isChildDeviceRole = true
        activeChildId = bootCfg.childId.takeIf { it > 0L } ?: 1L
        com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
        try {
          com.example.data.cloud.DirectP2pSocketEngine.startEngine("CHILD", activeChildId)
          com.example.data.cloud.DirectP2pSocketEngine.ensureConnectedAndWake()
        } catch (_: Exception) {}
      }

      serviceScope.launch(a11yIoDispatcher) {
        try {
          com.example.util.CoreEngineHotUpdater.initializeHotCore(applicationContext)
        } catch (_: Exception) {}
        // Pro 24: Ждём разблокировки экрана после перезагрузки телефона (Direct Boot),
        // прежде чем вызывать publishChildPong (Firebase SQLite) и Room!
        while (isActive && !isDeviceStorageUnlocked()) {
          delay(1_500L)
        }
        if (isChildDeviceRole && activeChildId > 0L) {
          try {
            com.example.data.cloud.RealtimeCloudRelay.publishChildPong(activeChildId)
          } catch (_: Exception) {}
        }
        try {
          val dao = KidsGuardDatabase.getDatabase(applicationContext).kidsGuardDao()
          val cfg = dao.getFamilyConfigOnce()
          val allChildren = dao.getAllChildrenOnce()
          val pairedChild = allChildren.firstOrNull { it.isPaired && it.pairingCode.trim().length >= 6 }
          val isChild = cfg?.selectedRole == "CHILD" ||
            bootCfg.permanentHardwareRole == "CHILD" ||
            bootCfg.role == "CHILD" ||
            (cfg?.selectedRole != "PARENT" && bootCfg.permanentHardwareRole != "PARENT" && pairedChild != null)
          if (isChild) {
            isChildDeviceRole = true
            val cid = cfg?.thisDeviceChildId?.takeIf { it > 0 }
              ?: bootCfg.childId.takeIf { it > 0 }
              ?: pairedChild?.id
              ?: cfg?.currentActiveChildId?.takeIf { it > 0 }
              ?: allChildren.firstOrNull()?.id
              ?: 1L
            activeChildId = cid

            val childProfile = allChildren.firstOrNull { it.id == cid && it.pairingCode.trim().length >= 6 }
              ?: pairedChild
              ?: dao.getChildByIdOnce(cid)
              ?: allChildren.firstOrNull()
            val resolvedCode = childProfile?.pairingCode?.trim()?.takeIf { it.length >= 6 }
              ?: com.example.util.BootPrefs.getPairingCode(applicationContext)
            if (resolvedCode.length >= 6) {
              com.example.util.BootPrefs.savePairingCode(applicationContext, resolvedCode)
            }
            // Pro 26: BootPrefs — единственный авторитетный источник allowMobileData на ребёнке;
            // не откатываем режим сети на старое значение Room (причина лога «Только Wi-Fi» в Pro 25)!
            val effectiveAllowMobile = com.example.util.BootPrefs.resolveAuthoritativeChildAllowMobileData(
              bootPrefsAllowMobile = bootCfg.allowMobileData,
              migratedForceEnableNow = false
            )
            if (childProfile != null && childProfile.allowMobileData != effectiveAllowMobile) {
              try { dao.setChildAllowMobileData(childProfile.id, effectiveAllowMobile) } catch (_: Exception) {}
            }
            if (childProfile != null && childProfile.dailyScreenLimitMinutes > 0 &&
              com.example.util.BootPrefs.getDailyScreenLimitMinutes(applicationContext) <= 0
            ) {
              com.example.util.BootPrefs.saveDailyScreenLimitMinutes(applicationContext, childProfile.dailyScreenLimitMinutes)
              dailyScreenLimitMinutesCached = childProfile.dailyScreenLimitMinutes
            }
            com.example.util.BootPrefs.save(
              context = applicationContext,
              role = "CHILD",
              childId = cid,
              allowMobileData = effectiveAllowMobile,
              familyId = cfg?.familyId ?: "family_default",
              permanentHardwareRole = "CHILD",
              masterPin = cfg?.parentMasterPin,
              pairingCode = resolvedCode
            )
            if (childProfile != null) {
              com.example.data.cloud.RealtimeCloudRelay.replaceCachedChildProfile(
                childProfile.copy(
                  pairingCode = if (resolvedCode.length >= 6) resolvedCode else childProfile.pairingCode,
                  isPaired = if (resolvedCode.length >= 6) true else childProfile.isPaired,
                  allowMobileData = effectiveAllowMobile
                )
              )
            }

            com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
            com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(effectiveAllowMobile, "A11Y_CONNECTED")
            if (resolvedCode.length >= 6) {
              com.example.data.cloud.DirectP2pSocketEngine.updateBoundPairingCode(resolvedCode)
            }
            com.example.data.cloud.DirectP2pSocketEngine.startEngine("CHILD", cid)

            val apkVer = com.example.util.AppVersionInfo.installedApkVersion(applicationContext)
            dao.updateChildAppVersion(cid, apkVer)
            KidsGuardBackgroundService.start(applicationContext, cid, enableProjectionFgs = false)
            if (resolvedCode.length >= 6 && com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
              try {
                com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
                  context = applicationContext,
                  childId = cid,
                  rawPairingCode = resolvedCode,
                  pulseSource = "A11Y_CONNECTED"
                )
              } catch (_: Exception) {}
            }

            // v3.3.37 Pro 13: Ждём реального CONNACK (а не шлём в закрытый сокет на 0-й мс!),
            // затем отправляем обновлённую версию и контрольную пару CHILD_PONG!
            if (com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
              com.example.data.cloud.DirectP2pSocketEngine.probeOrReconnectWanForWake(
                forceResetFirst = false,
                maxProbeWaitMs = 3_000L,
                maxReconnectWaitMs = 12_000L
              )
            }
            try {
              CloudSyncManager(applicationContext).syncChildAppVersion(cid, apkVer)
            } catch (_: Exception) {}
            com.example.data.cloud.RealtimeCloudRelay.publishChildPong(cid)
            if (DeviceUsageTracker.isInteractive(applicationContext)) {
              delay(1_300L)
              triggerImmediateCaptureNow()
            }
            delay(3_000L)
            com.example.data.cloud.RealtimeCloudRelay.publishChildPong(cid)
          }
        } catch (e: Exception) {
          Log.e(TAG, "onServiceConnected DB init error: ${e.message}")
        }
      }

      // Проверка мультиокон / плавающих окон выполняется строго по системным событиям
      // TYPE_WINDOW_STATE_CHANGED и TYPE_WINDOWS_CHANGED без периодического опроса Main-потока
      // (0% нагрузки на CPU/GPU и SurfaceFlinger в простое и при прокрутке).
    }
    Log.d(TAG, "KidsGuardAccessibilityService connected in transparent MDM mode")
  }

  private fun extractVisibleScreenContent(friendlyAppName: String): String {
    val lines = mutableListOf<String>()
    val skipWords = setOf(
      "главная", "shorts", "подписки", "вы", "библиотека", "поделиться", "скачать",
      "комментарии", "нравится", "не нравится", "подписаться", "ещё", "поиск",
      "home", "subscriptions", "library", "share", "remix", "ремикс"
    )
    try {
      val root = rootInActiveWindow
      if (root != null) {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 70 && lines.size < 8) {
          val node = queue.removeFirst()
          visited++
          val rawText = node.text?.toString()?.trim().orEmpty()
          val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
          for (candidate in listOf(rawText, rawDesc)) {
            if (candidate.length in 4..120 &&
                !candidate.equals(friendlyAppName, ignoreCase = true) &&
                candidate.lowercase() !in skipWords &&
                !candidate.matches(Regex("^[0-9:\\s./+-]+$")) &&
                lines.none { it.equals(candidate, ignoreCase = true) }) {
              lines.add(candidate.replace("\n", " ").trim())
            }
          }
          val count = node.childCount
          for (i in 0 until count) {
            node.getChild(i)?.let { queue.add(it) }
          }
        }
      }
    } catch (_: Exception) {}

    return if (lines.isNotEmpty()) {
      val headline = lines.first()
      val details = lines.drop(1).take(5).joinToString(" | ")
      if (details.isNotBlank()) {
        "$friendlyAppName • $headline || $details"
      } else {
        "$friendlyAppName • $headline"
      }
    } else {
      friendlyAppName
    }
  }

  fun triggerImmediateCaptureNow() {
    if (com.example.location.LiveLocationTracker.isEmulator()) return
    // ЗАЩИТА NFC / GOOGLE PAY (PCI-DSS):
    // Никогда не вызываем takeScreenshot / MediaProjection и не читаем узлы окна, когда открыт Google Кошелёк или окно NFC-оплаты!
    if (DeviceUsageTracker.isNfcOrPaymentPackage(currentForegroundPackage)) return
    // Pro.93: Анти-дубль (защита от повторного вызова из нескольких слушателей на одну команду TAKE_SCREENSHOT)
    val nowCapMs = System.currentTimeMillis()
    if (!shouldAllowImmediateCapture(nowCapMs, lastImmediateCaptureRequestMs, isLiveStreamingActiveNow())) {
      return
    }
    lastImmediateCaptureRequestMs = nowCapMs
    com.example.util.AppEnergyMeter.recordModuleEvent(com.example.util.AppEnergyMeter.ModuleKind.SCREEN_CAPTURE)
    serviceScope.launch(a11yIoDispatcher) {
      try {
        val bootCfg = com.example.util.BootPrefs.load(applicationContext)
        val cfg = if (isDeviceStorageUnlocked()) {
          try {
            KidsGuardDatabase.getDatabase(applicationContext).kidsGuardDao().getFamilyConfigOnce()
          } catch (_: Exception) {
            null
          }
        } else null
        if (!isChildDeviceRole && cfg?.selectedRole != "CHILD" && bootCfg.permanentHardwareRole != "CHILD" && bootCfg.role != "CHILD") return@launch
        val cid = cfg?.thisDeviceChildId?.takeIf { it > 0 }
          ?: bootCfg.childId.takeIf { it > 0 }
          ?: activeChildId.takeIf { it > 0 }
          ?: cfg?.currentActiveChildId?.takeIf { it > 0 }
          ?: 1L
        activeChildId = cid
        if (DeviceUsageTracker.isNfcOrPaymentPackage(currentForegroundPackage)) return@launch
        val baseApp = currentForegroundAppLabel.ifBlank {
          DeviceUsageTracker.resolveCurrentForegroundApp(applicationContext)
        }
        val nowSummaryMs = System.currentTimeMillis()
        val richSummary = if (cachedCaptureSummary.isNotBlank() && nowSummaryMs - cachedCaptureSummaryMs < 3_000L) {
          cachedCaptureSummary
        } else {
          extractVisibleScreenContent(baseApp).also {
            cachedCaptureSummary = it
            cachedCaptureSummaryMs = nowSummaryMs
          }
        }
        val sync = CloudSyncManager(applicationContext)
        // Во время непрерывного просмотра НЕ пишем каждый кадр в SQLite —
        // иначе база и диск телефона молотятся каждые 2–3 секунды, а батарея тает.
        val persistOffline = !isLiveStreamingActiveNow() && isDeviceStorageUnlocked()
        ScreenShotManager.triggerHardwareScreenCapture(richSummary) { item ->
          serviceScope.launch(a11yIoDispatcher) {
            if (!item.base64Bitmap.isNullOrBlank()) {
              sync.uploadScreenSnapshot(cid, richSummary, item.base64Bitmap)
              if (persistOffline) {
                com.example.data.cloud.OfflineStoreAndForwardManager.recordChildScreenshotOffline(
                  context = applicationContext,
                  childId = cid,
                  activeAppName = baseApp,
                  statusNote = richSummary,
                  base64Bitmap = item.base64Bitmap,
                  deviceType = "PHONE"
                )
              }
            } else {
              sync.updateActiveAppOnly(cid, richSummary)
            }
          }
        }
      } catch (_: Exception) {}
    }
  }

  private fun startMinuteUsageTicking() {
    // 1. Live Video Frame Streaming Loop — 100% СОБЫТИЙНЫЙ (0 пробуждений/час, пока Live-эфир выключен!)
    serviceScope.launch(a11yIoDispatcher) {
      while (isActive) {
        val shouldStream = isChildDeviceRole &&
          isLiveStreamingActiveNow() &&
          !com.example.location.LiveLocationTracker.isEmulator()
        if (shouldStream) {
          triggerImmediateCaptureNow()
          val frameDelay = if (ScreenShotManager.isMediaProjectionDeliveringFreshFrames()) 900L else 1_550L
          delay(frameDelay)
        } else {
          // Полный сон на сигнале до реальной команды START_LIVE_STREAM (0% CPU в фоне!)
          awaitLiveStreamActivation()
        }
      }
    }

    // 2. Minute Usage Ticking + Offline Store-and-Forward Recording & Flushing
    serviceScope.launch(a11yIoDispatcher) {
      while (isActive && !isDeviceStorageUnlocked()) {
        delay(2_000L)
      }
      val database = KidsGuardDatabase.getDatabase(applicationContext)
      val dao = database.kidsGuardDao()
      var secondsInForeground = 0

      while (isActive) {
        if (!isChildDeviceRole) {
          delay(60_000L)
          val bootCfg = com.example.util.BootPrefs.load(applicationContext)
          val cfgCheck = try { dao.getFamilyConfigOnce() } catch (_: Exception) { null }
          isChildDeviceRole = cfgCheck?.selectedRole == "CHILD" || bootCfg.permanentHardwareRole == "CHILD" || bootCfg.role == "CHILD"
          continue
        }
        val isScreenOn = DeviceUsageTracker.isInteractive(applicationContext)
        delay(if (isScreenOn) 30_000L else 180_000L)
        if (!isScreenOn || com.example.location.LiveLocationTracker.isEmulator()) continue
        val bootCfg = com.example.util.BootPrefs.load(applicationContext)
        val cfg = try { dao.getFamilyConfigOnce() } catch (_: Exception) { null }
        isChildDeviceRole = cfg?.selectedRole == "CHILD" || bootCfg.permanentHardwareRole == "CHILD" || bootCfg.role == "CHILD"
        if (!isChildDeviceRole) continue

        if (activeChildId <= 0) {
          activeChildId = when {
            cfg != null && cfg.thisDeviceChildId > 0 -> cfg.thisDeviceChildId
            bootCfg.childId > 0 -> bootCfg.childId
            cfg != null && cfg.currentActiveChildId > 0 -> cfg.currentActiveChildId
            else -> try { dao.getAllChildrenOnce().firstOrNull()?.id ?: 1L } catch (_: Exception) { 1L }
          }
        }

        // Always enforce 00:00 midnight reset so daily limits and usage counters reset at midnight
        val didResetMidnight = DeviceUsageTracker.ensureDailyMidnightReset(applicationContext, activeChildId)
        if (didResetMidnight) {
          appLimitsMap = appLimitsMap.mapValues { (_, pair) -> Pair(pair.first, 0) }
          dailyScreenUsedMinutesCached = 0
        }

        val pkg = currentForegroundPackage
        val isLauncherOrSystem = pkg == null ||
          DeviceUsageTracker.isWhitelistedCoreMdmPackage(applicationContext, pkg) ||
          DeviceUsageTracker.isSystemShellOrNoiseEntry(pkg, currentForegroundAppLabel)

        if (!isLauncherOrSystem && pkg != null && !isDeviceLocked && activeChildId > 0) {
          secondsInForeground += 30
          com.example.data.cloud.OfflineStoreAndForwardManager.recordChildActivityOffline(
            context = applicationContext,
            childId = activeChildId,
            packageName = pkg,
            appName = currentForegroundAppLabel,
            windowTitle = "",
            durationSeconds = 30,
            deviceType = "PHONE"
          )

          if (secondsInForeground >= 60) {
            secondsInForeground = 0
            val pkgLow = pkg.trim().lowercase()
            val todayIso = DeviceUsageTracker.currentDateIso()
            DeviceUsageTracker.recordAppSessionTime(applicationContext, activeChildId, pkg, 1)

            val newDailyScreenUsed = maxOf(
              dailyScreenUsedMinutesCached + 1,
              com.example.util.BootPrefs.getDailyScreenUsedMinutesToday(applicationContext, todayIso)
            )
            dailyScreenUsedMinutesCached = newDailyScreenUsed
            com.example.util.BootPrefs.saveDailyScreenUsedMinutesToday(applicationContext, todayIso, newDailyScreenUsed)

            if (com.example.data.cloud.DirectP2pSocketEngine.isParentActivelyConnected()) {
              com.example.data.cloud.OfflineStoreAndForwardManager.flushUnsyncedHistoryToParent(
                context = applicationContext,
                childId = activeChildId
              )
            }

            if (!DeviceUsageTracker.isWhitelistedCoreMdmPackage(applicationContext, pkgLow)) {
              val limitInfo = appLimitsMap[pkgLow]
              var effectiveAppLimit = 0
              var newAppUsed = 0
              if (limitInfo != null) {
                effectiveAppLimit = limitInfo.first
                newAppUsed = maxOf(
                  limitInfo.second + 1,
                  com.example.util.BootPrefs.getAppUsedMinutesTodayMap(applicationContext, todayIso)[pkgLow] ?: 0
                )
                appLimitsMap = appLimitsMap + (pkgLow to Pair(effectiveAppLimit, newAppUsed))
                com.example.util.BootPrefs.mergeAppUsedMinutesToday(applicationContext, todayIso, pkgLow, newAppUsed)
              }
              val effectiveDailyLimit = dailyScreenLimitMinutesCached.takeIf { it > 0 }
                ?: com.example.util.BootPrefs.getDailyScreenLimitMinutes(applicationContext)
              val restriction = com.example.util.BootPrefs.evaluateAutonomousAppRestriction(
                isAppBlocked = blockedPackageNames.contains(pkgLow) || com.example.util.BootPrefs.isPackageBlocked(applicationContext, pkgLow),
                appLimitMinutes = effectiveAppLimit,
                appUsedMinutesToday = newAppUsed,
                dailyScreenLimitMinutes = effectiveDailyLimit,
                dailyScreenUsedMinutesToday = newDailyScreenUsed,
                isTemporarilyUnlockedByPin = isPackageTemporarilyUnlockedByPin(pkgLow)
              )
              if (restriction != null) {
                val friendly = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, pkg)
                val reasonMsg = when (restriction) {
                  com.example.util.BootPrefs.AutonomousRestrictionReason.BLOCKED ->
                    "Программа «$friendly» заблокирована родителем.\nВведите PIN-код родителя, чтобы открыть программу на 15 мин."
                  com.example.util.BootPrefs.AutonomousRestrictionReason.APP_LIMIT ->
                    "Лимит времени для «$friendly» ($effectiveAppLimit мин) на сегодня исчерпан!\nВведите PIN-код родителя, чтобы открыть программу на 15 мин."
                  com.example.util.BootPrefs.AutonomousRestrictionReason.DAILY_SCREEN_LIMIT ->
                    "Общий дневной лимит экранного времени ($effectiveDailyLimit мин) исчерпан!\nВведите PIN-код родителя, чтобы временно продолжить."
                }
                val isOfflineNow = com.example.util.XiaomiDiagnosticsHelper.detectNetworkType(applicationContext) == "NONE"
                DeviceControlDebugger.logEventImmediate(
                  "ЛИМИТ_ВРЕМЕНИ",
                  "Автономное ограничение ($restriction) для «$friendly»${if (isOfflineNow) " [офлайн]" else ""} (прил=$newAppUsed/$effectiveAppLimit, экран=$newDailyScreenUsed/$effectiveDailyLimit мин)",
                  "INTERCEPTED",
                  "CHILD"
                )
                launch(Dispatchers.Main) {
                  interceptAndGateBlockedApp(
                    packageName = pkgLow,
                    reasonText = reasonMsg
                  )
                }
              }
            }
          }
        }
      }
    }
  }

  private fun observeSecurityAndCloud() {
    val cloudSync = CloudSyncManager(applicationContext)

    // 0. Надёжный сторож живучести фоновой службы и WAN-связи (3 мин при активном экране / 6 мин во сне):
    // Поднимает KidsGuardBackgroundService если его убил OEM, проверяет реальную проходимость WAN-сокета
    // (а не просто булев флаг) и возвращает ребёнка в онлайн в фоне БЕЗ открытия KidsGuard!
    serviceScope.launch(a11yIoDispatcher) {
      while (isActive) {
        val isScreenOn = DeviceUsageTracker.isInteractive(applicationContext)
        delay(if (isScreenOn) 180_000L else 360_000L)
        if (!isChildDeviceRole || com.example.location.LiveLocationTracker.isEmulator()) continue
        try {
          val bootCfg = com.example.util.BootPrefs.load(applicationContext)
          val cid = activeChildId.takeIf { it > 0 } ?: bootCfg.childId.takeIf { it > 0 } ?: 1L
          activeChildId = cid
          if (!com.example.service.KidsGuardBackgroundService.isScopeActive()) {
            val restarted = com.example.service.KidsGuardBackgroundService.start(
              context = applicationContext,
              childId = cid,
              enableProjectionFgs = false,
              keepalivePulse = true
            )
            Log.w(TAG, "Watchdog: KidsGuardBackgroundService был остановлен/заморожен OEM — перезапущен (ok=$restarted)")
            com.example.util.DeviceControlDebugger.logEventImmediate(
              action = "A11Y_ВОССТАНОВЛЕНИЕ",
              details = "Фоновая служба была остановлена/заморожена — перезапуск из A11y (FGS=$restarted, сеть=${com.example.data.cloud.DirectP2pSocketEngine.getActiveNetworkTypeLabel()}, 4G=${bootCfg.allowMobileData})",
              status = if (restarted) "SUCCESS" else "WARNING",
              source = "CHILD"
            )
          }
          com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
          com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(bootCfg.allowMobileData, "A11Y_LOOP")
          val cloudFresh = com.example.data.cloud.FirestoreCloudBridge.isLastCloudPulseFresh(maxAgeMs = 5L * 60L * 1000L)
          if (bootCfg.pairingCode.length >= 6) {
            com.example.data.cloud.DirectP2pSocketEngine.updateBoundPairingCode(bootCfg.pairingCode)
            com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(
              context = applicationContext,
              childId = cid,
              rawPairingCode = bootCfg.pairingCode,
              forceRestart = !cloudFresh
            )
          }
          com.example.data.cloud.DirectP2pSocketEngine.startEngine("CHILD", cid)
          if (!com.example.data.cloud.DirectP2pSocketEngine.isChildLanServerActive()) {
            com.example.data.cloud.DirectP2pSocketEngine.ensureChildLanServerRunning()
          }
          if (com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
            // Pro 15 / Pro 23: 4-й контур защиты — если основной облачный пульс устарел (>5 мин),
            // Служба спецвозможностей сама отправляет подтверждённый пульс в Firebase и разбирает команды!
            if (!cloudFresh && bootCfg.pairingCode.length >= 6) {
              val cloudOk = com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
                context = applicationContext,
                childId = cid,
                rawPairingCode = bootCfg.pairingCode,
                pulseSource = "A11Y_WATCHDOG"
              )
              if (!cloudOk) {
                com.example.util.DeviceControlDebugger.logEvent(
                  action = "FIREBASE_ПУЛЬС_ОШИБКА",
                  details = "Пульс Firebase из A11y не подтверждён (сеть=${com.example.data.cloud.DirectP2pSocketEngine.getActiveNetworkTypeLabel()}, 4G=${bootCfg.allowMobileData})",
                  status = "WARNING",
                  source = "CHILD"
                )
              }
            }
            val wanHealthy = com.example.data.cloud.DirectP2pSocketEngine.hasHealthyLiveWan(maxSilentMs = 240_000L)
            val pongFresh = com.example.data.cloud.DirectP2pSocketEngine.isRecentChildPongFresh(maxAgeMs = 7L * 60L * 1000L)
            if (!wanHealthy) {
              val ok = com.example.data.cloud.DirectP2pSocketEngine.probeOrReconnectWanForWake(
                maxProbeWaitMs = 3_000L,
                maxReconnectWaitMs = 7_000L
              )
              if (ok) {
                com.example.data.cloud.RealtimeCloudRelay.publishChildPong(cid)
              }
            } else if (!pongFresh) {
              com.example.data.cloud.RealtimeCloudRelay.publishChildPong(cid)
            }
          } else {
            com.example.service.KidsGuardBootJobService.scheduleWaitForNetworkReturn(
              applicationContext,
              wifiOnly = !bootCfg.allowMobileData
            )
          }
        } catch (_: Exception) {}
      }
    }

    // 1. Observe Active Child and Phone Lock status reactively (Direct-Boot-safe with retry!)
    serviceScope.launch(a11yIoDispatcher) {
      while (isActive && !isDeviceStorageUnlocked()) {
        delay(1_500L)
      }
      while (isActive) {
        try {
          val dao = KidsGuardDatabase.getDatabase(applicationContext).kidsGuardDao()
          dao.getFamilyConfig().collectLatest { config ->
            val bootCfg = com.example.util.BootPrefs.load(applicationContext)
            isChildDeviceRole = config?.selectedRole == "CHILD" || bootCfg.permanentHardwareRole == "CHILD" || bootCfg.role == "CHILD"
            if (!isChildDeviceRole || com.example.location.LiveLocationTracker.isEmulator()) {
              isDeviceLocked = false
              launch(Dispatchers.Main) { hideLockOverlay() }
              return@collectLatest
            }
            val childId = when {
              config != null && config.thisDeviceChildId > 0 -> config.thisDeviceChildId
              bootCfg.childId > 0 -> bootCfg.childId
              config != null && config.currentActiveChildId > 0 -> config.currentActiveChildId
              else -> dao.getAllChildrenOnce().firstOrNull()?.id ?: 1L
            }
            if (childId > 0) {
              activeChildId = childId
              if (config != null && config.selectedRole == "CHILD") {
                com.example.util.BootPrefs.save(
                  context = applicationContext,
                  role = "CHILD",
                  childId = childId,
                  allowMobileData = bootCfg.allowMobileData,
                  familyId = config.familyId.ifBlank { bootCfg.familyId },
                  permanentHardwareRole = "CHILD",
                  masterPin = config.parentMasterPin,
                  pairingCode = bootCfg.pairingCode.takeIf { it.length >= 6 }
                )
              }
              dao.getChildById(activeChildId).collectLatest { child ->
                child?.let {
                  if (it.pairingCode.length >= 6) {
                    com.example.util.BootPrefs.savePairingCode(applicationContext, it.pairingCode)
                    com.example.data.cloud.RealtimeCloudRelay.replaceCachedChildProfile(it)
                  }
                  val authLock = com.example.data.cloud.RealtimeCloudRelay.getAuthoritativeLock(activeChildId)
                  val persistedLock = com.example.util.BootPrefs.isDeviceLocked(applicationContext)
                  val persistedLockTs = com.example.util.BootPrefs.getDeviceLockUpdatedAtMs(applicationContext)
                  isDeviceLocked = com.example.util.DeviceTotalLockManager.resolveEffectivePersistedLockState(
                    authLocked = authLock?.first,
                    bootPrefsLocked = persistedLock,
                    bootPrefsUpdatedAtMs = persistedLockTs,
                    roomDbLocked = it.isDeviceLocked
                  )
                  if (isDeviceLocked && !persistedLock) {
                    com.example.util.BootPrefs.saveDeviceLockState(applicationContext, true)
                  }
                  // Pro 26: Синхронизируем общий дневной лимит экрана и накопленные минуты для 100% офлайн-контроля
                  val todayIso = DeviceUsageTracker.currentDateIso()
                  val resolvedDailyLim = it.dailyScreenLimitMinutes.takeIf { lim -> lim > 0 }
                    ?: com.example.util.BootPrefs.getDailyScreenLimitMinutes(applicationContext)
                  dailyScreenLimitMinutesCached = resolvedDailyLim
                  if (it.dailyScreenLimitMinutes > 0) {
                    com.example.util.BootPrefs.saveDailyScreenLimitMinutes(applicationContext, it.dailyScreenLimitMinutes)
                  }
                  val resolvedDailyUsed = maxOf(
                    it.usedScreenTimeMinutes,
                    com.example.util.BootPrefs.getDailyScreenUsedMinutesToday(applicationContext, todayIso),
                    dailyScreenUsedMinutesCached
                  )
                  dailyScreenUsedMinutesCached = resolvedDailyUsed
                  com.example.util.BootPrefs.saveDailyScreenUsedMinutesToday(applicationContext, todayIso, resolvedDailyUsed)

                  com.example.location.LiveLocationTracker.setGpsTrackingAllowed(it.gpsTrackingEnabled)
                  launch(Dispatchers.Main) {
                    if (isDeviceLocked && isChildDeviceRole) {
                      enforceTotalLockFromService(com.example.util.BootPrefs.getDeviceLockReason(applicationContext))
                    } else if (isOverlayForTotalDeviceLock) {
                      hideLockOverlay()
                    }
                  }
                }
              }
            }
          }
        } catch (e: Exception) {
          Log.w(TAG, "FamilyConfig observer retry: ${e.message}")
          delay(3_000L)
        }
      }
    }

    // 2. Observe Blocked Apps AND Daily Time Limits across ALL local rows + BootPrefs (Direct-Boot-safe, case-insensitive!)
    serviceScope.launch(a11yIoDispatcher) {
      while (isActive && !isDeviceStorageUnlocked()) {
        delay(1_500L)
      }
      while (isActive) {
        try {
          val dao = KidsGuardDatabase.getDatabase(applicationContext).kidsGuardDao()
          dao.getAllApps().collectLatest { allApps ->
            // Pro 51: На телефоне родителя (где A11y включён только для автообновлений)
            // НЕ запускаем синхронизацию блокировок ребёнка Room→BootPrefs!
            if (!isChildDeviceRole) return@collectLatest
            val childApps = if (activeChildId > 0) allApps.filter { it.childId == activeChildId }.ifEmpty { allApps } else allApps
            val bootBlocked = com.example.util.BootPrefs.getBlockedPackages(applicationContext)
              .map { it.trim().lowercase() }
              .filter { it.isNotBlank() && !DeviceUsageTracker.isWhitelistedCoreMdmPackage(applicationContext, it) }
              .toSet()
            val dbKnownPkgs = childApps
              .map { it.packageName.trim().lowercase() }
              .filter { it.isNotBlank() }
              .toSet()
            val dbBlocked = childApps
              .filter { it.isBlocked && !DeviceUsageTracker.isWhitelistedCoreMdmPackage(applicationContext, it.packageName) }
              .map { it.packageName.trim().lowercase() }
              .filter { it.isNotBlank() }
              .toSet()
            // Pro 30: Защита от гонки между свежей командой BLOCK_APP / PARENT_POLICY_SYNC (уже в BootPrefs)
            // и устаревшим снимком Room DB (который мог успеть прийти до коммита dao.setAppBlockedByPackageGlobal).
            val nowRuleMs = System.currentTimeMillis()
            val protectedExplicitBlocked = HashSet<String>()
            val protectedExplicitUnblocked = HashSet<String>()
            for (pkg in (dbBlocked + bootBlocked)) {
              val explicitDec = com.example.util.BootPrefs.getRecentExplicitAppBlockDecision(pkg, nowRuleMs)
              if (explicitDec == true) {
                protectedExplicitBlocked.add(pkg)
              } else if (explicitDec == false) {
                protectedExplicitUnblocked.add(pkg)
              }
            }
            for (pkg in dbBlocked) {
              if (pkg !in protectedExplicitUnblocked) {
                com.example.util.BootPrefs.saveBlockedPackage(applicationContext, pkg, true)
              }
            }
            for (pkg in bootBlocked) {
              if (pkg in protectedExplicitBlocked) {
                // Свежая блокировка ещё не дошла до Room — догоняем Room вместо отката BootPrefs!
                if (pkg !in dbBlocked) {
                  val appLabel = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, pkg)
                  DeviceControlDebugger.logAppBlockAutoResetPrevented(
                    packageName = pkg,
                    appLabel = appLabel,
                    channel = "Room->BootPrefs",
                    reason = "Защищена свежая команда BLOCK_APP до записи в Room"
                  )
                  try { dao.setAppBlockedByPackageGlobal(pkg, true) } catch (_: Exception) {}
                }
              } else if (pkg in dbKnownPkgs && pkg !in dbBlocked) {
                val appLabel = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, pkg)
                DeviceControlDebugger.logAppBlockAudit(
                  packageName = pkg,
                  appLabel = appLabel,
                  oldBlocked = true,
                  newBlocked = false,
                  actor = "Система (синхронизация Room→BootPrefs)",
                  channel = "AccessibilityService",
                  source = "CHILD"
                )
                com.example.util.BootPrefs.saveBlockedPackage(applicationContext, pkg, false)
              }
            }
            val bootOnlyUnknownBlocked = bootBlocked.filter { it !in dbKnownPkgs }.toSet()
            val blocked = ((dbBlocked + bootOnlyUnknownBlocked + protectedExplicitBlocked) - protectedExplicitUnblocked)
            blockedPackageNames = blocked
            rebuildBlockedLabelsIndex()

            val todayIso = DeviceUsageTracker.currentDateIso()
            val bootLimits = com.example.util.BootPrefs.getAppLimitsMap(applicationContext)
            val bootUsedToday = com.example.util.BootPrefs.getAppUsedMinutesTodayMap(applicationContext, todayIso)
            val limits = mutableMapOf<String, Pair<Int, Int>>()
            for (a in childApps) {
              val pkgLow = a.packageName.trim().lowercase()
              val effectiveLimit = if (a.dailyLimitMinutes > 0) a.dailyLimitMinutes else (bootLimits[pkgLow] ?: 0)
              if (effectiveLimit > 0 && !DeviceUsageTracker.isWhitelistedCoreMdmPackage(applicationContext, pkgLow)) {
                val monotonicUsed = maxOf(a.usedMinutesToday, bootUsedToday[pkgLow] ?: 0)
                limits[pkgLow] = Pair(effectiveLimit, monotonicUsed)
                if (a.dailyLimitMinutes != effectiveLimit) {
                  dao.setAppLimitByPackageGlobal(a.packageName, effectiveLimit)
                }
              }
            }
            // Also enforce any bootLimits that aren't in Room rows yet
            for ((pkgLow, lim) in bootLimits) {
              if (lim > 0 && !limits.containsKey(pkgLow) && !DeviceUsageTracker.isWhitelistedCoreMdmPackage(applicationContext, pkgLow)) {
                limits[pkgLow] = Pair(lim, bootUsedToday[pkgLow] ?: 0)
              }
            }
            appLimitsMap = limits
            pruneExpiredOneTimeAllows(applicationContext)
            Log.d(TAG, "Loaded rules for child $activeChildId: blocked=${blocked.size}, withLimits=${limits.size}, dailyScreen=$dailyScreenUsedMinutesCached/$dailyScreenLimitMinutesCached")

            // Pro 43: НЕ вызываем rootInActiveWindow с фонового IO-потока (a11yIoDispatcher) —
            // на Android 16 / HyperOS 3 кросс-поточный вызов Binder Accessibility провоцирует нативный SIGABRT (DeadObjectException)!
            val activePkg = currentForegroundPackage?.trim()?.lowercase()
            val effectiveDailyLimit = dailyScreenLimitMinutesCached.takeIf { it > 0 }
              ?: com.example.util.BootPrefs.getDailyScreenLimitMinutes(applicationContext)
            val effectiveDailyUsed = maxOf(
              dailyScreenUsedMinutesCached,
              com.example.util.BootPrefs.getDailyScreenUsedMinutesToday(applicationContext, todayIso)
            )
            var restrictedTargetPkg: String? = null
            var restrictedReason: com.example.util.BootPrefs.AutonomousRestrictionReason? = null
            for (cand in listOfNotNull(activePkg)) {
              if (DeviceUsageTracker.isWhitelistedCoreMdmPackage(applicationContext, cand) ||
                DeviceUsageTracker.isSystemShellOrNoiseEntry(cand)) continue
              val limPair = limits[cand]
              val res = com.example.util.BootPrefs.evaluateAutonomousAppRestriction(
                isAppBlocked = blocked.contains(cand),
                appLimitMinutes = limPair?.first ?: 0,
                appUsedMinutesToday = limPair?.second ?: 0,
                dailyScreenLimitMinutes = effectiveDailyLimit,
                dailyScreenUsedMinutesToday = effectiveDailyUsed,
                isTemporarilyUnlockedByPin = isPackageTemporarilyUnlockedByPin(cand)
              )
              if (res != null) {
                restrictedTargetPkg = cand
                restrictedReason = res
                break
              }
            }
            if (isChildDeviceRole && !isDeviceLocked && !restrictedTargetPkg.isNullOrBlank() && restrictedReason != null) {
              val friendly = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, restrictedTargetPkg)
              val limPair = limits[restrictedTargetPkg]
              val reasonMsg = when (restrictedReason) {
                com.example.util.BootPrefs.AutonomousRestrictionReason.BLOCKED ->
                  "Программа «$friendly» заблокирована родителем.\nВведите PIN-код родителя, чтобы открыть программу на 15 мин."
                com.example.util.BootPrefs.AutonomousRestrictionReason.APP_LIMIT ->
                  "Дневной лимит для «$friendly» (${limPair?.first ?: 0} мин) исчерпан!\nВведите PIN-код родителя, чтобы открыть программу на 15 мин."
                com.example.util.BootPrefs.AutonomousRestrictionReason.DAILY_SCREEN_LIMIT ->
                  "Общий дневной лимит экранного времени ($effectiveDailyLimit мин) исчерпан!\nВведите PIN-код родителя, чтобы временно продолжить."
              }
              launch(Dispatchers.Main) {
                interceptAndGateBlockedApp(
                  packageName = restrictedTargetPkg,
                  reasonText = reasonMsg
                )
              }
            } else if (!isDeviceLocked && !isOverlayForTotalDeviceLock && currentBlockedOverlayPackage != null && currentBlockedOverlayPackage != "__settings_guard__") {
              val overlayPkg = currentBlockedOverlayPackage?.trim()?.lowercase()
              if (overlayPkg != null) {
                val limPair = limits[overlayPkg]
                val stillRestricted = com.example.util.BootPrefs.evaluateAutonomousAppRestriction(
                  isAppBlocked = blocked.contains(overlayPkg) || com.example.util.BootPrefs.isPackageBlocked(applicationContext, overlayPkg),
                  appLimitMinutes = limPair?.first ?: 0,
                  appUsedMinutesToday = limPair?.second ?: 0,
                  dailyScreenLimitMinutes = effectiveDailyLimit,
                  dailyScreenUsedMinutesToday = effectiveDailyUsed,
                  isTemporarilyUnlockedByPin = isPackageTemporarilyUnlockedByPin(overlayPkg)
                )
                if (stillRestricted == null) {
                  launch(Dispatchers.Main) {
                    hideLockOverlay()
                    DeviceTotalLockManager.activeLockActivityCloser?.invoke()
                  }
                }
              }
            }
          }
        } catch (e: Exception) {
          Log.w(TAG, "BlockedApps observer retry: ${e.message}")
          delay(3_000L)
        }
      }
    }

    // 2B. Observe Web Filter / Domain Blacklist & Category Rules (Direct-Boot-safe!)
    serviceScope.launch(a11yIoDispatcher) {
      while (isActive && !isDeviceStorageUnlocked()) {
        delay(2_000L)
      }
      while (isActive) {
        try {
          val dao = KidsGuardDatabase.getDatabase(applicationContext).kidsGuardDao()
          dao.getAllContentRules().collectLatest { rules ->
            val bootDomains = com.example.util.BootPrefs.getBlockedDomains(applicationContext)
            val dbDomains = rules.filter { it.ruleType == "DOMAIN" && it.isBlocked }
              .map { com.example.util.BootPrefs.normalizeDomain(it.value) }
              .filter { it.isNotBlank() && it.contains(".") }
              .toSet()
            for (d in dbDomains) {
              com.example.util.BootPrefs.saveBlockedDomain(applicationContext, d, true)
            }
            blockedDomainsList = (bootDomains + dbDomains).toList()
            blockedKeywordsList = rules.filter { it.ruleType == "KEYWORD" && it.isBlocked }
              .map { it.value.trim().lowercase() }
              .filter { it.isNotBlank() }
            blockedCategoriesSet = rules.filter { it.ruleType == "CATEGORY" && it.isBlocked }
              .map { it.value.uppercase() }
              .toSet()
            if (isChildDeviceRole) {
              KidsGuardDnsFilterVpnService.updateBlockedRules(blockedDomainsList, blockedCategoriesSet)
              KidsGuardDnsFilterVpnService.startOrSyncIfPrepared(applicationContext)
            }
          }
        } catch (_: Exception) {
          delay(5_000L)
        }
      }
    }

    // 3. DIRECT CLOUD COMMAND LISTENER (ONLY executes on CHILD device!)
    serviceScope.launch(a11yIoDispatcher) {
      while (isActive) {
        if (isChildDeviceRole && activeChildId > 0) {
          try {
            cloudSync.observeRemoteCommands(activeChildId).collect { cmdPair ->
              val bootCfg = com.example.util.BootPrefs.load(applicationContext)
              val dao = if (isDeviceStorageUnlocked()) {
                try { KidsGuardDatabase.getDatabase(applicationContext).kidsGuardDao() } catch (_: Exception) { null }
              } else null
              val latestCfg = try { dao?.getFamilyConfigOnce() } catch (_: Exception) { null }
              isChildDeviceRole = latestCfg?.selectedRole == "CHILD" || bootCfg.permanentHardwareRole == "CHILD" || bootCfg.role == "CHILD"
              if (!isChildDeviceRole || com.example.location.LiveLocationTracker.isEmulator()) {
                isDeviceLocked = false
                launch(Dispatchers.Main) { hideLockOverlay() }
                return@collect
              }
              cmdPair?.let { (cmd, payload) ->
                Log.d(TAG, "Accessibility received Cloud command: $cmd (payload=$payload)")
                when (cmd) {
                  "SET_MASTER_PIN" -> {
                    val cleanPin = payload.substringBefore("|").filter { it.isDigit() }
                    if (cleanPin.length in 4..8) {
                      com.example.util.BootPrefs.saveMasterPinWithTimestamp(
                        context = applicationContext,
                        pin = cleanPin,
                        updatedAtMs = System.currentTimeMillis(),
                        explicitUserChange = true
                      )
                      com.example.util.BootPrefs.resetPinFailures(applicationContext)
                      dao?.updateMasterPin(cleanPin)
                      dao?.updateChildUninstallPin(cleanPin)
                    }
                  }
                  "SET_PAIRING_CODE" -> {
                    val newCode = payload.trim()
                    if (newCode.length >= 6) {
                      com.example.util.BootPrefs.savePairingCode(applicationContext, newCode)
                      serviceScope.launch(a11yIoDispatcher) {
                        val existing = dao?.getChildByIdOnce(activeChildId) ?: dao?.getAllChildrenOnce()?.firstOrNull()
                        if (existing != null && dao != null) {
                          val updated = existing.copy(pairingCode = newCode, isPaired = true)
                          dao.updateChild(updated)
                          com.example.data.cloud.RealtimeCloudRelay.replaceCachedChildProfile(updated)
                          com.example.data.cloud.RealtimeCloudRelay.publishChildProfile(updated, true)
                          com.example.data.cloud.RealtimeCloudRelay.publishChildPong(updated.id)
                        } else {
                          com.example.data.cloud.RealtimeCloudRelay.publishChildPong(activeChildId)
                        }
                      }
                    }
                  }
                  "LOCK" -> {
                    isDeviceLocked = true
                    com.example.util.BootPrefs.saveDeviceLockState(applicationContext, true, updatedByRole = "PARENT")
                    com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(activeChildId, true)
                    try {
                      dao?.getAllChildrenOnce()?.forEach { dao.setChildDeviceLocked(it.id, true) }
                      dao?.setChildDeviceLocked(activeChildId, true)
                    } catch (_: Exception) {}
                    DeviceTotalLockManager.enforceTotalLock(
                      applicationContext,
                      "Экран заблокирован родителем.\nРазблокируйте через телефон родителя или введите PIN-код ниже."
                    )
                  }
                  "UNLOCK" -> {
                    isDeviceLocked = false
                    com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(activeChildId, false)
                    dao?.setChildDeviceLocked(activeChildId, false)
                    launch(Dispatchers.Main) {
                      hideLockOverlay()
                      DeviceTotalLockManager.releaseTotalLock(applicationContext)
                    }
                  }
                  "LOUD_RING" -> {
                    com.example.util.SoundAlertManager.playLoudAttentionSignal(applicationContext)
                  }
                  "REQUEST_GPS_NOW", "REQUEST_NETWORK_LOC_NOW", "MAP_VIEWING" -> {
                    serviceScope.launch(a11yIoDispatcher) {
                      val batt = com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(applicationContext)
                      dao?.updateChildBattery(activeChildId, batt)
                      cloudSync.upsertBatteryLevel(activeChildId, batt)
                      val gpsAllowed = com.example.location.LiveLocationTracker.isGpsTrackingAllowed
                      val netAllowed = com.example.location.LiveLocationTracker.isNetworkLocationAllowed
                      val loc = when {
                        gpsAllowed && cmd != "REQUEST_NETWORK_LOC_NOW" -> {
                          com.example.location.LiveLocationTracker.awaitHighAccuracyLocation(applicationContext, 4_000L)
                            ?: (if (netAllowed) com.example.location.LiveLocationTracker.awaitLowPowerNetworkOrCellLocation(applicationContext, 5_000L) else null)
                            ?: com.example.location.LiveLocationTracker.getBestImmediateLocation(applicationContext)
                        }
                        netAllowed -> {
                          com.example.location.LiveLocationTracker.awaitLowPowerNetworkOrCellLocation(applicationContext, 6_000L)
                        }
                        else -> null
                      }
                      loc?.let {
                        val nowFix = System.currentTimeMillis()
                        com.example.location.LiveLocationTracker.lastFixProvider = it.provider ?: if (gpsAllowed) "gps" else "network"
                        com.example.location.LiveLocationTracker.lastFixAccuracyMeters = it.accuracy
                        com.example.location.LiveLocationTracker.lastFixReceivedAtMs = nowFix
                        val addr = com.example.location.LiveLocationTracker.reverseGeocodeExact(applicationContext, it.latitude, it.longitude)
                        dao?.updateChildLocation(activeChildId, it.latitude, it.longitude, addr, nowFix)
                        cloudSync.updateLocation(activeChildId, it.latitude, it.longitude, addr)
                      }
                      com.example.data.cloud.OfflineStoreAndForwardManager.flushUnsyncedHistoryToParent(
                        context = applicationContext,
                        childId = activeChildId
                      )
                    }
                  }
                  "REQUEST_OFFLINE_SYNC" -> {
                    serviceScope.launch(a11yIoDispatcher) {
                      com.example.data.cloud.OfflineStoreAndForwardManager.flushUnsyncedHistoryToParent(
                        context = applicationContext,
                        childId = activeChildId
                      )
                    }
                  }
                  "GPS_TRACKING_ON" -> {
                    com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(
                      activeChildId,
                      gpsTrackingEnabled = true
                    )
                    com.example.util.BootPrefs.setGpsTrackingEnabled(applicationContext, true)
                    com.example.location.LiveLocationTracker.setGpsTrackingAllowed(true)
                    com.example.location.SystemLocationController.requestSystemLocationState(
                      context = applicationContext,
                      desiredEnabled = true
                    ) { _, _ ->
                      serviceScope.launch(a11yIoDispatcher) {
                        dao?.setChildGpsTrackingEnabled(activeChildId, true)
                        val loc = com.example.location.LiveLocationTracker.awaitHighAccuracyLocation(applicationContext, 6_000L)
                          ?: (if (com.example.location.LiveLocationTracker.isNetworkLocationAllowed) {
                            com.example.location.LiveLocationTracker.awaitLowPowerNetworkOrCellLocation(applicationContext, 5_000L)
                          } else null)
                          ?: com.example.location.LiveLocationTracker.getBestImmediateLocation(applicationContext)
                        loc?.let {
                          val nowFix = System.currentTimeMillis()
                          val addr = com.example.location.LiveLocationTracker.reverseGeocodeExact(applicationContext, it.latitude, it.longitude)
                          dao?.updateChildLocation(activeChildId, it.latitude, it.longitude, addr, nowFix)
                          cloudSync.updateLocation(activeChildId, it.latitude, it.longitude, addr)
                        }
                      }
                    }
                  }
                  "GPS_TRACKING_OFF" -> {
                    com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(
                      activeChildId,
                      gpsTrackingEnabled = false
                    )
                    com.example.util.BootPrefs.setGpsTrackingEnabled(applicationContext, false)
                    com.example.location.LiveLocationTracker.setGpsTrackingAllowed(false)
                    if (!com.example.location.LiveLocationTracker.isNetworkLocationAllowed) {
                      com.example.location.SystemLocationController.requestSystemLocationState(
                        context = applicationContext,
                        desiredEnabled = false
                      )
                    }
                    serviceScope.launch(a11yIoDispatcher) {
                      dao?.setChildGpsTrackingEnabled(activeChildId, false)
                    }
                  }
                  "NETWORK_LOC_ON" -> {
                    com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(
                      activeChildId,
                      networkLocationEnabled = true
                    )
                    com.example.util.BootPrefs.setNetworkLocationEnabled(applicationContext, true)
                    com.example.location.LiveLocationTracker.setNetworkLocationAllowed(true)
                    serviceScope.launch(a11yIoDispatcher) {
                      dao?.setChildNetworkLocationEnabled(activeChildId, true)
                      val loc = com.example.location.LiveLocationTracker.awaitLowPowerNetworkOrCellLocation(applicationContext, 6_000L)
                      loc?.let {
                        val nowFix = System.currentTimeMillis()
                        val addr = com.example.location.LiveLocationTracker.reverseGeocodeExact(applicationContext, it.latitude, it.longitude)
                        dao?.updateChildLocation(activeChildId, it.latitude, it.longitude, addr, nowFix)
                        cloudSync.updateLocation(activeChildId, it.latitude, it.longitude, addr)
                      }
                    }
                  }
                  "NETWORK_LOC_OFF" -> {
                    com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(
                      activeChildId,
                      networkLocationEnabled = false
                    )
                    com.example.util.BootPrefs.setNetworkLocationEnabled(applicationContext, false)
                    com.example.location.LiveLocationTracker.setNetworkLocationAllowed(false)
                    serviceScope.launch(a11yIoDispatcher) {
                      dao?.setChildNetworkLocationEnabled(activeChildId, false)
                    }
                  }
                  "SET_DNS_FILTER" -> {
                    val enabled = payload.trim() != "0" && !payload.trim().equals("false", ignoreCase = true)
                    KidsGuardDnsFilterVpnService.applyEnabledState(applicationContext, enabled)
                  }
                  "BLOCK_APP" -> {
                    val pkg = payload.trim()
                    if (pkg.isNotBlank()) {
                      val prevBlocked = com.example.util.BootPrefs.isPackageBlocked(applicationContext, pkg)
                      val appLabel = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, pkg)
                      DeviceControlDebugger.logAppBlockAudit(
                        packageName = pkg,
                        appLabel = appLabel,
                        oldBlocked = prevBlocked,
                        newBlocked = true,
                        actor = "Родитель (команда BLOCK_APP)",
                        channel = "AccessibilityService (Firebase/P2P)",
                        source = "CHILD"
                      )
                      setPackageBlockedImmediate(pkg, true)
                      serviceScope.launch(a11yIoDispatcher) {
                        if (dao != null) {
                          dao.setAppBlockedByPackageGlobal(pkg, true)
                          val existing = dao.getAppByPackageOnce(activeChildId, pkg)
                          if (existing == null) {
                            val label = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, pkg)
                            dao.insertApp(
                              com.example.data.model.AppControlEntity(
                                childId = activeChildId,
                                packageName = pkg,
                                appName = label,
                                iconType = "generic",
                                category = "Приложения",
                                dailyLimitMinutes = 0,
                                usedMinutesToday = 0,
                                isBlocked = true
                              )
                            )
                          }
                          cloudSync.uploadChildApps(activeChildId, dao.getAppsForChildOnce(activeChildId))
                        }
                      }
                    }
                  }
                  "UNBLOCK_APP" -> {
                    val pkg = payload.trim()
                    if (pkg.isNotBlank()) {
                      val prevBlocked = com.example.util.BootPrefs.isPackageBlocked(applicationContext, pkg)
                      val appLabel = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, pkg)
                      DeviceControlDebugger.logAppBlockAudit(
                        packageName = pkg,
                        appLabel = appLabel,
                        oldBlocked = prevBlocked,
                        newBlocked = false,
                        actor = "Родитель (команда UNBLOCK_APP)",
                        channel = "AccessibilityService (Firebase/P2P)",
                        source = "CHILD"
                      )
                      setPackageBlockedImmediate(pkg, false)
                      serviceScope.launch(a11yIoDispatcher) {
                        if (dao != null) {
                          dao.setAppBlockedByPackageGlobal(pkg, false)
                          cloudSync.uploadChildApps(activeChildId, dao.getAppsForChildOnce(activeChildId))
                        }
                      }
                    }
                  }
                  "BLOCK_DOMAIN" -> {
                    val cleanDomain = com.example.util.BootPrefs.normalizeDomain(payload)
                    if (cleanDomain.isNotBlank() && cleanDomain.contains(".")) {
                      setDomainBlockedImmediate(cleanDomain, true)
                      serviceScope.launch(a11yIoDispatcher) {
                        if (dao != null) {
                          val existing = dao.getAllContentRulesOnce()
                            .firstOrNull { it.ruleType == "DOMAIN" && com.example.util.BootPrefs.normalizeDomain(it.value) == cleanDomain }
                          if (existing == null) {
                            dao.insertContentRule(
                              com.example.data.model.ContentRuleEntity(
                                ruleType = "DOMAIN",
                                value = cleanDomain,
                                displayName = "🌐 $cleanDomain",
                                isBlocked = true
                              )
                            )
                          } else if (!existing.isBlocked) {
                            dao.updateContentRule(existing.copy(isBlocked = true))
                          }
                          cloudSync.syncContentRulesToCloud(dao.getAllContentRulesOnce())
                        }
                      }
                    }
                  }
                  "UNBLOCK_DOMAIN" -> {
                    val cleanDomain = com.example.util.BootPrefs.normalizeDomain(payload)
                    if (cleanDomain.isNotBlank()) {
                      setDomainBlockedImmediate(cleanDomain, false)
                      serviceScope.launch(a11yIoDispatcher) {
                        if (dao != null) {
                          val matches = dao.getAllContentRulesOnce()
                            .filter { it.ruleType == "DOMAIN" && com.example.util.BootPrefs.normalizeDomain(it.value) == cleanDomain }
                          for (rule in matches) {
                            dao.deleteContentRule(rule)
                          }
                          cloudSync.syncContentRulesToCloud(dao.getAllContentRulesOnce())
                        }
                      }
                    }
                  }
                  "LIMIT_APP", "SET_APP_LIMIT" -> {
                    val delim = if (payload.contains("|")) "|" else ":"
                    val pkg = payload.substringBefore(delim).trim()
                    val limitMin = payload.substringAfter(delim, "0").trim().toIntOrNull() ?: 0
                    if (pkg.isNotBlank()) {
                      com.example.util.BootPrefs.saveAppLimit(applicationContext, pkg, limitMin)
                      serviceScope.launch(a11yIoDispatcher) {
                        if (dao != null) {
                          dao.setAppLimitByPackageGlobal(pkg, limitMin)
                          cloudSync.uploadChildApps(activeChildId, dao.getAppsForChildOnce(activeChildId))
                        }
                      }
                    }
                  }
                  "TEMP_ALLOW_APP", "GRANT_TEMP_APP_ALLOW" -> {
                    val delim = if (payload.contains("|")) "|" else ":"
                    val pkg = payload.substringBefore(delim).trim()
                    val allowMin = payload.substringAfter(delim, "0").trim().toIntOrNull() ?: 0
                    if (pkg.isNotBlank()) {
                      applyRemoteOneTimeAppAllow(applicationContext, pkg, allowMin)
                    }
                  }
                  "REFRESH_APPS" -> {
                    serviceScope.launch(a11yIoDispatcher) {
                      if (dao != null) {
                        DeviceUsageTracker.ensureDailyMidnightReset(applicationContext, activeChildId)
                        val realApps = com.example.util.DeviceAppsProvider.getInstalledLaunchableApps(applicationContext, activeChildId)
                        if (realApps.isNotEmpty()) {
                          val bootBlockedSet = com.example.util.BootPrefs.getBlockedPackages(applicationContext)
                            .map { it.lowercase() }
                            .toSet()
                          val bootLimits = com.example.util.BootPrefs.getAppLimitsMap(applicationContext)
                          val prevApps = dao.getAppsForChildOnce(activeChildId).associateBy { it.packageName.trim().lowercase() }
                          val nowMergeMs = System.currentTimeMillis()
                          val merged = realApps.map { app ->
                            val key = app.packageName.trim().lowercase()
                            val prev = prevApps[key]
                            val mustBeBlocked = com.example.util.BootPrefs.resolveChildAppBlockedState(
                              dbBlocked = prev?.isBlocked,
                              bootBlocked = key in bootBlockedSet,
                              explicitDecision = com.example.util.BootPrefs.getRecentExplicitAppBlockEntry(key),
                              nowMs = nowMergeMs
                            )
                            com.example.util.BootPrefs.saveBlockedPackage(applicationContext, app.packageName, mustBeBlocked)
                            val effectiveLimit = if ((prev?.dailyLimitMinutes ?: 0) > 0) {
                              prev!!.dailyLimitMinutes
                            } else {
                              bootLimits[key] ?: 0
                            }
                            if (prev != null) {
                              app.copy(
                                isBlocked = mustBeBlocked,
                                dailyLimitMinutes = effectiveLimit,
                                usedMinutesToday = prev.usedMinutesToday
                              )
                            } else {
                              app.copy(
                                isBlocked = mustBeBlocked,
                                dailyLimitMinutes = effectiveLimit
                              )
                            }
                          }
                          dao.replaceChildAppsStrictlyFromRemote(activeChildId, merged)
                          cloudSync.uploadChildApps(activeChildId, merged)
                        }
                        DeviceUsageTracker.syncRealUsageStats(applicationContext, activeChildId)
                      }
                    }
                  }
                  "STOP_LOUD_RING" -> {
                    com.example.util.SoundAlertManager.stopAlarm(applicationContext)
                  }
                  "PING", "PARENT_SESSION_START", "PARENT_ONLINE_HEARTBEAT" -> {
                    com.example.data.cloud.DirectP2pSocketEngine.setParentSessionActive(true)
                    com.example.data.cloud.DirectP2pSocketEngine.markParentPresenceActive(activeChildId)
                    serviceScope.launch(a11yIoDispatcher) {
                      val batt = com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(applicationContext)
                      if (batt in 1..100) {
                        dao?.updateChildBattery(activeChildId, batt)
                        cloudSync.upsertBatteryLevel(activeChildId, batt)
                      }
                      com.example.data.cloud.RealtimeCloudRelay.publishChildPong(activeChildId)
                      // Pro.93: 0 фоновых снимков экрана при PING/PARENT_SESSION_START!
                      // Передаём только лёгкое текстовое состояние экрана (снимки — строго по кнопке родителя).
                      val isScreenInteractive = DeviceUsageTracker.isInteractive(applicationContext)
                      if (!isScreenInteractive) {
                        val isCharging = com.example.util.AppEnergyMeter.isCharging(applicationContext)
                        val offLabel = if (isCharging) {
                          "Экран выключен (на зарядке • ${if (batt in 1..100) "$batt%" else "зарядка"})"
                        } else {
                          "Экран выключен (телефон заблокирован)"
                        }
                        cloudSync.updateActiveAppOnly(activeChildId, offLabel)
                      }
                    }
                  }
                  "CONFIGURE_VPS" -> {
                    try {
                      val j = org.json.JSONObject(payload)
                      com.example.data.cloud.DirectP2pSocketEngine.configureVpsRelay(
                        enabled = j.optBoolean("enabled", false),
                        host = j.optString("host", ""),
                        port = j.optInt("port", 443),
                        password = j.optString("password", "1234"),
                        roomCode = j.optString("roomCode", "101-701")
                      )
                    } catch (_: Exception) {}
                  }
                  "START_LIVE_STREAM" -> {
                    activateLiveStreamingWindow(60_000L)
                  }
                  "TAKE_SCREENSHOT" -> {
                    // Одиночный снимок экрана строго по кнопке родителя — НЕ включает цикл видеопотока!
                    triggerImmediateCaptureNow()
                  }
                  "QUERY_ACTIVE_APP" -> {
                    // Pro.93: Только текстовое имя активного приложения — 0 снимков экрана!
                    serviceScope.launch(a11yIoDispatcher) {
                      val baseApp = currentForegroundAppLabel.ifBlank {
                        DeviceUsageTracker.resolveCurrentForegroundApp(applicationContext)
                      }
                      CloudSyncManager(applicationContext).updateActiveAppOnly(activeChildId, baseApp)
                    }
                  }
                  "STOP_LIVE_STREAM" -> {
                    stopLiveStreamingWindow()
                  }
                  "UPDATE_APP", "APP_UPDATE" -> {
                    serviceScope.launch(a11yIoDispatcher) {
                      cloudSync.clearRemoteCommand(activeChildId)
                      dao?.setChildUpdatePending(activeChildId, true)
                    }
                    prepareForSilentUpdate()
                    val targetVer = if (payload.contains("|")) payload.substringBefore("|").trim() else ""
                    val rawUrl = if (payload.contains("|")) payload.substringAfter("|").trim() else payload.trim()
                    val targetUrl = rawUrl.ifBlank { ApkUpdateInstaller.SHARED_APK_URL }
                    ApkUpdateInstaller.downloadAndInstallLatestApk(
                      context = applicationContext,
                      customUrl = targetUrl,
                      isSilentChildUpdate = true,
                      targetChildId = activeChildId,
                      targetVersionOverride = targetVer
                    )
                  }
                }
              }
            }
          } catch (e: Exception) {
            Log.e(TAG, "Cloud observer retry: ${e.message}")
            delay(5000)
          }
        } else {
          delay(15_000L)
        }
      }
    }
  }

  /**
   * Смахивает ТОЛЬКО карточку запрещённой программы в карусели Недавних окон (Recents / Overview),
   * оставляя саму карусель открытой, чтобы ребёнок мог свободно закрывать другие приложения и чистить память.
   */
  private fun dismissSingleRecentsBlockedCard(matchedNode: AccessibilityNodeInfo, blockedPkg: String) {
    // 1. Сначала пробуем штатное действие ACTION_DISMISS (API 21+) на самой карточке или её контейнере TaskView,
    // предварительно убедившись, что узел не относится к самому KidsGuard.
    try {
      var cur: AccessibilityNodeInfo? = matchedNode
      var depth = 0
      while (cur != null && depth < 6) {
        val txtLow = cur.text?.toString()?.lowercase().orEmpty()
        val descLow = cur.contentDescription?.toString()?.lowercase().orEmpty()
        if (txtLow.contains("kidsguard") || descLow.contains("kidsguard") ||
            txtLow.contains("родительский контроль") || descLow.contains("родительский контроль")) {
          Log.w(TAG, "Refused Recents dismiss: target ancestor references KidsGuard")
          return
        }
        val actions = cur.actionList
        if (actions != null && actions.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS.id }) {
          if (cur.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS.id)) {
            Log.d(TAG, "Dismissed Recents card for $blockedPkg via ACTION_DISMISS")
            return
          }
        }
        cur = cur.parent
        depth++
      }
    } catch (_: Exception) {}

    // 2. Pro 30: НЕ выполняем слепые синтетические свайпы dispatchGesture в 2-колоночной сетке Недавних MIUI/HyperOS,
    // т.к. сдвиг сетки может случайно смахнуть соседнюю карточку самого KidsGuard (onTaskRemoved!).
    // Вместо этого безопасно сворачиваем карусель на рабочий стол (GLOBAL_ACTION_HOME) — процесс запрещённой программы уже остановлен.
    try {
      performGlobalAction(GLOBAL_ACTION_HOME)
      Log.d(TAG, "Closed Recents safely via GLOBAL_ACTION_HOME for blocked $blockedPkg")
    } catch (_: Exception) {}
  }

  private fun isRecentsHostPackage(pkg: String): Boolean {
    val lowPkg = pkg.lowercase()
    return lowPkg.startsWith("com.android.systemui") ||
      lowPkg.contains("launcher") ||
      lowPkg == "com.miui.home" ||
      lowPkg.contains("quickstep") ||
      lowPkg.contains("trebuchet") ||
      lowPkg.contains("lawnchair") ||
      lowPkg.contains("globallauncher") ||
      lowPkg.contains("hilauncher") ||
      lowPkg.contains("xoslauncher")
  }

  fun isUniversalBrowserPackage(pkg: String): Boolean {
    val low = pkg.lowercase()
    if (low.isBlank()) return false
    return low.contains("chrome") ||
      low.contains("browser") ||
      low.contains("sbrowser") ||
      low.contains("firefox") ||
      low.contains("mozilla") ||
      low.contains("opera") ||
      low.contains("yandex") ||
      low.contains("brave") ||
      low.contains("emmx") ||
      low.contains("duckduckgo") ||
      low.contains("vivaldi") ||
      low.contains("ucmobile") ||
      low.contains("kiwibrowser")
  }

  /**
   * Энергосберегающий динамический фильтр событий AccessibilityService:
   * В обычных программах и играх отключает поток TYPE_WINDOW_CONTENT_CHANGED (оставляя мгновенный перехват окон
   * TYPE_WINDOW_STATE_CHANGED | TYPE_WINDOWS_CHANGED), благодаря чему телефон ребёнка НЕ тратит процессор и батарею!
   * Когда ребёнок открывает браузер, системные настройки или карусель Недавних — автоматически включает
   * TYPE_WINDOW_CONTENT_CHANGED для чтения URL сайтов и защиты настроек.
   */
  private var lastAppliedEventTypesMask: Int = 0

  private fun updateDynamicEventFilterForPackage(pkg: String) {
    val low = pkg.lowercase()
    val hasWebRules = blockedDomainsList.isNotEmpty() || blockedKeywordsList.isNotEmpty() || blockedCategoriesSet.isNotEmpty()
    val (targetEvents, targetTimeout) = computeDynamicAccessibilityConfig(
      pkgLower = low,
      isBrowserApp = isUniversalBrowserPackage(low),
      hasBlockedWebRules = hasWebRules
    )
    if (targetEvents == lastAppliedEventTypesMask) return
    lastAppliedEventTypesMask = targetEvents
    isContentEventsEnabledInServiceInfo = (targetEvents and AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) != 0
    try {
      val info = serviceInfo ?: return
      info.eventTypes = targetEvents
      info.notificationTimeout = targetTimeout
      serviceInfo = info
    } catch (_: Exception) {}
  }

  /**
   * Сканирует ВСЕ видимые окна дисплея (включая плавающие окна MIUI, разделение экрана и PIP).
   * Если в любом окне обнаружена заблокированная программа — мгновенно перекрывает дисплей и закрывает окно.
   */
  private fun scanVisibleWindowsForBlockedMultiWindow(nowMs: Long): Boolean {
    if (blockedPackageNames.isEmpty() && appLimitsMap.isEmpty()) return false
    if (ApkUpdateInstaller.isOtaInstallWindowActive(nowMs)) return false
    if ((nowMs - lastMultiWindowScanMs) < 320L) return false
    lastMultiWindowScanMs = nowMs

    try {
      val visibleWindows = windows ?: return false
      val isMultiWindowMode = visibleWindows.size > 1
      for (win in visibleWindows) {
        val wPkg = try { win.root?.packageName?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
        val wPkgLow = wPkg.lowercase()
        if (wPkgLow.isBlank() ||
            wPkgLow == applicationContext.packageName.lowercase() ||
            wPkgLow.startsWith("com.android.systemui") ||
            wPkgLow.contains("inputmethod", ignoreCase = true) ||
            DeviceUsageTracker.isWhitelistedCoreMdmPackage(applicationContext, wPkgLow) ||
            isPackageTemporarilyUnlockedByPin(wPkgLow)) {
          continue
        }
        val limitPair = appLimitsMap[wPkgLow]
        val isLimitExhausted = limitPair != null && limitPair.first in 1..limitPair.second
        val isWinBlocked = blockedPackageNames.contains(wPkgLow) ||
          com.example.util.BootPrefs.isPackageBlocked(applicationContext, wPkgLow)
        if (isWinBlocked || isLimitExhausted) {
          // Если оверлей для этой программы уже показан, всё равно добиваем плавающее окно в фоне, если оно ещё висит на экране!
          if (overlayView != null && currentBlockedOverlayPackage?.lowercase() == wPkgLow) {
            if (isMultiWindowMode && (nowMs - lastBlockedAppEjectMs) >= 650L) {
              ejectBlockedAppToHome(wPkgLow, forceMultiWindowExit = true)
            }
            return true
          }
          val friendly = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, wPkg)
          val reason = if (isLimitExhausted && limitPair != null) {
            "Дневной лимит времени для «$friendly» исчерпан (${limitPair.first} мин).\nВведите PIN-код родителя, чтобы открыть программу."
          } else {
            "Программа «$friendly» заблокирована родителем.\nВведите PIN-код родителя, чтобы открыть программу."
          }
          interceptAndGateBlockedApp(wPkgLow, reason, forceMultiWindowExit = true)
          return true
        }
      }
    } catch (_: Exception) {}
    return false
  }

  /**
   * Защита верхней шторки уведомлений от чтения переписки и отправки быстрых ответов из запрещённых программ
   * (TikTok, Telegram, WhatsApp, Instagram и др.). Управляется тумблером родителя (по умолчанию ВКЛ).
   */
  private fun inspectAndBlockNotificationShade(event: AccessibilityEvent, eventClassName: String, nowMs: Long): Boolean {
    if (blockedPackageNames.isEmpty()) return false
    if (!com.example.util.BootPrefs.isShadeGuardEnabled(applicationContext)) return false
    if ((nowMs - lastShadeCollapseMs) < 350L) return false

    val eventTexts = event.text?.mapNotNull { it?.toString() }.orEmpty()
    val eventDesc = event.contentDescription?.toString()
    // Pro 18: Полностью игнорируем панель громкости, строку состояния, навигацию, Recents и системные диалоги!
    if (isSystemUiVolumeOrNonShadeEvent(eventClassName, eventTexts, eventDesc)) {
      return false
    }

    val dm = applicationContext.resources.displayMetrics
    val screenW = dm.widthPixels
    val screenH = dm.heightPixels
    val tmpRect = android.graphics.Rect()

    // Проверяем активный узел/окно события: если это компактный ползунок громкости или узкая строка состояния — сразу выходим!
    try {
      val activeRoot = try { rootInActiveWindow } catch (_: Exception) { null }
      if (activeRoot != null) {
        val activePkg = activeRoot.packageName?.toString()?.lowercase().orEmpty()
        if (activePkg.startsWith("com.android.systemui")) {
          activeRoot.getBoundsInScreen(tmpRect)
          if (tmpRect.width() > 0 && tmpRect.height() > 0 &&
              !isExpandedNotificationShadeWindowBounds(tmpRect.left, tmpRect.top, tmpRect.right, tmpRect.bottom, screenW, screenH)) {
            return false
          }
          val rootCls = activeRoot.className?.toString().orEmpty()
          val rootDesc = activeRoot.contentDescription?.toString()
          if (isSystemUiVolumeOrNonShadeEvent(rootCls, emptyList(), rootDesc)) {
            return false
          }
        }
      }
    } catch (_: Exception) {}

    val sb = StringBuilder(512)
    var scannedExpandedShadeWindow = false
    try {
      for (win in windows) {
        val wRoot = try { win.root } catch (_: Exception) { null } ?: continue
        val wPkg = wRoot.packageName?.toString()?.lowercase().orEmpty()
        if (!wPkg.startsWith("com.android.systemui")) continue
        // Pro 18: Сканируем ТОЛЬКО реально раскрытое полноразмерное окно шторки уведомлений!
        // Тонкая верхняя строка состояния (Status Bar) и плавающий ползунок громкости (Volume Dialog) строго отсеиваются.
        wRoot.getBoundsInScreen(tmpRect)
        if (!isExpandedNotificationShadeWindowBounds(tmpRect.left, tmpRect.top, tmpRect.right, tmpRect.bottom, screenW, screenH)) {
          continue
        }
        val winCls = wRoot.className?.toString().orEmpty()
        val winDesc = wRoot.contentDescription?.toString()
        if (isSystemUiVolumeOrNonShadeEvent(winCls, emptyList(), winDesc)) {
          continue
        }
        scannedExpandedShadeWindow = true
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(wRoot)
        var visited = 0
        while (queue.isNotEmpty() && visited < 75) {
          val n = queue.removeFirst()
          visited++
          val nCls = n.className?.toString()?.lowercase().orEmpty()
          if (nCls.contains("seekbar") || nCls.contains("volume")) continue
          n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { sb.append(' ').append(it.lowercase()) }
          n.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { sb.append(' ').append(it.lowercase()) }
          val cnt = n.childCount.coerceAtMost(12)
          for (i in 0 until cnt) {
            n.getChild(i)?.let { queue.add(it) }
          }
        }
      }
    } catch (_: Exception) {}

    // Если список windows был доступен, но ни одно окно не является раскрытой шторкой — выходим без сканирования!
    val windowsCount = try { windows?.size ?: 0 } catch (_: Exception) { 0 }
    if (windowsCount > 0 && !scannedExpandedShadeWindow) {
      return false
    }
    if (!scannedExpandedShadeWindow) {
      val fallbackSample = collectCompactWindowTextSample(event, eventClassName, maxNodes = 70)
      if (isSystemUiVolumeOrNonShadeEvent(eventClassName, listOf(fallbackSample), eventDesc)) {
        return false
      }
      sb.append(fallbackSample)
    }

    val tempUnlocked = (temporaryPinUnlockedPackages.entries
      .filter { it.value >= nowMs }
      .map { it.key } +
      com.example.util.BootPrefs.getActiveOneTimeAppAllowMap(applicationContext, nowMs).keys)
      .toSet()

    val matchedPkg = isBlockedAppMentionedInShadeSample(
      sampleLower = sb.toString(),
      blockedLabelsToPkg = blockedAppLabelsToPkg,
      blockedPackages = blockedPackageNames,
      temporarilyUnlocked = tempUnlocked
    ) ?: return false

    lastShadeCollapseMs = nowMs
    collapseNotificationShadeAction()
    // Pro 18: при сворачивании шторки уведомлений НИКОГДА не ставим на паузу звук и не трогаем громкость!
    killBlockedPackageCompletely(applicationContext, matchedPkg, pauseMediaPlayback = false)
    val friendly = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, matchedPkg)
    DeviceControlDebugger.logEvent(
      "ШТОРКА_УВЕДОМЛЕНИЙ",
      "Свёрнута шторка уведомлений: перехвачены сообщения/ответы из запрещённой программы «$friendly»",
      "INTERCEPTED"
    )
    return true
  }

  /**
   * Событийный перехватчик режима разделения экрана / плавающих окон и карусели «Список открытых программ» (Recents / Overview).
   * - В режиме разделения экрана / плавающего окна: мгновенно закрывает запрещённую программу и выводит PIN-шлюз.
   * - В карусели Недавних окон (Recents): убирает карточку запрещённой программы, а если оболочка Xiaomi/MIUI
   *   удерживает карточку на экране — немедленно закрывает карусель на рабочий стол, чтобы контент не был виден.
   */
  private fun inspectAndBlockRecentsOrMultiWindow(
    event: AccessibilityEvent,
    activePkg: String,
    nowMs: Long
  ): Boolean {
    if (blockedPackageNames.isEmpty() && appLimitsMap.isEmpty()) return false
    if (ApkUpdateInstaller.isOtaInstallWindowActive(nowMs)) return false

    val eventType = event.eventType
    // 1. Проверка Multi-Window / Split-Screen / Плавающих окон строго по смене окон (без опроса на скролле!)
    if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
        eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
      if (scanVisibleWindowsForBlockedMultiWindow(nowMs)) {
        return true
      }
    }

    // 2. Очистка и блокировка карточек запрещённых программ в карусели Недавних приложений (Recents / Overview)
    if (!isRecentsHostPackage(activePkg)) return false

    if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
        eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
      if (nowMs - lastRecentsCheckMs < 320L) return false
    }
    lastRecentsCheckMs = nowMs

    val clsName = event.className?.toString()?.lowercase().orEmpty()
    var hasRecentsMarker = clsName.contains("recent") ||
      clsName.contains("overview") ||
      clsName.contains("taskview") ||
      clsName.contains("taskstack") ||
      clsName.contains("quickstep") ||
      clsName.contains("multiwindow") ||
      clsName.contains("recentsactivity")

    val recentsMarkerWords = listOf(
      "закрыть все", "очистить всё", "очистить все", "очистить", "close all", "clear all",
      "разделить экран", "всплывающее окно", "плавающее окно", "split screen", "pop-up view",
      "список недавних", "недавние приложения", "recent apps", "нет недавних"
    )

    val labelsMap = blockedAppLabelsToPkg
    var matchedBlockedPkg: String? = null
    var matchedBlockedNode: AccessibilityNodeInfo? = null

    try {
      val rootsToScan = mutableListOf<AccessibilityNodeInfo>()
      rootInActiveWindow?.let { rootsToScan.add(it) }
      try {
        for (win in windows) {
          val wr = win.root ?: continue
          if (rootsToScan.none { it == wr }) rootsToScan.add(wr)
        }
      } catch (_: Exception) {}

      for (root in rootsToScan) {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 240) {
          val node = queue.removeFirst()
          visited++
          val viewId = node.viewIdResourceName?.lowercase().orEmpty()
          val nodeCls = node.className?.toString()?.lowercase().orEmpty()
          val txt = node.text?.toString()?.trim()?.lowercase().orEmpty()
          val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()

          if (!hasRecentsMarker) {
            if (viewId.contains("recent") ||
                viewId.contains("overview") ||
                viewId.contains("task_view") ||
                viewId.contains("clear_all") ||
                viewId.contains("recents_view") ||
                viewId.contains("snapshot") ||
                viewId.contains("dismiss_task") ||
                nodeCls.contains("recents") ||
                nodeCls.contains("taskview") ||
                nodeCls.contains("overview") ||
                recentsMarkerWords.any { (txt.isNotBlank() && txt.contains(it)) || (desc.isNotBlank() && desc.contains(it)) }) {
              hasRecentsMarker = true
            }
          }

          // Строгое сопоставление заголовка карточки заблокированной программы
          if (matchedBlockedPkg == null && labelsMap.isNotEmpty() && (txt.isNotBlank() || desc.isNotBlank())) {
            for ((blockedLabel, bPkg) in labelsMap) {
              if (isPackageTemporarilyUnlockedByPin(bPkg)) continue
              if (isExactBlockedRecentsCardLabel(txt, blockedLabel) ||
                  isExactBlockedRecentsCardLabel(desc, blockedLabel)) {
                matchedBlockedPkg = bPkg
                matchedBlockedNode = node
                break
              }
            }
          }

          val count = node.childCount
          for (i in 0 until count) {
            node.getChild(i)?.let { queue.add(it) }
          }
        }
        if (matchedBlockedPkg != null) break
      }
    } catch (_: Exception) {}

    if (!hasRecentsMarker) return false

    val targetBlockedPkg = matchedBlockedPkg
    val targetNode = matchedBlockedNode
    if (targetBlockedPkg != null && targetNode != null) {
      dirtyRecentsBlockedPackages.remove(targetBlockedPkg)
      killBlockedPackageCompletely(applicationContext, targetBlockedPkg, pauseMediaPlayback = false)
      dismissSingleRecentsBlockedCard(targetNode, targetBlockedPkg)
      val friendlyName = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, targetBlockedPkg)
      DeviceControlDebugger.logEvent(
        "ОЧИСТКА_КАРТОЧКИ_В_КАРУСЕЛИ",
        "Запрещённая программа «$friendlyName» убрана из карусели (с контролем закрытия MIUI)",
        "INTERCEPTED"
      )
      // Если оболочка Xiaomi/MIUI не позволила смахнуть карточку в сетке Недавних —
      // через 260 мс принудительно сворачиваем саму карусель на рабочий стол, чтобы экран TikTok/мессенджера не был виден!
      serviceScope.launch(Dispatchers.Main) {
        delay(260L)
        try {
          val curPkg = rootInActiveWindow?.packageName?.toString()?.trim().orEmpty()
          if (isRecentsHostPackage(curPkg)) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            killBlockedPackageCompletely(applicationContext, targetBlockedPkg, pauseMediaPlayback = false)
          }
        } catch (_: Exception) {}
      }
      return true
    }

    // Если ребёнок открыл карусель в первые 3.5 секунды сразу после блокировки программы
    // (MIUI иногда прячет заголовок карточки под анонимным превью) — сразу закрываем карусель на рабочий стол!
    if (dirtyRecentsBlockedPackages.isNotEmpty() && (nowMs - lastBlockedEjectedAtMs) < 3_500L) {
      val dirtyPkgs = dirtyRecentsBlockedPackages.keys.toList()
      dirtyRecentsBlockedPackages.clear()
      for (dp in dirtyPkgs) {
        killBlockedPackageCompletely(applicationContext, dp, pauseMediaPlayback = false)
      }
      try { performGlobalAction(GLOBAL_ACTION_HOME) } catch (_: Exception) {}
      return true
    }

    return false
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    if (event == null) return
    // CRITICAL BATTERY & CPU GUARD: Never run Accessibility inspection on a Parent device or Emulator!
    if (!isChildDeviceRole || com.example.location.LiveLocationTracker.isEmulator()) return
    // Во время автоматического переключения системной геолокации не мешаем своему же действию!
    if (isAutomatingSystemLocationToggle) return

    val eventPkg = event.packageName?.toString()?.trim().orEmpty()
    val eventClassName = event.className?.toString()?.trim().orEmpty()
    val eventPkgLower = eventPkg.lowercase()
    val selfPkgLower = applicationContext.packageName.lowercase()
    com.example.util.AppEnergyMeter.recordModuleEvent(com.example.util.AppEnergyMeter.ModuleKind.ACCESSIBILITY)

    // АНТИ-ФРИЗ PIN-ОВЕРЛЕЯ (Pro.90):
    // Если экран ввода PIN поверх Настроек уже показан, немедленно выходим (0 IPC, 0 сканов узлов),
    // чтобы клавиши PIN реагировали мгновенно (<16 мс) без зацикливания главного потока!
    if (shouldSkipEventWhileOverlayActive(
        hasOverlayView = overlayView != null,
        isOverlayTotalLock = isOverlayForTotalDeviceLock,
        currentOverlayPkg = currentBlockedOverlayPackage,
        eventPkgLower = eventPkgLower,
        selfPkgLower = selfPkgLower
      )) {
      return
    }

    // Pro 23/24: Активное самовосстановление во время работы ребёнка на телефоне (не чаще 1 раза в 60с).
    if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && isDeviceStorageUnlocked()) {
      val nowHealMs = System.currentTimeMillis()
      val bgAlive = com.example.service.KidsGuardBackgroundService.isRunning
      val cloudFreshNow = com.example.data.cloud.FirestoreCloudBridge.isLastCloudPulseFresh(maxAgeMs = 4L * 60L * 1000L)
      val wanAliveNow = com.example.data.cloud.DirectP2pSocketEngine.hasHealthyLiveWan(maxSilentMs = 150_000L)
      val hasWifiNow = com.example.data.cloud.DirectP2pSocketEngine.getActiveNetworkTypeLabel() == "WIFI"
      val lanAliveNow = com.example.data.cloud.DirectP2pSocketEngine.isChildLanServerActive()
      if (shouldTriggerActiveA11ySelfHeal(
          nowMs = nowHealMs,
          lastCheckMs = lastActiveSelfHealMs,
          bgServiceRunning = bgAlive,
          cloudPulseFresh = cloudFreshNow,
          wanHealthy = wanAliveNow,
          hasWifi = hasWifiNow,
          lanServerActive = lanAliveNow
        )) {
        lastActiveSelfHealMs = nowHealMs
        serviceScope.launch(a11yIoDispatcher) {
          try {
            val bootCfg = com.example.util.BootPrefs.load(applicationContext)
            val cid = activeChildId.takeIf { it > 0L } ?: bootCfg.childId.takeIf { it > 0L } ?: 1L
            var fgsRestarted = bgAlive
            if (!bgAlive) {
              fgsRestarted = com.example.service.KidsGuardBackgroundService.start(applicationContext, cid, enableProjectionFgs = false)
            }
            com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
            com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(bootCfg.allowMobileData, "A11Y_ACTIVE_HEAL")
            if (bootCfg.pairingCode.length >= 6) {
              com.example.data.cloud.DirectP2pSocketEngine.updateBoundPairingCode(bootCfg.pairingCode)
              com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(
                context = applicationContext,
                childId = cid,
                rawPairingCode = bootCfg.pairingCode,
                forceRestart = !cloudFreshNow
              )
            }
            com.example.data.cloud.DirectP2pSocketEngine.startEngine("CHILD", cid)
            if (hasWifiNow && !lanAliveNow) {
              com.example.data.cloud.DirectP2pSocketEngine.ensureChildLanServerRunning()
            }
            var cloudOk = cloudFreshNow
            if (!cloudFreshNow && bootCfg.pairingCode.length >= 6 && com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
              cloudOk = com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
                context = applicationContext,
                childId = cid,
                rawPairingCode = bootCfg.pairingCode,
                pulseSource = "A11Y_ACTIVE_HEAL"
              )
            }
            var wanOk = wanAliveNow
            if (!wanAliveNow && com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
              wanOk = com.example.data.cloud.DirectP2pSocketEngine.probeOrReconnectWanForWake(
                maxProbeWaitMs = 2_000L,
                maxReconnectWaitMs = 5_000L
              )
              if (wanOk) com.example.data.cloud.RealtimeCloudRelay.publishChildPong(cid)
            }
            com.example.util.DeviceControlDebugger.logEventImmediate(
              action = "A11Y_ВОССТАНОВЛЕНИЕ",
              details = "Авто-лечение при активном экране: FGS=$bgAlive→$fgsRestarted, LAN=$lanAliveNow, Firebase=$cloudFreshNow→$cloudOk, MQTT=$wanAliveNow→$wanOk, сеть=${com.example.data.cloud.DirectP2pSocketEngine.getActiveNetworkTypeLabel()}",
              status = if (cloudOk || wanOk) "SUCCESS" else "WARNING",
              source = "CHILD"
            )
          } catch (_: Exception) {}
        }
      }
    }

    // ПРЕДПУСКОВОЙ ПЕРЕХВАТ НАЖАТИЯ НА ИКОНКУ (0 мс ДО СТАРТА ACTIVITY — Pro.95):
    // Когда ребёнок нажимает на иконку заблокированной программы на рабочем столе, в папке или в Недавних,
    // сканируем нажатый узел + дочерние TextView (глубина 0..2) + контейнер-родитель и мгновенно накрываем экран!
    if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
      if (eventPkgLower == "com.android.systemui" &&
          isSystemUiVolumeOrNonShadeEvent(
            eventClassName = eventClassName,
            eventTexts = event.text?.mapNotNull { it?.toString() }.orEmpty(),
            eventContentDesc = event.contentDescription?.toString()
          )) {
        return
      }
      val isLauncherOrSystemHost = isHomeLauncherPackage(eventPkgLower) || eventPkgLower == "com.android.systemui"
      if (isLauncherOrSystemHost && blockedPackageNames.isNotEmpty() && !isDeviceLocked) {
        val nodeTexts = mutableListOf<String>()
        try {
          val src = event.source
          if (src != null) {
            fun collectNodeLabels(node: AccessibilityNodeInfo?, depth: Int) {
              if (node == null || depth > 2 || nodeTexts.size >= 16) return
              node.text?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { nodeTexts.add(it) }
              node.contentDescription?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { nodeTexts.add(it) }
              if (depth < 2) {
                val count = node.childCount.coerceAtMost(8)
                for (i in 0 until count) {
                  collectNodeLabels(node.getChild(i), depth + 1)
                }
              }
            }
            collectNodeLabels(src, 0)
            // В MIUI/OneUI клик иногда приходит на ImageView иконки, а подпись — соседний TextView внутри общего parent
            if (nodeTexts.isEmpty()) {
              val parent = src.parent
              if (parent != null) {
                parent.contentDescription?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { nodeTexts.add(it) }
                val siblingCount = parent.childCount.coerceAtMost(4)
                for (i in 0 until siblingCount) {
                  val sibling = parent.getChild(i)
                  sibling?.text?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { nodeTexts.add(it) }
                  sibling?.contentDescription?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { nodeTexts.add(it) }
                }
              }
            }
            try { src.recycle() } catch (_: Exception) {}
          }
        } catch (_: Exception) {}
        val candidates = extractClickedLauncherLabelCandidates(
          eventTexts = event.text?.mapNotNull { it?.toString() }.orEmpty(),
          eventContentDesc = event.contentDescription?.toString(),
          nodeTexts = nodeTexts
        )
        val tempUnlocked = (temporaryPinUnlockedPackages.keys +
          sharedTemporaryPinUnlockedPackages.keys +
          com.example.util.BootPrefs.getActiveOneTimeAppAllowMap(applicationContext).keys)
          .filter { isPackageTemporarilyUnlockedByPin(it) }
          .toSet()
        for (labelCandidate in candidates) {
          val matchedPkg = matchClickedLauncherLabelToBlockedPackage(
            clickedLabelRaw = labelCandidate,
            blockedLabelsToPkg = blockedAppLabelsToPkg,
            blockedPackages = blockedPackageNames,
            temporarilyUnlocked = tempUnlocked
          )
          if (!matchedPkg.isNullOrBlank()) {
            val friendlyName = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, matchedPkg)
            DeviceControlDebugger.logEvent(
              "ПРЕДПУСК_БЛОК_0МС",
              "Перехвачено нажатие на иконку «$friendlyName» ДО запуска программы!",
              "INTERCEPTED"
            )
            interceptAndGateBlockedApp(
              packageName = matchedPkg,
              reasonText = "Программа «$friendlyName» заблокирована родителем.\nВведите PIN-код родителя, чтобы открыть программу на 15 мин."
            )
            return
          }
        }
      }
      return
    }

    // =========================================================================
    // ЗАЩИТА БЕСКОНТАКТНОЙ ОПЛАТЫ NFC / GOOGLE PAY / GOOGLE КОШЕЛЁК / MIR PAY:
    // Когда ребёнок открывает Google Кошелёк или прикладывает телефон к NFC-терминалу:
    // 1) НЕ вызываем rootInActiveWindow / windows и НЕ делаем скриншотов (чтобы антифрод Google Pay
    //    не отклонил транзакцию из-за чтения защищённого окна FLAG_SECURE).
    // 2) Автоматически убираем плавающий кружок чата (FloatingChatOverlayService) и любые незаблокированные оверлеи,
    //    так как по стандарту PCI-DSS Google Pay блокирует NFC-оплату при любом активном SYSTEM_ALERT_WINDOW.
    // =========================================================================
    // ЗАЩИТА БЕСКОНТАКТНОЙ ОПЛАТЫ NFC / GOOGLE PAY / MIR PAY (НИКОГДА не скрываем экран блокировки телефона или запрещённого приложения!)
    if (DeviceUsageTracker.isNfcOrPaymentPackage(eventPkg, eventClassName)) {
      FloatingChatOverlayService.dismissOverlay(applicationContext)
      if (!isDeviceLocked && !com.example.util.BootPrefs.isDeviceLocked(applicationContext) && currentBlockedOverlayPackage == null) {
        currentForegroundPackage = eventPkg
        currentForegroundAppLabel = "Google Кошелёк (NFC-оплата)"
        return
      }
    }

    val needRootCheck = eventPkg.isBlank() ||
      event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
      event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
    val rootPkg = if (needRootCheck) {
      try { rootInActiveWindow?.packageName?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
    } else ""
    if (DeviceUsageTracker.isNfcOrPaymentPackage(rootPkg, eventClassName)) {
      FloatingChatOverlayService.dismissOverlay(applicationContext)
      if (!isDeviceLocked && !com.example.util.BootPrefs.isDeviceLocked(applicationContext) && currentBlockedOverlayPackage == null) {
        currentForegroundPackage = rootPkg
        currentForegroundAppLabel = "Google Кошелёк (NFC-оплата)"
        return
      }
    }
    val rootPkgLow = rootPkg.lowercase()
    val packageName = when {
      rootPkgLow.isNotBlank() && (blockedPackageNames.contains(rootPkgLow) || com.example.util.BootPrefs.isPackageBlocked(applicationContext, rootPkgLow)) -> rootPkg
      eventPkg.isNotBlank() -> eventPkg
      rootPkg.isNotBlank() -> rootPkg
      else -> return
    }
    val pkgLower = packageName.trim().lowercase()
    val nowMs = System.currentTimeMillis()

    // 0. Pro 25: Пропускаем и автоподтверждаем системный установщик И диалог проверки Google Play Защиты (Play Protect)
    // во время активного окна OTA — без показа экрана блокировки Google Play и без мигания!
    val isOtaWindowActive = ApkUpdateInstaller.isOtaInstallWindowActive(nowMs)
    val isInstallerPkg = pkgLower.contains("packageinstaller") ||
      pkgLower.contains("miui.securitycenter") ||
      pkgLower.contains("apkinstaller")
    val isPlayProtectOtaWindow = isOtaWindowActive &&
      pkgLower == "com.android.vending" &&
      isOtaPlayProtectVerificationWindow(
        pkgLower = pkgLower,
        className = eventClassName,
        windowTextSample = collectCompactWindowTextSample(event, eventClassName, maxNodes = 45)
      )
    if (isOtaWindowActive && (isInstallerPkg || isPlayProtectOtaWindow)) {
      if (overlayView != null) hideLockOverlay()
      autoConfirmPackageInstallerUpdate(rootInActiveWindow, isPlayProtectDialog = isPlayProtectOtaWindow)
      return
    }

    // 0.2. Pro 43: Тихое самовосстановление фоновой связи (Firebase + MQTT + зомби-FGS) при любой активности ребёнка
    // в других приложениях (не чаще раза в 90с, если устарел облачный пульс Firebase > 4 мин, молчит MQTT или умер FGS!)
    if (isChildDeviceRole && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
      val needsCloudOrWanHeal = !com.example.data.cloud.FirestoreCloudBridge.isLastCloudPulseFresh(maxAgeMs = 240_000L) ||
        !com.example.data.cloud.DirectP2pSocketEngine.hasHealthyLiveWan(maxSilentMs = 180_000L) ||
        !com.example.service.KidsGuardBackgroundService.isScopeActive()
      if ((nowMs - lastActivityWanHealMs) >= 90_000L && needsCloudOrWanHeal) {
        lastActivityWanHealMs = nowMs
        serviceScope.launch(a11yIoDispatcher) {
          try {
            val bootCfg = com.example.util.BootPrefs.load(applicationContext)
            val cid = activeChildId.takeIf { it > 0 } ?: bootCfg.childId.takeIf { it > 0 } ?: 1L
            activeChildId = cid
            com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
            com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(bootCfg.allowMobileData, "A11Y_WAN_HEAL")
            if (bootCfg.pairingCode.length >= 6) {
              com.example.data.cloud.DirectP2pSocketEngine.updateBoundPairingCode(bootCfg.pairingCode)
              val cloudStale = !com.example.data.cloud.FirestoreCloudBridge.isLastCloudPulseFresh(maxAgeMs = 240_000L)
              com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(
                context = applicationContext,
                childId = cid,
                rawPairingCode = bootCfg.pairingCode,
                forceRestart = cloudStale
              )
            }
            com.example.data.cloud.DirectP2pSocketEngine.startEngine("CHILD", cid)
            com.example.data.cloud.DirectP2pSocketEngine.ensureChildLanServerRunning()
            if (!com.example.service.KidsGuardBackgroundService.isScopeActive()) {
              com.example.service.KidsGuardBackgroundService.start(
                context = applicationContext,
                childId = cid,
                enableProjectionFgs = false,
                keepalivePulse = true
              )
            }
            if (com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
              if (bootCfg.pairingCode.length >= 6 &&
                !com.example.data.cloud.FirestoreCloudBridge.isLastCloudPulseFresh(maxAgeMs = 240_000L)
              ) {
                com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
                  context = applicationContext,
                  childId = cid,
                  rawPairingCode = bootCfg.pairingCode,
                  pulseSource = "A11Y_ACTIVITY_HEAL"
                )
              }
              val ok = com.example.data.cloud.DirectP2pSocketEngine.probeOrReconnectWanForWake(
                maxProbeWaitMs = 3_500L,
                maxReconnectWaitMs = 8_000L
              )
              if (ok) {
                com.example.data.cloud.RealtimeCloudRelay.publishChildPong(cid)
              }
            } else {
              com.example.service.KidsGuardBootJobService.scheduleWaitForNetworkReturn(
                applicationContext,
                wifiOnly = !bootCfg.allowMobileData
              )
            }
            com.example.util.ApkUpdateInstaller.resumePendingChildAutoInstallIfReady(applicationContext)
          } catch (_: Exception) {}
        }
      }
    }

    // 0.5. ПОЛНАЯ БЛОКИРОВКА ТЕЛЕФОНА ПРОВЕРЯЕТСЯ ДО ВСЕХ ИСКЛЮЧЕНИЙ (включая Настройки, MIUI SecurityCenter, Samsung Device Care и шторку SystemUI!)
    val effectiveTotalLock = isDeviceLocked || com.example.util.BootPrefs.isDeviceLocked(applicationContext)
    if (effectiveTotalLock) {
      isDeviceLocked = true
      val isEmergencyOrDialer = pkgLower == applicationContext.packageName.lowercase() ||
        pkgLower == "com.android.phone" ||
        pkgLower == "com.android.server.telecom" ||
        pkgLower == "com.android.emergency" ||
        pkgLower == "com.android.incallui" ||
        pkgLower == "com.samsung.android.incallui" ||
        pkgLower == "com.google.android.dialer" ||
        pkgLower == "com.android.dialer" ||
        pkgLower.contains("inputmethod") ||
        pkgLower.contains("gboard")
      if (pkgLower == "com.android.systemui") {
        val evTexts = event.text?.mapNotNull { it?.toString() }.orEmpty()
        val evDesc = event.contentDescription?.toString()
        // Pro 18: Панель громкости и системные кнопки звука не должны вызывать BACK / сброс шторки даже на экране блокировки!
        if (isSystemUiVolumeOrNonShadeEvent(eventClassName, evTexts, evDesc)) {
          return
        }
        val clsLow = eventClassName.lowercase()
        val isShadeOrPanel = clsLow.contains("shade") || clsLow.contains("panel") ||
          clsLow.contains("status") || clsLow.contains("quick") || clsLow.contains("qs") ||
          clsLow.contains("notification") || clsLow.contains("recents") || clsLow.contains("dialog") ||
          event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (isShadeOrPanel) {
          try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
              performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            } else {
              performGlobalAction(GLOBAL_ACTION_BACK)
            }
          } catch (_: Exception) {}
        }
        if (overlayView == null || !isOverlayForTotalDeviceLock) {
          showLockOverlay(
            reasonText = com.example.util.BootPrefs.getDeviceLockReason(applicationContext),
            isDeviceTotalLock = true,
            blockedPackageName = null
          )
        }
        return
      }
      if (!isEmergencyOrDialer) {
        ejectBlockedAppToHome(packageName)
        if (overlayView == null || !isOverlayForTotalDeviceLock) {
          val friendlyName = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, packageName)
          DeviceControlDebugger.logEvent("БЛОКИРОВКА_ТЕЛЕФОНА", "Перехвачена попытка открыть $friendlyName при заблокированном телефоне", "BLOCKED")
          showLockOverlay(
            reasonText = com.example.util.BootPrefs.getDeviceLockReason(applicationContext),
            isDeviceTotalLock = true,
            blockedPackageName = null
          )
        }
        return
      }
    }

    // Pro 18: Мгновенный выход для панели громкости и не-шторочных событий SystemUI во ВСЕХ приложениях —
    // без перенастройки serviceInfo, без проверки шторки и без вмешательства в громкость!
    if (pkgLower == "com.android.systemui" &&
        isSystemUiVolumeOrNonShadeEvent(
          eventClassName = eventClassName,
          eventTexts = event.text?.mapNotNull { it?.toString() }.orEmpty(),
          eventContentDesc = event.contentDescription?.toString()
        )) {
      return
    }

    val isSystemOrSelf = pkgLower == applicationContext.packageName.lowercase() ||
      DeviceUsageTracker.isSystemShellOrNoiseEntry(packageName)

    val isCoreWhitelisted = DeviceUsageTracker.isWhitelistedCoreMdmPackage(applicationContext, packageName) ||
      (isOtaWindowActive && (isInstallerPkg || isPlayProtectOtaWindow))

    // Динамически включаем/выключаем TYPE_WINDOW_CONTENT_CHANGED для максимальной экономии батареи
    updateDynamicEventFilterForPackage(packageName)

    // ПЕРЕХВАТ ШТОРКИ УВЕДОМЛЕНИЙ (чтение/ответы на сообщения запрещённых программ) И ПЛАВАЮЩИХ ОКОН / КАРУСЕЛИ
    if (pkgLower == "com.android.systemui" && inspectAndBlockNotificationShade(event, eventClassName, nowMs)) {
      return
    }
    if (!isCoreWhitelisted && inspectAndBlockRecentsOrMultiWindow(event, packageName, nowMs)) {
      return
    }

    // МГНОВЕННЫЙ ПРЕДПУСКОВОЙ PIN-ШЛЮЗ (0 мс) — работает 100% АВТОНОМНО даже без сети!
    if (!isSystemOrSelf && !isCoreWhitelisted) {
      val isBlockedByParent = blockedPackageNames.contains(pkgLower) ||
        com.example.util.BootPrefs.isPackageBlocked(applicationContext, pkgLower)
      val limitInfo = appLimitsMap[pkgLower]
      val appLim = limitInfo?.first ?: 0
      val appUsed = limitInfo?.second ?: 0
      val dailyLim = dailyScreenLimitMinutesCached
      val dailyUsed = dailyScreenUsedMinutesCached
      val isTempPinUnlockedNow = isPackageTemporarilyUnlockedByPin(pkgLower)
      if (isBlockedByParent && isTempPinUnlockedNow) {
        val untilMs = maxOf(
          temporaryPinUnlockedPackages[pkgLower] ?: 0L,
          sharedTemporaryPinUnlockedPackages[pkgLower] ?: 0L
        )
        val remMin = ((untilMs - nowMs) / 60_000L).coerceAtLeast(1L)
        val friendlyPinApp = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, packageName)
        DeviceControlDebugger.logTemporaryPinAppAccess(pkgLower, friendlyPinApp, remMin)
      }
      val restriction = com.example.util.BootPrefs.evaluateAutonomousAppRestriction(
        isAppBlocked = isBlockedByParent,
        appLimitMinutes = appLim,
        appUsedMinutesToday = appUsed,
        dailyScreenLimitMinutes = dailyLim,
        dailyScreenUsedMinutesToday = dailyUsed,
        isTemporarilyUnlockedByPin = isTempPinUnlockedNow
      )
      if (restriction != null) {
        if (restriction == com.example.util.BootPrefs.AutonomousRestrictionReason.BLOCKED && !blockedPackageNames.contains(pkgLower)) {
          blockedPackageNames = blockedPackageNames + pkgLower
          rebuildBlockedLabelsIndex()
        }
        val friendlyName = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, packageName)
        currentForegroundPackage = packageName
        currentForegroundAppLabel = friendlyName
        val isOfflineNow = com.example.util.XiaomiDiagnosticsHelper.detectNetworkType(applicationContext) == "NONE"
        val offlineTag = if (isOfflineNow) " [офлайн]" else ""
        val reasonText = when (restriction) {
          com.example.util.BootPrefs.AutonomousRestrictionReason.BLOCKED -> {
            DeviceControlDebugger.logEvent("ЗАПРЕТ_ПРИЛОЖЕНИЯ", "Перехвачен запуск заблокированной программы: $friendlyName$offlineTag", "INTERCEPTED")
            "Программа «$friendlyName» заблокирована родителем.\nВведите PIN-код родителя, чтобы открыть программу на 15 мин."
          }
          com.example.util.BootPrefs.AutonomousRestrictionReason.APP_LIMIT -> {
            DeviceControlDebugger.logEvent("ЛИМИТ_ВРЕМЕНИ", "Исчерпан лимит для $friendlyName ($appUsed/$appLim мин)$offlineTag", "INTERCEPTED")
            "Дневной лимит времени для «$friendlyName» исчерпан ($appLim мин).\nВведите PIN-код родителя, чтобы открыть программу на 15 мин."
          }
          com.example.util.BootPrefs.AutonomousRestrictionReason.DAILY_SCREEN_LIMIT -> {
            DeviceControlDebugger.logEvent("ЛИМИТ_ВРЕМЕНИ", "Исчерпан общий дневной лимит экрана ($dailyUsed/$dailyLim мин) при запуске $friendlyName$offlineTag", "INTERCEPTED")
            "Общий дневной лимит экранного времени ($dailyLim мин) на сегодня исчерпан.\nВведите PIN-код родителя, чтобы временно открыть программу."
          }
        }
        interceptAndGateBlockedApp(
          packageName = pkgLower,
          reasonText = reasonText
        )
        return
      }
    }

    val prevPkg = currentForegroundPackage
    val isBrowserApp = isUniversalBrowserPackage(packageName)
    val isSettingsOrSecurityPkg = isSettingsOrSecurityPackage(pkgLower)
    if (shouldThrottleContentEvent(
        eventType = event.eventType,
        packageName = packageName,
        prevPackageName = prevPkg,
        isSettingsOrSecurityPkg = isSettingsOrSecurityPkg,
        isBrowserApp = isBrowserApp,
        nowMs = nowMs,
        lastProcessedMs = lastContentEventProcessedMs
      )) {
      return
    }
    lastContentEventProcessedMs = nowMs

    // Лёгкое отслеживание активного приложения БЕЗ обхода дерева AccessibilityNodeInfo на UI-потоке
    if (!isSystemOrSelf) {
      // Pro.94: Включаем локальный DNS VPN ТОЛЬКО когда ребёнок в браузере; при выходе — гасим через 20 с (0% VPN в фоне)
      if (isChildDeviceRole && prevPkg != packageName && !pkgLower.contains("inputmethod") && !pkgLower.contains("keyboard")) {
        KidsGuardDnsFilterVpnService.onBrowserForegroundStateChanged(
          context = applicationContext,
          isBrowserActive = isBrowserApp,
          immediateStop = false
        )
      }
      val friendlyName = if (prevPkg == packageName && currentForegroundAppLabel.isNotBlank()) {
        currentForegroundAppLabel
      } else {
        DeviceUsageTracker.getFriendlyAppLabel(applicationContext, packageName)
      }
      if (!DeviceUsageTracker.isSystemShellOrNoiseEntry(packageName, friendlyName)) {
        currentForegroundPackage = packageName
        currentForegroundAppLabel = friendlyName
        if (!pkgLower.contains("inputmethod") && !pkgLower.contains("keyboard") && !isHomeLauncherPackage(pkgLower)) {
          lastRealUserForegroundPackage = packageName
        } else if (isHomeLauncherPackage(pkgLower)) {
          lastRealUserForegroundPackage = null
        }

        if (prevPkg != packageName || (nowMs - lastContentPushTimeMs > 20_000L)) {
          val eventTitle = DeviceUsageTracker.sanitizeWindowEventTitle(
            event.text.firstOrNull()?.toString(),
            friendlyName
          )
          val lightweightSummary = if (eventTitle != null && isBrowserApp) "$friendlyName • $eventTitle" else friendlyName
          DeviceUsageTracker.setForegroundApp(lightweightSummary, packageName)
          if (activeChildId > 0 && (prevPkg != packageName || lightweightSummary != lastPushedContentSummary)) {
            lastContentPushTimeMs = nowMs
            lastPushedContentSummary = lightweightSummary
            val switchedPackage = prevPkg != packageName
            serviceScope.launch(a11yIoDispatcher) {
              CloudSyncManager(applicationContext).updateActiveAppOnly(activeChildId, lightweightSummary)
              if (switchedPackage && isLiveStreamingActiveNow() && (nowMs - lastPingCaptureA11yMs >= 5_000L)) {
                lastPingCaptureA11yMs = nowMs
                delay(350L)
                triggerImmediateCaptureNow()
              }
            }
          }
        }
      }
    }

    // 4. Pro 40: Усиленная универсальная защита Настроек, Установщика, Прав и OEM-центров безопасности
    // ВАЖНО: проверяется ДО `if (isCoreWhitelisted) return`, т.к. packageinstaller и permissioncontroller входят в
    // белый список MDM (чтобы их не блокировал дневной лимит), но попытку удалить KidsGuard или отозвать его права
    // ОБЯЗАТЕЛЬНО нужно мгновенно накрывать PIN-экраном!
    if (isChildDeviceRole &&
        isSettingsOrSecurityPkg &&
        com.example.util.BootPrefs.isProtectSettingsEnabled(applicationContext) &&
        !shouldBypassSettingsGuard(com.example.util.DeviceSecurityPermissionHelper.isSettingUpPermissions, nowMs)) {
      val windowSample = collectCompactWindowTextSample(event, eventClassName, maxNodes = 70)
      val isApkUpdateScreen = (pkgLower.contains("packageinstaller") || pkgLower.contains("apkinstaller")) &&
        (windowSample.contains("обновить") || windowSample.contains("установить") ||
          windowSample.contains("update") || windowSample.contains("install")) &&
        !windowSample.contains("удалить") && !windowSample.contains("uninstall")

      if (isApkUpdateScreen && isOtaWindowActive) {
        if (overlayView != null) hideLockOverlay()
        return
      }

      val tamperReason = detectSensitiveSettingsTamper(windowSample, pkgLower)
      if (tamperReason != null) {
        DeviceControlDebugger.logEventImmediate(
          "ЗАЩИТА_НАСТРОЕК",
          "Заблокирован обход в Настройках/Безопасности ($pkgLower): $tamperReason",
          "BLOCKED",
          "CHILD"
        )
        Log.w(TAG, "Anti-tamper settings guard triggered: $tamperReason (pkg=$pkgLower)")
        com.example.util.SosEmergencySender.sendTamperAlert(
          context = applicationContext,
          alertType = "TAMPER_SETTINGS",
          title = "🚨 Попытка изменить защищённые Настройки!",
          message = "На телефоне ребёнка заблокирован вход в раздел: $tamperReason",
          minIntervalMs = 12_000L
        )
        lastGuardedSettingsPkg = packageName
        showLockOverlay(
          reasonText = "🛡️ Раздел Настроек защищён KidsGuard!\n($tamperReason)\n\nУведомление отправлено родителю. Для входа нужен PIN родителя.",
          isDeviceTotalLock = false,
          blockedPackageName = SETTINGS_GUARD_PACKAGE_TOKEN
        )
        return
      }
    }

    if (isCoreWhitelisted) {
      return
    }

    // 5. Универсальный перехватчик сайтов во ВСЕХ браузерах (Chrome, Mi Browser, Samsung, Yandex, Opera, Firefox, Brave, Edge, DuckDuckGo):
    // - Извлекает посещённый домен из адресной строки любого браузера
    // - Мгновенно блокирует сайт, если его домен заблокирован родителем
    // - Записывает каждый посещённый сайт с точной датой и временем (DateTime) в лог сайтов и активности для родителя
    if (isBrowserApp) {
      val extractedSite = extractBrowserUrlOrDomainFromWindow(event, nowMs)
      val detectedDomain = extractedSite?.first.orEmpty()
      val detectedFullUrl = extractedSite?.second.orEmpty()
      val eventText = (
        detectedDomain + " " + detectedFullUrl + " " +
        event.text.joinToString(" ") + " " +
        (event.contentDescription?.toString() ?: "")
      ).lowercase()

      if (eventText.isNotBlank()) {
        val allBlockedDomains = (blockedDomainsList + com.example.util.BootPrefs.getBlockedDomains(applicationContext)).distinct()
        val lowFullUrl = detectedFullUrl.lowercase()
        val matchedDomain = allBlockedDomains.firstOrNull { dom ->
          dom.isNotBlank() && (
            detectedDomain == dom ||
            detectedDomain.endsWith(".$dom") ||
            (lowFullUrl.isNotBlank() && (lowFullUrl.contains("://$dom") || lowFullUrl.contains(".$dom/") || lowFullUrl.startsWith(dom))) ||
            (detectedDomain.isBlank() && eventText.contains(dom))
          )
        }
        val matchedKeyword = blockedKeywordsList.firstOrNull { it.isNotBlank() && eventText.contains(it) }
        val matchedCategory = when {
          "ADULT" in blockedCategoriesSet && listOf("porn", "xxx", "pornhub", "xvideos", "onlyfans", "порно", "секс 18+").any { eventText.contains(it) } -> "Контент 18+"
          "GAMBLING" in blockedCategoriesSet && listOf("1xbet", "fonbet", "casino", "казино", "vulkan", "stake.com").any { eventText.contains(it) } -> "Азартные игры и казино"
          "VIOLENCE" in blockedCategoriesSet && listOf("даркнет", "шок-контент", "оружие купить").any { eventText.contains(it) } -> "Насилие и оружие"
          "DRUGS" in blockedCategoriesSet && listOf("вейп купить", "снюс", "закладки").any { eventText.contains(it) } -> "Наркотики и вейпы"
          else -> null
        }
        val blockReason = when {
          matchedDomain != null -> "Сайт $matchedDomain заблокирован родителем"
          matchedKeyword != null -> "Запрещенный поисковый запрос: «$matchedKeyword»"
          matchedCategory != null -> "Блокировка категории: $matchedCategory"
          else -> null
        }
        if (blockReason != null) {
          DeviceControlDebugger.logEvent("ВЕБ_ФИЛЬТР", "$blockReason (вкладка перенаправлена, браузер открыт)", "BLOCKED")
          redirectBlockedBrowserTab(
            browserPackage = packageName,
            reasonText = blockReason,
            blockedDomain = matchedDomain
          )
          return
        }

        // Логируем только реальный посещённый ребёнком сайт из браузера (отсекая служебные SDK/CDN домены!)
        if (detectedDomain.length >= 4 &&
            detectedDomain.contains(".") &&
            !KidsGuardDnsFilterVpnService.isServiceOrSdkNoiseDomain(detectedDomain)) {
          val isNewDomainOrExpired = detectedDomain != lastLoggedBrowserDomain ||
            (nowMs - lastLoggedBrowserDomainMs) >= 25_000L
          if (isNewDomainOrExpired && activeChildId > 0) {
            lastLoggedBrowserDomain = detectedDomain
            lastLoggedBrowserDomainMs = nowMs
            val browserLabel = currentForegroundAppLabel.ifBlank {
              DeviceUsageTracker.getFriendlyAppLabel(applicationContext, packageName)
            }
            val webSummary = "$browserLabel • 🌐 $detectedDomain"
            lastPushedContentSummary = webSummary
            DeviceUsageTracker.setForegroundApp(webSummary, packageName)
            serviceScope.launch(a11yIoDispatcher) {
              CloudSyncManager(applicationContext).updateActiveAppOnly(activeChildId, webSummary)
              if (isDeviceStorageUnlocked()) {
                com.example.data.cloud.OfflineStoreAndForwardManager.recordChildActivityOffline(
                  context = applicationContext,
                  childId = activeChildId,
                  packageName = "web:$detectedDomain",
                  appName = "🌐 $detectedDomain",
                  windowTitle = "🌐 $detectedDomain • $browserLabel" +
                    (if (detectedFullUrl.isNotBlank() && detectedFullUrl != detectedDomain) " ($detectedFullUrl)" else ""),
                  durationSeconds = 10,
                  deviceType = "PHONE"
                )
                if (com.example.data.cloud.DirectP2pSocketEngine.isParentActivelyConnected()) {
                  com.example.data.cloud.OfflineStoreAndForwardManager.flushUnsyncedHistoryToParent(
                    context = applicationContext,
                    childId = activeChildId
                  )
                }
              }
            }
          }
        }
      }
    }

    if (prevPkg != packageName && !isSystemOrSelf) {
      DeviceControlDebugger.logEvent("ОТКРЫТИЕ_ПРОГРАММЫ", "Активное окно: $currentForegroundAppLabel", "SUCCESS")
    }
  }

  /**
   * Извлекает текущий открытый сайт (домен + URL) из адресной строки любого браузера:
   * Chrome, Xiaomi Mi Browser, Samsung Internet, Яндекс Браузер, Opera, Firefox, Brave, Edge, DuckDuckGo, Vivaldi, UC.
   */
  private fun extractBrowserUrlOrDomainFromWindow(event: AccessibilityEvent, nowMs: Long): Pair<String, String>? {
    val domainRegex = Regex("""(?:https?://)?(?:www\.)?([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+)(?:/[^\s]*)?""", RegexOption.IGNORE_CASE)
    // 1. Сначала проверяем текст самого события (0 затрат IPC)
    for (t in event.text) {
      val candidate = t?.toString()?.trim().orEmpty()
      if (candidate.length in 4..240 && candidate.contains(".") && !candidate.contains(" ")) {
        val m = domainRegex.find(candidate)
        val host = m?.groupValues?.getOrNull(1)?.lowercase().orEmpty()
        if (isValidExtractedDomain(host)) {
          return Pair(host, candidate.take(140))
        }
      }
    }

    if (nowMs - lastBrowserUrlScanMs < 900L) return null
    lastBrowserUrlScanMs = nowMs

    // 2. Быстрый поиск узла адресной строки браузера (не более 55 узлов в глубину)
    val addressBarIdHints = listOf(
      "url_bar", "url_field", "search_box_text", "mozac_browser_toolbar_url_view",
      "address_bar", "omnibox", "location_bar", "bro_omnibox", "custom_tab_toolbar",
      "url_edit", "toolbar_url", "address_edit"
    )
    try {
      val root = rootInActiveWindow ?: return null
      val queue = ArrayDeque<AccessibilityNodeInfo>()
      queue.add(root)
      var visited = 0
      while (queue.isNotEmpty() && visited < 55) {
        val node = queue.removeFirst()
        visited++
        val vid = node.viewIdResourceName?.lowercase().orEmpty()
        val txt = node.text?.toString()?.trim().orEmpty()
        if (txt.length in 4..260 && txt.contains(".")) {
          val isUrlView = addressBarIdHints.any { vid.contains(it) } || !txt.contains(" ")
          if (isUrlView) {
            val m = domainRegex.find(txt)
            val host = m?.groupValues?.getOrNull(1)?.lowercase()?.removePrefix("www.").orEmpty()
            if (isValidExtractedDomain(host)) {
              return Pair(host, txt.take(140))
            }
          }
        }
        val count = node.childCount
        for (i in 0 until count) {
          node.getChild(i)?.let { queue.add(it) }
        }
      }
    } catch (_: Exception) {}
    return null
  }

  private fun isValidExtractedDomain(host: String): Boolean {
    if (host.length < 4 || !host.contains(".")) return false
    val tld = host.substringAfterLast('.', "")
    if (tld.length !in 2..10 || tld.any { !it.isLetter() }) return false
    if (host.endsWith(".apk") || host.endsWith(".png") || host.endsWith(".jpg") || host.endsWith(".mp4")) return false
    return true
  }

  override fun onInterrupt() {}

  @Volatile
  private var lastActivityWanHealMs: Long = 0L

  private fun collectNodeTreeTextSample(root: AccessibilityNodeInfo?, maxNodes: Int = 55): String {
    if (root == null) return ""
    val sb = StringBuilder(384)
    try {
      val queue = ArrayDeque<AccessibilityNodeInfo>()
      queue.add(root)
      var visited = 0
      while (queue.isNotEmpty() && visited < maxNodes) {
        val node = queue.removeFirst()
        visited++
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
          sb.append(it.lowercase()).append(' ')
        }
        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
          sb.append(it.lowercase()).append(' ')
        }
        val childCount = node.childCount.coerceAtMost(14)
        for (i in 0 until childCount) {
          node.getChild(i)?.let { queue.add(it) }
        }
      }
    } catch (_: Exception) {}
    return sb.toString()
  }

  @Volatile
  private var lastOtaAutoClickedLabel: String = ""
  @Volatile
  private var lastOtaAutoClickedSameLabelCount: Int = 0
  @Volatile
  private var lastOtaDiagLogMs: Long = 0L

  private fun performGestureTapOnNode(node: AccessibilityNodeInfo): Boolean {
    return try {
      val rect = android.graphics.Rect()
      node.getBoundsInScreen(rect)
      if (rect.width() <= 0 || rect.height() <= 0) return false
      val cx = rect.centerX().toFloat()
      val cy = rect.centerY().toFloat()
      if (cx <= 0f || cy <= 0f) return false
      val path = android.graphics.Path().apply { moveTo(cx, cy) }
      val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(path, 0L, 65L)
      val gesture = android.accessibilityservice.GestureDescription.Builder()
        .addStroke(stroke)
        .build()
      dispatchGesture(gesture, null, null)
    } catch (_: Exception) {
      false
    }
  }

  private fun autoConfirmPackageInstallerUpdate(
    root: AccessibilityNodeInfo?,
    isPlayProtectDialog: Boolean = false
  ) {
    if (root == null) return
    val nowMs = System.currentTimeMillis()
    if ((nowMs - lastOtaAutoClickMs) < 550L) return
    try {
      val windowTextSb = StringBuilder(384)
      val clickableCandidates = ArrayList<Pair<String, AccessibilityNodeInfo>>()
      val clickableViewIds = ArrayList<Pair<String, AccessibilityNodeInfo>>()
      val queue = ArrayDeque<AccessibilityNodeInfo>()
      queue.add(root)
      var visited = 0
      while (queue.isNotEmpty() && visited < 140) {
        val node = queue.removeFirst()
        visited++
        val txt = node.text?.toString()?.trim()?.lowercase().orEmpty()
        val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
        val viewId = try { node.viewIdResourceName?.trim()?.lowercase().orEmpty() } catch (_: Exception) { "" }
        if (txt.isNotEmpty()) windowTextSb.append(txt).append(' ')
        if (desc.isNotEmpty()) windowTextSb.append(desc).append(' ')

        var clickTarget: AccessibilityNodeInfo? = null
        if (node.isClickable && node.isEnabled) {
          clickTarget = node
        } else if (txt.isNotEmpty() || desc.isNotEmpty()) {
          var parent = node.parent
          var depth = 0
          while (parent != null && depth < 5) {
            if (parent.isClickable && parent.isEnabled) {
              clickTarget = parent
              break
            }
            parent = parent.parent
            depth++
          }
        }
        val label = txt.ifBlank { desc }
        if (clickTarget != null) {
          if (label.isNotEmpty()) {
            clickableCandidates.add(label to clickTarget)
          }
          if (viewId.isNotEmpty()) {
            clickableViewIds.add(viewId to clickTarget)
          }
        }
        val cnt = node.childCount.coerceAtMost(20)
        for (i in 0 until cnt) {
          node.getChild(i)?.let { queue.add(it) }
        }
      }

      val pkgName = root.packageName?.toString()?.trim().orEmpty()
      val fullWindowText = windowTextSb.toString()
      var chosenLabel = resolveOtaAutoClickActionLabel(
        isPlayProtectDialog = isPlayProtectDialog,
        windowTextLower = fullWindowText,
        clickableLabelsLower = clickableCandidates.map { it.first }
      )
      var targetNode: AccessibilityNodeInfo? = if (chosenLabel != null) {
        clickableCandidates.firstOrNull { it.first == chosenLabel }?.second
      } else null

      // Pro 52: Резервный поиск положительной кнопки установщика по viewId (android:id/button1 и т.п.),
      // если Android 16 / HyperOS 3 скрыл текст кнопки через ACCESSIBILITY_DATA_SENSITIVE!
      if (targetNode == null && !isPlayProtectDialog) {
        val byId = clickableViewIds.firstOrNull { (vid, _) ->
          isSafePositiveInstallerButtonViewId(vid, fullWindowText)
        }
        if (byId != null) {
          chosenLabel = byId.first
          targetNode = byId.second
        }
      }

      if (targetNode == null || chosenLabel == null) {
        if ((clickableCandidates.isNotEmpty() || clickableViewIds.isNotEmpty()) && (nowMs - lastOtaDiagLogMs) >= 4_000L) {
          lastOtaDiagLogMs = nowMs
          val roleSrc = if (isChildDeviceRole) "CHILD" else "PARENT"
          DeviceControlDebugger.logEventImmediate(
            "OTA_ОКНО_КНОПКИ",
            "Окно установщика ($pkgName): кнопки=${clickableCandidates.map { it.first }.distinct().take(6)} | ids=${clickableViewIds.map { it.first }.distinct().take(5)}",
            "INFO",
            roleSrc
          )
        }
        return
      }

      val isRepeatSameButton = chosenLabel == lastOtaAutoClickedLabel && (nowMs - lastOtaAutoClickMs) < 3_500L
      if (isRepeatSameButton) {
        lastOtaAutoClickedSameLabelCount += 1
      } else {
        lastOtaAutoClickedLabel = chosenLabel
        lastOtaAutoClickedSameLabelCount = 1
      }

      // Pro 51 / Pro 52: Если ACTION_CLICK вернул false ИЛИ кнопка осталась на экране после прошлого клика
      // (HyperOS 3 / Android 16 PackageInstaller иногда игнорирует ACTION_CLICK), добиваем реальным жестом тапа!
      var clickedMethod = ""
      val preferGesture = lastOtaAutoClickedSameLabelCount >= 2
      if (!preferGesture && targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
        clickedMethod = "ACTION_CLICK"
      } else if (performGestureTapOnNode(targetNode)) {
        clickedMethod = "GESTURE"
      } else if (preferGesture && targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
        clickedMethod = "ACTION_CLICK"
      }

      if (clickedMethod.isNotEmpty()) {
        lastOtaAutoClickMs = nowMs
        ApkUpdateInstaller.markOtaInstallWindowActive()
        Log.d(TAG, "Auto-clicked OTA button ($clickedMethod, playProtect=$isPlayProtectDialog, pkg=$pkgName): '$chosenLabel'")
        val roleSrc = if (isChildDeviceRole) "CHILD" else "PARENT"
        if (isPlayProtectDialog) {
          DeviceControlDebugger.logEventImmediate(
            "OTA_PLAY_PROTECT_АВТОКЛИК",
            "Автоподтверждение Google Play Защиты ($clickedMethod): нажато «$chosenLabel»",
            "SUCCESS",
            roleSrc
          )
        } else if ((nowMs - lastOtaDiagLogMs) >= 1_800L) {
          lastOtaDiagLogMs = nowMs
          DeviceControlDebugger.logEventImmediate(
            "OTA_АВТОКЛИК",
            "Автонажатие в установщике ($pkgName, $clickedMethod): «$chosenLabel»",
            "SUCCESS",
            roleSrc
          )
        }
      }
    } catch (_: Exception) {}
  }

  @SuppressLint("InflateParams")
  private fun showLockOverlay(
    reasonText: String,
    isDeviceTotalLock: Boolean,
    blockedPackageName: String? = null
  ) {
    // ИСПРАВЛЕНИЕ МЕРЦАНИЯ ЭКРАНА БЛОКИРОВКИ ПОСЛЕ РЕСТАРТА:
    // Если оверлей уже висит на экране в том же режиме (блокировка программы или полная блокировка телефона),
    // НИКОГДА не вызываем removeViewImmediate + addView и не пересоздаём окно —
    // просто обновляем текст на месте (0 мс, 0 миганий между рабочим столом и окном блокировки)!
    val existingOverlay = overlayView
    if (existingOverlay != null) {
      val stillAttached = existingOverlay.isAttachedToWindow || existingOverlay.parent != null
      if (!stillAttached) {
        // Оверлей был откреплён системой (MIUI/перезапуск поверхности) — сбрасываем ссылку и пересоздаём окно!
        overlayView = null
      } else if (isOverlayForTotalDeviceLock == isDeviceTotalLock &&
          (isDeviceTotalLock || currentBlockedOverlayPackage == blockedPackageName)) {
        currentBlockedOverlayPackage = if (isDeviceTotalLock) null else blockedPackageName
        val tv = existingOverlay.findViewById<TextView>(android.R.id.text1)
        if (tv != null && tv.text?.toString() != reasonText) {
          tv.text = reasonText
        }
        return
      } else {
        hideLockOverlay()
      }
    }

    isOverlayForTotalDeviceLock = isDeviceTotalLock
    currentBlockedOverlayPackage = if (isDeviceTotalLock) null else blockedPackageName

    try {
      // Используем TYPE_ACCESSIBILITY_OVERLAY (API 22+): он рисуется ВЫШЕ плавающих окон MIUI,
      // разделителя разделённого экрана, PIP и боковых шторок! При отказе ROM делаем fallback на TYPE_APPLICATION_OVERLAY.
      val flags = WindowManager.LayoutParams.FLAG_FULLSCREEN or
          WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
          WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
          WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
          WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
          WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED

      fun buildParams(windowType: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
          WindowManager.LayoutParams.MATCH_PARENT,
          WindowManager.LayoutParams.MATCH_PARENT,
          windowType,
          flags,
          PixelFormat.OPAQUE
        ).apply {
          gravity = Gravity.CENTER
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
          }
        }
      }

      val layout = com.example.util.UnifiedLockScreenViewBuilder.buildLockView(
        context = this,
        reasonText = reasonText,
        isDeviceTotalLock = isDeviceTotalLock,
        blockedPackageName = blockedPackageName,
        onCloseToHome = if (!isDeviceTotalLock) {
          {
            val pkgToEject = if (blockedPackageName == SETTINGS_GUARD_PACKAGE_TOKEN) {
              lastGuardedSettingsPkg
            } else {
              blockedPackageName
            }
            ejectBlockedAppToHome(pkgToEject, forceMultiWindowExit = true)
            hideLockOverlay()
            DeviceTotalLockManager.activeLockActivityCloser?.invoke()
          }
        } else null,
        onUnlocked = {
          if (isDeviceTotalLock) {
            isDeviceLocked = false
            DeviceTotalLockManager.releaseTotalLock(applicationContext)
            hideLockOverlay()
          } else {
            val targetPkg = blockedPackageName?.trim().orEmpty()
            if (targetPkg == SETTINGS_GUARD_PACKAGE_TOKEN) {
              // Родитель подтвердил PIN для защищённого раздела Настроек:
              // даём 5-минутный пропуск и убираем оверлей — нужный экран Настроек остаётся открытым прямо под ним!
              grantSettingsGuardPass(5L * 60_000L)
              hideLockOverlay()
              DeviceTotalLockManager.activeLockActivityCloser?.invoke()
            } else {
              hideLockOverlay()
              DeviceTotalLockManager.activeLockActivityCloser?.invoke()
              if (targetPkg.isNotBlank()) {
                grantTemporaryPinUnlockForPackage(targetPkg)
                com.example.util.PrivilegedRightsController.applyOsPackageSuspension(
                  context = applicationContext,
                  packageName = targetPkg,
                  suspend = false
                )
                try {
                  val launchIntent = packageManager.getLaunchIntentForPackage(targetPkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                  }
                  if (launchIntent != null) {
                    startActivity(launchIntent)
                  }
                } catch (_: Exception) {}
              }
            }
          }
        }
      )

      val wm = windowManager ?: (getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.also { windowManager = it }
      var attached = false
      if (wm != null) {
        try {
          val a11yParams = buildParams(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
          wm.addView(layout, a11yParams)
          attached = true
        } catch (a11yErr: Exception) {
          Log.w(TAG, "TYPE_ACCESSIBILITY_OVERLAY fallback to APPLICATION_OVERLAY: ${a11yErr.message}")
        }
      }

      if (!attached) {
        if (wm == null || !Settings.canDrawOverlays(applicationContext)) {
          com.example.ui.screens.ChildLockScreenActivity.launch(
            context = applicationContext,
            reason = reasonText,
            isDeviceTotalLock = isDeviceTotalLock,
            blockedPackageName = blockedPackageName,
            forceActivityFallback = true
          )
          return
        }
        val fallbackType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
          @Suppress("DEPRECATION")
          WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }
        wm.addView(layout, buildParams(fallbackType))
      }

      overlayView = layout
      // Не держим экран включённым бесконечно (это сильно сажает батарею, пока телефон
      // лежит заблокированным). Через 45 секунд разрешаем экрану погаснуть — сам оверлей
      // остаётся и снова покажется при включении экрана.
      keepScreenOnClearRunnable?.let { mainUiHandler.removeCallbacks(it) }
      val clearRunnable = Runnable {
        try {
          val v = overlayView ?: return@Runnable
          val p = v.layoutParams as? WindowManager.LayoutParams
          if (p != null) {
            p.flags = p.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
            windowManager?.updateViewLayout(v, p)
          }
        } catch (_: Exception) {}
      }
      keepScreenOnClearRunnable = clearRunnable
      mainUiHandler.postDelayed(clearRunnable, 45_000L)
    } catch (e: Exception) {
      Log.e(TAG, "Error displaying overlay: ${e.message}")
      com.example.ui.screens.ChildLockScreenActivity.launch(
        context = applicationContext,
        reason = reasonText,
        isDeviceTotalLock = isDeviceTotalLock,
        blockedPackageName = blockedPackageName,
        forceActivityFallback = true
      )
    }
  }

  private fun collectCompactWindowTextSample(
    event: AccessibilityEvent,
    eventClassName: String,
    maxNodes: Int = 65
  ): String {
    val sb = StringBuilder(512)
    sb.append(eventClassName.lowercase()).append(' ')
    for (t in event.text) {
      sb.append(t?.toString()?.lowercase().orEmpty()).append(' ')
    }
    event.contentDescription?.toString()?.lowercase()?.let { sb.append(it).append(' ') }
    val root = try { rootInActiveWindow } catch (_: Exception) { null } ?: return sb.toString()
    val queue = ArrayDeque<AccessibilityNodeInfo>()
    queue.add(root)
    var visited = 0
    while (queue.isNotEmpty() && visited < maxNodes) {
      val node = queue.removeFirst()
      visited++
      try {
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
          sb.append(it.lowercase()).append(' ')
        }
        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
          sb.append(it.lowercase()).append(' ')
        }
        val childCount = node.childCount.coerceAtMost(14)
        for (i in 0 until childCount) {
          val ch = node.getChild(i)
          if (ch != null) queue.add(ch)
        }
      } catch (_: Exception) {}
    }
    return sb.toString()
  }

  /**
   * Слой 2 веб-фильтра: уводит ТОЛЬКО запрещённую вкладку браузера на безопасную страницу,
   * НЕ закрывая сам браузер и НЕ ставя полноэкранную блокировку программы!
   * Ребёнок сразу может открывать любые разрешённые сайты в Chrome / другом браузере.
   */
  private fun redirectBlockedBrowserTab(
    browserPackage: String,
    reasonText: String,
    blockedDomain: String?
  ) {
    val nowMs = System.currentTimeMillis()
    if (nowMs - lastWebRedirectAtMs < 1400L) return
    lastWebRedirectAtMs = nowMs
    lastLoggedBrowserDomain = "google.com"

    serviceScope.launch(Dispatchers.Main) {
      // 1. Заменяем текущую вкладку браузера на безопасную страницу (https://www.google.com/),
      // используя EXTRA_APPLICATION_ID — Chrome/Yandex/Samsung/Edge переиспользуют активную вкладку
      // и стирают заблокированный сайт из «последней открытой страницы»!
      var redirected = false
      try {
        val safeIntent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com/")).apply {
          setPackage(browserPackage)
          putExtra(android.provider.Browser.EXTRA_APPLICATION_ID, browserPackage)
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(safeIntent)
        redirected = true
      } catch (e: Exception) {
        Log.w(TAG, "Safe tab redirect fallback for $browserPackage: ${e.message}")
      }

      // 2. Показываем лёгкий неблокирующий верхний баннер на 4 сек (касания проходят сквозь него в браузер)
      showNonBlockingWebFilterBanner(reasonText)

      // 3. Мягкий фолбэк: если через 650 мс браузер всё ещё держит заблокированный URL (нестандартный движок),
      // нажимаем один раз «Назад», но НЕ сворачиваем браузер на рабочий стол.
      delay(650L)
      try {
        val activePkg = rootInActiveWindow?.packageName?.toString().orEmpty()
        if (activePkg == browserPackage) {
          val stillBlocked = !redirected || (blockedDomain != null && isCurrentBrowserAddressMatching(blockedDomain))
          if (stillBlocked) {
            performGlobalAction(GLOBAL_ACTION_BACK)
          }
        }
      } catch (_: Exception) {}
    }
  }

  private fun isCurrentBrowserAddressMatching(blockedDomain: String): Boolean {
    return try {
      val root = rootInActiveWindow ?: return false
      val queue = ArrayDeque<AccessibilityNodeInfo>()
      queue.add(root)
      var visited = 0
      val addressHints = listOf("url_bar", "url_field", "omnibox", "location_bar", "address_bar", "toolbar_url")
      while (queue.isNotEmpty() && visited < 40) {
        val node = queue.removeFirst()
        visited++
        val vid = node.viewIdResourceName?.lowercase().orEmpty()
        val txt = node.text?.toString()?.trim()?.lowercase().orEmpty()
        if (txt.isNotBlank() && (addressHints.any { vid.contains(it) } || !txt.contains(" "))) {
          if (txt.contains(blockedDomain)) return true
        }
        for (i in 0 until node.childCount) {
          node.getChild(i)?.let { queue.add(it) }
        }
      }
      false
    } catch (_: Exception) {
      false
    }
  }

  private fun showNonBlockingWebFilterBanner(reasonText: String) {
    hideWebFilterBanner()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(applicationContext)) {
      try {
        android.widget.Toast.makeText(applicationContext, "🌐 $reasonText", android.widget.Toast.LENGTH_SHORT).show()
      } catch (_: Exception) {}
      return
    }
    try {
      val wm = windowManager ?: (getSystemService(Context.WINDOW_SERVICE) as? WindowManager) ?: return
      windowManager = wm
      val density = resources.displayMetrics.density
      val dp = { v: Int -> (v * density).toInt() }

      val container = LinearLayout(applicationContext).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(12))
        background = android.graphics.drawable.GradientDrawable().apply {
          setColor(Color.parseColor("#E67F1D1D"))
          cornerRadius = dp(14).toFloat()
          setStroke(dp(1), Color.parseColor("#FCA5A5"))
        }
        elevation = dp(10).toFloat()
      }
      val titleTv = TextView(applicationContext).apply {
        text = "🛡️ Веб-фильтр KidsGuard"
        setTextColor(Color.WHITE)
        textSize = 14f
        setTypeface(null, android.graphics.Typeface.BOLD)
      }
      val bodyTv = TextView(applicationContext).apply {
        text = "$reasonText. Другие сайты в браузере открываются свободно."
        setTextColor(Color.parseColor("#FEE2E2"))
        textSize = 12.5f
        setPadding(0, dp(3), 0, 0)
      }
      container.addView(titleTv)
      container.addView(bodyTv)

      val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
      } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
      }
      val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        overlayType,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
          WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
          WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
      ).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        y = dp(44)
        width = (resources.displayMetrics.widthPixels * 0.92f).toInt()
      }

      wm.addView(container, params)
      webFilterBannerView = container
      webFilterBannerHideJob?.cancel()
      webFilterBannerHideJob = serviceScope.launch(Dispatchers.Main) {
        delay(4_000L)
        hideWebFilterBanner()
      }
    } catch (e: Exception) {
      Log.w(TAG, "showNonBlockingWebFilterBanner notice: ${e.message}")
    }
  }

  private fun hideWebFilterBanner() {
    webFilterBannerHideJob?.cancel()
    webFilterBannerHideJob = null
    webFilterBannerView?.let {
      try {
        windowManager?.removeView(it)
      } catch (_: Exception) {}
      webFilterBannerView = null
    }
  }

  /**
   * Автоматическое переключение системного тумблера Location (Геолокация) через «Спец. возможности»
   * (для телефонов без ПК/ADB). Безопасно ставит защиту Настроек на короткую паузу, открывает
   * настройки геолокации, нажимает главный тумблер + подтверждает диалог Xiaomi HyperOS,
   * а если фон заблокировал Настройки — открывает шторку Quick Settings и нажимает плитку GPS.
   */
  fun performAutomatedSystemLocationToggle(
    desiredEnabled: Boolean,
    onCompleted: (Boolean, String) -> Unit
  ) {
    if (isAutomatingSystemLocationToggle) {
      onCompleted(false, "Переключение Location уже выполняется")
      return
    }
    serviceScope.launch(Dispatchers.Main) {
      isAutomatingSystemLocationToggle = true
      grantSettingsGuardPass(14_000L)
      var success = false
      var clickedOnce = false
      var usedQuickSettings = false
      try {
        if (com.example.location.SystemLocationController.isSystemLocationEnabled(applicationContext) == desiredEnabled) {
          success = true
        } else {
          try {
            val locIntent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).apply {
              addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(locIntent)
          } catch (_: Exception) {}

          val settingsDeadlineMs = System.currentTimeMillis() + 3_200L
          while (System.currentTimeMillis() < settingsDeadlineMs) {
            delay(360L)
            if (com.example.location.SystemLocationController.isSystemLocationEnabled(applicationContext) == desiredEnabled) {
              success = true
              break
            }
            val root = try { rootInActiveWindow } catch (_: Exception) { null } ?: continue
            if (!clickedOnce) {
              if (tryClickSystemLocationSwitch(root, desiredEnabled)) {
                clickedOnce = true
                delay(480L)
                if (com.example.location.SystemLocationController.isSystemLocationEnabled(applicationContext) == desiredEnabled) {
                  success = true
                  break
                }
              }
            } else {
              // На Xiaomi HyperOS/MIUI после нажатия тумблера может выскочить диалог «Согласиться / Включить / ОК»
              if (tryClickLocationConfirmDialog(root)) {
                delay(450L)
                if (com.example.location.SystemLocationController.isSystemLocationEnabled(applicationContext) == desiredEnabled) {
                  success = true
                  break
                }
              }
            }
          }

          // Уровень 2B: если HyperOS не дал открыть Настройки из фона или тумблер не найден —
          // используем системную шторку Quick Settings (GLOBAL_ACTION_QUICK_SETTINGS), которая работает всегда!
          if (!success) {
            try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (_: Exception) {}
            delay(250L)
            val openedQs = try { performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS) } catch (_: Exception) { false }
            if (openedQs) {
              usedQuickSettings = true
              var qsClicked = false
              val qsDeadlineMs = System.currentTimeMillis() + 3_200L
              while (System.currentTimeMillis() < qsDeadlineMs) {
                delay(380L)
                if (com.example.location.SystemLocationController.isSystemLocationEnabled(applicationContext) == desiredEnabled) {
                  success = true
                  break
                }
                val root = try { rootInActiveWindow } catch (_: Exception) { null } ?: continue
                if (!qsClicked) {
                  if (tryClickQuickSettingsLocationTile(root, desiredEnabled)) {
                    qsClicked = true
                    clickedOnce = true
                    delay(500L)
                  }
                } else if (tryClickLocationConfirmDialog(root)) {
                  delay(450L)
                }
              }
            }
          }

          // Сразу закрываем Настройки/шторку назад
          try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (_: Exception) {}
          if (usedQuickSettings) {
            delay(180L)
            try { performGlobalAction(GLOBAL_ACTION_BACK) } catch (_: Exception) {}
          }
        }
      } catch (e: Exception) {
        Log.w(TAG, "performAutomatedSystemLocationToggle error: ${e.message}")
      } finally {
        isAutomatingSystemLocationToggle = false
      }
      val msg = if (success) {
        if (desiredEnabled) "Системная геолокация включена удалённо" else "Системная геолокация выключена удалённо"
      } else {
        "Не удалось автоматически переключить Location (выдайте ADB WRITE_SECURE_SETTINGS через fix_xiaomi_accessibility_forever.bat)"
      }
      DeviceControlDebugger.logEvent(
        "СИСТЕМНЫЙ_GPS_АВТО",
        "$msg (target=$desiredEnabled, clicked=$clickedOnce, qs=$usedQuickSettings)",
        if (success) "SUCCESS" else "WARNING",
        "CHILD"
      )
      onCompleted(success, msg)
    }
  }

  private fun tryClickLocationConfirmDialog(root: AccessibilityNodeInfo): Boolean {
    val q = ArrayDeque<AccessibilityNodeInfo>()
    q.add(root)
    var visited = 0
    while (q.isNotEmpty() && visited < 80) {
      val n = q.removeFirst()
      visited++
      val cls = n.className?.toString()?.lowercase().orEmpty()
      val txt = n.text?.toString()?.trim()?.lowercase().orEmpty()
      val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
      val isButtonLike = cls.contains("button") || n.isClickable
      if (isButtonLike && n.isEnabled &&
        com.example.location.SystemLocationController.matchesLocationConfirmButton(txt, desc)
      ) {
        if (clickNodeOrParent(n)) return true
      }
      val cnt = n.childCount.coerceAtMost(12)
      for (i in 0 until cnt) {
        n.getChild(i)?.let { q.add(it) }
      }
    }
    return false
  }

  private fun tryClickQuickSettingsLocationTile(root: AccessibilityNodeInfo, desiredEnabled: Boolean): Boolean {
    val q = ArrayDeque<AccessibilityNodeInfo>()
    q.add(root)
    var visited = 0
    while (q.isNotEmpty() && visited < 130) {
      val n = q.removeFirst()
      visited++
      val txt = n.text?.toString()?.trim()?.lowercase().orEmpty()
      val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
      if (com.example.location.SystemLocationController.matchesQuickSettingsLocationTile(txt, desc)) {
        val stateDesc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
          n.stateDescription?.toString()?.trim()?.lowercase().orEmpty()
        } else ""
        val combinedDesc = "$desc $stateDesc"
        val currentlyOn = when {
          combinedDesc.contains("включ") || combinedDesc.contains(" on") || combinedDesc.endsWith("on") -> true
          combinedDesc.contains("выключ") || combinedDesc.contains("отключ") || combinedDesc.contains(" off") -> false
          n.isCheckable -> n.isChecked
          else -> com.example.location.SystemLocationController.isSystemLocationEnabled(applicationContext)
        }
        if (com.example.location.SystemLocationController.shouldClickSwitchForTarget(currentlyOn, desiredEnabled)) {
          if (clickNodeOrParent(n)) return true
        } else {
          return true
        }
      }
      val cnt = n.childCount.coerceAtMost(16)
      for (i in 0 until cnt) {
        n.getChild(i)?.let { q.add(it) }
      }
    }
    return false
  }

  private fun tryClickSystemLocationSwitch(root: AccessibilityNodeInfo, desiredEnabled: Boolean): Boolean {
    val queue = ArrayDeque<AccessibilityNodeInfo>()
    queue.add(root)
    var visited = 0
    val switchCandidates = mutableListOf<AccessibilityNodeInfo>()
    val rowCandidates = mutableListOf<AccessibilityNodeInfo>()

    while (queue.isNotEmpty() && visited < 110) {
      val node = queue.removeFirst()
      visited++
      val cls = node.className?.toString()?.lowercase().orEmpty()
      val txt = node.text?.toString()?.trim()?.lowercase().orEmpty()
      val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()

      val isSwitchWidget = node.isCheckable ||
        cls.contains("switch") ||
        cls.contains("checkbox") ||
        cls.contains("toggle") ||
        cls.contains("slidingbutton")

      if (isSwitchWidget && node.isEnabled) {
        switchCandidates.add(node)
      }
      if (com.example.location.SystemLocationController.matchesMasterLocationRow(txt, desc)) {
        rowCandidates.add(node)
      }
      val cnt = node.childCount.coerceAtMost(16)
      for (i in 0 until cnt) {
        node.getChild(i)?.let { queue.add(it) }
      }
    }

    // 1. Сначала ищем тумблер в том же контейнере, где есть текст «Геолокация / Местоположение / Location»
    for (rowNode in rowCandidates) {
      var container: AccessibilityNodeInfo? = rowNode
      var up = 0
      while (container != null && up < 3) {
        val foundSwitch = findFirstCheckableInSubtree(container)
        if (foundSwitch != null) {
          if (com.example.location.SystemLocationController.shouldClickSwitchForTarget(foundSwitch.isChecked, desiredEnabled)) {
            if (clickNodeOrParent(foundSwitch)) return true
            if (clickNodeOrParent(container)) return true
          } else {
            return true
          }
        }
        container = container.parent
        up++
      }
    }

    // 2. Фолбэк для стандартного Android / HyperOS экрана Location, где главный переключатель — первый Switch вверху экрана
    val firstSwitch = switchCandidates.firstOrNull()
    if (firstSwitch != null) {
      if (com.example.location.SystemLocationController.shouldClickSwitchForTarget(firstSwitch.isChecked, desiredEnabled)) {
        return clickNodeOrParent(firstSwitch)
      }
      return true
    }

    // 3. Последний фолбэк — клик по самой строке главного переключателя
    val firstRow = rowCandidates.firstOrNull()
    if (firstRow != null) {
      return clickNodeOrParent(firstRow)
    }
    return false
  }

  private fun findFirstCheckableInSubtree(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    val q = ArrayDeque<AccessibilityNodeInfo>()
    q.add(root)
    var visited = 0
    while (q.isNotEmpty() && visited < 24) {
      val n = q.removeFirst()
      visited++
      val cls = n.className?.toString()?.lowercase().orEmpty()
      if ((n.isCheckable || cls.contains("switch") || cls.contains("slidingbutton")) && n.isEnabled) {
        return n
      }
      val cnt = n.childCount.coerceAtMost(10)
      for (i in 0 until cnt) {
        n.getChild(i)?.let { q.add(it) }
      }
    }
    return null
  }

  private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
    var cur: AccessibilityNodeInfo? = node
    var depth = 0
    while (cur != null && depth < 4) {
      if (cur.isClickable && cur.isEnabled) {
        if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
      }
      cur = cur.parent
      depth++
    }
    return false
  }

  fun hideLockOverlay() {
    keepScreenOnClearRunnable?.let { mainUiHandler.removeCallbacks(it) }
    keepScreenOnClearRunnable = null
    isOverlayForTotalDeviceLock = false
    currentBlockedOverlayPackage = null
    overlayView?.let {
      try {
        windowManager?.removeView(it)
      } catch (_: Exception) {}
      overlayView = null
    }
  }

  private fun bringAppToFront() {
    val intent = Intent(this, MainActivity::class.java).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
    startActivity(intent)
  }

  override fun onUnbind(intent: Intent?): Boolean {
    if (isChildDeviceRole && !ApkUpdateInstaller.isOtaInstallWindowActive()) {
      Log.e(TAG, "CRITICAL TAMPER: AccessibilityService unbound on CHILD device!")
      DeviceControlDebugger.logEventImmediate(
        action = "A11Y_ОТКЛЮЧЕНО_ТРЕВОГА",
        details = "Служба Спец. возможностей KidsGuard отключена на телефоне ребёнка — включаем немедленный защитный щит и резервные контуры",
        status = "ERROR",
        source = "CHILD"
      )
      com.example.util.SosEmergencySender.sendTamperAlert(
        context = applicationContext,
        alertType = "TAMPER_A11Y_DISABLED",
        title = "🚨 Спец. возможности KidsGuard ОТКЛЮЧЕНЫ!",
        message = "Служба Accessibility на телефоне ребёнка была выключена! Включён немедленный щит анти-обхода.",
        minIntervalMs = 5_000L
      )
      val boot = com.example.util.BootPrefs.load(applicationContext)
      val cid = activeChildId.takeIf { it > 0L } ?: boot.childId.takeIf { it > 0L } ?: 1L
      try {
        KidsGuardBackgroundService.start(applicationContext, cid, enableProjectionFgs = false)
        com.example.receiver.KidsGuardWatchdogReceiver.scheduleWatchdog(applicationContext, 10_000L)
        KidsGuardBootJobService.scheduleImmediateNetworkWake(applicationContext, 4_000L)
        KidsGuardBootJobService.scheduleExpeditedNetworkWake(applicationContext)
      } catch (_: Exception) {}
      if (isDeviceLocked || com.example.util.BootPrefs.isDeviceLocked(applicationContext)) {
        LockOverlayService.start(applicationContext)
      } else if (
        com.example.util.BootPrefs.isA11yTamperShieldEnabled(applicationContext) &&
        !com.example.util.DeviceSecurityPermissionHelper.isSettingUpPermissions &&
        !shouldBypassSettingsGuard(false, System.currentTimeMillis()) &&
        android.provider.Settings.canDrawOverlays(applicationContext)
      ) {
        LockOverlayService.showA11yTamperShield(applicationContext)
      }
    }
    return super.onUnbind(intent)
  }

  override fun onDestroy() {
    if (isChildDeviceRole && !ApkUpdateInstaller.isOtaInstallWindowActive() &&
        (isDeviceLocked || com.example.util.BootPrefs.isDeviceLocked(applicationContext))) {
      LockOverlayService.start(applicationContext)
    }
    if (isScreenPowerReceiverRegistered) {
      try {
        applicationContext.unregisterReceiver(screenAndPowerWakeReceiver)
      } catch (_: Exception) {}
      isScreenPowerReceiverRegistered = false
    }
    if (instance === this) {
      instance = null
    }
    try {
      serviceScope.cancel()
    } catch (_: Exception) {}
    hideWebFilterBanner()
    hideLockOverlay()
    super.onDestroy()
  }
}
