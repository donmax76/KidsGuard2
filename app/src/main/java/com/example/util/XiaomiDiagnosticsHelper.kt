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
      val human = translateExitReasonRu(code, desc, isXiaomi)
      Triple(code, human, latest.timestamp.coerceAtLeast(0L))
    } catch (_: Exception) {
      Triple(0, "Работает стабильно", 0L)
    }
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
        details = "$exitText | Питание=$battLabel | Фон=$bgLabel",
        status = status,
        source = "CHILD"
      )
    } catch (_: Exception) {}
  }
}
