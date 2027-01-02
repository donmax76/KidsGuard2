package com.example.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.data.cloud.CloudSyncManager
import com.example.data.local.KidsGuardDatabase
import com.example.util.DeviceUsageTracker
import com.example.util.ScreenShotManager
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

private const val TAG = "KidsGuardBgService"
private const val CHANNEL_ID = "kidsguard_protection_channel"
private const val NOTIFICATION_ID = 9001

class KidsGuardBackgroundService : Service() {
  private val serviceExceptionHandler = CoroutineExceptionHandler { _, throwable ->
    Log.e(TAG, "Recovered uncaught KidsGuardBackgroundService coroutine error: ${throwable.message}", throwable)
  }
  private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob() + serviceExceptionHandler)
  // Pro 30: Ограниченный пул IO-корутин (4 потока вместо 64) — удерживает процесс ребёнка в пределах 25–35 потоков.
  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  private val bgIoDispatcher = Dispatchers.IO.limitedParallelism(4)
  internal fun isServiceScopeAlive(): Boolean = serviceScope.isActive
  private var locationManager: LocationManager? = null
  private var bgLocationListener: LocationListener? = null
  private var fusedClient: com.google.android.gms.location.FusedLocationProviderClient? = null
  private var fusedCallback: com.google.android.gms.location.LocationCallback? = null
  private lateinit var cloudSync: CloudSyncManager
  private var activeChildId: Long = 0L
  private var isGpsTrackingStarted = false
  private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

  private var protectionLoopJob: Job? = null

  private fun acquireChildWifiLockIfNeeded() {
    val shouldHold = shouldHoldChildWifiLockNow(
      screenInteractive = DeviceUsageTracker.isInteractive(applicationContext),
      liveStreamActive = KidsGuardAccessibilityService.isLiveStreamingActiveNow()
    )
    if (!shouldHold) {
      releaseChildWifiLock()
      return
    }
    try {
      if (wifiLock?.isHeld == true) return
      val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager ?: return
      val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
      } else {
        @Suppress("DEPRECATION")
        android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
      }
      wifiLock = wm.createWifiLock(lockMode, "KidsGuard:ChildLiveStreamWifiLock").apply {
        setReferenceCounted(false)
        acquire()
      }
    } catch (e: Exception) {
      Log.w(TAG, "WifiLock acquire notice: ${e.message}")
    }
  }

  private fun releaseChildWifiLock() {
    try {
      if (wifiLock?.isHeld == true) wifiLock?.release()
    } catch (_: Exception) {}
    wifiLock = null
  }

  // Окно измерения расхода энергии приложения начинается при отключении зарядки.
  // При подключении или отключении зарядки мгновенно будим сокет и отправляем родителю актуальный заряд и PONG!
  private val powerConnectionReceiver = object : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      when (intent?.action) {
        Intent.ACTION_POWER_CONNECTED -> com.example.util.AppEnergyMeter.reset(applicationContext)
        Intent.ACTION_POWER_DISCONNECTED -> {
          com.example.util.AppEnergyMeter.startWindow(applicationContext)
          // Pro 46: Как только телефон сняли с зарядки — сразу взводим системный триггер пробуждения по следующему подключению кабеля
          KidsGuardBootJobService.scheduleChargingWake(applicationContext)
        }
        Intent.ACTION_BATTERY_LOW,
        Intent.ACTION_BATTERY_OKAY,
        PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
          // При просадке заряда или включении/выключении энергосбережения сразу страхуем Doze-сторож и JobScheduler
          com.example.receiver.KidsGuardWatchdogReceiver.scheduleWatchdog(applicationContext)
          KidsGuardBootJobService.scheduleAll(applicationContext)
          if (intent.action == Intent.ACTION_BATTERY_LOW) {
            KidsGuardBootJobService.scheduleBatteryRecoveryWake(applicationContext)
            KidsGuardBootJobService.scheduleChargingWake(applicationContext)
          }
        }
      }
      wakeSocketAndSendHeartbeatNow(intent?.action ?: "POWER_STATE_CHANGED")
    }
  }

  @Volatile
  private var screenOffSinceMs: Long = 0L

  private val dozeHeartbeatReceiver = object : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      if (intent?.action == ACTION_DOZE_STANDBY_PULSE) {
        if (!DeviceUsageTracker.isInteractive(applicationContext)) {
          scheduleNextDozeStandbyPulse()
          wakeSocketAndSendHeartbeatNow("DOZE_STANDBY_PULSE")
        } else {
          cancelDozeStandbyPulse()
        }
      }
    }
  }

  private fun scheduleNextDozeStandbyPulse() {
    // Объединено с единым энергосберегающим сторожем KidsGuardWatchdogReceiver (раз в 10 мин),
    // чтобы два конкурирующих AlarmManager не будили процессор по ~37 раз в час!
    com.example.receiver.KidsGuardWatchdogReceiver.scheduleWatchdog(applicationContext)
  }

  private fun cancelDozeStandbyPulse() {
    try {
      val am = getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager ?: return
      val intent = Intent(ACTION_DOZE_STANDBY_PULSE).apply {
        setPackage(packageName)
      }
      val pi = PendingIntent.getBroadcast(
        applicationContext,
        9402,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      )
      am.cancel(pi)
    } catch (_: Exception) {}
  }

  // Погас экран — живого просмотра быть не может: сразу гасим стрим, GPS и переводим сеть в экономный режим (1 сокет),
  // а при включении экрана мгновенно будим сокет и синхронизируем статистику приложений!
  private val screenOffReceiver = object : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      when (intent?.action) {
        Intent.ACTION_SCREEN_OFF -> {
          screenOffSinceMs = System.currentTimeMillis()
          releaseChildWifiLock()
          try {
            KidsGuardAccessibilityService.stopLiveStreamingWindow()
          } catch (_: Exception) {}
          // Не отключаем фоновый GPS полностью при погашенном экране, если трекинг включён:
          // переводим его в энергосберегающий дорожный режим (раз в 2,5 мин / 80 м, <1% батареи/день).
          if (com.example.location.LiveLocationTracker.isGpsTrackingAllowed) {
            startGpsTracking(requestImmediateFix = false)
          } else {
            stopGpsTracking()
          }
          cancelDozeStandbyPulse()
          com.example.data.cloud.DirectP2pSocketEngine.onChildScreenStateChanged(false)
          scheduleNextDozeStandbyPulse()
          wakeSocketAndSendHeartbeatNow("SCREEN_OFF")
        }
        Intent.ACTION_SCREEN_ON,
        Intent.ACTION_USER_PRESENT -> {
          screenOffSinceMs = 0L
          cancelDozeStandbyPulse()
          com.example.data.cloud.DirectP2pSocketEngine.onChildScreenStateChanged(true)
          wakeSocketAndSendHeartbeatNow("SCREEN_ON")
          if (com.example.location.LiveLocationTracker.isGpsTrackingAllowed && !isGpsTrackingStarted) {
            startGpsTracking(requestImmediateFix = false)
          }
          if (intent.action == Intent.ACTION_USER_PRESENT) {
            serviceScope.launch(bgIoDispatcher) {
              delay(900L)
              com.example.data.cloud.FirestoreCloudBridge.verifyOrRetryConnection(applicationContext, force = false)
              com.example.data.cloud.DirectP2pSocketEngine.ensureChildLanServerRunning()
              com.example.location.SystemLocationController.executePendingOnUnlockIfAny(applicationContext) { ok, _ ->
                if (ok && com.example.location.LiveLocationTracker.isGpsTrackingAllowed) {
                  serviceScope.launch(Dispatchers.Main) {
                    startGpsTracking(requestImmediateFix = true)
                  }
                }
                serviceScope.launch(bgIoDispatcher) {
                  if (activeChildId > 0) publishLiveDiagnostics(activeChildId)
                }
              }
              if (activeChildId > 0) {
                DeviceUsageTracker.syncRealUsageStats(applicationContext, activeChildId, force = false)
              }
              // Pro 43: Если обновление скачалось пока экран был выключен — запускаем автоустановку с автокликером!
              com.example.util.ApkUpdateInstaller.resumePendingChildAutoInstallIfReady(applicationContext)
            }
          }
        }
        android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
          val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
          val isPowerSave = pm?.isPowerSaveMode == true
          val batt = readBatteryLevel()
          com.example.util.DeviceControlDebugger.logEventImmediate(
            action = "РЕЖИМ_ЭНЕРГОСБЕРЕЖЕНИЯ",
            details = "Системный режим энергосбережения ${if (isPowerSave) "ВКЛЮЧЁН" else "ВЫКЛЮЧЕН"} (заряд=$batt%) — подтверждаем связь через Firebase HTTPS",
            status = if (isPowerSave) "WARNING" else "INFO",
            source = "CHILD"
          )
          wakeSocketAndSendHeartbeatNow(if (isPowerSave) "POWER_SAVE_ON" else "POWER_SAVE_OFF")
          if (isPowerSave) {
            KidsGuardBootJobService.scheduleImmediateNetworkWake(applicationContext, 30_000L)
          }
        }
      }
    }
  }

  private fun wakeSocketAndSendHeartbeatNow(reason: String) {
    if (com.example.location.LiveLocationTracker.isEmulator()) return
    // Pro 24: До разблокировки хранилища (Direct Boot) не открываем Room/Firebase SQLite!
    if (!isDeviceStorageUnlocked()) return
    // Pro.91: Foreground-служба уже защищена системой — НЕ берём лишний PARTIAL_WAKE_LOCK на каждый SCREEN_ON/OFF!
    serviceScope.launch(bgIoDispatcher) {
      try {
        val dao = KidsGuardDatabase.getDatabase(applicationContext).kidsGuardDao()
        val bootCfg = com.example.util.BootPrefs.load(applicationContext)
        val cfg = dao.getFamilyConfigOnce()
        if (cfg?.selectedRole != "CHILD" && bootCfg.permanentHardwareRole != "CHILD" && bootCfg.role != "CHILD") return@launch
        val cid = activeChildId.takeIf { it > 0 }
          ?: cfg?.thisDeviceChildId?.takeIf { it > 0 }
          ?: bootCfg.childId.takeIf { it > 0 }
          ?: cfg?.currentActiveChildId?.takeIf { it > 0 }
          ?: 1L
        activeChildId = cid

        com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
        com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(bootCfg.allowMobileData, "FGS_SCREEN")
        if (bootCfg.pairingCode.length >= 6) {
          com.example.data.cloud.DirectP2pSocketEngine.updateBoundPairingCode(bootCfg.pairingCode)
          com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(applicationContext, cid, bootCfg.pairingCode)
        }
        com.example.data.cloud.DirectP2pSocketEngine.startEngine("CHILD", cid)
        if (com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
          acquireChildWifiLockIfNeeded()
          val batt = readBatteryLevel()
          if (batt in 1..100) {
            dao.updateChildBattery(cid, batt)
            cloudSync.upsertBatteryLevel(cid, batt)
          }
          val standbyLabel = if (!DeviceUsageTracker.isInteractive(applicationContext)) {
            buildStandbyScreenOffLabel(batt)
          } else ""
          // Pro 15: Мгновенный подтверждённый облачный пульс в Firebase Firestore при смене экрана
          com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
            context = applicationContext,
            childId = cid,
            rawPairingCode = bootCfg.pairingCode,
            pulseSource = "SCREEN_$reason",
            standbyTextOverride = standbyLabel
          )
          if (reason != "SCREEN_OFF" && !com.example.data.cloud.DirectP2pSocketEngine.hasHealthyLiveWan(maxSilentMs = 95_000L)) {
            com.example.data.cloud.DirectP2pSocketEngine.probeOrReconnectWanForWake(
              maxProbeWaitMs = 2_500L,
              maxReconnectWaitMs = 6_000L
            )
          }
          com.example.data.cloud.RealtimeCloudRelay.publishChildPong(cid)
          if (standbyLabel.isNotBlank()) {
            cloudSync.updateActiveAppOnly(cid, standbyLabel)
          }
        } else {
          KidsGuardBootJobService.scheduleWaitForNetworkReturn(
            applicationContext,
            wifiOnly = !bootCfg.allowMobileData
          )
        }
      } catch (_: Exception) {}
    }
  }

  private fun buildStandbyScreenOffLabel(batt: Int): String {
    if (screenOffSinceMs == 0L) screenOffSinceMs = System.currentTimeMillis()
    val idleMin = ((System.currentTimeMillis() - screenOffSinceMs) / 60_000L).coerceAtLeast(0L)
    val idleSuffix = if (idleMin >= 1L) " • не используется $idleMin мин." else ""
    val isCharging = com.example.util.AppEnergyMeter.isCharging(applicationContext)
    return if (isCharging) {
      "🌙 Экран выключен (на зарядке ${if (batt in 1..100) "$batt%" else ""}$idleSuffix)"
    } else {
      "🌙 Телефон не используется • Экран выключен$idleSuffix"
    }
  }

  private fun registerPowerMeter() {
    try {
      val filter = android.content.IntentFilter().apply {
        addAction(Intent.ACTION_POWER_CONNECTED)
        addAction(Intent.ACTION_POWER_DISCONNECTED)
        addAction(Intent.ACTION_BATTERY_LOW)
        addAction(Intent.ACTION_BATTERY_OKAY)
        addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
      }
      androidx.core.content.ContextCompat.registerReceiver(
        applicationContext,
        powerConnectionReceiver,
        filter,
        androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
      )
      if (com.example.util.AppEnergyMeter.isCharging(applicationContext)) {
        com.example.util.AppEnergyMeter.reset(applicationContext)
      } else {
        com.example.util.AppEnergyMeter.startWindow(applicationContext)
      }
    } catch (_: Exception) {
    }
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    isRunning = true
    instance = this
    com.example.util.BootPrefs.recordBackgroundStartupForVersion(
      applicationContext,
      com.example.BuildConfig.VERSION_CODE,
      "BACKGROUND_SERVICE"
    )
    createNotificationChannel()
    registerPowerMeter()
    registerScreenOffReceiver()
    acquireChildWifiLockIfNeeded()
    // Проекция экрана не может быть активна сразу при старте процесса (токен согласия
    // хранится только в памяти). Не объявляем MEDIA_PROJECTION FGS без реальной проекции —
    // иначе система всё время считает приложение «транслирующим экран» и держит его в разряде.
    promoteToForeground(includeMediaProjection = false)

    cloudSync = CloudSyncManager(applicationContext)
    locationManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    fusedClient = try {
      com.google.android.gms.location.LocationServices.getFusedLocationProviderClient(applicationContext)
    } catch (_: Exception) {
      null
    }

    ensureProtectionLoopsRunning()
    com.example.receiver.KidsGuardWatchdogReceiver.scheduleWatchdog(applicationContext)
    KidsGuardBootJobService.schedulePeriodic(applicationContext)
    KidsGuardBootJobService.schedulePowerRecoveryJobsIfNeeded(applicationContext)
  }

  @Volatile
  private var lastFgsIncludedLocation: Boolean = false

  @Volatile
  private var lastFgsIncludedMediaProjection: Boolean = false

  private fun hasAnyLocationPermission(): Boolean {
    val fine = androidx.core.content.ContextCompat.checkSelfPermission(
      this,
      android.Manifest.permission.ACCESS_FINE_LOCATION
    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    val coarse = androidx.core.content.ContextCompat.checkSelfPermission(
      this,
      android.Manifest.permission.ACCESS_COARSE_LOCATION
    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    return fine || coarse
  }

  private fun promoteToForeground(includeMediaProjection: Boolean) {
    val notifTitle = if (includeMediaProjection) {
      "KidsGuard • Прямая трансляция экрана и защита"
    } else {
      "KidsGuard • Фоновая защита"
    }
    // Pro.91: НЕ заявляем FOREGROUND_SERVICE_TYPE_LOCATION, пока GPS-трекинг выключен!
    // Иначе MIUI/Android постоянно приписывает расход подсистемы геолокации нашему приложению.
    val includeLocation = hasAnyLocationPermission() && com.example.location.LiveLocationTracker.isGpsTrackingAllowed
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        var fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        if (includeLocation) {
          fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        if (includeMediaProjection) {
          fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        startForeground(
          NOTIFICATION_ID,
          buildForegroundNotification(notifTitle),
          fgsType
        )
        lastFgsIncludedLocation = includeLocation
        lastFgsIncludedMediaProjection = includeMediaProjection
      } else {
        startForeground(NOTIFICATION_ID, buildForegroundNotification(notifTitle))
        lastFgsIncludedLocation = includeLocation
        lastFgsIncludedMediaProjection = includeMediaProjection
      }
    } catch (e: Exception) {
      Log.e(TAG, "startForeground fallback: ${e.message}")
      try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          startForeground(
            NOTIFICATION_ID,
            buildForegroundNotification("KidsGuard • Фоновая защита"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
          )
        } else {
          startForeground(NOTIFICATION_ID, buildForegroundNotification("KidsGuard • Фоновая защита"))
        }
        lastFgsIncludedLocation = false
        lastFgsIncludedMediaProjection = false
      } catch (_: Exception) {}
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val childId = intent?.getLongExtra("CHILD_ID", 0L) ?: 0L
    if (childId > 0) {
      activeChildId = childId
    }
    val enableProj = intent?.getBooleanExtra("ENABLE_PROJECTION_FGS", false) == true
    // Pro 43: ВСЕГДА вызываем promoteToForeground в onStartCommand — на Android 14–16 / HyperOS 3
    // повторный startForegroundService() без startForeground() роняет процесс по FGS-таймауту!
    promoteToForeground(includeMediaProjection = enableProj)
    if (enableProj) {
      val projCode = intent?.getIntExtra("PROJECTION_RESULT_CODE", 0) ?: 0
      val projData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        intent?.getParcelableExtra("PROJECTION_RESULT_DATA", Intent::class.java)
      } else {
        @Suppress("DEPRECATION")
        intent?.getParcelableExtra("PROJECTION_RESULT_DATA")
      }
      val resolvedPair = if (projCode != 0 && projData != null) {
        Pair(projCode, projData)
      } else {
        ScreenShotManager.getPendingProjectionConsent()
      }
      if (resolvedPair != null) {
        ScreenShotManager.startMediaProjection(applicationContext, resolvedPair.first, resolvedPair.second)
      }
    }
    // Если основной цикл защиты был отменён/остановлен OEM — гарантированно перезапускаем его!
    ensureProtectionLoopsRunning()
    if (!isGpsTrackingStarted && com.example.location.LiveLocationTracker.isGpsTrackingAllowed) {
      startGpsTracking(requestImmediateFix = false)
    }
    acquireChildWifiLockIfNeeded()
    val forceWake = intent?.getBooleanExtra("FORCE_FOREGROUND_WAKE", false) == true
    if (intent?.getBooleanExtra("POST_UPDATE_RECOVERY", false) == true) {
      runPostUpdateBackgroundRecovery(activeChildId.takeIf { it > 0L } ?: 1L)
    } else if (forceWake || intent?.getBooleanExtra("KEEPALIVE_PULSE", false) == true) {
      val lockRepair = intent?.getBooleanExtra("LOCK_NEEDS_REPAIR", false) == true
      runDozeKeepalivePulse(
        initialChildId = activeChildId.takeIf { it > 0L } ?: 1L,
        lockNeedsRepair = lockRepair,
        forceCloudReset = forceWake
      )
    }
    return START_STICKY
  }

  private val dozeKeepalivePulseRunning = java.util.concurrent.atomic.AtomicBoolean(false)

  /**
   * v3.3.37 Pro 14 / Pro 43: Doze-устойчивый системный пульс внутри Foreground-службы.
   * При forceCloudReset=true (открытие приложения ребёнком) принудительно сбрасывает зависший
   * после долгого сна HyperOS канал Firestore и переподключает слушатель команд + MQTT.
   */
  fun runDozeKeepalivePulse(
    initialChildId: Long,
    lockNeedsRepair: Boolean = false,
    forceCloudReset: Boolean = false
  ) {
    if (!dozeKeepalivePulseRunning.compareAndSet(false, true)) return
    serviceScope.launch(bgIoDispatcher) {
      var wakeLock: android.os.PowerManager.WakeLock? = null
      try {
        val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        wakeLock = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "KidsGuard:DozeKeepalivePulse")?.apply {
          setReferenceCounted(false)
          acquire(16_000L)
        }
        val bootCfg = com.example.util.BootPrefs.load(applicationContext)
        val cid = initialChildId.takeIf { it > 0L }
          ?: activeChildId.takeIf { it > 0L }
          ?: bootCfg.childId.takeIf { it > 0L }
          ?: 1L
        activeChildId = cid

        com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
        com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(bootCfg.allowMobileData, "FGS_DOZE_PULSE")
        if (forceCloudReset) {
          com.example.data.cloud.FirestoreCloudBridge.resetNetworkChannelIfNeeded(
            applicationContext,
            "FGS_FORCE_WAKE",
            force = true
          )
        }
        if (bootCfg.pairingCode.length >= 6) {
          com.example.data.cloud.DirectP2pSocketEngine.updateBoundPairingCode(bootCfg.pairingCode)
          com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(
            context = applicationContext,
            childId = cid,
            rawPairingCode = bootCfg.pairingCode,
            forceRestart = forceCloudReset
          )
        }
        com.example.data.cloud.DirectP2pSocketEngine.startEngine("CHILD", cid)
        KidsGuardBootJobService.schedulePeriodic(applicationContext)

        if (lockNeedsRepair || (com.example.util.BootPrefs.isDeviceLocked(applicationContext) &&
            !(KidsGuardAccessibilityService.isTotalLockOverlayShowing() || LockOverlayService.isShowingTotalLockOverlay))
        ) {
          com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(cid, true)
          com.example.util.DeviceTotalLockManager.enforceTotalLock(
            applicationContext,
            com.example.util.BootPrefs.getDeviceLockReason(applicationContext),
            persistToBootPrefs = false
          )
        }

        if (com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
          acquireChildWifiLockIfNeeded()
          // Pro 15: 1) ОСНОВНОЙ канал — подтверждённый облачный пульс Firebase + разбор очереди команд
          val cloudOk = com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
            context = applicationContext,
            childId = cid,
            rawPairingCode = bootCfg.pairingCode,
            pulseSource = "FGS_DOZE_PULSE"
          )
          // 2) Резервный канал MQTT
          val hadLiveBefore = com.example.data.cloud.DirectP2pSocketEngine.hasHealthyChildCompatibleWan(maxSilentMs = 95_000L)
          val wanReady = com.example.data.cloud.DirectP2pSocketEngine.performDozeKeepalivePulse(
            maxProbeWaitMs = 2_000L,
            maxReconnectWaitMs = 7_500L
          )
          if (wanReady && !hadLiveBefore) {
            com.example.data.cloud.RealtimeCloudRelay.hydrateCacheFromLocalDbIfEmpty()
            com.example.data.cloud.RealtimeCloudRelay.publishChildPong(cid)
          } else if (!cloudOk || !wanReady) {
            com.example.util.DeviceControlDebugger.logEvent(
              action = "СТОРОЖ_ПРОБУЖДЕНИЕ",
              details = "Пульс FGS: Firebase=${if (cloudOk) "OK" else "СБОЙ"}, MQTT=${if (wanReady) "OK" else "СБОЙ"}, сеть=${com.example.data.cloud.DirectP2pSocketEngine.getActiveNetworkTypeLabel()}, 4G=${bootCfg.allowMobileData}, каналы=${com.example.data.cloud.DirectP2pSocketEngine.getConnectedChildWanSummary()}",
              status = if (!cloudOk && !wanReady) "WARNING" else "INFO",
              source = "CHILD"
            )
            if (!cloudOk && !wanReady) {
              KidsGuardBootJobService.scheduleWaitForNetworkReturn(
                applicationContext,
                wifiOnly = !bootCfg.allowMobileData
              )
            }
          }
          Log.d(TAG, "DozeKeepalivePulse Pro15 complete (childId=$cid, cloudOk=$cloudOk, wanReady=$wanReady, brokers=${com.example.data.cloud.DirectP2pSocketEngine.getConnectedChildWanSummary()})")
          com.example.util.ApkUpdateInstaller.checkAndAutoInstallGitHubRelease(
            context = applicationContext,
            isChildRole = true,
            childId = cid
          )
        } else {
          com.example.util.DeviceControlDebugger.logEvent(
            action = "СТОРОЖ_ПРОБУЖДЕНИЕ",
            details = "Пульс FGS пропущен: сеть недоступна или запрещена (тип=${com.example.data.cloud.DirectP2pSocketEngine.getActiveNetworkTypeLabel()}, allow4G=${bootCfg.allowMobileData})",
            status = "WARNING",
            source = "CHILD"
          )
          KidsGuardBootJobService.scheduleWaitForNetworkReturn(
            applicationContext,
            wifiOnly = !bootCfg.allowMobileData
          )
        }
      } catch (e: Exception) {
        Log.w(TAG, "DozeKeepalivePulse warning: ${e.message}")
      } finally {
        dozeKeepalivePulseRunning.set(false)
        try {
          if (wakeLock?.isHeld == true) wakeLock.release()
        } catch (_: Exception) {}
      }
    }
  }

  /**
   * v3.3.37 Pro 13: Полное фоновое восстановление после обновления APK (MY_PACKAGE_REPLACED)
   * внутри Foreground-службы (без 10-секундного ANR-лимита BroadcastReceiver!):
   * ждём настоящего CONNACK, отправляем обновлённую версию, уведомление и серию живых CHILD_PONG (+0с, +3с, +8с).
   */
  private fun runPostUpdateBackgroundRecovery(initialChildId: Long) {
    serviceScope.launch(bgIoDispatcher) {
      try {
        val dao = KidsGuardDatabase.getDatabase(applicationContext).kidsGuardDao()
        val bootCfg = com.example.util.BootPrefs.load(applicationContext)
        val cfg = dao.getFamilyConfigOnce()
        val cid = initialChildId.takeIf { it > 0L }
          ?: cfg?.thisDeviceChildId?.takeIf { it > 0L }
          ?: bootCfg.childId.takeIf { it > 0L }
          ?: dao.getAllChildrenOnce().firstOrNull()?.id
          ?: 1L
        activeChildId = cid

        val unifiedBuildVer = com.example.util.CoreEngineHotUpdater.syncUnifiedBuildConfigVersion(applicationContext, cid)
        val apkVer = com.example.util.AppVersionInfo.installedApkVersion(applicationContext)
        val childRow = dao.getChildByIdOnce(cid) ?: dao.getAllChildrenOnce().firstOrNull()
        val resolvedCode = childRow?.pairingCode?.trim()?.takeIf { it.length >= 6 }
          ?: com.example.util.BootPrefs.getPairingCode(applicationContext)
        val effectiveAllowMobile = com.example.util.BootPrefs.resolveAuthoritativeChildAllowMobileData(
          bootPrefsAllowMobile = bootCfg.allowMobileData,
          migratedForceEnableNow = false
        )
        if (childRow != null && childRow.allowMobileData != effectiveAllowMobile) {
          try { dao.setChildAllowMobileData(childRow.id, effectiveAllowMobile) } catch (_: Exception) {}
        }

        com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
        com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(effectiveAllowMobile, "FGS_POST_UPDATE")
        if (resolvedCode.length >= 6) {
          com.example.util.BootPrefs.savePairingCode(applicationContext, resolvedCode)
          com.example.data.cloud.DirectP2pSocketEngine.updateBoundPairingCode(resolvedCode)
          com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(
            applicationContext,
            cid,
            resolvedCode
          )
        }
        com.example.data.cloud.DirectP2pSocketEngine.startEngine("CHILD", cid)

        // Pro 15: Первичная фиксация онлайна в Firebase Firestore после обновления APK
        val cloudOk = com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
          context = applicationContext,
          childId = cid,
          rawPairingCode = resolvedCode,
          pulseSource = "POST_UPDATE_RECOVERY"
        )

        val wanReady = if (com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
          com.example.data.cloud.DirectP2pSocketEngine.probeOrReconnectWanForWake(
            forceResetFirst = false,
            maxProbeWaitMs = 3_500L,
            maxReconnectWaitMs = 14_000L
          )
        } else {
          KidsGuardBootJobService.scheduleWaitForNetworkReturn(applicationContext, wifiOnly = !effectiveAllowMobile)
          false
        }
        Log.i(TAG, "Post-update FGS probe finished (childId=$cid, cloudOk=$cloudOk, wanReady=$wanReady, ver=$apkVer)")

        val batt = readBatteryLevel()
        dao.updateChildAppVersion(cid, apkVer)
        dao.setChildUpdatePending(cid, false)
        if (batt in 1..100) dao.updateChildBattery(cid, batt)

        cloudSync.syncChildAppVersion(cid, apkVer)
        if (batt in 1..100) cloudSync.upsertBatteryLevel(cid, batt)
        if (childRow != null) {
          val updated = childRow.copy(
            appVersion = unifiedBuildVer,
            updatePending = false,
            batteryLevel = if (batt in 1..100) batt else childRow.batteryLevel
          )
          com.example.data.cloud.RealtimeCloudRelay.replaceCachedChildProfile(updated)
          cloudSync.upsertChildProfile(updated)
        }
        com.example.data.cloud.RealtimeCloudRelay.publishChildPong(cid)

        val childName = childRow?.name ?: "Ребёнок #$cid"
        val alert = com.example.data.model.AlertNotificationEntity(
          childId = cid,
          type = "REMOTE_UPDATE_COMPLETED",
          title = "✅ Обновление установлено у «$childName»",
          message = "Устройство «$childName» обновилось до v$unifiedBuildVer и автоматически вышло на связь в фоне.",
          extraPayload = unifiedBuildVer,
          timestamp = System.currentTimeMillis()
        )
        dao.insertAlert(alert)
        cloudSync.sendAlert(alert)

        delay(3_000L)
        if (KidsGuardAccessibilityService.instance == null) {
          com.example.util.DeviceSecurityPermissionHelper.restoreAccessibilityServiceAfterOta(applicationContext)
        }
        com.example.data.cloud.RealtimeCloudRelay.publishChildPong(cid)
        KidsGuardAccessibilityService.instance?.triggerImmediateCaptureNow()

        delay(5_000L)
        com.example.data.cloud.RealtimeCloudRelay.publishChildPong(cid)
        KidsGuardAccessibilityService.instance?.triggerImmediateCaptureNow()
      } catch (e: Exception) {
        Log.e(TAG, "runPostUpdateBackgroundRecovery error: ${e.message}")
      }
    }
  }

  override fun onTaskRemoved(rootIntent: Intent?) {
    super.onTaskRemoved(rootIntent)
    // Держим только фоновую защиту (без проекции экрана): пользователь свёл приложение
    // из Recents, живой просмотр в этот момент не нужен и не должен жечь батарею.
    try {
      val cfg = com.example.util.BootPrefs.load(applicationContext)
      val cid = activeChildId.takeIf { it > 0L } ?: cfg.childId.takeIf { it > 0L } ?: 1L
      if (cfg.role == "CHILD" || cfg.permanentHardwareRole == "CHILD") {
        com.example.util.DeviceControlDebugger.logEventImmediate(
          action = "СЛУЖБА_ОСТАНОВЛЕНА",
          details = "KidsGuard смахнули из недавних (onTaskRemoved) — мгновенно перезапускаем FGS + Watchdog(10с) + Expedited Job (сеть=${com.example.data.cloud.DirectP2pSocketEngine.getActiveNetworkTypeLabel()}, 4G=${cfg.allowMobileData})",
          status = "WARNING",
          source = "CHILD"
        )
        com.example.util.SosEmergencySender.sendTamperAlert(
          context = applicationContext,
          alertType = "TAMPER_SWIPE_KILL",
          title = "⚠️ Попытка закрыть KidsGuard из недавних",
          message = "На телефоне ребёнка смахнули KidsGuard из списка недавних приложений — служба автоматически перезапущена.",
          minIntervalMs = 10L * 60_000L
        )
      }
      start(applicationContext, cid, enableProjectionFgs = false, keepalivePulse = true)
      com.example.receiver.KidsGuardWatchdogReceiver.scheduleWatchdog(applicationContext, 15_000L)
      KidsGuardBootJobService.scheduleImmediateNetworkWake(applicationContext, 3_000L)
      KidsGuardBootJobService.scheduleExpeditedNetworkWake(applicationContext)
      KidsGuardBootJobService.schedulePeriodic(applicationContext)
      KidsGuardBootJobService.schedulePowerRecoveryJobsIfNeeded(applicationContext)
    } catch (_: Exception) {}
  }

  private fun isDeviceStorageUnlocked(): Boolean {
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        val um = getSystemService(Context.USER_SERVICE) as? android.os.UserManager
        um?.isUserUnlocked != false
      } else true
    } catch (_: Exception) {
      true
    }
  }

  private fun ensureProtectionLoopsRunning() {
    if (protectionLoopJob?.isActive == true) return
    startProtectionLoops()
  }

  private fun startProtectionLoops() {
    protectionLoopJob?.cancel()
    protectionLoopJob = serviceScope.launch {
      // 0. Мгновенный старт сетевого движка из BootPrefs (Device Protected Storage) даже до разблокировки экрана после ребута
      val wasLockedAtStart = !isDeviceStorageUnlocked()
      val initialBootCfg = com.example.util.BootPrefs.load(applicationContext)
      if (!com.example.location.LiveLocationTracker.isEmulator() &&
          (initialBootCfg.permanentHardwareRole == "CHILD" || initialBootCfg.role == "CHILD")) {
        if (initialBootCfg.childId > 0L) {
          activeChildId = initialBootCfg.childId
        } else if (activeChildId <= 0L) {
          activeChildId = 1L
        }
        com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
        try {
          if (initialBootCfg.pairingCode.length >= 6) {
            com.example.data.cloud.DirectP2pSocketEngine.updateBoundPairingCode(initialBootCfg.pairingCode)
            if (!wasLockedAtStart) {
              com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(applicationContext, activeChildId, initialBootCfg.pairingCode)
              com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
                context = applicationContext,
                childId = activeChildId,
                rawPairingCode = initialBootCfg.pairingCode,
                pulseSource = "FGS_BOOT_START"
              )
            }
          }
          com.example.data.cloud.DirectP2pSocketEngine.startEngine("CHILD", activeChildId)
          com.example.data.cloud.DirectP2pSocketEngine.ensureConnectedAndWake()
          if (!wasLockedAtStart) {
            com.example.data.cloud.RealtimeCloudRelay.publishChildPong(activeChildId)
            KidsGuardDnsFilterVpnService.startOrSyncIfPrepared(applicationContext)
          }
        } catch (_: Exception) {}
      }

      // Ждём разблокировки хранилища после рестарта телефона, прежде чем обращаться к Room SQLite и Firebase
      while (isActive && !isDeviceStorageUnlocked()) {
        delay(2_000L)
      }

      // Pro 28 (Bug #4): Если сервис стартовал в Direct Boot до ввода ПИН-кода — после разблокировки
      // сразу поднимаем Firestore-слушатель, VPN-фильтр и отправляем подтверждённый пульс FGS_UNLOCKED_START!
      if (wasLockedAtStart && !com.example.location.LiveLocationTracker.isEmulator()) {
        try {
          val unlockedBoot = com.example.util.BootPrefs.load(applicationContext)
          if ((unlockedBoot.permanentHardwareRole == "CHILD" || unlockedBoot.role == "CHILD") &&
              unlockedBoot.pairingCode.length >= 6) {
            val unlockCid = activeChildId.takeIf { it > 0L } ?: unlockedBoot.childId.takeIf { it > 0L } ?: 1L
            com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(applicationContext, unlockCid, unlockedBoot.pairingCode)
            com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
              context = applicationContext,
              childId = unlockCid,
              rawPairingCode = unlockedBoot.pairingCode,
              pulseSource = "FGS_UNLOCKED_START"
            )
            KidsGuardDnsFilterVpnService.startOrSyncIfPrepared(applicationContext)
          }
        } catch (_: Exception) {}
      }

      com.example.util.BootPrefs.clearStalePro95PinLockoutOnce(applicationContext)
      val database = KidsGuardDatabase.getDatabase(applicationContext)
      val dao = database.kidsGuardDao()
      runCatching { dao.purgeDnsNoiseFromActivityLogs() }

      // Resolve activeChildId and run immediately on physical Child devices
      while (isActive) {
        if (com.example.location.LiveLocationTracker.isEmulator()) {
          delay(5000)
          continue
        }
        val bootCfg = com.example.util.BootPrefs.load(applicationContext)
        val config = try { dao.getFamilyConfigOnce() } catch (_: Exception) { null }
        val isChildRole = config?.selectedRole == "CHILD" ||
          bootCfg.permanentHardwareRole == "CHILD" ||
          bootCfg.role == "CHILD"
        if (!isChildRole) {
          activeChildId = 0L
          LockOverlayService.stop(applicationContext)
          stopSelf()
          return@launch
        }
        val children = try { dao.getAllChildrenOnce() } catch (_: Exception) { emptyList() }
        val resolvedId = when {
          config != null && config.thisDeviceChildId > 0 && children.any { it.id == config.thisDeviceChildId } -> config.thisDeviceChildId
          bootCfg.childId > 0 && (children.isEmpty() || children.any { it.id == bootCfg.childId }) -> bootCfg.childId
          activeChildId > 0 && children.any { it.id == activeChildId } -> activeChildId
          config != null && config.currentActiveChildId > 0 && children.any { it.id == config.currentActiveChildId } -> config.currentActiveChildId
          children.any { it.isPaired } -> children.first { it.isPaired }.id
          children.isNotEmpty() -> children.last().id
          else -> 1L
        }
        if (resolvedId > 0) {
          activeChildId = resolvedId
          try {
            if (config != null && config.thisDeviceChildId != resolvedId) {
              dao.setThisDeviceChildId(resolvedId)
            }
            if (config != null && config.selectedRole != "CHILD" && bootCfg.permanentHardwareRole == "CHILD") {
              dao.setDeviceRole("CHILD")
            }
          } catch (_: Exception) {}
          break
        }
        delay(1500)
      }

      Log.d(TAG, "Background service running for Child ID: $activeChildId")
      com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
      try {
        com.example.data.cloud.DirectP2pSocketEngine.startEngine("CHILD", activeChildId)
      } catch (_: Exception) {}
      com.example.util.CoreEngineHotUpdater.initializeHotCore(applicationContext)
      com.example.util.XiaomiDiagnosticsHelper.logLatestExitReasonToDebuggerOnce(applicationContext)

      // Сохраняем минимальный boot-конфиг и кэш кода привязки в Device Protected Storage и RealtimeCloudRelay,
      // чтобы сразу после обновления APK телефон соединялся с родителем в фоне БЕЗ открытия главного окна!
      try {
        val bootCfg = dao.getFamilyConfigOnce()
        val bootChild = dao.getChildByIdOnce(activeChildId) ?: dao.getAllChildrenOnce().firstOrNull()
        val bootPrefsSnap = com.example.util.BootPrefs.load(applicationContext)
        val resolvedCode = bootChild?.pairingCode?.trim()?.takeIf { it.length >= 6 }
          ?: com.example.util.BootPrefs.getPairingCode(applicationContext)
        // Pro 32: 4G/LTE никогда не включается автоматически миграциями — строго уважаем сохранённый выбор родителя в BootPrefs.
        val effectiveAllowMobile = com.example.util.BootPrefs.resolveAuthoritativeChildAllowMobileData(
          bootPrefsAllowMobile = bootPrefsSnap.allowMobileData,
          migratedForceEnableNow = false
        )
        if (bootChild != null && bootChild.allowMobileData != effectiveAllowMobile) {
          try { dao.updateChild(bootChild.copy(allowMobileData = effectiveAllowMobile)) } catch (_: Exception) {}
        }
        if (bootChild != null && bootChild.dailyScreenLimitMinutes > 0 &&
          com.example.util.BootPrefs.getDailyScreenLimitMinutes(applicationContext) <= 0
        ) {
          com.example.util.BootPrefs.saveDailyScreenLimitMinutes(applicationContext, bootChild.dailyScreenLimitMinutes)
        }
        if (resolvedCode.length >= 6) {
          com.example.util.BootPrefs.savePairingCode(applicationContext, resolvedCode)
          com.example.data.cloud.DirectP2pSocketEngine.updateBoundPairingCode(resolvedCode)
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
        com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(effectiveAllowMobile, "FGS_BOOT_LOOP")
        com.example.util.BootPrefs.save(
          context = applicationContext,
          role = "CHILD",
          childId = activeChildId,
          allowMobileData = effectiveAllowMobile,
          familyId = bootCfg?.familyId ?: "",
          permanentHardwareRole = "CHILD",
          masterPin = bootCfg?.parentMasterPin,
          pairingCode = resolvedCode.takeIf { it.length >= 6 }
        )
      } catch (_: Exception) {}

      // Мгновенно будим сокет и отправляем PONG + первый кадр экрана родителю при старте сервиса
      try {
        com.example.data.cloud.DirectP2pSocketEngine.ensureConnectedAndWake()
        com.example.data.cloud.RealtimeCloudRelay.publishChildPong(activeChildId)
      } catch (_: Exception) {}

      // CRITICAL SECURITY: НИКОГДА не снимаем блокировку при перезапуске службы!
      // Восстанавливаем статус из BootPrefs (Device Protected Storage) + Room + Authoritative Relay.
      val startupAuthLock = com.example.data.cloud.RealtimeCloudRelay.getAuthoritativeLock(activeChildId)
      val persistedLocked = com.example.util.BootPrefs.isDeviceLocked(applicationContext)
      val persistedLockTs = com.example.util.BootPrefs.getDeviceLockUpdatedAtMs(applicationContext)
      val dbLocked = try { dao.getChildByIdOnce(activeChildId)?.isDeviceLocked == true } catch (_: Exception) { false }
      val shouldBeLockedOnStartup = com.example.util.DeviceTotalLockManager.resolveEffectivePersistedLockState(
        authLocked = startupAuthLock?.first,
        bootPrefsLocked = persistedLocked,
        bootPrefsUpdatedAtMs = persistedLockTs,
        roomDbLocked = dbLocked
      )
      if (shouldBeLockedOnStartup) {
        com.example.util.BootPrefs.saveDeviceLockState(applicationContext, true)
        com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(activeChildId, true)
        dao.setChildDeviceLocked(activeChildId, true)
        com.example.util.DeviceTotalLockManager.enforceTotalLock(
          applicationContext,
          com.example.util.BootPrefs.getDeviceLockReason(applicationContext),
          persistToBootPrefs = false
        )
      } else if (dbLocked && persistedLockTs > 0L) {
        try { dao.setChildDeviceLocked(activeChildId, false) } catch (_: Exception) {}
      }

      // Sync real installed apps from Child's physical phone to Cloud on service start (PRESERVING existing isBlocked & BootPrefs!)
      launch(bgIoDispatcher) {
        try {
          DeviceUsageTracker.ensureDailyMidnightReset(applicationContext, activeChildId)
          val realApps = com.example.util.DeviceAppsProvider.getInstalledLaunchableApps(applicationContext, activeChildId)
          if (realApps.isNotEmpty()) {
            val bootBlockedSet = com.example.util.BootPrefs.getBlockedPackages(applicationContext).map { it.lowercase() }.toSet()
            val bootLimits = com.example.util.BootPrefs.getAppLimitsMap(applicationContext)
            val prevApps = dao.getAppsForChildOnce(activeChildId).associateBy { it.packageName.trim().lowercase() }
            val nowMergeMs = System.currentTimeMillis()
            val merged = realApps.map { app ->
              val key = app.packageName.trim().lowercase()
              val prev = prevApps[key]
              val mustBeBlocked = com.example.util.BootPrefs.resolveChildAppBlockedState(
                dbBlocked = prev?.isBlocked,
                bootBlocked = key in bootBlockedSet,
                explicitDecision = com.example.util.BootPrefs.getRecentExplicitAppBlockEntry(key),
                nowMs = nowMergeMs
              )
              com.example.util.BootPrefs.saveBlockedPackage(applicationContext, app.packageName, mustBeBlocked)
              val effectiveLimit = if ((prev?.dailyLimitMinutes ?: 0) > 0) {
                prev!!.dailyLimitMinutes
              } else {
                bootLimits[key] ?: 0
              }
              if (prev != null) {
                app.copy(
                  isBlocked = mustBeBlocked,
                  dailyLimitMinutes = effectiveLimit,
                  usedMinutesToday = prev.usedMinutesToday
                )
              } else {
                app.copy(
                  isBlocked = mustBeBlocked,
                  dailyLimitMinutes = effectiveLimit
                )
              }
            }
            dao.replaceChildAppsStrictlyFromRemote(activeChildId, merged)
            if (com.example.data.cloud.DirectP2pSocketEngine.isParentActivelyConnected()) {
              cloudSync.uploadChildApps(activeChildId, merged)
            }
          }
          DeviceUsageTracker.syncRealUsageStats(applicationContext, activeChildId)
        } catch (_: Exception) {}
      }

      // 1. Динамически наблюдаем за реальным профилем ребёнка (при любом childId, не застревая на 1L)
      launch {
        // Pro.92: Одноразовый сброс устаревшего gpsTrackingEnabled=true в базе до явной команды родителя!
        try {
          if (com.example.util.BootPrefs.consumeOneTimePro92GpsDefaultOffMigration(applicationContext)) {
            val allChildrenNow = dao.getAllChildrenOnce()
            for (c in allChildrenNow) {
              dao.setChildGpsTrackingEnabled(c.id, false)
              com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(c.id, gpsTrackingEnabled = false)
            }
            com.example.location.LiveLocationTracker.setGpsTrackingAllowed(false)
            launch(Dispatchers.Main) { stopGpsTracking() }
            Log.i(TAG, "Pro.92 migration: forced legacy gpsTrackingEnabled -> false (${allChildrenNow.size} profiles)")
          }
        } catch (_: Exception) {}

        kotlinx.coroutines.flow.combine(
          dao.getFamilyConfig(),
          dao.getAllChildren()
        ) { cfg, children ->
          val bootCfg = com.example.util.BootPrefs.load(applicationContext)
          val boundId = cfg?.thisDeviceChildId?.takeIf { it > 0 }
            ?: bootCfg.childId.takeIf { it > 0 }
            ?: cfg?.currentActiveChildId?.takeIf { it > 0 }
            ?: activeChildId
          if (boundId > 0L) activeChildId = boundId
          children.find { it.id == boundId } ?: children.firstOrNull()
        }.distinctUntilChanged { old, new ->
          // Pro 19: запись свежих координат/адреса в Room НЕ должна повторно дёргать
          // setGpsTrackingAllowed / stopGpsTracking / startForeground() (защита от MIUI PowerKeeper!).
          old?.id == new?.id &&
            old?.pairingCode == new?.pairingCode &&
            old?.gpsTrackingEnabled == new?.gpsTrackingEnabled &&
            old?.networkLocationEnabled == new?.networkLocationEnabled
        }.collect { child ->
          if (child != null && child.id > 0L) {
            activeChildId = child.id
            if (child.pairingCode.length >= 6) {
              com.example.util.BootPrefs.savePairingCode(applicationContext, child.pairingCode)
              com.example.data.cloud.RealtimeCloudRelay.replaceCachedChildProfile(child)
            }
          }
          // Pro 17: Два независимых режима геолокации — GPS (спутники, по умолчанию ВЫКЛ) и Сеть/Вышки (по умолчанию ВКЛ)
          val gpsEnabled = child?.gpsTrackingEnabled ?: com.example.util.BootPrefs.isGpsTrackingEnabled(applicationContext)
          val netEnabled = child?.networkLocationEnabled ?: com.example.util.BootPrefs.isNetworkLocationEnabled(applicationContext)
          com.example.util.BootPrefs.setGpsTrackingEnabled(applicationContext, gpsEnabled)
          com.example.util.BootPrefs.setNetworkLocationEnabled(applicationContext, netEnabled)
          com.example.location.LiveLocationTracker.setGpsTrackingAllowed(gpsEnabled)
          com.example.location.LiveLocationTracker.setNetworkLocationAllowed(netEnabled)
          launch(Dispatchers.Main) {
            if (gpsEnabled) {
              if (!isGpsTrackingStarted) startGpsTracking(requestImmediateFix = false)
            } else {
              stopGpsTracking()
            }
          }
        }
      }

      // 1б. Pro 27 / Pro 30: Событийный энергосберегающий трекер маршрута (аналог Life360, порог движения 50 м).
      // - Если ребёнок стоит на месте (та же Wi-Fi сеть и та же сотовая вышка, якорь уже снят) →
      //   спутники GPS НЕ будятся, лишних опросов и дублей точек в БД/Firebase НЕТ (0% лишней нагрузки).
      // - При уходе из дома без интернета (офлайн, Wi-Fi нет, смена вышки):
      //   1) Делает разовый короткий оффлайн-снимок GNSS (не чаще 1 раза в 12 мин, <0.2% батареи/день) — работает БЕЗ 4G!
      //   2) Внутри зданий без спутников сохраняет отпечаток сотовой вышки (TTL 24ч), который расшифровывается по возвращении на Wi-Fi.
      // - По возвращении домой на Wi-Fi сразу выгружает накопленный маршрут в Firebase (с HTTPS REST резервом) и обновляет адрес!
      launch(bgIoDispatcher) {
        val recentCellSignatures = ArrayDeque<String>(4)
        var lastObservedCellSig = ""
        var lastOfflineGnssAttemptMs = 0L
        var wasOnlineInRouteLoop = com.example.data.cloud.DirectP2pSocketEngine.childNetworkAllowed()
        var lastSampleMs = 0L
        var lastSampledLat = 0.0
        var lastSampledLng = 0.0
        var lastSampledAcc = 0f
        var lastSampledAddr = ""
        var lastWifiSig = ""
        var loopMotionPhase = com.example.location.LiveLocationTracker.MotionPhase.STATIONARY
        // Небольшая начальная задержка (25 с) после старта сервиса, чтобы не нагружать холодный старт на Xiaomi
        delay(25_000L)
        while (isActive) {
          val screenOnNow = DeviceUsageTracker.isInteractive(applicationContext)
          try {
            if (!com.example.location.LiveLocationTracker.isEmulator()) {
              val latestCfg = dao.getFamilyConfigOnce()
              val bootCfgNow = com.example.util.BootPrefs.load(applicationContext)
              val isChildNow = (latestCfg?.selectedRole == "CHILD") ||
                (latestCfg == null && (bootCfgNow.permanentHardwareRole == "CHILD" || bootCfgNow.role == "CHILD"))
              val cid = latestCfg?.thisDeviceChildId?.takeIf { it > 0L }
                ?: bootCfgNow.childId.takeIf { it > 0L }
                ?: activeChildId.takeIf { it > 0L }
                ?: 1L
              val gpsAllowed = com.example.location.LiveLocationTracker.isGpsTrackingAllowed
              val netAllowed = com.example.location.LiveLocationTracker.isNetworkLocationAllowed
              val onlineNow = com.example.data.cloud.DirectP2pSocketEngine.childNetworkAllowed()
              val returnedOnlineAfterOffline = onlineNow && !wasOnlineInRouteLoop
              wasOnlineInRouteLoop = onlineNow

              if (isChildNow && (gpsAllowed || netAllowed) &&
                com.example.util.DeviceSecurityPermissionHelper.hasLocationPermission(applicationContext)
              ) {
                val nowMs = System.currentTimeMillis()
                val curCellSig = com.example.location.LiveLocationTracker.readServingCellSignature(applicationContext)
                val curWifiSig = com.example.location.LiveLocationTracker.readConnectedWifiSignature(applicationContext)
                val hasAnchor = (lastSampledLat != 0.0 || lastSampledLng != 0.0) && lastSampleMs > 0L
                val wifiChanged = (lastWifiSig.isNotBlank() && curWifiSig != lastWifiSig) ||
                  (lastWifiSig.isBlank() && curWifiSig.isNotBlank() && hasAnchor)
                val sameStableWifi = hasAnchor && curWifiSig.isNotBlank() && curWifiSig == lastWifiSig
                val isNewCellTower = curCellSig.isNotBlank() &&
                  ((recentCellSignatures.isNotEmpty() && curCellSig !in recentCellSignatures) ||
                    (!onlineNow && curCellSig != lastObservedCellSig))

                // Pro 27: Если ребёнок находится на той же стабильной Wi-Fi сети и не менял сотовую вышку,
                // и стартовая точка уже зафиксирована — спим полностью без опроса спутников и сети!
                val shouldSkipStationaryWifi = sameStableWifi && !isNewCellTower &&
                  !returnedOnlineAfterOffline &&
                  loopMotionPhase == com.example.location.LiveLocationTracker.MotionPhase.STATIONARY

                val shouldSample = !shouldSkipStationaryWifi && (
                  !hasAnchor ||
                    wifiChanged ||
                    returnedOnlineAfterOffline ||
                    isNewCellTower ||
                    shouldSampleBackgroundRoutePoint(
                      nowMs = nowMs,
                      lastSampleMs = lastSampleMs,
                      screenOn = screenOnNow,
                      currentCellSignature = curCellSig,
                      recentCellSignatures = recentCellSignatures
                    )
                  )
                if (shouldSample) {
                  val cellChangedFromPrevious = curCellSig.isNotBlank() && curCellSig != lastObservedCellSig
                  if (curCellSig.isNotBlank()) {
                    lastObservedCellSig = curCellSig
                    recentCellSignatures.remove(curCellSig)
                    recentCellSignatures.addLast(curCellSig)
                    while (recentCellSignatures.size > 3) recentCellSignatures.removeFirst()
                  }
                  lastWifiSig = curWifiSig
                  val prevSampleMs = lastSampleMs
                  lastSampleMs = nowMs

                  // При стоянке не будим тяжёлые спутники GPS впустую: используем сеть/вышки если разрешена сеть,
                  // а высокоточный GPS запрашиваем при первом фиксе, при движении или если разрешён только GPS.
                  val preferHighAccuracyNow = gpsAllowed && (
                    !netAllowed ||
                      !hasAnchor ||
                      wifiChanged ||
                      isNewCellTower ||
                      loopMotionPhase == com.example.location.LiveLocationTracker.MotionPhase.MOVING
                    )
                  var sampledLoc = when {
                    preferHighAccuracyNow && netAllowed -> {
                      com.example.location.LiveLocationTracker.awaitHighAccuracyLocation(applicationContext, 8_000L)
                        ?: com.example.location.LiveLocationTracker.awaitLowPowerNetworkOrCellLocation(applicationContext, 6_000L)
                    }
                    preferHighAccuracyNow -> {
                      com.example.location.LiveLocationTracker.awaitHighAccuracyLocation(applicationContext, 8_000L)
                    }
                    netAllowed -> {
                      com.example.location.LiveLocationTracker.awaitLowPowerNetworkOrCellLocation(applicationContext, 6_000L)
                    }
                    else -> null
                  }

                  // Pro 30: В офлайне (без Wi-Fi и без 4G) Android NETWORK_PROVIDER не имеет доступа к серверу геолокации
                  // и возвращает либо null, либо старый домашний кэш. Если ребёнок ушёл из Wi-Fi на новую вышку —
                  // выполняем 1-разовый короткий 6.5с оффлайн-фикс GNSS (не чаще раза в 12 мин, работает БЕЗ интернета!),
                  // а при отсутствии спутников внутри здания — фиксируем вышку в Room для расшифровки по приходе домой.
                  val isStaleCachedLocOffline = !onlineNow && sampledLoc != null &&
                    ((nowMs - sampledLoc.time) > 3L * 60_000L ||
                      (hasAnchor && cellChangedFromPrevious &&
                        com.example.location.LiveLocationTracker.haversineDistanceMeters(
                          lastSampledLat, lastSampledLng, sampledLoc.latitude, sampledLoc.longitude
                        ) < 50.0))
                  if (isStaleCachedLocOffline) {
                    sampledLoc = null
                  }
                  if (sampledLoc == null && shouldAttemptOfflineSingleShotGnssFallback(
                      onlineNow = onlineNow,
                      netAllowed = netAllowed,
                      gpsAllowed = gpsAllowed,
                      connectedWifiSig = curWifiSig,
                      cellTowerChanged = cellChangedFromPrevious || isNewCellTower,
                      hasRecentSample = hasAnchor && (nowMs - prevSampleMs) < OFFLINE_MOVEMENT_GNSS_COOLDOWN_MS,
                      nowMs = nowMs,
                      lastOfflineGnssAttemptMs = lastOfflineGnssAttemptMs
                    )
                  ) {
                    lastOfflineGnssAttemptMs = nowMs
                    sampledLoc = com.example.location.LiveLocationTracker.awaitHighAccuracyLocation(applicationContext, 6_500L)
                  }

                  if (sampledLoc != null) {
                    val speedKmh = (sampledLoc.speed * 3.6f).coerceAtLeast(0f)
                    val decision = com.example.location.LiveLocationTracker.evaluateAdaptiveLocationUpdate(
                      candidateLat = sampledLoc.latitude,
                      candidateLng = sampledLoc.longitude,
                      candidateAccuracyMeters = sampledLoc.accuracy,
                      candidateSpeedKmh = speedKmh,
                      candidateTimeMs = nowMs,
                      anchorLat = lastSampledLat,
                      anchorLng = lastSampledLng,
                      anchorAccuracyMeters = lastSampledAcc,
                      anchorTimeMs = if (hasAnchor) prevSampleMs else 0L,
                      currentPhase = loopMotionPhase,
                      wifiSignatureChanged = wifiChanged || returnedOnlineAfterOffline,
                      cellSignatureChanged = isNewCellTower,
                      forceOnDemand = returnedOnlineAfterOffline
                    )
                    loopMotionPhase = decision.nextPhase
                    currentMotionPhase = decision.nextPhase

                    if (decision.shouldPublish) {
                      com.example.location.LiveLocationTracker.lastFixProvider = sampledLoc.provider ?: if (gpsAllowed) "gps" else "network"
                      com.example.location.LiveLocationTracker.lastFixAccuracyMeters = sampledLoc.accuracy
                      com.example.location.LiveLocationTracker.lastFixReceivedAtMs = nowMs
                      com.example.location.LiveLocationTracker.lastFixAttemptError = ""

                      val provClassified = com.example.location.LiveLocationTracker.classifyLocationSource(sampledLoc.provider)
                      val src = if (provClassified == "GPS") {
                        "GPS"
                      } else if (isNewCellTower || sampledLoc.provider.equals("cell", ignoreCase = true)) {
                        "CELL"
                      } else {
                        provClassified
                      }
                      val addr = if (decision.movedMeters < 50.0 && lastSampledAddr.isNotBlank() && !lastSampledAddr.startsWith("Точка маршрута (")) {
                        lastSampledAddr
                      } else if (onlineNow) {
                        com.example.location.LiveLocationTracker.reverseGeocodeExact(
                          applicationContext, sampledLoc.latitude, sampledLoc.longitude
                        )
                      } else {
                        "Точка маршрута (%.4f, %.4f)".format(java.util.Locale.US, sampledLoc.latitude, sampledLoc.longitude)
                      }
                      lastSampledLat = sampledLoc.latitude
                      lastSampledLng = sampledLoc.longitude
                      lastSampledAcc = sampledLoc.accuracy
                      lastSampledAddr = addr

                      dao.updateChildLocation(cid, sampledLoc.latitude, sampledLoc.longitude, addr, nowMs)
                      if (decision.shouldRecordHistory || !onlineNow || returnedOnlineAfterOffline) {
                        com.example.data.cloud.OfflineStoreAndForwardManager.recordChildLocationOffline(
                          context = applicationContext,
                          childId = cid,
                          lat = sampledLoc.latitude,
                          lng = sampledLoc.longitude,
                          address = addr,
                          speedKmh = speedKmh,
                          accuracyMeters = if (sampledLoc.accuracy > 0f) sampledLoc.accuracy else 250f,
                          source = src,
                          forceRecord = returnedOnlineAfterOffline,
                          cellSignature = curCellSig
                        )
                      }
                      if (onlineNow) {
                        cloudSync.updateLocation(cid, sampledLoc.latitude, sampledLoc.longitude, addr)
                        com.example.data.cloud.FirestoreCloudBridge.publishChildBrokerOrLockUpdateAsync(
                          context = applicationContext,
                          childId = cid,
                          rawPairingCode = bootCfgNow.pairingCode,
                          source = "LOC_FIX",
                          force = false
                        )
                        com.example.data.cloud.OfflineStoreAndForwardManager.flushUnsyncedHistoryToParent(applicationContext, cid)
                      }
                      publishLiveDiagnostics(cid)
                    } else if (onlineNow && returnedOnlineAfterOffline) {
                      com.example.data.cloud.OfflineStoreAndForwardManager.flushUnsyncedHistoryToParent(applicationContext, cid)
                    }
                  } else {
                    if (netAllowed && curCellSig.isNotBlank() && (cellChangedFromPrevious || isNewCellTower)) {
                      com.example.data.cloud.OfflineStoreAndForwardManager.recordOfflineCellTowerSighting(
                        context = applicationContext,
                        childId = cid,
                        cellSignature = curCellSig
                      )
                    }
                    if (onlineNow) {
                      com.example.data.cloud.OfflineStoreAndForwardManager.flushUnsyncedHistoryToParent(applicationContext, cid)
                    }
                  }
                } else if (onlineNow && returnedOnlineAfterOffline) {
                  com.example.data.cloud.OfflineStoreAndForwardManager.flushUnsyncedHistoryToParent(applicationContext, cid)
                }
              } else if (isChildNow && onlineNow) {
                com.example.data.cloud.OfflineStoreAndForwardManager.flushUnsyncedHistoryToParent(applicationContext, cid)
              }
            }
          } catch (_: Exception) {}
          delay(if (screenOnNow) BG_ROUTE_INTERVAL_SCREEN_ON_MS else BG_ROUTE_INTERVAL_SCREEN_OFF_MS)
        }
      }

      // 2. Fallback Foreground App, Anti-Tamper Reboot Shield & Block Enforcement Loop (энергосберегающий адаптивный интервал!)
      launch(bgIoDispatcher) {
        var lastUploadedAppLabel = ""
        var lastAppUploadTimeMs = 0L
        var lastA11yAutoHealAttemptMs = 0L
        var lastDnsSyncCheckMs = 0L
        var lastUsageBackupSyncMs = 0L
        var firstRealUnlockElapsedMs = 0L
        while (isActive) {
          val isScreenInteractive = DeviceUsageTracker.isInteractive(applicationContext)
          val isLiveStreamActive = KidsGuardAccessibilityService.isLiveStreamingActiveNow()
          val isA11yActive = KidsGuardAccessibilityService.isAccessibilityEnabled()
          val loopDelayMs = when {
            !isScreenInteractive -> 300_000L
            isA11yActive -> 120_000L
            isLiveStreamActive -> 1_200L
            else -> 1_500L
          }
          delay(loopDelayMs)
          try {
            if (!isScreenInteractive || com.example.location.LiveLocationTracker.isEmulator()) continue
            val isUserUnlockedNow = com.example.util.DeviceSecurityPermissionHelper.isUserUnlockedNow(applicationContext)
            if (isUserUnlockedNow && firstRealUnlockElapsedMs <= 0L) {
              firstRealUnlockElapsedMs = android.os.SystemClock.elapsedRealtime()
            }
            val latestCfg = dao.getFamilyConfigOnce()
            val bootCfgNow = com.example.util.BootPrefs.load(applicationContext)
            val isChildNow = (latestCfg?.selectedRole == "CHILD") ||
              (latestCfg == null && (bootCfgNow.permanentHardwareRole == "CHILD" || bootCfgNow.role == "CHILD"))
            if (!isChildNow) continue
            val boundId = latestCfg?.thisDeviceChildId?.takeIf { it > 0 }
              ?: bootCfgNow.childId.takeIf { it > 0 }
              ?: activeChildId
            if (boundId > 0) activeChildId = boundId
            if (activeChildId <= 0) continue

            // Check 00:00 Midnight Reset before evaluating any daily limit
            DeviceUsageTracker.ensureDailyMidnightReset(applicationContext, activeChildId)

            val childProfile = dao.getChildByIdOnce(activeChildId)
            val authLocked = com.example.data.cloud.RealtimeCloudRelay.getAuthoritativeLock(activeChildId)?.first
            val persistedLocked = com.example.util.BootPrefs.isDeviceLocked(applicationContext)
            val persistedLockTs = com.example.util.BootPrefs.getDeviceLockUpdatedAtMs(applicationContext)
            val isLockedNow = com.example.util.DeviceTotalLockManager.resolveEffectivePersistedLockState(
              authLocked = authLocked,
              bootPrefsLocked = persistedLocked,
              bootPrefsUpdatedAtMs = persistedLockTs,
              roomDbLocked = childProfile?.isDeviceLocked == true
            )

            // Even when Accessibility is running, double-check that total lock overlay didn't silently get dismissed
            // and record that Accessibility IS active so reboot tamper shield knows it was previously granted.
            if (isA11yActive) {
              com.example.util.DeviceSecurityPermissionHelper.recordAccessibilityStateBeforeOta(applicationContext, forceEnabled = true)
              if (LockOverlayService.isShowingA11yTamperShield) {
                LockOverlayService.hideA11yTamperShield(applicationContext)
              }
              if (isLockedNow && !KidsGuardAccessibilityService.isTotalLockOverlayShowing()) {
                com.example.util.DeviceTotalLockManager.enforceTotalLock(
                  applicationContext,
                  com.example.util.BootPrefs.getDeviceLockReason(applicationContext),
                  persistToBootPrefs = false
                )
              }
              continue
            }

            // AccessibilityService is OFF!
            // 1. Every 30s attempt silent restore (works instantaneously if WRITE_SECURE_SETTINGS was granted once via PC/ADB)
            val nowLoopMs = System.currentTimeMillis()
            if ((nowLoopMs - lastA11yAutoHealAttemptMs) >= 30_000L) {
              lastA11yAutoHealAttemptMs = nowLoopMs
              com.example.util.DeviceSecurityPermissionHelper.restoreAccessibilityServiceAfterOta(applicationContext)
              if (KidsGuardAccessibilityService.isAccessibilityEnabled()) {
                LockOverlayService.hideA11yTamperShield(applicationContext)
                continue
              }
            }
            // 2. Keep network DNS website filter alive independently of Accessibility
            if ((nowLoopMs - lastDnsSyncCheckMs) >= 30_000L) {
              lastDnsSyncCheckMs = nowLoopMs
              KidsGuardDnsFilterVpnService.startOrSyncIfPrepared(applicationContext)
            }

            // 3. До первой разблокировки экрана после перезагрузки (Direct Boot) и в первые 45с после неё
            //    Android ещё запускает AccessibilityService — НЕ шлём ложную тревогу и НЕ вешаем Щит анти-обхода!
            val elapsedSinceUnlockMs = if (isUserUnlockedNow && firstRealUnlockElapsedMs > 0L) {
              android.os.SystemClock.elapsedRealtime() - firstRealUnlockElapsedMs
            } else {
              0L
            }
            val inPostUnlockGrace = !isUserUnlockedNow || elapsedSinceUnlockMs < 45_000L

            if (!inPostUnlockGrace) {
              // Alert Parent (throttled to every 10 min)
              com.example.util.SosEmergencySender.sendTamperAlert(
                context = applicationContext,
                alertType = "TAMPER_A11Y_OFF_LOOP",
                title = "⚠️ Спец. возможности (Accessibility) выключены!",
                message = "На телефоне ребёнка отключена служба Accessibility (после перезагрузки/сброса). Включён щит анти-обхода и автономный сторож.",
                minIntervalMs = 10L * 60_000L
              )
            }

            val appLabel = DeviceUsageTracker.resolveCurrentForegroundApp(applicationContext)
            val activePkg = DeviceUsageTracker.resolveCurrentForegroundPackage(applicationContext)
            val activePkgLow = activePkg?.trim()?.lowercase().orEmpty()
            val isCoreWhitelisted = DeviceUsageTracker.isWhitelistedCoreMdmPackage(applicationContext, activePkg)

            // 4. Anti-Tamper Reboot Shield: только ПОСЛЕ реальной разблокировки экрана + 45с ожидания
            //    (чтобы после перезагрузки и тихого авто-восстановления MIUI никогда не вылетал ложный замок!).
            val isOtaInstallWindow = com.example.util.ApkUpdateInstaller.isOtaInstallWindowActive()
            val isInSetupOrUpdate = com.example.util.DeviceSecurityPermissionHelper.isSettingUpPermissions ||
              isOtaInstallWindow
            val isShieldEligible = !isLockedNow &&
              !isInSetupOrUpdate &&
              !inPostUnlockGrace &&
              com.example.util.BootPrefs.isA11yTamperShieldEnabled(applicationContext) &&
              com.example.util.DeviceSecurityPermissionHelper.wasAccessibilityEnabledBeforeOta(applicationContext) &&
              android.provider.Settings.canDrawOverlays(applicationContext)

            if (isShieldEligible) {
              val isSettingsOrSelf = activePkgLow.isBlank() ||
                activePkgLow == packageName.lowercase() ||
                activePkgLow == "com.android.settings" ||
                activePkgLow.contains("settings") ||
                activePkgLow.contains("miui.securitycenter") ||
                activePkgLow.contains("permissioncontroller")
              // If user tapped "Включить Спец. возможности" (45s grace) but tried to sneak into another app -> snap shield back immediately!
              if (LockOverlayService.isInA11yRestoreGraceWindow() && !isSettingsOrSelf) {
                LockOverlayService.cancelA11yRestoreGraceWindow()
              }
              if (!LockOverlayService.isInA11yRestoreGraceWindow() &&
                  !LockOverlayService.isInA11yPinBypassWindow() &&
                  !LockOverlayService.isShowingA11yTamperShield) {
                LockOverlayService.showA11yTamperShield(applicationContext)
              }
            }

            val isOtaVerifierOrInstallerPkg = isOtaInstallWindow && (
              activePkgLow == "com.android.vending" ||
                activePkgLow.contains("packageinstaller") ||
                activePkgLow.contains("miui.securitycenter") ||
                activePkgLow.contains("apkinstaller")
              )

            if (!isLockedNow && com.example.util.DeviceTotalLockManager.isCurrentlyLocked) {
              dao.setChildDeviceLocked(activeChildId, false)
              com.example.util.DeviceTotalLockManager.releaseTotalLock(applicationContext)
            } else if (isLockedNow && !LockOverlayService.isShowingTotalLockOverlay) {
              com.example.util.DeviceTotalLockManager.enforceTotalLock(
                applicationContext,
                com.example.util.BootPrefs.getDeviceLockReason(applicationContext),
                persistToBootPrefs = false
              )
              LockOverlayService.start(applicationContext)
            } else if (!isLockedNow && activePkgLow.isNotBlank() && !isCoreWhitelisted && !isOtaVerifierOrInstallerPkg) {
              val todayIso = DeviceUsageTracker.currentDateIso()
              val dailyLimit = (childProfile?.dailyScreenLimitMinutes ?: 0).takeIf { it > 0 }
                ?: com.example.util.BootPrefs.getDailyScreenLimitMinutes(applicationContext)
              val usedToday = maxOf(
                childProfile?.usedScreenTimeMinutes ?: 0,
                com.example.util.BootPrefs.getDailyScreenUsedMinutesToday(applicationContext, todayIso)
              )
              val appEntity = dao.getAppsForChildOnce(activeChildId).firstOrNull {
                it.packageName.trim().lowercase() == activePkgLow
              }
              val isPkgBlocked = (appEntity?.isBlocked == true) ||
                com.example.util.BootPrefs.isPackageBlocked(applicationContext, activePkgLow)
              val bootLimitForPkg = com.example.util.BootPrefs.getAppLimitsMap(applicationContext)[activePkgLow] ?: 0
              val effectiveAppLimit = (appEntity?.dailyLimitMinutes ?: 0).takeIf { it > 0 } ?: bootLimitForPkg
              val appUsedToday = maxOf(
                appEntity?.usedMinutesToday ?: 0,
                com.example.util.BootPrefs.getAppUsedMinutesTodayMap(applicationContext, todayIso)[activePkgLow] ?: 0
              )
              KidsGuardAccessibilityService.pruneExpiredOneTimeAllows(applicationContext)
              val isUnlockedByPin = KidsGuardAccessibilityService.isPackageTemporarilyUnlocked(activePkgLow, applicationContext)

              val restriction = com.example.util.BootPrefs.evaluateAutonomousAppRestriction(
                isAppBlocked = isPkgBlocked,
                appLimitMinutes = effectiveAppLimit,
                appUsedMinutesToday = appUsedToday,
                dailyScreenLimitMinutes = dailyLimit,
                dailyScreenUsedMinutesToday = usedToday,
                isTemporarilyUnlockedByPin = isUnlockedByPin
              )
              if (restriction != null) {
                val friendly = appEntity?.appName?.takeIf { it.isNotBlank() }
                  ?: DeviceUsageTracker.getFriendlyAppLabel(applicationContext, activePkg ?: activePkgLow)
                val blockMsg = when (restriction) {
                  com.example.util.BootPrefs.AutonomousRestrictionReason.BLOCKED ->
                    "Программа «$friendly» заблокирована родителем.\nВведите PIN-код родителя, чтобы открыть программу на 15 мин."
                  com.example.util.BootPrefs.AutonomousRestrictionReason.APP_LIMIT ->
                    "Дневной лимит для «$friendly» ($effectiveAppLimit мин) исчерпан!\nВведите PIN-код родителя, чтобы открыть программу на 15 мин."
                  com.example.util.BootPrefs.AutonomousRestrictionReason.DAILY_SCREEN_LIMIT ->
                    "Дневной лимит экранного времени ($dailyLimit мин) на сегодня исчерпан!\nВведите PIN-код родителя, чтобы временно открыть программу."
                }
                KidsGuardAccessibilityService.killBlockedPackageCompletely(applicationContext, activePkg ?: activePkgLow)
                LockOverlayService.showBlockedAppFallback(applicationContext, activePkgLow, blockMsg)
                com.example.ui.screens.ChildLockScreenActivity.launch(
                  context = applicationContext,
                  reason = blockMsg,
                  isDeviceTotalLock = false,
                  blockedPackageName = activePkgLow
                )
              }
            }

            // 2b. Автономная синхронизация статистики приложений (даже при выключенных «Спец. возможностях»!)
            val nowMs = System.currentTimeMillis()
            if ((nowMs - lastUsageBackupSyncMs) >= 60_000L) {
              lastUsageBackupSyncMs = nowMs
              DeviceUsageTracker.syncRealUsageStats(applicationContext, activeChildId, force = false)
            }

            val isParentWatchingLive = KidsGuardAccessibilityService.isLiveStreamingActiveNow()
            val isParentConnected = com.example.data.cloud.DirectP2pSocketEngine.isParentActivelyConnected()
            if (!isLockedNow && isParentWatchingLive) {
              ScreenShotManager.triggerHardwareScreenCapture(appLabel, false) { item ->
                serviceScope.launch(bgIoDispatcher) {
                  if (!item.base64Bitmap.isNullOrBlank()) {
                    cloudSync.uploadScreenSnapshot(activeChildId, appLabel, item.base64Bitmap)
                  }
                }
              }
              lastUploadedAppLabel = appLabel
              lastAppUploadTimeMs = nowMs
            } else if (isParentConnected && appLabel.isNotBlank() && (appLabel != lastUploadedAppLabel || (nowMs - lastAppUploadTimeMs) >= 30_000L)) {
              // Экономия батареи: без активного LIVE-эфира НЕ запускаем аппаратный захват экрана,
              // отправляем только текстовое имя активного приложения!
              lastUploadedAppLabel = appLabel
              lastAppUploadTimeMs = nowMs
              cloudSync.updateActiveAppOnly(activeChildId, appLabel)
            }
          } catch (e: Exception) {
            Log.e(TAG, "Active app sync loop error: ${e.message}")
          }
        }
      }

      // 3. Screen Usage Loop (60 с при включённом экране, 120 с при выключенном — экономия батареи)
      launch {
        var screenOnSeconds = 0
        while (isActive) {
          val isScreenOn = DeviceUsageTracker.isInteractive(applicationContext)
          delay(if (isScreenOn) 120_000L else 300_000L)
          try {
            if (com.example.location.LiveLocationTracker.isEmulator()) continue
            val latestCfg = dao.getFamilyConfigOnce()
            val boundId = latestCfg?.thisDeviceChildId?.takeIf { it > 0 } ?: activeChildId
            if (boundId > 0) activeChildId = boundId
            DeviceUsageTracker.ensureDailyMidnightReset(applicationContext, activeChildId)
            if (!isScreenOn) continue
            if (!isGpsTrackingStarted && com.example.location.LiveLocationTracker.isGpsTrackingAllowed) {
              launch(Dispatchers.Main) { startGpsTracking(requestImmediateFix = false) }
            }
            if (activeChildId > 0) {
              screenOnSeconds += 60
              if (screenOnSeconds >= 120) {
                screenOnSeconds = 0
                DeviceUsageTracker.syncRealUsageStats(applicationContext, activeChildId)
              }
            }
          } catch (e: Exception) {
            Log.e(TAG, "Usage sync loop error: ${e.message}")
          }
        }
      }

      // 4. Энергоэффективный цикл синхронизации батареи (БЕЗ периодических WakeLock и без дублирования пульса с AccessibilityService!):
      launch {
        var lastSyncedBattery = -1
        var lastSyncedChildId = -1L
        var lastSyncTimeMs = 0L
        while (isActive) {
          com.example.util.AppEnergyMeter.recordModuleEvent(com.example.util.AppEnergyMeter.ModuleKind.BACKGROUND_TICK)
          val screenInteractive = DeviceUsageTracker.isInteractive(applicationContext)
          val a11yRunning = KidsGuardAccessibilityService.isAccessibilityEnabled()
          try {
            val latestCfg = dao.getFamilyConfigOnce()
            val boundId = latestCfg?.thisDeviceChildId?.takeIf { it > 0 }
              ?: latestCfg?.currentActiveChildId?.takeIf { it > 0 }
              ?: activeChildId
            if (boundId > 0) activeChildId = boundId
            if (!com.example.location.LiveLocationTracker.isEmulator() && activeChildId > 0) {
              val batteryLevel = readBatteryLevel()
              val now = System.currentTimeMillis()
              val batterySyncInterval = if (screenInteractive) 120_000L else 300_000L
              if ((batteryLevel != lastSyncedBattery && screenInteractive) ||
                  activeChildId != lastSyncedChildId ||
                  (now - lastSyncTimeMs) >= batterySyncInterval) {
                lastSyncedBattery = batteryLevel
                lastSyncedChildId = activeChildId
                lastSyncTimeMs = now
                val apkVer = com.example.util.AppVersionInfo.installedApkVersion(applicationContext)
                dao.updateChildBattery(activeChildId, batteryLevel)
                dao.updateChildAppVersion(activeChildId, apkVer)
                cloudSync.upsertBatteryLevel(activeChildId, batteryLevel)
                if (batteryLevel in 1..KidsGuardBootJobService.BATTERY_RECOVERY_ARM_THRESHOLD_PCT) {
                  KidsGuardBootJobService.scheduleBatteryRecoveryWake(applicationContext)
                  KidsGuardBootJobService.scheduleChargingWake(applicationContext)
                }
                try {
                  val bgProfile = com.example.util.AppEnergyMeter.collectEnergyProfile(
                    context = applicationContext,
                    liveStreamActive = KidsGuardAccessibilityService.isLiveStreamingActiveNow(),
                    parentWatchingActive = com.example.data.cloud.DirectP2pSocketEngine.isParentActivelyConnected() ||
                      com.example.data.cloud.DirectP2pSocketEngine.isParentMapViewing(),
                    gpsSatelliteEnabled = com.example.location.LiveLocationTracker.isGpsTrackingAllowed,
                    networkLocationEnabled = com.example.location.LiveLocationTracker.isNetworkLocationAllowed,
                    dnsVpnActive = KidsGuardDnsFilterVpnService.isRunning
                  )
                  val bgSummary = bgProfile.formatLogSummary(activeChildId)
                  if (bgProfile.normStatus == com.example.util.AppEnergyMeter.NormStatus.OVER_NORM &&
                    com.example.util.AppEnergyMeter.shouldLogOverNormEnergyNow()
                  ) {
                    com.example.util.DeviceControlDebugger.logEventImmediate("РАСХОД_ЭНЕРГИИ", bgSummary, "WARNING", "CHILD")
                  } else {
                    com.example.util.DeviceControlDebugger.logEvent(
                      "РАСХОД_ЭНЕРГИИ",
                      bgSummary,
                      if (bgProfile.normStatus == com.example.util.AppEnergyMeter.NormStatus.ELEVATED) "WARNING" else "INFO",
                      "CHILD"
                    )
                  }
                } catch (_: Exception) {}
                if (com.example.data.cloud.DirectP2pSocketEngine.isParentActivelyConnected()) {
                  cloudSync.syncChildAppVersion(activeChildId, apkVer)
                }
              }
            }
          } catch (e: Exception) {
            Log.e(TAG, "Battery sync error: ${e.message}")
          }
          // Pro 15: Подтверждённый облачный пульс Firebase + резервный MQTT (дублируется аппаратным AlarmManager в Doze!)
          try {
            val bootCfgNow = com.example.util.BootPrefs.load(applicationContext)
            com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
            if (bootCfgNow.pairingCode.length >= 6) {
              com.example.data.cloud.DirectP2pSocketEngine.updateBoundPairingCode(bootCfgNow.pairingCode)
              if (activeChildId > 0) {
                com.example.data.cloud.FirestoreCloudBridge.startChildCommandListener(applicationContext, activeChildId, bootCfgNow.pairingCode)
              }
            }
            if (activeChildId > 0) {
              com.example.data.cloud.DirectP2pSocketEngine.startEngine("CHILD", activeChildId)
            }
            if (com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
              acquireChildWifiLockIfNeeded()
              com.example.data.cloud.DirectP2pSocketEngine.ensureChildLanServerRunning()
              val cloudOk = if (activeChildId > 0) {
                com.example.data.cloud.FirestoreCloudBridge.publishConfirmedChildPulse(
                  context = applicationContext,
                  childId = activeChildId,
                  rawPairingCode = bootCfgNow.pairingCode,
                  pulseSource = if (screenInteractive) "FGS_LOOP_ACTIVE" else "FGS_LOOP_SLEEP"
                )
              } else false
              val wanHealthy = com.example.data.cloud.DirectP2pSocketEngine.hasHealthyLiveWan(maxSilentMs = 95_000L)
              if (!wanHealthy) {
                com.example.data.cloud.DirectP2pSocketEngine.probeOrReconnectWanForWake(
                  maxProbeWaitMs = 2_500L,
                  maxReconnectWaitMs = 6_000L
                )
              }
              if (activeChildId > 0 && com.example.data.cloud.DirectP2pSocketEngine.hasHealthyLiveWan(maxSilentMs = 95_000L)) {
                com.example.data.cloud.RealtimeCloudRelay.publishChildPong(activeChildId)
              } else if (!cloudOk) {
                KidsGuardBootJobService.scheduleWaitForNetworkReturn(
                  applicationContext,
                  wifiOnly = !bootCfgNow.allowMobileData
                )
              }
              if (activeChildId > 0) {
                com.example.util.ApkUpdateInstaller.checkAndAutoInstallGitHubRelease(
                  context = applicationContext,
                  isChildRole = true,
                  childId = activeChildId
                )
              }
            } else {
              KidsGuardBootJobService.scheduleWaitForNetworkReturn(
                applicationContext,
                wifiOnly = !bootCfgNow.allowMobileData
              )
            }
          } catch (_: Exception) {}
          delay(if (screenInteractive) 180_000L else 540_000L)
        }
      }

      // 5. Listen for remote commands from Cloud reactively (zero SQLite polling loops!)
      launch {
        var currentObservedId = -1L
        var cmdJob: kotlinx.coroutines.Job? = null
        var lastPingCaptureMs = 0L
        dao.getFamilyConfig().collect { currentCfg ->
          val bootCfg = com.example.util.BootPrefs.load(applicationContext)
          if (currentCfg?.selectedRole != "CHILD" && bootCfg.permanentHardwareRole != "CHILD" && bootCfg.role != "CHILD") {
            cmdJob?.cancel()
            LockOverlayService.stop(applicationContext)
            stopSelf()
            return@collect
          }
          val boundId = currentCfg?.thisDeviceChildId?.takeIf { it > 0 }
            ?: bootCfg.childId.takeIf { it > 0 }
            ?: currentCfg?.currentActiveChildId?.takeIf { it > 0 }
            ?: activeChildId
          if (boundId > 0) activeChildId = boundId
          if (!com.example.location.LiveLocationTracker.isEmulator() && activeChildId > 0 && (cmdJob == null || !cmdJob!!.isActive || currentObservedId != activeChildId)) {
            cmdJob?.cancel()
            currentObservedId = activeChildId
            val targetObservedId = activeChildId
            cmdJob = launch(bgIoDispatcher) {
              try {
                cloudSync.observeRemoteCommands(targetObservedId).collect { cmdPair ->
                  if (com.example.location.LiveLocationTracker.isEmulator()) return@collect
                  val latestCfg = dao.getFamilyConfigOnce()
                  val latestBoot = com.example.util.BootPrefs.load(applicationContext)
                  if (latestCfg?.selectedRole != "CHILD" && latestBoot.permanentHardwareRole != "CHILD" && latestBoot.role != "CHILD") {
                    LockOverlayService.stop(applicationContext)
                    stopSelf()
                    return@collect
                  }
                  val latestId = latestCfg?.thisDeviceChildId?.takeIf { it > 0 }
                    ?: latestBoot.childId.takeIf { it > 0 }
                    ?: targetObservedId
                  if (latestId > 0) activeChildId = latestId
                  cmdPair?.let { (cmd, payload) ->
                    Log.d(TAG, "Background received remote command for child $activeChildId: $cmd")
                    when (cmd) {
                      "LOCK" -> {
                        com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(activeChildId, true)
                        dao.setChildDeviceLocked(activeChildId, true)
                        com.example.util.DeviceTotalLockManager.enforceTotalLock(
                          applicationContext,
                          "Экран заблокирован родительским контролем KidsGuard"
                        )
                      }
                      "UNLOCK" -> {
                        com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(activeChildId, false)
                        dao.setChildDeviceLocked(activeChildId, false)
                        com.example.util.DeviceTotalLockManager.releaseTotalLock(applicationContext)
                      }
                      "BLOCK_APP", "UNBLOCK_APP" -> {
                        val isBlocked = cmd == "BLOCK_APP"
                        val pkg = payload.trim()
                        if (pkg.isNotBlank()) {
                          val prevBlocked = com.example.util.BootPrefs.isPackageBlocked(applicationContext, pkg)
                          val appLabel = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, pkg)
                          com.example.util.DeviceControlDebugger.logAppBlockAudit(
                            packageName = pkg,
                            appLabel = appLabel,
                            oldBlocked = prevBlocked,
                            newBlocked = isBlocked,
                            actor = "Родитель (команда $cmd)",
                            channel = "BackgroundService (Firebase/P2P)",
                            source = "CHILD"
                          )
                          com.example.util.BootPrefs.saveBlockedPackage(applicationContext, pkg, isBlocked, explicit = true)
                          com.example.util.PrivilegedRightsController.applyOsPackageSuspension(applicationContext, pkg, isBlocked)
                          com.example.receiver.AppBlockGuardReceiver.sendEnforceBroadcast(applicationContext, pkg, isBlocked)
                          KidsGuardAccessibilityService.instance?.setPackageBlockedImmediate(pkg, isBlocked)
                          dao.setAppBlockedByPackageGlobal(pkg, isBlocked)
                          val existing = dao.getAppByPackageOnce(activeChildId, pkg)
                          if (existing == null) {
                            val label = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, pkg)
                            dao.insertApp(
                              com.example.data.model.AppControlEntity(
                                childId = activeChildId,
                                packageName = pkg,
                                appName = label,
                                iconType = "generic",
                                category = "Приложения",
                                dailyLimitMinutes = 0,
                                usedMinutesToday = 0,
                                isBlocked = isBlocked
                              )
                            )
                          }
                          cloudSync.uploadChildApps(activeChildId, dao.getAppsForChildOnce(activeChildId))
                          val fgNow = DeviceUsageTracker.resolveCurrentForegroundPackage(applicationContext)
                          if (isBlocked && fgNow.equals(pkg, ignoreCase = true)) {
                            KidsGuardAccessibilityService.killBlockedPackageCompletely(applicationContext, pkg)
                            val label = DeviceUsageTracker.getFriendlyAppLabel(applicationContext, pkg)
                            val a11yInst = KidsGuardAccessibilityService.instance
                            if (a11yInst != null) {
                              a11yInst.enforceAppOrLimitBlockFromService(
                                reason = "Программа «$label» заблокирована родителем.\nВведите PIN-код родителя, чтобы открыть программу.",
                                blockedPackage = pkg
                              )
                            } else {
                              com.example.ui.screens.ChildLockScreenActivity.launch(
                                context = applicationContext,
                                reason = "Программа «$label» заблокирована родителем.\nВведите PIN-код родителя, чтобы открыть программу.",
                                isDeviceTotalLock = false,
                                blockedPackageName = pkg
                              )
                            }
                          }
                        }
                      }
                      "BLOCK_DOMAIN", "UNBLOCK_DOMAIN" -> {
                        val isBlocked = cmd == "BLOCK_DOMAIN"
                        val cleanDomain = com.example.util.BootPrefs.normalizeDomain(payload)
                        if (cleanDomain.isNotBlank() && cleanDomain.contains(".")) {
                          com.example.util.BootPrefs.saveBlockedDomain(applicationContext, cleanDomain, isBlocked)
                          KidsGuardAccessibilityService.instance?.setDomainBlockedImmediate(cleanDomain, isBlocked)
                          if (isBlocked) {
                            val existing = dao.getAllContentRulesOnce()
                              .firstOrNull { it.ruleType == "DOMAIN" && com.example.util.BootPrefs.normalizeDomain(it.value) == cleanDomain }
                            if (existing == null) {
                              dao.insertContentRule(
                                com.example.data.model.ContentRuleEntity(
                                  ruleType = "DOMAIN",
                                  value = cleanDomain,
                                  displayName = "🌐 $cleanDomain",
                                  isBlocked = true
                                )
                              )
                            } else if (!existing.isBlocked) {
                              dao.updateContentRule(existing.copy(isBlocked = true))
                            }
                          } else {
                            val matches = dao.getAllContentRulesOnce()
                              .filter { it.ruleType == "DOMAIN" && com.example.util.BootPrefs.normalizeDomain(it.value) == cleanDomain }
                            for (rule in matches) {
                              dao.deleteContentRule(rule)
                            }
                          }
                          cloudSync.syncContentRulesToCloud(dao.getAllContentRulesOnce())
                          KidsGuardDnsFilterVpnService.startOrSyncIfPrepared(applicationContext)
                        }
                      }
                      "LIMIT_APP", "SET_APP_LIMIT" -> {
                        val delim = if (payload.contains("|")) "|" else ":"
                        val pkg = payload.substringBefore(delim).trim()
                        val mins = payload.substringAfter(delim, "0").trim().toIntOrNull() ?: 0
                        if (pkg.isNotBlank()) {
                          com.example.util.BootPrefs.saveAppLimit(applicationContext, pkg, mins)
                          dao.setAppLimitByPackageGlobal(pkg, mins)
                          cloudSync.uploadChildApps(activeChildId, dao.getAppsForChildOnce(activeChildId))
                          com.example.util.DeviceControlDebugger.logEvent(
                            "ЛИМИТ_ПРОГРАММЫ",
                            "Установлен лимит для $pkg: $mins мин/день",
                            "SUCCESS",
                            "CHILD"
                          )
                        }
                      }
                      "TEMP_ALLOW_APP", "GRANT_TEMP_APP_ALLOW" -> {
                        val delim = if (payload.contains("|")) "|" else ":"
                        val pkg = payload.substringBefore(delim).trim()
                        val mins = payload.substringAfter(delim, "0").trim().toIntOrNull() ?: 0
                        if (pkg.isNotBlank()) {
                          KidsGuardAccessibilityService.applyRemoteOneTimeAppAllow(applicationContext, pkg, mins)
                        }
                      }
                      "LOUD_RING" -> {
                        com.example.util.DeviceControlDebugger.logEvent(
                          "СИРЕНА_ВКЛЮЧЕНА",
                          "Запущена громкая сирена на телефоне ребёнка #$activeChildId по команде родителя",
                          "WARNING",
                          "CHILD"
                        )
                        playLoudAlarm()
                      }
                      "STOP_LOUD_RING" -> {
                        com.example.util.DeviceControlDebugger.logEvent(
                          "СИРЕНА_ОСТАНОВЛЕНА",
                          "Громкая сирена остановлена по команде родителя",
                          "SUCCESS",
                          "CHILD"
                        )
                        com.example.util.SoundAlertManager.stopAlarm(applicationContext)
                      }
                      "SET_LIMIT" -> {
                        payload.toIntOrNull()?.let { mins ->
                          com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(
                            activeChildId,
                            dailyScreenLimitMinutes = mins
                          )
                          com.example.util.BootPrefs.saveDailyScreenLimitMinutes(applicationContext, mins)
                          KidsGuardAccessibilityService.instance?.updateDailyScreenLimitImmediate(mins)
                          dao.setChildDailyLimit(activeChildId, mins)
                          com.example.util.DeviceControlDebugger.logEvent(
                            "ДНЕВНОЙ_ЛИМИТ",
                            "Изменён дневной лимит экранного времени: $mins мин (сохранено автономно)",
                            "SUCCESS",
                            "CHILD"
                          )
                        }
                      }
                      "STUDY_ON" -> {
                        com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(
                          activeChildId,
                          studyModeActive = true
                        )
                        dao.setChildStudyMode(activeChildId, true)
                        com.example.util.DeviceControlDebugger.logEvent(
                          "РЕЖИМ_УЧЁБЫ",
                          "Режим «Время учёбы» ВКЛЮЧЕН родителем",
                          "SUCCESS",
                          "CHILD"
                        )
                      }
                      "STUDY_OFF" -> {
                        com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(
                          activeChildId,
                          studyModeActive = false
                        )
                        dao.setChildStudyMode(activeChildId, false)
                        com.example.util.DeviceControlDebugger.logEvent(
                          "РЕЖИМ_УЧЁБЫ",
                          "Режим «Время учёбы» ВЫКЛЮЧЕН родителем",
                          "SUCCESS",
                          "CHILD"
                        )
                      }
                      "NET_WIFI_ONLY" -> {
                        com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(
                          activeChildId,
                          allowMobileData = false
                        )
                        com.example.util.BootPrefs.setAllowMobileData(applicationContext, false)
                        dao.setChildAllowMobileData(activeChildId, false)
                        com.example.data.cloud.RealtimeCloudRelay.getCachedChild(activeChildId)?.let { cached ->
                          com.example.data.cloud.RealtimeCloudRelay.replaceCachedChildProfile(cached.copy(allowMobileData = false))
                        }
                        com.example.util.DeviceControlDebugger.logEvent(
                          "РЕЖИМ_СЕТИ",
                          "Переключён сетевой режим ребёнка: ТОЛЬКО Wi-Fi (мобильные данные 4G запрещены для сокетов)",
                          "WARNING",
                          "CHILD"
                        )
                        com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(false, "CMD_NET_WIFI_ONLY")
                      }
                      "NET_ALL" -> {
                        com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(
                          activeChildId,
                          allowMobileData = true
                        )
                        com.example.util.BootPrefs.setAllowMobileData(applicationContext, true)
                        dao.setChildAllowMobileData(activeChildId, true)
                        com.example.data.cloud.RealtimeCloudRelay.getCachedChild(activeChildId)?.let { cached ->
                          com.example.data.cloud.RealtimeCloudRelay.replaceCachedChildProfile(cached.copy(allowMobileData = true))
                        }
                        com.example.util.DeviceControlDebugger.logEvent(
                          "РЕЖИМ_СЕТИ",
                          "Переключён сетевой режим ребёнка: Wi-Fi + 4G (все сети разрешены)",
                          "SUCCESS",
                          "CHILD"
                        )
                        com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(true, "CMD_NET_ALL")
                      }
                      "PARENT_SESSION_START" -> {
                        // Родитель открыл приложение: выходим из тихого режима и сразу
                        // отдаём актуальный стейт, батарею, статус разрешений и живой снимок экрана!
                        com.example.data.cloud.DirectP2pSocketEngine.setParentSessionActive(true)
                        com.example.data.cloud.DirectP2pSocketEngine.markParentPresenceActive(activeChildId)
                        val sessBatt = readBatteryLevel()
                        dao.updateChildBattery(activeChildId, sessBatt)
                        cloudSync.upsertBatteryLevel(activeChildId, sessBatt)
                        com.example.data.cloud.RealtimeCloudRelay.publishChildPong(activeChildId)
                        // При подключении родителя немедленно досылаем свежую статистику приложений и историю сайтов!
                        serviceScope.launch(bgIoDispatcher) {
                          DeviceUsageTracker.syncRealUsageStats(applicationContext, activeChildId, force = true)
                        }
                        // Pro.93: 0 фоновых снимков экрана при старте сессии родителя (снимки строго по кнопке!)
                        if (!DeviceUsageTracker.isInteractive(applicationContext)) {
                          cloudSync.updateActiveAppOnly(activeChildId, buildStandbyScreenOffLabel(sessBatt))
                        }
                        publishLiveDiagnostics(activeChildId)
                        cloudSync.clearRemoteCommand(activeChildId)
                      }
                      "PARENT_SESSION_STOP" -> {
                        com.example.data.cloud.DirectP2pSocketEngine.setParentSessionActive(false)
                        cloudSync.clearRemoteCommand(activeChildId)
                      }
                      "PING" -> {
                        android.util.Log.d("P2P", "receive PING childId=$activeChildId")
                        com.example.data.cloud.DirectP2pSocketEngine.markParentPresenceActive(activeChildId)
                        val pingBatt = readBatteryLevel()
                        dao.updateChildBattery(activeChildId, pingBatt)
                        cloudSync.upsertBatteryLevel(activeChildId, pingBatt)
                        com.example.data.cloud.RealtimeCloudRelay.publishChildPong(activeChildId)
                        // Pro.93: PING НИКОГДА не запускает захват экрана (0% лишнего CPU)!
                        if (!DeviceUsageTracker.isInteractive(applicationContext)) {
                          cloudSync.updateActiveAppOnly(activeChildId, buildStandbyScreenOffLabel(pingBatt))
                        }
                        publishLiveDiagnostics(activeChildId)
                        cloudSync.clearRemoteCommand(activeChildId)
                      }
                      "REQUEST_POWER_STATS" -> {
                        com.example.data.cloud.DirectP2pSocketEngine.markParentPresenceActive(activeChildId)
                        publishLiveDiagnostics(activeChildId)
                        cloudSync.clearRemoteCommand(activeChildId)
                      }
                      "REQUEST_DEBUG_LOGS" -> {
                        com.example.data.cloud.DirectP2pSocketEngine.markParentPresenceActive(activeChildId)
                        com.example.data.cloud.RealtimeCloudRelay.publishChildDebugLogs(
                          childId = activeChildId,
                          fullDump = true,
                          triggerReason = "Запрос лога из фонового сервиса"
                        )
                        cloudSync.clearRemoteCommand(activeChildId)
                      }
                      "CLEAR_DEBUG_LOGS" -> {
                        com.example.util.DeviceControlDebugger.clearLogs()
                        com.example.util.DeviceControlDebugger.logEvent(
                          "ЛОГ_РЕБЁНКА_ОЧИЩЕН",
                          "Журнал диагностики на телефоне ребёнка #$activeChildId полностью очищен по команде родителя",
                          "SUCCESS",
                          "CHILD"
                        )
                        com.example.data.cloud.RealtimeCloudRelay.publishChildDebugLogs(
                          childId = activeChildId,
                          fullDump = true,
                          triggerReason = "Подтверждение очистки лога"
                        )
                        cloudSync.clearRemoteCommand(activeChildId)
                      }
                      "SET_REMOTE_LOGGING" -> {
                        val en = payload.trim().equals("ON", ignoreCase = true) || payload.trim() == "1"
                        com.example.util.DeviceControlDebugger.setLoggingEnabled(applicationContext, en)
                        if (en) {
                          com.example.data.cloud.RealtimeCloudRelay.publishChildDebugLogs(
                            childId = activeChildId,
                            fullDump = true,
                            triggerReason = "Включение удалённого логирования"
                          )
                        }
                        cloudSync.clearRemoteCommand(activeChildId)
                      }
                      "CONFIGURE_VPS" -> {
                        try {
                          val j = org.json.JSONObject(payload)
                          com.example.data.cloud.DirectP2pSocketEngine.configureVpsRelay(
                            enabled = j.optBoolean("enabled", false),
                            host = j.optString("host", ""),
                            port = j.optInt("port", 443),
                            password = j.optString("password", "1234"),
                            roomCode = j.optString("roomCode", "101-701")
                          )
                        } catch (_: Exception) {}
                        cloudSync.clearRemoteCommand(activeChildId)
                      }
                      "SET_MASTER_PIN" -> {
                        val cleanPin = payload.substringBefore("|").filter { it.isDigit() }
                        if (cleanPin.length in 4..8) {
                          dao.updateMasterPin(cleanPin)
                          dao.updateChildUninstallPin(cleanPin)
                          com.example.util.BootPrefs.saveMasterPinWithTimestamp(
                            context = applicationContext,
                            pin = cleanPin,
                            updatedAtMs = System.currentTimeMillis(),
                            explicitUserChange = true
                          )
                          com.example.util.BootPrefs.resetPinFailures(applicationContext)
                        }
                        cloudSync.clearRemoteCommand(activeChildId)
                      }
                      "SET_PAIRING_CODE" -> {
                        val newCode = payload.trim()
                        if (newCode.length >= 6) {
                          com.example.util.BootPrefs.savePairingCode(applicationContext, newCode)
                          val existing = dao.getChildByIdOnce(activeChildId) ?: dao.getAllChildrenOnce().firstOrNull()
                          if (existing != null) {
                            val updated = existing.copy(pairingCode = newCode, isPaired = true)
                            dao.updateChild(updated)
                            com.example.data.cloud.RealtimeCloudRelay.replaceCachedChildProfile(updated)
                            com.example.data.cloud.RealtimeCloudRelay.publishChildProfile(updated, true)
                            com.example.data.cloud.RealtimeCloudRelay.publishChildPong(updated.id)
                          }
                        }
                        cloudSync.clearRemoteCommand(activeChildId)
                      }
                      "PARENT_ONLINE_HEARTBEAT", "REQUEST_GPS_NOW", "REQUEST_NETWORK_LOC_NOW", "REQUEST_OFFLINE_SYNC", "MAP_VIEWING" -> {
                        com.example.data.cloud.DirectP2pSocketEngine.markParentPresenceActive(activeChildId)
                        val isImmediateLocRequest = (cmd == "REQUEST_GPS_NOW" || cmd == "REQUEST_NETWORK_LOC_NOW" || cmd == "MAP_VIEWING")
                        val freshBatt = readBatteryLevel()
                        dao.updateChildBattery(activeChildId, freshBatt)
                        cloudSync.upsertBatteryLevel(activeChildId, freshBatt)
                        com.example.data.cloud.RealtimeCloudRelay.publishChildPong(activeChildId)
                        if (cmd == "PARENT_ONLINE_HEARTBEAT") {
                          if (!DeviceUsageTracker.isInteractive(applicationContext)) {
                            cloudSync.updateActiveAppOnly(activeChildId, buildStandbyScreenOffLabel(freshBatt))
                          }
                        }
                        if (isImmediateLocRequest) {
                          val gpsAllowed = com.example.location.LiveLocationTracker.isGpsTrackingAllowed
                          val netAllowed = com.example.location.LiveLocationTracker.isNetworkLocationAllowed
                          val freshLoc = when {
                            gpsAllowed && cmd != "REQUEST_NETWORK_LOC_NOW" -> {
                              launch(Dispatchers.Main) {
                                startGpsTracking(requestImmediateFix = true)
                              }
                              com.example.location.LiveLocationTracker.awaitHighAccuracyLocation(applicationContext, 10_000L)
                                ?: (if (netAllowed) com.example.location.LiveLocationTracker.awaitLowPowerNetworkOrCellLocation(applicationContext, 6_000L) else null)
                                ?: com.example.location.LiveLocationTracker.getBestImmediateLocation(applicationContext)
                            }
                            netAllowed -> {
                              com.example.location.LiveLocationTracker.awaitLowPowerNetworkOrCellLocation(applicationContext, 7_000L)
                            }
                            else -> null
                          }
                          if (freshLoc != null) {
                            onNewLocation(freshLoc, forceUpload = true)
                          }
                          publishLiveDiagnostics(activeChildId)
                          com.example.data.cloud.FirestoreCloudBridge.publishChildBrokerOrLockUpdateAsync(
                            context = applicationContext,
                            childId = activeChildId,
                            rawPairingCode = com.example.util.BootPrefs.getPairingCode(applicationContext),
                            source = "LOC_REQ",
                            force = true
                          )
                        }
                        com.example.data.cloud.OfflineStoreAndForwardManager.flushUnsyncedHistoryToParent(applicationContext, activeChildId)
                      }
                      "GPS_TRACKING_ON" -> {
                        com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(
                          activeChildId,
                          gpsTrackingEnabled = true
                        )
                        com.example.util.BootPrefs.setGpsTrackingEnabled(applicationContext, true)
                        com.example.location.LiveLocationTracker.setGpsTrackingAllowed(true)
                        dao.setChildGpsTrackingEnabled(activeChildId, true)
                        com.example.util.DeviceControlDebugger.logEvent(
                          "РЕЖИМ_GPS",
                          "Отслеживание GPS ВКЛЮЧЕНО родителем — включаем спутники и запрашиваем свежие координаты",
                          "SUCCESS",
                          "CHILD"
                        )
                        com.example.location.SystemLocationController.requestSystemLocationState(
                          context = applicationContext,
                          desiredEnabled = true
                        ) { _, _ ->
                          serviceScope.launch(Dispatchers.Main) {
                            startGpsTracking(requestImmediateFix = true)
                          }
                          serviceScope.launch(bgIoDispatcher) {
                            val freshLoc = com.example.location.LiveLocationTracker.awaitHighAccuracyLocation(applicationContext, 10_000L)
                              ?: (if (com.example.location.LiveLocationTracker.isNetworkLocationAllowed) {
                                com.example.location.LiveLocationTracker.awaitLowPowerNetworkOrCellLocation(applicationContext, 6_000L)
                              } else null)
                              ?: com.example.location.LiveLocationTracker.getBestImmediateLocation(applicationContext)
                            if (freshLoc != null) {
                              onNewLocation(freshLoc, forceUpload = true)
                            }
                            publishLiveDiagnostics(activeChildId)
                            com.example.data.cloud.FirestoreCloudBridge.publishChildBrokerOrLockUpdateAsync(
                              context = applicationContext,
                              childId = activeChildId,
                              rawPairingCode = com.example.util.BootPrefs.getPairingCode(applicationContext),
                              source = "GPS_ON",
                              force = true
                            )
                          }
                        }
                      }
                      "GPS_TRACKING_OFF" -> {
                        com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(
                          activeChildId,
                          gpsTrackingEnabled = false
                        )
                        com.example.util.BootPrefs.setGpsTrackingEnabled(applicationContext, false)
                        com.example.location.LiveLocationTracker.setGpsTrackingAllowed(false)
                        dao.setChildGpsTrackingEnabled(activeChildId, false)
                        val keepNetworkLoc = com.example.location.LiveLocationTracker.isNetworkLocationAllowed
                        com.example.util.DeviceControlDebugger.logEvent(
                          "РЕЖИМ_GPS",
                          if (keepNetworkLoc) {
                            "Спутниковый GPS ВЫКЛЮЧЕН родителем — продолжаем лёгкий трекинг по мобильной сети и вышкам"
                          } else {
                            "Отслеживание GPS ВЫКЛЮЧЕНО родителем — останавливаем трекер"
                          },
                          "WARNING",
                          "CHILD"
                        )
                        launch(Dispatchers.Main) {
                          stopGpsTracking()
                        }
                        if (!keepNetworkLoc) {
                          com.example.location.SystemLocationController.requestSystemLocationState(
                            context = applicationContext,
                            desiredEnabled = false
                          ) { _, _ ->
                            serviceScope.launch(bgIoDispatcher) {
                              publishLiveDiagnostics(activeChildId)
                              com.example.data.cloud.FirestoreCloudBridge.publishChildBrokerOrLockUpdateAsync(
                                context = applicationContext,
                                childId = activeChildId,
                                rawPairingCode = com.example.util.BootPrefs.getPairingCode(applicationContext),
                                source = "GPS_OFF",
                                force = true
                              )
                            }
                          }
                        } else {
                          serviceScope.launch(bgIoDispatcher) {
                            publishLiveDiagnostics(activeChildId)
                            com.example.data.cloud.FirestoreCloudBridge.publishChildBrokerOrLockUpdateAsync(
                              context = applicationContext,
                              childId = activeChildId,
                              rawPairingCode = com.example.util.BootPrefs.getPairingCode(applicationContext),
                              source = "GPS_OFF_NET_ON",
                              force = true
                            )
                          }
                        }
                      }
                      "NETWORK_LOC_ON" -> {
                        com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(
                          activeChildId,
                          networkLocationEnabled = true
                        )
                        com.example.util.BootPrefs.setNetworkLocationEnabled(applicationContext, true)
                        com.example.location.LiveLocationTracker.setNetworkLocationAllowed(true)
                        dao.setChildNetworkLocationEnabled(activeChildId, true)
                        com.example.util.DeviceControlDebugger.logEvent(
                          "РЕЖИМ_СЕТЬ_ГЕО",
                          "Геолокация по мобильной сети и вышкам ВКЛЮЧЕНА родителем — запрашиваем координаты без спутников",
                          "SUCCESS",
                          "CHILD"
                        )
                        serviceScope.launch(bgIoDispatcher) {
                          val freshLoc = com.example.location.LiveLocationTracker.awaitLowPowerNetworkOrCellLocation(applicationContext, 7_000L)
                          if (freshLoc != null) {
                            onNewLocation(freshLoc, forceUpload = true)
                          } else {
                            val cellSig = com.example.location.LiveLocationTracker.readServingCellSignature(applicationContext)
                            if (cellSig.isNotBlank()) {
                              com.example.data.cloud.OfflineStoreAndForwardManager.recordOfflineCellTowerSighting(
                                context = applicationContext,
                                childId = activeChildId,
                                cellSignature = cellSig
                              )
                            }
                          }
                          publishLiveDiagnostics(activeChildId)
                          com.example.data.cloud.FirestoreCloudBridge.publishChildBrokerOrLockUpdateAsync(
                            context = applicationContext,
                            childId = activeChildId,
                            rawPairingCode = com.example.util.BootPrefs.getPairingCode(applicationContext),
                            source = "NET_LOC_ON",
                            force = true
                          )
                        }
                      }
                      "NETWORK_LOC_OFF" -> {
                        com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(
                          activeChildId,
                          networkLocationEnabled = false
                        )
                        com.example.util.BootPrefs.setNetworkLocationEnabled(applicationContext, false)
                        com.example.location.LiveLocationTracker.setNetworkLocationAllowed(false)
                        dao.setChildNetworkLocationEnabled(activeChildId, false)
                        com.example.util.DeviceControlDebugger.logEvent(
                          "РЕЖИМ_СЕТЬ_ГЕО",
                          "Геолокация по мобильной сети и вышкам ВЫКЛЮЧЕНА родителем",
                          "WARNING",
                          "CHILD"
                        )
                        serviceScope.launch(bgIoDispatcher) {
                          publishLiveDiagnostics(activeChildId)
                          com.example.data.cloud.FirestoreCloudBridge.publishChildBrokerOrLockUpdateAsync(
                            context = applicationContext,
                            childId = activeChildId,
                            rawPairingCode = com.example.util.BootPrefs.getPairingCode(applicationContext),
                            source = "NET_LOC_OFF",
                            force = true
                          )
                        }
                      }
                      "SET_DNS_FILTER" -> {
                        val enabled = payload.trim() != "0" && !payload.trim().equals("false", ignoreCase = true)
                        KidsGuardDnsFilterVpnService.applyEnabledState(applicationContext, enabled)
                      }
                      "REFRESH_APPS" -> {
                        serviceScope.launch(bgIoDispatcher) {
                          DeviceUsageTracker.ensureDailyMidnightReset(applicationContext, activeChildId)
                          val realApps = com.example.util.DeviceAppsProvider.getInstalledLaunchableApps(applicationContext, activeChildId)
                          if (realApps.isNotEmpty()) {
                            val bootBlockedSet = com.example.util.BootPrefs.getBlockedPackages(applicationContext).map { it.lowercase() }.toSet()
                            val bootLimits = com.example.util.BootPrefs.getAppLimitsMap(applicationContext)
                            val prevApps = dao.getAppsForChildOnce(activeChildId).associateBy { it.packageName.trim().lowercase() }
                            val nowMergeMs = System.currentTimeMillis()
                            val merged = realApps.map { app ->
                              val key = app.packageName.trim().lowercase()
                              val prev = prevApps[key]
                              val mustBeBlocked = com.example.util.BootPrefs.resolveChildAppBlockedState(
                                dbBlocked = prev?.isBlocked,
                                bootBlocked = key in bootBlockedSet,
                                explicitDecision = com.example.util.BootPrefs.getRecentExplicitAppBlockEntry(key),
                                nowMs = nowMergeMs
                              )
                              com.example.util.BootPrefs.saveBlockedPackage(applicationContext, app.packageName, mustBeBlocked)
                              val effectiveLimit = if ((prev?.dailyLimitMinutes ?: 0) > 0) {
                                prev!!.dailyLimitMinutes
                              } else {
                                bootLimits[key] ?: 0
                              }
                              if (prev != null) {
                                app.copy(
                                  isBlocked = mustBeBlocked,
                                  dailyLimitMinutes = effectiveLimit,
                                  usedMinutesToday = prev.usedMinutesToday
                                )
                              } else {
                                app.copy(
                                  isBlocked = mustBeBlocked,
                                  dailyLimitMinutes = effectiveLimit
                                )
                              }
                            }
                            dao.replaceChildAppsStrictlyFromRemote(activeChildId, merged)
                            cloudSync.uploadChildApps(activeChildId, merged)
                          }
                          DeviceUsageTracker.syncRealUsageStats(applicationContext, activeChildId)
                          cloudSync.clearRemoteCommand(activeChildId)
                        }
                      }
                      "START_LIVE_STREAM" -> {
                        // Если AccessibilityService активен, он сам обрабатывает START_LIVE_STREAM без дублей.
                        val accSvc = KidsGuardAccessibilityService.instance
                        if (accSvc == null) {
                          KidsGuardAccessibilityService.activateLiveStreamingWindow(60_000L)
                          val appLabel = DeviceUsageTracker.resolveCurrentForegroundApp(applicationContext)
                          ScreenShotManager.triggerHardwareScreenCapture(appLabel, false) { item ->
                            serviceScope.launch(bgIoDispatcher) {
                              if (!item.base64Bitmap.isNullOrBlank()) {
                                cloudSync.uploadScreenSnapshot(activeChildId, appLabel, item.base64Bitmap)
                              } else {
                                cloudSync.updateActiveAppOnly(activeChildId, appLabel)
                              }
                            }
                          }
                        }
                        serviceScope.launch(bgIoDispatcher) {
                          kotlinx.coroutines.delay(1_200L)
                          publishLiveDiagnostics(activeChildId)
                        }
                      }
                      "TAKE_SCREENSHOT" -> {
                        // Одиночный снимок экрана строго по кнопке родителя (без включения Live-цикла и без дублей!)
                        val accSvc = KidsGuardAccessibilityService.instance
                        if (accSvc == null) {
                          val appLabel = DeviceUsageTracker.resolveCurrentForegroundApp(applicationContext)
                          ScreenShotManager.triggerHardwareScreenCapture(appLabel, false) { item ->
                            serviceScope.launch(bgIoDispatcher) {
                              if (!item.base64Bitmap.isNullOrBlank()) {
                                cloudSync.uploadScreenSnapshot(activeChildId, appLabel, item.base64Bitmap)
                              } else {
                                cloudSync.updateActiveAppOnly(activeChildId, appLabel)
                              }
                            }
                          }
                        }
                      }
                      "QUERY_ACTIVE_APP" -> {
                        // Pro.93: Только текстовое имя активного приложения (0 снимков экрана!)
                        val appLabel = DeviceUsageTracker.resolveCurrentForegroundApp(applicationContext)
                        cloudSync.updateActiveAppOnly(activeChildId, appLabel)
                      }
                      "STOP_LIVE_STREAM" -> {
                        KidsGuardAccessibilityService.stopLiveStreamingWindow()
                        serviceScope.launch(bgIoDispatcher) {
                          publishLiveDiagnostics(activeChildId)
                        }
                      }
                      "UPDATE_APP", "APP_UPDATE" -> {
                        cloudSync.clearRemoteCommand(activeChildId)
                        dao.setChildUpdatePending(activeChildId, true)
                        val targetVer = if (payload.contains("|")) payload.substringBefore("|").trim() else ""
                        val rawUrl = if (payload.contains("|")) payload.substringAfter("|").trim() else payload.trim()
                        val targetUrl = rawUrl.ifBlank { com.example.util.ApkUpdateInstaller.SHARED_APK_URL }
                        com.example.util.ApkUpdateInstaller.downloadAndInstallLatestApk(
                          context = applicationContext,
                          customUrl = targetUrl,
                          isSilentChildUpdate = true,
                          targetChildId = activeChildId,
                          targetVersionOverride = targetVer
                        )
                      }
                    }
                  }
                }
              } catch (e: Exception) {
                Log.e(TAG, "observeRemoteCommands retry: ${e.message}")
              }
            }
          }
        }
      }

      // 4. Phase 4C: Background Chat & Attention Popup Listener on Child device (works even when app UI is swiped away)
      launch(bgIoDispatcher) {
        com.example.data.cloud.RealtimeCloudRelay.incomingChatsFlow.collect { incomingMsg ->
          val cfg = dao.getFamilyConfigOnce()
          if (cfg?.selectedRole != "CHILD") return@collect
          val targetId = cfg.thisDeviceChildId.takeIf { it > 0 } ?: activeChildId
          if (incomingMsg.senderRole.equals("PARENT", ignoreCase = true)) {
            FloatingChatOverlayService.showIncomingMessageOrSos(
              context = applicationContext,
              childId = targetId,
              senderName = incomingMsg.senderName.ifBlank { "Родитель" },
              senderRole = "PARENT",
              messageText = incomingMsg.text,
              isSosAlert = incomingMsg.isAttentionSignal
            )
          }
        }
      }

      // 5. Synchronized Chat Clear listener on Child device (works even when app UI is swiped away)
      launch(bgIoDispatcher) {
        com.example.data.cloud.RealtimeCloudRelay.chatClearedFlow.collect { _ ->
          val cfg = dao.getFamilyConfigOnce()
          if (cfg?.selectedRole != "CHILD") return@collect
          try {
            dao.deleteAllChatMessages()
          } catch (_: Exception) {}
          try {
            FloatingChatOverlayService.dismissOverlay(applicationContext)
          } catch (_: Exception) {}
        }
      }
    }
  }

  private fun stopGpsTracking() {
    try {
      bgLocationListener?.let { listener ->
        locationManager?.removeUpdates(listener)
      }
      fusedCallback?.let { cb ->
        fusedClient?.removeLocationUpdates(cb)
      }
      isGpsTrackingStarted = false
      gpsHighAccuracyActive = false
      if (lastFgsIncludedLocation) {
        promoteToForeground(includeMediaProjection = lastFgsIncludedMediaProjection)
      }
      Log.d(TAG, "GPS tracking stopped & LOCATION FGS type released (0% GPS battery drain)")
    } catch (e: Exception) {
      Log.e(TAG, "stopGpsTracking error: ${e.message}")
    }
  }

  @SuppressLint("MissingPermission")
  private fun startGpsTracking(requestImmediateFix: Boolean = false) {
    if (com.example.location.LiveLocationTracker.isEmulator()) return
    if (!com.example.location.LiveLocationTracker.isGpsTrackingAllowed) {
      stopGpsTracking()
      return
    }
    val fineGranted = androidx.core.content.ContextCompat.checkSelfPermission(
      this,
      android.Manifest.permission.ACCESS_FINE_LOCATION
    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    val coarseGranted = androidx.core.content.ContextCompat.checkSelfPermission(
      this,
      android.Manifest.permission.ACCESS_COARSE_LOCATION
    ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    if (!fineGranted && !coarseGranted) {
      Log.w(TAG, "Location permission not granted yet")
      return
    }

    // Если сервис стартовал до выдачи разрешения геолокации, обновляем FGS с типом LOCATION,
    // чтобы Android 11–15 / Xiaomi HyperOS разрешал фоновый GPS!
    if (!lastFgsIncludedLocation) {
      promoteToForeground(includeMediaProjection = lastFgsIncludedMediaProjection)
    }

    // Pro 27: Адаптивный событийный GPS без постоянных опросов на стоянке:
    // 1. Разовый запрос (кнопка «Обновить» или первый фикс) → 1 свежая точка без запуска минутного цикла.
    // 2. Стоянка (STATIONARY) → BALANCED_POWER_ACCURACY с порогом 50 м (почти 0% заряда, спутники спят).
    // 3. Реальное движение (MOVING >= 50 м) → HIGH_ACCURACY с порогом 50 м, только пока ребёнок в пути!
    val hasInitialFix = lastBgLocation != null
    val wantHighAccuracy = currentMotionPhase == com.example.location.LiveLocationTracker.MotionPhase.MOVING
    val needReconfigure = !isGpsTrackingStarted || (gpsHighAccuracyActive != wantHighAccuracy)

    try {
      val fc = fusedClient
      if (fc != null) {
        try {
          if (!hasInitialFix) {
            fc.lastLocation.addOnSuccessListener { loc ->
              val ageMs = if (loc != null && loc.time > 0L) (System.currentTimeMillis() - loc.time).coerceAtLeast(0L) else Long.MAX_VALUE
              if (loc != null && ageMs <= 10 * 60_000L && !com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(loc.latitude, loc.longitude)) {
                onNewLocation(loc, forceUpload = false)
              }
            }
          }
          if (requestImmediateFix || !hasInitialFix) {
            serviceScope.launch(bgIoDispatcher) {
              val fresh = com.example.location.LiveLocationTracker.awaitHighAccuracyLocation(applicationContext, 10_000L)
              if (fresh != null) {
                onNewLocation(fresh, forceUpload = requestImmediateFix)
              }
              publishLiveDiagnostics(activeChildId)
            }
          }
          if (needReconfigure) {
            fusedCallback?.let { prev -> try { fc.removeLocationUpdates(prev) } catch (_: Exception) {} }
            val cb = object : com.google.android.gms.location.LocationCallback() {
              override fun onLocationResult(result: com.google.android.gms.location.LocationResult) {
                if (!com.example.location.LiveLocationTracker.isGpsTrackingAllowed) {
                  stopGpsTracking()
                  return
                }
                val bestInBatch = result.locations
                  .filter { !com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(it.latitude, it.longitude) }
                  .minByOrNull { if (it.accuracy > 0f) it.accuracy else 999f }
                  ?: result.lastLocation
                if (bestInBatch != null) {
                  com.example.util.AppEnergyMeter.recordModuleEvent(com.example.util.AppEnergyMeter.ModuleKind.GPS)
                  onNewLocation(bestInBatch)
                }
                // Если ребёнок остановился, а GPS был в режиме движения — переводим обратно в тихий режим стоянки
                val shouldBeHigh = currentMotionPhase == com.example.location.LiveLocationTracker.MotionPhase.MOVING
                if (gpsHighAccuracyActive != shouldBeHigh) {
                  startGpsTracking(requestImmediateFix = false)
                }
              }
            }
            fusedCallback = cb
            val intervalMs = if (wantHighAccuracy) 60_000L else 300_000L
            val minIntervalMs = if (wantHighAccuracy) 30_000L else 120_000L
            val minDistanceM = com.example.location.LiveLocationTracker.ADAPTIVE_MOVEMENT_THRESHOLD_METERS.toFloat()
            val reqPriority = if (wantHighAccuracy) {
              com.google.android.gms.location.Priority.PRIORITY_HIGH_ACCURACY
            } else {
              com.google.android.gms.location.Priority.PRIORITY_BALANCED_POWER_ACCURACY
            }
            val req = com.google.android.gms.location.LocationRequest.Builder(reqPriority, intervalMs)
              .setMinUpdateIntervalMillis(minIntervalMs)
              .setMinUpdateDistanceMeters(minDistanceM)
              .setWaitForAccurateLocation(false)
              .build()
            fc.requestLocationUpdates(req, cb, android.os.Looper.getMainLooper())
            isGpsTrackingStarted = true
            gpsHighAccuracyActive = wantHighAccuracy
          }
          return
        } catch (_: Exception) {}
      }

      // 2. Fallback LocationManager (строго по движению >= 50 м)
      val bestImmediate = com.example.location.LiveLocationTracker.getBestImmediateLocation(this)
      bestImmediate?.let { onNewLocation(it, forceUpload = requestImmediateFix || !hasInitialFix) }
      val lm = locationManager ?: return
      val listener = bgLocationListener ?: object : LocationListener {
        override fun onLocationChanged(location: Location) {
          if (!com.example.location.LiveLocationTracker.isGpsTrackingAllowed) {
            stopGpsTracking()
            return
          }
          com.example.util.AppEnergyMeter.recordModuleEvent(com.example.util.AppEnergyMeter.ModuleKind.GPS)
          onNewLocation(location)
        }
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
      }.also { bgLocationListener = it }

      if (needReconfigure) {
        try { lm.removeUpdates(listener) } catch (_: Exception) {}
        val minTimeMs = if (wantHighAccuracy) 60_000L else 600_000L
        val minDistM = com.example.location.LiveLocationTracker.ADAPTIVE_MOVEMENT_THRESHOLD_METERS.toFloat()
        val bgProviders = if (wantHighAccuracy) {
          listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
        } else {
          listOf(LocationManager.PASSIVE_PROVIDER)
        }
        for (provider in bgProviders) {
          try {
            if (lm.allProviders.contains(provider)) {
              lm.requestLocationUpdates(provider, minTimeMs, minDistM, listener, android.os.Looper.getMainLooper())
            }
          } catch (_: Exception) {}
        }
        isGpsTrackingStarted = true
        gpsHighAccuracyActive = wantHighAccuracy
      }
    } catch (e: Exception) {
      Log.e(TAG, "startGpsTracking error: ${e.message}")
    }
  }

  @Volatile
  private var gpsHighAccuracyActive: Boolean = false

  @Volatile
  private var currentMotionPhase: com.example.location.LiveLocationTracker.MotionPhase =
    com.example.location.LiveLocationTracker.MotionPhase.STATIONARY

  @Volatile
  private var lastBgLocation: Location? = null

  @Volatile
  private var lastLocationUploadTimeMs: Long = 0L

  private fun onNewLocation(loc: Location, forceUpload: Boolean = false) {
    if (com.example.location.LiveLocationTracker.isEmulator() ||
        com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(loc.latitude, loc.longitude)) {
      return
    }
    val nowMs = System.currentTimeMillis()
    if (loc.accuracy in 0.1f..80f) {
      com.example.location.LiveLocationTracker.lastKnownHighAccuracyLocation = loc
    }
    val prev = lastBgLocation
    val speedKmh = (loc.speed * 3.6f).coerceAtLeast(0f)
    val decision = com.example.location.LiveLocationTracker.evaluateAdaptiveLocationUpdate(
      candidateLat = loc.latitude,
      candidateLng = loc.longitude,
      candidateAccuracyMeters = loc.accuracy,
      candidateSpeedKmh = speedKmh,
      candidateTimeMs = nowMs,
      anchorLat = prev?.latitude ?: 0.0,
      anchorLng = prev?.longitude ?: 0.0,
      anchorAccuracyMeters = prev?.accuracy ?: 0f,
      anchorTimeMs = lastLocationUploadTimeMs,
      currentPhase = currentMotionPhase,
      forceOnDemand = forceUpload
    )
    currentMotionPhase = decision.nextPhase
    if (!decision.shouldPublish) {
      return
    }

    if (prev == null || decision.shouldRecordHistory || decision.reason == "ACCURACY_REFINED") {
      lastBgLocation = loc
      lastLocationUploadTimeMs = nowMs
    }
    com.example.location.LiveLocationTracker.lastFixProvider = loc.provider ?: "fused"
    com.example.location.LiveLocationTracker.lastFixAccuracyMeters = loc.accuracy
    com.example.location.LiveLocationTracker.lastFixReceivedAtMs = nowMs
    com.example.location.LiveLocationTracker.lastFixAttemptError = ""

    serviceScope.launch(bgIoDispatcher) {
      try {
        val database = KidsGuardDatabase.getDatabase(applicationContext)
        val dao = database.kidsGuardDao()
        val cfg = dao.getFamilyConfigOnce()
        val bootCfg = com.example.util.BootPrefs.load(applicationContext)
        if (cfg?.selectedRole != "CHILD" && bootCfg.permanentHardwareRole != "CHILD") return@launch
        val childId = cfg?.thisDeviceChildId?.takeIf { it > 0 }
          ?: bootCfg.childId.takeIf { it > 0 }
          ?: cfg?.currentActiveChildId?.takeIf { it > 0 }
          ?: activeChildId.takeIf { it > 0 }
          ?: 1L
        activeChildId = childId
        val address = com.example.location.LiveLocationTracker.reverseGeocodeExact(applicationContext, loc.latitude, loc.longitude)
        dao.updateChildLocation(childId, loc.latitude, loc.longitude, address, System.currentTimeMillis())
        if (decision.shouldRecordHistory) {
          com.example.data.cloud.OfflineStoreAndForwardManager.recordChildLocationOffline(
            context = applicationContext,
            childId = childId,
            lat = loc.latitude,
            lng = loc.longitude,
            address = address,
            speedKmh = speedKmh,
            accuracyMeters = if (loc.accuracy > 0f) loc.accuracy else 10f,
            source = com.example.location.LiveLocationTracker.classifyLocationSource(loc.provider),
            forceRecord = false
          )
        }
        cloudSync.updateLocation(childId, loc.latitude, loc.longitude, address)
        publishLiveDiagnostics(childId)
        Log.d(TAG, "Real Child Location synced (${decision.reason}): ${loc.latitude}, ${loc.longitude} ($address)")
      } catch (e: Exception) {
        Log.e(TAG, "onNewLocation error: ${e.message}")
      }
    }
  }

  private suspend fun publishLiveDiagnostics(childId: Long) {
    try {
      val powerReading = com.example.util.AppEnergyMeter.read(applicationContext)
      val cpu1m = com.example.util.AppEnergyMeter.measureProcessCpuPercent1m()
      val fineGranted = androidx.core.content.ContextCompat.checkSelfPermission(
        applicationContext,
        android.Manifest.permission.ACCESS_FINE_LOCATION
      ) == android.content.pm.PackageManager.PERMISSION_GRANTED
      val coarseGranted = androidx.core.content.ContextCompat.checkSelfPermission(
        applicationContext,
        android.Manifest.permission.ACCESS_COARSE_LOCATION
      ) == android.content.pm.PackageManager.PERMISSION_GRANTED
      val bgGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        androidx.core.content.ContextCompat.checkSelfPermission(
          applicationContext,
          android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
      } else true
      val lm = applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
      val sysLocationOn = try {
        if (lm == null) false
        else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) lm.isLocationEnabled
        else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
      } catch (_: Exception) { true }
      val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
      val batteryUnrestricted = try {
        pm?.isIgnoringBatteryOptimizations(applicationContext.packageName) ?: true
      } catch (_: Exception) { true }
      val nowMs = System.currentTimeMillis()
      val lastFixMs = com.example.location.LiveLocationTracker.lastFixReceivedAtMs
      val fixAgeSec = if (lastFixMs > 0L) ((nowMs - lastFixMs).coerceAtLeast(0L) / 1000L).toInt() else -1
      val provider = com.example.location.LiveLocationTracker.lastFixProvider
      val accuracyM = com.example.location.LiveLocationTracker.lastFixAccuracyMeters.toInt().coerceAtLeast(0)
      val timedOut = com.example.location.LiveLocationTracker.lastFixAttemptError == "FIX_TIMEOUT"
      val diag = com.example.location.LiveLocationTracker.classifyGpsDiagStatus(
        gpsEnabledByParent = com.example.location.LiveLocationTracker.isGpsTrackingAllowed,
        hasFineOrCoarsePermission = fineGranted || coarseGranted,
        hasBackgroundPermission = bgGranted,
        isSystemLocationEnabled = sysLocationOn,
        isBatteryUnrestricted = batteryUnrestricted,
        isNetworkAllowed = com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow(),
        lastFixAgeSec = fixAgeSec,
        provider = provider,
        accuracyMeters = accuracyM,
        lastAttemptTimedOut = timedOut,
        pendingSystemLocationToggle = com.example.location.SystemLocationController.getPendingState(applicationContext),
        networkEnabledByParent = com.example.location.LiveLocationTracker.isNetworkLocationAllowed
      )
      com.example.location.LiveLocationTracker.lastGpsDiagCode = diag.code
      com.example.location.LiveLocationTracker.lastGpsDiagLabel = diag.label
      val energyProfile = com.example.util.AppEnergyMeter.collectEnergyProfile(
        context = applicationContext,
        liveStreamActive = KidsGuardAccessibilityService.isLiveStreamingActiveNow(),
        parentWatchingActive = com.example.data.cloud.DirectP2pSocketEngine.isParentActivelyConnected() ||
          com.example.data.cloud.DirectP2pSocketEngine.isParentMapViewing(),
        gpsSatelliteEnabled = com.example.location.LiveLocationTracker.isGpsTrackingAllowed,
        networkLocationEnabled = com.example.location.LiveLocationTracker.isNetworkLocationAllowed,
        dnsVpnActive = KidsGuardDnsFilterVpnService.isRunning,
        systemReading = powerReading,
        cpuPercent1m = cpu1m
      )
      com.example.data.cloud.RealtimeCloudRelay.publishPowerStats(
        childId = childId,
        appPercent = powerReading?.appPercent ?: -1,
        mahPerHour = energyProfile.totalMahPerHour,
        percentPerHour = energyProfile.totalPercentPerHour,
        cpuPercent1m = cpu1m,
        gpsStatusCode = diag.code,
        gpsStatusLabel = diag.label,
        gpsProvider = provider,
        gpsAccuracyMeters = accuracyM,
        gpsFixAgeSec = fixAgeSec,
        networkType = com.example.data.cloud.DirectP2pSocketEngine.getActiveNetworkTypeLabel(),
        dnsVpnActive = KidsGuardDnsFilterVpnService.isRunning,
        energyProfile = energyProfile
      )
    } catch (_: Exception) {}
  }

  private fun readBatteryLevel(): Int {
    return com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(applicationContext)
  }

  private fun playLoudAlarm() {
    com.example.util.SoundAlertManager.playLoudAttentionSignal(applicationContext)
  }

  private fun bringLockScreenToFront() {
    try {
      com.example.ui.screens.ChildLockScreenActivity.launch(
        applicationContext,
        "Экран заблокирован родительским контролем KidsGuard"
      )
    } catch (_: Exception) {}
  }

  private fun createNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val channel = NotificationChannel(
        CHANNEL_ID,
        "KidsGuard MDM • Родительский контроль",
        NotificationManager.IMPORTANCE_LOW
      ).apply {
        description = "Уведомление об активном родительском контроле KidsGuard MDM"
        setShowBadge(true)
      }
      val manager = getSystemService(NotificationManager::class.java)
      manager?.createNotificationChannel(channel)
    }
  }

  private fun buildForegroundNotification(content: String): Notification {
    val pendingIntent = PendingIntent.getActivity(
      this,
      0,
      Intent(this, MainActivity::class.java),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setContentTitle("KidsGuard MDM • Родительский контроль активен")
      .setContentText(content)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setCategory(NotificationCompat.CATEGORY_SERVICE)
      .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
      .setOngoing(true)
      .setContentIntent(pendingIntent)
      .build()
  }

  private fun registerScreenOffReceiver() {
    try {
      val filter = android.content.IntentFilter().apply {
        addAction(Intent.ACTION_SCREEN_OFF)
        addAction(Intent.ACTION_SCREEN_ON)
        addAction(Intent.ACTION_USER_PRESENT)
        addAction(android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
      }
      androidx.core.content.ContextCompat.registerReceiver(
        applicationContext,
        screenOffReceiver,
        filter,
        androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
      )
      val dozeFilter = android.content.IntentFilter(ACTION_DOZE_STANDBY_PULSE)
      androidx.core.content.ContextCompat.registerReceiver(
        applicationContext,
        dozeHeartbeatReceiver,
        dozeFilter,
        androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
      )
      if (!DeviceUsageTracker.isInteractive(applicationContext)) {
        if (screenOffSinceMs == 0L) screenOffSinceMs = System.currentTimeMillis()
        scheduleNextDozeStandbyPulse()
      }
    } catch (_: Exception) {
    }
  }

  override fun onDestroy() {
    isRunning = false
    if (instance === this) instance = null
    // Pro 28 (Bug #6): Обязательно отменяем все корутины serviceScope и останавливаем GPS,
    // иначе при пересоздании FGS на Xiaomi старые циклы и Room-коллекторы утекают и плодят 125+ потоков!
    try {
      stopGpsTracking()
    } catch (_: Exception) {}
    try {
      serviceScope.cancel()
    } catch (_: Exception) {}
    releaseChildWifiLock()
    cancelDozeStandbyPulse()
    // КРИТИЧНО: НЕ отправляем publishChildOffline при остановке/перезапуске фонового сервиса,
    // так как системный KidsGuardAccessibilityService продолжает держать связь 24/7 и тут же перезапустит FGS!
    // Pro 28: Все 3 ресивера регистрировались на applicationContext -> отписываем строго с applicationContext!
    try {
      applicationContext.unregisterReceiver(powerConnectionReceiver)
    } catch (_: Exception) {
    }
    try {
      applicationContext.unregisterReceiver(screenOffReceiver)
    } catch (_: Exception) {
    }
    try {
      applicationContext.unregisterReceiver(dozeHeartbeatReceiver)
    } catch (_: Exception) {
    }
    // Pro 20 / Pro 23: Если фоновый сервис ребёнка был неожиданно выгружен системой (MIUI/PowerKeeper/LMK),
    // записываем событие сразу на диск и взводим быстрый Watchdog (15с) + JobScheduler (5с) для самовосстановления.
    try {
      val cfg = com.example.util.BootPrefs.load(applicationContext)
      if (cfg.role == "CHILD" || cfg.permanentHardwareRole == "CHILD") {
        com.example.util.DeviceControlDebugger.logEventImmediate(
          action = "СЛУЖБА_ОСТАНОВЛЕНА",
          details = "Фоновая служба KidsGuardBackgroundService завершена системой (onDestroy | сеть=${com.example.data.cloud.DirectP2pSocketEngine.getActiveNetworkTypeLabel()}, 4G=${cfg.allowMobileData}, A11y=${KidsGuardAccessibilityService.instance != null})",
          status = "WARNING",
          source = "CHILD"
        )
        com.example.receiver.KidsGuardWatchdogReceiver.scheduleWatchdog(applicationContext, 15_000L)
        KidsGuardBootJobService.scheduleImmediateNetworkWake(applicationContext, 5_000L)
        KidsGuardBootJobService.scheduleExpeditedNetworkWake(applicationContext)
        KidsGuardBootJobService.schedulePeriodic(applicationContext)
        KidsGuardBootJobService.schedulePowerRecoveryJobsIfNeeded(applicationContext)
      }
    } catch (_: Exception) {
    }
    super.onDestroy()
  }

  companion object {
    private const val ACTION_DOZE_STANDBY_PULSE = "com.example.ACTION_DOZE_STANDBY_PULSE"
    internal const val BG_ROUTE_INTERVAL_SCREEN_ON_MS = 5L * 60_000L   // 5 мин при включённом экране (без 60с спама PowerKeeper!)
    internal const val BG_ROUTE_INTERVAL_SCREEN_OFF_MS = 12L * 60_000L // 12 мин при выключенном экране
    internal const val BG_ROUTE_MIN_CELL_COOLDOWN_MS = 4L * 60_000L    // защита от частых замеров при перескоке вышек
    internal const val OFFLINE_MOVEMENT_GNSS_COOLDOWN_MS = 12L * 60_000L // разовый оффлайн-фикс GNSS при уходе из Wi-Fi на новую вышку

    /**
     * Pro 30: Решает, нужно ли сделать разовый короткий оффлайн-снимок GNSS (работает без интернета и без 4G),
     * когда ребёнок вышел из зоны Wi-Fi, интернет недоступен (Android NETWORK_PROVIDER бессилен) и сменилась вышка.
     * На домашнем Wi-Fi или при неподвижной вышке в школе возвращает false (0% лишнего расхода батареи).
     */
    internal fun shouldAttemptOfflineSingleShotGnssFallback(
      onlineNow: Boolean,
      netAllowed: Boolean,
      gpsAllowed: Boolean,
      connectedWifiSig: String,
      cellTowerChanged: Boolean,
      hasRecentSample: Boolean,
      nowMs: Long,
      lastOfflineGnssAttemptMs: Long,
      cooldownMs: Long = OFFLINE_MOVEMENT_GNSS_COOLDOWN_MS
    ): Boolean {
      if (onlineNow || !netAllowed || gpsAllowed) return false
      if (connectedWifiSig.isNotBlank()) return false
      if (!cellTowerChanged && hasRecentSample) return false
      if (lastOfflineGnssAttemptMs > 0L && (nowMs - lastOfflineGnssAttemptMs) < cooldownMs) return false
      return true
    }

    /**
     * Pro 19: Xiaomi-безопасный фильтр замера маршрута.
     * - При первом замере (lastSampleMs == 0) — всегда разрешаем.
     * - Если прошло >= интервала (5 мин при экране ВКЛ / 12 мин при СНЕ) — разрешаем.
     * - Если телефон переключился на НОВУЮ сотовую вышку (не входящую в окно последних 3 «домашних» вышек,
     *   что исключает пинг-понг A ↔ B в квартире!) И прошла минимальная пауза >= 4 мин — разрешаем.
     */
    internal fun shouldSampleBackgroundRoutePoint(
      nowMs: Long,
      lastSampleMs: Long,
      screenOn: Boolean,
      currentCellSignature: String,
      recentCellSignatures: Collection<String>
    ): Boolean {
      if (lastSampleMs <= 0L) return true
      val elapsed = (nowMs - lastSampleMs).coerceAtLeast(0L)
      val targetInterval = if (screenOn) BG_ROUTE_INTERVAL_SCREEN_ON_MS else BG_ROUTE_INTERVAL_SCREEN_OFF_MS
      if (elapsed >= targetInterval) return true
      val cleanCell = currentCellSignature.trim()
      if (cleanCell.isNotBlank() &&
          recentCellSignatures.isNotEmpty() &&
          cleanCell !in recentCellSignatures &&
          elapsed >= BG_ROUTE_MIN_CELL_COOLDOWN_MS) {
        return true
      }
      return false
    }

    /** True, пока фоновый сервис жив. Watchdog в AccessibilityService проверяет его. */
    @Volatile
    var isRunning = false

    @Volatile
    var instance: KidsGuardBackgroundService? = null

    /** Pro 28 (Bug #5): Проверяет, что сервис запущен И его serviceScope активен (не «зомби»). */
    fun isScopeActive(): Boolean {
      val running = instance
      return isRunning && running != null && running.isServiceScopeAlive()
    }

    fun triggerKeepalivePulse(
      context: Context,
      childId: Long = 0L,
      lockNeedsRepair: Boolean = false,
      forceCloudReset: Boolean = false
    ): Boolean {
      val running = instance
      if (isRunning && running != null && running.isServiceScopeAlive()) {
        running.runDozeKeepalivePulse(
          initialChildId = childId,
          lockNeedsRepair = lockNeedsRepair,
          forceCloudReset = forceCloudReset
        )
        return true
      }
      return start(
        context = context,
        childId = childId,
        enableProjectionFgs = false,
        postUpdateRecovery = false,
        keepalivePulse = true,
        lockNeedsRepair = lockNeedsRepair,
        forceForegroundWake = forceCloudReset
      )
    }

    /**
     * Pro 43: НИКОГДА не удерживаем WIFI_MODE_FULL_LOW_LATENCY в простое или при выключенном экране!
     * На Xiaomi HyperOS 3 PowerKeeper специально принудительно убивает фоновые процессы с активным
     * Low-Latency WifiLock (именно поэтому WhatsApp живёт, а KidsGuard выгружали).
     * Удерживаем WifiLock строго на время активной LIVE-трансляции при включённом экране.
     */
    internal fun shouldHoldChildWifiLockNow(
      screenInteractive: Boolean,
      liveStreamActive: Boolean
    ): Boolean {
      return screenInteractive && liveStreamActive
    }

    fun start(
      context: Context,
      childId: Long = 0L,
      enableProjectionFgs: Boolean = false,
      postUpdateRecovery: Boolean = false,
      keepalivePulse: Boolean = false,
      lockNeedsRepair: Boolean = false,
      forceForegroundWake: Boolean = false
    ): Boolean {
      val intent = Intent(context, KidsGuardBackgroundService::class.java).apply {
        putExtra("CHILD_ID", childId)
        putExtra("ENABLE_PROJECTION_FGS", enableProjectionFgs)
        if (postUpdateRecovery) putExtra("POST_UPDATE_RECOVERY", true)
        if (keepalivePulse) putExtra("KEEPALIVE_PULSE", true)
        if (lockNeedsRepair) putExtra("LOCK_NEEDS_REPAIR", true)
        if (forceForegroundWake) putExtra("FORCE_FOREGROUND_WAKE", true)
      }
      return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          context.startForegroundService(intent)
        } else {
          context.startService(intent)
        }
        true
      } catch (e: Exception) {
        val errClass = e.javaClass.simpleName
        val errMsg = e.message?.take(120).orEmpty()
        Log.w(TAG, "Direct FGS start blocked ($errClass: $errMsg) -> trying AccessibilityService exemption")
        val a11yOk = try {
          KidsGuardAccessibilityService.instance?.startBackgroundServiceFromAccessibility(childId) == true
        } catch (_: Exception) {
          false
        }
        com.example.util.DeviceControlDebugger.logEventImmediate(
          action = "FGS_ЗАПУСК_ОТКЛОНЁН",
          details = "Прямой старт FGS отклонён ($errClass: $errMsg) | A11y-обход=$a11yOk | ${com.example.util.XiaomiDiagnosticsHelper.collectRuntimeResourceSummary()}",
          status = if (a11yOk) "INFO" else "WARNING",
          source = "CHILD"
        )
        if (!a11yOk) {
          KidsGuardBootJobService.scheduleExpeditedNetworkWake(context.applicationContext)
          Log.e(TAG, "Failed starting KidsGuardBackgroundService: $errMsg")
        }
        a11yOk
      }
    }

    fun startWithMediaProjection(context: Context, resultCode: Int, data: Intent, childId: Long = 0L) {
      try {
        val intent = Intent(context, KidsGuardBackgroundService::class.java).apply {
          putExtra("CHILD_ID", childId)
          putExtra("ENABLE_PROJECTION_FGS", true)
          putExtra("PROJECTION_RESULT_CODE", resultCode)
          putExtra("PROJECTION_RESULT_DATA", data)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          context.startForegroundService(intent)
        } else {
          context.startService(intent)
        }
      } catch (e: Exception) {
        Log.e(TAG, "Failed starting MediaProjection FGS: ${e.message}")
      }
    }

    fun stop(context: Context) {
      try {
        val intent = Intent(context, KidsGuardBackgroundService::class.java)
        context.stopService(intent)
      } catch (_: Exception) {}
    }
  }
}
