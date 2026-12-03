package org.ao3reader

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** The reader: page view plus toolbar, status bar and slide-in panels. */
class ReaderScreen(private val a: MainActivity, val workId: String, opened: JSONObject) : FrameLayout(a), BookView {
    val meta: JSONObject = opened.getJSONObject("meta")
    private val chapters: List<JSONObject> = opened.getJSONArray("chapters").objects()
    private var bookmarks: JSONArray = opened.getJSONArray("bookmarks")
    private var highlights: List<JSONObject> = opened.optJSONArray("highlights")?.objects() ?: emptyList()
    private var kudosed = opened.optBoolean("kudosed", false)
    private var personalNotes = opened.optString("personal_notes", "")
    private var endPill: View? = null
    /** This chapter's highlights (the page draws them). */
    var chapterHighlights: List<JSONObject> = emptyList()
        private set
    private var highlightsVersion = 0
    val highlightsKey get() = highlightsVersion
    /** The bar of things to do with a selection or a highlight. */
    private var bar: View? = null
    val selectionBarShown get() = bar != null
    val chapterCount get() = chapters.size
    var chapter = (opened.getInt("chapter") - 1).coerceIn(0, chapters.size - 1)
        private set
    var chapterJson: JSONObject? = null
        private set

    var hits: List<Hit> = emptyList()
        private set
    var currentHit: Hit? = null
        private set
    val hitsKey get() = "${hits.size}:${currentHit?.let { "${it.chapter}.${it.para}.${it.start}" }}"
    private var query = ""
    private var searchAll = true

    /** Quiet page footer and hairline progress state rendered directly by PageView. */
    var footerLeft: String = ""
        private set
    var footerRight: String = ""
        private set
    var bookProgressFraction: Float = 0f
        private set

    private var chapterPagesSig = ""
    private val measuredChapterPages = HashMap<Int, Int>()
    var bookPage = 1
        private set
    var bookTotalPages = 1
        private set

    private val page = PageView(a, this)
    private var top = LinearLayout(a)
    private var topRow = LinearLayout(a)
    private var subtitleLabel = TextView(a)
    private var bookmarkBtn: FrameLayout? = null
    private var bottom = LinearLayout(a)
    private var bottomMetaLeft = TextView(a)
    private var bottomMetaRight = TextView(a)
    private var scrubber: SeekBar? = null
    private var scrubbing = false
    private var prevChapBtn: View? = null
    private var nextChapBtn: View? = null
    private var listenBtnContainer: View? = null
    private var listenIcon: ImageView? = null
    private var listenLabel: TextView? = null
    private var appearanceTab = 0

    private var panel: View? = null
    private var panelGravity = Gravity.BOTTOM
    /** Toolbar and status bar; hidden by default so the page uses the whole screen. */
    private var chrome = false
    private var insetTop = 0
    private var insetBottom = 0
    private val handler = Handler(Looper.getMainLooper())
    private val saveLater = Runnable { saveProgress() }
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private var dirty = false

    // Read aloud, with the phone's own text-to-speech voice.
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var reading = false
    val isReadingAloud get() = reading
    /** The block being read aloud (an index into the page's blocks), or -1. */
    var aloudBlock = -1
        private set
    /** The word being said, as character positions in that block's text. */
    var aloudWord: IntRange? = null
        private set

    init {
        loadChapter(chapter, opened.getDouble("position").toFloat())
        rebuild()
    }

    override val view: View get() = this

    override fun setInsets(t: Int, b: Int, cutout: Int) {
        insetTop = t
        insetBottom = b
        var changed = false
        if (page.safeTop != cutout) { page.safeTop = cutout; changed = true }
        if (page.safeBottom != b) { page.safeBottom = b; changed = true }
        if (changed) page.relayout()
        topRow.setPadding(a.dp(8), t + a.dp(6), a.dp(8), a.dp(8))
        (bottom.layoutParams as? FrameLayout.LayoutParams)?.let { blp ->
            blp.setMargins(a.dp(10), 0, a.dp(10), b + a.dp(8))
            bottom.layoutParams = blp
        }
        (endPill?.layoutParams as? FrameLayout.LayoutParams)?.let { elp ->
            elp.bottomMargin = b + a.dp(24)
            endPill?.layoutParams = elp
        }
    }

    private fun applyWindowOptions() {
        val t = Settings.typo
        if (t.optBoolean("keep_screen_on")) {
            a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            a.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        val b = t.optDouble("reader_brightness", -1.0).toFloat()
        val lp = a.window.attributes
        lp.screenBrightness = if (b < 0f) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else b.coerceIn(0.02f, 1f)
        a.window.attributes = lp
    }

    private fun restoreWindowOptions() {
        a.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val lp = a.window.attributes
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        a.window.attributes = lp
    }

    /** Recreates the chrome (after a theme change) while keeping the reading position. */
    override fun rebuild() {
        val p = Settings.pal
        removeAllViews()
        setBackgroundColor(p.bg)
        applyWindowOptions()
        page.paged = Settings.typo.optString("reading_mode") != "Scroll"
        addView(page, frame())
        page.relayout()

        top = a.column().apply {
            setBackgroundColor(alpha(p.surface, 0.96f))
            elevation = a.dpf(4)
        }
        topRow = a.row()
        topRow.addView(a.iconButton(R.drawable.ic_back, p.text, "Back to library") { a.closeReader() })

        val titleCol = a.column().apply {
            setPadding(a.dp(6), a.dp(4), a.dp(6), a.dp(4))
            background = RippleDrawable(ColorStateList.valueOf(alpha(p.text, 0.1f)), null, rounded(0xFFFFFFFF.toInt(), a.dpf(8)))
            isClickable = true
            setOnClickListener { openContents() }
        }
        titleCol.addView(a.label(meta.getString("title"), if (a.resources.configuration.screenWidthDp >= 600) 17f else 15.5f, p.text, bold = true, lines = 1))
        subtitleLabel = a.label("", 12f, p.muted, lines = 1)
        titleCol.addView(subtitleLabel)
        topRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        bookmarkBtn = a.iconButton(R.drawable.ic_bookmark, p.text, "Bookmark this page") { toggleBookmarkAtCursor() }
        topRow.addView(bookmarkBtn)
        lateinit var moreBtn: FrameLayout
        moreBtn = a.iconButton(R.drawable.ic_more, p.text, "More options") { showOverflowMenu(moreBtn) }
        topRow.addView(moreBtn)
        top.addView(topRow)
        top.addView(View(a).apply { setBackgroundColor(p.border) }, lp(h = a.dp(1)))
        addView(top, frame(h = ViewGroup.LayoutParams.WRAP_CONTENT, gravity = Gravity.TOP))

        // Modern 2-tier floating bottom bar: metadata + scrubber, then 4-button labeled dock.
        bottom = a.column().apply {
            background = rounded(alpha(p.surface, 0.97f), a.dpf(18), p.border, a.dp(1))
            elevation = a.dpf(8)
            setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(8))
        }
        val metaRow = a.row().apply { setPadding(a.dp(4), 0, a.dp(4), a.dp(2)) }
        bottomMetaLeft = a.label("", 12.5f, p.text, bold = true, lines = 1)
        bottomMetaRight = a.label("", 12.5f, p.muted, lines = 1).apply { gravity = Gravity.END }
        metaRow.addView(bottomMetaLeft, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = a.dp(8) })
        metaRow.addView(bottomMetaRight)
        bottom.addView(metaRow)

