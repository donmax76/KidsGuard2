package com.example.data.cloud

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.example.BuildConfig
import com.example.location.LiveLocationTracker
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject

private const val TAG = "DirectP2pSocketEngine"

data class P2pConnectionStatus(
  val isLanSocketConnected: Boolean = false,
  val isGlobalTcpSocketConnected: Boolean = false,
  val childLanIp: String = "",
  val localDeviceIp: String = "",
  val tcpPort: Int = 49152,
  val packetsReceived: Int = 0,
  val lastPacketTimeMs: Long = 0L,
  val activeTransportLabel: String = "Подключение прямого TCP-сокета..."
)

/**
 * Dual-Layer Direct Peer-to-Peer (P2P) TCP Socket Engine with strict Per-Child Isolation:
 *
 * 1. Direct LAN/Wi-Fi/Hotspot P2P TCP Socket (Port 49152) + UDP Auto-Discovery Beacon (Port 49153).
 * 2. Persistent Raw Binary TCP Socket Tunnel (Port 1883 over broker.hivemq.com / broker.emqx.io)
 *    with per-child subtopics (state/{childId}, screen/{childId}, cmd/{childId}, lock/{childId}, data/{childId})
 *    so Child 1 and Child 2 never overwrite or mix each other's data.
 */
object DirectP2pSocketEngine {
  const val TCP_PORT = 49152
  const val UDP_DISCOVERY_PORT = 49153

  const val TOPIC_ROOT = "kidsguard/eb6ecfcf/v34_p2p"
  const val TOPIC_ROOT_LEGACY_PC = "kidsguard/eb6ecfcf/v33_p2p"
  const val TOPIC_WILDCARD_ALL = "kidsguard/eb6ecfcf/v34_p2p/#"
  const val TOPIC_STATE = "kidsguard/eb6ecfcf/v34_p2p/state"
  const val TOPIC_CMD = "kidsguard/eb6ecfcf/v34_p2p/cmd"
  const val TOPIC_SCREEN = "kidsguard/eb6ecfcf/v34_p2p/screen"
  const val TOPIC_DATA = "kidsguard/eb6ecfcf/v34_p2p/data"
  const val TOPIC_LOCK = "kidsguard/eb6ecfcf/v34_p2p/lock"

  private val TCP_RELAY_HOSTS = listOf(
    "broker.emqx.io" to 1883,
    "broker.hivemq.com" to 1883,
    "test.mosquitto.org" to 1883
  )

  /**
   * Зашифрованные TLS WebSocket MQTT брокеры — работают поверх HTTPS/TLS.
   * v3.3.37 Pro 1: убран мёртвый mqtt.eclipseprojects.io:443 (таймаут),
   * приоритет #1 — общий кластер broker.emqx.io (8084 WSS + 1883 TCP),
   * чтобы родитель и ребёнок в разных сетях (Wi-Fi ↔ 4G/LTE) всегда попадали на ОДИН брокер!
   */
  private val PUBLIC_WSS_RELAYS = listOf(
    "wss://broker.emqx.io:8084/mqtt",
    "wss://broker.hivemq.com:8884/mqtt"
  )

  private fun shortBrokerLabel(urlOrHost: String): String = when {
    urlOrHost.contains("emqx", ignoreCase = true) && urlOrHost.contains("8084") -> "EMQX:8084"
    urlOrHost.contains("hivemq", ignoreCase = true) && urlOrHost.contains("8884") -> "HiveMQ:8884"
    urlOrHost.contains("emqx", ignoreCase = true) -> "EMQX:1883"
    urlOrHost.contains("hivemq", ignoreCase = true) -> "HiveMQ:1883"
    urlOrHost.contains("mosquitto", ignoreCase = true) -> "Mosquitto:1883"
    else -> urlOrHost.removePrefix("wss://").removePrefix("ws://").substringBefore("/")
  }

  internal fun isPcCompatibleBrokerLabel(label: String): Boolean {
    val norm = label.trim().uppercase()
    if (norm.isBlank()) return false
    if (norm.contains("MOSQUITTO")) return false
    return norm.contains("EMQX") || norm.contains("HIVEMQ") || norm.contains("VPS")
  }

  /**
   * v3.3.37 Pro 14: Ребёнок подключается только к EMQX / HiveMQ / VPS (и никогда к test.mosquitto.org).
   * Поэтому проверки здоровья WAN и автопробуждение на стороне родителя обязаны игнорировать Mosquitto!
   */
  internal fun isChildCompatibleBrokerLabel(label: String): Boolean = isPcCompatibleBrokerLabel(label)

  internal fun brokerFamilyOf(label: String): String {
    val norm = label.trim().uppercase()
    return when {
      norm.contains("VPS") -> "VPS"
      norm.contains("EMQX") -> "EMQX"
      norm.contains("HIVEMQ") -> "HIVEMQ"
      norm.contains("MOSQUITTO") -> "MOSQUITTO"
      else -> norm
    }
  }

  /**
   * v3.3.37 Pro 1: Детерминированный выбор единственного рабочего брокера для команд ПК.
   * Гарантирует, что PC_CMD НИКОГДА не улетит в test.mosquitto.org (куда ПК не подключается),
   * а пойдёт строго на подтверждённый брокер, с которого пришёл последний живой PC_STATE.
   */
  internal fun selectBestSingleChannelBroker(
    availableLabels: List<String>,
    preferredBrokerLabel: String = "",
    pcCompatibleOnly: Boolean = false
  ): String? {
    val candidates = if (pcCompatibleOnly) {
      availableLabels.filter { isPcCompatibleBrokerLabel(it) }
    } else {
      availableLabels
    }
    if (candidates.isEmpty()) return null
    val pref = preferredBrokerLabel.trim()
    if (pref.isNotBlank()) {
      candidates.firstOrNull { it.equals(pref, ignoreCase = true) }?.let { return it }
      val prefFamily = brokerFamilyOf(pref)
      candidates.firstOrNull { brokerFamilyOf(it) == prefFamily }?.let { return it }
    }
    val priorityOrder = listOf("VPS", "EMQX:1883", "EMQX:8084", "HiveMQ:8884", "HiveMQ:1883")
    for (p in priorityOrder) {
      candidates.firstOrNull { it.equals(p, ignoreCase = true) }?.let { return it }
    }
    return candidates.first()
  }

  @Volatile
  private var preferredRelayHost = 0

