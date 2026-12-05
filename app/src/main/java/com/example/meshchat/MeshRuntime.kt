package com.example.meshchat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Base64
import mesh.Crypto
import mesh.Identity
import mesh.Messenger
import mesh.Routes
import java.io.File
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Lives as long as the app process. MeshService keeps it running with the screen off;
 * the Activity only reads from it and calls the send/profile/contact/reaction functions.
 */
object MeshRuntime {
    class Convo(
        val key: String,
        val title: String,
        val peer: Messenger.Peer?,
        val preview: String,
        val ts: Long,
        val unread: Int,
        val saved: Boolean = false,
        val pinned: Boolean = false,
        val muted: Boolean = false,
        val archived: Boolean = false,
        val verified: Boolean = false,
        val queued: Int = 0,
        val provisional: Boolean = false,
    )

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var appCtx: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var store: Store
    private var inited = false
    private var identity: Identity? = null
    private var routes: Routes? = null
    private var ble: BleMesh? = null
    private var messenger: Messenger? = null
    private var cached: List<Messenger.Peer> = emptyList()
    private val savedFps: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    // Ephemeral typing state: fp -> (preview, at). Never written to the database.
    private val typingState = HashMap<String, Pair<String, Long>>()
    private val typingSent = HashMap<String, Long>()
    private val typingStop = HashMap<String, Runnable>()
    private val typingIdle = 3_000L
    private val typingClear = Runnable { try { ui?.invoke() } catch (_: Throwable) { } }
    // mesh packet id -> message id, and courier counts that arrived before the link was made
    private val packetToMid = ConcurrentHashMap<String, String>()
    private val earlyCouriers = ConcurrentHashMap<String, Int>()
    private val rekeyed = ConcurrentHashMap<String, String>()
    private val mediaParts = ConcurrentHashMap<String, MediaAssembly>()
    private val rnd = SecureRandom()
    @Volatile private var legacyVisible = false
    private var btReceiverRegistered = false

