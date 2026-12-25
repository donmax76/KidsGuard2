package com.example.data.cloud

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * Оценка расхода энергии приложения на телефоне ребёнка, которую присылает сам ребёнок
 * (см. [com.example.util.AppEnergyMeter]). Хранится только в памяти родителя — это
 * лёгкая телеметрия, отдельно от истории в Room.
 */
object ChildPowerStats {
  data class Snapshot(
    val appPercent: Int = -1,
    val mahPerHour: Float = 0f,
    val percentPerHour: Float = 0f,
    val cpuPercent1m: Float = -1f,
    val gpsStatusCode: String = "",
    val gpsStatusLabel: String = "",
    val gpsProvider: String = "",
    val gpsAccuracyMeters: Int = 0,
    val gpsFixAgeSec: Int = -1,
    val networkType: String = "",
    val dnsVpnActive: Boolean = false,
    val energyModeCode: String = "IDLE",
    val normStatusCode: String = "OK",
    val normMaxPercentPerHour: Float = 1.5f,
    val normMaxMahPerHour: Float = 68f,
    val idlePctPerHour: Float = -1f,
    val idleMahPerHour: Float = -1f,
    val parentViewPctPerHour: Float = -1f,
    val parentViewMahPerHour: Float = -1f,
    val liveScreenPctPerHour: Float = -1f,
    val liveScreenMahPerHour: Float = -1f,
    val screenMah: Float = 0f,
    val gpsMah: Float = 0f,
    val networkMah: Float = 0f,
    val controlMah: Float = 0f,
    val dnsMah: Float = 0f,
    val batteryCapacityMah: Int = 4500,
    val isCharging: Boolean = false,
    val measurementSource: String = "",
    val hasEnergyProfile: Boolean = false,
    val updatedAtMs: Long = 0L
  )

  private val _byChild = MutableStateFlow<Map<Long, Snapshot>>(emptyMap())
  val byChild: StateFlow<Map<Long, Snapshot>> = _byChild.asStateFlow()

