package org.ao3reader

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.fonts.FontStyle
import android.graphics.fonts.SystemFonts
import android.net.Uri
import android.os.Build
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

enum class FontSource { BUILTIN, BUNDLED, IMPORTED, SYSTEM }

data class FontOption(
    val id: String,
    val label: String,
    val category: String,
    val source: FontSource,
    val familyVariant: String? = null,
    val customName: String? = null,
    val customPath: String? = null,
    val fontRes: Int = 0,
) {
    val badge: String
        get() = when (source) {
            FontSource.BUILTIN -> "System"
            FontSource.BUNDLED -> category
            FontSource.IMPORTED -> "Imported"
            FontSource.SYSTEM -> "Device"
        }
}

object FontManager {
    private const val SAMPLE = "The quick brown fox — Chapter 1"
    private val cache = HashMap<String, Typeface>()
    private var cachedSystem: List<FontOption>? = null

    val bundledOptions: List<FontOption> = listOf(
        FontOption(
            id = "builtin:SansSerif",
            label = "System Sans",
            category = "System",
            source = FontSource.BUILTIN,
            familyVariant = "SansSerif",
        ),
        FontOption(
            id = "builtin:Serif",
            label = "System Serif",
            category = "System",
            source = FontSource.BUILTIN,
            familyVariant = "Serif",
        ),
        FontOption(
            id = "bundled:Spectral",
            label = "Spectral",
            category = "Book serif",
            source = FontSource.BUNDLED,
            customName = "Spectral",
            fontRes = R.font.spectral,
        ),
        FontOption(
            id = "bundled:Crimson Text",
            label = "Crimson Text",
            category = "Book serif",
            source = FontSource.BUNDLED,
            customName = "Crimson Text",
            fontRes = R.font.crimson_text,
        ),
        FontOption(
            id = "bundled:IBM Plex Serif",
            label = "IBM Plex Serif",
            category = "Book serif",
            source = FontSource.BUNDLED,
            customName = "IBM Plex Serif",
            fontRes = R.font.ibm_plex_serif,
        ),
        FontOption(
            id = "bundled:Atkinson",
            label = "Atkinson Hyperlegible",
            category = "Accessible",
            source = FontSource.BUNDLED,
            familyVariant = "Atkinson",
            fontRes = R.font.atkinson,
        ),
        FontOption(
            id = "bundled:OpenDyslexic",
            label = "OpenDyslexic",
            category = "Accessible",
            source = FontSource.BUNDLED,
            familyVariant = "OpenDyslexic",
            fontRes = R.font.opendyslexic,
        ),
        FontOption(
            id = "bundled:IBM Plex Mono",
            label = "IBM Plex Mono",
            category = "Monospace",
            source = FontSource.BUNDLED,
            customName = "IBM Plex Mono",
            fontRes = R.font.ibm_plex_mono,
        ),
        FontOption(
            id = "builtin:Monospace",
            label = "System Mono",
            category = "Monospace",
            source = FontSource.BUILTIN,
            familyVariant = "Monospace",
        ),
    )

    private val bundledNamesLower = bundledOptions.mapNotNull {
        (it.customName ?: it.label).lowercase()
    }.toSet()

    fun userFontsDir(context: Context): File = File(context.filesDir, "fonts").apply {
        if (!exists()) mkdirs()
    }

    fun importedFonts(context: Context): List<FontOption> {
        val dir = userFontsDir(context)
        val files = dir.listFiles { f ->
            f.isFile && (f.extension.equals("ttf", true) || f.extension.equals("otf", true))
        } ?: return emptyList()
        return files.sortedBy { it.name.lowercase() }.map { f ->
            val label = prettyFontName(f.nameWithoutExtension)
            FontOption(
                id = "imported:${f.name}",
                label = label,
                category = "Imported",
                source = FontSource.IMPORTED,
                customName = label,
                customPath = f.absolutePath,
            )
        }
    }

