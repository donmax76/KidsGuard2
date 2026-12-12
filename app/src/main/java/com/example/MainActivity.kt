package com.example

import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import com.example.data.local.KidsGuardDatabase
import com.example.service.KidsGuardBackgroundService
import com.example.service.LockOverlayService
import com.example.ui.MainScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.theme.Slate950
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
  private val locationPermissionLauncher = registerForActivityResult(
    androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
  ) {
    syncServicesWithCurrentRole()
  }

  override fun attachBaseContext(newBase: android.content.Context) {
    val res = newBase.resources
    val config = android.content.res.Configuration(res.configuration)
    var changed = false
    if (config.fontScale != 1.0f) {
      config.fontScale = 1.0f
      changed = true
    }
    val dm = res.displayMetrics
    val shortPx = minOf(dm.widthPixels, dm.heightPixels)
    val shortDp = minOf(config.screenWidthDp, config.screenHeightDp)
    if (shortPx > 0 && shortDp in 1..388) {
      val targetDpi = ((shortPx / 392f) * 160f).toInt().coerceIn(220, dm.densityDpi)
      if (config.densityDpi != targetDpi) {
        config.densityDpi = targetDpi
        changed = true
      }
    }
    val contextToUse = if (changed) newBase.createConfigurationContext(config) else newBase
    super.attachBaseContext(contextToUse)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      window.attributes = window.attributes.apply {
        layoutInDisplayCutoutMode =
          android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
      }
    }
    com.example.util.ScreenShotManager.restorePersistentLiveStreamState(applicationContext)
    handleSessionInstallerIntent(intent)

    if (!com.example.location.LiveLocationTracker.isEmulator()) {
      syncServicesWithCurrentRole()
    }

    setContent {
      MyApplicationTheme(darkTheme = true) {
        Surface(
          modifier = Modifier.fillMaxSize(),
          color = Slate950
        ) {
          MainScreen()
        }
      }
    }
  }

  fun requestChildLocationPermissionsIfNeeded() {
    if (com.example.location.LiveLocationTracker.isEmulator()) return
    val hasLoc = com.example.util.DeviceSecurityPermissionHelper.hasLocationPermission(this)
    if (!hasLoc) {
      try {
        locationPermissionLauncher.launch(
          arrayOf(
            android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.ACCESS_COARSE_LOCATION
          )
        )
      } catch (_: Exception) {}
    }
  }

  override fun onResume() {
    super.onResume()
    com.example.util.ScreenShotManager.restorePersistentLiveStreamState(applicationContext)
    if (!com.example.location.LiveLocationTracker.isEmulator()) {
      syncServicesWithCurrentRole()
      requestPowerStatsOnce()
    }
  }

  /**
   * При открытии приложения родителя: гарантируем подключение глобального сокета,
   * сразу шлём PING активному ребёнку и один раз просим статистику энергии.
   */
  private fun requestPowerStatsOnce() {
    try {
      com.example.data.cloud.DirectP2pSocketEngine.appContext = applicationContext
      com.example.data.cloud.DirectP2pSocketEngine.ensureConnectedAndWake()
    } catch (_: Exception) {}
    lifecycleScope.launch(Dispatchers.IO) {
      try {
        val dao = KidsGuardDatabase.getDatabase(applicationContext).kidsGuardDao()
        val cfg = dao.getFamilyConfigOnce()
        if (cfg?.selectedRole != "PARENT") return@launch
        val childId = cfg.currentActiveChildId.takeIf { it > 0L }
          ?: dao.getAllChildrenOnce().firstOrNull()?.id
          ?: return@launch
        if (!com.example.data.cloud.DirectP2pSocketEngine.hasHealthyLiveWan(maxSilentMs = 90_000L)) {
          com.example.data.cloud.DirectP2pSocketEngine.probeOrReconnectWanForWake(
            maxProbeWaitMs = 3_000L,
            maxReconnectWaitMs = 6_000L
          )
        }
        val cloud = com.example.data.cloud.CloudSyncManager(applicationContext)
        cloud.sendRemoteCommand(childId, "PING", "WAKE")
        cloud.sendRemoteCommand(childId, "REQUEST_POWER_STATS", "1")
        com.example.data.cloud.DirectP2pSocketEngine.scanLocalWifiSubnetForChild(childId, force = false)
      } catch (_: Exception) {}
    }
  }

  private fun syncServicesWithCurrentRole() {
    lifecycleScope.launch(Dispatchers.IO) {
      try {
        val dao = KidsGuardDatabase.getDatabase(applicationContext).kidsGuardDao()
        val cfg = dao.getFamilyConfigOnce()
        val bootCfg = com.example.util.BootPrefs.load(applicationContext)
        val isChildPhone = cfg?.selectedRole == "CHILD" || bootCfg.permanentHardwareRole == "CHILD"
        if (isChildPhone) {
          val childId = cfg?.thisDeviceChildId?.takeIf { it > 0 }
            ?: bootCfg.childId.takeIf { it > 0 }
            ?: cfg?.currentActiveChildId?.takeIf { it > 0 }
            ?: 1L
          com.example.util.ScreenShotManager.restorePersistentLiveStreamState(applicationContext)
          KidsGuardBackgroundService.start(
            applicationContext,
            childId,
            enableProjectionFgs = com.example.util.ScreenShotManager.isLiveStreamEnabled(applicationContext)
          )
          window?.decorView?.postDelayed({
            com.example.util.ScreenShotManager.captureActivityDecorView(this@MainActivity)
          }, 400L)
        } else if (cfg?.selectedRole == "PARENT" || bootCfg.permanentHardwareRole == "PARENT") {
          com.example.util.ScreenShotManager.stopMediaProjection(applicationContext, disablePreference = false)
          LockOverlayService.stop(applicationContext)
          KidsGuardBackgroundService.stop(applicationContext)
        }
      } catch (_: Exception) {}
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    handleSessionInstallerIntent(intent)
  }

  private fun handleSessionInstallerIntent(intent: Intent?) {
    if (intent == null) return
    val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)
    if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
      val confirmIntent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
      } else {
        @Suppress("DEPRECATION")
        intent.getParcelableExtra(Intent.EXTRA_INTENT)
      }
      if (confirmIntent != null) {
        confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
          startActivity(confirmIntent)
        } catch (_: Exception) {}
      }
    }
  }
}
