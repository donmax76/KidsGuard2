package com.example.util

import android.content.Context

/**
 * Минимальный boot-конфиг в Device Protected Storage. При LOCKED_BOOT_COMPLETED
 * (до ввода ПИН-кода) Room ещё недоступен, поэтому роль/childId/режим сети должны
 * читаться из незашифрованного хранилища, чтобы фоновый сервис и тихий сокет
 * стартовали сразу после зарядки/перезагрузки.
 */
object BootPrefs {
  private const val NAME = "kidsguard_boot"
  private const val KEY_ROLE = "role"
  private const val KEY_PERMANENT_ROLE = "permanentHardwareRole"
  private const val KEY_CHILD_ID = "childId"
  private const val KEY_ALLOW_MOBILE = "allowMobileData"
  private const val KEY_FAMILY_ID = "familyId"
  private const val KEY_MASTER_PIN = "masterPin"
  private const val KEY_MASTER_PIN_UPDATED_AT = "masterPinUpdatedAtMs"
  private const val KEY_PAIRING_CODE = "pairingCode"
  private const val KEY_GPS_TRACKING_ENABLED = "gpsTrackingEnabled"
  private const val KEY_NETWORK_LOCATION_ENABLED = "networkLocationEnabled"
  private const val KEY_GEO_CONFIG_UPDATED_AT = "geoConfigUpdatedAtMs"

  data class BootConfig(
    val role: String = "",
    val permanentHardwareRole: String = "",
    val childId: Long = 0L,
    val allowMobileData: Boolean = false,
    val familyId: String = "",
    val masterPin: String = "1234",
    val pairingCode: String = ""
  )

  private fun prefs(context: Context) =
    context.applicationContext.createDeviceProtectedStorageContext().getSharedPreferences(NAME, Context.MODE_PRIVATE)

  fun save(
    context: Context,
    role: String,
    childId: Long,
    allowMobileData: Boolean = false,
    familyId: String = "family_default",
    permanentHardwareRole: String? = null,
    masterPin: String? = null,
    pairingCode: String? = null
  ) {
    try {
      val p = prefs(context)
      val existingPerm = p.getString(KEY_PERMANENT_ROLE, "").orEmpty()
      val resolvedPerm = when {
        !permanentHardwareRole.isNullOrBlank() -> permanentHardwareRole
        existingPerm.isNotBlank() -> existingPerm
        role == "CHILD" || role == "PARENT" -> role
        else -> ""
      }
      val editor = p.edit()
        .putString(KEY_ROLE, role)
        .putLong(KEY_CHILD_ID, childId)
        .putBoolean(KEY_ALLOW_MOBILE, allowMobileData)
        .putString(KEY_FAMILY_ID, familyId)
      if (resolvedPerm.isNotBlank()) {
        editor.putString(KEY_PERMANENT_ROLE, resolvedPerm)
      }
      if (!masterPin.isNullOrBlank()) {
        val existingPin = p.getString(KEY_MASTER_PIN, DEFAULT_PIN)?.trim().orEmpty()
        val resolved = resolvePinForSave(existingPin, masterPin, explicitUserChange = false)
        if (resolved.isNotBlank()) {
          editor.putString(KEY_MASTER_PIN, resolved)
        }
      }
      if (!pairingCode.isNullOrBlank()) {
        editor.putString(KEY_PAIRING_CODE, pairingCode.trim())
      }
      editor.commit()
    } catch (_: Exception) {
    }
  }

  fun savePermanentHardwareRole(
    context: Context,
    hardwareRole: String,
    childId: Long = 0L,
    pairingCode: String? = null
  ) {
    try {
      val editor = prefs(context).edit()
        .putString(KEY_PERMANENT_ROLE, hardwareRole)
        .putString(KEY_ROLE, hardwareRole)
      if (childId > 0L) {
        editor.putLong(KEY_CHILD_ID, childId)
      }
      if (!pairingCode.isNullOrBlank()) {
        editor.putString(KEY_PAIRING_CODE, pairingCode.trim())
      }
      editor.commit()
    } catch (_: Exception) {}
  }

  fun savePairingCode(context: Context, pairingCode: String) {
    val clean = pairingCode.trim()
    if (clean.isBlank()) return
    try {
      prefs(context).edit().putString(KEY_PAIRING_CODE, clean).commit()
    } catch (_: Exception) {}
  }

  fun setAllowMobileData(context: Context?, allow: Boolean) {
    if (context == null) return
    try {
      prefs(context).edit().putBoolean(KEY_ALLOW_MOBILE, allow).commit()
    } catch (_: Exception) {}
  }

  fun getPairingCode(context: Context?): String {
    if (context == null) return ""
    return try {
      prefs(context).getString(KEY_PAIRING_CODE, "")?.trim().orEmpty()
    } catch (_: Exception) {
      ""
    }
  }

  const val DEFAULT_PIN = "1234"
  private const val KEY_PRO95_PIN_LOCKOUT_CLEARED = "pro95PinLockoutCleared"

  /**
   * Pro.95: Единое разрешение авторитетного PIN-кода между Room и BootPrefs.
   * Пользовательский PIN родителя (отличный от "1234", например 8-значный) ВСЕГДА имеет приоритет
   * и никогда не перезаписывается значением по умолчанию "1234".
   */
  fun resolveAuthoritativePin(
    roomMasterPin: String?,
    roomUninstallPin: String? = null,
    bootPrefsPin: String? = null
  ): String {
    val candidates = listOf(roomMasterPin, bootPrefsPin, roomUninstallPin)
      .mapNotNull { raw -> raw?.filter { it.isDigit() }?.takeIf { it.length in 4..8 } }
    return candidates.firstOrNull { it != DEFAULT_PIN }
      ?: candidates.firstOrNull()
      ?: DEFAULT_PIN
  }

  /**
   * Защита от случайного затирания пользовательского PIN значением по умолчанию "1234"
   * при авто-сохранении конфига или синхронизации.
   */
  internal fun resolvePinForSave(
    existingPin: String?,
    incomingPin: String?,
    explicitUserChange: Boolean
  ): String {
    val cleanIncoming = incomingPin?.filter { it.isDigit() }?.takeIf { it.length in 4..8 }.orEmpty()
    val cleanExisting = existingPin?.filter { it.isDigit() }?.takeIf { it.length in 4..8 }.orEmpty()
    if (cleanIncoming.isBlank()) return cleanExisting.ifBlank { DEFAULT_PIN }
    if (explicitUserChange) return cleanIncoming
    if (cleanIncoming == DEFAULT_PIN && cleanExisting.isNotBlank() && cleanExisting != DEFAULT_PIN) {
      return cleanExisting
    }
    return cleanIncoming
  }

  /**
   * Pro.95: Клавиатура PIN НИКОГДА не отправляет ошибочный код автоматически на 4-й цифре
   * (что ломало ввод 8-значных PIN-кодов и приводило к 5-минутной блокировке).
   * Авто-отправка срабатывает ТОЛЬКО при точном совпадении с известным актуальным PIN;
   * иначе пользователь спокойно допечатывает все цифры и нажимает «ОК».
   */
  internal fun shouldAutoSubmitPinDigit(currentInput: String, knownMasterPin: String): Boolean {
    val cleanIn = currentInput.trim()
    val cleanKnown = knownMasterPin.trim()
    return cleanIn.length in 4..8 && cleanKnown.length in 4..8 && cleanIn == cleanKnown
  }

  enum class PinCloudSyncAction {
    NO_OP,
    APPLY_CLOUD,
    PUBLISH_LOCAL
  }

  /**
   * Pro 42: Единое разрешение конфликта между локальным PIN и облачным PIN из Firebase/MQTT.
   * Гарантирует, что свежеустановленный второй родитель (с локальным "1234") мгновенно подтягивает
   * реальный семейный PIN, а при смене PIN на одном устройстве новое значение (по timestamp)
   * побеждает старое на всех телефонах (родители + ребёнок).
   */
  fun resolveCloudMasterPinSync(
    localPin: String?,
    localUpdatedAtMs: Long,
    cloudPin: String?,
    cloudUpdatedAtMs: Long
  ): PinCloudSyncAction {
    val cleanLocal = localPin?.filter { it.isDigit() }?.takeIf { it.length in 4..8 } ?: DEFAULT_PIN
    val cleanCloud = cloudPin?.filter { it.isDigit() }?.takeIf { it.length in 4..8 }.orEmpty()
    val localTs = localUpdatedAtMs.coerceAtLeast(0L)
    val cloudTs = cloudUpdatedAtMs.coerceAtLeast(0L)

    if (cleanCloud.isBlank()) {
      return if (cleanLocal != DEFAULT_PIN) PinCloudSyncAction.PUBLISH_LOCAL else PinCloudSyncAction.NO_OP
    }
    if (cleanCloud == cleanLocal) {
      return PinCloudSyncAction.NO_OP
    }
    // Свежеустановленный телефон с "1234" ВСЕГДА принимает реальный семейный PIN из облака
    if (cleanLocal == DEFAULT_PIN && cleanCloud != DEFAULT_PIN) {
      return PinCloudSyncAction.APPLY_CLOUD
    }
    // Облачный "1234" НЕ перезаписывает кастомный PIN, если только не было более новой явной смены
    if (cleanCloud == DEFAULT_PIN && cleanLocal != DEFAULT_PIN) {
      return if (cloudTs > 0L && localTs > 0L && cloudTs > localTs) {
        PinCloudSyncAction.APPLY_CLOUD
      } else {
        PinCloudSyncAction.PUBLISH_LOCAL
      }
    }
    // Оба PIN кастомные и различаются — побеждает более свежий timestamp
    return when {
      cloudTs > localTs -> PinCloudSyncAction.APPLY_CLOUD
      localTs > cloudTs -> PinCloudSyncAction.PUBLISH_LOCAL
      else -> PinCloudSyncAction.APPLY_CLOUD
    }
  }

