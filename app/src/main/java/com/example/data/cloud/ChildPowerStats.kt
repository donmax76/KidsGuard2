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
    if (rawPercent !in -1..100 && !hasCpu && !hasGpsDiag) return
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
      dnsVpnActive = if (msg.has("dnsVpnActive")) msg.optBoolean("dnsVpnActive", false) else null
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
    dnsVpnActive: Boolean? = null
  ) {
    val prev = _byChild.value[id]
    // Защита от старой сборки 58 на телефоне ребёнка, где мА·мс делились на 3 600 вместо 3 600 000:
    val cleanPercent = when {
      rawPercent < 0 -> prev?.appPercent ?: -1
      rawPercent > 12 -> (rawPercent / 25).coerceIn(1, 4)
      else -> rawPercent
    }
    val cleanMahPerHour = when {
      rawMahPerHour <= 0f -> prev?.mahPerHour ?: 0f
      rawMahPerHour > 180f -> (rawMahPerHour / 1000f).coerceIn(0.5f, 45f)
      else -> rawMahPerHour
    }
    val cleanPctPerHour = when {
      rawPctPerHour <= 0f -> prev?.percentPerHour ?: 0f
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
      updatedAtMs = System.currentTimeMillis()
    )
    var updated = _byChild.value + (id to snapshot)
    if (rawId > 0L && rawId != id) updated = updated + (rawId to snapshot)
    if (canonicalId > 0L && canonicalId != id) updated = updated + (canonicalId to snapshot)
    _byChild.value = updated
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
