package com.example.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.example.data.cloud.CloudSyncManager
import com.example.data.local.KidsGuardDatabase
import com.example.util.DeviceTotalLockManager
import com.example.util.UnifiedLockScreenViewBuilder
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val TAG = "LockOverlayService"

class LockOverlayService : Service() {
  private val overlayExceptionHandler = CoroutineExceptionHandler { _, t ->
    Log.e(TAG, "Recovered LockOverlayService coroutine error: ${t.message}", t)
  }
  private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob() + overlayExceptionHandler)
  private var windowManager: WindowManager? = null
  private var overlayView: View? = null
  private var activeChildId: Long = 0L
  private var currentOverlayIsTotalLock: Boolean = false
  private var currentBlockedPkg: String? = null
  private var keepScreenOnClearHandler: android.os.Handler? = null
  private var keepScreenOnClearRunnable: Runnable? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
    windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    // Immediately honor persisted BootPrefs total lock before Room even emits
    if (com.example.util.BootPrefs.isDeviceLocked(applicationContext) && KidsGuardAccessibilityService.instance == null) {
      showOverlay(
        reasonText = com.example.util.BootPrefs.getDeviceLockReason(applicationContext),
        isTotalLock = true,
        blockedPkg = null
      )
    }
    observeLockCommands()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val action = intent?.action
    if (action == ACTION_HIDE_A11Y_TAMPER_SHIELD) {
      if (currentBlockedPkg == A11Y_SHIELD_PKG) {
        hideLockOverlay()
        if (!com.example.util.BootPrefs.isDeviceLocked(applicationContext)) {
          stopSelf()
        }
      }
      return START_NOT_STICKY
    }
    if (action == ACTION_SHOW_A11Y_TAMPER_SHIELD) {
      val reason = intent.getStringExtra(EXTRA_REASON)
        ?: "После перезагрузки Xiaomi/Android отключил службу «Спец. возможности» KidsGuard.\n\nЧтобы пользоваться телефоном, нажмите кнопку ниже и включите тумблер KidsGuard — экран сразу разблокируется."
      if (KidsGuardAccessibilityService.instance == null && !isInA11yRestoreGraceWindow() && !isInA11yPinBypassWindow()) {
        showOverlay(reasonText = reason, isTotalLock = false, blockedPkg = A11Y_SHIELD_PKG)
      }
      return START_STICKY
    }
    if (action == ACTION_SHOW_APP_BLOCK) {
      val pkg = intent.getStringExtra(EXTRA_BLOCKED_PACKAGE)?.trim()?.lowercase()
      val reason = intent.getStringExtra(EXTRA_REASON)
        ?: "Программа заблокирована родителем! (Спец. возможности отключены)"
      if (!pkg.isNullOrBlank() && KidsGuardAccessibilityService.instance == null) {
        showOverlay(reasonText = reason, isTotalLock = false, blockedPkg = pkg)
      }
      return START_STICKY
    }
    if (com.example.util.BootPrefs.isDeviceLocked(applicationContext) && KidsGuardAccessibilityService.instance == null) {
      showOverlay(
        reasonText = com.example.util.BootPrefs.getDeviceLockReason(applicationContext),
        isTotalLock = true,
        blockedPkg = null
      )
    }
    return START_STICKY
  }

  private fun isDeviceStorageUnlocked(): Boolean {
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        val um = getSystemService(Context.USER_SERVICE) as? android.os.UserManager
        um?.isUserUnlocked != false
      } else true
    } catch (_: Exception) {
      true
    }
  }

  private fun observeLockCommands() {
    val cloudSync = CloudSyncManager(applicationContext)

    serviceScope.launch(Dispatchers.IO) {
      // CRITICAL Direct-Boot safety: never touch Room SQLite before USER_UNLOCKED,
      // otherwise Android throws IllegalStateException during boot and disables Accessibility!
      while (isActive && !isDeviceStorageUnlocked()) {
        delay(1_500L)
      }
      val database = try {
        KidsGuardDatabase.getDatabase(applicationContext)
      } catch (e: Exception) {
        Log.w(TAG, "LockOverlayService DB init deferred: ${e.message}")
        return@launch
      }
      val dao = database.kidsGuardDao()

      // Полностью событийное наблюдение за состоянием блокировки
      dao.getFamilyConfig().collectLatest { config ->
        val bootCfg = com.example.util.BootPrefs.load(applicationContext)
        val isChildRole = (config?.selectedRole == "CHILD") ||
          (config == null && (bootCfg.permanentHardwareRole == "CHILD" || bootCfg.role == "CHILD"))
        val childId = when {
          isChildRole && config != null && config.thisDeviceChildId > 0 -> config.thisDeviceChildId
          isChildRole && bootCfg.childId > 0 -> bootCfg.childId
          isChildRole && config != null && config.currentActiveChildId > 0 -> config.currentActiveChildId
          else -> 0L
        }
        activeChildId = childId

        if (!isChildRole || childId <= 0) {
          launch(Dispatchers.Main) {
            hideLockOverlay()
            stopSelf()
          }
          return@collectLatest
        }

        // If AccessibilityService is already running, let AccessibilityService own the single overlay
        if (KidsGuardAccessibilityService.instance != null) {
          launch(Dispatchers.Main) {
            hideLockOverlay()
            stopSelf()
          }
          return@collectLatest
        }

        launch {
          dao.getChildById(childId).collectLatest { child ->
            val currentCfg = dao.getFamilyConfigOnce()
            if (currentCfg != null && currentCfg.selectedRole != "CHILD") {
              launch(Dispatchers.Main) {
                hideLockOverlay()
                stopSelf()
              }
              return@collectLatest
            }
            val authLocked = com.example.data.cloud.RealtimeCloudRelay.getAuthoritativeLock(childId)?.first
            val persistedLocked = com.example.util.BootPrefs.isDeviceLocked(applicationContext)
            val persistedLockTs = com.example.util.BootPrefs.getDeviceLockUpdatedAtMs(applicationContext)
            val effectivelyLocked = com.example.util.DeviceTotalLockManager.resolveEffectivePersistedLockState(
              authLocked = authLocked,
              bootPrefsLocked = persistedLocked,
              bootPrefsUpdatedAtMs = persistedLockTs,
              roomDbLocked = child?.isDeviceLocked == true
            )
            launch(Dispatchers.Main) {
              if (effectivelyLocked) {
                showOverlay(
                  reasonText = com.example.util.BootPrefs.getDeviceLockReason(applicationContext),
                  isTotalLock = true,
                  blockedPkg = null
                )
              } else if (currentOverlayIsTotalLock) {
                hideLockOverlay()
                stopSelf()
              }
            }
          }
        }

        launch {
          cloudSync.observeRemoteCommands(childId).collectLatest { cmdPair ->
            val currentCfg = dao.getFamilyConfigOnce()
            if (currentCfg != null && currentCfg.selectedRole != "CHILD") {
              launch(Dispatchers.Main) {
                hideLockOverlay()
                stopSelf()
              }
              return@collectLatest
            }
            cmdPair?.let { (cmd, _) ->
              Log.d(TAG, "LockOverlayService received remote command: $cmd")
              when (cmd) {
                "LOCK" -> {
                  com.example.util.BootPrefs.saveDeviceLockState(applicationContext, true)
                  com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(childId, true)
                  dao.setChildDeviceLocked(childId, true)
                  launch(Dispatchers.Main) {
                    showOverlay(
                      reasonText = com.example.util.BootPrefs.getDeviceLockReason(applicationContext),
                      isTotalLock = true,
                      blockedPkg = null
                    )
                  }
                }
                "UNLOCK" -> {
                  com.example.util.BootPrefs.saveDeviceLockState(applicationContext, false)
                  com.example.data.cloud.RealtimeCloudRelay.setLocalAuthoritativeLock(childId, false)
                  dao.setChildDeviceLocked(childId, false)
                  launch(Dispatchers.Main) {
                    hideLockOverlay()
                    stopSelf()
                  }
                }
              }
            }
          }
        }
      }
    }
  }

  @SuppressLint("InflateParams")
  private fun showOverlay(reasonText: String, isTotalLock: Boolean, blockedPkg: String?) {
    if (!Settings.canDrawOverlays(applicationContext)) {
      return
    }

    if (overlayView != null && currentOverlayIsTotalLock == isTotalLock && currentBlockedPkg == blockedPkg) {
      overlayView?.findViewById<TextView>(android.R.id.text1)?.text = reasonText
      return
    }
    if (overlayView != null) {
      hideLockOverlay()
    }

    try {
      val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
      } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
      }

      val flags = WindowManager.LayoutParams.FLAG_FULLSCREEN or
          WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
          WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
          WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
          WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED

      val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        layoutType,
        flags,
        PixelFormat.OPAQUE
      ).apply {
        gravity = Gravity.CENTER
      }

      currentOverlayIsTotalLock = isTotalLock
      currentBlockedPkg = blockedPkg

      val isA11yShield = blockedPkg == A11Y_SHIELD_PKG
      val layout = UnifiedLockScreenViewBuilder.buildLockView(
        context = this,
        reasonText = reasonText,
        isDeviceTotalLock = isTotalLock,
        blockedPackageName = blockedPkg,
        onCloseToHome = if (!isTotalLock && !isA11yShield) {
          {
            hideLockOverlay()
            try {
              val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
              }
              startActivity(homeIntent)
            } catch (_: Exception) {}
          }
        } else null,
        onOpenAccessibilitySettings = if (isA11yShield) {
          {
            // Даём 45 секунд строго на включение тумблера в Настройках «Спец. возможности»
            a11yRestoreGraceUntilMs = System.currentTimeMillis() + 45_000L
            hideLockOverlay()
            com.example.util.DeviceSecurityPermissionHelper.requestAccessibilityPermission(applicationContext)
          }
        } else null,
        onUnlocked = {
          if (isA11yShield) {
            a11yPinBypassUntilMs = System.currentTimeMillis() + 15L * 60_000L
          } else if (!isTotalLock && !blockedPkg.isNullOrBlank()) {
            KidsGuardAccessibilityService.grantTemporaryPinUnlock(blockedPkg, 15L * 60_000L)
          }
          hideLockOverlay()
          if (isTotalLock) {
            DeviceTotalLockManager.releaseTotalLock(applicationContext)
          } else if (!isA11yShield && !blockedPkg.isNullOrBlank() && blockedPkg != packageName) {
            try {
              val launchIntent = packageManager.getLaunchIntentForPackage(blockedPkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
              }
              if (launchIntent != null) {
                startActivity(launchIntent)
              }
            } catch (_: Exception) {}
          }
          stopSelf()
        }
      )

      overlayView = layout
      windowManager?.addView(overlayView, params)
      isShowingTotalLockOverlay = isTotalLock
      isShowingA11yTamperShield = isA11yShield
      keepScreenOnClearRunnable?.let { keepScreenOnClearHandler?.removeCallbacks(it) }
      val clearHandler = android.os.Handler(mainLooper)
      val clearRunnable = Runnable {
        try {
          val p = overlayView?.layoutParams as? WindowManager.LayoutParams
          if (p != null) {
            p.flags = p.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
            windowManager?.updateViewLayout(overlayView, p)
          }
        } catch (_: Exception) {}
      }
      keepScreenOnClearHandler = clearHandler
      keepScreenOnClearRunnable = clearRunnable
      clearHandler.postDelayed(clearRunnable, 45_000L)
      Log.d(TAG, "Unified full-screen overlay displayed (totalLock=$isTotalLock, a11yShield=$isA11yShield, pkg=$blockedPkg)")
    } catch (e: Exception) {
      Log.e(TAG, "showOverlay failed: ${e.message}")
    }
  }

  private fun hideLockOverlay() {
    isShowingTotalLockOverlay = false
    isShowingA11yTamperShield = false
    currentOverlayIsTotalLock = false
    currentBlockedPkg = null
    keepScreenOnClearRunnable?.let { keepScreenOnClearHandler?.removeCallbacks(it) }
    keepScreenOnClearRunnable = null
    overlayView?.let {
      try {
        windowManager?.removeView(it)
      } catch (e: Exception) {
        Log.e(TAG, "hideLockOverlay error: ${e.message}")
      }
      overlayView = null
      Log.d(TAG, "Lock overlay hidden")
    }
  }

  override fun onDestroy() {
    hideLockOverlay()
    try {
      serviceScope.cancel()
    } catch (_: Exception) {}
    super.onDestroy()
  }

  companion object {
    const val ACTION_SHOW_APP_BLOCK = "com.example.kidsguard.ACTION_SHOW_APP_BLOCK"
    const val ACTION_SHOW_A11Y_TAMPER_SHIELD = "com.example.kidsguard.ACTION_SHOW_A11Y_TAMPER_SHIELD"
    const val ACTION_HIDE_A11Y_TAMPER_SHIELD = "com.example.kidsguard.ACTION_HIDE_A11Y_TAMPER_SHIELD"
    const val A11Y_SHIELD_PKG = "__a11y_tamper_shield__"
    const val EXTRA_BLOCKED_PACKAGE = "extra_blocked_package"
    const val EXTRA_REASON = "extra_reason"

    @Volatile
    var isShowingTotalLockOverlay: Boolean = false

    @Volatile
    var isShowingA11yTamperShield: Boolean = false

    @Volatile
    var a11yRestoreGraceUntilMs: Long = 0L

    @Volatile
    var a11yPinBypassUntilMs: Long = 0L

    fun isInA11yRestoreGraceWindow(): Boolean = System.currentTimeMillis() < a11yRestoreGraceUntilMs

    fun isInA11yPinBypassWindow(): Boolean = System.currentTimeMillis() < a11yPinBypassUntilMs

    fun cancelA11yRestoreGraceWindow() {
      a11yRestoreGraceUntilMs = 0L
    }

    fun start(context: Context) {
      try {
        val intent = Intent(context, LockOverlayService::class.java)
        context.startService(intent)
      } catch (_: Exception) {}
    }

    fun showBlockedAppFallback(context: Context, packageName: String, reason: String) {
      try {
        val intent = Intent(context, LockOverlayService::class.java).apply {
          action = ACTION_SHOW_APP_BLOCK
          putExtra(EXTRA_BLOCKED_PACKAGE, packageName.trim().lowercase())
          putExtra(EXTRA_REASON, reason)
        }
        context.startService(intent)
      } catch (_: Exception) {}
    }

    fun showA11yTamperShield(context: Context, reason: String? = null) {
      try {
        val intent = Intent(context, LockOverlayService::class.java).apply {
          action = ACTION_SHOW_A11Y_TAMPER_SHIELD
          if (!reason.isNullOrBlank()) {
            putExtra(EXTRA_REASON, reason)
          }
        }
        context.startService(intent)
      } catch (_: Exception) {}
    }

    fun hideA11yTamperShield(context: Context) {
      isShowingA11yTamperShield = false
      a11yRestoreGraceUntilMs = 0L
      try {
        val intent = Intent(context, LockOverlayService::class.java).apply {
          action = ACTION_HIDE_A11Y_TAMPER_SHIELD
        }
        context.startService(intent)
      } catch (_: Exception) {}
    }

    fun stop(context: Context) {
      isShowingTotalLockOverlay = false
      isShowingA11yTamperShield = false
      try {
        val intent = Intent(context, LockOverlayService::class.java)
        context.stopService(intent)
      } catch (_: Exception) {}
    }
  }
}
