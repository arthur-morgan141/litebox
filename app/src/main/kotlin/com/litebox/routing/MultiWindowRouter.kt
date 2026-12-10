package com.litebox.routing

import android.app.Activity
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.os.Parcelable
import com.litebox.AdminActivity
import com.litebox.BrowserActivity
import com.litebox.ShareActivity
import com.litebox.WebActivity
import com.litebox.core.database.FeedRepository
import com.litebox.core.database.LiteAppRepository
import com.litebox.core.model.BrowserDestination
import com.litebox.core.model.DEFAULT_LITE_APP_KEY
import com.litebox.core.model.LaunchIntentExtras
import com.litebox.core.model.LiteApp
import com.litebox.core.model.LiteAppHostMatcher
import com.litebox.core.model.LiteAppLaunchRequest
import com.litebox.core.model.LiteAppValidators
import com.litebox.core.model.PendingUrlAction
import com.litebox.core.model.Sandbox
import com.litebox.core.prefs.PrefsRepository
import com.litebox.core.rustbridge.RustCoreBridge
import com.litebox.core.webview.ExternalIntentSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.litebox_core.CleanedUrlResult
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/** Lightweight snapshot of an Android `ActivityManager.AppTask` used for JVM-testable task reuse decisions. */
data class AppTaskSnapshot(
    val componentClassName: String?,
    val categories: Set<String>,
    val dataHost: String?,
    val moveToFront: () -> Unit,
)

/** Abstraction reading active browser tasks for [MultiWindowRouter]. */
fun interface AppTaskGateway {
    fun getAppTasks(): List<AppTaskSnapshot>
}

/** Platform launcher abstraction dispatching resolved Browser and Admin destinations. */
interface ActivityLauncher {
    fun startBrowserActivity(
        targetClass: Class<out BrowserActivity>,
        url: String?,
        liteAppKey: String?,
        destination: BrowserDestination,
    )

    fun startAdminHome()
}

/** Result emitted by [MultiWindowRouter] describing the routing decision executed. */
sealed interface RouteOutcome {
    data object OpenedAdmin : RouteOutcome

    data object Rejected : RouteOutcome

    data class ReusedTask(
        val targetClass: Class<out BrowserActivity>,
        val liteAppKey: String?,
        val url: String?,
    ) : RouteOutcome

    data class LaunchedNewDocument(
        val targetClass: Class<out BrowserActivity>,
        val liteAppKey: String?,
        val url: String?,
        val destination: BrowserDestination,
    ) : RouteOutcome
}

/** Android `ActivityManager`-backed [AppTaskGateway] isolating Binder/Security exceptions. */
class AndroidAppTaskGateway(
    private val context: Context,
) : AppTaskGateway {
    override fun getAppTasks(): List<AppTaskSnapshot> {
        val activityManager = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
        val tasks = try {
            activityManager.appTasks.orEmpty()
        } catch (_: SecurityException) {
            return emptyList()
        } catch (_: RuntimeException) {
            return emptyList()
        }

        return tasks.mapNotNull { appTask ->
            try {
                val info = appTask.taskInfo ?: return@mapNotNull null
                val baseIntent = info.baseIntent
                val componentClassName = baseIntent?.component?.className ?: info.baseActivity?.className
                val categories = baseIntent?.categories?.toSet().orEmpty()
                val dataHost = baseIntent?.data?.host
                AppTaskSnapshot(
                    componentClassName = componentClassName,
                    categories = categories,
                    dataHost = dataHost,
                    moveToFront = {
                        try {
                            appTask.moveToFront()
                        } catch (_: SecurityException) {
                            // Ignore restricted or concurrently dismissed task.
                        } catch (_: RuntimeException) {
                            // Ignore dead binder during concurrent task teardown.
                        }
                    },
                )
            } catch (_: SecurityException) {
                null
            } catch (_: RuntimeException) {
                null
            }
        }
    }
}

