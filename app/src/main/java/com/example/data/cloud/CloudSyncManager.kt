package com.example.data.cloud

import android.content.Context
import android.util.Log
import com.example.data.model.AlertNotificationEntity
import com.example.data.model.AppControlEntity
import com.example.data.model.ChatMessageEntity
import com.example.data.model.ChildProfileEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

private const val TAG = "CloudSyncManager"

class CloudSyncManager(private val context: Context) {
  companion object {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val syncIoDispatcher = Dispatchers.IO.limitedParallelism(3)
  }

  val firebaseService = FirebaseSyncService(context)

  suspend fun upsertChildProfile(child: ChildProfileEntity) = withContext(syncIoDispatcher) {
    firebaseService.upsertChildProfile(child)
  }

  suspend fun findChildByPairingCode(code: String): ChildProfileEntity? = withContext(syncIoDispatcher) {
    firebaseService.findChildByPairingCode(code)
  }

  suspend fun markChildPaired(childId: Long, pairingCode: String, deviceModel: String) = withContext(syncIoDispatcher) {
    firebaseService.markChildPairedInCloud(childId, pairingCode, deviceModel)
  }

  fun observeAllChildren(): Flow<List<ChildProfileEntity>> = firebaseService.observeAllChildren()
  fun observeChild(childId: Long): Flow<ChildProfileEntity?> = firebaseService.observeChild(childId)

  // Real child apps
  suspend fun uploadChildApps(childId: Long, apps: List<AppControlEntity>) = withContext(syncIoDispatcher) {
    firebaseService.uploadChildApps(childId, apps)
  }

  fun observeAppsForChild(childId: Long): Flow<List<AppControlEntity>> = firebaseService.observeAppsForChild(childId)

  suspend fun updateAppBlocked(childId: Long, packageName: String, isBlocked: Boolean) = withContext(syncIoDispatcher) {
    firebaseService.updateAppBlocked(childId, packageName, isBlocked)
  }

  suspend fun updateAppLimit(childId: Long, packageName: String, limitMinutes: Int) = withContext(syncIoDispatcher) {
    firebaseService.updateAppLimit(childId, packageName, limitMinutes)
  }

  suspend fun grantOneTimeAppAllow(childId: Long, packageName: String, minutes: Int): Long = withContext(syncIoDispatcher) {
    firebaseService.grantOneTimeAppAllow(childId, packageName, minutes)
  }

  // Remote Commands (Parent -> Child realtime commands)
  suspend fun sendRemoteCommand(childId: Long, command: String, payload: String = "") = withContext(syncIoDispatcher) {
    firebaseService.sendRemoteCommand(childId, command, payload)
  }

  fun observeRemoteCommands(childId: Long): Flow<Pair<String, String>?> = firebaseService.observeRemoteCommands(childId)

  suspend fun clearRemoteCommand(childId: Long) = withContext(syncIoDispatcher) {
    firebaseService.clearRemoteCommand(childId)
  }

  suspend fun updateRemoteLock(childId: Long, locked: Boolean) = withContext(syncIoDispatcher) {
    firebaseService.updateRemoteLock(childId, locked)
  }

  suspend fun updateDailyLimit(childId: Long, limit: Int) = withContext(syncIoDispatcher) {
    firebaseService.updateDailyLimit(childId, limit)
  }

  suspend fun updateStudyMode(childId: Long, active: Boolean) = withContext(syncIoDispatcher) {
    firebaseService.updateStudyMode(childId, active)
  }

  suspend fun updateAllowMobileData(childId: Long, allow: Boolean) = withContext(syncIoDispatcher) {
    firebaseService.updateAllowMobileData(childId, allow)
  }

  suspend fun updateGpsTrackingEnabled(childId: Long, enabled: Boolean) = withContext(syncIoDispatcher) {
    firebaseService.updateGpsTrackingEnabled(childId, enabled)
  }

  suspend fun updateNetworkLocationEnabled(childId: Long, enabled: Boolean) = withContext(syncIoDispatcher) {
    firebaseService.updateNetworkLocationEnabled(childId, enabled)
  }

  suspend fun updateLocation(childId: Long, lat: Double, lng: Double, address: String) = withContext(syncIoDispatcher) {
    firebaseService.updateLocation(childId, lat, lng, address)
  }

  fun observeLocationHistory24h(childId: Long): Flow<List<com.example.data.model.LocationBreadcrumb>> =
    firebaseService.observeLocationHistory24h(childId)

  suspend fun sendChatMessage(message: ChatMessageEntity) = withContext(syncIoDispatcher) {
    firebaseService.sendChatMessage(message)
  }

  fun observeChatMessages(childId: Long): Flow<List<ChatMessageEntity>> = firebaseService.observeChatMessages(childId)

  suspend fun sendAlert(alert: AlertNotificationEntity) = withContext(syncIoDispatcher) {
    firebaseService.sendAlert(alert)
  }

  fun observeAlerts(): Flow<List<AlertNotificationEntity>> = firebaseService.observeAlerts()

  suspend fun deleteChildFromCloud(childId: Long) = withContext(syncIoDispatcher) {
    firebaseService.deleteChildFromCloud(childId)
  }

  suspend fun upsertBatteryLevel(childId: Long, level: Int) = withContext(syncIoDispatcher) {
    try {
      firebaseService.updateChildBattery(childId, level)
    } catch (_: Exception) {}
  }

  suspend fun syncChildAppVersion(childId: Long, version: String) = withContext(syncIoDispatcher) {
    try {
      firebaseService.updateChildAppVersion(childId, version)
    } catch (_: Exception) {}
  }

  suspend fun updateActiveAppOnly(childId: Long, activeAppName: String) = withContext(syncIoDispatcher) {
    firebaseService.updateActiveAppOnly(childId, activeAppName)
  }

  suspend fun uploadScreenSnapshot(childId: Long, activeAppName: String, base64Bitmap: String) = withContext(syncIoDispatcher) {
    firebaseService.uploadScreenSnapshot(childId, activeAppName, base64Bitmap)
  }

  fun observeScreenSnapshot(childId: Long): Flow<Pair<String, String>?> = firebaseService.observeScreenSnapshot(childId)

  suspend fun pollLatestScreenSnapshot(childId: Long): Triple<String, String, Long>? = withContext(syncIoDispatcher) {
    firebaseService.pollLatestScreenSnapshot(childId)
  }

  suspend fun triggerRemoteAppUpdate(childId: Long, latestVersion: String, downloadUrl: String) = withContext(syncIoDispatcher) {
    firebaseService.triggerRemoteAppUpdate(childId, latestVersion, downloadUrl)
  }

  suspend fun syncContentRulesToCloud(rules: List<com.example.data.model.ContentRuleEntity>) = withContext(syncIoDispatcher) {
    firebaseService.syncContentRulesToCloud(rules)
  }

  fun observeContentRulesFromCloud(): Flow<List<com.example.data.model.ContentRuleEntity>> =
    firebaseService.observeContentRulesFromCloud()
}