  fun saveMasterPin(context: Context, pin: String, explicitUserChange: Boolean = false) {
    saveMasterPinWithTimestamp(
      context = context,
      pin = pin,
      updatedAtMs = if (explicitUserChange) System.currentTimeMillis() else 0L,
      explicitUserChange = explicitUserChange
    )
  }

  fun saveMasterPinWithTimestamp(
    context: Context,
    pin: String,
    updatedAtMs: Long,
    explicitUserChange: Boolean = false
  ) {
    val clean = pin.filter { it.isDigit() }
    if (clean.length !in 4..8) return
    try {
      val p = prefs(context)
      val existing = p.getString(KEY_MASTER_PIN, DEFAULT_PIN)
      val resolved = resolvePinForSave(existing, clean, explicitUserChange)
      val prevTs = p.getLong(KEY_MASTER_PIN_UPDATED_AT, 0L)
      val editor = p.edit().putString(KEY_MASTER_PIN, resolved)
      if (updatedAtMs > 0L && (explicitUserChange || updatedAtMs > prevTs || resolved != existing)) {
        editor.putLong(KEY_MASTER_PIN_UPDATED_AT, updatedAtMs)
      }
      editor.commit()
    } catch (_: Exception) {}
  }

  fun getMasterPinUpdatedAtMs(context: Context): Long {
    return try {
      prefs(context).getLong(KEY_MASTER_PIN_UPDATED_AT, 0L).coerceAtLeast(0L)
    } catch (_: Exception) {
      0L
    }
  }

  fun getMasterPin(context: Context): String {
    return try {
      prefs(context).getString(KEY_MASTER_PIN, DEFAULT_PIN)?.filter { it.isDigit() }?.takeIf { it.length in 4..8 }
        ?: DEFAULT_PIN
    } catch (_: Exception) {
      DEFAULT_PIN
    }
  }

  /**
   * Pro.95: Однократно снимает застрявшую 5-минутную блокировку ввода PIN после обновления
   * (вызванную ранней авто-отправкой 4 цифр в Pro.94 при вводе 8-значного PIN).
   */
  fun clearStalePro95PinLockoutOnce(context: Context?) {
    if (context == null) return
    try {
      val p = prefs(context)
      if (!p.getBoolean(KEY_PRO95_PIN_LOCKOUT_CLEARED, false)) {
        p.edit()
          .putBoolean(KEY_PRO95_PIN_LOCKOUT_CLEARED, true)
          .putInt(KEY_PIN_FAIL_COUNT, 0)
          .putLong(KEY_PIN_LOCKED_UNTIL, 0L)
          .commit()
      }
    } catch (_: Exception) {}
  }

  private const val KEY_BLOCKED_PACKAGES = "blockedPackagesSet"
  private const val KEY_BLOCKED_PACKAGES_CSV = "blockedPackagesCsv"
  private const val KEY_BLOCKED_DOMAINS_CSV = "blockedDomainsCsv"
  private const val KEY_APP_LIMITS_JSON = "appLimitsJson"
  private const val KEY_TEMP_APP_ALLOW_JSON = "tempAppAllowUntilJson"
  private const val KEY_APP_USED_MINUTES_JSON = "appUsedMinutesTodayJson"
  private const val KEY_APP_USED_DATE_ISO = "appUsedMinutesDateIso"
  private const val KEY_DAILY_SCREEN_LIMIT_MIN = "dailyScreenLimitMinutes"
  private const val KEY_DAILY_SCREEN_USED_MIN = "dailyScreenUsedMinutesToday"
  private const val KEY_DAILY_SCREEN_USED_DATE_ISO = "dailyScreenUsedDateIso"
  private const val KEY_LAST_OFFLINE_SINCE_MS = "lastOfflineSinceMs"
  private const val KEY_POLICY_UPDATED_AT = "policyUpdatedAtMs"
  private const val KEY_AUTO_UPDATE_GRANTED = "autoUpdateGranted"
  private const val KEY_LIVE_STREAM_GRANTED = "liveStreamGranted"
  private const val KEY_USAGE_DATE_ISO = "usageDateIso"
  private const val KEY_DEVICE_LOCKED = "deviceLocked"
  private const val KEY_DEVICE_LOCK_REASON = "deviceLockReason"
  private const val KEY_DEVICE_LOCK_UPDATED_AT = "deviceLockUpdatedAtMs"
  private const val KEY_DEVICE_LOCK_UPDATED_BY = "deviceLockUpdatedByRole"
  private const val KEY_PROTECT_SETTINGS = "protectSettings"
  private const val KEY_ALLOW_LOCAL_PIN_UNLOCK = "allowLocalPinUnlock"
  private const val KEY_PIN_FAIL_COUNT = "pinFailCount"
  private const val KEY_PIN_LOCKED_UNTIL = "pinLockedUntilMs"
  private const val KEY_PARENT_APP_RULES_JSON = "parentAppBlockOverridesJson"

  const val MAX_PIN_ATTEMPTS = 5
  const val PIN_LOCKOUT_DURATION_MS = 5L * 60L * 1000L // 5 minutes
  internal const val EXPLICIT_APP_BLOCK_GRACE_MS = 120_000L
  internal const val PARENT_APP_OVERRIDE_TTL_MS = 24L * 3600_000L

  @Volatile
  private var cachedBlockedSet: Set<String>? = null

  private val explicitAppBlockDecisions = java.util.concurrent.ConcurrentHashMap<String, Pair<Boolean, Long>>()

  @Volatile
  private var cachedBlockedDomainsSet: Set<String>? = null

  @Volatile
  private var cachedDeviceLocked: Boolean? = null

  @Volatile
  private var cachedDeviceLockUpdatedAtMs: Long = 0L

  @Volatile
  private var cachedDeviceLockUpdatedByRole: String? = null

  fun saveDeviceLockState(
    context: Context?,
    isLocked: Boolean,
    reason: String? = null,
    updatedAtMs: Long = System.currentTimeMillis(),
    updatedByRole: String = "SYSTEM"
  ) {
    if (context == null) return
    val cleanRole = when (updatedByRole.trim().uppercase()) {
      "PARENT", "CHILD" -> updatedByRole.trim().uppercase()
      else -> "SYSTEM"
    }
    try {
      cachedDeviceLocked = isLocked
      cachedDeviceLockUpdatedAtMs = updatedAtMs
      cachedDeviceLockUpdatedByRole = cleanRole
      val editor = prefs(context).edit()
        .putBoolean(KEY_DEVICE_LOCKED, isLocked)
        .putLong(KEY_DEVICE_LOCK_UPDATED_AT, updatedAtMs)
        .putString(KEY_DEVICE_LOCK_UPDATED_BY, cleanRole)
      if (!reason.isNullOrBlank()) {
        editor.putString(KEY_DEVICE_LOCK_REASON, reason.trim())
      }
      editor.commit()
    } catch (_: Exception) {}
  }

  fun isDeviceLocked(context: Context?): Boolean {
    cachedDeviceLocked?.let { return it }
    if (context == null) return false
    return try {
      val v = prefs(context).getBoolean(KEY_DEVICE_LOCKED, false)
      cachedDeviceLocked = v
      v
    } catch (_: Exception) {
      false
    }
  }

  fun getDeviceLockReason(context: Context?): String {
    if (context == null) return "Экран заблокирован родительским контролем KidsGuard"
    return try {
      prefs(context).getString(KEY_DEVICE_LOCK_REASON, "")
        ?.takeIf { it.isNotBlank() }
        ?: "Экран заблокирован родительским контролем KidsGuard"
    } catch (_: Exception) {
      "Экран заблокирован родительским контролем KidsGuard"
    }
  }

  fun getDeviceLockUpdatedAtMs(context: Context?): Long {
    if (cachedDeviceLockUpdatedAtMs > 0L) return cachedDeviceLockUpdatedAtMs
    if (context == null) return 0L
    return try {
      val v = prefs(context).getLong(KEY_DEVICE_LOCK_UPDATED_AT, 0L)
      cachedDeviceLockUpdatedAtMs = v
      v
    } catch (_: Exception) {
      0L
    }
  }

