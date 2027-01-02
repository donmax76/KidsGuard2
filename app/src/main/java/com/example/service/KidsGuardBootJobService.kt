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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

  private val jobExceptionHandler = CoroutineExceptionHandler { _, throwable ->
    Log.e(TAG, "Recovered uncaught KidsGuardBootJobService error: ${throwable.message}", throwable)
  }
  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  private val jobScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(3) + jobExceptionHandler)
  private val activeJobs = ConcurrentHashMap<Int, Job>()

  override fun onStartJob(params: JobParameters?): Boolean {
    val appContext = applicationContext
    val boot = BootPrefs.load(appContext)
    val isChild = boot.permanentHardwareRole == "CHILD" || boot.role == "CHILD"
    if (!isChild) {
      return false
    }

    val jobId = params?.jobId ?: JOB_ID_PERIODIC
    val existingSameJob = activeJobs[jobId]
    if (existingSameJob != null && existingSameJob.isActive) {
      Log.d(TAG, "Job #$jobId already active; skipping duplicate launch without cancelling in-flight work")
      jobFinished(params, false)
      return false
    }

    val job = jobScope.launch {
      var needsReschedule = false
      var acquiredPulseSlot = false
      try {
        val childId = boot.childId.takeIf { it > 0L } ?: 1L
        Log.i(TAG, "Persisted JobScheduler wakeup (jobId=$jobId, childId=$childId)")

        com.example.util.XiaomiDiagnosticsHelper.logLatestExitReasonToDebuggerOnce(appContext)

        // 1. Всегда перепланируем Doze-сторож, периодический Job и страховки восстановления по питанию/заряду
        KidsGuardWatchdogReceiver.scheduleWatchdog(appContext)
        schedulePeriodic(appContext)
        schedulePowerRecoveryJobsIfNeeded(appContext)

        // 2. Поднимаем облачный мост Firebase Firestore + резервный P2P/MQTT движок напрямую в процессе
        val isNetReturnWake = jobId == JOB_ID_NET_RETURN ||
          jobId == JOB_ID_CHARGING_WAKE ||
          jobId == JOB_ID_BATTERY_RECOVERY_WAKE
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
          forceRestart = false
        )

        // 3. Пытаемся поднять Foreground-службу (если система/MIUI разрешает — она продолжит держать сокеты 24/7)
        val fgsStarted = if (KidsGuardBackgroundService.isScopeActive()) {
          true
        } else {
          KidsGuardBackgroundService.start(appContext, childId, enableProjectionFgs = false)
        }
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

        // Pro 28 (Bug #1): Дедупликация облачного пульса между параллельными задачами JobScheduler.
        // Если другая задача уже выполняет пульс или свежий пульс прошёл < 15с назад — не убиваем её и не дублируем!
        val nowPulseMs = System.currentTimeMillis()
        val recentlyConfirmed = shouldSkipDuplicateJobCloudPulse(
          pulseInFlight = cloudPulseInFlight.get(),
          lastConfirmedPulseMs = com.example.data.cloud.FirestoreCloudBridge.getLastConfirmedCloudPulseMs(),
          nowMs = nowPulseMs
        )
        if (recentlyConfirmed) {
          Log.d(TAG, "Job #$jobId skipped duplicate cloud pulse (inFlight=${cloudPulseInFlight.get()}, fresh=<15s)")
          return@launch
        }
        if (!cloudPulseInFlight.compareAndSet(false, true)) {
          Log.d(TAG, "Job #$jobId yielded to concurrent in-flight JobScheduler cloud pulse")
          return@launch
        }
        acquiredPulseSlot = true

        // 6. Pro 15 / Pro 28 / Pro 46: ОСНОВНОЙ канал — подтверждённый облачный пульс Firebase Firestore + разбор очереди команд
        val pulseSrc = when (jobId) {
          JOB_ID_NET_RETURN -> "JOB_NET_RETURN"
          JOB_ID_EXPEDITED_WAKE -> "JOB_EXPEDITED"
          JOB_ID_NETWORK_WAKE -> "JOB_NET_WAKE"
          JOB_ID_CHARGING_WAKE -> "JOB_CHARGING_WAKE"
          JOB_ID_BATTERY_RECOVERY_WAKE -> "JOB_BATTERY_OK_WAKE"
          else -> "JOB_PERIODIC"
        }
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
          Log.i(TAG, "JobScheduler cloud(ok=$cloudOk) + MQTT WAN verified live (jobId=$jobId, childId=$childId)")
        } else if (cloudOk) {
          Log.i(TAG, "JobScheduler Firebase cloud pulse confirmed (MQTT offline, jobId=$jobId, childId=$childId)")
        } else {
          needsReschedule = true
          scheduleWaitForNetworkReturn(appContext, wifiOnly = !boot.allowMobileData)
          Log.w(TAG, "JobScheduler cloud & WAN not ready yet -> requesting OS reschedule (jobId=$jobId, childId=$childId)")
        }
        if (cloudOk || connectedOk) {
          com.example.util.ApkUpdateInstaller.checkAndAutoInstallGitHubRelease(
            context = appContext,
            isChildRole = true,
            childId = childId
          )
        }
        // Pro 29: Если MQTT=OK, но Firebase не подтвердился — не ждём 15 минут, ставим быстрый повтор через 25с!
        if (!cloudOk && connectedOk) {
          scheduleImmediateNetworkWake(appContext, 25_000L)
        }

        val nowLogMs = System.currentTimeMillis()
        val shouldLogDiag = !fgsStarted || !cloudOk || !connectedOk || (nowLogMs - lastPeriodicJobLogMs) >= 30L * 60_000L
        if (shouldLogDiag) {
          lastPeriodicJobLogMs = nowLogMs
          val lanUp = DirectP2pSocketEngine.isChildLanServerActive()
          val resSummary = com.example.util.XiaomiDiagnosticsHelper.collectRuntimeResourceSummary()
          com.example.util.DeviceControlDebugger.logEventImmediate(
            action = "СТОРОЖ_ПРОБУЖДЕНИЕ",
            details = "JobScheduler #$jobId ($pulseSrc): FGS=$fgsStarted, Firebase=${if (cloudOk) "OK" else "СБОЙ"}, MQTT=${if (connectedOk) "OK" else "СБОЙ"}, LAN=$lanUp, сеть=${DirectP2pSocketEngine.getActiveNetworkTypeLabel()}, 4G=${boot.allowMobileData}, $resSummary",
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
      } catch (ce: CancellationException) {
        Log.d(TAG, "KidsGuardBootJobService job #$jobId cancelled by system")
        throw ce
      } catch (e: Exception) {
        needsReschedule = true
        Log.e(TAG, "KidsGuardBootJobService error (jobId=$jobId): ${e.message}")
      } finally {
        if (acquiredPulseSlot) {
          cloudPulseInFlight.set(false)
        }
        activeJobs.remove(jobId)
        try {
          jobFinished(params, needsReschedule)
        } catch (_: Exception) {}
      }
    }
    activeJobs[jobId] = job
    return true
  }

  override fun onStopJob(params: JobParameters?): Boolean {
    val jobId = params?.jobId
    if (jobId != null) {
      activeJobs.remove(jobId)?.cancel()
    } else {
      activeJobs.values.forEach { it.cancel() }
      activeJobs.clear()
    }
    return true
  }

  override fun onDestroy() {
    activeJobs.values.forEach { it.cancel() }
    activeJobs.clear()
    jobScope.cancel()
    super.onDestroy()
  }

  companion object {
    private const val JOB_ID_PERIODIC = 44083
    private const val JOB_ID_NETWORK_WAKE = 44084
    private const val JOB_ID_NET_RETURN = 44085
    private const val JOB_ID_EXPEDITED_WAKE = 44086
    internal const val JOB_ID_CHARGING_WAKE = 44087
    internal const val JOB_ID_BATTERY_RECOVERY_WAKE = 44088
    private const val PERIODIC_INTERVAL_MS = 15L * 60L * 1000L // minimum Android JobScheduler periodic interval
    internal const val JOB_CLOUD_PULSE_DEDUP_WINDOW_MS = 15_000L
    internal const val BATTERY_RECOVERY_ARM_THRESHOLD_PCT = 22

    private val cloudPulseInFlight = AtomicBoolean(false)
    @Volatile
    private var lastPeriodicJobLogMs: Long = 0L

    /**
     * Pro 28 (Bug #1): Предотвращает самоотмену и дублирование облачных пульсов,
     * когда Android одновременно запускает несколько JobScheduler-задач при пробуждении.
     */
    internal fun shouldSkipDuplicateJobCloudPulse(
      pulseInFlight: Boolean,
      lastConfirmedPulseMs: Long,
      nowMs: Long,
      dedupWindowMs: Long = JOB_CLOUD_PULSE_DEDUP_WINDOW_MS
    ): Boolean {
      if (pulseInFlight) return true
      if (lastConfirmedPulseMs > 0L && (nowMs - lastConfirmedPulseMs) in 0L until dedupWindowMs) {
        return true
      }
      return false
    }

    /**
     * Pro 46: На Android 8–16 / HyperOS 3 манифестный ресивер `ACTION_POWER_CONNECTED` заблокирован системой
     * для выгруженных процессов. Персистентный JobScheduler с `setRequiresCharging(true)` — официальный
     * механизм ядра, который гарантированно будит убитый процесс в момент подключения зарядки!
     */
    internal fun shouldArmChargingWakeJob(isChargingNow: Boolean): Boolean = !isChargingNow

    /**
     * Pro 46: Когда заряд ребёнка падает <= 22% или включается Power Save Mode (Xiaomi HyperOS <20%),
     * взводим персистентный JobScheduler с `setRequiresBatteryNotLow(true)`: как только заряд восстановится
     * выше порога низкого заряда, ядро Android немедленно разбудит KidsGuard без ручного входа в приложение!
     */
    internal fun shouldArmBatteryRecoveryJob(batteryPct: Int, powerSaveMode: Boolean): Boolean {
      if (powerSaveMode) return true
      return batteryPct in 1..BATTERY_RECOVERY_ARM_THRESHOLD_PCT
    }

    /**
     * Pro 47: Не расходуем системную квоту Expedited Job Android 16 впустую и не плодим
     * параллельные потоки на старте, если Foreground-служба уже жива и облачный пульс свежий!
     */
    internal fun shouldScheduleExpeditedWakeNow(
      fgsScopeActive: Boolean,
      cloudPulseFresh: Boolean
    ): Boolean = !fgsScopeActive || !cloudPulseFresh

    fun scheduleAll(context: Context) {
      schedulePeriodic(context)
      scheduleImmediateNetworkWake(context)
      if (shouldScheduleExpeditedWakeNow(
          fgsScopeActive = KidsGuardBackgroundService.isScopeActive(),
          cloudPulseFresh = com.example.data.cloud.FirestoreCloudBridge.isLastCloudPulseFresh(180_000L)
        )
      ) {
        scheduleExpeditedNetworkWake(context)
      }
      schedulePowerRecoveryJobsIfNeeded(context)
    }

    /**
     * Pro 46: Взводит персистентные системные триггеры пробуждения по подключению зарядки и выходу
     * из низкого заряда (<20% HyperOS PowerKeeper), если устройство сейчас не на зарядке или заряд низкий.
     */
    fun schedulePowerRecoveryJobsIfNeeded(context: Context) {
      try {
        val appContext = context.applicationContext
        val battIntent = try {
          appContext.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) {
          null
        }
        val level = battIntent?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battIntent?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)?.takeIf { it > 0 } ?: 100
        val batteryPct = if (level >= 0) ((level * 100) / scale).coerceIn(0, 100) else -1
        val status = battIntent?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
          status == android.os.BatteryManager.BATTERY_STATUS_FULL
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val powerSave = try { pm?.isPowerSaveMode == true } catch (_: Exception) { false }

        if (shouldArmChargingWakeJob(isCharging)) {
          scheduleChargingWake(appContext)
        }
        if (shouldArmBatteryRecoveryJob(batteryPct, powerSave)) {
          scheduleBatteryRecoveryWake(appContext)
        }
      } catch (e: Exception) {
        Log.w(TAG, "schedulePowerRecoveryJobsIfNeeded notice: ${e.message}")
      }
    }

    /**
     * Pro 46: Персистентная задача ожидания подключения зарядного устройства (без короткого дедлайна).
     * Если Xiaomi HyperOS 3 убил KidsGuard при низком заряде (<20%), в момент подключения кабеля
     * ядро Android гарантированно запустит KidsGuard и восстановит связь.
     */
    fun scheduleChargingWake(context: Context) {
      try {
        val appContext = context.applicationContext
        val js = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val existing = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
          js.getPendingJob(JOB_ID_CHARGING_WAKE)
        } else {
          js.allPendingJobs.firstOrNull { it.id == JOB_ID_CHARGING_WAKE }
        }
        if (existing != null) return

        val comp = ComponentName(appContext, KidsGuardBootJobService::class.java)
        val info = JobInfo.Builder(JOB_ID_CHARGING_WAKE, comp)
          .setRequiresCharging(true)
          .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
          .setMinimumLatency(3_000L)
          .setPersisted(true)
          .build()
        js.schedule(info)
        Log.d(TAG, "Scheduled persisted charging-wake JobScheduler (#$JOB_ID_CHARGING_WAKE)")
      } catch (e: Exception) {
        Log.w(TAG, "scheduleChargingWake failed: ${e.message}")
      }
    }

    /**
     * Pro 46: Персистентная задача ожидания выхода батареи из низкого уровня (setRequiresBatteryNotLow).
     * Работает на Android 8–16 вместо заблокированного манифестного `ACTION_BATTERY_OKAY`.
     */
    fun scheduleBatteryRecoveryWake(context: Context) {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
      try {
        val appContext = context.applicationContext
        val js = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val existing = js.getPendingJob(JOB_ID_BATTERY_RECOVERY_WAKE)
        if (existing != null) return

        val comp = ComponentName(appContext, KidsGuardBootJobService::class.java)
        val info = JobInfo.Builder(JOB_ID_BATTERY_RECOVERY_WAKE, comp)
          .setRequiresBatteryNotLow(true)
          .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
          .setMinimumLatency(3_000L)
          .setPersisted(true)
          .build()
        js.schedule(info)
        Log.d(TAG, "Scheduled persisted battery-recovery JobScheduler (#$JOB_ID_BATTERY_RECOVERY_WAKE)")
      } catch (e: Exception) {
        Log.w(TAG, "scheduleBatteryRecoveryWake failed: ${e.message}")
      }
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
