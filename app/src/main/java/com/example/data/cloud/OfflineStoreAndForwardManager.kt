package com.example.data.cloud

import android.content.Context
import com.example.data.local.KidsGuardDatabase
import com.example.data.model.LocationBreadcrumb
import com.example.data.model.OfflineActivityLogEntity
import com.example.data.model.OfflineLocationPointEntity
import com.example.data.model.OfflineScreenshotEntity
import com.example.util.CapturedScreenItem
import com.example.util.ScreenShotManager
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

data class OfflineSyncStats(
  val pendingChildLogsCount: Int = 0,
  val pendingChildLocationsCount: Int = 0,
  val pendingChildScreenshotsCount: Int = 0,
  val totalSyncedLogsOnParent: Int = 0,
  val totalSyncedLocationsOnParent: Int = 0,
  val totalSyncedScreenshotsOnParent: Int = 0,
  val lastSyncTimestampMs: Long = 0L,
  val statusMessage: String = "Оффлайн-кэш Room + SQLite активен"
)

/**
 * Менеджер локального оффлайн-хранения (Room SQLite) и отложенной P2P-переброски (Store-and-Forward).
 *
 * Когда родитель не в эфире (нет интернета или приложение родителя закрыто):
 * 1) Телефон ребёнка сохраняет всю историю гео-данных (FusedLocationProviderClient),
 *    активности приложений по часам и снимков экрана (MediaProjection / Accessibility) в локальную БД Room.
 * 2) Компьютер ребёнка (hosts_blocker.py) сохраняет историю окон, программ и скриншотов в локальную БД SQLite.
 * 3) При появлении связи ребёнок автоматически перебрасывает пакет `OFFLINE_HISTORY_BUNDLE` родителю по P2P.
 */
