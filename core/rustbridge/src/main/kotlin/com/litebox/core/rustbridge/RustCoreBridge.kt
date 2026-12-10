package com.litebox.core.rustbridge

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.litebox_core.ArchiveExtractOptions
import uniffi.litebox_core.CleanedUrlResult
import uniffi.litebox_core.ContentBlockerEngine
import uniffi.litebox_core.ExtractedArticle
import uniffi.litebox_core.ExtractedLiteBoxArchive
import uniffi.litebox_core.FeedArticleItem
import uniffi.litebox_core.LiteBoxCoreException
import uniffi.litebox_core.PageMetadata
import uniffi.litebox_core.ParsedHostsResult
import uniffi.litebox_core.UserAgentResolution
import uniffi.litebox_core.UserScriptHeaderEntry
import uniffi.litebox_core.UserScriptRecord
import uniffi.litebox_core.UserScriptRunAt
import uniffi.litebox_core.WebManifestResult

/** Process-guarded Kotlin facade over all 7 `litebox-core` Rust subsystems via UniFFI. */
object RustCoreBridge {
    /** Default `.litebox` archive maximum entry count (`64`). */
    const val DEFAULT_ARCHIVE_MAX_ENTRIES: UInt = 64u

    /** Default `.litebox` archive maximum uncompressed payload budget (`16 MiB`). */
    const val DEFAULT_ARCHIVE_MAX_UNCOMPRESSED_BYTES: ULong = 16_777_216uL

    @Volatile
    private var defaultDispatcher: CoroutineDispatcher = Dispatchers.Default

    @Volatile
    private var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    internal fun setDispatchersForTests(
        default: CoroutineDispatcher,
        io: CoroutineDispatcher,
    ) {
        defaultDispatcher = default
        ioDispatcher = io
    }

    internal fun resetForTests() {
        defaultDispatcher = Dispatchers.Default
        ioDispatcher = Dispatchers.IO
        BlockerEngineHolder.resetForTests()
        ProcessGuard.resetForTests()
    }

    /** Returns the semantic version of the compiled `litebox-core` Rust crate. */
    fun coreVersion(): String {
        ProcessGuard.requireNonPhoenix("coreVersion")
        return uniffi.litebox_core.liteboxCoreVersion()
    }

    /** Returns or initializes the shared process-wide [ContentBlockerEngine] singleton synchronously from [context] assets; callers must not call `.close()` or `.destroy()`. */
    @Throws(LiteBoxCoreException::class)
    fun getOrInitBlocker(context: Context): ContentBlockerEngine {
        ProcessGuard.requireNonPhoenix("getOrInitBlocker")
        return BlockerEngineHolder.getOrInit(context)
    }

    /** Returns or initializes the shared process-wide [ContentBlockerEngine] singleton from [context] assets on `Dispatchers.IO`; callers must not call `.close()` or `.destroy()`. */
    @Throws(LiteBoxCoreException::class)
    suspend fun getOrInitBlockerAsync(context: Context): ContentBlockerEngine {
        ProcessGuard.requireNonPhoenix("getOrInitBlockerAsync")
        return withContext(ioDispatcher) { BlockerEngineHolder.getOrInit(context) }
    }

    /** Returns or initializes the shared process-wide [ContentBlockerEngine] singleton from raw Mozilla or binary [pslBytes]; callers must not call `.close()` or `.destroy()`. */
    @Throws(LiteBoxCoreException::class)
    fun initBlockerFromPslBytes(pslBytes: ByteArray): ContentBlockerEngine {
        ProcessGuard.requireNonPhoenix("initBlockerFromPslBytes")
        return BlockerEngineHolder.getOrInit { pslBytes }
    }

    /** Returns the shared process-wide [ContentBlockerEngine] singleton if already initialized, or `null`; callers must not call `.close()` or `.destroy()`. */
    fun currentBlockerOrNull(): ContentBlockerEngine? {
        ProcessGuard.requireNonPhoenix("currentBlockerOrNull")
        return BlockerEngineHolder.peekOrNull()
    }

    /** Checks if [host] is blocked (with optional eTLD+1 fallback) after initializing from [context]. */
    @Throws(LiteBoxCoreException::class)
    fun isRequestHostBlocked(
        context: Context,
        host: String?,
        checkEtld: Boolean = true,
    ): Boolean {
        ProcessGuard.requireNonPhoenix("isRequestHostBlocked")
        if (host.isNullOrEmpty()) return false
        return BlockerEngineHolder.getOrInit(context).isHostBlocked(host, checkEtld)
    }

