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
    // Надёжный Doze-сторож: 5 минут при активном экране и 7 минут в сне (укладывается в 18-минутный онлайн-порог даже при переносе Doze)
    scheduleWatchdog(appContext, if (screenInteractive) INTERVAL_SCREEN_ON_MS else INTERVAL_SCREEN_OFF_MS)

    DirectP2pSocketEngine.appContext = appContext
    DirectP2pSocketEngine.setAllowMobileData(boot.allowMobileData)
    val hasNet = DirectP2pSocketEngine.isChildNetworkAllowedNow()
    val status = DirectP2pSocketEngine.status.value
    val socketsAlive = status.isGlobalTcpSocketConnected || status.isLanSocketConnected
    val wanHealthy = DirectP2pSocketEngine.hasHealthyLiveWan(maxSilentMs = 240_000L)
    val pongFresh = DirectP2pSocketEngine.isRecentChildPongFresh(maxAgeMs = 8L * 60L * 1000L)
    val lockNeedsRepair = BootPrefs.isDeviceLocked(appContext) &&
      !(KidsGuardAccessibilityService.isTotalLockOverlayShowing() || LockOverlayService.isShowingTotalLockOverlay)
    val bgServiceRunning = KidsGuardBackgroundService.isRunning

    if (!hasNet) {
      // Если интернета сейчас нет — всегда держим взведённым системный триггер ожидания возврата сети.
      com.example.service.KidsGuardBootJobService.scheduleWaitForNetworkReturn(
        appContext,
        wifiOnly = !boot.allowMobileData
      )
      if (bgServiceRunning && !lockNeedsRepair) {
        return
      }
    } else if (shouldSkipWatchdogWakeWork(bgServiceRunning, socketsAlive, lockNeedsRepair, wanHealthy, pongFresh)) {
      // Если служба жива, WAN подтверждён свежим трафиком, CHILD_PONG свежий и блокировка в порядке — не будим CPU/радио!
      return
    }

    val pendingResult = goAsync()
    CoroutineScope(Dispatchers.IO).launch {
      var wakeLock: PowerManager.WakeLock? = null
      try {
        val childId = boot.childId.takeIf { it > 0L } ?: 1L
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KidsGuard:WatchdogPulse")?.apply {
          setReferenceCounted(false)
          // Короткий WakeLock (макс 12 сек, снимается сразу в finally!) для реального PINGRESP/CONNACK после Doze/офлайна
          acquire(12_000L)
        }

        DirectP2pSocketEngine.appContext = appContext
        DirectP2pSocketEngine.setAllowMobileData(boot.allowMobileData)
        DirectP2pSocketEngine.startEngine("CHILD", childId)

        // Держим персистентный JobScheduler всегда активным (переживает разряд до 0% и долгий офлайн)
        com.example.service.KidsGuardBootJobService.schedulePeriodic(appContext)

        // Поднимаем фоновую службу только если её реально остановил OEM
        if (!bgServiceRunning) {
          try {
            KidsGuardBackgroundService.start(appContext, childId, enableProjectionFgs = false)
          } catch (e: Exception) {
            Log.w(TAG, "Watchdog FGS start warning: ${e.message}")
          }
        }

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

        var wanReady = false
        if (DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
          wanReady = DirectP2pSocketEngine.probeOrReconnectWanForWake(
            forceResetFirst = !socketsAlive && !wanHealthy,
            maxProbeWaitMs = 4_000L,
            maxReconnectWaitMs = 7_000L
          )
          if (wanReady) {
            RealtimeCloudRelay.publishChildPong(childId)
          } else {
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

        if (KidsGuardAccessibilityService.instance == null) {
          com.example.util.DeviceSecurityPermissionHelper.restoreAccessibilityServiceAfterOta(appContext)
          if (KidsGuardAccessibilityService.instance == null && screenInteractive) {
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
          "Watchdog recovery complete for childId=$childId (socketsAlive=$socketsAlive, wanHealthy=$wanHealthy, pongFresh=$pongFresh, wanReady=$wanReady)"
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
    private const val INTERVAL_SCREEN_ON_MS = 5L * 60L * 1000L   // 5 минут при активном экране
    private const val INTERVAL_SCREEN_OFF_MS = 7L * 60L * 1000L  // 7 минут при выключенном экране (Doze)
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
          am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        } else {
          am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
        }
      } catch (e: Exception) {
        Log.w(TAG, "scheduleWatchdog failed: ${e.message}")
      }
    }
  }
}
