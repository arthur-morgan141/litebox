package com.litebox.core.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteAppValidatorsTest {
    @Test
    fun isValidStorageKey_safeAndUnsafeKeys_enforcesRules() {
        assertTrue(LiteAppValidators.isValidStorageKey("example.com-a1b2c3d4"))
        assertTrue(LiteAppValidators.isValidStorageKey("my_app-1"))

        assertFalse(LiteAppValidators.isValidStorageKey(""))
        assertFalse(LiteAppValidators.isValidStorageKey("   "))
        assertFalse(LiteAppValidators.isValidStorageKey("DEFAULT"))
        assertFalse(LiteAppValidators.isValidStorageKey("default"))
        assertFalse(LiteAppValidators.isValidStorageKey("../evil"))
        assertFalse(LiteAppValidators.isValidStorageKey("a/b"))
        assertFalse(LiteAppValidators.isValidStorageKey("a\\b"))
        assertFalse(LiteAppValidators.isValidStorageKey(".hidden"))
        assertFalse(LiteAppValidators.isValidStorageKey("bad\u0000key"))
        assertFalse(LiteAppValidators.isValidStorageKey("a".repeat(129)))
        assertTrue(LiteAppValidators.isValidStorageKey("a".repeat(128)))
    }

    @Test
    fun isNavigableStartUrl_httpHttpsAndUnsafeSchemes_enforcesRules() {
        assertTrue(LiteAppValidators.isNavigableStartUrl("https://example.com/path"))
        assertTrue(LiteAppValidators.isNavigableStartUrl("http://localhost:8080/app"))

        assertFalse(LiteAppValidators.isNavigableStartUrl(""))
        assertFalse(LiteAppValidators.isNavigableStartUrl("   "))
        assertFalse(LiteAppValidators.isNavigableStartUrl(" https://example.com/path"))
        assertFalse(LiteAppValidators.isNavigableStartUrl("https://example.com/path "))
        assertFalse(LiteAppValidators.isNavigableStartUrl("https://user:pass@example.com/"))
        assertFalse(LiteAppValidators.isNavigableStartUrl("javascript:alert(1)"))
        assertFalse(LiteAppValidators.isNavigableStartUrl("file:///etc/passwd"))
        assertFalse(LiteAppValidators.isNavigableStartUrl("content://com.litebox/x"))
        assertFalse(LiteAppValidators.isNavigableStartUrl("intent://scan"))
        assertFalse(LiteAppValidators.isNavigableStartUrl("data:text/html,hi"))
        assertFalse(LiteAppValidators.isNavigableStartUrl("https://"))
        assertFalse(LiteAppValidators.isNavigableStartUrl("ftp://example.com"))
    }
}
