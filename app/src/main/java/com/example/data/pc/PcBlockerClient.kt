package com.example.data.pc

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.example.data.cloud.DirectP2pSocketEngine
import com.example.data.local.KidsGuardDatabase
import com.example.data.model.OfflineActivityLogEntity
import java.text.SimpleDateFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject

data class PcEntryLimit(
  val daily: Int = 0,
  val total: Int = 0,
  val from: String = "",
  val to: String = "",
  val closeTab: Boolean = true
)

data class PcEntry(
  val name: String,
  val enabled: Boolean,
  val blocked: Boolean,
  val text: String = "",
  val limit: PcEntryLimit = PcEntryLimit(),
  val domainsCount: Int = 0,
  val programsCount: Int = 0,
  val ipsCount: Int = 0,
  val keywordsCount: Int = 0,
  val domains: List<String> = emptyList(),
  val programs: List<String> = emptyList(),
  val ips: List<String> = emptyList(),
  val keywords: List<String> = emptyList(),
  val todaySec: Int = 0,
  val totalSec: Int = 0
)

data class PcFullLockState(
  val now: Boolean = false,
  val blocked: Boolean = false,
  val text: String = "без ограничений",
  val hasAccount: Boolean = false,
  val childAccount: String = "",
  val daily: Int = 0,
  val total: Int = 0,
  val from: String = "",
  val to: String = ""
)

data class PcActiveWindow(
  val title: String,
  val proc: String,
  val user: String = "",
  val ts: Long = 0L,
  val isConsole: Boolean = true
)

data class PcActivityItem(
  val label: String,
  val seconds: Int,
  /** Когда программа/окно были впервые открыты за этот день (epoch ms, часы ПК). 0 = неизвестно. */
  val startedAtMs: Long = 0L,
  /** Учётная запись Windows, к которой относится запись (пусто — общая/неизвестна). */
  val userName: String = ""
)

data class PcActivityUser(
  val user: String,
  val procs: List<PcActivityItem> = emptyList(),
  val titles: List<PcActivityItem> = emptyList(),
  val sites: List<PcActivityItem> = emptyList()
)

data class PcOfflineHistoryItem(
  val ts: Long,
  val day: String,
  val hour: Int,
  val user: String,
  val proc: String,
  val title: String,
  val sec: Int
)

data class PcChatMessage(
  val id: String,
  val sender: String, // "PARENT" or "PC"
  val user: String = "",
  val text: String,
  val timestampMs: Long = System.currentTimeMillis()
)

data class PcSelfUpdateStatus(
  val active: Boolean = false,
  val stage: String = "idle",
  val message: String = "",
  val targetVersion: String = "",
  val error: String = "",
  val ts: Long = 0L
)

data class PcConnectionState(
  val isOnline: Boolean = false,
  val isLanHttpAuthenticated: Boolean = false,
  val transportLabel: String = "Ожидание связи с ПК (P2P / Wi-Fi)...",
  val pcName: String = "Windows ПК ребёнка",
  /** Версия ПК-агента (hosts_blocker.py): 5.5+ умеет HD-кадр и REC HD, 5.6+ умеет чат и трей-иконку, 6.1+ умеет удалённое самообновление. */
  val pcScriptVersion: String = "",
  val lanIp: String = "",
  val port: Int = 8765,
  val pairingCode: String = "101-701",
  val computerTodaySec: Int = 0,
  val computerTotalSec: Int = 0,
  val fullLock: PcFullLockState = PcFullLockState(),
  val entries: List<PcEntry> = defaultPcEntries(),
  val activeWindows: List<PcActiveWindow> = emptyList(),
  /** Имя пользователя активного консольного сеанса Windows (v6.0+). */
  val activeConsoleUser: String = "",
  /** Непусто, если на ПК отвечает только фоновый (неактивный) агент, а в активном сеансе агента нет. */
  val backgroundOnlyAgentUser: String = "",
  /** Все локальные учётные записи Windows (для переключения в «Полной блокировке ПК»). */
  val windowsUsers: List<String> = emptyList(),
  val activityDate: String = "",
  val activityByUser: List<PcActivityUser> = emptyList(),
  val activityByDate: Map<String, List<PcActivityUser>> = emptyMap(),
  val hourlyUsageMinutes: List<Int> = List(24) { 0 },
  val offlineHistory: List<PcOfflineHistoryItem> = emptyList(),
  val screenBase64: String = "",
  val screenUser: String = "",
  val screenTimestampMs: Long = 0L,
  // Время ПОЛУЧЕНИЯ кадра на телефоне (часы телефона). Часы ПК могут быть сдвинуты
  // на час/пояс — для подписи «кадр получен в …» используем именно это значение.
  val screenReceivedAtMs: Long = 0L,
  val lastSyncMs: Long = 0L,
  /** Запись экрана ПК, которую сейчас пишет сам ПК-агент (HD, без сильного сжатия). */
  val pcRecordingActive: Boolean = false,
  val pcRecordingPath: String = "",
  val pcRecordingSeconds: Int = 0,
  val pcRecordingFrames: Int = 0,
  /** Последний HD-скриншот, сохранённый ПК-агентом на диск. */
  val lastScreenshotPath: String = "",
  val lastScreenshotAtMs: Long = 0L,
  /** Разрешена ли ребёнку иконка чата в системном трее Windows (по умолчанию ВЫКЛ). */
  val chatTrayEnabled: Boolean = false,
  /** История сообщений чата с ПК. */
  val chatMessages: List<PcChatMessage> = emptyList(),
  /** Непустая ошибка авторизации (пароль панели ПК), если ПК отклонил изменение. */
  val authErrorMessage: String? = null,
  /** Имена правил (lowercase), для которых команда ещё ждёт подтверждения от ПК. */
  val pendingEntryNames: Set<String> = emptySet(),
  /** Обратный отсчёт (сек) при 10-секундном перезапуске входа Windows для активации агента v5.8. */
  val sessionRestartCountdownSec: Int = 0,
  /** Статус удалённого самообновления ПК (.exe с GitHub или локальная сборка PyInstaller, v6.1+). */
  val selfUpdate: PcSelfUpdateStatus = PcSelfUpdateStatus(),
  val statusMessage: String? = null
)

/** Один живой кадр экрана ПК, готовый к отрисовке в Compose. */
data class PcLiveFrame(
  val bitmap: Bitmap,
  val timestampMs: Long = System.currentTimeMillis(),
  val width: Int = bitmap.width,
  val height: Int = bitmap.height
)

/** Профиль качества живого потока экрана ПК (влияет на размер кадра и трафик). */
enum class PcStreamQuality(val label: String, val width: Int, val height: Int, val jpegQuality: Int) {
  ECONOMY("Эконом", 480, 270, 45),
  BALANCED("Баланс", 640, 360, 50),
  HD("HD", 1280, 720, 68),
  FULL_HD("Full HD", 1920, 1080, 80)
}

/** Состояние живого видеопотока экрана ПК (сколько кадров/с, какой транспорт, ошибки). */
data class PcStreamStatus(
  val isActive: Boolean = false,
  val transport: String = "",
  val fps: Float = 0f,
  val frames: Int = 0,
  val lastFrameMs: Long = 0L,
  val error: String? = null,
  val quality: PcStreamQuality = PcStreamQuality.BALANCED
)

private fun defaultPcEntries(): List<PcEntry> = listOf(
  PcEntry(
    name = "TikTok",
    enabled = true,
    blocked = true,
    domainsCount = 13,
    programsCount = 1,
    domains = listOf("tiktok.com", "musical.ly", "tiktokv.com", "tiktokcdn.com"),
    programs = listOf("TikTok.exe")
  ),
  PcEntry(
    name = "Instagram",
    enabled = true,
    blocked = true,
    domainsCount = 3,
    programsCount = 1,
    domains = listOf("instagram.com", "cdninstagram.com", "ig.me"),
    programs = listOf("Instagram.exe")
  ),
  PcEntry(
    name = "YouTube",
    enabled = true,
    blocked = true,
    domainsCount = 7,
    programsCount = 2,
    domains = listOf("youtube.com", "youtu.be", "googlevideo.com", "ytimg.com"),
    programs = listOf("YouTube.exe", "YouTubeMusic.exe")
  ),
  PcEntry(
    name = "Genshin Impact",
    enabled = true,
    blocked = true,
    domainsCount = 6,
    programsCount = 4,
    domains = listOf("genshin.hoyoverse.com", "hoyoverse.com", "hoyolab.com", "mihoyo.com"),
    programs = listOf("GenshinImpact.exe", "YuanShen.exe", "launcher.exe", "HYP.exe")
  ),
  PcEntry(
    name = "Telegram",
    enabled = true,
    blocked = true,
    domainsCount = 10,
    programsCount = 3,
    ipsCount = 8,
    domains = listOf("telegram.org", "web.telegram.org", "t.me", "telegra.ph"),
    programs = listOf("Telegram.exe", "Unigram.exe", "AyuGram.exe")
  ),
  PcEntry(
    name = "VPN и прокси (антиобход)",
    enabled = true,
    blocked = true,
    domainsCount = 28,
    programsCount = 21,
    domains = listOf("nordvpn.com", "protonvpn.com", "windscribe.com", "psiphon.ca", "1.1.1.1"),
    programs = listOf("NordVPN.exe", "ProtonVPN.exe", "Windscribe.exe", " WireGuard.exe", "openvpn.exe")
  )
)

/**
 * Клиент управления компьютером ребёнка (Windows Hosts Blocker v5).
 * Работает одновременно по двум каналам:
 * 1) Прямой P2P TCP-туннель (через Интернет и домашнюю сеть по коду привязки, например 101-701).
 * 2) Локальная веб-панель Hosts Blocker по домашнему Wi-Fi (http://<IP>:8765 с авторизацией по паролю и CSRF).
 */
object PcBlockerClient {
  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  private val scope = CoroutineScope(Dispatchers.IO.limitedParallelism(4) + SupervisorJob())
  private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

  private val httpClient: OkHttpClient by lazy {
    DirectP2pSocketEngine.newSharedOkHttpBuilder()
      .connectTimeout(4, TimeUnit.SECONDS)
      .readTimeout(5, TimeUnit.SECONDS)
      .writeTimeout(4, TimeUnit.SECONDS)
      .build()
  }

  @Volatile
  private var sessionCookie: String? = null

  @Volatile
  private var csrfToken: String = ""

  @Volatile
  private var pcPassword: String = ""

  // ==== Изоляция ПК ====
  // На публичном брокере много компьютеров с кодом по умолчанию 101-701. Без фильтра
  // телефон принимал PC_STATE/PC_SCREEN/кадры от ЧУЖИХ ПК: список правил «прыгал»,
  // могли показываться чужие экраны. Храним код + уникальный pc_id и принимаем только их.
  @Volatile
  private var configuredCode: String = "101-701"

  @Volatile
  private var configuredPcId: String = ""

  @Volatile
  private var codeExplicitlySet: Boolean = false

  @Volatile
  private var pcIdentityLoaded: Boolean = false

  // Пользователь стёр LAN IP -> подключаемся строго по P2P, без поиска локального ПК.
  @Volatile
  private var forceP2pOnlyMode: Boolean = false

  @Volatile
  private var lanLoginInFlight: Boolean = false

  @Volatile
  private var lanScanRunning: Boolean = false

  @Volatile
  private var lastLanScanMs: Long = 0L

  @Volatile
  private var optimisticChatTrayEnabled: Boolean? = null

  @Volatile
  private var optimisticChatTrayExpiryMs: Long = 0L

  private val ingestedPcChatIds = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

  private fun pcPrefs() = DirectP2pSocketEngine.appContext
    ?.getSharedPreferences("kidsguard_pc_client", android.content.Context.MODE_PRIVATE)

  /**
   * Wi-Fi сеть телефона. LAN-запросы к ПК нельзя пускать через мобильный интернет:
   * если активна сотовая сеть, OkHttp по умолчанию уйдёт в неё и не найдёт 192.168.x.x.
   */
  private fun wifiNetwork(): android.net.Network? {
    val ctx = DirectP2pSocketEngine.appContext ?: return null
    val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
      as? android.net.ConnectivityManager ?: return null
    return cm.allNetworks.firstOrNull { n ->
      cm.getNetworkCapabilities(n)
        ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
    }
  }

  private fun lanHttpClient(): okhttp3.OkHttpClient {
    val net = wifiNetwork() ?: return httpClient
    return httpClient.newBuilder().socketFactory(net.socketFactory).build()
  }

  private fun wifiIpv4(): String? {
    val ctx = DirectP2pSocketEngine.appContext ?: return null
    val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
      as? android.net.ConnectivityManager ?: return null
    val net = wifiNetwork() ?: return null
    val lp = cm.getLinkProperties(net) ?: return null
    return lp.linkAddresses
      .map { it.address }
      .filterIsInstance<java.net.Inet4Address>()
      .firstOrNull { !it.isLoopbackAddress }
      ?.hostAddress
  }

  private fun loadPersistedPcIdentity() {
    if (pcIdentityLoaded) return
    val p = pcPrefs() ?: return
    pcIdentityLoaded = true
    val savedCode = p.getString("pc_code", "").orEmpty().trim()
    if (savedCode.isNotBlank()) {
      configuredCode = savedCode
      codeExplicitlySet = true
    }
    val savedId = p.getString("pc_id", "").orEmpty().trim()
    if (savedId.isNotBlank()) configuredPcId = savedId
    val savedPwd = p.getString("pc_password", "").orEmpty()
    if (savedPwd.isNotBlank()) pcPassword = savedPwd
    forceP2pOnlyMode = p.getBoolean("pc_force_p2p_only", false)
    _state.value = _state.value.copy(pairingCode = configuredCode)
  }

  private fun persistPcIdentity() {
    val editor = pcPrefs()?.edit() ?: return
    editor.putString("pc_code", configuredCode)
    editor.putString("pc_id", configuredPcId)
    editor.putBoolean("pc_force_p2p_only", forceP2pOnlyMode)
    editor.apply()
  }

  private fun normalizePcCode(code: String): String =
    code.replace("-", "").replace(" ", "").trim().uppercase()

  fun getActivePairingCode(): String {
    loadPersistedPcIdentity()
    return configuredCode.trim().ifBlank { "101-701" }
  }

  /**
   * Строгая изоляция комнат ПК: принимаем пакет ТОЛЬКО если его код совпадает с нашей комнатой
   * (по умолчанию строго 101-701). Никогда не перехватываем случайные чужие комнаты (например 101-702)
   * с публичного брокера при первой установке!
   */
  internal fun matchesConfiguredPc(code: String, pcId: String): Boolean {
    loadPersistedPcIdentity()
    val incomingClean = normalizePcCode(code)
    val expectedClean = normalizePcCode(configuredCode.ifBlank { "101-701" })
    if (incomingClean.isBlank() || incomingClean != expectedClean) {
      return false
    }
    val incomingPc = pcId.trim()
    val expectedPc = configuredPcId.trim()
    if (expectedPc.isNotBlank() && incomingPc.isNotBlank() && !incomingPc.equals(expectedPc, ignoreCase = true)) {
      return false
    }
    return true
  }

  private fun learnPcIdentity(code: String, pcId: String) {
    var changed = false
    // НИКОГДА не перезаписываем configuredCode из случайного входящего пакета с публичного брокера!
    if (code.isNotBlank() && normalizePcCode(code) != normalizePcCode(configuredCode)) {
      return
    }
    if (pcId.isNotBlank() && configuredPcId.isBlank()) {
      // Фиксируем pc_id только при первой привязке; чужие ПК с тем же дефолтным кодом 101-701 не перехватывают сессию!
      configuredPcId = pcId.trim()
      codeExplicitlySet = true
      changed = true
    }
    if (changed) persistPcIdentity()
  }

  private val _state = MutableStateFlow(PcConnectionState())
  val state: StateFlow<PcConnectionState> = _state.asStateFlow()

  // Честный онлайн ПК: агент публикует PC_STATE каждые ~4 с, кадры потока идут чаще.
  // Если 15 с не было ни одного пакета — ПК реально оффлайн (раньше флаг isOnline
  // оставался true навсегда после первого пакета).
  @Volatile
  private var lastPcContactMs: Long = 0L

  private fun markPcContact() {
    lastPcContactMs = System.currentTimeMillis()
  }

  // Пока идёт переключение на другой ПК, не даём старому/новому пакету писать
  // историю в Room: иначе в SQL снова смешаются пользователи двух компьютеров.
  @Volatile
  private var pcActivityResetAtMs: Long = 0L

  // Pro.96: Запоминаем, с какого топика (v34 или v33) реально отвечает ПК, чтобы отправлять
  // команды строго в ОДИН топик и не дублировать /api/toggle на ПК v5.4–v5.8.
  @Volatile
  private var observedPcTopicRoot: String = ""

  // Очередь команд + Optimistic Lock с подтверждением по PC_STATE:
  // как только ПК вернул ожидаемое состояние — повтор немедленно отменяется!
  internal data class PendingEntryMutation(
    val key: String,
    val entryNameLower: String,
    val action: String,
    val data: JSONObject,
    val expectedEnabled: Boolean? = null,
    val expectedLimit: PcEntryLimit? = null,
    val expectDeleted: Boolean = false,
    val singleChannelOnly: Boolean = false,
    val maxRetries: Int = 3,
    val retryDelayMs: Long = 6_000L,
    val createdAtMs: Long = System.currentTimeMillis()
  )

