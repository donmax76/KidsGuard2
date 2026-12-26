package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.AlertNotificationEntity
import com.example.data.model.AppControlEntity
import com.example.data.model.ChildProfileEntity
import com.example.data.model.ContentRuleEntity
import com.example.data.model.GeofenceZoneEntity
import com.example.location.LocationState
import com.example.ui.ParentTab
import com.example.ui.components.AddChildDialog
import com.example.ui.components.CommercialKpiBentoGrid
import com.example.ui.components.CommercialQuickActionDock
import com.example.ui.components.HeroBannerCard
import com.example.ui.components.MultiChildSelector
import com.example.ui.components.PairingCodeDialog
import com.example.util.NetworkState
import com.example.util.TrafficConsumptionEstimate
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CyanContainer
import com.example.ui.theme.CyanLight
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldShield
import com.example.ui.theme.EmeraldShieldLight
import com.example.ui.theme.RoseContainer
import com.example.ui.theme.RoseLock
import com.example.ui.theme.Slate200
import com.example.ui.theme.Slate400
import com.example.ui.theme.Slate800
import com.example.ui.theme.Slate900
import com.example.ui.theme.Slate950
import kotlinx.coroutines.launch

@Composable
fun ParentDashboardScreen(
  children: List<ChildProfileEntity>,
  activeChild: ChildProfileEntity?,
  locationState: LocationState,
  apps: List<AppControlEntity>,
  contentRules: List<ContentRuleEntity>,
  geofences: List<GeofenceZoneEntity>,
  alerts: List<AlertNotificationEntity>,
  onSelectChild: (Long) -> Unit,
  onAddNewChild: (name: String, age: Int, dailyLimit: Int) -> Unit,
  onConnectSecondParentByCode: (pairingCode: String, customName: String) -> Unit = { _, _ -> },
  onEditChildProfile: (childId: Long, newName: String, newAge: Int, newDailyLimitMinutes: Int, newPairingCode: String) -> Unit = { _, _, _, _, _ -> },
  onDeleteChild: (ChildProfileEntity) -> Unit,
  onToggleRemoteLock: () -> Unit,
  onToggleStudyMode: () -> Unit,
  onNavigateTab: (ParentTab) -> Unit,
  onGrantBonusTime: (Int) -> Unit,
  onSetDailyLimit: (Int) -> Unit = {},
  onToggleAppBlocked: (AppControlEntity) -> Unit = {},
  onBatchSetAppsBlocked: (List<AppControlEntity>, Boolean) -> Unit = { _, _ -> },
  onSyncRealApps: () -> Unit = {},
  onTakeScreenshot: (Long) -> Unit = {},
  onSendCloudCommand: (Long, String, String) -> Unit = { _, _, _ -> },
  onSendLoudSignal: () -> Unit = {},
  onTriggerSilentUpdate: (Long) -> Unit = {},
  onToggleMobileData: (Long) -> Unit = {},
  onToggleGpsTracking: (Long) -> Unit = {},
  onToggleNetworkLocation: (Long) -> Unit = {},
  networkState: NetworkState = NetworkState(),
  trafficEstimates: List<TrafficConsumptionEstimate> = emptyList(),
  isRemoteUpdating: Boolean = false,
  isSirenActive: Boolean = false,
  modifier: Modifier = Modifier
) {
  var selectedPairingChild by remember { mutableStateOf<ChildProfileEntity?>(null) }
  var editingChildFromQr by remember { mutableStateOf<ChildProfileEntity?>(null) }
  var isAddChildDialogVisible by remember { mutableStateOf(false) }
  var addChildInitialConnectMode by remember { mutableStateOf(false) }
  var isTrafficDialogVisible by remember { mutableStateOf(false) }
  var isScreenshotsViewerVisible by remember { mutableStateOf(false) }
  var isLiveStreamVisible by remember { mutableStateOf(false) }
  var isDebugLogsDialogVisible by remember { mutableStateOf(false) }

  val currentChild = activeChild ?: children.firstOrNull()
  val hasChildren = children.isNotEmpty()
  val childName = currentChild?.name ?: "Добавьте ребенка"
  val isLocked = currentChild?.isDeviceLocked ?: false
  val studyMode = currentChild?.studyModeActive ?: false
  val dailyLimit = currentChild?.dailyScreenLimitMinutes ?: 150
  val usedMinutes = currentChild?.usedScreenTimeMinutes ?: 0
  val remainingMinutes = (dailyLimit - usedMinutes).coerceAtLeast(0)
  val blockedAppsCount = apps.count { it.isBlocked }

  // Расход энергии самого приложения ребёнка (оценка, приходит по P2P раз в 5 минут).
  val childPowerStats by com.example.data.cloud.ChildPowerStats.byChild.collectAsState()
  val childEnergyPercent = currentChild?.id?.let { childPowerStats[it]?.appPercent } ?: -1
  val childOnlineMap by com.example.data.cloud.RealtimeCloudRelay.childOnlineFlow.collectAsState()
  val childLastSeenMap by com.example.data.cloud.RealtimeCloudRelay.childLastSeenFlow.collectAsState()
  val childIsOnline = currentChild?.id?.let { childId ->
    childOnlineMap[childId] ?: com.example.data.cloud.RealtimeCloudRelay.isChildOnline(childId)
  } ?: false
  val childLastSeenMs = currentChild?.id?.let { childId ->
    childLastSeenMap[childId] ?: com.example.data.cloud.RealtimeCloudRelay.getChildLastSeenMs(childId)
  } ?: 0L
  val cloudConnected by com.example.data.cloud.FirestoreCloudBridge.cloudConnectedFlow.collectAsState()
  val cloudDiagStatus by com.example.data.cloud.FirestoreCloudBridge.cloudDiagnosticStatusFlow.collectAsState()
  val xiaomiHealthMap by com.example.data.cloud.FirestoreCloudBridge.xiaomiHealthByChildFlow.collectAsState()
  val activeXiaomiHealth = currentChild?.id?.let { cid -> xiaomiHealthMap[cid] }
  val queuedCmdMap by com.example.data.cloud.FirestoreCloudBridge.queuedCommandByChildFlow.collectAsState()
  val activeQueuedCmd = currentChild?.id?.let { cid -> queuedCmdMap[cid] }
  val brokerRendezvousMap by com.example.data.cloud.FirestoreCloudBridge.brokerRendezvousByChildFlow.collectAsState()
  val activeChildBroker = currentChild?.id?.let { cid -> brokerRendezvousMap[cid]?.activeBroker }.orEmpty()
  val childPermsMap by com.example.data.cloud.RealtimeCloudRelay.childPermissionsFlow.collectAsState()
  val activeChildPerms = currentChild?.id?.let { cid ->
    childPermsMap[cid] ?: com.example.data.cloud.RealtimeCloudRelay.getChildPermissions(cid)
  }
  val liveFramesMap by com.example.data.cloud.DirectP2pSocketEngine.framesByChild.collectAsState()
  val activeFrameLabel = currentChild?.id?.let { liveFramesMap[it]?.first }.orEmpty()
  val isChildStandbyScreenOff = currentChild?.id?.let { cid ->
    com.example.data.cloud.RealtimeCloudRelay.isChildInStandbyScreenOff(cid) ||
      activeXiaomiHealth?.screenOn == false ||
      activeFrameLabel.contains("Экран выключен", ignoreCase = true) ||
      activeFrameLabel.contains("Телефон не используется", ignoreCase = true) ||
      activeFrameLabel.contains("Спящий режим", ignoreCase = true)
  } ?: false
  val childStandbyText = currentChild?.id?.let { cid ->
    com.example.data.cloud.RealtimeCloudRelay.getChildStandbyDescription(cid)
      .ifBlank { if (isChildStandbyScreenOff) activeFrameLabel else "" }
  }.orEmpty()
  val pingScope = androidx.compose.runtime.rememberCoroutineScope()
  val localContext = androidx.compose.ui.platform.LocalContext.current

  LazyColumn(
    modifier = modifier
      .fillMaxSize()
      .padding(horizontal = 16.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp)
  ) {
    // Hero Banner
    item {
      Spacer(modifier = Modifier.height(4.dp))
      HeroBannerCard(
        childName = if (hasChildren) "$childName (${currentChild?.age ?: 10} лет)" else "Семейный контроль активен",
        isLocked = isLocked,
        batteryPercent = activeXiaomiHealth?.batteryPct?.takeIf { it in 1..100 } ?: currentChild?.batteryLevel ?: -1,
        appEnergyPercent = childEnergyPercent,
        isOnline = childIsOnline,
        isStandbyScreenOff = isChildStandbyScreenOff,
        standbyStatusText = childStandbyText,
        lastSeenMs = maxOf(childLastSeenMs, activeXiaomiHealth?.lastSeenServerMs ?: 0L),
        cloudConnected = cloudConnected,
        activeChildBroker = activeChildBroker,
        onWakeOrPingClick = {
          val cid = currentChild?.id ?: 0L
          if (cid > 0L) {
            val cName = currentChild?.name?.ifBlank { "Ребёнок" } ?: "Ребёнок"
            val pCode = currentChild?.pairingCode.orEmpty()
            val p2pSt = com.example.data.cloud.DirectP2pSocketEngine.status.value
            val wanSummary = com.example.data.cloud.DirectP2pSocketEngine.getConnectedChildWanSummary()
            val fbSnap = activeXiaomiHealth
            val fbPulseInfo = if (fbSnap != null && fbSnap.lastSeenServerMs > 0L) {
              val ageSec = ((System.currentTimeMillis() - fbSnap.lastSeenServerMs) / 1000L).coerceAtLeast(0L)
              val ageStr = if (ageSec >= 120L) "${ageSec / 60L}м ${ageSec % 60L}с" else "${ageSec}с"
              "ПослПульс=${ageStr} назад (${fbSnap.deviceState}, сеть=${fbSnap.networkType}, брокер=${activeChildBroker.ifBlank { "нет" }}, exit=${fbSnap.lastExitReasonCode})"
            } else {
              "ПослПульс=нет"
            }
            com.example.util.DeviceControlDebugger.logEvent(
              action = "БУДИЛЬНИК_РЕБЁНКА",
              details = "Облачный пинг Firebase + переподключение MQTT для «$cName» (#$cid, код=$pCode). Firebase=${if (cloudConnected) "ДА" else "ОЖИД ($cloudDiagStatus)"}, $fbPulseInfo, Каналы=$wanSummary, LAN=${if (p2pSt.isLanSocketConnected) "ДА" else "НЕТ"}",
              status = "INFO",
              source = "FIREBASE"
            )
            android.widget.Toast.makeText(
              localContext,
              if (!childIsOnline) "☁️ Облачный пинг Firebase поставлен в очередь для «$cName»..."
              else "☁️ Сигнал пробуждения и запрос связи отправлены для «$cName»...",
              android.widget.Toast.LENGTH_SHORT
            ).show()
            val needHardReset = !childIsOnline
            pingScope.launch(kotlinx.coroutines.Dispatchers.IO) {
              // Pro 20: Принудительно перепроверяем Firebase-подключение и сразу тянем статус с сервера
              com.example.data.cloud.FirestoreCloudBridge.verifyOrRetryConnection(localContext, force = true)
              if (pCode.length >= 6) {
                com.example.data.cloud.FirestoreCloudBridge.refreshParentPresenceFromServer(localContext, cid, pCode)
              }
              com.example.data.cloud.RealtimeCloudRelay.publishRemoteCommand(cid, "PING", "WAKE")
              if (needHardReset) {
                com.example.data.cloud.DirectP2pSocketEngine.probeOrReconnectWanForWake(
                  forceResetFirst = true,
                  maxProbeWaitMs = 1_500L,
                  maxReconnectWaitMs = 5_000L
                )
              } else {
                com.example.data.cloud.DirectP2pSocketEngine.probeOrReconnectWanForWake(
                  forceResetFirst = false,
                  maxProbeWaitMs = 2_000L,
                  maxReconnectWaitMs = 4_500L
                )
              }
              // После восстановления MQTT/LAN-сокетов родителя — дублируем живой запрос по P2P и подтягиваем ответ из Firebase
              com.example.data.cloud.RealtimeCloudRelay.publishRemoteCommand(cid, "PING", "WAKE_CONFIRM")
              com.example.data.cloud.RealtimeCloudRelay.publishRemoteCommand(cid, "PARENT_SESSION_START", "")
              com.example.data.cloud.RealtimeCloudRelay.publishRemoteCommand(cid, "REQUEST_DEBUG_LOGS", "1")
              if (pCode.length >= 6) {
                kotlinx.coroutines.delay(3_500L)
                com.example.data.cloud.FirestoreCloudBridge.refreshParentPresenceFromServer(localContext, cid, pCode)
              }
            }
          }
        }
      )
    }

    // Pro 15: Индикатор облачной очереди команд (показывает, ждёт ли команда пробуждения или уже выполнена)
    if (hasChildren && activeQueuedCmd != null && (System.currentTimeMillis() - activeQueuedCmd.updatedAtMs) < 15L * 60_000L) {
      item {
        val isPending = activeQueuedCmd.status == "PENDING"
        Card(
          modifier = Modifier.fillMaxWidth(),
          shape = RoundedCornerShape(14.dp),
          colors = CardDefaults.cardColors(
            containerColor = if (isPending) Color(0xFF0C2340) else Color(0xFF062C22)
          ),
          border = androidx.compose.foundation.BorderStroke(
            1.dp,
            if (isPending) CyanLight.copy(alpha = 0.55f) else EmeraldShieldLight.copy(alpha = 0.55f)
          )
        ) {
          Text(
            text = activeQueuedCmd.labelRu,
            color = if (isPending) CyanLight else EmeraldShieldLight,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
          )
        }
      }
    }

    // Pro 21: Раскрываемая карточка диагностики сна и Xiaomi (ApplicationExitInfo + расшифровка сбоев + запись в журнал)
    if (hasChildren && currentChild != null && activeXiaomiHealth != null) {
      item {
        val h = activeXiaomiHealth
        var isXiaomiHealthExpanded by remember(currentChild.id) { mutableStateOf(false) }
        val isCrashExit = h.lastExitReasonCode == 4 || h.lastExitReasonCode == 5 || h.lastExitReasonCode == 6
        val isAbnormalExit = h.lastExitReasonCode != 0 && h.lastExitReasonCode != 10
        val isHistoricalExitStale = com.example.util.XiaomiDiagnosticsHelper.isHistoricalExitStaleWhenOnline(
          lastExitReasonCode = h.lastExitReasonCode,
          lastExitAtMs = h.lastExitAtMs,
          isChildOnlineNow = childIsOnline
        )
        val isActiveCrashAlert = isCrashExit && !isHistoricalExitStale
        val isActiveAbnormalExit = isAbnormalExit && !isHistoricalExitStale
        val hasPowerWarning = !h.batteryOptIgnored || h.powerSaveMode || h.backgroundRestricted || !h.a11yEnabled
        val hasAnyIssue = hasPowerWarning || isActiveAbnormalExit
        val exitTimeStr = if (h.lastExitAtMs > 0L) {
          " (" + java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(h.lastExitAtMs)) + ")"
        } else ""
        val exitFullDateStr = if (h.lastExitAtMs > 0L) {
          java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(h.lastExitAtMs))
        } else "нет данных"
        val netLabel = when (h.networkType) {
          "WIFI" -> "Wi-Fi"
          "CELLULAR" -> "4G/Мобильная"
          else -> "Нет сети"
        }
        Card(
          modifier = Modifier
            .fillMaxWidth()
            .clickable { isXiaomiHealthExpanded = !isXiaomiHealthExpanded },
          shape = RoundedCornerShape(16.dp),
          colors = CardDefaults.cardColors(containerColor = Slate900),
          border = androidx.compose.foundation.BorderStroke(
            1.dp,
            when {
              isActiveCrashAlert -> RoseLock.copy(alpha = 0.65f)
              hasAnyIssue -> AmberWarning.copy(alpha = 0.55f)
              else -> CyanLight.copy(alpha = 0.25f)
            }
          )
        ) {
          Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically
            ) {
              Text(
                text = if (h.isXiaomi) "🛡️ Состояние защиты Xiaomi" else "🛡️ Состояние фоновой связи",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f)
              )
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
              ) {
                Text(
                  text = "☁️ Firebase • $netLabel",
                  color = CyanLight,
                  fontSize = 11.sp,
                  fontWeight = FontWeight.SemiBold
                )
                Text(
                  text = if (isXiaomiHealthExpanded) "▲" else "▼",
                  color = if (hasAnyIssue) AmberWarning else Slate400,
                  fontSize = 10.sp,
                  fontWeight = FontWeight.Bold
                )
              }
            }
            Text(
              text = if (isHistoricalExitStale) {
                "Архив прошлого сбоя$exitTimeStr (сейчас на связи): ${h.lastExitReasonText}"
              } else {
                "Причина последней паузы: ${h.lastExitReasonText}$exitTimeStr"
              },
              color = when {
                isActiveCrashAlert -> RoseLock
                isActiveAbnormalExit -> AmberWarning
                isHistoricalExitStale -> Slate400
                else -> Slate200
              },
              fontSize = 12.sp,
              maxLines = if (isXiaomiHealthExpanded) 10 else 2,
              overflow = TextOverflow.Ellipsis
            )
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
              Text(
                text = if (h.batteryOptIgnored) "✅ Батарея: без огранич." else "⚠️ Батарея ограничена",
                color = if (h.batteryOptIgnored) EmeraldShieldLight else AmberWarning,
                fontSize = 11.sp
              )
              Text(
                text = if (h.a11yEnabled) "✅ Спец. возм." else "⚠️ Спец. возм. выкл",
                color = if (h.a11yEnabled) EmeraldShieldLight else RoseLock,
                fontSize = 11.sp
              )
              if (h.powerSaveMode || h.backgroundRestricted) {
                Text(
                  text = "⚠️ Энергосбер.",
                  color = AmberWarning,
                  fontSize = 11.sp
                )
              }
            }

            androidx.compose.animation.AnimatedVisibility(visible = isXiaomiHealthExpanded) {
              Column(
                modifier = Modifier
                  .fillMaxWidth()
                  .padding(top = 6.dp)
                  .clip(RoundedCornerShape(10.dp))
                  .background(Slate800.copy(alpha = 0.7f))
                  .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
              ) {
                Text(
                  text = "Подробности диагностики (код #${h.lastExitReasonCode}, время: $exitFullDateStr)",
                  color = CyanLight,
                  fontSize = 10.5.sp,
                  fontWeight = FontWeight.Bold
                )
                if (isCrashExit) {
                  Text(
                    text = if (h.lastExitReasonText.contains("Сбой:", ignoreCase = true)) {
                      "Точная причина падения записана выше и сохранена в журнале диагностики (ЗАЩИТА_XIAOMI_ОШИБКА / СБОЙ_ПРИЛОЖЕНИЯ)."
                    } else {
                      "Этот сбой произошёл до обновления на Pro 21 — при следующем сбое здесь и в логах появится точный класс ошибки и строка кода."
                    },
                    color = Slate200,
                    fontSize = 10.5.sp,
                    lineHeight = 14.sp
                  )
                }
                Text(
                  text = "Питание: ${if (h.batteryOptIgnored) "Нет ограничений" else "Ограничено"} • Фон: ${if (h.backgroundRestricted) "Ограничен" else "Разрешён"} • Энергосбережение: ${if (h.powerSaveMode) "ВКЛ" else "ВЫКЛ"}",
                  color = Slate200,
                  fontSize = 10.5.sp,
                  lineHeight = 14.sp
                )
                if (hasAnyIssue) {
                  Text(
                    text = "✓ Все ошибки из этой панели автоматически фиксируются в журнале диагностики.",
                    color = EmeraldShieldLight,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium
                  )
                }
              }
            }
          }
        }
      }
    }

    // Pro 34/38: Визуальная карточка реального энергопотребления KidsGuard (ВСЕГДА видна для выбранного ребёнка!)
    if (hasChildren && currentChild != null) {
      val powerSnap = childPowerStats[currentChild.id]
      val hasEnergyData = powerSnap != null && (powerSnap.hasEnergyProfile || powerSnap.percentPerHour > 0f || powerSnap.cpuPercent1m >= 0f)
      item {
        var isEnergyExpanded by remember(currentChild.id) { mutableStateOf(false) }
        val modeEnum = com.example.util.AppEnergyMeter.OperatingMode.fromCode(powerSnap?.energyModeCode)
        val normEnum = com.example.util.AppEnergyMeter.NormStatus.fromCode(powerSnap?.normStatusCode)
        val normColor = if (!hasEnergyData) {
          CyanLight
        } else when (normEnum) {
          com.example.util.AppEnergyMeter.NormStatus.OK -> EmeraldShieldLight
          com.example.util.AppEnergyMeter.NormStatus.ELEVATED -> AmberWarning
          com.example.util.AppEnergyMeter.NormStatus.OVER_NORM -> RoseLock
        }
        val normBadgeText = if (!hasEnergyData) {
          "⏳ Ожидание замера"
        } else when (normEnum) {
          com.example.util.AppEnergyMeter.NormStatus.OK -> "✅ В норме"
          com.example.util.AppEnergyMeter.NormStatus.ELEVATED -> "⚠️ Повышен"
          com.example.util.AppEnergyMeter.NormStatus.OVER_NORM -> "🔴 Превышение нормы"
        }
        val curPctHr = (powerSnap?.percentPerHour ?: 0f).coerceAtLeast(0f)
        val curMah = (powerSnap?.mahPerHour ?: 0f).coerceAtLeast(0f)
        val normMaxPct = (powerSnap?.normMaxPercentPerHour ?: 1.5f).coerceAtLeast(0.5f)
        val normRatio = if (hasEnergyData) (curPctHr / normMaxPct).coerceIn(0.03f, 1.0f) else 0.05f
        val cpuLabel = if ((powerSnap?.cpuPercent1m ?: -1f) >= 0f) "%.1f%%".format(java.util.Locale.US, powerSnap!!.cpuPercent1m) else "—"
        val idleStr = if ((powerSnap?.idlePctPerHour ?: -1f) >= 0f) "%.1f%%/ч".format(java.util.Locale.US, powerSnap!!.idlePctPerHour) else "—"
        val viewStr = if ((powerSnap?.parentViewPctPerHour ?: -1f) >= 0f) "%.1f%%/ч".format(java.util.Locale.US, powerSnap!!.parentViewPctPerHour) else "—"
        val liveStr = if ((powerSnap?.liveScreenPctPerHour ?: -1f) >= 0f) "%.1f%%/ч".format(java.util.Locale.US, powerSnap!!.liveScreenPctPerHour) else "—"
        val capMah = (powerSnap?.batteryCapacityMah ?: 4500).coerceIn(3000, 7000).toFloat()

        Card(
          modifier = Modifier
            .fillMaxWidth()
            .clickable { isEnergyExpanded = !isEnergyExpanded },
          shape = RoundedCornerShape(16.dp),
          colors = CardDefaults.cardColors(containerColor = Slate900),
          border = androidx.compose.foundation.BorderStroke(
            1.dp,
            normColor.copy(alpha = if (!hasEnergyData || normEnum == com.example.util.AppEnergyMeter.NormStatus.OK) 0.35f else 0.7f)
          )
        ) {
          Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically
            ) {
              Text(
                text = "⚡ Расход батареи KidsGuard",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f)
              )
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
              ) {
                Text(
                  text = normBadgeText,
                  color = normColor,
                  fontSize = 11.sp,
                  fontWeight = FontWeight.Bold
                )
                Text(
                  text = if (isEnergyExpanded) "▲" else "▼",
                  color = Slate400,
                  fontSize = 10.sp,
                  fontWeight = FontWeight.Bold
                )
              }
            }

            // Главная сводка: текущий режим, реальный расход vs норма, CPU
            val chargeSuffix = if (powerSnap?.isCharging == true) " • ⚡ зарядка" else ""
            Text(
              text = if (hasEnergyData) {
                "Режим: ${modeEnum.labelRu}$chargeSuffix • Сейчас: ${"%.1f".format(java.util.Locale.US, curPctHr)}%/ч (${curMah.toInt()} мА) • Норма ≤ ${"%.1f".format(java.util.Locale.US, normMaxPct)}%/ч • CPU $cpuLabel"
              } else {
                "Запрашиваем свежий замер энергопотребления с телефона ребёнка..."
              },
              color = Slate200,
              fontSize = 11.5.sp,
              lineHeight = 15.sp
            )

            // Визуальная шкала относительно нормы
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Slate800)
            ) {
              Box(
                modifier = Modifier
                  .fillMaxWidth(normRatio)
                  .height(6.dp)
                  .clip(RoundedCornerShape(4.dp))
                  .background(normColor)
              )
            }

            // Сравнение режимов: Покой / Просмотр родителя / Живой экран LIVE
            Text(
              text = "🌙 Покой: $idleStr (≤1.5%)  •  👁️ Просмотр: $viewStr (≤3.5%)  •  📺 LIVE: $liveStr (≤8.0%)",
              color = CyanLight,
              fontSize = 10.5.sp,
              lineHeight = 14.sp
            )

            androidx.compose.animation.AnimatedVisibility(visible = isEnergyExpanded) {
              val breakdownRows = listOf(
                Triple("📺 Экран / Живой просмотр (LIVE)", powerSnap?.screenMah ?: 0f, RoseLock),
                Triple("🛰️ GPS / Геолокация", powerSnap?.gpsMah ?: 0f, AmberWarning),
                Triple("🌐 Сеть (MQTT / Firebase / LAN)", powerSnap?.networkMah ?: 0f, CyanLight),
                Triple("🛡️ Контроль программ (A11y / Фон)", powerSnap?.controlMah ?: 0f, EmeraldShieldLight),
                Triple("🔒 DNS-фильтр сайтов (VPN)", powerSnap?.dnsMah ?: 0f, Slate200)
              )
                val maxResMah = breakdownRows.maxOfOrNull { it.second }?.coerceAtLeast(10f) ?: 10f
                val topRes = breakdownRows.maxByOrNull { it.second }

                Column(
                  modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Slate800.copy(alpha = 0.72f))
                    .padding(10.dp),
                  verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                  Text(
                    text = "Потребление по ресурсам (ёмкость ~${capMah.toInt()} мА·ч):",
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                  )
                  breakdownRows.forEach { (label, mah, barColor) ->
                    val resPctHr = (mah / capMah) * 100f
                    val frac = (mah / maxResMah).coerceIn(0.02f, 1f)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                      Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                      ) {
                        Text(
                          text = label,
                          color = Slate200,
                          fontSize = 10.5.sp,
                          modifier = Modifier.weight(1f)
                        )
                        Text(
                          text = "${mah.toInt()} мА (${"%.2f".format(java.util.Locale.US, resPctHr)}%/ч)",
                          color = if (mah >= 30f) barColor else Slate200,
                          fontSize = 10.5.sp,
                          fontWeight = FontWeight.SemiBold
                        )
                      }
                      Box(
                        modifier = Modifier
                          .fillMaxWidth()
                          .height(4.dp)
                          .clip(RoundedCornerShape(3.dp))
                          .background(Slate900)
                      ) {
                        Box(
                          modifier = Modifier
                            .fillMaxWidth(if (mah <= 0.1f) 0f else frac)
                            .height(4.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(barColor.copy(alpha = 0.85f))
                        )
                      }
                    }
                  }
                  if (topRes != null && topRes.second > 0.5f) {
                    Text(
                      text = "Главный потребитель сейчас: ${topRes.first} (${topRes.second.toInt()} мА). История расхода также сохраняется в журнале диагностики (РАСХОД_ЭНЕРГИИ).",
                      color = EmeraldShieldLight,
                      fontSize = 10.sp,
                      lineHeight = 13.5.sp
                    )
                  }
                }
              }
            }
          }
        }
      }

    // REAL-TIME TAMPER & LOCK HEALTH WARNING BANNER
    if (hasChildren && currentChild != null && activeChildPerms != null) {
      val waitingForUnlockAfterReboot = activeChildPerms.waitingForFirstUnlock
      val authLockTs = com.example.data.cloud.RealtimeCloudRelay.getAuthoritativeLock(currentChild.id)?.second ?: 0L
      val lockBypassSuspected = com.example.data.cloud.RealtimeCloudRelay.shouldShowLockBypassWarning(
        waitingForUnlockAfterReboot = waitingForUnlockAfterReboot,
        isLocked = isLocked,
        childIsOnline = childIsOnline,
        actualLockActive = activeChildPerms.actualLockActive,
        inLockToggleGrace = com.example.data.cloud.RealtimeCloudRelay.isInLockToggleGrace(currentChild.id),
        permsUpdatedAtMs = activeChildPerms.updatedAtMs,
        authoritativeLockUpdatedAtMs = authLockTs
      )
      val missingCriticalPerms = if (waitingForUnlockAfterReboot) {
        emptyList()
      } else {
        buildList {
          if (!activeChildPerms.a11y) add("Спец. возможности (Accessibility)")
          if (!activeChildPerms.overlay) add("Поверх всех окон")
          if (!activeChildPerms.deviceAdmin) add("Администратор устройства")
          if (!activeChildPerms.usageStats) add("Статистика приложений")
        }
      }
      if (waitingForUnlockAfterReboot) {
        item {
          Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF102235)),
            border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.45f)),
            modifier = Modifier.fillMaxWidth()
          ) {
            Row(
              modifier = Modifier.padding(14.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
              Icon(
                imageVector = Icons.Default.Lock,
                contentDescription = null,
                tint = Color(0xFF38BDF8),
                modifier = Modifier.size(20.dp)
              )
              Text(
                text = "Телефон ребёнка перезагружен и ждёт первой разблокировки экрана. Все разрешения в норме — службы защиты запустятся автоматически после ввода пароля экрана.",
                color = Color(0xFFDCEEFF),
                fontSize = 12.sp,
                lineHeight = 16.sp
              )
            }
          }
        }
      } else if (lockBypassSuspected || missingCriticalPerms.isNotEmpty()) {
        item {
          Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF2C1018)),
            border = androidx.compose.foundation.BorderStroke(1.5.dp, RoseLock),
            modifier = Modifier
              .fillMaxWidth()
              .testTag("lock_tamper_warning_banner")
          ) {
            Column(
              modifier = Modifier.padding(14.dp),
              verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                Icon(
                  imageVector = Icons.Default.Warning,
                  contentDescription = null,
                  tint = RoseLock,
                  modifier = Modifier.size(22.dp)
                )
                Text(
                  text = if (lockBypassSuspected) {
                    "⚠️ ЗАМОК НЕ АКТИВЕН НА ЭКРАНЕ РЕБЁНКА!"
                  } else {
                    "⚠️ У РЕБЁНКА ОТКЛЮЧЕНЫ РАЗРЕШЕНИЯ ЗАЩИТЫ"
                  },
                  color = Color(0xFFFFB4C2),
                  fontSize = 13.sp,
                  fontWeight = FontWeight.ExtraBold
                )
              }
              Text(
                text = buildString {
                  if (lockBypassSuspected) {
                    append("Устройство числится в блоке, но экран ребёнка сейчас не перекрыт замком. ")
                  }
                  if (missingCriticalPerms.isNotEmpty()) {
                    append("Отключено: ${missingCriticalPerms.joinToString(", ")}. ")
                  }
                  if (!activeChildPerms.a11y && activeChildPerms.isXiaomi) {
                    append(
                      if (activeChildPerms.a11yStuckInSystem) {
                        "Xiaomi/MIUI перевёл «Спец. возможности» в сбой — на телефоне ребёнка включён Щит анти-обхода. Для автоматического восстановления без участия человека выполните 1 раз fix_xiaomi_accessibility_forever.bat с ПК."
                      } else {
                        "Xiaomi/MIUI сбросил «Спец. возможности» после перезагрузки — Щит анти-обхода уже перекрыл доступ к играм до повторного включения тумблера. Для вечной защиты от сброса Xiaomi запустите 1 раз fix_xiaomi_accessibility_forever.bat с ПК."
                      }
                    )
                  } else if (missingCriticalPerms.isNotEmpty()) {
                    append("Включён резервный сторож, но для полной защиты восстановите отключённые разрешения.")
                  }
                },
                color = Color.White,
                fontSize = 12.sp,
                lineHeight = 16.sp
              )
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                if (isLocked) {
                  Button(
                    onClick = {
                      val cid = currentChild.id
                      val pCode = currentChild.pairingCode
                      pingScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        com.example.data.cloud.DirectP2pSocketEngine.ensureConnectedAndWake()
                        com.example.data.cloud.RealtimeCloudRelay.publishAuthoritativeLock(cid, true)
                        com.example.data.cloud.RealtimeCloudRelay.publishRemoteCommand(cid, "LOCK", "RE_ENFORCE")
                        com.example.data.cloud.RealtimeCloudRelay.publishAuthoritativeParentPolicy(cid)
                        if (pCode.length >= 6) {
                          com.example.data.cloud.FirestoreCloudBridge.publishParentLockStateSync(localContext, pCode, true)
                          com.example.data.cloud.FirestoreCloudBridge.enqueueParentCommand(localContext, cid, pCode, "LOCK", "RE_ENFORCE")
                        }
                      }
                      android.widget.Toast.makeText(
                        localContext,
                        "🔒 Повторная команда блокировки отправлена ребёнку",
                        android.widget.Toast.LENGTH_SHORT
                      ).show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = RoseLock, contentColor = Color.White),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f).height(38.dp)
                  ) {
                    Text("🔒 Повторить замок", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                  }
                }
                OutlinedButton(
                  onClick = {
                    val cid = currentChild.id
                    val pCode = currentChild.pairingCode
                    pingScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                      com.example.data.cloud.DirectP2pSocketEngine.ensureConnectedAndWake()
                      com.example.data.cloud.RealtimeCloudRelay.publishRemoteCommand(cid, "PING", "CHECK")
                      if (pCode.length >= 6) {
                        com.example.data.cloud.FirestoreCloudBridge.enqueueParentCommand(localContext, cid, pCode, "PING", "CHECK")
                      }
                    }
                  },
                  shape = RoundedCornerShape(10.dp),
                  border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFFFB4C2).copy(alpha = 0.6f)),
                  modifier = Modifier.weight(1f).height(38.dp)
                ) {
                  Text("🔄 Проверить сейчас", color = Color(0xFFFFB4C2), fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                }
              }
            }
          }
        }
      }
    }

    // MULTI-CHILD SELECTOR ROW
    item {
      MultiChildSelector(
        children = children,
        activeChildId = currentChild?.id,
        onSelectChild = onSelectChild,
        onShowPairingCode = { selectedPairingChild = it },
        onDeleteChild = onDeleteChild,
        onAddChildClick = {
          addChildInitialConnectMode = false
          isAddChildDialogVisible = true
        },
        onConnectExistingChildClick = {
          addChildInitialConnectMode = true
          isAddChildDialogVisible = true
        },
        onEditChildProfile = onEditChildProfile
      )
    }

    // COMMERCIAL 4-TILE QUICK ACTION DOCK (1-TAP ERGONOMIC PARENT CONTROLS)
    item {
      CommercialQuickActionDock(
        isLocked = isLocked,
        onOpenLiveScreen = { isLiveStreamVisible = true },
        onOpenMap = { onNavigateTab(ParentTab.LOCATION_MAP) },
        onToggleLock = onToggleRemoteLock,
        onLoudSignal = onSendLoudSignal,
        isSirenActive = isSirenActive
      )
    }

    // COMMERCIAL BENTO KPI SUMMARY GRID
    item {
      val effectiveAddr = currentChild?.lastLocationAddress?.takeIf {
        it.isNotBlank() && !com.example.location.LiveLocationTracker.isStaleOrDemoAddress(it)
      } ?: "Ожидание GPS от телефона ребёнка..."
      CommercialKpiBentoGrid(
        usedMinutes = usedMinutes,
        dailyLimit = dailyLimit,
        blockedAppsCount = blockedAppsCount,
        totalAppsCount = apps.size,
        locationAddress = effectiveAddr,
        batteryPercent = currentChild?.batteryLevel ?: -1,
        appEnergyPercent = childEnergyPercent,
        onScreenTimeClick = { onNavigateTab(ParentTab.SCREEN_TIME) },
        onAppsClick = { onNavigateTab(ParentTab.APPS) },
        onMapClick = { onNavigateTab(ParentTab.LOCATION_MAP) }
      )
    }

    // WINDOWS PC REMOTE CONTROL CARD (HOSTS BLOCKER V5 INTEGRATION + LIVE DESKTOP STREAM)
    item {
      val pcState by com.example.data.pc.PcBlockerClient.state.collectAsState()
      val enabledRules = pcState.entries.count { it.enabled }
      // Живой кадр с ПК (поток включается только пока дашборд на экране и приложение активно).
      val pcLiveFrame by com.example.data.pc.PcBlockerClient.liveFrame.collectAsState()
      var pcLiveBitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
      androidx.compose.runtime.LaunchedEffect(pcState.screenBase64) {
        val raw = pcState.screenBase64
        pcLiveBitmap = if (raw.isBlank()) null else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
          try {
            val bytes = android.util.Base64.decode(raw, android.util.Base64.DEFAULT)
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
          } catch (_: Exception) {
            null
          }
        }
      }
      // Превью на дашборде НЕ запускает поток: кадры с ПК идут только когда открыт
      // экран ПК («💻 ПК»). Здесь показываем последний полученный кадр/снимок.
      val activePcWin = pcState.activeWindows.firstOrNull()
      val dashboardPcBitmap = pcLiveFrame?.bitmap ?: pcLiveBitmap

      Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Slate900),
        border = androidx.compose.foundation.BorderStroke(
          1.5.dp,
          if (pcState.fullLock.blocked) RoseLock else if (pcState.isOnline) EmeraldShield else CyanLight.copy(alpha = 0.65f)
        ),
        modifier = Modifier
          .fillMaxWidth()
          .clickable { onNavigateTab(ParentTab.PC_CONTROL) }
          .testTag("dashboard_pc_control_card")
      ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp),
              modifier = Modifier.weight(1f)
            ) {
              Box(
                modifier = Modifier
                  .size(42.dp)
                  .clip(CircleShape)
                  .background(if (pcState.fullLock.blocked) RoseContainer else CyanContainer),
                contentAlignment = Alignment.Center
              ) {
                Icon(
                  imageVector = Icons.Default.Computer,
                  contentDescription = null,
                  tint = if (pcState.fullLock.blocked) RoseLock else CyanLight,
                  modifier = Modifier.size(22.dp)
                )
              }
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "💻 Компьютер ребёнка (Windows ПК)",
                  color = Color.White,
                  fontSize = 15.sp,
                  fontWeight = FontWeight.ExtraBold,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
                Text(
                  text = "${pcState.transportLabel} • Активно правил: $enabledRules из ${pcState.entries.size}",
                  color = if (pcState.isOnline) EmeraldShieldLight else Slate400,
                  fontSize = 11.sp,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
            }
          }

          // Live PC Desktop Screen Preview or Static Window Bar directly on Main Dashboard
          if (dashboardPcBitmap != null) {
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .height(160.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.Black)
                .clickable { onNavigateTab(ParentTab.PC_CONTROL) }
            ) {
              androidx.compose.foundation.Image(
                bitmap = dashboardPcBitmap.asImageBitmap(),
                contentDescription = "Живой экран ПК ребёнка",
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
              )
              Box(
                modifier = Modifier
                  .align(Alignment.TopStart)
                  .padding(8.dp)
                  .clip(RoundedCornerShape(6.dp))
                  .background(Color(0xCC0F172A))
                  .padding(horizontal = 8.dp, vertical = 4.dp)
              ) {
                Text(
                  text = if (pcLiveFrame != null && System.currentTimeMillis() - pcLiveFrame!!.timestampMs < 5_000L) {
                    "🟢 ЖИВОЙ ЭКРАН ПК"
                  } else {
                    "🖥 ПОСЛЕДНИЙ КАДР ЭКРАНА ПК"
                  },
                  color = EmeraldShieldLight,
                  fontSize = 10.sp,
                  fontWeight = FontWeight.Bold,
                  maxLines = 1
                )
              }
              Box(
                modifier = Modifier
                  .align(Alignment.BottomStart)
                  .fillMaxWidth()
                  .height(28.dp)
                  .background(Color(0xCC090D16))
                  .padding(horizontal = 10.dp),
                contentAlignment = Alignment.CenterStart
              ) {
                Text(
                  text = if (activePcWin != null && activePcWin.title.isNotBlank()) {
                    "Окно: ${activePcWin.title} (${activePcWin.proc})"
                  } else {
                    "Экран рабочего стола активен"
                  },
                  color = Color.White,
                  fontSize = 11.sp,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
            }
          } else {
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .height(38.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Slate800)
                .padding(horizontal = 12.dp),
              contentAlignment = Alignment.CenterStart
            ) {
              Text(
                text = if (activePcWin != null && activePcWin.title.isNotBlank()) {
                  "🖥️ Открыто на ПК: ${activePcWin.title} (${activePcWin.proc})"
                } else {
                  "🖥️ Статус ПК: ожидание активного окна hosts_blocker.py..."
                },
                color = if (activePcWin != null && activePcWin.title.isNotBlank()) Color.White else Slate400,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
            }
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Button(
              onClick = {
                com.example.data.pc.PcBlockerClient.requestPcScreenshot()
                onNavigateTab(ParentTab.PC_CONTROL)
              },
              colors = ButtonDefaults.buttonColors(containerColor = CyanLight, contentColor = Color.Black),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier
                .weight(1.2f)
                .height(42.dp)
                .testTag("dashboard_open_pc_control_button")
            ) {
              Icon(Icons.Default.Computer, contentDescription = null, modifier = Modifier.size(16.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text("Пульт и Экран ПК", fontWeight = FontWeight.ExtraBold, fontSize = 12.sp, maxLines = 1)
            }

            OutlinedButton(
              onClick = {
                val acct = pcState.fullLock.childAccount.ifBlank { "User" }
                com.example.data.pc.PcBlockerClient.toggleFullPcLock(!pcState.fullLock.now, acct)
              },
              border = androidx.compose.foundation.BorderStroke(
                1.dp,
                if (pcState.fullLock.now) EmeraldShield else RoseLock
              ),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier
                .weight(1f)
                .height(42.dp)
                .testTag("dashboard_quick_lock_pc_button")
            ) {
              Icon(
                imageVector = if (pcState.fullLock.now) Icons.Default.LockOpen else Icons.Default.Lock,
                contentDescription = null,
                tint = if (pcState.fullLock.now) EmeraldShieldLight else RoseLock,
                modifier = Modifier.size(15.dp)
              )
              Spacer(modifier = Modifier.width(4.dp))
              Text(
                text = if (pcState.fullLock.now) "Разблок. ПК" else "Блок ПК",
                color = if (pcState.fullLock.now) EmeraldShieldLight else RoseLock,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp
              )
            }
          }
        }
      }
    }

    // RECHARTS 24-HOUR ACTIVITY CHART & OFFLINE STORE-AND-FORWARD HISTORY (ROOM + SQLITE)
    item {
      val context = androidx.compose.ui.platform.LocalContext.current
      val pcState by com.example.data.pc.PcBlockerClient.state.collectAsState()
      val syncStats by com.example.data.cloud.OfflineStoreAndForwardManager.syncStats.collectAsState()
      val dao = remember(context) {
        com.example.data.local.KidsGuardDatabase.getDatabase(context).kidsGuardDao()
      }
      val allOfflineLogs by dao.getAllOfflineActivityLogs().collectAsState(initial = emptyList())
      val todayIso = remember {
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
      }
      val childOfflineLogs = remember(allOfflineLogs, currentChild?.id, todayIso) {
        val cid = currentChild?.id ?: 0L
        val forChild = if (cid > 0L) allOfflineLogs.filter { it.childId == cid } else allOfflineLogs
        // Strict Per-Day Isolation: only show today's logs in the Today 24h chart
        forChild.filter { it.dateIso == todayIso }
      }
      val todayPcOfflineHistory = remember(pcState.offlineHistory, todayIso) {
        pcState.offlineHistory.filter { it.day == todayIso }
      }
      val lastSyncTimeFormatted = remember(syncStats.lastSyncTimestampMs) {
        if (syncStats.lastSyncTimestampMs > 0L) {
          java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(syncStats.lastSyncTimestampMs))
        } else null
      }
      val totalSyncedCount = syncStats.totalSyncedLogsOnParent + syncStats.totalSyncedLocationsOnParent + syncStats.totalSyncedScreenshotsOnParent

      com.example.ui.components.HourlyActivityRechartsCard(
        childName = if (hasChildren) childName else "Устройства",
        phoneApps = apps,
        offlineActivityLogs = childOfflineLogs,
        pcHourlyMinutes = pcState.hourlyUsageMinutes,
        pcOfflineHistory = todayPcOfflineHistory,
        syncedOfflineEventsCount = totalSyncedCount,
        lastOfflineSyncTime = lastSyncTimeFormatted,
        onRequestOfflineSyncNow = {
          val cid = currentChild?.id ?: 0L
          if (cid > 0L) {
            com.example.data.cloud.OfflineStoreAndForwardManager.requestImmediateOfflineSyncFromChild(cid)
            onSendCloudCommand(cid, "REQUEST_OFFLINE_SYNC", "")
          }
          com.example.data.pc.PcBlockerClient.requestSync()
          com.example.data.pc.PcBlockerClient.requestPcScreenshot()
        }
      )
    }

    // DIRECT P2P SOCKET & WEBSOCKET TRANSPORT CARD (БЕЗ ЗАВИСИМОСТИ ОТ FIREBASE)
    item {
      val p2pStatus by com.example.data.cloud.DirectP2pSocketEngine.status.collectAsState()
      var manualChildIp by androidx.compose.runtime.remember(p2pStatus.childLanIp) {
        androidx.compose.runtime.mutableStateOf(p2pStatus.childLanIp)
      }
      var showIpInput by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
      val hasChildTelemetry = (currentChild?.batteryLevel ?: -1) in 1..100

      Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Slate900),
        border = androidx.compose.foundation.BorderStroke(
          1.5.dp,
          if (p2pStatus.isLanSocketConnected) EmeraldShield else CyanLight.copy(alpha = 0.55f)
        ),
        modifier = Modifier
          .fillMaxWidth()
          .height(if (showIpInput) 216.dp else 156.dp)
          .testTag("direct_p2p_socket_card")
      ) {
        Column(
          modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
          verticalArrangement = Arrangement.SpaceBetween
        ) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .height(44.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp),
              modifier = Modifier.weight(1f)
            ) {
              Box(
                modifier = Modifier
                  .size(40.dp)
                  .clip(CircleShape)
                  .background(if (p2pStatus.isLanSocketConnected) EmeraldContainer else CyanContainer),
                contentAlignment = Alignment.Center
              ) {
                Icon(
                  imageVector = Icons.Default.Wifi,
                  contentDescription = null,
                  tint = if (p2pStatus.isLanSocketConnected) EmeraldShieldLight else CyanLight,
                  modifier = Modifier.size(20.dp)
                )
              }
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "Прямой P2P-Сокет • Без Firebase",
                  color = Color.White,
                  fontSize = 14.sp,
                  fontWeight = FontWeight.ExtraBold,
                  maxLines = 1,
                  softWrap = false,
                  overflow = TextOverflow.Ellipsis
                )
                Text(
                  text = if (p2pStatus.isLanSocketConnected) "Локальный LAN P2P активен" else "Защищенный TCP/P2P канал активен",
                  color = if (p2pStatus.isLanSocketConnected) EmeraldShieldLight else CyanLight,
                  fontSize = 11.sp,
                  fontWeight = FontWeight.SemiBold,
                  maxLines = 1,
                  softWrap = false,
                  overflow = TextOverflow.Ellipsis
                )
              }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Box(
              modifier = Modifier
                .width(88.dp)
                .height(30.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Slate800)
                .clickable { showIpInput = !showIpInput },
              contentAlignment = Alignment.Center
            ) {
              Text(
                text = if (showIpInput) "Скрыть IP" else "По IP (LAN)",
                color = CyanLight,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
              )
            }
          }

          Box(
            modifier = Modifier
              .fillMaxWidth()
              .height(72.dp)
              .clip(RoundedCornerShape(10.dp))
              .background(Slate950)
              .padding(horizontal = 10.dp, vertical = 8.dp),
            contentAlignment = Alignment.CenterStart
          ) {
            Text(
              text = if (hasChildTelemetry) {
                "✅ Прямой обмен данными с телефоном «$childName» активен (порт TCP ${p2pStatus.tcpPort}). Статический канал связи работает стабильно без скачков."
              } else {
                "⚠️ Ожидание телеметрии от телефона «$childName» по прямому P2P-сокету (v${com.example.BuildConfig.VERSION_NAME}). Статический буфер связи готов."
              },
              color = if (hasChildTelemetry) EmeraldShieldLight else AmberWarning,
              fontSize = 11.sp,
              lineHeight = 15.sp,
              maxLines = 3,
              overflow = TextOverflow.Ellipsis
            )
          }

          if (showIpInput) {
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
              androidx.compose.material3.OutlinedTextField(
                value = manualChildIp,
                onValueChange = { manualChildIp = it },
                placeholder = { Text("IP ребёнка (192.168.1.45)", fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                singleLine = true,
                modifier = Modifier
                  .weight(1f)
                  .height(50.dp)
              )
              Button(
                onClick = {
                  com.example.data.cloud.DirectP2pSocketEngine.connectToChildLanIp(manualChildIp)
                },
                colors = ButtonDefaults.buttonColors(containerColor = CyanLight, contentColor = Slate950),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                  .width(108.dp)
                  .height(44.dp)
              ) {
                Text("Подключить", fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
              }
            }
          }
        }
      }
    }

    // VPS / Cloudflare Relay настройка (скрыта по умолчанию, разворачивается кнопкой).
    item {
      var showVpsSetupPanel by rememberSaveable { mutableStateOf(false) }
      Button(
        onClick = { showVpsSetupPanel = !showVpsSetupPanel },
        colors = ButtonDefaults.buttonColors(containerColor = Slate800, contentColor = CyanLight),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth()
      ) {
        Text(
          if (showVpsSetupPanel) "Скрыть VPS" else "☁️ Настроить VPS / Cloudflare Релей",
          fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis
        )
      }
      androidx.compose.animation.AnimatedVisibility(visible = showVpsSetupPanel) {
        VpsRelaySetupPanel { enabled, host, port, password, roomCode ->
          currentChild?.let { child ->
            val payload = org.json.JSONObject().apply {
              put("enabled", enabled)
              put("host", host)
              put("port", port)
              put("password", password)
              put("roomCode", roomCode)
            }.toString()
            onSendCloudCommand(child.id, "CONFIGURE_VPS", payload)
          }
          showVpsSetupPanel = false
        }
      }
    }

    // ДИАГНОСТИКА И ЛОГИРОВАНИЕ (ВКЛ / ВЫКЛ У РОДИТЕЛЯ)
    item {
      val ctx = androidx.compose.ui.platform.LocalContext.current
      val isLoggingEnabled by com.example.util.DeviceControlDebugger.isLoggingEnabled.collectAsState()
      val debugLogs by com.example.util.DeviceControlDebugger.logs.collectAsState()
      val issuesCount = debugLogs.count { it.status == "ERROR" || it.status == "BLOCKED" || it.status == "WARNING" || it.status == "INTERCEPTED" }
      val latestLog = debugLogs.firstOrNull()

      Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Slate900),
        border = androidx.compose.foundation.BorderStroke(
          1.5.dp,
          if (isLoggingEnabled) EmeraldShield.copy(alpha = 0.65f) else Slate800
        ),
        modifier = Modifier
          .fillMaxWidth()
          .testTag("parent_diagnostic_logger_card")
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp),
              modifier = Modifier.weight(1f)
            ) {
              Box(
                modifier = Modifier
                  .size(40.dp)
                  .clip(CircleShape)
                  .background(if (isLoggingEnabled) EmeraldContainer else Slate800),
                contentAlignment = Alignment.Center
              ) {
                Icon(
                  imageVector = Icons.Default.Security,
                  contentDescription = null,
                  tint = if (isLoggingEnabled) EmeraldShieldLight else Slate400,
                  modifier = Modifier.size(20.dp)
                )
              }
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "Логирование и диагностика",
                  color = Color.White,
                  fontSize = 14.sp,
                  fontWeight = FontWeight.ExtraBold,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
                Text(
                  text = if (isLoggingEnabled) {
                    "🟢 ВКЛЮЧЕНО • Записей: ${debugLogs.size} (отсечено/сбоев: $issuesCount)"
                  } else {
                    "⚪ ВЫКЛЮЧЕНО • Включите для записи всех пакетов и команд"
                  },
                  color = if (isLoggingEnabled) EmeraldShieldLight else Slate400,
                  fontSize = 11.sp,
                  fontWeight = FontWeight.SemiBold,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
            }

            Switch(
              checked = isLoggingEnabled,
              onCheckedChange = { enabled ->
                com.example.util.DeviceControlDebugger.setLoggingEnabled(ctx, enabled)
                currentChild?.let { child ->
                  onSendCloudCommand(child.id, "SET_REMOTE_LOGGING", if (enabled) "ON" else "OFF")
                }
              },
              colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = EmeraldShield,
                uncheckedThumbColor = Slate400,
                uncheckedTrackColor = Slate800
              )
            )
          }

          Box(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(10.dp))
              .background(Slate950)
              .clickable { isDebugLogsDialogVisible = true }
              .padding(10.dp)
          ) {
            if (latestLog != null) {
              Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                  text = "Последнее событие: ${latestLog.action}",
                  color = CyanLight,
                  fontSize = 11.sp,
                  fontWeight = FontWeight.Bold,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
                Text(
                  text = latestLog.details,
                  color = Slate200,
                  fontSize = 10.5.sp,
                  maxLines = 2,
                  overflow = TextOverflow.Ellipsis
                )
              }
            } else {
              Text(
                text = "Журнал фиксирует все P2P-пакеты, команды блокировки, сирену, батарею, кадры экрана и логи с телефона ребёнка.",
                color = Slate400,
                fontSize = 11.sp,
                lineHeight = 15.sp
              )
            }
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            Button(
              onClick = { isDebugLogsDialogVisible = true },
              colors = ButtonDefaults.buttonColors(containerColor = CyanLight, contentColor = Slate950),
              shape = RoundedCornerShape(10.dp),
              contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp),
              modifier = Modifier.weight(1.1f).height(38.dp)
            ) {
              Text("📜 Лог (${debugLogs.size})", fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
            }
            OutlinedButton(
              onClick = {
                com.example.util.DeviceControlDebugger.logFullDeviceSnapshot(
                  context = ctx,
                  role = "РОДИТЕЛЬ",
                  childId = currentChild?.id ?: 1L,
                  triggerReason = "Запрос с главного экрана"
                )
                currentChild?.let { child ->
                  onSendCloudCommand(child.id, "REQUEST_DEBUG_LOGS", "1")
                }
                isDebugLogsDialogVisible = true
              },
              border = androidx.compose.foundation.BorderStroke(1.dp, CyanLight.copy(alpha = 0.5f)),
              shape = RoundedCornerShape(10.dp),
              contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp),
              modifier = Modifier.weight(1f).height(38.dp)
            ) {
              Text("📡 Срез ребёнка", color = CyanLight, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            OutlinedButton(
              onClick = {
                com.example.util.DeviceControlDebugger.clearLogs()
                currentChild?.let { child ->
                  onSendCloudCommand(child.id, "CLEAR_DEBUG_LOGS", "1")
                }
                android.widget.Toast.makeText(
                  ctx,
                  "Журнал очищен у Родителя + отправлена команда очистки Ребёнку",
                  android.widget.Toast.LENGTH_SHORT
                ).show()
              },
              border = androidx.compose.foundation.BorderStroke(1.dp, RoseLock.copy(alpha = 0.6f)),
              shape = RoundedCornerShape(10.dp),
              contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp),
              modifier = Modifier.weight(0.9f).height(38.dp)
            ) {
              Text("🗑️ Очистить оба", color = RoseLock, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
          }
        }
      }
    }

    // NETWORK MODE & MOBILE TRAFFIC CONTROL (ВКЛ/ОТКЛ WI-FI И МОБИЛЬНЫЙ ТРАФИК)
    item {
      val allowMobile = currentChild?.allowMobileData ?: false
      Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Slate900),
        border = androidx.compose.foundation.BorderStroke(
          1.5.dp,
          if (allowMobile) CyanLight.copy(alpha = 0.5f) else AmberWarning.copy(alpha = 0.6f)
        ),
        modifier = Modifier
          .fillMaxWidth()
          .height(362.dp)
          .testTag("network_mode_card")
      ) {
        Column(
          modifier = Modifier
            .fillMaxSize()
            .padding(18.dp),
          verticalArrangement = Arrangement.SpaceBetween
        ) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .height(46.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(10.dp),
              modifier = Modifier.weight(1f)
            ) {
              Box(
                modifier = Modifier
                  .size(44.dp)
                  .clip(CircleShape)
                  .background(if (allowMobile) CyanContainer else AmberWarning.copy(alpha = 0.2f)),
                contentAlignment = Alignment.Center
              ) {
                Icon(
                  imageVector = if (allowMobile) Icons.Default.SignalCellularAlt else Icons.Default.Wifi,
                  contentDescription = null,
                  tint = if (allowMobile) CyanLight else AmberWarning,
                  modifier = Modifier.size(24.dp)
                )
              }
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "Сетевой режим: $childName",
                  color = Color.White,
                  fontSize = 16.sp,
                  fontWeight = FontWeight.Bold,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
                Text(
                  text = if (allowMobile) "🟢 Wi-Fi + Мобильный интернет" else "🟡 Только Wi-Fi (экономия 0 МБ)",
                  color = if (allowMobile) EmeraldShieldLight else AmberWarning,
                  fontSize = 12.sp,
                  fontWeight = FontWeight.SemiBold,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
            }

            Switch(
              checked = allowMobile,
              onCheckedChange = {
                onToggleMobileData(currentChild?.id ?: 0L)
              },
              colors = SwitchDefaults.colors(
                checkedThumbColor = Color.Black,
                checkedTrackColor = CyanLight,
                uncheckedThumbColor = Slate400,
                uncheckedTrackColor = Slate800
              ),
              modifier = Modifier.testTag("toggle_mobile_network_switch")
            )
          }

          Spacer(modifier = Modifier.height(10.dp))

          // Big prominent direct action buttons
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            Button(
              onClick = {
                if (allowMobile) onToggleMobileData(currentChild?.id ?: 0L)
              },
              colors = ButtonDefaults.buttonColors(
                containerColor = if (!allowMobile) AmberWarning.copy(alpha = 0.25f) else Slate800,
                contentColor = if (!allowMobile) AmberWarning else Slate400
              ),
              shape = RoundedCornerShape(12.dp),
              border = if (!allowMobile) androidx.compose.foundation.BorderStroke(1.dp, AmberWarning) else null,
              contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp),
              modifier = Modifier
                .weight(1f)
                .height(42.dp)
                .testTag("select_wifi_only_button")
            ) {
              Icon(Icons.Default.Wifi, contentDescription = null, modifier = Modifier.size(15.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text(
                text = "Только Wi-Fi (0 МБ)",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
              )
            }

            Button(
              onClick = {
                if (!allowMobile) onToggleMobileData(currentChild?.id ?: 0L)
              },
              colors = ButtonDefaults.buttonColors(
                containerColor = if (allowMobile) CyanContainer else Slate800,
                contentColor = if (allowMobile) CyanLight else Slate400
              ),
              shape = RoundedCornerShape(12.dp),
              border = if (allowMobile) androidx.compose.foundation.BorderStroke(1.dp, CyanLight) else null,
              contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp),
              modifier = Modifier
                .weight(1f)
                .height(42.dp)
                .testTag("select_mobile_network_button")
            ) {
              Icon(Icons.Default.SignalCellularAlt, contentDescription = null, modifier = Modifier.size(15.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text(
                text = "Wi-Fi + 4G",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
              )
            }
          }

          Spacer(modifier = Modifier.height(10.dp))

          Box(
            modifier = Modifier
              .fillMaxWidth()
              .height(98.dp)
              .clip(RoundedCornerShape(12.dp))
              .background(if (allowMobile) Color(0xFF0F1E2E) else Color(0xFF261908))
              .padding(12.dp),
            contentAlignment = Alignment.CenterStart
          ) {
            Text(
              text = if (allowMobile) {
                "🌐 Мобильный интернет РАЗРЕШЕН: KidsGuard обменивается координатами и сообщениями в пути. Расход сотового тарифа всего ~18–35 КБ в час (менее 1 МБ за сутки)."
              } else {
                "💡 Режим «ТОЛЬКО WI-FI» АКТИВЕН: Мобильный интернет для KidsGuard отключен, трафик тарифа расходуется строго 0 КБ! Связь работает при подключении к домашнему или школьному Wi-Fi. Если предстоит выход на улицу, включите мобильный интернет заранее в зоне Wi-Fi!"
              },
              color = Slate200,
              fontSize = 12.sp,
              lineHeight = 16.sp,
              maxLines = 5,
              overflow = TextOverflow.Ellipsis
            )
          }

          Spacer(modifier = Modifier.height(10.dp))

          // 3 Stat tiles for traffic consumption per hour
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Card(
              colors = CardDefaults.cardColors(containerColor = Color(0xFF131D2D)),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier
                .weight(1f)
                .height(68.dp)
            ) {
              Column(
                modifier = Modifier
                  .fillMaxSize()
                  .padding(horizontal = 6.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
              ) {
                Text("В покое / Школа", fontSize = 10.sp, color = Slate400, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(modifier = Modifier.height(2.dp))
                Text("8–14 КБ/ч", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = EmeraldShieldLight, maxLines = 1)
                Text("~0.25 МБ/день", fontSize = 9.sp, color = Slate400, maxLines = 1)
              }
            }

            Card(
              colors = CardDefaults.cardColors(containerColor = Color(0xFF131D2D)),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier
                .weight(1f)
                .height(68.dp)
            ) {
              Column(
                modifier = Modifier
                  .fillMaxSize()
                  .padding(horizontal = 6.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
              ) {
                Text("На улице (GPS)", fontSize = 10.sp, color = Slate400, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(modifier = Modifier.height(2.dp))
                Text("18–35 КБ/ч", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = CyanLight, maxLines = 1)
                Text("~0.55 МБ/день", fontSize = 9.sp, color = Slate400, maxLines = 1)
              }
            }

            Card(
              colors = CardDefaults.cardColors(containerColor = Color(0xFF131D2D)),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier
                .weight(1f)
                .height(68.dp)
            ) {
              Column(
                modifier = Modifier
                  .fillMaxSize()
                  .padding(horizontal = 6.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
              ) {
                Text("Только Wi-Fi", fontSize = 10.sp, color = Slate400, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(modifier = Modifier.height(2.dp))
                Text("0 КБ/ч", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = AmberWarning, maxLines = 1)
                Text("0 МБ сотовой", fontSize = 9.sp, color = Slate400, maxLines = 1)
              }
            }
          }

          Spacer(modifier = Modifier.height(10.dp))

          OutlinedButton(
            onClick = { isTrafficDialogVisible = true },
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier
              .fillMaxWidth()
              .height(40.dp)
              .testTag("open_traffic_details_button")
          ) {
            Icon(Icons.Default.Info, contentDescription = null, modifier = Modifier.size(16.dp), tint = CyanLight)
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = "Детальный расчет расхода по протоколам",
              fontSize = 12.sp,
              color = CyanLight,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis
            )
          }
        }
      }
    }

    // DUAL GEOLOCATION CONTROL: GPS (SATELLITES) + MOBILE NETWORK & CELL TOWERS (WORKS WITHOUT GPS)
    item {
      val gpsEnabled = currentChild?.gpsTrackingEnabled == true
      val netLocEnabled = currentChild?.networkLocationEnabled ?: true
      val anyGeoEnabled = gpsEnabled || netLocEnabled
      Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = Slate900),
        border = androidx.compose.foundation.BorderStroke(
          1.5.dp,
          when {
            gpsEnabled && netLocEnabled -> EmeraldShield.copy(alpha = 0.65f)
            netLocEnabled -> CyanLight.copy(alpha = 0.6f)
            gpsEnabled -> EmeraldShield.copy(alpha = 0.55f)
            else -> AmberWarning.copy(alpha = 0.65f)
          }
        ),
        modifier = Modifier
          .fillMaxWidth()
          .testTag("gps_tracking_battery_card")
      ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
          ) {
            Box(
              modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(if (anyGeoEnabled) EmeraldContainer else AmberWarning.copy(alpha = 0.2f)),
              contentAlignment = Alignment.Center
            ) {
              Icon(
                imageVector = Icons.Default.LocationOn,
                contentDescription = null,
                tint = if (anyGeoEnabled) EmeraldShieldLight else AmberWarning,
                modifier = Modifier.size(22.dp)
              )
            }
            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = "Геолокация ребёнка (GPS и Сеть)",
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
              Text(
                text = when {
                  gpsEnabled && netLocEnabled -> "🟢 GPS + Мобильная сеть / Вышки (авто-переход)"
                  gpsEnabled -> "🛰️ Только спутники GPS"
                  netLocEnabled -> "📶 По мобильной сети и вышкам (без GPS)"
                  else -> "🌙 Оба режима выключены родителем"
                },
                color = when {
                  gpsEnabled -> EmeraldShieldLight
                  netLocEnabled -> CyanLight
                  else -> AmberWarning
                },
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
            }
          }

          // Кнопка 1: GPS (спутники) — независимый тумблер
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(14.dp))
              .background(if (gpsEnabled) Color(0xFF0D2722) else Color(0xFF151E30))
              .border(
                1.dp,
                if (gpsEnabled) EmeraldShield.copy(alpha = 0.65f) else Slate800,
                RoundedCornerShape(14.dp)
              )
              .clickable { onToggleGpsTracking(currentChild?.id ?: 0L) }
              .padding(horizontal = 12.dp, vertical = 8.dp)
              .testTag("enable_gps_tracking_button"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text(
                text = "🛰️ GPS (спутники)",
                color = if (gpsEnabled) EmeraldShieldLight else Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
              Text(
                text = if (gpsEnabled) "Точные координаты со спутников (эко-опрос)" else "Спутники выключены — экономия батареи",
                color = Slate400,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
            }
            Switch(
              checked = gpsEnabled,
              onCheckedChange = { onToggleGpsTracking(currentChild?.id ?: 0L) },
              colors = SwitchDefaults.colors(
                checkedThumbColor = Color.Black,
                checkedTrackColor = EmeraldShield,
                uncheckedThumbColor = Slate400,
                uncheckedTrackColor = Slate800
              ),
              modifier = Modifier.testTag("toggle_gps_tracking_switch")
            )
          }

          // Кнопка 2: Геолокация по мобильной сети и вышкам (работает БЕЗ GPS!)
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(14.dp))
              .background(if (netLocEnabled) Color(0xFF0C2236) else Color(0xFF151E30))
              .border(
                1.dp,
                if (netLocEnabled) CyanLight.copy(alpha = 0.65f) else Slate800,
                RoundedCornerShape(14.dp)
              )
              .clickable { onToggleNetworkLocation(currentChild?.id ?: 0L) }
              .padding(horizontal = 12.dp, vertical = 8.dp)
              .testTag("enable_network_location_button"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text(
                text = "📶 По мобильной сети и вышкам",
                color = if (netLocEnabled) CyanLight else Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
              Text(
                text = if (netLocEnabled) "Работает без GPS • оффлайн-буфер → Firebase" else "Определение по сотовым вышкам отключено",
                color = Slate400,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
            }
            Switch(
              checked = netLocEnabled,
              onCheckedChange = { onToggleNetworkLocation(currentChild?.id ?: 0L) },
              colors = SwitchDefaults.colors(
                checkedThumbColor = Color.Black,
                checkedTrackColor = CyanLight,
                uncheckedThumbColor = Slate400,
                uncheckedTrackColor = Slate800
              ),
              modifier = Modifier.testTag("toggle_network_location_switch")
            )
          }

          Box(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(12.dp))
              .background(
                when {
                  gpsEnabled && netLocEnabled -> Color(0xFF0D231E)
                  netLocEnabled -> Color(0xFF0C1E30)
                  gpsEnabled -> Color(0xFF0D231E)
                  else -> Color(0xFF261908)
                }
              )
              .padding(10.dp)
          ) {
            Text(
              text = when {
                gpsEnabled && netLocEnabled ->
                  "⚡ Оба режима включены: при видимых спутниках берутся точные GPS-координаты, а в помещении или без спутников телефон автоматически переключается на сотовые вышки и Wi-Fi. Без интернета маршрут копится в памяти и сразу загружается в Firebase при появлении сети."
                netLocEnabled ->
                  "📶 Активен экономичный режим «По сети и вышкам» (GPS выключен): телефон определяет маршрут по сотовым вышкам и Wi-Fi, сохраняет точки оффлайн без интернета и отправляет их в Firebase, как только появляется связь."
                gpsEnabled ->
                  "🛰️ Активен только спутниковый GPS: координаты определяются исключительно по спутникам (умный эко-опрос при смещении ≥ 15 м)."
                else ->
                  "🛑 Оба режима геолокации отключены родителем (расход батареи 0%). Включите «GPS» или «По мобильной сети и вышкам» в любой момент."
              },
              color = Slate200,
              fontSize = 11.sp,
              lineHeight = 15.sp
            )
          }
        }
      }
    }

    // ACTIVE APP LIVE MONITORING, SCREEN STREAM & SCREENSHOTS
    item {
      ActiveAppMonitoringCard(
        child = currentChild,
        apps = apps,
        onTakeScreenshot = {
          currentChild?.let { onTakeScreenshot(it.id) }
        },
        onOpenLiveStream = {
          isLiveStreamVisible = true
        },
        onViewScreenshots = {
          isScreenshotsViewerVisible = true
        }
      )
    }

    // 1. MASTER REMOTE LOCK BUTTON
    item {
      Card(
        modifier = Modifier
          .fillMaxWidth()
          .height(146.dp)
          .testTag("remote_lock_card"),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
          containerColor = if (isLocked) Color(0xFF2C131A) else Color(0xFF132238)
        ),
        border = androidx.compose.foundation.BorderStroke(
          1.5.dp,
          if (isLocked) RoseLock else CyanLight.copy(alpha = 0.5f)
        )
      ) {
        Column(
          modifier = Modifier
            .fillMaxSize()
            .padding(18.dp),
          verticalArrangement = Arrangement.SpaceBetween
        ) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .height(46.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
          ) {
            Box(
              modifier = Modifier
                .size(46.dp)
                .clip(CircleShape)
                .background(if (isLocked) RoseContainer else CyanContainer),
              contentAlignment = Alignment.Center
            ) {
              Icon(
                imageVector = if (isLocked) Icons.Default.Lock else Icons.Default.LockOpen,
                contentDescription = null,
                tint = if (isLocked) RoseLock else CyanLight,
                modifier = Modifier.size(24.dp)
              )
            }

            Column(modifier = Modifier.weight(1f)) {
              Text(
                text = if (isLocked) "Телефон «$childName» заблокирован" else "Удаленная блокировка телефона",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
              )
              Text(
                text = if (isLocked) "Все приложения и экран телефона выключены" else "Мгновенно приостановите работу телефона ребенка",
                color = Slate400,
                fontSize = 12.sp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
              )
            }
          }

          Button(
            onClick = onToggleRemoteLock,
            modifier = Modifier
              .fillMaxWidth()
              .height(48.dp)
              .testTag("toggle_remote_lock_button"),
            colors = ButtonDefaults.buttonColors(
              containerColor = if (isLocked) EmeraldShield else RoseLock,
              contentColor = if (isLocked) Color.Black else Color.White
            ),
            shape = RoundedCornerShape(14.dp)
          ) {
            Icon(
              imageVector = if (isLocked) Icons.Default.LockOpen else Icons.Default.Block,
              contentDescription = null
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
              text = if (isLocked) "РАЗБЛОКИРОВАТЬ ТЕЛЕФОН" else "ЗАБЛОКИРОВАТЬ ТЕЛЕФОН СЕЙЧАС",
              fontWeight = FontWeight.Bold,
              fontSize = 13.sp,
              maxLines = 1,
              softWrap = false,
              overflow = TextOverflow.Ellipsis
            )
          }
        }
      }
    }

    // COMMUNICATION WITH CHILD (ЧАТ И ЗВУКОВОЙ СИГНАЛ ВКЛ/ВЫКЛ)
    if (hasChildren && currentChild != null) {
      item {
        Card(
          shape = RoundedCornerShape(20.dp),
          colors = CardDefaults.cardColors(containerColor = Slate900),
          border = if (isSirenActive) androidx.compose.foundation.BorderStroke(1.5.dp, RoseLock) else null,
          modifier = Modifier
            .fillMaxWidth()
            .height(114.dp)
        ) {
          Column(
            modifier = Modifier
              .fillMaxSize()
              .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween
          ) {
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .height(26.dp),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
              ) {
                Icon(Icons.Default.Chat, contentDescription = null, tint = CyanLight)
                Text(
                  text = "Связь с «$childName»",
                  color = Color.White,
                  fontSize = 15.sp,
                  fontWeight = FontWeight.Bold,
                  maxLines = 1,
                  softWrap = false,
                  overflow = TextOverflow.Ellipsis
                )
              }
              Text(
                text = if (isSirenActive) "🔊 СИРЕНА АКТИВНА" else "Защищено",
                color = if (isSirenActive) RoseLock else EmeraldShield,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false
              )
            }

            Row(
              modifier = Modifier
                .fillMaxWidth()
                .height(44.dp),
              horizontalArrangement = Arrangement.spacedBy(10.dp),
              verticalAlignment = Alignment.CenterVertically
            ) {
              Button(
                onClick = { onNavigateTab(ParentTab.CHAT) },
                colors = ButtonDefaults.buttonColors(containerColor = CyanContainer, contentColor = CyanLight),
                shape = RoundedCornerShape(12.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier
                  .weight(1f)
                  .height(44.dp)
                  .testTag("open_child_chat_button")
              ) {
                Icon(Icons.Default.Chat, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                  text = "Открыть чат",
                  fontSize = 12.sp,
                  fontWeight = FontWeight.Bold,
                  maxLines = 1,
                  softWrap = false,
                  overflow = TextOverflow.Ellipsis
                )
              }

              Button(
                onClick = onSendLoudSignal,
                colors = ButtonDefaults.buttonColors(
                  containerColor = if (isSirenActive) RoseLock else Color(0xFF3B1E08),
                  contentColor = if (isSirenActive) Color.White else AmberWarning
                ),
                shape = RoundedCornerShape(12.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier
                  .weight(1f)
                  .height(44.dp)
                  .testTag("send_siren_button")
              ) {
                Icon(Icons.Default.VolumeUp, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                  text = if (isSirenActive) "Выкл. сирену" else "Сирена ВКЛ",
                  fontSize = 12.sp,
                  fontWeight = FontWeight.Bold,
                  maxLines = 1,
                  softWrap = false,
                  overflow = TextOverflow.Ellipsis
                )
              }
            }
          }
        }
      }

      // REMOTE SILENT CORE ENGINE UPDATE CARD (ОБОЛОЧКА HOST SHELL + ГОРЯЧЕЕ ОБНОВЛЕНИЕ ЯДРА БЕЗ УСТАНОВКИ APK)
      item {
        val localCtx = androidx.compose.ui.platform.LocalContext.current
        // Сравниваем версии установленных APK, а не «горячего ядра»: иначе при старом
        // APK карточка писала «актуально», и обновление ребёнку не предлагалось.
        val latestVer = com.example.BuildConfig.VERSION_NAME
        val rawChildVer = com.example.data.cloud.RealtimeCloudRelay.normalizeAppVersion(currentChild?.appVersion)
        val displayVersion = rawChildVer
        val isChildUpToDate = com.example.util.ApkUpdateInstaller.compareVersions(displayVersion, latestVer) >= 0 ||
          com.example.util.ApkUpdateInstaller.isSameVersion(displayVersion, latestVer)
        val isUpdatePendingOnChild = (currentChild?.updatePending == true && !isChildUpToDate) || isRemoteUpdating

        Card(
          shape = RoundedCornerShape(20.dp),
          colors = CardDefaults.cardColors(containerColor = Slate900),
          border = androidx.compose.foundation.BorderStroke(
            1.dp,
            when {
              isUpdatePendingOnChild -> CyanLight.copy(alpha = 0.75f)
              isChildUpToDate -> EmeraldShield.copy(alpha = 0.45f)
              else -> AmberWarning.copy(alpha = 0.65f)
            }
          ),
          modifier = Modifier.fillMaxWidth()
        ) {
          Column(modifier = Modifier.padding(16.dp)) {
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .height(44.dp),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
              ) {
                Icon(
                  Icons.Default.SystemUpdate,
                  contentDescription = null,
                  tint = when {
                    isUpdatePendingOnChild -> CyanLight
                    isChildUpToDate -> EmeraldShieldLight
                    else -> AmberWarning
                  }
                )
                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = "Оболочка + Ядро (Hot-Swap)",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                  )
                  Text(
                    text = when {
                      isUpdatePendingOnChild -> "⏳ Обновление приложения: v$displayVersion → v$latestVer"
                      isChildUpToDate -> "APK у ребёнка актуален (v$latestVer)"
                      else -> "У ребёнка APK v$displayVersion — доступно v$latestVer"
                    },
                    color = when {
                      isUpdatePendingOnChild -> CyanLight
                      isChildUpToDate -> EmeraldShieldLight
                      else -> AmberWarning
                    },
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                  )
                }
              }

              Spacer(modifier = Modifier.width(8.dp))

              Box(
                modifier = Modifier
                  .width(114.dp)
                  .height(28.dp)
                  .clip(RoundedCornerShape(6.dp))
                  .background(
                    when {
                      isUpdatePendingOnChild -> CyanContainer
                      isChildUpToDate -> EmeraldContainer
                      else -> Color(0xFF3B1E08)
                    }
                  ),
                contentAlignment = Alignment.Center
              ) {
                Text(
                  text = when {
                    isUpdatePendingOnChild -> "⏳ ЗАМЕНА..."
                    isChildUpToDate -> "✓ АКТУАЛЬНО"
                    else -> "ОБНОВИТЬ ЯДРО"
                  },
                  color = when {
                    isUpdatePendingOnChild -> CyanLight
                    isChildUpToDate -> EmeraldShieldLight
                    else -> AmberWarning
                  },
                  fontSize = 10.sp,
                  fontWeight = FontWeight.Bold,
                  maxLines = 1,
                  softWrap = false,
                  overflow = TextOverflow.Ellipsis
                )
              }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Version comparison badge strip
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Slate950)
                .padding(horizontal = 12.dp),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically
            ) {
              Column {
                Text("Ядро у ребёнка", color = Slate400, fontSize = 10.sp, maxLines = 1)
                Text(
                  text = "v$displayVersion",
                  color = if (isChildUpToDate) EmeraldShieldLight else AmberWarning,
                  fontWeight = FontWeight.ExtraBold,
                  fontSize = 14.sp,
                  maxLines = 1
                )
              }
              Text(
                text = when {
                  isUpdatePendingOnChild -> "───► Замена ядра... ───►"
                  isChildUpToDate -> "══ Совпадает ══"
                  else -> "───► Hot-Core ───►"
                },
                color = if (isChildUpToDate) EmeraldShieldLight else CyanLight,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
              )
              Column(horizontalAlignment = Alignment.End) {
                Text(
                  text = "Версия у родителя",
                  color = Slate400,
                  fontSize = 10.sp,
                  maxLines = 1
                )
                Text(
                  text = "v$latestVer",
                  color = EmeraldShieldLight,
                  fontWeight = FontWeight.ExtraBold,
                  fontSize = 14.sp,
                  maxLines = 1
                )
              }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Static-height description box so switching states never shifts buttons
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .height(80.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Slate950)
                .padding(horizontal = 10.dp, vertical = 8.dp),
              contentAlignment = Alignment.CenterStart
            ) {
              Text(
                text = when {
                  isChildUpToDate -> "✓ Архитектура 2-в-1 (Оболочка + Ядро): оболочка устанавливается на телефон ребёнка 1 раз, а ядро (v$latestVer, Build ${com.example.BuildConfig.VERSION_CODE}) заменяется внутри памяти приложения без системного окна «Обновить?» и без разрешений."
                  isUpdatePendingOnChild -> "⏳ Идёт горячая замена ядра: телефон ребёнка скачивает модуль ядра v$latestVer в закрытую внутреннюю память и подменяет его на лету через DexClassLoader без вызова установщика Android и без запроса разрешений."
                  else -> "У ребёнка ядро v$displayVersion (у вас — v$latestVer). Нажмите кнопку ниже: оболочка на телефоне ребёнка незаметно скачает только новое ядро и заменит его в памяти без всплывающего окна разрешения на обновление."
                },
                color = Slate200,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis
              )
            }

            Spacer(modifier = Modifier.height(10.dp))

            if (isChildUpToDate) {
              OutlinedButton(
                onClick = { currentChild?.let { onTriggerSilentUpdate(it.id) } },
                enabled = !isRemoteUpdating && currentChild != null,
                shape = RoundedCornerShape(12.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, CyanLight.copy(alpha = 0.5f)),
                modifier = Modifier
                  .fillMaxWidth()
                  .height(44.dp)
                  .testTag("trigger_silent_update_button")
              ) {
                if (isRemoteUpdating) {
                  CircularProgressIndicator(modifier = Modifier.size(16.dp), color = CyanLight, strokeWidth = 2.dp)
                  Spacer(modifier = Modifier.width(8.dp))
                  Text("Горячая замена ядра v$latestVer у ребёнка...", fontSize = 12.sp, color = CyanLight, maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else {
                  Icon(Icons.Default.SystemUpdate, contentDescription = null, modifier = Modifier.size(16.dp), tint = CyanLight)
                  Spacer(modifier = Modifier.width(6.dp))
                  Text(
                    text = "Принудительно перезаписать ядро v$latestVer у ребёнка",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = CyanLight,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                  )
                }
              }
            } else {
              Button(
                onClick = { currentChild?.let { onTriggerSilentUpdate(it.id) } },
                enabled = !isRemoteUpdating && currentChild != null,
                colors = ButtonDefaults.buttonColors(
                  containerColor = CyanLight,
                  contentColor = Color.Black,
                  disabledContainerColor = Slate800,
                  disabledContentColor = Slate400
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                  .fillMaxWidth()
                  .height(44.dp)
                  .testTag("trigger_silent_update_button")
              ) {
                if (isRemoteUpdating) {
                  CircularProgressIndicator(modifier = Modifier.size(16.dp), color = CyanLight, strokeWidth = 2.dp)
                  Spacer(modifier = Modifier.width(8.dp))
                  Text("Горячая замена ядра v$latestVer у ребёнка...", fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else {
                  Icon(Icons.Default.SystemUpdate, contentDescription = null, modifier = Modifier.size(16.dp))
                  Spacer(modifier = Modifier.width(6.dp))
                  Text(
                    text = if (isUpdatePendingOnChild) {
                      "Повторить замену ядра: v$displayVersion → v$latestVer"
                    } else {
                      "Обновить ядро у ребёнка (без окон): v$displayVersion → v$latestVer"
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                  )
                }
              }
            }

            Spacer(modifier = Modifier.height(10.dp))
            val localCtx = androidx.compose.ui.platform.LocalContext.current
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalAlignment = Alignment.CenterVertically
            ) {
              OutlinedButton(
                onClick = {
                  com.example.util.ApkUpdateInstaller.downloadAndInstallLatestApk(localCtx)
                },
                shape = RoundedCornerShape(10.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier
                  .weight(1f)
                  .height(40.dp)
              ) {
                Text(
                  text = "Скачать APK v$latestVer",
                  fontSize = 11.sp,
                  color = CyanLight,
                  fontWeight = FontWeight.Bold,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
              OutlinedButton(
                onClick = {
                  val clipboard = localCtx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                  val apkUrl = com.example.util.ApkUpdateInstaller.SHARED_APK_URL
                  clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("KidsGuard APK", apkUrl))
                  android.widget.Toast.makeText(localCtx, "Ссылка на APK скопирована: $apkUrl", android.widget.Toast.LENGTH_LONG).show()
                },
                shape = RoundedCornerShape(10.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier
                  .weight(1f)
                  .height(40.dp)
              ) {
                Text(
                  text = "Скопировать ссылку",
                  fontSize = 11.sp,
                  color = Slate200,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalAlignment = Alignment.CenterVertically
            ) {
              OutlinedButton(
                onClick = {
                  com.example.util.ApkUpdateInstaller.saveAndShareInstalledApk(localCtx)
                },
                shape = RoundedCornerShape(10.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, EmeraldShield.copy(alpha = 0.6f)),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier
                  .weight(1f)
                  .height(40.dp)
              ) {
                Text(
                  text = "📤 Поделиться APK (файл)",
                  fontSize = 11.sp,
                  color = EmeraldShieldLight,
                  fontWeight = FontWeight.Bold,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
              OutlinedButton(
                onClick = {
                  com.example.util.ApkUpdateInstaller.saveAndShareBundledHostsBlocker(localCtx)
                },
                shape = RoundedCornerShape(10.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, CyanLight.copy(alpha = 0.5f)),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier
                  .weight(1f)
                  .height(40.dp)
              ) {
                Text(
                  text = "💻 Файл hosts_blocker.py",
                  fontSize = 11.sp,
                  color = CyanLight,
                  fontWeight = FontWeight.Bold,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
            }
          }
        }
      }
    }

    // 2. INTERACTIVE SCREEN TIME MANAGEMENT PANEL (Daily Limit Setter + Real-Time Remaining Countdown)
    item {
      var sliderLimitMins by androidx.compose.runtime.remember(dailyLimit) {
        androidx.compose.runtime.mutableFloatStateOf(dailyLimit.coerceIn(30, 360).toFloat())
      }
      val effectiveDailyLimit = sliderLimitMins.toInt().coerceAtLeast(15)
      val liveRemainingMins = (effectiveDailyLimit - usedMinutes).coerceAtLeast(0)
      val liveSecondsCountdown = 0

      Card(
        modifier = Modifier
          .fillMaxWidth()
          .testTag("screen_time_card"),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = Slate900),
        border = androidx.compose.foundation.BorderStroke(
          1.2.dp,
          if (liveRemainingMins <= 15) AmberWarning.copy(alpha = 0.65f) else CyanLight.copy(alpha = 0.45f)
        )
      ) {
        Column(modifier = Modifier.padding(16.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              modifier = Modifier.weight(1f)
            ) {
              Icon(Icons.Default.Timer, contentDescription = null, tint = CyanLight)
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "Контроль времени: $childName",
                  color = Color.White,
                  fontSize = 15.sp,
                  fontWeight = FontWeight.ExtraBold,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
                Text(
                  text = "Ежедневный лимит и остаток LIVE",
                  color = Slate400,
                  fontSize = 11.sp,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Box(
              modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(CyanContainer)
                .clickable { onNavigateTab(ParentTab.SCREEN_TIME) }
                .padding(horizontal = 8.dp, vertical = 5.dp)
            ) {
              Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("Расписание", color = CyanLight, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Icon(
                  Icons.AutoMirrored.Filled.ArrowForward,
                  contentDescription = null,
                  tint = CyanLight,
                  modifier = Modifier.size(12.dp)
                )
              }
            }
          }

          Spacer(modifier = Modifier.height(12.dp))

          // Real-Time Remaining Time Banner
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(14.dp))
              .background(Color(0xFF121E31))
              .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Column(modifier = Modifier.weight(1f)) {
              Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                  modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (liveRemainingMins > 0 && !isLocked) EmeraldShield else RoseLock)
                )
                Text(
                  text = "ОСТАЛОСЬ ВРЕМЕНИ (LIVE)",
                  color = Slate400,
                  fontSize = 10.sp,
                  fontWeight = FontWeight.ExtraBold,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
              Spacer(modifier = Modifier.height(2.dp))
              Text(
                text = if (liveRemainingMins > 0) {
                  "%02d:%02d:%02d".format(
                    (liveRemainingMins - 1).coerceAtLeast(0) / 60,
                    (liveRemainingMins - 1).coerceAtLeast(0) % 60,
                    if (isLocked) 0 else liveSecondsCountdown
                  )
                } else {
                  "00:00:00 (Исчерпан)"
                },
                color = if (liveRemainingMins <= 15) AmberWarning else EmeraldShieldLight,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 22.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
              )
            }

            Spacer(modifier = Modifier.width(8.dp))

            Column(horizontalAlignment = Alignment.End) {
              Text(
                text = "Потрачено сегодня",
                color = Slate400,
                fontSize = 10.sp,
                maxLines = 1
              )
              Text(
                text = "${usedMinutes / 60} ч ${usedMinutes % 60} мин",
                fontSize = 15.sp,
                fontWeight = FontWeight.ExtraBold,
                color = Color.White,
                maxLines = 1
              )
              Text(
                text = "Лимит: ${effectiveDailyLimit / 60} ч ${effectiveDailyLimit % 60} мин",
                color = CyanLight,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
              )
            }
          }

          Spacer(modifier = Modifier.height(10.dp))

          val progress = (usedMinutes.toFloat() / effectiveDailyLimit.coerceAtLeast(1)).coerceIn(0f, 1f)
          LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier
              .fillMaxWidth()
              .height(8.dp)
              .clip(RoundedCornerShape(4.dp)),
            color = if (progress >= 1f) RoseLock else if (progress >= 0.8f) AmberWarning else CyanLight,
            trackColor = Slate800
          )

          Spacer(modifier = Modifier.height(12.dp))

          // Interactive Daily Screen Time Limit Slider + Presets
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
          ) {
            Text(
              text = "Дневной лимит:",
              color = Slate200,
              fontSize = 12.sp,
              fontWeight = FontWeight.Bold,
              maxLines = 1
            )
            Text(
              text = "${effectiveDailyLimit / 60} ч ${effectiveDailyLimit % 60} мин ($effectiveDailyLimit мин)",
              color = CyanLight,
              fontSize = 12.sp,
              fontWeight = FontWeight.ExtraBold,
              maxLines = 1
            )
          }

          androidx.compose.material3.Slider(
            value = sliderLimitMins.coerceIn(30f, 360f),
            onValueChange = { sliderLimitMins = it.coerceIn(30f, 360f) },
            onValueChangeFinished = { onSetDailyLimit(sliderLimitMins.toInt().coerceIn(30, 360)) },
            valueRange = 30f..360f,
            steps = 10,
            colors = androidx.compose.material3.SliderDefaults.colors(
              thumbColor = CyanLight,
              activeTrackColor = CyanLight,
              inactiveTrackColor = Slate800
            ),
            modifier = Modifier.testTag("dashboard_daily_limit_slider")
          )

          // Quick Daily Limit Presets
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            listOf(60 to "1 ч", 90 to "1.5 ч", 120 to "2 ч", 150 to "2.5 ч", 180 to "3 ч").forEach { (mins, label) ->
              val isPresetSelected = effectiveDailyLimit == mins
              OutlinedButton(
                onClick = {
                  sliderLimitMins = mins.toFloat()
                  onSetDailyLimit(mins)
                },
                modifier = Modifier
                  .weight(1f)
                  .height(34.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                shape = RoundedCornerShape(8.dp),
                border = if (isPresetSelected) androidx.compose.foundation.BorderStroke(1.5.dp, CyanLight) else null
              ) {
                Text(
                  text = label,
                  fontSize = 11.sp,
                  fontWeight = FontWeight.Bold,
                  color = if (isPresetSelected) CyanLight else Slate400,
                  maxLines = 1,
                  softWrap = false
                )
              }
            }
          }

          Spacer(modifier = Modifier.height(10.dp))

          // Bonus Time Buttons
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            OutlinedButton(
              onClick = { onGrantBonusTime(15) },
              modifier = Modifier
                .weight(1f)
                .height(38.dp),
              contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp, vertical = 0.dp),
              shape = RoundedCornerShape(10.dp)
            ) {
              Text("+15 мин", fontSize = 12.sp, color = EmeraldShieldLight, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
            }
            OutlinedButton(
              onClick = { onGrantBonusTime(30) },
              modifier = Modifier
                .weight(1f)
                .height(38.dp),
              contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp, vertical = 0.dp),
              shape = RoundedCornerShape(10.dp)
            ) {
              Text("+30 мин", fontSize = 12.sp, color = EmeraldShieldLight, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
            }
            OutlinedButton(
              onClick = { onGrantBonusTime(60) },
              modifier = Modifier
                .weight(1f)
                .height(38.dp),
              contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp, vertical = 0.dp),
              shape = RoundedCornerShape(10.dp)
            ) {
              Text("+1 час", fontSize = 12.sp, color = EmeraldShieldLight, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
            }
          }
        }
      }
    }

    // 2B. INTERACTIVE CHART OF SCREEN TIME DISTRIBUTION BY APPS FOR TODAY / YESTERDAY / CALENDAR
    item {
      com.example.ui.components.AppUsageDistributionChartCard(
        apps = apps,
        totalChildUsedMinutes = usedMinutes,
        childId = currentChild?.id ?: 0L,
        onSyncUsage = {
          onSyncRealApps()
          currentChild?.let { onSendCloudCommand(it.id, "QUERY_ACTIVE_APP", "") }
        },
        onToggleAppBlock = onToggleAppBlocked
      )
    }

    // 2C. SELECTABLE APP LIST FOR FORCE BLOCKING / ALLOWING ON CHILD DEVICE
    item {
      com.example.ui.components.AppSelectionForceBlockPanel(
        childName = childName,
        apps = apps,
        onToggleAppBlocked = onToggleAppBlocked,
        onBatchSetBlocked = onBatchSetAppsBlocked,
        onSyncApps = onSyncRealApps,
        onOpenAllAppsScreen = { onNavigateTab(ParentTab.APPS) }
      )
    }

    // 3. STUDY MODE & SLEEP SCHEDULE
    item {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
      ) {
        QuickToggleCard(
          title = "Режим учебы",
          subtitle = if (studyMode) "Игры заблокированы" else "Обычный доступ",
          icon = Icons.Default.School,
          isActive = studyMode,
          activeColor = EmeraldShield,
          onClick = onToggleStudyMode,
          modifier = Modifier.weight(1f)
        )

        QuickToggleCard(
          title = "Ночной сон",
          subtitle = "${currentChild?.bedtimeStartHour ?: 21}:${currentChild?.bedtimeStartMinute ?: 30} - ${currentChild?.bedtimeEndHour ?: 7}:00",
          icon = Icons.Default.Bedtime,
          isActive = currentChild?.bedtimeEnabled ?: true,
          activeColor = Color(0xFF818CF8),
          onClick = { onNavigateTab(ParentTab.SCREEN_TIME) },
          modifier = Modifier.weight(1f)
        )
      }
    }

    // 4. INTERACTIVE 24-HOUR GPS MOVEMENT HISTORY & LIVE MAP PANEL
    item {
      com.example.ui.components.ChildMovementHistory24hMapPanel(
        child = currentChild,
        locationState = locationState,
        geofences = geofences,
        onOpenFullMap = { onNavigateTab(ParentTab.LOCATION_MAP) },
        onRefreshGps = {
          currentChild?.let { c ->
            val cmd = if (c.gpsTrackingEnabled) "REQUEST_GPS_NOW" else "REQUEST_NETWORK_LOC_NOW"
            onSendCloudCommand(c.id, cmd, "REFRESH")
          }
        },
        onToggleGpsTracking = onToggleGpsTracking,
        onToggleNetworkLocation = onToggleNetworkLocation
      )
    }

    // 4B. РАСКРЫВАЮЩИЙСЯ БЛОК «СТАТУС РАЗРЕШЕНИЙ У РЕБЁНКА» (8 системных разрешений телефона ребёнка в реальном времени)
    if (hasChildren && currentChild != null) {
      item {
        val permsMap by com.example.data.cloud.RealtimeCloudRelay.childPermissionsFlow.collectAsState()
        val childPerms = permsMap[currentChild.id] ?: com.example.data.cloud.RealtimeCloudRelay.getChildPermissions(currentChild.id)
        var isPermsExpanded by remember { mutableStateOf(false) }

        val permItems = remember(childPerms) {
          if (childPerms != null) {
            listOf(
              Triple("Спец. возможности 24/7 (Accessibility)", "Перехват и мгновенное закрытие заблокированных программ", childPerms.a11y),
              Triple("Точная геолокация GPS в фоне", "Отслеживание маршрута и координат ребёнка", childPerms.gps),
              Triple("Обновление ядра без ограничений", "Тихая установка обновлений без сброса галочки", childPerms.installUpdates),
              Triple("Живая трансляция экрана LIVE", "Снимки и показ экрана телефона ребёнка", childPerms.liveStream),
              Triple("Статистика экранного времени", "Точный подсчёт минут по дням с 00:00", childPerms.usageStats),
              Triple("Отображение поверх всех окон", "Мгновенный PIN-экран блокировки поверх запрещённых программ", childPerms.overlay),
              Triple("Администратор устройства (Защита)", "Защита KidsGuard от удаления ребёнком без PIN-кода", childPerms.deviceAdmin),
              Triple("Фоновая работа 24/7 без сна", "Исключение из энергосбережения и автозапуск", childPerms.batteryOpt)
            )
          } else {
            emptyList()
          }
        }
        val grantedCnt = childPerms?.grantedCount ?: 8
        val totalCnt = childPerms?.totalCount ?: 8
        val allGranted = childPerms == null || grantedCnt >= totalCnt

        Card(
          shape = RoundedCornerShape(20.dp),
          colors = CardDefaults.cardColors(containerColor = Slate900),
          border = androidx.compose.foundation.BorderStroke(
            1.2.dp,
            if (allGranted) EmeraldShield.copy(alpha = 0.55f) else AmberWarning.copy(alpha = 0.75f)
          ),
          modifier = Modifier
            .fillMaxWidth()
            .testTag("child_permissions_status_card")
        ) {
          Column(modifier = Modifier.padding(16.dp)) {
            Row(
              modifier = Modifier
                .fillMaxWidth()
                .clickable {
                  isPermsExpanded = !isPermsExpanded
                  onSendCloudCommand(currentChild.id, "PING", "")
                },
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically
            ) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
              ) {
                Box(
                  modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(if (allGranted) EmeraldContainer else AmberWarning.copy(alpha = 0.2f)),
                  contentAlignment = Alignment.Center
                ) {
                  Icon(
                    imageVector = Icons.Default.Security,
                    contentDescription = null,
                    tint = if (allGranted) EmeraldShieldLight else AmberWarning,
                    modifier = Modifier.size(22.dp)
                  )
                }
                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = "Статус разрешений у ребёнка",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                  )
                  Text(
                    text = when {
                      childPerms == null -> "Все основные разрешения активны • Нажмите, чтобы раскрыть"
                      allGranted -> "🟢 Все $grantedCnt из $totalCnt разрешений активны на телефоне ребёнка"
                      else -> "🟡 Активно $grantedCnt из $totalCnt разрешений • Нажмите для проверки"
                    },
                    color = if (allGranted) EmeraldShieldLight else AmberWarning,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                  )
                }
              }

              Box(
                modifier = Modifier
                  .clip(RoundedCornerShape(8.dp))
                  .background(if (isPermsExpanded) CyanContainer else Color(0xFF152238))
                  .padding(horizontal = 10.dp, vertical = 6.dp)
              ) {
                Text(
                  text = if (isPermsExpanded) "Свернуть ▲" else "Открыть ▼",
                  color = CyanLight,
                  fontSize = 11.sp,
                  fontWeight = FontWeight.Bold
                )
              }
            }

            if (isPermsExpanded) {
              Spacer(modifier = Modifier.height(12.dp))
              if (permItems.isEmpty()) {
                val defaultNames = listOf(
                  "Спец. возможности 24/7 (Accessibility)" to "Перехват и мгновенное закрытие заблокированных программ",
                  "Точная геолокация GPS в фоне" to "Отслеживание маршрута и координат ребёнка",
                  "Обновление ядра без ограничений" to "Тихая установка обновлений без сброса галочки",
                  "Живая трансляция экрана LIVE" to "Снимки и показ экрана телефона ребёнка",
                  "Статистика экранного времени" to "Точный подсчёт минут по дням с 00:00",
                  "Отображение поверх всех окон" to "Мгновенный PIN-экран блокировки поверх запрещённых программ",
                  "Администратор устройства (Защита)" to "Защита KidsGuard от удаления ребёнком без PIN-кода",
                  "Фоновая работа 24/7 без сна" to "Исключение из энергосбережения и автозапуск"
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                  defaultNames.forEach { (title, desc) ->
                    Row(
                      modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF111C2E))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                      horizontalArrangement = Arrangement.SpaceBetween,
                      verticalAlignment = Alignment.CenterVertically
                    ) {
                      Column(modifier = Modifier.weight(1f)) {
                        Text(title, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Text(desc, color = Slate400, fontSize = 10.sp)
                      }
                      Spacer(modifier = Modifier.width(8.dp))
                      Box(
                        modifier = Modifier
                          .clip(RoundedCornerShape(6.dp))
                          .background(EmeraldContainer)
                          .padding(horizontal = 8.dp, vertical = 4.dp)
                      ) {
                        Text("✓ Активно", color = EmeraldShieldLight, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                      }
                    }
                  }
                }
              } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                  permItems.forEach { (title, desc, isGranted) ->
                    Row(
                      modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isGranted) Color(0xFF111C2E) else Color(0xFF2B141A))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                      horizontalArrangement = Arrangement.SpaceBetween,
                      verticalAlignment = Alignment.CenterVertically
                    ) {
                      Column(modifier = Modifier.weight(1f)) {
                        Text(title, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Text(desc, color = Slate400, fontSize = 10.sp)
                      }
                      Spacer(modifier = Modifier.width(8.dp))
                      Box(
                        modifier = Modifier
                          .clip(RoundedCornerShape(6.dp))
                          .background(if (isGranted) EmeraldContainer else RoseContainer)
                          .padding(horizontal = 8.dp, vertical = 4.dp)
                      ) {
                        Text(
                          text = if (isGranted) "✓ Разрешено" else "✕ Выключено",
                          color = if (isGranted) EmeraldShieldLight else RoseLock,
                          fontSize = 10.sp,
                          fontWeight = FontWeight.Bold
                        )
                      }
                    }
                  }
                }
              }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Усиленная защита от обхода блокировок (передаётся ребёнку немедленно + в PARENT_POLICY_SYNC)
            var protectSettingsChecked by remember(currentChild.id, childPerms?.protectSettings) {
              mutableStateOf(
                childPerms?.protectSettings ?: com.example.util.BootPrefs.isProtectSettingsEnabled(localContext)
              )
            }
            var a11yShieldChecked by remember(currentChild.id, childPerms?.a11yTamperShield) {
              mutableStateOf(
                childPerms?.a11yTamperShield ?: com.example.util.BootPrefs.isA11yTamperShieldEnabled(localContext)
              )
            }
            var dohBlockChecked by remember(currentChild.id, childPerms?.dohBlockEnabled) {
              mutableStateOf(
                childPerms?.dohBlockEnabled ?: com.example.util.BootPrefs.isDohBlockEnabled(localContext)
              )
            }
            var shadeGuardChecked by remember(currentChild.id, childPerms?.shadeGuardEnabled) {
              mutableStateOf(
                childPerms?.shadeGuardEnabled ?: com.example.util.BootPrefs.isShadeGuardEnabled(localContext)
              )
            }
            var dnsFilterChecked by remember(currentChild.id, childPerms?.dnsFilterEnabled) {
              mutableStateOf(
                childPerms?.dnsFilterEnabled ?: com.example.util.BootPrefs.isDnsFilterEnabled(localContext)
              )
            }
            var remoteOnlyUnlockChecked by remember(currentChild.id, childPerms?.allowLocalPinUnlock) {
              mutableStateOf(
                !(childPerms?.allowLocalPinUnlock ?: com.example.util.BootPrefs.isAllowLocalPinUnlock(localContext))
              )
            }

            Column(
              modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF0E1727))
                .padding(horizontal = 12.dp, vertical = 10.dp),
              verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
              Text(
                text = "Анти-обход блокировок",
                color = CyanLight,
                fontSize = 12.sp,
                fontWeight = FontWeight.ExtraBold
              )
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                  Text(
                    text = "Защита Настроек Android",
                    color = Color.White,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold
                  )
                  Text(
                    text = "Блокирует без PIN: Частный DNS, VPN, Параметры разработчика, Автозапуск/Батарею, Дату/Время, Клоны, Второе пространство и Удаление",
                    color = Slate400,
                    fontSize = 10.sp,
                    lineHeight = 13.sp
                  )
                }
                Switch(
                  checked = protectSettingsChecked,
                  onCheckedChange = { enabled ->
                    protectSettingsChecked = enabled
                    com.example.util.BootPrefs.setProtectSettingsEnabled(localContext, enabled)
                    val cid = currentChild.id
                    onSendCloudCommand(cid, "SET_PROTECT_SETTINGS", if (enabled) "ON" else "OFF")
                    pingScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                      com.example.data.cloud.RealtimeCloudRelay.publishAuthoritativeParentPolicy(cid)
                    }
                  },
                  colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = EmeraldShield
                  )
                )
              }

              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                  Text(
                    text = "Щит при сбросе «Спец. возможностей»",
                    color = Color.White,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold
                  )
                  Text(
                    text = "После перезагрузки закрывает экран щитом, если Xiaomi/Android отключил «Спец. возможности»",
                    color = Slate400,
                    fontSize = 10.sp,
                    lineHeight = 13.sp
                  )
                }
                Switch(
                  checked = a11yShieldChecked,
                  onCheckedChange = { enabled ->
                    a11yShieldChecked = enabled
                    com.example.util.BootPrefs.setA11yTamperShieldEnabled(localContext, enabled)
                    val cid = currentChild.id
                    onSendCloudCommand(cid, "SET_A11Y_SHIELD", if (enabled) "ON" else "OFF")
                    pingScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                      com.example.data.cloud.RealtimeCloudRelay.publishAuthoritativeParentPolicy(cid)
                    }
                  },
                  colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = EmeraldShield
                  )
                )
              }

              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                  Text(
                    text = "Антиобход веб-фильтра (блок DoH)",
                    color = Color.White,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold
                  )
                  Text(
                    text = "Блокирует скрытый шифрованный DNS в браузерах, чтобы заблокированные сайты не открывались в обход фильтра",
                    color = Slate400,
                    fontSize = 10.sp,
                    lineHeight = 13.sp
                  )
                }
                Switch(
                  checked = dohBlockChecked,
                  onCheckedChange = { enabled ->
                    dohBlockChecked = enabled
                    com.example.util.BootPrefs.setDohBlockEnabled(localContext, enabled)
                    val cid = currentChild.id
                    onSendCloudCommand(cid, "SET_DOH_BLOCK", if (enabled) "ON" else "OFF")
                    pingScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                      com.example.data.cloud.RealtimeCloudRelay.publishAuthoritativeParentPolicy(cid)
                    }
                  },
                  colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = EmeraldShield
                  )
                )
              }

              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                  Text(
                    text = "Блокировать шторку для запрещённых программ",
                    color = Color.White,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold
                  )
                  Text(
                    text = "Сворачивает верхнюю шторку, чтобы ребёнок не читал сообщения и не отвечал в уведомлениях из заблокированных приложений",
                    color = Slate400,
                    fontSize = 10.sp,
                    lineHeight = 13.sp
                  )
                }
                Switch(
                  checked = shadeGuardChecked,
                  onCheckedChange = { enabled ->
                    shadeGuardChecked = enabled
                    com.example.util.BootPrefs.setShadeGuardEnabled(localContext, enabled)
                    val cid = currentChild.id
                    onSendCloudCommand(cid, "SET_SHADE_GUARD", if (enabled) "ON" else "OFF")
                    pingScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                      com.example.data.cloud.RealtimeCloudRelay.publishAuthoritativeParentPolicy(cid)
                    }
                  },
                  colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = EmeraldShield
                  )
                )
              }

              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                  Text(
                    text = "Сетевой DNS-фильтр сайтов (VPN)",
                    color = Color.White,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold
                  )
                  Text(
                    text = "Локально блокирует запрещённые сайты с ~0% расхода CPU (значок VPN). Можно отключить удалённо",
                    color = Slate400,
                    fontSize = 10.sp,
                    lineHeight = 13.sp
                  )
                }
                Switch(
                  checked = dnsFilterChecked,
                  onCheckedChange = { enabled ->
                    dnsFilterChecked = enabled
                    com.example.util.BootPrefs.setDnsFilterEnabled(localContext, enabled)
                    val cid = currentChild.id
                    onSendCloudCommand(cid, "SET_DNS_FILTER", if (enabled) "ON" else "OFF")
                    pingScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                      com.example.data.cloud.RealtimeCloudRelay.publishAuthoritativeParentPolicy(cid)
                    }
                  },
                  colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = EmeraldShield
                  )
                )
              }

              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                  Text(
                    text = "Только удалённая разблокировка",
                    color = Color.White,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold
                  )
                  Text(
                    text = "Скрывает кнопку ввода PIN на экране полной блокировки — снять блок может только родитель",
                    color = Slate400,
                    fontSize = 10.sp,
                    lineHeight = 13.sp
                  )
                }
                Switch(
                  checked = remoteOnlyUnlockChecked,
                  onCheckedChange = { remoteOnly ->
                    remoteOnlyUnlockChecked = remoteOnly
                    val allowLocalPin = !remoteOnly
                    com.example.util.BootPrefs.setAllowLocalPinUnlock(localContext, allowLocalPin)
                    val cid = currentChild.id
                    onSendCloudCommand(cid, "SET_ALLOW_LOCAL_PIN", if (allowLocalPin) "ON" else "OFF")
                    pingScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                      com.example.data.cloud.RealtimeCloudRelay.publishAuthoritativeParentPolicy(cid)
                    }
                  },
                  colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = RoseLock
                  )
                )
              }
            }
          }
        }
      }
    }

    // 5. PROTECTION MODULES
    item {
      Text(
        text = "Статус защиты для $childName",
        color = Slate200,
        fontSize = 15.sp,
        fontWeight = FontWeight.Bold
      )

      Spacer(modifier = Modifier.height(8.dp))

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
      ) {
        PillarMetricCard(
          title = "Приложения",
          value = "$blockedAppsCount заблок.",
          icon = Icons.Default.Apps,
          color = CyanLight,
          onClick = { onNavigateTab(ParentTab.APPS) },
          modifier = Modifier.weight(1f)
        )
        PillarMetricCard(
          title = "Веб-фильтр",
          value = "${contentRules.count { it.isBlocked }} правил",
          icon = Icons.Default.Public,
          color = EmeraldShield,
          onClick = { onNavigateTab(ParentTab.CONTENT_FILTER) },
          modifier = Modifier.weight(1f)
        )
        PillarMetricCard(
          title = "Геозоны",
          value = "${geofences.size} зоны",
          icon = Icons.Default.Security,
          color = AmberWarning,
          onClick = { onNavigateTab(ParentTab.LOCATION_MAP) },
          modifier = Modifier.weight(1f)
        )
      }
    }

    // 6. ALERTS FEED
    if (alerts.isNotEmpty()) {
      item {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically
        ) {
          Text(
            text = "События и тревоги (${alerts.count { !it.isRead }})",
            color = Slate200,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
          )
          Text(
            text = "Все →",
            color = CyanLight,
            fontSize = 13.sp,
            modifier = Modifier.clickable { onNavigateTab(ParentTab.ALERTS) }
          )
        }

        Spacer(modifier = Modifier.height(8.dp))

        alerts.take(2).forEach { alert ->
          AlertCompactCard(alert = alert, onClick = { onNavigateTab(ParentTab.ALERTS) })
          Spacer(modifier = Modifier.height(6.dp))
        }
      }
    }

    item {
      Spacer(modifier = Modifier.height(20.dp))
    }
  }

  // Modals for Pairing Code and Adding New Child
  selectedPairingChild?.let { child ->
    PairingCodeDialog(
      child = child,
      onDismiss = { selectedPairingChild = null },
      onEditClick = {
        editingChildFromQr = child
        selectedPairingChild = null
      }
    )
  }

  editingChildFromQr?.let { child ->
    com.example.ui.components.EditChildProfileDialog(
      child = child,
      onDismiss = { editingChildFromQr = null },
      onSave = { newName, newAge, newDailyLimit, newPairingCode ->
        onEditChildProfile(child.id, newName, newAge, newDailyLimit, newPairingCode)
        editingChildFromQr = null
      }
    )
  }

  if (isAddChildDialogVisible) {
    AddChildDialog(
      onDismiss = { isAddChildDialogVisible = false },
      onConfirm = { name, age, limit ->
        onAddNewChild(name, age, limit)
        isAddChildDialogVisible = false
      },
      onConnectExistingByCode = { code, customName ->
        onConnectSecondParentByCode(code, customName)
        isAddChildDialogVisible = false
      },
      initialConnectByCodeMode = addChildInitialConnectMode
    )
  }

  if (isLiveStreamVisible) {
    ScreenStreamDialog(
      child = currentChild,
      onDismiss = { isLiveStreamVisible = false },
      onSendCloudCommand = { cmd, payload ->
        currentChild?.let { onSendCloudCommand(it.id, cmd, payload) }
      }
    )
  }

  if (isScreenshotsViewerVisible) {
    ScreenshotsViewerDialog(
      childId = currentChild?.id ?: 1L,
      childName = currentChild?.name ?: "Ребёнок",
      onDismiss = { isScreenshotsViewerVisible = false },
      onTakeNew = {
        currentChild?.let { onTakeScreenshot(it.id) }
      }
    )
  }

  if (isTrafficDialogVisible) {
    TrafficCalculationDialog(
      estimates = trafficEstimates,
      onDismiss = { isTrafficDialogVisible = false }
    )
  }

  if (isDebugLogsDialogVisible) {
    DebugLogsDialog(
      onDismiss = { isDebugLogsDialogVisible = false },
      onRunSelfTest = {
        currentChild?.let { child ->
          onSendCloudCommand(child.id, "PING", "1")
          onSendCloudCommand(child.id, "REQUEST_DEBUG_LOGS", "1")
        }
      },
      onRequestChildLogs = {
        currentChild?.let { child ->
          onSendCloudCommand(child.id, "REQUEST_DEBUG_LOGS", "1")
        }
      },
      onToggleRemoteLogging = { enabled ->
        currentChild?.let { child ->
          onSendCloudCommand(child.id, "SET_REMOTE_LOGGING", if (enabled) "ON" else "OFF")
        }
      },
      onClearChildLogs = {
        currentChild?.let { child ->
          onSendCloudCommand(child.id, "CLEAR_DEBUG_LOGS", "1")
        }
      }
    )
  }
}

