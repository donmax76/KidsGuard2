package com.example.location

import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.admin.KidsGuardDeviceAdminReceiver
import com.example.service.KidsGuardAccessibilityService
import com.example.util.BootPrefs
import com.example.util.DeviceControlDebugger

private const val TAG = "SystemLocationCtrl"

/**
 * Гибридный контроллер системного тумблера геолокации Android (Location ON / OFF)
 * для телефона ребёнка:
 *
 * 1) Уровень 1A — Device Owner (DevicePolicyManager.setLocationEnabled, API 30+):
 *    мгновенно и бесшумно переключает системную геолокацию даже при выключенном экране.
 * 2) Уровень 1B — WRITE_SECURE_SETTINGS (выдаётся 1 раз через ADB с ПК):
 *    мгновенно и бесшумно переключает Settings.Secure.LOCATION_MODE даже при выключенном экране.
 * 3) Уровень 2 — Авто-переключение через «Специальные возможности» (без ПК и ADB):
 *    если экран разблокирован — ставит защиту Настроек на короткую паузу, открывает настройки
 *    Location, щёлкает главный тумблер в нужное положение (ВКЛ/ВЫКЛ) и сразу возвращается назад.
 *    Если экран заблокирован — ставит команду в очередь и автоматически выполняет её
 *    в первую секунду после разблокировки телефона ребёнком!
 */
object SystemLocationController {

  enum class ToggleStrategy {
    ALREADY_IN_DESIRED_STATE,
    SILENT_DEVICE_OWNER,
    SILENT_SECURE_SETTINGS,
    ACCESSIBILITY_AUTO_TOGGLE,
    QUEUED_UNTIL_UNLOCK,
    UNAVAILABLE
  }

  @Volatile
  var pendingDesiredLocationState: Boolean? = null
    private set

  @Volatile
  var lastToggleStatusCode: String = ""
    private set

  @Volatile
  var lastToggleStatusLabel: String = ""
    private set

  @Volatile
  var lastToggleAttemptAtMs: Long = 0L
    private set

  fun planToggleStrategy(
    desiredEnabled: Boolean,
    currentlyEnabled: Boolean,
    isDeviceOwner: Boolean,
    hasWriteSecureSettings: Boolean,
    isAccessibilityRunning: Boolean,
    isScreenUnlocked: Boolean
  ): ToggleStrategy {
    if (desiredEnabled == currentlyEnabled) {
      return ToggleStrategy.ALREADY_IN_DESIRED_STATE
    }
    if (isDeviceOwner) {
      return ToggleStrategy.SILENT_DEVICE_OWNER
    }
    if (hasWriteSecureSettings) {
      return ToggleStrategy.SILENT_SECURE_SETTINGS
    }
    if (isAccessibilityRunning) {
      return if (isScreenUnlocked) {
        ToggleStrategy.ACCESSIBILITY_AUTO_TOGGLE
      } else {
        ToggleStrategy.QUEUED_UNTIL_UNLOCK
      }
    }
    return ToggleStrategy.UNAVAILABLE
  }

  fun matchesMasterLocationRow(textLower: String, contentDescLower: String = ""): Boolean {
    val combined = "$textLower $contentDescLower".trim().lowercase()
    if (combined.isBlank()) return false

    val excludedSubItems = listOf(
      "история", "history", "хронология", "timeline",
      "точность", "accuracy", "google", "wi-fi", "wifi", "bluetooth",
      "экстрен", "emergency", "сканир", "scanning", "поиск сетей",
      "приложени", "permission", "разрешен", "app access", "недавн", "recent",
      "часовой", "time zone", "часы", "обмен", "sharing"
    )
    if (excludedSubItems.any { combined.contains(it) }) return false

    val positiveLabels = listOf(
      "доступ к местоположению",
      "использовать геолокацию",
      "использовать местоположение",
      "включить геолокацию",
      "геолокация",
      "местоположение",
      "use location",
      "location access",
      "location services",
      "location"
    )
    return positiveLabels.any { combined == it || combined.contains(it) }
  }

  fun shouldClickSwitchForTarget(currentChecked: Boolean, desiredEnabled: Boolean): Boolean {
    return currentChecked != desiredEnabled
  }