  private val engineExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
    Log.e(TAG, "Recovered DirectP2pSocketEngine coroutine error: ${throwable.message}", throwable)
  }
  // Pro 28 / Pro 47: Разделяем короткие сетевые задачи (ioDispatcher=4) и долгие блокирующие сокеты
  // (blockingSocketDispatcher=5: ServerSocket.accept, LAN readLine, TCP MQTT read), чтобы сокеты
  // никогда не вызывали голодание корутин и не раздували пул потоков на Redmi!
  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  private val ioDispatcher = Dispatchers.IO.limitedParallelism(4)
  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  private val blockingSocketDispatcher = Dispatchers.IO.limitedParallelism(5)
  private val scope = CoroutineScope(
    ioDispatcher + SupervisorJob() + engineExceptionHandler
  )

  private val _status = MutableStateFlow(P2pConnectionStatus(localDeviceIp = getLocalIpv4Address()))
  val status: StateFlow<P2pConnectionStatus> = _status.asStateFlow()

  // Strictly isolated per-child live screen frames: childId -> Triple(activeAppName, base64Bitmap, timestamp)
  private val _framesByChild = MutableStateFlow<Map<Long, Triple<String, String, Long>>>(emptyMap())
  val framesByChild: StateFlow<Map<Long, Triple<String, String, Long>>> = _framesByChild.asStateFlow()

  // Multicast command stream: Triple(targetChildId, command, payload)
  private val _incomingCommandsFlow = MutableSharedFlow<Triple<Long, String, String>>(extraBufferCapacity = 64)
  val incomingCommandsFlow: SharedFlow<Triple<Long, String, String>> = _incomingCommandsFlow.asSharedFlow()

  private val _incomingOfflineBundlesFlow = MutableSharedFlow<JSONObject>(extraBufferCapacity = 32)
  val incomingOfflineBundlesFlow: SharedFlow<JSONObject> = _incomingOfflineBundlesFlow.asSharedFlow()

  private val childLanIps = ConcurrentHashMap<Long, String>()
  private val rejectedNonChildLanIps = ConcurrentHashMap<String, Long>()
  private val connectedParentClients = CopyOnWriteArrayList<PrintWriter>()
  private val connectedParentClientSockets = CopyOnWriteArrayList<Socket>()
  private var childServerSocket: ServerSocket? = null
  private val childTcpServerRunning = java.util.concurrent.atomic.AtomicBoolean(false)
  private var parentClientSocket: Socket? = null
  private var parentSocketWriter: PrintWriter? = null

  // Параллельные подключения ко всем брокерам (TCP + TLS WSS):
  // publishTcpSocketPacket пишет сразу во все активные сокеты и WebSocket-каналы.
  private val globalTcpOuts = CopyOnWriteArrayList<BufferedOutputStream>()
  private val activeTcpOutBrokerLabels = ConcurrentHashMap<BufferedOutputStream, String>()
  private val globalSockets = CopyOnWriteArrayList<Socket>()
  private val activeTcpBrokerLabels = ConcurrentHashMap<Socket, String>()
  private val publicWssSockets = CopyOnWriteArrayList<WebSocket>()
  private val activeWssBrokerLabels = ConcurrentHashMap<WebSocket, String>()
  private val publicWssActiveByUrl = ConcurrentHashMap<String, WebSocket>()
  private val wssLoopStarted = java.util.concurrent.atomic.AtomicBoolean(false)
  private val networkWakeSignal = java.util.concurrent.atomic.AtomicReference(kotlinx.coroutines.CompletableDeferred<Unit>())
  private val networkEpoch = java.util.concurrent.atomic.AtomicLong(0L)
  @Volatile private var lastForceResetAtMs: Long = 0L
  private val globalWriteLock = Any()
  private val retainedPacketsOutbox = ConcurrentHashMap<String, JSONObject>()
  private val recentIncomingCmdSignatures = ConcurrentHashMap<String, Long>()
  private val processedCmdIds = ConcurrentHashMap<String, Long>()
  private val purgedBrokerHosts = java.util.Collections.synchronizedSet(HashSet<String>())

  // --- VPS / Cloudflare Relay (WebSocket MQTT поверх OkHttp) ---
  private const val VPS_PREFS = "kidsguard_vps_prefs"
  @Volatile private var vpsEnabled = false
  @Volatile private var vpsHost = ""
  @Volatile private var vpsPort = 443
  @Volatile private var vpsPassword = "1234"
  @Volatile private var vpsRoomCode = "101-701"
  @Volatile private var vpsWebSocket: WebSocket? = null
  @Volatile private var vpsRawTcpOut: BufferedOutputStream? = null
  @Volatile private var vpsRawTcpSocket: Socket? = null
  @Volatile private var vpsConnected = false
  @Volatile private var vpsConnecting = false
  @Volatile private var vpsPathIndex = 0
  @Volatile private var activeP2pBrokerHost = "broker.emqx.io:1883"
  @Volatile private var vpsPingJob: kotlinx.coroutines.Job? = null
  @Volatile private var vpsConnAckTimeoutJob: kotlinx.coroutines.Job? = null

  internal fun computeOkHttpMaxRequestsForRole(role: String): Pair<Int, Int> {
    return if (role == "CHILD") 12 to 4 else 32 to 8
  }

  internal fun computeOkHttpMaxThreadsForRole(role: String): Int {
    return if (role == "CHILD") 5 else 14
  }

  internal fun shouldRebindUdpBeaconSocket(boundIp: String?, currentWifiIp: String?): Boolean {
    val cleanCurrent = currentWifiIp?.trim().orEmpty()
    if (cleanCurrent.isBlank() || cleanCurrent == "0.0.0.0" || cleanCurrent == "127.0.0.1") return false
    return boundIp?.trim() != cleanCurrent
  }

  // Pro 28 / Pro 29 / Pro 47: Компактный ограниченный Dispatcher + ConnectionPool для всех OkHttp-клиентов,
  // чтобы на телефоне ребёнка OkHttp держал не более 5 потоков и освобождал их за 15с простоя!
  private val sharedOkHttpExecutor: java.util.concurrent.ThreadPoolExecutor by lazy {
    val maxThreads = computeOkHttpMaxThreadsForRole(currentRole)
    java.util.concurrent.ThreadPoolExecutor(
      0,
      maxThreads,
      15L,
      java.util.concurrent.TimeUnit.SECONDS,
      java.util.concurrent.SynchronousQueue(),
      java.util.concurrent.ThreadFactory { r ->
        Thread(r, "kg-okhttp").apply { isDaemon = true }
      }
    ).apply {
      rejectedExecutionHandler = java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy()
    }
  }
  private val sharedOkHttpDispatcher: okhttp3.Dispatcher by lazy {
    val (maxReq, maxPerHost) = computeOkHttpMaxRequestsForRole(currentRole)
    okhttp3.Dispatcher(sharedOkHttpExecutor).apply {
      maxRequests = maxReq
      maxRequestsPerHost = maxPerHost
    }
  }
  private val sharedOkHttpConnectionPool: okhttp3.ConnectionPool by lazy {
    okhttp3.ConnectionPool(3, 60, java.util.concurrent.TimeUnit.SECONDS)
  }

  internal fun newSharedOkHttpBuilder(): OkHttpClient.Builder {
    syncSharedOkHttpDispatcherLimits()
    return OkHttpClient.Builder()
      .dispatcher(sharedOkHttpDispatcher)
      .connectionPool(sharedOkHttpConnectionPool)
  }

  private fun syncSharedOkHttpDispatcherLimits() {
    val (maxReq, maxPerHost) = computeOkHttpMaxRequestsForRole(currentRole)
    sharedOkHttpDispatcher.maxRequests = maxReq
    sharedOkHttpDispatcher.maxRequestsPerHost = maxPerHost
  }

  private fun shutdownOkHttpClientSafely(client: OkHttpClient?) {
    if (client == null) return
    try {
      if (client.connectionPool !== sharedOkHttpConnectionPool) {
        client.connectionPool.evictAll()
      }
    } catch (_: Exception) {}
    try {
      if (client.dispatcher !== sharedOkHttpDispatcher) {
        client.dispatcher.cancelAll()
        client.dispatcher.executorService.shutdown()
      }
    } catch (_: Exception) {}
  }

  private fun buildResilientOkHttpClient(
    wifiBoundNetwork: Network? = null,
    allowCustomSelfSignedTls: Boolean = false
  ): OkHttpClient {
    syncSharedOkHttpDispatcherLimits()
    val builder = OkHttpClient.Builder()
      .dispatcher(sharedOkHttpDispatcher)
      .connectionPool(sharedOkHttpConnectionPool)
      .connectTimeout(9, java.util.concurrent.TimeUnit.SECONDS)
      .readTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
      .pingInterval(45, java.util.concurrent.TimeUnit.SECONDS)
    if (wifiBoundNetwork != null) {
      try {
        builder.socketFactory(wifiBoundNetwork.socketFactory)
        builder.dns(object : okhttp3.Dns {
          override fun lookup(hostname: String): List<InetAddress> {
            return wifiBoundNetwork.getAllByName(hostname).toList()
          }
        })
      } catch (_: Exception) {}
    }
    // Pro 28: Для публичных WSS-брокеров (EMQX/HiveMQ) используем штатную проверку сертификатов Android CA!
    // Обход self-signed сертификатов оставляем ТОЛЬКО для пользовательского VPS-сервера.
    if (allowCustomSelfSignedTls) {
      try {
        val trustAllCerts = arrayOf<javax.net.ssl.TrustManager>(
          object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
          }
        )
        val sslContext = javax.net.ssl.SSLContext.getInstance("TLS")
        sslContext.init(null, trustAllCerts, java.security.SecureRandom())
        builder.sslSocketFactory(sslContext.socketFactory, trustAllCerts[0] as javax.net.ssl.X509TrustManager)
        builder.hostnameVerifier { _, _ -> true }
      } catch (_: Exception) {}
    }
    return builder.build()
  }

  private val vpsHttpClient: OkHttpClient by lazy { buildResilientOkHttpClient(null, allowCustomSelfSignedTls = true) }
  private val publicWssDefaultClient: OkHttpClient by lazy { buildResilientOkHttpClient(null, allowCustomSelfSignedTls = false) }
  @Volatile private var cachedNetworkBoundClientHandle: Long = -1L
  @Volatile private var cachedNetworkBoundClient: OkHttpClient? = null
  private val networkBoundClientLock = Any()

  private fun getPublicWssClient(targetNetwork: Network?): OkHttpClient {
    if (targetNetwork == null) return publicWssDefaultClient
    val handle = try { targetNetwork.networkHandle } catch (_: Exception) { -1L }
    synchronized(networkBoundClientLock) {
      val existing = cachedNetworkBoundClient
      if (existing != null && handle != -1L && cachedNetworkBoundClientHandle == handle) {
        return existing
      }
      shutdownOkHttpClientSafely(existing)
      val fresh = buildResilientOkHttpClient(targetNetwork, allowCustomSelfSignedTls = false)
      cachedNetworkBoundClientHandle = handle
      cachedNetworkBoundClient = fresh
      return fresh
    }
  }

  private fun evictAllHttpConnectionPools() {
    try { sharedOkHttpConnectionPool.evictAll() } catch (_: Exception) {}
    synchronized(networkBoundClientLock) {
      shutdownOkHttpClientSafely(cachedNetworkBoundClient)
      cachedNetworkBoundClientHandle = -1L
      cachedNetworkBoundClient = null
    }
  }

  fun trimIdleNetworkPools() {
    // Pro 47: Очищаем ТОЛЬКО общий пул соединений и кэшированный network-bound клиент —
    // НИКОГДА не обращаемся к lazy vpsHttpClient/publicWssDefaultClient при onLowMemory!
    try { sharedOkHttpConnectionPool.evictAll() } catch (_: Exception) {}
    synchronized(networkBoundClientLock) {
      try { cachedNetworkBoundClient?.connectionPool?.evictAll() } catch (_: Exception) {}
    }
  }

  fun getConnectedWanSummary(): String {
    val labels = LinkedHashSet<String>()
    if (vpsEnabled && vpsConnected) labels.add("VPS")
    for (lbl in activeWssBrokerLabels.values) labels.add(lbl)
    for (lbl in activeTcpBrokerLabels.values) labels.add(lbl)
    return if (labels.isEmpty()) activeP2pBrokerHost else labels.joinToString(", ")
  }

  fun getConnectedChildWanSummary(): String {
    val labels = activeChildCompatibleBrokerLabels()
    return if (labels.isEmpty()) "НЕТ (EMQX/HiveMQ не подключены)" else labels.joinToString(", ")
  }

  fun getPrimaryActiveBrokerLabel(): String {
    val labels = activeChildCompatibleBrokerLabels().toList()
    return selectBestSingleChannelBroker(labels, pcCompatibleOnly = true) ?: "NONE"
  }

  fun isChildLanServerActive(): Boolean = childTcpServerRunning.get() && childServerSocket != null

  private val cloudPreferredBrokerByChild = ConcurrentHashMap<Long, String>()

  /**
   * Pro 16 Broker Rendezvous (Parent side):
   * Получает из Firebase Firestore точный P2P/MQTT брокер и локальный LAN IP, на котором сейчас
   * находится телефон ребёнка, и автоматически выравнивает родительское подключение на тот же сервер.
   */
  fun applyCloudBrokerRendezvous(
    childId: Long,
    brokerLabel: String,
    lanIp: String,
    lanPort: Int,
    updatedAtMs: Long
  ) {
    if (currentRole == "CHILD") return
    val cleanBroker = brokerLabel.trim()
    val cleanLan = lanIp.trim()
    val now = System.currentTimeMillis()
    val isFresh = updatedAtMs <= 0L || (now - updatedAtMs) <= 20L * 60_000L

    if (cleanBroker.isNotBlank() && !cleanBroker.equals("NONE", ignoreCase = true)) {
      cloudPreferredBrokerByChild[childId] = cleanBroker
      val wantedFamily = brokerFamilyOf(cleanBroker)
      val parentHasWanted = activeChildCompatibleBrokerLabels().any { brokerFamilyOf(it) == wantedFamily }
      if (isFresh && !parentHasWanted && isChildCompatibleBrokerLabel(cleanBroker)) {
        Log.i(TAG, "Cloud rendezvous: Child #$childId is on $cleanBroker, waking parent broker reconnect")
        signalNetworkWake()
      }
    }
    if (isFresh && cleanLan.isNotBlank() && lanPort > 0 && cleanLan != getLocalIpv4Address() &&
        !cleanLan.startsWith("127.") && !cleanLan.startsWith("0.")) {
      val knownLan = childLanIps[childId]
      if (knownLan != cleanLan || !_status.value.isLanSocketConnected) {
        childLanIps[childId] = cleanLan
        connectToChildLanIp(cleanLan, childId)
      }
    }
  }

  @Volatile
  private var lastPairLookupChildPongMs: Long = 0L

  internal fun shouldSendWakeBrokerCommand(
    commandType: String,
    payload: String,
    parentBroker: String,
    childBroker: String,
    isChildOnline: Boolean
  ): Boolean {
    val cleanCmd = commandType.trim().uppercase()
    val cleanPayload = payload.trim().uppercase()
    val isWakeOrStreamCmd = cleanCmd == "START_LIVE_STREAM" ||
      cleanCmd == "TAKE_SCREENSHOT" ||
      (cleanCmd == "PING" && (cleanPayload == "WAKE" || cleanPayload == "WAKE_CONFIRM")) ||
      cleanCmd == "PARENT_SESSION_START"
    if (!isWakeOrStreamCmd) return false
    val cleanParentBroker = parentBroker.trim()
    if (cleanParentBroker.isBlank() || cleanParentBroker.equals("NONE", ignoreCase = true)) return false
    if (!isChildOnline) return true
    val cleanChildBroker = childBroker.trim()
    if (cleanChildBroker.isBlank() || cleanChildBroker.equals("NONE", ignoreCase = true)) return true
    return brokerFamilyOf(cleanChildBroker) != brokerFamilyOf(cleanParentBroker)
  }

  internal fun shouldWakeP2pForCloudCommand(
    command: String,
    payload: String,
    wanHealthy: Boolean
  ): Boolean {
    val cleanCmd = command.trim().uppercase()
    val cleanPayload = payload.trim().uppercase()
    if (cleanCmd == "WAKE_P2P_BROKER" || cleanCmd == "PARENT_SESSION_START") return true
    if (cleanCmd == "PING") {
      if (cleanPayload == "WAKE" || cleanPayload == "WAKE_CONFIRM" || cleanPayload == "CHECK") return true
      return !wanHealthy
    }
    return false
  }

  internal fun shouldReplyToPairLookupOnChild(
    role: String,
    requestedPairingCode: String,
    boundPairingCode: String
  ): Boolean {
    if (!role.trim().equals("CHILD", ignoreCase = true)) return false
    val reqCode = normalizePairingCode(requestedPairingCode)
    val myCode = normalizePairingCode(boundPairingCode)
    if (reqCode.length < 6 || myCode.length < 6) return true
    return reqCode == myCode
  }

  /**
   * Pro 19 Wake-Up Engine (Child side):
   * Полное пробуждение сети ребёнка по сигналу из Firebase Firestore (`WAKE_P2P_BROKER`, `PING(WAKE)`, `PARENT_SESSION_START`):
   * 1) Поднимает P2P-движок, LAN TCP-сервер, UDP-маяк и Foreground-службу (если MIUI её выгрузила).
   * 2) Если MQTT/P2P сейчас спит или не здоров — мгновенно подтверждает онлайн-пульс в Firebase (<1с),
   *    затем проверяет сокеты на зомби и дожидается реального CONNACK (`probeOrReconnectWanForWake`).
   * 3) После восстановления P2P отправляет живой `CHILD_PONG` (и по MQTT, и в Firebase с новым `activeBroker` / `activeLanIp`).
   */
  suspend fun wakeChildNetworkAndRespondFromCloud(
    context: android.content.Context,
    childId: Long,
    rawPairingCode: String = "",
    preferredBrokerLabel: String = "",
    triggerReason: String = "FIREBASE_WAKE"
  ) {
    val appCtx = context.applicationContext
    if (appContext == null) appContext = appCtx
    val bootCfg = com.example.util.BootPrefs.load(appCtx)
    if (bootCfg.role != "CHILD" && currentRole != "CHILD") return

    val cid = resolveChildCommandTargetId(childId, thisDeviceBoundChildId.takeIf { it > 0L } ?: bootCfg.childId)
    val code = rawPairingCode.ifBlank { bootCfg.pairingCode }.ifBlank { thisDeviceBoundPairingCode }
    if (code.length >= 6) {
      updateBoundPairingCode(code)
    }
    if (currentRole != "CHILD") {
      startEngine("CHILD", cid)
    }
    if (!com.example.service.KidsGuardBackgroundService.isRunning) {
      com.example.service.KidsGuardBackgroundService.start(appCtx, cid, enableProjectionFgs = false)
    }
    startChildTcpServerIfNeeded()
    sendSingleChildLanBeaconNow()

    val wanted = preferredBrokerLabel.trim()
    val wantedFamily = if (wanted.isNotBlank() && !wanted.equals("NONE", ignoreCase = true)) brokerFamilyOf(wanted) else ""
    val alreadyOnWanted = if (wantedFamily.isNotBlank()) {
      activeChildCompatibleBrokerLabels().any { brokerFamilyOf(it) == wantedFamily }
    } else {
      hasAnyChildCompatibleWanConnected()
    }
    val healthyNow = alreadyOnWanted && hasHealthyLiveWan(maxSilentMs = 45_000L)
    Log.i(TAG, "Cloud wake ($triggerReason): wanted='$wanted', alreadyOnWanted=$alreadyOnWanted, healthyNow=$healthyNow")

    if (!healthyNow) {
      // Мгновенно отвечаем в Firebase, чтобы родитель увидел ребёнка ОНЛАЙН за <1с даже пока MQTT переподключается
      try {
        FirestoreCloudBridge.publishConfirmedChildPulse(
          context = appCtx,
          childId = cid,
          rawPairingCode = code,
          pulseSource = triggerReason,
          skipCommandDrain = true
        )
      } catch (_: Exception) {}

      if (childNetworkAllowed()) {
        probeOrReconnectWanForWake(
          forceResetFirst = !alreadyOnWanted && !hasHealthyLiveWan(maxSilentMs = 45_000L),
          maxProbeWaitMs = 2_000L,
          maxReconnectWaitMs = 6_500L
        )
      }
    }

    // Публикуем живой CHILD_PONG по P2P/MQTT + актуальный activeBroker/activeLanIp в Firebase
    RealtimeCloudRelay.publishChildPong(cid)
  }

  /**
   * Pro 16/19 Broker Rendezvous (Child side):
   * Обратная совместимость для вызовов пробуждения брокера без контекста.
   */
  fun handleParentWakeBrokerRequest(preferredBrokerLabel: String) {
    val ctx = appContext
    if (ctx != null) {
      val cid = thisDeviceBoundChildId.takeIf { it > 0L } ?: 1L
      scope.launch {
        wakeChildNetworkAndRespondFromCloud(
          context = ctx,
          childId = cid,
          rawPairingCode = thisDeviceBoundPairingCode,
          preferredBrokerLabel = preferredBrokerLabel,
          triggerReason = "WAKE_BROKER"
        )
      }
      return
    }
    if (currentRole != "CHILD") return
    val wanted = preferredBrokerLabel.trim()
    val wantedFamily = if (wanted.isNotBlank()) brokerFamilyOf(wanted) else ""
    val alreadyOnWanted = if (wantedFamily.isNotBlank()) {
      activeChildCompatibleBrokerLabels().any { brokerFamilyOf(it) == wantedFamily }
    } else {
      hasAnyChildCompatibleWanConnected()
    }
    Log.i(TAG, "Received WAKE_P2P_BROKER from Firebase (wanted='$wanted', alreadyConnected=$alreadyOnWanted)")
    if (!alreadyOnWanted) {
      signalNetworkWake()
    }
  }

  fun isVpsRelayConnected(): Boolean = vpsEnabled && vpsConnected

  fun isVpsRelayEnabled(): Boolean = vpsEnabled

  fun getVpsRelayHostLabel(): String = if (vpsHost.isNotBlank()) "$vpsHost:$vpsPort" else ""

  /**
   * Строгий приоритет отображения и выбора активного канала связи:
   * 1) ☁️ VPS (если включён и подключён)
   * 2) 🟢 LAN (если устройства в одной локальной сети Wi-Fi)
   * 3) 🌐 P2P Воркеры (резервный облачный канал broker.emqx.io / broker.hivemq.com)
   */
  fun computeActiveTransportLabel(
    lanConnectedOverride: Boolean? = null,
    globalConnectedOverride: Boolean? = null
  ): String {
    val cur = _status.value
    val lanConn = lanConnectedOverride ?: (cur.isLanSocketConnected || connectedParentClients.isNotEmpty())
    val globalConn = globalConnectedOverride ?: (cur.isGlobalTcpSocketConnected || globalTcpOuts.isNotEmpty() || publicWssSockets.isNotEmpty())
    val lanIp = cur.childLanIp.ifBlank { cur.localDeviceIp.ifBlank { getLocalIpv4Address() } }
    val wanCount = activeWssBrokerLabels.size + activeTcpBrokerLabels.size
    val wanSummary = getConnectedWanSummary()
    return when {
      vpsEnabled && vpsConnected ->
        if (lanConn) "☁️ Канал связи: VPS ($vpsHost:$vpsPort) + 🟢 LAN ($lanIp)"
        else "☁️ Канал связи: VPS ($vpsHost:$vpsPort)"
      lanConn ->
        if (globalConn && wanCount > 0) "🟢 LAN ($lanIp) + 🌐 WAN ($wanCount: $wanSummary)"
        else "🟢 Канал связи: LAN ($lanIp:$TCP_PORT)"
      globalConn ->
        if (wanCount > 0) "🌐 Канал связи: P2P ($wanCount: $wanSummary)"
        else "🌐 Канал связи: P2P Воркеры ($activeP2pBrokerHost)"
      vpsEnabled && vpsConnecting ->
        "⏳ Подключение к VPS ($vpsHost:$vpsPort) • резерв LAN / P2P..."
      else ->
        "⏳ Подключение канала связи (EMQX / HiveMQ / LAN)..."
    }
  }

  // --- Честный сетевой режим «Только Wi-Fi» vs «Wi-Fi + 4G» ---
  // v3.3.37 Pro 1: По умолчанию 4G/LTE разрешён, чтобы ребёнок не уходил в постоянный офлайн
  // вне домашнего Wi-Fi (родитель всегда может переключить обратно на «Только Wi-Fi»).
  @Volatile
  private var allowMobileData = false

  @Volatile
  private var hasWifi = false

  @Volatile
  private var hasValidatedWifi = false

  @Volatile
  private var hasCellular = false

  @Volatile
  private var hasAnyNetwork = false

  @Volatile
  private var hasValidatedAny = false

  @Volatile
  private var lastActiveNetworkHandle: Long = -1L

  @Volatile
  private var lastWifiNetworkHandle: Long = -1L

  @Volatile
  private var lastKnownWifiIp: String = ""

  private var networkMonitorCallback: ConnectivityManager.NetworkCallback? = null
  private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null
  @Volatile private var lastUnhealthyResetTriggerMs: Long = 0L

  @Volatile
  private var isStarted = false

  @Volatile
  var currentRole: String = "PARENT"

  @Volatile
  var thisDeviceBoundChildId: Long = 0L

  @Volatile
  var thisDeviceBoundPairingCode: String = ""

  @Volatile
  var appContext: android.content.Context? = null

  // Tracks when a Parent app was last actively connected (viewing child profile via LAN or Cloud)
  @Volatile
  private var lastParentPresenceTimestampMs: Long = 0L
  // Pro.93: Согласовано с редким PING родителя раз в 60 с (запас 2.6x, статус не мигает в Оффлайн)
  internal const val PARENT_PRESENCE_TIMEOUT_MS = 420_000L

  fun normalizePairingCode(raw: String?): String {
    return raw.orEmpty().replace("-", "").replace(" ", "").trim().uppercase()
  }

  fun updateBoundPairingCode(code: String?) {
    val clean = normalizePairingCode(code)
    if (clean.length >= 6) {
      val changed = thisDeviceBoundPairingCode != clean
      thisDeviceBoundPairingCode = clean
      if (changed && currentRole == "CHILD") {
        resubscribeChildExactTopics()
      }
    }
  }

  // Отдельный сигнал «родитель открыл карту»: только тогда ребёнку нужен
  // высокоточный GPS. Обычное присутствие родителя (дашборд/чат) — ещё не повод
  // жечь GNSS-радио каждые 12 секунд.
  @Volatile
  private var lastParentMapViewMs: Long = 0L

  fun isParentMapViewing(): Boolean {
    if (currentRole != "CHILD") return false
    val ts = lastParentMapViewMs
    return ts > 0L && (System.currentTimeMillis() - ts) in 0..60_000L
  }

  /**
   * Returns true ONLY if the Parent app is actively connected (either via direct LAN socket
   * or via a recent Parent heartbeat/command within the last 95 seconds).
   * When false on the Child device, real-time network packets are suppressed to save battery,
   * and all events are cached locally in SQLite until the Parent reconnects.
   */
  fun isParentActivelyConnected(): Boolean {
    if (currentRole != "CHILD") return true
    if (connectedParentClients.isNotEmpty() || _status.value.isLanSocketConnected) return true
    val elapsed = System.currentTimeMillis() - lastParentPresenceTimestampMs
    return lastParentPresenceTimestampMs > 0L && elapsed in 0..PARENT_PRESENCE_TIMEOUT_MS
  }

  /** PARENT_SESSION_START/STOP: только отмечаем присутствие. Сокет НЕ блокируем. */
  fun setParentSessionActive(active: Boolean) {
    if (active) lastParentPresenceTimestampMs = System.currentTimeMillis()
  }

  /**
   * Marks the Parent app as actively connected and triggers a bulk SQLite store-and-forward flush
   * if transitioning from offline to online on the Child device.
   */
  fun markParentPresenceActive(childId: Long = 0L) {
    val wasOffline = !isParentActivelyConnected()
    lastParentPresenceTimestampMs = System.currentTimeMillis()
    if (wasOffline && currentRole == "CHILD") {
      val ctx = appContext ?: return
      val targetId = if (childId > 0L) childId else (thisDeviceBoundChildId.takeIf { it > 0L } ?: 1L)
      scope.launch {
        try {
          // Тяжёлую выгрузку оффлайн-истории делаем автоматически ТОЛЬКО при включённом
          // экране ребёнка. При чёрном экране отвечаем лишь коротким PONG + батареей;
          // полную синхронизацию родитель запускает вручную (REQUEST_OFFLINE_SYNC).
          if (com.example.util.DeviceUsageTracker.isInteractive(ctx)) {
            OfflineStoreAndForwardManager.flushUnsyncedHistoryToParent(ctx, targetId)
          }
          val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
          val child = dao.getChildByIdOnce(targetId)
          if (child != null) {
            val realBatt = com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(ctx)
            val updated = if (realBatt in 1..100) child.copy(batteryLevel = realBatt) else child
            dao.updateChild(updated)
            RealtimeCloudRelay.publishChildProfile(updated, isChildDevice = true)
            val installedPkgSet = com.example.util.DeviceAppsProvider.getInstalledPackageSet(ctx)
            val rawApps = dao.getAppsForChildOnce(targetId)
            val verifiedChildApps = if (installedPkgSet.isNotEmpty()) {
              rawApps.filter { it.packageName.trim().lowercase() in installedPkgSet }
            } else {
              rawApps
            }
            if (verifiedChildApps.size != rawApps.size && verifiedChildApps.isNotEmpty()) {
              dao.replaceChildAppsStrictlyFromRemote(targetId, verifiedChildApps)
            }
            if (verifiedChildApps.isNotEmpty()) {
              RealtimeCloudRelay.publishChildApps(targetId, verifiedChildApps)
            }
          }
        } catch (_: Exception) {}
      }
    }
  }

  fun getLatestDirectFrameForChild(childId: Long): Triple<String, String, Long>? {
    val now = System.currentTimeMillis()
    val map = _framesByChild.value
    val canonId = RealtimeCloudRelay.resolveCanonicalChildId(childId)
    val direct = map[childId]?.takeIf { it.second.isNotBlank() }
      ?: map[canonId]?.takeIf { it.second.isNotBlank() }
      ?: map.values.filter { it.second.isNotBlank() }.maxByOrNull { it.third }
      ?: map[childId]
      ?: map[canonId]
      ?: map.values.maxByOrNull { it.third }
      ?: return null
    // Сохраняем последний принятый снимок экрана видимым до прихода следующего реального кадра (до 24 часов),
    // чтобы картинка НИКОГДА не исчезала и не сбрасывалась на показ только названия активного окна!
    return if (direct.second.isNotBlank() && kotlin.math.abs(now - direct.third) > 86_400_000L) {
      Triple(direct.first, "", direct.third)
    } else {
      direct
    }
  }

  fun clearRetainedTopic(topic: String) {
    clearRetainedTopicOnBrokers(topic)
  }

  private fun clearRetainedTopicOnBrokers(topic: String) {
    retainedPacketsOutbox.remove(topic)
    try {
      val body = ByteArrayOutputStream()
      writeUtf8String(body, topic)
      val bodyBytes = body.toByteArray()
      val pkt = ByteArrayOutputStream()
      pkt.write(0x31) // PUBLISH with retain=1 and 0-byte payload deletes retained message on MQTT broker
      encodeRemainingLength(pkt, bodyBytes.size)
      pkt.write(bodyBytes)
      val packetBytes = pkt.toByteArray()
      if (vpsEnabled && vpsConnected) {
        try { vpsWebSocket?.send(ByteString.of(*packetBytes)) } catch (_: Exception) {}
      }
      for (ws in publicWssSockets.toList()) {
        try { ws.send(ByteString.of(*packetBytes)) } catch (_: Exception) {}
      }
      for (out in globalTcpOuts.toList()) {
        scope.launch {
          try {
            synchronized(out) {
              out.write(packetBytes)
              out.flush()
            }
          } catch (_: Exception) {}
        }
      }
    } catch (_: Exception) {}
  }

  fun clearDirectFrameForChild(childId: Long) {
    val currentMap = _framesByChild.value.toMutableMap()
    currentMap.remove(childId)
    _framesByChild.value = currentMap
    childLanIps.remove(childId)
    // Стираем старый retained-кадр с брокера настоящим пустым (0 байт) retained-пакетом MQTT 0x31
    val cid = if (childId > 0) childId else 1L
    clearRetainedTopicOnBrokers("$TOPIC_SCREEN/$cid")
  }

  fun clearAllFrames() {
    _framesByChild.value = emptyMap()
    childLanIps.clear()
  }

  /** Wi-Fi сеть телефона: LAN-сокеты и UDP-обнаружение должны идти по Wi-Fi,
   *  даже если мобильный интернет выбран системой сетью по умолчанию. */
  private fun wifiNetwork(): android.net.Network? {
    val ctx = appContext ?: return null
    val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
      as? android.net.ConnectivityManager ?: return null
    return cm.allNetworks.firstOrNull { n ->
      cm.getNetworkCapabilities(n)
        ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
    }
  }

  private fun wifiIpv4(): String? {
    val ctx = appContext ?: return null
    val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
      as? android.net.ConnectivityManager ?: return null
    val net = wifiNetwork() ?: return null
    val lp = cm.getLinkProperties(net) ?: return null
    return lp.linkAddresses
      .map { it.address }
      .filterIsInstance<Inet4Address>()
      .firstOrNull { !it.isLoopbackAddress }
      ?.hostAddress
  }

  /** Wi-Fi сеть с приоритетом NET_CAPABILITY_VALIDATED (реальный выход в интернет). */
  private fun currentWifiNetwork(): Network? {
    val ctx = appContext ?: return null
    val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
      as? ConnectivityManager ?: return null
    // 1. Приоритет — текущая активная сеть, если это валидированный Wi-Fi
    val active = cm.activeNetwork
    if (active != null) {
      val activeCaps = cm.getNetworkCapabilities(active)
      if (activeCaps != null &&
        activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
        activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
      ) {
        return active
      }
    }
    // 2. Иначе ищем любой валидированный Wi-Fi среди всех сетей
    val all = cm.allNetworks
    val validatedWifi = all.firstOrNull { n ->
      val caps = cm.getNetworkCapabilities(n) ?: return@firstOrNull false
      caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
    if (validatedWifi != null) return validatedWifi
    // 3. Фолбэк — Wi-Fi с NET_CAPABILITY_INTERNET (пока системная проверка ещё завершается)
    if (active != null) {
      val activeCaps = cm.getNetworkCapabilities(active)
      if (activeCaps != null &&
        activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
        activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
      ) {
        return active
      }
    }
    return all.firstOrNull { n ->
      val caps = cm.getNetworkCapabilities(n) ?: return@firstOrNull false
      caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
  }

  /**
   * Актуальная интернет-сеть ОС (с приоритетом активной валидированной сети Wi-Fi/4G).
   * Используется после долгого офлайна, чтобы новые TCP/WSS сокеты и DNS шли строго по свежему маршруту.
   */
  private fun currentActiveInternetNetwork(): Network? {
    val ctx = appContext ?: return null
    val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
      as? ConnectivityManager ?: return null
    val active = cm.activeNetwork
    if (active != null) {
      val caps = cm.getNetworkCapabilities(active)
      if (caps != null &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
      ) {
        return active
      }
    }
    val all = cm.allNetworks
    val anyValidated = all.firstOrNull { n ->
      val caps = cm.getNetworkCapabilities(n) ?: return@firstOrNull false
      caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
    if (anyValidated != null) return anyValidated
    if (active != null) {
      val caps = cm.getNetworkCapabilities(active)
      if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
        return active
      }
    }
    return all.firstOrNull { n ->
      val caps = cm.getNetworkCapabilities(n) ?: return@firstOrNull false
      caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
  }

  private fun refreshNetworkState() {
    val ctx = appContext ?: return
    val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
      as? ConnectivityManager ?: return
    var wifi = false
    var validWifi = false
    var cell = false
    var vpn = false
    var validAny = false
    val networks = LinkedHashSet<Network>()
    cm.activeNetwork?.let { networks.add(it) }
    for (n in cm.allNetworks) networks.add(n)
    for (n in networks) {
      val caps = cm.getNetworkCapabilities(n) ?: continue
      if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
      val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
      if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
        wifi = true
        if (isValidated) validWifi = true
      }
      if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) cell = true
      if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) vpn = true
      if (isValidated) validAny = true
    }
    hasWifi = wifi
    hasValidatedWifi = validWifi
    hasCellular = cell || vpn
    hasAnyNetwork = wifi || cell || vpn
    hasValidatedAny = validAny
  }

  /**
   * True, если внешним релеям сейчас разрешено и есть смысл подключаться.
   * Для ребёнка в режиме «Только Wi-Fi» требует наличие Wi-Fi.
   * При полном отсутствии сети возвращает false (циклы тихо спят без нагрузки на MIUI/Doze!).
   */
  fun childNetworkAllowed(): Boolean {
    refreshNetworkState()
    if (currentRole != "CHILD") return hasAnyNetwork
    if (allowMobileData) return hasAnyNetwork
    return hasWifi
  }

  fun isChildNetworkAllowedNow(): Boolean = childNetworkAllowed()

  fun getActiveNetworkTypeLabel(): String {
    refreshNetworkState()
    return when {
      hasWifi -> "WIFI"
      hasCellular -> "CELLULAR"
      else -> "NONE"
    }
  }

  /** Мгновенно будит все спящие сетевые циклы (TCP + WSS) без создания дублирующих корутин. */
  private fun signalNetworkWake() {
    networkEpoch.incrementAndGet()
    val fresh = kotlinx.coroutines.CompletableDeferred<Unit>()
    val prev = networkWakeSignal.getAndSet(fresh)
    prev.complete(Unit)
  }

  internal fun shouldReturnImmediatelyForEpoch(observedEpoch: Long, currentEpoch: Long): Boolean {
    return observedEpoch >= 0L && currentEpoch != observedEpoch
  }

  private suspend fun awaitNetworkWakeOrDelay(timeoutMs: Long, observedEpoch: Long = -1L) {
    if (shouldReturnImmediatelyForEpoch(observedEpoch, networkEpoch.get())) return
    val sig = networkWakeSignal.get()
    if (shouldReturnImmediatelyForEpoch(observedEpoch, networkEpoch.get())) return
    kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
      sig.await()
    }
  }

  /** Будит блокирующее чтение глобального сокета — цикл тут же переподключится. */
  private fun wakeGlobalTcp() {
    for (s in globalSockets.toList()) {
      try { s.close() } catch (_: Exception) {}
    }
    signalNetworkWake()
  }

  /** Закрывает зависшие LAN-сокеты (например, при уходе в другую подсеть). */
  private fun closeAllLanSockets() {
    try { parentClientSocket?.close() } catch (_: Exception) {}
    parentClientSocket = null
    parentSocketWriter = null
    for (sock in connectedParentClientSockets.toList()) {
      try { sock.close() } catch (_: Exception) {}
    }
    connectedParentClientSockets.clear()
    connectedParentClients.clear()
    lastLanConnectAttemptByIp.clear()
    _status.value = _status.value.copy(
      isLanSocketConnected = false,
      localDeviceIp = getLocalIpv4Address(),
      activeTransportLabel = computeActiveTransportLabel(lanConnectedOverride = false)
    )
  }

  internal fun shouldPreserveHealthyLanOnTransportReset(
    reason: String,
    hasWifiNow: Boolean,
    isLanConnectedNow: Boolean
  ): Boolean {
    if (!hasWifiNow || !isLanConnectedNow) return false
    val r = reason.trim().lowercase()
    if (r.contains("lost") || r.contains("link_ip_changed") || r.contains("switched") ||
      r.contains("allowmobiledata") || r == "manual"
    ) {
      return false
    }
    return true
  }

  internal fun isRejectedNonChildLanIpFresh(
    rejectedAtMs: Long,
    nowMs: Long,
    ttlMs: Long = 30L * 60_000L
  ): Boolean {
    if (rejectedAtMs <= 0L) return false
    val elapsed = nowMs - rejectedAtMs
    return elapsed in 0L until ttlMs
  }

  internal fun shouldDebounceTransportReset(
    reason: String,
    nowMs: Long,
    lastResetMs: Long,
    hasHealthyWan: Boolean,
    cooldownMs: Long = 3_500L
  ): Boolean {
    if (lastResetMs <= 0L) return false
    val elapsed = nowMs - lastResetMs
    if (elapsed !in 0L until cooldownMs) return false
    val lower = reason.trim().lowercase()
    // Никогда не подавляем потерю сети, ручной сброс или явную смену режима 4G
    if (lower.contains("lost") || lower == "manual" || lower.startsWith("allowmobiledata=")) {
      return false
    }
    // Подавляем каскад net_avail -> default_net -> validated_transition -> link_ip_changed в пределах 3.5с
    val isCascadeEvent = lower.startsWith("net_avail") ||
      lower.startsWith("default_net") ||
      lower == "validated_transition" ||
      lower == "link_ip_changed"
    return isCascadeEvent || (hasHealthyWan && lower == "validated_transition")
  }

  /**
   * Полный чистый сброс транспортов (TCP:1883, WSS:443/8084/8884, VPS и при смене Wi-Fi — LAN).
   * Pro 20: Живой проверенный LAN-сокет в текущей Wi-Fi подсети НЕ рвётся при обычном переподключении WAN/MQTT!
   * Pro 28 (Bug #3): Расширенный анти-дребезг (3.5с) гасит каскадные сбросы net_avail/default_net/validated_transition.
   */
  fun forceResetAllTransports(reason: String = "manual") {
    val now = System.currentTimeMillis()
    if (shouldDebounceTransportReset(
        reason = reason,
        nowMs = now,
        lastResetMs = lastForceResetAtMs,
        hasHealthyWan = hasHealthyLiveWan()
      )
    ) {
      signalNetworkWake()
      return
    }
    lastForceResetAtMs = now
    Log.d(TAG, "forceResetAllTransports(reason=$reason, role=$currentRole)")
    // Очищаем все пулы OkHttp и кэш сетевых клиентов, чтобы после 2-12ч офлайна взять новый Network + свежий DNS!
    evictAllHttpConnectionPools()

    // v3.3.37 Pro 7: Всегда освобождаем аренду WAN-канала ребёнка при сбросе транспортов,
    // чтобы возврат из офлайна в домашний Wi-Fi никогда не упирался в залипший lease!
    synchronized(childWanLeaseLock) {
      activeChildWanLeaseOwner = null
      activeChildWanLeasePriority = Int.MAX_VALUE
      activeChildWanLeaseAcquiredMs = 0L
    }

    for (s in globalSockets.toList()) {
      try { s.close() } catch (_: Exception) {}
    }
    globalSockets.clear()
    globalTcpOuts.clear()
    activeTcpBrokerLabels.clear()

    for (ws in publicWssSockets.toList()) {
      try { ws.cancel() } catch (_: Exception) {}
    }
    for (ws in publicWssActiveByUrl.values.toList()) {
      try { ws.cancel() } catch (_: Exception) {}
    }
    publicWssSockets.clear()
    activeWssBrokerLabels.clear()
    publicWssActiveByUrl.clear()
    lastInboundByBrokerLabel.clear()
    synchronized(childWanLeaseLock) {
      activeChildWanLeaseOwner = null
      activeChildWanLeasePriority = Int.MAX_VALUE
      activeChildWanLeaseAcquiredMs = 0L
      activeChildFamilyLeaseOwner.clear()
      activeChildFamilyLeaseAcquiredMs.clear()
    }

    val lanAliveNow = _status.value.isLanSocketConnected &&
      (parentClientSocket?.let { it.isConnected && !it.isClosed } == true || connectedParentClients.isNotEmpty())
    val preserveLan = shouldPreserveHealthyLanOnTransportReset(reason, hasWifi, lanAliveNow)
    if (!preserveLan) {
      closeAllLanSockets()
      if (reason.contains("link_ip_changed") || reason.contains("switched") || reason.contains("lost")) {
        rejectedNonChildLanIps.clear()
      }
    }

    if (vpsEnabled) {
      try { vpsWebSocket?.cancel() } catch (_: Exception) {}
      vpsWebSocket = null
      try { vpsRawTcpSocket?.close() } catch (_: Exception) {}
      vpsRawTcpSocket = null
      vpsRawTcpOut = null
      vpsConnected = false
      vpsConnecting = false
    }

    _status.value = _status.value.copy(
      isLanSocketConnected = preserveLan,
      isGlobalTcpSocketConnected = false,
      localDeviceIp = getLocalIpv4Address(),
      activeTransportLabel = computeActiveTransportLabel(lanConnectedOverride = preserveLan, globalConnectedOverride = false)
    )

    signalNetworkWake()
    if (vpsEnabled && childNetworkAllowed()) {
      runVpsRelayLoop()
    }
  }

  /**
   * Если глобальный сокет, WSS или VPS не подключён — будим переподключение (без плодящихся циклов!),
   * а живые сокеты проверяем коротким PINGREQ. При forceHardReset=true полностью пересоздаём сокеты.
   */
  @Volatile
  private var lastAnyWanInboundMs: Long = 0L

  // v3.3.37 Pro 14: По-брокерный учёт последнего живого входящего пакета / PINGRESP.
  // Исключает маскировку мёртвых EMQX/HiveMQ живым Mosquitto на родителе и позволяет точечно сбрасывать зомби-сокеты!
  private val lastInboundByBrokerLabel = ConcurrentHashMap<String, Long>()

  @Volatile
  private var lastChildPongPublishedMs: Long = 0L

  @Volatile
  private var lastAutoOnlineAnnounceMs: Long = 0L

  fun markWanInboundNow(nowMs: Long = System.currentTimeMillis(), brokerLabel: String = "") {
    if (brokerLabel.isNotBlank()) {
      lastInboundByBrokerLabel[brokerLabel] = nowMs
      if (isChildCompatibleBrokerLabel(brokerLabel)) {
        lastAnyWanInboundMs = nowMs
      }
    } else {
      lastAnyWanInboundMs = nowMs
    }
  }

  fun markChildPongPublishedNow(nowMs: Long = System.currentTimeMillis()) {
    lastChildPongPublishedMs = nowMs
  }

  internal fun shouldAutoAnnounceChildOnlineOnConnect(
    role: String,
    childId: Long,
    lastAnnounceMs: Long,
    nowMs: Long,
    minIntervalMs: Long = 5_000L
  ): Boolean {
    if (role != "CHILD" || childId <= 0L) return false
    if (lastAnnounceMs <= 0L) return true
    val elapsed = nowMs - lastAnnounceMs
    return elapsed < 0L || elapsed >= minIntervalMs
  }

  private val lastAutoOnlineAnnounceByFamily = ConcurrentHashMap<String, Long>()

  private fun announceChildOnlineOnWanConnected(sourceLabel: String) {
    val cid = thisDeviceBoundChildId.takeIf { it > 0L }
      ?: appContext?.let { com.example.util.BootPrefs.load(it).childId.takeIf { id -> id > 0L } }
      ?: 1L
    val now = System.currentTimeMillis()
    val familyKey = brokerFamilyOf(sourceLabel).ifBlank { "DEFAULT" }
    val prevFamilyTs = lastAutoOnlineAnnounceByFamily[familyKey] ?: 0L
    if (!shouldAutoAnnounceChildOnlineOnConnect(currentRole, cid, prevFamilyTs, now)) {
      return
    }
    lastAutoOnlineAnnounceByFamily[familyKey] = now
    lastAutoOnlineAnnounceMs = now
    scope.launch {
      try {
        delay(350L)
        if (currentRole == "CHILD" && hasAnyChildCompatibleWanConnected()) {
          RealtimeCloudRelay.hydrateCacheFromLocalDbIfEmpty()
          RealtimeCloudRelay.publishChildPong(cid)
          appContext?.let { ctx ->
            val pCode = com.example.util.BootPrefs.getPairingCode(ctx)
            if (pCode.isNotBlank()) {
              FirestoreCloudBridge.publishChildBrokerOrLockUpdateAsync(
                context = ctx,
                childId = cid,
                rawPairingCode = pCode,
                source = "BROKER_CONNECTED"
              )
            }
          }
          Log.d(TAG, "Auto-announced CHILD_PONG + Firebase broker on $sourceLabel ($familyKey) connect (childId=$cid)")
        }
      } catch (_: Exception) {}
    }
  }

  internal fun isWanConnectionHealthy(
    hasOpenSocket: Boolean,
    lastInboundMs: Long,
    nowMs: Long,
    maxSilentMs: Long = 95_000L
  ): Boolean {
    if (!hasOpenSocket) return false
    if (lastInboundMs <= 0L) return false
    val silentMs = nowMs - lastInboundMs
    return silentMs in 0L..maxSilentMs
  }

  /**
   * v3.3.37 Pro 14: По-брокерная проверка здоровья child-совместимых WAN-каналов (EMQX / HiveMQ / VPS).
   * Mosquitto:1883 полностью игнорируется и никогда не маскирует зависшие EMQX/HiveMQ!
   */
  internal fun isAnyChildCompatibleBrokerHealthy(
    connectedLabels: Collection<String>,
    lastInboundByLabel: Map<String, Long>,
    nowMs: Long,
    maxSilentMs: Long = 95_000L
  ): Boolean {
    for (lbl in connectedLabels) {
      if (!isChildCompatibleBrokerLabel(lbl)) continue
      val lastRx = lastInboundByLabel[lbl] ?: 0L
      if (lastRx > 0L && (nowMs - lastRx) in 0L..maxSilentMs) return true
    }
    return false
  }

  /**
   * Возвращает список подключённых child-совместимых брокеров, которые НЕ ответили на PINGREQ
   * с момента pingSentAtMs (индивидуальное обнаружение «зомби-сокетов» без маскировки другими брокерами).
   */
  internal fun findSilentChildCompatibleBrokers(
    connectedLabels: Collection<String>,
    lastInboundByLabel: Map<String, Long>,
    pingSentAtMs: Long
  ): List<String> {
    if (pingSentAtMs <= 0L) return emptyList()
    return connectedLabels.filter { lbl ->
      isChildCompatibleBrokerLabel(lbl) && (lastInboundByLabel[lbl] ?: 0L) < pingSentAtMs
    }
  }

  internal fun resolveChildCommandTargetId(
    incomingChildId: Long,
    boundChildId: Long
  ): Long {
    return boundChildId.takeIf { it > 0L }
      ?: incomingChildId.takeIf { it > 0L }
      ?: 1L
  }

  /**
   * Pro 19: Прямая гарантированная обработка команд из Firebase Firestore на телефоне ребёнка.
   * Раньше здесь был только `_incomingCommandsFlow.tryEmit(...)` — если команда LOCK приходила
   * во время запуска сервисов или из Job/Watchdog/A11y до подписки observeRemoteCommands,
   * она помечалась ACKED в Firebase и бесследно терялась (экран ребёнка НЕ блокировался!).
   */
  fun dispatchCloudCommandToChild(
    childId: Long,
    command: String,
    payload: String,
    context: android.content.Context? = null
  ) {
    val cleanCmd = command.trim().uppercase()
    if (cleanCmd.isBlank()) return
    val ctx = context?.applicationContext ?: appContext
    if (ctx != null && appContext == null) {
      appContext = ctx
    }
    val cid = resolveChildCommandTargetId(childId, thisDeviceBoundChildId)
    val now = System.currentTimeMillis()
    markParentPresenceActive(cid)

    if (ctx != null) {
      scope.launch {
        try {
          when (cleanCmd) {
            "LOCK" -> {
              com.example.util.BootPrefs.saveDeviceLockState(ctx, true, updatedAtMs = now, updatedByRole = "PARENT")
              RealtimeCloudRelay.setLocalAuthoritativeLock(cid, true, now)
              applyImmediateLockOrUnlockIfChild(cid, true)
            }
            "UNLOCK" -> {
              com.example.util.BootPrefs.saveDeviceLockState(ctx, false, updatedAtMs = now, updatedByRole = "PARENT")
              RealtimeCloudRelay.setLocalAuthoritativeLock(cid, false, now)
              applyImmediateLockOrUnlockIfChild(cid, false)
            }
            "PING", "PARENT_SESSION_START" -> {
              if (shouldWakeP2pForCloudCommand(cleanCmd, payload, hasHealthyLiveWan(maxSilentMs = 45_000L))) {
                wakeChildNetworkAndRespondFromCloud(
                  context = ctx,
                  childId = cid,
                  rawPairingCode = thisDeviceBoundPairingCode,
                  preferredBrokerLabel = "",
                  triggerReason = if (cleanCmd == "PARENT_SESSION_START") "FIREBASE_SESSION" else "FIREBASE_PING_WAKE"
                )
              } else {
                RealtimeCloudRelay.publishChildPong(cid)
              }
            }
            "BLOCK_APP", "UNBLOCK_APP" -> {
              val pkg = payload.trim()
              if (pkg.isNotBlank()) {
                com.example.service.KidsGuardAccessibilityService.syncSinglePackageBlockState(
                  context = ctx,
                  packageName = pkg,
                  isBlocked = (cleanCmd == "BLOCK_APP")
                )
              }
            }
            "SET_PROTECT_SETTINGS" -> {
              val en = payload.trim().equals("ON", ignoreCase = true) || payload.trim() == "1" || payload.trim().equals("true", ignoreCase = true)
              com.example.util.BootPrefs.setProtectSettingsEnabled(ctx, en)
              RealtimeCloudRelay.publishChildPong(cid)
            }
            "SET_A11Y_SHIELD" -> {
              val en = payload.trim().equals("ON", ignoreCase = true) || payload.trim() == "1" || payload.trim().equals("true", ignoreCase = true)
              com.example.util.BootPrefs.setA11yTamperShieldEnabled(ctx, en)
              if (!en) {
                com.example.service.LockOverlayService.hideA11yTamperShield(ctx)
              }
              RealtimeCloudRelay.publishChildPong(cid)
            }
            "SET_DOH_BLOCK" -> {
              val en = payload.trim().equals("ON", ignoreCase = true) || payload.trim() == "1" || payload.trim().equals("true", ignoreCase = true)
              com.example.util.BootPrefs.setDohBlockEnabled(ctx, en)
              com.example.service.KidsGuardDnsFilterVpnService.dohBlockEnabledCache = en
              RealtimeCloudRelay.publishChildPong(cid)
            }
            "SET_SHADE_GUARD" -> {
              val en = payload.trim().equals("ON", ignoreCase = true) || payload.trim() == "1" || payload.trim().equals("true", ignoreCase = true)
              com.example.util.BootPrefs.setShadeGuardEnabled(ctx, en)
              RealtimeCloudRelay.publishChildPong(cid)
            }
            "SET_DNS_FILTER" -> {
              val en = payload.trim().equals("ON", ignoreCase = true) || payload.trim() == "1" || payload.trim().equals("true", ignoreCase = true)
              com.example.service.KidsGuardDnsFilterVpnService.applyEnabledState(ctx, en)
              RealtimeCloudRelay.publishChildPong(cid)
            }
            "SET_ALLOW_LOCAL_PIN" -> {
              val en = payload.trim().equals("ON", ignoreCase = true) || payload.trim() == "1" || payload.trim().equals("true", ignoreCase = true)
              com.example.util.BootPrefs.setAllowLocalPinUnlock(ctx, en)
              if (com.example.util.BootPrefs.isDeviceLocked(ctx)) {
                com.example.service.KidsGuardAccessibilityService.instance?.hideLockOverlay()
                com.example.util.DeviceTotalLockManager.enforceTotalLock(ctx, com.example.util.BootPrefs.getDeviceLockReason(ctx), persistToBootPrefs = false)
              }
              RealtimeCloudRelay.publishChildPong(cid)
            }
            "BLOCK_DOMAIN", "UNBLOCK_DOMAIN" -> {
              val dom = payload.trim()
              if (dom.isNotBlank()) {
                val blocked = (cleanCmd == "BLOCK_DOMAIN")
                com.example.util.BootPrefs.saveBlockedDomain(ctx, dom, blocked)
                com.example.service.KidsGuardAccessibilityService.instance?.setDomainBlockedImmediate(dom, blocked)
              }
            }
            "UPDATE_APP", "APP_UPDATE" -> {
              val targetVer = if (payload.contains("|")) payload.substringBefore("|").trim() else ""
              val rawUrl = if (payload.contains("|")) payload.substringAfter("|").trim() else payload.trim()
              val targetUrl = rawUrl.ifBlank { com.example.util.ApkUpdateInstaller.SHARED_APK_URL }
              com.example.util.ApkUpdateInstaller.downloadAndInstallLatestApk(
                context = ctx,
                customUrl = targetUrl,
                isSilentChildUpdate = true,
                targetChildId = cid,
                targetVersionOverride = targetVer
              )
            }
            "REQUEST_DEBUG_LOGS" -> {
              RealtimeCloudRelay.publishChildDebugLogs(
                childId = cid,
                fullDump = true,
                triggerReason = "Запрос лога от родителя (Firebase)"
              )
            }
          }
        } catch (e: Exception) {
          Log.w(TAG, "dispatchCloudCommandToChild($cleanCmd) warning: ${e.message}")
        }
      }
    }
    _incomingCommandsFlow.tryEmit(Triple(cid, cleanCmd, payload))
  }

  fun isRecentChildPongFresh(maxAgeMs: Long = 5L * 60L * 1000L): Boolean {
    if (FirestoreCloudBridge.isLastCloudPulseFresh(maxAgeMs)) return true
    val ts = lastChildPongPublishedMs
    if (ts <= 0L) return false
    val age = System.currentTimeMillis() - ts
    return age in 0L..maxAgeMs
  }

  internal fun isMqttSocketZombie(
    lastInboundMs: Long,
    pingSentAtMs: Long,
    nowMs: Long,
    timeoutMs: Long = 12_000L
  ): Boolean {
    if (pingSentAtMs <= 0L) return false
    if (lastInboundMs >= pingSentAtMs) return false
    return (nowMs - pingSentAtMs) >= timeoutMs
  }

  /**
   * v3.3.37 Pro 14: Точечный сброс только тех child-совместимых сокетов (EMQX/HiveMQ),
   * которые не ответили на PINGREQ с момента pingSentAtMs. Живые сокеты при этом не трогаем!
   */
  private fun pruneSilentChildCompatibleSockets(pingSentAtMs: Long): Int {
    val silentLabels = findSilentChildCompatibleBrokers(
      connectedLabels = activeChildCompatibleBrokerLabels(),
      lastInboundByLabel = lastInboundByBrokerLabel,
      pingSentAtMs = pingSentAtMs
    ).toSet()
    if (silentLabels.isEmpty()) return 0
    var pruned = 0
    for ((ws, lbl) in activeWssBrokerLabels.entries.toList()) {
      if (lbl in silentLabels) {
        publicWssSockets.remove(ws)
        activeWssBrokerLabels.remove(ws)
        try { ws.cancel() } catch (_: Exception) {}
        pruned++
      }
    }
    for ((sock, lbl) in activeTcpBrokerLabels.entries.toList()) {
      if (lbl in silentLabels) {
        globalSockets.remove(sock)
        activeTcpBrokerLabels.remove(sock)
        try { sock.close() } catch (_: Exception) {}
        pruned++
      }
    }
    if (pruned > 0) {
      Log.w(TAG, "Pruned $pruned silent zombie broker socket(s): $silentLabels — waking clean reconnect")
      val stillGlobal = globalTcpOuts.isNotEmpty() || publicWssSockets.isNotEmpty() || (vpsEnabled && vpsConnected)
      _status.value = _status.value.copy(
        isGlobalTcpSocketConnected = stillGlobal,
        activeTransportLabel = computeActiveTransportLabel(globalConnectedOverride = stillGlobal)
      )
      signalNetworkWake()
    }
    return pruned
  }

  /**
   * v3.3.37 Pro 14: Лёгкий Doze-устойчивый пульс от AlarmManager (каждые 90с на ребёнке).
   * - Если оба семейства (EMQX + HiveMQ или VPS) живы — шлёт PINGREQ и возвращается за ~150–400 мс (<0.5с CPU!).
   * - Если одно из семейств молчит или отсутствует — точечно сбрасывает зомби и будит резерв без разрыва живого канала.
   * - Если все каналы оборваны — переподключается начисто и ждёт реального CONNACK до maxReconnectWaitMs.
   */
  suspend fun performDozeKeepalivePulse(
    maxProbeWaitMs: Long = 2_500L,
    maxReconnectWaitMs: Long = 12_000L
  ): Boolean {
    if (!childNetworkAllowed()) return false
    val connectedBefore = activeChildCompatibleBrokerLabels()
    if (connectedBefore.isEmpty()) {
      return probeOrReconnectWanForWake(
        forceResetFirst = false,
        maxProbeWaitMs = maxProbeWaitMs,
        maxReconnectWaitMs = maxReconnectWaitMs
      )
    }

    val pingSentAt = System.currentTimeMillis()
    sendPingReqOnAllChildCompatibleSockets()
    val probeDeadline = pingSentAt + maxProbeWaitMs
    while (System.currentTimeMillis() < probeDeadline) {
      val currentConnected = activeChildCompatibleBrokerLabels()
      if (currentConnected.isEmpty()) break
      val silent = findSilentChildCompatibleBrokers(currentConnected, lastInboundByBrokerLabel, pingSentAt)
      if (silent.isEmpty()) {
        // Все подключённые child-брокеры ответили PINGRESP! Если не хватает второго семейства — тихо разбудим его в фоне.
        if (!vpsEnabled && activeChildBrokerFamilyCount() < MAX_CHILD_WAN_BROKER_FAMILIES) {
          signalNetworkWake()
        }
        return true
      }
      delay(120L)
    }

    // Точечно вычищаем только молчащие зомби-брокеры (живой брокер остаётся работать!)
    pruneSilentChildCompatibleSockets(pingSentAt)
    val aliveAfterPrune = activeChildCompatibleBrokerLabels().filter { lbl ->
      (lastInboundByBrokerLabel[lbl] ?: 0L) >= pingSentAt
    }
    if (aliveAfterPrune.isNotEmpty()) {
      if (!vpsEnabled && activeChildBrokerFamilyCount() < MAX_CHILD_WAN_BROKER_FAMILIES) {
        signalNetworkWake()
      }
      return true
    }

    // Ни один child-брокер не ответил — полный сброс и ожидание реального CONNACK
    return probeOrReconnectWanForWake(
      forceResetFirst = true,
      maxProbeWaitMs = maxProbeWaitMs,
      maxReconnectWaitMs = maxReconnectWaitMs
    )
  }

  private fun sendPingReqOnAllChildCompatibleSockets(): Boolean {
    var sentAny = false
    if (vpsEnabled && vpsConnected) {
      sentAny = true
      try { vpsWebSocket?.send(ByteString.of(0xC0.toByte(), 0x00.toByte())) } catch (_: Exception) {}
      vpsRawTcpOut?.let { rawOut ->
        scope.launch {
          try {
            synchronized(rawOut) {
              rawOut.write(byteArrayOf(0xC0.toByte(), 0x00))
              rawOut.flush()
            }
          } catch (_: Exception) {}
        }
      }
    }
    for (ws in publicWssSockets.toList()) {
      val lbl = activeWssBrokerLabels[ws] ?: ""
      if (!isChildCompatibleBrokerLabel(lbl)) continue
      sentAny = true
      try {
        if (!ws.send(ByteString.of(0xC0.toByte(), 0x00.toByte()))) {
          publicWssSockets.remove(ws)
          activeWssBrokerLabels.remove(ws)
          try { ws.cancel() } catch (_: Exception) {}
          signalNetworkWake()
        }
      } catch (_: Exception) {
        publicWssSockets.remove(ws)
        activeWssBrokerLabels.remove(ws)
        try { ws.cancel() } catch (_: Exception) {}
        signalNetworkWake()
      }
    }
    for (out in globalTcpOuts.toList()) {
      val lbl = activeTcpOutBrokerLabels[out] ?: ""
      if (!isChildCompatibleBrokerLabel(lbl)) continue
      sentAny = true
      scope.launch {
        try {
          synchronized(out) {
            out.write(byteArrayOf(0xC0.toByte(), 0x00))
            out.flush()
          }
        } catch (_: Exception) {
          globalTcpOuts.remove(out)
          activeTcpOutBrokerLabels.remove(out)
          wakeGlobalTcp()
        }
      }
    }
    return sentAny
  }

  /**
   * Активная Doze-устойчивая проверка реальной проходимости child-совместимых WAN-сокетов (EMQX/HiveMQ/VPS)
   * с коротким ожиданием PINGRESP. Mosquitto полностью исключён из проверки.
   * Если какой-то сокет молчит — точечно рвёт его; если мертвы все — делает полный сброс и ждёт реального CONNACK.
   */
  suspend fun probeOrReconnectWanForWake(
    forceResetFirst: Boolean = false,
    maxProbeWaitMs: Long = 4_500L,
    maxReconnectWaitMs: Long = 10_000L
  ): Boolean {
    if (!childNetworkAllowed()) {
      return false
    }
    if (forceResetFirst) {
      forceResetAllTransports("wake_force_reset")
    } else if (hasAnyChildCompatibleWanConnected()) {
      val pingSentAt = System.currentTimeMillis()
      ensureConnectedAndWake(forceHardReset = false)
      val probeDeadline = pingSentAt + maxProbeWaitMs
      while (System.currentTimeMillis() < probeDeadline) {
        val connected = activeChildCompatibleBrokerLabels()
        if (connected.isEmpty()) break
        val silent = findSilentChildCompatibleBrokers(connected, lastInboundByBrokerLabel, pingSentAt)
        if (silent.isEmpty()) {
          return true
        }
        delay(200L)
      }
      pruneSilentChildCompatibleSockets(pingSentAt)
      val aliveNow = activeChildCompatibleBrokerLabels().any { lbl ->
        (lastInboundByBrokerLabel[lbl] ?: 0L) >= pingSentAt
      }
      if (aliveNow) {
        if (!vpsEnabled && activeChildBrokerFamilyCount() < MAX_CHILD_WAN_BROKER_FAMILIES) {
          signalNetworkWake()
        }
        return true
      }
      Log.w(TAG, "probeOrReconnectWanForWake: all child-compatible WAN brokers silent after ${maxProbeWaitMs}ms -> hard reset")
      forceResetAllTransports("probe_zombie_reset")
    } else {
      evictAllHttpConnectionPools()
      ensureConnectedAndWake(forceHardReset = false)
    }

    val reconnectStartAt = System.currentTimeMillis()
    val reconnectDeadline = reconnectStartAt + maxReconnectWaitMs
    while (System.currentTimeMillis() < reconnectDeadline) {
      if (!childNetworkAllowed()) return false
      val connected = activeChildCompatibleBrokerLabels()
      if (connected.any { lbl -> (lastInboundByBrokerLabel[lbl] ?: 0L) >= reconnectStartAt - 1_500L }) {
        return true
      }
      delay(250L)
    }
    return hasHealthyLiveWan()
  }

  fun ensureConnectedAndWake(forceHardReset: Boolean = false) {
    if (forceHardReset) {
      forceResetAllTransports("ensure_hard_reset")
      return
    }
    if (!childNetworkAllowed()) {
      return
    }
    val wakePingSentAt = System.currentTimeMillis()
    var sentAnyWakePing = false
    if (vpsEnabled && !vpsConnected && !vpsConnecting) {
      runVpsRelayLoop()
    }
    if (globalTcpOuts.isEmpty()) {
      wakeGlobalTcp()
    } else {
      sentAnyWakePing = true
      val snapshot = globalTcpOuts.toList()
      for (out in snapshot) {
        scope.launch {
          try {
            synchronized(out) {
              out.write(byteArrayOf(0xC0.toByte(), 0x00))
              out.flush()
            }
          } catch (_: Exception) {
            globalTcpOuts.remove(out)
            activeTcpOutBrokerLabels.remove(out)
            wakeGlobalTcp()
          }
        }
      }
    }
    if (publicWssSockets.isEmpty()) {
      if (isStarted) {
        startPublicWssMqttLoops() // идемпотентно (AtomicBoolean), больше никогда не плодит потоки!
        signalNetworkWake()
      }
    } else {
      sentAnyWakePing = true
      for (ws in publicWssSockets.toList()) {
        try {
          if (!ws.send(ByteString.of(0xC0.toByte(), 0x00.toByte()))) {
            publicWssSockets.remove(ws)
            activeWssBrokerLabels.remove(ws)
            try { ws.cancel() } catch (_: Exception) {}
            signalNetworkWake()
          }
        } catch (_: Exception) {
          publicWssSockets.remove(ws)
          activeWssBrokerLabels.remove(ws)
          try { ws.cancel() } catch (_: Exception) {}
          signalNetworkWake()
        }
      }
    }
    if (vpsEnabled && vpsConnected) {
      sentAnyWakePing = true
      try {
        vpsWebSocket?.send(ByteString.of(0xC0.toByte(), 0x00.toByte()))
      } catch (_: Exception) {}
      vpsRawTcpOut?.let { rawOut ->
        scope.launch {
          try {
            synchronized(rawOut) {
              rawOut.write(byteArrayOf(0xC0.toByte(), 0x00))
              rawOut.flush()
            }
          } catch (_: Exception) {}
        }
      }
    }
    // Если на родителе или ребёнке не хватает одного из семейств (EMQX / HiveMQ) — сразу будим standby-циклы!
    if (!vpsEnabled && activeChildBrokerFamilyCount() < MAX_CHILD_WAN_BROKER_FAMILIES) {
      signalNetworkWake()
    }
    // v3.3.37 Pro 14: По-брокерная проверка на «зомби»-сокет (EMQX и HiveMQ проверяются раздельно, Mosquitto не мешает!).
    if (sentAnyWakePing) {
      val zombieWaitMs = if (currentRole == "CHILD") 10_000L else 6_000L
      val zombieThresholdMs = if (currentRole == "CHILD") 9_500L else 5_500L
      scope.launch {
        delay(zombieWaitMs)
        if (hasAnyChildCompatibleWanConnected()) {
          val pruned = pruneSilentChildCompatibleSockets(wakePingSentAt)
          if (!hasAnyChildCompatibleWanConnected() ||
            (pruned == 0 && isMqttSocketZombie(lastAnyWanInboundMs, wakePingSentAt, System.currentTimeMillis(), timeoutMs = zombieThresholdMs))
          ) {
            Log.w(TAG, "Zombie WAN socket detected on $currentRole wake (no PINGRESP in ${zombieWaitMs}ms) — forcing clean reconnect")
            forceResetAllTransports("zombie_wake_no_pingresp")
          }
        }
      }
    }
  }

  fun isMobileDataAllowed(): Boolean = allowMobileData

  /** Родитель переключил режим сети ребёнка: применяем мгновенно и фиксируем источник в журнале. */
  fun setAllowMobileData(allow: Boolean, sourceTag: String = "SYSTEM") {
    val cid = thisDeviceBoundChildId.takeIf { it > 0L } ?: 1L
    if (currentRole == "CHILD") {
      try {
        RealtimeCloudRelay.getCachedChild(cid)?.let { cached ->
          if (cached.allowMobileData != allow) {
            RealtimeCloudRelay.replaceCachedChildProfile(cached.copy(allowMobileData = allow))
          }
        }
      } catch (_: Exception) {}
    }
    if (allowMobileData == allow) return
    val prev = allowMobileData
    if (currentRole == "CHILD") {
      refreshNetworkState()
      com.example.util.DeviceControlDebugger.logEventImmediate(
        action = "РЕЖИМ_СЕТИ_ИЗМЕНЁН",
        details = "allowMobileData: $prev → $allow (источник=$sourceTag, Wi-Fi=$hasWifi, 4G=$hasCellular)",
        status = if (allow) "SUCCESS" else "WARNING",
        source = "CHILD"
      )
      if (!allow && !hasWifi) {
        // Если Wi-Fi сейчас нет, перед отключением 4G мгновенно уведомляем родителя, что ребёнок ушёл в Оффлайн
        RealtimeCloudRelay.publishChildOffline(cid)
      }
    }
    allowMobileData = allow
    forceResetAllTransports("allowMobileData=$allow")
    Log.d(TAG, "Network mode changed: allowMobileData=$allow (source=$sourceTag); reset all transports")
  }

  fun ensureChildLanServerRunning() {
    if (currentRole != "CHILD") return
    refreshNetworkState()
    if (!hasWifi) return
    startChildTcpServerIfNeeded()
    sendSingleChildLanBeaconNow()
  }

  private fun broadcastImmediateChildOnlinePresence() {
    if (currentRole != "CHILD") return
    val ctx = appContext ?: return
    scope.launch {
      try {
        delay(250L)
        val bootCfg = com.example.util.BootPrefs.load(ctx)
        var cid = thisDeviceBoundChildId.takeIf { it > 0L }
          ?: bootCfg.childId.takeIf { it > 0L }
          ?: 1L
        val realBatt = com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(ctx)
        if (com.example.util.DeviceSecurityPermissionHelper.isUserUnlockedNow(ctx)) {
          try {
            val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
            val cfg = dao.getFamilyConfigOnce()
            val dbCid = cfg?.thisDeviceChildId?.takeIf { it > 0L }
              ?: cfg?.currentActiveChildId?.takeIf { it > 0L }
            if (dbCid != null && dbCid > 0L) {
              cid = dbCid
              thisDeviceBoundChildId = dbCid
            }
            if (realBatt in 1..100) {
              dao.updateChildBattery(cid, realBatt)
            }
          } catch (_: Exception) {}
        }

        if (realBatt in 1..100) {
          RealtimeCloudRelay.publishChildFields(
            cid,
            mapOf(
              "batteryLevel" to realBatt,
              "lastPingAt" to System.currentTimeMillis()
            )
          )
        }
        RealtimeCloudRelay.publishChildPong(cid)
        // После выхода из офлайна или рестарта отправляем 1 реальный снимок экрана (если экран включён),
        // чтобы у родителя сразу отобразилась картинка экрана, а не только название программы!
        if (com.example.util.DeviceUsageTracker.isInteractive(ctx)) {
          delay(900L)
          com.example.service.KidsGuardAccessibilityService.instance?.triggerImmediateCaptureNow()
        }
      } catch (_: Exception) {}
    }
  }

  private fun triggerChildNetworkRecoveryActions(
    ctx: android.content.Context,
    networkSwitched: Boolean = false
  ) {
    if (currentRole != "CHILD" || !childNetworkAllowed()) return
    val bootCfg = com.example.util.BootPrefs.load(ctx)
    val cid = thisDeviceBoundChildId.takeIf { it > 0L }
      ?: bootCfg.childId.takeIf { it > 0L }
      ?: 1L
    val pairingCode = bootCfg.pairingCode.ifBlank { thisDeviceBoundPairingCode }
    // Pro 26: При смене Wi-Fi/сети пересоздаём gRPC-канал Firestore и сразу отправляем пульс
    // (не ждём 11.5с таймаута MQTT!), чтобы родитель увидел ребёнка на новом Wi-Fi за 1-2с.
    if (pairingCode.length >= 6) {
      FirestoreCloudBridge.onNetworkChangedForRecovery(
        context = ctx,
        networkSwitched = networkSwitched,
        childId = cid,
        rawPairingCode = pairingCode,
        reason = if (networkSwitched) "WIFI_SWITCH" else "NET_RESTORED"
      )
    }
    // v3.3.37 Pro 7 / Pro 26: На домашнем и новом Wi-Fi гарантируем, что TCP-сервер 49152 активен,
    // и шлём мгновенный UDP-маяк по новому интерфейсу Wi-Fi!
    startChildTcpServerIfNeeded()
    sendSingleChildLanBeaconNow()
    if (!com.example.service.KidsGuardBackgroundService.isRunning) {
      com.example.service.KidsGuardBackgroundService.start(ctx, cid, enableProjectionFgs = false)
    }
    com.example.service.KidsGuardBootJobService.schedulePeriodic(ctx)
    broadcastImmediateChildOnlinePresence()
    // Контрольная проверка через 1.5 с и 3 с: дожидаемся реального CONNACK и шлём CHILD_PONG
    scope.launch {
      delay(1_500L)
      if (childNetworkAllowed() && hasWifi) {
        sendSingleChildLanBeaconNow()
      }
      delay(1_500L)
      if (childNetworkAllowed()) {
        val ok = probeOrReconnectWanForWake(
          forceResetFirst = !hasHealthyLiveWan(maxSilentMs = 120_000L),
          maxProbeWaitMs = 3_500L,
          maxReconnectWaitMs = 8_000L
        )
        if (ok) {
          broadcastImmediateChildOnlinePresence()
        } else {
          // Pro 19 / Pro 26: Если MQTT-порты заблокированы сетью/роутером — отправляем
          // подтверждённый пульс в Firebase и забираем накопившиеся команды (LOCK / PING / WAKE)!
          val cloudOk = if (pairingCode.length >= 6) {
            FirestoreCloudBridge.publishConfirmedChildPulse(
              context = ctx,
              childId = cid,
              rawPairingCode = pairingCode,
              pulseSource = "NET_RECOVERY"
            )
          } else false
          if (!cloudOk) {
            com.example.service.KidsGuardBootJobService.scheduleWaitForNetworkReturn(
              ctx,
              wifiOnly = !allowMobileData
            )
          }
        }
      }
    }
  }

  /**
   * Pro 45: Защита от шторма сбросов сокетов на HyperOS/Android, когда система шлёт
   * повторные `onAvailable [net_avail]` на том же самом Wi-Fi IP каждые 10–15 секунд:
   * - При реальном появлении сети (`!wasAny -> hasAny`), появлении Wi-Fi (`!wasWifi -> hasWifi`)
   *   или смене сети/IP (`networkSwitched`) — сбрасываем транспорты мгновенно.
   * - При дублирующемся колбэке на том же Wi-Fi — уважаем кулдаун 30с, чтобы сокеты успели завершить CONNACK.
   */
  internal fun shouldForceResetOnRedundantNetworkCallback(
    wasAny: Boolean,
    hasAny: Boolean,
    wasWifi: Boolean,
    hasWifi: Boolean,
    networkSwitched: Boolean,
    wanUnhealthy: Boolean,
    nowMs: Long,
    lastResetMs: Long,
    cooldownMs: Long = 30_000L
  ): Boolean {
    if ((!wasAny && hasAny) || (!wasWifi && hasWifi) || networkSwitched) return true
    if (!wanUnhealthy) return false
    return lastResetMs <= 0L || (nowMs - lastResetMs) >= cooldownMs
  }

  private fun handleNetworkBecameAvailableOrRouted(
    ctx: android.content.Context,
    cm: ConnectivityManager,
    network: Network,
    source: String
  ) {
    val wasAny = hasAnyNetwork
    val wasWifi = hasWifi
    val prevWifiIp = lastKnownWifiIp
    refreshNetworkState()
    val handle = try { network.networkHandle } catch (_: Exception) { -1L }
    val caps = try { cm.getNetworkCapabilities(network) } catch (_: Exception) { null }
    val isWifiNet = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    val isMetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
    val newWifiIp = wifiIpv4().orEmpty()
    val networkSwitched = (handle != -1L && lastActiveNetworkHandle != -1L && handle != lastActiveNetworkHandle) ||
      (isWifiNet && handle != -1L && lastWifiNetworkHandle != -1L && handle != lastWifiNetworkHandle) ||
      (newWifiIp.isNotBlank() && prevWifiIp.isNotBlank() && newWifiIp != prevWifiIp)
    if (handle != -1L) lastActiveNetworkHandle = handle
    if (isWifiNet && handle != -1L) lastWifiNetworkHandle = handle
    if (newWifiIp.isNotBlank()) lastKnownWifiIp = newWifiIp

    val wanUnhealthy = !hasHealthyLiveWan(maxSilentMs = 120_000L)
    val nowNetMs = System.currentTimeMillis()
    if (shouldForceResetOnRedundantNetworkCallback(
        wasAny = wasAny,
        hasAny = hasAnyNetwork,
        wasWifi = wasWifi,
        hasWifi = hasWifi,
        networkSwitched = networkSwitched,
        wanUnhealthy = wanUnhealthy,
        nowMs = nowNetMs,
        lastResetMs = lastForceResetAtMs
      )
    ) {
      val ipTransition = if (prevWifiIp.isNotBlank() && newWifiIp.isNotBlank() && prevWifiIp != newWifiIp) {
        "$prevWifiIp->$newWifiIp"
      } else {
        newWifiIp.ifBlank { "нет" }
      }
      val resSummary = com.example.util.XiaomiDiagnosticsHelper.collectRuntimeResourceSummary()
      com.example.util.DeviceControlDebugger.logEventImmediate(
        if (networkSwitched) "СМЕНА_СЕТИ" else "СЕТЬ_ВОССТАНОВЛЕНА",
        "Сеть активна [$source] (Wi-Fi=$hasWifi, ValidWifi=$hasValidatedWifi, metered=$isMetered, 4G=$hasCellular, IP=$ipTransition, unhealthy=$wanUnhealthy, роль=$currentRole, $resSummary)",
        "SUCCESS",
        if (currentRole == "CHILD") "CHILD" else "PARENT"
      )
      forceResetAllTransports(
        when {
          networkSwitched -> "${source}_switched"
          wanUnhealthy -> "${source}_unhealthy"
          else -> "${source}_restored"
        }
      )
    } else {
      ensureConnectedAndWake()
    }
    // Pro 26: При смене сети переподнимаем Firestore и на родителе, и на ребёнке!
    if (currentRole != "CHILD") {
      if (networkSwitched) {
        FirestoreCloudBridge.onNetworkChangedForRecovery(
          context = ctx,
          networkSwitched = true,
          childId = 0L,
          rawPairingCode = "",
          reason = "PARENT_NET_SWITCH"
        )
      } else {
        FirestoreCloudBridge.verifyOrRetryConnection(ctx, force = false)
      }
    } else {
      triggerChildNetworkRecoveryActions(ctx, networkSwitched = networkSwitched)
    }
  }

  private fun startNetworkMonitor() {
    val ctx = appContext ?: return
    val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
      as? ConnectivityManager ?: return
    if (networkMonitorCallback != null) return
    val cb = object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        handleNetworkBecameAvailableOrRouted(ctx, cm, network, "net_avail")
      }

      override fun onLost(network: Network) {
        refreshNetworkState()
        val allowedNow = childNetworkAllowed()
        if (!allowedNow || !hasAnyNetwork) {
          val resSummary = com.example.util.XiaomiDiagnosticsHelper.collectRuntimeResourceSummary()
          com.example.util.DeviceControlDebugger.logEventImmediate(
            "СЕТЬ_ПОТЕРЯНА",
            "Потерян доступный канал сети (Wi-Fi=$hasWifi, 4G=$hasCellular, allow4G=$allowMobileData, роль=$currentRole, $resSummary)",
            "WARNING",
            if (currentRole == "CHILD") "CHILD" else "PARENT"
          )
          forceResetAllTransports("network_lost")
          if (currentRole == "CHILD") {
            com.example.util.BootPrefs.markOfflineGapStartedIfNeeded(ctx)
            // Планируем персистентную задачу ядра Android без 90с дедлайна + Doze-сторож:
            // как только ребёнок поймает домашний Wi-Fi или 4G (даже через 2-12 часов), ОС сама разбудит KidsGuard!
            com.example.service.KidsGuardBootJobService.scheduleWaitForNetworkReturn(
              ctx,
              wifiOnly = !allowMobileData
            )
            com.example.receiver.KidsGuardWatchdogReceiver.scheduleWatchdog(ctx)
          }
        } else {
          if (!hasWifi) {
            closeAllLanSockets()
          }
          evictAllHttpConnectionPools()
          signalNetworkWake()
        }
      }

      override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
        val wasValidAny = hasValidatedAny
        val wasValidWifi = hasValidatedWifi
        refreshNetworkState()
        val becameValidated = (!wasValidAny && hasValidatedAny) || (!wasValidWifi && hasValidatedWifi)
        val validatedNow = hasValidatedAny || hasValidatedWifi
        val nowMs = System.currentTimeMillis()
        val wanUnhealthy = validatedNow && !hasHealthyLiveWan(maxSilentMs = 120_000L) && (nowMs - lastUnhealthyResetTriggerMs) > 6_000L
        if (becameValidated || wanUnhealthy) {
          if (wanUnhealthy) lastUnhealthyResetTriggerMs = nowMs
          val newWifiIp = wifiIpv4().orEmpty()
          if (newWifiIp.isNotBlank()) lastKnownWifiIp = newWifiIp
          com.example.util.DeviceControlDebugger.logEvent(
            "ИНТЕРНЕТ_ПОДТВЕРЖДЁН",
            "Сеть прошла валидацию (ValidWifi=$hasValidatedWifi, ValidAny=$hasValidatedAny, IP=$newWifiIp, unhealthy=$wanUnhealthy, роль=$currentRole)",
            "SUCCESS",
            if (currentRole == "CHILD") "CHILD" else "PARENT"
          )
          if (!hasHealthyLiveWan(maxSilentMs = 120_000L)) {
            forceResetAllTransports("validated_transition")
          } else {
            signalNetworkWake()
            ensureConnectedAndWake()
          }
          triggerChildNetworkRecoveryActions(ctx)
        }
      }

      override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
        val newWifiIp = wifiIpv4().orEmpty()
        if (newWifiIp.isNotBlank() && lastKnownWifiIp.isNotBlank() && newWifiIp != lastKnownWifiIp) {
          lastKnownWifiIp = newWifiIp
          forceResetAllTransports("link_ip_changed")
          triggerChildNetworkRecoveryActions(ctx)
        }
      }
    }
    val req = NetworkRequest.Builder()
      .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
      .build()
    try {
      cm.registerNetworkCallback(req, cb)
      networkMonitorCallback = cb
      refreshNetworkState()
      lastKnownWifiIp = wifiIpv4().orEmpty()
    } catch (_: Exception) {
      refreshNetworkState()
    }

    // v3.3.37 Pro 10: Авторитетный DefaultNetworkCallback (Android 7+):
    // срабатывает ровно в тот момент, когда ОС реально переключила системную таблицу маршрутизации
    // на новый домашний Wi-Fi или мобильную сеть (после 2-12ч офлайна)!
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N && defaultNetworkCallback == null) {
      val defCb = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
          handleNetworkBecameAvailableOrRouted(ctx, cm, network, "default_net")
        }

        override fun onLost(network: Network) {
          refreshNetworkState()
          if (!childNetworkAllowed() || !hasAnyNetwork) {
            forceResetAllTransports("default_net_lost")
            if (currentRole == "CHILD") {
              com.example.service.KidsGuardBootJobService.scheduleWaitForNetworkReturn(
                ctx,
                wifiOnly = !allowMobileData
              )
            }
          }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
          val isValid = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
          refreshNetworkState()
          val nowMs = System.currentTimeMillis()
          if (isValid && !hasHealthyLiveWan(maxSilentMs = 120_000L) && (nowMs - lastUnhealthyResetTriggerMs) > 6_000L) {
            lastUnhealthyResetTriggerMs = nowMs
            forceResetAllTransports("default_net_validated")
            triggerChildNetworkRecoveryActions(ctx)
          }
        }
      }
      try {
        cm.registerDefaultNetworkCallback(defCb)
        defaultNetworkCallback = defCb
      } catch (_: Exception) {}
    }
  }

  fun getLocalIpv4Address(): String {
    // Сначала именно Wi-Fi: иначе при включённом мобильном интернете можно
    // «найти» себя в сотовой сети и решить, что ребёнок в другой подсети.
    wifiIpv4()?.let { return it }
    try {
      val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "127.0.0.1"
      for (intf in interfaces) {
        if (!intf.isUp || intf.isLoopback) continue
        val addrs = intf.inetAddresses
        for (addr in addrs) {
          if (!addr.isLoopbackAddress && addr is Inet4Address) {
            val ip = addr.hostAddress ?: continue
            if (!ip.startsWith("169.254.")) {
              return ip
            }
          }
        }
      }
    } catch (_: Exception) {}
    return "0.0.0.0"
  }

  fun startEngine(role: String, boundChildId: Long = 0L) {
    try {
      appContext?.let { com.example.util.DeviceControlDebugger.init(it) }
    } catch (_: Exception) {}
    currentRole = role
    syncSharedOkHttpDispatcherLimits()
    if (boundChildId > 0L) {
      thisDeviceBoundChildId = boundChildId
    }
    val myIp = getLocalIpv4Address()
    _status.value = _status.value.copy(localDeviceIp = myIp)

    // Ранняя гидратация локального кэша детей на старте, чтобы первые пакеты CHILD_PONG не отбрасывались!
    scope.launch {
      try {
        RealtimeCloudRelay.hydrateCacheFromLocalDbIfEmpty()
      } catch (_: Exception) {}
    }

    if (!isStarted) {
      isStarted = true
      startNetworkMonitor()
      startGlobalBinaryTcpSocketLoop()
      startPublicWssMqttLoops()
      // v3.3.37 Pro 7: Строгое разделение ролей LAN!
      // - Телефон РОДИТЕЛЯ слушает UDP-маяки (49153) и НИКОГДА не открывает TCP-сервер 49152
      //   (иначе 2 телефона родителей в одной Wi-Fi сети подключаются друг к другу вместо ребёнка!).
      // - Телефон РЕБЁНКА открывает TCP-сервер 49152 для мгновенного прямого LAN с родителями.
      if (shouldStartChildTcpServerForRole(role)) {
        startChildTcpServerIfNeeded()
      } else {
        stopChildTcpServer()
        startUdpDiscoveryListener()
      }
      startChildUdpBeaconLoop()
    } else {
      if (shouldStartChildTcpServerForRole(role)) {
        startChildTcpServerIfNeeded()
      } else {
        stopChildTcpServer()
      }
    }
    // VPS/Cloudflare Relay — параллельно со стандартным broker.emqx.io.
    loadVpsPrefs()
    if (vpsEnabled && !vpsConnected && !vpsConnecting) {
      runVpsRelayLoop()
    }
    // Подтягиваем сохранённый режим «Только Wi-Fi / Wi-Fi + 4G» и 6-значный код пары из BootPrefs/БД ребёнка.
    val ctx = appContext
    if (ctx != null && currentRole == "CHILD") {
      try {
        val bootCfgSnap = com.example.util.BootPrefs.load(ctx)
        allowMobileData = bootCfgSnap.allowMobileData
        updateBoundPairingCode(bootCfgSnap.pairingCode)
      } catch (_: Exception) {}
      if (com.example.util.DeviceSecurityPermissionHelper.isUserUnlockedNow(ctx)) {
        scope.launch {
          try {
            val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
            val cfg = dao.getFamilyConfigOnce()
            val prevCid = thisDeviceBoundChildId
            val cid = boundChildId.takeIf { it > 0L }
              ?: thisDeviceBoundChildId.takeIf { it > 0L }
              ?: cfg?.thisDeviceChildId?.takeIf { it > 0L }
              ?: cfg?.currentActiveChildId?.takeIf { it > 0L }
              ?: dao.getAllChildrenOnce().firstOrNull()?.id
              ?: 0L
            if (cid > 0L) {
              thisDeviceBoundChildId = cid
              val child = dao.getChildByIdOnce(cid)
              child?.let {
                val bootAllowNow = com.example.util.BootPrefs.load(ctx).allowMobileData
                allowMobileData = bootAllowNow
                updateBoundPairingCode(it.pairingCode)
              }
              if (prevCid != cid) {
                resubscribeChildExactTopics()
              }
            }
          } catch (_: Exception) {}
        }
      }
    }
  }

  fun updateRole(role: String, boundChildId: Long = 0L) {
    val roleChanged = currentRole != role
    val childChanged = boundChildId > 0L && thisDeviceBoundChildId != boundChildId
    currentRole = role
    if (boundChildId > 0L) {
      thisDeviceBoundChildId = boundChildId
    }
    val myIp = getLocalIpv4Address()
    _status.value = _status.value.copy(localDeviceIp = myIp)
    if (!isStarted) {
      startEngine(role, boundChildId)
    } else if (roleChanged || childChanged) {
      if (shouldStartChildTcpServerForRole(role)) {
        startChildTcpServerIfNeeded()
      } else {
        stopChildTcpServer()
      }
      // Роль/ребёнок сменились — переподнимаем сокет, чтобы применились новые подписки.
      wakeGlobalTcp()
    }
  }

  fun switchParentLanTargetForChild(childId: Long) {
    val ip = childLanIps[childId]
    if (!ip.isNullOrBlank()) {
      connectToChildLanIp(ip, childId)
    }
  }

  private val isConnectingLan = java.util.concurrent.atomic.AtomicBoolean(false)
  private val lastLanConnectAttemptByIp = ConcurrentHashMap<String, Long>()

  private fun isSameLocalSubnet(ipA: String, ipB: String): Boolean {
    val partsA = ipA.trim().split(".")
    val partsB = ipB.trim().split(".")
    if (partsA.size != 4 || partsB.size != 4) return false
    if (ipA == "0.0.0.0" || ipB == "0.0.0.0" || ipA == "127.0.0.1" || ipB == "127.0.0.1") return false
    return partsA[0] == partsB[0] && partsA[1] == partsB[1] && partsA[2] == partsB[2]
  }

  /**
   * Connects Parent phone directly via TCP socket to Child phone's local Wi-Fi / Hotspot IP.
   * Guarded by /24 subnet check and 30s cooldown per IP to prevent socket connection storms
   * when Parent and Child are on different networks.
   */
  fun connectToChildLanIp(ip: String, targetChildId: Long = 0L) {
    val cleanIp = ip.trim()
    if (cleanIp.isBlank() || cleanIp == "0.0.0.0" || cleanIp == "127.0.0.1") return
    if (targetChildId > 0L) {
      childLanIps[targetChildId] = cleanIp
    }
    val myIp = getLocalIpv4Address()
    if (!isSameLocalSubnet(myIp, cleanIp)) {
      // Child is on a different network/cellular; use Global Binary TCP Relay instead of spamming unreachable LAN sockets
      return
    }
    if (_status.value.isLanSocketConnected && _status.value.childLanIp == cleanIp && parentClientSocket?.isConnected == true) {
      return
    }
    val now = System.currentTimeMillis()
    val rejectedAt = rejectedNonChildLanIps[cleanIp] ?: 0L
    if (isRejectedNonChildLanIpFresh(rejectedAt, now)) return
    val lastAttempt = lastLanConnectAttemptByIp[cleanIp] ?: 0L
    if (now - lastAttempt < 30_000L) return
    if (!isConnectingLan.compareAndSet(false, true)) return
    lastLanConnectAttemptByIp[cleanIp] = now

    scope.launch {
      try {
        if (_status.value.isLanSocketConnected && _status.value.childLanIp == cleanIp && parentClientSocket?.isConnected == true) {
          return@launch
        }
        try { parentClientSocket?.close() } catch (_: Exception) {}
        val wifi = wifiNetwork()
        val sock = if (wifi != null) {
          try {
            wifi.socketFactory.createSocket() as Socket
          } catch (_: Exception) {
            Socket()
          }
        } else Socket()
        sock.connect(InetSocketAddress(cleanIp, TCP_PORT), 2500)
        sock.keepAlive = true
        sock.tcpNoDelay = true

        val resolvedChildId = if (targetChildId > 0L) targetChildId
        else RealtimeCloudRelay.getAllCachedChildren().firstOrNull()?.id ?: 1L
        val resolvedPairingCode = RealtimeCloudRelay.getCachedChild(resolvedChildId)?.pairingCode
          ?.takeIf { it.isNotBlank() }
          ?: RealtimeCloudRelay.getAllCachedChildren().firstOrNull { it.pairingCode.isNotBlank() }?.pairingCode
          ?: ""

        // v3.3.37 Pro 7: Обязательное рукопожатие LAN_HELLO / LAN_HELLO_ACK!
        // Отсекает второй телефон родителя (в т.ч. на прошлой версии Pro 6), если он слушает порт 49152.
        sock.soTimeout = 2_500
        val writer = PrintWriter(OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8), true)
        val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
        writer.println(buildParentLanHelloJson(resolvedChildId, resolvedPairingCode))
        var verifiedChildPeer = false
        val bufferedEarlyLines = mutableListOf<String>()
        for (attempt in 0 until 4) {
          val line = try { reader.readLine() } catch (_: Exception) { null } ?: break
          if (line.contains("\"LAN_HELLO_ACK\"")) {
            val ackRole = extractJsonStringFieldFast(line, "role")
            val ackCode = extractJsonStringFieldFast(line, "pairingCode")
            if (isLanPeerVerifiedAsTargetChild(ackRole, ackCode, resolvedPairingCode)) {
              verifiedChildPeer = true
            }
            break
          } else {
            bufferedEarlyLines.add(line)
          }
        }
        if (!verifiedChildPeer) {
          rejectedNonChildLanIps[cleanIp] = System.currentTimeMillis()
          try { sock.close() } catch (_: Exception) {}
          com.example.util.DeviceControlDebugger.logEvent(
            "LAN_ХОСТ_ОТКЛОНЁН",
            "Хост $cleanIp:$TCP_PORT не подтвердил роль CHILD/код $resolvedPairingCode (стороннее устройство на порту 49152: DVR/роутер/ТВ или другой телефон)",
            "INTERCEPTED",
            "P2P"
          )
          return@launch
        }

        // Pro 20: Устойчивый LAN-таймаут (90с) + мягкий LAN_PING каждые 25с и контрольный переспрос
        // при единичном таймауте чтения — исключает постоянные обрывы LAN каждые 30–75 секунд!
        sock.soTimeout = 90_000
        parentClientSocket = sock
        parentSocketWriter = writer

        _status.value = _status.value.copy(
          isLanSocketConnected = true,
          childLanIp = cleanIp,
          activeTransportLabel = computeActiveTransportLabel(lanConnectedOverride = true)
        )
        Log.d(TAG, "Connected verified direct P2P TCP socket to Child at $cleanIp:$TCP_PORT")
        com.example.util.DeviceControlDebugger.logEvent(
          "LAN_СОКЕТ_ПОДКЛЮЧЕН",
          "Прямой локальный канал LAN подключён ($cleanIp:$TCP_PORT) • Активный транспорт: ${computeActiveTransportLabel(lanConnectedOverride = true)}",
          "SUCCESS",
          "P2P"
        )

        for (early in bufferedEarlyLines) {
          handleIncomingJsonPacket("lan/in", early, isFromLan = true)
        }
        val handshakePing = buildLanHandshakePingJson(resolvedChildId, resolvedPairingCode)
        writer.println(handshakePing)
        writer.println(buildLanHandshakePingJson(resolvedChildId, resolvedPairingCode, command = "REQUEST_GPS_NOW"))

        val lanPingJob = launch {
          while (isActive && sock.isConnected && !sock.isClosed) {
            delay(25_000L)
            try {
              writer.println("""{"type":"LAN_PING","ts":${System.currentTimeMillis()}}""")
              if (writer.checkError()) {
                try { sock.close() } catch (_: Exception) {}
                break
              }
            } catch (_: Exception) {
              try { sock.close() } catch (_: Exception) {}
              break
            }
          }
        }

        try {
          var consecutiveTimeouts = 0
          while (sock.isConnected && !sock.isClosed) {
            val line = try {
              val readLineRes = reader.readLine()
              consecutiveTimeouts = 0
              readLineRes
            } catch (_: java.net.SocketTimeoutException) {
              consecutiveTimeouts++
              if (consecutiveTimeouts >= 2) break
              // Единичный таймаут (например, после паузы Doze): шлём контрольный LAN_PING и даём 6с на ответ
              try {
                sock.soTimeout = 6_000
                writer.println("""{"type":"LAN_PING","ts":${System.currentTimeMillis()}}""")
                if (writer.checkError()) break
                val probeLine = reader.readLine() ?: break
                sock.soTimeout = 90_000
                consecutiveTimeouts = 0
                probeLine
              } catch (_: Exception) {
                break
              }
            } ?: break
            handleIncomingJsonPacket("lan/in", line, isFromLan = true)
          }
        } finally {
          lanPingJob.cancel()
        }
      } catch (e: Exception) {
        Log.d(TAG, "Direct LAN socket connection to $cleanIp ended: ${e.message}")
      } finally {
        isConnectingLan.set(false)
        parentClientSocket = null
        parentSocketWriter = null
        _status.value = _status.value.copy(
          isLanSocketConnected = false,
          activeTransportLabel = computeActiveTransportLabel(lanConnectedOverride = false)
        )
      }
    }
  }

  internal fun shouldStartChildTcpServerForRole(role: String): Boolean {
    return role.trim().equals("CHILD", ignoreCase = true)
  }

  internal fun isLanPeerVerifiedAsTargetChild(
    role: String,
    incomingPairingCode: String,
    expectedPairingCode: String
  ): Boolean {
    if (!role.trim().equals("CHILD", ignoreCase = true)) return false
    val expectedClean = normalizePairingCode(expectedPairingCode)
    val incomingClean = normalizePairingCode(incomingPairingCode)
    if (expectedClean.length >= 6) {
      return incomingClean.length >= 6 && incomingClean == expectedClean
    }
    return true
  }

  internal fun buildChildLanHelloAckJson(
    childId: Long,
    pairingCode: String,
    nowMs: Long = System.currentTimeMillis()
  ): String {
    val cleanCode = pairingCode.trim()
    val cid = if (childId > 0L) childId else 1L
    return """{"type":"LAN_HELLO_ACK","role":"CHILD","childId":$cid,"pairingCode":"$cleanCode","ts":$nowMs}"""
  }

  internal fun buildParentLanHelloJson(
    targetChildId: Long,
    pairingCode: String,
    nowMs: Long = System.currentTimeMillis()
  ): String {
    val cleanCode = pairingCode.trim()
    val cid = if (targetChildId > 0L) targetChildId else 1L
    return """{"type":"LAN_HELLO","role":"PARENT","childId":$cid,"pairingCode":"$cleanCode","ts":$nowMs}"""
  }

  internal fun buildLanHandshakePingJson(
    targetChildId: Long,
    pairingCode: String,
    command: String = "PING",
    nowMs: Long = System.currentTimeMillis()
  ): String {
    val cleanCode = pairingCode.trim()
    val cid = if (targetChildId > 0L) targetChildId else 1L
    val codePart = if (cleanCode.isNotBlank()) ""","pairingCode":"$cleanCode"""" else ""
    return """{"type":"CMD","childId":$cid$codePart,"command":"$command","payload":"LAN_P2P","timestamp":$nowMs}"""
  }

  private val isScanningLanSubnet = java.util.concurrent.atomic.AtomicBoolean(false)
  @Volatile private var lastLanSubnetScanMs: Long = 0L

  /**
   * Pro 31: Определяет, допустимо ли слепое сканирование всей /24 Wi-Fi подсети по порту 49152.
   * Порт 49152 — стандартный порт UPnP/ONVIF у видеорегистраторов (DVR/NVR), роутеров и Smart TV,
   * поэтому слепое сканирование 254 адресов при наличии облака или когда ребёнок в другой подсети
   * (например 192.168.0.x vs 192.168.1.x) запрещено — адрес ребёнка берётся напрямую из Firebase/MQTT/UDP.
   */
  internal fun shouldRunBlindLanSubnetScan(
    myIp: String,
    knownChildLanIp: String?,
    hasLiveWanOrCloud: Boolean,
    explicitManualForce: Boolean
  ): Boolean {
    if (!explicitManualForce) return false
    if (hasLiveWanOrCloud) return false
    val cleanChildIp = knownChildLanIp?.trim().orEmpty()
    if (cleanChildIp.isNotBlank() && !isSameLocalSubnet(myIp, cleanChildIp)) {
      return false
    }
    return true
  }

  /**
   * Pro 31: Подключается к известному IP ребёнка (из Firebase Rendezvous / MQTT / UDP-маяка) в той же Wi-Fi подсети.
   * Больше НЕ сканирует вслепую все 254 адреса подсети на порту 49152 (чтобы не дёргать DVR-регистраторы, роутеры и ТВ!).
   */
  fun scanLocalWifiSubnetForChild(knownChildId: Long = 0L, force: Boolean = false) {
    if (currentRole == "CHILD") return
    if (_status.value.isLanSocketConnected && parentClientSocket?.isConnected == true) return
    val myIp = wifiIpv4() ?: return
    val parts = myIp.split(".")
    if (parts.size != 4) return
    val now = System.currentTimeMillis()
    val cooldownMs = if (force) 5_000L else 35_000L
    if (now - lastLanSubnetScanMs < cooldownMs) return
    if (!isScanningLanSubnet.compareAndSet(false, true)) return
    lastLanSubnetScanMs = now

    scope.launch {
      try {
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
        val myLastOctet = parts[3].toIntOrNull() ?: -1
        val targetCid = if (knownChildId > 0L) knownChildId
        else RealtimeCloudRelay.getAllCachedChildren().firstOrNull()?.id ?: 1L

        val nowScanMs = System.currentTimeMillis()
        fun isRejectedNonChild(ip: String): Boolean {
          val ts = rejectedNonChildLanIps[ip] ?: return false
          return isRejectedNonChildLanIpFresh(ts, nowScanMs)
        }

        // 1. Сначала мгновенно пробуем точный известный IP ребёнка (из Firebase, кэша LAN или статуса)
        val cloudLanIp = try {
          FirestoreCloudBridge.getBrokerRendezvousForChild(targetCid)?.activeLanIp?.trim().orEmpty()
        } catch (_: Exception) {
          ""
        }
        val knownChildIp = cloudLanIp.ifBlank {
          childLanIps[targetCid].orEmpty().ifBlank { _status.value.childLanIp }
        }.trim()
        val priorityIps = linkedSetOf<String>()
        if (cloudLanIp.isNotBlank() && isSameLocalSubnet(myIp, cloudLanIp) && cloudLanIp != myIp && !isRejectedNonChild(cloudLanIp)) {
          priorityIps.add(cloudLanIp)
        }
        childLanIps[targetCid]?.let { if (isSameLocalSubnet(myIp, it) && it != myIp && !isRejectedNonChild(it)) priorityIps.add(it) }
        _status.value.childLanIp.takeIf { isSameLocalSubnet(myIp, it) && it != myIp && !isRejectedNonChild(it) }?.let { priorityIps.add(it) }
        for (ip in priorityIps) {
          lastLanConnectAttemptByIp.remove(ip)
          if (probeTcpPort(ip, TCP_PORT, 450)) {
            connectToChildLanIp(ip, targetCid)
            return@launch
          }
        }

        // 2. Pro 31: Слепой опрос всей /24 подсети выполняется ТОЛЬКО при полном отсутствии облачной/WAN связи
        // и ручном принудительном поиске (и никогда, если известный IP ребёнка в другой подсети!).
        val hasLiveWanOrCloud = _status.value.isGlobalTcpSocketConnected ||
          FirestoreCloudBridge.cloudConnectedFlow.value
        if (!shouldRunBlindLanSubnetScan(
            myIp = myIp,
            knownChildLanIp = knownChildIp,
            hasLiveWanOrCloud = hasLiveWanOrCloud,
            explicitManualForce = force
          )
        ) {
          return@launch
        }

        val wifi = wifiNetwork()
        val foundIps = java.util.Collections.synchronizedList(mutableListOf<String>())
        val candidates = (1..254).filter { it != myLastOctet }.map { "$prefix.$it" }.filterNot { isRejectedNonChild(it) }
        val batchSize = 8
        for (batch in candidates.chunked(batchSize)) {
          if (_status.value.isLanSocketConnected) break
          val jobs = batch.map { ip ->
            launch(ioDispatcher) {
              if (probeTcpPort(ip, TCP_PORT, 320, wifi)) {
                foundIps.add(ip)
              }
            }
          }
          jobs.forEach { it.join() }
          if (foundIps.isNotEmpty()) break
        }
        val discovered = synchronized(foundIps) { foundIps.toList() }
        for (ip in discovered) {
          if (_status.value.isLanSocketConnected) break
          Log.d(TAG, "Offline LAN /24 scan discovered candidate on $ip:$TCP_PORT — verifying CHILD handshake...")
          lastLanConnectAttemptByIp.remove(ip)
          connectToChildLanIp(ip, targetCid)
          delay(1_200L)
        }
      } catch (_: Exception) {
      } finally {
        isScanningLanSubnet.set(false)
      }
    }
  }

  private fun probeTcpPort(ip: String, port: Int, timeoutMs: Int, wifi: Network? = wifiNetwork()): Boolean {
    var s: Socket? = null
    return try {
      s = if (wifi != null) {
        try { wifi.socketFactory.createSocket() as Socket } catch (_: Exception) { Socket() }
      } else Socket()
      s.connect(InetSocketAddress(ip, port), timeoutMs)
      true
    } catch (_: Exception) {
      false
    } finally {
      try { s?.close() } catch (_: Exception) {}
    }
  }

  private fun stopChildTcpServer() {
    try { childServerSocket?.close() } catch (_: Exception) {}
    childServerSocket = null
    childTcpServerRunning.set(false)
  }

  private fun startChildTcpServerIfNeeded() {
    if (!shouldStartChildTcpServerForRole(currentRole)) {
      stopChildTcpServer()
      return
    }
    if (!childTcpServerRunning.compareAndSet(false, true)) return
    scope.launch(blockingSocketDispatcher) {
      try {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(TCP_PORT))
        childServerSocket = server
        while (isActive && !server.isClosed && shouldStartChildTcpServerForRole(currentRole)) {
          val client = server.accept()
          client.keepAlive = true
          client.tcpNoDelay = true
          client.soTimeout = 95_000
          val clientIp = client.inetAddress?.hostAddress ?: "Parent"
          val writer = PrintWriter(OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8), true)
          connectedParentClients.add(writer)
          connectedParentClientSockets.add(client)
          _status.value = _status.value.copy(
            isLanSocketConnected = true,
            childLanIp = clientIp,
            activeTransportLabel = computeActiveTransportLabel(lanConnectedOverride = true)
          )
          val activeCid = thisDeviceBoundChildId.takeIf { it > 0L } ?: 1L
          val activeCode = thisDeviceBoundPairingCode.ifBlank {
            appContext?.let { try { com.example.util.BootPrefs.load(it).pairingCode } catch (_: Exception) { "" } }.orEmpty()
          }
          // v3.3.37 Pro 7: Первым кадром подтверждаем родителю, что мы именно телефон CHILD с этим pairingCode!
          try {
            writer.println(buildChildLanHelloAckJson(activeCid, activeCode))
          } catch (_: Exception) {}

          markParentPresenceActive(activeCid)
          scope.launch {
            try {
              if (currentRole == "CHILD") {
                RealtimeCloudRelay.publishChildPong(activeCid)
              }
            } catch (_: Exception) {}
          }

          scope.launch(blockingSocketDispatcher) {
            try {
              val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
              while (client.isConnected && !client.isClosed) {
                val line = reader.readLine() ?: break
                if (line.contains("\"LAN_HELLO\"")) {
                  try {
                    val codeNow = thisDeviceBoundPairingCode.ifBlank { activeCode }
                    writer.println(buildChildLanHelloAckJson(activeCid, codeNow))
                  } catch (_: Exception) {
                    break
                  }
                  continue
                }
                if (line.contains("\"LAN_PING\"")) {
                  try {
                    writer.println("""{"type":"LAN_PONG","ts":${System.currentTimeMillis()}}""")
                  } catch (_: Exception) {
                    break
                  }
                  continue
                }
                handleIncomingJsonPacket("lan/in", line, isFromLan = true)
              }
            } catch (_: Exception) {
            } finally {
              connectedParentClients.remove(writer)
              connectedParentClientSockets.remove(client)
              try { client.close() } catch (_: Exception) {}
              if (connectedParentClients.isEmpty()) {
                _status.value = _status.value.copy(
                  isLanSocketConnected = false,
                  activeTransportLabel = computeActiveTransportLabel(lanConnectedOverride = false)
                )
              }
            }
          }
        }
      } catch (e: Exception) {
        Log.d(TAG, "ServerSocket bind notice: ${e.message}")
        if (currentRole == "CHILD" && !isActive.not()) {
          com.example.util.DeviceControlDebugger.logEvent(
            action = "LAN_СЕРВЕР_СБОЙ",
            details = "Локальный TCP-сервер ребёнка :$TCP_PORT остановлен (${e.message?.take(120) ?: "error"})",
            status = "WARNING",
            source = "CHILD"
          )
        }
      } finally {
        try { childServerSocket?.close() } catch (_: Exception) {}
        childServerSocket = null
        childTcpServerRunning.set(false)
      }
    }
  }

  private fun sendSingleChildLanBeaconNow() {
    if (currentRole != "CHILD" || LiveLocationTracker.isEmulator()) return
    val wifiIp = wifiIpv4() ?: return
    if (wifiIp.isBlank() || wifiIp == "0.0.0.0" || wifiIp == "127.0.0.1") return
    scope.launch {
      var udpSocket: DatagramSocket? = null
      try {
        udpSocket = try { DatagramSocket(0, InetAddress.getByName(wifiIp)) } catch (_: Exception) { DatagramSocket() }
        udpSocket.broadcast = true
        val cachedChild = RealtimeCloudRelay.getCachedChild(thisDeviceBoundChildId)
        val codeNow = cachedChild?.pairingCode?.takeIf { it.isNotBlank() } ?: thisDeviceBoundPairingCode
        val beacon = JSONObject().apply {
          put("type", "P2P_BEACON")
          put("role", "CHILD")
          put("childId", thisDeviceBoundChildId.takeIf { it > 0L } ?: 1L)
          if (codeNow.isNotBlank()) put("pairingCode", codeNow)
          if (cachedChild != null && cachedChild.name.isNotBlank()) put("name", cachedChild.name)
          put("lanIp", wifiIp)
          put("port", TCP_PORT)
          put("appVersion", BuildConfig.VERSION_NAME)
          put("ts", System.currentTimeMillis())
        }.toString().toByteArray(Charsets.UTF_8)
        try { udpSocket.send(DatagramPacket(beacon, beacon.size, InetAddress.getByName("255.255.255.255"), UDP_DISCOVERY_PORT)) } catch (_: Exception) {}
        val parts = wifiIp.split(".")
        if (parts.size == 4) {
          try { udpSocket.send(DatagramPacket(beacon, beacon.size, InetAddress.getByName("${parts[0]}.${parts[1]}.${parts[2]}.255"), UDP_DISCOVERY_PORT)) } catch (_: Exception) {}
        }
      } catch (_: Exception) {
      } finally {
        try { udpSocket?.close() } catch (_: Exception) {}
      }
    }
  }

  fun broadcastUdpJson(json: JSONObject, targetIp: String? = null) {
    scope.launch {
      var udpSocket: DatagramSocket? = null
      try {
        val localIp = wifiIpv4()
        udpSocket = if (localIp != null) {
          DatagramSocket(0, InetAddress.getByName(localIp))
        } else {
          DatagramSocket()
        }
        udpSocket.broadcast = true
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > 16000) return@launch
        val myIp = getLocalIpv4Address()

        if (!targetIp.isNullOrBlank() && targetIp != "0.0.0.0" && targetIp != "127.0.0.1") {
          try {
            val unicastAddr = InetAddress.getByName(targetIp.trim())
            udpSocket.send(DatagramPacket(bytes, bytes.size, unicastAddr, UDP_DISCOVERY_PORT))
          } catch (_: Exception) {}
        }

        try {
          val broadcastAddr = InetAddress.getByName("255.255.255.255")
          udpSocket.send(DatagramPacket(bytes, bytes.size, broadcastAddr, UDP_DISCOVERY_PORT))
        } catch (_: Exception) {}

        val parts = myIp.split(".")
        if (parts.size == 4) {
          try {
            val subnetBroadcast = InetAddress.getByName("${parts[0]}.${parts[1]}.${parts[2]}.255")
            udpSocket.send(DatagramPacket(bytes, bytes.size, subnetBroadcast, UDP_DISCOVERY_PORT))
          } catch (_: Exception) {}
        }
      } catch (_: Exception) {
      } finally {
        try { udpSocket?.close() } catch (_: Exception) {}
      }
    }
  }

  internal fun buildLegacyChildTargetIds(
    targetId: Long,
    aliasId: Long? = null,
    pairingCode: String = "",
    knownChildCount: Int = 1
  ): LinkedHashSet<Long> {
    val cleanCode = normalizePairingCode(pairingCode)
    return linkedSetOf(if (targetId > 0L) targetId else 1L).apply {
      if (aliasId != null && aliasId > 0L) add(aliasId)
      if (knownChildCount <= 1) add(1L)
      // v3.3.37 Pro 2: Старые клиенты ребёнка (3.3.35 Pro: 95) НЕ подписаны на cmd/code_XXXXXX,
      // а слушают строго свой числовой слот cmd/<boundChildId> и отсекают чужие пакеты по 6-значному pairingCode!
      // Поэтому при известном 6-значном pairingCode дублируем пакет в слоты 1..5 — его примет ТОЛЬКО наш ребёнок.
      if (cleanCode.length >= 6) {
        for (slot in 1L..5L) add(slot)
      }
    }
  }

  internal fun pairLookupTopics(): List<String> = listOf(
    "$TOPIC_STATE/pair_req",
    "$TOPIC_STATE/pair_lookup"
  )

  fun requestPairingCodeDiscovery(code: String) {
    val cleanCode = code.trim().replace(" ", "")
    if (cleanCode.isBlank()) return
    val req = JSONObject().apply {
      put("type", "PAIR_LOOKUP_REQ")
      put("pairingCode", cleanCode)
      put("requesterIp", getLocalIpv4Address())
      put("ts", System.currentTimeMillis())
    }
    broadcastUdpJson(req)
    // v3.3.37 Pro 2: Pro:95 ребёнок подписан именно на state/pair_req (а не pair_lookup)!
    for (topic in pairLookupTopics()) {
      publishTcpSocketPacket(topic, req, retain = false)
    }
  }

  private fun startChildUdpBeaconLoop() {
    scope.launch {
      var udpSocket: DatagramSocket? = null
      var boundSocketIp: String? = null
      try {
        while (isActive) {
          // Экономия батареи: при выключенном экране на телефоне ребёнка НЕ шлём широковещательные
          // UDP-маяки по Wi-Fi каждые 30 секунд (экономим пробуждения Wi-Fi радиомодуля).
          val childScreenOff = currentRole == "CHILD" && appContext?.let {
            !com.example.util.DeviceUsageTracker.isInteractive(it)
          } == true
          val wanActive = hasAnyPrimaryWanConnected()
          val lanConnected = _status.value.isLanSocketConnected || connectedParentClients.isNotEmpty()
          if (!shouldRunChildLanBeacon(currentRole == "CHILD", childScreenOff, wanActive, lanConnected)) {
            awaitNetworkWakeOrDelay(if (childScreenOff) 600_000L else 120_000L)
            continue
          }
          // Маяк живёт только в Wi-Fi сети (LAN). По 4G его слать нельзя — и родитель
          // его там не услышит, и трафик/батарея тратится зря.
          val wifiIp = wifiIpv4()
          _status.value = _status.value.copy(localDeviceIp = getLocalIpv4Address())
          if (!wifiIp.isNullOrBlank() && wifiIp != "0.0.0.0" && wifiIp != "127.0.0.1") {
            // Pro 26: При смене Wi-Fi сети и IP-адреса пересоздаём DatagramSocket,
            // иначе сокет остаётся привязан к старому локальному IP и молча падает с ENETUNREACH!
            if (udpSocket == null || udpSocket.isClosed || shouldRebindUdpBeaconSocket(boundSocketIp, wifiIp)) {
              val prevIp = boundSocketIp
              try { udpSocket?.close() } catch (_: Exception) {}
              udpSocket = try {
                DatagramSocket(0, InetAddress.getByName(wifiIp))
              } catch (_: Exception) {
                DatagramSocket()
              }.apply {
                broadcast = true
              }
              boundSocketIp = wifiIp
              if (prevIp != null && prevIp != wifiIp) {
                com.example.util.DeviceControlDebugger.logEvent(
                  "LAN_МАЯК_СМЕНА_IP",
                  "Перепривязка UDP-маяка LAN на новый Wi-Fi IP: $prevIp -> $wifiIp (порт TCP:$TCP_PORT)",
                  "INFO",
                  if (currentRole == "CHILD") "CHILD" else "PARENT"
                )
              }
            }
            val activeSocket = udpSocket
            if (activeSocket != null && currentRole == "CHILD" && !LiveLocationTracker.isEmulator()) {
              val cachedChild = RealtimeCloudRelay.getCachedChild(thisDeviceBoundChildId)
              val codeNow = cachedChild?.pairingCode?.takeIf { it.isNotBlank() } ?: thisDeviceBoundPairingCode
              val beacon = JSONObject().apply {
                put("type", "P2P_BEACON")
                put("role", "CHILD")
                put("childId", thisDeviceBoundChildId.takeIf { it > 0L } ?: 1L)
                if (codeNow.isNotBlank()) put("pairingCode", codeNow)
                if (cachedChild != null && cachedChild.name.isNotBlank()) {
                  put("name", cachedChild.name)
                }
                put("lanIp", wifiIp)
                put("port", TCP_PORT)
                put("appVersion", BuildConfig.VERSION_NAME)
                put("ts", System.currentTimeMillis())
              }.toString().toByteArray(Charsets.UTF_8)

              var sendFailed = false
              try {
                val broadcastAddr = InetAddress.getByName("255.255.255.255")
                activeSocket.send(DatagramPacket(beacon, beacon.size, broadcastAddr, UDP_DISCOVERY_PORT))
              } catch (_: Exception) {
                sendFailed = true
              }

              val parts = wifiIp.split(".")
              if (parts.size == 4) {
                try {
                  val subnetBroadcast = InetAddress.getByName("${parts[0]}.${parts[1]}.${parts[2]}.255")
                  activeSocket.send(DatagramPacket(beacon, beacon.size, subnetBroadcast, UDP_DISCOVERY_PORT))
                } catch (_: Exception) {
                  sendFailed = true
                }
              }
              if (sendFailed) {
                // При сетевой ошибке сбрасываем привязку сокета, чтобы на следующей итерации открыть чистый
                try { activeSocket.close() } catch (_: Exception) {}
                udpSocket = null
                boundSocketIp = null
              }
            } else if (currentRole != "CHILD") {
              // Parent role: broadcast known child profiles over LAN UDP so Child phones on same Wi-Fi can pair immediately!
              RealtimeCloudRelay.broadcastCachedChildrenOverLanUdp()
            }
          }
          // v3.3.37 Pro 5: Пока нет прямого LAN-соединения на Wi-Fi — шлём маяк каждые 15 с для быстрого обнаружения!
          val beaconDelay = if (lanConnected) 120_000L else 15_000L
          delay(beaconDelay)
        }
      } catch (_: Exception) {
      } finally {
        try { udpSocket?.close() } catch (_: Exception) {}
      }
    }
  }

  private fun startUdpDiscoveryListener() {
    scope.launch {
      // v3.3.37 Pro 5: Устойчивый цикл с привязкой строго к wildcard 0.0.0.0 + broadcast=true!
      // На Android/Linux привязка DatagramSocket к локальному unicast IP (192.168.0.x) заставляет ядро
      // молча отбрасывать 100% широковещательных UDP-маяков (255.255.255.255 и 192.168.0.255)!
      while (isActive) {
        var socket: DatagramSocket? = null
        try {
          socket = DatagramSocket(null)
          socket.reuseAddress = true
          socket.broadcast = true
          socket.bind(InetSocketAddress(UDP_DISCOVERY_PORT))
          val buf = ByteArray(16384)
          while (isActive && !socket.isClosed) {
            val packet = DatagramPacket(buf, buf.size)
            socket.receive(packet)
            val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
            if (text.startsWith("{")) {
              val json = JSONObject(text)
              val bType = json.optString("type")
              val senderIp = packet.address?.hostAddress ?: ""
              val myIp = getLocalIpv4Address()
              when (bType) {
                "P2P_BEACON" -> {
                  val childIp = json.optString("lanIp", senderIp)
                  val cid = json.optLong("childId", 0L)
                  if (childIp.isNotBlank() && childIp != myIp && currentRole != "CHILD") {
                    if (cid > 0L) {
                      childLanIps[cid] = childIp
                    }
                    _status.value = _status.value.copy(childLanIp = childIp)
                    connectToChildLanIp(childIp, cid)
                  }
                }
                "PC_BEACON" -> {
                  val pcIp = json.optString("ip", senderIp)
                  val pcPort = json.optInt("port", 8765)
                  val pcName = json.optString("pc_name", "Windows ПК")
                  val pCode = json.optString("pairing_code", "101-701")
                  val pId = json.optString("pc_id", "")
                  com.example.data.pc.PcBlockerClient.onUdpBeaconReceived(pcName, pcIp, pcPort, pCode, pId)
                }
                "CHILD_STATE", "CHILD_PATCH" -> {
                  RealtimeCloudRelay.ingestImmediateStateJson(json)
                  val isFromChild = json.optBoolean("isChildDevice", false)
                  val childIp = json.optString("lanIp", senderIp)
                  val cid = json.optLong("id", json.optLong("childId", 0L))
                  if (isFromChild && childIp.isNotBlank() && childIp != myIp && currentRole != "CHILD") {
                    if (cid > 0L) childLanIps[cid] = childIp
                    connectToChildLanIp(childIp, cid)
                  }
                }
                "PAIR_LOOKUP_REQ" -> {
                  val reqIp = json.optString("requesterIp", senderIp).ifBlank { senderIp }
                  val reqCode = json.optString("pairingCode", "")
                  if (reqIp != myIp) {
                    if (currentRole == "CHILD") {
                      val wifiIp = wifiIpv4()
                      if (!wifiIp.isNullOrBlank()) {
                        val cachedChild = RealtimeCloudRelay.getCachedChild(thisDeviceBoundChildId)
                        val replyBeacon = JSONObject().apply {
                          put("type", "P2P_BEACON")
                          put("childId", thisDeviceBoundChildId.takeIf { it > 0L } ?: 1L)
                          if (cachedChild != null && cachedChild.pairingCode.isNotBlank()) {
                            put("pairingCode", cachedChild.pairingCode)
                            put("name", cachedChild.name)
                          }
                          put("lanIp", wifiIp)
                          put("port", TCP_PORT)
                          put("appVersion", BuildConfig.VERSION_NAME)
                          put("ts", System.currentTimeMillis())
                        }
                        broadcastUdpJson(replyBeacon, targetIp = reqIp)
                      }
                      if (shouldReplyToPairLookupOnChild(currentRole, reqCode, thisDeviceBoundPairingCode)) {
                        val nowLookupMs = System.currentTimeMillis()
                        if (nowLookupMs - lastPairLookupChildPongMs >= 3_000L) {
                          lastPairLookupChildPongMs = nowLookupMs
                          val cid = thisDeviceBoundChildId.takeIf { it > 0L } ?: 1L
                          scope.launch {
                            RealtimeCloudRelay.publishChildPong(cid)
                          }
                        }
                      }
                    }
                    RealtimeCloudRelay.rebroadcastAllChildrenForPairing(reqIp)
                  }
                }
              }
            }
          }
        } catch (_: Exception) {
        } finally {
          try { socket?.close() } catch (_: Exception) {}
        }
        delay(3_000L)
      }
    }
  }

  /**
   * Persistent Raw Binary TCP Socket Loop (MQTT 3.1.1 wire protocol over raw Socket).
   * Subscribes to TOPIC_WILDCARD_ALL ("kidsguard/eb6ecfcf/v32/#") so every child has its own
   * retained state, screen, lock, and command subtopics without ever overwriting another child!
   */
  @Volatile
  private var childScreenInteractiveFlag: Boolean = true

  fun onChildScreenStateChanged(isInteractive: Boolean) {
    childScreenInteractiveFlag = isInteractive
    if (isInteractive) {
      signalNetworkWake()
    }
  }

  private fun isChildInLowPowerSleep(): Boolean {
    if (currentRole != "CHILD") return false
    val interactive = appContext?.let {
      com.example.util.DeviceUsageTracker.isInteractive(it)
    } ?: childScreenInteractiveFlag
    return !interactive
  }

  internal fun computeChildPingIntervalMs(isChildRole: Boolean, isScreenOff: Boolean): Long {
    return when {
      !isChildRole -> 25_000L
      // v3.3.37 Pro 13: 55с при выключенном экране удерживает NAT-таблицу домашнего Wi-Fi роутера
      // живой (роутеры часто рвут молчащие TCP-сессии через 60–120с) при расходе всего ~2 байта/мин!
      isScreenOff -> 55_000L
      else -> 40_000L
    }
  }

  internal fun shouldRunChildLanBeacon(
    isChildRole: Boolean,
    isScreenOff: Boolean,
    wanConnected: Boolean,
    lanConnected: Boolean = false
  ): Boolean {
    if (!isChildRole) return true
    if (isScreenOff) return false
    // v3.3.37 Pro 5: В Wi-Fi сети всегда шлём LAN-маяк, пока нет живого прямого LAN-подключения с родителем —
    // даже если открыт облачный WAN-канал (который может быть на другом брокере или подвисшим).
    return !lanConnected
  }

  // v3.3.37 Pro 14: По-семейный координатор 2 независимых WAN-брокеров на ребёнке (EMQX + HiveMQ, макс. 2 канала)!
  // Внутри каждого семейства держится строго 1 канал (приоритет TLS WSS, мгновенный failover на TCP:1883).
  internal const val MAX_CHILD_WAN_BROKER_FAMILIES = 2
  internal const val MQTT_KEEPALIVE_SECONDS = 240
  internal const val TCP_READ_TIMEOUT_MS = 280_000

  private val childWanLeaseLock = Any()
  @Volatile private var activeChildWanLeaseOwner: String? = null
  @Volatile private var activeChildWanLeasePriority: Int = Int.MAX_VALUE
  @Volatile private var activeChildWanLeaseAcquiredMs: Long = 0L
  private val activeChildFamilyLeaseOwner = ConcurrentHashMap<String, String>()
  private val activeChildFamilyLeaseAcquiredMs = ConcurrentHashMap<String, Long>()
  internal val localProcessOriginId: String = UUID.randomUUID().toString().replace("-", "").take(8)

  internal fun shouldReclaimStaleChildWanLease(
    currentLeaseOwner: String?,
    leaseAcquiredMs: Long,
    nowMs: Long,
    activeChildWanCount: Int,
    staleTimeoutMs: Long = 20_000L
  ): Boolean {
    if (currentLeaseOwner == null) return false
    if (activeChildWanCount > 0) return false
    if (leaseAcquiredMs <= 0L) return true
    return (nowMs - leaseAcquiredMs) >= staleTimeoutMs
  }

  internal fun shouldAllowChildWanConnect(
    isChildRole: Boolean,
    brokerPriority: Int,
    activeChildWanCount: Int,
    currentLeaseOwner: String?,
    myLeaseId: String,
    vpsEnabledAndConnected: Boolean
  ): Boolean {
    if (!isChildRole) return true
    if (vpsEnabledAndConnected && brokerPriority > 0) return false
    if (activeChildWanCount >= MAX_CHILD_WAN_BROKER_FAMILIES) return false
    if (currentLeaseOwner != null && currentLeaseOwner != myLeaseId) return false
    return true
  }

  internal fun shouldAllowChildFamilyWanConnect(
    isChildRole: Boolean,
    brokerFamily: String,
    activeSocketsInFamily: Int,
    currentFamilyLeaseOwner: String?,
    myLeaseId: String,
    vpsEnabledAndConnected: Boolean
  ): Boolean {
    if (!isChildRole) return true
    if (brokerFamily == "MOSQUITTO") return false
    if (vpsEnabledAndConnected && brokerFamily != "VPS") return false
    if (activeSocketsInFamily >= 1) return false
    if (currentFamilyLeaseOwner != null && currentFamilyLeaseOwner != myLeaseId) return false
    return true
  }

  private fun activeChildSocketsInFamily(family: String): Int {
    if (family == "VPS") return if (vpsEnabled && vpsConnected) 1 else 0
    var count = 0
    for (lbl in activeWssBrokerLabels.values) {
      if (brokerFamilyOf(lbl) == family) count++
    }
    for (lbl in activeTcpBrokerLabels.values) {
      if (brokerFamilyOf(lbl) == family) count++
    }
    return count
  }

  private fun hasActiveWssInFamily(family: String): Boolean {
    return activeWssBrokerLabels.values.any { brokerFamilyOf(it) == family }
  }

  private fun tryAcquireChildFamilyWanLease(family: String, leaseId: String): Boolean {
    if (currentRole != "CHILD") return true
    synchronized(childWanLeaseLock) {
      val now = System.currentTimeMillis()
      val activeInFamily = activeChildSocketsInFamily(family)
      val currentOwner = activeChildFamilyLeaseOwner[family]
      val acquiredAt = activeChildFamilyLeaseAcquiredMs[family] ?: 0L
      if (shouldReclaimStaleChildWanLease(currentOwner, acquiredAt, now, activeInFamily)) {
        activeChildFamilyLeaseOwner.remove(family)
        activeChildFamilyLeaseAcquiredMs.remove(family)
      }
      val allowed = shouldAllowChildFamilyWanConnect(
        isChildRole = true,
        brokerFamily = family,
        activeSocketsInFamily = activeInFamily,
        currentFamilyLeaseOwner = activeChildFamilyLeaseOwner[family],
        myLeaseId = leaseId,
        vpsEnabledAndConnected = vpsEnabled && vpsConnected
      )
      if (!allowed) return false
      activeChildFamilyLeaseOwner[family] = leaseId
      activeChildFamilyLeaseAcquiredMs[family] = now
      return true
    }
  }

  private fun releaseChildFamilyWanLease(family: String, leaseId: String, wakeFailover: Boolean = true) {
    var released = false
    synchronized(childWanLeaseLock) {
      if (activeChildFamilyLeaseOwner[family] == leaseId) {
        activeChildFamilyLeaseOwner.remove(family)
        activeChildFamilyLeaseAcquiredMs.remove(family)
        released = true
      }
    }
    if (released && wakeFailover && currentRole == "CHILD" && activeChildSocketsInFamily(family) == 0) {
      signalNetworkWake()
    }
  }

  /**
   * Гарантирует инвариант: на телефоне ребёнка не более 1 сокета внутри каждого семейства (EMQX / HiveMQ)
   * и максимум 2 активных облачных брокера одновременно (или 1 VPS, если он включён).
   */
  private fun enforceChildFamilyWanSocket(
    family: String = "",
    keepWs: WebSocket? = null,
    keepTcp: Socket? = null,
    keepVps: Boolean = false
  ) {
    if (currentRole != "CHILD") return
    if (keepVps) {
      for (ws in publicWssSockets.toList()) {
        publicWssSockets.remove(ws)
        activeWssBrokerLabels.remove(ws)
        try { ws.close(1000, "vps_primary_child") } catch (_: Exception) {
          try { ws.cancel() } catch (_: Exception) {}
        }
      }
      for (s in globalSockets.toList()) {
        globalSockets.remove(s)
        activeTcpBrokerLabels.remove(s)
        try { s.close() } catch (_: Exception) {}
      }
      return
    }
    if (family.isBlank()) return
    val keptWss = keepWs ?: if (keepTcp == null) {
      publicWssSockets.firstOrNull { brokerFamilyOf(activeWssBrokerLabels[it] ?: "") == family }
    } else null
    for (ws in publicWssSockets.toList()) {
      val lbl = activeWssBrokerLabels[ws] ?: ""
      if (brokerFamilyOf(lbl) == family && ws !== keptWss) {
        publicWssSockets.remove(ws)
        activeWssBrokerLabels.remove(ws)
        try { ws.close(1000, "single_per_family_child") } catch (_: Exception) {
          try { ws.cancel() } catch (_: Exception) {}
        }
      }
    }
    val keptTcpSock = if (keptWss != null) null else (keepTcp ?: globalSockets.firstOrNull {
      brokerFamilyOf(activeTcpBrokerLabels[it] ?: "") == family
    })
    for (s in globalSockets.toList()) {
      val lbl = activeTcpBrokerLabels[s] ?: ""
      if (brokerFamilyOf(lbl) == family && s !== keptTcpSock) {
        globalSockets.remove(s)
        activeTcpBrokerLabels.remove(s)
        try { s.close() } catch (_: Exception) {}
      }
    }
  }

  private fun extractJsonStringFieldFast(rawJson: String, fieldName: String): String {
    val needle = "\"$fieldName\""
    val keyIdx = rawJson.indexOf(needle)
    if (keyIdx < 0) return ""
    val colonIdx = rawJson.indexOf(':', keyIdx + needle.length)
    if (colonIdx < 0) return ""
    val firstQuote = rawJson.indexOf('"', colonIdx + 1)
    if (firstQuote < 0) return ""
    val endQuote = rawJson.indexOf('"', firstQuote + 1)
    if (endQuote <= firstQuote) return ""
    return rawJson.substring(firstQuote + 1, endQuote)
  }

  /**
   * Pro.93: Строгая проверка входящей команды / блокировки на телефоне ребёнка.
   * Если 6-значный код пары известен — принимаются ТОЛЬКО команды с точно совпадающим кодом пары
   * (чужие устройства и тестовый веб-мост с другим/пустым кодом отбрасываются мгновенно).
   */
  internal fun isIncomingCommandAllowedForChild(
    isChildRole: Boolean,
    command: String,
    incomingPairingCode: String,
    expectedPairingCode: String,
    incomingChildId: Long = 0L,
    boundChildId: Long = 0L
  ): Boolean {
    if (!isChildRole) return true
    val expectedClean = normalizePairingCode(expectedPairingCode)
    val incomingClean = normalizePairingCode(incomingPairingCode)
    if (expectedClean.length >= 6) {
      // Строго требуем точное совпадение 6-значного кода пары (пустой/чужой код запрещён!)
      if (incomingClean.length < 6 || incomingClean != expectedClean) {
        return false
      }
    }
    if (boundChildId > 0L && incomingChildId > 0L && incomingChildId != boundChildId && expectedClean.length < 6) {
      return false
    }
    return true
  }

  internal fun shouldDropIncomingPacketOnChild(
    isChildRole: Boolean,
    rawJson: String,
    topic: String,
    ownOriginId: String = localProcessOriginId,
    expectedPairingCode: String = thisDeviceBoundPairingCode
  ): Boolean {
    if (!isChildRole) return false
    // 1. Мгновенно отсекаем само-эхо собственных пакетов ДО парсинга JSON (0% CPU!)
    if (ownOriginId.isNotBlank() && rawJson.contains("\"_o\":\"$ownOriginId\"")) {
      return true
    }
    // 2. Отсекаем пакеты, предназначенные строго для телефона Родителя или ПК
    if (topic.contains("/pc_") || topic.startsWith(TOPIC_SCREEN) || topic.endsWith("/screen")) {
      return true
    }
    if (rawJson.contains("\"DIRECT_SCREEN_FRAME\"") ||
      rawJson.contains("\"SCREEN_FRAME\"") ||
      rawJson.contains("\"CHILD_PONG\"") ||
      rawJson.contains("\"APPS_LIST\"") ||
      rawJson.contains("\"LOC_HISTORY\"") ||
      rawJson.contains("\"CHILD_DEBUG_LOGS\"") ||
      rawJson.contains("\"POWER_STATS\"") ||
      rawJson.contains("\"OFFLINE_HISTORY_BUNDLE\"") ||
      rawJson.contains("\"PC_STATE\"") ||
      rawJson.contains("\"PC_STREAM_FRAME\"") ||
      rawJson.contains("\"PC_SCREEN\"") ||
      rawJson.contains("\"PC_CHAT\"") ||
      rawJson.contains("\"PC_CHAT_CLEAR\"")
    ) {
      return true
    }
    // 3. Pro.93: Если код пары телефона ребёнка известен — ДО парсинга JSON отсекаем чужие и безымянные пакеты!
    val expectedClean = normalizePairingCode(expectedPairingCode)
    if (expectedClean.length >= 6) {
      val isPairingLookup = rawJson.contains("\"PAIR_LOOKUP_REQ\"") || topic.endsWith("/pair_req")
      val isGlobalRules = rawJson.contains("\"RULES_LIST\"") || topic.endsWith("/rules")
      val incomingCode = extractJsonStringFieldFast(rawJson, "pairingCode")
      val incomingClean = normalizePairingCode(incomingCode)
      if (!isPairingLookup) {
        if (isGlobalRules) {
          // Для RULES_LIST пропускаем если код совпал или не указан (общий список сайтов), но чужой код режем
          if (incomingClean.length >= 6 && incomingClean != expectedClean) return true
        } else {
          if (incomingClean.length < 6 || incomingClean != expectedClean) {
            return true
          }
        }
      }
    }
    return false
  }

  fun activeChildWanSocketCount(): Int {
    var count = publicWssSockets.size + globalTcpOuts.size
    if (vpsEnabled && vpsConnected) count += 1
    return count
  }

  fun activeChildCompatibleBrokerLabels(): Set<String> {
    val labels = LinkedHashSet<String>()
    if (vpsEnabled && vpsConnected) labels.add("VPS")
    for (lbl in activeWssBrokerLabels.values) {
      if (isChildCompatibleBrokerLabel(lbl)) labels.add(lbl)
    }
    for (lbl in activeTcpBrokerLabels.values) {
      if (isChildCompatibleBrokerLabel(lbl)) labels.add(lbl)
    }
    return labels
  }

  fun activeChildBrokerFamilyCount(): Int {
    val families = HashSet<String>()
    for (lbl in activeChildCompatibleBrokerLabels()) {
      families.add(brokerFamilyOf(lbl))
    }
    return families.size
  }

  fun hasAnyChildCompatibleWanConnected(): Boolean {
    return activeChildCompatibleBrokerLabels().isNotEmpty()
  }

  private fun hasAnyPrimaryWanConnected(): Boolean {
    return publicWssSockets.isNotEmpty() || globalTcpOuts.isNotEmpty() || (vpsEnabled && vpsConnected)
  }

  fun hasHealthyChildCompatibleWan(maxSilentMs: Long = 95_000L): Boolean {
    val connected = activeChildCompatibleBrokerLabels()
    if (connected.isEmpty()) return false
    val now = System.currentTimeMillis()
    if (isAnyChildCompatibleBrokerHealthy(connected, lastInboundByBrokerLabel, now, maxSilentMs)) {
      return true
    }
    return lastInboundByBrokerLabel.isEmpty() && isWanConnectionHealthy(
      hasOpenSocket = true,
      lastInboundMs = lastAnyWanInboundMs,
      nowMs = now,
      maxSilentMs = maxSilentMs
    )
  }

  fun areAllChildBrokerFamiliesHealthy(maxSilentMs: Long = 135_000L): Boolean {
    if (vpsEnabled && vpsConnected) {
      val vpsRx = lastInboundByBrokerLabel["VPS"] ?: lastAnyWanInboundMs
      return vpsRx > 0L && (System.currentTimeMillis() - vpsRx) in 0L..maxSilentMs
    }
    val connected = activeChildCompatibleBrokerLabels()
    val now = System.currentTimeMillis()
    val healthyFamilies = HashSet<String>()
    for (lbl in connected) {
      val rx = lastInboundByBrokerLabel[lbl] ?: 0L
      if (rx > 0L && (now - rx) in 0L..maxSilentMs) {
        healthyFamilies.add(brokerFamilyOf(lbl))
      }
    }
    return healthyFamilies.contains("EMQX") && healthyFamilies.contains("HIVEMQ")
  }

  fun hasHealthyLiveWan(maxSilentMs: Long = 95_000L): Boolean {
    return hasHealthyChildCompatibleWan(maxSilentMs)
  }

  private fun startGlobalBinaryTcpSocketLoop() {
    // Энергосберегающий режим «Основной + Резервный» (Primary + Failover):
    // На телефоне ребёнка при включённом экране держим 1 TCP + 1 WSS:443,
    // при выключенном экране — ТОЛЬКО 1 лёгкий канал! Резервные брокеры подключаются мгновенно при обрыве.
    TCP_RELAY_HOSTS.forEachIndexed { idx, relay ->
      scope.launch(blockingSocketDispatcher) {
        runBinaryTcpSocketLoop(relay.first, relay.second, brokerIndex = idx)
      }
    }
  }

  private suspend fun CoroutineScope.runBinaryTcpSocketLoop(host: String, port: Int, brokerIndex: Int = 0) {
    // v3.3.37 Pro 1: Ребёнок НЕ подключается к изолированному test.mosquitto.org, чтобы никогда
    // не оказываться на отдельном брокере в отрыве от родителей и ПК (EMQX / HiveMQ).
    if (currentRole == "CHILD" && host.contains("mosquitto", ignoreCase = true)) {
      return
    }
    var retryDelayMs = 1_500L
    val label = shortBrokerLabel("$host:$port")
    val family = brokerFamilyOf(label)
    val leaseId = "tcp_${brokerIndex}_$host"
    // Ступенчатый старт на ребёнке: даём TLS WSS (8084/8884) 2.5с на первичное подключение в каждом семействе.
    if (currentRole == "CHILD") {
      delay(2_500L + brokerIndex * 1_200L)
    }
    while (isActive) {
      val loopEpoch = networkEpoch.get()
      // В офлайне или без Wi-Fi (в режиме «Только Wi-Fi») ТИХО СПИМ по сигналу без 2-секундного шторма!
      if (!childNetworkAllowed()) {
        retryDelayMs = 1_500L
        awaitNetworkWakeOrDelay(180_000L, observedEpoch = loopEpoch)
        continue
      }
      // v3.3.37 Pro 14: По-семейная аренда (1 канал в EMQX + 1 канал в HiveMQ = двойной резерв 24/7).
      if (currentRole == "CHILD") {
        val sleepMode = isChildInLowPowerSleep()
        if (!tryAcquireChildFamilyWanLease(family, leaseId)) {
          retryDelayMs = 1_500L
          val standbyWaitMs = if (activeChildSocketsInFamily(family) == 0) 6_000L else if (sleepMode) 180_000L else 60_000L
          awaitNetworkWakeOrDelay(standbyWaitMs, observedEpoch = loopEpoch)
          continue
        }
      }
      var sock: Socket? = null
      var out: BufferedOutputStream? = null
      val epochBeforeTry = networkEpoch.get()
      try {
        val targetNet = if (currentRole == "CHILD" && !allowMobileData) currentWifiNetwork() else currentActiveInternetNetwork()
        if (currentRole == "CHILD" && !allowMobileData && targetNet == null) {
          releaseChildFamilyWanLease(family, leaseId, wakeFailover = false)
          awaitNetworkWakeOrDelay(10_000L, observedEpoch = loopEpoch)
          continue
        }
        // Привязываем TCP-сокет и DNS строго к актуальному объекту Network ОС, чтобы после 2-12ч офлайна
        // соединение не зависало на устаревшем системном маршруте!
        val targetAddr: InetSocketAddress = if (targetNet != null) {
          sock = try {
            targetNet.socketFactory.createSocket() as Socket
          } catch (_: Exception) {
            Socket().also { try { targetNet.bindSocket(it) } catch (_: Exception) {} }
          }
          val resolved = try {
            val allAddrs = targetNet.getAllByName(host)
            allAddrs.firstOrNull { it is Inet4Address } ?: allAddrs.firstOrNull()
          } catch (_: Exception) {
            null
          }
          if (resolved != null) InetSocketAddress(resolved, port) else InetSocketAddress(host, port)
        } else {
          sock = Socket()
          InetSocketAddress(host, port)
        }
        sock.connect(targetAddr, 4_500)
        sock.keepAlive = true
        sock.tcpNoDelay = true
        sock.soTimeout = 10_000
        val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
        out = BufferedOutputStream(sock.getOutputStream())

        val clientId = "kg_${UUID.randomUUID().toString().take(10)}"
        sendMqttConnect(out, clientId)
        val connAckType = inp.readUnsignedByte()
        val connAckLen = readRemainingLength(inp)
        val connAckBody = ByteArray(connAckLen)
        inp.readFully(connAckBody)

        if ((connAckType and 0xF0) == 0x20) {
          retryDelayMs = 1_500L
          // v3.3.37 Pro 14: Таймаут чтения 280 с (синхронизирован с keepalive 240 с и Doze-пульсом каждые 90 с)
          sock.soTimeout = TCP_READ_TIMEOUT_MS
          globalSockets.add(sock)
          globalTcpOuts.add(out)
          activeTcpOutBrokerLabels[out] = label
          activeTcpBrokerLabels[sock] = label
          if (currentRole == "CHILD") {
            enforceChildFamilyWanSocket(family = family, keepTcp = sock)
          }
          activeP2pBrokerHost = "$host:$port"
          _status.value = _status.value.copy(
            isGlobalTcpSocketConnected = true,
            activeTransportLabel = computeActiveTransportLabel(globalConnectedOverride = true)
          )
          announceChildOnlineOnWanConnected("TCP $host:$port")
          Log.d(TAG, "Connected persistent binary TCP socket to $host:$port")
          com.example.util.DeviceControlDebugger.logEvent(
            "P2P_БРОКЕР_ПОДКЛЮЧЕН",
            "Подключён P2P Воркер $host:$port ($label, роль: $currentRole) • Активные каналы: ${getConnectedWanSummary()}",
            "SUCCESS",
            "P2P"
          )

          val subscriptions = vpsSubscriptionTopics()
          val activeOut = out
          sendMqttSubscribe(activeOut, subscriptions)
          if (currentRole != "CHILD") {
            if (isPcCompatibleBrokerLabel(label)) {
              try { com.example.data.pc.PcBlockerClient.onWanBrokerConnected(label) } catch (_: Exception) {}
            }
            if (isChildCompatibleBrokerLabel(label)) {
              try { RealtimeCloudRelay.wakeKnownChildrenOnBrokerConnected(label) } catch (_: Exception) {}
            }
          }

          // Выгрузка retained-пакетов без удаления активных команд и замков
          launch {
            delay(200L)
            for ((retTopic, retJson) in retainedPacketsOutbox) {
              try {
                val body = ByteArrayOutputStream()
                writeUtf8String(body, retTopic)
                body.write(retJson.toString().toByteArray(Charsets.UTF_8))
                val bodyBytes = body.toByteArray()
                val pkt = ByteArrayOutputStream()
                pkt.write(0x31)
                encodeRemainingLength(pkt, bodyBytes.size)
                pkt.write(bodyBytes)
                synchronized(activeOut) {
                  activeOut.write(pkt.toByteArray())
                  activeOut.flush()
                }
              } catch (_: Exception) {}
            }
            if (currentRole == "CHILD") {
              broadcastImmediateChildOnlinePresence()
            }
          }

          val lastTcpInboundMs = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
          markWanInboundNow(lastTcpInboundMs.get(), label)
          val pingJob = launch {
            while (isActive && sock.isConnected && !sock.isClosed) {
              val pingDelayMs = computeChildPingIntervalMs(
                isChildRole = currentRole == "CHILD",
                isScreenOff = isChildInLowPowerSleep()
              )
              delay(pingDelayMs)
              // Если на ребёнке погас экран и в ЭТОМ ЖЕ семействе уже жив TLS WSS (или VPS) — мягко закрываем лишний TCP-дубль
              if (currentRole == "CHILD" && isChildInLowPowerSleep() && (hasActiveWssInFamily(family) || (vpsEnabled && vpsConnected))) {
                try { sock.close() } catch (_: Exception) {}
                break
              }
              val pingSentAt = System.currentTimeMillis()
              synchronized(activeOut) {
                try {
                  activeOut.write(byteArrayOf(0xC0.toByte(), 0x00))
                  activeOut.flush()
                } catch (_: Exception) {
                  try { sock.close() } catch (_: Exception) {}
                  break
                }
              }
              // v3.3.37 Pro 5: PINGRESP-сторож — если брокер не ответил за 12 с, TCP-сокет «зомби», рвём его сразу!
              delay(12_000L)
              if (isMqttSocketZombie(lastTcpInboundMs.get(), pingSentAt, System.currentTimeMillis(), timeoutMs = 11_500L)) {
                Log.w(TAG, "TCP broker $label zombie (no PINGRESP in 12s) — closing for instant failover")
                try { sock.close() } catch (_: Exception) {}
                break
              }
            }
          }

          try {
            while (isActive && sock.isConnected && !sock.isClosed) {
              val header = inp.readUnsignedByte()
              val remLen = readRemainingLength(inp)
              val payloadBytes = ByteArray(remLen)
              inp.readFully(payloadBytes)
              val rxNow = System.currentTimeMillis()
              lastTcpInboundMs.set(rxNow)
              markWanInboundNow(rxNow, label)

              val packetType = (header and 0xF0) shr 4
              if (packetType == 3 && remLen >= 2) {
                val topicLen = ((payloadBytes[0].toInt() and 0xFF) shl 8) or (payloadBytes[1].toInt() and 0xFF)
                if (remLen >= 2 + topicLen) {
                  val topic = String(payloadBytes, 2, topicLen, Charsets.UTF_8)
                  val qos = (header and 0x06) shr 1
                  val msgOffset = if (qos > 0) 2 + topicLen + 2 else 2 + topicLen
                  if (remLen > msgOffset) {
                    if (topic.contains("/pc_stream_bin")) {
                      com.example.data.pc.PcBlockerClient.ingestP2pStreamFrameBinary(
                        topic, payloadBytes, msgOffset, remLen - msgOffset
                      )
                    } else {
                      val jsonStr = String(payloadBytes, msgOffset, remLen - msgOffset, Charsets.UTF_8)
                      handleIncomingJsonPacket(topic, jsonStr, isFromLan = false, sourceBrokerLabel = label)
                    }
                  }
                }
              }
            }
          } finally {
            pingJob.cancel()
          }
        }
      } catch (e: Exception) {
        Log.d(TAG, "Binary TCP socket ($host:$port) reconnect: ${e.message}")
      } finally {
        if (out != null) {
          globalTcpOuts.remove(out)
          activeTcpOutBrokerLabels.remove(out)
        }
        if (sock != null) {
          globalSockets.remove(sock)
          activeTcpBrokerLabels.remove(sock)
        }
        try { sock?.close() } catch (_: Exception) {}
        releaseChildFamilyWanLease(family, leaseId, wakeFailover = true)
        val stillGlobal = globalTcpOuts.isNotEmpty() || publicWssSockets.isNotEmpty() || (vpsEnabled && vpsConnected)
        _status.value = _status.value.copy(
          isGlobalTcpSocketConnected = stillGlobal,
          activeTransportLabel = computeActiveTransportLabel(globalConnectedOverride = stillGlobal)
        )
      }
      // Ограниченный экспоненциальный backoff (1.5с -> 30с), мгновенно сбрасываемый при смене/возврате сети!
      if (networkEpoch.get() != epochBeforeTry) {
        retryDelayMs = 1_500L
      }
      val jitter = (0..600).random().toLong()
      val epochBeforeWait = networkEpoch.get()
      awaitNetworkWakeOrDelay(retryDelayMs + jitter, observedEpoch = epochBeforeWait)
      retryDelayMs = if (networkEpoch.get() != epochBeforeWait) 1_500L else (retryDelayMs * 2L).coerceAtMost(30_000L)
    }
  }

  /**
   * Строго по ОДНОЙ управляемой корутине на каждый TLS WebSocket MQTT брокер (включая порт 443!).
   * Полностью исключает лавинную утечку 140+ потоков и зависание OkHttp Dispatcher после длительного офлайна!
   */
  private fun startPublicWssMqttLoops() {
    if (!wssLoopStarted.compareAndSet(false, true)) return
    PUBLIC_WSS_RELAYS.forEachIndexed { idx, url ->
      scope.launch {
        runPublicWssLoop(url, brokerIndex = idx)
      }
    }
  }

  private suspend fun CoroutineScope.runPublicWssLoop(url: String, brokerIndex: Int = 0) {
    var retryDelayMs = 2_000L
    val label = shortBrokerLabel(url)
    val family = brokerFamilyOf(label)
    val leaseId = "wss_${brokerIndex}_$label"
    // v3.3.37 Pro 14: На ребёнке оба независимых TLS-брокера (EMQX:8084 + HiveMQ:8884) подключаются параллельно
    // с минимальным сдвигом 1.2с, обеспечивая 100% двойной резерв!
    if (currentRole == "CHILD") {
      val initialStaggerMs = when {
        brokerIndex == 0 && vpsEnabled -> 2_000L
        brokerIndex == 0 -> 0L
        else -> 1_200L * brokerIndex
      }
      if (initialStaggerMs > 0L) delay(initialStaggerMs)
    }
    while (isActive) {
      val loopEpoch = networkEpoch.get()
      if (!childNetworkAllowed()) {
        retryDelayMs = 2_000L
        awaitNetworkWakeOrDelay(180_000L, observedEpoch = loopEpoch)
        continue
      }
      // v3.3.37 Pro 14: По-семейная аренда (EMQX + HiveMQ одновременно, макс. 2 активных канала).
      if (currentRole == "CHILD") {
        if (!tryAcquireChildFamilyWanLease(family, leaseId)) {
          retryDelayMs = 2_000L
          val standbyWaitMs = if (activeChildSocketsInFamily(family) == 0) 6_000L else if (isChildInLowPowerSleep()) 180_000L else 60_000L
          awaitNetworkWakeOrDelay(standbyWaitMs, observedEpoch = loopEpoch)
          continue
        }
      }
      val epochBeforeTry = networkEpoch.get()
      val targetNet = if (currentRole == "CHILD" && !allowMobileData) currentWifiNetwork() else currentActiveInternetNetwork()
      if (currentRole == "CHILD" && !allowMobileData && targetNet == null) {
        releaseChildFamilyWanLease(family, leaseId, wakeFailover = false)
        awaitNetworkWakeOrDelay(10_000L, observedEpoch = loopEpoch)
        continue
      }

      val client = getPublicWssClient(targetNet)
      val clientId = "kg_wss_${UUID.randomUUID().toString().take(10)}"
      val request = Request.Builder()
        .url(url)
        .header("Sec-WebSocket-Protocol", "mqtt")
        .build()

      val closedSignal = kotlinx.coroutines.CompletableDeferred<Unit>()
      val openedFlag = java.util.concurrent.atomic.AtomicBoolean(false)
      val connAckFlag = java.util.concurrent.atomic.AtomicBoolean(false)
      var pingJob: kotlinx.coroutines.Job? = null
      var connAckWatchdog: kotlinx.coroutines.Job? = null
      var createdWs: WebSocket? = null
      val wsAssembler = MqttStreamAssembler()
      val lastWssInboundMs = java.util.concurrent.atomic.AtomicLong(0L)

      fun activateWssAfterRealConnAck(webSocket: WebSocket) {
        if (!connAckFlag.compareAndSet(false, true)) return
        connAckWatchdog?.cancel()
        retryDelayMs = 2_000L
        val ackNow = System.currentTimeMillis()
        lastWssInboundMs.set(ackNow)
        markWanInboundNow(ackNow, label)
        publicWssActiveByUrl[url] = webSocket
        if (!publicWssSockets.contains(webSocket)) {
          publicWssSockets.add(webSocket)
        }
        activeWssBrokerLabels[webSocket] = label
        if (currentRole == "CHILD") {
          enforceChildFamilyWanSocket(family = family, keepWs = webSocket)
        }
        activeP2pBrokerHost = label
        _status.value = _status.value.copy(
          isGlobalTcpSocketConnected = true,
          activeTransportLabel = computeActiveTransportLabel(globalConnectedOverride = true)
        )
        try {
          webSocket.send(ByteString.of(*buildSubscribePacket(vpsSubscriptionTopics())))
        } catch (_: Exception) {}
        announceChildOnlineOnWanConnected("WSS $label")
        Log.d(TAG, "Connected TLS WSS MQTT relay $label ($url) [CONNACK verified]")
        com.example.util.DeviceControlDebugger.logEvent(
          "WSS_КАНАЛ_ПОДКЛЮЧЕН",
          "Защищённый TLS-канал $label подключён (роль: $currentRole) • Активные каналы: ${getConnectedWanSummary()}",
          "SUCCESS",
          "P2P"
        )
        if (currentRole != "CHILD") {
          if (isPcCompatibleBrokerLabel(label)) {
            try { com.example.data.pc.PcBlockerClient.onWanBrokerConnected(label) } catch (_: Exception) {}
          }
          if (isChildCompatibleBrokerLabel(label)) {
            try { RealtimeCloudRelay.wakeKnownChildrenOnBrokerConnected(label) } catch (_: Exception) {}
          }
        }
        scope.launch {
          delay(200L)
          for ((retTopic, retJson) in retainedPacketsOutbox) {
            try {
              webSocket.send(ByteString.of(*buildPublishPacket(retTopic, retJson, retain = true)))
            } catch (_: Exception) {}
          }
          if (currentRole == "CHILD") {
            broadcastImmediateChildOnlinePresence()
          }
        }
        pingJob?.cancel()
        pingJob = scope.launch {
          while (isActive && publicWssSockets.contains(webSocket)) {
            val pingDelayMs = computeChildPingIntervalMs(
              isChildRole = currentRole == "CHILD",
              isScreenOff = isChildInLowPowerSleep()
            )
            delay(pingDelayMs)
            // v3.3.37 Pro 14: Не закрываем второй независимый брокер (HiveMQ:8884), он держит 24/7 резерв!
            // Закрываем только если включился выделенный VPS.
            if (currentRole == "CHILD" && vpsEnabled && vpsConnected) {
              try { webSocket.close(1000, "vps_primary_active") } catch (_: Exception) {}
              break
            }
            val pingSentAt = System.currentTimeMillis()
            try {
              if (!webSocket.send(ByteString.of(0xC0.toByte(), 0x00.toByte()))) {
                try { webSocket.cancel() } catch (_: Exception) {}
                closedSignal.complete(Unit)
                break
              }
            } catch (_: Exception) {
              try { webSocket.cancel() } catch (_: Exception) {}
              closedSignal.complete(Unit)
              break
            }
            // v3.3.37 Pro 5: PINGRESP-сторож от «зомби»-WebSocket!
            // OkHttp send() возвращает true даже на мёртвом TCP после смены Wi-Fi/NAT — проверяем реальный ответ за 12 с!
            delay(12_000L)
            if (isMqttSocketZombie(lastWssInboundMs.get(), pingSentAt, System.currentTimeMillis(), timeoutMs = 11_500L)) {
              Log.w(TAG, "WSS broker $label zombie (no PINGRESP in 12s) — cancelling to release lease & failover!")
              try { webSocket.cancel() } catch (_: Exception) {}
              closedSignal.complete(Unit)
              break
            }
          }
        }
      }

      val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
          openedFlag.set(true)
          // v3.3.37 Pro 13: Сначала отправляем только MQTT CONNECT и ждём НАСТОЯЩИЙ CONNACK (0x20),
          // не подменяем lastAnyWanInboundMs и не шлём SUBSCRIBE/PUBLISH в неподтверждённую сессию!
          try {
            webSocket.send(ByteString.of(*buildMqttConnectPacket(clientId, null, null)))
          } catch (_: Exception) {
            try { webSocket.cancel() } catch (_: Exception) {}
            closedSignal.complete(Unit)
            return
          }
          connAckWatchdog?.cancel()
          connAckWatchdog = scope.launch {
            delay(6_000L)
            if (!connAckFlag.get() && !closedSignal.isCompleted) {
              Log.w(TAG, "WSS broker $label did not return MQTT CONNACK in 6s — cancelling for failover")
              try { webSocket.cancel() } catch (_: Exception) {}
              closedSignal.complete(Unit)
            }
          }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
          val rxNow = System.currentTimeMillis()
          lastWssInboundMs.set(rxNow)
          markWanInboundNow(rxNow, label)
          handlePublicWssMqttPacket(
            bytes = bytes.toByteArray(),
            assembler = wsAssembler,
            sourceBrokerLabel = label,
            onConnAck = { activateWssAfterRealConnAck(webSocket) }
          )
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
          wsAssembler.reset()
          try { webSocket.close(1000, null) } catch (_: Exception) {}
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
          wsAssembler.reset()
          connAckWatchdog?.cancel()
          pingJob?.cancel()
          publicWssSockets.remove(webSocket)
          activeWssBrokerLabels.remove(webSocket)
          publicWssActiveByUrl.remove(url, webSocket)
          val stillGlobal = globalTcpOuts.isNotEmpty() || publicWssSockets.isNotEmpty() || (vpsEnabled && vpsConnected)
          _status.value = _status.value.copy(
            isGlobalTcpSocketConnected = stillGlobal,
            activeTransportLabel = computeActiveTransportLabel(globalConnectedOverride = stillGlobal)
          )
          closedSignal.complete(Unit)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
          wsAssembler.reset()
          connAckWatchdog?.cancel()
          pingJob?.cancel()
          publicWssSockets.remove(webSocket)
          activeWssBrokerLabels.remove(webSocket)
          publicWssActiveByUrl.remove(url, webSocket)
          val stillGlobal = globalTcpOuts.isNotEmpty() || publicWssSockets.isNotEmpty() || (vpsEnabled && vpsConnected)
          _status.value = _status.value.copy(
            isGlobalTcpSocketConnected = stillGlobal,
            activeTransportLabel = computeActiveTransportLabel(globalConnectedOverride = stillGlobal)
          )
          closedSignal.complete(Unit)
        }
      }

      val openWatchdog = launch {
        delay(6_000L)
        if (!openedFlag.get() && !closedSignal.isCompleted) {
          try { createdWs?.cancel() } catch (_: Exception) {}
          closedSignal.complete(Unit)
        }
      }

      try {
        createdWs = client.newWebSocket(request, listener)
        publicWssActiveByUrl[url] = createdWs
        closedSignal.await()
      } catch (_: Exception) {
      } finally {
        openWatchdog.cancel()
        connAckWatchdog?.cancel()
        pingJob?.cancel()
        createdWs?.let { ws ->
          publicWssSockets.remove(ws)
          activeWssBrokerLabels.remove(ws)
          publicWssActiveByUrl.remove(url, ws)
          try { ws.cancel() } catch (_: Exception) {}
        }
        releaseChildFamilyWanLease(family, leaseId, wakeFailover = true)
      }

      if (networkEpoch.get() != epochBeforeTry) {
        retryDelayMs = 2_000L
      }
      val jitter = (0..700).random().toLong()
      val epochBeforeWait = networkEpoch.get()
      awaitNetworkWakeOrDelay(retryDelayMs + jitter, observedEpoch = epochBeforeWait)
      retryDelayMs = if (networkEpoch.get() != epochBeforeWait) 2_000L else (retryDelayMs * 2L).coerceAtMost(30_000L)
    }
  }

  /**
   * Pro.97: Потоковый сборщик MQTT-пакетов поверх WebSocket.
   * Публичные брокеры (EMQX:8084, HiveMQ:8884) и Cloudflare часто режут крупные пакеты
   * кадров экрана (30–150 КБ) на несколько бинарных WebSocket-фреймов. Без буфера склейки
   * readFully выбрасывал EOFException и молча терял все кадры экрана при рабочих мелких PC_STATE.
   */
  internal class MqttStreamAssembler(private val maxBufferBytes: Int = 2 * 1024 * 1024) {
    private var buf = ByteArray(0)

    @Synchronized
    fun reset() {
      buf = ByteArray(0)
    }

    @Synchronized
    fun feed(chunk: ByteArray): List<Pair<Int, ByteArray>> {
      if (chunk.isEmpty()) return emptyList()
      if (buf.size + chunk.size > maxBufferBytes) {
        buf = if (chunk.size <= maxBufferBytes) chunk.copyOf() else ByteArray(0)
      } else if (buf.isEmpty()) {
        buf = chunk.copyOf()
      } else {
        val merged = ByteArray(buf.size + chunk.size)
        System.arraycopy(buf, 0, merged, 0, buf.size)
        System.arraycopy(chunk, 0, merged, buf.size, chunk.size)
        buf = merged
      }

      val packets = mutableListOf<Pair<Int, ByteArray>>()
      var offset = 0
      while (offset + 2 <= buf.size) {
        val header = buf[offset].toInt() and 0xFF
        var pos = offset + 1
        var mult = 1
        var remLen = 0
        var lenComplete = false
        var lenInvalid = false
        var lenBytes = 0
        while (pos < buf.size) {
          val b = buf[pos].toInt() and 0xFF
          pos++
          lenBytes++
          remLen += (b and 0x7F) * mult
          if ((b and 0x80) == 0) {
            lenComplete = true
            break
          }
          if (lenBytes >= 4) {
            lenInvalid = true
            break
          }
          mult *= 128
        }
        if (lenInvalid || remLen < 0 || remLen > maxBufferBytes) {
          buf = ByteArray(0)
          return packets
        }
        if (!lenComplete) break
        if (pos + remLen > buf.size) break
        val payload = buf.copyOfRange(pos, pos + remLen)
        packets.add(header to payload)
        offset = pos + remLen
      }
      buf = if (offset == 0) buf else if (offset >= buf.size) ByteArray(0) else buf.copyOfRange(offset, buf.size)
      return packets
    }
  }

  internal fun isMqttConnAckAccepted(headerByte: Int, payloadBytes: ByteArray): Boolean {
    val packetType = (headerByte and 0xF0) shr 4
    return packetType == 2 && payloadBytes.size >= 2 && (payloadBytes[1].toInt() and 0xFF) == 0
  }

  private fun handlePublicWssMqttPacket(
    bytes: ByteArray,
    assembler: MqttStreamAssembler? = null,
    sourceBrokerLabel: String = "",
    onConnAck: (() -> Unit)? = null
  ) {
    try {
      if (bytes.isEmpty()) return
      val packets = assembler?.feed(bytes) ?: MqttStreamAssembler().feed(bytes)
      for ((header, payloadBytes) in packets) {
        val remLen = payloadBytes.size
        val packetType = (header and 0xF0) shr 4
        if (isMqttConnAckAccepted(header, payloadBytes)) {
          onConnAck?.invoke()
          continue
        }
        if (packetType == 3 && remLen >= 2) {
          val topicLen = ((payloadBytes[0].toInt() and 0xFF) shl 8) or (payloadBytes[1].toInt() and 0xFF)
          if (remLen >= 2 + topicLen) {
            val topic = String(payloadBytes, 2, topicLen, Charsets.UTF_8)
            val qos = (header and 0x06) shr 1
            val msgOffset = if (qos > 0) 2 + topicLen + 2 else 2 + topicLen
            if (remLen > msgOffset) {
              if (topic.contains("/pc_stream_bin")) {
                com.example.data.pc.PcBlockerClient.ingestP2pStreamFrameBinary(topic, payloadBytes, msgOffset, remLen - msgOffset)
              } else {
                val jsonStr = String(payloadBytes, msgOffset, remLen - msgOffset, Charsets.UTF_8)
                handleIncomingJsonPacket(topic, jsonStr, isFromLan = false, sourceBrokerLabel = sourceBrokerLabel)
              }
            }
          }
        }
      }
    } catch (_: Exception) {}
  }

  private fun encodeRemainingLength(out: ByteArrayOutputStream, length: Int) {
    var x = length
    do {
      var encodedByte = x % 128
      x /= 128
      if (x > 0) {
        encodedByte = encodedByte or 128
      }
      out.write(encodedByte)
    } while (x > 0)
  }

  private fun readRemainingLength(inp: DataInputStream): Int {
    var multiplier = 1
    var value = 0
    while (true) {
      val encodedByte = inp.readUnsignedByte()
      value += (encodedByte and 127) * multiplier
      if ((encodedByte and 128) == 0) break
      multiplier *= 128
      if (multiplier > 128 * 128 * 128) break
    }
    return value
  }

  private fun writeUtf8String(out: ByteArrayOutputStream, s: String) {
    val bytes = s.toByteArray(Charsets.UTF_8)
    out.write((bytes.size shr 8) and 0xFF)
    out.write(bytes.size and 0xFF)
    out.write(bytes)
  }

  private fun sendMqttConnect(out: BufferedOutputStream, clientId: String) {
    val body = ByteArrayOutputStream()
    writeUtf8String(body, "MQTT")
    body.write(4) // Protocol level 4 (MQTT 3.1.1)
    body.write(0x02) // Clean session
    body.write((MQTT_KEEPALIVE_SECONDS shr 8) and 0xFF)
    body.write(MQTT_KEEPALIVE_SECONDS and 0xFF) // Keepalive 240s (брокер ждёт 360с, Doze-будильник бьёт каждые 90с!)
    writeUtf8String(body, clientId)
    val bodyBytes = body.toByteArray()

    val pkt = ByteArrayOutputStream()
    pkt.write(0x10) // CONNECT
    encodeRemainingLength(pkt, bodyBytes.size)
    pkt.write(bodyBytes)
    synchronized(out) {
      out.write(pkt.toByteArray())
      out.flush()
    }
  }

  private fun buildMqttConnectPacket(clientId: String, username: String?, password: String?): ByteArray {
    val body = ByteArrayOutputStream()
    writeUtf8String(body, "MQTT")
    body.write(4)
    var flags = 0x02
    if (!username.isNullOrEmpty()) flags = flags or 0x80
    if (!password.isNullOrEmpty()) flags = flags or 0x40
    body.write(flags)
    body.write((MQTT_KEEPALIVE_SECONDS shr 8) and 0xFF)
    body.write(MQTT_KEEPALIVE_SECONDS and 0xFF) // Keepalive 240s
    writeUtf8String(body, clientId)
    if (!username.isNullOrEmpty()) writeUtf8String(body, username)
    if (!password.isNullOrEmpty()) writeUtf8String(body, password)
    val bodyBytes = body.toByteArray()
    val pkt = ByteArrayOutputStream()
    pkt.write(0x10)
    encodeRemainingLength(pkt, bodyBytes.size)
    pkt.write(bodyBytes)
    return pkt.toByteArray()
  }

  private fun buildSubscribePacket(topics: List<String>): ByteArray {
    val body = ByteArrayOutputStream()
    body.write(0x00)
    body.write(0x01)
    for (t in topics) {
      writeUtf8String(body, t)
      body.write(0x00)
    }
    val bodyBytes = body.toByteArray()
    val pkt = ByteArrayOutputStream()
    pkt.write(0x82)
    encodeRemainingLength(pkt, bodyBytes.size)
    pkt.write(bodyBytes)
    return pkt.toByteArray()
  }

  private fun buildPublishPacket(topic: String, json: JSONObject, retain: Boolean): ByteArray {
    val body = ByteArrayOutputStream()
    writeUtf8String(body, topic)
    val rawStr = json.toString()
    // Pro.92: Помечаем исходящий пакет ID текущего процесса, чтобы мгновенно отсекать само-эхо ДО парсинга JSON!
    val taggedStr = if (rawStr.endsWith("}") && !rawStr.contains("\"_o\":")) {
      rawStr.dropLast(1) + ",\"_o\":\"$localProcessOriginId\"}"
    } else {
      rawStr
    }
    body.write(taggedStr.toByteArray(Charsets.UTF_8))
    val bodyBytes = body.toByteArray()
    val pkt = ByteArrayOutputStream()
    pkt.write(if (retain) 0x31 else 0x30)
    encodeRemainingLength(pkt, bodyBytes.size)
    pkt.write(bodyBytes)
    return pkt.toByteArray()
  }

  private fun loadVpsPrefs() {
    val ctx = appContext ?: return
    // Сначала читаем Direct-Boot-безопасную копию (работает даже до ввода PIN-кода после ребута!)
    val bootVps = com.example.util.BootPrefs.loadVpsConfig(ctx)
    if (bootVps != null) {
      vpsHost = bootVps.host
      vpsEnabled = bootVps.enabled
      vpsPort = bootVps.port
      vpsPassword = bootVps.password
      vpsRoomCode = bootVps.roomCode
    }
    try {
      val p = ctx.getSharedPreferences(VPS_PREFS, android.content.Context.MODE_PRIVATE)
      if (p.contains("host")) {
        vpsHost = p.getString("host", "").orEmpty().trim()
        vpsEnabled = p.getBoolean("enabled", false) && vpsHost.isNotBlank()
        vpsPort = p.getInt("port", 443)
        vpsPassword = p.getString("password", "1234").orEmpty()
        vpsRoomCode = p.getString("roomCode", "101-701").orEmpty()
        // Зеркалируем в Device Protected Storage для следующего запуска после разряда
        com.example.util.BootPrefs.saveVpsConfig(ctx, vpsEnabled, vpsHost, vpsPort, vpsPassword, vpsRoomCode)
      }
    } catch (_: Exception) {
      // Direct Boot (до разблокировки экрана): используем уже загруженные данные из BootPrefs
    }
  }

  fun configureVpsRelay(enabled: Boolean, host: String, port: Int, password: String, roomCode: String) {
    val cleanHost = host.trim()
    val effectiveEnabled = enabled && cleanHost.isNotBlank()
    val changed = (vpsEnabled != effectiveEnabled) || (vpsHost != cleanHost) || (vpsPort != port) ||
      (vpsPassword != password) || (vpsRoomCode != roomCode.ifBlank { "101-701" })
    vpsEnabled = effectiveEnabled
    vpsHost = cleanHost
    vpsPort = port
    vpsPassword = password
    vpsRoomCode = roomCode.ifBlank { "101-701" }
    vpsPathIndex = 0
    com.example.util.BootPrefs.saveVpsConfig(appContext, vpsEnabled, vpsHost, vpsPort, vpsPassword, vpsRoomCode)
    try {
      appContext?.getSharedPreferences(VPS_PREFS, android.content.Context.MODE_PRIVATE)?.edit()?.apply {
        putBoolean("enabled", vpsEnabled)
        putString("host", vpsHost)
        putInt("port", vpsPort)
        putString("password", vpsPassword)
        putString("roomCode", vpsRoomCode)
        apply()
      }
    } catch (_: Exception) {}
    if (!vpsEnabled || changed) {
      vpsPingJob?.cancel()
      vpsPingJob = null
      vpsConnAckTimeoutJob?.cancel()
      vpsConnAckTimeoutJob = null
      try { vpsWebSocket?.close(1000, null) } catch (_: Exception) {}
      vpsWebSocket = null
      try { vpsRawTcpSocket?.close() } catch (_: Exception) {}
      vpsRawTcpSocket = null
      vpsRawTcpOut = null
      vpsConnected = false
      vpsConnecting = false
      _status.value = _status.value.copy(
        activeTransportLabel = computeActiveTransportLabel()
      )
    }
    if (!vpsEnabled) {
      com.example.util.DeviceControlDebugger.logEvent(
        "VPS_ОТКЛЮЧЕН",
        "Канал VPS отключён пользователем — активен приоритет: ${computeActiveTransportLabel()}",
        "WARNING",
        "P2P"
      )
    }
    ensureConnectedAndWake()
    if (vpsEnabled && !vpsConnected && !vpsConnecting) {
      runVpsRelayLoop()
    }
    // Мгновенно перепривязываем ПК к новому каналу без перезапуска приложения.
    try {
      com.example.data.pc.PcBlockerClient.requestSync()
      com.example.data.pc.PcBlockerClient.requestPcScreenshot()
    } catch (_: Exception) {}
  }

  private fun buildPcRoomTopics(roomCode: String): List<String> {
    val cleanRoom = roomCode.trim().ifBlank { "101-701" }
    val digitsOnly = cleanRoom.replace("-", "").replace(" ", "")
    val formattedRoom = if (digitsOnly.length == 6 && !cleanRoom.contains("-")) {
      "${digitsOnly.take(3)}-${digitsOnly.substring(3)}"
    } else {
      cleanRoom
    }
    val rooms = linkedSetOf(cleanRoom, formattedRoom).filter { it.isNotBlank() }
    val topics = mutableListOf<String>()
    for (r in rooms) {
      topics.add("$TOPIC_ROOT_LEGACY_PC/pc_state/$r")
      topics.add("$TOPIC_ROOT_LEGACY_PC/pc_screen/$r")
      topics.add("$TOPIC_ROOT_LEGACY_PC/pc_stream/$r")
      topics.add("$TOPIC_ROOT_LEGACY_PC/pc_stream_bin/$r")
      topics.add("$TOPIC_ROOT_LEGACY_PC/pc_stream_bin/$r/#")
      topics.add("$TOPIC_ROOT_LEGACY_PC/pc_chat/$r")
      topics.add("$TOPIC_ROOT_LEGACY_PC/pc_cmd/$r")
    }
    return topics
  }

  fun resubscribePcRoomTopics(roomCode: String) {
    if (currentRole == "CHILD") return
    val pcTopics = buildPcRoomTopics(roomCode)
    if (pcTopics.isEmpty()) return
    scope.launch {
      try {
        for (out in globalTcpOuts) {
          try { sendMqttSubscribe(out, pcTopics) } catch (_: Exception) {}
        }
        val subBytes = ByteString.of(*buildSubscribePacket(pcTopics))
        for (ws in publicWssSockets) {
          try { ws.send(subBytes) } catch (_: Exception) {}
        }
        vpsWebSocket?.let { ws ->
          try { ws.send(subBytes) } catch (_: Exception) {}
        }
        vpsRawTcpOut?.let { out ->
          try { sendMqttSubscribe(out, pcTopics) } catch (_: Exception) {}
        }
      } catch (_: Exception) {}
    }
  }

  /**
   * Pro.93 / v3.3.37 Pro 1: Строго изолированные топики подписки для телефона ребёнка БЕЗ общих wildcard «#»!
   * Дополнительно включает точные топики по 6-значному pairingCode (`code_<6цифр>`), чтобы ОДНОВРЕМЕННО
   * оба родителя (даже с разными локальными Room childId — например 1 и 2) гарантированно достучались до ребёнка.
   */
  internal fun buildChildSubscriptionTopics(
    boundChildId: Long,
    pairingCode: String = thisDeviceBoundPairingCode
  ): List<String> {
    val cid = if (boundChildId > 0L) boundChildId else 1L
    val cleanCode = normalizePairingCode(pairingCode)
    return buildList {
      add("$TOPIC_CMD/$cid")
      add("$TOPIC_CMD/update_$cid")
      add("$TOPIC_LOCK/$cid")
      add("$TOPIC_STATE/$cid")
      add("$TOPIC_STATE/pair_req")
      add("$TOPIC_DATA/$cid")
      add("$TOPIC_DATA/policy_$cid")
      add("$TOPIC_DATA/chat_$cid")
      add("$TOPIC_DATA/chat_read_$cid")
      add("$TOPIC_DATA/chat_typing_$cid")
      add("$TOPIC_DATA/rules")
      if (cleanCode.length >= 6) {
        add("$TOPIC_CMD/code_$cleanCode")
        add("$TOPIC_CMD/update_code_$cleanCode")
        add("$TOPIC_LOCK/code_$cleanCode")
        add("$TOPIC_STATE/code_$cleanCode")
        add("$TOPIC_DATA/policy_code_$cleanCode")
        add("$TOPIC_DATA/chat_code_$cleanCode")
        add("$TOPIC_DATA/pin_code_$cleanCode")
      }
    }
  }

  internal fun shouldTriggerRetainedBrokerUpdate(
    installedVersion: String,
    targetVersion: String,
    expiresAtMs: Long,
    lastTriggeredVersion: String,
    lastTriggeredAtMs: Long,
    nowMs: Long = System.currentTimeMillis(),
    minRetryIntervalMs: Long = 20L * 60L * 1000L
  ): Boolean {
    val cleanTarget = targetVersion.trim()
    if (cleanTarget.isBlank()) return false
    if (expiresAtMs > 0L && nowMs > expiresAtMs) return false
    if (com.example.util.ApkUpdateInstaller.compareVersions(installedVersion, cleanTarget) >= 0) {
      return false
    }
    if (lastTriggeredVersion.trim().equals(cleanTarget, ignoreCase = true) &&
      lastTriggeredAtMs > 0L &&
      (nowMs - lastTriggeredAtMs) in 0L until minRetryIntervalMs
    ) {
      return false
    }
    return true
  }

  private fun resubscribeChildExactTopics() {
    if (currentRole != "CHILD") return
    val topics = buildChildSubscriptionTopics(thisDeviceBoundChildId)
    scope.launch {
      try {
        for (out in globalTcpOuts) {
          try { sendMqttSubscribe(out, topics) } catch (_: Exception) {}
        }
        val subBytes = ByteString.of(*buildSubscribePacket(topics))
        for (ws in publicWssSockets) {
          try { ws.send(subBytes) } catch (_: Exception) {}
        }
        vpsWebSocket?.let { ws ->
          try { ws.send(subBytes) } catch (_: Exception) {}
        }
        vpsRawTcpOut?.let { out ->
          try { sendMqttSubscribe(out, topics) } catch (_: Exception) {}
        }
      } catch (_: Exception) {}
    }
  }

  private fun vpsSubscriptionTopics(): List<String> {
    return if (currentRole == "CHILD") {
      buildChildSubscriptionTopics(thisDeviceBoundChildId)
    } else {
      val activePcRoom = try {
        com.example.data.pc.PcBlockerClient.getActivePairingCode()
      } catch (_: Exception) {
        "101-701"
      }
      buildList {
        add(TOPIC_WILDCARD_ALL)
        add("$TOPIC_ROOT_LEGACY_PC/cmd/#")
        add("$TOPIC_ROOT_LEGACY_PC/lock/#")
        add("$TOPIC_ROOT_LEGACY_PC/data/#")
        // Строго своя комната ПК (по умолчанию 101-701): НЕ подписываемся на чужие комнаты (#)!
        addAll(buildPcRoomTopics(activePcRoom))
      }
    }
  }

  private fun activateVpsWebSocketSession(webSocket: WebSocket, activeVpsUrl: String) {
    vpsConnAckTimeoutJob?.cancel()
    vpsConnAckTimeoutJob = null
    vpsConnecting = false
    val firstActivation = !vpsConnected
    vpsConnected = true
    markWanInboundNow(brokerLabel = "VPS")
    if (currentRole == "CHILD") {
      enforceChildFamilyWanSocket(keepVps = true)
    }
    _status.value = _status.value.copy(
      isGlobalTcpSocketConnected = true,
      activeTransportLabel = computeActiveTransportLabel()
    )
    announceChildOnlineOnWanConnected("VPS_WS")
    if (firstActivation) {
      com.example.util.DeviceControlDebugger.logEvent(
        "VPS_ПОДКЛЮЧЕН",
        "Приоритетный канал VPS успешно подключён (${activeVpsUrl.ifBlank { "$vpsHost:$vpsPort" }}) • Активный канал: ${computeActiveTransportLabel()}",
        "SUCCESS",
        "P2P"
      )
    }
    val subs = vpsSubscriptionTopics()
    try {
      webSocket.send(ByteString.of(*buildSubscribePacket(subs)))
    } catch (_: Exception) {}
    scope.launch {
      delay(200L)
      val ws = vpsWebSocket ?: return@launch
      for ((retTopic, retJson) in retainedPacketsOutbox) {
        try {
          ws.send(ByteString.of(*buildPublishPacket(retTopic, retJson, retain = true)))
        } catch (_: Exception) {}
      }
      if (currentRole == "CHILD") {
        broadcastImmediateChildOnlinePresence()
      }
    }
    vpsPingJob?.cancel()
    vpsPingJob = scope.launch {
      while (isActive && vpsConnected && vpsEnabled && vpsWebSocket === webSocket) {
        delay(computeChildPingIntervalMs(isChildRole = currentRole == "CHILD", isScreenOff = isChildInLowPowerSleep()))
        try {
          webSocket.send(ByteString.of(0xC0.toByte(), 0x00.toByte()))
        } catch (_: Exception) {}
      }
    }
  }

  private fun parseVpsHostAndPort(): Pair<String, Int> {
    val raw = vpsHost.trim()
    val stripped = raw
      .removePrefix("wss://").removePrefix("WSS://")
      .removePrefix("ws://").removePrefix("WS://")
      .removePrefix("https://").removePrefix("HTTPS://")
      .removePrefix("http://").removePrefix("HTTP://")
      .trimEnd('/')
    val hostPart = stripped.substringBefore('/')
    return if (':' in hostPart) {
      val h = hostPart.substringBeforeLast(':')
      val p = hostPart.substringAfterLast(':').toIntOrNull() ?: vpsPort
      h to p
    } else {
      hostPart to vpsPort
    }
  }

  private fun vpsCandidateUrls(): List<String> {
    if (!vpsEnabled || vpsHost.isBlank()) return emptyList()
    val raw = vpsHost.trim()
    val explicitWss = raw.startsWith("wss://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)
    val explicitWs = raw.startsWith("ws://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true)
    val stripped = raw
      .removePrefix("wss://").removePrefix("WSS://")
      .removePrefix("ws://").removePrefix("WS://")
      .removePrefix("https://").removePrefix("HTTPS://")
      .removePrefix("http://").removePrefix("HTTP://")
      .trimEnd('/')
    val (cleanHost, effectivePort) = parseVpsHostAndPort()
    val hasExplicitPath = '/' in stripped
    val tlsPorts = setOf(443, 8443, 2053, 2083, 2087, 2096)
    val scheme = when {
      explicitWss -> "wss"
      explicitWs -> "ws"
      tlsPorts.contains(effectivePort) -> "wss"
      else -> "ws"
    }
    val portSuffix = if (
      (scheme == "wss" && effectivePort == 443) ||
      (scheme == "ws" && effectivePort == 80)
    ) "" else ":$effectivePort"
    val base = "$scheme://$cleanHost$portSuffix"
    return if (hasExplicitPath) {
      listOf("$base/${stripped.substringAfter('/')}")
    } else {
      listOf("$base/mqtt", base, "$base/ws")
    }
  }

  /**
   * Прямой бинарный TCP-режим для VPS (например, когда на IP:18830 или IP:1883 запущен чистый TCP MQTT-релей без HTTP WebSocket).
   * Возвращает true, если сессия успешно работала, и false, если порт не отвечает по чистому TCP MQTT.
   */
  private suspend fun tryVpsRawTcpSession(host: String, port: Int): Boolean {
    if (!vpsEnabled || host.isBlank()) return false
    var sock: Socket? = null
    var connectedOk = false
    try {
      val s = Socket()
      s.connect(InetSocketAddress(host, port), 5_500)
      s.keepAlive = true
      s.tcpNoDelay = true
      s.soTimeout = 7_500
      sock = s
      vpsRawTcpSocket = s
      val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
      val out = BufferedOutputStream(s.getOutputStream())
      val cid = "kg_vpstcp_${UUID.randomUUID().toString().take(8)}"
      synchronized(out) {
        out.write(buildMqttConnectPacket(cid, vpsRoomCode, vpsPassword))
        out.flush()
      }
      val connHeader = inp.readUnsignedByte()
      val connRemLen = readRemainingLength(inp)
      val connPayload = if (connRemLen > 0) ByteArray(connRemLen).also { inp.readFully(it) } else ByteArray(0)
      if ((connHeader and 0xF0) != 0x20) {
        try { s.close() } catch (_: Exception) {}
        return false
      }
      val rc = if (connPayload.size >= 2) (connPayload[1].toInt() and 0xFF) else 0
      if (rc != 0) {
        try { s.close() } catch (_: Exception) {}
        // Повтор без логина/пароля (если брокер настроен на анонимный вход)
        val sAnon = Socket()
        sAnon.connect(InetSocketAddress(host, port), 5_000)
        sAnon.keepAlive = true
        sAnon.tcpNoDelay = true
        sAnon.soTimeout = 7_500
        sock = sAnon
        vpsRawTcpSocket = sAnon
        val inpAnon = DataInputStream(BufferedInputStream(sAnon.getInputStream()))
        val outAnon = BufferedOutputStream(sAnon.getOutputStream())
        sendMqttConnect(outAnon, cid)
        val h2 = inpAnon.readUnsignedByte()
        val r2 = readRemainingLength(inpAnon)
        val p2 = if (r2 > 0) ByteArray(r2).also { inpAnon.readFully(it) } else ByteArray(0)
        val rc2 = if (p2.size >= 2) (p2[1].toInt() and 0xFF) else 0
        if ((h2 and 0xF0) != 0x20 || rc2 != 0) {
          try { sAnon.close() } catch (_: Exception) {}
          return false
        }
        sAnon.soTimeout = 330_000
        vpsRawTcpOut = outAnon
        sendMqttSubscribe(outAnon, vpsSubscriptionTopics())
      } else {
        s.soTimeout = 330_000
        vpsRawTcpOut = out
        sendMqttSubscribe(out, vpsSubscriptionTopics())
      }

      val activeOut = vpsRawTcpOut ?: return false
      connectedOk = true
      vpsConnecting = false
      vpsConnected = true
      markWanInboundNow()
      _status.value = _status.value.copy(
        isGlobalTcpSocketConnected = true,
        activeTransportLabel = computeActiveTransportLabel()
      )
      announceChildOnlineOnWanConnected("VPS_TCP")
      com.example.util.DeviceControlDebugger.logEvent(
        "VPS_ПОДКЛЮЧЕН",
        "Приоритетный канал VPS (TCP $host:$port) успешно подключён • Активный канал: ${computeActiveTransportLabel()}",
        "SUCCESS",
        "P2P"
      )
      for ((retTopic, retJson) in retainedPacketsOutbox) {
        try {
          val pkt = buildPublishPacket(retTopic, retJson, retain = true)
          synchronized(activeOut) {
            activeOut.write(pkt)
            activeOut.flush()
          }
        } catch (_: Exception) {}
      }
      if (currentRole == "CHILD") {
        broadcastImmediateChildOnlinePresence()
      }

      vpsPingJob?.cancel()
      vpsPingJob = scope.launch {
        while (isActive && vpsEnabled && vpsConnected && vpsRawTcpSocket === sock) {
          delay(computeChildPingIntervalMs(isChildRole = currentRole == "CHILD", isScreenOff = isChildInLowPowerSleep()))
          try {
            synchronized(activeOut) {
              activeOut.write(byteArrayOf(0xC0.toByte(), 0x00))
              activeOut.flush()
            }
          } catch (_: Exception) {
            try { sock?.close() } catch (_: Exception) {}
            break
          }
        }
      }

      val activeInp = DataInputStream(BufferedInputStream(sock.getInputStream()))
      markWanInboundNow()
      while (scope.isActive && vpsEnabled && sock.isConnected && !sock.isClosed) {
        val header = activeInp.readUnsignedByte()
        val remLen = readRemainingLength(activeInp)
        val payloadBytes = ByteArray(remLen)
        activeInp.readFully(payloadBytes)
        markWanInboundNow()
        val packetType = (header and 0xF0) shr 4
        if (packetType == 3 && remLen >= 2) {
          val topicLen = ((payloadBytes[0].toInt() and 0xFF) shl 8) or (payloadBytes[1].toInt() and 0xFF)
          if (remLen >= 2 + topicLen) {
            val topic = String(payloadBytes, 2, topicLen, Charsets.UTF_8)
            val qos = (header and 0x06) shr 1
            val msgOffset = if (qos > 0) 2 + topicLen + 2 else 2 + topicLen
            if (remLen > msgOffset) {
              if (topic.contains("/pc_stream_bin")) {
                com.example.data.pc.PcBlockerClient.ingestP2pStreamFrameBinary(topic, payloadBytes, msgOffset, remLen - msgOffset)
              } else {
                val jsonStr = String(payloadBytes, msgOffset, remLen - msgOffset, Charsets.UTF_8)
                handleIncomingJsonPacket(topic, jsonStr, isFromLan = false, sourceBrokerLabel = "VPS")
              }
            }
          }
        }
      }
    } catch (_: Exception) {
    } finally {
      if (vpsRawTcpSocket === sock) {
        vpsRawTcpOut = null
        vpsRawTcpSocket = null
        if (vpsWebSocket == null) {
          vpsConnected = false
          vpsConnecting = false
          _status.value = _status.value.copy(
            activeTransportLabel = computeActiveTransportLabel()
          )
        }
      }
      try { sock?.close() } catch (_: Exception) {}
    }
    return connectedOk
  }

  private fun runVpsRelayLoop() {
    val candidates = vpsCandidateUrls()
    if (candidates.isEmpty() || !vpsEnabled) return
    val idx = vpsPathIndex % candidates.size
    val url = candidates[idx]
    vpsConnecting = true
    _status.value = _status.value.copy(
      activeTransportLabel = computeActiveTransportLabel()
    )
    com.example.util.DeviceControlDebugger.logEvent(
      "VPS_ПОПЫТКА_ПОДКЛЮЧЕНИЯ",
      "Приоритет #1 (VPS): подключение к $url (код комнаты: $vpsRoomCode)",
      "SUCCESS",
      "P2P"
    )
    val clientId = "kg_vps_${UUID.randomUUID().toString().take(10)}"
    val request = Request.Builder()
      .url(url)
      .header("Sec-WebSocket-Protocol", "mqtt")
      .build()
    val vpsAssembler = MqttStreamAssembler()
    val listener = object : WebSocketListener() {
      override fun onOpen(webSocket: WebSocket, response: Response) {
        vpsAssembler.reset()
        vpsWebSocket = webSocket
        try {
          webSocket.send(ByteString.of(*buildMqttConnectPacket(clientId, vpsRoomCode, vpsPassword)))
        } catch (_: Exception) {}
        // Как и в ПК-агенте (hosts_blocker.py -> p2p_vps_bridge_worker):
        // сразу после открытия WebSocket отправляем подписки SUBSCRIBE и активируем канал VPS,
        // НЕ разрывая рабочее соединение ложным 4.5-секундным таймером CONNACK_TIMEOUT!
        activateVpsWebSocketSession(webSocket, url)
      }

      override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        markWanInboundNow()
        handleVpsMqttPacket(bytes.toByteArray(), url, vpsAssembler)
      }

      override fun onMessage(webSocket: WebSocket, text: String) {
        markWanInboundNow()
        val trimmed = text.trim()
        if (trimmed.startsWith("{")) {
          handleIncomingJsonPacket("$TOPIC_STATE/vps_ws", trimmed, isFromLan = false, sourceBrokerLabel = "VPS")
        }
      }

      override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        vpsAssembler.reset()
        webSocket.close(1000, null)
      }

      override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        vpsAssembler.reset()
        vpsConnecting = false
        if (vpsWebSocket === webSocket) {
          val wasConnected = vpsConnected
          vpsConnected = false
          vpsWebSocket = null
          vpsPingJob?.cancel()
          vpsPingJob = null
          vpsConnAckTimeoutJob?.cancel()
          vpsConnAckTimeoutJob = null
          _status.value = _status.value.copy(
            activeTransportLabel = computeActiveTransportLabel()
          )
          if (wasConnected) {
            com.example.util.DeviceControlDebugger.logEvent(
              "VPS_СОЕДИНЕНИЕ_ЗАКРЫТО",
              "Соединение с VPS ($url) закрыто (код $code) — автоматическое переподключение...",
              "WARNING",
              "P2P"
            )
          }
          if (vpsEnabled) {
            scope.launch {
              delay(2_000L)
              if (vpsEnabled && !vpsConnected && !vpsConnecting) {
                runVpsRelayLoop()
              }
            }
          }
        }
      }

      override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        vpsConnecting = false
        vpsConnAckTimeoutJob?.cancel()
        vpsConnAckTimeoutJob = null
        if (vpsWebSocket === webSocket || vpsWebSocket == null) {
          vpsConnected = false
          vpsWebSocket = null
          vpsPingJob?.cancel()
          vpsPingJob = null
        }
        val nextIndex = vpsPathIndex + 1
        vpsPathIndex = nextIndex % candidates.size.coerceAtLeast(1)
        _status.value = _status.value.copy(
          activeTransportLabel = computeActiveTransportLabel()
        )
        scope.launch {
          // Если порт VPS (например, 18830 или 1883) работает как чистый TCP MQTT без WebSocket-обёртки —
          // сразу пробуем прямое бинарное TCP-подключение к этому же VPS!
          val (cleanHost, effectivePort) = parseVpsHostAndPort()
          val rawTcpWorked = if (effectivePort != 443 || nextIndex >= candidates.size) {
            tryVpsRawTcpSession(cleanHost, effectivePort)
          } else {
            false
          }
          if (!rawTcpWorked && vpsEnabled && !vpsConnected) {
            if (vpsPathIndex == 0) {
              val httpInfo = response?.let { " (HTTP ${it.code})" }.orEmpty()
              com.example.util.DeviceControlDebugger.logEvent(
                "VPS_ПОВТОР_ПОДКЛЮЧЕНИЯ",
                "Переподключение к VPS ($cleanHost:$effectivePort)$httpInfo • резервный канал активен: ${computeActiveTransportLabel()}",
                "WARNING",
                "P2P"
              )
            }
            delay(if (vpsPathIndex != 0) 900L else 3_500L)
            if (vpsEnabled && !vpsConnected && !vpsConnecting) {
              runVpsRelayLoop()
            }
          } else if (rawTcpWorked && vpsEnabled && !vpsConnected && !vpsConnecting) {
            delay(1_500L)
            if (vpsEnabled && !vpsConnected && !vpsConnecting) {
              runVpsRelayLoop()
            }
          }
        }
      }
    }
    try {
      vpsWebSocket?.close(1000, null)
    } catch (_: Exception) {}
    vpsHttpClient.newWebSocket(request, listener)
  }

  private fun handleVpsMqttPacket(
    bytes: ByteArray,
    activeVpsUrl: String = "",
    assembler: MqttStreamAssembler? = null
  ) {
    try {
      if (bytes.isEmpty()) return
      val packets = assembler?.feed(bytes) ?: MqttStreamAssembler().feed(bytes)
      for ((header, payloadBytes) in packets) {
        val remLen = payloadBytes.size
        val packetType = (header and 0xF0) shr 4
        when (packetType) {
          2 -> {
            // CONNACK: check return code (byte 1 == 0 means accepted)
            vpsConnAckTimeoutJob?.cancel()
            vpsConnAckTimeoutJob = null
            vpsConnecting = false
            val rc = if (payloadBytes.size >= 2) (payloadBytes[1].toInt() and 0xFF) else 0
            if (rc != 0) {
              Log.w(TAG, "VPS MQTT CONNACK returned code $rc — retrying anonymous CONNECT on same WebSocket")
              val ws = vpsWebSocket
              if (ws != null) {
                val anonCid = "kg_vps_${UUID.randomUUID().toString().take(10)}"
                try {
                  ws.send(ByteString.of(*buildMqttConnectPacket(anonCid, null, null)))
                  ws.send(ByteString.of(*buildSubscribePacket(vpsSubscriptionTopics())))
                } catch (_: Exception) {}
              }
              return
            }
            val ws = vpsWebSocket
            if (ws != null) {
              activateVpsWebSocketSession(ws, activeVpsUrl)
            }
          }
          3 -> {
            if (remLen >= 2) {
              val topicLen = ((payloadBytes[0].toInt() and 0xFF) shl 8) or (payloadBytes[1].toInt() and 0xFF)
              if (remLen >= 2 + topicLen) {
                val topic = String(payloadBytes, 2, topicLen, Charsets.UTF_8)
                val qos = (header and 0x06) shr 1
                val msgOffset = if (qos > 0) 2 + topicLen + 2 else 2 + topicLen
                if (remLen > msgOffset) {
                  if (topic.contains("/pc_stream_bin")) {
                    com.example.data.pc.PcBlockerClient.ingestP2pStreamFrameBinary(topic, payloadBytes, msgOffset, remLen - msgOffset)
                  } else {
                    val jsonStr = String(payloadBytes, msgOffset, remLen - msgOffset, Charsets.UTF_8)
                    handleIncomingJsonPacket(topic, jsonStr, isFromLan = false, sourceBrokerLabel = "VPS")
                  }
                }
              }
            }
          }
        }
      }
    } catch (_: Exception) {}
  }

  private fun sendMqttSubscribe(out: BufferedOutputStream, topics: List<String>) {
    val body = ByteArrayOutputStream()
    body.write(0x00)
    body.write(0x01) // Packet ID 1
    for (t in topics) {
      writeUtf8String(body, t)
      body.write(0x00) // QoS 0
    }
    val bodyBytes = body.toByteArray()

    val pkt = ByteArrayOutputStream()
    pkt.write(0x82) // SUBSCRIBE
    encodeRemainingLength(pkt, bodyBytes.size)
    pkt.write(bodyBytes)
    synchronized(out) {
      out.write(pkt.toByteArray())
      out.flush()
    }
  }

  /**
   * Publishes a JSON packet over Direct LAN P2P TCP Socket, VPS/Cloudflare WebSocket Relay, AND Global Binary TCP Socket.
   */
  fun publishTcpSocketPacket(topic: String, json: JSONObject, retain: Boolean = false): Boolean {
    if (retain) {
      if (json.optString("type") == "CHILD_DELETE") {
        retainedPacketsOutbox.remove(topic)
      } else {
        retainedPacketsOutbox[topic] = json
      }
    } else if (topic.startsWith(TOPIC_LOCK)) {
      retainedPacketsOutbox.remove(topic)
    }
    val sent = pushDirectLanPacket(json)
    var vpsSent = false
    // VPS/Cloudflare Relay — неблокирующе в активный WebSocket или прямой бинарный TCP-сокет VPS.
    if (vpsEnabled && vpsConnected) {
      val vpsPkt = buildPublishPacket(topic, json, retain)
      try {
        if (vpsWebSocket?.send(ByteString.of(*vpsPkt)) == true) {
          vpsSent = true
        }
      } catch (_: Exception) {}
      vpsRawTcpOut?.let { rawOut ->
        vpsSent = true
        scope.launch {
          try {
            synchronized(rawOut) {
              rawOut.write(vpsPkt)
              rawOut.flush()
            }
          } catch (_: Exception) {}
        }
      }
    }
    val packetBytes = buildPublishPacket(topic, json, retain)
    var wssSent = false
    for (ws in publicWssSockets.toList()) {
      try {
        if (ws.send(ByteString.of(*packetBytes))) {
          wssSent = true
        }
      } catch (_: Exception) {
        publicWssSockets.remove(ws)
      }
    }
    if (globalTcpOuts.isEmpty()) return sent || vpsSent || wssSent

    val snapshot = globalTcpOuts.toList()
    for (out in snapshot) {
      scope.launch {
        try {
          synchronized(out) {
            out.write(packetBytes)
            out.flush()
          }
        } catch (_: Exception) {
          globalTcpOuts.remove(out)
        }
      }
    }
    // Pro 15: Не возвращаем ложный true на мёртвом/зомби TCP-сокете — считаем доставку подтверждённой
    // только если реально ушло по LAN/VPS/WSS или есть живой подтверждённый WAN-брокер!
    return sent || vpsSent || wssSent || hasHealthyLiveWan(maxSilentMs = 95_000L)
  }

  /**
   * v3.3.37 Pro 1: Отправка пакета строго по ОДНОМУ активному каналу с учётом подтверждённого брокера.
   * Для команд управления ПК (`pcCompatibleOnly = true`) НИКОГДА не отправляет пакет в test.mosquitto.org
   * (куда ПК не подключается), а выбирает именно тот брокер (VPS / EMQX / HiveMQ), с которого пришёл живой PC_STATE.
   */
  fun publishSingleChannelPacket(
    topic: String,
    json: JSONObject,
    retain: Boolean = false,
    preferredBrokerLabel: String = "",
    pcCompatibleOnly: Boolean = false
  ): Boolean {
    val packetBytes = buildPublishPacket(topic, json, retain)
    val available = mutableListOf<String>()
    if (vpsEnabled && vpsConnected) available.add("VPS")
    val tcpSnapshot = globalTcpOuts.toList()
    for (out in tcpSnapshot) {
      val lbl = activeTcpOutBrokerLabels[out].orEmpty()
      if (lbl.isNotBlank()) available.add(lbl)
    }
    val wssSnapshot = publicWssSockets.toList()
    for (ws in wssSnapshot) {
      val lbl = activeWssBrokerLabels[ws].orEmpty()
      if (lbl.isNotBlank()) available.add(lbl)
    }

    val chosen = selectBestSingleChannelBroker(available, preferredBrokerLabel, pcCompatibleOnly)
    if (chosen == "VPS" && vpsEnabled && vpsConnected) {
      try {
        if (vpsWebSocket?.send(ByteString.of(*packetBytes)) == true) {
          return true
        }
      } catch (_: Exception) {}
      vpsRawTcpOut?.let { rawOut ->
        scope.launch {
          try {
            synchronized(rawOut) {
              rawOut.write(packetBytes)
              rawOut.flush()
            }
          } catch (_: Exception) {}
        }
        return true
      }
    }
    if (chosen != null) {
      val chosenTcp = tcpSnapshot.firstOrNull { activeTcpOutBrokerLabels[it].equals(chosen, ignoreCase = true) }
      if (chosenTcp != null) {
        scope.launch {
          try {
            synchronized(chosenTcp) {
              chosenTcp.write(packetBytes)
              chosenTcp.flush()
            }
          } catch (_: Exception) {
            globalTcpOuts.remove(chosenTcp)
            activeTcpOutBrokerLabels.remove(chosenTcp)
          }
        }
        return true
      }
      val chosenWss = wssSnapshot.firstOrNull { activeWssBrokerLabels[it].equals(chosen, ignoreCase = true) }
      if (chosenWss != null) {
        try {
          if (chosenWss.send(ByteString.of(*packetBytes))) {
            return true
          }
        } catch (_: Exception) {
          publicWssSockets.remove(chosenWss)
          activeWssBrokerLabels.remove(chosenWss)
        }
      }
    }
    // Резервный проход по допустимым каналам (если список меток успел обновиться)
    if (vpsEnabled && vpsConnected) {
      try {
        if (vpsWebSocket?.send(ByteString.of(*packetBytes)) == true) return true
      } catch (_: Exception) {}
    }
    for (out in tcpSnapshot) {
      val lbl = activeTcpOutBrokerLabels[out].orEmpty()
      if (pcCompatibleOnly && lbl.isNotBlank() && !isPcCompatibleBrokerLabel(lbl)) continue
      scope.launch {
        try {
          synchronized(out) {
            out.write(packetBytes)
            out.flush()
          }
        } catch (_: Exception) {
          globalTcpOuts.remove(out)
          activeTcpOutBrokerLabels.remove(out)
        }
      }
      return true
    }
    for (ws in wssSnapshot) {
      val lbl = activeWssBrokerLabels[ws].orEmpty()
      if (pcCompatibleOnly && lbl.isNotBlank() && !isPcCompatibleBrokerLabel(lbl)) continue
      try {
        if (ws.send(ByteString.of(*packetBytes))) {
          return true
        }
      } catch (_: Exception) {
        publicWssSockets.remove(ws)
        activeWssBrokerLabels.remove(ws)
      }
    }
    return pushDirectLanPacket(json)
  }

  /**
   * v3.3.37 Pro 1: Рассылка пакета по всем ПК-совместимым каналам (VPS + EMQX + HiveMQ, без Mosquitto).
   * Используется для /api/stream_start, /api/screen, /api/sync и повторных попыток команд ПК.
   */
  fun publishPcCompatiblePacket(topic: String, json: JSONObject, retain: Boolean = false): Boolean {
    val packetBytes = buildPublishPacket(topic, json, retain)
    var sentAny = pushDirectLanPacket(json)
    if (vpsEnabled && vpsConnected) {
      try {
        if (vpsWebSocket?.send(ByteString.of(*packetBytes)) == true) sentAny = true
      } catch (_: Exception) {}
      vpsRawTcpOut?.let { rawOut ->
        sentAny = true
        scope.launch {
          try {
            synchronized(rawOut) {
              rawOut.write(packetBytes)
              rawOut.flush()
            }
          } catch (_: Exception) {}
        }
      }
    }
    for (ws in publicWssSockets.toList()) {
      val lbl = activeWssBrokerLabels[ws].orEmpty()
      if (lbl.isNotBlank() && !isPcCompatibleBrokerLabel(lbl)) continue
      try {
        if (ws.send(ByteString.of(*packetBytes))) sentAny = true
      } catch (_: Exception) {
        publicWssSockets.remove(ws)
        activeWssBrokerLabels.remove(ws)
      }
    }
    for (out in globalTcpOuts.toList()) {
      val lbl = activeTcpOutBrokerLabels[out].orEmpty()
      if (lbl.isNotBlank() && !isPcCompatibleBrokerLabel(lbl)) continue
      sentAny = true
      scope.launch {
        try {
          synchronized(out) {
            out.write(packetBytes)
            out.flush()
          }
        } catch (_: Exception) {
          globalTcpOuts.remove(out)
          activeTcpOutBrokerLabels.remove(out)
        }
      }
    }
    return sentAny
  }

  private fun handleIncomingJsonPacket(
    topic: String,
    rawJson: String,
    isFromLan: Boolean,
    sourceBrokerLabel: String = ""
  ) {
    if (!rawJson.startsWith("{")) return
    if (rawJson.contains("\"LAN_PING\"") || rawJson.contains("\"LAN_PONG\"")) return
    // Pro.92: На телефоне ребёнка мгновенно отбрасываем само-эхо и чужие родительские/ПК пакеты ДО парсинга JSON!
    if (shouldDropIncomingPacketOnChild(currentRole == "CHILD", rawJson, topic)) return
    com.example.util.AppEnergyMeter.recordModuleEvent(com.example.util.AppEnergyMeter.ModuleKind.NETWORK)
    scope.launch {
      try {
        val msg = JSONObject(rawJson)
        val now = System.currentTimeMillis()
        _status.value = _status.value.copy(
          packetsReceived = _status.value.packetsReceived + 1,
          lastPacketTimeMs = now
        )

        val msgChildId = msg.optLong("childId", msg.optLong("id", 0L))
        val reportedLanIp = msg.optString("lanIp", "")
        if (reportedLanIp.isNotBlank() &&
            reportedLanIp != "0.0.0.0" &&
            reportedLanIp != "127.0.0.1" &&
            reportedLanIp != getLocalIpv4Address() &&
            currentRole != "CHILD") {
          if (msgChildId > 0L) {
            childLanIps[msgChildId] = reportedLanIp
          }
          if (!_status.value.isLanSocketConnected) {
            connectToChildLanIp(reportedLanIp, msgChildId)
          }
        }

        val type = msg.optString("type", "")
        val pktPairingCode = msg.optString("pairingCode", "")
        when {
          type == "DIRECT_SCREEN_FRAME" || type == "SCREEN_FRAME" || topic.startsWith(TOPIC_SCREEN) || topic.endsWith("/screen") -> {
            // Телефон ребёнка сам отправляет кадры экрана и НЕ должен принимать их обратно с брокера!
            if (currentRole == "CHILD") return@launch
            val rawCid = msg.optLong("childId", topic.substringAfterLast("/").toLongOrNull() ?: 0L)
            val cid = RealtimeCloudRelay.resolveCanonicalChildId(rawCid, pktPairingCode)
            val packetTs = msg.optLong("timestamp", msg.optLong("ts", now))
            if (cid <= 0L) return@launch
            val cachedParentChild = RealtimeCloudRelay.getCachedChild(cid)
            if (cachedParentChild != null && pktPairingCode.isNotBlank()) {
              val localCode = cachedParentChild.pairingCode.replace("-", "").replace(" ", "").uppercase()
              val msgCode = pktPairingCode.replace("-", "").replace(" ", "").uppercase()
              if (localCode.length >= 6 && msgCode.length >= 6 && localCode != msgCode) {
                return@launch
              }
            }
            val appName = msg.optString("activeAppName", "").trim()
            val directB64 = msg.optString("base64Bitmap", "")
            val key = msg.optString("blobKey", "")
            // Пустой пакет очистки топика просто игнорируем без ложных предупреждений
            if (directB64.isBlank() && key.isBlank() && appName.isBlank()) {
              return@launch
            }
            // Кадры DIRECT_SCREEN_FRAME отправляются с retain=false (только в реальном времени).
            // Не отбрасываем живые кадры из-за разницы системных часов между телефоном ребёнка и родителя!
            // Отсекаем только заведомо архивные пакеты старше 10 минут.
            val ageMs = now - packetTs
            if (ageMs > 600_000L) {
              return@launch
            }

            RealtimeCloudRelay.authorizeChildId(cid)
            if (rawCid > 0L) RealtimeCloudRelay.authorizeChildId(rawCid)
            val displayAppName = appName.ifBlank { "Экран ребёнка" }
            val currentMap = _framesByChild.value.toMutableMap()
            val prevEntry = currentMap[cid] ?: currentMap[rawCid] ?: currentMap.values.firstOrNull { it.second.isNotBlank() }

            // Находим все локальные ID профиля ребёнка с этим же 6-значным кодом (на случай пересоздания профиля родителем)
            val cleanIncomingCode = pktPairingCode.replace("-", "").replace(" ", "").uppercase()
            val matchingChildIds = LinkedHashSet<Long>().apply {
              add(cid)
              if (rawCid > 0L) add(rawCid)
              for (c in RealtimeCloudRelay.liveChildrenFlow.value) {
                val cCode = c.pairingCode.replace("-", "").replace(" ", "").uppercase()
                if ((cleanIncomingCode.length >= 6 && cCode == cleanIncomingCode) || RealtimeCloudRelay.liveChildrenFlow.value.size == 1) {
                  add(c.id)
                }
              }
            }

            if (directB64.isNotBlank()) {
              // Дедупликация одинакового кадра со второго брокера в пределах 300 мс
              if (prevEntry != null && (now - prevEntry.third) < 300L && prevEntry.second.length == directB64.length) {
                return@launch
              }
              val entry = Triple(displayAppName, directB64, now)
              for (targetId in matchingChildIds) {
                currentMap[targetId] = entry
              }
              _framesByChild.value = currentMap
              com.example.util.DeviceControlDebugger.logEvent(
                "КАДР_ЭКРАНА_ПРИНЯТ",
                "Живой кадр экрана от #$cid: «${displayAppName.take(45)}» (${directB64.length / 1024} КБ)",
                "SUCCESS",
                "P2P"
              )
            } else if (key.isNotBlank()) {
              val downloaded = RealtimeCloudRelay.downloadLargeBlob(key).orEmpty()
              if (downloaded.isNotBlank()) {
                val entry = Triple(displayAppName, downloaded, now)
                for (targetId in matchingChildIds) {
                  currentMap[targetId] = entry
                }
                _framesByChild.value = currentMap
              }
            } else if (appName.isNotBlank()) {
              // Пакет с названием приложения (без картинки) обновляет заголовок,
              // НЕ затирая текущий снимок экрана!
              val freshPrevB64 = prevEntry?.takeIf { it.second.isNotBlank() && (now - it.third <= 600_000L) }?.second.orEmpty()
              val entryTs = prevEntry?.takeIf { freshPrevB64.isNotBlank() }?.third ?: now
              val entry = Triple(displayAppName, freshPrevB64, entryTs)
              for (targetId in matchingChildIds) {
                currentMap[targetId] = entry
              }
              _framesByChild.value = currentMap
            }
          }
          type == "LOCK_STATE" || topic.startsWith(TOPIC_LOCK) -> {
            val rawCid = msg.optLong("childId", msg.optLong("id", 0L))
            if (currentRole == "CHILD") {
              val myAuthCode = thisDeviceBoundPairingCode.ifBlank {
                RealtimeCloudRelay.resolveAuthoritativePairingCode(thisDeviceBoundChildId)
              }
              if (!isIncomingCommandAllowedForChild(
                  isChildRole = true,
                  command = "LOCK_STATE",
                  incomingPairingCode = pktPairingCode,
                  expectedPairingCode = myAuthCode,
                  incomingChildId = rawCid,
                  boundChildId = thisDeviceBoundChildId
                )) {
                return@launch
              }
            }
            val cid = RealtimeCloudRelay.resolveCanonicalChildId(rawCid, pktPairingCode)
            val locked = msg.optBoolean("isDeviceLocked", false)
            val ts = msg.optLong("timestamp", msg.optLong("ts", now))
            val accepted = RealtimeCloudRelay.ingestAuthoritativeLockJson(msg)
            if (cid > 0L && accepted && currentRole == "CHILD") {
              val localBound = thisDeviceBoundChildId.takeIf { it > 0L } ?: cid
              com.example.util.BootPrefs.saveDeviceLockState(appContext, locked, updatedAtMs = if (ts > 0L) ts else now)
              _incomingCommandsFlow.tryEmit(Triple(localBound, if (locked) "LOCK" else "UNLOCK", ""))
              applyImmediateLockOrUnlockIfChild(localBound, locked)
            }
          }
          type != "APP_UPDATE_PENDING" && (type == "CMD" || topic.startsWith(TOPIC_CMD) || topic.endsWith("/cmd") || msg.has("command")) -> {
            // Телефон РОДИТЕЛЯ сам отправляет команды в TOPIC_CMD и не должен принимать/логировать свои же эхо-пакеты!
            if (currentRole != "CHILD") return@launch
            val rawCid = msg.optLong("childId", topic.substringAfterLast("/").toLongOrNull() ?: 0L)
            val cmd = msg.optString("command", "")
            val payload = msg.optString("payload", "")
            val myAuthCode = thisDeviceBoundPairingCode.ifBlank {
              RealtimeCloudRelay.resolveAuthoritativePairingCode(thisDeviceBoundChildId)
            }
            if (!isIncomingCommandAllowedForChild(
                isChildRole = true,
                command = cmd,
                incomingPairingCode = pktPairingCode,
                expectedPairingCode = myAuthCode,
                incomingChildId = rawCid,
                boundChildId = thisDeviceBoundChildId
              )) {
              return@launch
            }
            val resolvedCid = RealtimeCloudRelay.resolveCanonicalChildId(rawCid, pktPairingCode)
            val cid = thisDeviceBoundChildId.takeIf { it > 0L } ?: resolvedCid
            val cmdId = msg.optString("cmdId", "")
            val ts = msg.optLong("timestamp", now)
            // Допускаем расхождение системных часов между телефонами до 12 часов (дубли режутся по cmdId)!
            val maxAgeMs = 12L * 3600_000L
            val ageMs = kotlin.math.abs(now - ts)
            if (cmd.isNotBlank() && ageMs >= maxAgeMs) {
              com.example.util.DeviceControlDebugger.logEvent(
                "СТАРАЯ_КОМАНДА_ОТБРОШЕНА",
                "Отброшена устаревшая команда [$cmd] (возраст ${ageMs / 1000} с)",
                "BLOCKED",
                "P2P"
              )
            } else if (cmd.isNotBlank() && ageMs < maxAgeMs) {
              // 1. Тихая фильтрация сетевых эхо-копий одного и того же пакета (с одинаковым cmdId) от параллельных брокеров (emqx + hivemq + LAN)
              if (cmdId.isNotBlank()) {
                val prevIdTs = processedCmdIds.putIfAbsent(cmdId, now)
                if (prevIdTs != null && (now - prevIdTs) < 60_000L) {
                  return@launch
                }
              }
              // 2. Анти-дребезг повторных команд с разными cmdId:
              // для LOUD_RING — 8 с, для частых запросов экрана TAKE_SCREENSHOT / START_LIVE_STREAM — 650 мс (чтобы опрос раз в 2 с никогда не блокировался!)
              val cmdDedupWindowMs = when (cmd) {
                "LOUD_RING" -> 8_000L
                "TAKE_SCREENSHOT", "START_LIVE_STREAM", "STOP_LIVE_STREAM", "QUERY_ACTIVE_APP" -> 650L
                "PING", "MAP_VIEWING" -> 1_500L
                else -> 1_200L
              }
              val cmdSig = "${cid}_${cmd}_${payload.trim()}"
              val prevCmdTs = recentIncomingCmdSignatures[cmdSig] ?: 0L
              if (now - prevCmdTs < cmdDedupWindowMs) {
                if (cmd != "PING" && cmd != "MAP_VIEWING" && cmd != "TAKE_SCREENSHOT") {
                  com.example.util.DeviceControlDebugger.logEvent(
                    "ДУБЛЬ_КОМАНДЫ_ОТБРОШЕНА",
                    "Отброшен дубликат команды [$cmd] со второго канала (${now - prevCmdTs} мс)",
                    "INTERCEPTED",
                    "P2P"
                  )
                }
                return@launch
              }
              recentIncomingCmdSignatures[cmdSig] = now
              if ((cmd != "PING" || payload == "WAKE") && cmd != "MAP_VIEWING") {
                val safePayload = if (cmd == "SET_MASTER_PIN") "****" else payload.take(45)
                com.example.util.DeviceControlDebugger.logEvent(
                  "КОМАНДА_ПОЛУЧЕНА",
                  "Принята команда [$cmd] для #$cid (payload=$safePayload)",
                  "SUCCESS",
                  "P2P"
                )
              }

              markParentPresenceActive(cid)
              if (cmd == "MAP_VIEWING") {
                lastParentMapViewMs = now
              } else if (cmd == "PING") {
                if (payload.equals("WAKE", ignoreCase = true) || payload.equals("WAKE_CONFIRM", ignoreCase = true)) {
                  appContext?.let { ctx ->
                    if (!com.example.service.KidsGuardBackgroundService.isRunning) {
                      com.example.service.KidsGuardBackgroundService.start(ctx, cid, enableProjectionFgs = false)
                    }
                  }
                  startChildTcpServerIfNeeded()
                  sendSingleChildLanBeaconNow()
                }
                RealtimeCloudRelay.publishChildPong(cid)
                if (payload.equals("WAKE", ignoreCase = true)) {
                  RealtimeCloudRelay.publishChildDebugLogs(
                    childId = cid,
                    fullDump = false,
                    triggerReason = "Сигнал пробуждения от родителя (Разбудить)"
                  )
                }
              } else if (cmd == "PARENT_SESSION_START") {
                RealtimeCloudRelay.publishChildPong(cid)
                RealtimeCloudRelay.publishChildDebugLogs(
                  childId = cid,
                  fullDump = false,
                  triggerReason = "Вход родителя в панель управления"
                )
              } else if (cmd == "REQUEST_DEBUG_LOGS") {
                RealtimeCloudRelay.publishChildDebugLogs(
                  childId = cid,
                  fullDump = true,
                  triggerReason = "Запрос лога от родителя"
                )
              } else if (cmd == "CLEAR_DEBUG_LOGS") {
                com.example.util.DeviceControlDebugger.clearLogs()
                com.example.util.DeviceControlDebugger.logEvent(
                  "ЛОГ_РЕБЁНКА_ОЧИЩЕН",
                  "Журнал диагностики на телефоне ребёнка #$cid полностью очищен по команде родителя",
                  "SUCCESS",
                  "CHILD"
                )
                RealtimeCloudRelay.publishChildDebugLogs(
                  childId = cid,
                  fullDump = true,
                  triggerReason = "Подтверждение очистки лога"
                )
              } else if (cmd == "SET_REMOTE_LOGGING") {
                val en = payload.trim().equals("ON", ignoreCase = true) || payload.trim() == "1"
                com.example.util.DeviceControlDebugger.setLoggingEnabled(appContext, en)
                if (en) {
                  RealtimeCloudRelay.publishChildDebugLogs(
                    childId = cid,
                    fullDump = true,
                    triggerReason = "Включение удалённого логирования"
                  )
                }
              }
              if (cmd == "UNLOCK") {
                com.example.util.BootPrefs.saveDeviceLockState(appContext, false, updatedAtMs = ts)
                RealtimeCloudRelay.setLocalAuthoritativeLock(cid, false, ts)
                applyImmediateLockOrUnlockIfChild(cid, false)
              } else if (cmd == "LOCK") {
                com.example.util.BootPrefs.saveDeviceLockState(appContext, true, updatedAtMs = ts)
                RealtimeCloudRelay.setLocalAuthoritativeLock(cid, true, ts)
                applyImmediateLockOrUnlockIfChild(cid, true)
              } else if (cmd == "SET_PROTECT_SETTINGS") {
                val en = payload.trim().equals("ON", ignoreCase = true) || payload.trim() == "1" || payload.trim().equals("true", ignoreCase = true)
                appContext?.let { com.example.util.BootPrefs.setProtectSettingsEnabled(it, en) }
                RealtimeCloudRelay.publishChildPong(cid)
              } else if (cmd == "SET_A11Y_SHIELD") {
                val en = payload.trim().equals("ON", ignoreCase = true) || payload.trim() == "1" || payload.trim().equals("true", ignoreCase = true)
                appContext?.let { ctx ->
                  com.example.util.BootPrefs.setA11yTamperShieldEnabled(ctx, en)
                  if (!en) {
                    com.example.service.LockOverlayService.hideA11yTamperShield(ctx)
                  }
                }
                RealtimeCloudRelay.publishChildPong(cid)
              } else if (cmd == "SET_DOH_BLOCK") {
                val en = payload.trim().equals("ON", ignoreCase = true) || payload.trim() == "1" || payload.trim().equals("true", ignoreCase = true)
                appContext?.let { ctx ->
                  com.example.util.BootPrefs.setDohBlockEnabled(ctx, en)
                  com.example.service.KidsGuardDnsFilterVpnService.dohBlockEnabledCache = en
                }
                RealtimeCloudRelay.publishChildPong(cid)
              } else if (cmd == "SET_SHADE_GUARD") {
                val en = payload.trim().equals("ON", ignoreCase = true) || payload.trim() == "1" || payload.trim().equals("true", ignoreCase = true)
                appContext?.let { ctx ->
                  com.example.util.BootPrefs.setShadeGuardEnabled(ctx, en)
                }
                RealtimeCloudRelay.publishChildPong(cid)
              } else if (cmd == "SET_DNS_FILTER") {
                val en = payload.trim().equals("ON", ignoreCase = true) || payload.trim() == "1" || payload.trim().equals("true", ignoreCase = true)
                appContext?.let { ctx ->
                  com.example.service.KidsGuardDnsFilterVpnService.applyEnabledState(ctx, en)
                }
                RealtimeCloudRelay.publishChildPong(cid)
              } else if (cmd == "SET_ALLOW_LOCAL_PIN") {
                val en = payload.trim().equals("ON", ignoreCase = true) || payload.trim() == "1" || payload.trim().equals("true", ignoreCase = true)
                appContext?.let { ctx ->
                  com.example.util.BootPrefs.setAllowLocalPinUnlock(ctx, en)
                  if (com.example.util.BootPrefs.isDeviceLocked(ctx)) {
                    com.example.service.KidsGuardAccessibilityService.instance?.hideLockOverlay()
                    com.example.util.DeviceTotalLockManager.enforceTotalLock(ctx, com.example.util.BootPrefs.getDeviceLockReason(ctx), persistToBootPrefs = false)
                  }
                }
                RealtimeCloudRelay.publishChildPong(cid)
              } else if (cmd == "BLOCK_DOMAIN") {
                appContext?.let { com.example.util.BootPrefs.saveBlockedDomain(it, payload, true) }
                com.example.service.KidsGuardAccessibilityService.instance?.setDomainBlockedImmediate(payload, true)
              } else if (cmd == "UNBLOCK_DOMAIN") {
                appContext?.let { com.example.util.BootPrefs.saveBlockedDomain(it, payload, false) }
                com.example.service.KidsGuardAccessibilityService.instance?.setDomainBlockedImmediate(payload, false)
              } else if (cmd == "UPDATE_APP" || cmd == "APP_UPDATE") {
                val ctx = appContext
                if (ctx != null) {
                  val targetVer = if (payload.contains("|")) payload.substringBefore("|").trim() else ""
                  val rawUrl = if (payload.contains("|")) payload.substringAfter("|").trim() else payload.trim()
                  val targetUrl = rawUrl.ifBlank { com.example.util.ApkUpdateInstaller.SHARED_APK_URL }
                  com.example.util.ApkUpdateInstaller.downloadAndInstallLatestApk(
                    context = ctx,
                    customUrl = targetUrl,
                    isSilentChildUpdate = true,
                    targetChildId = cid,
                    targetVersionOverride = targetVer
                  )
                }
              }
              _incomingCommandsFlow.tryEmit(Triple(cid, cmd, payload))
            }
          }
          type == "APP_UPDATE_PENDING" -> {
            if (currentRole == "CHILD") {
              val ctx = appContext
              val targetVer = msg.optString("targetVersion", "").trim()
              val targetUrl = msg.optString("downloadUrl", "").trim()
              val expiresAtMs = msg.optLong("expiresAtMs", 0L)
              val targetCode = normalizePairingCode(msg.optString("pairingCode", ""))
              val myCode = normalizePairingCode(thisDeviceBoundPairingCode)
              val codeOk = myCode.length < 6 || targetCode.length < 6 || myCode == targetCode
              if (ctx != null && codeOk && targetUrl.isNotBlank()) {
                val installedVer = com.example.util.AppVersionInfo.installedApkVersion(ctx)
                val (lastTrigVer, lastTrigTs) = com.example.util.BootPrefs.getLastRetainedUpdateTriggered(ctx)
                val targetCid = thisDeviceBoundChildId.takeIf { it > 0L }
                  ?: msg.optLong("childId", 1L).takeIf { it > 0L }
                  ?: 1L
                if (targetVer.isNotBlank() &&
                  com.example.util.ApkUpdateInstaller.compareVersions(installedVer, targetVer) >= 0
                ) {
                  // Ребёнок уже обновился до целевой версии — очищаем retained-топик на брокере
                  clearRetainedTopic("$TOPIC_CMD/update_$targetCid")
                  if (myCode.length >= 6) {
                    clearRetainedTopic("$TOPIC_CMD/update_code_$myCode")
                  }
                } else if (shouldTriggerRetainedBrokerUpdate(
                    installedVersion = installedVer,
                    targetVersion = targetVer,
                    expiresAtMs = expiresAtMs,
                    lastTriggeredVersion = lastTrigVer,
                    lastTriggeredAtMs = lastTrigTs,
                    nowMs = now
                  )) {
                  com.example.util.BootPrefs.recordLastRetainedUpdateTriggered(ctx, targetVer, now)
                  com.example.util.DeviceControlDebugger.logEvent(
                    "OTA_АВТОПОДХВАТ",
                    "Обнаружено отложенное обновление v$targetVer на брокере — автозагрузка запущена",
                    "SUCCESS",
                    "CHILD"
                  )
                  com.example.util.ApkUpdateInstaller.downloadAndInstallLatestApk(
                    context = ctx,
                    customUrl = targetUrl,
                    isSilentChildUpdate = true,
                    targetChildId = targetCid,
                    targetVersionOverride = targetVer
                  )
                }
              }
            }
          }
          type in listOf("CHILD_STATE", "CHILD_PATCH", "CHILD_PONG", "CHILD_OFFLINE", "CHILD_DELETE", "PAIR_LOOKUP_REQ") || topic.startsWith(TOPIC_STATE) -> {
            if (type == "PAIR_LOOKUP_REQ") {
              val reqIp = msg.optString("requesterIp", "")
              val reqCode = msg.optString("pairingCode", "")
              if (shouldReplyToPairLookupOnChild(currentRole, reqCode, thisDeviceBoundPairingCode)) {
                val nowLookupMs = System.currentTimeMillis()
                if (nowLookupMs - lastPairLookupChildPongMs >= 3_000L) {
                  lastPairLookupChildPongMs = nowLookupMs
                  val cid = thisDeviceBoundChildId.takeIf { it > 0L } ?: 1L
                  startChildTcpServerIfNeeded()
                  sendSingleChildLanBeaconNow()
                  RealtimeCloudRelay.publishChildPong(cid)
                }
              }
              RealtimeCloudRelay.rebroadcastAllChildrenForPairing(reqIp)
            } else {
              // Блокировку/разблокировку управляем ТОЛЬКО через LOCK_STATE и CMD
              // (LOCK/UNLOCK). Старый CHILD_STATE с isDeviceLocked=false НЕ должен
              // мгновенно снимать только что включённую блокировку.
              RealtimeCloudRelay.ingestImmediateStateJson(msg)
            }
          }
          type == "PC_STATE" || topic.contains("/pc_state") -> {
            com.example.data.pc.PcBlockerClient.ingestP2pStateJson(msg, topic, sourceBrokerLabel)
          }
          type == "PC_STREAM_FRAME" || topic.contains("/pc_stream") -> {
            com.example.data.pc.PcBlockerClient.ingestP2pStreamFrame(msg)
          }
          type == "PC_SCREEN" || topic.contains("/pc_screen") -> {
            com.example.data.pc.PcBlockerClient.ingestP2pScreenJson(msg, sourceBrokerLabel)
          }
          type == "PC_CHAT" || type == "PC_CHAT_CLEAR" || topic.contains("/pc_chat") -> {
            com.example.data.pc.PcBlockerClient.ingestP2pChatJson(msg)
          }
          type == "POWER_STATS" -> {
            com.example.data.cloud.ChildPowerStats.ingest(msg)
          }
          type == "OFFLINE_HISTORY_BUNDLE" -> {
            _incomingOfflineBundlesFlow.tryEmit(msg)
          }
          topic.startsWith(TOPIC_DATA) || type in listOf("LOC_HISTORY", "APPS_LIST", "APP_PATCH", "PARENT_POLICY_SYNC", "MASTER_PIN_SYNC", "CHAT", "CHAT_READ", "CHAT_TYPING", "CHAT_CLEAR", "ALERT", "CHILD_DEBUG_LOGS", "RULES_LIST") -> {
            RealtimeCloudRelay.ingestImmediateDataJson(msg)
            handleImmediateIncomingSosOrChatOnParent(msg, now)
          }
        }

        if (isFromLan) {
          _status.value = _status.value.copy(
            isLanSocketConnected = true,
            activeTransportLabel = computeActiveTransportLabel(lanConnectedOverride = true)
          )
        }
      } catch (_: Exception) {}
    }
  }

  fun storeReceivedScreenFrame(childId: Long, activeAppName: String, base64Bitmap: String, timestamp: Long = System.currentTimeMillis()) {
    val now = System.currentTimeMillis()
    val cid = if (childId > 0L) childId else 1L
    val currentMap = _framesByChild.value.toMutableMap()
    val prevEntry = currentMap[cid]
    // НИКОГДА не затираем предыдущий живой снимок экрана пустой строкой base64Bitmap="",
    // когда приходит только обновление заголовка активного окна!
    val prevB64 = prevEntry?.second?.takeIf { it.isNotBlank() }.orEmpty()
    val resolvedB64 = base64Bitmap.ifBlank { prevB64 }
    val resolvedTs = if (base64Bitmap.isNotBlank()) now else (prevEntry?.takeIf { prevB64.isNotBlank() }?.third ?: now)
    currentMap[cid] = Triple(activeAppName.ifBlank { prevEntry?.first ?: "Экран ребёнка" }, resolvedB64, resolvedTs)
    _framesByChild.value = currentMap
  }

  /**
   * Streams a live screen frame directly over BOTH the LAN P2P Socket and the Global Binary TCP Socket
   * on the child's own dedicated topic `TOPIC_SCREEN/$childId`!
   */
  fun updateActiveAppLabelOnly(childId: Long, activeAppName: String) {
    if (childId <= 0L || activeAppName.isBlank()) return
    val now = System.currentTimeMillis()
    val currentMap = _framesByChild.value.toMutableMap()
    val prev = currentMap[childId]
    val prevB64 = prev?.second.orEmpty()
    val prevTs = prev?.takeIf { prevB64.isNotBlank() }?.third ?: now
    currentMap[childId] = Triple(activeAppName, prevB64, prevTs)
    _framesByChild.value = currentMap
  }

  fun pushDirectScreenFrame(childId: Long, activeAppName: String, base64Bitmap: String): Boolean {
    val cid = if (childId > 0) childId else 1L
    val now = System.currentTimeMillis()
    val currentMap = _framesByChild.value.toMutableMap()
    val prevB64 = currentMap[cid]?.second?.takeIf { it.isNotBlank() }.orEmpty()
    val effectiveLocalB64 = base64Bitmap.ifBlank { prevB64 }
    currentMap[cid] = Triple(activeAppName, effectiveLocalB64, now)
    _framesByChild.value = currentMap

    val cachedChild = RealtimeCloudRelay.getCachedChild(cid)
    val cachedCode = RealtimeCloudRelay.resolveAuthoritativePairingCode(cid)
    val cachedName = cachedChild?.name.orEmpty()
    val packet = JSONObject().apply {
      put("type", "DIRECT_SCREEN_FRAME")
      put("childId", cid)
      if (cachedCode.isNotBlank()) {
        put("pairingCode", cachedCode)
      }
      if (cachedName.isNotBlank()) {
        put("childName", cachedName)
      }
      put("activeAppName", activeAppName)
      put("base64Bitmap", base64Bitmap)
      put("lanIp", getLocalIpv4Address())
      put("timestamp", now)
    }
    // Если есть прямой LAN-сокет — кадр идёт и по Wi-Fi, без мобильного трафика.
    val sentLan = pushDirectLanPacket(packet)
    // НЕ retain: иначе брокер часами хранит старый кадр и присылает его при реконнекте.
    val sentCloud = publishTcpSocketPacket("$TOPIC_SCREEN/$cid", packet, retain = false)
    if (base64Bitmap.isNotBlank()) {
      com.example.util.DeviceControlDebugger.logEvent(
        "КАДР_ЭКРАНА_ОТПРАВЛЕН",
        "Отправлен снимок экрана #$cid: «${activeAppName.take(40)}» (${base64Bitmap.length / 1024} КБ)",
        "SUCCESS",
        "P2P"
      )
    }
    return sentLan || sentCloud
  }

  fun pushDirectLanPacket(json: JSONObject): Boolean {
    var sent = false
    val line = json.toString()
    parentSocketWriter?.let { w ->
      try {
        w.println(line)
        if (w.checkError()) {
          parentSocketWriter = null
          try { parentClientSocket?.close() } catch (_: Exception) {}
          parentClientSocket = null
        } else {
          sent = true
        }
      } catch (_: Exception) {
        parentSocketWriter = null
      }
    }
    for (w in connectedParentClients) {
      try {
        w.println(line)
        if (w.checkError()) {
          connectedParentClients.remove(w)
        } else {
          sent = true
        }
      } catch (_: Exception) {
        connectedParentClients.remove(w)
      }
    }
    return sent
  }

  private suspend fun applyImmediateLockOrUnlockIfChild(targetId: Long, locked: Boolean) {
    val ctx = appContext ?: return
    try {
      val bootCfg = com.example.util.BootPrefs.load(ctx)
      val dao = try { com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao() } catch (_: Exception) { null }
      val cfg = try { dao?.getFamilyConfigOnce() } catch (_: Exception) { null }
      val effectiveRole = cfg?.selectedRole?.takeIf { it.isNotBlank() }
        ?: bootCfg.permanentHardwareRole.takeIf { it.isNotBlank() }
        ?: bootCfg.role
      if (effectiveRole != "CHILD") return
      com.example.util.BootPrefs.saveDeviceLockState(ctx, locked)
      try {
        val allLocal = dao?.getAllChildrenOnce().orEmpty()
        for (c in allLocal) {
          dao?.setChildDeviceLocked(c.id, locked)
        }
        if (targetId > 0L) {
          dao?.setChildDeviceLocked(targetId, locked)
        }
      } catch (_: Exception) {}
      if (locked) {
        com.example.util.DeviceTotalLockManager.enforceTotalLock(
          ctx,
          "Экран заблокирован родителем.\nРазблокируйте через телефон родителя или введите PIN-код ниже."
        )
      } else {
        com.example.util.DeviceTotalLockManager.releaseTotalLock(ctx)
      }
    } catch (_: Exception) {}
  }

  @Volatile
  private var lastLoudSirenPlayedAtMs: Long = 0L

  private suspend fun handleImmediateIncomingSosOrChatOnParent(msg: JSONObject, now: Long) {
    val ctx = appContext ?: return
    try {
      val type = msg.optString("type", "")
      if (type != "ALERT" && type != "CHAT") return
      val ts = msg.optLong("timestamp", msg.optLong("ts", now))
      // Отбрасываем только пакеты старше 15 минут (устойчивость к разнице системных часов между телефонами)
      if (kotlin.math.abs(now - ts) > 900_000L) return

      val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
      val cfg = dao.getFamilyConfigOnce()
      val localRole = cfg?.selectedRole ?: "PARENT"

      val allChildren = dao.getAllChildrenOnce()
      val rawCid = msg.optLong("childId", 1L).coerceAtLeast(1L)
      val pktCode = msg.optString("pairingCode", "").trim()
      val pktName = msg.optString("childName", msg.optString("senderName", "")).trim()

      val matchedChild = allChildren.firstOrNull { pktCode.isNotBlank() && it.pairingCode.equals(pktCode, ignoreCase = true) }
        ?: allChildren.firstOrNull {
          pktName.isNotBlank() &&
            !pktName.equals("Ребёнок", ignoreCase = true) &&
            !pktName.equals("Родитель", ignoreCase = true) &&
            it.name.equals(pktName, ignoreCase = true)
        }
        ?: allChildren.firstOrNull { it.id == rawCid }
        ?: allChildren.firstOrNull { it.id == cfg?.currentActiveChildId }
        ?: allChildren.firstOrNull()

      val matchedChildId = matchedChild?.id ?: rawCid

      if (type == "ALERT" && localRole != "CHILD") {
        val alertType = msg.optString("alertType", "GENERAL")
        val title = msg.optString("title", "Оповещение KidsGuard")
        val messageText = msg.optString("message", "")
        val payload = msg.optString("payload", "")

        com.example.data.repository.ParentalControlRepository.ingestIncomingAlertIfNew(
          context = ctx,
          dao = dao,
          alert = com.example.data.model.AlertNotificationEntity(
            id = 0,
            childId = matchedChildId,
            type = alertType,
            title = title,
            message = messageText,
            extraPayload = payload,
            timestamp = ts,
            isRead = false
          )
        )

        if (alertType == "SOS" && (now - lastLoudSirenPlayedAtMs) > 12_500L) {
          lastLoudSirenPlayedAtMs = now
          com.example.util.SoundAlertManager.playLoudAttentionSignal(ctx)
        }
      } else if (type == "CHAT") {
        val senderRole = msg.optString("senderRole", msg.optString("sender", "CHILD")).ifBlank { "CHILD" }
        val shouldIngest = (localRole != "CHILD" && senderRole == "CHILD") ||
          (localRole == "CHILD" && senderRole == "PARENT")
        if (shouldIngest) {
          val text = msg.optString("text", "").trim()
          val senderName = msg.optString("senderName", if (senderRole == "CHILD") (matchedChild?.name ?: "Ребёнок") else "Родитель")
          val isAttention = msg.optBoolean("isAttentionSignal", msg.optBoolean("attention", false))
          if (text.isNotBlank()) {
            com.example.data.repository.ParentalControlRepository.ingestIncomingChatIfNew(
              context = ctx,
              dao = dao,
              incomingMsg = com.example.data.model.ChatMessageEntity(
                id = 0,
                childId = matchedChildId,
                senderRole = senderRole,
                senderName = senderName,
                text = text,
                timestamp = ts,
                isRead = false,
                isAttentionSignal = isAttention
              )
            )
            // Внимание: сирена на телефоне ребёнка запускается ТОЛЬКО командой LOUD_RING,
            // чтобы пакет CHAT не перезапускал сирену повторно!
          }
        }
      }
    } catch (_: Exception) {}
  }
}
