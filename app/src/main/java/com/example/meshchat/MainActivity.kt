package com.example.meshchat

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Typeface
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.ColorDrawable
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputContentInfo
import android.widget.*
import mesh.Messenger
import java.io.ByteArrayOutputStream
import java.io.File

/** Every screen is built in code from plain Android views, to the UI Designer's spec. */
class MainActivity : Activity() {
    interface Screen {
        val root: View
        fun refresh()
    }

    private sealed class ChatItem {
        class Day(val ts: Long) : ChatItem()
        class MsgRow(val msg: Msg) : ChatItem()
    }

    private class SectionHeader(val text: String)

    private lateinit var pal: Pal
    private var screen: Screen? = null
    private val stack = ArrayList<() -> Screen>()
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            try { screen?.refresh() } catch (_: Throwable) {}
            handler.postDelayed(this, 20_000)
        }
    }
    private val ctx: Context get() = this
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    private val NEARBY_MS = 180_000L
    private var pendingMediaConv: String = ""
    private var activePlayer: MediaPlayer? = null
    private var activeVoicePath: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        try {
            setup()
        } catch (t: Throwable) {
            showFatal(t)
        }
    }

    /** Builds the first screen. A failure here shows an error screen instead of closing the app. */
    private fun setup() {
        pal = try { Ui.pal(this) } catch (_: Throwable) {
            Pal(
                bg = 0xFF0E131A.toInt(), bar = 0xFF141B24.toInt(), surface = 0xFF1A2330.toInt(),
                surfaceHigh = 0xFF222D3D.toInt(), field = 0xFF243040.toInt(), text = 0xFFF2F6FA.toInt(),
                sub = 0xFF93A3B8.toInt(), accent = 0xFF38BDF8.toInt(), accentSoft = 0xFF17364A.toInt(),
                mine = 0xFF0284C7.toInt(), mineText = 0xFFFFFFFF.toInt(), them = 0xFF1E293B.toInt(),
                themText = 0xFFF1F5F9.toInt(), ok = 0xFF34D399.toInt(), warn = 0xFFFBBF24.toInt(),
                err = 0xFFF87171.toInt(), border = 0xFF2B384A.toInt(),
                unreadBg = 0xFF38BDF8.toInt(), unreadText = 0xFF0E131A.toInt(),
                nearby = 0xFF34D399.toInt(), quoteMine = 0xFF0369A1.toInt(), quoteTheirs = 0xFF222D3D.toInt(),
                dark = true,
            )
        }
        window.statusBarColor = pal.bar
        window.navigationBarColor = pal.bg
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (pal.dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR

        try {
            MeshRuntime.init(this)
        } catch (_: Throwable) {
            Toast.makeText(this, "Resetting local profile data\u2026", Toast.LENGTH_SHORT).show()
            try {
                getSharedPreferences("mesh", Context.MODE_PRIVATE).edit().clear().apply()
                deleteDatabase("mesh.db")
                MeshRuntime.init(this)
            } catch (_: Throwable) {}
        }

        try {
            Updater.check(this) { runOnUiThread { try { screen?.refresh() } catch (_: Throwable) {} } }
        } catch (_: Throwable) {}

        push { HomeScreen() }
        handleIntent(intent)
        if (hasBluetoothPermissions()) {
            startMesh()
        } else {
            stack.clear()
            push { OnboardingScreen() }
        }
        showLastCrash()
    }

    private fun showFatal(t: Throwable) {
        CrashLog.record("startup", t)
        val detail = "${t.javaClass.name}: ${t.message}\n" + t.stackTrace.take(6).joinToString("\n") { "  at $it" }
        try {
            setContentView(TextView(this).apply {
                setBackgroundColor(Color.WHITE)
                setTextColor(0xFF0F172A.toInt())
                setPadding(dp(24), dp(48), dp(24), dp(24))
                typeface = Typeface.MONOSPACE
                textSize = 12f
                text = "Halo could not start.\n\n$detail"
            })
        } catch (_: Throwable) { }
    }

    private fun showLastCrash() {
        val text = CrashLog.takePending()
        if (text.isEmpty()) return
        try {
            AlertDialog.Builder(this)
                .setTitle("Halo closed unexpectedly last time")
                .setMessage(text.lines().take(8).joinToString("\n") + "\n\nThe full details are in Profile > Connection log.")
                .setPositiveButton("OK", null)
                .show()
        } catch (_: Throwable) { }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        val conv = i?.getStringExtra("conv") ?: return
        i.removeExtra("conv")
        stack.clear()
        push { HomeScreen() }
        push { ChatScreen(conv) }
    }

    override fun onResume() {
        super.onResume()
        MeshRuntime.ui = { runOnUiThread { try { screen?.refresh() } catch (_: Throwable) {} } }
        MeshRuntime.ensureRadio()
        MeshRuntime.setForeground(true)
        try { screen?.refresh() } catch (_: Throwable) {}
        handler.postDelayed(ticker, 20_000)
    }

    override fun onPause() {
        MeshRuntime.ui = null
        MeshRuntime.openConv = null
        MeshRuntime.setForeground(false)
        try { activePlayer?.stop(); activePlayer?.release() } catch (_: Throwable) {}
        activePlayer = null
        activeVoicePath = ""
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (stack.size > 1) pop() else super.onBackPressed()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        if (requestCode == 7) {
            val bytes = Ui.avatarFromUri(this, uri)
            if (bytes != null) MeshRuntime.setProfile(MeshRuntime.name, bytes)
            else Toast.makeText(this, "Couldn't read that photo", Toast.LENGTH_SHORT).show()
            try { screen?.refresh() } catch (_: Throwable) {}
            return
        }
        if (requestCode == 8 && pendingMediaConv.isNotEmpty()) {
            sendPickedImageOrGif(pendingMediaConv, uri)
            return
        }
        if (requestCode == 9 && pendingMediaConv.isNotEmpty()) {
            sendPickedVideo(pendingMediaConv, uri)
            return
        }
    }

    private fun sendPickedImageOrGif(conv: String, uri: Uri) {
        val mime = contentResolver.getType(uri) ?: "image/jpeg"
        val raw = readUriBytes(uri, 512 * 1024)
        val bytes = if (raw != null) {
            raw
        } else if (!mime.contains("gif")) {
            compressImageUri(uri, 480 * 1024)
        } else {
            null
        }
        if (bytes == null) {
            Toast.makeText(this, "GIF or photo must be under 512 KB for Bluetooth", Toast.LENGTH_LONG).show()
            return
        }
        val (ok, msg) = MeshRuntime.sendMedia(conv, Messenger.MEDIA_GIF, mime, bytes)
        if (!ok) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun sendPickedVideo(conv: String, uri: Uri) {
        val mime = contentResolver.getType(uri) ?: "video/mp4"
        val bytes = readUriBytes(uri, 512 * 1024)
        if (bytes == null) {
            Toast.makeText(this, "Video must be under 512 KB for Bluetooth (try a short clip)", Toast.LENGTH_LONG).show()
            return
        }
        val (ok, msg) = MeshRuntime.sendMedia(conv, Messenger.MEDIA_VIDEO, mime, bytes)
        if (!ok) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun readUriBytes(uri: Uri, maxBytes: Int): ByteArray? {
        return try {
            contentResolver.openInputStream(uri)?.use { inp ->
                val buf = ByteArrayOutputStream()
                val tmp = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = inp.read(tmp)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) return null
                    buf.write(tmp, 0, n)
                }
                buf.toByteArray()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun compressImageUri(uri: Uri, maxBytes: Int): ByteArray? {
        return try {
            val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return null
            val scale = minOf(1f, 720f / maxOf(bmp.width, bmp.height).coerceAtLeast(1))
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
            } else bmp
            for (q in intArrayOf(82, 65, 50, 35)) {
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, q, out)
                if (out.size() <= maxBytes) return out.toByteArray()
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (code == 101) {
            val granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            Toast.makeText(
                this,
                if (granted) "Tap the voice waves button to record" else "Microphone permission is needed for voice messages",
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        if (code == 102) {
            if (WifiGateway.hasPermission(this)) {
                openWifiGateway()
            } else {
                Toast.makeText(this, "Wi-Fi permission is needed to share by Wi-Fi", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (hasBluetoothPermissions()) {
            startMesh()
            stack.clear()
            push { HomeScreen() }
        } else {
            Toast.makeText(this, "Bluetooth permission is needed to find nearby phones", Toast.LENGTH_LONG).show()
        }
    }

    private fun openWifiGateway() {
        val ctx = this
        if (!WifiGateway.hasPermission(ctx)) {
            requestPermissions(arrayOf(WifiGateway.requiredPermission()), 102)
            return
        }
        val msgView = TextView(ctx).apply {
            textSize = 13f
            setTextColor(pal.text)
            setPadding(dp(20), dp(10), dp(20), dp(6))
        }
        fun renderGatewayState() {
            val st = WifiGateway.state
            msgView.text = when {
                st.error.isNotEmpty() -> "Could not start Wi-Fi gateway: ${st.error}"
                st.starting -> "Starting local Wi-Fi hotspot…"
                st.active ->
                    "Wi-Fi network: ${st.ssid}\n" +
                        "Password: ${st.passphrase}\n" +
                        "Open in browser: ${st.url}\n" +
                        "Connected guests: ${st.clients}\n\n" +
                        "Note: joiners lose internet while connected to this Wi-Fi."
                else -> "Wi-Fi gateway is stopped."
            }
        }
        WifiGateway.start(ctx) { renderGatewayState() }
        renderGatewayState()
        AlertDialog.Builder(ctx)
            .setTitle("Share by Wi-Fi")
            .setView(msgView)
            .setPositiveButton("Copy link") { _, _ ->
                val url = WifiGateway.state.url
                if (url.isNotEmpty()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Halo Wi-Fi link", url))
                    Toast.makeText(ctx, "Link copied", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Stop") { _, _ -> WifiGateway.stop() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun push(f: () -> Screen) { stack.add(f); show(f()) }

    private fun pop() {
        if (stack.size > 1) { stack.removeAt(stack.size - 1); show(stack[stack.size - 1]()) }
    }

    /** Swap the screen on top of the stack (used when a chat moves to a contact's real identity). */
    private fun replaceTop(f: () -> Screen) {
        if (stack.isEmpty()) { push(f); return }
        stack[stack.size - 1] = f
        show(f())
    }

    private fun show(s: Screen) {
        screen = s
        setContentView(s.root)
        try { s.refresh() } catch (_: Throwable) {}
    }

    private fun dp(v: Int) = Ui.dp(this, v)

    private fun lp(w: Int, h: Int, wt: Float = 0f, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) =
        LinearLayout.LayoutParams(w, h, wt).apply { setMargins(l, t, r, b) }

    private fun label(text: String, sp: Float, color: Int, bold: Boolean = false): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    /** Spec button: 44dp high, 8dp radius, 16sp semibold. */
    private fun button(text: String, primary: Boolean, onClick: () -> Unit): TextView =
        label(text, 16f, if (primary) pal.mineText else pal.accent, true).apply {
            gravity = Gravity.CENTER
            height = dp(44)
            background = Ui.round(if (primary) pal.accent else pal.surfaceHigh, dp(8).toFloat())
            setOnClickListener { onClick() }
        }

    private fun textButton(text: String, onClick: () -> Unit): TextView =
        label(text, 16f, pal.accent).apply {
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { onClick() }
        }

    private fun divider(): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(MATCH, dp(1))
        setBackgroundColor(pal.border)
    }

    private fun topBar(title: String): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(pal.bar)
        setPadding(dp(8), 0, dp(16), 0)
        addView(label("\u2190", 24f, pal.text).apply {
            setPadding(dp(8), 0, dp(8), 0)
            setOnClickListener { pop() }
        })
        addView(label(title, 18f, pal.text, true))
    }

    /** 48dp status strip: title on the left, mesh dot and Mesh on/off on the right. */
    private fun statusStrip(title: String, dot: View, status: TextView, onBack: (() -> Unit)? = null): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(pal.bar)
            setPadding(dp(16), 0, dp(16), 0)
            if (onBack != null) addView(label("\u2190", 24f, pal.text).apply {
                setPadding(0, 0, dp(8), 0)
                setOnClickListener { onBack() }
            })
            addView(label(title, 20f, pal.text, true), lp(0, WRAP, 1f))
            addView(dot, lp(dp(8), dp(8), 0f, 0, 0, dp(6), 0))
            addView(status)
        }

    private fun emptyState(
        kind: Int,
        title: String,
        subtitle: String,
        actionText: String? = null,
        onAction: (() -> Unit)? = null,
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(32), dp(24), dp(32), dp(24))
        addView(IconView(ctx, kind, pal.sub, pal.err), lp(dp(80), dp(80)))
        addView(label(title, 16f, pal.text).apply { gravity = Gravity.CENTER }, lp(MATCH, WRAP, 0f, 0, dp(16), 0, 0))
        addView(label(subtitle, 14f, pal.sub).apply { gravity = Gravity.CENTER }, lp(MATCH, WRAP, 0f, 0, dp(8), 0, 0))
        if (actionText != null && onAction != null) {
            if (kind == IconView.BT_OFF) {
                addView(button(actionText, true, onAction), lp(MATCH, dp(44), 0f, 0, dp(16), 0, 0))
            } else {
                addView(textButton(actionText, onAction), lp(WRAP, WRAP, 0f, 0, dp(16), 0, 0))
            }
        }
    }

    private fun presenceText(p: mesh.Messenger.Peer?): String {
        if (p == null) return ""
        val since = System.currentTimeMillis() - p.lastSeen
        return when {
            p.lastSeen > 0 && since < NEARBY_MS -> "nearby"
            p.lastSeen > 0 -> "last seen " + Ui.ago(since)
            else -> "not seen yet"
        }
    }

    private fun isNearby(p: mesh.Messenger.Peer?): Boolean =
        p != null && p.lastSeen > 0 && System.currentTimeMillis() - p.lastSeen < NEARBY_MS

    private fun copyText(clipLabel: String, value: String, toastMsg: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(clipLabel, value))
        Toast.makeText(ctx, toastMsg, Toast.LENGTH_SHORT).show()
    }

    private fun showAddContactDialog() {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val nameInput = EditText(ctx).apply {
            hint = "Contact name (optional)"
            setTextColor(pal.text)
            setHintTextColor(pal.sub)
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(24))
        }
        val keyInput = EditText(ctx).apply {
            hint = "Paste contact public key (hex)"
            setTextColor(pal.text)
            setHintTextColor(pal.sub)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            minLines = 3
            maxLines = 5
        }
        box.addView(nameInput, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(10)))
        box.addView(keyInput, lp(MATCH, WRAP))

        AlertDialog.Builder(ctx)
            .setTitle("Add contact by key")
            .setMessage("Paste another phone's public key from their Profile screen.")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
                val (ok, msg) = MeshRuntime.addContactByPublicKey(keyInput.text.toString(), nameInput.text.toString())
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                if (ok) screen?.refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showNewChatSheet() {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(4))
        }
        var dialogRef: AlertDialog? = null
        fun item(text: String, action: () -> Unit) {
            box.addView(button(text, false) {
                dialogRef?.dismiss()
                action()
            }, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(8)))
        }
        item("Find nearby phones") { push { NearbyScreen() } }
        item("Add contact by key") { showAddContactDialog() }
        item("My profile") { push { ProfileScreen() } }
        dialogRef = AlertDialog.Builder(ctx)
            .setTitle("New chat")
            .setView(box)
            .setNegativeButton("Close", null)
            .show()
    }

    private fun startMesh() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(Intent(this, MeshService::class.java))
            } else {
                startService(Intent(this, MeshService::class.java))
            }
        } catch (_: Throwable) {
            try {
                MeshRuntime.start(this)
            } catch (_: Throwable) {
                Toast.makeText(this, "Couldn't start mesh service right now", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun needed(): Array<String> {
        val p = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            p += Manifest.permission.BLUETOOTH_SCAN
            p += Manifest.permission.BLUETOOTH_ADVERTISE
            p += Manifest.permission.BLUETOOTH_CONNECT
        } else p += Manifest.permission.ACCESS_FINE_LOCATION
        if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.POST_NOTIFICATIONS
        return p.toTypedArray()
    }

    private fun hasBluetoothPermissions(): Boolean {
        val bt = if (Build.VERSION.SDK_INT >= 31) listOf(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT,
        ) else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        return bt.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }
    // ================= HOME: status strip, search, filter chips, conversations =================

    inner class HomeScreen : Screen {
        private var filterMode = 0
        private var searchQuery = ""
        private val statusTv = label("", 13f, pal.sub)
        private val meshDot = View(ctx).apply { background = Ui.oval(pal.nearby) }
        private val myAvatar = AvatarView(ctx)
        private val outboxBar = LinearLayout(ctx)
        private val outboxText = label("", 14f, pal.text)
        private val searchEt = EditText(ctx).apply {
            hint = "Search chats, keys, peers"
            setTextColor(pal.text)
            setHintTextColor(pal.sub)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setSingleLine(true)
            gravity = Gravity.CENTER_VERTICAL
            background = null
            setPadding(dp(4), 0, dp(16), 0)
        }
        private val chipAll = TextView(ctx)
        private val chipUnread = TextView(ctx)
        private val chipSaved = TextView(ctx)
        private val chipNearby = TextView(ctx)
        private val chipArchived = TextView(ctx)
        private val list = ListView(ctx)
        private val emptyHolder = FrameLayout(ctx)
        private var emptyKind = -1
        private var items: List<Any> = emptyList()
        private val banner: TextView = button("", true) {
            Updater.install(ctx) { runOnUiThread { try { screen?.refresh() } catch (_: Throwable) {} } }
        }

        private val listAdapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(p: Int): Any = items[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, v: View?, parent: ViewGroup?): View {
                val it = items[p]
                return if (it is SectionHeader) sectionView(it.text) else row(it as MeshRuntime.Convo)
            }
        }

        override val root: View = build()

        private fun styleChip(tv: TextView, text: String, selected: Boolean, onTap: () -> Unit) {
            tv.text = text
            tv.textSize = 14f
            tv.typeface = Typeface.DEFAULT_BOLD
            tv.setTextColor(if (selected) pal.unreadText else pal.sub)
            tv.background = Ui.round(if (selected) pal.accent else pal.surfaceHigh, dp(16).toFloat())
            tv.setPadding(dp(12), 0, dp(12), 0)
            tv.gravity = Gravity.CENTER_VERTICAL
            tv.setOnClickListener { onTap() }
        }

        private fun build(): View {
            searchEt.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString()?.trim()?.lowercase() ?: ""
                    applyFilter()
                }
                override fun afterTextChanged(s: Editable?) {}
            })

            val chipLp = { lp(WRAP, dp(32), 0f, 0, 0, dp(8), 0) }
            val filterBar = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(chipAll, chipLp())
                addView(chipUnread, chipLp())
                addView(chipSaved, chipLp())
                addView(chipNearby, chipLp())
                addView(chipArchived, lp(WRAP, dp(32)))
            }
            val filterScroll = HorizontalScrollView(ctx).apply {
                isHorizontalScrollBarEnabled = false
                setBackgroundColor(pal.bg)
                setPadding(dp(16), dp(8), dp(16), dp(4))
                addView(filterBar, FrameLayout.LayoutParams(WRAP, dp(32)))
            }

            val searchBox = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = Ui.round(pal.field, dp(24).toFloat())
                setPadding(dp(16), 0, dp(8), 0)
                addView(label("\u2315", 20f, pal.sub), lp(WRAP, WRAP, 0f, 0, 0, dp(6), 0))
                addView(searchEt, lp(0, dp(44), 1f))
            }
            val searchWrap = LinearLayout(ctx).apply {
                setBackgroundColor(pal.bg)
                setPadding(dp(16), dp(4), dp(16), dp(8))
                addView(searchBox, lp(MATCH, dp(44)))
            }

            outboxBar.orientation = LinearLayout.HORIZONTAL
            outboxBar.gravity = Gravity.CENTER_VERTICAL
            outboxBar.background = Ui.round(pal.surface, dp(12).toFloat())
            outboxBar.setPadding(dp(14), dp(8), dp(14), dp(8))
            outboxBar.visibility = View.GONE
            outboxBar.addView(label("\u25CB", 14f, pal.warn), lp(WRAP, WRAP, 0f, 0, 0, dp(10), 0))
            outboxBar.addView(outboxText, lp(0, WRAP, 1f))
            outboxBar.addView(label("Outbox", 14f, pal.accent, true).apply {
                setOnClickListener { push { NearbyScreen() } }
            })
            val outboxWrap = LinearLayout(ctx).apply {
                setBackgroundColor(pal.bg)
                setPadding(dp(16), 0, dp(16), dp(8))
                addView(outboxBar, lp(MATCH, WRAP))
            }

            list.divider = ColorDrawable(pal.border)
            list.dividerHeight = dp(1)
            list.setSelector(android.R.color.transparent)
            list.setBackgroundColor(pal.bg)
            list.adapter = listAdapter
            list.setOnItemClickListener { _, _, pos, _ ->
                val it = items.getOrNull(pos)
                if (it is MeshRuntime.Convo) push { ChatScreen(it.key) }
            }
            list.setOnItemLongClickListener { _, _, pos, _ ->
                val c = items.getOrNull(pos)
                if (c is MeshRuntime.Convo) {
                    Toast.makeText(ctx, c.title + (if (isNearby(c.peer)) " is nearby" else ""), Toast.LENGTH_SHORT).show()
                    if (c.peer != null && !c.provisional) showConvoActions(c)
                }
                true
            }

            val fab = label("\u270E", 24f, pal.mineText, true).apply {
                gravity = Gravity.CENTER
                background = Ui.oval(pal.accent)
                contentDescription = "New chat"
                setOnClickListener { showNewChatSheet() }
            }

            return FrameLayout(ctx).apply {
                setBackgroundColor(pal.bg)
                val inner = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(pal.bg)
                    addView(homeHeader(), lp(MATCH, dp(64)))
                    addView(divider())
                    addView(searchWrap)
                    addView(filterScroll)
                    addView(outboxWrap)
                    addView(banner, lp(MATCH, dp(44), 0f, dp(16), dp(8), dp(16), dp(8)))
                    addView(emptyHolder, lp(MATCH, WRAP))
                    addView(list, lp(MATCH, 0, 1f))
                }
                addView(inner, FrameLayout.LayoutParams(MATCH, MATCH))
                addView(fab, FrameLayout.LayoutParams(dp(60), dp(60), Gravity.RIGHT or Gravity.BOTTOM).apply {
                    setMargins(dp(16), dp(16), dp(20), dp(20))
                })
            }
        }

        private fun homeHeader(): LinearLayout {
            val pill = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = Ui.round(pal.surfaceHigh, dp(18).toFloat())
                setPadding(dp(12), dp(6), dp(14), dp(6))
                addView(meshDot, lp(dp(8), dp(8), 0f, 0, 0, dp(8), 0))
                addView(statusTv)
            }
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(pal.bar)
                setPadding(dp(16), 0, dp(12), 0)
                addView(label("Halo", 30f, pal.text, true), lp(WRAP, WRAP, 0f, 0, 0, dp(10), 0))
                addView(pill, lp(WRAP, WRAP))
                addView(View(ctx), lp(0, dp(1), 1f))
                addView(label("\u2315", 22f, pal.text).apply {
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    setOnClickListener { searchEt.requestFocus() }
                })
                myAvatar.setOnClickListener { push { ProfileScreen() } }
                addView(myAvatar, lp(dp(36), dp(36), 0f, dp(6), 0, 0, 0))
            }
        }

        private fun sectionView(text: String): View = label(text, 12f, pal.sub, true).apply {
            layoutParams = AbsListView.LayoutParams(MATCH, WRAP)
            setPadding(dp(16), dp(14), dp(16), dp(8))
            letterSpacing = 0.08f
            setBackgroundColor(pal.bg)
        }

        private fun showConvoActions(c: MeshRuntime.Convo) {
            val fp = c.key
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(10), dp(20), dp(4))
            }
            var dialogRef: AlertDialog? = null
            fun item(text: String, action: () -> Unit) {
                box.addView(button(text, false) {
                    action()
                    dialogRef?.dismiss()
                }, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(8)))
            }
            item(if (c.pinned) "Unpin" else "Pin to top") { MeshRuntime.setPinned(fp, !c.pinned) }
            item(if (c.muted) "Unmute" else "Mute notifications") { MeshRuntime.setMuted(fp, !c.muted) }
            item(if (c.archived) "Move out of archive" else "Archive") { MeshRuntime.setArchived(fp, !c.archived) }
            item(if (c.saved) "Remove from contacts" else "Save contact") { MeshRuntime.setSaved(fp, !c.saved) }

            dialogRef = AlertDialog.Builder(ctx)
                .setTitle(c.title)
                .setView(box)
                .setNegativeButton("Close", null)
                .show()
        }

        private fun showEmpty(kind: Int) {
            if (kind == emptyKind) return
            emptyKind = kind
            emptyHolder.removeAllViews()
            val view = when (kind) {
                IconView.BT_OFF -> emptyState(
                    kind, "Bluetooth is off",
                    "Halo works over Bluetooth with no internet. Turn it on to see nearby phones.",
                    "Turn on Bluetooth",
                ) {
                    try {
                        startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                    } catch (_: Throwable) {
                        startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                    }
                }
                IconView.SEARCH -> emptyState(
                    kind, "Nothing found", "Try another name or check the Archived filter.",
                )
                else -> emptyState(
                    kind, "No chats yet", "Add a contact or open Nearby to find phones around you.", "Open Nearby",
                ) { push { NearbyScreen() } }
            }
            emptyHolder.addView(view, FrameLayout.LayoutParams(MATCH, WRAP))
        }

        private fun applyFilter() {
            val all = try { MeshRuntime.conversations() } catch (_: Throwable) { emptyList() }
            val filtered = all.filter { c ->
                val matchesChip = when (filterMode) {
                    1 -> c.unread > 0 && !c.archived
                    2 -> c.saved && !c.archived
                    3 -> (isNearby(c.peer) || c.key == "public") && !c.archived
                    4 -> c.archived
                    else -> !c.archived
                }
                val matchesSearch = searchQuery.isEmpty() ||
                    c.title.lowercase().contains(searchQuery) ||
                    c.preview.lowercase().contains(searchQuery)
                matchesChip && matchesSearch
            }
            val rows = ArrayList<Any>()
            val pinned = filtered.filter { it.pinned }
            val rest = filtered.filter { !it.pinned }
            if (pinned.isNotEmpty()) {
                rows.add(SectionHeader("PINNED"))
                rows.addAll(pinned)
            }
            if (rest.isNotEmpty()) {
                rows.add(SectionHeader("ALL CHATS \u00b7 ${rest.size}"))
                rows.addAll(rest)
            }
            items = rows
            listAdapter.notifyDataSetChanged()
            if (filtered.isNotEmpty()) {
                emptyHolder.visibility = View.GONE
            } else {
                emptyHolder.visibility = View.VISIBLE
                showEmpty(
                    when {
                        !MeshRuntime.bluetoothEnabled() -> IconView.BT_OFF
                        searchQuery.isNotEmpty() -> IconView.SEARCH
                        else -> IconView.CHAT
                    }
                )
            }
        }

        private fun row(c: MeshRuntime.Convo): View {
            val av = AvatarView(ctx)
            if (c.peer == null) av.special("#", pal.accent) else {
                av.set(c.title, c.key, c.peer.avatar)
                av.plain(pal)
            }
            val nearby = isNearby(c.peer)

            val titleRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(label(c.title, 16f, pal.text, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                if (c.saved) addView(label(" \u2605", 12f, pal.accent))
                if (c.pinned) addView(label(" \u2191", 12f, pal.accent))
                if (c.muted) addView(label(" mute", 10f, pal.sub))
                if (c.verified) addView(label(" \u2713", 11f, pal.ok))
            }
            val preview = label(c.preview, 14f, if (c.unread > 0) pal.text else pal.sub).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }
            val mid = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleRow)
                addView(preview, lp(MATCH, WRAP, 0f, 0, dp(8), 0, 0))
            }
            val right = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
                addView(label(Ui.timeText(c.ts), 12f, pal.sub))
                if (c.unread > 0 || nearby) {
                    val marks = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        if (c.unread > 0) {
                            addView(label(c.unread.toString(), 12f, pal.unreadText, true).apply {
                                gravity = Gravity.CENTER
                                minWidth = dp(20)
                                setPadding(dp(6), dp(2), dp(6), dp(2))
                                background = Ui.round(pal.unreadBg, dp(10).toFloat())
                            })
                        }
                        if (nearby) addView(View(ctx).apply { background = Ui.oval(pal.nearby) }, lp(dp(8), dp(8), 0f, dp(8), 0, 0, 0))
                    }
                    addView(marks, lp(WRAP, WRAP, 0f, 0, dp(8), 0, 0))
                }
            }
            return LinearLayout(ctx).apply {
                layoutParams = AbsListView.LayoutParams(MATCH, dp(72))
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(pal.bar)
                setPadding(dp(16), 0, dp(16), 0)
                addView(av, lp(dp(48), dp(48), 0f, 0, 0, dp(12), 0))
                addView(mid, lp(0, WRAP, 1f))
                addView(right, lp(WRAP, WRAP, 0f, dp(8), 0, 0, 0))
                addView(label("\u203A", 20f, pal.sub), lp(WRAP, WRAP, 0f, dp(6), 0, 0, 0))
            }
        }

        override fun refresh() {
            MeshRuntime.openConv = null
            styleChip(chipAll, "All", filterMode == 0) { filterMode = 0; refresh() }
            styleChip(chipUnread, "Unread", filterMode == 1) { filterMode = 1; refresh() }
            styleChip(chipSaved, "Saved", filterMode == 2) { filterMode = 2; refresh() }
            styleChip(chipNearby, "Nearby", filterMode == 3) { filterMode = 3; refresh() }
            styleChip(chipArchived, "Archived", filterMode == 4) { filterMode = 4; refresh() }

            val on = MeshRuntime.running
            val peerCount = try { MeshRuntime.peers().count { isNearby(it) } } catch (_: Throwable) { 0 }
            meshDot.background = Ui.oval(if (on && peerCount > 0) pal.nearby else if (on) pal.warn else pal.sub)
            statusTv.text = when {
                !on -> "Mesh off"
                peerCount == 0 -> "Scanning for peers"
                else -> "Mesh active \u00b7 $peerCount peer" + (if (peerCount == 1) "" else "s")
            }
            myAvatar.set(MeshRuntime.name.ifBlank { "Me" }, MeshRuntime.fingerprint(), MeshRuntime.avatar)
            myAvatar.plain(pal)
            val queued = try { MeshRuntime.queuedCount() } catch (_: Throwable) { 0 }
            outboxBar.visibility = if (queued > 0) View.VISIBLE else View.GONE
            outboxText.text = "$queued message" + (if (queued == 1) "" else "s") + " waiting for a carrier"
            applyFilter()
            val upd = try { Updater.available(ctx) } catch (_: Throwable) { false }
            banner.visibility = if (upd) View.VISIBLE else View.GONE
            if (upd) banner.text = if (Updater.busy) Updater.status else "New version available (build ${Updater.latestBuild}). Tap to update"
        }
    }
    // ================= CHAT: grouped bubbles, replies, reactions, delivery state =================

    inner class ChatScreen(private val conv: String) : Screen {
        private val isPublic = conv == "public"
        private var items: List<ChatItem> = emptyList()
        private var replyTarget: Msg? = null
        private val av = AvatarView(ctx)
        private val titleTv = label("", 18f, pal.text, true)
        private val subTv = label("", 14f, pal.sub)
        private val list = ListView(ctx)
        private val replyBar = LinearLayout(ctx)
        private val replyLabelTv = label("", 14f, pal.sub)
        private val input = object : EditText(ctx) {
            override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
                val ic = super.onCreateInputConnection(outAttrs) ?: return null
                outAttrs.contentMimeTypes = arrayOf("image/gif", "image/png", "image/jpeg", "image/webp")
                return object : InputConnectionWrapper(ic, true) {
                    override fun commitContent(info: InputContentInfo, flags: Int, opts: Bundle?): Boolean {
                        if (Build.VERSION.SDK_INT >= 25 && (flags and InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0) {
                            try { info.requestPermission() } catch (_: Throwable) { return false }
                        }
                        val uri = info.contentUri
                        runOnUiThread { sendPickedImageOrGif(conv, uri) }
                        return true
                    }
                }
            }
        }
        private val typingTv = label("", 12f, pal.sub).apply {
            setPadding(dp(16), 0, dp(16), 0)
            gravity = Gravity.CENTER_VERTICAL
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.ITALIC)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        private val waitingTv = label("Waiting to be carried", 12f, pal.sub).apply {
            setPadding(dp(16), 0, dp(16), 0)
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        private val plane = PlaneView(ctx, pal.sub)
        private val sendBtn = FrameLayout(ctx).apply {
            background = Ui.oval(pal.surfaceHigh)
            contentDescription = "Send"
            addView(plane, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            setOnClickListener { doSend() }
        }
        private val waves = VoiceWavesView(ctx, pal.text)
        private val voiceBtn = FrameLayout(ctx).apply {
            background = Ui.oval(pal.surfaceHigh)
            contentDescription = "Voice message"
            addView(waves, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            setOnClickListener { toggleVoiceRecord() }
        }
        private val attachBtn = FrameLayout(ctx).apply {
            background = Ui.oval(pal.surfaceHigh)
            contentDescription = "Attach"
            addView(label("+", 22f, pal.text, true).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
            setOnClickListener { showAttachSheet() }
        }
        private var recorder: MediaRecorder? = null
        private var recordFile: File? = null
        private var recordStartMs = 0L
        private val recordTick = object : Runnable {
            override fun run() {
                if (recorder == null) return
                val sec = ((System.currentTimeMillis() - recordStartMs) / 1000L).toInt()
                input.hint = "Recording 0:%02d\u2026 tap waves to send".format(sec)
                handler.postDelayed(this, 500)
            }
        }

        private val listAdapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(p: Int): Any = items[p]
            override fun getItemId(p: Int) = when (val it = items[p]) {
                is ChatItem.Day -> -1L - it.ts / 86_400_000L
                is ChatItem.MsgRow -> it.msg.id
            }
            override fun getView(p: Int, v: View?, parent: ViewGroup?): View {
                val cur = items[p]
                if (cur is ChatItem.Day) return dayView(cur.ts)
                val m = (cur as ChatItem.MsgRow).msg
                return bubble((items.getOrNull(p - 1) as? ChatItem.MsgRow)?.msg, m, (items.getOrNull(p + 1) as? ChatItem.MsgRow)?.msg)
            }
        }

        override val root: View = build()

        private fun setSendEnabled(enabled: Boolean) {
            sendBtn.background = Ui.oval(if (enabled) pal.accent else pal.surfaceHigh)
            plane.tint = if (enabled) pal.mineText else pal.sub
        }

        private fun build(): View {
            val header = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(pal.bar)
                setPadding(dp(16), 0, dp(16), 0)
                addView(label("\u2190", 24f, pal.text).apply {
                    setPadding(0, 0, dp(8), 0)
                    setOnClickListener { pop() }
                })
                addView(av, lp(dp(40), dp(40), 0f, 0, 0, dp(12), 0))
                val col = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(titleTv)
                    addView(subTv)
                }
                addView(col, lp(0, WRAP, 1f))
                if (!isPublic) {
                    addView(label("\u24D8", 22f, pal.text).apply {
                        setPadding(dp(10), dp(10), dp(6), dp(10))
                        setOnClickListener { push { PeerScreen(conv) } }
                    })
                    isClickable = true
                    setOnClickListener { push { PeerScreen(conv) } }
                }
            }

            list.divider = null
            list.setSelector(android.R.color.transparent)
            list.isStackFromBottom = true
            list.transcriptMode = ListView.TRANSCRIPT_MODE_ALWAYS_SCROLL
            list.setBackgroundColor(pal.bg)
            list.setPadding(dp(16), dp(8), dp(16), dp(8))
            list.clipToPadding = false
            list.adapter = listAdapter
            list.setOnItemLongClickListener { _, _, pos, _ ->
                val it = items.getOrNull(pos)
                if (it is ChatItem.MsgRow) showMessageActions(it.msg)
                true
            }

            replyBar.orientation = LinearLayout.HORIZONTAL
            replyBar.gravity = Gravity.CENTER_VERTICAL
            replyBar.setBackgroundColor(pal.surfaceHigh)
            replyBar.setPadding(dp(12), 0, dp(12), 0)
            replyBar.visibility = View.GONE
            replyBar.addView(View(ctx).apply { setBackgroundColor(pal.accent) }, lp(dp(4), dp(40), 0f, 0, 0, dp(8), 0))
            replyLabelTv.maxLines = 1
            replyLabelTv.ellipsize = TextUtils.TruncateAt.END
            replyBar.addView(replyLabelTv, lp(0, WRAP, 1f))
            replyBar.addView(label("\u2715", 16f, pal.sub).apply {
                setPadding(dp(8), dp(2), dp(4), dp(2))
                setOnClickListener { setReplyTarget(null) }
            })

            input.hint = "Message"
            input.setTextColor(pal.text)
            input.setHintTextColor(pal.sub)
            input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            input.maxLines = 1
            input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            input.filters = arrayOf(InputFilter.LengthFilter(800))
            input.background = Ui.round(pal.field, dp(20).toFloat())
            input.setPadding(dp(16), 0, dp(16), 0)
            input.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    setSendEnabled(s?.isNotEmpty() == true)
                    if (!isPublic) MeshRuntime.noteTyping(conv, s?.toString() ?: "")
                }
            })

            val inputRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(pal.bar)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                addView(attachBtn, lp(dp(38), dp(38), 0f, 0, 0, dp(6), 0))
                addView(input, lp(0, dp(40), 1f, 0, 0, dp(6), 0))
                addView(voiceBtn, lp(dp(38), dp(38), 0f, 0, 0, dp(6), 0))
                addView(sendBtn, lp(dp(40), dp(40)))
            }

            return LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(pal.bg)
                addView(header, lp(MATCH, dp(64)))
                addView(divider())
                addView(list, lp(MATCH, 0, 1f))
                addView(typingTv, lp(MATCH, dp(24)))
                addView(waitingTv, lp(MATCH, dp(24)))
                addView(replyBar, lp(MATCH, dp(56)))
                addView(divider())
                addView(inputRow)
            }
        }

        private fun showAttachSheet() {
            if (isPublic) {
                Toast.makeText(ctx, "GIFs, videos and voice messages work in private chats", Toast.LENGTH_SHORT).show()
                return
            }
            val options = arrayOf("Photo or GIF", "Choose video", "Record short video")
            AlertDialog.Builder(ctx)
                .setTitle("Send media over mesh")
                .setItems(options) { _, which ->
                    pendingMediaConv = conv
                    when (which) {
                        0 -> {
                            val i = Intent(Intent.ACTION_GET_CONTENT).apply {
                                type = "image/*"
                                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/gif", "image/jpeg", "image/png", "image/webp"))
                                addCategory(Intent.CATEGORY_OPENABLE)
                            }
                            try { startActivityForResult(Intent.createChooser(i, "Pick GIF or photo"), 8) } catch (_: Throwable) {}
                        }
                        1 -> {
                            val i = Intent(Intent.ACTION_GET_CONTENT).apply {
                                type = "video/*"
                                addCategory(Intent.CATEGORY_OPENABLE)
                            }
                            try { startActivityForResult(Intent.createChooser(i, "Pick video"), 9) } catch (_: Throwable) {}
                        }
                        else -> {
                            val i = Intent(MediaStore.ACTION_VIDEO_CAPTURE).apply {
                                putExtra(MediaStore.EXTRA_DURATION_LIMIT, 12)
                                putExtra(MediaStore.EXTRA_VIDEO_QUALITY, 0)
                            }
                            try { startActivityForResult(i, 9) } catch (_: Throwable) {
                                Toast.makeText(ctx, "No camera app available", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
                .show()
        }

        @Suppress("DEPRECATION")
        private fun toggleVoiceRecord() {
            if (isPublic) {
                Toast.makeText(ctx, "Voice messages work in private chats", Toast.LENGTH_SHORT).show()
                return
            }
            val active = recorder
            if (active != null) {
                handler.removeCallbacks(recordTick)
                recorder = null
                voiceBtn.background = Ui.oval(pal.surfaceHigh)
                waves.tint = pal.text
                input.hint = "Message"
                val durMs = (System.currentTimeMillis() - recordStartMs).toInt().coerceAtLeast(1)
                val f = recordFile
                recordFile = null
                try { active.stop() } catch (_: Throwable) {}
                try { active.release() } catch (_: Throwable) {}
                if (f != null && f.exists() && durMs >= 600) {
                    val bytes = try { f.readBytes() } catch (_: Throwable) { ByteArray(0) }
                    f.delete()
                    if (bytes.isNotEmpty()) {
                        val (ok, msg) = MeshRuntime.sendMedia(conv, Messenger.MEDIA_VOICE, "audio/mp4", bytes, durMs)
                        if (!ok) Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                    }
                } else {
                    f?.delete()
                    Toast.makeText(ctx, "Hold/record at least 1 second", Toast.LENGTH_SHORT).show()
                }
                return
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 101)
                return
            }
            val out = File(cacheDir, "voice_${System.currentTimeMillis()}.m4a")
            val mr = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else MediaRecorder()
            try {
                mr.setAudioSource(MediaRecorder.AudioSource.MIC)
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mr.setAudioSamplingRate(16_000)
                mr.setAudioEncodingBitRate(16_000)
                mr.setOutputFile(out.absolutePath)
                mr.prepare()
                mr.start()
                recorder = mr
                recordFile = out
                recordStartMs = System.currentTimeMillis()
                voiceBtn.background = Ui.oval(pal.err)
                waves.tint = pal.mineText
                recordTick.run()
            } catch (_: Throwable) {
                try { mr.release() } catch (_: Throwable) {}
                out.delete()
                Toast.makeText(ctx, "Couldn't start microphone", Toast.LENGTH_SHORT).show()
            }
        }

        private fun togglePlayVoice(path: String) {
            if (activeVoicePath == path && activePlayer?.isPlaying == true) {
                try { activePlayer?.stop(); activePlayer?.release() } catch (_: Throwable) {}
                activePlayer = null
                activeVoicePath = ""
                refresh()
                return
            }
            try { activePlayer?.stop(); activePlayer?.release() } catch (_: Throwable) {}
            activePlayer = null
            activeVoicePath = ""
            val f = File(path)
            if (!f.exists()) { Toast.makeText(ctx, "Audio file missing", Toast.LENGTH_SHORT).show(); return }
            try {
                val mp = MediaPlayer().apply {
                    setDataSource(f.absolutePath)
                    setOnCompletionListener {
                        it.release()
                        if (activePlayer === it) {
                            activePlayer = null
                            activeVoicePath = ""
                            runOnUiThread { try { refresh() } catch (_: Throwable) {} }
                        }
                    }
                    prepare()
                    start()
                }
                activePlayer = mp
                activeVoicePath = path
                refresh()
            } catch (_: Throwable) {
                Toast.makeText(ctx, "Couldn't play voice message", Toast.LENGTH_SHORT).show()
            }
        }

        private fun playVideoDialog(path: String) {
            val f = File(path)
            if (!f.exists()) { Toast.makeText(ctx, "Video file missing", Toast.LENGTH_SHORT).show(); return }
            val vv = VideoView(ctx).apply {
                setVideoURI(Uri.fromFile(f))
                setOnPreparedListener { it.isLooping = true; start() }
            }
            AlertDialog.Builder(ctx)
                .setView(vv)
                .setPositiveButton("Close") { d, _ -> try { vv.stopPlayback() } catch (_: Throwable) {}; d.dismiss() }
                .setOnDismissListener { try { vv.stopPlayback() } catch (_: Throwable) {} }
                .show()
        }

        private fun dayView(ts: Long): View = label(Ui.dayText(ts), 12f, pal.sub, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(16))
            layoutParams = AbsListView.LayoutParams(MATCH, WRAP)
        }

        private fun setReplyTarget(m: Msg?) {
            replyTarget = m
            if (m == null) {
                replyBar.visibility = View.GONE
            } else {
                val who = if (m.mine) "You" else m.author
                replyLabelTv.text = "Replying to $who: ${m.text}"
                replyBar.visibility = View.VISIBLE
                input.requestFocus()
            }
        }

        private fun showMessageActions(m: Msg) {
            val quickEmojis = arrayOf("\uD83D\uDC4D", "\u2764\uFE0F", "\uD83D\uDE02", "\uD83D\uDD25", "\uD83D\uDC4F", "\uD83D\uDE2E")
            val container = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(6))
            }
            val emojiRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            var dialogRef: AlertDialog? = null
            for (em in quickEmojis) {
                val chip = label(em, 22f, pal.text).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    setOnClickListener {
                        MeshRuntime.sendReaction(conv, m, em)
                        dialogRef?.dismiss()
                    }
                }
                emojiRow.addView(chip, lp(WRAP, WRAP, 1f))
            }
            container.addView(emojiRow, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(12)))
            container.addView(button("Reply", false) {
                setReplyTarget(m)
                dialogRef?.dismiss()
            }, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(8)))
            container.addView(button("Copy text", false) {
                copyText("message", m.text, "Copied")
                dialogRef?.dismiss()
            }, lp(MATCH, WRAP, 0f, 0, 0, 0, dp(8)))
            container.addView(button("Delete message", false) {
                MeshRuntime.deleteMessage(m.id)
                dialogRef?.dismiss()
            }, lp(MATCH, WRAP))

            dialogRef = AlertDialog.Builder(ctx)
                .setTitle("Message actions")
                .setView(container)
                .setNegativeButton("Close", null)
                .show()
        }
        private fun bubble(prev: Msg?, m: Msg, next: Msg?): View {
            val max = (resources.displayMetrics.widthPixels * 0.75f).toInt()
            val samePrev = prev != null && prev.mine == m.mine && prev.afp == m.afp && (m.ts - prev.ts) < 90_000L
            val sameNext = next != null && next.mine == m.mine && next.afp == m.afp && (next.ts - m.ts) < 90_000L

            val bigR = dp(12).toFloat()
            val smallR = dp(4).toFloat()
            val bgColor = if (m.mine) pal.mine else Color.TRANSPARENT
            val shape = if (m.mine) {
                Ui.bubbleShape(
                    bgColor,
                    topLeft = bigR,
                    topRight = if (samePrev) smallR else bigR,
                    bottomRight = if (sameNext) smallR else bigR,
                    bottomLeft = bigR,
                )
            } else {
                Ui.bubbleShape(
                    bgColor,
                    topLeft = if (samePrev) smallR else bigR,
                    topRight = bigR,
                    bottomRight = bigR,
                    bottomLeft = if (sameNext) smallR else bigR,
                )
            }

            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                if (m.mine) setPadding(dp(12), dp(10), dp(12), dp(8))
                else setPadding(0, dp(2), 0, 0)
                background = shape
                setOnLongClickListener { showMessageActions(m); true }
            }

            if (isPublic && !m.mine && !samePrev) {
                col.addView(
                    label(m.author, 12f, Ui.avatarColor(m.afp), true).apply {
                        maxWidth = max
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    lp(WRAP, WRAP, 0f, 0, 0, 0, dp(2)),
                )
            }

            if (m.replyToText.isNotEmpty()) {
                val quoteBox = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    background = Ui.round(if (m.mine) pal.quoteMine else pal.quoteTheirs, dp(6).toFloat())
                }
                val qColor = if (m.mine) 0xEEFFFFFF.toInt() else pal.text
                val qBodyColor = if (m.mine) 0xCCFFFFFF.toInt() else pal.sub
                quoteBox.addView(label(m.replyToAuthor.ifEmpty { "Message" }, 14f, qColor, true))
                quoteBox.addView(label(m.replyToText, 14f, qBodyColor).apply {
                    maxWidth = max - dp(24)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                col.addView(quoteBox, lp(WRAP, WRAP, 0f, 0, 0, 0, dp(8)))
            }

            if (m.mediaKind == Messenger.MEDIA_GIF && m.mediaPath.isNotEmpty()) {
                val f = File(m.mediaPath)
                if (f.exists()) {
                    val iv = ImageView(ctx).apply {
                        adjustViewBounds = true
                        maxWidth = max - dp(24)
                        maxHeight = dp(240)
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    }
                    try {
                        if (Build.VERSION.SDK_INT >= 28) {
                            val dr = ImageDecoder.decodeDrawable(ImageDecoder.createSource(f))
                            iv.setImageDrawable(dr)
                            if (dr is AnimatedImageDrawable) dr.start()
                        } else {
                            iv.setImageBitmap(BitmapFactory.decodeFile(f.absolutePath))
                        }
                        col.addView(iv, lp(WRAP, WRAP, 0f, 0, 0, 0, dp(4)))
                    } catch (_: Throwable) {
                        col.addView(label(m.text, 16f, if (m.mine) pal.mineText else pal.themText), lp(WRAP, WRAP))
                    }
                } else {
                    col.addView(label(m.text, 16f, if (m.mine) pal.mineText else pal.themText), lp(WRAP, WRAP))
                }
            } else if (m.mediaKind == Messenger.MEDIA_VOICE && m.mediaPath.isNotEmpty()) {
                val playing = activeVoicePath == m.mediaPath && activePlayer?.isPlaying == true
                val sec = maxOf(1, m.mediaDuration / 1000)
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                    val fg = if (m.mine) pal.mineText else pal.themText
                    addView(label(if (playing) "\u23F8" else "\u25B6", 18f, fg, true), lp(WRAP, WRAP, 0f, 0, 0, dp(8), 0))
                    addView(VoiceWavesView(ctx, fg), lp(dp(54), dp(22), 0f, 0, 0, dp(8), 0))
                    addView(label("0:%02d".format(sec), 13f, fg))
                    setOnClickListener { togglePlayVoice(m.mediaPath) }
                }
                col.addView(row, lp(WRAP, WRAP))
            } else if (m.mediaKind == Messenger.MEDIA_VIDEO && m.mediaPath.isNotEmpty()) {
                val fg = if (m.mine) pal.mineText else pal.themText
                val kb = maxOf(1, m.mediaSize / 1024)
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(8), dp(10), dp(8))
                    background = Ui.round(if (m.mine) pal.quoteMine else pal.surfaceHigh, dp(8).toFloat())
                    addView(label("\u25B6", 18f, fg, true), lp(WRAP, WRAP, 0f, 0, 0, dp(8), 0))
                    addView(label("Video \u00b7 $kb KB", 15f, fg, true))
                    setOnClickListener { playVideoDialog(m.mediaPath) }
                }
                col.addView(row, lp(WRAP, WRAP))
            } else {
                col.addView(label(m.text, 16f, if (m.mine) pal.mineText else pal.themText).apply {
                    maxWidth = max
                    setTextIsSelectable(true)
                }, lp(WRAP, WRAP))
            }

            var metaBelow: LinearLayout? = null
            if (!sameNext || m.reactions.isNotEmpty()) {
                // Single tick = handed to a phone; double tick = the peer confirmed arrival.
                // Store-and-forward has no read state, so there is deliberately no read receipt.
                val meta = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = if (m.mine) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.START or Gravity.CENTER_VERTICAL
                    if (!m.mine) {
                        background = Ui.round(pal.surfaceHigh, dp(12).toFloat())
                        setPadding(dp(8), dp(3), dp(8), dp(3))
                    }
                }
                if (!m.mine && m.hops >= 0) {
                    val hopText = if (m.hops == 0) "direct" else if (m.hops == 1) "1 hop" else "${m.hops} hops"
                    meta.addView(label(hopText, 12f, pal.sub), lp(WRAP, WRAP, 0f, 0, 0, dp(6), 0))
                }
                meta.addView(label(Ui.timeText(m.ts), 12f, if (m.mine) pal.mineText else pal.sub))
                if (m.mine && m.priv) {
                    val state = when {
                        m.status == "failed" -> TickView.FAIL to pal.err
                        m.delivered || m.status == "delivered" -> TickView.CHECK2 to pal.ok
                        m.status == "sent" -> TickView.CHECK to pal.warn
                        else -> TickView.CLOCK to pal.warn
                    }
                    meta.addView(TickView(ctx, state.first, state.second), lp(dp(12), dp(12), 0f, dp(4), 0, 0, 0))
                }
                if (m.mine) {
                    col.addView(meta, lp(WRAP, WRAP, 0f, 0, dp(2), 0, 0).apply { gravity = Gravity.END })
                } else {
                    metaBelow = meta
                }
            }

            val stackCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = if (m.mine) Gravity.END else Gravity.START
                addView(col, lp(WRAP, WRAP))
                metaBelow?.let { addView(it, lp(WRAP, WRAP, 0f, 0, dp(4), 0, 0)) }
            }

            if (m.mine && m.priv && m.status == "sent" && !m.delivered && m.couriers > 0) {
                val carried = if (m.couriers == 1) "Carried by 1 courier" else "Carried by ${m.couriers} couriers"
                stackCol.addView(label(carried, 12f, pal.sub), lp(WRAP, WRAP, 0f, 0, dp(2), 0, 0))
            }

            if (m.status == "failed" && m.mine && m.priv) {
                stackCol.addView(label("Retry", 12f, pal.err, true).apply {
                    setOnClickListener {
                        MeshRuntime.deleteMessage(m.id)
                        MeshRuntime.sendPrivate(conv, m.text, null)
                    }
                }, lp(WRAP, WRAP, 0f, 0, dp(2), 0, 0))
            }

            if (m.reactions.isNotEmpty()) {
                val rxRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = if (m.mine) Gravity.END else Gravity.START
                }
                for (chunk in m.reactions.split("|")) {
                    val parts = chunk.split(":", limit = 2)
                    if (parts.size == 2 && parts[0].isNotBlank()) {
                        val count = parts[1].split(",").count { it.isNotBlank() }.coerceAtLeast(1)
                        val pill = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            background = Ui.round(pal.surfaceHigh, dp(12).toFloat())
                            setPadding(dp(8), 0, dp(8), 0)
                            addView(label(parts[0], 14f, pal.text))
                            if (count > 1) addView(label(count.toString(), 12f, pal.sub), lp(WRAP, WRAP, 0f, dp(4), 0, 0, 0))
                            setOnClickListener { MeshRuntime.sendReaction(conv, m, parts[0]) }
                        }
                        rxRow.addView(pill, lp(WRAP, dp(24), 0f, 0, 0, dp(4), 0))
                    }
                }
                // Pulled 8dp toward the bubble's tail side.
                stackCol.addView(
                    rxRow,
                    lp(WRAP, WRAP, 0f, if (m.mine) 0 else -dp(8), dp(4), if (m.mine) -dp(8) else 0, 0),
                )
            }

            return LinearLayout(ctx).apply {
                layoutParams = AbsListView.LayoutParams(MATCH, WRAP)
                orientation = LinearLayout.HORIZONTAL
                gravity = if (m.mine) Gravity.END else Gravity.START
                val topPad = if (samePrev) dp(2) else dp(8)
                val botPad = if (sameNext) dp(2) else dp(8)
                setPadding(0, topPad, 0, botPad)
                addView(stackCol, lp(WRAP, WRAP))
            }
        }

        private fun doSend() {
            val t = input.text.toString().trim()
            if (t.isEmpty()) return
            val target = replyTarget
            val ok = if (isPublic) MeshRuntime.sendPublic(t, target) else MeshRuntime.sendPrivate(conv, t, target)
            if (ok) {
                input.setText("")
                setReplyTarget(null)
            } else {
                Toast.makeText(ctx, "Mesh is off. Turn it on from your profile.", Toast.LENGTH_SHORT).show()
            }
        }

        override fun refresh() {
            val moved = MeshRuntime.rekeyed(conv)
            if (!isPublic && moved != null) {
                replaceTop { ChatScreen(moved) }
                return
            }
            MeshRuntime.openConv = conv
            MeshRuntime.markRead(conv)
            val msgs = MeshRuntime.messages(conv)
            val built = ArrayList<ChatItem>()
            var lastDay = Long.MIN_VALUE
            for (m in msgs) {
                val day = m.ts / 86_400_000L
                if (day != lastDay) {
                    built.add(ChatItem.Day(m.ts))
                    lastDay = day
                }
                built.add(ChatItem.MsgRow(m))
            }
            items = built
            listAdapter.notifyDataSetChanged()

            if (isPublic) {
                av.special("#", pal.accent)
                titleTv.text = "Public room"
                subTv.text = "Everyone nearby can read this"
                subTv.setTextColor(pal.sub)
                typingTv.visibility = View.GONE
            } else {
                val p = MeshRuntime.peer(conv)
                val provisional = p?.provisional == true
                if (p != null) {
                    av.set(p.name, conv, p.avatar)
                    av.plain(pal)
                } else {
                    av.set("?", conv, null)
                    av.plain(pal)
                }
                titleTv.text = p?.name ?: "Unknown"
                val nearby = isNearby(p)
                val relay = MeshRuntime.relayFor(conv)
                var sub = when {
                    provisional -> "not paired yet"
                    nearby -> "nearby"
                    p != null && p.lastSeen > 0 ->
                        "last seen " + Ui.ago(System.currentTimeMillis() - p.lastSeen) +
                            (if (relay.isNotEmpty()) " \u00b7 via $relay" else " \u00b7 direct")
                    else -> "offline"
                }
                if (!provisional && MeshRuntime.isVerified(conv)) sub += " \u00b7 verified"
                subTv.text = sub
                subTv.setTextColor(if (nearby && !provisional) pal.ok else pal.sub)
                val t = MeshRuntime.typingFor(conv)
                if (t != null) {
                    val who = p?.name ?: "They"
                    typingTv.text = if (t.isEmpty()) "$who is typing\u2026" else "$who: $t"
                    typingTv.visibility = View.VISIBLE
                } else {
                    typingTv.visibility = View.GONE
                }
            }
            waitingTv.visibility = if (msgs.any { it.mine && it.priv && it.status == "sending" }) View.VISIBLE else View.GONE
            setSendEnabled(input.text?.isNotEmpty() == true)
        }
    }

    // ================= ONBOARDING: permissions and first start =================

    inner class OnboardingScreen : Screen {
        override val root: View = build()

        private fun permRow(title: String, body: String): LinearLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(title, 16f, pal.text, true))
                addView(label(body, 13f, pal.sub))
            }
            addView(col, lp(0, WRAP, 1f))
            addView(label("\u2713", 18f, pal.ok, true).apply { setPadding(dp(8), 0, dp(8), 0) })
        }

        private fun build(): View {
            val mark = label("H", 34f, pal.mineText, true).apply {
                gravity = Gravity.CENTER
                background = Ui.round(pal.accent, dp(20).toFloat())
            }
            val body = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(pal.bg)
                setPadding(dp(24), dp(40), dp(24), dp(24))
                addView(mark, lp(dp(72), dp(72)))
                addView(label("Halo", 32f, pal.text, true), lp(WRAP, WRAP, 0f, 0, dp(20), 0, 0))
                addView(label("Offline messaging over Bluetooth. No internet, no accounts.", 15f, pal.sub), lp(MATCH, WRAP, 0f, 0, dp(6), 0, 0))
                addView(label("STEP 1 OF 2", 12f, pal.accent, true), lp(WRAP, WRAP, 0f, 0, dp(24), 0, dp(8)))
                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = Ui.round(pal.surface, dp(12).toFloat())
                    addView(permRow("Bluetooth", "Find and talk to phones around you"))
                    addView(divider())
                    addView(permRow("Nearby devices", "Connect directly, no internet needed"))
                    addView(divider())
                    addView(permRow("Notifications", "Know when a message arrives"))
                }
                addView(card, lp(MATCH, WRAP))
                addView(button("Start mesh", true) {
                    try { requestPermissions(needed(), 1) } catch (_: Throwable) { startMesh() }
                }, lp(MATCH, dp(48), 0f, 0, dp(24), 0, 0))
                addView(label("Halo never uses your location or the internet. Messages stay on the mesh until they arrive.", 12f, pal.sub), lp(MATCH, WRAP, 0f, 0, dp(16), 0, 0))
            }
            return ScrollView(ctx).apply {
                setBackgroundColor(pal.bg)
                addView(body)
            }
        }

        override fun refresh() {}
    }

    // ================= SHARED CONTROLS =================

    private fun subLabel(text: String): TextView = label(text, 12f, pal.sub)

    private fun chevron(): TextView = label(">", 16f, pal.sub)

    private fun requestBluetooth() {
        try {
            startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (_: Throwable) {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }
    }

    /** Spec switch: checked tint accent. */
    private fun switch(onChange: (Boolean) -> Unit): Switch = Switch(ctx).apply {
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(states, intArrayOf(pal.mineText, pal.sub))
        trackTintList = ColorStateList(states, intArrayOf(pal.accent, pal.surfaceHigh))
        val listener = CompoundButton.OnCheckedChangeListener { _, v -> onChange(v) }
        tag = listener
        setOnCheckedChangeListener(listener)
    }

    /** Sets a switch from data with its listener detached, so refresh never re-saves a value. */
    private fun setSwitch(sw: Switch, v: Boolean) {
        if (sw.isChecked == v) return
        sw.setOnCheckedChangeListener(null)
        sw.isChecked = v
        sw.setOnCheckedChangeListener(sw.tag as CompoundButton.OnCheckedChangeListener)
    }

    /** Spec row: 56dp, padding_h 16dp, on bars_cards. Label weight 1, optional sub line, optional right view. */
    private fun settingRow(
        title: String,
        sub: TextView? = null,
        right: View? = null,
        onClick: (() -> Unit)? = null,
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(pal.bar)
        setPadding(dp(16), 0, dp(16), 0)
        minimumHeight = dp(56)
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(title, 16f, pal.text))
            if (sub != null) addView(sub, lp(WRAP, WRAP, 0f, 0, dp(2), 0, 0))
        }
        addView(col, lp(0, WRAP, 1f))
        if (right != null) addView(right)
        if (onClick != null) {
            isClickable = true
            setOnClickListener { onClick() }
        }
    }

    // ================= NEARBY: phones in range, signal, queued messages =================

    inner class NearbyScreen : Screen {
        private val statusTv = label("", 14f, pal.sub)
        private val meshDot = View(ctx).apply { background = Ui.oval(pal.nearby) }
        private val radar = RadarView(ctx, 0, pal.border, pal.nearby, pal.accent)
        private val list = ListView(ctx)
        private val emptyHolder = FrameLayout(ctx)
        private var emptyKind = -1
        private var items: List<mesh.Messenger.Peer> = emptyList()

        private val listAdapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(p: Int): Any = items[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, v: View?, parent: ViewGroup?): View = row(items[p])
        }

        override val root: View = build()

        private fun build(): View {
            list.divider = ColorDrawable(pal.border)
            list.dividerHeight = dp(1)
            list.setSelector(android.R.color.transparent)
            list.setBackgroundColor(pal.bar)
            list.adapter = listAdapter
            list.setOnItemClickListener { _, _, pos, _ ->
                if (pos in items.indices) push { ChatScreen(items[pos].fingerprint) }
            }
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(pal.bg)
                addView(statusStrip("Nearby", meshDot, statusTv) { pop() }, lp(MATCH, dp(48)))
                addView(divider())
                val rangeRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16), dp(12), dp(16), 0)
                    addView(label("IN RANGE", 12f, pal.sub, true).apply { letterSpacing = 0.08f }, lp(0, WRAP, 1f))
                    addView(label("Rescan", 13f, pal.accent, true).apply {
                        setPadding(dp(8), dp(4), dp(4), dp(4))
                        setOnClickListener {
                            MeshRuntime.rescan()
                            Toast.makeText(ctx, "Scanning for nearby phones\u2026", Toast.LENGTH_SHORT).show()
                        }
                    })
                }
                addView(rangeRow, lp(MATCH, WRAP))
                addView(radar, lp(MATCH, dp(190), 0f, dp(16), dp(8), dp(16), dp(8)))
                addView(emptyHolder, lp(MATCH, WRAP))
                addView(list, lp(MATCH, 0, 1f))
            }.also { MeshRuntime.rescan() }
        }

        private fun level(rssi: Int): Int = when {
            rssi >= -60 -> 3
            rssi >= -75 -> 2
            rssi > -127 -> 1
            else -> 0
        }

        private fun row(p: mesh.Messenger.Peer): View {
            val lv = level(MeshRuntime.signalFor(p.fingerprint))
            val distance = when (lv) {
                3 -> "very near"
                2 -> "near"
                else -> "far"
            }
            val name = if (p.provisional || p.name.isBlank() || p.name == "unknown") {
                "Phone " + p.fingerprint.replace("-", "").takeLast(4).uppercase()
            } else p.name
            val queued = MeshRuntime.queuedFor(p.fingerprint)
            val av = AvatarView(ctx).apply {
                set(name, p.fingerprint, p.avatar)
                plain(pal)
            }
            val titleRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(label(name, 16f, pal.text, true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                if (MeshRuntime.isVerified(p.fingerprint)) addView(label(" \u2713", 12f, pal.ok, true))
            }
            val mid = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleRow)
                addView(label(distance, 13f, pal.sub))
            }
            return LinearLayout(ctx).apply {
                layoutParams = AbsListView.LayoutParams(MATCH, dp(64))
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(pal.bar)
                setPadding(dp(16), 0, dp(16), 0)
                addView(av, lp(dp(44), dp(44), 0f, 0, 0, dp(12), 0))
                addView(mid, lp(0, WRAP, 1f))
                addView(SignalBarsView(ctx, lv, pal.accent, pal.border), lp(dp(13), dp(14), 0f, 0, 0, dp(10), 0))
                addView(label(Ui.ago(System.currentTimeMillis() - p.lastSeen), 12f, pal.sub))
                if (queued > 0) {
                    addView(label("$queued waiting", 12f, 0xFF0E131A.toInt(), true).apply {
                        setPadding(dp(8), dp(2), dp(8), dp(2))
                        background = Ui.round(pal.warn, dp(10).toFloat())
                    }, lp(WRAP, WRAP, 0f, dp(8), 0, 0, 0))
                }
            }
        }

        private fun showEmpty(kind: Int) {
            if (kind == emptyKind) return
            emptyKind = kind
            emptyHolder.removeAllViews()
            val view = if (kind == IconView.BT_OFF) {
                emptyState(
                    kind, "Bluetooth is off",
                    "Halo works over Bluetooth with no internet. Turn it on to see nearby phones.",
                    "Turn on Bluetooth",
                ) { requestBluetooth() }
            } else {
                emptyState(
                    kind, "Nobody nearby",
                    "Bluetooth mesh needs one other phone running Halo in range.",
                )
            }
            emptyHolder.addView(view, FrameLayout.LayoutParams(MATCH, WRAP))
        }

        override fun refresh() {
            val on = MeshRuntime.running
            meshDot.background = Ui.oval(if (on) pal.nearby else pal.sub)
            statusTv.text = if (on) "Mesh on" else "Mesh off"
            val all = try { MeshRuntime.peers() } catch (_: Throwable) { emptyList() }
            items = all.filter { isNearby(it) }.sortedByDescending { it.lastSeen }
            radar.peers(items.size)
            listAdapter.notifyDataSetChanged()
            if (items.isNotEmpty()) {
                emptyHolder.visibility = View.GONE
            } else {
                emptyHolder.visibility = View.VISIBLE
                showEmpty(if (MeshRuntime.bluetoothEnabled()) IconView.NEARBY else IconView.BT_OFF)
            }
        }
    }

    // ================= PEER PROFILE: identity, safety number, per-chat switches =================

    inner class PeerScreen(private val fp: String) : Screen {
        private val av = AvatarView(ctx)
        private val nameTv = label("", 22f, pal.text, true).apply { gravity = Gravity.CENTER }
        private val seenTv = label("", 14f, pal.sub).apply { gravity = Gravity.CENTER }
        private val safetyTv = label("", 18f, pal.text).apply {
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER_HORIZONTAL
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextIsSelectable(true)
        }
        private val verifyBtn = button("Verify", true) { onVerifyClick() }
        private val savedSwitch = switch { v -> MeshRuntime.setSaved(fp, v) }
        private val typingSwitch = switch { v -> MeshRuntime.setTypingEnabled(fp, v) }
        private val liveSwitch = switch { v -> MeshRuntime.setTypingLive(fp, v) }

        override val root: View = build()

        private fun build(): View {
            val header = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setBackgroundColor(pal.bg)
                setPadding(dp(16), dp(32), dp(16), dp(24))
                addView(av, lp(dp(96), dp(96)))
                addView(nameTv, lp(WRAP, WRAP, 0f, 0, dp(16), 0, 0))
                addView(seenTv, lp(WRAP, WRAP, 0f, 0, dp(4), 0, 0))
            }
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = Ui.round(pal.bar, dp(12).toFloat())
                setPadding(dp(16), dp(16), dp(16), dp(16))
                addView(label("Safety number", 14f, pal.sub, true))
                addView(safetyTv, lp(MATCH, WRAP, 0f, 0, dp(8), 0, dp(12)))
                addView(verifyBtn, lp(MATCH, dp(44)))
            }
            val rows = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(settingRow("Saved contact", null, savedSwitch))
                addView(divider())
                addView(settingRow("Typing signal", null, typingSwitch))
                addView(divider())
                addView(settingRow("Live typing", null, liveSwitch))
            }
            val body = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(pal.bg)
                addView(header, lp(MATCH, WRAP))
                addView(card, lp(MATCH, WRAP, 0f, dp(16), 0, dp(16), 0))
                addView(rows, lp(MATCH, WRAP, 0f, 0, dp(16), 0, 0))
            }
            verifyBtn.setOnLongClickListener {
                if (MeshRuntime.isVerified(fp)) {
                    AlertDialog.Builder(ctx)
                        .setTitle("Remove verification?")
                        .setMessage("Only do this if the safety number changed or you marked it by mistake.")
                        .setPositiveButton("Remove") { _, _ ->
                            MeshRuntime.setVerified(fp, false)
                            Toast.makeText(ctx, "Verification removed", Toast.LENGTH_SHORT).show()
                            refresh()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
                true
            }
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(pal.bg)
                addView(topBar("Contact"))
                addView(ScrollView(ctx).apply { addView(body) }, lp(MATCH, 0, 1f))
            }
        }

        private fun onVerifyClick() {
            if (MeshRuntime.isVerified(fp)) return
            AlertDialog.Builder(ctx)
                .setTitle("Mark as verified?")
                .setMessage("Only do this if the safety number on both phones matches exactly.")
                .setPositiveButton("They match") { _, _ ->
                    MeshRuntime.setVerified(fp, true)
                    Toast.makeText(ctx, "Contact verified", Toast.LENGTH_SHORT).show()
                    refresh()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        override fun refresh() {
            val p = MeshRuntime.peer(fp)
            val provisional = p?.provisional == true
            if (p != null) av.set(p.name, fp, p.avatar) else av.set("?", fp, null)
            av.plain(pal)
            nameTv.text = if (p == null || p.name.isBlank() || p.name == "unknown") "Unknown" else p.name
            seenTv.text = if (provisional) "Not paired yet" else presenceText(p)
            val digits = MeshRuntime.safetyNumber(fp).filter { it.isDigit() }
            if (digits.length >= 60) {
                safetyTv.text = digits.chunked(10).joinToString("\n")
                safetyTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                safetyTv.setTextColor(pal.text)
            } else {
                safetyTv.text = "Available once this phone has identified itself."
                safetyTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                safetyTv.setTextColor(pal.sub)
            }
            val verified = !provisional && MeshRuntime.isVerified(fp)
            verifyBtn.text = if (verified) "Verified \u2713" else "Verify"
            verifyBtn.background = Ui.round(if (verified) pal.ok else pal.accent, dp(8).toFloat())
            verifyBtn.isClickable = !verified
            setSwitch(savedSwitch, MeshRuntime.isSaved(fp))
            setSwitch(typingSwitch, MeshRuntime.isTypingEnabled(fp))
            setSwitch(liveSwitch, MeshRuntime.isTypingLive(fp))
        }
    }

    // ================= MY PROFILE: identity, sharing, mesh controls, diagnostics =================

    inner class ProfileScreen : Screen {
        private val av = AvatarView(ctx)
        private val nameTv = label("", 22f, pal.text, true).apply { gravity = Gravity.CENTER }
        private val statusTv = label("", 14f, pal.sub).apply { gravity = Gravity.CENTER }
        private val keyTv = label("", 14f, pal.text).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        private val meshSwitch = switch { v ->
            if (v) {
                startMesh()
            } else {
                try { stopService(Intent(ctx, MeshService::class.java)) } catch (_: Throwable) {}
                MeshRuntime.stop()
            }
            handler.postDelayed({ try { refresh() } catch (_: Throwable) {} }, 800)
        }
        private val legacySwitch = switch { v -> MeshRuntime.setLegacyVisible(v) }

        override val root: View = build()

        private fun build(): View {
            av.isClickable = true
            av.setOnClickListener {
                try {
                    startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).apply { type = "image/*" }, 7)
                } catch (_: Throwable) {
                    Toast.makeText(ctx, "No photo picker on this phone", Toast.LENGTH_SHORT).show()
                }
            }
            nameTv.isClickable = true
            nameTv.setOnClickListener { editName() }
            val header = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setBackgroundColor(pal.bg)
                setPadding(dp(16), dp(28), dp(16), dp(20))
                addView(av, lp(dp(96), dp(96)))
                addView(nameTv, lp(WRAP, WRAP, 0f, 0, dp(14), 0, 0))
                addView(label("Tap to change photo or name", 13f, pal.sub), lp(WRAP, WRAP, 0f, 0, dp(4), 0, 0))
                addView(statusTv, lp(WRAP, WRAP, 0f, 0, dp(6), 0, 0))
            }
            val identity = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = Ui.round(pal.bar, dp(12).toFloat())
                setPadding(dp(16), dp(16), dp(16), dp(16))
                addView(label("Your address", 14f, pal.sub, true))
                addView(keyTv, lp(MATCH, WRAP, 0f, 0, dp(8), 0, dp(12)))
                addView(button("Copy my key", true) {
                    copyText("Halo key", MeshRuntime.fingerprint(), "Key copied")
                }, lp(MATCH, dp(44)))
                addView(subLabel("Share this key so a phone out of range can add you."), lp(MATCH, WRAP, 0f, 0, dp(10), 0, 0))
            }
            val rows = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(settingRow("Mesh", subLabel("Bluetooth mesh on this phone"), meshSwitch))
                addView(divider())
                addView(settingRow("Show older builds", subLabel("Let phones on builds before v6 appear"), legacySwitch))
                addView(divider())
                addView(settingRow("Share by Wi-Fi", subLabel("Local web chat for iPhone or no-app joiners"), chevron()) { openWifiGateway() })
                addView(divider())
                addView(settingRow("Connection log", subLabel("Links, radio details and the last crash"), chevron()) { showLog() })
                addView(divider())
                addView(settingRow("About Halo", subLabel("Build " + Updater.currentBuild(this@MainActivity)), chevron()) { checkUpdate() })
            }
            val body = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(pal.bg)
                addView(header, lp(MATCH, WRAP))
                addView(identity, lp(MATCH, WRAP, 0f, dp(8), 0, dp(16), 0))
                addView(rows, lp(MATCH, WRAP))
            }
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(pal.bg)
                addView(topBar("My profile"))
                addView(ScrollView(ctx).apply { addView(body) }, lp(MATCH, 0, 1f))
            }
        }

        private fun editName() {
            val et = EditText(ctx).apply {
                setText(MeshRuntime.name)
                if (text != null) setSelection(text.length)
                filters = arrayOf(InputFilter.LengthFilter(24))
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            }
            val wrap = FrameLayout(ctx).apply {
                setPadding(dp(20), dp(8), dp(20), 0)
                addView(et)
            }
            AlertDialog.Builder(ctx)
                .setTitle("Your name")
                .setView(wrap)
                .setPositiveButton("Save") { _, _ ->
                    val n = et.text.toString().trim()
                    if (n.isNotEmpty()) MeshRuntime.setProfile(n, MeshRuntime.avatar)
                    refresh()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        private fun showLog() {
            val tv = label("", 12f, pal.sub).apply {
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
            }
            tv.text = try { MeshRuntime.diag() } catch (t: Throwable) { "Log unavailable: " + t.javaClass.simpleName }
            val scroll = ScrollView(ctx).apply {
                setPadding(dp(16), dp(8), dp(16), dp(8))
                addView(tv)
            }
            AlertDialog.Builder(ctx)
                .setTitle("Connection log")
                .setView(scroll)
                .setPositiveButton("Copy") { _, _ -> copyText("Halo log", tv.text.toString(), "Log copied") }
                .setNegativeButton("Close", null)
                .show()
        }

        private fun checkUpdate() {
            Updater.check(ctx) {
                runOnUiThread {
                    Toast.makeText(
                        ctx,
                        if (Updater.available(ctx)) "New build " + Updater.latestBuild + " is available" else "You are on the latest build",
                        Toast.LENGTH_SHORT,
                    ).show()
                    try { refresh() } catch (_: Throwable) {}
                }
            }
        }

        override fun refresh() {
            val name = MeshRuntime.name.ifBlank { "My phone" }
            av.set(name, MeshRuntime.fingerprint(), MeshRuntime.avatar)
            av.plain(pal)
            nameTv.text = name
            val on = MeshRuntime.running
            val links = MeshRuntime.links
            statusTv.text = if (on) {
                if (links > 0) "Mesh on \u00b7 $links linked" else "Mesh on \u00b7 scanning"
            } else "Mesh off"
            statusTv.setTextColor(if (on) pal.ok else pal.sub)
            val fp = MeshRuntime.fingerprint().replace("-", "")
            keyTv.text = if (fp.isBlank()) "Key not ready yet" else fp.chunked(8).joinToString("\n")
            setSwitch(meshSwitch, on)
            setSwitch(legacySwitch, MeshRuntime.isLegacyVisible())
        }
    }
}