  /**
   * Распознаёт кнопки подтверждения в системных диалогах Xiaomi HyperOS / MIUI / Android
   * после нажатия тумблера геолокации («Согласиться», «Включить», «Принять», «Разрешить», «ОК»).
   */
  fun matchesLocationConfirmButton(textLower: String, contentDescLower: String = ""): Boolean {
    val combined = "$textLower $contentDescLower".trim().lowercase()
    if (combined.isBlank()) return false
    val rejectWords = listOf("отмена", "отклон", "нет", "cancel", "deny", "decline", "запрет", "выключ")
    if (rejectWords.any { combined.contains(it) }) return false
    val confirmLabels = listOf(
      "согласиться", "согласен", "принять", "включить", "разрешить", "ок", "да",
      "agree", "accept", "turn on", "allow", "ok", "yes", "enable"
    )
    return confirmLabels.any { combined == it || combined.startsWith("$it ") || combined.endsWith(" $it") }
  }

  /**
   * Распознаёт плитку геолокации в шторке быстрых настроек (Quick Settings) на Xiaomi / Samsung / AOSP.
   */
  fun matchesQuickSettingsLocationTile(textLower: String, contentDescLower: String = ""): Boolean {
    val combined = "$textLower $contentDescLower".trim().lowercase()
    if (combined.isBlank()) return false
    val excluded = listOf("wi-fi", "wifi", "bluetooth", "фонар", "torch", "автопов", "звук", "режим пол", "мобильн", "интернет")
    if (excluded.any { combined.contains(it) }) return false
    val labels = listOf("геолокация", "местоположение", "локация", "gps", "location")
    return labels.any { combined == it || combined.contains(it) }
  }

  fun queueDesiredState(desiredEnabled: Boolean, context: Context? = null) {
    pendingDesiredLocationState = desiredEnabled
    if (context != null) {
      BootPrefs.setPendingSystemLocationToggle(context, desiredEnabled)
    }
  }

  fun clearPendingState(context: Context? = null) {
    pendingDesiredLocationState = null
    if (context != null) {
      BootPrefs.clearPendingSystemLocationToggle(context)
    }
  }

  fun getPendingState(context: Context? = null): Boolean? {
    pendingDesiredLocationState?.let { return it }
    if (context != null) {
      val stored = BootPrefs.getPendingSystemLocationToggle(context)
      if (stored != null) {
        pendingDesiredLocationState = stored
        return stored
      }
    }
    return null
  }

