package com.gokberkeren.izlemegunlugu

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class WatchEntry(
    val dateKey: String,        // yyyy-MM-dd
    val title: String,          // e.g. "Inception" or "Breaking Bad"
    val episodeLabel: String,   // e.g. "S1 B2" or ""
    val watchedSeconds: Long,
    val deviceId: String,
    val deviceLabel: String,
    val updatedAtMs: Long
) {
    fun itemIdentityKey(): String =
        "$dateKey|${title.trim().lowercase(Locale.ROOT)}|${episodeLabel.trim().lowercase(Locale.ROOT)}|$deviceId"
}

data class DailyBucket(
    val dateKey: String,
    val displayDate: String,
    val totalSeconds: Long,
    val items: List<WatchEntry>
)

data class WatchSummary(
    val todaySeconds: Long,
    val weekSeconds: Long,
    val totalSeconds: Long,
    val last7Days: List<Pair<String, Long>>, // Pair("Pzt", seconds)
    val dailyBuckets: List<DailyBucket>,
    val syncStatusText: String
)

class WatchLogStore(
    context: Context,
    private val prefs: GunlukPrefs
) {
    private val store = context.applicationContext.getSharedPreferences(STORE_NAME, Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var lastSyncStatus: String = "Yerel kayıt aktif"

    fun todayDateKey(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    suspend fun addWatchedDelta(title: String, episodeLabel: String, deltaSeconds: Long) {
        if (deltaSeconds <= 0L || title.isBlank()) return
        mutex.withLock {
            val map = loadEntriesMapLocked(KEY_MY_ENTRIES)
            val date = todayDateKey()
            val cleanTitle = title.trim()
            val cleanEp = episodeLabel.trim()
            val temp = WatchEntry(
                dateKey = date,
                title = cleanTitle,
                episodeLabel = cleanEp,
                watchedSeconds = deltaSeconds,
                deviceId = prefs.deviceId,
                deviceLabel = prefs.deviceLabel,
                updatedAtMs = System.currentTimeMillis()
            )
            val idKey = temp.itemIdentityKey()
            val existing = map[idKey]
            val merged = if (existing != null) {
                existing.copy(
                    watchedSeconds = existing.watchedSeconds + deltaSeconds,
                    deviceLabel = prefs.deviceLabel,
                    updatedAtMs = System.currentTimeMillis()
                )
            } else {
                temp
            }
            map[idKey] = merged
            // Trim older than 90 days to keep storage tiny
            trimOldEntries(map)
            saveEntriesMapLocked(KEY_MY_ENTRIES, map)
        }
    }

    suspend fun pushMyDeviceToCloud(): Boolean = withContext(Dispatchers.IO) {
        val url = prefs.resolveMyDevicePushUrl() ?: return@withContext false
        val payloadJson = mutex.withLock {
            val myMap = loadEntriesMapLocked(KEY_MY_ENTRIES)
            val root = JSONObject()
            root.put("deviceLabel", prefs.deviceLabel)
            root.put("updatedAtMs", System.currentTimeMillis())
            root.put("entries", serializeEntriesArray(myMap.values))
            root.toString()
        }
        try {
            val req = Request.Builder()
                .url(url)
                .put(payloadJson.toRequestBody(jsonMedia))
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                    lastSyncStatus = "Bulut eşitlendi ($timeStr)"
                    true
                } else {
                    lastSyncStatus = "Bulut hatası (${resp.code})"
                    false
                }
            }
        } catch (_: Throwable) {
            lastSyncStatus = "Çevrimdışı (yerelde kayıtlı)"
            false
        }
    }

    suspend fun syncAndBuildSummary(pullRemote: Boolean): WatchSummary = withContext(Dispatchers.IO) {
        if (pullRemote && prefs.isSyncConfigured()) {
            pushMyDeviceToCloud()
            pullAllDevicesFromCloud()
        }
        buildSummaryFromLocalCache()
    }

    private suspend fun pullAllDevicesFromCloud() {
        val url = prefs.resolveAllDevicesReadUrl() ?: return
        try {
            val req = Request.Builder().url(url).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return
                val body = resp.body?.string()?.takeIf { it.isNotBlank() && it != "null" } ?: return
                val root = JSONObject(body)
                val remoteMap = LinkedHashMap<String, WatchEntry>()
                val keys = root.keys()
                while (keys.hasNext()) {
                    val devId = keys.next()
                    if (devId == prefs.deviceId) continue // We always use fresh local data for our own device
                    val devNode = root.optJSONObject(devId) ?: continue
                    val fallbackLabel = devNode.optString("deviceLabel", "Diğer Cihaz")
                    val arr = devNode.optJSONArray("entries") ?: continue
                    for (i in 0 until arr.length()) {
                        val item = parseEntryObject(arr.optJSONObject(i), devId, fallbackLabel) ?: continue
                        remoteMap[item.itemIdentityKey()] = item
                    }
                }
                mutex.withLock {
                    saveEntriesMapLocked(KEY_REMOTE_ENTRIES, remoteMap)
                }
                val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                lastSyncStatus = "Tüm cihazlarla eşitlendi ($timeStr)"
            }
        } catch (_: Throwable) {
            if (!prefs.isSyncConfigured()) {
                lastSyncStatus = "Bulut PIN ayarlanmadı (sadece bu cihaz)"
            }
        }
    }

    private suspend fun buildSummaryFromLocalCache(): WatchSummary = mutex.withLock {
        val myEntries = loadEntriesMapLocked(KEY_MY_ENTRIES).values
        val remoteEntries = loadEntriesMapLocked(KEY_REMOTE_ENTRIES).values
        val allEntries = (myEntries + remoteEntries).filter { it.watchedSeconds >= 15L }

        val todayKey = todayDateKey()
        val cal = Calendar.getInstance()
        val keyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val dayShortFmt = SimpleDateFormat("EEE", Locale("tr", "TR"))

        val last7Keys = ArrayList<Pair<String, String>>(7) // Pair(dateKey, shortDayLabel)
        for (offset in 6 downTo 0) {
            val c = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -offset) }
            val k = keyFmt.format(c.time)
            val lbl = if (offset == 0) "Bugün" else dayShortFmt.format(c.time).replaceFirstChar { it.uppercase() }
            last7Keys.add(k to lbl)
        }
        val weekKeySet = last7Keys.map { it.first }.toSet()

        val byDay = allEntries.groupBy { it.dateKey }
        val todaySec = byDay[todayKey]?.sumOf { it.watchedSeconds } ?: 0L
        val weekSec = allEntries.filter { it.dateKey in weekKeySet }.sumOf { it.watchedSeconds }
        val totalSec = allEntries.sumOf { it.watchedSeconds }

        val chart = last7Keys.map { (k, lbl) ->
            lbl to (byDay[k]?.sumOf { it.watchedSeconds } ?: 0L)
        }

        val yesterdayKey = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }.let { keyFmt.format(it.time) }
        val buckets = byDay.entries
            .sortedByDescending { it.key }
            .take(30)
            .map { (dKey, list) ->
                val sortedItems = list.sortedByDescending { it.updatedAtMs }
                DailyBucket(
                    dateKey = dKey,
                    displayDate = formatHumanDate(dKey, todayKey, yesterdayKey),
                    totalSeconds = sortedItems.sumOf { it.watchedSeconds },
                    items = sortedItems
                )
            }

        val status = if (!prefs.isSyncConfigured()) {
            "Bulut senkron kapalı (PIN girerek cihazları bağlayın)"
        } else {
            lastSyncStatus
        }

        WatchSummary(
            todaySeconds = todaySec,
            weekSeconds = weekSec,
            totalSeconds = totalSec,
            last7Days = chart,
            dailyBuckets = buckets,
            syncStatusText = status
        )
    }

    private fun formatHumanDate(dateKey: String, todayKey: String, yesterdayKey: String): String {
        return try {
            val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dateKey)
            val human = if (parsed != null) {
                SimpleDateFormat("d MMMM EEEE", Locale("tr", "TR")).format(parsed)
            } else dateKey
            when (dateKey) {
                todayKey -> "Bugün ($human)"
                yesterdayKey -> "Dün ($human)"
                else -> human
            }
        } catch (_: Throwable) {
            dateKey
        }
    }

    private fun trimOldEntries(map: MutableMap<String, WatchEntry>) {
        if (map.size <= 250) return
        val sorted = map.values.sortedByDescending { it.dateKey }.take(220)
        map.clear()
        for (e in sorted) {
            map[e.itemIdentityKey()] = e
        }
    }

    private fun loadEntriesMapLocked(prefKey: String): LinkedHashMap<String, WatchEntry> {
        val out = LinkedHashMap<String, WatchEntry>()
        val raw = store.getString(prefKey, null)?.takeIf { it.isNotBlank() } ?: return out
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val e = parseEntryObject(arr.optJSONObject(i), prefs.deviceId, prefs.deviceLabel) ?: continue
                out[e.itemIdentityKey()] = e
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun saveEntriesMapLocked(prefKey: String, map: Map<String, WatchEntry>) {
        val arr = serializeEntriesArray(map.values)
        store.edit().putString(prefKey, arr.toString()).apply()
    }

    private fun serializeEntriesArray(entries: Collection<WatchEntry>): JSONArray {
        val arr = JSONArray()
        for (e in entries) {
            val o = JSONObject()
            o.put("dateKey", e.dateKey)
            o.put("title", e.title)
            o.put("episodeLabel", e.episodeLabel)
            o.put("watchedSeconds", e.watchedSeconds)
            o.put("deviceId", e.deviceId)
            o.put("deviceLabel", e.deviceLabel)
            o.put("updatedAtMs", e.updatedAtMs)
            arr.put(o)
        }
        return arr
    }

    private fun parseEntryObject(obj: JSONObject?, defaultDeviceId: String, defaultLabel: String): WatchEntry? {
        if (obj == null) return null
        val dateKey = obj.optString("dateKey", "").trim()
        val title = obj.optString("title", "").trim()
        val sec = obj.optLong("watchedSeconds", 0L)
        if (dateKey.isEmpty() || title.isEmpty() || sec <= 0L) return null
        return WatchEntry(
            dateKey = dateKey,
            title = title,
            episodeLabel = obj.optString("episodeLabel", "").trim(),
            watchedSeconds = sec,
            deviceId = obj.optString("deviceId", defaultDeviceId).ifBlank { defaultDeviceId },
            deviceLabel = obj.optString("deviceLabel", defaultLabel).ifBlank { defaultLabel },
            updatedAtMs = obj.optLong("updatedAtMs", 0L)
        )
    }

    companion object {
        private const val STORE_NAME = "izleme_gunlugu_store_v1"
        private const val KEY_MY_ENTRIES = "my_entries_json"
        private const val KEY_REMOTE_ENTRIES = "remote_entries_json"
    }
}