  private val pendingMutations = ConcurrentHashMap<String, PendingEntryMutation>()
  private val optimisticEntries = ConcurrentHashMap<String, PcEntry>()
  private val optimisticDeleted = ConcurrentHashMap<String, Long>()
  private val optimisticExpiryMs = ConcurrentHashMap<String, Long>()
  private const val OPTIMISTIC_HOLD_MS = 10_000L

  internal fun resolveSinglePcCmdTopic(
    code: String,
    observedTopicRoot: String = this.observedPcTopicRoot,
    pcScriptVersion: String = _state.value.pcScriptVersion
  ): String {
    val cleanCode = code.trim().ifBlank { "101-701" }
    val root = when {
      observedTopicRoot == DirectP2pSocketEngine.TOPIC_ROOT -> DirectP2pSocketEngine.TOPIC_ROOT
      observedTopicRoot == DirectP2pSocketEngine.TOPIC_ROOT_LEGACY_PC -> DirectP2pSocketEngine.TOPIC_ROOT_LEGACY_PC
      else -> {
        val minor = pcScriptVersion.trim().substringAfter(".", "").takeWhile { it.isDigit() }.toIntOrNull()
        if (minor != null && minor >= 5) DirectP2pSocketEngine.TOPIC_ROOT else DirectP2pSocketEngine.TOPIC_ROOT_LEGACY_PC
      }
    }
    return "$root/pc_cmd/$cleanCode"
  }

  internal fun shouldAllowMutatingPcCommand(
    configuredPcId: String,
    codeExplicitlySet: Boolean,
    isOnline: Boolean,
    lastSyncMs: Long
  ): Boolean {
    return configuredPcId.isNotBlank() || codeExplicitlySet || isOnline || lastSyncMs > 0L
  }

  /**
   * Нормализует ввод времени («9:00», «9.5», «09 00», «9:05») в строгий формат «ЧЧ:ММ».
   * Пустая строка -> «». Невалидное время -> null.
   */
  fun normalizePcTimeHm(raw: String): String? {
    val clean = raw.trim()
    if (clean.isBlank()) return ""
    val normalizedSep = clean.replace('.', ':').replace(' ', ':').replace('-', ':')
    val parts = normalizedSep.split(':').filter { it.isNotBlank() }
    if (parts.size != 2) return null
    val h = parts[0].toIntOrNull() ?: return null
    val m = parts[1].toIntOrNull() ?: return null
    if (h !in 0..23 || m !in 0..59) return null
    return String.format(Locale.US, "%02d:%02d", h, m)
  }

  /** Вычисляет окно «ЧЧ:ММ» -> «ЧЧ:ММ» на +hours часов от текущего момента (с учётом перехода через 00:00). */
  fun computeQuickAllowWindow(hours: Int, nowCal: Calendar = Calendar.getInstance()): Pair<String, String> {
    val safeHours = hours.coerceIn(1, 23)
    val startCal = (nowCal.clone() as Calendar)
    val endCal = (nowCal.clone() as Calendar).apply { add(Calendar.HOUR_OF_DAY, safeHours) }
    val fromHm = String.format(Locale.US, "%02d:%02d", startCal.get(Calendar.HOUR_OF_DAY), startCal.get(Calendar.MINUTE))
    val toHm = String.format(Locale.US, "%02d:%02d", endCal.get(Calendar.HOUR_OF_DAY), endCal.get(Calendar.MINUTE))
    return fromHm to toHm
  }

  internal fun isMutationConfirmedByEntry(
    expectedEnabled: Boolean?,
    expectedLimit: PcEntryLimit?,
    expectDeleted: Boolean,
    parsedEntry: PcEntry?
  ): Boolean {
    if (expectDeleted) return parsedEntry == null
    if (parsedEntry == null) return false
    if (expectedEnabled != null && parsedEntry.enabled != expectedEnabled) return false
    if (expectedLimit != null) {
      val lim = parsedEntry.limit
      if (lim.daily != expectedLimit.daily) return false
      if (lim.total != expectedLimit.total) return false
      if (lim.from.trim() != expectedLimit.from.trim()) return false
      if (lim.to.trim() != expectedLimit.to.trim()) return false
      if (lim.closeTab != expectedLimit.closeTab) return false
    }
    return true
  }

  private fun currentPendingEntryNames(): Set<String> =
    pendingMutations.values.map { it.entryNameLower }.filter { it.isNotBlank() }.toSet()

  private fun clearAllPendingMutationsOnAuthError() {
    pendingMutations.clear()
    optimisticEntries.clear()
    optimisticExpiryMs.clear()
    optimisticDeleted.clear()
  }

  internal fun reconcilePendingMutationsWithEntries(parsedEntries: List<PcEntry>, authError: String = "") {
    if (authError.isNotBlank()) {
      clearAllPendingMutationsOnAuthError()
      return
    }
    val byName = parsedEntries.associateBy { it.name.trim().lowercase() }
    val confirmedEntries = mutableSetOf<String>()
    for ((key, mut) in pendingMutations.entries.toList()) {
      val parsed = byName[mut.entryNameLower]
      if (isMutationConfirmedByEntry(mut.expectedEnabled, mut.expectedLimit, mut.expectDeleted, parsed)) {
        pendingMutations.remove(key)
        confirmedEntries.add(mut.entryNameLower)
      }
    }
    for (entryLower in confirmedEntries) {
      val stillHasPending = pendingMutations.values.any { it.entryNameLower == entryLower }
      if (!stillHasPending) {
        optimisticEntries.remove(entryLower)
        optimisticExpiryMs.remove(entryLower)
        optimisticDeleted.remove(entryLower)
      }
    }
  }

  private fun setOptimisticEntry(entry: PcEntry) {
    val key = entry.name.trim().lowercase()
    optimisticEntries[key] = entry
    optimisticExpiryMs[key] = System.currentTimeMillis() + OPTIMISTIC_HOLD_MS
  }

  private fun markOptimisticDeleted(name: String) {
    val key = name.trim().lowercase()
    optimisticDeleted[key] = System.currentTimeMillis() + OPTIMISTIC_HOLD_MS
    optimisticEntries.remove(key)
  }

  /**
   * Pro.96: Строго одноканальная отправка для команд изменения правил:
   * если активен LAN HTTP и он успешно выполнил команду — НЕ шлём дубль по P2P.
   * Если LAN недоступен — шлём через P2P (для /api/toggle строго в 1 сокет и 1 топик).
   */
  private fun dispatchCommand(
    action: String,
    data: JSONObject,
    singleChannelOnly: Boolean = (action == "/api/toggle"),
    preferSingleChannelP2p: Boolean = true,
    cmdId: String = ""
  ) {
    loadPersistedPcIdentity()
    if (_state.value.isLanHttpAuthenticated) {
      scope.launch(Dispatchers.IO) {
        val lanOk = postLanAction(action, data)
        if (!lanOk) {
          sendP2pCommand(action, data, singleChannelOnly = singleChannelOnly || preferSingleChannelP2p, cmdId = cmdId)
        }
      }
    } else {
      sendP2pCommand(action, data, singleChannelOnly = singleChannelOnly || preferSingleChannelP2p, cmdId = cmdId)
    }
  }

  private fun sendCommandWithRetry(
    action: String,
    data: JSONObject,
    expectedEnabled: Boolean? = null,
    expectedLimit: PcEntryLimit? = null,
    expectDeleted: Boolean = false
  ) {
    val entryName = data.optString("name", "").trim()
    val entryLower = entryName.lowercase()
    val key = "$action:$entryLower"
    val isToggle = action == "/api/toggle"
    val maxRetries = if (isToggle) 2 else 3
    val retryDelayMs = 4_500L
    val nowMs = System.currentTimeMillis()
    val stableCmdId = "${action.removePrefix("/api/")}_${entryLower.take(24)}_$nowMs"
    val mutation = PendingEntryMutation(
      key = key,
      entryNameLower = entryLower,
      action = action,
      data = data,
      expectedEnabled = expectedEnabled,
      expectedLimit = expectedLimit,
      expectDeleted = expectDeleted,
      singleChannelOnly = isToggle,
      maxRetries = maxRetries,
      retryDelayMs = retryDelayMs,
      createdAtMs = nowMs
    )
    pendingMutations[key] = mutation
    _state.value = _state.value.copy(pendingEntryNames = currentPendingEntryNames())
    // Первая попытка идёт строго по подтверждённому ПК-брокеру (VPS / EMQX / HiveMQ, никогда не в Mosquitto).
    dispatchCommand(action, data, singleChannelOnly = isToggle, preferSingleChannelP2p = true, cmdId = stableCmdId)
    scope.launch {
      var attempts = 0
      while (isActive) {
        delay(retryDelayMs)
        val activeMut = pendingMutations[key]
        if (activeMut == null || activeMut.createdAtMs != mutation.createdAtMs) return@launch
        val currentEntry = _state.value.entries.firstOrNull { it.name.trim().lowercase() == entryLower }
        if (optimisticExpiryMs[entryLower]?.let { System.currentTimeMillis() >= it } != false &&
          isMutationConfirmedByEntry(expectedEnabled, expectedLimit, expectDeleted, currentEntry)
        ) {
          pendingMutations.remove(key)
          _state.value = _state.value.copy(pendingEntryNames = currentPendingEntryNames())
          return@launch
        }
        attempts++
        if (attempts > maxRetries) {
          pendingMutations.remove(key)
          _state.value = _state.value.copy(pendingEntryNames = currentPendingEntryNames())
          return@launch
        }
        // Если подтверждения не было — на повторе рассылаем по всем ПК-совместимым брокерам (EMQX + HiveMQ + VPS)
        // с тем же cmd_id (ПК v5.9 дедуплицирует по cmd_id, а старый ПК v5.4–5.8 получит команду, если первый брокер отвалился).
        dispatchCommand(
          action = action,
          data = data,
          singleChannelOnly = false,
          preferSingleChannelP2p = false,
          cmdId = stableCmdId
        )
      }
    }
  }

  /** Быстрое сохранение пароля панели ПК (например, из диалога при auth_error) без сброса IP/кода. */
  fun updatePcPasswordOnly(password: String) {
    val clean = password.trim()
    if (clean.isBlank()) return
    loadPersistedPcIdentity()
    pcPassword = clean
    pcPrefs()?.edit()?.putString("pc_password", clean)?.apply()
    _state.value = _state.value.copy(
      authErrorMessage = null,
      statusMessage = "🔑 Пароль панели ПК сохранён — повторите действие"
    )
    val cur = _state.value
    if (cur.lanIp.isNotBlank() && !forceP2pOnlyMode) {
      connectLanWithPassword(cur.lanIp, cur.port, clean, configuredCode)
    } else {
      requestSync()
    }
  }

  fun dismissAuthError() {
    _state.value = _state.value.copy(authErrorMessage = null)
  }

  /**
   * Полный сброс всего, что относится к конкретному ПК: пользователи Windows,
   * история, правила, кадр, запись, скриншот. Вызывается при смене pairing code/pc_id,
   * чтобы данные старого компьютера не попадали в UI нового.
   */
  private fun clearPcScopedState(reason: String, deleteRoomHistory: Boolean = true) {
    // Сначала полностью гасим поток старого ПК: иначе уже открытый MJPEG/P2P
    // продолжит присылать кадры второго компьютера и «залипнет» на экране.
    streamEpoch.incrementAndGet()
    performStop()
    _liveFrame.value = null
    _streamStatus.value = PcStreamStatus()
    val cur = _state.value
    _state.value = cur.copy(
      isOnline = false,
      isLanHttpAuthenticated = false,
      transportLabel = "🔄 Переключение на другой ПК…",
      pcScriptVersion = "",
      pcName = "Windows ПК ребёнка",
      lanIp = "",
      port = 8765,
      computerTodaySec = 0,
      computerTotalSec = 0,
      fullLock = PcFullLockState(),
      entries = emptyList(),
      activeWindows = emptyList(),
      activeConsoleUser = "",
      backgroundOnlyAgentUser = "",
      windowsUsers = emptyList(),
      activityDate = "",
      activityByUser = emptyList(),
      activityByDate = emptyMap(),
      hourlyUsageMinutes = List(24) { 0 },
      offlineHistory = emptyList(),
      screenBase64 = "",
      screenUser = "",
      screenTimestampMs = 0L,
      screenReceivedAtMs = 0L,
      lastSyncMs = 0L,
      pcRecordingActive = false,
      pcRecordingPath = "",
      pcRecordingSeconds = 0,
      pcRecordingFrames = 0,
      lastScreenshotPath = "",
      lastScreenshotAtMs = 0L,
      selfUpdate = PcSelfUpdateStatus(),
      statusMessage = reason
    )
    sessionCookie = null
    csrfToken = ""
    lastPcContactMs = 0L
    lastStatePktTsMs = 0L
    pcClockOffsetMs = 0L
    lastLanFrameReceivedMs = 0L
    lastP2pScreenFallbackReqMs = 0L
    syncedPcActivityHashes.clear()
    lastPcActivitySyncMs = 0L
    pcActivityResetAtMs = System.currentTimeMillis() + 3_000L
    if (!deleteRoomHistory) return
    scope.launch {
      try {
        val ctx = DirectP2pSocketEngine.appContext ?: return@launch
        val dao = KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
        val cfg = dao.getFamilyConfigOnce()
        val childId = cfg?.currentActiveChildId?.takeIf { it > 0L }
          ?: cfg?.thisDeviceChildId?.takeIf { it > 0L }
          ?: dao.getAllChildrenOnce().firstOrNull()?.id
          ?: 0L
        if (childId > 0L) {
          dao.deletePcActivityLogsForChild(childId)
        }
      } catch (_: Exception) {
      }
    }
  }

  init {
    scope.launch {
      var offlinePingSent = false
      while (isActive) {
        delay(3_000L)
        val last = lastPcContactMs
        if (last <= 0L) continue
        val now = System.currentTimeMillis()
        val silentMs = now - last
        if (silentMs <= 25_000L) {
          // Пакет пришёл — сбрасываем флаг проверочного пинга.
          offlinePingSent = false
          continue
        }
        val cur = _state.value
        if (!cur.isOnline) continue
        if (!offlinePingSent) {
          // ПК молчит дольше 25 с: шлём контрольный запрос (/api/sync) и ждём
          // ещё один цикл, прежде чем честно показать «Оффлайн». Это гасит
          // мигание при микро-задержках стрима/скриншота.
          offlinePingSent = true
          try {
            requestSync()
          } catch (_: Exception) {}
        } else if (silentMs > 30_000L) {
          _state.value = cur.copy(
            isOnline = false,
            transportLabel = "🔴 ПК оффлайн • нет пакетов ${silentMs / 1000} с"
          )
        }
      }
    }
  }

  fun setPairingCode(code: String) {
    loadPersistedPcIdentity()
    val clean = code.trim().ifBlank { "101-701" }
    val codeChanged = normalizePcCode(clean) != normalizePcCode(configuredCode)
    // Смена кода = другой компьютер. Чистим всех пользователей/историю/правила
    // старого ПК, иначе они остаются в списке и SQL-истории нового.
    if (codeChanged || configuredPcId.isNotBlank() || _state.value.windowsUsers.isNotEmpty()) {
      clearPcScopedState("Переключение на ПК с кодом $clean")
    }
    configuredCode = clean
    // Пользователь явно указал код — заново опознаём ПК по этому коду и подписываемся строго на его комнату.
    configuredPcId = ""
    codeExplicitlySet = true
    _state.value = _state.value.copy(pairingCode = clean)
    persistPcIdentity()
    DirectP2pSocketEngine.resubscribePcRoomTopics(clean)
    requestSync()
  }

  /**
   * Сбросить запомненный pc_id. Нужно, если ПК переустановили/сменили конфиг и его id
   * изменился: приложение заново опознает компьютер по коду.
   */
  fun savedStreamQuality(): PcStreamQuality {
    loadPersistedPcIdentity()
    return try {
      val name = pcPrefs()?.getString("pc_stream_quality", null)
      if (name.isNullOrBlank()) PcStreamQuality.BALANCED else PcStreamQuality.valueOf(name)
    } catch (_: Exception) {
      PcStreamQuality.BALANCED
    }
  }

  fun saveStreamQuality(quality: PcStreamQuality) {
    try {
      pcPrefs()?.edit()?.putString("pc_stream_quality", quality.name)?.apply()
    } catch (_: Exception) {
    }
  }

  fun resetPcIdentity() {
    loadPersistedPcIdentity()
    clearPcScopedState("Привязка к ПК сброшена — ищу компьютер заново по коду")
    configuredPcId = ""
    codeExplicitlySet = false
    persistPcIdentity()
    _state.value = _state.value.copy(
      pairingCode = configuredCode,
      statusMessage = "Привязка к ПК сброшена — ищу компьютер заново по коду"
    )
    requestSync()
  }

