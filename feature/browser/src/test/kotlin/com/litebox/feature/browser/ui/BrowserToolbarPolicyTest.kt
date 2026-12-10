package com.litebox.feature.browser.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserToolbarPolicyTest {
    @Test
    fun isCompactToolbarWidth_collapsesBelow410DpAndExpandsAt410DpOrWider() {
        assertTrue(isCompactToolbarWidth(320.dp))
        assertTrue(isCompactToolbarWidth(360.dp))
        assertTrue(isCompactToolbarWidth(409.dp))
        assertFalse(isCompactToolbarWidth(410.dp))
        assertFalse(isCompactToolbarWidth(480.dp))
    }
}
