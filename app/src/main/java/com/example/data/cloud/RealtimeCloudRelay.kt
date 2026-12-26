package com.example.data.cloud

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.example.data.model.AlertNotificationEntity
import com.example.data.model.AppControlEntity
import com.example.data.model.ChatMessageEntity
import com.example.data.model.ChildProfileEntity
import com.example.data.model.LocationBreadcrumb
import com.example.location.LiveLocationTracker
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "RealtimeCloudRelay"

/**
 * Pure Socket-First Relay Layer powered by DirectP2pSocketEngine (LAN P2P TCP Socket +
 * Persistent Binary TCP Socket Bus with RETAIN and Per-Child Isolation).
 * Eliminates Firebase quota exhaustion (HTTP 429) and ensures strict separation between Child 1, Child 2, etc.
 */
object RealtimeCloudRelay {
  private val httpClient: OkHttpClient by lazy {
    DirectP2pSocketEngine.newSharedOkHttpBuilder()
      .connectTimeout(6, TimeUnit.SECONDS)
      .readTimeout(6, TimeUnit.SECONDS)
      .writeTimeout(6, TimeUnit.SECONDS)
      .build()
  }

  private val childrenCache = ConcurrentHashMap<Long, ChildProfileEntity>()
  private val deletedChildIds = ConcurrentHashMap.newKeySet<Long>()
  private val idAliasMap = ConcurrentHashMap<Long, Long>()

  // Authoritative lock state set by Parent or PIN unlock: childId -> Pair(isLocked, timestampMs)
  private val authoritativeLockState = ConcurrentHashMap<Long, Pair<Boolean, Long>>()
  // 15-секундная защита: после LOCK/UNLOCK игнорируем isDeviceLocked из входящих
  // CHILD_STATE/CHILD_PATCH, чтобы старый пакет не откатывал только что нажатую кнопку.
  private val lockToggleGraceUntilMs = ConcurrentHashMap<Long, Long>()
  private val authoritativeCoreVersionMap = ConcurrentHashMap<Long, String>()
  // Монотонная отметка времени последнего свежего пакета телеметрии от ребёнка (защита от 81% -> 9% со старых retained-брокеров)
  private val lastChildTelemetryTsByChild = ConcurrentHashMap<Long, Long>()
  private const val TELEMETRY_TS_PREFS = "kidsguard_telemetry_ts_prefs"

  private fun getPersistedNewestTelemetryTs(childId: Long): Long {
    if (childId <= 0L) return 0L
    val mem = lastChildTelemetryTsByChild[childId] ?: 0L
    if (mem > 0L) return mem
    val ctx = DirectP2pSocketEngine.appContext ?: return 0L
    return try {
      val saved = ctx.getSharedPreferences(TELEMETRY_TS_PREFS, android.content.Context.MODE_PRIVATE)
        .getLong("ts_$childId", 0L)
      if (saved > 0L) lastChildTelemetryTsByChild[childId] = saved
      saved
    } catch (_: Exception) {
      0L
    }
  }

  private fun recordNewestTelemetryTs(childId: Long, pktTs: Long) {
    if (childId <= 0L || pktTs <= 0L) return
    val now = System.currentTimeMillis()
    // Отсекаем заведомо сбитые часы из далёкого будущего (+12ч), чтобы они не заблокировали будущие пакеты
    if (pktTs > now + 12L * 3600_000L) return
    val canonId = try { resolveCanonicalChildId(childId) } catch (_: Exception) { childId }
    val ctx = DirectP2pSocketEngine.appContext
    val prefs = try {
      ctx?.getSharedPreferences(TELEMETRY_TS_PREFS, android.content.Context.MODE_PRIVATE)
    } catch (_: Exception) { null }
    val editor = prefs?.edit()
    var changed = false
    for (tid in linkedSetOf(childId, canonId)) {
      if (tid <= 0L) continue
      val prev = getPersistedNewestTelemetryTs(tid)
      if (pktTs > prev) {
        lastChildTelemetryTsByChild[tid] = pktTs
        editor?.putLong("ts_$tid", pktTs)
        changed = true
      }
    }
    if (changed) {
      try { editor?.apply() } catch (_: Exception) {}
    }
  }

  private fun clearPersistedTelemetryTs(childId: Long) {
    if (childId <= 0L) return
    lastChildTelemetryTsByChild.remove(childId)
    try {
      DirectP2pSocketEngine.appContext
        ?.getSharedPreferences(TELEMETRY_TS_PREFS, android.content.Context.MODE_PRIVATE)
        ?.edit()
        ?.remove("ts_$childId")
        ?.apply()
    } catch (_: Exception) {}
  }

  /**
   * Возвращает true, если входящий пакет телеметрии от ребёнка СТАРШЕ уже принятого
   * (например, архивный retained-пакет 9% со второго брокера при свежих 81% в памяти/БД).
   * Работает БЕЗ 2-минутного окна и переживает перезапуск приложения родителя!
   */
  internal fun isStaleTelemetryPacket(
    childId: Long,
    pktTs: Long,
    isLiveRealtime: Boolean,
    now: Long
  ): Boolean {
    val canonId = try { resolveCanonicalChildId(childId) } catch (_: Exception) { childId }
    val newestTs = maxOf(
      getPersistedNewestTelemetryTs(childId),
      getPersistedNewestTelemetryTs(canonId)
    )
    if (pktTs <= 0L) {
      return !isLiveRealtime && newestTs > 0L
    }
    if (pktTs > now + 12L * 3600_000L) {
      return !isLiveRealtime
    }
    // v3.3.37 Pro 1: Живой не-retained пакет (live=true CHILD_PONG/CHILD_PATCH), пришедший прямо сейчас,
    // НЕ должен ложно отбрасываться из-за рассинхронизации часов между телефоном ребёнка и родителя!
    // Отбрасываем live-пакет только если он старше свежего live-пакета, принятого <10 с назад.
    if (isLiveRealtime) {
      val recentlySeenMs = childLastSeenMs[childId] ?: childLastSeenMs[canonId] ?: 0L
      val gotFreshPacketJustNow = recentlySeenMs > 0L && (now - recentlySeenMs) in 0L..10_000L
      if (gotFreshPacketJustNow && newestTs > 0L && pktTs < newestTs - 5_000L) {
        return true
      }
      return false
    }
    if (newestTs > 0L && pktTs < newestTs - 1_500L) {
      // Архивный retained-пакет старше уже известного состояния — ВСЕГДА отбрасываем!
      return true
    }
    return false
  }
  // Отдельная монотонная метка времени GPS-координат ребёнка, чтобы батарейные пакеты или
  // небольшое расхождение часов между телефонами никогда не блокировали живой GPS CHILD_PATCH.
  private val lastChildGpsTsByChild = ConcurrentHashMap<Long, Long>()

  /**
   * Решает, принимать ли входящий живой CHILD_PATCH с GPS-координатами от ребёнка.
   * Допускает расхождение системных часов между телефонами до 12 часов (как для команд),
   * отсекая только явно устаревшие дубли старше уже принятого GPS-пакета.
   */
  internal fun shouldAcceptIncomingGpsPatch(
    pktTs: Long,
    nowMs: Long,
    lastAcceptedGpsTs: Long
  ): Boolean {
    if (pktTs <= 0L) return true
    if (kotlin.math.abs(nowMs - pktTs) > 12L * 3600_000L) return false
    if (lastAcceptedGpsTs > 0L && pktTs < lastAcceptedGpsTs - 5_000L) {
      // Допускаем сброс метки, если старая была из «будущего» или старше 2 минут, а пакет свежий сейчас
      val isFreshNow = kotlin.math.abs(nowMs - pktTs) <= 120_000L
      val oldLooksCorrupt = lastAcceptedGpsTs > nowMs + 60_000L || (nowMs - lastAcceptedGpsTs) > 120_000L
      if (!(isFreshNow && oldLooksCorrupt)) {
        return false
      }
    }
    return true
  }

  // Авторитетные переключатели родителя (GPS, Сеть/Вышки, Wi-Fi+4G, Учёба, Лимит), которые телеметрия ребёнка НЕ имеет права сбрасывать
  data class ParentAuthoritativeToggles(
    val allowMobileData: Boolean? = null,
    val gpsTrackingEnabled: Boolean? = null,
    val networkLocationEnabled: Boolean? = null,
    val studyModeActive: Boolean? = null,
    val dailyScreenLimitMinutes: Int? = null,
    val updatedAtMs: Long = 0L
  )
  private val authoritativeParentToggles = ConcurrentHashMap<Long, ParentAuthoritativeToggles>()
  private val geoToggleGraceUntilMs = ConcurrentHashMap<Long, Long>()

  fun markGeoToggleGrace(childId: Long, durationMs: Long = 15_000L) {
    if (childId <= 0L) return
    val until = System.currentTimeMillis() + durationMs
    geoToggleGraceUntilMs[childId] = until
    val canon = try { resolveCanonicalChildId(childId) } catch (_: Exception) { childId }
    if (canon > 0L) geoToggleGraceUntilMs[canon] = until
  }
  // Авторитетные блокировки приложений родителя: "{childId}_{pkg}" -> Triple(isBlocked, dailyLimitMinutes, ts)
  private val authoritativeAppRules = ConcurrentHashMap<String, Triple<Boolean?, Int?, Long>>()
  // Pro 39: Активные разовые разрешения приложений (для UI родителя): "{childId}_{pkgLower}" -> untilMs
  private const val PARENT_TEMP_ALLOWS_PREFS = "kidsguard_parent_temp_allows_v39"
  private val oneTimeAppAllowsMap = ConcurrentHashMap<String, Long>()
  private val _oneTimeAppAllowsFlow = MutableStateFlow<Map<String, Long>>(emptyMap())
  val oneTimeAppAllowsFlow: StateFlow<Map<String, Long>> = _oneTimeAppAllowsFlow.asStateFlow()
  @Volatile
  private var oneTimeAllowsHydratedFromDisk = false

  fun hydrateParentOneTimeAllowsFromDisk(context: Context?) {
    if (context == null || oneTimeAllowsHydratedFromDisk) return
    oneTimeAllowsHydratedFromDisk = true
    try {
      val prefs = context.applicationContext.getSharedPreferences(PARENT_TEMP_ALLOWS_PREFS, Context.MODE_PRIVATE)
      val raw = prefs.getString("allows_map", "").orEmpty()
      if (raw.isBlank()) return
      val root = JSONObject(raw)
      val now = System.currentTimeMillis()
      val keys = root.keys()
      var loadedAny = false
      while (keys.hasNext()) {
        val k = keys.next()
        val until = root.optLong(k, 0L)
        if (until > now) {
          oneTimeAppAllowsMap[k] = until
          loadedAny = true
        }
      }
      if (loadedAny) {
        _oneTimeAppAllowsFlow.value = oneTimeAppAllowsMap.toMap()
      }
    } catch (_: Exception) {}
  }

  private fun persistParentOneTimeAllowsToDisk() {
    val ctx = DirectP2pSocketEngine.appContext ?: return
    try {
      val now = System.currentTimeMillis()
      val root = JSONObject()
      for ((k, v) in oneTimeAppAllowsMap.entries.toList()) {
        if (v > now) root.put(k, v) else oneTimeAppAllowsMap.remove(k)
      }
      ctx.applicationContext
        .getSharedPreferences(PARENT_TEMP_ALLOWS_PREFS, Context.MODE_PRIVATE)
        .edit()
        .putString("allows_map", root.toString())
        .apply()
    } catch (_: Exception) {}
  }

  fun recordOneTimeAppAllow(childId: Long, packageName: String, untilMs: Long) {
    val pkgKey = packageName.trim().lowercase()
    if (pkgKey.isBlank()) return
    val now = System.currentTimeMillis()
    val canon = try { resolveCanonicalChildId(childId) } catch (_: Exception) { childId }
    for (cid in linkedSetOf(childId, canon)) {
      if (cid <= 0L) continue
      val key = "${cid}_$pkgKey"
      if (untilMs > now) {
        oneTimeAppAllowsMap[key] = untilMs
      } else {
        oneTimeAppAllowsMap.remove(key)
      }
    }
    _oneTimeAppAllowsFlow.value = oneTimeAppAllowsMap.filterValues { it > now }
    persistParentOneTimeAllowsToDisk()
  }

  @Volatile
  private var latestGlobalLockOverride: Pair<Boolean, Long>? = null

  fun setAuthoritativeChildCoreVersion(childId: Long, versionName: String) {
    // Пишем версию СТРОГО в этого ребёнка (и его канонический id), без рассылки
    // в 1L/2L/всех детей — иначе версия одного ребёнка затирает остальных.
    val clean = versionName?.trim().orEmpty()
    if (clean.isBlank() || clean.startsWith("1.") || clean.startsWith("2.")) return
    val canonId = resolveCanonicalChildId(childId)
    for (tid in linkedSetOf(childId, canonId)) {
      if (tid <= 0L) continue
      val prevVer = authoritativeCoreVersionMap[tid]
      if (prevVer.isNullOrBlank() || com.example.util.ApkUpdateInstaller.compareVersions(clean, prevVer) >= 0) {
        authoritativeCoreVersionMap[tid] = clean
      }
      childrenCache[tid]?.let { prev ->
        childrenCache[tid] = prev.copy(updatePending = false)
      }
    }
    _liveChildrenFlow.value = deduplicateChildrenCache()
  }

  fun getAuthoritativeParentToggle(childId: Long): ParentAuthoritativeToggles? {
    val direct = authoritativeParentToggles[childId]
    val alias = idAliasMap[childId]?.let { authoritativeParentToggles[it] }
    return listOfNotNull(direct, alias).maxByOrNull { it.updatedAtMs }
  }

  fun resolveHighestChildVersion(childId: Long, vararg candidates: String?): String {
    // Фактическая версия ребёнка. Версию родителя (BuildConfig) НЕ берём за базу и
    // НЕ выбираем максимум — иначе старая версия ребёнка (Pro.39) никогда не отображается.
    val authVer = authoritativeCoreVersionMap[childId]
      ?: idAliasMap[childId]?.let { authoritativeCoreVersionMap[it] }
      ?: ""
    var best = if (authVer.isNotBlank()) authVer else ""
    for (c in candidates) {
      val norm = c?.trim().orEmpty()
      if (norm.isBlank() || norm.startsWith("1.") || norm.startsWith("2.")) continue
      if (best.isBlank() || com.example.util.ApkUpdateInstaller.compareVersions(norm, best) > 0) {
        best = norm
      }
    }
    val resolved = best.ifBlank { BuildConfig.VERSION_NAME }
    if (resolved != BuildConfig.VERSION_NAME) {
      authoritativeCoreVersionMap[childId] = resolved
    }
    return resolved
  }

  private val appsCache = ConcurrentHashMap<Long, List<AppControlEntity>>()
  private val historyCache = ConcurrentHashMap<Long, MutableList<LocationBreadcrumb>>()
  private val chatCache = ConcurrentHashMap<Long, MutableList<ChatMessageEntity>>()
  private val alertsCache = ConcurrentHashMap<Long, AlertNotificationEntity>()
  private val deletedAlertTimestamps = ConcurrentHashMap.newKeySet<Long>()
  @Volatile
  private var clearedAllAlertsBeforeMs: Long = 0L
  private val screenBlobCache = ConcurrentHashMap<String, String>()
  private val lastScreenPublishByChild = ConcurrentHashMap<Long, Long>()

  private val _liveChildrenFlow = MutableStateFlow<List<ChildProfileEntity>>(emptyList())
  val liveChildrenFlow: StateFlow<List<ChildProfileEntity>> = _liveChildrenFlow.asStateFlow()