    fun systemFonts(): List<FontOption> {
        cachedSystem?.let { return it }
        val collected = LinkedHashMap<String, Pair<Int, FontOption>>()

        fun consider(file: File, weight: Int, slantUpright: Boolean) {
            if (!slantUpright || !file.isFile || !file.canRead()) return
            val ext = file.extension.lowercase()
            if (ext != "ttf" && ext != "otf") return
            val rawLower = file.nameWithoutExtension.lowercase()
            if (SKIP_KEYWORDS.any { rawLower.contains(it) }) return
            val display = cleanSystemFontName(file.nameWithoutExtension)
            if (display.length < 2 || display.lowercase() in bundledNamesLower) return
            val key = display.lowercase()
            val score = kotlin.math.abs(weight - 400) +
                (if (rawLower.contains("condensed")) 180 else 0) +
                (if (rawLower.contains("regular") || rawLower.contains("-400")) -20 else 0)
            val prev = collected[key]
            if (prev == null || score < prev.first) {
                collected[key] = score to FontOption(
                    id = "system:$key",
                    label = display,
                    category = "Device font",
                    source = FontSource.SYSTEM,
                    customName = display,
                    customPath = file.absolutePath,
                )
            }
        }

        if (Build.VERSION.SDK_INT >= 29) {
            try {
                for (font in SystemFonts.getAvailableFonts()) {
                    val file = font.file ?: continue
                    val st = font.style
                    consider(
                        file = file,
                        weight = st.weight,
                        slantUpright = st.slant == FontStyle.FONT_SLANT_UPRIGHT,
                    )
                }
            } catch (_: Throwable) {
                // Fall through cleanly if platform font inspection is restricted.
            }
        } else {
            for (dir in listOf(File("/system/fonts"), File("/product/fonts"))) {
                val files = dir.listFiles() ?: continue
                for (f in files) {
                    val lower = f.nameWithoutExtension.lowercase()
                    if (lower.contains("italic") || lower.contains("oblique") ||
                        lower.contains("bold") || lower.contains("black") ||
                        lower.contains("thin") || lower.contains("light")
                    ) continue
                    consider(f, if (lower.contains("medium")) 500 else 400, true)
                }
            }
        }

        val list = collected.values.map { it.second }.sortedBy { it.label.lowercase() }
        cachedSystem = list
        return list
    }

    fun allFonts(context: Context): List<FontOption> =
        bundledOptions + importedFonts(context) + systemFonts()

    fun currentFontOption(context: Context, typo: JSONObject): FontOption {
        val customPath = typo.optString("custom_font_path").takeIf { it.isNotEmpty() && it != "null" }
        val rawFamily = typo.opt("font_family")
        val variant = rawFamily as? String
        val customName = (rawFamily as? JSONObject)?.optString("Custom")?.takeIf { it.isNotEmpty() }

        val imported = importedFonts(context)
        if (customPath != null) {
            imported.firstOrNull { it.customPath == customPath }?.let { return it }
            systemFonts().firstOrNull { it.customPath == customPath }?.let { return it }
            val f = File(customPath)
            if (f.isFile && f.canRead()) {
                val label = customName ?: prettyFontName(f.nameWithoutExtension)
                val isImported = customPath.startsWith(userFontsDir(context).absolutePath)
                return FontOption(
                    id = (if (isImported) "imported:" else "system:") + f.name,
                    label = label,
                    category = if (isImported) "Imported" else "Device font",
                    source = if (isImported) FontSource.IMPORTED else FontSource.SYSTEM,
                    customName = label,
                    customPath = customPath,
                )
            }
        }

        if (customName != null) {
            bundledOptions.firstOrNull {
                it.customName.equals(customName, true) || it.label.equals(customName, true)
            }?.let { return it }
            imported.firstOrNull { it.label.equals(customName, true) }?.let { return it }
            systemFonts().firstOrNull { it.label.equals(customName, true) }?.let { return it }
            // Desktop synced font name not bundled/found on this device; keep label + fallback cleanly.
            return FontOption(
                id = "custom:${customName.lowercase()}",
                label = customName,
                category = "Synced font",
                source = FontSource.SYSTEM,
                customName = customName,
            )
        }

        if (variant != null) {
            bundledOptions.firstOrNull { it.familyVariant == variant }?.let { return it }
        }
        return bundledOptions.first()
    }

    fun resolveReadingTypeface(context: Context, typo: JSONObject): Typeface {
        val opt = currentFontOption(context, typo)
        val weight = typo.optInt("font_weight", 400).coerceIn(100, 900)
        return resolveTypeface(context, opt, weight)
    }

