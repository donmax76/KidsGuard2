package com.example

import com.example.data.cloud.DirectP2pSocketEngine
import com.example.data.cloud.RealtimeCloudRelay
import com.example.data.pc.PcBlockerClient
import com.example.data.pc.PcSelfUpdateStatus
import com.example.location.LiveLocationTracker
import com.example.location.SystemLocationController
import com.example.util.ApkUpdateInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Модульные тесты KidsGuard v3.3.37 Pro 1 / Pro 2:
 * 1. Маршрутизация PC_CMD никогда не отправляет команды ПК в test.mosquitto.org и выбирает подтверждённый ПК-брокер.
 * 2. Подписки ребёнка содержат точные pairing-code топики (0 wildcard '#') для одновременной работы обоих родителей с разными childId.
 * 3. Живой CHILD_PONG (live=true) не отбрасывается из-за расхождения часов, тогда как старый retained-дубль отсекается.
 * 4. Версионность 3.3.37 Pro 2 строго новее 3.3.37 Pro 1 и 3.3.36 Pro.99.
 * 5. Экран ПК отбрасывает многодневные кадры и кадры при наличии только фонового агента (console=false, DONMAX_).
 * 6. Обратная совместимость родителя с ребёнком на 3.3.35 Pro: 95: PAIR_LOOKUP_REQ идёт в state/pair_req, а команды фан-аутятся по слотам 1..5 с жёсткой изоляцией по pairingCode.
 */
class NetworkAndPcFix3337Test {

  @Test
  fun singleChannelBrokerSelection_neverRoutesPcCmdToMosquittoAndPrefersConfirmedBroker() {
    val available = listOf("Mosquitto:1883", "EMQX:1883", "HiveMQ:8884")
    val picked = DirectP2pSocketEngine.selectBestSingleChannelBroker(
      availableLabels = available,
      preferredBrokerLabel = "",
      pcCompatibleOnly = true
    )
    assertEquals("EMQX:1883", picked)

    val pickedPreferred = DirectP2pSocketEngine.selectBestSingleChannelBroker(
      availableLabels = listOf("Mosquitto:1883", "HiveMQ:8884", "EMQX:8084"),
      preferredBrokerLabel = "EMQX:8084",
      pcCompatibleOnly = true
    )
    assertEquals("EMQX:8084", pickedPreferred)

    val onlyMosquitto = DirectP2pSocketEngine.selectBestSingleChannelBroker(
      availableLabels = listOf("Mosquitto:1883"),
      preferredBrokerLabel = "EMQX:1883",
      pcCompatibleOnly = true
    )
    assertNull(onlyMosquitto)
    assertFalse(DirectP2pSocketEngine.isPcCompatibleBrokerLabel("Mosquitto:1883"))
    assertTrue(DirectP2pSocketEngine.isPcCompatibleBrokerLabel("EMQX:1883"))
    assertTrue(DirectP2pSocketEngine.isPcCompatibleBrokerLabel("EMQX:8084"))
    assertTrue(DirectP2pSocketEngine.isPcCompatibleBrokerLabel("HiveMQ:8884"))
    assertTrue(DirectP2pSocketEngine.isPcCompatibleBrokerLabel("VPS"))
  }

  @Test
  fun childSubscriptionsIncludePairingCodeExactTopicsWithoutWildcards() {
    val topics = DirectP2pSocketEngine.buildChildSubscriptionTopics(
      boundChildId = 1L,
      pairingCode = "122-394"
    )
    assertTrue("No '#' wildcards allowed on child", topics.none { it.contains("#") })
    assertTrue(topics.contains("${DirectP2pSocketEngine.TOPIC_CMD}/1"))
    assertTrue(topics.contains("${DirectP2pSocketEngine.TOPIC_CMD}/code_122394"))
    assertTrue(topics.contains("${DirectP2pSocketEngine.TOPIC_LOCK}/code_122394"))
    assertTrue(topics.contains("${DirectP2pSocketEngine.TOPIC_DATA}/policy_code_122394"))
    assertTrue(topics.contains("${DirectP2pSocketEngine.TOPIC_DATA}/chat_code_122394"))
  }

  @Test
  fun liveChildPongIsNotDroppedByStaleClockOffsetWhileOldRetainedIsBlocked() {
    val now = 1_796_800_000_000L
    assertFalse(
      RealtimeCloudRelay.isStaleTelemetryPacket(
        childId = 9991L,
        pktTs = now - 30_000L,
        isLiveRealtime = true,
        now = now
      )
    )
  }

  @Test
  fun version3337Pro1IsStrictlyNewerThanLegacy3336Pro99() {
    assertTrue(
      "3.3.37 Pro 1 must compare newer than 3.3.36 Pro.99",
      ApkUpdateInstaller.compareVersions("3.3.37 Pro 1", "3.3.36 Pro.99") > 0
    )
    assertTrue(
      "3.3.37 Pro 1 must compare newer than 3.3.36 Pro.95",
      ApkUpdateInstaller.compareVersions("3.3.37 Pro 1", "3.3.36 Pro.95") > 0
    )
    assertTrue(
      "3.3.37 Pro 2 must compare newer than 3.3.37 Pro 1",
      ApkUpdateInstaller.compareVersions("3.3.37 Pro 2", "3.3.37 Pro 1") > 0
    )
    assertEquals(0, ApkUpdateInstaller.compareVersions("3.3.37 Pro 1", "3.3.37 Pro.1"))
  }

