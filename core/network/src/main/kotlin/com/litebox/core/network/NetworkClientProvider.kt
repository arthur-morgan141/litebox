package com.litebox.core.network

import okhttp3.Cache
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/** Factory for bounded [OkHttpClient] instances with optional on-disk HTTP caching. */
object NetworkClientProvider {
    /** Maximum on-disk OkHttp HTTP cache capacity (`10 MiB`). */
    const val HTTP_CACHE_MAX_BYTES: Long = 10L * 1024L * 1024L

    /** Creates an [OkHttpClient] with 60s connect/write, 120s read timeouts, and optional `http_cache` under [cacheDir]. */
    fun createClient(cacheDir: File? = null): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .apply {
            if (cacheDir != null) {
                cache(Cache(File(cacheDir, "http_cache"), HTTP_CACHE_MAX_BYTES))
            }
        }
        .build()
}
