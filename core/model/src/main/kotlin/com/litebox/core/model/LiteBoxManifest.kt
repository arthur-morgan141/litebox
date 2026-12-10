package com.litebox.core.model

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Icon entry inside a `.litebox` archive `manifest.json`. */
@Serializable
data class ManifestIcon(
    val src: String? = null,
    val sizes: String? = null,
    val type: String? = null,
)

/** Role-bound endpoint entry serialized inside a `.litebox` archive `manifest.json`. */
@Serializable
data class ManifestEndpoint(
    val name: String? = null,
    val url: String? = null,
    val key: String? = null,
    val enabled: Boolean? = null,
    @SerialName("display_order")
    val displayOrder: Int? = null,
    val selector: String? = null,
)

/** Portable `.litebox` backup manifest schema supporting versions 3 through 5. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class LiteBoxManifest(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    @SerialName("manifest_version")
    val manifestVersion: Int = CURRENT_MANIFEST_VERSION,
    val key: String? = null,
    val name: String? = null,
    @SerialName("start_url")
    val startUrl: String? = null,
    val sandbox: String? = null,
    @SerialName("theme_color")
    val themeColor: String? = null,
    @SerialName("display_order")
    val displayOrder: Int? = null,
    val icons: List<ManifestIcon> = emptyList(),
    val tags: List<String> = emptyList(),
    val display: String? = null,
    @SerialName("user_scripts")
    val userScripts: Set<UserScriptRef> = emptySet(),
    val settings: CoreWebViewSettings = CoreWebViewSettings(),
    val permissions: Permissions = Permissions(),
    val bookmarks: List<ManifestEndpoint> = emptyList(),
    val feeds: List<ManifestEndpoint> = emptyList(),
    val monitors: List<ManifestEndpoint> = emptyList(),
    val search: List<ManifestEndpoint> = emptyList(),
    val share: List<ManifestEndpoint> = emptyList(),
) {
    /** Supported `.litebox` manifest format constants. */
    companion object {
        const val MIN_SUPPORTED_VERSION: Int = 3
        const val CURRENT_MANIFEST_VERSION: Int = 5
    }
}
