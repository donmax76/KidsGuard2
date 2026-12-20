package com.example.receiver

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.example.data.cloud.DirectP2pSocketEngine
import com.example.data.cloud.RealtimeCloudRelay
import com.example.service.KidsGuardAccessibilityService
import com.example.service.KidsGuardBackgroundService
import com.example.service.LockOverlayService
import com.example.util.BootPrefs
import com.example.util.DeviceTotalLockManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TAG = "KidsGuardWatchdog"

/**
 * Непробиваемый Doze-устойчивый сторож (AlarmManager setAndAllowWhileIdle каждые 3 минуты).
 * Работает как при включённом, так и при выключенном экране:
 * 1) Поднимает фоновую службу и P2P/WSS-сокеты, если OEM (Xiaomi/Samsung/Honor/Realme) выгрузил процесс.
 * 2) Кратковременно (до 4 с) берёт Partial WakeLock, отправляет живой CHILD_PONG родителю.
 * 3) Проверяет BootPrefs.isDeviceLocked — если замок должен быть активен, но оверлей пропал, мгновенно восстанавливает его!
 */
class KidsGuardWatchdogReceiver : BroadcastReceiver() {

  override fun onReceive(context: Context, intent: Intent?) {
    val appContext = context.applicationContext
    val boot = BootPrefs.load(appContext)
    val isChild = boot.permanentHardwareRole == "CHILD" || boot.role == "CHILD"
    if (!isChild) return

    val screenInteractive = com.example.util.DeviceUsageTracker.isInteractive(appContext)
    // v3.3.37 Pro 14: Doze-устойчивый системный пульс каждые 90с (при MQTT keepalive=240с -> разрыв на брокере только через 360с).
    // Даже если MIUI задержит будильник в 2-3 раза, PINGREQ гарантированно уйдёт до закрытия сессии на EMQX/HiveMQ!
    scheduleWatchdog(appContext, if (screenInteractive) INTERVAL_SCREEN_ON_MS else INTERVAL_SCREEN_OFF_MS)

    DirectP2pSocketEngine.appContext = appContext
    DirectP2pSocketEngine.setAllowMobileData(boot.allowMobileData, "WATCHDOG")
    if (boot.pairingCode.length >= 6) {
      DirectP2pSocketEngine.updateBoundPairingCode(boot.pairingCode)
    }
    val hasNet = DirectP2pSocketEngine.isChildNetworkAllowedNow()
    val status = DirectP2pSocketEngine.status.value
    val socketsAlive = DirectP2pSocketEngine.hasAnyChildCompatibleWanConnected() || status.isLanSocketConnected
    val wanHealthy = DirectP2pSocketEngine.areAllChildBrokerFamiliesHealthy(maxSilentMs = 95_000L)
    val cloudFresh = com.example.data.cloud.FirestoreCloudBridge.isLastCloudPulseFresh(
      maxAgeMs = if (screenInteractive) 170_000L else 510_000L
    )
    val pongFresh = cloudFresh && DirectP2pSocketEngine.isRecentChildPongFresh(
      maxAgeMs = if (screenInteractive) 170_000L else 510_000L
    )
    val lockNeedsRepair = BootPrefs.isDeviceLocked(appContext) &&
      !DeviceTotalLockManager.isAnyTotalLockScreenActive()
    val bgServiceRunning = KidsGuardBackgroundService.isRunning

    if (!hasNet) {
      // Если интернета сейчас нет — всегда держим взведённым системный триггер ожидания возврата сети.
      com.example.util.DeviceControlDebugger.logEvent(
        action = "СТОРОЖ_ПРОБУЖДЕНИЕ",
        details = "Watchdog: сеть недоступна/запрещена (тип=${DirectP2pSocketEngine.getActiveNetworkTypeLabel()}, allow4G=${boot.allowMobileData}, FGS=$bgServiceRunning, экран=$screenInteractive)",
        status = "WARNING",
        source = "CHILD"
      )
      com.example.service.KidsGuardBootJobService.scheduleWaitForNetworkReturn(
        appContext,
        wifiOnly = !boot.allowMobileData
      )
      if (bgServiceRunning && !lockNeedsRepair) {
        return
      }
    } else if (shouldSkipWatchdogWakeWork(bgServiceRunning, socketsAlive, lockNeedsRepair, wanHealthy, pongFresh)) {
      return
    }

    val childId = boot.childId.takeIf { it > 0L } ?: 1L
    // Pro 15: Основной путь — немедленная передача пульса в Foreground-службу (без 10-секундного лимита BroadcastReceiver!).
    if (bgServiceRunning && KidsGuardBackgroundService.instance != null) {
      KidsGuardBackgroundService.triggerKeepalivePulse(appContext, childId, lockNeedsRepair = lockNeedsRepair)
      return
    }

    // Если MIUI выгрузила службу/процесс — запускаем FGS с флагом KEEPALIVE_PULSE и подстраховываем коротким goAsync()
    val fgsStarted = KidsGuardBackgroundService.start(
      context = appContext,
      childId = childId,
      enableProjectionFgs = false,
      keepalivePulse = true,
      lockNeedsRepair = lockNeedsRepair
    )
    if (!fgsStarted) {
      com.example.service.KidsGuardBootJobService.scheduleExpeditedNetworkWake(appContext)
    }
    if (fgsStarted && bgServiceRunning && !lockNeedsRepair && cloudFresh) {
      com.example.service.KidsGuardBootJobService.schedulePeriodic(appContext)
      return
    }

    val pendingResult = goAsync()
    CoroutineScope(Dispatchers.IO).launch {
      var wakeLock: PowerManager.WakeLock? = null
      try {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KidsGuard:WatchdogPulse")?.apply {
          setReferenceCounted(false)
          // Короткий WakeLock (< 8.5с — строго ниже 10с порога BroadcastQueue)
          acquire(8_500L)
        }

        DirectP2pSocketEngine.appContext = appContext
        DirectP2pSocketEngine.setAllowMobileData(boot.allowMobileData, "WATCHDOG_ASYNC")
        if (boot.pairingCode.length >= 6) {
          DirectP2pSocketEngine.updateBoundPairingCode(boot.pairingCode)
        }
        DirectP2pSocketEngine.startEngine("CHILD", childId)
        com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(
          context = appContext,
          childId = childId,
          rawPairingCode = boot.pairingCode,
          forceRestart = !cloudFresh
        )

        // Держим персистентный JobScheduler всегда активным (переживает разряд до 0% и долгий офлайн)
        com.example.service.KidsGuardBootJobService.schedulePeriodic(appContext)

        // Проверяем целостность полной блокировки экрана
        if (lockNeedsRepair) {
          RealtimeCloudRelay.setLocalAuthoritativeLock(childId, true)
          Log.w(TAG, "Watchdog detected missing total lock overlay! Re-enforcing immediately.")
          DeviceTotalLockManager.enforceTotalLock(
            appContext,
            BootPrefs.getDeviceLockReason(appContext),
            persistToBootPrefs = false
          )
        }

        var cloudOk = false
        var wanReady = false
        if (DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
          // Pro 26: Поднимаем LAN TCP-сервер + UDP-маяк прямо из Watchdog (даже если FGS был отклонён Android 12+)
          DirectP2pSocketEngine.ensureChildLanServerRunning()
          // Pro 26: fastWatchdogMode=true пишет пульс ПЕРВЫМ (4.5с) и разбирает команды следом (2.5с) — строго внутри 8.5с WakeLock!
          cloudOk = com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
            context = appContext,
            childId = childId,
            rawPairingCode = boot.pairingCode,
            pulseSource = "WATCHDOG_DOZE",
            fastWatchdogMode = true
          )
          // 2) Резервный быстрый канал MQTT
          wanReady = DirectP2pSocketEngine.performDozeKeepalivePulse(
            maxProbeWaitMs = 1_500L,
            maxReconnectWaitMs = 2_500L
          )
          if (wanReady) {
            RealtimeCloudRelay.publishChildPong(childId)
          } else if (!cloudOk) {
            com.example.service.KidsGuardBootJobService.scheduleWaitForNetworkReturn(
              appContext,
              wifiOnly = !boot.allowMobileData
            )
          }
        } else {
          com.example.service.KidsGuardBootJobService.scheduleWaitForNetworkReturn(
            appContext,
            wifiOnly = !boot.allowMobileData
          )
        }

        val lanUp = DirectP2pSocketEngine.isChildLanServerActive()
        val resSummary = com.example.util.XiaomiDiagnosticsHelper.collectRuntimeResourceSummary()
        com.example.util.DeviceControlDebugger.logEventImmediate(
          action = "СТОРОЖ_ПРОБУЖДЕНИЕ",
          details = "Watchdog восстановление: FGSбыл=$bgServiceRunning, FGSстарт=$fgsStarted, Firebase=${if (cloudOk) "OK" else "СБОЙ"}, MQTT=${if (wanReady) "OK" else "СБОЙ"}, LAN=$lanUp, сеть=${DirectP2pSocketEngine.getActiveNetworkTypeLabel()}, 4G=${boot.allowMobileData}, экран=$screenInteractive, $resSummary",
          status = if (cloudOk || wanReady) "SUCCESS" else "WARNING",
          source = "CHILD"
        )

        if (KidsGuardAccessibilityService.instance == null) {
          com.example.util.DeviceSecurityPermissionHelper.restoreAccessibilityServiceAfterOta(appContext)
          val nowCheckMs = System.currentTimeMillis()
          val a11ySettingNow = com.example.util.DeviceSecurityPermissionHelper.isAccessibilityServiceInSecureSettings(appContext)
          val (a11yOkNow, _) = com.example.util.DeviceSecurityPermissionHelper.resolveA11yPermissionStatus(
            a11yLive = KidsGuardAccessibilityService.instance != null,
            a11ySettingInSecure = a11ySettingNow,
            isUserUnlocked = com.example.util.DeviceSecurityPermissionHelper.isUserUnlockedNow(appContext),
            msSinceFirstUnlock = com.example.util.DeviceSecurityPermissionHelper.markAndGetMsSinceFirstUnlock(appContext, nowCheckMs),
            processUptimeMs = com.example.util.DeviceSecurityPermissionHelper.getProcessUptimeMs(nowCheckMs)
          )
          if (!a11yOkNow && screenInteractive) {
            val oemHint = if (com.example.util.DeviceSecurityPermissionHelper.isXiaomiDevice()) {
              "На Xiaomi/MIUI проверьте «Автозапуск в фоне» и «Контроль активности → Нет ограничений»."
            } else {
              "Включите «Спец. возможности» для KidsGuard."
            }
            com.example.util.SosEmergencySender.sendTamperAlert(
              context = appContext,
              alertType = "TAMPER_A11Y_RESET_AFTER_BOOT",
              title = "⚠️ У ребёнка отключены «Спец. возможности»",
              message = "Служба «Спец. возможности» не запущена на телефоне ребёнка. $oemHint",
              minIntervalMs = 20L * 60L * 1000L
            )
          }
        }
        Log.d(
          TAG,
          "Watchdog Pro15 recovery complete for childId=$childId (cloudOk=$cloudOk, wanReady=$wanReady, bgRunning=$bgServiceRunning)"
        )
      } catch (e: Exception) {
        Log.e(TAG, "Watchdog pulse error: ${e.message}")
      } finally {
        try {
          if (wakeLock?.isHeld == true) wakeLock.release()
        } catch (_: Exception) {}
        try {
          pendingResult.finish()
        } catch (_: Exception) {}
      }
    }
  }

  companion object {
    const val ACTION_WATCHDOG_PULSE = "com.example.kidsguard.ACTION_WATCHDOG_PULSE"
    private const val REQUEST_CODE = 34082
    internal const val INTERVAL_SCREEN_ON_MS = 180_000L  // 3 минуты при активном экране
    internal const val INTERVAL_SCREEN_OFF_MS = 540_000L // 9 минут в Doze (идеально согласовано с лимитом Android Doze + MIUI PowerKeeper!)
    private const val INTERVAL_MS = INTERVAL_SCREEN_OFF_MS

    internal fun shouldSkipWatchdogWakeWork(
      bgServiceRunning: Boolean,
      socketsAlive: Boolean,
      lockNeedsRepair: Boolean,
      wanHealthy: Boolean = true,
      pongFresh: Boolean = true
    ): Boolean {
      return bgServiceRunning && socketsAlive && wanHealthy && pongFresh && !lockNeedsRepair
    }

    fun scheduleWatchdog(context: Context, delayMs: Long = INTERVAL_MS) {
      try {
        val appContext = context.applicationContext
        val am = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(appContext, KidsGuardWatchdogReceiver::class.java).apply {
          action = ACTION_WATCHDOG_PULSE
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
          PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getBroadcast(appContext, REQUEST_CODE, intent, flags)
        val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(30_000L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          if (am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
          } else {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
          }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
          am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        } else {
          am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        }
      } catch (e: Exception) {
        try {
          val appContext = context.applicationContext
          val am = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
          val intent = Intent(appContext, KidsGuardWatchdogReceiver::class.java).apply { action = ACTION_WATCHDOG_PULSE }
          val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE else PendingIntent.FLAG_UPDATE_CURRENT
          val pi = PendingIntent.getBroadcast(appContext, REQUEST_CODE, intent, flags)
          val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(30_000L)
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
          } else {
            am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
          }
        } catch (_: Exception) {
          Log.w(TAG, "scheduleWatchdog failed: ${e.message}")
        }
      }
    }
  }
}