  /**
   * Строгий приоритет отображения канала связи для ПК:
   * 1) ☁️ VPS (если подключён VPS-релей)
   * 2) 🟢 LAN (если подключён прямой Wi-Fi LAN к ПК)
   * 3) 🌐 P2P Воркеры (резервный облачный мост)
   */
  fun computePcTransportLabel(
    pcName: String = _state.value.pcName,
    lanAuth: Boolean = _state.value.isLanHttpAuthenticated,
    lanIp: String = _state.value.lanIp,
    port: Int = _state.value.port
  ): String {
    val vpsActive = DirectP2pSocketEngine.isVpsRelayConnected()
    val vpsHostLabel = DirectP2pSocketEngine.getVpsRelayHostLabel()
    val cleanName = pcName.ifBlank { "Windows ПК" }
    return when {
      vpsActive && lanAuth && lanIp.isNotBlank() ->
        "☁️ Канал ПК: VPS ($vpsHostLabel) + 🟢 LAN ($lanIp:$port)"
      vpsActive ->
        "☁️ Канал ПК: VPS ($vpsHostLabel • Код $configuredCode)"
      lanAuth && lanIp.isNotBlank() ->
        "🟢 Канал ПК: LAN ($lanIp:$port)"
      else ->
        "🌐 Канал ПК: P2P Воркеры ($cleanName • Код $configuredCode)"
    }
  }

  private fun computePcStreamTransportLabel(): String {
    return if (DirectP2pSocketEngine.isVpsRelayConnected()) {
      "☁️ VPS (${DirectP2pSocketEngine.getVpsRelayHostLabel()}) • живой поток"
    } else {
      "🌐 P2P Воркеры • живой поток"
    }
  }

  fun onUdpBeaconReceived(pcName: String, ip: String, port: Int, pairingCode: String, pcId: String = "") {
    if (forceP2pOnlyMode) return
    loadPersistedPcIdentity()
    val beaconCode = pairingCode.trim()
    val beaconId = pcId.trim()
    // Чужой ПК (другой код или другой pc_id) не должен перебивать выбранный.
    // Раньше любой маяк в LAN мог «переключить» приложение на соседний компьютер.
    if (codeExplicitlySet && beaconCode.isNotBlank() &&
      normalizePcCode(beaconCode) != normalizePcCode(configuredCode)
    ) {
      return
    }
    if (configuredPcId.isNotBlank() && beaconId.isNotBlank() && beaconId != configuredPcId) {
      return
    }
    val switching = (beaconCode.isNotBlank() &&
      normalizePcCode(beaconCode) != normalizePcCode(configuredCode)) ||
      (beaconId.isNotBlank() && configuredPcId.isNotBlank() && beaconId != configuredPcId)
    if (switching) {
      clearPcScopedState("Переключение на ПК ${pcName.ifBlank { "Windows" }}")
    }
    markPcContact()
    // Маяк приходит по локальной сети от реального ПК — он главнее случайно
    // «пойманного» чужого состояния из интернета. Переключаемся на этот ПК.
    if (beaconCode.isNotBlank()) configuredCode = beaconCode
    if (beaconId.isNotBlank()) configuredPcId = beaconId
    codeExplicitlySet = true
    persistPcIdentity()
    val cur = _state.value
    val updatedIp = if (ip.isNotBlank() && ip != "127.0.0.1") ip else cur.lanIp
    val resolvedPort = if (port in 1024..65535) port else cur.port
    _state.value = cur.copy(
      pcName = pcName.ifBlank { cur.pcName },
      lanIp = updatedIp,
      port = resolvedPort,
      pairingCode = configuredCode,
      isOnline = true,
      transportLabel = computePcTransportLabel(
        pcName = pcName.ifBlank { cur.pcName },
        lanAuth = cur.isLanHttpAuthenticated,
        lanIp = updatedIp,
        port = resolvedPort
      )
    )
  }

  private fun extractPcPacketTimestampMs(msg: JSONObject): Long {
    val raw = msg.optDouble("ts", msg.optDouble("timestamp", 0.0))
    if (raw <= 0.0) return 0L
    return if (raw < 10_000_000_000.0) (raw * 1000.0).toLong() else raw.toLong()
  }

  @Volatile
  private var lastStatePktTsMs: Long = 0L

  @Volatile
  private var pcClockOffsetMs: Long = 0L

  @Volatile
  private var lastLanFrameReceivedMs: Long = 0L

  @Volatile
  private var lastP2pScreenFallbackReqMs: Long = 0L

  @Volatile
  internal var lastConfirmedPcBrokerLabel: String = ""

  @Volatile
  private var lastBrokerReconnectSyncMs: Long = 0L

  /**
   * v3.3.37 Pro 1: Как только рабочий ПК-совместимый WAN-брокер (EMQX / HiveMQ / VPS) подключился
   * на телефоне родителя, немедленно перезапрашиваем /api/sync и (если открыт экран ПК) поток экрана.
   */
  fun onWanBrokerConnected(brokerLabel: String) {
    if (DirectP2pSocketEngine.currentRole == "CHILD") return
    val now = System.currentTimeMillis()
    if (now - lastBrokerReconnectSyncMs < 1_500L) return
    lastBrokerReconnectSyncMs = now
    scope.launch(Dispatchers.IO) {
      delay(350L)
      loadPersistedPcIdentity()
      sendP2pCommand("/api/sync", JSONObject())
      if (streamRequested) {
        sendP2pCommand("/api/stream_start", streamParamsJson(streamFps, streamQuality).apply {
          put("duration", 25)
        })
        sendP2pCommand("/api/screen", JSONObject())
      }
    }
  }

  /**
   * Pro.97: Проверяет свежесть пакета PC_SCREEN с учётом расхождения часов Windows ↔ Android.
   * Отсекает старые retained-скриншоты выключенного ПК, но не выкидывает свежие кадры
   * работающего ПК при рассинхронизации часов или 20-секундном интервале mtime в v5.8.
   */
  internal fun isPcPacketFresh(
    pktTsMs: Long,
    nowMs: Long,
    clockOffsetMs: Long,
    pcRecentlyContacted: Boolean,
    maxAgeMs: Long = 120_000L
  ): Boolean {
    if (pktTsMs <= 0L) return pcRecentlyContacted
    val adjustedAgeMs = kotlin.math.abs((nowMs + clockOffsetMs) - pktTsMs)
    if (adjustedAgeMs <= maxAgeMs) return true
    if (pcRecentlyContacted && kotlin.math.abs(nowMs - pktTsMs) <= 180_000L) return true
    return false
  }

  /**
   * v3.3.37 Pro 2: Жёсткий фильтр кадров PC_SCREEN.
   * Никогда не показывает многодневный старый скриншот другой неактивной учётки Windows
   * (например DONMAX_ с console=false), если в активном сеансе агента нет.
   */
  internal fun shouldAcceptPcScreenFrame(
    pktTsMs: Long,
    nowMs: Long,
    clockOffsetMs: Long,
    pcRecentlyContacted: Boolean,
    hasActiveConsoleAgent: Boolean,
    maxAgeMs: Long = 180_000L
  ): Boolean {
    if (!hasActiveConsoleAgent) return false
    return isPcPacketFresh(
      pktTsMs = pktTsMs,
      nowMs = nowMs,
      clockOffsetMs = clockOffsetMs,
      pcRecentlyContacted = pcRecentlyContacted,
      maxAgeMs = maxAgeMs
    )
  }

  /**
   * Pro.97: Подавляем P2P-запрос потока ТОЛЬКО если по домашнему Wi-Fi реально приходят
   * свежие MJPEG-кадры (<5 с назад). Зависшая попытка подключения к недоступному 192.168.x.x
   * после выхода на 4G больше не блокирует запуск P2P-потока.
   */
  internal fun shouldSuppressP2pStreamForLan(
    isLanAuth: Boolean,
    lanJobActive: Boolean,
    lastLanFrameMs: Long,
    nowMs: Long
  ): Boolean {
    return isLanAuth && lanJobActive && lastLanFrameMs > 0L && (nowMs - lastLanFrameMs) < 5_000L
  }

  fun ingestP2pStateJson(msg: JSONObject, topic: String = "", sourceBrokerLabel: String = "") {
    // Телефону ребёнка пакеты о ПК не нужны: не тратим его батарею и не пишем чужую историю.
    if (DirectP2pSocketEngine.currentRole == "CHILD") return
    loadPersistedPcIdentity()
    val msgCode = msg.optString("pairing_code", "").trim()
    val msgPcId = msg.optString("pc_id", "").trim()
    if (!matchesConfiguredPc(msgCode, msgPcId)) return
    if (topic.startsWith(DirectP2pSocketEngine.TOPIC_ROOT)) {
      observedPcTopicRoot = DirectP2pSocketEngine.TOPIC_ROOT
    } else if (topic.startsWith(DirectP2pSocketEngine.TOPIC_ROOT_LEGACY_PC)) {
      observedPcTopicRoot = DirectP2pSocketEngine.TOPIC_ROOT_LEGACY_PC
    }
    val pktTs = extractPcPacketTimestampMs(msg)
    val now = System.currentTimeMillis()
    val advancingHeartbeat = pktTs > 0L && lastStatePktTsMs > 0L && pktTs > lastStatePktTsMs
    val directFresh = pktTs > 0L && kotlin.math.abs(now - pktTs) <= 35_000L
    val calibratedFresh = pktTs > 0L && pcClockOffsetMs != 0L &&
      kotlin.math.abs((now + pcClockOffsetMs) - pktTs) <= 35_000L
    val isLiveNow = directFresh || calibratedFresh || advancingHeartbeat
    if (pktTs > 0L) {
      if (advancingHeartbeat || directFresh) {
        val rawSkew = pktTs - now
        if (kotlin.math.abs(rawSkew) <= 24L * 3600_000L) {
          pcClockOffsetMs = rawSkew
        }
      }
      if (pktTs > lastStatePktTsMs) {
        lastStatePktTsMs = pktTs
      }
    }
    if (isLiveNow) {
      markPcContact()
      if (sourceBrokerLabel.isNotBlank() && DirectP2pSocketEngine.isPcCompatibleBrokerLabel(sourceBrokerLabel)) {
        lastConfirmedPcBrokerLabel = sourceBrokerLabel
      }
    }
    learnPcIdentity(msgCode, msgPcId)
    try {
      val parsed = parseStateJson(
        msg = msg,
        current = _state.value.copy(pairingCode = configuredCode),
        transport = if (!isLiveNow && !_state.value.isLanHttpAuthenticated) {
          "🔴 ПК выключен (оффлайн • Код $configuredCode)"
        } else {
          computePcTransportLabel(
            pcName = msg.optString("pc_name", _state.value.pcName),
            lanAuth = _state.value.isLanHttpAuthenticated,
            lanIp = _state.value.lanIp,
            port = _state.value.port
          )
        },
        markContact = isLiveNow
      )
      val finalState = if (!isLiveNow && !_state.value.isLanHttpAuthenticated) {
        parsed.copy(
          isOnline = false,
          screenBase64 = "",
          screenTimestampMs = 0L,
          statusMessage = "ПК сейчас выключен (показаны сохранённые правила и история)"
        )
      } else {
        parsed
      }
      val statusErr = msg.optString("auth_error", "").trim()
      val nextAuthErr = resolveAuthErrorMessage(statusErr, _state.value.authErrorMessage)
      _state.value = if (statusErr.isNotBlank()) {
        clearAllPendingMutationsOnAuthError()
        finalState.copy(
          authErrorMessage = nextAuthErr,
          pendingEntryNames = emptySet(),
          statusMessage = statusErr
        )
      } else {
        finalState.copy(authErrorMessage = nextAuthErr)
      }
    } catch (_: Exception) {}
  }

  internal fun resolveAuthErrorMessage(incomingAuthError: String, currentAuthError: String?): String? {
    val clean = incomingAuthError.trim()
    // v3.3.37 Pro 4: НЕ закрываем диалог ввода пароля ПК очередным heartbeat-пакетом PC_STATE каждые 4 с!
    // Окно закрывается только когда родитель нажал «Сохранить» или «Закрыть».
    return if (clean.isNotBlank()) clean else currentAuthError
  }

  fun ingestP2pScreenJson(msg: JSONObject, sourceBrokerLabel: String = "") {
    if (DirectP2pSocketEngine.currentRole == "CHILD") return
    loadPersistedPcIdentity()
    val msgCode = msg.optString("pairing_code", "").trim()
    val msgPcId = msg.optString("pc_id", "").trim()
    if (!matchesConfiguredPc(msgCode, msgPcId)) return
    val pktTs = extractPcPacketTimestampMs(msg)
    val now = System.currentTimeMillis()
    val pcRecentlyContacted = lastPcContactMs > 0L && (now - lastPcContactMs) <= 45_000L
    val hasActiveConsoleAgent = _state.value.backgroundOnlyAgentUser.isBlank()
    val acceptFrame = shouldAcceptPcScreenFrame(
      pktTsMs = pktTs,
      nowMs = now,
      clockOffsetMs = pcClockOffsetMs,
      pcRecentlyContacted = pcRecentlyContacted,
      hasActiveConsoleAgent = hasActiveConsoleAgent,
      maxAgeMs = 180_000L
    )
    val b64 = msg.optString("screen_b64", "")
    if (!acceptFrame) {
      return
    }
    markPcContact()
    if (sourceBrokerLabel.isNotBlank() && DirectP2pSocketEngine.isPcCompatibleBrokerLabel(sourceBrokerLabel)) {
      lastConfirmedPcBrokerLabel = sourceBrokerLabel
    }
    learnPcIdentity(msgCode, msgPcId)
    val frameUser = msg.optString("screen_user", "").trim().ifBlank { _state.value.activeConsoleUser }
    if (b64.isNotBlank()) {
      _state.value = _state.value.copy(
        pairingCode = configuredCode,
        screenBase64 = b64,
        screenUser = frameUser,
        screenTimestampMs = if (pktTs > 0L) pktTs else now,
        screenReceivedAtMs = now,
        isOnline = true,
        transportLabel = computePcTransportLabel(),
        statusMessage = if (frameUser.isNotBlank()) {
          "Живой кадр монитора ПК ($frameUser) получен"
        } else {
          "Живой кадр монитора ПК получен"
        }
      )
    }
  }

  @Volatile
  private var pcChatClearedAtMs: Long = 0L

  private fun loadPcChatClearedAt(): Long {
    if (pcChatClearedAtMs > 0L) return pcChatClearedAtMs
    val saved = try {
      pcPrefs()?.getLong("pc_chat_cleared_at", 0L) ?: 0L
    } catch (_: Exception) { 0L }
    if (saved > pcChatClearedAtMs) pcChatClearedAtMs = saved
    return pcChatClearedAtMs
  }

  private fun savePcChatClearedAt(ts: Long) {
    if (ts <= pcChatClearedAtMs) return
    pcChatClearedAtMs = ts
    try {
      pcPrefs()?.edit()?.putLong("pc_chat_cleared_at", ts)?.apply()
    } catch (_: Exception) {}
  }

  /** Мгновенное входящее сообщение или событие очистки из чата на Windows ПК (PC_CHAT / PC_CHAT_CLEAR). */
  fun ingestP2pChatJson(msg: JSONObject) {
    if (DirectP2pSocketEngine.currentRole == "CHILD") return
    loadPersistedPcIdentity()
    val msgCode = msg.optString("pairing_code", "").trim()
    val msgPcId = msg.optString("pc_id", "").trim()
    if (!matchesConfiguredPc(msgCode, msgPcId)) return
    markPcContact()
    learnPcIdentity(msgCode, msgPcId)
    val pktType = msg.optString("type", "").trim().uppercase()
    if (pktType == "PC_CHAT_CLEAR") {
      val clrTs = msg.optLong("cleared_at", msg.optLong("clearedAt", msg.optLong("ts", System.currentTimeMillis())))
        .takeIf { it > 0L } ?: System.currentTimeMillis()
      savePcChatClearedAt(clrTs)
      val remaining = _state.value.chatMessages.filter { it.timestampMs > clrTs }
      _state.value = _state.value.copy(
        isOnline = true,
        chatMessages = remaining
      )
      clearMirroredPcChatInFamilyRoom()
      return
    }
    val cmObj = msg.optJSONObject("message") ?: return
    val item = parsePcChatMessageObj(cmObj) ?: return
    val clearedCutoff = loadPcChatClearedAt()
    if (clearedCutoff > 0L && item.timestampMs <= clearedCutoff) return
    val merged = mergePcChatLists(_state.value.chatMessages, listOf(item), clearedAtMs = clearedCutoff)
    val trayVal = if (msg.has("chat_tray_enabled") && System.currentTimeMillis() >= optimisticChatTrayExpiryMs) {
      msg.optBoolean("chat_tray_enabled", _state.value.chatTrayEnabled)
    } else {
      _state.value.chatTrayEnabled
    }
    _state.value = _state.value.copy(
      isOnline = true,
      chatTrayEnabled = trayVal,
      chatMessages = merged
    )
    if (item.sender.equals("PC", ignoreCase = true)) {
      persistIncomingPcChatToFamilyRoom(listOf(item))
    }
  }

  private fun parsePcChatMessageObj(o: JSONObject?): PcChatMessage? {
    if (o == null) return null
    val txt = o.optString("text", "").trim()
    if (txt.isBlank()) return null
    val ts = o.optLong("ts", System.currentTimeMillis()).takeIf { it > 0L } ?: System.currentTimeMillis()
    val sender = o.optString("sender", "PARENT").uppercase()
    val user = o.optString("user", if (sender == "PARENT") "Родитель" else "ПК").trim()
    val id = o.optString("id", "").trim().ifBlank { "${sender.lowercase()}_${ts}_${txt.hashCode()}" }
    return PcChatMessage(id = id, sender = sender, user = user, text = txt, timestampMs = ts)
  }