  fun ingest(msg: JSONObject) {
    if (DirectP2pSocketEngine.currentRole == "CHILD") return
    val rawId = msg.optLong("childId", msg.optLong("id", 0L))
    val pktPairingCode = msg.optString("pairingCode", "").trim()
    val resolvedId = RealtimeCloudRelay.resolveCanonicalChildId(rawId, pktPairingCode)
    val id = if (resolvedId > 0L) resolvedId else rawId
    if (id <= 0L) return
    // Проверяем совпадение 6-значного кода с профилем родителя, если код передан
    val cachedParentChild = RealtimeCloudRelay.getCachedChild(id)
    if (cachedParentChild != null && pktPairingCode.isNotBlank()) {
      val localCode = cachedParentChild.pairingCode.replace("-", "").replace(" ", "").uppercase()
      val msgCode = pktPairingCode.replace("-", "").replace(" ", "").uppercase()
      if (localCode.length >= 6 && msgCode.length >= 6 && localCode != msgCode) {
        return
      }
    }
    val rawPercent = msg.optInt("appEnergyPercent", -1)
    val hasCpu = msg.has("cpuPercent1m")
    val hasGpsDiag = msg.has("gpsStatusCode") || msg.has("gpsStatusLabel")
    val hasProfileV2 = msg.optBoolean("energyProfileV2", false) || msg.has("energyMode")
    if (rawPercent !in -1..100 && !hasCpu && !hasGpsDiag && !hasProfileV2) return
    val rawMahPerHour = msg.optDouble("appMahPerHour", 0.0).toFloat()
    val rawPctPerHour = msg.optDouble("percentPerHour", 0.0).toFloat()
    val canonical = msg.optLong("canonicalChildId", id)
    applyParsedSnapshot(
      id = id,
      rawId = rawId,
      canonicalId = canonical,
      rawPercent = rawPercent,
      rawMahPerHour = rawMahPerHour,
      rawPctPerHour = rawPctPerHour,
      cpuPercent1m = if (hasCpu) msg.optDouble("cpuPercent1m", -1.0).toFloat() else null,
      gpsStatusCode = msg.optString("gpsStatusCode", ""),
      gpsStatusLabel = msg.optString("gpsStatusLabel", ""),
      gpsProvider = msg.optString("gpsProvider", ""),
      gpsAccuracyMeters = if (msg.has("gpsAccuracyMeters")) msg.optInt("gpsAccuracyMeters", 0) else null,
      gpsFixAgeSec = if (msg.has("gpsFixAgeSec")) msg.optInt("gpsFixAgeSec", -1) else null,
      networkType = msg.optString("networkType", ""),
      dnsVpnActive = if (msg.has("dnsVpnActive")) msg.optBoolean("dnsVpnActive", false) else null,
      energyModeCode = if (hasProfileV2) msg.optString("energyMode", "IDLE") else null,
      normStatusCode = if (hasProfileV2) msg.optString("normStatus", "OK") else null,
      normMaxPercentPerHour = if (msg.has("normMaxPctPerHour")) msg.optDouble("normMaxPctPerHour", 1.5).toFloat() else null,
      normMaxMahPerHour = if (msg.has("normMaxMahPerHour")) msg.optDouble("normMaxMahPerHour", 68.0).toFloat() else null,
      idlePctPerHour = if (msg.has("idlePctPerHour")) msg.optDouble("idlePctPerHour", -1.0).toFloat() else null,
      idleMahPerHour = if (msg.has("idleMahPerHour")) msg.optDouble("idleMahPerHour", -1.0).toFloat() else null,
      parentViewPctPerHour = if (msg.has("parentViewPctPerHour")) msg.optDouble("parentViewPctPerHour", -1.0).toFloat() else null,
      parentViewMahPerHour = if (msg.has("parentViewMahPerHour")) msg.optDouble("parentViewMahPerHour", -1.0).toFloat() else null,
      liveScreenPctPerHour = if (msg.has("liveScreenPctPerHour")) msg.optDouble("liveScreenPctPerHour", -1.0).toFloat() else null,
      liveScreenMahPerHour = if (msg.has("liveScreenMahPerHour")) msg.optDouble("liveScreenMahPerHour", -1.0).toFloat() else null,
      screenMah = if (msg.has("screenMah")) msg.optDouble("screenMah", 0.0).toFloat() else null,
      gpsMah = if (msg.has("gpsMah")) msg.optDouble("gpsMah", 0.0).toFloat() else null,
      networkMah = if (msg.has("networkMah")) msg.optDouble("networkMah", 0.0).toFloat() else null,
      controlMah = if (msg.has("controlMah")) msg.optDouble("controlMah", 0.0).toFloat() else null,
      dnsMah = if (msg.has("dnsMah")) msg.optDouble("dnsMah", 0.0).toFloat() else null,
      batteryCapacityMah = if (msg.has("batteryCapacityMah")) msg.optInt("batteryCapacityMah", 4500) else null,
      isCharging = if (msg.has("isCharging")) msg.optBoolean("isCharging", false) else null,
      measurementSource = if (msg.has("measurementSource")) msg.optString("measurementSource", "") else null,
      hasEnergyProfileV2 = hasProfileV2
    )
  }