  fun isSystemLocationEnabled(context: Context): Boolean {
    return try {
      val lm = context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        ?: return false
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        lm.isLocationEnabled
      } else {
        @Suppress("DEPRECATION")
        val mode = Settings.Secure.getInt(
          context.contentResolver,
          Settings.Secure.LOCATION_MODE,
          Settings.Secure.LOCATION_MODE_OFF
        )
        mode != Settings.Secure.LOCATION_MODE_OFF
      }
    } catch (_: Exception) {
      false
    }
  }

  fun isDeviceOwner(context: Context): Boolean {
    return try {
      val dpm = context.applicationContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
      dpm?.isDeviceOwnerApp(context.packageName) == true
    } catch (_: Exception) {
      false
    }
  }

  fun hasWriteSecureSettings(context: Context): Boolean {
    return try {
      ContextCompat.checkSelfPermission(
        context.applicationContext,
        android.Manifest.permission.WRITE_SECURE_SETTINGS
      ) == PackageManager.PERMISSION_GRANTED
    } catch (_: Exception) {
      false
    }
  }

  fun isScreenUnlockedAndInteractive(context: Context): Boolean {
    return try {
      val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
      val km = context.applicationContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
      val interactive = pm?.isInteractive == true
      val locked = km?.isKeyguardLocked == true
      interactive && !locked
    } catch (_: Exception) {
      false
    }
  }

  private fun applySilentDeviceOwner(context: Context, desiredEnabled: Boolean): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
    return try {
      val dpm = context.applicationContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        ?: return false
      if (!dpm.isDeviceOwnerApp(context.packageName)) return false
      val admin = ComponentName(context.applicationContext, KidsGuardDeviceAdminReceiver::class.java)
      dpm.setLocationEnabled(admin, desiredEnabled)
      isSystemLocationEnabled(context) == desiredEnabled
    } catch (e: Exception) {
      Log.w(TAG, "DeviceOwner setLocationEnabled error: ${e.message}")
      false
    }
  }

  @Suppress("DEPRECATION")
  private fun applySilentSecureSettings(context: Context, desiredEnabled: Boolean): Boolean {
    if (!hasWriteSecureSettings(context)) return false
    return try {
      val mode = if (desiredEnabled) {
        Settings.Secure.LOCATION_MODE_HIGH_ACCURACY
      } else {
        Settings.Secure.LOCATION_MODE_OFF
      }
      val okMode = Settings.Secure.putInt(context.contentResolver, Settings.Secure.LOCATION_MODE, mode)
      if (okMode && isSystemLocationEnabled(context) == desiredEnabled) {
        return true
      }
      // Резервный системный ключ для MIUI / HyperOS / Android ROMs
      try {
        if (desiredEnabled) {
          Settings.Secure.putString(context.contentResolver, Settings.Secure.LOCATION_PROVIDERS_ALLOWED, "+gps")
          Settings.Secure.putString(context.contentResolver, Settings.Secure.LOCATION_PROVIDERS_ALLOWED, "+network")
        } else {
          Settings.Secure.putString(context.contentResolver, Settings.Secure.LOCATION_PROVIDERS_ALLOWED, "-gps")
          Settings.Secure.putString(context.contentResolver, Settings.Secure.LOCATION_PROVIDERS_ALLOWED, "-network")
        }
      } catch (_: Exception) {}
      isSystemLocationEnabled(context) == desiredEnabled
    } catch (e: Exception) {
      Log.w(TAG, "WRITE_SECURE_SETTINGS LOCATION_MODE error: ${e.message}")
      false
    }
  }

  fun requestSystemLocationState(
    context: Context,
    desiredEnabled: Boolean,
    onCompleted: (success: Boolean, statusLabel: String) -> Unit = { _, _ -> }
  ) {
    val appCtx = context.applicationContext
    lastToggleAttemptAtMs = System.currentTimeMillis()
    val currentOn = isSystemLocationEnabled(appCtx)
    val strategy = planToggleStrategy(
      desiredEnabled = desiredEnabled,
      currentlyEnabled = currentOn,
      isDeviceOwner = isDeviceOwner(appCtx),
      hasWriteSecureSettings = hasWriteSecureSettings(appCtx),
      isAccessibilityRunning = KidsGuardAccessibilityService.isAccessibilityEnabled(),
      isScreenUnlocked = isScreenUnlockedAndInteractive(appCtx)
    )

    val actionWord = if (desiredEnabled) "включение" else "выключение"
    when (strategy) {
      ToggleStrategy.ALREADY_IN_DESIRED_STATE -> {
        clearPendingState(appCtx)
        lastToggleStatusCode = if (desiredEnabled) "SYS_LOC_ON" else "SYS_LOC_OFF"
        lastToggleStatusLabel = if (desiredEnabled) "Системная геолокация уже ВКЛ" else "Системная геолокация уже ВЫКЛ"
        onCompleted(true, lastToggleStatusLabel)
      }
      ToggleStrategy.SILENT_DEVICE_OWNER -> {
        val ok = applySilentDeviceOwner(appCtx, desiredEnabled)
        if (ok) {
          clearPendingState(appCtx)
          lastToggleStatusCode = if (desiredEnabled) "SYS_LOC_ON_DO" else "SYS_LOC_OFF_DO"
          lastToggleStatusLabel = "Системная геолокация переключена тихо (Device Owner)"
          DeviceControlDebugger.logEvent("СИСТЕМНЫЙ_GPS", "Тихое $actionWord Location через Device Owner: УСПЕХ", "SUCCESS", "CHILD")
          onCompleted(true, lastToggleStatusLabel)
        } else {
          fallbackToA11yOrQueue(appCtx, desiredEnabled, onCompleted)
        }
      }
      ToggleStrategy.SILENT_SECURE_SETTINGS -> {
        val ok = applySilentSecureSettings(appCtx, desiredEnabled)
        if (ok) {
          clearPendingState(appCtx)
          lastToggleStatusCode = if (desiredEnabled) "SYS_LOC_ON_ADB" else "SYS_LOC_OFF_ADB"
          lastToggleStatusLabel = "Системная геолокация переключена тихо (ADB/Secure)"
          DeviceControlDebugger.logEvent("СИСТЕМНЫЙ_GPS", "Тихое $actionWord Location через WRITE_SECURE_SETTINGS: УСПЕХ", "SUCCESS", "CHILD")
          onCompleted(true, lastToggleStatusLabel)
        } else {
          fallbackToA11yOrQueue(appCtx, desiredEnabled, onCompleted)
        }
      }
      ToggleStrategy.ACCESSIBILITY_AUTO_TOGGLE -> {
        clearPendingState(appCtx)
        triggerAccessibilityToggle(appCtx, desiredEnabled, onCompleted)
      }
      ToggleStrategy.QUEUED_UNTIL_UNLOCK -> {
        queueDesiredState(desiredEnabled, appCtx)
        lastToggleStatusCode = "PENDING_UNLOCK"
        lastToggleStatusLabel = if (desiredEnabled) {
          "Ожидает разблокировки для включения Location"
        } else {
          "Ожидает разблокировки для выключения Location"
        }
        DeviceControlDebugger.logEvent(
          "СИСТЕМНЫЙ_GPS",
          "Экран заблокирован — $actionWord Location поставлено в очередь до разблокировки",
          "WARNING",
          "CHILD"
        )
        onCompleted(false, lastToggleStatusLabel)
      }
      ToggleStrategy.UNAVAILABLE -> {
        queueDesiredState(desiredEnabled, appCtx)
        lastToggleStatusCode = "NO_TOGGLE_ACCESS"
        lastToggleStatusLabel = "Включите Спец. возможности или выдайте ADB WRITE_SECURE_SETTINGS"
        onCompleted(false, lastToggleStatusLabel)
      }
    }
  }

  private fun fallbackToA11yOrQueue(
    appCtx: Context,
    desiredEnabled: Boolean,
    onCompleted: (Boolean, String) -> Unit
  ) {
    if (KidsGuardAccessibilityService.isAccessibilityEnabled() && isScreenUnlockedAndInteractive(appCtx)) {
      clearPendingState(appCtx)
      triggerAccessibilityToggle(appCtx, desiredEnabled, onCompleted)
    } else {
      queueDesiredState(desiredEnabled, appCtx)
      lastToggleStatusCode = "PENDING_UNLOCK"
      lastToggleStatusLabel = if (desiredEnabled) {
        "Ожидает разблокировки для включения Location"
      } else {
        "Ожидает разблокировки для выключения Location"
      }
      onCompleted(false, lastToggleStatusLabel)
    }
  }

  private fun triggerAccessibilityToggle(
    appCtx: Context,
    desiredEnabled: Boolean,
    onCompleted: (Boolean, String) -> Unit
  ) {
    val svc = KidsGuardAccessibilityService.instance
    if (svc == null) {
      queueDesiredState(desiredEnabled, appCtx)
      lastToggleStatusCode = "PENDING_UNLOCK"
      lastToggleStatusLabel = "Служба Спец. возможностей недоступна — задача в очереди"
      onCompleted(false, lastToggleStatusLabel)
      return
    }
    lastToggleStatusCode = "TOGGLING_A11Y"
    lastToggleStatusLabel = if (desiredEnabled) "Авто-включение системной Location..." else "Авто-выключение системной Location..."
    svc.performAutomatedSystemLocationToggle(desiredEnabled) { ok, msg ->
      if (ok) {
        clearPendingState(appCtx)
        lastToggleStatusCode = if (desiredEnabled) "SYS_LOC_ON_A11Y" else "SYS_LOC_OFF_A11Y"
      } else {
        lastToggleStatusCode = "TOGGLE_RETRY_NEEDED"
      }
      lastToggleStatusLabel = msg
      onCompleted(ok, msg)
    }
  }

  fun executePendingOnUnlockIfAny(
    context: Context,
    onCompleted: (Boolean, String) -> Unit = { _, _ -> }
  ) {
    val appCtx = context.applicationContext
    val desired = getPendingState(appCtx) ?: return
    val currentOn = isSystemLocationEnabled(appCtx)
    if (currentOn == desired) {
      clearPendingState(appCtx)
      onCompleted(true, "Системная геолокация уже в нужном состоянии")
      return
    }
    requestSystemLocationState(appCtx, desired, onCompleted)
  }

  fun resetForTest() {
    pendingDesiredLocationState = null
    lastToggleStatusCode = ""
    lastToggleStatusLabel = ""
    lastToggleAttemptAtMs = 0L
  }
}