  fun getDeviceLockUpdatedByRole(context: Context?): String {
    cachedDeviceLockUpdatedByRole?.let { return it }
    if (context == null) return "SYSTEM"
    return try {
      val raw = prefs(context).getString(KEY_DEVICE_LOCK_UPDATED_BY, "SYSTEM").orEmpty().uppercase()
      val clean = if (raw == "PARENT" || raw == "CHILD") raw else "SYSTEM"
      cachedDeviceLockUpdatedByRole = clean
      clean
    } catch (_: Exception) {
      "SYSTEM"
    }
  }

  fun setGpsTrackingEnabled(context: Context?, enabled: Boolean, updatedAtMs: Long = System.currentTimeMillis()) {
    if (context == null) return
    try {
      prefs(context).edit()
        .putBoolean(KEY_GPS_TRACKING_ENABLED, enabled)
        .putLong(KEY_GEO_CONFIG_UPDATED_AT, updatedAtMs)
        .commit()
    } catch (_: Exception) {}
  }

  fun isGpsTrackingEnabled(context: Context?): Boolean {
    if (context == null) return false
    return try {
      prefs(context).getBoolean(KEY_GPS_TRACKING_ENABLED, false)
    } catch (_: Exception) {
      false
    }
  }

  fun setNetworkLocationEnabled(context: Context?, enabled: Boolean, updatedAtMs: Long = System.currentTimeMillis()) {
    if (context == null) return
    try {
      prefs(context).edit()
        .putBoolean(KEY_NETWORK_LOCATION_ENABLED, enabled)
        .putLong(KEY_GEO_CONFIG_UPDATED_AT, updatedAtMs)
        .commit()
    } catch (_: Exception) {}
  }

  fun isNetworkLocationEnabled(context: Context?): Boolean {
    if (context == null) return true
    return try {
      prefs(context).getBoolean(KEY_NETWORK_LOCATION_ENABLED, true)
    } catch (_: Exception) {
      true
    }
  }

  fun getGeoConfigUpdatedAtMs(context: Context?): Long {
    if (context == null) return 0L
    return try {
      prefs(context).getLong(KEY_GEO_CONFIG_UPDATED_AT, 0L)
    } catch (_: Exception) {
      0L
    }
  }

  fun setProtectSettingsEnabled(context: Context?, enabled: Boolean) {
    if (context == null) return
    try {
      prefs(context).edit().putBoolean(KEY_PROTECT_SETTINGS, enabled).commit()
    } catch (_: Exception) {}
  }

  fun isProtectSettingsEnabled(context: Context?): Boolean {
    if (context == null) return true
    return try {
      prefs(context).getBoolean(KEY_PROTECT_SETTINGS, true)
    } catch (_: Exception) {
      true
    }
  }

  fun setAllowLocalPinUnlock(context: Context?, allowed: Boolean) {
    if (context == null) return
    try {
      prefs(context).edit().putBoolean(KEY_ALLOW_LOCAL_PIN_UNLOCK, allowed).commit()
    } catch (_: Exception) {}
  }

  fun isAllowLocalPinUnlock(context: Context?): Boolean {
    if (context == null) return true
    return try {
      prefs(context).getBoolean(KEY_ALLOW_LOCAL_PIN_UNLOCK, true)
    } catch (_: Exception) {
      true
    }
  }

  fun getPinLockoutRemainingMs(context: Context?): Long {
    if (context == null) return 0L
    return try {
      val until = prefs(context).getLong(KEY_PIN_LOCKED_UNTIL, 0L)
      val now = System.currentTimeMillis()
      // Guard against child rolling system clock far backwards to cheat lockout
      if (until > now + PIN_LOCKOUT_DURATION_MS + 60_000L) {
        val clamped = now + PIN_LOCKOUT_DURATION_MS
        prefs(context).edit().putLong(KEY_PIN_LOCKED_UNTIL, clamped).commit()
        return PIN_LOCKOUT_DURATION_MS
      }
      (until - now).coerceAtLeast(0L)
    } catch (_: Exception) {
      0L
    }
  }

  /**
   * Записывает неудачную попытку ввода PIN. После MAX_PIN_ATTEMPTS блокирует ввод на 5 минут
   * (сохраняется в Device Protected Storage и не сбрасывается перезагрузкой).
   * @return Pair(remainingAttemptsBeforeLockout, lockoutRemainingMs)
   */
  fun recordFailedPinAttempt(context: Context?): Pair<Int, Long> {
    if (context == null) return Pair(0, 0L)
    return try {
      val p = prefs(context)
      val now = System.currentTimeMillis()
      val existingLockout = getPinLockoutRemainingMs(context)
      if (existingLockout > 0L) {
        return Pair(0, existingLockout)
      }
      val newCount = p.getInt(KEY_PIN_FAIL_COUNT, 0) + 1
      if (newCount >= MAX_PIN_ATTEMPTS) {
        val lockedUntil = now + PIN_LOCKOUT_DURATION_MS
        p.edit()
          .putInt(KEY_PIN_FAIL_COUNT, 0)
          .putLong(KEY_PIN_LOCKED_UNTIL, lockedUntil)
          .commit()
        Pair(0, PIN_LOCKOUT_DURATION_MS)
      } else {
        p.edit().putInt(KEY_PIN_FAIL_COUNT, newCount).commit()
        Pair(MAX_PIN_ATTEMPTS - newCount, 0L)
      }
    } catch (_: Exception) {
      Pair(1, 0L)
    }
  }

  fun resetPinFailures(context: Context?) {
    if (context == null) return
    try {
      prefs(context).edit()
        .putInt(KEY_PIN_FAIL_COUNT, 0)
        .putLong(KEY_PIN_LOCKED_UNTIL, 0L)
        .commit()
    } catch (_: Exception) {}
  }

  fun normalizeDomain(raw: String?): String {
    return raw.orEmpty()
      .trim()
      .lowercase()
      .removePrefix("https://")
      .removePrefix("http://")
      .removePrefix("www.")
      .substringBefore("/")
      .substringBefore("?")
      .substringBefore("#")
      .trimEnd('.')
      .trim()
  }

  fun saveBlockedDomain(context: Context?, domain: String, isBlocked: Boolean) {
    if (context == null) return
    val cleanDomain = normalizeDomain(domain)
    if (cleanDomain.isBlank() || !cleanDomain.contains(".")) return
    try {
      val current = getBlockedDomains(context).toMutableSet()
      val changed = if (isBlocked) current.add(cleanDomain) else current.remove(cleanDomain)
      cachedBlockedDomainsSet = current.toSet()
      if (changed) {
        prefs(context).edit()
          .putString(KEY_BLOCKED_DOMAINS_CSV, current.joinToString("|"))
          .commit()
      }
    } catch (_: Exception) {}
  }

  fun getBlockedDomains(context: Context?): Set<String> {
    cachedBlockedDomainsSet?.let { return it }
    if (context == null) return emptySet()
    return try {
      val set = prefs(context).getString(KEY_BLOCKED_DOMAINS_CSV, "")
        .orEmpty()
        .split("|")
        .map { normalizeDomain(it) }
        .filter { it.isNotBlank() && it.contains(".") }
        .toSet()
      cachedBlockedDomainsSet = set
      set
    } catch (_: Exception) {
      emptySet()
    }
  }

  fun setAutoUpdateGranted(context: Context?, granted: Boolean) {
    if (context == null) return
    try {
      prefs(context).edit().putBoolean(KEY_AUTO_UPDATE_GRANTED, granted).commit()
    } catch (_: Exception) {}
  }

  fun isAutoUpdateGranted(context: Context?): Boolean {
    if (context == null) return false
    return try {
      prefs(context).getBoolean(KEY_AUTO_UPDATE_GRANTED, false)
    } catch (_: Exception) {
      false
    }
  }

  fun setLiveStreamGranted(context: Context?, granted: Boolean) {
    if (context == null) return
    try {
      prefs(context).edit().putBoolean(KEY_LIVE_STREAM_GRANTED, granted).commit()
    } catch (_: Exception) {}
  }

  fun isLiveStreamGranted(context: Context?): Boolean {
    if (context == null) return false
    return try {
      prefs(context).getBoolean(KEY_LIVE_STREAM_GRANTED, false)
    } catch (_: Exception) {
      false
    }
  }

  fun getUsageDateIso(context: Context?): String {
    if (context == null) return ""
    return try {
      prefs(context).getString(KEY_USAGE_DATE_ISO, "")?.trim().orEmpty()
    } catch (_: Exception) {
      ""
    }
  }

  fun setUsageDateIso(context: Context?, dateIso: String) {
    if (context == null || dateIso.isBlank()) return
    try {
      prefs(context).edit().putString(KEY_USAGE_DATE_ISO, dateIso.trim()).commit()
    } catch (_: Exception) {}
  }

  fun saveAppLimit(context: Context?, packageName: String, limitMinutes: Int) {
    if (context == null) return
    val cleanPkg = packageName.trim().lowercase()
    if (cleanPkg.isBlank() || cleanPkg.contains("kidsguard")) return
    try {
      val current = getAppLimitsMap(context).toMutableMap()
      if (limitMinutes > 0) {
        current[cleanPkg] = limitMinutes
      } else {
        current.remove(cleanPkg)
      }
      val json = org.json.JSONObject()
      for ((k, v) in current) {
        json.put(k, v)
      }
      prefs(context).edit().putString(KEY_APP_LIMITS_JSON, json.toString()).commit()
    } catch (_: Exception) {}
  }

