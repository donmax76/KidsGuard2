package com.example.data.cloud

import android.content.Context
import android.os.Build
import android.util.Log
import com.example.BuildConfig
import com.example.R
import com.example.data.local.KidsGuardDatabase
import com.example.data.model.LocationBreadcrumb
import com.example.data.model.OfflineLocationPointEntity
import com.example.util.BootPrefs
import com.example.util.DeviceControlDebugger
import com.example.util.XiaomiDiagnosticsHelper
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "FirestoreCloudBridge"

/**
 * Единый облачный центр KidsGuard Pro 16 на базе Firebase Firestore:
 * 1. Честный подтверждённый пульс ребёнка (3 мин Онлайн / до 20 мин Спящий / далее Офлайн).
 * 2. 100% команд управления и пробуждения доставляются через облачную очередь `commands/{cmdId}`.
 * 3. P2P/MQTT Broker Rendezvous: ребёнок публикует активный брокер и LAN IP, чтобы все родители
 *    подключались к тому же самому серверу для живого экрана.
 * 4. Многородительская синхронизация блокировки (`isDeviceLocked`, `lockUpdatedAtMs`, `lockUpdatedByRole`)
 *    без подмены серверного времени онлайна.
 * 5. Облачная история маршрута 24ч (`locations/{pointId}`) для синхронизации линий трекинга
 *    (GPS + мобильная сеть / Wi-Fi без GPS) между 2, 3 и более родителями.
 */
object FirestoreCloudBridge {
  private const val COLLECTION_DEVICES = "kg_devices"
  private const val SUBCOL_COMMANDS = "commands"
  // Должно строго соответствовать firestore.rules: `request.query.limit <= 30` для `/commands`!
  internal const val MAX_PENDING_COMMANDS_QUERY_LIMIT = 30
  private const val SUBCOL_DIAGNOSTICS = "diagnostics"
  private const val SUBCOL_LOCATIONS = "locations"

  enum class OperationType(val wire: String) {
    CREATE("create"),
    UPDATE("update"),
    DELETE("delete"),
    LIST("list"),
    GET("get"),
    WRITE("write")
  }

  data class QueuedCommandUiState(
    val commandId: String,
    val command: String,
    val status: String, // "PENDING", "ACKED", "EXPIRED"
    val updatedAtMs: Long,
    val labelRu: String
  )

  data class CloudBrokerRendezvous(
    val activeBroker: String = "",
    val activeLanIp: String = "",
    val activeLanPort: Int = 0,
    val updatedAtMs: Long = 0L
  )

  data class CloudLocationPointPayload(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val speedKmh: Float,
    val source: String, // "GPS", "NETWORK", "CELL", "PASSIVE", "FUSED"
    val address: String,
    val recordedAtMs: Long
  )

  private val bridgeExceptionHandler = CoroutineExceptionHandler { _, e ->
    Log.w(TAG, "FirestoreCloudBridge coroutine exception: ${e.message}")
  }
  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  private val bridgeIoDispatcher = Dispatchers.IO.limitedParallelism(4)
  private val bridgeScope = CoroutineScope(bridgeIoDispatcher + SupervisorJob() + bridgeExceptionHandler)
  private val pulseInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

  @Volatile
  private var firestoreInstance: FirebaseFirestore? = null

  @Volatile
  private var connectionVerified: Boolean = false

  @Volatile
  private var lastConnectionProbeMs: Long = 0L

  @Volatile
  private var lastConfirmedCloudPulseMs: Long = 0L

  @Volatile
  private var lastBrokerAnnouncePulseMs: Long = 0L

  @Volatile
  private var consecutiveGrpcTimeouts: Int = 0

  @Volatile
  private var preferFastHttpsRestUntilMs: Long = 0L

  internal const val FAST_HTTPS_REST_CIRCUIT_WINDOW_MS = 5L * 60_000L
  internal const val GRPC_TIMEOUT_CIRCUIT_THRESHOLD = 2

  /**
   * Pro 46: Автоматический предохранитель (circuit breaker) для Firestore gRPC.
   * Если на Xiaomi/мобильной сети gRPC дважды подряд завис на 4.5с, а прямой HTTPS REST v1
   * доставил пульс мгновенно (<250мс), следующие 5 минут пульсы идут сразу через быстрый HTTPS REST
   * без лишних 4.5с задержек и без раздувания пула потоков gRPC (было до 89 потоков на Redmi)!
   */
  internal fun shouldPreferFastHttpsRestForPulse(
    nowMs: Long,
    preferUntilMs: Long,
    fastWatchdogMode: Boolean,
    powerSaveMode: Boolean
  ): Boolean {
    if (preferUntilMs > nowMs) return true
    if (powerSaveMode && fastWatchdogMode) return true
    return false
  }

  @Volatile
  private var activeChildCode: String = ""

  @Volatile
  private var childCmdListener: ListenerRegistration? = null

  private val parentPresenceListeners = ConcurrentHashMap<String, ListenerRegistration>()
  private val parentCmdListeners = ConcurrentHashMap<String, ListenerRegistration>()
  private val parentLocListeners = ConcurrentHashMap<String, ListenerRegistration>()
  private val processedCommandIds = ConcurrentHashMap.newKeySet<String>()
  private val lastParentA11yAlertByChild = ConcurrentHashMap<Long, Long>()
  private val firstA11yOffSeenByChild = ConcurrentHashMap<Long, Long>()
  private val lastCommandWriteTs = ConcurrentHashMap<String, Long>()
  private val lastLoggedXiaomiErrorFingerprintByChild = ConcurrentHashMap<Long, String>()
  private val lastLoggedParentCmdStatusByChild = ConcurrentHashMap<Long, String>()
  private val lastLoggedPresenceTsByChild = ConcurrentHashMap<Long, Long>()
  private val lastPinCloudSyncByCode = ConcurrentHashMap<String, Long>()
  private val lastLoggedPresenceWasStaleByChild = ConcurrentHashMap<Long, Boolean>()

  /**
   * Pro 24: Жёсткий барьер Direct Boot — открывать Firebase Firestore (SQLite-кэш SDK)
   * разрешено ТОЛЬКО после разблокировки хранилища пользователя (`isUserUnlocked == true`).
   */
  internal fun canOpenFirestoreInCurrentStorageState(isUserUnlocked: Boolean): Boolean = isUserUnlocked

  /**
   * Pro 24: Определяет, нужно ли записать `FIREBASE_СТАТУС_РЕБЁНКА` немедленно (в обход 60с лимита) —
   * например, при явном запросе с сервера или при восстановлении пульса из устаревшего в свежий.
   */
  internal fun shouldLogPresenceImmediatelyOnParent(
    forceLogPresence: Boolean,
    prevWasStale: Boolean,
    isStaleNow: Boolean
  ): Boolean = forceLogPresence || (prevWasStale && !isStaleNow)

  internal data class QueuedCommandCandidate(
    val id: String,
    val command: String,
    val createdClientMs: Long
  )

  private fun exclusiveToggleGroupForCommand(command: String): String? = when (command.trim().uppercase()) {
    "NET_ALL", "NET_WIFI_ONLY" -> "NET_MODE"
    "LOCK", "UNLOCK" -> "DEVICE_LOCK"
    "STUDY_ON", "STUDY_OFF" -> "STUDY_MODE"
    "GPS_TRACKING_ON", "GPS_TRACKING_OFF" -> "GPS_TRACKING"
    "NETWORK_LOC_ON", "NETWORK_LOC_OFF" -> "NETWORK_LOC"
    else -> null
  }

  /**
   * Pro 24: Сортирует PENDING-команды по времени создания (createdClientMs ASC) и схлопывает
   * взаимоисключающие переключатели (NET_ALL/NET_WIFI_ONLY, LOCK/UNLOCK и т.д.), оставляя
   * к исполнению только самую свежую команду каждой группы.
   * Возвращает Pair(упорядоченный список ID всех документов, множество перекрытых ID без исполнения).
   */
  internal fun resolveOrderedPendingCommands(
    items: List<QueuedCommandCandidate>
  ): Pair<List<String>, Set<String>> {
    if (items.isEmpty()) return emptyList<String>() to emptySet()
    val sorted = items.sortedWith(compareBy<QueuedCommandCandidate> { it.createdClientMs }.thenBy { it.id })
    val newestIdByGroup = HashMap<String, String>()
    for (item in sorted) {
      val group = exclusiveToggleGroupForCommand(item.command) ?: continue
      newestIdByGroup[group] = item.id
    }
    val superseded = HashSet<String>()
    for (item in sorted) {
      val group = exclusiveToggleGroupForCommand(item.command) ?: continue
      if (newestIdByGroup[group] != item.id) {
        superseded.add(item.id)
      }
    }
    return sorted.map { it.id } to superseded
  }

  /**
   * Pro 23: Чистый форматтер сводки облачного пульса ребёнка для журнала диагностики родителя.
   */
  internal fun formatParentCloudPresenceLogSummary(
    childId: Long,
    snap: XiaomiDiagnosticsHelper.DeviceHealthSnapshot,
    activeBroker: String,
    activeLanIp: String,
    nowMs: Long = System.currentTimeMillis()
  ): String {
    val ageSec = if (snap.lastSeenServerMs > 0L) ((nowMs - snap.lastSeenServerMs) / 1000L).coerceAtLeast(0L) else -1L
    val ageStr = when {
      ageSec < 0L -> "неизвестно"
      ageSec >= 120L -> "${ageSec / 60L}м ${ageSec % 60L}с назад"
      else -> "${ageSec}с назад"
    }
    val screenStr = if (snap.screenOn) "ВКЛ" else "ВЫКЛ"
    val battStr = if (snap.batteryPct in 1..100) "${snap.batteryPct}%" else "?"
    val brokerStr = activeBroker.ifBlank { "нет" }
    val lanStr = activeLanIp.ifBlank { "нет" }
    val srcStr = snap.pulseSource.ifBlank { "FIREBASE" }
    return "Ребёнок #$childId в Firebase: пульс=$ageStr | сост=${snap.deviceState} (экран=$screenStr) | сеть=${snap.networkType} | батарея=$battStr | брокер=$brokerStr | LAN=$lanStr | источник=$srcStr | exit=${snap.lastExitReasonCode}"
  }

  /**
   * Pro 19: Анти-дребезг предупреждения «Спец. возможности отключены» на стороне родителя.
   * При холодном запуске/переподключении ребёнка (CHILD_ACTIVITY_LAUNCH / POST_UPDATE / JOB_PERIODIC)
   * единичный переходный пакет с a11yEnabled=false не должен мгновенно пугать родителя красной тревогой —
   * ждём подтверждения устойчивости (>= 25 с), прежде чем показывать тревогу.
   */
  internal fun shouldRaiseParentA11yDisabledAlert(
    a11yEnabled: Boolean,
    pulseSource: String,
    firstOffSeenAtMs: Long,
    nowMs: Long,
    confirmWindowMs: Long = 25_000L
  ): Boolean {
    if (a11yEnabled) return false
    if (firstOffSeenAtMs <= 0L) return false
    val elapsedOffMs = (nowMs - firstOffSeenAtMs).coerceAtLeast(0L)
    if (elapsedOffMs >= confirmWindowMs) return true
    val srcUpper = pulseSource.trim().uppercase()
    val isTransientStartupSource = srcUpper.contains("LAUNCH") ||
      srcUpper.contains("POST_UPDATE") ||
      srcUpper.contains("BOOT") ||
      srcUpper.contains("JOB_") ||
      srcUpper.contains("WAKE")
    return !isTransientStartupSource && elapsedOffMs >= 10_000L
  }

  private val _cloudConnectedFlow = MutableStateFlow(false)
  val cloudConnectedFlow: StateFlow<Boolean> = _cloudConnectedFlow.asStateFlow()

  private val _cloudDiagnosticStatusFlow = MutableStateFlow("инициализация")
  val cloudDiagnosticStatusFlow: StateFlow<String> = _cloudDiagnosticStatusFlow.asStateFlow()

  internal fun shouldMarkCloudConnectedAfterProbe(
    timedOut: Boolean,
    errorMessage: String?
  ): Pair<Boolean, String> {
    if (timedOut) return false to "таймаут 6с"
    if (errorMessage.isNullOrBlank()) return true to "OK"
    val msg = errorMessage.trim()
    return when {
      msg.contains("PERMISSION_DENIED", ignoreCase = true) -> false to "нет прав (PERMISSION_DENIED)"
      msg.contains("NOT_FOUND", ignoreCase = true) -> true to "OK"
      msg.contains("offline", ignoreCase = true) || msg.contains("UNAVAILABLE", ignoreCase = true) ->
        false to "офлайн/сеть недоступна"
      else -> false to msg.take(48)
    }
  }

  private val _xiaomiHealthByChildFlow = MutableStateFlow<Map<Long, XiaomiDiagnosticsHelper.DeviceHealthSnapshot>>(emptyMap())
  val xiaomiHealthByChildFlow: StateFlow<Map<Long, XiaomiDiagnosticsHelper.DeviceHealthSnapshot>> =
    _xiaomiHealthByChildFlow.asStateFlow()

  private val _queuedCommandByChildFlow = MutableStateFlow<Map<Long, QueuedCommandUiState>>(emptyMap())
  val queuedCommandByChildFlow: StateFlow<Map<Long, QueuedCommandUiState>> =
    _queuedCommandByChildFlow.asStateFlow()

  private val _brokerRendezvousByChildFlow = MutableStateFlow<Map<Long, CloudBrokerRendezvous>>(emptyMap())
  val brokerRendezvousByChildFlow: StateFlow<Map<Long, CloudBrokerRendezvous>> =
    _brokerRendezvousByChildFlow.asStateFlow()

  // Единственное исключение для облачной очереди — частые внутренние heartbeat-сигналы карты/сессии,
  // чтобы не расходовать суточную квоту Firestore вхолостую. Все 100% реальных команд и пробуждений идут через Firebase!
  private val SKIP_QUEUE_NOISE_COMMANDS = setOf(
    "PARENT_ONLINE_HEARTBEAT",
    "MAP_VIEWING"
  )

  private val POLICY_24H_TTL_COMMANDS = setOf(
    "APP_UPDATE", "UPDATE_APP", "LOCK", "UNLOCK", "BLOCK_APP", "UNBLOCK_APP", "LIMIT_APP", "SET_APP_LIMIT", "SET_LIMIT",
    "SET_MASTER_PIN", "TEMP_ALLOW_APP", "GRANT_TEMP_APP_ALLOW",
    "STUDY_ON", "STUDY_OFF", "NET_ALL", "NET_WIFI_ONLY", "GPS_TRACKING_ON", "GPS_TRACKING_OFF",
    "NETWORK_LOC_ON", "NETWORK_LOC_OFF",
    "TOGGLE_SYSTEM_LOCATION", "PROTECT_SETTINGS_ON", "PROTECT_SETTINGS_OFF",
    "ALLOW_PIN_UNLOCK_ON", "ALLOW_PIN_UNLOCK_OFF",
    "A11Y_TAMPER_SHIELD_ON", "A11Y_TAMPER_SHIELD_OFF",
    "CLEAR_DEBUG_LOGS", "SET_REMOTE_LOGGING"
  )

