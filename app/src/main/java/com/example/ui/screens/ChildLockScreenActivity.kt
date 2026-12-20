package com.example.ui.screens

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import com.example.data.local.KidsGuardDatabase
import com.example.util.DeviceTotalLockManager
import com.example.util.UnifiedLockScreenViewBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class ChildLockScreenActivity : ComponentActivity() {
  private var isUnlocked = false
  private val activityScope = CoroutineScope(Dispatchers.Main + Job())

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext

    DeviceTotalLockManager.activeLockActivityCloser = {
      isUnlocked = true
      try {
        finishAndRemoveTask()
      } catch (_: Exception) {
        finish()
      }
    }

    val isTotalLock = intent.getBooleanExtra("EXTRA_IS_TOTAL_LOCK", true)
    val forceFallback = intent.getBooleanExtra("EXTRA_FORCE_ACTIVITY_FALLBACK", false)
    val blockedPkg = intent.getStringExtra("EXTRA_BLOCKED_PACKAGE")
    val reason = intent.getStringExtra("EXTRA_REASON")
      ?: if (isTotalLock) {
        "Телефон заблокирован родительским контролем KidsGuard.\nРазблокируйте через телефон родителя или введите PIN-код ниже."
      } else {
        "Доступ к приложению ограничен родительским контролем KidsGuard."
      }

    // При блокировке конкретного приложения ChildLockScreenActivity ВСЕГДА остаётся на вершине стека,
    // чтобы Android перевёл заблокированное приложение в onStop() и уничтожил его видео-поверхность,
    // не позволяя смотреть видео в уменьшенном окне или карусели Недавних!
    if (!isTotalLock && !blockedPkg.isNullOrBlank()) {
      com.example.service.KidsGuardAccessibilityService.killBlockedPackageCompletely(applicationContext, blockedPkg)
    } else if (isTotalLock && !forceFallback && Settings.canDrawOverlays(applicationContext) &&
        com.example.service.KidsGuardAccessibilityService.instance != null) {
      isUnlocked = true
      com.example.service.KidsGuardAccessibilityService.instance?.enforceTotalLockFromService(reason)
      finish()
      return
    }
    if (isTotalLock) {
      DeviceTotalLockManager.isTotalLockActivityShowing = true
    }

    window.addFlags(
      WindowManager.LayoutParams.FLAG_FULLSCREEN or
          WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
          WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
          WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
    )
    // Экран блокировки не должен гореть сутками — через 45 секунд разрешаем подсветке
    // погаснуть (сама блокировка остаётся и появится при включении экрана).
    window.decorView.postDelayed({
      try {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
      } catch (_: Exception) {}
    }, 45_000L)

    val lockView = UnifiedLockScreenViewBuilder.buildLockView(
      context = this,
      reasonText = reason,
      isDeviceTotalLock = isTotalLock,
      blockedPackageName = blockedPkg,
      onCloseToHome = if (!isTotalLock) {
        {
          isUnlocked = true
          if (!blockedPkg.isNullOrBlank()) {
            com.example.service.KidsGuardAccessibilityService.killBlockedPackageCompletely(applicationContext, blockedPkg, pauseMediaPlayback = false)
          }
          com.example.service.KidsGuardAccessibilityService.instance?.dismissOverlayFromGatekeeperActivity()
          try {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
              addCategory(Intent.CATEGORY_HOME)
              flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            startActivity(homeIntent)
          } catch (_: Exception) {}
          finishAndRemoveTask()
        }
      } else null,
      onUnlocked = {
        isUnlocked = true
        com.example.service.KidsGuardAccessibilityService.instance?.dismissOverlayFromGatekeeperActivity()
        if (isTotalLock) {
          DeviceTotalLockManager.releaseTotalLock(applicationContext)
        } else if (!blockedPkg.isNullOrBlank()) {
          // После ввода PIN-кода родителя открываем запрошенную программу (или активируем пропуск Настроек)
          com.example.service.KidsGuardAccessibilityService.grantTemporaryPinUnlock(blockedPkg)
          if (blockedPkg != com.example.service.KidsGuardAccessibilityService.SETTINGS_GUARD_PACKAGE_TOKEN) {
            try {
              val launchIntent = packageManager.getLaunchIntentForPackage(blockedPkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
              }
              if (launchIntent != null) {
                startActivity(launchIntent)
              }
            } catch (_: Exception) {}
          }
        }
        finishAndRemoveTask()
      }
    )
    setContentView(lockView)

    // Listen to local DB, 1s authoritative lock state, and P2P UNLOCK commands (with Direct Boot safety)
    activityScope.launch(Dispatchers.IO) {
      val userUnlocked = try {
        com.example.util.DeviceSecurityPermissionHelper.isUserUnlockedNow(applicationContext)
      } catch (_: Exception) {
        true
      }
      val dao = if (userUnlocked) {
        runCatching { KidsGuardDatabase.getDatabase(applicationContext).kidsGuardDao() }.getOrNull()
      } else null
      val cloudSync = if (userUnlocked) {
        runCatching { com.example.data.cloud.CloudSyncManager(applicationContext) }.getOrNull()
      } else null

      launch {
        while (isActive && !isUnlocked) {
          delay(800L)
          val bootCfg = com.example.util.BootPrefs.load(applicationContext)
          val cfg = dao?.let { runCatching { it.getFamilyConfigOnce() }.getOrNull() }
          val isChild = cfg?.selectedRole == "CHILD" || bootCfg.role == "CHILD" || bootCfg.permanentHardwareRole == "CHILD"
          if (!isChild) {
            isUnlocked = true
            launch(Dispatchers.Main) { finishAndRemoveTask() }
            break
          }
          val cid = cfg?.thisDeviceChildId?.takeIf { it > 0L }
            ?: bootCfg.childId.takeIf { it > 0L }
            ?: cfg?.currentActiveChildId?.takeIf { it > 0L }
            ?: 1L
          if (isTotalLock) {
            val authLocked = com.example.data.cloud.RealtimeCloudRelay.getAuthoritativeLock(cid)?.first
            val localLocked = com.example.util.BootPrefs.isDeviceLocked(applicationContext)
            if (authLocked == false || !localLocked) {
              isUnlocked = true
              runCatching { dao?.setChildDeviceLocked(cid, false) }
              launch(Dispatchers.Main) { finishAndRemoveTask() }
              break
            }
          } else if (!blockedPkg.isNullOrBlank() &&
            blockedPkg != com.example.service.KidsGuardAccessibilityService.SETTINGS_GUARD_PACKAGE_TOKEN
          ) {
            // Pro 26: Проверяем ВСЕ 3 вида ограничений (ручной блок, лимит приложения, общий дневной лимит),
            // иначе экран блокировки по лимиту времени закрывался сам через 0.8 сек!
            val cleanPkg = blockedPkg.trim().lowercase()
            val todayIso = com.example.util.DeviceUsageTracker.currentDateIso()
            val appEntity = dao?.let { runCatching { it.getAppByPackageOnce(cid, blockedPkg) }.getOrNull() }
            val childEntity = dao?.let { runCatching { it.getChildByIdOnce(cid) }.getOrNull() }
            val isBlockedNow = (appEntity?.isBlocked == true) || com.example.util.BootPrefs.isPackageBlocked(applicationContext, cleanPkg)
            val appLimitNow = (appEntity?.dailyLimitMinutes ?: 0).takeIf { it > 0 }
              ?: (com.example.util.BootPrefs.getAppLimitsMap(applicationContext)[cleanPkg] ?: 0)
            val appUsedNow = maxOf(
              appEntity?.usedMinutesToday ?: 0,
              com.example.util.BootPrefs.getAppUsedMinutesTodayMap(applicationContext, todayIso)[cleanPkg] ?: 0
            )
            val dailyLimitNow = (childEntity?.dailyScreenLimitMinutes ?: 0).takeIf { it > 0 }
              ?: com.example.util.BootPrefs.getDailyScreenLimitMinutes(applicationContext)
            val dailyUsedNow = maxOf(
              childEntity?.usedScreenTimeMinutes ?: 0,
              com.example.util.BootPrefs.getDailyScreenUsedMinutesToday(applicationContext, todayIso)
            )
            val hasPinPass = com.example.service.KidsGuardAccessibilityService.isPackageTemporarilyUnlocked(cleanPkg)
            val activeRestriction = com.example.util.BootPrefs.evaluateAutonomousAppRestriction(
              isAppBlocked = isBlockedNow,
              appLimitMinutes = appLimitNow,
              appUsedMinutesToday = appUsedNow,
              dailyScreenLimitMinutes = dailyLimitNow,
              dailyScreenUsedMinutesToday = dailyUsedNow,
              isTemporarilyUnlockedByPin = hasPinPass
            )
            if (activeRestriction == null) {
              isUnlocked = true
              launch(Dispatchers.Main) { finishAndRemoveTask() }
              break
            }
          }
        }
      }

      if (dao != null) {
        dao.getFamilyConfig().collectLatest { cfg ->
          if (cfg == null || cfg.selectedRole != "CHILD") {
            isUnlocked = true
            launch(Dispatchers.Main) { finishAndRemoveTask() }
            return@collectLatest
          }
          val childId = cfg.thisDeviceChildId.takeIf { it > 0 } ?: cfg.currentActiveChildId
          if (childId > 0) {
            if (isTotalLock) {
              launch {
                dao.getChildById(childId).collectLatest { child ->
                  val authLocked = com.example.data.cloud.RealtimeCloudRelay.getAuthoritativeLock(childId)?.first
                  val effectivelyLocked = authLocked ?: (child?.isDeviceLocked ?: true)
                  if (child != null && !effectivelyLocked) {
                    isUnlocked = true
                    launch(Dispatchers.Main) { finishAndRemoveTask() }
                  }
                }
              }
            }
            if (cloudSync != null) {
              launch {
                cloudSync.observeRemoteCommands(childId).collectLatest { cmdPair ->
                  if (cmdPair?.first == "UNLOCK" || (cmdPair?.first == "UNBLOCK_APP" && cmdPair.second.trim() == blockedPkg)) {
                    isUnlocked = true
                    if (cmdPair.first == "UNLOCK") {
                      com.example.data.cloud.RealtimeCloudRelay.publishAuthoritativeLock(childId, false)
                      dao.setChildDeviceLocked(childId, false)
                    }
                    launch(Dispatchers.Main) { finishAndRemoveTask() }
                  }
                }
              }
            }
          }
        }
      }
    }
  }

  override fun onDestroy() {
    if (intent?.getBooleanExtra("EXTRA_IS_TOTAL_LOCK", true) == true) {
      DeviceTotalLockManager.isTotalLockActivityShowing = false
    }
    if (DeviceTotalLockManager.activeLockActivityCloser != null) {
      DeviceTotalLockManager.activeLockActivityCloser = null
    }
    super.onDestroy()
  }

  @Deprecated("Deprecated in Java")
  override fun onBackPressed() {}

  override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
    if (keyCode == KeyEvent.KEYCODE_BACK ||
        keyCode == KeyEvent.KEYCODE_HOME ||
        keyCode == KeyEvent.KEYCODE_APP_SWITCH) {
      return true
    }
    return super.onKeyDown(keyCode, event)
  }

  companion object {
    fun launch(
      context: Context,
      reason: String = "Экран заблокирован родительским контролем KidsGuard",
      isDeviceTotalLock: Boolean = true,
      blockedPackageName: String? = null,
      forceActivityFallback: Boolean = false
    ) {
      if (isDeviceTotalLock &&
          !forceActivityFallback &&
          Settings.canDrawOverlays(context.applicationContext) &&
          com.example.service.KidsGuardAccessibilityService.instance != null) {
        com.example.service.KidsGuardAccessibilityService.instance?.enforceTotalLockFromService(reason)
        return
      }
      if (!isDeviceTotalLock) {
        if (!blockedPackageName.isNullOrBlank()) {
          com.example.service.KidsGuardAccessibilityService.killBlockedPackageCompletely(context.applicationContext, blockedPackageName)
        }
        try {
          val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
          }
          context.startActivity(homeIntent)
        } catch (_: Exception) {}
      }
      val intent = Intent(context, ChildLockScreenActivity::class.java).apply {
        putExtra("EXTRA_REASON", reason)
        putExtra("EXTRA_IS_TOTAL_LOCK", isDeviceTotalLock)
        putExtra("EXTRA_FORCE_ACTIVITY_FALLBACK", forceActivityFallback)
        if (!blockedPackageName.isNullOrBlank()) {
          putExtra("EXTRA_BLOCKED_PACKAGE", blockedPackageName)
        }
        addFlags(
          Intent.FLAG_ACTIVITY_NEW_TASK or
              Intent.FLAG_ACTIVITY_CLEAR_TOP or
              Intent.FLAG_ACTIVITY_SINGLE_TOP or
              Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
              Intent.FLAG_ACTIVITY_NO_ANIMATION
        )
      }
      try {
        context.startActivity(intent)
      } catch (_: Exception) {}
    }
  }
}
