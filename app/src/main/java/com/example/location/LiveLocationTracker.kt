package com.example.location

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import com.example.data.model.GeofenceZoneEntity
import com.example.data.model.LocationBreadcrumb
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import kotlin.coroutines.resume
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class LocationState(
  val latitude: Double = 0.0,
  val longitude: Double = 0.0,
  val accuracyMeters: Float = 0f,
  val speedKmh: Float = 0f,
  val currentAddress: String = "Определение точного адреса GPS...",
  val isGpsActive: Boolean = false,
  val hasGpsFix: Boolean = false,
  val activeGeofenceName: String? = null,
  val breadcrumbs: List<LocationBreadcrumb> = emptyList(),
  val batteryLevel: Int = 100,
  val isMoving: Boolean = false
)

class LiveLocationTracker(
  private val context: Context,
  private val onGeofenceEvent: (type: String, zoneName: String) -> Unit = { _, _ -> }
) {
  enum class MotionPhase {
    STATIONARY,
    MOVING
  }

  enum class TimelineEntryKind {
    STAY,
    MOVE
  }

  data class MovementTimelineEntry(
    val kind: TimelineEntryKind,
    val latitude: Double,
    val longitude: Double,
    val startTimestampMs: Long,
    val endTimestampMs: Long,
    val title: String,
    val maxSpeedKmh: Float,
    val pointCount: Int,
    val representativeBreadcrumb: LocationBreadcrumb
  ) {
    val durationMinutes: Long
      get() = ((endTimestampMs - startTimestampMs).coerceAtLeast(0L) / 60_000L)

    fun formatDurationRu(): String {
      val mins = durationMinutes
      return when {
        mins < 1L -> "< 1 мин"
        mins < 60L -> "$mins мин"
        else -> {
          val h = mins / 60L
          val m = mins % 60L
          if (m == 0L) "$h ч" else "$h ч $m мин"
        }
      }
    }
  }

  data class AdaptiveLocationDecision(
    val shouldPublish: Boolean,
    val shouldRecordHistory: Boolean,
    val nextPhase: MotionPhase,
    val movedMeters: Double,
    val reason: String
  )

  companion object {
    const val DEFAULT_BAKU_LAT = 0.0
    const val DEFAULT_BAKU_LNG = 0.0
    const val DEFAULT_BAKU_ADDRESS = "Ожидание точного GPS-сигнала с телефона ребёнка..."

    @Volatile
    var isGpsTrackingAllowed: Boolean = false

    @Volatile
    var isNetworkLocationAllowed: Boolean = true

    private val activeInstances = java.util.Collections.synchronizedSet(java.util.LinkedHashSet<LiveLocationTracker>())

    /**
     * Hardware GPS Toggle Enforcer:
     * Immediately stops or starts FusedLocationProviderClient and LocationManager across all active tracker instances
     * to save battery when the Parent toggles GPS off.
     */
    @JvmName("applyHardwareGpsTrackingAllowed")
    fun setGpsTrackingAllowed(allowed: Boolean) {
      isGpsTrackingAllowed = allowed
      val snapshot = synchronized(activeInstances) { activeInstances.toList() }
      for (tracker in snapshot) {
        if (allowed) {
          tracker.startRealLocationUpdates()
        } else {
          tracker.stopLocationUpdates()
        }
      }
    }

    @JvmName("applyNetworkLocationAllowed")
    fun setNetworkLocationAllowed(allowed: Boolean) {
      isNetworkLocationAllowed = allowed
    }

    @Volatile
    private var cachedGeoLat: Double = 0.0
    @Volatile
    private var cachedGeoLng: Double = 0.0
    @Volatile
    private var cachedGeoAddress: String = ""

    private val geocodeHttpClient: OkHttpClient by lazy {
      com.example.data.cloud.DirectP2pSocketEngine.newSharedOkHttpBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()
    }

    fun isEmulator(): Boolean {
      val fp = (Build.FINGERPRINT ?: "").lowercase()
      val model = (Build.MODEL ?: "").lowercase()
      val hw = (Build.HARDWARE ?: "").lowercase()
      val prod = (Build.PRODUCT ?: "").lowercase()
      val brand = (Build.BRAND ?: "").lowercase()
      val device = (Build.DEVICE ?: "").lowercase()
      return fp.startsWith("generic") ||
        fp.contains("emulator") ||
        fp.contains("sdk_gphone") ||
        model.contains("google_sdk") ||
        model.contains("emulator") ||
        model.contains("android sdk") ||
        model.contains("sdk_gphone") ||
        hw.contains("goldfish") ||
        hw.contains("ranchu") ||
        prod.contains("sdk_gphone") ||
        prod.contains("emulator") ||
        prod.contains("simulator") ||
        (brand.startsWith("generic") && device.startsWith("generic"))
    }

    fun isEmulatorSyntheticUsLocation(lat: Double, lng: Double): Boolean {
      if (lat == 0.0 && lng == 0.0) return true
      // Reject Android Emulator default Mountain View / Googleplex coordinates (37.422, -122.084)
      if (lat in 37.35..37.50 && lng in -122.20..-121.95) return true
      // On actual emulators also reject any synthetic US coordinates
      if (isEmulator() && lng < -10.0) return true
      // Also reject the legacy hardcoded 4-decimal demo seed (40.4093, 49.8671)
      if (kotlin.math.abs(lat - 40.4093) < 0.00015 && kotlin.math.abs(lng - 49.8671) < 0.00015) return true
      return false
    }

    fun isStaleOrDemoAddress(address: String): Boolean {
      if (address.isBlank()) return true
      return address.contains("Mountain View", ignoreCase = true) ||
        address.contains("California", ignoreCase = true) ||
        address.contains("United States", ignoreCase = true) ||
        address.contains("USA", ignoreCase = true) ||
        address.contains("США", ignoreCase = true)
    }

    @Volatile
    private var latestHardwareFix: Location? = null

    @Volatile
    var lastKnownHighAccuracyLocation: Location? = null

    @Volatile
    var lastFixProvider: String = ""

    @Volatile
    var lastFixAccuracyMeters: Float = 0f

    @Volatile
    var lastFixReceivedAtMs: Long = 0L

    @Volatile
    var lastFixAttemptError: String = ""

    @Volatile
    var lastGpsDiagCode: String = ""

    @Volatile
    var lastGpsDiagLabel: String = ""

    data class GpsDiagClassification(
      val code: String,
      val label: String
    )

    /**
     * Классифицирует живое состояние GPS и геолокации по мобильной сети/вышкам на телефоне ребёнка.
     */
    fun classifyGpsDiagStatus(
      gpsEnabledByParent: Boolean,
      hasFineOrCoarsePermission: Boolean,
      hasBackgroundPermission: Boolean,
      isSystemLocationEnabled: Boolean,
      isBatteryUnrestricted: Boolean,
      isNetworkAllowed: Boolean,
      lastFixAgeSec: Int,
      provider: String,
      accuracyMeters: Int,
      lastAttemptTimedOut: Boolean,
      pendingSystemLocationToggle: Boolean? = null,
      networkEnabledByParent: Boolean = isNetworkLocationAllowed
    ): GpsDiagClassification {
      if (!gpsEnabledByParent && !networkEnabledByParent) {
        return GpsDiagClassification("GPS_DISABLED_BY_PARENT", "Геолокация выключена родителем (GPS и Сеть)")
      }
      if (!hasFineOrCoarsePermission) {
        return GpsDiagClassification("NO_PERMISSION", "Нет разрешения геолокации у ребёнка")
      }
      val modePrefix = when {
        gpsEnabledByParent && networkEnabledByParent -> "GPS + Сеть OK"
        gpsEnabledByParent -> "GPS OK"
        else -> "Сеть/Вышки OK"
      }
      val provLabel = when (provider.lowercase()) {
        "gps" -> "Спутники GPS"
        "cell" -> "Сотовая вышка"
        "network" -> "Мобильная сеть / Wi-Fi"
        "fused" -> if (gpsEnabledByParent) "GPS / Мобильная сеть" else "Мобильная сеть / Wi-Fi"
        "passive" -> "Мобильная сеть (кэш)"
        else -> if (provider.isNotBlank()) provider else if (gpsEnabledByParent) "GPS" else "Сеть/Вышки"
      }
      val accText = if (accuracyMeters > 0) "±${accuracyMeters}м" else ""

      // Если спутники GPS выключены, но включён режим «По сети и вышкам» — показываем честный сетевой статус!
      if (!gpsEnabledByParent && networkEnabledByParent) {
        if (!isNetworkAllowed) {
          return GpsDiagClassification("WIFI_ONLY_WAITING", "Сеть/Вышки: запись в офлайн-буфер (ждёт Wi-Fi)")
        }
        if (lastFixAgeSec in 0..900) {
          val ageText = if (lastFixAgeSec < 60) "${lastFixAgeSec}с назад" else "${lastFixAgeSec / 60}м назад"
          return GpsDiagClassification(
            code = "OK",
            label = listOf(modePrefix, provLabel, accText, ageText).filter { it.isNotBlank() }.joinToString(" • ")
          )
        }
        return if (!isSystemLocationEnabled) {
          GpsDiagClassification("OK", "Режим «По сети/вышкам» активен (сотовые вышки оператора)")
        } else {
          GpsDiagClassification("OK", "Режим «По сети/вышкам» активен • сбор каждые 5 мин")
        }
      }

      if (!isSystemLocationEnabled) {
        if (pendingSystemLocationToggle == true) {
          return GpsDiagClassification("PENDING_UNLOCK_LOCATION", "Location ВЫКЛ • авто-включение при разблокировке")
        }
        return GpsDiagClassification(
          "SYSTEM_LOCATION_OFF",
          if (networkEnabledByParent) "GPS-спутники выкл в шторке • резерв по вышкам" else "Геолокация выключена в шторке ребёнка"
        )
      }
      if (!isNetworkAllowed) {
        return GpsDiagClassification("WIFI_ONLY_WAITING", "Только Wi-Fi: запись маршрута локально до Wi-Fi")
      }
      if (!hasBackgroundPermission) {
        return GpsDiagClassification("NO_BG_PERMISSION", "Нужно разрешение GPS «Разрешить всегда»")
      }
      if (lastFixAgeSec in 0..600) {
        val batteryWarn = if (!isBatteryUnrestricted) " • Xiaomi фон ограничен" else ""
        val ageText = if (lastFixAgeSec < 60) "${lastFixAgeSec}с назад" else "${lastFixAgeSec / 60}м назад"
        return GpsDiagClassification(
          code = if (!isBatteryUnrestricted) "BATTERY_RESTRICTED" else "OK",
          label = listOf(modePrefix, provLabel, accText, ageText).filter { it.isNotBlank() }.joinToString(" • ") + batteryWarn
        )
      }
      if (!isBatteryUnrestricted) {
        return GpsDiagClassification("BATTERY_RESTRICTED", "Xiaomi режет фон — выберите «Нет ограничений»")
      }
      if (lastAttemptTimedOut) {
        return GpsDiagClassification("FIX_TIMEOUT", if (networkEnabledByParent) "Слабый GPS в помещении • переход на сеть/вышки" else "Таймаут GPS (слабый сигнал в помещении)")
      }
      return GpsDiagClassification("WAITING_FIX", "Ожидание свежей точки GPS/сети...")
    }

    /**
     * Выбирает лучшую точку среди нескольких провайдеров (Fused, Network/Wi-Fi, GPS),
     * отдавая строгий приоритет свежим фиксам (<= 90 с) над устаревшим кэшем.
     */
    fun selectFreshestCandidateLocation(
      candidates: List<Location>,
      nowMs: Long = System.currentTimeMillis()
    ): Location? {
      val valid = candidates.filter {
        !isEmulatorSyntheticUsLocation(it.latitude, it.longitude) &&
          it.latitude != 0.0 && it.longitude != 0.0
      }
      if (valid.isEmpty()) return null
      val fresh = valid.filter { loc ->
        val ageMs = (nowMs - loc.time).coerceAtLeast(0L)
        loc.time > 0L && ageMs <= 90_000L
      }
      val pool = fresh.ifEmpty { valid }
      return pool.minByOrNull { loc ->
        val ageSec = if (loc.time > 0L) ((nowMs - loc.time).coerceAtLeast(0L) / 1000.0) else 600.0
        val acc = if (loc.accuracy > 0f) loc.accuracy.toDouble() else 150.0
        // Свежесть важнее старой «идеальной» точности из дома
        acc + (ageSec * 4.0)
      }
    }

    /**
     * Запрашивает живую точку напрямую через системный LocationManager (NETWORK_PROVIDER для Wi-Fi
     * внутри помещений + GPS_PROVIDER для спутников), когда Google Play Fused задерживается на Xiaomi.
     */
    @SuppressLint("MissingPermission")
    suspend fun requestNativeLocationManagerFix(context: Context, timeoutMs: Long = 8_000L): Location? {
      if (isEmulator()) return null
      if (!com.example.util.DeviceSecurityPermissionHelper.hasLocationPermission(context)) return null
      val lm = context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
      val enabledProviders = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER).filter { prov ->
        try { lm.isProviderEnabled(prov) } catch (_: Exception) { false }
      }
      if (enabledProviders.isEmpty()) return null

      return withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine<Location?> { cont ->
          val activeListeners = mutableListOf<LocationListener>()
          val cancellationSignals = mutableListOf<android.os.CancellationSignal>()
          var completed = false

          fun completeWith(loc: Location?) {
            synchronized(activeListeners) {
              if (completed) return
              if (loc != null && !isEmulatorSyntheticUsLocation(loc.latitude, loc.longitude) &&
                  loc.latitude != 0.0 && loc.longitude != 0.0) {
                completed = true
                for (l in activeListeners) {
                  try { lm.removeUpdates(l) } catch (_: Exception) {}
                }
                for (cs in cancellationSignals) {
                  try { cs.cancel() } catch (_: Exception) {}
                }
                if (cont.isActive) cont.resume(loc)
              }
            }
          }

          cont.invokeOnCancellation {
            synchronized(activeListeners) {
              completed = true
              for (l in activeListeners) {
                try { lm.removeUpdates(l) } catch (_: Exception) {}
              }
              for (cs in cancellationSignals) {
                try { cs.cancel() } catch (_: Exception) {}
              }
            }
          }

          for (provider in enabledProviders) {
            try {
              if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val cs = android.os.CancellationSignal()
                val alreadyDone = synchronized(activeListeners) {
                  if (completed) true else {
                    cancellationSignals.add(cs)
                    false
                  }
                }
                if (alreadyDone) break
                lm.getCurrentLocation(provider, cs, context.applicationContext.mainExecutor) { loc ->
                  if (loc != null) completeWith(loc)
                }
              } else {
                val listener = object : LocationListener {
                  override fun onLocationChanged(location: Location) {
                    completeWith(location)
                  }
                  override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
                  override fun onProviderEnabled(p: String) {}
                  override fun onProviderDisabled(p: String) {}
                }
                val alreadyDone = synchronized(activeListeners) {
                  if (completed) true else {
                    activeListeners.add(listener)
                    false
                  }
                }
                if (alreadyDone) break
                @Suppress("DEPRECATION")
                lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
              }
            } catch (_: Exception) {}
          }
        }
      }
    }

    /**
     * Параллельно запрашивает свежую точку через Google FusedLocationProviderClient И системный
     * LocationManager (Wi-Fi/Network + GPS), чтобы на Xiaomi внутри помещений гарантированно
     * получать актуальные координаты вместо устаревшего кэша lastLocation.
     */
    @SuppressLint("MissingPermission")
    suspend fun awaitHighAccuracyLocation(context: Context, timeoutMs: Long = 10_000L): Location? {
      if (isEmulator()) return null
      val hasPerm = com.example.util.DeviceSecurityPermissionHelper.hasLocationPermission(context)
      if (!hasPerm) {
        lastFixAttemptError = "NO_PERMISSION"
        return getBestImmediateLocation(context)
      }

      val candidates = java.util.Collections.synchronizedList(mutableListOf<Location>())
      val effectiveTimeout = timeoutMs.coerceIn(3_000L, 14_000L)

      kotlinx.coroutines.coroutineScope {
        val fusedJob = launch(Dispatchers.IO) {
          val fused = try {
            LocationServices.getFusedLocationProviderClient(context.applicationContext)
          } catch (_: Exception) { null } ?: return@launch
          val freshFix = withTimeoutOrNull(effectiveTimeout) {
            suspendCancellableCoroutine<Location?> { cont ->
              val cts = CancellationTokenSource()
              cont.invokeOnCancellation { cts.cancel() }
              try {
                val req = CurrentLocationRequest.Builder()
                  .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
                  .setMaxUpdateAgeMillis(15_000L)
                  .setDurationMillis(effectiveTimeout)
                  .build()
                fused.getCurrentLocation(req, cts.token)
                  .addOnSuccessListener { loc ->
                    if (cont.isActive) {
                      if (loc != null && !isEmulatorSyntheticUsLocation(loc.latitude, loc.longitude) &&
                          loc.latitude != 0.0 && loc.longitude != 0.0) {
                        cont.resume(loc)
                      } else {
                        cont.resume(null)
                      }
                    }
                  }
                  .addOnFailureListener {
                    if (cont.isActive) cont.resume(null)
                  }
              } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
              }
            }
          }
          if (freshFix != null) {
            candidates.add(freshFix)
          }
        }

        // Параллельный запрос по вышкам сотовой связи / Wi-Fi (BALANCED), когда спутники GPS
        // недоступны в помещении или в метро — отвечает за 1–3 секунды.
        val balancedNetworkJob = launch(Dispatchers.IO) {
          val fused = try {
            LocationServices.getFusedLocationProviderClient(context.applicationContext)
          } catch (_: Exception) { null } ?: return@launch
          val netFix = withTimeoutOrNull(effectiveTimeout) {
            suspendCancellableCoroutine<Location?> { cont ->
              val cts = CancellationTokenSource()
              cont.invokeOnCancellation { cts.cancel() }
              try {
                val req = CurrentLocationRequest.Builder()
                  .setPriority(Priority.PRIORITY_BALANCED_POWER_ACCURACY)
                  .setMaxUpdateAgeMillis(60_000L)
                  .setDurationMillis(effectiveTimeout)
                  .build()
                fused.getCurrentLocation(req, cts.token)
                  .addOnSuccessListener { loc ->
                    if (cont.isActive) {
                      if (loc != null && !isEmulatorSyntheticUsLocation(loc.latitude, loc.longitude) &&
                          loc.latitude != 0.0 && loc.longitude != 0.0) {
                        if (loc.provider.isNullOrBlank()) loc.provider = "network"
                        cont.resume(loc)
                      } else {
                        cont.resume(null)
                      }
                    }
                  }
                  .addOnFailureListener {
                    if (cont.isActive) cont.resume(null)
                  }
              } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
              }
            }
          }
          if (netFix != null) {
            candidates.add(netFix)
          }
        }

        val nativeJob = launch(Dispatchers.IO) {
          val nativeFix = requestNativeLocationManagerFix(context, effectiveTimeout)
          if (nativeFix != null) {
            candidates.add(nativeFix)
          }
        }

        // Ждём все провайдеры с общим ограничением, но если первый дал точный фикс (<=45 м),
        // даём остальным не более 0.9 с, чтобы родитель не ждал лишние секунды.
        val deadline = System.currentTimeMillis() + effectiveTimeout
        while ((fusedJob.isActive || balancedNetworkJob.isActive || nativeJob.isActive) && System.currentTimeMillis() < deadline) {
          val snap = synchronized(candidates) { candidates.toList() }
          if (snap.any { it.accuracy in 0.1f..45f }) {
            kotlinx.coroutines.delay(900L)
            break
          }
          if (snap.isNotEmpty() && System.currentTimeMillis() > deadline - (effectiveTimeout / 2L)) {
            break
          }
          kotlinx.coroutines.delay(250L)
        }
        fusedJob.cancel()
        balancedNetworkJob.cancel()
        nativeJob.cancel()
      }

      val bestLive = selectFreshestCandidateLocation(synchronized(candidates) { candidates.toList() })
      if (bestLive != null) {
        latestHardwareFix = bestLive
        lastFixProvider = bestLive.provider ?: "fused"
        lastFixAccuracyMeters = bestLive.accuracy
        lastFixReceivedAtMs = System.currentTimeMillis()
        lastFixAttemptError = ""
        if (bestLive.accuracy in 0.1f..80f) {
          lastKnownHighAccuracyLocation = bestLive
        }
        return bestLive
      }

      lastFixAttemptError = "FIX_TIMEOUT"
      return getBestImmediateLocation(context)
    }

    fun classifyLocationSource(provider: String?): String {
      return when (provider?.trim()?.lowercase().orEmpty()) {
        "gps" -> "GPS"
        "cell" -> "CELL"
        "network" -> "NETWORK"
        "passive" -> "PASSIVE"
        "fused" -> "FUSED"
        else -> "NETWORK"
      }
    }

    /**
     * Считывает идентификатор текущей сотовой вышки мобильного оператора (MCC-MNC-LAC-CID / PCI)
     * для обнаружения перемещения ребёнка в другой район даже при выключенном GPS и без интернета.
     */
    @SuppressLint("MissingPermission")
    fun readServingCellSignature(context: Context): String {
      if (isEmulator()) return ""
      if (!com.example.util.DeviceSecurityPermissionHelper.hasLocationPermission(context)) return ""
      return try {
        val tm = context.applicationContext.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
          ?: return ""
        val cells = tm.allCellInfo ?: return ""
        val reg = cells.firstOrNull { it.isRegistered } ?: cells.firstOrNull() ?: return ""
        when (reg) {
          is android.telephony.CellInfoLte -> {
            val id = reg.cellIdentity
            val mcc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) id.mccString.orEmpty() else @Suppress("DEPRECATION") id.mcc.toString()
            val mnc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) id.mncString.orEmpty() else @Suppress("DEPRECATION") id.mnc.toString()
            "LTE:$mcc-$mnc-${id.tac}-${id.ci}"
          }
          is android.telephony.CellInfoGsm -> {
            val id = reg.cellIdentity
            val mcc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) id.mccString.orEmpty() else @Suppress("DEPRECATION") id.mcc.toString()
            val mnc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) id.mncString.orEmpty() else @Suppress("DEPRECATION") id.mnc.toString()
            "GSM:$mcc-$mnc-${id.lac}-${id.cid}"
          }
          is android.telephony.CellInfoWcdma -> {
            val id = reg.cellIdentity
            val mcc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) id.mccString.orEmpty() else @Suppress("DEPRECATION") id.mcc.toString()
            val mnc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) id.mncString.orEmpty() else @Suppress("DEPRECATION") id.mnc.toString()
            "WCDMA:$mcc-$mnc-${id.lac}-${id.cid}"
          }
          else -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && reg is android.telephony.CellInfoNr) {
              val id = reg.cellIdentity as? android.telephony.CellIdentityNr
              "NR:${id?.mccString ?: ""}-${id?.mncString ?: ""}-${id?.tac}-${id?.nci}"
            } else {
              reg.javaClass.simpleName
            }
          }
        }
      } catch (_: Exception) {
        ""
      }
    }

    /**
     * Pro 16: Низкоэнергетический сбор координат для трекинга маршрута БЕЗ включения спутников GPS.
     * Работает через сотовые вышки мобильного оператора и Wi-Fi (NETWORK_PROVIDER + Fused LOW_POWER/BALANCED + PASSIVE),
     * сохраняет точки локально в оффлайне и расходует минимальный заряд батареи.
     */
    @SuppressLint("MissingPermission")
    suspend fun awaitLowPowerNetworkOrCellLocation(context: Context, timeoutMs: Long = 7_000L): Location? {
      if (isEmulator()) return null
      if (!com.example.util.DeviceSecurityPermissionHelper.hasLocationPermission(context)) return null
      val appCtx = context.applicationContext
      val candidates = java.util.Collections.synchronizedList(mutableListOf<Location>())
      val effectiveTimeout = timeoutMs.coerceIn(2_500L, 10_000L)

      kotlinx.coroutines.coroutineScope {
        val fusedNetJob = launch(Dispatchers.IO) {
          val fused = try {
            LocationServices.getFusedLocationProviderClient(appCtx)
          } catch (_: Exception) { null } ?: return@launch
          val fix = withTimeoutOrNull(effectiveTimeout) {
            suspendCancellableCoroutine<Location?> { cont ->
              val cts = CancellationTokenSource()
              cont.invokeOnCancellation { cts.cancel() }
              try {
                val req = CurrentLocationRequest.Builder()
                  .setPriority(Priority.PRIORITY_LOW_POWER)
                  .setMaxUpdateAgeMillis(120_000L)
                  .setDurationMillis(effectiveTimeout)
                  .build()
                fused.getCurrentLocation(req, cts.token)
                  .addOnSuccessListener { loc ->
                    if (cont.isActive) {
                      if (loc != null && !isEmulatorSyntheticUsLocation(loc.latitude, loc.longitude) &&
                          loc.latitude != 0.0 && loc.longitude != 0.0) {
                        if (loc.provider.isNullOrBlank() || loc.provider.equals("fused", ignoreCase = true)) {
                          loc.provider = "cell"
                        }
                        cont.resume(loc)
                      } else {
                        cont.resume(null)
                      }
                    }
                  }
                  .addOnFailureListener {
                    if (cont.isActive) cont.resume(null)
                  }
              } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
              }
            }
          }
          if (fix != null) candidates.add(fix)
        }

        val nativeNetJob = launch(Dispatchers.IO) {
          val lm = appCtx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return@launch
          val hasNetProv = try { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { false }
          if (!hasNetProv) return@launch
          val netFix = withTimeoutOrNull(effectiveTimeout) {
            suspendCancellableCoroutine<Location?> { cont ->
              var done = false
              val cs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) android.os.CancellationSignal() else null
              cont.invokeOnCancellation {
                done = true
                try { cs?.cancel() } catch (_: Exception) {}
              }
              try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && cs != null) {
                  lm.getCurrentLocation(LocationManager.NETWORK_PROVIDER, cs, appCtx.mainExecutor) { loc ->
                    if (!done && cont.isActive) {
                      done = true
                      if (loc != null && !isEmulatorSyntheticUsLocation(loc.latitude, loc.longitude) &&
                          loc.latitude != 0.0 && loc.longitude != 0.0) {
                        cont.resume(loc)
                      } else {
                        cont.resume(null)
                      }
                    }
                  }
                } else {
                  val lastNet = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                  if (cont.isActive) cont.resume(lastNet)
                }
              } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
              }
            }
          }
          if (netFix != null) candidates.add(netFix)
        }

        val deadline = System.currentTimeMillis() + effectiveTimeout
        while ((fusedNetJob.isActive || nativeNetJob.isActive) && System.currentTimeMillis() < deadline) {
          val snap = synchronized(candidates) { candidates.toList() }
          if (snap.isNotEmpty()) {
            kotlinx.coroutines.delay(500L)
            break
          }
          kotlinx.coroutines.delay(250L)
        }
        fusedNetJob.cancel()
        nativeNetJob.cancel()
      }

      val best = selectFreshestCandidateLocation(synchronized(candidates) { candidates.toList() })
      if (best != null) {
        if (best.provider.isNullOrBlank()) best.provider = "network"
        return best
      }
      // Резерв 1 — свежий сетевой/пассивный кэш ОС (не старше 15 мин)
      val lm = appCtx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
      val passiveCandidates = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER).mapNotNull { prov ->
        try { lm?.getLastKnownLocation(prov) } catch (_: Exception) { null }
      }.filter { loc ->
        !isEmulatorSyntheticUsLocation(loc.latitude, loc.longitude) &&
          loc.latitude != 0.0 && loc.longitude != 0.0 &&
          (System.currentTimeMillis() - loc.time) in 0L..(15L * 60_000L)
      }
      selectFreshestCandidateLocation(passiveCandidates)?.let { return it }

      // Резерв 2 — прямое определение координат по текущей сотовой вышке мобильного оператора (MCC/MNC/LAC/CID),
      // работает ДАЖЕ если спутники GPS и системная геолокация отключены!
      if (com.example.data.cloud.DirectP2pSocketEngine.isChildNetworkAllowedNow()) {
        val cellSig = readServingCellSignature(appCtx)
        if (cellSig.isNotBlank()) {
          resolveCellSignatureToLocationOnline(cellSig)?.let { return it }
        }
      }
      return null
    }

    /**
     * Pro 17: Преобразует сохранённый идентификатор сотовой вышки (`LTE:mcc-mnc-tac-ci` / `GSM:...` / `WCDMA:...`)
     * в реальные координаты (lat/lng) при наличии интернета (Wi-Fi или мобильной сети).
     * Используется как для живого фолбэка без GPS, так и для расшифровки оффлайн-вышек при возврате сети.
     */
    fun resolveCellSignatureToLocationOnline(cellSignature: String): Location? {
      val trimmed = cellSignature.trim()
      if (trimmed.isBlank() || !trimmed.contains(":")) return null
      val body = trimmed.substringAfter(":")
      val parts = body.split("-")
      if (parts.size < 4) return null
      val mcc = parts[0].toIntOrNull()?.takeIf { it in 100..999 } ?: return null
      val mnc = parts[1].toIntOrNull()?.takeIf { it in 0..999 } ?: return null
      val lac = parts[2].toIntOrNull()?.takeIf { it > 0 && it != Int.MAX_VALUE } ?: return null
      val cid = parts[3].toLongOrNull()?.takeIf { it > 0L && it != Long.MAX_VALUE && it != Int.MAX_VALUE.toLong() } ?: return null
      val urls = listOf(
        "https://api.mylnikov.org/geolocation/cell?v=1.1&data=open&mcc=$mcc&mnc=$mnc&lac=$lac&cellid=$cid",
        "https://api.mylnikov.org/geolocation/cell?v=1.1&mcc=$mcc&mnc=$mnc&lac=$lac&cellid=$cid"
      )
      for (url in urls) {
        try {
          val req = Request.Builder()
            .url(url)
            .header("User-Agent", "KidsGuardAndroid/3.3.37")
            .build()
          geocodeHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use
            val raw = resp.body?.string().orEmpty()
            if (raw.isBlank()) return@use
            val root = JSONObject(raw)
            if (root.optInt("result", 0) != 200) return@use
            val dataObj = root.optJSONObject("data") ?: return@use
            val lat = dataObj.optDouble("lat", 0.0)
            val lng = dataObj.optDouble("lon", 0.0)
            val range = dataObj.optDouble("range", 450.0).toFloat().coerceIn(50f, 5000f)
            if (lat == 0.0 && lng == 0.0) return@use
            if (isEmulatorSyntheticUsLocation(lat, lng)) return@use
            return Location("cell").apply {
              latitude = lat
              longitude = lng
              accuracy = range
              time = System.currentTimeMillis()
            }
          }
        } catch (_: Exception) {
        }
      }
      return null
    }

    /**
     * Решает, принимать ли новую точку геолокации поверх предыдущей.
     * - Перемещение >= 300 м (например, ребёнок уехал в другой район города) ВСЕГДА принимается,
     *   даже если в здании точность Wi-Fi/вышек 160–600 м.
     * - Грубый скачок сотовой вышки (>150 м) поверх свежего точного GPS (<=65 м) отбрасывается
     *   ТОЛЬКО если прошло < 5 минут И расстояние < 300 м (дребезг на одном месте).
     */
    fun shouldAcceptLocationUpdate(
      candidateLat: Double,
      candidateLng: Double,
      candidateAccuracyMeters: Float,
      candidateTimeMs: Long,
      prevLat: Double,
      prevLng: Double,
      prevAccuracyMeters: Float,
      prevTimeMs: Long,
      forceUpload: Boolean = false
    ): Boolean {
      val timeDeltaMs = candidateTimeMs - prevTimeMs
      if (timeDeltaMs < -60_000L && !forceUpload) return false

      val movedMeters = haversineDistanceMeters(prevLat, prevLng, candidateLat, candidateLng)
      val candAcc = if (candidateAccuracyMeters > 0f) candidateAccuracyMeters else 200f
      val prevAcc = if (prevAccuracyMeters > 0f) prevAccuracyMeters else 200f

      // Ребёнок реально переместился далеко (>= 300 м) — всегда принимаем более свежую точку!
      if (movedMeters >= 300.0 && (timeDeltaMs >= 0L || forceUpload)) {
        return true
      }

      // Отсекаем только локальный дребезг сотовой вышки на том же месте в пределах 5 минут
      if (candAcc > 150f && prevAcc in 0.1f..65f && timeDeltaMs < 5 * 60_000L && movedMeters < 300.0) {
        return false
      }
      return true
    }

    const val ADAPTIVE_MOVEMENT_THRESHOLD_METERS = 50.0
    const val STAY_CLUSTER_RADIUS_METERS = 50.0
    const val STATIONARY_SPEED_KMH_THRESHOLD = 2.5f

    /**
     * Pro 27: Умный событийный фильтр движения (аналог Life360 / Find My Kids, порог 50 м).
     * - На стоянке (< 50 м): НЕ отправляет дубли в облако/на карту и НЕ раздувает историю маршрута.
     * - При реальном перемещении (>= 50 м с защитой от GPS/вышкового дребезга) или смене сети:
     *   переходит в фазу MOVING, обновляет карту и записывает точку маршрута.
     * - При ручном разовом запросе родителя (forceOnDemand = true): обновляет текущую позицию,
     *   но НЕ создаёт дубль в истории, если ребёнок остался на том же месте (< 50 м).
     */
    fun evaluateAdaptiveLocationUpdate(
      candidateLat: Double,
      candidateLng: Double,
      candidateAccuracyMeters: Float,
      candidateSpeedKmh: Float,
      candidateTimeMs: Long,
      anchorLat: Double,
      anchorLng: Double,
      anchorAccuracyMeters: Float,
      anchorTimeMs: Long,
      currentPhase: MotionPhase = MotionPhase.STATIONARY,
      wifiSignatureChanged: Boolean = false,
      cellSignatureChanged: Boolean = false,
      forceOnDemand: Boolean = false,
      movementThresholdMeters: Double = ADAPTIVE_MOVEMENT_THRESHOLD_METERS
    ): AdaptiveLocationDecision {
      if (candidateLat == 0.0 && candidateLng == 0.0) {
        return AdaptiveLocationDecision(false, false, currentPhase, 0.0, "INVALID_ZERO")
      }
      val hasAnchor = (anchorLat != 0.0 || anchorLng != 0.0) && anchorTimeMs > 0L
      if (!hasAnchor) {
        val phase = if (candidateSpeedKmh >= STATIONARY_SPEED_KMH_THRESHOLD) MotionPhase.MOVING else MotionPhase.STATIONARY
        return AdaptiveLocationDecision(
          shouldPublish = true,
          shouldRecordHistory = true,
          nextPhase = phase,
          movedMeters = 0.0,
          reason = "INITIAL_FIX"
        )
      }

      val movedMeters = haversineDistanceMeters(anchorLat, anchorLng, candidateLat, candidateLng)
      val accepted = shouldAcceptLocationUpdate(
        candidateLat = candidateLat,
        candidateLng = candidateLng,
        candidateAccuracyMeters = candidateAccuracyMeters,
        candidateTimeMs = candidateTimeMs,
        prevLat = anchorLat,
        prevLng = anchorLng,
        prevAccuracyMeters = anchorAccuracyMeters,
        prevTimeMs = anchorTimeMs,
        forceUpload = forceOnDemand
      )
      if (!accepted && !forceOnDemand) {
        return AdaptiveLocationDecision(false, false, currentPhase, movedMeters, "JITTER_REJECTED")
      }

      val candAcc = if (candidateAccuracyMeters > 0f) candidateAccuracyMeters.toDouble() else 80.0
      val anchorAcc = if (anchorAccuracyMeters > 0f) anchorAccuracyMeters.toDouble() else 80.0
      // Анти-дребезг: в помещении слабый сигнал с точностью 120м может «плавать» на 55м —
      // требуем, чтобы сдвиг превышал 50 м И был соизмерим с точностью сигнала (либо подтверждён скоростью/сменой сети).
      val effectiveMoveFloor = maxOf(movementThresholdMeters, (candAcc * 0.70).coerceAtMost(120.0))
      val isConfirmedMovement = movedMeters >= movementThresholdMeters && (
        movedMeters >= effectiveMoveFloor ||
          candidateSpeedKmh >= 3.5f ||
          wifiSignatureChanged ||
          cellSignatureChanged
        )

      if (isConfirmedMovement) {
        return AdaptiveLocationDecision(
          shouldPublish = true,
          shouldRecordHistory = true,
          nextPhase = MotionPhase.MOVING,
          movedMeters = movedMeters,
          reason = if (forceOnDemand) "ON_DEMAND_MOVED" else "MOVED_50M"
        )
      }

      if (forceOnDemand) {
        return AdaptiveLocationDecision(
          shouldPublish = true,
          shouldRecordHistory = false,
          nextPhase = MotionPhase.STATIONARY,
          movedMeters = movedMeters,
          reason = "ON_DEMAND_STATIONARY"
        )
      }

      // Уточнение грубой стартовой точки вышки (>120м) точным GPS (<=35м) без создания дубля в истории
      val isMajorAccuracyRefinement = anchorAcc > 120.0 && candAcc in 0.1..35.0 && (anchorAcc - candAcc) >= 85.0 && movedMeters >= 15.0
      if (isMajorAccuracyRefinement) {
        return AdaptiveLocationDecision(
          shouldPublish = true,
          shouldRecordHistory = false,
          nextPhase = MotionPhase.STATIONARY,
          movedMeters = movedMeters,
          reason = "ACCURACY_REFINED"
        )
      }

      return AdaptiveLocationDecision(
        shouldPublish = false,
        shouldRecordHistory = false,
        nextPhase = MotionPhase.STATIONARY,
        movedMeters = movedMeters,
        reason = "STATIONARY_SILENT"
      )
    }

    /**
     * Pro 27: Объединяет последовательные точки в радиусе 50 м в единую запись стоянки
     * с диапазоном времени пребывания (startTimestampMs..endTimestampMs), без дублей.
     */
    fun clusterMovementHistoryToTimeline(
      points: List<LocationBreadcrumb>,
      stayRadiusMeters: Double = STAY_CLUSTER_RADIUS_METERS
    ): List<MovementTimelineEntry> {
      val validSorted = points
        .filter { (it.latitude != 0.0 || it.longitude != 0.0) && it.timestamp > 0L }
        .sortedBy { it.timestamp }
      if (validSorted.isEmpty()) return emptyList()

      val rawClusters = mutableListOf<MutableList<LocationBreadcrumb>>()
      for (pt in validSorted) {
        val current = rawClusters.lastOrNull()
        if (current == null) {
          rawClusters.add(mutableListOf(pt))
        } else {
          val anchor = current.first()
          val dist = haversineDistanceMeters(anchor.latitude, anchor.longitude, pt.latitude, pt.longitude)
          if (dist <= stayRadiusMeters) {
            current.add(pt)
          } else {
            rawClusters.add(mutableListOf(pt))
          }
        }
      }

      return rawClusters.mapIndexed { idx, cluster ->
        val first = cluster.first()
        val last = cluster.last()
        val bestTitle = cluster.lastOrNull {
          it.title.isNotBlank() &&
            !it.title.startsWith("Точка маршрута", ignoreCase = true) &&
            !it.title.startsWith("Точные координаты", ignoreCase = true)
        }?.title ?: last.title.ifBlank { first.title }
        val maxSpd = cluster.maxOfOrNull { it.speedKmh } ?: 0f
        val spanMs = (last.timestamp - first.timestamp).coerceAtLeast(0L)
        val isLastCluster = idx == rawClusters.lastIndex
        val kind = when {
          cluster.size > 1 -> TimelineEntryKind.STAY
          spanMs >= 2L * 60_000L -> TimelineEntryKind.STAY
          isLastCluster && maxSpd <= STATIONARY_SPEED_KMH_THRESHOLD -> TimelineEntryKind.STAY
          rawClusters.size == 1 -> TimelineEntryKind.STAY
          else -> TimelineEntryKind.MOVE
        }
        MovementTimelineEntry(
          kind = kind,
          latitude = last.latitude,
          longitude = last.longitude,
          startTimestampMs = first.timestamp,
          endTimestampMs = last.timestamp,
          title = bestTitle.ifBlank { "Точка маршрута" },
          maxSpeedKmh = maxSpd,
          pointCount = cluster.size,
          representativeBreadcrumb = last
        )
      }
    }

    /**
     * Pro 27: Определяет лёгкую подпись текущей Wi-Fi сети (локальный IPv4 / интерфейс wlan),
     * чтобы понимать, остался ли ребёнок на том же домашнем/школьном роутере (стоянка без опроса спутников).
     */
    fun readConnectedWifiSignature(context: Context): String {
      return try {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
          ?: return ""
        val activeNet = cm.activeNetwork ?: return ""
        val caps = cm.getNetworkCapabilities(activeNet) ?: return ""
        if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) return ""
        val lp = cm.getLinkProperties(activeNet)
        val iface = lp?.interfaceName.orEmpty()
        val v4 = lp?.linkAddresses
          ?.firstOrNull { it.address is java.net.Inet4Address && !it.address.isLoopbackAddress }
          ?.address?.hostAddress.orEmpty()
        val gw = lp?.routes
          ?.firstOrNull { it.isDefaultRoute && it.gateway is java.net.Inet4Address }
          ?.gateway?.hostAddress.orEmpty()
        if (v4.isBlank() && gw.isBlank()) "" else "WIFI:$iface:$gw:$v4"
      } catch (_: Exception) {
        ""
      }
    }

    fun haversineDistanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
      val r = 6371000.0
      val dLat = Math.toRadians(lat2 - lat1)
      val dLon = Math.toRadians(lon2 - lon1)
      val a = kotlin.math.sin(dLat / 2) * kotlin.math.sin(dLat / 2) +
        kotlin.math.cos(Math.toRadians(lat1)) * kotlin.math.cos(Math.toRadians(lat2)) *
        kotlin.math.sin(dLon / 2) * kotlin.math.sin(dLon / 2)
      val c = 2 * kotlin.math.atan2(kotlin.math.sqrt(a), kotlin.math.sqrt((1.0 - a).coerceAtLeast(0.0)))
      return r * c
    }

    @SuppressLint("MissingPermission")
    fun getBestImmediateLocation(context: Context): Location? {
      if (isEmulator()) return null
      val hasPerm = com.example.util.DeviceSecurityPermissionHelper.hasLocationPermission(context)
      if (!hasPerm) return lastKnownHighAccuracyLocation ?: latestHardwareFix
      return try {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val candidates = mutableListOf<Location>()
        lastKnownHighAccuracyLocation?.let { candidates.add(it) }
        latestHardwareFix?.let { candidates.add(it) }
        if (lm != null) {
          val providerNames = linkedSetOf(
            "fused",
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
          ).apply {
            try { addAll(lm.allProviders) } catch (_: Exception) {}
          }
          for (provider in providerNames) {
            val loc = try { lm.getLastKnownLocation(provider) } catch (_: Exception) { null }
            if (loc != null) candidates.add(loc)
          }
        }
        val valid = candidates.filter {
          !isEmulatorSyntheticUsLocation(it.latitude, it.longitude) &&
            it.latitude != 0.0 && it.longitude != 0.0
        }
        if (valid.isEmpty()) return null
        val now = System.currentTimeMillis()

        // Самый свежий фикс: если он заметно свежее и сдвинулся >= 300 м от старой точной точки,
        // отдаём приоритет свежему перемещению (например, ребёнок уехал на другой конец города).
        val newest = valid.maxByOrNull { it.time }
        val recentAccurate = valid.filter {
          val ageMs = (now - it.time).coerceAtLeast(0L)
          it.accuracy in 0.1f..65f && ageMs <= 5 * 60_000L
        }
        val movedFarSinceAccurate = newest != null && recentAccurate.isNotEmpty() && recentAccurate.all { accLoc ->
          newest.time > accLoc.time &&
            haversineDistanceMeters(accLoc.latitude, accLoc.longitude, newest.latitude, newest.longitude) >= 300.0
        }
        val pool = when {
          movedFarSinceAccurate && newest != null -> listOf(newest)
          recentAccurate.isNotEmpty() -> recentAccurate
          else -> {
            val mediumFixes = valid.filter {
              val ageMs = (now - it.time).coerceAtLeast(0L)
              it.accuracy in 0.1f..350f && ageMs <= 15 * 60_000L
            }
            mediumFixes.ifEmpty { valid }
          }
        }

        pool.minByOrNull { loc ->
          val ageMinutes = ((now - loc.time).coerceAtLeast(0L)) / 60_000.0
          val accMeters = if (loc.accuracy > 0f) loc.accuracy.toDouble() else 120.0
          accMeters + (ageMinutes * 20.0)
        }?.also { best ->
          latestHardwareFix = best
          if (best.accuracy in 0.1f..80f) {
            lastKnownHighAccuracyLocation = best
          }
        }
      } catch (_: Exception) {
        lastKnownHighAccuracyLocation ?: latestHardwareFix
      }
    }

    fun reverseGeocodeExact(context: Context, lat: Double, lng: Double): String {
      if (isEmulatorSyntheticUsLocation(lat, lng)) {
        return DEFAULT_BAKU_ADDRESS
      }
      // Return cached address if child moved less than 12 meters
      if (cachedGeoAddress.isNotBlank() && cachedGeoLat != 0.0 && cachedGeoLng != 0.0) {
        val dLat = Math.toRadians(lat - cachedGeoLat)
        val dLon = Math.toRadians(lng - cachedGeoLng)
        val a = sin(dLat / 2) * sin(dLat / 2) +
          cos(Math.toRadians(cachedGeoLat)) * cos(Math.toRadians(lat)) *
          sin(dLon / 2) * sin(dLon / 2)
        val distMeters = 6371000.0 * 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
        if (distMeters < 12.0) {
          return cachedGeoAddress
        }
      }
      // 1. Try OpenStreetMap Nominatim for exact street + house number + neighborhood in Russian
      try {
        val url = "https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=$lat&lon=$lng&zoom=18&addressdetails=1&accept-language=ru"
        val req = Request.Builder()
          .url(url)
          .header("User-Agent", "KidsGuardParentalControl/2.8 (Android)")
          .build()
        geocodeHttpClient.newCall(req).execute().use { resp ->
          if (resp.isSuccessful) {
            val bodyStr = resp.body?.string().orEmpty()
            if (bodyStr.isNotBlank()) {
              val json = JSONObject(bodyStr)
              val addrObj = json.optJSONObject("address")
              if (addrObj != null) {
                val road = addrObj.optString("road")
                  .ifBlank { addrObj.optString("pedestrian") }
                  .ifBlank { addrObj.optString("residential") }
                  .ifBlank { addrObj.optString("neighbourhood") }
                  .ifBlank { addrObj.optString("suburb") }
                val house = addrObj.optString("house_number")
                val suburb = addrObj.optString("suburb")
                  .ifBlank { addrObj.optString("city_district") }
                  .ifBlank { addrObj.optString("quarter") }
                  .ifBlank { addrObj.optString("neighbourhood") }
                val city = addrObj.optString("city")
                  .ifBlank { addrObj.optString("town") }
                  .ifBlank { addrObj.optString("village") }
                  .ifBlank { addrObj.optString("state") }
                val parts = mutableListOf<String>()
                if (road.isNotBlank()) {
                  parts.add(if (house.isNotBlank()) "$road, $house" else road)
                } else if (house.isNotBlank()) {
                  parts.add("д. $house")
                }
                if (suburb.isNotBlank() && suburb != road) {
                  parts.add(suburb)
                }
                if (city.isNotBlank()) {
                  parts.add(city)
                }
                if (parts.isNotEmpty()) {
                  val result = parts.joinToString(", ")
                  cachedGeoLat = lat
                  cachedGeoLng = lng
                  cachedGeoAddress = result
                  return result
                }
              }
              val displayName = json.optString("display_name")
              if (displayName.isNotBlank()) {
                val result = displayName.split(",").take(4).joinToString(", ") { it.trim() }
                cachedGeoLat = lat
                cachedGeoLng = lng
                cachedGeoAddress = result
                return result
              }
            }
          }
        }
      } catch (_: Exception) {}

      // 2. Fallback to Android Geocoder
      try {
        val geocoder = Geocoder(context, Locale("ru", "RU"))
        @Suppress("DEPRECATION")
        val addresses = geocoder.getFromLocation(lat, lng, 1)
        if (!addresses.isNullOrEmpty()) {
          val addr = addresses[0]
          val fullLine = addr.getAddressLine(0)
          if (!fullLine.isNullOrBlank()) {
            return fullLine
          }
          val street = addr.thoroughfare ?: addr.featureName ?: ""
          val house = addr.subThoroughfare ?: ""
          val district = addr.subLocality ?: ""
          val city = addr.locality ?: addr.adminArea ?: ""
          val parts = listOfNotNull(
            if (street.isNotBlank()) (if (house.isNotBlank()) "$street, $house" else street) else null,
            district.takeIf { it.isNotBlank() },
            city.takeIf { it.isNotBlank() }
          )
          if (parts.isNotEmpty()) return parts.joinToString(", ")
        }
      } catch (_: Exception) {}

      return "Точные координаты: %.5f, %.5f".format(Locale.US, lat, lng)
    }

    /**
     * Disabled IP-based geolocation fallback because ISP gateway IP coordinates point to the
     * mobile operator's central node (wrong city/district) instead of the child's real location.
     * Instead we return the best hardware GPS/Fused/Network location.
     */
    fun fetchNetworkIpLocationFallback(context: Context): Location? {
      return getBestImmediateLocation(context)
    }
  }

  private val _locationState = MutableStateFlow(LocationState())
  val locationState: StateFlow<LocationState> = _locationState.asStateFlow()

  private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
  private val fusedLocationClient = try {
    com.google.android.gms.location.LocationServices.getFusedLocationProviderClient(context)
  } catch (_: Exception) {
    null
  }
  private var fusedLocationCallback: com.google.android.gms.location.LocationCallback? = null
  private val scope = CoroutineScope(Dispatchers.Default + kotlinx.coroutines.SupervisorJob())

  private var activeZones: List<GeofenceZoneEntity> = emptyList()
  private var lastDetectedZone: String? = null
  private var simulationJob: kotlinx.coroutines.Job? = null
  private var activeListener: LocationListener? = null
  @Volatile
  private var lastAcceptedLocation: Location? = null

  // Экономный GPS: режим «высокая точность» только пока родитель смотрит карту,
  // а обратный геокодинг и запись в БД — не на каждую секунду, а по факту перемещения.
  @Volatile
  private var lastTrackingHighAccuracy: Boolean = false
  private var lastTrackingModeSwitchMs: Long = 0L
  @Volatile
  private var lastGeocodeAddress: String = ""
  @Volatile
  private var lastGeocodeMs: Long = 0L
  @Volatile
  private var lastPersistMs: Long = 0L

  init {
    activeInstances.add(this)
    readRealDeviceBattery()
  }

  /** Pro 28: Полное освобождение ресурсов трекера (вызывается из ViewModel.onCleared()). */
  fun destroy() {
    stopLocationUpdates()
    activeInstances.remove(this)
    try {
      scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    } catch (_: Exception) {}
  }

  fun stopLocationUpdates() {
    simulationJob?.cancel()
    simulationJob = null
    activeListener?.let { listener ->
      try {
        locationManager?.removeUpdates(listener)
      } catch (_: Exception) {}
    }
    fusedLocationCallback?.let { cb ->
      try {
        fusedLocationClient?.removeLocationUpdates(cb)
      } catch (_: Exception) {}
    }
    _locationState.value = _locationState.value.copy(isGpsActive = false)
  }

  fun startLiveMovementSimulation() {
    stopSimulation()
  }

  fun stopSimulation() {
    simulationJob?.cancel()
    simulationJob = null
  }

  fun updateKnownGeofences(zones: List<GeofenceZoneEntity>) {
    activeZones = zones
    if (_locationState.value.hasGpsFix) {
      checkGeofenceTransition(_locationState.value.latitude, _locationState.value.longitude)
    }
  }

  fun readRealDeviceBattery(): Int {
    val pct = com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(context)
    _locationState.value = _locationState.value.copy(batteryLevel = pct)
    return pct
  }

  private fun isBetterLocation(candidate: Location, currentBest: Location?): Boolean {
    if (currentBest == null) return true
    if (!shouldAcceptLocationUpdate(
        candidateLat = candidate.latitude,
        candidateLng = candidate.longitude,
        candidateAccuracyMeters = candidate.accuracy,
        candidateTimeMs = candidate.time,
        prevLat = currentBest.latitude,
        prevLng = currentBest.longitude,
        prevAccuracyMeters = currentBest.accuracy,
        prevTimeMs = currentBest.time,
        forceUpload = false
      )) {
      return false
    }
    val timeDelta = candidate.time - currentBest.time
    val candidateAcc = if (candidate.accuracy > 0f) candidate.accuracy else 200f
    val currentAcc = if (currentBest.accuracy > 0f) currentBest.accuracy else 200f
    val movedMeters = haversineDistanceMeters(
      currentBest.latitude, currentBest.longitude,
      candidate.latitude, candidate.longitude
    )
    if (movedMeters >= 300.0 && timeDelta >= 0L) return true
    if (timeDelta < -60_000L) return false

    val accuracyDelta = candidateAcc - currentAcc
    return when {
      accuracyDelta < -5f -> true
      timeDelta > 60_000L && candidateAcc <= 120f -> true
      timeDelta > 0L && accuracyDelta <= 30f -> true
      timeDelta > 5 * 60_000L -> true
      else -> false
    }
  }

  @SuppressLint("MissingPermission")
  fun startRealLocationUpdates() {
    if (isEmulator() || !isGpsTrackingAllowed) {
      stopLocationUpdates()
      return
    }
    android.os.Handler(Looper.getMainLooper()).post {
      try {
        readRealDeviceBattery()
        val lm = locationManager ?: return@post

        val providers = listOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
        val bestLastLoc = getBestImmediateLocation(context)
        bestLastLoc?.let { loc ->
          processNewLocation(loc)
        }

        // Remove previous registrations before re-registering to prevent duplicate listeners
        activeListener?.let { prev ->
          try { lm.removeUpdates(prev) } catch (_: Exception) {}
        }

        val listener = activeListener ?: object : LocationListener {
          override fun onLocationChanged(loc: Location) {
            if (!isGpsTrackingAllowed) {
              stopLocationUpdates()
              return
            }
            processNewLocation(loc)
          }
          override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
          override fun onProviderEnabled(provider: String) {}
          override fun onProviderDisabled(provider: String) {}
        }.also { activeListener = it }

        var anyActive = false
        val parentViewing = com.example.data.cloud.DirectP2pSocketEngine.isParentMapViewing()
        val hasInitialFix = _locationState.value.hasGpsFix && _locationState.value.latitude != 0.0
        val shouldRequestImmediate = parentViewing || !hasInitialFix
        lastTrackingHighAccuracy = parentViewing
        // 1. Primary Google Play Services FusedLocationProviderClient
        try {
          val fused = fusedLocationClient
          if (fused != null) {
            fused.lastLocation.addOnSuccessListener { loc ->
              if (loc != null && !isEmulatorSyntheticUsLocation(loc.latitude, loc.longitude)) {
                processNewLocation(loc)
              }
            }
            if (shouldRequestImmediate) {
              val currentReq = CurrentLocationRequest.Builder()
                .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
                .setMaxUpdateAgeMillis(10_000L)
                .setDurationMillis(8_000L)
                .build()
              fused.getCurrentLocation(currentReq, null)
                .addOnSuccessListener { loc ->
                  if (loc != null && !isEmulatorSyntheticUsLocation(loc.latitude, loc.longitude)) {
                    processNewLocation(loc)
                  }
                }
            }
            fusedLocationCallback?.let { prevCb ->
              try { fused.removeLocationUpdates(prevCb) } catch (_: Exception) {}
            }
            val cb = object : com.google.android.gms.location.LocationCallback() {
              override fun onLocationResult(result: com.google.android.gms.location.LocationResult) {
                if (!isGpsTrackingAllowed) {
                  stopLocationUpdates()
                  return
                }
                val bestInBatch = result.locations
                  .filter { !isEmulatorSyntheticUsLocation(it.latitude, it.longitude) }
                  .minByOrNull { if (it.accuracy > 0f) it.accuracy else 999f }
                  ?: result.lastLocation
                if (bestInBatch != null) {
                  processNewLocation(bestInBatch)
                }
              }
            }
            fusedLocationCallback = cb
            // Pro 27: Событийный трекинг по движению от 50 м — на стоянке 0 пробуждений и 0 дублей!
            val intervalMs = if (parentViewing) 60_000L else 300_000L
            val minUpdateMs = if (parentViewing) 30_000L else 120_000L
            val minDistanceM = ADAPTIVE_MOVEMENT_THRESHOLD_METERS.toFloat()
            val priority = if (parentViewing) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY
            val fusedReq = com.google.android.gms.location.LocationRequest.Builder(
              priority,
              intervalMs
            )
              .setMinUpdateIntervalMillis(minUpdateMs)
              .setMinUpdateDistanceMeters(minDistanceM)
              .setWaitForAccurateLocation(false)
              .build()
            fused.requestLocationUpdates(fusedReq, cb, Looper.getMainLooper())
            anyActive = true
          }
        } catch (_: Exception) {}

        // 2. Hardware LocationManager (подключается только как резерв или при движении >= 50 м)
        val fallbackProviders = when {
          !anyActive -> listOf(LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
          !hasInitialFix -> listOf(LocationManager.NETWORK_PROVIDER)
          else -> emptyList()
        }
        for (provider in fallbackProviders) {
          try {
            if (lm.allProviders.contains(provider)) {
              val isSatelliteGps = provider == LocationManager.GPS_PROVIDER
              val intervalMs = 300_000L
              val minDistanceM = ADAPTIVE_MOVEMENT_THRESHOLD_METERS.toFloat()
              if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val quality = if (isSatelliteGps) {
                  android.location.LocationRequest.QUALITY_HIGH_ACCURACY
                } else {
                  android.location.LocationRequest.QUALITY_BALANCED_POWER_ACCURACY
                }
                val req = android.location.LocationRequest.Builder(intervalMs)
                  .setQuality(quality)
                  .setMinUpdateDistanceMeters(minDistanceM)
                  .setMinUpdateIntervalMillis(60_000L)
                  .build()
                lm.requestLocationUpdates(provider, req, context.mainExecutor, listener)
              } else {
                lm.requestLocationUpdates(provider, intervalMs, minDistanceM, listener, Looper.getMainLooper())
              }
              anyActive = true
            }
          } catch (_: Exception) {}
        }

        _locationState.value = _locationState.value.copy(
          isGpsActive = anyActive
        )
      } catch (_: Exception) {}
    }
  }

  private fun processNewLocation(loc: Location) {
    if (isEmulator() || isEmulatorSyntheticUsLocation(loc.latitude, loc.longitude)) {
      return
    }
    if (loc.latitude == 0.0 && loc.longitude == 0.0) return
    val nowMs = System.currentTimeMillis()
    val effectiveFixTimeMs = if (loc.time > 0L) loc.time else nowMs
    val prev = lastAcceptedLocation
    val speedKmh = (loc.speed * 3.6f).coerceAtLeast(0f)
    val decision = evaluateAdaptiveLocationUpdate(
      candidateLat = loc.latitude,
      candidateLng = loc.longitude,
      candidateAccuracyMeters = loc.accuracy,
      candidateSpeedKmh = speedKmh,
      candidateTimeMs = effectiveFixTimeMs,
      anchorLat = prev?.latitude ?: 0.0,
      anchorLng = prev?.longitude ?: 0.0,
      anchorAccuracyMeters = prev?.accuracy ?: 0f,
      anchorTimeMs = lastPersistMs,
      currentPhase = if (_locationState.value.isMoving) MotionPhase.MOVING else MotionPhase.STATIONARY,
      forceOnDemand = false
    )
    if (!decision.shouldPublish) {
      return
    }
    val movedMeters = decision.movedMeters
    // Pro 28: Обновляем lastPersistMs синхронно ДО асинхронного геокодинга,
    // чтобы серия стартовых фиксов за 1-4 секунды не обходила 50м-фильтр!
    lastPersistMs = effectiveFixTimeMs
    lastAcceptedLocation = loc
    latestHardwareFix = loc
    if (loc.accuracy in 0.1f..80f) {
      lastKnownHighAccuracyLocation = loc
    }

    val parentViewingNow = com.example.data.cloud.DirectP2pSocketEngine.isParentMapViewing()
    if (parentViewingNow != lastTrackingHighAccuracy && nowMs - lastTrackingModeSwitchMs > 30_000L) {
      lastTrackingModeSwitchMs = nowMs
      startRealLocationUpdates()
    }

    val needGeocode = lastGeocodeAddress.isBlank() || movedMeters >= ADAPTIVE_MOVEMENT_THRESHOLD_METERS

    scope.launch(Dispatchers.IO) {
      val effectiveLat = loc.latitude
      val effectiveLng = loc.longitude
      val realAddress = if (needGeocode) {
        val fresh = reverseGeocodeExact(context, effectiveLat, effectiveLng)
        if (fresh.isNotBlank() && !isStaleOrDemoAddress(fresh)) {
          lastGeocodeAddress = fresh
          lastGeocodeMs = System.currentTimeMillis()
          fresh
        } else {
          lastGeocodeAddress.ifBlank { fresh }
        }
      } else {
        lastGeocodeAddress.ifBlank { _locationState.value.currentAddress }
      }
      val accuracy = if (loc.accuracy > 0f) loc.accuracy else 8f
      val batt = com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(context)
      val zoneName = checkGeofenceTransition(effectiveLat, effectiveLng)

      val cutoff24h = nowMs - 24L * 3600L * 1000L
      synchronized(this@LiveLocationTracker) {
        val cur = _locationState.value
        val updatedBreadcrumbs = if (decision.shouldRecordHistory) {
          val newCrumb = LocationBreadcrumb(
            latitude = effectiveLat,
            longitude = effectiveLng,
            timestamp = effectiveFixTimeMs,
            title = realAddress.substringBefore(","),
            speedKmh = speedKmh
          )
          (cur.breadcrumbs + newCrumb)
            .filter { it.timestamp >= cutoff24h }
            .takeLast(200)
        } else {
          cur.breadcrumbs.filter { it.timestamp >= cutoff24h }
        }

        _locationState.value = cur.copy(
          latitude = effectiveLat,
          longitude = effectiveLng,
          accuracyMeters = accuracy,
          speedKmh = speedKmh,
          currentAddress = realAddress,
          isGpsActive = true,
          hasGpsFix = true,
          activeGeofenceName = zoneName,
          breadcrumbs = updatedBreadcrumbs,
          batteryLevel = batt,
          isMoving = decision.nextPhase == MotionPhase.MOVING
        )
      }

      // Directly sync real physical device coordinates ONLY on initial fix or >= 50m real movement
      try {
        val db = com.example.data.local.KidsGuardDatabase.getDatabase(context)
        val dao = db.kidsGuardDao()
        val cfg = dao.getFamilyConfigOnce()
        val bootCfg = com.example.util.BootPrefs.load(context)
        val isChildDevice = cfg?.selectedRole == "CHILD" || bootCfg.permanentHardwareRole == "CHILD"
        if (isChildDevice) {
          val targetChildId = when {
            (cfg?.thisDeviceChildId ?: 0L) > 0L -> cfg!!.thisDeviceChildId
            bootCfg.childId > 0L -> bootCfg.childId
            (cfg?.currentActiveChildId ?: 0L) > 0L -> cfg!!.currentActiveChildId
            else -> dao.getAllChildrenOnce().firstOrNull()?.id ?: 1L
          }
          dao.updateChildLocation(targetChildId, effectiveLat, effectiveLng, realAddress, nowMs)
          if (decision.shouldRecordHistory) {
            com.example.data.cloud.OfflineStoreAndForwardManager.recordChildLocationOffline(
              context = context,
              childId = targetChildId,
              lat = effectiveLat,
              lng = effectiveLng,
              address = realAddress,
              speedKmh = speedKmh,
              accuracyMeters = accuracy,
              source = classifyLocationSource(loc.provider)
            )
          }
          com.example.data.cloud.CloudSyncManager(context).updateLocation(
            childId = targetChildId,
            lat = effectiveLat,
            lng = effectiveLng,
            address = realAddress
          )
          if (com.example.data.cloud.DirectP2pSocketEngine.isParentActivelyConnected()) {
            com.example.data.cloud.OfflineStoreAndForwardManager.flushUnsyncedHistoryToParent(context, targetChildId)
          }
        }
      } catch (_: Exception) {}
    }
  }

  private fun checkGeofenceTransition(lat: Double, lng: Double): String? {
    var detectedZone: GeofenceZoneEntity? = null
    for (zone in activeZones) {
      val dist = distanceMeters(lat, lng, zone.latitude, zone.longitude)
      if (dist <= zone.radiusMeters) {
        detectedZone = zone
        break
      }
    }

    val currentZoneName = detectedZone?.name

    if (currentZoneName != lastDetectedZone) {
      if (detectedZone != null && detectedZone.notifyOnEntry) {
        onGeofenceEvent("GEOFENCE_ENTER", detectedZone.name)
      } else if (lastDetectedZone != null) {
        onGeofenceEvent("GEOFENCE_EXIT", lastDetectedZone!!)
      }
      lastDetectedZone = currentZoneName
    }

    return currentZoneName
  }

  private fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val r = 6371000.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val a = sin(dLat / 2) * sin(dLat / 2) +
        cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
        sin(dLon / 2) * sin(dLon / 2)
    val c = 2 * atan2(sqrt(a), sqrt(1 - a))
    return r * c
  }
}
