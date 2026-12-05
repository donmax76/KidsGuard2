package com.example.util

import android.content.Context
import android.os.BatteryManager
import android.os.health.SystemHealthManager
import android.os.health.UidHealthStats
import kotlin.math.roundToInt

/**
 * Оценка энергопотребления САМОГО приложения (без системных прав).
 *
 * Используем публичный [SystemHealthManager.takeMyUidSnapshot] — он даёт израсходованные
 * UID'ом мА·ч по компонентам (CPU, wakelock, радио, GPS, датчики…), и счётчик заряда
 * [BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER]. Долю считаем как «потрачено приложением /
 * потрачено всем телефоном с момента отключения от зарядки» — это близко к цифре, которую
 * Android показывает в «Батарея → Расход».
 *
 * Замер делается не чаще раза в 5 минут (одна операция чтения счётчиков), поэтому на батарею
 * почти не влияет.
 */
object AppEnergyMeter {
  private const val PREFS = "kidsguard_app_energy"
  private const val KEY_COUNTER = "base_counter"
  private const val KEY_APP_MAH = "base_app_mah"
  private const val KEY_LEVEL = "base_level"
  private const val KEY_TS = "base_ts"

  // Кэш на 3 минуты: `read()` читает UidHealthStats — это дорого и при частых
  // вызовах само по себе жрёт батарею и даёт скачущие цифры.
  private const val CACHE_MS = 3 * 60_000L

  @Volatile
  private var lastReadAtMs = 0L

  @Volatile
  private var lastReading: Reading? = null

  // Скользящее окно реального процессорного времени (Pro.92: исключает пусковой 5с всплеск старта!)
  private val cpuSampleLock = Any()
  private var cpuWindowStartWallMs: Long = 0L
  private var cpuWindowStartCpuMs: Long = 0L
  @Volatile
  private var lastComputedCpuPercent1m: Float = -1f
  @Volatile
  private var isCpuSampleReady: Boolean = false

  // Лёгкий профилировщик активности модулей за последнюю минуту (AtomicInteger — 0 фоновых потоков!)
  enum class ModuleKind {
    NETWORK,
    ACCESSIBILITY,
    BACKGROUND_TICK,
    GPS,
    SCREEN_CAPTURE
  }

  data class ModuleActivitySnapshot(
    val networkPacketsPerMin: Int,
    val a11yEventsPerMin: Int,
    val bgTicksPerMin: Int,
    val gpsFixesPerMin: Int,
    val screenCapturesPerMin: Int,
    val windowSeconds: Int
  )

  private val moduleWindowLock = Any()
  @Volatile private var moduleWindowStartMs: Long = 0L
  private val curNet = java.util.concurrent.atomic.AtomicInteger(0)
  private val curA11y = java.util.concurrent.atomic.AtomicInteger(0)
  private val curBg = java.util.concurrent.atomic.AtomicInteger(0)
  private val curGps = java.util.concurrent.atomic.AtomicInteger(0)
  private val curScreen = java.util.concurrent.atomic.AtomicInteger(0)
  @Volatile private var prevModuleSnapshot = ModuleActivitySnapshot(0, 0, 0, 0, 0, 0)

  fun recordModuleEvent(kind: ModuleKind, nowMs: Long = System.currentTimeMillis()) {
    rotateModuleWindowIfNeeded(nowMs)
    when (kind) {
      ModuleKind.NETWORK -> curNet.incrementAndGet()
      ModuleKind.ACCESSIBILITY -> curA11y.incrementAndGet()
      ModuleKind.BACKGROUND_TICK -> curBg.incrementAndGet()
      ModuleKind.GPS -> curGps.incrementAndGet()
      ModuleKind.SCREEN_CAPTURE -> curScreen.incrementAndGet()
    }
  }

  private fun rotateModuleWindowIfNeeded(nowMs: Long) {
    val start = moduleWindowStartMs
    if (start == 0L) {
      synchronized(moduleWindowLock) {
        if (moduleWindowStartMs == 0L) moduleWindowStartMs = nowMs
      }
      return
    }
    if (nowMs - start >= 60_000L) {
      synchronized(moduleWindowLock) {
        if (nowMs - moduleWindowStartMs >= 60_000L) {
          prevModuleSnapshot = ModuleActivitySnapshot(
            networkPacketsPerMin = curNet.getAndSet(0),
            a11yEventsPerMin = curA11y.getAndSet(0),
            bgTicksPerMin = curBg.getAndSet(0),
            gpsFixesPerMin = curGps.getAndSet(0),
            screenCapturesPerMin = curScreen.getAndSet(0),
            windowSeconds = ((nowMs - moduleWindowStartMs) / 1000L).toInt().coerceAtLeast(1)
          )
          moduleWindowStartMs = nowMs
        }
      }
    }
  }

