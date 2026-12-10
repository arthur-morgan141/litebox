package com.litebox.core.database

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class DatabaseFactoryTest {
    @Test
    fun configureDatabaseConnection_callsFkBusyTimeoutBeforeWalWithoutExecSql() {
        var foreignKeysEnabled: Boolean? = null
        var walEnabledCalled = false
        val queriedSql = mutableListOf<String>()
        val execSqlStatements = mutableListOf<String>()
        val callOrder = mutableListOf<String>()
        var cursorMoveToFirstCalled = false
        var cursorClosed = false

        val cursorProxy = Proxy.newProxyInstance(
            Cursor::class.java.classLoader,
            arrayOf(Cursor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "moveToFirst" -> {
                    cursorMoveToFirstCalled = true
                    true
                }
                "close" -> {
                    cursorClosed = true
                    null
                }
                "toString" -> "FakeCursor"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> error("Unexpected Cursor call: ${method.name}")
            }
        } as Cursor

        val dbProxy = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "setForeignKeyConstraintsEnabled" -> {
                    val enabled = args?.firstOrNull() as? Boolean
                    foreignKeysEnabled = enabled
                    callOrder += "fk:$enabled"
                    null
                }
                "enableWriteAheadLogging" -> {
                    walEnabledCalled = true
                    callOrder += "wal"
                    true
                }
                "query" -> {
                    val sql = args?.firstOrNull() as? String
                        ?: error("Expected String SQL query, got ${args?.firstOrNull()}")
                    queriedSql += sql
                    callOrder += "query:$sql"
                    cursorProxy
                }
                "execSQL" -> {
                    execSqlStatements += args?.firstOrNull()?.toString().orEmpty()
                    null
                }
                "toString" -> "FakeSupportSQLiteDatabase"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> error("Unexpected SupportSQLiteDatabase call: ${method.name}")
            }
        } as SupportSQLiteDatabase

        DatabaseFactory.configureDatabaseConnection(dbProxy)

        assertEquals(true, foreignKeysEnabled)
        assertTrue(walEnabledCalled)
        assertEquals(listOf("PRAGMA busy_timeout = 5000"), queriedSql)
        assertEquals(
            listOf("fk:true", "query:PRAGMA busy_timeout = 5000", "wal"),
            callOrder,
        )
        assertTrue(cursorMoveToFirstCalled)
        assertTrue(cursorClosed)
        assertTrue("execSQL must not be used for PRAGMA busy_timeout", execSqlStatements.isEmpty())
    }
}