  fun getAppLimitsMap(context: Context?): Map<String, Int> {
    if (context == null) return emptyMap()
    return try {
      val raw = prefs(context).getString(KEY_APP_LIMITS_JSON, "")?.trim().orEmpty()
      if (raw.isBlank()) return emptyMap()
      val json = org.json.JSONObject(raw)
      val map = mutableMapOf<String, Int>()
      val keys = json.keys()
      while (keys.hasNext()) {
        val k = keys.next().trim().lowercase()
        val v = json.optInt(k, 0)
        if (k.isNotBlank() && !k.contains("kidsguard") && v > 0) {
          map[k] = v
        }
      }
      map
    } catch (_: Exception) {
      emptyMap()
    }
  }

  // Pro 39: Разовое временное разрешение для конкретного приложения (packageName -> untilMs).
  // Не меняет постоянный дневной лимит и не снимает постоянную блокировку — после истечения обнуляется автоматически.
  private val oneTimeAppAllowMemoryCache = java.util.concurrent.ConcurrentHashMap<String, Long>()
  @Volatile
  private var oneTimeAppAllowLoadedFromDisk = false

  internal fun computeOneTimeAppAllowUntilMs(
    minutes: Int,
    nowMs: Long = System.currentTimeMillis(),
    maxMinutes: Int = 240
  ): Long {
    val safeMin = minutes.coerceIn(0, maxMinutes)
    return if (safeMin <= 0) 0L else nowMs + safeMin * 60_000L
  }

  internal fun isOneTimeAppAllowActive(
    untilMs: Long,
    nowMs: Long = System.currentTimeMillis()
  ): Boolean = untilMs > 0L && nowMs <= untilMs

  internal fun remainingOneTimeAppAllowMinutes(
    untilMs: Long,
    nowMs: Long = System.currentTimeMillis()
  ): Int {
    if (untilMs <= nowMs) return 0
    return kotlin.math.ceil((untilMs - nowMs).toDouble() / 60_000.0).toInt().coerceAtLeast(1)
  }

  private fun ensureOneTimeAppAllowLoaded(context: Context?) {
    if (context == null || oneTimeAppAllowLoadedFromDisk) return
    oneTimeAppAllowLoadedFromDisk = true
    try {
      val raw = prefs(context).getString(KEY_TEMP_APP_ALLOW_JSON, "")?.trim().orEmpty()
      if (raw.isBlank()) return
      val json = org.json.JSONObject(raw)
      val keys = json.keys()
      while (keys.hasNext()) {
        val k = keys.next().trim().lowercase()
        val v = json.optLong(k, 0L)
        if (k.isNotBlank() && !k.contains("kidsguard") && v > 0L) {
          oneTimeAppAllowMemoryCache[k] = v
        }
      }
    } catch (_: Exception) {}
  }

  private fun persistOneTimeAppAllowCache(context: Context?) {
    if (context == null) return
    try {
      val json = org.json.JSONObject()
      for ((k, v) in oneTimeAppAllowMemoryCache) {
        if (v > 0L) json.put(k, v)
      }
      prefs(context).edit().putString(KEY_TEMP_APP_ALLOW_JSON, json.toString()).commit()
    } catch (_: Exception) {}
  }

  fun saveOneTimeAppAllow(
    context: Context?,
    packageName: String,
    untilMs: Long,
    nowMs: Long = System.currentTimeMillis()
  ) {
    val cleanPkg = packageName.trim().lowercase()
    if (cleanPkg.isBlank() || cleanPkg.contains("kidsguard")) return
    ensureOneTimeAppAllowLoaded(context)
    if (isOneTimeAppAllowActive(untilMs, nowMs)) {
      oneTimeAppAllowMemoryCache[cleanPkg] = untilMs
    } else {
      oneTimeAppAllowMemoryCache.remove(cleanPkg)
    }
    persistOneTimeAppAllowCache(context)
  }

  fun clearOneTimeAppAllow(context: Context?, packageName: String) {
    saveOneTimeAppAllow(context, packageName, 0L)
  }

  fun getOneTimeAppAllowUntilMs(
    context: Context?,
    packageName: String,
    nowMs: Long = System.currentTimeMillis()
  ): Long {
    val cleanPkg = packageName.trim().lowercase()
    if (cleanPkg.isBlank()) return 0L
    ensureOneTimeAppAllowLoaded(context)
    val until = oneTimeAppAllowMemoryCache[cleanPkg] ?: return 0L
    if (isOneTimeAppAllowActive(until, nowMs)) return until
    oneTimeAppAllowMemoryCache.remove(cleanPkg)
    persistOneTimeAppAllowCache(context)
    return 0L
  }

  fun getActiveOneTimeAppAllowMap(
    context: Context?,
    nowMs: Long = System.currentTimeMillis()
  ): Map<String, Long> {
    ensureOneTimeAppAllowLoaded(context)
    var removedAny = false
    val active = LinkedHashMap<String, Long>()
    for ((k, v) in oneTimeAppAllowMemoryCache.entries.toList()) {
      if (isOneTimeAppAllowActive(v, nowMs)) {
        active[k] = v
      } else {
        oneTimeAppAllowMemoryCache.remove(k)
        removedAny = true
      }
    }
    if (removedAny) persistOneTimeAppAllowCache(context)
    return active
  }

  /**
   * Удаляет истёкшие разовые разрешения и возвращает список пакетов, чьё разовое время только что закончилось.
   */
  fun pruneExpiredOneTimeAppAllows(
    context: Context?,
    nowMs: Long = System.currentTimeMillis()
  ): List<String> {
    ensureOneTimeAppAllowLoaded(context)
    val expired = mutableListOf<String>()
    for ((k, v) in oneTimeAppAllowMemoryCache.entries.toList()) {
      if (!isOneTimeAppAllowActive(v, nowMs)) {
        if (oneTimeAppAllowMemoryCache.remove(k, v)) {
          expired.add(k)
        }
      }
    }
    if (expired.isNotEmpty()) {
      persistOneTimeAppAllowCache(context)
    }
    return expired
  }

  /**
   * Pro 26: Автономное хранение общего дневного лимита экрана в Device Protected Storage
   * (переживает отсутствие интернета, перезагрузку и выгрузку процесса LMK).
   */
  fun saveDailyScreenLimitMinutes(context: Context?, limitMinutes: Int) {
    if (context == null) return
    try {
      prefs(context).edit()
        .putInt(KEY_DAILY_SCREEN_LIMIT_MIN, limitMinutes.coerceAtLeast(0))
        .putLong(KEY_POLICY_UPDATED_AT, System.currentTimeMillis())
        .commit()
    } catch (_: Exception) {}
  }

  fun getDailyScreenLimitMinutes(context: Context?): Int {
    if (context == null) return 0
    return try {
      prefs(context).getInt(KEY_DAILY_SCREEN_LIMIT_MIN, 0).coerceAtLeast(0)
    } catch (_: Exception) {
      0
    }
  }

  /**
   * Pro 26: Неснижаемый суточный счётчик использованных минут по каждому приложению (сброс строго в 00:00).
   * Гарантирует, что при перезапуске процесса, потере сети или сбросе системного кэша UsageStats
   * накопленные минуты за сегодня НЕ обнуляются!
   */
  fun getAppUsedMinutesTodayMap(context: Context?, currentDateIso: String): Map<String, Int> {
    if (context == null || currentDateIso.isBlank()) return emptyMap()
    return try {
      val p = prefs(context)
      val savedDate = p.getString(KEY_APP_USED_DATE_ISO, "")?.trim().orEmpty()
      if (savedDate != currentDateIso.trim()) return emptyMap()
      val raw = p.getString(KEY_APP_USED_MINUTES_JSON, "")?.trim().orEmpty()
      if (raw.isBlank()) return emptyMap()
      val json = org.json.JSONObject(raw)
      val map = mutableMapOf<String, Int>()
      val keys = json.keys()
      while (keys.hasNext()) {
        val k = keys.next().trim().lowercase()
        val v = json.optInt(k, 0)
        if (k.isNotBlank() && v > 0) {
          map[k] = v
        }
      }
      map
    } catch (_: Exception) {
      emptyMap()
    }
  }

  fun saveAppUsedMinutesTodayMap(context: Context?, currentDateIso: String, usedMap: Map<String, Int>) {
    if (context == null || currentDateIso.isBlank()) return
    try {
      val cleanDate = currentDateIso.trim()
      val existing = getAppUsedMinutesTodayMap(context, cleanDate).toMutableMap()
      for ((k, v) in usedMap) {
        val pkgLow = k.trim().lowercase()
        if (pkgLow.isNotBlank() && v > 0) {
          existing[pkgLow] = maxOf(existing[pkgLow] ?: 0, v)
        }
      }
      val json = org.json.JSONObject()
      for ((k, v) in existing) {
        if (v > 0) json.put(k, v)
      }
      prefs(context).edit()
        .putString(KEY_APP_USED_DATE_ISO, cleanDate)
        .putString(KEY_APP_USED_MINUTES_JSON, json.toString())
        .commit()
    } catch (_: Exception) {}
  }