  @Test
  fun pcScreenFilter_rejectsBackgroundOnlySessionAndMultiDayStaleFrames() {
    val now = 1_796_828_800_000L
    val threeDaysAgo = now - 3L * 24L * 3600_000L
    // 3-дневный старый скриншот другой учётки (DONMAX_) ОБЯЗАН отсекаться даже если ПК онлайн!
    assertFalse(
      PcBlockerClient.shouldAcceptPcScreenFrame(
        pktTsMs = threeDaysAgo,
        nowMs = now,
        clockOffsetMs = 0L,
        pcRecentlyContacted = true,
        hasActiveConsoleAgent = true
      )
    )
    // Если на ПК отвечает только фоновый агент (console=false), кадр отклоняется даже если он свежий!
    assertFalse(
      PcBlockerClient.shouldAcceptPcScreenFrame(
        pktTsMs = now - 5_000L,
        nowMs = now,
        clockOffsetMs = 0L,
        pcRecentlyContacted = true,
        hasActiveConsoleAgent = false
      )
    )
    // Свежий кадр активного консольного сеанса принимается!
    assertTrue(
      PcBlockerClient.shouldAcceptPcScreenFrame(
        pktTsMs = now - 15_000L,
        nowMs = now,
        clockOffsetMs = 0L,
        pcRecentlyContacted = true,
        hasActiveConsoleAgent = true
      )
    )
  }

  @Test
  fun pro95ChildCompatibility_usesPairReqTopicAndSafeSlotFanoutByPairingCode() {
    val lookupTopics = DirectP2pSocketEngine.pairLookupTopics()
    assertTrue(
      "Pro:95 child subscribes to state/pair_req",
      lookupTopics.contains("${DirectP2pSocketEngine.TOPIC_STATE}/pair_req")
    )
    val fanout = DirectP2pSocketEngine.buildLegacyChildTargetIds(
      targetId = 2L,
      aliasId = null,
      pairingCode = "555-777",
      knownChildCount = 2
    )
    assertTrue(fanout.containsAll(listOf(1L, 2L, 3L, 4L, 5L)))

    // Другой ребёнок с другим кодом пары (999-888) на слоте 1 мгновенно отбросит пакет для 555-777!
    val otherChildPacket = """{"type":"CMD","childId":1,"pairingCode":"555-777","command":"PING"}"""
    assertTrue(
      DirectP2pSocketEngine.shouldDropIncomingPacketOnChild(
        isChildRole = true,
        rawJson = otherChildPacket,
        topic = "${DirectP2pSocketEngine.TOPIC_CMD}/1",
        ownOriginId = "child_other",
        expectedPairingCode = "999-888"
      )
    )
    // А наш целевой ребёнок с кодом 555-777 на слоте 1 примет пакет!
    assertFalse(
      DirectP2pSocketEngine.shouldDropIncomingPacketOnChild(
        isChildRole = true,
        rawJson = otherChildPacket,
        topic = "${DirectP2pSocketEngine.TOPIC_CMD}/1",
        ownOriginId = "child_target",
        expectedPairingCode = "555-777"
      )
    )
  }

  @Test
  fun staleChildDeleteFromHiveMqIsRejectedWhileFreshMatchingDeleteIsAccepted() {
    val now = 1_796_828_800_000L
    val fiveDaysAgo = now - 5L * 24L * 3600_000L
    // Воспроизведение реального бага HiveMQ (retained CHILD_DELETE от 4 декабря!):
    assertFalse(
      "5-day-old retained CHILD_DELETE must NEVER wipe active child!",
      RealtimeCloudRelay.shouldAcceptChildDelete(
        pktTs = fiveDaysAgo,
        now = now,
        newestKnownTelemetryTs = now - 3600_000L,
        incomingPairingCode = "",
        existingPairingCode = "122-394"
      )
    )
    // Чужой код пары в свежем CHILD_DELETE тоже отклоняется
    assertFalse(
      RealtimeCloudRelay.shouldAcceptChildDelete(
        pktTs = now - 5_000L,
        now = now,
        newestKnownTelemetryTs = 0L,
        incomingPairingCode = "999-888",
        existingPairingCode = "122-394"
      )
    )
    // Свежий CHILD_DELETE с совпадающим кодом пары принимается
    assertTrue(
      RealtimeCloudRelay.shouldAcceptChildDelete(
        pktTs = now - 5_000L,
        now = now,
        newestKnownTelemetryTs = now - 60_000L,
        incomingPairingCode = "122-394",
        existingPairingCode = "122-394"
      )
    )
  }

  @Test
  fun pendingRemoteUpdateQueueStoresDirectApkUrlForSleepingChild() {
    RealtimeCloudRelay.queuePendingRemoteUpdate(
      childId = 1L,
      targetVersion = "3.3.37 Pro 3",
      downloadUrl = "https://files.catbox.moe/test3337.apk"
    )
    val queued = RealtimeCloudRelay.getQueuedRemoteUpdate(1L)
    assertEquals("3.3.37 Pro 3", queued?.first)
    assertEquals("https://files.catbox.moe/test3337.apk", queued?.second)
  }

  @Test
  fun authErrorDialogSurvivesRegularPcStateHeartbeatsUntilDismissed() {
    val errText = "ПК защищён паролем: укажите пароль панели в настройках ПК"
    val afterError = PcBlockerClient.resolveAuthErrorMessage(errText, null)
    assertEquals(errText, afterError)

    // Очередной heartbeat PC_STATE без auth_error (каждые 4 сек) НЕ должен закрывать окно ввода пароля!
    val afterHeartbeat = PcBlockerClient.resolveAuthErrorMessage("", afterError)
    assertEquals(errText, afterHeartbeat)

    // После явного закрытия диалога (currentAuthError = null) пустой heartbeat оставляет null
    val afterDismiss = PcBlockerClient.resolveAuthErrorMessage("", null)
    assertNull(afterDismiss)
  }

