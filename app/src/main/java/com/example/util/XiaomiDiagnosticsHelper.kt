package com.example.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import com.example.service.KidsGuardAccessibilityService

/**
 * Сборщик системной диагностики Xiaomi MIUI / HyperOS и причин остановки процесса (Android 11+ ApplicationExitInfo).
 * Позволяет родителю точно видеть, почему телефон ребёнка уходил в сон или пропадал со связи,
 * без физического доступа к телефону ребёнка.
 */
object XiaomiDiagnosticsHelper {
  private const val PREFS_NAME = "kidsguard_xiaomi_diag"
  private const val KEY_LAST_REPORTED_EXIT_TS = "last_reported_exit_ts"
  private const val KEY_LAST_LOGGED_DEBUGGER_EXIT_TS = "last_logged_debugger_exit_ts"
  private const val KEY_LAST_CRASH_TS = "last_uncaught_crash_ts"
  private const val KEY_LAST_CRASH_SUMMARY = "last_uncaught_crash_summary"
  private const val KEY_LAST_CRASH_DETAIL = "last_uncaught_crash_detail"

  data class PersistedCrashRecord(
    val timestampMs: Long,
    val summary: String,
    val detail: String = ""
  )

  data class DeviceHealthSnapshot(
    val isXiaomi: Boolean = false,
    val batteryOptIgnored: Boolean = true,
    val powerSaveMode: Boolean = false,
    val backgroundRestricted: Boolean = false,
    val a11yEnabled: Boolean = false,
    val networkType: String = "NONE",
    val lastExitReasonCode: Int = 0,
    val lastExitReasonText: String = "Работает стабильно без сбоев",
    val lastExitAtMs: Long = 0L,
    val lastSeenServerMs: Long = 0L,
    val pulseSource: String = "CLOUD",
    val deviceState: String = "ACTIVE",
    val screenOn: Boolean = true,
    val batteryPct: Int = -1,
    val isCharging: Boolean = false
  )

  /**
   * Pro 42: Если ребёнок сейчас уверенно на связи, а последний зафиксированный сбой процесса
   * произошёл более 60 минут назад — не подсвечиваем карточку пугающим красным цветом как «активную аварию»,
   * а спокойно отображаем его как архивное событие (предупреждения по батарее/A11y при этом сохраняются).
   */
  fun isHistoricalExitStaleWhenOnline(
    lastExitReasonCode: Int,
    lastExitAtMs: Long,
    isChildOnlineNow: Boolean,
    nowMs: Long = System.currentTimeMillis(),
    staleAfterMs: Long = 60L * 60_000L
  ): Boolean {
    if (!isChildOnlineNow) return false
    if (lastExitReasonCode == 0 || lastExitReasonCode == 10) return false
    if (lastExitAtMs <= 0L) return false
    return (nowMs - lastExitAtMs) >= staleAfterMs
  }

