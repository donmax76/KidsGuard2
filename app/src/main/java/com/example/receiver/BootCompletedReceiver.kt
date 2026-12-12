package com.example.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import com.example.BuildConfig
import com.example.data.cloud.CloudSyncManager
import com.example.data.cloud.DirectP2pSocketEngine
import com.example.data.local.KidsGuardDatabase
import com.example.data.model.AlertNotificationEntity
import com.example.service.KidsGuardAccessibilityService
import com.example.service.KidsGuardBackgroundService
import com.example.service.LockOverlayService
import com.example.ui.screens.ChildLockScreenActivity
import com.example.util.ApkUpdateInstaller
import com.example.util.DeviceBatteryUtil
import com.example.util.DeviceControlDebugger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val TAG = "KidsGuardBootReceiver"

class BootCompletedReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val action = intent.action ?: return
    val appContext = context.applicationContext

    // 1. Handle PackageInstaller Session Callback for Background Silent OTA Update
    if (action == ApkUpdateInstaller.ACTION_OTA_INSTALL_STATUS) {
      val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
      val statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "no message"
      val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
      val otherPkg = intent.getStringExtra(PackageInstaller.EXTRA_OTHER_PACKAGE_NAME) ?: ""
      val statusName = decodePackageInstallerStatus(status)

      Log.i(TAG, "OTA PackageInstaller callback: sessionId=$sessionId, status=$status ($statusName), message='$statusMessage', otherPkg='$otherPkg'")
      DeviceControlDebugger.logEvent(
        "OTA_INSTALL_STATUS",
        "Session #$sessionId -> $statusName ($status): $statusMessage",
        if (status == PackageInstaller.STATUS_SUCCESS) "SUCCESS" else if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) "INFO" else "ERROR"
      )

      when (status) {
        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
          // System requires confirmation dialog (when not provisioned as Device Owner);
          // launch it cleanly and let KidsGuardAccessibilityService auto-click "Обновить"/"Установить" in <250ms!
          ApkUpdateInstaller.isInstallingUpdate = true
          val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
          } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
          }
          if (confirmIntent != null) {
            try {
              // Ensure no overlay blocks the PackageInstaller button (Android tapjacking protection)
              LockOverlayService.stop(appContext)
              confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
              ApkUpdateInstaller.showInstallReadyNotification(appContext, confirmIntent)
              val a11ySvc = KidsGuardAccessibilityService.instance
              val launchedViaA11y = a11ySvc?.launchInstallerIntentFromAccessibility(confirmIntent) == true
              if (!launchedViaA11y) {
                a11ySvc?.prepareForSilentUpdate()
                appContext.startActivity(confirmIntent)
              }
              Log.i(TAG, "Launched PackageInstaller STATUS_PENDING_USER_ACTION confirmation intent (viaA11y=$launchedViaA11y)")
            } catch (e: Exception) {
              Log.e(TAG, "Failed launching confirmIntent: ${e.message}", e)
              DeviceControlDebugger.logEvent("OTA_CONFIRM_INTENT_ERROR", "Ошибка запуска окна подтверждения: ${e.message}", "ERROR")
              ApkUpdateInstaller.launchActionViewFallback(appContext)
            }
          } else {
            Log.w(TAG, "STATUS_PENDING_USER_ACTION had null EXTRA_INTENT; falling back to ACTION_VIEW")
            ApkUpdateInstaller.launchActionViewFallback(appContext)
          }
        }
        PackageInstaller.STATUS_SUCCESS -> {
          ApkUpdateInstaller.isInstallingUpdate = false
          com.example.util.ChildUpdatePromptOverlay.clearPendingReadyUpdate(appContext)
          Log.i(TAG, "OTA PackageInstaller STATUS_SUCCESS! Restoring child services & reporting new version.")
          restoreServicesAndNotifyParentAfterUpdate(appContext, isPackageReplacedOrSuccess = true)
        }
        else -> {
          ApkUpdateInstaller.isInstallingUpdate = false
          Log.e(TAG, "OTA PackageInstaller FAILED: status=$status ($statusName), msg='$statusMessage' -> Falling back to ACTION_VIEW installer")
          notifyParentOfOtaError(appContext, statusName, statusMessage)
          ApkUpdateInstaller.launchActionViewFallback(appContext)
        }
      }
      return
    }

    // 2. Handle Device Boot, In-Place APK Replacement, direct-boot unlock, power/charge
    //    recovery and battery-saver exit — всё, что должно «ожить» после глубокого разряда.
    val isSelfPackageReplaced = action == Intent.ACTION_MY_PACKAGE_REPLACED ||
      (action == Intent.ACTION_PACKAGE_REPLACED && intent.data?.schemeSpecificPart == appContext.packageName)

    val isRecoveryEvent = action == Intent.ACTION_BOOT_COMPLETED ||
      action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
      action == "android.intent.action.QUICKBOOT_POWERON" ||
      action == "com.htc.intent.action.QUICKBOOT_POWERON" ||
      action == Intent.ACTION_REBOOT ||
      action == Intent.ACTION_USER_UNLOCKED ||
      action == Intent.ACTION_USER_PRESENT ||
      action == Intent.ACTION_POWER_CONNECTED ||
      action == Intent.ACTION_POWER_DISCONNECTED ||
      action == Intent.ACTION_BATTERY_OKAY ||
      action == "android.os.action.POWER_SAVE_MODE_CHANGED" ||
      isSelfPackageReplaced

    if (isRecoveryEvent) {
      ApkUpdateInstaller.isInstallingUpdate = false
      Log.i(TAG, "Recovery event ($action). Restoring Accessibility Service & 24/7 KidsGuard protection with v${BuildConfig.VERSION_NAME}.")

      // Всегда ставим персистентный системный JobScheduler (переживает 0% разряд и ждёт Wi-Fi/4G!)
      val bootCheck = com.example.util.BootPrefs.load(appContext)
      if (bootCheck.permanentHardwareRole == "CHILD" || bootCheck.role == "CHILD") {
        com.example.service.KidsGuardBootJobService.scheduleAll(appContext)
        KidsGuardWatchdogReceiver.scheduleWatchdog(appContext)
        if (isSelfPackageReplaced) {
          com.example.util.ChildUpdatePromptOverlay.clearPendingReadyUpdate(appContext)
        } else if (action == Intent.ACTION_USER_PRESENT || action == Intent.ACTION_USER_UNLOCKED) {
          // Если родитель прислал обновление пока экран был выключен — сразу открываем окно «Обновить сейчас»!
          com.example.util.ChildUpdatePromptOverlay.showIfPendingOnUnlock(appContext)
        }
        if (action != Intent.ACTION_LOCKED_BOOT_COMPLETED) {
          com.example.service.KidsGuardDnsFilterVpnService.startOrSyncIfPrepared(appContext)
        }
      }

      // LOCKED_BOOT_COMPLETED приходит ДО ввода ПИН-кода: Room ещё недоступен.
      // Поднимаем только то, что читается из Device Protected Storage, удерживая процесс через goAsync().
      if (action == Intent.ACTION_LOCKED_BOOT_COMPLETED) {
        val pendingResult = goAsync()
        startChildFromProtectedStorage(appContext, pendingResult)
        return
      }

      // Immediately restore/rebind Accessibility Service after reboot/OTA/recovery
      val a11yRestored = com.example.util.DeviceSecurityPermissionHelper.restoreAccessibilityServiceAfterOta(appContext)

      DeviceControlDebugger.logEvent(
        if (isSelfPackageReplaced) "АВТООБНОВЛЕНИЕ_ЗАВЕРШЕНО" else "ВОССТАНОВЛЕНИЕ_СЛУЖБ",
        if (isSelfPackageReplaced) {
          "Пакет KidsGuard успешно обновлён до v${BuildConfig.VERSION_NAME} (Accessibility=${if (a11yRestored) "АКТИВЕН" else "ПЕРЕЗАПУСК"}). Все службы перезапущены."
        } else {
          "Событие $action. Восстановление служб защиты v${BuildConfig.VERSION_NAME}..."
        },
        "SUCCESS"
      )
      val pendingResult = goAsync()
      restoreServicesAndNotifyParentAfterUpdate(
        appContext = appContext,
        isPackageReplacedOrSuccess = isSelfPackageReplaced,
        pendingResult = pendingResult
      )
    }
  }

  /** Direct Boot: старт сервиса и тихого сокета без Room (из device-protected prefs) с удержанием процесса через goAsync(). */
  private fun startChildFromProtectedStorage(
    appContext: Context,
    pendingResult: PendingResult? = null
  ) {
    CoroutineScope(Dispatchers.IO).launch {
      var wl: android.os.PowerManager.WakeLock? = null
      try {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        wl = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "KidsGuard:DirectBootWake")?.apply {
          setReferenceCounted(false)
          acquire(6_500L)
        }
      } catch (_: Exception) {}
      try {
        val boot = com.example.util.BootPrefs.load(appContext)
        if (boot.role != "CHILD" && boot.permanentHardwareRole != "CHILD") return@launch
        val cid = boot.childId.takeIf { it > 0L } ?: 1L
        com.example.data.cloud.DirectP2pSocketEngine.appContext = appContext
        com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(boot.allowMobileData)
        DirectP2pSocketEngine.startEngine("CHILD", cid)
        DirectP2pSocketEngine.ensureConnectedAndWake()
        KidsGuardBackgroundService.start(appContext, cid, enableProjectionFgs = false)
        KidsGuardWatchdogReceiver.scheduleWatchdog(appContext)
        com.example.service.KidsGuardBootJobService.scheduleAll(appContext)
        if (com.example.util.BootPrefs.isDeviceLocked(appContext)) {
          com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(cid, true)
          LockOverlayService.start(appContext)
        }
        kotlinx.coroutines.delay(1_800L)
        com.example.data.cloud.RealtimeCloudRelay.publishChildPong(cid)
        Log.i(TAG, "LOCKED_BOOT_COMPLETED: started child service from protected storage (childId=$cid, locked=${com.example.util.BootPrefs.isDeviceLocked(appContext)})")
      } catch (e: Exception) {
        Log.e(TAG, "startChildFromProtectedStorage error: ${e.message}")
      } finally {
        try { if (wl?.isHeld == true) wl.release() } catch (_: Exception) {}
        try { pendingResult?.finish() } catch (_: Exception) {}
      }
    }
  }

  private fun decodePackageInstallerStatus(status: Int): String = when (status) {
    PackageInstaller.STATUS_PENDING_USER_ACTION -> "STATUS_PENDING_USER_ACTION"
    PackageInstaller.STATUS_SUCCESS -> "STATUS_SUCCESS"
    PackageInstaller.STATUS_FAILURE -> "STATUS_FAILURE"
    PackageInstaller.STATUS_FAILURE_BLOCKED -> "STATUS_FAILURE_BLOCKED"
    PackageInstaller.STATUS_FAILURE_ABORTED -> "STATUS_FAILURE_ABORTED"
    PackageInstaller.STATUS_FAILURE_INVALID -> "STATUS_FAILURE_INVALID"
    PackageInstaller.STATUS_FAILURE_CONFLICT -> "STATUS_FAILURE_CONFLICT"
    PackageInstaller.STATUS_FAILURE_STORAGE -> "STATUS_FAILURE_STORAGE"
    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "STATUS_FAILURE_INCOMPATIBLE"
    else -> "STATUS_UNKNOWN_$status"
  }

  private fun notifyParentOfOtaError(appContext: Context, statusName: String, statusMessage: String) {
    CoroutineScope(Dispatchers.IO).launch {
      try {
        val dao = KidsGuardDatabase.getDatabase(appContext).kidsGuardDao()
        val cfg = dao.getFamilyConfigOnce()
        val cid = cfg?.thisDeviceChildId?.takeIf { it > 0L }
          ?: cfg?.currentActiveChildId?.takeIf { it > 0L }
          ?: 1L
        dao.setChildUpdatePending(cid, false)
        val alert = AlertNotificationEntity(
          childId = cid,
          type = "OTA_INSTALL_ERROR",
          title = "⚠️ Диагностика OTA ($statusName)",
          message = "При установке APK через PackageInstaller получен статус $statusName: $statusMessage",
          extraPayload = BuildConfig.VERSION_NAME,
          timestamp = System.currentTimeMillis()
        )
        dao.insertAlert(alert)
        CloudSyncManager(appContext).sendAlert(alert)
      } catch (e: Exception) {
        Log.w(TAG, "notifyParentOfOtaError failed: ${e.message}")
      }
    }
  }

  private fun restoreServicesAndNotifyParentAfterUpdate(
    appContext: Context,
    isPackageReplacedOrSuccess: Boolean,
    pendingResult: PendingResult? = null
  ) {
    CoroutineScope(Dispatchers.IO).launch {
      var wl: android.os.PowerManager.WakeLock? = null
      try {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        wl = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "KidsGuard:BootRestoreWake")?.apply {
          setReferenceCounted(false)
          acquire(9_000L)
        }
      } catch (_: Exception) {}
      try {
        // 0. Always synchronize unified BuildConfig.VERSION_NAME across CoreEngineHotUpdater & restore Accessibility
        val unifiedBuildVer = com.example.util.CoreEngineHotUpdater.syncUnifiedBuildConfigVersion(appContext)
        com.example.util.DeviceSecurityPermissionHelper.restoreAccessibilityServiceAfterOta(appContext)
        com.example.util.ScreenShotManager.restorePersistentLiveStreamState(appContext)

        val database = KidsGuardDatabase.getDatabase(appContext)
        val dao = database.kidsGuardDao()
        val bootCfg = com.example.util.BootPrefs.load(appContext)
        var config = dao.getFamilyConfigOnce()
        if (bootCfg.permanentHardwareRole == "CHILD" && config != null && config.selectedRole != "CHILD") {
          dao.setDeviceRole("CHILD")
          config = config.copy(selectedRole = "CHILD")
        }

        if ((config != null && config.selectedRole == "CHILD") || bootCfg.permanentHardwareRole == "CHILD") {
          val childId = config?.thisDeviceChildId?.takeIf { it > 0 }
            ?: bootCfg.childId.takeIf { it > 0 }
            ?: config?.currentActiveChildId?.takeIf { it > 0 }
            ?: dao.getAllChildrenOnce().firstOrNull()?.id
            ?: 1L

          // Обновляем device-protected boot-конфиг и кэш кода пары для мгновенного фонового соединения без открытия окна приложения
          val bootChild = dao.getChildByIdOnce(childId) ?: dao.getAllChildrenOnce().firstOrNull()
          try {
            val resolvedCode = bootChild?.pairingCode?.trim()?.takeIf { it.length >= 6 }
              ?: com.example.util.BootPrefs.getPairingCode(appContext)
            if (resolvedCode.length >= 6) {
              com.example.util.BootPrefs.savePairingCode(appContext, resolvedCode)
            }
            if (bootChild != null) {
              com.example.data.cloud.RealtimeCloudRelay.replaceCachedChildProfile(
                if (resolvedCode.length >= 6 && bootChild.pairingCode != resolvedCode) {
                  bootChild.copy(pairingCode = resolvedCode, isPaired = true)
                } else {
                  bootChild
                }
              )
            }
            com.example.util.BootPrefs.save(
              context = appContext,
              role = "CHILD",
              childId = childId,
              allowMobileData = bootChild?.allowMobileData ?: bootCfg.allowMobileData,
              familyId = config?.familyId.orEmpty(),
              permanentHardwareRole = "CHILD",
              masterPin = config?.parentMasterPin
            )
          } catch (_: Exception) {}

          com.example.util.CoreEngineHotUpdater.syncUnifiedBuildConfigVersion(appContext, childId)
          com.example.util.CoreEngineHotUpdater.setChildCoreVersionName(appContext, childId, unifiedBuildVer)
          com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeChildCoreVersion(childId, unifiedBuildVer)
          val apkVer = com.example.util.AppVersionInfo.installedApkVersion(appContext)

          Log.i(TAG, "Child device restored on boot/update for Child ID: $childId (unifiedVer=$unifiedBuildVer, apk=$apkVer)")

          // 1. Ensure P2P Socket Engine is running in CHILD role and wakes immediately
          com.example.data.cloud.DirectP2pSocketEngine.appContext = appContext
          DirectP2pSocketEngine.startEngine("CHILD", childId)
          DirectP2pSocketEngine.ensureConnectedAndWake()

          // 2. Update local DB version & clear updatePending flag
          dao.updateChildAppVersion(childId, apkVer)
          dao.setChildUpdatePending(childId, false)

          // 3. Restart 24/7 Background service immediately with all persisted permissions (without opening any Settings screens!)
          val liveStreamEnabled = com.example.util.ScreenShotManager.isLiveStreamEnabled(appContext)
          KidsGuardBackgroundService.start(appContext, childId, enableProjectionFgs = liveStreamEnabled)
          KidsGuardWatchdogReceiver.scheduleWatchdog(appContext)

          // 4. Push updated APK version, battery, PONG, and initial screen image to Parent phone
          try {
            val cloudSync = CloudSyncManager(appContext)
            cloudSync.syncChildAppVersion(childId, apkVer)
            val batt = DeviceBatteryUtil.getAccurateBatteryPercentage(appContext)
            dao.updateChildBattery(childId, batt)
            cloudSync.upsertBatteryLevel(childId, batt)

            val child = dao.getChildByIdOnce(childId) ?: bootChild
            if (child != null) {
              val updatedChild = child.copy(
                appVersion = unifiedBuildVer,
                updatePending = false,
                batteryLevel = batt
              )
              com.example.data.cloud.RealtimeCloudRelay.replaceCachedChildProfile(updatedChild)
              cloudSync.upsertChildProfile(updatedChild)
            }
            com.example.data.cloud.RealtimeCloudRelay.publishChildPong(childId)

            if (isPackageReplacedOrSuccess) {
              val childName = child?.name ?: "Ребёнок #$childId"
              val alert = AlertNotificationEntity(
                childId = childId,
                type = "REMOTE_UPDATE_COMPLETED",
                title = "✅ Обновление установлено у «$childName»",
                message = "Устройство «$childName» обновилось до актуальной версии v$unifiedBuildVer (MDM). Спец. возможности и службы родительского контроля восстановлены автоматически.",
                extraPayload = unifiedBuildVer,
                timestamp = System.currentTimeMillis()
              )
              dao.insertAlert(alert)
              cloudSync.sendAlert(alert)
            }
          } catch (e: Exception) {
            Log.e(TAG, "Cloud sync after update error: ${e.message}")
          }

          // 5. Re-enforce lock if device was locked prior to reboot/update (BootPrefs timestamp takes precedence over stale Room DB!)
          val child = dao.getChildByIdOnce(childId)
          val persistedLocked = com.example.util.BootPrefs.isDeviceLocked(appContext)
          val persistedLockTs = com.example.util.BootPrefs.getDeviceLockUpdatedAtMs(appContext)
          val shouldBeLocked = com.example.util.DeviceTotalLockManager.resolveEffectivePersistedLockState(
            authLocked = com.example.data.cloud.RealtimeCloudRelay.getAuthoritativeLock(childId)?.first,
            bootPrefsLocked = persistedLocked,
            bootPrefsUpdatedAtMs = persistedLockTs,
            roomDbLocked = child?.isDeviceLocked == true
          )
          if (shouldBeLocked) {
            Log.w(TAG, "Child device was locked prior to reboot/update (db=${child?.isDeviceLocked}, bootPrefs=$persistedLocked)! Enforcing lock immediately.")
            com.example.util.BootPrefs.saveDeviceLockState(appContext, true)
            com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(childId, true)
            dao.setChildDeviceLocked(childId, true)
            DeviceControlDebugger.logEvent("БЛОКИРОВКА_ПОСЛЕ_РЕБУТА", "Телефон был заблокирован! Замок наложен сразу при старте.", "BLOCKED")
            com.example.util.DeviceTotalLockManager.enforceTotalLock(
              appContext,
              com.example.util.BootPrefs.getDeviceLockReason(appContext)
            )
          } else if (child?.isDeviceLocked == true && persistedLockTs > 0L) {
            dao.setChildDeviceLocked(childId, false)
          }

          // 6. Second-pass Accessibility watchdog, persisted JobScheduler & immediate screen capture so parent gets image right away
          com.example.service.KidsGuardBootJobService.scheduleAll(appContext)
          kotlinx.coroutines.delay(1500L)
          if (KidsGuardAccessibilityService.instance == null) {
            Log.w(TAG, "AccessibilityService not yet bound 1.5s after OTA/boot; running second-pass restoreAccessibilityServiceAfterOta")
            com.example.util.DeviceSecurityPermissionHelper.restoreAccessibilityServiceAfterOta(appContext)
          }
          com.example.data.cloud.RealtimeCloudRelay.publishChildPong(childId)
          KidsGuardAccessibilityService.instance?.triggerImmediateCaptureNow()
          kotlinx.coroutines.delay(2500L)
          com.example.data.cloud.RealtimeCloudRelay.publishChildPong(childId)
          KidsGuardAccessibilityService.instance?.triggerImmediateCaptureNow()

          // Если MIUI / Android отключил или не привязал Accessibility после перезагрузки/разряда — сразу уведомляем родителя!
          if (KidsGuardAccessibilityService.instance == null) {
            val oemHint = if (com.example.util.DeviceSecurityPermissionHelper.isXiaomiDevice()) {
              "На Xiaomi/MIUI включите «Автозапуск в фоне» и «Контроль активности → Нет ограничений», затем включите «Спец. возможности» для KidsGuard."
            } else {
              "Включите «Спец. возможности» для KidsGuard в настройках телефона ребёнка."
            }
            com.example.util.SosEmergencySender.sendTamperAlert(
              context = appContext,
              alertType = "TAMPER_A11Y_RESET_AFTER_BOOT",
              title = "⚠️ После перезагрузки отключены «Спец. возможности»",
              message = "Телефон ребёнка вышел на связь после перезагрузки/разряда, но система отключила службу «Спец. возможности». $oemHint",
              minIntervalMs = 10L * 60L * 1000L
            )
          }
        }
      } catch (e: Exception) {
        Log.e(TAG, "Error handling boot/update restore: ${e.message}")
      } finally {
        try { if (wl?.isHeld == true) wl.release() } catch (_: Exception) {}
        try { pendingResult?.finish() } catch (_: Exception) {}
      }
    }
  }
}