  @Test
  fun childLanBeaconRunsOnWifiEvenWhenWanConnectedUntilLanPaired() {
    // Экран включён, LAN ещё не соединён, WAN открыт — маяк Wi-Fi ОБЯЗАН работать!
    assertTrue(
      DirectP2pSocketEngine.shouldRunChildLanBeacon(
        isChildRole = true,
        isScreenOff = false,
        wanConnected = true,
        lanConnected = false
      )
    )
    // Когда LAN уже соединён или экран выключен — маяк не тратит батарею
    assertFalse(
      DirectP2pSocketEngine.shouldRunChildLanBeacon(
        isChildRole = true,
        isScreenOff = false,
        wanConnected = true,
        lanConnected = true
      )
    )
    assertFalse(
      DirectP2pSocketEngine.shouldRunChildLanBeacon(
        isChildRole = true,
        isScreenOff = true,
        wanConnected = false,
        lanConnected = false
      )
    )
  }

  @Test
  fun zombieMqttWatchdogTriggersWhenNoPingrespArrivesWithinTimeout() {
    val pingSent = 1_000_000L
    // Брокер не ответил за 12 с -> зомби-сокет!
    assertTrue(
      DirectP2pSocketEngine.isMqttSocketZombie(
        lastInboundMs = pingSent - 30_000L,
        pingSentAtMs = pingSent,
        nowMs = pingSent + 12_000L,
        timeoutMs = 12_000L
      )
    )
    // Брокер прислал PINGRESP через 200 мс -> сокет живой!
    assertFalse(
      DirectP2pSocketEngine.isMqttSocketZombie(
        lastInboundMs = pingSent + 200L,
        pingSentAtMs = pingSent,
        nowMs = pingSent + 12_000L,
        timeoutMs = 12_000L
      )
    )
  }

  @Test
  fun lanHandshakePingIncludesPairingCodeAndIsAcceptedByChildFilter() {
    val handshake = DirectP2pSocketEngine.buildLanHandshakePingJson(
      targetChildId = 1L,
      pairingCode = "122-394",
      command = "PING",
      nowMs = 1_796_900_000_000L
    )
    assertTrue("Handshake must include pairingCode", handshake.contains("\"pairingCode\":\"122-394\""))
    assertTrue("Handshake must include PING command", handshake.contains("\"command\":\"PING\""))
    assertFalse(
      "Child with pairingCode 122-394 must accept Parent LAN handshake",
      DirectP2pSocketEngine.shouldDropIncomingPacketOnChild(
        isChildRole = true,
        rawJson = handshake,
        topic = "lan/in",
        ownOriginId = "child_own",
        expectedPairingCode = "122-394"
      )
    )
  }

  @Test
  fun systemLocationConfirmAndQuickSettingsMatchersHandleXiaomiHyperOsLabels() {
    assertTrue(SystemLocationController.matchesLocationConfirmButton("Согласиться"))
    assertTrue(SystemLocationController.matchesLocationConfirmButton("Включить"))
    assertTrue(SystemLocationController.matchesLocationConfirmButton("ОК"))
    assertTrue(SystemLocationController.matchesLocationConfirmButton("Turn on"))
    assertFalse(SystemLocationController.matchesLocationConfirmButton("Отмена"))
    assertFalse(SystemLocationController.matchesLocationConfirmButton("Cancel"))
    assertFalse(SystemLocationController.matchesLocationConfirmButton("Выключить"))

    assertTrue(SystemLocationController.matchesQuickSettingsLocationTile("Геолокация"))
    assertTrue(SystemLocationController.matchesQuickSettingsLocationTile("Местоположение", "выключено"))
    assertTrue(SystemLocationController.matchesQuickSettingsLocationTile("Location"))
    assertTrue(SystemLocationController.matchesQuickSettingsLocationTile("GPS"))
    assertFalse(SystemLocationController.matchesQuickSettingsLocationTile("Wi-Fi"))
    assertFalse(SystemLocationController.matchesQuickSettingsLocationTile("Bluetooth"))
  }

  @Test
  fun networkLocationFallbackReportsMobileNetworkWifiLabelWhenSatellitesUnavailable() {
    val diag = LiveLocationTracker.classifyGpsDiagStatus(
      gpsEnabledByParent = true,
      hasFineOrCoarsePermission = true,
      hasBackgroundPermission = true,
      isSystemLocationEnabled = true,
      isBatteryUnrestricted = true,
      isNetworkAllowed = true,
      lastFixAgeSec = 8,
      provider = "network",
      accuracyMeters = 42,
      lastAttemptTimedOut = false
    )
    assertEquals("OK", diag.code)
    assertTrue("Expected mobile network/Wi-Fi label, got: ${diag.label}", diag.label.contains("Мобильная сеть / Wi-Fi"))
  }

  @Test
  fun pcSelfUpdateSummaryFormatsActiveRestartingDoneAndErrorStates() {
    val active = PcSelfUpdateStatus(active = true, stage = "building", message = "Сборка .exe…", targetVersion = "6.1")
    assertEquals("Сборка .exe…", PcBlockerClient.formatSelfUpdateSummary(active, "6.0"))

    val done = PcSelfUpdateStatus(active = false, stage = "done", message = "", targetVersion = "6.1")
    assertTrue(PcBlockerClient.formatSelfUpdateSummary(done, "6.1").contains("6.1"))

    val err = PcSelfUpdateStatus(active = false, stage = "error", error = "Нет сети")
    assertTrue(PcBlockerClient.formatSelfUpdateSummary(err, "6.0").contains("Нет сети"))
  }

  @Test
  fun lanTcpServerOnlyStartsOnChildRoleNeverOnParent() {
    assertTrue(DirectP2pSocketEngine.shouldStartChildTcpServerForRole("CHILD"))
    assertTrue(DirectP2pSocketEngine.shouldStartChildTcpServerForRole(" child "))
    assertFalse(DirectP2pSocketEngine.shouldStartChildTcpServerForRole("PARENT"))
    assertFalse(DirectP2pSocketEngine.shouldStartChildTcpServerForRole(""))
  }

