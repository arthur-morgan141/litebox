package com.litebox.admin

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.litebox.core.webview.userscripts.UserScriptDiskStore
import com.litebox.feature.admin.ReadExternalScriptResult
import com.litebox.feature.admin.UserScriptTransferGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * Android [UserScriptTransferGateway] reading bounded (`<= 1 MiB`) strict-UTF-8 UserScript payloads
 * exclusively from `content://` SAF or `ACTION_VIEW` URIs on [ioDispatcher].
 */
class AndroidUserScriptTransferGateway(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : UserScriptTransferGateway {
    private val appContext: Context = context.applicationContext ?: context

    override suspend fun readExternalScriptUri(uriString: String): Result<ReadExternalScriptResult> =
        withContext(ioDispatcher) {
            try {
                val uri = parseAllowedContentUri(uriString)
                    ?: return@withContext Result.failure(
                        IllegalArgumentException("External UserScript URI must use content://"),
                    )
                val resolver = appContext.contentResolver
                val displayName = queryDisplayName(resolver, uri)
                val rawSource = resolver.openInputStream(uri)?.use { stream ->
                    readBoundedUtf8Text(stream)
                } ?: throw FileNotFoundException("Unable to open UserScript URI: $uri")
                Result.success(
                    ReadExternalScriptResult(
                        suggestedFileName = displayName,
                        rawSource = rawSource,
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    internal companion object {
        /** Parses [uriString] only when it passes `content://` scheme validation. */
        internal fun parseAllowedContentUri(uriString: String?): Uri? {
            if (!isAllowedContentUriString(uriString)) return null
            val uri = Uri.parse(uriString!!.trim())
            return uri.takeIf(::isAllowedContentUri)
        }

        /** Returns `true` only when [uri] uses the `content://` scheme. */
        internal fun isAllowedContentUri(uri: Uri?): Boolean =
            uri?.scheme == ContentResolver.SCHEME_CONTENT

        /** Pure-JVM check enforcing `content://` scheme, non-blank authority prefix, and no control characters. */
        internal fun isAllowedContentUriString(uriString: String?): Boolean {
            val trimmed = uriString?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            if (trimmed.any { it.isISOControl() }) return false
            return trimmed.startsWith("${ContentResolver.SCHEME_CONTENT}://")
        }

        /**
         * Reads at most [maxBytes] from [input] chunk-by-chunk (throwing before buffering unbounded payloads)
         * and decodes with strict UTF-8 validation (`CodingErrorAction.REPORT`).
         */
        internal fun readBoundedUtf8Text(
            input: InputStream,
            maxBytes: Long = UserScriptDiskStore.MAX_USERSCRIPT_BYTES,
        ): String {
            val bytes = readBoundedBytes(
                input = input,
                maxBytes = maxBytes,
                emptyMessage = "UserScript file is empty",
                oversizedMessage = "UserScript exceeds $maxBytes bytes",
            )
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return decoder.decode(ByteBuffer.wrap(bytes)).toString()
        }

        /** Reads chunk-by-chunk from [input] up to [maxBytes], rejecting `0`-byte or `> maxBytes` streams. */
        internal fun readBoundedBytes(
            input: InputStream,
            maxBytes: Long,
            emptyMessage: String,
            oversizedMessage: String,
        ): ByteArray {
            require(maxBytes > 0L) { "maxBytes must be positive" }
            val bufferSize = minOf(DEFAULT_BUFFER_SIZE.toLong(), maxBytes).toInt().coerceAtLeast(1)
            val buffer = ByteArray(bufferSize)
            val out = ByteArrayOutputStream()
            var totalRead = 0L
            try {
                while (true) {
                    val remainingPlusOne = (maxBytes + 1L) - totalRead
                    if (remainingPlusOne <= 0L) {
                        throw IllegalArgumentException(oversizedMessage)
                    }
                    val toRead = minOf(buffer.size.toLong(), remainingPlusOne).toInt()
                    val count = input.read(buffer, 0, toRead)
                    if (count < 0) break
                    if (count == 0) continue
                    totalRead += count
                    if (totalRead > maxBytes) {
                        throw IllegalArgumentException(oversizedMessage)
                    }
                    out.write(buffer, 0, count)
                }
                if (totalRead == 0L) {
                    throw IllegalArgumentException(emptyMessage)
                }
                return out.toByteArray()
            } finally {
                buffer.fill(0)
            }
        }

        /** Best-effort query of `OpenableColumns.DISPLAY_NAME` for a `content://` [uri]. */
        internal fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? = try {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val colIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (colIndex < 0) return@use null
                cursor.getString(colIndex)?.trim()?.takeIf { it.isNotEmpty() }
            }
        } catch (_: Throwable) {
            null
        }
    }
}
