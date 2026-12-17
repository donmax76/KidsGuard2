package com.example.data.cloud

import android.content.Context
import android.os.Build
import android.util.Log
import com.example.BuildConfig
import com.example.R
import com.example.util.BootPrefs
import com.example.util.DeviceControlDebugger
import com.example.util.XiaomiDiagnosticsHelper
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 * Основной 24/7 облачный транспорт KidsGuard Pro 15 на базе Firebase Firestore
 * (именованная база `firestore_database_id` из ресурсов проекта).
 *
 * Решает корневую проблему Xiaomi MIUI / HyperOS:
 * 1. Ребёнок пишет компактный подтверждённый пульс (<1 КБ) с серверным временем `FieldValue.serverTimestamp()`.
 * 2. Родитель мгновенно читает статус и «Спящий режим» даже после закрытия приложения на 1+ час.
 * 3. Команды родителя сохраняются в облачную очередь `commands/{cmdId}` и исполняются ребёнком при ближайшем
 *    пробуждении Doze-будильника, даже если MQTT-сокет был заморожен Xiaomi.
 */
object FirestoreCloudBridge {
  private const val COLLECTION_DEVICES = "kg_devices"
  private const val SUBCOL_COMMANDS = "commands"
  private const val SUBCOL_DIAGNOSTICS = "diagnostics"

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

  private val bridgeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

  @Volatile
  private var firestoreInstance: FirebaseFirestore? = null

  @Volatile
  private var connectionVerified: Boolean = false

  @Volatile
  private var lastConfirmedCloudPulseMs: Long = 0L

  @Volatile
  private var activeChildCode: String = ""

  @Volatile
  private var childCmdListener: ListenerRegistration? = null

  private val parentPresenceListeners = ConcurrentHashMap<String, ListenerRegistration>()
  private val parentCmdListeners = ConcurrentHashMap<String, ListenerRegistration>()
  private val processedCommandIds = ConcurrentHashMap.newKeySet<String>()
  private val lastParentA11yAlertByChild = ConcurrentHashMap<Long, Long>()

  private val _cloudConnectedFlow = MutableStateFlow(false)
  val cloudConnectedFlow: StateFlow<Boolean> = _cloudConnectedFlow.asStateFlow()

  private val _xiaomiHealthByChildFlow = MutableStateFlow<Map<Long, XiaomiDiagnosticsHelper.DeviceHealthSnapshot>>(emptyMap())
  val xiaomiHealthByChildFlow: StateFlow<Map<Long, XiaomiDiagnosticsHelper.DeviceHealthSnapshot>> =
    _xiaomiHealthByChildFlow.asStateFlow()

  private val _queuedCommandByChildFlow = MutableStateFlow<Map<Long, QueuedCommandUiState>>(emptyMap())
  val queuedCommandByChildFlow: StateFlow<Map<Long, QueuedCommandUiState>> =
    _queuedCommandByChildFlow.asStateFlow()

  // Команды, которые должны гарантированно доходить через облачную очередь (не засоряем базу секундными пингами)
  private val DURABLE_QUEUE_COMMANDS = setOf(
    "LOCK", "UNLOCK", "PING", "APP_UPDATE",
    "BLOCK_APP", "UNBLOCK_APP", "LIMIT_APP", "SET_LIMIT",
    "STUDY_ON", "STUDY_OFF", "NET_ALL", "NET_WIFI_ONLY",
    "GPS_TRACKING_ON", "GPS_TRACKING_OFF",
    "REQUEST_APPS", "TAKE_SCREENSHOT", "LOUD_RING",
    "REQUEST_DEBUG_LOGS", "TOGGLE_SYSTEM_LOCATION",
    "PROTECT_SETTINGS_ON", "PROTECT_SETTINGS_OFF",
    "ALLOW_PIN_UNLOCK_ON", "ALLOW_PIN_UNLOCK_OFF",
    "A11Y_TAMPER_SHIELD_ON", "A11Y_TAMPER_SHIELD_OFF"
  )

