package org.ao3reader

import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

// Search AO3 (or open a pasted work link) and follow authors, tags and collections. AO3 was
// down for maintenance while these screens were built, so they have only been tried against
// sample pages.

/** A pasted AO3 work link: the work's details, shown before anything is downloaded. */
class LinkState(val id: String) {
    var meta: JSONObject? = null
    var inLibrary = false
    /** What the card is waiting for, as a message. */
    var busy: String? = null
    var error: String? = null
    /** Downloaded to the library from this card. */
    var saved = false
}

/** The work id when the search box holds a link to an AO3 work (a bare number is searched for). */
private fun workLink(text: String): String? =
    if ("works/" in text) Regex("works/(\\d+)").find(text)?.groupValues?.get(1) else null

class SearchState {
    /** The core's SearchQuery as JSON. */
    var query = JSONObject()
    var link: LinkState? = null
    var filtersOpen = false
    var statsOpen = false
    var formScroll = 0
    var animateForm = false
    val results = mutableListOf<JSONObject>()
    var total: Long? = null
    var page = 0
    var hasNext = false
    var busy = false
    var error: String? = null
    var scroll = 0
    var showMuted = false
}

class FollowingState {
    /** "story", "author", "tag", "saved", "shelf" or "collection": which tab is showing. */
    var kind = "story"
    /** Feed id shown on its own, or null for every feed of the tab. */
    var selected: String? = null
    var checking = false
    var error: String? = null
    val more = mutableListOf<JSONObject>()
    var morePage = 1
    var moreNext = true
    var moreBusy = false
    var scroll = 0
    /** A story being followed (it downloads first), and why that failed. */
    var storyBusy = false
    var storyError: String? = null

    /** Sort & filter options for AO3 Following feeds. */
    var feedFilter = JSONObject().apply { put("sort", "updated") }
    val filteredWorks = mutableListOf<JSONObject>()
    var filteredPage = 0
    var filteredNext = false
    var filteredBusy = false
    var filteredError: String? = null
    var filteredTotal: Long? = null
    var filteredKey = ""
    var showMuted = false
    var kindPicked = false
    val visitedKinds = mutableSetOf<String>()
}

private val SORTS = listOf(
    "best_match" to "Best match", "updated" to "Date updated", "posted" to "Date posted", "kudos" to "Kudos",
    "hits" to "Hits", "bookmarks" to "Bookmarks", "comments" to "Comments", "words" to "Word count",
    "title" to "Title", "author" to "Author",
)
private val RATINGS = listOf(null to "Any", "General" to "G", "Teen" to "T", "Mature" to "M", "Explicit" to "E", "NotRated" to "NR")
private val CATEGORIES = listOf("F/F", "F/M", "Gen", "M/M", "Multi", "Other")
private val WARNINGS = listOf(
    "Creator Chose Not To Use Archive Warnings" to "Author chose not to warn",
    "No Archive Warnings Apply" to "No warnings",
    "Graphic Depictions Of Violence" to "Violence",
    "Major Character Death" to "Character death",
    "Rape/Non-Con" to "Non-con",
    "Underage Sex" to "Underage",
)
private val WORD_PRESETS = listOf(
    Triple("< 5k", null, 5000L),
    Triple("5k–20k", 5000L, 20000L),
    Triple("20k–50k", 20000L, 50000L),
    Triple("50k+", 50000L, null),
    Triple("100k+", 100000L, null),
)
private val DATE_PRESETS = listOf(
    "" to "Any",
    "< 1 week ago" to "1 week",
    "< 1 month ago" to "1 month",
    "< 6 months ago" to "6 months",
    "< 1 year ago" to "1 year",
)
private val KUDOS_PRESETS = listOf(100L to "100+", 500L to "500+", 1000L to "1k+", 5000L to "5k+")
private val LANGUAGES = listOf(
    "" to "Any language",
    "en" to "English",
    "zh" to "中文 (Chinese)",
    "es" to "Español (Spanish)",
    "ru" to "Русский (Russian)",
    "fr" to "Français (French)",
    "de" to "Deutsch (German)",
    "ptBR" to "Português brasileiro",
    "ptPT" to "Português europeu",
    "ja" to "日本語 (Japanese)",
    "ko" to "한국어 (Korean)",
    "it" to "Italiano (Italian)",
    "pl" to "Polski (Polish)",
    "id" to "Bahasa Indonesia",
    "tr" to "Türkçe (Turkish)",
    "vi" to "Tiếng Việt (Vietnamese)",
    "uk" to "Українська (Ukrainian)",
    "nl" to "Nederlands (Dutch)",
    "ar" to "العربية (Arabic)",
    "th" to "ไทย (Thai)",
    "cs" to "Čeština (Czech)",
    "sv" to "Svenska (Swedish)",
    "fi" to "Suomi (Finnish)",
)

private data class ActiveFilter(val label: String, val clear: () -> Unit)

private fun activeFilters(q: JSONObject): List<ActiveFilter> {
    val out = mutableListOf<ActiveFilter>()
    fun addText(key: String, prefix: String) {
        val v = q.optString(key).trim()
        if (v.isNotEmpty()) out += ActiveFilter("$prefix: $v") { q.put(key, "") }
    }
    addText("fandoms", "Fandom")
    addText("relationships", "Ship")
    addText("characters", "Char")
    addText("tags", "Tag")
    addText("excluded_tags", "Exclude")
    addText("title", "Title")
    addText("creators", "Author")

    if (!q.isNull("rating") && q.has("rating")) {
        val r = q.optString("rating")
        val short = RATINGS.firstOrNull { it.first == r }?.second ?: r
        if (r.isNotBlank()) out += ActiveFilter("Rating: $short") { q.put("rating", JSONObject.NULL) }
    }
    for (r in q.optJSONArray("excluded_ratings")?.strings().orEmpty()) {
        val short = RATINGS.firstOrNull { it.first == r }?.second ?: r
        out += ActiveFilter("−Rating: $short") {
            val rest = q.optJSONArray("excluded_ratings")?.strings()?.filter { it != r }.orEmpty()
            q.put("excluded_ratings", JSONArray(rest))
        }
    }
    for (w in q.optJSONArray("warnings")?.strings().orEmpty()) {
        val short = WARNINGS.firstOrNull { it.first == w }?.second ?: w
        out += ActiveFilter("+$short") {
            val rest = q.optJSONArray("warnings")?.strings()?.filter { it != w }.orEmpty()
            q.put("warnings", JSONArray(rest))
        }
    }
    for (w in q.optJSONArray("excluded_warnings")?.strings().orEmpty()) {
        val short = WARNINGS.firstOrNull { it.first == w }?.second ?: w
        out += ActiveFilter("−$short") {
            val rest = q.optJSONArray("excluded_warnings")?.strings()?.filter { it != w }.orEmpty()
            q.put("excluded_warnings", JSONArray(rest))
        }
    }
    for (c in q.optJSONArray("categories")?.strings().orEmpty()) {
        out += ActiveFilter("+$c") {
            val rest = q.optJSONArray("categories")?.strings()?.filter { it != c }.orEmpty()
            q.put("categories", JSONArray(rest))
        }
    }
    for (c in q.optJSONArray("excluded_categories")?.strings().orEmpty()) {
        out += ActiveFilter("−$c") {
            val rest = q.optJSONArray("excluded_categories")?.strings()?.filter { it != c }.orEmpty()
            q.put("excluded_categories", JSONArray(rest))
        }
    }
    when (q.optString("complete", "any")) {
        "only" -> out += ActiveFilter("Complete") { q.put("complete", "any") }
        "exclude" -> out += ActiveFilter("In progress") { q.put("complete", "any") }
    }
    when (q.optString("crossovers", "any")) {
        "only" -> out += ActiveFilter("Crossovers only") { q.put("crossovers", "any") }
        "exclude" -> out += ActiveFilter("No crossovers") { q.put("crossovers", "any") }
    }
    if (q.optBoolean("single_chapter")) {
        out += ActiveFilter("One-shots") { q.put("single_chapter", false) }
    }
    fun addRange(label: String, minKey: String, maxKey: String) {
        val minV = if (q.has(minKey) && !q.isNull(minKey)) q.optLong(minKey) else null
        val maxV = if (q.has(maxKey) && !q.isNull(maxKey)) q.optLong(maxKey) else null
        if (minV != null || maxV != null) {
            val txt = when {
                minV != null && maxV != null -> "$label: ${thousands(minV)}–${thousands(maxV)}"
                minV != null -> "$label ≥ ${thousands(minV)}"
                else -> "$label ≤ ${thousands(maxV!!)}"
            }
            out += ActiveFilter(txt) {
                q.put(minKey, JSONObject.NULL)
                q.put(maxKey, JSONObject.NULL)
            }
        }
    }
    addRange("Words", "words_min", "words_max")
    val rev = q.optString("revised_at").trim()
    if (rev.isNotEmpty()) out += ActiveFilter("Updated $rev") { q.put("revised_at", "") }
    val df = q.optString("date_from").trim()
    val dt = q.optString("date_to").trim()
    if (df.isNotEmpty() || dt.isNotEmpty()) {
        val lbl = when {
            df.isNotEmpty() && dt.isNotEmpty() -> "$df..$dt"
            df.isNotEmpty() -> "Since $df"
            else -> "Until $dt"
        }
        out += ActiveFilter(lbl) { q.put("date_from", ""); q.put("date_to", "") }
    }
    val lang = q.optString("language").trim()
    if (lang.isNotEmpty()) {
        val name = LANGUAGES.firstOrNull { it.first == lang }?.second ?: lang
        out += ActiveFilter(name) { q.put("language", "") }
    }
    addRange("Kudos", "kudos_min", "kudos_max")
    addRange("Hits", "hits_min", "hits_max")
    addRange("Bookmarks", "bookmarks_min", "bookmarks_max")
    addRange("Comments", "comments_min", "comments_max")
    return out
}

private fun filterCount(q: JSONObject): Int = activeFilters(q).size

private fun clearAllFilters(q: JSONObject) {
    val keep = listOf("query", "sort", "ascending").associateWith { q.opt(it) }
    q.keys().asSequence().toList().forEach { q.remove(it) }
    keep.forEach { (k, v) -> if (v != null) q.put(k, v) }
}

private fun chip(a: MainActivity, text: String, selected: Boolean, onClick: (View) -> Unit): View {
    val p = Settings.pal
    return a.label(text, 13.5f, p.text, bold = selected, lines = 1).apply {
        background = if (selected) rounded(p.selected, a.dpf(16)) else rounded(0, a.dpf(16), p.border, a.dp(1))
        setPadding(a.dp(14), a.dp(7), a.dp(14), a.dp(7))
        setOnClickListener { onClick(it) }
    }
}

private fun chipLp(a: MainActivity) = lp(LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = a.dp(8) }

private fun hideKeyboard(a: MainActivity, v: View) {
    v.clearFocus()
    a.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken, 0)
}

private fun errorCard(a: MainActivity, title: String, msg: String): View = a.notice(title, msg)

private fun listView(a: MainActivity) = ListView(a).apply {
    divider = null
    dividerHeight = a.dp(10)
    setPadding(a.dp(16), a.dp(6), a.dp(16), a.dp(16))
    clipToPadding = false
    selector = rounded(0, 0f)
}

private fun adapter(items: () -> List<JSONObject>, view: (JSONObject) -> View) = object : BaseAdapter() {
    override fun getCount() = items().size
    override fun getItem(i: Int) = items()[i]
    override fun getItemId(i: Int) = i.toLong()
    override fun getView(i: Int, convert: View?, parent: ViewGroup?): View = view(items()[i])
}

// ---- Search -------------------------------------------------------------------------------