  fun mergeAppUsedMinutesToday(context: Context?, currentDateIso: String, packageName: String, usedMinutes: Int): Int {
    if (context == null || currentDateIso.isBlank()) return usedMinutes.coerceAtLeast(0)
    val pkgLow = packageName.trim().lowercase()
    if (pkgLow.isBlank()) return usedMinutes.coerceAtLeast(0)
    val cleanDate = currentDateIso.trim()
    val existing = getAppUsedMinutesTodayMap(context, cleanDate)
    val merged = maxOf(existing[pkgLow] ?: 0, usedMinutes.coerceAtLeast(0))
    if (merged > (existing[pkgLow] ?: 0)) {
      saveAppUsedMinutesTodayMap(context, cleanDate, mapOf(pkgLow to merged))
    }
    return merged
  }

  fun getDailyScreenUsedMinutesToday(context: Context?, currentDateIso: String): Int {
    if (context == null || currentDateIso.isBlank()) return 0
    return try {
      val p = prefs(context)
      val savedDate = p.getString(KEY_DAILY_SCREEN_USED_DATE_ISO, "")?.trim().orEmpty()
      if (savedDate != currentDateIso.trim()) 0
      else p.getInt(KEY_DAILY_SCREEN_USED_MIN, 0).coerceAtLeast(0)
    } catch (_: Exception) {
      0
    }
  }

  fun saveDailyScreenUsedMinutesToday(context: Context?, currentDateIso: String, usedMinutes: Int): Int {
    if (context == null || currentDateIso.isBlank()) return usedMinutes.coerceAtLeast(0)
    val cleanDate = currentDateIso.trim()
    val prev = getDailyScreenUsedMinutesToday(context, cleanDate)
    val merged = maxOf(prev, usedMinutes.coerceAtLeast(0))
    try {
      prefs(context).edit()
        .putString(KEY_DAILY_SCREEN_USED_DATE_ISO, cleanDate)
        .putInt(KEY_DAILY_SCREEN_USED_MIN, merged)
        .commit()
    } catch (_: Exception) {}
    return merged
  }

  fun clearDailyUsageForNewDay(context: Context?, newDateIso: String) {
    if (context == null || newDateIso.isBlank()) return
    try {
      val cleanDate = newDateIso.trim()
      prefs(context).edit()
        .putString(KEY_USAGE_DATE_ISO, cleanDate)
        .putString(KEY_APP_USED_DATE_ISO, cleanDate)
        .putString(KEY_APP_USED_MINUTES_JSON, "{}")
        .putString(KEY_DAILY_SCREEN_USED_DATE_ISO, cleanDate)
        .putInt(KEY_DAILY_SCREEN_USED_MIN, 0)
        .commit()
    } catch (_: Exception) {}
  }

  fun markOfflineGapStartedIfNeeded(context: Context?, nowMs: Long = System.currentTimeMillis()) {
    if (context == null) return
    try {
      val p = prefs(context)
      if (p.getLong(KEY_LAST_OFFLINE_SINCE_MS, 0L) <= 0L) {
        p.edit().putLong(KEY_LAST_OFFLINE_SINCE_MS, nowMs).commit()
      }
    } catch (_: Exception) {}
  }

  fun consumeOfflineGapDurationMs(context: Context?, nowMs: Long = System.currentTimeMillis()): Long {
    if (context == null) return 0L
    return try {
      val p = prefs(context)
      val since = p.getLong(KEY_LAST_OFFLINE_SINCE_MS, 0L)
      if (since > 0L) {
        p.edit().putLong(KEY_LAST_OFFLINE_SINCE_MS, 0L).commit()
        (nowMs - since).coerceAtLeast(0L)
      } else 0L
    } catch (_: Exception) {
      0L
    }
  }

  /**
   * Pro 26: Авторитетный приоритет флага 4G на телефоне ребёнка — BootPrefs ВСЕГДА главнее
   * устаревшей записи Room при старте служб (Room меняется только по явной команде родителя).
   */
  internal fun resolveAuthoritativeChildAllowMobileData(
    bootPrefsAllowMobile: Boolean,
    migratedForceEnableNow: Boolean = false
  ): Boolean {
    return if (migratedForceEnableNow) true else bootPrefsAllowMobile
  }

  enum class AutonomousRestrictionReason {
    BLOCKED,
    APP_LIMIT,
    DAILY_SCREEN_LIMIT
  }

  /**
   * Pro 26: Единое автономное решение о блокировке приложения (работает 100% без сети!).
   * Возвращает: AutonomousRestrictionReason (BLOCKED / APP_LIMIT / DAILY_SCREEN_LIMIT) или null (разрешено).
   */
  internal fun evaluateAutonomousAppRestriction(
    isAppBlocked: Boolean,
    appLimitMinutes: Int,
    appUsedMinutesToday: Int,
    dailyScreenLimitMinutes: Int,
    dailyScreenUsedMinutesToday: Int,
    isTemporarilyUnlockedByPin: Boolean
  ): AutonomousRestrictionReason? {
    if (isTemporarilyUnlockedByPin) return null
    if (isAppBlocked) return AutonomousRestrictionReason.BLOCKED
    if (appLimitMinutes > 0 && appUsedMinutesToday >= appLimitMinutes) return AutonomousRestrictionReason.APP_LIMIT
    if (dailyScreenLimitMinutes > 0 && dailyScreenUsedMinutesToday >= dailyScreenLimitMinutes) return AutonomousRestrictionReason.DAILY_SCREEN_LIMIT
    return null
  }

  fun getPolicyUpdatedAtMs(context: Context?): Long {
    if (context == null) return 0L
    return try {
      prefs(context).getLong(KEY_POLICY_UPDATED_AT, 0L)
    } catch (_: Exception) {
      0L
    }
  }

  /**
   * Применяет полный авторитетный чёрный список, лимиты, блокировку экрана и настройки защиты от родителей (PARENT_POLICY_SYNC).
   * Сохраняется в DeviceProtectedStorage (в надёжной CSV-строке и в ОЗУ) и никогда не теряется при рестарте телефона.
   */
  fun applyAuthoritativeParentPolicy(
    context: Context?,
    blockedPackages: Set<String>,
    limitsMap: Map<String, Int>,
    policyTimestampMs: Long = System.currentTimeMillis(),
    isDeviceLocked: Boolean? = null,
    lockReason: String? = null,
    protectSettings: Boolean? = null,
    allowLocalPinUnlock: Boolean? = null,
    masterPin: String? = null,
    a11yTamperShield: Boolean? = null,
    dohBlockEnabled: Boolean? = null,
    shadeGuardEnabled: Boolean? = null,
    dnsFilterEnabled: Boolean? = null,
    dailyScreenLimitMinutes: Int? = null
  ) {
    if (context == null) return
    try {
      val cleanBlocked = blockedPackages
        .map { it.trim().lowercase() }
        .filter { it.isNotBlank() && !it.contains("kidsguard") }
        .toSet()
      val prevBlocked = cachedBlockedSet ?: emptySet()
      val nowApplyMs = System.currentTimeMillis()
      for (pkg in cleanBlocked) {
        explicitAppBlockDecisions[pkg] = Pair(true, nowApplyMs)
      }
      for (pkg in prevBlocked) {
        if (pkg !in cleanBlocked) {
          explicitAppBlockDecisions[pkg] = Pair(false, nowApplyMs)
        }
      }
      cachedBlockedSet = cleanBlocked
      val json = org.json.JSONObject()
      for ((k, v) in limitsMap) {
        val cleanK = k.trim().lowercase()
        if (cleanK.isNotBlank() && !cleanK.contains("kidsguard") && v > 0) {
          json.put(cleanK, v)
        }
      }
      val editor = prefs(context).edit()
        .remove(KEY_BLOCKED_PACKAGES)
        .putString(KEY_BLOCKED_PACKAGES_CSV, cleanBlocked.joinToString("|"))
        .putString(KEY_APP_LIMITS_JSON, json.toString())
        .putLong(KEY_POLICY_UPDATED_AT, policyTimestampMs)
      if (isDeviceLocked != null) {
        cachedDeviceLocked = isDeviceLocked
        cachedDeviceLockUpdatedAtMs = policyTimestampMs
        cachedDeviceLockUpdatedByRole = "PARENT"
        editor.putBoolean(KEY_DEVICE_LOCKED, isDeviceLocked)
        editor.putLong(KEY_DEVICE_LOCK_UPDATED_AT, policyTimestampMs)
        editor.putString(KEY_DEVICE_LOCK_UPDATED_BY, "PARENT")
        if (!lockReason.isNullOrBlank()) {
          editor.putString(KEY_DEVICE_LOCK_REASON, lockReason.trim())
        }
      }
      if (protectSettings != null) {
        editor.putBoolean(KEY_PROTECT_SETTINGS, protectSettings)
      }
      if (allowLocalPinUnlock != null) {
        editor.putBoolean(KEY_ALLOW_LOCAL_PIN_UNLOCK, allowLocalPinUnlock)
      }
      if (a11yTamperShield != null) {
        editor.putBoolean("a11y_tamper_shield_enabled", a11yTamperShield)
      }
      if (dohBlockEnabled != null) {
        editor.putBoolean("doh_block_enabled", dohBlockEnabled)
      }
      if (shadeGuardEnabled != null) {
        editor.putBoolean("shade_guard_enabled", shadeGuardEnabled)
      }
      if (dnsFilterEnabled != null) {
        editor.putBoolean("dns_filter_explicit_v90", dnsFilterEnabled)
        editor.putBoolean("dns_filter_enabled", dnsFilterEnabled)
      }
      if (dailyScreenLimitMinutes != null && dailyScreenLimitMinutes >= 0) {
        editor.putInt(KEY_DAILY_SCREEN_LIMIT_MIN, dailyScreenLimitMinutes)
      }
      if (!masterPin.isNullOrBlank()) {
        val existingPin = prefs(context).getString(KEY_MASTER_PIN, DEFAULT_PIN)
        val resolvedPin = resolvePinForSave(existingPin, masterPin, explicitUserChange = false)
        if (resolvedPin.isNotBlank()) {
          editor.putString(KEY_MASTER_PIN, resolvedPin)
          if (resolvedPin != DEFAULT_PIN) {
            editor.putInt(KEY_PIN_FAIL_COUNT, 0)
            editor.putLong(KEY_PIN_LOCKED_UNTIL, 0L)
          }
        }
      }
      editor.commit()
    } catch (_: Exception) {}
  }

