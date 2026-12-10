package com.litebox.core.webview

import com.litebox.core.model.CoreWebViewSettings
import com.litebox.core.model.OpenLinksMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import uniffi.litebox_core.CleanedUrlResult
import uniffi.litebox_core.ContentBlockerEngine
import uniffi.litebox_core.cleanUrl as rustCleanUrl
import java.io.File

class NavigationDecisionEngineTest {
    private lateinit var blockerEngine: ContentBlockerEngine
    private var trackingEnabled: Boolean = true
    private val oauthHosts = setOf("accounts.google.com", "github.com")

    private lateinit var engine: NavigationDecisionEngine

    @Before
    fun setUp() {
        val pslPath = requireNotNull(System.getProperty("litebox.pslAssetPath")) {
            "litebox.pslAssetPath system property must be set"
        }
        val pslFile = File(pslPath)
        assertTrue("Expected PSL asset file at $pslPath", pslFile.isFile)
        blockerEngine = ContentBlockerEngine(pslFile.readBytes())
        val parsed = blockerEngine.parseHostsText(
            "0.0.0.0 blockedsite.com\n0.0.0.0 malware.example.org",
        )
        blockerEngine.replaceHosts(parsed.hostsNewlineJoined)

        val contentBlocker = object : ContentBlockerEvaluator {
            override suspend fun ensureHydratedForSubresource(timeoutMs: Long) = Unit
            override fun isHostBlocked(host: String?, checkEtld: Boolean): Boolean =
                !host.isNullOrEmpty() && blockerEngine.isHostBlocked(host, checkEtld)

            override fun isUrlBlocked(url: String, checkEtld: Boolean): Boolean =
                blockerEngine.isBlocked(url, checkEtld)

            override fun effectiveTldPlusOne(host: String): String? =
                blockerEngine.effectiveTldPlusOne(host)
        }
        val trackingCleaner = object : TrackingUrlCleaner {
            override fun isEnabled(): Boolean = trackingEnabled
            override suspend fun refreshEnabled() = Unit
            override fun cleanUrl(rawUrl: String): CleanedUrlResult = rustCleanUrl(rawUrl)
            override fun onTrackingParamsRemoved(removedCount: Int) = Unit
        }
        val oauthAllowlist = object : OAuthAllowlistEvaluator {
            override suspend fun warmUp() = Unit
            override fun isOAuthUrlImmediate(url: String): Boolean {
                val host = url.substringAfter("://", "").substringBefore('/').substringBefore(':').lowercase()
                return host in oauthHosts
            }
        }
        engine = NavigationDecisionEngine(
            contentBlocker = contentBlocker,
            trackingCleaner = trackingCleaner,
            oAuthAllowlist = oauthAllowlist,
        )
    }

    @After
    fun tearDown() {
        blockerEngine.close()
    }

