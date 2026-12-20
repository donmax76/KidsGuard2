package com.example.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log
import com.example.data.cloud.DirectP2pSocketEngine
import com.example.data.cloud.RealtimeCloudRelay
import com.example.receiver.KidsGuardWatchdogReceiver
import com.example.util.BootPrefs
import com.example.util.DeviceSecurityPermissionHelper
import com.example.util.DeviceTotalLockManager
import com.example.util.SosEmergencySender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TAG = "KidsGuardBootJob"

/**
 * Персистентный системный планировщик (JobScheduler с setPersisted(true)).
 * В отличие от AlarmManager, который полностью стирается ядром Android при разряде до 0%,
 * задачи JobScheduler хранятся внутри системы, переживают выключение питания и автоматически
 * запускают KidsGuard сразу после появления Wi-Fi/4G — даже если Xiaomi MIUI / HyperOS
 * подавил BOOT_COMPLETED или отключил «Спец. возможности».
 */
class KidsGuardBootJobService : JobService() {

  private val jobScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var activeWork: Job? = null

  override fun onStartJob(params: JobParameters?): Boolean {
    val appContext = applicationContext
    val boot = BootPrefs.load(appContext)
    val isChild = boot.permanentHardwareRole == "CHILD" || boot.role == "CHILD"
    if (!isChild) {
      return false
    }

    activeWork?.cancel()
    activeWork = jobScope.launch {
      var needsReschedule = false
      try {
        val childId = boot.childId.takeIf { it > 0L } ?: 1L
        Log.i(TAG, "Persisted JobScheduler wakeup (jobId=${params?.jobId}, childId=$childId)")

        // 1. Всегда перепланируем Doze-сторож и периодический Job
        KidsGuardWatchdogReceiver.scheduleWatchdog(appContext)
        schedulePeriodic(appContext)

        // 2. Поднимаем облачный мост Firebase Firestore + резервный P2P/MQTT движок напрямую в процессе
        val isNetReturnWake = params?.jobId == JOB_ID_NET_RETURN
        DirectP2pSocketEngine.appContext = appContext
        DirectP2pSocketEngine.setAllowMobileData(boot.allowMobileData, "JOB_SCHEDULER")
        if (boot.pairingCode.length >= 6) {
          DirectP2pSocketEngine.updateBoundPairingCode(boot.pairingCode)
        }
        DirectP2pSocketEngine.startEngine("CHILD", childId)
        DirectP2pSocketEngine.ensureChildLanServerRunning()
        com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(
          context = appContext,
          childId = childId,
          rawPairingCode = boot.pairingCode,
          forceRestart = true
        )

        // 3. Пытаемся поднять Foreground-службу (если система/MIUI разрешает — она продолжит держать сокеты 24/7)
        val fgsStarted = KidsGuardBackgroundService.start(appContext, childId, enableProjectionFgs = false)
        if (!fgsStarted) {
          Log.w(TAG, "FGS start restricted by OEM/OS; continuing direct cloud heartbeat inside JobService")
        }

        // 4. Проверяем целостность полной блокировки экрана
        if (BootPrefs.isDeviceLocked(appContext)) {
          RealtimeCloudRelay.setLocalAuthoritativeLock(childId, true)
          val overlayActive = DeviceTotalLockManager.isAnyTotalLockScreenActive()
          if (!overlayActive) {
            DeviceTotalLockManager.enforceTotalLock(
              appContext,
              BootPrefs.getDeviceLockReason(appContext),
              persistToBootPrefs = false
            )
          }
        }

        // 5. Пытаемся восстановить Accessibility
        DeviceSecurityPermissionHelper.restoreAccessibilityServiceAfterOta(appContext)

        // 6. Pro 15 / Pro 26: ОСНОВНОЙ канал — подтверждённый облачный пульс Firebase Firestore + разбор очереди команд
        val pulseSrc = if (isNetReturnWake) "JOB_NET_RETURN" else "JOB_PERIODIC"
        var cloudOk = com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
          context = appContext,
          childId = childId,
          rawPairingCode = boot.pairingCode,
          pulseSource = pulseSrc
        )
        if (!cloudOk && DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
          if (com.example.data.cloud.FirestoreCloudBridge.resetNetworkChannelIfNeeded(appContext, "JOB_RETRY", force = false)) {
            com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(
              context = appContext,
              childId = childId,
              rawPairingCode = boot.pairingCode,
              forceRestart = true
            )
            cloudOk = com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
              context = appContext,
              childId = childId,
              rawPairingCode = boot.pairingCode,
              pulseSource = "${pulseSrc}_RETRY"
            )
          }
        }

        // 7. Резервный канал MQTT (если брокер доступен — дополнительно обновляем быстрый сокет)
        val connectedOk = DirectP2pSocketEngine.probeOrReconnectWanForWake(
          forceResetFirst = isNetReturnWake && !DirectP2pSocketEngine.hasHealthyLiveWan(maxSilentMs = 120_000L),
          maxProbeWaitMs = 3_500L,
          maxReconnectWaitMs = 10_000L
        )
        if (connectedOk) {
          RealtimeCloudRelay.publishChildPong(childId)
          Log.i(TAG, "JobScheduler cloud(ok=$cloudOk) + MQTT WAN verified live (jobId=${params?.jobId}, childId=$childId)")
        } else if (cloudOk) {
          Log.i(TAG, "JobScheduler Firebase cloud pulse confirmed (MQTT offline, jobId=${params?.jobId}, childId=$childId)")
        } else {
          needsReschedule = true
          scheduleWaitForNetworkReturn(appContext, wifiOnly = !boot.allowMobileData)
          Log.w(TAG, "JobScheduler cloud & WAN not ready yet -> requesting OS reschedule (jobId=${params?.jobId}, childId=$childId)")
        }
        if (!fgsStarted || !cloudOk || !connectedOk) {
          val lanUp = DirectP2pSocketEngine.isChildLanServerActive()
          val resSummary = com.example.util.XiaomiDiagnosticsHelper.collectRuntimeResourceSummary()
          com.example.util.DeviceControlDebugger.logEventImmediate(
            action = "СТОРОЖ_ПРОБУЖДЕНИЕ",
            details = "JobScheduler #${params?.jobId}: FGS=$fgsStarted, Firebase=${if (cloudOk) "OK" else "СБОЙ"}, MQTT=${if (connectedOk) "OK" else "СБОЙ"}, LAN=$lanUp, сеть=${DirectP2pSocketEngine.getActiveNetworkTypeLabel()}, 4G=${boot.allowMobileData}, $resSummary",
            status = if (cloudOk || connectedOk) "INFO" else "WARNING",
            source = "CHILD"
          )
        }

        // Если после паузы Accessibility всё ещё не привязана (и окно холодного старта уже прошло) — уведомляем родителя
        val nowA11yMs = System.currentTimeMillis()
        val a11yLive = KidsGuardAccessibilityService.instance != null
        val a11ySetting = DeviceSecurityPermissionHelper.isAccessibilityServiceInSecureSettings(appContext)
        val (a11yEffectiveOk, _) = DeviceSecurityPermissionHelper.resolveA11yPermissionStatus(
          a11yLive = a11yLive,
          a11ySettingInSecure = a11ySetting,
          isUserUnlocked = DeviceSecurityPermissionHelper.isUserUnlockedNow(appContext),
          msSinceFirstUnlock = DeviceSecurityPermissionHelper.markAndGetMsSinceFirstUnlock(appContext, nowA11yMs),
          processUptimeMs = DeviceSecurityPermissionHelper.getProcessUptimeMs(nowA11yMs)
        )
        if (!a11yEffectiveOk) {
          val oemHint = if (DeviceSecurityPermissionHelper.isXiaomiDevice()) {
            "На Xiaomi/MIUI включите «Автозапуск в фоне» и «Контроль активности → Нет ограничений», затем заново включите «Спец. возможности» для KidsGuard."
          } else {
            "Откройте на телефоне ребёнка Настройки → Спец. возможности и включите KidsGuard."
          }
          val reasonText = if (a11ySetting) {
            "Система перевела службу «Спец. возможности» в состояние сбоя/остановки после перезагрузки. $oemHint"
          } else {
            "После перезагрузки или разряда система отключила «Спец. возможности» у ребёнка. $oemHint"
          }
          SosEmergencySender.sendTamperAlert(
            context = appContext,
            alertType = "TAMPER_A11Y_RESET_AFTER_BOOT",
            title = "⚠️ Система отключила «Спец. возможности» у ребёнка",
            message = reasonText,
            minIntervalMs = 10L * 60L * 1000L
          )
        }
      } catch (e: Exception) {
        needsReschedule = true
        Log.e(TAG, "KidsGuardBootJobService error: ${e.message}")
      } finally {
        jobFinished(params, needsReschedule)
      }
    }
    return true
  }

  override fun onStopJob(params: JobParameters?): Boolean {
    activeWork?.cancel()
    return true
  }

  companion object {
    private const val JOB_ID_PERIODIC = 44083
    private const val JOB_ID_NETWORK_WAKE = 44084
    private const val JOB_ID_NET_RETURN = 44085
    private const val JOB_ID_EXPEDITED_WAKE = 44086
    private const val PERIODIC_INTERVAL_MS = 15L * 60L * 1000L // minimum Android JobScheduler periodic interval

    fun scheduleAll(context: Context) {
      schedulePeriodic(context)
      scheduleImmediateNetworkWake(context)
      scheduleExpeditedNetworkWake(context)
    }

    /**
     * Приоритетная (Expedited) задача на Android 12+ (API 31+): выполняется немедленно при наличии сети
     * даже в режиме Doze и Энергосбережения (не комбинируется с setPersisted/setMinimumLatency).
     */
    fun scheduleExpeditedNetworkWake(context: Context) {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
      try {
        val appContext = context.applicationContext
        val js = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val comp = ComponentName(appContext, KidsGuardBootJobService::class.java)
        val info = JobInfo.Builder(JOB_ID_EXPEDITED_WAKE, comp)
          .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
          .setExpedited(true)
          .build()
        js.schedule(info)
        Log.d(TAG, "Scheduled expedited network-wake JobScheduler (#$JOB_ID_EXPEDITED_WAKE)")
      } catch (e: Exception) {
        Log.w(TAG, "scheduleExpeditedNetworkWake notice: ${e.message}")
      }
    }

    /**
     * Персистентная периодическая задача (каждые 15 минут при наличии сети).
     * Переживает полный разряд до 0% и перезагрузку!
     */
    fun schedulePeriodic(context: Context) {
      try {
        val appContext = context.applicationContext
        val js = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val existing = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
          js.getPendingJob(JOB_ID_PERIODIC)
        } else {
          js.allPendingJobs.firstOrNull { it.id == JOB_ID_PERIODIC }
        }
        if (existing != null) return

        val comp = ComponentName(appContext, KidsGuardBootJobService::class.java)
        val builder = JobInfo.Builder(JOB_ID_PERIODIC, comp)
          .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
          .setPersisted(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
          builder.setPeriodic(PERIODIC_INTERVAL_MS, 5L * 60L * 1000L)
        } else {
          builder.setPeriodic(PERIODIC_INTERVAL_MS)
        }
        js.schedule(builder.build())
        Log.d(TAG, "Scheduled persisted periodic JobScheduler (#$JOB_ID_PERIODIC)")
      } catch (e: Exception) {
        Log.w(TAG, "schedulePeriodic failed: ${e.message}")
      }
    }

    /**
     * Одноразовая персистентная задача, срабатывающая сразу после появления Wi-Fi/4G
     * (решает ситуацию, когда после включения разряженного телефона модем поднимается через 20–60 секунд).
     */
    fun scheduleImmediateNetworkWake(context: Context, delayMs: Long = 4_000L) {
      try {
        val appContext = context.applicationContext
        val js = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val comp = ComponentName(appContext, KidsGuardBootJobService::class.java)
        val info = JobInfo.Builder(JOB_ID_NETWORK_WAKE, comp)
          .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
          .setMinimumLatency(delayMs.coerceAtLeast(2_000L))
          .setOverrideDeadline(90_000L)
          .setPersisted(true)
          .build()
        js.schedule(info)
        Log.d(TAG, "Scheduled persisted network-wake JobScheduler (#$JOB_ID_NETWORK_WAKE)")
      } catch (e: Exception) {
        Log.w(TAG, "scheduleImmediateNetworkWake failed: ${e.message}")
      }
    }

    /**
     * Pro 26: Всегда используем NETWORK_TYPE_ANY для пробуждения по возврату сети!
     * На Android многие Wi-Fi роутеры и точки доступа помечаются ОС как «лимитные» (metered),
     * из-за чего NETWORK_TYPE_UNMETERED никогда не срабатывает. Разрешение 4G проверяется внутри onStartJob.
     */
    internal fun resolveNetworkReturnJobType(wifiOnly: Boolean): Int {
      return JobInfo.NETWORK_TYPE_ANY
    }

    /**
     * Персистентная задача ожидания возврата интернета БЕЗ короткого дедлайна (overrideDeadline отсутствует).
     * Если ребёнок ушёл в офлайн на 40 минут или 8 часов, а затем автоматом подключился к другой Wi-Fi сети,
     * само ядро Android гарантированно разбудит KidsGuard и выполнит полный сброс и переподключение сокетов!
     */
    fun scheduleWaitForNetworkReturn(context: Context, wifiOnly: Boolean) {
      try {
        val appContext = context.applicationContext
        val js = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val comp = ComponentName(appContext, KidsGuardBootJobService::class.java)
        val reqNet = resolveNetworkReturnJobType(wifiOnly)
        val info = JobInfo.Builder(JOB_ID_NET_RETURN, comp)
          .setRequiredNetworkType(reqNet)
          .setMinimumLatency(3_000L)
          .setPersisted(true)
          .build()
        js.schedule(info)
        Log.d(TAG, "Scheduled indefinite wait-for-network-return JobScheduler (#$JOB_ID_NET_RETURN, wifiOnly=$wifiOnly, reqNet=$reqNet)")
      } catch (e: Exception) {
        Log.w(TAG, "scheduleWaitForNetworkReturn failed: ${e.message}")
      }
    }
  }
}