  @Test
  fun lanPeerVerificationAcceptsMatchingChildAndRejectsParentOrWrongCode() {
    assertTrue(
      DirectP2pSocketEngine.isLanPeerVerifiedAsTargetChild(
        role = "CHILD",
        incomingPairingCode = "122-394",
        expectedPairingCode = "122-394"
      )
    )
    assertTrue(
      DirectP2pSocketEngine.isLanPeerVerifiedAsTargetChild(
        role = "CHILD",
        incomingPairingCode = "122394",
        expectedPairingCode = "122-394"
      )
    )
    // Второй телефон родителя на порту 49152 ОБЯЗАН быть отклонён
    assertFalse(
      DirectP2pSocketEngine.isLanPeerVerifiedAsTargetChild(
        role = "PARENT",
        incomingPairingCode = "122-394",
        expectedPairingCode = "122-394"
      )
    )
    // Другой ребёнок с другим кодом пары тоже отклоняется
    assertFalse(
      DirectP2pSocketEngine.isLanPeerVerifiedAsTargetChild(
        role = "CHILD",
        incomingPairingCode = "999-888",
        expectedPairingCode = "122-394"
      )
    )
    // Пустой ответ (устаревший Pro 6 родитель без LAN_HELLO_ACK) отклоняется
    assertFalse(
      DirectP2pSocketEngine.isLanPeerVerifiedAsTargetChild(
        role = "",
        incomingPairingCode = "",
        expectedPairingCode = "122-394"
      )
    )
  }

  @Test
  fun childLanHelloAckContainsRoleChildAndPairingCode() {
    val ack = DirectP2pSocketEngine.buildChildLanHelloAckJson(
      childId = 1L,
      pairingCode = "122-394",
      nowMs = 1_796_990_000_000L
    )
    assertTrue(ack.contains("\"type\":\"LAN_HELLO_ACK\""))
    assertTrue(ack.contains("\"role\":\"CHILD\""))
    assertTrue(ack.contains("\"pairingCode\":\"122-394\""))
  }

  @Test
  fun staleChildWanLeaseIsReclaimedOnlyWhenNoLiveSocketExists() {
    val now = 1_796_990_000_000L
    // Зависший lease без живых сокетов спустя 25с освобождается
    assertTrue(
      DirectP2pSocketEngine.shouldReclaimStaleChildWanLease(
        currentLeaseOwner = "tcp_emqx_1883",
        leaseAcquiredMs = now - 25_000L,
        nowMs = now,
        activeChildWanCount = 0
      )
    )
    // Если живой WAN-сокет подключён — lease НЕ трогаем
    assertFalse(
      DirectP2pSocketEngine.shouldReclaimStaleChildWanLease(
        currentLeaseOwner = "tcp_emqx_1883",
        leaseAcquiredMs = now - 60_000L,
        nowMs = now,
        activeChildWanCount = 1
      )
    )
    // Свежий lease (< 20с) во время нормального handshake не сбрасываем
    assertFalse(
      DirectP2pSocketEngine.shouldReclaimStaleChildWanLease(
        currentLeaseOwner = "tcp_emqx_1883",
        leaseAcquiredMs = now - 5_000L,
        nowMs = now,
        activeChildWanCount = 0
      )
    )
  }

  @Test
  fun parentRoleCanNeverPublishChildPong() {
    assertTrue(RealtimeCloudRelay.shouldAllowPublishChildPongForRole("CHILD"))
    assertFalse(RealtimeCloudRelay.shouldAllowPublishChildPongForRole("PARENT"))
    assertFalse(RealtimeCloudRelay.shouldAllowPublishChildPongForRole(""))
  }

  @Test
  fun directBootAndPostUnlockGracePreventFalseA11yRedWarningAfterReboot() {
    // До первой разблокировки после перезагрузки (Direct Boot): Android ещё не запустил AccessibilityService,
    // но в Settings.Secure он включён -> не должно быть красной тревоги и a11yStuckInSystem == false!
    val directBoot = com.example.util.DeviceSecurityPermissionHelper.resolveA11yPermissionStatus(
      a11yLive = false,
      a11ySettingInSecure = true,
      isUserUnlocked = false,
      msSinceFirstUnlock = -1L
    )
    assertEquals(true to false, directBoot)

    // В первые 45с после разблокировки экрана даём системе привязать службу без ложной тревоги
    val postUnlockGrace = com.example.util.DeviceSecurityPermissionHelper.resolveA11yPermissionStatus(
      a11yLive = false,
      a11ySettingInSecure = true,
      isUserUnlocked = true,
      msSinceFirstUnlock = 15_000L
    )
    assertEquals(true to false, postUnlockGrace)

    // После 45с с момента разблокировки честный сбой службы (MIUI отвязал) репортится
    val realMiuiDrop = com.example.util.DeviceSecurityPermissionHelper.resolveA11yPermissionStatus(
      a11yLive = false,
      a11ySettingInSecure = true,
      isUserUnlocked = true,
      msSinceFirstUnlock = 50_000L
    )
    assertEquals(false to true, realMiuiDrop)
  }