@Composable
fun TrafficCalculationDialog(
  estimates: List<TrafficConsumptionEstimate>,
  onDismiss: () -> Unit
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    containerColor = Slate900,
    title = {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Default.SignalCellularAlt, contentDescription = null, tint = CyanLight)
        Text("Потребление трафика в час", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
      }
    },
    text = {
      LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
      ) {
        item {
          Text(
            text = "Протокол KidsGuard использует легковесные JSON/бинарные пакеты и сжатие. Фоновое потребление мобильного интернета сведено к минимуму.",
            color = Slate400,
            fontSize = 12.sp,
            lineHeight = 16.sp
          )
        }

        item {
          Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF132238)),
            border = androidx.compose.foundation.BorderStroke(1.dp, CyanLight.copy(alpha = 0.4f)),
            shape = RoundedCornerShape(12.dp)
          ) {
            Column(modifier = Modifier.padding(12.dp)) {
              Text("1. В движении на улице (Активный GPS):", color = CyanLight, fontWeight = FontWeight.Bold, fontSize = 13.sp)
              Spacer(modifier = Modifier.height(4.dp))
              Text("• GPS фикс (1 раз/мин): ~240 байт × 60 = 14.4 КБ/ч", color = Slate200, fontSize = 12.sp)
              Text("• Heartbeat пинг правил (каждые 60 сек): ~3.6 КБ/ч", color = Slate200, fontSize = 12.sp)
              Text("• Чат и экстренный канал: ~4.5 КБ/ч", color = Slate200, fontSize = 12.sp)
              Text("• Синхронизация лимитов (раз в 5 мин): ~4.2 КБ/ч", color = Slate200, fontSize = 12.sp)
              Spacer(modifier = Modifier.height(4.dp))
              Text("ИТОГО: 18–35 КБ/час (~0.55 МБ/сутки, ~16.5 МБ/мес)", color = EmeraldShieldLight, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
          }
        }

        item {
          Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF111E2E)),
            border = androidx.compose.foundation.BorderStroke(1.dp, Slate800),
            shape = RoundedCornerShape(12.dp)
          ) {
            Column(modifier = Modifier.padding(12.dp)) {
              Text("2. В покое / Уроки в школе (Смарт-режим):", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
              Spacer(modifier = Modifier.height(4.dp))
              Text("• Акселерометр снижает частоту GPS до 1 раза в 5 мин", color = Slate200, fontSize = 12.sp)
              Text("• Heartbeat поддержания связи: ~3.6 КБ/ч", color = Slate200, fontSize = 12.sp)
              Spacer(modifier = Modifier.height(4.dp))
              Text("ИТОГО: 8–14 КБ/час (~0.25 МБ/сутки, ~7.5 МБ/мес)", color = CyanLight, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
          }
        }

        item {
          Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF261908)),
            border = androidx.compose.foundation.BorderStroke(1.dp, AmberWarning.copy(alpha = 0.5f)),
            shape = RoundedCornerShape(12.dp)
          ) {
            Column(modifier = Modifier.padding(12.dp)) {
              Text("3. В режиме «Только Wi-Fi»:", color = AmberWarning, fontWeight = FontWeight.Bold, fontSize = 13.sp)
              Spacer(modifier = Modifier.height(4.dp))
              Text("• Сотовый трафик ребенка: РОВНО 0 КБ/час", color = Slate200, fontSize = 12.sp)
              Text("• Связь и координаты накапливаются в локальной очереди и передаются только при появлении Wi-Fi", color = Slate400, fontSize = 11.sp)
            }
          }
        }

        item {
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(10.dp))
              .background(Color(0xFF192419))
              .padding(10.dp)
          ) {
            Text(
              text = "📌 Наглядное сравнение: 1 минута ролика на YouTube тратит ~25 МБ трафика — это больше, чем KidsGuard расходует за целый месяц непрерывного отслеживания!",
              color = EmeraldShieldLight,
              fontSize = 11.sp,
              lineHeight = 15.sp
            )
          }
        }
      }
    },
    confirmButton = {
      Button(
        onClick = onDismiss,
        colors = ButtonDefaults.buttonColors(containerColor = CyanLight, contentColor = Color.Black),
        shape = RoundedCornerShape(10.dp)
      ) {
        Text("Понятно", fontWeight = FontWeight.Bold)
      }
    }
  )
}