object OfflineStoreAndForwardManager {
  internal const val OFFLINE_CELL_STUB_TTL_MS = 24L * 3600_000L
  private val scopeExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> }
  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  private val scope = CoroutineScope(Dispatchers.IO.limitedParallelism(2) + SupervisorJob() + scopeExceptionHandler)
  private val flushInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

  private val _syncStats = MutableStateFlow(OfflineSyncStats())
  val syncStats: StateFlow<OfflineSyncStats> = _syncStats.asStateFlow()

  private fun currentHourOfDay(ts: Long = System.currentTimeMillis()): Int {
    val cal = Calendar.getInstance()
    cal.timeInMillis = ts
    return cal.get(Calendar.HOUR_OF_DAY).coerceIn(0, 23)
  }

  private fun currentDateIso(ts: Long = System.currentTimeMillis()): String {
    return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ts))
  }

  fun recordChildActivityOffline(
    context: Context,
    childId: Long,
    packageName: String,
    appName: String,
    windowTitle: String = "",
    durationSeconds: Int = 60,
    deviceType: String = "PHONE",
    eventTimestampMs: Long = 0L
  ) {
    if (childId <= 0L) return
    val isWeb = packageName.startsWith("web:", ignoreCase = true)
    if (isWeb) {
      if (com.example.service.KidsGuardDnsFilterVpnService.isLegacyDnsOnlyActivityLog(packageName, windowTitle)) {
        return
      }
    } else {
      if (durationSeconds <= 5) return
      if (com.example.util.DeviceUsageTracker.isSystemShellOrNoiseEntry(packageName, appName) ||
          com.example.util.DeviceUsageTracker.isSystemShellOrNoiseEntry(packageName, windowTitle)) {
        return
      }
    }
    scope.launch {
      try {
        val ts = if (eventTimestampMs > 0L) eventTimestampMs else System.currentTimeMillis()
        val dao = KidsGuardDatabase.getDatabase(context).kidsGuardDao()
        val dedupHalfWindow = if (isWeb) 20_000L else 15_000L
        if (dao.existsActivityLogNearTimestamp(childId, packageName, ts - dedupHalfWindow, ts + dedupHalfWindow) > 0) {
          return@launch
        }
        dao.insertOfflineActivityLog(
          OfflineActivityLogEntity(
            childId = childId,
            deviceType = deviceType,
            packageName = packageName,
            appName = appName,
            windowTitle = if (isWeb) windowTitle else "",
            durationSeconds = durationSeconds,
            hourOfDay = currentHourOfDay(ts),
            dateIso = currentDateIso(ts),
            timestamp = ts,
            isSyncedToParent = false
          )
        )
        dao.trimOfflineActivityLogs(childId)
        refreshPendingCounts(context, childId)
        if (DirectP2pSocketEngine.isParentActivelyConnected()) {
          flushUnsyncedHistoryToParent(context, childId)
        }
      } catch (_: Exception) {}
    }
  }

  @Volatile
  private var lastRecordedLocLat: Double = 0.0
  @Volatile
  private var lastRecordedLocLng: Double = 0.0
  @Volatile
  private var lastRecordedLocMs: Long = 0L

  private const val ROUTE_MIN_DISTANCE_METERS = com.example.location.LiveLocationTracker.ADAPTIVE_MOVEMENT_THRESHOLD_METERS

  /**
   * Pro 27: Записываем точку маршрута ТОЛЬКО при первом фиксе или реальном сдвиге >= 50 м.
   * На стоянке (< 50 м) дубли НЕ плодятся ни в Room, ни в Firebase, ни в списке маршрута!
   */
  internal fun shouldRecordOfflineRoutePoint(
    hasPrev: Boolean,
    movedMeters: Double,
    forceRecord: Boolean = false,
    minDistanceMeters: Double = ROUTE_MIN_DISTANCE_METERS
  ): Boolean {
    if (!hasPrev) return true
    if (movedMeters >= minDistanceMeters) return true
    if (forceRecord && movedMeters >= 20.0) return true
    return false
  }

  @Volatile
  private var lastRecordedCellSig: String = ""
  @Volatile
  private var lastRecordedCellSigMs: Long = 0L

  fun recordChildLocationOffline(
    context: Context,
    childId: Long,
    lat: Double,
    lng: Double,
    address: String,
    speedKmh: Float,
    accuracyMeters: Float,
    source: String = "NETWORK",
    forceRecord: Boolean = false,
    cellSignature: String = ""
  ) {
    if (childId <= 0L || (lat == 0.0 && lng == 0.0)) return
    if (com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(lat, lng)) return
    scope.launch {
      try {
        val now = System.currentTimeMillis()
        val prevLat = lastRecordedLocLat
        val prevLng = lastRecordedLocLng
        val hasPrev = prevLat != 0.0 || prevLng != 0.0
        val movedM = if (hasPrev) {
          com.example.location.LiveLocationTracker.haversineDistanceMeters(prevLat, prevLng, lat, lng)
        } else {
          Double.MAX_VALUE
        }

        // Pro 27: На стоянке (< 50 м) точка-дубликат НЕ добавляется!
        if (!shouldRecordOfflineRoutePoint(hasPrev = hasPrev, movedMeters = movedM, forceRecord = forceRecord)) {
          return@launch
        }

        lastRecordedLocLat = lat
        lastRecordedLocLng = lng
        lastRecordedLocMs = now

        val cleanSource = source.trim().uppercase().ifBlank { "NETWORK" }
        val taggedAddress = when {
          cleanSource == "GPS" -> address.ifBlank { "Точка маршрута GPS" }
          address.contains("Вышки", ignoreCase = true) || address.contains("Сеть", ignoreCase = true) -> address
          address.isNotBlank() -> "$address [Сеть/Вышки]"
          else -> "Точка маршрута [Сеть/Вышки]"
        }.take(200)

        val dao = KidsGuardDatabase.getDatabase(context).kidsGuardDao()
        dao.insertOfflineLocationPoint(
          OfflineLocationPointEntity(
            childId = childId,
            latitude = lat,
            longitude = lng,
            address = taggedAddress,
            speedKmh = speedKmh,
            accuracyMeters = accuracyMeters,
            timestamp = now,
            isSyncedToParent = false,
            source = cleanSource,
            cellSignature = cellSignature.take(64)
          )
        )
        dao.trimOfflineLocationPoints(childId)
        refreshPendingCounts(context, childId)

        // Если интернет/Wi-Fi разрешён — сразу отправляем напрямую в Firebase!
        if (DirectP2pSocketEngine.childNetworkAllowed()) {
          flushUnsyncedHistoryToParent(context, childId)
        }
      } catch (_: Exception) {}
    }
  }

  /**
   * Pro 17/27: Сохраняет отпечаток сотовой вышки мобильного оператора в офлайне (когда нет GPS и нет интернета),
   * ТОЛЬКО при смене вышки — на одной и той же вышке дубли не пишутся!
   */
  fun recordOfflineCellTowerSighting(
    context: Context,
    childId: Long,
    cellSignature: String
  ) {
    val cleanSig = cellSignature.trim().take(64)
    if (childId <= 0L || cleanSig.isBlank()) return
    scope.launch {
      try {
        val now = System.currentTimeMillis()
        if (cleanSig == lastRecordedCellSig) return@launch
        lastRecordedCellSig = cleanSig
        lastRecordedCellSigMs = now

        val dao = KidsGuardDatabase.getDatabase(context).kidsGuardDao()
        dao.insertOfflineLocationPoint(
          OfflineLocationPointEntity(
            childId = childId,
            latitude = 0.0,
            longitude = 0.0,
            address = "Сотовая вышка $cleanSig [Сеть/Вышки]",
            speedKmh = 0f,
            accuracyMeters = 450f,
            timestamp = now,
            isSyncedToParent = false,
            source = "CELL",
            cellSignature = cleanSig
          )
        )
        dao.trimOfflineLocationPoints(childId)
        refreshPendingCounts(context, childId)
      } catch (_: Exception) {}
    }
  }

  fun recordChildScreenshotOffline(
    context: Context,
    childId: Long,
    activeAppName: String,
    statusNote: String,
    base64Bitmap: String,
    deviceType: String = "PHONE"
  ) {
    if (childId <= 0L || base64Bitmap.isBlank()) return
  }

  private suspend fun refreshPendingCounts(context: Context, childId: Long) {
    try {
      val dao = KidsGuardDatabase.getDatabase(context).kidsGuardDao()
      val logs = dao.getUnsyncedActivityLogs(childId)
      val locs = dao.getUnsyncedLocationPoints(childId)
      val shots = dao.getUnsyncedScreenshots(childId)
      _syncStats.value = _syncStats.value.copy(
        pendingChildLogsCount = logs.size,
        pendingChildLocationsCount = locs.size,
        pendingChildScreenshotsCount = shots.size
      )
    } catch (_: Exception) {}
  }

  /**
   * Pro 16: Двухканальная синхронизация оффлайн-маршрута и активности ребёнка:
   * 1. Точки маршрута (GPS + Сеть/Вышки) выгружаются пачкой в Firebase Firestore (`/locations`),
   *    чтобы ВСЕ привязанные родители (2, 3+) гарантированно получили полную линию маршрута за 24ч,
   *    даже если их телефоны были закрыты в момент возвращения ребёнка в зону Wi-Fi!
   * 2. Логи активности (и быстрый дубль маршрута) дополнительно отправляются по активному P2P-каналу.
   */
  fun flushUnsyncedHistoryToParent(context: Context, childId: Long) {
    if (childId <= 0L) return
    if (!DirectP2pSocketEngine.childNetworkAllowed()) return
    if (!flushInFlight.compareAndSet(false, true)) return
    scope.launch {
      try {
        val appCtx = context.applicationContext
        val dao = KidsGuardDatabase.getDatabase(appCtx).kidsGuardDao()
        val cfg = dao.getFamilyConfigOnce()
        val bootCfg = com.example.util.BootPrefs.load(appCtx)
        if (cfg?.selectedRole != "CHILD" && bootCfg.permanentHardwareRole != "CHILD") return@launch

        val unsyncedLogs = dao.getUnsyncedActivityLogs(childId)
        val unsyncedLocs = dao.getUnsyncedLocationPoints(childId)
        try { dao.deleteOfflineScreenshotsForChild(childId) } catch (_: Exception) {}

        if (unsyncedLogs.isEmpty() && unsyncedLocs.isEmpty()) {
          return@launch
        }

        // 1. Pro 17: Сначала расшифровываем оффлайн-вышки мобильного оператора (где lat=0, lng=0, но есть cellSignature)
        val resolvedLocs = mutableListOf<OfflineLocationPointEntity>()
        val expiredStubIds = mutableListOf<Long>()
        val nowMs = System.currentTimeMillis()
        for (pt in unsyncedLocs) {
          if (pt.latitude == 0.0 && pt.longitude == 0.0) {
            if (pt.cellSignature.isNotBlank()) {
              val resolved = com.example.location.LiveLocationTracker.resolveCellSignatureToLocationOnline(pt.cellSignature)
              if (resolved != null) {
                val geocoded = com.example.location.LiveLocationTracker.reverseGeocodeExact(
                  appCtx, resolved.latitude, resolved.longitude
                )
                val finalAddr = if (geocoded.isNotBlank()) "$geocoded [Сеть/Вышки]" else "Сотовая вышка [Сеть/Вышки]"
                val finalAcc = if (resolved.accuracy > 0f) resolved.accuracy else 450f
                dao.updateOfflineLocationResolved(pt.id, resolved.latitude, resolved.longitude, finalAddr.take(200), finalAcc, "CELL")
                resolvedLocs.add(
                  pt.copy(
                    latitude = resolved.latitude,
                    longitude = resolved.longitude,
                    address = finalAddr.take(200),
                    accuracyMeters = finalAcc,
                    source = "CELL"
                  )
                )
              } else if ((nowMs - pt.timestamp) > OFFLINE_CELL_STUB_TTL_MS) {
                expiredStubIds.add(pt.id)
              }
            } else {
              expiredStubIds.add(pt.id)
            }
          } else {
            // Догеокодируем оффлайн-точки без улицы при возвращении интернета
            val finalPt = if (pt.address.startsWith("Точка маршрута (")) {
              val geocoded = com.example.location.LiveLocationTracker.reverseGeocodeExact(appCtx, pt.latitude, pt.longitude)
              if (geocoded.isNotBlank()) {
                val tagged = if (pt.source == "GPS") geocoded else "$geocoded [Сеть/Вышки]"
                dao.updateOfflineLocationResolved(pt.id, pt.latitude, pt.longitude, tagged.take(200), pt.accuracyMeters, pt.source)
                pt.copy(address = tagged.take(200))
              } else pt
            } else pt
            resolvedLocs.add(finalPt)
          }
        }
        if (expiredStubIds.isNotEmpty()) {
          dao.markLocationPointsSynced(expiredStubIds)
        }

        // 2. Облачная выгрузка маршрута в Firebase Firestore для ВСЕХ родителей
        var cloudLocsUploaded = false
        val pairingCode = bootCfg.pairingCode.ifBlank {
          dao.getChildByIdOnce(childId)?.pairingCode.orEmpty()
        }
        if (resolvedLocs.isNotEmpty() && pairingCode.isNotBlank()) {
          val payloads = resolvedLocs.map { pt ->
            val inferredSrc = pt.source.trim().uppercase().takeIf {
              it in setOf("GPS", "NETWORK", "CELL", "PASSIVE", "FUSED")
            } ?: when {
              pt.address.contains("Вышки", ignoreCase = true) -> "CELL"
              pt.address.contains("Сеть", ignoreCase = true) -> "NETWORK"
              pt.accuracyMeters > 120f -> "NETWORK"
              else -> "GPS"
            }
            FirestoreCloudBridge.CloudLocationPointPayload(
              latitude = pt.latitude,
              longitude = pt.longitude,
              accuracyMeters = pt.accuracyMeters,
              speedKmh = pt.speedKmh,
              source = inferredSrc,
              address = pt.address,
              recordedAtMs = pt.timestamp
            )
          }
          cloudLocsUploaded = FirestoreCloudBridge.uploadLocationPointsBatch(
            context = appCtx,
            childId = childId,
            rawPairingCode = pairingCode,
            points = payloads
          )
          if (cloudLocsUploaded) {
            dao.markLocationPointsSynced(resolvedLocs.map { it.id })
            // Обновляем свежую точку прямо в основном документе присутствия ребёнка в Firebase!
            val newest = resolvedLocs.maxByOrNull { it.timestamp }
            if (newest != null) {
              dao.updateChildLocation(childId, newest.latitude, newest.longitude, newest.address, newest.timestamp)
              FirestoreCloudBridge.publishChildBrokerOrLockUpdateAsync(
                context = appCtx,
                childId = childId,
                rawPairingCode = pairingCode,
                source = "LOCATION_SYNC",
                force = false
              )
            }
          }
        }

        // 2. Быстрая P2P-доставка логов активности (и точек маршрута, если облако ещё не подтвердило)
        val status = DirectP2pSocketEngine.status.value
        val hasP2p = status.isLanSocketConnected || status.isGlobalTcpSocketConnected
        if (hasP2p && (unsyncedLogs.isNotEmpty() || (!cloudLocsUploaded && resolvedLocs.isNotEmpty()))) {
          val logsArr = JSONArray()
          for (l in unsyncedLogs) {
            logsArr.put(JSONObject().apply {
              put("deviceType", l.deviceType)
              put("packageName", l.packageName)
              put("appName", l.appName)
              put("windowTitle", l.windowTitle)
              put("durationSeconds", l.durationSeconds)
              put("hourOfDay", l.hourOfDay)
              put("dateIso", l.dateIso)
              put("timestamp", l.timestamp)
            })
          }

          val locsArr = JSONArray()
          if (!cloudLocsUploaded) {
            for (p in resolvedLocs) {
              if (p.latitude == 0.0 && p.longitude == 0.0) continue
              locsArr.put(JSONObject().apply {
                put("lat", p.latitude)
                put("lng", p.longitude)
                put("address", p.address)
                put("speed", p.speedKmh.toDouble())
                put("acc", p.accuracyMeters.toDouble())
                put("ts", p.timestamp)
              })
            }
          }

          val packet = JSONObject().apply {
            put("type", "OFFLINE_HISTORY_BUNDLE")
            put("childId", childId)
            put("activityLogs", logsArr)
            put("locationPoints", locsArr)
            put("screenshots", JSONArray())
            put("ts", System.currentTimeMillis())
          }

          val sent = DirectP2pSocketEngine.publishTcpSocketPacket(
            "${DirectP2pSocketEngine.TOPIC_DATA}/$childId",
            packet,
            retain = false
          )
          if (sent && unsyncedLogs.isNotEmpty()) {
            dao.markActivityLogsSynced(unsyncedLogs.map { it.id })
          }
        }

        refreshPendingCounts(appCtx, childId)
        if (cloudLocsUploaded) {
          _syncStats.value = _syncStats.value.copy(
            lastSyncTimestampMs = System.currentTimeMillis(),
            statusMessage = "Маршрут (${resolvedLocs.size} точек) выгружен в Firebase для всех родителей"
          )
        }
      } catch (_: Exception) {
      } finally {
        flushInFlight.set(false)
      }
    }
  }

  /**
   * Вызывается на устройстве родителя при получении пакета `OFFLINE_HISTORY_BUNDLE` от телефона ребёнка
   * или оффлайн-истории от ПК (`hosts_blocker.py`).
   */
  fun ingestOfflineBundleOnParent(context: Context, msg: JSONObject) {
    scope.launch {
      try {
        val dao = KidsGuardDatabase.getDatabase(context).kidsGuardDao()
        val cfg = dao.getFamilyConfigOnce()
        if (cfg?.selectedRole == "CHILD") return@launch

        val activeChildren = dao.getAllChildrenOnce()
        if (activeChildren.isEmpty()) return@launch

        val rawCid = msg.optLong("childId", 0L)
        val targetChildId = if (activeChildren.any { it.id == rawCid }) {
          rawCid
        } else {
          cfg?.currentActiveChildId?.takeIf { it > 0L } ?: activeChildren.first().id
        }

        var addedLogs = 0
        val logsArr = msg.optJSONArray("activityLogs")
        if (logsArr != null && logsArr.length() > 0) {
          val toInsert = mutableListOf<OfflineActivityLogEntity>()
          val seenBatchKeys = mutableSetOf<String>()
          for (i in 0 until logsArr.length()) {
            val obj = logsArr.optJSONObject(i) ?: continue
            val ts = obj.optLong("timestamp", System.currentTimeMillis())
            val pkg = obj.optString("packageName", "app").trim()
            val appName = obj.optString("appName", "Приложение").trim()
            val winTitle = obj.optString("windowTitle", "").trim()
            val durSec = obj.optInt("durationSeconds", 60)
            val devType = obj.optString("deviceType", "PHONE")
            val isWeb = pkg.startsWith("web:", ignoreCase = true)

            if (isWeb && devType == "PHONE") {
              if (com.example.service.KidsGuardDnsFilterVpnService.isLegacyDnsOnlyActivityLog(pkg, winTitle)) {
                continue
              }
            } else if (!isWeb && devType == "PHONE") {
              if (durSec <= 5) continue
              if (com.example.util.DeviceUsageTracker.isSystemShellOrNoiseEntry(pkg, appName) ||
                  com.example.util.DeviceUsageTracker.isSystemShellOrNoiseEntry(pkg, winTitle)) {
                continue
              }
            }

            val batchKey = "${targetChildId}_${pkg.lowercase()}_${ts / 2000L}"
            if (!seenBatchKeys.add(batchKey)) continue
            if (dao.existsActivityLogNearTimestamp(targetChildId, pkg, ts - 2000L, ts + 2000L) > 0) {
              continue
            }

            val cleanWinTitle = when {
              isWeb -> winTitle
              winTitle.contains("значок приложения", ignoreCase = true) || winTitle.contains("app icon", ignoreCase = true) -> ""
              devType == "PHONE" -> ""
              else -> winTitle
            }

            toInsert.add(
              OfflineActivityLogEntity(
                childId = targetChildId,
                deviceType = devType,
                packageName = pkg,
                appName = appName,
                windowTitle = cleanWinTitle,
                durationSeconds = durSec,
                hourOfDay = obj.optInt("hourOfDay", currentHourOfDay(ts)).coerceIn(0, 23),
                dateIso = obj.optString("dateIso", currentDateIso(ts)),
                timestamp = ts,
                isSyncedToParent = true
              )
            )
          }
          if (toInsert.isNotEmpty()) {
            dao.insertOfflineActivityLogs(toInsert)
            addedLogs = toInsert.size
          }
        }

        var addedLocs = 0
        val locsArr = msg.optJSONArray("locationPoints")
        if (locsArr != null && locsArr.length() > 0) {
          val toInsertLocs = mutableListOf<OfflineLocationPointEntity>()
          val crumbs = mutableListOf<LocationBreadcrumb>()
          for (i in 0 until locsArr.length()) {
            val obj = locsArr.optJSONObject(i) ?: continue
            val lat = obj.optDouble("lat", 0.0)
            val lng = obj.optDouble("lng", 0.0)
            if (lat == 0.0 && lng == 0.0) continue
            val addr = obj.optString("address", "Точка маршрута GPS")
            val speed = obj.optDouble("speed", 0.0).toFloat()
            val acc = obj.optDouble("acc", 10.0).toFloat()
            val ts = obj.optLong("ts", System.currentTimeMillis())
            toInsertLocs.add(
              OfflineLocationPointEntity(
                childId = targetChildId,
                latitude = lat,
                longitude = lng,
                address = addr,
                speedKmh = speed,
                accuracyMeters = acc,
                timestamp = ts,
                isSyncedToParent = true
              )
            )
            crumbs.add(
              LocationBreadcrumb(
                latitude = lat,
                longitude = lng,
                timestamp = ts,
                title = addr.substringBefore(","),
                speedKmh = speed
              )
            )
          }
          if (toInsertLocs.isNotEmpty()) {
            dao.insertOfflineLocationPoints(toInsertLocs)
            addedLocs = toInsertLocs.size
            val newest = toInsertLocs.maxByOrNull { it.timestamp }
            if (newest != null) {
              dao.updateChildLocation(
                targetChildId,
                newest.latitude,
                newest.longitude,
                newest.address,
                newest.timestamp
              )
            }
            RealtimeCloudRelay.mergeOfflineBreadcrumbs(targetChildId, crumbs)
          }
        }

        // Пункт 6: Никогда не подгружаем старые оффлайн-скриншоты из OFFLINE_HISTORY_BUNDLE в ScreenShotManager,
        // чтобы родитель всегда видел только реальный живой экран онлайн, а не вчерашний снимок (22:36)!
        try {
          dao.deleteOfflineScreenshotsForChild(targetChildId)
          dao.purgeSystemGarbageFromActivityLogs()
          dao.cleanAppIconNoiseInActivityLogs()
          dao.deduplicateOfflineActivityLogs()
          dao.trimOfflineActivityLogs(targetChildId)
          dao.trimOfflineLocationPoints(targetChildId)
        } catch (_: Exception) {}

        val prev = _syncStats.value
        _syncStats.value = prev.copy(
          totalSyncedLogsOnParent = prev.totalSyncedLogsOnParent + addedLogs,
          totalSyncedLocationsOnParent = prev.totalSyncedLocationsOnParent + addedLocs,
          lastSyncTimestampMs = System.currentTimeMillis(),
          statusMessage = "Получен оффлайн-архив: +$addedLogs событ., +$addedLocs GPS"
        )
      } catch (_: Exception) {}
    }
  }

  /**
   * Запрашивает у телефона ребёнка и у ПК немедленную выгрузку накопленной оффлайн-истории.
   */
  fun requestImmediateOfflineSyncFromChild(childId: Long) {
    if (childId > 0L) {
      val cmdJson = JSONObject().apply {
        put("type", "CMD")
        put("childId", childId)
        put("command", "REQUEST_OFFLINE_SYNC")
        put("payload", "ALL")
        put("timestamp", System.currentTimeMillis())
      }
      DirectP2pSocketEngine.publishTcpSocketPacket(
        "${DirectP2pSocketEngine.TOPIC_CMD}/$childId",
        cmdJson,
        retain = false
      )
    }
    com.example.data.pc.PcBlockerClient.requestSync()
    com.example.data.pc.PcBlockerClient.requestPcScreenshot()
    _syncStats.value = _syncStats.value.copy(
      statusMessage = "Отправлен запрос синхронизации оффлайн-истории (Телефон + ПК)..."
    )
  }
}
