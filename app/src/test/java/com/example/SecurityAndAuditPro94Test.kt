package com.example

import com.example.service.KidsGuardDnsFilterVpnService
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Модульные тесты KidsGuard v3.3.35 Pro.94:
 * 1. Полное отсечение фоновых служебных/SDK/CDN/мессенджер доменов из списков посещённых сайтов.
 * 2. Отделение устаревших сырых DNS-записей ("https://domain" без браузера) от реальных визитов из браузера.
 * 3. Режим DNS VPN «только при открытом браузере» (0% VPN в других приложениях и при выключенном экране).
 * 4. Оперативный DNS-кэш (TTL 60 с) с корректной подменой 2-байтного Transaction ID.
 */
class SecurityAndAuditPro94Test {

  @Test
  fun serviceAndSdkNoiseDomainsAreRejectedWhileRealBrowserSitesPass() {
    val junkDomains = listOf(
      "graph.facebook.com",
      "z-m-gateway.facebook.com",
      "whatsapp.net",
      "e5.whatsapp.net",
      "fastly-edge.com",
      "pangle.io",
      "aliyuncsslbintl.com",
      "mediation.goog",
      "resolver.arpa",
      "api.tiktokv.com",
      "cdn.doubleclick.net",
      "mtalk.google.com",
      "127.0.0.1"
    )
    for (dom in junkDomains) {
      assertTrue("Service/SDK domain '$dom' MUST be filtered out", KidsGuardDnsFilterVpnService.isServiceOrSdkNoiseDomain(dom))
    }

    val realBrowserSites = listOf(
      "youtube.com",
      "wikipedia.org",
      "vk.com",
      "ozon.ru",
      "github.com",
      "bbc.com",
      "google.com"
    )
    for (site in realBrowserSites) {
      assertFalse("Real website '$site' MUST pass browser filter", KidsGuardDnsFilterVpnService.isServiceOrSdkNoiseDomain(site))
    }
  }

  @Test
  fun legacyDnsOnlyLogsAreIdentifiedWhileRealBrowserLogsRemainIntact() {
    // Legacy DNS log (bare https:// URL with no browser separator "•")
    assertTrue(KidsGuardDnsFilterVpnService.isLegacyDnsOnlyActivityLog("web:google.com", "https://google.com"))
    assertTrue(KidsGuardDnsFilterVpnService.isLegacyDnsOnlyActivityLog("web:whatsapp.net", "https://whatsapp.net"))
    assertTrue(KidsGuardDnsFilterVpnService.isLegacyDnsOnlyActivityLog("web:pangle.io", "🌐 pangle.io • Chrome"))

    // Real browser visit recorded from URL bar (has "• Chrome" and is a real site)
    assertFalse(KidsGuardDnsFilterVpnService.isLegacyDnsOnlyActivityLog("web:youtube.com", "🌐 youtube.com • Chrome (https://youtube.com/watch?v=1)"))
    assertFalse(KidsGuardDnsFilterVpnService.isLegacyDnsOnlyActivityLog("web:google.com", "🌐 google.com • Chrome"))
    assertFalse(KidsGuardDnsFilterVpnService.isLegacyDnsOnlyActivityLog("com.whatsapp", "WhatsApp"))
  }

  @Test
  fun dnsVpnRunsOnlyWhenBrowserIsForegroundAndScreenIsOn() {
    val blocked = listOf("facebook.com")

    // Browser NOT foreground -> VPN MUST BE OFF (0% background battery)
    assertFalse(
      KidsGuardDnsFilterVpnService.shouldRunDnsVpnOnChildNow(
        explicitFilterEnabled = true,
        customBlockedDomains = blocked,
        blockedCategoriesCount = 1,
        isBrowserForeground = false,
        isScreenInteractive = true
      )
    )
    // Screen OFF even if browser was last app -> VPN MUST BE OFF
    assertFalse(
      KidsGuardDnsFilterVpnService.shouldRunDnsVpnOnChildNow(
        explicitFilterEnabled = true,
        customBlockedDomains = blocked,
        blockedCategoriesCount = 1,
        isBrowserForeground = true,
        isScreenInteractive = false
      )
    )
    // Browser foreground + Screen ON + blocked site -> VPN MUST BE ON
    assertTrue(
      KidsGuardDnsFilterVpnService.shouldRunDnsVpnOnChildNow(
        explicitFilterEnabled = false,
        customBlockedDomains = blocked,
        blockedCategoriesCount = 0,
        isBrowserForeground = true,
        isScreenInteractive = true
      )
    )
    // Browser foreground + Screen ON + NO blocked sites/categories -> VPN MUST BE OFF
    assertFalse(
      KidsGuardDnsFilterVpnService.shouldRunDnsVpnOnChildNow(
        explicitFilterEnabled = false,
        customBlockedDomains = emptyList(),
        blockedCategoriesCount = 0,
        isBrowserForeground = true,
        isScreenInteractive = true
      )
    )
  }

  @Test
  fun dnsResponseCacheHitsWithinTtlRewritesTransactionIdAndExpiresAfter60s() {
    KidsGuardDnsFilterVpnService.clearDnsCacheForTest()
    val storedResp = byteArrayOf(0x11, 0x22, 0x81.toByte(), 0x80.toByte(), 0, 1, 0, 1, 0, 0, 0, 0)
    val t0 = 1_000_000L

    KidsGuardDnsFilterVpnService.putCachedDnsResponse("youtube.com", 1, storedResp, nowMs = t0)

    val hit = KidsGuardDnsFilterVpnService.getCachedDnsResponse("YOUTUBE.COM", 1, nowMs = t0 + 30_000L)
    assertNotNull("DNS cache must hit within 60s TTL", hit)

    val newQuery = byteArrayOf(0xAB.toByte(), 0xCD.toByte(), 0x01, 0x00)
    val patched = KidsGuardDnsFilterVpnService.rewriteDnsTransactionId(hit!!, newQuery)
    assertEquals(0xAB.toByte(), patched[0])
    assertEquals(0xCD.toByte(), patched[1])
    assertArrayEquals(storedResp.copyOfRange(2, storedResp.size), patched.copyOfRange(2, patched.size))

    val expired = KidsGuardDnsFilterVpnService.getCachedDnsResponse("youtube.com", 1, nowMs = t0 + 65_000L)
    assertNull("DNS cache entry must expire after 60s TTL", expired)
    KidsGuardDnsFilterVpnService.clearDnsCacheForTest()
  }
}