    @Test
    fun evaluate_mainFrameSixStepPrecedence_enforcesOrder() {
        val userScriptHandler = SpecialUrlHandler(
            id = "userscript",
            matches = { it.endsWith(".user.js", ignoreCase = true) },
            onHandle = {},
        )
        val blockedScriptUrl = "https://blockedsite.com/install.user.js"

        // 1. Special handlers win over blocker even on blocked hosts in main frame
        val specialDecision = engine.evaluate(
            url = blockedScriptUrl,
            settings = CoreWebViewSettings(blockMalware = true),
            incognito = false,
            primaryHostEtldPlusOne = "example.com",
            specialUrlHandlers = listOf(userScriptHandler),
            isForMainFrame = true,
            hasGesture = true,
        )
        assertEquals(
            NavigationDecision.InvokeSpecialHandler(userScriptHandler, blockedScriptUrl),
            specialDecision,
        )

        // 2. about:blank bypasses blocker and routing
        assertEquals(
            NavigationDecision.AllowInApp("about:blank"),
            engine.evaluate(
                url = "about:blank",
                settings = CoreWebViewSettings(openLinks = OpenLinksMode.BROWSER),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
            ),
        )

        // 3. Full-page content blocker beats Play Store / tracking / routing (including eTLD+1 subdomains)
        assertEquals(
            NavigationDecision.Blocked("https://sub.blockedsite.com/page", PageBlockReason.CONTENT_BLOCKER),
            engine.evaluate(
                url = "https://sub.blockedsite.com/page",
                settings = CoreWebViewSettings(blockMalware = true),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
            ),
        )

        // 4. Play Store / market:// blocked when allowAppInstalls == false
        assertEquals(
            NavigationDecision.Blocked("https://play.google.com/store/apps/details?id=com.foo", PageBlockReason.APP_INSTALL_ATTEMPT),
            engine.evaluate(
                url = "https://play.google.com/store/apps/details?id=com.foo",
                settings = CoreWebViewSettings(allowAppInstalls = false),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
            ),
        )
        assertEquals(
            NavigationDecision.Blocked("https://play.app.goo.gl/xyz", PageBlockReason.APP_INSTALL_ATTEMPT),
            engine.evaluate(
                url = "https://play.app.goo.gl/xyz",
                settings = CoreWebViewSettings(allowAppInstalls = false),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
            ),
        )
        assertEquals(
            NavigationDecision.Blocked("https://play.google.com./store/apps/details?id=x", PageBlockReason.APP_INSTALL_ATTEMPT),
            engine.evaluate(
                url = "https://play.google.com./store/apps/details?id=x",
                settings = CoreWebViewSettings(allowAppInstalls = false),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
            ),
        )
        assertEquals(
            NavigationDecision.Blocked("https://play.app.goo.gl./xyz", PageBlockReason.APP_INSTALL_ATTEMPT),
            engine.evaluate(
                url = "https://play.app.goo.gl./xyz",
                settings = CoreWebViewSettings(allowAppInstalls = false),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
            ),
        )
        assertEquals(
            NavigationDecision.Blocked("market://details?id=com.foo", PageBlockReason.APP_INSTALL_ATTEMPT),
            engine.evaluate(
                url = "market://details?id=com.foo",
                settings = CoreWebViewSettings(allowAppInstalls = false, allowAppLaunches = true),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
            ),
        )

        // 5. Non-HTTP(S) schemes respect allowAppLaunches, except unsafe web schemes
        assertEquals(
            NavigationDecision.LaunchNonHttpIntent("tel:+15551234567"),
            engine.evaluate(
                url = "tel:+15551234567",
                settings = CoreWebViewSettings(allowAppLaunches = true),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
            ),
        )
        assertEquals(
            NavigationDecision.Blocked("tel:+15551234567", PageBlockReason.NON_HTTP_URL),
            engine.evaluate(
                url = "tel:+15551234567",
                settings = CoreWebViewSettings(allowAppLaunches = false),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
            ),
        )
        assertEquals(
            NavigationDecision.Blocked("javascript:alert(1)", PageBlockReason.NON_HTTP_URL),
            engine.evaluate(
                url = "javascript:alert(1)",
                settings = CoreWebViewSettings(allowAppLaunches = true),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
            ),
        )

        // 6. Rust tracking parameter removal triggers ReloadCleanedUrl
        trackingEnabled = true
        val cleanedDecision = engine.evaluate(
            url = "https://external.org/article?utm_source=feed&id=42",
            settings = CoreWebViewSettings(openLinks = OpenLinksMode.BROWSER),
            incognito = false,
            primaryHostEtldPlusOne = "example.com",
            specialUrlHandlers = emptyList(),
        )
        assertEquals(
            NavigationDecision.ReloadCleanedUrl("https://external.org/article?id=42", 1),
            cleanedDecision,
        )

        // 7. IN_APP vs BROWSER routing (Incognito, same eTLD+1, cached OAuth stay in-app)
        assertEquals(
            NavigationDecision.RouteExternalBrowser("https://external.org/article?id=42"),
            engine.evaluate(
                url = "https://external.org/article?id=42",
                settings = CoreWebViewSettings(openLinks = OpenLinksMode.BROWSER),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
            ),
        )
        assertEquals(
            NavigationDecision.AllowInApp("https://external.org/article?id=42"),
            engine.evaluate(
                url = "https://external.org/article?id=42",
                settings = CoreWebViewSettings(openLinks = OpenLinksMode.IN_APP),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
            ),
        )
        assertEquals(
            NavigationDecision.AllowInApp("https://external.org/article?id=42"),
            engine.evaluate(
                url = "https://external.org/article?id=42",
                settings = CoreWebViewSettings(openLinks = OpenLinksMode.BROWSER),
                incognito = true,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
            ),
        )
        assertEquals(
            NavigationDecision.AllowInApp("https://sub.example.co.uk/docs"),
            engine.evaluate(
                url = "https://sub.example.co.uk/docs",
                settings = CoreWebViewSettings(openLinks = OpenLinksMode.BROWSER),
                incognito = false,
                primaryHostEtldPlusOne = "example.co.uk",
                specialUrlHandlers = emptyList(),
            ),
        )
        assertEquals(
            NavigationDecision.AllowInApp("https://accounts.google.com/o/oauth2/auth"),
            engine.evaluate(
                url = "https://accounts.google.com/o/oauth2/auth",
                settings = CoreWebViewSettings(openLinks = OpenLinksMode.BROWSER),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
            ),
        )
    }