  fun collect(context: Context): DeviceHealthSnapshot {
    val appCtx = context.applicationContext
    val isXiaomi = try {
      DeviceSecurityPermissionHelper.isXiaomiDevice()
    } catch (_: Exception) {
      false
    }

    val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val batteryOptIgnored = try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        pm?.isIgnoringBatteryOptimizations(appCtx.packageName) == true
      } else true
    } catch (_: Exception) {
      true
    }
    val powerSaveMode = try {
      pm?.isPowerSaveMode == true
    } catch (_: Exception) {
      false
    }

    val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val backgroundRestricted = try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        am?.isBackgroundRestricted == true
      } else false
    } catch (_: Exception) {
      false
    }

    val nowDiagMs = System.currentTimeMillis()
    val a11yLive = KidsGuardAccessibilityService.instance != null
    val a11ySetting = try {
      DeviceSecurityPermissionHelper.isAccessibilityServiceInSecureSettings(appCtx)
    } catch (_: Exception) {
      false
    }
    val userUnlockedNow = try {
      DeviceSecurityPermissionHelper.isUserUnlockedNow(appCtx)
    } catch (_: Exception) {
      true
    }
    val msSinceUnlock = try {
      DeviceSecurityPermissionHelper.markAndGetMsSinceFirstUnlock(appCtx, nowDiagMs)
    } catch (_: Exception) {
      0L
    }
    val (a11yEnabled, _) = DeviceSecurityPermissionHelper.resolveA11yPermissionStatus(
      a11yLive = a11yLive,
      a11ySettingInSecure = a11ySetting,
      isUserUnlocked = userUnlockedNow,
      msSinceFirstUnlock = msSinceUnlock,
      processUptimeMs = DeviceSecurityPermissionHelper.getProcessUptimeMs(nowDiagMs)
    )
    val netType = detectNetworkType(appCtx)
    val screenOn = try {
      DeviceUsageTracker.isInteractive(appCtx)
    } catch (_: Exception) {
      true
    }
    val batt = try {
      DeviceBatteryUtil.getAccurateBatteryPercentage(appCtx)
    } catch (_: Exception) {
      -1
    }
    val charging = try {
      AppEnergyMeter.isCharging(appCtx)
    } catch (_: Exception) {
      false
    }

    val (exitCode, exitText, exitTs) = readLatestProcessExitInfo(appCtx, am, isXiaomi)
    val deviceState = when {
      screenOn -> "ACTIVE"
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && pm?.isDeviceIdleMode == true -> "DOZE"
      else -> "SLEEPING"
    }

    return DeviceHealthSnapshot(
      isXiaomi = isXiaomi,
      batteryOptIgnored = batteryOptIgnored,
      powerSaveMode = powerSaveMode,
      backgroundRestricted = backgroundRestricted,
      a11yEnabled = a11yEnabled,
      networkType = netType,
      lastExitReasonCode = exitCode,
      lastExitReasonText = exitText.take(235),
      lastExitAtMs = exitTs,
      deviceState = deviceState,
      screenOn = screenOn,
      batteryPct = batt.coerceIn(-1, 100),
      isCharging = charging
    )
  }

  fun detectNetworkType(context: Context): String {
    return try {
      val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: return "NONE"
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        val active = cm.activeNetwork ?: return "NONE"
        val caps = cm.getNetworkCapabilities(active) ?: return "NONE"
        when {
          caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
          caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
          caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "WIFI"
          else -> "NONE"
        }
      } else {
        @Suppress("DEPRECATION")
        val info = cm.activeNetworkInfo
        if (info != null && info.isConnected) {
          @Suppress("DEPRECATION")
          if (info.type == ConnectivityManager.TYPE_WIFI) "WIFI" else "CELLULAR"
        } else {
          "NONE"
        }
      }
    } catch (_: Exception) {
      "NONE"
    }
  }

  private fun readLatestProcessExitInfo(
    context: Context,
    am: ActivityManager?,
    isXiaomi: Boolean
  ): Triple<Int, String, Long> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || am == null) {
      return Triple(0, "Работает стабильно (Android < 11)", 0L)
    }
    return try {
      val reasons = am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
      if (reasons.isNullOrEmpty()) {
        return Triple(0, "Работает стабильно без сбоев", 0L)
      }
      // Ищем самую свежую значимую остановку (пропускаем обычный апдейт, если до него был сбой)
      val latest = reasons.first()
      val code = latest.reason
      val desc = latest.description?.trim().orEmpty()
      val baseHuman = translateExitReasonRu(code, desc, isXiaomi)
      val exitTs = latest.timestamp.coerceAtLeast(0L)
      val persistedCrash = loadPersistedCrashRecord(context)
      val traceSummary = if (
        code == ApplicationExitInfo.REASON_CRASH ||
        code == ApplicationExitInfo.REASON_CRASH_NATIVE ||
        code == ApplicationExitInfo.REASON_ANR
      ) {
        readTraceSummaryFromExitInfo(latest)
      } else {
        null
      }
      val enriched = enrichExitReasonWithCrashDetails(
        reasonCode = code,
        baseHumanRu = baseHuman,
        exitTsMs = exitTs,
        persistedCrash = persistedCrash,
        traceSummary = traceSummary
      )
      Triple(code, enriched, exitTs)
    } catch (_: Exception) {
      Triple(0, "Работает стабильно", 0L)
    }
  }

  private fun readTraceSummaryFromExitInfo(exitInfo: ApplicationExitInfo): String? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
    return try {
      exitInfo.traceInputStream?.use { stream ->
        val out = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(4096)
        var total = 0
        while (total < 32_768) {
          val n = stream.read(chunk, 0, minOf(chunk.size, 32_768 - total))
          if (n <= 0) break
          out.write(chunk, 0, n)
          total += n
        }
        if (total > 0) {
          extractCrashSummaryFromExitBytes(exitInfo.reason, out.toByteArray())
        } else {
          null
        }
      }
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Pro 34: Android 12–16 для `REASON_CRASH_NATIVE` (exit=5) отдаёт `traceInputStream`
   * в бинарном формате Protobuf (Tombstone), а не обычным текстом UTF-8.
   * Определяем бинарный поток и извлекаем только чистые читаемые поля (сигнал, abort, `.so`),
   * полностью исключая вывод «кракозябр» и управляющих байт в журнал и интерфейс!
   */
  internal fun extractCrashSummaryFromExitBytes(reasonCode: Int, rawBytes: ByteArray): String? {
    if (rawBytes.isEmpty()) return null
    var nonTextCount = 0
    val sampleLen = minOf(rawBytes.size, 512)
    for (i in 0 until sampleLen) {
      val b = rawBytes[i].toInt() and 0xFF
      val isControl = b < 0x20 && b != 0x09 && b != 0x0A && b != 0x0D
      if (isControl || b == 0x7F) nonTextCount++
    }
    val looksBinary = nonTextCount >= 4 || reasonCode == 5 /* REASON_CRASH_NATIVE */
    if (!looksBinary) {
      return extractCrashSummaryFromTraceText(String(rawBytes, Charsets.UTF_8))
    }

    // Извлекаем все чистые печатные ASCII-токены из бинарного Protobuf Tombstone
    val printableRuns = ArrayList<String>(64)
    val sb = StringBuilder()
    for (byte in rawBytes) {
      val c = byte.toInt() and 0xFF
      if (c in 0x20..0x7E) {
        sb.append(c.toChar())
      } else {
        if (sb.length >= 3) {
          printableRuns.add(sb.toString().trim())
        }
        sb.setLength(0)
      }
    }
    if (sb.length >= 3) printableRuns.add(sb.toString().trim())

    val signalRegex = Regex("""\b(SIGSEGV|SIGABRT|SIGBUS|SIGILL|SIGFPE|SIGTRAP|SIGSYS|SIGKILL)\b""")
    val signalName = printableRuns.firstNotNullOfOrNull { run ->
      signalRegex.find(run)?.groupValues?.getOrNull(1)
    }
    val sigCodeRegex = Regex("""\b(SEGV_MAPERR|SEGV_ACCERR|SI_TKILL|SI_QUEUE|BUS_ADRALN|BUS_ADRERR|ILL_ILLOPC|FPE_INTDIV)\b""")
    val sigCode = printableRuns.firstNotNullOfOrNull { run ->
      sigCodeRegex.find(run)?.groupValues?.getOrNull(1)
    }
    val abortMsg = printableRuns.firstOrNull { run ->
      run.length in 6..180 &&
        !run.contains("release-keys") &&
        !run.startsWith("u:r:") &&
        (
          run.contains("Abort message", ignoreCase = true) ||
            run.contains("Check failed", ignoreCase = true) ||
            run.contains("FORTIFY:", ignoreCase = true) ||
            run.contains("JNI DETECTED", ignoreCase = true) ||
            run.contains("Scudo ERROR", ignoreCase = true) ||
            run.contains("OutOfMemory", ignoreCase = true) ||
            run.contains("Fatal signal", ignoreCase = true)
          )
    }?.replace(Regex("\\s+"), " ")?.take(95)

    val soRegex = Regex("""([A-Za-z0-9_.-]+\.so)\b""")
    val allLibs = printableRuns.flatMap { run ->
      soRegex.findAll(run).map { it.groupValues[1] }.toList()
    }.distinct()
    val preferredLib = allLibs.firstOrNull { lib ->
      lib != "libc.so" && lib != "libc++.so" && lib != "libdl.so" && !lib.startsWith("ld-android")
    } ?: allLibs.firstOrNull()

    if (signalName == null && abortMsg == null && preferredLib == null) {
      return null
    }
    return buildString {
      append("Нативный сбой")
      if (signalName != null) {
        append(" ").append(signalName)
        if (sigCode != null) append(" (").append(sigCode).append(")")
      }
      if (preferredLib != null) {
        append(" @ ").append(preferredLib)
      }
      if (abortMsg != null) {
        append(" • ").append(abortMsg)
      }
    }.take(210)
  }

  internal fun formatUncaughtCrashSummary(
    throwableClass: String,
    message: String?,
    topAppFrame: String?,
    threadName: String?
  ): String {
    val cleanClass = throwableClass.substringAfterLast('.').ifBlank { "Exception" }
    val cleanMsg = message.orEmpty()
      .replace('\n', ' ')
      .replace('\r', ' ')
      .replace(Regex("\\s+"), " ")
      .trim()
      .take(90)
    val cleanFrame = topAppFrame.orEmpty().trim().take(70)
    val cleanThread = threadName.orEmpty().trim().take(24)
    return buildString {
      append("Сбой: ").append(cleanClass)
      if (cleanMsg.isNotBlank()) {
        append(" (").append(cleanMsg).append(")")
      }
      if (cleanFrame.isNotBlank()) {
        append(" @ ").append(cleanFrame)
      }
      if (cleanThread.isNotBlank() && cleanThread != "main") {
        append(" [").append(cleanThread).append("]")
      }
    }.take(235)
  }

  internal fun extractCrashSummaryFromTraceText(traceText: String?): String? {
    if (traceText.isNullOrBlank()) return null
    val lines = traceText.lineSequence()
      .map { it.trim() }
      .filter { line ->
        line.isNotBlank() &&
          line.none { ch -> (ch.code < 0x20 && ch != '\t') || ch == '\uFFFD' }
      }
      .take(60)
      .toList()
    if (lines.isEmpty()) return null
    val exLine = lines.firstOrNull { line ->
      line.contains("Exception") || line.contains("Error") || line.startsWith("Fatal signal")
    }
    val appFrameLine = lines.firstOrNull { line ->
      line.contains("com.example.") && (line.startsWith("at ") || line.contains(".kt:") || line.contains(".java:"))
    }?.removePrefix("at ")?.substringAfter("com.example.")
    if (exLine == null && appFrameLine == null) return null
    return buildString {
      if (exLine != null) append(exLine.take(140))
      if (appFrameLine != null) {
        if (isNotEmpty()) append(" @ ")
        append(appFrameLine.take(80))
      }
    }.take(220)
  }

  internal fun enrichExitReasonWithCrashDetails(
    reasonCode: Int,
    baseHumanRu: String,
    exitTsMs: Long,
    persistedCrash: PersistedCrashRecord?,
    traceSummary: String?
  ): String {
    val isCrashLike = reasonCode == 4 /* REASON_CRASH */ ||
      reasonCode == 5 /* REASON_CRASH_NATIVE */ ||
      reasonCode == 6 /* REASON_ANR */
    if (!isCrashLike) return baseHumanRu.take(235)

    if (persistedCrash != null && persistedCrash.summary.isNotBlank()) {
      val deltaMs = if (exitTsMs > 0L && persistedCrash.timestampMs > 0L) {
        kotlin.math.abs(exitTsMs - persistedCrash.timestampMs)
      } else {
        0L
      }
      if (deltaMs <= 180_000L) {
        return persistedCrash.summary.take(235)
      }
    }
    if (!traceSummary.isNullOrBlank()) {
      return "Сбой: ${traceSummary.trim()}".take(235)
    }
    if (persistedCrash != null && persistedCrash.summary.isNotBlank()) {
      val ageMs = if (exitTsMs > 0L) kotlin.math.abs(exitTsMs - persistedCrash.timestampMs) else 0L
      if (ageMs <= 24L * 3600_000L) {
        return "$baseHumanRu • последний: ${persistedCrash.summary}".take(235)
      }
    }
    return baseHumanRu.take(235)
  }

  fun recordUncaughtException(context: Context, thread: Thread, throwable: Throwable) {
    try {
      val appCtx = context.applicationContext
      var root: Throwable = throwable
      var depth = 0
      while (root.cause != null && root.cause !== root && depth < 6) {
        root = root.cause!!
        depth++
      }
      val appElem = root.stackTrace.firstOrNull { it.className.startsWith("com.example.") }
        ?: throwable.stackTrace.firstOrNull { it.className.startsWith("com.example.") }
        ?: root.stackTrace.firstOrNull()
      val frameStr = appElem?.let { elem ->
        val file = elem.fileName?.takeIf { it.isNotBlank() } ?: elem.className.substringAfterLast('.')
        if (elem.lineNumber > 0) "$file:${elem.lineNumber} (${elem.methodName})" else "$file (${elem.methodName})"
      }
      val nowMs = System.currentTimeMillis()
      val summary = formatUncaughtCrashSummary(
        throwableClass = root.javaClass.simpleName.ifBlank { root.javaClass.name },
        message = root.message ?: throwable.message,
        topAppFrame = frameStr,
        threadName = thread.name
      )
      val stackSnippet = root.stackTrace
        .filter { it.className.startsWith("com.example.") }
        .ifEmpty { root.stackTrace.take(3).toList() }
        .take(3)
        .joinToString(" -> ") { e ->
          val f = e.fileName?.takeIf { it.isNotBlank() } ?: e.className.substringAfterLast('.')
          if (e.lineNumber > 0) "$f:${e.lineNumber}" else "$f.${e.methodName}"
        }
      val detail = buildString {
        append(summary)
        if (stackSnippet.isNotBlank() && !summary.contains(stackSnippet)) {
          append(" | Стек: ").append(stackSnippet)
        }
      }.take(350)

      appCtx
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putLong(KEY_LAST_CRASH_TS, nowMs)
        .putString(KEY_LAST_CRASH_SUMMARY, summary)
        .putString(KEY_LAST_CRASH_DETAIL, detail)
        .commit()

      val role = try {
        val cfg = BootPrefs.load(appCtx)
        if (cfg.role == "CHILD" || cfg.permanentHardwareRole == "CHILD") "CHILD" else "PARENT"
      } catch (_: Exception) {
        "CHILD"
      }
      DeviceControlDebugger.logEventImmediate(
        action = "СБОЙ_ПРИЛОЖЕНИЯ",
        details = detail,
        status = "ERROR",
        source = role
      )
    } catch (_: Exception) {}
  }

  fun loadPersistedCrashRecord(context: Context): PersistedCrashRecord? {
    return try {
      val prefs = context.applicationContext
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      val ts = prefs.getLong(KEY_LAST_CRASH_TS, 0L)
      val summary = prefs.getString(KEY_LAST_CRASH_SUMMARY, "").orEmpty().trim()
      val detail = prefs.getString(KEY_LAST_CRASH_DETAIL, "").orEmpty().trim()
      if (ts > 0L && summary.isNotBlank()) {
        PersistedCrashRecord(timestampMs = ts, summary = summary, detail = detail)
      } else {
        null
      }
    } catch (_: Exception) {
      null
    }
  }

  internal const val EXIT_REASON_USER_REQUESTED = 10
  internal const val EXIT_REASON_PACKAGE_UPDATED = 16

  /**
   * Pro 21 / Pro 23: Формирует отпечаток (для дедупликации) и понятное описание всех ошибок/предупреждений
   * панели «Состояние защиты Xiaomi» для автоматической записи в журнал диагностики родителя.
   * Возвращает null, если ошибок и предупреждений нет.
   * Важно: Android ApplicationExitInfo.REASON_PACKAGE_UPDATED = 16 (а 10 — это смахивание пользователем!).
   */
  internal fun buildXiaomiProtectionErrorSummary(
    snap: DeviceHealthSnapshot,
    childId: Long
  ): Pair<String, String>? {
    val issues = mutableListOf<String>()
    val isNormalUpdateExit = snap.lastExitReasonCode == EXIT_REASON_PACKAGE_UPDATED ||
      snap.lastExitReasonText.contains("Штатный перезапуск после обновления", ignoreCase = true)
    val isAbnormalExit = snap.lastExitReasonCode != 0 && !isNormalUpdateExit
    if (isAbnormalExit && snap.lastExitReasonText.isNotBlank()) {
      issues.add("Пауза/сбой: ${snap.lastExitReasonText}")
    }
    if (!snap.batteryOptIgnored) {
      if (snap.batteryPct in 1..20 || snap.powerSaveMode) {
        val pctLabel = if (snap.batteryPct in 1..100) "${snap.batteryPct}%" else "<20%"
        issues.add("Батарея ограничена (авто-экономия Xiaomi при $pctLabel — зарядите или отключите авто-экономию)")
      } else {
        issues.add("Батарея ограничена (включите «Нет ограничений»)")
      }
    }
    if (!snap.a11yEnabled) {
      issues.add("Спец. возможности ВЫКЛ")
    }
    if (snap.powerSaveMode) {
      issues.add("Режим энергосбережения ВКЛ")
    }
    if (snap.backgroundRestricted) {
      issues.add("Фоновая работа ограничена системой")
    }
    if (issues.isEmpty()) return null

    val fingerprint = buildString {
      append(childId).append('|')
      append(snap.lastExitReasonCode).append('|')
      append(snap.lastExitAtMs).append('|')
      append(snap.batteryOptIgnored).append('|')
      append(snap.a11yEnabled).append('|')
      append(snap.powerSaveMode).append('|')
      append(snap.backgroundRestricted).append('|')
      append(snap.lastExitReasonText.trim().hashCode())
    }
    val prefix = if (snap.isXiaomi) "Защита Xiaomi" else "Фоновая защита"
    val net = when (snap.networkType) {
      "WIFI" -> "Wi-Fi"
      "CELLULAR" -> "4G"
      else -> "Нет сети"
    }
    val details = "$prefix (#$childId, $net): ${issues.joinToString(" | ")}".take(350)
    return fingerprint to details
  }

  fun translateExitReasonRu(reasonCode: Int, rawDesc: String, isXiaomi: Boolean): String {
    val oem = if (isXiaomi) "Xiaomi/MIUI" else "Android"
    val suffix = if (rawDesc.isNotBlank() && rawDesc.length <= 60) " ($rawDesc)" else ""
    return when (reasonCode) {
      ApplicationExitInfo.REASON_FREEZER ->
        "$oem заморозил процесс в фоне (App Freezer)"
      ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE ->
        "$oem ограничил фон по батарее (PowerKeeper / Контроль активности)"
      ApplicationExitInfo.REASON_LOW_MEMORY ->
        "$oem выгрузил приложение из-за нехватки памяти (LMK)"
      ApplicationExitInfo.REASON_USER_REQUESTED ->
        "Приложение закрыто пользователем (смахнуто из недавних)"
      ApplicationExitInfo.REASON_USER_STOPPED ->
        "Принудительная остановка приложения (Force Stop)"
      ApplicationExitInfo.REASON_CRASH,
      ApplicationExitInfo.REASON_CRASH_NATIVE ->
        "Произошёл сбой приложения$suffix"
      ApplicationExitInfo.REASON_ANR ->
        "Система остановила процесс из-за зависания (ANR)"
      ApplicationExitInfo.REASON_PACKAGE_UPDATED ->
        "Штатный перезапуск после обновления KidsGuard"
      ApplicationExitInfo.REASON_PERMISSION_CHANGE ->
        "Перезапуск после изменения разрешений"
      ApplicationExitInfo.REASON_SIGNALED,
      ApplicationExitInfo.REASON_EXIT_SELF,
      ApplicationExitInfo.REASON_OTHER ->
        "$oem завершил фоновый процесс$suffix"
      else ->
        "Перезапуск процесса (#$reasonCode)$suffix"
    }.take(235)
  }

  fun shouldUploadDiagnosticEvent(context: Context, exitTimestampMs: Long): Boolean {
    if (exitTimestampMs <= 0L) return false
    return try {
      val prefs = context.applicationContext
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      val prev = prefs.getLong(KEY_LAST_REPORTED_EXIT_TS, 0L)
      exitTimestampMs > prev
    } catch (_: Exception) {
      false
    }
  }

  fun markDiagnosticEventUploaded(context: Context, exitTimestampMs: Long) {
    if (exitTimestampMs <= 0L) return
    try {
      context.applicationContext
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putLong(KEY_LAST_REPORTED_EXIT_TS, exitTimestampMs)
        .apply()
    } catch (_: Exception) {}
  }

  internal fun shouldLogProcessExitReasonToDebugger(
    reasonCode: Int,
    exitTsMs: Long,
    lastLoggedTsMs: Long
  ): Boolean {
    return reasonCode != 0 && exitTsMs > 0L && exitTsMs > lastLoggedTsMs
  }

  /**
   * Pro 20: Единожды записывает последнюю системную причину завершения процесса (Android 11+ ApplicationExitInfo)
   * в общий диагностический журнал DeviceControlDebugger, чтобы родитель видел в логах,
   * убила ли фоновую службу система (PowerKeeper / Freezer / LMK / пользователь).
   */
  fun logLatestExitReasonToDebuggerOnce(context: Context) {
    try {
      val appCtx = context.applicationContext
      val isXiaomi = try {
        DeviceSecurityPermissionHelper.isXiaomiDevice()
      } catch (_: Exception) {
        false
      }
      val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
      val (exitCode, exitText, exitTs) = readLatestProcessExitInfo(appCtx, am, isXiaomi)
      val prefs = appCtx
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      val prevLoggedTs = prefs.getLong(KEY_LAST_LOGGED_DEBUGGER_EXIT_TS, 0L)
      if (!shouldLogProcessExitReasonToDebugger(exitCode, exitTs, prevLoggedTs)) return

      prefs.edit().putLong(KEY_LAST_LOGGED_DEBUGGER_EXIT_TS, exitTs).apply()

      val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
      val batteryOptIgnored = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
          pm?.isIgnoringBatteryOptimizations(appCtx.packageName) == true
        } else true
      } catch (_: Exception) {
        true
      }
      val bgRestricted = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
          am?.isBackgroundRestricted == true
        } else false
      } catch (_: Exception) {
        false
      }
      val battLabel = if (batteryOptIgnored) "OK" else "ОГРАНИЧЕНО"
      val bgLabel = if (bgRestricted) "ОГРАНИЧЕН" else "OK"
      val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        exitCode == ApplicationExitInfo.REASON_PACKAGE_UPDATED
      ) {
        "SUCCESS"
      } else {
        "BLOCKED"
      }
      DeviceControlDebugger.logEvent(
        action = "ПРИЧИНА_ОСТАНОВКИ_ФОНА",
        details = "$exitText | Питание=$battLabel | Фон=$bgLabel | ${collectRuntimeResourceSummary()}",
        status = status,
        source = "CHILD"
      )
    } catch (_: Exception) {}
  }

  /**
   * Pro 26: Компактный срез нагрузки процесса (Heap RAM + активные потоки JVM) для диагностики LMK на Xiaomi.
   */
  fun collectRuntimeResourceSummary(): String {
    return try {
      val rt = Runtime.getRuntime()
      val usedMb = ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).coerceAtLeast(0L)
      val maxMb = (rt.maxMemory() / (1024L * 1024L)).coerceAtLeast(1L)
      val nativeMb = try {
        (android.os.Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)).coerceAtLeast(0L)
      } catch (_: Throwable) {
        -1L
      }
      val threads = Thread.activeCount()
      if (nativeMb >= 0L) {
        "RAM=${usedMb}/${maxMb}МБ, native=${nativeMb}МБ, потоки=$threads"
      } else {
        "RAM=${usedMb}/${maxMb}МБ, потоки=$threads"
      }
    } catch (_: Exception) {
      "RAM=?, потоки=?"
    }
  }
}
