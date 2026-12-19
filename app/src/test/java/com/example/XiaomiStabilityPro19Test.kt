package com.example

import com.example.data.cloud.FirestoreCloudBridge
import com.example.service.KidsGuardBackgroundService
import com.example.util.DeviceSecurityPermissionHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
