package com.litebox.core.webview

import com.litebox.core.webview.bridge.BlobDownloaderBridge
import com.litebox.core.webview.bridge.BlobMediaStoreWriter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.litebox_core.sanitizeFilename
import java.io.IOException
import java.util.Base64

@OptIn(ExperimentalCoroutinesApi::class)
class BlobDownloaderBridgeTest {
    @Test
    fun onReceiveBlobContents_nonBlobUrlOrInvalidData_rejectsWithoutWriting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var writerInvocations = 0
        val writer = object : BlobMediaStoreWriter {
            override suspend fun writeToDownloads(decoded: DecodedDataUri): Result<String> {
                writerInvocations++
                return Result.success("content://media/external/downloads/1")
            }
        }
        val savedCallbacks = mutableListOf<Triple<String, String, String>>()
        val completionEvents = mutableListOf<DownloadCompletionEvent>()

        val bridge = BlobDownloaderBridge(
            scope = this,
            mediaStoreWriter = writer,
            sanitizeFilename = ::sanitizeFilename,
            clock = { 1_765_180_800_000L },
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            onBlobSaved = { filename, mimeType, uri ->
                savedCallbacks += Triple(filename, mimeType, uri)
            },
            onCompleted = { completionEvents += it },
        )

        bridge.onReceiveBlobContents(
            url = "https://example.com/not-a-blob",
            contentsBase64 = "data:image/png;base64,iVBORw0KGgo=",
        )
        bridge.onReceiveBlobContents(
            url = "blob:https://example.com/invalid-payload",
            contentsBase64 = "not-a-data-uri",
        )
        bridge.onReceiveBlobContents(
            url = null,
            contentsBase64 = "data:image/png;base64,iVBORw0KGgo=",
        )
        bridge.onReceiveBlobContents(
            url = "blob:https://example.com/missing-payload",
            contentsBase64 = null,
        )
        advanceUntilIdle()

        assertEquals(0, writerInvocations)
        assertTrue(savedCallbacks.isEmpty())
        assertEquals(4, completionEvents.size)
        completionEvents.forEach { event ->
            assertEquals(DownloadScheme.BLOB, event.scheme)
            assertFalse(event.success)
            assertNull(event.contentUriString)
            assertTrue(!event.errorMessage.isNullOrBlank())
        }

        val failingWriter = object : BlobMediaStoreWriter {
            override suspend fun writeToDownloads(decoded: DecodedDataUri): Result<String> =
                Result.failure(IOException("MediaStore insert failed"))
        }
        val failingEvents = mutableListOf<DownloadCompletionEvent>()
        val failingBridge = BlobDownloaderBridge(
            scope = this,
            mediaStoreWriter = failingWriter,
            sanitizeFilename = ::sanitizeFilename,
            clock = { 1_765_180_800_000L },
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            onBlobSaved = { _, _, _ -> error("onBlobSaved must not run when MediaStore write fails") },
            onCompleted = { failingEvents += it },
        )

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val dataUri = "data:image/png;base64,${Base64.getEncoder().encodeToString(pngBytes)}"
        failingBridge.onReceiveBlobContents("blob:https://example.com/disk-full", dataUri)
        advanceUntilIdle()

        assertEquals(1, failingEvents.size)
        assertFalse(failingEvents.single().success)
        assertNull(failingEvents.single().contentUriString)
        assertTrue(failingEvents.single().filename.endsWith(".png"))
    }

    @Test
    fun onReceiveBlobContents_validBlobAndBase64Png_writesViaWriterAndEmitsSuccess() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val dataUri = "data:image/png;base64,${Base64.getEncoder().encodeToString(pngBytes)}"
        val writtenPayloads = mutableListOf<DecodedDataUri>()
        val writer = object : BlobMediaStoreWriter {
            override suspend fun writeToDownloads(decoded: DecodedDataUri): Result<String> {
                writtenPayloads += decoded
                return Result.success("content://media/external/downloads/42")
            }
        }
        val savedCallbacks = mutableListOf<Triple<String, String, String>>()
        val completionEvents = mutableListOf<DownloadCompletionEvent>()

        val bridge = BlobDownloaderBridge(
            scope = this,
            mediaStoreWriter = writer,
            sanitizeFilename = ::sanitizeFilename,
            clock = { 1_765_180_800_000L },
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            onBlobSaved = { filename, mimeType, uri ->
                savedCallbacks += Triple(filename, mimeType, uri)
            },
            onCompleted = { completionEvents += it },
        )

        bridge.onReceiveBlobContents(
            url = "blob:https://example.com/550e8400-e29b-41d4-a716-446655440000",
            contentsBase64 = dataUri,
        )
        advanceUntilIdle()

        assertEquals(1, writtenPayloads.size)
        val written = writtenPayloads.single()
        assertArrayEquals(pngBytes, written.bytes)
        assertEquals("image/png", written.mimeType)
        assertTrue(written.suggestedFilename.startsWith("LiteBox-"))
        assertTrue(written.suggestedFilename.endsWith(".png"))

        assertEquals(1, savedCallbacks.size)
        assertEquals(
            Triple(written.suggestedFilename, "image/png", "content://media/external/downloads/42"),
            savedCallbacks.single(),
        )

        assertEquals(1, completionEvents.size)
        val completed = completionEvents.single()
        assertEquals(DownloadScheme.BLOB, completed.scheme)
        assertEquals(written.suggestedFilename, completed.filename)
        assertEquals("image/png", completed.mimeType)
        assertEquals("content://media/external/downloads/42", completed.contentUriString)
        assertNull(completed.downloadManagerId)
        assertTrue(completed.success)
        assertNull(completed.errorMessage)
    }
}
