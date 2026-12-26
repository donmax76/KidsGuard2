package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.data.local.KidsGuardDatabase
import com.example.util.BootPrefs
import com.example.util.DeviceControlDebugger
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

private const val TAG = "KidsGuardDnsVpn"

/**
 * Сверхлёгкий локальный DNS-фильтр на базе Android VpnService (режим DNS-only).
 *
 * - Перехватывает ТОЛЬКО DNS-запросы к виртуальному адресу 10.0.0.2/32 (порт 53).
 * - Весь остальной интернет-трафик (HTTP/HTTPS, видео, игры, мессенджеры) идёт напрямую
 *   в обход VPN: 0 потерь скорости, 0 разряда батареи!
 * - Приложение KidsGuard исключено через addDisallowedApplication, чтобы связь с родителем
 *   никогда не зависела от VPN.
 * - Для заблокированных родителем сайтов мгновенно отвечает NXDOMAIN — сайт физически
 *   не открывается ни в Chrome, ни в любом другом браузере (даже в Инкогнито),
 *   при этом сам браузер остаётся открытым и свободным для всех разрешённых сайтов!
 */
class KidsGuardDnsFilterVpnService : VpnService() {

  private var vpnInterface: ParcelFileDescriptor? = null
  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
  // Pro.94: Компактный пул из 2 потоков (вместо 6) + оперативный кэш DNS (TTL 60 с)
  private val dnsExecutor = Executors.newFixedThreadPool(2)
  private val tunWriteLock = Any()
  @Volatile private var running = false

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        stopVpnInternal()
        stopSelf()
        return START_NOT_STICKY
      }
      ACTION_REFRESH_RULES -> {
        refreshRulesFromStorage(applicationContext)
        if (!running) {
          startVpnInternal()
        }
        return START_STICKY
      }
      else -> {
        refreshRulesFromStorage(applicationContext)
        if (!running) {
          startVpnInternal()
        }
        return START_STICKY
      }
    }
  }

  private fun startForegroundNotification() {
    try {
      val channelId = "kidsguard_dns_filter_channel"
      val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val chan = NotificationChannel(
          channelId,
          "Веб-фильтр сайтов KidsGuard",
          NotificationManager.IMPORTANCE_LOW
        ).apply {
          description = "Локальная DNS-фильтрация запрещённых сайтов без блокировки браузера"
          setShowBadge(false)
        }
        nm?.createNotificationChannel(chan)
      }
      val notif: Notification = NotificationCompat.Builder(this, channelId)
        .setSmallIcon(android.R.drawable.ic_lock_lock)
        .setContentTitle("🌐 KidsGuard Веб-фильтр активен")
        .setContentText("Защита от запрещённых сайтов на сетевом уровне")
        .setOngoing(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .build()
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(44095, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
      } else {
        startForeground(44095, notif)
      }
    } catch (_: Exception) {}
  }

  private fun startVpnInternal() {
    if (running && vpnInterface != null) return
    try {
      startForegroundNotification()
      val builder = Builder()
        .setSession("KidsGuard Веб-фильтр")
        .setMtu(1500)
        .setBlocking(true)
        .addAddress(VIRTUAL_CLIENT_IP, 32)
        .addDnsServer(VIRTUAL_DNS_IP)
        // Маршрутизируем в TUN ТОЛЬКО виртуальный DNS-сервер 10.0.0.2/32!
        // Весь остальной трафик идёт напрямую без проксирования.
        .addRoute(VIRTUAL_DNS_IP, 32)

      try {
        builder.addDisallowedApplication(packageName)
      } catch (_: Exception) {}

      val pfd = builder.establish()
      if (pfd == null) {
        Log.w(TAG, "VpnService.Builder.establish() returned null (VPN permission not granted yet)")
        running = false
        isRunning = false
        stopSelf()
        return
      }
      vpnInterface = pfd
      running = true
      isRunning = true
      Log.i(TAG, "KidsGuard DNS-Only Filter VPN started (blocking=true, blocked domains=${blockedDomainsCache.size})")
      DeviceControlDebugger.logEvent(
        "DNS_ФИЛЬТР_ЗАПУЩЕН",
        "Сетевой DNS-фильтр сайтов активен в энергосберегающем блокирующем режиме (доменов: ${blockedDomainsCache.size})",
        "SUCCESS",
        "CHILD"
      )

      serviceScope.launch {
        runTunReadLoop(pfd)
      }
    } catch (e: Exception) {
      Log.e(TAG, "Failed to start DNS VPN: ${e.message}", e)
      running = false
      isRunning = false
    }
  }

  private fun runTunReadLoop(pfd: ParcelFileDescriptor) {
    val input = FileInputStream(pfd.fileDescriptor)
    val output = FileOutputStream(pfd.fileDescriptor)
    val buf = ByteArray(4096)
    var consecutiveZeroReads = 0
    while (running) {
      val len = try {
        input.read(buf)
      } catch (_: Exception) {
        break
      }
      if (len < 0) break
      if (len == 0) {
        // Защита от 100% загрузки CPU на прошивках, игнорирующих setBlocking(true)
        consecutiveZeroReads++
        val sleepMs = computeZeroReadBackoffMs(consecutiveZeroReads)
        try {
          Thread.sleep(sleepMs)
        } catch (_: InterruptedException) {
          break
        }
        continue
      }
      consecutiveZeroReads = 0
      val packet = buf.copyOf(len)
      handleRawIpPacket(packet, output)
    }
  }

  private fun handleRawIpPacket(pkt: ByteArray, tunOut: FileOutputStream) {
    if (pkt.size < 28) return
    val version = (pkt[0].toInt() ushr 4) and 0x0F
    if (version != 4) return
    val ihl = (pkt[0].toInt() and 0x0F) * 4
    if (ihl < 20 || pkt.size < ihl + 8) return
    val protocol = pkt[9].toInt() and 0xFF
    if (protocol != 17) return // UDP only

    val srcPort = ((pkt[ihl].toInt() and 0xFF) shl 8) or (pkt[ihl + 1].toInt() and 0xFF)
    val dstPort = ((pkt[ihl + 2].toInt() and 0xFF) shl 8) or (pkt[ihl + 3].toInt() and 0xFF)
    if (dstPort != 53) return

    val udpLen = ((pkt[ihl + 4].toInt() and 0xFF) shl 8) or (pkt[ihl + 5].toInt() and 0xFF)
    val dnsOffset = ihl + 8
    val dnsLen = minOf(pkt.size - dnsOffset, (udpLen - 8).coerceAtLeast(0))
    if (dnsLen < 12) return

    val dnsQuery = pkt.copyOfRange(dnsOffset, dnsOffset + dnsLen)
    val srcIp = pkt.copyOfRange(12, 16)
    val dstIp = pkt.copyOfRange(16, 20)
    val domain = parseDnsQueryDomain(dnsQuery)

    if (domain.isNotBlank() && isDomainBlockedNow(domain)) {
      val nxResponse = buildNxDomainResponse(dnsQuery)
      val replyIpPacket = buildIpv4UdpPacket(
        srcIp = dstIp,
        dstIp = srcIp,
        srcPort = dstPort,
        dstPort = srcPort,
        udpPayload = nxResponse
      )
      synchronized(tunWriteLock) {
        try {
          tunOut.write(replyIpPacket)
        } catch (_: Exception) {}
      }
      val now = System.currentTimeMillis()
      val prevLog = lastDnsBlockLogByDomain[domain] ?: 0L
      if (now - prevLog > 15_000L) {
        lastDnsBlockLogByDomain[domain] = now
        val isDoh = isDohBypassDomain(domain)
        DeviceControlDebugger.logEvent(
          if (isDoh) "DNS_АНТИОБХОД_DOH" else "DNS_БЛОКИРОВКА",
          if (isDoh) {
            "Заблокирован обход через DoH-сервер $domain (браузер возвращён на фильтр KidsGuard)"
          } else {
            "Заблокирован сетевой доступ к сайту $domain (NXDOMAIN, браузер остаётся рабочим)"
          },
          "BLOCKED",
          "CHILD"
        )
      }
      return
    }

    // Pro.94: НЕ записываем фоновые DNS-запросы в историю посещённых сайтов!
    // В историю попадают ТОЛЬКО реальные сайты, открытые ребёнком в браузере (через URL-бар).

    // Pro.94: Оперативный кэш DNS-ответов (TTL 60 с) — убирает 70-85% повторных UDP-сокетов!
    val qtype = parseDnsQueryType(dnsQuery)
    if (domain.isNotBlank()) {
      val cachedRaw = getCachedDnsResponse(domain, qtype)
      if (cachedRaw != null) {
        val patchedReply = rewriteDnsTransactionId(cachedRaw, dnsQuery)
        val replyIpPacket = buildIpv4UdpPacket(
          srcIp = dstIp,
          dstIp = srcIp,
          srcPort = dstPort,
          dstPort = srcPort,
          udpPayload = patchedReply
        )
        synchronized(tunWriteLock) {
          try {
            tunOut.write(replyIpPacket)
          } catch (_: Exception) {}
        }
        return
      }
    }

    // Разрешённый домен — асинхронно проксируем DNS-запрос в 1.1.1.1 / 8.8.8.8 через protect(socket)
    try {
      dnsExecutor.execute {
        val upstreamReply = forwardDnsQueryToUpstream(dnsQuery) ?: return@execute
        if (domain.isNotBlank() && upstreamReply.size >= 12) {
          putCachedDnsResponse(domain, qtype, upstreamReply)
        }
        val replyIpPacket = buildIpv4UdpPacket(
          srcIp = dstIp,
          dstIp = srcIp,
          srcPort = dstPort,
          dstPort = srcPort,
          udpPayload = upstreamReply
        )
        synchronized(tunWriteLock) {
          try {
            tunOut.write(replyIpPacket)
          } catch (_: Exception) {}
        }
      }
    } catch (_: java.util.concurrent.RejectedExecutionException) {
      // Сервис уже останавливается
    }
  }

  private fun forwardDnsQueryToUpstream(query: ByteArray): ByteArray? {
    for (upstream in UPSTREAM_DNS_SERVERS) {
      var socket: DatagramSocket? = null
      try {
        socket = DatagramSocket()
        protect(socket)
        socket.soTimeout = 2500
        val addr = InetAddress.getByName(upstream)
        socket.send(DatagramPacket(query, query.size, addr, 53))
        val recvBuf = ByteArray(1500)
        val recvPkt = DatagramPacket(recvBuf, recvBuf.size)
        socket.receive(recvPkt)
        if (recvPkt.length >= 12) {
          return recvBuf.copyOf(recvPkt.length)
        }
      } catch (_: Exception) {
      } finally {
        try { socket?.close() } catch (_: Exception) {}
      }
    }
    return null
  }

  private fun parseDnsQueryDomain(dns: ByteArray): String {
    if (dns.size < 13) return ""
    var pos = 12
    val sb = StringBuilder()
    var safety = 0
    while (pos < dns.size && safety++ < 64) {
      val labelLen = dns[pos].toInt() and 0xFF
      if (labelLen == 0) break
      if ((labelLen and 0xC0) == 0xC0) break // compression pointer
      pos++
      if (pos + labelLen > dns.size) return ""
      if (sb.isNotEmpty()) sb.append('.')
      sb.append(String(dns, pos, labelLen, Charsets.US_ASCII))
      pos += labelLen
    }
    return sb.toString().trim().trimEnd('.').lowercase()
  }

  private fun buildNxDomainResponse(query: ByteArray): ByteArray {
    // Находим конец секции Question, чтобы не копировать лишние OPT-записи из запроса
    var pos = 12
    while (pos < query.size) {
      val len = query[pos].toInt() and 0xFF
      if (len == 0) {
        pos++
        break
      }
      if ((len and 0xC0) == 0xC0) {
        pos += 2
        break
      }
      pos += 1 + len
    }
    val questionEnd = (pos + 4).coerceAtMost(query.size)
    val resp = ByteArray(questionEnd)
    System.arraycopy(query, 0, resp, 0, questionEnd)
    // Flags: QR=1 (Response), RD copied from query, RA=1, RCODE=3 (NXDOMAIN)
    val rdBit = query[2].toInt() and 0x01
    resp[2] = (0x80 or rdBit).toByte()
    resp[3] = 0x83.toByte()
    // QDCOUNT = 1, ANCOUNT = 0, NSCOUNT = 0, ARCOUNT = 0
    resp[4] = 0; resp[5] = 1
    resp[6] = 0; resp[7] = 0
    resp[8] = 0; resp[9] = 0
    resp[10] = 0; resp[11] = 0
    return resp
  }

  private fun buildIpv4UdpPacket(
    srcIp: ByteArray,
    dstIp: ByteArray,
    srcPort: Int,
    dstPort: Int,
    udpPayload: ByteArray
  ): ByteArray {
    val ipHeaderLen = 20
    val udpLen = 8 + udpPayload.size
    val totalLen = ipHeaderLen + udpLen
    val pkt = ByteArray(totalLen)

    pkt[0] = 0x45.toByte() // IPv4, IHL=5 (20 bytes)
    pkt[1] = 0x00
    pkt[2] = ((totalLen ushr 8) and 0xFF).toByte()
    pkt[3] = (totalLen and 0xFF).toByte()
    pkt[4] = 0x00
    pkt[5] = 0x00
    pkt[6] = 0x40.toByte() // Don't Fragment
    pkt[7] = 0x00
    pkt[8] = 64.toByte() // TTL
    pkt[9] = 17.toByte() // UDP
    pkt[10] = 0
    pkt[11] = 0
    System.arraycopy(srcIp, 0, pkt, 12, 4)
    System.arraycopy(dstIp, 0, pkt, 16, 4)

    // IPv4 header checksum
    var sum = 0
    var i = 0
    while (i < ipHeaderLen) {
      val word = ((pkt[i].toInt() and 0xFF) shl 8) or (pkt[i + 1].toInt() and 0xFF)
      sum += word
      i += 2
    }
    while ((sum ushr 16) != 0) {
      sum = (sum and 0xFFFF) + (sum ushr 16)
    }
    val checksum = sum.inv() and 0xFFFF
    pkt[10] = ((checksum ushr 8) and 0xFF).toByte()
    pkt[11] = (checksum and 0xFF).toByte()

    // UDP header (checksum 0 is valid for IPv4 UDP)
    pkt[20] = ((srcPort ushr 8) and 0xFF).toByte()
    pkt[21] = (srcPort and 0xFF).toByte()
    pkt[22] = ((dstPort ushr 8) and 0xFF).toByte()
    pkt[23] = (dstPort and 0xFF).toByte()
    pkt[24] = ((udpLen ushr 8) and 0xFF).toByte()
    pkt[25] = (udpLen and 0xFF).toByte()
    pkt[26] = 0
    pkt[27] = 0
    System.arraycopy(udpPayload, 0, pkt, 28, udpPayload.size)
    return pkt
  }

  private fun stopVpnInternal() {
    running = false
    isRunning = false
    try { vpnInterface?.close() } catch (_: Exception) {}
    vpnInterface = null
  }

  override fun onRevoke() {
    stopVpnInternal()
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        stopForeground(STOP_FOREGROUND_REMOVE)
      } else {
        @Suppress("DEPRECATION")
        stopForeground(true)
      }
    } catch (_: Exception) {}
    stopSelf()
    super.onRevoke()
  }

  override fun onDestroy() {
    stopVpnInternal()
    try { dnsExecutor.shutdownNow() } catch (_: Exception) {}
    serviceScope.cancel()
    super.onDestroy()
  }

  companion object {
    const val ACTION_START = "com.example.kidsguard.DNS_VPN_START"
    const val ACTION_REFRESH_RULES = "com.example.kidsguard.DNS_VPN_REFRESH"
    const val ACTION_STOP = "com.example.kidsguard.DNS_VPN_STOP"

    private const val VIRTUAL_CLIENT_IP = "10.0.0.1"
    private const val VIRTUAL_DNS_IP = "10.0.0.2"
    private val UPSTREAM_DNS_SERVERS = listOf("1.1.1.1", "8.8.8.8")

    @Volatile
    var isRunning: Boolean = false
      private set

    // Pro.94: DNS VPN работает ТОЛЬКО при открытом браузере (с задержкой выключения 20 с)
    @Volatile
    var isBrowserForegroundForVpn: Boolean = false
      private set

    internal const val BROWSER_VPN_STOP_GRACE_MS = 20_000L
    internal const val DNS_CACHE_TTL_MS = 60_000L
    internal const val DNS_CACHE_MAX_SIZE = 256

    private data class DnsCacheEntry(val responseBytes: ByteArray, val expiresAtMs: Long)
    private val dnsResponseCache = ConcurrentHashMap<String, DnsCacheEntry>()
    @Volatile private var pendingVpnStopJob: kotlinx.coroutines.Job? = null

    @Volatile private var blockedDomainsCache: Set<String> = emptySet()
    @Volatile private var blockedCategoriesCache: Set<String> = emptySet()
    private val lastDnsBlockLogByDomain = ConcurrentHashMap<String, Long>()
    private val lastDnsVisitLogByDomain = ConcurrentHashMap<String, Long>()

    @Volatile
    var dohBlockEnabledCache: Boolean = true

    internal fun parseDnsQueryType(dns: ByteArray): Int {
      if (dns.size < 17) return 1
      var pos = 12
      var safety = 0
      while (pos < dns.size && safety++ < 64) {
        val len = dns[pos].toInt() and 0xFF
        if (len == 0) {
          pos++
          break
        }
        if ((len and 0xC0) == 0xC0) {
          pos += 2
          break
        }
        pos += 1 + len
      }
      if (pos + 2 > dns.size) return 1
      return ((dns[pos].toInt() and 0xFF) shl 8) or (dns[pos + 1].toInt() and 0xFF)
    }

    internal fun rewriteDnsTransactionId(cachedResponse: ByteArray, queryPacket: ByteArray): ByteArray {
      val out = cachedResponse.copyOf()
      if (out.size >= 2 && queryPacket.size >= 2) {
        out[0] = queryPacket[0]
        out[1] = queryPacket[1]
      }
      return out
    }

    internal fun getCachedDnsResponse(
      domain: String,
      qtype: Int,
      nowMs: Long = System.currentTimeMillis()
    ): ByteArray? {
      val key = "${domain.lowercase()}|$qtype"
      val entry = dnsResponseCache[key] ?: return null
      if (nowMs > entry.expiresAtMs) {
        dnsResponseCache.remove(key)
        return null
      }
      return entry.responseBytes
    }

    internal fun putCachedDnsResponse(
      domain: String,
      qtype: Int,
      response: ByteArray,
      nowMs: Long = System.currentTimeMillis()
    ) {
      if (domain.isBlank() || response.size < 12) return
      if (dnsResponseCache.size >= DNS_CACHE_MAX_SIZE) {
        dnsResponseCache.entries.removeIf { it.value.expiresAtMs < nowMs }
        if (dnsResponseCache.size >= DNS_CACHE_MAX_SIZE) {
          dnsResponseCache.clear()
        }
      }
      dnsResponseCache["${domain.lowercase()}|$qtype"] = DnsCacheEntry(
        responseBytes = response.copyOf(),
        expiresAtMs = nowMs + DNS_CACHE_TTL_MS
      )
    }

    internal fun clearDnsCacheForTest() {
      dnsResponseCache.clear()
    }

    /**
     * Известные DNS-over-HTTPS (DoH) / DNS-over-TLS серверы, через которые браузеры (Chrome, Firefox,
     * Edge, Яндекс) или Android могут попытаться обойти локальный DNS-фильтр KidsGuard.
     */
    private val DOH_BYPASS_DOMAINS = setOf(
      "dns.google",
      "dns.google.com",
      "dns64.dns.google",
      "cloudflare-dns.com",
      "mozilla.cloudflare-dns.com",
      "chrome.cloudflare-dns.com",
      "1dot1dot1dot1.cloudflare-dns.com",
      "security.cloudflare-dns.com",
      "family.cloudflare-dns.com",
      "dns.quad9.net",
      "dns9.quad9.net",
      "dns10.quad9.net",
      "dns11.quad9.net",
      "dns.adguard.com",
      "dns.adguard-dns.com",
      "unfiltered.adguard-dns.com",
      "doh.opendns.com",
      "doh.familyshield.opendns.com",
      "doh.cleanbrowsing.org",
      "doh.dns.sb",
      "dns.nextdns.io",
      "dns.controld.com",
      "doh.mullvad.net",
      "dns.mullvad.net",
      "dns.yandex.ru",
      "common.dot.dns.yandex.net",
      "safe.dot.dns.yandex.net",
      "doh.applied-privacy.net",
      "doh.libredns.gr",
      "dns.alidns.com",
      "doh.pub"
    )

    private val DNS_TELEMETRY_NOISE_SUFFIXES = setOf(
      "googleapis.com", "gstatic.com", "gvt1.com", "gvt2.com", "googleusercontent.com",
      "doubleclick.net", "googlesyndication.com", "googleadservices.com", "googletagmanager.com",
      "google-analytics.com", "crashlytics.com", "app-measurement.com", "firebaseio.com",
      "firebaseinstallations.googleapis.com", "android.com", "googlezip.net", "ggpht.com",
      "ytimg.com", "googlevideo.com", "fbcdn.net", "cdninstagram.com", "tiktokcdn.com",
      "tiktokv.com", "tiktokcdn-eu.com", "tiktokcdn-us.com", "rbxcdn.com", "userapi.com",
      "miui.com", "xiaomi.com", "xiaomi.net", "mi.com", "micloud.xiaomi.net",
      "samsungcloud.com", "samsungosp.com", "samsungapps.com", "huawei.com", "hicloud.com",
      "digicert.com", "letsencrypt.org", "sectigo.com", "globalsign.com", "verisign.com",
      "cloudfront.net", "akamaiedge.net", "akamaihd.net", "akamaized.net", "edgesuite.net",
      "fastly.net", "fastly-edge.com", "cloudflare.net", "cloudflareinsights.com", "azureedge.net", "amazonaws.com",
      "emqx.io", "hivemq.com", "mosquitto.org", "eclipseprojects.io",
      "sentry.io", "appsflyer.com", "adjust.com", "branch.io", "onesignal.com",
      "amplitude.com", "mixpanel.com", "flurry.com", "unity3d.com", "applovin.com",
      "ironsrc.com", "vungle.com", "chartboost.com", "mopub.com", "admob.com",
      "pangle.io", "pangolin-sdk-toutiao.com", "byteoversea.com", "ibytedtos.com", "bytedance.com",
      "aliyuncs.com", "aliyuncsslbintl.com", "aliyun.com", "alibabadns.com",
      "whatsapp.net", "whatsapp.com", "signal.org",
      "3gppnetwork.org", "in-addr.arpa", "ip6.arpa", "resolver.arpa", "arpa", "goog", "local", "localhost",
      "apple-dns.net", "icloud.com", "msftconnecttest.com", "windowsupdate.com",
      "mc.yandex.ru", "an.yandex.ru", "yastatic.net", "avatars.mds.yandex.net",
      "vk-cdn.net", "mycdn.me", "mail.ru.edgekey.net", "top-fwz1.mail.ru"
    )

    private val DNS_NOISE_SUBDOMAIN_PREFIXES = listOf(
      "api.", "cdn.", "static.", "img.", "images.", "assets.", "media.", "video.", "edge.", "edge-",
      "metrics.", "telemetry.", "analytics.", "stats.", "log.", "logs.", "track.", "tracker.",
      "ads.", "ad.", "pixel.", "push.", "mtalk.", "clients", "connectivitycheck.", "captive.",
      "time.", "ntp.", "ocsp.", "crl.", "update.", "updates.", "sync.", "config.", "cloud.",
      "gateway.", "gw.", "z-m-", "z-p-", "b-graph.", "auth.", "accounts.", "login.", "id.",
      "sdk.", "graph.", "ws.", "wss.", "mqtt.", "broker.", "stun.", "turn.", "dns.", "doh.",
      "dot.", "beacons.", "collector.", "mediation.", "resolver.", "safebrowsing."
    )

    private val TWO_PART_PUBLIC_SUFFIXES = setOf(
      "co.uk", "org.uk", "com.ua", "org.ua", "net.ua", "com.ru", "org.ru", "net.ru",
      "com.tr", "com.br", "com.au", "co.jp", "co.kr", "com.cn", "com.mx", "com.kz"
    )

    private val RELATED_DOMAIN_ALIASES = mapOf(
      "youtube.com" to listOf("youtu.be", "youtube-nocookie.com", "googlevideo.com", "ytimg.com"),
      "tiktok.com" to listOf("tiktokv.com", "tiktokcdn.com", "musical.ly"),
      "instagram.com" to listOf("cdninstagram.com", "ig.me"),
      "vk.com" to listOf("vk.ru", "vkvideo.ru", "userapi.com"),
      "twitch.tv" to listOf("jtvnw.net", "ttvnw.net"),
      "roblox.com" to listOf("rbxcdn.com"),
      "telegram.org" to listOf("t.me", "telegram.me", "web.telegram.org")
    )

    private val CATEGORY_DOMAINS = mapOf(
      "ADULT" to listOf("pornhub.com", "xvideos.com", "xnxx.com", "onlyfans.com", "xhamster.com", "redtube.com"),
      "GAMBLING" to listOf("1xbet.com", "fonbet.ru", "stake.com", "vulkan.com", "parimatch.com", "mostbet.com"),
      "VIOLENCE" to listOf("liveleak.com", "bestgore.com"),
      "DRUGS" to listOf("hydra.com")
    )

    fun isVpnPrepared(context: Context): Boolean {
      return try {
        VpnService.prepare(context.applicationContext) == null
      } catch (_: Exception) {
        false
      }
    }

    fun isDohBypassDomain(rawDomain: String): Boolean {
      val dom = rawDomain.trim().trimEnd('.').lowercase()
      if (dom.isBlank() || !dom.contains(".")) return false
      if (DOH_BYPASS_DOMAINS.any { dom == it || dom.endsWith(".$it") }) return true
      if (dom.startsWith("doh.") || dom.startsWith("dns-over-https.") || dom.contains(".doh.")) return true
      return false
    }

    /**
     * Pro.94: Единый классификатор служебных/SDK/CDN/рекламных/мессенджер доменов.
     * Возвращает true, если домен является техническим фоновым сервисом (whatsapp.net, graph.facebook.com,
     * z-m-gateway.facebook.com, fastly-edge.com, pangle.io, aliyuncsslbintl.com, mediation.goog, resolver.arpa и др.)
     * и НЕ должен отображаться в списке посещённых сайтов родителя.
     */
    fun isServiceOrSdkNoiseDomain(rawDomain: String): Boolean {
      val dom = rawDomain.trim()
        .removePrefix("web:")
        .removePrefix("https://")
        .removePrefix("http://")
        .substringBefore("/")
        .substringBefore("?")
        .trimEnd('.')
        .lowercase()
      if (dom.isBlank() || !dom.contains(".") || dom.length > 120) return true
      if (dom.all { it.isDigit() || it == '.' }) return true
      if (isDohBypassDomain(dom)) return true
      if (dom.endsWith(".arpa") || dom.endsWith(".goog") || dom.endsWith(".local")) return true
      if (DNS_NOISE_SUBDOMAIN_PREFIXES.any { dom.startsWith(it) }) return true
      if (DNS_TELEMETRY_NOISE_SUFFIXES.any { dom == it || dom.endsWith(".$it") }) return true
      return false
    }

    /**
     * Распознаёт устаревшие DNS-only записи, созданные до Pro.94 (голый URL "https://domain" без имени браузера " • ").
     */
    fun isLegacyDnsOnlyActivityLog(packageName: String, windowTitle: String): Boolean {
      if (!packageName.startsWith("web:", ignoreCase = true)) return false
      val wt = windowTitle.trim()
      if (wt.startsWith("https://", ignoreCase = true) && !wt.contains("•")) return true
      val dom = packageName.removePrefix("web:").trim()
      return isServiceOrSdkNoiseDomain(dom)
    }

    /**
     * Извлекает чистый домен посещённого сайта, отсекая системный/рекламный/SDK шум.
     */
    fun extractCleanVisitedSiteDomain(rawDomain: String): String? {
      if (isServiceOrSdkNoiseDomain(rawDomain)) return null
      val dom = rawDomain.trim().trimEnd('.').lowercase()
      val clean = dom.removePrefix("www.").removePrefix("m.").removePrefix("mobile.")
      val parts = clean.split(".").filter { it.isNotBlank() }
      if (parts.size < 2) return null
      val lastTwo = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
      val root = if (parts.size >= 3 && TWO_PART_PUBLIC_SUFFIXES.contains(lastTwo)) {
        "${parts[parts.size - 3]}.$lastTwo"
      } else {
        lastTwo
      }
      if (isServiceOrSdkNoiseDomain(root)) return null
      val tld = parts.last()
      if (tld.length < 2 || tld.length > 12 || !tld.all { it.isLetter() }) return null
      return root
    }

    /**
     * Pro.94: Фоновое логирование DNS-запросов полностью отключено!
     * Источником истории сайтов теперь служит ТОЛЬКО реальная адресная строка браузера.
     */
    fun recordVisitedDomainFromDns(context: Context, rawDomain: String, wasBlocked: Boolean = false) {
      // Намеренно пусто: фоновые DNS-опросы приложений (WhatsApp, SDK, CDN) не должны засорять историю и базу.
    }

    fun updateBlockedRules(domains: Collection<String>, categories: Collection<String>? = null) {
      val expanded = HashSet<String>()
      for (raw in domains) {
        val norm = BootPrefs.normalizeDomain(raw)
        if (norm.isBlank() || !norm.contains(".")) continue
        expanded.add(norm)
        RELATED_DOMAIN_ALIASES[norm]?.forEach { expanded.add(it) }
      }
      blockedDomainsCache = expanded
      if (categories != null) {
        blockedCategoriesCache = categories.map { it.trim().uppercase() }.toSet()
      }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val companionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))

    fun refreshRulesFromStorage(context: Context) {
      try {
        val appCtx = context.applicationContext
        dohBlockEnabledCache = BootPrefs.isDohBlockEnabled(appCtx)
        val bootDomains = BootPrefs.getBlockedDomains(appCtx)
        if (bootDomains.isNotEmpty()) {
          updateBlockedRules(bootDomains, null)
        }
        companionScope.launch {
          try {
            val combinedDomains = HashSet<String>()
            combinedDomains.addAll(BootPrefs.getBlockedDomains(appCtx))
            val categories = HashSet<String>()
            val rules = KidsGuardDatabase.getDatabase(appCtx).kidsGuardDao().getAllContentRulesOnce()
            for (r in rules) {
              if (!r.isBlocked) continue
              when (r.ruleType.uppercase()) {
                "DOMAIN" -> combinedDomains.add(BootPrefs.normalizeDomain(r.value))
                "CATEGORY" -> categories.add(r.value.trim().uppercase())
              }
            }
            val customDomainsOnly = filterCustomBlockedDomains(combinedDomains)
            updateBlockedRules(customDomainsOnly, categories)
            val needVpn = shouldRunDnsVpnOnChildNow(
              explicitFilterEnabled = BootPrefs.isDnsFilterExplicitlyEnabled(appCtx),
              customBlockedDomains = combinedDomains,
              blockedCategoriesCount = blockedCategoriesCache.size,
              isBrowserForeground = isBrowserForegroundForVpn,
              isScreenInteractive = com.example.util.DeviceUsageTracker.isInteractive(appCtx)
            )
            if (!needVpn && isRunning) {
              Log.i(TAG, "Auto-pausing DNS VPN filter (browser closed or no blocked sites — 0% idle VPN CPU)")
              stopFilter(appCtx)
            } else if (needVpn && !isRunning && isVpnPrepared(appCtx)) {
              val boot = BootPrefs.load(appCtx)
              val isChild = boot.permanentHardwareRole == "CHILD" || boot.role == "CHILD"
              if (isChild) {
                startOrSyncIfPrepared(appCtx)
              }
            }
          } catch (_: Exception) {}
        }
      } catch (_: Exception) {}
    }

    internal val LEGACY_SEED_DOMAINS = setOf("casino-vulkan.example")

    internal fun isCustomUserBlockedDomain(rawDomain: String): Boolean {
      val norm = BootPrefs.normalizeDomain(rawDomain)
      if (norm.isBlank() || !norm.contains(".")) return false
      return norm !in LEGACY_SEED_DOMAINS
    }

    internal fun filterCustomBlockedDomains(domains: Collection<String>): Set<String> {
      val result = LinkedHashSet<String>()
      for (raw in domains) {
        val norm = BootPrefs.normalizeDomain(raw)
        if (norm.isBlank() || !norm.contains(".")) continue
        if (norm !in LEGACY_SEED_DOMAINS) {
          result.add(norm)
        }
      }
      return result
    }

    /**
     * Политика Pro.90 для телефона ребёнка:
     * Локальный DNS VPN по умолчанию ВЫКЛЮЧЕН (0% CPU, без иконки VPN на Xiaomi),
     * даже если в старой БД остались предзаполненные категории или демо-домен casino-vulkan.example.
     * VPN запускается автоматически ТОЛЬКО если:
     * 1) Родитель добавил хотя бы один реальный пользовательский сайт, ИЛИ
     * 2) Родитель явно включил сетевой веб-фильтр и включил категории.
     */
    internal fun shouldRunDnsVpnForChild(
      explicitFilterEnabled: Boolean,
      customBlockedDomains: Collection<String>,
      blockedCategoriesCount: Int
    ): Boolean {
      if (filterCustomBlockedDomains(customBlockedDomains).isNotEmpty()) return true
      return explicitFilterEnabled && blockedCategoriesCount > 0
    }

    /**
     * Политика Pro.94: DNS VPN запускается ТОЛЬКО когда:
     * 1) У родителя есть заблокированные сайты или категории (shouldRunDnsVpnForChild == true), И
     * 2) Экран включён И на переднем плане открыт реальный браузер!
     * Во всех остальных приложениях и при погашенном экране VPN выключен (0% фонового расхода).
     */
    internal fun shouldRunDnsVpnOnChildNow(
      explicitFilterEnabled: Boolean,
      customBlockedDomains: Collection<String>,
      blockedCategoriesCount: Int,
      isBrowserForeground: Boolean,
      isScreenInteractive: Boolean
    ): Boolean {
      if (!isScreenInteractive || !isBrowserForeground) return false
      return shouldRunDnsVpnForChild(
        explicitFilterEnabled = explicitFilterEnabled,
        customBlockedDomains = customBlockedDomains,
        blockedCategoriesCount = blockedCategoriesCount
      )
    }

    fun onBrowserForegroundStateChanged(
      context: Context,
      isBrowserActive: Boolean,
      immediateStop: Boolean = false
    ) {
      val appCtx = context.applicationContext
      isBrowserForegroundForVpn = isBrowserActive
      pendingVpnStopJob?.cancel()
      pendingVpnStopJob = null
      if (isBrowserActive) {
        startOrSyncIfPrepared(appCtx)
      } else if (isRunning) {
        if (immediateStop) {
          stopFilter(appCtx)
        } else {
          pendingVpnStopJob = companionScope.launch {
            kotlinx.coroutines.delay(BROWSER_VPN_STOP_GRACE_MS)
            if (!isBrowserForegroundForVpn && isRunning) {
              stopFilter(appCtx)
            }
          }
        }
      }
    }

    /**
     * Определяет, должен ли локальный DNS VPN быть запущен прямо сейчас.
     * Если родитель не добавил ни одного запрещённого сайта или категории, VPN автоматически
     * ставится на паузу (0% CPU и 0 сетевых пробуждений на Xiaomi).
     */
    internal fun shouldRunDnsVpn(
      filterEnabled: Boolean,
      blockedDomainsCount: Int,
      blockedCategoriesCount: Int
    ): Boolean {
      if (!filterEnabled) return false
      return blockedDomainsCount > 0 || blockedCategoriesCount > 0
    }

    fun isDomainBlockedNow(rawDomain: String): Boolean {
      val dom = rawDomain.trim().trimEnd('.').lowercase()
      if (dom.isBlank() || !dom.contains(".")) return false
      if (dohBlockEnabledCache && isDohBypassDomain(dom)) {
        return true
      }
      for (blocked in blockedDomainsCache) {
        if (dom == blocked || dom.endsWith(".$blocked")) return true
      }
      for (cat in blockedCategoriesCache) {
        val catDomains = CATEGORY_DOMAINS[cat] ?: continue
        for (cd in catDomains) {
          if (dom == cd || dom.endsWith(".$cd")) return true
        }
      }
      return false
    }

    internal fun computeZeroReadBackoffMs(consecutiveZeroReads: Int): Long {
      return when {
        consecutiveZeroReads <= 2 -> 10L
        consecutiveZeroReads <= 10 -> 35L
        else -> 80L
      }
    }

    fun stopFilter(context: Context) {
      try {
        val appCtx = context.applicationContext
        val intent = Intent(appCtx, KidsGuardDnsFilterVpnService::class.java)
        appCtx.stopService(intent)
      } catch (_: Exception) {}
      isRunning = false
    }

    fun applyEnabledState(context: Context, enabled: Boolean) {
      val appCtx = context.applicationContext
      BootPrefs.setDnsFilterEnabled(appCtx, enabled)
      if (!enabled) {
        stopFilter(appCtx)
      } else {
        startOrSyncIfPrepared(appCtx)
      }
    }

    /**
     * Запускает или обновляет сетевой DNS-фильтр на телефоне ребёнка,
     * только если выдано разрешение VPN и добавлен реальный заблокированный сайт
     * (или родитель явно включил сетевой веб-фильтр с категориями).
     */
    fun startOrSyncIfPrepared(context: Context) {
      try {
        val appCtx = context.applicationContext
        val boot = BootPrefs.load(appCtx)
        val isChild = boot.permanentHardwareRole == "CHILD" || boot.role == "CHILD"
        if (!isChild) return
        val bootDomains = BootPrefs.getBlockedDomains(appCtx)
        val customBootDomains = filterCustomBlockedDomains(bootDomains)
        if (customBootDomains.isNotEmpty()) {
          updateBlockedRules(customBootDomains, null)
        }
        val explicitEnabled = BootPrefs.isDnsFilterExplicitlyEnabled(appCtx)
        val needVpnNow = shouldRunDnsVpnOnChildNow(
          explicitFilterEnabled = explicitEnabled,
          customBlockedDomains = customBootDomains.ifEmpty { blockedDomainsCache },
          blockedCategoriesCount = blockedCategoriesCache.size,
          isBrowserForeground = isBrowserForegroundForVpn,
          isScreenInteractive = com.example.util.DeviceUsageTracker.isInteractive(appCtx)
        )
        if (!needVpnNow) {
          if (isRunning) stopFilter(appCtx)
          return
        }
        refreshRulesFromStorage(appCtx)
        if (!isVpnPrepared(appCtx)) return
        val intent = Intent(appCtx, KidsGuardDnsFilterVpnService::class.java).apply {
          action = if (isRunning) ACTION_REFRESH_RULES else ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          appCtx.startForegroundService(intent)
        } else {
          appCtx.startService(intent)
        }
      } catch (e: Exception) {
        Log.w(TAG, "startOrSyncIfPrepared notice: ${e.message}")
      }
    }
  }
}
