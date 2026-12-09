package com.gokberkeren.maraton

import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.DataStoreHelper
import java.util.Calendar
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class MarathonEpisodeInfo(
    val id: Int,
    val season: Int,
    val episode: Int,
    val durationMinutes: Int,
    val watchedMinutes: Int,
    val isWatched: Boolean
) {
    val remainingMinutes: Int
        get() = if (isWatched) 0 else max(1, durationMinutes - watchedMinutes)
}

data class MarathonStats(
    val totalEpisodes: Int,
    val watchedEpisodes: Int,
    val remainingEpisodes: Int,
    val progressPercent: Int,
    val rawRemainingMinutes: Int,
    val effectiveRemainingMinutes: Int,
    val daysToFinish: Int,
    val finishDateLabel: String,
    val todayEpisodesCount: Int,
    val todayFinishTimeLabel: String,
    val nonstopFinishTimeLabel: String,
    val avgEpisodeMinutes: Int
)

object MaratonCalculator {

    private val TR_MONTHS = arrayOf(
        "Oca", "Şub", "Mar", "Nis", "May", "Haz",
        "Tem", "Ağu", "Eyl", "Eki", "Kas", "Ara"
    )
    private val TR_DAYS = arrayOf(
        "Pazar", "Pazartesi", "Salı", "Çarşamba", "Perşembe", "Cuma", "Cumartesi"
    )

    fun extractEpisodeInfo(
        episodes: List<ResultEpisode>,
        tmdbAvgMinutes: Int?,
        fallbackMinutes: Int
    ): List<MarathonEpisodeInfo> {
        val defaultMin = (tmdbAvgMinutes?.takeIf { it in 5..180 }) ?: fallbackMinutes
        return episodes.map { ep ->
            val pos = try {
                DataStoreHelper.getViewPos(ep.id)
            } catch (_: Throwable) {
                null
            }
            val posMs = pos?.position ?: 0L
            val durMs = pos?.duration ?: 0L

            val epRunMin = ep.runTime?.takeIf { it in 5..240 }
                ?: (if (durMs > 60_000L) (durMs / 60_000L).toInt().coerceIn(5, 240) else null)
                ?: defaultMin

            val watchedMin = if (posMs > 0L) (posMs / 60_000L).toInt().coerceIn(0, epRunMin) else 0
            val watchedByRatio = durMs > 0L && posMs >= (durMs * 0.85).toLong()
            val watchedByMin = posMs > 0L && durMs <= 0L && watchedMin >= (epRunMin * 0.85).roundToInt()

            MarathonEpisodeInfo(
                id = ep.id,
                season = ep.season ?: 1,
                episode = ep.episode,
                durationMinutes = epRunMin,
                watchedMinutes = watchedMin,
                isWatched = watchedByRatio || watchedByMin
            )
        }
    }

    fun calculate(
        episodes: List<MarathonEpisodeInfo>,
        dailyEpisodes: Int,
        playbackSpeed: Float,
        nowMillis: Long = System.currentTimeMillis()
    ): MarathonStats {
        val total = episodes.size
        val watched = episodes.count { it.isWatched }
        val remainingList = episodes.filterNot { it.isWatched }
        val remaining = remainingList.size
        val progress = if (total > 0) ((watched * 100.0) / total).roundToInt().coerceIn(0, 100) else 0

        val rawRemMin = remainingList.sumOf { it.remainingMinutes }
        val speed = playbackSpeed.coerceIn(1.0f, 2.0f)
        val effRemMin = if (rawRemMin > 0) max(1, (rawRemMin / speed).roundToInt()) else 0

        val avgMin = if (episodes.isNotEmpty()) {
            (episodes.sumOf { it.durationMinutes }.toDouble() / episodes.size).roundToInt()
        } else 45

        val safeDaily = dailyEpisodes.coerceIn(1, 10)
        val days = if (remaining > 0) ceil(remaining.toDouble() / safeDaily.toDouble()).toInt() else 0

        val finishDate = if (days > 0) {
            val cal = Calendar.getInstance()
            cal.timeInMillis = nowMillis
            // Today counts as day 1, so finishing in 1 day means today; N days means +(N-1) days
            cal.add(Calendar.DAY_OF_YEAR, max(0, days - 1))
            val d = cal.get(Calendar.DAY_OF_MONTH)
            val m = TR_MONTHS[cal.get(Calendar.MONTH).coerceIn(0, 11)]
            val dow = TR_DAYS[(cal.get(Calendar.DAY_OF_WEEK) - 1).coerceIn(0, 6)]
            "$d $m $dow"
        } else {
            "Tamamlandı"
        }

        val todayCount = min(safeDaily, remaining)
        val todayRawMin = remainingList.take(todayCount).sumOf { it.remainingMinutes }
        val todayEffMin = if (todayRawMin > 0) max(1, (todayRawMin / speed).roundToInt()) else 0
        val todayFinish = if (todayEffMin > 0) formatFinishClock(nowMillis, todayEffMin) else "—"
        val nonstopFinish = if (effRemMin > 0) formatFinishClock(nowMillis, effRemMin) else "—"

        return MarathonStats(
            totalEpisodes = total,
            watchedEpisodes = watched,
            remainingEpisodes = remaining,
            progressPercent = progress,
            rawRemainingMinutes = rawRemMin,
            effectiveRemainingMinutes = effRemMin,
            daysToFinish = days,
            finishDateLabel = finishDate,
            todayEpisodesCount = todayCount,
            todayFinishTimeLabel = todayFinish,
            nonstopFinishTimeLabel = nonstopFinish,
            avgEpisodeMinutes = avgMin
        )
    }

    fun formatDuration(totalMinutes: Int): String {
        if (totalMinutes <= 0) return "0 dk"
        val hours = totalMinutes / 60
        val mins = totalMinutes % 60
        return when {
            hours > 0 && mins > 0 -> "${hours}s ${mins}dk"
            hours > 0 -> "${hours}s"
            else -> "${mins}dk"
        }
    }

    private fun formatFinishClock(nowMillis: Long, addMinutes: Int): String {
        val startCal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val endCal = Calendar.getInstance().apply {
            timeInMillis = nowMillis
            add(Calendar.MINUTE, addMinutes)
        }
        val hh = endCal.get(Calendar.HOUR_OF_DAY)
        val mm = endCal.get(Calendar.MINUTE)
        val timeStr = String.format(Locale.US, "%02d:%02d", hh, mm)

        val dayDiff = dayDifference(startCal, endCal)
        return when {
            dayDiff <= 0 -> timeStr
            else -> "$timeStr (+${dayDiff}g)"
        }
    }

    private fun dayDifference(a: Calendar, b: Calendar): Int {
        val ca = (a.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val cb = (b.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        return ((cb.timeInMillis - ca.timeInMillis) / 86_400_000L).toInt()
    }
}
