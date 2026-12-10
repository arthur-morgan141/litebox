package com.litebox.core.webview

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewDatabase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Clears Incognito WebView caches, cookies, WebStorage, session TLS overrides, and `app_webview_incognito`. */
object IncognitoDataCleaner {
    /** Fixed WebView data directory name created by `WebView.setDataDirectorySuffix("incognito")`. */
    const val INCOGNITO_WEBVIEW_DIR_NAME: String = "app_webview_incognito"

    /** Resolves and canonically validates that `app_webview_incognito` is a direct child of [dataDir]. */
    fun resolveSafeIncognitoDir(dataDir: File): File {
        val canonicalDataDir = dataDir.canonicalFile
        val candidate = File(canonicalDataDir, INCOGNITO_WEBVIEW_DIR_NAME).canonicalFile
        require(candidate.parentFile == canonicalDataDir && candidate.name == INCOGNITO_WEBVIEW_DIR_NAME) {
            "Resolved incognito directory escaped dataDir: $candidate"
        }
        return candidate
    }

    /** Clears all Incognito browsing data across WebView state, cookies, WebStorage, session SSL, and disk. */
    suspend fun cleanIncognitoData(
        context: Context,
        webView: WebView? = null,
        sslOverrideRepository: SslOverrideRepository? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    ) {
        val appContext = context.applicationContext ?: context

        withContext(mainDispatcher) {
            webView?.clearCache(true)
            webView?.clearHistory()
            runCatching { WebStorage.getInstance().deleteAllData() }
            runCatching {
                CookieManager.getInstance().apply {
                    removeAllCookies(null)
                    flush()
                }
            }
        }

        sslOverrideRepository?.clearSessionOverrides()

        withContext(ioDispatcher) {
            runCatching {
                @Suppress("DEPRECATION")
                WebViewDatabase.getInstance(appContext).apply {
                    clearFormData()
                    clearHttpAuthUsernamePassword()
                }
            }
            runCatching {
                val incognitoDir = resolveSafeIncognitoDir(appContext.dataDir)
                if (incognitoDir.exists()) {
                    incognitoDir.deleteRecursively()
                }
            }
        }
    }
}