  internal fun mergePcChatLists(
    existing: List<PcChatMessage>,
    incoming: List<PcChatMessage>,
    clearedAtMs: Long = 0L,
    incomingAuthoritativeEmpty: Boolean = false
  ): List<PcChatMessage> {
    if (incomingAuthoritativeEmpty && incoming.isEmpty()) {
      return existing.filter { clearedAtMs > 0L && it.timestampMs > clearedAtMs }
    }
    val byId = LinkedHashMap<String, PcChatMessage>()
    for (m in existing) {
      if (clearedAtMs <= 0L || m.timestampMs > clearedAtMs) {
        byId[m.id] = m
      }
    }
    for (m in incoming) {
      if (clearedAtMs <= 0L || m.timestampMs > clearedAtMs) {
        byId[m.id] = m
      }
    }
    return byId.values.sortedBy { it.timestampMs }.takeLast(80)
  }

  private fun clearMirroredPcChatInFamilyRoom() {
    val ctx = DirectP2pSocketEngine.appContext ?: return
    scope.launch {
      try {
        val dao = KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
        dao.deletePcChatMessagesForChild(0L)
      } catch (_: Exception) {}
    }
  }

  private fun persistIncomingPcChatToFamilyRoom(items: List<PcChatMessage>) {
    val ctx = DirectP2pSocketEngine.appContext ?: return
    val prefs = pcPrefs()
    val persistedSet = prefs?.getStringSet("ingested_pc_chat_ids", emptySet())?.toMutableSet() ?: mutableSetOf()
    val newlyAdded = mutableListOf<PcChatMessage>()
    for (item in items) {
      if (!item.sender.equals("PC", ignoreCase = true)) continue
      if (item.id in ingestedPcChatIds || item.id in persistedSet) continue
      ingestedPcChatIds.add(item.id)
      persistedSet.add(item.id)
      newlyAdded.add(item)
    }
    if (newlyAdded.isEmpty()) return
    try {
      val trimmedSet = if (persistedSet.size > 160) {
        persistedSet.toList().takeLast(120).toSet()
      } else persistedSet
      prefs?.edit()?.putStringSet("ingested_pc_chat_ids", trimmedSet)?.apply()
    } catch (_: Exception) {}

    scope.launch {
      try {
        val dao = KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
        val cfg = dao.getFamilyConfigOnce()
        val children = dao.getAllChildrenOnce()
        val childId = when {
          cfg != null && cfg.currentActiveChildId > 0L -> cfg.currentActiveChildId
          children.isNotEmpty() -> children.first().id
          else -> 1L
        }
        for (item in newlyAdded) {
          val winUser = item.user.ifBlank { "Компьютер" }
          com.example.data.repository.ParentalControlRepository.ingestIncomingChatIfNew(
            context = ctx,
            dao = dao,
            incomingMsg = com.example.data.model.ChatMessageEntity(
              id = 0,
              childId = childId,
              senderRole = "CHILD",
              senderName = "💻 ПК • $winUser",
              text = item.text,
              timestamp = item.timestampMs,
              isRead = false,
              isAttentionSignal = false
            )
          )
        }
      } catch (_: Exception) {}
    }
  }

  // ==================== ЖИВОЙ ПОТОК ЭКРАНА ПК ====================
  // Два пути доставки кадров:
  //  1) MJPEG по домашнему Wi-Fi: GET /api/stream (multipart/x-mixed-replace) — плавно, дёшево;
  //  2) кадры PC_STREAM_FRAME через P2P-мост по Интернету (4G/5G/другая сеть).
  // Поток включается ТОЛЬКО когда экран ПК реально открыт на телефоне и приложение на переднем
  // плане, и выключается сразу при уходе с экрана — это главное условие экономии батареи.

  private val _liveFrame = MutableStateFlow<PcLiveFrame?>(null)
  val liveFrame: StateFlow<PcLiveFrame?> = _liveFrame.asStateFlow()

  private val _streamStatus = MutableStateFlow(PcStreamStatus())
  val streamStatus: StateFlow<PcStreamStatus> = _streamStatus.asStateFlow()

  @Volatile
  private var streamRequested = false

  @Volatile
  private var streamFps = 4

  @Volatile
  private var streamQuality = PcStreamQuality.BALANCED

  private var streamLeaseJob: Job? = null
  private var streamMjpegJob: Job? = null
  private var streamCall: Call? = null

  private val decodeBusy = AtomicBoolean(false)
  private val frameCounter = AtomicInteger(0)
  private val streamEpoch = AtomicInteger(0)
  private val frameTimes = ArrayDeque<Long>()
  private val frameLock = Any()

  @Volatile
  private var lastAcceptedFrameTs = 0L
  private var lastFrameArrivalMs = 0L

  /**
   * Кадры ПК нумеруются по часам ПК. Если часы ПК прыгнули назад (синхронизация времени),
   * старый lastAcceptedFrameTs блокировал бы все новые кадры навсегда. Поэтому при
   * длительной паузе (5 с) начинаем отсчёт заново.
   */
  private fun acceptFrameTimestamp(ts: Long): Boolean {
    val now = System.currentTimeMillis()
    if (ts <= lastAcceptedFrameTs) {
      if (now - lastFrameArrivalMs < 2_500L) return false
      lastAcceptedFrameTs = 0L
    }
    lastAcceptedFrameTs = ts
    lastFrameArrivalMs = now
    return true
  }

  fun isScreenStreamActive(): Boolean = streamRequested

  /** Включает живой поток экрана ПК (продлевает «аренду» на ПК и открывает MJPEG по Wi-Fi). */
  fun startScreenStream(fps: Int = 4, quality: PcStreamQuality = PcStreamQuality.BALANCED) {
    // Экран ПК смотрит только родитель — телефону ребёнка это не нужно.
    if (DirectP2pSocketEngine.currentRole == "CHILD") return
    loadPersistedPcIdentity()
    val cleanFps = fps.coerceIn(1, 10)
    if (streamRequested && streamFps == cleanFps && streamQuality == quality) {
      if (streamMjpegJob?.isActive != true) startLanMjpegIfPossible()
      val now = System.currentTimeMillis()
      if (lastFrameArrivalMs == 0L || (now - lastFrameArrivalMs) > 4_000L) {
        sendP2pCommand("/api/stream_start", streamParamsJson(cleanFps, quality).apply {
          put("duration", 25)
        })
        sendP2pCommand("/api/screen", JSONObject())
      }
      return
    }
    performStop()
    streamEpoch.incrementAndGet()
    streamRequested = true
    streamFps = cleanFps
    streamQuality = quality
    frameCounter.set(0)
    lastAcceptedFrameTs = 0L
    lastFrameArrivalMs = 0L
    synchronized(frameLock) { frameTimes.clear() }
    _streamStatus.value = PcStreamStatus(
      isActive = true,
      transport = "Подключение к экрану ПК...",
      frames = 0,
      quality = quality
    )
    // Для MJPEG по Wi-Fi параметры кадра задаём отдельным LAN-запросом (сам поток
    // продлевает аренду уже на стороне ПК).
    if (_state.value.isLanHttpAuthenticated) {
      scope.launch {
        postLanAction("/api/stream_start", streamParamsJson(cleanFps, quality))
      }
    }
    streamLeaseJob = scope.launch {
      var firstTick = true
      while (isActive && streamRequested) {
        // Если есть LAN-сессия, даём ей короткие 0.8 с только на самом первом тике.
        if (firstTick && _state.value.isLanHttpAuthenticated) delay(800L)
        firstTick = false
        val now = System.currentTimeMillis()
        val lanStreamRunning = shouldSuppressP2pStreamForLan(
          isLanAuth = _state.value.isLanHttpAuthenticated,
          lanJobActive = streamMjpegJob?.isActive == true,
          lastLanFrameMs = lastLanFrameReceivedMs,
          nowMs = now
        )
        if (!lanStreamRunning) {
          sendP2pCommand("/api/stream_start", streamParamsJson(cleanFps, quality).apply {
            put("duration", 25)
          })
          // Страховка: если живые кадры потока не приходят >5 с (например, старый ПК или фильтр брокера),
          // дополнительно запрашиваем одиночный снимок /api/screen каждые 6 с.
          val noRecentStreamFrames = lastFrameArrivalMs == 0L || (now - lastFrameArrivalMs) > 5_000L
          if (noRecentStreamFrames && (now - lastP2pScreenFallbackReqMs) >= 6_000L) {
            lastP2pScreenFallbackReqMs = now
            sendP2pCommand("/api/screen", JSONObject())
          }
        }
        delay(6_000L)
      }
    }
    startLanMjpegIfPossible()
  }

  private fun streamParamsJson(fps: Int, quality: PcStreamQuality): JSONObject = JSONObject().apply {
    put("fps", fps)
    put("w", quality.width)
    put("h", quality.height)
    put("quality", quality.jpegQuality)
    put("binary", false) // надёжные JSON-пакеты PC_STREAM_FRAME (с полем b64) через /pc_stream
    put("duration", 25)
  }

  /**
   * Выключает поток. Остановка отложена на 0.7 с: при переходе между экранами
   * (дашборд ↔ экран ПК) onDispose старого экрана срабатывает после старта нового,
   * и мгновенная остановка гасила бы только что включённый поток.
   */
  fun stopScreenStream() {
    val epoch = streamEpoch.incrementAndGet()
    scope.launch {
      delay(700L)
      if (streamEpoch.get() != epoch) return@launch
      performStop()
    }
  }

  private fun performStop() {
    val wasActive = streamRequested
    streamRequested = false
    lastAcceptedFrameTs = 0L
    lastFrameArrivalMs = 0L
    streamLeaseJob?.cancel()
    streamLeaseJob = null
    streamMjpegJob?.cancel()
    streamMjpegJob = null
    try {
      streamCall?.cancel()
    } catch (_: Exception) {
    }
    streamCall = null
    // Не оставляем последний кадр на экране: при смене ПК он принадлежал другому
    // компьютеру и вводил в заблуждение.
    _liveFrame.value = null
    if (wasActive) {
      scope.launch { sendP2pCommand("/api/stream_stop", JSONObject()) }
    }
    _streamStatus.value = _streamStatus.value.copy(
      isActive = false,
      transport = "",
      fps = 0f,
      error = null
    )
  }

  private fun startLanMjpegIfPossible() {
    val st = _state.value
    if (!streamRequested || !st.isLanHttpAuthenticated || st.lanIp.isBlank()) return
    streamMjpegJob?.cancel()
    streamMjpegJob = scope.launch(Dispatchers.IO) {
      val ip = st.lanIp
      val port = st.port
      val cookie = sessionCookie ?: return@launch
      val client = lanHttpClient().newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
      val call = client.newCall(
        Request.Builder()
          .url("http://$ip:$port/api/stream")
          .header("Cookie", cookie)
          .build()
      )
      streamCall = call
      try {
        call.execute().use { resp ->
          val ctype = resp.header("Content-Type").orEmpty()
          if (!resp.isSuccessful || !ctype.contains("multipart", ignoreCase = true)) {
            _streamStatus.value = _streamStatus.value.copy(
              error = "MJPEG недоступен (HTTP ${resp.code}) — работаем через P2P"
            )
            return@use
          }
          _streamStatus.value = _streamStatus.value.copy(
            transport = "🟢 Wi-Fi LAN • живой MJPEG",
            error = null
          )
          val source = resp.body?.source() ?: return@use
          readMjpegStream(source)
        }
      } catch (e: Exception) {
        // Pro 28: Если поток закрыт намеренно (performStop -> streamRequested == false),
        // НЕ сбрасываем авторизованную LAN HTTP-сессию!
        if (!streamRequested || e is kotlinx.coroutines.CancellationException) {
          return@launch
        }
        // Вышли из домашнего Wi-Fi на 4G/другую сеть — мгновенно сбрасываем зависший LAN-флаг
        // и сразу отправляем P2P-запрос потока без ожидания следующего цикла аренды!
        lastLanFrameReceivedMs = 0L
        if (_state.value.isLanHttpAuthenticated) {
          sessionCookie = null
          _state.value = _state.value.copy(
            isLanHttpAuthenticated = false,
            transportLabel = computePcTransportLabel(lanAuth = false)
          )
        }
        if (streamRequested) {
          _streamStatus.value = _streamStatus.value.copy(
            transport = computePcStreamTransportLabel(),
            error = "Wi-Fi LAN недоступен — переключено на P2P через Интернет"
          )
          sendP2pCommand("/api/stream_start", streamParamsJson(streamFps, streamQuality).apply {
            put("duration", 25)
          })
          sendP2pCommand("/api/screen", JSONObject())
        }
      } finally {
        if (streamCall === call) streamCall = null
      }
    }
  }

  /** Разбор multipart/x-mixed-replace: у каждого кадра есть Content-Length, читаем ровно его. */
  private suspend fun readMjpegStream(source: BufferedSource) {
    var contentLength = -1
    while (currentCoroutineContext().isActive && streamRequested) {
      val line = try {
        source.readUtf8Line()
      } catch (_: Exception) {
        null
      } ?: break
      when {
        line.startsWith("--") -> contentLength = -1
        line.startsWith("Content-Length:", ignoreCase = true) ->
          contentLength = line.substringAfter(':').trim().toIntOrNull() ?: -1
        line.isBlank() && contentLength in 1..5_000_000 -> {
          val bytes = try {
            source.readByteArray(contentLength.toLong())
          } catch (_: Exception) {
            break
          }
          lastLanFrameReceivedMs = System.currentTimeMillis()
          publishFrameBytes(bytes, "🟢 Wi-Fi LAN • живой MJPEG")
          contentLength = -1
        }
      }
    }
  }

  /**
   * Бинарный кадр P2P: 4 байта seq + 8 байт timestamp (big-endian) + JPEG.
   * Без Base64 — меньше трафика и нет парсинга килобайтных JSON-строк на каждый кадр.
   * Топик: .../pc_stream_bin/<код>/<pc_id> — по нему отсекаем кадры чужих ПК.
   */
  fun ingestP2pStreamFrameBinary(topic: String, bytes: ByteArray, offset: Int, length: Int) {
    if (DirectP2pSocketEngine.currentRole == "CHILD") return
    if (!streamRequested || length <= 12) return
    loadPersistedPcIdentity()
    val parts = topic.split("/")
    val topicPcId = parts.lastOrNull().orEmpty().trim()
    val topicCode = if (parts.size >= 2) parts[parts.size - 2].trim() else ""
    if (!matchesConfiguredPc(topicCode, topicPcId)) return
    markPcContact()
    learnPcIdentity(topicCode, topicPcId)
    try {
      val buf = ByteBuffer.wrap(bytes, offset, length).order(ByteOrder.BIG_ENDIAN)
      buf.getInt() // seq
      val ts = buf.getLong()
      if (!acceptFrameTimestamp(ts)) return
      val jpeg = ByteArray(buf.remaining())
      buf.get(jpeg)
      publishFrameBytes(jpeg, computePcStreamTransportLabel())
    } catch (_: Exception) {
    }
  }

  /** Приём кадра живого потока, пришедшего через P2P-мост (Интернет). */
  fun ingestP2pStreamFrame(msg: JSONObject) {
    if (DirectP2pSocketEngine.currentRole == "CHILD") return
    if (!streamRequested) return
    loadPersistedPcIdentity()
    val msgCode = msg.optString("pairing_code", "").trim()
    val msgPcId = msg.optString("pc_id", "").trim()
    if (!matchesConfiguredPc(msgCode, msgPcId)) return
    markPcContact()
    learnPcIdentity(msgCode, msgPcId)
    val b64 = msg.optString("b64", "")
    if (b64.isBlank()) return
    val ts = msg.optLong("ts", System.currentTimeMillis())
    if (!acceptFrameTimestamp(ts)) return
    scope.launch(Dispatchers.Default) {
      try {
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        publishFrameBytes(bytes, computePcStreamTransportLabel())
      } catch (_: Exception) {
      }
    }
  }