  internal fun applyParsedSnapshot(
    id: Long,
    rawId: Long = id,
    canonicalId: Long = id,
    rawPercent: Int = -1,
    rawMahPerHour: Float = 0f,
    rawPctPerHour: Float = 0f,
    cpuPercent1m: Float? = null,
    gpsStatusCode: String = "",
    gpsStatusLabel: String = "",
    gpsProvider: String = "",
    gpsAccuracyMeters: Int? = null,
    gpsFixAgeSec: Int? = null,
    networkType: String = "",
    dnsVpnActive: Boolean? = null,
    energyModeCode: String? = null,
    normStatusCode: String? = null,
    normMaxPercentPerHour: Float? = null,
    normMaxMahPerHour: Float? = null,
    idlePctPerHour: Float? = null,
    idleMahPerHour: Float? = null,
    parentViewPctPerHour: Float? = null,
    parentViewMahPerHour: Float? = null,
    liveScreenPctPerHour: Float? = null,
    liveScreenMahPerHour: Float? = null,
    screenMah: Float? = null,
    gpsMah: Float? = null,
    networkMah: Float? = null,
    controlMah: Float? = null,
    dnsMah: Float? = null,
    batteryCapacityMah: Int? = null,
    isCharging: Boolean? = null,
    measurementSource: String? = null,
    hasEnergyProfileV2: Boolean = false
  ) {
    val prev = _byChild.value[id]
    // Защита от старой сборки 58 на телефоне ребёнка (для Pro 34+ значения уже физически проверены)
    val cleanPercent = when {
      rawPercent < 0 -> prev?.appPercent ?: -1
      !hasEnergyProfileV2 && rawPercent > 12 -> (rawPercent / 25).coerceIn(1, 4)
      else -> rawPercent.coerceIn(0, 100)
    }
    val cleanMahPerHour = when {
      rawMahPerHour <= 0f -> prev?.mahPerHour ?: 0f
      hasEnergyProfileV2 -> rawMahPerHour.coerceIn(0.5f, 600f)
      rawMahPerHour > 180f -> (rawMahPerHour / 1000f).coerceIn(0.5f, 45f)
      else -> rawMahPerHour
    }
    val cleanPctPerHour = when {
      rawPctPerHour <= 0f -> prev?.percentPerHour ?: 0f
      hasEnergyProfileV2 -> rawPctPerHour.coerceIn(0.1f, 25f)
      rawPctPerHour > 5f -> (rawPctPerHour / 100f).coerceIn(0.1f, 1.5f)
      else -> rawPctPerHour
    }
    val cleanCpu1m = cpuPercent1m?.coerceIn(-1f, 100f) ?: (prev?.cpuPercent1m ?: -1f)
    val snapshot = Snapshot(
      appPercent = cleanPercent,
      mahPerHour = cleanMahPerHour,
      percentPerHour = cleanPctPerHour,
      cpuPercent1m = cleanCpu1m,
      gpsStatusCode = gpsStatusCode.ifBlank { prev?.gpsStatusCode.orEmpty() },
      gpsStatusLabel = gpsStatusLabel.ifBlank { prev?.gpsStatusLabel.orEmpty() },
      gpsProvider = gpsProvider.ifBlank { prev?.gpsProvider.orEmpty() },
      gpsAccuracyMeters = gpsAccuracyMeters ?: (prev?.gpsAccuracyMeters ?: 0),
      gpsFixAgeSec = gpsFixAgeSec ?: (prev?.gpsFixAgeSec ?: -1),
      networkType = networkType.ifBlank { prev?.networkType.orEmpty() },
      dnsVpnActive = dnsVpnActive ?: (prev?.dnsVpnActive ?: false),
      energyModeCode = energyModeCode?.takeIf { it.isNotBlank() } ?: (prev?.energyModeCode ?: "IDLE"),
      normStatusCode = normStatusCode?.takeIf { it.isNotBlank() } ?: (prev?.normStatusCode ?: "OK"),
      normMaxPercentPerHour = normMaxPercentPerHour?.coerceIn(0.5f, 20f) ?: (prev?.normMaxPercentPerHour ?: 1.5f),
      normMaxMahPerHour = normMaxMahPerHour?.coerceIn(10f, 1000f) ?: (prev?.normMaxMahPerHour ?: 68f),
      idlePctPerHour = if (idlePctPerHour != null && idlePctPerHour >= 0f) idlePctPerHour else (prev?.idlePctPerHour ?: -1f),
      idleMahPerHour = if (idleMahPerHour != null && idleMahPerHour >= 0f) idleMahPerHour else (prev?.idleMahPerHour ?: -1f),
      parentViewPctPerHour = if (parentViewPctPerHour != null && parentViewPctPerHour >= 0f) parentViewPctPerHour else (prev?.parentViewPctPerHour ?: -1f),
      parentViewMahPerHour = if (parentViewMahPerHour != null && parentViewMahPerHour >= 0f) parentViewMahPerHour else (prev?.parentViewMahPerHour ?: -1f),
      liveScreenPctPerHour = if (liveScreenPctPerHour != null && liveScreenPctPerHour >= 0f) liveScreenPctPerHour else (prev?.liveScreenPctPerHour ?: -1f),
      liveScreenMahPerHour = if (liveScreenMahPerHour != null && liveScreenMahPerHour >= 0f) liveScreenMahPerHour else (prev?.liveScreenMahPerHour ?: -1f),
      screenMah = screenMah?.coerceAtLeast(0f) ?: (prev?.screenMah ?: 0f),
      gpsMah = gpsMah?.coerceAtLeast(0f) ?: (prev?.gpsMah ?: 0f),
      networkMah = networkMah?.coerceAtLeast(0f) ?: (prev?.networkMah ?: 0f),
      controlMah = controlMah?.coerceAtLeast(0f) ?: (prev?.controlMah ?: 0f),
      dnsMah = dnsMah?.coerceAtLeast(0f) ?: (prev?.dnsMah ?: 0f),
      batteryCapacityMah = batteryCapacityMah?.coerceIn(3000, 7000) ?: (prev?.batteryCapacityMah ?: 4500),
      isCharging = isCharging ?: (prev?.isCharging ?: false),
      measurementSource = measurementSource?.takeIf { it.isNotBlank() } ?: (prev?.measurementSource.orEmpty()),
      hasEnergyProfile = hasEnergyProfileV2 || (prev?.hasEnergyProfile == true),
      updatedAtMs = System.currentTimeMillis()
    )
    var updated = _byChild.value + (id to snapshot)
    if (rawId > 0L && rawId != id) updated = updated + (rawId to snapshot)
    if (canonicalId > 0L && canonicalId != id) updated = updated + (canonicalId to snapshot)
    _byChild.value = updated
    if (snapshot.hasEnergyProfile) {
      persistSnapshotToDisk(id, snapshot)
    }
  }

