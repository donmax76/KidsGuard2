package com.example

import com.example.data.cloud.DirectP2pSocketEngine
import com.example.data.cloud.RealtimeCloudRelay
import com.example.data.model.ChildProfileEntity
import com.example.location.LiveLocationTracker
import com.example.util.AppEnergyMeter
import com.example.util.BootPrefs
import com.example.util.PrivilegedRightsController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Набор модульных тестов Pro.92:
 * 1) Строгий координатор ОДНОГО активного WAN-канала на телефоне ребёнка (0 параллельной гонки 3 WAN!).
 * 2) Мгновенное отсечение само-эха MQTT и родительских/ПК пакетов на стороне ребёнка ДО парсинга JSON.
 * 3) Адаптивный тикер присутствия (120с на ребёнке вместо 2с 43 200 пробуждений/сутки).
 * 4) GPS ВЫКЛ по умолчанию в ChildProfileEntity + одноразовая миграция Pro.92 + Только Wi-Fi.
 * 5) Устойчивый замер CPU без 5с пускового всплеска + живая разбивка активности по модулям.
 */
class SecurityAndAuditPro92Test {

  @Test
  fun singleWanCoordinator_allowsStrictlyOneActiveWanChannelOnChild() {
    // 1. Когда нет активных WAN и аренда свободна — первичный брокер получает разрешение
    assertTrue(
      DirectP2pSocketEngine.shouldAllowChildWanConnect(
        isChildRole = true,
        brokerPriority = 1,
        activeChildWanCount = 0,
        currentLeaseOwner = null,
        myLeaseId = "wss_0_WSS:443",
        vpsEnabledAndConnected = false
      )
    )

    // 2. Как только другой брокер взял аренду или уже подключён >= 1 WAN — остальные строго ждут!
    assertFalse(
      DirectP2pSocketEngine.shouldAllowChildWanConnect(
        isChildRole = true,
        brokerPriority = 2,
        activeChildWanCount = 0,
        currentLeaseOwner = "wss_0_WSS:443",
        myLeaseId = "tcp_0_broker.emqx.io",
        vpsEnabledAndConnected = false
      )
    )
    assertFalse(
      DirectP2pSocketEngine.shouldAllowChildWanConnect(
        isChildRole = true,
        brokerPriority = 3,
        activeChildWanCount = DirectP2pSocketEngine.MAX_CHILD_WAN_BROKER_FAMILIES,
        currentLeaseOwner = null,
        myLeaseId = "wss_1_EMQX:8084",
        vpsEnabledAndConnected = false
      )
    )

    // 3. Если VPS уже подключён, публичные брокеры (priority > 0) на ребёнке не подключаются
    assertFalse(
      DirectP2pSocketEngine.shouldAllowChildWanConnect(
        isChildRole = true,
        brokerPriority = 1,
        activeChildWanCount = 0,
        currentLeaseOwner = null,
        myLeaseId = "wss_0_WSS:443",
        vpsEnabledAndConnected = true
      )
    )

    // 4. В роли Родителя параллельные каналы для скорости остаются разрешены
    assertTrue(
      DirectP2pSocketEngine.shouldAllowChildWanConnect(
        isChildRole = false,
        brokerPriority = 3,
        activeChildWanCount = 2,
        currentLeaseOwner = "wss_0",
        myLeaseId = "wss_1",
        vpsEnabledAndConnected = false
      )
    )
  }

