package com.litebox.di

import app.cash.sqldelight.Query
import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.litebox.core.database.BlockListRepository
import com.litebox.core.database.DatabaseFactory
import com.litebox.core.database.blocker.ContentBlockerDatabase
import com.litebox.workers.BlockerEngineBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import uniffi.litebox_core.ContentBlockerEngine
import uniffi.litebox_core.ParsedHostsResult
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ContentBlockerHydratorTest {
    private lateinit var rawDriver: JdbcSqliteDriver
    private lateinit var countingDriver: CountingBlockListSqlDriver
    private lateinit var blockListRepository: BlockListRepository
    private lateinit var engine: ContentBlockerEngine
    private lateinit var hydratorScope: CoroutineScope
    private lateinit var blockerBridge: BlockerEngineBridge

    @Before
    fun setUp() {
        rawDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        ContentBlockerDatabase.Schema.create(rawDriver)
        rawDriver.execute(null, "PRAGMA foreign_keys = ON", 0)
        countingDriver = CountingBlockListSqlDriver(rawDriver)
        val db = DatabaseFactory.createContentBlockerDatabase(countingDriver)
        blockListRepository = BlockListRepository(db, Dispatchers.IO)

        val pslBytes = File(requireNotNull(System.getProperty("litebox.pslAssetPath"))).readBytes()
        engine = ContentBlockerEngine(pslBytes)
        hydratorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        blockerBridge = object : BlockerEngineBridge {
            override suspend fun parseHostsText(rawHostsText: String): ParsedHostsResult =
                engine.parseHostsText(rawHostsText)

            override suspend fun replaceBlockedHosts(mergedHostsNewlineSeparated: String) {
                engine.replaceHosts(mergedHostsNewlineSeparated)
            }
        }
    }

    @After
    fun tearDown() {
        hydratorScope.cancel()
        engine.close()
        rawDriver.close()
    }

    @Test
    fun ensureHydrated_multiChunkHosts_loadsEngineOnceAndReloadPicksUpUpdates() = runBlocking {
        val largeHosts = buildLargeHostList(targetMinChars = 2_500_000, sentinelHost = "multi-chunk-tail.example")
        assertTrue(largeHosts.length > 2_500_000)

        val list1 = blockListRepository.addUserBlockList("Large List", "https://lists.example/large.txt")!!
        blockListRepository.updateHosts(
            id = list1.id,
            hostCount = 100_000L,
            hostsNewlineJoined = largeHosts,
            updatedAtMs = 1_700_000_000_000L,
        )

        val hydrator = ContentBlockerHydrator(
            blockListRepository = blockListRepository,
            blockerBridge = blockerBridge,
            scope = hydratorScope,
            ioDispatcher = Dispatchers.IO,
        )

        val firstResult = hydrator.ensureHydrated()
        assertTrue(firstResult.isSuccess)
        assertEquals(1, countingDriver.enabledIdReadCount.get())
        assertTrue(engine.isHostBlocked("multi-chunk-tail.example", true))

        val secondResult = hydrator.ensureHydrated()
        assertTrue(secondResult.isSuccess)
        assertEquals(1, countingDriver.enabledIdReadCount.get())

        val list2 = blockListRepository.addUserBlockList("Second List", "https://lists.example/second.txt")!!
        blockListRepository.updateHosts(
            id = list2.id,
            hostCount = 1L,
            hostsNewlineJoined = "newly-added-tracker.example",
            updatedAtMs = 1_700_000_001_000L,
        )

        val reloadResult = hydrator.reloadFromDatabase()
        assertTrue(reloadResult.isSuccess)
        assertEquals(2, countingDriver.enabledIdReadCount.get())
        assertTrue(engine.isHostBlocked("multi-chunk-tail.example", true))
        assertTrue(engine.isHostBlocked("newly-added-tracker.example", true))
    }

    @Test
    fun ensureHydrated_failureLeavesHydratedFalseForRetryAndCompletesWaiters() = runBlocking {
        val list = blockListRepository.addUserBlockList("Retry List", "https://lists.example/retry.txt")!!
        blockListRepository.updateHosts(
            id = list.id,
            hostCount = 1L,
            hostsNewlineJoined = "recovered-tracker.example",
            updatedAtMs = 1_700_000_000_000L,
        )

        val hydrator = ContentBlockerHydrator(
            blockListRepository = blockListRepository,
            blockerBridge = blockerBridge,
            scope = hydratorScope,
            ioDispatcher = Dispatchers.IO,
        )

        try {
            hydrator.awaitHydratedBlocking(timeoutMs = 100L, isMainThread = { true })
            fail("Expected IllegalStateException when called on Main thread")
        } catch (_: IllegalStateException) {
            // Expected fail-fast guard.
        }

        val queryEntered = CompletableDeferred<Unit>()
        val releaseFailure = CompletableDeferred<Unit>()
        countingDriver.onEnabledIdRead = {
            queryEntered.complete(Unit)
            runBlocking { releaseFailure.await() }
            throw IOException("Simulated SQLITE_BUSY failure")
        }

        val failingAttempt = hydratorScope.async { hydrator.ensureHydrated() }
        queryEntered.await()

        val waiterUnblocked = AtomicBoolean(false)
        val blockingWaiter = hydratorScope.async {
            hydrator.awaitHydratedBlocking(timeoutMs = 5_000L, isMainThread = { false })
            waiterUnblocked.set(true)
        }

        releaseFailure.complete(Unit)
        val failedResult = failingAttempt.await()
        assertTrue(failedResult.isFailure)
        blockingWaiter.await()
        assertTrue(waiterUnblocked.get())
        assertFalse(engine.isHostBlocked("recovered-tracker.example", true))

        countingDriver.onEnabledIdRead = null
        val retryResult = hydrator.ensureHydrated()
        assertTrue(retryResult.isSuccess)
        assertTrue(engine.isHostBlocked("recovered-tracker.example", true))

        val preHydratedDriverReads = countingDriver.enabledIdReadCount.get()
        val preHydrated = ContentBlockerHydrator(
            blockListRepository = blockListRepository,
            blockerBridge = blockerBridge,
            scope = hydratorScope,
            ioDispatcher = Dispatchers.IO,
        )
        preHydrated.markHydratedWithHosts("manual-sync-host.example")
        assertTrue(preHydrated.ensureHydrated().isSuccess)
        assertEquals(preHydratedDriverReads, countingDriver.enabledIdReadCount.get())
        assertTrue(engine.isHostBlocked("manual-sync-host.example", true))
    }

    private fun buildLargeHostList(targetMinChars: Int, sentinelHost: String): String {
        val sb = StringBuilder(targetMinChars + 256)
        var i = 0
        while (sb.length < targetMinChars) {
            sb.append("ads-node-").append(i).append(".example\n")
            i++
        }
        sb.append(sentinelHost)
        return sb.toString()
    }

    private class CountingBlockListSqlDriver(
        private val delegate: SqlDriver,
    ) : SqlDriver {
        val enabledIdReadCount = AtomicInteger(0)

        @Volatile
        var onEnabledIdRead: (() -> Unit)? = null

        override fun <R> executeQuery(
            identifier: Int?,
            sql: String,
            mapper: (SqlCursor) -> QueryResult<R>,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<R> {
            if (sql.contains("WHERE enabled = 1") && !sql.contains("sourceUrl")) {
                enabledIdReadCount.incrementAndGet()
                onEnabledIdRead?.invoke()
            }
            return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
        }

        override fun execute(
            identifier: Int?,
            sql: String,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<Long> = delegate.execute(identifier, sql, parameters, binders)

        override fun newTransaction(): QueryResult<Transacter.Transaction> = delegate.newTransaction()

        override fun currentTransaction(): Transacter.Transaction? = delegate.currentTransaction()

        override fun addListener(vararg queryKeys: String, listener: Query.Listener) =
            delegate.addListener(*queryKeys, listener = listener)

        override fun removeListener(vararg queryKeys: String, listener: Query.Listener) =
            delegate.removeListener(*queryKeys, listener = listener)

        override fun notifyListeners(vararg queryKeys: String) = delegate.notifyListeners(*queryKeys)

        override fun close() = delegate.close()
    }
}
