package com.litebox.feature.admin.backup

import com.litebox.core.database.LiteAppExportBundle
import com.litebox.core.database.LiteAppRestoreBundle
import com.litebox.core.model.CoreWebViewSettings
import com.litebox.core.model.DayNightMode
import com.litebox.core.model.Endpoint
import com.litebox.core.model.EndpointRole
import com.litebox.core.model.LiteApp
import com.litebox.core.model.LiteAppValidators
import com.litebox.core.model.LiteBoxManifest
import com.litebox.core.model.OpenLinksMode
import com.litebox.core.model.PermissionState
import com.litebox.core.model.Permissions
import com.litebox.core.model.Sandbox
import com.litebox.core.model.UserScriptRef
import com.litebox.feature.admin.NamedArchivePayload
import com.litebox.feature.admin.ReadArchiveEntry
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.litebox_core.ArchiveExtractOptions
import uniffi.litebox_core.createLiteboxArchive
import uniffi.litebox_core.extractLiteboxArchive
import uniffi.litebox_core.generateLiteAppKey
import uniffi.litebox_core.sanitizeFilename

class LiteBoxBackupCodecTest {
    @Test
    fun isEncryptedLiteboxArchive_detectsMagicHeaderOnly() {
        val magicHeader = byteArrayOf(
            'L'.code.toByte(),
            'B'.code.toByte(),
            'E'.code.toByte(),
            'N'.code.toByte(),
            'C'.code.toByte(),
            '1'.code.toByte(),
            0,
            0,
        )

        assertTrue(LiteBoxBackupCodec.isEncryptedLiteboxArchive(magicHeader))
        assertTrue(LiteBoxBackupCodec.isEncryptedLiteboxArchive(magicHeader + byteArrayOf(1, 2, 3, 4)))

        assertFalse(LiteBoxBackupCodec.isEncryptedLiteboxArchive(byteArrayOf()))
        assertFalse(LiteBoxBackupCodec.isEncryptedLiteboxArchive(magicHeader.copyOfRange(0, 7)))
        assertFalse(
            LiteBoxBackupCodec.isEncryptedLiteboxArchive(
                "LBENC2\u0000\u0000".toByteArray(Charsets.US_ASCII),
            ),
        )
        assertFalse(LiteBoxBackupCodec.isEncryptedLiteboxArchive(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0, 0, 0, 0)))
    }

    @Test
    fun archiveGatewayDtoEquality_usesByteContentComparison() {
        val payloadA = NamedArchivePayload("app.litebox", byteArrayOf(1, 2, 3))
        val payloadB = NamedArchivePayload("app.litebox", byteArrayOf(1, 2, 3))
        val payloadC = NamedArchivePayload("app.litebox", byteArrayOf(1, 2, 4))
        assertEquals(payloadA, payloadB)
        assertEquals(payloadA.hashCode(), payloadB.hashCode())
        assertNotEquals(payloadA, payloadC)

        val readA = ReadArchiveEntry("app.litebox", byteArrayOf(4, 5, 6))
        val readB = ReadArchiveEntry("app.litebox", byteArrayOf(4, 5, 6))
        val readC = ReadArchiveEntry("other.litebox", byteArrayOf(4, 5, 6))
        assertEquals(readA, readB)
        assertEquals(readA.hashCode(), readB.hashCode())
        assertNotEquals(readA, readC)
    }

    @Test
    fun buildExportManifest_and_encodeManifestJson_emitV5SchemaAndFilterInvalidRefs() {
        val bundle = LiteAppExportBundle(
            liteApp = LiteApp(
                id = 42L,
                key = "news.example-12345678",
                name = "Example News",
                startUrl = "https://news.example/",
                sandbox = Sandbox.BLUE.suffix,
                themeColorHex = "#abc",
                displayOrder = 7L,
                settings = CoreWebViewSettings(
                    dayNightMode = DayNightMode.NIGHT,
                    openLinks = OpenLinksMode.BROWSER,
                ),
                permissions = Permissions(location = PermissionState.GRANTED),
            ),
            endpoints = listOf(
                Endpoint(
                    id = 1L,
                    liteAppKey = "news.example-12345678",
                    role = EndpointRole.BOOKMARK,
                    url = "https://news.example/saved",
                    enabled = true,
                    name = "Saved",
                    displayOrder = 0L,
                ),
                Endpoint(
                    id = 2L,
                    liteAppKey = "news.example-12345678",
                    role = EndpointRole.SEARCH,
                    url = "https://news.example/search?q=%s",
                    enabled = true,
                    name = "Search",
                ),
                Endpoint(
                    id = 3L,
                    liteAppKey = "news.example-12345678",
                    role = EndpointRole.FEED,
                    url = "https://news.example/rss.xml",
                    enabled = false,
                    name = "RSS",
                ),
                Endpoint(
                    id = 4L,
                    liteAppKey = "news.example-12345678",
                    role = EndpointRole.SHARE,
                    url = "https://news.example/share?u=%u&t=%t&s=%s",
                    enabled = true,
                    name = "Share",
                ),
                Endpoint(
                    id = 5L,
                    liteAppKey = "news.example-12345678",
                    role = EndpointRole.MONITOR,
                    url = "https://news.example/headlines",
                    enabled = true,
                    name = "Headlines",
                    selector = "article.top",
                ),
            ),
            tagNames = listOf("  News  ", "", "Bad\u0007Tag", "News", "Reading"),
            userScripts = listOf(
                UserScriptRef("night-reader.user.js"),
                UserScriptRef("../evil.user.js"),
                UserScriptRef("not-a-userscript.js"),
            ),
        )

        val manifest = LiteBoxBackupCodec.buildExportManifest(bundle)
        assertEquals(5, manifest.manifestVersion)
        assertTrue(manifest.icons.isEmpty())
        assertNull(manifest.displayOrder)
        assertNull(manifest.display)
        assertEquals("sandbox.blue", manifest.sandbox)
        assertEquals("#AABBCC", manifest.themeColor)
        assertEquals(listOf("News", "Reading"), manifest.tags)
        assertEquals(setOf(UserScriptRef("night-reader.user.js")), manifest.userScripts)
        assertEquals(1, manifest.bookmarks.size)
        assertEquals(1, manifest.search.size)
        assertEquals(1, manifest.feeds.size)
        assertEquals(1, manifest.share.size)
        assertEquals(1, manifest.monitors.size)
        assertEquals("article.top", manifest.monitors.single().selector)

        val defaultSandboxManifest = LiteBoxBackupCodec.buildExportManifest(
            bundle.copy(liteApp = bundle.liteApp.copy(sandbox = "")),
        )
        assertNull(defaultSandboxManifest.sandbox)

        val json = LiteBoxBackupCodec.encodeManifestJson(manifest)
        assertTrue(json.contains("\"manifest_version\": 5"))
        val topLevel = Json.parseToJsonElement(json).jsonObject
        assertEquals("5", topLevel["manifest_version"]?.jsonPrimitive?.content)
        assertFalse("display_order" in topLevel)
        assertFalse("display" in topLevel)
        assertFalse("icons" in topLevel)
        assertEquals(
            "0",
            topLevel["bookmarks"]?.jsonArray?.single()?.jsonObject?.get("display_order")?.jsonPrimitive?.content,
        )
        assertTrue(json.contains("night-reader.user.js"))
    }

    @Test
    fun buildExportFilename_sanitizesCaps128AndDeduplicatesCaseInsensitively() {
        val existing = mutableSetOf<String>()

        val first = LiteBoxBackupCodec.buildExportFilename(
            appName = "My: News / App.litebox",
            key = "news-1234",
            sanitizeFn = ::sanitizeFilename,
            existingNames = existing,
        )
        assertEquals("My News App.litebox", first)

        val second = LiteBoxBackupCodec.buildExportFilename(
            appName = "my: news / app",
            key = "news-5678",
            sanitizeFn = ::sanitizeFilename,
            existingNames = existing,
        )
        assertEquals("my news app-1.litebox", second)

        val keyFallback = LiteBoxBackupCodec.buildExportFilename(
            appName = "???",
            key = "fallback-key",
            sanitizeFn = ::sanitizeFilename,
            existingNames = existing,
        )
        assertEquals("fallback-key.litebox", keyFallback)

        val defaultFallback = LiteBoxBackupCodec.buildExportFilename(
            appName = "***",
            key = "///",
            sanitizeFn = ::sanitizeFilename,
            existingNames = existing,
        )
        assertEquals("liteapp.litebox", defaultFallback)

        val longName = "A".repeat(200)
        val longFirst = LiteBoxBackupCodec.buildExportFilename(
            appName = longName,
            key = "long-1",
            sanitizeFn = ::sanitizeFilename,
            existingNames = existing,
        )
        val longSecond = LiteBoxBackupCodec.buildExportFilename(
            appName = longName,
            key = "long-2",
            sanitizeFn = ::sanitizeFilename,
            existingNames = existing,
        )
        assertEquals(128, longFirst.length)
        assertEquals(128, longSecond.length)
        assertTrue(longFirst.endsWith(".litebox"))
        assertTrue(longSecond.endsWith("-1.litebox"))
    }

    @Test
    fun parseAndNormalizeRestoreManifest_supportsV3ToV5AndRejectsUnsafeInputs() {
        for (version in 3..5) {
            val validJson = """
                {
                  "manifest_version": $version,
                  "key": "example.com-abcdef12",
                  "name": "  Example App  ",
                  "start_url": "https://Example.COM/app",
                  "sandbox": "sandbox.teal",
                  "theme_color": "#0af"
                }
            """.trimIndent()
            val parsed = LiteBoxBackupCodec.parseAndNormalizeRestoreManifest(validJson).getOrThrow()
            assertEquals("example.com-abcdef12", parsed.bundle.liteApp.key)
            assertEquals("Example App", parsed.bundle.liteApp.name)
            assertEquals("https://example.com/app", parsed.bundle.liteApp.startUrl)
            assertEquals("sandbox.teal", parsed.bundle.liteApp.sandbox)
            assertEquals("#00AAFF", parsed.bundle.liteApp.themeColorHex)
        }

        val rejectedManifests = listOf(
            "",
            "{bad json",
            """{"name":"Missing Version","key":"k1","start_url":"https://example.com/"}""",
            """{"manifest_version":2,"key":"k1","name":"V2","start_url":"https://example.com/"}""",
            """{"manifest_version":6,"key":"k1","name":"V6","start_url":"https://example.com/"}""",
            """{"manifest_version":5,"key":"DEFAULT","name":"Default","start_url":"https://example.com/"}""",
            """{"manifest_version":5,"key":"default","name":"Default","start_url":"https://example.com/"}""",
            """{"manifest_version":5,"key":"../escape","name":"Bad Key","start_url":"https://example.com/"}""",
            """{"manifest_version":5,"key":".hidden","name":"Dot Key","start_url":"https://example.com/"}""",
            """{"manifest_version":5,"key":"a/b","name":"Slash Key","start_url":"https://example.com/"}""",
            """{"manifest_version":5,"key":"k1","name":"   ","start_url":"https://example.com/"}""",
            """{"manifest_version":5,"key":"k1","name":"Bad Url","start_url":"javascript:alert(1)"}""",
            """{"manifest_version":5,"key":"k1","name":"UserInfo","start_url":"https://u:p@example.com/"}""",
        )

        rejectedManifests.forEach { json ->
            assertTrue(
                "Expected manifest to be rejected: $json",
                LiteBoxBackupCodec.parseAndNormalizeRestoreManifest(json).isFailure,
            )
        }
    }

    @Test
    fun parseAndNormalizeRestoreManifest_normalizesRoleEndpointsAndTracksCounts() {
        val json = """
            {
              "manifest_version": 5,
              "key": "portal-11223344",
              "name": "Portal",
              "start_url": "https://portal.example/",
              "tags": ["News", "  ", "Bad\u0007Tag", "news", "Tech"],
              "user_scripts": [
                {"file_name": "reader.user.js"},
                {"file_name": "../evil.user.js"},
                {"file_name": "plain.js"}
              ],
              "bookmarks": [
                {"name": "Legacy HTTP", "url": "http://portal.example/docs", "selector": "ignored"},
                {"name": "Evil JS", "url": "javascript:alert(1)"}
              ],
              "search": [
                {"name": "Search HTTP", "url": "http://portal.example/search?q=%s"},
                {"name": "Bad Host", "url": "https://%s.portal.example/q"}
              ],
              "share": [
                {"name": "Share", "url": "https://portal.example/share?u=%u&t=%t&s=%s"},
                {"name": "Evil Content", "url": "content://com.litebox/%u"}
              ],
              "feeds": [
                {"name": "HTTPS Feed", "url": "https://portal.example/rss.xml"},
                {"name": "Loopback Feed", "url": "http://127.0.0.1:8080/rss.xml"},
                {"name": "Insecure External Feed", "url": "http://portal.example/rss.xml"}
              ],
              "monitors": [
                {"name": "Main", "url": "https://portal.example/news", "selector": "main > article"},
                {"name": "Insecure External Monitor", "url": "http://portal.example/news"}
              ]
            }
        """.trimIndent()

        val parsed = LiteBoxBackupCodec.parseAndNormalizeRestoreManifest(json).getOrThrow()
        assertEquals(5, parsed.rawTagCount)
        assertEquals(listOf("News", "Tech"), parsed.bundle.tagNames)
        assertEquals(listOf(UserScriptRef("reader.user.js")), parsed.bundle.userScripts)
        assertEquals(5, parsed.skippedEndpointCount)

        val endpoints = parsed.bundle.endpoints
        assertEquals(6, endpoints.size)

        val bookmark = endpoints.first { it.role == EndpointRole.BOOKMARK }
        assertEquals("http://portal.example/docs", bookmark.url)
        assertNull(bookmark.selector)

        val search = endpoints.first { it.role == EndpointRole.SEARCH }
        assertEquals("http://portal.example/search?q=%s", search.url)

        val share = endpoints.first { it.role == EndpointRole.SHARE }
        assertEquals("https://portal.example/share?u=%u&t=%t&s=%s", share.url)

        val feeds = endpoints.filter { it.role == EndpointRole.FEED }.map { it.url }
        assertEquals(
            listOf("https://portal.example/rss.xml", "http://127.0.0.1:8080/rss.xml"),
            feeds,
        )

        val monitor = endpoints.first { it.role == EndpointRole.MONITOR }
        assertEquals("https://portal.example/news", monitor.url)
        assertEquals("main > article", monitor.selector)
    }

    @Test
    fun allocateCopyBundle_generatesUniqueKeyNonRedundantCopyNameAndRebindsEndpoints() {
        val base = LiteAppRestoreBundle(
            liteApp = LiteApp(
                id = 99L,
                key = "example.com-abcd1234",
                name = "Example",
                startUrl = "https://example.com/",
                displayOrder = 4L,
            ),
            endpoints = listOf(
                Endpoint(
                    id = 11L,
                    liteAppKey = "example.com-abcd1234",
                    role = EndpointRole.BOOKMARK,
                    url = "https://example.com/a",
                    name = "A",
                ),
            ),
            tagNames = listOf("News"),
            userScripts = listOf(UserScriptRef("dark.user.js")),
        )

        val existingKeys = mutableSetOf("EXAMPLE.COM-ABCD1234", "fixed-key")
        val copy1 = LiteBoxBackupCodec.allocateCopyBundle(
            source = base,
            existingKeys = existingKeys,
            keyGenerator = { "FIXED-KEY" },
        )
        assertEquals("fixed-key-2", copy1.liteApp.key)
        assertEquals("Example (Copy)", copy1.liteApp.name)
        assertEquals(0L, copy1.liteApp.id)
        assertNull(copy1.liteApp.displayOrder)
        assertEquals(0L, copy1.endpoints.single().id)
        assertEquals("fixed-key-2", copy1.endpoints.single().liteAppKey)
        assertTrue(LiteAppValidators.isValidStorageKey(copy1.liteApp.key))

        val copy2 = LiteBoxBackupCodec.allocateCopyBundle(
            source = copy1,
            existingKeys = existingKeys,
            keyGenerator = { "fixed-key" },
        )
        assertEquals("fixed-key-3", copy2.liteApp.key)
        assertEquals("Example (Copy 2)", copy2.liteApp.name)

        val copy3 = LiteBoxBackupCodec.allocateCopyBundle(
            source = copy2,
            existingKeys = existingKeys,
            keyGenerator = { "a".repeat(128) },
        )
        assertTrue(LiteAppValidators.isValidStorageKey(copy3.liteApp.key))
        assertEquals("Example (Copy 3)", copy3.liteApp.name)
    }

    @Test
    fun rustArchiveRoundTrip_plainAndEncryptedManifest_roundTripsThroughHostRustAndCodec() = runTest {
        val iconPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3)
        val exportBundle = LiteAppExportBundle(
            liteApp = LiteApp(
                key = "example.com-deadbeef",
                name = "Example Portal",
                startUrl = "https://example.com/home",
                sandbox = Sandbox.PURPLE.suffix,
                themeColorHex = "#336699",
                settings = CoreWebViewSettings(
                    dayNightMode = DayNightMode.DAY,
                    textZoom = 120,
                    openLinks = OpenLinksMode.BROWSER,
                ),
                permissions = Permissions(
                    location = PermissionState.GRANTED,
                    files = PermissionState.DENIED,
                ),
            ),
            endpoints = listOf(
                Endpoint(
                    liteAppKey = "example.com-deadbeef",
                    role = EndpointRole.BOOKMARK,
                    url = "https://example.com/docs",
                    name = "Docs",
                    displayOrder = 0L,
                ),
                Endpoint(
                    liteAppKey = "example.com-deadbeef",
                    role = EndpointRole.SEARCH,
                    url = "https://example.com/search?q=%s",
                    name = "Search",
                ),
                Endpoint(
                    liteAppKey = "example.com-deadbeef",
                    role = EndpointRole.SHARE,
                    url = "https://example.com/share?u=%u&t=%t&s=%s",
                    name = "Share",
                ),
                Endpoint(
                    liteAppKey = "example.com-deadbeef",
                    role = EndpointRole.FEED,
                    url = "https://example.com/feed.xml",
                    name = "Feed",
                ),
                Endpoint(
                    liteAppKey = "example.com-deadbeef",
                    role = EndpointRole.MONITOR,
                    url = "https://example.com/updates",
                    name = "Updates",
                    selector = "div.changelog",
                ),
            ),
            tagNames = listOf("Work", "Docs"),
            userScripts = listOf(UserScriptRef("helper.user.js")),
        )

        val manifestJson = LiteBoxBackupCodec.encodeManifestJson(
            LiteBoxBackupCodec.buildExportManifest(exportBundle),
        )

        val plainArchive = createLiteboxArchive(manifestJson, iconPng, null)
        assertFalse(LiteBoxBackupCodec.isEncryptedLiteboxArchive(plainArchive))

        val encryptedArchive = createLiteboxArchive(manifestJson, iconPng, "correct-horse-passphrase")
        assertTrue(LiteBoxBackupCodec.isEncryptedLiteboxArchive(encryptedArchive))

        val extracted = extractLiteboxArchive(
            encryptedArchive,
            ArchiveExtractOptions(
                passphrase = "correct-horse-passphrase",
                maxEntries = 64u,
                maxUncompressedBytes = 16_777_216uL,
            ),
        )
        assertArrayEquals(iconPng, extracted.iconPngBytes)

        val restored = LiteBoxBackupCodec.parseAndNormalizeRestoreManifest(extracted.manifestJson).getOrThrow()
        assertEquals(0, restored.skippedEndpointCount)
        assertEquals(exportBundle.liteApp.key, restored.bundle.liteApp.key)
        assertEquals(exportBundle.liteApp.name, restored.bundle.liteApp.name)
        assertEquals(exportBundle.liteApp.startUrl, restored.bundle.liteApp.startUrl)
        assertEquals(Sandbox.PURPLE.suffix, restored.bundle.liteApp.sandbox)
        assertEquals("#336699", restored.bundle.liteApp.themeColorHex)
        assertEquals(exportBundle.liteApp.settings, restored.bundle.liteApp.settings)
        assertEquals(exportBundle.liteApp.permissions, restored.bundle.liteApp.permissions)
        assertEquals(exportBundle.tagNames, restored.bundle.tagNames)
        assertEquals(exportBundle.userScripts, restored.bundle.userScripts)
        assertEquals(5, restored.bundle.endpoints.size)

        // Also exercise real host generateLiteAppKey via allocateCopyBundle
        val copied = LiteBoxBackupCodec.allocateCopyBundle(
            source = restored.bundle,
            existingKeys = mutableSetOf(restored.bundle.liteApp.key),
            keyGenerator = ::generateLiteAppKey,
        )
        assertTrue(copied.liteApp.key.startsWith("example.com-"))
        assertNotEquals(restored.bundle.liteApp.key, copied.liteApp.key)
        assertEquals("Example Portal (Copy)", copied.liteApp.name)
    }
}