  /**
   * Pro 30: Разрешает итоговый флаг блокировки приложения на телефоне ребёнка,
   * не позволяя устаревшему снимку Room/REFRESH_APPS откатить свежую явную команду BLOCK_APP/UNBLOCK_APP.
   */
  internal fun resolveChildAppBlockedState(
    dbBlocked: Boolean?,
    bootBlocked: Boolean,
    explicitDecision: Pair<Boolean, Long>?,
    nowMs: Long = System.currentTimeMillis(),
    graceMs: Long = EXPLICIT_APP_BLOCK_GRACE_MS
  ): Boolean {
    if (explicitDecision != null && (nowMs - explicitDecision.second) in 0L..graceMs) {
      return explicitDecision.first
    }
    return dbBlocked ?: bootBlocked
  }

  fun getRecentExplicitAppBlockDecision(
    packageName: String?,
    nowMs: Long = System.currentTimeMillis(),
    graceMs: Long = EXPLICIT_APP_BLOCK_GRACE_MS
  ): Boolean? {
    val cleanPkg = packageName?.trim()?.lowercase().orEmpty()
    if (cleanPkg.isBlank()) return null
    val entry = explicitAppBlockDecisions[cleanPkg] ?: return null
    return if ((nowMs - entry.second) in 0L..graceMs) entry.first else null
  }

  fun getRecentExplicitAppBlockEntry(packageName: String?): Pair<Boolean, Long>? {
    val cleanPkg = packageName?.trim()?.lowercase().orEmpty()
    if (cleanPkg.isBlank()) return null
    return explicitAppBlockDecisions[cleanPkg]
  }

  private const val KEY_CHILD_EXPLICIT_UNBLOCKED_JSON = "childExplicitUnblockedJson"
  private const val CHILD_EXPLICIT_UNBLOCK_TTL_MS = 24L * 3600_000L

  fun getExplicitlyUnblockedPackages(context: Context?, nowMs: Long = System.currentTimeMillis()): Set<String> {
    if (context == null) return emptySet()
    return try {
      val raw = prefs(context).getString(KEY_CHILD_EXPLICIT_UNBLOCKED_JSON, null) ?: return emptySet()
      val obj = org.json.JSONObject(raw)
      val out = HashSet<String>()
      val keys = obj.keys()
      while (keys.hasNext()) {
        val k = keys.next().trim().lowercase()
        val ts = obj.optLong(k, 0L)
        if (k.isNotBlank() && ts > 0L && (nowMs - ts) in 0L..CHILD_EXPLICIT_UNBLOCK_TTL_MS) {
          out.add(k)
        }
      }
      out
    } catch (_: Exception) {
      emptySet()
    }
  }

  private fun updateExplicitUnblockedRegistry(
    context: Context,
    cleanPkg: String,
    isBlocked: Boolean,
    nowMs: Long = System.currentTimeMillis()
  ) {
    try {
      val p = prefs(context)
      val obj = try {
        val raw = p.getString(KEY_CHILD_EXPLICIT_UNBLOCKED_JSON, null)
        if (raw.isNullOrBlank()) org.json.JSONObject() else org.json.JSONObject(raw)
      } catch (_: Exception) {
        org.json.JSONObject()
      }
      val toRemove = ArrayList<String>()
      val keys = obj.keys()
      while (keys.hasNext()) {
        val k = keys.next()
        val ts = obj.optLong(k, 0L)
        if (ts <= 0L || (nowMs - ts) > CHILD_EXPLICIT_UNBLOCK_TTL_MS) toRemove.add(k)
      }
      for (k in toRemove) obj.remove(k)
      if (isBlocked) {
        obj.remove(cleanPkg)
      } else {
        obj.put(cleanPkg, nowMs)
      }
      p.edit().putString(KEY_CHILD_EXPLICIT_UNBLOCKED_JSON, obj.toString()).commit()
    } catch (_: Exception) {}
  }

  fun saveBlockedPackage(
    context: Context?,
    packageName: String,
    isBlocked: Boolean,
    explicit: Boolean = false
  ) {
    if (context == null) return
    val cleanPkg = packageName.trim().lowercase()
    if (cleanPkg.isBlank() || cleanPkg.contains("kidsguard")) return
    if (explicit) {
      val nowMs = System.currentTimeMillis()
      explicitAppBlockDecisions[cleanPkg] = Pair(isBlocked, nowMs)
      updateExplicitUnblockedRegistry(context, cleanPkg, isBlocked, nowMs)
      if (isBlocked) {
        clearOneTimeAppAllow(context, cleanPkg)
      }
    }
    try {
      val current = getBlockedPackages(context).toMutableSet()
      val changed = if (isBlocked) current.add(cleanPkg) else current.remove(cleanPkg)
      cachedBlockedSet = current.toSet()
      if (changed) {
        prefs(context).edit()
          .remove(KEY_BLOCKED_PACKAGES)
          .putString(KEY_BLOCKED_PACKAGES_CSV, current.joinToString("|"))
          .putLong(KEY_POLICY_UPDATED_AT, System.currentTimeMillis())
          .commit()
      }
    } catch (_: Exception) {}
  }

  /**
   * Pro 30: Сохраняет явное решение РОДИТЕЛЯ по блокировке/разблокировке приложения ребёнка в энергонезависимое
   * хранилище (переживает перезапуск приложения родителя!). Пока телефон ребёнка не подтвердит это состояние
   * в APPS_LIST, старый пакет от ребёнка (например, после офлайна) не сможет сбросить блокировку у родителя.
   */
  fun saveParentAppBlockOverride(
    context: Context?,
    childId: Long,
    packageName: String,
    isBlocked: Boolean,
    nowMs: Long = System.currentTimeMillis()
  ) {
    if (context == null || childId <= 0L) return
    val cleanPkg = packageName.trim().lowercase()
    if (cleanPkg.isBlank() || cleanPkg.contains("kidsguard")) return
    try {
      val p = prefs(context)
      val root = try {
        org.json.JSONObject(p.getString(KEY_PARENT_APP_RULES_JSON, "{}").orEmpty().ifBlank { "{}" })
      } catch (_: Exception) {
        org.json.JSONObject()
      }
      // Удаляем истёкшие записи старше 24ч, чтобы JSON оставался компактным
      val staleKeys = mutableListOf<String>()
      val keys = root.keys()
      while (keys.hasNext()) {
        val k = keys.next()
        val ts = root.optJSONObject(k)?.optLong("ts", 0L) ?: 0L
        if (ts > 0L && (nowMs - ts) > PARENT_APP_OVERRIDE_TTL_MS) {
          staleKeys.add(k)
        }
      }
      staleKeys.forEach { root.remove(it) }
      root.put(
        "${childId}_$cleanPkg",
        org.json.JSONObject().put("b", isBlocked).put("ts", nowMs)
      )
      p.edit().putString(KEY_PARENT_APP_RULES_JSON, root.toString()).commit()
    } catch (_: Exception) {}
  }

  fun getParentAppBlockOverride(
    context: Context?,
    childId: Long,
    packageName: String,
    nowMs: Long = System.currentTimeMillis(),
    ttlMs: Long = PARENT_APP_OVERRIDE_TTL_MS
  ): Boolean? {
    if (context == null || childId <= 0L) return null
    val cleanPkg = packageName.trim().lowercase()
    if (cleanPkg.isBlank()) return null
    return try {
      val raw = prefs(context).getString(KEY_PARENT_APP_RULES_JSON, "").orEmpty()
      if (raw.isBlank()) return null
      val root = org.json.JSONObject(raw)
      val entry = root.optJSONObject("${childId}_$cleanPkg") ?: return null
      val ts = entry.optLong("ts", 0L)
      if (ts <= 0L || (nowMs - ts) !in 0L..ttlMs) return null
      entry.optBoolean("b")
    } catch (_: Exception) {
      null
    }
  }