        val scrubRow = a.row().apply { setPadding(0, a.dp(2), 0, a.dp(4)) }
        prevChapBtn = a.iconButton(R.drawable.ic_prev, p.text, "Previous chapter") {
            if (chapter > 0) jumpChapter(chapter - 1, 0f)
        }
        scrubRow.addView(prevChapBtn)
        scrubber = SeekBar(a).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(p.accentMark)
            thumbTintList = ColorStateList.valueOf(p.accentMark)
            progressBackgroundTintList = ColorStateList.valueOf(p.border)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(s: SeekBar?) {
                    scrubbing = true
                }
                override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val f = progress / 1000f
                    if (page.paged && page.pageCount > 0) {
                        val tp = Math.round(f * (page.pageCount - 1)).coerceIn(0, page.pageCount - 1)
                        bottomMetaLeft.text = "Chapter page ${tp + 1} of ${page.pageCount}"
                    }
                    page.goToFraction(f)
                }
                override fun onStopTrackingTouch(s: SeekBar?) {
                    scrubbing = false
                    positionChanged()
                }
            })
        }
        scrubRow.addView(scrubber, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        nextChapBtn = a.iconButton(R.drawable.ic_next, p.text, "Next chapter") {
            if (chapter + 1 < chapters.size) jumpChapter(chapter + 1, 0f)
        }
        scrubRow.addView(nextChapBtn)
        bottom.addView(scrubRow)

        bottom.addView(View(a).apply { setBackgroundColor(alpha(p.border, 0.7f)) }, lp(h = a.dp(1), top = a.dp(2), bottom = a.dp(4)))

        val dock = a.row()
        fun dockItem(iconRes: Int, title: String, active: Boolean = false, onClick: () -> Unit): Triple<LinearLayout, ImageView, TextView> {
            val col = a.column().apply {
                gravity = Gravity.CENTER
                setPadding(a.dp(4), a.dp(6), a.dp(4), a.dp(4))
                background = RippleDrawable(
                    ColorStateList.valueOf(alpha(p.text, 0.14f)),
                    if (active) rounded(alpha(p.accent, 0.14f), a.dpf(10)) else null,
                    rounded(0xFFFFFFFF.toInt(), a.dpf(10)),
                )
                isClickable = true
                setOnClickListener { onClick() }
                contentDescription = title
            }
            val iv = a.icon(iconRes, if (active) p.accentText else p.text, 20)
            val tv = a.label(title, 11.5f, if (active) p.accentText else p.muted, bold = active, lines = 1).apply { gravity = Gravity.CENTER }
            col.addView(iv)
            col.addView(tv, lp(LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = a.dp(2) })
            return Triple(col, iv, tv)
        }
        val (contentsItem, _, _) = dockItem(R.drawable.ic_list, "Contents") { openContents() }
        val (searchItem, _, _) = dockItem(R.drawable.ic_search, "Search") { openSearch() }
        val (listenItem, lIcon, lLabel) = dockItem(if (reading) R.drawable.ic_stop else R.drawable.ic_volume, if (reading) "Stop" else "Listen", reading) { toggleAloud() }
        val (displayItem, _, _) = dockItem(R.drawable.ic_text, "Display") { openAppearance() }
        listenBtnContainer = listenItem
        listenIcon = lIcon
        listenLabel = lLabel
        listOf(contentsItem, searchItem, listenItem, displayItem).forEach {
            dock.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        bottom.addView(dock)

        addView(bottom, frame(h = ViewGroup.LayoutParams.WRAP_CONTENT, gravity = Gravity.BOTTOM))
        val pillText = if (meta.optBoolean("ao3", false)) "End of work · Kudos & more" else "End of work · Note & actions"
        val pill = a.row().apply {
            background = rounded(p.accent, a.dpf(22))
            elevation = a.dpf(6)
            setPadding(a.dp(18), a.dp(10), a.dp(18), a.dp(10))
            addView(a.icon(if (meta.optBoolean("ao3", false)) R.drawable.ic_heart else R.drawable.ic_edit, p.onAccent, 16), lp(-2).apply { rightMargin = a.dp(8) })
            addView(a.label(pillText, 13.5f, p.onAccent, bold = true))
            setOnClickListener { openEndOfWorkSheet() }
            visibility = View.GONE
        }
        endPill = pill
        addView(pill, frame(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = insetBottom + a.dp(24)
        })
        setInsets(insetTop, insetBottom, page.safeTop)
        showChrome(chrome)
        positionChanged()
    }

    private fun updateEndPill() {
        val pill = endPill ?: return
        val show = chapter + 1 >= chapters.size && page.atEnd() && !chrome && panel == null && bar == null
        pill.gone(!show)
    }

    private fun showOverflowMenu(anchor: View) {
        val t = Settings.typo
        val ao3 = meta.optBoolean("ao3", false)
        val seriesArr = meta.optJSONArray("series")
        val firstSeries = seriesArr?.takeIf { it.length() > 0 }?.getJSONObject(0)
        val m = a.popupMenu(anchor)
        if (ao3) {
            m.menu.add(0, 1, 1, if (kudosed) "Kudosed ✓" else "Leave kudos on AO3")
            m.menu.add(0, 9, 2, "Bookmark work…")
            m.menu.add(0, 10, 3, "Mark for Later")
            m.menu.add(0, 2, 4, "Open on AO3")
        }
        m.menu.add(0, 8, 5, "Personal note…")
        if (firstSeries != null && firstSeries.optString("name").isNotEmpty()) {
            m.menu.add(0, 11, 6, "Browse series…")
        }
        m.menu.add(0, 7, 7, "End-of-work actions…")
        m.menu.add(0, 3, 8, "Reading ruler").apply {
            isCheckable = true
            isChecked = t.optBoolean("reading_ruler")
        }
        m.menu.add(0, 4, 9, "Focus mode").apply {
            isCheckable = true
            isChecked = t.optBoolean("focus_mode")
        }
        m.menu.add(0, 5, 10, "Keep screen awake").apply {
            isCheckable = true
            isChecked = t.optBoolean("keep_screen_on")
        }
        m.menu.add(0, 6, 11, "All reading settings…")
        m.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> kudos()
                2 -> openOnAo3()
                3 -> {
                    t.put("reading_ruler", !t.optBoolean("reading_ruler"))
                    Settings.save()
                    page.invalidate()
                }
                4 -> {
                    t.put("focus_mode", !t.optBoolean("focus_mode"))
                    Settings.save()
                    page.relayout()
                    positionChanged()
                }
                5 -> {
                    t.put("keep_screen_on", !t.optBoolean("keep_screen_on"))
                    Settings.save()
                    applyWindowOptions()
                }
                6 -> {
                    a.closeReader()
                    a.openSettings(SETTINGS_READING)
                }
                7 -> openEndOfWorkSheet()
                8 -> openPersonalNoteDialog(a, workId, meta.getString("title"), personalNotes) { personalNotes = it }
                9 -> openBookmarkWorkDialog(a, workId, meta.getString("title"), meta, personalNotes) {
                    if (personalNotes.isBlank()) {
                        val updated = runCatching { Core.arr("library").objects().firstOrNull { it.getJSONObject("meta").getString("id") == workId }?.optString("personal_notes").orEmpty() }.getOrDefault("")
                        if (updated.isNotBlank()) personalNotes = updated
                    }
                }
                10 -> openMarkForLaterAction(a, workId, meta.getString("title"), meta)
                11 -> if (firstSeries != null) {
                    val sId = firstSeries.strOrEmpty("id")
                    val sName = firstSeries.strOrEmpty("name")
                    if (sId.isNotEmpty()) openSeriesDialog(a, sId, sName)
                    else {
                        a.closeReader()
                        searchForTag(a, "tag", sName)
                    }
                }
            }
            true
        }
        m.show()
    }

    private fun openOnAo3() {
        val url = meta.optString("url").takeIf { it.startsWith("http") }
            ?: "https://archiveofourown.org/works/$workId"
        runCatching { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { a.toast("Couldn't open browser") }
    }

    // ---- chapters and position ----------------------------------------------------------

    private fun loadChapter(i: Int, anchor: Float) {
        chapter = i
        chapterHighlights = highlights.filter { it.getInt("chapter") == i }
        chapterJson = Core.obj("work.chapter", json("index" to i))
        page.setChapter(anchor)
        dirty = true
    }

    fun goChapter(i: Int, anchor: Float) {
        if (i !in chapters.indices) return
        loadChapter(i, anchor)
        positionChanged()
    }

    /** A chapter change from the menus: the new text fades in. */
    private fun jumpChapter(i: Int, anchor: Float) {
        goChapter(i, anchor)
        Anim.enter(page, alpha = 0.15f, ms = 200)
    }

    fun nextChapter() {
        if (chapter + 1 < chapters.size) goChapter(chapter + 1, 0f) else onReachedPastEnd()
    }

    fun onReachedPastEnd() {
        openEndOfWorkSheet()
    }

    private fun openWorkOrFetch(id: String) {
        val inLib = runCatching { Core.arr("library").objects().any { it.getJSONObject("meta").getString("id") == id } }.getOrDefault(false)
        if (inLib) {
            a.openWork(id)
        } else {
            a.toast("Downloading work from AO3…")
            a.startFetch(id, open = true)
        }
    }

    private fun openEndOfWorkSheet() {
        val p = Settings.pal
        val ao3 = meta.optBoolean("ao3", false)
        val title = meta.getString("title")
        val authors = meta.optJSONArray("authors")?.strings()?.joinToString(", ").orEmpty()
        val seriesArr = meta.optJSONArray("series")
        val col = a.column()
        val scroller = ScrollView(a).apply { addView(col) }
        lateinit var dlg: android.app.Dialog

        val heading = when {
            chapter + 1 < chapters.size -> "Work actions"
            meta.optBoolean("complete", true) -> "Finished reading"
            else -> "End of posted chapters"
        }
        col.addView(a.label(title, 17f, p.text, bold = true, lines = 2))
        if (authors.isNotBlank()) col.addView(a.label("by $authors", 13f, p.muted, lines = 1), lp(top = a.dp(2)))

        if (personalNotes.isNotBlank()) {
            col.addView(a.label("Your note: $personalNotes", 13f, alpha(p.text, 0.9f), lines = 4).apply {
                background = rounded(p.notesBg, a.dpf(8))
                setPadding(a.dp(12), a.dp(8), a.dp(12), a.dp(8))
            }, lp(top = a.dp(10)))
        }

        if (ao3) {
            val kLabel = if (kudosed) "Kudosed ✓" else "Leave kudos on AO3"
            lateinit var kBtn: TextView
            kBtn = a.button(kLabel, if (kudosed) Kind.Tonal else Kind.Primary, R.drawable.ic_heart_fill) {
                kudos { kBtn.text = "Kudosed ✓" }
            }
            col.addView(kBtn, lp(top = a.dp(12)))

            val ao3Row = a.row()
            val half = { first: Boolean -> LinearLayout.LayoutParams(0, -2, 1f).apply { if (!first) leftMargin = a.dp(8) } }
            ao3Row.addView(a.button("Bookmark", Kind.Tonal, R.drawable.ic_bookmark_fill) {
                dlg.dismiss()
                openBookmarkWorkDialog(a, workId, title, meta, personalNotes)
            }, half(true))
            ao3Row.addView(a.button("For later", Kind.Secondary, R.drawable.ic_bookmark) {
                openMarkForLaterAction(a, workId, title, meta)
            }, half(false))
            col.addView(ao3Row, lp(top = a.dp(8)))

            col.addView(a.button("Read & post comments", Kind.Secondary, R.drawable.ic_chat) {
                dlg.dismiss()
                openContents(initialTab = 3)
            }, lp(top = a.dp(8)))
        }

        col.addView(a.button(if (personalNotes.isBlank()) "Add personal note…" else "Edit personal note…", Kind.Secondary, R.drawable.ic_edit) {
            dlg.dismiss()
            openPersonalNoteDialog(a, workId, title, personalNotes) { personalNotes = it }
        }, lp(top = a.dp(8)))

        if (seriesArr != null && seriesArr.length() > 0) {
            col.addView(View(a).apply { setBackgroundColor(p.border) }, lp(h = a.dp(1), top = a.dp(12), bottom = a.dp(10)))
            for (i in 0 until seriesArr.length()) {
                val s = seriesArr.getJSONObject(i)
                val sId = s.strOrEmpty("id")
                val sName = s.strOrEmpty("name")
                val part = s.optInt("part", 1)
                val prevId = s.strOrEmpty("previous_work_id")
                val nextId = s.strOrEmpty("next_work_id")
                if (sName.isNotEmpty()) {
                    col.addView(a.label("Part $part of $sName", 13.5f, p.accentText, bold = true, lines = 2), lp(bottom = a.dp(6)))
                }
                if (prevId.isNotEmpty() || nextId.isNotEmpty()) {
                    val navRow = a.row()
                    if (prevId.isNotEmpty()) {
                        navRow.addView(a.button("Previous part", Kind.Secondary, R.drawable.ic_prev) {
                            dlg.dismiss()
                            openWorkOrFetch(prevId)
                        }, LinearLayout.LayoutParams(0, -2, 1f).apply { if (nextId.isNotEmpty()) rightMargin = a.dp(8) })
                    }
                    if (nextId.isNotEmpty()) {
                        navRow.addView(a.button("Next in series", Kind.Primary, R.drawable.ic_next) {
                            dlg.dismiss()
                            openWorkOrFetch(nextId)
                        }, LinearLayout.LayoutParams(0, -2, 1f))
                    }
                    col.addView(navRow, lp(bottom = a.dp(6)))
                }
                if (sId.isNotEmpty()) {
                    col.addView(a.button("Browse full series", Kind.Ghost) {
                        dlg.dismiss()
                        openSeriesDialog(a, sId, sName)
                    }, lp(bottom = a.dp(4)))
                }
            }
        }

        val host = FrameLayout(a)
        host.addView(scroller, LinearLayout.LayoutParams(-1, (a.resources.displayMetrics.heightPixels * 0.56f).toInt().coerceAtMost(a.dp(460))))
        dlg = a.dialog(heading, null, host, ok = null, cancel = "Keep reading")
    }

    fun prevChapter(toEnd: Boolean) {
        if (chapter > 0) goChapter(chapter - 1, if (toEnd) Float.MAX_VALUE else 0f)
    }

    /** Updates the status bar, quiet page footer, bookmark button and schedules a progress save. */
    private var lastStats = 0L
    private val statsLater = Runnable { positionChanged() }

    fun positionChanged() {
        if (chapterJson == null) return
        // Scrolling calls this every frame: update at most about eight times a second, and once
        // more when it stops.
        val now = android.os.SystemClock.uptimeMillis()
        handler.removeCallbacks(statsLater)
        if (now - lastStats < 120) {
            handler.postDelayed(statsLater, 130)
            return
        }
        lastStats = now
        val anchor = page.anchor()
        val stats = runCatching { Core.obj("progress.stats", json("chapter" to chapter, "position" to anchor.toDouble())) }.getOrNull()
        val pct = (stats?.optDouble("percentage") ?: 0.0).coerceIn(0.0, 100.0)
        val wpm = stats?.optInt("wpm", 0)?.takeIf { it > 0 } ?: Settings.config.optInt("words_per_minute", 230)
        val wpmDisplay = if (stats != null && !stats.isNull("wpm_measured") && stats.optInt("wpm_measured", 0) > 0) stats.getInt("wpm_measured") else wpm
        val done = chapter + 1 >= chapters.size && page.atEnd()

        val sig = page.pageLayoutSignature()
        if (sig != chapterPagesSig) {
            chapterPagesSig = sig
            measuredChapterPages.clear()
        }
        val curPages = page.pageCount.coerceAtLeast(1)
        if (page.paged && page.width > 0) {
            measuredChapterPages[chapter] = curPages
        }

        val totalWords = stats?.optLong("total_words", 0L) ?: 0L
        val wordsRead = stats?.optLong("words_read", 0L) ?: 0L
        val chWords = stats?.optLong("chapter_words", 0L) ?: 0L
        val chWordsRead = stats?.optLong("chapter_words_read", 0L) ?: 0L
        val wordsLeft = stats?.optLong("words_left", 0L) ?: 0L
        val chWordsLeft = stats?.optLong("chapter_words_left", 0L) ?: 0L

        if (!page.paged) {
            val estWpp = page.estimatedWordsPerPage()
            bookTotalPages = maxOf(1, (totalWords / estWpp).roundToInt())
            bookPage = (wordsRead / estWpp).roundToInt().coerceIn(1, bookTotalPages)
        } else if (chapters.size <= 1) {
            bookTotalPages = curPages
            bookPage = page.currentPageIndex + 1
        } else {
            val wpp = if (chWords > 0 && curPages > 0) (chWords.toFloat() / curPages).coerceIn(80f, 1200f) else page.estimatedWordsPerPage()
            val wordsBeforeCh = (wordsRead - chWordsRead).coerceAtLeast(0L)
            val pagesBeforeCh = (wordsBeforeCh / wpp).roundToInt().coerceAtLeast(chapter)
            val wordsAfterCh = (totalWords - wordsBeforeCh - chWords).coerceAtLeast(0L)
            val remainingChapters = (chapters.size - 1 - chapter).coerceAtLeast(0)
            val pagesAfterCh = if (remainingChapters == 0) 0 else (wordsAfterCh / wpp).roundToInt().coerceAtLeast(remainingChapters)
            bookPage = (pagesBeforeCh + page.currentPageIndex + 1).coerceAtLeast(1)
            bookTotalPages = (pagesBeforeCh + curPages + pagesAfterCh).coerceAtLeast(bookPage)
        }

        val t = Settings.typo
        val mode = t.optString("page_number_mode", "book")
        val spreadTwo = page.spread && page.paged && page.currentPageIndex + 1 < curPages
        val bookLabel = if (spreadTwo) "p. $bookPage–${minOf(bookPage + 1, bookTotalPages)} / $bookTotalPages" else "p. $bookPage of $bookTotalPages"
        val chPageStr = if (spreadTwo) "Ch p. ${page.currentPageIndex + 1}–${page.currentPageIndex + 2}/$curPages" else "Ch p. ${page.currentPageIndex + 1}/$curPages"

        footerLeft = when (mode) {
            "chapter" -> if (page.paged) "Ch ${chapter + 1}/${chapters.size} · ${page.currentPageIndex + 1}/$curPages" else "Ch ${chapter + 1}/${chapters.size}"
            "both" -> if (page.paged) "p. $bookPage/$bookTotalPages · Ch ${page.currentPageIndex + 1}/$curPages" else "p. $bookPage/$bookTotalPages · Ch ${chapter + 1}"
            else -> if (spreadTwo) "p. $bookPage–${minOf(bookPage + 1, bookTotalPages)} of $bookTotalPages" else "p. $bookPage of $bookTotalPages"
        }

        val rightParts = mutableListOf<String>()
        if (t.optBoolean("show_footer_percent", true)) rightParts += "${pct.toInt()}%"
        if (t.optBoolean("show_footer_time_left", true)) rightParts += if (done) "Done" else "${minutes(wordsLeft, wpm)} left"
        if (t.optBoolean("show_reading_speed", false)) rightParts += "$wpmDisplay wpm"
        if (t.optBoolean("show_footer_clock", false)) rightParts += clockFormat.format(Date())
        footerRight = rightParts.joinToString(" · ")

        if (!scrubbing) {
            bottomMetaLeft.text = when (mode) {
                "chapter" -> if (chapters.size > 1) "$chPageStr · Ch ${chapter + 1}/${chapters.size}" else chPageStr
                "both" -> "$bookLabel ($chPageStr)"
                else -> if (chapters.size > 1) "$bookLabel · Ch ${chapter + 1}/${chapters.size}" else bookLabel
            }
            scrubber?.progress = (page.pageFraction() * 1000f).roundToInt().coerceIn(0, 1000)
        }
        bottomMetaRight.text = if (done) "Finished" else {
            val r = mutableListOf("${pct.toInt()}%", "${minutes(wordsLeft, wpm)} left")
            if (chapters.size > 1) r += "Ch ${minutes(chWordsLeft, wpm)}"
            if (t.optBoolean("show_reading_speed", false)) r += "$wpmDisplay wpm"
            r.joinToString(" · ")
        }
        val chTitle = chapterJson?.optString("title")?.takeIf { it.isNotBlank() } ?: "Chapter ${chapter + 1}"
        subtitleLabel.text = if (chapters.size > 1) "Ch ${chapter + 1} of ${chapters.size} · $chTitle" else chTitle
        prevChapBtn?.alpha = if (chapter > 0) 1f else 0.35f
        nextChapBtn?.alpha = if (chapter + 1 < chapters.size) 1f else 0.35f

        bookProgressFraction = (pct / 100.0).toFloat().coerceIn(0f, 1f)
        updateBookmarkButton()
        updateEndPill()
        page.contentDescription = page.visibleText()
        page.invalidate()

        dirty = true
        handler.removeCallbacks(saveLater)
        handler.postDelayed(saveLater, 3000)
    }

    fun handleVolumeKey(down: Boolean): Boolean {
        if (!Settings.typo.optBoolean("volume_key_turn") || reading || panel != null) return false
        page.scrollPageStep(down)
        return true
    }

    override fun saveProgress() {
        if (!dirty) return
        dirty = false
        val done = chapter + 1 >= chapters.size && page.atEnd()
        runCatching { Core.req("progress.save", json("chapter" to chapter, "position" to page.anchor().toDouble(), "completed" to done)) }
    }

    // ---- read aloud ----------------------------------------------------------------------

    private fun toggleAloud() = if (reading) stopAloud() else startAloud()

    private fun startAloud() {
        reading = true
        updateAloudButton()
        if (tts == null) {
            tts = TextToSpeech(a) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    ttsReady = true
                    if (reading) sayFrom(page.firstSpeakable())
                } else {
                    // No voice to use: try again from scratch next time.
                    tts?.shutdown()
                    tts = null
                    a.toast("Read aloud needs a voice: Settings → Accessibility → Text-to-speech")
                    stopAloud()
                }
            }.apply { setOnUtteranceProgressListener(progress) }
        } else if (ttsReady) sayFrom(page.firstSpeakable())
    }

    private fun say(block: Int) {
        val text = page.speakText(block) ?: return stopAloud()
        aloudBlock = block
        aloudWord = null
        tts?.setSpeechRate(Settings.config.optDouble("speech_rate", 1.0).toFloat().coerceIn(0.5f, 2f))
        // Voices take a few thousand characters at a time: a long paragraph goes in pieces, broken
        // after a sentence or a space. Each piece's id carries where it starts ("b12@3990").
        val most = (TextToSpeech.getMaxSpeechInputLength() - 100).coerceAtLeast(500)
        var from = 0
        while (from < text.length) {
            var to = minOf(text.length, from + most)
            if (to < text.length) {
                val cut = text.lastIndexOf(". ", to).takeIf { it > from + most / 2 } ?: text.lastIndexOf(' ', to).takeIf { it > from }
                if (cut != null) to = cut + 1
            }
            tts?.speak(text.substring(from, to), if (from == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, if (to >= text.length) "b$block" else "b$block@$from")
            from = to
        }
        page.followAloud()
        page.invalidate()
    }

    private fun sayFrom(block: Int?) = if (block == null) aloudNext(-1) else say(block)

    /** On to the next block worth reading, or into the next chapter. */
    private fun aloudNext(after: Int) {
        val next = page.nextSpeakable(after)
        when {
            next != null -> say(next)
            chapter + 1 < chapters.size -> {
                goChapter(chapter + 1, 0f)
                page.nextSpeakable(-1)?.let { say(it) } ?: stopAloud()
            }
            else -> stopAloud()
        }
    }

    fun stopAloud() {
        reading = false
        tts?.stop()
        aloudBlock = -1
        aloudWord = null
        updateAloudButton()
        page.invalidate()
    }

    /** The reader turned the page or scrolled away while reading aloud: carry on from there. */
    fun userMoved() {
        if (reading && ttsReady && !page.showing(aloudBlock)) sayFrom(page.firstSpeakable())
    }

    private fun updateAloudButton() {
        val container = listenBtnContainer ?: return
        val p = Settings.pal
        listenIcon?.setImageResource(if (reading) R.drawable.ic_stop else R.drawable.ic_volume)
        listenIcon?.imageTintList = ColorStateList.valueOf(if (reading) p.accentText else p.text)
        listenLabel?.text = if (reading) "Stop" else "Listen"
        listenLabel?.setTextColor(if (reading) p.accentText else p.muted)
        listenLabel?.typeface = Settings.face(reading)
        val tip = if (reading) "Stop reading aloud" else "Read aloud"
        container.tooltipText = tip
        container.contentDescription = tip
        (container.background as? RippleDrawable)?.setDrawable(
            0,
            if (reading) rounded(alpha(p.accent, 0.14f), a.dpf(10)) else null,
        )
    }

    private val progress = object : UtteranceProgressListener() {
        override fun onStart(id: String?) {}
        override fun onDone(id: String?) {
            handler.post { if (reading && id == "b$aloudBlock") aloudNext(aloudBlock) }
        }
        @Deprecated("Deprecated in Java")
        override fun onError(id: String?) {
            handler.post { stopAloud() }
        }
        override fun onRangeStart(id: String?, start: Int, end: Int, frame: Int) {
            handler.post {
                // A later piece of a long paragraph says where in it the piece starts.
                val (block, offset) = id.orEmpty().removePrefix("b").split('@').let { it[0] to (it.getOrNull(1)?.toIntOrNull() ?: 0) }
                if (reading && block == "$aloudBlock") {
                    aloudWord = (start + offset) until (end + offset)
                    page.followAloud()
                    page.invalidate()
                }
            }
        }
    }

    /** The reader is closing: let the voice go and restore system window settings. */
    override fun close() {
        reading = false
        tts?.stop()
        tts?.shutdown()
        tts = null
        restoreWindowOptions()
    }

    // ---- selection, highlights, notes and definitions ----------------------------------

    /** Shows what can be done with the selection (or the highlight `existing`), above `top`, or
     *  below `bottom` when there's no room above. */
    fun showSelectionBar(x: Float, top: Float, bottom: Float, existing: JSONObject?) {
        hideSelectionBar()
        val p = Settings.pal
        val row = a.row().apply {
            background = rounded(p.card, a.dpf(14), p.border, a.dp(1))
            elevation = a.dpf(6)
            setPadding(a.dp(8), a.dp(2), a.dp(2), a.dp(2))
        }
        HIGHLIGHTS.forEachIndexed { i, c ->
            val chosen = existing != null && existing.optInt("color") == i
            row.addView(View(a).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(Pal.opaque(c))
                    if (chosen) setStroke(a.dp(2), p.text)
                }
                contentDescription = "${HIGHLIGHT_NAMES[i]} highlight"
                tooltipText = contentDescription
                setOnClickListener { saveHighlight(existing?.let { JSONObject(it.toString()).put("color", i) } ?: page.selectionHighlight(i)) }
            }, LinearLayout.LayoutParams(a.dp(26), a.dp(26)).apply { leftMargin = a.dp(5); rightMargin = a.dp(5) })
        }
        row.addView(View(a).apply { setBackgroundColor(p.border) }, LinearLayout.LayoutParams(a.dp(1), a.dp(24)).apply { leftMargin = a.dp(6); rightMargin = a.dp(2) })
        row.addView(a.iconButton(R.drawable.ic_edit, p.text, if (existing?.optString("note").isNullOrEmpty()) "Add a note" else "Edit the note") { editNote(existing) })
        row.addView(a.iconButton(R.drawable.ic_copy, p.text, "Copy") { copy(existing?.getString("text") ?: page.selectedText()) })
        if (existing == null && page.selectedText().split(Regex("\\s+")).size <= 3) row.addView(a.iconButton(R.drawable.ic_book, p.text, "Define") { define(page.selectedText()) })
        if (existing != null) row.addView(a.iconButton(R.drawable.ic_delete, p.text, "Remove highlight") {
            highlights = Core.arr("highlight.remove", json("id" to workId, "highlight" to existing.getString("id"))).objects()
            highlightsChanged()
        })
        row.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val w = row.measuredWidth
        val h = row.measuredHeight
        val gap = a.dp(10)
        val y = if (top - h - gap > insetTop + a.dp(8)) top - h - gap else (bottom + gap).coerceAtMost((height - h - insetBottom - a.dp(8)).toFloat())
        val lp = frame(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            leftMargin = (x - w / 2).toInt().coerceIn(a.dp(8), (width - w - a.dp(8)).coerceAtLeast(a.dp(8)))
            topMargin = y.toInt()
        }
        addView(row, lp)
        bar = row
        updateEndPill()
        Anim.enter(row, dy = a.dpf(6), ms = 140)
    }

    fun hideSelectionBar() {
        bar?.let { removeView(it) }
        bar = null
        updateEndPill()
    }

    private fun highlightsChanged() {
        chapterHighlights = highlights.filter { it.getInt("chapter") == chapter }
        highlightsVersion++
        hideSelectionBar()
        page.relayout()
    }

    private fun saveHighlight(h: JSONObject?) {
        if (h == null) return
        highlights = Core.arr("highlight.save", json("id" to workId, "highlight" to h)).objects()
        highlightsChanged()
    }

    /** A note on a highlight (made yellow if the passage wasn't highlighted yet). */
    private fun editNote(existing: JSONObject?) {
        val h = existing?.let { JSONObject(it.toString()) } ?: page.selectionHighlight(0) ?: return
        hideSelectionBar()
        val p = Settings.pal
        val box = a.column()
        // The passage, with a bar of its highlight colour beside it.
        val quote = a.row().apply { gravity = Gravity.TOP }
        quote.addView(View(a).apply { background = rounded(Pal.opaque(HIGHLIGHTS[h.optInt("color").coerceIn(0, 3)]), a.dpf(1.5f)) },
            LinearLayout.LayoutParams(a.dp(3), ViewGroup.LayoutParams.MATCH_PARENT).apply { rightMargin = a.dp(10) })
        quote.addView(a.label(h.optString("text"), 13.5f, alpha(p.text, 0.8f), lines = 3).apply { setTypeface(typeface, android.graphics.Typeface.ITALIC) }, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(quote, lp(bottom = a.dp(12)))
        val input = a.input("Your note").apply {
            isSingleLine = false
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setText(h.optString("note"))
        }
        box.addView(input, lp())
        a.dialog(if (h.optString("note").isEmpty()) "Add a note" else "Edit the note", body = box, ok = "Save") {
            h.put("note", input.text.toString().trim())
            saveHighlight(h)
            a.toast("Note saved")
            true
        }
        input.requestFocus()
    }

    private fun copy(text: String) {
        if (text.isEmpty()) return
        a.getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(android.content.ClipData.newPlainText("Passage", text))
        // Android 13 and later show their own notice.
        if (android.os.Build.VERSION.SDK_INT < 33) a.toast("Copied")
        page.clearSelection()
    }

    /** Wiktionary's meanings of a word, in a panel at the bottom. */
    private fun define(text: String) {
        val p = Settings.pal
        page.clearSelection()
        val word = text.trim().trim { !it.isLetterOrDigit() && it != '-' && it != '\'' }
        val box = a.column().apply { setPadding(a.dp(20), a.dp(16), a.dp(20), insetBottom + a.dp(14)) }
        val head = a.row()
        head.addView(a.label(word, 21f, p.text, bold = true, lines = 1), LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(a.iconButton(R.drawable.ic_close, p.text, "Close") { closePanel() })
        box.addView(head)
        val body = a.column()
        body.addView(a.label("Looking it up…", 14f, p.muted), lp(top = a.dp(8)))
        val cap = (height * 0.6f).toInt()
        val scroll = object : android.widget.ScrollView(a) {
            override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
        }
        scroll.addView(body)
        box.addView(scroll, lp())
        box.addView(a.label("From Wiktionary", 11.5f, p.muted), lp(top = a.dp(10)))
        showPanel(box, Gravity.BOTTOM, height = ViewGroup.LayoutParams.WRAP_CONTENT)
        Core.background("define", json("word" to word)) { r ->
            body.removeAllViews()
            r.onSuccess { res ->
                for (m in (res as JSONObject).getJSONArray("meanings").objects()) {
                    body.addView(a.label(m.getString("part"), 13f, p.accentText, bold = true), lp(top = a.dp(12), bottom = a.dp(4)))
                    m.getJSONArray("definitions").strings().take(6).forEachIndexed { i, d ->
                        val line = a.row().apply { gravity = Gravity.TOP }
                        line.addView(a.label("${i + 1}.", 14f, p.muted), LinearLayout.LayoutParams(a.dp(22), -2))
                        line.addView(a.label(d, 14.5f, p.text).apply { setLineSpacing(0f, 1.15f) }, LinearLayout.LayoutParams(0, -2, 1f))
                        body.addView(line, lp(bottom = a.dp(6)))
                    }
                }
            }.onFailure { body.addView(a.label(it.message ?: "Couldn't look it up.", 14f, p.muted), lp(top = a.dp(8))) }
        }
    }

    // ---- chrome and panels --------------------------------------------------------------

    fun toggleChrome() {
        if (panel != null) return closePanel()
        hideSelectionBar()
        chrome = !chrome
        showChrome(chrome, animate = true)
    }

    private fun showChrome(on: Boolean, animate: Boolean = false) {
        slide(top, on, fromTop = true, animate)
        slide(bottom, on, fromTop = false, animate)
        a.immersive(!on)
        updateEndPill()
    }

    /** Shows or hides a toolbar, sliding it from or to its edge of the screen. */
    private fun slide(v: View, show: Boolean, fromTop: Boolean, animate: Boolean) {
        val away = { (if (fromTop) -1f else 1f) * v.height.coerceAtLeast(a.dp(56)) * 0.7f }
        if (!animate || !Anim.on) {
            v.animate().cancel()
            v.alpha = 1f
            v.translationY = 0f
            v.gone(!show)
        } else if (show) {
            v.alpha = 0f
            v.gone(false)
            v.post { Anim.enter(v, dy = away(), ms = 190) }
        } else if (v.visibility == View.VISIBLE) {
            Anim.exit(v, dy = away(), ms = 150) {
                v.gone(true)
                v.alpha = 1f
                v.translationY = 0f
            }
        }
    }

    /** Back button: closes a panel first. Returns false when the reader itself should close. */
    override fun back(): Boolean {
        if (bar != null) {
            page.clearSelection()
            return true
        }
        if (panel != null) {
            closePanel()
            return true
        }
        return false
    }

    private fun closePanel() {
        val pnl = panel ?: return
        panel = null
        updateEndPill()
        (a.getSystemService(InputMethodManager::class.java))?.hideSoftInputFromWindow(windowToken, 0)
        val content = (pnl as ViewGroup).getChildAt(0)
        val (dx, dy) = panelOffset(content)
        if (content != null) Anim.exit(content, dx * 0.5f, dy * 0.5f, ms = 150) {}
        Anim.exit(pnl, ms = 170) { removeView(pnl) }
    }

    /** Where a panel slides in from: its own edge of the screen. */
    private fun panelOffset(v: View?): Pair<Float, Float> {
        val w = (v?.width ?: 0).coerceAtLeast(a.dp(200)).toFloat()
        val h = (v?.height ?: 0).coerceAtLeast(a.dp(160)).toFloat()
        return when (panelGravity) {
            Gravity.START -> -w to 0f
            Gravity.TOP -> 0f to -h
            else -> 0f to h
        }
    }

    private fun showPanel(content: View, gravity: Int, width: Int = ViewGroup.LayoutParams.MATCH_PARENT, height: Int = ViewGroup.LayoutParams.MATCH_PARENT) {
        closePanel()
        val p = Settings.pal
        val scrim = FrameLayout(a).apply {
            setBackgroundColor(alpha(0xFF000000.toInt(), 0.35f))
            setOnClickListener { closePanel() }
        }
        content.isClickable = true
        content.background = rounded(p.surface, a.dpf(14), p.border, a.dp(1))
        scrim.addView(content, frame(width, height, gravity))
        panel = scrim
        panelGravity = gravity
        updateEndPill()
        addView(scrim, frame())
        if (Anim.on) {
            content.alpha = 0f
            Anim.enter(scrim, ms = 160)
            content.post {
                val (dx, dy) = panelOffset(content)
                Anim.enter(content, dx, dy, ms = 220)
            }
        }
    }

    private fun openContents(initialTab: Int = 0) {
        val p = Settings.pal
        val box = a.column().apply { setPadding(a.dp(12), insetTop + a.dp(12), a.dp(12), insetBottom + a.dp(12)) }
        val ao3 = meta.optBoolean("ao3", false)
        var tab = if (ao3) initialTab.coerceIn(0, 3) else initialTab.coerceIn(0, 2)
        val list = ListView(a).apply { divider = null; selector = rounded(0, 0f) }
        val tabsHolder = FrameLayout(a)
        // AO3 works have their comments too: the current chapter's, a page at a time.
        val footer = a.column()
        val comments = mutableListOf<JSONObject>()
        var cPage = 0
        var cNext = false
        var cLoading = false
        var cTried = false
        var cError: String? = null
        lateinit var fill: () -> Unit
        fun loadComments(page: Int) {
            cLoading = true
            cTried = true
            Core.background("ao3.comments", json("chapter" to chapter, "page" to page)) { r ->
                cLoading = false
                r.onSuccess {
                    val o = it as JSONObject
                    if (page <= 1) comments.clear()
                    comments.addAll(o.getJSONArray("comments").objects())
                    cPage = o.getInt("page")
                    cNext = o.getBoolean("has_next")
                    cError = null
                }.onFailure { cError = it.message }
                if (tab == 3) fill()
            }
        }
        fun commentsFooter() {
            footer.removeAllViews()
            if (!Core.obj("session").getBoolean("signed_in")) {
                footer.addView(a.label("Sign in to AO3 (Settings › Sources › Accounts) to leave a comment.", 12.5f, p.muted), lp(top = a.dp(8)))
                return
            }
            val draft = a.input("Write a comment…").apply {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                maxLines = 4
            }
            footer.addView(draft, lp(top = a.dp(8)))
            lateinit var post: android.widget.TextView
            post = a.button("Post", Kind.Primary) {
                val text = draft.text.toString().trim()
                if (text.isEmpty()) return@button
                post.isEnabled = false
                post.text = "Posting…"
                Core.background("ao3.comment", json("chapter" to chapter, "text" to text)) { r ->
                    post.isEnabled = true
                    post.text = "Post"
                    r.onSuccess { draft.setText(""); a.toast("Comment posted"); loadComments(1) }.onFailure { a.toast(it.message ?: "Couldn't post the comment") }
                }
            }
            footer.addView(post, lp(-2, top = a.dp(8)))
        }
        fill = fun() {
            tabsHolder.removeAllViews()
            val names = listOf("Chapters", "Bookmarks", "Highlights") + if (ao3) listOf("Comments") else emptyList()
            tabsHolder.addView(a.segmented(names, tab, counts = listOf(0, bookmarks.length(), highlights.size, 0).take(names.size)) { tab = it; fill() })
            footer.gone(tab != 3)
            if (tab == 3) {
                // Asked once when the tab opens; a failure shows, it isn't retried on its own.
                if (!cTried) loadComments(1)
                val rows = comments.toList()
                val message = when {
                    rows.isNotEmpty() -> null
                    cLoading -> "Loading comments from AO3…"
                    cError != null -> cError
                    else -> "No comments yet."
                }
                list.adapter = object : BaseAdapter() {
                    override fun getCount() = if (message != null) 1 else rows.size + if (cNext) 1 else 0
                    override fun getItem(i: Int) = i
                    override fun getItemId(i: Int) = i.toLong()
                    override fun getView(i: Int, c: View?, parent: ViewGroup?): View {
                        if (message != null) return a.label(message, 14f, p.muted).apply { setPadding(a.dp(12), a.dp(20), a.dp(12), a.dp(20)); gravity = Gravity.CENTER }
                        if (i == rows.size) return a.button(if (cLoading) "Loading…" else "Load more") { if (!cLoading) { loadComments(cPage + 1); fill() } }
                        val m = rows[i]
                        val t = a.column().apply { setPadding(a.dp(12) + a.dp(16) * m.optInt("depth").coerceAtMost(4), a.dp(10), a.dp(12), a.dp(10)) }
                        val head = a.row()
                        head.addView(a.label(m.optString("author").ifBlank { "Someone" }, 13.5f, p.text, bold = true, lines = 1))
                        val whenText = listOf(m.optString("chapter"), m.optString("date")).filter { it.isNotBlank() }.joinToString("  ·  ")
                        head.addView(a.label(whenText, 12f, p.muted, lines = 1).apply { setPadding(a.dp(8), 0, 0, 0) })
                        t.addView(head)
                        t.addView(a.label(m.getJSONArray("paragraphs").strings().joinToString("\n\n"), 14f, p.text).apply { setLineSpacing(0f, 1.15f) }, lp(top = a.dp(4)))
                        return t
                    }
                }
            } else if (tab == 0) {
                list.adapter = object : BaseAdapter() {
                    override fun getCount() = chapters.size
                    override fun getItem(i: Int) = chapters[i]
                    override fun getItemId(i: Int) = i.toLong()
                    override fun getView(i: Int, c: View?, parent: ViewGroup?): View {
                        val r = a.row().apply { setPadding(a.dp(12), a.dp(12), a.dp(12), a.dp(12)) }
                        if (i == chapter) r.background = rounded(p.selected, a.dpf(8))
                        r.addView(a.label(chapters[i].getString("title").ifBlank { "Chapter ${i + 1}" }, 14.5f, p.text, bold = i == chapter, lines = 2),
                            LinearLayout.LayoutParams(0, -2, 1f))
                        r.addView(a.label("${thousands(chapters[i].getLong("words"))} words", 12f, p.muted))
                        r.setOnClickListener { closePanel(); jumpChapter(i, 0f) }
                        return r
                    }
                }
                list.setSelection((chapter - 2).coerceAtLeast(0))
            } else if (tab == 2) {
                val hs = highlights
                list.adapter = object : BaseAdapter() {
                    override fun getCount() = hs.size
                    override fun getItem(i: Int) = hs[i]
                    override fun getItemId(i: Int) = i.toLong()
                    override fun getView(i: Int, c: View?, parent: ViewGroup?): View {
                        val h = hs[i]
                        val r = a.row().apply { setPadding(a.dp(10), a.dp(10), a.dp(4), a.dp(10)); gravity = Gravity.TOP }
                        r.addView(View(a).apply { background = rounded(Pal.opaque(HIGHLIGHTS[h.optInt("color").coerceIn(0, 3)]), a.dpf(2)) },
                            LinearLayout.LayoutParams(a.dp(4), ViewGroup.LayoutParams.MATCH_PARENT).apply { rightMargin = a.dp(10) })
                        val t = a.column()
                        val n = h.getInt("chapter")
                        t.addView(a.label(chapters.getOrNull(n)?.getString("title")?.ifBlank { null } ?: "Chapter ${n + 1}", 12.5f, p.muted, bold = true, lines = 1))
                        t.addView(a.label(h.optString("text"), 13.5f, p.text, lines = 3), lp(top = a.dp(2)))
                        if (h.optString("note").isNotEmpty()) t.addView(a.label(h.getString("note"), 13f, alpha(p.text, 0.75f), lines = 2).apply { setTypeface(typeface, android.graphics.Typeface.ITALIC) }, lp(top = a.dp(4)))
                        r.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
                        r.addView(a.iconButton(R.drawable.ic_delete, p.muted, "Remove highlight") {
                            highlights = Core.arr("highlight.remove", json("id" to workId, "highlight" to h.getString("id"))).objects()
                            highlightsChanged()
                            fill()
                        })
                        r.setOnClickListener { closePanel(); jumpChapter(n, h.getJSONArray("start").getInt(0).toFloat()) }
                        return r
                    }
                }
                if (hs.isEmpty()) a.toast("No highlights yet. Press and hold on a word to start one.")
            } else {
                val bms = bookmarks.objects()
                list.adapter = object : BaseAdapter() {
                    override fun getCount() = bms.size
                    override fun getItem(i: Int) = bms[i]
                    override fun getItemId(i: Int) = i.toLong()
                    override fun getView(i: Int, c: View?, parent: ViewGroup?): View {
                        val b = bms[i]
                        val r = a.row().apply { setPadding(a.dp(12), a.dp(10), a.dp(4), a.dp(10)) }
                        val t = a.column()
                        t.addView(a.label("Chapter ${b.getInt("chapter")}", 12.5f, p.accentText, bold = true))
                        t.addView(a.label(b.getString("note").ifBlank { b.getString("excerpt") }, 13.5f, p.text, lines = 2))
                        r.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
                        r.addView(a.iconButton(R.drawable.ic_delete, p.muted, "Delete bookmark") {
                            bookmarks = Core.arr("bookmark.remove", json("id" to workId, "bookmark" to b.getString("id")))
                            fill()
                        })
                        r.setOnClickListener { closePanel(); jumpChapter(b.getInt("chapter") - 1, b.getInt("para").toFloat()) }
                        return r
                    }
                }
                if (bms.isEmpty()) a.toast("No bookmarks yet. Use the bookmark button to add one.")
            }
        }
        box.addView(tabsHolder, lp(bottom = a.dp(8)))
        box.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        if (ao3) {
            commentsFooter()
            box.addView(footer, lp())
        }
        fill()
        showPanel(box, Gravity.START, (width * 0.86f).toInt().coerceAtMost(a.dp(420)))
    }

    private fun openAppearance() {
        val p = Settings.pal
        val t = Settings.typo
        val maxH = (a.resources.displayMetrics.heightPixels * 0.68f).toInt().coerceAtLeast(a.dp(340))
        val sheet = a.column().apply { setPadding(a.dp(18), a.dp(10), a.dp(18), insetBottom + a.dp(12)) }
        sheet.addView(View(a).apply {
            background = rounded(p.border, a.dpf(2))
        }, lp(a.dp(36), a.dp(4), bottom = a.dp(10)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        sheet.addView(a.segmented(listOf("Theme", "Text", "Layout"), appearanceTab) {
            appearanceTab = it
            openAppearance()
        }, lp(bottom = a.dp(10)))

        val body = a.column().apply { setPadding(0, a.dp(2), 0, a.dp(10)) }
        val scroller = ScrollView(a).apply { isVerticalScrollBarEnabled = false; addView(body) }
        sheet.addView(scroller, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        fun changed(relayout: Boolean = true) {
            Settings.save()
            applyWindowOptions()
            if (relayout) page.relayout() else page.invalidate()
            positionChanged()
        }

        fun switchRow(title: String, key: String, defaultVal: Boolean = false, onToggle: (() -> Unit)? = null) {
            val row = a.row().apply {
                background = rounded(p.card, a.dpf(10), p.border, a.dp(1))
                setPadding(a.dp(14), a.dp(10), a.dp(12), a.dp(10))
            }
            row.addView(a.label(title, 14f, p.text, lines = 2), LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(8) })
            row.addView(Switch(a).apply {
                isChecked = t.optBoolean(key, defaultVal)
                thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(p.onAccent, p.muted))
                trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(p.accent, p.border))
                setOnCheckedChangeListener { _, v ->
                    t.put(key, v)
                    onToggle?.invoke() ?: changed()
                }
            })
            body.addView(row, lp(bottom = a.dp(8)))
        }

        when (appearanceTab) {
            0 -> {
                body.addView(a.label("Colour theme", 12.5f, p.muted, bold = true), lp(bottom = a.dp(8)))
                Settings.themes.chunked(2).forEach { pair ->
                    val pairRow = a.row()
                    pair.forEachIndexed { idx, th ->
                        val sel = th.id == p.id
                        val slot = if (th.dark) "dark_theme" else "light_theme"
                        val card = a.row().apply {
                            background = rounded(th.bg, a.dpf(10), if (sel) p.accent else th.border, a.dp(if (sel) 2 else 1))
                            setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10))
                            setOnClickListener {
                                Settings.config.put(if (Settings.config.optBoolean("follow_system")) slot else "theme", th.id)
                                Settings.save()
                                closePanel()
                                a.rebuild()
                            }
                        }
                        card.addView(View(a).apply {
                            background = android.graphics.drawable.GradientDrawable().apply {
                                shape = android.graphics.drawable.GradientDrawable.OVAL
                                setColor(th.accentMark)
                                setStroke(a.dp(1), th.text)
                            }
                        }, LinearLayout.LayoutParams(a.dp(16), a.dp(16)).apply { rightMargin = a.dp(8) })
                        card.addView(a.label(th.name, 13.5f, th.text, bold = sel, lines = 1), LinearLayout.LayoutParams(0, -2, 1f))
                        pairRow.addView(card, LinearLayout.LayoutParams(0, -2, 1f).apply {
                            if (idx == 0) rightMargin = a.dp(4) else leftMargin = a.dp(4)
                        })
                    }
                    if (pair.size == 1) pairRow.addView(View(a), LinearLayout.LayoutParams(0, 0, 1f).apply { leftMargin = a.dp(4) })
                    body.addView(pairRow, lp(bottom = a.dp(8)))
                }

                body.addView(a.label("Screen brightness", 12.5f, p.muted, bold = true), lp(top = a.dp(6), bottom = a.dp(6)))
                val curB = t.optDouble("reader_brightness", -1.0).toFloat()
                val bBox = a.row().apply {
                    background = rounded(p.card, a.dpf(10), p.border, a.dp(1))
                    setPadding(a.dp(12), a.dp(8), a.dp(10), a.dp(8))
                }
                bBox.addView(a.icon(R.drawable.ic_brightness, p.muted, 20), lp(a.dp(20), a.dp(20)).apply { rightMargin = a.dp(8) })
                bBox.addView(SeekBar(a).apply {
                    max = 100
                    progress = if (curB < 0f) 50 else (curB * 100).roundToInt().coerceIn(2, 100)
                    progressTintList = ColorStateList.valueOf(p.accentMark)
                    thumbTintList = ColorStateList.valueOf(p.accentMark)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                            if (!fromUser) return
                            t.put("reader_brightness", (v.coerceIn(2, 100) / 100.0))
                            applyWindowOptions()
                        }
                        override fun onStartTrackingTouch(s: SeekBar?) {}
                        override fun onStopTrackingTouch(s: SeekBar?) {
                            Settings.save()
                        }
                    })
                }, LinearLayout.LayoutParams(0, -2, 1f))
                bBox.addView(a.button("Auto", if (curB < 0f) Kind.Tonal else Kind.Ghost) {
                    t.put("reader_brightness", -1.0)
                    changed(relayout = false)
                    openAppearance()
                }, lp(-2).apply { leftMargin = a.dp(4) })
                body.addView(bBox, lp(bottom = a.dp(12)))

                body.addView(a.label("Page tint", 12.5f, p.muted, bold = true), lp(bottom = a.dp(6)))
                val tints = listOf(0xFFE680 to "Yellow", 0xFFB37A to "Peach", 0xF59AB4 to "Rose", 0x7FB2F0 to "Blue", 0x8ED39A to "Green", 0x9A9A9A to "Grey")
                val curTint = if (t.isNull("tint") || !t.has("tint")) null else t.optInt("tint")
                val swatches = a.row()
                swatches.addView(a.button("None", if (curTint == null) Kind.Tonal else Kind.Ghost) {
                    t.put("tint", JSONObject.NULL)
                    changed(relayout = false)
                    openAppearance()
                })
                for ((rgb, name) in tints) {
                    swatches.addView(View(a).apply {
                        background = rounded(Pal.opaque(rgb), a.dpf(16), if (curTint == rgb) p.text else p.border, a.dp(if (curTint == rgb) 3 else 1))
                        contentDescription = "$name tint"
                        setOnClickListener {
                            t.put("tint", rgb)
                            changed(relayout = false)
                            openAppearance()
                        }
                    }, LinearLayout.LayoutParams(a.dp(32), a.dp(32)).apply { leftMargin = a.dp(8) })
                }
                body.addView(a.pillScroller(swatches), lp(bottom = a.dp(8)))
                if (curTint != null) {
                    val strVal = a.label("${Math.round(t.optDouble("tint_strength", 0.18) * 100)}%", 12.5f, p.muted)
                    val sRow = a.row().apply { addView(a.label("Tint strength", 13.5f, p.text), LinearLayout.LayoutParams(0, -2, 1f)); addView(strVal) }
                    body.addView(sRow, lp(top = a.dp(4)))
                    body.addView(SeekBar(a).apply {
                        max = 45
                        progress = ((t.optDouble("tint_strength", 0.18) - 0.05) / 0.01).roundToInt().coerceIn(0, 45)
                        progressTintList = ColorStateList.valueOf(p.accentMark)
                        thumbTintList = ColorStateList.valueOf(p.accentMark)
                        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                            override fun onProgressChanged(s: SeekBar?, v: Int, u: Boolean) {
                                val x = 0.05 + v * 0.01
                                t.put("tint_strength", x)
                                strVal.text = "${Math.round(x * 100)}%"
                                page.invalidate()
                            }
                            override fun onStartTrackingTouch(s: SeekBar?) {}
                            override fun onStopTrackingTouch(s: SeekBar?) { Settings.save() }
                        })
                    })
                }
            }
            1 -> {
                body.addView(a.label("Text size", 12.5f, p.muted, bold = true), lp(bottom = a.dp(6)))
                val sizeRow = a.row()
                val sizeLabel = a.label("${t.optInt("font_size", 18)} pt", 15f, p.text, bold = true).apply { gravity = Gravity.CENTER }
                sizeRow.addView(a.button("A−") {
                    t.put("font_size", (t.optDouble("font_size", 18.0) - 1).coerceAtLeast(12.0))
                    sizeLabel.text = "${t.optInt("font_size")} pt"
                    changed()
                })
                sizeRow.addView(sizeLabel, LinearLayout.LayoutParams(0, -2, 1f))
                sizeRow.addView(a.button("A+") {
                    t.put("font_size", (t.optDouble("font_size", 18.0) + 1).coerceAtMost(36.0))
                    sizeLabel.text = "${t.optInt("font_size")} pt"
                    changed()
                })
                body.addView(sizeRow, lp(bottom = a.dp(14)))

                body.addView(a.label("Reading font", 12.5f, p.muted, bold = true), lp(bottom = a.dp(6)))
                val curFont = FontManager.currentFontOption(a, t)
                val fontCard = a.row().apply {
                    background = rounded(p.card, a.dpf(10), p.border, a.dp(1))
                    setPadding(a.dp(14), a.dp(10), a.dp(10), a.dp(10))
                }
                val fontTextCol = a.column().apply {
                    addView(TextView(a).apply {
                        text = curFont.label
                        textSize = 15.5f
                        setTextColor(p.text)
                        typeface = FontManager.resolveTypeface(a, curFont, t.optInt("font_weight", 400))
                    })
                    addView(a.label(curFont.badge, 12f, p.muted))
                }
                fontCard.addView(fontTextCol, LinearLayout.LayoutParams(0, -2, 1f))
                fontCard.addView(a.button("Change…", Kind.Tonal) {
                    FontManager.showFontPickerDialog(a) {
                        page.relayout()
                        positionChanged()
                        openAppearance()
                    }
                })
                fontCard.addView(a.iconButton(R.drawable.ic_add, p.text, "Import font file") {
                    FontManager.importFontWithPicker(a) { opt ->
                        if (opt != null) {
                            FontManager.selectFont(t, opt)
                            page.relayout()
                            positionChanged()
                            openAppearance()
                        }
                    }
                }, lp(-2).apply { leftMargin = a.dp(4) })
                body.addView(fontCard, lp(bottom = a.dp(12)))

                if (Build.VERSION.SDK_INT >= 28) {
                    val weights = listOf(300 to "Light", 400 to "Regular", 500 to "Medium", 700 to "Bold")
                    val curW = t.optInt("font_weight", 400)
                    val wIdx = weights.indexOfFirst { it.first == curW }.let { if (it < 0) 1 else it }
                    body.addView(a.label("Font weight", 12.5f, p.muted, bold = true), lp(bottom = a.dp(6)))
                    body.addView(a.segmented(weights.map { it.second }, wIdx) { i ->
                        t.put("font_weight", weights[i].first)
                        changed()
                        openAppearance()
                    }, lp(bottom = a.dp(12)))
                }

                val lhRead = a.label("%.2f×".format(t.optDouble("line_spacing_multiplier", 1.6)), 12.5f, p.muted)
                body.addView(a.row().apply { addView(a.label("Line height", 12.5f, p.muted, bold = true), LinearLayout.LayoutParams(0, -2, 1f)); addView(lhRead) })
                body.addView(SeekBar(a).apply {
                    max = 28
                    progress = ((t.optDouble("line_spacing_multiplier", 1.6) - 1.2) / 0.05).roundToInt().coerceIn(0, 28)
                    progressTintList = ColorStateList.valueOf(p.accentMark)
                    thumbTintList = ColorStateList.valueOf(p.accentMark)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(s: SeekBar?, v: Int, u: Boolean) {
                            val valL = 1.2 + v * 0.05
                            t.put("line_spacing_multiplier", valL)
                            lhRead.text = "%.2f×".format(valL)
                        }
                        override fun onStartTrackingTouch(s: SeekBar?) {}
                        override fun onStopTrackingTouch(s: SeekBar?) { changed() }
                    })
                }, lp(top = a.dp(4), bottom = a.dp(10)))

                val psRead = a.label("${t.optInt("paragraph_spacing", 14)} dp", 12.5f, p.muted)
                body.addView(a.row().apply { addView(a.label("Paragraph spacing", 12.5f, p.muted, bold = true), LinearLayout.LayoutParams(0, -2, 1f)); addView(psRead) })
                body.addView(SeekBar(a).apply {
                    max = 28
                    progress = (t.optInt("paragraph_spacing", 14) - 4).coerceIn(0, 28)
                    progressTintList = ColorStateList.valueOf(p.accentMark)
                    thumbTintList = ColorStateList.valueOf(p.accentMark)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(s: SeekBar?, v: Int, u: Boolean) {
                            val pv = 4 + v
                            t.put("paragraph_spacing", pv)
                            psRead.text = "$pv dp"
                        }
                        override fun onStartTrackingTouch(s: SeekBar?) {}
                        override fun onStopTrackingTouch(s: SeekBar?) { changed() }
                    })
                }, lp(top = a.dp(4), bottom = a.dp(12)))

                body.addView(a.label("Alignment", 12.5f, p.muted, bold = true), lp(bottom = a.dp(6)))
                body.addView(a.segmented(listOf("Left", "Justified"), if (t.optString("text_alignment") == "Justified") 1 else 0) { i ->
                    t.put("text_alignment", if (i == 1) "Justified" else "Left")
                    changed()
                    openAppearance()
                }, lp(bottom = a.dp(10)))
                switchRow("Indent first line of paragraphs", "indent_paragraphs", false)
            }
            else -> {
                body.addView(a.label("Reading mode", 12.5f, p.muted, bold = true), lp(bottom = a.dp(6)))
                body.addView(a.segmented(listOf("Pages", "Scroll"), if (page.paged) 0 else 1) { i ->
                    t.put("reading_mode", if (i == 0) "Paged" else "Scroll")
                    Settings.save()
                    closePanel()
                    rebuild()
                }, lp(bottom = a.dp(12)))

                val smRead = a.label("${t.optInt("side_margin", 22)} dp", 12.5f, p.muted)
                body.addView(a.row().apply { addView(a.label("Side margins", 12.5f, p.muted, bold = true), LinearLayout.LayoutParams(0, -2, 1f)); addView(smRead) })
                body.addView(SeekBar(a).apply {
                    max = 56
                    progress = (t.optInt("side_margin", 22) - 8).coerceIn(0, 56)
                    progressTintList = ColorStateList.valueOf(p.accentMark)
                    thumbTintList = ColorStateList.valueOf(p.accentMark)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(s: SeekBar?, v: Int, u: Boolean) {
                            val mv = 8 + v
                            t.put("side_margin", mv)
                            smRead.text = "$mv dp"
                        }
                        override fun onStartTrackingTouch(s: SeekBar?) {}
                        override fun onStopTrackingTouch(s: SeekBar?) { changed() }
                    })
                }, lp(top = a.dp(4), bottom = a.dp(10)))

                val vmRead = a.label("${t.optInt("vertical_margin", 16)} dp", 12.5f, p.muted)
                body.addView(a.row().apply { addView(a.label("Top & bottom padding", 12.5f, p.muted, bold = true), LinearLayout.LayoutParams(0, -2, 1f)); addView(vmRead) })
                body.addView(SeekBar(a).apply {
                    max = 36
                    progress = t.optInt("vertical_margin", 16).coerceIn(0, 36)
                    progressTintList = ColorStateList.valueOf(p.accentMark)
                    thumbTintList = ColorStateList.valueOf(p.accentMark)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(s: SeekBar?, v: Int, u: Boolean) {
                            t.put("vertical_margin", v)
                            vmRead.text = "$v dp"
                        }
                        override fun onStartTrackingTouch(s: SeekBar?) {}
                        override fun onStopTrackingTouch(s: SeekBar?) { changed() }
                    })
                }, lp(top = a.dp(4), bottom = a.dp(12)))

                val pnModes = listOf("book" to "Book", "chapter" to "Chapter", "both" to "Both")
                val curPn = pnModes.indexOfFirst { it.first == t.optString("page_number_mode", "book") }.coerceAtLeast(0)
                body.addView(a.label("Page numbers", 12.5f, p.muted, bold = true), lp(bottom = a.dp(6)))
                body.addView(a.segmented(pnModes.map { it.second }, curPn) { i ->
                    t.put("page_number_mode", pnModes[i].first)
                    changed()
                    openAppearance()
                }, lp(bottom = a.dp(10)))

                switchRow("Show reading speed (WPM)", "show_reading_speed", false)
                switchRow("Running title header", "show_running_header", true)
                switchRow("Quiet page footer", "show_page_footer", true)
                switchRow("Footer percentage (%)", "show_footer_percent", true)
                switchRow("Footer time remaining", "show_footer_time_left", true)
                switchRow("Footer clock (HH:mm)", "show_footer_clock", false)
                switchRow("Thin bottom progress hairline", "show_footer_progress_line", true) { changed(relayout = false) }

                val zones = listOf("standard" to "Standard", "right_hand" to "Right", "left_hand" to "Left", "swipe_only" to "Swipe")
                val curZ = zones.indexOfFirst { it.first == t.optString("tap_zones", "standard") }.coerceAtLeast(0)
                body.addView(a.label("Tap zones", 12.5f, p.muted, bold = true), lp(top = a.dp(4), bottom = a.dp(6)))
                body.addView(a.segmented(zones.map { it.second }, curZ) { i ->
                    t.put("tap_zones", zones[i].first)
                    Settings.save()
                    openAppearance()
                }, lp(bottom = a.dp(10)))

                switchRow("Reading ruler", "reading_ruler", false) { changed(relayout = false) }
                switchRow("Focus mode (hide headers & footer)", "focus_mode", false)
                switchRow("Keep screen awake while reading", "keep_screen_on", false) { changed(relayout = false) }
                switchRow("Volume keys turn pages", "volume_key_turn", false) { Settings.save() }
            }
        }
        showPanel(sheet, Gravity.BOTTOM, height = maxH)
    }

    private fun openSearch() {
        val p = Settings.pal
        val box = a.column().apply { setPadding(a.dp(14), insetTop + a.dp(10), a.dp(14), a.dp(10)) }
        val input = a.input("Find in this work")
        input.setText(query)
        input.imeOptions = EditorInfo.IME_ACTION_SEARCH
        box.addView(input)
        val row = a.row()
        val all = Switch(a).apply { isChecked = searchAll; text = "All chapters"; setTextColor(p.text) }
        row.addView(all)
        val count = a.label("", 13f, p.muted).apply { gravity = Gravity.END }
        row.addView(count, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(6) })
        fun show() {
            count.text = when {
                hits.isEmpty() && query.trim().length >= 2 -> "No matches"
                hits.isEmpty() -> ""
                else -> "${hits.indexOf(currentHit) + 1} of ${hits.size}${if (hits.size >= 2000) "+" else ""}"
            }
            count.setTextColor(if (hits.isEmpty() && query.length >= 2) p.dangerText else p.muted)
        }
        fun goto(h: Hit) {
            currentHit = h
            val text = Core.obj("work.chapter", json("index" to h.chapter)).getJSONArray("blocks").objects().firstOrNull { it.getInt("para") == h.para }?.getString("text") ?: ""
            val frac = if (text.isEmpty()) 0f else (h.start.toFloat() / text.length * 0.9f).coerceAtMost(0.9f)
            if (h.chapter != chapter) loadChapter(h.chapter, h.para + frac) else { page.relayout(); page.goTo(h.para + frac) }
            positionChanged()
            show()
        }
        fun run() {
            query = input.text.toString()
            searchAll = all.isChecked
            val res = runCatching { Core.arr("search", json("query" to query, "all" to searchAll, "chapter" to chapter)) }.getOrNull() ?: JSONArray()
            hits = (0 until res.length()).map { val m = res.getJSONArray(it); Hit(m.getInt(0), m.getInt(1), m.getInt(2), m.getInt(3)) }
            currentHit = null
            val anchor = page.anchor()
            val first = hits.firstOrNull { it.chapter != chapter || it.para >= anchor.toInt() } ?: hits.firstOrNull()
            if (first != null) goto(first) else { page.relayout(); show() }
        }
        row.addView(a.iconButton(R.drawable.ic_up, p.text, "Previous match") { if (hits.isNotEmpty()) goto(hits[(hits.indexOf(currentHit) - 1 + hits.size) % hits.size]) })
        row.addView(a.iconButton(R.drawable.ic_down, p.text, "Next match") { if (hits.isNotEmpty()) goto(hits[(hits.indexOf(currentHit) + 1) % hits.size]) })
        row.addView(a.iconButton(R.drawable.ic_close, p.text, "Close search") {
            hits = emptyList(); currentHit = null; query = ""
            closePanel()
            page.relayout()
        })
        box.addView(row, lp(top = a.dp(6)))
        input.setOnEditorActionListener { _, _, _ -> run(); true }
        all.setOnCheckedChangeListener { _, _ -> run() }
        show()
        showPanel(box, Gravity.TOP, height = ViewGroup.LayoutParams.WRAP_CONTENT)
        // The search panel keeps the page visible: no dimming behind it.
        (panel as? FrameLayout)?.setBackgroundColor(0)
        input.requestFocus()
        (a.getSystemService(InputMethodManager::class.java))?.showSoftInput(input, 0)
    }

    private fun currentBookmark(): JSONObject? {
        val para = page.anchor().toInt()
        return bookmarks.objects().firstOrNull {
            it.getInt("chapter") == chapter + 1 && kotlin.math.abs(it.getInt("para") - para) <= 1
        }
    }

    private fun updateBookmarkButton() {
        val btn = bookmarkBtn ?: return
        val p = Settings.pal
        val saved = currentBookmark() != null
        val iv = btn.getChildAt(0) as? ImageView ?: return
        iv.setImageResource(if (saved) R.drawable.ic_bookmark_fill else R.drawable.ic_bookmark)
        iv.imageTintList = ColorStateList.valueOf(if (saved) p.accentMark else p.text)
    }

    private fun toggleBookmarkAtCursor() {
        val existing = currentBookmark()
        if (existing != null) {
            val preview = existing.optString("note").ifBlank { existing.optString("excerpt") }.ifBlank { "Chapter ${chapter + 1}" }
            a.dialog("Bookmark here", preview, ok = "Remove", okKind = Kind.Danger) {
                bookmarks = Core.arr("bookmark.remove", json("id" to workId, "bookmark" to existing.getString("id")))
                updateBookmarkButton()
                a.toast("Bookmark removed")
                true
            }
        } else {
            addBookmark()
        }
    }

    private fun addBookmark() {
        val input = a.input("Add a note (optional)")
        a.dialog("Bookmark this page", body = input, ok = "Add") {
            bookmarks = Core.arr("bookmark.add", json("id" to workId, "chapter" to chapter + 1, "para" to page.anchor().toInt(), "note" to input.text.toString()))
            updateBookmarkButton()
            a.toast("Bookmark added")
            true
        }
    }

    private fun kudos(onDone: (() -> Unit)? = null) {
        a.toast("Sending kudos…")
        Core.background("kudos", json("id" to workId)) { r ->
            r.onSuccess {
                kudosed = true
                a.toast(it.toString())
                onDone?.invoke()
            }.onFailure { a.toast("Couldn't leave kudos: ${it.message}") }
        }
    }
}
