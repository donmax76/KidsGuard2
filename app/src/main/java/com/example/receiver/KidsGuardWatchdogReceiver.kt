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
    // Ультра-экономный Doze-сторож: раз в 15 минут в глубоком сне и раз в 10 минут при активном экране
    scheduleWatchdog(appContext, if (screenInteractive) INTERVAL_SCREEN_ON_MS else INTERVAL_SCREEN_OFF_MS)

    val status = DirectP2pSocketEngine.status.value
    val socketsAlive = status.isGlobalTcpSocketConnected || status.isLanSocketConnected
    val lockNeedsRepair = BootPrefs.isDeviceLocked(appContext) &&
      !(KidsGuardAccessibilityService.isTotalLockOverlayShowing() || LockOverlayService.isShowingTotalLockOverlay)
    val bgServiceRunning = KidsGuardBackgroundService.isRunning

    // Если служба жива, сокет подключён и блокировка в порядке — НЕ берём WakeLock и не будим CPU/радио!
    if (shouldSkipWatchdogWakeWork(bgServiceRunning, socketsAlive, lockNeedsRepair)) {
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
          // Короткий WakeLock (макс 2.2 сек, снимается сразу в finally!)
          acquire(2_200L)
        }

        DirectP2pSocketEngine.appContext = appContext
        DirectP2pSocketEngine.setAllowMobileData(boot.allowMobileData)
        DirectP2pSocketEngine.startEngine("CHILD", childId)
        if (!socketsAlive) {
          DirectP2pSocketEngine.ensureConnectedAndWake()
        }

        // Держим персистентный JobScheduler всегда активным (переживает разряд до 0%)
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

        if (!socketsAlive) {
          delay(450L)
          RealtimeCloudRelay.publishChildPong(childId)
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
        Log.d(TAG, "Watchdog recovery complete for childId=$childId (socketsAlive=$socketsAlive)")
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
    private const val INTERVAL_SCREEN_ON_MS = 10L * 60L * 1000L  // 10 минут при активном экране
    private const val INTERVAL_SCREEN_OFF_MS = 15L * 60L * 1000L // 15 минут при выключенном экране (Doze)
    private const val INTERVAL_MS = INTERVAL_SCREEN_OFF_MS

    internal fun shouldSkipWatchdogWakeWork(
      bgServiceRunning: Boolean,
      socketsAlive: Boolean,
      lockNeedsRepair: Boolean
    ): Boolean {
      return bgServiceRunning && socketsAlive && !lockNeedsRepair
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
