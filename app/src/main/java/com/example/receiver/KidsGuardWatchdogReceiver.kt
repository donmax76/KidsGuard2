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
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "KidsGuardWatchdog"

/**
 * Непробиваемый Doze-устойчивый сторож (AlarmManager setAndAllowWhileIdle каждые 3 минуты).
 * Работает как при включённом, так и при выключенном экране:
 * 1) Поднимает фоновую службу и P2P/WSS-сокеты, если OEM (Xiaomi/Samsung/Honor/Realme) выгрузил процесс.
 * 2) Кратковременно (до 8с) берёт Partial WakeLock, отправляет подтверждённый пульс в Firebase и живой CHILD_PONG.
 * 3) Проверяет BootPrefs.isDeviceLocked — если замок должен быть активен, но оверлей пропал, мгновенно восстанавливает его!
 */
class KidsGuardWatchdogReceiver : BroadcastReceiver() {

  override fun onReceive(context: Context, intent: Intent?) {
    val appContext = context.applicationContext
    val boot = BootPrefs.load(appContext)
    val isChild = boot.permanentHardwareRole == "CHILD" || boot.role == "CHILD"
    if (!isChild) return

    com.example.util.XiaomiDiagnosticsHelper.logLatestExitReasonToDebuggerOnce(appContext)

    val screenInteractive = com.example.util.DeviceUsageTracker.isInteractive(appContext)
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
    // Pro 28 (Bug #5): Проверяем не только isRunning, но и живость serviceScope, чтобы не доверять «зомби-службе»!
    val bgServiceAlive = KidsGuardBackgroundService.isScopeActive()

    if (!hasNet) {
      // Если интернета сейчас нет — всегда держим взведённым системный триггер ожидания возврата сети.
      com.example.util.DeviceControlDebugger.logEvent(
        action = "СТОРОЖ_ПРОБУЖДЕНИЕ",
        details = "Watchdog: сеть недоступна/запрещена (тип=${DirectP2pSocketEngine.getActiveNetworkTypeLabel()}, allow4G=${boot.allowMobileData}, FGS=$bgServiceAlive, экран=$screenInteractive)",
        status = "WARNING",
        source = "CHILD"
      )
      com.example.service.KidsGuardBootJobService.scheduleWaitForNetworkReturn(
        appContext,
        wifiOnly = !boot.allowMobileData
      )
      if (bgServiceAlive && !lockNeedsRepair) {
        return
      }
    } else if (shouldSkipWatchdogWakeWork(bgServiceAlive, socketsAlive, lockNeedsRepair, wanHealthy, pongFresh)) {
      val nowSkipMs = System.currentTimeMillis()
      if (nowSkipMs - lastWatchdogSkipLogMs >= 30L * 60_000L) {
        lastWatchdogSkipLogMs = nowSkipMs
        com.example.util.DeviceControlDebugger.logEvent(
          action = "СТОРОЖ_ПРОБУЖДЕНИЕ",
          details = "Watchdog: все каналы здоровы (FGS=$bgServiceAlive, Firebase=OK, MQTT=OK, экран=$screenInteractive, ${com.example.util.XiaomiDiagnosticsHelper.collectRuntimeResourceSummary()})",
          status = "INFO",
          source = "CHILD"
        )
      }
      return
    }

    val childId = boot.childId.takeIf { it > 0L } ?: 1L
    // Pro 15 / Pro 28 / Pro 49: Передаём пульс в Foreground-службу ТОЛЬКО если её serviceScope реально жив.
    // Если облачный пульс устарел (!cloudFresh — признак заморозки Millet), сразу просим сбросить зависшие сокеты!
    if (bgServiceAlive && KidsGuardBackgroundService.instance != null) {
      if (KidsGuardBackgroundService.triggerKeepalivePulse(
          context = appContext,
          childId = childId,
          lockNeedsRepair = lockNeedsRepair,
          forceCloudReset = !cloudFresh
        )
      ) {
        return
      }
    }

    // Если MIUI выгрузила службу/процесс (или её scope мёртв) — запускаем FGS и подстраховываем коротким goAsync()
    val fgsStarted = KidsGuardBackgroundService.start(
      context = appContext,
      childId = childId,
      enableProjectionFgs = false,
      keepalivePulse = true,
      lockNeedsRepair = lockNeedsRepair,
      forceForegroundWake = !cloudFresh
    )
    if (!fgsStarted) {
      com.example.service.KidsGuardBootJobService.scheduleExpeditedNetworkWake(appContext)
    }
    if (fgsStarted && bgServiceAlive && !lockNeedsRepair && cloudFresh) {
      com.example.service.KidsGuardBootJobService.schedulePeriodic(appContext)
      return
    }

    val pendingResult = goAsync()
    watchdogScope.launch {
      var wakeLock: PowerManager.WakeLock? = null
      try {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KidsGuard:WatchdogPulse")?.apply {
          setReferenceCounted(false)
          // Короткий WakeLock (< 8.5с — строго ниже 10с порога BroadcastQueue)
          acquire(8_500L)
        }

        // Жёсткий общий лимит 8.0с на весь goAsync-блок (гарантированная защита от BroadcastQueue ANR 10с!)
        withTimeoutOrNull(8_000L) {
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
            DirectP2pSocketEngine.ensureChildLanServerRunning()
            val tStart = SystemClock.elapsedRealtime()
            cloudOk = com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
              context = appContext,
              childId = childId,
              rawPairingCode = boot.pairingCode,
              pulseSource = "WATCHDOG_DOZE",
              fastWatchdogMode = true
            )
            // Резервный MQTT запускаем только в оставшемся бюджете времени (< 7.2с с начала goAsync)
            val elapsedMs = SystemClock.elapsedRealtime() - tStart
            val remainingForMqttMs = (7_200L - elapsedMs).coerceAtLeast(0L)
            if (remainingForMqttMs >= 1_200L) {
              wanReady = DirectP2pSocketEngine.performDozeKeepalivePulse(
                maxProbeWaitMs = remainingForMqttMs.coerceAtMost(1_500L),
                maxReconnectWaitMs = (remainingForMqttMs - 500L).coerceIn(700L, 2_200L)
              )
            }
            if (wanReady) {
              RealtimeCloudRelay.publishChildPong(childId)
            }
            if (!cloudOk) {
              // Pro 29: Даже если MQTT=OK, при сбое Firebase не ждём 9 минут — ставим быстрый повтор через 25с!
              com.example.service.KidsGuardBootJobService.scheduleImmediateNetworkWake(appContext, 25_000L)
              scheduleWatchdog(appContext, 60_000L)
              if (!wanReady) {
                com.example.service.KidsGuardBootJobService.scheduleWaitForNetworkReturn(
                  appContext,
                  wifiOnly = !boot.allowMobileData
                )
              }
            }
          } else {
            com.example.service.KidsGuardBootJobService.scheduleWaitForNetworkReturn(
              appContext,
              wifiOnly = !boot.allowMobileData
            )
          }
          com.example.service.KidsGuardBootJobService.schedulePowerRecoveryJobsIfNeeded(appContext)

          val lanUp = DirectP2pSocketEngine.isChildLanServerActive()
          val resSummary = com.example.util.XiaomiDiagnosticsHelper.collectRuntimeResourceSummary()
          com.example.util.DeviceControlDebugger.logEventImmediate(
            action = "СТОРОЖ_ПРОБУЖДЕНИЕ",
            details = "Watchdog восстановление: FGSбыл=$bgServiceAlive, FGSстарт=$fgsStarted, Firebase=${if (cloudOk) "OK" else "СБОЙ"}, MQTT=${if (wanReady) "OK" else "СБОЙ"}, LAN=$lanUp, сеть=${DirectP2pSocketEngine.getActiveNetworkTypeLabel()}, 4G=${boot.allowMobileData}, экран=$screenInteractive, $resSummary",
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
            "Watchdog Pro28 recovery complete for childId=$childId (cloudOk=$cloudOk, wanReady=$wanReady, bgAlive=$bgServiceAlive)"
          )
        }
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