  @Test
  fun antiEchoFilter_dropsSelfOriginAndParentOnlyPacketsOnChildBeforeJsonParsing() {
    val myOrigin = "a1b2c3d4"

    // 1. Собственное эхо с тегом "_o" мгновенно отбрасывается
    assertTrue(
      DirectP2pSocketEngine.shouldDropIncomingPacketOnChild(
        isChildRole = true,
        rawJson = """{"type":"CHILD_STATE","childId":1,"_o":"a1b2c3d4"}""",
        topic = "${DirectP2pSocketEngine.TOPIC_STATE}/1",
        ownOriginId = myOrigin
      )
    )

    // 2. Тяжёлые пакеты телеметрии (APPS_LIST, LOC_HISTORY, CHILD_PONG, PC_STATE, SCREEN_FRAME) на ребёнке отбрасываются
    assertTrue(
      DirectP2pSocketEngine.shouldDropIncomingPacketOnChild(
        isChildRole = true,
        rawJson = """{"type":"APPS_LIST","childId":2,"apps":[]}""",
        topic = "${DirectP2pSocketEngine.TOPIC_DATA}/2",
        ownOriginId = myOrigin
      )
    )
    assertTrue(
      DirectP2pSocketEngine.shouldDropIncomingPacketOnChild(
        isChildRole = true,
        rawJson = """{"type":"PC_STATE","host":"WIN11"}""",
        topic = "${DirectP2pSocketEngine.TOPIC_ROOT}/pc_state/101-701",
        ownOriginId = myOrigin
      )
    )

    // 3. Входящие команды родителя (CMD, LOCK_STATE, CHAT, RULES_LIST, CHILD_PATCH) с другим "_o" ПРОХОДЯТ!
    assertFalse(
      DirectP2pSocketEngine.shouldDropIncomingPacketOnChild(
        isChildRole = true,
        rawJson = """{"type":"CMD","command":"BLOCK_APP","payload":"com.google.android.youtube","_o":"parent99"}""",
        topic = "${DirectP2pSocketEngine.TOPIC_CMD}/1",
        ownOriginId = myOrigin
      )
    )
    assertFalse(
      DirectP2pSocketEngine.shouldDropIncomingPacketOnChild(
        isChildRole = true,
        rawJson = """{"type":"LOCK_STATE","isDeviceLocked":true,"_o":"parent99"}""",
        topic = "${DirectP2pSocketEngine.TOPIC_LOCK}/1",
        ownOriginId = myOrigin
      )
    )
    assertFalse(
      DirectP2pSocketEngine.shouldDropIncomingPacketOnChild(
        isChildRole = true,
        rawJson = """{"type":"CHAT","sender":"PARENT","message":"Привет","_o":"parent99"}""",
        topic = "${DirectP2pSocketEngine.TOPIC_DATA}/chat_1",
        ownOriginId = myOrigin
      )
    )
  }

  @Test
  fun presenceTicker_stops2SecondCpuWakeupsOnChildRole() {
    // На телефоне ребёнка в покое тикер спит 120 с (вместо 2 с / 43 200 пробуждений в сутки!)
    assertEquals(
      120_000L,
      RealtimeCloudRelay.computePresenceTickerDelayMs(
        isChildRole = true,
        hasTrackedChildren = true,
        hasActiveTyping = false
      )
    )
    // На телефоне родителя при активном мониторинге — быстро (3 с), в пустом простое — 30 с
    assertEquals(
      3_000L,
      RealtimeCloudRelay.computePresenceTickerDelayMs(
        isChildRole = false,
        hasTrackedChildren = true,
        hasActiveTyping = false
      )
    )
    assertEquals(
      30_000L,
      RealtimeCloudRelay.computePresenceTickerDelayMs(
        isChildRole = false,
        hasTrackedChildren = false,
        hasActiveTyping = false
      )
    )
  }