/** Android [ActivityLauncher] constructing document-centric sandbox Intents and Admin launches. */
class AndroidActivityLauncher(
    private val context: Context,
) : ActivityLauncher {
    override fun startBrowserActivity(
        targetClass: Class<out BrowserActivity>,
        url: String?,
        liteAppKey: String?,
        destination: BrowserDestination,
    ) {
        val intent = Intent(context, targetClass).apply {
            action = Intent.ACTION_VIEW
            data = url?.let(Uri::parse)
            addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (liteAppKey != null) {
                addCategory(liteAppKey)
                putExtra(LaunchIntentExtras.EXTRA_LITE_APP_KEY, liteAppKey)
            }
            if (url != null) {
                putExtra(LaunchIntentExtras.EXTRA_URL, url)
            }
            putExtra(LaunchIntentExtras.EXTRA_DESTINATION, destination.wireValue)
        }
        startActivityWithNewTaskFallback(context, intent)
    }

    override fun startAdminHome() {
        val intent = Intent(context, AdminActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        startActivityWithNewTaskFallback(context, intent)
    }
}

private fun startActivityWithNewTaskFallback(context: Context, intent: Intent) {
    try {
        context.startActivity(intent)
    } catch (notFound: ActivityNotFoundException) {
        throw notFound
    } catch (runtimeError: RuntimeException) {
        if ((intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) == 0) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } else {
            throw runtimeError
        }
    }
}

/**
 * Orchestrates LiteBox's multi-window routing: notification acks, tracking stripping, 3-tier PSL
 * host lookup, `PendingUrl` queuing, sandbox-accurate task reuse, and strict `:incognito` isolation.
 */
