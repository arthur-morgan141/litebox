package com.litebox.di

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.litebox.R
import com.litebox.core.model.Sandbox
import com.litebox.core.network.HttpFetcher
import com.litebox.core.network.OAuthHostsMatcher
import com.litebox.core.prefs.PrefsKeys
import com.litebox.core.prefs.PrefsRepository
import com.litebox.core.prefs.SslOverrideStore
import com.litebox.core.rustbridge.RustCoreBridge
import com.litebox.core.webview.ContentBlockerEvaluator
import com.litebox.core.webview.ExternalIntentLauncher
import com.litebox.core.webview.ExternalIntentSanitizer
import com.litebox.core.webview.InMemorySslOverrideRepository
import com.litebox.core.webview.OAuthAllowlistEvaluator
import com.litebox.core.webview.PageMetadataFetcher
import com.litebox.core.webview.RuntimePermissionRequester
import com.litebox.core.webview.SslOverrideRepository
import com.litebox.core.webview.TrackingUrlCleaner
import com.litebox.core.webview.WebDownloadPreferenceProvider
import com.litebox.core.webview.WebNotificationHelper
import com.litebox.core.webview.WebViewDependencies
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uniffi.litebox_core.CleanedUrlResult
import java.io.IOException
import java.util.Objects

/** Builds process- and Incognito-isolated [WebViewDependencies] for `:core:webview` hosts. */
class LiteBoxWebViewDependenciesFactory(
    private val processSandbox: Sandbox,
    private val contentBlockerHydrator: ContentBlockerHydrator,
    private val prefsRepository: PrefsRepository,
    private val sslOverrideStore: SslOverrideStore,
    private val oAuthHostsMatcher: OAuthHostsMatcher,
    private val httpFetcher: HttpFetcher,
    private val scope: CoroutineScope,
    private val notificationHelper: WebNotificationHelper,
    private val externalIntentLauncher: ExternalIntentLauncher,
    private val chromeMajorVersionProvider: () -> String,
    private val isHostBlockedFn: (host: String?, checkEtld: Boolean) -> Boolean,
    private val isUrlBlockedFn: (url: String, checkEtld: Boolean) -> Boolean,
    private val effectiveTldPlusOneFn: (host: String) -> String?,
    private val cleanUrlFn: (String) -> CleanedUrlResult = RustCoreBridge::cleanUrl,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Convenience constructor wiring Android platform helpers and Rust FFI from [appContainer]. */
    constructor(appContainer: LiteBoxAppContainer) : this(
        processSandbox = appContainer.processSandbox,
        contentBlockerHydrator = appContainer.contentBlockerHydrator,
        prefsRepository = appContainer.prefsRepository,
        sslOverrideStore = appContainer.sslOverrideStore,
        oAuthHostsMatcher = appContainer.oAuthHostsMatcher,
        httpFetcher = appContainer.httpFetcher,
        scope = appContainer.containerScope,
        notificationHelper = AndroidWebNotificationHelper(appContainer.appContext),
        externalIntentLauncher = AndroidExternalIntentLauncher(appContainer.appContext),
        chromeMajorVersionProvider = appContainer::resolveChromeMajorVersion,
        isHostBlockedFn = { host, checkEtld ->
            RustCoreBridge.isRequestHostBlocked(appContainer.appContext, host, checkEtld)
        },
        isUrlBlockedFn = { url, checkEtld ->
            RustCoreBridge.isUrlBlocked(appContainer.appContext, url, checkEtld)
        },
        effectiveTldPlusOneFn = { host ->
            RustCoreBridge.effectiveTldPlusOne(appContainer.appContext, host)
        },
        cleanUrlFn = RustCoreBridge::cleanUrl,
    )

    @Volatile
    private var trackingEnabled: Boolean = false

    @Volatile
    private var searchTemplate: String = PrefsKeys.DEFAULT_SEARCH_QUERY_URL

    init {
        scope.launch(ioDispatcher) {
            try {
                searchTemplate = prefsRepository.getSearchQueryUrl()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Keep default search template on transient DB failure.
            }
            try {
                prefsRepository.observeTrackingProtectionEnabled().collect { enabled ->
                    trackingEnabled = enabled
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Fallback to explicit refreshTrackingEnabled() calls on lifecycle resume.
            }
        }
    }

    private val contentBlockerEvaluator = object : ContentBlockerEvaluator {
        override suspend fun ensureHydratedForSubresource(timeoutMs: Long) {
            contentBlockerHydrator.awaitHydrated(timeoutMs)
        }

        override fun isHostBlocked(host: String?, checkEtld: Boolean): Boolean =
            isHostBlockedFn(host, checkEtld)

        override fun isUrlBlocked(url: String, checkEtld: Boolean): Boolean =
            isUrlBlockedFn(url, checkEtld)

        override fun effectiveTldPlusOne(host: String): String? =
            effectiveTldPlusOneFn(host)
    }

    private val trackingCleaner = object : TrackingUrlCleaner {
        override fun isEnabled(): Boolean = trackingEnabled

        override suspend fun refreshEnabled() {
            refreshTrackingEnabled()
        }

        override fun cleanUrl(rawUrl: String): CleanedUrlResult = cleanUrlFn(rawUrl)

        override fun onTrackingParamsRemoved(removedCount: Int) {
            if (removedCount <= 0) return
            scope.launch(ioDispatcher) {
                try {
                    prefsRepository.incrementTrackingUrlsRemovedCount(removedCount.toLong())
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Non-fatal counter persistence failure must not interrupt browsing.
                }
            }
        }
    }

    private val persistentSslOverrides = PersistentSslOverrideRepository(sslOverrideStore)

    private val oAuthAllowlist = object : OAuthAllowlistEvaluator {
        override suspend fun warmUp() {
            oAuthHostsMatcher.warmUp()
        }

        override fun isOAuthUrlImmediate(url: String): Boolean =
            oAuthHostsMatcher.isOAuthUrlCached(url)
    }

    private val pageMetadataFetcher = object : PageMetadataFetcher {
        override suspend fun fetchManifestJson(url: String, maxBytes: Long): Result<String> {
            val trimmed = url.trim()
            val httpUrl = trimmed.toHttpUrlOrNull()
                ?: return Result.failure(IllegalArgumentException("Invalid manifest URL"))
            if (!httpUrl.isHttps && httpUrl.host !in LOOPBACK_HOSTS) {
                return Result.failure(IllegalArgumentException("Manifest URL must use HTTPS or loopback HTTP"))
            }
            return httpFetcher.fetchBytes(
                url = trimmed,
                forceNetwork = false,
                maxBytes = maxBytes,
            ).mapCatching { response ->
                if (response.statusCode !in 200..299) {
                    throw IOException("HTTP ${response.statusCode} fetching manifest")
                }
                response.bodyBytes.toString(Charsets.UTF_8)
            }
        }
    }

    private val downloadPreferences = object : WebDownloadPreferenceProvider {
        override suspend fun isOpenAfterDownloading(): Boolean =
            prefsRepository.isOpenAfterDownloading()
    }

    /** Creates [WebViewDependencies], strictly isolating TLS overrides in memory whenever [incognito] or `:incognito` is active. */
    fun create(incognito: Boolean = false): WebViewDependencies =
        create(
            incognito = incognito,
            runtimePermissionRequester = DefaultRuntimePermissionRequester,
        )

    /** Creates [WebViewDependencies] with an explicit host [runtimePermissionRequester]. */
    fun create(
        incognito: Boolean,
        runtimePermissionRequester: RuntimePermissionRequester,
    ): WebViewDependencies {
        val sslRepo: SslOverrideRepository = if (incognito || processSandbox == Sandbox.INCOGNITO) {
            InMemorySslOverrideRepository()
        } else {
            persistentSslOverrides
        }
        return WebViewDependencies(
            contentBlocker = contentBlockerEvaluator,
            trackingCleaner = trackingCleaner,
            sslOverrides = sslRepo,
            oAuthAllowlist = oAuthAllowlist,
            pageMetadataFetcher = pageMetadataFetcher,
            downloadPreferences = downloadPreferences,
            notificationHelper = notificationHelper,
            runtimePermissionRequester = runtimePermissionRequester,
            externalIntentLauncher = externalIntentLauncher,
            chromeMajorVersionProvider = chromeMajorVersionProvider,
            searchTemplateProvider = { searchTemplate },
        )
    }

    /** Synchronously refreshes cached tracking-protection and search-template preferences from `prefs.db`. */
    suspend fun refreshTrackingEnabled() {
        trackingEnabled = prefsRepository.isTrackingProtectionEnabled()
        searchTemplate = prefsRepository.getSearchQueryUrl()
    }

    private class PersistentSslOverrideRepository(
        private val store: SslOverrideStore,
    ) : SslOverrideRepository {
        override suspend fun isAllowed(host: String, spkiSha256Hex: String, nowMs: Long): Boolean =
            store.isAllowed(host = host, spkiSha256 = spkiSha256Hex, nowMs = nowMs)

        override suspend fun grantOverride(
            host: String,
            spkiSha256Hex: String,
            ttlSeconds: Long,
            nowMs: Long,
        ) {
            store.grantOverride(
                host = host,
                spkiSha256 = spkiSha256Hex,
                ttlSeconds = ttlSeconds,
                nowMs = nowMs,
            )
        }
    }

    private object DefaultRuntimePermissionRequester : RuntimePermissionRequester

    private class AndroidExternalIntentLauncher(
        context: Context,
    ) : ExternalIntentLauncher {
        private val appContext: Context = context.applicationContext ?: context

        override fun launchNonHttpUri(rawUri: String): Boolean =
            ExternalIntentSanitizer.launchNonHttpUri(appContext, rawUri)

        override fun launchExternalHttpUrl(url: String): Boolean =
            ExternalIntentSanitizer.launchExternalHttpUrl(appContext, url)
    }

    private class AndroidWebNotificationHelper(
        context: Context,
    ) : WebNotificationHelper {
        private val appContext: Context = context.applicationContext ?: context

        override fun notifyBlobSaved(
            filename: String,
            mimeType: String,
            contentUri: Uri,
            autoOpenIntent: Intent?,
        ) {
            if (!canPostNotifications()) return

            val notificationManager = NotificationManagerCompat.from(appContext)
            ensureChannel(notificationManager)

            val safeName = filename.trim().ifEmpty {
                contentUri.lastPathSegment ?: appContext.getString(R.string.unknown)
            }
            val notificationId = Objects.hash(BLOB_CHANNEL_ID, contentUri.toString(), safeName)

            val builder = NotificationCompat.Builder(appContext, BLOB_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(appContext.getString(R.string.blob_download_complete_title))
                .setContentText(appContext.getString(R.string.blob_download_saved_text, safeName))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)

            if (autoOpenIntent != null) {
                val sanitizedIntent = Intent(autoOpenIntent).apply {
                    component = null
                    selector = null
                    identifier = contentUri.toString()
                }
                val contentPendingIntent = PendingIntent.getActivity(
                    appContext,
                    notificationId,
                    sanitizedIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                builder.setContentIntent(contentPendingIntent)
            }

            notifySafely(notificationManager, BLOB_CHANNEL_ID, notificationId, builder.build())
        }

        private fun canPostNotifications(): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return false
            }
            return NotificationManagerCompat.from(appContext).areNotificationsEnabled()
        }

        private fun ensureChannel(notificationManager: NotificationManagerCompat) {
            val channel = NotificationChannel(
                BLOB_CHANNEL_ID,
                appContext.getString(R.string.blob_download_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            )
            notificationManager.createNotificationChannel(channel)
        }

        @SuppressLint("MissingPermission")
        private fun notifySafely(
            notificationManager: NotificationManagerCompat,
            tag: String,
            id: Int,
            notification: Notification,
        ) {
            try {
                notificationManager.notify(tag, id, notification)
            } catch (_: SecurityException) {
                // Permission may be revoked concurrently between canPostNotifications() and notify().
            }
        }
    }

    private companion object {
        const val BLOB_CHANNEL_ID = "BlobDownloader"
        val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1")
    }
}