    @Test
    fun evaluate_subframeSafetyRules_preventsTopFrameHijackAndGesturelessLaunches() {
        val userScriptHandler = SpecialUrlHandler(
            id = "userscript",
            matches = { it.endsWith(".user.js", ignoreCase = true) },
            onHandle = {},
        )

        // about:blank in subframe -> AllowSubframe
        assertEquals(
            NavigationDecision.AllowSubframe("about:blank"),
            engine.evaluate(
                url = "about:blank",
                settings = CoreWebViewSettings(openLinks = OpenLinksMode.BROWSER),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = listOf(userScriptHandler),
                isForMainFrame = false,
                hasGesture = false,
            ),
        )

        // .user.js special handler is NOT invoked in subframe
        assertEquals(
            NavigationDecision.AllowSubframe("https://cdn.example.org/script.user.js"),
            engine.evaluate(
                url = "https://cdn.example.org/script.user.js",
                settings = CoreWebViewSettings(openLinks = OpenLinksMode.BROWSER),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = listOf(userScriptHandler),
                isForMainFrame = false,
                hasGesture = true,
            ),
        )

        // Blocked host in subframe -> BlockSubframe (NOT Blocked)
        assertEquals(
            NavigationDecision.BlockSubframe("https://malware.example.org/frame", PageBlockReason.CONTENT_BLOCKER),
            engine.evaluate(
                url = "https://malware.example.org/frame",
                settings = CoreWebViewSettings(blockMalware = true),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
                isForMainFrame = false,
                hasGesture = true,
            ),
        )

        // intent://foo without gesture in subframe -> BlockSubframe even when allowAppLaunches = true
        assertEquals(
            NavigationDecision.BlockSubframe("intent://foo#Intent;scheme=app;end", PageBlockReason.NON_HTTP_URL),
            engine.evaluate(
                url = "intent://foo#Intent;scheme=app;end",
                settings = CoreWebViewSettings(allowAppLaunches = true),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
                isForMainFrame = false,
                hasGesture = false,
            ),
        )

        // intent://foo WITH gesture in subframe -> LaunchNonHttpIntent
        assertEquals(
            NavigationDecision.LaunchNonHttpIntent("intent://foo#Intent;scheme=app;end"),
            engine.evaluate(
                url = "intent://foo#Intent;scheme=app;end",
                settings = CoreWebViewSettings(allowAppLaunches = true),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
                isForMainFrame = false,
                hasGesture = true,
            ),
        )

        // Unsafe web schemes rejected unconditionally even when allowAppLaunches = true and hasGesture = true
        val unsafeUrls = listOf(
            "file:///etc/passwd",
            "content://a/b",
            "javascript:alert(1)",
            "data:text/html,x",
            "blob:https://a/b",
            "about:srcdoc",
            "about:config",
        )
        for (unsafeUrl in unsafeUrls) {
            assertEquals(
                "Main frame should block $unsafeUrl",
                NavigationDecision.Blocked(unsafeUrl, PageBlockReason.NON_HTTP_URL),
                engine.evaluate(
                    url = unsafeUrl,
                    settings = CoreWebViewSettings(allowAppLaunches = true),
                    incognito = false,
                    primaryHostEtldPlusOne = "example.com",
                    specialUrlHandlers = emptyList(),
                    isForMainFrame = true,
                    hasGesture = true,
                ),
            )
            assertEquals(
                "Subframe should block $unsafeUrl",
                NavigationDecision.BlockSubframe(unsafeUrl, PageBlockReason.NON_HTTP_URL),
                engine.evaluate(
                    url = unsafeUrl,
                    settings = CoreWebViewSettings(allowAppLaunches = true),
                    incognito = false,
                    primaryHostEtldPlusOne = "example.com",
                    specialUrlHandlers = emptyList(),
                    isForMainFrame = false,
                    hasGesture = true,
                ),
            )
        }

        // Tracking URL or external domain in subframe with openLinks = BROWSER -> AllowSubframe
        assertEquals(
            NavigationDecision.AllowSubframe("https://external.org/embed?utm_source=1"),
            engine.evaluate(
                url = "https://external.org/embed?utm_source=1",
                settings = CoreWebViewSettings(openLinks = OpenLinksMode.BROWSER),
                incognito = false,
                primaryHostEtldPlusOne = "example.com",
                specialUrlHandlers = emptyList(),
                isForMainFrame = false,
                hasGesture = true,
            ),
        )
    }
}