/** AO3's search. `embedded` in Browse, under its title and sources (which show the count). */
fun searchScreen(a: MainActivity, embedded: Boolean = false): View {
    val p = Settings.pal
    val st = a.search
    val q = st.query
    val box = a.column()
    if (!embedded) box.addView(a.header("Search AO3", st.total?.takeIf { st.link == null }?.let { "${thousands(it)} works" }))

    val row = a.row().apply { setPadding(a.dp(16), 0, a.dp(8), 0) }
    val input = a.input("Search AO3, or paste a link to a work")
    input.setText(q.optString("query"))
    input.imeOptions = EditorInfo.IME_ACTION_SEARCH
    row.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
    box.addView(row)

    // Under the search box: the results, or the work behind a pasted link. Swapped in place, so
    // typing isn't interrupted by a redraw of the whole screen.
    val body = FrameLayout(a)
    lateinit var showBody: () -> Unit

    fun lookUp(id: String) {
        val link = LinkState(id)
        st.link = link
        val local = Core.arr("library").objects().firstOrNull { it.getJSONObject("meta").getString("id") == id }
        if (local != null) {
            link.meta = local.getJSONObject("meta")
            link.inLibrary = true
        } else {
            link.busy = "Looking up the work on AO3…"
            Core.background("ao3.work", json("input" to id)) { r ->
                if (st.link !== link) return@background
                link.busy = null
                r.onSuccess {
                    val o = it as JSONObject
                    link.meta = o.getJSONObject("meta")
                    link.inLibrary = o.getBoolean("in_library")
                    link.error = null
                }.onFailure { link.error = it.message }
                if (a.currentTab == MainActivity.SEARCH) a.rebuild()
            }
        }
        st.filtersOpen = false
        hideKeyboard(a, input)
        showBody()
    }

    // Keep what is typed, even before searching, across redraws (sorting, filters). A pasted
    // work link is looked up once typing pauses, so one typed by hand isn't looked up digit by digit.
    var pending: Runnable? = null
    input.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {}
        override fun onTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {}
        override fun afterTextChanged(s: Editable?) {
            val text = s?.toString() ?: ""
            q.put("query", text)
            pending?.let { input.removeCallbacks(it) }
            val id = workLink(text)
            if (id == null) {
                if (st.link != null) { st.link = null; showBody() }
            } else if (id != st.link?.id) {
                pending = Runnable { lookUp(id) }.also { input.postDelayed(it, 400) }
            }
        }
    })

    fun run(page: Int) {
        if (st.busy) return
        val text = input.text.toString().trim()
        workLink(text)?.let { id ->
            // Enter on a link looks it up (again, if that failed).
            val l = st.link
            if (l == null || l.id != id || (l.busy == null && l.meta == null)) lookUp(id)
            return
        }
        q.put("query", text)
        if (q.optString("query").isBlank() && filterCount(q) == 0) return a.toast("Type something to search for, or set a filter.")
        hideKeyboard(a, input)
        st.busy = true
        st.error = null
        st.filtersOpen = false
        if (page == 1) st.scroll = 0
        a.rebuild()
        Core.background("ao3.search", json("query" to q, "page" to page)) { r ->
            st.busy = false
            r.onSuccess {
                val o = it as JSONObject
                if (page == 1) st.results.clear()
                st.results += o.getJSONArray("works").objects()
                st.total = if (o.isNull("total")) null else o.getLong("total")
                st.page = page
                st.hasNext = o.getBoolean("has_next")
            }.onFailure { st.error = it.message }
            if (a.currentTab == MainActivity.SEARCH) a.rebuild()
        }
    }
    row.addView(a.iconButton(R.drawable.ic_search, p.text, "Search") { run(1) })
    row.addView(a.iconButton(R.drawable.ic_bookmark, p.text, "Save search preset") {
        q.put("query", input.text.toString())
        saveSearchPresetDialog(a, q) { a.rebuild() }
    })
    input.setOnEditorActionListener { _, _, _ -> run(1); true }

    // Filters, sort and direction: three equally wide buttons.
    val tools = a.row().apply { setPadding(a.dp(16), a.dp(10), a.dp(16), a.dp(6)) }
    fun toolLp(first: Boolean) = LinearLayout.LayoutParams(0, -2, 1f).apply { if (!first) leftMargin = a.dp(8) }
    val n = filterCount(q)
    tools.addView(a.toolButton(if (n > 0) "Filters · $n" else "Filters", R.drawable.ic_filter, st.filtersOpen || n > 0) {
        q.put("query", input.text.toString())
        st.filtersOpen = !st.filtersOpen
        st.animateForm = st.filtersOpen
        st.formScroll = 0
        a.rebuild()
    }, toolLp(true))
    val sortKey = q.optString("sort", "best_match")
    tools.addView(a.toolButton(SORTS.firstOrNull { it.first == sortKey }?.second ?: "Best match", R.drawable.ic_sort, false) { v ->
        val m = a.popupMenu(v)
        SORTS.forEachIndexed { i, (k, label) -> m.menu.add(0, i, i, label).apply { isCheckable = true; isChecked = k == sortKey } }
        m.setOnMenuItemClickListener {
            q.put("sort", SORTS[it.itemId].first)
            if (st.results.isNotEmpty()) run(1) else a.rebuild()
            true
        }
        m.show()
    }, toolLp(false))
    val asc = q.optBoolean("ascending")
    tools.addView(a.toolButton(if (asc) "Ascending" else "Descending", if (asc) R.drawable.ic_arrow_up else R.drawable.ic_arrow_down, false) {
        q.put("ascending", !asc)
        if (st.results.isNotEmpty()) run(1) else a.rebuild()
    }, toolLp(false))
    box.addView(tools, lp())

    val active = activeFilters(q)
    if (active.isNotEmpty() && !st.filtersOpen && st.link == null) {
        val activeRow = a.row().apply { setPadding(a.dp(16), a.dp(2), a.dp(16), a.dp(6)) }
        active.forEach { f ->
            activeRow.addView(a.label("${f.label}  ×", 12.5f, p.text, lines = 1).apply {
                background = rounded(p.selected, a.dpf(14), p.border, a.dp(1))
                setPadding(a.dp(10), a.dp(5), a.dp(10), a.dp(5))
                setOnClickListener {
                    f.clear()
                    if (st.results.isNotEmpty() || q.optString("query").isNotBlank() || filterCount(q) > 0) run(1) else a.rebuild()
                }
            }, chipLp(a))
        }
        activeRow.addView(a.label("Clear all", 12.5f, p.accentText, bold = true, lines = 1).apply {
            setPadding(a.dp(8), a.dp(5), a.dp(8), a.dp(5))
            setOnClickListener {
                clearAllFilters(q)
                if (q.optString("query").isNotBlank()) run(1) else {
                    st.results.clear()
                    st.total = null
                    a.rebuild()
                }
            }
        })
        box.addView(a.pillScroller(activeRow), lp())
    }

    if (st.filtersOpen) {
        val form = filtersForm(a, q, st) { run(1) }
        box.addView(form, LinearLayout.LayoutParams(-1, 0, 1f))
        if (st.animateForm) Anim.enter(form, dy = -a.dpf(12), ms = 170)
        st.animateForm = false
        return box
    }

    fun results(): View {
        val list = listView(a)
        val status = a.column()
        val mutes = runCatching { Core.obj("mutes.get") }.getOrDefault(JSONObject())
        val hiddenCount = st.results.count { muteReason(it, mutes) != null }
        val visibleResults = if (st.showMuted) st.results else st.results.filter { muteReason(it, mutes) == null }

        when {
            st.busy && st.results.isEmpty() -> status.addView(spinnerRow(a, "Searching AO3…"))
            st.error != null -> status.addView(errorCard(a, "Search didn't work", st.error!!), lp(bottom = a.dp(6)))
            st.results.isEmpty() && st.total == 0L -> status.addView(a.label("No works found. Try fewer filters or other words.", 14.5f, p.muted).apply { setPadding(a.dp(4), a.dp(20), a.dp(4), 0) })
            st.results.isEmpty() -> {
                val saved = runCatching { Core.arr("saved_searches.list").objects() }.getOrDefault(emptyList())
                if (saved.isNotEmpty()) {
                    val sCard = a.card()
                    val sh = a.row()
                    sh.addView(a.label("Saved searches", 14.5f, p.text, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
                    sh.addView(a.button("Manage", Kind.Ghost) {
                        a.following.kind = "saved"
                        a.following.selected = null
                        a.show(MainActivity.FOLLOWING)
                    })
                    sCard.addView(sh)
                    val sRow = a.row()
                    saved.take(10).forEach { ss ->
                        sRow.addView(chip(a, ss.getString("name"), false) {
                            runSavedSearch(a, ss)
                        }, chipLp(a))
                    }
                    sCard.addView(a.pillScroller(sRow), lp(top = a.dp(8)))
                    status.addView(sCard, lp(bottom = a.dp(10)))
                }
                status.addView(searchTips(a))
            }
        }
        if (hiddenCount > 0) {
            status.addView(muteSummaryBar(a, hiddenCount, st.showMuted) {
                st.showMuted = !st.showMuted
                a.rebuild()
            }, lp(bottom = a.dp(8)))
        }
        list.addHeaderView(status, null, false)
        if (st.hasNext || (st.busy && st.results.isNotEmpty())) {
            val more = FrameLayout(a).apply { setPadding(0, a.dp(4), 0, a.dp(8)) }
            if (st.busy) more.addView(spinnerRow(a, "Loading more…")) else more.addView(a.button("Load more") { st.scroll = list.firstVisiblePosition; run(st.page + 1) }, frame(-1, -2))
            list.addFooterView(more, null, false)
        }
        val followed = followedKeys()
        list.adapter = adapter({ visibleResults }) { w -> blurbCard(a, w, followed) }
        list.setSelection(st.scroll)
        list.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(v: android.widget.AbsListView?, s: Int) {}
            override fun onScroll(v: android.widget.AbsListView?, first: Int, visible: Int, total: Int) { st.scroll = first }
        })
        return list
    }

    showBody = {
        body.removeAllViews()
        val link = st.link
        body.addView(if (link != null) ScrollView(a).apply { addView(linkCard(a, link, { showBody() }, { lookUp(link.id) })) } else results(), frame())
    }
    showBody()
    box.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
    return box
}

/** The work behind a pasted link: its details, and buttons to read, save or get AO3's EPUB.
 *  `refresh` redraws the card; `retry` looks the link up again. */
private fun linkCard(a: MainActivity, link: LinkState, refresh: () -> Unit, retry: () -> Unit): View {
    val p = Settings.pal
    val col = a.column().apply { setPadding(a.dp(16), a.dp(6), a.dp(16), a.dp(24)) }
    val id = link.id
    val m = link.meta
    if (m == null) {
        val err = link.error
        if (err == null) {
            col.addView(spinnerRow(a, link.busy ?: "Looking up the work on AO3…"))
            return col
        }
        val box = a.notice("Couldn't open this link", err)
        val buttons = a.row().apply { setPadding(a.dp(28), 0, 0, 0) }
        buttons.addView(a.button("Try again", iconRes = R.drawable.ic_refresh) { retry() })
        val restricted = err.lowercase().let { "restricted" in it || "sign in" in it }
        if (restricted) buttons.addView(a.button("Sign in to AO3") { a.show(MainActivity.ACCOUNT) }, lp(-2).apply { leftMargin = a.dp(8) })
        box.addView(buttons, lp(top = a.dp(10)))
        col.addView(box)
        return col
    }

    val title = m.getString("title")
    val c = a.card().apply { setPadding(a.dp(18), a.dp(16), a.dp(18), a.dp(16)) }
    val (caption, capColor) = when {
        link.saved -> "Saved to your library" to p.success
        link.inLibrary -> "In your library" to p.success
        else -> "AO3 work" to p.muted
    }
    c.addView(a.label(caption, 12.5f, capColor, bold = true))
    c.addView(a.label(title + if (m.optBoolean("restricted")) "  🔒" else "", 20f, p.text, bold = true, lines = 3), lp(top = a.dp(4)))
    val authors = m.getJSONArray("authors").strings()
    if (authors.isNotEmpty()) c.addView(tappableText(a, authors, "author", prefix = "by ", textSize = 14f, maxLines = 2), lp(top = a.dp(2)))
    val fandoms = m.getJSONArray("fandoms").strings().take(4)
    if (fandoms.isNotEmpty()) c.addView(tappableText(a, fandoms, "tag", separator = ", ", prefix = "Fandoms: ", textSize = 13.5f, maxLines = 2), lp(top = a.dp(2)))
    val seriesArr = m.optJSONArray("series")
    if (seriesArr != null && seriesArr.length() > 0) {
        val serCol = a.column()
        for (i in 0 until seriesArr.length()) {
            val sObj = seriesArr.getJSONObject(i)
            val sId = sObj.strOrEmpty("id")
            val sName = sObj.strOrEmpty("name")
            val part = sObj.optInt("part", 1)
            if (sName.isNotEmpty()) {
                serCol.addView(a.label("Part $part of $sName", 13f, p.accentText, bold = true, lines = 2).apply {
                    setOnClickListener {
                        if (sId.isNotEmpty()) openSeriesDialog(a, sId, sName)
                        else searchForTag(a, "tag", sName)
                    }
                }, lp(top = a.dp(4)))
            }
        }
        c.addView(serCol, lp(top = a.dp(4)))
    }
    c.addView(a.pillScroller(workPills(a, m, ships = 8) { ship -> showTagActions(a, "tag", ship) }), lp(top = a.dp(12)))
    val tags = m.getJSONArray("characters").strings().take(6) + m.getJSONArray("tags").strings().take(12)
    if (tags.isNotEmpty()) c.addView(tappableText(a, tags, "tag", separator = " · ", textSize = 13f, maxLines = 4).apply { setLineSpacing(0f, 1.15f) }, lp(top = a.dp(10)))
    val summary = m.getString("summary").split(Regex("\\s+")).joinToString(" ").trim()
    if (summary.isNotEmpty()) c.addView(a.label(summary, 14.5f, alpha(p.text, 0.9f), lines = 12).apply {
        setLineSpacing(0f, 1.2f)
        background = rounded(p.notesBg, a.dpf(10))
        setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12))
    }, lp(top = a.dp(12)))
    val total = if (m.isNull("chapters_total")) "?" else m.getInt("chapters_total").toString()
    val stats = mutableListOf("${thousands(m.getLong("words"))} words", "${m.getInt("chapters")}/$total chapters")
    if (m.getLong("kudos") > 0) stats += "${thousands(m.getLong("kudos"))} kudos"
    if (m.getLong("hits") > 0) stats += "${thousands(m.getLong("hits"))} hits"
    if (m.optString("published").isNotEmpty()) stats += "Published ${m.getString("published")}"
    c.addView(a.label(stats.joinToString("  ·  ") { it.replace(' ', ' ') }, 12.5f, p.muted), lp(top = a.dp(12)))

    val busy = link.busy != null
    fun failed(e: String) {
        link.busy = null
        link.error = e
        if (a.currentTab == MainActivity.SEARCH) a.rebuild()
    }
    fun download(open: Boolean) {
        if (busy) return
        link.busy = "Downloading the work… long works can take a little while."
        link.error = null
        refresh()
        a.startFetch(id, open, done = {
            link.busy = null
            link.saved = true
            link.inLibrary = true
            if (!open && a.currentTab == MainActivity.SEARCH) a.rebuild()
        }, failed = ::failed)
    }
    val main = a.row()
    val half = { first: Boolean -> LinearLayout.LayoutParams(0, -2, 1f).apply { if (!first) leftMargin = a.dp(8) } }
    if (link.inLibrary) {
        main.addView(a.button("Open", Kind.Primary, R.drawable.ic_book) { if (!busy) a.openWork(id) }, half(true))
        main.addView(a.button("Download again", iconRes = R.drawable.ic_refresh) { download(false) }, half(false))
    } else {
        main.addView(a.button("Read", Kind.Primary, R.drawable.ic_book) { download(true) }, half(true))
        main.addView(a.button("Save", iconRes = R.drawable.ic_download) { download(false) }, half(false))
    }
    c.addView(main, lp(top = a.dp(16)))
    val more = a.row()
    more.addView(a.button("For later", Kind.Ghost, R.drawable.ic_bookmark) {
        openMarkForLaterAction(a, id, title, m) { link.inLibrary = true; refresh() }
    })
    more.addView(a.button("Bookmark", Kind.Ghost, R.drawable.ic_bookmark_fill) {
        openBookmarkWorkDialog(a, id, title, m) { link.inLibrary = true; refresh() }
    }, lp(-2).apply { leftMargin = a.dp(4) })
    more.addView(a.button("Open on AO3", Kind.Ghost) { openUrl(a, "https://archiveofourown.org/works/$id") }, lp(-2).apply { leftMargin = a.dp(4) })
    c.addView(a.pillScroller(more), lp(top = a.dp(6)))
    val epubRow = a.row()
    epubRow.addView(a.button("EPUB file", Kind.Ghost) {
        if (busy) return@button
        link.busy = "Downloading AO3's EPUB…"
        link.error = null
        refresh()
        downloadEpub(a, id, title) { err ->
            link.busy = null
            link.error = err
            if (a.currentTab == MainActivity.SEARCH) a.rebuild()
        }
    })
    c.addView(epubRow, lp(top = a.dp(2)))
    col.addView(c)

    link.busy?.let { col.addView(spinnerRow(a, it)) }
    if (link.busy == null) link.error?.let { col.addView(a.notice("Couldn't download", it), lp(top = a.dp(12))) }
    return col
}

/** Downloads AO3's EPUB of a work and offers to save it; `done` gets an error, or null. */
fun downloadEpub(a: MainActivity, id: String, title: String, done: (String?) -> Unit) {
    val tmp = java.io.File(a.cacheDir, "ao3_$id.epub")
    Core.background("epub", json("id" to id, "path" to tmp.absolutePath)) { r ->
        r.onFailure { done(it.message ?: "Couldn't download the EPUB") }.onSuccess {
            done(null)
            a.onDocument = { _, data ->
                val uri = data?.data
                if (uri != null) {
                    runCatching { a.contentResolver.openOutputStream(uri)?.use { out -> tmp.inputStream().use { it.copyTo(out) } } }
                        .onSuccess { a.toast("EPUB saved") }.onFailure { a.toast("Couldn't save the EPUB: ${it.message}") }
                }
                tmp.delete()
            }
            @Suppress("DEPRECATION")
            a.startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/epub+zip"
                putExtra(Intent.EXTRA_TITLE, title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(100) + ".epub")
            }, 2)
        }
    }
}

private fun spinnerRow(a: MainActivity, text: String): View {
    val r = a.row().apply { setPadding(a.dp(4), a.dp(16), a.dp(4), a.dp(8)); gravity = Gravity.CENTER }
    r.addView(ProgressBar(a), LinearLayout.LayoutParams(a.dp(22), a.dp(22)))
    r.addView(a.label(text, 13.5f, Settings.pal.muted).apply { setPadding(a.dp(10), 0, 0, 0) })
    return r
}

private fun searchTips(a: MainActivity): View {
    val p = Settings.pal
    val c = a.card()
    c.addView(a.label("Search all of AO3", 15f, p.text, bold = true))
    c.addView(a.label("Type words from a title, summary or tag, or open Filters to search by fandom, relationship, character, rating, length and more. Sort by kudos, hits or date to find popular or recent works.\n\nHave a link? Paste a link to an AO3 work (or any of its chapters) to see the work and download it.\n\nTap Read to download a work and open it; it's then saved in your Library for offline reading. Use ⋮ on a result to follow its author or tags.", 13.5f, p.muted), lp(top = a.dp(6)))
    return c
}

