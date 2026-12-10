package com.litebox.core.prefs

/** Canonical `prefs.db` preference keys, throttle builders, and sync constants. */
object PrefsKeys {
    const val FEED_NOTIFICATIONS_ENABLED: String = "feed_notifications_enabled"
    const val NOTIFICATIONS_SYNC_FREQUENCY_SEC: String = "notifications_sync_frequency_sec"
    const val OPEN_AFTER_DOWNLOADING: String = "open_after_downloading"
    const val CREATE_HOME_SCREEN_ICONS: String = "create_home_screen_icons"
    const val GESTURES_ENABLED: String = "gestures_enabled"
    const val TOOLBAR_POSITION: String = "toolbar_position"
    const val TRACKING_PROTECTION_ENABLED: String = "tracking_protection_enabled"
    const val SEARCH_QUERY_URL: String = "search_query_url"
    const val TRACKING_URLS_REMOVED_COUNT: String = "tracking_urls_removed_count"
    const val DARK_MODE: String = "dark_mode"
    const val READER_TEXT_ZOOM_PERCENT: String = "reader_text_zoom_percent"
    const val READER_COLOR: String = "reader_color"
    const val READER_FONT_FILE: String = "reader_font_file"
    const val LITE_APPS_VIEW: String = "lite_apps_view"
    const val LITE_APPS_SORT_ORDER: String = "lite_apps_sort_order"
    const val USERSCRIPTS_VISIBLE: String = "userscripts_visible"
    const val CONTENT_BLOCKER_LAST_FETCHED_MS: String = "content_blocker_last_fetched_ms"
    const val USER_AGENT_PRESETS_LAST_SYNCED_MS: String = "user_agent_presets_last_synced_ms"
    const val INSTALLED_VERSION: String = "installed_version"
    const val TERMS_OF_USE_AGREED_MS: String = "terms_of_use_agreed_ms"
    const val TIMES_LAUNCHED: String = "times_launched"

    const val SSL_OVERRIDES_V1: String = "ssl_overrides_v1"

    const val CUSTOM_CONTENT_BLOCKERS_URL: String = "custom_content_blockers_url"
    const val CUSTOM_USER_AGENTS_URL: String = "custom_user_agents_url"
    const val CUSTOM_OAUTH_HOSTS_URL: String = "custom_oauth_hosts_url"
    const val CUSTOM_LITEAPPS_LIBRARY_URL: String = "custom_liteapps_library_url"
    const val CUSTOM_USERSCRIPTS_LIBRARY_URL: String = "custom_userscripts_library_url"

    const val THROTTLE_PREFIX: String = "throttle."
    const val THROTTLE_TOOLTIPS: String = "tooltips"
    const val THROTTLE_ANDROID_OS_UPDATE_AVAILABLE: String = "android_os_update_available"
    const val THROTTLE_POST_NOTIFICATIONS: String = "post_notifications"
    const val THROTTLE_WEBVIEW_TOO_OLD: String = "web_view_too_old"
    const val THROTTLE_WEBVIEW_ALERTS: String = "webview_alerts"
    const val THROTTLE_HERE_TO_HELP: String = "here_to_help"
    const val THROTTLE_SANDBOXES: String = "sandboxes"
    const val THROTTLE_SET_AS_DEFAULT_BROWSER: String = "set_as_default_browser"
    const val THROTTLE_DONTKILLMYAPP: String = "dontkillmyapp"

    const val DEFAULT_NOTIFICATIONS_SYNC_FREQUENCY_SEC: Long = 10_800L
    const val DEFAULT_SEARCH_QUERY_URL: String = "https://google.com/search?q="
    const val DEFAULT_READER_TEXT_ZOOM_PERCENT: Long = 100L

    /** Valid periodic sync intervals in seconds (`-1L` disables periodic sync). */
    val VALID_SYNC_FREQUENCIES_SEC: List<Long> = listOf(
        900L,
        1_800L,
        3_600L,
        10_800L,
        21_600L,
        86_400L,
        604_800L,
        -1L,
    )

    /** Returns the prefix covering all throttle keys for [id]. */
    fun throttlePrefix(id: String): String = "${THROTTLE_PREFIX}$id."

    /** Returns the disabled-by-user key for throttle [id]. */
    fun throttleDisabledByUserKey(id: String): String = "${THROTTLE_PREFIX}$id.disabled_by_user"

    /** Returns the occurrence count key for throttle [id]. */
    fun throttleCountKey(id: String): String = "${THROTTLE_PREFIX}$id.count"

    /** Returns the last-execution timestamp key for throttle [id]. */
    fun throttleLastExecutionMsKey(id: String): String = "${THROTTLE_PREFIX}$id.last_execution_ms"
}