    fun resolveTypeface(context: Context, opt: FontOption, weight: Int = 400): Typeface {
        val w = weight.coerceIn(100, 900)
        val key = "${opt.id}|${opt.customPath ?: ""}|${opt.fontRes}|$w"
        synchronized(cache) {
            cache[key]?.let { return it }
        }

        val base = loadBaseTypeface(context, opt)
        val weighted = if (Build.VERSION.SDK_INT >= 28 && w != 400) {
            try {
                Typeface.create(base, w, false)
            } catch (_: Throwable) {
                base
            }
        } else {
            base
        }

        synchronized(cache) {
            if (cache.size > 96) cache.clear()
            cache[key] = weighted
        }
        return weighted
    }

    private fun loadBaseTypeface(context: Context, opt: FontOption): Typeface {
        if (opt.fontRes != 0) {
            try {
                return context.resources.getFont(opt.fontRes)
            } catch (_: Throwable) {
                // Fallback below.
            }
        }
        if (opt.customPath != null) {
            val f = File(opt.customPath)
            if (f.isFile && f.canRead()) {
                try {
                    return Typeface.createFromFile(f)
                } catch (_: Throwable) {
                    // Fallback below.
                }
            }
        }
        return when (opt.familyVariant) {
            "Serif" -> Typeface.SERIF
            "Monospace" -> Typeface.MONOSPACE
            "Atkinson" -> try { context.resources.getFont(R.font.atkinson) } catch (_: Throwable) { Typeface.SANS_SERIF }
            "OpenDyslexic" -> try { context.resources.getFont(R.font.opendyslexic) } catch (_: Throwable) { Typeface.SANS_SERIF }
            "SansSerif" -> Typeface.SANS_SERIF
            else -> {
                val name = opt.customName?.lowercase().orEmpty()
                when {
                    name.contains("mono") || name.contains("code") || name.contains("consol") -> Typeface.MONOSPACE
                    name.contains("serif") || name.contains("georgia") || name.contains("palatino") ||
                        name.contains("garamond") || name.contains("baskerville") || name.contains("caslon") ||
                        name.contains("book") || name.contains("times") -> Typeface.SERIF
                    name.isNotEmpty() -> Typeface.create(opt.customName, Typeface.NORMAL)
                    else -> Typeface.SANS_SERIF
                }
            }
        }
    }

    /** Resolves an optional UI font override from `typography.ui_font`. */
    fun resolveUiFont(context: Context, familySpec: String?): Typeface? {
        if (familySpec.isNullOrEmpty() || familySpec == "null") return null
        val key = "ui|$familySpec"
        synchronized(cache) {
            cache[key]?.let { return it }
        }
        val tf = when (familySpec.lowercase()) {
            "atkinson" -> try { context.resources.getFont(R.font.atkinson) } catch (_: Throwable) { null }
            "spectral" -> try { context.resources.getFont(R.font.spectral) } catch (_: Throwable) { null }
            "ibm_plex_serif" -> try { context.resources.getFont(R.font.ibm_plex_serif) } catch (_: Throwable) { null }
            "crimson_text" -> try { context.resources.getFont(R.font.crimson_text) } catch (_: Throwable) { null }
            "serif" -> Typeface.SERIF
            "monospace" -> Typeface.MONOSPACE
            else -> Typeface.create(familySpec, Typeface.NORMAL)
        }
        if (tf != null) {
            synchronized(cache) { cache[key] = tf }
        }
        return tf
    }

    fun selectFont(typo: JSONObject, opt: FontOption) {
        if (opt.familyVariant != null) {
            typo.put("font_family", opt.familyVariant)
        } else {
            typo.put("font_family", JSONObject().put("Custom", opt.customName ?: opt.label))
        }
        if (opt.customPath != null) {
            typo.put("custom_font_path", opt.customPath)
        } else {
            typo.put("custom_font_path", JSONObject.NULL)
        }
        Settings.save()
    }

    fun deleteImportedFont(a: MainActivity, opt: FontOption, typo: JSONObject) {
        val path = opt.customPath ?: return
        val dir = userFontsDir(a).absolutePath
        val file = File(path)
        if (!file.absolutePath.startsWith(dir)) return
        val wasSelected = currentFontOption(a, typo).id == opt.id
        if (file.exists()) file.delete()
        synchronized(cache) { cache.clear() }
        if (wasSelected) {
            selectFont(typo, bundledOptions.first())
        }
    }

