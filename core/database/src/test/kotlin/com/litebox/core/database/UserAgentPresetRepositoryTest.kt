package com.litebox.core.database

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.litebox.core.database.litebox.LiteBoxDatabase
import com.litebox.core.model.BundledUserAgentItem
import com.litebox.core.model.UserAgentSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class UserAgentPresetRepositoryTest {
    private val testDispatcher = StandardTestDispatcher()
    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: LiteBoxDatabase
    private lateinit var repository: UserAgentPresetRepository

    @Before
    fun setUp() {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LiteBoxDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        database = DatabaseFactory.createLiteBoxDatabase(driver)
        repository = UserAgentPresetRepository(database, testDispatcher)
    }

    @After
    fun tearDown() {
        driver.close()
    }

    @Test
    fun selectAll_mixedUserAndBundled_sortsUserBeforeBundled() = runTest(testDispatcher) {
        repository.syncBundledPresets(
            listOf(
                BundledUserAgentItem(title = "Bundled Chrome", userAgent = "Mozilla/5.0 Chrome/131"),
                BundledUserAgentItem(title = "Bundled Firefox", userAgent = "Mozilla/5.0 Firefox/133"),
            )
        )
        repository.addUserPreset(title = "My Custom UA", userAgent = "CustomAgent/1.0")

        val all = repository.observeAllPresets().first()
        assertEquals(3, all.size)
        assertEquals(UserAgentSource.USER, all[0].source)
        assertEquals("My Custom UA", all[0].title)
        assertEquals(UserAgentSource.BUNDLED, all[1].source)
        assertEquals(UserAgentSource.BUNDLED, all[2].source)
        assertEquals(2, repository.getBundledPresetCount())

        repository.updatePreset(all[0].id, title = "My Updated UA", userAgent = "CustomAgent/2.0")
        val afterUpdate = repository.getAllPresets()
        assertEquals("My Updated UA", afterUpdate[0].title)
        assertEquals("CustomAgent/2.0", afterUpdate[0].userAgent)

        repository.deletePreset(all[0].id)
        assertEquals(2, repository.getAllPresets().size)
    }

    @Test
    fun syncBundledPresets_replacesStaleBundled_preservesAllUserPresets() = runTest(testDispatcher) {
        repository.syncBundledPresets(
            listOf(
                BundledUserAgentItem(title = "Keep v1", userAgent = "KeepUA/1.0"),
                BundledUserAgentItem(title = "Old Bundled", userAgent = "StaleUA/1.0"),
            )
        )
        repository.addUserPreset(title = "User Only", userAgent = "UserOnly/1.0")
        repository.addUserPreset(title = "User Shared", userAgent = "SharedUA/1.0")

        repository.syncBundledPresets(
            listOf(
                BundledUserAgentItem(title = "Keep v2", userAgent = "KeepUA/1.0"),
                BundledUserAgentItem(title = "New Bundled", userAgent = "FreshUA/1.0"),
                BundledUserAgentItem(title = "Bundled Shared", userAgent = "SharedUA/1.0"),
            )
        )

        val all = repository.getAllPresets()
        assertEquals(4, all.size)
        assertEquals(2, repository.getBundledPresetCount())

        val userRows = all.filter { it.source == UserAgentSource.USER }
        assertEquals(listOf("User Only", "User Shared"), userRows.map { it.title })

        val bundledRows = all.filter { it.source == UserAgentSource.BUNDLED }
        assertEquals(listOf("Keep v2", "New Bundled"), bundledRows.map { it.title })
    }

    @Test
    fun addUserPreset_blankOrUntrimmedInput_trimsValidAndRejectsBlank() = runTest(testDispatcher) {
        repository.addUserPreset(title = "  Trimmed Title  ", userAgent = "  TrimmedAgent/1.0  ")
        val stored = repository.getAllPresets().single()
        assertEquals("Trimmed Title", stored.title)
        assertEquals("TrimmedAgent/1.0", stored.userAgent)

        assertFailsWithIllegalArgument { repository.addUserPreset(title = "   ", userAgent = "ValidAgent/1.0") }
        assertFailsWithIllegalArgument { repository.addUserPreset(title = "Valid Title", userAgent = "\t\n ") }
    }

    @Test
    fun updatePreset_collidingUserAgentOrBlankInput_guardsCollisionAndRejectsBlank() = runTest(testDispatcher) {
        repository.addUserPreset(title = "First", userAgent = "FirstAgent/1.0")
        repository.addUserPreset(title = "Second", userAgent = "SecondAgent/1.0")
        val first = repository.getAllPresets().single { it.title == "First" }
        val second = repository.getAllPresets().single { it.title == "Second" }

        // Updating own title while preserving own userAgent succeeds.
        repository.updatePreset(first.id, title = "  First Renamed  ", userAgent = "  FirstAgent/1.0  ")
        assertEquals("First Renamed", repository.getAllPresets().single { it.id == first.id }.title)

        // Colliding userAgent with another row does not throw SQLiteConstraintException and leaves row unchanged.
        repository.updatePreset(first.id, title = "Attempt Collision", userAgent = second.userAgent)
        val firstAfterCollision = repository.getAllPresets().single { it.id == first.id }
        assertEquals("First Renamed", firstAfterCollision.title)
        assertEquals("FirstAgent/1.0", firstAfterCollision.userAgent)

        // Blank title/userAgent throws IllegalArgumentException.
        assertFailsWithIllegalArgument {
            repository.updatePreset(first.id, title = "   ", userAgent = "UniqueAgent/2.0")
        }
        assertFailsWithIllegalArgument {
            repository.updatePreset(first.id, title = "Valid", userAgent = "   ")
        }
    }

    private suspend fun assertFailsWithIllegalArgument(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // Expected validation failure
        }
    }
}
