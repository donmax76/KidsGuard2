package com.example.util

import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.example.BuildConfig
import com.example.data.cloud.DirectP2pSocketEngine
import com.example.receiver.BootCompletedReceiver
import com.example.service.KidsGuardAccessibilityService
import com.example.service.LockOverlayService
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject

private const val TAG = "ApkUpdateInstaller"

object ApkUpdateInstaller {

  val CURRENT_APP_VERSION: String = BuildConfig.VERSION_NAME
  const val PARENT_APK_HTTP_PORT: Int = 49154
  const val ACTION_OTA_INSTALL_STATUS: String = "com.example.ACTION_OTA_INSTALL_STATUS"
  const val EXTRA_OTA_CALLBACK_TOKEN: String = "extra_ota_callback_token"
  const val OTA_PREFS_NAME: String = "kidsguard_ota_prefs"

  @Volatile
  private var activeOtaSessionId: Int = -1

  @Volatile
  private var activeOtaCallbackToken: String = ""

  /**
   * Pro 28 Security: Проверяет, что callback ACTION_OTA_INSTALL_STATUS пришёл именно от нашей
   * активной сессии PackageInstaller, а не был подделан посторонним приложением.
   */
  internal fun isAuthorizedOtaCallback(sessionId: Int, token: String): Boolean {
    val expectedSession = activeOtaSessionId
    val expectedToken = activeOtaCallbackToken
    if (expectedSession < 0 || expectedToken.isBlank()) return false
    return sessionId == expectedSession && token == expectedToken
  }

  internal fun registerActiveOtaSession(sessionId: Int, token: String) {
    activeOtaSessionId = sessionId
    activeOtaCallbackToken = token
  }

