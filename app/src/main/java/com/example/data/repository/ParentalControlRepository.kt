package com.example.data.repository

import android.content.Context
import com.example.data.local.KidsGuardDao
import com.example.data.local.KidsGuardDatabase
import com.example.data.model.AggregatedActivityByDateItem
import com.example.data.model.AlertNotificationEntity
import com.example.data.model.AppControlEntity
import com.example.data.model.ChatMessageEntity
import com.example.data.model.ChildProfileEntity
import com.example.data.model.ContentRuleEntity
import com.example.data.model.FamilyConfigEntity
import com.example.data.model.GeofenceZoneEntity
import com.example.data.model.OfflineActivityLogEntity
import com.example.data.model.ParentSettingsEntity
import com.example.data.cloud.CloudSyncManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.random.Random

data class ContentFilterEvaluation(
  val isAllowed: Boolean,
  val matchedRuleName: String? = null,
  val reason: String? = null
)

class ParentalControlRepository(private val context: Context) {
  private val database = KidsGuardDatabase.getDatabase(context)
  private val dao: KidsGuardDao = database.kidsGuardDao()
  val cloudSync: CloudSyncManager = CloudSyncManager(context)

  companion object {
    private val backgroundSyncStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    private val chatDedupMutex = kotlinx.coroutines.sync.Mutex()
    private val alertDedupMutex = kotlinx.coroutines.sync.Mutex()
    private val recentChatSignatures = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val recentAlertSignatures = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun recordLocalOutgoingChat(childId: Long, senderRole: String, text: String, timestamp: Long) {
      val sig = "${childId}_${senderRole.uppercase()}_${text.trim()}"
      recentChatSignatures[sig] = timestamp
    }

    suspend fun ingestIncomingChatIfNew(
      context: Context,
      dao: KidsGuardDao,
      incomingMsg: ChatMessageEntity
    ): Boolean {
      chatDedupMutex.lock()
      try {
        val allLocalChildren = dao.getAllChildrenOnce()
        val cfg = dao.getFamilyConfigOnce()
        val localRole = if (cfg?.selectedRole == "CHILD") "CHILD" else "PARENT"
        val resolvedChildId = allLocalChildren.firstOrNull { it.id == incomingMsg.childId }?.id
          ?: allLocalChildren.firstOrNull { it.name.equals(incomingMsg.senderName, ignoreCase = true) }?.id
          ?: cfg?.currentActiveChildId?.takeIf { it > 0 }
          ?: allLocalChildren.firstOrNull()?.id
          ?: incomingMsg.childId

        val cleanText = incomingMsg.text.trim()
        if (cleanText.isEmpty()) return false
        val sig = "${resolvedChildId}_${incomingMsg.senderRole.uppercase()}_$cleanText"
        val now = System.currentTimeMillis()
        val lastMemTs = recentChatSignatures[sig] ?: 0L
        if (kotlin.math.abs(now - lastMemTs) < 15_000L || kotlin.math.abs(incomingMsg.timestamp - lastMemTs) < 15_000L) {
          return false
        }

        val localMsgs = dao.getChatMessagesForChild(resolvedChildId).firstOrNull().orEmpty()
        val duplicate = localMsgs.any {
          it.senderRole.equals(incomingMsg.senderRole, ignoreCase = true) &&
            it.text.trim() == cleanText &&
            (kotlin.math.abs(it.timestamp - incomingMsg.timestamp) < 15_000L ||
              kotlin.math.abs(now - it.timestamp) < 15_000L)
        }
        if (duplicate) {
          recentChatSignatures[sig] = incomingMsg.timestamp
          return false
        }

        recentChatSignatures[sig] = incomingMsg.timestamp
        dao.insertChatMessage(incomingMsg.copy(id = 0, childId = resolvedChildId, text = cleanText))
        val isRecent = kotlin.math.abs(now - incomingMsg.timestamp) < 60_000L
        if (isRecent && !incomingMsg.senderRole.equals(localRole, ignoreCase = true)) {
          com.example.service.FloatingChatOverlayService.showIncomingMessageOrSos(
            context = context,
            childId = resolvedChildId,
            senderName = incomingMsg.senderName,
            senderRole = incomingMsg.senderRole,
            messageText = cleanText,
            isSosAlert = incomingMsg.isAttentionSignal || cleanText.contains("SOS", ignoreCase = true)
          )
        }
        return true
      } finally {
        chatDedupMutex.unlock()
      }
    }

    suspend fun ingestIncomingAlertIfNew(
      context: Context,
      dao: KidsGuardDao,
      alert: AlertNotificationEntity
    ): Boolean {
      alertDedupMutex.lock()
      try {
        val cfg = dao.getFamilyConfigOnce()
        if (cfg?.selectedRole == "CHILD") return false
        val allLocalChildren = dao.getAllChildrenOnce()
        val resolvedChildId = allLocalChildren.firstOrNull { it.id == alert.childId }?.id
          ?: cfg?.currentActiveChildId?.takeIf { it > 0 }
          ?: allLocalChildren.firstOrNull()?.id
          ?: alert.childId

        if (alert.type == "SOS" && alert.extraPayload.contains(",")) {
          val parts = alert.extraPayload.split(",")
          val sosLat = parts.getOrNull(0)?.trim()?.toDoubleOrNull() ?: 0.0
          val sosLng = parts.getOrNull(1)?.trim()?.toDoubleOrNull() ?: 0.0
          if (sosLat != 0.0 && sosLng != 0.0 && !com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(sosLat, sosLng)) {
            val addr = com.example.location.LiveLocationTracker.reverseGeocodeExact(context, sosLat, sosLng)
            dao.updateChildLocation(resolvedChildId, sosLat, sosLng, addr, alert.timestamp)
          }
        }

        if (alert.type == "REMOTE_UPDATE_COMPLETED") {
          dao.setChildUpdatePending(resolvedChildId, false)
        }

        val sig = "${resolvedChildId}_${alert.type}_${alert.message.trim()}"
        val now = System.currentTimeMillis()
        val lastMemTs = recentAlertSignatures[sig] ?: 0L
        if (kotlin.math.abs(now - lastMemTs) < 15_000L || kotlin.math.abs(alert.timestamp - lastMemTs) < 15_000L) {
          return false
        }

        val currentLocalAlerts = dao.getAllAlerts().firstOrNull().orEmpty()
        val existing = currentLocalAlerts.any {
          it.type == alert.type &&
            it.childId == resolvedChildId &&
            it.message.trim() == alert.message.trim() &&
            (kotlin.math.abs(it.timestamp - alert.timestamp) < 15_000L ||
              kotlin.math.abs(now - it.timestamp) < 15_000L)
        }
        if (existing) {
          recentAlertSignatures[sig] = alert.timestamp
          return false
        }

        recentAlertSignatures[sig] = alert.timestamp
        dao.insertAlert(alert.copy(id = 0, childId = resolvedChildId))
        val isRecent = kotlin.math.abs(now - alert.timestamp) < 60_000L
        // Only trigger floating overlay for SOS alerts here; CHAT_MESSAGE overlays are already shown by ingestIncomingChatIfNew!
        if (isRecent && alert.type == "SOS") {
          val childName = allLocalChildren.firstOrNull { it.id == resolvedChildId }?.name ?: "Ребёнок"
          com.example.service.FloatingChatOverlayService.showIncomingMessageOrSos(
            context = context,
            childId = resolvedChildId,
            senderName = childName,
            senderRole = "CHILD",
            messageText = alert.message,
            isSosAlert = true
          )
        }
        if (alert.type == "SOS" ||
            alert.type.startsWith("TAMPER_A11Y") ||
            alert.type.startsWith("MIUI_AUTOSTART") ||
            alert.type == "PIN_BRUTE_FORCE") {
          postParentSecurityNotification(
            context = context,
            notifId = (alert.type.hashCode() and 0x7FFF) + 41000,
            title = alert.title.ifBlank { "⚠️ Тревога защиты KidsGuard" },
            message = alert.message
          )
        }
        return true
      } finally {
        alertDedupMutex.unlock()
      }
    }

    fun postParentSecurityNotification(
      context: Context,
      notifId: Int,
      title: String,
      message: String
    ) {
      try {
        val appCtx = context.applicationContext
        val channelId = "kidsguard_security_alerts"
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
          if (nm.getNotificationChannel(channelId) == null) {
            val ch = android.app.NotificationChannel(
              channelId,
              "Тревоги защиты KidsGuard",
              android.app.NotificationManager.IMPORTANCE_HIGH
            ).apply {
              description = "Уведомления о сбое спецвозможностей, ограничениях Xiaomi и сигналах SOS"
              enableVibration(true)
            }
            nm.createNotificationChannel(ch)
          }
        }
        val openIntent = android.content.Intent(appCtx, com.example.MainActivity::class.java).apply {
          addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val piFlags = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
          android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        } else {
          android.app.PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = android.app.PendingIntent.getActivity(appCtx, notifId, openIntent, piFlags)
        val notif = androidx.core.app.NotificationCompat.Builder(appCtx, channelId)
          .setSmallIcon(android.R.drawable.ic_dialog_alert)
          .setContentTitle(title)
          .setContentText(message)
          .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(message))
          .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
          .setAutoCancel(true)
          .setContentIntent(pi)
          .build()
        nm.notify(notifId, notif)
      } catch (_: Exception) {}
    }
  }

  init {
    if (backgroundSyncStarted.compareAndSet(false, true)) {
      val repoExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
        android.util.Log.e("ParentalRepo", "Recovered uncaught repository sync error: ${throwable.message}", throwable)
      }
      @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
      val repoIoDispatcher = Dispatchers.IO.limitedParallelism(4)
      CoroutineScope(repoIoDispatcher + kotlinx.coroutines.SupervisorJob() + repoExceptionHandler).launch {
        val existingConfig = dao.getFamilyConfigOnce()
        if (existingConfig == null) {
          database.openHelper.writableDatabase // trigger onCreate
        // Fallback default population if needed
        val checkAgain = dao.getFamilyConfigOnce()
        if (checkAgain == null) {
          dao.insertOrUpdateFamilyConfig(
            FamilyConfigEntity(
              id = 1,
              familyId = "FAM-${Random.nextInt(10000, 99999)}",
              familyName = "Моя семья",
              parentMasterPin = "1234",
              selectedRole = "PARENT",
              currentActiveChildId = 0,
              thisDeviceChildId = 0
            )
          )
        }
      }

      // Ensure ParentSettingsEntity row exists so SafeSearch and YouTube Restricted switches work
      val existingSettings = dao.getSettingsOnce()
      if (existingSettings == null) {
        dao.insertOrUpdateSettings(
          ParentSettingsEntity(
            id = 1,
            safeSearchEnabled = true,
            youtubeRestricted = true
          )
        )
      }

      // Ensure all 8 Web Filter Categories exist in local DB
      val existingRules = dao.getAllContentRulesOnce()
      val existingCategories = existingRules.filter { it.ruleType == "CATEGORY" }.map { it.value }.toSet()
      val defaultCategories = listOf(
        ContentRuleEntity(ruleType = "CATEGORY", value = "ADULT", displayName = "Контент 18+ и сайты для взрослых", isBlocked = false),
        ContentRuleEntity(ruleType = "CATEGORY", value = "GAMBLING", displayName = "Азартные игры, ставки и онлайн-казино", isBlocked = false),
        ContentRuleEntity(ruleType = "CATEGORY", value = "VIOLENCE", displayName = "Насилие, оружие и шок-контент", isBlocked = false),
        ContentRuleEntity(ruleType = "CATEGORY", value = "MALWARE", displayName = "Фишинг, взлом и вредоносные сайты", isBlocked = false),
        ContentRuleEntity(ruleType = "CATEGORY", value = "DRUGS", displayName = "Наркотики, алкоголь, табак и вейпы", isBlocked = false),
        ContentRuleEntity(ruleType = "CATEGORY", value = "GAMING_WEB", displayName = "Браузерные игры и игровые стримы", isBlocked = false),
        ContentRuleEntity(ruleType = "CATEGORY", value = "SOCIAL_DATING", displayName = "Анонимные чаты и сайты знакомств", isBlocked = false),
        ContentRuleEntity(ruleType = "CATEGORY", value = "SHOPPING_DONATE", displayName = "Онлайн-покупки и игровые донаты", isBlocked = false)
      )
      val missingCategories = defaultCategories.filter { it.value !in existingCategories }
      if (missingCategories.isNotEmpty()) {
        dao.insertContentRules(missingCategories)
      }

      // Purge legacy "test" profile and upgrade stale 2.x/3.0/3.1 versions & fake 100%/93% battery in local Room DB
      com.example.util.CoreEngineHotUpdater.initializeHotCore(context)
      val effectiveInstalledVer = com.example.util.CoreEngineHotUpdater.getEffectiveVersionName(context)
      val cfgNow = dao.getFamilyConfigOnce()
      val currentRole = cfgNow?.selectedRole ?: "PARENT"
      com.example.data.cloud.DirectP2pSocketEngine.appContext = context.applicationContext
      com.example.data.cloud.DirectP2pSocketEngine.startEngine(currentRole)
      com.example.util.DeviceUsageTracker.ensureDailyMidnightReset(context)

      deduplicateLocalChildrenInDb()
      val localChildren: List<ChildProfileEntity> = dao.getAllChildrenOnce()
      for (child in localChildren) {
        if (child.name.equals("test", ignoreCase = true)) {
          dao.deleteChildById(child.id)
          dao.deleteAppsForChild(child.id)
          continue
        }
        val isStaleLoc = com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(child.lastLocationLat, child.lastLocationLng)
        val isChildDevice = currentRole == "CHILD" && !com.example.location.LiveLocationTracker.isEmulator()
        val isBoundToThisExactChild = isChildDevice && cfgNow != null && cfgNow.thisDeviceChildId > 0L && cfgNow.thisDeviceChildId == child.id
        val savedChildCoreVer = com.example.util.CoreEngineHotUpdater.getChildCoreVersionName(context, child.id)
        if (!savedChildCoreVer.isNullOrBlank()) {
          com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeChildCoreVersion(child.id, savedChildCoreVer)
        }
        val updatedVersion = com.example.data.cloud.RealtimeCloudRelay.resolveHighestChildVersion(
          child.id,
          if (isBoundToThisExactChild) effectiveInstalledVer else null,
          savedChildCoreVer,
          child.appVersion
        )
        val cleanedBattery = when {
          isBoundToThisExactChild ->
            com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(context)
          isStaleLoc && (child.batteryLevel == 100 || child.batteryLevel == 93) -> -1
          child.batteryLevel in 1..100 && child.batteryLevel != 93 -> child.batteryLevel
          else -> -1
        }
        // CRITICAL SECURITY: NEVER auto-unlock a Child device on startup!
        // Preserve lock state across reboots/process restarts from BootPrefs + Room DB + Authoritative Relay.
        val startupLocked = if (isChildDevice) {
          val authLock = com.example.data.cloud.RealtimeCloudRelay.getAuthoritativeLock(child.id)
          val persistedLock = com.example.util.BootPrefs.isDeviceLocked(context)
          val persistedLockTs = com.example.util.BootPrefs.getDeviceLockUpdatedAtMs(context)
          val resolved = com.example.util.DeviceTotalLockManager.resolveEffectivePersistedLockState(
            authLocked = authLock?.first,
            bootPrefsLocked = persistedLock,
            bootPrefsUpdatedAtMs = persistedLockTs,
            roomDbLocked = child.isDeviceLocked
          )
          if (resolved) {
            com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(child.id, true)
            com.example.util.BootPrefs.saveDeviceLockState(context, true)
          }
          resolved
        } else {
          child.isDeviceLocked
        }
        val fixed = child.copy(
          appVersion = updatedVersion,
          batteryLevel = cleanedBattery,
          isDeviceLocked = startupLocked,
          lastLocationLat = if (isStaleLoc) 0.0 else child.lastLocationLat,
          lastLocationLng = if (isStaleLoc) 0.0 else child.lastLocationLng,
          lastLocationAddress = if (isStaleLoc) "Ожидание точного GPS-сигнала с телефона ребёнка..." else child.lastLocationAddress
        )
        dao.updateChild(fixed)
        com.example.data.cloud.RealtimeCloudRelay.authorizeChildId(fixed.id)
        if (isBoundToThisExactChild) {
          com.example.data.cloud.RealtimeCloudRelay.publishChildProfile(fixed, true)
        } else if (currentRole != "CHILD") {
          com.example.data.cloud.RealtimeCloudRelay.publishChildProfile(fixed, false)
        }
      }

      // If running in CHILD role on physical phone, start background protection and strictly sync ONLY Child's installed apps
      if (!com.example.location.LiveLocationTracker.isEmulator() && cfgNow?.selectedRole == "CHILD") {
        val boundId = cfgNow.thisDeviceChildId.takeIf { it > 0 }
          ?: cfgNow.currentActiveChildId.takeIf { it > 0 }
          ?: 1L
        com.example.service.KidsGuardBackgroundService.start(context, boundId)
        com.example.receiver.KidsGuardWatchdogReceiver.scheduleWatchdog(context)
        com.example.service.KidsGuardBootJobService.schedulePeriodic(context)
        val realApps = com.example.util.DeviceAppsProvider.getInstalledLaunchableApps(context, boundId)
        if (realApps.isNotEmpty()) {
          val todayIso = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
          val prevApps = dao.getAppsForChildOnce(boundId).associateBy { it.packageName.trim().lowercase() }
          val bootBlocked = com.example.util.BootPrefs.getBlockedPackages(context)
          val bootLimits = com.example.util.BootPrefs.getAppLimitsMap(context)
          val bootUsedToday = com.example.util.BootPrefs.getAppUsedMinutesTodayMap(context, todayIso)
          val nowMergeMs = System.currentTimeMillis()
          val merged = realApps.map { app ->
            val cleanPkg = app.packageName.trim().lowercase()
            val prev = prevApps[cleanPkg]
            val mergedBlocked = com.example.util.BootPrefs.resolveChildAppBlockedState(
              dbBlocked = prev?.isBlocked,
              bootBlocked = bootBlocked.contains(cleanPkg),
              explicitDecision = com.example.util.BootPrefs.getRecentExplicitAppBlockEntry(cleanPkg),
              nowMs = nowMergeMs
            )
            com.example.util.BootPrefs.saveBlockedPackage(context, app.packageName, mergedBlocked)
            val mergedLimit = (prev?.dailyLimitMinutes ?: 0).takeIf { it > 0 } ?: (bootLimits[cleanPkg] ?: 0)
            if (mergedLimit > 0) {
              com.example.util.BootPrefs.saveAppLimit(context, app.packageName, mergedLimit)
            }
            val mergedUsed = maxOf(prev?.usedMinutesToday ?: 0, bootUsedToday[cleanPkg] ?: 0, app.usedMinutesToday)
            app.copy(
              isBlocked = mergedBlocked,
              dailyLimitMinutes = mergedLimit,
              usedMinutesToday = mergedUsed
            )
          }
          dao.replaceChildAppsStrictlyFromRemote(boundId, merged)
          cloudSync.uploadChildApps(boundId, merged)
        }
        // Re-enforce persisted total lock immediately if device was locked prior to app restart
        if (com.example.util.BootPrefs.isDeviceLocked(context)) {
          com.example.util.DeviceTotalLockManager.enforceTotalLock(
            context,
            com.example.util.BootPrefs.getDeviceLockReason(context),
            persistToBootPrefs = false
          )
        }
      } else {
        com.example.service.LockOverlayService.stop(context)
        com.example.service.KidsGuardBackgroundService.stop(context)
        // One-time strict purge of any stale/mixed Parent apps in Parent's SQLite DB
        // (including lists that older versions scanned on the parent phone itself).
        val segPrefs = context.getSharedPreferences("kidsguard_app_segregation_prefs", Context.MODE_PRIVATE)
        if (!segPrefs.getBoolean("strict_parent_apps_purge_v3360", false)) {
          dao.clearAllApps()
          segPrefs.edit().putBoolean("strict_parent_apps_purge_v3360", true).apply()
        }
        for (c in dao.getAllChildrenOnce()) {
          cloudSync.sendRemoteCommand(c.id, "REFRESH_APPS", "")
        }
      }

      // Observe Web Filter / Domain Blacklist rules from Cloud so Child device always enforces Parent's latest blacklist
      launch {
        cloudSync.observeContentRulesFromCloud().collect { cloudRules ->
          val role = dao.getFamilyConfigOnce()?.selectedRole ?: "PARENT"
          if (role == "CHILD" && cloudRules.isNotEmpty()) {
            dao.clearAllContentRules()
            dao.insertContentRules(cloudRules.map { it.copy(id = 0) })
          }
        }
      }

      // Listen for remote child profiles from Cloud
      launch {
        cloudSync.observeAllChildren().collect { cloudChildren ->
          val currentCfg = dao.getFamilyConfigOnce()
          val isThisChildDevice = currentCfg?.selectedRole == "CHILD"
          val thisDeviceChildId = currentCfg?.thisDeviceChildId ?: 0L
          val currentInstalledVer = com.example.util.AppVersionInfo.installedApkVersion(context)

          val allLocalSnap = dao.getAllChildrenOnce()
          for (cloudChild in cloudChildren) {
            val cloudCodeDigits = cloudChild.pairingCode.replace("-", "").replace(" ", "").uppercase()
            val localByCode = if (cloudCodeDigits.length >= 6) {
              allLocalSnap.firstOrNull {
                it.pairingCode.replace("-", "").replace(" ", "").uppercase() == cloudCodeDigits
              }
            } else null
            // CRITICAL: On the Parent phone, NEVER match a cloud profile by name or ID if its 6-digit pairingCode differs!
            // This prevents a fresh install from automatically adopting an old paired profile without entering the pairing code.
            val localExisting = when {
              localByCode != null -> localByCode
              isThisChildDevice -> dao.getChildByIdOnce(cloudChild.id) ?: allLocalSnap.firstOrNull {
                com.example.data.cloud.RealtimeCloudRelay.isRealCustomChildName(it.name) &&
                  it.name.trim().equals(cloudChild.name.trim(), ignoreCase = true)
              }
              else -> {
                val byId = dao.getChildByIdOnce(cloudChild.id)
                val byIdCode = byId?.pairingCode?.replace("-", "")?.replace(" ", "")?.uppercase().orEmpty()
                if (byId != null && (byIdCode == cloudCodeDigits || byIdCode.isBlank())) {
                  byId
                } else null
              }
            }
            val resolvedId = localExisting?.id ?: cloudChild.id
            val isThisExactChild = isThisChildDevice && thisDeviceChildId > 0L && (resolvedId == thisDeviceChildId || localByCode != null)
            val cloudHasValidCoords = !com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(cloudChild.lastLocationLat, cloudChild.lastLocationLng) &&
              cloudChild.lastLocationLat != 0.0 && cloudChild.lastLocationLng != 0.0
            val localHasRealLoc = localExisting != null &&
              !com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(localExisting.lastLocationLat, localExisting.lastLocationLng) &&
              localExisting.lastLocationLat != 0.0 && localExisting.lastLocationLng != 0.0

            val bestLat = when {
              cloudHasValidCoords -> cloudChild.lastLocationLat
              localHasRealLoc -> localExisting!!.lastLocationLat
              else -> 0.0
            }
            val bestLng = when {
              cloudHasValidCoords -> cloudChild.lastLocationLng
              localHasRealLoc -> localExisting!!.lastLocationLng
              else -> 0.0
            }
            val bestAddr = when {
              cloudHasValidCoords -> {
                if (cloudChild.lastLocationAddress.isBlank() || com.example.location.LiveLocationTracker.isStaleOrDemoAddress(cloudChild.lastLocationAddress)) {
                  "Точные координаты GPS: %.5f, %.5f".format(bestLat, bestLng)
                } else cloudChild.lastLocationAddress
              }
              localHasRealLoc -> localExisting!!.lastLocationAddress
              else -> "Ожидание точного GPS-сигнала с телефона ребёнка..."
            }

            // On the Child phone, preserve active lock state when authoritative lock is set or locally locked!
            val authLock = com.example.data.cloud.RealtimeCloudRelay.getAuthoritativeLock(resolvedId)
            val resolvedLocked = when {
              authLock != null -> authLock.first
              isThisChildDevice -> localExisting?.isDeviceLocked ?: com.example.util.DeviceTotalLockManager.isCurrentlyLocked
              else -> cloudChild.isDeviceLocked
            }

            val authToggles = com.example.data.cloud.RealtimeCloudRelay.getAuthoritativeParentToggle(resolvedId)
            val resolvedAllowMobileData = when {
              authToggles?.allowMobileData != null -> authToggles.allowMobileData!!
              !isThisChildDevice && localExisting != null -> localExisting.allowMobileData
              else -> cloudChild.allowMobileData
            }
            val resolvedGpsTrackingEnabled = when {
              authToggles?.gpsTrackingEnabled != null -> authToggles.gpsTrackingEnabled!!
              localExisting != null -> localExisting.gpsTrackingEnabled
              else -> cloudChild.gpsTrackingEnabled
            }
            val resolvedNetworkLocationEnabled = when {
              authToggles?.networkLocationEnabled != null -> authToggles.networkLocationEnabled!!
              localExisting != null -> localExisting.networkLocationEnabled
              else -> cloudChild.networkLocationEnabled
            }
            val resolvedStudyMode = when {
              authToggles?.studyModeActive != null -> authToggles.studyModeActive!!
              !isThisChildDevice && localExisting != null -> localExisting.studyModeActive
              else -> cloudChild.studyModeActive
            }
            val resolvedDailyLimit = when {
              authToggles?.dailyScreenLimitMinutes != null -> authToggles.dailyScreenLimitMinutes!!
              !isThisChildDevice && localExisting != null -> localExisting.dailyScreenLimitMinutes
              else -> cloudChild.dailyScreenLimitMinutes
            }

            // Preserve custom child name created on Parent device if cloud had default placeholder
            val resolvedName = when {
              localExisting != null && localExisting.name.isNotBlank() && !localExisting.name.startsWith("Ребёнок #") &&
                (cloudChild.name == "Sevil" && resolvedId != 1L || cloudChild.name.startsWith("Ребёнок #")) -> localExisting.name
              else -> cloudChild.name
            }

            // Preserve authoritative age created on Parent device (e.g. 14 years) so fallback 10 never overwrites it!
            val resolvedAge = when {
              !isThisChildDevice && localExisting != null && localExisting.age != 10 && cloudChild.age == 10 -> localExisting.age
              isThisChildDevice && cloudChild.age != 10 && cloudChild.age > 0 -> cloudChild.age
              localExisting != null && !localExisting.name.startsWith("Ребёнок #") && cloudChild.name.startsWith("Ребёнок #") -> localExisting.age
              else -> cloudChild.age
            }

            val bootPairingCode = if (isThisChildDevice) com.example.util.BootPrefs.getPairingCode(context) else ""
            val resolvedPairingCode = when {
              isThisChildDevice && bootPairingCode.isNotBlank() -> bootPairingCode
              localExisting != null && localExisting.pairingCode.isNotBlank() -> localExisting.pairingCode
              else -> cloudChild.pairingCode
            }

            val resolvedChildVer = if (isThisExactChild) {
              currentInstalledVer
            } else {
              com.example.data.cloud.RealtimeCloudRelay.normalizeAppVersion(
                cloudChild.appVersion.ifBlank { localExisting?.appVersion ?: "" }
              )
            }
            if (resolvedChildVer.isNotBlank()) {
              com.example.util.CoreEngineHotUpdater.setChildCoreVersionName(context, resolvedId, resolvedChildVer)
            }

            val resolvedBattery = when {
              isThisExactChild && !com.example.location.LiveLocationTracker.isEmulator() ->
                com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(context)
              cloudChild.batteryLevel in 1..100 -> cloudChild.batteryLevel
              localExisting != null && localExisting.batteryLevel in 1..100 -> localExisting.batteryLevel
              else -> -1
            }

            val isUpToDateNow = com.example.util.ApkUpdateInstaller.compareVersions(resolvedChildVer, currentInstalledVer) >= 0

            val sanitizedChild = when {
              isThisExactChild && cloudChild.appVersion != currentInstalledVer -> {
                cloudSync.syncChildAppVersion(resolvedId, currentInstalledVer)
                cloudChild.copy(
                  id = resolvedId,
                  name = resolvedName,
                  age = resolvedAge,
                  pairingCode = resolvedPairingCode,
                  batteryLevel = resolvedBattery,
                  isDeviceLocked = resolvedLocked,
                  allowMobileData = resolvedAllowMobileData,
                  gpsTrackingEnabled = resolvedGpsTrackingEnabled,
                  networkLocationEnabled = resolvedNetworkLocationEnabled,
                  studyModeActive = resolvedStudyMode,
                  dailyScreenLimitMinutes = resolvedDailyLimit,
                  appVersion = currentInstalledVer,
                  updatePending = false,
                  lastLocationLat = bestLat,
                  lastLocationLng = bestLng,
                  lastLocationAddress = bestAddr
                )
              }
              else -> cloudChild.copy(
                id = resolvedId,
                name = resolvedName,
                age = resolvedAge,
                pairingCode = resolvedPairingCode,
                batteryLevel = resolvedBattery,
                isDeviceLocked = resolvedLocked,
                allowMobileData = resolvedAllowMobileData,
                gpsTrackingEnabled = resolvedGpsTrackingEnabled,
                networkLocationEnabled = resolvedNetworkLocationEnabled,
                studyModeActive = resolvedStudyMode,
                dailyScreenLimitMinutes = resolvedDailyLimit,
                appVersion = resolvedChildVer,
                updatePending = if (isUpToDateNow) false else cloudChild.updatePending,
                lastLocationLat = bestLat,
                lastLocationLng = bestLng,
                lastLocationAddress = bestAddr
              )
            }

            if (localExisting == null) {
              // CRITICAL: In PARENT mode, NEVER auto-insert unknown or retained children from P2P broker!
              // In CHILD mode, only insert if this Child phone has no bound child yet or matches thisDeviceChildId.
              if (isThisChildDevice && (dao.getAllChildrenOnce().isEmpty() || sanitizedChild.id == thisDeviceChildId)) {
                dao.insertChild(sanitizedChild)
              }
            } else {
              dao.updateChild(sanitizedChild)
            }
          }

          deduplicateLocalChildrenInDb()

          // Reassign family_config only if currentActiveChildId points to a non-existent child; never overwrite a bound thisDeviceChildId!
          val allLocalNow = dao.getAllChildrenOnce()
          if (allLocalNow.isEmpty() && !isThisChildDevice) {
            if (currentCfg != null && currentCfg.currentActiveChildId != 0L) {
              dao.insertOrUpdateFamilyConfig(currentCfg.copy(currentActiveChildId = 0L, thisDeviceChildId = 0L))
            }
          } else if (currentCfg != null && allLocalNow.isNotEmpty()) {
            val localIds = allLocalNow.map { it.id }.toSet()
            val firstValidId = allLocalNow.first().id
            val newActiveId = when {
              currentCfg.selectedRole == "CHILD" && currentCfg.thisDeviceChildId > 0L -> currentCfg.thisDeviceChildId
              currentCfg.currentActiveChildId in localIds -> currentCfg.currentActiveChildId
              else -> firstValidId
            }
            val newDeviceId = when {
              currentCfg.selectedRole != "CHILD" -> 0L
              currentCfg.thisDeviceChildId > 0L -> currentCfg.thisDeviceChildId
              else -> newActiveId
            }
            if (newActiveId != currentCfg.currentActiveChildId || newDeviceId != currentCfg.thisDeviceChildId) {
              dao.insertOrUpdateFamilyConfig(
                currentCfg.copy(
                  currentActiveChildId = newActiveId,
                  thisDeviceChildId = newDeviceId
                )
              )
            }
          }
        }
      }

      // Listen for cloud app controls (Parent receives apps uploaded from child's phone)
      launch {
        try {
          dao.removeSelfAppsFromDb()
          dao.deduplicateAppsInDb()
        } catch (_: Exception) {}
        var childAppsJobs = listOf<kotlinx.coroutines.Job>()
        dao.getAllChildren().collect { children ->
          childAppsJobs.forEach { it.cancel() }
          // Pro.92: На телефоне ребёнка НЕ запускаем родительский поллинг observeAppsForChild (экономия CPU и PackageManager IPC!)
          if (dao.getFamilyConfigOnce()?.selectedRole == "CHILD") {
            childAppsJobs = emptyList()
            return@collect
          }
          childAppsJobs = children.map { child ->
            launch {
              cloudSync.observeAppsForChild(child.id).collect { rawCloudApps ->
                val cloudApps = rawCloudApps
                  .filterNot {
                    it.packageName.contains("kidsguard", ignoreCase = true) ||
                      it.appName.contains("kidsguard", ignoreCase = true) ||
                      it.appName.contains("родительский контроль", ignoreCase = true)
                  }
                  .distinctBy { it.packageName.lowercase().trim() }
                  .distinctBy { it.appName.lowercase().trim() }
                if (cloudApps.isNotEmpty()) {
                  val cfg = dao.getFamilyConfigOnce()
                  val isThisExactChildDevice = cfg?.selectedRole == "CHILD" && cfg.thisDeviceChildId == child.id
                  if (!isThisExactChildDevice) {
                    // On Parent's device, strictly replace the table for this child with ONLY the Child's apps
                    // when the remote payload actually differs from local SQLite rows.
                    val existingApps = dao.getAppsForChildOnce(child.id)
                    val existingSig = existingApps.map {
                      "${it.packageName.lowercase()}_${it.isBlocked}_${it.dailyLimitMinutes}_${it.usedMinutesToday}"
                    }
                    val cloudSig = cloudApps.map {
                      "${it.packageName.lowercase()}_${it.isBlocked}_${it.dailyLimitMinutes}_${it.usedMinutesToday}"
                    }
                    if (existingSig != cloudSig) {
                      dao.replaceChildAppsStrictlyFromRemote(child.id, cloudApps)
                    }
                  } else {
                    // CRITICAL ARCHITECTURAL RULE: On the Child device, its own PackageManager + BootPrefs
                    // are the sole authorities for installed apps & active blocks.
                    // NEVER allow an older cached APPS_LIST snapshot to overwrite isBlocked=true back to false!
                    val installedPkgSet = com.example.util.DeviceAppsProvider.getInstalledPackageSet(context)
                    val bootBlockedSet = com.example.util.BootPrefs.getBlockedPackages(context).map { it.lowercase() }.toSet()
                    val existingApps = dao.getAppsForChildOnce(child.id)
                    val validLocalApps = if (installedPkgSet.isNotEmpty()) {
                      existingApps.filter { it.packageName.trim().lowercase() in installedPkgSet }
                    } else existingApps
                    if (validLocalApps.size != existingApps.size) {
                      dao.replaceChildAppsStrictlyFromRemote(child.id, validLocalApps)
                    }
                    for (localApp in validLocalApps) {
                      val pkgKey = localApp.packageName.trim().lowercase()
                      if (pkgKey in bootBlockedSet && !localApp.isBlocked) {
                        dao.updateApp(localApp.copy(isBlocked = true))
                      }
                    }
                  }
                }
              }
            }
          }
        }
      }

      // Listen for remote chat messages from Cloud & real-time P2P Relay (strictly deduplicated via companion mutex)
      launch {
        com.example.data.cloud.RealtimeCloudRelay.incomingChatsFlow.collect { incomingMsg ->
          ingestIncomingChatIfNew(context, dao, incomingMsg)
        }
      }

      // Listen for WhatsApp-style CHAT_READ receipts (✓ -> ✓✓) from the other device
      launch {
        com.example.data.cloud.RealtimeCloudRelay.chatReadReceiptsFlow.collect { (readChildId, readerRole) ->
          val senderToMarkRead = if (readerRole.equals("CHILD", ignoreCase = true)) "PARENT" else "CHILD"
          dao.markOutgoingMessagesReadByRecipient(readChildId, senderToMarkRead)
          // Also mark across all local children in case the Parent recreated the profile with a new local ID
          for (c in dao.getAllChildrenOnce()) {
            dao.markOutgoingMessagesReadByRecipient(c.id, senderToMarkRead)
          }
        }
      }

      // Listen for synchronized CHAT_CLEAR commands from parent (clears Room DB on child phone & sibling parent phones)
      launch {
        com.example.data.cloud.RealtimeCloudRelay.chatClearedFlow.collect { (clearedChildId, clearedAtMs, clearPc) ->
          val cfg = dao.getFamilyConfigOnce()
          if (cfg?.selectedRole == "CHILD") {
            dao.deleteAllChatMessages()
            try {
              com.example.service.FloatingChatOverlayService.dismissOverlay(context)
            } catch (_: Exception) {}
          } else {
            if (clearedChildId > 0L) {
              dao.deleteChatMessagesForChild(clearedChildId)
            }
            if (clearPc) {
              dao.deletePcChatMessagesForChild(0L)
              com.example.data.pc.PcBlockerClient.clearPcChat(
                alsoClearFamilyRoom = false,
                clearedAtMs = clearedAtMs
              )
            }
          }
        }
      }

      launch {
        var childChatJobs = listOf<kotlinx.coroutines.Job>()
        dao.getAllChildren().collect { children ->
          childChatJobs.forEach { it.cancel() }
          // Pro.92: На телефоне ребёнка чат приходит мгновенно через incomingChatsFlow — не плодим фоновые поллеры!
          if (dao.getFamilyConfigOnce()?.selectedRole == "CHILD") {
            childChatJobs = emptyList()
            return@collect
          }
          childChatJobs = children.map { child ->
            launch {
              cloudSync.observeChatMessages(child.id).collect { cloudMsgs ->
                for (msg in cloudMsgs) {
                  ingestIncomingChatIfNew(context, dao, msg.copy(childId = child.id))
                }
              }
            }
          }
        }
      }

      // Listen for remote commands continuously ONLY when this device is in CHILD role!
      launch {
        var remoteCmdJob: kotlinx.coroutines.Job? = null
        dao.getFamilyConfig().collect { cfg ->
          remoteCmdJob?.cancel()
          val isChildRole = cfg?.selectedRole == "CHILD"
          val thisChildId = when {
            isChildRole && cfg != null && cfg.thisDeviceChildId > 0 -> cfg.thisDeviceChildId
            isChildRole && cfg != null && cfg.currentActiveChildId > 0 -> cfg.currentActiveChildId
            else -> 0L
          }
          if (isChildRole && thisChildId > 0) {
            remoteCmdJob = launch {
              cloudSync.observeRemoteCommands(thisChildId).collect { cmdPair ->
                if (dao.getFamilyConfigOnce()?.selectedRole != "CHILD") return@collect
                cmdPair?.let { (cmd, payload) ->
                  android.util.Log.d("Repo", "Received Cloud Command: $cmd for child $thisChildId")
                  when (cmd) {
                    "LOCK" -> {
                      com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(thisChildId, true)
                      dao.setChildDeviceLocked(thisChildId, true)
                      com.example.util.DeviceTotalLockManager.enforceTotalLock(context, "Экран заблокирован родителем")
                    }
                    "UNLOCK" -> {
                      com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(thisChildId, false)
                      dao.setChildDeviceLocked(thisChildId, false)
                      com.example.util.DeviceTotalLockManager.releaseTotalLock(context)
                    }
                    "BLOCK_APP" -> {
                      val pkg = payload.trim()
                      if (pkg.isNotBlank()) {
                        val prevBlocked = com.example.util.BootPrefs.isPackageBlocked(context, pkg)
                        val appLabel = com.example.util.DeviceUsageTracker.getFriendlyAppLabel(context, pkg)
                        com.example.util.DeviceControlDebugger.logAppBlockAudit(
                          packageName = pkg,
                          appLabel = appLabel,
                          oldBlocked = prevBlocked,
                          newBlocked = true,
                          actor = "Родитель (команда BLOCK_APP)",
                          channel = "Repository (Firebase/P2P)",
                          source = "CHILD"
                        )
                        com.example.util.BootPrefs.saveBlockedPackage(context, pkg, true, explicit = true)
                        com.example.service.KidsGuardAccessibilityService.instance?.setPackageBlockedImmediate(pkg, true)
                        dao.setAppBlockedByPackageGlobal(pkg, true)
                        val existing = dao.getAppByPackageOnce(thisChildId, pkg)
                        if (existing != null) {
                          dao.setAppBlocked(existing.id, true)
                        }
                        cloudSync.uploadChildApps(thisChildId, dao.getAppsForChildOnce(thisChildId))
                      }
                    }
                    "UNBLOCK_APP" -> {
                      val pkg = payload.trim()
                      if (pkg.isNotBlank()) {
                        val prevBlocked = com.example.util.BootPrefs.isPackageBlocked(context, pkg)
                        val appLabel = com.example.util.DeviceUsageTracker.getFriendlyAppLabel(context, pkg)
                        com.example.util.DeviceControlDebugger.logAppBlockAudit(
                          packageName = pkg,
                          appLabel = appLabel,
                          oldBlocked = prevBlocked,
                          newBlocked = false,
                          actor = "Родитель (команда UNBLOCK_APP)",
                          channel = "Repository (Firebase/P2P)",
                          source = "CHILD"
                        )
                        com.example.util.BootPrefs.saveBlockedPackage(context, pkg, false, explicit = true)
                        com.example.service.KidsGuardAccessibilityService.instance?.setPackageBlockedImmediate(pkg, false)
                        dao.setAppBlockedByPackageGlobal(pkg, false)
                        val existing = dao.getAppByPackageOnce(thisChildId, pkg)
                        if (existing != null) {
                          dao.setAppBlocked(existing.id, false)
                        }
                        cloudSync.uploadChildApps(thisChildId, dao.getAppsForChildOnce(thisChildId))
                      }
                    }
                    "LIMIT_APP", "SET_APP_LIMIT" -> {
                      val parts = payload.split("|")
                      val pkg = parts.getOrNull(0)?.trim().orEmpty()
                      val limitMin = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
                      if (pkg.isNotBlank()) {
                        com.example.util.BootPrefs.saveAppLimit(context, pkg, limitMin)
                        val existing = dao.getAppByPackageOnce(thisChildId, pkg)
                        if (existing != null) {
                          dao.setAppLimit(existing.id, limitMin)
                          cloudSync.uploadChildApps(thisChildId, dao.getAppsForChildOnce(thisChildId))
                        }
                      }
                    }
                    "TEMP_ALLOW_APP", "GRANT_TEMP_APP_ALLOW" -> {
                      val delim = if (payload.contains("|")) "|" else ":"
                      val pkg = payload.substringBefore(delim).trim()
                      val allowMin = payload.substringAfter(delim, "0").trim().toIntOrNull() ?: 0
                      if (pkg.isNotBlank()) {
                        com.example.service.KidsGuardAccessibilityService.applyRemoteOneTimeAppAllow(context, pkg, allowMin)
                      }
                    }
                    "REFRESH_APPS" -> {
                      com.example.util.DeviceUsageTracker.ensureDailyMidnightReset(context, thisChildId)
                      val realApps = com.example.util.DeviceAppsProvider.getInstalledLaunchableApps(context, thisChildId)
                      if (realApps.isNotEmpty()) {
                        val todayIso = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
                        val prevApps = dao.getAppsForChildOnce(thisChildId).associateBy { it.packageName.trim().lowercase() }
                        val bootBlocked = com.example.util.BootPrefs.getBlockedPackages(context)
                        val bootLimits = com.example.util.BootPrefs.getAppLimitsMap(context)
                        val bootUsedToday = com.example.util.BootPrefs.getAppUsedMinutesTodayMap(context, todayIso)
                        val merged = realApps.map { app ->
                          val cleanPkg = app.packageName.trim().lowercase()
                          val prev = prevApps[cleanPkg]
                          val mergedBlocked = prev?.isBlocked ?: bootBlocked.contains(cleanPkg)
                          val mergedLimit = (prev?.dailyLimitMinutes ?: 0).takeIf { it > 0 } ?: (bootLimits[cleanPkg] ?: 0)
                          val mergedUsed = maxOf(app.usedMinutesToday, prev?.usedMinutesToday ?: 0, bootUsedToday[cleanPkg] ?: 0)
                          app.copy(
                            isBlocked = mergedBlocked,
                            dailyLimitMinutes = mergedLimit,
                            usedMinutesToday = mergedUsed
                          )
                        }
                        dao.deleteAppsForChild(thisChildId)
                        dao.insertApps(merged)
                        cloudSync.uploadChildApps(thisChildId, merged)
                      }
                      com.example.util.DeviceUsageTracker.syncRealUsageStats(context, thisChildId)
                    }
                    "SET_LIMIT" -> payload.toIntOrNull()?.let {
                      com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(thisChildId, dailyScreenLimitMinutes = it)
                      com.example.util.BootPrefs.saveDailyScreenLimitMinutes(context, it)
                      dao.setChildDailyLimit(thisChildId, it)
                    }
                    "STUDY_ON" -> {
                      com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(thisChildId, studyModeActive = true)
                      dao.setChildStudyMode(thisChildId, true)
                    }
                    "STUDY_OFF" -> {
                      com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(thisChildId, studyModeActive = false)
                      dao.setChildStudyMode(thisChildId, false)
                    }
                    "NET_WIFI_ONLY" -> {
                      com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(thisChildId, allowMobileData = false)
                      com.example.util.BootPrefs.setAllowMobileData(context, false)
                      dao.setChildAllowMobileData(thisChildId, false)
                      com.example.data.cloud.RealtimeCloudRelay.getCachedChild(thisChildId)?.let { cached ->
                        com.example.data.cloud.RealtimeCloudRelay.replaceCachedChildProfile(cached.copy(allowMobileData = false))
                      }
                      com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(false, "REPO_NET_WIFI_ONLY")
                    }
                    "NET_ALL" -> {
                      com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(thisChildId, allowMobileData = true)
                      com.example.util.BootPrefs.setAllowMobileData(context, true)
                      dao.setChildAllowMobileData(thisChildId, true)
                      com.example.data.cloud.RealtimeCloudRelay.getCachedChild(thisChildId)?.let { cached ->
                        com.example.data.cloud.RealtimeCloudRelay.replaceCachedChildProfile(cached.copy(allowMobileData = true))
                      }
                      com.example.data.cloud.DirectP2pSocketEngine.setAllowMobileData(true, "REPO_NET_ALL")
                    }
                    "GPS_TRACKING_ON" -> {
                      com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(thisChildId, gpsTrackingEnabled = true)
                      com.example.util.BootPrefs.setGpsTrackingEnabled(context, true)
                      com.example.location.LiveLocationTracker.setGpsTrackingAllowed(true)
                      dao.setChildGpsTrackingEnabled(thisChildId, true)
                    }
                    "GPS_TRACKING_OFF" -> {
                      com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(thisChildId, gpsTrackingEnabled = false)
                      com.example.util.BootPrefs.setGpsTrackingEnabled(context, false)
                      com.example.location.LiveLocationTracker.setGpsTrackingAllowed(false)
                      dao.setChildGpsTrackingEnabled(thisChildId, false)
                    }
                    "NETWORK_LOC_ON" -> {
                      com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(thisChildId, networkLocationEnabled = true)
                      com.example.util.BootPrefs.setNetworkLocationEnabled(context, true)
                      com.example.location.LiveLocationTracker.setNetworkLocationAllowed(true)
                      dao.setChildNetworkLocationEnabled(thisChildId, true)
                    }
                    "NETWORK_LOC_OFF" -> {
                      com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(thisChildId, networkLocationEnabled = false)
                      com.example.util.BootPrefs.setNetworkLocationEnabled(context, false)
                      com.example.location.LiveLocationTracker.setNetworkLocationAllowed(false)
                      dao.setChildNetworkLocationEnabled(thisChildId, false)
                    }
                    "LOUD_RING" -> {
                      triggerDeviceLoudAlarm()
                    }
                    "STOP_LOUD_RING" -> {
                      stopDeviceLoudAlarm()
                    }
                    "START_LIVE_STREAM" -> {
                      if (com.example.service.KidsGuardAccessibilityService.instance == null) {
                        com.example.service.KidsGuardAccessibilityService.activateLiveStreamingWindow(120_000L)
                      }
                    }
                    "STOP_LIVE_STREAM" -> {
                      com.example.service.KidsGuardAccessibilityService.stopLiveStreamingWindow()
                    }
                    "PARENT_SESSION_START" -> {
                      com.example.data.cloud.DirectP2pSocketEngine.setParentSessionActive(true)
                      com.example.data.cloud.DirectP2pSocketEngine.markParentPresenceActive(thisChildId)
                      val sessBatt = com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(context)
                      dao.updateChildBattery(thisChildId, sessBatt)
                      cloudSync.upsertBatteryLevel(thisChildId, sessBatt)
                      com.example.data.cloud.RealtimeCloudRelay.publishChildPong(thisChildId)
                      cloudSync.clearRemoteCommand(thisChildId)
                    }
                    "PARENT_SESSION_STOP" -> {
                      com.example.data.cloud.DirectP2pSocketEngine.setParentSessionActive(false)
                      cloudSync.clearRemoteCommand(thisChildId)
                    }
                    "PING" -> {
                      com.example.data.cloud.DirectP2pSocketEngine.markParentPresenceActive(thisChildId)
                      val batt = com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(context)
                      dao.updateChildBattery(thisChildId, batt)
                      cloudSync.upsertBatteryLevel(thisChildId, batt)
                      com.example.data.cloud.RealtimeCloudRelay.publishChildPong(thisChildId)
                      cloudSync.clearRemoteCommand(thisChildId)
                    }
                    "CONFIGURE_VPS" -> {
                      try {
                        val j = org.json.JSONObject(payload)
                        com.example.data.cloud.DirectP2pSocketEngine.configureVpsRelay(
                          enabled = j.optBoolean("enabled", false),
                          host = j.optString("host", ""),
                          port = j.optInt("port", 443),
                          password = j.optString("password", "1234"),
                          roomCode = j.optString("roomCode", "101-701")
                        )
                      } catch (_: Exception) {}
                    }
                    "REQUEST_POWER_STATS" -> {
                      com.example.data.cloud.DirectP2pSocketEngine.markParentPresenceActive(thisChildId)
                      val reading = com.example.util.AppEnergyMeter.read(context)
                      com.example.data.cloud.RealtimeCloudRelay.publishPowerStats(
                        childId = thisChildId,
                        appPercent = reading?.appPercent ?: -1,
                        mahPerHour = reading?.mahPerHour ?: 0f,
                        percentPerHour = reading?.percentPerHour ?: 0f,
                        dnsVpnActive = com.example.service.KidsGuardDnsFilterVpnService.isRunning
                      )
                      cloudSync.clearRemoteCommand(thisChildId)
                    }
                    "REQUEST_GPS_NOW", "REQUEST_NETWORK_LOC_NOW", "REQUEST_OFFLINE_SYNC" -> {
                      val gpsAllowed = com.example.location.LiveLocationTracker.isGpsTrackingAllowed
                      val netAllowed = com.example.location.LiveLocationTracker.isNetworkLocationAllowed
                      if (!com.example.location.LiveLocationTracker.isEmulator() && (gpsAllowed || netAllowed)) {
                        val batt = com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(context)
                        dao.updateChildBattery(thisChildId, batt)
                        cloudSync.upsertBatteryLevel(thisChildId, batt)
                        val loc = when {
                          gpsAllowed && cmd != "REQUEST_NETWORK_LOC_NOW" -> {
                            com.example.location.LiveLocationTracker.getBestImmediateLocation(context)
                              ?: (if (netAllowed) com.example.location.LiveLocationTracker.awaitLowPowerNetworkOrCellLocation(context, 5_000L) else null)
                          }
                          netAllowed -> {
                            com.example.location.LiveLocationTracker.awaitLowPowerNetworkOrCellLocation(context, 6_000L)
                          }
                          else -> null
                        }
                        loc?.let {
                          val addr = com.example.location.LiveLocationTracker.reverseGeocodeExact(context, it.latitude, it.longitude)
                          dao.updateChildLocation(thisChildId, it.latitude, it.longitude, addr, System.currentTimeMillis())
                          cloudSync.updateLocation(thisChildId, it.latitude, it.longitude, addr)
                        }
                      }
                      com.example.data.cloud.OfflineStoreAndForwardManager.flushUnsyncedHistoryToParent(context, thisChildId)
                    }
                    "UPDATE_APP", "APP_UPDATE" -> {
                      cloudSync.clearRemoteCommand(thisChildId)
                      dao.setChildUpdatePending(thisChildId, true)
                      val targetVer = if (payload.contains("|")) payload.substringBefore("|").trim() else ""
                      val rawUrl = if (payload.contains("|")) payload.substringAfter("|").trim() else payload.trim()
                      val targetUrl = rawUrl.ifBlank { com.example.util.ApkUpdateInstaller.SHARED_APK_URL }
                      com.example.util.ApkUpdateInstaller.downloadAndInstallLatestApk(
                        context = context,
                        customUrl = targetUrl,
                        isSilentChildUpdate = true,
                        targetChildId = thisChildId,
                        targetVersionOverride = targetVer
                      )
                    }
                  }
                }
              }
            }
          }
        }
      }

      // Listen for real-time incoming alerts from P2P Relay (instant SOS & coordinate sync)
      launch {
        com.example.data.cloud.RealtimeCloudRelay.incomingAlertsFlow.collect { alert ->
          ingestIncomingAlertIfNew(context, dao, alert)
        }
      }

      // Listen for remote alerts (including REMOTE_UPDATE_COMPLETED from Child phone)
      launch {
        cloudSync.observeAlerts().collect { remoteAlerts ->
          for (alert in remoteAlerts) {
            ingestIncomingAlertIfNew(context, dao, alert)
          }
        }
      }

      // Listen for incoming offline store-and-forward bundles on Parent device
      launch {
        com.example.data.cloud.DirectP2pSocketEngine.incomingOfflineBundlesFlow.collect { bundleMsg ->
          com.example.data.cloud.OfflineStoreAndForwardManager.ingestOfflineBundleOnParent(context, bundleMsg)
        }
      }
    }
    }
  }

  // Family & Multi-Child management
  val familyConfig: Flow<FamilyConfigEntity?> = dao.getFamilyConfig()
  val allChildren: Flow<List<ChildProfileEntity>> = dao.getAllChildren()
  val allOfflineActivityLogs = dao.getAllOfflineActivityLogs()

  fun getOfflineActivityLogsForChild(childId: Long) = dao.getOfflineActivityLogsForChild(childId)

  suspend fun getFamilyConfigOnce(): FamilyConfigEntity? = dao.getFamilyConfigOnce()

  suspend fun setDeviceRole(role: String, preferredChildId: Long = 0L) {
    val bootCfg = com.example.util.BootPrefs.load(context)
    val cfg = dao.getFamilyConfigOnce()
    val effectivePermanentRole = bootCfg.permanentHardwareRole.ifBlank {
      when {
        cfg?.selectedRole == "CHILD" && (cfg.thisDeviceChildId > 0L || bootCfg.childId > 0L) -> "CHILD"
        cfg?.selectedRole == "PARENT" -> "PARENT"
        else -> ""
      }
    }

    if (role == "CHILD") {
      val activeId = preferredChildId.takeIf { it > 0 }
        ?: bootCfg.childId.takeIf { it > 0 }
        ?: cfg?.thisDeviceChildId?.takeIf { it > 0 }
        ?: cfg?.currentActiveChildId?.takeIf { it > 0 }
        ?: dao.getAllChildrenOnce().lastOrNull()?.id
        ?: 1L
      dao.setDeviceRole("CHILD")
      com.example.util.BootPrefs.save(context, "CHILD", activeId)
      // If this phone's permanent hardware role is PARENT, never overwrite the Child's database with the Parent phone's hardware/apps!
      if (effectivePermanentRole == "PARENT") {
        com.example.data.cloud.DirectP2pSocketEngine.updateRole("CHILD", activeId)
        return
      }
      com.example.util.BootPrefs.savePermanentHardwareRole(context, "CHILD", activeId)
      com.example.data.cloud.DirectP2pSocketEngine.updateRole("CHILD", activeId)
      bindThisDeviceToChild(activeId)
    } else if (role == "PARENT") {
      dao.setDeviceRole("PARENT")
      // If this physical phone is the CHILD's phone and the parent entered PIN for temporary admin inspection:
      // DO NOT wipe thisDeviceChildId, DO NOT stop KidsGuardBackgroundService, and DO NOT overwrite BootPrefs role
      // so closing/reopening the app on the child's phone always returns straight to Child mode!
      if (effectivePermanentRole == "CHILD") {
        val childId = bootCfg.childId.takeIf { it > 0L } ?: cfg?.thisDeviceChildId ?: 0L
        com.example.util.BootPrefs.savePermanentHardwareRole(context, "CHILD", childId)
        return
      }
      // Physical PARENT phone:
      com.example.util.BootPrefs.savePermanentHardwareRole(context, "PARENT", 0L)
      com.example.util.BootPrefs.save(context, "PARENT", 0L)
      com.example.data.cloud.DirectP2pSocketEngine.updateRole("PARENT", 0L)
      dao.setThisDeviceChildId(0L)
      com.example.service.LockOverlayService.stop(context)
      com.example.service.KidsGuardBackgroundService.stop(context)
      for (child in dao.getAllChildrenOnce()) {
        cloudSync.sendRemoteCommand(child.id, "REFRESH_APPS", "")
      }
    }
  }

  suspend fun restoreChildRoleOnLaunchIfPermanentChild(): Boolean {
    val bootCfg = com.example.util.BootPrefs.load(context)
    val cfg = dao.getFamilyConfigOnce()
    if (cfg != null && cfg.parentMasterPin.length in 4..8) {
      com.example.util.BootPrefs.saveMasterPin(context, cfg.parentMasterPin)
    }
    val isPermanentChild = bootCfg.permanentHardwareRole == "CHILD" ||
      (bootCfg.permanentHardwareRole.isBlank() && (cfg?.selectedRole == "CHILD" || bootCfg.role == "CHILD"))
    if (isPermanentChild) {
      val boundId = bootCfg.childId.takeIf { it > 0L }
        ?: cfg?.thisDeviceChildId?.takeIf { it > 0L }
        ?: cfg?.currentActiveChildId?.takeIf { it > 0L }
        ?: dao.getAllChildrenOnce().firstOrNull()?.id
        ?: 1L
      com.example.util.BootPrefs.savePermanentHardwareRole(context, "CHILD", boundId)
      com.example.util.BootPrefs.save(context, "CHILD", boundId)
      if (cfg?.selectedRole != "CHILD" || cfg.thisDeviceChildId <= 0L) {
        dao.setDeviceRole("CHILD")
        dao.setThisDeviceChildId(boundId)
        dao.setActiveChildId(boundId)
      }
      com.example.data.cloud.DirectP2pSocketEngine.updateRole("CHILD", boundId)
      return true
    }
    if (bootCfg.permanentHardwareRole == "PARENT" || cfg?.selectedRole == "PARENT") {
      com.example.util.BootPrefs.savePermanentHardwareRole(context, "PARENT", 0L)
      com.example.util.BootPrefs.save(context, "PARENT", 0L)
    }
    return false
  }

  suspend fun setActiveChild(childId: Long) {
    dao.setActiveChildId(childId)
    val cfg = dao.getFamilyConfigOnce()
    val bootCfg = com.example.util.BootPrefs.load(context)
    if (cfg?.selectedRole == "CHILD" && bootCfg.permanentHardwareRole != "PARENT" && childId > 0L && cfg.thisDeviceChildId != childId) {
      bindThisDeviceToChild(childId)
    }
  }

  suspend fun bindThisDeviceToChild(childId: Long) {
    if (childId <= 0L) return
    val bootCfg = com.example.util.BootPrefs.load(context)
    // HARD GUARD: Never allow a Parent phone to overwrite a Child profile with the Parent phone's model/battery/apps!
    if (bootCfg.permanentHardwareRole == "PARENT") {
      return
    }
    val prevCfg = dao.getFamilyConfigOnce()
    val prevBoundId = prevCfg?.thisDeviceChildId ?: 0L
    dao.setThisDeviceChildId(childId)
    dao.setActiveChildId(childId)
    com.example.util.BootPrefs.savePermanentHardwareRole(context, "CHILD", childId)
    com.example.util.BootPrefs.save(context, "CHILD", childId)

    // Ensure phone is unlocked when binding to Child mode unless parent explicitly locks it later
    dao.setChildDeviceLocked(childId, false)
    com.example.util.DeviceTotalLockManager.releaseTotalLock(context)

    if (prevBoundId > 0L && prevBoundId != childId) {
      dao.updateChildBattery(prevBoundId, -1)
      com.example.data.cloud.RealtimeCloudRelay.publishChildFields(prevBoundId, mapOf("batteryLevel" to -1))
    }

    val model = "${android.os.Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${android.os.Build.MODEL}".trim()
    dao.markChildPaired(childId, model)
    val child = dao.getChildByIdOnce(childId)
    if (child != null) {
      cloudSync.markChildPaired(child.id, child.pairingCode, model)
    }
    if (!com.example.location.LiveLocationTracker.isEmulator()) {
      val apkVer = com.example.util.AppVersionInfo.installedApkVersion(context)
      com.example.service.KidsGuardBackgroundService.start(context, childId)
      val batt = com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(context)
      dao.updateChildBattery(childId, batt)
      dao.updateChildAppVersion(childId, apkVer)
      cloudSync.upsertBatteryLevel(childId, batt)
      cloudSync.syncChildAppVersion(childId, apkVer)
      val realApps = com.example.util.DeviceAppsProvider.getInstalledLaunchableApps(context, childId)
      if (realApps.isNotEmpty()) {
        val prevApps = dao.getAppsForChildOnce(childId).associateBy { it.packageName.trim().lowercase() }
        val mergedApps = realApps.map { app ->
          val prev = prevApps[app.packageName.trim().lowercase()]
          if (prev != null) {
            app.copy(
              isBlocked = prev.isBlocked,
              dailyLimitMinutes = prev.dailyLimitMinutes,
              usedMinutesToday = maxOf(app.usedMinutesToday, prev.usedMinutesToday)
            )
          } else app
        }
        dao.deleteAppsForChild(childId)
        dao.insertApps(mergedApps)
        cloudSync.uploadChildApps(childId, mergedApps)
      }
    }
  }

  suspend fun updateMasterPin(pin: String) {
    val cleanPin = pin.filter { it.isDigit() }
    if (cleanPin.length !in 4..8) return
    val nowMs = System.currentTimeMillis()
    dao.updateMasterPin(cleanPin)
    dao.updateChildUninstallPin(cleanPin)
    com.example.util.BootPrefs.saveMasterPinWithTimestamp(
      context = context,
      pin = cleanPin,
      updatedAtMs = nowMs,
      explicitUserChange = true
    )
    com.example.util.BootPrefs.resetPinFailures(context)
    val parentModel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim().ifBlank { "Родитель" }
    com.example.util.DeviceControlDebugger.logEventImmediate(
      action = "СМЕНА_PIN",
      details = "Родитель ($parentModel) изменил единый PIN-код (длина ${cleanPin.length} цифр) — синхронизация на все устройства",
      status = "SUCCESS",
      source = "PARENT"
    )
    val children = dao.getAllChildrenOnce()
    for (child in children) {
      cloudSync.sendRemoteCommand(child.id, "SET_MASTER_PIN", cleanPin)
      com.example.data.cloud.RealtimeCloudRelay.publishRetainedMasterPinSync(
        childId = child.id,
        rawPairingCode = child.pairingCode,
        cleanPin = cleanPin,
        pinUpdatedAtMs = nowMs
      )
      com.example.data.cloud.RealtimeCloudRelay.publishAuthoritativeParentPolicy(
        childId = child.id,
        isExplicitUserChange = false,
        explicitUnblockedPackages = emptySet(),
        pinExplicitlyUpdated = true
      )
    }
  }

  suspend fun deduplicateLocalChildrenInDb() {
    val allLocal = dao.getAllChildrenOnce()
    if (allLocal.size <= 1) return
    val cfg = dao.getFamilyConfigOnce()
    val preferredId = when {
      cfg?.selectedRole == "CHILD" && cfg.thisDeviceChildId > 0L -> cfg.thisDeviceChildId
      (cfg?.currentActiveChildId ?: 0L) > 0L -> cfg!!.currentActiveChildId
      else -> 0L
    }

    // Sort so preferredId or paired profile with real name comes first
    val sorted = allLocal.sortedWith(
      compareByDescending<ChildProfileEntity> { it.id == preferredId }
        .thenByDescending { com.example.data.cloud.RealtimeCloudRelay.isRealCustomChildName(it.name) }
        .thenByDescending { it.isPaired && !it.deviceModel.contains("Ожидание", ignoreCase = true) }
        .thenBy { it.id }
    )

    val canonicalList = mutableListOf<ChildProfileEntity>()
    for (item in sorted) {
      val codeClean = item.pairingCode.replace("-", "").replace(" ", "").uppercase()
      val nameClean = item.name.trim().lowercase()
      val realName = com.example.data.cloud.RealtimeCloudRelay.isRealCustomChildName(item.name)

      val matchIdx = canonicalList.indexOfFirst { c ->
        val cCode = c.pairingCode.replace("-", "").replace(" ", "").uppercase()
        val cName = c.name.trim().lowercase()
        (codeClean.length >= 6 && cCode == codeClean) ||
          ((codeClean.length < 6 || cCode.length < 6) && realName && com.example.data.cloud.RealtimeCloudRelay.isRealCustomChildName(c.name) && cName == nameClean) ||
          (cfg?.selectedRole == "CHILD" && preferredId > 0L) // On a Child phone, keep strictly 1 bound child profile!
      }

      if (matchIdx < 0) {
        canonicalList.add(item)
      } else {
        val canon = canonicalList[matchIdx]
        val merged = canon.copy(
          name = if (com.example.data.cloud.RealtimeCloudRelay.isRealCustomChildName(canon.name)) canon.name else item.name,
          age = if (canon.age != 10 && canon.age > 0) canon.age else item.age,
          deviceModel = if (canon.isPaired && !canon.deviceModel.contains("Ожидание", ignoreCase = true)) canon.deviceModel else item.deviceModel,
          pairingCode = canon.pairingCode.ifBlank { item.pairingCode },
          isPaired = canon.isPaired || item.isPaired,
          batteryLevel = if (canon.batteryLevel in 1..100) canon.batteryLevel else item.batteryLevel,
          lastLocationLat = if (canon.lastLocationLat != 0.0) canon.lastLocationLat else item.lastLocationLat,
          lastLocationLng = if (canon.lastLocationLng != 0.0) canon.lastLocationLng else item.lastLocationLng,
          lastLocationAddress = if (canon.lastLocationLat != 0.0) canon.lastLocationAddress else item.lastLocationAddress,
          lastLocationTime = maxOf(canon.lastLocationTime, item.lastLocationTime),
          appVersion = if (com.example.util.ApkUpdateInstaller.compareVersions(item.appVersion, canon.appVersion) >= 0) item.appVersion else canon.appVersion
        )
        canonicalList[matchIdx] = merged
        dao.updateChild(merged)
        if (item.id != canon.id) {
          dao.deleteChildById(item.id)
        }
      }
    }
  }

  // Generate a new 6-digit pairing code and add a new child profile.
  // CRITICAL: NEVER adopt an existing paired profile from the P2P broker just because the name matches!
  // Pairing MUST always require explicit entry of the 6-digit pairing code on the Child phone.
  suspend fun addNewChild(name: String, age: Int, dailyLimitMinutes: Int = 120): Long {
    val cleanName = name.trim()
    val existingSameNameLocal = dao.getAllChildrenOnce().firstOrNull {
      it.name.trim().equals(cleanName, ignoreCase = true)
    }

    if (existingSameNameLocal != null) {
      val updatedExisting = existingSameNameLocal.copy(
        name = cleanName,
        age = age,
        dailyScreenLimitMinutes = dailyLimitMinutes.coerceIn(30, 360),
        appVersion = com.example.BuildConfig.VERSION_NAME
      )
      dao.updateChild(updatedExisting)
      deduplicateLocalChildrenInDb()
      dao.setActiveChildId(existingSameNameLocal.id)
      cloudSync.upsertChildProfile(updatedExisting)
      return existingSameNameLocal.id
    }

    val existingIds = (
      dao.getAllChildrenOnce().map { it.id } +
        com.example.data.cloud.RealtimeCloudRelay.liveChildrenFlow.value.map { it.id }
      ).toSet()
    val nextId = ((existingIds.maxOrNull() ?: 1L) + 1L).coerceAtLeast(2L)
    val prefixTwo = Random.nextInt(10, 99)
    val suffixThree = Random.nextInt(100, 999)
    val idDigit = (nextId % 10L).toInt()
    val code = "$prefixTwo$idDigit-$suffixThree"

    val child = ChildProfileEntity(
      id = nextId,
      name = cleanName,
      age = age,
      deviceModel = "Ожидание сопряжения",
      pairingCode = code,
      isPaired = false,
      batteryLevel = -1,
      dailyScreenLimitMinutes = dailyLimitMinutes.coerceIn(30, 360),
      usedScreenTimeMinutes = 0,
      lastLocationLat = 0.0,
      lastLocationLng = 0.0,
      lastLocationAddress = "Ожидание точного GPS-сигнала с телефона ребёнка...",
      appVersion = com.example.BuildConfig.VERSION_NAME,
      colorHex = when (Random.nextInt(4)) {
        0 -> 0xFF0EA5E9
        1 -> 0xFF10B981
        2 -> 0xFF8B5CF6
        else -> 0xFFF59E0B
      }
    )
    val newId = dao.insertChild(child).takeIf { it > 0L } ?: nextId
    val finalCode = if (newId != nextId) {
      "$prefixTwo${(newId % 10L).toInt()}-$suffixThree"
    } else {
      code
    }
    val savedChild = child.copy(id = newId, pairingCode = finalCode, batteryLevel = -1)
    if (newId != nextId) {
      dao.updateChild(savedChild)
    }

    dao.setActiveChildId(newId)
    cloudSync.upsertChildProfile(savedChild)

    val isChildDevice = dao.getFamilyConfigOnce()?.selectedRole == "CHILD"
    if (isChildDevice) {
      bindThisDeviceToChild(newId)
    }

    addAlert(
      childId = newId,
      type = "CHILD_ADDED",
      title = "Добавлен профиль: $cleanName",
      message = "Создан профиль ребенка. Код для подключения на телефоне ребенка: $finalCode"
    )

    return newId
  }

  /**
   * Подключение второго родителя (Мать и Отец) к уже настроенному телефону ребёнка
   * строго по его 6-значному коду привязки с автоматической загрузкой всех текущих блокировок и лимитов.
   */
  suspend fun connectSecondParentByCode(pairingCodeInput: String, customNameInput: String = ""): Long? {
    val numericDigits = pairingCodeInput.filter { it.isDigit() }
    if (numericDigits.length != 6) return null
    val formattedCode = "${numericDigits.take(3)}-${numericDigits.substring(3)}"

    // 1. Проверяем, нет ли уже локально профиля с этим 6-значным кодом
    val existingLocalByCode = dao.getAllChildrenOnce().firstOrNull {
      it.pairingCode.replace("-", "").replace(" ", "").uppercase() == numericDigits
    }
    if (existingLocalByCode != null) {
      val updated = if (customNameInput.isNotBlank()) {
        existingLocalByCode.copy(name = customNameInput.trim(), isPaired = true)
      } else {
        existingLocalByCode.copy(isPaired = true)
      }
      dao.updateChild(updated)
      dao.setActiveChildId(updated.id)
      com.example.data.cloud.RealtimeCloudRelay.authorizeChildId(updated.id)
      cloudSync.sendRemoteCommand(updated.id, "PING", "1")
      cloudSync.sendRemoteCommand(updated.id, "REFRESH_APPS", "")
      return updated.id
    }

    // 2. Ищем профиль ребёнка в P2P/VPS/LAN по 6-значному коду
    val remoteChild = cloudSync.findChildByPairingCode(formattedCode)
    val encodedIdDigit = numericDigits[2].digitToIntOrNull()?.toLong() ?: 2L
    val targetId = remoteChild?.id ?: if (encodedIdDigit in 1L..9L) encodedIdDigit else 2L
    val resolvedName = when {
      customNameInput.isNotBlank() -> customNameInput.trim()
      remoteChild != null && com.example.data.cloud.RealtimeCloudRelay.isRealCustomChildName(remoteChild.name) -> remoteChild.name
      else -> "Ребёнок #$targetId"
    }

    val existingById = dao.getChildByIdOnce(targetId)
    val finalId = if (existingById != null && existingById.pairingCode.replace("-", "").replace(" ", "") != numericDigits) {
      val allIds = dao.getAllChildrenOnce().map { it.id }.toSet()
      ((allIds.maxOrNull() ?: targetId) + 1L).coerceAtLeast(2L)
    } else {
      targetId
    }

    val profileToSave = (remoteChild ?: ChildProfileEntity(
      id = finalId,
      name = resolvedName,
      age = 10,
      deviceModel = "Синхронизация с телефоном ребёнка...",
      pairingCode = formattedCode,
      isPaired = true,
      batteryLevel = -1,
      dailyScreenLimitMinutes = 120,
      usedScreenTimeMinutes = 0,
      appVersion = com.example.BuildConfig.VERSION_NAME
    )).copy(
      id = finalId,
      name = resolvedName,
      pairingCode = formattedCode,
      isPaired = true
    )

    if (dao.getChildByIdOnce(finalId) == null) {
      dao.insertChild(profileToSave)
    } else {
      dao.updateChild(profileToSave)
    }
    dao.setActiveChildId(finalId)
    com.example.data.cloud.RealtimeCloudRelay.authorizeChildId(finalId)
    com.example.data.cloud.RealtimeCloudRelay.authorizeChildId(targetId)
    com.example.data.cloud.RealtimeCloudRelay.publishChildProfile(profileToSave, false)

    // 3. Запрашиваем у телефона ребёнка полный актуальный список приложений со всеми текущими блокировками и статус
    cloudSync.sendRemoteCommand(targetId, "PING", "1")
    cloudSync.sendRemoteCommand(targetId, "REFRESH_APPS", "")
    if (finalId != targetId) {
      cloudSync.sendRemoteCommand(finalId, "PING", "1")
      cloudSync.sendRemoteCommand(finalId, "REFRESH_APPS", "")
    }

    com.example.util.DeviceControlDebugger.logEvent(
      "ВТОРОЙ_РОДИТЕЛЬ_ПОДКЛЮЧЕН",
      "Подключён профиль ребёнка «$resolvedName» по 6-значному коду $formattedCode. Запрошены текущие блокировки приложений.",
      "SUCCESS",
      "PARENT"
    )
    addAlert(
      childId = finalId,
      type = "SECOND_PARENT_LINKED",
      title = "Подключен телефон ребёнка: $resolvedName",
      message = "Второй родитель подключился по коду $formattedCode. Текущие блокировки приложений синхронизируются автоматически."
    )
    return finalId
  }

  suspend fun syncRealAppsForChild(childId: Long): List<AppControlEntity> {
    val cfg = dao.getFamilyConfigOnce()
    val isThisChildDevice = !com.example.location.LiveLocationTracker.isEmulator() &&
      cfg?.selectedRole == "CHILD" &&
      (cfg.thisDeviceChildId == childId || cfg.thisDeviceChildId <= 0L)
    if (!isThisChildDevice) {
      // On Parent's phone or Emulator, request the real Child phone to scan and upload its apps!
      cloudSync.sendRemoteCommand(childId, "REFRESH_APPS", "")
      return dao.getAppsForChildOnce(childId)
    }
    val realApps = com.example.util.DeviceAppsProvider.getInstalledLaunchableApps(context, childId)
    if (realApps.isNotEmpty()) {
      val bootBlockedSet = com.example.util.BootPrefs.getBlockedPackages(context).map { it.lowercase() }.toSet()
      val allDbApps = dao.getAllAppsOnce()
      val anyDbBlocked = allDbApps.filter { it.isBlocked }.map { it.packageName.trim().lowercase() }.toSet()
      val prevApps = dao.getAppsForChildOnce(childId).associateBy { it.packageName.trim().lowercase() }
      val merged = realApps.map { app ->
        val key = app.packageName.trim().lowercase()
        val prev = prevApps[key]
        val mustBeBlocked = (prev?.isBlocked == true) || (key in bootBlockedSet) || (key in anyDbBlocked)
        if (prev != null) {
          app.copy(
            isBlocked = mustBeBlocked,
            dailyLimitMinutes = prev.dailyLimitMinutes,
            usedMinutesToday = maxOf(app.usedMinutesToday, prev.usedMinutesToday)
          )
        } else {
          app.copy(isBlocked = mustBeBlocked)
        }
      }
      dao.replaceChildAppsStrictlyFromRemote(childId, merged)
      cloudSync.uploadChildApps(childId, merged)
      return merged
    }
    return realApps
  }

  suspend fun deleteChild(child: ChildProfileEntity) {
    // 1. Delete immediately from Local Room DB & stop Firestore listeners
    com.example.data.cloud.FirestoreCloudBridge.stopParentListenersForChild(child.id)
    dao.deleteChildById(child.id)
    dao.deleteAppsForChild(child.id)
    dao.deleteGeofencesForChild(child.id)
    dao.deleteAlertsForChild(child.id)
    dao.deleteOfflineActivityLogsForChild(child.id)
    dao.deleteOfflineLocationPointsForChild(child.id)
    dao.deleteOfflineScreenshotsForChild(child.id)
    com.example.util.ScreenShotManager.clearForChild(child.id)
    if (dao.getAllChildrenOnce().isEmpty()) {
      com.example.util.ScreenShotManager.clearAllCapturedScreens()
      com.example.data.cloud.RealtimeCloudRelay.clearAllChildrenCache()
    }

    // 2. Permanently delete from P2P Relay so it NEVER returns!
    try {
      cloudSync.deleteChildFromCloud(child.id)
    } catch (e: Exception) {
      android.util.Log.e("ParentalRepo", "Error deleting child from cloud: ${e.message}")
    }
  }

  suspend fun updateChild(child: ChildProfileEntity) {
    dao.updateChild(child)
  }

  suspend fun updateExistingChildProfile(
    childId: Long,
    newName: String,
    newAge: Int,
    newDailyLimitMinutes: Int,
    newPairingCode: String
  ): ChildProfileEntity? {
    val existing = dao.getChildByIdOnce(childId) ?: return null
    val cleanDigits = newPairingCode.filter { it.isDigit() }.take(6)
    val formattedCode = when {
      cleanDigits.length == 6 -> "${cleanDigits.take(3)}-${cleanDigits.substring(3)}"
      newPairingCode.trim().isNotBlank() -> newPairingCode.trim()
      else -> existing.pairingCode
    }
    val oldCodeDigits = existing.pairingCode.filter { it.isDigit() }
    val codeChanged = cleanDigits.length == 6 && cleanDigits != oldCodeDigits

    val updated = existing.copy(
      name = newName.trim().ifBlank { existing.name },
      age = newAge.coerceIn(3, 18),
      dailyScreenLimitMinutes = newDailyLimitMinutes.coerceIn(15, 720),
      pairingCode = formattedCode
    )
    dao.updateChild(updated)
    com.example.data.cloud.RealtimeCloudRelay.publishChildProfile(updated, false)

    if (codeChanged) {
      cloudSync.sendRemoteCommand(childId, "SET_PAIRING_CODE", formattedCode)
      com.example.data.cloud.DirectP2pSocketEngine.requestPairingCodeDiscovery(formattedCode)
    }
    cloudSync.sendRemoteCommand(childId, "PING", "1")
    cloudSync.sendRemoteCommand(childId, "TAKE_SCREENSHOT", "1")
    cloudSync.sendRemoteCommand(childId, "REQUEST_POWER_STATS", "1")

    com.example.util.DeviceControlDebugger.logEvent(
      "ПРОФИЛЬ_ОБНОВЛЕН",
      "Обновлён профиль «${updated.name}» (${updated.age} лет, лимит ${updated.dailyScreenLimitMinutes} мин, код ${updated.pairingCode})",
      "SUCCESS",
      "PARENT"
    )
    return updated
  }

  // Device Pairing Handshake (checks LAN UDP, P2P TCP Relay, Local DB, and 6-digit deterministic fallback)
  suspend fun pairChildDevice(code: String, deviceModel: String): ChildProfileEntity? {
    val clean = code.trim().replace(" ", "")
    val digitsOnly = clean.replace("-", "").uppercase()
    val numericDigits = clean.filter { it.isDigit() }
    val formattedInputCode = if (numericDigits.length == 6) {
      "${numericDigits.take(3)}-${numericDigits.substring(3)}"
    } else {
      clean
    }

    // Purge any stale cached profiles on this Child device before binding the new 6-digit pairingCode
    com.example.data.cloud.RealtimeCloudRelay.clearAllChildrenCache()
    if (formattedInputCode.isNotBlank()) {
      com.example.util.BootPrefs.savePairingCode(context, formattedInputCode)
    }

    // Step 1: Look up in P2P Relay & LAN UDP (CRITICAL: Allows pairing between DIFFERENT physical phones!)
    var child: ChildProfileEntity? = cloudSync.findChildByPairingCode(formattedInputCode)

    // Step 2: If not found in cloud/LAN yet, check local DB (tolerant to hyphens/spaces)
    if (child == null) {
      child = dao.findChildByPairingCode(clean)
      if (child == null && numericDigits.length == 6) {
        child = dao.findChildByPairingCode(formattedInputCode)
      }
      if (child == null) {
        child = dao.findChildByPairingCode(digitsOnly)
      }
      if (child == null && digitsOnly.isNotEmpty()) {
        child = dao.getAllChildrenOnce().firstOrNull {
          it.pairingCode.replace("-", "").replace(" ", "").uppercase() == digitsOnly
        }
      }
      // If still not found by code, reuse existing local child row on this Child phone and overwrite its pairingCode!
      if (child == null && numericDigits.length == 6) {
        val existingOnThisChildPhone = dao.getAllChildrenOnce().firstOrNull()
        if (existingOnThisChildPhone != null) {
          child = existingOnThisChildPhone.copy(pairingCode = formattedInputCode)
        }
      }
    }

    // Step 3: Zero-Failure Fallback for valid 6-digit pairing code (e.g. "482-915" or "482915")
    if (child == null && numericDigits.length == 6) {
      val encodedIdDigit = numericDigits[2].digitToIntOrNull()?.toLong() ?: 2L
      val fallbackId = if (encodedIdDigit in 1L..9L) encodedIdDigit else 2L
      child = ChildProfileEntity(
        id = fallbackId,
        name = "Ребёнок #$fallbackId",
        age = 10,
        deviceModel = deviceModel,
        pairingCode = formattedInputCode,
        isPaired = true,
        batteryLevel = com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(context),
        dailyScreenLimitMinutes = 120,
        usedScreenTimeMinutes = 0,
        appVersion = com.example.BuildConfig.VERSION_NAME
      )
    }

    if (child != null) {
      val effectiveVer = com.example.util.AppVersionInfo.installedApkVersion(context)
      val currentBattery = com.example.util.DeviceBatteryUtil.getAccurateBatteryPercentage(context)
      com.example.util.DeviceTotalLockManager.releaseTotalLock(context)
      com.example.data.cloud.RealtimeCloudRelay.publishAuthoritativeLock(child.id, false)

      val authoritativeCode = formattedInputCode.ifBlank { child.pairingCode }
      val pairedProfile = child.copy(
        isPaired = true,
        isDeviceLocked = false,
        deviceModel = deviceModel,
        pairingCode = authoritativeCode,
        batteryLevel = if (currentBattery in 1..100) currentBattery else child.batteryLevel,
        appVersion = effectiveVer
      )

      // On the Child's phone, remove any other stale/duplicate child profiles from local Room DB
      for (other in dao.getAllChildrenOnce()) {
        if (other.id != pairedProfile.id) {
          dao.deleteChildById(other.id)
          if (com.example.data.cloud.RealtimeCloudRelay.isRealCustomChildName(pairedProfile.name) &&
              other.name.trim().equals(pairedProfile.name.trim(), ignoreCase = true)) {
            try { cloudSync.deleteChildFromCloud(other.id) } catch (_: Exception) {}
          }
        }
      }

      // Save or update in local DB with the NEW authoritative pairingCode
      val existingLocal = dao.getChildByIdOnce(pairedProfile.id)
      if (existingLocal == null) {
        dao.insertChild(pairedProfile)
      } else {
        dao.updateChild(
          existingLocal.copy(
            name = if (com.example.data.cloud.RealtimeCloudRelay.isRealCustomChildName(pairedProfile.name)) pairedProfile.name else existingLocal.name,
            age = if (pairedProfile.age != 10 && pairedProfile.age > 0) pairedProfile.age else existingLocal.age,
            isPaired = true,
            isDeviceLocked = false,
            deviceModel = deviceModel,
            pairingCode = authoritativeCode,
            batteryLevel = pairedProfile.batteryLevel,
            appVersion = effectiveVer
          )
        )
      }

      dao.setThisDeviceChildId(pairedProfile.id)
      dao.setActiveChildId(pairedProfile.id)
      dao.setDeviceRole("CHILD")
      com.example.util.BootPrefs.savePairingCode(context, authoritativeCode)
      com.example.util.BootPrefs.savePermanentHardwareRole(context, "CHILD", pairedProfile.id, authoritativeCode)
      com.example.util.BootPrefs.save(context, "CHILD", pairedProfile.id, pairingCode = authoritativeCode)
      com.example.data.cloud.DirectP2pSocketEngine.updateRole("CHILD", pairedProfile.id)
      com.example.data.cloud.RealtimeCloudRelay.replaceCachedChildProfile(pairedProfile)

      // Scan REAL installed applications on CHILD'S PHONE and upload to Cloud for Parent (preserving existing blocks!)
      val childRealApps = com.example.util.DeviceAppsProvider.getInstalledLaunchableApps(context, pairedProfile.id)
      if (childRealApps.isNotEmpty()) {
        val bootBlockedSet = com.example.util.BootPrefs.getBlockedPackages(context).map { it.lowercase() }.toSet()
        val allDbApps = dao.getAllAppsOnce()
        val anyDbBlocked = allDbApps.filter { it.isBlocked }.map { it.packageName.trim().lowercase() }.toSet()
        val prevApps = allDbApps.associateBy { it.packageName.trim().lowercase() }
        val mergedApps = childRealApps.map { app ->
          val key = app.packageName.trim().lowercase()
          val prev = prevApps[key]
          val mustBeBlocked = (prev?.isBlocked == true) || (key in bootBlockedSet) || (key in anyDbBlocked)
          if (prev != null) {
            app.copy(
              isBlocked = mustBeBlocked,
              dailyLimitMinutes = prev.dailyLimitMinutes,
              usedMinutesToday = maxOf(app.usedMinutesToday, prev.usedMinutesToday)
            )
          } else {
            app.copy(isBlocked = mustBeBlocked)
          }
        }
        dao.deleteAppsForChild(pairedProfile.id)
        dao.insertApps(mergedApps)
        cloudSync.uploadChildApps(pairedProfile.id, mergedApps)
      }

      // Broadcast full paired state + pairingCode + battery + power stats + screen frame immediately!
      com.example.data.cloud.RealtimeCloudRelay.publishChildProfile(pairedProfile, true)
      cloudSync.markChildPaired(pairedProfile.id, pairedProfile.pairingCode, deviceModel)
      if (currentBattery in 1..100) {
        cloudSync.upsertBatteryLevel(pairedProfile.id, currentBattery)
      }
      try {
        val powerSnap = com.example.util.AppEnergyMeter.read(context)
        if (powerSnap != null) {
          com.example.data.cloud.RealtimeCloudRelay.publishPowerStats(
            childId = pairedProfile.id,
            appPercent = powerSnap.appPercent,
            mahPerHour = powerSnap.mahPerHour,
            percentPerHour = powerSnap.percentPerHour
          )
        }
      } catch (_: Exception) {}
      com.example.data.cloud.RealtimeCloudRelay.publishChildPong(pairedProfile.id)
      com.example.service.KidsGuardAccessibilityService.instance?.triggerImmediateCaptureNow()

      addAlert(
        childId = pairedProfile.id,
        type = "DEVICE_PAIRED",
        title = "Телефон ребенка успешно привязан!",
        message = "Устройство «$deviceModel» подключено к семейному аккаунту (код ${pairedProfile.pairingCode})"
      )
      return pairedProfile
    }
    return null
  }

  // Controls for Child
  suspend fun updateChildBattery(childId: Long, level: Int) {
    val clamped = level.coerceIn(1, 100)
    dao.updateChildBattery(childId, clamped)
    cloudSync.upsertBatteryLevel(childId, clamped)
  }

  suspend fun updateChildLocation(childId: Long, lat: Double, lng: Double, address: String) {
    dao.updateChildLocation(childId, lat, lng, address, System.currentTimeMillis())
    cloudSync.updateLocation(childId, lat, lng, address)
  }

  suspend fun sendRemoteCloudCommand(childId: Long, command: String, payload: String = "") {
    cloudSync.sendRemoteCommand(childId, command, payload)
  }

  suspend fun setChildDeviceLocked(childId: Long, locked: Boolean) {
    dao.setChildDeviceLocked(childId, locked)
    cloudSync.updateRemoteLock(childId, locked)
    val child = dao.getChildByIdOnce(childId)
    val name = child?.name ?: "Ребенок"
    addAlert(
      childId = childId,
      type = if (locked) "DEVICE_LOCKED" else "DEVICE_UNLOCKED",
      title = if (locked) "Телефон заблокирован" else "Телефон разблокирован",
      message = if (locked) "Удаленный доступ к телефону «$name» ограничен родителем" else "Телефон «$name» разблокирован"
    )
  }

  suspend fun setChildDailyLimit(childId: Long, limitMinutes: Int) {
    com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(childId, dailyScreenLimitMinutes = limitMinutes)
    dao.setChildDailyLimit(childId, limitMinutes)
    cloudSync.updateDailyLimit(childId, limitMinutes)
  }

  suspend fun setChildStudyMode(childId: Long, active: Boolean) {
    com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(childId, studyModeActive = active)
    dao.setChildStudyMode(childId, active)
    dao.setNonEducationalAppsBlockedForChild(childId, active)
    cloudSync.updateStudyMode(childId, active)
  }

  suspend fun grantExtraScreenTimeForChild(childId: Long, extraMinutes: Int) {
    val child = dao.getChildByIdOnce(childId)
    if (child != null) {
      val newLimit = child.dailyScreenLimitMinutes + extraMinutes
      com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(childId, dailyScreenLimitMinutes = newLimit)
      dao.setChildDailyLimit(childId, newLimit)
      cloudSync.updateDailyLimit(childId, newLimit)
      addAlert(
        childId = childId,
        type = "BONUS_APPROVED",
        title = "Добавлено +$extraMinutes мин",
        message = "Родитель добавил дополнительное экранное время для «${child.name}»"
      )
    }
  }

  // --- Network Control (Wi-Fi vs Mobile Data) ---
  suspend fun setChildAllowMobileData(childId: Long, allow: Boolean) {
    val prevAllow = dao.getChildByIdOnce(childId)?.allowMobileData
    com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(childId, allowMobileData = allow)
    dao.setChildAllowMobileData(childId, allow)
    cloudSync.updateAllowMobileData(childId, allow)
    val child = dao.getChildByIdOnce(childId)
    val name = child?.name ?: "ребенка"
    val parentModel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim().ifBlank { "Телефон родителя" }
    val prevLabel = when (prevAllow) {
      true -> "Wi-Fi + 4G"
      false -> "Только Wi-Fi"
      null -> "?"
    }
    val nextLabel = if (allow) "Wi-Fi + 4G" else "Только Wi-Fi"
    com.example.util.DeviceControlDebugger.logEventImmediate(
      action = "ПРАВИЛО_РОДИТЕЛЬ",
      details = "Родитель ($parentModel) вручную переключил сеть ребёнка «$name» (#$childId): $prevLabel → $nextLabel (allowMobileData=$allow)",
      status = if (allow) "SUCCESS" else "WARNING",
      source = "PARENT"
    )
    addAlert(
      childId = childId,
      type = if (allow) "NETWORK_MOBILE_ENABLED" else "NETWORK_WIFI_ONLY",
      title = if (allow) "Мобильный интернет разрешен" else "Режим «Только Wi-Fi» активен",
      message = if (allow) {
        "Для «$name» разрешена передача данных через мобильную сеть (расход ~15–35 КБ/час). Геолокация и чат доступны вне зон Wi-Fi."
      } else {
        "Для «$name» включен режим «Только Wi-Fi». Мобильный интернет отключен, трафик тарифа не расходуется (0 КБ). Синхронизация возобновится при подключении к Wi-Fi."
      }
    )
  }

  // --- GPS Navigation & Satellite Tracking Control (Battery Saving Toggle) ---
  suspend fun setChildGpsTrackingEnabled(childId: Long, enabled: Boolean) {
    val childBefore = dao.getChildByIdOnce(childId)
    com.example.data.cloud.RealtimeCloudRelay.markGeoToggleGrace(childId)
    com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(childId, gpsTrackingEnabled = enabled)
    com.example.location.LiveLocationTracker.setGpsTrackingAllowed(enabled)
    dao.setChildGpsTrackingEnabled(childId, enabled)
    com.example.data.cloud.ChildPowerStats.setOptimisticGeoStatus(
      childId = childId,
      gpsEnabled = enabled,
      networkEnabled = childBefore?.networkLocationEnabled ?: true
    )
    cloudSync.updateGpsTrackingEnabled(childId, enabled)
    val name = childBefore?.name ?: "ребенка"
    addAlert(
      childId = childId,
      type = if (enabled) "GPS_TRACKING_ON" else "GPS_TRACKING_OFF",
      title = if (enabled) "GPS (спутники) включён" else "GPS (спутники) отключён",
      message = if (enabled) {
        "Для «$name» включено отслеживание координат по спутникам GPS (умный эко-режим)."
      } else if (childBefore?.networkLocationEnabled == true) {
        "Для «$name» отключены спутники GPS для экономии заряда. Трекинг по мобильной сети и вышкам продолжает работать!"
      } else {
        "Для «$name» отключён спутниковый GPS."
      }
    )
  }

  // --- Mobile Network & Cell Towers Geolocation Control (Works WITHOUT GPS!) ---
  suspend fun setChildNetworkLocationEnabled(childId: Long, enabled: Boolean) {
    val childBefore = dao.getChildByIdOnce(childId)
    com.example.data.cloud.RealtimeCloudRelay.markGeoToggleGrace(childId)
    com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeParentToggle(childId, networkLocationEnabled = enabled)
    com.example.location.LiveLocationTracker.setNetworkLocationAllowed(enabled)
    dao.setChildNetworkLocationEnabled(childId, enabled)
    com.example.data.cloud.ChildPowerStats.setOptimisticGeoStatus(
      childId = childId,
      gpsEnabled = childBefore?.gpsTrackingEnabled ?: false,
      networkEnabled = enabled
    )
    cloudSync.updateNetworkLocationEnabled(childId, enabled)
    val name = childBefore?.name ?: "ребенка"
    addAlert(
      childId = childId,
      type = if (enabled) "NETWORK_LOC_ON" else "NETWORK_LOC_OFF",
      title = if (enabled) "Геолокация по сети и вышкам включена" else "Геолокация по сети и вышкам отключена",
      message = if (enabled) {
        "Для «$name» включено определение координат по сотовым вышкам и Wi-Fi даже без спутников GPS. При отсутствии интернета точки сохраняются в памяти телефона и загружаются в Firebase при появлении сети."
      } else {
        "Для «$name» отключено определение местоположения по мобильной сети и сотовым вышкам."
      }
    )
  }

  // Apps (strictly deduplicated by packageName and appName, excluding KidsGuard self-packages)
  val allApps: Flow<List<AppControlEntity>> = dao.getAllApps().map { list ->
    list
      .filterNot {
        it.packageName.contains("kidsguard", ignoreCase = true) ||
          it.appName.contains("kidsguard", ignoreCase = true) ||
          it.appName.contains("родительский контроль", ignoreCase = true)
      }
      .distinctBy { "${it.childId}_${it.packageName.lowercase().trim()}" }
      .distinctBy { "${it.childId}_${it.appName.lowercase().trim()}" }
  }

  fun getAppsForChild(childId: Long): Flow<List<AppControlEntity>> = dao.getAppsForChild(childId).map { list ->
    list
      .filterNot {
        it.packageName.contains("kidsguard", ignoreCase = true) ||
          it.appName.contains("kidsguard", ignoreCase = true) ||
          it.appName.contains("родительский контроль", ignoreCase = true)
      }
      .distinctBy { it.packageName.lowercase().trim() }
      .distinctBy { it.appName.lowercase().trim() }
  }

  suspend fun setAppBlocked(appId: Long, isBlocked: Boolean) {
    dao.setAppBlocked(appId, isBlocked)
    val app = dao.getAppByIdOnce(appId)
    if (app != null) {
      val parentModel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim()
      com.example.util.DeviceControlDebugger.logEventImmediate(
        action = "ПРАВИЛО_РОДИТЕЛЬ",
        details = "Родитель ($parentModel) ${if (isBlocked) "ЗАБЛОКИРОВАЛ" else "РАЗБЛОКИРОВАЛ"} «${app.appName}» (${app.packageName}) для #${app.childId}",
        status = if (isBlocked) "SUCCESS" else "WARNING",
        source = "PARENT"
      )
      com.example.util.BootPrefs.saveParentAppBlockOverride(context, app.childId, app.packageName, isBlocked)
      cloudSync.updateAppBlocked(app.childId, app.packageName, isBlocked)
    }
  }

  suspend fun getAppById(appId: Long): AppControlEntity? {
    return dao.getAppByIdOnce(appId)
  }

  suspend fun setAppLimit(appId: Long, limitMinutes: Int) {
    dao.setAppLimit(appId, limitMinutes)
    val app = dao.getAppByIdOnce(appId)
    if (app != null) {
      cloudSync.updateAppLimit(app.childId, app.packageName, limitMinutes)
    }
  }

  suspend fun grantOneTimeAppAllow(appId: Long, minutes: Int): AppControlEntity? {
    val app = dao.getAppByIdOnce(appId) ?: return null
    val safeMin = minutes.coerceIn(0, 240)
    val sender = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim().ifBlank { "Телефон родителя" }
    com.example.util.DeviceControlDebugger.logEvent(
      action = if (safeMin > 0) "РАЗОВОЕ_РАЗРЕШЕНИЕ_РОДИТЕЛЬ" else "РАЗОВОЕ_ОТМЕНА_РОДИТЕЛЬ",
      details = if (safeMin > 0) {
        "Родитель ($sender) выдал разовое разрешение для «${app.appName}» (${app.packageName}) на $safeMin мин (1 раз, затем обнулится) для #${app.childId}"
      } else {
        "Родитель ($sender) отменил разовое разрешение для «${app.appName}» (${app.packageName}) для #${app.childId}"
      },
      status = if (safeMin > 0) "SUCCESS" else "INFO",
      source = "PARENT"
    )
    cloudSync.grantOneTimeAppAllow(app.childId, app.packageName, safeMin)
    return app
  }

  suspend fun addNewApp(app: AppControlEntity) {
    dao.insertApp(app)
  }

  // Geofences
  val allGeofences: Flow<List<GeofenceZoneEntity>> = dao.getAllGeofences()

  suspend fun addGeofence(zone: GeofenceZoneEntity) {
    dao.insertGeofence(zone)
  }

  suspend fun deleteGeofence(zone: GeofenceZoneEntity) {
    dao.deleteGeofence(zone)
  }

  // Content rules & Parent Settings
  val allContentRules: Flow<List<ContentRuleEntity>> = dao.getAllContentRules()
  val parentSettings: Flow<ParentSettingsEntity?> = dao.getSettings()

  private suspend fun pushContentRulesToCloud() {
    val all = dao.getAllContentRulesOnce()
    cloudSync.syncContentRulesToCloud(all)
  }

  suspend fun setContentRuleBlocked(id: Long, blocked: Boolean) {
    dao.setContentRuleBlocked(id, blocked)
    pushContentRulesToCloud()
  }

  suspend fun setBatchContentRulesBlocked(rulesToUpdate: List<ContentRuleEntity>, blocked: Boolean) {
    for (r in rulesToUpdate) {
      dao.setContentRuleBlocked(r.id, blocked)
    }
    pushContentRulesToCloud()
  }

  suspend fun addContentRule(rule: ContentRuleEntity) {
    val existing = dao.getAllContentRulesOnce().find {
      it.ruleType.equals(rule.ruleType, ignoreCase = true) &&
        it.value.equals(rule.value.trim(), ignoreCase = true)
    }
    if (existing != null) {
      dao.setContentRuleBlocked(existing.id, rule.isBlocked)
    } else {
      dao.insertContentRule(rule.copy(value = rule.value.trim()))
    }
    pushContentRulesToCloud()
  }

  suspend fun deleteContentRule(rule: ContentRuleEntity) {
    dao.deleteContentRule(rule)
    pushContentRulesToCloud()
  }

  suspend fun setSafeSearch(enabled: Boolean) {
    val existing = dao.getSettingsOnce()
    if (existing == null) {
      dao.insertOrUpdateSettings(ParentSettingsEntity(id = 1, safeSearchEnabled = enabled, youtubeRestricted = true))
    } else {
      dao.setSafeSearch(enabled)
    }
  }

  suspend fun setYoutubeRestricted(restricted: Boolean) {
    val existing = dao.getSettingsOnce()
    if (existing == null) {
      dao.insertOrUpdateSettings(ParentSettingsEntity(id = 1, safeSearchEnabled = true, youtubeRestricted = restricted))
    } else {
      dao.setYoutubeRestricted(restricted)
    }
  }

  // Alerts
  val allAlerts: Flow<List<AlertNotificationEntity>> = dao.getAllAlerts()

  suspend fun addAlert(childId: Long = 1, type: String, title: String, message: String, payload: String = "") {
    val alert = AlertNotificationEntity(
      childId = childId,
      type = type,
      title = title,
      message = message,
      timestamp = System.currentTimeMillis(),
      extraPayload = payload
    )
    dao.insertAlert(alert)
    cloudSync.sendAlert(alert)
  }

  suspend fun markAlertRead(id: Long) {
    dao.markAlertRead(id)
  }

  suspend fun deleteAlertById(id: Long) {
    val existing = dao.getAlertByIdOnce(id)
    com.example.data.cloud.RealtimeCloudRelay.markAlertDeleted(id, existing?.timestamp ?: 0L)
    dao.deleteAlertById(id)
  }

  suspend fun clearAllAlerts() {
    com.example.data.cloud.RealtimeCloudRelay.clearAllAlertsCache()
    dao.clearAllAlerts()
  }

  // Normalize URL or domain string for accurate blacklist matching
  fun normalizeDomainOrUrl(raw: String): String {
    return raw.trim().lowercase()
      .removePrefix("https://")
      .removePrefix("http://")
      .removePrefix("www.")
      .trimEnd('/')
  }

  // Web Filter evaluation
  suspend fun checkContentFilter(inputUrlOrQuery: String): ContentFilterEvaluation {
    val clean = inputUrlOrQuery.trim().lowercase()
    val normTarget = normalizeDomainOrUrl(clean)
    val rules = dao.getAllContentRulesOnce()

    // 1. Check Custom Blacklisted Domains & URLs
    for (rule in rules.filter { it.ruleType == "DOMAIN" && it.isBlocked }) {
      val normRule = normalizeDomainOrUrl(rule.value)
      if (normRule.isNotBlank() && (clean.contains(normRule) || normTarget.contains(normRule))) {
        dao.incrementRuleHit(rule.id)
        return ContentFilterEvaluation(
          isAllowed = false,
          matchedRuleName = rule.displayName,
          reason = "Домен / URL в черном списке: ${rule.value}"
        )
      }
    }

    // 2. Check Custom Blacklisted Keywords
    for (rule in rules.filter { it.ruleType == "KEYWORD" && it.isBlocked }) {
      val kw = rule.value.trim().lowercase()
      if (kw.isNotBlank() && clean.contains(kw)) {
        dao.incrementRuleHit(rule.id)
        return ContentFilterEvaluation(
          isAllowed = false,
          matchedRuleName = rule.displayName,
          reason = "Запрещенное ключевое слово: «${rule.value}»"
        )
      }
    }

    // 3. Check Blocked Categories
    val categoryRules = rules.filter { it.ruleType == "CATEGORY" && it.isBlocked }.associateBy { it.value }

    if (categoryRules.containsKey("ADULT") &&
      listOf("porn", "xxx", "sex", "xvideos", "pornhub", "xnxx", "onlyfans", "порно", "секс", "18+", "эротик", "хентай", "интим").any { clean.contains(it) }) {
      categoryRules["ADULT"]?.let { dao.incrementRuleHit(it.id) }
      return ContentFilterEvaluation(false, "Контент 18+", "Блокировка категории: Контент 18+ и сайты для взрослых")
    }

    if (categoryRules.containsKey("GAMBLING") &&
      listOf("casino", "казино", "ставки", "1xbet", "fonbet", "winline", "melbet", "parimatch", "poker", "рулетка", "азино", "слоты", "букмекер", "stake.com", "vulkan").any { clean.contains(it) }) {
      categoryRules["GAMBLING"]?.let { dao.incrementRuleHit(it.id) }
      return ContentFilterEvaluation(false, "Азартные игры и казино", "Блокировка категории: Азартные игры, ставки и онлайн-казино")
    }

    if (categoryRules.containsKey("VIOLENCE") &&
      listOf("weapon", "оружие", "убийств", "бомб", "террор", "нож купить", "даркнет", "шок-контент", "gore").any { clean.contains(it) }) {
      categoryRules["VIOLENCE"]?.let { dao.incrementRuleHit(it.id) }
      return ContentFilterEvaluation(false, "Насилие и оружие", "Блокировка категории: Насилие, оружие и шок-контент")
    }

    if (categoryRules.containsKey("MALWARE") &&
      listOf("phishing", "чит", "взлом", "crack", "keygen", "троян", "скачать бесплатно взлом").any { clean.contains(it) }) {
      categoryRules["MALWARE"]?.let { dao.incrementRuleHit(it.id) }
      return ContentFilterEvaluation(false, "Фишинг и вредоносные сайты", "Блокировка категории: Фишинг, взлом и вредоносные сайты")
    }

    if (categoryRules.containsKey("DRUGS") &&
      listOf("vape", "вейп", "снюс", "наркот", "закладк", "алкоголь купить", "табак", "hqd", "подик").any { clean.contains(it) }) {
      categoryRules["DRUGS"]?.let { dao.incrementRuleHit(it.id) }
      return ContentFilterEvaluation(false, "Наркотики, алкоголь и вейпы", "Блокировка категории: Наркотики, алкоголь, табак и вейпы")
    }

    if (categoryRules.containsKey("GAMING_WEB") &&
      listOf("poki.com", "y8.com", "crazygames", "roblox.com", "twitch.tv", "kick.com", "steamcommunity.com", "играть онлайн").any { clean.contains(it) }) {
      categoryRules["GAMING_WEB"]?.let { dao.incrementRuleHit(it.id) }
      return ContentFilterEvaluation(false, "Браузерные игры и стримы", "Блокировка категории: Браузерные игры и игровые стримы")
    }

    if (categoryRules.containsKey("SOCIAL_DATING") &&
      listOf("tinder", "badoo", "omegle", "chatroulette", "nekto.me", "дайвинчик", "знакомства", "анонимный чат").any { clean.contains(it) }) {
      categoryRules["SOCIAL_DATING"]?.let { dao.incrementRuleHit(it.id) }
      return ContentFilterEvaluation(false, "Знакомства и анонимные чаты", "Блокировка категории: Анонимные чаты и сайты знакомств")
    }

    if (categoryRules.containsKey("SHOPPING_DONATE") &&
      listOf("funpay", "playerok", "ggsel", "donationalerts", "донат", "купить робуксы", "купить голду").any { clean.contains(it) }) {
      categoryRules["SHOPPING_DONATE"]?.let { dao.incrementRuleHit(it.id) }
      return ContentFilterEvaluation(false, "Покупки и донаты", "Блокировка категории: Онлайн-покупки и игровые донаты")
    }

    return ContentFilterEvaluation(true)
  }

  // --- Family & Child Bi-Directional Communication (Чат и связь) ---
  fun getChatMessagesForChild(childId: Long): Flow<List<ChatMessageEntity>> =
    dao.getChatMessagesForChild(childId)

  fun getAllChatMessages(): Flow<List<ChatMessageEntity>> =
    dao.getAllChatMessages()

  suspend fun sendChatMessage(
    childId: Long,
    senderRole: String, // "PARENT" or "CHILD"
    senderName: String,
    text: String,
    isAttentionSignal: Boolean = false
  ): Long {
    val cleanText = text.trim()
    val message = ChatMessageEntity(
      childId = childId,
      senderRole = senderRole,
      senderName = senderName,
      text = cleanText,
      timestamp = System.currentTimeMillis(),
      isRead = false,
      isAttentionSignal = isAttentionSignal
    )
    recordLocalOutgoingChat(childId, senderRole, cleanText, message.timestamp)
    val id = dao.insertChatMessage(message)
    cloudSync.sendChatMessage(message.copy(id = id))

    // Notify parent in Alerts history if message comes from child
    if (senderRole == "CHILD") {
      val chatAlert = AlertNotificationEntity(
        childId = childId,
        type = "CHAT_MESSAGE",
        title = "💬 Сообщение от «$senderName»",
        message = cleanText,
        timestamp = message.timestamp
      )
      recentAlertSignatures["${childId}_CHAT_MESSAGE_$cleanText"] = message.timestamp
      dao.insertAlert(chatAlert)
      cloudSync.sendAlert(chatAlert)
    } else if (isAttentionSignal) {
      val attnMsg = "Родитель отправил громкий сигнал привлечения внимания на устройство ребенка"
      val attnAlert = AlertNotificationEntity(
        childId = childId,
        type = "ATTENTION_SIGNAL",
        title = "🔊 Звуковой сигнал ребенку",
        message = attnMsg,
        timestamp = message.timestamp
      )
      recentAlertSignatures["${childId}_ATTENTION_SIGNAL_$attnMsg"] = message.timestamp
      dao.insertAlert(attnAlert)
      cloudSync.sendAlert(attnAlert)
    }

    return id
  }

  suspend fun markChatMessagesRead(childId: Long, role: String) {
    dao.markChatMessagesRead(childId, role)
    com.example.data.cloud.RealtimeCloudRelay.publishChatReadReceipt(childId, readerRole = role)
  }

  /** Полная синхронная очистка чата у родителя, на телефоне ребёнка и на детском ПК. */
  suspend fun clearChatHistory(childId: Long, clearPc: Boolean = true) {
    val nowMs = System.currentTimeMillis()
    if (childId > 0L) {
      dao.deleteChatMessagesForChild(childId)
    } else {
      dao.deleteAllChatMessages()
    }
    if (clearPc) {
      dao.deletePcChatMessagesForChild(0L)
    }
    com.example.data.cloud.RealtimeCloudRelay.publishChatClear(
      childId = childId,
      clearPc = clearPc,
      clearedAtMs = nowMs
    )
    if (clearPc) {
      com.example.data.pc.PcBlockerClient.clearPcChat(
        alsoClearFamilyRoom = false,
        clearedAtMs = nowMs
      )
    }
  }

  // --- Pillar 2: Полное восстановление исходных параметров и разрешений при удалении у родителя ---
  suspend fun restoreInitialParametersAndReleaseChild(childId: Long) {
    val child = dao.getChildByIdOnce(childId)
    val childName = child?.name ?: "ребенка"

    // 1. Полностью разблокировать все приложения и снять лимиты времени
    dao.resetAllAppsRestrictionsForChild(childId)

    // 2. Очистить все правила геозон ребенка
    dao.deleteGeofencesForChild(childId)

    // 3. Зафиксировать системное уведомление о снятии всех ограничений
    dao.insertAlert(
      AlertNotificationEntity(
        childId = childId,
        type = "RESTORE_DEFAULTS",
        title = "Все параметры и разрешения восстановлены",
        message = "Перед удалением профиля «$childName» все исходные параметры устройства, доступ к приложениям и разрешения были полностью восстановлены.",
        timestamp = System.currentTimeMillis()
      )
    )

    // 4. Удалить приложения, чат, офлайн-историю, слушатели Firebase и сам профиль
    com.example.data.cloud.FirestoreCloudBridge.stopParentListenersForChild(childId)
    com.example.util.ScreenShotManager.clearForChild(childId)
    dao.deleteAppsForChild(childId)
    dao.deleteChatMessagesForChild(childId)
    dao.deleteOfflineActivityLogsForChild(childId)
    dao.deleteOfflineLocationPointsForChild(childId)
    dao.deleteOfflineScreenshotsForChild(childId)
    dao.deleteChildById(childId)
    cloudSync.deleteChildFromCloud(childId)

    // 5. Если удаленный ребенок был активным, переключить на следующего доступного или 0
    val config = dao.getFamilyConfigOnce()
    if (config != null && config.currentActiveChildId == childId) {
      val nextChildId = dao.getAllChildrenOnce().firstOrNull()?.id ?: 0L
      dao.setActiveChildId(nextChildId)
    }
  }

  // --- Pillar 3: Удаленное фоновое скрытное обновление программы ребенка ---
  suspend fun triggerRemoteSilentUpdate(childId: Long, targetVersion: String = com.example.BuildConfig.VERSION_NAME) {
    val child = dao.getChildByIdOnce(childId)
    val childName = child?.name ?: "ребенка"
    val oldVersion = child?.appVersion?.ifBlank { com.example.BuildConfig.VERSION_NAME } ?: com.example.BuildConfig.VERSION_NAME

    dao.setChildUpdatePending(childId, true)

    dao.insertAlert(
      AlertNotificationEntity(
        childId = childId,
        type = "REMOTE_UPDATE_SENT",
        title = "Команда обновления Ядра отправлена ($oldVersion → $targetVersion)",
        message = "На устройство «$childName» отправлен модуль горячей замены Ядра v$targetVersion (без переустановки оболочки APK).",
        timestamp = System.currentTimeMillis()
      )
    )
  }

  suspend fun completeRemoteSilentUpdate(childId: Long, targetVersion: String) {
    val cleanVer = com.example.data.cloud.RealtimeCloudRelay.normalizeAppVersion(targetVersion)
    com.example.util.CoreEngineHotUpdater.setChildCoreVersionName(context, childId, cleanVer)
    com.example.data.cloud.RealtimeCloudRelay.setAuthoritativeChildCoreVersion(childId, cleanVer)
    dao.updateChildAppVersion(childId, cleanVer)
    dao.setChildUpdatePending(childId, false)
    val child = dao.getChildByIdOnce(childId)
    if (child != null) {
      val updated = child.copy(appVersion = cleanVer, updatePending = false)
      dao.updateChild(updated)
      com.example.data.cloud.RealtimeCloudRelay.publishChildFields(
        childId,
        mapOf(
          "appVersion" to cleanVer,
          "updatePending" to false
        )
      )
    }
  }

  // --- Pillar 1: Защита от удаления и проверка PIN-кода на устройстве ребенка ---
  suspend fun verifyChildUninstallPin(inputPin: String): Boolean {
    val cleanInput = inputPin.trim()
    if (cleanInput.length !in 4..8) return false
    val bootPin = com.example.util.BootPrefs.getMasterPin(context)
    val config = dao.getFamilyConfigOnce() ?: return cleanInput == bootPin
    val masterPin = com.example.util.BootPrefs.resolveAuthoritativePin(
      roomMasterPin = config.parentMasterPin,
      roomUninstallPin = config.childUninstallPin,
      bootPrefsPin = bootPin
    )
    val uninstallPin = config.childUninstallPin.takeIf { it.isNotBlank() && it != com.example.util.BootPrefs.DEFAULT_PIN } ?: masterPin
    return cleanInput == masterPin || cleanInput == uninstallPin
  }

  suspend fun updateChildUninstallPin(newPin: String) {
    val cleanPin = newPin.filter { it.isDigit() }
    if (cleanPin.length in 4..8) {
      dao.updateChildUninstallPin(cleanPin)
      com.example.util.BootPrefs.saveMasterPin(context, cleanPin, explicitUserChange = true)
    }
  }

  suspend fun updateAntiUninstall(enabled: Boolean) {
    dao.updateAntiUninstall(enabled)
  }

  suspend fun reportUnauthorizedUninstallAttempt(childId: Long) {
    val child = dao.getChildByIdOnce(childId)
    val childName = child?.name ?: "Ребенок"
    dao.insertAlert(
      AlertNotificationEntity(
        childId = childId,
        type = "UNINSTALL_ATTEMPT_BLOCKED",
        title = "🚨 Блокировка удаления программы!",
        message = "«$childName» попытался отключить или удалить KidsGuard. В доступе отказано: введен неверный пароль. Защита активна.",
        timestamp = System.currentTimeMillis()
      )
    )
  }

  fun triggerDeviceLoudAlarm() {
    com.example.util.SoundAlertManager.playLoudAttentionSignal(context)
  }

  fun stopDeviceLoudAlarm() {
    com.example.util.SoundAlertManager.stopAlarm(context)
  }

  // --- Phase 5: PC & Device Activity History Filtered and Aggregated by Date Range ---
  fun getActivityLogsByDateRange(
    childId: Long,
    deviceType: String,
    startTimestamp: Long,
    endTimestamp: Long
  ): Flow<List<OfflineActivityLogEntity>> =
    dao.getActivityLogsByDateRange(childId, deviceType, startTimestamp, endTimestamp)

  fun getAggregatedProcsByDateRange(
    childId: Long,
    deviceType: String,
    startTimestamp: Long,
    endTimestamp: Long
  ): Flow<List<AggregatedActivityByDateItem>> =
    dao.getAggregatedProcsByDateRange(childId, deviceType, startTimestamp, endTimestamp)

  fun getAggregatedWindowTitlesByDateRange(
    childId: Long,
    deviceType: String,
    startTimestamp: Long,
    endTimestamp: Long
  ): Flow<List<AggregatedActivityByDateItem>> =
    dao.getAggregatedWindowTitlesByDateRange(childId, deviceType, startTimestamp, endTimestamp)

  fun getTotalActiveSecondsByDateRange(
    childId: Long,
    deviceType: String,
    startTimestamp: Long,
    endTimestamp: Long
  ): Flow<Long> =
    dao.getTotalActiveSecondsByDateRange(childId, deviceType, startTimestamp, endTimestamp)
}