    private class MediaAssembly(val total: Int, val kind: Int, val durationMs: Int, val mime: String, val chunks: Array<ByteArray?>)

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state == BluetoothAdapter.STATE_ON) {
                addDiag("Bluetooth turned on")
                ble?.ensureStarted()
                handler.postDelayed({ try { messenger?.announce() } catch (_: Throwable) {} }, 1_000)
                ui?.invoke()
            } else if (state == BluetoothAdapter.STATE_OFF) {
                addDiag("Bluetooth turned off")
                ble?.stop()
                ui?.invoke()
            }
        }
    }

    @Volatile var ui: (() -> Unit)? = null
    @Volatile var openConv: String? = null
    @Volatile var running = false
        private set
    @Volatile var links = 0
        private set
    @Volatile var name = ""
        private set
    @Volatile var avatar: ByteArray? = null
        private set

    // These run on the main thread, where an uncaught exception closes the app. Each one is guarded
    // and always re-posts itself, so one bad announce can never take Halo down.
    private val announcer = object : Runnable {
        override fun run() {
            try { messenger?.announce() } catch (t: Throwable) { addDiag("announce failed: ${t.javaClass.simpleName}") }
            handler.postDelayed(this, 60_000)
        }
    }
    private val outboxLoop = object : Runnable {
        override fun run() {
            try { flushOutbox() } catch (t: Throwable) { addDiag("outbox retry failed: ${t.javaClass.simpleName}") }
            handler.postDelayed(this, 5_000)
        }
    }

    @Synchronized
    fun init(ctx: Context) {
        if (inited) return
        appCtx = ctx.applicationContext
        CrashLog.install(appCtx)
        prefs = appCtx.getSharedPreferences("mesh", Context.MODE_PRIVATE)
        store = Store(appCtx)
        val id = loadOrCreate()
        identity = id
        routes = Routes(id)
        name = prefs.getString("name", null) ?: ("phone-" + id.fingerprint().substring(0, 4)).also {
            prefs.edit().putString("name", it).apply()
        }
        avatar = prefs.getString("avatar", null)?.let { Base64.decode(it, Base64.NO_WRAP) }
        cached = store.loadPeers()
        savedFps.clear()
        savedFps.addAll(store.savedFingerprints())
        legacyVisible = prefs.getBoolean("legacy_visible", false)
        store.outboxPurge(System.currentTimeMillis() - 3_600_000L)
        if (!btReceiverRegistered) {
            try {
                appCtx.registerReceiver(btReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
                btReceiverRegistered = true
            } catch (_: Throwable) {}
        }
        inited = true
    }

    fun ensureRadio() {
        if (running && bluetoothEnabled()) ble?.ensureStarted()
    }

    fun setForeground(fg: Boolean) {
        ble?.setForeground(fg)
    }

    fun rescan() {
        if (!running) return
        ble?.rescanNow()
        try { messenger?.announce() } catch (_: Throwable) {}
    }

    private val diagLines = ArrayDeque<String>()
    private fun addDiag(s: String) {
        synchronized(diagLines) { diagLines.addLast(Ui.clock() + " " + s); while (diagLines.size > 40) diagLines.removeFirst() }
    }
    fun logTransport(s: String) = addDiag(s)

    fun diag(): String {
        val head = ble?.diag() ?: "mesh is off"
        val lines = synchronized(diagLines) { diagLines.takeLast(14).joinToString("\n") }
        val crash = CrashLog.last
        return head + "\n" + lines + (if (crash.isEmpty()) "" else "\n\nlast crash:\n$crash")
    }

    fun fingerprint(): String = identity?.fingerprint() ?: ""
    fun publicKeyHex(): String = identity?.pub?.let { hex(it) } ?: ""
    fun peers(): List<Messenger.Peer> = messenger?.peers() ?: cached
    fun peer(fp: String): Messenger.Peer? = peers().firstOrNull { it.fingerprint == fp }
    fun messages(conv: String): List<Msg> = store.messages(conv)
    fun markRead(conv: String) = store.markRead(conv)
    fun isSaved(fp: String): Boolean = savedFps.contains(fp)
    fun isProvisional(fp: String): Boolean = peer(fp)?.provisional == true
    fun bluetoothEnabled(): Boolean = inited && try {
        (appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.isEnabled == true
    } catch (_: Throwable) { false }

    fun isPinned(fp: String): Boolean = if (inited) store.convPrefs(fp).pinned else false
    fun isMuted(fp: String): Boolean = if (inited) store.convPrefs(fp).muted else false
    fun isArchived(fp: String): Boolean = if (inited) store.convPrefs(fp).archived else false
    fun isVerified(fp: String): Boolean = if (inited) store.convPrefs(fp).verified else false
    fun isTypingEnabled(fp: String): Boolean = if (inited) store.convPrefs(fp).typing else false
    fun isTypingLive(fp: String): Boolean = if (inited) store.convPrefs(fp).typingLive else false
    fun isLegacyVisible(): Boolean = legacyVisible

    /** The relay that last carried something from this contact, as a short link id; "" when direct. */
    fun relayFor(fp: String): String = if (inited) store.peerRelay(fp) else ""

    /** Signal strength of the phone on this contact's link; -127 when unknown. */
    fun signalFor(fp: String): Int = peer(fp)?.via?.let { ble?.rssiFor(it) } ?: -127

    /** After a first-contact message was answered, the chat moved from the short-lived key to the real identity. */
    fun rekeyed(fp: String): String? = rekeyed[fp]

    /** null = nobody is typing; "" = typing but masked; otherwise the live preview. */
    fun typingFor(fp: String): String? = synchronized(typingState) {
        val t = typingState[fp] ?: return null
        if (System.currentTimeMillis() - t.second > typingIdle) { typingState.remove(fp); return null }
        t.first
    }

    /**
     * Called as the user types. Sends at most one ephemeral signal every 1.5 s, and only when this
     * chat has typing switched on. Live text is included only if it also opted into live typing.
     * The signal stops by itself 3 s after the last key.
     */
    fun noteTyping(fp: String, text: String) {
        if (!inited || !running || fp == "public") return
        val flags = store.convPrefs(fp)
        if (!flags.typing) return
        if (text.isEmpty()) { stopTyping(fp); return }
        val now = System.currentTimeMillis()
        if (now - (typingSent[fp] ?: 0L) >= 1_500L) {
            val p = peer(fp) ?: return
            if (messenger?.sendTyping(p, true, if (flags.typingLive) text.take(80) else "") == true) typingSent[fp] = now
        }
        typingStop.remove(fp)?.let { handler.removeCallbacks(it) }
        val stop = Runnable { stopTyping(fp) }
        typingStop[fp] = stop
        handler.postDelayed(stop, typingIdle)
    }

    fun stopTyping(fp: String) {
        typingSent.remove(fp)
        typingStop.remove(fp)?.let { handler.removeCallbacks(it) }
        if (!inited || !running) return
        if (!store.convPrefs(fp).typing) return
        val p = peer(fp) ?: return
        messenger?.sendTyping(p, false, "")
    }

    @Synchronized
    fun setTypingEnabled(fp: String, v: Boolean) {
        if (!inited) return
        store.setTyping(fp, v)
        if (!v) { store.setTypingLive(fp, false); stopTyping(fp) }
        ui?.invoke()
    }

    @Synchronized
    fun setTypingLive(fp: String, v: Boolean) {
        if (!inited) return
        store.setTypingLive(fp, v)
        if (v) store.setTyping(fp, true)
        ui?.invoke()
    }

    @Synchronized
    fun setPinned(fp: String, v: Boolean) { if (inited) { store.setPinned(fp, v); ui?.invoke() } }
    @Synchronized
    fun setMuted(fp: String, v: Boolean) { if (inited) { store.setMuted(fp, v); ui?.invoke() } }
    @Synchronized
    fun setArchived(fp: String, v: Boolean) { if (inited) { store.setArchived(fp, v); ui?.invoke() } }
    @Synchronized
    fun setVerified(fp: String, v: Boolean) { if (inited) { store.setVerified(fp, v); ui?.invoke() } }

    /** Older builds can only find this phone if it puts its key on the air. Off by default. */
    @Synchronized
    fun setLegacyVisible(v: Boolean) {
        legacyVisible = v
        if (!inited) return
        prefs.edit().putBoolean("legacy_visible", v).apply()
        ble?.setLegacyVisible(v)
        messenger?.setLegacyVisible(v)
        if (running) messenger?.announce()
        ui?.invoke()
    }

    /** 60-digit safety number for comparing this phone with a contact in person. */
    fun safetyNumber(fp: String): String {
        if (!inited) return ""
        val mine = identity?.pub ?: return ""
        val their = peer(fp)?.takeIf { !it.provisional }?.pub ?: return ""
        return try { SafetyNumber.between(mine, their) } catch (_: Exception) { "" }
    }

    fun queuedCount(): Int = if (inited) store.outboxTotal() else 0
    fun queuedFor(fp: String): Int = if (inited) store.outboxCount(fp) else 0

    fun deleteMessage(rowId: Long) {
        if (!inited) return
        store.deleteMsg(rowId)
        ui?.invoke()
    }
    @Synchronized
    fun setSaved(fp: String, saved: Boolean) {
        if (!inited) return
        val existing = peer(fp)
        if (saved) {
            savedFps.add(fp)
            if (existing != null && !existing.provisional) store.savePeer(existing, true)
            else store.setSaved(fp, true)
        } else {
            savedFps.remove(fp)
            store.setSaved(fp, false)
        }
        ui?.invoke()
    }

    @Synchronized
    fun addContactByPublicKey(rawKeyInput: String, customNameInput: String): Pair<Boolean, String> {
        if (!inited) return false to "App not initialized"
        val cleanHex = rawKeyInput.trim().replace("\\s+".toRegex(), "").removePrefix("0x").removePrefix("0X")
        if (cleanHex.length != Crypto.PUB_LEN * 2) {
            return false to "Public key must be ${Crypto.PUB_LEN} bytes (${Crypto.PUB_LEN * 2} hex characters)"
        }
        val pubBytes = try {
            unhex(cleanHex)
        } catch (_: Exception) {
            return false to "Invalid hex characters in public key"
        }
        try {
            Crypto.pubFromBytes(pubBytes)
        } catch (_: Exception) {
            return false to "Invalid P-256 public key"
        }
        val myPub = identity?.pub
        if (myPub != null && myPub.contentEquals(pubBytes)) {
            return false to "That is your own public key"
        }

        val fp = Crypto.fingerprint(pubBytes)
        val existing = peer(fp)
        val trimmedName = customNameInput.trim().take(24)
        val finalName = when {
            trimmedName.isNotEmpty() -> trimmedName
            existing != null && existing.name.isNotBlank() && existing.name != "unknown" -> existing.name
            else -> "contact-" + fp.replace("-", "").take(6)
        }
        val contact = Messenger.Peer(pubBytes, finalName, existing?.avatar, existing?.lastSeen ?: 0L)
        savedFps.add(fp)
        store.savePeer(contact, true)

        val currentList = peers().toMutableList()
        val idx = currentList.indexOfFirst { it.fingerprint == fp }
        if (idx >= 0) currentList[idx] = contact else currentList.add(contact)
        cached = currentList
        messenger?.restorePeers(listOf(contact))
        ui?.invoke()
        return true to "Saved $finalName"
    }

    fun conversations(): List<Convo> {
        val out = ArrayList<Convo>()
        val pub = store.lastMessage("public")
        val pubPreview = if (pub == null) "Everyone nearby can read this room"
            else (if (pub.mine) "You" else pub.author) + ": " + pub.text
        val rest = peers().mapNotNull { p ->
            val last = store.lastMessage(p.fingerprint)
            // Phones that have not identified themselves live in Nearby until a chat starts.
            if (p.provisional && last == null) return@mapNotNull null
            val flags = store.convPrefs(p.fingerprint)
            val isSavedPeer = !p.provisional && (savedFps.contains(p.fingerprint) || flags.saved)
            val queued = store.outboxCount(p.fingerprint)
            val basePreview = when {
                p.provisional -> "Not paired yet \u00b7 say hi to start"
                last == null && isSavedPeer -> "Saved contact \u00b7 Say hi"
                last == null -> "Say hi"
                else -> (if (last.mine) "You: " else "") + last.text
            }
            val typingTxt = typingFor(p.fingerprint)
            val preview = when {
                typingTxt != null -> if (typingTxt.isEmpty()) "typing\u2026" else "typing: $typingTxt"
                queued > 0 -> "$basePreview \u00b7 $queued queued"
                else -> basePreview
            }
            Convo(
                p.fingerprint, p.name, p, preview, last?.ts ?: 0L,
                store.unread(p.fingerprint), isSavedPeer,
                flags.pinned, flags.muted, flags.archived, flags.verified && !p.provisional, queued, p.provisional,
            )
        }.sortedWith(
            compareByDescending<Convo> { it.pinned }
                .thenByDescending { it.ts }
                .thenByDescending { it.saved }
                .thenByDescending { it.peer?.lastSeen ?: 0L },
        )
        out.add(Convo("public", "Public room", null, pubPreview, pub?.ts ?: 0L, store.unread("public"), false))
        out.addAll(rest)
        return out
    }

    @Synchronized
    fun start(ctx: Context) {
        init(ctx)
        if (running) return
        val r = routes ?: return
        val b = try {
            BleMesh(
                appCtx, r,
                onMessage = { p, from -> messenger?.onPacket(p, from) },
                onStatus = { s -> addDiag(s); ui?.invoke() },
                onLinkUp = { messenger?.announce() },
                onLinks = { n -> links = n; ui?.invoke() },
                onSpray = { packetId, couriers -> onCouriers(packetId, couriers) },
            )
        } catch (t: Throwable) {
            addDiag("Bluetooth is not available: ${t.javaClass.simpleName}")
            return
        }
        val m = Messenger(
            r, name, avatar,
            object : Messenger.Sender {
                // recipient is null for broadcasts (announces, public room, public reactions). Forcing it
                // non-null here is what closed the app 3 seconds after start: it must stay null all the
                // way to Packet, which turns it into "everyone nearby".
                override fun send(recipient: ByteArray?, payload: ByteArray?): String? = b.send(recipient, payload)
                override fun sendEphemeral(recipient: ByteArray?, payload: ByteArray?) { b.sendEphemeral(recipient, payload) }
                override fun directLink(pub: ByteArray?, link: String?) {
                    if (pub != null && link != null) b.learnDirect(pub, link)
                }
            },
            object : Messenger.Listener {
                override fun onPeersChanged() {
                    messenger?.peers()?.forEach { store.savePeer(it) }
                    ui?.invoke()
                }

                override fun onChat(from: Messenger.Peer, text: String, isPrivate: Boolean, msgId: String?) {
                    onReply(from, text, isPrivate, msgId, "", "", "")
                }

                override fun onReply(
                    from: Messenger.Peer,
                    text: String,
                    isPrivate: Boolean,
                    msgId: String?,
                    replyToId: String,
                    replyToAuthor: String,
                    replyToText: String,
                ) {
                    val conv = if (isPrivate) from.fingerprint else "public"
                    val visible = ui != null && openConv == conv
                    synchronized(typingState) { typingState.remove(from.fingerprint) }
                    store.savePeer(from, relay = relayLabel(from))
                    val hops = msgId?.let { messenger?.hopsFor(it) } ?: -1
                    store.addMsg(
                        conv, false, System.currentTimeMillis(), text, isPrivate, msgId,
                        from.name, from.fingerprint, visible, replyToId, replyToAuthor, replyToText,
                        hops = hops,
                    )
                    if (ui == null && !store.convPrefs(conv).muted) {
                        notifyMsg(conv, if (isPrivate) from.name else "Public room", if (isPrivate) text else "${from.name}: $text")
                    }
                    ui?.invoke()
                }

                override fun onReaction(from: Messenger.Peer, targetMsgId: String, emoji: String, isPrivate: Boolean) {
                    store.savePeer(from)
                    store.toggleReaction(targetMsgId, -1L, emoji, from.fingerprint)
                    ui?.invoke()
                }

                override fun onTyping(from: Messenger.Peer, typing: Boolean, preview: String) {
                    // Typing is opt-in per chat: nothing shows unless this chat has it switched on,
                    // and the text only shows when live typing is on too.
                    val flags = store.convPrefs(from.fingerprint)
                    if (!flags.typing) return
                    val shown = if (flags.typingLive) preview else ""
                    synchronized(typingState) {
                        if (typing) typingState[from.fingerprint] = shown to System.currentTimeMillis()
                        else typingState.remove(from.fingerprint)
                    }
                    ui?.invoke()
                    handler.removeCallbacks(typingClear)
                    handler.postDelayed(typingClear, typingIdle + 200L)
                }

                override fun onDelivered(msgId: String) {
                    store.markDelivered(msgId)
                    ui?.invoke()
                }

                override fun onPaired(provisionalFp: String, contact: Messenger.Peer) {
                    store.savePeer(contact)
                    store.rekeyConv(provisionalFp, contact.fingerprint)
                    savedFps.remove(provisionalFp)
                    rekeyed[provisionalFp] = contact.fingerprint
                    if (openConv == provisionalFp) openConv = contact.fingerprint
                    ui?.invoke()
                }

                override fun onMedia(
                    from: Messenger.Peer,
                    mediaId: String,
                    mediaKind: Int,
                    durationMs: Int,
                    total: Int,
                    index: Int,
                    mime: String,
                    data: ByteArray,
                    msgId: String?,
                ) {
                    if (total <= 0 || index < 0 || index >= total) return
                    val asm = mediaParts.getOrPut(mediaId) {
                        MediaAssembly(total, mediaKind, durationMs, mime, arrayOfNulls(total))
                    }
                    var assembled: ByteArray? = null
                    synchronized(asm) {
                        if (index < asm.chunks.size && asm.chunks[index] == null) {
                            asm.chunks[index] = data
                        }
                        if (asm.chunks.all { it != null }) {
                            val totalBytes = asm.chunks.sumOf { it!!.size }
                            val out = ByteArray(totalBytes)
                            var pos = 0
                            for (c in asm.chunks) {
                                System.arraycopy(c!!, 0, out, pos, c.size)
                                pos += c.size
                            }
                            assembled = out
                        }
                    }
                    val full = assembled ?: return
                    mediaParts.remove(mediaId)
                    val dir = File(appCtx.filesDir, "media").apply { mkdirs() }
                    val ext = when {
                        mime.contains("gif") -> "gif"
                        mime.contains("png") -> "png"
                        mime.contains("webp") -> "webp"
                        mediaKind == Messenger.MEDIA_VOICE -> "m4a"
                        mediaKind == Messenger.MEDIA_VIDEO -> "mp4"
                        else -> "jpg"
                    }
                    val file = File(dir, "$mediaId.$ext")
                    try { file.writeBytes(full) } catch (_: Throwable) { return }
                    val label = when (mediaKind) {
                        Messenger.MEDIA_VOICE -> "Voice message (${maxOf(1, durationMs / 1000)}s)"
                        Messenger.MEDIA_VIDEO -> "Video (${full.size / 1024} KB)"
                        else -> if (ext == "gif") "GIF" else "Photo"
                    }
                    val conv = from.fingerprint
                    val visible = ui != null && openConv == conv
                    store.savePeer(from, relay = relayLabel(from))
                    val hops = messenger?.hopsFor(mediaId) ?: -1
                    store.addMsg(
                        conv, false, System.currentTimeMillis(), label, true, msgId,
                        from.name, from.fingerprint, visible,
                        hops = hops,
                        mediaId = mediaId, mediaKind = mediaKind, mediaPath = file.absolutePath,
                        mediaDuration = durationMs, mediaSize = full.size,
                    )
                    if (ui == null && !store.convPrefs(conv).muted) {
                        notifyMsg(conv, from.name, label)
                    }
                    ui?.invoke()
                }
            },
        )
        m.restorePeers(cached)
        m.setLegacyVisible(legacyVisible)
        b.setLegacyVisible(legacyVisible)
        ble = b
        messenger = m
        running = true
        b.start()
        TransportMatrix.probe(appCtx, ::addDiag)
        handler.postDelayed(announcer, 3_000)
        handler.postDelayed(outboxLoop, 5_000)
        ui?.invoke()
    }

    @Synchronized
    fun stop() {
        handler.removeCallbacks(announcer)
        handler.removeCallbacks(outboxLoop)
        TransportMatrix.close()
        ble?.stop(); ble = null
        messenger?.peers()?.let { cached = it }
        messenger = null
        running = false
        links = 0
        synchronized(typingState) { typingState.clear() }
        typingSent.clear()
        typingStop.clear()
        ui?.invoke()
    }

    private fun relayLabel(p: Messenger.Peer): String {
        if (p.viaDirect || p.via.isNullOrEmpty()) return ""
        return p.via!!.substringAfter(':').replace(":", "").takeLast(4).uppercase()
    }

    private fun onCouriers(packetId: String, couriers: Int) {
        val mid = packetToMid[packetId]
        if (mid == null) {
            if (earlyCouriers.size > 256) earlyCouriers.clear()
            earlyCouriers[packetId] = couriers
            return
        }
        store.setCouriers(mid, couriers)
        ui?.invoke()
    }

    private fun trackPacket(packetId: String?, mid: String?) {
        if (packetId.isNullOrEmpty() || mid.isNullOrEmpty()) return
        packetToMid[packetId] = mid
        earlyCouriers.remove(packetId)?.let {
            store.setCouriers(mid, it)
            ui?.invoke()
        }
    }

    private fun randomMid(): String = ByteArray(8).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    fun sendMedia(
        fp: String,
        mediaKind: Int,
        mime: String,
        bytes: ByteArray,
        durationMs: Int = 0,
    ): Pair<Boolean, String> {
        if (!inited) return false to "App not ready"
        if (fp == "public") return false to "Voice, video and GIFs work in private chats only"
        if (bytes.isEmpty()) return false to "File is empty"
        if (bytes.size > 512 * 1024) return false to "Keep media under 512 KB for Bluetooth mesh"
        val m = messenger ?: return false to "Mesh is off"
        val p = m.peers().firstOrNull { it.fingerprint == fp }
            ?: return false to "Phone not in range yet"
        if (p.provisional) return false to "Say hi first to pair keys before sending media"

        val mediaIdBytes = ByteArray(8).also { rnd.nextBytes(it) }
        val mediaIdHex = hex(mediaIdBytes)
        val dir = File(appCtx.filesDir, "media").apply { mkdirs() }
        val ext = when {
            mime.contains("gif") -> "gif"
            mime.contains("png") -> "png"
            mime.contains("webp") -> "webp"
            mediaKind == Messenger.MEDIA_VOICE -> "m4a"
            mediaKind == Messenger.MEDIA_VIDEO -> "mp4"
            else -> "jpg"
        }
        val file = File(dir, "$mediaIdHex.$ext")
        try { file.writeBytes(bytes) } catch (_: Throwable) { return false to "Couldn't save local copy" }

        val label = when (mediaKind) {
            Messenger.MEDIA_VOICE -> "Voice message (${maxOf(1, durationMs / 1000)}s)"
            Messenger.MEDIA_VIDEO -> "Video (${bytes.size / 1024} KB)"
            else -> if (ext == "gif") "GIF" else "Photo"
        }
        val chunkSize = Messenger.MEDIA_CHUNK
        val total = (bytes.size + chunkSize - 1) / chunkSize
        var lastMid: String? = null
        for (i in 0 until total) {
            val fromIdx = i * chunkSize
            val toIdx = minOf(bytes.size, fromIdx + chunkSize)
            val slice = bytes.copyOfRange(fromIdx, toIdx)
            val mid = m.sendMediaChunk(p, mediaIdBytes, mediaKind, durationMs, total, i, mime, slice)
            if (mid == null) {
                return false to "Couldn't send over mesh"
            }
            if (i == total - 1) lastMid = mid
        }
        val row = store.addMsg(
            fp, true, System.currentTimeMillis(), label, true, lastMid, name, fingerprint(), true,
            status = "sent",
            mediaId = mediaIdHex, mediaKind = mediaKind, mediaPath = file.absolutePath,
            mediaDuration = durationMs, mediaSize = bytes.size,
        )
        if (row > 0 && lastMid != null) {
            trackPacket(m.packetFor(lastMid), lastMid)
        }
        stopTyping(fp)
        ui?.invoke()
        return true to "Sent"
    }

    fun sendPublic(text: String, replyTo: Msg? = null): Boolean {
        val m = messenger ?: return false
        val rId = replyTo?.mid ?: ""
        val rAuth = replyTo?.let { if (it.mine) name else it.author } ?: ""
        val rTxt = replyTo?.text?.take(120) ?: ""
        m.sendPublicReply(text, rId, rAuth, rTxt)
        store.addMsg("public", true, System.currentTimeMillis(), text, false, null, name, fingerprint(), true, rId, rAuth, rTxt)
        ui?.invoke()
        return true
    }

    fun sendGatewayMessage(senderName: String, text: String): Boolean {
        if (!inited) return false
        val cleanName = senderName.trim().ifEmpty { "Guest" }.take(24)
        val cleanText = text.trim().take(1000)
        if (cleanText.isEmpty()) return false
        messenger?.sendPublicReply("$cleanName: $cleanText", "", "", "")
        store.addMsg("public", false, System.currentTimeMillis(), cleanText, false, null, cleanName, "gateway", true, "", "", "")
        ui?.invoke()
        return true
    }

    fun sendPrivate(fp: String, text: String, replyTo: Msg? = null): Boolean {
        if (!inited) return false
        val rId = replyTo?.mid ?: ""
        val rAuth = replyTo?.let { if (it.mine) name else it.author } ?: ""
        val rTxt = replyTo?.text?.take(120) ?: ""
        val m = messenger
        val p = m?.peers()?.firstOrNull { it.fingerprint == fp }
        val mid = m?.newMessageId() ?: randomMid()
        val row = store.addMsg(
            fp, true, System.currentTimeMillis(), text, true, mid, name, fingerprint(), true, rId, rAuth, rTxt, "sending",
        )
        if (row <= 0) return false
        val sent = if (m != null && p != null) m.sendPrivateReply(p, text, rId, rAuth, rTxt, mid) else null
        if (sent != null) {
            store.setStatus(row, "sent")
            trackPacket(m?.packetFor(sent), sent)
        } else {
            if (store.outboxCount(fp) >= 100) {
                store.deleteMsg(row)
                ui?.invoke()
                return false
            }
            store.outboxEnqueue(
                fp, fp, text, rId, rAuth, rTxt, System.currentTimeMillis(), row, mid, peer(fp)?.provisional == true,
            )
        }
        stopTyping(fp)
        ui?.invoke()
        return true
    }

    /** Retries queued private messages with 2s..5min backoff. Called every 5s while mesh runs. */
    @Synchronized
    fun flushOutbox() {
        if (!inited) return
        val m = messenger ?: return
        val now = System.currentTimeMillis()
        for (item in store.outboxDue(now)) {
            val p = m.peers().firstOrNull { it.fingerprint == item.fp }
            val mid = item.mid.ifEmpty { m.newMessageId() }
            val sent = if (p != null) {
                m.sendPrivateReply(p, item.text, item.replyToId, item.replyToAuthor, item.replyToText, mid)
            } else null
            if (sent == null) {
                // A first-contact message cannot outlive the short-lived key it was sealed to.
                val giveUp = (item.prov && now - item.created > 3_600_000L) || item.attempts >= 40
                if (giveUp) {
                    if (item.msgRow > 0) store.setStatus(item.msgRow, "failed")
                    store.outboxDone(item.id)
                } else {
                    store.outboxReschedule(item.id, item.attempts, now)
                }
            } else {
                trackPacket(m.packetFor(sent), sent)
                if (item.msgRow > 0) {
                    store.setMid(item.msgRow, sent)
                    store.setStatus(item.msgRow, "sent")
                }
                store.outboxDone(item.id)
            }
        }
        ui?.invoke()
    }

    fun sendReaction(conv: String, target: Msg, emoji: String) {
        if (!inited) return
        val meFp = fingerprint()
        store.toggleReaction(target.mid, target.id, emoji, meFp)
        if (!target.mid.isNullOrBlank()) {
            if (conv == "public") {
                messenger?.sendReaction(null, target.mid, emoji)
            } else {
                val p = peer(conv)
                if (p != null) messenger?.sendReaction(p, target.mid, emoji)
            }
        }
        ui?.invoke()
    }

    fun setProfile(newName: String, newAvatar: ByteArray?) {
        val n = newName.trim().take(24).ifEmpty { name }
        name = n
        avatar = newAvatar
        val e = prefs.edit().putString("name", n)
        if (newAvatar == null) e.remove("avatar") else e.putString("avatar", Base64.encodeToString(newAvatar, Base64.NO_WRAP))
        e.apply()
        messenger?.setProfile(n, newAvatar)
        ui?.invoke()
    }

    private fun notifyMsg(conv: String, title: String, body: String) {
        val nm = appCtx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("msgs", "Messages", NotificationManager.IMPORTANCE_HIGH))
        val open = Intent(appCtx, MainActivity::class.java).putExtra("conv", conv)
        val pi = PendingIntent.getActivity(appCtx, conv.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(appCtx, "msgs")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title).setContentText(body)
            .setContentIntent(pi).setAutoCancel(true).build()
        nm.notify(conv.hashCode(), n)
    }

    private fun loadOrCreate(): Identity {
        // Preferred: PKCS#8 private key sealed by an Android Keystore AES key.
        val sealed = prefs.getString("priv_enc", null)
        val pubHex = prefs.getString("pub", null)
        if (sealed != null && pubHex != null) {
            val pkcs8 = KeyVault.open(sealed)
            if (pkcs8 != null) {
                try { return Identity.load(pkcs8, unhex(pubHex)) } catch (_: Exception) {}
            }
        }
        // One-time migration from the old plaintext-hex storage.
        val legacyPriv = prefs.getString("priv", null)
        if (legacyPriv != null && pubHex != null) {
            try {
                val id = Identity.load(unhex(legacyPriv), unhex(pubHex))
                val enc = KeyVault.seal(id.privBytes())
                if (enc != null) prefs.edit().putString("priv_enc", enc).remove("priv").apply()
                return id
            } catch (_: Exception) {}
        }
        val id = Identity.generate()
        val enc = KeyVault.seal(id.privBytes())
        val e = prefs.edit().putString("pub", hex(id.pub))
        if (enc != null) e.putString("priv_enc", enc) else e.putString("priv", hex(id.privBytes()))
        e.apply()
        return id
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}