  // Pro 16: Честный 3-уровневый порог связи (подтверждено пользователем):
  // 0–3 мин — Онлайн, 3–20 мин — Спящий режим (Doze), > 20 мин — честный Офлайн!
  private const val CHILD_ONLINE_TIMEOUT_MS = 20L * 60L * 1000L
  private const val CHILD_ACTIVE_WINDOW_MS = 3L * 60L * 1000L
  private const val PARENT_PRESENCE_PREFS = "kidsguard_parent_presence_v16"
  private val childLastSeenMs = ConcurrentHashMap<Long, Long>()
  // Хранит статус режима ожидания ребёнка: childId -> Pair(isScreenOffStandby, standbyStatusText)
  private val childStandbyStateMap = ConcurrentHashMap<Long, Pair<Boolean, String>>()
  private val _childOnlineFlow = MutableStateFlow<Map<Long, Boolean>>(emptyMap())
  val childOnlineFlow: StateFlow<Map<Long, Boolean>> = _childOnlineFlow.asStateFlow()
  private val _childLastSeenFlow = MutableStateFlow<Map<Long, Long>>(emptyMap())
  val childLastSeenFlow: StateFlow<Map<Long, Long>> = _childLastSeenFlow.asStateFlow()
  private val presenceExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> }
  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  private val presenceScope = CoroutineScope(Dispatchers.IO.limitedParallelism(4) + SupervisorJob() + presenceExceptionHandler)
  @Volatile
  private var presenceHydratedFromDisk = false

  fun isChildInStandbyScreenOff(childId: Long): Boolean {
    if (childId <= 0L) return false
    val direct = childStandbyStateMap[childId]?.first
    if (direct != null) return direct
    val canon = try { resolveCanonicalChildId(childId) } catch (_: Exception) { childId }
    if (childStandbyStateMap[canon]?.first == true) return true
    // Если последний пульс старше 5 минут, но младше 45 минут — это также спящий/Doze режим
    val last = getChildLastSeenMs(childId)
    if (last > 0L) {
      val age = System.currentTimeMillis() - last
      if (age in (CHILD_ACTIVE_WINDOW_MS + 1L)..CHILD_ONLINE_TIMEOUT_MS) return true
    }
    return false
  }

  fun getChildStandbyDescription(childId: Long): String {
    if (childId <= 0L) return ""
    val direct = childStandbyStateMap[childId]?.second
    if (!direct.isNullOrBlank()) return direct
    val canon = try { resolveCanonicalChildId(childId) } catch (_: Exception) { childId }
    return childStandbyStateMap[canon]?.second.orEmpty()
  }

  fun getChildLastSeenMs(childId: Long): Long {
    if (childId <= 0L) return 0L
    return childLastSeenMs[childId]
      ?: idAliasMap[childId]?.let { childLastSeenMs[it] }
      ?: childrenCache[childId]?.let { c -> idAliasMap[c.id]?.let { childLastSeenMs[it] } }
      ?: 0L
  }

  fun hydrateParentPresenceFromDisk(context: Context?) {
    if (context == null || presenceHydratedFromDisk) return
    presenceHydratedFromDisk = true
    try {
      val prefs = context.applicationContext.getSharedPreferences(PARENT_PRESENCE_PREFS, Context.MODE_PRIVATE)
      val raw = prefs.getString("presence_map", "").orEmpty()
      if (raw.isBlank()) return
      val root = JSONObject(raw)
      val now = System.currentTimeMillis()
      val keys = root.keys()
      var restoredAny = false
      while (keys.hasNext()) {
        val k = keys.next()
        val cid = k.toLongOrNull() ?: continue
        val obj = root.optJSONObject(k) ?: continue
        val lastMs = obj.optLong("lastSeenMs", 0L)
        if (lastMs > 0L && (now - lastMs) <= CHILD_ONLINE_TIMEOUT_MS) {
          val existing = childLastSeenMs[cid] ?: 0L
          if (lastMs > existing) {
            childLastSeenMs[cid] = lastMs
          }
          val standby = obj.optBoolean("standby", false)
          val desc = obj.optString("standbyDesc", "")
          if (!childStandbyStateMap.containsKey(cid)) {
            childStandbyStateMap[cid] = Pair(standby, desc)
          }
          restoredAny = true
        }
      }
      if (restoredAny) {
        recomputeChildPresence()
      }
    } catch (_: Exception) {}
  }

  private fun persistParentPresenceToDisk(context: Context?) {
    val ctx = context ?: DirectP2pSocketEngine.appContext ?: return
    if (DirectP2pSocketEngine.currentRole == "CHILD") return
    try {
      val root = JSONObject()
      for ((cid, lastMs) in childLastSeenMs) {
        if (cid <= 0L || lastMs <= 0L) continue
        val st = childStandbyStateMap[cid]
        root.put(
          cid.toString(),
          JSONObject().apply {
            put("lastSeenMs", lastMs)
            put("standby", st?.first == true)
            put("standbyDesc", st?.second.orEmpty())
          }
        )
      }
      ctx.applicationContext
        .getSharedPreferences(PARENT_PRESENCE_PREFS, Context.MODE_PRIVATE)
        .edit()
        .putString("presence_map", root.toString())
        .apply()
    } catch (_: Exception) {}
  }

  /**
   * Применяет авторитетный облачный снимок присутствия из Firebase Firestore (с серверным временем)
   * к состоянию родителя — минуя фильтры устаревших MQTT-пакетов!
   */
  fun applyFirestoreCloudPresence(
    context: Context,
    childId: Long,
    pairingCode: String,
    lastSeenMs: Long,
    screenInteractive: Boolean,
    standbyDesc: String,
    activeAppName: String,
    batteryLevel: Int,
    appVersion: String,
    cloudIsDeviceLocked: Boolean? = null,
    cloudLockUpdatedAtMs: Long = 0L,
    cloudLockUpdatedByRole: String = "",
    cloudGpsEnabled: Boolean? = null,
    cloudNetworkLocEnabled: Boolean? = null,
    cloudGeoConfigUpdatedAtMs: Long = 0L
  ) {
    if (childId <= 0L || lastSeenMs <= 0L) return
    val canon = try { resolveCanonicalChildId(childId, pairingCode) } catch (_: Exception) { childId }
    val prev = childLastSeenMs[childId] ?: 0L
    val effectiveMs = maxOf(prev, lastSeenMs)
    childLastSeenMs[childId] = effectiveMs
    if (canon > 0L) childLastSeenMs[canon] = maxOf(childLastSeenMs[canon] ?: 0L, effectiveMs)

    val standbyInfo = Pair(!screenInteractive, standbyDesc)
    childStandbyStateMap[childId] = standbyInfo
    if (canon > 0L) childStandbyStateMap[canon] = standbyInfo

    // Pro 16 / Pro 28: Многородительская синхронизация блокировки из Firebase Firestore
    // (никогда не откатываем авторитетный тумблер родителя старым child-пульсом с cloudLockUpdatedAtMs == 0L!)
    val now = System.currentTimeMillis()
    if (cloudIsDeviceLocked != null && DirectP2pSocketEngine.currentRole != "CHILD") {
      val inLocalGrace = now < (lockToggleGraceUntilMs[childId] ?: 0L) || now < (lockToggleGraceUntilMs[canon] ?: 0L)
      val currentAuth = authoritativeLockState[childId] ?: authoritativeLockState[canon]
      val currentAuthTs = currentAuth?.second ?: 0L
      val incomingTs = if (cloudLockUpdatedAtMs > 0L) cloudLockUpdatedAtMs else if (currentAuth == null) lastSeenMs else 0L
      val isNewerOrFirst = currentAuth == null || (incomingTs > 0L && incomingTs > currentAuthTs) ||
        (cloudLockUpdatedByRole == "CHILD" && incomingTs > 0L && incomingTs >= currentAuthTs && currentAuth.first != cloudIsDeviceLocked)
      if (!inLocalGrace && isNewerOrFirst) {
        setLocalAuthoritativeLock(childId, cloudIsDeviceLocked, incomingTs.coerceAtLeast(1L))
        persistParentLocalLockToRoomAsync(childId, cloudIsDeviceLocked)
      }
    }

    // Pro 17 / Pro 28: Многородительская синхронизация режимов геолокации (GPS + Сеть/Вышки) из Firestore
    // без отката тумблеров родителя дефолтным пакетом ребёнка (cloudGeoConfigUpdatedAtMs == 0L)!
    if ((cloudGpsEnabled != null || cloudNetworkLocEnabled != null) && DirectP2pSocketEngine.currentRole != "CHILD") {
      val inGeoGrace = now < (geoToggleGraceUntilMs[childId] ?: 0L) || now < (geoToggleGraceUntilMs[canon] ?: 0L)
      val curToggles = authoritativeParentToggles[childId] ?: authoritativeParentToggles[canon]
      val curGeoTs = curToggles?.updatedAtMs ?: 0L
      val incomingGeoTs = if (cloudGeoConfigUpdatedAtMs > 0L) cloudGeoConfigUpdatedAtMs else if (curToggles == null) lastSeenMs else 0L
      if (!inGeoGrace && (curToggles == null || (incomingGeoTs > 0L && incomingGeoTs > curGeoTs))) {
        setAuthoritativeParentToggle(
          childId = childId,
          gpsTrackingEnabled = cloudGpsEnabled,
          networkLocationEnabled = cloudNetworkLocEnabled
        )
        persistParentLocalGeoConfigToRoomAsync(childId, cloudGpsEnabled, cloudNetworkLocEnabled)
      }
    }

    val existingChild = childrenCache[childId] ?: childrenCache[canon]
    if (existingChild != null) {
      val updated = existingChild.copy(
        batteryLevel = if (batteryLevel in 1..100) batteryLevel else existingChild.batteryLevel,
        appVersion = if (appVersion.isNotBlank()) normalizeAppVersion(appVersion) else existingChild.appVersion
      )
      if (updated != existingChild) {
        childrenCache[existingChild.id] = updated
        _liveChildrenFlow.value = childrenCache.values.sortedBy { it.id }
      }
    }
    if (activeAppName.isNotBlank() && DirectP2pSocketEngine.getLatestDirectFrameForChild(childId) == null) {
      DirectP2pSocketEngine.updateActiveAppLabelOnly(childId, activeAppName)
    }
    recomputeChildPresence()
    persistParentPresenceToDisk(context)
  }

  internal fun computePresenceTickerDelayMs(
    isChildRole: Boolean,
    hasTrackedChildren: Boolean,
    hasActiveTyping: Boolean
  ): Long {
    return when {
      isChildRole && !hasActiveTyping -> 120_000L
      isChildRole -> 5_000L
      !hasTrackedChildren && !hasActiveTyping -> 30_000L
      else -> 3_000L
    }
  }

  init {
    presenceScope.launch {
      while (isActive) {
        val isChild = DirectP2pSocketEngine.currentRole == "CHILD"
        val hasTracked = childLastSeenMs.isNotEmpty()
        val hasTyping = typingExpiryMap.isNotEmpty()
        delay(computePresenceTickerDelayMs(isChild, hasTracked, hasTyping))
        if (!isChild && hasTracked) {
          recomputeChildPresence()
        }
        if (hasTyping) {
          cleanupExpiredTypingIndicators()
        }
      }
    }
  }

  private fun markChildSeen(childId: Long) {
    if (childId <= 0L) return
    val now = System.currentTimeMillis()
    childLastSeenMs[childId] = now
    try {
      val canon = resolveCanonicalChildId(childId)
      if (canon > 0L) childLastSeenMs[canon] = now
    } catch (_: Exception) {
    }
    recomputeChildPresence()
    persistParentPresenceToDisk(DirectP2pSocketEngine.appContext)
  }

  fun markChildOfflineImmediate(childId: Long) {
    if (childId <= 0L) return
    childLastSeenMs.remove(childId)
    val canon = try { resolveCanonicalChildId(childId) } catch (_: Exception) { childId }
    if (canon > 0L) childLastSeenMs.remove(canon)
    DirectP2pSocketEngine.clearDirectFrameForChild(childId)
    if (canon > 0L && canon != childId) {
      DirectP2pSocketEngine.clearDirectFrameForChild(canon)
    }
    val updated = HashMap(_childOnlineFlow.value)
    updated[childId] = false
    if (canon > 0L) updated[canon] = false
    _childOnlineFlow.value = updated
    _childLastSeenFlow.value = HashMap(childLastSeenMs)
  }

  fun isChildOnline(childId: Long): Boolean {
    if (childId <= 0L) return false
    val last = getChildLastSeenMs(childId)
    if (last <= 0L) return false
    return System.currentTimeMillis() - last <= CHILD_ONLINE_TIMEOUT_MS
  }

  private fun recomputeChildPresence() {
    val now = System.currentTimeMillis()
    val snapshot = HashMap<Long, Boolean>()
    val seenSnap = HashMap<Long, Long>()
    for ((id, last) in childLastSeenMs) {
      seenSnap[id] = last
      if (now - last <= CHILD_ONLINE_TIMEOUT_MS) {
        snapshot[id] = true
      } else {
        snapshot[id] = false
      }
    }
    if (seenSnap != _childLastSeenFlow.value) {
      _childLastSeenFlow.value = seenSnap
    }
    if (snapshot != _childOnlineFlow.value) {
      for ((id, on) in snapshot) {
        if (_childOnlineFlow.value[id] == true && !on) {
          // Ребёнок ушёл оффлайн — стираем старый кадр экрана.
          DirectP2pSocketEngine.clearDirectFrameForChild(id)
          if (DirectP2pSocketEngine.currentRole == "PARENT") {
            try {
              val lastSeen = childLastSeenMs[id] ?: 0L
              val ageSec = if (lastSeen > 0L) ((now - lastSeen) / 1000L).coerceAtLeast(0L) else -1L
              val fbHealth = FirestoreCloudBridge.xiaomiHealthByChildFlow.value[id]
              val fbAgeSec = if (fbHealth != null && fbHealth.lastSeenServerMs > 0L) {
                ((now - fbHealth.lastSeenServerMs) / 1000L).coerceAtLeast(0L)
              } else -1L
              val p2pSt = DirectP2pSocketEngine.status.value
              val wanSummary = DirectP2pSocketEngine.getConnectedChildWanSummary()
              val fbDesc = if (fbHealth != null) {
                "Firebase=${if (fbAgeSec >= 0L) "${fbAgeSec}с назад" else "нет"} (${fbHealth.deviceState}, сеть=${fbHealth.networkType}, exit=${fbHealth.lastExitReasonCode})"
              } else {
                "Firebase=нет данных"
              }
              com.example.util.DeviceControlDebugger.logEvent(
                action = "СТАТУС_ОФЛАЙН",
                details = "Ребёнок #$id перешёл в ОФЛАЙН (последний пакет ${if (ageSec >= 0L) "${ageSec}с" else "?"} назад) | $fbDesc | Каналы=$wanSummary | LAN=${if (p2pSt.isLanSocketConnected) "ДА" else "НЕТ"}",
                status = "WARNING",
                source = "PARENT"
              )
            } catch (_: Exception) {}
          }
        }
      }
      _childOnlineFlow.value = snapshot
    }
  }

  private val _contentRulesFlow = MutableStateFlow<List<com.example.data.model.ContentRuleEntity>>(emptyList())
  val contentRulesFlow: StateFlow<List<com.example.data.model.ContentRuleEntity>> = _contentRulesFlow.asStateFlow()

  private val _incomingChatsFlow = MutableSharedFlow<ChatMessageEntity>(extraBufferCapacity = 64)
  val incomingChatsFlow: SharedFlow<ChatMessageEntity> = _incomingChatsFlow.asSharedFlow()

  // WhatsApp-style read receipts (childId, readerRole: "CHILD" or "PARENT")
  private val _chatReadReceiptsFlow = MutableSharedFlow<Pair<Long, String>>(extraBufferCapacity = 64)
  val chatReadReceiptsFlow: SharedFlow<Pair<Long, String>> = _chatReadReceiptsFlow.asSharedFlow()

  // WhatsApp-style live typing indicator: key = "${childId}_${senderRole}" -> expiresAtMs
  private val typingExpiryMap = ConcurrentHashMap<String, Long>()
  private val _chatTypingFlow = MutableStateFlow<Map<String, Long>>(emptyMap())
  val chatTypingFlow: StateFlow<Map<String, Long>> = _chatTypingFlow.asStateFlow()

  // Синхронизированная очистка чата: childId -> clearedAtMs, плюс поток событий (childId, clearedAtMs, clearPc)
  private val chatClearedAtMap = ConcurrentHashMap<Long, Long>()
  private val _chatClearedFlow = MutableSharedFlow<Triple<Long, Long, Boolean>>(extraBufferCapacity = 32)
  val chatClearedFlow: SharedFlow<Triple<Long, Long, Boolean>> = _chatClearedFlow.asSharedFlow()

  fun getChatClearedAt(childId: Long): Long {
    val canonical = resolveCanonicalChildId(if (childId > 0L) childId else 1L)
    return maxOf(chatClearedAtMap[canonical] ?: 0L, chatClearedAtMap[childId] ?: 0L, chatClearedAtMap[0L] ?: 0L)
  }

  fun recordChatClearedLocally(childId: Long, clearedAtMs: Long) {
    val canonical = resolveCanonicalChildId(if (childId > 0L) childId else 1L)
    val prev = chatClearedAtMap[canonical] ?: 0L
    if (clearedAtMs > prev) {
      chatClearedAtMap[canonical] = clearedAtMs
    }
    if (childId > 0L && clearedAtMs > (chatClearedAtMap[childId] ?: 0L)) {
      chatClearedAtMap[childId] = clearedAtMs
    }
    for (targetCid in linkedSetOf(canonical, childId)) {
      chatCache[targetCid]?.let { list ->
        synchronized(list) {
          list.removeAll { it.timestamp <= clearedAtMs }
        }
      }
    }
  }

  private fun cleanupExpiredTypingIndicators() {
    val now = System.currentTimeMillis()
    var changed = false
    val iter = typingExpiryMap.entries.iterator()
    while (iter.hasNext()) {
      val entry = iter.next()
      if (entry.value <= now) {
        iter.remove()
        changed = true
      }
    }
    if (changed) {
      _chatTypingFlow.value = HashMap(typingExpiryMap)
    }
  }

  fun isRemotePartyTyping(childId: Long, remoteRole: String): Boolean {
    val now = System.currentTimeMillis()
    val canonId = resolveCanonicalChildId(childId)
    val directExp = typingExpiryMap["${childId}_${remoteRole.uppercase()}"] ?: 0L
    val canonExp = typingExpiryMap["${canonId}_${remoteRole.uppercase()}"] ?: 0L
    val anyExp = typingExpiryMap["ANY_${remoteRole.uppercase()}"] ?: 0L
    return maxOf(directExp, canonExp, anyExp) > now
  }

  private val _incomingAlertsFlow = MutableSharedFlow<AlertNotificationEntity>(extraBufferCapacity = 64)
  val incomingAlertsFlow: SharedFlow<AlertNotificationEntity> = _incomingAlertsFlow.asSharedFlow()

  fun isRealCustomChildName(name: String?): Boolean {
    val clean = name?.trim().orEmpty()
    return clean.isNotBlank() &&
      !clean.startsWith("Ребёнок #", ignoreCase = true) &&
      !clean.startsWith("Ребенок #", ignoreCase = true) &&
      !clean.equals("Ребёнок", ignoreCase = true) &&
      !clean.equals("Ребенок", ignoreCase = true) &&
      !clean.equals("test", ignoreCase = true)
  }

  fun deduplicateChildrenCache(): List<ChildProfileEntity> {
    val snapshot = childrenCache.values.toList()
    if (snapshot.size <= 1) {
      return snapshot.sortedBy { it.id }
    }
    // Group duplicates STRICTLY by normalized 6-digit pairingCode (NEVER by name alone when pairingCode differs!)
    val canonicalById = LinkedHashMap<Long, ChildProfileEntity>()
    for (item in snapshot.sortedBy { it.id }) {
      val codeClean = item.pairingCode.replace("-", "").replace(" ", "").uppercase()
      val realName = isRealCustomChildName(item.name)

      val existingEntry = canonicalById.entries.firstOrNull { (_, c) ->
        val cCode = c.pairingCode.replace("-", "").replace(" ", "").uppercase()
        codeClean.length >= 6 && cCode == codeClean
      }

      if (existingEntry == null) {
        canonicalById[item.id] = item
      } else {
        val canonId = existingEntry.key
        val prev = existingEntry.value
        idAliasMap[item.id] = canonId
        idAliasMap[canonId] = item.id
        val merged = prev.copy(
          name = if (realName) item.name else prev.name,
          age = if (item.age != 10 && item.age > 0) item.age else prev.age,
          deviceModel = if (item.isPaired && !item.deviceModel.contains("Ожидание", ignoreCase = true)) item.deviceModel else prev.deviceModel,
          pairingCode = if (item.pairingCode.isNotBlank() && item.isPaired) item.pairingCode else prev.pairingCode.ifBlank { item.pairingCode },
          isPaired = prev.isPaired || item.isPaired,
          batteryLevel = if (item.batteryLevel in 1..100) item.batteryLevel else prev.batteryLevel,
          lastLocationLat = if (item.lastLocationLat != 0.0) item.lastLocationLat else prev.lastLocationLat,
          lastLocationLng = if (item.lastLocationLng != 0.0) item.lastLocationLng else prev.lastLocationLng,
          lastLocationAddress = if (item.lastLocationLat != 0.0) item.lastLocationAddress else prev.lastLocationAddress,
          lastLocationTime = maxOf(prev.lastLocationTime, item.lastLocationTime),
          appVersion = if (com.example.util.ApkUpdateInstaller.compareVersions(item.appVersion, prev.appVersion) >= 0) item.appVersion else prev.appVersion
        )
        canonicalById[canonId] = merged
        childrenCache[canonId] = merged
        if (item.id != canonId) {
          childrenCache.remove(item.id)
        }
      }
    }
    return canonicalById.values.sortedBy { it.id }
  }

  fun resolveCanonicalChildId(rawId: Long, pairingCode: String = "", childName: String = ""): Long {
    val cleanCode = pairingCode.replace("-", "").replace(" ", "").uppercase()
    if (cleanCode.length >= 6) {
      val matched = childrenCache.values.firstOrNull {
        it.pairingCode.replace("-", "").replace(" ", "").uppercase() == cleanCode
      }
      if (matched != null) {
        if (rawId > 0L && rawId != matched.id) {
          idAliasMap[rawId] = matched.id
          idAliasMap[matched.id] = rawId
        }
        return matched.id
      }
    }
    if (rawId > 0L) {
      if (childrenCache.containsKey(rawId)) return rawId
      idAliasMap[rawId]?.let { mapped ->
        if (childrenCache.containsKey(mapped)) return mapped
      }
    }
    if (childrenCache.size == 1) {
      return childrenCache.keys.first()
    }
    return if (rawId > 0L) rawId else 1L
  }

  fun setAuthoritativeParentToggle(
    childId: Long,
    allowMobileData: Boolean? = null,
    gpsTrackingEnabled: Boolean? = null,
    networkLocationEnabled: Boolean? = null,
    studyModeActive: Boolean? = null,
    dailyScreenLimitMinutes: Int? = null
  ) {
    val targetId = if (childId > 0L) childId else 1L
    val canonId = resolveCanonicalChildId(targetId)
    val now = System.currentTimeMillis()
    for (tid in linkedSetOf(targetId, canonId)) {
      if (tid <= 0L) continue
      val prev = authoritativeParentToggles[tid] ?: ParentAuthoritativeToggles()
      authoritativeParentToggles[tid] = prev.copy(
        allowMobileData = allowMobileData ?: prev.allowMobileData,
        gpsTrackingEnabled = gpsTrackingEnabled ?: prev.gpsTrackingEnabled,
        networkLocationEnabled = networkLocationEnabled ?: prev.networkLocationEnabled,
        studyModeActive = studyModeActive ?: prev.studyModeActive,
        dailyScreenLimitMinutes = dailyScreenLimitMinutes ?: prev.dailyScreenLimitMinutes,
        updatedAtMs = now
      )
      childrenCache[tid]?.let { existing ->
        childrenCache[tid] = existing.copy(
          allowMobileData = allowMobileData ?: existing.allowMobileData,
          gpsTrackingEnabled = gpsTrackingEnabled ?: existing.gpsTrackingEnabled,
          networkLocationEnabled = networkLocationEnabled ?: existing.networkLocationEnabled,
          studyModeActive = studyModeActive ?: existing.studyModeActive,
          dailyScreenLimitMinutes = dailyScreenLimitMinutes ?: existing.dailyScreenLimitMinutes
        )
      }
    }
    _liveChildrenFlow.value = deduplicateChildrenCache()
  }

  fun getAuthoritativeLock(childId: Long): Pair<Boolean, Long>? {
    val direct = authoritativeLockState[childId]
    val alias = idAliasMap[childId]?.let { authoritativeLockState[it] }
    val bestSpecific = listOfNotNull(direct, alias).maxByOrNull { it.second }
    // Pro 28: Глобальный оверрайд блокировки применяем ТОЛЬКО если в семье 1 ребёнок,
    // чтобы блокировка Ребёнка #1 никогда не блокировала Ребёнка #2!
    val global = if (childrenCache.size <= 1) latestGlobalLockOverride else null
    if (bestSpecific != null && global != null) {
      return if (global.second >= bestSpecific.second) global else bestSpecific
    }
    return bestSpecific ?: global
  }

  fun getAllCachedChildren(): List<ChildProfileEntity> = childrenCache.values.toList()

  fun getCachedChild(childId: Long): ChildProfileEntity? {
    childrenCache[childId]?.let { return it }
    val alias = idAliasMap[childId]
    if (alias != null) {
      childrenCache[alias]?.let { return it }
    }
    if (childrenCache.size == 1) return childrenCache.values.firstOrNull()
    return null
  }

  data class ChildPermissionsTelemetry(
    val a11y: Boolean = true,
    val a11yStuckInSystem: Boolean = false,
    val waitingForFirstUnlock: Boolean = false,
    val isXiaomi: Boolean = false,
    val gps: Boolean = true,
    val installUpdates: Boolean = true,
    val liveStream: Boolean = true,
    val usageStats: Boolean = true,
    val overlay: Boolean = true,
    val deviceAdmin: Boolean = true,
    val batteryOpt: Boolean = true,
    val grantedCount: Int = 8,
    val totalCount: Int = 8,
    val actualLockActive: Boolean = false,
    val persistedLocked: Boolean = false,
    val lockUpdatedAtMs: Long = 0L,
    val protectSettings: Boolean = true,
    val allowLocalPinUnlock: Boolean = true,
    val a11yTamperShield: Boolean = true,
    val dohBlockEnabled: Boolean = true,
    val shadeGuardEnabled: Boolean = true,
    val dnsFilterEnabled: Boolean = true,
    val updatedAtMs: Long = 0L
  )

  private val _childPermissionsFlow = MutableStateFlow<Map<Long, ChildPermissionsTelemetry>>(emptyMap())
  val childPermissionsFlow: StateFlow<Map<Long, ChildPermissionsTelemetry>> = _childPermissionsFlow.asStateFlow()

  /**
   * Pro 19: Безопасное слияние пакета permissionsStatus.
   * Если старая версия ребёнка (например Pro 18) шлёт CHILD_STATE без поля `actualLockActive`,
   * сохраняем предыдущее подтверждённое значение вместо сброса в false!
   */
  internal fun mergePermissionsTelemetry(
    prev: ChildPermissionsTelemetry?,
    permObj: JSONObject,
    nowMs: Long = System.currentTimeMillis()
  ): ChildPermissionsTelemetry {
    val a11y = permObj.optBoolean("a11y", prev?.a11y ?: true)
    val a11yStuckInSystem = permObj.optBoolean("a11yStuckInSystem", prev?.a11yStuckInSystem ?: false)
    val waitingForFirstUnlock = permObj.optBoolean("waitingForFirstUnlock", prev?.waitingForFirstUnlock ?: false)
    val isXiaomi = permObj.optBoolean("isXiaomi", prev?.isXiaomi ?: false)
    val gps = permObj.optBoolean("gps", prev?.gps ?: true)
    val installUpdates = permObj.optBoolean("installUpdates", prev?.installUpdates ?: true)
    val liveStream = permObj.optBoolean("liveStream", prev?.liveStream ?: true)
    val usageStats = permObj.optBoolean("usageStats", prev?.usageStats ?: true)
    val overlay = permObj.optBoolean("overlay", prev?.overlay ?: true)
    val deviceAdmin = permObj.optBoolean("deviceAdmin", prev?.deviceAdmin ?: true)
    val batteryOpt = permObj.optBoolean("batteryOpt", prev?.batteryOpt ?: true)
    val list = listOf(a11y, gps, installUpdates, liveStream, usageStats, overlay, deviceAdmin, batteryOpt)
    return ChildPermissionsTelemetry(
      a11y = a11y,
      a11yStuckInSystem = a11yStuckInSystem,
      waitingForFirstUnlock = waitingForFirstUnlock,
      isXiaomi = isXiaomi,
      gps = gps,
      installUpdates = installUpdates,
      liveStream = liveStream,
      usageStats = usageStats,
      overlay = overlay,
      deviceAdmin = deviceAdmin,
      batteryOpt = batteryOpt,
      grantedCount = permObj.optInt("grantedCount", list.count { it }),
      totalCount = permObj.optInt("totalCount", 8),
      actualLockActive = if (permObj.has("actualLockActive")) permObj.optBoolean("actualLockActive", false) else (prev?.actualLockActive ?: false),
      persistedLocked = if (permObj.has("persistedLocked")) permObj.optBoolean("persistedLocked", false) else (prev?.persistedLocked ?: false),
      lockUpdatedAtMs = if (permObj.has("lockUpdatedAtMs")) permObj.optLong("lockUpdatedAtMs", 0L) else (prev?.lockUpdatedAtMs ?: 0L),
      protectSettings = if (permObj.has("protectSettings")) permObj.optBoolean("protectSettings", true) else (prev?.protectSettings ?: true),
      allowLocalPinUnlock = if (permObj.has("allowLocalPinUnlock")) permObj.optBoolean("allowLocalPinUnlock", true) else (prev?.allowLocalPinUnlock ?: true),
      a11yTamperShield = if (permObj.has("a11yTamperShield")) permObj.optBoolean("a11yTamperShield", true) else (prev?.a11yTamperShield ?: true),
      dohBlockEnabled = if (permObj.has("dohBlockEnabled")) permObj.optBoolean("dohBlockEnabled", true) else (prev?.dohBlockEnabled ?: true),
      shadeGuardEnabled = if (permObj.has("shadeGuardEnabled")) permObj.optBoolean("shadeGuardEnabled", true) else (prev?.shadeGuardEnabled ?: true),
      dnsFilterEnabled = if (permObj.has("dnsFilterEnabled")) permObj.optBoolean("dnsFilterEnabled", true) else (prev?.dnsFilterEnabled ?: true),
      updatedAtMs = nowMs
    )
  }

  private fun parseAndStorePermissionsTelemetry(childId: Long, rawId: Long, permObj: JSONObject?) {
    if (permObj == null || childId <= 0L) return
    val currentMap = _childPermissionsFlow.value
    val prev = currentMap[childId] ?: (if (rawId > 0L) currentMap[rawId] else null)
    val telemetry = mergePermissionsTelemetry(prev, permObj, System.currentTimeMillis())
    val next = HashMap(currentMap)
    next[childId] = telemetry
    if (rawId > 0L) next[rawId] = telemetry
    _childPermissionsFlow.value = next
  }

  fun getChildPermissions(childId: Long): ChildPermissionsTelemetry? {
    val map = _childPermissionsFlow.value
    return map[childId] ?: idAliasMap[childId]?.let { map[it] } ?: map.values.firstOrNull()
  }

  fun isInLockToggleGrace(childId: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
    if (childId <= 0L) return false
    val alias = idAliasMap[childId]
    val untilDirect = lockToggleGraceUntilMs[childId] ?: 0L
    val untilAlias = if (alias != null) (lockToggleGraceUntilMs[alias] ?: 0L) else 0L
    return nowMs < maxOf(untilDirect, untilAlias)
  }

  /**
   * Pro 19: Честная диагностика «Замок не активен на экране ребёнка» БЕЗ ложных срабатываний.
   * Не поднимаем красную тревогу, если:
   * - родитель только что включил замок (идёт 20-секундное окно доставки команды),
   * - последний пакет permissionsStatus пришёл ДО момента включения блокировки (устаревшие данные до команды LOCK).
   */
  internal fun shouldShowLockBypassWarning(
    waitingForUnlockAfterReboot: Boolean,
    isLocked: Boolean,
    childIsOnline: Boolean,
    actualLockActive: Boolean,
    inLockToggleGrace: Boolean,
    permsUpdatedAtMs: Long,
    authoritativeLockUpdatedAtMs: Long,
    nowMs: Long = System.currentTimeMillis(),
    confirmGraceMs: Long = 20_000L
  ): Boolean {
    if (waitingForUnlockAfterReboot || !isLocked || !childIsOnline || actualLockActive) {
      return false
    }
    if (inLockToggleGrace) return false
    if (authoritativeLockUpdatedAtMs > 0L) {
      val sinceLockMs = nowMs - authoritativeLockUpdatedAtMs
      if (sinceLockMs in 0L until confirmGraceMs) return false
      if (permsUpdatedAtMs in 1L until authoritativeLockUpdatedAtMs) return false
    }
    return true
  }

  /**
   * Возвращает актуальный 6-значный код привязки:
   * - На телефоне РЕБЁНКА приоритет у BootPrefs, кэша профиля и Room DB (чтобы после обновления APK
   *   фоновый сервис мгновенно находил код без открытия главного окна приложения!).
   * - На телефоне РОДИТЕЛЯ берётся из профиля ребёнка в childrenCache.
   */
  fun resolveAuthoritativePairingCode(childId: Long): String {
    val ctx = DirectP2pSocketEngine.appContext
    if (DirectP2pSocketEngine.currentRole == "CHILD") {
      val bootCode = com.example.util.BootPrefs.getPairingCode(ctx)
      if (bootCode.length >= 6) return bootCode
    }
    val cachedCode = getCachedChild(childId)?.pairingCode?.trim().orEmpty()
    if (cachedCode.length >= 6) {
      if (DirectP2pSocketEngine.currentRole == "CHILD" && ctx != null) {
        com.example.util.BootPrefs.savePairingCode(ctx, cachedCode)
      }
      return cachedCode
    }
    if (ctx != null) {
      try {
        val dbChild = kotlinx.coroutines.runBlocking(Dispatchers.IO) {
          val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
          val cfg = dao.getFamilyConfigOnce()
          val all = dao.getAllChildrenOnce()
          val boundId = cfg?.thisDeviceChildId?.takeIf { it > 0L }
            ?: cfg?.currentActiveChildId?.takeIf { it > 0L }
            ?: childId
          all.firstOrNull { it.id == boundId && it.pairingCode.trim().length >= 6 }
            ?: all.firstOrNull { it.isPaired && it.pairingCode.trim().length >= 6 }
            ?: dao.getChildByIdOnce(childId)
            ?: all.firstOrNull()
        }
        val dbCode = dbChild?.pairingCode?.trim().orEmpty()
        if (dbCode.length >= 6 && dbChild != null) {
          childrenCache[dbChild.id] = dbChild
          if (DirectP2pSocketEngine.currentRole == "CHILD") {
            com.example.util.BootPrefs.savePairingCode(ctx, dbCode)
          }
          return dbCode
        }
      } catch (_: Exception) {}
    }
    return cachedCode
  }

  /**
   * Мгновенно обновляет или заменяет профиль ребёнка в оперативном кэше релея (при редактировании
   * имени, возраста, лимита или смене 6-значного кода).
   */
  fun replaceCachedChildProfile(child: ChildProfileEntity) {
    childrenCache[child.id] = child
    if (DirectP2pSocketEngine.currentRole == "CHILD" && child.pairingCode.isNotBlank()) {
      DirectP2pSocketEngine.updateBoundPairingCode(child.pairingCode)
      DirectP2pSocketEngine.appContext?.let { ctx ->
        com.example.util.BootPrefs.savePairingCode(ctx, child.pairingCode)
      }
    }
    _liveChildrenFlow.value = deduplicateChildrenCache()
  }

  fun mergeOfflineBreadcrumbs(childId: Long, crumbs: List<LocationBreadcrumb>) {
    val resolvedId = resolveCanonicalChildId(childId)
    if (resolvedId <= 0L || crumbs.isEmpty()) return
    val cutoff24h = System.currentTimeMillis() - 24L * 3600L * 1000L
    val list = historyCache.getOrPut(resolvedId) { mutableListOf() }
    synchronized(list) {
      for (c in crumbs) {
        if (c.timestamp >= cutoff24h && list.none { kotlin.math.abs(it.timestamp - c.timestamp) < 2000L }) {
          list.add(c)
        }
      }
      list.sortBy { it.timestamp }
    }
  }

  fun setLocalAuthoritativeLock(childId: Long, locked: Boolean, ts: Long = System.currentTimeMillis()) {
    val targetId = if (childId > 0L) childId else 1L
    val now = System.currentTimeMillis()
    val effectiveTs = if (ts > 0L) ts else now
    val pair = Pair(locked, effectiveTs)
    latestGlobalLockOverride = pair
    val aliasId = idAliasMap[targetId]
    val allTargets = linkedSetOf(targetId).apply {
      if (aliasId != null && aliasId > 0L) add(aliasId)
      if (childrenCache.size <= 1) {
        add(1L)
        add(2L)
        addAll(childrenCache.keys)
      }
    }
    for (tid in allTargets) {
      authoritativeLockState[tid] = pair
      lockToggleGraceUntilMs[tid] = now + 20_000L
    }
    val cachedProfile = childrenCache[targetId] ?: (if (aliasId != null) childrenCache[aliasId] else null) ?: childrenCache.values.firstOrNull()
    cachedProfile?.let { prev ->
      childrenCache[prev.id] = prev.copy(isDeviceLocked = locked)
      _liveChildrenFlow.value = deduplicateChildrenCache()
    }
  }

  /**
   * Защита от ложных самопроизвольных блокировок:
   * - Включаем `isDeviceLocked` в фоновый `PARENT_POLICY_SYNC` ТОЛЬКО если на этом телефоне родителя
   *   есть подтверждённый `authLock` с реальной меткой времени (никогда не штампуем `now` для старого кэша Room!).
   */
  internal fun shouldIncludeLockStateInParentPolicySync(authLock: Pair<Boolean, Long>?): Boolean {
    return authLock != null && authLock.second > 0L
  }

  /**
   * Защита ребёнка от старого retained `LOCK_STATE=true` (например, с резервного брокера, который
   * пропустил UNLOCK) и от повторного применения пакета с тем же/устаревшим timestamp.
   */
  internal fun shouldApplyIncomingLockState(
    incomingLocked: Boolean,
    incomingTs: Long,
    localLocked: Boolean,
    localLockTs: Long,
    nowMs: Long
  ): Boolean {
    if (incomingTs <= 0L) return false
    // Если локально уже есть история LOCK/UNLOCK:
    // - Переход false -> true (новая блокировка) принимаем ТОЛЬКО при строго более свежем timestamp!
    // - Разблокировка (false) или повтор того же статуса допускает >= localLockTs.
    if (localLockTs > 0L) {
      return if (incomingLocked && !localLocked) {
        incomingTs > localLockTs
      } else {
        incomingTs >= localLockTs
      }
    }
    // Если локальной истории блокировок нет (свежая установка / очистка данных),
    // не даём древнему retained LOCK_STATE=true старше 10 минут внезапно заблокировать телефон.
    if (incomingLocked && (nowMs - incomingTs) > 10L * 60_000L) {
      return false
    }
    return true
  }

  private val lastStaleLockScrubMs = ConcurrentHashMap<Long, Long>()

  /**
   * Сверка кнопки блокировки на телефоне РОДИТЕЛЯ по живому ответу CHILD_PONG:
   * - Если второй родитель разблокировал (или заблокировал) ребёнка, либо ребёнок ввёл PIN,
   *   живой CHILD_PONG приносит актуальный `persistedLocked` и `lockUpdatedAtMs`.
   * - Обновляем статус у родителя, если нет активного 20-секундного grace-окна свежего клика
   *   и метка ребёнка строго новее локального `parentAuthLockTs` (или локальной метки вообще не было).
   */
  internal fun shouldReconcileParentLockFromChildPong(
    isParentRole: Boolean,
    isLivePong: Boolean,
    inLocalToggleGrace: Boolean,
    childReportedLocked: Boolean,
    childLockUpdatedAtMs: Long,
    parentCurrentLocked: Boolean?,
    parentAuthLockTs: Long
  ): Boolean {
    if (!isParentRole || !isLivePong || inLocalToggleGrace) return false
    if (parentCurrentLocked == childReportedLocked) return false
    if (parentAuthLockTs <= 0L) return true
    if (childLockUpdatedAtMs <= 0L) return false
    return childLockUpdatedAtMs > parentAuthLockTs
  }

  /**
   * Защита от отравленного retained `LOCK_STATE=true` на резервном облачном брокере:
   * если ребёнок получил устаревший `LOCK_STATE=true` (ts <= localLockTs), возвращаем true
   * с троттлингом 10с, чтобы ребёнок сам переписал брокеры своим актуальным `LOCK_STATE=false`.
   */
  internal fun shouldScrubPoisonedBrokerLock(
    isChildRole: Boolean,
    incomingLocked: Boolean,
    currentLocalLocked: Boolean,
    lastScrubMs: Long,
    nowMs: Long,
    minIntervalMs: Long = 10_000L
  ): Boolean {
    if (!isChildRole || !incomingLocked || currentLocalLocked) return false
    return (nowMs - lastScrubMs) >= minIntervalMs
  }

  private fun persistParentLocalLockToRoomAsync(childId: Long, locked: Boolean) {
    val ctx = DirectP2pSocketEngine.appContext ?: return
    if (DirectP2pSocketEngine.currentRole == "CHILD") return
    presenceScope.launch {
      try {
        val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
        dao.setChildDeviceLocked(childId, locked)
      } catch (_: Exception) {}
    }
  }

  private fun persistParentLocalGeoConfigToRoomAsync(
    childId: Long,
    gpsEnabled: Boolean?,
    networkLocEnabled: Boolean?
  ) {
    val ctx = DirectP2pSocketEngine.appContext ?: return
    if (DirectP2pSocketEngine.currentRole == "CHILD") return
    presenceScope.launch {
      try {
        val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
        if (gpsEnabled != null) dao.setChildGpsTrackingEnabled(childId, gpsEnabled)
        if (networkLocEnabled != null) dao.setChildNetworkLocationEnabled(childId, networkLocEnabled)
      } catch (_: Exception) {}
    }
  }

  fun ingestAuthoritativeLockJson(msg: JSONObject): Boolean {
    val rawCid = msg.optLong("childId", msg.optLong("id", 0L))
    val cid = resolveCanonicalChildId(rawCid, msg.optString("pairingCode", ""))
    if (cid <= 0L) return false
    val locked = msg.optBoolean("isDeviceLocked", false)
    val now = System.currentTimeMillis()
    val ts = msg.optLong("timestamp", msg.optLong("ts", now))
    // Принимаем retained LOCK_STATE до 7 дней (устойчивость к долгому оффлайну ребёнка и расхождению часов!)
    if (ts > 0L && kotlin.math.abs(now - ts) > 7L * 24L * 3600_000L) return false
    val existing = authoritativeLockState[cid]
    val isChild = DirectP2pSocketEngine.currentRole == "CHILD"
    val persistedTs = if (isChild) {
      com.example.util.BootPrefs.getDeviceLockUpdatedAtMs(DirectP2pSocketEngine.appContext)
    } else 0L
    val persistedLocked = if (isChild) {
      com.example.util.BootPrefs.isDeviceLocked(DirectP2pSocketEngine.appContext)
    } else (childrenCache[cid]?.isDeviceLocked == true)
    val latestKnownTs = maxOf(existing?.second ?: 0L, persistedTs)
    val currentLocalLocked = existing?.first ?: persistedLocked
    val inGrace = now < (lockToggleGraceUntilMs[cid] ?: 0L)
    if (inGrace && existing != null && locked != existing.first && ts <= existing.second + 2_000L) {
      return false
    }
    if (shouldApplyIncomingLockState(locked, ts, currentLocalLocked, latestKnownTs, now)) {
      setLocalAuthoritativeLock(cid, locked, ts)
      if (isChild) {
        com.example.util.BootPrefs.saveDeviceLockState(
          DirectP2pSocketEngine.appContext,
          locked,
          updatedAtMs = ts
        )
      } else {
        persistParentLocalLockToRoomAsync(cid, locked)
      }
      return true
    } else if (isChild && locked && !currentLocalLocked) {
      com.example.util.DeviceControlDebugger.logEvent(
        "УСТАРЕВШИЙ_ЗАМОК_ОТБРОШЕН",
        "Отброшен старый LOCK_STATE=true (ts=$ts <= localTs=$latestKnownTs, age=${(now - ts) / 1000}с)",
        "INTERCEPTED",
        "P2P"
      )
      val prevScrub = lastStaleLockScrubMs[cid] ?: 0L
      if (shouldScrubPoisonedBrokerLock(true, locked, currentLocalLocked, prevScrub, now)) {
        lastStaleLockScrubMs[cid] = now
        val scrubTs = maxOf(latestKnownTs, now)
        presenceScope.launch {
          try {
            publishAuthoritativeLock(cid, false, explicitTimestampMs = scrubTs)
          } catch (_: Exception) {}
        }
      }
    }
    return false
  }

  suspend fun publishAuthoritativeLock(
    childId: Long,
    locked: Boolean,
    explicitTimestampMs: Long? = null
  ) {
    val targetId = if (childId > 0L) childId else 1L
    val now = System.currentTimeMillis()
    val effectiveTs = explicitTimestampMs?.takeIf { it > 0L } ?: now
    val existing = authoritativeLockState[targetId]
    val alreadySentRecently = explicitTimestampMs == null &&
      existing != null &&
      existing.first == locked &&
      (now - existing.second) in 0..1_200L
    setLocalAuthoritativeLock(targetId, locked, effectiveTs)
    if (alreadySentRecently) return

    val aliasId = idAliasMap[targetId]
    val cachedProfile = childrenCache[targetId] ?: (if (aliasId != null) childrenCache[aliasId] else null) ?: childrenCache.values.firstOrNull()
    val lockAuthCode = cachedProfile?.pairingCode?.takeIf { it.isNotBlank() }
      ?: resolveAuthoritativePairingCode(targetId)
    val lockJson = JSONObject().apply {
      put("type", "LOCK_STATE")
      put("childId", targetId)
      put("id", targetId)
      if (lockAuthCode.isNotBlank()) {
        put("pairingCode", lockAuthCode)
      }
      put("isDeviceLocked", locked)
      put("timestamp", effectiveTs)
      put("ts", effectiveTs)
    }
    val targets = DirectP2pSocketEngine.buildLegacyChildTargetIds(
      targetId = targetId,
      aliasId = aliasId,
      pairingCode = lockAuthCode,
      knownChildCount = childrenCache.size
    )
    // CRITICAL SECURITY: retain = true на основных слотах (targetId, aliasId, #1 и #2),
    // чтобы оба родителя (с разными локальными ID #1/#2) и все брокеры всегда видели свежий статус
    // и не оставляли устаревший retained LOCK_STATE=true на соседнем слоте!
    for (tid in targets) {
      DirectP2pSocketEngine.publishTcpSocketPacket(
        topic = "${DirectP2pSocketEngine.TOPIC_LOCK}/$tid",
        json = JSONObject(lockJson.toString()).apply {
          put("childId", tid)
          put("id", tid)
        },
        retain = (tid == targetId || tid == aliasId || tid == 1L || tid == 2L)
      )
    }
    val cleanLockCode = DirectP2pSocketEngine.normalizePairingCode(lockAuthCode)
    if (cleanLockCode.length >= 6) {
      DirectP2pSocketEngine.publishTcpSocketPacket(
        topic = "${DirectP2pSocketEngine.TOPIC_LOCK}/code_$cleanLockCode",
        json = lockJson,
        retain = true
      )
    }
    DirectP2pSocketEngine.pushDirectLanPacket(lockJson)
    DirectP2pSocketEngine.broadcastUdpJson(lockJson)
  }

  fun normalizeAppVersion(ver: String?): String {
    if (ver.isNullOrBlank()) return BuildConfig.VERSION_NAME
    val clean = ver.trim()
    if (clean.startsWith("1.") || clean.startsWith("2.")) {
      return BuildConfig.VERSION_NAME
    }
    return clean
  }

  suspend fun uploadLargeBlob(text: String): String? = withContext(Dispatchers.IO) {
    try {
      val body = text.toRequestBody("text/plain; charset=utf-8".toMediaType())
      val req = Request.Builder()
        .url("https://bytebin.lucko.me/post")
        .header("User-Agent", "KidsGuardPro/3.2")
        .post(body)
        .build()
      httpClient.newCall(req).execute().use { resp ->
        if (resp.isSuccessful) {
          val json = JSONObject(resp.body?.string().orEmpty())
          val key = json.optString("key")
          if (key.isNotBlank()) {
            screenBlobCache[key] = text
            return@withContext key
          }
        }
      }
    } catch (e: Exception) {
      Log.d(TAG, "uploadLargeBlob error: ${e.message}")
    }
    null
  }

  suspend fun downloadLargeBlob(key: String): String? = withContext(Dispatchers.IO) {
    screenBlobCache[key]?.let { return@withContext it }
    try {
      val req = Request.Builder()
        .url("https://bytebin.lucko.me/$key")
        .header("User-Agent", "KidsGuardPro/3.2")
        .get()
        .build()
      httpClient.newCall(req).execute().use { resp ->
        if (resp.isSuccessful) {
          val content = resp.body?.string().orEmpty()
          if (content.isNotBlank()) {
            screenBlobCache[key] = content
            return@withContext content
          }
        }
      }
    } catch (e: Exception) {
      Log.d(TAG, "downloadLargeBlob error: ${e.message}")
    }
    null
  }

  // ID профилей детей, которыми родитель активно управляет в текущей сессии
  private val authorizedChildIds = ConcurrentHashMap.newKeySet<Long>()
  // Анти-дребезг исходящих команд родителя: "${childId}_${cmd}_${payload}" -> timestampMs
  private val lastOutgoingCmdTs = ConcurrentHashMap<String, Long>()

  fun authorizeChildId(childId: Long) {
    if (childId > 0L) {
      authorizedChildIds.add(childId)
    }
  }

  fun isAuthorizedChild(childId: Long): Boolean = authorizedChildIds.contains(childId)

  fun hydrateCacheFromLocalDbIfEmpty() {
    hydratePendingRemoteUpdatesFromPrefsIfNeeded()
    if (childrenCache.isNotEmpty()) return
    val ctx = DirectP2pSocketEngine.appContext ?: return
    try {
      val dbChildren = kotlinx.coroutines.runBlocking(Dispatchers.IO) {
        com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao().getAllChildrenOnce()
      }
      for (c in dbChildren) {
        if (!deletedChildIds.contains(c.id)) {
          childrenCache.putIfAbsent(c.id, c)
        }
      }
    } catch (_: Exception) {}
  }

  fun ingestImmediateStateJson(msg: JSONObject) {
    val type = msg.optString("type")
    val rawId = msg.optLong("id", msg.optLong("childId", 0L))
    val msgCodeRaw = msg.optString("pairingCode", "").trim()
    val msgCodeClean = msgCodeRaw.replace("-", "").replace(" ", "").uppercase()
    if (childrenCache.isEmpty()) {
      hydrateCacheFromLocalDbIfEmpty()
    }
    // Строгая привязка по 6-значному проверочному коду (поддержка одновременной работы Мамы и Папы даже с разными локальными id!)
    val matchedByCodeId = if (msgCodeClean.length >= 6) {
      childrenCache.values.firstOrNull {
        it.pairingCode.replace("-", "").replace(" ", "").uppercase() == msgCodeClean
      }?.id
    } else null
    if (matchedByCodeId != null && rawId > 0L && matchedByCodeId != rawId) {
      idAliasMap[rawId] = matchedByCodeId
      idAliasMap[matchedByCodeId] = rawId
    }
    val id = when {
      matchedByCodeId != null -> matchedByCodeId
      rawId > 0L && childrenCache.containsKey(rawId) -> rawId
      rawId > 0L -> idAliasMap[rawId] ?: rawId
      else -> 0L
    }
    if (id <= 0L) return
    val now = System.currentTimeMillis()
    val pktTs = msg.optLong("ts", msg.optLong("timestamp", 0L))

    when (type) {
      "LOCK_STATE" -> {
        ingestAuthoritativeLockJson(msg)
        return
      }
      "CHILD_OFFLINE" -> {
        com.example.util.DeviceControlDebugger.logEvent(
          "СТАТУС_ОФФЛАЙН",
          "Телефон ребёнка #$id сообщил об уходе в Оффлайн (сеть отключена или сервис остановлен)",
          "WARNING",
          "P2P"
        )
        markChildOfflineImmediate(id)
        return
      }
      "CHILD_DELETE" -> {
        val deleteTargetId = if (rawId > 0L) rawId else id
        val existingChild = childrenCache[deleteTargetId]
        val newestKnownTs = getPersistedNewestTelemetryTs(deleteTargetId)
        val acceptDelete = shouldAcceptChildDelete(
          pktTs = pktTs,
          now = now,
          newestKnownTelemetryTs = newestKnownTs,
          incomingPairingCode = msgCodeClean,
          existingPairingCode = existingChild?.pairingCode.orEmpty()
        )
        if (!acceptDelete) {
          // v3.3.37 Pro 3: Устаревший retained CHILD_DELETE (например, 5-дневной давности на HiveMQ)
          // НИКОГДА не должен стирать живого ребёнка из кэша родителя! Затираем просроченный retained на брокере.
          if (DirectP2pSocketEngine.currentRole != "CHILD" && deleteTargetId > 0L) {
            DirectP2pSocketEngine.clearRetainedTopic("${DirectP2pSocketEngine.TOPIC_STATE}/$deleteTargetId")
          }
          com.example.util.DeviceControlDebugger.logEvent(
            "СТАРЫЙ_CHILD_DELETE_ОТБРОШЕН",
            "Отброшен просроченный CHILD_DELETE для ребёнка #$deleteTargetId (ts=$pktTs) — профиль сохранён",
            "INTERCEPTED",
            "P2P"
          )
          return
        }
        childrenCache.remove(deleteTargetId)
        authorizedChildIds.remove(deleteTargetId)
        authoritativeLockState.remove(deleteTargetId)
        clearPersistedTelemetryTs(deleteTargetId)
        authoritativeParentToggles.remove(deleteTargetId)
        appsCache.remove(deleteTargetId)
        historyCache.remove(deleteTargetId)
        chatCache.remove(deleteTargetId)
        markChildOfflineImmediate(deleteTargetId)
      }
      "CHILD_PONG" -> {
        // Живой (non-retained) PONG принимаем в реальном времени;
        // Retained-снимок pong_ принимаем в пределах 12 часов, НО строго с проверкой anti-rollback по pktTs,
        // чтобы старый retained (например 9% на втором брокере) НИКОГДА не откатил свежий заряд (81%)!
        val isLivePong = msg.optBoolean("live", true)
        val ageMs = if (pktTs > 0L) kotlin.math.abs(now - pktTs) else 0L
        val acceptable = isLivePong || pktTs <= 0L || ageMs <= 12L * 3600_000L
        if (acceptable) {
          val prev = childrenCache[id] ?: childrenCache.values.firstOrNull()
          val resolvedTargetId = prev?.id ?: id
          if (DirectP2pSocketEngine.currentRole != "CHILD") {
            if (prev == null && matchedByCodeId == null) {
              return
            }
            if (prev != null) {
              val localCode = prev.pairingCode.replace("-", "").replace(" ", "").uppercase()
              if (localCode.length >= 6 && msgCodeClean.length >= 6 && localCode != msgCodeClean) {
                return
              }
            }
            if (isStaleTelemetryPacket(resolvedTargetId, pktTs, isLiveRealtime = isLivePong, now = now)) {
              if (shouldLogStaleTelemetryDrop(isLiveRealtime = isLivePong)) {
                com.example.util.DeviceControlDebugger.logEvent(
                  "УСТАРЕВШИЙ_PONG_ОТБРОШЕН",
                  "Отброшен старый CHILD_PONG (live=$isLivePong, батарея=${msg.optInt("batteryLevel", -1)}%, ts=$pktTs < ${getPersistedNewestTelemetryTs(resolvedTargetId)})",
                  "INTERCEPTED",
                  "P2P"
                )
              }
              return
            }
          }
          if (pktTs > 0L) {
            recordNewestTelemetryTs(resolvedTargetId, pktTs)
            if (rawId > 0L && rawId != resolvedTargetId) recordNewestTelemetryTs(rawId, pktTs)
          }
          val wasOnline = isChildOnline(resolvedTargetId)
          authorizeChildId(resolvedTargetId)
          if (rawId > 0L) authorizeChildId(rawId)
          if (isLivePong || ageMs <= CHILD_ONLINE_TIMEOUT_MS) {
            markChildSeen(resolvedTargetId)
            if (rawId > 0L && rawId != resolvedTargetId) markChildSeen(rawId)
          }
          val permObj = msg.optJSONObject("permissionsStatus")
          parseAndStorePermissionsTelemetry(resolvedTargetId, rawId, permObj)
          // Мгновенная синхронизация статуса блокировки у второго родителя по живому ответу ребёнка!
          if (permObj != null && DirectP2pSocketEngine.currentRole != "CHILD") {
            val childPersistedLocked = permObj.optBoolean("persistedLocked", false)
            val childActualLocked = permObj.optBoolean("actualLockActive", false)
            val childEffectiveLocked = childPersistedLocked || childActualLocked
            val childLockTs = permObj.optLong("lockUpdatedAtMs", 0L)
            val parentAuth = authoritativeLockState[resolvedTargetId]
            val parentCurrentLocked = parentAuth?.first ?: prev?.isDeviceLocked
            val parentAuthTs = parentAuth?.second ?: 0L
            val inParentGrace = now < (lockToggleGraceUntilMs[resolvedTargetId] ?: 0L)
            if (shouldReconcileParentLockFromChildPong(
                isParentRole = true,
                isLivePong = isLivePong,
                inLocalToggleGrace = inParentGrace,
                childReportedLocked = childEffectiveLocked,
                childLockUpdatedAtMs = childLockTs,
                parentCurrentLocked = parentCurrentLocked,
                parentAuthLockTs = parentAuthTs
              )) {
              val syncedTs = if (childLockTs > 0L) childLockTs else now
              setLocalAuthoritativeLock(resolvedTargetId, childEffectiveLocked, syncedTs)
              persistParentLocalLockToRoomAsync(resolvedTargetId, childEffectiveLocked)
            }
          }
          // Pro 42: Единый PIN семьи в CHILD_PONG — резервный мгновенный канал для второго родителя по MQTT/LAN
          if (DirectP2pSocketEngine.currentRole != "CHILD") {
            val pongMasterPin = msg.optString("masterPin", "").filter { it.isDigit() }
            if (pongMasterPin.length in 4..8 && pongMasterPin != com.example.util.BootPrefs.DEFAULT_PIN) {
              val pongPinTs = msg.optLong("masterPinUpdatedAtMs", pktTs.coerceAtLeast(0L))
              applySyncedUnifiedMasterPinAsync(
                incomingPin = pongMasterPin,
                incomingPinTs = pongPinTs,
                sourceLabel = "CHILD_PONG"
              )
            }
          }
          val screenInteractive = msg.optBoolean("screenInteractive", true)
          val pongActiveApp = msg.optString("activeAppName", "").trim()
          val standbyDesc = if (!screenInteractive) {
            pongActiveApp.ifBlank { "🌙 Телефон не используется • Экран выключен" }
          } else ""
          childStandbyStateMap[resolvedTargetId] = Pair(!screenInteractive, standbyDesc)
          if (rawId > 0L) childStandbyStateMap[rawId] = Pair(!screenInteractive, standbyDesc)
          if (!screenInteractive && standbyDesc.isNotBlank() && DirectP2pSocketEngine.currentRole != "CHILD") {
            DirectP2pSocketEngine.updateActiveAppLabelOnly(resolvedTargetId, standbyDesc)
          }
          val pongBatt = msg.optInt("batteryLevel", -1)
          val pongVer = msg.optString("appVersion", "").trim()
          val refreshedPrev = childrenCache[resolvedTargetId] ?: prev
          if (refreshedPrev != null && (pongBatt in 1..100 || pongVer.isNotBlank())) {
            val cleanVer = if (pongVer.isNotBlank()) normalizeAppVersion(pongVer) else refreshedPrev.appVersion
            if (pongVer.isNotBlank()) {
              authoritativeCoreVersionMap[resolvedTargetId] = cleanVer
            }
            val isCurrent = com.example.util.ApkUpdateInstaller.compareVersions(cleanVer, BuildConfig.VERSION_NAME) >= 0
            childrenCache[resolvedTargetId] = refreshedPrev.copy(
              batteryLevel = if (pongBatt in 1..100) pongBatt else refreshedPrev.batteryLevel,
              appVersion = cleanVer,
              updatePending = if (isCurrent) false else refreshedPrev.updatePending
            )
            _liveChildrenFlow.value = deduplicateChildrenCache()
          }
          if (!wasOnline && (isLivePong || ageMs <= CHILD_ONLINE_TIMEOUT_MS)) {
            val modeNote = if (!screenInteractive) "в режиме ожидания (экран выключен)" else "активен"
            com.example.util.DeviceControlDebugger.logEvent(
              "СТАТУС_ОНЛАЙН",
              "Телефон ребёнка #$resolvedTargetId на связи: $modeNote",
              "SUCCESS",
              "P2P"
            )
            // Pro 41: НЕ рассылаем автоматически локальный кэш родителя (PARENT_POLICY_SYNC) при пассивном
            // открытии приложения, иначе устаревший телефон первого родителя может перезаписать свежие
            // разблокировки/блокировки второго родителя (например Xiaomi Mi Note 10 ⇄ Samsung).
            // Явные изменения уже гарантированно доставляются через очередь Firebase + APP_PATCH;
            // при появлении ребёнка в сети проверяем только отложенное OTA-обновление APK.
            if (DirectP2pSocketEngine.currentRole != "CHILD") {
              presenceScope.launch {
                try {
                  dispatchPendingRemoteUpdateIfQueued(resolvedTargetId, cleanChildVer = pongVer)
                } catch (_: Exception) {}
              }
            }
          } else if (isLivePong && DirectP2pSocketEngine.currentRole != "CHILD") {
            // Pro 13: даже если ребёнок уже считался онлайн (или вернулся после краткого сна),
            // проверяем персистентную 48-часовую очередь отложенных обновлений с троттлингом 2 мин.
            presenceScope.launch {
              try {
                dispatchPendingRemoteUpdateIfQueued(resolvedTargetId, cleanChildVer = pongVer)
              } catch (_: Exception) {}
            }
          }
        }
        return
      }
      "CHILD_STATE" -> {
        val isFromChild = msg.optBoolean("isChildDevice", false)
        // Персистентная anti-rollback защита: старый retained CHILD_STATE (например 9% на другом брокере)
        // НИКОГДА не перезапишет более свежие показатели (81%) — даже спустя часы и после перезапуска приложения!
        if (isFromChild) {
          val ageMs = if (pktTs > 0L) kotlin.math.abs(now - pktTs) else 0L
          if (pktTs > 0L && ageMs > 12L * 3600_000L) {
            return
          }
          if (isStaleTelemetryPacket(id, pktTs, isLiveRealtime = false, now = now)) {
            if (shouldLogStaleTelemetryDrop(isLiveRealtime = false)) {
              val newestTs = getPersistedNewestTelemetryTs(id)
              com.example.util.DeviceControlDebugger.logEvent(
                "ДУБЛЬ_БРОКЕРА_ОТБРОШЕН",
                "Отброшен устаревший CHILD_STATE со второго брокера (батарея=${msg.optInt("batteryLevel", -1)}%, старше на ${newestTs - pktTs} мс)",
                "INTERCEPTED",
                "P2P"
              )
            }
            return
          }
        } else if (deletedChildIds.contains(id)) {
          return
        }

        var prev = childrenCache[id]
        val isAuthorizedTarget = authorizedChildIds.contains(id) || (rawId > 0L && authorizedChildIds.contains(rawId))
        // На телефоне родителя НЕ создаём чужой/вчерашний профиль из брокера, если его нет локально, код не совпал и родитель к нему не обращался!
        if (DirectP2pSocketEngine.currentRole != "CHILD" && prev == null && matchedByCodeId == null && !isAuthorizedTarget && isFromChild) {
          com.example.util.DeviceControlDebugger.logEvent(
            "ЧУЖОЙ_ПРОФИЛЬ_ОТБРОШЕН",
            "Игнорирован пакет CHILD_STATE без совпадающего 6-значного кода сопряжения (код пакета: $msgCodeClean)",
            "BLOCKED",
            "P2P"
          )
          return
        }
        // Строгая защита 6-значным кодом привязки на телефоне родителя (Мать и Отец):
        // НИКОГДА автоматически не подменяем локальный 6-значный код чужим кодом из эфира только из-за совпадения ID (например, id=1 или id=2)!
        // Подключение второго родителя к телефону ребёнка разрешено ТОЛЬКО при точном совпадении 6-значного кода привязки.
        if (DirectP2pSocketEngine.currentRole != "CHILD" && prev != null && isFromChild) {
          val localCode = prev.pairingCode.replace("-", "").replace(" ", "").uppercase()
          if (localCode.length >= 6 && msgCodeClean.length >= 6 && localCode != msgCodeClean) {
            com.example.util.DeviceControlDebugger.logEvent(
              "НЕСОВПАДЕНИЕ_КОДА",
              "Отброшен пакет CHILD_STATE с чужим кодом $msgCodeClean (в профиле родителя код $localCode). Для подключения второго родителя введите 6-значный код ребёнка.",
              "BLOCKED",
              "P2P"
            )
            return
          }
        }

        if (isFromChild) {
          if (pktTs > 0L) {
            recordNewestTelemetryTs(id, pktTs)
          }
          authorizeChildId(id)
          val stateAgeMs = if (pktTs > 0L) kotlin.math.abs(now - pktTs) else 0L
          if (pktTs <= 0L || stateAgeMs <= CHILD_ONLINE_TIMEOUT_MS) {
            markChildSeen(id)
          }
          parseAndStorePermissionsTelemetry(id, rawId, msg.optJSONObject("permissionsStatus"))
          deletedChildIds.remove(id)
          if (rawId > 0L) deletedChildIds.remove(rawId)
          val incomingBatt = msg.optInt("batteryLevel", -1)
          if (incomingBatt in 1..100 && prev?.batteryLevel != incomingBatt) {
            com.example.util.DeviceControlDebugger.logEvent(
              "БАТАРЕЯ_ОБНОВЛЕНА",
              "Получен реальный заряд ребёнка #$id: $incomingBatt%",
              "SUCCESS",
              "P2P"
            )
          }
        }

        if (!isFromChild) {
          // Пакет от родителя: фиксируем авторитетные переключатели родителя
          if (msg.has("allowMobileData") || msg.has("gpsTrackingEnabled") || msg.has("networkLocationEnabled") || msg.has("studyModeActive") || msg.has("dailyScreenLimitMinutes")) {
            val prevToggles = authoritativeParentToggles[id] ?: ParentAuthoritativeToggles()
            authoritativeParentToggles[id] = prevToggles.copy(
              allowMobileData = if (msg.has("allowMobileData")) msg.optBoolean("allowMobileData", false) else prevToggles.allowMobileData,
              gpsTrackingEnabled = if (msg.has("gpsTrackingEnabled")) msg.optBoolean("gpsTrackingEnabled", false) else prevToggles.gpsTrackingEnabled,
              networkLocationEnabled = if (msg.has("networkLocationEnabled")) msg.optBoolean("networkLocationEnabled", true) else prevToggles.networkLocationEnabled,
              studyModeActive = if (msg.has("studyModeActive")) msg.optBoolean("studyModeActive", false) else prevToggles.studyModeActive,
              dailyScreenLimitMinutes = if (msg.has("dailyScreenLimitMinutes")) msg.optInt("dailyScreenLimitMinutes", 120) else prevToggles.dailyScreenLimitMinutes,
              updatedAtMs = now
            )
          }
        }

        val rawLat = msg.optDouble("lastLocationLat", 0.0)
        val rawLng = msg.optDouble("lastLocationLng", 0.0)
        val rawAddr = msg.optString("lastLocationAddress", "")
        val validLoc = !LiveLocationTracker.isEmulatorSyntheticUsLocation(rawLat, rawLng) &&
          rawLat != 0.0 && rawLng != 0.0
        val cleanAddr = if (validLoc) {
          if (rawAddr.isBlank() || LiveLocationTracker.isStaleOrDemoAddress(rawAddr)) {
            "Точные координаты GPS: %.5f, %.5f".format(rawLat, rawLng)
          } else rawAddr
        } else ""
        val rawBatt = msg.optInt("batteryLevel", -1)

        val resolvedBatt = when {
          isFromChild && rawBatt in 1..100 -> rawBatt
          prev != null && prev.batteryLevel in 1..100 -> prev.batteryLevel
          !isFromChild && DirectP2pSocketEngine.currentRole == "CHILD" && rawBatt in 1..100 -> rawBatt
          else -> -1
        }
        val authLock = getAuthoritativeLock(id)
        val inParentGrace = now < (lockToggleGraceUntilMs[id] ?: 0L)
        val resolvedLock = when {
          inParentGrace && authLock != null -> authLock.first
          isFromChild && msg.has("isDeviceLocked") && (authLock == null || pktTs > authLock.second) ->
            msg.optBoolean("isDeviceLocked", false)
          authLock != null -> authLock.first
          else -> prev?.isDeviceLocked ?: msg.optBoolean("isDeviceLocked", false)
        }
        val msgAppVer = msg.optString("appVersion").takeIf { it.isNotBlank() }
        val resolvedAppVersion = if (isFromChild && !msgAppVer.isNullOrBlank()) {
          normalizeAppVersion(msgAppVer).also { realVer ->
            authoritativeCoreVersionMap[id] = realVer
            DirectP2pSocketEngine.appContext?.let { ctx ->
              com.example.util.CoreEngineHotUpdater.setChildCoreVersionName(ctx, id, realVer)
            }
          }
        } else {
          resolveHighestChildVersion(
            id,
            if (isFromChild) msgAppVer else null,
            prev?.appVersion,
            msgAppVer
          )
        }
        val resolvedUpdatePending = when {
          com.example.util.ApkUpdateInstaller.isSameVersion(resolvedAppVersion, BuildConfig.VERSION_NAME) ||
            com.example.util.ApkUpdateInstaller.compareVersions(resolvedAppVersion, BuildConfig.VERSION_NAME) >= 0 -> false
          msg.has("updatePending") -> msg.optBoolean("updatePending", prev?.updatePending ?: false)
          else -> prev?.updatePending ?: false
        }
        val defaultName = "Ребёнок #$id"
        val resolvedName = when {
          !isFromChild && msg.optString("name", "").isNotBlank() && !msg.optString("name", "").startsWith("Ребёнок #") ->
            msg.optString("name")
          prev != null && prev.name.isNotBlank() && !prev.name.startsWith("Ребёнок #") &&
            isFromChild -> prev.name
          else -> msg.optString("name", prev?.name ?: defaultName).ifBlank { prev?.name ?: defaultName }
        }
        val msgAge = msg.optInt("age", prev?.age ?: 10)
        val resolvedAge = when {
          !isFromChild && msg.has("age") && msgAge > 0 -> msgAge
          prev != null && !prev.name.startsWith("Ребёнок #") && isFromChild -> prev.age
          isFromChild && prev != null && prev.age > 0 && (msgAge == 10 || msg.optString("name", "").startsWith("Ребёнок #")) -> prev.age
          else -> msgAge
        }
        val todayIso = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val startOfTodayMs = com.example.util.DeviceUsageTracker.getStartOfTodayMidnightMillis()
        val pktDateIso = msg.optString("usageDateIso", "")
        val isFromToday = if (pktDateIso.isNotBlank()) {
          pktDateIso == todayIso
        } else {
          pktTs >= startOfTodayMs
        }
        val rawUsedScreenMinutes = if (isFromChild) {
          msg.optInt("usedScreenTimeMinutes", prev?.usedScreenTimeMinutes ?: 0)
        } else {
          prev?.usedScreenTimeMinutes ?: 0
        }
        val resolvedUsedScreenMinutes = if (isFromToday) rawUsedScreenMinutes else 0

        // Пункт 3: Переключатели родителя (GPS, Wi-Fi+4G, Учёба, Лимит) НИКОГДА не перезаписываются пакетом от ребёнка!
        val parentToggles = authoritativeParentToggles[id]
        val resolvedStudyMode = when {
          !isFromChild && msg.has("studyModeActive") -> msg.optBoolean("studyModeActive", false)
          parentToggles?.studyModeActive != null -> parentToggles.studyModeActive
          prev != null -> prev.studyModeActive
          else -> msg.optBoolean("studyModeActive", false)
        }
        val resolvedAllowMobileData = when {
          !isFromChild && msg.has("allowMobileData") -> msg.optBoolean("allowMobileData", false)
          parentToggles?.allowMobileData != null -> parentToggles.allowMobileData
          prev != null -> prev.allowMobileData
          else -> msg.optBoolean("allowMobileData", false)
        }
        val resolvedGpsTracking = when {
          !isFromChild && msg.has("gpsTrackingEnabled") -> msg.optBoolean("gpsTrackingEnabled", false)
          parentToggles?.gpsTrackingEnabled != null -> parentToggles.gpsTrackingEnabled
          prev != null -> prev.gpsTrackingEnabled
          else -> msg.optBoolean("gpsTrackingEnabled", false)
        }
        val resolvedNetworkLoc = when {
          !isFromChild && msg.has("networkLocationEnabled") -> msg.optBoolean("networkLocationEnabled", true)
          parentToggles?.networkLocationEnabled != null -> parentToggles.networkLocationEnabled
          prev != null -> prev.networkLocationEnabled
          else -> msg.optBoolean("networkLocationEnabled", true)
        }
        val resolvedDailyLimit = when {
          !isFromChild && msg.has("dailyScreenLimitMinutes") -> msg.optInt("dailyScreenLimitMinutes", 120)
          parentToggles?.dailyScreenLimitMinutes != null -> parentToggles.dailyScreenLimitMinutes
          prev != null -> prev.dailyScreenLimitMinutes
          else -> msg.optInt("dailyScreenLimitMinutes", 120)
        }

        val resolvedPairingCode = when {
          DirectP2pSocketEngine.currentRole == "CHILD" && msgCodeRaw.length >= 6 -> msgCodeRaw
          !isFromChild && msgCodeRaw.length >= 6 -> msgCodeRaw
          prev != null && prev.pairingCode.isNotBlank() -> prev.pairingCode
          msgCodeRaw.isNotBlank() -> msgCodeRaw
          else -> "${100 + id}-${700 + id}"
        }

        val entity = ChildProfileEntity(
          id = id,
          name = resolvedName,
          age = resolvedAge,
          deviceModel = if (isFromChild) msg.optString("deviceModel", prev?.deviceModel ?: "Смартфон ребёнка") else (prev?.deviceModel ?: msg.optString("deviceModel", "Ожидание подключения")),
          pairingCode = resolvedPairingCode,
          isPaired = if (isFromChild && matchedByCodeId != null) true else (prev?.isPaired ?: msg.optBoolean("isPaired", false)),
          batteryLevel = resolvedBatt,
          isDeviceLocked = resolvedLock,
          dailyScreenLimitMinutes = resolvedDailyLimit,
          usedScreenTimeMinutes = resolvedUsedScreenMinutes,
          studyModeActive = resolvedStudyMode,
          allowMobileData = resolvedAllowMobileData,
          gpsTrackingEnabled = resolvedGpsTracking,
          networkLocationEnabled = resolvedNetworkLoc,
          colorHex = msg.optLong("colorHex", prev?.colorHex ?: if (id % 2L == 1L) 0xFF0EA5E9 else 0xFF10B981),
          appVersion = resolvedAppVersion,
          updatePending = resolvedUpdatePending,
          lastLocationLat = if (validLoc) rawLat else (prev?.lastLocationLat ?: 0.0),
          lastLocationLng = if (validLoc) rawLng else (prev?.lastLocationLng ?: 0.0),
          lastLocationAddress = if (validLoc) cleanAddr else (prev?.lastLocationAddress ?: "Ожидание точного GPS-сигнала с телефона ребёнка..."),
          lastLocationTime = if (validLoc) msg.optLong("lastLocationTime", now) else (prev?.lastLocationTime ?: 0L)
        )
        childrenCache[id] = entity
        if (isFromChild && DirectP2pSocketEngine.currentRole != "CHILD") {
          val stateAgeMs = if (pktTs > 0L) kotlin.math.abs(now - pktTs) else 0L
          if (pktTs <= 0L || stateAgeMs <= CHILD_ONLINE_TIMEOUT_MS) {
            presenceScope.launch {
              try {
                dispatchPendingRemoteUpdateIfQueued(id, cleanChildVer = resolvedAppVersion)
              } catch (_: Exception) {}
            }
          }
        }
      }
      "CHILD_PATCH" -> {
        if (deletedChildIds.contains(id)) return
        val isFromChild = msg.optBoolean("isChildDevice", false) ||
          msg.has("batteryLevel") ||
          msg.has("lastLocationLat")
        val hasGpsUpdate = msg.has("lastLocationLat") && msg.has("lastLocationLng")
        if (isFromChild) {
          if (hasGpsUpdate) {
            val prevGpsTs = lastChildGpsTsByChild[id] ?: 0L
            if (!shouldAcceptIncomingGpsPatch(pktTs, now, prevGpsTs)) {
              com.example.util.DeviceControlDebugger.logEvent(
                "GPS_ПАКЕТ_ОТБРОШЕН",
                "Отброшен устаревший GPS CHILD_PATCH #$id (разница часов=${(now - pktTs) / 1000}с)",
                "INTERCEPTED",
                "P2P"
              )
              return
            }
            if (pktTs > 0L) {
              lastChildGpsTsByChild[id] = pktTs
            }
          } else {
            if (pktTs > 0L && kotlin.math.abs(now - pktTs) > 12L * 3600_000L) {
              return
            }
            if (isStaleTelemetryPacket(id, pktTs, isLiveRealtime = true, now = now)) {
              return
            }
          }
          if (pktTs > 0L) {
            recordNewestTelemetryTs(id, pktTs)
          }
          markChildSeen(id)
        }
        var existingPrev = childrenCache[id]
        val isAuthorizedTarget = authorizedChildIds.contains(id) || (rawId > 0L && authorizedChildIds.contains(rawId))
        if (DirectP2pSocketEngine.currentRole != "CHILD" && existingPrev == null && matchedByCodeId == null && !isAuthorizedTarget && isFromChild) {
          return
        }
        if (DirectP2pSocketEngine.currentRole != "CHILD" && existingPrev != null && isFromChild) {
          val localCode = existingPrev.pairingCode.replace("-", "").replace(" ", "").uppercase()
          if (localCode.length >= 6 && msgCodeClean.length >= 6 && localCode != msgCodeClean) {
            return
          }
        }
        if (isFromChild) {
          authorizeChildId(id)
          parseAndStorePermissionsTelemetry(id, rawId, msg.optJSONObject("permissionsStatus"))
          val incomingBatt = msg.optInt("batteryLevel", -1)
          if (incomingBatt in 1..100 && existingPrev?.batteryLevel != incomingBatt) {
            com.example.util.DeviceControlDebugger.logEvent(
              "БАТАРЕЯ_ОБНОВЛЕНА",
              "Получен реальный заряд ребёнка #$id: $incomingBatt%",
              "SUCCESS",
              "P2P"
            )
          }
          if (DirectP2pSocketEngine.currentRole != "CHILD") {
            val patchVer = msg.optString("appVersion", "").trim()
            presenceScope.launch {
              try {
                dispatchPendingRemoteUpdateIfQueued(id, cleanChildVer = patchVer)
              } catch (_: Exception) {}
            }
          }
        }
        val defaultName = "Ребёнок #$id"
        val prev = existingPrev ?: ChildProfileEntity(
          id = id,
          name = defaultName,
          age = 10,
          deviceModel = "Ожидание подключения",
          pairingCode = msg.optString("pairingCode", "${100 + id}-${700 + id}").ifBlank { "${100 + id}-${700 + id}" },
          isPaired = false,
          batteryLevel = -1,
          appVersion = if (isFromChild) normalizeAppVersion(msg.optString("appVersion", BuildConfig.VERSION_NAME)) else BuildConfig.VERSION_NAME
        )
        var updated = prev
        if (msg.has("name")) {
          val n = msg.optString("name", updated.name)
          if (n.isNotBlank() && (!isFromChild || !n.startsWith("Ребёнок #") || updated.name.startsWith("Ребёнок #"))) {
            updated = updated.copy(name = n)
          }
        }
        if (msg.has("age") && !isFromChild) {
          val a = msg.optInt("age", updated.age)
          if (a in 1..25) {
            updated = updated.copy(age = a)
          }
        }
        if (msg.has("pairingCode") && (!isFromChild || DirectP2pSocketEngine.currentRole == "CHILD" || !updated.isPaired || updated.pairingCode.isBlank())) {
          val pc = msg.optString("pairingCode", updated.pairingCode)
          if (pc.isNotBlank()) updated = updated.copy(pairingCode = pc)
        }
        if (msg.has("deviceModel")) updated = updated.copy(deviceModel = msg.optString("deviceModel", updated.deviceModel))
        if (msg.has("isPaired") && (matchedByCodeId != null || isAuthorizedTarget || !isFromChild || DirectP2pSocketEngine.currentRole == "CHILD")) {
          updated = updated.copy(isPaired = msg.optBoolean("isPaired", updated.isPaired))
        }
        if (msg.has("isDeviceLocked")) {
          val locked = msg.optBoolean("isDeviceLocked", false)
          val ts = msg.optLong("ts", now)
          val inGrace = now < (lockToggleGraceUntilMs[id] ?: 0L)
          val existingAuth = getAuthoritativeLock(id)
          if (!inGrace && kotlin.math.abs(now - ts) <= 90_000L && (existingAuth == null || ts >= existingAuth.second)) {
            setLocalAuthoritativeLock(id, locked, ts)
            updated = updated.copy(isDeviceLocked = locked)
          } else {
            existingAuth?.let { auth ->
              updated = updated.copy(isDeviceLocked = auth.first)
            }
          }
        } else {
          getAuthoritativeLock(id)?.let { auth ->
            updated = updated.copy(isDeviceLocked = auth.first)
          }
        }
        // Переключатели родителя меняются ТОЛЬКО когда пакет пришёл от родителя (!isFromChild)
        if (!isFromChild) {
          if (msg.has("studyModeActive")) {
            val v = msg.optBoolean("studyModeActive", updated.studyModeActive)
            updated = updated.copy(studyModeActive = v)
            val pt = authoritativeParentToggles[id] ?: ParentAuthoritativeToggles()
            authoritativeParentToggles[id] = pt.copy(studyModeActive = v, updatedAtMs = now)
          }
          if (msg.has("allowMobileData")) {
            val v = msg.optBoolean("allowMobileData", updated.allowMobileData)
            updated = updated.copy(allowMobileData = v)
            val pt = authoritativeParentToggles[id] ?: ParentAuthoritativeToggles()
            authoritativeParentToggles[id] = pt.copy(allowMobileData = v, updatedAtMs = now)
            val senderModel = msg.optString("senderModel", "").trim().ifBlank { "Родитель" }
            // Pro 23/32: На телефоне ребёнка сразу сохраняем allowMobileData в BootPrefs и фиксируем модель родителя
            try {
              val ctx = DirectP2pSocketEngine.appContext
              if (ctx != null) {
                val snap = com.example.util.BootPrefs.load(ctx)
                val isLocalChild = DirectP2pSocketEngine.currentRole == "CHILD" ||
                  snap.role == "CHILD" ||
                  snap.permanentHardwareRole == "CHILD"
                if (isLocalChild) {
                  com.example.util.BootPrefs.setAllowMobileData(ctx, v)
                  DirectP2pSocketEngine.setAllowMobileData(v, "PARENT_STATE_SYNC($senderModel)")
                }
              }
            } catch (_: Exception) {}
          }
          if (msg.has("gpsTrackingEnabled")) {
            val v = msg.optBoolean("gpsTrackingEnabled", updated.gpsTrackingEnabled)
            updated = updated.copy(gpsTrackingEnabled = v)
            val pt = authoritativeParentToggles[id] ?: ParentAuthoritativeToggles()
            authoritativeParentToggles[id] = pt.copy(gpsTrackingEnabled = v, updatedAtMs = now)
          }
          if (msg.has("networkLocationEnabled")) {
            val v = msg.optBoolean("networkLocationEnabled", updated.networkLocationEnabled)
            updated = updated.copy(networkLocationEnabled = v)
            val pt = authoritativeParentToggles[id] ?: ParentAuthoritativeToggles()
            authoritativeParentToggles[id] = pt.copy(networkLocationEnabled = v, updatedAtMs = now)
          }
          if (msg.has("dailyScreenLimitMinutes")) {
            val v = msg.optInt("dailyScreenLimitMinutes", updated.dailyScreenLimitMinutes)
            updated = updated.copy(dailyScreenLimitMinutes = v)
            val pt = authoritativeParentToggles[id] ?: ParentAuthoritativeToggles()
            authoritativeParentToggles[id] = pt.copy(dailyScreenLimitMinutes = v, updatedAtMs = now)
            try {
              val ctx = DirectP2pSocketEngine.appContext
              if (ctx != null && DirectP2pSocketEngine.currentRole == "CHILD") {
                com.example.util.BootPrefs.saveDailyScreenLimitMinutes(ctx, v)
              }
            } catch (_: Exception) {}
          }
        } else {
          authoritativeParentToggles[id]?.let { pt ->
            updated = updated.copy(
              allowMobileData = pt.allowMobileData ?: updated.allowMobileData,
              gpsTrackingEnabled = pt.gpsTrackingEnabled ?: updated.gpsTrackingEnabled,
              networkLocationEnabled = pt.networkLocationEnabled ?: updated.networkLocationEnabled,
              studyModeActive = pt.studyModeActive ?: updated.studyModeActive,
              dailyScreenLimitMinutes = pt.dailyScreenLimitMinutes ?: updated.dailyScreenLimitMinutes
            )
          }
        }
        if (msg.has("usedScreenTimeMinutes")) {
          val todayIso = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
          val startOfTodayMs = com.example.util.DeviceUsageTracker.getStartOfTodayMidnightMillis()
          val pktDateIso = msg.optString("usageDateIso", "")
          val isFromToday = if (pktDateIso.isNotBlank()) pktDateIso == todayIso else pktTs >= startOfTodayMs
          val incomingUsed = if (isFromToday) msg.optInt("usedScreenTimeMinutes", updated.usedScreenTimeMinutes) else 0
          updated = updated.copy(usedScreenTimeMinutes = incomingUsed)
        }
        if (msg.has("batteryLevel") && isFromChild) {
          val b = msg.optInt("batteryLevel", -1)
          if (b in 1..100) updated = updated.copy(batteryLevel = b)
        }
        if (msg.has("appVersion") && isFromChild) {
          val reportedVer = normalizeAppVersion(msg.optString("appVersion"))
          authoritativeCoreVersionMap[id] = reportedVer
          DirectP2pSocketEngine.appContext?.let { ctx ->
            com.example.util.CoreEngineHotUpdater.setChildCoreVersionName(ctx, id, reportedVer)
          }
          val isCurrent = com.example.util.ApkUpdateInstaller.compareVersions(reportedVer, BuildConfig.VERSION_NAME) >= 0
          updated = updated.copy(
            appVersion = reportedVer,
            updatePending = if (isCurrent) false else updated.updatePending
          )
        }
        if (msg.has("updatePending")) {
          val isCurrent = com.example.util.ApkUpdateInstaller.compareVersions(updated.appVersion, BuildConfig.VERSION_NAME) >= 0
          updated = updated.copy(updatePending = if (isCurrent) false else msg.optBoolean("updatePending", false))
        }
        if (msg.has("lastLocationLat") && msg.has("lastLocationLng")) {
          val lat = msg.optDouble("lastLocationLat", 0.0)
          val lng = msg.optDouble("lastLocationLng", 0.0)
          val addr = msg.optString("lastLocationAddress", "")
          if (!LiveLocationTracker.isEmulatorSyntheticUsLocation(lat, lng) && lat != 0.0 && lng != 0.0) {
            val cleanLocAddr = if (LiveLocationTracker.isStaleOrDemoAddress(addr)) {
              "Точные координаты GPS: %.5f, %.5f".format(lat, lng)
            } else addr
            val incomingLocTs = msg.optLong("lastLocationTime", msg.optLong("ts", now))
            val effectiveLocTs = if (kotlin.math.abs(now - incomingLocTs) > 600_000L) now else incomingLocTs
            updated = updated.copy(
              lastLocationLat = lat,
              lastLocationLng = lng,
              lastLocationAddress = cleanLocAddr,
              lastLocationTime = effectiveLocTs
            )
            if (DirectP2pSocketEngine.currentRole != "CHILD") {
              com.example.util.DeviceControlDebugger.logEvent(
                "GPS_ПОЛУЧЕН",
                "Обновлены координаты #$id: %.5f, %.5f (%s)".format(lat, lng, cleanLocAddr.take(48)),
                "SUCCESS",
                "P2P"
              )
            }
          }
        }
        childrenCache[id] = updated
      }
    }
    _liveChildrenFlow.value = deduplicateChildrenCache()
  }

  suspend fun ingestImmediateDataJson(m: JSONObject) {
    val now = System.currentTimeMillis()
    val cutoff24h = now - 24L * 3600L * 1000L
    val rawCid = m.optLong("childId", 1L).coerceAtLeast(1L)
    val cid = resolveCanonicalChildId(rawCid, m.optString("pairingCode", ""))
    when (m.optString("type")) {
      "LOC_HISTORY" -> {
        val lat = m.optDouble("lat", 0.0)
        val lng = m.optDouble("lng", 0.0)
        val ts = m.optLong("timestamp", m.optLong("ts", 0L))
        val addr = m.optString("address", "")
        val speed = m.optDouble("speedKmh", 0.0).toFloat()
        if (ts >= cutoff24h && !LiveLocationTracker.isEmulatorSyntheticUsLocation(lat, lng) && lat != 0.0 && lng != 0.0) {
          val list = historyCache.getOrPut(cid) { mutableListOf() }
          synchronized(list) {
            if (list.none { kotlin.math.abs(it.timestamp - ts) < 2000L }) {
              list.add(
                LocationBreadcrumb(
                  latitude = lat,
                  longitude = lng,
                  timestamp = ts,
                  title = if (LiveLocationTracker.isStaleOrDemoAddress(addr)) "Координаты GPS: %.5f, %.5f".format(lat, lng) else addr,
                  speedKmh = speed
                )
              )
            }
          }
        }
      }
      "APPS_LIST" -> {
        if (!m.optBoolean("isFromChildHardware", false)) {
          return
        }
        if (DirectP2pSocketEngine.currentRole != "CHILD") {
          val incomingAndroidId = m.optString("deviceAndroidId", "").trim()
          if (incomingAndroidId.isNotBlank()) {
            val localAndroidId = try {
              android.provider.Settings.Secure.getString(
                DirectP2pSocketEngine.appContext?.contentResolver,
                android.provider.Settings.Secure.ANDROID_ID
              ).orEmpty()
            } catch (_: Exception) {
              ""
            }
            if (localAndroidId.isNotBlank() && incomingAndroidId == localAndroidId) {
              return
            }
          }
        }
        val rawArr = m.optJSONArray("apps")
        val key = m.optString("blobKey", "")
        val jsonText = when {
          rawArr != null -> rawArr.toString()
          key.isNotBlank() -> downloadLargeBlob(key)
          else -> null
        }
        val todayIso = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val startOfTodayMs = com.example.util.DeviceUsageTracker.getStartOfTodayMidnightMillis()
        val pktDateIso = m.optString("usageDateIso", "")
        val pktTs = m.optLong("timestamp", m.optLong("ts", 0L))
        val isFromToday = if (pktDateIso.isNotBlank()) pktDateIso == todayIso else pktTs >= startOfTodayMs

        if (!jsonText.isNullOrBlank()) {
          try {
            val arr = JSONArray(jsonText)
            val parsed = mutableListOf<AppControlEntity>()
            val seenPkgs = HashSet<String>()
            val seenNames = HashSet<String>()
            for (i in 0 until arr.length()) {
              val o = arr.getJSONObject(i)
              val pkg = o.optString("packageName", "").trim()
              val pkgKey = pkg.lowercase()
              val appName = o.optString("appName", pkg).trim()
              val nameKey = appName.lowercase()
              if (pkg.isNotBlank() &&
                  !pkgKey.contains("kidsguard") &&
                  !nameKey.contains("kidsguard") &&
                  !nameKey.contains("родительский контроль") &&
                  seenPkgs.add(pkgKey) &&
                  seenNames.add(nameKey)
              ) {
                val authRule = authoritativeAppRules["${cid}_$pkgKey"] ?: authoritativeAppRules["${rawCid}_$pkgKey"]
                val remoteBlocked = o.optBoolean("isBlocked", false)
                val ctxForRule = DirectP2pSocketEngine.appContext
                val persistedParentOverride = if (DirectP2pSocketEngine.currentRole != "CHILD" && ctxForRule != null) {
                  val ov = com.example.util.BootPrefs.getParentAppBlockOverride(ctxForRule, cid, pkgKey)
                    ?: com.example.util.BootPrefs.getParentAppBlockOverride(ctxForRule, rawCid, pkgKey)
                  if (ov != null && ov == remoteBlocked) {
                    com.example.util.BootPrefs.clearParentAppBlockOverrideIfConfirmed(ctxForRule, cid, pkgKey, remoteBlocked)
                    com.example.util.BootPrefs.clearParentAppBlockOverrideIfConfirmed(ctxForRule, rawCid, pkgKey, remoteBlocked)
                  }
                  ov
                } else null
                // Авторитетные правила блокировки/лимитов родителя (в ОЗУ и энергонезависимом BootPrefs)
                // переживают перезапуск телефона родителя: устаревший APPS_LIST от ребёнка никогда не сбросит блокировку!
                val resolvedBlocked = authRule?.first ?: persistedParentOverride ?: remoteBlocked
                val resolvedLimit = authRule?.second ?: o.optInt("dailyLimitMinutes", 0)
                parsed.add(
                  AppControlEntity(
                    id = "${cid}_$pkgKey".hashCode().toLong(),
                    childId = cid,
                    packageName = pkg,
                    appName = appName,
                    category = o.optString("category", "Другое"),
                    dailyLimitMinutes = resolvedLimit,
                    usedMinutesToday = if (isFromToday) o.optInt("usedMinutesToday", 0) else 0,
                    isBlocked = resolvedBlocked,
                    iconType = o.optString("iconType", "other"),
                    isEducational = o.optBoolean("isEducational", false)
                  )
                )
              }
            }
            if (parsed.isNotEmpty()) {
              appsCache[cid] = parsed
              if (rawCid != cid) {
                appsCache[rawCid] = parsed.map { it.copy(childId = rawCid) }
              }
            }
          } catch (_: Exception) {}
        }
      }
      "APP_PATCH" -> {
        val pkg = m.optString("packageName", "").trim()
        val pkgKey = pkg.lowercase()
        val blockedVal = if (m.has("isBlocked")) m.optBoolean("isBlocked") else null
        val limitVal = if (m.has("dailyLimitMinutes")) m.optInt("dailyLimitMinutes") else null
        val tempAllowUntilVal = if (m.has("tempAllowUntilMs")) m.optLong("tempAllowUntilMs", 0L) else null
        val senderModel = m.optString("senderModel", "").trim().ifBlank { "Телефон родителя" }
        if (pkgKey.isNotBlank()) {
          if (blockedVal != null || limitVal != null) {
            val prevRule = authoritativeAppRules["${cid}_$pkgKey"]
            authoritativeAppRules["${cid}_$pkgKey"] = Triple(
              blockedVal ?: prevRule?.first,
              limitVal ?: prevRule?.second,
              now
            )
          }
          if (blockedVal == true) {
            recordOneTimeAppAllow(cid, pkgKey, 0L)
          } else if (tempAllowUntilVal != null) {
            recordOneTimeAppAllow(cid, pkgKey, tempAllowUntilVal)
          }
        }
        val current = appsCache[cid]?.toMutableList()
        if (current != null) {
          val idx = current.indexOfFirst { it.packageName.equals(pkg, ignoreCase = true) }
          if (idx >= 0) {
            var item = current[idx]
            if (blockedVal != null) item = item.copy(isBlocked = blockedVal)
            if (limitVal != null) item = item.copy(dailyLimitMinutes = limitVal)
            current[idx] = item
            appsCache[cid] = current
          }
        }
        // Мгновенно синхронизируем изменение блокировки/лимита/разового разрешения строго для целевого childId
        val ctx = DirectP2pSocketEngine.appContext
        if (ctx != null && pkg.isNotBlank()) {
          if (DirectP2pSocketEngine.currentRole == "CHILD" && tempAllowUntilVal != null) {
            val remMin = com.example.util.BootPrefs.remainingOneTimeAppAllowMinutes(tempAllowUntilVal, now)
            com.example.service.KidsGuardAccessibilityService.applyRemoteOneTimeAppAllow(ctx, pkg, remMin)
          }
          if (DirectP2pSocketEngine.currentRole == "CHILD" && blockedVal != null) {
            val prevBlocked = com.example.util.BootPrefs.isPackageBlocked(ctx, pkg)
            val appLabel = com.example.util.DeviceUsageTracker.getFriendlyAppLabel(ctx, pkg)
            com.example.util.DeviceControlDebugger.logAppBlockAudit(
              packageName = pkg,
              appLabel = appLabel,
              oldBlocked = prevBlocked,
              newBlocked = blockedVal,
              actor = "Родитель ($senderModel)",
              channel = "APP_PATCH (P2P/MQTT)",
              source = "CHILD"
            )
            com.example.util.BootPrefs.saveBlockedPackage(ctx, pkg, blockedVal, explicit = true)
            com.example.service.KidsGuardAccessibilityService.instance?.setPackageBlockedImmediate(pkg, blockedVal)
          } else if (DirectP2pSocketEngine.currentRole != "CHILD" && blockedVal != null) {
            // Синхронизация между двумя родителями: сохраняем явное решение второго родителя в BootPrefs
            com.example.util.BootPrefs.saveParentAppBlockOverride(ctx, cid, pkg, blockedVal, now)
          }
          try {
            val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
            if (DirectP2pSocketEngine.currentRole == "CHILD") {
              if (blockedVal != null) dao.setAppBlockedByPackageGlobal(pkg, blockedVal)
              if (limitVal != null) dao.setAppLimitByPackageGlobal(pkg, limitVal)
            } else {
              val dbApps = dao.getAppsForChildOnce(cid)
              val targetApp = dbApps.firstOrNull { it.packageName.trim().equals(pkg, ignoreCase = true) }
              if (targetApp != null) {
                if (blockedVal != null) {
                  dao.setAppBlocked(targetApp.id, blockedVal)
                }
                if (limitVal != null) {
                  dao.setAppLimit(targetApp.id, limitVal)
                }
              }
            }
          } catch (_: Exception) {}
        }
      }
      "MASTER_PIN_SYNC" -> {
        val ctx = DirectP2pSocketEngine.appContext
        val cleanMsgCode = DirectP2pSocketEngine.normalizePairingCode(m.optString("pairingCode", ""))
        val incomingPin = m.optString("masterPin", "").filter { it.isDigit() }
        if (ctx != null && cleanMsgCode.length >= 6 && incomingPin.length in 4..8) {
          val matchesFamilyCode = if (DirectP2pSocketEngine.currentRole == "CHILD") {
            val ownCode = DirectP2pSocketEngine.normalizePairingCode(
              com.example.util.BootPrefs.getPairingCode(ctx)
            )
            ownCode.length >= 6 && ownCode == cleanMsgCode
          } else {
            val cachedMatch = childrenCache.values.any {
              DirectP2pSocketEngine.normalizePairingCode(it.pairingCode) == cleanMsgCode
            }
            cachedMatch || try {
              val dbKids = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao().getAllChildrenOnce()
              dbKids.any { DirectP2pSocketEngine.normalizePairingCode(it.pairingCode) == cleanMsgCode }
            } catch (_: Exception) {
              false
            }
          }
          if (matchesFamilyCode) {
            val incomingPinTs = m.optLong("pinUpdatedAtMs", m.optLong("ts", 0L))
            val senderModel = m.optString("senderModel", "").trim().ifBlank { "Устройство семьи" }
            applySyncedUnifiedMasterPinAsync(
              incomingPin = incomingPin,
              incomingPinTs = incomingPinTs,
              sourceLabel = "MQTT ($senderModel)"
            )
          }
        }
      }
      "PARENT_POLICY_SYNC" -> {
        val policyTs = m.optLong("timestamp", now)
        val isExplicitUserChange = m.optBoolean("isExplicitUserChange", false)
        val senderModel = m.optString("senderModel", "").trim().ifBlank { "Телефон родителя" }
        val explicitUnblockedSet: Set<String>? = if (m.has("explicitUnblockedPackages")) {
          val arr = m.optJSONArray("explicitUnblockedPackages") ?: JSONArray()
          val set = HashSet<String>()
          for (i in 0 until arr.length()) {
            val pkg = arr.optString(i, "").trim().lowercase()
            if (pkg.isNotBlank()) set.add(pkg)
          }
          set
        } else null
        val blockedArr = m.optJSONArray("blockedPackages") ?: JSONArray()
        val limitsObj = m.optJSONObject("appLimits") ?: JSONObject()
        val blockedSet = HashSet<String>()
        for (i in 0 until blockedArr.length()) {
          val pkg = blockedArr.optString(i, "").trim().lowercase()
          if (pkg.isNotBlank()) blockedSet.add(pkg)
        }
        val limitsMap = HashMap<String, Int>()
        val limitKeys = limitsObj.keys()
        while (limitKeys.hasNext()) {
          val k = limitKeys.next().trim().lowercase()
          if (k.isNotBlank()) {
            limitsMap[k] = limitsObj.optInt(k, 0).coerceAtLeast(0)
          }
        }
        val ctx = DirectP2pSocketEngine.appContext
        val hasLockField = m.has("isDeviceLocked")
        val policyLocked = if (hasLockField) m.optBoolean("isDeviceLocked", false) else null
        val policyLockTs = m.optLong("lockUpdatedAtMs", policyTs)
        val policyLockReason = m.optString("lockReason", "").takeIf { it.isNotBlank() }
        val policyProtectSettings = if (m.has("protectSettings")) m.optBoolean("protectSettings", true) else null
        val policyAllowLocalPin = if (m.has("allowLocalPinUnlock")) m.optBoolean("allowLocalPinUnlock", true) else null
        val policyA11yShield = if (m.has("a11yTamperShield")) m.optBoolean("a11yTamperShield", true) else null
        val policyDohBlock = if (m.has("dohBlockEnabled")) m.optBoolean("dohBlockEnabled", true) else null
        val policyShadeGuard = if (m.has("shadeGuardEnabled")) m.optBoolean("shadeGuardEnabled", true) else null
        val policyDnsFilter = if (m.has("dnsFilterEnabled")) m.optBoolean("dnsFilterEnabled", true) else null
        val policyMasterPin = m.optString("masterPin", "").trim().takeIf { it.length >= 4 }
        val policyDailyScreenLimit = if (m.has("dailyScreenLimitMinutes")) {
          m.optInt("dailyScreenLimitMinutes", -1).takeIf { it >= 0 }
        } else null

        if (ctx != null && DirectP2pSocketEngine.currentRole == "CHILD") {
          val localBlockedBefore = com.example.util.BootPrefs.getBlockedPackages(ctx)
          val localPolicyTs = com.example.util.BootPrefs.getPolicyUpdatedAtMs(ctx)
          val explicitlyUnblockedLocally = com.example.util.BootPrefs.getExplicitlyUnblockedPackages(ctx)
          val mergeDecision = evaluateIncomingParentPolicyApps(
            currentBlockedPackages = localBlockedBefore,
            incomingBlockedPackages = blockedSet,
            policyTs = policyTs,
            localPolicyUpdatedAtMs = localPolicyTs,
            isExplicitUserChange = isExplicitUserChange,
            explicitUnblockedPackages = explicitUnblockedSet,
            explicitlyUnblockedLocally = explicitlyUnblockedLocally
          )
          // Pro 33: Если на брокере висит старый retained-пакет PARENT_POLICY_SYNC (старше 60с),
          // автоматически стираем его на всех активных MQTT-брокерах, чтобы он больше не приходил.
          if (policyTs > 0L && localPolicyTs > 0L && (localPolicyTs - policyTs) >= 60_000L) {
            val staleAgeSec = (localPolicyTs - policyTs) / 1000L
            val packetCode = m.optString("pairingCode", "").trim()
              .ifBlank { com.example.util.BootPrefs.getPairingCode(ctx) }
            purgeStaleRetainedPolicyTopicsIfNeeded(
              targetIds = linkedSetOf(cid, rawCid),
              pairingCode = packetCode,
              minIntervalMs = 60_000L,
              logSource = "CHILD",
              reason = "Удалён устаревший retained-пакет политики на MQTT (возраст ${staleAgeSec}с)"
            )
          }
          // Логируем каждую отклонённую попытку авто-разблокировки (устаревший пакет или фоновый sync со 2-го телефона!)
          for (protectedPkg in mergeDecision.protectedFromUnblock) {
            val appLabel = com.example.util.DeviceUsageTracker.getFriendlyAppLabel(ctx, protectedPkg)
            com.example.util.DeviceControlDebugger.logAppBlockAutoResetPrevented(
              packageName = protectedPkg,
              appLabel = appLabel,
              channel = "PARENT_POLICY_SYNC ($senderModel)",
              reason = mergeDecision.reason
            )
          }
          // Pro 37: Логируем отклонённую фоновую авто-блокировку приложения, которое другой родитель явно разблокировал!
          for (reblockPkg in mergeDecision.protectedFromReblock) {
            val appLabel = com.example.util.DeviceUsageTracker.getFriendlyAppLabel(ctx, reblockPkg)
            com.example.util.DeviceControlDebugger.logAppBlockAutoResetPrevented(
              packageName = reblockPkg,
              appLabel = appLabel,
              channel = "PARENT_POLICY_SYNC ($senderModel)",
              reason = "Фоновый авто-синк от 2-го телефона родителя не может повторно заблокировать недавно разблокированное приложение"
            )
          }
          val effectiveBlocked = mergeDecision.effectiveBlockedPackages
          val allKnownPkgs = HashSet<String>().apply {
            addAll(effectiveBlocked)
            addAll(localBlockedBefore)
            addAll(blockedSet)
            addAll(limitsMap.keys)
            appsCache[cid]?.forEach { add(it.packageName.trim().lowercase()) }
          }
          // Аудит реальных переходов блокировок (только если что-то действительно изменилось!)
          for (addedPkg in (effectiveBlocked - localBlockedBefore)) {
            val appLabel = com.example.util.DeviceUsageTracker.getFriendlyAppLabel(ctx, addedPkg)
            com.example.util.DeviceControlDebugger.logAppBlockAudit(
              packageName = addedPkg,
              appLabel = appLabel,
              oldBlocked = false,
              newBlocked = true,
              actor = "Родитель ($senderModel)",
              channel = if (isExplicitUserChange) "PARENT_POLICY_SYNC (ручное)" else "PARENT_POLICY_SYNC (авто-синк)",
              source = "CHILD"
            )
          }
          for (removedPkg in (localBlockedBefore - effectiveBlocked)) {
            val appLabel = com.example.util.DeviceUsageTracker.getFriendlyAppLabel(ctx, removedPkg)
            com.example.util.DeviceControlDebugger.logAppBlockAudit(
              packageName = removedPkg,
              appLabel = appLabel,
              oldBlocked = true,
              newBlocked = false,
              actor = "Родитель ($senderModel)",
              channel = "PARENT_POLICY_SYNC (явная разблокировка)",
              source = "CHILD",
              details = "explicit=$isExplicitUserChange"
            )
          }

          for (pkgKey in allKnownPkgs) {
            val isBlk = effectiveBlocked.contains(pkgKey)
            val lim = limitsMap[pkgKey] ?: 0
            authoritativeAppRules["${cid}_$pkgKey"] = Triple(isBlk, lim, maxOf(policyTs, localPolicyTs))
            authoritativeAppRules["${rawCid}_$pkgKey"] = Triple(isBlk, lim, maxOf(policyTs, localPolicyTs))
          }
          val localLockTs = com.example.util.BootPrefs.getDeviceLockUpdatedAtMs(ctx)
          val localLockedNow = com.example.util.BootPrefs.isDeviceLocked(ctx)
          val shouldApplyPolicyLock = policyLocked != null && shouldApplyIncomingLockState(
            incomingLocked = policyLocked,
            incomingTs = policyLockTs,
            localLocked = localLockedNow,
            localLockTs = localLockTs,
            nowMs = now
          )
          com.example.util.BootPrefs.applyAuthoritativeParentPolicy(
            context = ctx,
            blockedPackages = effectiveBlocked,
            limitsMap = limitsMap,
            policyTimestampMs = maxOf(policyTs, localPolicyTs),
            isDeviceLocked = if (shouldApplyPolicyLock) policyLocked else null,
            lockReason = policyLockReason,
            protectSettings = policyProtectSettings,
            allowLocalPinUnlock = policyAllowLocalPin,
            masterPin = policyMasterPin,
            a11yTamperShield = policyA11yShield,
            dohBlockEnabled = policyDohBlock,
            shadeGuardEnabled = policyShadeGuard,
            dnsFilterEnabled = policyDnsFilter,
            dailyScreenLimitMinutes = policyDailyScreenLimit
          )
          // Pro 30/32: Синхронизируем итоговый чёрный список и лимиты напрямую в Room DB ребёнка,
          // чтобы последующий Flow/REFRESH_APPS не увидел старый isBlocked в Room!
          try {
            val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
            if (policyDailyScreenLimit != null) {
              dao.setChildDailyLimit(cid, policyDailyScreenLimit)
            }
            val roomApps = dao.getAllAppsOnce()
            val roomPkgs = roomApps.map { it.packageName.trim().lowercase() }.toSet()
            for (pkgKey in (allKnownPkgs + roomPkgs)) {
              if (pkgKey.isBlank() || pkgKey.contains("kidsguard")) continue
              val shouldBeBlocked = effectiveBlocked.contains(pkgKey)
              val existingRow = roomApps.firstOrNull { it.packageName.trim().equals(pkgKey, ignoreCase = true) }
              if (existingRow != null && existingRow.isBlocked != shouldBeBlocked) {
                dao.setAppBlockedByPackageGlobal(pkgKey, shouldBeBlocked)
              }
              val targetLim = limitsMap[pkgKey]
              if (existingRow != null && targetLim != null && existingRow.dailyLimitMinutes != targetLim) {
                dao.setAppLimitByPackageGlobal(pkgKey, targetLim)
              }
            }
          } catch (_: Exception) {}
          if (policyA11yShield == false) {
            com.example.service.LockOverlayService.hideA11yTamperShield(ctx)
          }
          if (policyDohBlock != null) {
            com.example.service.KidsGuardDnsFilterVpnService.dohBlockEnabledCache = policyDohBlock
          }
          if (policyDnsFilter != null) {
            com.example.service.KidsGuardDnsFilterVpnService.applyEnabledState(ctx, policyDnsFilter)
          }
          val a11y = com.example.service.KidsGuardAccessibilityService.instance
          for (pkgKey in allKnownPkgs) {
            a11y?.setPackageBlockedImmediate(pkgKey, effectiveBlocked.contains(pkgKey))
          }
          if (policyMasterPin != null) {
            try {
              val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
              val existingCfg = dao.getFamilyConfigOnce()
              val pinExplicitlyUpdated = m.optBoolean("pinExplicitlyUpdated", false)
              val isFreshPolicy = policyTs <= 0L || localPolicyTs <= 0L || policyTs >= localPolicyTs
              val authoritativePin = if (pinExplicitlyUpdated && isFreshPolicy) {
                policyMasterPin
              } else {
                com.example.util.BootPrefs.resolveAuthoritativePin(
                  roomMasterPin = policyMasterPin,
                  roomUninstallPin = existingCfg?.childUninstallPin,
                  bootPrefsPin = com.example.util.BootPrefs.getMasterPin(ctx)
                )
              }
              com.example.util.BootPrefs.saveMasterPin(
                ctx,
                authoritativePin,
                explicitUserChange = pinExplicitlyUpdated && isFreshPolicy
              )
              dao.updateMasterPin(authoritativePin)
              dao.updateChildUninstallPin(authoritativePin)
              if (pinExplicitlyUpdated && isFreshPolicy || authoritativePin != com.example.util.BootPrefs.DEFAULT_PIN) {
                com.example.util.BootPrefs.resetPinFailures(ctx)
              }
            } catch (_: Exception) {}
          }
          if (shouldApplyPolicyLock && policyLocked != null) {
            setLocalAuthoritativeLock(cid, policyLocked, policyLockTs)
            try {
              val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
              dao.setChildDeviceLocked(cid, policyLocked)
            } catch (_: Exception) {}
            if (policyLocked) {
              com.example.util.DeviceTotalLockManager.enforceTotalLock(
                ctx,
                policyLockReason ?: com.example.util.BootPrefs.getDeviceLockReason(ctx)
              )
            } else {
              com.example.util.DeviceTotalLockManager.releaseTotalLock(ctx)
            }
          }
        } else if (ctx != null) {
          // Pro 35: Синхронизируем единый PIN-код и на втором телефоне РОДИТЕЛЯ!
          if (policyMasterPin != null) {
            try {
              val pinExplicitlyUpdated = m.optBoolean("pinExplicitlyUpdated", false)
              val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
              val existingCfg = dao.getFamilyConfigOnce()
              val localPin = com.example.util.BootPrefs.resolveAuthoritativePin(
                roomMasterPin = existingCfg?.parentMasterPin,
                roomUninstallPin = existingCfg?.childUninstallPin,
                bootPrefsPin = com.example.util.BootPrefs.getMasterPin(ctx)
              )
              val shouldApplyPinOnParent = pinExplicitlyUpdated ||
                (localPin == com.example.util.BootPrefs.DEFAULT_PIN && policyMasterPin != com.example.util.BootPrefs.DEFAULT_PIN)
              if (shouldApplyPinOnParent && policyMasterPin != localPin) {
                com.example.util.BootPrefs.saveMasterPin(ctx, policyMasterPin, explicitUserChange = true)
                com.example.util.BootPrefs.resetPinFailures(ctx)
                dao.updateMasterPin(policyMasterPin)
                dao.updateChildUninstallPin(policyMasterPin)
                com.example.util.DeviceControlDebugger.logEventImmediate(
                  action = "СМЕНА_PIN",
                  details = "Получен обновлённый единый PIN-код от родителя ($senderModel) — применён на этом устройстве",
                  status = "SUCCESS",
                  source = "PARENT"
                )
              }
            } catch (_: Exception) {}
          }
          // На телефоне РОДИТЕЛЯ принимаем синхронизацию правил от второго родителя ТОЛЬКО при явном изменении!
          if (isExplicitUserChange) {
            val allKnownPkgs = HashSet<String>()
            allKnownPkgs.addAll(blockedSet)
            allKnownPkgs.addAll(limitsMap.keys)
            appsCache[cid]?.forEach { allKnownPkgs.add(it.packageName.trim().lowercase()) }
            for (pkgKey in allKnownPkgs) {
              val isBlk = blockedSet.contains(pkgKey)
              val lim = limitsMap[pkgKey] ?: 0
              authoritativeAppRules["${cid}_$pkgKey"] = Triple(isBlk, lim, policyTs)
              authoritativeAppRules["${rawCid}_$pkgKey"] = Triple(isBlk, lim, policyTs)
            }
            for (targetCid in linkedSetOf(cid, rawCid)) {
              val current = appsCache[targetCid]?.toMutableList() ?: continue
              for (i in current.indices) {
                val pkgKey = current[i].packageName.trim().lowercase()
                val isBlk = blockedSet.contains(pkgKey)
                val lim = limitsMap[pkgKey] ?: current[i].dailyLimitMinutes
                current[i] = current[i].copy(isBlocked = isBlk, dailyLimitMinutes = lim)
              }
              appsCache[targetCid] = current
            }
          }
          if (policyLocked != null && policyLockTs > 0L) {
            // Второй телефон РОДИТЕЛЯ тоже синхронизирует статус блокировки экрана из PARENT_POLICY_SYNC!
            val existingParentAuth = authoritativeLockState[cid]
            val currentParentLocked = existingParentAuth?.first ?: (childrenCache[cid]?.isDeviceLocked == true)
            val currentParentTs = existingParentAuth?.second ?: 0L
            val inParentGrace = now < (lockToggleGraceUntilMs[cid] ?: 0L)
            if (!inParentGrace && shouldApplyIncomingLockState(
                incomingLocked = policyLocked,
                incomingTs = policyLockTs,
                localLocked = currentParentLocked,
                localLockTs = currentParentTs,
                nowMs = now
              )) {
              setLocalAuthoritativeLock(cid, policyLocked, policyLockTs)
              try {
                val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
                dao.setChildDeviceLocked(cid, policyLocked)
              } catch (_: Exception) {}
            }
          }
          try {
            val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
            val dbApps = dao.getAppsForChildOnce(cid)
            for (app in dbApps) {
              val pkgKey = app.packageName.trim().lowercase()
              val shouldBlock = blockedSet.contains(pkgKey)
              val newLimit = limitsMap[pkgKey] ?: app.dailyLimitMinutes
              if (app.isBlocked != shouldBlock || app.dailyLimitMinutes != newLimit) {
                dao.updateApp(app.copy(isBlocked = shouldBlock, dailyLimitMinutes = newLimit))
              }
            }
          } catch (_: Exception) {}
        }
      }
      "CHAT" -> {
        val ts = m.optLong("timestamp", m.optLong("ts", now))
        // Отбрасываем только старые пакеты старше 15 минут (устойчивость к разнице часов между телефонами)
        if (kotlin.math.abs(now - ts) > 900_000L) return
        // Не пропускаем старые сообщения до метки последней очистки чата
        val clearedCutoff = getChatClearedAt(cid)
        if (clearedCutoff > 0L && ts <= clearedCutoff) return
        val senderRole = m.optString("senderRole", m.optString("sender", "PARENT")).ifBlank { "PARENT" }
        val senderName = m.optString("senderName", m.optString("childName", ""))
        val text = m.optString("text", "").trim()
        val isAttention = m.optBoolean("isAttentionSignal", m.optBoolean("attention", false))
        if (text.isNotBlank()) {
          if (senderRole.equals("CHILD", ignoreCase = true)) {
            markChildSeen(cid)
          }
          // Сразу гасим индикатор «печатает...» от этого отправителя, так как сообщение уже пришло
          typingExpiryMap.remove("${cid}_${senderRole.uppercase()}")
          typingExpiryMap.remove("${rawCid}_${senderRole.uppercase()}")
          typingExpiryMap.remove("ANY_${senderRole.uppercase()}")
          _chatTypingFlow.value = HashMap(typingExpiryMap)

          val chatEntity = ChatMessageEntity(
            id = ts,
            childId = cid,
            senderRole = senderRole,
            senderName = senderName,
            text = text,
            timestamp = ts,
            isRead = false,
            isAttentionSignal = isAttention
          )
          val list = chatCache.getOrPut(cid) { mutableListOf() }
          var added = false
          synchronized(list) {
            if (list.none { kotlin.math.abs(it.timestamp - ts) < 10_000L && it.text.trim() == text && it.senderRole == senderRole }) {
              list.add(chatEntity)
              added = true
            }
          }
          if (added) {
            _incomingChatsFlow.tryEmit(chatEntity)
          }
        }
      }
      "CHAT_READ" -> {
        val readerRole = m.optString("readerRole", "").trim().uppercase()
        if (readerRole == "CHILD" || readerRole == "PARENT") {
          if (readerRole == "CHILD") {
            markChildSeen(cid)
          }
          val senderToMark = if (readerRole == "CHILD") "PARENT" else "CHILD"
          for (targetCid in linkedSetOf(cid, rawCid)) {
            val list = chatCache[targetCid]
            if (list != null) {
              synchronized(list) {
                for (i in list.indices) {
                  if (list[i].senderRole.equals(senderToMark, ignoreCase = true) && !list[i].isRead) {
                    list[i] = list[i].copy(isRead = true)
                  }
                }
              }
            }
          }
          _chatReadReceiptsFlow.tryEmit(Pair(cid, readerRole))
        }
      }
      "CHAT_TYPING" -> {
        val senderRole = m.optString("senderRole", "").trim().uppercase()
        val isTyping = m.optBoolean("isTyping", false)
        if (senderRole == "CHILD" || senderRole == "PARENT") {
          if (senderRole == "CHILD") {
            markChildSeen(cid)
          }
          val exp = now + 4_500L
          for (key in listOf("${cid}_$senderRole", "${rawCid}_$senderRole", "ANY_$senderRole")) {
            if (isTyping) {
              typingExpiryMap[key] = exp
            } else {
              typingExpiryMap.remove(key)
            }
          }
          _chatTypingFlow.value = HashMap(typingExpiryMap)
        }
      }
      "CHAT_CLEAR" -> {
        val clearedAt = m.optLong("clearedAt", m.optLong("cleared_at", m.optLong("timestamp", now))).takeIf { it > 0L } ?: now
        val clearPc = m.optBoolean("clearPc", false)
        recordChatClearedLocally(cid, clearedAt)
        if (rawCid > 0L && rawCid != cid) {
          recordChatClearedLocally(rawCid, clearedAt)
        }
        _chatClearedFlow.tryEmit(Triple(cid, clearedAt, clearPc))
      }
      "ALERT" -> {
        val ts = m.optLong("timestamp", m.optLong("ts", now))
        if (kotlin.math.abs(now - ts) > 900_000L) return
        val id = m.optLong("id", ts)
        val alertType = m.optString("alertType", "GENERAL")
        val payloadStr = m.optString("payload", "")
        if (alertType == "REMOTE_UPDATE_COMPLETED" && payloadStr.isNotBlank()) {
          setAuthoritativeChildCoreVersion(cid, payloadStr)
        }
        if (alertType == "SOS" && payloadStr.contains(",")) {
          val parts = payloadStr.split(",")
          val sosLat = parts.getOrNull(0)?.trim()?.toDoubleOrNull() ?: 0.0
          val sosLng = parts.getOrNull(1)?.trim()?.toDoubleOrNull() ?: 0.0
          if (sosLat != 0.0 && sosLng != 0.0 && !LiveLocationTracker.isEmulatorSyntheticUsLocation(sosLat, sosLng)) {
            childrenCache[cid]?.let { prev ->
              childrenCache[cid] = prev.copy(
                lastLocationLat = sosLat,
                lastLocationLng = sosLng,
                lastLocationTime = ts
              )
              _liveChildrenFlow.value = deduplicateChildrenCache()
            }
          }
        }
        if (ts <= clearedAllAlertsBeforeMs || deletedAlertTimestamps.any { kotlin.math.abs(it - ts) < 2500L }) {
          return
        }
        val alertEntity = AlertNotificationEntity(
          id = id,
          childId = cid,
          type = alertType,
          title = m.optString("title", ""),
          message = m.optString("message", ""),
          extraPayload = payloadStr,
          timestamp = ts,
          isRead = false
        )
        val isDuplicate = alertsCache.values.any {
          it.type == alertType && it.childId == cid && kotlin.math.abs(it.timestamp - ts) < 10_000L
        }
        alertsCache[id] = alertEntity
        if (!isDuplicate) {
          _incomingAlertsFlow.tryEmit(alertEntity)
        }
      }
      "CHILD_DEBUG_LOGS" -> {
        val arr = m.optJSONArray("logs") ?: return
        val childVer = m.optString("childAppVersion", BuildConfig.VERSION_NAME).ifBlank { BuildConfig.VERSION_NAME }
        com.example.util.DeviceControlDebugger.ingestRemoteChildLogs(cid, arr, childVer)
      }
      "RULES_LIST" -> {
        val arr = m.optJSONArray("rules") ?: return
        val parsed = mutableListOf<com.example.data.model.ContentRuleEntity>()
        for (i in 0 until arr.length()) {
          val o = arr.optJSONObject(i) ?: continue
          val rType = o.optString("ruleType", "")
          val rVal = o.optString("value", "")
          if (rType.isNotBlank() && rVal.isNotBlank()) {
            parsed.add(
              com.example.data.model.ContentRuleEntity(
                id = o.optLong("id", 0L),
                ruleType = rType,
                value = rVal,
                displayName = o.optString("displayName", rVal),
                isBlocked = o.optBoolean("isBlocked", true),
                hitsCount = o.optInt("hitsCount", 0)
              )
            )
          }
        }
        if (parsed.isNotEmpty()) {
          _contentRulesFlow.value = parsed
        }
      }
    }
  }

  suspend fun publishChildProfile(child: ChildProfileEntity, isChildDevice: Boolean) {
    if (child.name.equals("test", ignoreCase = true)) return
    val resolvedId = resolveCanonicalChildId(child.id, child.pairingCode, child.name)
    deletedChildIds.remove(resolvedId)
    val existing = childrenCache[resolvedId] ?: childrenCache[child.id]
    val mergedBattery = when {
      isChildDevice && child.batteryLevel in 1..100 -> child.batteryLevel
      existing != null && existing.batteryLevel in 1..100 -> existing.batteryLevel
      else -> -1
    }
    val hasValidLoc = isChildDevice &&
      !LiveLocationTracker.isEmulatorSyntheticUsLocation(child.lastLocationLat, child.lastLocationLng) &&
      child.lastLocationLat != 0.0 && child.lastLocationLng != 0.0
    val lat = if (hasValidLoc) child.lastLocationLat else (existing?.lastLocationLat ?: 0.0)
    val lng = if (hasValidLoc) child.lastLocationLng else (existing?.lastLocationLng ?: 0.0)
    val addr = if (hasValidLoc) {
      if (child.lastLocationAddress.isBlank() || LiveLocationTracker.isStaleOrDemoAddress(child.lastLocationAddress)) {
        "Точные координаты GPS: %.5f, %.5f".format(lat, lng)
      } else child.lastLocationAddress
    } else (existing?.lastLocationAddress ?: "Ожидание точного GPS-сигнала с телефона ребёнка...")
    val locTime = if (hasValidLoc) child.lastLocationTime else (existing?.lastLocationTime ?: 0L)

    val authLock = getAuthoritativeLock(resolvedId)
    val resolvedLock = when {
      authLock != null -> authLock.first
      !isChildDevice -> child.isDeviceLocked
      existing != null -> existing.isDeviceLocked
      else -> child.isDeviceLocked
    }

    val resolvedName = when {
      isChildDevice && existing != null && !existing.name.startsWith("Ребёнок #") && child.name.startsWith("Ребёнок #") -> existing.name
      else -> child.name
    }
    val resolvedAge = when {
      isChildDevice && existing != null && existing.age != 10 && child.age == 10 -> existing.age
      isChildDevice && existing != null && !existing.name.startsWith("Ребёнок #") && child.name.startsWith("Ребёнок #") -> existing.age
      else -> child.age
    }

    val parentToggles = authoritativeParentToggles[resolvedId]
    val resolvedAllowMobileData = if (!isChildDevice) child.allowMobileData else (parentToggles?.allowMobileData ?: existing?.allowMobileData ?: child.allowMobileData)
    val resolvedGpsTracking = if (!isChildDevice) child.gpsTrackingEnabled else (parentToggles?.gpsTrackingEnabled ?: existing?.gpsTrackingEnabled ?: child.gpsTrackingEnabled)
    val resolvedNetworkLoc = if (!isChildDevice) child.networkLocationEnabled else (parentToggles?.networkLocationEnabled ?: existing?.networkLocationEnabled ?: child.networkLocationEnabled)
    val resolvedStudyMode = if (!isChildDevice) child.studyModeActive else (parentToggles?.studyModeActive ?: existing?.studyModeActive ?: child.studyModeActive)
    val resolvedDailyLimit = if (!isChildDevice) child.dailyScreenLimitMinutes else (parentToggles?.dailyScreenLimitMinutes ?: existing?.dailyScreenLimitMinutes ?: child.dailyScreenLimitMinutes)

    val normalizedVer = normalizeAppVersion(child.appVersion.ifBlank { BuildConfig.VERSION_NAME })
    val updated = child.copy(
      id = resolvedId,
      name = resolvedName,
      age = resolvedAge,
      batteryLevel = mergedBattery,
      isDeviceLocked = resolvedLock,
      allowMobileData = resolvedAllowMobileData,
      gpsTrackingEnabled = resolvedGpsTracking,
      networkLocationEnabled = resolvedNetworkLoc,
      studyModeActive = resolvedStudyMode,
      dailyScreenLimitMinutes = resolvedDailyLimit,
      lastLocationLat = lat,
      lastLocationLng = lng,
      lastLocationAddress = addr,
      lastLocationTime = locTime,
      appVersion = normalizedVer
    )
    childrenCache[resolvedId] = updated
    if (child.id != resolvedId) {
      childrenCache.remove(child.id)
    }
    _liveChildrenFlow.value = deduplicateChildrenCache()

    val todayIso = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
    val json = JSONObject().apply {
      put("type", "CHILD_STATE")
      put("id", updated.id)
      put("usageDateIso", todayIso)
      put("name", updated.name)
      put("age", updated.age)
      put("deviceModel", updated.deviceModel)
      put("pairingCode", updated.pairingCode)
      put("isPaired", updated.isPaired)
      put("batteryLevel", updated.batteryLevel)
      put("isDeviceLocked", updated.isDeviceLocked)
      put("dailyScreenLimitMinutes", updated.dailyScreenLimitMinutes)
      put("usedScreenTimeMinutes", updated.usedScreenTimeMinutes)
      put("studyModeActive", updated.studyModeActive)
      put("allowMobileData", updated.allowMobileData)
      put("gpsTrackingEnabled", updated.gpsTrackingEnabled)
      put("networkLocationEnabled", updated.networkLocationEnabled)
      put("appVersion", updated.appVersion)
      put("updatePending", updated.updatePending)
      put("colorHex", updated.colorHex)
      put("lastLocationLat", updated.lastLocationLat)
      put("lastLocationLng", updated.lastLocationLng)
      put("lastLocationAddress", updated.lastLocationAddress)
      put("lastLocationTime", updated.lastLocationTime)
      put("isChildDevice", isChildDevice)
      if (isChildDevice) {
        put("lanIp", DirectP2pSocketEngine.getLocalIpv4Address())
        DirectP2pSocketEngine.appContext?.let { ctx ->
          put("permissionsStatus", com.example.util.DeviceSecurityPermissionHelper.collectChildPermissionsStatusJson(ctx))
        }
      }
      put("ts", System.currentTimeMillis())
    }
    // НЕ retain: чтобы вчерашний заряд (78%) и старый статус никогда не хранились на брокерах!
    DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_STATE}/${updated.id}",
      json = json,
      retain = false
    )
    DirectP2pSocketEngine.broadcastUdpJson(json)
  }

  fun broadcastCachedChildrenOverLanUdp(targetIp: String? = null) {
    for (child in childrenCache.values) {
      if (deletedChildIds.contains(child.id)) continue
      val json = JSONObject().apply {
        put("type", "CHILD_STATE")
        put("id", child.id)
        put("name", child.name)
        put("age", child.age)
        put("deviceModel", child.deviceModel)
        put("pairingCode", child.pairingCode)
        put("isPaired", child.isPaired)
        put("batteryLevel", child.batteryLevel)
        put("isDeviceLocked", getAuthoritativeLock(child.id)?.first ?: child.isDeviceLocked)
        put("dailyScreenLimitMinutes", child.dailyScreenLimitMinutes)
        put("usedScreenTimeMinutes", child.usedScreenTimeMinutes)
        put("studyModeActive", child.studyModeActive)
        put("allowMobileData", child.allowMobileData)
        put("gpsTrackingEnabled", child.gpsTrackingEnabled)
        put("networkLocationEnabled", child.networkLocationEnabled)
        put("appVersion", child.appVersion)
        put("updatePending", child.updatePending)
        put("colorHex", child.colorHex)
        put("lastLocationLat", child.lastLocationLat)
        put("lastLocationLng", child.lastLocationLng)
        put("lastLocationAddress", child.lastLocationAddress)
        put("lastLocationTime", child.lastLocationTime)
        put("isChildDevice", false)
        put("ts", System.currentTimeMillis())
      }
      DirectP2pSocketEngine.broadcastUdpJson(json, targetIp)
    }
  }

  fun rebroadcastAllChildrenForPairing(requesterIp: String? = null) {
    val isChildRole = DirectP2pSocketEngine.currentRole == "CHILD"
    val boundCid = DirectP2pSocketEngine.thisDeviceBoundChildId
    for (child in childrenCache.values) {
      if (deletedChildIds.contains(child.id)) continue
      val isThisChildDevice = isChildRole && (boundCid <= 0L || boundCid == child.id)
      val json = JSONObject().apply {
        put("type", "CHILD_STATE")
        put("id", child.id)
        put("name", child.name)
        put("age", child.age)
        put("deviceModel", child.deviceModel)
        put("pairingCode", child.pairingCode)
        put("isPaired", child.isPaired)
        put("batteryLevel", child.batteryLevel)
        put("isDeviceLocked", getAuthoritativeLock(child.id)?.first ?: child.isDeviceLocked)
        put("dailyScreenLimitMinutes", child.dailyScreenLimitMinutes)
        put("usedScreenTimeMinutes", child.usedScreenTimeMinutes)
        put("studyModeActive", child.studyModeActive)
        put("allowMobileData", child.allowMobileData)
        put("gpsTrackingEnabled", child.gpsTrackingEnabled)
        put("networkLocationEnabled", child.networkLocationEnabled)
        put("appVersion", child.appVersion)
        put("updatePending", child.updatePending)
        put("colorHex", child.colorHex)
        put("lastLocationLat", child.lastLocationLat)
        put("lastLocationLng", child.lastLocationLng)
        put("lastLocationAddress", child.lastLocationAddress)
        put("lastLocationTime", child.lastLocationTime)
        put("isChildDevice", isThisChildDevice)
        if (isThisChildDevice) {
          put("lanIp", DirectP2pSocketEngine.getLocalIpv4Address())
        }
        put("ts", System.currentTimeMillis())
      }
      DirectP2pSocketEngine.broadcastUdpJson(json, requesterIp)
      DirectP2pSocketEngine.publishTcpSocketPacket(
        topic = "${DirectP2pSocketEngine.TOPIC_STATE}/${child.id}",
        json = json,
        retain = false
      )
    }
  }

  /**
   * Ответ ребёнка на PING родителя и Doze-пульс режима ожидания.
   * Публикуется в т.ч. с retain=true в выделенный топик TOPIC_DATA/pong_$targetId,
   * чтобы родитель сразу при входе видел, что телефон ребёнка ОНЛАЙН и находится в режиме ожидания («Экран выключен / Телефон не используется»).
   */
  internal fun shouldAllowPublishChildPongForRole(role: String): Boolean {
    return role.trim().equals("CHILD", ignoreCase = true)
  }

  suspend fun publishChildPong(childId: Long) {
    if (!shouldAllowPublishChildPongForRole(DirectP2pSocketEngine.currentRole)) {
      return
    }
    val rawId = if (childId > 0L) childId else 1L
    val authCode = resolveAuthoritativePairingCode(rawId)
    val targetId = resolveCanonicalChildId(rawId, authCode)
    val json = JSONObject().apply {
      put("type", "CHILD_PONG")
      put("id", targetId)
      if (authCode.isNotBlank()) {
        put("pairingCode", authCode)
      }
      put("isChildDevice", true)
      put("appVersion", BuildConfig.VERSION_NAME)
      put("lanIp", DirectP2pSocketEngine.getLocalIpv4Address())
      DirectP2pSocketEngine.appContext?.let { ctx ->
        val batt = com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(ctx)
        if (batt in 1..100) {
          put("batteryLevel", batt)
        }
        val isInteractive = com.example.util.DeviceUsageTracker.isInteractive(ctx)
        val isCharging = com.example.util.AppEnergyMeter.isCharging(ctx)
        put("screenInteractive", isInteractive)
        put("isCharging", isCharging)
        val activeLabel = if (!isInteractive) {
          val battStr = if (batt in 1..100) " • $batt%" else ""
          if (isCharging) {
            "🌙 Телефон не используется • Экран выключен (на зарядке$battStr)"
          } else {
            "🌙 Телефон не используется • Экран выключен$battStr"
          }
        } else {
          com.example.service.KidsGuardAccessibilityService.currentForegroundApp()
        }
        put("activeAppName", activeLabel)
        val permJson = com.example.util.DeviceSecurityPermissionHelper.collectChildPermissionsStatusJson(ctx)
        put("permissionsStatus", permJson)
        val childPin = com.example.util.BootPrefs.getMasterPin(ctx)
        if (childPin.length in 4..8 && childPin != com.example.util.BootPrefs.DEFAULT_PIN) {
          put("masterPin", childPin)
          put("masterPinUpdatedAtMs", com.example.util.BootPrefs.getMasterPinUpdatedAtMs(ctx))
        }
      }
      put("ts", System.currentTimeMillis())
      put("live", true)
    }
    val sentState = DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_STATE}/$targetId",
      json = json,
      retain = false
    )
    val retainedPongJson = JSONObject(json.toString()).apply {
      put("live", false)
    }
    val sentRetained = DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_DATA}/pong_$targetId",
      json = retainedPongJson,
      retain = true
    )
    // Pro 15: ОСНОВНОЙ канал — подтверждённая запись пульса + диагностики Xiaomi в Firebase Firestore!
    val cloudPulseOk = DirectP2pSocketEngine.appContext?.let { ctx ->
      try {
        FirestoreCloudBridge.publishConfirmedChildPulse(
          context = ctx,
          childId = targetId,
          rawPairingCode = authCode,
          pulseSource = "CHILD_PONG",
          activeAppOverride = json.optString("activeAppName", "")
        )
      } catch (_: Exception) {
        false
      }
    } ?: false
    if (cloudPulseOk || ((sentState || sentRetained) && DirectP2pSocketEngine.hasHealthyLiveWan(maxSilentMs = 95_000L))) {
      DirectP2pSocketEngine.markChildPongPublishedNow()
    }
    val isChildScreenOn = DirectP2pSocketEngine.appContext?.let {
      com.example.util.DeviceUsageTracker.isInteractive(it)
    } ?: true
    if (isChildScreenOn || DirectP2pSocketEngine.currentRole != "CHILD") {
      DirectP2pSocketEngine.broadcastUdpJson(json)
    }
    if (DirectP2pSocketEngine.currentRole == "CHILD" && isChildScreenOn && DirectP2pSocketEngine.isParentActivelyConnected()) {
      val now = System.currentTimeMillis()
      if (now - lastAutoChildLogsPushMs >= 1_200_000L) {
        lastAutoChildLogsPushMs = now
        publishChildDebugLogs(
          childId = targetId,
          fullDump = false,
          triggerReason = "Авто-выгрузка логов ребёнка при связи с родителем"
        )
      }
    }
  }

  @Volatile
  private var lastAutoChildLogsPushMs: Long = 0L

  fun publishChildOffline(childId: Long) {
    val rawId = if (childId > 0L) childId else 1L
    val authCode = resolveAuthoritativePairingCode(rawId)
    val targetId = resolveCanonicalChildId(rawId, authCode)
    val json = JSONObject().apply {
      put("type", "CHILD_OFFLINE")
      put("id", targetId)
      if (authCode.isNotBlank()) {
        put("pairingCode", authCode)
      }
      put("isChildDevice", true)
      put("ts", System.currentTimeMillis())
    }
    DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_STATE}/$targetId",
      json = json,
      retain = false
    )
    DirectP2pSocketEngine.broadcastUdpJson(json)
  }

  suspend fun publishChildFields(childId: Long, fields: Map<String, Any>) {
    val rawId = if (childId > 0) childId else 1L
    val explicitCode = (fields["pairingCode"] as? String)?.trim().orEmpty()
    val authCode = explicitCode.ifBlank { resolveAuthoritativePairingCode(rawId) }
    val targetId = resolveCanonicalChildId(rawId, authCode)
    if (fields.containsKey("isDeviceLocked")) {
      val locked = fields["isDeviceLocked"] as? Boolean ?: false
      setLocalAuthoritativeLock(targetId, locked)
    }
    val isFromChild = (fields["isChildDevice"] as? Boolean == true) ||
      fields.containsKey("batteryLevel") ||
      fields.containsKey("lastLocationLat")

    if (!isFromChild) {
      setAuthoritativeParentToggle(
        childId = targetId,
        allowMobileData = fields["allowMobileData"] as? Boolean,
        gpsTrackingEnabled = fields["gpsTrackingEnabled"] as? Boolean,
        networkLocationEnabled = fields["networkLocationEnabled"] as? Boolean,
        studyModeActive = fields["studyModeActive"] as? Boolean,
        dailyScreenLimitMinutes = fields["dailyScreenLimitMinutes"] as? Int
      )
    }

    val todayIso = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
    val patchJson = JSONObject().apply {
      put("type", "CHILD_PATCH")
      put("id", targetId)
      put("usageDateIso", todayIso)
      if (authCode.isNotBlank()) {
        put("pairingCode", authCode)
      }
      for ((k, v) in fields) {
        put(k, v)
      }
      put("isChildDevice", isFromChild)
      if (!isFromChild) {
        val senderModel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim()
        if (senderModel.isNotBlank()) put("senderModel", senderModel)
      }
      put("lanIp", DirectP2pSocketEngine.getLocalIpv4Address())
      put("ts", System.currentTimeMillis())
    }
    ingestImmediateStateJson(patchJson)

    // КРИТИЧНО (Пункт 3): Отправляем ТОЛЬКО точечный CHILD_PATCH без retain,
    // чтобы телефон ребёнка при отправке заряда батареи НИКОГДА не публиковал дефолтный
    // профиль с allowMobileData=true / gpsTrackingEnabled=true и не включал сам режимы GPS и Wi-Fi+4G!
    DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_STATE}/$targetId",
      json = patchJson,
      retain = false
    )
    DirectP2pSocketEngine.broadcastUdpJson(patchJson)
  }

  suspend fun publishDeleteChild(childId: Long) {
    // Pro 28: Читаем pairingCode ДО удаления из childrenCache, иначе getCachedChild вернёт код другого ребёнка!
    val cachedCode = childrenCache[childId]?.pairingCode
      ?: idAliasMap[childId]?.let { childrenCache[it]?.pairingCode }
      ?: ""
    deletedChildIds.add(childId)
    childrenCache.remove(childId)
    authoritativeLockState.remove(childId)
    lastChildTelemetryTsByChild.remove(childId)
    authoritativeParentToggles.remove(childId)
    appsCache.remove(childId)
    historyCache.remove(childId)
    chatCache.remove(childId)
    lastScreenPublishByChild.remove(childId)
    DirectP2pSocketEngine.clearDirectFrameForChild(childId)
    _liveChildrenFlow.value = childrenCache.values.sortedBy { it.id }
    val json = JSONObject().apply {
      put("type", "CHILD_DELETE")
      put("id", childId)
      put("childId", childId)
      if (cachedCode.isNotBlank()) put("pairingCode", cachedCode)
      put("ts", System.currentTimeMillis())
    }
    // v3.3.37 Pro 3: НИКОГДА не ставим retain = true на CHILD_DELETE, чтобы старый пакет удаления
    // через дни не стирал заново привязанного ребёнка при каждом переподключении к брокеру!
    DirectP2pSocketEngine.clearRetainedTopic("${DirectP2pSocketEngine.TOPIC_STATE}/$childId")
    DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_STATE}/$childId",
      json = json,
      retain = false
    )
  }

  private val pendingRemoteUpdateByChild = ConcurrentHashMap<Long, com.example.util.BootPrefs.PendingRemoteUpdateRecord>()

  @Volatile
  private var pendingUpdatesHydratedFromPrefs = false

  private const val PENDING_UPDATE_TTL_MS = 48L * 3600_000L
  private const val PENDING_UPDATE_REDISPATCH_INTERVAL_MS = 120_000L

  internal fun shouldLogStaleTelemetryDrop(isLiveRealtime: Boolean): Boolean = isLiveRealtime

  internal fun shouldRedispatchPendingUpdate(
    lastDispatchedAtMs: Long,
    nowMs: Long = System.currentTimeMillis(),
    minIntervalMs: Long = PENDING_UPDATE_REDISPATCH_INTERVAL_MS
  ): Boolean {
    if (lastDispatchedAtMs <= 0L) return true
    return (nowMs - lastDispatchedAtMs) >= minIntervalMs
  }

  private fun hydratePendingRemoteUpdatesFromPrefsIfNeeded() {
    if (pendingUpdatesHydratedFromPrefs) return
    val ctx = DirectP2pSocketEngine.appContext ?: return
    pendingUpdatesHydratedFromPrefs = true
    try {
      val persisted = com.example.util.BootPrefs.loadAllPendingRemoteUpdates(ctx, maxAgeMs = PENDING_UPDATE_TTL_MS)
      for ((cid, rec) in persisted) {
        pendingRemoteUpdateByChild.putIfAbsent(cid, rec)
      }
    } catch (_: Exception) {}
  }

  internal fun shouldAcceptChildDelete(
    pktTs: Long,
    now: Long = System.currentTimeMillis(),
    newestKnownTelemetryTs: Long = 0L,
    incomingPairingCode: String = "",
    existingPairingCode: String = "",
    maxAgeMs: Long = 300_000L
  ): Boolean {
    if (pktTs <= 0L) return false
    if (kotlin.math.abs(now - pktTs) > maxAgeMs) return false
    if (newestKnownTelemetryTs > 0L && pktTs < newestKnownTelemetryTs) return false
    val cleanExisting = DirectP2pSocketEngine.normalizePairingCode(existingPairingCode)
    val cleanIncoming = DirectP2pSocketEngine.normalizePairingCode(incomingPairingCode)
    if (cleanExisting.length >= 6 && cleanIncoming.length >= 6 && cleanIncoming != cleanExisting) {
      return false
    }
    return true
  }

  fun queuePendingRemoteUpdate(childId: Long, targetVersion: String, downloadUrl: String) {
    val tid = resolveCanonicalChildId(if (childId > 0L) childId else 1L)
    val cleanUrl = downloadUrl.trim()
    val cleanVer = targetVersion.trim()
    if (cleanUrl.isBlank()) return
    hydratePendingRemoteUpdatesFromPrefsIfNeeded()
    val now = System.currentTimeMillis()
    val record = com.example.util.BootPrefs.PendingRemoteUpdateRecord(
      childId = tid,
      targetVersion = cleanVer,
      downloadUrl = cleanUrl,
      queuedAtMs = now,
      lastDispatchedAtMs = now
    )
    pendingRemoteUpdateByChild[tid] = record
    com.example.util.BootPrefs.savePendingRemoteUpdate(DirectP2pSocketEngine.appContext, record)

    // Pro 13 (Слой 2): Публикуем retained-конверт APP_UPDATE_PENDING на брокер (TTL 48ч),
    // чтобы ребёнок на Pro 13+ сам подхватил обновление при выходе в сеть, даже если телефон родителя спит!
    try {
      val pairingCode = resolveAuthoritativePairingCode(tid)
      val cleanCode = DirectP2pSocketEngine.normalizePairingCode(pairingCode)
      val retainedPayload = JSONObject().apply {
        put("type", "APP_UPDATE_PENDING")
        put("childId", tid)
        if (pairingCode.isNotBlank()) put("pairingCode", pairingCode)
        put("targetVersion", cleanVer)
        put("downloadUrl", cleanUrl)
        put("queuedAtMs", now)
        put("expiresAtMs", now + PENDING_UPDATE_TTL_MS)
        put("ts", now)
      }
      DirectP2pSocketEngine.publishTcpSocketPacket(
        topic = "${DirectP2pSocketEngine.TOPIC_CMD}/update_$tid",
        json = retainedPayload,
        retain = true
      )
      if (cleanCode.length >= 6) {
        DirectP2pSocketEngine.publishTcpSocketPacket(
          topic = "${DirectP2pSocketEngine.TOPIC_CMD}/update_code_$cleanCode",
          json = retainedPayload,
          retain = true
        )
      }
    } catch (_: Throwable) {}
  }

  fun clearPendingRemoteUpdate(childId: Long) {
    val tid = resolveCanonicalChildId(if (childId > 0L) childId else 1L)
    pendingRemoteUpdateByChild.remove(tid)
    if (childId > 0L && childId != tid) {
      pendingRemoteUpdateByChild.remove(childId)
    }
    com.example.util.BootPrefs.removePendingRemoteUpdate(DirectP2pSocketEngine.appContext, tid)
    val cleanCode = DirectP2pSocketEngine.normalizePairingCode(resolveAuthoritativePairingCode(tid))
    try {
      DirectP2pSocketEngine.clearRetainedTopic("${DirectP2pSocketEngine.TOPIC_CMD}/update_$tid")
      if (cleanCode.length >= 6) {
        DirectP2pSocketEngine.clearRetainedTopic("${DirectP2pSocketEngine.TOPIC_CMD}/update_code_$cleanCode")
      }
    } catch (_: Exception) {}
  }

  internal fun getQueuedRemoteUpdate(childId: Long): Pair<String, String>? {
    hydratePendingRemoteUpdatesFromPrefsIfNeeded()
    val tid = resolveCanonicalChildId(if (childId > 0L) childId else 1L)
    val rec = pendingRemoteUpdateByChild[tid] ?: return null
    return Pair(rec.targetVersion, rec.downloadUrl)
  }

  private suspend fun dispatchPendingRemoteUpdateIfQueued(childId: Long, cleanChildVer: String = "") {
    hydratePendingRemoteUpdatesFromPrefsIfNeeded()
    val tid = resolveCanonicalChildId(if (childId > 0L) childId else 1L)
    val queued = pendingRemoteUpdateByChild[tid] ?: pendingRemoteUpdateByChild[childId] ?: return
    val now = System.currentTimeMillis()
    if (queued.queuedAtMs > 0L && (now - queued.queuedAtMs) > PENDING_UPDATE_TTL_MS) {
      clearPendingRemoteUpdate(tid)
      return
    }
    val effectiveChildVer = cleanChildVer.ifBlank {
      childrenCache[tid]?.appVersion.orEmpty()
    }
    if (effectiveChildVer.isNotBlank() && queued.targetVersion.isNotBlank() &&
      com.example.util.ApkUpdateInstaller.compareVersions(effectiveChildVer, queued.targetVersion) >= 0
    ) {
      clearPendingRemoteUpdate(tid)
      return
    }
    if (!shouldRedispatchPendingUpdate(queued.lastDispatchedAtMs, now)) {
      return
    }
    val updated = queued.copy(lastDispatchedAtMs = now)
    pendingRemoteUpdateByChild[tid] = updated
    com.example.util.BootPrefs.savePendingRemoteUpdate(DirectP2pSocketEngine.appContext, updated)
    com.example.util.DeviceControlDebugger.logEvent(
      "OTA_АВТОДОСТАВКА",
      "Ребёнок #$tid вышел на связь (v${effectiveChildVer.ifBlank { "?" }}) — автоотправка отложенного обновления v${queued.targetVersion}",
      "SUCCESS",
      "OTA"
    )
    publishRemoteCommand(tid, "APP_UPDATE", "${queued.targetVersion}|${queued.downloadUrl}")
  }

  fun clearAllChildrenCache() {
    childrenCache.clear()
    authoritativeLockState.clear()
    lastChildTelemetryTsByChild.clear()
    authoritativeParentToggles.clear()
    appsCache.clear()
    historyCache.clear()
    chatCache.clear()
    lastScreenPublishByChild.clear()
    DirectP2pSocketEngine.clearAllFrames()
    _liveChildrenFlow.value = emptyList()
  }

  suspend fun pollChildrenFromRelay(): List<ChildProfileEntity> {
    return deduplicateChildrenCache()
  }

  fun updateCachedChildFromFirestore(child: ChildProfileEntity): ChildProfileEntity {
    if (deletedChildIds.contains(child.id) || child.name.equals("test", ignoreCase = true)) return child
    val relayChild = childrenCache[child.id]
    val cleanVer = normalizeAppVersion(relayChild?.appVersion ?: child.appVersion)
    val cleanBattery = when {
      relayChild != null && relayChild.batteryLevel in 1..100 -> relayChild.batteryLevel
      child.batteryLevel in 1..100 -> child.batteryLevel
      else -> -1
    }
    val hasRelayLoc = relayChild != null && relayChild.lastLocationLat != 0.0 && relayChild.lastLocationLng != 0.0
    val authLock = getAuthoritativeLock(child.id)
    val resolvedLock = when {
      authLock != null -> authLock.first
      relayChild != null -> relayChild.isDeviceLocked
      else -> child.isDeviceLocked
    }
    val merged = child.copy(
      name = relayChild?.name?.takeIf { it.isNotBlank() } ?: child.name,
      deviceModel = relayChild?.deviceModel ?: child.deviceModel,
      pairingCode = child.pairingCode.takeIf { it.isNotBlank() } ?: relayChild?.pairingCode.orEmpty(),
      isPaired = relayChild?.isPaired ?: child.isPaired,
      batteryLevel = cleanBattery,
      isDeviceLocked = resolvedLock,
      studyModeActive = relayChild?.studyModeActive ?: child.studyModeActive,
      allowMobileData = relayChild?.allowMobileData ?: child.allowMobileData,
      gpsTrackingEnabled = relayChild?.gpsTrackingEnabled ?: child.gpsTrackingEnabled,
      networkLocationEnabled = relayChild?.networkLocationEnabled ?: child.networkLocationEnabled,
      dailyScreenLimitMinutes = relayChild?.dailyScreenLimitMinutes ?: child.dailyScreenLimitMinutes,
      usedScreenTimeMinutes = relayChild?.usedScreenTimeMinutes ?: child.usedScreenTimeMinutes,
      appVersion = cleanVer,
      lastLocationLat = if (hasRelayLoc) relayChild!!.lastLocationLat else child.lastLocationLat,
      lastLocationLng = if (hasRelayLoc) relayChild!!.lastLocationLng else child.lastLocationLng,
      lastLocationAddress = if (hasRelayLoc) relayChild!!.lastLocationAddress else child.lastLocationAddress,
      lastLocationTime = if (hasRelayLoc) relayChild!!.lastLocationTime else child.lastLocationTime
    )
    childrenCache[child.id] = merged
    _liveChildrenFlow.value = childrenCache.values.sortedBy { it.id }
    return merged
  }

  suspend fun publishRemoteCommand(childId: Long, commandType: String, payload: String) {
    if (commandType.isEmpty()) return
    val targetId = if (childId > 0L) childId else 1L
    authorizeChildId(targetId)
    val now = System.currentTimeMillis()
    // Анти-дребезг исходящих команд родителя (например, двойной STOP_LIVE_STREAM при закрытии окна за 20 мс)
    val outSig = "${targetId}_${commandType}_${payload.trim()}"
    val prevOutTs = lastOutgoingCmdTs[outSig] ?: 0L
    val outDebounceMs = when (commandType) {
      "LOUD_RING" -> 3_000L
      "STOP_LIVE_STREAM", "START_LIVE_STREAM", "TAKE_SCREENSHOT", "REQUEST_POWER_STATS", "QUERY_ACTIVE_APP" -> 450L
      else -> 300L
    }
    if (now - prevOutTs in 0 until outDebounceMs) {
      return
    }
    lastOutgoingCmdTs[outSig] = now

    val aliasId = idAliasMap[targetId]
    if (commandType == "LOCK") {
      publishAuthoritativeLock(targetId, true)
    } else if (commandType == "UNLOCK") {
      publishAuthoritativeLock(targetId, false)
    }
    val cachedProfile = getCachedChild(targetId)
    val cmdAuthCode = cachedProfile?.pairingCode?.takeIf { it.isNotBlank() }
      ?: resolveAuthoritativePairingCode(targetId)
    val uniqueCmdId = "${targetId}_${commandType}_${now}"
    val json = JSONObject().apply {
      put("type", "CMD")
      put("childId", targetId)
      if (cmdAuthCode.isNotBlank()) {
        put("pairingCode", cmdAuthCode)
      }
      put("command", commandType)
      put("payload", payload)
      put("timestamp", now)
      put("cmdId", uniqueCmdId)
    }
    // Никогда не retain для обычных команд (особенно LOUD_RING, LOCK, UNLOCK)!
    val shouldRetain = false
    val targets = DirectP2pSocketEngine.buildLegacyChildTargetIds(
      targetId = targetId,
      aliasId = aliasId,
      pairingCode = cmdAuthCode,
      knownChildCount = childrenCache.size
    )
    for (tid in targets) {
      DirectP2pSocketEngine.publishTcpSocketPacket(
        topic = "${DirectP2pSocketEngine.TOPIC_CMD}/$tid",
        json = JSONObject(json.toString()).apply {
          put("childId", tid)
          put("cmdId", uniqueCmdId)
        },
        retain = shouldRetain
      )
    }
    // Pro 16: 100% команд управления, экрана, геолокации и пробуждения проходят через Firebase Firestore!
    if (cmdAuthCode.isNotBlank()) {
      DirectP2pSocketEngine.appContext?.let { ctx ->
        try {
          if (commandType == "LOCK" || commandType == "UNLOCK") {
            FirestoreCloudBridge.publishParentLockStateSync(
              context = ctx,
              rawPairingCode = cmdAuthCode,
              isLocked = (commandType == "LOCK"),
              updatedAtMs = now
            )
          }
          if (commandType == "GPS_TRACKING_ON" || commandType == "GPS_TRACKING_OFF" ||
            commandType == "NETWORK_LOC_ON" || commandType == "NETWORK_LOC_OFF"
          ) {
            val curChild = getCachedChild(targetId)
            val curAuth = getAuthoritativeParentToggle(targetId)
            val gpsVal = when (commandType) {
              "GPS_TRACKING_ON" -> true
              "GPS_TRACKING_OFF" -> false
              else -> curAuth?.gpsTrackingEnabled ?: curChild?.gpsTrackingEnabled ?: false
            }
            val netVal = when (commandType) {
              "NETWORK_LOC_ON" -> true
              "NETWORK_LOC_OFF" -> false
              else -> curAuth?.networkLocationEnabled ?: curChild?.networkLocationEnabled ?: true
            }
            FirestoreCloudBridge.publishParentGeoConfigSync(
              context = ctx,
              rawPairingCode = cmdAuthCode,
              gpsEnabled = gpsVal,
              networkEnabled = netVal,
              updatedAtMs = now
            )
          }
          // Pro 19: Если родитель просит экран/пинг, а у ребёнка другой брокер ИЛИ ребёнок сейчас Оффлайн
          // (его сокет на том же брокере мог зависнуть зомби в Doze) — всегда отправляем WAKE_P2P_BROKER!
          val parentBroker = DirectP2pSocketEngine.getPrimaryActiveBrokerLabel()
          val childBroker = FirestoreCloudBridge.getBrokerRendezvousForChild(targetId)?.activeBroker.orEmpty()
          val isChildOnlineNow = isChildOnline(targetId)
          if (DirectP2pSocketEngine.shouldSendWakeBrokerCommand(
              commandType = commandType,
              payload = payload,
              parentBroker = parentBroker,
              childBroker = childBroker,
              isChildOnline = isChildOnlineNow
            )
          ) {
            FirestoreCloudBridge.enqueueParentCommand(
              context = ctx,
              childId = targetId,
              rawPairingCode = cmdAuthCode,
              command = "WAKE_P2P_BROKER",
              payload = parentBroker
            )
          }
          // Pro 30: Рутинный фоновый PING(payload="1") НЕ пишем в облачную очередь Firestore,
          // если ребёнок уже подтверждённо ОНЛАЙН (не будим радио ребёнка впустую).
          // Явные команды «Разбудить» (WAKE / WAKE_CONFIRM / CHECK) и любые команды при офлайне идут в Firebase всегда!
          val isRoutineOnlineHeartbeatPing = commandType == "PING" &&
            (payload.isBlank() || payload == "1") &&
            isChildOnlineNow
          if (!isRoutineOnlineHeartbeatPing) {
            FirestoreCloudBridge.enqueueParentCommand(
              context = ctx,
              childId = targetId,
              rawPairingCode = cmdAuthCode,
              command = commandType,
              payload = payload
            )
          }
        } catch (_: Exception) {}
      }
    }
    // v3.3.37 Pro 1/Pro 2: Дублируем команду в точный топик по 6-значному pairingCode (`cmd/code_<6цифр>`),
    // а при PING/WAKE также отправляем PAIR_LOOKUP_REQ в `state/pair_req`, чтобы мгновенно разбудить
    // телефоны ребёнка на старой версии 3.3.35 Pro: 95 независимо от их локального boundChildId!
    val cleanCmdCode = DirectP2pSocketEngine.normalizePairingCode(cmdAuthCode)
    if (cleanCmdCode.length >= 6) {
      DirectP2pSocketEngine.publishTcpSocketPacket(
        topic = "${DirectP2pSocketEngine.TOPIC_CMD}/code_$cleanCmdCode",
        json = JSONObject(json.toString()).apply {
          put("cmdId", uniqueCmdId)
        },
        retain = shouldRetain
      )
      if (commandType == "PING" || commandType == "SYNC" || payload == "WAKE") {
        val lastLookup = lastPairLookupWakeMs[cleanCmdCode] ?: 0L
        if (now - lastLookup >= 4_000L) {
          lastPairLookupWakeMs[cleanCmdCode] = now
          DirectP2pSocketEngine.requestPairingCodeDiscovery(cmdAuthCode)
        }
        DirectP2pSocketEngine.scanLocalWifiSubnetForChild(
          knownChildId = targetId,
          force = (payload != "1")
        )
      }
    }
    // Внимание: publishTcpSocketPacket уже сам отправляет пакет по прямому LAN-сокету (pushDirectLanPacket),
    // поэтому повторно pushDirectLanPacket здесь НЕ вызываем (иначе ребёнок получал дубль по LAN)!
    DirectP2pSocketEngine.broadcastUdpJson(json)
    if ((commandType != "PING" || payload == "WAKE") && commandType != "MAP_VIEWING") {
      val safePayload = if (commandType == "SET_MASTER_PIN") "****" else payload.take(60)
      com.example.util.DeviceControlDebugger.logEvent(
        "КОМАНДА_ОТПРАВЛЕНА",
        "Отправлена команда [$commandType] для ребёнка #$targetId (payload=$safePayload)",
        "SUCCESS",
        "P2P"
      )
    }
  }

  private val lastPairLookupWakeMs = ConcurrentHashMap<String, Long>()
  private val lastBrokerWakeByLabel = ConcurrentHashMap<String, Long>()
  @Volatile private var lastLanAutoScanOnBrokerConnectMs = 0L

  internal fun shouldWakeChildrenForConnectedBroker(
    isChildRole: Boolean,
    brokerLabel: String,
    lastWakeForBrokerMs: Long,
    nowMs: Long,
    minIntervalMs: Long = 3_000L
  ): Boolean {
    if (isChildRole) return false
    if (!DirectP2pSocketEngine.isChildCompatibleBrokerLabel(brokerLabel)) return false
    if (lastWakeForBrokerMs <= 0L) return true
    val elapsed = nowMs - lastWakeForBrokerMs
    return elapsed < 0L || elapsed >= minIntervalMs
  }

  /**
   * v3.3.37 Pro 14: Как только телефон родителя подключился к child-совместимому брокеру (EMQX / HiveMQ / VPS),
   * отправляем PAIR_LOOKUP_REQ + PING (WAKE) независимо для КАЖДОГО брокера (Mosquitto больше не сбивает таймер!).
   */
  fun wakeKnownChildrenOnBrokerConnected(brokerLabel: String) {
    val isChild = DirectP2pSocketEngine.currentRole == "CHILD"
    val now = System.currentTimeMillis()
    val key = brokerLabel.trim().uppercase().ifBlank { "UNKNOWN" }
    val prevWake = lastBrokerWakeByLabel[key] ?: 0L
    if (!shouldWakeChildrenForConnectedBroker(isChild, brokerLabel, prevWake, now)) return
    lastBrokerWakeByLabel[key] = now
    presenceScope.launch {
      try {
        kotlinx.coroutines.delay(350L)
        if (childrenCache.isEmpty()) {
          hydrateCacheFromLocalDbIfEmpty()
        }
        val snapshot = childrenCache.values.toList()
        for (child in snapshot) {
          val code = child.pairingCode.trim()
          if (DirectP2pSocketEngine.normalizePairingCode(code).length >= 6) {
            DirectP2pSocketEngine.requestPairingCodeDiscovery(code)
            publishRemoteCommand(child.id, "PING", "WAKE")
          }
        }
        val scanNow = System.currentTimeMillis()
        if (scanNow - lastLanAutoScanOnBrokerConnectMs > 15_000L) {
          lastLanAutoScanOnBrokerConnectMs = scanNow
          snapshot.firstOrNull()?.let { firstChild ->
            DirectP2pSocketEngine.scanLocalWifiSubnetForChild(knownChildId = firstChild.id, force = false)
          }
        }
      } catch (_: Exception) {}
    }
  }

  fun observeRemoteCommandsFlow(childId: Long): Flow<Pair<String, String>?> = flow<Pair<String, String>?> {
    kotlinx.coroutines.awaitCancellation()
  }.flowOn(Dispatchers.IO)

  /**
   * Выгрузка диагностического лога телефона ребёнка родителю (по запросу или автоматически при появлении сети после офлайна).
   */
  fun publishChildDebugLogs(
    childId: Long,
    fullDump: Boolean = true,
    triggerReason: String = if (fullDump) "Запрос родителя" else "Авто-догрузка после офлайна"
  ) {
    val rawId = if (childId > 0L) childId else 1L
    val authCode = resolveAuthoritativePairingCode(rawId)
    val targetId = resolveCanonicalChildId(rawId, authCode)
    if (DirectP2pSocketEngine.currentRole == "CHILD") {
      com.example.util.DeviceControlDebugger.logFullDeviceSnapshot(
        context = DirectP2pSocketEngine.appContext,
        role = "CHILD",
        childId = targetId,
        triggerReason = triggerReason
      )
    }
    val logsArr = com.example.util.DeviceControlDebugger.exportUnsyncedOrRecentLogsJsonArray(
      fullDump = fullDump,
      limit = if (fullDump) 140 else 100
    )
    if (logsArr.length() == 0) return
    val json = JSONObject().apply {
      put("type", "CHILD_DEBUG_LOGS")
      put("childId", targetId)
      put("canonicalChildId", targetId)
      if (authCode.isNotBlank()) {
        put("pairingCode", authCode)
      }
      put("childAppVersion", BuildConfig.VERSION_NAME)
      put("logs", logsArr)
      put("timestamp", System.currentTimeMillis())
    }
    val targets = linkedSetOf(targetId, rawId, 1L)
    for (tid in targets) {
      DirectP2pSocketEngine.publishTcpSocketPacket(
        topic = "${DirectP2pSocketEngine.TOPIC_DATA}/logs_$tid",
        json = JSONObject(json.toString()).apply {
          put("childId", tid)
        },
        retain = false
      )
    }
    DirectP2pSocketEngine.broadcastUdpJson(json)
  }

  /** Лёгкая телеметрия расхода энергии приложения (раз в минуту, без истории). */
  suspend fun publishPowerStats(
    childId: Long,
    appPercent: Int,
    mahPerHour: Float,
    percentPerHour: Float,
    cpuPercent1m: Float = -1f,
    gpsStatusCode: String = "",
    gpsStatusLabel: String = "",
    gpsProvider: String = "",
    gpsAccuracyMeters: Int = 0,
    gpsFixAgeSec: Int = -1,
    networkType: String = "",
    dnsVpnActive: Boolean = false,
    energyProfile: com.example.util.AppEnergyMeter.EnergyProfile? = null
  ) {
    if (DirectP2pSocketEngine.currentRole != "CHILD") return
    val rawId = if (childId > 0L) childId else 1L
    val authCode = resolveAuthoritativePairingCode(rawId)
    val canonicalId = resolveCanonicalChildId(rawId, authCode)
    val ctx = DirectP2pSocketEngine.appContext
    val resolvedProfile = energyProfile ?: if (ctx != null) {
      try {
        com.example.util.AppEnergyMeter.collectEnergyProfile(
          context = ctx,
          liveStreamActive = com.example.service.KidsGuardAccessibilityService.isLiveStreamingActiveNow(),
          parentWatchingActive = DirectP2pSocketEngine.isParentActivelyConnected() || DirectP2pSocketEngine.isParentMapViewing(),
          gpsSatelliteEnabled = com.example.location.LiveLocationTracker.isGpsTrackingAllowed,
          networkLocationEnabled = com.example.location.LiveLocationTracker.isNetworkLocationAllowed,
          dnsVpnActive = dnsVpnActive || com.example.service.KidsGuardDnsFilterVpnService.isRunning
        )
      } catch (_: Exception) {
        null
      }
    } else null

    val effMahPerHour = resolvedProfile?.totalMahPerHour ?: mahPerHour
    val effPctPerHour = resolvedProfile?.totalPercentPerHour ?: percentPerHour
    val effCpu = resolvedProfile?.cpuPercent1m ?: cpuPercent1m
    val effAppPct = when {
      appPercent in 0..100 -> appPercent
      resolvedProfile != null -> resolvedProfile.totalPercentPerHour.toInt().coerceIn(0, 100)
      else -> -1
    }

    if (resolvedProfile != null) {
      val logStatus = when (resolvedProfile.normStatus) {
        com.example.util.AppEnergyMeter.NormStatus.OK -> "INFO"
        com.example.util.AppEnergyMeter.NormStatus.ELEVATED -> "WARNING"
        com.example.util.AppEnergyMeter.NormStatus.OVER_NORM -> "WARNING"
      }
      val summary = resolvedProfile.formatLogSummary(canonicalId)
      if (resolvedProfile.normStatus == com.example.util.AppEnergyMeter.NormStatus.OVER_NORM &&
        com.example.util.AppEnergyMeter.shouldLogOverNormEnergyNow()
      ) {
        com.example.util.DeviceControlDebugger.logEventImmediate("РАСХОД_ЭНЕРГИИ", summary, logStatus, "CHILD")
      } else {
        com.example.util.DeviceControlDebugger.logEvent("РАСХОД_ЭНЕРГИИ", summary, logStatus, "CHILD")
      }
    } else {
      com.example.util.DeviceControlDebugger.logEvent(
        "РАСХОД_ЭНЕРГИИ",
        "Потребление KidsGuard #$canonicalId: $effAppPct% • CPU=${if (effCpu >= 0f) "%.1f%%".format(effCpu) else "—"} • GPS=${gpsStatusCode.ifBlank { "—" }}",
        "INFO",
        "CHILD"
      )
    }

    val json = JSONObject().apply {
      put("type", "POWER_STATS")
      put("childId", rawId)
      put("canonicalChildId", canonicalId)
      if (authCode.isNotBlank()) {
        put("pairingCode", authCode)
      }
      put("appEnergyPercent", effAppPct)
      put("appMahPerHour", effMahPerHour.toDouble())
      put("percentPerHour", effPctPerHour.toDouble())
      if (effCpu >= 0f) put("cpuPercent1m", effCpu.toDouble())
      if (gpsStatusCode.isNotBlank()) put("gpsStatusCode", gpsStatusCode)
      if (gpsStatusLabel.isNotBlank()) put("gpsStatusLabel", gpsStatusLabel)
      if (gpsProvider.isNotBlank()) put("gpsProvider", gpsProvider)
      if (gpsAccuracyMeters > 0) put("gpsAccuracyMeters", gpsAccuracyMeters)
      if (gpsFixAgeSec >= 0) put("gpsFixAgeSec", gpsFixAgeSec)
      if (networkType.isNotBlank()) put("networkType", networkType)
      put("dnsVpnActive", dnsVpnActive)
      if (resolvedProfile != null) {
        put("energyProfileV2", true)
        put("energyMode", resolvedProfile.mode.code)
        put("normStatus", resolvedProfile.normStatus.code)
        put("normMaxPctPerHour", resolvedProfile.normMaxPercentPerHour.toDouble())
        put("normMaxMahPerHour", resolvedProfile.normMaxMahPerHour.toDouble())
        put("idlePctPerHour", resolvedProfile.idlePctPerHour.toDouble())
        put("idleMahPerHour", resolvedProfile.idleMahPerHour.toDouble())
        put("parentViewPctPerHour", resolvedProfile.parentViewPctPerHour.toDouble())
        put("parentViewMahPerHour", resolvedProfile.parentViewMahPerHour.toDouble())
        put("liveScreenPctPerHour", resolvedProfile.liveScreenPctPerHour.toDouble())
        put("liveScreenMahPerHour", resolvedProfile.liveScreenMahPerHour.toDouble())
        put("screenMah", resolvedProfile.breakdown.screenMah.toDouble())
        put("gpsMah", resolvedProfile.breakdown.gpsMah.toDouble())
        put("networkMah", resolvedProfile.breakdown.networkMah.toDouble())
        put("controlMah", resolvedProfile.breakdown.controlMah.toDouble())
        put("dnsMah", resolvedProfile.breakdown.dnsMah.toDouble())
        put("batteryCapacityMah", resolvedProfile.batteryCapacityMah)
        put("isCharging", resolvedProfile.isCharging)
        put("measurementSource", resolvedProfile.measurementSource)
      }
      put("timestamp", System.currentTimeMillis())
    }
    DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_DATA}/power_$rawId",
      json = json,
      retain = false
    )
    DirectP2pSocketEngine.broadcastUdpJson(json)
  }

  suspend fun publishScreenSnapshot(childId: Long, activeAppName: String, base64Bitmap: String) {
    if (base64Bitmap.isBlank()) return
    val targetId = if (childId > 0L) childId else 1L
    val now = System.currentTimeMillis()
    val prevMs = lastScreenPublishByChild[targetId] ?: 0L
    if (now - prevMs < 250L) return
    lastScreenPublishByChild[targetId] = now
    DirectP2pSocketEngine.pushDirectScreenFrame(targetId, activeAppName, base64Bitmap)
  }

  suspend fun publishActiveAppOnly(childId: Long, activeAppName: String) {
    val targetId = if (childId > 0L) childId else 1L
    val authCode = resolveAuthoritativePairingCode(targetId)
    val json = JSONObject().apply {
      put("type", "DIRECT_SCREEN_FRAME")
      put("childId", targetId)
      if (authCode.isNotBlank()) {
        put("pairingCode", authCode)
      }
      put("activeAppName", activeAppName)
      put("lanIp", DirectP2pSocketEngine.getLocalIpv4Address())
      put("timestamp", System.currentTimeMillis())
    }
    DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_SCREEN}/$targetId",
      json = json,
      retain = false
    )
  }

  suspend fun pollLatestScreenSnapshot(childId: Long): Triple<String, String, Long>? {
    val targetId = if (childId > 0L) childId else 1L
    return DirectP2pSocketEngine.getLatestDirectFrameForChild(targetId)
  }

  suspend fun publishLocationBreadcrumb(
    childId: Long,
    lat: Double,
    lng: Double,
    address: String,
    speedKmh: Float,
    timestamp: Long,
    source: String = "NETWORK"
  ) {
    val targetId = resolveCanonicalChildId(if (childId > 0L) childId else 1L)
    val list = historyCache.getOrPut(targetId) { mutableListOf() }
    val crumb = LocationBreadcrumb(
      latitude = lat,
      longitude = lng,
      timestamp = timestamp,
      title = address,
      speedKmh = speedKmh,
      source = source
    )
    synchronized(list) {
      list.add(crumb)
    }
    val cachedProfile = getCachedChild(targetId)
    val json = JSONObject().apply {
      put("type", "LOC_HISTORY")
      put("childId", targetId)
      if (!cachedProfile?.pairingCode.isNullOrBlank()) {
        put("pairingCode", cachedProfile?.pairingCode)
      }
      put("lat", lat)
      put("lng", lng)
      put("address", address)
      put("speedKmh", speedKmh.toDouble())
      put("source", source)
      put("timestamp", timestamp)
    }
    DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_DATA}/loc_$targetId",
      json = json,
      retain = false
    )
  }

  suspend fun publishChildApps(childId: Long, apps: List<AppControlEntity>) {
    if (DirectP2pSocketEngine.currentRole != "CHILD") return
    val ctx = DirectP2pSocketEngine.appContext
    val installedSet = if (ctx != null) {
      com.example.util.DeviceAppsProvider.getInstalledPackageSet(ctx)
    } else emptySet()
    val verifiedApps = if (installedSet.isNotEmpty()) {
      apps.filter { it.packageName.trim().lowercase() in installedSet }
    } else apps
    if (verifiedApps.isEmpty()) return

    val bootBlockedSet = if (ctx != null) com.example.util.BootPrefs.getBlockedPackages(ctx) else emptySet()
    val bootLimitsMap = if (ctx != null) com.example.util.BootPrefs.getAppLimitsMap(ctx) else emptyMap()
    val targetId = resolveCanonicalChildId(if (childId > 0L) childId else 1L)
    val mergedApps = verifiedApps.map { app ->
      val pkgKey = app.packageName.trim().lowercase()
      val authRule = authoritativeAppRules["${targetId}_$pkgKey"]
      val isBlk = authRule?.first ?: (app.isBlocked || bootBlockedSet.contains(pkgKey))
      val lim = authRule?.second ?: (if (app.dailyLimitMinutes > 0) app.dailyLimitMinutes else (bootLimitsMap[pkgKey] ?: 0))
      if (isBlk != app.isBlocked || lim != app.dailyLimitMinutes) {
        app.copy(isBlocked = isBlk, dailyLimitMinutes = lim)
      } else app
    }
    appsCache[targetId] = mergedApps
    val arr = JSONArray()
    for (app in mergedApps) {
      arr.put(
        JSONObject().apply {
          put("packageName", app.packageName)
          put("appName", app.appName)
          put("category", app.category)
          put("dailyLimitMinutes", app.dailyLimitMinutes)
          put("usedMinutesToday", app.usedMinutesToday)
          put("isBlocked", app.isBlocked)
          put("iconType", app.iconType)
          put("isEducational", app.isEducational)
        }
      )
    }
    val cachedProfile = getCachedChild(targetId)
    val todayIso = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
    val json = JSONObject().apply {
      put("type", "APPS_LIST")
      put("childId", targetId)
      put("isFromChildHardware", true)
      put("usageDateIso", todayIso)
      put("deviceModel", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim())
      put("deviceFingerprint", android.os.Build.FINGERPRINT)
      put(
        "deviceAndroidId",
        try {
          android.provider.Settings.Secure.getString(
            ctx?.contentResolver,
            android.provider.Settings.Secure.ANDROID_ID
          ).orEmpty()
        } catch (_: Exception) {
          ""
        }
      )
      val authCode = cachedProfile?.pairingCode?.takeIf { it.isNotBlank() }
        ?: resolveAuthoritativePairingCode(targetId)
      if (authCode.isNotBlank()) {
        put("pairingCode", authCode)
      }
      put("apps", arr)
      put("timestamp", System.currentTimeMillis())
    }
    DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_DATA}/apps_$targetId",
      json = json,
      retain = true
    )
  }

  suspend fun publishAppUpdate(
    childId: Long,
    packageName: String,
    isBlocked: Boolean?,
    limitMinutes: Int?,
    tempAllowUntilMs: Long? = null
  ) {
    val rawId = if (childId > 0L) childId else 1L
    val targetId = resolveCanonicalChildId(rawId)
    val pkgKey = packageName.trim().lowercase()
    val now = System.currentTimeMillis()
    if (pkgKey.isNotBlank()) {
      if (isBlocked != null || limitMinutes != null) {
        val prevRule = authoritativeAppRules["${targetId}_$pkgKey"]
        authoritativeAppRules["${targetId}_$pkgKey"] = Triple(
          isBlocked ?: prevRule?.first,
          limitMinutes ?: prevRule?.second,
          now
        )
        authoritativeAppRules["${rawId}_$pkgKey"] = Triple(
          isBlocked ?: prevRule?.first,
          limitMinutes ?: prevRule?.second,
          now
        )
      }
      if (isBlocked == true) {
        recordOneTimeAppAllow(targetId, pkgKey, 0L)
        if (rawId != targetId) recordOneTimeAppAllow(rawId, pkgKey, 0L)
      } else if (tempAllowUntilMs != null) {
        recordOneTimeAppAllow(targetId, pkgKey, tempAllowUntilMs)
        if (rawId != targetId) recordOneTimeAppAllow(rawId, pkgKey, tempAllowUntilMs)
      }
      if (isBlocked != null && DirectP2pSocketEngine.currentRole != "CHILD") {
        val ctxForSave = DirectP2pSocketEngine.appContext
        if (ctxForSave != null) {
          com.example.util.BootPrefs.saveParentAppBlockOverride(ctxForSave, targetId, pkgKey, isBlocked, now)
          if (rawId != targetId) {
            com.example.util.BootPrefs.saveParentAppBlockOverride(ctxForSave, rawId, pkgKey, isBlocked, now)
          }
        }
      }
    }
    // Немедленно обновляем локальный кэш appsCache на телефоне родителя, чтобы poller не откатил кнопку назад!
    for (cid in linkedSetOf(targetId, rawId)) {
      val current = appsCache[cid]?.toMutableList() ?: continue
      val idx = current.indexOfFirst { it.packageName.trim().equals(packageName.trim(), ignoreCase = true) }
      if (idx >= 0) {
        var item = current[idx]
        if (isBlocked != null) item = item.copy(isBlocked = isBlocked)
        if (limitMinutes != null) item = item.copy(dailyLimitMinutes = limitMinutes)
        current[idx] = item
        appsCache[cid] = current
      }
    }
    val cachedProfile = getCachedChild(targetId)
    val patchAuthCode = cachedProfile?.pairingCode?.takeIf { it.isNotBlank() }
      ?: resolveAuthoritativePairingCode(targetId)
    val senderModel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim()
    val json = JSONObject().apply {
      put("type", "APP_PATCH")
      put("childId", targetId)
      if (patchAuthCode.isNotBlank()) {
        put("pairingCode", patchAuthCode)
      }
      put("packageName", packageName)
      if (isBlocked != null) put("isBlocked", isBlocked)
      if (limitMinutes != null) put("dailyLimitMinutes", limitMinutes)
      if (tempAllowUntilMs != null) put("tempAllowUntilMs", tempAllowUntilMs)
      if (senderModel.isNotBlank()) put("senderModel", senderModel)
      put("timestamp", now)
    }
    DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_DATA}/$targetId",
      json = json,
      retain = false
    )
    DirectP2pSocketEngine.pushDirectLanPacket(json)
    DirectP2pSocketEngine.broadcastUdpJson(json)
    // Для чисто разового разрешения (без изменения блокировки/лимита) не перезаписываем общую политику PARENT_POLICY_SYNC
    if (isBlocked != null || limitMinutes != null) {
      // Pro 33: При блокировке одного приложения PARENT_POLICY_SYNC больше НИКОГДА не снимает блокировки других программ!
      // Снять блокировку через PARENT_POLICY_SYNC можно ТОЛЬКО для конкретно разблокированного пакета (explicitUnblockedPackages).
      val explicitUnblocked = if (isBlocked == false) {
        val k = packageName.trim().lowercase()
        if (k.isNotBlank()) setOf(k) else emptySet()
      } else {
        emptySet()
      }
      publishAuthoritativeParentPolicy(
        childId = targetId,
        isExplicitUserChange = isBlocked == false,
        explicitUnblockedPackages = explicitUnblocked
      )
    }
  }

  private val lastRetainedPolicyPurgeAtByKey = java.util.concurrent.ConcurrentHashMap<String, Long>()

  /**
   * Pro 33: Однократно (с защитным троттлингом) стирает старые retained-пакеты `policy_*` на всех
   * подключённых MQTT-брокерах (PUBLISH retain=true с пустым телом), чтобы 15-часовые архивные
   * снимки политики от старых версий больше никогда не приходили при переподключении.
   */
  private fun purgeStaleRetainedPolicyTopicsIfNeeded(
    targetIds: Collection<Long>,
    pairingCode: String,
    minIntervalMs: Long,
    logSource: String,
    reason: String? = null
  ) {
    val cleanIds = targetIds.filter { it > 0L }.distinct().sorted()
    val cleanCode = DirectP2pSocketEngine.normalizePairingCode(pairingCode)
    if (cleanIds.isEmpty() && cleanCode.length < 6) return
    val throttleKey = "${logSource}_${cleanIds.joinToString(",")}_$cleanCode"
    val nowMs = System.currentTimeMillis()
    val prevMs = lastRetainedPolicyPurgeAtByKey[throttleKey] ?: 0L
    if (nowMs - prevMs < minIntervalMs) return
    lastRetainedPolicyPurgeAtByKey[throttleKey] = nowMs

    for (tid in cleanIds) {
      DirectP2pSocketEngine.clearRetainedTopic("${DirectP2pSocketEngine.TOPIC_DATA}/policy_$tid")
    }
    if (cleanCode.length >= 6) {
      DirectP2pSocketEngine.clearRetainedTopic("${DirectP2pSocketEngine.TOPIC_DATA}/policy_code_$cleanCode")
    }
    if (!reason.isNullOrBlank()) {
      com.example.util.DeviceControlDebugger.logEvent(
        action = "ПРАВИЛО_ОЧИСТКА_БРОКЕРА",
        details = reason,
        status = "INFO",
        source = logSource
      )
    }
  }

  internal data class PolicyAppsMergeDecision(
    val effectiveBlockedPackages: Set<String>,
    val protectedFromUnblock: Set<String>,
    val reason: String,
    val protectedFromReblock: Set<String> = emptySet()
  )

  /**
   * Pro 32/33/37: Защита чёрного списка ребёнка от самопроизвольного снятия ИЛИ повторной блокировки
   * устаревшими, фоновыми или нецелевыми пакетами `PARENT_POLICY_SYNC` (например, со 2-го телефона родителя):
   * 1) Если `policyTs < localPolicyUpdatedAtMs` → устаревший пакет не может снять ни одну текущую блокировку!
   * 2) Если `isExplicitUserChange == false` → фоновый авто-синк не снимает действующие блокировки И не
   *    блокирует повторно приложения, которые родитель недавно явно разблокировал (`explicitlyUnblockedLocally`).
   * 3) Если задан `explicitUnblockedPackages` (Pro 33) → снять блокировку можно ТОЛЬКО с явно перечисленных программ.
   */
  internal fun evaluateIncomingParentPolicyApps(
    currentBlockedPackages: Set<String>,
    incomingBlockedPackages: Set<String>,
    policyTs: Long,
    localPolicyUpdatedAtMs: Long,
    isExplicitUserChange: Boolean,
    explicitUnblockedPackages: Set<String>? = null,
    explicitlyUnblockedLocally: Set<String> = emptySet()
  ): PolicyAppsMergeDecision {
    val cleanCurrent = currentBlockedPackages.map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
    val cleanIncoming = incomingBlockedPackages.map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
    val cleanUnblockedLocal = explicitlyUnblockedLocally.map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
    val wouldUnblock = cleanCurrent - cleanIncoming

    if (policyTs > 0L && localPolicyUpdatedAtMs > 0L && policyTs < localPolicyUpdatedAtMs) {
      val diffSec = ((localPolicyUpdatedAtMs - policyTs) / 1000L).coerceAtLeast(1L)
      val filteredIncoming = cleanIncoming - cleanUnblockedLocal
      return PolicyAppsMergeDecision(
        effectiveBlockedPackages = cleanCurrent + filteredIncoming,
        protectedFromUnblock = wouldUnblock,
        reason = "Устаревший пакет PARENT_POLICY_SYNC (старше локальной политики на ${diffSec}с)",
        protectedFromReblock = (cleanIncoming - cleanCurrent).intersect(cleanUnblockedLocal)
      )
    }

    if (!isExplicitUserChange) {
      val protectedReblock = (cleanIncoming - cleanCurrent).intersect(cleanUnblockedLocal)
      val safeIncoming = cleanIncoming - protectedReblock
      return PolicyAppsMergeDecision(
        effectiveBlockedPackages = cleanCurrent + safeIncoming,
        protectedFromUnblock = wouldUnblock,
        reason = "Фоновый авто-синк PARENT_POLICY_SYNC (explicit=false) не имеет права снимать действующие блокировки",
        protectedFromReblock = protectedReblock
      )
    }

    if (explicitUnblockedPackages != null) {
      val cleanExplicitUnblocked = explicitUnblockedPackages.map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
      val allowedUnblocks = wouldUnblock.intersect(cleanExplicitUnblocked)
      val protectedOthers = wouldUnblock - allowedUnblocks
      return PolicyAppsMergeDecision(
        effectiveBlockedPackages = (cleanCurrent - allowedUnblocks) + cleanIncoming,
        protectedFromUnblock = protectedOthers,
        reason = if (protectedOthers.isNotEmpty()) {
          "Адресная защита PARENT_POLICY_SYNC: разрешено снятие только для явно разблокированных программ"
        } else {
          "Адресная явная разблокировка родителя"
        }
      )
    }

    return PolicyAppsMergeDecision(
      effectiveBlockedPackages = cleanIncoming,
      protectedFromUnblock = emptySet(),
      reason = "Явная синхронизация политики родителя"
    )
  }

  /**
   * Публикует авторитетную политику блокировок и лимитов программ от родителя,
   * чтобы чёрный список программ НИКОГДА не сбрасывался после обновления APK на телефоне ребёнка
   * и мгновенно синхронизировался между обоими родителями (Мать ⇄ Отец ⇄ Ребёнок).
   */
  suspend fun publishAuthoritativeParentPolicy(
    childId: Long,
    isExplicitUserChange: Boolean = false,
    explicitUnblockedPackages: Set<String> = emptySet(),
    pinExplicitlyUpdated: Boolean = false
  ) {
    val rawId = if (childId > 0L) childId else 1L
    val targetId = resolveCanonicalChildId(rawId)
    val ctx = DirectP2pSocketEngine.appContext
    val blockedSet = HashSet<String>()
    val limitsMap = HashMap<String, Int>()

    // Собираем из Room DB родителя + persisted BootPrefs overrides + authoritativeAppRules
    try {
      if (ctx != null) {
        val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
        for (app in dao.getAppsForChildOnce(targetId)) {
          val k = app.packageName.trim().lowercase()
          if (k.isBlank()) continue
          val persistedOv = com.example.util.BootPrefs.getParentAppBlockOverride(ctx, targetId, k)
          val effectiveBlk = persistedOv ?: app.isBlocked
          if (effectiveBlk) blockedSet.add(k)
          if (app.dailyLimitMinutes > 0) limitsMap[k] = app.dailyLimitMinutes
        }
      }
    } catch (_: Exception) {}

    // Pro 32: КРИТИЧЕСКОЕ ИСПРАВЛЕНИЕ! Устаревший `appsCache` (из retained APPS_LIST на MQTT-брокере)
    // больше НИКОГДА не делает `blockedSet.remove(k)` поверх Room DB родителя — может только добавлять блокировки!
    appsCache[targetId]?.forEach { app ->
      val k = app.packageName.trim().lowercase()
      if (k.isNotBlank()) {
        if (app.isBlocked) blockedSet.add(k)
        if (app.dailyLimitMinutes > 0 && !limitsMap.containsKey(k)) limitsMap[k] = app.dailyLimitMinutes
      }
    }

    val prefix = "${targetId}_"
    for ((ruleKey, triple) in authoritativeAppRules) {
      if (ruleKey.startsWith(prefix)) {
        val pkgKey = ruleKey.removePrefix(prefix)
        triple.first?.let { isBlk ->
          if (isBlk) blockedSet.add(pkgKey) else blockedSet.remove(pkgKey)
        }
        triple.second?.let { lim ->
          if (lim > 0) limitsMap[pkgKey] = lim else limitsMap.remove(pkgKey)
        }
      }
    }

    val blockedArr = JSONArray()
    blockedSet.sorted().forEach { blockedArr.put(it) }
    val explicitUnblockedArr = JSONArray()
    explicitUnblockedPackages.map { it.trim().lowercase() }.filter { it.isNotBlank() }.distinct().sorted()
      .forEach { explicitUnblockedArr.put(it) }
    val limitsObj = JSONObject()
    for ((k, v) in limitsMap) {
      limitsObj.put(k, v)
    }

    val cachedProfile = getCachedChild(targetId)
    val now = System.currentTimeMillis()
    val authLock = getAuthoritativeLock(targetId)
    val includeLockInPolicy = shouldIncludeLockStateInParentPolicySync(authLock)
    val senderModel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim()
    val policyJson = JSONObject().apply {
      put("type", "PARENT_POLICY_SYNC")
      put("childId", targetId)
      put("isExplicitUserChange", isExplicitUserChange)
      put("pinExplicitlyUpdated", pinExplicitlyUpdated)
      put("explicitUnblockedPackages", explicitUnblockedArr)
      if (senderModel.isNotBlank()) {
        put("senderModel", senderModel)
      }
      val authCode = cachedProfile?.pairingCode?.takeIf { it.isNotBlank() }
        ?: resolveAuthoritativePairingCode(targetId)
      if (authCode.isNotBlank()) {
        put("pairingCode", authCode)
      }
      put("blockedPackages", blockedArr)
      put("appLimits", limitsObj)
      val authDailyLimit = authoritativeParentToggles[targetId]?.dailyScreenLimitMinutes
        ?: cachedProfile?.dailyScreenLimitMinutes
      if (authDailyLimit != null && authDailyLimit >= 0) {
        put("dailyScreenLimitMinutes", authDailyLimit)
      }
      if (includeLockInPolicy && authLock != null) {
        put("isDeviceLocked", authLock.first)
        put("lockUpdatedAtMs", authLock.second)
      }
      put("protectSettings", com.example.util.BootPrefs.isProtectSettingsEnabled(ctx))
      put("allowLocalPinUnlock", com.example.util.BootPrefs.isAllowLocalPinUnlock(ctx))
      put("a11yTamperShield", com.example.util.BootPrefs.isA11yTamperShieldEnabled(ctx))
      put("dohBlockEnabled", com.example.util.BootPrefs.isDohBlockEnabled(ctx))
      put("shadeGuardEnabled", com.example.util.BootPrefs.isShadeGuardEnabled(ctx))
      put("dnsFilterEnabled", com.example.util.BootPrefs.isDnsFilterEnabled(ctx))
      if (ctx != null) {
        val roomCfg = try {
          com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao().getFamilyConfigOnce()
        } catch (_: Exception) { null }
        val pin = if (pinExplicitlyUpdated) {
          roomCfg?.parentMasterPin?.filter { it.isDigit() }?.takeIf { it.length in 4..8 }
            ?: com.example.util.BootPrefs.getMasterPin(ctx)
        } else {
          com.example.util.BootPrefs.resolveAuthoritativePin(
            roomMasterPin = roomCfg?.parentMasterPin,
            roomUninstallPin = roomCfg?.childUninstallPin,
            bootPrefsPin = com.example.util.BootPrefs.getMasterPin(ctx)
          )
        }
        com.example.util.BootPrefs.saveMasterPin(ctx, pin, explicitUserChange = pinExplicitlyUpdated)
        if (pin.length >= 4) put("masterPin", pin)
      }
      put("timestamp", now)
    }
    val policyAuthCode = policyJson.optString("pairingCode", "")
    val policyTargets = DirectP2pSocketEngine.buildLegacyChildTargetIds(
      targetId = targetId,
      aliasId = idAliasMap[targetId],
      pairingCode = policyAuthCode,
      knownChildCount = childrenCache.size
    )
    // Pro 33: Раз в 10 минут очищаем возможные старые retained-топики `policy_*` на MQTT-брокерах,
    // оставшиеся от старых версий до Pro 32.
    purgeStaleRetainedPolicyTopicsIfNeeded(
      targetIds = policyTargets,
      pairingCode = policyAuthCode,
      minIntervalMs = 10L * 60_000L,
      logSource = "PARENT"
    )
    for (tid in policyTargets) {
      DirectP2pSocketEngine.publishTcpSocketPacket(
        topic = "${DirectP2pSocketEngine.TOPIC_DATA}/policy_$tid",
        json = JSONObject(policyJson.toString()).apply { put("childId", tid) },
        retain = false
      )
    }
    val cleanPolicyCode = DirectP2pSocketEngine.normalizePairingCode(policyAuthCode)
    if (cleanPolicyCode.length >= 6) {
      DirectP2pSocketEngine.publishTcpSocketPacket(
        topic = "${DirectP2pSocketEngine.TOPIC_DATA}/policy_code_$cleanPolicyCode",
        json = policyJson,
        retain = false
      )
    }
    DirectP2pSocketEngine.pushDirectLanPacket(policyJson)
    DirectP2pSocketEngine.broadcastUdpJson(policyJson)
  }

  /**
   * Pro 42: Публикует единый PIN семьи с retain=true в изолированный топик `TOPIC_DATA/pin_code_<6цифр>`,
   * чтобы второй родитель (даже при проблемах с Firebase) мгновенно получил актуальный PIN по MQTT/LAN.
   */
  suspend fun publishRetainedMasterPinSync(
    childId: Long,
    rawPairingCode: String,
    cleanPin: String,
    pinUpdatedAtMs: Long = System.currentTimeMillis()
  ) {
    val digits = cleanPin.filter { it.isDigit() }
    if (digits.length !in 4..8) return
    val cleanCode = DirectP2pSocketEngine.normalizePairingCode(rawPairingCode)
    if (cleanCode.length < 6) return
    val targetId = resolveCanonicalChildId(childId.coerceAtLeast(1L), cleanCode)
    val now = System.currentTimeMillis()
    val senderModel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim().ifBlank { "KidsGuard" }
    val json = JSONObject().apply {
      put("type", "MASTER_PIN_SYNC")
      put("childId", targetId)
      put("pairingCode", cleanCode)
      put("masterPin", digits)
      put("pinUpdatedAtMs", pinUpdatedAtMs.coerceAtLeast(0L))
      put("senderModel", senderModel)
      put("ts", now)
    }
    DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_DATA}/pin_code_$cleanCode",
      json = json,
      retain = true
    )
    DirectP2pSocketEngine.pushDirectLanPacket(json)
  }

  private fun applySyncedUnifiedMasterPinAsync(
    incomingPin: String,
    incomingPinTs: Long,
    sourceLabel: String
  ) {
    val ctx = DirectP2pSocketEngine.appContext ?: return
    val digits = incomingPin.filter { it.isDigit() }
    if (digits.length !in 4..8) return
    presenceScope.launch {
      try {
        val dao = com.example.data.local.KidsGuardDatabase.getDatabase(ctx).kidsGuardDao()
        val existingCfg = dao.getFamilyConfigOnce()
        val localPin = com.example.util.BootPrefs.resolveAuthoritativePin(
          roomMasterPin = existingCfg?.parentMasterPin,
          roomUninstallPin = existingCfg?.childUninstallPin,
          bootPrefsPin = com.example.util.BootPrefs.getMasterPin(ctx)
        )
        val localPinTs = com.example.util.BootPrefs.getMasterPinUpdatedAtMs(ctx)
        val action = com.example.util.BootPrefs.resolveCloudMasterPinSync(
          localPin = localPin,
          localUpdatedAtMs = localPinTs,
          cloudPin = digits,
          cloudUpdatedAtMs = incomingPinTs.coerceAtLeast(0L)
        )
        if (action == com.example.util.BootPrefs.PinCloudSyncAction.APPLY_CLOUD) {
          val effectiveTs = incomingPinTs.takeIf { it > 0L } ?: System.currentTimeMillis()
          com.example.util.BootPrefs.saveMasterPinWithTimestamp(
            context = ctx,
            pin = digits,
            updatedAtMs = effectiveTs,
            explicitUserChange = true
          )
          com.example.util.BootPrefs.resetPinFailures(ctx)
          dao.updateMasterPin(digits)
          dao.updateChildUninstallPin(digits)
          com.example.util.DeviceControlDebugger.logEventImmediate(
            action = "СМЕНА_PIN",
            details = "Единый PIN-код синхронизирован через $sourceLabel (длина ${digits.length} цифр) — применён на этом устройстве",
            status = "SUCCESS",
            source = if (DirectP2pSocketEngine.currentRole == "CHILD") "CHILD" else "PARENT"
          )
        }
      } catch (_: Exception) {}
    }
  }

  suspend fun publishChatMessage(msg: ChatMessageEntity) {
    val targetId = resolveCanonicalChildId(if (msg.childId > 0L) msg.childId else 1L)
    val cachedProfile = getCachedChild(targetId)
    val effectiveTs = msg.timestamp.takeIf { it > 0 } ?: System.currentTimeMillis()
    val storedMsg = msg.copy(id = effectiveTs, childId = targetId, timestamp = effectiveTs)
    val list = chatCache.getOrPut(targetId) { mutableListOf() }
    synchronized(list) {
      if (list.none { kotlin.math.abs(it.timestamp - storedMsg.timestamp) < 10_000L && it.text.trim() == storedMsg.text.trim() && it.senderRole == storedMsg.senderRole }) {
        list.add(storedMsg)
      }
    }
    val chatAuthCode = cachedProfile?.pairingCode?.takeIf { it.isNotBlank() }
      ?: resolveAuthoritativePairingCode(targetId)
    val json = JSONObject().apply {
      put("type", "CHAT")
      put("id", effectiveTs)
      put("childId", targetId)
      if (chatAuthCode.isNotBlank()) {
        put("pairingCode", chatAuthCode)
      }
      if (!cachedProfile?.name.isNullOrBlank()) {
        put("childName", cachedProfile?.name)
      }
      put("senderRole", msg.senderRole)
      put("sender", msg.senderRole)
      put("senderName", msg.senderName)
      put("text", msg.text.trim())
      put("timestamp", effectiveTs)
      put("isAttentionSignal", msg.isAttentionSignal)
      put("attention", msg.isAttentionSignal)
    }
    // Пункт 4 и 5: retain = false! Чаты и сигналы сирены НИКОГДА не должны висеть на брокере со вчерашнего дня!
    val chatTargets = if (DirectP2pSocketEngine.currentRole != "CHILD") {
      DirectP2pSocketEngine.buildLegacyChildTargetIds(
        targetId = targetId,
        aliasId = idAliasMap[targetId],
        pairingCode = chatAuthCode,
        knownChildCount = childrenCache.size
      )
    } else {
      linkedSetOf(targetId)
    }
    for (tid in chatTargets) {
      DirectP2pSocketEngine.publishTcpSocketPacket(
        topic = "${DirectP2pSocketEngine.TOPIC_DATA}/chat_$tid",
        json = JSONObject(json.toString()).apply { put("childId", tid) },
        retain = false
      )
    }
    val cleanChatCode = DirectP2pSocketEngine.normalizePairingCode(chatAuthCode)
    if (cleanChatCode.length >= 6) {
      DirectP2pSocketEngine.publishTcpSocketPacket(
        topic = "${DirectP2pSocketEngine.TOPIC_DATA}/chat_code_$cleanChatCode",
        json = json,
        retain = false
      )
    }
    DirectP2pSocketEngine.pushDirectLanPacket(json)
    DirectP2pSocketEngine.broadcastUdpJson(json)
  }

  /**
   * Отправляет квитанцию о прочтении сообщений в чате (одна галочка ✓ превращается в две ✓✓ как в WhatsApp).
   */
  fun publishChatReadReceipt(childId: Long, readerRole: String) {
    val rawId = if (childId > 0L) childId else 1L
    val targetId = resolveCanonicalChildId(rawId)
    val authCode = resolveAuthoritativePairingCode(targetId)
    val json = JSONObject().apply {
      put("type", "CHAT_READ")
      put("childId", targetId)
      if (authCode.isNotBlank()) {
        put("pairingCode", authCode)
      }
      put("readerRole", readerRole.uppercase())
      put("timestamp", System.currentTimeMillis())
    }
    DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_DATA}/chat_read_$targetId",
      json = json,
      retain = false
    )
    DirectP2pSocketEngine.pushDirectLanPacket(json)
    DirectP2pSocketEngine.broadcastUdpJson(json)
  }

  /**
   * Отправляет живой статус набора текста в чате («печатает •••» как в WhatsApp).
   */
  fun publishChatTypingStatus(childId: Long, senderRole: String, isTyping: Boolean) {
    val rawId = if (childId > 0L) childId else 1L
    val targetId = resolveCanonicalChildId(rawId)
    val authCode = resolveAuthoritativePairingCode(targetId)
    val json = JSONObject().apply {
      put("type", "CHAT_TYPING")
      put("childId", targetId)
      if (authCode.isNotBlank()) {
        put("pairingCode", authCode)
      }
      put("senderRole", senderRole.uppercase())
      put("isTyping", isTyping)
      put("timestamp", System.currentTimeMillis())
    }
    DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_DATA}/chat_typing_$targetId",
      json = json,
      retain = false
    )
    DirectP2pSocketEngine.pushDirectLanPacket(json)
    DirectP2pSocketEngine.broadcastUdpJson(json)
  }

  /**
   * Отправляет синхронную команду полной очистки чата на телефон ребёнка и другие устройства родителя.
   */
  suspend fun publishChatClear(
    childId: Long,
    clearPc: Boolean = true,
    clearedAtMs: Long = System.currentTimeMillis()
  ): Long {
    val rawId = if (childId > 0L) childId else 1L
    val targetId = resolveCanonicalChildId(rawId)
    val effectiveClearedAt = clearedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
    recordChatClearedLocally(targetId, effectiveClearedAt)
    if (rawId != targetId) {
      recordChatClearedLocally(rawId, effectiveClearedAt)
    }

    val authCode = getCachedChild(targetId)?.pairingCode?.takeIf { it.isNotBlank() }
      ?: resolveAuthoritativePairingCode(targetId)
    val json = JSONObject().apply {
      put("type", "CHAT_CLEAR")
      put("childId", targetId)
      if (authCode.isNotBlank()) {
        put("pairingCode", authCode)
      }
      put("clearedAt", effectiveClearedAt)
      put("clearPc", clearPc)
      put("timestamp", effectiveClearedAt)
    }
    val targets = DirectP2pSocketEngine.buildLegacyChildTargetIds(
      targetId = targetId,
      aliasId = idAliasMap[targetId],
      pairingCode = authCode,
      knownChildCount = childrenCache.size
    )
    for (tid in targets) {
      DirectP2pSocketEngine.publishTcpSocketPacket(
        topic = "${DirectP2pSocketEngine.TOPIC_DATA}/chat_$tid",
        json = JSONObject(json.toString()).apply { put("childId", tid) },
        retain = false
      )
    }
    val cleanCode = DirectP2pSocketEngine.normalizePairingCode(authCode)
    if (cleanCode.length >= 6) {
      DirectP2pSocketEngine.publishTcpSocketPacket(
        topic = "${DirectP2pSocketEngine.TOPIC_DATA}/chat_code_$cleanCode",
        json = json,
        retain = false
      )
    }
    DirectP2pSocketEngine.pushDirectLanPacket(json)
    DirectP2pSocketEngine.broadcastUdpJson(json)
    return effectiveClearedAt
  }

  suspend fun publishAlert(alert: AlertNotificationEntity) {
    val targetId = resolveCanonicalChildId(if (alert.childId > 0L) alert.childId else 1L)
    val cachedProfile = getCachedChild(targetId)
    val effectiveId = alert.id.takeIf { it > 0 } ?: System.currentTimeMillis()
    alertsCache[effectiveId] = alert.copy(id = effectiveId, childId = targetId)
    val json = JSONObject().apply {
      put("type", "ALERT")
      put("id", effectiveId)
      put("childId", targetId)
      if (!cachedProfile?.pairingCode.isNullOrBlank()) {
        put("pairingCode", cachedProfile?.pairingCode)
      }
      if (!cachedProfile?.name.isNullOrBlank()) {
        put("childName", cachedProfile?.name)
      }
      put("alertType", alert.type)
      put("title", alert.title)
      put("message", alert.message)
      put("payload", alert.extraPayload)
      put("timestamp", alert.timestamp)
    }
    // retain = false: тревоги и сигналы внимания не должны храниться на брокере и срабатывать повторно на следующий день!
    DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_DATA}/alert_$targetId",
      json = json,
      retain = false
    )
    DirectP2pSocketEngine.pushDirectLanPacket(json)
    DirectP2pSocketEngine.broadcastUdpJson(json)
  }

  suspend fun pollDataTopic() {
    // Handled instantaneously by DirectP2pSocketEngine binary TCP socket stream
  }

  fun getCachedHistory24h(childId: Long): List<LocationBreadcrumb> {
    val targetId = resolveCanonicalChildId(if (childId > 0L) childId else 1L)
    val all = mutableListOf<LocationBreadcrumb>()
    historyCache[targetId]?.let { synchronized(it) { all.addAll(it) } }
    if (all.isEmpty()) {
      idAliasMap[targetId]?.let { alias ->
        historyCache[alias]?.let { synchronized(it) { all.addAll(it) } }
      }
    }
    if (all.isEmpty() && historyCache.size == 1) {
      historyCache.values.firstOrNull()?.let { synchronized(it) { all.addAll(it) } }
    }
    val cutoff = System.currentTimeMillis() - 24L * 3600L * 1000L
    return all.filter { it.timestamp >= cutoff }.distinctBy { it.timestamp / 2000L }.sortedBy { it.timestamp }
  }

  fun getCachedApps(childId: Long): List<AppControlEntity> {
    val targetId = resolveCanonicalChildId(if (childId > 0L) childId else 1L)
    appsCache[targetId]?.let { if (it.isNotEmpty()) return it.map { a -> a.copy(childId = childId) } }
    idAliasMap[targetId]?.let { alias ->
      appsCache[alias]?.let { if (it.isNotEmpty()) return it.map { a -> a.copy(childId = childId) } }
    }
    // Никакого «если в кэше один список — отдать его любому ребёнку»: иначе родитель
    // видел список программ другого устройства (например, своего собственного телефона).
    return emptyList()
  }

  fun getCachedChats(childId: Long): List<ChatMessageEntity> {
    val targetId = resolveCanonicalChildId(if (childId > 0L) childId else 1L)
    val list = chatCache[targetId]
      ?: idAliasMap[targetId]?.let { chatCache[it] }
      ?: (if (chatCache.size == 1) chatCache.values.firstOrNull() else null)
      ?: return emptyList()
    synchronized(list) {
      return list.map { it.copy(childId = childId) }.sortedBy { it.timestamp }
    }
  }

  fun getCachedAlerts(): List<AlertNotificationEntity> {
    return alertsCache.values
      .filterNot { alert ->
        alert.timestamp <= clearedAllAlertsBeforeMs ||
          deletedAlertTimestamps.any { kotlin.math.abs(it - alert.timestamp) < 2500L }
      }
      .sortedByDescending { it.timestamp }
  }

  fun markAlertDeleted(alertId: Long, timestamp: Long) {
    if (timestamp > 0L) {
      deletedAlertTimestamps.add(timestamp)
    }
    alertsCache.remove(alertId)
    val matchingKeys = alertsCache.entries
      .filter { it.key == alertId || (timestamp > 0L && kotlin.math.abs(it.value.timestamp - timestamp) < 2500L) }
      .map { it.key }
    for (k in matchingKeys) {
      alertsCache.remove(k)
    }
  }

  fun clearAllAlertsCache() {
    val now = System.currentTimeMillis()
    clearedAllAlertsBeforeMs = now
    for (alert in alertsCache.values) {
      deletedAlertTimestamps.add(alert.timestamp)
    }
    alertsCache.clear()
  }

  suspend fun publishContentRules(rules: List<com.example.data.model.ContentRuleEntity>) {
    _contentRulesFlow.value = rules
    val arr = JSONArray()
    for (r in rules) {
      arr.put(
        JSONObject().apply {
          put("id", r.id)
          put("ruleType", r.ruleType)
          put("value", r.value)
          put("displayName", r.displayName)
          put("isBlocked", r.isBlocked)
          put("hitsCount", r.hitsCount)
        }
      )
    }
    val json = JSONObject().apply {
      put("type", "RULES_LIST")
      put("rules", arr)
      put("timestamp", System.currentTimeMillis())
    }
    DirectP2pSocketEngine.publishTcpSocketPacket(
      topic = "${DirectP2pSocketEngine.TOPIC_DATA}/rules",
      json = json,
      retain = true
    )
  }
}