@Composable
fun QuickToggleCard(
  title: String,
  subtitle: String,
  icon: ImageVector,
  isActive: Boolean,
  activeColor: Color,
  onClick: () -> Unit,
  modifier: Modifier = Modifier
) {
  Card(
    modifier = modifier
      .height(94.dp)
      .clickable { onClick() },
    shape = RoundedCornerShape(16.dp),
    colors = CardDefaults.cardColors(containerColor = Slate900),
    border = if (isActive) androidx.compose.foundation.BorderStroke(1.dp, activeColor.copy(alpha = 0.5f)) else null
  ) {
    Column(
      modifier = Modifier
        .fillMaxSize()
        .padding(14.dp),
      verticalArrangement = Arrangement.SpaceBetween
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Icon(
          imageVector = icon,
          contentDescription = null,
          tint = if (isActive) activeColor else Slate400,
          modifier = Modifier.size(22.dp)
        )
        Box(
          modifier = Modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(if (isActive) activeColor else Slate800)
        )
      }

      Column {
        Text(
          text = title,
          color = Color.White,
          fontWeight = FontWeight.Bold,
          fontSize = 14.sp,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
        Text(
          text = subtitle,
          color = Slate400,
          fontSize = 11.sp,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
      }
    }
  }
}

@Composable
fun PillarMetricCard(
  title: String,
  value: String,
  icon: ImageVector,
  color: Color,
  onClick: () -> Unit,
  modifier: Modifier = Modifier
) {
  Card(
    modifier = modifier
      .height(86.dp)
      .clickable { onClick() },
    shape = RoundedCornerShape(14.dp),
    colors = CardDefaults.cardColors(containerColor = Slate900)
  ) {
    Column(
      modifier = Modifier
        .fillMaxSize()
        .padding(12.dp),
      horizontalAlignment = Alignment.Start,
      verticalArrangement = Arrangement.SpaceBetween
    ) {
      Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
      Column {
        Text(text = title, color = Slate400, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(text = value, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
    }
  }
}

@Composable
fun AlertCompactCard(alert: AlertNotificationEntity, onClick: () -> Unit) {
  Card(
    modifier = Modifier
      .fillMaxWidth()
      .clickable { onClick() },
    shape = RoundedCornerShape(12.dp),
    colors = CardDefaults.cardColors(
      containerColor = if (alert.type == "SOS") Color(0xFF3B121C) else Slate900
    )
  ) {
    Row(
      modifier = Modifier.padding(12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      Icon(
        imageVector = if (alert.type == "SOS") Icons.Default.Warning else Icons.Default.NotificationsActive,
        contentDescription = null,
        tint = if (alert.type == "SOS") RoseLock else CyanLight,
        modifier = Modifier.size(20.dp)
      )
      Column(modifier = Modifier.weight(1f)) {
        Text(text = alert.title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        Text(text = alert.message, color = Slate400, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
    }
  }
}
