package com.example.util

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.admin.KidsGuardDeviceAdminReceiver
import com.example.data.cloud.DirectP2pSocketEngine
import com.example.location.LiveLocationTracker
import com.example.service.KidsGuardAccessibilityService
import com.example.service.KidsGuardDnsFilterVpnService

private const val TAG = "PrivilegedRights"

/**
 * Единый контроллер расширенных системных прав и блокировки уровня ОС (Pro.91):
 * 1) OS-level Package Suspend (DevicePolicyManager.setPackagesSuspended) — аналог ПК:
 *    приложение физически не запускается ОС (0 мс, 0% ЦП), сразу выходит системное сообщение.
 * 2) Автоматическая выдача WRITE_SECURE_SETTINGS внутри приложения:
 *    - Device Owner (setPermissionGrantState)
 *    - Root (su -c pm grant ...)
 *    - Shizuku (Android 11+ Отладка по Wi-Fi без ПК)
 *    - 1-клик копирование команды ADB для ПК
 * 3) Живая диагностика энергопотребления (ЦП, GPS, сокеты, VPN, режим блокировки).
 */
object PrivilegedRightsController {

  const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

  enum class BlockEnforcementMode {
    OS_PACKAGE_SUSPEND,
    ACCESSIBILITY_PRE_LAUNCH_0MS,
    USAGE_STATS_FALLBACK
  }

  enum class SecureSettingsGrantMethod {
    ALREADY_GRANTED,
    DEVICE_OWNER_SELF_GRANT,
    ROOT_SU,
    SHIZUKU_AVAILABLE,
    ADB_REQUIRED
  }

  data class GrantAttemptResult(
    val success: Boolean,
    val method: SecureSettingsGrantMethod,
    val message: String,
    val adbCommand: String
  )

  data class RightsStatusSnapshot(
    val hasWriteSecureSettings: Boolean,
    val isDeviceOwner: Boolean,
    val isAccessibilityRunning: Boolean,
    val isShizukuInstalled: Boolean,
    val enforcementMode: BlockEnforcementMode
  )

  /**
   * Чистая функция выбора активного режима блокировки программ.
   */
  internal fun resolveAppBlockEnforcementMode(
    isDeviceOwner: Boolean,
    isAccessibilityRunning: Boolean
  ): BlockEnforcementMode {
    return when {
      isDeviceOwner -> BlockEnforcementMode.OS_PACKAGE_SUSPEND
      isAccessibilityRunning -> BlockEnforcementMode.ACCESSIBILITY_PRE_LAUNCH_0MS
      else -> BlockEnforcementMode.USAGE_STATS_FALLBACK
    }
  }

  /**
   * Чистая функция планирования способа выдачи WRITE_SECURE_SETTINGS внутри программы.
   */
  internal fun planSecureSettingsGrant(
    alreadyGranted: Boolean,
    isDeviceOwner: Boolean,
    hasRoot: Boolean,
    isShizukuInstalled: Boolean
  ): SecureSettingsGrantMethod {
    return when {
      alreadyGranted -> SecureSettingsGrantMethod.ALREADY_GRANTED
      isDeviceOwner -> SecureSettingsGrantMethod.DEVICE_OWNER_SELF_GRANT
      hasRoot -> SecureSettingsGrantMethod.ROOT_SU
      isShizukuInstalled -> SecureSettingsGrantMethod.SHIZUKU_AVAILABLE
      else -> SecureSettingsGrantMethod.ADB_REQUIRED
    }
  }

  fun isWriteSecureSettingsGranted(context: Context): Boolean {
    return try {
      ContextCompat.checkSelfPermission(
        context.applicationContext,
        Manifest.permission.WRITE_SECURE_SETTINGS
      ) == PackageManager.PERMISSION_GRANTED
    } catch (_: Exception) {
      false
    }
  }

  fun isDeviceOwner(context: Context): Boolean {
    return try {
      val appCtx = context.applicationContext
      val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
      dpm?.isDeviceOwnerApp(appCtx.packageName) == true
    } catch (_: Exception) {
      false
    }
  }

