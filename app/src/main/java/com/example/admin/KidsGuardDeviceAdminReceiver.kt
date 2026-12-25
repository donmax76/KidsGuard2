package com.example.admin

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast

class KidsGuardDeviceAdminReceiver : DeviceAdminReceiver() {
  override fun onEnabled(context: Context, intent: Intent) {
    super.onEnabled(context, intent)
    com.example.util.DeviceSecurityPermissionHelper.setUninstallBlocked(context, true)
    Toast.makeText(context, "Защита от удаления KidsGuard активирована", Toast.LENGTH_SHORT).show()
  }

  override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
    try {
      val appCtx = context.applicationContext
      com.example.util.DeviceControlDebugger.logEventImmediate(
        action = "ПОПЫТКА_ОТКЛЮЧИТЬ_АДМИНА",
        details = "На телефоне ребёнка открыта попытка деактивировать Администратора устройства KidsGuard",
        status = "BLOCKED",
        source = "CHILD"
      )
      com.example.util.SosEmergencySender.sendTamperAlert(
        context = appCtx,
        alertType = "TAMPER_ADMIN_ATTEMPT",
        title = "🚨 Попытка отключить Администратора устройства!",
        message = "Ребёнок пытается деактивировать защиту от удаления KidsGuard в Настройках.",
        minIntervalMs = 10_000L
      )
      val boot = com.example.util.BootPrefs.load(appCtx)
      val cid = boot.childId.takeIf { it > 0L } ?: 1L
      com.example.service.KidsGuardBackgroundService.start(appCtx, cid, enableProjectionFgs = false)
      com.example.receiver.KidsGuardWatchdogReceiver.scheduleWatchdog(appCtx, 15_000L)
      if (com.example.util.BootPrefs.isDeviceLocked(appCtx)) {
        com.example.util.DeviceTotalLockManager.enforceTotalLock(
          appCtx,
          "Экран заблокирован родителем! Отключение защиты запрещено."
        )
      } else if (
        com.example.util.BootPrefs.isProtectSettingsEnabled(appCtx) &&
        !com.example.service.KidsGuardAccessibilityService.shouldBypassSettingsGuard(
          com.example.util.DeviceSecurityPermissionHelper.isSettingUpPermissions
        )
      ) {
        com.example.ui.screens.ChildLockScreenActivity.launch(
          context = appCtx,
          reason = "🛡️ Администратор устройства защищён KidsGuard!\nОтключение защиты запрещено. Уведомление отправлено родителю.\nДля входа введите PIN-код родителя.",
          isDeviceTotalLock = false,
          blockedPackageName = com.example.service.KidsGuardAccessibilityService.SETTINGS_GUARD_PACKAGE_TOKEN
        )
      }
    } catch (_: Exception) {}
    return "Внимание! KidsGuard защищён родительским контролем. Уведомление об этой попытке уже отправлено родителю!"
  }

  override fun onDisabled(context: Context, intent: Intent) {
    super.onDisabled(context, intent)
    try {
      val appCtx = context.applicationContext
      com.example.util.DeviceControlDebugger.logEventImmediate(
        action = "АДМИН_ОТКЛЮЧЁН_ТРЕВОГА",
        details = "Администратор устройства KidsGuard был отключён на телефоне ребёнка",
        status = "ERROR",
        source = "CHILD"
      )
      com.example.util.SosEmergencySender.sendTamperAlert(
        context = appCtx,
        alertType = "TAMPER_ADMIN_DISABLED",
        title = "🚨 Администратор устройства ОТКЛЮЧЁН!",
        message = "Защита от удаления KidsGuard была деактивирована на телефоне ребёнка.",
        minIntervalMs = 5_000L
      )
    } catch (_: Exception) {}
    Toast.makeText(context, "Администратор устройства отключен — родитель уведомлён", Toast.LENGTH_SHORT).show()
  }
}