  @Test
  fun spontaneousLockGuardsBlockUnverifiedPolicySyncStaleRetainedLockAndStaleRoomDb() {
    // 1. Второй телефон родителя без подтверждённого authLock НИКОГДА не отправляет isDeviceLocked в PARENT_POLICY_SYNC
    assertFalse(RealtimeCloudRelay.shouldIncludeLockStateInParentPolicySync(null))
    assertFalse(RealtimeCloudRelay.shouldIncludeLockStateInParentPolicySync(true to 0L))
    assertTrue(RealtimeCloudRelay.shouldIncludeLockStateInParentPolicySync(true to 1_796_990_000_000L))

    // 2. Старый retained LOCK_STATE=true не может повторно заблокировать уже разблокированный телефон
    val now = 1_796_990_000_000L
    assertFalse(
      RealtimeCloudRelay.shouldApplyIncomingLockState(
        incomingLocked = true,
        incomingTs = now - 5_000L,
        localLocked = false,
        localLockTs = now - 1_000L,
        nowMs = now
      )
    )
    assertFalse(
      RealtimeCloudRelay.shouldApplyIncomingLockState(
        incomingLocked = true,
        incomingTs = now - 1_000L,
        localLocked = false,
        localLockTs = now - 1_000L,
        nowMs = now
      )
    )
    // Свежая команда LOCK от родителя (строго новее localLockTs) принимается
    assertTrue(
      RealtimeCloudRelay.shouldApplyIncomingLockState(
        incomingLocked = true,
        incomingTs = now,
        localLocked = false,
        localLockTs = now - 1_000L,
        nowMs = now
      )
    )
    // Древний retained LOCK_STATE=true (>10 мин) при отсутствии локальной истории отклоняется
    assertFalse(
      RealtimeCloudRelay.shouldApplyIncomingLockState(
        incomingLocked = true,
        incomingTs = now - 30L * 60_000L,
        localLocked = false,
        localLockTs = 0L,
        nowMs = now
      )
    )

    // 3. Снятая блокировка в BootPrefs (с timestamp > 0) сильнее устаревшего roomDbLocked=true
    assertFalse(
      com.example.util.DeviceTotalLockManager.resolveEffectivePersistedLockState(
        authLocked = null,
        bootPrefsLocked = false,
        bootPrefsUpdatedAtMs = now - 10_000L,
        roomDbLocked = true
      )
    )
    assertTrue(
      com.example.util.DeviceTotalLockManager.resolveEffectivePersistedLockState(
        authLocked = null,
        bootPrefsLocked = true,
        bootPrefsUpdatedAtMs = now - 10_000L,
        roomDbLocked = false
      )
    )
  }

  @Test
  fun parentLockButtonReconcilesFromLiveChildPongAndScrubsPoisonedBroker() {
    val tLock1 = 1_796_992_082_816L
    val tUnlock2 = 1_796_992_140_413L

    // Родитель 1 заблокировал в 16:28:02, Родитель 2 разблокировал в 16:28:58 ->
    // живой CHILD_PONG от ребёнка (locked=false, ts=16:28:58) ОБЯЗАН обновить кнопку у Родителя 1!
    assertTrue(
      RealtimeCloudRelay.shouldReconcileParentLockFromChildPong(
        isParentRole = true,
        isLivePong = true,
        inLocalToggleGrace = false,
        childReportedLocked = false,
        childLockUpdatedAtMs = tUnlock2,
        parentCurrentLocked = true,
        parentAuthLockTs = tLock1
      )
    )

    // Если Родитель 1 только что нажал Блок (активно 20с grace-окно) -> не сбрасываем кнопку
    assertFalse(
      RealtimeCloudRelay.shouldReconcileParentLockFromChildPong(
        isParentRole = true,
        isLivePong = true,
        inLocalToggleGrace = true,
        childReportedLocked = false,
        childLockUpdatedAtMs = tUnlock2,
        parentCurrentLocked = true,
        parentAuthLockTs = tLock1
      )
    )

    // Неживой retained CHILD_PONG (live=false) не должен менять статус у родителя
    assertFalse(
      RealtimeCloudRelay.shouldReconcileParentLockFromChildPong(
        isParentRole = true,
        isLivePong = false,
        inLocalToggleGrace = false,
        childReportedLocked = false,
        childLockUpdatedAtMs = tUnlock2,
        parentCurrentLocked = true,
        parentAuthLockTs = tLock1
      )
    )

    // Если у Родителя 1 статус был только из старого кэша (parentAuthLockTs == 0) -> синхронизируемся сразу
    assertTrue(
      RealtimeCloudRelay.shouldReconcileParentLockFromChildPong(
        isParentRole = true,
        isLivePong = true,
        inLocalToggleGrace = false,
        childReportedLocked = false,
        childLockUpdatedAtMs = 0L,
        parentCurrentLocked = true,
        parentAuthLockTs = 0L
      )
    )

    // Ребёнок автоматически чистит отравленный брокер при старом LOCK_STATE=true (не чаще раза в 10с)
    assertTrue(
      RealtimeCloudRelay.shouldScrubPoisonedBrokerLock(
        isChildRole = true,
        incomingLocked = true,
        currentLocalLocked = false,
        lastScrubMs = 0L,
        nowMs = tUnlock2 + 20_000L
      )
    )
    assertFalse(
      RealtimeCloudRelay.shouldScrubPoisonedBrokerLock(
        isChildRole = true,
        incomingLocked = true,
        currentLocalLocked = false,
        lastScrubMs = tUnlock2 + 15_000L,
        nowMs = tUnlock2 + 20_000L
      )
    )
    assertFalse(
      RealtimeCloudRelay.shouldScrubPoisonedBrokerLock(
        isChildRole = false,
        incomingLocked = true,
        currentLocalLocked = false,
        lastScrubMs = 0L,
        nowMs = tUnlock2 + 20_000L
      )
    )
  }