private fun filtersForm(a: MainActivity, q: JSONObject, st: SearchState, apply: () -> Unit): View {
    val p = Settings.pal
    val root = a.column()
    val col = a.column().apply { setPadding(a.dp(16), a.dp(6), a.dp(16), a.dp(20)) }

    fun sectionCard(title: String, sub: String? = null, build: (LinearLayout) -> Unit) {
        val c = a.card()
        c.addView(a.label(title, 15f, p.text, bold = true))
        if (sub != null) c.addView(a.label(sub, 12f, p.muted), lp(top = a.dp(2)))
        build(c)
        col.addView(c, lp(bottom = a.dp(12)))
    }
    fun fieldHeading(parent: LinearLayout, t: String) {
        parent.addView(a.label(t, 12.5f, p.muted, bold = true), lp(top = a.dp(10), bottom = a.dp(4)))
    }
    fun text(parent: LinearLayout, label: String, key: String, hint: String) {
        fieldHeading(parent, label)
        val e = a.input(hint)
        e.setText(q.optString(key))
        e.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {}
            override fun onTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {}
            override fun afterTextChanged(s: Editable?) { q.put(key, s?.toString() ?: "") }
        })
        parent.addView(e)
    }
    fun number(e: EditText, key: String) {
        e.inputType = InputType.TYPE_CLASS_NUMBER
        if (q.has(key) && !q.isNull(key)) e.setText(q.getLong(key).toString())
        e.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {}
            override fun onTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val v = s?.toString()?.trim()?.toLongOrNull()?.coerceIn(0L, Int.MAX_VALUE.toLong())
                if (v == null) q.put(key, JSONObject.NULL) else q.put(key, v)
            }
        })
    }
    fun rangeRow(parent: LinearLayout, label: String, minKey: String, maxKey: String) {
        fieldHeading(parent, label)
        val r = a.row()
        val min = a.input("Min")
        val max = a.input("Max")
        number(min, minKey)
        number(max, maxKey)
        r.addView(min, LinearLayout.LayoutParams(0, -2, 1f))
        r.addView(a.label("to", 13f, p.muted).apply { setPadding(a.dp(10), 0, a.dp(10), 0) })
        r.addView(max, LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(r)
    }
    fun triChip(label: String, state: Int, onClick: () -> Unit): View {
        // state: 0 = off, 1 = include (+), -1 = exclude (−)
        val bg = when (state) { 1 -> alpha(p.accent, 0.16f); -1 -> alpha(p.danger, 0.14f); else -> 0 }
        val stroke = when (state) { 1 -> p.accent; -1 -> p.danger; else -> p.border }
        val fg = when (state) { 1 -> p.accentText; -1 -> p.dangerText; else -> p.text }
        val prefix = when (state) { 1 -> "+ "; -1 -> "− "; else -> "" }
        return a.label(prefix + label, 13f, fg, bold = state != 0, lines = 1).apply {
            background = rounded(bg, a.dpf(16), stroke, a.dp(1))
            setPadding(a.dp(12), a.dp(7), a.dp(12), a.dp(7))
            setOnClickListener { onClick() }
        }
    }

    // Card 1: Tags & Work info
    sectionCard("Tags & work details") { c ->
        text(c, "Fandoms", "fandoms", "e.g. Harry Potter - J. K. Rowling")
        text(c, "Relationships", "relationships", "e.g. Hermione Granger/Harry Potter")
        text(c, "Characters", "characters", "Separate several with commas")
        text(c, "Additional tags", "tags", "e.g. Fluff, Time Travel")
        text(c, "Title", "title", "Words in the title")
        text(c, "Author", "creators", "AO3 user name")
    }

    // Card 2: Ratings, Warnings & Categories
    sectionCard("Content, warnings & categories", "Tap Warnings or Categories to cycle: any → include (+) → exclude (−).") { c ->
        fieldHeading(c, "Rating (include)")
        val rating = if (q.isNull("rating")) null else q.optString("rating", "").ifEmpty { null }
        c.addView(a.segmented(RATINGS.map { it.second }, RATINGS.indexOfFirst { it.first == rating }.coerceAtLeast(0)) { i ->
            q.put("rating", RATINGS[i].first ?: JSONObject.NULL)
            a.rebuild()
        })

        fieldHeading(c, "Exclude ratings")
        val exRatings = q.optJSONArray("excluded_ratings")?.strings()?.toMutableSet() ?: mutableSetOf()
        val exRatRow = a.row()
        for ((key, short) in RATINGS.drop(1)) {
            val k = key!!
            val ex = k in exRatings
            exRatRow.addView(triChip(short, if (ex) -1 else 0) {
                if (!exRatings.remove(k)) exRatings += k
                q.put("excluded_ratings", JSONArray(exRatings.toList()))
                a.rebuild()
            }, chipLp(a))
        }
        c.addView(a.pillScroller(exRatRow))

        fieldHeading(c, "Archive warnings")
        val incW = q.optJSONArray("warnings")?.strings()?.toMutableSet() ?: mutableSetOf()
        val excW = q.optJSONArray("excluded_warnings")?.strings()?.toMutableSet() ?: mutableSetOf()
        WARNINGS.chunked(2).forEach { pair ->
            val r = a.row()
            pair.forEachIndexed { idx, (full, short) ->
                val stW = when {
                    full in incW -> 1
                    full in excW -> -1
                    else -> 0
                }
                val v = triChip(short, stW) {
                    when (stW) {
                        0 -> { excW.remove(full); incW += full }
                        1 -> { incW.remove(full); excW += full }
                        else -> { incW.remove(full); excW.remove(full) }
                    }
                    q.put("warnings", JSONArray(incW.toList()))
                    q.put("excluded_warnings", JSONArray(excW.toList()))
                    a.rebuild()
                }
                r.addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (idx == 0) rightMargin = a.dp(4) else leftMargin = a.dp(4)
                })
            }
            c.addView(r, lp(bottom = a.dp(6)))
        }

        fieldHeading(c, "Categories")
        val incC = q.optJSONArray("categories")?.strings()?.toMutableSet() ?: mutableSetOf()
        val excC = q.optJSONArray("excluded_categories")?.strings()?.toMutableSet() ?: mutableSetOf()
        val catRow = a.row()
        CATEGORIES.forEach { cat ->
            val stC = when {
                cat in incC -> 1
                cat in excC -> -1
                else -> 0
            }
            catRow.addView(triChip(cat, stC) {
                when (stC) {
                    0 -> { excC.remove(cat); incC += cat }
                    1 -> { incC.remove(cat); excC += cat }
                    else -> { incC.remove(cat); excC.remove(cat) }
                }
                q.put("categories", JSONArray(incC.toList()))
                q.put("excluded_categories", JSONArray(excC.toList()))
                a.rebuild()
            }, chipLp(a))
        }
        c.addView(a.pillScroller(catRow))
    }

    // Card 3: Exclusions
    sectionCard("Exclude tags") { c ->
        text(c, "Exclude fandoms, ships, characters or freeform tags", "excluded_tags", "Comma-separated tags to exclude")
    }

    // Card 4: Length, Status, Date & Language
    sectionCard("Length, status, date & language") { c ->
        val tri = listOf("any", "only", "exclude")
        fieldHeading(c, "Completion")
        c.addView(a.segmented(listOf("Any", "Complete", "In progress"), tri.indexOf(q.optString("complete", "any")).coerceAtLeast(0)) { i ->
            q.put("complete", tri[i]); a.rebuild()
        })
        fieldHeading(c, "Crossovers")
        c.addView(a.segmented(listOf("Include", "Only", "Exclude"), tri.indexOf(q.optString("crossovers", "any")).coerceAtLeast(0)) { i ->
            q.put("crossovers", tri[i]); a.rebuild()
        })
        c.addView(Switch(a).apply {
            text = "One-shots only (single chapter)"
            setTextColor(p.text)
            textSize = 14f
            isChecked = q.optBoolean("single_chapter")
            thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(p.onAccent, p.muted))
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(p.accent, p.border))
            setOnCheckedChangeListener { _, v -> q.put("single_chapter", v) }
        }, lp(top = a.dp(12)))

        fieldHeading(c, "Word count")
        val curWMin = if (q.has("words_min") && !q.isNull("words_min")) q.optLong("words_min") else null
        val curWMax = if (q.has("words_max") && !q.isNull("words_max")) q.optLong("words_max") else null
        val wpRow = a.row()
        WORD_PRESETS.forEach { (lbl, wMin, wMax) ->
            val sel = curWMin == wMin && curWMax == wMax
            wpRow.addView(chip(a, lbl, sel) {
                if (sel) {
                    q.put("words_min", JSONObject.NULL); q.put("words_max", JSONObject.NULL)
                } else {
                    q.put("words_min", wMin ?: JSONObject.NULL); q.put("words_max", wMax ?: JSONObject.NULL)
                }
                a.rebuild()
            }, chipLp(a))
        }
        c.addView(a.pillScroller(wpRow), lp(bottom = a.dp(8)))
        val words = a.row()
        val wMinIn = a.input("Min words")
        val wMaxIn = a.input("Max words")
        number(wMinIn, "words_min")
        number(wMaxIn, "words_max")
        words.addView(wMinIn, LinearLayout.LayoutParams(0, -2, 1f))
        words.addView(a.label("to", 13f, p.muted).apply { setPadding(a.dp(10), 0, a.dp(10), 0) })
        words.addView(wMaxIn, LinearLayout.LayoutParams(0, -2, 1f))
        c.addView(words)

        fieldHeading(c, "Last updated")
        val curRev = q.optString("revised_at")
        val dRow = a.row()
        DATE_PRESETS.forEach { (expr, lbl) ->
            dRow.addView(chip(a, lbl, curRev == expr) {
                q.put("revised_at", expr)
                a.rebuild()
            }, chipLp(a))
        }
        c.addView(a.pillScroller(dRow), lp(bottom = a.dp(8)))
        val dateBounds = a.row()
        val df = a.input("From YYYY-MM-DD").apply { setText(q.optString("date_from")) }
        val dt = a.input("To YYYY-MM-DD").apply { setText(q.optString("date_to")) }
        df.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {}
            override fun onTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {}
            override fun afterTextChanged(s: Editable?) { q.put("date_from", s?.toString()?.trim().orEmpty()) }
        })
        dt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {}
            override fun onTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {}
            override fun afterTextChanged(s: Editable?) { q.put("date_to", s?.toString()?.trim().orEmpty()) }
        })
        dateBounds.addView(df, LinearLayout.LayoutParams(0, -2, 1f))
        dateBounds.addView(a.label("to", 13f, p.muted).apply { setPadding(a.dp(10), 0, a.dp(10), 0) })
        dateBounds.addView(dt, LinearLayout.LayoutParams(0, -2, 1f))
        c.addView(dateBounds)

        fieldHeading(c, "Language")
        val curLang = q.optString("language").trim()
        val langDisplay = LANGUAGES.firstOrNull { it.first == curLang }?.let { (code, name) ->
            if (code.isEmpty()) name else "$name ($code)"
        } ?: curLang
        val langRow = a.row().apply {
            background = rounded(p.bg, a.dpf(8), p.border, a.dp(1))
            setPadding(a.dp(12), a.dp(10), a.dp(10), a.dp(10))
            setOnClickListener { openLanguagePicker(a, q) { a.rebuild() } }
        }
        langRow.addView(a.label(langDisplay, 14.5f, if (curLang.isEmpty()) p.muted else p.text, lines = 1), LinearLayout.LayoutParams(0, -2, 1f))
        langRow.addView(a.label("Choose", 13f, p.accentText, bold = true))
        c.addView(langRow)
    }

    // Card 5: Collapsible Stats & Popularity
    val statsCard = a.card()
    val hasStatFilter = listOf("kudos_min", "kudos_max", "hits_min", "hits_max", "bookmarks_min", "bookmarks_max", "comments_min", "comments_max")
        .any { q.has(it) && !q.isNull(it) }
    val statsHeader = a.row().apply {
        setOnClickListener {
            st.statsOpen = !st.statsOpen
            a.rebuild()
        }
    }
    statsHeader.addView(a.column().apply {
        addView(a.label("Stats & popularity", 15f, p.text, bold = true))
        addView(a.label(if (hasStatFilter) "Filters active" else "Kudos, hits, bookmarks & comments", 12f, if (hasStatFilter) p.accentText else p.muted))
    }, LinearLayout.LayoutParams(0, -2, 1f))
    statsHeader.addView(a.icon(if (st.statsOpen) R.drawable.ic_arrow_up else R.drawable.ic_arrow_down, p.muted, 20))
    statsCard.addView(statsHeader)
    if (st.statsOpen) {
        fieldHeading(statsCard, "Quick kudos minimum")
        val kCurMin = if (q.has("kudos_min") && !q.isNull("kudos_min")) q.optLong("kudos_min") else null
        val kRow = a.row()
        KUDOS_PRESETS.forEach { (minV, lbl) ->
            val sel = kCurMin == minV
            kRow.addView(chip(a, lbl, sel) {
                q.put("kudos_min", if (sel) JSONObject.NULL else minV)
                a.rebuild()
            }, chipLp(a))
        }
        statsCard.addView(a.pillScroller(kRow), lp(bottom = a.dp(4)))
        rangeRow(statsCard, "Kudos", "kudos_min", "kudos_max")
        rangeRow(statsCard, "Hits", "hits_min", "hits_max")
        rangeRow(statsCard, "Bookmarks", "bookmarks_min", "bookmarks_max")
        rangeRow(statsCard, "Comments", "comments_min", "comments_max")
    }
    col.addView(statsCard, lp(bottom = a.dp(8)))

    val scroller = ScrollView(a).apply { addView(col) }
    scroller.setOnScrollChangeListener { _, _, y, _, _ -> st.formScroll = y }
    scroller.post { scroller.scrollTo(0, st.formScroll) }
    root.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f))

    // Sticky Apply & Clear footer
    val sticky = a.row().apply {
        setBackgroundColor(p.surface)
        setPadding(a.dp(16), a.dp(10), a.dp(16), a.dp(10))
    }
    val n = filterCount(q)
    sticky.addView(a.button(if (n > 0) "Clear ($n)" else "Clear", Kind.Secondary) {
        clearAllFilters(q)
        a.rebuild()
    }, lp(-2).apply { rightMargin = a.dp(8) })
    sticky.addView(a.button("Save preset", Kind.Tonal) {
        saveSearchPresetDialog(a, q) { a.rebuild() }
    }, lp(-2).apply { rightMargin = a.dp(8) })
    sticky.addView(a.button("Apply & Search", Kind.Primary) { apply() }, LinearLayout.LayoutParams(0, -2, 1f))
    root.addView(View(a).apply { setBackgroundColor(p.border) }, lp(h = a.dp(1)))
    root.addView(sticky, lp())
    return root
}

