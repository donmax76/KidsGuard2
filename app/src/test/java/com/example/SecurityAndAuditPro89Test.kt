package com.example

import com.example.data.cloud.ChildPowerStats
import com.example.data.cloud.DirectP2pSocketEngine
import com.example.data.cloud.RealtimeCloudRelay
import com.example.location.LiveLocationTracker
import com.example.service.KidsGuardDnsFilterVpnService
import com.example.util.AppEnergyMeter
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for v3.3.35 Pro.89 (Build 229):
 * 1. GPS CHILD_PATCH accepts cross-phone clock skew up to 12 hours and recovers from future timestamps.
 * 2. Live GPS diagnostic status classifier reports exact root causes (Xiaomi battery, system GPS, bg permission, Wi-Fi-only).
 * 3. Real-time 1-minute process CPU% calculation.
 * 4. DNS VPN auto-pause when blocked domain/category lists are empty.
 * 5. ChildPowerStats ingests live GPS diagnostics and CPU% even when appEnergyPercent == -1.
 */
class SecurityAndAuditPro89Test {

  @Test
  fun gpsPatchAcceptsClockSkewAndRecoversFromCorruptTimestamp() {
    val now = 1_750_000_000_000L
    // Child phone clock is 2 hours behind Parent phone clock -> MUST be accepted (within 12h tolerance)
    val twoHoursBehind = now - 2L * 3600_000L
    assertTrue(
      "2-hour clock skew must NOT drop live GPS CHILD_PATCH",
      RealtimeCloudRelay.shouldAcceptIncomingGpsPatch(
        pktTs = twoHoursBehind,
        nowMs = now,
        lastAcceptedGpsTs = 0L
      )
    )

    // Subsequent newer fix from same child phone is accepted
    assertTrue(
      RealtimeCloudRelay.shouldAcceptIncomingGpsPatch(
        pktTs = twoHoursBehind + 30_000L,
        nowMs = now + 30_000L,
        lastAcceptedGpsTs = twoHoursBehind
      )
    )

    // Older duplicate packet (30s older than already accepted GPS fix) is rejected
    assertFalse(
      RealtimeCloudRelay.shouldAcceptIncomingGpsPatch(
        pktTs = twoHoursBehind - 30_000L,
        nowMs = now,
        lastAcceptedGpsTs = twoHoursBehind
      )
    )

    // Recovery if previous stored timestamp was corrupt (+10 min in the future) and new packet is fresh now
    assertTrue(
      RealtimeCloudRelay.shouldAcceptIncomingGpsPatch(
        pktTs = now,
        nowMs = now,
        lastAcceptedGpsTs = now + 10L * 60_000L
      )
    )
  }

  @Test
  fun gpsDiagnosticClassifierIdentifiesExactRootCauses() {
    val sysOff = LiveLocationTracker.classifyGpsDiagStatus(
      gpsEnabledByParent = true,
      hasFineOrCoarsePermission = true,
      hasBackgroundPermission = true,
      isSystemLocationEnabled = false,
      isBatteryUnrestricted = true,
      isNetworkAllowed = true,
      lastFixAgeSec = -1,
      provider = "",
      accuracyMeters = 0,
      lastAttemptTimedOut = false
    )
    assertEquals("SYSTEM_LOCATION_OFF", sysOff.code)

    val noBg = LiveLocationTracker.classifyGpsDiagStatus(
      gpsEnabledByParent = true,
      hasFineOrCoarsePermission = true,
      hasBackgroundPermission = false,
      isSystemLocationEnabled = true,
      isBatteryUnrestricted = true,
      isNetworkAllowed = true,
      lastFixAgeSec = -1,
      provider = "",
      accuracyMeters = 0,
      lastAttemptTimedOut = false
    )
    assertEquals("NO_BG_PERMISSION", noBg.code)

    val xiaomiRestricted = LiveLocationTracker.classifyGpsDiagStatus(
      gpsEnabledByParent = true,
      hasFineOrCoarsePermission = true,
      hasBackgroundPermission = true,
      isSystemLocationEnabled = true,
      isBatteryUnrestricted = false,
      isNetworkAllowed = true,
      lastFixAgeSec = 900,
      provider = "network",
      accuracyMeters = 45,
      lastAttemptTimedOut = true
    )
    assertEquals("BATTERY_RESTRICTED", xiaomiRestricted.code)

    val healthy = LiveLocationTracker.classifyGpsDiagStatus(
      gpsEnabledByParent = true,
      hasFineOrCoarsePermission = true,
      hasBackgroundPermission = true,
      isSystemLocationEnabled = true,
      isBatteryUnrestricted = true,
      isNetworkAllowed = true,
      lastFixAgeSec = 12,
      provider = "network",
      accuracyMeters = 24,
      lastAttemptTimedOut = false
    )
    assertEquals("OK", healthy.code)
    assertTrue(healthy.label.contains("GPS OK"))
    assertTrue(healthy.label.contains("Wi-Fi/Сеть"))
    assertTrue(healthy.label.contains("±24м"))
  }

