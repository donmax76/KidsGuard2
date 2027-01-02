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
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
      val callbackToken = intent.getStringExtra(ApkUpdateInstaller.EXTRA_OTA_CALLBACK_TOKEN).orEmpty()
      val otherPkg = intent.getStringExtra(PackageInstaller.EXTRA_OTHER_PACKAGE_NAME) ?: ""

      // Pro 28 Security: Отклоняем любые поддельные внешние широковещательные пакеты ACTION_OTA_INSTALL_STATUS!
      if (!ApkUpdateInstaller.isAuthorizedOtaCallback(sessionId, callbackToken)) {
        Log.w(TAG, "Rejected unauthorized ACTION_OTA_INSTALL_STATUS broadcast (sessionId=$sessionId)")
        return
      }
      val statusName = decodePackageInstallerStatus(status)

      Log.i(TAG, "OTA PackageInstaller callback: sessionId=$sessionId, status=$status ($statusName), message='$statusMessage', otherPkg='$otherPkg'")
      DeviceControlDebugger.logEventImmediate(
        "OTA_INSTALL_STATUS",
        "Session #$sessionId -> $statusName ($status): $statusMessage",
        if (status == PackageInstaller.STATUS_SUCCESS) "SUCCESS" else if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) "INFO" else "ERROR",
        "CHILD"
      )

      when (status) {
        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
          // System requires confirmation dialog (when not provisioned as Device Owner);
          // launch it cleanly and let KidsGuardAccessibilityService auto-click installer & Play Protect!
          ApkUpdateInstaller.markOtaInstallWindowActive()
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
                ApkUpdateInstaller.dispatchForegroundConfirmIntent(confirmIntent)
                appContext.startActivity(confirmIntent)
              }
              Log.i(TAG, "Launched PackageInstaller STATUS_PENDING_USER_ACTION confirmation intent (viaA11y=$launchedViaA11y)")
            } catch (e: Exception) {
              Log.e(TAG, "Failed launching confirmIntent: ${e.message}", e)
              DeviceControlDebugger.logEventImmediate("OTA_CONFIRM_INTENT_ERROR", "Ошибка запуска окна подтверждения: ${e.message}", "ERROR", "CHILD")
              ApkUpdateInstaller.launchActionViewFallback(appContext)
            }
          } else {
            Log.w(TAG, "STATUS_PENDING_USER_ACTION had null EXTRA_INTENT; falling back to ACTION_VIEW")
            ApkUpdateInstaller.launchActionViewFallback(appContext)
          }
        }
        PackageInstaller.STATUS_SUCCESS -> {
          // Pro 47: Оставляем 20с защитное окно после успешной установки, чтобы экран завершения
          // «Готово / Открыть» у com.miui.global.packageinstaller не получил ложный блок Защиты настроек!
          ApkUpdateInstaller.markOtaInstallWindowActive(20_000L)
          com.example.util.ChildUpdatePromptOverlay.clearPendingReadyUpdate(appContext)
          Log.i(TAG, "OTA PackageInstaller STATUS_SUCCESS! Restoring child services & reporting new version.")
          val pendingResult = goAsync()
          restoreServicesAndNotifyParentAfterUpdate(
            appContext = appContext,
            isPackageReplacedOrSuccess = true,
            pendingResult = pendingResult
          )
        }
        else -> {
          ApkUpdateInstaller.clearOtaInstallWindow()
          val allowAutoFallback = ApkUpdateInstaller.shouldFallbackToActionViewOnInstallerFailure(status, statusMessage)
          val isVerifyAbort = ApkUpdateInstaller.isPlayProtectVerificationAbort(status, statusMessage)
          Log.e(
            TAG,
            "OTA PackageInstaller FAILED: status=$status ($statusName), msg='$statusMessage' (allowFallback=$allowAutoFallback, verifyAbort=$isVerifyAbort)"
          )
          val pendingResult = goAsync()
          notifyParentOfOtaError(appContext, status, statusName, statusMessage, pendingResult)
          if (allowAutoFallback) {
            ApkUpdateInstaller.launchActionViewFallback(appContext)
          } else {
            DeviceControlDebugger.logEvent(
              "OTA_ПРОВЕРКА_ПРЕРВАНА",
              "Установка прервана проверкой системы ($statusName). Показана карточка повтора без зацикливания.",
              "WARNING",
              "CHILD"
            )
            com.example.util.ChildUpdatePromptOverlay.showRetryAfterVerificationAbort(appContext)
          }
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
      action == Intent.ACTION_BATTERY_LOW ||
      action == Intent.ACTION_BATTERY_OKAY ||
      action == "android.os.action.POWER_SAVE_MODE_CHANGED" ||
      isSelfPackageReplaced

    if (isRecoveryEvent) {
      if (isSelfPackageReplaced) {
        // Pro 47: 20с окно для закрытия экрана «Приложение установлено» после MY_PACKAGE_REPLACED
        ApkUpdateInstaller.markOtaInstallWindowActive(20_000L)
      } else {
        ApkUpdateInstaller.clearOtaInstallWindow()
      }
      Log.i(TAG, "Recovery event ($action). Restoring Accessibility Service & 24/7 KidsGuard protection with v${BuildConfig.VERSION_NAME}.")

      // Всегда ставим персистентный системный JobScheduler (переживает 0% разряд и ждёт Wi-Fi/4G!)
      val bootCheck = com.example.util.BootPrefs.load(appContext)
      val isStorageUnlockedNow = action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
        com.example.util.DeviceSecurityPermissionHelper.isUserUnlockedNow(appContext)
      if (bootCheck.permanentHardwareRole == "CHILD" || bootCheck.role == "CHILD") {
        com.example.service.KidsGuardBootJobService.scheduleAll(appContext)
        KidsGuardWatchdogReceiver.scheduleWatchdog(appContext)
        if (bootCheck.pairingCode.length >= 6) {
          val bootCid = bootCheck.childId.takeIf { it > 0L } ?: 1L
          com.example.data.cloud.DirectP2pSocketEngine.updateBoundPairingCode(bootCheck.pairingCode)
          // Pro 24: НИКОГДА не открываем Firebase Firestore во время Direct Boot (до ввода ПИН-кода),
          // иначе SQLite-кэш Firebase падает с SQLiteCantOpenDatabaseException (code 14)!
          if (isStorageUnlockedNow) {
            com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(appContext, bootCid, bootCheck.pairingCode)
          }
        }
        if (isSelfPackageReplaced) {
          com.example.util.ChildUpdatePromptOverlay.clearPendingReadyUpdate(appContext)
        }
        if (isStorageUnlockedNow) {
          com.example.service.KidsGuardDnsFilterVpnService.startOrSyncIfPrepared(appContext)
        }
      }

      // Pro 28 Direct Boot Barrier: Любое событие ДО разблокировки хранилища (LOCKED_BOOT_COMPLETED,
      // POWER_CONNECTED, BATTERY_LOW и т.д.) НЕ имеет права обращаться к Room SQLite или CE SharedPreferences!
      if (!isStorageUnlockedNow) {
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
    receiverScope.launch {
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
        com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(boot.allowMobileData, "DIRECT_BOOT")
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
        // Pro 24: До ввода ПИН-кода (Direct Boot) не вызываем publishChildPong -> Firebase/Room SQLite.
        // Как только телефон разблокируется, сработают ACTION_USER_UNLOCKED и BOOT_COMPLETED.
        if (com.example.util.DeviceSecurityPermissionHelper.isUserUnlockedNow(appContext)) {
          com.example.data.cloud.RealtimeCloudRelay.publishChildPong(cid)
        }
        Log.i(TAG, "LOCKED_BOOT_COMPLETED: started child service from protected storage (childId=$cid, locked=${com.example.util.BootPrefs.isDeviceLocked(appContext)}, unlocked=${com.example.util.DeviceSecurityPermissionHelper.isUserUnlockedNow(appContext)})")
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

  private fun notifyParentOfOtaError(
    appContext: Context,
    status: Int,
    statusName: String,
    statusMessage: String,
    pendingResult: PendingResult? = null
  ) {
    receiverScope.launch {
      try {
        kotlinx.coroutines.withTimeoutOrNull(MAX_RECEIVER_GO_ASYNC_MS) {
          val dao = KidsGuardDatabase.getDatabase(appContext).kidsGuardDao()
          val cfg = dao.getFamilyConfigOnce()
          val cid = cfg?.thisDeviceChildId?.takeIf { it > 0L }
            ?: cfg?.currentActiveChildId?.takeIf { it > 0L }
            ?: 1L
          dao.setChildUpdatePending(cid, false)
          val isVerifyAbort = ApkUpdateInstaller.isPlayProtectVerificationAbort(status, statusMessage)
          val humanMsg = if (isVerifyAbort) {
            "Google Play Защита прервала проверку установки ($statusName). На телефоне ребёнка показана карточка «Повторить установку» с подсказкой («Подробнее» → «Всё равно установить»). Подробности: $statusMessage"
          } else {
            "При установке APK через PackageInstaller получен статус $statusName: $statusMessage"
          }
          val alert = AlertNotificationEntity(
            childId = cid,
            type = "OTA_INSTALL_ERROR",
            title = if (isVerifyAbort) "⚠️ Play Защита прервала обновление" else "⚠️ Диагностика OTA ($statusName)",
            message = humanMsg,
            extraPayload = BuildConfig.VERSION_NAME,
            timestamp = System.currentTimeMillis()
          )
          dao.insertAlert(alert)
          CloudSyncManager(appContext).sendAlert(alert)
        }
      } catch (e: Exception) {
        Log.w(TAG, "notifyParentOfOtaError failed: ${e.message}")
      } finally {
        try { pendingResult?.finish() } catch (_: Exception) {}
      }
    }
  }

  private fun restoreServicesAndNotifyParentAfterUpdate(
    appContext: Context,
    isPackageReplacedOrSuccess: Boolean,
    pendingResult: PendingResult? = null
  ) {
    // v3.3.37 Pro 13: Фиксируем факт реального фонового запуска этой версии (для автодетектора MIUI)
    com.example.util.BootPrefs.recordBackgroundStartupForVersion(
      appContext,
      BuildConfig.VERSION_CODE,
      if (isPackageReplacedOrSuccess) "MY_PACKAGE_REPLACED" else "BOOT_OR_RECOVERY"
    )
    // Мгновенно (< 20мс) поднимаем Foreground-службу с флагом postUpdateRecovery до запуска IO-корутины,
    // пока действует системное исключение BroadcastReceiver (MY_PACKAGE_REPLACED / BOOT_COMPLETED)!
    val fastBoot = com.example.util.BootPrefs.load(appContext)
    if (fastBoot.permanentHardwareRole == "CHILD" || fastBoot.role == "CHILD") {
      val fastChildId = fastBoot.childId.takeIf { it > 0L } ?: 1L
      com.example.data.cloud.DirectP2pSocketEngine.appContext = appContext
      com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(fastBoot.allowMobileData, "BOOT_FAST")
      if (fastBoot.pairingCode.length >= 6) {
        com.example.data.cloud.DirectP2pSocketEngine.updateBoundPairingCode(fastBoot.pairingCode)
      }
      DirectP2pSocketEngine.startEngine("CHILD", fastChildId)
      KidsGuardBackgroundService.start(
        appContext,
        fastChildId,
        enableProjectionFgs = shouldEnableProjectionOnBackgroundRecovery(),
        postUpdateRecovery = isPackageReplacedOrSuccess
      )
      KidsGuardWatchdogReceiver.scheduleWatchdog(appContext, 45_000L)
      com.example.service.KidsGuardBootJobService.scheduleAll(appContext)
    }

    receiverScope.launch {
      var wl: android.os.PowerManager.WakeLock? = null
      try {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        wl = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "KidsGuard:BootRestoreWake")?.apply {
          setReferenceCounted(false)
          // Строго < 5.5с (ниже 10-секундного ANR-порога BroadcastQueue на Android 12–16 / MIUI!)
          acquire(5_500L)
        }
      } catch (_: Exception) {}
      try {
        kotlinx.coroutines.withTimeoutOrNull(MAX_RECEIVER_GO_ASYNC_MS) {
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

            val bootChild = dao.getChildByIdOnce(childId) ?: dao.getAllChildrenOnce().firstOrNull()
            val resolvedCode = bootChild?.pairingCode?.trim()?.takeIf { it.length >= 6 }
              ?: com.example.util.BootPrefs.getPairingCode(appContext)
            if (resolvedCode.length >= 6) {
              com.example.util.BootPrefs.savePairingCode(appContext, resolvedCode)
            }
            // Pro 32: 4G/LTE никогда не включается автоматически при обновлении/загрузке — строго уважаем BootPrefs.
            val effectiveAllowMobile = com.example.util.BootPrefs.resolveAuthoritativeChildAllowMobileData(
              bootPrefsAllowMobile = bootCfg.allowMobileData,
              migratedForceEnableNow = false
            )
            if (bootChild != null && bootChild.allowMobileData != effectiveAllowMobile) {
              try { dao.updateChild(bootChild.copy(allowMobileData = effectiveAllowMobile)) } catch (_: Exception) {}
            }
            if (bootChild != null) {
              com.example.data.cloud.RealtimeCloudRelay.replaceCachedChildProfile(
                bootChild.copy(
                  pairingCode = if (resolvedCode.length >= 6) resolvedCode else bootChild.pairingCode,
                  isPaired = if (resolvedCode.length >= 6) true else bootChild.isPaired,
                  allowMobileData = effectiveAllowMobile
                )
              )
            }
            com.example.util.BootPrefs.save(
              context = appContext,
              role = "CHILD",
              childId = childId,
              allowMobileData = effectiveAllowMobile,
              familyId = config?.familyId.orEmpty(),
              permanentHardwareRole = "CHILD",
              masterPin = config?.parentMasterPin,
              pairingCode = resolvedCode.takeIf { it.length >= 6 }
            )

            com.example.util.CoreEngineHotUpdater.syncUnifiedBuildConfigVersion(appContext, childId)
            com.example.util.CoreEngineHotUpdater.setChildCoreVersionName(appContext, childId, unifiedBuildVer)
            com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeChildCoreVersion(childId, unifiedBuildVer)
            val apkVer = com.example.util.AppVersionInfo.installedApkVersion(appContext)

            com.example.data.cloud.DirectP2pSocketEngine.appContext = appContext
            DirectP2pSocketEngine.setAllowMobileData(effectiveAllowMobile, "BOOT_RESTORE")
            if (resolvedCode.length >= 6) {
              DirectP2pSocketEngine.updateBoundPairingCode(resolvedCode)
              com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(appContext, childId, resolvedCode, forceRestart = false)
              com.example.data.cloud.FirestoreCloudBridge.verifyOrRetryConnection(appContext, force = true)
            }
            DirectP2pSocketEngine.startEngine("CHILD", childId)
            DirectP2pSocketEngine.ensureChildLanServerRunning()

            dao.updateChildAppVersion(childId, apkVer)
            dao.setChildUpdatePending(childId, false)

            // Гарантируем, что фоновая служба запущена с актуальным childId и берёт на себя длинный сетевой прогрев (>10с)
            KidsGuardBackgroundService.start(
              appContext,
              childId,
              enableProjectionFgs = shouldEnableProjectionOnBackgroundRecovery(),
              postUpdateRecovery = isPackageReplacedOrSuccess
            )
            KidsGuardWatchdogReceiver.scheduleWatchdog(appContext, 45_000L)
            com.example.service.KidsGuardBootJobService.scheduleAll(appContext)

            // Восстанавливаем полную блокировку экрана, если телефон был заблокирован до обновления/перезагрузки
            val persistedLocked = com.example.util.BootPrefs.isDeviceLocked(appContext)
            val persistedLockTs = com.example.util.BootPrefs.getDeviceLockUpdatedAtMs(appContext)
            val shouldBeLocked = com.example.util.DeviceTotalLockManager.resolveEffectivePersistedLockState(
              authLocked = com.example.data.cloud.RealtimeCloudRelay.getAuthoritativeLock(childId)?.first,
              bootPrefsLocked = persistedLocked,
              bootPrefsUpdatedAtMs = persistedLockTs,
              roomDbLocked = bootChild?.isDeviceLocked == true
            )
            if (shouldBeLocked) {
              com.example.util.BootPrefs.saveDeviceLockState(appContext, true)
              com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(childId, true)
              dao.setChildDeviceLocked(childId, true)
              com.example.util.DeviceTotalLockManager.enforceTotalLock(
                appContext,
                com.example.util.BootPrefs.getDeviceLockReason(appContext)
              )
            } else if (bootChild?.isDeviceLocked == true && persistedLockTs > 0L) {
              dao.setChildDeviceLocked(childId, false)
            }

            if (DirectP2pSocketEngine.hasHealthyLiveWan(maxSilentMs = 95_000L)) {
              com.example.data.cloud.RealtimeCloudRelay.publishChildPong(childId)
            }
            Log.i(TAG, "Fast BootCompletedReceiver handoff done (<4s) for childId=$childId (apk=$apkVer, replaced=$isPackageReplacedOrSuccess)")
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

  companion object {
    internal const val MAX_RECEIVER_GO_ASYNC_MS = 3_800L

    private val receiverExceptionHandler = CoroutineExceptionHandler { _, t ->
      Log.e(TAG, "Recovered BootCompletedReceiver coroutine error: ${t.message}", t)
    }
    private val receiverScope = CoroutineScope(
      SupervisorJob() + Dispatchers.IO.limitedParallelism(2) + receiverExceptionHandler
    )

    /**
     * На Android 14–16 после замены APK (MY_PACKAGE_REPLACED) или перезагрузки токен MediaProjection
     * никогда не сохраняется, поэтому фоновое восстановление обязано стартовать только с SPECIAL_USE FGS.
     */
    internal fun shouldEnableProjectionOnBackgroundRecovery(): Boolean = false
  }
}
