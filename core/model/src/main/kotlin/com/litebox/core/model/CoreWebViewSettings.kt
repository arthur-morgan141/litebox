package com.litebox.core.model

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

/** Page day/night appearance mode for a Lite-App or global browser defaults. */
@Serializable
enum class DayNightMode {
    @SerialName("day")
    DAY,

    @SerialName("night")
    NIGHT,

    @SerialName("system")
    SYSTEM,
}

/** Policy controlling whether external links open inside the Lite-App or external browser. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
enum class OpenLinksMode {
    @SerialName("in_app")
    @JsonNames("")
    IN_APP,

    @SerialName("browser")
    BROWSER,
}

/** Per-Lite-App and global browser WebView configuration matching the 16-field storage schema. */
@Serializable
data class CoreWebViewSettings(
    @SerialName("day_night_mode")
    val dayNightMode: DayNightMode = DayNightMode.SYSTEM,
    @SerialName("allow_darkening")
    val allowDarkening: Boolean = true,
    @SerialName("load_images")
    val loadImages: Boolean = true,
    @SerialName("user_agent")
    val userAgent: String = USER_AGENT_MOBILE,
    @SerialName("text_zoom")
    val textZoom: Int = 100,
    @SerialName("save_data")
    val saveData: Boolean = false,
    @SerialName("javascript")
    val javascript: Boolean = true,
    @SerialName("block_malware")
    val blockMalware: Boolean = true,
    @SerialName("block_popups")
    val blockPopups: Boolean = false,
    @SerialName("block_third_party_cookies")
    val blockThirdPartyCookies: Boolean = false,
    @SerialName("allow_app_launches")
    val allowAppLaunches: Boolean = true,
    @SerialName("allow_app_installs")
    val allowAppInstalls: Boolean = true,
    @SerialName("full_screen")
    val fullScreen: Boolean = false,
    @SerialName("frameless")
    val frameless: Boolean = false,
    @SerialName("pull_to_refresh")
    val pullToRefresh: Boolean = false,
    @SerialName("open_links")
    val openLinks: OpenLinksMode = OpenLinksMode.IN_APP,
) {
    /** Built-in User-Agent profile sentinel strings. */
    companion object {
        const val USER_AGENT_MOBILE: String = "mobile"
        const val USER_AGENT_DESKTOP: String = "desktop"
    }
}