    /** Checks if [url]'s host is blocked (with optional eTLD+1 fallback) after initializing from [context]. */
    @Throws(LiteBoxCoreException::class)
    fun isUrlBlocked(
        context: Context,
        url: String,
        checkEtld: Boolean = true,
    ): Boolean {
        ProcessGuard.requireNonPhoenix("isUrlBlocked")
        return BlockerEngineHolder.getOrInit(context).isBlocked(url, checkEtld)
    }

    /** Computes the registrable eTLD+1 domain for [host] using the PSL engine initialized from [context]. */
    @Throws(LiteBoxCoreException::class)
    fun effectiveTldPlusOne(context: Context, host: String): String? {
        ProcessGuard.requireNonPhoenix("effectiveTldPlusOne")
        return BlockerEngineHolder.getOrInit(context).effectiveTldPlusOne(host)
    }

    /** Parses and normalizes hosts-file lines on `Dispatchers.Default`, filtering excluded local hosts. */
    @Throws(LiteBoxCoreException::class)
    suspend fun parseHostsText(context: Context, rawHostsText: String): ParsedHostsResult {
        ProcessGuard.requireNonPhoenix("parseHostsText")
        return withContext(defaultDispatcher) {
            BlockerEngineHolder.getOrInit(context).parseHostsText(rawHostsText)
        }
    }

    /** Atomically replaces the active blocked-host table on `Dispatchers.IO`. */
    @Throws(LiteBoxCoreException::class)
    suspend fun replaceBlockedHosts(context: Context, mergedHostsNewlineSeparated: String) {
        ProcessGuard.requireNonPhoenix("replaceBlockedHosts")
        withContext(ioDispatcher) {
            BlockerEngineHolder.getOrInit(context).replaceHosts(mergedHostsNewlineSeparated)
        }
    }

    /** Replaces the active host allowlist exceptions in the shared [ContentBlockerEngine]. */
    @Throws(LiteBoxCoreException::class)
    fun setExceptionHosts(context: Context, exceptionHosts: List<String>) {
        ProcessGuard.requireNonPhoenix("setExceptionHosts")
        BlockerEngineHolder.getOrInit(context).setExceptionHosts(exceptionHosts)
    }

    /** Returns the number of normalized blocked hosts currently loaded in [ContentBlockerEngine]. */
    @Throws(LiteBoxCoreException::class)
    fun blockedHostCount(context: Context): ULong {
        ProcessGuard.requireNonPhoenix("blockedHostCount")
        return BlockerEngineHolder.getOrInit(context).hostCount()
    }

    /** Unwraps Google/Facebook redirects and strips the 88 tracked query parameters from [rawUrl]. */
    fun cleanUrl(rawUrl: String): CleanedUrlResult {
        ProcessGuard.requireNonPhoenix("cleanUrl")
        return uniffi.litebox_core.cleanUrl(rawUrl)
    }

    /** Convenience wrapper returning only the cleaned URL string produced by [cleanUrl]. */
    fun stripTrackingParams(rawUrl: String): String {
        ProcessGuard.requireNonPhoenix("stripTrackingParams")
        return uniffi.litebox_core.cleanUrl(rawUrl).cleanedUrl
    }

    /** Parses a UserScript source string and optional [fileName] into a [UserScriptRecord] on `Dispatchers.Default`. */
    @Throws(LiteBoxCoreException::class)
    suspend fun parseUserscript(rawSource: String, fileName: String? = null): UserScriptRecord {
        ProcessGuard.requireNonPhoenix("parseUserscript")
        return withContext(defaultDispatcher) {
            uniffi.litebox_core.parseUserscript(rawSource, fileName)
        }
    }

    /** Serializes [script] back to canonical LF-delimited `// ==UserScript==` format. */
    fun serializeUserscript(script: UserScriptRecord): String {
        ProcessGuard.requireNonPhoenix("serializeUserscript")
        return uniffi.litebox_core.serializeUserscript(script)
    }

    /** Returns `true` when [headers] contain no `@require` and only `"none"` `@grant` directives. */
    fun validateUserscriptCompatibility(headers: List<UserScriptHeaderEntry>): Boolean {
        ProcessGuard.requireNonPhoenix("validateUserscriptCompatibility")
        return uniffi.litebox_core.validateUserscriptCompatibility(headers)
    }

