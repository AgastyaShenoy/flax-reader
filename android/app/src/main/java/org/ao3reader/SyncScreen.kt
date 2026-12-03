package org.ao3reader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.wifi.WifiManager
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private object SyncUiState {
    var peerAddr = ""
    var peerPin = ""
    var busyMessage: String? = null
    var errorMessage: String? = null
    var discovered: List<JSONObject> = emptyList()
    var discovering = false
    var autoScanned = false
}

internal inline fun <T> withWifiMulticastLock(context: Context, block: () -> T): T {
    val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    val lock = runCatching {
        wm?.createMulticastLock("FlaxSyncDiscovery")?.apply {
            setReferenceCounted(false)
            acquire()
        }
    }.getOrNull()
    return try {
        block()
    } finally {
        runCatching { if (lock?.isHeld == true) lock.release() }
    }
}

fun syncScreen(a: MainActivity, col: LinearLayout) {
    val p = Settings.pal
    val st = Core.obj("sync.status")

    fun styledSwitch(checked: Boolean, onToggle: (Boolean) -> Unit) = Switch(a).apply {
        isChecked = checked
        thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(p.onAccent, p.muted))
        trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(p.accent, p.border))
        setOnCheckedChangeListener { _, v -> onToggle(v) }
    }

    if (SyncUiState.busyMessage != null) {
        val banner = a.row().apply {
            background = rounded(alpha(p.accent, 0.12f), a.dpf(10), p.accent, a.dp(1))
            setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10))
        }
        banner.addView(ProgressBar(a).apply {
            indeterminateTintList = ColorStateList.valueOf(p.accent)
        }, LinearLayout.LayoutParams(a.dp(20), a.dp(20)).apply { rightMargin = a.dp(10) })
        banner.addView(a.label(SyncUiState.busyMessage!!, 13.5f, p.text, bold = true))
        col.addView(banner, lp(bottom = a.dp(10)))
    }
    if (!SyncUiState.errorMessage.isNullOrBlank()) {
        col.addView(a.notice("Sync didn't finish", SyncUiState.errorMessage!!), lp(bottom = a.dp(10)))
    }

    // ---- 1. This device & options ------------------------------------------------------
    val devCard = a.card()
    val devHead = a.row()
    devHead.addView(a.label("This device", 16f, p.text, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
    val devIdShort = st.optString("device_id").take(8)
    if (devIdShort.isNotEmpty()) {
        devHead.addView(a.label("ID $devIdShort", 11.5f, p.muted))
    }
    devCard.addView(devHead)

    val lastSec = if (st.isNull("last_synced")) null else st.optLong("last_synced", 0L).takeIf { it > 0L }
    val summary = st.optString("last_sync_summary").takeIf { it.isNotBlank() }
    val statusText = buildString {
        if (lastSec != null) {
            append("Last synced: ")
            append(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(lastSec * 1000L)))
        } else {
            append("Not synced yet on this device.")
        }
        if (summary != null) {
            append("\n")
            append(summary)
        }
    }
    devCard.addView(a.label(statusText, 12.5f, p.muted).apply { setLineSpacing(0f, 1.15f) }, lp(top = a.dp(4), bottom = a.dp(10)))

    val nameRow = a.row()
    val nameIn = a.input("Device name (e.g. Pixel, Tablet)").apply {
        setText(st.optString("device_name"))
    }
    nameRow.addView(nameIn, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(8) })
    nameRow.addView(a.button("Save", Kind.Tonal) {
        val nm = nameIn.text.toString().trim()
        if (nm.isEmpty()) return@button a.toast("Enter a device name")
        Core.req("sync.config.set", json("device_name" to nm))
        a.toast("Saved device name")
        a.rebuild()
    })
    devCard.addView(nameRow, lp(bottom = a.dp(12)))

    fun optRow(title: String, sub: String, checked: Boolean, key: String) {
        val r = a.row().apply { setPadding(0, a.dp(6), 0, a.dp(6)) }
        r.addView(a.column().apply {
            addView(a.label(title, 14f, p.text))
            addView(a.label(sub, 12f, p.muted))
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(10) })
        r.addView(styledSwitch(checked) { v ->
            Core.req("sync.config.set", json(key to v))
        })
        devCard.addView(r)
    }
    optRow(
        "Sync appearance & reading settings",
        "Share themes, fonts, margins and reading options.",
        st.optBoolean("include_settings", true),
        "include_settings",
    )
    optRow(
        "Copy imported EPUBs & PDFs over Wi-Fi",
        "Transfer local books automatically during Wi-Fi sync.",
        st.optBoolean("include_books_lan", true),
        "include_books_lan",
    )
    run {
        val r = a.row()
        r.setPadding(0, a.dp(8), 0, a.dp(2))
        val textCol = a.column()
        textCol.addView(a.label("Auto-sync with paired devices on Wi-Fi", 14.5f, p.text))
        textCol.addView(a.label("Quietly accept & sync with paired devices on the same Wi-Fi without exposing a PIN.", 12f, p.muted))
        r.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(10) })
        r.addView(Switch(a).apply {
            isChecked = st.optBoolean("lan_auto_sync", true)
            setOnCheckedChangeListener { _, v ->
                Core.req("sync.config.set", json("lan_auto_sync" to v))
                val cur = runCatching { Core.obj("sync.status") }.getOrNull()
                if (v) {
                    if (cur?.optBoolean("lan_running") != true) {
                        runCatching { Core.obj("sync.lan.start", json("allow_pin_pairing" to false)) }
                    }
                } else if (cur?.optBoolean("lan_running") == true && cur.optBoolean("lan_pairing_open") == false) {
                    runCatching { Core.req("sync.lan.stop") }
                }
                a.rebuild()
            }
        })
        devCard.addView(r)
    }
    col.addView(devCard, lp(bottom = a.dp(12)))

    // ---- 2. Local Wi-Fi Sync -----------------------------------------------------------
    val lanCard = a.card()
    val lanHead = a.row()
    lanHead.addView(a.icon(R.drawable.ic_wifi, p.accentText, 20), LinearLayout.LayoutParams(a.dp(20), a.dp(20)).apply { rightMargin = a.dp(8) })
    lanHead.addView(a.label("Local Wi-Fi sync", 16f, p.text, bold = true))
    lanCard.addView(lanHead)
    lanCard.addView(
        a.label("Sync directly between devices on the same Wi-Fi (Android ↔ Android or Windows PC) without any account.", 12.5f, p.muted).apply { setLineSpacing(0f, 1.15f) },
        lp(top = a.dp(4), bottom = a.dp(10)),
    )

    fun startScan() {
        if (SyncUiState.discovering) return
        SyncUiState.discovering = true
        a.rebuild()
        Thread {
            val res = runCatching {
                withWifiMulticastLock(a) {
                    val arr = Core.req("sync.lan.discover", json("timeout_ms" to 1300)) as? JSONArray ?: JSONArray()
                    (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                }
            }
            a.runOnUiThread {
                SyncUiState.discovering = false
                res.onSuccess { SyncUiState.discovered = it }
                if (a.currentTab == MainActivity.SETTINGS) a.rebuild()
            }
        }.start()
    }

    if (!SyncUiState.autoScanned) {
        SyncUiState.autoScanned = true
        startScan()
    }

    val lanRunning = st.optBoolean("lan_running")
    val lanPairingOpen = st.optBoolean("lan_pairing_open")
    if (!lanRunning) {
        lanCard.addView(a.button("Start Wi-Fi sync on this device", Kind.Primary, R.drawable.ic_wifi) {
            runCatching { Core.obj("sync.lan.start", json("allow_pin_pairing" to true)) }
                .onSuccess { a.rebuild() }
                .onFailure { a.toast(it.message ?: "Couldn't start Wi-Fi sync") }
        })
    } else if (!lanPairingOpen) {
        val qBox = a.row().apply {
            background = rounded(alpha(p.success, 0.08f), a.dpf(10), alpha(p.success, 0.35f), a.dp(1))
            setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10))
            gravity = Gravity.CENTER_VERTICAL
        }
        val qCol = a.column()
        qCol.addView(a.label("Listening quietly for paired devices", 13.5f, p.success, bold = true))
        qCol.addView(a.label("Paired devices can sync in 1 tap. Open a PIN to pair a new device.", 12f, p.muted))
        qBox.addView(qCol, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(8) })
        qBox.addView(a.button("Pair new", Kind.Primary) {
            runCatching { Core.obj("sync.lan.start", json("allow_pin_pairing" to true)) }
                .onSuccess { a.rebuild() }
                .onFailure { a.toast(it.message ?: "Couldn't open pairing") }
        })
        lanCard.addView(qBox)
    } else {
        val port = st.optInt("lan_port", 47391)
        val pin = st.optString("lan_pin", "")
        val ips = localIpv4Addresses()
        val primaryIp = ips.firstOrNull() ?: "127.0.0.1"
        val shareToken = "$primaryIp:$port/$pin"
        val infoBox = a.column().apply {
            background = rounded(alpha(p.accent, 0.09f), a.dpf(10), p.accent, a.dp(1))
            setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12))
        }
        infoBox.addView(a.label("Waiting on Wi-Fi — enter this on your other device:", 12.5f, p.accentText, bold = true))
        val addrText = if (ips.isEmpty()) "Port $port (connect to Wi-Fi first)" else ips.joinToString("\n") { "$it:$port" }
        infoBox.addView(a.label(addrText, 15f, p.text, bold = true), lp(top = a.dp(6)))
        val spacedPin = if (pin.length == 6) "${pin.substring(0, 3)} ${pin.substring(3)}" else pin
        infoBox.addView(a.label("PIN: $spacedPin", 20f, p.accentText, bold = true), lp(top = a.dp(4)))
        val lastEv = st.optString("lan_last_event")
        if (lastEv.isNotBlank()) {
            infoBox.addView(a.label(lastEv, 12.5f, p.success, bold = true), lp(top = a.dp(6)))
        }
        val actRow = a.row()
        actRow.addView(a.button("Copy address & PIN", Kind.Tonal, R.drawable.ic_copy) {
            a.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Flax Wi-Fi Sync", shareToken))
            a.toast("Copied $shareToken")
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(6) })
        actRow.addView(a.iconButton(R.drawable.ic_refresh, p.text, "Refresh status") { a.rebuild() })
        actRow.addView(a.button("Stop", Kind.Danger) {
            Core.req("sync.lan.stop")
            if (st.optBoolean("lan_auto_sync", true)) {
                runCatching { Core.obj("sync.lan.start", json("allow_pin_pairing" to false)) }
            }
            a.rebuild()
        }, lp(-2).apply { leftMargin = a.dp(4) })
        infoBox.addView(actRow, lp(top = a.dp(10)))
        lanCard.addView(infoBox)
    }

    lanCard.addView(View(a).apply { setBackgroundColor(p.border) }, lp(h = a.dp(1), top = a.dp(14), bottom = a.dp(12)))
    lanCard.addView(a.label("Connect to another device", 13.5f, p.text, bold = true), lp(bottom = a.dp(6)))
    val addrIn = a.input("Address (e.g. 192.168.1.42:47391 or ip:port/pin)").apply {
        setText(SyncUiState.peerAddr)
        addTextChangedListener(textWatch { SyncUiState.peerAddr = it })
    }
    lanCard.addView(addrIn, lp(bottom = a.dp(8)))
    val pinIn = a.input("6-digit PIN (if not in address)").apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        setText(SyncUiState.peerPin)
        addTextChangedListener(textWatch { SyncUiState.peerPin = it })
    }
    lanCard.addView(pinIn, lp(bottom = a.dp(10)))
    lanCard.addView(a.button("Connect & Sync", Kind.Tonal) {
        val target = addrIn.text.toString().trim()
        val pin = pinIn.text.toString().trim()
        if (target.isEmpty()) return@button a.toast("Enter the other device's IP address")
        SyncUiState.busyMessage = "Syncing over Wi-Fi…"
        SyncUiState.errorMessage = null
        a.rebuild()
        Core.background("sync.lan.connect", json("addr" to target, "pin" to pin)) { res ->
            SyncUiState.busyMessage = null
            res.onSuccess { v ->
                Settings.load()
                val msg = (v as? JSONObject)?.optString("summary").orEmpty().ifBlank { "Wi-Fi sync complete" }
                a.toast(msg)
            }.onFailure { err ->
                SyncUiState.errorMessage = err.message ?: "Wi-Fi sync failed"
            }
            if (a.currentTab == MainActivity.SETTINGS) a.rebuild()
        }
    })

    // ---- Nearby & paired Wi-Fi devices ----
    lanCard.addView(View(a).apply { setBackgroundColor(p.border) }, lp(h = a.dp(1), top = a.dp(14), bottom = a.dp(12)))
    val peersHdr = a.row().apply { gravity = Gravity.CENTER_VERTICAL }
    peersHdr.addView(a.label("Nearby & paired Wi-Fi devices", 13.5f, p.text, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
    peersHdr.addView(a.button(if (SyncUiState.discovering) "Scanning…" else "Scan Wi-Fi", Kind.Secondary, R.drawable.ic_refresh) {
        startScan()
    }.apply { isEnabled = !SyncUiState.discovering })
    lanCard.addView(peersHdr, lp(bottom = a.dp(8)))

    fun syncPairedPeer(deviceId: String, addr: String, label: String) {
        SyncUiState.busyMessage = "Syncing with $label…"
        SyncUiState.errorMessage = null
        a.rebuild()
        Core.background("sync.lan.connect", json("device_id" to deviceId, "addr" to addr)) { res ->
            SyncUiState.busyMessage = null
            res.onSuccess { v ->
                Settings.load()
                val msg = (v as? JSONObject)?.optString("summary").orEmpty().ifBlank { "Wi-Fi sync complete" }
                a.toast(msg)
            }.onFailure { err ->
                SyncUiState.errorMessage = err.message ?: "Wi-Fi sync failed"
            }
            if (a.currentTab == MainActivity.SETTINGS) a.rebuild()
        }
    }

    fun addPeerRow(name: String, sub: String, isOnlinePaired: Boolean, onSync: (() -> Unit)?, onUse: (() -> Unit)?, onForget: (() -> Unit)?) {
        val box = a.row().apply {
            background = rounded(alpha(p.text, 0.03f), a.dpf(10), p.border, a.dp(1))
            setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10))
            gravity = Gravity.CENTER_VERTICAL
        }
        val tc = a.column()
        tc.addView(a.label(name, 14f, p.text, bold = true))
        tc.addView(a.label(sub, 12f, if (isOnlinePaired) p.success else p.muted))
        box.addView(tc, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(8) })
        if (onSync != null) {
            box.addView(a.button("Sync", Kind.Primary) { onSync() }, lp(-2).apply { rightMargin = a.dp(6) })
        }
        if (onUse != null) {
            box.addView(a.button("Use", Kind.Tonal) { onUse() }, lp(-2).apply { rightMargin = a.dp(6) })
        }
        if (onForget != null) {
            box.addView(a.button("Forget", Kind.Secondary) { onForget() })
        }
        lanCard.addView(box, lp(bottom = a.dp(6)))
    }

    val shownIds = mutableSetOf<String>()
    for (peer in SyncUiState.discovered) {
        val did = peer.optString("device_id")
        val dname = peer.optString("device_name", "Flax Device")
        val addr = peer.optString("addr")
        val isPaired = peer.optBoolean("is_paired")
        shownIds += did
        if (isPaired) {
            addPeerRow(
                dname,
                "Paired · Online at $addr",
                true,
                onSync = { syncPairedPeer(did, addr, dname) },
                onUse = null,
                onForget = {
                    runCatching { Core.obj("sync.lan.unpair", json("device_id" to did)) }
                    startScan()
                },
            )
        } else {
            addPeerRow(
                dname,
                "Online at $addr · Enter PIN above to pair",
                false,
                onSync = null,
                onUse = {
                    SyncUiState.peerAddr = addr
                    a.rebuild()
                },
                onForget = null,
            )
        }
    }
    val pairedArr = st.optJSONArray("paired_peers") ?: JSONArray()
    for (i in 0 until pairedArr.length()) {
        val peer = pairedArr.optJSONObject(i) ?: continue
        val did = peer.optString("device_id")
        if (did in shownIds) continue
        val dname = peer.optString("device_name", "Flax Device")
        val lastAddr = peer.optString("last_addr")
        val ts = peer.optLong("last_synced", 0L)
        val whenStr = if (ts > 0L) DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ts * 1000L)) else "never"
        val sub = if (lastAddr.isNotBlank()) "Paired · Last at $lastAddr · $whenStr" else "Paired · Last synced $whenStr"
        addPeerRow(
            dname,
            sub,
            false,
            onSync = if (lastAddr.isNotBlank()) ({ syncPairedPeer(did, lastAddr, dname) }) else null,
            onUse = null,
            onForget = {
                runCatching { Core.obj("sync.lan.unpair", json("device_id" to did)) }
                a.rebuild()
            },
        )
    }
    if (SyncUiState.discovered.isEmpty() && pairedArr.length() == 0) {
        lanCard.addView(a.label("No other Flax Reader devices found on Wi-Fi yet. Tap Scan Wi-Fi or enter an address above.", 12f, p.muted))
    }
    col.addView(lanCard, lp(bottom = a.dp(12)))

    // ---- 3. WebDAV Cloud Sync ----------------------------------------------------------
    val davCard = a.card()
    val davHead = a.row()
    davHead.addView(a.icon(R.drawable.ic_sync, p.accentText, 20), LinearLayout.LayoutParams(a.dp(20), a.dp(20)).apply { rightMargin = a.dp(8) })
    davHead.addView(a.label("WebDAV cloud sync", 16f, p.text, bold = true))
    davCard.addView(davHead)
    davCard.addView(
        a.label("Sync automatically via Nextcloud, OwnCloud, Koofr, Synology, or any WebDAV folder (stores flax-sync.json.gz).", 12.5f, p.muted).apply { setLineSpacing(0f, 1.15f) },
        lp(top = a.dp(4), bottom = a.dp(10)),
    )

    val urlIn = a.input("https://cloud.example.com/remote.php/dav/files/you/Flax").apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        setText(st.optString("webdav_url"))
    }
    val userIn = a.input("Username").apply {
        setText(st.optString("webdav_user"))
    }
    val hasPass = st.optBoolean("has_webdav_pass")
    val passIn = a.input(if (hasPass) "Password saved (leave blank to keep)" else "Password or app password", password = true)
    davCard.addView(urlIn, lp(bottom = a.dp(8)))
    davCard.addView(userIn, lp(bottom = a.dp(8)))
    davCard.addView(passIn, lp(bottom = a.dp(10)))

    val autoRow = a.row().apply { setPadding(0, a.dp(4), 0, a.dp(10)) }
    autoRow.addView(a.label("Auto-sync at launch & after closing a book", 13.5f, p.text), LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(8) })
    autoRow.addView(styledSwitch(st.optBoolean("webdav_auto_sync")) { v ->
        Core.req("sync.config.set", json("webdav_auto_sync" to v))
    })
    davCard.addView(autoRow)

    fun saveWebDavFields() {
        val args = JSONObject()
            .put("webdav_url", urlIn.text.toString().trim())
            .put("webdav_user", userIn.text.toString().trim())
        val pw = passIn.text.toString()
        if (pw.isNotEmpty()) args.put("webdav_pass", pw)
        Core.req("sync.config.set", args)
    }

    val davBtns = a.row()
    davBtns.addView(a.button("Save & Sync Now", Kind.Primary) {
        val u = urlIn.text.toString().trim()
        if (u.isEmpty()) return@button a.toast("Enter your WebDAV folder URL first")
        saveWebDavFields()
        SyncUiState.busyMessage = "Syncing with WebDAV…"
        SyncUiState.errorMessage = null
        a.rebuild()
        Core.background("sync.webdav", JSONObject()) { res ->
            SyncUiState.busyMessage = null
            res.onSuccess { v ->
                Settings.load()
                val msg = (v as? JSONObject)?.optString("summary").orEmpty().ifBlank { "WebDAV sync complete" }
                a.toast(msg)
            }.onFailure { err ->
                SyncUiState.errorMessage = err.message ?: "WebDAV sync failed"
            }
            if (a.currentTab == MainActivity.SETTINGS) a.rebuild()
        }
    }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(8) })
    davBtns.addView(a.button("Save", Kind.Secondary) {
        saveWebDavFields()
        a.toast("WebDAV settings saved")
        a.rebuild()
    })
    davCard.addView(davBtns)
    col.addView(davCard, lp(bottom = a.dp(12)))

    // ---- 4. Sync File (.flaxsync) ------------------------------------------------------
    val fileCard = a.card()
    fileCard.addView(a.label("Sync file snapshot", 16f, p.text, bold = true))
    fileCard.addView(
        a.label("Export a compact .flaxsync snapshot of your library, progress, bookmarks, highlights and settings, or import one to two-way merge.", 12.5f, p.muted).apply { setLineSpacing(0f, 1.15f) },
        lp(top = a.dp(4), bottom = a.dp(10)),
    )
    val fileBtns = a.row()
    fileBtns.addView(a.button("Export .flaxsync", Kind.Secondary, R.drawable.ic_download) {
        val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val tmp = File(a.cacheDir, "export-$stamp.flaxsync")
        val stats = runCatching { Core.obj("sync.export", json("path" to tmp.absolutePath)) }
        val info = stats.getOrNull()
        if (info == null) {
            a.toast(stats.exceptionOrNull()?.message ?: "Couldn't build sync file")
            return@button
        }
        a.onDocument = { _, data ->
            val uri = data?.data
            if (uri != null) {
                runCatching {
                    a.contentResolver.openOutputStream(uri)?.use { out ->
                        tmp.inputStream().use { it.copyTo(out) }
                    } ?: error("Couldn't open destination file")
                }.onSuccess {
                    a.toast("Exported ${info.optInt("works")} works")
                }.onFailure {
                    a.toast(it.message ?: "Couldn't write sync file")
                }
            }
            tmp.delete()
        }
        a.startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, "flax-sync-$stamp.flaxsync")
        }, 73)
    }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = a.dp(8) })

    fileBtns.addView(a.button("Import & Merge", Kind.Tonal, R.drawable.ic_import) {
        a.onDocument = { _, data ->
            val uri = data?.data
            if (uri != null) {
                val tmp = File(a.cacheDir, "import-${System.currentTimeMillis()}.flaxsync")
                val copied = runCatching {
                    a.contentResolver.openInputStream(uri)?.use { inp ->
                        tmp.outputStream().use { out -> inp.copyTo(out) }
                    } ?: error("Couldn't read selected file")
                }
                if (copied.isFailure) {
                    tmp.delete()
                    a.toast(copied.exceptionOrNull()?.message ?: "Couldn't read sync file")
                } else {
                    SyncUiState.busyMessage = "Merging sync file…"
                    SyncUiState.errorMessage = null
                    a.rebuild()
                    Core.background("sync.import", json("path" to tmp.absolutePath)) { res ->
                        tmp.delete()
                        SyncUiState.busyMessage = null
                        res.onSuccess { v ->
                            Settings.load()
                            val msg = (v as? JSONObject)?.optString("summary").orEmpty().ifBlank { "Sync file merged" }
                            a.toast(msg)
                        }.onFailure { err ->
                            SyncUiState.errorMessage = err.message ?: "Couldn't import sync file"
                        }
                        if (a.currentTab == MainActivity.SETTINGS) a.rebuild()
                    }
                }
            }
        }
        a.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }, 74)
    }, LinearLayout.LayoutParams(0, -2, 1f))
    fileCard.addView(fileBtns)
    col.addView(fileCard, lp(bottom = a.dp(12)))
}

private fun localIpv4Addresses(): List<String> {
    val out = mutableListOf<String>()
    try {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return out
        for (intf in interfaces) {
            if (!intf.isUp || intf.isLoopback) continue
            for (addr in intf.inetAddresses) {
                if (!addr.isLoopbackAddress && addr is Inet4Address) {
                    addr.hostAddress?.let { out += it }
                }
            }
        }
    } catch (_: Throwable) {
        // Ignore restricted network interface enumeration.
    }
    return out
}

private fun textWatch(onChange: (String) -> Unit) = object : TextWatcher {
    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
    override fun afterTextChanged(s: Editable?) { onChange(s?.toString().orEmpty()) }
}
