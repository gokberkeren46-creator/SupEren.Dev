package com.gokberkeren.neizlesem

import android.app.AlertDialog
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import com.lagradost.cloudstream3.TvType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Compact dark modal for 'Ne İzlesem' (v8):
 *  - Auto-scales down on Android TV so all filter rows fit cleanly on screen without vertical overflow.
 *  - Stage 1: Side-by-side Format & Source Scope, Category grid, single-row Year (`2000+`, `2015+`...),
 *             Min IMDb Score, and Min TMDB Approval %.
 *  - Stage 2: 3 side-by-side verified surprise poster cards with `💚 %XX`, `⭐ X.X`, and 2-line Turkish summary.
 */
object NeIzlesemDialog {

    private const val COLOR_BG = 0xFF121622.toInt()
    private const val COLOR_CARD = 0xFF1B2234.toInt()
    private const val COLOR_STROKE = 0xFF2A344D.toInt()
    private const val COLOR_PRIMARY = 0xFF6366F1.toInt()
    private const val COLOR_PRIMARY_FOCUS = 0xFF818CF8.toInt()
    private const val COLOR_GOLD = 0xFFF59E0B.toInt()
    private const val COLOR_MUTED = 0xFF252E44.toInt()
    private const val COLOR_MUTED_FOCUS = 0xFF364261.toInt()
    private const val COLOR_TEXT_PRIMARY = 0xFFF8FAFC.toInt()
    private const val COLOR_TEXT_SECONDARY = 0xFF94A3B8.toInt()

    private val posterClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val posterCache = LruCache<String, Bitmap>(24)