  fun normalizePairingCode(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    val cleaned = raw.trim().uppercase().replace(Regex("[^A-Z0-9]"), "")
    return if (cleaned.length in 6..32) cleaned else ""
  }

  fun isLastCloudPulseFresh(maxAgeMs: Long = 4L * 60L * 1000L): Boolean {
    val ts = lastConfirmedCloudPulseMs
    return ts > 0L && (System.currentTimeMillis() - ts) <= maxAgeMs
  }

  fun getLastConfirmedCloudPulseMs(): Long = lastConfirmedCloudPulseMs

  fun getHealthForChild(childId: Long): XiaomiDiagnosticsHelper.DeviceHealthSnapshot? {
    return _xiaomiHealthByChildFlow.value[childId]
  }

  private fun getDb(context: Context): FirebaseFirestore? {
    firestoreInstance?.let { return it }
    return synchronized(this) {
      firestoreInstance?.let { return@synchronized it }
      try {
        val appCtx = context.applicationContext
        val app = FirebaseApp.getApps(appCtx).firstOrNull() ?: FirebaseApp.initializeApp(appCtx)
        if (app == null) {
          Log.w(TAG, "FirebaseApp could not be initialized (missing google-services config)")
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
        firestoreInstance = db
        if (!connectionVerified) {
          bridgeScope.launch { testConnection(appCtx, db) }
        }
        db
      } catch (e: Exception) {
        logStructuredFirestoreError(e, OperationType.GET, "init")
        null
      }
    }
  }

  private suspend fun testConnection(context: Context, db: FirebaseFirestore) {
    try {
      withTimeoutOrNull(6_000L) {
        db.collection("test").document("connection").get(Source.SERVER).awaitResult()
      }
      connectionVerified = true
      _cloudConnectedFlow.value = true
      Log.i(TAG, "Firebase Firestore server connection verified")
    } catch (e: Exception) {
      val msg = e.message.orEmpty()
      if (msg.contains("offline", ignoreCase = true)) {
        Log.w(TAG, "Firestore connection probe: client is offline")
      } else {
        // Permission denied or not-found still proves server reachability; log structured info for diagnostics.
        if (msg.contains("PERMISSION_DENIED", ignoreCase = true)) {
          logStructuredFirestoreError(e, OperationType.GET, "test/connection")
        } else {
          connectionVerified = true
          _cloudConnectedFlow.value = true
        }
      }
    }
  }

  private fun logStructuredFirestoreError(error: Throwable, operationType: OperationType, path: String?) {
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

  // ==================== CHILD SIDE ====================

  /**
   * Выполняет ПОДТВЕРЖДЁННУЮ запись пульса ребёнка в Firebase Firestore с серверным временем
   * и сразу забирает накопившиеся команды родителя из облачной очереди.
   *
   * @return true ТОЛЬКО если сервер Firebase реально подтвердил запись!
   */
  suspend fun publishConfirmedChildPulse(
    context: Context,
    childId: Long,
    rawPairingCode: String,
    pulseSource: String = "WATCHDOG",
    activeAppOverride: String = "",
    standbyTextOverride: String = ""
  ): Boolean {
    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode.ifBlank { BootPrefs.getPairingCode(appCtx) })
    if (normCode.isBlank()) return false
    val db = getDb(appCtx) ?: return false

    val health = XiaomiDiagnosticsHelper.collect(appCtx)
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
    val payload = hashMapOf<String, Any>(
      "pairingCode" to normCode,
      "childId" to childId.coerceAtLeast(1L),
      "deviceModel" to modelName,
      "appVersion" to appVer,
      "deviceState" to health.deviceState,
      "screenOn" to health.screenOn,
      "batteryPct" to health.batteryPct,
      "isCharging" to health.isCharging,
      "networkType" to health.networkType,
      "activeAppName" to activeApp,
      "standbyText" to standbyDesc,
      "isDeviceLocked" to BootPrefs.isDeviceLocked(appCtx),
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

    val path = "$COLLECTION_DEVICES/$normCode"
    val writeOk = try {
      val res = withTimeoutOrNull(8_000L) {
        db.collection(COLLECTION_DEVICES)
          .document(normCode)
          .set(payload)
          .awaitResult()
        true
      }
      res == true
    } catch (e: Exception) {
      logStructuredFirestoreError(e, OperationType.WRITE, path)
      false
    }

    if (writeOk) {
      lastConfirmedCloudPulseMs = System.currentTimeMillis()
      _cloudConnectedFlow.value = true
      DirectP2pSocketEngine.markChildPongPublishedNow(lastConfirmedCloudPulseMs)

      // Записываем событие диагностики Xiaomi ТОЛЬКО если появилась новая причина перезапуска процесса
      if (health.lastExitAtMs > 0L && XiaomiDiagnosticsHelper.shouldUploadDiagnosticEvent(appCtx, health.lastExitAtMs)) {
        uploadDiagnosticEventOnce(appCtx, db, normCode, health, appVer)
      }

      // Сразу разбираем облачную очередь команд (даже если телефон проснулся на 8 секунд по Doze-будильнику!)
      drainPendingCommandsOnce(appCtx, childId, normCode)
    }

    return writeOk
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
      withTimeoutOrNull(6_000L) {
        db.collection(COLLECTION_DEVICES)
          .document(normCode)
          .collection(SUBCOL_DIAGNOSTICS)
          .document(eventId)
          .set(doc)
          .awaitResult()
      }
      XiaomiDiagnosticsHelper.markDiagnosticEventUploaded(context, health.lastExitAtMs)
    } catch (e: Exception) {
      logStructuredFirestoreError(e, OperationType.CREATE, path)
    }
  }

  fun startChildCommandListener(context: Context, childId: Long, rawPairingCode: String) {
    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode.ifBlank { BootPrefs.getPairingCode(appCtx) })
    if (normCode.isBlank()) return
    if (activeChildCode == normCode && childCmdListener != null) return

    val db = getDb(appCtx) ?: return
    stopChildCommandListener()
    activeChildCode = normCode

    val path = "$COLLECTION_DEVICES/$normCode/$SUBCOL_COMMANDS"
    val query = db.collection(COLLECTION_DEVICES)
      .document(normCode)
      .collection(SUBCOL_COMMANDS)
      .whereEqualTo("status", "PENDING")
      .limit(20)

    childCmdListener = query.addSnapshotListener { snap, err ->
      if (err != null) {
        logStructuredFirestoreError(err, OperationType.LIST, path)
        return@addSnapshotListener
      }
      if (snap == null || snap.isEmpty) return@addSnapshotListener
      bridgeScope.launch {
        for (doc in snap.documents) {
          handlePendingCommandDoc(appCtx, db, normCode, childId, doc.id, doc.data ?: continue)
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

  suspend fun drainPendingCommandsOnce(context: Context, childId: Long, rawPairingCode: String): Int {
    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode.ifBlank { BootPrefs.getPairingCode(appCtx) })
    if (normCode.isBlank()) return 0
    val db = getDb(appCtx) ?: return 0

    val path = "$COLLECTION_DEVICES/$normCode/$SUBCOL_COMMANDS"
    return try {
      val snap = withTimeoutOrNull(6_000L) {
        db.collection(COLLECTION_DEVICES)
          .document(normCode)
          .collection(SUBCOL_COMMANDS)
          .whereEqualTo("status", "PENDING")
          .limit(20)
          .get(Source.SERVER)
          .awaitResult()
      } ?: return 0

      var executed = 0
      for (doc in snap.documents) {
        val data = doc.data ?: continue
        if (handlePendingCommandDoc(appCtx, db, normCode, childId, doc.id, data)) {
          executed += 1
        }
      }
      executed
    } catch (e: Exception) {
      logStructuredFirestoreError(e, OperationType.LIST, path)
      0
    }
  }

  private suspend fun handlePendingCommandDoc(
    context: Context,
    db: FirebaseFirestore,
    normCode: String,
    fallbackChildId: Long,
    cmdId: String,
    data: Map<String, Any>
  ): Boolean {
    if (!processedCommandIds.add(cmdId)) return false
    val command = (data["command"] as? String)?.trim().orEmpty()
    val payload = (data["payload"] as? String).orEmpty()
    val createdMs = (data["createdClientMs"] as? Number)?.toLong() ?: 0L
    val targetChildId = ((data["childId"] as? Number)?.toLong() ?: 0L).takeIf { it > 0L } ?: fallbackChildId

    if (command.isBlank()) return false

    val now = System.currentTimeMillis()
    val maxAgeMs = when (command) {
      "APP_UPDATE", "LOCK", "UNLOCK", "BLOCK_APP", "UNBLOCK_APP", "LIMIT_APP", "SET_LIMIT",
      "STUDY_ON", "STUDY_OFF", "NET_ALL", "NET_WIFI_ONLY", "GPS_TRACKING_ON", "GPS_TRACKING_OFF" ->
        24L * 3600_000L // Критичные политики и обновления актуальны до 24 часов!
      else -> 30L * 60_000L // Пинги/скриншоты/звонки актуальны 30 минут
    }
    val isExpired = createdMs > 0L && (now - createdMs) > maxAgeMs
    val newStatus = if (isExpired) "EXPIRED" else "ACKED"

    if (!isExpired) {
      Log.i(TAG, "Executing queued Firestore command $cmdId: $command for childId=$targetChildId")
      DirectP2pSocketEngine.dispatchCloudCommandToChild(targetChildId, command, payload)
    }

    val cmdPath = "$COLLECTION_DEVICES/$normCode/$SUBCOL_COMMANDS/$cmdId"
    try {
      withTimeoutOrNull(5_000L) {
        db.collection(COLLECTION_DEVICES)
          .document(normCode)
          .collection(SUBCOL_COMMANDS)
          .document(cmdId)
          .update(
            mapOf(
              "status" to newStatus,
              "ackedAt" to FieldValue.serverTimestamp(),
              "resultNote" to if (isExpired) "Устарело" else "Выполнено на телефоне ребёнка"
            )
          )
          .awaitResult()
      }
    } catch (e: Exception) {
      logStructuredFirestoreError(e, OperationType.UPDATE, cmdPath)
    }
    return !isExpired
  }

  // ==================== PARENT SIDE ====================

  fun startParentPresenceListener(context: Context, childId: Long, rawPairingCode: String) {
    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode)
    if (normCode.isBlank()) return
    val db = getDb(appCtx) ?: return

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

    // 2. Живой слушатель изменений статуса/пульса ребёнка
    val reg = docRef.addSnapshotListener { snap, err ->
      if (err != null) {
        logStructuredFirestoreError(err, OperationType.GET, path)
        return@addSnapshotListener
      }
      if (snap == null || !snap.exists()) return@addSnapshotListener
      applyPresenceSnapshotToParent(appCtx, childId, normCode, snap.data ?: emptyMap())
    }
    parentPresenceListeners[listenerKey] = reg

    // 3. Слушатель последней команды в облачной очереди (для индикатора «В очереди / Выполнено»)
    if (!parentCmdListeners.containsKey(listenerKey)) {
      val cmdPath = "$COLLECTION_DEVICES/$normCode/$SUBCOL_COMMANDS"
      val cmdReg = docRef.collection(SUBCOL_COMMANDS)
        .orderBy("createdClientMs", Query.Direction.DESCENDING)
        .limit(3)
        .addSnapshotListener { snap, err ->
          if (err != null) {
            // Если индекс ещё строится или запрос отклонён, тихо логируем и не падаем
            Log.w(TAG, "Parent command status listener notice ($cmdPath): ${err.message}")
            return@addSnapshotListener
          }
          val latest = snap?.documents?.firstOrNull() ?: return@addSnapshotListener
          val status = latest.getString("status").orEmpty()
          val cmd = latest.getString("command").orEmpty()
          val createdMs = latest.getLong("createdClientMs") ?: System.currentTimeMillis()
          val note = latest.getString("resultNote").orEmpty()
          if (cmd.isNotBlank() && status.isNotBlank()) {
            val updatedMap = HashMap(_queuedCommandByChildFlow.value)
            updatedMap[childId] = QueuedCommandUiState(
              commandId = latest.id,
              command = cmd,
              status = status,
              updatedAtMs = createdMs,
              labelRu = formatCommandStatusRu(cmd, status, note)
            )
            _queuedCommandByChildFlow.value = updatedMap
          }
        }
      parentCmdListeners[listenerKey] = cmdReg
    }
  }

  private fun applyPresenceSnapshotToParent(
    context: Context,
    childId: Long,
    normCode: String,
    data: Map<String, Any>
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

    val healthSnap = XiaomiDiagnosticsHelper.DeviceHealthSnapshot(
      isXiaomi = isXiaomi,
      batteryOptIgnored = batteryOptIgnored,
      powerSaveMode = powerSaveMode,
      backgroundRestricted = backgroundRestricted,
      a11yEnabled = a11yEnabled,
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

    // Pro 15: Если по облачному пульсу Firebase видно, что «Спец. возможности» на телефоне ребёнка
    // остановлены/сброшены системой (a11yEnabled == false), гарантированно уведомляем родителя
    // (даже если телефон родителя был в фоне и пропустил MQTT-алерт, который ушёл только на Lampa TV!).
    if (!a11yEnabled && (System.currentTimeMillis() - effectiveLastSeenMs) <= 45L * 60_000L) {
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
            val dao = com.example.data.local.KidsGuardDatabase.getDatabase(context).kidsGuardDao()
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
      appVersion = appVersion
    )
  }

  /**
   * Ставит важную команду родителя в облачную очередь Firestore (гарантированная доставка после Doze).
   */
  suspend fun enqueueParentCommandIfDurable(
    context: Context,
    childId: Long,
    rawPairingCode: String,
    command: String,
    payload: String = ""
  ): Boolean {
    val cleanCmd = command.trim().uppercase()
    if (cleanCmd !in DURABLE_QUEUE_COMMANDS) return false
    val appCtx = context.applicationContext
    val normCode = normalizePairingCode(rawPairingCode)
    if (normCode.isBlank()) return false
    val db = getDb(appCtx) ?: return false

    val now = System.currentTimeMillis()
    val cmdId = "cmd_${now}_${UUID.randomUUID().toString().take(6)}"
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
      val updatedMap = HashMap(_queuedCommandByChildFlow.value)
      updatedMap[childId] = QueuedCommandUiState(
        commandId = cmdId,
        command = cleanCmd,
        status = "PENDING",
        updatedAtMs = now,
        labelRu = formatCommandStatusRu(cleanCmd, "PENDING", "")
      )
      _queuedCommandByChildFlow.value = updatedMap
    }
    return ok
  }

  private fun formatCommandStatusRu(cmd: String, status: String, note: String): String {
    val cmdRu = when (cmd) {
      "LOCK" -> "Блокировка экрана"
      "UNLOCK" -> "Разблокировка"
      "PING" -> "Запрос связи"
      "APP_UPDATE" -> "Обновление KidsGuard"
      "BLOCK_APP" -> "Блокировка приложения"
      "UNBLOCK_APP" -> "Разблокировка приложения"
      "REQUEST_APPS" -> "Список приложений"
      "TAKE_SCREENSHOT" -> "Снимок экрана"
      "LOUD_RING" -> "Громкий сигнал"
      else -> cmd
    }
    return when (status) {
      "PENDING" -> "⏳ $cmdRu в облачной очереди — выполнится при ближайшем пробуждении"
      "ACKED" -> "✅ $cmdRu — ${note.ifBlank { "выполнено" }}"
      "EXPIRED" -> "⌛ $cmdRu — срок ожидания истёк"
      else -> "$cmdRu ($status)"
    }
  }

  fun stopAllListeners() {
    stopChildCommandListener()
    parentPresenceListeners.values.forEach { try { it.remove() } catch (_: Exception) {} }
    parentPresenceListeners.clear()
    parentCmdListeners.values.forEach { try { it.remove() } catch (_: Exception) {} }
    parentCmdListeners.clear()
  }
}
