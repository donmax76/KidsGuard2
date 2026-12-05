package com.example

import com.example.data.cloud.DirectP2pSocketEngine
import com.example.data.pc.PcBlockerClient
import com.example.data.pc.PcConnectionState
import com.example.data.pc.PcEntry
import com.example.data.pc.PcEntryLimit
import java.util.Calendar
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pro.96: Проверка надёжности удалённого управления ПК (совместимость v5.4–v5.8):
 * - строгая одноканальная маршрутизация команд в 1 топик (без двойного переключения /api/toggle);
 * - снятие ложной блокировки команд на старых версиях ПК без pc_id;
 * - нормализация времени ЧЧ:ММ и расчёт окон +1/+2/+3 ч (включая переход через полночь);
 * - немедленная отмена повторов и снятие optimistic lock после подтверждения в PC_STATE.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PcControlPro96Test {

  @Test
  fun resolveSinglePcCmdTopic_usesObservedRootOrVersionCompatibleDefault() {
    assertEquals(
      "${DirectP2pSocketEngine.TOPIC_ROOT}/pc_cmd/101-701",
      PcBlockerClient.resolveSinglePcCmdTopic(
        code = "101-701",
        observedTopicRoot = DirectP2pSocketEngine.TOPIC_ROOT,
        pcScriptVersion = "5.4"
      )
    )
    assertEquals(
      "${DirectP2pSocketEngine.TOPIC_ROOT_LEGACY_PC}/pc_cmd/101-701",
      PcBlockerClient.resolveSinglePcCmdTopic(
        code = "101-701",
        observedTopicRoot = DirectP2pSocketEngine.TOPIC_ROOT_LEGACY_PC,
        pcScriptVersion = "5.8"
      )
    )
    assertEquals(
      "${DirectP2pSocketEngine.TOPIC_ROOT_LEGACY_PC}/pc_cmd/555-777",
      PcBlockerClient.resolveSinglePcCmdTopic(
        code = "555-777",
        observedTopicRoot = "",
        pcScriptVersion = "5.4"
      )
    )
    assertEquals(
      "${DirectP2pSocketEngine.TOPIC_ROOT}/pc_cmd/555-777",
      PcBlockerClient.resolveSinglePcCmdTopic(
        code = "555-777",
        observedTopicRoot = "",
        pcScriptVersion = "5.8"
      )
    )
  }

  @Test
  fun shouldAllowMutatingPcCommand_allowsLegacyV54PcOnceOnlineOrSynced() {
    assertFalse(
      PcBlockerClient.shouldAllowMutatingPcCommand(
        configuredPcId = "",
        codeExplicitlySet = false,
        isOnline = false,
        lastSyncMs = 0L
      )
    )
    assertTrue(
      PcBlockerClient.shouldAllowMutatingPcCommand(
        configuredPcId = "",
        codeExplicitlySet = false,
        isOnline = true,
        lastSyncMs = 0L
      )
    )
    assertTrue(
      PcBlockerClient.shouldAllowMutatingPcCommand(
        configuredPcId = "",
        codeExplicitlySet = false,
        isOnline = false,
        lastSyncMs = 1_700_000_000_000L
      )
    )
  }

  @Test
  fun normalizePcTimeHm_formatsFlexibleInputsAndRejectsInvalidTimes() {
    assertEquals("", PcBlockerClient.normalizePcTimeHm(""))
    assertEquals("", PcBlockerClient.normalizePcTimeHm("   "))
    assertEquals("09:00", PcBlockerClient.normalizePcTimeHm("9:00"))
    assertEquals("09:05", PcBlockerClient.normalizePcTimeHm("9.5"))
    assertEquals("14:30", PcBlockerClient.normalizePcTimeHm("14 30"))
    assertEquals("23:59", PcBlockerClient.normalizePcTimeHm("23:59"))
    assertNull(PcBlockerClient.normalizePcTimeHm("24:00"))
    assertNull(PcBlockerClient.normalizePcTimeHm("12:60"))
    assertNull(PcBlockerClient.normalizePcTimeHm("14"))
    assertNull(PcBlockerClient.normalizePcTimeHm("abc"))
  }

  @Test
  fun computeQuickAllowWindow_handlesNormalAndMidnightRollover() {
    val afternoon = Calendar.getInstance().apply {
      set(Calendar.HOUR_OF_DAY, 15)
      set(Calendar.MINUTE, 10)
    }
    assertEquals("15:10" to "17:10", PcBlockerClient.computeQuickAllowWindow(2, afternoon))

    val lateNight = Calendar.getInstance().apply {
      set(Calendar.HOUR_OF_DAY, 22)
      set(Calendar.MINUTE, 45)
    }
    assertEquals("22:45" to "01:45", PcBlockerClient.computeQuickAllowWindow(3, lateNight))
  }

  @Test
  fun isMutationConfirmedByEntry_matchesToggleLimitAndDeleteAccurately() {
    val unlocked = PcEntry(
      name = "YouTube",
      enabled = false,
      blocked = false,
      limit = PcEntryLimit(daily = 60, total = 0, from = "14:00", to = "18:00", closeTab = true)
    )
    assertTrue(PcBlockerClient.isMutationConfirmedByEntry(false, null, false, unlocked))
    assertFalse(PcBlockerClient.isMutationConfirmedByEntry(true, null, false, unlocked))

    val expectedLim = PcEntryLimit(daily = 60, total = 0, from = "14:00", to = "18:00", closeTab = true)
    assertTrue(PcBlockerClient.isMutationConfirmedByEntry(null, expectedLim, false, unlocked))
    assertFalse(
      PcBlockerClient.isMutationConfirmedByEntry(
        null,
        expectedLim.copy(daily = 90),
        false,
        unlocked
      )
    )

    assertTrue(PcBlockerClient.isMutationConfirmedByEntry(null, null, true, null))
    assertFalse(PcBlockerClient.isMutationConfirmedByEntry(null, null, true, unlocked))
  }

  @Test
  fun parseStateJson_confirmsToggleAndClearsPendingWithoutReverting() {
    val initialEntry = PcEntry(name = "YouTube", enabled = true, blocked = true)
    val confirmedMsg = JSONObject().apply {
      put("pc_name", "ChildPC")
      put("script_version", "5.4")
      put("entries", JSONArray().apply {
        put(JSONObject().apply {
          put("name", "YouTube")
          put("enabled", false)
          put("blocked", false)
          put("limit", JSONObject().apply {
            put("daily", 0)
            put("total", 0)
            put("from", "")
            put("to", "")
            put("close_tab", true)
          })
        })
      })
    }

    PcBlockerClient.reconcilePendingMutationsWithEntries(listOf(initialEntry), authError = "reset")
    val parsed = PcBlockerClient.parseStateJson(
      msg = confirmedMsg,
      current = PcConnectionState(entries = listOf(initialEntry)),
      transport = "P2P",
      markContact = false
    )

    val yt = parsed.entries.first { it.name == "YouTube" }
    assertFalse("Confirmed PC_STATE must keep YouTube unblocked", yt.enabled)
    assertFalse("Confirmed PC_STATE must mark YouTube not blocked", yt.blocked)
    assertTrue("No stale pending entries should remain after confirmation", parsed.pendingEntryNames.isEmpty())
  }
}