    fun show(activity: FragmentActivity, engine: PoolEngine) {
        if (activity.isFinishing || activity.isDestroyed) return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var drawJob: Job? = null
        var filter = FilterState()

        val uiMode = activity.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val isTv = uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION

        val dm = activity.resources.displayMetrics
        val d = dm.density
        fun dp(v: Int): Int = (v * d).toInt()

        val cardGap = if (isTv) dp(4) else dp(6)
        val cardPadH = if (isTv) dp(8) else dp(10)
        val cardPadV = if (isTv) dp(5) else dp(7)
        val chipMinH = if (isTv) dp(26) else dp(31)
        val chipTextSp = if (isTv) 10f else 11f

        fun cardBg(bg: Int = COLOR_CARD, stroke: Int = COLOR_STROKE, radius: Int = 11): GradientDrawable {
            return GradientDrawable().apply {
                setColor(bg)
                cornerRadius = dp(radius).toFloat()
                setStroke(dp(1), stroke)
            }
        }

        fun focusBtn(normalColor: Int, focusedColor: Int, selectedBorder: Boolean = false): StateListDrawable {
            val r = if (isTv) dp(8).toFloat() else dp(10).toFloat()
            val normal = GradientDrawable().apply {
                setColor(normalColor)
                cornerRadius = r
                if (selectedBorder) setStroke(dp(2), Color.WHITE)
            }
            val focused = GradientDrawable().apply {
                setColor(focusedColor)
                cornerRadius = r
                setStroke(dp(2), Color.WHITE)
            }
            return StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focused)
                addState(intArrayOf(android.R.attr.state_pressed), focused)
                addState(intArrayOf(), normal)
            }
        }

        fun chip(label: String): Button {
            return Button(activity).apply {
                text = label
                isAllCaps = false
                textSize = chipTextSp
                setTextColor(Color.WHITE)
                setTypeface(typeface, Typeface.BOLD)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(4), dp(3), dp(4), dp(3))
                minWidth = 0
                minimumWidth = 0
                minHeight = chipMinH
                minimumHeight = chipMinH
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(2)
                    marginEnd = dp(2)
                }
            }
        }

        fun sectionTitle(textStr: String): TextView {
            return TextView(activity).apply {
                text = textStr
                textSize = if (isTv) 9f else 10f
                setTextColor(COLOR_TEXT_SECONDARY)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(2), dp(1), 0, dp(3))
            }
        }

        fun makeSectionCard(bottomMarginPx: Int = cardGap): LinearLayout {
            return LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = cardBg()
                setPadding(cardPadH, cardPadV, cardPadH, cardPadV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = bottomMarginPx }
            }
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(COLOR_BG, COLOR_STROKE, 15)
            val padH = if (isTv) dp(12) else dp(14)
            val padV = if (isTv) dp(9) else dp(12)
            setPadding(padH, padV, padH, padV)
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, if (isTv) dp(5) else dp(8))
        }
        val headerTitle = TextView(activity).apply {
            text = "🎲 Ne İzlesem?"
            textSize = if (isTv) 15f else 17.5f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(typeface, Typeface.BOLD)
        }
        val headerSub = TextView(activity).apply {
            text = "  •  Filtreni seç, 3 sürpriz içerikten birine direkt git"
            textSize = if (isTv) 9.5f else 10.5f
            setTextColor(COLOR_TEXT_SECONDARY)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        headerRow.addView(headerTitle)
        headerRow.addView(headerSub)

        // ---- STAGE 1: FILTERS ----
        val filterBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Combined top row: [ TÜR (Film/Dizi) ] + [ KAYNAK HAVUZU ] side by side to save vertical height!
        val topDualRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = cardGap }
        }

        val formatCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(cardPadH, cardPadV, cardPadH, cardPadV)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply {
                marginEnd = dp(4)
            }
        }
        formatCard.addView(sectionTitle("TÜR"))
        val formatRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val formatBtns = MediaFormat.values().map { it to chip(it.label) }
        fun refreshFormat() {
            formatBtns.forEach { (fmt, b) ->
                val sel = filter.format == fmt
                b.background = if (sel) focusBtn(COLOR_PRIMARY, COLOR_PRIMARY_FOCUS, true)
                else focusBtn(COLOR_MUTED, COLOR_MUTED_FOCUS)
            }
        }
        formatBtns.forEach { (fmt, b) ->
            b.setOnClickListener {
                filter = filter.copy(format = fmt)
                refreshFormat()
            }
            formatRow.addView(b)
        }
        refreshFormat()
        formatCard.addView(formatRow)

        val scopeCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(cardPadH, cardPadV, cardPadH, cardPadV)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        scopeCard.addView(sectionTitle("KAYNAK"))
        val scopeRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val scopeBtns = listOf(
            SourceScope.ALL_SITES to chip("Tüm Siteler"),
            SourceScope.CURRENT_SITE to chip("Açık Site")
        )
        fun refreshScope() {
            scopeBtns.forEach { (sc, b) ->
                val sel = filter.scope == sc
                b.background = if (sel) focusBtn(COLOR_PRIMARY, COLOR_PRIMARY_FOCUS, true)
                else focusBtn(COLOR_MUTED, COLOR_MUTED_FOCUS)
            }
        }
        scopeBtns.forEach { (sc, b) ->
            b.setOnClickListener {
                filter = filter.copy(scope = sc)
                refreshScope()
            }
            scopeRow.addView(b)
        }
        refreshScope()
        scopeCard.addView(scopeRow)

        topDualRow.addView(formatCard)
        topDualRow.addView(scopeCard)

        // Category grid (3 rows x 4 cols = 12 categories)
        val catCard = makeSectionCard()
        catCard.addView(sectionTitle("KATEGORİ"))
        val catBtns = mutableListOf<Pair<String, Button>>()
        fun refreshCats() {
            catBtns.forEach { (cat, b) ->
                val sel = filter.category == cat
                b.background = if (sel) focusBtn(COLOR_PRIMARY, COLOR_PRIMARY_FOCUS, true)
                else focusBtn(COLOR_MUTED, COLOR_MUTED_FOCUS)
            }
        }
        FilterState.CATEGORIES.chunked(4).forEachIndexed { idx, rowCats ->
            val r = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) topMargin = if (isTv) dp(3) else dp(4) }
            }
            rowCats.forEach { cat ->
                val b = chip(cat)
                b.setOnClickListener {
                    filter = filter.copy(category = cat)
                    refreshCats()
                }
                catBtns.add(cat to b)
                r.addView(b)
            }
            catCard.addView(r)
        }
        refreshCats()

        // Single-row Release Year (`Farketmez | 2000+ | 2015+ | 2020+ | 2025+`)
        val yearCard = makeSectionCard()
        yearCard.addView(sectionTitle("YAPIM YILI"))
        val yearRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val yearBtns = YearPeriod.values().map { yp -> yp to chip(yp.label) }
        fun refreshYears() {
            yearBtns.forEach { (yp, b) ->
                val sel = filter.yearPeriod == yp
                b.background = if (sel) focusBtn(COLOR_PRIMARY, COLOR_PRIMARY_FOCUS, true)
                else focusBtn(COLOR_MUTED, COLOR_MUTED_FOCUS)
            }
        }
        yearBtns.forEach { (yp, b) ->
            b.setOnClickListener {
                filter = filter.copy(yearPeriod = yp)
                refreshYears()
            }
            yearRow.addView(b)
        }
        refreshYears()
        yearCard.addView(yearRow)

        // IMDb row
        val imdbCard = makeSectionCard()
        imdbCard.addView(sectionTitle("MİNİMUM IMDb PUANI"))
        val imdbRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val imdbBtns = FilterState.IMDB_OPTIONS.map { (lbl, v) -> v to chip(lbl) }
        fun refreshImdb() {
            imdbBtns.forEach { (v, b) ->
                val sel = filter.minImdb == v
                b.background = if (sel) focusBtn(COLOR_GOLD, 0xFFFBBF24.toInt(), true)
                else focusBtn(COLOR_MUTED, COLOR_MUTED_FOCUS)
            }
        }
        imdbBtns.forEach { (v, b) ->
            b.setOnClickListener {
                filter = filter.copy(minImdb = v)
                refreshImdb()
            }
            imdbRow.addView(b)
        }
        refreshImdb()
        imdbCard.addView(imdbRow)

        // TMDB User Approval % row
        val tmdbCard = makeSectionCard(bottomMarginPx = if (isTv) dp(6) else dp(8))
        tmdbCard.addView(sectionTitle("MİNİMUM TMDB BEĞENİ YÜZDESİ"))
        val tmdbRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val tmdbBtns = FilterState.TMDB_PERCENT_OPTIONS.map { (lbl, pct) -> pct to chip(lbl) }
        fun refreshTmdb() {
            tmdbBtns.forEach { (pct, b) ->
                val sel = filter.minTmdbPercent == pct
                b.background = if (sel) focusBtn(0xFF10B981.toInt(), 0xFF34D399.toInt(), true)
                else focusBtn(COLOR_MUTED, COLOR_MUTED_FOCUS)
            }
        }
        tmdbBtns.forEach { (pct, b) ->
            b.setOnClickListener {
                filter = filter.copy(minTmdbPercent = pct)
                refreshTmdb()
            }
            tmdbRow.addView(b)
        }
        refreshTmdb()
        tmdbCard.addView(tmdbRow)

        // Bottom action row inside filter stage: [ 🎲 3 Sürpriz Öneri Getir ] [ Kapat ] side-by-side!
        val filterActionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val drawBtn = Button(activity).apply {
            text = "🎲 3 Sürpriz Öneri Getir"
            isAllCaps = false
            textSize = if (isTv) 12.5f else 13.5f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = focusBtn(COLOR_PRIMARY, COLOR_PRIMARY_FOCUS)
            val h = if (isTv) dp(34) else dp(40)
            minHeight = h
            minimumHeight = h
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.8f).apply {
                marginEnd = dp(6)
            }
        }
        val closeFilterBtn = Button(activity).apply {
            text = "Kapat"
            isAllCaps = false
            textSize = if (isTv) 11.5f else 12.5f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = focusBtn(COLOR_MUTED, COLOR_MUTED_FOCUS)
            val h = if (isTv) dp(34) else dp(40)
            minHeight = h
            minimumHeight = h
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.7f)
        }
        filterActionRow.addView(drawBtn)
        filterActionRow.addView(closeFilterBtn)

        filterBox.addView(topDualRow)
        filterBox.addView(catCard)
        filterBox.addView(yearCard)
        filterBox.addView(imdbCard)
        filterBox.addView(tmdbCard)
        filterBox.addView(filterActionRow)

        // ---- STAGE 2: 3 SURPRISE CARDS ----
        val resultBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        val loadingBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, dp(22), 0, dp(22))
            visibility = View.GONE
        }
        val spinner = ProgressBar(activity)
        val loadingText = TextView(activity).apply {
            text = "Sürpriz öneriler seçiliyor..."
            textSize = 11.5f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, dp(8), 0, 0)
        }
        loadingBox.addView(spinner)
        loadingBox.addView(loadingText)

        val cardsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = if (isTv) dp(7) else dp(10) }
        }

        val emptyNotice = TextView(activity).apply {
            text = "Bu filtreye uygun içerik bulunamadı. Puan, yıl veya kategoriyi esnetip tekrar dene."
            textSize = 12f
            setTextColor(COLOR_TEXT_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(18), dp(12), dp(18))
            visibility = View.GONE
        }

        val resultActions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val resBtnH = if (isTv) dp(33) else dp(38)
        val rerollBtn = Button(activity).apply {
            text = "🎲 Üçünü Yenile"
            isAllCaps = false
            textSize = if (isTv) 11.5f else 12.5f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = focusBtn(COLOR_PRIMARY, COLOR_PRIMARY_FOCUS)
            minHeight = resBtnH
            minimumHeight = resBtnH
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                marginEnd = dp(5)
            }
        }
        val backToFilterBtn = Button(activity).apply {
            text = "⚙️ Filtreler"
            isAllCaps = false
            textSize = if (isTv) 11.5f else 12.5f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = focusBtn(COLOR_MUTED, COLOR_MUTED_FOCUS)
            minHeight = resBtnH
            minimumHeight = resBtnH
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(5)
            }
        }
        val closeResultBtn = Button(activity).apply {
            text = "Kapat"
            isAllCaps = false
            textSize = if (isTv) 11.5f else 12.5f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = focusBtn(COLOR_MUTED, COLOR_MUTED_FOCUS)
            minHeight = resBtnH
            minimumHeight = resBtnH
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f)
        }
        resultActions.addView(rerollBtn)
        resultActions.addView(backToFilterBtn)
        resultActions.addView(closeResultBtn)

        resultBox.addView(loadingBox)
        resultBox.addView(cardsRow)
        resultBox.addView(emptyNotice)
        resultBox.addView(resultActions)

        root.addView(headerRow)
        root.addView(filterBox)
        root.addView(resultBox)

        val scroll = ScrollView(activity).apply { addView(root) }
        val dialog = AlertDialog.Builder(activity).setView(scroll).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setOnDismissListener {
            drawJob?.cancel()
            scope.cancel()
        }

        fun runDraw() {
            filterBox.visibility = View.GONE
            resultBox.visibility = View.VISIBLE
            cardsRow.removeAllViews()
            cardsRow.visibility = View.GONE
            emptyNotice.visibility = View.GONE
            loadingBox.visibility = View.VISIBLE

            drawJob?.cancel()
            drawJob = scope.launch {
                val activeApi = readCurrentHomeApi(activity)
                val picks = engine.drawThree(filter, activeApi)
                loadingBox.visibility = View.GONE
                if (picks.isEmpty()) {
                    emptyNotice.visibility = View.VISIBLE
                    backToFilterBtn.requestFocus()
                    return@launch
                }

                cardsRow.removeAllViews()
                cardsRow.visibility = View.VISIBLE
                var firstCard: View? = null

                picks.forEach { pick ->
                    val cardNormal = GradientDrawable().apply {
                        setColor(COLOR_CARD)
                        cornerRadius = dp(11).toFloat()
                        setStroke(dp(1), COLOR_STROKE)
                    }
                    val cardFocused = GradientDrawable().apply {
                        setColor(0xFF25304A.toInt())
                        cornerRadius = dp(11).toFloat()
                        setStroke(dp(2), Color.WHITE)
                    }

                    val card = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        isClickable = true
                        isFocusable = true
                        setPadding(dp(5), dp(5), dp(5), dp(7))
                        background = StateListDrawable().apply {
                            addState(intArrayOf(android.R.attr.state_focused), cardFocused)
                            addState(intArrayOf(android.R.attr.state_pressed), cardFocused)
                            addState(intArrayOf(), cardNormal)
                        }
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginStart = dp(3)
                            marginEnd = dp(3)
                        }
                    }

                    val posterHolder = FrameLayout(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            if (isTv) dp(142) else dp(170)
                        )
                        background = GradientDrawable().apply {
                            setColor(0xFF0E1320.toInt())
                            cornerRadius = dp(8).toFloat()
                        }
                    }

                    val posterImg = ImageView(activity).apply {
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                        scaleType = ImageView.ScaleType.CENTER_CROP
                    }
                    posterHolder.addView(posterImg)

                    // TMDB Approval % badge top-left
                    if (pick.tmdbPercent != null) {
                        val tmdbBadge = TextView(activity).apply {
                            text = "💚 %${pick.tmdbPercent}"
                            textSize = if (isTv) 9f else 9.5f
                            setTextColor(Color.WHITE)
                            setTypeface(typeface, Typeface.BOLD)
                            setPadding(dp(4), dp(2), dp(4), dp(2))
                            background = GradientDrawable().apply {
                                setColor(0xDD064E3B.toInt())
                                cornerRadius = dp(5).toFloat()
                                setStroke(dp(1), 0xFF34D399.toInt())
                            }
                        }
                        posterHolder.addView(
                            tmdbBadge,
                            FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.WRAP_CONTENT,
                                FrameLayout.LayoutParams.WRAP_CONTENT,
                                Gravity.TOP or Gravity.START
                            ).apply {
                                topMargin = dp(4)
                                marginStart = dp(4)
                            }
                        )
                    }

                    // IMDb badge top-right
                    if (pick.score != null) {
                        val scoreBadge = TextView(activity).apply {
                            text = String.format(Locale.US, "⭐ %.1f", pick.score)
                            textSize = if (isTv) 9f else 9.5f
                            setTextColor(Color.WHITE)
                            setTypeface(typeface, Typeface.BOLD)
                            setPadding(dp(4), dp(2), dp(4), dp(2))
                            background = GradientDrawable().apply {
                                setColor(0xCC121622.toInt())
                                cornerRadius = dp(5).toFloat()
                                setStroke(dp(1), COLOR_GOLD)
                            }
                        }
                        posterHolder.addView(
                            scoreBadge,
                            FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.WRAP_CONTENT,
                                FrameLayout.LayoutParams.WRAP_CONTENT,
                                Gravity.TOP or Gravity.END
                            ).apply {
                                topMargin = dp(4)
                                marginEnd = dp(4)
                            }
                        )
                    }

                    val nameView = TextView(activity).apply {
                        text = pick.displayTitle ?: pick.response.name
                        textSize = if (isTv) 11f else 12f
                        setTextColor(COLOR_TEXT_PRIMARY)
                        setTypeface(typeface, Typeface.BOLD)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(dp(2), dp(5), dp(2), dp(1))
                    }

                    val typeLabel = when (pick.response.type) {
                        TvType.TvSeries, TvType.Anime, TvType.AsianDrama -> "Dizi"
                        else -> "Film"
                    }
                    val metaView = TextView(activity).apply {
                        text = "$typeLabel • ${pick.apiName}"
                        textSize = if (isTv) 9.5f else 10f
                        setTextColor(COLOR_TEXT_SECONDARY)
                        setSingleLine(true)
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(dp(2), 0, dp(2), 0)
                    }

                    card.addView(posterHolder)
                    card.addView(nameView)
                    card.addView(metaView)

                    if (!pick.overview.isNullOrBlank()) {
                        val overviewView = TextView(activity).apply {
                            text = pick.overview
                            textSize = if (isTv) 9f else 9.8f
                            setTextColor(0xFFCBD5E1.toInt())
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(dp(2), dp(3), dp(2), 0)
                        }
                        card.addView(overviewView)
                    }

                    card.setOnClickListener {
                        dialog.dismiss()
                        engine.openCandidate(activity, pick)
                    }

                    cardsRow.addView(card)
                    if (firstCard == null) firstCard = card

                    val useOverridePoster = !pick.posterOverrideUrl.isNullOrBlank()
                    val posterUrl = if (useOverridePoster) pick.posterOverrideUrl else pick.response.posterUrl
                    if (!posterUrl.isNullOrBlank()) {
                        scope.launch {
                            val headers = if (useOverridePoster) null else pick.response.posterHeaders
                            val bmp = loadPosterBitmap(posterUrl, headers)
                            if (bmp != null) posterImg.setImageBitmap(bmp)
                        }
                    }
                }

                firstCard?.requestFocus()
            }
        }

        drawBtn.setOnClickListener { runDraw() }
        rerollBtn.setOnClickListener { runDraw() }
        backToFilterBtn.setOnClickListener {
            drawJob?.cancel()
            resultBox.visibility = View.GONE
            filterBox.visibility = View.VISIBLE
            drawBtn.requestFocus()
        }
        closeFilterBtn.setOnClickListener { dialog.dismiss() }
        closeResultBtn.setOnClickListener { dialog.dismiss() }

        dialog.show()
        val targetWidth = if (isTv) {
            min(dp(485), (dm.widthPixels * 0.74f).toInt())
        } else {
            min(dp(560), (dm.widthPixels * 0.90f).toInt())
        }
        dialog.window?.setLayout(targetWidth, WindowManager.LayoutParams.WRAP_CONTENT)
        drawBtn.requestFocus()
    }

    private fun readCurrentHomeApi(context: Context): String? {
        return try {
            val sp = with(com.lagradost.cloudstream3.utils.DataStore) { context.getSharedPrefs() }
            sp.all.entries.firstOrNull { it.key.endsWith("home_api_used") && it.value is String }
                ?.value as? String
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun loadPosterBitmap(url: String, headers: Map<String, String>?): Bitmap? =
        withContext(Dispatchers.IO) {
            posterCache.get(url)?.let { return@withContext it }
            try {
                val reqBuilder = Request.Builder().url(url).get()
                headers?.forEach { (k, v) ->
                    if (k.isNotBlank() && v.isNotBlank()) reqBuilder.header(k, v)
                }
                posterClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val bytes = resp.body?.bytes() ?: return@withContext null
                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    if (bmp != null) posterCache.put(url, bmp)
                    bmp
                }
            } catch (_: Throwable) {
                null
            }
        }
}