  fun readModuleActivitySnapshot(nowMs: Long = System.currentTimeMillis()): ModuleActivitySnapshot {
    rotateModuleWindowIfNeeded(nowMs)
    val start = moduleWindowStartMs
    val elapsedSec = if (start > 0L) ((nowMs - start) / 1000L).toInt().coerceAtLeast(1) else 1
    // Если текущее окно уже накопило >= 10 с, показываем текущие живые счётчики; иначе сумму с предыдущим окном
    return if (elapsedSec >= 10 || prevModuleSnapshot.windowSeconds == 0) {
      ModuleActivitySnapshot(
        networkPacketsPerMin = curNet.get(),
        a11yEventsPerMin = curA11y.get(),
        bgTicksPerMin = curBg.get(),
        gpsFixesPerMin = curGps.get(),
        screenCapturesPerMin = curScreen.get(),
        windowSeconds = elapsedSec
      )
    } else {
      prevModuleSnapshot
    }
  }

  fun resetModuleActivityForTest() {
    synchronized(moduleWindowLock) {
      moduleWindowStartMs = 0L
      curNet.set(0)
      curA11y.set(0)
      curBg.set(0)
      curGps.set(0)
      curScreen.set(0)
      prevModuleSnapshot = ModuleActivitySnapshot(0, 0, 0, 0, 0, 0)
    }
  }

  /**
   * Вычисляет реальный % загрузки CPU процессом за интервал (ΔcpuMs / ΔwallMs * 100),
   * ограниченный диапазоном 0.0..100.0%.
   */
  fun computeCpuPercent(deltaCpuMs: Long, deltaWallMs: Long): Float {
    if (deltaWallMs <= 0L || deltaCpuMs < 0L) return 0f
    val pct = (deltaCpuMs.toDouble() / deltaWallMs.toDouble()) * 100.0
    return pct.coerceIn(0.0, 100.0).toFloat()
  }

  /**
   * Чистая тестируемая логика расчёта устойчивой нагрузки CPU без пускового 5-секундного всплеска.
   * Возвращает null, если процесс запущен меньше 5 с назад или ещё не набралось окно >= 4 с.
   */
  internal fun computeSustainedCpuSample(
    nowWallMs: Long,
    nowCpuMs: Long,
    procStartWallMs: Long,
    windowStartWallMs: Long,
    windowStartCpuMs: Long
  ): Pair<Float?, Boolean> {
    val uptimeMs = nowWallMs - procStartWallMs
    if (uptimeMs < 5_000L) {
      return Pair(null, true) // Ещё идёт холодный старт — переносим точку отсчёта
    }
    if (windowStartWallMs <= 0L) {
      return Pair(null, true) // Фиксируем базовую точку ПОСЛЕ холодного старта
    }
    val dWall = nowWallMs - windowStartWallMs
    if (dWall < 4_000L) {
      return Pair(null, false)
    }
    val dCpu = (nowCpuMs - windowStartCpuMs).coerceAtLeast(0L)
    val pct = computeCpuPercent(dCpu, dWall)
    val shouldRotate = dWall >= 60_000L
    return Pair(pct, shouldRotate)
  }

  fun isSustainedCpuReady(): Boolean = isCpuSampleReady

  fun resetSustainedCpuWindow() {
    try {
      val nowWall = android.os.SystemClock.elapsedRealtime()
      val nowCpu = android.os.Process.getElapsedCpuTime().coerceAtLeast(0L)
      synchronized(cpuSampleLock) {
        cpuWindowStartWallMs = nowWall
        cpuWindowStartCpuMs = nowCpu
        lastComputedCpuPercent1m = -1f
        isCpuSampleReady = false
      }
    } catch (_: Exception) {}
  }