    /** Matches an HTTP(S) [url] against a UserScript `@match`, `@include`, or `@exclude` [pattern]. */
    fun matchUserscriptUrl(url: String, pattern: String): Boolean {
        ProcessGuard.requireNonPhoenix("matchUserscriptUrl")
        return uniffi.litebox_core.matchUserscriptUrl(url, pattern)
    }

    /** Filters compatible [scripts] matching [pageUrl] and injection phase [runAt]. */
    fun selectMatchingScripts(
        scripts: List<UserScriptRecord>,
        pageUrl: String,
        runAt: UserScriptRunAt,
    ): List<UserScriptRecord> {
        ProcessGuard.requireNonPhoenix("selectMatchingScripts")
        return uniffi.litebox_core.selectMatchingScripts(scripts, pageUrl, runAt)
    }

    /** Extracts Reader Mode blocks and `275` WPM reading time from [html] resolved against [baseUrl] on `Dispatchers.Default`. */
    @Throws(LiteBoxCoreException::class)
    suspend fun extractArticle(html: String, baseUrl: String): ExtractedArticle {
        ProcessGuard.requireNonPhoenix("extractArticle")
        return withContext(defaultDispatcher) {
            uniffi.litebox_core.extractArticle(html, baseUrl)
        }
    }

    /** Extracts page title, feeds, favicon, and manifest links from [html] resolved against [baseUrl] on `Dispatchers.Default`. */
    suspend fun extractPageMetadata(html: String, baseUrl: String): PageMetadata {
        ProcessGuard.requireNonPhoenix("extractPageMetadata")
        return withContext(defaultDispatcher) {
            uniffi.litebox_core.extractPageMetadata(html, baseUrl)
        }
    }

    /** Parses a W3C Web App Manifest JSON payload resolved against [manifestUrl] on `Dispatchers.Default`. */
    @Throws(LiteBoxCoreException::class)
    suspend fun parseWebManifest(manifestJson: String, manifestUrl: String): WebManifestResult {
        ProcessGuard.requireNonPhoenix("parseWebManifest")
        return withContext(defaultDispatcher) {
            uniffi.litebox_core.parseWebManifest(manifestJson, manifestUrl)
        }
    }

    /** Parses an RSS, Atom, or JSON Feed byte payload into normalized [FeedArticleItem] entries on `Dispatchers.Default`. */
    @Throws(LiteBoxCoreException::class)
    suspend fun parseSyndicationFeed(
        feedBytes: ByteArray,
        sourceUrl: String,
        nowMs: Long,
    ): List<FeedArticleItem> {
        ProcessGuard.requireNonPhoenix("parseSyndicationFeed")
        return withContext(defaultDispatcher) {
            uniffi.litebox_core.parseSyndicationFeed(feedBytes, sourceUrl, nowMs)
        }
    }

    /** Extracts web monitor entries from [html] using [cssSelector] (default `"*"`) on `Dispatchers.Default`. */
    @Throws(LiteBoxCoreException::class)
    suspend fun extractMonitorEntries(
        html: String,
        pageUrl: String,
        cssSelector: String? = null,
        nowMs: Long,
    ): List<FeedArticleItem> {
        ProcessGuard.requireNonPhoenix("extractMonitorEntries")
        return withContext(defaultDispatcher) {
            uniffi.litebox_core.extractMonitorEntries(html, pageUrl, cssSelector, nowMs)
        }
    }

    /** Deduplicates [candidates] against [existingTitles] using bounded Levenshtein title matching on `Dispatchers.Default`. */
    suspend fun deduplicateEntries(
        candidates: List<FeedArticleItem>,
        existingTitles: List<String>,
    ): List<FeedArticleItem> {
        ProcessGuard.requireNonPhoenix("deduplicateEntries")
        return withContext(defaultDispatcher) {
            uniffi.litebox_core.deduplicateEntries(candidates, existingTitles)
        }
    }

    /** Builds hardened [ArchiveExtractOptions] capped at `64` entries and `16 MiB` by default. */
    fun defaultArchiveExtractOptions(
        passphrase: String? = null,
        maxEntries: UInt = DEFAULT_ARCHIVE_MAX_ENTRIES,
        maxUncompressedBytes: ULong = DEFAULT_ARCHIVE_MAX_UNCOMPRESSED_BYTES,
    ): ArchiveExtractOptions {
        ProcessGuard.requireNonPhoenix("defaultArchiveExtractOptions")
        return ArchiveExtractOptions(
            passphrase = passphrase,
            maxEntries = maxEntries,
            maxUncompressedBytes = maxUncompressedBytes,
        )
    }