  /**
   * Pro 28 Security: Белый список доверенных источников OTA APK (GitHub Releases donmax76/KidsGuard2,
   * LIVE_APK_URL сборки или прямой LAN-сервер родителя на порту 49154 в локальной приватной подсети).
   */
  internal fun isTrustedOtaApkUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (trimmed.isBlank()) return false
    val uri = try { java.net.URI(trimmed) } catch (_: Exception) { return false }
    val scheme = uri.scheme?.lowercase().orEmpty()
    val host = uri.host?.lowercase().orEmpty()
    val path = uri.path.orEmpty()
    if (host.isBlank()) return false
    if (scheme == "https") {
      if (host == "github.com" && path.startsWith("/donmax76/KidsGuard2/")) return true
      if (host == "objects.githubusercontent.com" || host == "release-assets.githubusercontent.com") return true
      if (host == "raw.githubusercontent.com" && path.startsWith("/donmax76/KidsGuard2/")) return true
      val liveHost = try { java.net.URI(BuildConfig.LIVE_APK_URL).host?.lowercase().orEmpty() } catch (_: Exception) { "" }
      if (liveHost.isNotBlank() && host == liveHost) return true
      return false
    }
    if (scheme == "http" && uri.port == PARENT_APK_HTTP_PORT) {
      val isPrivateLan = host.startsWith("192.168.") ||
        host.startsWith("10.") ||
        Regex("^172\\.(1[6-9]|2[0-9]|3[0-1])\\..*").matches(host)
      return isPrivateLan
    }
    return false
  }

  // Всегда актуальный файл из репозитория (старая ссылка kappa.lol указывала на устаревшую копию).
  const val PERMANENT_HOSTS_BLOCKER_URL: String =
    "https://raw.githubusercontent.com/donmax76/KidsGuard2/main/hosts_blocker.py"
  const val BACKUP_HOSTS_BLOCKER_URL: String =
    "https://github.com/donmax76/KidsGuard2/raw/main/hosts_blocker.py"
  const val PERMANENT_GITHUB_APK_URL: String =
    "https://github.com/donmax76/KidsGuard2/releases/download/latest/KidsGuard-latest.apk"
  const val BACKUP_GITHUB_APK_URL: String =
    "https://github.com/donmax76/KidsGuard2/releases/latest/download/KidsGuard-latest.apk"
  const val GITHUB_RELEASE_MANIFEST_URL: String =
    "https://github.com/donmax76/KidsGuard2/releases/download/latest/latest-release.json"
  const val GITHUB_RELEASE_MANIFEST_FALLBACK_URL: String =
    "https://github.com/donmax76/KidsGuard2/releases/latest/download/latest-release.json"
  const val FILEBIN_FOLDER_URL: String = PERMANENT_GITHUB_APK_URL

  val PUBLIC_DIRECT_APK_URL: String = PERMANENT_GITHUB_APK_URL
  const val BACKUP_DIRECT_APK_URL: String = BACKUP_GITHUB_APK_URL
  const val AISTUDIO_SHARED_APK_URL: String = "https://ais-pre-ztt4dep7rn6touykp67du6-524198014443.europe-west2.run.app/KidsGuard-latest.apk"

  val SHARED_APK_URL: String = PERMANENT_GITHUB_APK_URL
  val DEV_APK_URL: String = BuildConfig.LIVE_APK_URL
  val PRE_APK_URL: String = BuildConfig.PRE_APK_URL

  internal const val AUTO_RELEASE_CHECK_COOLDOWN_MS: Long = 10L * 60_000L
  internal const val PARENT_AUTO_RELEASE_CHECK_COOLDOWN_MS: Long = 60_000L
  internal const val AUTO_RELEASE_RETRY_BACKOFF_MS: Long = 15L * 60_000L
  internal const val PARENT_AUTO_RELEASE_RETRY_BACKOFF_MS: Long = 3L * 60_000L

  internal fun resolveAutoReleaseCheckCooldownMs(isChildRole: Boolean): Long {
    return if (isChildRole) AUTO_RELEASE_CHECK_COOLDOWN_MS else PARENT_AUTO_RELEASE_CHECK_COOLDOWN_MS
  }

  internal fun resolveAutoReleaseRetryBackoffMs(isChildRole: Boolean): Long {
    return if (isChildRole) AUTO_RELEASE_RETRY_BACKOFF_MS else PARENT_AUTO_RELEASE_RETRY_BACKOFF_MS
  }

  /**
   * Pro 50 / Pro 53: На Android 14–16 (Samsung One UI) BroadcastReceiver и даже AccessibilityService без
   * видимого оверлея могут быть заблокированы системой (BAL) от вызова `startActivity(confirmIntent)`.
   * Поэтому на родителе (`!isSilentChild && !isDeviceOwner`) ВСЕГДА доставляем коллбэк PackageInstaller
   * напрямую в foreground `MainActivity` (`PendingIntent.getActivity`), которая запускает установщик
   * и сразу включает 45-секундный A11y-автокликер!
   */
  internal fun shouldUseActivityPendingIntentForSession(
    isSilentChild: Boolean,
    isDeviceOwner: Boolean,
    isA11yLive: Boolean
  ): Boolean = !isSilentChild && !isDeviceOwner

  private val _pendingForegroundConfirmIntent = kotlinx.coroutines.flow.MutableSharedFlow<Intent>(extraBufferCapacity = 2)
  val pendingForegroundConfirmIntent: kotlinx.coroutines.flow.SharedFlow<Intent> = _pendingForegroundConfirmIntent

  fun dispatchForegroundConfirmIntent(confirmIntent: Intent) {
    _pendingForegroundConfirmIntent.tryEmit(confirmIntent)
  }

  data class GitHubReleaseManifest(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String
  )

  @Volatile
  private var lastGitHubReleaseCheckMs: Long = 0L

  @Volatile
  private var lastAutoAttemptedVersionCode: Int = 0

  @Volatile
  private var lastAutoAttemptedAtMs: Long = 0L

  private val gitHubCheckInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

  /**
   * Pro 48: Парсинг манифеста `latest-release.json` из GitHub Releases.
   * Пропускает только доверенные URL (GitHub Releases `donmax76/KidsGuard2`).
   */
  internal fun parseGitHubReleaseManifest(rawJson: String): GitHubReleaseManifest? {
    return try {
      val obj = org.json.JSONObject(rawJson.trim())
      val code = obj.optInt("versionCode", 0)
      val name = obj.optString("versionName", "").trim()
      if (code <= 0 && name.isBlank()) return null
      val rawUrl = obj.optString("apkUrl", "").trim()
      val safeUrl = if (rawUrl.isNotBlank() && isTrustedOtaApkUrl(rawUrl)) {
        rawUrl
      } else {
        PERMANENT_GITHUB_APK_URL
      }
      GitHubReleaseManifest(
        versionCode = code,
        versionName = name.ifBlank { "3.3.37 Pro $code" },
        apkUrl = safeUrl
      )
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Pro 48: Проверяет, новее ли сборка в GitHub Releases, чем установленный на этом устройстве APK.
   */
  internal fun isRemoteReleaseNewer(
    installedVersionCode: Int,
    installedVersionName: String,
    remoteVersionCode: Int,
    remoteVersionName: String
  ): Boolean {
    if (remoteVersionCode > 0 && installedVersionCode > 0) {
      return remoteVersionCode > installedVersionCode
    }
    if (remoteVersionName.isBlank()) return false
    return !shouldSkipSameOrOlderChildOta(installedVersionName, remoteVersionName)
  }

  /**
   * Pro 48 / Pro 50: Анти-спам и защита от зацикливания автопроверки GitHub Releases
   * (раз в 30 мин на ребёнке, раз в 60с на родителе при открытии).
   */
  internal fun shouldRunAutoGitHubReleaseCheck(
    nowMs: Long,
    lastCheckMs: Long,
    isOtaActive: Boolean,
    forceCheck: Boolean = false,
    minIntervalMs: Long = AUTO_RELEASE_CHECK_COOLDOWN_MS
  ): Boolean {
    if (isOtaActive) return false
    if (forceCheck) return true
    if (lastCheckMs <= 0L) return true
    return (nowMs - lastCheckMs) >= minIntervalMs
  }

  internal fun shouldAttemptAutoInstallForRemoteVersion(
    remoteVersionCode: Int,
    lastAttemptedCode: Int,
    lastAttemptedAtMs: Long,
    nowMs: Long,
    retryBackoffMs: Long = AUTO_RELEASE_RETRY_BACKOFF_MS
  ): Boolean {
    if (remoteVersionCode <= 0) return false
    if (lastAttemptedCode != remoteVersionCode) return true
    return (nowMs - lastAttemptedAtMs) >= retryBackoffMs
  }

  /**
   * Pro 48 / Pro 50: Полностью автоматическая проверка нового релиза на GitHub (latest-release.json)
   * и автоматическая загрузка + установка БЕЗ нажатий на кнопки в приложении:
   * - На телефоне РЕБЁНКА: 100% без нажатий (Device Owner или PackageInstaller + A11y-автокликер;
   *   при выключенном экране тихо скачивает и сам устанавливает в момент разблокировки).
   * - На телефоне РОДИТЕЛЯ: каждые 60с при открытии проверяет GitHub Releases, скачивает новый APK
   *   и открывает установщик напрямую из foreground MainActivity (в обход BAL Android 14–16),
   *   а при включённой A11y на родителе — устанавливает полностью без нажатий!
   */
  fun checkAndAutoInstallGitHubRelease(
    context: Context,
    isChildRole: Boolean,
    childId: Long = 0L,
    forceCheck: Boolean = false
  ) {
    if (com.example.location.LiveLocationTracker.isEmulator()) return
    val appCtx = context.applicationContext
    if (isChildRole && !DirectP2pSocketEngine.isChildNetworkAllowedNow()) return
    val nowMs = System.currentTimeMillis()
    val cooldownMs = resolveAutoReleaseCheckCooldownMs(isChildRole)
    if (!shouldRunAutoGitHubReleaseCheck(
        nowMs = nowMs,
        lastCheckMs = lastGitHubReleaseCheckMs,
        isOtaActive = isOtaInstallWindowActive(nowMs) || _updateProgress.value != null,
        forceCheck = forceCheck,
        minIntervalMs = cooldownMs
      )
    ) {
      return
    }
    if (!gitHubCheckInFlight.compareAndSet(false, true)) return
    lastGitHubReleaseCheckMs = nowMs

    scope.launch {
      try {
        val roleTag = if (isChildRole) "CHILD" else "PARENT"
        val (manifest, fetchErr) = fetchLatestGitHubReleaseManifestWithDiag()
        if (manifest == null) {
          if (!isChildRole) {
            DeviceControlDebugger.logEvent(
              "OTA_GITHUB_ОШИБКА",
              "Не удалось проверить latest-release.json на GitHub ($fetchErr)",
              "WARNING",
              roleTag
            )
          }
          return@launch
        }
        val installedCode = BuildConfig.VERSION_CODE
        val installedName = AppVersionInfo.installedApkVersion(appCtx)
        if (!isRemoteReleaseNewer(installedCode, installedName, manifest.versionCode, manifest.versionName)) {
          _isUpdateAvailable.value = false
          return@launch
        }

        _isUpdateAvailable.value = true
        _updateVersion.value = manifest.versionName
        _latestCloudUrl.value = manifest.apkUrl

        val attemptNow = System.currentTimeMillis()
        if (!shouldAttemptAutoInstallForRemoteVersion(
            remoteVersionCode = manifest.versionCode,
            lastAttemptedCode = lastAutoAttemptedVersionCode,
            lastAttemptedAtMs = lastAutoAttemptedAtMs,
            nowMs = attemptNow,
            retryBackoffMs = resolveAutoReleaseRetryBackoffMs(isChildRole)
          )
        ) {
          return@launch
        }
        lastAutoAttemptedVersionCode = manifest.versionCode
        lastAutoAttemptedAtMs = attemptNow

        Log.i(TAG, "GitHub Release auto-update detected ($roleTag): $installedName ($installedCode) -> ${manifest.versionName} (${manifest.versionCode})")
        DeviceControlDebugger.logEventImmediate(
          "OTA_GITHUB_НАЙДЕНО",
          "Найден новый релиз GitHub v${manifest.versionName} (code=${manifest.versionCode} > $installedCode, роль=$roleTag) — запуск автозагрузки и установки",
          "INFO",
          roleTag
        )
        downloadAndInstallLatestApk(
          context = appCtx,
          customUrl = "${manifest.apkUrl}|$BACKUP_GITHUB_APK_URL",
          isSilentChildUpdate = isChildRole,
          targetChildId = if (isChildRole) childId else 0L,
          targetVersionOverride = manifest.versionName
        )
      } catch (e: Exception) {
        Log.w(TAG, "checkAndAutoInstallGitHubRelease notice: ${e.message}")
      } finally {
        gitHubCheckInFlight.set(false)
      }
    }
  }

  private fun fetchLatestGitHubReleaseManifestWithDiag(): Pair<GitHubReleaseManifest?, String> {
    val urls = listOf(GITHUB_RELEASE_MANIFEST_URL, GITHUB_RELEASE_MANIFEST_FALLBACK_URL)
    val client = DirectP2pSocketEngine.newSharedOkHttpBuilder()
      .connectTimeout(7, java.util.concurrent.TimeUnit.SECONDS)
      .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
      .followRedirects(true)
      .followSslRedirects(true)
      .build()
    var lastErr = "empty"
    for (url in urls) {
      try {
        val req = okhttp3.Request.Builder()
          .url(url)
          .header("Cache-Control", "no-cache")
          .header("Accept", "application/json")
          .build()
        client.newCall(req).execute().use { resp ->
          if (resp.isSuccessful) {
            val body = resp.body?.string().orEmpty()
            val parsed = parseGitHubReleaseManifest(body)
            if (parsed != null) return parsed to "OK"
            lastErr = "parse_failed"
          } else {
            lastErr = "HTTP ${resp.code}"
          }
        }
      } catch (e: Exception) {
        lastErr = "${e.javaClass.simpleName}: ${e.message?.take(60) ?: "error"}"
      }
    }
    return null to lastErr
  }

  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  private val scope = CoroutineScope(Dispatchers.IO.limitedParallelism(3) + SupervisorJob())

  private val _updateProgress = MutableStateFlow<Int?>(null)
  val updateProgress: StateFlow<Int?> = _updateProgress.asStateFlow()

  private val _updateStatusText = MutableStateFlow<String?>(null)
  val updateStatusText: StateFlow<String?> = _updateStatusText.asStateFlow()

  private val _isUpdateAvailable = MutableStateFlow(false)
  val isUpdateAvailable: StateFlow<Boolean> = _isUpdateAvailable.asStateFlow()

  private val _updateVersion = MutableStateFlow(BuildConfig.VERSION_NAME)
  val updateVersion: StateFlow<String> = _updateVersion.asStateFlow()

  private val _latestCloudUrl = MutableStateFlow(PERMANENT_GITHUB_APK_URL)
  val latestCloudUrl: StateFlow<String> = _latestCloudUrl.asStateFlow()

  const val DEFAULT_OTA_INSTALL_WINDOW_MS: Long = 90_000L

  @Volatile
  var isInstallingUpdate: Boolean = false

  @Volatile
  var isSilentChildInstall: Boolean = false

  @Volatile
  private var lastInstallStartMs: Long = 0L

  @Volatile
  var otaInstallWindowUntilMs: Long = 0L

  fun markOtaInstallWindowActive(durationMs: Long = DEFAULT_OTA_INSTALL_WINDOW_MS) {
    val nowMs = System.currentTimeMillis()
    isInstallingUpdate = true
    lastInstallStartMs = nowMs
    val newDeadline = nowMs + durationMs.coerceAtLeast(15_000L)
    if (newDeadline > otaInstallWindowUntilMs) {
      otaInstallWindowUntilMs = newDeadline
    }
  }

  fun clearOtaInstallWindow() {
    isInstallingUpdate = false
    isSilentChildInstall = false
    otaInstallWindowUntilMs = 0L
  }

  fun isOtaInstallWindowActive(nowMs: Long = System.currentTimeMillis()): Boolean {
    return isOtaInstallWindowActiveAt(
      isInstalling = isInstallingUpdate,
      windowUntilMs = otaInstallWindowUntilMs,
      installStartedAtMs = lastInstallStartMs,
      nowMs = nowMs
    )
  }

  internal fun isOtaInstallWindowActiveAt(
    isInstalling: Boolean,
    windowUntilMs: Long,
    installStartedAtMs: Long,
    nowMs: Long
  ): Boolean {
    if (!isInstalling) return false
    if (windowUntilMs > 0L) return nowMs <= windowUntilMs
    if (installStartedAtMs > 0L) return (nowMs - installStartedAtMs) in 0L..120_000L
    return true
  }

  /**
   * Pro 25: При отмене установки проверкой Google Play Protect / системой
   * (`STATUS_FAILURE_ABORTED`, `STATUS_FAILURE_BLOCKED`, `INSTALL_FAILED_VERIFICATION_FAILURE`)
   * НЕ запускаем слепой резервный ACTION_VIEW в цикле — вместо этого показываем понятную карточку повтора.
   */
  internal fun shouldFallbackToActionViewOnInstallerFailure(
    status: Int,
    statusMessage: String?
  ): Boolean {
    if (status == PackageInstaller.STATUS_FAILURE_ABORTED ||
      status == PackageInstaller.STATUS_FAILURE_BLOCKED
    ) {
      return false
    }
    val msgUp = statusMessage.orEmpty().uppercase()
    if (msgUp.contains("INSTALL_FAILED_VERIFICATION_FAILURE") ||
      msgUp.contains("VERIFICATION_FAILURE") ||
      msgUp.contains("INSTALL NOT ALLOWED") ||
      msgUp.contains("USER_CANCELED") ||
      msgUp.contains("ABORTED") ||
      msgUp.contains("PLAY PROTECT")
    ) {
      return false
    }
    return true
  }

  internal fun isPlayProtectVerificationAbort(
    status: Int,
    statusMessage: String?
  ): Boolean {
    val msgUp = statusMessage.orEmpty().uppercase()
    return status == PackageInstaller.STATUS_FAILURE_BLOCKED ||
      msgUp.contains("VERIFICATION_FAILURE") ||
      msgUp.contains("INSTALL NOT ALLOWED") ||
      msgUp.contains("PLAY PROTECT") ||
      status == PackageInstaller.STATUS_FAILURE_ABORTED
  }

  @Volatile
  private var parentApkServerSocket: ServerSocket? = null

  private val isParentApkServerRunning = java.util.concurrent.atomic.AtomicBoolean(false)

  fun normalizeVersion(ver: String?): String {
    if (ver.isNullOrBlank()) return ""
    return ver.lowercase()
      .replace("version", "")
      .replace("pro", "")
      .replace("v", "")
      .trim()
  }

  /**
   * Compares two semantic version strings (e.g. "3.2.3 Pro" vs "3.2.4 Pro").
   * Returns < 0 if v1 is older than v2, 0 if equal, > 0 if v1 is newer than v2.
   */
  fun compareVersions(v1: String?, v2: String? = BuildConfig.VERSION_NAME): Int {
    val parts1 = normalizeVersion(v1).split(".", "-", " ").mapNotNull { it.toIntOrNull() }
    val parts2 = normalizeVersion(v2).split(".", "-", " ").mapNotNull { it.toIntOrNull() }
    if (parts1.isEmpty() && parts2.isEmpty()) return 0
    if (parts1.isEmpty()) return -1
    if (parts2.isEmpty()) return 1
    val maxLen = maxOf(parts1.size, parts2.size)
    for (i in 0 until maxLen) {
      val p1 = parts1.getOrElse(i) { 0 }
      val p2 = parts2.getOrElse(i) { 0 }
      if (p1 != p2) return p1.compareTo(p2)
    }
    return 0
  }

  fun isSameVersion(v1: String?, v2: String? = BuildConfig.VERSION_NAME): Boolean {
    val n1 = normalizeVersion(v1)
    val n2 = normalizeVersion(v2)
    if (n1.isBlank() || n2.isBlank()) return false
    return compareVersions(n1, n2) >= 0
  }

  /**
   * Pro 22: Блокирует повторное скачивание и переустановку OTA на телефоне ребёнка,
   * если уже установлена такая же или более новая версия APK (даже при наличии прямой LAN/HTTP ссылки).
   */
  internal fun shouldSkipSameOrOlderChildOta(
    installedVersion: String?,
    targetVersion: String?
  ): Boolean {
    val installedParts = normalizeVersion(installedVersion).split(".", "-", " ").mapNotNull { it.toIntOrNull() }
    val targetParts = normalizeVersion(targetVersion).split(".", "-", " ").mapNotNull { it.toIntOrNull() }
    if (installedParts.isEmpty() || targetParts.isEmpty()) return false
    return compareVersions(installedVersion, targetVersion) >= 0
  }

  fun incrementPatchVersion(ver: String?): String {
    val parts = normalizeVersion(ver).split(".", "-", " ").mapNotNull { it.toIntOrNull() }
    val major = parts.getOrElse(0) { 3 }
    val minor = parts.getOrElse(1) { 2 }
    val patch = parts.getOrElse(2) { 0 } + 1
    return "$major.$minor.$patch Pro"
  }

  /**
   * Starts an embedded P2P HTTP Server on the Parent's phone (port 49154) that streams
   * the Parent's own installed APK (`context.applicationInfo.sourceDir`) directly to the Child's phone!
   * Whenever the Parent updates their own phone first, the Child phone can pull the exact APK
   * directly from the Parent's phone over Wi-Fi/Hotspot without any external server dependency.
   */
  fun startParentLanApkServer(context: Context) {
    if (!isParentApkServerRunning.compareAndSet(false, true)) return
    val appCtx = context.applicationContext
    Thread({
      try {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(PARENT_APK_HTTP_PORT))
        parentApkServerSocket = server
        Log.d(TAG, "Parent P2P APK HTTP server started on port $PARENT_APK_HTTP_PORT")
        while (!Thread.currentThread().isInterrupted && !server.isClosed) {
          val client = server.accept()
          scope.launch(Dispatchers.IO) {
            try {
              client.soTimeout = 30_000
              val reader = BufferedReader(InputStreamReader(client.getInputStream()))
              val requestLine = reader.readLine() ?: ""
              while (true) {
                val hdr = reader.readLine()
                if (hdr.isNullOrEmpty()) break
              }
              val sourceApk = File(appCtx.applicationInfo.sourceDir)
              if (requestLine.startsWith("GET") && sourceApk.exists() && sourceApk.length() > 100_000L) {
                val out = BufferedOutputStream(client.getOutputStream())
                val headers = buildString {
                  append("HTTP/1.1 200 OK\r\n")
                  append("Content-Type: application/vnd.android.package-archive\r\n")
                  append("Content-Length: ${sourceApk.length()}\r\n")
                  append("Content-Disposition: attachment; filename=\"KidsGuard-latest.apk\"\r\n")
                  append("Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray(Charsets.UTF_8))
                sourceApk.inputStream().use { inp ->
                  val buf = ByteArray(32 * 1024)
                  var n: Int
                  while (inp.read(buf).also { n = it } != -1) {
                    out.write(buf, 0, n)
                  }
                }
                out.flush()
                Log.d(TAG, "Streamed Parent installed APK (${sourceApk.length()} bytes) to Child over P2P LAN!")
              }
            } catch (e: Exception) {
              Log.d(TAG, "Parent APK HTTP client error: ${e.message}")
            } finally {
              try { client.close() } catch (_: Exception) {}
            }
          }
        }
      } catch (e: Exception) {
        Log.d(TAG, "Parent APK HTTP server bind notice: ${e.message}")
        isParentApkServerRunning.set(false)
      }
    }, "kg-parent-apk-http").apply {
      isDaemon = true
      start()
    }
  }

  fun getParentLanApkUrl(): String? {
    val myIp = DirectP2pSocketEngine.getLocalIpv4Address()
    return if (myIp.isNotBlank() && myIp != "0.0.0.0" && myIp != "127.0.0.1") {
      "http://$myIp:$PARENT_APK_HTTP_PORT/KidsGuard-latest.apk"
    } else {
      null
    }
  }

  private fun isRemoteApkUrlAlive(urlStr: String): Boolean {
    if (urlStr.isBlank()) return false
    return try {
      val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
        connectTimeout = 6000
        readTimeout = 6000
        requestMethod = "GET"
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", "KidsGuard-OTA/3.3.37")
        setRequestProperty("Range", "bytes=0-3")
      }
      conn.connect()
      val code = conn.responseCode
      val ct = conn.contentType.orEmpty().lowercase()
      var hasPkHeader = false
      if (code in 200..299 && !ct.contains("text/html")) {
        val buf = ByteArray(4)
        val n = conn.inputStream.use { it.read(buf) }
        hasPkHeader = n >= 2 && buf[0] == 'P'.code.toByte() && buf[1] == 'K'.code.toByte()
      }
      conn.disconnect()
      hasPkHeader
    } catch (_: Exception) {
      false
    }
  }

  /**
   * Выгружает реально установленный на телефоне родителя APK (`applicationInfo.sourceDir` текущей версии)
   * в облачное P2P/VPS-зеркало для доставки на телефон ребёнка, находящийся в другой сети (мобильный интернет / другой Wi-Fi).
   * Использует каскад независимых зеркал с обязательной проверкой бинарного PK-заголовка:
   * 1) `catbox.moe` (бессрочная прямая бинарная ссылка `.apk`)
   * 2) `litterbox.catbox.moe` (прямая бинарная ссылка на 72 часа)
   * 3) `put.icu` (`PUT /upload/...` -> прямая бинарная ссылка `/s/...apk`)
   * 4) `tmpfiles.org` (резерв, только если отдаёт реальный бинарный PK, а не HTML)
   */
  private fun uploadParentInstalledApkToCloudMirror(context: Context): String? {
    val sourceApk = File(context.applicationInfo.sourceDir)
    if (!sourceApk.exists() || sourceApk.length() < 100_000L) return null
    val cleanVer = BuildConfig.VERSION_NAME.replace(" ", "-")
    val fileName = "KidsGuard-v$cleanVer.apk"

    DeviceControlDebugger.logEvent(
      "OTA_ВЫГРУЗКА_APK",
      "Выгрузка установленного APK родителя (v${BuildConfig.VERSION_NAME}, ${sourceApk.length() / 1024} КБ) во внешний облачный канал через OkHttp...",
      "INFO",
      "P2P"
    )

    val uploadClient = okhttp3.OkHttpClient.Builder()
      .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
      .writeTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
      .readTimeout(90, java.util.concurrent.TimeUnit.SECONDS)
      .build()
    val apkMediaType = "application/vnd.android.package-archive".toMediaType()

    fun cacheAndReturn(url: String, mirrorName: String): String {
      _latestCloudUrl.value = url
      context.getSharedPreferences(OTA_PREFS_NAME, Context.MODE_PRIVATE).edit()
        .putString("cached_parent_cloud_apk_url", url)
        .putInt("cached_parent_cloud_apk_ver", BuildConfig.VERSION_CODE)
        .apply()
      DeviceControlDebugger.logEvent(
        "OTA_ВЫГРУЗКА_УСПЕХ",
        "APK v${BuildConfig.VERSION_NAME} успешно выгружен ($mirrorName): $url",
        "SUCCESS",
        "P2P"
      )
      return url
    }

    // 1. Постоянное зеркало: catbox.moe (прямая бессрочная бинарная ссылка .apk)
    try {
      val body = okhttp3.MultipartBody.Builder()
        .setType(okhttp3.MultipartBody.FORM)
        .addFormDataPart("reqtype", "fileupload")
        .addFormDataPart("fileToUpload", fileName, sourceApk.asRequestBody(apkMediaType))
        .build()
      val req = okhttp3.Request.Builder()
        .url("https://catbox.moe/user/api.php")
        .header("User-Agent", "KidsGuard-OTA/3.3.37")
        .post(body)
        .build()
      uploadClient.newCall(req).execute().use { resp ->
        if (resp.isSuccessful) {
          val respUrl = resp.body?.string()?.trim().orEmpty()
          if (respUrl.startsWith("https://files.catbox.moe/") && respUrl.endsWith(".apk") && isRemoteApkUrlAlive(respUrl)) {
            return cacheAndReturn(respUrl, "catbox.moe-permanent")
          }
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "catbox permanent OkHttp upload notice: ${e.message}")
    }

    // 2. Резервное зеркало: litterbox.catbox.moe (прямая бинарная ссылка на 72 часа)
    try {
      val body = okhttp3.MultipartBody.Builder()
        .setType(okhttp3.MultipartBody.FORM)
        .addFormDataPart("reqtype", "fileupload")
        .addFormDataPart("time", "72h")
        .addFormDataPart("fileToUpload", fileName, sourceApk.asRequestBody(apkMediaType))
        .build()
      val req = okhttp3.Request.Builder()
        .url("https://litterbox.catbox.moe/resources/internals/api.php")
        .header("User-Agent", "KidsGuard-OTA/3.3.37")
        .post(body)
        .build()
      uploadClient.newCall(req).execute().use { resp ->
        if (resp.isSuccessful) {
          val respUrl = resp.body?.string()?.trim().orEmpty()
          if (respUrl.startsWith("https://") && respUrl.endsWith(".apk") && isRemoteApkUrlAlive(respUrl)) {
            return cacheAndReturn(respUrl, "litterbox.catbox.moe")
          }
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "litterbox OkHttp upload notice: ${e.message}")
    }

    // 3. Прямое бинарное зеркало: put.icu (PUT /upload/..., прямая бинарная ссылка direct_url /s/*.apk)
    try {
      val req = okhttp3.Request.Builder()
        .url("https://put.icu/upload/$fileName")
        .header("Accept", "application/json")
        .header("Linx-Expiry", "86400")
        .header("User-Agent", "KidsGuard-OTA/3.3.37")
        .put(sourceApk.asRequestBody(apkMediaType))
        .build()
      uploadClient.newCall(req).execute().use { resp ->
        if (resp.isSuccessful) {
          val txt = resp.body?.string().orEmpty()
          val directUrl = JSONObject(txt).optString("direct_url", "").trim()
          if (directUrl.startsWith("https://") && isRemoteApkUrlAlive(directUrl)) {
            return cacheAndReturn(directUrl, "put.icu")
          }
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "put.icu OkHttp upload notice: ${e.message}")
    }

    // 4. Запасное зеркало: tmpfiles.org (принимается ТОЛЬКО если реально отдаёт бинарный PK-архив)
    try {
      val body = okhttp3.MultipartBody.Builder()
        .setType(okhttp3.MultipartBody.FORM)
        .addFormDataPart("file", fileName, sourceApk.asRequestBody(apkMediaType))
        .build()
      val req = okhttp3.Request.Builder()
        .url("https://tmpfiles.org/api/v1/upload")
        .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0.0.0 Mobile Safari/537.36")
        .post(body)
        .build()
      uploadClient.newCall(req).execute().use { resp ->
        if (resp.isSuccessful) {
          val txt = resp.body?.string().orEmpty()
          val rawUrl = JSONObject(txt).optJSONObject("data")?.optString("url", "").orEmpty()
          if (rawUrl.isNotBlank()) {
            val directDlUrl = rawUrl
              .replace("http://tmpfiles.org/", "https://tmpfiles.org/dl/")
              .replace("https://tmpfiles.org/", "https://tmpfiles.org/dl/")
              .replace("/dl/dl/", "/dl/")
            if (isRemoteApkUrlAlive(directDlUrl)) {
              return cacheAndReturn(directDlUrl, "tmpfiles.org")
            }
          }
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "tmpfiles OkHttp upload notice: ${e.message}")
    }

    DeviceControlDebugger.logEvent(
      "OTA_ВЫГРУЗКА_ОШИБКА",
      "Не удалось выгрузить APK во внешнее облако, используется прямой LAN-сервер и резервные зеркала",
      "WARNING",
      "P2P"
    )
    return null
  }

  /**
   * Формирует список URL для обновления телефона ребёнка:
   * - Всегда запускает локальный HTTP-сервер на телефоне родителя (порт 49154), который отдаёт
   *   реально установленный APK родителя (`context.applicationInfo.sourceDir`).
   * - Выгружает установленный APK родителя текущей версии `BuildConfig.VERSION_CODE` во внешнее облачное зеркало
   *   (tmpfiles.org / kappa.lol / catbox.moe), чтобы ребёнок мог скачать именно свежую версию даже через мобильный интернет.
   */
  suspend fun prepareParentApkUrlsForChildUpdate(context: Context): String = withContext(Dispatchers.IO) {
    val p2pStatus = DirectP2pSocketEngine.status.value
    val isSameLanNetwork = p2pStatus.isLanSocketConnected && p2pStatus.childLanIp.isNotBlank()
    val isVpsActive = DirectP2pSocketEngine.isVpsRelayConnected()

    startParentLanApkServer(context)
    val lanUrl = getParentLanApkUrl()

    val prefs = context.getSharedPreferences(OTA_PREFS_NAME, Context.MODE_PRIVATE)
    val cachedUrlForCurrentVer = if (prefs.getInt("cached_parent_cloud_apk_ver", 0) == BuildConfig.VERSION_CODE) {
      prefs.getString("cached_parent_cloud_apk_url", null)
    } else null

    val directPublicMirror = PUBLIC_DIRECT_APK_URL.takeIf { it.isNotBlank() && !it.contains("run.app") }
    val directBackupMirror = BACKUP_DIRECT_APK_URL.takeIf { it.isNotBlank() && !it.contains("run.app") }

    // v3.3.37 Pro 3: Если вшитая прямая бинарная ссылка APK (Catbox.moe) жива — используем её МГНОВЕННО
    // без долгой выгрузки 22 МБ с телефона родителя, чтобы Pro:95 сразу начал скачивание!
    val directPublicAlive = !directPublicMirror.isNullOrBlank() && isRemoteApkUrlAlive(directPublicMirror)
    val uploadedOrCachedCloudUrl = when {
      directPublicAlive -> directPublicMirror
      !cachedUrlForCurrentVer.isNullOrBlank() && isRemoteApkUrlAlive(cachedUrlForCurrentVer) -> cachedUrlForCurrentVer
      else -> uploadParentInstalledApkToCloudMirror(context)
    }

    val vpsApkUrl = if (isVpsActive) {
      val hostOnly = DirectP2pSocketEngine.getVpsRelayHostLabel().substringBefore(":").trim()
      if (hostOnly.isNotBlank()) "https://$hostOnly/KidsGuard-latest.apk" else null
    } else null

    val primaryCloud = uploadedOrCachedCloudUrl ?: directPublicMirror ?: lanUrl ?: directBackupMirror ?: AISTUDIO_SHARED_APK_URL
    _latestCloudUrl.value = primaryCloud

    val verifiedDirectPublic = if (directPublicAlive) directPublicMirror else null
    val orderedUrls = if (isSameLanNetwork) {
      DeviceControlDebugger.logEvent(
        "OTA_КАНАЛ_ВЫБРАН",
        "Маршрут обновления: 🟢 Локальная сеть LAN Wi-Fi ($lanUrl) + прямая ссылка ($primaryCloud)",
        "SUCCESS",
        "P2P"
      )
      listOfNotNull(
        lanUrl,
        uploadedOrCachedCloudUrl,
        verifiedDirectPublic,
        vpsApkUrl,
        directBackupMirror
      )
    } else {
      DeviceControlDebugger.logEvent(
        "OTA_КАНАЛ_ВЫБРАН",
        "Маршрут обновления: 🌐 Прямая ссылка APK ($primaryCloud) + резерв ($directBackupMirror)",
        "SUCCESS",
        "P2P"
      )
      listOfNotNull(
        uploadedOrCachedCloudUrl,
        verifiedDirectPublic,
        directBackupMirror,
        vpsApkUrl,
        lanUrl
      )
    }.distinct()

    orderedUrls.joinToString("|")
  }

  /**
   * Сохраняет установленный на этом телефоне APK (`applicationInfo.sourceDir`) в папку `Загрузки/KidsGuard`
   * и открывает системное меню «Поделиться» (Telegram, WhatsApp, Bluetooth), чтобы родитель мог
   * в любой момент передать APK-файл на телефон ребёнка даже без интернета и внешних ссылок.
   */
  fun saveAndShareInstalledApk(context: Context) {
    scope.launch {
      try {
        val sourceApk = File(context.applicationInfo.sourceDir)
        if (!sourceApk.exists()) return@launch
        saveApkCopyToPublicDownloads(context, sourceApk)
        val shareFile = File(context.cacheDir, "KidsGuard-v${BuildConfig.VERSION_NAME.replace(" ", "-")}.apk")
        sourceApk.copyTo(shareFile, overwrite = true)
        val shareUri = FileProvider.getUriForFile(
          context,
          "${context.packageName}.fileprovider",
          shareFile
        )
        withContext(Dispatchers.Main) {
          Toast.makeText(
            context,
            "✅ APK сохранён в Загрузки/KidsGuard! Выберите, куда отправить установочный файл:",
            Toast.LENGTH_LONG
          ).show()
          val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/vnd.android.package-archive"
            putExtra(Intent.EXTRA_STREAM, shareUri)
            putExtra(Intent.EXTRA_SUBJECT, "KidsGuard Pro v${BuildConfig.VERSION_NAME} (APK)")
            putExtra(
              Intent.EXTRA_TEXT,
              "Установочный файл KidsGuard Pro v${BuildConfig.VERSION_NAME} (Родителю и Ребёнку)\nПостоянная ссылка: ${_latestCloudUrl.value}"
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
          }
          val chooser = Intent.createChooser(sendIntent, "Отправить APK KidsGuard Pro").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          }
          context.startActivity(chooser)
        }
      } catch (e: Exception) {
        withContext(Dispatchers.Main) {
          openDirectBrowserDownload(context, _latestCloudUrl.value)
        }
      }
    }
  }

  fun checkCloudUpdateAvailable(currentVersionCode: Int) {
    _updateVersion.value = BuildConfig.VERSION_NAME
    if (!PUBLIC_DIRECT_APK_URL.contains("run.app")) {
      _latestCloudUrl.value = PUBLIC_DIRECT_APK_URL
    }
    _isUpdateAvailable.value = false
  }

  fun publishLatestUpdateToCloud(versionCode: Int, versionName: String, apkUrl: String = _latestCloudUrl.value) {
    if (apkUrl.isNotBlank() && !apkUrl.contains("run.app")) {
      _latestCloudUrl.value = apkUrl
    }
  }

  fun openDirectBrowserDownload(context: Context, url: String = _latestCloudUrl.value) {
    try {
      val target = when {
        url.isNotBlank() -> url
        PUBLIC_DIRECT_APK_URL.isNotBlank() -> PUBLIC_DIRECT_APK_URL
        else -> FILEBIN_FOLDER_URL
      }
      val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(target)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(browserIntent)
    } catch (e: Exception) {
      Toast.makeText(context, "Ошибка открытия браузера: ${e.message}", Toast.LENGTH_LONG).show()
    }
  }

  /**
   * Сохраняет встроенный в приложение скрипт `hosts_blocker.py` в папку `Загрузки/KidsGuard`
   * и открывает меню «Поделиться» (Telegram, WhatsApp, Почта), чтобы скрипт для ПК был доступен
   * бессрочно и офлайн прямо из APK без зависимости от внешних ссылок.
   */
  fun saveAndShareBundledHostsBlocker(context: Context) {
    scope.launch {
      try {
        val scriptBytes = context.assets.open("hosts_blocker.py").use { it.readBytes() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          val resolver = context.contentResolver
          val cv = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "hosts_blocker.py")
            put(MediaStore.Downloads.MIME_TYPE, "text/x-python")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/KidsGuard")
            put(MediaStore.Downloads.IS_PENDING, 1)
          }
          val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
          if (uri != null) {
            resolver.openOutputStream(uri)?.use { it.write(scriptBytes) }
            cv.clear()
            cv.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, cv, null, null)
          }
        }
        val shareFile = File(context.cacheDir, "hosts_blocker.py")
        shareFile.writeBytes(scriptBytes)
        val shareUri = FileProvider.getUriForFile(
          context,
          "${context.packageName}.fileprovider",
          shareFile
        )
        withContext(Dispatchers.Main) {
          Toast.makeText(
            context,
            "✅ hosts_blocker.py сохранён в Загрузки/KidsGuard! Выберите, куда отправить файл на ПК:",
            Toast.LENGTH_LONG
          ).show()
          val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, shareUri)
            putExtra(Intent.EXTRA_SUBJECT, "hosts_blocker.py (KidsGuard Pro v$CURRENT_APP_VERSION)")
            putExtra(
              Intent.EXTRA_TEXT,
              "hosts_blocker.py (KidsGuard Pro v$CURRENT_APP_VERSION MDM)\nПрямая постоянная ссылка: $PERMANENT_HOSTS_BLOCKER_URL\nЗеркало: $BACKUP_HOSTS_BLOCKER_URL"
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
          }
          val chooser = Intent.createChooser(sendIntent, "Отправить hosts_blocker.py на компьютер").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          }
          context.startActivity(chooser)
        }
      } catch (e: Exception) {
        withContext(Dispatchers.Main) {
          openDirectBrowserDownload(context, PERMANENT_HOSTS_BLOCKER_URL)
        }
      }
    }
  }

  /**
   * Downloads and installs the latest APK.
   * When [isSilentChildUpdate] is true:
   * - Runs 100% stealthily on the Child's phone (no Toasts, no browser popups).
   * - Stops active overlay / media projection before committing the PackageInstaller session so
   *   Android's tapjacking protection does not block installation.
   * - Uses PackageInstaller with BroadcastReceiver + KidsGuardAccessibilityService auto-clicker
   *   so the app closes, updates, and restarts in the background with all permissions preserved!
   */
  fun downloadAndInstallLatestApk(
    context: Context,
    customUrl: String = _latestCloudUrl.value,
    isSilentChildUpdate: Boolean = false,
    targetChildId: Long = 0L,
    targetVersionOverride: String = ""
  ) {
    val nowMs = System.currentTimeMillis()
    if (isOtaInstallWindowActive(nowMs) || _updateProgress.value != null) {
      if (nowMs - lastInstallStartMs > 95_000L) {
        clearOtaInstallWindow()
        _updateProgress.value = null
      } else {
        return
      }
    }
    markOtaInstallWindowActive(DEFAULT_OTA_INSTALL_WINDOW_MS)
    isSilentChildInstall = isSilentChildUpdate

    scope.launch {
      try {
        val dbRole = try {
          com.example.data.local.KidsGuardDatabase.getDatabase(context.applicationContext)
            .kidsGuardDao().getFamilyConfigOnce()?.selectedRole
        } catch (_: Exception) { null }

        val resolvedTargetVer = targetVersionOverride.ifBlank {
          _updateVersion.value.ifBlank { BuildConfig.VERSION_NAME }
        }
        _updateVersion.value = resolvedTargetVer

        // Persist Accessibility Service enabled state before OTA so ACTION_MY_PACKAGE_REPLACED can auto-restore it
        DeviceSecurityPermissionHelper.recordAccessibilityStateBeforeOta(context.applicationContext)

        // Record pending silent update metadata so BootCompletedReceiver knows when MY_PACKAGE_REPLACED / STATUS_SUCCESS fires
        context.getSharedPreferences(OTA_PREFS_NAME, Context.MODE_PRIVATE).edit()
          .putLong("pending_silent_update_child_id", targetChildId)
          .putString("pending_target_version", resolvedTargetVer)
          .putLong("pending_silent_update_ts", System.currentTimeMillis())
          .apply()

        // 1. Check installed APK version
        if (isSilentChildUpdate || dbRole == "CHILD") {
          val installedApkVer = com.example.util.AppVersionInfo.installedApkVersion(context)
          if (shouldSkipSameOrOlderChildOta(installedApkVer, resolvedTargetVer)) {
            Log.i(TAG, "Skipping same/older child OTA ($installedApkVer >= $resolvedTargetVer).")
            try {
              context.getSharedPreferences(OTA_PREFS_NAME, Context.MODE_PRIVATE).edit()
                .remove("pending_target_version")
                .remove("pending_silent_update_ts")
                .apply()
            } catch (_: Exception) {}
            DeviceControlDebugger.logEvent(
              "OTA_ПРОПУЩЕНО",
              "На телефоне ребёнка уже установлена актуальная версия ($installedApkVer >= $resolvedTargetVer) — повторная переустановка отменена",
              "SUCCESS",
              "CHILD"
            )
            try {
              CoreEngineHotUpdater.syncUnifiedBuildConfigVersion(context.applicationContext, targetChildId)
              com.example.data.cloud.RealtimeCloudRelay.publishChildPong(targetChildId)
            } catch (_: Exception) {}
            _updateVersion.value = installedApkVer
            _updateProgress.value = null
            _updateStatusText.value = "✅ Уже установлена актуальная версия $installedApkVer"
            clearOtaInstallWindow()
            return@launch
          }
          Log.i(TAG, "Proceeding with full PackageInstaller.Session OTA commit ($installedApkVer -> $resolvedTargetVer).")
          DeviceControlDebugger.logEvent(
            "OTA_START",
            "Старт обновления APK: $installedApkVer -> $resolvedTargetVer (DeviceOwner=${isDeviceOwnerProvisioned(context)})",
            "INFO",
            "CHILD"
          )
        }

        _updateProgress.value = 1
        _updateStatusText.value = "Скачивание обновления KidsGuard Pro ($resolvedTargetVer)..."
        showOtaProgressNotification(
          context = context,
          title = "🔄 Обновление KidsGuard Pro ($resolvedTargetVer)",
          text = "Загрузка установочного пакета от родителя..."
        )
        if (!isSilentChildUpdate) {
          withContext(Dispatchers.Main) {
            Toast.makeText(
              context,
              "🔄 Получено обновление KidsGuard Pro ($resolvedTargetVer). Скачивание...",
              Toast.LENGTH_SHORT
            ).show()
          }
        }

        val apkFile = File(context.cacheDir, "KidsGuard-update.apk")
        if (apkFile.exists()) {
          apkFile.delete()
        }

        // Parse multiple pipe-separated URLs from customUrl (e.g. "https://cloud/...|http://lanIp:49154/...")
        // Pro 28 Security: Пропускаем только доверенные URL (GitHub donmax76/KidsGuard2, LIVE_APK_URL или LAN:49154)!
        val candidateUrls = customUrl.split("|")
          .map { it.trim() }
          .filter { isTrustedOtaApkUrl(it) }
          .filter { !it.contains("run.app") }

        val urlsToTry = (
          candidateUrls + listOfNotNull(
            PUBLIC_DIRECT_APK_URL.takeIf { it.isNotBlank() && !it.contains("run.app") && isTrustedOtaApkUrl(it) },
            BACKUP_DIRECT_APK_URL.takeIf { it.isNotBlank() && !it.contains("run.app") && isTrustedOtaApkUrl(it) },
            FILEBIN_FOLDER_URL.takeIf { it.isNotBlank() && !it.contains("run.app") && isTrustedOtaApkUrl(it) }
          )
        ).distinct()

        val otaRoleSrc = if (isSilentChildUpdate || dbRole == "CHILD") "CHILD" else "PARENT"
        DeviceControlDebugger.logEventImmediate(
          "OTA_СКАЧИВАНИЕ",
          "Скачивание обновления по активному каналу (${DirectP2pSocketEngine.status.value.activeTransportLabel}): ${urlsToTry.joinToString(", ")}",
          "INFO",
          otaRoleSrc
        )

        var downloaded = false
        for (targetUrl in urlsToTry) {
          if (downloadFromUrl(targetUrl, apkFile)) {
            if (isValidApkArchive(context, apkFile)) {
              downloaded = true
              Log.i(TAG, "Successfully downloaded valid APK from $targetUrl (${apkFile.length()} bytes)")
              DeviceControlDebugger.logEventImmediate(
                "OTA_DOWNLOAD_OK",
                "APK скачан с $targetUrl (${apkFile.length() / 1024} КБ)",
                "SUCCESS",
                otaRoleSrc
              )
              break
            } else {
              Log.w(TAG, "Downloaded file from $targetUrl failed APK archive validation")
              DeviceControlDebugger.logEventImmediate(
                "OTA_INVALID_ARCHIVE",
                "Файл с $targetUrl не прошёл проверку ZIP/PackageArchiveInfo",
                "ERROR",
                otaRoleSrc
              )
              apkFile.delete()
            }
          }
        }

        if (!downloaded || !apkFile.exists()) {
          clearOtaInstallWindow()
          _updateProgress.value = null
          _updateStatusText.value = "Не удалось скачать пакет обновления"
          DeviceControlDebugger.logEventImmediate("OTA_DOWNLOAD_FAIL", "Все зеркала недоступны: $urlsToTry", "ERROR", otaRoleSrc)
          if (!isSilentChildUpdate) {
            withContext(Dispatchers.Main) {
              Toast.makeText(
                context,
                "Прямое скачивание через браузер запущено (файл сохранится в Загрузки)",
                Toast.LENGTH_LONG
              ).show()
              openDirectBrowserDownload(context, SHARED_APK_URL)
            }
          }
          return@launch
        }

        // Защита от отката и несовместимой подписи: проверяем versionCode И сертификат подписи
        // ДО показа окна установки ребёнку, чтобы установка никогда не «пропадала молча».
        try {
          val sigFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
          } else {
            @Suppress("DEPRECATION")
            android.content.pm.PackageManager.GET_SIGNATURES
          }
          val archive = context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, sigFlags)
          val installed = context.packageManager.getPackageInfo(context.packageName, sigFlags)
          val newCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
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
          if (newCode in 1L until installedCode) {
            clearOtaInstallWindow()
            _updateProgress.value = null
            _updateStatusText.value = "APK на сервере старее установленной — обновление отменено"
            DeviceControlDebugger.logEvent(
              "OTA_DOWNGRADE_BLOCKED",
              "APK ${archive?.versionName} (code=$newCode) < installed ${installed.versionName} (code=$installedCode)",
              "WARNING"
            )
            apkFile.delete()
            return@launch
          }
          val installedDigests = extractSigningCertSha256Digests(installed)
          val archiveDigests = extractSigningCertSha256Digests(archive)
          if (!isApkSignatureCompatible(installedDigests, archiveDigests)) {
            clearOtaInstallWindow()
            _updateProgress.value = null
            _updateStatusText.value = "Подпись APK не совпадает с установленной версией"
            DeviceControlDebugger.logEvent(
              "OTA_SIGNATURE_MISMATCH",
              "Конфликт подписи APK ${archive?.versionName}: archive=$archiveDigests != installed=$installedDigests",
              "ERROR"
            )
            try {
              val db = com.example.data.local.KidsGuardDatabase.getDatabase(context.applicationContext)
              val cid = targetChildId.takeIf { it > 0L } ?: 1L
              db.kidsGuardDao().setChildUpdatePending(cid, false)
              val alert = com.example.data.model.AlertNotificationEntity(
                childId = cid,
                type = "OTA_INSTALL_ERROR",
                title = "⚠️ Конфликт подписи обновления",
                message = "Скачанный APK (${archive?.versionName ?: resolvedTargetVer}) подписан другим ключом и не может установиться поверх текущей версии.",
                extraPayload = BuildConfig.VERSION_NAME,
                timestamp = System.currentTimeMillis()
              )
              db.kidsGuardDao().insertAlert(alert)
              com.example.data.cloud.CloudSyncManager(context.applicationContext).sendAlert(alert)
            } catch (_: Exception) {}
            apkFile.delete()
            return@launch
          }
        } catch (_: Exception) {
        }

        // Also update hot-core version preferences so even before process restart the target version is recorded
        if (targetChildId > 0L) {
          CoreEngineHotUpdater.setChildCoreVersionName(context.applicationContext, targetChildId, resolvedTargetVer)
        }

        saveApkCopyToPublicDownloads(context, apkFile)

        _updateProgress.value = 100
        _updateStatusText.value = "Запуск установки обновления..."
        delay(200)
        _updateProgress.value = null

        // Prepare running services & overlays before installing so Android PackageInstaller is never blocked!
        prepareRunningServicesForUpdate(context)
        ChildUpdatePromptOverlay.savePendingReadyUpdate(context, apkFile.absolutePath, resolvedTargetVer)

        val isDeviceOwner = isDeviceOwnerProvisioned(context)
        val isA11yLive = KidsGuardAccessibilityService.instance != null
        val canInstallUnknown = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
          runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        val isScreenOn = DeviceUsageTracker.isInteractive(context)
        val isChildTarget = isSilentChildUpdate || dbRole == "CHILD"

        if (isChildTarget) {
          val strategy = resolveChildOtaInstallStrategy(
            isDeviceOwner = isDeviceOwner,
            isAccessibilityLive = isA11yLive,
            canRequestInstalls = canInstallUnknown,
            isScreenInteractive = isScreenOn
          )
          when (strategy) {
            ChildOtaInstallStrategy.SILENT_DEVICE_OWNER_SESSION,
            ChildOtaInstallStrategy.AUTO_SESSION_WITH_A11Y_CLICKER -> {
              // Pro 43: Реальное автообновление ребёнка без звонков и ручных нажатий —
              // коммитим PackageInstaller.Session на IO-потоке, BootCompletedReceiver открывает
              // confirmIntent из AccessibilityService, а 45-секундный автокликер сам нажимает «Обновить»!
              DeviceControlDebugger.logEventImmediate(
                "OTA_АВТОЗАПУСК",
                "Запуск автообновления $resolvedTargetVer ($strategy, A11y=$isA11yLive, экран=$isScreenOn)",
                "INFO",
                "CHILD"
              )
              launchPackageInstallerSession(context, apkFile, isSilentChild = true)
              return@launch
            }
            ChildOtaInstallStrategy.DEFER_UNTIL_UNLOCK_AUTO_INSTALL -> {
              DeviceControlDebugger.logEvent(
                "OTA_ЖДЁТ_РАЗБЛОКИРОВКИ",
                "APK $resolvedTargetVer скачан и готов: экран выключен, автоустановка запустится сама сразу при разблокировке экрана",
                "INFO",
                "CHILD"
              )
              return@launch
            }
            ChildOtaInstallStrategy.MANUAL_PROMPT_OVERLAY -> {
              withContext(Dispatchers.Main) {
                try {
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
                  showInstallReadyNotification(context, installIntent)
                } catch (_: Exception) {}
                if (isScreenOn) {
                  ChildUpdatePromptOverlay.show(context, apkFile, resolvedTargetVer)
                }
              }
              return@launch
            }
          }
        }

        if (isDeviceOwner) {
          // Pro 28: Выполняем запись APK и fsync строго на Dispatchers.IO (без блокировки Main-потока!)
          launchPackageInstallerSession(context, apkFile, isSilentChildUpdate)
        } else {
          var shouldRunSessionOnIo = false
          withContext(Dispatchers.Main) {
            // Всегда публикуем резервное уведомление в шторке с прямым запуском установщика
            try {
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
              showInstallReadyNotification(context, installIntent)
            } catch (_: Exception) {}

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
              _updateStatusText.value = "Требуется разрешение «Установка неизвестных приложений»"
              DeviceControlDebugger.logEvent(
                "OTA_PERMISSION_NEEDED",
                "Нет REQUEST_INSTALL_PACKAGES и приложение не Device Owner",
                "WARNING"
              )
              Toast.makeText(
                context,
                "Включите «Разрешить установку из этого источника» — обновление запустится автоматически!",
                Toast.LENGTH_LONG
              ).show()
              DeviceSecurityPermissionHelper.isSettingUpPermissions = true
              try {
                val permIntent = Intent(
                  Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                  Uri.parse("package:${context.packageName}")
                ).apply {
                  addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(permIntent)
              } catch (e: Exception) {
                Log.e(TAG, "Failed to open ACTION_MANAGE_UNKNOWN_APP_SOURCES: ${e.message}")
              }

              scope.launch {
                try {
                  var granted = false
                  for (attempt in 1..60) {
                    delay(1000)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                      context.packageManager.canRequestPackageInstalls()
                    ) {
                      granted = true
                      break
                    }
                  }
                  if (granted) {
                    _updateStatusText.value = "Разрешение получено! Установка..."
                    launchActionViewFallback(context, apkFile, isSilentChild = false)
                    delay(60_000)
                  } else {
                    _updateStatusText.value = "Разрешение не выдано — обновление отменено"
                  }
                } finally {
                  DeviceSecurityPermissionHelper.isSettingUpPermissions = false
                  clearOtaInstallWindow()
                  _updateProgress.value = null
                }
              }
              return@withContext
            }

            shouldRunSessionOnIo = true
          }
          if (shouldRunSessionOnIo) {
            launchPackageInstallerSession(context, apkFile, isSilentChildUpdate)
          }
        }

        // Pro 25: Удерживаем окно OTA до реального истечения продлеваемого дедлайна (90с с последнего шага),
        // чтобы корутина загрузки не сбросила isInstallingUpdate в разгар проверки Google Play Защиты!
        while (isInstallingUpdate) {
          val remainingMs = otaInstallWindowUntilMs - System.currentTimeMillis()
          if (remainingMs <= 0L) break
          delay(remainingMs.coerceAtMost(5_000L))
        }
        if (System.currentTimeMillis() >= otaInstallWindowUntilMs) {
          clearOtaInstallWindow()
          _updateStatusText.value = null
        }
      } catch (e: Exception) {
        Log.e(TAG, "Error downloading/installing APK: ${e.message}", e)
        DeviceControlDebugger.logEvent("OTA_EXCEPTION", "Ошибка OTA: ${e.javaClass.simpleName}: ${e.message}", "ERROR")
        clearOtaInstallWindow()
        _updateProgress.value = null
        _updateStatusText.value = "Ошибка обновления: ${e.localizedMessage}"
        if (!isSilentChildUpdate) {
          withContext(Dispatchers.Main) {
            Toast.makeText(context, "Ошибка при обновлении: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
          }
        }
      }
    }
  }

  /**
   * Prepares the running app on the Child's phone for an in-place APK update:
   * - Stops MediaProjection screen capture if active.
   * - Stops LockOverlayService and hides Accessibility lock overlays so Android's tapjacking
   *   protection does not block the PackageInstaller confirmation or silent commit.
   */
  private fun prepareRunningServicesForUpdate(context: Context) {
    try {
      ScreenShotManager.stopMediaProjection()
      LockOverlayService.stop(context)
      KidsGuardAccessibilityService.instance?.prepareForSilentUpdate()
    } catch (e: Exception) {
      Log.w(TAG, "prepareRunningServicesForUpdate error: ${e.message}")
    }
  }

  private fun isValidApkArchive(context: Context, apkFile: File): Boolean {
    if (!apkFile.exists() || apkFile.length() < 100_000L) return false
    val isZipHeader = try {
      apkFile.inputStream().use { ins ->
        val b0 = ins.read()
        val b1 = ins.read()
        b0 == 0x50 && b1 == 0x4B
      }
    } catch (_: Exception) {
      false
    }
    if (!isZipHeader) return false
    return try {
      val archiveInfo = context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
      if (archiveInfo == null) {
        Log.e(TAG, "getPackageArchiveInfo returned null for ${apkFile.absolutePath}")
        return false
      }
      val pkgMatches = archiveInfo.packageName == context.packageName
      val verName = archiveInfo.versionName ?: "unknown"
      val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) archiveInfo.longVersionCode else archiveInfo.versionCode.toLong()
      Log.i(TAG, "Validated APK archive: pkg=${archiveInfo.packageName} (matches=$pkgMatches), versionName=$verName, versionCode=$verCode (installed=${BuildConfig.VERSION_CODE})")
      pkgMatches
    } catch (e: Exception) {
      Log.w(TAG, "isValidApkArchive exception: ${e.message}")
      false
    }
  }

  private fun saveApkCopyToPublicDownloads(context: Context, apkFile: File) {
    try {
      val fileName = "KidsGuard-${_updateVersion.value.replace(" ", "-")}.apk"
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val resolver = context.contentResolver
        val contentValues = ContentValues().apply {
          put(MediaStore.Downloads.DISPLAY_NAME, fileName)
          put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
          put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/KidsGuard")
          put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
        if (uri != null) {
          resolver.openOutputStream(uri)?.use { out ->
            apkFile.inputStream().use { inp -> inp.copyTo(out) }
          }
          contentValues.clear()
          contentValues.put(MediaStore.Downloads.IS_PENDING, 0)
          resolver.update(uri, contentValues, null, null)
          Log.d(TAG, "Saved APK copy to public Downloads/KidsGuard/$fileName")
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "Could not save copy to public Downloads: ${e.message}")
    }
  }

  /**
   * Checks whether this application is provisioned as the Android Device Owner (MDM).
   * Provisioning command:
   * `adb shell dpm set-device-owner com.aistudio.kidsguard.pvrtqx/com.example.admin.KidsGuardDeviceAdminReceiver`
   */
  fun isDeviceOwnerProvisioned(context: Context): Boolean {
    return try {
      val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
      dpm?.isDeviceOwnerApp(context.packageName) == true
    } catch (_: Exception) {
      false
    }
  }

  enum class ChildOtaInstallStrategy {
    SILENT_DEVICE_OWNER_SESSION,
    AUTO_SESSION_WITH_A11Y_CLICKER,
    DEFER_UNTIL_UNLOCK_AUTO_INSTALL,
    MANUAL_PROMPT_OVERLAY
  }

  /**
   * Pro 43: Единая матрица выбора способа установки обновления на телефоне ребёнка.
   * При активных «Спец. возможностях» + разрешении на установку APK мы ВСЕГДА запускаем
   * автоматическую сессию PackageInstaller + 45-секундный автокликер (без звонков ребёнку!).
   */
  internal fun resolveChildOtaInstallStrategy(
    isDeviceOwner: Boolean,
    isAccessibilityLive: Boolean,
    canRequestInstalls: Boolean,
    isScreenInteractive: Boolean
  ): ChildOtaInstallStrategy {
    if (isDeviceOwner) return ChildOtaInstallStrategy.SILENT_DEVICE_OWNER_SESSION
    if (isAccessibilityLive && canRequestInstalls) {
      return if (isScreenInteractive) {
        ChildOtaInstallStrategy.AUTO_SESSION_WITH_A11Y_CLICKER
      } else {
        ChildOtaInstallStrategy.DEFER_UNTIL_UNLOCK_AUTO_INSTALL
      }
    }
    return ChildOtaInstallStrategy.MANUAL_PROMPT_OVERLAY
  }

  @Volatile
  private var lastPendingOtaAutoResumeMs: Long = 0L

  /**
   * Pro 43: Если APK скачался пока экран был выключен (или до разблокировки), при первом же
   * включении/разблокировке экрана или открытии приложения автоматически запускаем установку
   * с автокликером AccessibilityService (троттлинг 90с, защита от уже установленной версии).
   */
  fun resumePendingChildAutoInstallIfReady(context: Context): Boolean {
    return try {
      val appCtx = context.applicationContext
      val prefs = appCtx.getSharedPreferences(OTA_PREFS_NAME, Context.MODE_PRIVATE)
      val apkPath = prefs.getString("pending_ready_apk_path", null).orEmpty()
      val targetVer = prefs.getString("pending_ready_version", "").orEmpty()
      if (apkPath.isBlank()) return false

      val apkFile = File(apkPath)
      if (!apkFile.exists() || apkFile.length() < 100_000L) {
        ChildUpdatePromptOverlay.clearPendingReadyUpdate(appCtx)
        return false
      }

      // Проверяем, не установлена ли уже эта (или более новая) версия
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
          ChildUpdatePromptOverlay.clearPendingReadyUpdate(appCtx)
          return false
        }
      } catch (_: Exception) {}

      val nowMs = System.currentTimeMillis()
      if (lastPendingOtaAutoResumeMs > 0L && (nowMs - lastPendingOtaAutoResumeMs) in 0L until 90_000L) {
        return false
      }
      if (!DeviceUsageTracker.isInteractive(appCtx)) return false

      val strategy = resolveChildOtaInstallStrategy(
        isDeviceOwner = isDeviceOwnerProvisioned(appCtx),
        isAccessibilityLive = KidsGuardAccessibilityService.instance != null,
        canRequestInstalls = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
          runCatching { appCtx.packageManager.canRequestPackageInstalls() }.getOrDefault(false),
        isScreenInteractive = true
      )
      lastPendingOtaAutoResumeMs = nowMs
      when (strategy) {
        ChildOtaInstallStrategy.SILENT_DEVICE_OWNER_SESSION,
        ChildOtaInstallStrategy.AUTO_SESSION_WITH_A11Y_CLICKER -> {
          DeviceControlDebugger.logEventImmediate(
            "OTA_АВТОПРОДОЛЖЕНИЕ",
            "Экран разблокирован — запускаем отложенную автоустановку $targetVer ($strategy)",
            "INFO",
            "CHILD"
          )
          scope.launch {
            prepareRunningServicesForUpdate(appCtx)
            launchPackageInstallerSession(appCtx, apkFile, isSilentChild = true)
          }
          true
        }
        else -> {
          ChildUpdatePromptOverlay.show(appCtx, apkFile, targetVer.ifBlank { "Новая версия" })
          true
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "resumePendingChildAutoInstallIfReady notice: ${e.message}")
      false
    }
  }

  /**
   * Performs a silent, unattended APK update using [PackageInstaller.Session] when the app is
   * provisioned as a Device Owner (MDM), or falls back to standard PackageInstaller confirmation.
   */
  fun launchPackageInstallerSession(context: Context, apkFile: File, isSilentChild: Boolean) {
    if (!apkFile.exists() || apkFile.length() <= 0L) {
      Log.e(TAG, "launchPackageInstallerSession aborted: apkFile does not exist or is empty")
      return
    }
    val appContext = context.applicationContext
    val isDeviceOwner = isDeviceOwnerProvisioned(appContext)
    val packageInstaller = appContext.packageManager.packageInstaller

    // 1. Abandon any stale sessions left over from previous failed attempts
    try {
      for (info in packageInstaller.mySessions) {
        try {
          packageInstaller.abandonSession(info.sessionId)
          Log.d(TAG, "Cleaned up stale PackageInstaller session ${info.sessionId}")
        } catch (_: Exception) {}
      }
    } catch (e: Exception) {
      Log.w(TAG, "Could not enumerate stale sessions: ${e.message}")
    }

    var sessionId = -1
    var session: PackageInstaller.Session? = null
    try {
      val apkLength = apkFile.length()
      val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
        setAppPackageName(appContext.packageName)
        setSize(apkLength)
        setInstallLocation(android.content.pm.PackageInfo.INSTALL_LOCATION_INTERNAL_ONLY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        // НЕ вызываем setRequestUpdateOwnership(true): без системного разрешения ENFORCE_UPDATE_OWNERSHIP
        // Android 14–16 бросает SecurityException при createSession()!
      }

      sessionId = packageInstaller.createSession(params)
      session = packageInstaller.openSession(sessionId)

      var totalWritten = 0L
      session.openWrite("base.apk", 0, apkLength).use { outStream ->
        apkFile.inputStream().buffered(64 * 1024).use { inStream ->
          val buffer = ByteArray(64 * 1024)
          var bytesRead: Int
          while (inStream.read(buffer).also { bytesRead = it } != -1) {
            outStream.write(buffer, 0, bytesRead)
            totalWritten += bytesRead
          }
          outStream.flush()
          session.fsync(outStream)
        }
      }

      if (totalWritten != apkLength) {
        throw IllegalStateException("Incomplete APK write to session: written=$totalWritten, expected=$apkLength")
      }

      // Pro 28 Security: Генерируем одноразовый токен для этой сессии PackageInstaller
      val callbackToken = java.util.UUID.randomUUID().toString()
      registerActiveOtaSession(sessionId, callbackToken)

      val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
      } else {
        PendingIntent.FLAG_UPDATE_CURRENT
      }

      val useActivityCallback = shouldUseActivityPendingIntentForSession(
        isSilentChild = isSilentChild,
        isDeviceOwner = isDeviceOwner,
        isA11yLive = KidsGuardAccessibilityService.instance != null
      )
      val statusPendingIntent = if (useActivityCallback) {
        val actIntent = Intent(appContext, com.example.MainActivity::class.java).apply {
          action = ACTION_OTA_INSTALL_STATUS
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
          putExtra(EXTRA_OTA_CALLBACK_TOKEN, callbackToken)
          putExtra("EXTRA_TARGET_VERSION", _updateVersion.value)
        }
        PendingIntent.getActivity(
          appContext,
          sessionId,
          actIntent,
          pendingFlags
        )
      } else {
        // Explicit Intent is mandatory on Android 14+ (API 34+) when using FLAG_MUTABLE
        val statusIntent = Intent(appContext, BootCompletedReceiver::class.java).apply {
          action = ACTION_OTA_INSTALL_STATUS
          setPackage(appContext.packageName)
          putExtra(EXTRA_OTA_CALLBACK_TOKEN, callbackToken)
          putExtra("EXTRA_TARGET_VERSION", _updateVersion.value)
          putExtra("EXTRA_IS_DEVICE_OWNER", isDeviceOwner)
        }
        PendingIntent.getBroadcast(
          appContext,
          sessionId,
          statusIntent,
          pendingFlags
        )
      }

      // Заранее продлеваем окно OTA, снимаем оверлей и включаем 45-секундный сторож автоподтверждения в AccessibilityService
      markOtaInstallWindowActive(DEFAULT_OTA_INSTALL_WINDOW_MS)
      KidsGuardAccessibilityService.instance?.prepareForSilentUpdate()

      // Commit transfers ownership and closes the session automatically
      session.commit(statusPendingIntent.intentSender)
      session = null // Prevent closing/abandoning in catch/finally after successful commit

      val sessionRoleSrc = if (isSilentChild) "CHILD" else "PARENT"
      Log.i(TAG, "Committed PackageInstaller.Session id=$sessionId (bytes=$totalWritten, isDeviceOwner=$isDeviceOwner, isSilentChild=$isSilentChild, viaActivity=$useActivityCallback)")
      DeviceControlDebugger.logEventImmediate(
        "OTA_SESSION_COMMIT",
        "Сессия #$sessionId передана в PackageInstaller (размер=${totalWritten / 1024} КБ, DeviceOwner=$isDeviceOwner, viaActivity=$useActivityCallback)",
        "SUCCESS",
        sessionRoleSrc
      )
      return
    } catch (e: Exception) {
      val sessionRoleSrc = if (isSilentChild) "CHILD" else "PARENT"
      Log.e(TAG, "PackageInstaller.Session commit failed (sessionId=$sessionId): ${e.message}", e)
      DeviceControlDebugger.logEventImmediate(
        "OTA_SESSION_COMMIT_ERROR",
        "Ошибка commit сессии #$sessionId: ${e.javaClass.simpleName}: ${e.message}",
        "ERROR",
        sessionRoleSrc
      )
      try {
        session?.abandon()
      } catch (_: Exception) {}
      if (sessionId != -1) {
        try {
          packageInstaller.abandonSession(sessionId)
        } catch (_: Exception) {}
      }
    }

    launchActionViewFallback(appContext, apkFile, isSilentChild = isSilentChild)
  }

  fun launchActionViewFallback(context: Context, apkFile: File = File(context.cacheDir, "KidsGuard-update.apk"), isSilentChild: Boolean = isSilentChildInstall) {
    if (!apkFile.exists()) return
    try {
      markOtaInstallWindowActive(DEFAULT_OTA_INSTALL_WINDOW_MS)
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
      // Всегда публикуем высокоприоритетное системное уведомление на случай, если оболочка MIUI/OneUI блокирует старт окна из фона
      showInstallReadyNotification(context, installIntent)
      val a11ySvc = KidsGuardAccessibilityService.instance
      val launchedViaA11y = a11ySvc?.launchInstallerIntentFromAccessibility(installIntent) == true
      if (!launchedViaA11y) {
        a11ySvc?.prepareForSilentUpdate()
        context.startActivity(installIntent)
      }
    } catch (e: Exception) {
      Log.e(TAG, "launchActionViewFallback failed: ${e.message}", e)
    }
  }

  private fun showOtaProgressNotification(context: Context, title: String, text: String) {
    try {
      val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
      val channelId = "kidsguard_ota_install_channel"
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val chan = android.app.NotificationChannel(
          channelId,
          "Обновление KidsGuard",
          android.app.NotificationManager.IMPORTANCE_HIGH
        ).apply {
          description = "Уведомление о загрузке и установке обновления KidsGuard"
        }
        nm.createNotificationChannel(chan)
      }
      val notification = androidx.core.app.NotificationCompat.Builder(context, channelId)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle(title)
        .setContentText(text)
        .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .build()
      nm.notify(9911, notification)
    } catch (_: Exception) {}
  }

  fun showInstallReadyNotification(context: Context, installIntent: Intent) {
    try {
      val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
      nm.cancel(9911)
      val channelId = "kidsguard_ota_install_channel"
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val chan = android.app.NotificationChannel(
          channelId,
          "Обновление KidsGuard",
          android.app.NotificationManager.IMPORTANCE_HIGH
        ).apply {
          description = "Уведомление о готовности установки обновления KidsGuard"
          enableVibration(true)
        }
        nm.createNotificationChannel(chan)
      }
      val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      val pendingIntent = PendingIntent.getActivity(context, 9912, installIntent, flags)
      val targetVerLabel = _updateVersion.value.ifBlank { BuildConfig.VERSION_NAME }
      val notification = androidx.core.app.NotificationCompat.Builder(context, channelId)
        .setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("🔄 Обновление KidsGuard Pro ($targetVerLabel) готово")
        .setContentText("Нажмите, чтобы подтвердить установку новой версии $targetVerLabel")
        .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
        .setCategory(androidx.core.app.NotificationCompat.CATEGORY_SYSTEM)
        .setAutoCancel(true)
        .setContentIntent(pendingIntent)
        .setFullScreenIntent(pendingIntent, true)
        .build()
      nm.notify(9912, notification)
    } catch (e: Exception) {
      Log.w(TAG, "Could not post install notification: ${e.message}")
    }
  }

  private fun downloadFromUrl(urlStr: String, destination: File, depth: Int = 0): Boolean {
    if (depth > 2) return false
    return try {
      val isTempSh = urlStr.contains("temp.sh/")
      val isDirectMirror = urlStr.contains("catbox.moe") ||
        urlStr.contains("tmpfiles.org") ||
        urlStr.contains("github.com") ||
        urlStr.contains("githubusercontent.com") ||
        urlStr.contains("filebin.net") ||
        urlStr.contains("qu.ax") ||
        urlStr.contains("uguu.se") ||
        urlStr.contains(":$PARENT_APK_HTTP_PORT/")
      val separator = if (urlStr.contains("?")) "&" else "?"
      val bustUrl = if (isTempSh || isDirectMirror) urlStr else "${urlStr}${separator}t=${System.currentTimeMillis()}"
      val url = URL(bustUrl)
      val connection = (url.openConnection() as HttpURLConnection).apply {
        connectTimeout = if (urlStr.contains(":$PARENT_APK_HTTP_PORT/")) 4000 else 15000
        readTimeout = 60000
        instanceFollowRedirects = true
        requestMethod = if (isTempSh) "POST" else "GET"
        setRequestProperty("Accept", "application/vnd.android.package-archive, application/octet-stream, */*")
        setRequestProperty("Cache-Control", "no-cache")
        if (urlStr.contains("filebin.net")) {
          setRequestProperty("Cookie", "verified=2024-05-24")
        }
        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36")
      }
      connection.connect()

      if (connection.responseCode !in 200..299) {
        Log.w(TAG, "HTTP ${connection.responseCode} from $urlStr")
        return false
      }

      val contentType = connection.contentType?.lowercase() ?: ""
      if (contentType.contains("text/html")) {
        val html = connection.inputStream.bufferedReader().use { it.readText() }
        val match = Regex("""https://tmpfiles\.org/dl/[^\s"'<>]+\.apk""").find(html)?.value
        if (match != null && match != urlStr) {
          return downloadFromUrl(match, destination, depth + 1)
        }
        Log.w(TAG, "Server returned HTML instead of binary APK from $urlStr")
        return false
      }

      val totalBytes = connection.contentLength
      connection.inputStream.use { input ->
        FileOutputStream(destination).use { output ->
          val buffer = ByteArray(16 * 1024)
          var bytesRead: Int
          var downloadedBytes = 0L
          while (input.read(buffer).also { bytesRead = it } != -1) {
            output.write(buffer, 0, bytesRead)
            downloadedBytes += bytesRead
            if (totalBytes > 0) {
              val pct = ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(1, 99)
              _updateProgress.value = pct
              val mbDone = String.format("%.1f", downloadedBytes / (1024f * 1024f))
              val mbTotal = String.format("%.1f", totalBytes / (1024f * 1024f))
              _updateStatusText.value = "Скачивание APK: $mbDone / $mbTotal МБ ($pct%)"
            } else {
              val mbDone = String.format("%.1f", downloadedBytes / (1024f * 1024f))
              _updateStatusText.value = "Скачивание APK: $mbDone МБ..."
            }
          }
          output.flush()
        }
      }
      true
    } catch (e: Exception) {
      Log.w(TAG, "Failed downloading from $urlStr: ${e.message}")
      false
    }
  }

  internal fun isApkSignatureCompatible(
    installedCertDigests: Set<String>,
    archiveCertDigests: Set<String>
  ): Boolean {
    // Если ОС не смогла прочитать один из списков сертификатов (например, нестандартный ROM),
    // не блокируем установку ложно — передаём проверку самому PackageInstaller.
    if (installedCertDigests.isEmpty() || archiveCertDigests.isEmpty()) return true
    return installedCertDigests.any { it in archiveCertDigests }
  }

  private fun extractSigningCertSha256Digests(pkgInfo: android.content.pm.PackageInfo?): Set<String> {
    if (pkgInfo == null) return emptySet()
    val sigs = try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val si = pkgInfo.signingInfo
        if (si == null) {
          emptyArray()
        } else if (si.hasMultipleSigners()) {
          si.apkContentsSigners
        } else {
          si.signingCertificateHistory
        }
      } else {
        @Suppress("DEPRECATION")
        pkgInfo.signatures ?: emptyArray()
      }
    } catch (_: Exception) {
      emptyArray()
    }
    if (sigs.isNullOrEmpty()) return emptySet()
    return try {
      val md = java.security.MessageDigest.getInstance("SHA-256")
      sigs.mapNotNull { sig ->
        try {
          md.reset()
          md.digest(sig.toByteArray()).joinToString("") { b -> "%02x".format(b) }
        } catch (_: Exception) {
          null
        }
      }.toSet()
    } catch (_: Exception) {
      emptySet()
    }
  }
}