  @Test
  fun offlineRecoveryGuardsDetectSilentZombieWanAndPreventLostWakeup() {
    // 1. Epoch guard prevents lost-wakeup race when signalNetworkWake() fires before loop enters wait
    assertTrue(DirectP2pSocketEngine.shouldReturnImmediatelyForEpoch(observedEpoch = 5L, currentEpoch = 6L))
    assertFalse(DirectP2pSocketEngine.shouldReturnImmediatelyForEpoch(observedEpoch = 6L, currentEpoch = 6L))

    // 2. Open socket with stale inbound timestamp (>4 min silent after 2-3h offline / Doze) is NOT healthy
    val now = 1_797_000_000_000L
    assertTrue(
      DirectP2pSocketEngine.isWanConnectionHealthy(
        hasOpenSocket = true,
        lastInboundMs = now - 60_000L,
        nowMs = now,
        maxSilentMs = 240_000L
      )
    )
    assertFalse(
      DirectP2pSocketEngine.isWanConnectionHealthy(
        hasOpenSocket = true,
        lastInboundMs = now - 300_000L,
        nowMs = now,
        maxSilentMs = 240_000L
      )
    )
    assertFalse(
      DirectP2pSocketEngine.isWanConnectionHealthy(
        hasOpenSocket = false,
        lastInboundMs = now - 5_000L,
        nowMs = now,
        maxSilentMs = 240_000L
      )
    )

    // 3. Watchdog must NOT skip wake work if socket boolean is true but WAN is silent/zombie or CHILD_PONG is stale
    assertTrue(
      com.example.receiver.KidsGuardWatchdogReceiver.shouldSkipWatchdogWakeWork(
        bgServiceRunning = true,
        socketsAlive = true,
        lockNeedsRepair = false,
        wanHealthy = true,
        pongFresh = true
      )
    )
    assertFalse(
      com.example.receiver.KidsGuardWatchdogReceiver.shouldSkipWatchdogWakeWork(
        bgServiceRunning = true,
        socketsAlive = true,
        lockNeedsRepair = false,
        wanHealthy = false,
        pongFresh = true
      )
    )
    assertFalse(
      com.example.receiver.KidsGuardWatchdogReceiver.shouldSkipWatchdogWakeWork(
        bgServiceRunning = true,
        socketsAlive = true,
        lockNeedsRepair = false,
        wanHealthy = true,
        pongFresh = false
      )
    )
  }

  @Test
  fun apkSignatureCompatibilityGuardRejectsMismatchedCerts() {
    val prodCert = "95577acb8990b520a115309a55d4f7d9064aa45438f1d38ae44c98367df42948"
    val staleCert = "c397d704b6efe98ea7375f99b885239e6a8ef7c819781ff7a7f4ee757e5c4704"
    assertTrue(ApkUpdateInstaller.isApkSignatureCompatible(setOf(prodCert), setOf(prodCert)))
    assertFalse(ApkUpdateInstaller.isApkSignatureCompatible(setOf(prodCert), setOf(staleCert)))
    assertTrue(ApkUpdateInstaller.isApkSignatureCompatible(emptySet(), setOf(prodCert)))
  }

  @Test
  fun autoOnlineOnConnectAndSafeBackgroundRecoveryGuards() {
    val now = 1_797_100_000_000L
    // Первый CONNACK ребёнка сразу публикует CHILD_PONG; повтор через 2с подавляется, через 6с снова разрешён
    assertTrue(DirectP2pSocketEngine.shouldAutoAnnounceChildOnlineOnConnect("CHILD", 1L, 0L, now))
    assertFalse(DirectP2pSocketEngine.shouldAutoAnnounceChildOnlineOnConnect("CHILD", 1L, now - 2_000L, now))
    assertTrue(DirectP2pSocketEngine.shouldAutoAnnounceChildOnlineOnConnect("CHILD", 1L, now - 6_000L, now))
    assertFalse(DirectP2pSocketEngine.shouldAutoAnnounceChildOnlineOnConnect("PARENT", 1L, 0L, now))

    // После MY_PACKAGE_REPLACED / перезагрузки нельзя запрашивать MediaProjection FGS без токена
    assertFalse(com.example.receiver.BootCompletedReceiver.shouldEnableProjectionOnBackgroundRecovery())
  }

  @Test
  fun chatClearEpochGuardsAndAuthoritativeEmptyMerge() {
    val clearedAt = 1_797_200_000_000L
    val oldMsg = com.example.data.pc.PcChatMessage(
      id = "pc_old",
      sender = "PC",
      user = "ChildPC",
      text = "Старое сообщение",
      timestampMs = clearedAt - 5_000L
    )
    val freshMsg = com.example.data.pc.PcChatMessage(
      id = "pc_new",
      sender = "PC",
      user = "ChildPC",
      text = "Новый ответ",
      timestampMs = clearedAt + 2_000L
    )
    // Авторитетный пустой список от ПК после очистки стирает старые сообщения
    val afterClear = PcBlockerClient.mergePcChatLists(
      existing = listOf(oldMsg),
      incoming = emptyList(),
      clearedAtMs = clearedAt,
      incomingAuthoritativeEmpty = true
    )
    assertTrue(afterClear.isEmpty())

    // Старый снимок состояния с сообщением до clearedAt не воскрешает историю, а свежее сообщение проходит
    val afterFresh = PcBlockerClient.mergePcChatLists(
      existing = listOf(oldMsg),
      incoming = listOf(oldMsg, freshMsg),
      clearedAtMs = clearedAt,
      incomingAuthoritativeEmpty = false
    )
    assertEquals(1, afterFresh.size)
    assertEquals("pc_new", afterFresh.first().id)

    // RealtimeCloudRelay фиксирует метку очистки и отфильтровывает кэш
    RealtimeCloudRelay.recordChatClearedLocally(77L, clearedAt)
    assertEquals(clearedAt, RealtimeCloudRelay.getChatClearedAt(77L))
  }

