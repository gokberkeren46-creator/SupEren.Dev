package com.gokberkeren.kendisunucum

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

data class SubtitleTrack(
    val langLabel: String,
    val url: String,
    val headers: Map<String, String> = emptyMap()
)

data class MediaStreamFile(
    val rawName: String,
    val relativePath: String,
    val streamUrl: String,
    val headers: Map<String, String> = emptyMap(),
    val qualityHint: Int = 1080,
    val subtitles: List<SubtitleTrack> = emptyList()
)

data class SeriesEpisodeEntry(
    val season: Int,
    val episode: Int,
    val title: String,
    val sources: List<MediaStreamFile>
) {
    val media: MediaStreamFile get() = sources.first()
}

sealed class PersonalCatalogItem {
    abstract val id: String
    abstract val cleanTitle: String
    abstract val yearHint: Int?
    abstract var posterUrl: String?
    abstract var backdropUrl: String?
    abstract var plot: String?
    abstract var rating: Double?

    data class Movie(
        override val id: String,
        override val cleanTitle: String,
        override val yearHint: Int?,
        val sources: List<MediaStreamFile>,
        @Volatile override var posterUrl: String? = null,
        @Volatile override var backdropUrl: String? = null,
        @Volatile override var plot: String? = null,
        @Volatile override var rating: Double? = null
    ) : PersonalCatalogItem() {
        val media: MediaStreamFile get() = sources.first()
    }

    data class Series(
        override val id: String,
        override val cleanTitle: String,
        override val yearHint: Int?,
        val episodes: List<SeriesEpisodeEntry>,
        @Volatile override var posterUrl: String? = null,
        @Volatile override var backdropUrl: String? = null,
        @Volatile override var plot: String? = null,
        @Volatile override var rating: Double? = null
    ) : PersonalCatalogItem()
}

private data class RawDiscoveredFile(
    val name: String,
    val path: String, // e.g. "Breaking Bad/1.bolum.geo" or "Diziler/Dark/Sezon 1/2.bolum.geo"
    val url: String,
    val headers: Map<String, String>
)

private enum class CategoryFolderHint {
    MOVIE, SERIES
}

private data class FolderContext(
    val contentFolderName: String?,
    val categoryHint: CategoryFolderHint?,
    val folderSeasonNumber: Int?
)

