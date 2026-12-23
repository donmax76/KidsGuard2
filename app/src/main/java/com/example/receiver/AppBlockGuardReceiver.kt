package com.example.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.service.KidsGuardAccessibilityService
import com.example.util.BootPrefs
import com.example.util.DeviceSecurityPermissionHelper
import com.example.util.PrivilegedRightsController

private const val TAG = "AppBlockGuardReceiver"

/**
 * Высокоприоритетный защитный BroadcastReceiver (Pro.91):
 * - Мгновенно синхронизирует правила блокировки при командах родителя (ACTION_ENFORCE_BLOCK_RULES):
 *   применяет OS Package Suspend (если Device Owner), обновляет кэш Accessibility (0 мс) и гасит процесс.
 * - Перехватывает установку/переустановку пакетов (PACKAGE_ADDED / PACKAGE_REPLACED):
 *   если пакет в чёрном списке — замораживает его сразу до первого запуска.
 * - При разблокировке экрана (USER_PRESENT) проверяет и авто-восстанавливает «Спец. возможности»
 *   (если выдано право WRITE_SECURE_SETTINGS), не допуская перехода на медленный 5–10с фолбэк.
 */
class AppBlockGuardReceiver : BroadcastReceiver() {

  override fun onReceive(context: Context, intent: Intent?) {
    val appCtx = context.applicationContext
    val boot = BootPrefs.load(appCtx)
    val isChild = boot.permanentHardwareRole == "CHILD" || boot.role == "CHILD"
    if (!isChild) return

    when (intent?.action) {
      ACTION_ENFORCE_BLOCK_RULES -> {
        val pkg = intent.getStringExtra(EXTRA_PACKAGE_NAME)?.trim().orEmpty()
        val blocked = intent.getBooleanExtra(EXTRA_IS_BLOCKED, false)
        if (pkg.isNotBlank()) {
          BootPrefs.saveBlockedPackage(appCtx, pkg, blocked, explicit = true)
          PrivilegedRightsController.applyOsPackageSuspension(appCtx, pkg, blocked)
          if (blocked) {
            KidsGuardAccessibilityService.killBlockedPackageCompletely(appCtx, pkg, pauseMediaPlayback = false)
          }
          KidsGuardAccessibilityService.syncSinglePackageBlockState(appCtx, pkg, blocked)
          Log.i(TAG, "Broadcast enforced block state: pkg=$pkg blocked=$blocked")
        } else {
          val allBlocked = BootPrefs.getBlockedPackages(appCtx)
          PrivilegedRightsController.syncBlockedPackagesWithOs(appCtx, allBlocked)
        }
      }

      Intent.ACTION_PACKAGE_ADDED,
      Intent.ACTION_PACKAGE_REPLACED,
      Intent.ACTION_PACKAGE_CHANGED -> {
        val pkg = intent.data?.schemeSpecificPart?.trim().orEmpty()
        if (pkg.isNotBlank() && BootPrefs.isPackageBlocked(appCtx, pkg)) {
          PrivilegedRightsController.applyOsPackageSuspension(appCtx, pkg, true)
          KidsGuardAccessibilityService.killBlockedPackageCompletely(appCtx, pkg, pauseMediaPlayback = false)
          KidsGuardAccessibilityService.syncSinglePackageBlockState(appCtx, pkg, true)
          Log.w(TAG, "Blocked package added/changed — re-suspended immediately: $pkg")
        }
      }

      Intent.ACTION_USER_PRESENT -> {
        val allBlocked = BootPrefs.getBlockedPackages(appCtx)
        if (allBlocked.isNotEmpty()) {
          PrivilegedRightsController.syncBlockedPackagesWithOs(appCtx, allBlocked)
        }
        if (!KidsGuardAccessibilityService.isAccessibilityEnabled() &&
            PrivilegedRightsController.isWriteSecureSettingsGranted(appCtx)) {
          DeviceSecurityPermissionHelper.restoreAccessibilityServiceAfterOta(appCtx)
        }
      }
    }
  }

  companion object {
    const val ACTION_ENFORCE_BLOCK_RULES = "com.example.kidsguard.ACTION_ENFORCE_BLOCK_RULES"
    const val EXTRA_PACKAGE_NAME = "extra_package_name"
    const val EXTRA_IS_BLOCKED = "extra_is_blocked"

    fun sendEnforceBroadcast(context: Context, packageName: String, isBlocked: Boolean) {
      try {
        val appCtx = context.applicationContext
        val intent = Intent(ACTION_ENFORCE_BLOCK_RULES).apply {
          setPackage(appCtx.packageName)
          putExtra(EXTRA_PACKAGE_NAME, packageName)
          putExtra(EXTRA_IS_BLOCKED, isBlocked)
        }
        appCtx.sendBroadcast(intent)
      } catch (e: Exception) {
        Log.w(TAG, "sendEnforceBroadcast warning: ${e.message}")
      }
    }
  }
}
