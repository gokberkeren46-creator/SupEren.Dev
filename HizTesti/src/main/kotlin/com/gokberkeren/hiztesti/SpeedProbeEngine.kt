package com.gokberkeren.hiztesti

import android.os.SystemClock
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class ServerProbeResult(
    val link: ExtractorLink,
    val displayName: String,
    val latencyMs: Long?, // null = unreachable / timeout / 4xx-5xx
    val statusText: String
)

class SpeedProbeEngine {

    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun probeAll(links: List<ExtractorLink>): List<ServerProbeResult> =
        withContext(Dispatchers.IO) {
            if (links.isEmpty()) return@withContext emptyList()
            val results = coroutineScope {
                links.map { link ->
                    async { probeSingle(link) }
                }.awaitAll()
            }
            // Fastest working servers first, unreachable/slowest at the bottom
            results.sortedWith(compareBy<ServerProbeResult> { it.latencyMs == null }.thenBy { it.latencyMs ?: Long.MAX_VALUE })
        }

    private fun probeSingle(link: ExtractorLink): ServerProbeResult {
        val label = buildDisplayName(link)
        val url = link.url.trim()
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return ServerProbeResult(link, label, null, "🔴 Geçersiz URL")
        }

        // 1. Try lightweight HEAD first
        val headRes = executeProbe(url, link, useHead = true)
        if (headRes != null) {
            return ServerProbeResult(link, label, headRes, formatLatencyBadge(headRes))
        }

        // 2. Fallback to 0-byte Range GET (many CDNs reject HEAD with 403/405)
        val rangeRes = executeProbe(url, link, useHead = false)
        return if (rangeRes != null) {
            ServerProbeResult(link, label, rangeRes, formatLatencyBadge(rangeRes))
        } else {
            ServerProbeResult(link, label, null, "🔴 Yanıt Yok")
        }
    }

    private fun executeProbe(url: String, link: ExtractorLink, useHead: Boolean): Long? {
        return try {
            val builder = Request.Builder().url(url)
            if (link.referer.isNotBlank()) {
                builder.header("Referer", link.referer)
            }
            link.headers.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank()) builder.header(k, v)
            }
            if (useHead) {
                builder.head()
            } else {
                builder.header("Range", "bytes=0-0").get()
            }

            val start = SystemClock.elapsedRealtime()
            client.newCall(builder.build()).execute().use { resp ->
                val elapsed = (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
                if (resp.isSuccessful || resp.code == 206 || resp.code in 300..399) {
                    elapsed
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun formatLatencyBadge(ms: Long): String {
        return when {
            ms < 450L -> "🟢 ${ms} ms"
            ms < 1200L -> "🟡 ${ms} ms"
            else -> "🟠 ${ms} ms"
        }
    }

    private fun buildDisplayName(link: ExtractorLink): String {
        val n = link.name.trim().ifEmpty { link.source.trim() }.ifEmpty { "Sunucu" }
        return n
    }
}
