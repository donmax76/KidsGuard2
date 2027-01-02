package com.example

import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import com.example.data.local.KidsGuardDatabase
import com.example.service.KidsGuardBackgroundService
import com.example.service.LockOverlayService
import com.example.ui.MainScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.theme.Slate950
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
  private val locationPermissionLauncher = registerForActivityResult(
    androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
  ) {
    syncServicesWithCurrentRole()
  }

  override fun attachBaseContext(newBase: android.content.Context) {
    val res = newBase.resources
    val config = android.content.res.Configuration(res.configuration)
    var changed = false
    if (config.fontScale != 1.0f) {
      config.fontScale = 1.0f
      changed = true
    }
    val dm = res.displayMetrics
    val shortPx = minOf(dm.widthPixels, dm.heightPixels)
    val shortDp = minOf(config.screenWidthDp, config.screenHeightDp)
    if (shortPx > 0 && shortDp in 1..388) {
      val targetDpi = ((shortPx / 392f) * 160f).toInt().coerceIn(220, dm.densityDpi)
      if (config.densityDpi != targetDpi) {
        config.densityDpi = targetDpi
        changed = true
      }
    }
    val contextToUse = if (changed) newBase.createConfigurationContext(config) else newBase
    super.attachBaseContext(contextToUse)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      window.attributes = window.attributes.apply {
        layoutInDisplayCutoutMode =
          android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
      }
    }
    com.example.util.ScreenShotManager.restorePersistentLiveStreamState(applicationContext)
    handleSessionInstallerIntent(intent)
    applyRecentsExclusionFromBootPrefs()

    lifecycleScope.launch {
      com.example.util.ApkUpdateInstaller.pendingForegroundConfirmIntent.collect { confirmIntent ->
        try {
          confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
          startActivity(confirmIntent)
        } catch (_: Exception) {}
      }
    }

    if (!com.example.location.LiveLocationTracker.isEmulator()) {
      syncServicesWithCurrentRole()
    }

    setContent {
      MyApplicationTheme(darkTheme = true) {
        Surface(
          modifier = Modifier.fillMaxSize(),
          color = Slate950
        ) {
          MainScreen()
        }
      }
    }
  }

  private fun applyRecentsExclusionFromBootPrefs() {
    try {
      val boot = com.example.util.BootPrefs.load(applicationContext)
      val exclude = shouldExcludeTaskFromRecents(boot.role, boot.permanentHardwareRole)
      applyRecentsExclusion(exclude)
    } catch (_: Exception) {}
  }

  private fun applyRecentsExclusion(exclude: Boolean) {
    try {
      val am = getSystemService(android.content.Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return
      am.appTasks?.forEach { task ->
        try {
          task.setExcludeFromRecents(exclude)
        } catch (_: Exception) {}
      }
    } catch (_: Exception) {}
  }

  fun requestChildLocationPermissionsIfNeeded() {
    if (com.example.location.LiveLocationTracker.isEmulator()) return
    val hasLoc = com.example.util.DeviceSecurityPermissionHelper.hasLocationPermission(this)
    if (!hasLoc) {
      try {
        locationPermissionLauncher.launch(
          arrayOf(
            android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.ACCESS_COARSE_LOCATION
          )
        )
      } catch (_: Exception) {}
    }
  }

  override fun onResume() {
    super.onResume()
    applyRecentsExclusionFromBootPrefs()
    com.example.util.ScreenShotManager.restorePersistentLiveStreamState(applicationContext)
    if (!com.example.location.LiveLocationTracker.isEmulator()) {
      syncServicesWithCurrentRole()
      requestPowerStatsOnce()
    }
  }

  override fun onPause() {
    applyRecentsExclusionFromBootPrefs()
    super.onPause()
  }

  companion object {
    /**
     * Pro 49: На Xiaomi HyperOS 3 скрытие карточки из Недавних (`setExcludeFromRecents(true)`)
     * мешало закрепить KidsGuard системным замком 🔒 в Recents (белый список `ProcessManager.lockedApps`,
     * который защищает от заморозки cgroup Millet), но при этом не мешало смахиванию из активного окна.
     * Оставляем карточку доступной для закрепления замком 🔒 на всех устройствах.
     */
    internal fun shouldExcludeTaskFromRecents(
      role: String?,
      permanentHardwareRole: String?
    ): Boolean {
      return false
    }
  }

  /**
   * v3.3.37 Pro 15: При открытии/возврате приложения родителя спустя 30-60 минут:
   * 1) Гидратируем кэш присутствия с диска и подписываемся на Firebase Firestore (основной канал 24/7);
   * 2) Гарантируем старт движка PARENT и прогрев кэша детей;
   * 3) Проверяем здоровье MQTT-брокеров (резервный быстрый канал) и отправляем залп PING (WAKE) + запрос статистики энергии.
   */
  private fun requestPowerStatsOnce() {
    lifecycleScope.launch(Dispatchers.IO) {
      try {
        val dao = KidsGuardDatabase.getDatabase(applicationContext).kidsGuardDao()
        val cfg = dao.getFamilyConfigOnce()
        if (cfg?.selectedRole != "PARENT") return@launch

        val allChildren = dao.getAllChildrenOnce()

        com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
        com.example.data.cloud.ChildPowerStats.hydrateFromDisk(applicationContext)
        com.example.data.cloud.RealtimeCloudRelay.hydrateParentPresenceFromDisk(applicationContext)
        com.example.data.cloud.RealtimeCloudRelay.hydrateParentOneTimeAllowsFromDisk(applicationContext)
        com.example.data.cloud.DirectP2pSocketEngine.startEngine("PARENT")
        com.example.data.cloud.RealtimeCloudRelay.hydrateCacheFromLocalDbIfEmpty()

        com.example.data.cloud.FirestoreCloudBridge.verifyOrRetryConnection(applicationContext, force = false)
        allChildren.forEach { child ->
          val code = child.pairingCode.trim()
          if (code.length >= 6) {
            com.example.data.cloud.FirestoreCloudBridge.startParentPresenceListener(
              applicationContext,
              child.id,
              code
            )
          }
        }

        val childId = cfg.currentActiveChildId.takeIf { it > 0L }
          ?: allChildren.firstOrNull()?.id
          ?: return@launch

        val brokersHealthy =
          com.example.data.cloud.DirectP2pSocketEngine.hasHealthyChildCompatibleWan(maxSilentMs = 60_000L) &&
            com.example.data.cloud.DirectP2pSocketEngine.areAllChildBrokerFamiliesHealthy(maxSilentMs = 90_000L)
        if (!brokersHealthy) {
          com.example.data.cloud.DirectP2pSocketEngine.probeOrReconnectWanForWake(
            maxProbeWaitMs = 2_500L,
            maxReconnectWaitMs = 6_000L
          )
        } else {
          com.example.data.cloud.DirectP2pSocketEngine.ensureConnectedAndWake()
        }

        val cloud = com.example.data.cloud.CloudSyncManager(applicationContext)
        cloud.sendRemoteCommand(childId, "PING", "WAKE")
        cloud.sendRemoteCommand(childId, "REQUEST_POWER_STATS", "1")
        com.example.data.cloud.DirectP2pSocketEngine.scanLocalWifiSubnetForChild(childId, force = false)

        kotlinx.coroutines.delay(2_500L)
        cloud.sendRemoteCommand(childId, "PING", "WAKE_CONFIRM")
      } catch (_: Exception) {}
    }
  }

  private fun syncServicesWithCurrentRole() {
    lifecycleScope.launch(Dispatchers.IO) {
      try {
        val dao = KidsGuardDatabase.getDatabase(applicationContext).kidsGuardDao()
        val cfg = dao.getFamilyConfigOnce()
        val bootCfg = com.example.util.BootPrefs.load(applicationContext)
        val isChildPhone = cfg?.selectedRole == "CHILD" || bootCfg.permanentHardwareRole == "CHILD"
        runOnUiThread { applyRecentsExclusion(isChildPhone) }
        if (isChildPhone) {
          val childId = cfg?.thisDeviceChildId?.takeIf { it > 0 }
            ?: bootCfg.childId.takeIf { it > 0 }
            ?: cfg?.currentActiveChildId?.takeIf { it > 0 }
            ?: 1L
          val resolvedCode = dao.getChildByIdOnce(childId)?.pairingCode?.trim()?.takeIf { it.length >= 6 }
            ?: com.example.util.BootPrefs.getPairingCode(applicationContext)
          com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
          com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(bootCfg.allowMobileData, "CHILD_ACTIVITY_OPEN")
          if (resolvedCode.length >= 6) {
            com.example.util.BootPrefs.savePairingCode(applicationContext, resolvedCode)
            com.example.data.cloud.DirectP2pSocketEngine.updateBoundPairingCode(resolvedCode)
          }
          com.example.data.cloud.DirectP2pSocketEngine.startEngine("CHILD", childId)
          com.example.data.cloud.DirectP2pSocketEngine.ensureChildLanServerRunning()
          if (resolvedCode.length >= 6) {
            val cloudFresh = com.example.data.cloud.FirestoreCloudBridge.isLastCloudPulseFresh(maxAgeMs = 120_000L)
            com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(
              context = applicationContext,
              childId = childId,
              rawPairingCode = resolvedCode,
              forceRestart = !cloudFresh
            )
          }
          val bgStartBlocked = com.example.util.BootPrefs.recordForegroundLaunchForVersion(
            applicationContext,
            BuildConfig.VERSION_CODE
          )
          // Pro 20: Логируем точную системную причину предыдущего завершения процесса (ApplicationExitInfo)
          // прямо в общий журнал родителя (работает и по P2P/MQTT, и по Firebase!).
          com.example.util.XiaomiDiagnosticsHelper.logLatestExitReasonToDebuggerOnce(applicationContext)
          if (bgStartBlocked) {
            // Сбрасываем старую галочку «✓ проверено», раз MIUI реально заблокировала автозапуск!
            com.example.util.BootPrefs.setMiuiStepDone(applicationContext, "autostart", false)
            com.example.util.DeviceControlDebugger.logEvent(
              "MIUI_АВТОЗАПУСК_ЗАБЛОКИРОВАН",
              "После обновления до v${BuildConfig.VERSION_NAME} система не запустила KidsGuard в фоне до ручного открытия — требуется «Автозапуск» и «Питание: нет ограничений»",
              "BLOCKED",
              "CHILD"
            )
            com.example.util.SosEmergencySender.sendTamperAlert(
              context = applicationContext,
              alertType = "MIUI_AUTOSTART_BLOCKED_AFTER_UPDATE",
              title = "⚠️ Система заблокировала автозапуск после обновления",
              message = "После обновления до v${BuildConfig.VERSION_NAME} Android/MIUI не запустил KidsGuard в фоне, пока ребёнок не открыл программу. На телефоне ребёнка включите «Автозапуск» и «Контроль активности: Нет ограничений».",
              minIntervalMs = 60L * 60L * 1000L
            )
          }
          com.example.receiver.KidsGuardWatchdogReceiver.scheduleWatchdog(applicationContext)
          com.example.service.KidsGuardBootJobService.scheduleAll(applicationContext)
          com.example.util.ScreenShotManager.restorePersistentLiveStreamState(applicationContext)
          // Pro 43: НИКОГДА не передаём enableProjectionFgs=true при обычном открытии (Android 14-16 бросает
          // SecurityException без свежего токена проекции) и ВСЕГДА передаём keepalivePulse+forceForegroundWake,
          // чтобы даже «замороженный» MIUI сервис гарантированно проснулся и вышел в онлайн!
          KidsGuardBackgroundService.start(
            context = applicationContext,
            childId = childId,
            enableProjectionFgs = false,
            keepalivePulse = true,
            forceForegroundWake = true
          )
          if (resolvedCode.length >= 6) {
            var pulseOk = com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
              context = applicationContext,
              childId = childId,
              rawPairingCode = resolvedCode,
              pulseSource = if (bgStartBlocked) "CHILD_LAUNCH_AFTER_MIUI_BLOCK" else "CHILD_ACTIVITY_LAUNCH"
            )
            if (!pulseOk && com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
              com.example.data.cloud.FirestoreCloudBridge.resetNetworkChannelIfNeeded(
                applicationContext,
                "CHILD_ACTIVITY_RETRY",
                force = true
              )
              com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(
                context = applicationContext,
                childId = childId,
                rawPairingCode = resolvedCode,
                forceRestart = true
              )
              pulseOk = com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
                context = applicationContext,
                childId = childId,
                rawPairingCode = resolvedCode,
                pulseSource = "CHILD_ACTIVITY_RETRY"
              )
            }
          }
          if (com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
            val wanOk = com.example.data.cloud.DirectP2pSocketEngine.probeOrReconnectWanForWake(
              forceResetFirst = !com.example.data.cloud.DirectP2pSocketEngine.hasHealthyLiveWan(maxSilentMs = 95_000L),
              maxProbeWaitMs = 2_500L,
              maxReconnectWaitMs = 6_000L
            )
            if (wanOk) {
              com.example.data.cloud.RealtimeCloudRelay.publishChildPong(childId)
            }
          }
          // Pro 43 / Pro 48: Проверяем отложенное обновление и свежий релиз на GitHub Releases!
          com.example.util.ApkUpdateInstaller.resumePendingChildAutoInstallIfReady(applicationContext)
          com.example.util.ApkUpdateInstaller.checkAndAutoInstallGitHubRelease(
            context = applicationContext,
            isChildRole = true,
            childId = childId
          )
          window?.decorView?.postDelayed({
            com.example.util.ScreenShotManager.captureActivityDecorView(this@MainActivity)
          }, 400L)
        } else if (cfg?.selectedRole == "PARENT" || bootCfg.permanentHardwareRole == "PARENT") {
          com.example.util.ScreenShotManager.stopMediaProjection(applicationContext, disablePreference = false)
          LockOverlayService.stop(applicationContext)
          KidsGuardBackgroundService.stop(applicationContext)
          // Pro 48: Автопроверка и автоустановка новых релизов GitHub для родителя!
          com.example.util.ApkUpdateInstaller.checkAndAutoInstallGitHubRelease(
            context = applicationContext,
            isChildRole = false,
            childId = 0L
          )
        }
      } catch (_: Exception) {}
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    handleSessionInstallerIntent(intent)
  }

  private fun handleSessionInstallerIntent(intent: Intent?) {
    if (intent == null) return
    val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)
    val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
    val statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "no message"
    when (status) {
      PackageInstaller.STATUS_PENDING_USER_ACTION -> {
        com.example.util.ApkUpdateInstaller.markOtaInstallWindowActive()
        com.example.util.DeviceControlDebugger.logEventImmediate(
          "OTA_INSTALL_STATUS",
          "MainActivity Session #$sessionId -> STATUS_PENDING_USER_ACTION (-1): запуск окна подтверждения",
          "INFO",
          "PARENT"
        )
        val confirmIntent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
          @Suppress("DEPRECATION")
          intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }
        if (confirmIntent != null) {
          confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
          try {
            com.example.service.KidsGuardAccessibilityService.instance?.let { a11y ->
              a11y.prepareForSilentUpdate()
              a11y.startOtaAutoClickWatcher(45_000L)
            }
            startActivity(confirmIntent)
          } catch (e: Exception) {
            com.example.util.DeviceControlDebugger.logEventImmediate(
              "OTA_CONFIRM_INTENT_ERROR",
              "MainActivity не смог открыть окно подтверждения: ${e.message}",
              "ERROR",
              "PARENT"
            )
          }
        }
      }
      PackageInstaller.STATUS_SUCCESS -> {
        com.example.util.ApkUpdateInstaller.markOtaInstallWindowActive(20_000L)
        com.example.util.DeviceControlDebugger.logEventImmediate(
          "OTA_INSTALL_STATUS",
          "MainActivity Session #$sessionId -> STATUS_SUCCESS (0)",
          "SUCCESS",
          "PARENT"
        )
      }
      -999 -> Unit
      else -> {
        com.example.util.ApkUpdateInstaller.clearOtaInstallWindow()
        com.example.util.DeviceControlDebugger.logEventImmediate(
          "OTA_INSTALL_STATUS",
          "MainActivity Session #$sessionId -> ERROR ($status): $statusMessage",
          "ERROR",
          "PARENT"
        )
      }
    }
  }
}
