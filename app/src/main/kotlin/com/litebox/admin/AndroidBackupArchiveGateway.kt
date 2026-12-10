package com.litebox.admin

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.litebox.feature.admin.BackupArchiveGateway
import com.litebox.feature.admin.BatchWriteReport
import com.litebox.feature.admin.NamedArchivePayload
import com.litebox.feature.admin.ReadArchiveEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.coroutineContext

/**
 * Android [BackupArchiveGateway] handling single/batch `.litebox` SAF writes via `ContentResolver`
 * and built-in [DocumentsContract], plus bounded (`<= MAX_BACKUP_ARCHIVE_BYTES`) multi-URI reads.
 */
class AndroidBackupArchiveGateway(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : BackupArchiveGateway {
    private val appContext: Context = context.applicationContext ?: context

    override suspend fun writeSingleArchiveToUri(
        uriString: String,
        payloadBytes: ByteArray,
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            validateArchivePayloadBounds(payloadBytes)
            val uri = AndroidUserScriptTransferGateway.parseAllowedContentUri(uriString)
                ?: return@withContext Result.failure(
                    IllegalArgumentException("Backup destination URI must use content://"),
                )
            openTruncatingOutputStream(appContext.contentResolver, uri).use { stream ->
                stream.write(payloadBytes)
                stream.flush()
            }
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun writeBatchArchivesToTree(
        treeUriString: String,
        archives: List<NamedArchivePayload>,
    ): Result<BatchWriteReport> = withContext(ioDispatcher) {
        try {
            if (archives.isEmpty()) {
                return@withContext Result.success(BatchWriteReport(writtenCount = 0, failedNames = emptyList()))
            }
            val treeUri = AndroidUserScriptTransferGateway.parseAllowedContentUri(treeUriString)
                ?: return@withContext Result.failure(
                    IllegalArgumentException("Backup directory URI must use content://"),
                )
            val resolver = appContext.contentResolver
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)

            var writtenCount = 0
            val failedNames = mutableListOf<String>()

            for (archive in archives) {
                coroutineContext.ensureActive()
                if (archive.bytes.isEmpty() || archive.bytes.size.toLong() > MAX_BACKUP_ARCHIVE_BYTES) {
                    failedNames += archive.suggestedFileName
                    continue
                }
                var createdUri: Uri? = null
                try {
                    createdUri = DocumentsContract.createDocument(
                        resolver,
                        parentDocUri,
                        BACKUP_ARCHIVE_MIME_TYPE,
                        archive.suggestedFileName,
                    )
                    if (createdUri == null || !isAllowedContentUri(createdUri)) {
                        failedNames += archive.suggestedFileName
                        continue
                    }
                    openTruncatingOutputStream(resolver, createdUri).use { stream ->
                        stream.write(archive.bytes)
                        stream.flush()
                    }
                    writtenCount++
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    createdUri?.let { orphan ->
                        runCatching { DocumentsContract.deleteDocument(resolver, orphan) }
                    }
                    failedNames += archive.suggestedFileName
                }
            }

            Result.success(
                BatchWriteReport(
                    writtenCount = writtenCount,
                    failedNames = failedNames,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun readArchivesFromUris(uriStrings: List<String>): Result<List<ReadArchiveEntry>> =
        withContext(ioDispatcher) {
            if (uriStrings.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("No backup archive URIs selected"))
            }
            val resolver = appContext.contentResolver
            val entries = ArrayList<ReadArchiveEntry>(uriStrings.size)
            var readableCount = 0
            var lastError: Throwable? = null

            try {
                for ((index, uriString) in uriStrings.withIndex()) {
                    coroutineContext.ensureActive()
                    val fallbackName = "backup-${index + 1}.litebox"
                    val uri = AndroidUserScriptTransferGateway.parseAllowedContentUri(uriString)
                    if (uri == null) {
                        lastError = IllegalArgumentException("Backup URI must use content://")
                        entries += ReadArchiveEntry(displayName = fallbackName, bytes = ByteArray(0))
                        continue
                    }

                    val displayName = AndroidUserScriptTransferGateway.queryDisplayName(resolver, uri)
                        ?: uri.lastPathSegment?.trim()?.takeIf { it.isNotEmpty() }
                        ?: fallbackName

                    try {
                        val bytes = resolver.openInputStream(uri)?.use { stream ->
                            readBoundedArchiveBytes(stream)
                        } ?: throw FileNotFoundException("Unable to open backup URI: $uri")
                        entries += ReadArchiveEntry(displayName = displayName, bytes = bytes)
                        readableCount++
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        lastError = t
                        // Preserve failed displayName as a 0-byte entry when mixed with readable archives so
                        // BackupRestoreViewModel surfaces it under skippedFileNames/failedNames.
                        entries += ReadArchiveEntry(displayName = displayName, bytes = ByteArray(0))
                    }
                }

                if (readableCount == 0) {
                    entries.forEach { it.bytes.fill(0) }
                    return@withContext Result.failure(
                        lastError ?: IOException("Unable to read selected backup archives"),
                    )
                }
                Result.success(entries)
            } catch (ce: CancellationException) {
                entries.forEach { it.bytes.fill(0) }
                throw ce
            }
        }

    private fun validateArchivePayloadBounds(payloadBytes: ByteArray) {
        if (payloadBytes.isEmpty() || payloadBytes.size.toLong() > MAX_BACKUP_ARCHIVE_BYTES) {
            throw IllegalArgumentException(
                "Backup archive size ${payloadBytes.size} is outside 1..$MAX_BACKUP_ARCHIVE_BYTES bytes",
            )
        }
    }

    private fun openTruncatingOutputStream(resolver: ContentResolver, uri: Uri): OutputStream {
        val stream = try {
            resolver.openOutputStream(uri, "wt") ?: resolver.openOutputStream(uri, "w")
        } catch (_: IllegalArgumentException) {
            resolver.openOutputStream(uri, "w")
        } catch (_: FileNotFoundException) {
            resolver.openOutputStream(uri, "w")
        } catch (_: UnsupportedOperationException) {
            resolver.openOutputStream(uri, "w")
        }
        return stream ?: throw FileNotFoundException("Unable to open output stream for $uri")
    }

    internal companion object {
        const val MAX_BACKUP_ARCHIVE_BYTES: Long = 16_777_268L
        private const val BACKUP_ARCHIVE_MIME_TYPE: String = "application/octet-stream"

        /** Returns `true` only when [uri] uses the `content://` scheme. */
        internal fun isAllowedContentUri(uri: Uri?): Boolean =
            AndroidUserScriptTransferGateway.isAllowedContentUri(uri)

        /** Pure-JVM check enforcing `content://` scheme, non-blank authority prefix, and no control characters. */
        internal fun isAllowedContentUriString(uriString: String?): Boolean =
            AndroidUserScriptTransferGateway.isAllowedContentUriString(uriString)

        /** Reads at most [maxBytes] (default `16_777_268` bytes) from [input], rejecting empty or oversized streams. */
        internal fun readBoundedArchiveBytes(
            input: InputStream,
            maxBytes: Long = MAX_BACKUP_ARCHIVE_BYTES,
        ): ByteArray = AndroidUserScriptTransferGateway.readBoundedBytes(
            input = input,
            maxBytes = maxBytes,
            emptyMessage = "Backup archive file is empty",
            oversizedMessage = "Backup archive exceeds $maxBytes bytes",
        )
    }
}
