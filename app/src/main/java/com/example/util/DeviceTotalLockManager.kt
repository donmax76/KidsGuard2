package com.example.util

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.example.data.local.KidsGuardDatabase
import com.example.service.KidsGuardAccessibilityService
import com.example.service.LockOverlayService
import com.example.ui.screens.ChildLockScreenActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val TAG = "DeviceTotalLockManager"

object DeviceTotalLockManager {

  @Volatile
  var isCurrentlyLocked: Boolean = false

  @Volatile
  var isTotalLockActivityShowing: Boolean = false

  @Volatile
  var activeLockActivityCloser: (() -> Unit)? = null

  /**
   * Pro 19: Единая проверка — перекрыт ли сейчас экран ребёнка ЛЮБЫМ из механизмов
   * полной блокировки (оверлей AccessibilityService, LockOverlayService или ChildLockScreenActivity).
   */
  fun isAnyTotalLockScreenActive(): Boolean {
    return KidsGuardAccessibilityService.isTotalLockOverlayShowing() ||
      LockOverlayService.isShowingTotalLockOverlay ||
      isTotalLockActivityShowing
  }

  /**
   * Авторитетное вычисление локального статуса блокировки ребёнка:
   * 1. Если в текущей сессии получена живая команда/статус (`authLocked != null`) — она главная.
   * 2. Если `BootPrefs` (Device Protected Storage) содержит timestamp последнего LOCK/UNLOCK
   *    (`bootPrefsUpdatedAtMs > 0L`), доверяем ИМЕННО `bootPrefsLocked` — устаревшее поле
   *    `isDeviceLocked = true` в Room SQLite больше НИКОГДА не сможет самопроизвольно
   *    «воскресить» снятую блокировку после перезагрузки или PIN-разблокировки!
   */
  internal fun resolveEffectivePersistedLockState(
    authLocked: Boolean?,
    bootPrefsLocked: Boolean,
    bootPrefsUpdatedAtMs: Long,
    roomDbLocked: Boolean
  ): Boolean {
    if (authLocked != null) return authLocked
    if (bootPrefsUpdatedAtMs > 0L) return bootPrefsLocked
    return bootPrefsLocked || roomDbLocked
  }

