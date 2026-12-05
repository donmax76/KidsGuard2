package com.example

import com.example.service.KidsGuardAccessibilityService
import com.example.util.DeviceSecurityPermissionHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SecurityAndAuditPro87Test {

  @Before
  fun setUp() {
    KidsGuardAccessibilityService.resetSettingsGuardPassForTest()
    DeviceSecurityPermissionHelper.isSettingUpPermissions = false
  }

  @Test
  fun settingsGuardPinUnlockGrantsPassWithoutLoop() {
    assertFalse(KidsGuardAccessibilityService.isSettingsGuardPassActive())
    assertFalse(KidsGuardAccessibilityService.shouldBypassSettingsGuard(isSettingUpPermissions = false))

    // Entering parent PIN on __settings_guard__ must activate the 5-minute settings guard pass
    KidsGuardAccessibilityService.grantTemporaryPinUnlock(
      KidsGuardAccessibilityService.SETTINGS_GUARD_PACKAGE_TOKEN
    )

    assertTrue(KidsGuardAccessibilityService.isSettingsGuardPassActive())
    assertTrue(KidsGuardAccessibilityService.shouldBypassSettingsGuard(isSettingUpPermissions = false))
  }

  @Test
  fun permissionSetupWizardBypassesSettingsGuardForBatterySetup() {
    assertFalse(KidsGuardAccessibilityService.shouldBypassSettingsGuard(isSettingUpPermissions = false))

    // Tapping battery / power-saving button inside KidsGuard prepares settings setup + grants 3-min pass
    DeviceSecurityPermissionHelper.prepareSystemSettingsSetup(durationMs = 3L * 60_000L)

    assertTrue(DeviceSecurityPermissionHelper.isSettingUpPermissions)
    assertTrue(KidsGuardAccessibilityService.isSettingsGuardPassActive())
    assertTrue(KidsGuardAccessibilityService.shouldBypassSettingsGuard(isSettingUpPermissions = true))

    // Even if dialog closes and clears isSettingUpPermissions, the 3-minute pass keeps the battery screen open!
    DeviceSecurityPermissionHelper.isSettingUpPermissions = false
    assertTrue(KidsGuardAccessibilityService.shouldBypassSettingsGuard(isSettingUpPermissions = false))
  }

  @Test
  fun notificationShadeDetectorCatchesBlockedAppsAndRespectsPinUnlock() {
    val blockedPkgs = setOf("com.zhiliaoapp.musically", "org.telegram.messenger")
    val labels = mapOf(
      "tiktok" to "com.zhiliaoapp.musically",
      "telegram" to "org.telegram.messenger"
    )

    // Russian/English message preview & inline reply in notification shade
    val hitTikTok = KidsGuardAccessibilityService.isBlockedAppMentionedInShadeSample(
      sampleLower = "уведомление tiktok новое видео и сообщение ответить",
      blockedLabelsToPkg = labels,
      blockedPackages = blockedPkgs
    )
    assertEquals("com.zhiliaoapp.musically", hitTikTok)

    val hitTelegramRu = KidsGuardAccessibilityService.isBlockedAppMentionedInShadeSample(
      sampleLower = "телеграм: привет, как дела? ответить прочитать",
      blockedLabelsToPkg = labels,
      blockedPackages = blockedPkgs
    )
    assertEquals("org.telegram.messenger", hitTelegramRu)

    // Temporarily PIN-unlocked app must NOT collapse the shade
    val unlockedHit = KidsGuardAccessibilityService.isBlockedAppMentionedInShadeSample(
      sampleLower = "telegram: message from mom",
      blockedLabelsToPkg = labels,
      blockedPackages = blockedPkgs,
      temporarilyUnlocked = setOf("org.telegram.messenger")
    )
    assertNull(unlockedHit)

    // Allowed non-blocked app notification must NOT collapse the shade
    val allowedHit = KidsGuardAccessibilityService.isBlockedAppMentionedInShadeSample(
      sampleLower = "яндекс погода +18 солнечно",
      blockedLabelsToPkg = labels,
      blockedPackages = blockedPkgs
    )
    assertNull(allowedHit)
  }
}