  @Test
  fun cpuPercent1mCalculationIsAccurateAndBounded() {
    // 600ms CPU over 60_000ms wall = 1.0%
    assertEquals(1.0f, AppEnergyMeter.computeCpuPercent(600L, 60_000L), 0.01f)
    // 180ms CPU over 60_000ms wall = 0.3%
    assertEquals(0.3f, AppEnergyMeter.computeCpuPercent(180L, 60_000L), 0.01f)
    // Invalid zero/negative wall time returns 0%
    assertEquals(0f, AppEnergyMeter.computeCpuPercent(500L, 0L), 0.001f)
    // Multi-core spike is clamped to 100%
    assertEquals(100f, AppEnergyMeter.computeCpuPercent(180_000L, 60_000L), 0.01f)
  }

  @Test
  fun dnsVpnAutoPausesWhenNoBlockedRulesExist() {
    assertFalse(
      "DNS VPN must auto-pause when no domains/categories are blocked to save Xiaomi CPU",
      KidsGuardDnsFilterVpnService.shouldRunDnsVpn(
        filterEnabled = true,
        blockedDomainsCount = 0,
        blockedCategoriesCount = 0
      )
    )
    assertTrue(
      KidsGuardDnsFilterVpnService.shouldRunDnsVpn(
        filterEnabled = true,
        blockedDomainsCount = 1,
        blockedCategoriesCount = 0
      )
    )
    assertTrue(
      KidsGuardDnsFilterVpnService.shouldRunDnsVpn(
        filterEnabled = true,
        blockedDomainsCount = 0,
        blockedCategoriesCount = 1
      )
    )
    assertFalse(
      KidsGuardDnsFilterVpnService.shouldRunDnsVpn(
        filterEnabled = false,
        blockedDomainsCount = 5,
        blockedCategoriesCount = 2
      )
    )
  }

  @Test
  fun childPowerStatsIngestsLiveCpuAndGpsDiagnostics() {
    ChildPowerStats.applyParsedSnapshot(
      id = 77L,
      rawPercent = -1,
      cpuPercent1m = 0.6f,
      gpsStatusCode = "OK",
      gpsStatusLabel = "GPS OK • Wi-Fi/Сеть • ±22м • 8с назад",
      gpsProvider = "network",
      gpsAccuracyMeters = 22,
      gpsFixAgeSec = 8,
      networkType = "WIFI",
      dnsVpnActive = false
    )
    val snap = ChildPowerStats.snapshotFor(77L)
    assertNotNull(snap)
    assertEquals(0.6f, snap!!.cpuPercent1m, 0.01f)
    assertEquals("OK", snap.gpsStatusCode)
    assertEquals("WIFI", snap.networkType)
    assertFalse(snap.dnsVpnActive)
  }
}
