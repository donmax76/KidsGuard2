package com.example

import com.example.service.KidsGuardAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeGuardPro18Test {

  @Test
  fun volumeDialogAndNonShadeSystemUiEventsAreStrictlyIgnored() {
    // Standard Android, Xiaomi MIUI/HyperOS, Samsung OneUI volume dialogs & SeekBars
    assertTrue(
      KidsGuardAccessibilityService.isSystemUiVolumeOrNonShadeEvent(
        eventClassName = "com.android.systemui.volume.VolumeDialogImpl\$CustomDialog"
      )
    )
    assertTrue(
      KidsGuardAccessibilityService.isSystemUiVolumeOrNonShadeEvent(
        eventClassName = "com.android.systemui.miui.volume.MiuiVolumeDialogImpl"
      )
    )
    assertTrue(
      KidsGuardAccessibilityService.isSystemUiVolumeOrNonShadeEvent(
        eventClassName = "android.widget.SeekBar",
        eventTexts = listOf("Громкость мультимедиа 70%")
      )
    )
    assertTrue(
      KidsGuardAccessibilityService.isSystemUiVolumeOrNonShadeEvent(
        eventClassName = "android.app.Dialog",
        eventContentDesc = "Media volume"
      )
    )
    assertTrue(
      KidsGuardAccessibilityService.isSystemUiVolumeOrNonShadeEvent(
        eventClassName = "android.widget.FrameLayout",
        eventTexts = listOf("Регулировка громкости", "Звук звонка")
      )
    )
    assertTrue(
      KidsGuardAccessibilityService.isSystemUiVolumeOrNonShadeEvent(
        eventClassName = "com.android.systemui.statusbar.phone.NavigationBarView"
      )
    )

    // Genuine expanded notification shade must NOT be filtered out as a volume event
    assertFalse(
      KidsGuardAccessibilityService.isSystemUiVolumeOrNonShadeEvent(
        eventClassName = "android.widget.FrameLayout",
        eventTexts = listOf("Уведомления", "Telegram: привет, как дела?"),
        eventContentDesc = "Панель уведомлений"
      )
    )
  }

  @Test
  fun expandedNotificationShadeBoundsExcludeStatusBarAndVolumeSliders() {
    val screenW = 1080
    val screenH = 2400

    // Thin top status bar strip (height 96px) -> EXCLUDED
    assertFalse(
      KidsGuardAccessibilityService.isExpandedNotificationShadeWindowBounds(
        left = 0, top = 0, right = 1080, bottom = 96,
        screenWidth = screenW, screenHeight = screenH
      )
    )

    // Vertical floating MIUI/Android volume slider on the right edge (180x720) -> EXCLUDED
    assertFalse(
      KidsGuardAccessibilityService.isExpandedNotificationShadeWindowBounds(
        left = 880, top = 520, right = 1060, bottom = 1240,
        screenWidth = screenW, screenHeight = screenH
      )
    )

    // Horizontal top OneUI volume slider bar (960x260) -> EXCLUDED
    assertFalse(
      KidsGuardAccessibilityService.isExpandedNotificationShadeWindowBounds(
        left = 60, top = 120, right = 1020, bottom = 380,
        screenWidth = screenW, screenHeight = screenH
      )
    )

    // Bottom navigation bar (1080x130) -> EXCLUDED
    assertFalse(
      KidsGuardAccessibilityService.isExpandedNotificationShadeWindowBounds(
        left = 0, top = 2270, right = 1080, bottom = 2400,
        screenWidth = screenW, screenHeight = screenH
      )
    )

    // Real expanded notification shade (full width, 85% height) -> INCLUDED
    assertTrue(
      KidsGuardAccessibilityService.isExpandedNotificationShadeWindowBounds(
        left = 0, top = 0, right = 1080, bottom = 2040,
        screenWidth = screenW, screenHeight = screenH
      )
    )
  }

  @Test
  fun genuineExpandedShadeStillCatchesBlockedAppNotifications() {
    val hit = KidsGuardAccessibilityService.isBlockedAppMentionedInShadeSample(
      sampleLower = "уведомления whatsapp новое сообщение ответить",
      blockedLabelsToPkg = mapOf("whatsapp" to "com.whatsapp"),
      blockedPackages = setOf("com.whatsapp")
    )
    assertEquals("com.whatsapp", hit)
  }
}