  private fun publishFrameBytes(bytes: ByteArray, transport: String) {
    if (bytes.isEmpty() || !streamRequested) return
    if (!decodeBusy.compareAndSet(false, true)) return
    scope.launch(Dispatchers.Default) {
      try {
        val opts = BitmapFactory.Options().apply {
          inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@launch
        if (!streamRequested) {
          try { bmp.recycle() } catch (_: Exception) {}
          return@launch
        }
        val now = System.currentTimeMillis()
        _liveFrame.value = PcLiveFrame(bitmap = bmp, timestampMs = now)
        updateStreamStats(now, transport)
      } catch (_: Exception) {
      } finally {
        decodeBusy.set(false)
      }
    }
  }

  private fun updateStreamStats(now: Long, transport: String) {
    frameCounter.incrementAndGet()
    var fps = 0f
    synchronized(frameLock) {
      frameTimes.addLast(now)
      while (frameTimes.size > 12) frameTimes.removeFirst()
      if (frameTimes.size >= 2) {
        val span = (frameTimes.last() - frameTimes.first()).coerceAtLeast(1L)
        fps = (frameTimes.size - 1) * 1000f / span.toFloat()
      }
    }
    _streamStatus.value = _streamStatus.value.copy(
      isActive = true,
      transport = transport,
      fps = (fps * 10f).toInt() / 10f,
      frames = frameCounter.get(),
      lastFrameMs = now,
      error = null
    )
  }

  /**
   * Подключение к Hosts Blocker:
   * - Через Интернет (4G/LTE/разные сети) по коду привязки P2P (если IP пустой или ПК в другой сети).
   * - Напрямую по домашнему Wi-Fi (`http://<ip>:<port>`) при нахождении в одной сети.
   */
  fun connectLanWithPassword(ip: String, port: Int, password: String, pairingCode: String = "") {
    val cleanIp = ip.trim()
    val cleanPort = if (port in 1024..65535) port else 8765
    loadPersistedPcIdentity()
    // Если поле пароля пустое (частый случай после перезапуска) — используем сохранённый,
    // а не отправляем пустую строку, из-за которой вход «терялся».
    val effectivePassword = password.ifBlank { pcPassword }
    if (effectivePassword.isNotBlank()) {
      pcPassword = effectivePassword
      pcPrefs()?.edit()?.putString("pc_password", effectivePassword)?.apply()
    }
    val newCode = pairingCode.trim().ifBlank { configuredCode.ifBlank { "101-701" } }
    val codeChanged = normalizePcCode(newCode) != normalizePcCode(configuredCode)

    // Если пользователь стер IP или сменил код P2P — ПОЛНОСТЬЮ отвязываемся от старого LAN ПК!
    if (cleanIp.isBlank() || codeChanged) {
      clearPcScopedState("Переключение на ПК (Код $newCode)")
    }
    forceP2pOnlyMode = cleanIp.isBlank()
    configuredCode = newCode
    configuredPcId = ""
    codeExplicitlySet = true
    persistPcIdentity()
    _state.value = _state.value.copy(
      pairingCode = configuredCode,
      lanIp = cleanIp,
      isLanHttpAuthenticated = false
    )

    lanLoginInFlight = true
    scope.launch {
      if (cleanIp.isBlank()) {
        lanLoginInFlight = false
        sessionCookie = null
        csrfToken = ""
        _state.value = _state.value.copy(
          lanIp = "",
          isLanHttpAuthenticated = false,
          transportLabel = computePcTransportLabel(lanAuth = false, lanIp = ""),
          statusMessage = "Подключение по коду $configuredCode (${computePcTransportLabel(lanAuth = false, lanIp = "")})..."
        )
        requestSync()
        requestPcScreenshot()
        return@launch
      }
      try {
        val loginBody = JSONObject().apply {
          put("password", effectivePassword)
        }.toString().toRequestBody(jsonMediaType)

        val loginReq = Request.Builder()
          .url("http://$cleanIp:$cleanPort/api/login")
          .post(loginBody)
          .build()

        lanHttpClient().newCall(loginReq).execute().use { resp ->
          val bodyStr = resp.body?.string().orEmpty()
          val json = if (bodyStr.startsWith("{")) JSONObject(bodyStr) else JSONObject()
          if (resp.isSuccessful && json.optBoolean("ok", false)) {
            val setCookie = resp.header("Set-Cookie").orEmpty()
            val cookiePart = setCookie.substringBefore(";").trim()
            if (cookiePart.startsWith("hb_session=")) {
              sessionCookie = cookiePart
            } else if (json.optString("session").isNotBlank()) {
              sessionCookie = "hb_session=${json.optString("session")}"
            }
            val csrf = json.optString("csrf", "")
            if (csrf.isNotBlank()) {
              csrfToken = csrf
            }
            _state.value = _state.value.copy(
              lanIp = cleanIp,
              port = cleanPort,
              isOnline = true,
              isLanHttpAuthenticated = true,
              transportLabel = computePcTransportLabel(lanAuth = true, lanIp = cleanIp, port = cleanPort),
              statusMessage = "Успешный вход в Hosts Blocker (${computePcTransportLabel(lanAuth = true, lanIp = cleanIp, port = cleanPort)})!"
            )
            fetchLanStateNow(cleanIp, cleanPort)
          } else {
            val err = json.optString("error", "Неверный пароль или панель выключена (HTTP ${resp.code})")
            _state.value = _state.value.copy(
              lanIp = cleanIp,
              port = cleanPort,
              statusMessage = err
            )
          }
        }
      } catch (e: Exception) {
        _state.value = _state.value.copy(
          lanIp = cleanIp,
          port = cleanPort,
          transportLabel = computePcTransportLabel(lanAuth = false, lanIp = cleanIp, port = cleanPort),
          statusMessage = "Вне домашнего Wi-Fi ($cleanIp недоступен) — работаем через ${computePcTransportLabel(lanAuth = false, lanIp = cleanIp, port = cleanPort)}"
        )
        requestSync()
      } finally {
        lanLoginInFlight = false
      }
    }
  }

  fun hasSavedPassword(): Boolean {
    loadPersistedPcIdentity()
    return pcPassword.isNotBlank()
  }

  /** Автовход по сохранённому паролю, когда появился LAN-IP (маяк/состояние). */
  fun ensureSavedLanLogin() {
    if (forceP2pOnlyMode) return
    loadPersistedPcIdentity()
    val st = _state.value
    if (lanLoginInFlight || st.isLanHttpAuthenticated || pcPassword.isBlank() || st.lanIp.isBlank()) return
    connectLanWithPassword(st.lanIp, st.port, "", "")
  }

  /**
   * Если UDP-маяк не дошёл (Android часто фильтрует broadcast), ищем ПК по Wi-Fi подсети:
   * опрашиваем /api/ping на 8765 и сверяем pairing_code/pc_id. Только по действию
   * пользователя (открытие экрана ПК), не в фоне — чтобы не сажать батарею.
   */
  fun discoverLanPc(force: Boolean = false) {
    if (forceP2pOnlyMode) return
    if (DirectP2pSocketEngine.currentRole == "CHILD") return
    loadPersistedPcIdentity()
    val now = System.currentTimeMillis()
    if (lanScanRunning || (!force && now - lastLanScanMs < 30_000L)) return
    val wifiIp = wifiIpv4() ?: return
    val prefix = wifiIp.substringBeforeLast('.', "")
    if (prefix.isBlank()) return
    val net = wifiNetwork() ?: return
    lanScanRunning = true
    lastLanScanMs = now
    scope.launch(Dispatchers.IO) {
      try {
        val client = httpClient.newBuilder()
          .socketFactory(net.socketFactory)
          .connectTimeout(400, TimeUnit.MILLISECONDS)
          .readTimeout(400, TimeUnit.MILLISECONDS)
          .build()
        var hitIp: String? = null
        var hitJson: JSONObject? = null
        for (batch in (1..254).chunked(32)) {
          if (hitIp != null) break
          val results = batch.map { host ->
            async {
              try {
                val req = Request.Builder().url("http://$prefix.$host:8765/api/ping").build()
                client.newCall(req).execute().use { resp ->
                  if (!resp.isSuccessful) return@use null
                  val body = resp.body?.string().orEmpty()
                  if (!body.startsWith("{")) return@use null
                  val json = JSONObject(body)
                  if (!json.optBoolean("ok", false)) return@use null
                  val code = json.optString("pairing_code", "")
                  val id = json.optString("pc_id", "")
                  val codeOk = configuredCode.isBlank() ||
                    normalizePcCode(code) == normalizePcCode(configuredCode)
                  // ПК старых версий может не отдавать pc_id в /api/ping — тогда
                  // доверяем совпадению кода, иначе поиск не находил такой ПК.
                  val idOk = id.isBlank() || configuredPcId.isBlank() || id == configuredPcId
                  if (codeOk && idOk) Pair("$prefix.$host", json) else null
                }
              } catch (_: Exception) {
                null
              }
            }
          }.awaitAll()
          val found = results.filterNotNull().firstOrNull()
          if (found != null) {
            hitIp = found.first
            hitJson = found.second
          }
        }
        val ip = hitIp ?: return@launch
        val json = hitJson ?: return@launch
        val code = json.optString("pairing_code", configuredCode)
        val id = json.optString("pc_id", "")
        if (code.isNotBlank()) configuredCode = code
        if (id.isNotBlank()) configuredPcId = id
        codeExplicitlySet = true
        persistPcIdentity()
        _state.value = _state.value.copy(
          lanIp = ip,
          port = json.optInt("port", 8765).coerceIn(1024, 65535),
          pcName = json.optString("pc_name", _state.value.pcName),
          isOnline = true,
          pairingCode = configuredCode
        )
        ensureSavedLanLogin()
      } finally {
        lanScanRunning = false
      }
    }
  }

  private suspend fun fetchLanStateNow(ip: String = _state.value.lanIp, port: Int = _state.value.port): Boolean =
    withContext(Dispatchers.IO) {
      val cookie = sessionCookie ?: return@withContext false
      if (ip.isBlank()) return@withContext false
      try {
        val req = Request.Builder()
          .url("http://$ip:$port/api/state")
          .header("Cookie", cookie)
          .get()
          .build()
        lanHttpClient().newCall(req).execute().use { resp ->
          if (resp.code == 401) {
            sessionCookie = null
            _state.value = _state.value.copy(isLanHttpAuthenticated = false)
            return@withContext false
          }
          if (resp.isSuccessful) {
            val bodyStr = resp.body?.string().orEmpty()
            if (bodyStr.startsWith("{")) {
              val msg = JSONObject(bodyStr)
              val csrf = msg.optString("csrf", "")
              if (csrf.isNotBlank()) csrfToken = csrf
              _state.value = parseStateJson(
                msg = msg,
                current = _state.value,
                transport = "🟢 Прямое подключение Wi-Fi LAN ($ip:$port)"
              )
              return@withContext true
            }
          }
        }
      } catch (_: Exception) {
        // При обрыве/таймауте домашнего IP (переход на 4G/другой Wi-Fi) сразу выходим из LAN-режима.
        lastLanFrameReceivedMs = 0L
        if (_state.value.isLanHttpAuthenticated) {
          sessionCookie = null
          _state.value = _state.value.copy(
            isLanHttpAuthenticated = false,
            transportLabel = computePcTransportLabel(lanAuth = false)
          )
        }
      }
      false
    }

  private suspend fun postLanAction(path: String, payload: JSONObject): Boolean = withContext(Dispatchers.IO) {
    val cur = _state.value
    val cookie = sessionCookie ?: return@withContext false
    if (cur.lanIp.isBlank() || !cur.isLanHttpAuthenticated) return@withContext false
    try {
      val req = Request.Builder()
        .url("http://${cur.lanIp}:${cur.port}$path")
        .header("Cookie", cookie)
        .header("X-CSRF", csrfToken)
        .post(payload.toString().toRequestBody(jsonMediaType))
        .build()
      lanHttpClient().newCall(req).execute().use { resp ->
        if (resp.isSuccessful) {
          val bodyStr = resp.body?.string().orEmpty()
          if (bodyStr.startsWith("{")) {
            val j = JSONObject(bodyStr)
            if (j.optBoolean("ok", false)) {
              if (path == "/api/screen" && j.optString("screen_b64").isNotBlank()) {
                _state.value = _state.value.copy(
                  screenBase64 = j.optString("screen_b64"),
                  screenTimestampMs = j.optLong("ts", System.currentTimeMillis()),
                  screenReceivedAtMs = System.currentTimeMillis(),
                  statusMessage = "Скриншот экрана ПК получен по Wi-Fi"
                )
              } else {
                fetchLanStateNow(cur.lanIp, cur.port)
              }
              return@withContext true
            } else {
              val err = j.optString("error")
              if (err.isNotBlank()) {
                _state.value = _state.value.copy(statusMessage = err)
              }
            }
          }
        }
      }
    } catch (_: Exception) {}
    false
  }

  private fun sendP2pCommand(
    action: String,
    data: JSONObject,
    singleChannelOnly: Boolean = false,
    cmdId: String = ""
  ) {
    // Просмотр (синхронизация/снимок/поток) должен работать сразу, даже пока ПК ещё
    // не опознан. Изменение правил разрешаем также если уже был живой контакт с ПК (совместимо с v5.4 без pc_id).
    val isReadOnly = action == "/api/sync" || action == "/api/screen" ||
      action == "/api/screenshot_hd" || action == "/api/record_start" ||
      action == "/api/record_stop" || action == "/api/stream_start" || action == "/api/stream_stop" ||
      action == "/api/chat/send" || action == "/api/chat/config" || action == "/api/chat/clear"
    val curState = _state.value
    if (!isReadOnly && !shouldAllowMutatingPcCommand(configuredPcId, codeExplicitlySet, curState.isOnline, curState.lastSyncMs)) {
      _state.value = curState.copy(
        statusMessage = "Укажите код P2P компьютера в «⚙ Настройка подключения к ПК»"
      )
      return
    }
    val code = configuredCode.trim().ifBlank { "101-701" }
    val nowMs = System.currentTimeMillis()
    val effectiveCmdId = cmdId.ifBlank { "${action.removePrefix("/api/")}_$nowMs" }
    val pkt = JSONObject().apply {
      put("type", "PC_CMD")
      put("pairing_code", code)
      put("action", action)
      put("cmd_id", effectiveCmdId)
      if (pcPassword.isNotBlank()) {
        put("password", pcPassword)
      }
      put("data", data)
      put("ts", nowMs)
    }
    if (singleChannelOnly || !isReadOnly) {
      // v3.3.37 Pro 1: Шлём в подтверждённый топик и строго по ПК-совместимому брокеру
      // (VPS / EMQX / HiveMQ — НИКОГДА в test.mosquitto.org!).
      val targetTopic = resolveSinglePcCmdTopic(code)
      if (singleChannelOnly) {
        DirectP2pSocketEngine.publishSingleChannelPacket(
          topic = targetTopic,
          json = pkt,
          retain = false,
          preferredBrokerLabel = lastConfirmedPcBrokerLabel,
          pcCompatibleOnly = true
        )
      } else {
        DirectP2pSocketEngine.publishPcCompatiblePacket(
          topic = targetTopic,
          json = pkt,
          retain = false
        )
      }
      return
    }
    DirectP2pSocketEngine.publishPcCompatiblePacket(
      topic = "${DirectP2pSocketEngine.TOPIC_ROOT}/pc_cmd/$code",
      json = pkt,
      retain = false
    )
    DirectP2pSocketEngine.publishPcCompatiblePacket(
      topic = "${DirectP2pSocketEngine.TOPIC_ROOT_LEGACY_PC}/pc_cmd/$code",
      json = pkt,
      retain = false
    )
  }

  fun requestSync() {
    loadPersistedPcIdentity()
    // После смены кода/пароля гарантируем, что глобальный P2P-сокет подключён,
    // и сразу шлём /api/sync на топик нового pairingCode.
    try {
      DirectP2pSocketEngine.ensureConnectedAndWake()
    } catch (_: Exception) {}
    scope.launch {
      sendP2pCommand("/api/sync", JSONObject())
      if (_state.value.isLanHttpAuthenticated) {
        fetchLanStateNow()
      }
    }
  }

  fun requestPcScreenshot() {
    loadPersistedPcIdentity()
    scope.launch {
      sendP2pCommand("/api/screen", JSONObject())
      if (_state.value.isLanHttpAuthenticated) {
        postLanAction("/api/screen", JSONObject())
      }
    }
  }

  /**
   * Мгновенный скриншот в исходном разрешении монитора: ПК-агент сохраняет PNG
   * на диск (без сжатия в 800×450, как у превью) и возвращает путь в PC_STATE.
   */
  fun requestPcScreenshotHd() {
    loadPersistedPcIdentity()
    _state.value = _state.value.copy(statusMessage = "📸 Запрос HD-скриншота ПК…")
    scope.launch {
      sendP2pCommand("/api/screenshot_hd", JSONObject())
      if (_state.value.isLanHttpAuthenticated) {
        postLanAction("/api/screenshot_hd", JSONObject())
      }
    }
  }

  /** Запись экрана ПК силами самого агента (Full HD MJPEG/AVI, качество 85). */
  fun startPcRecording(fps: Int = 10, quality: Int = 85) {
    loadPersistedPcIdentity()
    _state.value = _state.value.copy(
      pcRecordingActive = true,
      statusMessage = "🔴 ПК пишет экран в HD…"
    )
    val data = JSONObject().apply {
      put("fps", fps.coerceIn(2, 15))
      put("quality", quality.coerceIn(60, 95))
    }
    scope.launch {
      sendP2pCommand("/api/record_start", data)
      if (_state.value.isLanHttpAuthenticated) {
        postLanAction("/api/record_start", data)
      }
    }
  }

  /** Отправка сообщения от Родителя в всплывающее окно чата на ПК (поверх всех окон). */
  fun sendPcChatMessage(
    text: String,
    senderName: String = "Родитель",
    alsoRecordInFamilyChat: Boolean = true
  ) {
    val clean = text.trim()
    if (clean.isBlank()) return
    loadPersistedPcIdentity()
    val now = System.currentTimeMillis()
    val msgId = "parent_${now}_${(1000..9999).random()}"
    val localMsg = PcChatMessage(
      id = msgId,
      sender = "PARENT",
      user = senderName.ifBlank { "Родитель" },
      text = clean,
      timestampMs = now
    )
    _state.value = _state.value.copy(
      chatMessages = mergePcChatLists(_state.value.chatMessages, listOf(localMsg)),
      statusMessage = "💬 Сообщение отправлено на ПК"
    )
    val data = JSONObject().apply {
      put("id", msgId)
      put("text", clean)
      put("sender_name", localMsg.user)
      put("ts", now)
    }
    scope.launch {
      try {
        DirectP2pSocketEngine.ensureConnectedAndWake()
      } catch (_: Exception) {}
      sendP2pCommand("/api/chat/send", data)
      if (_state.value.isLanHttpAuthenticated) {
        postLanAction("/api/chat/send", data)
      }
      if (alsoRecordInFamilyChat) {
        val ctx = DirectP2pSocketEngine.appContext
        if (ctx != null) {
          try {
            val dao = KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
            val cfg = dao.getFamilyConfigOnce()
            val children = dao.getAllChildrenOnce()
            val childId = when {
              cfg != null && cfg.currentActiveChildId > 0L -> cfg.currentActiveChildId
              children.isNotEmpty() -> children.first().id
              else -> 1L
            }
            dao.insertChatMessage(
              com.example.data.model.ChatMessageEntity(
                id = 0,
                childId = childId,
                senderRole = "PARENT",
                senderName = "Родитель → 💻 ПК",
                text = clean,
                timestamp = now,
                isRead = true,
                isAttentionSignal = false
              )
            )
          } catch (_: Exception) {}
        }
      }
    }
  }

  /** Полная синхронная очистка чата с Windows ПК (у родителя и в окне чата на ПК ребёнка). */
  fun clearPcChat(
    alsoClearFamilyRoom: Boolean = true,
    clearedAtMs: Long = System.currentTimeMillis()
  ) {
    loadPersistedPcIdentity()
    val effectiveClearedAt = clearedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
    savePcChatClearedAt(effectiveClearedAt)
    ingestedPcChatIds.clear()
    try {
      pcPrefs()?.edit()?.remove("ingested_pc_chat_ids")?.apply()
    } catch (_: Exception) {}
    _state.value = _state.value.copy(
      chatMessages = emptyList(),
      statusMessage = "🗑️ Чат с ПК очищен у вас и на компьютере"
    )
    val data = JSONObject().apply {
      put("cleared_at", effectiveClearedAt)
    }
    scope.launch {
      try {
        DirectP2pSocketEngine.ensureConnectedAndWake()
      } catch (_: Exception) {}
      sendP2pCommand("/api/chat/clear", data)
      if (_state.value.isLanHttpAuthenticated) {
        postLanAction("/api/chat/clear", data)
      }
      if (alsoClearFamilyRoom) {
        clearMirroredPcChatInFamilyRoom()
      }
    }
  }

  /** Включает или выключает иконку чата в системном трее Windows (по умолчанию ВЫКЛ). */
  fun setPcChatTrayEnabled(enabled: Boolean) {
    loadPersistedPcIdentity()
    optimisticChatTrayEnabled = enabled
    optimisticChatTrayExpiryMs = System.currentTimeMillis() + 8_000L
    _state.value = _state.value.copy(
      chatTrayEnabled = enabled,
      statusMessage = if (enabled) {
        "💬 Иконка чата в трее ПК ВКЛЮЧЕНА (ребёнок может писать сам)"
      } else {
        "🔒 Иконка чата в трее ПК ВЫКЛЮЧЕНА (чат открывается только от родителя)"
      }
    )
    val data = JSONObject().apply {
      put("tray_enabled", enabled)
    }
    scope.launch {
      sendP2pCommand("/api/chat/config", data)
      if (_state.value.isLanHttpAuthenticated) {
        postLanAction("/api/chat/config", data)
      }
    }
  }

  fun stopPcRecording() {
    loadPersistedPcIdentity()
    _state.value = _state.value.copy(
      pcRecordingActive = false,
      statusMessage = "⏹ Останавливаем запись экрана ПК…"
    )
    scope.launch {
      sendP2pCommand("/api/record_stop", JSONObject())
      if (_state.value.isLanHttpAuthenticated) {
        postLanAction("/api/record_stop", JSONObject())
      }
    }
  }

  /** Переключить учётную запись Windows в блоке «Полная блокировка ПК». */
  fun selectFullPcLockAccount(account: String) {
    val clean = account.trim()
    if (clean.isBlank()) return
    val fl = _state.value.fullLock
    _state.value = _state.value.copy(
      fullLock = fl.copy(childAccount = clean),
      statusMessage = "Аккаунт блокировки: $clean"
    )
    saveFullPcLockSchedule(
      childAccount = clean,
      daily = fl.daily,
      total = fl.total,
      from = fl.from,
      to = fl.to
    )
  }

  fun toggleEntry(name: String, enabled: Boolean) {
    val keyLower = name.trim().lowercase()
    val currentEntry = _state.value.entries.firstOrNull { it.name.trim().lowercase() == keyLower }
    val pendingToggle = pendingMutations["/api/toggle:$keyLower"]
    // Pro.96: Не отправляем лишний /api/toggle, если правило уже в нужном состоянии (защита от инверсии на v5.4).
    if (currentEntry != null && currentEntry.enabled == enabled && pendingToggle == null) {
      return
    }
    val updatedEntries = _state.value.entries.map {
      if (it.name.trim().lowercase() == keyLower) {
        val hasLim = it.limit.daily > 0 || it.limit.total > 0 || (it.limit.from.isNotBlank() && it.limit.to.isNotBlank())
        it.copy(
          enabled = enabled,
          blocked = if (!enabled) false else !hasLim || it.blocked
        )
      } else it
    }
    _state.value = _state.value.copy(
      entries = updatedEntries,
      statusMessage = if (enabled) "Правило «$name» включено" else "✅ Блокировка «$name» снята (разрешено полностью)"
    )
    updatedEntries.firstOrNull { it.name.trim().lowercase() == keyLower }?.let { setOptimisticEntry(it) }
    val data = JSONObject().apply {
      put("name", name)
      put("enabled", enabled)
    }
    sendCommandWithRetry(
      action = "/api/toggle",
      data = data,
      expectedEnabled = enabled
    )
  }

  /**
   * Pro.96: Быстрая разблокировка программы/сайта на ПК на N часов (+1 ч, +2 ч, +3 ч).
   * Полностью совместимо с ПК v5.4–v5.8: задаёт окно с текущего ЧЧ:ММ до ЧЧ:ММ+Nч,
   * обнуляет дневной/общий лимит (чтобы потраченные ранее минуты не блокировали доступ),
   * и включает правило только если оно было выключено.
   */
  fun allowEntryForHours(name: String, hours: Int) {
    val safeHours = hours.coerceIn(1, 23)
    val keyLower = name.trim().lowercase()
    val currentEntry = _state.value.entries.firstOrNull { it.name.trim().lowercase() == keyLower }
    val wasEnabled = currentEntry?.enabled ?: true
    val closeTab = currentEntry?.limit?.closeTab ?: true
    val (fromHm, toHm) = computeQuickAllowWindow(safeHours)
    val newLim = PcEntryLimit(daily = 0, total = 0, from = fromHm, to = toHm, closeTab = closeTab)
    val updatedEntries = _state.value.entries.map {
      if (it.name.trim().lowercase() == keyLower) {
        it.copy(
          enabled = true,
          blocked = false,
          limit = newLim,
          text = "разрешено $fromHm–$toHm (+$safeHours ч)"
        )
      } else it
    }
    _state.value = _state.value.copy(
      entries = updatedEntries,
      statusMessage = "✅ «$name» разрешено до $toHm (+$safeHours ч), затем заблокируется автоматически"
    )
    updatedEntries.firstOrNull { it.name.trim().lowercase() == keyLower }?.let { setOptimisticEntry(it) }

    val limitData = JSONObject().apply {
      put("name", name)
      put("daily", 0)
      put("total", 0)
      put("from", fromHm)
      put("to", toHm)
      put("close_tab", closeTab)
    }
    sendCommandWithRetry(
      action = "/api/limit",
      data = limitData,
      expectedLimit = newLim
    )
    if (!wasEnabled) {
      scope.launch {
        delay(350L)
        val toggleData = JSONObject().apply {
          put("name", name)
          put("enabled", true)
        }
        sendCommandWithRetry(
          action = "/api/toggle",
          data = toggleData,
          expectedEnabled = true
        )
      }
    }
  }

  /** Полностью снимает блокировку программы на ПК без ограничений по времени. */
  fun allowEntryCompletely(name: String) {
    toggleEntry(name, enabled = false)
  }

  /** Возвращает постоянную блокировку (очищает временные лимиты и включает правило). */
  fun blockEntryPermanently(name: String) {
    val keyLower = name.trim().lowercase()
    val currentEntry = _state.value.entries.firstOrNull { it.name.trim().lowercase() == keyLower }
    val wasEnabled = currentEntry?.enabled ?: false
    val closeTab = currentEntry?.limit?.closeTab ?: true
    val emptyLim = PcEntryLimit(daily = 0, total = 0, from = "", to = "", closeTab = closeTab)
    val updatedEntries = _state.value.entries.map {
      if (it.name.trim().lowercase() == keyLower) {
        it.copy(enabled = true, blocked = true, limit = emptyLim, text = "")
      } else it
    }
    _state.value = _state.value.copy(
      entries = updatedEntries,
      statusMessage = "🔒 «$name» заблокировано постоянно на ПК"
    )
    updatedEntries.firstOrNull { it.name.trim().lowercase() == keyLower }?.let { setOptimisticEntry(it) }

    val limitData = JSONObject().apply {
      put("name", name)
      put("daily", 0)
      put("total", 0)
      put("from", "")
      put("to", "")
      put("close_tab", closeTab)
    }
    sendCommandWithRetry(
      action = "/api/limit",
      data = limitData,
      expectedLimit = emptyLim
    )
    if (!wasEnabled) {
      scope.launch {
        delay(350L)
        val toggleData = JSONObject().apply {
          put("name", name)
          put("enabled", true)
        }
        sendCommandWithRetry(
          action = "/api/toggle",
          data = toggleData,
          expectedEnabled = true
        )
      }
    }
  }

  fun updateEntryLimit(name: String, daily: Int, total: Int, from: String, to: String, closeTab: Boolean) {
    val normFrom = normalizePcTimeHm(from) ?: from.trim()
    val normTo = normalizePcTimeHm(to) ?: to.trim()
    val safeDaily = daily.coerceAtLeast(0)
    val safeTotal = total.coerceAtLeast(0)
    val newLim = PcEntryLimit(daily = safeDaily, total = safeTotal, from = normFrom, to = normTo, closeTab = closeTab)
    val hasAnyLimit = safeDaily > 0 || safeTotal > 0 || (normFrom.isNotBlank() && normTo.isNotBlank())
    val keyLower = name.trim().lowercase()
    val currentEntry = _state.value.entries.firstOrNull { it.name.trim().lowercase() == keyLower }
    val wasEnabled = currentEntry?.enabled ?: false
    val shouldAutoEnable = hasAnyLimit && !wasEnabled
    val targetEnabled = if (shouldAutoEnable) true else wasEnabled

    val updatedEntries = _state.value.entries.map {
      if (it.name.trim().lowercase() == keyLower) {
        it.copy(
          enabled = targetEnabled,
          blocked = if (!targetEnabled) false else !hasAnyLimit,
          limit = newLim,
          text = buildString {
            val parts = mutableListOf<String>()
            if (safeDaily > 0) parts.add("в день: $safeDaily мин")
            if (safeTotal > 0) parts.add("всего: $safeTotal мин")
            if (normFrom.isNotBlank() && normTo.isNotBlank()) parts.add("разрешено $normFrom–$normTo")
            append(parts.joinToString(" · "))
          }
        )
      } else it
    }
    _state.value = _state.value.copy(
      entries = updatedEntries,
      statusMessage = if (shouldAutoEnable) {
        "✅ Лимиты для «$name» сохранены, правило активировано"
      } else {
        "✅ Лимиты для «$name» сохранены"
      }
    )
    updatedEntries.firstOrNull { it.name.trim().lowercase() == keyLower }?.let { setOptimisticEntry(it) }
    val data = JSONObject().apply {
      put("name", name)
      put("daily", safeDaily)
      put("total", safeTotal)
      put("from", normFrom)
      put("to", normTo)
      put("close_tab", closeTab)
    }
    sendCommandWithRetry(
      action = "/api/limit",
      data = data,
      expectedLimit = newLim
    )
    if (shouldAutoEnable) {
      scope.launch {
        delay(350L)
        val toggleData = JSONObject().apply {
          put("name", name)
          put("enabled", true)
        }
        sendCommandWithRetry(
          action = "/api/toggle",
          data = toggleData,
          expectedEnabled = true
        )
      }
    }
  }

  fun resetEntryCounter(name: String) {
    _state.value = _state.value.copy(statusMessage = "Сброс счётчика времени «$name» отправлен")
    val data = JSONObject().apply {
      put("name", name)
    }
    scope.launch {
      sendP2pCommand("/api/reset", data)
      postLanAction("/api/reset", data)
    }
  }

  fun toggleFullPcLock(lockNow: Boolean, childAccount: String = _state.value.fullLock.childAccount) {
    val cleanAcct = childAccount.trim()
    val curFl = _state.value.fullLock
    _state.value = _state.value.copy(
      fullLock = curFl.copy(
        now = lockNow,
        blocked = lockNow,
        hasAccount = cleanAcct.isNotBlank() || curFl.hasAccount,
        childAccount = cleanAcct.ifBlank { curFl.childAccount },
        text = if (lockNow) "заблокирован вручную" else "без ограничений"
      ),
      statusMessage = if (lockNow) {
        "Команда блокировки ПК (отключение аккаунта и выход из сеанса) отправлена!"
      } else {
        "Блокировка ПК снята, вход в Windows разрешён"
      }
    )
    val data = JSONObject().apply {
      put("now", lockNow)
      if (cleanAcct.isNotBlank()) {
        put("child_account", cleanAcct)
      }
    }
    scope.launch {
      sendP2pCommand("/api/fulllock", data)
      postLanAction("/api/fulllock", data)
    }
  }

  /**
   * v3.3.37 Pro 3: Безопасный 10-секундный перезапуск пользовательского входа Windows для ПК на старой v5.8.
   * Кратковременно отключает сеанс на 10 секунд, затем гарантированно (в finally) снимает блокировку,
   * чтобы пользователь вошёл в Windows заново и сработал автозапуск HKLM\Run агента экрана.
   */
  fun restartWindowsSessionForLegacyAgent(seconds: Int = 10) {
    if (_state.value.sessionRestartCountdownSec > 0) return
    val sec = seconds.coerceIn(5, 20)
    val acct = _state.value.fullLock.childAccount
    scope.launch(Dispatchers.IO) {
      try {
        toggleFullPcLock(true, acct)
        for (left in sec downTo 1) {
          _state.value = _state.value.copy(
            sessionRestartCountdownSec = left,
            statusMessage = "Перезапуск входа Windows для активации агента: разблокировка через $left с…"
          )
          delay(1_000L)
        }
      } finally {
        toggleFullPcLock(false, acct)
        _state.value = _state.value.copy(
          sessionRestartCountdownSec = 0,
          statusMessage = "Вход в Windows разблокирован — после повторного входа пользователя обновите кадр экрана"
        )
        delay(2_000L)
        requestSync()
        requestPcScreenshot()
      }
    }
  }

  /**
   * Форматирует понятный статус удалённого обновления ПК (v6.1+) для интерфейса родителя.
   */
  fun formatSelfUpdateSummary(status: PcSelfUpdateStatus, currentVersion: String = ""): String {
    val msg = status.message.trim()
    val err = status.error.trim()
    val verSuffix = status.targetVersion.trim().takeIf { it.isNotBlank() }?.let { " (v$it)" } ?: ""
    return when {
      status.stage.equals("error", ignoreCase = true) || err.isNotBlank() ->
        "⚠️ Ошибка обновления ПК: ${err.ifBlank { msg.ifBlank { "не удалось обновить" } }}"
      status.stage.equals("restarting", ignoreCase = true) ->
        msg.ifBlank { "🔄 ПК перезапускается с новой версией$verSuffix…" }
      status.stage.equals("done", ignoreCase = true) ->
        msg.ifBlank {
          val v = status.targetVersion.ifBlank { currentVersion }
          if (v.isNotBlank()) "✅ ПК обновлён до v$v" else "✅ ПК обновлён"
        }
      status.active ->
        msg.ifBlank { "⏳ Обновление ПК$verSuffix…" }
      else -> msg
    }
  }

  /**
   * v3.3.37 Pro 6: Удалённое обновление программы на ПК по кнопке с телефона родителя.
   * Достаточно одного пароля ПК, сохранённого в настройках телефона (без доп. подтверждений).
   * mode = "auto": ПК сам выбирает готовый .exe из GitHub Releases или локальную сборку через Python/PyInstaller,
   * снимает Mark-of-the-Web, подписывает локальным сертификатом и перезапускает службу и агент.
   */
  fun triggerRemotePcSelfUpdate(mode: String = "auto") {
    loadPersistedPcIdentity()
    val cur = _state.value
    if (pcPassword.isBlank() && !cur.isLanHttpAuthenticated) {
      _state.value = cur.copy(
        authErrorMessage = "Укажите пароль программы ПК в настройках (⚙) — его достаточно для всех команд и обновления ПК",
        statusMessage = "🔑 Сначала укажите пароль ПК в настройках подключения"
      )
      return
    }
    val safeMode = when (mode.trim().lowercase()) {
      "github_exe", "local_build", "auto" -> mode.trim().lowercase()
      else -> "auto"
    }
    val nowSec = System.currentTimeMillis() / 1000L
    _state.value = cur.copy(
      authErrorMessage = null,
      selfUpdate = PcSelfUpdateStatus(
        active = true,
        stage = "starting",
        message = "⏳ Команда обновления отправлена на ПК (GitHub .exe / сборка Python)…",
        targetVersion = cur.selfUpdate.targetVersion,
        error = "",
        ts = nowSec
      ),
      statusMessage = "⬆️ Запущено удалённое обновление ПК…"
    )
    val data = JSONObject().apply {
      put("mode", safeMode)
    }
    dispatchCommand(
      action = "/api/self_update",
      data = data,
      singleChannelOnly = true,
      preferSingleChannelP2p = true
    )
    scope.launch(Dispatchers.IO) {
      val pollDelays = listOf(3_000L, 5_000L, 7_000L, 10_000L, 15_000L, 20_000L)
      for (waitMs in pollDelays) {
        delay(waitMs)
        val st = _state.value.selfUpdate
        if (!st.active && st.stage != "starting" && st.stage != "restarting") break
        requestSync()
      }
    }
  }

  fun saveFullPcLockSchedule(childAccount: String, daily: Int, total: Int, from: String, to: String) {
    val cleanAcct = childAccount.trim()
    val curFl = _state.value.fullLock
    _state.value = _state.value.copy(
      fullLock = curFl.copy(
        hasAccount = cleanAcct.isNotBlank(),
        childAccount = cleanAcct,
        daily = daily,
        total = total,
        from = from.trim(),
        to = to.trim()
      ),
      statusMessage = "Расписание блокировки ПК и аккаунт «$cleanAcct» сохранены"
    )
    val data = JSONObject().apply {
      put("child_account", cleanAcct)
      put("daily", daily)
      put("total", total)
      put("from", from.trim())
      put("to", to.trim())
    }
    scope.launch {
      sendP2pCommand("/api/fulllock_schedule", data)
      postLanAction("/api/fulllock_schedule", data)
    }
  }

  private fun normalizeProgramToken(raw: String): String {
    val clean = raw.trim().trim('"', '\'')
    if (clean.isBlank()) return ""
    val low = clean.lowercase()
    return when (low) {
      "chrome", "google chrome", "хром", "гугл хром" -> "chrome.exe"
      "edge", "microsoft edge", "эдж" -> "msedge.exe"
      "yandex", "yandex browser", "яндекс", "яндекс браузер" -> "browser.exe"
      "firefox", "mozilla", "mozilla firefox", "файрфокс" -> "firefox.exe"
      "opera", "opera gx", "опера" -> "opera.exe"
      "brave" -> "brave.exe"
      "vivaldi" -> "vivaldi.exe"
      "discord", "дискорд" -> "discord.exe"
      "steam", "стим" -> "steam.exe"
      "telegram", "телеграм" -> "telegram.exe"
      "roblox", "роблокс" -> "robloxplayerbeta.exe"
      else -> if (!clean.contains('\\') && !clean.contains('/') && !clean.contains('.')) "$clean.exe" else clean
    }
  }

  fun addEntry(
    name: String,
    domains: List<String>,
    programs: List<String>,
    ips: List<String> = emptyList(),
    keywords: List<String> = emptyList()
  ) {
    val cleanName = name.trim()
    val normProgs = programs.map { normalizeProgramToken(it) }.filter { it.isNotBlank() }.distinctBy { it.lowercase() }
    val normDoms = domains.map { it.trim().lowercase() }.filter { it.isNotBlank() }.distinct()
    val normIps = ips.map { it.trim() }.filter { it.isNotBlank() }.distinct()
    val normKws = keywords.map { it.trim().lowercase() }.filter { it.length >= 3 }.distinct()
    if (cleanName.isBlank() || (normDoms.isEmpty() && normProgs.isEmpty() && normIps.isEmpty() && normKws.isEmpty())) return
    val newEntry = PcEntry(
      name = cleanName,
      enabled = true,
      blocked = true,
      domainsCount = normDoms.size,
      programsCount = normProgs.size,
      ipsCount = normIps.size,
      keywordsCount = normKws.size,
      domains = normDoms,
      programs = normProgs,
      ips = normIps,
      keywords = normKws
    )
    setOptimisticEntry(newEntry)
    optimisticDeleted.remove(cleanName.lowercase())
    val existing = _state.value.entries.filterNot { it.name.equals(cleanName, ignoreCase = true) }
    _state.value = _state.value.copy(
      entries = existing + newEntry,
      statusMessage = "🔒 Заблокировано на ПК: «$cleanName»"
    )
    val data = JSONObject().apply {
      put("name", cleanName)
      put("enabled", true)
      put("domains", JSONArray(normDoms))
      put("programs", JSONArray(normProgs))
      put("ips", JSONArray(normIps))
      put("keywords", JSONArray(normKws))
    }
    sendCommandWithRetry("/api/add", data, expectedEnabled = true)
  }

  /** Мгновенно закрывает конкретную открытую вкладку браузера на ПК (без закрытия всего браузера). */
  fun closeBrowserTab(proc: String = "", title: String = "", keywords: List<String> = emptyList()) {
    val data = JSONObject().apply {
      put("proc", proc.trim().lowercase())
      put("title", title.trim())
      if (keywords.isNotEmpty()) put("keywords", JSONArray(keywords))
    }
    _state.value = _state.value.copy(
      statusMessage = "✕ Закрываем вкладку на ПК…"
    )
    dispatchCommand("/api/close_tab", data)
  }

  /** Закрывает вкладку сейчас и добавляет сайт/заголовок в постоянную блокировку на ПК. */
  fun blockBrowserTab(title: String, proc: String = "", domain: String = "") {
    val cleanTitle = title.trim().replace(Regex("^[🌐🎬📺🎮]\\s*"), "").trim()
    if (cleanTitle.isBlank() && domain.isBlank()) return
    val ruleLabel = domain.trim().ifBlank { cleanTitle.take(36).trim() }
    val newEntry = PcEntry(
      name = ruleLabel,
      enabled = true,
      blocked = true,
      domainsCount = if (domain.isNotBlank()) 1 else 0,
      keywordsCount = if (cleanTitle.isNotBlank()) 1 else 0,
      domains = if (domain.isNotBlank()) listOf(domain.trim().lowercase()) else emptyList(),
      keywords = if (cleanTitle.isNotBlank()) listOf(cleanTitle.take(48).lowercase()) else emptyList()
    )
    setOptimisticEntry(newEntry)
    optimisticDeleted.remove(ruleLabel.lowercase())
    val existing = _state.value.entries.filterNot { it.name.equals(ruleLabel, ignoreCase = true) }
    _state.value = _state.value.copy(
      entries = existing + newEntry,
      statusMessage = "🚫 Вкладка закрывается и заблокирована навсегда: «$ruleLabel»"
    )
    val data = JSONObject().apply {
      put("title", cleanTitle)
      put("proc", proc.trim().lowercase())
      if (domain.isNotBlank()) put("domain", domain.trim().lowercase())
    }
    data.put("name", ruleLabel)
    sendCommandWithRetry("/api/block_tab", data, expectedEnabled = true)
  }

  /** Мгновенно закрывает запущенный процесс (.exe) на ПК прямо сейчас (разово). */
  fun killProgramNow(proc: String) {
    val norm = normalizeProgramToken(proc)
    if (norm.isBlank()) return
    _state.value = _state.value.copy(
      statusMessage = "✕ Закрываем программу $norm на ПК…"
    )
    val data = JSONObject().apply {
      put("proc", norm)
      put("programs", JSONArray(listOf(norm)))
    }
    dispatchCommand("/api/kill_proc", data)
  }

  /** Мгновенно закрывает программу (.exe) и запрещает её повторный запуск на ПК. */
  fun blockProgramNow(proc: String, customName: String = "") {
    val norm = normalizeProgramToken(proc)
    if (norm.isBlank()) return
    val ruleName = customName.trim().ifBlank {
      norm.substringBeforeLast(".").replaceFirstChar { it.uppercase() }
    }
    killProgramNow(norm)
    addEntry(
      name = ruleName,
      domains = emptyList(),
      programs = listOf(norm)
    )
  }

  fun deleteEntry(name: String) {
    _state.value = _state.value.copy(
      entries = _state.value.entries.filterNot { it.name == name },
      statusMessage = "Запись «$name» удалена с ПК"
    )
    markOptimisticDeleted(name)
    val data = JSONObject().apply {
      put("name", name)
    }
    sendCommandWithRetry("/api/delete", data, expectDeleted = true)
  }

  fun parseStateJson(
    msg: JSONObject,
    current: PcConnectionState,
    transport: String,
    markContact: Boolean = true
  ): PcConnectionState {
    if (markContact) {
      markPcContact()
    }
    val fullObj = msg.optJSONObject("full") ?: JSONObject()
    val fullState = PcFullLockState(
      now = fullObj.optBoolean("now", false),
      blocked = fullObj.optBoolean("blocked", false),
      text = fullObj.optString("text", "без ограничений"),
      hasAccount = fullObj.optBoolean("has_account", false),
      childAccount = fullObj.optString("child_account", current.fullLock.childAccount),
      daily = fullObj.optInt("daily", 0),
      total = fullObj.optInt("total", 0),
      from = fullObj.optString("from", ""),
      to = fullObj.optString("to", "")
    )

    // Все локальные пользователи Windows: нужны, чтобы в «Полной блокировке ПК»
    // переключаться между raufh и остальными учётками, а не блокировать только одну.
    val windowsUsersArr = msg.optJSONArray("windows_users")
    val windowsUsers = mutableListOf<String>()
    if (windowsUsersArr != null) {
      for (i in 0 until windowsUsersArr.length()) {
        val u = windowsUsersArr.optString(i, "").trim()
        if (u.isNotBlank() && windowsUsers.none { it.equals(u, ignoreCase = true) }) {
          windowsUsers.add(u)
        }
      }
    }

    val recObj = msg.optJSONObject("recording")
    val recActive = recObj?.optBoolean("active", false) ?: false
    val recPath = recObj?.optString("path", "").orEmpty()
    val recSeconds = recObj?.optInt("seconds", 0) ?: 0
    val recFrames = recObj?.optInt("frames", 0) ?: 0
    val shotObj = msg.optJSONObject("last_screenshot")
    val shotPath = shotObj?.optString("path", "").orEmpty()
    val shotTs = shotObj?.optLong("ts", 0L) ?: 0L
    val updObj = msg.optJSONObject("self_update")
    val parsedSelfUpdate = if (updObj != null) {
      val stActive = updObj.optBoolean("active", false)
      val stStage = updObj.optString("stage", "idle").trim().ifBlank { "idle" }
      val stMsg = updObj.optString("message", "").trim()
      val stTarget = updObj.optString("target_version", "").trim()
      val stErr = updObj.optString("error", "").trim()
      val stTs = updObj.optLong("ts", 0L)
      // Если локально только что отправили starting (< 12 с), не затираем его пустым idle до старта воркера
      val keepOptimisticStarting = !stActive && stStage == "idle" &&
        current.selfUpdate.active && current.selfUpdate.stage == "starting" &&
        (System.currentTimeMillis() / 1000L - current.selfUpdate.ts) < 12L
      if (keepOptimisticStarting) {
        current.selfUpdate
      } else {
        PcSelfUpdateStatus(
          active = stActive,
          stage = stStage,
          message = stMsg,
          targetVersion = stTarget,
          error = stErr,
          ts = stTs
        )
      }
    } else {
      current.selfUpdate
    }

    val entriesArr = msg.optJSONArray("entries")
    val parsedEntries = mutableListOf<PcEntry>()
    if (entriesArr != null) {
      for (i in 0 until entriesArr.length()) {
        val e = entriesArr.optJSONObject(i) ?: continue
        val limObj = e.optJSONObject("limit") ?: JSONObject()
        val domArr = e.optJSONArray("domains")
        val progArr = e.optJSONArray("programs")
        val ipArr = e.optJSONArray("ips")
        val kwArr = e.optJSONArray("keywords")
        val domList = mutableListOf<String>()
        val progList = mutableListOf<String>()
        val ipList = mutableListOf<String>()
        val kwList = mutableListOf<String>()
        if (domArr != null) for (j in 0 until domArr.length()) domList.add(domArr.optString(j))
        if (progArr != null) for (j in 0 until progArr.length()) progList.add(progArr.optString(j))
        if (ipArr != null) for (j in 0 until ipArr.length()) ipList.add(ipArr.optString(j))
        if (kwArr != null) for (j in 0 until kwArr.length()) kwList.add(kwArr.optString(j))

        val todayIso = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val rawActDate = msg.optString("activity_date", "").trim()
        val isPacketFromToday = rawActDate.isNotBlank() && rawActDate == todayIso

        parsedEntries.add(
          PcEntry(
            name = e.optString("name", "Запись"),
            enabled = e.optBoolean("enabled", false),
            blocked = e.optBoolean("blocked", false),
            text = e.optString("text", ""),
            limit = PcEntryLimit(
              daily = limObj.optInt("daily", 0),
              total = limObj.optInt("total", 0),
              from = limObj.optString("from", ""),
              to = limObj.optString("to", ""),
              closeTab = limObj.optBoolean("close_tab", true)
            ),
            domainsCount = e.optInt("domains_count", domList.size),
            programsCount = e.optInt("programs_count", progList.size),
            ipsCount = e.optInt("ips_count", ipList.size),
            keywordsCount = e.optInt("keywords_count", kwList.size),
            domains = domList,
            programs = progList,
            ips = ipList,
            keywords = kwList,
            todaySec = if (isPacketFromToday) e.optInt("today_sec", 0) else 0,
            totalSec = e.optInt("total_sec", 0)
          )
        )
      }
    }

    val todayIso = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    val rawActDate = msg.optString("activity_date", "").trim()
    val isPacketFromToday = rawActDate.isNotBlank() && rawActDate == todayIso
    val msgActDate = rawActDate.ifBlank { todayIso }

    val winArr = msg.optJSONArray("active_windows")
    val windows = mutableListOf<PcActiveWindow>()
    var activeConsoleUserParsed = msg.optString("active_console_user", "").trim()
    var sawAnyConsoleAgent = activeConsoleUserParsed.isNotBlank()
    var firstBackgroundUser = ""
    if (winArr != null && (isPacketFromToday || markContact)) {
      for (i in 0 until winArr.length()) {
        val w = winArr.optJSONObject(i) ?: continue
        val wUser = w.optString("user", "").trim()
        val wTitle = w.optString("title", "").trim()
        val wProc = w.optString("proc", "").trim()
        // Отсекаем «призрачные» записи сессии 0 (SYSTEM / COMPUTERNAME$ с пустым окном).
        if (wUser.equals("SYSTEM", ignoreCase = true) || wUser.endsWith("$")) continue
        val isConsoleWin = if (w.has("console")) w.optBoolean("console", false) else true
        if (isConsoleWin) {
          sawAnyConsoleAgent = true
          if (activeConsoleUserParsed.isBlank() && wUser.isNotBlank()) {
            activeConsoleUserParsed = wUser
          }
        } else if (firstBackgroundUser.isBlank() && wUser.isNotBlank()) {
          firstBackgroundUser = wUser
        }
        if (wTitle.isBlank() && wProc.isBlank()) continue
        windows.add(
          PcActiveWindow(
            title = wTitle,
            proc = wProc,
            user = wUser,
            ts = (w.optDouble("ts", 0.0) * 1000).toLong(),
            isConsole = isConsoleWin
          )
        )
      }
    }
    val backgroundOnlyUser = if (!sawAnyConsoleAgent && firstBackgroundUser.isNotBlank()) firstBackgroundUser else ""
    if (backgroundOnlyUser.isNotBlank()) {
      _liveFrame.value = null
    }

    fun parseUsersActivityJson(usersObj: JSONObject?): List<PcActivityUser> {
      if (usersObj == null) return emptyList()
      val result = mutableListOf<PcActivityUser>()
      val keys = usersObj.keys()
      while (keys.hasNext()) {
        val u = keys.next()
        val uObj = usersObj.optJSONObject(u) ?: continue
        val pArr = uObj.optJSONArray("procs")
        val tArr = uObj.optJSONArray("titles")
        val sArr = uObj.optJSONArray("sites")
        val procs = mutableListOf<PcActivityItem>()
        val titles = mutableListOf<PcActivityItem>()
        val sites = mutableListOf<PcActivityItem>()
        if (pArr != null) {
          for (i in 0 until pArr.length()) {
            val item = pArr.optJSONObject(i) ?: continue
            procs.add(
              PcActivityItem(
                label = item.optString("name"),
                seconds = item.optInt("seconds", 0),
                startedAtMs = item.optLong("started", 0L)
              )
            )
          }
        }
        if (tArr != null) {
          for (i in 0 until tArr.length()) {
            val item = tArr.optJSONObject(i) ?: continue
            titles.add(
              PcActivityItem(
                label = item.optString("title"),
                seconds = item.optInt("seconds", 0),
                startedAtMs = item.optLong("started", 0L)
              )
            )
          }
        }
        if (sArr != null) {
          for (i in 0 until sArr.length()) {
            val item = sArr.optJSONObject(i) ?: continue
            val domain = item.optString("domain").trim()
            val pageTitle = item.optString("title").trim()
            val visits = item.optInt("visits", 1).coerceAtLeast(1)
            val sec = item.optInt("seconds", visits * 15).coerceAtLeast(15)
            val tsMs = item.optLong("ts", item.optLong("started", 0L))
            val label = when {
              domain.isNotBlank() && pageTitle.isNotBlank() && !pageTitle.equals(domain, ignoreCase = true) ->
                "🌐 $domain — $pageTitle"
              domain.isNotBlank() -> "🌐 $domain"
              else -> pageTitle
            }
            if (label.isNotBlank()) {
              sites.add(
                PcActivityItem(
                  label = label,
                  seconds = sec,
                  startedAtMs = tsMs,
                  userName = u
                )
              )
            }
          }
        }
        result.add(PcActivityUser(user = u, procs = procs, titles = titles, sites = sites))
      }
      return result
    }

    val actUsers = parseUsersActivityJson(msg.optJSONObject("activity"))

    val mergedByDate = current.activityByDate.toMutableMap()
    if (actUsers.isNotEmpty()) {
      mergedByDate[msgActDate] = actUsers
    }

    val actByDateObj = msg.optJSONObject("activity_by_date")
    if (actByDateObj != null) {
      val dayKeys = actByDateObj.keys()
      while (dayKeys.hasNext()) {
        val dKey = dayKeys.next()
        val dayUsers = parseUsersActivityJson(actByDateObj.optJSONObject(dKey))
        if (dayUsers.isNotEmpty()) {
          mergedByDate[dKey] = dayUsers
        }
      }
    }

    val hourlyArr = msg.optJSONArray("hourly_usage")
    val hourlyList = if (isPacketFromToday && hourlyArr != null && hourlyArr.length() == 24) {
      List(24) { idx -> hourlyArr.optInt(idx, 0).coerceIn(0, 60) }
    } else if (!isPacketFromToday) {
      List(24) { 0 }
    } else {
      current.hourlyUsageMinutes
    }

    val offlineArr = msg.optJSONArray("offline_history")
    val offlineList = if (offlineArr != null) {
      buildList {
        for (i in 0 until offlineArr.length()) {
          val o = offlineArr.optJSONObject(i) ?: continue
          add(
            PcOfflineHistoryItem(
              ts = o.optLong("ts", System.currentTimeMillis()),
              day = o.optString("day", ""),
              hour = o.optInt("hour", 0).coerceIn(0, 23),
              user = o.optString("user", "PC"),
              proc = o.optString("proc", ""),
              title = o.optString("title", ""),
              sec = o.optInt("sec", 0)
            )
          )
        }
      }
    } else {
      current.offlineHistory
    }

    // Если в offlineHistory есть записи за дни, которых ещё нет в mergedByDate — группируем их строго по дате (day)
    if (offlineList.isNotEmpty()) {
      val byDay = offlineList.filter { it.day.isNotBlank() }.groupBy { it.day }
      for ((dayIso, itemsForDay) in byDay) {
        if (dayIso !in mergedByDate) {
          val byUser = itemsForDay.groupBy { it.user.ifBlank { "Windows" } }
          val usersForDay = byUser.map { (usr, uItems) ->
            val procsAgg = uItems.filter { it.proc.isNotBlank() }
              .groupBy { it.proc }
              .map { (pName, pList) -> PcActivityItem(pName, pList.sumOf { it.sec }) }
              .sortedByDescending { it.seconds }
            val titlesAgg = uItems.filter { it.title.isNotBlank() }
              .groupBy { it.title }
              .map { (tName, tList) -> PcActivityItem(tName, tList.sumOf { it.sec }) }
              .sortedByDescending { it.seconds }
            PcActivityUser(user = usr, procs = procsAgg, titles = titlesAgg)
          }
          if (usersForDay.isNotEmpty()) {
            mergedByDate[dayIso] = usersForDay
          }
        }
      }
    }

    // Синхронизируем по-дневные снимки активности ПК в локальную БД SQLite (offline_activity_logs)
    syncPcActivityByDateToRoom(mergedByDate)

    val ipFromMsg = if (forceP2pOnlyMode) "" else msg.optString("local_ip", "")
    val embeddedScrB64 = msg.optString("screen_b64", "")
    val resolvedScrB64 = if (embeddedScrB64.isNotBlank()) embeddedScrB64 else current.screenBase64
    val resolvedScrTs = if (embeddedScrB64.isNotBlank()) msg.optLong("screen_ts", System.currentTimeMillis()) else current.screenTimestampMs

    // Strict Per-Day Isolation: If the PC was not used today (e.g. today is the 29th and the packet is from the 27th/28th),
    // today's usage MUST be 0 seconds and empty user list!
    val todayUsers = mergedByDate[todayIso] ?: if (isPacketFromToday) actUsers else emptyList()
    val todayComputerSec = if (isPacketFromToday) {
      msg.optInt("computer_today_sec", current.computerTodaySec)
    } else {
      todayUsers.sumOf { u -> u.procs.sumOf { it.seconds } }
    }

    val remoteChatClearedAt = msg.optLong("chat_cleared_at", 0L)
    if (remoteChatClearedAt > loadPcChatClearedAt()) {
      savePcChatClearedAt(remoteChatClearedAt)
      clearMirroredPcChatInFamilyRoom()
    }
    val effectiveClearedAt = loadPcChatClearedAt()
    val incomingChatList = mutableListOf<PcChatMessage>()
    val chatArr = msg.optJSONArray("chat_messages")
    if (chatArr != null) {
      for (i in 0 until chatArr.length()) {
        parsePcChatMessageObj(chatArr.optJSONObject(i))?.let { parsedMsg ->
          if (effectiveClearedAt <= 0L || parsedMsg.timestampMs > effectiveClearedAt) {
            incomingChatList.add(parsedMsg)
          }
        }
      }
    }
    if (incomingChatList.any { it.sender.equals("PC", ignoreCase = true) }) {
      persistIncomingPcChatToFamilyRoom(incomingChatList)
    }
    val resolvedChatTray = if (System.currentTimeMillis() < optimisticChatTrayExpiryMs && optimisticChatTrayEnabled != null) {
      optimisticChatTrayEnabled!!
    } else if (msg.has("chat_tray_enabled")) {
      msg.optBoolean("chat_tray_enabled", false)
    } else {
      current.chatTrayEnabled
    }

    return current.copy(
      isOnline = true,
      transportLabel = transport,
      pcName = msg.optString("pc_name", current.pcName).ifBlank { current.pcName },
      pcScriptVersion = msg.optString("script_version", current.pcScriptVersion).ifBlank { current.pcScriptVersion },
      lanIp = if (ipFromMsg.isNotBlank() && ipFromMsg != "127.0.0.1") ipFromMsg else current.lanIp,
      port = msg.optInt("port", current.port),
      pairingCode = current.pairingCode,
      computerTodaySec = todayComputerSec,
      computerTotalSec = msg.optInt("computer_total_sec", current.computerTotalSec),
      fullLock = fullState,
      entries = if (parsedEntries.isNotEmpty()) {
        // Pro.96: Сначала сверяем входящее состояние ПК с очередью ожидающих команд.
        // Как только ПК подтвердил изменение — немедленно отменяем повторы и снимаем optimistic lock!
        reconcilePendingMutationsWithEntries(parsedEntries, msg.optString("auth_error", ""))
        val nowMs = System.currentTimeMillis()
        val mergedParsed = parsedEntries
          .filterNot { e ->
            val exp = optimisticDeleted[e.name.trim().lowercase()] ?: 0L
            nowMs < exp
          }
          .map { parsed ->
            val key = parsed.name.trim().lowercase()
            val opt = optimisticEntries[key]
            val exp = optimisticExpiryMs[key] ?: 0L
            if (opt != null && nowMs < exp) opt else parsed
          }
        val existingKeys = mergedParsed.map { it.name.trim().lowercase() }.toSet()
        val pendingAdded = optimisticEntries.entries
          .filter { (key, _) ->
            val exp = optimisticExpiryMs[key] ?: 0L
            nowMs < exp && key !in existingKeys
          }
          .map { it.value }
        (mergedParsed + pendingAdded).distinctBy { it.name.trim().lowercase() }
      } else {
        current.entries
      },
      activeWindows = windows,
      activeConsoleUser = activeConsoleUserParsed,
      backgroundOnlyAgentUser = backgroundOnlyUser,
      windowsUsers = when {
        windowsUsers.isNotEmpty() -> windowsUsers
        current.windowsUsers.isNotEmpty() -> current.windowsUsers
        else -> (mergedByDate.values.flatten().map { it.user } +
          windows.map { it.user } +
          listOfNotNull(fullState.childAccount.takeIf { it.isNotBlank() }))
          .filter { it.isNotBlank() }
          .distinctBy { it.lowercase() }
      },
      activityDate = todayIso,
      activityByUser = todayUsers,
      activityByDate = mergedByDate,
      hourlyUsageMinutes = hourlyList,
      offlineHistory = offlineList,
      screenBase64 = if (backgroundOnlyUser.isNotBlank()) "" else resolvedScrB64,
      screenUser = if (backgroundOnlyUser.isNotBlank()) "" else activeConsoleUserParsed.ifBlank { current.screenUser },
      screenTimestampMs = if (backgroundOnlyUser.isNotBlank()) 0L else resolvedScrTs,
      screenReceivedAtMs = when {
        backgroundOnlyUser.isNotBlank() -> 0L
        embeddedScrB64.isNotBlank() -> System.currentTimeMillis()
        else -> current.screenReceivedAtMs
      },
      pcRecordingActive = recActive,
      pcRecordingPath = recPath.ifBlank { current.pcRecordingPath },
      pcRecordingSeconds = if (recActive) recSeconds else 0,
      pcRecordingFrames = recFrames,
      lastScreenshotPath = shotPath.ifBlank { current.lastScreenshotPath },
      lastScreenshotAtMs = if (shotTs > 0L) shotTs else current.lastScreenshotAtMs,
      chatTrayEnabled = resolvedChatTray,
      chatMessages = mergePcChatLists(
        existing = current.chatMessages,
        incoming = incomingChatList,
        clearedAtMs = effectiveClearedAt,
        incomingAuthoritativeEmpty = (chatArr != null && incomingChatList.isEmpty() && remoteChatClearedAt > 0L)
      ),
      pendingEntryNames = currentPendingEntryNames(),
      selfUpdate = parsedSelfUpdate,
      lastSyncMs = System.currentTimeMillis()
    )
  }

  private fun parseDateIsoToTimestampMs(dateIso: String): Long {
    val todayIso = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    if (dateIso == todayIso) {
      return System.currentTimeMillis()
    }
    return try {
      val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dateIso)
      if (parsed != null) {
        val cal = Calendar.getInstance()
        cal.time = parsed
        cal.set(Calendar.HOUR_OF_DAY, 12)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        cal.timeInMillis
      } else {
        System.currentTimeMillis()
      }
    } catch (_: Exception) {
      System.currentTimeMillis()
    }
  }

