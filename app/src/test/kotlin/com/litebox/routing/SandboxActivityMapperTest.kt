package com.litebox.routing

import com.litebox.AdminActivity
import com.litebox.BrowserActivity
import com.litebox.BrowserActivityAmber
import com.litebox.BrowserActivityAquamarine
import com.litebox.BrowserActivityBlue
import com.litebox.BrowserActivityBrick
import com.litebox.BrowserActivityBrown
import com.litebox.BrowserActivityCrimson
import com.litebox.BrowserActivityCyan
import com.litebox.BrowserActivityGreen
import com.litebox.BrowserActivityIndigo
import com.litebox.BrowserActivityLavender
import com.litebox.BrowserActivityLime
import com.litebox.BrowserActivityOlive
import com.litebox.BrowserActivityOrange
import com.litebox.BrowserActivityPink
import com.litebox.BrowserActivityPurple
import com.litebox.BrowserActivityRed
import com.litebox.BrowserActivityTangerine
import com.litebox.BrowserActivityTeal
import com.litebox.BrowserActivityViolet
import com.litebox.BrowserActivityYellow
import com.litebox.IncognitoActivity
import com.litebox.ShareActivity
import com.litebox.WebActivity
import com.litebox.WidgetConfigActivity
import com.litebox.core.model.Sandbox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SandboxActivityMapperTest {
    @Test
    fun activityClassFor_all22Sandboxes_mapsBijectivelyToDistinctActivities() {
        assertEquals(22, Sandbox.entries.size)

        val expectedMapping: Map<Sandbox, Class<out BrowserActivity>> = mapOf(
            Sandbox.DEFAULT to BrowserActivity::class.java,
            Sandbox.INCOGNITO to IncognitoActivity::class.java,
            Sandbox.RED to BrowserActivityRed::class.java,
            Sandbox.GREEN to BrowserActivityGreen::class.java,
            Sandbox.BLUE to BrowserActivityBlue::class.java,
            Sandbox.PURPLE to BrowserActivityPurple::class.java,
            Sandbox.YELLOW to BrowserActivityYellow::class.java,
            Sandbox.PINK to BrowserActivityPink::class.java,
            Sandbox.ORANGE to BrowserActivityOrange::class.java,
            Sandbox.BROWN to BrowserActivityBrown::class.java,
            Sandbox.LIME to BrowserActivityLime::class.java,
            Sandbox.CYAN to BrowserActivityCyan::class.java,
            Sandbox.CRIMSON to BrowserActivityCrimson::class.java,
            Sandbox.VIOLET to BrowserActivityViolet::class.java,
            Sandbox.LAVENDER to BrowserActivityLavender::class.java,
            Sandbox.OLIVE to BrowserActivityOlive::class.java,
            Sandbox.INDIGO to BrowserActivityIndigo::class.java,
            Sandbox.TEAL to BrowserActivityTeal::class.java,
            Sandbox.AQUAMARINE to BrowserActivityAquamarine::class.java,
            Sandbox.BRICK to BrowserActivityBrick::class.java,
            Sandbox.AMBER to BrowserActivityAmber::class.java,
            Sandbox.TANGERINE to BrowserActivityTangerine::class.java,
        )

        val mappedClasses = Sandbox.entries.map { sandbox ->
            val mapped = SandboxActivityMapper.activityClassFor(sandbox)
            assertEquals(expectedMapping[sandbox], mapped)
            assertEquals(sandbox, SandboxActivityMapper.sandboxForActivityClassName(mapped.name))
            mapped
        }

        assertEquals(22, mappedClasses.toSet().size)
        assertNull(SandboxActivityMapper.sandboxForActivityClassName(null))
        assertNull(SandboxActivityMapper.sandboxForActivityClassName(AdminActivity::class.java.name))
        assertNull(SandboxActivityMapper.sandboxForActivityClassName("com.litebox.UnknownActivity"))
    }

    @Test
    fun isBrowserTaskComponent_ignoredAndBrowserClasses_classifiesAccurately() {
        val expectedIgnored = setOf(
            AdminActivity::class.java.name,
            WidgetConfigActivity::class.java.name,
            ShareActivity::class.java.name,
            WebActivity::class.java.name,
        )
        assertEquals(expectedIgnored, SandboxActivityMapper.IGNORED_NON_BROWSER_ACTIVITIES)

        for (ignoredClass in expectedIgnored) {
            assertFalse(
                "Ignored activity must not be classified as browser task: $ignoredClass",
                SandboxActivityMapper.isBrowserTaskComponent(ignoredClass),
            )
        }
        assertFalse(SandboxActivityMapper.isBrowserTaskComponent(null))
        assertFalse(SandboxActivityMapper.isBrowserTaskComponent(""))
        assertFalse(SandboxActivityMapper.isBrowserTaskComponent("com.example.ThirdPartyActivity"))

        for (sandbox in Sandbox.entries) {
            val className = SandboxActivityMapper.activityClassFor(sandbox).name
            assertTrue(
                "Sandbox $sandbox activity must be classified as browser task: $className",
                SandboxActivityMapper.isBrowserTaskComponent(className),
            )
        }
    }

    @Test
    fun buildActiveTasksSnapshot_countsPerSandboxAndIgnoresNonBrowserActivities() {
        val componentClassNames = listOf(
            BrowserActivity::class.java.name,
            BrowserActivity::class.java.name,
            IncognitoActivity::class.java.name,
            BrowserActivityRed::class.java.name,
            BrowserActivityBlue::class.java.name,
            BrowserActivityBlue::class.java.name,
            BrowserActivityBlue::class.java.name,
            AdminActivity::class.java.name,
            WebActivity::class.java.name,
            ShareActivity::class.java.name,
            WidgetConfigActivity::class.java.name,
            "com.example.ThirdPartyActivity",
            null,
            "",
        )

        val snapshot = SandboxActivityMapper.buildActiveTasksSnapshot(componentClassNames)

        assertEquals(
            mapOf(
                Sandbox.DEFAULT to 2,
                Sandbox.INCOGNITO to 1,
                Sandbox.RED to 1,
                Sandbox.BLUE to 3,
            ),
            snapshot,
        )
        assertEquals(7, snapshot.values.sum())
    }
}