private fun openLanguagePicker(a: MainActivity, q: JSONObject, onPicked: () -> Unit) {
    val p = Settings.pal
    val host = a.column()
    val search = a.input("Search language or type AO3 code (e.g. en, es)…")
    val list = a.column()
    val scroll = ScrollView(a).apply { addView(list) }
    var filterText = ""
    var dlg: android.app.Dialog? = null

    fun pick(code: String) {
        q.put("language", code)
        dlg?.dismiss()
        onPicked()
    }

    fun fill() {
        list.removeAllViews()
        val f = filterText.trim().lowercase()
        val cur = q.optString("language")
        val matches = LANGUAGES.filter { (code, name) ->
            f.isEmpty() || code.lowercase().contains(f) || name.lowercase().contains(f)
        }
        for ((code, name) in matches) {
            val sel = cur == code
            val row = a.row().apply {
                setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10))
                background = rounded(if (sel) alpha(p.accent, 0.14f) else p.card, a.dpf(8), if (sel) p.accent else p.border, a.dp(1))
                setOnClickListener { pick(code) }
            }
            row.addView(a.label(name, 14f, if (sel) p.accentText else p.text, bold = sel, lines = 1), LinearLayout.LayoutParams(0, -2, 1f))
            if (code.isNotEmpty()) row.addView(a.label(code, 12.5f, p.muted))
            list.addView(row, lp(bottom = a.dp(6)))
        }
        if (f.isNotEmpty() && matches.none { it.first.equals(f, true) }) {
            list.addView(a.button("Use custom code “${filterText.trim()}”", Kind.Tonal) {
                pick(filterText.trim())
            }, lp(top = a.dp(4)))
        }
    }

    search.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {}
        override fun onTextChanged(s: CharSequence?, x: Int, y: Int, z: Int) {
            filterText = s?.toString().orEmpty()
            fill()
        }
        override fun afterTextChanged(s: Editable?) {}
    })
    host.addView(search, lp(bottom = a.dp(8)))
    host.addView(scroll, LinearLayout.LayoutParams(-1, (a.resources.displayMetrics.heightPixels * 0.42f).toInt().coerceAtLeast(a.dp(200))))
    fill()
    dlg = a.dialog("Language", null, host, ok = null, cancel = "Cancel")
}

fun JSONObject.strOrEmpty(key: String): String = if (isNull(key)) "" else optString(key)

/** "kind:name" (lower case) for every followed feed, to offer Follow or Unfollow on cards. */
private fun followedKeys(): Map<String, String> =
    Core.obj("follows").getJSONArray("follows").objects().associate { (it.getString("kind") + ":" + it.getString("name").lowercase()) to it.getString("id") }

fun triggerSearch(a: MainActivity, page: Int = 1) {
    val st = a.search
    val req = JSONObject(st.query.toString()).apply { put("page", page) }
    st.link = null
    st.filtersOpen = false
    st.busy = true
    st.error = null
    if (page == 1) {
        st.results.clear()
        st.total = null
        st.scroll = 0
    }
    if (a.currentTab == MainActivity.SEARCH) a.rebuild()
    Core.background("ao3.search", req) { r ->
        st.busy = false
        r.onSuccess {
            val o = it as JSONObject
            if (page == 1) st.results.clear()
            st.results += o.getJSONArray("works").objects()
            st.total = o.getLong("total")
            st.page = o.getInt("page")
            st.hasNext = o.getBoolean("has_next")
            st.error = null
        }.onFailure { st.error = it.message }
        if (a.currentTab == MainActivity.SEARCH) a.rebuild()
    }
}

fun tappableText(
    a: MainActivity,
    items: List<String>,
    kind: String,
    separator: String = ", ",
    prefix: String = "",
    textSize: Float = 13f,
    maxLines: Int = 2,
    tint: Int = Settings.pal.text,
): TextView {
    val p = Settings.pal
    val sb = SpannableStringBuilder()
    if (prefix.isNotEmpty()) sb.append(prefix)
    items.forEachIndexed { idx, raw ->
        if (idx > 0) sb.append(separator)
        val item = raw.trim()
        val start = sb.length
        sb.append(item)
        val end = sb.length
        if (item.isNotEmpty() && !item.equals("Anonymous", true) && !item.contains("orphan_account")) {
            sb.setSpan(object : ClickableSpan() {
                override fun onClick(widget: View) = showTagActions(a, kind, item)
                override fun updateDrawState(ds: TextPaint) {
                    ds.color = tint
                    ds.isUnderlineText = false
                }
            }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
    return TextView(a).apply {
        text = sb
        typeface = Settings.face()
        this.textSize = textSize
        setTextColor(p.muted)
        this.maxLines = maxLines
        ellipsize = TextUtils.TruncateAt.END
        movementMethod = LinkMovementMethod.getInstance()
        highlightColor = 0
        isFocusable = false
        isLongClickable = false
    }
}

fun searchForTag(a: MainActivity, kind: String, name: String) {
    val st = a.search
    val q = JSONObject()
    when (kind) {
        "author" -> q.put("creators", name)
        "fandom" -> q.put("fandoms", name)
        "relationship" -> q.put("relationships", name)
        else -> q.put("tags", name)
    }
    q.put("sort", "updated")
    st.query = q
    a.catalogs.switch(0)
    a.show(MainActivity.SEARCH)
    triggerSearch(a, 1)
}

fun showTagActions(a: MainActivity, kind: String, name: String) {
    val p = Settings.pal
    val col = a.column()
    val followed = followedKeys()
    val fKey = "$kind:${name.lowercase()}"
    val existingFollow = followed[fKey]
    val mutes = runCatching { Core.obj("mutes.get") }.getOrDefault(JSONObject())
    val muteKind = if (kind == "author") "author" else "tag"
    val muteArrKey = if (muteKind == "author") "authors" else "tags"
    val isMuted = mutes.optJSONArray(muteArrKey)?.strings()?.any { it.equals(name, true) } == true
    lateinit var dlg: android.app.Dialog

    col.addView(a.button("Search AO3 for this ${if (kind == "author") "author" else "tag"}", Kind.Primary, R.drawable.ic_search) {
        dlg.dismiss()
        searchForTag(a, kind, name)
    }, lp(bottom = a.dp(8)))

    if (kind == "author" || kind == "tag") {
        col.addView(a.button(
            if (existingFollow != null) "Unfollow $name" else "Follow on Following tab",
            Kind.Tonal,
            R.drawable.ic_follow,
        ) {
            dlg.dismiss()
            if (existingFollow != null) unfollow(a, existingFollow, name)
            else follow(a, kind, name)
        }, lp(bottom = a.dp(8)))
    }

    col.addView(a.button(
        if (isMuted) "Unmute “$name”" else "Mute / hide everywhere",
        if (isMuted) Kind.Secondary else Kind.Danger,
        R.drawable.ic_close,
    ) {
        Core.req(if (isMuted) "mutes.remove" else "mutes.add", json("kind" to muteKind, "value" to name))
        dlg.dismiss()
        a.toast(if (isMuted) "Unmuted “$name”" else "Muted “$name”")
        a.rebuild()
    })

    dlg = a.dialog(name, if (kind == "author") "AO3 creator" else "Tag, fandom, or ship", col, ok = null, cancel = "Close")
}

fun muteReason(w: JSONObject, mutes: JSONObject): String? {
    val id = w.optString("id")
    val mutedWorks = mutes.optJSONArray("works")?.strings() ?: emptyList()
    if (id.isNotEmpty() && mutedWorks.any { it.trim() == id }) return "Hidden work"
    val mutedAuthors = mutes.optJSONArray("authors")?.strings() ?: emptyList()
    val authors = w.optJSONArray("authors")?.strings() ?: emptyList()
    for (ma in mutedAuthors) {
        val needle = ma.trim()
        if (needle.isNotEmpty() && authors.any { it.equals(needle, true) }) return "Muted author: $needle"
    }
    val mutedTags = mutes.optJSONArray("tags")?.strings() ?: emptyList()
    val allTags = (w.optJSONArray("fandoms")?.strings() ?: emptyList()) +
        (w.optJSONArray("relationships")?.strings() ?: emptyList()) +
        (w.optJSONArray("characters")?.strings() ?: emptyList()) +
        (w.optJSONArray("warnings")?.strings() ?: emptyList()) +
        (w.optJSONArray("tags")?.strings() ?: emptyList())
    for (mt in mutedTags) {
        val needle = mt.trim()
        if (needle.isNotEmpty() && allTags.any { it.equals(needle, true) }) return "Muted tag: $needle"
    }
    return null
}

fun muteSummaryBar(a: MainActivity, hiddenCount: Int, showMuted: Boolean, onToggle: () -> Unit): View {
    val p = Settings.pal
    val bar = a.row().apply {
        background = rounded(p.notesBg, a.dpf(10), p.border, a.dp(1))
        setPadding(a.dp(12), a.dp(8), a.dp(10), a.dp(8))
    }
    val msg = if (showMuted) "Showing $hiddenCount muted ${if (hiddenCount == 1) "work" else "works"}" else "$hiddenCount ${if (hiddenCount == 1) "work" else "works"} hidden by global mutes"
    bar.addView(a.label(msg, 12.5f, p.muted), LinearLayout.LayoutParams(0, -2, 1f))
    bar.addView(a.button(if (showMuted) "Hide" else "Show", Kind.Ghost) { onToggle() })
    return bar
}

fun openMuteManager(a: MainActivity) {
    val p = Settings.pal
    var tab = 0 // 0 tags, 1 authors, 2 works
    val kinds = listOf("tag" to "Tags & ships", "author" to "Authors", "work" to "Work IDs")
    val col = a.column()
    val segHost = FrameLayout(a)
    val addRow = a.row()
    val input = a.input("Tag, author, or work ID…")
    val addBtn = a.button("Mute", Kind.Primary) {}
    addRow.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
    addRow.addView(addBtn, lp(-2).apply { leftMargin = a.dp(8) })
    val itemsCol = a.column()
    val scroller = ScrollView(a).apply { addView(itemsCol) }

    fun refresh() {
        val (kind, _) = kinds[tab]
        input.hint = when (kind) {
            "author" -> "Exact AO3 author name…"
            "work" -> "AO3 work ID (e.g. 1234567)…"
            else -> "Exact tag, fandom, or ship…"
        }
        segHost.removeAllViews()
        segHost.addView(a.segmented(kinds.map { it.second }, tab) { i ->
            tab = i
            refresh()
        })
        val mutes = runCatching { Core.obj("mutes.get") }.getOrDefault(JSONObject())
        val key = when (kind) {
            "author" -> "authors"
            "work" -> "works"
            else -> "tags"
        }
        val items = mutes.optJSONArray(key)?.strings() ?: emptyList()
        itemsCol.removeAllViews()
        if (items.isEmpty()) {
            itemsCol.addView(a.label("Nothing muted in ${kinds[tab].second.lowercase()} yet.", 13.5f, p.muted).apply {
                setPadding(a.dp(4), a.dp(12), a.dp(4), a.dp(12))
            })
        } else {
            for (v in items) {
                val r = a.row().apply {
                    background = rounded(p.card, a.dpf(8), p.border, a.dp(1))
                    setPadding(a.dp(12), a.dp(8), a.dp(8), a.dp(8))
                }
                r.addView(a.label(v, 14f, p.text, lines = 2), LinearLayout.LayoutParams(0, -2, 1f))
                r.addView(a.iconButton(R.drawable.ic_close, p.muted, "Unmute $v") {
                    Core.req("mutes.remove", json("kind" to kind, "value" to v))
                    refresh()
                    a.rebuild()
                })
                itemsCol.addView(r, lp(bottom = a.dp(6)))
            }
        }
    }

    addBtn.setOnClickListener {
        val raw = input.text.toString().trim()
        if (raw.isEmpty()) return@setOnClickListener
        val value = if (kinds[tab].first == "work") Regex("(\\d+)").find(raw)?.groupValues?.get(1) ?: raw else raw
        Core.req("mutes.add", json("kind" to kinds[tab].first, "value" to value))
        input.setText("")
        refresh()
        a.rebuild()
    }

    col.addView(segHost, lp(bottom = a.dp(10)))
    col.addView(addRow, lp(bottom = a.dp(10)))
    col.addView(scroller, LinearLayout.LayoutParams(-1, (a.resources.displayMetrics.heightPixels * 0.42f).toInt().coerceAtLeast(a.dp(180))))
    refresh()
    a.dialog("Global mutes", "Hidden across AO3 search and Following feeds. Syncs across devices.", col, ok = null, cancel = "Done")
}

fun saveSearchPresetDialog(a: MainActivity, q: JSONObject, onSaved: () -> Unit = {}) {
    val suggested = listOfNotNull(
        q.optString("query").takeIf { it.isNotBlank() },
        q.optString("tags").takeIf { it.isNotBlank() },
        q.optString("fandoms").takeIf { it.isNotBlank() },
        q.optString("relationships").takeIf { it.isNotBlank() },
        q.optString("creators").takeIf { it.isNotBlank() },
    ).joinToString(" · ").take(48)
    val input = a.input("Preset name (e.g. Comfort AU, Short fluff)…").apply {
        setText(suggested)
        setSelection(text.length)
    }
    a.dialog("Save search preset", "Saved in Following → Saved and synced across your devices.", input, ok = "Save") {
        val name = input.text.toString().trim()
        if (name.isEmpty()) {
            a.toast("Enter a preset name.")
            false
        } else {
            Core.req("saved_searches.save", json("name" to name, "query" to q))
            a.toast("Saved preset “$name”")
            onSaved()
            true
        }
    }
}

fun runSavedSearch(a: MainActivity, ss: JSONObject) {
    val q = ss.optJSONObject("query")?.let { JSONObject(it.toString()) } ?: JSONObject()
    a.search.query = q
    a.catalogs.switch(0)
    a.show(MainActivity.SEARCH)
    triggerSearch(a, 1)
}

fun openSeriesDialog(a: MainActivity, seriesId: String, seriesName: String) {
    val p = Settings.pal
    val host = a.column()
    val scroller = ScrollView(a)
    val inner = a.column()
    scroller.addView(inner)
    host.addView(scroller, LinearLayout.LayoutParams(-1, (a.resources.displayMetrics.heightPixels * 0.56f).toInt().coerceAtLeast(a.dp(240))))

    var page = 1
    var hasNext = false
    val works = mutableListOf<JSONObject>()
    var seriesMeta: JSONObject? = null
    var error: String? = null
    var busy = true
    lateinit var dlg: android.app.Dialog

    lateinit var render: () -> Unit
    fun load(pNum: Int) {
        busy = true
        error = null
        render()
        Core.background("ao3.series", json("id" to seriesId, "page" to pNum)) { r ->
            busy = false
            r.onSuccess {
                val o = it as JSONObject
                seriesMeta = o
                if (pNum == 1) works.clear()
                works += o.getJSONArray("works").objects()
                page = o.getInt("page")
                hasNext = o.getBoolean("has_next")
            }.onFailure { error = it.message ?: "Couldn't load series." }
            render()
        }
    }

    render = {
        inner.removeAllViews()
        val m = seriesMeta
        if (m != null) {
            val creators = m.optJSONArray("creators")?.strings() ?: emptyList()
            if (creators.isNotEmpty()) inner.addView(a.label("by " + creators.joinToString(", "), 13.5f, p.muted))
            val stats = listOfNotNull(
                "${m.optInt("work_count", works.size)} works",
                if (m.optLong("words") > 0) "${thousands(m.optLong("words"))} words" else null,
                if (m.optBoolean("complete")) "Complete" else "In progress",
            ).joinToString("  ·  ")
            inner.addView(a.label(stats, 12.5f, p.accentText, bold = true), lp(top = a.dp(4)))
            val desc = m.optString("description").trim()
            if (desc.isNotEmpty()) inner.addView(a.label(desc, 13f, alpha(p.text, 0.88f), lines = 6), lp(top = a.dp(8)))
            inner.addView(View(a).apply { setBackgroundColor(p.border) }, lp(h = a.dp(1), top = a.dp(10), bottom = a.dp(10)))
        }
        if (error != null) {
            inner.addView(errorCard(a, "Couldn't load series", error!!), lp(bottom = a.dp(8)))
            inner.addView(a.button("Try again", Kind.Tonal, R.drawable.ic_refresh) { load(page) })
        }
        works.forEachIndexed { idx, w ->
            val wid = w.getString("id")
            val wTitle = w.getString("title")
            val inLib = w.optBoolean("in_library")
            val c = a.card()
            c.addView(a.label("Part ${idx + 1} · $wTitle", 15f, p.text, bold = true, lines = 2))
            val totalCh = if (w.isNull("chapters_total")) "?" else w.getInt("chapters_total").toString()
            c.addView(a.label("${thousands(w.optLong("words"))} words · ${w.optInt("chapters", 1)}/$totalCh ch · ${thousands(w.optLong("kudos"))} kudos", 12f, p.muted), lp(top = a.dp(3)))
            val sum = w.optString("summary").split(Regex("\\s+")).joinToString(" ").trim()
            if (sum.isNotEmpty()) c.addView(a.label(sum, 12.5f, alpha(p.text, 0.85f), lines = 3), lp(top = a.dp(5)))
            val row = a.row()
            row.addView(a.button(if (inLib) "Open" else "Read", Kind.Tonal, R.drawable.ic_book) {
                dlg.dismiss()
                if (inLib) a.openWork(wid)
                else {
                    a.toast("Downloading “$wTitle”…")
                    a.startFetch(wid, open = true)
                }
            })
            if (!inLib) row.addView(a.button("Save") {
                a.toast("Saving “$wTitle”…")
                a.startFetch(wid, open = false, done = { w.put("in_library", true); render() })
            }, lp(-2).apply { leftMargin = a.dp(8) })
            c.addView(row, lp(top = a.dp(8)))
            inner.addView(c, lp(bottom = a.dp(8)))
        }
        if (busy) inner.addView(spinnerRow(a, "Loading series from AO3…"))
        else if (hasNext) inner.addView(a.button("Load next page", Kind.Secondary) { load(page + 1) })
    }

    dlg = a.dialog(seriesName.ifEmpty { "Series" }, null, host, ok = null, cancel = "Close")
    load(1)
}

fun openPersonalNoteDialog(a: MainActivity, workId: String, title: String, current: String, onSaved: (String) -> Unit = {}) {
    val input = a.input("Your note on “$title” (why you loved it, where you paused, tropes…)").apply {
        isSingleLine = false
        minLines = 3
        maxLines = 8
        gravity = Gravity.TOP or Gravity.START
        setText(current)
        setSelection(text.length)
    }
    a.dialog("Personal note", "Saved locally with this work and synced across your devices.", input, ok = "Save note") {
        val text = input.text.toString().trim()
        runCatching { Core.req("work.note.set", json("id" to workId, "note" to text)) }.onSuccess {
            a.toast(if (text.isEmpty()) "Note cleared" else "Note saved")
            onSaved(text)
            if (a.currentTab == MainActivity.LIBRARY) a.rebuild()
        }.onFailure {
            a.toast(it.message ?: "Save the work to add a personal note")
        }
        true
    }
}

fun openMarkForLaterAction(a: MainActivity, workId: String, title: String, meta: JSONObject? = null, onDone: (String) -> Unit = {}) {
    val signedIn = runCatching { Core.obj("session").getBoolean("signed_in") }.getOrDefault(false)
    a.toast(if (signedIn) "Marking “$title” for later…" else "Saving “$title” to For later…")
    val args = json("id" to workId, "write_ao3" to signedIn)
    if (meta != null) args.put("meta", meta)
    Core.background("work.mark_later", args) { r ->
        r.onSuccess {
            val msg = (it as JSONObject).optString("message", "Added to For later")
            a.toast(msg)
            onDone(msg)
            if (a.currentTab == MainActivity.LIBRARY) a.rebuild()
        }.onFailure {
            a.toast(it.message ?: "Couldn't mark for later")
        }
    }
}

fun openBookmarkWorkDialog(a: MainActivity, workId: String, title: String, meta: JSONObject? = null, existingNote: String = "", onDone: (String) -> Unit = {}) {
    val p = Settings.pal
    val signedIn = runCatching { Core.obj("session").getBoolean("signed_in") }.getOrDefault(false)
    val col = a.column()
    val notesInput = a.input("Bookmark notes (optional)").apply {
        isSingleLine = false
        minLines = 2
        maxLines = 5
        gravity = Gravity.TOP or Gravity.START
        setText(existingNote)
    }
    val tagsInput = a.input("Bookmark tags, comma-separated (optional)")
    col.addView(notesInput, lp(bottom = a.dp(8)))
    col.addView(tagsInput, lp(bottom = a.dp(10)))

    var isPrivate = false
    var isRec = false
    var writeAo3 = signedIn

    fun switchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val r = a.row().apply { setPadding(0, a.dp(4), 0, a.dp(4)) }
        r.addView(a.label(label, 14f, p.text), LinearLayout.LayoutParams(0, -2, 1f))
        r.addView(Switch(a).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, v -> onChange(v) }
        })
        return r
    }

    col.addView(switchRow("Private bookmark", isPrivate) { isPrivate = it })
    col.addView(switchRow("Recommend (Rec)", isRec) { isRec = it })
    if (signedIn) {
        col.addView(switchRow("Also post to AO3 account", writeAo3) { writeAo3 = it })
    } else {
        col.addView(a.label("Not signed in to AO3 — saves to Favorites & “AO3 bookmarks” collection and syncs locally.", 12.5f, p.muted), lp(top = a.dp(6)))
    }

    a.dialog("Bookmark “$title”", null, col, ok = "Save bookmark") {
        val args = json(
            "id" to workId,
            "notes" to notesInput.text.toString().trim(),
            "tags" to tagsInput.text.toString().trim(),
            "private" to isPrivate,
            "rec" to isRec,
            "write_ao3" to (signedIn && writeAo3),
        )
        if (meta != null) args.put("meta", meta)
        Core.background("work.bookmark", args) { r ->
            r.onSuccess {
                val msg = (it as JSONObject).optString("message", "Bookmark saved")
                a.toast(msg)
                onDone(msg)
                if (a.currentTab == MainActivity.LIBRARY) a.rebuild()
            }.onFailure {
                a.toast(it.message ?: "Couldn't save bookmark")
            }
        }
        true
    }
}