  fun clearParentAppBlockOverrideIfConfirmed(
    context: Context?,
    childId: Long,
    packageName: String,
    confirmedBlocked: Boolean
  ) {
    if (context == null || childId <= 0L) return
    val cleanPkg = packageName.trim().lowercase()
    if (cleanPkg.isBlank()) return
    try {
      val p = prefs(context)
      val raw = p.getString(KEY_PARENT_APP_RULES_JSON, "").orEmpty()
      if (raw.isBlank()) return
      val root = org.json.JSONObject(raw)
      val key = "${childId}_$cleanPkg"
      val entry = root.optJSONObject(key) ?: return
      if (entry.optBoolean("b") == confirmedBlocked) {
        root.remove(key)
        p.edit().putString(KEY_PARENT_APP_RULES_JSON, root.toString()).commit()
      }
    } catch (_: Exception) {}
  }

  fun getBlockedPackages(context: Context?): Set<String> {
    cachedBlockedSet?.let { return it }
    if (context == null) return emptySet()
    return try {
      val p = prefs(context)
      val csvSet = p.getString(KEY_BLOCKED_PACKAGES_CSV, "")
        .orEmpty()
        .split("|")
        .map { it.trim().lowercase() }
        .filter { it.isNotBlank() && !it.contains("kidsguard") }
        .toSet()
      val legacySet = try {
        p.getStringSet(KEY_BLOCKED_PACKAGES, emptySet())
          ?.map { it.trim().lowercase() }
          ?.filter { it.isNotBlank() && !it.contains("kidsguard") }
          ?.toSet()
          ?: emptySet()
      } catch (_: Exception) {
        emptySet()
      }
      val merged = csvSet + legacySet
      cachedBlockedSet = merged
      if (legacySet.isNotEmpty() && csvSet != merged) {
        p.edit()
          .remove(KEY_BLOCKED_PACKAGES)
          .putString(KEY_BLOCKED_PACKAGES_CSV, merged.joinToString("|"))
          .commit()
      }
      merged
    } catch (_: Exception) {
      emptySet()
    }
  }

  fun isPackageBlocked(context: Context?, packageName: String?): Boolean {
    val clean = packageName?.trim()?.lowercase().orEmpty()
    if (clean.isBlank() || clean.contains("kidsguard")) return false
    return getBlockedPackages(context).contains(clean)
  }

  fun clearAllBlockedPackages(context: Context?) {
    cachedBlockedSet = emptySet()
    explicitAppBlockDecisions.clear()
    if (context == null) return
    try {
      prefs(context).edit()
        .remove(KEY_BLOCKED_PACKAGES)
        .remove(KEY_BLOCKED_PACKAGES_CSV)
        .commit()
    } catch (_: Exception) {}
  }

  data class VpsBootConfig(
    val enabled: Boolean = false,
    val host: String = "",
    val port: Int = 443,
    val password: String = "1234",
    val roomCode: String = "101-701"
  )

  fun saveVpsConfig(
    context: Context?,
    enabled: Boolean,
    host: String,
    port: Int,
    password: String,
    roomCode: String
  ) {
    if (context == null) return
    try {
      prefs(context).edit()
        .putBoolean("vps_enabled", enabled)
        .putString("vps_host", host.trim())
        .putInt("vps_port", port)
        .putString("vps_password", password)
        .putString("vps_room_code", roomCode.ifBlank { "101-701" })
        .commit()
    } catch (_: Exception) {}
  }

  fun loadVpsConfig(context: Context?): VpsBootConfig? {
    if (context == null) return null
    return try {
      val p = prefs(context)
      if (!p.contains("vps_host")) return null
      val host = p.getString("vps_host", "").orEmpty().trim()
      VpsBootConfig(
        enabled = p.getBoolean("vps_enabled", false) && host.isNotBlank(),
        host = host,
        port = p.getInt("vps_port", 443),
        password = p.getString("vps_password", "1234").orEmpty(),
        roomCode = p.getString("vps_room_code", "101-701").orEmpty().ifBlank { "101-701" }
      )
    } catch (_: Exception) {
      null
    }
  }

  fun setMiuiStepDone(context: Context?, stepKey: String, done: Boolean = true) {
    if (context == null || stepKey.isBlank()) return
    try {
      prefs(context).edit().putBoolean("miui_step_$stepKey", done).commit()
    } catch (_: Exception) {}
  }

  fun isMiuiStepDone(context: Context?, stepKey: String): Boolean {
    if (context == null || stepKey.isBlank()) return false
    return try {
      prefs(context).getBoolean("miui_step_$stepKey", false)
    } catch (_: Exception) {
      false
    }
  }

  fun setA11yTamperShieldEnabled(context: Context?, enabled: Boolean) {
    if (context == null) return
    try {
      prefs(context).edit().putBoolean("a11y_tamper_shield_enabled", enabled).commit()
    } catch (_: Exception) {}
  }

  fun isA11yTamperShieldEnabled(context: Context?): Boolean {
    if (context == null) return true
    return try {
      prefs(context).getBoolean("a11y_tamper_shield_enabled", true)
    } catch (_: Exception) {
      true
    }
  }

  fun setDohBlockEnabled(context: Context?, enabled: Boolean) {
    if (context == null) return
    try {
      prefs(context).edit().putBoolean("doh_block_enabled", enabled).commit()
    } catch (_: Exception) {}
  }

  fun isDohBlockEnabled(context: Context?): Boolean {
    if (context == null) return true
    return try {
      prefs(context).getBoolean("doh_block_enabled", true)
    } catch (_: Exception) {
      true
    }
  }

  fun setShadeGuardEnabled(context: Context?, enabled: Boolean) {
    if (context == null) return
    try {
      prefs(context).edit().putBoolean("shade_guard_enabled", enabled).commit()
    } catch (_: Exception) {}
  }

  fun isShadeGuardEnabled(context: Context?): Boolean {
    if (context == null) return true
    return try {
      prefs(context).getBoolean("shade_guard_enabled", true)
    } catch (_: Exception) {
      true
    }
  }

  fun setDnsFilterEnabled(context: Context?, enabled: Boolean) {
    if (context == null) return
    try {
      prefs(context).edit()
        .putBoolean("dns_filter_enabled", enabled)
        .putBoolean("dns_filter_explicit_v90", enabled)
        .commit()
    } catch (_: Exception) {}
  }

  fun isDnsFilterEnabled(context: Context?): Boolean {
    return isDnsFilterExplicitlyEnabled(context)
  }

  fun isDnsFilterExplicitlyEnabled(context: Context?): Boolean {
    if (context == null) return false
    return try {
      prefs(context).getBoolean("dns_filter_explicit_v90", false)
    } catch (_: Exception) {
      false
    }
  }

  fun setPendingSystemLocationToggle(context: Context?, desiredEnabled: Boolean) {
    if (context == null) return
    try {
      prefs(context).edit()
        .putInt("pending_sys_loc_toggle", if (desiredEnabled) 1 else 0)
        .commit()
    } catch (_: Exception) {}
  }

  fun getPendingSystemLocationToggle(context: Context?): Boolean? {
    if (context == null) return null
    return try {
      when (prefs(context).getInt("pending_sys_loc_toggle", -1)) {
        1 -> true
        0 -> false
        else -> null
      }
    } catch (_: Exception) {
      null
    }
  }

  fun clearPendingSystemLocationToggle(context: Context?) {
    if (context == null) return
    try {
      prefs(context).edit().remove("pending_sys_loc_toggle").commit()
    } catch (_: Exception) {}
  }

  fun setXiaomiBatteryNoRestrictionsVisited(context: Context?, visited: Boolean) {
    if (context == null) return
    try {
      prefs(context).edit().putBoolean("xiaomi_battery_no_restrictions_visited", visited).commit()
    } catch (_: Exception) {}
  }

  fun isXiaomiBatteryNoRestrictionsVisited(context: Context?): Boolean {
    if (context == null) return false
    return try {
      prefs(context).getBoolean("xiaomi_battery_no_restrictions_visited", false)
    } catch (_: Exception) {
      false
    }
  }

  internal fun shouldApplyOneTimeGpsReset(alreadyMigrated: Boolean, isChildRole: Boolean): Boolean {
    return isChildRole && !alreadyMigrated
  }

  /**
   * Одноразовая миграция Pro.92: при первом запуске на телефоне ребёнка сбрасывает
   * устаревший флаг `gpsTrackingEnabled = true` в `false` (0% расхода до явной команды родителя).
   */
  fun consumeOneTimePro92GpsDefaultOffMigration(context: Context?): Boolean {
    if (context == null) return false
    return try {
      val p = prefs(context)
      val done = p.getBoolean("pro92_gps_default_off_migrated", false)
      if (!done) {
        p.edit().putBoolean("pro92_gps_default_off_migrated", true).commit()
        true
      } else {
        false
      }
    } catch (_: Exception) {
      false
    }
  }

