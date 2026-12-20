package com.example.util

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import com.example.data.cloud.CloudSyncManager
import com.example.data.cloud.DirectP2pSocketEngine
import com.example.data.local.KidsGuardDatabase
import com.example.data.model.AppControlEntity
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

private const val TAG = "DeviceUsageTracker"
private const val DAILY_LIMIT_PREFS = "kidsguard_daily_limit_prefs"
private const val KEY_LAST_RESET_DATE_ISO = "last_reset_date_iso"

object DeviceUsageTracker {
  private val _currentForegroundApp = MutableStateFlow<String>("Определение активного окна...")
  val currentForegroundApp: StateFlow<String> = _currentForegroundApp.asStateFlow()

  @Volatile
  private var lastKnownPackage: String? = null

  private val WHITELISTED_SYSTEM_PREFIXES = listOf(
    "com.aistudio.kidsguard",
    "com.example.kidsguard",
    "com.android.systemui",
    "com.android.permissioncontroller",
    "com.google.android.permissioncontroller",
    "com.android.packageinstaller",
    "com.google.android.packageinstaller",
    "com.samsung.android.packageinstaller",
    "com.miui.packageinstaller",
    "com.android.nfc",
    "com.google.android.nfc",
    "com.google.android.apps.walletnfcrel",
    "com.google.android.apps.nbu.paisa.user",
    "com.samsung.android.spay",
    "com.samsung.android.spayfw",
    "com.miui.tsmclient",
    "com.xiaomi.payment",
    "ru.nspk.mirpay"
  )

  private val NFC_PAYMENT_PACKAGES = listOf(
    "com.android.nfc",
    "com.google.android.nfc",
    "com.google.android.apps.walletnfcrel",
    "com.google.android.apps.nbu.paisa.user",
    "com.samsung.android.spay",
    "com.samsung.android.spayfw",
    "com.miui.tsmclient",
    "com.xiaomi.payment",
    "ru.nspk.mirpay"
  )

  /**
   * Возвращает true, если открыто окно бесконтактной оплаты NFC / Google Pay / Google Кошелёк / Mir Pay / Xiaomi Pay.
   * В этот момент KidsGuard НЕ делает скриншотов, НЕ обходит дерево экрана и автоматически убирает плавающие оверлеи,
   * чтобы защита PCI-DSS / Google Wallet не блокировала NFC-транзакцию на терминале.
   */
  fun isNfcOrPaymentPackage(packageName: String?, className: String? = null): Boolean {
    if (packageName.isNullOrBlank()) return false
    val lowerPkg = packageName.trim().lowercase(Locale.ROOT)
    if (NFC_PAYMENT_PACKAGES.any { lowerPkg.startsWith(it) }) return true
    if (lowerPkg.contains("walletnfcrel") || lowerPkg.contains("tapandpay") || lowerPkg == "com.android.nfc") return true
    val lowerCls = className?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (lowerPkg == "com.google.android.gms" && (
        lowerCls.contains("tapandpay") ||
        lowerCls.contains("pay") ||
        lowerCls.contains("wallet") ||
        lowerCls.contains("nfc")
      )) {
      return true
    }
    return false
  }

  /**
   * Explicit MDM Core Whitelist:
   * Ensures KidsGuard and critical Android system/UI/NFC payment packages are NEVER blocked or killed
   * when the child's daily usage limit expires.
   */
  fun isWhitelistedCoreMdmPackage(context: Context, packageName: String?): Boolean {
    if (packageName.isNullOrBlank()) return true
    if (packageName == context.packageName) return true
    val lower = packageName.lowercase(Locale.ROOT)
    if (lower == "android" || lower.contains("kidsguard")) return true
    if (WHITELISTED_SYSTEM_PREFIXES.any { lower.startsWith(it) }) return true
    if (lower.contains("systemui") || lower.contains("inputmethod") || lower.contains("keyboard") || lower.contains("latinime") || lower.contains("honeyboard")) return true
    return false
  }