  /**
   * Возвращает реальный устойчивый расход CPU процесса KidsGuard в фоне (в процентах),
   * БЕЗ пускового всплеска холодного старта (Pro.92).
   */
  fun measureProcessCpuPercent1m(): Float {
    return try {
      val nowWall = android.os.SystemClock.elapsedRealtime()
      val nowCpu = android.os.Process.getElapsedCpuTime().coerceAtLeast(0L)
      val procStartWall = android.os.Process.getStartElapsedRealtime()
      synchronized(cpuSampleLock) {
        val (samplePct, shouldResetAnchor) = computeSustainedCpuSample(
          nowWallMs = nowWall,
          nowCpuMs = nowCpu,
          procStartWallMs = procStartWall,
          windowStartWallMs = cpuWindowStartWallMs,
          windowStartCpuMs = cpuWindowStartCpuMs
        )
        if (samplePct != null) {
          lastComputedCpuPercent1m = samplePct
          isCpuSampleReady = true
        }
        if (shouldResetAnchor) {
          cpuWindowStartWallMs = nowWall
          cpuWindowStartCpuMs = nowCpu
        }
        if (lastComputedCpuPercent1m >= 0f) lastComputedCpuPercent1m else 0f
      }
    } catch (_: Exception) {
      lastComputedCpuPercent1m.takeIf { it >= 0f } ?: 0f
    }
  }

  data class Reading(
    val appPercent: Int,
    val mahPerHour: Float,
    val percentPerHour: Float,
    val windowHours: Float
  )

  /** Начать окно измерения (после отключения зарядки). */
  fun startWindow(context: Context) {
    lastReadAtMs = 0L
    lastReading = null
    try {
      val bm = context.getSystemService(BatteryManager::class.java)
      val counter = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: -1
      val level = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
      val appMah = appPowerMah(context)
      context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        .putInt(KEY_COUNTER, counter)
        .putFloat(KEY_APP_MAH, appMah.toFloat())
        .putInt(KEY_LEVEL, level)
        .putLong(KEY_TS, System.currentTimeMillis())
        .apply()
    } catch (_: Exception) {
    }
  }

  fun reset(context: Context) {
    lastReadAtMs = 0L
    lastReading = null
    try {
      context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    } catch (_: Exception) {
    }
  }

  fun isCharging(context: Context): Boolean {
    return try {
      val intent = context.registerReceiver(
        null,
        android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
      ) ?: return false
      val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
      status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    } catch (_: Exception) {
      false
    }
  }

  /** null — данных ещё нет (например, только что включили/поставили на зарядку). */
  fun read(context: Context): Reading? {
    val now = System.currentTimeMillis()
    // Возвращаем кэш без чтения тяжёлых HealthStats в течение 3 минут.
    val cached = lastReading
    if (cached != null && now - lastReadAtMs < CACHE_MS) {
      return cached
    }
    val fresh = compute(context, now)
    lastReadAtMs = now
    lastReading = fresh
    return fresh
  }

  private fun compute(context: Context, now: Long): Reading? {
    try {
      val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      if (!prefs.contains(KEY_TS)) {
        if (!isCharging(context)) startWindow(context)
        return null
      }
      val bm = context.getSystemService(BatteryManager::class.java) ?: return cpuFallback()
      val counter = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
      val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
      if (level <= 0) return cpuFallback()

      val baseCounter = prefs.getInt(KEY_COUNTER, -1)
      val baseAppMah = prefs.getFloat(KEY_APP_MAH, -1f)
      val baseLevel = prefs.getInt(KEY_LEVEL, -1)
      val baseTs = prefs.getLong(KEY_TS, 0L)
      val appMahNow = appPowerMah(context)

      // На части телефонов системные счётчики энергии (HealthStats) недоступны —
      // показываем оценку по CPU-нагрузке приложения, чтобы показатель вообще был.
      if (appMahNow <= 0.0) return cpuFallback()
      if (baseAppMah <= 0f) {
        startWindow(context)
        return null
      }
      if (baseTs <= 0L || now - baseTs < 2 * 60_000L) return null

      val levelDrop = (baseLevel - level).coerceAtLeast(0)
      // Полная ёмкость батареи: charge_counter (µА·ч) / уровень заряда.
      var capacityMah = if (counter > 0 && level in 1..100) {
        (counter / 1000.0) / (level / 100.0)
      } else {
        4500.0
      }
      capacityMah = capacityMah.coerceIn(3000.0, 7000.0)

      var usedAppMah = appMahNow - baseAppMah.toDouble()
      if (usedAppMah < 0.0) {
        startWindow(context)
        return null
      }
      // В Android AOSP (BatteryStatsImpl) ключи UidHealthStats.STATS_POWER_* возвращают
      // энергию в миллиампер-миллисекундах (мА·мс), где 1 мА·ч = 3 600 000 мА·мс!
      // Раньше здесь делили только на 1000 и 3.6 (= 3 600 вместо 3 600 000), из-за чего
      // расход завышался в 1000 раз (например, 0.065% превращалось в 65%)!
      if (appMahNow > 50_000.0 || usedAppMah > capacityMah * 0.08) {
        usedAppMah /= 3_600_000.0
      } else if (usedAppMah > capacityMah * 0.03) {
        usedAppMah /= 3_600.0
      }

      // Защита от малых дельт: меньше 0,05 мА·ч — шум, не показываем.
      if (usedAppMah < 0.05) {
        if (counter >= baseCounter || levelDrop <= 0) startWindow(context)
        return null
      }

      val rawPercent = (usedAppMah / capacityMah * 100.0).coerceIn(0.0, 15.0)
      // Расход одного фонового приложения не может превышать фактическое падение заряда всего телефона!
      val maxPossibleByDrop = if (levelDrop > 0) levelDrop.toDouble() else 1.0
      val appPercent = minOf(rawPercent, maxPossibleByDrop).coerceIn(0.0, 12.0)
      val hours = ((now - baseTs) / 3_600_000.0).coerceAtLeast(0.08)
      val mahPerHour = (usedAppMah / hours).coerceIn(0.0, 180.0)
      val pctPerHour = (mahPerHour / capacityMah * 100.0).coerceIn(0.0, 5.0)

      return Reading(
        appPercent = appPercent.roundToInt(),
        mahPerHour = mahPerHour.toFloat(),
        percentPerHour = pctPerHour.toFloat(),
        windowHours = hours.toFloat()
      )
    } catch (_: Exception) {
      return null
    }
  }