  /**
   * Pro 32: Все автоматические миграции принудительного включения 4G (v3.3.37 Pro 1/20/22/24) отключены.
   * Режим сети «Только Wi-Fi» / «Wi-Fi + 4G» меняется ИСКЛЮЧИТЕЛЬНО вручную родителем.
   */
  @Suppress("UNUSED_PARAMETER")
  fun consumeV3337EnableMobileDataMigrationOnce(context: Context): Boolean = false

  @Suppress("UNUSED_PARAMETER")
  fun consumePro20EnableMobileDataMigrationOnce(context: Context): Boolean = false

  internal fun resolveEffectiveAllowMobileDataForPro20(
    migratedPro20Now: Boolean,
    persistedAllowMobile: Boolean
  ): Boolean {
    return if (migratedPro20Now) true else persistedAllowMobile
  }

  @Suppress("UNUSED_PARAMETER")
  fun consumePro22MobileDataMigrationOnce(context: Context, roleTag: String): Boolean = false

  internal fun resolvePro22ParentMobileDataMigrationTargets(
    migratedParentNow: Boolean,
    childrenAllowMobileState: List<Pair<Long, Boolean>>
  ): List<Long> {
    if (!migratedParentNow) return emptyList()
    return childrenAllowMobileState.filter { !it.second }.map { it.first }
  }

  @Suppress("UNUSED_PARAMETER")
  fun consumePro24MobileDataMigrationOnce(context: Context, roleTag: String): Boolean = false

  // --- v3.3.37 Pro 13: Детектор фонового автозапуска после обновления APK (Xiaomi MIUI/HyperOS) ---
  private const val KEY_LAST_BG_START_VER = "pro13_last_bg_start_ver"
  private const val KEY_LAST_BG_START_SRC = "pro13_last_bg_start_src"
  private const val KEY_LAST_SEEN_VER = "pro13_last_seen_ver"
  private const val KEY_BG_UPDATE_BLOCKED = "pro13_bg_update_blocked"
  private const val KEY_PENDING_OTA_JSON = "pro13_pending_ota_queue_json"
  private const val KEY_LAST_RETAINED_OTA_VER = "pro13_last_retained_ota_ver"
  private const val KEY_LAST_RETAINED_OTA_TS = "pro13_last_retained_ota_ts"

  data class PendingRemoteUpdateRecord(
    val childId: Long,
    val targetVersion: String,
    val downloadUrl: String,
    val queuedAtMs: Long,
    val lastDispatchedAtMs: Long = 0L
  )

  internal fun detectBlockedBackgroundUpdateStart(
    previousSeenVersionCode: Int,
    currentVersionCode: Int,
    lastBackgroundStartVersionCode: Int
  ): Boolean {
    return previousSeenVersionCode in 1 until currentVersionCode &&
      lastBackgroundStartVersionCode < currentVersionCode
  }

  fun recordBackgroundStartupForVersion(context: Context?, versionCode: Int, source: String) {
    if (context == null || versionCode <= 0) return
    try {
      prefs(context).edit()
        .putInt(KEY_LAST_BG_START_VER, versionCode)
        .putString(KEY_LAST_BG_START_SRC, source)
        .putBoolean(KEY_BG_UPDATE_BLOCKED, false)
        .commit()
    } catch (_: Exception) {}
  }

  fun recordForegroundLaunchForVersion(context: Context?, versionCode: Int): Boolean {
    if (context == null || versionCode <= 0) return false
    return try {
      val p = prefs(context)
      val prevSeen = p.getInt(KEY_LAST_SEEN_VER, 0)
      val lastBg = p.getInt(KEY_LAST_BG_START_VER, 0)
      val blocked = detectBlockedBackgroundUpdateStart(prevSeen, versionCode, lastBg)
      val editor = p.edit().putInt(KEY_LAST_SEEN_VER, versionCode)
      if (blocked) {
        editor.putBoolean(KEY_BG_UPDATE_BLOCKED, true)
      }
      editor.commit()
      blocked
    } catch (_: Exception) {
      false
    }
  }

  fun wasBackgroundStartBlockedAfterLastUpdate(context: Context?): Boolean {
    if (context == null) return false
    return try {
      prefs(context).getBoolean(KEY_BG_UPDATE_BLOCKED, false)
    } catch (_: Exception) {
      false
    }
  }

  fun clearBackgroundStartBlockedFlag(context: Context?) {
    if (context == null) return
    try {
      prefs(context).edit().putBoolean(KEY_BG_UPDATE_BLOCKED, false).commit()
    } catch (_: Exception) {}
  }

  fun savePendingRemoteUpdate(context: Context?, record: PendingRemoteUpdateRecord) {
    if (context == null || record.childId <= 0L || record.downloadUrl.isBlank()) return
    try {
      val map = loadAllPendingRemoteUpdates(context).toMutableMap()
      map[record.childId] = record
      persistPendingRemoteUpdatesMap(context, map)
    } catch (_: Exception) {}
  }

  fun removePendingRemoteUpdate(context: Context?, childId: Long) {
    if (context == null || childId <= 0L) return
    try {
      val map = loadAllPendingRemoteUpdates(context).toMutableMap()
      if (map.remove(childId) != null) {
        persistPendingRemoteUpdatesMap(context, map)
      }
    } catch (_: Exception) {}
  }

  fun loadAllPendingRemoteUpdates(
    context: Context?,
    nowMs: Long = System.currentTimeMillis(),
    maxAgeMs: Long = 48L * 3600_000L
  ): Map<Long, PendingRemoteUpdateRecord> {
    if (context == null) return emptyMap()
    return try {
      val raw = prefs(context).getString(KEY_PENDING_OTA_JSON, "")?.trim().orEmpty()
      if (raw.isBlank()) return emptyMap()
      val root = org.json.JSONObject(raw)
      val result = mutableMapOf<Long, PendingRemoteUpdateRecord>()
      var pruned = false
      val keys = root.keys()
      while (keys.hasNext()) {
        val k = keys.next()
        val cid = k.toLongOrNull() ?: continue
        val obj = root.optJSONObject(k) ?: continue
        val ver = obj.optString("targetVersion", "").trim()
        val url = obj.optString("downloadUrl", "").trim()
        val queuedAt = obj.optLong("queuedAtMs", 0L)
        val lastDisp = obj.optLong("lastDispatchedAtMs", 0L)
        val expired = queuedAt > 0L && (nowMs - queuedAt) > maxAgeMs
        if (url.isNotBlank() && !expired) {
          result[cid] = PendingRemoteUpdateRecord(
            childId = cid,
            targetVersion = ver,
            downloadUrl = url,
            queuedAtMs = if (queuedAt > 0L) queuedAt else nowMs,
            lastDispatchedAtMs = lastDisp
          )
        } else {
          pruned = true
        }
      }
      if (pruned) {
        persistPendingRemoteUpdatesMap(context, result)
      }
      result
    } catch (_: Exception) {
      emptyMap()
    }
  }

  private fun persistPendingRemoteUpdatesMap(context: Context, map: Map<Long, PendingRemoteUpdateRecord>) {
    val root = org.json.JSONObject()
    for ((cid, rec) in map) {
      root.put(
        cid.toString(),
        org.json.JSONObject().apply {
          put("targetVersion", rec.targetVersion)
          put("downloadUrl", rec.downloadUrl)
          put("queuedAtMs", rec.queuedAtMs)
          put("lastDispatchedAtMs", rec.lastDispatchedAtMs)
        }
      )
    }
    prefs(context).edit().putString(KEY_PENDING_OTA_JSON, root.toString()).commit()
  }

  fun getLastRetainedUpdateTriggered(context: Context?): Pair<String, Long> {
    if (context == null) return Pair("", 0L)
    return try {
      val p = prefs(context)
      Pair(
        p.getString(KEY_LAST_RETAINED_OTA_VER, "").orEmpty(),
        p.getLong(KEY_LAST_RETAINED_OTA_TS, 0L)
      )
    } catch (_: Exception) {
      Pair("", 0L)
    }
  }

  fun recordLastRetainedUpdateTriggered(context: Context?, versionName: String, nowMs: Long = System.currentTimeMillis()) {
    if (context == null || versionName.isBlank()) return
    try {
      prefs(context).edit()
        .putString(KEY_LAST_RETAINED_OTA_VER, versionName.trim())
        .putLong(KEY_LAST_RETAINED_OTA_TS, nowMs)
        .commit()
    } catch (_: Exception) {}
  }

  fun load(context: Context): BootConfig {
    return try {
      val p = prefs(context)
      val r = p.getString(KEY_ROLE, "").orEmpty()
      val perm = p.getString(KEY_PERMANENT_ROLE, "").orEmpty().ifBlank { r }
      BootConfig(
        role = r,
        permanentHardwareRole = perm,
        childId = p.getLong(KEY_CHILD_ID, 0L),
        allowMobileData = p.getBoolean(KEY_ALLOW_MOBILE, false),
        familyId = p.getString(KEY_FAMILY_ID, "").orEmpty(),
        masterPin = p.getString(KEY_MASTER_PIN, "1234")?.takeIf { it.isNotBlank() } ?: "1234",
        pairingCode = p.getString(KEY_PAIRING_CODE, "")?.trim().orEmpty()
      )
    } catch (_: Exception) {
      BootConfig()
    }
  }
}