  /**
   * Возвращает true для любых системных оболочек, плагинов SystemUI, лаунчеров,
   * процесса `android` («Система Android»), клавиатур, установщиков пакетов и служебных окон,
   * чтобы они никогда не засоряли историю активности и список сайтов.
   */
  fun isSystemShellOrNoiseEntry(packageName: String?, labelOrTitle: String? = null): Boolean {
    val pkg = packageName?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (pkg.isBlank()) return true
    if (!pkg.startsWith("web:")) {
      if (pkg == "android" ||
        pkg.contains("kidsguard") ||
        pkg.contains("systemui") ||
        pkg.contains("launcher") ||
        pkg == "com.miui.home" ||
        pkg == "com.mi.android.globallauncher" ||
        pkg == "com.sec.android.app.launcher" ||
        pkg == "com.google.android.apps.nexuslauncher" ||
        pkg == "com.android.settings" ||
        pkg == "com.miui.securitycenter" ||
        pkg == "com.samsung.android.lool" ||
        pkg == "com.samsung.android.app.cocktailbarservice" ||
        pkg == "com.samsung.android.app.spage" ||
        pkg.contains("packageinstaller") ||
        pkg.contains("permissioncontroller") ||
        pkg.contains("inputmethod") ||
        pkg.contains("keyboard") ||
        pkg.contains("latinime") ||
        pkg.contains("honeyboard")
      ) {
        return true
      }
    }
    val lbl = labelOrTitle?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (lbl.isNotBlank() && !pkg.startsWith("web:")) {
      val noiseLabels = listOf(
        "системная оболочка",
        "плагин пользовательского интерфейса",
        "пользовательский интерфейс системы",
        "интерфейс системы",
        "система android",
        "главный экран",
        "рабочий стол",
        "экран one ui",
        "one ui home",
        "system ui",
        "android system",
        "установщик пакетов",
        "контроллер разрешений",
        "permission controller"
      )
      if (noiseLabels.any { lbl.contains(it) }) {
        return true
      }
    }
    return false
  }

  /**
   * Очищает заголовок события окна от системных подписей ярлыков («Значок приложения», «App icon», «Кнопка» и т.д.).
   */
  fun sanitizeWindowEventTitle(rawTitle: String?, friendlyName: String): String? {
    val cleaned = rawTitle?.trim().orEmpty()
    if (cleaned.length !in 3..80) return null
    if (cleaned.equals(friendlyName, ignoreCase = true)) return null
    val lower = cleaned.lowercase(Locale.ROOT)
    val ignoredSubstrings = listOf(
      "значок приложения",
      "иконка приложения",
      "app icon",
      "системная оболочка",
      "плагин пользовательского интерфейса",
      "система android",
      "интерфейс системы",
      "главный экран",
      "рабочий стол",
      "экран one ui",
      "панель навигации",
      "строка состояния",
      "уведомление"
    )
    if (ignoredSubstrings.any { lower.contains(it) }) return null
    return cleaned
  }

  /**
   * Returns today's calendar date in ISO format (e.g. "2025-05-29") based on device clock.
   */
  fun currentDateIso(): String {
    return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
  }

  /**
   * Returns the exact epoch milliseconds of 00:00:00.000 (midnight) for the current day.
   */
  fun getStartOfTodayMidnightMillis(): Long {
    return Calendar.getInstance().apply {
      set(Calendar.HOUR_OF_DAY, 0)
      set(Calendar.MINUTE, 0)
      set(Calendar.SECOND, 0)
      set(Calendar.MILLISECOND, 0)
    }.timeInMillis
  }