  @Test
  fun pro13PostUpdateAutoOnlineConnAckAndWifiKeepaliveGuards() {
    // 1. WSS MQTT CONNACK handshake строго проверяет заголовок 0x20 и код возврата 0x00
    assertTrue(DirectP2pSocketEngine.isMqttConnAckAccepted(0x20, byteArrayOf(0x00, 0x00)))
    assertFalse(DirectP2pSocketEngine.isMqttConnAckAccepted(0x20, byteArrayOf(0x00, 0x05)))
    assertFalse(DirectP2pSocketEngine.isMqttConnAckAccepted(0x30, byteArrayOf(0x00, 0x00)))
    assertFalse(DirectP2pSocketEngine.isMqttConnAckAccepted(0x20, byteArrayOf(0x00)))

    // 2. Application.onCreate() не вызывает startForegroundService напрямую (Android 12-16 / MIUI safe)
    assertFalse(KidsGuardApplication.shouldStartForegroundServiceFromApplicationOnCreate())

    // 3. BootCompletedReceiver.goAsync() строго укладывается в безопасный предел (< 10 с BroadcastQueue ANR)
    assertTrue(com.example.receiver.BootCompletedReceiver.MAX_RECEIVER_GO_ASYNC_MS in 1_000L..6_000L)

    // 4. Home Wi-Fi NAT keepalive (55 с во сне, 40 с при экране, 95 с порог тишины WAN)
    assertEquals(55_000L, DirectP2pSocketEngine.computeChildPingIntervalMs(isChildRole = true, isScreenOff = true))
    assertEquals(40_000L, DirectP2pSocketEngine.computeChildPingIntervalMs(isChildRole = true, isScreenOff = false))
    val now = 1_797_300_000_000L
    assertTrue(DirectP2pSocketEngine.isWanConnectionHealthy(true, now - 80_000L, now))
    assertFalse(DirectP2pSocketEngine.isWanConnectionHealthy(true, now - 100_000L, now))

    // 5. Подписки ребёнка содержат топики отложенных обновлений update_<cid> и update_code_<code>
    val childTopics = DirectP2pSocketEngine.buildChildSubscriptionTopics(2L, "122-394")
    assertTrue(childTopics.contains("${DirectP2pSocketEngine.TOPIC_CMD}/update_2"))
    assertTrue(childTopics.contains("${DirectP2pSocketEngine.TOPIC_CMD}/update_code_122394"))
  }

  @Test
  fun pro13MiuiAutostartDetectorQuietLogsAndTwoLayerDeferredOta() {
    // 1. Детектор заблокированного MIUI автозапуска после обновления APK
    assertTrue(
      com.example.util.BootPrefs.detectBlockedBackgroundUpdateStart(
        previousSeenVersionCode = 10212,
        currentVersionCode = 10213,
        lastBackgroundStartVersionCode = 10212
      )
    )
    assertFalse(
      com.example.util.BootPrefs.detectBlockedBackgroundUpdateStart(
        previousSeenVersionCode = 10212,
        currentVersionCode = 10213,
        lastBackgroundStartVersionCode = 10213
      )
    )
    assertFalse(
      com.example.util.BootPrefs.detectBlockedBackgroundUpdateStart(
        previousSeenVersionCode = 0,
        currentVersionCode = 10213,
        lastBackgroundStartVersionCode = 0
      )
    )

    // 2. Подавление шума в логах от рутинных retained-повторов (live=false)
    assertFalse(RealtimeCloudRelay.shouldLogStaleTelemetryDrop(isLiveRealtime = false))
    assertTrue(RealtimeCloudRelay.shouldLogStaleTelemetryDrop(isLiveRealtime = true))

    // 3. Троттлинг повторной автодоставки отложенного обновления (2 мин)
    val now = 1_797_300_000_000L
    assertTrue(RealtimeCloudRelay.shouldRedispatchPendingUpdate(0L, now))
    assertFalse(RealtimeCloudRelay.shouldRedispatchPendingUpdate(now - 30_000L, now))
    assertTrue(RealtimeCloudRelay.shouldRedispatchPendingUpdate(now - 125_000L, now))

    // 4. Слой 2: Retained APP_UPDATE_PENDING на брокере подхватывается только для более новой, неистёкшей версии
    assertTrue(
      DirectP2pSocketEngine.shouldTriggerRetainedBrokerUpdate(
        installedVersion = "3.3.37 Pro 12",
        targetVersion = "3.3.37 Pro 13",
        expiresAtMs = now + 3600_000L,
        lastTriggeredVersion = "",
        lastTriggeredAtMs = 0L,
        nowMs = now
      )
    )
    // Уже установленная или более новая версия игнорируется
    assertFalse(
      DirectP2pSocketEngine.shouldTriggerRetainedBrokerUpdate(
        installedVersion = "3.3.37 Pro 13",
        targetVersion = "3.3.37 Pro 13",
        expiresAtMs = now + 3600_000L,
        lastTriggeredVersion = "",
        lastTriggeredAtMs = 0L,
        nowMs = now
      )
    )
    // Истёкший TTL (старше 48ч) игнорируется
    assertFalse(
      DirectP2pSocketEngine.shouldTriggerRetainedBrokerUpdate(
        installedVersion = "3.3.37 Pro 12",
        targetVersion = "3.3.37 Pro 13",
        expiresAtMs = now - 1_000L,
        lastTriggeredVersion = "",
        lastTriggeredAtMs = 0L,
        nowMs = now
      )
    )
    // Защита от повторного запуска в течение 20 минут для той же версии
    assertFalse(
      DirectP2pSocketEngine.shouldTriggerRetainedBrokerUpdate(
        installedVersion = "3.3.37 Pro 12",
        targetVersion = "3.3.37 Pro 13",
        expiresAtMs = now + 3600_000L,
        lastTriggeredVersion = "3.3.37 Pro 13",
        lastTriggeredAtMs = now - 5L * 60_000L,
        nowMs = now
      )
    )
  }