  internal fun resolveCommandMaxAgeMs(command: String): Long {
    val cmd = command.trim().uppercase()
    return when {
      cmd == "APP_UPDATE" || cmd == "UPDATE_APP" -> 7L * 24L * 3600_000L
      cmd in POLICY_24H_TTL_COMMANDS -> 24L * 3600_000L
      cmd in setOf("REQUEST_OFFLINE_SYNC", "REQUEST_APPS", "REQUEST_DEBUG_LOGS") -> 30L * 60_000L
      else -> 3L * 60_000L
    }
  }

  @Volatile private var consecutivePulseFailures: Int = 0
  @Volatile private var lastNetworkChannelResetMs: Long = 0L
  private val networkResetInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

  /**
   * Pro 28 (Bug #2): Проверяем, является ли исключение отменой корутины (НЕ сетевым сбоем).
   */
  internal fun isPulseCancellationError(error: Throwable): Boolean {
    return error is CancellationException ||
      error.cause is CancellationException ||
      shouldIgnoreFirestoreLogError(error)
  }

  internal fun shouldResetFirestoreNetworkChannel(
    networkSwitched: Boolean,
    consecutiveFailures: Int,
    nowMs: Long,
    lastResetMs: Long,
    cooldownMs: Long = 25_000L,
    lastConfirmedPulseMs: Long = 0L,
    recentHealthyWindowMs: Long = 30_000L
  ): Boolean {
    if (!networkSwitched && consecutiveFailures < 2) return false
    if (lastResetMs > 0L && (nowMs - lastResetMs) < cooldownMs) return false
    // Pro 28 (Bug #2): Не сносим живой gRPC-канал на ложных сбоях, если свежий пульс прошёл < 30с назад
    if (!networkSwitched && lastConfirmedPulseMs > 0L && (nowMs - lastConfirmedPulseMs) in 0L until recentHealthyWindowMs) {
      return false
    }
    return true
  }

  internal fun computePulseTimeoutBudgetMs(fastWatchdogMode: Boolean): Pair<Long, Long> {
    // Pair(drainTimeoutMs, writeTimeoutMs)
    return if (fastWatchdogMode) 2_500L to 4_500L else 4_000L to 6_000L
  }

  private val VALID_LOCATION_SOURCES = setOf("GPS", "NETWORK", "CELL", "PASSIVE", "FUSED")

  fun normalizePairingCode(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    val cleaned = raw.trim().uppercase().replace(Regex("[^A-Z0-9]"), "")
    return if (cleaned.length in 6..32) cleaned else ""
  }

  fun isLastCloudPulseFresh(maxAgeMs: Long = 3L * 60L * 1000L): Boolean {
    val ts = lastConfirmedCloudPulseMs
    return ts > 0L && (System.currentTimeMillis() - ts) <= maxAgeMs
  }

  fun getLastConfirmedCloudPulseMs(): Long = lastConfirmedCloudPulseMs

  fun getHealthForChild(childId: Long): XiaomiDiagnosticsHelper.DeviceHealthSnapshot? {
    return _xiaomiHealthByChildFlow.value[childId]
  }

  fun getBrokerRendezvousForChild(childId: Long): CloudBrokerRendezvous? {
    return _brokerRendezvousByChildFlow.value[childId]
  }

  private fun initializeFirebaseAppWithFallback(appCtx: Context): Pair<FirebaseApp?, String> {
    FirebaseApp.getApps(appCtx).firstOrNull()?.let { return it to "existing" }
    val autoInit = try {
      FirebaseApp.initializeApp(appCtx)
    } catch (_: Exception) {
      null
    }
    if (autoInit != null) {
      return autoInit to "google-services"
    }
    // Pro 20: Резервная инициализация публичного клиента Firebase из XML-ресурсов приложения
    // (страхует APK, если при сборке не подтянулся google-services.json).
    return try {
      val projectId = appCtx.getString(R.string.firebase_project_id).trim()
      val appId = appCtx.getString(R.string.firebase_application_id).trim()
      val apiKey = appCtx.getString(R.string.firebase_api_key).trim()
      val senderId = appCtx.getString(R.string.firebase_gcm_sender_id).trim()
      val bucket = appCtx.getString(R.string.firebase_storage_bucket).trim()
      if (projectId.isBlank() || appId.isBlank() || apiKey.isBlank()) {
        null to "отсутствует конфиг Firebase"
      } else {
        val opts = FirebaseOptions.Builder()
          .setProjectId(projectId)
          .setApplicationId(appId)
          .setApiKey(apiKey)
          .apply {
            if (senderId.isNotBlank()) setGcmSenderId(senderId)
            if (bucket.isNotBlank()) setStorageBucket(bucket)
          }
          .build()
        val fallbackApp = FirebaseApp.initializeApp(appCtx, opts)
        if (fallbackApp != null) {
          DeviceControlDebugger.logEvent(
            action = "FIREBASE_ИНИТ",
            details = "Firebase запущен через встроенный резервный конфиг ($projectId)",
            status = "SUCCESS",
            source = "FIREBASE"
          )
          fallbackApp to "xml-fallback"
        } else {
          null to "initializeApp вернул null"
        }
      }
    } catch (e: Exception) {
      null to "ошибка init: ${e.message?.take(48) ?: "unknown"}"
    }
  }

  internal fun computeFirestoreCacheSizeBytes(isChild: Boolean): Long {
    // Pro 47: Уменьшаем кэш Firestore с дефолтных 100 МБ до 10 МБ на телефоне ребёнка
    // (снижает native SQLite mmap / RSS, чтобы lmkd не выгружал KidsGuard во время тяжёлых игр!).
    return if (isChild) 10L * 1024L * 1024L else 40L * 1024L * 1024L
  }

  private fun getDb(context: Context): FirebaseFirestore? {
    val appCtx = context.applicationContext
    // Pro 24: В режиме Direct Boot (до ввода ПИН-кода после перезагрузки) CE-хранилище заблокировано —
    // не открываем Firebase Firestore SDK, иначе его внутренний SQLite-кэш роняет процесс (SQLITE_CANTOPEN code 14)!
    val unlocked = com.example.util.DeviceSecurityPermissionHelper.isUserUnlockedNow(appCtx)
    if (!canOpenFirestoreInCurrentStorageState(unlocked)) {
      _cloudDiagnosticStatusFlow.value = "ожидание разблокировки"
      return null
    }
    firestoreInstance?.let { cached ->
      if (!connectionVerified) {
        verifyOrRetryConnection(appCtx, force = false)
      }
      return cached
    }
    return synchronized(this) {
      firestoreInstance?.let { return@synchronized it }
      try {
        val (app, initSource) = initializeFirebaseAppWithFallback(appCtx)
        if (app == null) {
          _cloudDiagnosticStatusFlow.value = initSource
          Log.w(TAG, "FirebaseApp could not be initialized ($initSource)")
          DeviceControlDebugger.logEvent(
            action = "FIREBASE_ОШИБКА",
            details = "Firebase не инициализирован: $initSource",
            status = "WARN",
            source = "FIREBASE"
          )
          return@synchronized null
        }
        val dbId = try {
          appCtx.getString(R.string.firestore_database_id).trim()
        } catch (_: Exception) {
          ""
        }
        val db = if (dbId.isNotBlank() && dbId != "(default)") {
          FirebaseFirestore.getInstance(app, dbId)
        } else {
          FirebaseFirestore.getInstance(app)
        }
        try {
          val bootCfg = BootPrefs.load(appCtx)
          val isChild = bootCfg.permanentHardwareRole == "CHILD" || bootCfg.role == "CHILD" || DirectP2pSocketEngine.currentRole == "CHILD"
          val cacheSizeBytes = computeFirestoreCacheSizeBytes(isChild)
          val compactSettings = com.google.firebase.firestore.FirebaseFirestoreSettings.Builder()
            .setLocalCacheSettings(
              com.google.firebase.firestore.PersistentCacheSettings.newBuilder()
                .setSizeBytes(cacheSizeBytes)
                .build()
            )
            .build()
          db.firestoreSettings = compactSettings
        } catch (_: Exception) {}
        firestoreInstance = db
        _cloudDiagnosticStatusFlow.value = "подключение ($initSource)..."
        verifyOrRetryConnection(appCtx, force = true)
        db
      } catch (e: Exception) {
        _cloudDiagnosticStatusFlow.value = e.message?.take(48) ?: "ошибка БД"
        logStructuredFirestoreError(e, OperationType.GET, "init")
        null
      }
    }
  }

  private fun triggerPostConnectChildPulseRetry(appCtx: Context) {
    val bootCfg = try { BootPrefs.load(appCtx) } catch (_: Exception) { return }
    val isChild = bootCfg.role == "CHILD" || bootCfg.permanentHardwareRole == "CHILD" || DirectP2pSocketEngine.currentRole == "CHILD"
    if (!isChild) return
    val cid = bootCfg.childId.takeIf { it > 0L } ?: 1L
    val code = bootCfg.pairingCode.trim()
    if (code.length < 6) return
    bridgeScope.launch {
      try {
        DirectP2pSocketEngine.ensureChildLanServerRunning()
        if (!isLastCloudPulseFresh(maxAgeMs = 60_000L) && DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
          publishConfirmedChildPulse(
            context = appCtx,
            childId = cid,
            rawPairingCode = code,
            pulseSource = "FIREBASE_CONNECTED_RETRY"
          )
        }
      } catch (_: Exception) {}
    }
  }

  fun verifyOrRetryConnection(context: Context, force: Boolean = false) {
    val now = System.currentTimeMillis()
    if (!force && connectionVerified) return
    if (!force && (now - lastConnectionProbeMs) < 15_000L) return
    lastConnectionProbeMs = now
    val appCtx = context.applicationContext
    val db = firestoreInstance ?: getDb(appCtx) ?: return
    bridgeScope.launch {
      testConnection(appCtx, db)
    }
  }

  /**
   * Pro 26: Принудительно пересоздаёт gRPC-канал Firestore SDK (disableNetwork -> enableNetwork),
   * если смартфон сменил Wi-Fi роутер или подряд не прошли пульсы из-за зависшего сокета.
   */
  suspend fun resetNetworkChannelIfNeeded(
    context: Context,
    reason: String,
    force: Boolean = false
  ): Boolean {
    val appCtx = context.applicationContext
    val now = System.currentTimeMillis()
    // Pro 29: Никогда не сносим gRPC-канал прямо во время активного исходящего пульса
    // или на самом первом холодном старте (пока ещё не было ни одного сбоя!) — иначе net_avail убивает JOB_NET_WAKE!
    if (pulseInFlight.get()) return false
    if (firestoreInstance == null) return false
    if (!force && !shouldResetFirestoreNetworkChannel(
        networkSwitched = false,
        consecutiveFailures = consecutivePulseFailures,
        nowMs = now,
        lastResetMs = lastNetworkChannelResetMs,
        lastConfirmedPulseMs = lastConfirmedCloudPulseMs
      )
    ) {
      return false
    }
    if (!networkResetInFlight.compareAndSet(false, true)) return false
    return try {
      val db = firestoreInstance ?: return false
      lastNetworkChannelResetMs = System.currentTimeMillis()
      connectionVerified = false
      _cloudDiagnosticStatusFlow.value = "сброс gRPC ($reason)..."
      withTimeoutOrNull(2_000L) { db.disableNetwork().awaitResult() }
      kotlinx.coroutines.delay(150L)
      withTimeoutOrNull(2_000L) { db.enableNetwork().awaitResult() }
      val role = if (DirectP2pSocketEngine.currentRole == "CHILD") "CHILD" else "PARENT"
      DeviceControlDebugger.logEventImmediate(
        action = "FIREBASE_СБРОС_КАНАЛА",
        details = "Пересоздан gRPC-канал Firebase Firestore [$reason] (сбоев подряд=$consecutivePulseFailures)",
        status = "INFO",
        source = role
      )
      true
    } catch (ce: CancellationException) {
      throw ce
    } catch (e: Exception) {
      Log.w(TAG, "resetNetworkChannelIfNeeded($reason) error: ${e.message}")
      false
    } finally {
      networkResetInFlight.set(false)
    }
  }

