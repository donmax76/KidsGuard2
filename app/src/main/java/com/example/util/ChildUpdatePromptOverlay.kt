package com.example.util

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.example.service.KidsGuardAccessibilityService
import com.example.service.LockOverlayService
import java.io.File

private const val TAG = "ChildUpdatePrompt"

/**
 * Интерактивное окно обновления поверх любого экрана ребёнка (через SYSTEM_ALERT_WINDOW).
 * Решает проблему блокировки фонового запуска установщика (Android 10–16 BAL / Xiaomi MIUI):
 * 1) Появляется поверх любого приложения сразу после скачивания APK (или при разблокировке экрана).
 * 2) Ребёнок нажимает крупную кнопку «Обновить сейчас».
 * 3) Оверлей мгновенно скрывается (чтобы защита от tapjacking не мешала системному окну)
 *    и из живого клика пользователя открывается системный установщик Android!
 */
object ChildUpdatePromptOverlay {
  private const val KEY_PENDING_APK_PATH = "pending_ready_apk_path"
  private const val KEY_PENDING_VERSION = "pending_ready_version"
  private const val KEY_PENDING_SAVED_AT = "pending_ready_saved_at_ms"

  private val mainHandler = Handler(Looper.getMainLooper())
  private var overlayView: View? = null
  private var windowManager: WindowManager? = null
  private var snoozeRunnable: Runnable? = null

  fun savePendingReadyUpdate(context: Context, apkPath: String, targetVersion: String) {
    try {
      context.applicationContext
        .getSharedPreferences(ApkUpdateInstaller.OTA_PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putString(KEY_PENDING_APK_PATH, apkPath)
        .putString(KEY_PENDING_VERSION, targetVersion)
        .putLong(KEY_PENDING_SAVED_AT, System.currentTimeMillis())
        .apply()
    } catch (_: Exception) {}
  }

  fun clearPendingReadyUpdate(context: Context) {
    try {
      context.applicationContext
        .getSharedPreferences(ApkUpdateInstaller.OTA_PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .remove(KEY_PENDING_APK_PATH)
        .remove(KEY_PENDING_VERSION)
        .remove(KEY_PENDING_SAVED_AT)
        .apply()
    } catch (_: Exception) {}
    dismiss()
  }

  /**
   * Вызывается при разблокировке экрана (ACTION_USER_PRESENT) или пробуждении:
   * если родитель отправил обновление пока экран был выключен, окно сразу всплывёт!
   */
  fun showIfPendingOnUnlock(context: Context) {
    try {
      val appCtx = context.applicationContext
      val prefs = appCtx.getSharedPreferences(ApkUpdateInstaller.OTA_PREFS_NAME, Context.MODE_PRIVATE)
      val apkPath = prefs.getString(KEY_PENDING_APK_PATH, null).orEmpty()
      val targetVer = prefs.getString(KEY_PENDING_VERSION, "").orEmpty()
      if (apkPath.isBlank()) return
      val apkFile = File(apkPath)
      if (!apkFile.exists() || apkFile.length() < 100_000L) {
        clearPendingReadyUpdate(appCtx)
        return
      }
      // Проверяем, не установлена ли уже эта версия
      try {
        val archive = appCtx.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
        val installed = appCtx.packageManager.getPackageInfo(appCtx.packageName, 0)
        val archiveCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
          archive?.longVersionCode ?: 0L
        } else {
          @Suppress("DEPRECATION")
          (archive?.versionCode ?: 0).toLong()
        }
        val installedCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
          installed.longVersionCode
        } else {
          @Suppress("DEPRECATION")
          installed.versionCode.toLong()
        }
        if (archiveCode > 0L && archiveCode <= installedCode) {
          clearPendingReadyUpdate(appCtx)
          return
        }
      } catch (_: Exception) {}

      show(appCtx, apkFile, targetVer.ifBlank { "Новая версия" })
    } catch (e: Exception) {
      Log.w(TAG, "showIfPendingOnUnlock error: ${e.message}")
    }
  }

  fun show(context: Context, apkFile: File, targetVersion: String) {
    val appCtx = context.applicationContext
    if (!apkFile.exists()) return
    savePendingReadyUpdate(appCtx, apkFile.absolutePath, targetVersion)

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(appCtx)) {
      Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted; falling back to ACTION_VIEW / notification")
      ApkUpdateInstaller.launchActionViewFallback(appCtx, apkFile, isSilentChild = false)
      return
    }