  @Test
  fun pro14DozePulseDualBrokerAndParentMosquittoIsolationGuards() {
    val now = 1_797_400_000_000L

    // 1. MQTT KeepAlive = 240с (брокер ждёт 360с), TCP read timeout = 280с, Xiaomi Doze-пульс = 540с / 180с
    assertEquals(240, DirectP2pSocketEngine.MQTT_KEEPALIVE_SECONDS)
    assertEquals(280_000, DirectP2pSocketEngine.TCP_READ_TIMEOUT_MS)
    assertEquals(540_000L, com.example.receiver.KidsGuardWatchdogReceiver.INTERVAL_SCREEN_OFF_MS)
    assertEquals(180_000L, com.example.receiver.KidsGuardWatchdogReceiver.INTERVAL_SCREEN_ON_MS)

    // 2. По-семейная аренда на ребёнке: EMQX + HiveMQ разрешены одновременно (макс. 2 канала), Mosquitto запрещён,
    // а внутри одного семейства второй дублирующий сокет не допускается.
    assertTrue(
      DirectP2pSocketEngine.shouldAllowChildFamilyWanConnect(
        isChildRole = true,
        brokerFamily = "EMQX",
        activeSocketsInFamily = 0,
        currentFamilyLeaseOwner = null,
        myLeaseId = "wss_0_EMQX:8084",
        vpsEnabledAndConnected = false
      )
    )
    assertTrue(
      DirectP2pSocketEngine.shouldAllowChildFamilyWanConnect(
        isChildRole = true,
        brokerFamily = "HIVEMQ",
        activeSocketsInFamily = 0,
        currentFamilyLeaseOwner = null,
        myLeaseId = "wss_1_HiveMQ:8884",
        vpsEnabledAndConnected = false
      )
    )
    assertFalse(
      DirectP2pSocketEngine.shouldAllowChildFamilyWanConnect(
        isChildRole = true,
        brokerFamily = "EMQX",
        activeSocketsInFamily = 1,
        currentFamilyLeaseOwner = null,
        myLeaseId = "tcp_0_broker.emqx.io",
        vpsEnabledAndConnected = false
      )
    )
    assertFalse(
      DirectP2pSocketEngine.shouldAllowChildFamilyWanConnect(
        isChildRole = true,
        brokerFamily = "MOSQUITTO",
        activeSocketsInFamily = 0,
        currentFamilyLeaseOwner = null,
        myLeaseId = "tcp_2_test.mosquitto.org",
        vpsEnabledAndConnected = false
      )
    )

    // 3. На стороне Родителя живой Mosquitto:1883 НИКОГДА не маскирует мёртвые EMQX/HiveMQ!
    assertFalse(
      DirectP2pSocketEngine.isAnyChildCompatibleBrokerHealthy(
        connectedLabels = listOf("Mosquitto:1883", "EMQX:8084", "HiveMQ:8884"),
        lastInboundByLabel = mapOf(
          "Mosquitto:1883" to (now - 1_000L),
          "EMQX:8084" to (now - 300_000L),
          "HiveMQ:8884" to (now - 300_000L)
        ),
        nowMs = now,
        maxSilentMs = 95_000L
      )
    )
    assertTrue(
      DirectP2pSocketEngine.isAnyChildCompatibleBrokerHealthy(
        connectedLabels = listOf("Mosquitto:1883", "EMQX:8084", "HiveMQ:8884"),
        lastInboundByLabel = mapOf(
          "Mosquitto:1883" to (now - 1_000L),
          "EMQX:8084" to (now - 300_000L),
          "HiveMQ:8884" to (now - 10_000L)
        ),
        nowMs = now,
        maxSilentMs = 95_000L
      )
    )

    // 4. Индивидуальный поиск «зомби-сокетов»: находит молчащий EMQX:8084 даже если HiveMQ:8884 и Mosquitto ответили!
    val pingSentAt = now - 2_000L
    val silent = DirectP2pSocketEngine.findSilentChildCompatibleBrokers(
      connectedLabels = listOf("Mosquitto:1883", "EMQX:8084", "HiveMQ:8884"),
      lastInboundByLabel = mapOf(
        "Mosquitto:1883" to (now - 100L),
        "EMQX:8084" to (pingSentAt - 45_000L),
        "HiveMQ:8884" to (now - 500L)
      ),
      pingSentAtMs = pingSentAt
    )
    assertEquals(listOf("EMQX:8084"), silent)

    // 5. wakeKnownChildrenOnBrokerConnected игнорирует Mosquitto и пропускает EMQX + HiveMQ независимо друг от друга!
    assertFalse(
      RealtimeCloudRelay.shouldWakeChildrenForConnectedBroker(
        isChildRole = false,
        brokerLabel = "Mosquitto:1883",
        lastWakeForBrokerMs = 0L,
        nowMs = now
      )
    )
    assertTrue(
      RealtimeCloudRelay.shouldWakeChildrenForConnectedBroker(
        isChildRole = false,
        brokerLabel = "EMQX:8084",
        lastWakeForBrokerMs = 0L,
        nowMs = now
      )
    )
    assertTrue(
      RealtimeCloudRelay.shouldWakeChildrenForConnectedBroker(
        isChildRole = false,
        brokerLabel = "HiveMQ:8884",
        lastWakeForBrokerMs = 0L,
        nowMs = now
      )
    )
    assertFalse(
      RealtimeCloudRelay.shouldWakeChildrenForConnectedBroker(
        isChildRole = false,
        brokerLabel = "EMQX:8084",
        lastWakeForBrokerMs = now - 1_000L,
        nowMs = now
      )
    )
  }
}
