package com.gokberkeren.hesapren

import android.app.Activity
import android.content.Context
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.plugins.SitePlugin
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class CloudProfileSummary(
    val exists: Boolean,
    val repoCount: Int = 0,
    val pluginCount: Int = 0,
    val hasSettings: Boolean = false,
    val updatedAtText: String = "",
    val deviceLabel: String = "",
    val contentHash: String = "",
    val error: String? = null
)

data class AutoBackupOutcome(
    val uploaded: Boolean,
    val reason: String,
    val repoCount: Int = 0,
    val pluginCount: Int = 0
)

data class RestoreReport(
    val reposAdded: Int,
    val pluginsInstalled: Int,
    val pluginsSkippedExisting: Int,
    val pluginsFailed: Int,
    val settingsRestored: Boolean,
    val error: String? = null
)

private data class LocalSnapshot(
    val reposArr: JSONArray,
    val pluginsArr: JSONArray,
    val settingsObj: JSONObject?,
    val contentHash: String
)

class HesapSyncEngine(
    context: Context,
    private val prefs: HesapPrefs
) {

    private val appContext = context.applicationContext
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun inspectCloudProfile(slot: ProfileSlot = prefs.profileSlot): CloudProfileSummary =
        withContext(Dispatchers.IO) {
            val url = prefs.resolveProfileUrl(slot)
                ?: return@withContext CloudProfileSummary(false, error = "Sunucu/Kısa Kod ve 6 haneli PIN gerekli")
            try {
                http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext CloudProfileSummary(false, error = "Bulut hatası (HTTP ${resp.code})")
                    }
                    val body = resp.body?.string()?.trim().orEmpty()
                    if (body.isBlank() || body == "null") {
                        return@withContext CloudProfileSummary(exists = false)
                    }
                    val root = JSONObject(body)
                    val repos = root.optJSONArray("repos")?.length() ?: 0
                    val plugins = root.optJSONArray("plugins")?.length() ?: 0
                    val settingsObj = root.optJSONObject("supErenSettings")
                    val hasSettings = settingsObj != null && settingsObj.length() > 0
                    val ts = root.optLong("updatedAtMs", 0L)
                    val dateStr = if (ts > 0L) {
                        SimpleDateFormat("d MMM HH:mm", Locale("tr", "TR")).format(Date(ts))
                    } else ""
                    val dev = root.optString("deviceLabel", "")
                    val hash = root.optString("contentHash", "")
                    CloudProfileSummary(
                        exists = true,
                        repoCount = repos,
                        pluginCount = plugins,
                        hasSettings = hasSettings,
                        updatedAtText = dateStr,
                        deviceLabel = dev,
                        contentHash = hash
                    )
                }
            } catch (t: Throwable) {
                CloudProfileSummary(false, error = "Bağlantı hatası: ${t.message ?: "çevrimdışı"}")
            }
        }

    /**
     * Startup auto-backup:
     * 1. Runs only if configured & autoBackupOnStart is enabled.
     * 2. Computes deterministic SHA-256 fingerprint of repos + plugins (+ SupEren settings).
     * 3. If unchanged from last backup -> skips immediately (zero Firebase writes, no stacking).
     * 4. Safety guard: if device has <= 2 plugins OR fewer than half of cloud's plugin count -> skips so a fresh/reset device never overwrites a full cloud backup.
     * 5. Otherwise overwrites the single Firebase slot via PUT (never duplicates records).
     */
    suspend fun autoBackupIfNeeded(slot: ProfileSlot = prefs.profileSlot): AutoBackupOutcome =
        withContext(Dispatchers.IO) {
            val url = prefs.resolveProfileUrl(slot)
                ?: return@withContext AutoBackupOutcome(false, "Hesap yapılandırılmamış")

            val timeTag = SimpleDateFormat("HH:mm", Locale("tr", "TR")).format(Date())
            try {
                val snapshot = buildLocalSnapshot(fetchRepoCatalog = false)
                val localPlugins = snapshot.pluginsArr.length()
                val localRepos = snapshot.reposArr.length()

                // Safety guard 1: empty / freshly reset device (e.g. only Hesap.Ren installed)
                if (localPlugins <= 2) {
                    val msg = "Koruma kilidi ($timeTag): Cihazda $localPlugins eklenti var, bulut ezilmedi"
                    prefs.lastAutoBackupStatus = msg
                    return@withContext AutoBackupOutcome(false, msg, localRepos, localPlugins)
                }

                // Fast local diff check (no network needed if nothing changed since last backup)
                val lastLocalHash = prefs.getLastBackupHash(slot)
                if (lastLocalHash.isNotEmpty() && lastLocalHash == snapshot.contentHash) {
                    val msg = "Değişiklik yok ($timeTag) • Güncel"
                    prefs.lastAutoBackupStatus = msg
                    return@withContext AutoBackupOutcome(false, msg, localRepos, localPlugins)
                }

                // Check cloud state before writing (empty-device guard + cloud hash dedupe)
                val cloud = inspectCloudProfile(slot)
                if (cloud.error != null) {
                    val msg = "Kontrol edilemedi ($timeTag): ${cloud.error}"
                    prefs.lastAutoBackupStatus = msg
                    return@withContext AutoBackupOutcome(false, msg, localRepos, localPlugins)
                }

                if (cloud.exists) {
                    if (cloud.contentHash.isNotEmpty() && cloud.contentHash == snapshot.contentHash) {
                        prefs.setLastBackupHash(slot, snapshot.contentHash)
                        val msg = "Bulutla aynı ($timeTag) • Güncel"
                        prefs.lastAutoBackupStatus = msg
                        return@withContext AutoBackupOutcome(false, msg, localRepos, localPlugins)
                    }
                    // Safety guard 2: local plugin count dropped below half of cloud count
                    if (cloud.pluginCount > 2 && localPlugins * 2 < cloud.pluginCount) {
                        val msg = "Koruma kilidi ($timeTag): Yerel ($localPlugins) < Bulut (${cloud.pluginCount})/2, ezilmedi"
                        prefs.lastAutoBackupStatus = msg
                        return@withContext AutoBackupOutcome(false, msg, localRepos, localPlugins)
                    }
                }

                // Something genuinely changed -> build full snapshot (with repo catalog URLs) & PUT once
                val fullSnapshot = buildLocalSnapshot(fetchRepoCatalog = true)
                val nowMs = System.currentTimeMillis()
                val root = buildPayloadJson(slot, fullSnapshot, nowMs)
                // Store lightweight fingerprint as contentHash so next startup's fast check matches!
                root.put("contentHash", snapshot.contentHash)

                val req = Request.Builder()
                    .url(url)
                    .put(root.toString().toRequestBody(jsonMedia))
                    .build()

                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val msg = "Yükleme hatası ($timeTag): HTTP ${resp.code}"
                        prefs.lastAutoBackupStatus = msg
                        return@withContext AutoBackupOutcome(false, msg, localRepos, localPlugins)
                    }
                }

                prefs.setLastBackupHash(slot, snapshot.contentHash)
                val msg = "Güncellendi ($timeTag): $localRepos depo, $localPlugins eklenti"
                prefs.lastAutoBackupStatus = msg
                AutoBackupOutcome(true, msg, localRepos, localPlugins)
            } catch (t: Throwable) {
                val msg = "Otomatik yedek hatası ($timeTag): ${t.message ?: "çevrimdışı"}"
                prefs.lastAutoBackupStatus = msg
                AutoBackupOutcome(false, msg)
            }
        }

    suspend fun backupCurrentDevice(
        slot: ProfileSlot = prefs.profileSlot,
        onProgress: (String) -> Unit
    ): Result<CloudProfileSummary> = withContext(Dispatchers.IO) {
        val url = prefs.resolveProfileUrl(slot)
            ?: return@withContext Result.failure(IllegalStateException("Önce kısa kod (veya Firebase URL) ve 6 haneli PIN girin."))

        try {
            onProgress("📦 Depolar ve aktif eklentiler okunuyor...")
            // Compute fast hash first so startup auto-backup matches this exact state
            val fastHash = buildLocalSnapshot(fetchRepoCatalog = false).contentHash
            val fullSnapshot = buildLocalSnapshot(fetchRepoCatalog = true)

            if (prefs.includeSupErenSettings) {
                onProgress("⚙️ SupEren eklenti ayarları paketleniyor...")
            }

            val nowMs = System.currentTimeMillis()
            val root = buildPayloadJson(slot, fullSnapshot, nowMs)
            root.put("contentHash", fastHash)

            onProgress("☁️ Buluta yükleniyor (${fullSnapshot.reposArr.length()} depo, ${fullSnapshot.pluginsArr.length()} eklenti)...")
            val req = Request.Builder()
                .url(url)
                .put(root.toString().toRequestBody(jsonMedia))
                .build()

            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Buluta yazılamadı (HTTP ${resp.code})"))
                }
            }

            prefs.setLastBackupHash(slot, fastHash)
            val dateStr = SimpleDateFormat("d MMM HH:mm", Locale("tr", "TR")).format(Date(nowMs))
            Result.success(
                CloudProfileSummary(
                    exists = true,
                    repoCount = fullSnapshot.reposArr.length(),
                    pluginCount = fullSnapshot.pluginsArr.length(),
                    hasSettings = prefs.includeSupErenSettings,
                    updatedAtText = dateStr,
                    deviceLabel = prefs.deviceLabel(),
                    contentHash = fastHash
                )
            )
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private suspend fun buildLocalSnapshot(fetchRepoCatalog: Boolean): LocalSnapshot {
        val repos = RepositoryManager.getRepositories().sortedBy { it.url.lowercase(Locale.ROOT) }
        val installedPlugins = PluginManager.getPluginsOnline().sortedBy { it.internalName.lowercase(Locale.ROOT) }

        val pluginToRepoUrl = HashMap<String, String>()
        val pluginToDownloadUrl = HashMap<String, String>()
        if (fetchRepoCatalog) {
            for (repo in repos) {
                val wrappers = try { RepositoryManager.getRepoPlugins(repo) } catch (_: Throwable) { null }
                if (wrappers != null) {
                    for (w in wrappers) {
                        val sp = w.plugin
                        val key = "${sp.internalName.lowercase(Locale.ROOT)}|${sp.url}"
                        pluginToRepoUrl[key] = repo.url
                        pluginToRepoUrl[sp.internalName.lowercase(Locale.ROOT)] = repo.url
                        pluginToDownloadUrl[sp.internalName.lowercase(Locale.ROOT)] = sp.url
                    }
                }
            }
        }

        val reposArr = JSONArray()
        val fpBuilder = StringBuilder("v2|repos:")
        for (r in repos) {
            val ro = JSONObject()
            ro.put("name", r.name)
            ro.put("url", r.url)
            if (!r.iconUrl.isNullOrBlank()) ro.put("iconUrl", r.iconUrl)
            if (!r.description.isNullOrBlank()) ro.put("description", r.description)
            reposArr.put(ro)
            fpBuilder.append(r.url.trim().lowercase(Locale.ROOT)).append(';')
        }

        fpBuilder.append("|plugins:")
        val pluginsArr = JSONArray()
        val seenPlugins = HashSet<String>()
        for (p in installedPlugins) {
            val nameKey = p.internalName.lowercase(Locale.ROOT)
            val pUrl = p.url?.takeIf { it.startsWith("http") } ?: pluginToDownloadUrl[nameKey].orEmpty()
            val repoUrl = pluginToRepoUrl["$nameKey|$pUrl"] ?: pluginToRepoUrl[nameKey].orEmpty()
            val dedupeKey = "$nameKey|$repoUrl"
            if (!seenPlugins.add(dedupeKey)) continue

            val po = JSONObject()
            po.put("internalName", p.internalName)
            po.put("url", pUrl)
            po.put("repoUrl", repoUrl)
            po.put("version", p.version)
            pluginsArr.put(po)

            // Fingerprint uses stable fields only (independent of fetchRepoCatalog)
            fpBuilder.append(nameKey).append(':').append(p.version).append(';')
        }

        val settingsObj = if (prefs.includeSupErenSettings) exportSupErenSettings() else null
        fpBuilder.append("|settings:")
        if (settingsObj != null) {
            appendCanonicalSettingsFingerprint(settingsObj, fpBuilder)
        } else {
            fpBuilder.append("off")
        }

        return LocalSnapshot(
            reposArr = reposArr,
            pluginsArr = pluginsArr,
            settingsObj = settingsObj,
            contentHash = sha256Hex(fpBuilder.toString())
        )
    }

    private fun buildPayloadJson(slot: ProfileSlot, snap: LocalSnapshot, nowMs: Long): JSONObject {
        val root = JSONObject()
        root.put("schema", "hesapren_v2")
        root.put("profileSlot", slot.id)
        root.put("updatedAtMs", nowMs)
        root.put("deviceLabel", prefs.deviceLabel())
        root.put("repos", snap.reposArr)
        root.put("plugins", snap.pluginsArr)
        if (snap.settingsObj != null) {
            root.put("supErenSettings", snap.settingsObj)
        }
        return root
    }

    private fun appendCanonicalSettingsFingerprint(all: JSONObject, sb: StringBuilder) {
        val fileNames = ArrayList<String>()
        val it = all.keys()
        while (it.hasNext()) fileNames.add(it.next())
        fileNames.sort()
        for (fn in fileNames) {
            sb.append(fn).append('{')
            val fObj = all.optJSONObject(fn) ?: continue
            val keys = ArrayList<String>()
            val kit = fObj.keys()
            while (kit.hasNext()) keys.add(kit.next())
            keys.sort()
            for (k in keys) {
                val typed = fObj.optJSONObject(k) ?: continue
                sb.append(k).append('=').append(typed.optString("t")).append(':').append(typed.opt("v")).append(',')
            }
            sb.append('}')
        }
    }

    private fun sha256Hex(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            out.append(String.format(Locale.ROOT, "%02x", b))
        }
        return out.toString()
    }

    suspend fun restoreToCurrentDevice(
        activity: Activity,
        slot: ProfileSlot = prefs.profileSlot,
        onProgress: (String) -> Unit
    ): RestoreReport = withContext(Dispatchers.IO) {
        val url = prefs.resolveProfileUrl(slot)
            ?: return@withContext RestoreReport(0, 0, 0, 0, false, "Önce kısa kod ve 6 haneli PIN girin.")

        try {
            onProgress("☁️ Bulut profili indiriliyor (${slot.label})...")
            val body = http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext RestoreReport(0, 0, 0, 0, false, "Bulut okunamadı (HTTP ${resp.code})")
                }
                resp.body?.string()?.trim().orEmpty()
            }
            if (body.isBlank() || body == "null") {
                return@withContext RestoreReport(0, 0, 0, 0, false, "'${slot.label}' profilinde henüz yedek bulunamadı.")
            }

            val root = JSONObject(body)
            val reposArr = root.optJSONArray("repos") ?: JSONArray()
            val pluginsArr = root.optJSONArray("plugins") ?: JSONArray()

            // 1) Add all backed-up repositories and collect fresh latest SitePlugin metadata
            var reposAdded = 0
            val freshByRepoAndName = HashMap<String, Pair<SitePlugin, String>>()
            val freshByName = HashMap<String, Pair<SitePlugin, String>>()
            val existingRepoUrls = RepositoryManager.getRepositories().map { it.url }.toSet()

            for (i in 0 until reposArr.length()) {
                val ro = reposArr.optJSONObject(i) ?: continue
                val rName = ro.optString("name", "").trim()
                val rUrl = ro.optString("url", "").trim()
                if (rUrl.isBlank()) continue
                val rIcon = ro.optString("iconUrl", "").takeIf { it.isNotBlank() }
                val rDesc = ro.optString("description", "").takeIf { it.isNotBlank() }

                onProgress("📂 Depo ekleniyor (${i + 1}/${reposArr.length()}): ${rName.ifBlank { rUrl }}")
                val repoData = RepositoryData(iconUrl = rIcon, name = rName.ifBlank { "Depo" }, url = rUrl, description = rDesc)
                if (rUrl !in existingRepoUrls) {
                    try {
                        RepositoryManager.addRepository(repoData)
                        reposAdded++
                    } catch (_: Throwable) {}
                }

                // Fetch latest plugins.json from this repo so we install up-to-date versions & hashes!
                val wrappers = try { RepositoryManager.getRepoPlugins(repoData) } catch (_: Throwable) { null }
                if (wrappers != null) {
                    for (w in wrappers) {
                        val sp = w.plugin
                        val nk = sp.internalName.lowercase(Locale.ROOT)
                        freshByRepoAndName["$rUrl|$nk"] = sp to rUrl
                        if (!freshByName.containsKey(nk)) {
                            freshByName[nk] = sp to rUrl
                        }
                    }
                }
            }

            // 2) Install every backed-up plugin across ALL repos!
            val alreadyInstalled = PluginManager.getPluginsOnline()
                .associateBy { it.internalName.lowercase(Locale.ROOT) }

            var installed = 0
            var skipped = 0
            var failed = 0
            val total = pluginsArr.length()

            for (i in 0 until total) {
                val po = pluginsArr.optJSONObject(i) ?: continue
                val internalName = po.optString("internalName", "").trim()
                if (internalName.isBlank()) continue
                val nk = internalName.lowercase(Locale.ROOT)

                // Never overwrite/unload HesapRen itself mid-restore
                if (nk == "hesapren") {
                    skipped++
                    continue
                }

                val savedUrl = po.optString("url", "").trim()
                val savedRepoUrl = po.optString("repoUrl", "").trim()
                val freshPair = freshByRepoAndName["$savedRepoUrl|$nk"] ?: freshByName[nk]
                val targetPluginUrl = freshPair?.first?.url?.takeIf { it.startsWith("http") } ?: savedUrl
                val targetHash = freshPair?.first?.fileHash
                val targetRepoUrl = freshPair?.second?.takeIf { it.isNotBlank() } ?: savedRepoUrl
                val targetVersion = freshPair?.first?.version ?: po.optInt("version", 1)

                val existing = alreadyInstalled[nk]
                if (existing != null && existing.version >= targetVersion) {
                    skipped++
                    continue
                }

                if (!targetPluginUrl.startsWith("http") || targetRepoUrl.isBlank()) {
                    failed++
                    continue
                }

                onProgress("⬇️ Kuruluyor (${i + 1}/$total): $internalName")
                val ok = try {
                    PluginManager.downloadPlugin(
                        activity = activity,
                        pluginUrl = targetPluginUrl,
                        pluginHash = targetHash,
                        internalName = internalName,
                        repositoryUrl = targetRepoUrl,
                        loadPlugin = true
                    )
                } catch (_: Throwable) {
                    false
                }
                if (ok) installed++ else failed++
            }

            // 3) Restore SupEren plugin settings (and sync account credentials into Senkron/Gunluk/Birlikte)
            var settingsRestored = false
            if (prefs.includeSupErenSettings) {
                val settingsObj = root.optJSONObject("supErenSettings")
                if (settingsObj != null && settingsObj.length() > 0) {
                    onProgress("⚙️ SupEren ayarları geri yükleniyor...")
                    importSupErenSettings(settingsObj)
                    settingsRestored = true
                }
                propagateCredentialsToSupErenPlugins()
            }

            // Record cloud hash locally so if user enables auto-backup later, no redundant upload happens
            val cloudHash = root.optString("contentHash", "")
            if (cloudHash.isNotEmpty()) {
                prefs.setLastBackupHash(slot, cloudHash)
            }

            RestoreReport(
                reposAdded = reposAdded,
                pluginsInstalled = installed,
                pluginsSkippedExisting = skipped,
                pluginsFailed = failed,
                settingsRestored = settingsRestored
            )
        } catch (t: Throwable) {
            RestoreReport(0, 0, 0, 0, false, "Geri yükleme hatası: ${t.message ?: "bilinmeyen hata"}")
        }
    }

    private fun exportSupErenSettings(): JSONObject {
        val all = JSONObject()
        for (prefName in SUPEREN_PREF_FILES) {
            val sp = appContext.getSharedPreferences(prefName, Context.MODE_PRIVATE)
            val entries = sp.all
            if (entries.isEmpty()) continue
            val fileObj = JSONObject()
            for ((k, v) in entries) {
                if (k in SKIPPED_DEVICE_KEYS || v == null) continue
                val typed = JSONObject()
                when (v) {
                    is Boolean -> { typed.put("t", "b"); typed.put("v", v) }
                    is Int -> { typed.put("t", "i"); typed.put("v", v) }
                    is Long -> { typed.put("t", "l"); typed.put("v", v) }
                    is Float -> { typed.put("t", "f"); typed.put("v", v.toDouble()) }
                    is String -> { typed.put("t", "s"); typed.put("v", v) }
                    else -> continue
                }
                fileObj.put(k, typed)
            }
            if (fileObj.length() > 0) {
                all.put(prefName, fileObj)
            }
        }
        return all
    }

    private fun importSupErenSettings(all: JSONObject) {
        val prefNames = all.keys()
        while (prefNames.hasNext()) {
            val prefName = prefNames.next()
            if (prefName !in SUPEREN_PREF_FILES) continue
            val fileObj = all.optJSONObject(prefName) ?: continue
            val editor = appContext.getSharedPreferences(prefName, Context.MODE_PRIVATE).edit()
            val keys = fileObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k in SKIPPED_DEVICE_KEYS) continue
                val typed = fileObj.optJSONObject(k) ?: continue
                when (typed.optString("t")) {
                    "b" -> editor.putBoolean(k, typed.optBoolean("v"))
                    "i" -> editor.putInt(k, typed.optInt("v"))
                    "l" -> editor.putLong(k, typed.optLong("v"))
                    "f" -> editor.putFloat(k, typed.optDouble("v").toFloat())
                    "s" -> editor.putString(k, typed.optString("v"))
                }
            }
            editor.apply()
        }
    }

    private fun propagateCredentialsToSupErenPlugins() {
        val srv = prefs.serverInput
        val pin = prefs.profilePin
        if (srv.isBlank()) return
        for (pName in listOf("bulut_senkron_prefs", "izleme_gunlugu_prefs", "birlikte_izle_prefs")) {
            val ed = appContext.getSharedPreferences(pName, Context.MODE_PRIVATE).edit()
            ed.putString("server_input", srv)
            if (pName != "birlikte_izle_prefs" && pin.length == 6) {
                ed.putString("profile_pin", pin)
            }
            ed.apply()
        }
    }

    companion object {
        private val SUPEREN_PREF_FILES = setOf(
            "birlikte_izle_prefs",
            "detay_plus_prefs",
            "fragman_izle_prefs",
            "sure_gosterge_prefs",
            "izleme_gunlugu_prefs",
            "kendi_sunucum_prefs_v1",
            "maraton_prefs_v1",
            "bulut_senkron_prefs",
            "superen_tema_prefs"
        )
        private val SKIPPED_DEVICE_KEYS = setOf("device_id", "client_id", "device_label")
    }
}