/** A work from AO3 (search result or followed feed). `mark` is "New", "Updated" or "". */
private fun blurbCard(a: MainActivity, w: JSONObject, followed: Map<String, String>, mark: String = "", from: List<String> = emptyList()): View {
    val p = Settings.pal
    val id = w.getString("id")
    val title = w.getString("title")
    val card = a.card()

    fun read() {
        if (w.optBoolean("in_library")) return a.openWork(id)
        a.toast("Downloading “$title”…")
        a.startFetch(id, open = true, done = { w.put("in_library", true) })
    }

    val top = a.row()
    if (mark.isNotEmpty()) top.addView(a.markBadge(mark), lp(-2).apply { rightMargin = a.dp(8) })
    top.addView(a.label(title + if (w.optBoolean("restricted")) "  🔒" else "", 17f, p.text, bold = true, lines = 2).apply { setOnClickListener { read() } },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    lateinit var more: View
    more = a.iconButton(R.drawable.ic_more, p.text, "More: follow, bookmark, mute") { blurbMenu(a, w, followed, more) }
    top.addView(more)
    card.addView(top)

    val authors = w.getJSONArray("authors").strings()
    if (authors.isNotEmpty()) card.addView(tappableText(a, authors, "author", prefix = "by ", textSize = 13f, maxLines = 2), lp(top = a.dp(2)))
    val fandoms = w.getJSONArray("fandoms").strings().take(2)
    if (fandoms.isNotEmpty()) card.addView(tappableText(a, fandoms, "tag", separator = ", ", textSize = 12.5f, maxLines = 2), lp(top = a.dp(2)))

    val seriesArr = w.optJSONArray("series")
    if (seriesArr != null && seriesArr.length() > 0) {
        val sObj = seriesArr.getJSONObject(0)
        val sId = sObj.strOrEmpty("id")
        val sName = sObj.strOrEmpty("name")
        val part = sObj.optInt("part", 1)
        if (sName.isNotEmpty()) {
            val extra = if (seriesArr.length() > 1) " (+${seriesArr.length() - 1} more)" else ""
            card.addView(a.label("Part $part of $sName$extra", 12.5f, p.accentText, bold = true, lines = 1).apply {
                setOnClickListener {
                    if (sId.isNotEmpty()) openSeriesDialog(a, sId, sName)
                    else searchForTag(a, "tag", sName)
                }
            }, lp(top = a.dp(5)))
        }
    }

    card.addView(a.pillScroller(workPills(a, w) { ship -> showTagActions(a, "tag", ship) }), lp(top = a.dp(10)))

    val tags = (w.getJSONArray("characters").strings().take(3) + w.getJSONArray("tags").strings().take(5))
    if (tags.isNotEmpty()) card.addView(tappableText(a, tags, "tag", separator = " · ", textSize = 12.5f, maxLines = 2), lp(top = a.dp(8)))

    val summary = w.getString("summary").replace(Regex("\\*\\*|\\*|~~"), "").split(Regex("\\s+")).joinToString(" ").trim()
    if (summary.isNotEmpty()) card.addView(a.label(summary, 13.5f, alpha(p.text, 0.85f), lines = 4).apply { setLineSpacing(0f, 1.15f) }, lp(top = a.dp(8)))

    val total = if (w.isNull("chapters_total")) "?" else w.getInt("chapters_total").toString()
    val stats = mutableListOf("${thousands(w.getLong("words"))} words", "${w.getInt("chapters")}/$total ch")
    if (w.getLong("kudos") > 0) stats += "${thousands(w.getLong("kudos"))} kudos"
    if (Settings.config.optBoolean("show_kudos_ratio", false) && w.has("kudos_ratio")) {
        val ratio = w.optDouble("kudos_ratio", -1.0)
        if (ratio >= 0.0) stats += String.format(Locale.US, "%.1f%% K/H", ratio)
    }
    if (w.getLong("hits") > 0) stats += "${thousands(w.getLong("hits"))} hits"
    if (w.optString("updated").isNotEmpty()) stats += w.getString("updated")
    if (w.optBoolean("kudosed")) stats += "♥ Kudosed"
    if (w.optBoolean("completed")) stats += "✓ Read"
    else if (w.optBoolean("in_library") && w.optDouble("progress_pct", 0.0) > 1.0) stats += "${w.optDouble("progress_pct").toInt()}% read"
    // Non-breaking spaces keep "28 Oct 2026" and "1,234 words" from splitting across lines.
    card.addView(a.label(stats.joinToString("  ·  ") { it.replace(' ', '\u00A0') }, 12f, p.muted), lp(top = a.dp(8)))
    if (from.isNotEmpty()) card.addView(a.label("From " + from.joinToString(", "), 12f, alpha(p.text, 0.7f), lines = 1), lp(top = a.dp(4)))

    val actions = a.row()
    val inLib = w.optBoolean("in_library")
    actions.addView(a.button(if (inLib) "Open" else "Read", Kind.Tonal, R.drawable.ic_book) { read() })
    if (!inLib) actions.addView(a.button("Save") {
        a.toast("Saving “$title”…")
        a.startFetch(id, open = false, done = { w.put("in_library", true); if (a.currentTab == MainActivity.SEARCH || a.currentTab == MainActivity.FOLLOWING) a.rebuild() })
    }, lp(-2).apply { leftMargin = a.dp(8) })
    actions.addView(View(a), LinearLayout.LayoutParams(0, 1, 1f))
    val isMarkedLater = w.optString("shelf") == "later"
    actions.addView(a.iconButton(if (isMarkedLater) R.drawable.ic_bookmark_fill else R.drawable.ic_bookmark, if (isMarkedLater) p.accent else p.muted, "Bookmark / Mark for later") {
        openMarkForLaterAction(a, id, title, w) {
            w.put("in_library", true)
            w.put("shelf", "later")
            if (a.currentTab == MainActivity.SEARCH || a.currentTab == MainActivity.FOLLOWING) a.rebuild()
        }
    })
    card.addView(actions, lp(top = a.dp(12)))
    return card
}

private fun blurbMenu(a: MainActivity, w: JSONObject, followed: Map<String, String>, anchor: View) {
    val id = w.getString("id")
    val title = w.getString("title")
    val inLib = w.optBoolean("in_library")
    val menu = a.popupMenu(anchor)
    val options = mutableListOf<Pair<String, () -> Unit>>()
    fun offer(kind: String, name: String, what: String) {
        val existing = followed["$kind:${name.lowercase()}"]
        options += if (existing != null) "Unfollow $what$name" to { unfollow(a, existing, name) } else "Follow $what$name" to { follow(a, kind, name) }
    }
    for (author in w.getJSONArray("authors").strings().filter { it != "Anonymous" && !it.contains("orphan_account") }) offer("author", author, "author ")
    for (t in w.getJSONArray("relationships").strings().take(3)) offer("tag", t, "")
    for (t in w.getJSONArray("fandoms").strings().take(2)) offer("tag", t, "")
    options += "Mark for Later" to { openMarkForLaterAction(a, id, title, w) { w.put("in_library", true); w.put("shelf", "later"); a.rebuild() } }
    options += "Bookmark work…" to { openBookmarkWorkDialog(a, id, title, w, w.optString("personal_notes")) { w.put("in_library", true); a.rebuild() } }
    if (inLib) {
        options += "Personal note…" to { openPersonalNoteDialog(a, id, title, w.optString("personal_notes")) { w.put("personal_notes", it); a.rebuild() } }
    }
    for (author in w.getJSONArray("authors").strings().filter { it != "Anonymous" && !it.contains("orphan_account") }.take(1)) {
        options += "Mute author $author" to {
            Core.req("mutes.add", json("kind" to "author", "value" to author))
            a.toast("Muted author $author")
            a.rebuild()
        }
    }
    options += "Hide this work" to {
        Core.req("mutes.add", json("kind" to "work", "value" to id))
        a.toast("Hidden “$title”")
        a.rebuild()
    }
    options += "Open on AO3" to { openUrl(a, "https://archiveofourown.org/works/$id") }
    options.forEachIndexed { i, (label, _) -> menu.menu.add(0, i, i, label) }
    menu.setOnMenuItemClickListener { options[it.itemId].second(); true }
    menu.show()
}

fun openUrl(a: MainActivity, url: String) {
    runCatching { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }.onFailure { a.toast("No browser found to open the link.") }
}

/** Follows a feed the user chose and loads its newest works in the background. */
private fun follow(a: MainActivity, kind: String, name: String) {
    val added = try {
        Core.obj("follows.add", json("kind" to kind, "name" to name))
    } catch (e: CoreError) {
        return a.toast(e.message ?: "Couldn't follow that")
    }
    a.toast("Following ${added.getString("name")}")
    // A pasted link may be of another kind than the tab it was typed in.
    a.following.kind = added.getString("id").substringBefore(':')
    a.following.selected = null
    checkFollows(a, json("id" to added.getString("id")))
}

private fun unfollow(a: MainActivity, id: String, name: String) {
    Core.req("follows.remove", json("id" to id))
    a.toast("Unfollowed $name")
    if (a.following.selected == id) a.following.selected = null
    a.rebuild()
}

fun checkFollows(a: MainActivity, arg: JSONObject) {
    val st = a.following
    st.checking = true
    st.error = null
    if (a.currentTab == MainActivity.FOLLOWING) a.rebuild()
    Core.background("follows.check", arg, slow = true) { r ->
        st.checking = false
        r.onSuccess {
            val o = it as JSONObject
            st.error = o.getJSONArray("errors").strings().firstOrNull()
            val fresh = o.getInt("new")
            if (fresh > 0) a.toast(if (fresh == 1) "1 new work from your follows" else "$fresh new works from your follows")
        }.onFailure { st.error = it.message }
        // Only the Following screen is redrawn; elsewhere just the tab badge, so lists keep their place.
        if (a.currentTab == MainActivity.FOLLOWING) a.rebuild() else a.refreshNav()
    }
}

// ---- Following ------------------------------------------------------------------------------

private val KINDS = listOf("story" to "Stories", "author" to "Authors", "tag" to "Tags", "saved" to "Saved", "shelf" to "Shelves", "collection" to "Collections")
private val AO3_KINDS = setOf("author", "tag", "collection")
private val FEED_SORTS = listOf(
    "updated" to "Latest",
    "kudos" to "Kudos",
    "hits" to "Hits",
    "bookmarks" to "Bookmarks",
    "comments" to "Comments",
    "words" to "Words",
    "posted" to "Date posted",
    "title" to "Title",
    "author" to "Author",
)
private val TIMEFRAMES = listOf(
    "" to "Any time",
    "7d" to "Last 7 days",
    "30d" to "Last 30 days",
    "6m" to "Last 6 months",
    "1y" to "Last year",
)
const val STORY_MIME = "application/x-forum-story"

private fun feedFilterHasServer(f: JSONObject): Boolean {
    val sort = f.optString("sort", "updated")
    if (sort.isNotEmpty() && sort != "updated" && sort != "best_match") return true
    if (f.optString("complete", "any") != "any") return true
    if (!f.isNull("rating") && f.optString("rating").isNotEmpty()) return true
    if (f.optString("timeframe").isNotBlank()) return true
    if (!f.isNull("words_min") || !f.isNull("words_max") || !f.isNull("kudos_min")) return true
    if (f.optString("include_tags").isNotBlank() || f.optString("exclude_tags").isNotBlank() || f.optString("language").isNotBlank()) return true
    return false
}

private fun feedFilterActiveCount(f: JSONObject): Int {
    var n = 0
    val sort = f.optString("sort", "updated")
    if (sort.isNotEmpty() && sort != "updated") n++
    if (f.optBoolean("unread_only")) n++
    if (f.optString("complete", "any") != "any") n++
    if (!f.isNull("rating") && f.optString("rating").isNotEmpty()) n++
    if (f.optString("timeframe").isNotBlank()) n++
    if (!f.isNull("words_min") || !f.isNull("words_max")) n++
    if (!f.isNull("kudos_min")) n++
    if (f.optString("include_tags").isNotBlank()) n++
    if (f.optString("exclude_tags").isNotBlank()) n++
    if (f.optString("language").isNotBlank()) n++
    return n
}

private fun resetFeedFilter(f: JSONObject) {
    f.keys().asSequence().toList().forEach { f.remove(it) }
    f.put("sort", "updated")
}

private fun feedFilterToSearchQuery(f: JSONObject, sel: JSONObject?): JSONObject {
    val q = JSONObject()
    if (sel != null) {
        when (sel.getString("kind")) {
            "author" -> q.put("creators", sel.getString("name"))
            "tag" -> q.put("tags", sel.getString("name"))
            else -> q.put("query", sel.getString("name"))
        }
    }
    val inc = f.optString("include_tags").trim()
    if (inc.isNotEmpty()) {
        val existing = q.optString("tags")
        q.put("tags", if (existing.isEmpty()) inc else "$existing, $inc")
    }
    val exc = f.optString("exclude_tags").trim()
    if (exc.isNotEmpty()) q.put("excluded_tags", exc)
    val sort = f.optString("sort", "updated")
    if (sort.isNotEmpty()) q.put("sort", sort)
    val comp = f.optString("complete", "any")
    if (comp != "any") q.put("complete", comp)
    if (!f.isNull("rating") && f.optString("rating").isNotEmpty()) q.put("rating", f.getString("rating"))
    if (!f.isNull("words_min")) q.put("words_min", f.optLong("words_min"))
    if (!f.isNull("words_max")) q.put("words_max", f.optLong("words_max"))
    if (!f.isNull("kudos_min")) q.put("kudos_min", f.optLong("kudos_min"))
    if (f.optString("language").isNotBlank()) q.put("language", f.getString("language").trim())
    val tf = when (f.optString("timeframe")) {
        "7d" -> "< 1 week ago"
        "30d" -> "< 1 month ago"
        "6m" -> "< 6 months ago"
        "1y" -> "< 1 year ago"
        else -> ""
    }
    if (tf.isNotEmpty()) q.put("revised_at", tf)
    return q
}

private fun applyLocalFeedFilters(items: List<JSONObject>, f: JSONObject): List<JSONObject> {
    var list = items
    if (f.optBoolean("unread_only")) {
        list = list.filter { it.optString("mark").isNotEmpty() || !it.optBoolean("in_library") }
    }
    when (f.optString("complete", "any")) {
        "only" -> list = list.filter { it.optBoolean("complete") }
        "exclude" -> list = list.filter { !it.optBoolean("complete") }
    }
    val rating = if (!f.isNull("rating")) f.optString("rating") else ""
    if (rating.isNotEmpty()) list = list.filter { it.optString("rating").equals(rating, true) || ratingLabelMatch(it.optString("rating"), rating) }
    val wMin = if (!f.isNull("words_min")) f.optLong("words_min", -1L) else -1L
    if (wMin >= 0) list = list.filter { it.optLong("words") >= wMin }
    val wMax = if (!f.isNull("words_max")) f.optLong("words_max", -1L) else -1L
    if (wMax >= 0) list = list.filter { it.optLong("words") <= wMax }
    val kMin = if (!f.isNull("kudos_min")) f.optLong("kudos_min", -1L) else -1L
    if (kMin >= 0) list = list.filter { it.optLong("kudos") >= kMin }
    val lang = f.optString("language").trim()
    if (lang.isNotEmpty()) list = list.filter { it.optString("language").contains(lang, true) }
    val inc = f.optString("include_tags").split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    if (inc.isNotEmpty()) {
        list = list.filter { w ->
            val bag = workTagBag(w)
            inc.all { want -> bag.any { it.contains(want) } }
        }
    }
    val exc = f.optString("exclude_tags").split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    if (exc.isNotEmpty()) {
        list = list.filter { w ->
            val bag = workTagBag(w)
            exc.none { ban -> bag.any { it.contains(ban) } }
        }
    }
    return when (f.optString("sort", "updated")) {
        "kudos" -> list.sortedByDescending { it.optLong("kudos") }
        "hits" -> list.sortedByDescending { it.optLong("hits") }
        "bookmarks" -> list.sortedByDescending { it.optLong("bookmarks") }
        "comments" -> list.sortedByDescending { it.optLong("comments") }
        "words" -> list.sortedByDescending { it.optLong("words") }
        "title" -> list.sortedBy { it.optString("title").lowercase() }
        "author" -> list.sortedBy { it.optJSONArray("authors")?.optString(0)?.lowercase().orEmpty() }
        else -> list
    }
}

private fun ratingLabelMatch(actual: String, filterEnum: String): Boolean = when (filterEnum) {
    "General" -> actual.contains("General", true) || actual == "G"
    "Teen" -> actual.contains("Teen", true) || actual == "T"
    "Mature" -> actual.contains("Mature", true) || actual == "M"
    "Explicit" -> actual.contains("Explicit", true) || actual == "E"
    "NotRated" -> actual.contains("Not Rated", true) || actual == "NR"
    else -> false
}

private fun workTagBag(w: JSONObject): List<String> =
    ((w.optJSONArray("fandoms")?.strings() ?: emptyList()) +
        (w.optJSONArray("relationships")?.strings() ?: emptyList()) +
        (w.optJSONArray("characters")?.strings() ?: emptyList()) +
        (w.optJSONArray("warnings")?.strings() ?: emptyList()) +
        (w.optJSONArray("tags")?.strings() ?: emptyList())).map { it.lowercase() }

private fun loadFilteredFeed(a: MainActivity, sel: JSONObject, page: Int) {
    val st = a.following
    val key = "${sel.getString("id")}|${st.feedFilter}"
    st.filteredKey = key
    st.filteredBusy = true
    st.filteredError = null
    if (page == 1) {
        st.filteredWorks.clear()
        st.filteredTotal = null
        st.scroll = 0
    }
    if (a.currentTab == MainActivity.FOLLOWING) a.rebuild()
    Core.background("ao3.feed.filtered", json(
        "kind" to sel.getString("kind"),
        "name" to sel.getString("name"),
        "filter" to st.feedFilter,
        "page" to page,
    )) { r ->
        st.filteredBusy = false
        r.onSuccess {
            val o = it as JSONObject
            if (page == 1) st.filteredWorks.clear()
            st.filteredWorks += o.getJSONArray("works").objects()
            st.filteredTotal = o.optLong("total", st.filteredWorks.size.toLong())
            st.filteredPage = o.optInt("page", page)
            st.filteredNext = o.optBoolean("has_next", false)
            st.filteredError = null
        }.onFailure { st.filteredError = it.message ?: "Couldn't load filtered feed." }
        if (a.currentTab == MainActivity.FOLLOWING) a.rebuild()
    }
}

private fun openFeedFilterDialog(a: MainActivity, sel: JSONObject?) {
    val p = Settings.pal
    val st = a.following
    val draft = JSONObject(st.feedFilter.toString())
    val col = a.column()
    val chipsHost = a.column()
    col.addView(chipsHost)

    val unreadSwitch = Switch(a).apply {
        isChecked = draft.optBoolean("unread_only")
        setOnCheckedChangeListener { _, v -> draft.put("unread_only", v) }
    }
    val unreadRow = a.row().apply { setPadding(0, a.dp(2), 0, a.dp(10)) }
    unreadRow.addView(a.label("Unread / not in library only", 14f, p.text), LinearLayout.LayoutParams(0, -2, 1f))
    unreadRow.addView(unreadSwitch)
    col.addView(unreadRow)

    val incInput = a.input("e.g. Hurt/Comfort, Slow Burn").apply { setText(draft.optString("include_tags")) }
    val excInput = a.input("e.g. Major Character Death, Angst").apply { setText(draft.optString("exclude_tags")) }
    val wMinInput = a.input("Min").apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        if (!draft.isNull("words_min")) setText(draft.optLong("words_min").toString())
    }
    val wMaxInput = a.input("Max").apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        if (!draft.isNull("words_max")) setText(draft.optLong("words_max").toString())
    }
    val kMinInput = a.input("Min kudos (e.g. 500)").apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        if (!draft.isNull("kudos_min")) setText(draft.optLong("kudos_min").toString())
    }
    val langInput = a.input("Language code (e.g. en) or leave blank").apply { setText(draft.optString("language")) }

    fun rebuildChips() {
        chipsHost.removeAllViews()
        chipsHost.addView(a.label("Sort by", 12.5f, p.muted, bold = true))
        val sortRow = a.row()
        val curSort = draft.optString("sort", "updated")
        FEED_SORTS.forEach { (k, label) ->
            sortRow.addView(chip(a, label, curSort == k) {
                draft.put("sort", k)
                rebuildChips()
            }, chipLp(a))
        }
        chipsHost.addView(a.pillScroller(sortRow), lp(top = a.dp(6), bottom = a.dp(10)))

        if (sel != null) {
            chipsHost.addView(a.label("Timeframe (live AO3 filter)", 12.5f, p.muted, bold = true))
            val tfRow = a.row()
            val curTf = draft.optString("timeframe")
            TIMEFRAMES.forEach { (k, label) ->
                tfRow.addView(chip(a, label, curTf == k) {
                    draft.put("timeframe", k)
                    rebuildChips()
                }, chipLp(a))
            }
            chipsHost.addView(a.pillScroller(tfRow), lp(top = a.dp(6), bottom = a.dp(10)))
        }

        chipsHost.addView(a.label("Completion", 12.5f, p.muted, bold = true))
        val compIdx = when (draft.optString("complete", "any")) { "only" -> 1; "exclude" -> 2; else -> 0 }
        chipsHost.addView(a.segmented(listOf("Any", "Complete", "In progress"), compIdx) { idx ->
            draft.put("complete", listOf("any", "only", "exclude")[idx])
            rebuildChips()
        }, lp(top = a.dp(6), bottom = a.dp(10)))

        chipsHost.addView(a.label("Rating", 12.5f, p.muted, bold = true))
        val rRow = a.row()
        val curRating = if (!draft.isNull("rating")) draft.optString("rating") else null
        RATINGS.forEach { (k, label) ->
            rRow.addView(chip(a, label, curRating == k) {
                draft.put("rating", k ?: JSONObject.NULL)
                rebuildChips()
            }, chipLp(a))
        }
        chipsHost.addView(a.pillScroller(rRow), lp(top = a.dp(6), bottom = a.dp(10)))

        chipsHost.addView(a.label("Word count", 12.5f, p.muted, bold = true))
        val wpRow = a.row()
        val curWMin = if (!draft.isNull("words_min")) draft.optLong("words_min") else null
        val curWMax = if (!draft.isNull("words_max")) draft.optLong("words_max") else null
        WORD_PRESETS.forEach { (label, minV, maxV) ->
            val selected = curWMin == minV && curWMax == maxV
            wpRow.addView(chip(a, label, selected) {
                draft.put("words_min", if (selected || minV == null) JSONObject.NULL else minV)
                draft.put("words_max", if (selected || maxV == null) JSONObject.NULL else maxV)
                wMinInput.setText(if (selected || minV == null) "" else minV.toString())
                wMaxInput.setText(if (selected || maxV == null) "" else maxV.toString())
                rebuildChips()
            }, chipLp(a))
        }
        chipsHost.addView(a.pillScroller(wpRow), lp(top = a.dp(6), bottom = a.dp(6)))

        chipsHost.addView(a.label("Minimum kudos", 12.5f, p.muted, bold = true))
        val kRow = a.row()
        val curKMin = if (!draft.isNull("kudos_min")) draft.optLong("kudos_min") else null
        KUDOS_PRESETS.forEach { (minV, label) ->
            val selected = curKMin == minV
            kRow.addView(chip(a, label, selected) {
                draft.put("kudos_min", if (selected) JSONObject.NULL else minV)
                kMinInput.setText(if (selected) "" else minV.toString())
                rebuildChips()
            }, chipLp(a))
        }
        chipsHost.addView(a.pillScroller(kRow), lp(top = a.dp(6), bottom = a.dp(6)))
    }

    rebuildChips()
    val wInputs = a.row()
    wInputs.addView(wMinInput, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(8) })
    wInputs.addView(wMaxInput, LinearLayout.LayoutParams(0, -2, 1f))
    col.addView(a.label("Custom word range", 12f, p.muted), lp(bottom = a.dp(4)))
    col.addView(wInputs, lp(bottom = a.dp(10)))
    col.addView(a.label("Custom minimum kudos", 12f, p.muted), lp(bottom = a.dp(4)))
    col.addView(kMinInput, lp(bottom = a.dp(10)))
    col.addView(a.label("Include tags (comma-separated)", 12.5f, p.muted, bold = true), lp(bottom = a.dp(4)))
    col.addView(incInput, lp(bottom = a.dp(10)))
    col.addView(a.label("Exclude tags (comma-separated)", 12.5f, p.muted, bold = true), lp(bottom = a.dp(4)))
    col.addView(excInput, lp(bottom = a.dp(10)))
    col.addView(a.label("Language code", 12.5f, p.muted, bold = true), lp(bottom = a.dp(4)))
    col.addView(langInput, lp(bottom = a.dp(8)))
    col.addView(a.button("Reset to defaults", Kind.Ghost) {
        resetFeedFilter(draft)
        unreadSwitch.isChecked = false
        wMinInput.setText("")
        wMaxInput.setText("")
        kMinInput.setText("")
        incInput.setText("")
        excInput.setText("")
        langInput.setText("")
        rebuildChips()
    })

    val scroller = ScrollView(a).apply { addView(col) }
    val host = FrameLayout(a)
    host.addView(scroller, LinearLayout.LayoutParams(-1, (a.resources.displayMetrics.heightPixels * 0.56f).toInt().coerceAtLeast(a.dp(240))))
    a.dialog(
        "Filter & sort${if (sel != null) " · ${sel.getString("name")}" else ""}",
        if (sel != null) "Sorting & filtering pulls matching works live from AO3 when a single feed is selected." else "Sorts & filters your cached timeline locally. Pick a single author/tag chip to query AO3 live.",
        host,
        ok = "Apply",
        cancel = "Cancel",
    ) {
        val wm = wMinInput.text.toString().trim().toLongOrNull()
        val wx = wMaxInput.text.toString().trim().toLongOrNull()
        val km = kMinInput.text.toString().trim().toLongOrNull()
        draft.put("words_min", wm ?: JSONObject.NULL)
        draft.put("words_max", wx ?: JSONObject.NULL)
        draft.put("kudos_min", km ?: JSONObject.NULL)
        draft.put("include_tags", incInput.text.toString().trim())
        draft.put("exclude_tags", excInput.text.toString().trim())
        draft.put("language", langInput.text.toString().trim())
        st.feedFilter = draft
        st.filteredKey = ""
        st.filteredWorks.clear()
        st.scroll = 0
        if (sel != null && feedFilterHasServer(st.feedFilter)) loadFilteredFeed(a, sel, 1)
        else a.rebuild()
        true
    }
}