class MultiWindowRouter(
    private val liteAppRepository: LiteAppRepository,
    private val feedRepository: FeedRepository,
    private val prefsRepository: PrefsRepository,
    private val appTaskGateway: AppTaskGateway,
    private val activityLauncher: ActivityLauncher,
    private val effectiveTldPlusOneFn: (String) -> String? = { host ->
        RustCoreBridge.currentBlockerOrNull()?.effectiveTldPlusOne(host)
    },
    private val cleanUrlFn: (String) -> CleanedUrlResult = RustCoreBridge::cleanUrl,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Production Android constructor wiring [AndroidAppTaskGateway], [AndroidActivityLauncher], and `RustCoreBridge`. */
    constructor(
        context: Context,
        liteAppRepository: LiteAppRepository,
        feedRepository: FeedRepository,
        prefsRepository: PrefsRepository,
        appTaskGateway: AppTaskGateway = AndroidAppTaskGateway(context),
        activityLauncher: ActivityLauncher = AndroidActivityLauncher(context),
        effectiveTldPlusOneFn: (String) -> String? = { host ->
            RustCoreBridge.effectiveTldPlusOne(context, host)
        },
        cleanUrlFn: (String) -> CleanedUrlResult = RustCoreBridge::cleanUrl,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        clock: () -> Long = System::currentTimeMillis,
    ) : this(
        liteAppRepository = liteAppRepository,
        feedRepository = feedRepository,
        prefsRepository = prefsRepository,
        appTaskGateway = appTaskGateway,
        activityLauncher = activityLauncher,
        effectiveTldPlusOneFn = effectiveTldPlusOneFn,
        cleanUrlFn = cleanUrlFn,
        ioDispatcher = ioDispatcher,
        clock = clock,
    )

    /** Routes a parsed external/shortcut/notification [parsed] intent through LiteBox's security & sandbox pipeline. */
    suspend fun routeExternalIntent(parsed: ParsedWebIntent): RouteOutcome {
        if (parsed.urlResult is WebUrlValidationResult.RejectedUnsafeScheme) {
            return RouteOutcome.Rejected
        }

        val actionPlan = withContext(ioDispatcher) {
            acknowledgeNotificationBestEffort(parsed.notificationAck)

            if (parsed.urlResult is WebUrlValidationResult.OpenAdminHome) {
                return@withContext ResolvedAction.OpenAdmin
            }

            val initialLiteApp = resolveInitialLiteApp(
                explicitKey = parsed.explicitKey,
                urlExtraFallback = parsed.urlExtraFallback,
            )

            val candidateUrl = when (val result = parsed.urlResult) {
                is WebUrlValidationResult.Valid -> result.url
                WebUrlValidationResult.Empty -> {
                    val fallbackStartUrl = initialLiteApp?.startUrl?.let(::normalizeNavigableOrBlankUrl)
                    fallbackStartUrl ?: return@withContext ResolvedAction.Reject
                }
                WebUrlValidationResult.OpenAdminHome,
                is WebUrlValidationResult.RejectedUnsafeScheme,
                -> return@withContext ResolvedAction.Reject
            }

            prepareResolvedAction(
                initialLiteApp = initialLiteApp,
                candidateUrl = candidateUrl,
                destination = parsed.destination,
                forceIncognito = false,
            )
        }

        return executeResolvedAction(actionPlan)
    }

    /** Routes an internal [request] from Share, Shortcuts, or Browser UI through tracking/host/sandbox resolution. */
    suspend fun routeLaunchRequest(request: LiteAppLaunchRequest): RouteOutcome {
        val actionPlan = withContext(ioDispatcher) {
            val sanitizedKey = request.liteAppKey
                ?.trim()
                ?.takeIf { LiteAppValidators.isValidStorageKey(it) }
            val storedApp = sanitizedKey
                ?.let { liteAppRepository.getByKey(it) }
                ?.takeUnless { it.key == DEFAULT_LITE_APP_KEY }

            val requestUrl = request.url
            val candidateUrl = if (requestUrl != null) {
                normalizeNavigableOrBlankUrl(requestUrl) ?: return@withContext ResolvedAction.Reject
            } else {
                storedApp?.startUrl?.let(::normalizeNavigableOrBlankUrl) ?: return@withContext ResolvedAction.Reject
            }

            val initialLiteApp = if (request.forceIncognito) null else storedApp

            prepareResolvedAction(
                initialLiteApp = initialLiteApp,
                candidateUrl = candidateUrl,
                destination = request.destination,
                forceIncognito = request.forceIncognito,
            )
        }

        return executeResolvedAction(actionPlan)
    }

    private suspend fun acknowledgeNotificationBestEffort(ack: NotificationAckPayload?) {
        if (ack == null || ack.entryIds.isEmpty()) return
        try {
            feedRepository.markAcknowledged(ack.entryIds, clock())
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Best-effort ack must never abort opening the tapped notification target.
        }
    }

    private suspend fun resolveInitialLiteApp(
        explicitKey: String?,
        urlExtraFallback: String?,
    ): LiteApp? {
        val byKey = explicitKey
            ?.let { liteAppRepository.getByKey(it) }
            ?.takeUnless { it.key == DEFAULT_LITE_APP_KEY }
        if (byKey != null) return byKey

        return urlExtraFallback
            ?.let { liteAppRepository.getByStartUrl(it) }
            ?.takeUnless { it.key == DEFAULT_LITE_APP_KEY }
    }

    private suspend fun prepareResolvedAction(
        initialLiteApp: LiteApp?,
        candidateUrl: String,
        destination: BrowserDestination,
        forceIncognito: Boolean,
    ): ResolvedAction {
        val finalUrl = applyTrackingProtectionIfEnabled(candidateUrl)
        val matchedLiteApp = if (!forceIncognito && initialLiteApp == null && isHttpOrHttps(finalUrl)) {
            LiteAppHostMatcher.findBestMatch(
                targetUrl = finalUrl,
                liteApps = liteAppRepository.getAllLiteApps(),
                effectiveTldPlusOne = effectiveTldPlusOneFn,
            )
        } else {
            initialLiteApp
        }
        return routeResolved(
            liteApp = matchedLiteApp,
            finalUrl = finalUrl,
            destination = destination,
            forceIncognito = forceIncognito,
        )
    }

    private suspend fun applyTrackingProtectionIfEnabled(candidateUrl: String): String {
        if (!isHttpOrHttps(candidateUrl)) return candidateUrl
        if (!prefsRepository.isTrackingProtectionEnabled()) return candidateUrl

        val cleaned = try {
            cleanUrlFn(candidateUrl)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return candidateUrl
        }

        if (cleaned.removedParamCount > 0u) {
            try {
                prefsRepository.incrementTrackingUrlsRemovedCount(cleaned.removedParamCount.toLong())
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Non-fatal statistics persistence failure must not block navigation.
            }
        }

        return cleaned.cleanedUrl.takeIf(::isHttpOrHttps) ?: candidateUrl
    }

    private suspend fun routeResolved(
        liteApp: LiteApp?,
        finalUrl: String,
        destination: BrowserDestination,
        forceIncognito: Boolean,
    ): ResolvedAction {
        val effectiveLiteApp = if (forceIncognito) null else liteApp
        val targetSandbox = if (effectiveLiteApp == null) {
            Sandbox.INCOGNITO
        } else {
            Sandbox.fromProcessSuffix(effectiveLiteApp.sandbox.orEmpty())
        }
        val targetClass = SandboxActivityMapper.activityClassFor(targetSandbox)
        val effectiveKey = effectiveLiteApp?.key

        if (effectiveKey != null && destination != BrowserDestination.READER) {
            liteAppRepository.putPendingUrl(
                PendingUrlAction(
                    liteAppKey = effectiveKey,
                    url = finalUrl,
                    navigateToSettings = destination == BrowserDestination.LITE_APP_SETTINGS,
                ),
            )
        }

        if (destination != BrowserDestination.READER &&
            targetSandbox != Sandbox.INCOGNITO &&
            effectiveKey != null
        ) {
            val finalHost = extractNormalizedHost(finalUrl)
            val matchingTask = appTaskGateway.getAppTasks().firstOrNull { task ->
                val component = task.componentClassName
                if (!SandboxActivityMapper.isBrowserTaskComponent(component)) return@firstOrNull false
                if (component != targetClass.name) return@firstOrNull false
                val categoryMatches = effectiveKey in task.categories
                val hostMatches = !hasAnyLiteAppCategory(task.categories) &&
                    finalHost != null &&
                    normalizeHost(task.dataHost) == finalHost
                categoryMatches || hostMatches
            }
            if (matchingTask != null) {
                matchingTask.moveToFront()
                return ResolvedAction.Reused(
                    outcome = RouteOutcome.ReusedTask(
                        targetClass = targetClass,
                        liteAppKey = effectiveKey,
                        url = finalUrl,
                    ),
                )
            }
        }

        return ResolvedAction.LaunchBrowser(
            targetClass = targetClass,
            url = finalUrl,
            liteAppKey = effectiveKey,
            destination = destination,
        )
    }

    private fun executeResolvedAction(action: ResolvedAction): RouteOutcome = when (action) {
        ResolvedAction.Reject -> RouteOutcome.Rejected
        ResolvedAction.OpenAdmin -> {
            activityLauncher.startAdminHome()
            RouteOutcome.OpenedAdmin
        }
        is ResolvedAction.Reused -> action.outcome
        is ResolvedAction.LaunchBrowser -> {
            activityLauncher.startBrowserActivity(
                targetClass = action.targetClass,
                url = action.url,
                liteAppKey = action.liteAppKey,
                destination = action.destination,
            )
            RouteOutcome.LaunchedNewDocument(
                targetClass = action.targetClass,
                liteAppKey = action.liteAppKey,
                url = action.url,
                destination = action.destination,
            )
        }
    }

    private fun hasAnyLiteAppCategory(categories: Set<String>): Boolean =
        categories.any { category ->
            category.isNotBlank() && !category.startsWith(ANDROID_CATEGORY_PREFIX)
        }

    private fun extractNormalizedHost(rawUrl: String): String? {
        val uri = try {
            URI(rawUrl.trim())
        } catch (_: URISyntaxException) {
            return null
        }
        return normalizeHost(uri.host)
    }

    private fun normalizeHost(rawHost: String?): String? =
        rawHost?.trimEnd('.')?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

    private fun normalizeNavigableOrBlankUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.equals(ABOUT_BLANK, ignoreCase = true)) return ABOUT_BLANK
        val hasControlChars = trimmed.any { it.isISOControl() }
        return if (!hasControlChars && ExternalIntentSanitizer.isAllowedHttpRedirectFallback(trimmed)) {
            trimmed
        } else {
            null
        }
    }

    private fun isHttpOrHttps(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    private sealed interface ResolvedAction {
        data object Reject : ResolvedAction
        data object OpenAdmin : ResolvedAction
        data class Reused(val outcome: RouteOutcome.ReusedTask) : ResolvedAction
        data class LaunchBrowser(
            val targetClass: Class<out BrowserActivity>,
            val url: String?,
            val liteAppKey: String?,
            val destination: BrowserDestination,
        ) : ResolvedAction
    }

    companion object {
        private const val ABOUT_BLANK: String = "about:blank"
        private const val ANDROID_CATEGORY_PREFIX: String = "android.intent.category."

        /** Builds the launcher shortcut target [Intent] pointing explicitly to [WebActivity] for [liteApp]. */
        fun buildShortcutLaunchIntent(context: Context, liteApp: LiteApp): Intent =
            Intent(context, WebActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                val trimmedStartUrl = liteApp.startUrl.trim()
                if (trimmedStartUrl.isNotEmpty()) {
                    data = Uri.parse(trimmedStartUrl)
                }
                putExtra(LaunchIntentExtras.EXTRA_LITE_APP_KEY, liteApp.key)
            }

        /** Launches the Android system share chooser for [text], excluding LiteBox's own [ShareActivity]. */
        fun launchExternalSystemShare(context: Context, text: String): Boolean {
            if (text.isBlank()) return false
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            val chooser = Intent.createChooser(shareIntent, null).apply {
                putExtra(
                    Intent.EXTRA_EXCLUDE_COMPONENTS,
                    arrayOf<Parcelable>(ComponentName(context, ShareActivity::class.java)),
                )
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            return startActivityBestEffort(context, chooser)
        }

        /** Opens HTTP(S) [url] in an external browser, excluding all components belonging to LiteBox. */
        fun launchExternalBrowserExcludingSelf(context: Context, url: String): Boolean {
            val trimmed = url.trim()
            if (!ExternalIntentSanitizer.isAllowedHttpRedirectFallback(trimmed)) return false

            val baseIntent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }

            val resolvedHandlers = queryBrowserHandlers(context.packageManager, baseIntent)
            val ownPackageName = context.packageName
            val externalHandlers = resolvedHandlers
                .filter { info ->
                    val activityInfo = info.activityInfo
                    activityInfo != null &&
                        activityInfo.exported &&
                        activityInfo.packageName != ownPackageName
                }
                .distinctBy { "${it.activityInfo.packageName}/${it.activityInfo.name}" }

            if (externalHandlers.isEmpty()) {
                return false
            }

            if (externalHandlers.size == 1) {
                val targetInfo = externalHandlers.single().activityInfo
                val directIntent = Intent(baseIntent).apply {
                    component = ComponentName(targetInfo.packageName, targetInfo.name)
                    if (context !is Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                return startActivityBestEffort(context, directIntent)
            }

            val excludedComponents = buildSet {
                add(ComponentName(context, WebActivity::class.java))
                add(ComponentName(context, AdminActivity::class.java))
                resolvedHandlers.forEach { info ->
                    val activityInfo = info.activityInfo
                    if (activityInfo != null && activityInfo.packageName == ownPackageName) {
                        add(ComponentName(activityInfo.packageName, activityInfo.name))
                    }
                }
            }.toTypedArray<Parcelable>()

            val chooser = Intent.createChooser(baseIntent, null).apply {
                putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, excludedComponents)
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            return startActivityBestEffort(context, chooser)
        }

        private fun queryBrowserHandlers(
            packageManager: PackageManager,
            intent: Intent,
        ): List<ResolveInfo> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }

        private fun startActivityBestEffort(context: Context, intent: Intent): Boolean =
            try {
                startActivityWithNewTaskFallback(context, intent)
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            } catch (_: RuntimeException) {
                false
            }
    }
}
