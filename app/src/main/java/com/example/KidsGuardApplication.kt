package com.example

import android.app.Application
import android.util.Log
import com.example.data.cloud.DirectP2pSocketEngine
import com.example.receiver.KidsGuardWatchdogReceiver
import com.example.service.KidsGuardBackgroundService
import com.example.service.KidsGuardBootJobService
import com.example.util.BootPrefs

private const val TAG = "KidsGuardApp"

/**
 * Ранний системный инициализатор процесса KidsGuard.
 * Гарантирует, что при ЛЮБОМ холодном запуске процесса (после обновления APK через WhatsApp/OTA,
 * перезагрузки, переподключения «Спец. возможностей», выхода из энергосбережения или JobScheduler)
 * устройство ребёнка мгновенно поднимает сетевой движок с актуальным кодом пары и режимом 4G,
 * фоновую службу и сторож — без необходимости открывать главное окно приложения!
 */
class KidsGuardApplication : Application() {

  override fun onCreate() {
    super.onCreate()
    try {
      val appCtx = applicationContext
      com.example.util.DeviceControlDebugger.init(appCtx)
      installGlobalCrashRecorder(appCtx)
      DirectP2pSocketEngine.appContext = appCtx
      if (com.example.location.LiveLocationTracker.isEmulator()) return

      val boot = BootPrefs.load(appCtx)
      val isChild = boot.permanentHardwareRole == "CHILD" || boot.role == "CHILD"
      if (!isChild) return

      val childId = boot.childId.takeIf { it > 0L } ?: 1L
      DirectP2pSocketEngine.setAllowMobileData(boot.allowMobileData)
      if (boot.pairingCode.length >= 6) {
        DirectP2pSocketEngine.updateBoundPairingCode(boot.pairingCode)
      }
      DirectP2pSocketEngine.startEngine("CHILD", childId)

      KidsGuardWatchdogReceiver.scheduleWatchdog(appCtx)
      KidsGuardBootJobService.scheduleAll(appCtx)
      // v3.3.37 Pro 13: НЕ вызываем startForegroundService() из Application.onCreate() — на Android 12–16 / MIUI
      // ранний вызов FGS до входа в разрешённый компонент (BootCompletedReceiver / AccessibilityService / MainActivity)
      // создаёт гонку и может выбросить ForegroundServiceStartNotAllowedException.
      if (shouldStartForegroundServiceFromApplicationOnCreate() && !KidsGuardBackgroundService.isRunning) {
        KidsGuardBackgroundService.start(appCtx, childId, enableProjectionFgs = false)
      }
      Log.i(TAG, "KidsGuardApplication child bootstrap armed (childId=$childId, allowMobile=${boot.allowMobileData})")
    } catch (e: Exception) {
      Log.w(TAG, "KidsGuardApplication bootstrap notice: ${e.message}")
    }
  }

  private fun installGlobalCrashRecorder(appCtx: android.content.Context) {
    try {
      if (crashHandlerInstalled) return
      crashHandlerInstalled = true
      val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
      Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
        try {
          com.example.util.XiaomiDiagnosticsHelper.recordUncaughtException(appCtx, thread, throwable)
        } catch (_: Throwable) {}
        try {
          previousHandler?.uncaughtException(thread, throwable)
        } catch (_: Throwable) {}
      }
    } catch (_: Exception) {}
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    try {
      val aggressive = shouldAggressivelyTrimMemory(level)
      if (aggressive || level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
        com.example.util.ScreenShotManager.trimMemoryCaches(aggressive = aggressive)
        com.example.ui.components.trimHdMapTileMemoryCache(aggressive = aggressive)
      }
    } catch (_: Exception) {}
  }

  override fun onLowMemory() {
    super.onLowMemory()
    try {
      com.example.util.ScreenShotManager.trimMemoryCaches(aggressive = true)
      com.example.ui.components.trimHdMapTileMemoryCache(aggressive = true)
    } catch (_: Exception) {}
  }

  companion object {
    @Volatile
    private var crashHandlerInstalled = false

    internal fun shouldStartForegroundServiceFromApplicationOnCreate(): Boolean = false

    internal fun shouldAggressivelyTrimMemory(level: Int): Boolean {
      return level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
        level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
        level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
    }
  }
}
