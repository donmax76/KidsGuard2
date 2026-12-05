package com.example

import com.example.data.cloud.DirectP2pSocketEngine
import com.example.service.KidsGuardAccessibilityService
import com.example.ui.ParentControlViewModel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Модульные тесты KidsGuard v3.3.35 Pro.93:
 * 1. Строгая изоляция MQTT-подписок телефона ребёнка по своему childId (0 wildcard «#»).
 * 2. Жёсткая проверка 6-значного pairingCode на входящих CMD / LOCK_STATE пакетах до парсинга JSON.
 * 3. Полное отсутствие фоновых снимков экрана при PING / PARENT_SESSION_START / QUERY_ACTIVE_APP.
 * 4. Дедупликация захвата экрана (анти-дубль между сервисами).
 * 5. Редкий heartbeat PING (60 с) и согласованный таймаут присутствия (>= 150 с).
 */
class SecurityAndAuditPro93Test {

  @Test
  fun childSubscriptionsContainZeroWildcardsAndTargetOwnIdOnly() {
    val topics = DirectP2pSocketEngine.buildChildSubscriptionTopics(boundChildId = 7L)
    assertTrue("Child subscriptions must not be empty", topics.isNotEmpty())
    assertTrue("Child must NEVER subscribe to wildcard '#' topics", topics.none { it.contains("#") })
    assertTrue("Child must NEVER subscribe to PC topics", topics.none { it.contains("/pc_") })
    assertTrue("Child must NEVER subscribe to screen topics", topics.none { it.contains("/screen") })
    assertTrue("Child must NEVER subscribe to telemetry pong/logs/power/loc/apps",
      topics.none {
        it.contains("pong_") || it.contains("logs_") || it.contains("power_") ||
          it.contains("loc_") || it.contains("apps_")
      }
    )
    assertTrue("Must subscribe to exact cmd/7", topics.contains("${DirectP2pSocketEngine.TOPIC_CMD}/7"))
    assertTrue("Must subscribe to exact lock/7", topics.contains("${DirectP2pSocketEngine.TOPIC_LOCK}/7"))
    assertTrue("Must subscribe to exact data/policy_7", topics.contains("${DirectP2pSocketEngine.TOPIC_DATA}/policy_7"))
    assertTrue("Must subscribe to exact data/chat_7", topics.contains("${DirectP2pSocketEngine.TOPIC_DATA}/chat_7"))
  }

  @Test
  fun childDropsForeignOrMissingPairingCodePacketsBeforeJsonParsing() {
    val myCode = "122-394"
    val foreignCmd = """{"type":"CMD","childId":1,"pairingCode":"838-597","command":"START_LIVE_STREAM"}"""
    val missingCodeCmd = """{"type":"CMD","childId":1,"command":"TAKE_SCREENSHOT"}"""
    val ownCodeCmdHyphen = """{"type":"CMD","childId":1,"pairingCode":"122-394","command":"PING"}"""
    val ownCodeCmdCompact = """{"type":"CMD","childId":1,"pairingCode":"122394","command":"TAKE_SCREENSHOT"}"""
    val pairLookup = """{"type":"PAIR_LOOKUP_REQ","requesterIp":"192.168.1.2"}"""
    val globalRules = """{"type":"RULES_LIST","rules":[]}"""

    assertTrue(
      "Foreign pairingCode packet MUST be dropped at 0ms",
      DirectP2pSocketEngine.shouldDropIncomingPacketOnChild(
        isChildRole = true,
        rawJson = foreignCmd,
        topic = "${DirectP2pSocketEngine.TOPIC_CMD}/1",
        ownOriginId = "own_proc",
        expectedPairingCode = myCode
      )
    )
    assertTrue(
      "Packet without pairingCode MUST be dropped on paired child",
      DirectP2pSocketEngine.shouldDropIncomingPacketOnChild(
        isChildRole = true,
        rawJson = missingCodeCmd,
        topic = "${DirectP2pSocketEngine.TOPIC_CMD}/1",
        ownOriginId = "own_proc",
        expectedPairingCode = myCode
      )
    )
    assertFalse(
      "Packet with exact matching pairingCode MUST be accepted",
      DirectP2pSocketEngine.shouldDropIncomingPacketOnChild(
        isChildRole = true,
        rawJson = ownCodeCmdHyphen,
        topic = "${DirectP2pSocketEngine.TOPIC_CMD}/1",
        ownOriginId = "own_proc",
        expectedPairingCode = myCode
      )
    )
    assertFalse(
      "Normalized matching pairingCode without hyphen MUST be accepted",
      DirectP2pSocketEngine.shouldDropIncomingPacketOnChild(
        isChildRole = true,
        rawJson = ownCodeCmdCompact,
        topic = "${DirectP2pSocketEngine.TOPIC_CMD}/1",
        ownOriginId = "own_proc",
        expectedPairingCode = myCode
      )
    )
    assertFalse(
      "PAIR_LOOKUP_REQ must remain allowed",
      DirectP2pSocketEngine.shouldDropIncomingPacketOnChild(
        isChildRole = true,
        rawJson = pairLookup,
        topic = "${DirectP2pSocketEngine.TOPIC_STATE}/pair_req",
        ownOriginId = "own_proc",
        expectedPairingCode = myCode
      )
    )
    assertFalse(
      "Global RULES_LIST without foreign pairingCode must remain allowed",
      DirectP2pSocketEngine.shouldDropIncomingPacketOnChild(
        isChildRole = true,
        rawJson = globalRules,
        topic = "${DirectP2pSocketEngine.TOPIC_DATA}/rules",
        ownOriginId = "own_proc",
        expectedPairingCode = myCode
      )
    )
  }

  @Test
  fun strictIncomingCommandPairingCheckBlocksForeignAndEmptyCodes() {
    assertFalse(
      DirectP2pSocketEngine.isIncomingCommandAllowedForChild(
        isChildRole = true,
        command = "START_LIVE_STREAM",
        incomingPairingCode = "838-597",
        expectedPairingCode = "122-394",
        incomingChildId = 1L,
        boundChildId = 1L
      )
    )
    assertFalse(
      DirectP2pSocketEngine.isIncomingCommandAllowedForChild(
        isChildRole = true,
        command = "LOCK_STATE",
        incomingPairingCode = "",
        expectedPairingCode = "122-394",
        incomingChildId = 1L,
        boundChildId = 1L
      )
    )
    assertTrue(
      DirectP2pSocketEngine.isIncomingCommandAllowedForChild(
        isChildRole = true,
        command = "TAKE_SCREENSHOT",
        incomingPairingCode = "122-394",
        expectedPairingCode = "122394",
        incomingChildId = 1L,
        boundChildId = 1L
      )
    )
  }

  @Test
  fun backgroundCommandsNeverTriggerScreenCaptureAndDuplicatesAreThrottled() {
    assertFalse(KidsGuardAccessibilityService.shouldTriggerCaptureOnCommand("PING"))
    assertFalse(KidsGuardAccessibilityService.shouldTriggerCaptureOnCommand("PARENT_SESSION_START"))
    assertFalse(KidsGuardAccessibilityService.shouldTriggerCaptureOnCommand("PARENT_ONLINE_HEARTBEAT"))
    assertFalse(KidsGuardAccessibilityService.shouldTriggerCaptureOnCommand("QUERY_ACTIVE_APP"))
    assertTrue(KidsGuardAccessibilityService.shouldTriggerCaptureOnCommand("TAKE_SCREENSHOT"))
    assertTrue(KidsGuardAccessibilityService.shouldTriggerCaptureOnCommand("START_LIVE_STREAM"))

    // Single-shot dedup: blocks duplicate call 400ms later, allows after 2500ms
    assertTrue(KidsGuardAccessibilityService.shouldAllowImmediateCapture(10_000L, 0L, isLiveStreaming = false))
    assertFalse(KidsGuardAccessibilityService.shouldAllowImmediateCapture(10_400L, 10_000L, isLiveStreaming = false))
    assertTrue(KidsGuardAccessibilityService.shouldAllowImmediateCapture(12_600L, 10_000L, isLiveStreaming = false))

    // Live loop dedup: blocks at 400ms, allows at 900ms
    assertFalse(KidsGuardAccessibilityService.shouldAllowImmediateCapture(10_400L, 10_000L, isLiveStreaming = true))
    assertTrue(KidsGuardAccessibilityService.shouldAllowImmediateCapture(10_900L, 10_000L, isLiveStreaming = true))
  }

  @Test
  fun parentHeartbeatIntervalIs60sAndPresenceTimeoutHasSafeMargin() {
    assertTrue(
      "Parent heartbeat PING must be >= 60s",
      ParentControlViewModel.PARENT_HEARTBEAT_PING_INTERVAL_MS >= 60_000L
    )
    assertTrue(
      "Parent presence timeout must exceed 2.5x PING interval so Online status never flaps",
      DirectP2pSocketEngine.PARENT_PRESENCE_TIMEOUT_MS >= ParentControlViewModel.PARENT_HEARTBEAT_PING_INTERVAL_MS * 2 + 30_000L
    )
  }
}
