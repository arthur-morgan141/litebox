package com.litebox.core.rustbridge

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessGuardTest {
    @After
    fun tearDown() {
        ProcessGuard.resetForTests()
    }

    @Test
    fun isPhoenixProcess_suffixMatching_onlyAcceptsExactPhoenixSuffix() {
        assertTrue(ProcessGuard.isPhoenixProcess("com.litebox:phoenix"))
        assertTrue(ProcessGuard.isPhoenixProcess("com.litebox.debug:phoenix"))

        assertFalse(ProcessGuard.isPhoenixProcess("com.litebox"))
        assertFalse(ProcessGuard.isPhoenixProcess("com.litebox:incognito"))
        assertFalse(ProcessGuard.isPhoenixProcess("com.litebox:sandbox.red"))
        assertFalse(ProcessGuard.isPhoenixProcess("com.litebox:phoenix2"))
        assertFalse(ProcessGuard.isPhoenixProcess("phoenix"))
        assertFalse(ProcessGuard.isPhoenixProcess("com.litebox.phoenix"))
        assertFalse(ProcessGuard.isPhoenixProcess(""))
    }

    @Test
    fun requireNonPhoenix_phoenixAndBrowserProcesses_enforcesIsolation() {
        ProcessGuard.setProcessNameProviderForTests { "com.litebox:phoenix" }
        assertTrue(ProcessGuard.isCurrentProcessPhoenix())

        val error = assertThrows(IllegalStateException::class.java) {
            ProcessGuard.requireNonPhoenix("ExtractArticle")
        }
        val message = error.message.orEmpty()
        assertTrue("Expected operation name in message, got: $message", message.contains("ExtractArticle"))
        assertTrue("Expected :phoenix in message, got: $message", message.contains(":phoenix"))

        ProcessGuard.setProcessNameProviderForTests { "com.litebox:sandbox.blue" }
        assertFalse(ProcessGuard.isCurrentProcessPhoenix())
        ProcessGuard.requireNonPhoenix("ExtractArticle")

        ProcessGuard.resetForTests()
    }
}
