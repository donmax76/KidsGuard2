package com.example.util

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.example.admin.KidsGuardDeviceAdminReceiver

private const val TAG = "SecurityPermission"

object DeviceSecurityPermissionHelper {
  @Volatile
  var isSettingUpPermissions: Boolean = false

  @Volatile
  var autoConfirmUpdatesViaAccessibility: Boolean = false

  /**
   * Помечает запуск системного экрана настройки прав из KidsGuard и выдаёт временный
   * 3-минутный пропуск для защиты Настроек, чтобы родителя не выкидывало в цикл PIN-кода.
   */
  fun prepareSystemSettingsSetup(durationMs: Long = 3L * 60_000L) {
    isSettingUpPermissions = true
    try {
      com.example.service.KidsGuardAccessibilityService.grantSettingsGuardPass(durationMs)
    } catch (_: Exception) {}
  }

  fun hasLocationPermission(context: Context): Boolean {
    val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    return fine || coarse
  }

  fun hasBackgroundLocationPermission(context: Context): Boolean {
    if (!hasLocationPermission(context)) return false
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
    } else {
      true
    }
  }

  fun openAppLocationSettings(context: Context) {
    prepareSystemSettingsSetup()
    try {
      val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.parse("package:${context.packageName}")
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(intent)
      Toast.makeText(
        context,
        "Выберите «Разрешения» -> «Местоположение» -> «Разрешить в любом режиме»",
        Toast.LENGTH_LONG
      ).show()
    } catch (_: Exception) {}
  }

  fun canInstallUnknownApps(context: Context): Boolean {
    val sysGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      try {
        context.packageManager.canRequestPackageInstalls()
      } catch (_: Exception) {
        false
      }
    } else {
      true
    }
    if (sysGranted) {
      autoConfirmUpdatesViaAccessibility = true
      BootPrefs.setAutoUpdateGranted(context, true)
    }
    return sysGranted
  }

  fun isAutoUpdatePermissionActive(context: Context): Boolean {
    if (canInstallUnknownApps(context)) return true
    if (BootPrefs.isAutoUpdateGranted(context)) {
      autoConfirmUpdatesViaAccessibility = true
      return true
    }
    return autoConfirmUpdatesViaAccessibility
  }

  private val processStartedAtMs: Long = System.currentTimeMillis()
  @Volatile
  private var firstUserUnlockedAtMs: Long = 0L

  fun isUserUnlockedNow(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
      try {
        val um = context.applicationContext.getSystemService(Context.USER_SERVICE) as? android.os.UserManager
        um?.isUserUnlocked != false
      } catch (_: Exception) {
        true
      }
    } else {
      true
    }
  }

  fun markAndGetMsSinceFirstUnlock(context: Context, nowMs: Long = System.currentTimeMillis()): Long {
    if (!isUserUnlockedNow(context)) return -1L
    if (firstUserUnlockedAtMs <= 0L) {
      firstUserUnlockedAtMs = nowMs
    }
    return (nowMs - firstUserUnlockedAtMs).coerceAtLeast(0L)
  }

  fun getProcessUptimeMs(nowMs: Long = System.currentTimeMillis()): Long {
    return (nowMs - processStartedAtMs).coerceAtLeast(0L)
  }

  internal fun resolveA11yPermissionStatus(
    a11yLive: Boolean,
    a11ySettingInSecure: Boolean,
    isUserUnlocked: Boolean,
    msSinceFirstUnlock: Long,
    postUnlockGraceMs: Long = 45_000L,
    processUptimeMs: Long = Long.MAX_VALUE
  ): Pair<Boolean, Boolean> {
    if (a11yLive) return true to false
    // В Direct Boot (после перезагрузки до первого ввода пароля экрана) Android физически
    // ещё не запускает AccessibilityService, даже если тумблер включён в Settings.Secure!
    if (!isUserUnlocked) {
      return a11ySettingInSecure to false
    }
    // Pro 19: После холодного старта процесса (открытие программы, обновление APK, пробуждение на Xiaomi)
    // Android привязывает KidsGuardAccessibilityService.onServiceConnected() за 1–5 с (иногда до 20–30 с).
    // Если системный тумблер в Settings.Secure ВКЛЮЧЁН — не шлём ложное «отключено» во время окна привязки!
    if (a11ySettingInSecure && (msSinceFirstUnlock in 0L until postUnlockGraceMs || processUptimeMs in 0L until postUnlockGraceMs)) {
      return true to false
    }
    return false to a11ySettingInSecure
  }

  fun isAccessibilityServiceDeadOrUnbound(context: Context): Boolean {
    if (com.example.service.KidsGuardAccessibilityService.instance != null) return false
    if (!isUserUnlockedNow(context)) return false
    return isAccessibilityServiceInSecureSettings(context)
  }

  internal fun isAccessibilityServiceInSecureSettings(context: Context): Boolean {
    return try {
      val expectedServiceName = "${context.packageName}/com.example.service.KidsGuardAccessibilityService"
      val expectedShortName = "${context.packageName}/.service.KidsGuardAccessibilityService"
      val enabledServices = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
      ) ?: return false
      enabledServices.contains(expectedServiceName) ||
        enabledServices.contains(expectedShortName) ||
        enabledServices.contains("KidsGuardAccessibilityService")
    } catch (_: Exception) {
      false
    }
  }

  fun collectChildPermissionsStatusJson(context: Context): org.json.JSONObject {
    val nowMs = System.currentTimeMillis()
    val userUnlocked = isUserUnlockedNow(context)
    val msSinceUnlock = markAndGetMsSinceFirstUnlock(context, nowMs)
    val a11yLive = com.example.service.KidsGuardAccessibilityService.instance != null
    val a11ySetting = isAccessibilityServiceInSecureSettings(context)
    val (a11y, a11yStuckInSystem) = resolveA11yPermissionStatus(
      a11yLive = a11yLive,
      a11ySettingInSecure = a11ySetting,
      isUserUnlocked = userUnlocked,
      msSinceFirstUnlock = msSinceUnlock,
      processUptimeMs = getProcessUptimeMs(nowMs)
    )
    val gps = hasLocationPermission(context)
    val installUpdates = isAutoUpdatePermissionActive(context)
    val liveStream = ScreenShotManager.isLiveStreamEnabled(context) ||
      ScreenShotManager.isLiveCaptureReady() ||
      (!userUnlocked && a11ySetting)
    val usageStats = hasUsageStatsPermission(context)
    val overlay = isOverlayPermissionGranted(context)
    val deviceAdmin = isDeviceAdminActive(context)
    val batteryOpt = isBatteryOptimizationEffectivelyGranted(context)

    val list = listOf(a11y, gps, installUpdates, liveStream, usageStats, overlay, deviceAdmin, batteryOpt)
    val grantedCount = list.count { it }

    return org.json.JSONObject().apply {
      put("a11y", a11y)
      put("a11yStuckInSystem", a11yStuckInSystem)
      put("waitingForFirstUnlock", !userUnlocked)
      put("isXiaomi", isXiaomiDevice())
      put("gps", gps)
      put("installUpdates", installUpdates)
      put("liveStream", liveStream)
      put("usageStats", usageStats)
      put("overlay", overlay)
      put("deviceAdmin", deviceAdmin)
      put("batteryOpt", batteryOpt)
      put("grantedCount", grantedCount)
      put("totalCount", 8)
      put("actualLockActive", DeviceTotalLockManager.isAnyTotalLockScreenActive())
      put("persistedLocked", BootPrefs.isDeviceLocked(context))
      put("lockUpdatedAtMs", BootPrefs.getDeviceLockUpdatedAtMs(context))
      put("protectSettings", BootPrefs.isProtectSettingsEnabled(context))
      put("allowLocalPinUnlock", BootPrefs.isAllowLocalPinUnlock(context))
      put("a11yTamperShield", BootPrefs.isA11yTamperShieldEnabled(context))
      put("dohBlockEnabled", BootPrefs.isDohBlockEnabled(context))
      put("shadeGuardEnabled", BootPrefs.isShadeGuardEnabled(context))
      put("dnsFilterEnabled", BootPrefs.isDnsFilterEnabled(context))
      put("updatedAtMs", nowMs)
    }
  }

  fun requestInstallUnknownAppsPermission(context: Context) {
    prepareSystemSettingsSetup()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      try {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
          data = Uri.parse("package:${context.packageName}")
          if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return
      } catch (e: Exception) {
        Log.e(TAG, "requestInstallUnknownAppsPermission error: ${e.message}")
      }
      try {
        val fallback = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
          if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(fallback)
      } catch (_: Exception) {}
    }
  }

  fun isDeviceAdminActive(context: Context): Boolean {
    return try {
      val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
      val component = ComponentName(context, KidsGuardDeviceAdminReceiver::class.java)
      dpm?.isAdminActive(component) == true
    } catch (e: Exception) {
      Log.e(TAG, "isDeviceAdminActive error: ${e.message}")
      false
    }
  }

  fun requestDeviceAdmin(context: Context) {
    prepareSystemSettingsSetup()
    val component = ComponentName(context, KidsGuardDeviceAdminReceiver::class.java)

    try {
      val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
        putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, component)
        putExtra(
          DevicePolicyManager.EXTRA_ADD_EXPLANATION,
          "Активируйте администратора устройства KidsGuard для защиты от удаления и аппаратной блокировки."
        )
        if (context !is Activity) {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
      }
      context.startActivity(intent)
      Log.d(TAG, "Device Admin intent launched directly")
      return
    } catch (e: Exception) {
      Log.w(TAG, "Direct ACTION_ADD_DEVICE_ADMIN failed: ${e.message}")
    }

    try {
      val listIntent = Intent().apply {
        setComponent(ComponentName("com.android.settings", "com.android.settings.DeviceAdminSettings"))
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(listIntent)
      return
    } catch (_: Exception) {}

    try {
      val secIntent = Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(secIntent)
    } catch (_: Exception) {
      Toast.makeText(context, "Откройте Настройки -> Безопасность -> Администраторы устройства", Toast.LENGTH_LONG).show()
    }
  }

  fun isOverlayPermissionGranted(context: Context): Boolean {
    return Settings.canDrawOverlays(context)
  }

  fun requestOverlayPermission(context: Context) {
    prepareSystemSettingsSetup()
    try {
      val intent = Intent(
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        Uri.parse("package:${context.packageName}")
      ).apply {
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(intent)
    } catch (e: Exception) {
      try {
        val generalIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
          if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(generalIntent)
      } catch (_: Exception) {}
    }
  }

  private const val A11Y_PREFS_NAME = "kidsguard_a11y_persistence_prefs"
  private const val KEY_WAS_A11Y_ENABLED = "was_accessibility_enabled_before_ota"
  private const val KEY_LAST_A11Y_RESTORE_TS = "last_accessibility_restore_ts"

  fun recordAccessibilityStateBeforeOta(context: Context, forceEnabled: Boolean? = null) {
    try {
      val currentlyEnabled = forceEnabled ?: isAccessibilityServiceEnabled(context)
      if (currentlyEnabled) {
        context.applicationContext
          .createDeviceProtectedStorageContext()
          .getSharedPreferences(A11Y_PREFS_NAME, Context.MODE_PRIVATE)
          .edit()
          .putBoolean(KEY_WAS_A11Y_ENABLED, true)
          .putLong(KEY_LAST_A11Y_RESTORE_TS, System.currentTimeMillis())
          .apply()
      }
    } catch (e: Exception) {
      Log.w(TAG, "recordAccessibilityStateBeforeOta error: ${e.message}")
    }
  }

  fun wasAccessibilityEnabledBeforeOta(context: Context): Boolean {
    return try {
      context.applicationContext
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(A11Y_PREFS_NAME, Context.MODE_PRIVATE)
        .getBoolean(KEY_WAS_A11Y_ENABLED, false)
    } catch (_: Exception) {
      false
    }
  }

  /**
   * Automatically restores and rebinds [com.example.service.KidsGuardAccessibilityService]
   * after an in-place APK update (ACTION_MY_PACKAGE_REPLACED) or device boot:
   * 1. Clears any MDM accessibility restrictions via DevicePolicyManager.
   * 2. Restores component entry in Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES & ACCESSIBILITY_ENABLED=1
   *    when WRITE_SECURE_SETTINGS is available (MDM / ADB / Device Owner).
   * 3. Toggles PackageManager component enabled state with DONT_KILL_APP so Android's
   *    AccessibilityManagerService immediately re-binds the service if it dropped during OTA replacement.
   */
  fun restoreAccessibilityServiceAfterOta(context: Context): Boolean {
    val appCtx = context.applicationContext
    val serviceClass = com.example.service.KidsGuardAccessibilityService::class.java
    val componentName = ComponentName(appCtx, serviceClass)
    val flattenedFull = "${appCtx.packageName}/${serviceClass.canonicalName}"
    val flattenedShort = componentName.flattenToShortString()

    // 1. Ensure DevicePolicyManager permits all accessibility services if Device Owner / Admin
    try {
      val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
      val adminComp = ComponentName(appCtx, KidsGuardDeviceAdminReceiver::class.java)
      if (dpm != null && dpm.isDeviceOwnerApp(appCtx.packageName)) {
        dpm.setPermittedAccessibilityServices(adminComp, null)
      }
    } catch (e: Exception) {
      Log.d(TAG, "DPM setPermittedAccessibilityServices skipped: ${e.message}")
    }

    // 2. Programmatically restore Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES if WRITE_SECURE_SETTINGS is granted
    try {
      val resolver = appCtx.contentResolver
      val currentRaw = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
      val servicesSet = currentRaw
        .split(":")
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .toMutableSet()

      val alreadyInSecureSettings = servicesSet.any {
        it.equals(flattenedFull, ignoreCase = true) ||
          it.equals(flattenedShort, ignoreCase = true) ||
          it.contains("KidsGuardAccessibilityService")
      }

      if (!alreadyInSecureSettings) {
        servicesSet.add(flattenedFull)
        val joined = servicesSet.joinToString(":")
        Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, joined)
      }
      Settings.Secure.putString(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, "1")
      Log.i(TAG, "Successfully wrote ENABLED_ACCESSIBILITY_SERVICES via WRITE_SECURE_SETTINGS: $flattenedFull")
    } catch (se: SecurityException) {
      Log.d(TAG, "WRITE_SECURE_SETTINGS not granted via ADB (${se.message}); proceeding with PM component rebind.")
    } catch (e: Exception) {
      Log.w(TAG, "Secure settings accessibility restore warning: ${e.message}")
    }

    // 3. Ensure KidsGuardAccessibilityService component is enabled in PackageManager without EVER setting
    // COMPONENT_ENABLED_STATE_DISABLED (disabling the component causes Android AccessibilityManagerService
    // to revoke the user's Accessibility permission in Settings on APK update!).
    try {
      val pm = appCtx.packageManager
      val currentState = pm.getComponentEnabledSetting(componentName)
      if (currentState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
          currentState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER) {
        pm.setComponentEnabledSetting(
          componentName,
          PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
          PackageManager.DONT_KILL_APP
        )
      }
    } catch (e: Exception) {
      Log.w(TAG, "Component state check warning: ${e.message}")
    }

    val restored = isAccessibilityServiceEnabled(appCtx)
    if (restored) {
      recordAccessibilityStateBeforeOta(appCtx, forceEnabled = true)
    }
    return restored
  }

  fun isAccessibilityServiceEnabled(context: Context): Boolean {
    if (com.example.service.KidsGuardAccessibilityService.instance != null) {
      recordAccessibilityStateBeforeOta(context, forceEnabled = true)
      return true
    }
    return try {
      val expectedServiceName = "${context.packageName}/com.example.service.KidsGuardAccessibilityService"
      val expectedShortName = "${context.packageName}/.service.KidsGuardAccessibilityService"
      val enabledServices = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
      ) ?: return false
      val enabled = enabledServices.contains(expectedServiceName) ||
        enabledServices.contains(expectedShortName) ||
        enabledServices.contains("KidsGuardAccessibilityService")
      if (enabled) {
        recordAccessibilityStateBeforeOta(context, forceEnabled = true)
      }
      enabled
    } catch (_: Exception) {
      false
    }
  }

  fun requestAccessibilityPermission(context: Context) {
    prepareSystemSettingsSetup()
    try {
      val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(intent)
    } catch (e: Exception) {
      Log.e(TAG, "requestAccessibilityPermission failed: ${e.message}")
    }
  }

  fun isBatteryOptimizationIgnored(context: Context): Boolean {
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isIgnoringBatteryOptimizations(context.packageName) == true
      } else {
        true
      }
    } catch (_: Exception) {
      false
    }
  }

  /**
   * Чистая функция проверки статуса фоновой работы батареи (для Xiaomi и стандартного Android).
   * На Xiaomi MIUI/HyperOS PowerKeeper («Контроль активности» → «Нет ограничений») часто хранится
   * отдельно от системного флага AOSP Doze (PowerManager.isIgnoringBatteryOptimizations).
   */
  fun resolveBatteryOptimizationStatus(
    aospIgnoringDoze: Boolean,
    isXiaomi: Boolean,
    xiaomiUserConfirmedNoRestrictions: Boolean
  ): Boolean {
    return aospIgnoringDoze || (isXiaomi && xiaomiUserConfirmedNoRestrictions)
  }

  fun isBatteryOptimizationEffectivelyGranted(context: Context): Boolean {
    val aosp = isBatteryOptimizationIgnored(context)
    if (aosp) return true
    if (!isXiaomiDevice()) return false
    val confirmed = BootPrefs.isXiaomiBatteryNoRestrictionsVisited(context) ||
      BootPrefs.isMiuiStepDone(context, "battery")
    return resolveBatteryOptimizationStatus(
      aospIgnoringDoze = false,
      isXiaomi = true,
      xiaomiUserConfirmedNoRestrictions = confirmed
    )
  }

  fun requestIgnoreBatteryOptimization(context: Context) {
    prepareSystemSettingsSetup()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      // Если системное исключение Doze уже выдано на Xiaomi — сразу открываем «Контроль активности» MIUI в 1 нажатие
      if (isBatteryOptimizationIgnored(context) && isXiaomiDevice()) {
        openXiaomiBatteryNoRestrictionsSettings(context)
        return
      }
      try {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
          data = Uri.parse("package:${context.packageName}")
          if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        if (isXiaomiDevice()) {
          Toast.makeText(
            context,
            "Выберите верхний пункт «Нет ограничений» (если открылся Контроль активности Xiaomi) или «Разрешить»!",
            Toast.LENGTH_LONG
          ).show()
        }
        return
      } catch (_: Exception) {}

      if (isXiaomiDevice()) {
        openXiaomiBatteryNoRestrictionsSettings(context)
        return
      }

      try {
        val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
          if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(listIntent)
        return
      } catch (_: Exception) {}

      try {
        val appDetailIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
          data = Uri.parse("package:${context.packageName}")
          if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(appDetailIntent)
      } catch (_: Exception) {}
    }
  }

  fun hasUsageStatsPermission(context: Context): Boolean {
    return try {
      val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
      val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
      } else {
        @Suppress("DEPRECATION")
        appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
      }
      mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) {
      false
    }
  }

  fun requestUsageStatsPermission(context: Context) {
    prepareSystemSettingsSetup()
    try {
      val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
        data = Uri.parse("package:${context.packageName}")
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(intent)
    } catch (_: Exception) {
      try {
        val generalIntent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
          if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(generalIntent)
      } catch (_: Exception) {}
    }
  }

  /**
   * Opens the App Info screen for KidsGuard so Samsung / Android 13-15 users can tap
   * the top-right 3 dots (⋮) -> "Разрешить ограниченные настройки" (Allow restricted settings).
   */
  fun openAppInfoForRestrictedSettings(context: Context) {
    prepareSystemSettingsSetup()
    try {
      val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.parse("package:${context.packageName}")
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(intent)
      Toast.makeText(
        context,
        "В правом верхнем углу нажмите ⋮ (три точки) -> «Разрешить ограниченные настройки»!",
        Toast.LENGTH_LONG
      ).show()
    } catch (e: Exception) {
      Log.e(TAG, "openAppInfoForRestrictedSettings error: ${e.message}")
    }
  }

  /**
   * Opens Samsung Security & Privacy settings so the user can turn off "Автоблокировщик" (Auto Blocker)
   * on Samsung One UI 6.0 / 6.1 / 7.0.
   */
  fun openSamsungAutoBlockerSettings(context: Context) {
    prepareSystemSettingsSetup()
    try {
      val intent = Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(intent)
      Toast.makeText(
        context,
        "В разделе «Безопасность» откройте «Автоблокировщик» (Auto Blocker) и выключите его",
        Toast.LENGTH_LONG
      ).show()
    } catch (_: Exception) {}
  }

  /**
   * Opens standard system App Info screen so the parent can configure permissions transparently.
   */
  fun reinstallViaStoreSessionToUnlockSamsung(context: Context) {
    openAppInfoForRestrictedSettings(context)
  }

  /**
   * Блокировка удаления приложения, если оно является Device Owner (MDM).
   * Без Device Owner Android не позволяет приложению запретить удаление —
   * остаётся только предупреждение администратора устройства.
   */
  fun setUninstallBlocked(context: Context, blocked: Boolean) {
    try {
      val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return
      val admin = ComponentName(context, com.example.admin.KidsGuardDeviceAdminReceiver::class.java)
      if (dpm.isDeviceOwnerApp(context.packageName)) {
        dpm.setUninstallBlocked(admin, context.packageName, blocked)
      }
    } catch (_: Exception) {
    }
  }

  /** Определяет устройства Xiaomi / Redmi / POCO (MIUI / HyperOS). */
  fun isXiaomiDevice(): Boolean {
    val man = Build.MANUFACTURER.orEmpty().lowercase()
    val brand = Build.BRAND.orEmpty().lowercase()
    if (man.contains("xiaomi") || man.contains("redmi") || man.contains("poco") || man.contains("blackshark") ||
        brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco")) {
      return true
    }
    return try {
      val cls = Class.forName("android.os.SystemProperties")
      val get = cls.getMethod("get", String::class.java)
      val miuiVer = (get.invoke(null, "ro.miui.ui.version.name") as? String).orEmpty()
      val hyperOsVer = (get.invoke(null, "ro.mi.os.version.name") as? String).orEmpty()
      miuiVer.isNotBlank() || hyperOsVer.isNotBlank()
    } catch (_: Exception) {
      false
    }
  }

  /** Шаг 1 Xiaomi/MIUI/HyperOS: открывает «Автозапуск в фоне» (без него система блокирует фоновый старт после обновлений и разряда). */
  fun openXiaomiAutostartSettings(context: Context) {
    prepareSystemSettingsSetup()
    val pkg = context.packageName
    val candidates = listOf(
      Intent().apply {
        setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
        putExtra("extra_pkgname", pkg)
        putExtra("package_name", pkg)
      },
      Intent().apply {
        setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.BackgroundStartActivity"))
        putExtra("extra_pkgname", pkg)
        putExtra("package_name", pkg)
      },
      Intent("miui.intent.action.OP_AUTO_START").apply {
        addCategory(Intent.CATEGORY_DEFAULT)
        putExtra("extra_pkgname", pkg)
        putExtra("package_name", pkg)
      },
      Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.MainAcitivty")),
      Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.MainActivity"))
    )
    for (intent in candidates) {
      try {
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        Toast.makeText(
          context,
          "Найдите KidsGuard в списке и включите «Автозапуск» / «Автозапуск в фоне» (MIUI / HyperOS)!",
          Toast.LENGTH_LONG
        ).show()
        return
      } catch (_: Exception) {}
    }
    openAppInfoForRestrictedSettings(context)
  }

  /** Шаг 2 Xiaomi/MIUI: открывает «Контроль активности» PowerKeeper -> «Нет ограничений» (главная защита Accessibility!). */
  fun openXiaomiBatteryNoRestrictionsSettings(context: Context) {
    prepareSystemSettingsSetup()
    val candidates = listOf(
      Intent().apply {
        setComponent(ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"))
        putExtra("package_name", context.packageName)
        putExtra("package_label", "KidsGuard")
      },
      Intent().setComponent(ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsContainerManagementActivity")),
      Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
    )
    for (intent in candidates) {
      try {
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        Toast.makeText(
          context,
          "Выберите «Нет ограничений» (Контроль активности) — защита временно отключена на 3 мин для удобной настройки!",
          Toast.LENGTH_LONG
        ).show()
        return
      } catch (_: Exception) {}
    }
    requestIgnoreBatteryOptimization(context)
  }

  /** Шаг 3 Xiaomi/MIUI: открывает «Другие разрешения» (Фоновый запуск, Всплывающие окна в фоне, Экран блокировки). */
  fun openXiaomiOtherPermissionsSettings(context: Context) {
    prepareSystemSettingsSetup()
    val candidates = listOf(
      Intent("miui.intent.action.APP_PERM_EDITOR").apply {
        setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
        putExtra("extra_pkgname", context.packageName)
      },
      Intent("miui.intent.action.APP_PERM_EDITOR").apply {
        setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.AppPermissionsEditorActivity")
        putExtra("extra_pkgname", context.packageName)
      },
      Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
    )
    for (intent in candidates) {
      try {
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        Toast.makeText(
          context,
          "Включите: «Экран блокировки», «Всплывающие окна в фоне» и «Запуск в фоне» (Всегда разрешать)!",
          Toast.LENGTH_LONG
        ).show()
        return
      } catch (_: Exception) {}
    }
    openAppInfoForRestrictedSettings(context)
  }
}
