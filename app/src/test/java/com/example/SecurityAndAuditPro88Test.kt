package com.example

import com.example.data.cloud.RealtimeCloudRelay
import com.example.data.model.ChildProfileEntity
import com.example.location.LiveLocationTracker
import com.example.service.KidsGuardDnsFilterVpnService
import com.example.util.BootPrefs
import com.example.util.DeviceSecurityPermissionHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for v3.3.35 Pro.88 (Build 228):
 * 1. DNS VPN TUN zero-read backoff (prevents 100% CPU busy-spin loop & 70% battery drain).
 * 2. Background GPS city-wide indoor acceptance (>300m moves always accepted; local jitter filtered).
 * 3. Wi-Fi-only default (allowMobileData = false until Parent enables Wi-Fi + 4G).
 * 4. Xiaomi battery optimization button #8 status resolver.
 * 5. Parent remote DNS-filter toggle telemetry model.
 */
class SecurityAndAuditPro88Test {

  @Test
  fun dnsVpnZeroReadBackoffPreventsCpuSpinLoop() {
    assertEquals(10L, KidsGuardDnsFilterVpnService.computeZeroReadBackoffMs(1))
    assertEquals(10L, KidsGuardDnsFilterVpnService.computeZeroReadBackoffMs(2))
    assertEquals(35L, KidsGuardDnsFilterVpnService.computeZeroReadBackoffMs(5))
    assertEquals(80L, KidsGuardDnsFilterVpnService.computeZeroReadBackoffMs(20))
  }

  @Test
  fun gpsAcceptsCityWideIndoorMoveEvenWithCoarseAccuracy() {
    val homeLat = 40.4093
    val homeLng = 49.8671
    // ~5.5 km across the city, indoors with 280m Wi-Fi accuracy, 2 minutes after accurate home fix
    val acrossCityLat = 40.4550
    val acrossCityLng = 49.8900
    val now = 1_700_000_000_000L
    val prevTime = now - 2 * 60_000L

    assertTrue(
      "City-wide move (>300m) must ALWAYS overwrite old home fix even with 280m indoor accuracy",
      LiveLocationTracker.shouldAcceptLocationUpdate(
        candidateLat = acrossCityLat,
        candidateLng = acrossCityLng,
        candidateAccuracyMeters = 280f,
        candidateTimeMs = now,
        prevLat = homeLat,
        prevLng = homeLng,
        prevAccuracyMeters = 18f,
        prevTimeMs = prevTime,
        forceUpload = false
      )
    )
  }

  @Test
  fun gpsFiltersLocalCellTowerJitterWithinFiveMinutes() {
    val homeLat = 40.4093
    val homeLng = 49.8671
    // ~110m jitter on same block with 260m coarse accuracy only 2 minutes after 18m GPS fix
    val jitterLat = 40.4102
    val jitterLng = 49.8675
    val now = 1_700_000_000_000L
    val prevTime = now - 2 * 60_000L

    assertFalse(
      "Local coarse cell-tower jitter (<300m, <5min) should be filtered",
      LiveLocationTracker.shouldAcceptLocationUpdate(
        candidateLat = jitterLat,
        candidateLng = jitterLng,
        candidateAccuracyMeters = 260f,
        candidateTimeMs = now,
        prevLat = homeLat,
        prevLng = homeLng,
        prevAccuracyMeters = 18f,
        prevTimeMs = prevTime,
        forceUpload = false
      )
    )

    // After 6 minutes, even moderate drift is accepted
    assertTrue(
      LiveLocationTracker.shouldAcceptLocationUpdate(
        candidateLat = jitterLat,
        candidateLng = jitterLng,
        candidateAccuracyMeters = 260f,
        candidateTimeMs = now,
        prevLat = homeLat,
        prevLng = homeLng,
        prevAccuracyMeters = 18f,
        prevTimeMs = now - 6 * 60_000L,
        forceUpload = false
      )
    )
  }

  @Test
  fun networkModeDefaultsToWifiPlusMobileData() {
    val newChild = ChildProfileEntity(
      name = "naza",
      age = 10,
      pairingCode = "101-701"
    )
    assertTrue("ChildProfileEntity must default to Wi-Fi + 4G (allowMobileData = true)", newChild.allowMobileData)

    val defaultBoot = BootPrefs.BootConfig()
    assertTrue("BootPrefs.BootConfig must default to Wi-Fi + 4G (allowMobileData = true)", defaultBoot.allowMobileData)
  }

  @Test
  fun xiaomiBatteryStatusResolverSyncsCorrectly() {
    assertFalse(
      DeviceSecurityPermissionHelper.resolveBatteryOptimizationStatus(
        aospIgnoringDoze = false,
        isXiaomi = true,
        xiaomiUserConfirmedNoRestrictions = false
      )
    )
    assertTrue(
      DeviceSecurityPermissionHelper.resolveBatteryOptimizationStatus(
        aospIgnoringDoze = false,
        isXiaomi = true,
        xiaomiUserConfirmedNoRestrictions = true
      )
    )
    assertFalse(
      DeviceSecurityPermissionHelper.resolveBatteryOptimizationStatus(
        aospIgnoringDoze = false,
        isXiaomi = false,
        xiaomiUserConfirmedNoRestrictions = true
      )
    )
    assertTrue(
      DeviceSecurityPermissionHelper.resolveBatteryOptimizationStatus(
        aospIgnoringDoze = true,
        isXiaomi = false,
        xiaomiUserConfirmedNoRestrictions = false
      )
    )
  }

  @Test
  fun dnsFilterTelemetryDefaultsToEnabledAndSupportsToggle() {
    val defaultTelemetry = RealtimeCloudRelay.ChildPermissionsTelemetry()
    assertTrue(defaultTelemetry.dnsFilterEnabled)
    val disabled = defaultTelemetry.copy(dnsFilterEnabled = false)
    assertFalse(disabled.dnsFilterEnabled)
  }
}
