package com.litebox.workers

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.litebox.core.database.DatabaseFactory
import com.litebox.core.database.prefs.PrefsDatabase
import com.litebox.core.prefs.PrefsRepository
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AppUpgradeCoordinatorTest {
    private val testDispatcher = StandardTestDispatcher()
    private lateinit var prefsDriver: JdbcSqliteDriver
    private lateinit var prefsRepository: PrefsRepository

    @Before
    fun setUp() {
        prefsDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        PrefsDatabase.Schema.create(prefsDriver)
        prefsDriver.execute(null, "PRAGMA foreign_keys = ON", 0)
        val prefsDb = DatabaseFactory.createPrefsDatabase(prefsDriver)
        prefsRepository = PrefsRepository(prefsDb, ioDispatcher = testDispatcher)
    }

    @After
    fun tearDown() {
        prefsDriver.close()
    }

    @Test
    fun handleAppUpgrade_firstInstallSameVersionAndUpgrade_tracksInstalledVersion() = runTest(testDispatcher) {
        val loggedMessages = mutableListOf<String>()
        val coordinator = AppUpgradeCoordinator(
            prefsRepository = prefsRepository,
            debugLogger = { loggedMessages += it },
        )

        // First install (0 -> 1)
        val firstInstall = coordinator.handleAppUpgrade(1L)
        assertEquals(UpgradeResult(previousVersion = 0L, currentVersion = 1L, upgraded = true), firstInstall)
        assertEquals(1L, prefsRepository.getInstalledVersion())
        assertEquals(listOf("lastVersion: 0; thisVersion: 1"), loggedMessages)

        // Same version (1 -> 1) is a no-op
        val sameVersion = coordinator.handleAppUpgrade(1L)
        assertEquals(UpgradeResult(previousVersion = 1L, currentVersion = 1L, upgraded = false), sameVersion)
        assertFalse(sameVersion.upgraded)
        assertEquals(1L, prefsRepository.getInstalledVersion())
        assertEquals(1, loggedMessages.size)

        // Upgrade (1 -> 2)
        val versionBump = coordinator.handleAppUpgrade(2L)
        assertEquals(UpgradeResult(previousVersion = 1L, currentVersion = 2L, upgraded = true), versionBump)
        assertTrue(versionBump.upgraded)
        assertEquals(2L, prefsRepository.getInstalledVersion())
        assertEquals(listOf("lastVersion: 0; thisVersion: 1", "lastVersion: 1; thisVersion: 2"), loggedMessages)
    }
}