    private val watchdogExceptionHandler = CoroutineExceptionHandler { _, t ->
      Log.e(TAG, "Recovered Watchdog coroutine error: ${t.message}", t)
    }
    private val watchdogScope = CoroutineScope(
      SupervisorJob() + Dispatchers.IO.limitedParallelism(2) + watchdogExceptionHandler
    )
    @Volatile
    private var lastWatchdogSkipLogMs: Long = 0L

    internal fun shouldSkipWatchdogWakeWork(
      bgServiceRunning: Boolean,
      socketsAlive: Boolean,
      lockNeedsRepair: Boolean,
      wanHealthy: Boolean = true,
      pongFresh: Boolean = true
    ): Boolean {
      return bgServiceRunning && socketsAlive && wanHealthy && pongFresh && !lockNeedsRepair
    }

    internal fun resolveDefaultWatchdogDelayMs(screenInteractive: Boolean): Long {
      return if (screenInteractive) INTERVAL_SCREEN_ON_MS else INTERVAL_SCREEN_OFF_MS
    }

    /**
     * Pro 49: На Xiaomi MIUI / HyperOS 3 cgroup-заморозчик `Millet` подавляет обычные
     * `setExactAndAllowWhileIdle()` и `JobScheduler` после смахивания из Недавних (`onTaskRemoved`)
     * или в фоне. Системный будильник `AlarmManager.setAlarmClock()` находится в жёстком белом списке
     * ядра Android 16 и Xiaomi Millet: он размораживает cgroup и даёт право на запуск FGS из фона!
     */
    internal fun shouldUseAlarmClockForOemSurvival(
      isChildRole: Boolean,
      isXiaomiDevice: Boolean,
      canScheduleExactAlarms: Boolean
    ): Boolean = isChildRole && isXiaomiDevice && canScheduleExactAlarms

    fun scheduleWatchdog(context: Context, delayMs: Long = -1L) {
      try {
        val appContext = context.applicationContext
        val effectiveDelayMs = if (delayMs > 0L) {
          delayMs
        } else {
          val screenOn = try {
            com.example.util.DeviceUsageTracker.isInteractive(appContext)
          } catch (_: Exception) {
            false
          }
          resolveDefaultWatchdogDelayMs(screenOn)
        }.coerceAtLeast(15_000L)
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
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        val bootCfg = try { BootPrefs.load(appContext) } catch (_: Exception) { null }
        val isChild = bootCfg?.permanentHardwareRole == "CHILD" || bootCfg?.role == "CHILD"
        val isXiaomi = try { com.example.util.DeviceSecurityPermissionHelper.isXiaomiDevice() } catch (_: Exception) { false }

        if (shouldUseAlarmClockForOemSurvival(isChild, isXiaomi, canExact)) {
          val showIntent = PendingIntent.getActivity(
            appContext,
            REQUEST_CODE + 1,
            Intent(appContext, com.example.MainActivity::class.java).apply {
              addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            flags
          )
          val triggerWallMs = System.currentTimeMillis() + effectiveDelayMs
          am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerWallMs, showIntent), pi)
          return
        }

        val triggerAt = SystemClock.elapsedRealtime() + effectiveDelayMs
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          if (canExact) {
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
          val fallbackDelay = if (delayMs > 0L) delayMs else INTERVAL_MS
          val triggerAt = SystemClock.elapsedRealtime() + fallbackDelay.coerceAtLeast(15_000L)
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
