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
    val error: String? = null
)

data class RestoreReport(
    val reposAdded: Int,
    val pluginsInstalled: Int,
    val pluginsSkippedExisting: Int,
    val pluginsFailed: Int,
    val settingsRestored: Boolean,
    val error: String? = null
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
                    CloudProfileSummary(
                        exists = true,
                        repoCount = repos,
                        pluginCount = plugins,
                        hasSettings = hasSettings,
                        updatedAtText = dateStr,
                        deviceLabel = dev
                    )
                }
            } catch (t: Throwable) {
                CloudProfileSummary(false, error = "Bağlantı hatası: ${t.message ?: "çevrimdışı"}")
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
            val repos = RepositoryManager.getRepositories()
            val installedPlugins = PluginManager.getPluginsOnline()

            // Build repo catalog index so we know which repo owns each installed plugin
            val pluginToRepoUrl = HashMap<String, String>()
            val pluginToDownloadUrl = HashMap<String, String>()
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

            val reposArr = JSONArray()
            for (r in repos) {
                val ro = JSONObject()
                ro.put("name", r.name)
                ro.put("url", r.url)
                if (!r.iconUrl.isNullOrBlank()) ro.put("iconUrl", r.iconUrl)
                if (!r.description.isNullOrBlank()) ro.put("description", r.description)
                reposArr.put(ro)
            }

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
            }

            val nowMs = System.currentTimeMillis()
            val root = JSONObject()
            root.put("schema", "hesapren_v1")
            root.put("profileSlot", slot.id)
            root.put("updatedAtMs", nowMs)
            root.put("deviceLabel", prefs.deviceLabel())
            root.put("repos", reposArr)
            root.put("plugins", pluginsArr)

            if (prefs.includeSupErenSettings) {
                onProgress("⚙️ SupEren eklenti ayarları paketleniyor...")
                root.put("supErenSettings", exportSupErenSettings())
            }

            onProgress("☁️ Buluta yükleniyor (${reposArr.length()} depo, ${pluginsArr.length()} eklenti)...")
            val req = Request.Builder()
                .url(url)
                .put(root.toString().toRequestBody(jsonMedia))
                .build()

            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Buluta yazılamadı (HTTP ${resp.code})"))
                }
            }

            val dateStr = SimpleDateFormat("d MMM HH:mm", Locale("tr", "TR")).format(Date(nowMs))
            Result.success(
                CloudProfileSummary(
                    exists = true,
                    repoCount = reposArr.length(),
                    pluginCount = pluginsArr.length(),
                    hasSettings = prefs.includeSupErenSettings,
                    updatedAtText = dateStr,
                    deviceLabel = prefs.deviceLabel()
                )
            )
        } catch (t: Throwable) {
            Result.failure(t)
        }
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
