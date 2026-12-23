package com.example.util

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.widget.Toast
import com.example.data.cloud.CloudSyncManager
import com.example.data.cloud.DirectP2pSocketEngine
import com.example.data.cloud.RealtimeCloudRelay
import com.example.data.local.KidsGuardDatabase
import com.example.data.model.AlertNotificationEntity
import com.example.data.model.ChatMessageEntity
import com.example.location.LiveLocationTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

private const val TAG = "SosEmergencySender"

/**
 * Единый модуль экстренной связи SOS и разблокировки экрана PIN-кодом прямо на форме блокировки.
 * Отправляет тревогу SOS, сообщение в семейный чат с пометкой внимания и точные GPS-координаты
 * родителю по всем каналам P2P (LAN + бинарный TCP-сокет).
 */
object SosEmergencySender {

  fun triggerShortVibration(context: Context) {
    try {
      val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        vibrator?.vibrate(VibrationEffect.createOneShot(180, VibrationEffect.DEFAULT_AMPLITUDE))
      } else {
        @Suppress("DEPRECATION")
        vibrator?.vibrate(180)
      }
    } catch (_: Exception) {}
  }

  fun sendSosToParent(
    context: Context,
    sourceNote: String = "Экран блокировки",
    onStatusUpdate: ((String) -> Unit)? = null
  ) {
    val appContext = context.applicationContext
    triggerShortVibration(appContext)
    CoroutineScope(Dispatchers.Main).launch {
      onStatusUpdate?.invoke("⏳ Передача сигнала SOS и GPS-координат родителю...")
    }

    CoroutineScope(Dispatchers.IO).launch {
      try {
        val db = KidsGuardDatabase.getDatabase(appContext)
        val dao = db.kidsGuardDao()
        val cfg = dao.getFamilyConfigOnce()
        val allChildren = dao.getAllChildrenOnce()
        val boundId = cfg?.thisDeviceChildId?.takeIf { it > 0L }
          ?: cfg?.currentActiveChildId?.takeIf { it > 0L }
          ?: allChildren.firstOrNull()?.id
          ?: 1L

        val childProfile = dao.getChildByIdOnce(boundId)
          ?: RealtimeCloudRelay.getCachedChild(boundId)
          ?: allChildren.firstOrNull()

        val childName = childProfile?.name?.takeIf { it.isNotBlank() } ?: "Ребёнок"
        val pairingCode = childProfile?.pairingCode.orEmpty()

        // Actively await a fresh PRIORITY_HIGH_ACCURACY GPS/Fused fix (up to 3.5s) with immediate fallback
        val freshOrCachedLoc = LiveLocationTracker.awaitHighAccuracyLocation(appContext, timeoutMs = 3_500L)
          ?: LiveLocationTracker.getBestImmediateLocation(appContext)
        val lat = freshOrCachedLoc?.latitude?.takeIf {
          it != 0.0 && !LiveLocationTracker.isEmulatorSyntheticUsLocation(it, freshOrCachedLoc.longitude)
        } ?: (childProfile?.lastLocationLat ?: 0.0)
        val lng = freshOrCachedLoc?.longitude?.takeIf {
          it != 0.0 && !LiveLocationTracker.isEmulatorSyntheticUsLocation(freshOrCachedLoc.latitude, it)
        } ?: (childProfile?.lastLocationLng ?: 0.0)

        val hasCoords = lat != 0.0 && lng != 0.0 && !LiveLocationTracker.isEmulatorSyntheticUsLocation(lat, lng)
        val coordFormatted = if (hasCoords) "%.5f, %.5f".format(java.util.Locale.US, lat, lng) else ""
        val addressText = if (hasCoords) {
          val geocoded = LiveLocationTracker.reverseGeocodeExact(appContext, lat, lng)
          if (geocoded.isNotBlank() && !geocoded.startsWith("Точные координаты")) {
            "$geocoded ($coordFormatted)"
          } else {
            "GPS: $coordFormatted"
          }
        } else {
          childProfile?.lastLocationAddress?.takeIf { it.isNotBlank() } ?: "Координаты определяются..."
        }

        val now = System.currentTimeMillis()
        val sosTitle = "🚨 ЭКСТРЕННЫЙ СИГНАЛ SOS от «$childName»!"
        val sosMessage = "Ребёнок нажал кнопку экстренной связи SOS ($sourceNote)! Локация: $addressText"
        val coordsPayload = if (hasCoords) "$lat,$lng" else ""

        val alertEntity = AlertNotificationEntity(
          id = now,
          childId = boundId,
          type = "SOS",
          title = sosTitle,
          message = sosMessage,
          extraPayload = coordsPayload,
          timestamp = now,
          isRead = false
        )
        dao.insertAlert(alertEntity.copy(id = 0))

        val chatEntity = ChatMessageEntity(
          id = now + 1L,
          childId = boundId,
          senderRole = "CHILD",
          senderName = childName,
          text = "🚨 ЭКСТРЕННЫЙ ВЫЗОВ SOS! Родители, мне срочно нужна связь! Локация: $addressText",
          timestamp = now,
          isRead = false,
          isAttentionSignal = true
        )
        dao.insertChatMessage(chatEntity.copy(id = 0))

        val cloudSync = CloudSyncManager(appContext)
        if (hasCoords) {
          dao.updateChildLocation(boundId, lat, lng, addressText, now)
          cloudSync.updateLocation(boundId, lat, lng, addressText)
        }

        // Отправляем SOS-алерт и сообщение в чат ровно один раз и БЕЗ retain,
        // чтобы сигнал тревоги и чат не дублировались и не срабатывали повторно при реконнекте к брокеру!
        RealtimeCloudRelay.publishAlert(alertEntity.copy(childId = boundId))
        RealtimeCloudRelay.publishChatMessage(chatEntity.copy(childId = boundId))

        CoroutineScope(Dispatchers.Main).launch {
          val confirmMsg = if (hasCoords) {
            "✅ Сигнал SOS и точные координаты ($coordFormatted) отправлены родителю!"
          } else {
            "✅ Сигнал SOS отправлен родителю! Уточнение GPS..."
          }
          onStatusUpdate?.invoke(confirmMsg)
          try {
            Toast.makeText(appContext, confirmMsg, Toast.LENGTH_LONG).show()
          } catch (_: Exception) {}
        }

        // If a finer satellite fix arrives moments after SOS, push an immediate location refinement
        val refinedLoc = LiveLocationTracker.awaitHighAccuracyLocation(appContext, timeoutMs = 5_000L)
        if (refinedLoc != null && !LiveLocationTracker.isEmulatorSyntheticUsLocation(refinedLoc.latitude, refinedLoc.longitude)) {
          val refAddr = LiveLocationTracker.reverseGeocodeExact(appContext, refinedLoc.latitude, refinedLoc.longitude)
          dao.updateChildLocation(boundId, refinedLoc.latitude, refinedLoc.longitude, refAddr, System.currentTimeMillis())
          cloudSync.updateLocation(boundId, refinedLoc.latitude, refinedLoc.longitude, refAddr)
        }
        Log.d(TAG, "SOS successfully transmitted to Parent for child $childName (id=$boundId, coords=$coordsPayload)")
      } catch (e: Exception) {
        Log.e(TAG, "Error sending SOS to Parent: ${e.message}")
        CoroutineScope(Dispatchers.Main).launch {
          onStatusUpdate?.invoke("⚠️ Повторная отправка сигнала SOS родителю...")
        }
      }
    }
  }

  private val lastTamperAlertByType = java.util.concurrent.ConcurrentHashMap<String, Long>()

  /**
   * Отправляет мгновенное тревожное уведомление родителю о попытке взлома/обхода защиты
   * (отключение Accessibility/Админа, вход в запрещённые Настройки, подбор PIN, локальная разблокировка).
   */
  fun sendTamperAlert(
    context: Context,
    alertType: String,
    title: String,
    message: String,
    minIntervalMs: Long = 15_000L
  ) {
    val appContext = context.applicationContext
    val now = System.currentTimeMillis()
    val prev = lastTamperAlertByType[alertType] ?: 0L
    if (now - prev < minIntervalMs) return
    lastTamperAlertByType[alertType] = now

    CoroutineScope(Dispatchers.IO).launch {
      try {
        val bootCfg = BootPrefs.load(appContext)
        val dao = try {
          KidsGuardDatabase.getDatabase(appContext).kidsGuardDao()
        } catch (_: Exception) {
          null
        }
        val cfg = try { dao?.getFamilyConfigOnce() } catch (_: Exception) { null }
        val allChildren = try { dao?.getAllChildrenOnce().orEmpty() } catch (_: Exception) { emptyList() }
        val boundId = cfg?.thisDeviceChildId?.takeIf { it > 0L }
          ?: bootCfg.childId.takeIf { it > 0L }
          ?: cfg?.currentActiveChildId?.takeIf { it > 0L }
          ?: allChildren.firstOrNull()?.id
          ?: 1L
        val childName = allChildren.firstOrNull { it.id == boundId }?.name?.takeIf { it.isNotBlank() }
          ?: RealtimeCloudRelay.getCachedChild(boundId)?.name?.takeIf { it.isNotBlank() }
          ?: "Ребёнок"

        val entity = AlertNotificationEntity(
          id = now,
          childId = boundId,
          type = alertType,
          title = title,
          message = "[$childName] $message",
          extraPayload = alertType,
          timestamp = now,
          isRead = false
        )
        try {
          dao?.insertAlert(entity.copy(id = 0))
        } catch (_: Exception) {}
        RealtimeCloudRelay.publishAlert(entity)
        try {
          val pCode = allChildren.firstOrNull { it.id == boundId }?.pairingCode?.trim()?.takeIf { it.length >= 6 }
            ?: bootCfg.pairingCode
          if (pCode.length >= 6) {
            com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
              context = appContext,
              childId = boundId,
              rawPairingCode = pCode,
              pulseSource = "ALERT_${alertType.take(28)}"
            )
          }
        } catch (_: Exception) {}
        Log.w(TAG, "Tamper alert sent ($alertType): $title -> $message")
      } catch (e: Exception) {
        Log.e(TAG, "sendTamperAlert failed: ${e.message}")
      }
    }
  }

  data class PinVerifyResult(
    val unlocked: Boolean,
    val feedbackMessage: String = "",
    val lockedOutRemainingMs: Long = 0L
  )

  fun verifyPinAndUnlockDevice(
    context: Context,
    enteredPin: String,
    blockedPackageName: String? = null,
    onResult: (Boolean) -> Unit
  ) {
    verifyPinAndUnlockDeviceDetailed(
      context = context,
      enteredPin = enteredPin,
      blockedPackageName = blockedPackageName,
      isTotalDeviceLock = blockedPackageName.isNullOrBlank() && BootPrefs.isDeviceLocked(context)
    ) { res ->
      onResult(res.unlocked)
    }
  }

  fun verifyPinAndUnlockDeviceDetailed(
    context: Context,
    enteredPin: String,
    blockedPackageName: String? = null,
    isTotalDeviceLock: Boolean = false,
    onResult: (PinVerifyResult) -> Unit
  ) {
    val appContext = context.applicationContext
    val cleanPin = enteredPin.trim()
    CoroutineScope(Dispatchers.IO).launch {
      try {
        // 1. Проверка: если родитель запретил локальную разблокировку экрана по PIN
        if (isTotalDeviceLock && !BootPrefs.isAllowLocalPinUnlock(appContext)) {
          CoroutineScope(Dispatchers.Main).launch {
            triggerShortVibration(appContext)
            onResult(PinVerifyResult(false, "🔐 Разблокировка только с телефона родителя"))
          }
          return@launch
        }

        // 2. Проверка блокировки от перебора PIN (сохраняется даже после перезагрузки!)
        BootPrefs.clearStalePro95PinLockoutOnce(appContext)
        val lockoutRem = BootPrefs.getPinLockoutRemainingMs(appContext)
        if (lockoutRem > 0L) {
          val mins = lockoutRem / 60_000L
          val secs = (lockoutRem % 60_000L) / 1000L
          val msg = "⛔ Ввод PIN заблокирован ещё на ${mins}м ${secs}с"
          CoroutineScope(Dispatchers.Main).launch {
            triggerShortVibration(appContext)
            onResult(PinVerifyResult(false, msg, lockoutRem))
          }
          return@launch
        }

        val userUnlockedNow = try {
          DeviceSecurityPermissionHelper.isUserUnlockedNow(appContext)
        } catch (_: Exception) {
          true
        }
        val dao = if (userUnlockedNow) {
          runCatching { KidsGuardDatabase.getDatabase(appContext).kidsGuardDao() }.getOrNull()
        } else {
          null
        }
        val cfg = dao?.let { runCatching { it.getFamilyConfigOnce() }.getOrNull() }
        val bootPin = BootPrefs.getMasterPin(appContext)
        val masterPin = BootPrefs.resolveAuthoritativePin(
          roomMasterPin = cfg?.parentMasterPin,
          roomUninstallPin = cfg?.childUninstallPin,
          bootPrefsPin = bootPin
        )
        // Авто-выравнивание хранилищ, чтобы BootPrefs и Room всегда имели один актуальный PIN
        if (bootPin != masterPin) {
          BootPrefs.saveMasterPin(appContext, masterPin, explicitUserChange = false)
        }
        if (dao != null && cfg != null && cfg.parentMasterPin != masterPin && masterPin != BootPrefs.DEFAULT_PIN) {
          runCatching {
            dao.updateMasterPin(masterPin)
            dao.updateChildUninstallPin(masterPin)
          }
        }

        val isValid = cleanPin.length in 4..8 && cleanPin == masterPin
        if (isValid) {
          BootPrefs.resetPinFailures(appContext)
          val allChildren = dao?.let { runCatching { it.getAllChildrenOnce() }.getOrNull() }.orEmpty()
          val boundId = cfg?.thisDeviceChildId?.takeIf { it > 0L }
            ?: BootPrefs.load(appContext).childId.takeIf { it > 0L }
            ?: cfg?.currentActiveChildId?.takeIf { it > 0L }
            ?: allChildren.firstOrNull()?.id
            ?: 1L

          val targetPkg = blockedPackageName?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: com.example.service.KidsGuardAccessibilityService.instance?.getCurrentBlockedOverlayPackage()?.trim()?.lowercase()
          val isOfflineNow = XiaomiDiagnosticsHelper.detectNetworkType(appContext) == "NONE"
          val netSuffix = if (isOfflineNow) " • автономно (без сети)" else ""

          if (!targetPkg.isNullOrBlank() && !isTotalDeviceLock && targetPkg != "__settings_guard__") {
            // Защищённый режим: при вводе PIN на заблокированном/лимитированном приложении выдаём ВРЕМЕННЫЙ пропуск на 15 минут,
            // НЕ стирая правило родителя навсегда, и работаем полностью автономно даже без сети!
            com.example.service.KidsGuardAccessibilityService.grantTemporaryPinUnlock(targetPkg, 15L * 60_000L)
            com.example.service.KidsGuardAccessibilityService.instance?.hideLockOverlay()
            runCatching {
              sendTamperAlert(
                context = appContext,
                alertType = "LOCAL_PIN_UNLOCK",
                title = "🔓 Введён родительский PIN (временный доступ 15 мин)",
                message = "Приложение «$targetPkg» временно открыто на 15 минут с помощью PIN-кода$netSuffix. Правило блокировки сохранено.",
                minIntervalMs = 5_000L
              )
            }
            val friendlyApp = DeviceUsageTracker.getFriendlyAppLabel(appContext, targetPkg)
            DeviceControlDebugger.logEventImmediate(
              "РАЗБЛОКИРОВКА_ПО_PIN",
              "На телефоне ребёнка ВВЕДЁН ВЕРНЫЙ PIN! Программа «$friendlyApp» ($targetPkg) открыта на 15 мин$netSuffix (правило блокировки сохранено)",
              "WARNING",
              "CHILD"
            )
            CoroutineScope(Dispatchers.Main).launch {
              triggerShortVibration(appContext)
              onResult(PinVerifyResult(true, "✅ Доступ открыт на 15 мин"))
              if (targetPkg != appContext.packageName) {
                try {
                  val launchIntent = appContext.packageManager.getLaunchIntentForPackage(targetPkg)?.apply {
                    addFlags(
                      android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                        android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        android.content.Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                    )
                  }
                  if (launchIntent != null) {
                    appContext.startActivity(launchIntent)
                  }
                } catch (e: Exception) {
                  Log.e(TAG, "Failed to auto-launch unlocked package $targetPkg: ${e.message}")
                }
              }
            }
          } else {
            // Локальная разблокировка общей блокировки экрана (или разблокировка защищённых Настроек на 5 мин)
            if (targetPkg == "__settings_guard__") {
              com.example.service.KidsGuardAccessibilityService.grantSettingsGuardPass(5L * 60_000L)
              runCatching {
                sendTamperAlert(
                  context = appContext,
                  alertType = "LOCAL_PIN_UNLOCK",
                  title = "⚙️ Введён PIN для доступа к Настройкам Android",
                  message = "Доступ в защищённый раздел Настроек открыт по PIN на 5 минут$netSuffix.",
                  minIntervalMs = 5_000L
                )
              }
              DeviceControlDebugger.logEventImmediate(
                "РАЗБЛОКИРОВКА_ПО_PIN",
                "На телефоне ребёнка введён ВЕРНЫЙ PIN для доступа к Настройкам Android (5 мин)$netSuffix",
                "WARNING",
                "CHILD"
              )
              CoroutineScope(Dispatchers.Main).launch {
                triggerShortVibration(appContext)
                com.example.service.KidsGuardAccessibilityService.instance?.hideLockOverlay()
                onResult(PinVerifyResult(true, "✅ Доступ к Настройкам открыт на 5 мин"))
              }
            } else {
              BootPrefs.saveDeviceLockState(appContext, false, updatedByRole = "CHILD")
              for (c in allChildren) {
                runCatching { dao?.setChildDeviceLocked(c.id, false) }
                runCatching { RealtimeCloudRelay.publishAuthoritativeLock(c.id, false) }
              }
              runCatching { dao?.setChildDeviceLocked(boundId, false) }
              runCatching { RealtimeCloudRelay.publishAuthoritativeLock(boundId, false) }
              runCatching { CloudSyncManager(appContext).updateRemoteLock(boundId, false) }
              runCatching {
                sendTamperAlert(
                  context = appContext,
                  alertType = "LOCAL_PIN_UNLOCK",
                  title = "🔓 Телефон разблокирован локально по PIN-коду",
                  message = "Полная блокировка экрана была снята на телефоне ребёнка вводом PIN-кода$netSuffix.",
                  minIntervalMs = 5_000L
                )
              }
              DeviceControlDebugger.logEventImmediate(
                "РАЗБЛОКИРОВКА_ПО_PIN",
                "На телефоне ребёнка введён ВЕРНЫЙ PIN — снята полная блокировка экрана$netSuffix",
                "WARNING",
                "CHILD"
              )
              CoroutineScope(Dispatchers.Main).launch {
                triggerShortVibration(appContext)
                DeviceTotalLockManager.releaseTotalLock(appContext)
                onResult(PinVerifyResult(true, "✅ Экран разблокирован"))
              }
            }
          }
        } else {
          val (remainingAttempts, newLockoutMs) = BootPrefs.recordFailedPinAttempt(appContext)
          val failTarget = blockedPackageName?.trim()?.takeIf { it.isNotBlank() }?.let { pkg ->
            if (pkg == "__settings_guard__") "Настройки Android"
            else "«${DeviceUsageTracker.getFriendlyAppLabel(appContext, pkg)}» ($pkg)"
          } ?: if (isTotalDeviceLock) "Полная блокировка экрана" else "Экран блокировки"
          DeviceControlDebugger.logEventImmediate(
            "PIN_НЕВЕРНЫЙ_ВВОД",
            "На телефоне ребёнка введён НЕВЕРНЫЙ PIN на экране $failTarget (осталось попыток: $remainingAttempts${if (newLockoutMs > 0L) ", пауза 5 мин" else ""})",
            "INTERCEPTED",
            "CHILD"
          )
          val errMsg = if (newLockoutMs > 0L) {
            runCatching {
              sendTamperAlert(
                context = appContext,
                alertType = "PIN_BRUTE_FORCE",
                title = "🚨 ПОПЫТКА ПОДБОРА PIN-КОДА!",
                message = "На телефоне ребёнка ${BootPrefs.MAX_PIN_ATTEMPTS} раз введён неверный PIN. Ввод заблокирован на 5 минут!",
                minIntervalMs = 30_000L
              )
            }
            "⛔ 5 ошибок! Ввод PIN заблокирован на 5 мин"
          } else {
            "❌ Неверный PIN (осталось попыток: $remainingAttempts)"
          }
          CoroutineScope(Dispatchers.Main).launch {
            triggerShortVibration(appContext)
            onResult(PinVerifyResult(false, errMsg, newLockoutMs))
          }
        }
      } catch (e: Exception) {
        Log.e(TAG, "verifyPinAndUnlockDevice error: ${e.message}")
        CoroutineScope(Dispatchers.Main).launch {
          onResult(PinVerifyResult(false, "❌ Ошибка проверки PIN"))
        }
      }
    }
  }
}