  fun isShizukuInstalled(context: Context): Boolean {
    return try {
      context.applicationContext.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0) != null
    } catch (_: Exception) {
      false
    }
  }

  fun isRootAvailable(): Boolean {
    val paths = arrayOf(
      "/system/bin/su",
      "/system/xbin/su",
      "/sbin/su",
      "/su/bin/su",
      "/data/local/xbin/su",
      "/data/local/bin/su"
    )
    return paths.any {
      try {
        java.io.File(it).exists()
      } catch (_: Exception) {
        false
      }
    }
  }

  fun getRightsStatus(context: Context): RightsStatusSnapshot {
    val hasWss = isWriteSecureSettingsGranted(context)
    val isDo = isDeviceOwner(context)
    val isA11y = KidsGuardAccessibilityService.isAccessibilityEnabled()
    val hasShizuku = isShizukuInstalled(context)
    return RightsStatusSnapshot(
      hasWriteSecureSettings = hasWss,
      isDeviceOwner = isDo,
      isAccessibilityRunning = isA11y,
      isShizukuInstalled = hasShizuku,
      enforcementMode = resolveAppBlockEnforcementMode(isDo, isA11y)
    )
  }

  fun buildAdbGrantCommand(packageName: String): String {
    return "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"
  }

  fun buildFullAdbSetupCommand(packageName: String): String {
    val a11yComp = "$packageName/com.example.service.KidsGuardAccessibilityService"
    return "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS && " +
      "adb shell dumpsys deviceidle whitelist +$packageName && " +
      "adb shell settings put secure enabled_accessibility_services $a11yComp && " +
      "adb shell settings put secure accessibility_enabled 1"
  }

  fun buildDeviceOwnerCommand(packageName: String): String {
    return "adb shell dpm set-device-owner $packageName/com.example.admin.KidsGuardDeviceAdminReceiver"
  }

  fun copyAdbCommandToClipboard(context: Context, includeDeviceOwner: Boolean = false): String {
    val pkg = context.applicationContext.packageName
    val cmd = if (includeDeviceOwner) {
      "${buildAdbGrantCommand(pkg)} && ${buildDeviceOwnerCommand(pkg)}"
    } else {
      buildAdbGrantCommand(pkg)
    }
    try {
      val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
      cm?.setPrimaryClip(ClipData.newPlainText("KidsGuard ADB", cmd))
    } catch (_: Exception) {}
    return cmd
  }

  /**
   * Встроенная попытка автоматической выдачи WRITE_SECURE_SETTINGS прямо из приложения.
   */
  fun attemptInAppGrantWriteSecureSettings(context: Context): GrantAttemptResult {
    val appCtx = context.applicationContext
    val pkg = appCtx.packageName
    val adbCmd = buildAdbGrantCommand(pkg)

    val method = planSecureSettingsGrant(
      alreadyGranted = isWriteSecureSettingsGranted(appCtx),
      isDeviceOwner = isDeviceOwner(appCtx),
      hasRoot = isRootAvailable(),
      isShizukuInstalled = isShizukuInstalled(appCtx)
    )

    return when (method) {
      SecureSettingsGrantMethod.ALREADY_GRANTED -> {
        GrantAttemptResult(
          success = true,
          method = method,
          message = "✅ Право WRITE_SECURE_SETTINGS уже выдано! Удалённый GPS (даже при выключенном экране) и авто-защита «Спец. возможностей» активны.",
          adbCommand = adbCmd
        )
      }

      SecureSettingsGrantMethod.DEVICE_OWNER_SELF_GRANT -> {
        val granted = tryGrantViaDeviceOwner(appCtx)
        if (granted || isWriteSecureSettingsGranted(appCtx)) {
          DeviceSecurityPermissionHelper.restoreAccessibilityServiceAfterOta(appCtx)
          GrantAttemptResult(
            success = true,
            method = method,
            message = "✅ Выдано автоматически через Device Owner! Удалённый GPS и заморозка программ уровня ОС активны.",
            adbCommand = adbCmd
          )
        } else {
          GrantAttemptResult(
            success = false,
            method = SecureSettingsGrantMethod.ADB_REQUIRED,
            message = "Device Owner активен (заморозка программ и GPS работают напрямую), но ОС требует подтверждения WRITE_SECURE_SETTINGS по ADB.",
            adbCommand = adbCmd
          )
        }
      }

      SecureSettingsGrantMethod.ROOT_SU -> {
        val granted = tryGrantViaRootSu(appCtx)
        if (granted && isWriteSecureSettingsGranted(appCtx)) {
          DeviceSecurityPermissionHelper.restoreAccessibilityServiceAfterOta(appCtx)
          GrantAttemptResult(
            success = true,
            method = method,
            message = "✅ Право WRITE_SECURE_SETTINGS выдано автоматически через Root!",
            adbCommand = adbCmd
          )
        } else {
          GrantAttemptResult(
            success = false,
            method = SecureSettingsGrantMethod.ADB_REQUIRED,
            message = "Root не подтвердил запрос. Используйте Shizuku (Отладка по Wi-Fi) или выполните команду ADB с ПК.",
            adbCommand = adbCmd
          )
        }
      }

      SecureSettingsGrantMethod.SHIZUKU_AVAILABLE -> {
        copyAdbCommandToClipboard(appCtx, includeDeviceOwner = false)
        try {
          val launchIntent = appCtx.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          }
          if (launchIntent != null) {
            appCtx.startActivity(launchIntent)
          }
        } catch (_: Exception) {}
        GrantAttemptResult(
          success = false,
          method = method,
          message = "Shizuku найден на телефоне! Команда уже скопирована в буфер — выполните её без ПК через Отладку по Wi-Fi в Shizuku/терминале.",
          adbCommand = adbCmd
        )
      }

      SecureSettingsGrantMethod.ADB_REQUIRED -> {
        copyAdbCommandToClipboard(appCtx, includeDeviceOwner = false)
        GrantAttemptResult(
          success = false,
          method = method,
          message = "Android не разрешает обычным приложениям выдать себе WRITE_SECURE_SETTINGS без привилегий. Команда скопирована — выполните её 1 раз через ПК (USB) или Shizuku по Wi-Fi.",
          adbCommand = adbCmd
        )
      }
    }
  }

  private fun tryGrantViaDeviceOwner(context: Context): Boolean {
    return try {
      val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
      if (!dpm.isDeviceOwnerApp(context.packageName)) return false
      val admin = ComponentName(context, KidsGuardDeviceAdminReceiver::class.java)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        dpm.setPermissionGrantState(
          admin,
          context.packageName,
          Manifest.permission.WRITE_SECURE_SETTINGS,
          DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
        )
        dpm.setPermissionGrantState(
          admin,
          context.packageName,
          Manifest.permission.ACCESS_FINE_LOCATION,
          DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          dpm.setPermissionGrantState(
            admin,
            context.packageName,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
          )
        }
      }
      isWriteSecureSettingsGranted(context)
    } catch (e: Exception) {
      Log.w(TAG, "tryGrantViaDeviceOwner failed: ${e.message}")
      false
    }
  }

  private fun tryGrantViaRootSu(context: Context): Boolean {
    return try {
      val pkg = context.packageName
      val a11yComp = "$pkg/com.example.service.KidsGuardAccessibilityService"
      val cmd = "pm grant $pkg android.permission.WRITE_SECURE_SETTINGS && " +
        "dumpsys deviceidle whitelist +$pkg && " +
        "settings put secure enabled_accessibility_services $a11yComp && " +
        "settings put secure accessibility_enabled 1"
      val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
      val exit = proc.waitFor()
      exit == 0
    } catch (e: Exception) {
      Log.w(TAG, "tryGrantViaRootSu failed: ${e.message}")
      false
    }
  }

  /**
   * Заморозка / разморозка пакета на уровне ОС Android (DevicePolicyManager.setPackagesSuspended).
   * Когда Device Owner активен, запрещённое приложение ФИЗИЧЕСКИ НЕ ЗАПУСКАЕТСЯ (0 мс, 0% ЦП),
   * а при нажатии на иконку сразу показывается системное сообщение KidsGuard — точно как на ПК!
   */
  fun applyOsPackageSuspension(
    context: Context,
    packageName: String,
    suspend: Boolean,
    supportMessage: String = "Программа заблокирована родителем (KidsGuard)"
  ): Boolean {
    val cleanPkg = packageName.trim()
    if (cleanPkg.isBlank()) return false
    val appCtx = context.applicationContext
    if (cleanPkg.equals(appCtx.packageName, ignoreCase = true)) return false
    if (DeviceUsageTracker.isWhitelistedCoreMdmPackage(appCtx, cleanPkg)) return false

    return try {
      val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
      if (!dpm.isDeviceOwnerApp(appCtx.packageName)) return false
      val admin = ComponentName(appCtx, KidsGuardDeviceAdminReceiver::class.java)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        try {
          dpm.setShortSupportMessage(admin, supportMessage)
        } catch (_: Exception) {}
        val failed = dpm.setPackagesSuspended(admin, arrayOf(cleanPkg), suspend)
        val ok = failed.isEmpty()
        Log.i(TAG, "OS PackageSuspend pkg=$cleanPkg suspend=$suspend ok=$ok")
        ok
      } else {
        false
      }
    } catch (e: Exception) {
      Log.w(TAG, "applyOsPackageSuspension($cleanPkg, $suspend) failed: ${e.message}")
      false
    }
  }

  /**
   * Полная синхронизация всех заблокированных пакетов через OS Package Suspend (если Device Owner активен).
   */
  fun syncBlockedPackagesWithOs(
    context: Context,
    blockedPackages: Collection<String>,
    temporarilyUnlocked: Set<String> = emptySet()
  ): Int {
    val appCtx = context.applicationContext
    if (!isDeviceOwner(appCtx) || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return 0
    val toSuspend = blockedPackages
      .map { it.trim() }
      .filter { pkg ->
        pkg.isNotBlank() &&
          !pkg.equals(appCtx.packageName, ignoreCase = true) &&
          !DeviceUsageTracker.isWhitelistedCoreMdmPackage(appCtx, pkg) &&
          pkg.lowercase() !in temporarilyUnlocked
      }
      .distinct()
    if (toSuspend.isEmpty()) return 0
    return try {
      val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return 0
      val admin = ComponentName(appCtx, KidsGuardDeviceAdminReceiver::class.java)
      try {
        dpm.setShortSupportMessage(admin, "Программа заблокирована родителем (KidsGuard)")
      } catch (_: Exception) {}
      val failed = dpm.setPackagesSuspended(admin, toSuspend.toTypedArray(), true)
      val suspendedCount = (toSuspend.size - failed.size).coerceAtLeast(0)
      Log.i(TAG, "Synced OS PackageSuspend: suspended=$suspendedCount / ${toSuspend.size}")
      suspendedCount
    } catch (e: Exception) {
      Log.w(TAG, "syncBlockedPackagesWithOs failed: ${e.message}")
      0
    }
  }

  /**
   * Живая строка диагностики энергопотребления и защиты (видна сразу без ожидания 24ч сброса MIUI).
   * Pro.92: исключает 5с всплеск холодного старта (показывает «замер…», затем реальный фоновый CPU%).
   */
  fun buildLiveHealthSummary(context: Context): String {
    val cpuVal = AppEnergyMeter.measureProcessCpuPercent1m()
    val cpuText = if (AppEnergyMeter.isSustainedCpuReady()) {
      "${String.format(java.util.Locale.US, "%.1f", cpuVal)}%"
    } else {
      "замер…"
    }
    val status = getRightsStatus(context)
    val gpsState = if (LiveLocationTracker.isGpsTrackingAllowed) "ВКЛ" else "ВЫКЛ (0%)"
    val vpnState = if (KidsGuardDnsFilterVpnService.isRunning) "ВКЛ" else "ВЫКЛ (0%)"
    val wanCount = DirectP2pSocketEngine.activeChildWanSocketCount()
    val blockLabel = when (status.enforcementMode) {
      BlockEnforcementMode.OS_PACKAGE_SUSPEND -> "OS Suspend (0мс)"
      BlockEnforcementMode.ACCESSIBILITY_PRE_LAUNCH_0MS -> "A11y Клик+Окно (0мс)"
      BlockEnforcementMode.USAGE_STATS_FALLBACK -> "⚠️ Вкл. Спец. возм."
    }
    return "CPU (фон): $cpuText • Сеть: ${wanCount} WAN • GPS: $gpsState • VPN: $vpnState • Блок: $blockLabel"
  }

  /**
   * Детальная разбивка нагрузки по модулям за последнюю минуту (0 лишних потоков).
   */
  fun buildModuleBreakdownSummary(nowMs: Long = System.currentTimeMillis()): String {
    val m = AppEnergyMeter.readModuleActivitySnapshot(nowMs)
    return "За 1 мин: Сеть ${m.networkPacketsPerMin} пак • A11y ${m.a11yEventsPerMin} соб • Фон ${m.bgTicksPerMin} тик • GPS ${m.gpsFixesPerMin} • Экран ${m.screenCapturesPerMin}"
  }
}