  /** Резерв, когда телефон не отдаёт системные счётчики энергии: оценка по CPU-времени. */
  private fun cpuFallback(): Reading? {
    return try {
      val startElapsed = android.os.Process.getStartElapsedRealtime()
      val elapsed = android.os.SystemClock.elapsedRealtime() - startElapsed
      if (elapsed < 2 * 60_000L) return null
      val cpuMs = android.os.Process.getElapsedCpuTime().coerceAtLeast(0L)
      // Физическая оценка: ~120 мА на ядро при полной загрузке. НЕ выдаём сырое
      // cpuMs/elapsed*100 за процент батареи (раньше это давало ложные 78,9%).
      val estimatedMah = (cpuMs / 3_600_000.0) * 120.0
      val pct = ((estimatedMah / 4500.0) * 100.0).coerceIn(0.1, 12.0)
      Reading(
        appPercent = pct.roundToInt(),
        mahPerHour = (estimatedMah / (elapsed / 3_600_000.0)).toFloat(),
        percentPerHour = 0f,
        windowHours = elapsed / 3_600_000f
      )
    } catch (_: Exception) {
      null
    }
  }

  private val powerKeyCache: IntArray by lazy {
    // Через рефлексию: набор STATS_POWER_* отличается между версиями Android,
    // а отсутствующая константа не должна ломать сборку.
    val names = listOf(
      "STATS_POWER_CPU",
      "STATS_POWER_WAKELOCK",
      "STATS_POWER_MOBILE_RADIO",
      "STATS_POWER_WIFI",
      "STATS_POWER_GPS",
      "STATS_POWER_SENSOR",
      "STATS_POWER_CAMERA",
      "STATS_POWER_FLASHLIGHT",
      "STATS_POWER_BLUETOOTH"
    )
    names.mapNotNull { name ->
      try {
        UidHealthStats::class.java.getField(name).getInt(null)
      } catch (_: Exception) {
        null
      }
    }.toIntArray()
  }

  /** Суммарно израсходовано UID'ом приложения, мА·ч (по данным системы). */
  private fun appPowerMah(context: Context): Double {
    return try {
      val mgr = context.getSystemService(Context.SYSTEM_HEALTH_SERVICE) as? SystemHealthManager
        ?: return 0.0
      val stats = mgr.takeMyUidSnapshot() ?: return 0.0
      var total = 0.0
      for (key in powerKeyCache) {
        try {
          // STATS_POWER_* — это measurement-ключи (мА·ч), а не вложенные stats-карты.
          if (stats.hasMeasurement(key)) total += stats.getMeasurement(key).toDouble()
        } catch (_: Exception) {
        }
      }
      total
    } catch (_: Exception) {
      0.0
    }
  }
}
