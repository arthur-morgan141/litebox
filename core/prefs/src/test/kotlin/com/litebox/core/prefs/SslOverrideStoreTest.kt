package com.litebox.core.prefs

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.litebox.core.database.DatabaseFactory
import com.litebox.core.database.prefs.PrefsDatabase
import com.litebox.core.model.SslOverride
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SslOverrideStoreTest {
    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: PrefsDatabase

    @Before
    fun setUp() {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        PrefsDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        database = DatabaseFactory.createPrefsDatabase(driver)
    }

    @After
    fun tearDown() {
        driver.close()
    }

    @Test
    fun grantAndCheck_matchingHostAndSpkiBeforeExpiry_returnsTrueAndRejectsMismatch() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = SslOverrideStore(database = database, ioDispatcher = dispatcher)
        val validHex64 = "a".repeat(64)
        val otherHex64 = "b".repeat(64)
        val nowMs = 1_700_000_000_000L

        store.grantOverride(
            host = "  Example.COM ",
            spkiSha256 = validHex64,
            ttlSeconds = 3_600L,
            nowMs = nowMs,
        )

        assertTrue(store.isAllowed("example.com", validHex64.uppercase(), nowMs + 1_000L))
        assertFalse(store.isAllowed("other.example.com", validHex64, nowMs + 1_000L))
        assertFalse(store.isAllowed("example.com", otherHex64, nowMs + 1_000L))
        assertFalse(store.isAllowed("example.com", validHex64, nowMs + 3_600_000L))
        assertFalse(store.isAllowed("example.com", validHex64, nowMs + 3_600_001L))
    }

    @Test
    fun grantOverride_invalidTtlHostOrSpki_throwsIllegalArgument() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = SslOverrideStore(database = database, ioDispatcher = dispatcher)
        val validHex64 = "0123456789abcdef".repeat(4)
        val nowMs = 1_700_000_000_000L

        suspend fun assertGrantRejected(host: String, spki: String, ttlSeconds: Long) {
            var threw = false
            try {
                store.grantOverride(host = host, spkiSha256 = spki, ttlSeconds = ttlSeconds, nowMs = nowMs)
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected IllegalArgumentException for host='$host', spki='$spki', ttl=$ttlSeconds", threw)
        }

        assertGrantRejected("example.com", validHex64, -1L)
        assertGrantRejected("example.com", validHex64, 0L)
        assertGrantRejected("example.com", validHex64, SslOverrideStore.MAX_TTL_SECONDS + 1L)
        assertGrantRejected("", validHex64, 60L)
        assertGrantRejected("   ", validHex64, 60L)
        assertGrantRejected("example.com", "", 60L)
        assertGrantRejected("example.com", "a".repeat(63), 60L)
        assertGrantRejected("example.com", "a".repeat(65), 60L)
        assertGrantRejected("example.com", "g".repeat(64), 60L)
    }

    @Test
    fun grantOverride_overMaxEntriesAndClearAll_boundsStorageAndClears() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = SslOverrideStore(database = database, ioDispatcher = dispatcher)
        val spki = "c".repeat(64)
        val baseNowMs = 1_700_000_000_000L

        for (index in 0 until 70) {
            store.grantOverride(
                host = "host-$index.example.com",
                spkiSha256 = spki,
                ttlSeconds = 600L + index,
                nowMs = baseNowMs,
            )
        }

        val rawJson = database.prefQueries.getByKey(PrefsKeys.SSL_OVERRIDES_V1).executeAsOneOrNull()?.value_
        val stored = Json.decodeFromString(ListSerializer(SslOverride.serializer()), requireNotNull(rawJson))
        assertEquals(SslOverrideStore.MAX_STORED_OVERRIDES, stored.size)

        // Earliest 6 entries were evicted; latest 64 remain active.
        for (index in 0 until 6) {
            assertFalse(store.isAllowed("host-$index.example.com", spki, baseNowMs + 1_000L))
        }
        for (index in 6 until 70) {
            assertTrue(store.isAllowed("host-$index.example.com", spki, baseNowMs + 1_000L))
        }

        store.revokeForHost("HOST-69.example.com")
        assertFalse(store.isAllowed("host-69.example.com", spki, baseNowMs + 1_000L))
        assertTrue(store.isAllowed("host-68.example.com", spki, baseNowMs + 1_000L))

        store.clearAll()
        assertNull(database.prefQueries.getByKey(PrefsKeys.SSL_OVERRIDES_V1).executeAsOneOrNull())
        assertFalse(store.isAllowed("host-68.example.com", spki, baseNowMs + 1_000L))
    }
}