    fun importFontWithPicker(a: MainActivity, onDone: (FontOption?) -> Unit) {
        a.onDocument = { _, data ->
            val uri = data?.data
            if (uri == null) {
                onDone(null)
            } else {
                val opt = copyAndValidateFont(a, uri)
                if (opt != null) {
                    Toast.makeText(a, "Added font: ${opt.label}", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(a, "Choose a valid .ttf or .otf font file", Toast.LENGTH_LONG).show()
                }
                onDone(opt)
            }
        }
        a.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "font/ttf",
                    "font/otf",
                    "application/font-sfnt",
                    "application/x-font-ttf",
                    "application/x-font-opentype",
                    "application/octet-stream",
                ),
            )
        }, 72)
    }

    private fun copyAndValidateFont(a: MainActivity, uri: Uri): FontOption? {
        val rawName = a.displayName(uri)?.ifBlank { "CustomFont.ttf" } ?: "CustomFont.ttf"
        val ext = when {
            rawName.lowercase().endsWith(".otf") -> "otf"
            rawName.lowercase().endsWith(".ttf") -> "ttf"
            else -> "ttf"
        }
        val base = rawName.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().ifEmpty { "CustomFont" }
        val dir = userFontsDir(a)
        var target = File(dir, "$base.$ext")
        var idx = 2
        while (target.exists()) {
            target = File(dir, "$base-$idx.$ext")
            idx++
        }
        val tmp = File(dir, ".tmp_${System.currentTimeMillis()}.$ext")
        return try {
            val okBytes = a.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmp).use { out -> input.copyTo(out) }
                tmp.length() > 64 && hasSfntHeader(tmp)
            } ?: false
            if (!okBytes) {
                tmp.delete()
                return null
            }
            // Verify Android's font stack can parse the font before committing it.
            val tf = Typeface.createFromFile(tmp)
            if (tf == Typeface.DEFAULT) {
                // On some Android versions corrupt fonts silently fall back; keep strict SFNT header guard above.
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            synchronized(cache) { cache.clear() }
            val label = prettyFontName(target.nameWithoutExtension)
            FontOption(
                id = "imported:${target.name}",
                label = label,
                category = "Imported",
                source = FontSource.IMPORTED,
                customName = label,
                customPath = target.absolutePath,
            )
        } catch (_: Throwable) {
            tmp.delete()
            target.delete()
            null
        }
    }

    private fun hasSfntHeader(file: File): Boolean {
        val header = ByteArray(4)
        file.inputStream().use {
            if (it.read(header) < 4) return false
        }
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        val b2 = header[2].toInt() and 0xFF
        val b3 = header[3].toInt() and 0xFF
        val isTtf = b0 == 0x00 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00
        val ascii = String(header, Charsets.US_ASCII)
        return isTtf || ascii == "OTTO" || ascii == "true" || ascii == "typ1"
    }

    /** Opens a categorized, searchable live-preview font picker dialog shared across Reader and Settings. */
    fun showFontPickerDialog(a: MainActivity, onSelected: (FontOption) -> Unit) {
        val p = Settings.pal
        val typo = Settings.typo
        var active = currentFontOption(a, typo)
        var category = "All"
        var filterQuery = ""
        val host = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val searchBox = a.input("Filter fonts…")
        val catRow = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        val catScroll = a.pillScroller(catRow)
        val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(a).apply {
            addView(list)
        }
        val screenH = a.resources.displayMetrics.heightPixels

        var dlg: android.app.Dialog? = null

        fun refresh() {
            val all = allFonts(a)
            val cats = mutableListOf("All", "Book", "Accessible", "System", "Device")
            if (importedFonts(a).isNotEmpty()) cats.add("Imported")
            catRow.removeAllViews()
            for (c in cats) {
                val sel = category == c
                catRow.addView(TextView(a).apply {
                    text = c
                    textSize = 12f
                    typeface = Settings.face(sel)
                    setTextColor(if (sel) p.accentText else p.muted)
                    setPadding(a.dp(10), a.dp(5), a.dp(10), a.dp(5))
                    background = rounded(
                        if (sel) alpha(p.accent, 0.14f) else p.card,
                        a.dpf(14),
                        if (sel) p.accent else p.border,
                        a.dp(1),
                    )
                    setOnClickListener {
                        category = c
                        refresh()
                    }
                }, lp(LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = a.dp(6) })
            }

            list.removeAllViews()
            val q = filterQuery.trim().lowercase()
            val filtered = all.filter { opt ->
                val catOk = when (category) {
                    "All" -> true
                    "Book" -> opt.category == "Book serif" || opt.category == "Monospace"
                    "Accessible" -> opt.category == "Accessible"
                    "System" -> opt.source == FontSource.BUILTIN
                    "Device" -> opt.source == FontSource.SYSTEM
                    "Imported" -> opt.source == FontSource.IMPORTED
                    else -> true
                }
                val qOk = q.isEmpty() || opt.label.lowercase().contains(q) || opt.category.lowercase().contains(q)
                catOk && qOk
            }

            if (filtered.isEmpty()) {
                list.addView(a.label("No fonts match \"$filterQuery\".", 13f, p.muted).apply {
                    setPadding(a.dp(4), a.dp(16), a.dp(4), a.dp(16))
                })
                return
            }

            val weight = typo.optInt("font_weight", 400)
            for (opt in filtered) {
                val selected = opt.id == active.id
                val row = LinearLayout(a).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(a.dp(12), a.dp(10), a.dp(10), a.dp(10))
                    background = rounded(
                        if (selected) alpha(p.accent, 0.12f) else p.card,
                        a.dpf(10),
                        if (selected) p.accent else p.border,
                        a.dp(if (selected) 2 else 1),
                    )
                }
                val textCol = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
                val headRow = LinearLayout(a).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                headRow.addView(TextView(a).apply {
                    text = opt.label
                    textSize = 14f
                    typeface = Settings.face(selected)
                    setTextColor(if (selected) p.accentText else p.text)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                headRow.addView(TextView(a).apply {
                    text = opt.badge
                    textSize = 10.5f
                    typeface = Settings.face()
                    setTextColor(p.muted)
                    setPadding(a.dp(6), a.dp(2), a.dp(6), a.dp(2))
                    background = rounded(p.surface, a.dpf(8))
                })
                textCol.addView(headRow)
                textCol.addView(TextView(a).apply {
                    text = SAMPLE
                    textSize = 14f
                    typeface = resolveTypeface(a, opt, weight)
                    setTextColor(p.muted)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, a.dp(3), 0, 0)
                })
                row.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

                if (opt.source == FontSource.IMPORTED) {
                    row.addView(a.iconButton(R.drawable.ic_delete, p.muted, "Remove font") {
                        deleteImportedFont(a, opt, typo)
                        active = currentFontOption(a, typo)
                        onSelected(active)
                        refresh()
                    }, lp(LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = a.dp(4) })
                }

                row.setOnClickListener {
                    selectFont(typo, opt)
                    active = opt
                    onSelected(opt)
                    dlg?.dismiss()
                }
                list.addView(row, lp(bottom = a.dp(7)))
            }
        }

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterQuery = s?.toString().orEmpty()
                refresh()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        host.addView(searchBox, lp(bottom = a.dp(8)))
        host.addView(catScroll, lp(bottom = a.dp(8)))
        val importBtn = a.button("Import .ttf / .otf font file…", Kind.Secondary, R.drawable.ic_add) {
            importFontWithPicker(a) { opt ->
                if (opt != null) {
                    selectFont(typo, opt)
                    active = opt
                    onSelected(opt)
                    refresh()
                }
            }
        }
        host.addView(importBtn, lp(bottom = a.dp(10)))
        host.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (screenH * 0.44f).toInt().coerceAtLeast(a.dp(220)),
        ))

        refresh()
        dlg = a.dialog("Reading font", null, host, ok = null, cancel = "Done")
    }

    private fun prettyFontName(raw: String): String =
        raw.replace(Regex("[_-]+"), " ").replace(Regex("\\s+"), " ").trim()
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }

    private fun cleanSystemFontName(stem: String): String {
        var s = stem
            .replace(Regex("(?i)[_-]?(Regular|Normal|Roman|Book|Text|400|VF|Variable)(\\[.*])?$"), "")
            .replace(Regex("\\[.*]$"), "")
        s = s.replace(Regex("([a-z])([A-Z])"), "$1 $2")
            .replace(Regex("[_-]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return s
    }

    private val SKIP_KEYWORDS = listOf(
        "emoji", "clock", "symbol", "lastresort", "math", "music", "braille",
        "fallback", "znamenny", "adlam", "anatolian", "cuneiform", "hieroglyph",
        "linear", "mayan", "nushu", "signwriting", "tangut",
    )
}