class MediaCatalogScanner(
    context: Context,
    private val prefs: KendiSunucumPrefs,
    private val enricher: TmdbPosterEnricher
) {

    private val diskPrefs = context.applicationContext.getSharedPreferences(DISK_CACHE_PREFS, Context.MODE_PRIVATE)
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bgRefreshRunning = AtomicBoolean(false)

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(55, TimeUnit.SECONDS)
        .callTimeout(65, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val mutex = Mutex()
    private var cachedItems: List<PersonalCatalogItem> = emptyList()
    private var cachedAtMs: Long = 0L
    private var cachedConfigSig: String = ""

    @Volatile
    private var lastBridgeToken: String = ""
    @Volatile
    private var lastBridgeTokenAtMs: Long = 0L

    fun invalidateCache() {
        cachedItems = emptyList()
        cachedAtMs = 0L
        cachedConfigSig = ""
        lastBridgeToken = ""
        lastBridgeTokenAtMs = 0L
        try {
            diskPrefs.edit().clear().apply()
        } catch (_: Throwable) {}
    }

    fun persistCurrentCache() {
        bgScope.launch {
            val snapshot: Triple<String, Long, List<PersonalCatalogItem>>? = mutex.withLock {
                if (cachedItems.isNotEmpty() && cachedConfigSig.isNotBlank()) {
                    Triple(cachedConfigSig, cachedAtMs, cachedItems.toList())
                } else {
                    null
                }
            }
            if (snapshot != null) {
                saveToDiskCache(snapshot.first, snapshot.second, snapshot.third)
            }
        }
    }

    /**
     * Returns a valid Drive OAuth Bearer token for Apps Script bridge streams,
     * automatically refreshing via fast `mode=token` when older than 40 minutes.
     */
    suspend fun getFreshBridgeToken(): String? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val cached = lastBridgeToken
        if (cached.isNotEmpty() && (now - lastBridgeTokenAtMs) < TOKEN_REFRESH_TTL_MS) {
            return@withContext cached
        }
        if (prefs.effectiveMode() != ServerMode.JSON) return@withContext cached.ifEmpty { null }
        val baseUrl = prefs.resolvedServerUrl().trim()
        if (!baseUrl.startsWith("http")) return@withContext cached.ifEmpty { null }

        val sep = if (baseUrl.contains("?")) "&" else "?"
        val tokenUrl = "${baseUrl}${sep}mode=token"
        val body = httpGet(tokenUrl, buildAuthHeadersMap()) ?: return@withContext cached.ifEmpty { null }
        val fresh = try {
            JSONObject(body).optString("accessToken", "").trim()
        } catch (_: Throwable) {
            ""
        }
        if (fresh.isNotEmpty()) {
            lastBridgeToken = fresh
            lastBridgeTokenAtMs = System.currentTimeMillis()
            fresh
        } else {
            cached.ifEmpty { null }
        }
    }

    private fun isVideoFile(name: String, allowedVideoExts: Set<String>): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext.isNotEmpty() && ext in allowedVideoExts
    }

    private fun isSubtitleFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in SUB_EXTS
    }

    suspend fun getCatalog(
        forceRefresh: Boolean = false,
        enrichBatch: Boolean = true,
        allowStale: Boolean = true
    ): List<PersonalCatalogItem> = withContext(Dispatchers.IO) {
        if (!prefs.isConfigured()) return@withContext emptyList()

        val allowedExts = prefs.allVideoExtensions()
        val resolvedUrl = prefs.resolvedServerUrl()
        val sig = "${prefs.effectiveMode()}|$resolvedUrl|${prefs.driveApiKey}|${prefs.username}|${prefs.tmdbEnrichEnabled}|${allowedExts.sorted().joinToString(",")}"
        val now = System.currentTimeMillis()

        if (!forceRefresh) {
            var hitItems: List<PersonalCatalogItem>? = null
            var hitAgeMs: Long = Long.MAX_VALUE

            mutex.withLock {
                if (sig == cachedConfigSig && cachedItems.isNotEmpty()) {
                    hitItems = cachedItems
                    hitAgeMs = now - cachedAtMs
                } else {
                    val disk = loadFromDiskCache(sig)
                    if (disk != null && disk.second.isNotEmpty()) {
                        cachedItems = disk.second
                        cachedAtMs = disk.first
                        cachedConfigSig = sig
                        hitItems = disk.second
                        hitAgeMs = now - disk.first
                    }
                }
            }

            if (hitItems != null) {
                if (hitAgeMs < CACHE_TTL_MS) {
                    return@withContext hitItems!!
                }
                if (allowStale) {
                    triggerBackgroundRefresh(sig, allowedExts)
                    return@withContext hitItems!!
                }
                // allowStale == false (Home screen with expired cache): do a fast fresh scan (~2s) so new Drive additions appear immediately!
                val fresh = fetchAndStoreCatalog(sig, allowedExts, enrichBatch)
                return@withContext if (fresh.isNotEmpty()) fresh else hitItems!!
            }
        }

        fetchAndStoreCatalog(sig, allowedExts, enrichBatch)
    }

    private fun triggerBackgroundRefresh(sig: String, allowedExts: Set<String>) {
        if (!bgRefreshRunning.compareAndSet(false, true)) return
        bgScope.launch {
            try {
                fetchAndStoreCatalog(sig, allowedExts, enrichBatch = true)
            } catch (_: Throwable) {
            } finally {
                bgRefreshRunning.set(false)
            }
        }
    }

    private suspend fun fetchAndStoreCatalog(
        sig: String,
        allowedExts: Set<String>,
        enrichBatch: Boolean
    ): List<PersonalCatalogItem> {
        val items = when (prefs.effectiveMode()) {
            ServerMode.DRIVE -> scanGoogleDrive(allowedExts)
            ServerMode.JSON -> scanJsonOrAppsScript(allowedExts)
            ServerMode.WEBDAV_HTTP, ServerMode.AUTO -> scanWebDavOrHttpIndex(allowedExts)
        }

        // Preserve already-known TMDB posters/plots from previous cache (by ID or cleanTitle)
        val prevById = cachedItems.associateBy { it.id }
        val prevByTitle = cachedItems.associateBy { "${it is PersonalCatalogItem.Series}|${it.cleanTitle.lowercase(Locale.ROOT)}" }
        for (item in items) {
            val prev = prevById[item.id]
                ?: prevByTitle["${item is PersonalCatalogItem.Series}|${item.cleanTitle.lowercase(Locale.ROOT)}"]
                ?: continue
            if (item.posterUrl.isNullOrBlank()) item.posterUrl = prev.posterUrl
            if (item.backdropUrl.isNullOrBlank()) item.backdropUrl = prev.backdropUrl
            if (item.plot.isNullOrBlank()) item.plot = prev.plot
            if (item.rating == null) item.rating = prev.rating
        }

        if (enrichBatch && prefs.tmdbEnrichEnabled && items.isNotEmpty()) {
            // Enrich ALL items missing a poster (not capped at 40) in parallel chunks of 8
            val missing = items.filter { it.posterUrl.isNullOrBlank() }
            for (chunk in missing.chunked(8)) {
                coroutineScope {
                    chunk.map { item ->
                        async {
                            val info = enricher.enrich(
                                cleanTitle = item.cleanTitle,
                                yearHint = item.yearHint,
                                isSeries = item is PersonalCatalogItem.Series
                            )
                            if (info != null) {
                                if (item.posterUrl.isNullOrBlank()) item.posterUrl = info.posterUrl
                                if (item.backdropUrl.isNullOrBlank()) item.backdropUrl = info.backdropUrl
                                if (item.plot.isNullOrBlank()) item.plot = info.overview
                                if (item.rating == null && info.rating != null) item.rating = info.rating
                            }
                        }
                    }.awaitAll()
                }
            }
        }

        val nowTs = System.currentTimeMillis()
        mutex.withLock {
            cachedItems = items
            cachedAtMs = nowTs
            cachedConfigSig = sig
        }
        if (items.isNotEmpty()) {
            saveToDiskCache(sig, nowTs, items)
        }
        return items
    }

    private fun saveToDiskCache(sig: String, ts: Long, items: List<PersonalCatalogItem>) {
        try {
            val arr = JSONArray()
            for (item in items) {
                val o = JSONObject()
                o.put("id", item.id)
                o.put("title", item.cleanTitle)
                if (item.yearHint != null) o.put("year", item.yearHint)
                if (!item.posterUrl.isNullOrBlank()) o.put("poster", item.posterUrl)
                if (!item.backdropUrl.isNullOrBlank()) o.put("backdrop", item.backdropUrl)
                if (!item.plot.isNullOrBlank()) o.put("plot", item.plot)
                item.rating?.let { o.put("rating", it) }
                when (item) {
                    is PersonalCatalogItem.Movie -> {
                        o.put("kind", "movie")
                        val srcArr = JSONArray()
                        for (src in item.sources) srcArr.put(serializeMedia(src))
                        o.put("sources", srcArr)
                    }
                    is PersonalCatalogItem.Series -> {
                        o.put("kind", "series")
                        val epsArr = JSONArray()
                        for (ep in item.episodes) {
                            val eo = JSONObject()
                            eo.put("s", ep.season)
                            eo.put("e", ep.episode)
                            eo.put("t", ep.title)
                            val msArr = JSONArray()
                            for (src in ep.sources) msArr.put(serializeMedia(src))
                            eo.put("ms", msArr)
                            epsArr.put(eo)
                        }
                        o.put("episodes", epsArr)
                    }
                }
                arr.put(o)
            }
            diskPrefs.edit()
                .putString(DISK_KEY_SIG, sig)
                .putLong(DISK_KEY_TS, ts)
                .putString(DISK_KEY_JSON, arr.toString())
                .apply()
        } catch (_: Throwable) {}
    }

    private fun loadFromDiskCache(expectedSig: String): Pair<Long, List<PersonalCatalogItem>>? {
        return try {
            val savedSig = diskPrefs.getString(DISK_KEY_SIG, null) ?: return null
            if (savedSig != expectedSig) return null
            val rawJson = diskPrefs.getString(DISK_KEY_JSON, null)?.takeIf { it.isNotBlank() } ?: return null
            val savedTs = diskPrefs.getLong(DISK_KEY_TS, 0L)
            val arr = JSONArray(rawJson)
            val list = ArrayList<PersonalCatalogItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                val title = o.optString("title", "")
                if (id.isBlank() || title.isBlank()) continue
                val year = if (o.has("year")) o.optInt("year", 0).takeIf { it > 0 } else null
                val poster = o.optString("poster", "").takeIf { it.isNotBlank() }
                val backdrop = o.optString("backdrop", "").takeIf { it.isNotBlank() }
                val plot = o.optString("plot", "").takeIf { it.isNotBlank() }
                val rating = if (o.has("rating")) o.optDouble("rating", 0.0).takeIf { it in 0.1..10.0 } else null
                if (o.optString("kind") == "series") {
                    val epsArr = o.optJSONArray("episodes") ?: continue
                    val eps = ArrayList<SeriesEpisodeEntry>(epsArr.length())
                    for (j in 0 until epsArr.length()) {
                        val eo = epsArr.optJSONObject(j) ?: continue
                        val srcs = ArrayList<MediaStreamFile>()
                        val msArr = eo.optJSONArray("ms")
                        if (msArr != null) {
                            for (k in 0 until msArr.length()) {
                                deserializeMedia(msArr.optJSONObject(k))?.let { srcs.add(it) }
                            }
                        } else {
                            deserializeMedia(eo.optJSONObject("m"))?.let { srcs.add(it) }
                        }
                        if (srcs.isEmpty()) continue
                        eps.add(
                            SeriesEpisodeEntry(
                                season = eo.optInt("s", 1),
                                episode = eo.optInt("e", j + 1),
                                title = eo.optString("t", ""),
                                sources = srcs
                            )
                        )
                    }
                    if (eps.isNotEmpty()) {
                        list.add(PersonalCatalogItem.Series(id, title, year, eps, poster, backdrop, plot, rating))
                    }
                } else {
                    val srcs = ArrayList<MediaStreamFile>()
                    val srcArr = o.optJSONArray("sources")
                    if (srcArr != null) {
                        for (k in 0 until srcArr.length()) {
                            deserializeMedia(srcArr.optJSONObject(k))?.let { srcs.add(it) }
                        }
                    } else {
                        deserializeMedia(o.optJSONObject("media"))?.let { srcs.add(it) }
                    }
                    if (srcs.isEmpty()) continue
                    list.add(PersonalCatalogItem.Movie(id, title, year, srcs, poster, backdrop, plot, rating))
                }
            }
            if (list.isEmpty()) null else (savedTs to list)
        } catch (_: Throwable) {
            null
        }
    }

    private fun serializeMedia(m: MediaStreamFile): JSONObject {
        val o = JSONObject()
        o.put("rn", m.rawName)
        o.put("rp", m.relativePath)
        o.put("u", m.streamUrl)
        o.put("q", m.qualityHint)
        val h = JSONObject()
        m.headers.forEach { (k, v) -> h.put(k, v) }
        o.put("h", h)
        val subs = JSONArray()
        for (s in m.subtitles) {
            val so = JSONObject()
            so.put("l", s.langLabel)
            so.put("u", s.url)
            val sh = JSONObject()
            s.headers.forEach { (k, v) -> sh.put(k, v) }
            so.put("h", sh)
            subs.put(so)
        }
        o.put("s", subs)
        return o
    }

    private fun deserializeMedia(o: JSONObject?): MediaStreamFile? {
        if (o == null) return null
        val url = o.optString("u", "")
        if (url.isBlank()) return null
        val headers = LinkedHashMap<String, String>()
        o.optJSONObject("h")?.let { ho ->
            val keys = ho.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                headers[k] = ho.optString(k, "")
            }
        }
        val subs = ArrayList<SubtitleTrack>()
        o.optJSONArray("s")?.let { sa ->
            for (i in 0 until sa.length()) {
                val so = sa.optJSONObject(i) ?: continue
                val su = so.optString("u", "")
                if (su.isBlank()) continue
                val sh = LinkedHashMap<String, String>()
                so.optJSONObject("h")?.let { sho ->
                    val keys = sho.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        sh[k] = sho.optString(k, "")
                    }
                }
                subs.add(SubtitleTrack(so.optString("l", "Türkçe"), su, sh))
            }
        }
        return MediaStreamFile(
            rawName = o.optString("rn", ""),
            relativePath = o.optString("rp", ""),
            streamUrl = url,
            headers = headers,
            qualityHint = o.optInt("q", 1080),
            subtitles = subs
        )
    }

    // =========================================================================
    // 1) GOOGLE DRIVE (API v3 with key OR zero-key recursive embeddedfolderview)
    // =========================================================================
    private fun scanGoogleDrive(allowedExts: Set<String>): List<PersonalCatalogItem> {
        val folderId = extractDriveFolderId(prefs.resolvedServerUrl()) ?: return emptyList()
        val apiKey = prefs.driveApiKey

        val rawFiles = ArrayList<RawDiscoveredFile>()
        if (apiKey.isNotBlank()) {
            scanDriveApiFolderRecursive(folderId, apiKey, parentPath = "", depth = 0, allowedExts = allowedExts, out = rawFiles)
        } else {
            val visited = HashSet<String>()
            scanPublicDriveEmbeddedRecursive(folderId, parentPath = "", depth = 0, allowedExts = allowedExts, visited = visited, out = rawFiles)
        }
        return groupRawFilesIntoCatalog(rawFiles, allowedExts)
    }

    private fun extractDriveFolderId(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        Regex("""/folders/([a-zA-Z0-9_-]{15,})""").find(trimmed)?.groupValues?.get(1)?.let { return it }
        Regex("""[?&]id=([a-zA-Z0-9_-]{15,})""").find(trimmed)?.groupValues?.get(1)?.let { return it }
        if (!trimmed.startsWith("http") && trimmed.all { it.isLetterOrDigit() || it == '-' || it == '_' } && trimmed.length >= 15) {
            return trimmed
        }
        return null
    }

    private fun scanDriveApiFolderRecursive(
        folderId: String,
        apiKey: String,
        parentPath: String,
        depth: Int,
        allowedExts: Set<String>,
        out: MutableList<RawDiscoveredFile>
    ) {
        if (depth > 3 || out.size > 1000) return
        val q = URLEncoder.encode("'$folderId' in parents and trashed = false", "UTF-8")
        val url = "https://www.googleapis.com/drive/v3/files?q=$q&fields=files(id,name,mimeType)&pageSize=1000&supportsAllDrives=true&includeItemsFromAllDrives=true&key=$apiKey"
        val body = httpGet(url, emptyMap()) ?: return
        val files = try { JSONObject(body).optJSONArray("files") } catch (_: Throwable) { null } ?: return

        for (i in 0 until files.length()) {
            val f = files.optJSONObject(i) ?: continue
            val id = f.optString("id", "")
            val name = f.optString("name", "")
            val mime = f.optString("mimeType", "")
            if (id.isBlank() || name.isBlank()) continue

            val relPath = if (parentPath.isEmpty()) name else "$parentPath/$name"
            if (mime == "application/vnd.google-apps.folder") {
                scanDriveApiFolderRecursive(id, apiKey, relPath, depth + 1, allowedExts, out)
            } else if (isVideoFile(name, allowedExts) || isSubtitleFile(name)) {
                val streamUrl = "https://www.googleapis.com/drive/v3/files/$id?alt=media&acknowledgeAbuse=true&key=$apiKey"
                out.add(RawDiscoveredFile(name = name, path = relPath, url = streamUrl, headers = emptyMap()))
            }
        }
    }

    private fun scanPublicDriveEmbeddedRecursive(
        folderId: String,
        parentPath: String,
        depth: Int,
        allowedExts: Set<String>,
        visited: MutableSet<String>,
        out: MutableList<RawDiscoveredFile>
    ) {
        if (depth > 3 || out.size > 1000 || !visited.add(folderId)) return
        val url = "https://drive.google.com/embeddedfolderview?id=$folderId#list"
        val html = httpGet(url, emptyMap()) ?: return
        val doc = Jsoup.parse(html)

        for (entry in doc.select("div.flip-entry")) {
            val linkHref = entry.selectFirst("a[href]")?.attr("href").orEmpty()
            val title = entry.selectFirst("div.flip-entry-title")?.text()?.trim().orEmpty()
            if (title.isBlank()) continue

            val relPath = if (parentPath.isEmpty()) title else "$parentPath/$title"
            val subFolderId = Regex("""/folders/([a-zA-Z0-9_-]{15,})""").find(linkHref)?.groupValues?.get(1)
            if (subFolderId != null && subFolderId != folderId) {
                scanPublicDriveEmbeddedRecursive(subFolderId, relPath, depth + 1, allowedExts, visited, out)
                continue
            }

            val fileId = Regex("""/file/d/([a-zA-Z0-9_-]{15,})""").find(linkHref)?.groupValues?.get(1)
                ?: entry.attr("id").removePrefix("entry-").takeIf { it.length >= 15 }
            if (fileId != null && (isVideoFile(title, allowedExts) || isSubtitleFile(title))) {
                val dl = "https://drive.usercontent.google.com/download?id=$fileId&export=download&confirm=t"
                out.add(RawDiscoveredFile(name = title, path = relPath, url = dl, headers = emptyMap()))
            }
        }
    }

    // =========================================================================
    // 2) APPS SCRIPT BRIDGE (FAST PARALLEL DRIVE API v3) OR CUSTOM JSON CATALOG
    // =========================================================================
    private suspend fun scanJsonOrAppsScript(allowedExts: Set<String>): List<PersonalCatalogItem> {
        // Fast path (~2s for 500+ files): fetch OAuth token via `mode=token` and list Drive folders in parallel via Drive API v3!
        val vaultRootId = prefs.resolvedRootFolderId()
        if (!vaultRootId.isNullOrBlank()) {
            val token = getFreshBridgeToken()
            if (!token.isNullOrBlank()) {
                val fastRaw = scanDriveOAuthParallel(vaultRootId, token, allowedExts)
                if (fastRaw.isNotEmpty()) {
                    return groupRawFilesIntoCatalog(fastRaw, allowedExts)
                }
            }
        }

        val headers = buildAuthHeadersMap()
        val body = httpGet(prefs.resolvedServerUrl(), headers) ?: return emptyList()
        val trimmed = body.trim()

        if (trimmed.startsWith("{")) {
            val obj = try { JSONObject(trimmed) } catch (_: Throwable) { return emptyList() }
            val bridgeFiles = obj.optJSONArray("files")
            if (bridgeFiles != null) {
                val bearer = obj.optString("accessToken", "").trim()
                if (bearer.isNotEmpty()) {
                    lastBridgeToken = bearer
                    lastBridgeTokenAtMs = System.currentTimeMillis()
                }
                val fileHeaders = if (bearer.isNotEmpty()) mapOf("Authorization" to "Bearer $bearer") else emptyMap()
                val rawList = ArrayList<RawDiscoveredFile>()
                for (i in 0 until bridgeFiles.length()) {
                    val f = bridgeFiles.optJSONObject(i) ?: continue
                    val id = f.optString("id", "")
                    val name = f.optString("name", "")
                    val path = f.optString("path", name).ifBlank { name }
                    val directUrl = f.optString("url", "")
                    if (name.isBlank() || (!isVideoFile(name, allowedExts) && !isSubtitleFile(name))) continue
                    val finalUrl = when {
                        directUrl.startsWith("http") -> directUrl
                        id.isNotBlank() && bearer.isNotEmpty() ->
                            "https://www.googleapis.com/drive/v3/files/$id?alt=media&acknowledgeAbuse=true"
                        id.isNotBlank() ->
                            "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t"
                        else -> continue
                    }
                    rawList.add(RawDiscoveredFile(name = name, path = path, url = finalUrl, headers = fileHeaders))
                }
                return groupRawFilesIntoCatalog(rawList, allowedExts)
            }

            val itemsArr = obj.optJSONArray("items") ?: obj.optJSONArray("catalog")
            if (itemsArr != null) {
                return parseExplicitJsonCatalogArray(itemsArr, headers)
            }
        } else if (trimmed.startsWith("[")) {
            val arr = try { JSONArray(trimmed) } catch (_: Throwable) { return emptyList() }
            return parseExplicitJsonCatalogArray(arr, headers)
        }
        return emptyList()
    }

    private suspend fun scanDriveOAuthParallel(
        rootFolderId: String,
        bearerToken: String,
        allowedExts: Set<String>
    ): List<RawDiscoveredFile> {
        val authHeaders = mapOf("Authorization" to "Bearer $bearerToken")
        return scanDriveOAuthFolder(rootFolderId, parentPath = "", depth = 0, allowedExts = allowedExts, authHeaders = authHeaders)
    }

    private suspend fun scanDriveOAuthFolder(
        folderId: String,
        parentPath: String,
        depth: Int,
        allowedExts: Set<String>,
        authHeaders: Map<String, String>
    ): List<RawDiscoveredFile> {
        if (depth > 4) return emptyList()
        val filesHere = ArrayList<RawDiscoveredFile>()
        val subFolders = ArrayList<Pair<String, String>>() // id to relPath

        val q = URLEncoder.encode("'$folderId' in parents and trashed = false", "UTF-8")
        var pageToken: String? = null
        var pageGuard = 0
        do {
            val ptParam = if (!pageToken.isNullOrBlank()) "&pageToken=${URLEncoder.encode(pageToken, "UTF-8")}" else ""
            val url = "https://www.googleapis.com/drive/v3/files?q=$q&fields=nextPageToken,files(id,name,mimeType)&pageSize=1000&supportsAllDrives=true&includeItemsFromAllDrives=true$ptParam"
            val body = httpGet(url, authHeaders) ?: break
            val root = try { JSONObject(body) } catch (_: Throwable) { break }
            val arr = root.optJSONArray("files") ?: break
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                val id = f.optString("id", "")
                val name = f.optString("name", "")
                val mime = f.optString("mimeType", "")
                if (id.isBlank() || name.isBlank()) continue
                val relPath = if (parentPath.isEmpty()) name else "$parentPath/$name"
                if (mime == "application/vnd.google-apps.folder") {
                    subFolders.add(id to relPath)
                } else if (isVideoFile(name, allowedExts) || isSubtitleFile(name)) {
                    val streamUrl = "https://www.googleapis.com/drive/v3/files/$id?alt=media&acknowledgeAbuse=true"
                    filesHere.add(RawDiscoveredFile(name = name, path = relPath, url = streamUrl, headers = authHeaders))
                }
            }
            pageToken = root.optString("nextPageToken", "").takeIf { it.isNotBlank() }
            pageGuard++
        } while (pageToken != null && pageGuard < 10)

        if (subFolders.isEmpty()) return filesHere

        val childFiles = ArrayList<RawDiscoveredFile>()
        // Traverse subfolders in parallel chunks of 6 for blazing fast ~2s full-archive indexing
        for (chunk in subFolders.chunked(6)) {
            val part = coroutineScope {
                chunk.map { (subId, subPath) ->
                    async(Dispatchers.IO) {
                        scanDriveOAuthFolder(subId, subPath, depth + 1, allowedExts, authHeaders)
                    }
                }.awaitAll()
            }
            for (list in part) childFiles.addAll(list)
        }
        filesHere.addAll(childFiles)
        return filesHere
    }

    private fun parseExplicitJsonCatalogArray(arr: JSONArray, defaultHeaders: Map<String, String>): List<PersonalCatalogItem> {
        val out = ArrayList<PersonalCatalogItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.optString("title", o.optString("name", "")).trim()
            if (title.isBlank()) continue
            val poster = o.optString("poster", o.optString("posterUrl", "")).takeIf { it.startsWith("http") }
            val backdrop = o.optString("backdrop", "").takeIf { it.startsWith("http") }
            val plot = o.optString("plot", o.optString("overview", "")).takeIf { it.isNotBlank() }
            val year = o.optInt("year", 0).takeIf { it in 1900..2100 }

            val epsJson = o.optJSONArray("episodes")
            if (epsJson != null && epsJson.length() > 0) {
                val epEntries = ArrayList<SeriesEpisodeEntry>()
                for (j in 0 until epsJson.length()) {
                    val eo = epsJson.optJSONObject(j) ?: continue
                    val epUrl = eo.optString("url", "").trim()
                    if (!epUrl.startsWith("http")) continue
                    val sNum = eo.optInt("season", 1).coerceAtLeast(1)
                    val eNum = eo.optInt("episode", j + 1).coerceAtLeast(1)
                    val eTitle = eo.optString("title", "$eNum. Bölüm").ifBlank { "$eNum. Bölüm" }
                    val subs = parseJsonSubtitles(eo.optJSONArray("subtitles"), defaultHeaders)
                    epEntries.add(
                        SeriesEpisodeEntry(
                            season = sNum,
                            episode = eNum,
                            title = eTitle,
                            sources = listOf(
                                MediaStreamFile(
                                    rawName = eTitle,
                                    relativePath = eTitle,
                                    streamUrl = epUrl,
                                    headers = defaultHeaders,
                                    qualityHint = inferQualityFromName(epUrl),
                                    subtitles = subs
                                )
                            )
                        )
                    )
                }
                if (epEntries.isNotEmpty()) {
                    out.add(
                        PersonalCatalogItem.Series(
                            id = "json_series_${i}_${title.hashCode()}",
                            cleanTitle = title,
                            yearHint = year,
                            episodes = epEntries.sortedWith(compareBy({ it.season }, { it.episode })),
                            posterUrl = poster,
                            backdropUrl = backdrop,
                            plot = plot
                        )
                    )
                }
            } else {
                val url = o.optString("url", "").trim()
                if (url.startsWith("http")) {
                    val subs = parseJsonSubtitles(o.optJSONArray("subtitles"), defaultHeaders)
                    out.add(
                        PersonalCatalogItem.Movie(
                            id = "json_movie_${i}_${title.hashCode()}",
                            cleanTitle = title,
                            yearHint = year,
                            sources = listOf(
                                MediaStreamFile(
                                    rawName = title,
                                    relativePath = title,
                                    streamUrl = url,
                                    headers = defaultHeaders,
                                    qualityHint = inferQualityFromName(title),
                                    subtitles = subs
                                )
                            ),
                            posterUrl = poster,
                            backdropUrl = backdrop,
                            plot = plot
                        )
                    )
                }
            }
        }
        return out
    }

    private fun parseJsonSubtitles(arr: JSONArray?, headers: Map<String, String>): List<SubtitleTrack> {
        if (arr == null) return emptyList()
        val list = ArrayList<SubtitleTrack>()
        for (i in 0 until arr.length()) {
            val so = arr.optJSONObject(i) ?: continue
            val sUrl = so.optString("url", "").trim()
            if (sUrl.startsWith("http")) {
                val lang = so.optString("lang", "Türkçe").ifBlank { "Türkçe" }
                list.add(SubtitleTrack(lang, sUrl, headers))
            }
        }
        return list
    }

    // =========================================================================
    // 3) WEBDAV (PROPFIND) & HTTP AUTOINDEX (HTML <a href>)
    // =========================================================================
    private fun scanWebDavOrHttpIndex(allowedExts: Set<String>): List<PersonalCatalogItem> {
        val baseUrl = normalizeDirUrl(prefs.resolvedServerUrl())
        if (!baseUrl.startsWith("http")) return emptyList()
        val headers = buildAuthHeadersMap()

        val cleanPath = baseUrl.trimEnd('/').substringBefore('?')
        if (isVideoFile(cleanPath, allowedExts)) {
            val fileName = decodeUrlSegment(cleanPath.substringAfterLast('/'))
            val raw = listOf(RawDiscoveredFile(fileName, fileName, baseUrl.trimEnd('/'), headers))
            return groupRawFilesIntoCatalog(raw, allowedExts)
        }

        val collected = ArrayList<RawDiscoveredFile>()
        val visited = HashSet<String>()
        scanHttpOrWebDavRecursive(baseUrl, parentPath = "", depth = 0, allowedExts = allowedExts, headers = headers, visited = visited, out = collected)
        return groupRawFilesIntoCatalog(collected, allowedExts)
    }

    private fun scanHttpOrWebDavRecursive(
        dirUrl: String,
        parentPath: String,
        depth: Int,
        allowedExts: Set<String>,
        headers: Map<String, String>,
        visited: MutableSet<String>,
        out: MutableList<RawDiscoveredFile>
    ) {
        if (depth > 3 || out.size > 1000 || !visited.add(dirUrl)) return

        val entries = tryPropfindDirectory(dirUrl, headers) ?: tryHtmlAutoindexDirectory(dirUrl, headers) ?: return

        for ((entryName, entryUrl, isDirectory) in entries) {
            val relPath = if (parentPath.isEmpty()) entryName else "$parentPath/$entryName"
            if (isDirectory) {
                scanHttpOrWebDavRecursive(normalizeDirUrl(entryUrl), relPath, depth + 1, allowedExts, headers, visited, out)
            } else if (isVideoFile(entryName, allowedExts) || isSubtitleFile(entryName)) {
                out.add(RawDiscoveredFile(name = entryName, path = relPath, url = entryUrl, headers = headers))
            }
        }
    }

    private fun tryPropfindDirectory(dirUrl: String, headers: Map<String, String>): List<Triple<String, String, Boolean>>? {
        return try {
            val propBody = """<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>"""
                .toRequestBody("application/xml; charset=utf-8".toMediaType())
            val reqBuilder = Request.Builder()
                .url(dirUrl)
                .method("PROPFIND", propBody)
                .header("Depth", "1")
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }

            http.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code != 207) return null
                val xml = resp.body?.string().orEmpty()
                val doc = Jsoup.parse(xml, "", org.jsoup.parser.Parser.xmlParser())
                val baseUri = URI(dirUrl)
                val basePathNorm = baseUri.rawPath.trimEnd('/')

                val results = ArrayList<Triple<String, String, Boolean>>()
                for (responseEl in doc.select("response, D|response, d|response")) {
                    val href = responseEl.selectFirst("href, D|href, d|href")?.text()?.trim().orEmpty()
                    if (href.isBlank()) continue
                    val resolvedUri = baseUri.resolve(href)
                    val itemPathNorm = resolvedUri.rawPath.trimEnd('/')
                    if (itemPathNorm.equals(basePathNorm, ignoreCase = true)) continue

                    val isCollection = responseEl.selectFirst("collection, D|collection, d|collection") != null || href.endsWith("/")
                    val rawSegment = itemPathNorm.substringAfterLast('/')
                    val decodedName = decodeUrlSegment(rawSegment)
                    if (decodedName.isBlank() || decodedName.startsWith(".")) continue
                    results.add(Triple(decodedName, resolvedUri.toString(), isCollection))
                }
                results
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun tryHtmlAutoindexDirectory(dirUrl: String, headers: Map<String, String>): List<Triple<String, String, Boolean>>? {
        val html = httpGet(dirUrl, headers) ?: return null
        return try {
            val baseUri = URI(dirUrl)
            val doc = Jsoup.parse(html, dirUrl)
            val results = ArrayList<Triple<String, String, Boolean>>()

            for (a in doc.select("a[href]")) {
                val rawHref = a.attr("href").trim()
                if (rawHref.isBlank() || rawHref.startsWith("?") || rawHref.startsWith("#") ||
                    rawHref == "../" || rawHref == ".." || rawHref == "/"
                ) continue

                val resolved = try { baseUri.resolve(rawHref) } catch (_: Throwable) { continue }
                if (!resolved.host.equals(baseUri.host, ignoreCase = true)) continue
                if (!resolved.rawPath.startsWith(baseUri.rawPath)) continue
                if (resolved.rawPath.trimEnd('/') == baseUri.rawPath.trimEnd('/')) continue

                val isDir = rawHref.endsWith("/")
                val seg = resolved.rawPath.trimEnd('/').substringAfterLast('/')
                val decodedName = decodeUrlSegment(seg)
                if (decodedName.isBlank() || decodedName.startsWith(".")) continue
                results.add(Triple(decodedName, resolved.toString(), isDir))
            }
            results.distinctBy { it.second }
        } catch (_: Throwable) {
            null
        }
    }

    // =========================================================================
    // 4) SMART FOLDER-FIRST GROUPING (TMDB FROM FOLDER NAME + .geo EPISODES)
    // =========================================================================
    private data class PreparedVideoItem(
        val raw: RawDiscoveredFile,
        val folderCtx: FolderContext,
        val mediaFile: MediaStreamFile
    )

    private fun groupRawFilesIntoCatalog(
        rawFiles: List<RawDiscoveredFile>,
        allowedExts: Set<String>
    ): List<PersonalCatalogItem> {
        if (rawFiles.isEmpty()) return emptyList()

        val videos = rawFiles.filter { isVideoFile(it.name, allowedExts) }
        val subtitles = rawFiles.filter { isSubtitleFile(it.name) }
        if (videos.isEmpty()) return emptyList()

        val subsByDir = subtitles.groupBy { it.path.substringBeforeLast('/', "") }
        val videosCountByDir = videos.groupingBy { it.path.substringBeforeLast('/', "") }.eachCount()

        val folderBuckets = LinkedHashMap<String, MutableList<PreparedVideoItem>>()
        val looseRootVideos = ArrayList<PreparedVideoItem>()

        for (vf in videos) {
            val dir = vf.path.substringBeforeLast('/', "")
            val baseStem = vf.name.substringBeforeLast('.')
            val singleVideoInDir = (videosCountByDir[dir] ?: 0) == 1
            val matchedSubs = matchSubtitlesForVideo(baseStem, subsByDir[dir].orEmpty(), singleVideoInDir)
            val folderCtx = analyzeFolderHierarchy(vf.path)

            val mediaFile = MediaStreamFile(
                rawName = vf.name,
                relativePath = vf.path,
                streamUrl = vf.url,
                headers = vf.headers,
                qualityHint = inferQualityFromName("${vf.path}/${vf.name}"),
                subtitles = matchedSubs
            )
            val prepared = PreparedVideoItem(vf, folderCtx, mediaFile)

            if (folderCtx.contentFolderName != null) {
                val key = folderCtx.contentFolderName.trim().lowercase(Locale.ROOT)
                folderBuckets.getOrPut(key) { ArrayList() }.add(prepared)
            } else {
                looseRootVideos.add(prepared)
            }
        }

        val seriesResult = ArrayList<PersonalCatalogItem.Series>()
        val moviesResult = ArrayList<PersonalCatalogItem.Movie>()

        // A) Folder-organized items: TMDB title ALWAYS comes strictly from the folder name!
        for ((bIdx, entry) in folderBuckets.entries.withIndex()) {
            val itemsInFolder = entry.value
            val rawFolderName = itemsInFolder.first().folderCtx.contentFolderName!!
            val (cleanFolderTitle, folderYear) = cleanFolderTitleAndYear(rawFolderName)

            val hasSeriesCategory = itemsInFolder.any { it.folderCtx.categoryHint == CategoryFolderHint.SERIES }
            val hasMovieCategory = itemsInFolder.all { it.folderCtx.categoryHint == CategoryFolderHint.MOVIE }
            val hasSeasonSubfolder = itemsInFolder.any { it.folderCtx.folderSeasonNumber != null }
            val anyExplicitEpisodeName = itemsInFolder.any { parseExplicitEpisodeFromFileName(it.raw.name) != null }
            val multipleFiles = itemsInFolder.size >= 2

            val isSeries = hasSeriesCategory || hasSeasonSubfolder || anyExplicitEpisodeName || (multipleFiles && !hasMovieCategory)

            if (isSeries) {
                val sortedRaw = itemsInFolder.sortedBy { naturalSortKey(it.raw.path) }
                // Merge multiple quality files for the same explicit (season, episode) into one episode with multiple sources!
                val groupedBySe = LinkedHashMap<Pair<Int, Int>, MutableList<MediaStreamFile>>()
                var fallbackSeq = 1

                for (item in sortedRaw) {
                    val stem = item.raw.name.substringBeforeLast('.')
                    val explicit = parseExplicitEpisodeFromFileName(item.raw.name)
                    val pureNumericEp = Regex("""^0*(\d{1,3})$""").find(stem.trim())?.groupValues?.get(1)?.toIntOrNull()

                    val seasonNum = explicit?.first ?: item.folderCtx.folderSeasonNumber ?: 1
                    val key = if (explicit != null || pureNumericEp != null) {
                        seasonNum to (explicit?.second ?: pureNumericEp!!)
                    } else {
                        var candidate = seasonNum to fallbackSeq
                        while (groupedBySe.containsKey(candidate)) {
                            fallbackSeq++
                            candidate = seasonNum to fallbackSeq
                        }
                        fallbackSeq++
                        candidate
                    }
                    groupedBySe.getOrPut(key) { ArrayList() }.add(item.mediaFile)
                }

                val finalEpisodes = groupedBySe.entries
                    .sortedWith(compareBy({ it.key.first }, { it.key.second }))
                    .map { (se, mediaList) ->
                        val sortedSources = mediaList.sortedWith(
                            compareByDescending<MediaStreamFile> { it.qualityHint }
                                .thenBy { naturalSortKey(it.rawName) }
                        )
                        SeriesEpisodeEntry(
                            season = se.first,
                            episode = se.second,
                            title = "",
                            sources = sortedSources
                        )
                    }

                seriesResult.add(
                    PersonalCatalogItem.Series(
                        id = "folder_series_${entry.key.hashCode()}",
                        cleanTitle = cleanFolderTitle,
                        yearHint = folderYear,
                        episodes = finalEpisodes
                    )
                )
            } else {
                // Movie folder (supports single file OR multiple quality files like `Verity/2160p.geo` + `Verity/1080p.geo`!)
                val dirPath = itemsInFolder.first().raw.path.substringBeforeLast('/', "")
                val folderSubs = subsByDir[dirPath].orEmpty().map { sub ->
                    val subStem = sub.name.substringBeforeLast('.').lowercase(Locale.ROOT)
                    val lang = when {
                        subStem.contains("en") || subStem.contains("eng") -> "English"
                        else -> "Türkçe"
                    }
                    SubtitleTrack(langLabel = lang, url = sub.url, headers = sub.headers)
                }

                val sortedSources = itemsInFolder
                    .map { it.mediaFile }
                    .map { mf ->
                        if (mf.subtitles.isEmpty() && folderSubs.isNotEmpty()) mf.copy(subtitles = folderSubs) else mf
                    }
                    .sortedWith(
                        compareByDescending<MediaStreamFile> { it.qualityHint }
                            .thenBy { naturalSortKey(it.rawName) }
                    )

                moviesResult.add(
                    PersonalCatalogItem.Movie(
                        id = "folder_movie_${entry.key.hashCode()}",
                        cleanTitle = cleanFolderTitle,
                        yearHint = folderYear,
                        sources = sortedSources
                    )
                )
            }
        }

        // B) Fallback for loose files placed directly in root without a content folder
        val looseSeriesBuckets = LinkedHashMap<String, MutableList<Pair<String, SeriesEpisodeEntry>>>()
        val looseSeriesYears = HashMap<String, Int?>()

        for ((lIdx, item) in looseRootVideos.withIndex()) {
            val stem = item.raw.name.substringBeforeLast('.')
            val explicit = parseExplicitEpisodeFromFileName(item.raw.name)
            if (explicit != null) {
                val (seasonNum, epNum, matchStartIdx) = explicit
                val prefix = if (matchStartIdx > 1) stem.substring(0, matchStartIdx) else stem
                val (seriesTitle, yr) = cleanMediaTitleAndYear(prefix)
                val key = seriesTitle.lowercase(Locale.ROOT)
                if (yr != null && looseSeriesYears[key] == null) looseSeriesYears[key] = yr
                looseSeriesBuckets.getOrPut(key) { ArrayList() }.add(
                    seriesTitle to SeriesEpisodeEntry(
                        season = seasonNum ?: 1,
                        episode = epNum,
                        title = "",
                        sources = listOf(item.mediaFile)
                    )
                )
            } else {
                val (movieTitle, yr) = cleanMediaTitleAndYear(stem)
                moviesResult.add(
                    PersonalCatalogItem.Movie(
                        id = "root_movie_${lIdx}_${item.raw.url.hashCode()}",
                        cleanTitle = movieTitle,
                        yearHint = yr,
                        sources = listOf(item.mediaFile)
                    )
                )
            }
        }

        for ((sIdx, entry) in looseSeriesBuckets.entries.withIndex()) {
            val title = entry.value.first().first
            val eps = entry.value.map { it.second }.sortedWith(compareBy({ it.season }, { it.episode }))
            seriesResult.add(
                PersonalCatalogItem.Series(
                    id = "root_series_${sIdx}_${entry.key.hashCode()}",
                    cleanTitle = title,
                    yearHint = looseSeriesYears[entry.key],
                    episodes = eps
                )
            )
        }

        return seriesResult + moviesResult
    }

    /**
     * Extracts content folder name (used exclusively for TMDB lookup!), optional category wrapper
     * ("Filmler"/"Diziler"), and optional season subfolder ("Sezon 1"/"Season 2").
     */
    private fun analyzeFolderHierarchy(fullPath: String): FolderContext {
        val segments = fullPath.split('/').map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.size < 2) {
            return FolderContext(contentFolderName = null, categoryHint = null, folderSeasonNumber = null)
        }
        val dirs = segments.dropLast(1).toMutableList()

        var categoryHint: CategoryFolderHint? = null
        val firstLower = dirs.first().lowercase(Locale.ROOT)
        if (firstLower in MOVIE_WRAPPER_FOLDERS && dirs.size >= 2) {
            categoryHint = CategoryFolderHint.MOVIE
            dirs.removeAt(0)
        } else if (firstLower in SERIES_WRAPPER_FOLDERS && dirs.size >= 2) {
            categoryHint = CategoryFolderHint.SERIES
            dirs.removeAt(0)
        }

        var seasonNum: Int? = null
        if (dirs.size >= 2) {
            val lastDir = dirs.last()
            val sMatch = SEASON_FOLDER_REGEX.find(lastDir)
            if (sMatch != null) {
                val numStr = sMatch.groupValues.drop(1).firstOrNull { it.isNotEmpty() }
                seasonNum = numStr?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                dirs.removeAt(dirs.lastIndex)
            }
        }

        val contentFolder = dirs.lastOrNull()?.takeIf { it.isNotBlank() }
        return FolderContext(
            contentFolderName = contentFolder,
            categoryHint = categoryHint,
            folderSeasonNumber = seasonNum
        )
    }

    /**
     * Parses Turkish & international episode markers from filenames like:
     * `1.bolum.geo`, `1.bölüm.geo`, `02_bolum.geo`, `bolum.3.geo`, `bölüm 4.geo`,
     * `2.sezon.5.bolum.geo`, `S01E02.geo`, `S1B3.geo`, `1x04.geo`, `ep5.geo`, `e06.geo`.
     * Returns Triple(seasonOrNull, episodeNumber, matchStartIndex).
     */
    private fun parseExplicitEpisodeFromFileName(fileName: String): Triple<Int?, Int, Int>? {
        val stem = fileName.substringBeforeLast('.')

        // 1) Season + Episode: S01E02, S1B2, 2.sezon.5.bolum, 1x02
        Regex("""(?i)\bS(\d{1,2})[\s._-]*[EB](\d{1,3})\b""").find(stem)?.let { m ->
            return Triple(m.groupValues[1].toIntOrNull() ?: 1, m.groupValues[2].toIntOrNull() ?: 1, m.range.first)
        }
        Regex("""(?i)(\d{1,2})[\s._-]*sezon[\s._-]*(\d{1,3})[\s._-]*b[öo]l[üu]m""").find(stem)?.let { m ->
            return Triple(m.groupValues[1].toIntOrNull() ?: 1, m.groupValues[2].toIntOrNull() ?: 1, m.range.first)
        }
        Regex("""(?i)\b(\d{1,2})x(\d{1,3})\b""").find(stem)?.let { m ->
            return Triple(m.groupValues[1].toIntOrNull() ?: 1, m.groupValues[2].toIntOrNull() ?: 1, m.range.first)
        }

        // 2) Turkish "1.bolum", "01.bölüm", "1_bolum", "1-bolum", "1 bolum"
        Regex("""(?i)(?:^|[\s._-])0*(\d{1,3})[\s._-]*b[öo]l[üu]m\b""").find(stem)?.let { m ->
            return Triple(null, m.groupValues[1].toIntOrNull() ?: 1, m.range.first)
        }
        // 3) Turkish/English "bolum 1", "bolum.1", "bölüm_2", "episode 3", "ep.4", "ep4", "e05", "b05"
        Regex("""(?i)(?:^|[\s._-])(?:b[öo]l[üu]m|episode|ep|blm)[\s._-]*0*(\d{1,3})\b""").find(stem)?.let { m ->
            return Triple(null, m.groupValues[1].toIntOrNull() ?: 1, m.range.first)
        }
        Regex("""(?i)^[eb]0*(\d{1,3})$""").find(stem.trim())?.let { m ->
            return Triple(null, m.groupValues[1].toIntOrNull() ?: 1, m.range.first)
        }

        return null
    }

    private fun cleanFolderTitleAndYear(folderName: String): Pair<String, Int?> {
        val yearInParens = Regex("""[\(\[]\s*((?:19|20)\d{2})\s*[\)\]]""").find(folderName)?.groupValues?.get(1)?.toIntOrNull()
        var t = folderName
            .replace(Regex("""[\(\[]\s*(?:19|20)\d{2}\s*[\)\]]"""), " ")
            .replace('_', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim('-', ':', '|')

        if (yearInParens != null) {
            return (t.ifBlank { folderName.trim() }) to yearInParens
        }
        // Check trailing year like "Inception 2010" or "Inception.2010"
        val dotted = t.replace('.', ' ')
        val trailingYear = Regex("""^(.*?\S)\s+((?:19|20)\d{2})$""").find(dotted)
        if (trailingYear != null && trailingYear.groupValues[1].length >= 2) {
            return trailingYear.groupValues[1].trim().trim('-', '.') to trailingYear.groupValues[2].toIntOrNull()
        }
        return (t.ifBlank { folderName.trim() }) to null
    }

    private fun naturalSortKey(s: String): String {
        return Regex("""\d+""").replace(s.lowercase(Locale.ROOT)) { m ->
            m.value.padStart(6, '0')
        }
    }

    private fun matchSubtitlesForVideo(
        videoStem: String,
        dirSubs: List<RawDiscoveredFile>,
        singleVideoInDir: Boolean
    ): List<SubtitleTrack> {
        if (dirSubs.isEmpty()) return emptyList()
        val normVideo = videoStem.lowercase(Locale.ROOT)
        return dirSubs.mapNotNull { sub ->
            val subStem = sub.name.substringBeforeLast('.').lowercase(Locale.ROOT)
            val stemMatches = subStem == normVideo ||
                subStem.startsWith("$normVideo.") ||
                subStem.startsWith("${normVideo}_") ||
                subStem.startsWith("$normVideo-")
            // In a single-video movie folder (e.g. "Inception/film.geo" + "Inception/turkce.srt"), pair automatically!
            if (stemMatches || singleVideoInDir) {
                val hint = if (stemMatches) subStem.removePrefix(normVideo).trim('.', '_', '-', ' ') else subStem
                val lang = when {
                    hint.contains("tr") || hint.contains("tur") || hint.contains("türk") -> "Türkçe"
                    hint.contains("en") || hint.contains("eng") -> "English"
                    hint.isNotBlank() && stemMatches -> hint.uppercase(Locale.ROOT)
                    else -> "Türkçe"
                }
                SubtitleTrack(langLabel = lang, url = sub.url, headers = sub.headers)
            } else null
        }
    }

    private fun cleanMediaTitleAndYear(raw: String): Pair<String, Int?> {
        val replaced = raw.replace('.', ' ').replace('_', ' ')
        val yearMatch = Regex("""\b((?:19|20)\d{2})\b""").find(replaced)
        val year = yearMatch?.groupValues?.get(1)?.toIntOrNull()

        var cut = if (yearMatch != null && yearMatch.range.first >= 2) {
            replaced.substring(0, yearMatch.range.first)
        } else {
            replaced
        }
        cut = TECH_NOISE_REGEX.replace(cut, " ")
        cut = cut.replace(Regex("""\[.*?]|\(.*?\)"""), " ")
        val finalTitle = cut.replace(Regex("""\s+"""), " ").trim().trim('-', ':', '|')
        return (if (finalTitle.length >= 2) finalTitle else raw.trim()) to year
    }

    private fun inferQualityFromName(name: String): Int {
        val lower = name.lowercase(Locale.ROOT)
        return when {
            lower.contains("2160p") || lower.contains("4k") || lower.contains("uhd") -> 2160
            lower.contains("1440p") || lower.contains("2k") -> 1440
            lower.contains("1080p") || lower.contains("fhd") -> 1080
            lower.contains("720p") -> 720
            lower.contains("480p") -> 480
            else -> 1080
        }
    }

    private fun buildAuthHeadersMap(): Map<String, String> {
        val auth = prefs.buildBasicAuthHeader() ?: return emptyMap()
        return mapOf("Authorization" to auth)
    }

    private fun normalizeDirUrl(url: String): String {
        val t = url.trim()
        return if (t.endsWith("/")) t else "$t/"
    }

    private fun decodeUrlSegment(s: String): String {
        return try {
            URLDecoder.decode(s, "UTF-8")
        } catch (_: Throwable) {
            s
        }
    }

    private fun httpGet(url: String, headers: Map<String, String>): String? {
        return try {
            val b = Request.Builder().url(url).get()
            headers.forEach { (k, v) -> b.header(k, v) }
            http.newCall(b.build()).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val DISK_CACHE_PREFS = "deporen_catalog_disk_cache_v2"
        private const val DISK_KEY_SIG = "sig"
        private const val DISK_KEY_TS = "ts"
        private const val DISK_KEY_JSON = "json"
        private const val CACHE_TTL_MS = 2 * 60_000L
        private const val TOKEN_REFRESH_TTL_MS = 40 * 60_000L
        private val SUB_EXTS = setOf("srt", "vtt", "ass", "ssa")
        private val MOVIE_WRAPPER_FOLDERS = setOf("filmler", "film", "movies", "movie")
        private val SERIES_WRAPPER_FOLDERS = setOf("diziler", "dizi", "series", "tv", "shows", "anime", "animeler")
        private val SEASON_FOLDER_REGEX = Regex(
            """(?i)^(?:(?:season|sezon|s)[\s._-]*0*(\d{1,2})|0*(\d{1,2})[\s._-]*\.?[\s._-]*sezon)(?:[\s._\-(\[].*)?$"""
        )
        private val TECH_NOISE_REGEX = Regex(
            """(?i)\b(2160p|1080p|720p|480p|4k|uhd|hdr|dv|web-dl|webrip|bluray|brrip|hdrip|x264|x265|h264|h265|hevc|10bit|aac|ac3|eac3|dts|atmos|dual|tr|eng|turkce|dublaj|altyazili)\b.*$"""
        )
    }
}