  private const val POWER_CACHE_PREFS = "kidsguard_parent_power_cache"
  private const val KEY_POWER_CACHE_JSON = "power_snapshots_json"

  @Volatile
  private var hydratedFromDisk: Boolean = false

  private fun persistSnapshotToDisk(childId: Long, snap: Snapshot) {
    val ctx = DirectP2pSocketEngine.appContext ?: return
    if (DirectP2pSocketEngine.currentRole == "CHILD") return
    try {
      val prefs = ctx.applicationContext.getSharedPreferences(POWER_CACHE_PREFS, android.content.Context.MODE_PRIVATE)
      val root = try {
        val raw = prefs.getString(KEY_POWER_CACHE_JSON, null)
        if (raw.isNullOrBlank()) JSONObject() else JSONObject(raw)
      } catch (_: Exception) {
        JSONObject()
      }
      val item = JSONObject().apply {
        put("appEnergyPercent", snap.appPercent)
        put("appMahPerHour", snap.mahPerHour.toDouble())
        put("percentPerHour", snap.percentPerHour.toDouble())
        put("cpuPercent1m", snap.cpuPercent1m.toDouble())
        put("energyProfileV2", true)
        put("energyMode", snap.energyModeCode)
        put("normStatus", snap.normStatusCode)
        put("normMaxPctPerHour", snap.normMaxPercentPerHour.toDouble())
        put("normMaxMahPerHour", snap.normMaxMahPerHour.toDouble())
        put("idlePctPerHour", snap.idlePctPerHour.toDouble())
        put("idleMahPerHour", snap.idleMahPerHour.toDouble())
        put("parentViewPctPerHour", snap.parentViewPctPerHour.toDouble())
        put("parentViewMahPerHour", snap.parentViewMahPerHour.toDouble())
        put("liveScreenPctPerHour", snap.liveScreenPctPerHour.toDouble())
        put("liveScreenMahPerHour", snap.liveScreenMahPerHour.toDouble())
        put("screenMah", snap.screenMah.toDouble())
        put("gpsMah", snap.gpsMah.toDouble())
        put("networkMah", snap.networkMah.toDouble())
        put("controlMah", snap.controlMah.toDouble())
        put("dnsMah", snap.dnsMah.toDouble())
        put("batteryCapacityMah", snap.batteryCapacityMah)
        put("isCharging", snap.isCharging)
        put("measurementSource", snap.measurementSource)
        put("updatedAtMs", snap.updatedAtMs)
      }
      root.put(childId.toString(), item)
      prefs.edit().putString(KEY_POWER_CACHE_JSON, root.toString()).apply()
    } catch (_: Exception) {}
  }

