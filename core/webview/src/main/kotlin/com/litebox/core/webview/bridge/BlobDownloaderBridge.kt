package com.litebox.core.webview.bridge

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import com.litebox.core.rustbridge.RustCoreBridge
import com.litebox.core.webview.DataUriDecoder
import com.litebox.core.webview.DecodedDataUri
import com.litebox.core.webview.DownloadCompletionEvent
import com.litebox.core.webview.DownloadScheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** Writes decoded `blob:`/`data:` payloads into Android `Downloads` storage and returns a content URI string. */
interface BlobMediaStoreWriter {
    /** Persists [decoded] to Downloads storage and returns the resulting content URI string on success. */
    suspend fun writeToDownloads(decoded: DecodedDataUri): Result<String>
}

/** [BlobMediaStoreWriter] backed by [MediaStore.Downloads] using pending-row atomic visibility. */
class AndroidBlobMediaStoreWriter(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : BlobMediaStoreWriter {
    override suspend fun writeToDownloads(decoded: DecodedDataUri): Result<String> = withContext(ioDispatcher) {
        val resolver = (context.applicationContext ?: context).contentResolver
        val pendingValues = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, decoded.suggestedFilename)
            put(MediaStore.Downloads.MIME_TYPE, decoded.mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        var insertedUri: Uri? = null
        try {
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, pendingValues)
                ?: return@withContext Result.failure(IOException("Failed to insert MediaStore.Downloads entry"))
            insertedUri = uri

            val stream = resolver.openOutputStream(uri)
                ?: throw IOException("Unable to open MediaStore output stream for $uri")
            stream.use { output ->
                output.write(decoded.bytes)
                output.flush()
            }
            val completedValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            val updatedRows = resolver.update(uri, completedValues, null, null)
            if (updatedRows <= 0) {
                runCatching { resolver.delete(uri, null, null) }
                return@withContext Result.failure(
                    IOException("Failed to publish MediaStore.Downloads entry $uri"),
                )
            }
            Result.success(uri.toString())
        } catch (ce: CancellationException) {
            insertedUri?.let { uri -> runCatching { resolver.delete(uri, null, null) } }
            throw ce
        } catch (t: Throwable) {
            insertedUri?.let { uri -> runCatching { resolver.delete(uri, null, null) } }
            Result.failure(t)
        }
    }
}

/**
 * `@JavascriptInterface` bridge registered as `"blobdownloader"` on `CoreWebView`.
 *
 * Validates `blob:` URLs, decodes `data:` URI payloads off Chromium's JS thread via [DataUriDecoder],
 * persists files through [BlobMediaStoreWriter], and delivers results on [mainDispatcher].
 */
class BlobDownloaderBridge(
    private val scope: CoroutineScope,
    private val mediaStoreWriter: BlobMediaStoreWriter,
    private val sanitizeFilename: (String) -> String = RustCoreBridge::sanitizeFilename,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val onBlobSaved: (filename: String, mimeType: String, contentUriString: String) -> Unit = { _, _, _ -> },
    private val onCompleted: (DownloadCompletionEvent) -> Unit = {},
) {
    /** Receives a `data:` URI exported by JS XHR for [url] and writes it asynchronously to Downloads. */
    @JavascriptInterface
    fun onReceiveBlobContents(url: String?, contentsBase64: String?) {
        scope.launch(ioDispatcher) {
            val trimmedUrl = url?.trim().orEmpty()
            if (!trimmedUrl.startsWith("blob:", ignoreCase = true) || trimmedUrl.length <= "blob:".length) {
                emitFailure(
                    filename = "",
                    mimeType = DEFAULT_MIME_TYPE,
                    errorMessage = "Rejected non-blob URL in BlobDownloaderBridge",
                )
                return@launch
            }

            val payload = contentsBase64
            if (payload.isNullOrBlank()) {
                emitFailure(
                    filename = "",
                    mimeType = DEFAULT_MIME_TYPE,
                    errorMessage = "Missing blob data URI payload",
                )
                return@launch
            }

            val decoded = DataUriDecoder.decode(
                dataUri = payload,
                nowMs = clock(),
                sanitizeFilename = sanitizeFilename,
            ).getOrElse { error ->
                emitFailure(
                    filename = "",
                    mimeType = DEFAULT_MIME_TYPE,
                    errorMessage = error.message ?: "Invalid blob data URI payload",
                )
                return@launch
            }

            val writeResult = try {
                mediaStoreWriter.writeToDownloads(decoded)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }

            writeResult.fold(
                onSuccess = { contentUriString ->
                    withContext(mainDispatcher) {
                        onBlobSaved(decoded.suggestedFilename, decoded.mimeType, contentUriString)
                        onCompleted(
                            DownloadCompletionEvent(
                                scheme = DownloadScheme.BLOB,
                                filename = decoded.suggestedFilename,
                                mimeType = decoded.mimeType,
                                contentUriString = contentUriString,
                                downloadManagerId = null,
                                success = true,
                                errorMessage = null,
                            ),
                        )
                    }
                },
                onFailure = { error ->
                    emitFailure(
                        filename = decoded.suggestedFilename,
                        mimeType = decoded.mimeType,
                        errorMessage = error.message ?: "Failed to save blob download",
                    )
                },
            )
        }
    }

    private suspend fun emitFailure(
        filename: String,
        mimeType: String,
        errorMessage: String,
    ) {
        withContext(mainDispatcher) {
            onCompleted(
                DownloadCompletionEvent(
                    scheme = DownloadScheme.BLOB,
                    filename = filename,
                    mimeType = mimeType,
                    contentUriString = null,
                    downloadManagerId = null,
                    success = false,
                    errorMessage = errorMessage,
                ),
            )
        }
    }

    private companion object {
        private const val DEFAULT_MIME_TYPE: String = "application/octet-stream"
    }
}
