package com.litebox.core.ui.fonts

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

class FontDiskStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun listInstalledFonts_filtersExtensionsSizeAndSortsDisplayNames() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = tempFolder.newFolder("files")
        val fontsDir = File(filesDir, "fonts").apply { mkdirs() }

        val lora = File(fontsDir, "Lora_Bold.otf").apply { writeBytes(byteArrayOf(0x4F, 0x54, 0x54, 0x4F)) }
        val inter = File(fontsDir, "Inter-Regular.ttf").apply { writeBytes(byteArrayOf(0x00, 0x01, 0x00, 0x00)) }
        File(fontsDir, "empty.ttf").apply { createNewFile() }
        File(fontsDir, "readme.txt").apply { writeText("not a font") }
        File(fontsDir, "huge.ttf").apply {
            RandomAccessFile(this, "rw").use { it.setLength(FontDiskStore.MAX_FONT_BYTES + 1L) }
        }
        File(fontsDir, "nested").mkdirs()

        val installed = FontDiskStore.listInstalledFonts(filesDir, dispatcher)

        assertEquals(
            listOf(
                InstalledFont(
                    fileName = "Inter-Regular.ttf",
                    displayName = "Inter Regular",
                    canonicalPath = inter.canonicalPath,
                ),
                InstalledFont(
                    fileName = "Lora_Bold.otf",
                    displayName = "Lora Bold",
                    canonicalPath = lora.canonicalPath,
                ),
            ),
            installed,
        )
    }

    @Test
    fun resolveValidFontFileOrNull_traversalOutsideFontsOrMissing_returnsNull() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val rootDir = tempFolder.newFolder("app")
        val filesDir = File(rootDir, "files").apply { mkdirs() }
        val fontsDir = File(filesDir, "fonts").apply { mkdirs() }

        val validFont = File(fontsDir, "Roboto-Regular.ttf").apply {
            writeBytes(byteArrayOf(0x00, 0x01, 0x00, 0x00))
        }
        val outsideRootFont = File(rootDir, "secrets.ttf").apply {
            writeBytes(byteArrayOf(0x00, 0x01))
        }
        val outsideFilesFont = File(filesDir, "sibling.ttf").apply {
            writeBytes(byteArrayOf(0x00, 0x01))
        }
        val wrongExtension = File(fontsDir, "index.json").apply {
            writeText("{}")
        }
        val emptyFont = File(fontsDir, "empty.otf").apply {
            createNewFile()
        }

        assertEquals(
            validFont.canonicalFile,
            FontDiskStore.resolveValidFontFileOrNull(filesDir, validFont.canonicalPath, dispatcher),
        )
        assertNull(FontDiskStore.resolveValidFontFileOrNull(filesDir, null, dispatcher))
        assertNull(FontDiskStore.resolveValidFontFileOrNull(filesDir, "   ", dispatcher))
        assertNull(FontDiskStore.resolveValidFontFileOrNull(filesDir, "../secrets.ttf", dispatcher))
        assertNull(
            FontDiskStore.resolveValidFontFileOrNull(
                filesDir,
                File(fontsDir, "../sibling.ttf").path,
                dispatcher,
            ),
        )
        assertNull(FontDiskStore.resolveValidFontFileOrNull(filesDir, outsideRootFont.canonicalPath, dispatcher))
        assertNull(FontDiskStore.resolveValidFontFileOrNull(filesDir, outsideFilesFont.canonicalPath, dispatcher))
        assertNull(FontDiskStore.resolveValidFontFileOrNull(filesDir, wrongExtension.canonicalPath, dispatcher))
        assertNull(FontDiskStore.resolveValidFontFileOrNull(filesDir, emptyFont.canonicalPath, dispatcher))

        validFont.delete()
        assertNull(FontDiskStore.resolveValidFontFileOrNull(filesDir, validFont.canonicalPath, dispatcher))
    }
}