private fun savedSearchesView(a: MainActivity, box: LinearLayout) {
    val p = Settings.pal
    val saved = runCatching { Core.arr("saved_searches.list").objects() }.getOrDefault(emptyList())
    val actions = a.row().apply { setPadding(a.dp(16), 0, a.dp(16), a.dp(8)) }
    actions.addView(a.button("New in Search", Kind.Primary, R.drawable.ic_search) {
        a.catalogs.switch(0)
        a.search.filtersOpen = true
        a.show(MainActivity.SEARCH)
    })
    box.addView(actions)

    if (saved.isEmpty()) {
        val c = a.card()
        c.addView(a.label("No saved search presets yet", 15f, p.text, bold = true))
        c.addView(a.label("Save any AO3 search query & filter combination (or a filtered Following feed) to run it with one tap later. Saved presets sync across your devices.", 13.5f, p.muted), lp(top = a.dp(6)))
        box.addView(c, lp(top = a.dp(8)).apply { leftMargin = a.dp(16); rightMargin = a.dp(16) })
        return
    }

    val list = listView(a)
    list.adapter = adapter({ saved }) { ss ->
        val card = a.card()
        val q = ss.optJSONObject("query") ?: JSONObject()
        val top = a.row()
        top.addView(a.label(ss.getString("name"), 16.5f, p.text, bold = true, lines = 2).apply {
            setOnClickListener { runSavedSearch(a, ss) }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(a.iconButton(R.drawable.ic_delete, p.muted, "Delete preset") {
            Core.req("saved_searches.delete", json("id" to ss.getString("id")))
            a.toast("Deleted “${ss.getString("name")}”")
            a.rebuild()
        })
        card.addView(top)

        val summaryParts = mutableListOf<String>()
        q.optString("query").takeIf { it.isNotBlank() }?.let { summaryParts += "“$it”" }
        q.optString("creators").takeIf { it.isNotBlank() }?.let { summaryParts += "by $it" }
        q.optString("fandoms").takeIf { it.isNotBlank() }?.let { summaryParts += it }
        q.optString("tags").takeIf { it.isNotBlank() }?.let { summaryParts += it }
        q.optString("excluded_tags").takeIf { it.isNotBlank() }?.let { summaryParts += "− $it" }
        val sortLabel = FEED_SORTS.firstOrNull { it.first == q.optString("sort") }?.second
            ?: SORTS.firstOrNull { it.first == q.optString("sort") }?.second
        if (sortLabel != null) summaryParts += "Sort: $sortLabel"
        val extras = activeFilters(q).map { it.label }
        summaryParts += extras
        if (summaryParts.isNotEmpty()) {
            card.addView(a.label(summaryParts.joinToString("  ·  "), 12.5f, p.muted, lines = 3), lp(top = a.dp(4)))
        }

        val btnRow = a.row()
        btnRow.addView(a.button("Run search", Kind.Tonal, R.drawable.ic_search) { runSavedSearch(a, ss) })
        card.addView(btnRow, lp(top = a.dp(10)))
        card
    }
    box.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
}

private fun ago(ts: Long): String {
    val m = (System.currentTimeMillis() / 1000 - ts) / 60
    return when {
        m < 1 -> "just now"
        m < 60 -> "$m min ago"
        m < 60 * 24 -> "${m / 60} h ago"
        else -> "${m / 60 / 24} d ago"
    }
}

/** The site a story is on, from its address. */
private fun storySite(url: String): String = when {
    "spacebattles" in url -> "SpaceBattles"
    "sufficientvelocity" in url -> "Sufficient Velocity"
    else -> "Royal Road"
}

/** "+ name" chips from the user's library; tapping one follows it (nothing is followed otherwise). */
private fun suggestionChips(a: MainActivity, kind: String, onPick: (String) -> Unit): View? {
    if (kind !in AO3_KINDS) return null
    val names = runCatching { Core.arr("follows.suggest", json("kind" to kind)).strings() }.getOrDefault(emptyList())
    if (names.isEmpty()) return null
    val box = a.column()
    box.addView(a.label("From your library — tap to follow", 12.5f, Settings.pal.muted, bold = true), lp(bottom = a.dp(6)))
    val row = a.row()
    names.forEach { n -> row.addView(chip(a, "+ $n", false) { onPick(n) }, chipLp(a)) }
    box.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(row) })
    return box
}

