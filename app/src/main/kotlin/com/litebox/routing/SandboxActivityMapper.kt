package com.litebox.routing

import android.app.ActivityManager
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

/** Maps each of the 22 [Sandbox] isolation profiles to its dedicated manifest Activity and manages browser AppTasks. */
object SandboxActivityMapper {
    /** Non-browser Activity class names ignored when inspecting or closing `ActivityManager.appTasks`. */
    val IGNORED_NON_BROWSER_ACTIVITIES: Set<String> = setOf(
        AdminActivity::class.java.name,
        WidgetConfigActivity::class.java.name,
        ShareActivity::class.java.name,
        WebActivity::class.java.name,
    )

    private val CLASS_NAME_TO_SANDBOX: Map<String, Sandbox> =
        Sandbox.entries.associateBy { activityClassFor(it).name }

    /** Returns the process-isolated [BrowserActivity] subclass assigned to [sandbox]. */
    fun activityClassFor(sandbox: Sandbox): Class<out BrowserActivity> = when (sandbox) {
        Sandbox.DEFAULT -> BrowserActivity::class.java
        Sandbox.INCOGNITO -> IncognitoActivity::class.java
        Sandbox.RED -> BrowserActivityRed::class.java
        Sandbox.GREEN -> BrowserActivityGreen::class.java
        Sandbox.BLUE -> BrowserActivityBlue::class.java
        Sandbox.PURPLE -> BrowserActivityPurple::class.java
        Sandbox.YELLOW -> BrowserActivityYellow::class.java
        Sandbox.PINK -> BrowserActivityPink::class.java
        Sandbox.ORANGE -> BrowserActivityOrange::class.java
        Sandbox.BROWN -> BrowserActivityBrown::class.java
        Sandbox.LIME -> BrowserActivityLime::class.java
        Sandbox.CYAN -> BrowserActivityCyan::class.java
        Sandbox.CRIMSON -> BrowserActivityCrimson::class.java
        Sandbox.VIOLET -> BrowserActivityViolet::class.java
        Sandbox.LAVENDER -> BrowserActivityLavender::class.java
        Sandbox.OLIVE -> BrowserActivityOlive::class.java
        Sandbox.INDIGO -> BrowserActivityIndigo::class.java
        Sandbox.TEAL -> BrowserActivityTeal::class.java
        Sandbox.AQUAMARINE -> BrowserActivityAquamarine::class.java
        Sandbox.BRICK -> BrowserActivityBrick::class.java
        Sandbox.AMBER -> BrowserActivityAmber::class.java
        Sandbox.TANGERINE -> BrowserActivityTangerine::class.java
    }

    /** Resolves a task's Activity [className] back to its [Sandbox], or `null` for non-browser activities. */
    fun sandboxForActivityClassName(className: String?): Sandbox? =
        className?.let { CLASS_NAME_TO_SANDBOX[it] }

    /** Returns `true` only when [className] identifies one of the 22 browser/sandbox/incognito Activities. */
    fun isBrowserTaskComponent(className: String?): Boolean =
        className != null &&
            className !in IGNORED_NON_BROWSER_ACTIVITIES &&
            className in CLASS_NAME_TO_SANDBOX

    /** Groups active browser, sandbox, and incognito task counts by [Sandbox], ignoring non-browser Activities. */
    fun buildActiveTasksSnapshot(componentClassNames: List<String?>): Map<Sandbox, Int> {
        if (componentClassNames.isEmpty()) return emptyMap()
        val counts = LinkedHashMap<Sandbox, Int>()
        for (className in componentClassNames) {
            if (!isBrowserTaskComponent(className)) continue
            val sandbox = sandboxForActivityClassName(className) ?: continue
            counts[sandbox] = (counts[sandbox] ?: 0) + 1
        }
        return counts
    }

    /** Returns counts of currently active browser tasks per [Sandbox] via [activityManager]. */
    fun snapshotActiveTasks(activityManager: ActivityManager): Map<Sandbox, Int> =
        buildActiveTasksSnapshot(readAppTasksSafely(activityManager).map(::extractTaskComponentClassName))

    /** Counts currently active browser, sandbox, and incognito tasks via [activityManager]. */
    fun countActiveBrowserTasks(activityManager: ActivityManager): Int {
        val tasks = readAppTasksSafely(activityManager)
        var count = 0
        for (task in tasks) {
            if (isBrowserTaskComponent(extractTaskComponentClassName(task))) {
                count++
            }
        }
        return count
    }

    /** Finishes and removes all active browser, sandbox, and incognito tasks via [activityManager], returning the closed count. */
    fun closeActiveBrowserTasks(activityManager: ActivityManager): Int =
        closeMatchingBrowserTasks(activityManager) { true }

    /** Finishes and removes active browser tasks belonging to [sandbox] via [activityManager], returning the closed count. */
    fun closeSandboxTasks(activityManager: ActivityManager, sandbox: Sandbox): Int =
        closeMatchingBrowserTasks(activityManager) { it == sandbox }

    private fun closeMatchingBrowserTasks(
        activityManager: ActivityManager,
        predicate: (Sandbox) -> Boolean,
    ): Int {
        val tasks = readAppTasksSafely(activityManager)
        var closedCount = 0
        for (task in tasks) {
            try {
                val className = extractTaskComponentClassName(task)
                if (!isBrowserTaskComponent(className)) continue
                val taskSandbox = sandboxForActivityClassName(className) ?: continue
                if (predicate(taskSandbox)) {
                    task.finishAndRemoveTask()
                    closedCount++
                }
            } catch (_: SecurityException) {
                // Restricted or concurrently removed task; continue closing remaining tasks.
            } catch (_: RuntimeException) {
                // Dead binder or transient RecentTaskInfo read error.
            }
        }
        return closedCount
    }

    private fun readAppTasksSafely(activityManager: ActivityManager): List<ActivityManager.AppTask> =
        try {
            activityManager.appTasks.orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        } catch (_: RuntimeException) {
            emptyList()
        }

    private fun extractTaskComponentClassName(task: ActivityManager.AppTask): String? =
        try {
            task.taskInfo?.let { info ->
                info.baseIntent?.component?.className ?: info.baseActivity?.className
            }
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
}