  /**
   * Resets accumulated daily usage time (`usedScreenTimeMinutes` and `usedMinutesToday`)
   * to zero at 00:00 (midnight) when a new calendar day starts.
   * Prevents yesterday's and previous days' usage from accumulating into today's statistics.
   */
  suspend fun ensureDailyMidnightReset(context: Context, childId: Long = 0L): Boolean {
    val todayIso = currentDateIso()
    val prefs = context.applicationContext.getSharedPreferences(DAILY_LIMIT_PREFS, Context.MODE_PRIVATE)
    val lastResetDate = prefs.getString(KEY_LAST_RESET_DATE_ISO, null)
    val bootDate = BootPrefs.getUsageDateIso(context.applicationContext)

    if (lastResetDate != todayIso || bootDate != todayIso) {
      val db = KidsGuardDatabase.getDatabase(context.applicationContext)
      val dao = db.kidsGuardDao()
      if (childId > 0L) {
        dao.resetChildUsedScreenTimeToday(childId)
        dao.resetAllAppsUsedMinutesToday(childId)
      }
      dao.resetAllChildrenUsedScreenTimeToday()
      dao.resetAllAppsUsedMinutesTodayGlobal()
      prefs.edit().putString(KEY_LAST_RESET_DATE_ISO, todayIso).apply()
      BootPrefs.clearDailyUsageForNewDay(context.applicationContext, todayIso)
      Log.d(TAG, "Midnight 00:00 reset executed for date $todayIso (childId=$childId)")
      return true
    }
    return false
  }

  internal const val MAX_OPEN_SESSION_CAP_MS = 4L * 3600_000L

  internal fun computeMonotonicTodayMinutes(
    usageEventsMinutes: Int,
    roomMinutes: Int,
    bootPrefsMinutes: Int
  ): Int {
    return maxOf(
      usageEventsMinutes.coerceAtLeast(0),
      roomMinutes.coerceAtLeast(0),
      bootPrefsMinutes.coerceAtLeast(0)
    )
  }

  fun setForegroundApp(name: String, packageName: String? = null) {
    if (name.isNotBlank()) {
      _currentForegroundApp.value = name
    }
    if (!packageName.isNullOrBlank()) {
      lastKnownPackage = packageName
    }
  }

  /**
   * Resolves the real currently active app on the child's phone using both
   * AccessibilityService window state and UsageStatsManager events.
   */
  fun resolveCurrentForegroundApp(context: Context): String {
    try {
      val pm = context.packageManager
      val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
      val homePkg = pm.resolveActivity(homeIntent, 0)?.activityInfo?.packageName

      // 1. Query UsageStatsManager for the latest foreground event in the last 10 minutes
      val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
      if (usm != null) {
        val endTime = System.currentTimeMillis()
        val startTime = endTime - 10 * 60 * 1000L
        val usageEvents = usm.queryEvents(startTime, endTime)
        val event = UsageEvents.Event()
        var latestPkg: String? = null
        var latestTimestamp = 0L

        while (usageEvents != null && usageEvents.hasNextEvent()) {
          usageEvents.getNextEvent(event)
          if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
              event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
            val pkg = event.packageName
            if (!pkg.isNullOrBlank() &&
                pkg != context.packageName &&
                !pkg.startsWith("com.android.systemui")) {
              if (event.timeStamp >= latestTimestamp) {
                latestTimestamp = event.timeStamp
                latestPkg = pkg
              }
            }
          }
        }

        if (!latestPkg.isNullOrBlank()) {
          lastKnownPackage = latestPkg
          val label = getFriendlyAppLabel(context, latestPkg, homePkg)
          _currentForegroundApp.value = label
          return label
        }

        // Fallback to most recently used package from queryUsageStats
        val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, endTime - 3600_000L, endTime)
        val recentStat = stats
          ?.filter {
            it.packageName != context.packageName &&
            !it.packageName.startsWith("com.android.systemui") &&
            it.lastTimeUsed > 0
          }
          ?.maxByOrNull { it.lastTimeUsed }

        if (recentStat != null) {
          lastKnownPackage = recentStat.packageName
          val label = getFriendlyAppLabel(context, recentStat.packageName, homePkg)
          _currentForegroundApp.value = label
          return label
        }
      }