  private val syncedPcActivityHashes = java.util.concurrent.ConcurrentHashMap<String, Int>()

  @Volatile
  private var lastPcActivitySyncMs = 0L

  /**
   * Сбрасывает историю активности ПК в SQLite, но ТОЛЬКО если данные реально изменились
   * и не чаще раза в 15 секунд. Раньше запись шла на каждый пакет PC_STATE (раз в 3–4 с),
   * что непрерывно дёргало диск и сажало батарею телефона.
   */
  private fun syncPcActivityByDateToRoom(byDate: Map<String, List<PcActivityUser>>) {
    if (byDate.isEmpty()) return
    // Идёт смена ПК: старые/новые строки ещё могут быть в полёте — не пишем,
    // пока не закончится очистка истории предыдущего компьютера.
    if (System.currentTimeMillis() < pcActivityResetAtMs) return
    val appCtx = DirectP2pSocketEngine.appContext ?: return
    val changed = LinkedHashMap<String, Pair<List<PcActivityUser>, Int>>()
    for ((dateIso, users) in byDate) {
      if (dateIso.isBlank()) continue
      val sig = users.joinToString("|") { u ->
        u.user + ":" + u.procs.joinToString(",") { "${it.label}=${it.seconds}" } +
          ";" + u.titles.joinToString(",") { "${it.label}=${it.seconds}" } +
          ";" + u.sites.joinToString(",") { "${it.label}=${it.seconds}" }
      }.hashCode()
      if (syncedPcActivityHashes[dateIso] != sig) {
        changed[dateIso] = Pair(users, sig)
      }
    }
    if (changed.isEmpty()) return
    val now = System.currentTimeMillis()
    if (now - lastPcActivitySyncMs < 5_000L) return
    lastPcActivitySyncMs = now
    scope.launch {
      try {
        val dao = KidsGuardDatabase.getDatabase(appCtx).kidsGuardDao()
        val cfg = dao.getFamilyConfigOnce()
        val children = dao.getAllChildrenOnce()
        val childId = when {
          cfg != null && cfg.currentActiveChildId > 0L -> cfg.currentActiveChildId
          children.isNotEmpty() -> children.first().id
          else -> 1L
        }
        for ((dateIso, entry) in changed) {
          val users = entry.first
          val anchorTs = parseDateIsoToTimestampMs(dateIso)
          val cal = Calendar.getInstance().apply { timeInMillis = anchorTs }
          val hour = cal.get(Calendar.HOUR_OF_DAY).coerceIn(0, 23)
          val dayLogs = mutableListOf<OfflineActivityLogEntity>()
          var rowOffset = 0L
          for (uAct in users) {
            val winUser = uAct.user.ifBlank { "Windows" }
            for (p in uAct.procs) {
              if (p.label.isNotBlank() && p.seconds > 0) {
                dayLogs.add(
                  OfflineActivityLogEntity(
                    childId = childId,
                    deviceType = "PC",
                    packageName = p.label.trim(),
                    appName = winUser,
                    windowTitle = "",
                    durationSeconds = p.seconds,
                    hourOfDay = hour,
                    dateIso = dateIso,
                    timestamp = anchorTs + (rowOffset++),
                    startedAtMs = p.startedAtMs,
                    isSyncedToParent = true
                  )
                )
              }
            }
            val mergedTitles = uAct.titles
              .mapNotNull { t ->
                val cleaned = normalizePcBrowserTitle(t.label)
                if (cleaned.isNotBlank() && t.seconds > 0) {
                  t.copy(label = cleaned)
                } else null
              }
              .groupBy { t ->
                val low = t.label.lowercase()
                val primary = low.split(Regex("\\s+[-—|]\\s+")).firstOrNull()?.trim()?.takeIf { it.length >= 16 } ?: low
                if (primary.length > 24) primary.take(24).trim() else primary
              }
              .map { (_, items) ->
                val bestLabel = items.minByOrNull { it.label.length }?.label ?: items.first().label
                PcActivityItem(
                  label = bestLabel,
                  seconds = items.sumOf { it.seconds },
                  startedAtMs = items.mapNotNull { i -> i.startedAtMs.takeIf { it > 0L } }.maxOrNull() ?: 0L
                )
              }
            for (t in mergedTitles) {
              val titleKey = t.label.lowercase().hashCode().toUInt().toString(16)
              dayLogs.add(
                OfflineActivityLogEntity(
                  childId = childId,
                  deviceType = "PC",
                  packageName = "pc_title:$titleKey",
                  appName = winUser,
                  windowTitle = t.label,
                  durationSeconds = t.seconds,
                  hourOfDay = hour,
                  dateIso = dateIso,
                  timestamp = anchorTs + (rowOffset++),
                  startedAtMs = t.startedAtMs,
                  isSyncedToParent = true
                )
              )
            }
            for (s in uAct.sites) {
              if (s.label.isNotBlank()) {
                val siteKey = s.label.lowercase().hashCode().toUInt().toString(16)
                dayLogs.add(
                  OfflineActivityLogEntity(
                    childId = childId,
                    deviceType = "PC",
                    packageName = "pc_site:$siteKey",
                    appName = winUser,
                    windowTitle = s.label,
                    durationSeconds = s.seconds.coerceAtLeast(15),
                    hourOfDay = hour,
                    dateIso = dateIso,
                    timestamp = anchorTs + (rowOffset++),
                    startedAtMs = s.startedAtMs,
                    isSyncedToParent = true
                  )
                )
              }
            }
          }
          dao.replacePcActivitySnapshotForDate(childId, dateIso, dayLogs)
          syncedPcActivityHashes[dateIso] = entry.second
        }
      } catch (_: Exception) {}
    }
  }

