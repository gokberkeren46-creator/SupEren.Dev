package com.gokberkeren.hesapren

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.plugins.SitePlugin
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.cloudstream3.utils.DataStore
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

data class CloudDeviceSummary(
    val deviceKey: String,
    val displayName: String,
    val repoCount: Int = 0,
    val pluginCount: Int = 0,
    val hasSettings: Boolean = false,
    val hasCloudStreamSettings: Boolean = false,
    val updatedAtMs: Long = 0L,
    val updatedAtText: String = "",
    val contentHash: String = ""
)

data class AutoBackupOutcome(
    val uploaded: Boolean,
    val reason: String,
    val deviceName: String = "",
    val repoCount: Int = 0,
    val pluginCount: Int = 0,
    val changedSummary: String = ""
)

data class RestoreReport(
    val reposAdded: Int,
    val pluginsInstalled: Int,
    val pluginsSkippedExisting: Int,
    val pluginsFailed: Int,
    val settingsRestored: Boolean,
    val error: String? = null,
    val cloudStreamRestored: Boolean = false,
    val csSettingsCount: Int = 0,
    val csDataStoreCount: Int = 0,
    val supErenFilesCount: Int = 0
)

private data class LocalSnapshot(
    val reposArr: JSONArray,
    val pluginsArr: JSONArray,
    val settingsObj: JSONObject?,
    val csSettingsArr: JSONArray?,
    val csDataStoreArr: JSONArray?,
    val contentHash: String,
    val sectionHashesJson: String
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

    suspend fun listCloudDevices(): Result<List<CloudDeviceSummary>> = withContext(Dispatchers.IO) {
        val url = prefs.resolveDevicesRootUrl()
            ?: return@withContext Result.failure(IllegalStateException("Sunucu/Kısa Kod ve 6 haneli PIN gerekli"))
        try {
            http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Bulut hatası (HTTP ${resp.code})"))
                }
                val body = resp.body?.string()?.trim().orEmpty()
                if (body.isBlank() || body == "null") {
                    return@withContext Result.success(emptyList())
                }
                val root = JSONObject(body)
                val out = ArrayList<CloudDeviceSummary>()
                val keys = root.keys()
                val fmt = SimpleDateFormat("d MMM HH:mm", Locale("tr", "TR"))
                while (keys.hasNext()) {
                    val key = keys.next()
                    val obj = root.optJSONObject(key) ?: continue
                    val displayName = obj.optString("displayName", "")
                        .ifBlank { obj.optString("deviceLabel", key) }
                    val repos = obj.optJSONArray("repos")?.length() ?: 0
                    val plugins = obj.optJSONArray("plugins")?.length() ?: 0
                    val settingsObj = obj.optJSONObject("supErenSettings")
                    val hasSettings = settingsObj != null && settingsObj.length() > 0
                    val csSet = obj.optJSONArray("cloudStreamSettings")
                    val csDs = obj.optJSONArray("cloudStreamDataStore")
                    val hasCsSettings = (csSet != null && csSet.length() > 0) || (csDs != null && csDs.length() > 0)
                    val ts = obj.optLong("updatedAtMs", 0L)
                    val dateStr = if (ts > 0L) fmt.format(Date(ts)) else ""
                    val hash = obj.optString("contentHash", "")
                    out.add(
                        CloudDeviceSummary(
                            deviceKey = key,
                            displayName = displayName,
                            repoCount = repos,
                            pluginCount = plugins,
                            hasSettings = hasSettings,
                            hasCloudStreamSettings = hasCsSettings,
                            updatedAtMs = ts,
                            updatedAtText = dateStr,
                            contentHash = hash
                        )
                    )
                }
                out.sortByDescending { it.updatedAtMs }
                Result.success<List<CloudDeviceSummary>>(out)
            }
        } catch (t: Throwable) {
            Result.failure(IllegalStateException("Bağlantı hatası: ${t.message ?: "çevrimdışı"}"))
        }
    }

    suspend fun deleteCloudDevice(deviceKey: String): Result<Unit> = withContext(Dispatchers.IO) {
        val safeKey = HesapPrefs.normalizeDeviceKey(deviceKey)
        val url = prefs.resolveDeviceUrl(safeKey)
            ?: return@withContext Result.failure(IllegalStateException("Sunucu/Kısa Kod ve 6 haneli PIN gerekli"))
        try {
            http.newCall(Request.Builder().url(url).delete().build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Silinemedi (HTTP ${resp.code})"))
                }
            }
            prefs.clearLastBackupHash(safeKey)
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(IllegalStateException("Silme hatası: ${t.message ?: "çevrimdışı"}"))
        }
    }

    private suspend fun inspectCloudDevice(deviceKey: String): Result<CloudDeviceSummary?> =
        withContext(Dispatchers.IO) {
            val url = prefs.resolveDeviceUrl(deviceKey)
                ?: return@withContext Result.failure(IllegalStateException("Hesap yapılandırılmamış"))
            try {
                http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext Result.failure(IllegalStateException("HTTP ${resp.code}"))
                    }
                    val body = resp.body?.string()?.trim().orEmpty()
                    if (body.isBlank() || body == "null") {
                        return@withContext Result.success<CloudDeviceSummary?>(null)
                    }
                    val obj = JSONObject(body)
                    val displayName = obj.optString("displayName", deviceKey)
                    val repos = obj.optJSONArray("repos")?.length() ?: 0
                    val plugins = obj.optJSONArray("plugins")?.length() ?: 0
                    val settingsObj = obj.optJSONObject("supErenSettings")
                    val hasSettings = settingsObj != null && settingsObj.length() > 0
                    val ts = obj.optLong("updatedAtMs", 0L)
                    val dateStr = if (ts > 0L) {
                        SimpleDateFormat("d MMM HH:mm", Locale("tr", "TR")).format(Date(ts))
                    } else ""
                    Result.success(
                        CloudDeviceSummary(
                            deviceKey = deviceKey,
                            displayName = displayName,
                            repoCount = repos,
                            pluginCount = plugins,
                            hasSettings = hasSettings,
                            updatedAtMs = ts,
                            updatedAtText = dateStr,
                            contentHash = obj.optString("contentHash", "")
                        )
                    )
                }
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    /**
     * Startup auto-backup under THIS device's own custom name:
     * 1. Runs only if configured & autoBackupOnStart is enabled.
     * 2. Computes deterministic SHA-256 fingerprint of repos + plugins (+ SupEren settings).
     * 3. If unchanged from last backup -> skips immediately (zero Firebase writes, no stacking).
     * 4. Safety guard: if device has <= 2 plugins OR fewer than half of cloud's plugin count -> skips so a fresh/reset device never overwrites a full cloud backup.
     * 5. Otherwise overwrites this device's single node via PUT (never duplicates records).
     */
    suspend fun autoBackupIfNeeded(): AutoBackupOutcome = withContext(Dispatchers.IO) {
        val displayName = prefs.deviceName
        val deviceKey = HesapPrefs.normalizeDeviceKey(displayName)
        val url = prefs.resolveDeviceUrl(deviceKey)
            ?: return@withContext AutoBackupOutcome(false, "Hesap yapılandırılmamış", displayName)

        val timeTag = SimpleDateFormat("HH:mm", Locale("tr", "TR")).format(Date())
        try {
            val snapshot = buildLocalSnapshot(fetchRepoCatalog = false)
            val localPlugins = snapshot.pluginsArr.length()
            val localRepos = snapshot.reposArr.length()

            // Safety guard 1: empty / freshly reset device (e.g. only Hesap.Ren installed)
            if (localPlugins <= 2) {
                val msg = "Koruma kilidi ($timeTag): Cihazda $localPlugins eklenti var, bulut ezilmedi"
                prefs.lastAutoBackupStatus = msg
                return@withContext AutoBackupOutcome(false, msg, displayName, localRepos, localPlugins)
            }

            // Fast local diff check (no network needed if nothing changed since last backup)
            val lastLocalHash = prefs.getLastBackupHash(deviceKey)
            if (lastLocalHash.isNotEmpty() && lastLocalHash == snapshot.contentHash) {
                val msg = "Değişiklik yok ($timeTag) • Güncel"
                prefs.lastAutoBackupStatus = msg
                return@withContext AutoBackupOutcome(false, msg, displayName, localRepos, localPlugins)
            }

            // Check existing cloud node for this device before writing
            val cloudRes = inspectCloudDevice(deviceKey)
            if (cloudRes.isFailure) {
                val err = cloudRes.exceptionOrNull()?.message ?: "çevrimdışı"
                val msg = "Kontrol edilemedi ($timeTag): $err"
                prefs.lastAutoBackupStatus = msg
                return@withContext AutoBackupOutcome(false, msg, displayName, localRepos, localPlugins)
            }

            val cloud = cloudRes.getOrNull()
            if (cloud != null) {
                if (cloud.contentHash.isNotEmpty() && cloud.contentHash == snapshot.contentHash) {
                    prefs.setLastBackupHash(deviceKey, snapshot.contentHash)
                    prefs.setLastSectionHashes(deviceKey, snapshot.sectionHashesJson)
                    val msg = "Bulutla aynı ($timeTag) • Güncel"
                    prefs.lastAutoBackupStatus = msg
                    return@withContext AutoBackupOutcome(false, msg, displayName, localRepos, localPlugins)
                }
                // Safety guard 2: local plugin count dropped below half of cloud count
                if (cloud.pluginCount > 2 && localPlugins * 2 < cloud.pluginCount) {
                    val msg = "Koruma kilidi ($timeTag): Yerel ($localPlugins) < Bulut (${cloud.pluginCount})/2, ezilmedi"
                    prefs.lastAutoBackupStatus = msg
                    return@withContext AutoBackupOutcome(false, msg, displayName, localRepos, localPlugins)
                }
            }

            val diffSummary = computeChangedSectionsLabel(prefs.getLastSectionHashes(deviceKey), snapshot.sectionHashesJson)

            val fullSnapshot = buildLocalSnapshot(fetchRepoCatalog = true)
            val nowMs = System.currentTimeMillis()
            val root = buildPayloadJson(deviceKey, displayName, fullSnapshot, nowMs)
            root.put("contentHash", snapshot.contentHash)

            val req = Request.Builder()
                .url(url)
                .put(root.toString().toRequestBody(jsonMedia))
                .build()

            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val msg = "Yükleme hatası ($timeTag): HTTP ${resp.code}"
                    prefs.lastAutoBackupStatus = msg
                    return@withContext AutoBackupOutcome(false, msg, displayName, localRepos, localPlugins)
                }
            }

            prefs.setLastBackupHash(deviceKey, snapshot.contentHash)
            prefs.setLastSectionHashes(deviceKey, snapshot.sectionHashesJson)
            val diffTag = if (diffSummary.isNotBlank()) " [$diffSummary]" else ""
            val msg = "Güncellendi ($timeTag)$diffTag: $localRepos depo, $localPlugins eklenti"
            prefs.lastAutoBackupStatus = msg
            AutoBackupOutcome(true, msg, displayName, localRepos, localPlugins, diffSummary)
        } catch (t: Throwable) {
            val msg = "Otomatik yedek hatası ($timeTag): ${t.message ?: "çevrimdışı"}"
            prefs.lastAutoBackupStatus = msg
            AutoBackupOutcome(false, msg, displayName)
        }
    }

    suspend fun backupCurrentDevice(
        customDeviceName: String = prefs.deviceName,
        onProgress: (String) -> Unit
    ): Result<CloudDeviceSummary> = withContext(Dispatchers.IO) {
        val displayName = customDeviceName.trim().ifBlank { prefs.defaultDeviceName() }
        val deviceKey = HesapPrefs.normalizeDeviceKey(displayName)
        val url = prefs.resolveDeviceUrl(deviceKey)
            ?: return@withContext Result.failure(IllegalStateException("Önce kısa kod (veya Firebase URL) ve 6 haneli PIN girin."))

        try {
            onProgress("📦 Depolar ve aktif eklentiler okunuyor...")
            val fastSnap = buildLocalSnapshot(fetchRepoCatalog = false)
            val fastHash = fastSnap.contentHash
            val fullSnapshot = buildLocalSnapshot(fetchRepoCatalog = true)

            if (prefs.includeSupErenSettings || prefs.includeCloudStreamSettings) {
                onProgress("⚙️ CloudStream & SupEren ayarları paketleniyor...")
            }

            val nowMs = System.currentTimeMillis()
            val root = buildPayloadJson(deviceKey, displayName, fullSnapshot, nowMs)
            root.put("contentHash", fastHash)

            onProgress("☁️ '$displayName' buluta yükleniyor (${fullSnapshot.reposArr.length()} depo, ${fullSnapshot.pluginsArr.length()} eklenti)...")
            val req = Request.Builder()
                .url(url)
                .put(root.toString().toRequestBody(jsonMedia))
                .build()

            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Buluta yazılamadı (HTTP ${resp.code})"))
                }
            }

            prefs.setLastBackupHash(deviceKey, fastHash)
            prefs.setLastSectionHashes(deviceKey, fastSnap.sectionHashesJson)
            val dateStr = SimpleDateFormat("d MMM HH:mm", Locale("tr", "TR")).format(Date(nowMs))
            Result.success(
                CloudDeviceSummary(
                    deviceKey = deviceKey,
                    displayName = displayName,
                    repoCount = fullSnapshot.reposArr.length(),
                    pluginCount = fullSnapshot.pluginsArr.length(),
                    hasSettings = prefs.includeSupErenSettings,
                    hasCloudStreamSettings = prefs.includeCloudStreamSettings,
                    updatedAtMs = nowMs,
                    updatedAtText = dateStr,
                    contentHash = fastHash
                )
            )
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun restoreFromCloudDevice(
        activity: Activity,
        deviceKey: String,
        displayName: String,
        restorePlugins: Boolean = true,
        onProgress: (String) -> Unit
    ): RestoreReport = withContext(Dispatchers.IO) {
        val safeKey = HesapPrefs.normalizeDeviceKey(deviceKey)
        val url = prefs.resolveDeviceUrl(safeKey)
            ?: return@withContext RestoreReport(0, 0, 0, 0, false, "Önce kısa kod ve 6 haneli PIN girin.")

        try {
            onProgress("☁️ '$displayName' yedeği indiriliyor...")
            val body = http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext RestoreReport(0, 0, 0, 0, false, "Bulut okunamadı (HTTP ${resp.code})")
                }
                resp.body?.string()?.trim().orEmpty()
            }
            if (body.isBlank() || body == "null") {
                return@withContext RestoreReport(0, 0, 0, 0, false, "'$displayName' için yedek bulunamadı.")
            }

            val root = JSONObject(body)
            val reposArr = root.optJSONArray("repos") ?: JSONArray()
            val pluginsArr = root.optJSONArray("plugins") ?: JSONArray()

            var reposAdded = 0
            var installed = 0
            var skipped = 0
            var failed = 0

            if (restorePlugins) {
                // 1) Add missing repositories with strict URL + name deduplication (prevents duplicate SupEren.Dev!)
                val freshByRepoAndName = HashMap<String, Pair<SitePlugin, String>>()
                val freshByName = HashMap<String, Pair<SitePlugin, String>>()
                val existingRepos = RepositoryManager.getRepositories()
                val existingByNormUrl = HashMap<String, RepositoryData>()
                val existingByNormName = HashMap<String, RepositoryData>()
                for (er in existingRepos) {
                    existingByNormUrl[normalizeRepoUrl(er.url)] = er
                    val nn = er.name.trim().lowercase(Locale.ROOT)
                    if (nn.isNotEmpty()) existingByNormName[nn] = er
                }

                for (i in 0 until reposArr.length()) {
                    val ro = reposArr.optJSONObject(i) ?: continue
                    val rName = ro.optString("name", "").trim()
                    val rUrl = ro.optString("url", "").trim()
                    if (rUrl.isBlank()) continue
                    val rIcon = ro.optString("iconUrl", "").takeIf { it.isNotBlank() }
                    val rDesc = ro.optString("description", "").takeIf { it.isNotBlank() }

                    val normUrl = normalizeRepoUrl(rUrl)
                    val normName = rName.lowercase(Locale.ROOT)
                    val matchedExisting = existingByNormUrl[normUrl]
                        ?: if (normName.isNotEmpty()) existingByNormName[normName] else null

                    val activeRepoData = if (matchedExisting != null) {
                        matchedExisting
                    } else {
                        onProgress("📂 Depo ekleniyor (${i + 1}/${reposArr.length()}): ${rName.ifBlank { rUrl }}")
                        val newRepo = RepositoryData(iconUrl = rIcon, name = rName.ifBlank { "Depo" }, url = rUrl, description = rDesc)
                        try {
                            RepositoryManager.addRepository(newRepo)
                            reposAdded++
                            existingByNormUrl[normUrl] = newRepo
                            if (normName.isNotEmpty()) existingByNormName[normName] = newRepo
                        } catch (_: Throwable) {}
                        newRepo
                    }

                    val wrappers = try { RepositoryManager.getRepoPlugins(activeRepoData) } catch (_: Throwable) { null }
                    if (wrappers != null) {
                        for (w in wrappers) {
                            val sp = w.plugin
                            val nk = sp.internalName.lowercase(Locale.ROOT)
                            freshByRepoAndName["$normUrl|$nk"] = sp to activeRepoData.url
                            if (!freshByName.containsKey(nk)) {
                                freshByName[nk] = sp to activeRepoData.url
                            }
                        }
                    }
                }

                // 2) Download every backed-up plugin with loadPlugin = false (no hot-load clashes; activates cleanly on restart)
                val alreadyInstalled = PluginManager.getPluginsOnline()
                    .associateBy { it.internalName.lowercase(Locale.ROOT) }

                val total = pluginsArr.length()
                for (i in 0 until total) {
                    val po = pluginsArr.optJSONObject(i) ?: continue
                    val internalName = po.optString("internalName", "").trim()
                    if (internalName.isBlank()) continue
                    val nk = internalName.lowercase(Locale.ROOT)

                    if (nk == "hesapren" || isDeprecatedPlugin(nk)) {
                        skipped++
                        continue
                    }

                    val savedUrl = po.optString("url", "").trim()
                    val savedRepoUrl = po.optString("repoUrl", "").trim()
                    val savedNormRepo = normalizeRepoUrl(savedRepoUrl)
                    val freshPair = freshByRepoAndName["$savedNormRepo|$nk"] ?: freshByName[nk]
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

                    onProgress("⬇️ İndiriliyor (${i + 1}/$total): $internalName")
                    val ok = try {
                        PluginManager.downloadPlugin(
                            activity = activity,
                            pluginUrl = targetPluginUrl,
                            pluginHash = targetHash,
                            internalName = internalName,
                            repositoryUrl = targetRepoUrl,
                            loadPlugin = false
                        )
                    } catch (_: Throwable) {
                        false
                    }
                    if (ok) installed++ else failed++
                }
            }

            // 3) Restore SupEren plugin settings (synchronous commit!)
            var settingsRestored = false
            var supErenFilesCount = 0
            if (prefs.includeSupErenSettings) {
                val settingsObj = root.optJSONObject("supErenSettings")
                if (settingsObj != null && settingsObj.length() > 0) {
                    onProgress("⚙️ SupEren ayarları geri yükleniyor...")
                    supErenFilesCount = importSupErenSettings(settingsObj)
                    settingsRestored = supErenFilesCount > 0
                }
                propagateCredentialsToSupErenPlugins()
            }

            // 4) Restore CloudStream settings, library & linked accounts (synchronous commit via DataStore!)
            var cloudStreamRestored = false
            var csSettingsCount = 0
            var csDataStoreCount = 0
            if (prefs.includeCloudStreamSettings) {
                val csSetArr = root.optJSONArray("cloudStreamSettings")
                val csDsArr = root.optJSONArray("cloudStreamDataStore")
                if ((csSetArr != null && csSetArr.length() > 0) || (csDsArr != null && csDsArr.length() > 0)) {
                    onProgress("⚙️ CloudStream ayarları, kitaplık ve hesaplar geri yükleniyor...")
                    if (csSetArr != null && csSetArr.length() > 0) {
                        csSettingsCount = importPrefArray(getCsDefaultPrefs(), csSetArr)
                    }
                    if (csDsArr != null && csDsArr.length() > 0) {
                        csDataStoreCount = importPrefArray(getCsDataStorePrefs(), csDsArr)
                    }
                    cloudStreamRestored = (csSettingsCount + csDataStoreCount) > 0
                    if (cloudStreamRestored) {
                        notifyComposePreferenceStores()
                    }
                }
            }

            val cloudHash = root.optString("contentHash", "")
            if (cloudHash.isNotEmpty() && safeKey == prefs.currentDeviceKey()) {
                prefs.setLastBackupHash(safeKey, cloudHash)
            }

            RestoreReport(
                reposAdded = reposAdded,
                pluginsInstalled = installed,
                pluginsSkippedExisting = skipped,
                pluginsFailed = failed,
                settingsRestored = settingsRestored,
                cloudStreamRestored = cloudStreamRestored,
                csSettingsCount = csSettingsCount,
                csDataStoreCount = csDataStoreCount,
                supErenFilesCount = supErenFilesCount
            )
        } catch (t: Throwable) {
            RestoreReport(0, 0, 0, 0, false, "Geri yükleme hatası: ${t.message ?: "bilinmeyen hata"}")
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
        val reposFp = StringBuilder()
        for (r in repos) {
            val ro = JSONObject()
            ro.put("name", r.name)
            ro.put("url", r.url)
            if (!r.iconUrl.isNullOrBlank()) ro.put("iconUrl", r.iconUrl)
            if (!r.description.isNullOrBlank()) ro.put("description", r.description)
            reposArr.put(ro)
            reposFp.append(r.url.trim().lowercase(Locale.ROOT)).append(';')
        }

        val pluginsArr = JSONArray()
        val pluginsFp = StringBuilder()
        val seenPlugins = HashSet<String>()
        for (p in installedPlugins) {
            val nameKey = p.internalName.lowercase(Locale.ROOT)
            if (isDeprecatedPlugin(nameKey, p.filePath)) continue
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

            pluginsFp.append(nameKey).append(':').append(p.version).append(';')
        }

        val settingsObj = if (prefs.includeSupErenSettings) exportSupErenSettings() else null
        val supErenFp = StringBuilder()
        if (settingsObj != null) {
            appendCanonicalSettingsFingerprint(settingsObj, supErenFp)
        } else {
            supErenFp.append("off")
        }

        val csSettingsArr = if (prefs.includeCloudStreamSettings) exportPrefArray(getCsDefaultPrefs()) else null
        val csDataStoreArr = if (prefs.includeCloudStreamSettings) exportPrefArray(getCsDataStorePrefs()) else null
        val csSetFp = StringBuilder()
        if (csSettingsArr != null) appendPrefArrayFingerprint(csSettingsArr, csSetFp, isDataStore = false) else csSetFp.append("off")
        val csLibFp = StringBuilder()
        if (csDataStoreArr != null) appendPrefArrayFingerprint(csDataStoreArr, csLibFp, isDataStore = true) else csLibFp.append("off")

        val secObj = JSONObject().apply {
            put("repos", sha256Hex(reposFp.toString()).take(16))
            put("plugins", sha256Hex(pluginsFp.toString()).take(16))
            put("supEren", sha256Hex(supErenFp.toString()).take(16))
            put("csSettings", sha256Hex(csSetFp.toString()).take(16))
            put("csLibrary", sha256Hex(csLibFp.toString()).take(16))
        }
        val combinedHash = sha256Hex("v10|${secObj.optString("repos")}|${secObj.optString("plugins")}|${secObj.optString("supEren")}|${secObj.optString("csSettings")}|${secObj.optString("csLibrary")}")

        return LocalSnapshot(
            reposArr = reposArr,
            pluginsArr = pluginsArr,
            settingsObj = settingsObj,
            csSettingsArr = csSettingsArr,
            csDataStoreArr = csDataStoreArr,
            contentHash = combinedHash,
            sectionHashesJson = secObj.toString()
        )
    }

    private fun buildPayloadJson(
        deviceKey: String,
        displayName: String,
        snap: LocalSnapshot,
        nowMs: Long
    ): JSONObject {
        val root = JSONObject()
        root.put("schema", "hesapren_v4")
        root.put("deviceKey", deviceKey)
        root.put("displayName", displayName)
        root.put("updatedAtMs", nowMs)
        root.put("repos", snap.reposArr)
        root.put("plugins", snap.pluginsArr)
        if (snap.settingsObj != null) {
            root.put("supErenSettings", snap.settingsObj)
        }
        if (snap.csSettingsArr != null && snap.csSettingsArr.length() > 0) {
            root.put("cloudStreamSettings", snap.csSettingsArr)
        }
        if (snap.csDataStoreArr != null && snap.csDataStoreArr.length() > 0) {
            root.put("cloudStreamDataStore", snap.csDataStoreArr)
        }
        return root
    }

    private fun getCsDefaultPrefs(): SharedPreferences = try {
        with(DataStore) { appContext.getDefaultSharedPrefs() }
    } catch (_: Throwable) {
        appContext.getSharedPreferences("${appContext.packageName}_preferences", Context.MODE_PRIVATE)
    }

    private fun getCsDataStorePrefs(): SharedPreferences = try {
        with(DataStore) { appContext.getSharedPrefs() }
    } catch (_: Throwable) {
        appContext.getSharedPreferences(CS_DATASTORE_PREFS, Context.MODE_PRIVATE)
    }

    private fun normalizeRepoUrl(raw: String): String {
        var u = raw.trim().lowercase(Locale.ROOT).trimEnd('/')
        // Unify jsdelivr GitHub mirror URLs with raw.githubusercontent.com so identical repos never duplicate
        val jsd = Regex("^https?://cdn\\.jsdelivr\\.net/gh/([^/]+)/([^/@]+)@([^/]+)/(.+)$").find(u)
        if (jsd != null) {
            u = "https://raw.githubusercontent.com/${jsd.groupValues[1]}/${jsd.groupValues[2]}/${jsd.groupValues[3]}/${jsd.groupValues[4]}"
        }
        return u
    }

    private fun isExcludedCsKey(key: String): Boolean {
        val lower = key.lowercase(Locale.ROOT)
        return EXCLUDED_CS_KEY_PARTS.any { lower.contains(it) }
    }

    private fun exportPrefArray(sp: SharedPreferences): JSONArray {
        val entries = sp.all
        val sortedKeys = entries.keys.sorted()
        val arr = JSONArray()
        for (k in sortedKeys) {
            if (isExcludedCsKey(k)) continue
            val v = entries[k] ?: continue
            val item = JSONObject()
            item.put("k", k)
            when (v) {
                is Boolean -> { item.put("t", "b"); item.put("v", v) }
                is Int -> { item.put("t", "i"); item.put("v", v) }
                is Long -> { item.put("t", "l"); item.put("v", v) }
                is Float -> { item.put("t", "f"); item.put("v", v.toDouble()) }
                is String -> { item.put("t", "s"); item.put("v", v) }
                is Set<*> -> {
                    val strList = v.filterIsInstance<String>().sorted()
                    val setArr = JSONArray()
                    for (s in strList) setArr.put(s)
                    item.put("t", "ss")
                    item.put("v", setArr)
                }
                else -> continue
            }
            arr.put(item)
        }
        return arr
    }

    private fun importPrefArray(sp: SharedPreferences, arr: JSONArray): Int {
        val editor = sp.edit()
        var count = 0
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val k = item.optString("k", "")
            if (k.isBlank() || isExcludedCsKey(k)) continue
            when (item.optString("t")) {
                "b" -> { editor.putBoolean(k, item.optBoolean("v")); count++ }
                "i" -> { editor.putInt(k, item.optInt("v")); count++ }
                "l" -> { editor.putLong(k, item.optLong("v")); count++ }
                "f" -> { editor.putFloat(k, item.optDouble("v").toFloat()); count++ }
                "s" -> { editor.putString(k, item.optString("v")); count++ }
                "ss" -> {
                    val setArr = item.optJSONArray("v")
                    val set = LinkedHashSet<String>()
                    if (setArr != null) {
                        for (j in 0 until setArr.length()) {
                            set.add(setArr.optString(j))
                        }
                    }
                    editor.putStringSet(k, set)
                    count++
                }
            }
        }
        editor.commit()
        return count
    }

    private fun computeChangedSectionsLabel(prevJson: String, nextJson: String): String {
        if (prevJson.isBlank()) return "ilk kayıt"
        return try {
            val prev = JSONObject(prevJson)
            val next = JSONObject(nextJson)
            val labels = ArrayList<String>()
            if (prev.optString("repos") != next.optString("repos")) labels.add("depo")
            if (prev.optString("plugins") != next.optString("plugins")) labels.add("eklenti")
            if (prev.optString("supEren") != next.optString("supEren")) labels.add("SupEren ayar")
            if (prev.optString("csSettings") != next.optString("csSettings")) labels.add("CS ayar")
            if (prev.optString("csLibrary") != next.optString("csLibrary")) labels.add("kitaplık/hesap")
            labels.joinToString(", ")
        } catch (_: Throwable) {
            ""
        }
    }

    private fun isVolatileSupErenPrefKey(key: String): Boolean {
        val lower = key.lowercase(Locale.ROOT)
        return lower == "last_summary" || lower.startsWith("last_") || lower.endsWith("_ts")
    }

    private fun shouldIncludeInFingerprint(key: String, isDataStore: Boolean): Boolean {
        val lower = key.lowercase(Locale.ROOT)
        if (!isDataStore) {
            // DefaultSharedPrefs: include genuine user settings, exclude transient search/update/timestamp keys
            return !(lower.contains("search_query") || lower.startsWith("last_") || lower.contains("update_check") || lower.contains("apk_installer"))
        }
        // DataStore (rebuild_preference): STRICT WHITELIST — only real Library/Bookmarks, Favorites, Subscriptions, Pinned Providers & Linked Accounts trigger auto-backup!
        // (All other DataStore keys are STILL backed up in full whenever a backup runs.)
        return WHITELIST_DATASTORE_FINGERPRINT_PARTS.any { lower.contains(it) }
    }

    private fun appendPrefArrayFingerprint(arr: JSONArray, sb: StringBuilder, isDataStore: Boolean) {
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val k = item.optString("k", "")
            if (k.isBlank() || !shouldIncludeInFingerprint(k, isDataStore)) continue
            var rawVal = item.opt("v")?.toString().orEmpty()
            if (isDataStore && k.contains("result_watch_state_data", ignoreCase = true)) {
                rawVal = UPDATED_TIME_REGEX.replace(rawVal, "")
            }
            sb.append(k).append('=').append(item.optString("t")).append(':').append(rawVal).append(';')
        }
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
                if (isVolatileSupErenPrefKey(k)) continue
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

    private fun importSupErenSettings(all: JSONObject): Int {
        var restoredFiles = 0
        val prefNames = all.keys()
        while (prefNames.hasNext()) {
            val prefName = prefNames.next()
            if (prefName !in SUPEREN_PREF_FILES) continue
            val fileObj = all.optJSONObject(prefName) ?: continue
            val editor = appContext.getSharedPreferences(prefName, Context.MODE_PRIVATE).edit()
            val keys = fileObj.keys()
            var fileHasKeys = false
            while (keys.hasNext()) {
                val k = keys.next()
                if (k in SKIPPED_DEVICE_KEYS) continue
                val typed = fileObj.optJSONObject(k) ?: continue
                when (typed.optString("t")) {
                    "b" -> { editor.putBoolean(k, typed.optBoolean("v")); fileHasKeys = true }
                    "i" -> { editor.putInt(k, typed.optInt("v")); fileHasKeys = true }
                    "l" -> { editor.putLong(k, typed.optLong("v")); fileHasKeys = true }
                    "f" -> { editor.putFloat(k, typed.optDouble("v").toFloat()); fileHasKeys = true }
                    "s" -> { editor.putString(k, typed.optString("v")); fileHasKeys = true }
                }
            }
            if (fileHasKeys) {
                editor.commit()
                restoredFiles++
            }
        }
        return restoredFiles
    }

    private fun notifyComposePreferenceStores() {
        try {
            val helperCls = Class.forName("com.lagradost.cloudstream3.utils.DataStoreHelper")
            val helperInst = helperCls.getDeclaredField("INSTANCE").get(null)
            val accountIdx = (helperCls.methods.firstOrNull {
                it.name == "getSelectedKeyIndex" && it.parameterCount == 0
            }?.invoke(helperInst) as? Int) ?: 0

            try {
                val acctStoreCls = Class.forName("com.mihon.common.preference.AndroidAccountPreferenceStore")
                val companion = acctStoreCls.getDeclaredField("Companion").get(null)
                companion?.javaClass?.methods?.firstOrNull {
                    it.name == "setAccount" && it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
                }?.invoke(companion, accountIdx)
            } catch (_: Throwable) {}

            try {
                val dataStoreCls = Class.forName("com.mihon.common.preference.DataPreferenceStore")
                val companion = dataStoreCls.getDeclaredField("Companion").get(null)
                val keyFlow = companion?.javaClass?.methods?.firstOrNull {
                    it.name == "getKeyFlow" && it.parameterCount == 0
                }?.invoke(companion)
                keyFlow?.javaClass?.methods?.firstOrNull {
                    it.name == "tryEmit" && it.parameterCount == 1
                }?.invoke(keyFlow, null)
            } catch (_: Throwable) {}
        } catch (_: Throwable) {
            // Older CloudStream APK without Compose preference stores — safely ignored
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
        private const val CS_DATASTORE_PREFS = "rebuild_preference"

        // Excluded from CloudStream backup:
        // 1) Watch history / resume watching (already synced by Senkron)
        // 2) Device-breaking settings (TV/Tablet layout, SAF download/backup URIs, biometrics, local download caches, plugin registries)
        // Note: Linked accounts (OpenSubtitles, AniList, MAL, Simkl), Library/Bookmarks, Player/Subtitle/DNS/Language settings ARE INCLUDED!
        private val EXCLUDED_CS_KEY_PARTS = listOf(
            "result_resume_watching",
            "video_pos_dur",
            "biometric_key",
            "app_layout",
            "download_path",
            "backup_path",
            "backup_dir_path",
            "download_episode_cache",
            "video_download_info",
            "download_queue",
            "key_download_info",
            "plugins_key",
            "repositories_key",
            "anilist_cached_list",
            "mal_cached_list",
            "kitsu_cached_list",
            "nginx_user",
            "last_update_check"
        )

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
        private val DEPRECATED_PLUGINS = setOf("hizlikaynak", "bitrategoster", "introatla", "hiztesti")
        private val UPDATED_TIME_REGEX = Regex("\"updatedTime\"\\s*:\\s*\\d+")

        // STRICT WHITELIST for rebuild_preference auto-backup change detection:
        // Only genuine Library/Bookmarks, Favorites, Subscriptions, Pinned Providers & Linked Accounts trigger auto-backup.
        // Full cloudStreamDataStore payload is STILL backed up completely whenever a backup runs!
        private val WHITELIST_DATASTORE_FINGERPRINT_PARTS = listOf(
            "result_watch_state_data",
            "result_favorites_state_data",
            "result_subscribed_state_data",
            "user_pinned_providers",
            "account_token",
            "account_ids",
            "anilist_token",
            "anilist_user",
            "mal_token",
            "mal_user",
            "mal_refresh_token",
            "simkl_token",
            "open_subtitles_user",
            "subdl_user"
        )

        fun isDeprecatedPlugin(internalName: String, filePath: String = ""): Boolean {
            val nk = internalName.trim().lowercase(Locale.ROOT)
            if (nk in DEPRECATED_PLUGINS) return true
            val fp = filePath.lowercase(Locale.ROOT)
            return fp.isNotEmpty() && DEPRECATED_PLUGINS.any { fp.contains(it) }
        }
    }
}