  fun enforceTotalLock(
    context: Context,
    reason: String = "Экран заблокирован родительским контролем KidsGuard",
    persistToBootPrefs: Boolean = true
  ) {
    val appContext = context.applicationContext

    CoroutineScope(Dispatchers.IO).launch {
      try {
        val bootCfg = BootPrefs.load(appContext)
        val roomRole = try {
          KidsGuardDatabase.getDatabase(appContext).kidsGuardDao().getFamilyConfigOnce()?.selectedRole
        } catch (_: Exception) {
          null
        }
        val effectiveRole = roomRole?.takeIf { it.isNotBlank() }
          ?: bootCfg.permanentHardwareRole.takeIf { it.isNotBlank() }
          ?: bootCfg.role
        // NEVER lock a phone that is in PARENT mode!
        if (effectiveRole != "CHILD") {
          Log.w(TAG, "Ignored enforceTotalLock because device role is $effectiveRole (not CHILD)")
          return@launch
        }
        val cid = bootCfg.childId.takeIf { it > 0L } ?: 1L
        isCurrentlyLocked = true
        if (persistToBootPrefs) {
          BootPrefs.saveDeviceLockState(appContext, true, reason, updatedByRole = "PARENT")
          val pCode = bootCfg.pairingCode
          if (pCode.isNotBlank()) {
            com.example.data.cloud.FirestoreCloudBridge.publishChildBrokerOrLockUpdateAsync(
              context = appContext,
              childId = cid,
              rawPairingCode = pCode,
              source = "CHILD_LOCK",
              force = true
            )
          }
        }
        DeviceControlDebugger.logEvent(
          "ЗАМОК_ВКЛЮЧЁН",
          "Применена блокировка экрана (persist=$persistToBootPrefs): ${reason.replace("\n", " ").take(90)}",
          "BLOCKED",
          "CHILD"
        )
        launch(Dispatchers.Main) {
          val canDraw = Settings.canDrawOverlays(appContext)
          val a11yService = KidsGuardAccessibilityService.instance
          if (a11yService != null) {
            // TYPE_ACCESSIBILITY_OVERLAY works even without SYSTEM_ALERT_WINDOW and sits above MIUI floating windows!
            try {
              LockOverlayService.stop(appContext)
            } catch (_: Exception) {}
            try {
              activeLockActivityCloser?.invoke()
            } catch (_: Exception) {}
            try {
              a11yService.enforceTotalLockFromService(reason)
            } catch (_: Exception) {}
          } else if (canDraw) {
            // Use LockOverlayService as the single overlay owner (no background Activity loop!)
            try {
              activeLockActivityCloser?.invoke()
            } catch (_: Exception) {}
            try {
              LockOverlayService.start(appContext)
            } catch (_: Exception) {}
          } else {
            // Fallback when SYSTEM_ALERT_WINDOW is not yet granted: show single ChildLockScreenActivity
            try {
              ChildLockScreenActivity.launch(appContext, reason, forceActivityFallback = true)
            } catch (e: Exception) {
              Log.e(TAG, "Error launching ChildLockScreenActivity: ${e.message}")
            }
          }
        }
        // Pro 19: Самопроверка через 650 мс: если первичный оверлей по какой-то причине не прикрепился
        // на экране (например, MIUI/ROM заблокировал TYPE_ACCESSIBILITY_OVERLAY), немедленно поднимаем
        // резервный LockOverlayService + ChildLockScreenActivity(forceActivityFallback=true),
        // а затем отправляем подтверждающий CHILD_PONG с actualLockActive=true!
        launch(Dispatchers.IO) {
          try {
            kotlinx.coroutines.delay(650L)
            if (isCurrentlyLocked && !isAnyTotalLockScreenActive()) {
              Log.w(TAG, "Total lock overlay not attached after 650ms — escalating to LockOverlayService + Activity fallback")
              launch(Dispatchers.Main) {
                if (Settings.canDrawOverlays(appContext)) {
                  try { LockOverlayService.start(appContext) } catch (_: Exception) {}
                }
                try {
                  ChildLockScreenActivity.launch(appContext, reason, forceActivityFallback = true)
                } catch (_: Exception) {}
              }
              kotlinx.coroutines.delay(500L)
            }
            com.example.data.cloud.RealtimeCloudRelay.publishChildPong(cid)
          } catch (_: Exception) {}
        }
        Log.d(TAG, "Enforced total lock on CHILD device with message: $reason")
      } catch (e: Exception) {
        Log.e(TAG, "Error enforcing total lock: ${e.message}")
      }
    }
  }

  fun releaseTotalLock(context: Context, persistToBootPrefs: Boolean = true) {
    val appContext = context.applicationContext
    val unlockNowMs = System.currentTimeMillis()
    isCurrentlyLocked = false
    isTotalLockActivityShowing = false
    if (persistToBootPrefs) {
      BootPrefs.saveDeviceLockState(appContext, false, updatedAtMs = unlockNowMs, updatedByRole = "CHILD")
    }
    CoroutineScope(Dispatchers.IO).launch {
      try {
        val bootCfg = BootPrefs.load(appContext)
        val cid = bootCfg.childId.takeIf { it > 0L } ?: 1L
        com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(cid, false, unlockNowMs)
        if (DeviceSecurityPermissionHelper.isUserUnlockedNow(appContext)) {
          try {
            val dao = KidsGuardDatabase.getDatabase(appContext).kidsGuardDao()
            for (c in dao.getAllChildrenOnce()) {
              dao.setChildDeviceLocked(c.id, false)
            }
            dao.setChildDeviceLocked(cid, false)
          } catch (_: Exception) {}
        }
        if (persistToBootPrefs) {
          com.example.data.cloud.RealtimeCloudRelay.publishAuthoritativeLock(cid, false)
          val pCode = bootCfg.pairingCode
          if (pCode.isNotBlank()) {
            com.example.data.cloud.FirestoreCloudBridge.publishChildBrokerOrLockUpdateAsync(
              context = appContext,
              childId = cid,
              rawPairingCode = pCode,
              source = "CHILD_UNLOCK",
              force = true
            )
          }
        }
      } catch (_: Exception) {}
    }
    CoroutineScope(Dispatchers.Main).launch {
      try {
        LockOverlayService.stop(appContext)
      } catch (_: Exception) {}
      try {
        KidsGuardAccessibilityService.instance?.releaseTotalLockFromService()
      } catch (_: Exception) {}
      try {
        activeLockActivityCloser?.invoke()
      } catch (_: Exception) {}
    }
  }
}
