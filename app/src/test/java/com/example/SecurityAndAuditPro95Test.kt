package com.example

import android.view.accessibility.AccessibilityEvent
import com.example.service.KidsGuardAccessibilityService
import com.example.util.BootPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pro.95 (Build 235) regression tests:
 * 1) 8-digit Parent PIN priority & protection against default "1234" overwrite
 * 2) Safe PIN keypad auto-submit (never prematurely rejects 8-digit PIN at digit 4)
 * 3) Zero-throttle ejection for blocked apps (no 550ms gap letting apps flash for 1-2s)
 * 4) Real-time remote closure across all 5 foreground sources (even when keyboard/SystemUI is focused)
 * 5) Deep launcher/folder/Recents icon label extraction for 0ms pre-launch interception
 */
class SecurityAndAuditPro95Test {

  @Test
  fun resolveAuthoritativePin_prefersCustom8DigitPinOverDefault1234() {
    assertEquals(
      "87654321",
      BootPrefs.resolveAuthoritativePin(
        roomMasterPin = "1234",
        roomUninstallPin = "1234",
        bootPrefsPin = "87654321"
      )
    )
    assertEquals(
      "87654321",
      BootPrefs.resolveAuthoritativePin(
        roomMasterPin = "87654321",
        roomUninstallPin = "1234",
        bootPrefsPin = "1234"
      )
    )
    assertEquals(
      "1234",
      BootPrefs.resolveAuthoritativePin(
        roomMasterPin = "1234",
        roomUninstallPin = "1234",
        bootPrefsPin = "1234"
      )
    )
    assertEquals(
      "1234",
      BootPrefs.resolveAuthoritativePin(null, null, null)
    )
  }

  @Test
  fun resolvePinForSave_neverOverwritesCustomPinWithDefaultUnlessExplicit() {
    assertEquals(
      "87654321",
      BootPrefs.resolvePinForSave(
        existingPin = "87654321",
        incomingPin = "1234",
        explicitUserChange = false
      )
    )
    assertEquals(
      "1234",
      BootPrefs.resolvePinForSave(
        existingPin = "87654321",
        incomingPin = "1234",
        explicitUserChange = true
      )
    )
    assertEquals(
      "55667788",
      BootPrefs.resolvePinForSave(
        existingPin = "1234",
        incomingPin = "55667788",
        explicitUserChange = false
      )
    )
  }

  @Test
  fun shouldAutoSubmitPinDigit_neverCutsOff8DigitPinAtDigit4() {
    // Even if BootPrefs had stale "1234", typing first 4 digits of "87654321" must NOT auto-submit!
    assertFalse(BootPrefs.shouldAutoSubmitPinDigit("8765", "1234"))
    assertFalse(BootPrefs.shouldAutoSubmitPinDigit("8765", "87654321"))
    assertFalse(BootPrefs.shouldAutoSubmitPinDigit("8765432", "87654321"))
    // Exact 8-digit match auto-submits immediately
    assertTrue(BootPrefs.shouldAutoSubmitPinDigit("87654321", "87654321"))
    // Exact 4-digit default match works when actual PIN is "1234"
    assertTrue(BootPrefs.shouldAutoSubmitPinDigit("1234", "1234"))
    // Short inputs (< 4 digits) never auto-submit
    assertFalse(BootPrefs.shouldAutoSubmitPinDigit("123", "1234"))
  }

  @Test
  fun shouldBypassEjectThrottleForBlockedApp_allowsSecondStageEjectionWithin100ms() {
    // At t=0ms TYPE_VIEW_CLICKED ran eject; at t=120ms Activity starts — MUST NOT be skipped!
    assertTrue(
      KidsGuardAccessibilityService.shouldBypassEjectThrottleForBlockedApp(
        blockedPkgLower = "com.google.android.youtube",
        nowMs = 1_120L,
        lastEjectMs = 1_000L,
        needAggressiveExit = false
      )
    )
    // Same-burst duplicate (<60ms) is still deduplicated
    assertFalse(
      KidsGuardAccessibilityService.shouldBypassEjectThrottleForBlockedApp(
        blockedPkgLower = "com.google.android.youtube",
        nowMs = 1_030L,
        lastEjectMs = 1_000L,
        needAggressiveExit = false
      )
    )
  }

  @Test
  fun shouldEjectCurrentlyOpenAppOnRemoteBlock_catchesOpenAppEvenBehindKeyboardOrSystemUi() {
    // Child is in YouTube, keyboard or SystemUI volume slider briefly took foreground
    assertTrue(
      KidsGuardAccessibilityService.shouldEjectCurrentlyOpenAppOnRemoteBlock(
        blockedPkgLower = "com.google.android.youtube",
        currentForegroundPkg = "com.android.systemui",
        lastRealUserPkg = "com.google.android.youtube",
        rootWindowPkg = null,
        usageStatsTopPkg = null
      )
    )
    // Detected via UsageStats fallback
    assertTrue(
      KidsGuardAccessibilityService.shouldEjectCurrentlyOpenAppOnRemoteBlock(
        blockedPkgLower = "com.zhiliaoapp.musically",
        currentForegroundPkg = "com.miui.home",
        lastRealUserPkg = null,
        rootWindowPkg = null,
        usageStatsTopPkg = "com.zhiliaoapp.musically"
      )
    )
    // Detected via multi-window / PiP visible windows
    assertTrue(
      KidsGuardAccessibilityService.shouldEjectCurrentlyOpenAppOnRemoteBlock(
        blockedPkgLower = "com.instagram.android",
        currentForegroundPkg = "com.android.chrome",
        lastRealUserPkg = "com.android.chrome",
        rootWindowPkg = "com.android.chrome",
        usageStatsTopPkg = "com.android.chrome",
        visibleWindowPkgs = listOf("com.android.chrome", "com.instagram.android")
      )
    )
    // Unrelated app is NOT falsely ejected
    assertFalse(
      KidsGuardAccessibilityService.shouldEjectCurrentlyOpenAppOnRemoteBlock(
        blockedPkgLower = "com.zhiliaoapp.musically",
        currentForegroundPkg = "com.android.chrome",
        lastRealUserPkg = "com.android.chrome",
        rootWindowPkg = "com.android.chrome",
        usageStatsTopPkg = "com.android.chrome"
      )
    )
  }

  @Test
  fun launcherClickCandidatesAndDynamicConfig_supportFoldersAndSystemUiRecents() {
    val candidates = KidsGuardAccessibilityService.extractClickedLauncherLabelCandidates(
      eventTexts = listOf("   "),
      eventContentDesc = null,
      nodeTexts = listOf("YouTube", "YouTube, 3 уведомления")
    )
    assertEquals(listOf("YouTube", "YouTube, 3 уведомления"), candidates)

    val matched = KidsGuardAccessibilityService.matchClickedLauncherLabelToBlockedPackage(
      clickedLabelRaw = candidates.first(),
      blockedLabelsToPkg = mapOf("youtube" to "com.google.android.youtube"),
      blockedPackages = setOf("com.google.android.youtube")
    )
    assertEquals("com.google.android.youtube", matched)

    val (sysUiEvents, sysUiTimeout) = KidsGuardAccessibilityService.computeDynamicAccessibilityConfig(
      pkgLower = "com.android.systemui",
      isBrowserApp = false,
      hasBlockedWebRules = false
    )
    assertTrue((sysUiEvents and AccessibilityEvent.TYPE_VIEW_CLICKED) != 0)
    assertEquals(0L, sysUiTimeout)
  }
}
