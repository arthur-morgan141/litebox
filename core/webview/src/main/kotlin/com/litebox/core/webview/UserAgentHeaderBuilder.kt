package com.litebox.core.webview

import com.litebox.core.model.CoreWebViewSettings
import com.litebox.core.rustbridge.RustCoreBridge
import uniffi.litebox_core.UserAgentResolution

/** Resolved User-Agent string and Client Hints / Save-Data HTTP headers for a WebView session. */
data class ResolvedWebHeaders(
    val userAgentString: String,
    val requestHeaders: Map<String, String>,
)

/** Builds sanitized `User-Agent` and `Sec-CH-UA*` / `Save-Data` headers via Rust FFI. */
class UserAgentHeaderBuilder(
    private val resolveUserAgent: (chromeMajorVersion: String, settingValue: String?) -> UserAgentResolution =
        RustCoreBridge::resolveUserAgent,
) {
    /** Resolves [ResolvedWebHeaders] from [chromeMajorVersion] and [settings]. */
    fun build(
        chromeMajorVersion: String,
        settings: CoreWebViewSettings,
    ): ResolvedWebHeaders {
        val resolution = resolveUserAgent(chromeMajorVersion, settings.userAgent)
        val headers = buildMap {
            put("Sec-CH-UA-Mobile", resolution.secChUaMobile)
            put("Sec-CH-UA-Platform", resolution.secChUaPlatform)
            put("Sec-CH-UA", resolution.secChUa)
            if (settings.saveData) {
                put("Save-Data", "on")
            }
        }
        return ResolvedWebHeaders(
            userAgentString = resolution.userAgent,
            requestHeaders = headers,
        )
    }
}
