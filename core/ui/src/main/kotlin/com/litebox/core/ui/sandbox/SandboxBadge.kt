package com.litebox.core.ui.sandbox

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.litebox.core.model.ColorContrast
import com.litebox.core.model.Sandbox
import com.litebox.core.ui.theme.toComposeColor

internal const val PURE_BLACK_INK_ARGB: Int = 0xFF000000.toInt()

/** Selects pure-white or pure-black foreground ink so all 20 colored sandboxes meet WCAG AA >= 4.5:1. */
internal fun pickBadgeContentColorArgb(backgroundArgb: Int): Int =
    ColorContrast.pickHigherContrastForeground(
        backgroundArgb = backgroundArgb,
        lightCandidateArgb = ColorContrast.LIGHT_INK_ARGB,
        darkCandidateArgb = PURE_BLACK_INK_ARGB,
    )

/** Compact pill badge pairing a sandbox icon and text label with WCAG-contrasted foreground ink. */
@Composable
fun SandboxBadge(
    sandbox: Sandbox,
    customLabel: String? = null,
    modifier: Modifier = Modifier,
) {
    val info = SandboxUiMeta.infoFor(sandbox)
    val label = customLabel?.takeIf { it.isNotBlank() } ?: stringResource(info.labelRes)
    val containerColor = when {
        info.colorArgb != null -> info.colorArgb.toComposeColor()
        sandbox == Sandbox.INCOGNITO -> MaterialTheme.colorScheme.inverseSurface
        else -> MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = pickBadgeContentColorArgb(containerColor.toArgb()).toComposeColor()

    Surface(
        modifier = modifier
            .heightIn(min = 24.dp)
            .semantics(mergeDescendants = true) {},
        shape = RoundedCornerShape(50),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(info.iconRes),
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(14.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
