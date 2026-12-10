package com.litebox.core.ui.icons

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import com.litebox.core.model.ColorContrast
import com.litebox.core.model.SandboxPalette
import com.litebox.core.ui.theme.toComposeColor
import java.io.File

/**
 * Circular Lite-App icon avatar loaded via Coil 3 when [iconFile] is present,
 * falling back to an inline monogram circle on missing or failed image loads.
 */
@Composable
fun LiteAppIconAvatar(
    name: String,
    themeColorHex: String?,
    iconFile: File?,
    size: Dp = 48.dp,
    modifier: Modifier = Modifier,
    iconVersion: Long = 0L,
) {
    var loadFailed by remember(iconFile, iconVersion) { mutableStateOf(false) }

    if (iconFile != null && !loadFailed) {
        val platformContext = LocalPlatformContext.current
        val request = remember(platformContext, iconFile, iconVersion) {
            ImageRequest.Builder(platformContext)
                .data(iconFile)
                .apply {
                    if (iconVersion > 0L) {
                        val versionKey = "${iconFile.path}:$iconVersion"
                        memoryCacheKey(versionKey)
                        diskCacheKey(versionKey)
                    }
                }
                .build()
        }
        AsyncImage(
            model = request,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            onError = { loadFailed = true },
            modifier = modifier
                .size(size)
                .clip(CircleShape),
        )
    } else {
        val backgroundArgb = remember(themeColorHex) {
            SandboxPalette.parseThemeColorOrDefault(themeColorHex)
        }
        val inkColor = remember(backgroundArgb) {
            ColorContrast.pickHigherContrastForeground(backgroundArgb).toComposeColor()
        }
        val letter = remember(name) { MonogramBitmapRenderer.monogramCharacter(name) }
        val fontSize = with(LocalDensity.current) { (size * 0.48f).toSp() }

        Box(
            modifier = modifier
                .size(size)
                .clip(CircleShape)
                .background(backgroundArgb.toComposeColor())
                .clearAndSetSemantics {},
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = letter,
                color = inkColor,
                fontSize = fontSize,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}
