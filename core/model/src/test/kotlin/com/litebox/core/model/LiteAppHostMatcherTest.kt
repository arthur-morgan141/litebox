package com.litebox.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiteAppHostMatcherTest {
    private val testEtldResolver: (String) -> String? = { host ->
        val normalized = host.trimEnd('.').lowercase()
        when {
            normalized == "news.example.com" || normalized.endsWith(".news.example.com") -> "news.example.com"
            normalized == "example.com" || normalized.endsWith(".example.com") -> "example.com"
            else -> null
        }
    }

    @Test
    fun findBestMatch_threeTierPriority_prefersExactThenEtldToHostThenEtldToEtld() {
        val tier3App = LiteApp(key = "tier3", name = "WWW News", startUrl = "https://www.news.example.com/")
        val tier2App = LiteApp(key = "tier2", name = "News Root", startUrl = "https://news.example.com/")
        val tier1App = LiteApp(key = "tier1", name = "Mobile News", startUrl = "https://m.news.example.com/")

        val target = "https://m.news.example.com/story/1"

        // Tier 1 beats Tier 2 and Tier 3 regardless of input order
        assertEquals(
            "tier1",
            LiteAppHostMatcher.findBestMatch(target, listOf(tier3App, tier2App, tier1App), testEtldResolver)?.key,
        )
        // Tier 2 beats Tier 3 regardless of input order
        assertEquals(
            "tier2",
            LiteAppHostMatcher.findBestMatch(target, listOf(tier3App, tier2App), testEtldResolver)?.key,
        )
        // Tier 3 matches when Tiers 1 and 2 are absent
        assertEquals(
            "tier3",
            LiteAppHostMatcher.findBestMatch(target, listOf(tier3App), testEtldResolver)?.key,
        )

        // Trailing FQDN dot and uppercase host normalize cleanly
        val exampleApp = LiteApp(key = "ex", name = "Example", startUrl = "https://example.com")
        assertEquals(
            "ex",
            LiteAppHostMatcher.findBestMatch("https://Example.COM./p", listOf(exampleApp), testEtldResolver)?.key,
        )
    }

    @Test
    fun findBestMatch_portsAndIpLiterals_isolatesPortsAndAllowsTier1IpOnly() {
        val defaultApp = LiteApp(key = DEFAULT_LITE_APP_KEY, name = "Default", startUrl = "https://example.com/")
        val localhost9090 = LiteApp(key = "local-9090", name = "Local 9090", startUrl = "http://localhost:9090/")
        val exampleImplicitPort = LiteApp(key = "example", name = "Example", startUrl = "https://example.com/")
        val loopback8080 = LiteApp(key = "ip-8080", name = "IP 8080", startUrl = "http://127.0.0.1:8080/")
        val otherIp8080 = LiteApp(key = "ip-other", name = "Other IP", startUrl = "http://192.168.1.1:8080/")

        val apps = listOf(defaultApp, localhost9090, exampleImplicitPort, loopback8080, otherIp8080)

        // Port isolation
        assertNull(LiteAppHostMatcher.findBestMatch("http://localhost:8080/a", apps, testEtldResolver))
        // Default HTTPS port 443 matches implicit HTTPS port
        assertEquals("example", LiteAppHostMatcher.findBestMatch("https://example.com:443/a", apps, testEtldResolver)?.key)
        // Tier 1 IP match works
        assertEquals("ip-8080", LiteAppHostMatcher.findBestMatch("http://127.0.0.1:8080/x", apps, testEtldResolver)?.key)
        // Unrelated IP does not falsely match on Tier 2/3 when effectiveTldPlusOne returns null
        assertNull(LiteAppHostMatcher.findBestMatch("http://10.0.0.1:8080/x", apps, testEtldResolver))
        // DEFAULT_LITE_APP_KEY is skipped even if its startUrl matches
        assertNull(LiteAppHostMatcher.findBestMatch("https://example.com/", listOf(defaultApp), testEtldResolver))
    }

    @Test
    fun findBestMatch_sameTierTie_preservesInputOrder() {
        val wwwApp = LiteApp(key = "www", name = "WWW", startUrl = "https://www.example.com/")
        val appSub = LiteApp(key = "app", name = "App", startUrl = "https://app.example.com/")

        assertEquals(
            "www",
            LiteAppHostMatcher.findBestMatch("https://m.example.com/", listOf(wwwApp, appSub), testEtldResolver)?.key,
        )
        assertEquals(
            "app",
            LiteAppHostMatcher.findBestMatch("https://m.example.com/", listOf(appSub, wwwApp), testEtldResolver)?.key,
        )
    }
}
