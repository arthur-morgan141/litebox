package com.litebox.feature.browser.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.litebox.feature.browser.R

/** Linear page-load progress indicator with polite TalkBack live-region announcements. */
@Composable
fun BrowserProgressBar(
    progress: Int,
    isVisible: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!isVisible) return

    val clamped = progress.coerceIn(0, 100)
    val progressLabel = stringResource(R.string.browser_loading_progress, clamped)

    LinearProgressIndicator(
        progress = { clamped / 100f },
        modifier = modifier
            .fillMaxWidth()
            .height(4.dp)
            .semantics {
                contentDescription = progressLabel
                liveRegion = LiveRegionMode.Polite
            },
    )
}