/** Shelves worth following, as "+ name" chips. */
private fun shelfChips(a: MainActivity, onPick: () -> Unit): View? {
    val shelves = runCatching { Core.arr("follows.shelves").objects() }.getOrDefault(emptyList())
    if (shelves.isEmpty()) return null
    val box = a.column()
    box.addView(a.label("Shelves to follow — tap one", 12.5f, Settings.pal.muted, bold = true), lp(bottom = a.dp(6)))
    val row = a.row()
    shelves.forEach { sh ->
        row.addView(chip(a, "+ " + sh.getString("name"), false) {
            onPick()
            followShelf(a, sh.getString("name"), sh.getString("link"), sh.getString("source"))
        }, chipLp(a))
    }
    box.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(row) })
    return box
}

/** Follows a catalogue's shelf and loads it. */
fun followShelf(a: MainActivity, name: String, link: String, source: String) {
    val added = try {
        Core.obj("follows.shelf", json("name" to name, "link" to link, "source" to source))
    } catch (e: CoreError) {
        return a.toast(e.message ?: "Couldn't follow that")
    }
    a.toast("Following ${added.getString("name")}")
    a.following.kind = "shelf"
    a.following.selected = null
    checkFollows(a, json("id" to added.getString("id")))
}

/** Follows a story from a link; a forum story is saved to the library first. */
fun followStory(a: MainActivity, url: String) {
    val st = a.following
    st.kind = "story"
    st.selected = null
    st.storyBusy = true
    st.storyError = null
    if (a.currentTab == MainActivity.FOLLOWING) a.rebuild()
    a.toast("Following the story…")
    Core.background("follows.story", json("url" to url), slow = true) { r ->
        st.storyBusy = false
        r.onSuccess {
            val o = it as JSONObject
            a.toast(if (o.getBoolean("saved")) "Following “${o.getString("name")}”: it's in your library" else "Following “${o.getString("name")}”")
        }.onFailure {
            st.storyError = it.message
            a.toast(it.message ?: "Couldn't follow that story")
        }
        if (a.currentTab == MainActivity.FOLLOWING) a.rebuild() else a.refreshNav()
    }
}