    /** Creates a `.litebox` ZIP (or `LBENC1\0\0` Argon2id+AES-256-GCM encrypted) archive on `Dispatchers.Default`. */
    @Throws(LiteBoxCoreException::class)
    suspend fun createLiteboxArchive(
        manifestJson: String,
        iconPngBytes: ByteArray? = null,
        passphrase: String? = null,
    ): ByteArray {
        ProcessGuard.requireNonPhoenix("createLiteboxArchive")
        return withContext(defaultDispatcher) {
            uniffi.litebox_core.createLiteboxArchive(manifestJson, iconPngBytes, passphrase)
        }
    }

    /** Validates, optionally decrypts, and extracts a `.litebox` archive enforcing [options] limits on `Dispatchers.Default`. */
    @Throws(LiteBoxCoreException::class)
    suspend fun extractLiteboxArchive(
        archiveBytes: ByteArray,
        options: ArchiveExtractOptions = defaultArchiveExtractOptions(),
    ): ExtractedLiteBoxArchive {
        ProcessGuard.requireNonPhoenix("extractLiteboxArchive")
        return withContext(defaultDispatcher) {
            uniffi.litebox_core.extractLiteboxArchive(archiveBytes, options)
        }
    }

    /** Verifies [data] against [expectedHexLowercase] using constant-time SHA-256 comparison. */
    fun verifySha256(data: ByteArray, expectedHexLowercase: String): Boolean {
        ProcessGuard.requireNonPhoenix("verifySha256")
        return uniffi.litebox_core.verifySha256(data, expectedHexLowercase)
    }

    /** Verifies [data] against [expectedHexLowercase] using constant-time MD5 comparison. */
    fun verifyMd5(data: ByteArray, expectedHexLowercase: String): Boolean {
        ProcessGuard.requireNonPhoenix("verifyMd5")
        return uniffi.litebox_core.verifyMd5(data, expectedHexLowercase)
    }

    /** Generates a unique Lite-App storage key from [startUrl]. */
    fun generateLiteAppKey(startUrl: String): String {
        ProcessGuard.requireNonPhoenix("generateLiteAppKey")
        return uniffi.litebox_core.generateLiteAppKey(startUrl)
    }

    /** Sanitizes [name] into a safe filename capped at 128 Unicode scalar values. */
    fun sanitizeFilename(name: String): String {
        ProcessGuard.requireNonPhoenix("sanitizeFilename")
        return uniffi.litebox_core.sanitizeFilename(name)
    }

    /** Extracts the first `http://` or `https://` URL substring from [text], or `null`. */
    fun extractFirstUrl(text: String): String? {
        ProcessGuard.requireNonPhoenix("extractFirstUrl")
        return uniffi.litebox_core.extractFirstUrl(text)
    }

    /** Normalizes omnibox [input] into a navigable URL or search query URL using [searchTemplate]. */
    fun normalizeUrlOrSearch(
        input: String,
        searchTemplate: String,
        blocker: ContentBlockerEngine? = currentBlockerOrNull(),
    ): String? {
        ProcessGuard.requireNonPhoenix("normalizeUrlOrSearch")
        return uniffi.litebox_core.normalizeUrlOrSearch(input, searchTemplate, blocker)
    }

    /** Returns the 32-character lowercase hexadecimal MD5 digest of [url]. */
    fun urlCacheMd532(url: String): String {
        ProcessGuard.requireNonPhoenix("urlCacheMd532")
        return uniffi.litebox_core.urlCacheMd532(url)
    }

    /** Parses `<link sizes="...">` tokens in [sizesAttr] and returns the largest pixel edge length. */
    fun parseIconSize(sizesAttr: String?): UInt {
        ProcessGuard.requireNonPhoenix("parseIconSize")
        return uniffi.litebox_core.parseIconSize(sizesAttr)
    }

    /** Resolves `User-Agent` and `Sec-CH-UA*` headers for [chromeMajorVersion] and optional [settingValue]. */
    fun resolveUserAgent(
        chromeMajorVersion: String,
        settingValue: String? = null,
    ): UserAgentResolution {
        ProcessGuard.requireNonPhoenix("resolveUserAgent")
        return uniffi.litebox_core.resolveUserAgent(chromeMajorVersion, settingValue)
    }
}
