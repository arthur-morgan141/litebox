package com.litebox.core.webview

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.WebView
import androidx.core.content.ContextCompat
import com.litebox.core.rustbridge.RustCoreBridge
import com.litebox.core.webview.bridge.AndroidBlobMediaStoreWriter
import com.litebox.core.webview.bridge.BlobMediaStoreWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** Routes `blob:`, `data:`, and `http(s):` WebView downloads to JS bridges, `MediaStore`, and `DownloadManager`. */
class WebDownloadManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val webViewProvider: () -> WebView?,
    private val dependencies: WebViewDependencies,
    private val callbacks: WebViewHostCallbacks,
    private val mediaStoreWriter: BlobMediaStoreWriter = AndroidBlobMediaStoreWriter(context),
    private val sanitizeFilename: (String) -> String = RustCoreBridge::sanitizeFilename,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : DownloadListener {
    private val appContext: Context = context.applicationContext ?: context
    private val activeReceivers = ConcurrentHashMap.newKeySet<BroadcastReceiver>()

    override fun onDownloadStart(
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?,
        contentLength: Long,
    ) {
        val trimmedUrl = url?.trim().orEmpty()
        if (trimmedUrl.isEmpty()) return

        when {
            trimmedUrl.startsWith(SCHEME_BLOB_PREFIX, ignoreCase = true) -> {
                val script = JsInjectionScripts.buildBlobDownloadScript(trimmedUrl) ?: return
                webViewProvider()?.evaluateJavascript(script, null)
            }

            trimmedUrl.startsWith(SCHEME_DATA_PREFIX, ignoreCase = true) -> {
                handleDataUriDownload(trimmedUrl)
            }

            trimmedUrl.startsWith(SCHEME_HTTPS_PREFIX, ignoreCase = true) ||
                trimmedUrl.startsWith(SCHEME_HTTP_PREFIX, ignoreCase = true) -> {
                handleHttpDownloadRequest(
                    url = trimmedUrl,
                    userAgent = userAgent,
                    contentDisposition = contentDisposition,
                    rawMimeType = mimetype,
                )
            }
        }
    }

    /** Enqueues a confirmed HTTP(S) [request] in Android's [DownloadManager] with optional auto-open receiver. */
    fun confirmHttpDownload(
        request: DownloadRequest,
        filename: String = request.suggestedFilename,
        mimeType: String = request.mimeType,
    ) {
        val safeFilename = sanitizeFilename(filename).ifBlank { DEFAULT_DOWNLOAD_FILENAME }
        val resolvedMime = mimeType.trim().ifBlank { DEFAULT_MIME_TYPE }
        val downloadManager = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        if (downloadManager == null) {
            callbacks.onDownloadCompleted(
                DownloadCompletionEvent(
                    scheme = request.scheme,
                    filename = safeFilename,
                    mimeType = resolvedMime,
                    contentUriString = null,
                    success = false,
                    errorMessage = "DownloadManager unavailable",
                ),
            )
            return
        }

        val dmRequest = runCatching {
            DownloadManager.Request(Uri.parse(request.url)).apply {
                setMimeType(resolvedMime)
                setTitle(safeFilename)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, safeFilename)
                if (!request.referrerCookie.isNullOrBlank()) {
                    addRequestHeader("Cookie", request.referrerCookie)
                }
                if (!request.userAgent.isNullOrBlank()) {
                    addRequestHeader("User-Agent", request.userAgent)
                }
            }
        }.getOrElse { error ->
            callbacks.onDownloadCompleted(
                DownloadCompletionEvent(
                    scheme = request.scheme,
                    filename = safeFilename,
                    mimeType = resolvedMime,
                    contentUriString = null,
                    success = false,
                    errorMessage = error.message ?: "Invalid download URL",
                ),
            )
            return
        }

        val downloadId = runCatching { downloadManager.enqueue(dmRequest) }.getOrElse { error ->
            callbacks.onDownloadCompleted(
                DownloadCompletionEvent(
                    scheme = request.scheme,
                    filename = safeFilename,
                    mimeType = resolvedMime,
                    contentUriString = null,
                    success = false,
                    errorMessage = error.message ?: "Failed to enqueue download",
                ),
            )
            return
        }

        registerCompletionReceiver(
            downloadManager = downloadManager,
            downloadId = downloadId,
            scheme = request.scheme,
            filename = safeFilename,
            mimeType = resolvedMime,
        )
    }

    /** Unregisters all pending `ACTION_DOWNLOAD_COMPLETE` receivers during WebView teardown. */
    fun destroy() {
        val receivers = activeReceivers.toList()
        activeReceivers.clear()
        for (receiver in receivers) {
            runCatching { appContext.unregisterReceiver(receiver) }
        }
    }

    private fun handleDataUriDownload(dataUri: String) {
        scope.launch(ioDispatcher) {
            val decoded = DataUriDecoder.decode(
                dataUri = dataUri,
                nowMs = clock(),
                sanitizeFilename = sanitizeFilename,
            ).getOrElse { error ->
                withContext(mainDispatcher) {
                    callbacks.onDownloadCompleted(
                        DownloadCompletionEvent(
                            scheme = DownloadScheme.DATA,
                            filename = "",
                            mimeType = DEFAULT_MIME_TYPE,
                            contentUriString = null,
                            success = false,
                            errorMessage = error.message ?: "Invalid data URI download",
                        ),
                    )
                }
                return@launch
            }

            val writeResult = try {
                mediaStoreWriter.writeToDownloads(decoded)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }

            val openAfter = resolveOpenAfterDownloading(dependencies.downloadPreferences)

            withContext(mainDispatcher) {
                writeResult.fold(
                    onSuccess = { uriString ->
                        val contentUri = Uri.parse(uriString)
                        val autoOpenIntent = buildViewIntent(contentUri, decoded.mimeType)
                        dependencies.notificationHelper.notifyBlobSaved(
                            filename = decoded.suggestedFilename,
                            mimeType = decoded.mimeType,
                            contentUri = contentUri,
                            autoOpenIntent = autoOpenIntent,
                        )
                        if (openAfter) {
                            launchViewIntent(autoOpenIntent)
                        }
                        callbacks.onDownloadCompleted(
                            DownloadCompletionEvent(
                                scheme = DownloadScheme.DATA,
                                filename = decoded.suggestedFilename,
                                mimeType = decoded.mimeType,
                                contentUriString = uriString,
                                success = true,
                            ),
                        )
                    },
                    onFailure = { error ->
                        callbacks.onDownloadCompleted(
                            DownloadCompletionEvent(
                                scheme = DownloadScheme.DATA,
                                filename = decoded.suggestedFilename,
                                mimeType = decoded.mimeType,
                                contentUriString = null,
                                success = false,
                                errorMessage = error.message ?: "Failed to save data URI",
                            ),
                        )
                    },
                )
            }
        }
    }

    private fun handleHttpDownloadRequest(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        rawMimeType: String?,
    ) {
        val guessed = URLUtil.guessFileName(url, contentDisposition, rawMimeType)
        val safeFilename = sanitizeFilename(guessed).ifBlank { DEFAULT_DOWNLOAD_FILENAME }
        val resolvedMime = resolveMimeType(safeFilename, rawMimeType)
        val cookie = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        val scheme = if (url.startsWith(SCHEME_HTTPS_PREFIX, ignoreCase = true)) {
            DownloadScheme.HTTPS
        } else {
            DownloadScheme.HTTP
        }
        val request = DownloadRequest(
            url = url,
            suggestedFilename = safeFilename,
            mimeType = resolvedMime,
            scheme = scheme,
            contentDisposition = contentDisposition,
            userAgent = userAgent,
            referrerCookie = cookie,
        )
        callbacks.onDownloadRequested(request) { confirmedFilename, confirmedMime ->
            confirmHttpDownload(
                request = request,
                filename = confirmedFilename,
                mimeType = confirmedMime,
            )
        }
    }

    private fun registerCompletionReceiver(
        downloadManager: DownloadManager,
        downloadId: Long,
        scheme: DownloadScheme,
        filename: String,
        mimeType: String,
    ) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
                val completedId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                if (completedId != downloadId) return

                if (activeReceivers.remove(this)) {
                    runCatching { appContext.unregisterReceiver(this) }
                }

                scope.launch(ioDispatcher) {
                    val openAfterDownloading = resolveOpenAfterDownloading(dependencies.downloadPreferences)
                    val event = queryDownloadCompletion(
                        downloadManager = downloadManager,
                        downloadId = downloadId,
                        scheme = scheme,
                        filename = filename,
                        mimeType = mimeType,
                    )
                    withContext(mainDispatcher) {
                        if (event.success && openAfterDownloading && event.contentUriString != null) {
                            launchViewIntent(buildViewIntent(Uri.parse(event.contentUriString), mimeType))
                        }
                        callbacks.onDownloadCompleted(event)
                    }
                }
            }
        }
        activeReceivers.add(receiver)
        try {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                ContextCompat.RECEIVER_EXPORTED,
            )
        } catch (t: Throwable) {
            activeReceivers.remove(receiver)
            throw t
        }
    }

    private fun queryDownloadCompletion(
        downloadManager: DownloadManager,
        downloadId: Long,
        scheme: DownloadScheme,
        filename: String,
        mimeType: String,
    ): DownloadCompletionEvent {
        var success = false
        var errorMessage: String? = null
        runCatching {
            val query = DownloadManager.Query().setFilterById(downloadId)
            downloadManager.query(query)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                    val status = if (statusIdx >= 0) cursor.getInt(statusIdx) else DownloadManager.STATUS_FAILED
                    success = status == DownloadManager.STATUS_SUCCESSFUL
                    if (!success) {
                        errorMessage = "Download failed with status $status"
                    }
                }
            }
        }.onFailure { error ->
            errorMessage = error.message
        }
        val uri = if (success) {
            runCatching { downloadManager.getUriForDownloadedFile(downloadId) }.getOrNull()
        } else {
            null
        }
        return DownloadCompletionEvent(
            scheme = scheme,
            filename = filename,
            mimeType = mimeType,
            contentUriString = uri?.toString(),
            downloadManagerId = downloadId,
            success = success,
            errorMessage = errorMessage,
        )
    }

    private fun resolveMimeType(filename: String, rawMimeType: String?): String {
        val candidate = rawMimeType?.trim().orEmpty()
        if (candidate.isNotEmpty() && !candidate.equals(DEFAULT_MIME_TYPE, ignoreCase = true)) {
            return candidate
        }
        val ext = filename.substringAfterLast('.', "").lowercase()
        val inferred = if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        } else {
            null
        }
        return inferred?.takeIf { it.isNotBlank() } ?: DEFAULT_MIME_TYPE
    }

    private fun buildViewIntent(contentUri: Uri, mimeType: String): Intent =
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    private fun launchViewIntent(intent: Intent) {
        runCatching { appContext.startActivity(intent) }
    }

    internal companion object {
        private const val SCHEME_BLOB_PREFIX: String = "blob:"
        private const val SCHEME_DATA_PREFIX: String = "data:"
        private const val SCHEME_HTTP_PREFIX: String = "http:"
        private const val SCHEME_HTTPS_PREFIX: String = "https:"
        private const val DEFAULT_MIME_TYPE: String = "application/octet-stream"
        private const val DEFAULT_DOWNLOAD_FILENAME: String = "download"

        internal suspend fun resolveOpenAfterDownloading(
            preferences: WebDownloadPreferenceProvider,
        ): Boolean = try {
            preferences.isOpenAfterDownloading()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            true
        }
    }
}
