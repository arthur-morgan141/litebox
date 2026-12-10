package com.litebox.core.ui.fonts

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Metadata for a custom `.ttf` / `.otf` font installed under `<filesDir>/fonts/`. */
@Immutable
data class InstalledFont(
    val fileName: String,
    val displayName: String,
    val canonicalPath: String,
)

/** Path-hardened disk reader for Reader Mode custom fonts stored under `<filesDir>/fonts/`. */
object FontDiskStore {
    const val MAX_FONT_BYTES: Long = 16L * 1024L * 1024L
    private const val FONTS_DIR_NAME: String = "fonts"
    private val SUPPORTED_EXTENSIONS: Set<String> = setOf("ttf", "otf")
    private val MULTI_SPACE_REGEX: Regex = Regex("\\s+")

    /** Formats a font file name by stripping its `.ttf`/`.otf` extension and normalizing `-`/`_` to spaces. */
    fun formatDisplayName(fileName: String): String {
        val baseName = fileName.substringBeforeLast('.', missingDelimiterValue = fileName)
        return baseName
            .replace('-', ' ')
            .replace('_', ' ')
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
            .ifEmpty { fileName }
    }

    /** Lists valid `.ttf`/`.otf` fonts (`1..16 MiB`) inside `<filesDir>/fonts/`, sorted by display name. */
    suspend fun listInstalledFonts(
        filesDir: File,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): List<InstalledFont> = withContext(ioDispatcher) {
        val fontsDir = try {
            File(filesDir, FONTS_DIR_NAME).canonicalFile
        } catch (_: IOException) {
            return@withContext emptyList()
        }
        if (!fontsDir.isDirectory) return@withContext emptyList()

        val entries = fontsDir.listFiles() ?: return@withContext emptyList()
        entries
            .mapNotNull { entry ->
                val canonical = try {
                    entry.canonicalFile
                } catch (_: IOException) {
                    return@mapNotNull null
                }
                if (!isValidFontFile(fontsDir, canonical)) return@mapNotNull null
                InstalledFont(
                    fileName = canonical.name,
                    displayName = formatDisplayName(canonical.name),
                    canonicalPath = canonical.path,
                )
            }
            .sortedWith(
                compareBy<InstalledFont> { it.displayName.lowercase() }
                    .thenBy { it.fileName.lowercase() },
            )
    }

    /**
     * Resolves [storedPath] to a canonical `.ttf`/`.otf` file inside `<filesDir>/fonts/`,
     * returning `null` if blank, missing, oversized, wrong extension, or escaping `fonts/`.
     */
    suspend fun resolveValidFontFileOrNull(
        filesDir: File,
        storedPath: String?,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): File? {
        val trimmed = storedPath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return withContext(ioDispatcher) {
            try {
                val fontsDir = File(filesDir, FONTS_DIR_NAME).canonicalFile
                val candidate = File(trimmed).canonicalFile
                if (!isValidFontFile(fontsDir, candidate)) return@withContext null
                candidate
            } catch (_: IOException) {
                null
            }
        }
    }

    private fun isValidFontFile(canonicalFontsDir: File, canonicalFile: File): Boolean {
        if (canonicalFile.parentFile != canonicalFontsDir) return false
        if (!canonicalFile.isFile) return false
        if (canonicalFile.extension.lowercase() !in SUPPORTED_EXTENSIONS) return false
        return canonicalFile.length() in 1L..MAX_FONT_BYTES
    }
}