    mainHandler.post {
      try {
        dismissInternal()
        // Снимаем любые оверлеи блокировки, чтобы карточка обновления была полностью доступна
        try { LockOverlayService.stop(appCtx) } catch (_: Exception) {}
        try { KidsGuardAccessibilityService.instance?.prepareForSilentUpdate() } catch (_: Exception) {}

        val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
        windowManager = wm

        fun dp(v: Int): Int = TypedValue.applyDimension(
          TypedValue.COMPLEX_UNIT_DIP,
          v.toFloat(),
          appCtx.resources.displayMetrics
        ).toInt()

        val rootCard = LinearLayout(appCtx).apply {
          orientation = LinearLayout.VERTICAL
          setPadding(dp(20), dp(18), dp(20), dp(18))
          background = GradientDrawable().apply {
            setColor(Color.parseColor("#0F172A"))
            cornerRadius = dp(20).toFloat()
            setStroke(dp(2), Color.parseColor("#38BDF8"))
          }
          elevation = dp(14).toFloat()
        }

        val titleView = TextView(appCtx).apply {
          text = "🔄 Доступно обновление KidsGuard Pro"
          setTextColor(Color.WHITE)
          textSize = 17f
          typeface = Typeface.DEFAULT_BOLD
        }

        val versionBadge = TextView(appCtx).apply {
          text = "Новая версия: $targetVersion"
          setTextColor(Color.parseColor("#38BDF8"))
          textSize = 13.5f
          typeface = Typeface.DEFAULT_BOLD
          setPadding(0, dp(4), 0, dp(6))
        }

        val bodyView = TextView(appCtx).apply {
          text = "Родитель отправил обновление программы. Нажмите «Обновить сейчас», затем подтвердите установку в системном окне Android."
          setTextColor(Color.parseColor("#CBD5E1"))
          textSize = 13.5f
          setPadding(0, 0, 0, dp(16))
        }

        val buttonsRow = LinearLayout(appCtx).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.CENTER_VERTICAL
        }

        val updateBtn = Button(appCtx).apply {
          text = "⬇️ Обновить сейчас"
          isAllCaps = false
          setTextColor(Color.WHITE)
          textSize = 14.5f
          typeface = Typeface.DEFAULT_BOLD
          background = GradientDrawable().apply {
            setColor(Color.parseColor("#10B981"))
            cornerRadius = dp(12).toFloat()
          }
          setPadding(dp(16), dp(12), dp(16), dp(12))
          setOnClickListener {
            // 1. Сначала мгновенно убираем оверлей, чтобы Android tapjacking-защита НЕ блокировала кнопку «Установить»!
            dismissInternal()
            launchInteractiveInstaller(appCtx, apkFile)
          }
        }

        val laterBtn = Button(appCtx).apply {
          text = "Позже"
          isAllCaps = false
          setTextColor(Color.parseColor("#94A3B8"))
          textSize = 13.5f
          background = GradientDrawable().apply {
            setColor(Color.parseColor("#1E293B"))
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), Color.parseColor("#334155"))
          }
          setPadding(dp(14), dp(12), dp(14), dp(12))
          setOnClickListener {
            dismissInternal()
            // Напоминаем через 5 минут, если обновление всё ещё не установлено
            snoozeRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable { showIfPendingOnUnlock(appCtx) }
            snoozeRunnable = r
            mainHandler.postDelayed(r, 5L * 60_000L)
          }
        }

        val updateLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.5f).apply {
          marginEnd = dp(10)
        }
        val laterLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f)
        buttonsRow.addView(updateBtn, updateLp)
        buttonsRow.addView(laterBtn, laterLp)

        rootCard.addView(titleView)
        rootCard.addView(versionBadge)
        rootCard.addView(bodyView)
        rootCard.addView(buttonsRow)

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
          @Suppress("DEPRECATION")
          WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
          WindowManager.LayoutParams.MATCH_PARENT,
          WindowManager.LayoutParams.WRAP_CONTENT,
          overlayType,
          WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
          PixelFormat.TRANSLUCENT
        ).apply {
          gravity = Gravity.CENTER
          horizontalMargin = 0.04f
        }

        val container = LinearLayout(appCtx).apply {
          orientation = LinearLayout.VERTICAL
          setPadding(dp(16), dp(16), dp(16), dp(16))
          addView(
            rootCard,
            LinearLayout.LayoutParams(
              LinearLayout.LayoutParams.MATCH_PARENT,
              LinearLayout.LayoutParams.WRAP_CONTENT
            )
          )
        }

        wm.addView(container, params)
        overlayView = container
        DeviceControlDebugger.logEvent(
          "OTA_ОКНО_ПОКАЗАНО",
          "На экране ребёнка открыто окно обновления KidsGuard Pro ($targetVersion)",
          "SUCCESS",
          "CHILD"
        )
      } catch (e: Exception) {
        Log.e(TAG, "Failed to show update overlay: ${e.message}", e)
        ApkUpdateInstaller.launchActionViewFallback(appCtx, apkFile, isSilentChild = false)
      }
    }
  }

  private fun launchInteractiveInstaller(context: Context, apkFile: File) {
    try {
      ApkUpdateInstaller.isInstallingUpdate = true
      KidsGuardAccessibilityService.instance?.prepareForSilentUpdate()

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
        DeviceSecurityPermissionHelper.isSettingUpPermissions = true
        Toast.makeText(
          context,
          "Включите «Разрешить установку из этого источника», затем нажмите Назад",
          Toast.LENGTH_LONG
        ).show()
        val permIntent = Intent(
          Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
          Uri.parse("package:${context.packageName}")
        ).apply {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(permIntent)
        return
      }

      val apkUri: Uri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        apkFile
      )
      val installIntent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(apkUri, "application/vnd.android.package-archive")
        putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
      context.startActivity(installIntent)
      DeviceControlDebugger.logEvent(
        "OTA_УСТАНОВЩИК_ОТКРЫТ",
        "Ребёнок нажал «Обновить сейчас» — открыт системный установщик Android",
        "SUCCESS",
        "CHILD"
      )
    } catch (e: Exception) {
      Log.e(TAG, "launchInteractiveInstaller failed: ${e.message}", e)
      DeviceControlDebugger.logEvent(
        "OTA_ОШИБКА_ЗАПУСКА",
        "Не удалось открыть установщик по кнопке: ${e.message}",
        "ERROR",
        "CHILD"
      )
      ApkUpdateInstaller.launchActionViewFallback(context, apkFile, isSilentChild = false)
    }
  }

  fun dismiss() {
    mainHandler.post { dismissInternal() }
  }

  private fun dismissInternal() {
    val v = overlayView
    val wm = windowManager
    overlayView = null
    if (v != null && wm != null) {
      try {
        wm.removeViewImmediate(v)
      } catch (_: Exception) {
        try { wm.removeView(v) } catch (_: Exception) {}
      }
    }
  }
}
