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
      com.example.util.SosEmergencySender.sendTamperAlert(
        context = context.applicationContext,
        alertType = "TAMPER_ADMIN_ATTEMPT",
        title = "🚨 Попытка отключить Администратора устройства!",
        message = "Ребёнок пытается деактивировать защиту от удаления KidsGuard в Настройках.",
        minIntervalMs = 10_000L
      )
      if (com.example.util.BootPrefs.isDeviceLocked(context)) {
        com.example.util.DeviceTotalLockManager.enforceTotalLock(
          context.applicationContext,
          "Экран заблокирован родителем! Отключение защиты запрещено."
        )
      }
    } catch (_: Exception) {}
    return "Внимание! KidsGuard защищён родительским контролем. Уведомление об этой попытке уже отправлено родителю!"
  }

  override fun onDisabled(context: Context, intent: Intent) {
    super.onDisabled(context, intent)
    try {
      com.example.util.SosEmergencySender.sendTamperAlert(
        context = context.applicationContext,
        alertType = "TAMPER_ADMIN_DISABLED",
        title = "🚨 Администратор устройства ОТКЛЮЧЁН!",
        message = "Защита от удаления KidsGuard была деактивирована на телефоне ребёнка.",
        minIntervalMs = 5_000L
      )
    } catch (_: Exception) {}
    Toast.makeText(context, "Администратор устройства отключен — родитель уведомлён", Toast.LENGTH_SHORT).show()
  }
}