/** A followed story, or a book on a followed shelf. */
private fun itemCard(a: MainActivity, w: JSONObject, mark: String, from: List<String>): View {
    val p = Settings.pal
    val id = w.getString("id")
    val title = w.getString("title")
    val link = w.getJSONObject("link")
    val kind = link.getString("kind")
    val card = a.card()
    val getting = a.catalogs.getting

    fun get(href: String, mime: String, catalog: String) {
        getting[id] = "busy"
        a.rebuild()
        Core.background("follows.get", json("href" to href, "mime" to mime, "catalog" to catalog, "title" to title), slow = mime == STORY_MIME) { r ->
            r.onSuccess {
                getting[id] = "done:" + (it as JSONObject).getString("id")
                a.toast("Saved “$title” to your library")
            }.onFailure {
                getting[id] = "failed:${it.message}"
                a.toast(it.message ?: "Couldn't get it")
            }
            if (a.currentTab == MainActivity.FOLLOWING) a.rebuild()
        }
    }

    // What the button does: read the saved story, get the book, or open the chapter online.
    val state = getting[id]
    val action: Pair<String, () -> Unit>? = when (kind) {
        "story" -> when {
            w.optBoolean("in_library") || state?.startsWith("done:") == true -> "Read" to { a.openWork(id) }
            state == "busy" -> null
            else -> (if (state != null) "Try again" else "Get") to { get(link.getString("url"), STORY_MIME, "") }
        }
        "book" -> when {
            state?.startsWith("done:") == true -> "Read" to { a.openWork(state.removePrefix("done:")) }
            state == "busy" -> null
            else -> (if (state != null) "Try again" else "Get") to { get(link.getString("href"), link.getString("mime"), link.getString("catalog")) }
        }
        else -> "Read on Royal Road" to {
            Core.req("follows.read", json("work" to id))
            openUrl(a, link.getString("url"))
            a.rebuild()
        }
    }

    val top = a.row()
    if (mark.isNotEmpty()) top.addView(a.markBadge(mark), lp(-2).apply { rightMargin = a.dp(8) })
    top.addView(a.label(title, 17f, p.text, bold = true, lines = 2).apply { action?.let { (_, go) -> setOnClickListener { go() } } },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    card.addView(top)
    val authors = w.getJSONArray("authors").strings().joinToString(", ")
    val by = listOfNotNull(authors.takeIf { it.isNotEmpty() }?.let { "by $it" }, if (kind == "book") null else storySite(link.getString("url"))).joinToString("  ·  ")
    if (by.isNotEmpty()) card.addView(a.label(by, 13f, p.muted, lines = 1), lp(top = a.dp(2)))
    val summary = w.optString("summary").split(Regex("\\s+")).joinToString(" ").trim()
    if (summary.isNotEmpty()) card.addView(a.label(summary, 13.5f, alpha(p.text, 0.85f), lines = 3).apply { setLineSpacing(0f, 1.15f) }, lp(top = a.dp(6)))
    val stats = mutableListOf<String>()
    if (kind == "story" && w.optInt("chapters") > 0) stats += "${w.getInt("chapters")} chapters"
    if (w.optString("updated").isNotEmpty()) stats += w.getString("updated")
    if (stats.isNotEmpty()) card.addView(a.label(stats.joinToString("  ·  ") { it.replace(' ', ' ') }, 12f, p.muted), lp(top = a.dp(8)))
    if (from.isNotEmpty()) card.addView(a.label("From " + from.joinToString(", "), 12f, alpha(p.text, 0.7f), lines = 1), lp(top = a.dp(4)))

    val actions = a.row()
    if (action != null) {
        val icon = if (action.first == "Read") R.drawable.ic_book else if (kind == "web") R.drawable.ic_globe else R.drawable.ic_download
        actions.addView(a.button(action.first, Kind.Tonal, icon) { action.second() })
    } else actions.addView(a.label("Getting…", 13.5f, p.muted))
    card.addView(actions, lp(top = a.dp(12)))
    return card
}

fun followingScreen(a: MainActivity): View {
    val p = Settings.pal
    val st = a.following
    val info = Core.obj("follows")
    val all = info.getJSONArray("follows").objects()
    val byKind = info.getJSONObject("unread_by_kind")
    val savedList = runCatching { Core.arr("saved_searches.list").objects() }.getOrDefault(emptyList())
    val hasCollections = all.any { it.getString("kind") == "collection" }
    if (!st.kindPicked) {
        st.kindPicked = true
        if (byKind.optInt(st.kind) == 0 && all.none { it.getString("kind") == st.kind }) {
            val pick = KINDS.firstOrNull { (k, _) -> k != "saved" && byKind.optInt(k) > 0 }?.first
                ?: KINDS.firstOrNull { (k, _) -> k != "saved" && all.any { it.getString("kind") == k } }?.first
            if (pick != null) st.kind = pick
        }
    }
    if (st.kind == "collection" && !hasCollections) st.kind = "story"
    if (st.kind != "saved" && byKind.optInt(st.kind) > 0) st.visitedKinds += st.kind
    val follows = all.filter { it.getString("kind") == st.kind }
    if (st.selected != null && follows.none { it.getString("id") == st.selected }) st.selected = null
    val scope = if (st.selected != null) json("id" to st.selected) else json("kind" to st.kind)
    val plural = KINDS.first { it.first == st.kind }.second.lowercase()

    val box = a.column()
    box.addView(a.header("Following"))

    // Stories | Authors | Tags | Saved | Shelves (| Collections, once any are followed)
    val kinds = KINDS.filter { it.first != "collection" || hasCollections }
    val tabs = a.row().apply { setPadding(a.dp(16), 0, a.dp(16), 0) }
    kinds.forEach { (k, label) ->
        val badge = if (k == "saved") savedList.size else byKind.optInt(k)
        tabs.addView(a.countChip(label, badge, k == st.kind, new = k != "saved") {
            if (k != st.kind) {
                st.kind = k
                st.kindPicked = true
                st.selected = null; st.more.clear(); st.morePage = 1; st.moreNext = true; st.filteredWorks.clear(); st.filteredKey = ""; st.scroll = 0
                a.rebuild()
            }
        }, chipLp(a))
    }
    box.addView(a.pillScroller(tabs), lp(bottom = a.dp(10)))

    if (st.kind == "saved") {
        savedSearchesView(a, box)
        return box
    }

    val actions = a.row().apply { setPadding(a.dp(16), 0, a.dp(16), 0) }
    actions.addView(a.button("Follow", Kind.Primary, R.drawable.ic_add) { addFollowDialog(a) })
    if (follows.isNotEmpty()) {
        actions.addView(a.button(if (st.checking) "Checking…" else "Refresh") { if (!st.checking) checkFollows(a, scope) }, lp(-2).apply { leftMargin = a.dp(8) })
    }
    val scopedUnread = if (st.selected != null) follows.first { it.getString("id") == st.selected }.getInt("unread") else byKind.optInt(st.kind)
    if (scopedUnread > 0) actions.addView(a.button("Mark read", Kind.Ghost) {
        Core.req("follows.read", scope)
        a.rebuild()
    }, lp(-2).apply { leftMargin = a.dp(4) })
    box.addView(actions)

    // Check feeds that haven't been checked (or tried) for a while. A failed check counts as
    // tried, so a site that's down isn't asked again and again.
    if (!st.checking && all.any { it.optBoolean("stale") }) box.post { if (!st.checking) checkFollows(a, json("stale" to true)) }

    if (st.kind == "story" && (st.storyBusy || st.storyError != null)) {
        val status = FrameLayout(a).apply { setPadding(a.dp(16), a.dp(10), a.dp(16), 0) }
        status.addView(if (st.storyBusy) spinnerRow(a, "Saving the story to your library… long stories take a little while.") else errorCard(a, "Couldn't follow the story", st.storyError!!))
        box.addView(status, lp())
    }

    if (follows.isEmpty()) {
        val c = a.card()
        c.addView(a.label("No $plural followed yet", 15f, p.text, bold = true))
        val text = when (st.kind) {
            "story" -> "Follow a story to get its new chapters. Stories from SpaceBattles and Sufficient Velocity are saved to your library and kept up to date; Royal Road's new chapters open in your browser. Tap Follow and paste a link."
            "author" -> "Follow AO3 users to see their new works and updates here. Tap Follow, or use ⋮ on any search result."
            "tag" -> "Follow any AO3 tag: a fandom, a character, or a relationship such as Hermione Granger/Harry Potter. Tap Follow, or use ⋮ on any search result."
            "shelf" -> "Follow a catalogue's shelf to see the books added to it, like Project Gutenberg's latest or a forum's newest stories. Open any shelf in Browse and tap Follow."
            else -> "Follow an AO3 collection (a challenge, fest or community) by its name or link."
        }
        c.addView(a.label(text, 13.5f, p.muted), lp(top = a.dp(6)))
        val chips = if (st.kind == "shelf") shelfChips(a) {} else suggestionChips(a, st.kind) { follow(a, st.kind, it) }
        chips?.let { c.addView(it, lp(top = a.dp(14))) }
        box.addView(c, lp(top = a.dp(14)).apply { leftMargin = a.dp(16); rightMargin = a.dp(16) })
        return box
    }

    val chips = a.row().apply { setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(6)) }
    val tabUnread = byKind.optInt(st.kind)
    chips.addView(a.countChip("All $plural", tabUnread, st.selected == null, new = true) {
        st.selected = null; st.more.clear(); st.filteredWorks.clear(); st.filteredKey = ""; st.scroll = 0; a.rebuild()
    }, chipLp(a))
    for (f in follows) {
        val id = f.getString("id")
        val n = f.getInt("unread")
        chips.addView(a.countChip(f.getString("name"), n, id == st.selected, new = true) {
            st.selected = id; st.more.clear(); st.morePage = 1; st.moreNext = true; st.filteredWorks.clear(); st.filteredKey = ""; st.scroll = 0
            a.rebuild()
        }, chipLp(a))
    }
    box.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(chips) }, lp())

    val sel = follows.firstOrNull { it.getString("id") == st.selected }
    val activeFiltersN = feedFilterActiveCount(st.feedFilter)
    if (st.kind in AO3_KINDS) {
        val quickRow = a.row().apply { setPadding(a.dp(16), a.dp(2), a.dp(16), a.dp(6)) }
        val curSort = st.feedFilter.optString("sort", "updated")
        for ((sk, slabel) in listOf("updated" to "Latest", "kudos" to "Kudos", "hits" to "Hits", "bookmarks" to "Bookmarks", "words" to "Words")) {
            quickRow.addView(chip(a, slabel, curSort == sk) {
                st.feedFilter.put("sort", sk)
                st.filteredKey = ""
                st.filteredWorks.clear()
                st.scroll = 0
                if (sel != null && feedFilterHasServer(st.feedFilter)) loadFilteredFeed(a, sel, 1)
                else a.rebuild()
            }, chipLp(a))
        }
        if (sel != null) {
            val curTf = st.feedFilter.optString("timeframe")
            for ((tk, tlabel) in TIMEFRAMES.drop(1)) {
                quickRow.addView(chip(a, tlabel.removePrefix("Last "), curTf == tk) {
                    st.feedFilter.put("timeframe", if (curTf == tk) "" else tk)
                    st.filteredKey = ""
                    st.filteredWorks.clear()
                    st.scroll = 0
                    if (feedFilterHasServer(st.feedFilter)) loadFilteredFeed(a, sel, 1) else a.rebuild()
                }, chipLp(a))
            }
        }
        box.addView(a.pillScroller(quickRow), lp())

        val filterBar = a.row().apply { setPadding(a.dp(16), a.dp(2), a.dp(16), a.dp(6)) }
        filterBar.addView(a.button(
            if (activeFiltersN > 0) "All filters ($activeFiltersN)" else "All filters",
            if (activeFiltersN > 0) Kind.Tonal else Kind.Secondary,
            R.drawable.ic_tune,
        ) { openFeedFilterDialog(a, sel) }, chipLp(a))
        val compOnly = st.feedFilter.optString("complete", "any") == "only"
        filterBar.addView(chip(a, "Complete", compOnly) {
            st.feedFilter.put("complete", if (compOnly) "any" else "only")
            st.filteredKey = ""
            st.filteredWorks.clear()
            st.scroll = 0
            if (sel != null && feedFilterHasServer(st.feedFilter)) loadFilteredFeed(a, sel, 1) else a.rebuild()
        }, chipLp(a))
        val unreadOnly = st.feedFilter.optBoolean("unread_only")
        filterBar.addView(chip(a, "Unread", unreadOnly) {
            st.feedFilter.put("unread_only", !unreadOnly)
            st.scroll = 0
            a.rebuild()
        }, chipLp(a))
        if (activeFiltersN > 0) {
            if (sel != null) {
                filterBar.addView(a.button("Save preset", Kind.Ghost, R.drawable.ic_bookmark) {
                    saveSearchPresetDialog(a, feedFilterToSearchQuery(st.feedFilter, sel))
                }, chipLp(a))
            }
            filterBar.addView(a.button("Reset", Kind.Ghost) {
                resetFeedFilter(st.feedFilter)
                st.filteredWorks.clear()
                st.filteredKey = ""
                st.scroll = 0
                a.rebuild()
            }, chipLp(a))
        }
        box.addView(a.pillScroller(filterBar), lp())
    }

    val list = listView(a)
    val header = a.column()
    if (sel != null) {
        val c = a.row().apply { setPadding(a.dp(4), 0, 0, a.dp(8)) }
        val t = a.column()
        t.addView(a.label(sel.getString("name"), 14f, p.text, bold = true, lines = 2))
        val sub = mutableListOf<String>()
        if (!sel.isNull("total")) sub += "${thousands(sel.getLong("total"))} works"
        sub += if (sel.isNull("checked")) "not checked yet" else "checked ${ago(sel.getLong("checked"))}"
        t.addView(a.label(sub.joinToString("  ·  "), 12.5f, p.muted))
        c.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        lateinit var more: View
        more = a.iconButton(R.drawable.ic_more, p.text, "More") {
            val m = a.popupMenu(more)
            // A shelf is a catalogue's feed: nothing to open in a browser.
            val open = when (st.kind) {
                "shelf" -> null
                "story" -> "Open on ${storySite(sel.getString("url"))}"
                else -> "Open on AO3"
            }
            if (open != null) m.menu.add(0, 0, 0, open)
            m.menu.add(0, 1, 1, "Unfollow")
            m.setOnMenuItemClickListener {
                if (it.itemId == 0) openUrl(a, sel.getString("url"))
                else a.dialog("Unfollow ${sel.getString("name")}?", "It leaves your Following list. Anything saved to your library stays.", ok = "Unfollow", okKind = Kind.Danger) {
                    unfollow(a, sel.getString("id"), sel.getString("name"))
                    true
                }
                true
            }
            m.show()
        }
        c.addView(more)
        header.addView(c)
        if (!sel.isNull("error")) header.addView(errorCard(a, "Couldn't check this feed", sel.getString("error")), lp(bottom = a.dp(8)))
    }
    // Only this tab's feeds' problems: AO3 being down doesn't belong under Stories.
    val tabError = follows.firstOrNull { !it.isNull("error") }?.let { "${it.getString("name")}: ${it.getString("error")}" }
    val useServerFiltered = sel != null && st.kind in AO3_KINDS && feedFilterHasServer(st.feedFilter)
    if (useServerFiltered) {
        val wantKey = "${sel!!.getString("id")}|${st.feedFilter}"
        if (st.filteredKey != wantKey && !st.filteredBusy) {
            box.post { if (a.currentTab == MainActivity.FOLLOWING) loadFilteredFeed(a, sel, 1) }
        }
    }

    val rawItems: List<JSONObject> = if (useServerFiltered) {
        if (st.filteredBusy && st.filteredWorks.isEmpty()) header.addView(spinnerRow(a, "Filtering ${sel!!.getString("name")} on AO3…"))
        else st.filteredError?.let { header.addView(errorCard(a, "Couldn't filter this feed", it), lp(bottom = a.dp(8))) }
        val kMin = if (!st.feedFilter.isNull("kudos_min")) st.feedFilter.optLong("kudos_min", -1L) else -1L
        val unreadOnly = st.feedFilter.optBoolean("unread_only")
        st.filteredWorks.filter { w ->
            (!unreadOnly || !w.optBoolean("in_library")) && (kMin < 0 || w.optLong("kudos") >= kMin)
        }
    } else {
        if (st.checking) header.addView(spinnerRow(a, "Checking for new works…"))
        else if (tabError != null && sel == null) header.addView(errorCard(a, "Couldn't check every feed", tabError), lp(bottom = a.dp(8)))
        val timeline = Core.arr("follows.timeline", scope).objects()
        val combined = timeline + st.more.filter { m -> timeline.none { it.getString("id") == m.getString("id") } }
        if (st.kind in AO3_KINDS && activeFiltersN > 0) applyLocalFeedFilters(combined, st.feedFilter) else combined
    }

    val mutes = runCatching { Core.obj("mutes.get") }.getOrDefault(JSONObject())
    val hiddenCount = rawItems.count { muteReason(it, mutes) != null }
    val items = if (st.showMuted) rawItems else rawItems.filter { muteReason(it, mutes) == null }

    val empty = when {
        useServerFiltered -> "No works match those filters on AO3."
        st.kind == "story" -> "Nothing yet. Tap Refresh to look for new chapters."
        st.kind == "shelf" -> "Nothing yet. Tap Refresh to load the shelf's newest books."
        activeFiltersN > 0 -> "No cached works match those filters."
        else -> "No works yet. Tap Refresh to load the newest works from AO3."
    }
    if (items.isEmpty() && !st.checking && !(useServerFiltered && st.filteredBusy)) {
        header.addView(a.label(empty, 14f, p.muted).apply { setPadding(a.dp(4), a.dp(16), a.dp(4), 0) })
    }
    if (hiddenCount > 0) {
        header.addView(muteSummaryBar(a, hiddenCount, st.showMuted) {
            st.showMuted = !st.showMuted
            a.rebuild()
        }, lp(top = a.dp(6), bottom = a.dp(8)))
    }
    list.addHeaderView(header, null, false)

    if (useServerFiltered && sel != null && (st.filteredNext || (st.filteredBusy && st.filteredWorks.isNotEmpty()))) {
        val footer = FrameLayout(a).apply { setPadding(0, a.dp(4), 0, a.dp(8)) }
        if (st.filteredBusy) footer.addView(spinnerRow(a, "Loading more filtered works…")) else footer.addView(a.button("Load more filtered") {
            st.scroll = list.firstVisiblePosition
            loadFilteredFeed(a, sel, st.filteredPage + 1)
        }, frame(-1, -2))
        list.addFooterView(footer, null, false)
    } else if (!useServerFiltered && sel != null && st.kind in AO3_KINDS && rawItems.isNotEmpty() && st.moreNext) {
        val footer = FrameLayout(a).apply { setPadding(0, a.dp(4), 0, a.dp(8)) }
        if (st.moreBusy) footer.addView(spinnerRow(a, "Loading older works…")) else footer.addView(a.button("Load older works") {
            st.moreBusy = true
            st.scroll = list.firstVisiblePosition
            a.rebuild()
            Core.background("ao3.feed", json("kind" to sel.getString("kind"), "name" to sel.getString("name"), "page" to st.morePage + 1)) { r ->
                st.moreBusy = false
                r.onSuccess {
                    val o = it as JSONObject
                    st.more += o.getJSONArray("works").objects()
                    st.morePage += 1
                    st.moreNext = o.getBoolean("has_next")
                }.onFailure { a.toast(it.message ?: "Couldn't load more") }
                if (a.currentTab == MainActivity.FOLLOWING) a.rebuild()
            }
        }, frame(-1, -2))
        list.addFooterView(footer, null, false)
    }
    val followed = followedKeys()
    list.adapter = adapter({ items }) { w ->
        val fromNames = if (st.selected == null && st.kind != "story") w.optJSONArray("from")?.strings() ?: emptyList() else emptyList()
        if (w.isNull("link")) blurbCard(a, w, followed, mark = w.optString("mark"), from = fromNames)
        else itemCard(a, w, w.optString("mark"), fromNames)
    }
    list.setSelection(st.scroll)
    list.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
        override fun onScrollStateChanged(v: android.widget.AbsListView?, s: Int) {}
        override fun onScroll(v: android.widget.AbsListView?, first: Int, visible: Int, total: Int) { st.scroll = first }
    })
    box.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
    return box
}

private fun addFollowDialog(a: MainActivity) {
    val p = Settings.pal
    when (a.following.kind) {
        "story" -> {
            val input = a.input("https://…").apply { inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI; typeface = Settings.face() }
            val col = a.column()
            col.addView(input)
            col.addView(a.label("SpaceBattles and Sufficient Velocity stories are saved to your library and kept up to date. Royal Road asks for a browser check, so its new chapters open in your browser.", 12.5f, p.muted), lp(top = a.dp(8)))
            a.dialog("Follow a story", "Paste a link to a story on SpaceBattles, Sufficient Velocity or Royal Road.", col, ok = "Follow") {
                val url = input.text.toString().trim()
                if (url.isNotEmpty()) followStory(a, url)
                true
            }
        }
        "shelf" -> {
            lateinit var dialog: android.app.Dialog
            val chips = shelfChips(a) { dialog.dismiss() }
            dialog = a.dialog("Follow a shelf", "Open any shelf in Browse and tap Follow, or pick one here.", chips, cancel = "Close")
        }
        else -> {
            val ao3 = KINDS.filter { it.first in AO3_KINDS }
            val hints = mapOf(
                "author" to "AO3 user name, or a link to their page",
                "tag" to "Fandom, ship or tag, e.g. Hermione Granger/Harry Potter",
                "collection" to "Collection name, or a link to it",
            )
            var kind = ao3.indexOfFirst { it.first == a.following.kind }.coerceAtLeast(0)
            val col = a.column()
            val input = a.input(hints.getValue(ao3[kind].first))
            val seg = FrameLayout(a)
            val suggestions = FrameLayout(a)
            lateinit var dialog: android.app.Dialog
            fun fill() {
                seg.removeAllViews()
                seg.addView(a.segmented(ao3.map { it.second }, kind) { i -> kind = i; input.hint = hints.getValue(ao3[i].first); fill() })
                suggestions.removeAllViews()
                suggestionChips(a, ao3[kind].first) { name -> dialog.dismiss(); follow(a, ao3[kind].first, name) }?.let { suggestions.addView(it) }
            }
            col.addView(seg)
            col.addView(input, lp(top = a.dp(12)))
            col.addView(a.label("Tag names must match AO3's exactly. A link copied from AO3 always works.", 12.5f, p.muted), lp(top = a.dp(8)))
            col.addView(suggestions, lp(top = a.dp(12)))
            fill()
            dialog = a.dialog("Follow on AO3", body = col, ok = "Follow") {
                val name = input.text.toString().trim()
                // A story link pasted here still follows the story.
                if (name.contains("spacebattles.com/") || name.contains("sufficientvelocity.com/") || name.contains("royalroad.com/")) followStory(a, name)
                else if (name.isNotEmpty()) follow(a, ao3[kind].first, name)
                true
            }
        }
    }
}