  /**
   * Pro 26 / Pro 29: Единая точка восстановления Firebase при смене Wi-Fi/сети или возврате из офлайна.
   */
  fun onNetworkChangedForRecovery(
    context: Context,
    networkSwitched: Boolean,
    childId: Long,
    rawPairingCode: String,
    reason: String
  ) {
    val appCtx = context.applicationContext
    bridgeScope.launch {
      try {
        val now = System.currentTimeMillis()
        // На холодном старте (firestoreInstance == null) не сносим только что созданный канал
        val hadEstablishedChannel = firestoreInstance != null && (lastConfirmedCloudPulseMs > 0L || consecutivePulseFailures > 0)
        if (hadEstablishedChannel && !pulseInFlight.get() && shouldResetFirestoreNetworkChannel(
            networkSwitched = networkSwitched,
            consecutiveFailures = consecutivePulseFailures,
            nowMs = now,
            lastResetMs = lastNetworkChannelResetMs,
            lastConfirmedPulseMs = lastConfirmedCloudPulseMs
          )
        ) {
          resetNetworkChannelIfNeeded(appCtx, reason, force = true)
        }
        verifyOrRetryConnection(appCtx, force = networkSwitched)
        val normCode = normalizePairingCode(rawPairingCode.ifBlank { BootPrefs.getPairingCode(appCtx) })
        if (childId > 0L && normCode.isNotBlank() && DirectP2pSocketEngine.currentRole == "CHILD") {
          startChildCommandListener(appCtx, childId, normCode, forceRestart = networkSwitched && hadEstablishedChannel)
          if (DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
            publishConfirmedChildPulse(
              context = appCtx,
              childId = childId,
              rawPairingCode = normCode,
              pulseSource = reason
            )
          }
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        Log.w(TAG, "onNetworkChangedForRecovery($reason) error: ${e.message}")
      }
    }
  }

  private suspend fun testConnection(context: Context, db: FirebaseFirestore) {
    try {
      val result = withTimeoutOrNull(6_000L) {
        db.collection("test").document("connection").get(Source.SERVER).awaitResult()
        true
      }
      val (ok, label) = shouldMarkCloudConnectedAfterProbe(timedOut = (result == null), errorMessage = null)
      _cloudDiagnosticStatusFlow.value = label
      if (ok) {
        val wasVerified = connectionVerified
        connectionVerified = true
        _cloudConnectedFlow.value = true
        Log.i(TAG, "Firebase Firestore server connection verified")
        if (!wasVerified) {
          DeviceControlDebugger.logEvent(
            action = "FIREBASE_ПОДКЛЮЧЕН",
            details = "Подтверждена связь с облачным сервером Firebase Firestore",
            status = "SUCCESS",
            source = "FIREBASE"
          )
          triggerPostConnectChildPulseRetry(context.applicationContext)
        }
      } else {
        Log.w(TAG, "Firestore connection probe failed: $label")
      }
    } catch (ce: CancellationException) {
      throw ce
    } catch (e: Exception) {
      val msg = e.message.orEmpty()
      val (ok, label) = shouldMarkCloudConnectedAfterProbe(timedOut = false, errorMessage = msg)
      _cloudDiagnosticStatusFlow.value = label
      if (ok) {
        val wasVerified = connectionVerified
        connectionVerified = true
        _cloudConnectedFlow.value = true
        if (!wasVerified) {
          DeviceControlDebugger.logEvent(
            action = "FIREBASE_ПОДКЛЮЧЕН",
            details = "Связь с сервером Firebase Firestore активна",
            status = "SUCCESS",
            source = "FIREBASE"
          )
          triggerPostConnectChildPulseRetry(context.applicationContext)
        }
      } else {
        Log.w(TAG, "Firestore connection probe: $label ($msg)")
        if (msg.contains("PERMISSION_DENIED", ignoreCase = true) || !msg.contains("offline", ignoreCase = true)) {
          logStructuredFirestoreError(e, OperationType.GET, "test/connection")
        }
      }
    }
  }

  internal fun shouldIgnoreFirestoreLogError(error: Throwable): Boolean {
    if (error is kotlinx.coroutines.CancellationException) return true
    if (error.cause is kotlinx.coroutines.CancellationException) return true
    val msg = error.message.orEmpty()
    return msg.contains("StandaloneCoroutine was cancelled", ignoreCase = true) ||
      msg.contains("Job was cancelled", ignoreCase = true)
  }

  internal fun buildSafeLocationDocId(recordedAtMs: Long, lat: Double, lng: Double): String {
    val latE5 = kotlin.math.round(lat * 100_000.0).toLong()
    val lngE5 = kotlin.math.round(lng * 100_000.0).toLong()
    val hash = java.lang.Long.toHexString((latE5 * 31L + lngE5) and 0xFFFFFFL)
    return "loc_${recordedAtMs.coerceAtLeast(1L)}_$hash"
  }

  private fun logStructuredFirestoreError(error: Throwable, operationType: OperationType, path: String?) {
    if (shouldIgnoreFirestoreLogError(error)) return
    val json = JSONObject().apply {
      put("error", error.message ?: error.toString())
      put("operationType", operationType.wire)
      put("path", path ?: "")
    }.toString()
    Log.e(TAG, "Firestore Error: $json")
    try {
      DeviceControlDebugger.logEvent(
        action = "FIREBASE_ОШИБКА",
        details = json.take(240),
        status = "WARN",
        source = "FIREBASE"
      )
    } catch (_: Exception) {}
  }

  private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result ->
      if (cont.isActive) cont.resume(result)
    }
    addOnFailureListener { exc ->
      if (cont.isActive) cont.resumeWithException(exc)
    }
  }

  // ==================== FIRESTORE REST v1 HTTPS FALLBACK (Pro 29) ====================

  private data class RestConfig(
    val projectId: String,
    val databaseId: String,
    val apiKey: String
  )

  private fun resolveRestConfig(appCtx: Context): RestConfig? {
    return try {
      val projectId = appCtx.getString(R.string.firebase_project_id).trim()
      val dbId = appCtx.getString(R.string.firestore_database_id).trim().ifBlank { "(default)" }
      val apiKey = appCtx.getString(R.string.firebase_api_key).trim()
      if (projectId.isBlank() || apiKey.isBlank()) null else RestConfig(projectId, dbId, apiKey)
    } catch (_: Exception) {
      null
    }
  }

  internal fun shouldSkipDuplicateChildCloudPulse(
    pulseSource: String,
    nowMs: Long,
    lastConfirmedMs: Long,
    minWindowMs: Long = 3_500L
  ): Boolean {
    if (lastConfirmedMs <= 0L) return false
    val elapsed = nowMs - lastConfirmedMs
    if (elapsed !in 0L until minWindowMs) return false
    val upper = pulseSource.trim().uppercase()
    val isPriorityMutation = upper.contains("LOCK") ||
      upper.contains("POST_UPDATE") ||
      upper.contains("LOC_FIX") ||
      upper.contains("LOCATION_SYNC") ||
      upper.contains("POWER_SAVE") ||
      upper.contains("WAKE_BROKER") ||
      upper.contains("BROKER_CONNECTED")
    return !isPriorityMutation
  }

  internal fun buildFirestoreRestFieldValue(value: Any?): JSONObject? {
    return when (value) {
      null, is FieldValue -> null
      is Boolean -> JSONObject().put("booleanValue", value)
      is Int -> JSONObject().put("integerValue", value.toString())
      is Long -> JSONObject().put("integerValue", value.toString())
      is Double -> if (value.isFinite()) JSONObject().put("doubleValue", value) else null
      is Float -> if (value.isFinite()) JSONObject().put("doubleValue", value.toDouble()) else null
      is String -> JSONObject().put("stringValue", value)
      else -> JSONObject().put("stringValue", value.toString())
    }
  }

  internal fun buildFirestoreRestCommitPayload(
    projectId: String,
    databaseId: String,
    docPath: String,
    fields: Map<String, Any>,
    serverTimestampField: String? = null
  ): JSONObject {
    val cleanDb = databaseId.ifBlank { "(default)" }
    val cleanPath = docPath.trimStart('/')
    val fieldsJson = JSONObject()
    val maskPaths = org.json.JSONArray()
    for ((k, v) in fields) {
      if (k == serverTimestampField) continue
      val encoded = buildFirestoreRestFieldValue(v) ?: continue
      fieldsJson.put(k, encoded)
      maskPaths.put(k)
    }
    val writeObj = JSONObject().apply {
      put(
        "update",
        JSONObject().apply {
          put("name", "projects/$projectId/databases/$cleanDb/documents/$cleanPath")
          put("fields", fieldsJson)
        }
      )
      put("updateMask", JSONObject().put("fieldPaths", maskPaths))
      if (!serverTimestampField.isNullOrBlank()) {
        put(
          "updateTransforms",
          org.json.JSONArray().put(
            JSONObject().apply {
              put("fieldPath", serverTimestampField)
              put("setToServerValue", "REQUEST_TIME")
            }
          )
        )
      }
    }
    return JSONObject().put("writes", org.json.JSONArray().put(writeObj))
  }

  internal fun decodeFirestoreRestDocumentFields(fieldsObj: JSONObject?): Map<String, Any> {
    if (fieldsObj == null) return emptyMap()
    val out = HashMap<String, Any>()
    val keys = fieldsObj.keys()
    while (keys.hasNext()) {
      val k = keys.next()
      val v = fieldsObj.optJSONObject(k) ?: continue
      when {
        v.has("stringValue") -> out[k] = v.optString("stringValue", "")
        v.has("booleanValue") -> out[k] = v.optBoolean("booleanValue", false)
        v.has("integerValue") -> {
          val parsed = v.optString("integerValue", "0").toLongOrNull() ?: v.optLong("integerValue", 0L)
          out[k] = parsed
        }
        v.has("doubleValue") -> out[k] = v.optDouble("doubleValue", 0.0)
      }
    }
    return out
  }

  internal fun buildFirestoreRestBatchCommitPayload(
    projectId: String,
    databaseId: String,
    writesSpec: List<Triple<String, Map<String, Any>, String?>>
  ): JSONObject {
    val cleanDb = databaseId.ifBlank { "(default)" }
    val writesArr = org.json.JSONArray()
    for ((docPath, fields, serverTsField) in writesSpec) {
      val cleanPath = docPath.trimStart('/')
      val fieldsJson = JSONObject()
      for ((k, v) in fields) {
        if (k == serverTsField) continue
        val encoded = buildFirestoreRestFieldValue(v) ?: continue
        fieldsJson.put(k, encoded)
      }
      val writeObj = JSONObject().apply {
        put(
          "update",
          JSONObject().apply {
            put("name", "projects/$projectId/databases/$cleanDb/documents/$cleanPath")
            put("fields", fieldsJson)
          }
        )
        if (!serverTsField.isNullOrBlank()) {
          put(
            "updateTransforms",
            org.json.JSONArray().put(
              JSONObject().apply {
                put("fieldPath", serverTsField)
                put("setToServerValue", "REQUEST_TIME")
              }
            )
          )
        }
      }
      writesArr.put(writeObj)
    }
    return JSONObject().put("writes", writesArr)
  }

  private suspend fun executeFirestoreRestBatchCommit(
    appCtx: Context,
    writesSpec: List<Triple<String, Map<String, Any>, String?>>,
    timeoutMs: Int = 5_000
  ): Boolean {
    if (writesSpec.isEmpty()) return true
    val cfg = resolveRestConfig(appCtx) ?: return false
    return kotlinx.coroutines.withContext(bridgeIoDispatcher) {
      var conn: java.net.HttpURLConnection? = null
      try {
        val bodyStr = buildFirestoreRestBatchCommitPayload(
          projectId = cfg.projectId,
          databaseId = cfg.databaseId,
          writesSpec = writesSpec
        ).toString()
        val encDb = java.net.URLEncoder.encode(cfg.databaseId, "UTF-8")
        val encKey = java.net.URLEncoder.encode(cfg.apiKey, "UTF-8")
        val urlStr = "https://firestore.googleapis.com/v1/projects/${cfg.projectId}/databases/$encDb/documents:commit?key=$encKey"
        conn = (java.net.URL(urlStr).openConnection() as java.net.HttpURLConnection).apply {
          requestMethod = "POST"
          connectTimeout = timeoutMs.coerceIn(2_000, 7_000)
          readTimeout = timeoutMs.coerceIn(2_000, 7_000)
          doOutput = true
          useCaches = false
          setRequestProperty("Content-Type", "application/json; charset=utf-8")
          setRequestProperty("Accept", "application/json")
        }
        val bytes = bodyStr.toByteArray(Charsets.UTF_8)
        conn.setFixedLengthStreamingMode(bytes.size)
        conn.outputStream.use { it.write(bytes) }
        val code = conn.responseCode
        if (code in 200..299) {
          try { conn.inputStream?.close() } catch (_: Exception) {}
          true
        } else {
          Log.w(TAG, "Firestore REST batch commit HTTP $code (writes=${writesSpec.size})")
          false
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        Log.w(TAG, "Firestore REST batch commit error: ${e.message}")
        false
      } finally {
        try { conn?.disconnect() } catch (_: Exception) {}
      }
    }
  }

  private suspend fun executeFirestoreRestCommit(
    appCtx: Context,
    docPath: String,
    fields: Map<String, Any>,
    serverTimestampField: String? = null,
    timeoutMs: Int = 4_500
  ): Pair<Boolean, String> {
    val cfg = resolveRestConfig(appCtx) ?: return false to "no_rest_cfg"
    return kotlinx.coroutines.withContext(bridgeIoDispatcher) {
      var conn: java.net.HttpURLConnection? = null
      try {
        val bodyStr = buildFirestoreRestCommitPayload(
          projectId = cfg.projectId,
          databaseId = cfg.databaseId,
          docPath = docPath,
          fields = fields,
          serverTimestampField = serverTimestampField
        ).toString()
        val encDb = java.net.URLEncoder.encode(cfg.databaseId, "UTF-8")
        val encKey = java.net.URLEncoder.encode(cfg.apiKey, "UTF-8")
        val urlStr = "https://firestore.googleapis.com/v1/projects/${cfg.projectId}/databases/$encDb/documents:commit?key=$encKey"
        val url = java.net.URL(urlStr)
        conn = url.openConnection() as java.net.HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = timeoutMs.coerceIn(2_000, 6_000)
        conn.readTimeout = timeoutMs.coerceIn(2_000, 6_000)
        conn.doOutput = true
        conn.useCaches = false
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setRequestProperty("Accept", "application/json")
        val bytes = bodyStr.toByteArray(Charsets.UTF_8)
        conn.setFixedLengthStreamingMode(bytes.size)
        conn.outputStream.use { it.write(bytes) }
        val code = conn.responseCode
        if (code in 200..299) {
          try { conn.inputStream?.close() } catch (_: Exception) {}
          true to "REST_HTTP_$code"
        } else {
          val errTxt = try {
            conn.errorStream?.bufferedReader()?.readText()?.take(120).orEmpty()
          } catch (_: Exception) { "" }
          Log.w(TAG, "Firestore REST commit HTTP $code for $docPath: $errTxt")
          false to "REST_HTTP_$code"
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        Log.w(TAG, "Firestore REST commit error for $docPath: ${e.message}")
        false to "REST_${e.javaClass.simpleName}"
      } finally {
        try { conn?.disconnect() } catch (_: Exception) {}
      }
    }
  }

  private suspend fun drainPendingCommandsViaRestFallback(
    appCtx: Context,
    childId: Long,
    normCode: String,
    timeoutMs: Int = 4_000
  ): Int {
    val cfg = resolveRestConfig(appCtx) ?: return 0
    val docs = kotlinx.coroutines.withContext(bridgeIoDispatcher) {
      var conn: java.net.HttpURLConnection? = null
      try {
        val encDb = java.net.URLEncoder.encode(cfg.databaseId, "UTF-8")
        val encCode = java.net.URLEncoder.encode(normCode, "UTF-8")
        val encKey = java.net.URLEncoder.encode(cfg.apiKey, "UTF-8")
        val urlStr = "https://firestore.googleapis.com/v1/projects/${cfg.projectId}/databases/$encDb/documents/$COLLECTION_DEVICES/$encCode/$SUBCOL_COMMANDS?pageSize=$MAX_PENDING_COMMANDS_QUERY_LIMIT&orderBy=createdClientMs%20desc&key=$encKey"
        conn = (java.net.URL(urlStr).openConnection() as java.net.HttpURLConnection).apply {
          requestMethod = "GET"
          connectTimeout = timeoutMs.coerceIn(2_000, 6_000)
          readTimeout = timeoutMs.coerceIn(2_000, 6_000)
          useCaches = false
          setRequestProperty("Accept", "application/json")
        }
        val code = conn.responseCode
        if (code !in 200..299) return@withContext emptyMap<String, Map<String, Any>>()
        val body = conn.inputStream.bufferedReader().readText()
        val root = JSONObject(body)
        val arr = root.optJSONArray("documents") ?: return@withContext emptyMap<String, Map<String, Any>>()
        val out = LinkedHashMap<String, Map<String, Any>>()
        for (i in 0 until arr.length()) {
          val docObj = arr.optJSONObject(i) ?: continue
          val name = docObj.optString("name", "")
          val docId = name.substringAfterLast('/', "").trim()
          if (docId.isBlank()) continue
          val decoded = decodeFirestoreRestDocumentFields(docObj.optJSONObject("fields"))
          if ((decoded["status"] as? String).orEmpty() == "PENDING") {
            out[docId] = decoded
          }
        }
        out
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        Log.w(TAG, "Firestore REST command drain error: ${e.message}")
        emptyMap()
      } finally {
        try { conn?.disconnect() } catch (_: Exception) {}
      }
    }
    if (docs.isEmpty()) return 0
    val candidates = docs.map { (id, data) ->
      QueuedCommandCandidate(
        id = id,
        command = (data["command"] as? String).orEmpty(),
        createdClientMs = (data["createdClientMs"] as? Number)?.toLong() ?: 0L
      )
    }
    val (orderedIds, supersededIds) = resolveOrderedPendingCommands(candidates)
    var executed = 0
    for (docId in orderedIds) {
      val data = docs[docId] ?: continue
      if (handlePendingCommandDoc(
          context = appCtx,
          db = firestoreInstance,
          normCode = normCode,
          fallbackChildId = childId,
          cmdId = docId,
          data = data,
          superseded = docId in supersededIds,
          preferRestAck = true
        )
      ) {
        executed += 1
      }
    }
    return executed
  }

  // ==================== CHILD SIDE ====================

  /**
   * Выполняет ПОДТВЕРЖДЁННУЮ запись пульса ребёнка в Firebase Firestore с серверным временем,
   * текущим активным P2P/MQTT-брокером (Broker Rendezvous) и авторитетным состоянием блокировки,
   * а также сразу разбирает накопившиеся команды родителя из облачной очереди.
   * Pro 29: При таймауте/зависании gRPC (холодный старт, Xiaomi Power Save Mode / Doze)
   * мгновенно переключается на прямой HTTPS REST v1 `documents:commit` (< 500мс, 0 gRPC-потоков)!
   */
  suspend fun publishConfirmedChildPulse(
    context: Context,
    childId: Long,
    rawPairingCode: String,
    pulseSource: String = "WATCHDOG",
    activeAppOverride: String = "",
    standbyTextOverride: String = "",
    skipCommandDrain: Boolean = false,
    fastWatchdogMode: Boolean = false
  ): Boolean {
    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode.ifBlank { BootPrefs.getPairingCode(appCtx) })
    if (normCode.isBlank()) return false
    val unlocked = com.example.util.DeviceSecurityPermissionHelper.isUserUnlockedNow(appCtx)
    if (!canOpenFirestoreInCurrentStorageState(unlocked)) return false

    // Pro 29: Не дублируем 3 одновременных пульса в пределах 3.5с (JOB_NET_WAKE + FGS + CHILD_PONG)
    if (shouldSkipDuplicateChildCloudPulse(pulseSource, System.currentTimeMillis(), lastConfirmedCloudPulseMs)) {
      return true
    }

    val db = getDb(appCtx)
    val health = XiaomiDiagnosticsHelper.collect(appCtx)
    val (drainTimeoutMs, baseWriteTimeoutMs) = computePulseTimeoutBudgetMs(fastWatchdogMode)
    // В энергосбережении или Watchdog даём gRPC не более 3.2с, чтобы успеть сработать HTTPS REST-резерву!
    val grpcWriteTimeoutMs = if (fastWatchdogMode || health.powerSaveMode) {
      baseWriteTimeoutMs.coerceAtMost(3_200L)
    } else {
      baseWriteTimeoutMs.coerceAtMost(4_500L)
    }

    pulseInFlight.set(true)
    try {
      // Pro 19 / Pro 26 / Pro 46: В обычном режиме разбираем очередь команд ДО записи пульса (чтобы не перетереть LOCK).
      // При активном быстром HTTPS-контуре разбираем команды сразу через REST (0 gRPC-потоков и без 3.5с зависания).
      val preDrainFastRest = shouldPreferFastHttpsRestForPulse(
        nowMs = System.currentTimeMillis(),
        preferUntilMs = preferFastHttpsRestUntilMs,
        fastWatchdogMode = fastWatchdogMode,
        powerSaveMode = health.powerSaveMode
      )
      if (!skipCommandDrain && !fastWatchdogMode && !health.powerSaveMode) {
        if (preDrainFastRest) {
          drainPendingCommandsViaRestFallback(appCtx, childId, normCode, timeoutMs = 3_500)
        } else {
          drainPendingCommandsOnce(appCtx, childId, normCode, timeoutMs = drainTimeoutMs)
        }
      }

      val modelName = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}".trim().take(120)
      val appVer = BuildConfig.VERSION_NAME.take(64)
      val activeApp = activeAppOverride.ifBlank {
        if (!health.screenOn) {
          val battStr = if (health.batteryPct in 1..100) " • ${health.batteryPct}%" else ""
          if (health.isCharging) "🌙 Спящий режим (на зарядке$battStr)"
          else "🌙 Спящий режим (экран выключен$battStr)"
        } else {
          com.example.service.KidsGuardAccessibilityService.currentForegroundApp()
        }
      }.take(160)
      val standbyDesc = standbyTextOverride.ifBlank {
        if (!health.screenOn) {
          val battStr = if (health.batteryPct in 1..100) " • ${health.batteryPct}%" else ""
          if (health.isCharging) "🌙 Телефон не используется • Экран выключен (на зарядке$battStr)"
          else "🌙 Телефон не используется • Экран выключен$battStr"
        } else ""
      }.take(200)

      val nowClientMs = System.currentTimeMillis()
      val activeBroker = DirectP2pSocketEngine.getPrimaryActiveBrokerLabel().take(64)
      val activeLanIp = DirectP2pSocketEngine.getLocalIpv4Address().take(64)
      val activeLanPort = if (DirectP2pSocketEngine.isChildLanServerActive()) DirectP2pSocketEngine.TCP_PORT else 0
      val lockUpdatedAtMs = BootPrefs.getDeviceLockUpdatedAtMs(appCtx).coerceAtLeast(0L)
      val lockUpdatedByRole = BootPrefs.getDeviceLockUpdatedByRole(appCtx)
      val gpsEnabledNow = com.example.location.LiveLocationTracker.isGpsTrackingAllowed
      val netLocEnabledNow = com.example.location.LiveLocationTracker.isNetworkLocationAllowed
      val geoUpdatedAtMs = BootPrefs.getGeoConfigUpdatedAtMs(appCtx).coerceAtLeast(0L)
      val gpsDiagCodeNow = com.example.location.LiveLocationTracker.lastGpsDiagCode.take(48)
      val gpsDiagLabelNow = com.example.location.LiveLocationTracker.lastGpsDiagLabel.take(160)

      val roomChild = try {
        KidsGuardDatabase.getDatabase(appCtx).kidsGuardDao().getChildByIdOnce(childId)
      } catch (_: Exception) { null }
      val lastLat = roomChild?.lastLocationLat ?: 0.0
      val lastLng = roomChild?.lastLocationLng ?: 0.0
      val hasValidLastLoc = !(lastLat == 0.0 && lastLng == 0.0) &&
        lastLat in -90.0..90.0 && lastLng in -180.0..180.0 &&
        !com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(lastLat, lastLng)
      val lastAddr = roomChild?.lastLocationAddress.orEmpty().take(200)
      val lastLocTimeMs = roomChild?.lastLocationTime?.coerceAtLeast(0L) ?: 0L
      val lastLocSource = com.example.location.LiveLocationTracker.classifyLocationSource(
        com.example.location.LiveLocationTracker.lastFixProvider
      ).let { src -> if (src in VALID_LOCATION_SOURCES) src else "NETWORK" }

      val payload = hashMapOf<String, Any>(
        "pairingCode" to normCode,
        "childId" to childId.coerceAtLeast(1L),
        "deviceModel" to modelName,
        "appVersion" to appVer,
        "deviceState" to health.deviceState,
        "screenOn" to health.screenOn,
        "batteryPct" to health.batteryPct,
        "batteryUpdatedAtMs" to nowClientMs,
        "isCharging" to health.isCharging,
        "networkType" to health.networkType,
        "activeAppName" to activeApp,
        "standbyText" to standbyDesc,
        "gpsDiagCode" to gpsDiagCodeNow,
        "gpsDiagLabel" to gpsDiagLabelNow,
        "activeBroker" to activeBroker,
        "activeLanIp" to activeLanIp,
        "activeLanPort" to activeLanPort,
        "brokerUpdatedAtMs" to nowClientMs,
        "lastSeenClientMs" to nowClientMs,
        "lastSeenServerAt" to FieldValue.serverTimestamp(),
        "batteryOptIgnored" to health.batteryOptIgnored,
        "powerSaveMode" to health.powerSaveMode,
        "backgroundRestricted" to health.backgroundRestricted,
        "a11yEnabled" to health.a11yEnabled,
        "isXiaomi" to health.isXiaomi,
        "lastExitReasonCode" to health.lastExitReasonCode,
        "lastExitReasonText" to health.lastExitReasonText.take(240),
        "lastExitAtMs" to health.lastExitAtMs,
        "pulseSource" to pulseSource.take(48)
      )
      if (!fastWatchdogMode && !health.powerSaveMode && lockUpdatedAtMs > 0L) {
        payload["isDeviceLocked"] = BootPrefs.isDeviceLocked(appCtx)
        payload["lockUpdatedAtMs"] = lockUpdatedAtMs
        payload["lockUpdatedByRole"] = lockUpdatedByRole
      }
      if (!fastWatchdogMode && !health.powerSaveMode && geoUpdatedAtMs > 0L) {
        payload["gpsTrackingEnabled"] = gpsEnabledNow
        payload["networkLocationEnabled"] = netLocEnabledNow
        payload["geoConfigUpdatedAtMs"] = geoUpdatedAtMs
      }
      if (hasValidLastLoc) {
        payload["lastLat"] = lastLat
        payload["lastLng"] = lastLng
        if (lastAddr.isNotBlank()) payload["lastAddress"] = lastAddr
        payload["lastLocationAtMs"] = if (lastLocTimeMs > 0L) lastLocTimeMs else nowClientMs
        payload["lastLocationSource"] = lastLocSource
      }

      val path = "$COLLECTION_DEVICES/$normCode"
      var writeFailReason = ""
      var usedRestFallback = false
      var circuitBreakerActivatedThisPulse = false
      val preferFastRestNow = shouldPreferFastHttpsRestForPulse(
        nowMs = nowClientMs,
        preferUntilMs = preferFastHttpsRestUntilMs,
        fastWatchdogMode = fastWatchdogMode,
        powerSaveMode = health.powerSaveMode
      )
      var grpcTimedOut = false
      var writeOk = false

      // Pro 46: Если активен 5-минутный быстрый HTTPS-контур (после 2 подряд таймаутов gRPC)
      // или Power Save + fastWatchdogMode — пишем пульс сразу через HTTPS REST (<250мс, 0 gRPC-потоков)!
      if (preferFastRestNow) {
        val (restOk, restNote) = executeFirestoreRestCommit(
          appCtx = appCtx,
          docPath = path,
          fields = payload,
          serverTimestampField = "lastSeenServerAt",
          timeoutMs = if (fastWatchdogMode) 3_500 else 4_500
        )
        if (restOk) {
          writeOk = true
          usedRestFallback = true
          writeFailReason = "быстрый HTTPS-контур"
        } else {
          writeFailReason = "HTTPS-контур ($restNote)"
        }
      }

      if (!writeOk) {
        writeOk = if (db != null) {
          try {
            val res = withTimeoutOrNull(grpcWriteTimeoutMs) {
              db.collection(COLLECTION_DEVICES)
                .document(normCode)
                .set(payload, SetOptions.merge())
                .awaitResult()
              true
            }
            if (res != true) {
              grpcTimedOut = true
              writeFailReason = "gRPC таймаут ${grpcWriteTimeoutMs}мс"
            }
            res == true
          } catch (ce: CancellationException) {
            throw ce
          } catch (e: Exception) {
            if (isPulseCancellationError(e)) {
              throw CancellationException("Firestore pulse cancelled", e)
            }
            writeFailReason = "${e.javaClass.simpleName}: ${e.message?.take(80) ?: "error"}"
            logStructuredFirestoreError(e, OperationType.WRITE, path)
            false
          }
        } else {
          writeFailReason = "db=null"
          false
        }
      }

      // Pro 29 / Pro 46: Мгновенный HTTPS REST v1 резерв, если gRPC завис (холодный старт, Power Save Mode, Xiaomi Doze)
      if (!writeOk && !preferFastRestNow) {
        val (restOk, restNote) = executeFirestoreRestCommit(
          appCtx = appCtx,
          docPath = path,
          fields = payload,
          serverTimestampField = "lastSeenServerAt",
          timeoutMs = if (fastWatchdogMode) 3_500 else 4_500
        )
        if (restOk) {
          writeOk = true
          usedRestFallback = true
          if (grpcTimedOut) {
            consecutiveGrpcTimeouts += 1
            if (consecutiveGrpcTimeouts >= GRPC_TIMEOUT_CIRCUIT_THRESHOLD) {
              preferFastHttpsRestUntilMs = System.currentTimeMillis() + FAST_HTTPS_REST_CIRCUIT_WINDOW_MS
              circuitBreakerActivatedThisPulse = true
            }
          }
          Log.i(TAG, "Firestore REST fallback succeeded for $pulseSource after $writeFailReason (timeouts=$consecutiveGrpcTimeouts)")
        } else {
          writeFailReason = "$writeFailReason + $restNote"
        }
      } else if (writeOk && !usedRestFallback) {
        // gRPC ответил штатно — сбрасываем счётчик таймаутов и предохранитель
        consecutiveGrpcTimeouts = 0
        preferFastHttpsRestUntilMs = 0L
      }

      if (writeOk) {
        consecutivePulseFailures = 0
        lastConfirmedCloudPulseMs = System.currentTimeMillis()
        connectionVerified = true
        _cloudConnectedFlow.value = true
        _cloudDiagnosticStatusFlow.value = if (usedRestFallback) "OK (HTTPS)" else "OK"
        DirectP2pSocketEngine.markChildPongPublishedNow(lastConfirmedCloudPulseMs)

        if (usedRestFallback && !preferFastRestNow) {
          val cbNote = if (circuitBreakerActivatedThisPulse) " • включён быстрый HTTPS-контур на 5 мин" else ""
          DeviceControlDebugger.logEvent(
            action = "FIREBASE_HTTPS_РЕЗЕРВ",
            details = "Пульс ($pulseSource) доставлен через быстрый HTTPS REST после $writeFailReason (сеть=${health.networkType}, эконом=${health.powerSaveMode})$cbNote",
            status = "SUCCESS",
            source = "CHILD"
          )
        }

        val offlineGapMs = BootPrefs.consumeOfflineGapDurationMs(appCtx)
        if (offlineGapMs >= 120_000L) {
          val gapMin = (offlineGapMs / 60_000L).coerceAtLeast(1L)
          val resSummary = XiaomiDiagnosticsHelper.collectRuntimeResourceSummary()
          DeviceControlDebugger.logEventImmediate(
            action = "СВЯЗЬ_ВОССТАНОВЛЕНА_СВОДКА",
            details = "Выход из офлайна (~${gapMin} мин) [$pulseSource${if (usedRestFallback) "/HTTPS" else ""}] | IP=$activeLanIp | LAN=${activeLanPort > 0} | Брокер=$activeBroker | $resSummary | Посл.выход=${health.lastExitReasonCode}",
            status = "SUCCESS",
            source = "CHILD"
          )
        }

        if (!skipCommandDrain && (fastWatchdogMode || health.powerSaveMode || usedRestFallback)) {
          if (usedRestFallback) {
            drainPendingCommandsViaRestFallback(appCtx, childId, normCode, timeoutMs = 3_500)
          } else {
            drainPendingCommandsOnce(appCtx, childId, normCode, timeoutMs = drainTimeoutMs)
          }
        }

        if (db != null && health.lastExitAtMs > 0L && XiaomiDiagnosticsHelper.shouldUploadDiagnosticEvent(appCtx, health.lastExitAtMs)) {
          uploadDiagnosticEventOnce(appCtx, db, normCode, health, appVer)
        }

        OfflineStoreAndForwardManager.flushUnsyncedHistoryToParent(appCtx, childId)
      } else {
        consecutivePulseFailures += 1
        val allowMob = try { BootPrefs.load(appCtx).allowMobileData } catch (_: Exception) { false }
        val resSummary = XiaomiDiagnosticsHelper.collectRuntimeResourceSummary()
        DeviceControlDebugger.logEventImmediate(
          action = "FIREBASE_ПУЛЬС_ОШИБКА",
          details = "Пульс Firebase ($pulseSource) не доставлен [$writeFailReason, сбоев=$consecutivePulseFailures] (сеть=${health.networkType}, 4G=$allowMob, эконом=${health.powerSaveMode}, диаг=${_cloudDiagnosticStatusFlow.value}, $resSummary)",
          status = "WARNING",
          source = "CHILD"
        )
        if (shouldResetFirestoreNetworkChannel(
            networkSwitched = false,
            consecutiveFailures = consecutivePulseFailures,
            nowMs = System.currentTimeMillis(),
            lastResetMs = lastNetworkChannelResetMs,
            lastConfirmedPulseMs = lastConfirmedCloudPulseMs
          )
        ) {
          bridgeScope.launch {
            if (resetNetworkChannelIfNeeded(appCtx, "PULSE_FAIL_$consecutivePulseFailures", force = true)) {
              startChildCommandListener(appCtx, childId, normCode, forceRestart = true)
            }
          }
        }
      }

      return writeOk
    } finally {
      pulseInFlight.set(false)
    }
  }

  /**
   * Мгновенно публикует смену P2P/MQTT-брокера или состояния блокировки на стороне ребёнка
   * (с мягким троттлингом 8 с, чтобы не перегружать квоту при быстрых переключениях сокетов).
   */
  fun publishChildBrokerOrLockUpdateAsync(
    context: Context,
    childId: Long,
    rawPairingCode: String,
    source: String = "BROKER_SYNC",
    force: Boolean = false
  ) {
    val now = System.currentTimeMillis()
    if (!force && now - lastBrokerAnnouncePulseMs < 8_000L) return
    lastBrokerAnnouncePulseMs = now
    bridgeScope.launch {
      try {
        publishConfirmedChildPulse(
          context = context.applicationContext,
          childId = childId,
          rawPairingCode = rawPairingCode,
          pulseSource = source
        )
      } catch (_: Exception) {}
    }
  }

  /**
   * Выгружает пачку накопленных оффлайн/фоновых точек маршрута ребёнка в подколлекцию
   * `/kg_devices/{pairingCode}/locations/{pointId}`, откуда её синхронно забирают ВСЕ родители (2, 3+).
   */
  suspend fun uploadLocationPointsBatch(
    context: Context,
    childId: Long,
    rawPairingCode: String,
    points: List<CloudLocationPointPayload>
  ): Boolean {
    if (points.isEmpty()) return true
    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode.ifBlank { BootPrefs.getPairingCode(appCtx) })
    if (normCode.isBlank()) return false
    val db = getDb(appCtx)

    val validPoints = points.filter { p ->
      p.latitude.isFinite() &&
        p.longitude.isFinite() &&
        p.latitude in -90.0..90.0 &&
        p.longitude in -180.0..180.0 &&
        !(p.latitude == 0.0 && p.longitude == 0.0) &&
        p.recordedAtMs > 0L
    }.distinctBy { p ->
      buildSafeLocationDocId(p.recordedAtMs, p.latitude, p.longitude)
    }
    if (validPoints.isEmpty()) return true

    val path = "$COLLECTION_DEVICES/$normCode/$SUBCOL_LOCATIONS"
    return try {
      // Отправляем порциями до 40 документов в одном WriteBatch (с мгновенным HTTPS REST резервом при таймауте gRPC!)
      for (chunk in validPoints.chunked(40)) {
        val restWrites = ArrayList<Triple<String, Map<String, Any>, String?>>(chunk.size)
        val batch = db?.batch()
        val colRef = db?.collection(COLLECTION_DEVICES)?.document(normCode)?.collection(SUBCOL_LOCATIONS)
        for (pt in chunk) {
          val docId = buildSafeLocationDocId(pt.recordedAtMs, pt.latitude, pt.longitude)
          val cleanSource = pt.source.trim().uppercase().let { src ->
            if (src in VALID_LOCATION_SOURCES) src else "NETWORK"
          }
          val safeAccuracy = pt.accuracyMeters.toDouble().let { v ->
            if (v.isFinite()) v.coerceIn(0.0, 50_000.0) else 0.0
          }
          val safeSpeed = pt.speedKmh.toDouble().let { v ->
            if (v.isFinite()) v.coerceIn(0.0, 500.0) else 0.0
          }
          val docData = hashMapOf<String, Any>(
            "pairingCode" to normCode,
            "childId" to childId.coerceAtLeast(1L),
            "lat" to pt.latitude,
            "lng" to pt.longitude,
            "accuracyMeters" to safeAccuracy,
            "speedKmh" to safeSpeed,
            "source" to cleanSource,
            "address" to pt.address.ifBlank {
              if (cleanSource == "GPS") "Точка маршрута GPS" else "Точка маршрута (Сеть / Вышки)"
            }.take(200),
            "recordedAtMs" to pt.recordedAtMs,
            "createdAt" to FieldValue.serverTimestamp()
          )
          if (batch != null && colRef != null) {
            batch.set(colRef.document(docId), docData)
          }
          restWrites.add(Triple("$path/$docId", docData, "createdAt"))
        }
        var chunkOk = if (batch != null) {
          try {
            withTimeoutOrNull(5_500L) {
              batch.commit().awaitResult()
              true
            } == true
          } catch (ce: CancellationException) {
            throw ce
          } catch (e: Exception) {
            logStructuredFirestoreError(e, OperationType.CREATE, path)
            false
          }
        } else {
          false
        }
        if (!chunkOk) {
          chunkOk = executeFirestoreRestBatchCommit(appCtx, restWrites, timeoutMs = 5_000)
        }
        if (!chunkOk) return false
      }
      true
    } catch (ce: CancellationException) {
      throw ce
    } catch (e: Exception) {
      logStructuredFirestoreError(e, OperationType.CREATE, path)
      false
    }
  }

  private suspend fun uploadDiagnosticEventOnce(
    context: Context,
    db: FirebaseFirestore,
    normCode: String,
    health: XiaomiDiagnosticsHelper.DeviceHealthSnapshot,
    appVer: String
  ) {
    val eventId = "exit_${health.lastExitAtMs}"
    val path = "$COLLECTION_DEVICES/$normCode/$SUBCOL_DIAGNOSTICS/$eventId"
    val doc = hashMapOf<String, Any>(
      "pairingCode" to normCode,
      "reasonCode" to health.lastExitReasonCode,
      "reasonHumanRu" to health.lastExitReasonText.ifBlank { "Перезапуск процесса" }.take(240),
      "batteryOptIgnored" to health.batteryOptIgnored,
      "powerSaveMode" to health.powerSaveMode,
      "backgroundRestricted" to health.backgroundRestricted,
      "a11yEnabled" to health.a11yEnabled,
      "appVersion" to appVer,
      "exitTimestampMs" to health.lastExitAtMs,
      "createdAt" to FieldValue.serverTimestamp()
    )
    try {
      val committed = withTimeoutOrNull(6_000L) {
        db.collection(COLLECTION_DEVICES)
          .document(normCode)
          .collection(SUBCOL_DIAGNOSTICS)
          .document(eventId)
          .set(doc)
          .awaitResult()
        true
      } == true
      if (committed) {
        XiaomiDiagnosticsHelper.markDiagnosticEventUploaded(context, health.lastExitAtMs)
      }
    } catch (ce: CancellationException) {
      throw ce
    } catch (e: Exception) {
      logStructuredFirestoreError(e, OperationType.CREATE, path)
    }
  }

  fun startChildCommandListener(
    context: Context,
    childId: Long,
    rawPairingCode: String,
    forceRestart: Boolean = false
  ) {
    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode.ifBlank { BootPrefs.getPairingCode(appCtx) })
    if (normCode.isBlank()) return
    if (!forceRestart && activeChildCode == normCode && childCmdListener != null) return

    val db = getDb(appCtx) ?: return
    stopChildCommandListener()
    activeChildCode = normCode

    bridgeScope.launch {
      try {
        syncUnifiedMasterPinWithCloud(appCtx, childId, normCode, isChildRole = true)
      } catch (_: Exception) {}
    }

    val path = "$COLLECTION_DEVICES/$normCode/$SUBCOL_COMMANDS"
    val query = db.collection(COLLECTION_DEVICES)
      .document(normCode)
      .collection(SUBCOL_COMMANDS)
      .whereEqualTo("status", "PENDING")
      .limit(MAX_PENDING_COMMANDS_QUERY_LIMIT.toLong())

    childCmdListener = query.addSnapshotListener { snap, err ->
      if (err != null) {
        logStructuredFirestoreError(err, OperationType.LIST, path)
        DeviceControlDebugger.logEvent(
          action = "FIREBASE_СЛУШАТЕЛЬ_СБОЙ",
          details = "Слушатель команд Firebase оборвался (${err.message?.take(100) ?: "unknown"}) — переподключение через 5с",
          status = "WARNING",
          source = "CHILD"
        )
        // Pro 19 / Pro 28: При ошибке Firestore SDK навсегда закрывает SnapshotListener —
        // сбрасываем ссылку и автоматически переподписываемся после паузы (учитываем permanentHardwareRole!).
        stopChildCommandListener()
        bridgeScope.launch {
          kotlinx.coroutines.delay(5_000L)
          val bootNow = BootPrefs.load(appCtx)
          val isChildNow = bootNow.role == "CHILD" || bootNow.permanentHardwareRole == "CHILD"
          if (isChildNow && DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
            startChildCommandListener(appCtx, childId, normCode, forceRestart = true)
            drainPendingCommandsOnce(appCtx, childId, normCode)
          }
        }
        return@addSnapshotListener
      }
      if (snap == null || snap.isEmpty) return@addSnapshotListener
      val docsById = snap.documents.mapNotNull { d -> d.data?.let { d.id to it } }.toMap()
      val candidates = docsById.map { (id, data) ->
        QueuedCommandCandidate(
          id = id,
          command = (data["command"] as? String).orEmpty(),
          createdClientMs = (data["createdClientMs"] as? Number)?.toLong() ?: 0L
        )
      }
      val (orderedIds, supersededIds) = resolveOrderedPendingCommands(candidates)
      bridgeScope.launch {
        for (docId in orderedIds) {
          val data = docsById[docId] ?: continue
          handlePendingCommandDoc(
            context = appCtx,
            db = db,
            normCode = normCode,
            fallbackChildId = childId,
            cmdId = docId,
            data = data,
            superseded = docId in supersededIds
          )
        }
      }
    }
  }

  fun stopChildCommandListener() {
    try {
      childCmdListener?.remove()
    } catch (_: Exception) {}
    childCmdListener = null
    activeChildCode = ""
  }

  suspend fun drainPendingCommandsOnce(
    context: Context,
    childId: Long,
    rawPairingCode: String,
    timeoutMs: Long = 6_000L
  ): Int {
    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode.ifBlank { BootPrefs.getPairingCode(appCtx) })
    if (normCode.isBlank()) return 0
    val db = getDb(appCtx)
      ?: return drainPendingCommandsViaRestFallback(appCtx, childId, normCode, timeoutMs = 3_500)

    val path = "$COLLECTION_DEVICES/$normCode/$SUBCOL_COMMANDS"
    return try {
      val snap = withTimeoutOrNull(timeoutMs.coerceIn(1_500L, 10_000L)) {
        db.collection(COLLECTION_DEVICES)
          .document(normCode)
          .collection(SUBCOL_COMMANDS)
          .whereEqualTo("status", "PENDING")
          .limit(MAX_PENDING_COMMANDS_QUERY_LIMIT.toLong())
          .get(Source.SERVER)
          .awaitResult()
      }
      if (snap == null) {
        return drainPendingCommandsViaRestFallback(appCtx, childId, normCode, timeoutMs = 3_500)
      }

      val docsById = snap.documents.mapNotNull { d -> d.data?.let { d.id to it } }.toMap()
      val candidates = docsById.map { (id, data) ->
        QueuedCommandCandidate(
          id = id,
          command = (data["command"] as? String).orEmpty(),
          createdClientMs = (data["createdClientMs"] as? Number)?.toLong() ?: 0L
        )
      }
      val (orderedIds, supersededIds) = resolveOrderedPendingCommands(candidates)
      var executed = 0
      for (docId in orderedIds) {
        val data = docsById[docId] ?: continue
        if (handlePendingCommandDoc(
            context = appCtx,
            db = db,
            normCode = normCode,
            fallbackChildId = childId,
            cmdId = docId,
            data = data,
            superseded = docId in supersededIds
          )
        ) {
          executed += 1
        }
      }
      executed
    } catch (ce: CancellationException) {
      throw ce
    } catch (e: Exception) {
      logStructuredFirestoreError(e, OperationType.LIST, path)
      drainPendingCommandsViaRestFallback(appCtx, childId, normCode, timeoutMs = 3_500)
    }
  }

  private suspend fun handlePendingCommandDoc(
    context: Context,
    db: FirebaseFirestore?,
    normCode: String,
    fallbackChildId: Long,
    cmdId: String,
    data: Map<String, Any>,
    superseded: Boolean = false,
    preferRestAck: Boolean = false
  ): Boolean {
    if (processedCommandIds.size > 500) {
      processedCommandIds.clear()
    }
    if (!processedCommandIds.add(cmdId)) return false
    val command = (data["command"] as? String)?.trim().orEmpty()
    val payload = (data["payload"] as? String).orEmpty()
    val createdMs = (data["createdClientMs"] as? Number)?.toLong() ?: 0L
    val targetChildId = ((data["childId"] as? Number)?.toLong() ?: 0L).takeIf { it > 0L } ?: fallbackChildId

    if (command.isBlank()) return false

    val now = System.currentTimeMillis()
    val maxAgeMs = resolveCommandMaxAgeMs(command)
    val isExpired = createdMs > 0L && (now - createdMs) > maxAgeMs
    val shouldExecute = !isExpired && !superseded
    val newStatus = if (isExpired) "EXPIRED" else "ACKED"
    val resultNote = when {
      isExpired -> "Устарело"
      superseded -> "Перекрыто более новой командой"
      else -> "Выполнено на телефоне ребёнка"
    }

    if (shouldExecute) {
      val safePayloadLog = if (command.equals("SET_MASTER_PIN", ignoreCase = true)) {
        "**** (${payload.filter { it.isDigit() }.length} цифр)"
      } else {
        payload.take(40)
      }
      Log.i(TAG, "Executing queued Firestore command $cmdId: $command for childId=$targetChildId")
      DeviceControlDebugger.logEvent(
        action = "FIREBASE_КОМАНДА_ПРИНЯТА",
        details = "Облачная команда Firebase [$command] для #$targetChildId (payload=$safePayloadLog)",
        status = "INFO",
        source = "CHILD"
      )
      if (command == "WAKE_P2P_BROKER") {
        // Pro 19: Реальное пробуждение P2P/MQTT (проверка зомби + ожидание CONNACK) + публикация нового брокера и CHILD_PONG!
        bridgeScope.launch {
          DirectP2pSocketEngine.wakeChildNetworkAndRespondFromCloud(
            context = context,
            childId = targetChildId,
            rawPairingCode = normCode,
            preferredBrokerLabel = payload,
            triggerReason = "WAKE_BROKER"
          )
        }
      } else {
        DirectP2pSocketEngine.dispatchCloudCommandToChild(targetChildId, command, payload, context)
      }
    } else if (superseded) {
      Log.i(TAG, "Skipping superseded Firestore command $cmdId: $command (newer toggle in batch)")
    }

    val cmdPath = "$COLLECTION_DEVICES/$normCode/$SUBCOL_COMMANDS/$cmdId"
    var acked = false
    if (!preferRestAck && db != null) {
      try {
        val ackRes = withTimeoutOrNull(4_000L) {
          db.collection(COLLECTION_DEVICES)
            .document(normCode)
            .collection(SUBCOL_COMMANDS)
            .document(cmdId)
            .update(
              mapOf(
                "status" to newStatus,
                "ackedAt" to FieldValue.serverTimestamp(),
                "resultNote" to resultNote
              )
            )
            .awaitResult()
          true
        }
        acked = ackRes == true
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        logStructuredFirestoreError(e, OperationType.UPDATE, cmdPath)
      }
    }
    if (!acked) {
      executeFirestoreRestCommit(
        appCtx = context.applicationContext,
        docPath = cmdPath,
        fields = mapOf(
          "status" to newStatus,
          "resultNote" to resultNote
        ),
        serverTimestampField = "ackedAt",
        timeoutMs = 3_500
      )
    }
    return shouldExecute
  }

  // ==================== PARENT SIDE ====================

  /**
   * Синхронизирует действие блокировки/разблокировки родителя в Firebase БЕЗ изменения серверного
   * времени последнего пульса ребёнка (`lastSeenServerAt`), чтобы все остальные родители
   * мгновенно увидели новое состояние блокировки и при этом видели честный статус онлайна ребёнка.
   */
  suspend fun publishParentLockStateSync(
    context: Context,
    rawPairingCode: String,
    isLocked: Boolean,
    updatedAtMs: Long = System.currentTimeMillis()
  ): Boolean {
    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode)
    if (normCode.isBlank()) return false
    val db = getDb(appCtx) ?: return false

    val path = "$COLLECTION_DEVICES/$normCode"
    return try {
      withTimeoutOrNull(6_000L) {
        db.collection(COLLECTION_DEVICES)
          .document(normCode)
          .update(
            mapOf(
              "isDeviceLocked" to isLocked,
              "lockUpdatedAtMs" to updatedAtMs,
              "lockUpdatedByRole" to "PARENT"
            )
          )
          .awaitResult()
        true
      } == true
    } catch (e: Exception) {
      // Если документ ребёнка ещё не создан в Firestore — не считаем критической ошибкой, команда LOCK уже в очереди
      Log.w(TAG, "Parent lock sync notice ($path): ${e.message}")
      false
    }
  }

  /**
   * Синхронизирует оба независимых тумблера геолокации родителя («GPS» и «По сети/вышкам»)
   * напрямую в Firebase БЕЗ изменения `lastSeenServerAt`, чтобы все родители и ребёнок видели актуальный режим.
   */
  suspend fun publishParentGeoConfigSync(
    context: Context,
    rawPairingCode: String,
    gpsEnabled: Boolean,
    networkEnabled: Boolean,
    updatedAtMs: Long = System.currentTimeMillis()
  ): Boolean {
    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode)
    if (normCode.isBlank()) return false
    val db = getDb(appCtx) ?: return false

    val path = "$COLLECTION_DEVICES/$normCode"
    return try {
      withTimeoutOrNull(6_000L) {
        db.collection(COLLECTION_DEVICES)
          .document(normCode)
          .update(
            mapOf(
              "gpsTrackingEnabled" to gpsEnabled,
              "networkLocationEnabled" to networkEnabled,
              "geoConfigUpdatedAtMs" to updatedAtMs
            )
          )
          .awaitResult()
        true
      } == true
    } catch (e: Exception) {
      Log.w(TAG, "Parent geo config sync notice ($path): ${e.message}")
      false
    }
  }

  suspend fun refreshParentPresenceFromServer(
    context: Context,
    childId: Long,
    rawPairingCode: String
  ): Boolean {
    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode)
    if (normCode.isBlank()) return false
    startParentPresenceListener(appCtx, childId, normCode)
    val db = getDb(appCtx) ?: return false
    val path = "$COLLECTION_DEVICES/$normCode"
    return try {
      val snap = withTimeoutOrNull(6_000L) {
        db.collection(COLLECTION_DEVICES).document(normCode).get(Source.SERVER).awaitResult()
      }
      if (snap != null && snap.exists()) {
        applyPresenceSnapshotToParent(appCtx, childId, normCode, snap.data ?: emptyMap(), forceLogPresence = true)
        true
      } else {
        DeviceControlDebugger.logEvent(
          action = "FIREBASE_СТАТУС_РЕБЁНКА",
          details = "Документ ребёнка #$childId ($normCode) не получен с сервера Firebase (таймаут или нет записи)",
          status = "WARNING",
          source = "FIREBASE"
        )
        false
      }
    } catch (e: Exception) {
      if (e.message?.contains("PERMISSION_DENIED", ignoreCase = true) == true) {
        logStructuredFirestoreError(e, OperationType.GET, path)
      }
      false
    }
  }

  fun startParentPresenceListener(context: Context, childId: Long, rawPairingCode: String) {
    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode)
    if (normCode.isBlank()) return
    val db = getDb(appCtx) ?: return

    // Pro 42: Всегда (с троттлингом 60с) сверяем единый PIN семьи с облаком Firebase,
    // чтобы второй родитель после свежей установки мгновенно получил реальный PIN вместо 1234!
    bridgeScope.launch {
      try {
        syncUnifiedMasterPinWithCloud(appCtx, childId, normCode, isChildRole = false)
      } catch (_: Exception) {}
    }

    val listenerKey = "${childId}_$normCode"
    if (parentPresenceListeners.containsKey(listenerKey)) return

    val path = "$COLLECTION_DEVICES/$normCode"
    val docRef = db.collection(COLLECTION_DEVICES).document(normCode)

    // 1. Мгновенный разовый серверный запрос при открытии экрана родителя
    bridgeScope.launch {
      try {
        val snap = withTimeoutOrNull(6_000L) { docRef.get(Source.SERVER).awaitResult() }
        if (snap != null && snap.exists()) {
          applyPresenceSnapshotToParent(appCtx, childId, normCode, snap.data ?: emptyMap())
        }
      } catch (e: Exception) {
        if (e.message?.contains("PERMISSION_DENIED", ignoreCase = true) == true) {
          logStructuredFirestoreError(e, OperationType.GET, path)
        }
      }
    }

    // 2. Живой слушатель изменений статуса/пульса, блокировки и P2P-брокера ребёнка
    val reg = docRef.addSnapshotListener { snap, err ->
      if (err != null) {
        logStructuredFirestoreError(err, OperationType.GET, path)
        parentPresenceListeners.remove(listenerKey)?.let { try { it.remove() } catch (_: Exception) {} }
        return@addSnapshotListener
      }
      if (snap == null || !snap.exists()) return@addSnapshotListener
      applyPresenceSnapshotToParent(
        context = appCtx,
        childId = childId,
        normCode = normCode,
        data = snap.data ?: emptyMap(),
        isFromCache = snap.metadata.isFromCache
      )
    }
    parentPresenceListeners[listenerKey] = reg

    // 3. Слушатель последней команды в облачной очереди (индикатор «В очереди / Выполнено»)
    if (!parentCmdListeners.containsKey(listenerKey)) {
      val cmdPath = "$COLLECTION_DEVICES/$normCode/$SUBCOL_COMMANDS"
      val cmdReg = docRef.collection(SUBCOL_COMMANDS)
        .orderBy("createdClientMs", Query.Direction.DESCENDING)
        .limit(3)
        .addSnapshotListener { snap, err ->
          if (err != null) {
            Log.w(TAG, "Parent command status listener notice ($cmdPath): ${err.message}")
            parentCmdListeners.remove(listenerKey)?.let { try { it.remove() } catch (_: Exception) {} }
            return@addSnapshotListener
          }
          val latest = snap?.documents?.firstOrNull() ?: return@addSnapshotListener
          val isFromCache = snap.metadata.isFromCache
          val status = latest.getString("status").orEmpty()
          val cmd = latest.getString("command").orEmpty()
          val createdMs = latest.getLong("createdClientMs") ?: System.currentTimeMillis()
          val note = latest.getString("resultNote").orEmpty()
          if (cmd == "SET_MASTER_PIN" && !isFromCache) {
            bridgeScope.launch {
              try {
                syncUnifiedMasterPinWithCloud(appCtx, childId, normCode, isChildRole = false, force = true)
              } catch (_: Exception) {}
            }
          }
          if (cmd.isNotBlank() && status.isNotBlank()) {
            val newUiState = QueuedCommandUiState(
              commandId = latest.id,
              command = cmd,
              status = status,
              updatedAtMs = createdMs,
              labelRu = formatCommandStatusRu(cmd, status, note)
            )
            _queuedCommandByChildFlow.update { it + (childId to newUiState) }
            val cmdFingerprint = "${latest.id}|$status"
            val isRoutinePendingNoise = status.equals("PENDING", ignoreCase = true) &&
              (cmd == "PING" || cmd == "WAKE_P2P_BROKER" || cmd == "QUERY_ACTIVE_APP")
            if (!isFromCache && !isRoutinePendingNoise && lastLoggedParentCmdStatusByChild[childId] != cmdFingerprint) {
              lastLoggedParentCmdStatusByChild[childId] = cmdFingerprint
              DeviceControlDebugger.logEvent(
                action = "FIREBASE_ОЧЕРЕДЬ_КОМАНД",
                details = "Очередь Firebase #$childId: [$cmd] → $status${if (note.isNotBlank()) " ($note)" else ""}",
                status = if (status.equals("ACKED", ignoreCase = true)) "SUCCESS" else "INFO",
                source = "FIREBASE"
              )
            }
          }
        }
      parentCmdListeners[listenerKey] = cmdReg
    }

    // 4. Слушатель 24-часовой истории маршрута (синхронизируется на ВСЕ родительские телефоны!)
    if (!parentLocListeners.containsKey(listenerKey)) {
      val locPath = "$COLLECTION_DEVICES/$normCode/$SUBCOL_LOCATIONS"
      val locReg = docRef.collection(SUBCOL_LOCATIONS)
        .orderBy("recordedAtMs", Query.Direction.DESCENDING)
        .limit(250)
        .addSnapshotListener { snap, err ->
          if (err != null) {
            Log.w(TAG, "Parent location history listener notice ($locPath): ${err.message}")
            parentLocListeners.remove(listenerKey)?.let { try { it.remove() } catch (_: Exception) {} }
            return@addSnapshotListener
          }
          if (snap == null || snap.isEmpty) return@addSnapshotListener
          ingestCloudLocationDocumentsOnParent(appCtx, childId, snap.documents.mapNotNull { it.data })
        }
      parentLocListeners[listenerKey] = locReg
    }
  }

  /**
   * Разовый принудительный запрос 24-часового маршрута из Firebase (при нажатии «Обновить» на карте).
   */
  suspend fun refreshCloudLocationHistory24h(context: Context, childId: Long, rawPairingCode: String): Int {
    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode)
    if (normCode.isBlank()) return 0
    val db = getDb(appCtx) ?: return 0
    val path = "$COLLECTION_DEVICES/$normCode/$SUBCOL_LOCATIONS"
    return try {
      val snap = withTimeoutOrNull(8_000L) {
        db.collection(COLLECTION_DEVICES)
          .document(normCode)
          .collection(SUBCOL_LOCATIONS)
          .orderBy("recordedAtMs", Query.Direction.DESCENDING)
          .limit(250)
          .get(Source.SERVER)
          .awaitResult()
      } ?: return 0
      val docs = snap.documents.mapNotNull { it.data }
      if (docs.isNotEmpty()) {
        ingestCloudLocationDocumentsOnParent(appCtx, childId, docs)
      }
      docs.size
    } catch (e: Exception) {
      logStructuredFirestoreError(e, OperationType.LIST, path)
      0
    }
  }

  private fun ingestCloudLocationDocumentsOnParent(
    context: Context,
    childId: Long,
    docs: List<Map<String, Any>>
  ) {
    if (docs.isEmpty()) return
    bridgeScope.launch {
      try {
        val cutoff24h = System.currentTimeMillis() - 24L * 3600L * 1000L
        val crumbs = mutableListOf<LocationBreadcrumb>()
        val offlineEntities = mutableListOf<OfflineLocationPointEntity>()

        for (d in docs) {
          val lat = (d["lat"] as? Number)?.toDouble() ?: continue
          val lng = (d["lng"] as? Number)?.toDouble() ?: continue
          val ts = (d["recordedAtMs"] as? Number)?.toLong() ?: continue
          if (ts < cutoff24h || (lat == 0.0 && lng == 0.0)) continue
          if (com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(lat, lng)) continue

          val acc = (d["accuracyMeters"] as? Number)?.toFloat() ?: 50f
          val speed = (d["speedKmh"] as? Number)?.toFloat() ?: 0f
          val source = (d["source"] as? String).orEmpty().uppercase()
          val rawAddr = (d["address"] as? String).orEmpty().trim()
          val sourceTag = when (source) {
            "CELL" -> "Вышки связи"
            "NETWORK", "PASSIVE" -> "Сеть / Wi-Fi"
            "GPS" -> "GPS"
            else -> ""
          }
          val displayTitle = when {
            rawAddr.isNotBlank() && sourceTag.isNotBlank() && !rawAddr.contains(sourceTag, ignoreCase = true) && source != "GPS" ->
              "${rawAddr.substringBefore(",")} ($sourceTag)"
            rawAddr.isNotBlank() -> rawAddr.substringBefore(",")
            sourceTag.isNotBlank() -> "Точка маршрута ($sourceTag)"
            else -> "Точка маршрута"
          }

          crumbs.add(
            LocationBreadcrumb(
              latitude = lat,
              longitude = lng,
              timestamp = ts,
              title = displayTitle,
              speedKmh = speed,
              source = source.ifBlank { "NETWORK" }
            )
          )
          offlineEntities.add(
            OfflineLocationPointEntity(
              childId = childId,
              latitude = lat,
              longitude = lng,
              address = if (rawAddr.isNotBlank()) rawAddr else displayTitle,
              speedKmh = speed,
              accuracyMeters = acc,
              timestamp = ts,
              isSyncedToParent = true,
              source = source.ifBlank { "NETWORK" }
            )
          )
        }

        if (crumbs.isEmpty()) return@launch
        val sortedCrumbs = crumbs.sortedBy { it.timestamp }
        RealtimeCloudRelay.mergeOfflineBreadcrumbs(childId, sortedCrumbs)

        val dao = KidsGuardDatabase.getDatabase(context).kidsGuardDao()
        val existingLocs = dao.getRecentOfflineLocationPoints(childId, 300)
        val existingTsSet = existingLocs.map { it.timestamp / 5_000L }.toHashSet()
        val freshToInsert = offlineEntities.filter { existingTsSet.add(it.timestamp / 5_000L) }
        if (freshToInsert.isNotEmpty()) {
          dao.insertOfflineLocationPoints(freshToInsert)
          dao.trimOfflineLocationPoints(childId)
        }

        val newest = sortedCrumbs.lastOrNull()
        val currentChild = dao.getChildByIdOnce(childId)
        val hasNoRoomLoc = currentChild != null && currentChild.lastLocationLat == 0.0 && currentChild.lastLocationLng == 0.0
        if (newest != null && currentChild != null && (newest.timestamp > currentChild.lastLocationTime || hasNoRoomLoc)) {
          val newestFullAddr = offlineEntities.maxByOrNull { it.timestamp }?.address ?: newest.title
          dao.updateChildLocation(
            id = childId,
            lat = newest.latitude,
            lng = newest.longitude,
            address = newestFullAddr,
            time = newest.timestamp
          )
        }
      } catch (_: Exception) {}
    }
  }

  private fun applyPresenceSnapshotToParent(
    context: Context,
    childId: Long,
    normCode: String,
    data: Map<String, Any>,
    forceLogPresence: Boolean = false,
    isFromCache: Boolean = false
  ) {
    if (data.isEmpty()) return
    val serverTs = (data["lastSeenServerAt"] as? Timestamp)?.toDate()?.time
    val clientTs = (data["lastSeenClientMs"] as? Number)?.toLong() ?: 0L
    val effectiveLastSeenMs = serverTs ?: clientTs
    if (effectiveLastSeenMs <= 0L) return

    val screenOn = (data["screenOn"] as? Boolean) ?: true
    val deviceState = (data["deviceState"] as? String) ?: if (screenOn) "ACTIVE" else "SLEEPING"
    val batt = (data["batteryPct"] as? Number)?.toInt() ?: -1
    val isCharging = (data["isCharging"] as? Boolean) ?: false
    val netType = (data["networkType"] as? String) ?: "NONE"
    val standbyText = (data["standbyText"] as? String).orEmpty()
    val activeAppName = (data["activeAppName"] as? String).orEmpty()
    val appVersion = (data["appVersion"] as? String).orEmpty()
    val isXiaomi = (data["isXiaomi"] as? Boolean) ?: false
    val batteryOptIgnored = (data["batteryOptIgnored"] as? Boolean) ?: true
    val powerSaveMode = (data["powerSaveMode"] as? Boolean) ?: false
    val backgroundRestricted = (data["backgroundRestricted"] as? Boolean) ?: false
    val a11yEnabled = (data["a11yEnabled"] as? Boolean) ?: false
    val lastExitCode = (data["lastExitReasonCode"] as? Number)?.toInt() ?: 0
    val lastExitText = (data["lastExitReasonText"] as? String).orEmpty()
    val lastExitAtMs = (data["lastExitAtMs"] as? Number)?.toLong() ?: 0L
    val pulseSource = (data["pulseSource"] as? String).orEmpty().ifBlank { "FIREBASE" }

    val cloudIsLocked = data["isDeviceLocked"] as? Boolean
    val cloudLockUpdatedAtMs = (data["lockUpdatedAtMs"] as? Number)?.toLong() ?: 0L
    val cloudLockUpdatedBy = (data["lockUpdatedByRole"] as? String).orEmpty()

    val cloudGpsEnabled = data["gpsTrackingEnabled"] as? Boolean
    val cloudNetLocEnabled = data["networkLocationEnabled"] as? Boolean
    val cloudGeoUpdatedAtMs = (data["geoConfigUpdatedAtMs"] as? Number)?.toLong() ?: 0L
    val cloudGpsDiagCode = (data["gpsDiagCode"] as? String).orEmpty().trim()
    val cloudGpsDiagLabel = (data["gpsDiagLabel"] as? String).orEmpty().trim()

    val cloudLastLat = (data["lastLat"] as? Number)?.toDouble() ?: 0.0
    val cloudLastLng = (data["lastLng"] as? Number)?.toDouble() ?: 0.0
    val cloudLastAddr = (data["lastAddress"] as? String).orEmpty().trim()
    val cloudLastLocAtMs = (data["lastLocationAtMs"] as? Number)?.toLong() ?: 0L
    val cloudLastLocSrc = (data["lastLocationSource"] as? String).orEmpty().trim().uppercase().ifBlank { "NETWORK" }

    val activeBroker = (data["activeBroker"] as? String).orEmpty().trim()
    val activeLanIp = (data["activeLanIp"] as? String).orEmpty().trim()
    val activeLanPort = (data["activeLanPort"] as? Number)?.toInt() ?: 0
    val brokerUpdatedAtMs = (data["brokerUpdatedAtMs"] as? Number)?.toLong() ?: effectiveLastSeenMs

    val nowPresenceMs = System.currentTimeMillis()
    val effectiveA11yForUi: Boolean = if (a11yEnabled) {
      firstA11yOffSeenByChild.remove(childId)
      true
    } else {
      val firstOff = firstA11yOffSeenByChild.putIfAbsent(childId, nowPresenceMs) ?: nowPresenceMs
      // Не мигаем красной плашкой «Спец. возм. выкл» на одиночном переходном стартовом пакете,
      // пока отключение не подтвердится повторным пульсом или истечением окна привязки!
      !shouldRaiseParentA11yDisabledAlert(
        a11yEnabled = false,
        pulseSource = pulseSource,
        firstOffSeenAtMs = firstOff,
        nowMs = nowPresenceMs
      )
    }

    val healthSnap = XiaomiDiagnosticsHelper.DeviceHealthSnapshot(
      isXiaomi = isXiaomi,
      batteryOptIgnored = batteryOptIgnored,
      powerSaveMode = powerSaveMode,
      backgroundRestricted = backgroundRestricted,
      a11yEnabled = effectiveA11yForUi,
      networkType = netType,
      lastExitReasonCode = lastExitCode,
      lastExitReasonText = lastExitText.ifBlank { "Работает стабильно без сбоев" },
      lastExitAtMs = lastExitAtMs,
      lastSeenServerMs = effectiveLastSeenMs,
      pulseSource = pulseSource,
      deviceState = deviceState,
      screenOn = screenOn,
      batteryPct = batt,
      isCharging = isCharging
    )

    val updatedHealth = HashMap(_xiaomiHealthByChildFlow.value)
    updatedHealth[childId] = healthSnap
    _xiaomiHealthByChildFlow.value = updatedHealth
    _cloudConnectedFlow.value = true

    // Pro 23/24/30: Фиксируем возраст и состояние последнего облачного пульса ребёнка в журнале родителя
    // (пропускаем устаревший локальный дисковый кэш Firestore при открытии экрана — ждём живой ответ сервера!).
    if (!isFromCache) try {
      val prevLoggedTs = lastLoggedPresenceTsByChild[childId] ?: 0L
      val ageMs = (nowPresenceMs - effectiveLastSeenMs).coerceAtLeast(0L)
      val isStaleNow = ageMs > 180_000L
      val prevWasStale = lastLoggedPresenceWasStaleByChild[childId] == true
      if (forceLogPresence || effectiveLastSeenMs != prevLoggedTs) {
        lastLoggedPresenceTsByChild[childId] = effectiveLastSeenMs
        lastLoggedPresenceWasStaleByChild[childId] = isStaleNow
        val summary = formatParentCloudPresenceLogSummary(
          childId = childId,
          snap = healthSnap,
          activeBroker = activeBroker,
          activeLanIp = activeLanIp,
          nowMs = nowPresenceMs
        )
        val logImmediately = shouldLogPresenceImmediatelyOnParent(
          forceLogPresence = forceLogPresence,
          prevWasStale = prevWasStale,
          isStaleNow = isStaleNow
        )
        if (logImmediately) {
          DeviceControlDebugger.logEventImmediate(
            action = "FIREBASE_СТАТУС_РЕБЁНКА",
            details = summary,
            status = if (isStaleNow) "WARNING" else "INFO",
            source = "FIREBASE"
          )
        } else {
          DeviceControlDebugger.logEvent(
            action = "FIREBASE_СТАТУС_РЕБЁНКА",
            details = summary,
            status = if (isStaleNow) "WARNING" else "INFO",
            source = "FIREBASE"
          )
        }
      }
    } catch (_: Exception) {}

    // Pro 21/30: Автоматически пишем ошибки и сбои из панели «Состояние защиты Xiaomi» в журнал диагностики родителя
    if (!isFromCache) try {
      val errPair = XiaomiDiagnosticsHelper.buildXiaomiProtectionErrorSummary(healthSnap, childId)
      if (errPair != null) {
        val (fingerprint, errDetails) = errPair
        val prevFp = lastLoggedXiaomiErrorFingerprintByChild[childId]
        if (prevFp != fingerprint) {
          lastLoggedXiaomiErrorFingerprintByChild[childId] = fingerprint
          val isCritical = lastExitCode == 4 || lastExitCode == 5 || lastExitCode == 6 || !effectiveA11yForUi
          DeviceControlDebugger.logEventImmediate(
            action = "ЗАЩИТА_XIAOMI_ОШИБКА",
            details = errDetails,
            status = if (isCritical) "ERROR" else "WARNING",
            source = "PARENT"
          )
        }
      } else {
        lastLoggedXiaomiErrorFingerprintByChild.remove(childId)
      }
    } catch (_: Exception) {}

    if (cloudGpsDiagCode.isNotBlank() || cloudGpsDiagLabel.isNotBlank()) {
      ChildPowerStats.updateFromFirestoreDiag(
        childId = childId,
        gpsStatusCode = cloudGpsDiagCode,
        gpsStatusLabel = cloudGpsDiagLabel,
        gpsProvider = cloudLastLocSrc,
        networkType = netType
      )
    }

    if (!(cloudLastLat == 0.0 && cloudLastLng == 0.0) &&
      cloudLastLat in -90.0..90.0 && cloudLastLng in -180.0..180.0 &&
      !com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(cloudLastLat, cloudLastLng)
    ) {
      val effectiveLocTs = if (cloudLastLocAtMs > 0L) cloudLastLocAtMs else effectiveLastSeenMs
      val resolvedAddr = cloudLastAddr.ifBlank {
        "Точка маршрута (%.4f, %.4f)".format(java.util.Locale.US, cloudLastLat, cloudLastLng)
      }
      bridgeScope.launch {
        try {
          val dao = KidsGuardDatabase.getDatabase(context).kidsGuardDao()
          val currentChild = dao.getChildByIdOnce(childId)
          val hasNoRoomLoc = currentChild != null && currentChild.lastLocationLat == 0.0 && currentChild.lastLocationLng == 0.0
          if (currentChild != null && (effectiveLocTs > currentChild.lastLocationTime || hasNoRoomLoc)) {
            dao.updateChildLocation(
              id = childId,
              lat = cloudLastLat,
              lng = cloudLastLng,
              address = resolvedAddr,
              time = effectiveLocTs
            )
            RealtimeCloudRelay.mergeOfflineBreadcrumbs(
              childId,
              listOf(
                LocationBreadcrumb(
                  latitude = cloudLastLat,
                  longitude = cloudLastLng,
                  timestamp = effectiveLocTs,
                  title = resolvedAddr.substringBefore(","),
                  speedKmh = 0f,
                  source = cloudLastLocSrc
                )
              )
            )
          }
        } catch (_: Exception) {}
      }
    }

    if (activeBroker.isNotBlank() || activeLanIp.isNotBlank()) {
      val updatedBrokers = HashMap(_brokerRendezvousByChildFlow.value)
      updatedBrokers[childId] = CloudBrokerRendezvous(
        activeBroker = activeBroker,
        activeLanIp = activeLanIp,
        activeLanPort = activeLanPort,
        updatedAtMs = brokerUpdatedAtMs
      )
      _brokerRendezvousByChildFlow.value = updatedBrokers
      DirectP2pSocketEngine.applyCloudBrokerRendezvous(
        childId = childId,
        brokerLabel = activeBroker,
        lanIp = activeLanIp,
        lanPort = activeLanPort,
        updatedAtMs = brokerUpdatedAtMs
      )
    }

    if (!effectiveA11yForUi && (System.currentTimeMillis() - effectiveLastSeenMs) <= 20L * 60_000L) {
      val nowAlertMs = System.currentTimeMillis()
      val prevAlertMs = lastParentA11yAlertByChild[childId] ?: 0L
      if (nowAlertMs - prevAlertMs >= 15L * 60_000L) {
        lastParentA11yAlertByChild[childId] = nowAlertMs
        val oemHint = if (isXiaomi) {
          "На Xiaomi/MIUI включите «Автозапуск в фоне», «Контроль активности → Нет ограничений» и заново включите «Спец. возможности» для KidsGuard."
        } else {
          "Включите «Спец. возможности» для KidsGuard на телефоне ребёнка."
        }
        val reasonMsg = if (lastExitText.isNotBlank() && !lastExitText.contains("стабильно", ignoreCase = true)) {
          "Система остановила «Спец. возможности» ($lastExitText). Захват экрана временно недоступен. $oemHint"
        } else {
          "Служба «Спец. возможности» не активна на телефоне ребёнка — видна только активная программа без картинки экрана. $oemHint"
        }
        bridgeScope.launch {
          try {
            val dao = KidsGuardDatabase.getDatabase(context).kidsGuardDao()
            com.example.data.repository.ParentalControlRepository.ingestIncomingAlertIfNew(
              context = context,
              dao = dao,
              alert = com.example.data.model.AlertNotificationEntity(
                id = 0,
                childId = childId,
                type = "TAMPER_A11Y_RESET_AFTER_BOOT",
                title = "⚠️ Система отключила «Спец. возможности» у ребёнка",
                message = reasonMsg,
                extraPayload = "FIREBASE_A11Y_HEALTH",
                timestamp = nowAlertMs,
                isRead = false
              )
            )
          } catch (_: Exception) {}
        }
      }
    }

    RealtimeCloudRelay.applyFirestoreCloudPresence(
      context = context,
      childId = childId,
      pairingCode = normCode,
      lastSeenMs = effectiveLastSeenMs,
      screenInteractive = screenOn,
      standbyDesc = standbyText,
      activeAppName = activeAppName,
      batteryLevel = batt,
      appVersion = appVersion,
      cloudIsDeviceLocked = cloudIsLocked,
      cloudLockUpdatedAtMs = cloudLockUpdatedAtMs,
      cloudLockUpdatedByRole = cloudLockUpdatedBy,
      cloudGpsEnabled = cloudGpsEnabled,
      cloudNetworkLocEnabled = cloudNetLocEnabled,
      cloudGeoConfigUpdatedAtMs = cloudGeoUpdatedAtMs
    )
  }

  /**
   * Pro 42: Обратный timestamp в ID документа `0pin_<revTs>_<rand>`, чтобы запрос
   * `.whereEqualTo("command", "SET_MASTER_PIN").limit(25)` без составного индекса
   * ВСЕГДА возвращал самые свежие смены PIN первыми (в порядке возрастания __name__, где '0' < 'c').
   */
  internal fun buildPinCommandDocId(nowMs: Long, suffix: String = UUID.randomUUID().toString().take(6)): String {
    val revTs = (9_999_999_999_999L - nowMs.coerceAtLeast(0L)).coerceAtLeast(0L)
      .toString()
      .padStart(13, '0')
    val cleanSuffix = suffix.filter { it.isLetterOrDigit() }.take(8).ifBlank { "000000" }
    return "0pin_${revTs}_$cleanSuffix"
  }

  /**
   * Pro 42: Единая облачная синхронизация PIN-кода между ВСЕМИ родителями и ребёнком через Firebase Firestore.
   * Работает полностью в рамках действующих firestore.rules (подколлекция commands, limit <= 30, без composite index):
   * - Если второй родитель только что установил программу (локальный PIN = "1234"), он автоматически
   *   подтянет реальный PIN семьи из Firebase и сразу применит его в BootPrefs + Room;
   * - Если у первого родителя или ребёнка уже задан реальный PIN (≠ "1234"), но в Firebase его ещё нет,
   *   устройство однократно опубликует его в облако + retained MQTT для остальных телефонов семьи.
   */
  suspend fun syncUnifiedMasterPinWithCloud(
    context: Context,
    childId: Long,
    rawPairingCode: String,
    isChildRole: Boolean,
    force: Boolean = false
  ): Boolean {
    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode)
    if (normCode.isBlank()) return false

    val now = System.currentTimeMillis()
    val prevSync = lastPinCloudSyncByCode[normCode] ?: 0L
    if (!force && prevSync > 0L && (now - prevSync) in 0L until 60_000L) return false
    lastPinCloudSyncByCode[normCode] = now

    val db = getDb(appCtx) ?: return false
    val path = "$COLLECTION_DEVICES/$normCode/$SUBCOL_COMMANDS"
    return try {
      val snap = withTimeoutOrNull(6_000L) {
        db.collection(COLLECTION_DEVICES)
          .document(normCode)
          .collection(SUBCOL_COMMANDS)
          .whereEqualTo("command", "SET_MASTER_PIN")
          .limit(25)
          .get(Source.SERVER)
          .awaitResult()
      } ?: return false

      var newestCloudPin = ""
      var newestCloudTs = -1L
      for (doc in snap.documents) {
        val rawPayload = doc.getString("payload").orEmpty()
        val candidatePin = rawPayload.substringBefore("|").filter { it.isDigit() }
        if (candidatePin.length !in 4..8) continue
        val ts = doc.getLong("createdClientMs")
          ?: doc.getTimestamp("createdAt")?.toDate()?.time
          ?: 0L
        if (ts >= newestCloudTs) {
          newestCloudTs = ts
          newestCloudPin = candidatePin
        }
      }

      val dao = com.example.data.local.KidsGuardDatabase.getDatabase(appCtx).kidsGuardDao()
      val existingCfg = dao.getFamilyConfigOnce()
      val localPin = BootPrefs.resolveAuthoritativePin(
        roomMasterPin = existingCfg?.parentMasterPin,
        roomUninstallPin = existingCfg?.childUninstallPin,
        bootPrefsPin = BootPrefs.getMasterPin(appCtx)
      )
      val localPinTs = BootPrefs.getMasterPinUpdatedAtMs(appCtx)

      val action = BootPrefs.resolveCloudMasterPinSync(
        localPin = localPin,
        localUpdatedAtMs = localPinTs,
        cloudPin = newestCloudPin.ifBlank { null },
        cloudUpdatedAtMs = newestCloudTs.coerceAtLeast(0L)
      )
      when (action) {
        BootPrefs.PinCloudSyncAction.APPLY_CLOUD -> {
          val effectiveTs = newestCloudTs.takeIf { it > 0L } ?: now
          BootPrefs.saveMasterPinWithTimestamp(
            context = appCtx,
            pin = newestCloudPin,
            updatedAtMs = effectiveTs,
            explicitUserChange = true
          )
          BootPrefs.resetPinFailures(appCtx)
          dao.updateMasterPin(newestCloudPin)
          dao.updateChildUninstallPin(newestCloudPin)
          DeviceControlDebugger.logEventImmediate(
            action = "СМЕНА_PIN",
            details = "Единый PIN-код синхронизирован из Firebase (длина ${newestCloudPin.length} цифр) — применён на устройстве (${if (isChildRole) "РЕБЁНОК" else "РОДИТЕЛЬ"})",
            status = "SUCCESS",
            source = if (isChildRole) "CHILD" else "PARENT"
          )
          true
        }
        BootPrefs.PinCloudSyncAction.PUBLISH_LOCAL -> {
          val publishTs = localPinTs.takeIf { it > 0L } ?: now
          val enqueued = enqueueParentCommand(
            context = appCtx,
            childId = childId.coerceAtLeast(1L),
            rawPairingCode = normCode,
            command = "SET_MASTER_PIN",
            payload = localPin
          )
          if (enqueued) {
            BootPrefs.saveMasterPinWithTimestamp(
              context = appCtx,
              pin = localPin,
              updatedAtMs = publishTs,
              explicitUserChange = false
            )
          }
          RealtimeCloudRelay.publishRetainedMasterPinSync(
            childId = childId.coerceAtLeast(1L),
            rawPairingCode = normCode,
            cleanPin = localPin,
            pinUpdatedAtMs = publishTs
          )
          enqueued
        }
        BootPrefs.PinCloudSyncAction.NO_OP -> {
          if (newestCloudPin == localPin && newestCloudTs > localPinTs) {
            BootPrefs.saveMasterPinWithTimestamp(
              context = appCtx,
              pin = localPin,
              updatedAtMs = newestCloudTs,
              explicitUserChange = false
            )
          }
          if (localPin != BootPrefs.DEFAULT_PIN) {
            val effectiveTs = maxOf(localPinTs, newestCloudTs.coerceAtLeast(0L))
            RealtimeCloudRelay.publishRetainedMasterPinSync(
              childId = childId.coerceAtLeast(1L),
              rawPairingCode = normCode,
              cleanPin = localPin,
              pinUpdatedAtMs = effectiveTs
            )
          }
          false
        }
      }
    } catch (ce: CancellationException) {
      throw ce
    } catch (e: Exception) {
      if (e.message?.contains("PERMISSION_DENIED", ignoreCase = true) == true) {
        logStructuredFirestoreError(e, OperationType.LIST, path)
      }
      false
    }
  }

  /**
   * Ставит ЛЮБУЮ команду родителя (100% команд управления, навигации, экрана и пробуждения)
   * в надёжную облачную очередь Firestore.
   */
  suspend fun enqueueParentCommand(
    context: Context,
    childId: Long,
    rawPairingCode: String,
    command: String,
    payload: String = ""
  ): Boolean {
    val cleanCmd = command.trim().uppercase()
    if (cleanCmd.isBlank() || cleanCmd in SKIP_QUEUE_NOISE_COMMANDS) return false
    if (!cleanCmd.matches(Regex("^[A-Z0-9_]{1,64}$"))) return false

    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode)
    if (normCode.isBlank()) return false
    val db = getDb(appCtx) ?: return false

    val now = System.currentTimeMillis()
    val throttleKey = "${normCode}_${cleanCmd}_${payload.take(40)}"
    val prevWriteMs = lastCommandWriteTs[throttleKey] ?: 0L
    val minGapMs = when (cleanCmd) {
      "START_LIVE_STREAM", "STOP_LIVE_STREAM", "TAKE_SCREENSHOT", "PING",
      "QUERY_ACTIVE_APP", "REQUEST_POWER_STATS" -> 3_000L
      else -> 400L
    }
    if (now - prevWriteMs in 0 until minGapMs) return true
    lastCommandWriteTs[throttleKey] = now

    val cmdId = if (cleanCmd == "SET_MASTER_PIN") {
      buildPinCommandDocId(now)
    } else {
      "cmd_${now}_${UUID.randomUUID().toString().take(6)}"
    }
    val path = "$COLLECTION_DEVICES/$normCode/$SUBCOL_COMMANDS/$cmdId"
    val doc = hashMapOf<String, Any>(
      "pairingCode" to normCode,
      "childId" to childId.coerceAtLeast(1L),
      "command" to cleanCmd.take(64),
      "payload" to payload.take(2048),
      "status" to "PENDING",
      "createdAt" to FieldValue.serverTimestamp(),
      "createdClientMs" to now
    )

    val ok = try {
      withTimeoutOrNull(6_000L) {
        db.collection(COLLECTION_DEVICES)
          .document(normCode)
          .collection(SUBCOL_COMMANDS)
          .document(cmdId)
          .set(doc)
          .awaitResult()
        true
      } == true
    } catch (e: Exception) {
      logStructuredFirestoreError(e, OperationType.CREATE, path)
      false
    }

    if (ok) {
      connectionVerified = true
      _cloudConnectedFlow.value = true
      _cloudDiagnosticStatusFlow.value = "OK"
      val queuedState = QueuedCommandUiState(
        commandId = cmdId,
        command = cleanCmd,
        status = "PENDING",
        updatedAtMs = now,
        labelRu = formatCommandStatusRu(cleanCmd, "PENDING", "")
      )
      _queuedCommandByChildFlow.update { it + (childId to queuedState) }
    }
    return ok
  }

  /**
   * Обратная совместимость с вызовами Pro 15 — делегирует в единую очередь `enqueueParentCommand`.
   */
  suspend fun enqueueParentCommandIfDurable(
    context: Context,
    childId: Long,
    rawPairingCode: String,
    command: String,
    payload: String = ""
  ): Boolean = enqueueParentCommand(context, childId, rawPairingCode, command, payload)

  private fun formatCommandStatusRu(cmd: String, status: String, note: String): String {
    val cmdRu = when (cmd) {
      "LOCK" -> "Блокировка экрана"
      "UNLOCK" -> "Разблокировка"
      "PING" -> "Запрос связи"
      "WAKE_P2P_BROKER" -> "Пробуждение P2P-канала"
      "START_LIVE_STREAM" -> "Запуск живого экрана"
      "STOP_LIVE_STREAM" -> "Остановка экрана"
      "APP_UPDATE" -> "Обновление KidsGuard"
      "BLOCK_APP" -> "Блокировка приложения"
      "UNBLOCK_APP" -> "Разблокировка приложения"
      "LIMIT_APP", "SET_APP_LIMIT" -> "Дневной лимит приложения"
      "TEMP_ALLOW_APP", "GRANT_TEMP_APP_ALLOW" -> "Разовое разрешение"
      "SET_MASTER_PIN" -> "Единый PIN-код"
      "REQUEST_APPS" -> "Список приложений"
      "TAKE_SCREENSHOT" -> "Снимок экрана"
      "LOUD_RING" -> "Громкий сигнал"
      "GPS_TRACKING_ON" -> "Включение GPS"
      "GPS_TRACKING_OFF" -> "Выключение GPS"
      "TOGGLE_SYSTEM_LOCATION" -> "Геолокация системы"
      "REQUEST_GPS_NOW", "FORCE_GPS_FIX" -> "Обновление координат"
      "REQUEST_OFFLINE_SYNC" -> "Синхронизация истории"
      else -> cmd
    }
    return when (status) {
      "PENDING" -> "⏳ $cmdRu в очереди Firebase — выполнится при пробуждении"
      "ACKED" -> "✅ $cmdRu — ${note.ifBlank { "выполнено" }}"
      "EXPIRED" -> "⌛ $cmdRu — срок ожидания истёк"
      else -> "$cmdRu ($status)"
    }
  }

  /**
   * Pro 28: Снимает все 3 активных слушателя Firestore для удалённого ребёнка, чтобы они не утекали.
   */
  fun stopParentListenersForChild(childId: Long) {
    val prefix = "${childId}_"
    for (key in parentPresenceListeners.keys.toList()) {
      if (key.startsWith(prefix)) {
        parentPresenceListeners.remove(key)?.let { try { it.remove() } catch (_: Exception) {} }
      }
    }
    for (key in parentCmdListeners.keys.toList()) {
      if (key.startsWith(prefix)) {
        parentCmdListeners.remove(key)?.let { try { it.remove() } catch (_: Exception) {} }
      }
    }
    for (key in parentLocListeners.keys.toList()) {
      if (key.startsWith(prefix)) {
        parentLocListeners.remove(key)?.let { try { it.remove() } catch (_: Exception) {} }
      }
    }
    _xiaomiHealthByChildFlow.update { it - childId }
    _queuedCommandByChildFlow.update { it - childId }
    _brokerRendezvousByChildFlow.update { it - childId }
  }

  fun stopAllListeners() {
    stopChildCommandListener()
    parentPresenceListeners.values.forEach { try { it.remove() } catch (_: Exception) {} }
    parentPresenceListeners.clear()
    parentCmdListeners.values.forEach { try { it.remove() } catch (_: Exception) {} }
    parentCmdListeners.clear()
    parentLocListeners.values.forEach { try { it.remove() } catch (_: Exception) {} }
    parentLocListeners.clear()
  }
}