  @Test
  fun gpsDefaultOffAndOneTimeMigration_enforcesZeroIdleGpsAndWifiOnly() {
    // 1. Новые профили ребёнка создаются с GPS ВЫКЛ и «Только Wi-Fi» (allowMobileData = false) по умолчанию
    val freshChild = ChildProfileEntity(name = "TestChild", age = 10, pairingCode = "122-394")
    assertFalse(freshChild.gpsTrackingEnabled)
    assertFalse(freshChild.allowMobileData)
    assertFalse(LiveLocationTracker.isGpsTrackingAllowed)
    assertFalse(BootPrefs.BootConfig().allowMobileData)

    // 2. Одноразовая миграция Pro.92 срабатывает строго 1 раз на телефоне ребёнка
    assertTrue(BootPrefs.shouldApplyOneTimeGpsReset(alreadyMigrated = false, isChildRole = true))
    assertFalse(BootPrefs.shouldApplyOneTimeGpsReset(alreadyMigrated = true, isChildRole = true))
    assertFalse(BootPrefs.shouldApplyOneTimeGpsReset(alreadyMigrated = false, isChildRole = false))
  }

  @Test
  fun sustainedCpuSamplerAndModuleProfiler_excludeColdStartSpikeAndCountPerModule() {
    val procStart = 100_000L

    // 1. В первые 5 секунд холодного старта (пусковой всплеск 26%+) замер не возвращается, а точка сдвигается
    val (coldSample, coldReset) = AppEnergyMeter.computeSustainedCpuSample(
      nowWallMs = procStart + 3_000L,
      nowCpuMs = 900L,
      procStartWallMs = procStart,
      windowStartWallMs = 0L,
      windowStartCpuMs = 0L
    )
    assertNull(coldSample)
    assertTrue(coldReset)

    // 2. Первый вызов после 5 секунд фиксирует базовую точку без старта
    val (anchorSample, anchorReset) = AppEnergyMeter.computeSustainedCpuSample(
      nowWallMs = procStart + 6_000L,
      nowCpuMs = 1_200L,
      procStartWallMs = procStart,
      windowStartWallMs = 0L,
      windowStartCpuMs = 0L
    )
    assertNull(anchorSample)
    assertTrue(anchorReset)

    // 3. Через 10 секунд спокойной фоновой работы (50 мс CPU за 10 000 мс = 0.5%) — точный чистый замер!
    val (idleSample, idleRotate) = AppEnergyMeter.computeSustainedCpuSample(
      nowWallMs = procStart + 16_000L,
      nowCpuMs = 1_250L,
      procStartWallMs = procStart,
      windowStartWallMs = procStart + 6_000L,
      windowStartCpuMs = 1_200L
    )
    assertNotNull(idleSample)
    assertEquals(0.5f, idleSample!!, 0.05f)
    assertFalse(idleRotate)

    // 4. Счётчики активности по модулям точно фиксируют события и форматируются в понятную строку
    AppEnergyMeter.resetModuleActivityForTest()
    val t0 = 500_000L
    AppEnergyMeter.recordModuleEvent(AppEnergyMeter.ModuleKind.NETWORK, t0)
    AppEnergyMeter.recordModuleEvent(AppEnergyMeter.ModuleKind.NETWORK, t0 + 1_000L)
    AppEnergyMeter.recordModuleEvent(AppEnergyMeter.ModuleKind.ACCESSIBILITY, t0 + 2_000L)
    AppEnergyMeter.recordModuleEvent(AppEnergyMeter.ModuleKind.BACKGROUND_TICK, t0 + 3_000L)
    val snap = AppEnergyMeter.readModuleActivitySnapshot(t0 + 15_000L)
    assertEquals(2, snap.networkPacketsPerMin)
    assertEquals(1, snap.a11yEventsPerMin)
    assertEquals(1, snap.bgTicksPerMin)
    assertEquals(0, snap.gpsFixesPerMin)
    assertEquals(0, snap.screenCapturesPerMin)

    val summary = PrivilegedRightsController.buildModuleBreakdownSummary(t0 + 15_000L)
    assertTrue(summary.contains("Сеть 2 пак"))
    assertTrue(summary.contains("A11y 1 соб"))
    assertTrue(summary.contains("Фон 1 тик"))
    assertTrue(summary.contains("GPS 0"))
    assertTrue(summary.contains("Экран 0"))
  }
}