  fun hydrateFromDisk(context: android.content.Context?) {
    if (context == null || hydratedFromDisk) return
    hydratedFromDisk = true
    try {
      val prefs = context.applicationContext.getSharedPreferences(POWER_CACHE_PREFS, android.content.Context.MODE_PRIVATE)
      val raw = prefs.getString(KEY_POWER_CACHE_JSON, null) ?: return
      val root = JSONObject(raw)
      val keys = root.keys()
      var map = _byChild.value
      while (keys.hasNext()) {
        val k = keys.next()
        val cid = k.toLongOrNull() ?: continue
        if (map[cid]?.hasEnergyProfile == true) continue
        val o = root.optJSONObject(k) ?: continue
        val snap = Snapshot(
          appPercent = o.optInt("appEnergyPercent", -1),
          mahPerHour = o.optDouble("appMahPerHour", 0.0).toFloat(),
          percentPerHour = o.optDouble("percentPerHour", 0.0).toFloat(),
          cpuPercent1m = o.optDouble("cpuPercent1m", -1.0).toFloat(),
          energyModeCode = o.optString("energyMode", "IDLE"),
          normStatusCode = o.optString("normStatus", "OK"),
          normMaxPercentPerHour = o.optDouble("normMaxPctPerHour", 1.5).toFloat(),
          normMaxMahPerHour = o.optDouble("normMaxMahPerHour", 68.0).toFloat(),
          idlePctPerHour = o.optDouble("idlePctPerHour", -1.0).toFloat(),
          idleMahPerHour = o.optDouble("idleMahPerHour", -1.0).toFloat(),
          parentViewPctPerHour = o.optDouble("parentViewPctPerHour", -1.0).toFloat(),
          parentViewMahPerHour = o.optDouble("parentViewMahPerHour", -1.0).toFloat(),
          liveScreenPctPerHour = o.optDouble("liveScreenPctPerHour", -1.0).toFloat(),
          liveScreenMahPerHour = o.optDouble("liveScreenMahPerHour", -1.0).toFloat(),
          screenMah = o.optDouble("screenMah", 0.0).toFloat(),
          gpsMah = o.optDouble("gpsMah", 0.0).toFloat(),
          networkMah = o.optDouble("networkMah", 0.0).toFloat(),
          controlMah = o.optDouble("controlMah", 0.0).toFloat(),
          dnsMah = o.optDouble("dnsMah", 0.0).toFloat(),
          batteryCapacityMah = o.optInt("batteryCapacityMah", 4500),
          isCharging = o.optBoolean("isCharging", false),
          measurementSource = o.optString("measurementSource", ""),
          hasEnergyProfile = true,
          updatedAtMs = o.optLong("updatedAtMs", 0L)
        )
        map = map + (cid to snap)
      }
      _byChild.value = map
    } catch (_: Exception) {}
  }

  /**
   * Обновляет диагностическую строку GPS/Сети напрямую из облачного снимка Firebase Firestore
   * (чтобы статус обновлялся мгновенно, даже если P2P-сокет сейчас спит).
   */
  fun updateFromFirestoreDiag(
    childId: Long,
    gpsStatusCode: String,
    gpsStatusLabel: String,
    gpsProvider: String = "",
    networkType: String = ""
  ) {
    if (childId <= 0L) return
    if (gpsStatusCode.isBlank() && gpsStatusLabel.isBlank()) return
    val canon = try { RealtimeCloudRelay.resolveCanonicalChildId(childId) } catch (_: Exception) { childId }
    applyParsedSnapshot(
      id = childId,
      rawId = childId,
      canonicalId = canon,
      gpsStatusCode = gpsStatusCode,
      gpsStatusLabel = gpsStatusLabel,
      gpsProvider = gpsProvider,
      networkType = networkType
    )
  }

  /**
   * Мгновенно сбрасывает устаревшую надпись «GPS выключен родителем» на телефоне родителя,
   * как только родитель переключил кнопку «GPS (спутники)» или «По сети и вышкам».
   */
  fun setOptimisticGeoStatus(
    childId: Long,
    gpsEnabled: Boolean,
    networkEnabled: Boolean
  ) {
    if (childId <= 0L) return
    val (code, label) = when {
      gpsEnabled && networkEnabled -> "WAITING_FIX" to "Включён режим GPS + Сеть — запрос координат..."
      gpsEnabled -> "WAITING_FIX" to "Включён GPS (спутники) — поиск сигнала..."
      networkEnabled -> "WAITING_FIX" to "Включён режим «По сети/вышкам» — запрос координат..."
      else -> "GPS_DISABLED_BY_PARENT" to "Геолокация выключена родителем (GPS и Сеть)"
    }
    val canon = try { RealtimeCloudRelay.resolveCanonicalChildId(childId) } catch (_: Exception) { childId }
    applyParsedSnapshot(
      id = childId,
      rawId = childId,
      canonicalId = canon,
      gpsStatusCode = code,
      gpsStatusLabel = label
    )
  }

  fun snapshotFor(childId: Long): Snapshot? = _byChild.value[childId]
}
