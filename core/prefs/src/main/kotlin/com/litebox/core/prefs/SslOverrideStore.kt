package com.litebox.core.prefs

import com.litebox.core.database.prefs.PrefsDatabase
import com.litebox.core.model.SslOverride
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Bounded per-`(host, spkiSha256)` TLS override store backed by `prefs.db`. */
class SslOverrideStore(
    private val database: PrefsDatabase,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val queries get() = database.prefQueries
    private val mutex = Mutex()
    private val listSerializer = ListSerializer(SslOverride.serializer())
    private val json = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** Returns `true` only when an unexpired override matches normalized `(host, spkiSha256)` at [nowMs]. */
    suspend fun isAllowed(host: String, spkiSha256: String, nowMs: Long): Boolean {
        val normalizedHost = host.trim().lowercase()
        val normalizedSpki = spkiSha256.trim().lowercase()
        if (normalizedHost.isEmpty() || !SPKI_HEX_REGEX.matches(normalizedSpki)) {
            return false
        }

        return mutex.withLock {
            withContext(ioDispatcher) {
                database.transactionWithResult {
                    val stored = decodeStoredLocked()
                    val active = pruneAndNormalize(stored, nowMs)
                    if (active.size != stored.size) {
                        persistLocked(active)
                    }
                    active.any { it.host == normalizedHost && it.spkiSha256 == normalizedSpki }
                }
            }
        }
    }

    /** Grants a time-bounded TLS override for `(host, spkiSha256)` with [ttlSeconds] in `1..MAX_TTL_SECONDS`. */
    suspend fun grantOverride(
        host: String,
        spkiSha256: String,
        ttlSeconds: Long,
        nowMs: Long,
    ) {
        val normalizedHost = host.trim().lowercase()
        require(normalizedHost.isNotEmpty()) { "SSL override host must not be blank" }
        val normalizedSpki = spkiSha256.trim().lowercase()
        require(SPKI_HEX_REGEX.matches(normalizedSpki)) {
            "SSL override SPKI SHA-256 must be 64 hexadecimal characters"
        }
        require(ttlSeconds in 1L..MAX_TTL_SECONDS) {
            "SSL override TTL must be in 1..$MAX_TTL_SECONDS seconds, was $ttlSeconds"
        }
        val ttlMs = ttlSeconds * 1_000L
        val expiresAtMs = if (nowMs > Long.MAX_VALUE - ttlMs) Long.MAX_VALUE else nowMs + ttlMs

        mutex.withLock {
            withContext(ioDispatcher) {
                database.transaction {
                    val active = pruneAndNormalize(decodeStoredLocked(), nowMs)
                        .filterNot { it.host == normalizedHost && it.spkiSha256 == normalizedSpki }
                    val updated = (active + SslOverride(
                        host = normalizedHost,
                        spkiSha256 = normalizedSpki,
                        expiresAtMs = expiresAtMs,
                    ))
                        .sortedByDescending { it.expiresAtMs }
                        .take(MAX_STORED_OVERRIDES)
                    persistLocked(updated)
                }
            }
        }
    }

    /** Revokes all stored TLS overrides matching [host] (case-insensitive). */
    suspend fun revokeForHost(host: String) {
        val normalizedHost = host.trim().lowercase()
        if (normalizedHost.isEmpty()) return

        mutex.withLock {
            withContext(ioDispatcher) {
                database.transaction {
                    val stored = decodeStoredLocked()
                    val remaining = stored.filterNot { it.host.trim().lowercase() == normalizedHost }
                    if (remaining.size != stored.size) {
                        persistLocked(remaining)
                    }
                }
            }
        }
    }

    /** Clears every stored TLS override from `prefs.db`. */
    suspend fun clearAll() {
        mutex.withLock {
            withContext(ioDispatcher) {
                queries.deleteByKey(PrefsKeys.SSL_OVERRIDES_V1)
            }
        }
    }

    private fun decodeStoredLocked(): List<SslOverride> {
        val raw = queries.getByKey(PrefsKeys.SSL_OVERRIDES_V1).executeAsOneOrNull()?.value_
            ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return try {
            json.decodeFromString(listSerializer, raw)
        } catch (_: SerializationException) {
            emptyList()
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    private fun pruneAndNormalize(entries: List<SslOverride>, nowMs: Long): List<SslOverride> =
        entries.mapNotNull { entry ->
            val host = entry.host.trim().lowercase()
            val spki = entry.spkiSha256.trim().lowercase()
            if (host.isEmpty() || !SPKI_HEX_REGEX.matches(spki) || entry.expiresAtMs <= nowMs) {
                null
            } else {
                SslOverride(host = host, spkiSha256 = spki, expiresAtMs = entry.expiresAtMs)
            }
        }

    private fun persistLocked(entries: List<SslOverride>) {
        if (entries.isEmpty()) {
            queries.deleteByKey(PrefsKeys.SSL_OVERRIDES_V1)
        } else {
            queries.upsert(PrefsKeys.SSL_OVERRIDES_V1, json.encodeToString(listSerializer, entries))
        }
    }

    companion object {
        /** Maximum allowed override lifetime: 7 days in seconds. */
        const val MAX_TTL_SECONDS: Long = 604_800L

        /** Maximum number of overrides retained concurrently in `prefs.db`. */
        const val MAX_STORED_OVERRIDES: Int = 64

        private val SPKI_HEX_REGEX: Regex = Regex("^[0-9a-f]{64}$")
    }
}
