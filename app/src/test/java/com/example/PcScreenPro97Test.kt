package com.example

import com.example.data.cloud.DirectP2pSocketEngine
import com.example.data.pc.PcBlockerClient
import com.example.data.pc.PcConnectionState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PcScreenPro97Test {

  private fun buildMqttPublishPacket(topic: String, body: String): ByteArray {
    val topicBytes = topic.toByteArray(Charsets.UTF_8)
    val bodyBytes = body.toByteArray(Charsets.UTF_8)
    val payload = ByteArrayOutputStream().apply {
      write((topicBytes.size shr 8) and 0xFF)
      write(topicBytes.size and 0xFF)
      write(topicBytes)
      write(bodyBytes)
    }.toByteArray()
    val out = ByteArrayOutputStream()
    out.write(0x30) // PUBLISH QoS 0
    var rem = payload.size
    do {
      var b = rem % 128
      rem /= 128
      if (rem > 0) b = b or 0x80
      out.write(b)
    } while (rem > 0)
    out.write(payload)
    return out.toByteArray()
  }

  @Test
  fun mqttStreamAssemblerReassemblesLargeMultiFramePcScreenPacket() {
    val assembler = DirectP2pSocketEngine.MqttStreamAssembler()
    val fakeB64 = "A".repeat(48_000)
    val json = """{"type":"PC_SCREEN","pairing_code":"101-701","screen_b64":"$fakeB64"}"""
    val packet = buildMqttPublishPacket("kidsguard/eb6ecfcf/v34_p2p/pc_screen/101-701", json)

    // Split across 4 WebSocket binary frames (like EMQX:8084 / HiveMQ:8884 / Cloudflare)
    val c1 = packet.copyOfRange(0, 12_000)
    val c2 = packet.copyOfRange(12_000, 25_000)
    val c3 = packet.copyOfRange(25_000, 40_000)
    val c4 = packet.copyOfRange(40_000, packet.size)

    assertTrue(assembler.feed(c1).isEmpty())
    assertTrue(assembler.feed(c2).isEmpty())
    assertTrue(assembler.feed(c3).isEmpty())
    val completed = assembler.feed(c4)
    assertEquals(1, completed.size)
    val (header, payload) = completed[0]
    assertEquals(0x30, header)
    val topicLen = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
    val topic = String(payload, 2, topicLen, Charsets.UTF_8)
    val decoded = String(payload, 2 + topicLen, payload.size - 2 - topicLen, Charsets.UTF_8)
    assertEquals("kidsguard/eb6ecfcf/v34_p2p/pc_screen/101-701", topic)
    assertEquals(json, decoded)
  }

  @Test
  fun mqttStreamAssemblerHandlesBackToBackPacketsInSingleAndSplitChunks() {
    val assembler = DirectP2pSocketEngine.MqttStreamAssembler()
    val p1 = buildMqttPublishPacket("t/one", """{"ok":1}""")
    val p2 = buildMqttPublishPacket("t/two", """{"ok":2}""")
    val combined = p1 + p2
    val splitAt = p1.size + 5

    val firstBatch = assembler.feed(combined.copyOfRange(0, splitAt))
    assertEquals(1, firstBatch.size)
    val secondBatch = assembler.feed(combined.copyOfRange(splitAt, combined.size))
    assertEquals(1, secondBatch.size)
  }

  @Test
  fun pcPacketFreshnessToleratesClockSkewWhenPcOnlineAndRejectsStaleOffline() {
    val now = 1_765_000_000_000L
    // 55s clock skew between Windows and Android while PC is contacted live -> must ACCEPT
    assertTrue(
      PcBlockerClient.isPcPacketFresh(
        pktTsMs = now - 55_000L,
        nowMs = now,
        clockOffsetMs = -50_000L,
        pcRecentlyContacted = true
      )
    )
    // Stale 2-hour-old retained screenshot of a powered-off PC -> must REJECT
    assertFalse(
      PcBlockerClient.isPcPacketFresh(
        pktTsMs = now - 2 * 3_600_000L,
        nowMs = now,
        clockOffsetMs = 0L,
        pcRecentlyContacted = false
      )
    )
  }

  @Test
  fun staleLanAuthWithoutRecentFramesDoesNotSuppressP2pStream() {
    val now = 1_765_000_000_000L
    // Left home Wi-Fi: isLanAuth was still true and job active trying to connect, but 0 frames received
    assertFalse(
      PcBlockerClient.shouldSuppressP2pStreamForLan(
        isLanAuth = true,
        lanJobActive = true,
        lastLanFrameMs = 0L,
        nowMs = now
      )
    )
    // Actively receiving MJPEG frames on home Wi-Fi -> suppress P2P duplicate stream
    assertTrue(
      PcBlockerClient.shouldSuppressP2pStreamForLan(
        isLanAuth = true,
        lanJobActive = true,
        lastLanFrameMs = now - 1_500L,
        nowMs = now
      )
    )
  }

  @Test
  fun parseStateJsonFiltersSession0GhostWindowsAndKeepsRealUserWindows() {
    val msg = JSONObject().apply {
      put("pc_name", "HOME-PC")
      put("activity_date", "2026-12-07")
      put(
        "active_windows",
        JSONArray().apply {
          put(JSONObject().apply {
            put("user", "HOME-PC$")
            put("title", "")
            put("proc", "")
            put("ts", 1765000000.0)
          })
          put(JSONObject().apply {
            put("user", "SYSTEM")
            put("title", "")
            put("proc", "")
            put("ts", 1765000000.0)
          })
          put(JSONObject().apply {
            put("user", "Child")
            put("title", "YouTube - Google Chrome")
            put("proc", "chrome.exe")
            put("ts", 1765000001.0)
          })
        }
      )
    }

    val parsed = PcBlockerClient.parseStateJson(
      msg = msg,
      current = PcConnectionState(),
      transport = "P2P",
      markContact = true
    )
    assertEquals(1, parsed.activeWindows.size)
    assertEquals("Child", parsed.activeWindows[0].user)
    assertEquals("chrome.exe", parsed.activeWindows[0].proc)
    assertEquals("YouTube - Google Chrome", parsed.activeWindows[0].title)
  }
}