  private fun normalizePcBrowserTitle(rawTitle: String): String {
    var t = rawTitle.trim()
    t = t.replace(Regex("^([(\\[\\{]\\d+[)\\]\\}]\\s*|•\\s*)+"), "").trim()
    val suffixes = listOf(
      " - Google Chrome", " — Google Chrome",
      " - Microsoft\u200B Edge", " - Microsoft Edge", " — Microsoft Edge",
      " — Яндекс Браузер", " - Яндекс Браузер", " — Яндекс.Браузер", " - Яндекс.Браузер",
      " - Yandex", " — Yandex", " - Yandex Browser", " — Yandex Browser",
      " - Opera", " — Opera", " - Opera GX", " — Opera GX",
      " - Mozilla Firefox", " — Mozilla Firefox",
      " - Brave", " — Brave", " - Vivaldi", " — Vivaldi"
    )
    var stripped = true
    while (stripped) {
      stripped = false
      for (s in suffixes) {
        if (t.endsWith(s, ignoreCase = true)) {
          t = t.dropLast(s.length).trim()
          stripped = true
        }
      }
    }
    val chapterRegex = Regex("(?i)^(.{10,}?)\\s*(?:[-—|/:•]\\s*)?(?:глава|гл\\.|том|часть|серия|сезон|эпизод|стр\\.|страница|chapter|ep\\.|episode|ch\\.|vol\\.)\\s*\\d+.*$")
    val chapterMatch = chapterRegex.find(t)
    if (chapterMatch != null) {
      t = chapterMatch.groupValues[1].trim().trimEnd('-', '—', '|', ':', '/', '•', ',')
    }
    return t.replace(Regex("\\s+"), " ").trim()
  }
}
