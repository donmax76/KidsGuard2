package com.example

import com.example.data.cloud.FirestoreCloudBridge
import com.example.service.KidsGuardAccessibilityService
import com.example.service.KidsGuardBackgroundService
import com.example.util.BootPrefs
import com.example.util.DeviceSecurityPermissionHelper
import com.example.util.XiaomiDiagnosticsHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class XiaomiStabilityPro19Test {

  @Test
  fun backgroundRouteSamplerPreventsCellPingPongAndHonorsXiaomiCooldowns() {
    val t0 = 1_000_000L

    // First sample ever is always allowed
    assertTrue(
      KidsGuardBackgroundService.shouldSampleBackgroundRoutePoint(
        nowMs = t0,
        lastSampleMs = 0L,
        screenOn = true,
        currentCellSignature = "LTE:400-01-100-1",
        recentCellSignatures = emptyList()
      )
    )

    // Indoor ping-pong between two home LTE towers after 2 minutes -> MUST NOT sample
    val recentHome = listOf("LTE:400-01-100-1", "LTE:400-01-100-2")
    assertFalse(
      KidsGuardBackgroundService.shouldSampleBackgroundRoutePoint(
        nowMs = t0 + 2L * 60_000L,
        lastSampleMs = t0,
        screenOn = true,
        currentCellSignature = "LTE:400-01-100-2",
        recentCellSignatures = recentHome
      )
    )

    // Moving to a brand new tower C after only 2 minutes (< 4-min cooldown) -> wait
    assertFalse(
      KidsGuardBackgroundService.shouldSampleBackgroundRoutePoint(
        nowMs = t0 + 2L * 60_000L,
        lastSampleMs = t0,
        screenOn = true,
        currentCellSignature = "LTE:400-01-200-9",
        recentCellSignatures = recentHome
      )
    )

    // Moving to a brand new tower C after >= 4 minutes cooldown -> ALLOWED
    assertTrue(
      KidsGuardBackgroundService.shouldSampleBackgroundRoutePoint(
        nowMs = t0 + 4L * 60_000L,
        lastSampleMs = t0,
        screenOn = false,
        currentCellSignature = "LTE:400-01-200-9",
        recentCellSignatures = recentHome
      )
    )

    // Same home tower after 5 minutes with screen ON -> ALLOWED
    assertTrue(
      KidsGuardBackgroundService.shouldSampleBackgroundRoutePoint(
        nowMs = t0 + 5L * 60_000L,
        lastSampleMs = t0,
        screenOn = true,
        currentCellSignature = "LTE:400-01-100-1",
        recentCellSignatures = recentHome
      )
    )

    // Same home tower after 6 minutes with screen OFF -> wait until 12 min
    assertFalse(
      KidsGuardBackgroundService.shouldSampleBackgroundRoutePoint(
        nowMs = t0 + 6L * 60_000L,
        lastSampleMs = t0,
        screenOn = false,
        currentCellSignature = "LTE:400-01-100-1",
        recentCellSignatures = recentHome
      )
    )
    assertTrue(
      KidsGuardBackgroundService.shouldSampleBackgroundRoutePoint(
        nowMs = t0 + 12L * 60_000L,
        lastSampleMs = t0,
        screenOn = false,
        currentCellSignature = "LTE:400-01-100-1",
        recentCellSignatures = recentHome
      )
    )
  }

  @Test
  fun coldStartAccessibilityGracePreventsFalseDisabledAlarmWhileBinding() {
    // Process just started 1.5s ago, OS toggle IS ON in Settings.Secure, service still binding -> OK (no false alarm)
    val duringColdStart = DeviceSecurityPermissionHelper.resolveA11yPermissionStatus(
      a11yLive = false,
      a11ySettingInSecure = true,
      isUserUnlocked = true,
      msSinceFirstUnlock = 60_000L,
      processUptimeMs = 1_500L
    )
    assertEquals(true to false, duringColdStart)

    // After 50s uptime if service STILL hasn't bound -> real stuck/disabled condition detected!
    val stuckAfterGrace = DeviceSecurityPermissionHelper.resolveA11yPermissionStatus(
      a11yLive = false,
      a11ySettingInSecure = true,
      isUserUnlocked = true,
      msSinceFirstUnlock = 60_000L,
      processUptimeMs = 50_000L
    )
    assertEquals(false to true, stuckAfterGrace)

    // If toggle was actually turned OFF in Android Settings -> immediately report false even at cold start!
    val reallyDisabledInSettings = DeviceSecurityPermissionHelper.resolveA11yPermissionStatus(
      a11yLive = false,
      a11ySettingInSecure = false,
      isUserUnlocked = true,
      msSinceFirstUnlock = 1_000L,
      processUptimeMs = 1_000L
    )
    assertEquals(false to false, reallyDisabledInSettings)
  }

  @Test
  fun parentSideA11yAlertDebouncesSingleTransientLaunchPulse() {
    val t0 = 5_000_000L

    // Single transient packet on child app open -> DO NOT flash false alert
    assertFalse(
      FirestoreCloudBridge.shouldRaiseParentA11yDisabledAlert(
        a11yEnabled = false,
        pulseSource = "CHILD_ACTIVITY_LAUNCH",
        firstOffSeenAtMs = t0,
        nowMs = t0
      )
    )

    // Still false 26s later -> confirmed outage -> RAISE alert
    assertTrue(
      FirestoreCloudBridge.shouldRaiseParentA11yDisabledAlert(
        a11yEnabled = false,
        pulseSource = "CHILD_ACTIVITY_LAUNCH",
        firstOffSeenAtMs = t0,
        nowMs = t0 + 26_000L
      )
    )

    // Once Accessibility binds -> NEVER raise alert
    assertFalse(
      FirestoreCloudBridge.shouldRaiseParentA11yDisabledAlert(
        a11yEnabled = true,
        pulseSource = "A11Y_CONNECTED",
        firstOffSeenAtMs = t0,
        nowMs = t0 + 60_000L
      )
    )
  }

  @Test
  fun childStateWithoutActualLockActivePreservesConfirmedLockTelemetry() {
    val prev = com.example.data.cloud.RealtimeCloudRelay.ChildPermissionsTelemetry(
      a11y = true,
      overlay = true,
      deviceAdmin = true,
      usageStats = true,
      actualLockActive = true,
      persistedLocked = true,
      lockUpdatedAtMs = 10_000L,
      updatedAtMs = 10_500L
    )
    // Legacy Pro 18 CHILD_STATE packet omitted actualLockActive/persistedLocked keys
    val legacyStatePerms = org.json.JSONObject().apply {
      put("a11y", true)
      put("overlay", true)
      put("deviceAdmin", true)
      put("usageStats", true)
    }
    val merged = com.example.data.cloud.RealtimeCloudRelay.mergePermissionsTelemetry(
      prev = prev,
      permObj = legacyStatePerms,
      nowMs = 12_000L
    )
    assertTrue("Legacy CHILD_STATE without actualLockActive must NOT wipe confirmed true to false", merged.actualLockActive)
    assertTrue(merged.persistedLocked)
    assertEquals(10_000L, merged.lockUpdatedAtMs)

    // Explicit false from fresh CHILD_PONG DOES update actualLockActive to false
    val explicitFalsePong = org.json.JSONObject().apply {
      put("a11y", true)
      put("actualLockActive", false)
      put("persistedLocked", true)
    }
    val mergedExplicit = com.example.data.cloud.RealtimeCloudRelay.mergePermissionsTelemetry(
      prev = merged,
      permObj = explicitFalsePong,
      nowMs = 15_000L
    )
    assertFalse(mergedExplicit.actualLockActive)
  }

  @Test
  fun lockBypassWarningSuppressesGraceAndStalePreLockTelemetryButDetectsRealBypass() {
    val lockTs = 2_000_000L

    // 1. Just locked 3s ago -> within 20s grace -> NO false banner
    assertFalse(
      com.example.data.cloud.RealtimeCloudRelay.shouldShowLockBypassWarning(
        waitingForUnlockAfterReboot = false,
        isLocked = true,
        childIsOnline = true,
        actualLockActive = false,
        inLockToggleGrace = true,
        permsUpdatedAtMs = lockTs - 5_000L,
        authoritativeLockUpdatedAtMs = lockTs,
        nowMs = lockTs + 3_000L
      )
    )

    // 2. 30s after lock, but last MQTT permissionsStatus is stale (arrived BEFORE lockTs) -> NO false banner
    assertFalse(
      com.example.data.cloud.RealtimeCloudRelay.shouldShowLockBypassWarning(
        waitingForUnlockAfterReboot = false,
        isLocked = true,
        childIsOnline = true,
        actualLockActive = false,
        inLockToggleGrace = false,
        permsUpdatedAtMs = lockTs - 1_000L,
        authoritativeLockUpdatedAtMs = lockTs,
        nowMs = lockTs + 30_000L
      )
    )

    // 3. 30s after lock AND fresh telemetry arrived AFTER lockTs explicitly reporting actualLockActive=false -> REAL bypass detected!
    assertTrue(
      com.example.data.cloud.RealtimeCloudRelay.shouldShowLockBypassWarning(
        waitingForUnlockAfterReboot = false,
        isLocked = true,
        childIsOnline = true,
        actualLockActive = false,
        inLockToggleGrace = false,
        permsUpdatedAtMs = lockTs + 25_000L,
        authoritativeLockUpdatedAtMs = lockTs,
        nowMs = lockTs + 30_000L
      )
    )

    // 4. Lock confirmed active -> NEVER show warning
    assertFalse(
      com.example.data.cloud.RealtimeCloudRelay.shouldShowLockBypassWarning(
        waitingForUnlockAfterReboot = false,
        isLocked = true,
        childIsOnline = true,
        actualLockActive = true,
        inLockToggleGrace = false,
        permsUpdatedAtMs = lockTs + 25_000L,
        authoritativeLockUpdatedAtMs = lockTs,
        nowMs = lockTs + 30_000L
      )
    )
  }

  @Test
  fun childCloudCommandResolvesBoundChildIdOverParentId() {
    assertEquals(
      1L,
      com.example.data.cloud.DirectP2pSocketEngine.resolveChildCommandTargetId(
        incomingChildId = 3L,
        boundChildId = 1L
      )
    )
    assertEquals(
      2L,
      com.example.data.cloud.DirectP2pSocketEngine.resolveChildCommandTargetId(
        incomingChildId = 2L,
        boundChildId = 0L
      )
    )
    assertEquals(
      1L,
      com.example.data.cloud.DirectP2pSocketEngine.resolveChildCommandTargetId(
        incomingChildId = 0L,
        boundChildId = 0L
      )
    )
  }

  @Test
  fun wakeBrokerCommandAlwaysSentWhenChildOfflineEvenOnSameBrokerFamily() {
    // Offline child whose stale Firebase broker matches parent's family MUST still get WAKE_P2P_BROKER
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.shouldSendWakeBrokerCommand(
        commandType = "PING",
        payload = "WAKE",
        parentBroker = "EMQX_WSS",
        childBroker = "EMQX_TCP",
        isChildOnline = false
      )
    )
    // Online child already on same broker family does not need redundant WAKE_P2P_BROKER
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldSendWakeBrokerCommand(
        commandType = "PING",
        payload = "WAKE",
        parentBroker = "EMQX_WSS",
        childBroker = "EMQX_TCP",
        isChildOnline = true
      )
    )
    // Online child on DIFFERENT broker family MUST get WAKE_P2P_BROKER
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.shouldSendWakeBrokerCommand(
        commandType = "START_LIVE_STREAM",
        payload = "",
        parentBroker = "EMQX_WSS",
        childBroker = "HIVEMQ_TCP",
        isChildOnline = true
      )
    )
    // Parent with no active broker cannot direct child to NONE
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldSendWakeBrokerCommand(
        commandType = "PING",
        payload = "WAKE",
        parentBroker = "NONE",
        childBroker = "NONE",
        isChildOnline = false
      )
    )
  }

  @Test
  fun cloudWakeAndPairLookupReplyRulesBehaveCorrectly() {
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.shouldWakeP2pForCloudCommand(
        command = "PING",
        payload = "WAKE",
        wanHealthy = true
      )
    )
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.shouldWakeP2pForCloudCommand(
        command = "PING",
        payload = "1",
        wanHealthy = false
      )
    )
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldWakeP2pForCloudCommand(
        command = "PING",
        payload = "1",
        wanHealthy = true
      )
    )
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.shouldReplyToPairLookupOnChild(
        role = "CHILD",
        requestedPairingCode = "123-456",
        boundPairingCode = "123456"
      )
    )
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldReplyToPairLookupOnChild(
        role = "CHILD",
        requestedPairingCode = "999-888",
        boundPairingCode = "123456"
      )
    )
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldReplyToPairLookupOnChild(
        role = "PARENT",
        requestedPairingCode = "123456",
        boundPairingCode = "123456"
      )
    )
  }

  @Test
  fun firebaseProbeClassificationHandlesTimeoutAndErrorsHonestly() {
    val timedOut = FirestoreCloudBridge.shouldMarkCloudConnectedAfterProbe(
      timedOut = true,
      errorMessage = null
    )
    assertFalse("Timeout must NEVER mark Firebase connected", timedOut.first)
    assertTrue(timedOut.second.contains("таймаут", ignoreCase = true))

    val permDenied = FirestoreCloudBridge.shouldMarkCloudConnectedAfterProbe(
      timedOut = false,
      errorMessage = "PERMISSION_DENIED: Missing or insufficient permissions."
    )
    assertFalse(permDenied.first)
    assertTrue(permDenied.second.contains("PERMISSION_DENIED"))

    val offline = FirestoreCloudBridge.shouldMarkCloudConnectedAfterProbe(
      timedOut = false,
      errorMessage = "Failed to get document because the client is offline."
    )
    assertFalse(offline.first)

    val notFound = FirestoreCloudBridge.shouldMarkCloudConnectedAfterProbe(
      timedOut = false,
      errorMessage = "NOT_FOUND: Requested entity was not found."
    )
    assertTrue("NOT_FOUND confirms server round-trip succeeded", notFound.first)
    assertEquals("OK", notFound.second)

    val ok = FirestoreCloudBridge.shouldMarkCloudConnectedAfterProbe(
      timedOut = false,
      errorMessage = null
    )
    assertTrue(ok.first)
    assertEquals("OK", ok.second)
  }

  @Test
  fun lanPreservationAndNonChildIpCacheWorkCorrectly() {
    // Healthy LAN must stay alive during WAN/MQTT reconnects while on Wi-Fi
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.shouldPreserveHealthyLanOnTransportReset(
        reason = "wan_reconnect",
        hasWifiNow = true,
        isLanConnectedNow = true
      )
    )
    // Subnet change or network loss must drop old LAN socket
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldPreserveHealthyLanOnTransportReset(
        reason = "link_ip_changed",
        hasWifiNow = true,
        isLanConnectedNow = true
      )
    )
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldPreserveHealthyLanOnTransportReset(
        reason = "wan_reconnect",
        hasWifiNow = false,
        isLanConnectedNow = true
      )
    )
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldPreserveHealthyLanOnTransportReset(
        reason = "manual",
        hasWifiNow = true,
        isLanConnectedNow = true
      )
    )

    // Non-child LAN IP cache expires after 30 minutes
    val t0 = 10_000_000L
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.isRejectedNonChildLanIpFresh(
        rejectedAtMs = t0,
        nowMs = t0 + 15L * 60_000L
      )
    )
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.isRejectedNonChildLanIpFresh(
        rejectedAtMs = t0,
        nowMs = t0 + 31L * 60_000L
      )
    )
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.isRejectedNonChildLanIpFresh(
        rejectedAtMs = 0L,
        nowMs = t0
      )
    )
  }

  @Test
  fun xiaomiExitReasonDeduplicationAndPro20HelpersWork() {
    // Process exit logging deduplicates by timestamp and skips code 0
    assertFalse(
      com.example.util.XiaomiDiagnosticsHelper.shouldLogProcessExitReasonToDebugger(
        reasonCode = 0,
        exitTsMs = 1_000L,
        lastLoggedTsMs = 0L
      )
    )
    assertTrue(
      com.example.util.XiaomiDiagnosticsHelper.shouldLogProcessExitReasonToDebugger(
        reasonCode = 14,
        exitTsMs = 2_000L,
        lastLoggedTsMs = 1_000L
      )
    )
    assertFalse(
      com.example.util.XiaomiDiagnosticsHelper.shouldLogProcessExitReasonToDebugger(
        reasonCode = 14,
        exitTsMs = 2_000L,
        lastLoggedTsMs = 2_000L
      )
    )

    // Pro 20 one-time Wi-Fi + 4G migration flips false -> true once, then respects manual choice
    assertTrue(
      com.example.util.BootPrefs.resolveEffectiveAllowMobileDataForPro20(
        migratedPro20Now = true,
        persistedAllowMobile = false
      )
    )
    assertFalse(
      com.example.util.BootPrefs.resolveEffectiveAllowMobileDataForPro20(
        migratedPro20Now = false,
        persistedAllowMobile = false
      )
    )
    assertTrue(
      com.example.util.BootPrefs.resolveEffectiveAllowMobileDataForPro20(
        migratedPro20Now = false,
        persistedAllowMobile = true
      )
    )

    // Honest A11y cold-start snapshot label
    assertEquals(
      "OK",
      com.example.util.DeviceControlDebugger.formatA11ySnapshotLabel(
        a11yLive = true,
        a11ySettingInSecure = true,
        effectiveOk = true
      )
    )
    assertEquals(
      "ЗАПУСК",
      com.example.util.DeviceControlDebugger.formatA11ySnapshotLabel(
        a11yLive = false,
        a11ySettingInSecure = true,
        effectiveOk = true
      )
    )
    assertEquals(
      "НЕТ",
      com.example.util.DeviceControlDebugger.formatA11ySnapshotLabel(
        a11yLive = false,
        a11ySettingInSecure = false,
        effectiveOk = false
      )
    )
  }

  @Test
  fun crashSummaryAndTraceEnrichmentReplaceGenericCrashLabel() {
    val formatted = com.example.util.XiaomiDiagnosticsHelper.formatUncaughtCrashSummary(
      throwableClass = "java.lang.IllegalStateException",
      message = "Not allowed to start service Intent",
      topAppFrame = "KidsGuardBackgroundService.kt:2580 (start)",
      threadName = "main"
    )
    assertTrue(formatted.startsWith("Сбой: IllegalStateException"))
    assertTrue(formatted.contains("Not allowed to start service"))
    assertTrue(formatted.contains("KidsGuardBackgroundService.kt:2580"))
    assertTrue(formatted.length <= 235)

    // Matching persisted crash replaces vague "(crash)" text
    val crashRecord = com.example.util.XiaomiDiagnosticsHelper.PersistedCrashRecord(
      timestampMs = 5_000_000L,
      summary = formatted
    )
    val enriched = com.example.util.XiaomiDiagnosticsHelper.enrichExitReasonWithCrashDetails(
      reasonCode = 4, // REASON_CRASH
      baseHumanRu = "Произошёл сбой приложения (crash)",
      exitTsMs = 5_002_000L,
      persistedCrash = crashRecord,
      traceSummary = null
    )
    assertEquals(formatted, enriched)

    // When no persisted crash matches, traceInputStream parser extracts exception + app frame
    val sampleTrace = """
      Process: com.example.kidsguard, PID: 1234
      java.lang.NullPointerException: Attempt to invoke virtual method on a null object
          at android.os.Handler.dispatchMessage(Handler.java:106)
          at com.example.data.cloud.DirectP2pSocketEngine.startEngine(DirectP2pSocketEngine.kt:412)
    """.trimIndent()
    val extracted = com.example.util.XiaomiDiagnosticsHelper.extractCrashSummaryFromTraceText(sampleTrace)
    assertTrue(extracted != null && extracted.contains("NullPointerException") && extracted.contains("DirectP2pSocketEngine.kt:412"))

    val enrichedFromTrace = com.example.util.XiaomiDiagnosticsHelper.enrichExitReasonWithCrashDetails(
      reasonCode = 4,
      baseHumanRu = "Произошёл сбой приложения (crash)",
      exitTsMs = 9_000_000L,
      persistedCrash = null,
      traceSummary = extracted
    )
    assertTrue(enrichedFromTrace.startsWith("Сбой:"))
    assertTrue(enrichedFromTrace.contains("NullPointerException"))
  }

  @Test
  fun xiaomiProtectionErrorSummaryLogsOnlyRealIssuesWithStableFingerprint() {
    val healthy = com.example.util.XiaomiDiagnosticsHelper.DeviceHealthSnapshot(
      isXiaomi = true,
      batteryOptIgnored = true,
      powerSaveMode = false,
      backgroundRestricted = false,
      a11yEnabled = true,
      networkType = "WIFI",
      lastExitReasonCode = com.example.util.XiaomiDiagnosticsHelper.EXIT_REASON_PACKAGE_UPDATED, // 16 = REASON_PACKAGE_UPDATED
      lastExitReasonText = "Штатный перезапуск после обновления KidsGuard",
      lastExitAtMs = 1_000_000L
    )
    assertEquals(
      null,
      com.example.util.XiaomiDiagnosticsHelper.buildXiaomiProtectionErrorSummary(healthy, childId = 2L)
    )

    // Pro 23: Exit code 10 (REASON_USER_REQUESTED / смахнули из недавних) MUST be reported, not ignored!
    val userSwipedSnap = healthy.copy(
      lastExitReasonCode = com.example.util.XiaomiDiagnosticsHelper.EXIT_REASON_USER_REQUESTED,
      lastExitReasonText = "Приложение было закрыто вручную / смахнуто из недавних"
    )
    val userSwipedErr = com.example.util.XiaomiDiagnosticsHelper.buildXiaomiProtectionErrorSummary(userSwipedSnap, childId = 2L)
    assertTrue(userSwipedErr != null && userSwipedErr.second.contains("закрыто вручную"))

    val crashSnap = healthy.copy(
      lastExitReasonCode = 4,
      lastExitReasonText = "Сбой: NullPointerException @ DirectP2pSocketEngine.kt:412",
      batteryOptIgnored = false
    )
    val err1 = com.example.util.XiaomiDiagnosticsHelper.buildXiaomiProtectionErrorSummary(crashSnap, childId = 2L)
    val err2 = com.example.util.XiaomiDiagnosticsHelper.buildXiaomiProtectionErrorSummary(crashSnap, childId = 2L)
    assertTrue(err1 != null && err2 != null)
    assertEquals(err1!!.first, err2!!.first)
    assertTrue(err1.second.contains("NullPointerException"))
    assertTrue(err1.second.contains("Батарея ограничена"))

    val a11yOffSnap = crashSnap.copy(a11yEnabled = false)
    val err3 = com.example.util.XiaomiDiagnosticsHelper.buildXiaomiProtectionErrorSummary(a11yOffSnap, childId = 2L)
    assertTrue(err3 != null && err3.first != err1.first)
    assertTrue(err3!!.second.contains("Спец. возможности ВЫКЛ"))
  }

  @Test
  fun pro22FirestoreDocIdAndCancellationFilterWorkCorrectly() {
    // Stable coordinate-based docId matches Firestore isValidDocId regex (^[a-zA-Z0-9_\-]+$, len 3..64)
    val id1 = FirestoreCloudBridge.buildSafeLocationDocId(1_797_725_550_000L, 40.409264, 49.867092)
    val id2 = FirestoreCloudBridge.buildSafeLocationDocId(1_797_725_550_000L, 40.409264, 49.867092)
    val idDifferentCoord = FirestoreCloudBridge.buildSafeLocationDocId(1_797_725_550_000L, 40.410000, 49.868000)
    assertEquals(id1, id2)
    assertTrue(id1 != idDifferentCoord)
    assertTrue(id1.matches(Regex("^[a-zA-Z0-9_\\-]+$")))
    assertTrue(id1.length in 3..64)

    // Coroutine cancellation noise is ignored, while real Firestore errors are kept
    assertTrue(
      FirestoreCloudBridge.shouldIgnoreFirestoreLogError(
        kotlinx.coroutines.CancellationException("StandaloneCoroutine was cancelled")
      )
    )
    assertTrue(
      FirestoreCloudBridge.shouldIgnoreFirestoreLogError(
        IllegalStateException("StandaloneCoroutine was cancelled")
      )
    )
    assertFalse(
      FirestoreCloudBridge.shouldIgnoreFirestoreLogError(
        RuntimeException("PERMISSION_DENIED: Missing or insufficient permissions.")
      )
    )
  }

  @Test
  fun pro22ParentMobileDataMigrationAndSameVersionOtaBlockWork() {
    // Parent one-time Pro 22 migration targets only children stuck on Wi-Fi only
    assertEquals(
      listOf(2L, 4L),
      com.example.util.BootPrefs.resolvePro22ParentMobileDataMigrationTargets(
        migratedParentNow = true,
        childrenAllowMobileState = listOf(1L to true, 2L to false, 4L to false)
      )
    )
    // Subsequent runs do NOT override manual Parent toggle back to Wi-Fi only
    assertEquals(
      emptyList<Long>(),
      com.example.util.BootPrefs.resolvePro22ParentMobileDataMigrationTargets(
        migratedParentNow = false,
        childrenAllowMobileState = listOf(2L to false)
      )
    )

    // Same-version and older-version child OTA must be skipped automatically
    assertTrue(
      com.example.util.ApkUpdateInstaller.shouldSkipSameOrOlderChildOta(
        installedVersion = "3.3.37 Pro 20",
        targetVersion = "3.3.37 Pro 20"
      )
    )
    assertTrue(
      com.example.util.ApkUpdateInstaller.shouldSkipSameOrOlderChildOta(
        installedVersion = "3.3.37 Pro 22",
        targetVersion = "3.3.37 Pro 21"
      )
    )
    assertFalse(
      com.example.util.ApkUpdateInstaller.shouldSkipSameOrOlderChildOta(
        installedVersion = "3.3.37 Pro 20",
        targetVersion = "3.3.37 Pro 22"
      )
    )
    assertFalse(
      com.example.util.ApkUpdateInstaller.shouldSkipSameOrOlderChildOta(
        installedVersion = "3.3.37 Pro 20",
        targetVersion = ""
      )
    )

    // Aggressive memory trim activates for MIUI LMK pressure levels, not mild UI hide
    assertTrue(KidsGuardApplication.shouldAggressivelyTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
    assertTrue(KidsGuardApplication.shouldAggressivelyTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
    assertTrue(KidsGuardApplication.shouldAggressivelyTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
    assertTrue(KidsGuardApplication.shouldAggressivelyTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
    assertFalse(KidsGuardApplication.shouldAggressivelyTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
  }

  @Test
  fun pro23ActiveA11ySelfHealAndParentCloudPresenceSummaryWork() {
    // Healthy child phone -> no self-heal needed
    assertFalse(
      com.example.service.KidsGuardAccessibilityService.shouldTriggerActiveA11ySelfHeal(
        nowMs = 200_000L,
        lastCheckMs = 0L,
        bgServiceRunning = true,
        cloudPulseFresh = true,
        wanHealthy = true,
        hasWifi = true,
        lanServerActive = true
      )
    )

    // Throttled inside 60s window even when unhealthy
    assertFalse(
      com.example.service.KidsGuardAccessibilityService.shouldTriggerActiveA11ySelfHeal(
        nowMs = 230_000L,
        lastCheckMs = 200_000L,
        bgServiceRunning = false,
        cloudPulseFresh = false,
        wanHealthy = false,
        hasWifi = true,
        lanServerActive = false
      )
    )

    // Dead FGS -> triggers self-heal
    assertTrue(
      com.example.service.KidsGuardAccessibilityService.shouldTriggerActiveA11ySelfHeal(
        nowMs = 270_000L,
        lastCheckMs = 200_000L,
        bgServiceRunning = false,
        cloudPulseFresh = true,
        wanHealthy = true,
        hasWifi = true,
        lanServerActive = true
      )
    )

    // Stale cloud pulse -> triggers self-heal
    assertTrue(
      com.example.service.KidsGuardAccessibilityService.shouldTriggerActiveA11ySelfHeal(
        nowMs = 270_000L,
        lastCheckMs = 200_000L,
        bgServiceRunning = true,
        cloudPulseFresh = false,
        wanHealthy = true,
        hasWifi = true,
        lanServerActive = true
      )
    )

    // Wi-Fi present but LAN server down -> triggers self-heal
    assertTrue(
      com.example.service.KidsGuardAccessibilityService.shouldTriggerActiveA11ySelfHeal(
        nowMs = 270_000L,
        lastCheckMs = 200_000L,
        bgServiceRunning = true,
        cloudPulseFresh = true,
        wanHealthy = true,
        hasWifi = true,
        lanServerActive = false
      )
    )

    // On 4G (no Wi-Fi), missing LAN server does NOT trigger unnecessary self-heal
    assertFalse(
      com.example.service.KidsGuardAccessibilityService.shouldTriggerActiveA11ySelfHeal(
        nowMs = 270_000L,
        lastCheckMs = 200_000L,
        bgServiceRunning = true,
        cloudPulseFresh = true,
        wanHealthy = true,
        hasWifi = false,
        lanServerActive = false
      )
    )

    // Parent Firebase presence diagnostic summary formatter
    val snap = com.example.util.XiaomiDiagnosticsHelper.DeviceHealthSnapshot(
      isXiaomi = true,
      batteryOptIgnored = true,
      powerSaveMode = false,
      backgroundRestricted = false,
      a11yEnabled = true,
      networkType = "WIFI",
      lastExitReasonCode = 10,
      lastExitReasonText = "Закрыто вручную",
      lastExitAtMs = 1_000_000L,
      lastSeenServerMs = 1_700_000_000_000L,
      pulseSource = "A11Y_ACTIVE_HEAL",
      deviceState = "ACTIVE",
      screenOn = true,
      batteryPct = 87,
      isCharging = false
    )
    val summary = FirestoreCloudBridge.formatParentCloudPresenceLogSummary(
      childId = 2L,
      snap = snap,
      activeBroker = "HiveMQ:8884",
      activeLanIp = "192.168.1.42",
      nowMs = 1_700_000_185_000L // 185s = 3m 5s ago
    )
    assertTrue(summary.contains("Ребёнок #2"))
    assertTrue(summary.contains("3м 5с назад"))
    assertTrue(summary.contains("ACTIVE"))
    assertTrue(summary.contains("экран=ВКЛ"))
    assertTrue(summary.contains("сеть=WIFI"))
    assertTrue(summary.contains("87%"))
    assertTrue(summary.contains("HiveMQ:8884"))
    assertTrue(summary.contains("192.168.1.42"))
    assertTrue(summary.contains("A11Y_ACTIVE_HEAL"))
    assertTrue(summary.contains("exit=10"))
  }

  @Test
  fun pro24DirectBootGuardCommandOrderingAndParentRecoveryLogWork() {
    // 1. Direct Boot guard blocks Firestore SQLite until user unlocks storage
    assertFalse(FirestoreCloudBridge.canOpenFirestoreInCurrentStorageState(isUserUnlocked = false))
    assertTrue(FirestoreCloudBridge.canOpenFirestoreInCurrentStorageState(isUserUnlocked = true))

    // 2. Chronological sorting + superseding older mutually exclusive toggles
    // Reproduces 15:16:19 NET_ALL followed by older 15:16:21 NET_WIFI_ONLY
    val (orderedIds, supersededIds) = FirestoreCloudBridge.resolveOrderedPendingCommands(
      listOf(
        FirestoreCloudBridge.QueuedCommandCandidate(id = "cmd_net_all_new", command = "NET_ALL", createdClientMs = 2_000L),
        FirestoreCloudBridge.QueuedCommandCandidate(id = "cmd_wifi_old", command = "NET_WIFI_ONLY", createdClientMs = 1_000L),
        FirestoreCloudBridge.QueuedCommandCandidate(id = "cmd_ping_mid", command = "PING", createdClientMs = 1_500L),
        FirestoreCloudBridge.QueuedCommandCandidate(id = "cmd_lock_old", command = "LOCK", createdClientMs = 500L),
        FirestoreCloudBridge.QueuedCommandCandidate(id = "cmd_unlock_new", command = "UNLOCK", createdClientMs = 1_800L)
      )
    )
    assertEquals(
      listOf("cmd_lock_old", "cmd_wifi_old", "cmd_ping_mid", "cmd_unlock_new", "cmd_net_all_new"),
      orderedIds
    )
    assertEquals(setOf("cmd_lock_old", "cmd_wifi_old"), supersededIds)

    // Explicit manual toggle to NET_WIFI_ONLY AFTER NET_ALL is preserved
    val (_, supersededManualWifi) = FirestoreCloudBridge.resolveOrderedPendingCommands(
      listOf(
        FirestoreCloudBridge.QueuedCommandCandidate(id = "cmd_net_all", command = "NET_ALL", createdClientMs = 2_000L),
        FirestoreCloudBridge.QueuedCommandCandidate(id = "cmd_wifi_manual", command = "NET_WIFI_ONLY", createdClientMs = 3_000L)
      )
    )
    assertEquals(setOf("cmd_net_all"), supersededManualWifi)

    // 3. Parent immediate presence logging bypasses 60s rate limit on stale -> fresh recovery
    assertTrue(
      FirestoreCloudBridge.shouldLogPresenceImmediatelyOnParent(
        forceLogPresence = true,
        prevWasStale = false,
        isStaleNow = false
      )
    )
    assertTrue(
      FirestoreCloudBridge.shouldLogPresenceImmediatelyOnParent(
        forceLogPresence = false,
        prevWasStale = true,
        isStaleNow = false
      )
    )
    assertFalse(
      FirestoreCloudBridge.shouldLogPresenceImmediatelyOnParent(
        forceLogPresence = false,
        prevWasStale = false,
        isStaleNow = false
      )
    )
    assertFalse(
      FirestoreCloudBridge.shouldLogPresenceImmediatelyOnParent(
        forceLogPresence = false,
        prevWasStale = true,
        isStaleNow = true
      )
    )
  }

  @Test
  fun pro25PlayProtectOtaBypassAutoClickAndAbortPolicyWork() {
    // 1. Play Protect verification dialogs inside com.android.vending are allowed during OTA,
    //    while Google Play Store catalog / storefront activities remain strictly blocked!
    assertTrue(
      KidsGuardAccessibilityService.isOtaPlayProtectVerificationWindow(
        pkgLower = "com.android.vending",
        className = "com.google.android.finsky.verifier.impl.VerifyInstalledPackagesDialog",
        windowTextSample = ""
      )
    )
    assertTrue(
      KidsGuardAccessibilityService.isOtaPlayProtectVerificationWindow(
        pkgLower = "com.android.vending",
        className = "android.app.AlertDialog",
        windowTextSample = "Play Защита: Небезопасное приложение заблокировано. Подробнее"
      )
    )
    assertTrue(
      KidsGuardAccessibilityService.isOtaPlayProtectVerificationWindow(
        pkgLower = "com.android.vending",
        className = "",
        windowTextSample = "Отправить приложение на проверку? Не отправлять"
      )
    )
    // Storefront MUST return false even during OTA!
    assertFalse(
      KidsGuardAccessibilityService.isOtaPlayProtectVerificationWindow(
        pkgLower = "com.android.vending",
        className = "com.android.vending.AssetBrowserActivity",
        windowTextSample = ""
      )
    )
    assertFalse(
      KidsGuardAccessibilityService.isOtaPlayProtectVerificationWindow(
        pkgLower = "com.android.vending",
        className = "com.google.android.finsky.activities.MainActivity",
        windowTextSample = "Поиск приложений и игр Для вас Лучшие чарты"
      )
    )
    assertFalse(
      KidsGuardAccessibilityService.isOtaPlayProtectVerificationWindow(
        pkgLower = "com.android.vending",
        className = "android.widget.LinearLayout",
        windowTextSample = "Поиск игр Приложения и игры Для вас"
      )
    )
    assertFalse(
      KidsGuardAccessibilityService.isOtaPlayProtectVerificationWindow(
        pkgLower = "com.zhiliaoapp.musically",
        className = "android.app.AlertDialog",
        windowTextSample = "Play Защита"
      )
    )

    // 2. Two-step Play Protect auto-confirmation: Step 1 expands "Подробнее", Step 2 clicks "Всё равно установить"
    assertEquals(
      "подробнее",
      KidsGuardAccessibilityService.resolveOtaAutoClickActionLabel(
        isPlayProtectDialog = true,
        windowTextLower = "google play защита небезопасное приложение заблокировано",
        clickableLabelsLower = listOf("ок", "подробнее")
      )
    )
    assertEquals(
      "всё равно установить",
      KidsGuardAccessibilityService.resolveOtaAutoClickActionLabel(
        isPlayProtectDialog = true,
        windowTextLower = "google play защита небезопасное приложение заблокировано подробнее",
        clickableLabelsLower = listOf("ок", "подробнее", "всё равно установить")
      )
    )
    assertEquals(
      "не отправлять",
      KidsGuardAccessibilityService.resolveOtaAutoClickActionLabel(
        isPlayProtectDialog = true,
        windowTextLower = "отправить приложение на проверку",
        clickableLabelsLower = listOf("отправить", "не отправлять")
      )
    )
    // Never clicks "Подробнее" on non-Play-Protect text
    assertEquals(
      null,
      KidsGuardAccessibilityService.resolveOtaAutoClickActionLabel(
        isPlayProtectDialog = true,
        windowTextLower = "настройки аккаунта google",
        clickableLabelsLower = listOf("подробнее", "отмена")
      )
    )
    // Standard PackageInstaller confirmation
    assertEquals(
      "обновить",
      KidsGuardAccessibilityService.resolveOtaAutoClickActionLabel(
        isPlayProtectDialog = false,
        windowTextLower = "обновить это приложение kidsguard pro",
        clickableLabelsLower = listOf("отмена", "обновить")
      )
    )

    // 3. Timed OTA window respects deadline and clearing
    assertTrue(
      com.example.util.ApkUpdateInstaller.isOtaInstallWindowActiveAt(
        isInstalling = true,
        windowUntilMs = 100_000L,
        installStartedAtMs = 10_000L,
        nowMs = 95_000L
      )
    )
    assertFalse(
      com.example.util.ApkUpdateInstaller.isOtaInstallWindowActiveAt(
        isInstalling = true,
        windowUntilMs = 100_000L,
        installStartedAtMs = 10_000L,
        nowMs = 101_000L
      )
    )
    assertFalse(
      com.example.util.ApkUpdateInstaller.isOtaInstallWindowActiveAt(
        isInstalling = false,
        windowUntilMs = 100_000L,
        installStartedAtMs = 10_000L,
        nowMs = 50_000L
      )
    )

    // 4. Verification failure / abort stops blind ACTION_VIEW relaunch loop
    assertFalse(
      com.example.util.ApkUpdateInstaller.shouldFallbackToActionViewOnInstallerFailure(
        status = android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED,
        statusMessage = "INSTALL_FAILED_VERIFICATION_FAILURE: Install not allowed for file:///data/app/vmdl989800039.tmp"
      )
    )
    assertTrue(
      com.example.util.ApkUpdateInstaller.isPlayProtectVerificationAbort(
        status = android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED,
        statusMessage = "INSTALL_FAILED_VERIFICATION_FAILURE: Install not allowed"
      )
    )
    assertFalse(
      com.example.util.ApkUpdateInstaller.shouldFallbackToActionViewOnInstallerFailure(
        status = android.content.pm.PackageInstaller.STATUS_FAILURE_BLOCKED,
        statusMessage = "Blocked by Play Protect"
      )
    )
    assertTrue(
      com.example.util.ApkUpdateInstaller.shouldFallbackToActionViewOnInstallerFailure(
        status = android.content.pm.PackageInstaller.STATUS_FAILURE,
        statusMessage = "Transient session error"
      )
    )
  }

  @Test
  fun pro26WifiSwitchLmkAndFirebaseRecoveryHelpersWork() {
    // 1. Dynamic UDP beacon rebind detects Wi-Fi subnet/IP changes and ignores invalid IPs
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.shouldRebindUdpBeaconSocket(
        boundIp = "192.168.1.79",
        currentWifiIp = "192.168.0.104"
      )
    )
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.shouldRebindUdpBeaconSocket(
        boundIp = null,
        currentWifiIp = "192.168.0.104"
      )
    )
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldRebindUdpBeaconSocket(
        boundIp = "192.168.0.104",
        currentWifiIp = "192.168.0.104"
      )
    )
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldRebindUdpBeaconSocket(
        boundIp = "192.168.1.79",
        currentWifiIp = "0.0.0.0"
      )
    )

    // 2. Role-aware OkHttp dispatcher limits keep Child memory/threads lean against Xiaomi LMK
    val (childMax, childPerHost) = com.example.data.cloud.DirectP2pSocketEngine.computeOkHttpMaxRequestsForRole("CHILD")
    val (parentMax, parentPerHost) = com.example.data.cloud.DirectP2pSocketEngine.computeOkHttpMaxRequestsForRole("PARENT")
    assertTrue(childMax <= 24 && childPerHost <= 8)
    assertTrue(parentMax <= 48 && parentPerHost <= 12)
    assertTrue(childMax < parentMax)

    // 3. Firestore gRPC channel reset triggers on Wi-Fi switch or >=2 consecutive failures, respecting cooldown
    val t0 = 5_000_000L
    assertTrue(
      FirestoreCloudBridge.shouldResetFirestoreNetworkChannel(
        networkSwitched = true,
        consecutiveFailures = 0,
        nowMs = t0,
        lastResetMs = 0L
      )
    )
    assertFalse(
      FirestoreCloudBridge.shouldResetFirestoreNetworkChannel(
        networkSwitched = true,
        consecutiveFailures = 0,
        nowMs = t0 + 10_000L,
        lastResetMs = t0
      )
    )
    assertTrue(
      FirestoreCloudBridge.shouldResetFirestoreNetworkChannel(
        networkSwitched = false,
        consecutiveFailures = 2,
        nowMs = t0 + 30_000L,
        lastResetMs = t0
      )
    )
    assertFalse(
      FirestoreCloudBridge.shouldResetFirestoreNetworkChannel(
        networkSwitched = false,
        consecutiveFailures = 1,
        nowMs = t0 + 60_000L,
        lastResetMs = t0
      )
    )

    // 4. Watchdog fast-mode Firebase pulse fits strictly inside 8.5s WakeLock budget
    val (fastDrain, fastWrite) = FirestoreCloudBridge.computePulseTimeoutBudgetMs(fastWatchdogMode = true)
    assertTrue(fastDrain + fastWrite <= 7_500L)
    val (normDrain, normWrite) = FirestoreCloudBridge.computePulseTimeoutBudgetMs(fastWatchdogMode = false)
    assertTrue(normWrite >= fastWrite && normDrain >= fastDrain)

    // 5. Network-return JobScheduler always uses NETWORK_TYPE_ANY (never misses metered Wi-Fi/hotspot)
    assertEquals(
      android.app.job.JobInfo.NETWORK_TYPE_ANY,
      com.example.service.KidsGuardBootJobService.resolveNetworkReturnJobType(wifiOnly = true)
    )
    assertEquals(
      android.app.job.JobInfo.NETWORK_TYPE_ANY,
      com.example.service.KidsGuardBootJobService.resolveNetworkReturnJobType(wifiOnly = false)
    )

    // 6. BootPrefs allowMobileData is authoritative on Child (no silent rollback from stale Room)
    assertTrue(com.example.util.BootPrefs.resolveAuthoritativeChildAllowMobileData(bootPrefsAllowMobile = true, migratedForceEnableNow = false))
    assertFalse(com.example.util.BootPrefs.resolveAuthoritativeChildAllowMobileData(bootPrefsAllowMobile = false, migratedForceEnableNow = false))
    assertTrue(com.example.util.BootPrefs.resolveAuthoritativeChildAllowMobileData(bootPrefsAllowMobile = false, migratedForceEnableNow = true))
  }

  @Test
  fun pro26AutonomousOfflineRestrictionsAndMonotonicUsageWork() {
    // 1. Blocked app enforced offline
    assertEquals(
      com.example.util.BootPrefs.AutonomousRestrictionReason.BLOCKED,
      com.example.util.BootPrefs.evaluateAutonomousAppRestriction(
        isAppBlocked = true,
        appLimitMinutes = 0,
        appUsedMinutesToday = 0,
        dailyScreenLimitMinutes = 120,
        dailyScreenUsedMinutesToday = 10,
        isTemporarilyUnlockedByPin = false
      )
    )
    // 2. Per-app daily time limit enforced offline even when isAppBlocked == false
    assertEquals(
      com.example.util.BootPrefs.AutonomousRestrictionReason.APP_LIMIT,
      com.example.util.BootPrefs.evaluateAutonomousAppRestriction(
        isAppBlocked = false,
        appLimitMinutes = 30,
        appUsedMinutesToday = 30,
        dailyScreenLimitMinutes = 120,
        dailyScreenUsedMinutesToday = 30,
        isTemporarilyUnlockedByPin = false
      )
    )
    // 3. Total daily screen time limit enforced offline even when app itself has no limit/block
    assertEquals(
      com.example.util.BootPrefs.AutonomousRestrictionReason.DAILY_SCREEN_LIMIT,
      com.example.util.BootPrefs.evaluateAutonomousAppRestriction(
        isAppBlocked = false,
        appLimitMinutes = 0,
        appUsedMinutesToday = 5,
        dailyScreenLimitMinutes = 90,
        dailyScreenUsedMinutesToday = 95,
        isTemporarilyUnlockedByPin = false
      )
    )
    // 4. Local offline PIN temporary pass unlocks ALL 3 restriction types for emergency access
    assertEquals(
      null,
      com.example.util.BootPrefs.evaluateAutonomousAppRestriction(
        isAppBlocked = true,
        appLimitMinutes = 30,
        appUsedMinutesToday = 45,
        dailyScreenLimitMinutes = 90,
        dailyScreenUsedMinutesToday = 120,
        isTemporarilyUnlockedByPin = true
      )
    )
    // 5. Below limits & not blocked -> allowed
    assertEquals(
      null,
      com.example.util.BootPrefs.evaluateAutonomousAppRestriction(
        isAppBlocked = false,
        appLimitMinutes = 45,
        appUsedMinutesToday = 20,
        dailyScreenLimitMinutes = 120,
        dailyScreenUsedMinutesToday = 60,
        isTemporarilyUnlockedByPin = false
      )
    )
    // 6. Monotonic today usage never drops back to 0 when UsageEvents returns 0 after reboot/glitch
    assertEquals(
      42,
      com.example.util.DeviceUsageTracker.computeMonotonicTodayMinutes(
        usageEventsMinutes = 0,
        roomMinutes = 15,
        bootPrefsMinutes = 42
      )
    )
    assertEquals(
      55,
      com.example.util.DeviceUsageTracker.computeMonotonicTodayMinutes(
        usageEventsMinutes = 55,
        roomMinutes = 40,
        bootPrefsMinutes = 42
      )
    )
    // 7. Continuous open session cap allows > 30-min sessions (e.g. 60-min YouTube/game limit) to trigger
    assertTrue(com.example.util.DeviceUsageTracker.MAX_OPEN_SESSION_CAP_MS >= 2L * 3600_000L)
  }

  @Test
  fun pro27AdaptiveLocationFilterStayClusteringAndOfflineDedupWork() {
    val t0 = 1_700_000_000_000L

    // 1. Initial fix without anchor is accepted & recorded
    val initial = com.example.location.LiveLocationTracker.evaluateAdaptiveLocationUpdate(
      candidateLat = 55.75580,
      candidateLng = 37.61730,
      candidateAccuracyMeters = 20f,
      candidateSpeedKmh = 0f,
      candidateTimeMs = t0,
      anchorLat = 0.0,
      anchorLng = 0.0,
      anchorAccuracyMeters = 0f,
      anchorTimeMs = 0L
    )
    assertTrue(initial.shouldPublish)
    assertTrue(initial.shouldRecordHistory)
    assertEquals(com.example.location.LiveLocationTracker.MotionPhase.STATIONARY, initial.nextPhase)
    assertEquals("INITIAL_FIX", initial.reason)

    // 2. Stationary drift (< 50 m) stays silent — zero cloud writes, zero history duplicates
    val stationary = com.example.location.LiveLocationTracker.evaluateAdaptiveLocationUpdate(
      candidateLat = 55.75592, // ~13m north
      candidateLng = 37.61735,
      candidateAccuracyMeters = 22f,
      candidateSpeedKmh = 0.5f,
      candidateTimeMs = t0 + 180_000L,
      anchorLat = 55.75580,
      anchorLng = 37.61730,
      anchorAccuracyMeters = 20f,
      anchorTimeMs = t0,
      currentPhase = com.example.location.LiveLocationTracker.MotionPhase.STATIONARY
    )
    assertFalse(stationary.shouldPublish)
    assertFalse(stationary.shouldRecordHistory)
    assertEquals(com.example.location.LiveLocationTracker.MotionPhase.STATIONARY, stationary.nextPhase)
    assertEquals("STATIONARY_SILENT", stationary.reason)

    // 3. Real movement (>= 50 m) switches to MOVING, publishes, and records route point
    val moved = com.example.location.LiveLocationTracker.evaluateAdaptiveLocationUpdate(
      candidateLat = 55.75680, // ~111m north
      candidateLng = 37.61730,
      candidateAccuracyMeters = 15f,
      candidateSpeedKmh = 4.8f,
      candidateTimeMs = t0 + 240_000L,
      anchorLat = 55.75580,
      anchorLng = 37.61730,
      anchorAccuracyMeters = 20f,
      anchorTimeMs = t0,
      currentPhase = com.example.location.LiveLocationTracker.MotionPhase.STATIONARY
    )
    assertTrue(moved.shouldPublish)
    assertTrue(moved.shouldRecordHistory)
    assertEquals(com.example.location.LiveLocationTracker.MotionPhase.MOVING, moved.nextPhase)
    assertEquals("MOVED_50M", moved.reason)

    // 4. Manual on-demand parent refresh while stationary updates live marker WITHOUT duplicating history
    val onDemandStay = com.example.location.LiveLocationTracker.evaluateAdaptiveLocationUpdate(
      candidateLat = 55.75584, // ~4m
      candidateLng = 37.61731,
      candidateAccuracyMeters = 18f,
      candidateSpeedKmh = 0f,
      candidateTimeMs = t0 + 600_000L,
      anchorLat = 55.75580,
      anchorLng = 37.61730,
      anchorAccuracyMeters = 20f,
      anchorTimeMs = t0,
      forceOnDemand = true
    )
    assertTrue(onDemandStay.shouldPublish)
    assertFalse(onDemandStay.shouldRecordHistory)
    assertEquals("ON_DEMAND_STATIONARY", onDemandStay.reason)

    // 5. Coarse indoor jitter (accuracy 130m shifting ~60m without speed/network switch) stays silent
    val coarseJitter = com.example.location.LiveLocationTracker.evaluateAdaptiveLocationUpdate(
      candidateLat = 55.75635, // ~61m
      candidateLng = 37.61730,
      candidateAccuracyMeters = 130f,
      candidateSpeedKmh = 0f,
      candidateTimeMs = t0 + 300_000L,
      anchorLat = 55.75580,
      anchorLng = 37.61730,
      anchorAccuracyMeters = 30f,
      anchorTimeMs = t0
    )
    assertFalse(coarseJitter.shouldRecordHistory)

    // 6. Stay clustering merges consecutive points within 50 m into a single STAY entry with duration
    val rawPoints = listOf(
      com.example.data.model.LocationBreadcrumb(55.75580, 37.61730, t0, "Дом, ул. Пушкина 1", 0f, "NETWORK"),
      com.example.data.model.LocationBreadcrumb(55.75584, 37.61733, t0 + 600_000L, "Точка маршрута", 0f, "NETWORK"),
      com.example.data.model.LocationBreadcrumb(55.75582, 37.61729, t0 + 3_600_000L, "Дом, ул. Пушкина 1", 0f, "GPS"),
      com.example.data.model.LocationBreadcrumb(55.75581, 37.61731, t0 + 8_100_000L, "Дом, ул. Пушкина 1", 0f, "NETWORK"),
      // Real departure ~350m away
      com.example.data.model.LocationBreadcrumb(55.75895, 37.61730, t0 + 8_700_000L, "Школа №5", 5.2f, "GPS"),
      com.example.data.model.LocationBreadcrumb(55.75898, 37.61732, t0 + 12_300_000L, "Школа №5", 0f, "GPS")
    )
    val timeline = com.example.location.LiveLocationTracker.clusterMovementHistoryToTimeline(rawPoints, stayRadiusMeters = 50.0)
    assertEquals(2, timeline.size)
    assertEquals(com.example.location.LiveLocationTracker.TimelineEntryKind.STAY, timeline[0].kind)
    assertEquals(4, timeline[0].pointCount)
    assertEquals(135L, timeline[0].durationMinutes)
    assertEquals("2 ч 15 мин", timeline[0].formatDurationRu())
    assertEquals("Дом, ул. Пушкина 1", timeline[0].title)
    assertEquals(com.example.location.LiveLocationTracker.TimelineEntryKind.STAY, timeline[1].kind)
    assertEquals(2, timeline[1].pointCount)
    assertEquals(60L, timeline[1].durationMinutes)
    assertEquals("1 ч", timeline[1].formatDurationRu())

    // 7. Offline Store-and-Forward never records stationary (< 50 m) duplicates
    assertTrue(com.example.data.cloud.OfflineStoreAndForwardManager.shouldRecordOfflineRoutePoint(hasPrev = false, movedMeters = 0.0))
    assertFalse(com.example.data.cloud.OfflineStoreAndForwardManager.shouldRecordOfflineRoutePoint(hasPrev = true, movedMeters = 12.0))
    assertFalse(com.example.data.cloud.OfflineStoreAndForwardManager.shouldRecordOfflineRoutePoint(hasPrev = true, movedMeters = 49.9))
    assertTrue(com.example.data.cloud.OfflineStoreAndForwardManager.shouldRecordOfflineRoutePoint(hasPrev = true, movedMeters = 50.0))
  }

  @Test
  fun pro28XiaomiSurvivalSecurityAndSyncFixesWork() {
    val now = 20_000_000L

    // 1. Bug #1: JobScheduler deduplicates concurrent/back-to-back cloud pulses without self-cancellation
    assertTrue(
      com.example.service.KidsGuardBootJobService.shouldSkipDuplicateJobCloudPulse(
        pulseInFlight = true,
        lastConfirmedPulseMs = 0L,
        nowMs = now
      )
    )
    assertTrue(
      com.example.service.KidsGuardBootJobService.shouldSkipDuplicateJobCloudPulse(
        pulseInFlight = false,
        lastConfirmedPulseMs = now - 5_000L,
        nowMs = now
      )
    )
    assertFalse(
      com.example.service.KidsGuardBootJobService.shouldSkipDuplicateJobCloudPulse(
        pulseInFlight = false,
        lastConfirmedPulseMs = now - 20_000L,
        nowMs = now
      )
    )

    // 2. Bug #2: CancellationException is not counted as a network error, and fresh pulse (< 30s) protects gRPC channel
    assertTrue(FirestoreCloudBridge.isPulseCancellationError(kotlinx.coroutines.CancellationException("job replaced")))
    assertFalse(FirestoreCloudBridge.isPulseCancellationError(java.io.IOException("network down")))
    assertFalse(
      FirestoreCloudBridge.shouldResetFirestoreNetworkChannel(
        networkSwitched = false,
        consecutiveFailures = 3,
        nowMs = now,
        lastResetMs = 0L,
        lastConfirmedPulseMs = now - 10_000L
      )
    )
    assertTrue(
      FirestoreCloudBridge.shouldResetFirestoreNetworkChannel(
        networkSwitched = false,
        consecutiveFailures = 3,
        nowMs = now,
        lastResetMs = 0L,
        lastConfirmedPulseMs = now - 45_000L
      )
    )
    assertTrue(
      FirestoreCloudBridge.shouldResetFirestoreNetworkChannel(
        networkSwitched = true,
        consecutiveFailures = 0,
        nowMs = now,
        lastResetMs = 0L,
        lastConfirmedPulseMs = now - 5_000L
      )
    )

    // 3. Bug #5: Child OkHttp dispatcher limits reduced to 12/4 to protect against Xiaomi LMK
    val (childMax, childPerHost) = com.example.data.cloud.DirectP2pSocketEngine.computeOkHttpMaxRequestsForRole("CHILD")
    assertEquals(12, childMax)
    assertEquals(4, childPerHost)

    // 4. Bug #6: Transport reset cascade debounced within 3.5s, while loss/manual/4G-toggle pass immediately
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.shouldDebounceTransportReset(
        reason = "default_net_changed",
        nowMs = now,
        lastResetMs = now - 1_500L,
        hasHealthyWan = false
      )
    )
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.shouldDebounceTransportReset(
        reason = "link_ip_changed",
        nowMs = now,
        lastResetMs = now - 2_000L,
        hasHealthyWan = true
      )
    )
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldDebounceTransportReset(
        reason = "net_lost",
        nowMs = now,
        lastResetMs = now - 500L,
        hasHealthyWan = false
      )
    )
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldDebounceTransportReset(
        reason = "allowMobileData=true",
        nowMs = now,
        lastResetMs = now - 500L,
        hasHealthyWan = true
      )
    )
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldDebounceTransportReset(
        reason = "default_net_changed",
        nowMs = now,
        lastResetMs = now - 5_000L,
        hasHealthyWan = false
      )
    )

    // 5. OTA URL allowlist and PackageInstaller callback token validation
    assertTrue(
      com.example.util.ApkUpdateInstaller.isTrustedOtaApkUrl(
        "https://github.com/donmax76/KidsGuard2/releases/latest/download/KidsGuard-latest.apk"
      )
    )
    assertTrue(
      com.example.util.ApkUpdateInstaller.isTrustedOtaApkUrl(
        "http://192.168.1.42:49154/kidsguard.apk"
      )
    )
    assertFalse(
      com.example.util.ApkUpdateInstaller.isTrustedOtaApkUrl(
        "https://evil.example.com/malware.apk"
      )
    )
    assertFalse(
      com.example.util.ApkUpdateInstaller.isTrustedOtaApkUrl(
        "http://192.168.1.42:8080/evil.apk"
      )
    )
    com.example.util.ApkUpdateInstaller.registerActiveOtaSession(42, "tok_abc123")
    assertTrue(com.example.util.ApkUpdateInstaller.isAuthorizedOtaCallback(42, "tok_abc123"))
    assertFalse(com.example.util.ApkUpdateInstaller.isAuthorizedOtaCallback(42, "wrong_tok"))
    assertFalse(com.example.util.ApkUpdateInstaller.isAuthorizedOtaCallback(99, "tok_abc123"))

    // 6. Emulator synthetic US location filter blocks Googleplex & legacy demo seed, allowing real global cities
    assertTrue(com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(37.4219983, -122.084))
    assertTrue(com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(40.4093, 49.8671))   // legacy demo seed
    assertFalse(com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(40.7128, -74.0060)) // New York
    assertFalse(com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(51.5074, -0.1278))  // London
    assertFalse(com.example.location.LiveLocationTracker.isEmulatorSyntheticUsLocation(40.3777, 49.8920))  // Baku real coords
  }

  @Test
  fun pro29FirestoreRestFallbackAndBurstDedupWork() {
    val now = 30_000_000L

    // 1. Burst dedup skips redundant non-priority pulses within 3.5s while allowing priority mutations
    assertTrue(FirestoreCloudBridge.shouldSkipDuplicateChildCloudPulse("CHILD_PONG", now, now - 1_500L))
    assertTrue(FirestoreCloudBridge.shouldSkipDuplicateChildCloudPulse("JOB_NET_WAKE", now, now - 2_000L))
    assertFalse(FirestoreCloudBridge.shouldSkipDuplicateChildCloudPulse("CHILD_PONG", now, now - 5_000L))
    assertFalse(FirestoreCloudBridge.shouldSkipDuplicateChildCloudPulse("LOCK_APPLIED", now, now - 500L))
    assertFalse(FirestoreCloudBridge.shouldSkipDuplicateChildCloudPulse("POWER_SAVE_ON", now, now - 500L))
    assertFalse(FirestoreCloudBridge.shouldSkipDuplicateChildCloudPulse("POST_UPDATE_RECOVERY", now, now - 500L))

    // 2. Firestore REST v1 commit payload matches firestore.rules schema (fields + updateMask + REQUEST_TIME transform)
    val commit = FirestoreCloudBridge.buildFirestoreRestCommitPayload(
      projectId = "gen-lang-client-0664045019",
      databaseId = "ai-studio-android-kidsguar-eb6ecfcf-afa9-4665-bff2-f057402e5c1f",
      docPath = "kg_devices/122394",
      fields = mapOf(
        "pairingCode" to "122394",
        "childId" to 2L,
        "batteryPct" to 8,
        "screenOn" to false,
        "powerSaveMode" to true,
        "lastLat" to 40.3777,
        "lastSeenServerAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
      ),
      serverTimestampField = "lastSeenServerAt"
    )
    val writes = commit.getJSONArray("writes")
    assertEquals(1, writes.length())
    val write0 = writes.getJSONObject(0)
    val update = write0.getJSONObject("update")
    assertEquals(
      "projects/gen-lang-client-0664045019/databases/ai-studio-android-kidsguar-eb6ecfcf-afa9-4665-bff2-f057402e5c1f/documents/kg_devices/122394",
      update.getString("name")
    )
    val fields = update.getJSONObject("fields")
    assertEquals("122394", fields.getJSONObject("pairingCode").getString("stringValue"))
    assertEquals("2", fields.getJSONObject("childId").getString("integerValue"))
    assertEquals("8", fields.getJSONObject("batteryPct").getString("integerValue"))
    assertEquals(false, fields.getJSONObject("screenOn").getBoolean("booleanValue"))
    assertEquals(true, fields.getJSONObject("powerSaveMode").getBoolean("booleanValue"))
    assertEquals(40.3777, fields.getJSONObject("lastLat").getDouble("doubleValue"), 0.0001)
    assertFalse("serverTimestampField must be set via updateTransforms, not raw fields", fields.has("lastSeenServerAt"))

    val transforms = write0.getJSONArray("updateTransforms")
    assertEquals(1, transforms.length())
    assertEquals("lastSeenServerAt", transforms.getJSONObject(0).getString("fieldPath"))
    assertEquals("REQUEST_TIME", transforms.getJSONObject(0).getString("setToServerValue"))

    // 3. Firestore REST document field decoder restores String/Long/Boolean/Double cleanly
    val decoded = FirestoreCloudBridge.decodeFirestoreRestDocumentFields(fields)
    assertEquals("122394", decoded["pairingCode"])
    assertEquals(2L, decoded["childId"])
    assertEquals(8L, decoded["batteryPct"])
    assertEquals(false, decoded["screenOn"])
    assertEquals(true, decoded["powerSaveMode"])
  }

  @Test
  fun pro30AppBlockGuardOfflineHistoryAndBatteryOptimizationWork() {
    val now = 40_000_000L

    // 1. Explicit BLOCK_APP/UNBLOCK_APP beats stale Room DB snapshot within 120s grace window
    assertTrue(
      com.example.util.BootPrefs.resolveChildAppBlockedState(
        dbBlocked = false,
        bootBlocked = true,
        explicitDecision = Pair(true, now - 5_000L),
        nowMs = now
      )
    )
    assertFalse(
      com.example.util.BootPrefs.resolveChildAppBlockedState(
        dbBlocked = true,
        bootBlocked = false,
        explicitDecision = Pair(false, now - 5_000L),
        nowMs = now
      )
    )
    // After 120s grace expires, Room DB is authoritative when present
    assertFalse(
      com.example.util.BootPrefs.resolveChildAppBlockedState(
        dbBlocked = false,
        bootBlocked = true,
        explicitDecision = Pair(true, now - 150_000L),
        nowMs = now
      )
    )

    // 2. Offline 1-shot GNSS fallback runs ONLY away from Wi-Fi when offline & cell changed & cooldown elapsed
    assertTrue(
      KidsGuardBackgroundService.shouldAttemptOfflineSingleShotGnssFallback(
        onlineNow = false,
        netAllowed = true,
        gpsAllowed = false,
        connectedWifiSig = "",
        cellTowerChanged = true,
        hasRecentSample = true,
        nowMs = now,
        lastOfflineGnssAttemptMs = 0L
      )
    )
    // At home on Wi-Fi -> NEVER wakes GPS
    assertFalse(
      KidsGuardBackgroundService.shouldAttemptOfflineSingleShotGnssFallback(
        onlineNow = false,
        netAllowed = true,
        gpsAllowed = false,
        connectedWifiSig = "wifi:home",
        cellTowerChanged = true,
        hasRecentSample = false,
        nowMs = now,
        lastOfflineGnssAttemptMs = 0L
      )
    )
    // Within 12-min cooldown -> skipped
    assertFalse(
      KidsGuardBackgroundService.shouldAttemptOfflineSingleShotGnssFallback(
        onlineNow = false,
        netAllowed = true,
        gpsAllowed = false,
        connectedWifiSig = "",
        cellTowerChanged = true,
        hasRecentSample = true,
        nowMs = now,
        lastOfflineGnssAttemptMs = now - 5L * 60_000L
      )
    )

    // 3. Offline cell-tower stub TTL covers a full 24h day (not 6h which dropped school-day history)
    assertTrue(
      com.example.data.cloud.OfflineStoreAndForwardManager.OFFLINE_CELL_STUB_TTL_MS >= 24L * 3600_000L
    )

    // 4. Firestore REST v1 batch commit encodes multiple offline location points cleanly
    val batchPayload = FirestoreCloudBridge.buildFirestoreRestBatchCommitPayload(
      projectId = "gen-lang-client-0664045019",
      databaseId = "(default)",
      writesSpec = listOf(
        Triple(
          "kg_devices/122394/locations/loc_1",
          mapOf("lat" to 40.3886, "lng" to 49.9640, "source" to "GPS", "recordedAtMs" to now),
          "createdAt"
        ),
        Triple(
          "kg_devices/122394/locations/loc_2",
          mapOf("lat" to 40.3910, "lng" to 49.9680, "source" to "CELL", "recordedAtMs" to now + 60_000L),
          "createdAt"
        )
      )
    )
    val batchWrites = batchPayload.getJSONArray("writes")
    assertEquals(2, batchWrites.length())
    assertEquals(
      "projects/gen-lang-client-0664045019/databases/(default)/documents/kg_devices/122394/locations/loc_1",
      batchWrites.getJSONObject(0).getJSONObject("update").getString("name")
    )
    assertEquals(
      "REQUEST_TIME",
      batchWrites.getJSONObject(1).getJSONArray("updateTransforms").getJSONObject(0).getString("setToServerValue")
    )

    // 5. Adaptive parent PING avoids waking fresh online/sleeping children every 60s
    assertEquals(180_000L, com.example.ui.ParentControlViewModel.PARENT_HEARTBEAT_PING_INTERVAL_MS)
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.PARENT_PRESENCE_TIMEOUT_MS >=
        com.example.ui.ParentControlViewModel.PARENT_HEARTBEAT_PING_INTERVAL_MS * 2 + 30_000L
    )
    assertFalse(
      com.example.ui.ParentControlViewModel.shouldSendPeriodicParentPing(
        lastPulseAgeMs = 60_000L,
        isChildScreenOn = true,
        isChildOnlineNow = true
      )
    )
    assertFalse(
      com.example.ui.ParentControlViewModel.shouldSendPeriodicParentPing(
        lastPulseAgeMs = 240_000L,
        isChildScreenOn = false,
        isChildOnlineNow = true
      )
    )
    assertTrue(
      com.example.ui.ParentControlViewModel.shouldSendPeriodicParentPing(
        lastPulseAgeMs = 200_000L,
        isChildScreenOn = true,
        isChildOnlineNow = true
      )
    )
    assertTrue(
      com.example.ui.ParentControlViewModel.shouldSendPeriodicParentPing(
        lastPulseAgeMs = 30_000L,
        isChildScreenOn = true,
        isChildOnlineNow = false
      )
    )

    // 6. Slow 5-min diagnostic log cooldown for noisy routine actions
    assertEquals(300_000L, com.example.util.DeviceControlDebugger.cooldownForRateLimitedActionMs("ОТКРЫТИЕ_ПРОГРАММЫ"))
    assertEquals(300_000L, com.example.util.DeviceControlDebugger.cooldownForRateLimitedActionMs("FIREBASE_СТАТУС_РЕБЁНКА"))
    assertEquals(60_000L, com.example.util.DeviceControlDebugger.cooldownForRateLimitedActionMs("СТАТУС_ОНЛАЙН"))
  }

  @Test
  fun pro31FirestoreCommandsLimitAndBlindLanDvrScanGuardWork() {
    // 1. Firestore /commands list query limit MUST strictly satisfy firestore.rules (request.query.limit <= 30)
    assertTrue(FirestoreCloudBridge.MAX_PENDING_COMMANDS_QUERY_LIMIT in 1..30)

    // 2. Blind /24 LAN scan on port 49152 (UPnP/DVR port) is NEVER allowed when cloud/WAN is online
    //    or when known Child IP is in a different subnet (e.g. Child 192.168.0.187 vs Parent 192.168.1.71)
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldRunBlindLanSubnetScan(
        myIp = "192.168.1.71",
        knownChildLanIp = "192.168.0.187",
        hasLiveWanOrCloud = true,
        explicitManualForce = true
      )
    )
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldRunBlindLanSubnetScan(
        myIp = "192.168.1.71",
        knownChildLanIp = "192.168.0.187",
        hasLiveWanOrCloud = false,
        explicitManualForce = true
      )
    )
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldRunBlindLanSubnetScan(
        myIp = "192.168.1.71",
        knownChildLanIp = "192.168.1.150",
        hasLiveWanOrCloud = true,
        explicitManualForce = true
      )
    )
    assertFalse(
      com.example.data.cloud.DirectP2pSocketEngine.shouldRunBlindLanSubnetScan(
        myIp = "192.168.1.71",
        knownChildLanIp = "",
        hasLiveWanOrCloud = false,
        explicitManualForce = false
      )
    )
    // Allowed ONLY on explicit manual offline fallback when child is not known to be in another subnet
    assertTrue(
      com.example.data.cloud.DirectP2pSocketEngine.shouldRunBlindLanSubnetScan(
        myIp = "192.168.1.71",
        knownChildLanIp = "192.168.1.150",
        hasLiveWanOrCloud = false,
        explicitManualForce = true
      )
    )
  }

  @Test
  fun pro32ParentPolicyAntiRollbackAndAdditiveSyncGuardWork() {
    val tiktok = "com.zhiliaoapp.musically"
    val insta = "com.instagram.android"
    val youtube = "com.google.android.youtube"

    // 1. Background auto-sync (isExplicitUserChange = false) NEVER removes existing blocks (additive only)
    val bgDecision = com.example.data.cloud.RealtimeCloudRelay.evaluateIncomingParentPolicyApps(
      currentBlockedPackages = setOf(tiktok, insta),
      incomingBlockedPackages = setOf(youtube),
      policyTs = 2_000_000L,
      localPolicyUpdatedAtMs = 1_000_000L,
      isExplicitUserChange = false
    )
    assertEquals(setOf(tiktok, insta, youtube), bgDecision.effectiveBlockedPackages)
    assertEquals(setOf(tiktok, insta), bgDecision.protectedFromUnblock)

    // 2. Older/stale PARENT_POLICY_SYNC (policyTs < localPolicyUpdatedAtMs) NEVER removes blocks even if explicit=true
    val staleDecision = com.example.data.cloud.RealtimeCloudRelay.evaluateIncomingParentPolicyApps(
      currentBlockedPackages = setOf(tiktok, insta),
      incomingBlockedPackages = emptySet(),
      policyTs = 1_000_000L,
      localPolicyUpdatedAtMs = 2_000_000L,
      isExplicitUserChange = true
    )
    assertEquals(setOf(tiktok, insta), staleDecision.effectiveBlockedPackages)
    assertEquals(setOf(tiktok, insta), staleDecision.protectedFromUnblock)

    // 3. Explicit newer parent change (isExplicitUserChange = true, policyTs >= local) DOES allow genuine unblock
    val explicitDecision = com.example.data.cloud.RealtimeCloudRelay.evaluateIncomingParentPolicyApps(
      currentBlockedPackages = setOf(tiktok, insta),
      incomingBlockedPackages = setOf(insta),
      policyTs = 3_000_000L,
      localPolicyUpdatedAtMs = 2_000_000L,
      isExplicitUserChange = true
    )
    assertEquals(setOf(insta), explicitDecision.effectiveBlockedPackages)
    assertTrue(explicitDecision.protectedFromUnblock.isEmpty())
  }

  @Test
  fun pro32WifiOnlyDefaultAndNoAuto4gMigrationsWork() {
    // 1. Fresh ChildProfileEntity and BootConfig default strictly to Wi-Fi-only (allowMobileData = false)
    val child = com.example.data.model.ChildProfileEntity(
      name = "Наза",
      age = 10,
      pairingCode = "122-394"
    )
    assertFalse("ChildProfileEntity must default to Wi-Fi-only", child.allowMobileData)
    assertFalse("BootConfig must default to Wi-Fi-only", com.example.util.BootPrefs.BootConfig().allowMobileData)

    // 2. Child allowMobileData resolver preserves false when migratedForceEnableNow = false
    assertFalse(
      com.example.util.BootPrefs.resolveAuthoritativeChildAllowMobileData(
        bootPrefsAllowMobile = false,
        migratedForceEnableNow = false
      )
    )
    // 3. Explicit true in BootPrefs (only when parent manually enabled 4G) is still preserved
    assertTrue(
      com.example.util.BootPrefs.resolveAuthoritativeChildAllowMobileData(
        bootPrefsAllowMobile = true,
        migratedForceEnableNow = false
      )
    )
  }

  @Test
  fun pro33TargetedPolicyUnblockNeverRemovesUnrelatedAppsWork() {
    val tiktok = "com.zhiliaoapp.musically"
    val insta = "com.instagram.android"
    val twitch = "tv.twitch.android.app"

    // 1. Blocking TikTok sends explicitUnblockedPackages = emptySet() -> NEVER unblocks twitch or insta
    val blockDecision = com.example.data.cloud.RealtimeCloudRelay.evaluateIncomingParentPolicyApps(
      currentBlockedPackages = setOf(twitch, insta),
      incomingBlockedPackages = setOf(tiktok, insta),
      policyTs = 5_000_000L,
      localPolicyUpdatedAtMs = 4_000_000L,
      isExplicitUserChange = false,
      explicitUnblockedPackages = emptySet()
    )
    assertEquals(setOf(twitch, insta, tiktok), blockDecision.effectiveBlockedPackages)
    assertEquals(setOf(twitch), blockDecision.protectedFromUnblock)

    // 2. Explicitly unblocking ONLY TikTok removes ONLY TikTok, keeping twitch and insta protected
    val targetedUnblock = com.example.data.cloud.RealtimeCloudRelay.evaluateIncomingParentPolicyApps(
      currentBlockedPackages = setOf(tiktok, twitch, insta),
      incomingBlockedPackages = setOf(insta),
      policyTs = 6_000_000L,
      localPolicyUpdatedAtMs = 5_000_000L,
      isExplicitUserChange = true,
      explicitUnblockedPackages = setOf(tiktok)
    )
    assertEquals(setOf(twitch, insta), targetedUnblock.effectiveBlockedPackages)
    assertEquals(setOf(twitch), targetedUnblock.protectedFromUnblock)

    // 3. Pro 33 targeted mode with explicit=true but empty explicitUnblockedPackages removes ZERO apps
    val emptyTargeted = com.example.data.cloud.RealtimeCloudRelay.evaluateIncomingParentPolicyApps(
      currentBlockedPackages = setOf(tiktok, twitch),
      incomingBlockedPackages = setOf(tiktok),
      policyTs = 7_000_000L,
      localPolicyUpdatedAtMs = 6_000_000L,
      isExplicitUserChange = true,
      explicitUnblockedPackages = emptySet()
    )
    assertEquals(setOf(tiktok, twitch), emptyTargeted.effectiveBlockedPackages)
    assertEquals(setOf(twitch), emptyTargeted.protectedFromUnblock)
  }

  @Test
  fun pro34BinaryTombstoneParserAndEnergyNormProfilerWork() {
    // 1. Binary Android 16 HyperOS Tombstone protobuf with raw garbage control bytes NEVER produces garbled output
    val rawGarbageHeader = byteArrayOf(0x0A, 0x4C) +
      "Redmi/dew_ru/dew:16/BP2A.250605.031.A3/OS3.0.306.0.WBNRUXM:user/release-keys".toByteArray() +
      byteArrayOf(0x12, 0x22, 0x00, 0x1B, 0x08, 0x02) +
      "2026-12-24 01:02:35.652468960+0400".toByteArray() +
      byteArrayOf(0x00, 0x01, 0x05, 0x1A, 0x10) +
      "u:r:untrusted_app:s0".toByteArray()
    // Without signal/lib info -> returns null (falls back to clean Russian text, NEVER binary garbage!)
    org.junit.Assert.assertNull(
      com.example.util.XiaomiDiagnosticsHelper.extractCrashSummaryFromExitBytes(5, rawGarbageHeader)
    )

    // With signal + .so + abort message inside binary Tombstone -> extracts clean human-readable summary
    val binaryWithCrash = rawGarbageHeader +
      byteArrayOf(0x00, 0x12, 0x07) + "SIGABRT".toByteArray() +
      byteArrayOf(0x00, 0x1A, 0x0A) + "libgrpc.so".toByteArray() +
      byteArrayOf(0x00, 0x22, 0x1F) + "Abort message: Check failed: ok".toByteArray() +
      byteArrayOf(0x00, 0x00)
    val parsedNative = com.example.util.XiaomiDiagnosticsHelper.extractCrashSummaryFromExitBytes(5, binaryWithCrash)
    org.junit.Assert.assertNotNull(parsedNative)
    assertTrue(parsedNative!!.contains("SIGABRT"))
    assertTrue(parsedNative.contains("libgrpc.so"))
    assertTrue(parsedNative.contains("Check failed"))
    assertFalse("Parsed native summary must never contain control bytes", parsedNative.any { it.code < 0x20 })

    // 2. Energy norm profiler: IDLE low load -> OK (<= 1.5%/h)
    val idleMod = com.example.util.AppEnergyMeter.ModuleActivitySnapshot(
      networkPacketsPerMin = 4,
      a11yEventsPerMin = 6,
      bgTicksPerMin = 1,
      gpsFixesPerMin = 0,
      screenCapturesPerMin = 0,
      windowSeconds = 60
    )
    val idleOk = com.example.util.AppEnergyMeter.computeEnergyProfile(
      liveStreamActive = false,
      parentWatchingActive = false,
      gpsSatelliteEnabled = false,
      networkLocationEnabled = false,
      dnsVpnActive = true,
      cpuPercent1m = 0.7f,
      moduleSnapshot = idleMod,
      systemReading = null,
      batteryCapacityMah = 4500
    )
    assertEquals(com.example.util.AppEnergyMeter.OperatingMode.IDLE, idleOk.mode)
    assertEquals(com.example.util.AppEnergyMeter.NormStatus.OK, idleOk.normStatus)
    assertTrue(idleOk.totalPercentPerHour <= 1.5f)
    assertEquals(0f, idleOk.breakdown.screenMah, 0.01f)
    assertEquals(0f, idleOk.breakdown.gpsMah, 0.01f)
    assertTrue(idleOk.idlePctPerHour > 0f)

    // 3. Energy norm profiler: IDLE runaway CPU / HealthStats spike -> OVER_NORM!
    val idleSpike = com.example.util.AppEnergyMeter.computeEnergyProfile(
      liveStreamActive = false,
      parentWatchingActive = false,
      gpsSatelliteEnabled = false,
      networkLocationEnabled = false,
      dnsVpnActive = false,
      cpuPercent1m = 12.0f,
      moduleSnapshot = idleMod,
      systemReading = com.example.util.AppEnergyMeter.Reading(appPercent = 8, mahPerHour = 190f, percentPerHour = 4.2f, windowHours = 1f),
      batteryCapacityMah = 4500
    )
    assertEquals(com.example.util.AppEnergyMeter.NormStatus.OVER_NORM, idleSpike.normStatus)
    assertTrue(idleSpike.formatLogSummary(2L).contains("ПРЕВЫШЕНИЕ НОРМЫ"))

    // 4. Energy norm profiler: LIVE_SCREEN active capture -> screenMah dominates, preserves IDLE baseline!
    val liveMod = com.example.util.AppEnergyMeter.ModuleActivitySnapshot(
      networkPacketsPerMin = 40,
      a11yEventsPerMin = 25,
      bgTicksPerMin = 2,
      gpsFixesPerMin = 0,
      screenCapturesPerMin = 30,
      windowSeconds = 60
    )
    val liveProfile = com.example.util.AppEnergyMeter.computeEnergyProfile(
      liveStreamActive = true,
      parentWatchingActive = true,
      gpsSatelliteEnabled = false,
      networkLocationEnabled = true,
      dnsVpnActive = true,
      cpuPercent1m = 14.0f,
      moduleSnapshot = liveMod,
      systemReading = null,
      batteryCapacityMah = 4500,
      prevIdlePctHr = idleOk.idlePctPerHour,
      prevIdleMahHr = idleOk.idleMahPerHour
    )
    assertEquals(com.example.util.AppEnergyMeter.OperatingMode.LIVE_SCREEN, liveProfile.mode)
    assertEquals(com.example.util.AppEnergyMeter.NormStatus.OK, liveProfile.normStatus)
    assertTrue("Screen capture must be top consumer during LIVE stream", liveProfile.breakdown.screenMah > liveProfile.breakdown.networkMah)
    assertEquals(idleOk.idlePctPerHour, liveProfile.idlePctPerHour, 0.01f)
    assertTrue(liveProfile.liveScreenPctPerHour > idleOk.idlePctPerHour)
  }

  @Test
  fun pro35ParentEntryPinLockAndUnifiedPinGateWork() {
    // 1. Parent phone on cold start / after ON_STOP (unlocked = false) MUST require unified PIN entry
    assertTrue(
      com.example.ui.ParentControlViewModel.shouldRequireParentAppEntryPin(
        deviceRole = com.example.ui.AppRole.PARENT,
        isParentAppUnlocked = false,
        isTemporaryParentSessionOnChildPhone = false
      )
    )
    // 2. Once Parent entered the unified PIN -> unlocked
    assertFalse(
      com.example.ui.ParentControlViewModel.shouldRequireParentAppEntryPin(
        deviceRole = com.example.ui.AppRole.PARENT,
        isParentAppUnlocked = true,
        isTemporaryParentSessionOnChildPhone = false
      )
    )
    // 3. Temporary parent session on Child phone (already verified via SecurityPinDialog) -> no double PIN prompt
    assertFalse(
      com.example.ui.ParentControlViewModel.shouldRequireParentAppEntryPin(
        deviceRole = com.example.ui.AppRole.PARENT,
        isParentAppUnlocked = false,
        isTemporaryParentSessionOnChildPhone = true
      )
    )
    // 4. Child and unconfigured roles do not show Parent entry lock screen
    assertFalse(
      com.example.ui.ParentControlViewModel.shouldRequireParentAppEntryPin(
        deviceRole = com.example.ui.AppRole.CHILD,
        isParentAppUnlocked = false,
        isTemporaryParentSessionOnChildPhone = false
      )
    )
    assertFalse(
      com.example.ui.ParentControlViewModel.shouldRequireParentAppEntryPin(
        deviceRole = com.example.ui.AppRole.UNCONFIGURED,
        isParentAppUnlocked = false,
        isTemporaryParentSessionOnChildPhone = false
      )
    )
    // 5. Unified PIN resolution prefers custom non-default PIN identically across Parent entry & Child unlock
    assertEquals(
      "774499",
      com.example.util.BootPrefs.resolveAuthoritativePin(
        roomMasterPin = "1234",
        roomUninstallPin = "1234",
        bootPrefsPin = "774499"
      )
    )
  }

  @Test
  fun pro37PinBackgroundGraceEnergyNormAndSecondParentUnblockGuardWork() {
    // 1. Parent PIN background grace: brief switch (< 7 min) stays unlocked; >= 7 min relocks
    val t0 = 1_000_000L
    assertEquals(7L * 60_000L, com.example.ui.ParentControlViewModel.PARENT_ENTRY_PIN_IDLE_TIMEOUT_MS)
    assertFalse(
      com.example.ui.ParentControlViewModel.shouldRelockParentAfterBackground(
        wasUnlocked = true,
        backgroundedAtElapsedMs = t0,
        resumedAtElapsedMs = t0 + 2 * 60_000L
      )
    )
    assertFalse(
      com.example.ui.ParentControlViewModel.shouldRelockParentAfterBackground(
        wasUnlocked = true,
        backgroundedAtElapsedMs = t0,
        resumedAtElapsedMs = t0 + 6 * 60_000L + 59_000L
      )
    )
    assertTrue(
      com.example.ui.ParentControlViewModel.shouldRelockParentAfterBackground(
        wasUnlocked = true,
        backgroundedAtElapsedMs = t0,
        resumedAtElapsedMs = t0 + 7 * 60_000L
      )
    )

    // 2. Real battery drain (1.7%/h <= 3.5%/h norm) during Parent View NEVER triggers false red OVER_NORM!
    val viewMod = com.example.util.AppEnergyMeter.ModuleActivitySnapshot(
      networkPacketsPerMin = 18,
      a11yEventsPerMin = 15,
      bgTicksPerMin = 2,
      gpsFixesPerMin = 0,
      screenCapturesPerMin = 0,
      windowSeconds = 60
    )
    val normalView = com.example.util.AppEnergyMeter.computeEnergyProfile(
      liveStreamActive = false,
      parentWatchingActive = true,
      gpsSatelliteEnabled = false,
      networkLocationEnabled = true,
      dnsVpnActive = false,
      cpuPercent1m = 4.5f,
      moduleSnapshot = viewMod,
      systemReading = null,
      batteryCapacityMah = 5886
    )
    assertEquals(com.example.util.AppEnergyMeter.NormStatus.OK, normalView.normStatus)
    // Even with a short CPU burst (20%) while real drain is still well under norm (1.7%/h <= 3.5%/h), max ELEVATED (never OVER_NORM!)
    val cpuBurstUnderNorm = com.example.util.AppEnergyMeter.computeEnergyProfile(
      liveStreamActive = false,
      parentWatchingActive = true,
      gpsSatelliteEnabled = false,
      networkLocationEnabled = true,
      dnsVpnActive = false,
      cpuPercent1m = 20.0f,
      moduleSnapshot = viewMod,
      systemReading = null,
      batteryCapacityMah = 5886
    )
    assertEquals(com.example.util.AppEnergyMeter.NormStatus.ELEVATED, cpuBurstUnderNorm.normStatus)

    // 3. Background auto-sync (explicit=false) from 2nd parent phone NEVER re-blocks an app explicitly unblocked by Parent 1
    val tiktok = "com.zhiliaoapp.musically"
    val insta = "com.instagram.android"
    val secondParentSync = com.example.data.cloud.RealtimeCloudRelay.evaluateIncomingParentPolicyApps(
      currentBlockedPackages = setOf(insta),
      incomingBlockedPackages = setOf(insta, tiktok),
      policyTs = 9_000_000L,
      localPolicyUpdatedAtMs = 8_000_000L,
      isExplicitUserChange = false,
      explicitUnblockedPackages = emptySet(),
      explicitlyUnblockedLocally = setOf(tiktok)
    )
    assertEquals(setOf(insta), secondParentSync.effectiveBlockedPackages)
    assertEquals(setOf(tiktok), secondParentSync.protectedFromReblock)
  }

  @Test
  fun pro39_oneTimeAppAllowanceLifecycleAndAutoExpiry() {
    val t0 = 1_766_000_000_000L
    // 1. Duration math & clamping
    assertEquals(0L, com.example.util.BootPrefs.computeOneTimeAppAllowUntilMs(0, t0))
    assertEquals(0L, com.example.util.BootPrefs.computeOneTimeAppAllowUntilMs(-5, t0))
    val until10 = com.example.util.BootPrefs.computeOneTimeAppAllowUntilMs(10, t0)
    assertEquals(t0 + 10L * 60_000L, until10)
    val untilCapped = com.example.util.BootPrefs.computeOneTimeAppAllowUntilMs(999, t0)
    assertEquals(t0 + 240L * 60_000L, untilCapped)

    assertTrue(com.example.util.BootPrefs.isOneTimeAppAllowActive(until10, t0 + 1_000L))
    assertEquals(10, com.example.util.BootPrefs.remainingOneTimeAppAllowMinutes(until10, t0 + 1_000L))
    assertEquals(1, com.example.util.BootPrefs.remainingOneTimeAppAllowMinutes(until10, until10 - 15_000L))
    assertFalse(com.example.util.BootPrefs.isOneTimeAppAllowActive(until10, until10 + 1L))
    assertEquals(0, com.example.util.BootPrefs.remainingOneTimeAppAllowMinutes(until10, until10 + 1L))

    // 2. While one-time allowance is active, blocked / limit-exceeded app is allowed without changing daily limit
    val pkg = "com.zhiliaoapp.musically"
    com.example.util.BootPrefs.saveOneTimeAppAllow(null, pkg, until10, t0)
    assertEquals(until10, com.example.util.BootPrefs.getOneTimeAppAllowUntilMs(null, pkg, t0 + 30_000L))
    val activeNow = com.example.util.BootPrefs.getOneTimeAppAllowUntilMs(null, pkg, t0 + 5L * 60_000L) > 0L
    assertTrue(activeNow)
    org.junit.Assert.assertNull(
      com.example.util.BootPrefs.evaluateAutonomousAppRestriction(
        isAppBlocked = true,
        appLimitMinutes = 30,
        appUsedMinutesToday = 45,
        dailyScreenLimitMinutes = 120,
        dailyScreenUsedMinutesToday = 60,
        isTemporarilyUnlockedByPin = activeNow
      )
    )

    // 3. After 10 min expire, prune returns the package once and zeroes it out — original block & daily limit apply again
    val expired = com.example.util.BootPrefs.pruneExpiredOneTimeAppAllows(null, until10 + 1_000L)
    assertTrue(expired.contains(pkg))
    assertEquals(0L, com.example.util.BootPrefs.getOneTimeAppAllowUntilMs(null, pkg, until10 + 2_000L))
    assertEquals(
      com.example.util.BootPrefs.AutonomousRestrictionReason.BLOCKED,
      com.example.util.BootPrefs.evaluateAutonomousAppRestriction(
        isAppBlocked = true,
        appLimitMinutes = 30,
        appUsedMinutesToday = 45,
        dailyScreenLimitMinutes = 120,
        dailyScreenUsedMinutesToday = 60,
        isTemporarilyUnlockedByPin = false
      )
    )
    assertEquals(
      com.example.util.BootPrefs.AutonomousRestrictionReason.APP_LIMIT,
      com.example.util.BootPrefs.evaluateAutonomousAppRestriction(
        isAppBlocked = false,
        appLimitMinutes = 30,
        appUsedMinutesToday = 45,
        dailyScreenLimitMinutes = 120,
        dailyScreenUsedMinutesToday = 60,
        isTemporarilyUnlockedByPin = false
      )
    )
  }

  @Test
  fun pro40_antiTamperXiaomiHyperOsAndInstallerShields() {
    // 1. All Xiaomi HyperOS / Android Settings, Installer & Permission packages are monitored with content events
    val guardedPkgs = listOf(
      "com.android.settings",
      "com.xiaomi.misettings",
      "com.miui.securitycenter",
      "com.miui.powerkeeper",
      "com.miui.permcenter",
      "com.miui.cleanmaster",
      "com.miui.guardprovider",
      "com.google.android.packageinstaller",
      "com.miui.packageinstaller",
      "com.google.android.permissioncontroller",
      "com.android.vpndialogs"
    )
    for (pkg in guardedPkgs) {
      assertTrue("Expected $pkg to be guarded", KidsGuardAccessibilityService.isSettingsOrSecurityPackage(pkg))
      val cfg = KidsGuardAccessibilityService.computeDynamicAccessibilityConfig(pkg, isBrowserApp = false, hasBlockedWebRules = false)
      assertTrue(
        "Expected TYPE_WINDOW_CONTENT_CHANGED enabled for $pkg",
        (cfg.first and android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) != 0
      )
    }

    // 2. Any mention of KidsGuard inside Settings/Security/Installer/Permissions is immediately blocked (even HyperOS "Закрыть")
    org.junit.Assert.assertNotNull(
      KidsGuardAccessibilityService.detectSensitiveSettingsTamper("О приложении KidsGuard Закрыть Очистить", "com.miui.securitycenter")
    )
    org.junit.Assert.assertNotNull(
      KidsGuardAccessibilityService.detectSensitiveSettingsTamper("KidsGuard Удалить приложение?", "com.miui.packageinstaller")
    )
    org.junit.Assert.assertNotNull(
      KidsGuardAccessibilityService.detectSensitiveSettingsTamper("Разрешения KidsGuard Местоположение", "com.google.android.permissioncontroller")
    )

    // 3. Xiaomi Security network-cut, lock-apps removal, ultra battery saver, force-stop dialogs, and Accessibility are blocked
    org.junit.Assert.assertNotNull(
      KidsGuardAccessibilityService.detectSensitiveSettingsTamper("Сетевые подключения Wi-Fi Фоновые подключения", "com.miui.securitycenter")
    )
    org.junit.Assert.assertNotNull(
      KidsGuardAccessibilityService.detectSensitiveSettingsTamper("Закрепить приложения в памяти", "com.miui.securitycenter")
    )
    org.junit.Assert.assertNotNull(
      KidsGuardAccessibilityService.detectSensitiveSettingsTamper("Ультраэкономия заряда батареи", "com.miui.powerkeeper")
    )
    org.junit.Assert.assertNotNull(
      KidsGuardAccessibilityService.detectSensitiveSettingsTamper("Принудительно остановить приложение", "com.android.settings")
    )
    org.junit.Assert.assertNotNull(
      KidsGuardAccessibilityService.detectSensitiveSettingsTamper("Скачанные приложения Специальные возможности", "com.android.settings")
    )

    // 4. Harmless Settings screens (Wi-Fi list, Brightness, Sound, Bluetooth) are NOT falsely blocked!
    org.junit.Assert.assertNull(
      KidsGuardAccessibilityService.detectSensitiveSettingsTamper("Wi-Fi Подключено HomeNet Доступные сети", "com.android.settings")
    )
    org.junit.Assert.assertNull(
      KidsGuardAccessibilityService.detectSensitiveSettingsTamper("Экран Яркость Тёмная тема Частота обновления", "com.android.settings")
    )
    org.junit.Assert.assertNull(
      KidsGuardAccessibilityService.detectSensitiveSettingsTamper("Звук и вибрация Громкость мультимедиа Рингтон", "com.android.settings")
    )
  }

  @Test
  fun pro42_unifiedMasterPinCloudSyncAndHistoricalExitStaleness() {
    val now = 1_766_770_000_000L

    // 1. Freshly installed 2nd Parent (local "1234") ALWAYS adopts real family PIN from Firebase/MQTT
    assertEquals(
      BootPrefs.PinCloudSyncAction.APPLY_CLOUD,
      BootPrefs.resolveCloudMasterPinSync(
        localPin = "1234",
        localUpdatedAtMs = 0L,
        cloudPin = "8520",
        cloudUpdatedAtMs = now - 3_600_000L
      )
    )
    // Even if cloud timestamp is 0 (legacy doc), non-default cloud PIN replaces local default "1234"
    assertEquals(
      BootPrefs.PinCloudSyncAction.APPLY_CLOUD,
      BootPrefs.resolveCloudMasterPinSync(
        localPin = "1234",
        localUpdatedAtMs = 0L,
        cloudPin = "904123",
        cloudUpdatedAtMs = 0L
      )
    )

    // 2. Parent 1 or Child with existing custom PIN seeds empty cloud (or cloud "1234")
    assertEquals(
      BootPrefs.PinCloudSyncAction.PUBLISH_LOCAL,
      BootPrefs.resolveCloudMasterPinSync(
        localPin = "8520",
        localUpdatedAtMs = 0L,
        cloudPin = null,
        cloudUpdatedAtMs = 0L
      )
    )
    assertEquals(
      BootPrefs.PinCloudSyncAction.PUBLISH_LOCAL,
      BootPrefs.resolveCloudMasterPinSync(
        localPin = "8520",
        localUpdatedAtMs = 0L,
        cloudPin = "1234",
        cloudUpdatedAtMs = now
      )
    )

    // 3. When PIN is later changed on any device, newer timestamp wins across all devices
    assertEquals(
      BootPrefs.PinCloudSyncAction.APPLY_CLOUD,
      BootPrefs.resolveCloudMasterPinSync(
        localPin = "8520",
        localUpdatedAtMs = now - 60_000L,
        cloudPin = "4917",
        cloudUpdatedAtMs = now
      )
    )
    assertEquals(
      BootPrefs.PinCloudSyncAction.PUBLISH_LOCAL,
      BootPrefs.resolveCloudMasterPinSync(
        localPin = "4917",
        localUpdatedAtMs = now,
        cloudPin = "8520",
        cloudUpdatedAtMs = now - 60_000L
      )
    )

    // 4. Equal PINs -> NO_OP; default on both sides -> NO_OP
    assertEquals(
      BootPrefs.PinCloudSyncAction.NO_OP,
      BootPrefs.resolveCloudMasterPinSync("8520", now, "8520", now)
    )
    assertEquals(
      BootPrefs.PinCloudSyncAction.NO_OP,
      BootPrefs.resolveCloudMasterPinSync("1234", 0L, null, 0L)
    )

    // 5. Reverse-timestamp docId sorts newest SET_MASTER_PIN first and passes firestore.rules isValidDocId
    val olderId = FirestoreCloudBridge.buildPinCommandDocId(now - 10_000L, "aaaaaa")
    val newerId = FirestoreCloudBridge.buildPinCommandDocId(now, "bbbbbb")
    assertTrue("Newer PIN docId must sort lexicographically BEFORE older PIN docId", newerId < olderId)
    assertTrue("PIN docId must sort before legacy cmd_* IDs", newerId < "cmd_${now}_abcdef")
    assertTrue("PIN docId must match firestore.rules regex", newerId.matches(Regex("^[a-zA-Z0-9_\\-]{3,64}$")))

    // 6. Child MQTT subscriptions include isolated pin_code_<pairingCode> topic
    val childTopics = com.example.data.cloud.DirectP2pSocketEngine.buildChildSubscriptionTopics(2L, "122-394")
    assertTrue(childTopics.contains("${com.example.data.cloud.DirectP2pSocketEngine.TOPIC_DATA}/pin_code_122394"))

    // 7. Historical crash (>60m ago) becomes calm archive when child is online now, stays alert when recent or offline
    assertTrue(
      XiaomiDiagnosticsHelper.isHistoricalExitStaleWhenOnline(
        lastExitReasonCode = 5,
        lastExitAtMs = now - 90L * 60_000L,
        isChildOnlineNow = true,
        nowMs = now
      )
    )
    assertFalse(
      XiaomiDiagnosticsHelper.isHistoricalExitStaleWhenOnline(
        lastExitReasonCode = 5,
        lastExitAtMs = now - 15L * 60_000L,
        isChildOnlineNow = true,
        nowMs = now
      )
    )
    assertFalse(
      XiaomiDiagnosticsHelper.isHistoricalExitStaleWhenOnline(
        lastExitReasonCode = 5,
        lastExitAtMs = now - 90L * 60_000L,
        isChildOnlineNow = false,
        nowMs = now
      )
    )
  }
}
