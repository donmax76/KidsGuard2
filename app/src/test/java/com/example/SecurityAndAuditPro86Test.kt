package com.example

import com.example.data.pc.PcBlockerClient
import com.example.service.KidsGuardDnsFilterVpnService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityAndAuditPro86Test {

  @Test
  fun pcRoomDefaultIs101701AndStrictlyRejects101702() {
    assertEquals("101-701", PcBlockerClient.getActivePairingCode())
    assertTrue(PcBlockerClient.matchesConfiguredPc("101-701", "pc-a"))
    assertTrue(PcBlockerClient.matchesConfiguredPc("101701", "pc-a"))
    assertFalse("Must strictly reject stranger/test room 101-702", PcBlockerClient.matchesConfiguredPc("101-702", "pc-b"))
    assertFalse("Must strictly reject stranger/test room 101702", PcBlockerClient.matchesConfiguredPc("101702", "pc-b"))
    assertFalse("Must strictly reject arbitrary room 555-999", PcBlockerClient.matchesConfiguredPc("555-999", "pc-c"))
  }

  @Test
  fun dohBypassBlockingWorksAndRespectsToggle() {
    KidsGuardDnsFilterVpnService.dohBlockEnabledCache = true
    assertTrue(KidsGuardDnsFilterVpnService.isDohBypassDomain("dns.google"))
    assertTrue(KidsGuardDnsFilterVpnService.isDohBypassDomain("cloudflare-dns.com"))
    assertTrue(KidsGuardDnsFilterVpnService.isDohBypassDomain("mozilla.cloudflare-dns.com"))
    assertTrue(KidsGuardDnsFilterVpnService.isDohBypassDomain("dns.adguard.com"))
    assertTrue(KidsGuardDnsFilterVpnService.isDohBypassDomain("doh.opendns.com"))
    assertFalse(KidsGuardDnsFilterVpnService.isDohBypassDomain("wikipedia.org"))
    assertFalse(KidsGuardDnsFilterVpnService.isDohBypassDomain("youtube.com"))

    assertTrue(KidsGuardDnsFilterVpnService.isDomainBlockedNow("dns.google"))
    assertTrue(KidsGuardDnsFilterVpnService.isDomainBlockedNow("mozilla.cloudflare-dns.com"))

    KidsGuardDnsFilterVpnService.dohBlockEnabledCache = false
    assertFalse(KidsGuardDnsFilterVpnService.isDomainBlockedNow("dns.google"))
    KidsGuardDnsFilterVpnService.dohBlockEnabledCache = true
  }

  @Test
  fun dnsWebsiteChronologyExtractsCleanDomainsAndFiltersNoise() {
    assertEquals("youtube.com", KidsGuardDnsFilterVpnService.extractCleanVisitedSiteDomain("m.youtube.com"))
    assertEquals("tiktok.com", KidsGuardDnsFilterVpnService.extractCleanVisitedSiteDomain("www.tiktok.com"))
    assertEquals("wikipedia.org", KidsGuardDnsFilterVpnService.extractCleanVisitedSiteDomain("ru.wikipedia.org"))
    assertEquals("bbc.co.uk", KidsGuardDnsFilterVpnService.extractCleanVisitedSiteDomain("www.bbc.co.uk"))

    assertNull(KidsGuardDnsFilterVpnService.extractCleanVisitedSiteDomain("play.googleapis.com"))
    assertNull(KidsGuardDnsFilterVpnService.extractCleanVisitedSiteDomain("mtalk.google.com"))
    assertNull(KidsGuardDnsFilterVpnService.extractCleanVisitedSiteDomain("broker.emqx.io"))
    assertNull(KidsGuardDnsFilterVpnService.extractCleanVisitedSiteDomain("cdn.tiktokcdn.com"))
    assertNull(KidsGuardDnsFilterVpnService.extractCleanVisitedSiteDomain("metrics.icloud.com"))
    assertNull(KidsGuardDnsFilterVpnService.extractCleanVisitedSiteDomain("dns.google"))
  }
}
