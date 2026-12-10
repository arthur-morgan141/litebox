package com.litebox.feature.browser.reader

import android.graphics.Typeface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.litebox.core.model.ReaderColorTheme
import com.litebox.core.ui.fonts.FontPickerSheet
import com.litebox.core.ui.theme.ReaderColorPalette
import com.litebox.core.ui.theme.ReaderPaletteTokens
import com.litebox.core.ui.theme.toComposeColor
import com.litebox.feature.browser.R
import uniffi.litebox_core.ArticleBlock
import uniffi.litebox_core.ExtractedArticle
import com.litebox.core.ui.R as CoreUiR

/** Full-screen Reader Mode UI rendering [ExtractedArticle] blocks with WCAG AA themes, zoom, and custom fonts. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    state: ReaderUiState,
    onBack: () -> Unit,
    onOpenInWebView: (String) -> Unit,
    onShareUrl: (String, String?) -> Unit,
    onLinkClick: (String) -> Unit,
    onSelectTheme: (ReaderColorTheme) -> Unit,
    onStepZoom: (Int) -> Unit,
    onOpenFontPicker: () -> Unit,
    onDismissFontPicker: () -> Unit,
    onSelectFont: (String?) -> Unit,
    onDownloadBundledFonts: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = ReaderColorPalette.tokensFor(state.colorTheme)
    val backgroundColor = tokens.backgroundArgb.toComposeColor()
    val foregroundColor = tokens.foregroundArgb.toComposeColor()
    val dividerColor = tokens.dividerArgb.toComposeColor()

    val readerFontFamily = remember(state.selectedFontPath) {
        val path = state.selectedFontPath
        if (path.isNullOrBlank()) {
            FontFamily.Default
        } else {
            runCatching {
                FontFamily(Typeface.createFromFile(path))
            }.getOrElse { FontFamily.Default }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(backgroundColor),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = {
                    Text(
                        text = state.article?.title?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.reader_title),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium,
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            painter = painterResource(CoreUiR.drawable.ic_litebox_arrow_back),
                            contentDescription = stringResource(R.string.reader_back),
                        )
                    }
                },
                actions = {
                    if (state.url.isNotBlank()) {
                        IconButton(
                            onClick = { onOpenInWebView(state.url) },
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Icon(
                                painter = painterResource(CoreUiR.drawable.ic_litebox_open_in_browser),
                                contentDescription = stringResource(R.string.reader_open_in_webview),
                            )
                        }
                    }
                    IconButton(
                        onClick = onOpenFontPicker,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            painter = painterResource(CoreUiR.drawable.ic_litebox_font),
                            contentDescription = stringResource(R.string.reader_font_picker),
                        )
                    }
                    if (state.url.isNotBlank()) {
                        IconButton(
                            onClick = { onShareUrl(state.url, state.article?.title) },
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Share,
                                contentDescription = stringResource(R.string.reader_share),
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = backgroundColor,
                    titleContentColor = foregroundColor,
                    navigationIconContentColor = foregroundColor,
                    actionIconContentColor = foregroundColor,
                ),
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                when (state.status) {
                    ReaderLoadStatus.LOADING -> {
                        ReaderLoadingBody(tokens = tokens)
                    }

                    ReaderLoadStatus.INVALID_URL,
                    ReaderLoadStatus.FETCH_OR_EMPTY_ERROR,
                    ReaderLoadStatus.PARSE_ERROR,
                    -> {
                        ReaderErrorBody(
                            status = state.status,
                            url = state.url,
                            tokens = tokens,
                            onOpenInWebView = onOpenInWebView,
                        )
                    }

                    ReaderLoadStatus.READY -> {
                        val article = state.article
                        if (article == null) {
                            ReaderErrorBody(
                                status = ReaderLoadStatus.PARSE_ERROR,
                                url = state.url,
                                tokens = tokens,
                                onOpenInWebView = onOpenInWebView,
                            )
                        } else {
                            ReaderArticleBody(
                                article = article,
                                tokens = tokens,
                                dividerColor = dividerColor,
                                textZoomPercent = state.textZoomPercent,
                                readerFontFamily = readerFontFamily,
                                onLinkClick = onLinkClick,
                            )
                        }
                    }
                }
            }

            ReaderBottomControlBar(
                tokens = tokens,
                dividerColor = dividerColor,
                selectedTheme = state.colorTheme,
                textZoomPercent = state.textZoomPercent,
                onSelectTheme = onSelectTheme,
                onStepZoom = onStepZoom,
                onOpenFontPicker = onOpenFontPicker,
            )
        }

        if (state.showFontPicker) {
            FontPickerSheet(
                fonts = state.installedFonts,
                selectedFontPath = state.selectedFontPath,
                isDownloading = state.isDownloadingFonts,
                allowDownloads = state.allowFontDownload,
                errorMessage = state.fontDownloadError,
                onSelectFont = onSelectFont,
                onDownloadBundledFonts = onDownloadBundledFonts,
                onDismiss = onDismissFontPicker,
            )
        }
    }
}

@Composable
private fun ReaderLoadingBody(tokens: ReaderPaletteTokens) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            CircularProgressIndicator(color = tokens.linkArgb.toComposeColor())
            Text(
                text = stringResource(R.string.reader_loading),
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.foregroundArgb.toComposeColor(),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

@Composable
private fun ReaderErrorBody(
    status: ReaderLoadStatus,
    url: String,
    tokens: ReaderPaletteTokens,
    onOpenInWebView: (String) -> Unit,
) {
    val messageRes = when (status) {
        ReaderLoadStatus.INVALID_URL -> R.string.reader_invalid_url
        ReaderLoadStatus.FETCH_OR_EMPTY_ERROR -> R.string.reader_fetch_error
        ReaderLoadStatus.PARSE_ERROR -> R.string.reader_parse_error
        ReaderLoadStatus.LOADING,
        ReaderLoadStatus.READY,
        -> R.string.reader_parse_error
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 360.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(
                painter = painterResource(CoreUiR.drawable.ic_litebox_warning),
                contentDescription = null,
                tint = tokens.foregroundArgb.toComposeColor(),
                modifier = Modifier.size(36.dp),
            )
            Text(
                text = stringResource(messageRes),
                style = MaterialTheme.typography.bodyLarge,
                color = tokens.foregroundArgb.toComposeColor(),
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (url.isNotBlank() && status != ReaderLoadStatus.INVALID_URL) {
                FilledTonalButton(
                    onClick = { onOpenInWebView(url) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(text = stringResource(R.string.reader_open_in_webview))
                }
            }
        }
    }
}

@Composable
private fun ReaderArticleBody(
    article: ExtractedArticle,
    tokens: ReaderPaletteTokens,
    dividerColor: Color,
    textZoomPercent: Int,
    readerFontFamily: FontFamily,
    onLinkClick: (String) -> Unit,
) {
    val foregroundColor = tokens.foregroundArgb.toComposeColor()
    val zoomScale = textZoomPercent / 100f
    val bodyFontSize = (BASE_BODY_SP * zoomScale).sp
    val bodyLineHeight = bodyFontSize * LINE_HEIGHT_MULTIPLIER

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "reader_header") {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (article.title.isNotBlank()) {
                    val titleSize = (BASE_BODY_SP * HEADING_H1_MULTIPLIER * zoomScale).sp
                    Text(
                        text = article.title,
                        fontFamily = readerFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = titleSize,
                        lineHeight = titleSize * 1.3f,
                        color = foregroundColor,
                        modifier = Modifier.semantics { heading() },
                    )
                }

                val byline = article.byline?.trim()?.takeIf { it.isNotEmpty() }
                if (byline != null) {
                    Text(
                        text = byline,
                        fontFamily = readerFontFamily,
                        style = MaterialTheme.typography.bodyMedium,
                        color = foregroundColor.copy(alpha = 0.8f),
                    )
                }

                if (article.readingTimeMinutes > 0u) {
                    val minutes = article.readingTimeMinutes.toInt()
                    Text(
                        text = pluralStringResource(
                            R.plurals.reading_time_remaining_minutes,
                            minutes,
                            minutes,
                        ),
                        fontFamily = readerFontFamily,
                        style = MaterialTheme.typography.labelLarge,
                        color = foregroundColor.copy(alpha = 0.8f),
                    )
                }

                val bannerUrl = article.bannerImageUrl?.trim()?.takeIf { it.isNotEmpty() }
                if (bannerUrl != null) {
                    AsyncImage(
                        model = bannerUrl,
                        contentDescription = stringResource(R.string.reader_image_description),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                            .padding(top = 4.dp)
                            .clip(RoundedCornerShape(16.dp)),
                    )
                }

                HorizontalDivider(
                    color = dividerColor,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }

        itemsIndexed(
            items = article.blocks,
            key = { index, _ -> index },
        ) { _, block ->
            when (block) {
                is ArticleBlock.Text -> {
                    val level = block.headingLevel.toInt()
                    val multiplier = headingScaleMultiplier(level)
                    val annotated = remember(block.spans, tokens.linkArgb, onLinkClick) {
                        ReaderAnnotatedTextBuilder.build(
                            spans = block.spans,
                            linkColorArgb = tokens.linkArgb,
                            onLinkClick = onLinkClick,
                        )
                    }
                    if (block.isPreformatted) {
                        val codeFontSize = (BASE_CODE_SP * zoomScale).sp
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = tokens.controlSurfaceArgb.toComposeColor(),
                            border = BorderStroke(1.dp, dividerColor),
                        ) {
                            Text(
                                text = annotated,
                                fontFamily = FontFamily.Monospace,
                                fontSize = codeFontSize,
                                lineHeight = codeFontSize * 1.5f,
                                color = tokens.onControlSurfaceArgb.toComposeColor(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(12.dp),
                            )
                        }
                    } else {
                        val blockFontSize = (BASE_BODY_SP * multiplier * zoomScale).sp
                        val isHeading = level in 1..6
                        Text(
                            text = annotated,
                            fontFamily = readerFontFamily,
                            fontWeight = if (isHeading) FontWeight.Bold else FontWeight.Normal,
                            fontSize = blockFontSize,
                            lineHeight = blockFontSize * LINE_HEIGHT_MULTIPLIER,
                            color = foregroundColor,
                            modifier = if (isHeading) {
                                Modifier
                                    .fillMaxWidth()
                                    .semantics { heading() }
                            } else {
                                Modifier.fillMaxWidth()
                            },
                        )
                    }
                }

                is ArticleBlock.ListItem -> {
                    val annotated = remember(block.spans, tokens.linkArgb, onLinkClick) {
                        ReaderAnnotatedTextBuilder.build(
                            spans = block.spans,
                            linkColorArgb = tokens.linkArgb,
                            onLinkClick = onLinkClick,
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 28.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            text = if (block.isOrdered) "${block.ordinal}." else "•",
                            fontFamily = readerFontFamily,
                            fontSize = bodyFontSize,
                            lineHeight = bodyLineHeight,
                            color = foregroundColor,
                            modifier = Modifier.padding(end = 8.dp),
                        )
                        Text(
                            text = annotated,
                            fontFamily = readerFontFamily,
                            fontSize = bodyFontSize,
                            lineHeight = bodyLineHeight,
                            color = foregroundColor,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                is ArticleBlock.Blockquote -> {
                    val annotated = remember(block.spans, tokens.linkArgb, onLinkClick) {
                        ReaderAnnotatedTextBuilder.build(
                            spans = block.spans,
                            linkColorArgb = tokens.linkArgb,
                            onLinkClick = onLinkClick,
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min),
                    ) {
                        Box(
                            modifier = Modifier
                                .width(4.dp)
                                .fillMaxHeight()
                                .background(
                                    color = tokens.linkArgb.toComposeColor(),
                                    shape = RoundedCornerShape(2.dp),
                                ),
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(
                            text = annotated,
                            fontFamily = readerFontFamily,
                            fontStyle = FontStyle.Italic,
                            fontSize = bodyFontSize,
                            lineHeight = bodyLineHeight,
                            color = foregroundColor,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                is ArticleBlock.Image -> {
                    val altText = block.altText?.trim()?.takeIf { it.isNotEmpty() }
                        ?: stringResource(R.string.reader_image_description)
                    AsyncImage(
                        model = block.url,
                        contentDescription = altText,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .clip(RoundedCornerShape(16.dp)),
                    )
                }

                ArticleBlock.Divider -> {
                    HorizontalDivider(color = dividerColor)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReaderBottomControlBar(
    tokens: ReaderPaletteTokens,
    dividerColor: Color,
    selectedTheme: ReaderColorTheme,
    textZoomPercent: Int,
    onSelectTheme: (ReaderColorTheme) -> Unit,
    onStepZoom: (Int) -> Unit,
    onOpenFontPicker: () -> Unit,
) {
    val themeGroupLabel = stringResource(R.string.reader_theme_group)
    val onControlColor = tokens.onControlSurfaceArgb.toComposeColor()

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = tokens.controlSurfaceArgb.toComposeColor(),
        contentColor = onControlColor,
        tonalElevation = 3.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup()
                    .semantics { contentDescription = themeGroupLabel },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (theme in ReaderColorTheme.entries) {
                    val themeTokens = ReaderColorPalette.tokensFor(theme)
                    val isSelected = theme == selectedTheme
                    val chipShape = RoundedCornerShape(12.dp)
                    val border = if (isSelected) {
                        BorderStroke(2.dp, themeTokens.linkArgb.toComposeColor())
                    } else {
                        BorderStroke(1.dp, dividerColor)
                    }

                    Surface(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .widthIn(min = 72.dp)
                            .clip(chipShape)
                            .selectable(
                                selected = isSelected,
                                role = Role.RadioButton,
                                onClick = { onSelectTheme(theme) },
                            )
                            .semantics { selected = isSelected },
                        shape = chipShape,
                        color = themeTokens.backgroundArgb.toComposeColor(),
                        contentColor = themeTokens.foregroundArgb.toComposeColor(),
                        border = border,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            if (isSelected) {
                                Icon(
                                    painter = painterResource(CoreUiR.drawable.ic_litebox_check),
                                    contentDescription = null,
                                    tint = themeTokens.linkArgb.toComposeColor(),
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                            }
                            Text(
                                text = stringResource(themeTokens.labelRes),
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val zoomButtonColors = ButtonDefaults.outlinedButtonColors(
                        contentColor = onControlColor,
                        disabledContentColor = onControlColor.copy(alpha = 0.38f),
                    )
                    val decreaseDescription = stringResource(R.string.reader_text_zoom_decrease)
                    OutlinedButton(
                        onClick = { onStepZoom(-ReaderViewModel.TEXT_ZOOM_STEP_PERCENT) },
                        enabled = textZoomPercent > ReaderViewModel.MIN_TEXT_ZOOM_PERCENT,
                        colors = zoomButtonColors,
                        border = BorderStroke(1.dp, dividerColor),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        modifier = Modifier
                            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            .semantics { contentDescription = decreaseDescription },
                    ) {
                        Text(
                            text = "-",
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }

                    Text(
                        text = stringResource(R.string.reader_text_zoom_percent, textZoomPercent),
                        color = onControlColor,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier
                            .padding(horizontal = 6.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )

                    val increaseDescription = stringResource(R.string.reader_text_zoom_increase)
                    OutlinedButton(
                        onClick = { onStepZoom(ReaderViewModel.TEXT_ZOOM_STEP_PERCENT) },
                        enabled = textZoomPercent < ReaderViewModel.MAX_TEXT_ZOOM_PERCENT,
                        colors = zoomButtonColors,
                        border = BorderStroke(1.dp, dividerColor),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        modifier = Modifier
                            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            .semantics { contentDescription = increaseDescription },
                    ) {
                        Text(
                            text = "+",
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }

                OutlinedButton(
                    onClick = onOpenFontPicker,
                    border = BorderStroke(1.dp, dividerColor),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Icon(
                        painter = painterResource(CoreUiR.drawable.ic_litebox_font),
                        contentDescription = null,
                        tint = onControlColor,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(CoreUiR.string.choose_font),
                        color = onControlColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private fun headingScaleMultiplier(headingLevel: Int): Float = when (headingLevel) {
    1 -> HEADING_H1_MULTIPLIER
    2 -> HEADING_H2_MULTIPLIER
    3 -> HEADING_H3_MULTIPLIER
    4 -> HEADING_H4_MULTIPLIER
    5 -> HEADING_H5_MULTIPLIER
    6 -> HEADING_H6_MULTIPLIER
    else -> 1.0f
}

private const val BASE_BODY_SP = 16f
private const val BASE_CODE_SP = 14f
private const val LINE_HEIGHT_MULTIPLIER = 1.75f
private const val HEADING_H1_MULTIPLIER = 1.6f
private const val HEADING_H2_MULTIPLIER = 1.4f
private const val HEADING_H3_MULTIPLIER = 1.25f
private const val HEADING_H4_MULTIPLIER = 1.15f
private const val HEADING_H5_MULTIPLIER = 1.05f
private const val HEADING_H6_MULTIPLIER = 1.0f