      // 2. Check lastKnownPackage from AccessibilityService
      val a11yPkg = lastKnownPackage
      if (!a11yPkg.isNullOrBlank()) {
        val label = getFriendlyAppLabel(context, a11yPkg, homePkg)
        _currentForegroundApp.value = label
        return label
      }
    } catch (e: Exception) {
      Log.e(TAG, "resolveCurrentForegroundApp error: ${e.message}")
    }

    val current = _currentForegroundApp.value
    return if (current.isBlank() || current == "Определение активного окна...") {
      "Главный экран Android"
    } else {
      current
    }
  }

  /**
   * Returns the raw packageName of the currently active foreground app on the Child device.
   */
  fun resolveCurrentForegroundPackage(context: Context): String? {
    try {
      val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
      if (usm != null) {
        val endTime = System.currentTimeMillis()
        val startTime = endTime - 10 * 60 * 1000L
        val usageEvents = usm.queryEvents(startTime, endTime)
        val event = UsageEvents.Event()
        var latestPkg: String? = null
        var latestTimestamp = 0L

        while (usageEvents != null && usageEvents.hasNextEvent()) {
          usageEvents.getNextEvent(event)
          if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
              event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
            val pkg = event.packageName
            if (!pkg.isNullOrBlank() &&
                pkg != context.packageName &&
                !pkg.startsWith("com.android.systemui")) {
              if (event.timeStamp >= latestTimestamp) {
                latestTimestamp = event.timeStamp
                latestPkg = pkg
              }
            }
          }
        }
        if (!latestPkg.isNullOrBlank()) {
          lastKnownPackage = latestPkg
          return latestPkg
        }
      }
    } catch (_: Exception) {}
    return lastKnownPackage
  }

  private val labelCache = java.util.concurrent.ConcurrentHashMap<String, String>()

  fun getFriendlyAppLabel(context: Context, packageName: String, homePkg: String? = null): String {
    if (packageName == homePkg || packageName.contains("launcher", ignoreCase = true)) {
      return "Главный экран (Лаунчер)"
    }
    labelCache[packageName]?.let { return it }
    val resolved = try {
      val pm = context.packageManager
      val ai = pm.getApplicationInfo(packageName, 0)
      val label = pm.getApplicationLabel(ai).toString()
      if (label.isNotBlank()) label else packageName
    } catch (_: Exception) {
      packageName.substringAfterLast('.').replaceFirstChar { it.uppercase() }
    }
    labelCache[packageName] = resolved
    return resolved
  }

  fun isInteractive(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    return pm?.isInteractive ?: true
  }

  suspend fun recordAppSessionTime(context: Context, childId: Long, packageName: String, minutesToAdd: Int) {
    if (minutesToAdd <= 0 || childId <= 0) return
    withContext(Dispatchers.IO) {
      try {
        ensureDailyMidnightReset(context, childId)
        if (isWhitelistedCoreMdmPackage(context, packageName)) return@withContext

        // Если выдано системное разрешение UsageStatsManager — используем точный расчёт из UsageEvents с 00:00,
        // чтобы исключить двойное суммирование (recordAppSessionTime + syncRealUsageStats)!
        if (DeviceSecurityPermissionHelper.hasUsageStatsPermission(context)) {
          syncRealUsageStats(context, childId, force = false)
          return@withContext
        }

        val database = KidsGuardDatabase.getDatabase(context)
        val dao = database.kidsGuardDao()
        // CRITICAL (Phase 4B): Never insert or mutate local apps on the Parent's phone!
        val cfg = dao.getFamilyConfigOnce()
        if (cfg?.selectedRole != "CHILD") return@withContext
        val cloudSync = CloudSyncManager(context)
        val bootBlocked = BootPrefs.getBlockedPackages(context)

        // 1. Update or insert app entity
        val app = dao.getAppByPackageOnce(childId, packageName)
        if (app != null) {
          val newUsage = app.usedMinutesToday + minutesToAdd
          dao.updateApp(app.copy(usedMinutesToday = newUsage))
        } else {
          val friendlyName = getFriendlyAppLabel(context, packageName)
          val newApp = AppControlEntity(
            childId = childId,
            packageName = packageName,
            appName = friendlyName,
            iconType = "generic",
            category = "Приложения",
            dailyLimitMinutes = BootPrefs.getAppLimitsMap(context)[packageName.trim().lowercase()] ?: 0,
            usedMinutesToday = minutesToAdd,
            isBlocked = bootBlocked.contains(packageName.trim().lowercase())
          )
          dao.insertApp(newApp)
        }

        // 2. Increment child's screen time strictly for today and mirror to BootPrefs for offline resilience
        val todayIso = currentDateIso()
        val persistedAppMins = BootPrefs.getAppUsedMinutesTodayMap(context, todayIso)[packageName.trim().lowercase()] ?: 0
        val appRowNow = dao.getAppByPackageOnce(childId, packageName)
        val mergedAppMins = computeMonotonicTodayMinutes(
          usageEventsMinutes = 0,
          roomMinutes = appRowNow?.usedMinutesToday ?: minutesToAdd,
          bootPrefsMinutes = persistedAppMins + minutesToAdd
        )
        BootPrefs.mergeAppUsedMinutesToday(context, todayIso, packageName, mergedAppMins)

        val child = dao.getChildByIdOnce(childId)
        if (child != null) {
          val persistedScreenMins = BootPrefs.getDailyScreenUsedMinutesToday(context, todayIso)
          val updatedMinutes = computeMonotonicTodayMinutes(
            usageEventsMinutes = 0,
            roomMinutes = child.usedScreenTimeMinutes + minutesToAdd,
            bootPrefsMinutes = persistedScreenMins + minutesToAdd
          )
          val updatedChild = child.copy(usedScreenTimeMinutes = updatedMinutes)
          dao.updateChild(updatedChild)
          BootPrefs.saveDailyScreenUsedMinutesToday(context, todayIso, updatedMinutes)
          // Battery-saving gate: only push real-time packets when Parent is actively connected
          if (DirectP2pSocketEngine.isParentActivelyConnected()) {
            cloudSync.upsertChildProfile(updatedChild)
          }
          Log.d(TAG, "Screen time updated: +$minutesToAdd min. Total for child ${child.name}: $updatedMinutes min")
        }
      } catch (e: Exception) {
        Log.e(TAG, "Error recording app usage: ${e.message}")
      }
    }
  }

  suspend fun recordScreenOnTime(context: Context, childId: Long, minutesToAdd: Int) {
    if (minutesToAdd <= 0 || childId <= 0) return
    withContext(Dispatchers.IO) {
      try {
        ensureDailyMidnightReset(context, childId)
        if (DeviceSecurityPermissionHelper.hasUsageStatsPermission(context)) {
          syncRealUsageStats(context, childId, force = false)
          return@withContext
        }
        val database = KidsGuardDatabase.getDatabase(context)
        val dao = database.kidsGuardDao()
        val cfg = dao.getFamilyConfigOnce()
        if (cfg?.selectedRole != "CHILD") return@withContext
        val cloudSync = CloudSyncManager(context)
        val todayIso = currentDateIso()

        val child = dao.getChildByIdOnce(childId)
        if (child != null) {
          val persistedScreenMins = BootPrefs.getDailyScreenUsedMinutesToday(context, todayIso)
          val updatedMinutes = computeMonotonicTodayMinutes(
            usageEventsMinutes = 0,
            roomMinutes = child.usedScreenTimeMinutes + minutesToAdd,
            bootPrefsMinutes = persistedScreenMins + minutesToAdd
          )
          val updated = child.copy(usedScreenTimeMinutes = updatedMinutes)
          dao.updateChild(updated)
          BootPrefs.saveDailyScreenUsedMinutesToday(context, todayIso, updatedMinutes)
          if (DirectP2pSocketEngine.isParentActivelyConnected()) {
            cloudSync.upsertChildProfile(updated)
          }
          Log.d(TAG, "Screen-On minute recorded: Total ${updated.usedScreenTimeMinutes} min")
        }
      } catch (e: Exception) {
        Log.e(TAG, "recordScreenOnTime error: ${e.message}")
      }
    }
  }

  private fun isSystemOrLauncherPackage(pkg: String, currentPkg: String, homePkg: String?): Boolean {
    if (pkg.isBlank()) return true
    if (pkg == currentPkg || pkg == homePkg) return true
    return isSystemShellOrNoiseEntry(pkg)
  }

  @Volatile
  private var lastUsageStatsSyncMs: Long = 0L

  @Volatile
  private var cachedHomePkg: String? = null

  @Volatile
  private var lastLoggedUsageSessionEndMs: Long = 0L

  @Volatile
  private var lastAppsCloudUploadMs: Long = 0L

  suspend fun syncRealUsageStats(context: Context, childId: Long, force: Boolean = false) {
    if (childId <= 0) return
    val now = System.currentTimeMillis()
    if (!force && (now - lastUsageStatsSyncMs) < 45_000L) return
    lastUsageStatsSyncMs = now
    withContext(Dispatchers.IO) {
      try {
        ensureDailyMidnightReset(context, childId)
        val database = KidsGuardDatabase.getDatabase(context)
        val dao = database.kidsGuardDao()
        // CRITICAL (Phase 4B): Never scan local UsageStatsManager or insert local apps on the Parent's phone!
        val cfg = dao.getFamilyConfigOnce()
        val bootCfg = BootPrefs.load(context)
        if (cfg?.selectedRole != "CHILD" && bootCfg.permanentHardwareRole != "CHILD") return@withContext
        if (bootCfg.permanentHardwareRole == "PARENT") return@withContext

        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return@withContext
        val homePkg = cachedHomePkg ?: try {
          val pm = context.packageManager
          val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
          pm.resolveActivity(homeIntent, 0)?.activityInfo?.packageName?.also { cachedHomePkg = it }
        } catch (_: Exception) {
          null
        }
        val currentPkg = context.packageName

        val startTime = getStartOfTodayMidnightMillis()
        val endTime = System.currentTimeMillis()

        // Compute exact foreground time AND discrete app sessions strictly from today's UsageEvents (since 00:00).
        // Works 100% autonomously even if Xiaomi/MIUI disabled AccessibilityService!
        val fgDurationMsByPkg = mutableMapOf<String, Long>()
        val activeStartByPkg = mutableMapOf<String, Long>()
        val completedSessions = mutableListOf<Triple<String, Long, Int>>() // (pkg, sessionEndTs, durationSec)
        val usageEvents = usm.queryEvents(startTime, endTime)
        val event = UsageEvents.Event()

        while (usageEvents != null && usageEvents.hasNextEvent()) {
          usageEvents.getNextEvent(event)
          val pkg = event.packageName ?: continue
          if (isSystemOrLauncherPackage(pkg, currentPkg, homePkg) || isWhitelistedCoreMdmPackage(context, pkg)) continue
          val eventTs = event.timeStamp.coerceIn(startTime, endTime)

          when (event.eventType) {
            UsageEvents.Event.ACTIVITY_RESUMED,
            UsageEvents.Event.MOVE_TO_FOREGROUND -> {
              activeStartByPkg[pkg] = eventTs
            }
            UsageEvents.Event.ACTIVITY_PAUSED,
            UsageEvents.Event.MOVE_TO_BACKGROUND,
            UsageEvents.Event.ACTIVITY_STOPPED -> {
              val resumeTs = activeStartByPkg.remove(pkg)
              if (resumeTs != null && eventTs > resumeTs) {
                val delta = (eventTs - resumeTs).coerceAtMost(2 * 3600_000L)
                fgDurationMsByPkg[pkg] = (fgDurationMsByPkg[pkg] ?: 0L) + delta
                val sec = (delta / 1000L).toInt()
                if (sec >= 15) {
                  completedSessions.add(Triple(pkg, eventTs, sec))
                }
              }
            }
          }
        }
        // Если приложение открыто прямо сейчас на экране — учитываем текущую незавершённую сессию до текущего момента
        // (Pro 26: порог увеличен с 30 мин до 4 часов, чтобы непрерывная игра/видео на 45–120 мин честно достигала лимита!)
        if (isInteractive(context)) {
          val curFgPkg = lastKnownPackage?.takeIf { it.isNotBlank() && activeStartByPkg.containsKey(it) }
            ?: activeStartByPkg.maxByOrNull { it.value }?.key
          if (!curFgPkg.isNullOrBlank()) {
            val openResumeTs = activeStartByPkg.remove(curFgPkg)
            if (openResumeTs != null && endTime > openResumeTs) {
              val delta = (endTime - openResumeTs).coerceAtMost(MAX_OPEN_SESSION_CAP_MS)
              fgDurationMsByPkg[curFgPkg] = (fgDurationMsByPkg[curFgPkg] ?: 0L) + delta
              val sec = (delta / 1000L).toInt()
              if (sec >= 20) {
                completedSessions.add(Triple(curFgPkg, endTime, sec))
              }
            }
          }
        }

        // Автономно записываем новые сессии в оффлайн-хронологию активности (работает БЕЗ Accessibility!)
        val prevCutoff = lastLoggedUsageSessionEndMs.coerceAtLeast(startTime)
        var maxSessionEndSeen = prevCutoff
        var recordedNewSessionsCount = 0
        for ((pkg, sessEndTs, durSec) in completedSessions) {
          if (sessEndTs <= prevCutoff && !force) continue
          val friendly = getFriendlyAppLabel(context, pkg, homePkg)
          com.example.data.cloud.OfflineStoreAndForwardManager.recordChildActivityOffline(
            context = context,
            childId = childId,
            packageName = pkg,
            appName = friendly,
            windowTitle = "",
            durationSeconds = durSec,
            deviceType = "PHONE",
            eventTimestampMs = sessEndTs
          )
          if (sessEndTs > maxSessionEndSeen) maxSessionEndSeen = sessEndTs
          recordedNewSessionsCount++
        }
        if (maxSessionEndSeen > lastLoggedUsageSessionEndMs) {
          lastLoggedUsageSessionEndMs = maxSessionEndSeen
        }

        val todayIso = currentDateIso()
        val cloudSync = CloudSyncManager(context)
        val existingApps = dao.getAppsForChildOnce(childId)
        val bootBlocked = BootPrefs.getBlockedPackages(context)
        val bootLimits = BootPrefs.getAppLimitsMap(context)
        val bootUsedToday = BootPrefs.getAppUsedMinutesTodayMap(context, todayIso)
        val updatedBootUsedMap = bootUsedToday.toMutableMap()
        var totalScreenMinutes = 0
        var anyAppChanged = false

        val visitedPackages = mutableSetOf<String>()
        for (app in existingApps) {
          visitedPackages.add(app.packageName)
          val pkgKey = app.packageName.trim().lowercase()
          val isIgnoredPkg = isSystemOrLauncherPackage(app.packageName, currentPkg, homePkg) ||
            isWhitelistedCoreMdmPackage(context, app.packageName)
          val ms = if (isIgnoredPkg) 0L else (fgDurationMsByPkg[app.packageName] ?: 0L)
          val usageMinutes = (ms / 60_000L).toInt()
          // Pro 26: Монотонная защита за сегодня — никогда не сбрасываем накопленные минуты в 0 при сбое UsageEvents или рестарте!
          val minutes = if (isIgnoredPkg) 0 else computeMonotonicTodayMinutes(
            usageEventsMinutes = usageMinutes,
            roomMinutes = app.usedMinutesToday,
            bootPrefsMinutes = bootUsedToday[pkgKey] ?: 0
          )
          if (minutes > 0) {
            updatedBootUsedMap[pkgKey] = minutes
          }
          totalScreenMinutes += minutes
          val preservedBlocked = app.isBlocked || bootBlocked.contains(pkgKey)
          val preservedLimit = if (app.dailyLimitMinutes > 0) app.dailyLimitMinutes else (bootLimits[pkgKey] ?: 0)
          if (app.usedMinutesToday != minutes || app.isBlocked != preservedBlocked || app.dailyLimitMinutes != preservedLimit) {
            anyAppChanged = true
            dao.updateApp(
              app.copy(
                usedMinutesToday = minutes,
                isBlocked = preservedBlocked,
                dailyLimitMinutes = preservedLimit
              )
            )
          }
        }

        for ((pkg, ms) in fgDurationMsByPkg) {
          if (pkg in visitedPackages) continue
          val pkgKey = pkg.trim().lowercase()
          val usageMinutes = (ms / 60_000L).toInt()
          val minutes = computeMonotonicTodayMinutes(
            usageEventsMinutes = usageMinutes,
            roomMinutes = 0,
            bootPrefsMinutes = bootUsedToday[pkgKey] ?: 0
          )
          if (minutes > 0 || ms >= 20_000L) {
            if (minutes > 0) updatedBootUsedMap[pkgKey] = minutes
            totalScreenMinutes += minutes
            anyAppChanged = true
            val friendlyName = getFriendlyAppLabel(context, pkg, homePkg)
            dao.insertApp(
              AppControlEntity(
                childId = childId,
                packageName = pkg,
                appName = friendlyName,
                iconType = "generic",
                category = "Приложения",
                dailyLimitMinutes = bootLimits[pkgKey] ?: 0,
                usedMinutesToday = minutes,
                isBlocked = bootBlocked.contains(pkgKey)
              )
            )
          }
        }

        BootPrefs.saveAppUsedMinutesTodayMap(context, todayIso, updatedBootUsedMap)

        val child = dao.getChildByIdOnce(childId)
        val persistedScreenUsed = BootPrefs.getDailyScreenUsedMinutesToday(context, todayIso)
        val mergedScreenTotal = computeMonotonicTodayMinutes(
          usageEventsMinutes = totalScreenMinutes,
          roomMinutes = child?.usedScreenTimeMinutes ?: 0,
          bootPrefsMinutes = persistedScreenUsed
        )
        BootPrefs.saveDailyScreenUsedMinutesToday(context, todayIso, mergedScreenTotal)
        var profileChanged = false
        if (child != null && child.usedScreenTimeMinutes != mergedScreenTotal) {
          val updated = child.copy(usedScreenTimeMinutes = mergedScreenTotal)
          dao.updateChild(updated)
          cloudSync.upsertChildProfile(updated)
          profileChanged = true
        }

        // Выгружаем обновлённую статистику приложений и буфер хронологии на облачный брокер (retained),
        // чтобы родитель увидел ВСЮ активность даже если он открыл приложение позже или Accessibility был сброшен!
        val shouldUploadApps = anyAppChanged || profileChanged || force ||
          (recordedNewSessionsCount > 0 && (now - lastAppsCloudUploadMs) >= 120_000L)
        if (shouldUploadApps && (now - lastAppsCloudUploadMs) >= 30_000L || force) {
          lastAppsCloudUploadMs = now
          val freshApps = dao.getAppsForChildOnce(childId)
          if (freshApps.isNotEmpty()) {
            cloudSync.uploadChildApps(childId, freshApps)
          }
          com.example.data.cloud.OfflineStoreAndForwardManager.flushUnsyncedHistoryToParent(context, childId)
        }
        Log.d(TAG, "Synced exact real usage stats since midnight. Total: $totalScreenMinutes mins, newSessions=$recordedNewSessionsCount")
      } catch (e: Exception) {
        Log.e(TAG, "syncRealUsageStats error: ${e.message}")
      }
    }
  }
}
