package org.ao3reader

import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

private object HistoryUi {
    var filter = 0 // 0=Recent, 1=In progress, 2=Completed, 3=Kudosed, 4=Notes
}

fun historyScreen(a: MainActivity, col: LinearLayout) {
    val p = Settings.pal
    val data = runCatching { Core.obj("history.get") }.getOrElse {
        col.addView(a.notice("Couldn't load history", it.message ?: "Error"))
        return
    }
    val stats = data.getJSONObject("stats")
    val items = data.getJSONArray("items").objects()
    val kudosedCount = stats.optInt("kudosed_works", 0)

    // ---- Reading Stats Card ----
    val stCard = a.card()
    stCard.addView(a.label("Reading statistics", 16f, p.text, bold = true), lp(bottom = a.dp(10)))

    val row1 = a.row()
    fun statTile(value: String, label: String): LinearLayout = a.column().apply {
        background = rounded(p.bg, a.dpf(10), p.border, a.dp(1))
        setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10))
        addView(a.label(value, 18f, p.accentText, bold = true))
        addView(a.label(label, 11.5f, p.muted))
    }
    row1.addView(statTile(thousands(stats.optLong("total_works")), "Works in library"),
        LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(8) })
    row1.addView(statTile(thousands(stats.optLong("completed_works")), "Completed"),
        LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(8) })
    row1.addView(statTile(thousands(kudosedCount.toLong()), "Kudosed"),
        LinearLayout.LayoutParams(0, -2, 1f))
    stCard.addView(row1, lp(bottom = a.dp(8)))

    val wordsRead = stats.optLong("total_words_read")
    val bms = stats.optLong("total_bookmarks")
    val hls = stats.optLong("total_highlights")
    stCard.addView(
        a.label(
            "${thousands(wordsRead)} words read  ·  ${stats.optInt("in_progress_works")} in progress  ·  $bms bookmarks  ·  $hls highlights",
            12.5f, p.muted,
        ),
        lp(bottom = a.dp(6)),
    )

    fun topChips(heading: String, kind: String, arrKey: String) {
        val arr = stats.optJSONArray(arrKey)?.objects().orEmpty()
        if (arr.isEmpty()) return
        stCard.addView(a.label(heading, 12f, p.muted, bold = true), lp(top = a.dp(8), bottom = a.dp(6)))
        val r = a.row()
        for (item in arr) {
            val name = item.optString("name")
            val cnt = item.optInt("count")
            r.addView(a.countChip(name, cnt, false) { searchForTag(a, kind, name) },
                lp(-2).apply { rightMargin = a.dp(8) })
        }
        stCard.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(r) })
    }
    topChips("Top fandoms", "fandom", "top_fandoms")
    topChips("Top ships", "relationship", "top_relationships")
    topChips("Top authors", "author", "top_authors")
    col.addView(stCard, lp(top = a.dp(4), bottom = a.dp(14)))

    // ---- Filter Chips ----
    val filters = listOf("Recent", "In progress", "Completed", "Kudosed", "With notes")
    val fRow = a.row()
    filters.forEachIndexed { idx, label ->
        val sel = HistoryUi.filter == idx
        fRow.addView(a.label(label, 13f, p.text, bold = sel, lines = 1).apply {
            background = if (sel) rounded(p.selected, a.dpf(16)) else rounded(0, a.dpf(16), p.border, a.dp(1))
            setPadding(a.dp(13), a.dp(7), a.dp(13), a.dp(7))
            setOnClickListener {
                HistoryUi.filter = idx
                a.rebuild()
            }
        }, lp(-2).apply { rightMargin = a.dp(8) })
    }
    col.addView(a.pillScroller(fRow), lp(bottom = a.dp(12)))

    val filtered = items.filter { e ->
        val pct = e.optDouble("percentage", 0.0)
        val completed = e.optBoolean("completed", false)
        val started = e.optInt("chapter", 1) > 1 || pct > 0.0 || e.optDouble("position", 0.0) > 0.0
        val kudosed = e.optBoolean("kudosed", false)
        val notes = e.optString("personal_notes").isNotBlank()
        when (HistoryUi.filter) {
            1 -> !completed && started
            2 -> completed || e.optString("shelf") == "completed"
            3 -> kudosed
            4 -> notes
            else -> true
        }
    }

    if (filtered.isEmpty()) {
        val empty = a.card()
        empty.addView(a.label("No works match this filter yet.", 14f, p.muted).apply { gravity = Gravity.CENTER })
        col.addView(empty, lp(bottom = a.dp(12)))
    } else {
        for (e in filtered) {
            val m = e.getJSONObject("meta")
            val id = m.getString("id")
            val card = a.card()
            val top = a.row()
            top.addView(a.label(m.getString("title"), 15.5f, p.text, bold = true, lines = 2),
                LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(8) })
            if (e.optBoolean("kudosed")) {
                top.addView(a.label("❤ Kudosed", 11.5f, p.romance, bold = true, lines = 1).apply {
                    background = rounded(alpha(p.romance, 0.14f), a.dpf(10))
                    setPadding(a.dp(8), a.dp(3), a.dp(8), a.dp(3))
                })
            }
            card.addView(top)

            val authors = m.getJSONArray("authors").strings().joinToString(", ")
            val fandoms = m.getJSONArray("fandoms").strings().take(2).joinToString(", ")
            val by = listOf(authors, fandoms).filter { it.isNotBlank() }.joinToString("  ·  ")
            if (by.isNotBlank()) card.addView(a.label(by, 12.5f, p.muted, lines = 1), lp(top = a.dp(2)))

            val lastRead = e.optLong("last_read", 0L)
            val pct = e.optDouble("percentage", 0.0)
            val completed = e.optBoolean("completed", false)
            val progStr = when {
                completed -> "Finished"
                pct > 0 -> "Ch ${e.optInt("chapter", 1)}/${m.optInt("chapters", 1)} · ${pct.toInt()}%"
                else -> "Saved"
            }
            val whenStr = if (lastRead > 0L) DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(lastRead * 1000L)) else ""
            card.addView(a.label(listOf(progStr, "${thousands(m.optLong("words"))} words", whenStr).filter { it.isNotBlank() }.joinToString("  ·  "), 12f, p.muted), lp(top = a.dp(6)))

            val note = e.optString("personal_notes").trim()
            if (note.isNotEmpty()) {
                card.addView(a.label("Note: $note", 12.5f, alpha(p.text, 0.85f), lines = 2).apply {
                    background = rounded(p.notesBg, a.dpf(8))
                    setPadding(a.dp(10), a.dp(6), a.dp(10), a.dp(6))
                }, lp(top = a.dp(8)))
            }
            card.setOnClickListener { a.openWork(id) }
            col.addView(card, lp(bottom = a.dp(10)))
        }
    }

    if (items.isNotEmpty()) {
        col.addView(a.button("Clear reading history order", Kind.Ghost) {
            a.dialog("Clear reading history?", "Resets recent reading order cleanly. Your books, progress, highlights, and notes stay in your library.", ok = "Clear", okKind = Kind.Danger) {
                Core.req("history.clear")
                a.toast("Cleared reading history order")
                a.rebuild()
                true
            }
        }, lp(-2, top = a.dp(6)))
    }
}
