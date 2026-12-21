package id.bram.lanjutplaylist

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.view.KeyEvent
import android.widget.Toast
import id.bram.lanjutplaylist.Store.loopPlaylist
import id.bram.lanjutplaylist.Store.seekToPos

/**
 * Background watcher (bound by the system once notification access is granted).
 * Watches the YouTube Music and Spotify media sessions, remembers the last track +
 * position for the active playlist, and performs the resume.
 *
 * YT Music: no media ids, no SKIP_TO_QUEUE_ITEM → resume by opening watch?v=ID&list=PL
 *           (id looked up via YouTube Data API), else press "next" until the title matches.
 * Spotify:  start the playlist (session playFromUri or spotify:…:play link), then press
 *           "next" until the track matches, then seek.
 */
class MediaWatcher : NotificationListenerService() {

    companion object {
        const val YTM = "com.google.android.apps.youtube.music"
        const val SPOTIFY = "com.spotify.music"
        var instance: MediaWatcher? = null
            private set

        private val main = Handler(Looper.getMainLooper())

        fun pkg(service: String) = if (service == "spotify") SPOTIFY else YTM
        fun appName(service: String) = if (service == "spotify") "Spotify" else "YouTube Music"

        fun norm(s: String?) = (s ?: "").lowercase().replace(Regex("\\s+"), " ").trim()

        fun url(listId: String, vid: String?) =
            if (vid != null) "https://music.youtube.com/watch?v=$vid&list=$listId"
            else "https://music.youtube.com/watch?list=$listId"

        /** Open YT Music on a playlist (optionally at a video). */
        fun open(c: Context, listId: String, vid: String?) =
            view(c, Uri.parse(url(listId, vid)), YTM)

        private fun view(c: Context, uri: Uri, pkg: String) {
            val i = Intent(Intent.ACTION_VIEW, uri)
            if (c !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                c.startActivity(Intent(i).setPackage(pkg))
            } catch (e: Exception) {
                try { c.startActivity(i) } catch (_: Exception) {
                    Toast.makeText(c, "Aplikasi musik tidak bisa dibuka", Toast.LENGTH_LONG).show()
                }
            }
        }

        /** Entry point from the phone UI. Must be called with the visible Activity. */
        fun play(act: Activity, p: Playlist, fromStart: Boolean, msg: (String) -> Unit) =
            start(act, p, fromStart, viaSession = false, msg = msg)

        /**
         * Start playlist p, resuming at its last track.
         * viaSession=false → open the music app (needs a visible Activity).
         * viaSession=true  → command the app's media session only (used from Android Auto).
         */
        fun start(c: Context, p: Playlist, fromStart: Boolean, viaSession: Boolean, msg: (String) -> Unit) {
            instance?.record()
            Store.setActive(c, p.id)
            val title = p.lastTitle
            val resumeWanted = !fromStart && title != null
            if (!resumeWanted) msg("Memutar ${p.name}…") else msg("Memutar ${p.name} — lanjut ke \"$title\"…")

            if (p.service == "spotify") {
                if (!resumeWanted) instance?.wantAnchor(p,
                    instance?.controllerFor("spotify")?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE))
                instance?.beginResume(if (resumeWanted) resumeFor(c, p, hasVid = false) else null)
                launchSpotify(c, p, viaSession, msg)
                return
            }
            if (!resumeWanted) {
                instance?.beginResume(null)
                launchYtm(c, p.listId, null, viaSession, msg)
                return
            }
            Thread {
                var vid = p.lastVideoId
                var note: String? = null
                if (vid == null) {
                    var m = YtApi.cached(c, p.listId)?.let { YtApi.match(it, title!!, p.lastArtist) }
                    if (m == null && Store.apiKey(c) != null) {
                        val (fresh, err) = YtApi.refresh(c, p.listId)
                        m = fresh?.let { YtApi.match(it, title!!, p.lastArtist) }
                        if (err != null) note = "Daftar lagu tidak bisa diambil ($err) — pakai cara lompat-lompat"
                    }
                    vid = m?.videoId
                }
                main.post {
                    note?.let(msg)
                    instance?.beginResume(resumeFor(c, p, hasVid = vid != null))
                    launchYtm(c, p.listId, vid, viaSession, msg)
                }
            }.start()
        }

        private fun resumeFor(c: Context, p: Playlist, hasVid: Boolean) = Resume(
            p.id, p.listId, p.service, p.lastTitle!!, p.lastArtist ?: "", p.lastVideoId,
            if (c.seekToPos) p.lastPos else 0, hasVid,
            titleAtLaunch = instance?.controllerFor(p.service)?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
        )

        private fun launchYtm(c: Context, listId: String, vid: String?, viaSession: Boolean, msg: (String) -> Unit) {
            if (!viaSession) { open(c, listId, vid); return }
            val w = instance ?: run { msg("Izin akses notifikasi belum aktif"); return }
            w.playViaSession(YTM, Uri.parse(url(listId, vid)), msg)
        }

        private fun launchSpotify(c: Context, p: Playlist, viaSession: Boolean, msg: (String) -> Unit) {
            val w = instance
            val uri = Uri.parse(p.listId)
            if (viaSession) {
                w?.playViaSession(SPOTIFY, uri, msg) ?: msg("Izin akses notifikasi belum aktif")
                return
            }
            // The ":play" suffix asks Spotify to start playing right away; if it doesn't,
            // push the playlist through Spotify's media session a few seconds later.
            view(c, Uri.parse(p.listId + ":play"), SPOTIFY)
            w?.ensureStarted(SPOTIFY, uri, w.controllerFor("spotify")?.metadata
                ?.getString(MediaMetadata.METADATA_KEY_TITLE))
        }
    }

    class Resume(
        val playlistId: String,
        val listId: String,
        val service: String,
        val title: String,
        val artist: String,
        val trackId: String?,
        val pos: Long,
        val hasVid: Boolean,
        val titleAtLaunch: String?,
        val started: Long = SystemClock.elapsedRealtime(),
    ) {
        var doneAt = 0L
        var seenChange = false
        var skips = 0
        var lastSkipAt = 0L
        var lastSkipTitle: String? = null
        var firstTitle: String? = null
        var batchUntil = 0L
        var firstTrackId: String? = null
        var playSentAt = 0L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var msm: MediaSessionManager? = null
    private val controllers = HashMap<String, MediaController>()
    private var pending: Resume? = null
    private var launchedAt = 0L
    private val unmatched = LinkedHashSet<String>()

    // ---------------------------------------------------------------- loop playlist

    private var lastSpotifyCtx: String? = null
    private var loopedAt = 0L
    private val repeatAsked = HashSet<Any>()

    /** Ask the app itself to repeat the whole queue (works if its session supports it). */
    private fun ensureRepeat(c: MediaController) {
        val want = loopPlaylist
        // ask once per session to turn repeat on; if the user switched loop off, undo what we did
        if (want) { if (!repeatAsked.add(c.sessionToken)) return } else { if (!repeatAsked.remove(c.sessionToken)) return }
        try {
            val compat = android.support.v4.media.session.MediaControllerCompat(
                this, android.support.v4.media.session.MediaSessionCompat.Token.fromToken(c.sessionToken))
            val mode = if (want) android.support.v4.media.session.PlaybackStateCompat.REPEAT_MODE_ALL
                else android.support.v4.media.session.PlaybackStateCompat.REPEAT_MODE_NONE
            if (compat.repeatMode != mode) compat.transportControls.setRepeatMode(mode)
        } catch (_: Exception) {}
    }

    /** Was the last recorded track one of the playlist's final two songs? (YT Music, needs the track list) */
    /** Last track per playlist that we KNOW came from it (title, artist). */
    private val lastGood = HashMap<String, Pair<String, String?>>()
    private var whyBelongs = ""
    private var loggedCheck: String? = null

    /** Was the last track that surely came from the playlist one of its final three songs? */
    private fun endedAfterLast(p: Playlist, good: Pair<String, String?>?): Boolean {
        val items = YtApi.cached(this, p.listId) ?: return false
        val (t, a) = good ?: (p.lastTitle ?: return false) to p.lastArtist
        if (items.size < 2) return false
        return YtApi.match(items.takeLast(3), t, a) != null
    }

    private fun isRefreshing(p: Playlist): Boolean {
        if (p.listId in refreshing) return true
        val last = lastRefresh[p.listId] ?: return false
        return SystemClock.elapsedRealtime() - last < 3_000
    }

    /** The playlist ran out and the app moved on to other songs: start it again from the top. */
    private fun restartLoop(p: Playlist) {
        val now = SystemClock.elapsedRealtime()
        if (now - loopedAt < 30_000) return
        loopedAt = now
        unmatched.clear()
        Store.update(this, p.id) { it.lastTitle = null; it.lastArtist = null; it.lastVideoId = null; it.lastPos = 0 }
        toast("🔁 ${p.name} selesai — diulang dari awal")
        AaLog.log(this, "LOOP: ${p.name} habis → diulang dari awal")
        lastGood.remove(p.id)
        start(this, Store.get(this, p.id) ?: p, fromStart = true, viaSession = true) { }
    }

    var nowTitle: String? = null; private set
    var nowArtist: String? = null; private set
    var nowPlaying = false; private set
    var nowService: String? = null; private set
    val resuming get() = pending != null

    /** Listeners (e.g. AutoService) notified whenever a player's state changes. */
    val listeners = LinkedHashSet<() -> Unit>()

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        AaLog.orderIfChanged(this, "sesi berubah")
        attach(list ?: emptyList())
    }
    private var logTitle: String? = null
    private var logState = -1

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) { tick() }
        override fun onPlaybackStateChanged(state: PlaybackState?) { tick() }
        override fun onQueueChanged(queue: MutableList<MediaSession.QueueItem>?) { tick() }
        override fun onSessionDestroyed() { refreshSessions() }
    }

    private val periodic = object : Runnable {
        override fun run() { record(); handler.postDelayed(this, 5000) }
    }

    private val resumeLoop = object : Runnable {
        override fun run() { if (stepResume()) handler.postDelayed(this, 500) }
    }

    override fun onListenerConnected() {
        instance = this
        val m = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        msm = m
        try {
            m.addOnActiveSessionsChangedListener(sessionsListener, cn(), handler)
        } catch (_: SecurityException) { }
        val sp = getSharedPreferences("lanjut", MODE_PRIVATE)
        if (!sp.getBoolean("fix151", false)) {
            Store.all(this).filter { it.service == "spotify" }.forEach { p ->
                Store.update(this, p.id) {
                    it.lastTitle = null; it.lastArtist = null; it.lastVideoId = null; it.lastPos = 0
                    it.queueTitle = null
                    if (it.name == "Play Queue") { it.name = "Playlist Spotify"; it.nameAuto = true }
                }
            }
            sp.edit().putBoolean("fix151", true).apply()
        }
        refreshSessions()
        handler.removeCallbacks(periodic)
        handler.post(periodic)
    }

    override fun onListenerDisconnected() {
        try { msm?.removeOnActiveSessionsChangedListener(sessionsListener) } catch (_: Exception) {}
        handler.removeCallbacksAndMessages(null)
        controllers.values.forEach { it.unregisterCallback(callback) }
        controllers.clear()
        instance = null
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun cn() = ComponentName(this, MediaWatcher::class.java)

    // ---------------------------------------------------------------- sessions

    private fun refreshSessions() {
        try { attach(msm?.getActiveSessions(cn()) ?: emptyList()) } catch (_: SecurityException) {}
    }

    private fun attach(list: List<MediaController>) {
        for (p in listOf(YTM, SPOTIFY)) {
            val fresh = list.firstOrNull { it.packageName == p }
            val old = controllers[p]
            if (fresh?.sessionToken == old?.sessionToken) continue
            old?.unregisterCallback(callback)
            if (fresh != null) { controllers[p] = fresh; fresh.registerCallback(callback, handler) }
            else controllers.remove(p)
        }
        tick()
    }

    fun controllerFor(service: String): MediaController? = controllers[pkg(service)]

    /** The player to show/control: whichever is playing, else the active playlist's app. */
    fun currentController(): MediaController? {
        controllers.values.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }?.let { return it }
        val active = Store.activeId(this)?.let { Store.get(this, it) }
        return active?.let { controllerFor(it.service) } ?: controllers[YTM] ?: controllers[SPOTIFY]
    }

    private fun tick() {
        val c = currentController()
        nowTitle = c?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
        nowArtist = c?.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
        nowPlaying = c?.playbackState?.state == PlaybackState.STATE_PLAYING
        nowService = when (c?.packageName) { SPOTIFY -> "spotify"; YTM -> "ytm"; else -> null }
        val stNow = c?.playbackState?.state ?: -1
        if (nowTitle != logTitle || stNow != logState) {
            if (nowTitle != logTitle) AaLog.log(this, "LAGU  ${nowService ?: "-"}: ${nowTitle ?: "-"}")
            else AaLog.log(this, "STATUS ${nowService ?: "-"}: ${if (stNow == PlaybackState.STATE_PLAYING) "play" else stNow.toString()}")
            logTitle = nowTitle; logState = stNow
            AaLog.orderIfChanged(this, "setelah lagu/status")
        }
        if (nowPlaying && c != null && !RadioClient.isPlaying) {
            val svc = nowService ?: "ytm"
            Lyrics.onMusic(nowTitle, nowArtist, c.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0) {
                live(svc)?.pos ?: 0
            }
        }
        if (pending != null) stepResume() else record()
        listeners.toList().forEach { try { it() } catch (_: Exception) {} }
    }

    private fun currentPos(st: PlaybackState?): Long {
        if (st == null) return 0
        var p = st.position
        if (st.state == PlaybackState.STATE_PLAYING && st.lastPositionUpdateTime > 0) {
            p += ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
        }
        return maxOf(0, p)
    }

    // ---------------------------------------------------------------- remote control

    /** Ask an app's session to play a URI; wake the app first if it has no session. */
    fun playViaSession(pkg: String, uri: Uri, msg: (String) -> Unit) {
        controllers[pkg]?.let { it.transportControls.playFromUri(uri, null); return }
        msg("Membangunkan ${if (pkg == SPOTIFY) "Spotify" else "YouTube Music"}…")
        wake(pkg)
        val t0 = SystemClock.elapsedRealtime()
        handler.post(object : Runnable {
            override fun run() {
                val c = controllers[pkg]
                when {
                    c != null -> handler.postDelayed({ c.transportControls.playFromUri(uri, null) }, 600)
                    SystemClock.elapsedRealtime() - t0 > 10_000 -> {
                        pending = null
                        msg("Aplikasi musik tidak merespons — buka sekali di HP, lalu coba lagi")
                    }
                    else -> handler.postDelayed(this, 400)
                }
            }
        })
    }

    /** After opening a ":play" link: if the track didn't change / nothing plays, push it via the session. */
    fun ensureStarted(pkg: String, uri: Uri, titleBefore: String?) {
        val t0 = SystemClock.elapsedRealtime()
        handler.postDelayed(object : Runnable {
            override fun run() {
                val c = controllers[pkg]
                val playing = c?.playbackState?.state == PlaybackState.STATE_PLAYING
                val title = c?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                if (playing && (titleBefore == null || norm(title) != norm(titleBefore))) return
                if (c != null) { c.transportControls.playFromUri(uri, null); return }
                if (SystemClock.elapsedRealtime() - t0 < 10_000) handler.postDelayed(this, 700)
            }
        }, 4000)
    }

    /** Press "play" on the app's media-button receiver so it creates its media session. */
    private fun wake(pkg: String) {
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            try {
                sendBroadcast(Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg)
                    .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(action, KeyEvent.KEYCODE_MEDIA_PLAY)))
            } catch (_: Exception) {}
        }
    }

    // ---------------------------------------------------------------- recording

    private fun contextOf(c: MediaController): String? =
        c.metadata?.getString("com.spotify.music.extra.CONTEXT_URI")?.ifEmpty { null }

    private fun contextTitleOf(c: MediaController): String? =
        c.metadata?.getString("com.spotify.music.extra.CONTEXT_TITLE")?.trim()?.ifEmpty { null }

    /**
     * Spotify tells us exactly which playlist/album is playing (CONTEXT_URI), so we can record
     * into the right saved playlist even when it was started inside Spotify itself.
     * Returns true if it handled the recording.
     */
    private fun recordSpotify(all: List<Playlist>, activeId: String?): Boolean {
        val c = controllers[SPOTIFY] ?: return false
        val ctx = contextOf(c) ?: return false
        val md = c.metadata ?: return false
        val title = md.getString(MediaMetadata.METADATA_KEY_TITLE) ?: return false
        val st = c.playbackState ?: return false
        val playing = st.state == PlaybackState.STATE_PLAYING
        val active = all.firstOrNull { it.id == activeId }
        val match = all.firstOrNull { it.service == "spotify" && it.listId == ctx }
        if (match != null && playing) { lastSpotifyCtx = ctx; ensureRepeat(c); learnOrder(match, c) }

        if (match == null) {
            // The playlist we were on just ended and Spotify went on to other songs → loop it.
            if (playing && active?.service == "spotify" && lastSpotifyCtx == active.listId &&
                loopPlaylist && SystemClock.elapsedRealtime() - launchedAt > 15_000) {
                restartLoop(active); return true
            }
            // Something not in our list is playing on Spotify → let go of a Spotify playlist.
            if (playing && active?.service == "spotify" &&
                SystemClock.elapsedRealtime() - launchedAt > 15_000) Store.setActive(this, null)
            return active?.service == "spotify" || playing
        }
        if (match.id != activeId) {
            if (!playing) return active?.service == "spotify"
            Store.setActive(this, match.id)
        }
        val ct = contextTitleOf(c)
        val prefixed = ct != null && match.name != ct && match.name.endsWith(": $ct")
        if (ct != null && (match.nameAuto || match.name == "Play Queue" || prefixed)) {
            Store.update(this, match.id) { it.name = ct; it.nameAuto = false }
        }
        if (!playing && norm(match.lastTitle) != norm(title) && match.lastTitle != null) return true
        saveInto(match, c, md, title, md.getString(MediaMetadata.METADATA_KEY_ARTIST), st)
        return true
    }

    private fun trackIdOf(c: MediaController): String? =
        c.metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.startsWith("spotify:") }

    /** Does this track belong to playlist p, as far as we know? null = don't know enough. */
    private fun belongs(p: Playlist, c: MediaController, title: String, artist: String?): Boolean? {
        if (p.service == "spotify") {
            val qt = c.queueTitle?.toString()?.trim()?.ifEmpty { null }
            if (p.queueTitle != null && qt != null) return norm(qt) == norm(p.queueTitle)
        } else {
            val items = YtApi.cached(this, p.listId)
            if (!items.isNullOrEmpty()) {
                YtApi.match(items, title, artist)?.let { m ->
                    whyBelongs = "judul cocok (lagu ke ${items.indexOf(m) + 1} dari ${items.size})"; return true
                }
                // (No "seen before" check here: with the real track list it is the authority, and
                // the seen list could contain suggestions recorded by the old buggy version.)
                // Unknown track: maybe just added in YT Music. Re-read the playlist and don't
                // judge until that read is done.
                if (autoRefresh(p)) { whyBelongs = "daftar lagu sedang dibaca ulang"; return null }
                // Titles in YT Music and the API don't always agree. Second opinion: are the
                // upcoming tracks in YT Music's queue mostly from this playlist?
                val q = c.queue.orEmpty().take(15)
                if (q.size >= 4) {
                    val hit = q.count { qi ->
                        YtApi.match(items, qi.description.title?.toString() ?: "", qi.description.subtitle?.toString()) != null
                    }
                    if (hit * 2 >= q.size) { whyBelongs = "judul tidak ada, tapi $hit/${q.size} antrean dari playlist"; return true }
                    whyBelongs = "judul tidak ada, antrean $hit/${q.size} dari playlist"
                } else whyBelongs = "judul tidak ada di ${items.size} lagu"
                return false
            }
        }
        whyBelongs = "tidak ada daftar lagu (API)"
        // Without the playlist's track list (no API key / private playlist) we can't tell new
        // songs from autoplay, so never drop the playlist on a guess.
        return null
    }

    private val lastRefresh = HashMap<String, Long>()

    private val refreshing = HashSet<String>()

    /**
     * A track we don't know may have been added to the playlist in YT Music → re-read it
     * (max every 10 min). Returns true while that read is running or just finished (≤ 20 s),
     * i.e. "too early to say this track isn't in the playlist".
     */
    private fun autoRefresh(p: Playlist): Boolean {
        if (Store.apiKey(this) == null) return false
        val now = SystemClock.elapsedRealtime()
        if (p.listId in refreshing) return true
        val last = lastRefresh[p.listId]
        if (last != null && now - last < 3_000) return true
        if (last != null && now - last < 600_000) return false
        lastRefresh[p.listId] = now
        refreshing.add(p.listId)
        Thread {
            YtApi.refresh(this, p.listId)
            handler.post { refreshing.remove(p.listId); lastRefresh[p.listId] = SystemClock.elapsedRealtime() }
        }.start()
        return true
    }

    fun record() {
        if (pending != null || jumpLeft > 0) return
        val all = Store.all(this)
        if (recordSpotify(all, Store.activeId(this))) return
        val activeId = Store.activeId(this) ?: return
        val active = all.firstOrNull { it.id == activeId } ?: return
        val c = controllerFor(active.service) ?: return
        val md = c.metadata ?: return
        val title = md.getString(MediaMetadata.METADATA_KEY_TITLE) ?: return
        val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST)
        val st = c.playbackState ?: return
        if (st.state == PlaybackState.STATE_NONE || st.state == PlaybackState.STATE_ERROR) return
        val playing = st.state == PlaybackState.STATE_PLAYING
        val sinceLaunch = SystemClock.elapsedRealtime() - launchedAt

        // The other app started playing → this playlist is no longer what's on.
        val otherPlaying = controllers.values.any {
            it !== c && it.playbackState?.state == PlaybackState.STATE_PLAYING
        }
        if (otherPlaying && !playing && sinceLaunch > 15_000) { Store.setActive(this, null); return }

        // Switched playlist inside the app (or autoplay radio after the end)?
        // Only let go after 3 DIFFERENT tracks in a row that don't belong (one odd title, or
        // sitting on one track for a while, must not drop the playlist).
        val b = if (playing && sinceLaunch > 15_000) belongs(active, c, title, artist) else null
        // While the playlist is being re-read we don't know yet whether this track is in it:
        // record nothing (recording a suggestion here is what used to break the loop).
        if (playing && sinceLaunch > 15_000 && loggedCheck != "$activeId|$title") {
            loggedCheck = "$activeId|$title"
            AaLog.log(this, "CEK \"$title\" → ${when (b) { true -> "DI playlist"; false -> "BUKAN playlist"; else -> "belum tahu" }} · $whyBelongs")
        }
        if (b == null && playing && isRefreshing(active)) return
        if (b == true) lastGood[active.id] = title to artist
        if (b == false) {
            val good = lastGood[active.id]
            val ended = endedAfterLast(active, good)
            AaLog.log(this, "LOOP? \"$title\" bukan dari playlist · terakhir dari playlist: \"${good?.first}\" · di akhir daftar: $ended")
            if (loopPlaylist && ended) { restartLoop(active); return }
            unmatched.add(norm(title))
            if (unmatched.size < 3) return
            unmatched.clear()
            val other = all.firstOrNull {
                it.id != activeId && it.service == active.service && belongs(it, c, title, artist) == true
            }
            Store.setActive(this, other?.id)
            if (other != null) saveInto(other, c, md, title, artist, st)
            return
        }
        unmatched.clear()
        if (playing) ensureRepeat(c)
        if (!playing && norm(active.lastTitle) != norm(title) && active.lastTitle != null) return
        saveInto(active, c, md, title, artist, st)
    }

    private fun saveInto(p: Playlist, c: MediaController, md: MediaMetadata, title: String, artist: String?, st: PlaybackState) {
        val pos = currentPos(st)
        val sameTrack = norm(p.lastTitle) == norm(title)
        val id = if (p.service == "spotify") trackIdOf(c)
        else if (sameTrack && p.lastVideoId != null) p.lastVideoId
        else YtApi.cached(this, p.listId)?.let { YtApi.match(it, title, artist) }?.videoId
        Store.update(this, p.id) {
            it.lastTitle = title
            it.lastArtist = artist
            it.lastVideoId = id
            it.lastPos = pos
            it.lastDuration = md.getLong(MediaMetadata.METADATA_KEY_DURATION)
            it.updatedAt = System.currentTimeMillis()
        }
        if (!sameTrack) Store.addSeen(this, p.id, listOf(norm(title)))
    }

    // ---------------------------------------------------------------- resume

    fun beginResume(r: Resume?) {
        launchedAt = SystemClock.elapsedRealtime()
        pending = r
        handler.removeCallbacks(resumeLoop)
        if (r != null) handler.postDelayed(resumeLoop, 800)
    }

    // ---------------------------------------------------------------- live info for the UI

    /** Live state of an app's player, or null if it has no session. */
    data class Live(val title: String?, val artist: String?, val pos: Long, val dur: Long, val playing: Boolean, val trackId: String?)

    // ---------------------------------------------------------------- "lagu ke X dari Y"

    /** Spotify doesn't share a playlist's contents, so we learn the order from its queue. */
    private fun orderPrefs() = getSharedPreferences("order", MODE_PRIVATE)
    private fun order(pid: String) = (orderPrefs().getString(pid, "") ?: "").split(',').filter { it.isNotEmpty() }
    private fun totalOf(pid: String) = orderPrefs().getInt("$pid#n", 0)
    private fun saveOrder(pid: String, l: List<String>, total: Int) =
        orderPrefs().edit().putString(pid, l.joinToString(",")).putInt("$pid#n", total).apply()

    /** Spotify's queue starts at the current track; ids from there on. */
    private fun queueIds(c: MediaController): List<String> {
        val q = c.queue.orEmpty()
        val act = c.playbackState?.activeQueueItemId ?: -1
        val from = q.indexOfFirst { it.queueId == act }.let { if (it < 0) 0 else it }
        return q.drop(from).mapNotNull { it.description.mediaId }
    }

    /** Playlist p was just started from its first track: remember the order from here. */
    private val anchorWanted = HashMap<String, String?>()   // playlist id → title playing at launch
    fun wantAnchor(p: Playlist, titleAtLaunch: String?) { if (p.service == "spotify") anchorWanted[p.id] = titleAtLaunch }

    private fun anchor(pid: String, c: MediaController) {
        val ids = queueIds(c)
        if (ids.size >= 2) saveOrder(pid, ids, 0)
    }

    private fun learnOrder(p: Playlist, c: MediaController) {
        if (anchorWanted.containsKey(p.id)) {
            val t0 = anchorWanted[p.id]
            val t = c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            if (t != null && norm(t) != norm(t0) && pending == null && jumpLeft == 0) {
                anchorWanted.remove(p.id); anchor(p.id, c)
            }
            return
        }
        val ids = queueIds(c)
        val l = order(p.id)
        if (ids.isEmpty() || l.isEmpty()) return
        val k = l.indexOf(ids[0])
        if (k < 0) return
        // With repeat on, the queue wraps around to the first track → that gives the total.
        val wrap = ids.indexOf(l[0]).takeIf { it > 0 }
        val fresh = if (wrap != null) ids.subList(0, wrap) else ids
        var total = totalOf(p.id)
        if (wrap != null) total = k + wrap
        val merged = if (k + fresh.size > l.size) l.subList(0, k) + fresh else l
        if (merged.size != l.size || total != totalOf(p.id)) saveOrder(p.id, merged, total)
    }

    /** (track number 1-based, total or 0 if not known yet) for the playlist that is playing. */
    fun trackNumber(p: Playlist): Pair<Int, Int>? {
        val c = controllerFor(p.service) ?: return null
        if (p.service == "spotify") {
            val cur = trackIdOf(c) ?: return null
            val l = order(p.id)
            val i = l.indexOf(cur)
            if (i < 0) return null
            val total = totalOf(p.id)
            return (i + 1) to (if (total >= i + 1) total else 0)
        }
        val items = YtApi.cached(this, p.listId) ?: return null
        val title = c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: return null
        val m = YtApi.match(items, title, c.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)) ?: return null
        return (items.indexOf(m) + 1) to items.size
    }

    fun live(service: String): Live? {
        val c = controllerFor(service) ?: return null
        val md = c.metadata
        val st = c.playbackState
        return Live(
            md?.getString(MediaMetadata.METADATA_KEY_TITLE), md?.getString(MediaMetadata.METADATA_KEY_ARTIST),
            currentPos(st), md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0,
            st?.state == PlaybackState.STATE_PLAYING, trackIdOf(c)
        )
    }

    // ---------------------------------------------------------------- jump N tracks

    /** Tracks still to skip in an ongoing "⏩ Maju N lagu" (0 = idle). */
    var jumpLeft = 0; private set
    private var jumpTotal = 0
    private var jumpSvc = "ytm"
    private var jumpLastTitle: String? = null
    private var jumpLastAt = 0L
    private var jumpRetries = 0
    private val jumpLoop = object : Runnable {
        override fun run() { if (stepJump()) handler.postDelayed(this, 200) }
    }

    /** Press "next" n times, one at a time (waits for each track change so none get lost). */
    fun jumpForward(service: String, n: Int) {
        if (pending != null || n <= 0) return
        controllerFor(service) ?: return
        jumpSvc = service; jumpTotal = n; jumpLeft = n
        jumpLastTitle = null; jumpLastAt = 0; jumpRetries = 0
        toast("⏩ Maju $n lagu…")
        handler.removeCallbacks(jumpLoop)
        handler.post(jumpLoop)
    }

    fun cancelJump() {
        if (jumpLeft > 0) { jumpLeft = 0; handler.removeCallbacks(jumpLoop); toast("Lompat dihentikan"); record() }
    }

    private fun stepJump(): Boolean {
        val c = controllerFor(jumpSvc) ?: run { jumpLeft = 0; return false }
        val now = SystemClock.elapsedRealtime()
        val title = c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
        if (jumpLastAt != 0L) {
            if (norm(title) != norm(jumpLastTitle)) {
                // the previous "next" landed
                jumpLeft--; jumpRetries = 0
                if (jumpLeft <= 0) {
                    jumpLeft = 0
                    toast("Maju $jumpTotal lagu → \"${title ?: "?"}\"")
                    record(); tick()
                    return false
                }
            } else if (now - jumpLastAt < 3000) {
                return true                       // still waiting for the track to change
            } else if (++jumpRetries > 2) {
                val done = jumpTotal - jumpLeft
                jumpLeft = 0
                toast("Berhenti setelah $done lagu (mungkin playlist sudah habis)")
                record(); tick()
                return false
            }
        }
        jumpLastTitle = title
        jumpLastAt = now
        c.transportControls.skipToNext()
        listeners.toList().forEach { try { it() } catch (_: Exception) {} }
        return true
    }

    fun pause(service: String) { controllerFor(service)?.transportControls?.pause() }
    fun resumePlay(service: String) { controllerFor(service)?.transportControls?.play() }

    /** Stop an ongoing resume (e.g. from the app's status box). */
    fun cancelResume() { if (pending != null) finish("Pencarian lagu dihentikan") }

    private fun finish(msg: String?) {
        pending = null
        msg?.let { toast(it) }
    }

    /**
     * Spotify: the session exposes the upcoming queue (~50 tracks) with track ids, and allows
     * "next" even while paused. So: find the saved track in the queue, press "next" exactly
     * that many times, then play + seek. If it's further than the queue shows, jump a whole
     * queue-length and look again.
     */
    private fun stepSpotify(r: Resume, c: MediaController, now: Long): Boolean {
        if (now < r.batchUntil) return true
        val st = c.playbackState
        val playing = st?.state == PlaybackState.STATE_PLAYING
        val curId = trackIdOf(c)
        val title = c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)

        if (isTarget(r, c, title)) {
            if (!playing) {
                if (now - r.playSentAt > 1500) { c.transportControls.play(); r.playSentAt = now }
                return true
            }
            if (r.pos > 3000) {
                val dur = c.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0
                c.transportControls.seekTo(if (dur > 0 && r.pos > dur - 5000) maxOf(0, dur - 5000) else r.pos)
            }
            r.doneAt = now
            if (r.skips > 0) toast("Lanjut dari \"${r.title}\" (lompat ${r.skips} lagu)")
            return true
        }

        // Safety 1: we've left the playlist (end reached → Spotify recommendations / radio).
        val ctx = contextOf(c)
        if (r.skips > 0 && ctx != null && ctx != r.listId) {
            c.transportControls.pause()
            finish("Berhenti: lagu terakhir tidak ketemu di playlist ini"); return false
        }
        // Back at the first track after jumping → the saved track isn't in this playlist.
        if (r.firstTrackId == null) {
            r.firstTrackId = curId ?: title
            if (r.skips == 0 && norm(title) != norm(r.titleAtLaunch)) anchor(r.playlistId, c)
        }
        else if (r.skips > 0 && (curId ?: title) == r.firstTrackId) {
            finish("Lagu terakhir tidak ada di playlist ini"); return false
        }
        if (r.skips >= 400) { finish("Lagu terakhir tidak ketemu"); return false }

        // Locate the CURRENT track inside the queue. If the queue hasn't caught up with the
        // last batch of "next" presses yet, wait — counting from stale data overshoots.
        val q = c.queue.orEmpty()
        val from = q.indexOfFirst { d ->
            if (curId != null) d.description.mediaId == curId else norm(d.description.title?.toString()) == norm(title)
        }
        if (from < 0) {
            if (now - r.lastSkipAt < 5000) return true
            // Queue never lined up: fall back to one careful step.
            c.transportControls.skipToNext()
            r.skips++; r.lastSkipAt = now; r.batchUntil = now + 1500
            return true
        }
        val target = (from + 1 until q.size).firstOrNull { i ->
            val d = q[i].description
            if (r.trackId != null && d.mediaId != null) d.mediaId == r.trackId
            else norm(d.title?.toString()) == norm(r.title)
        }
        val n = when {
            target != null -> target - from
            // Safety 2: the queue isn't full (≈ the rest of the playlist is all visible) and
            // the track isn't in it → it's not in this playlist.
            q.size < 40 -> { finish("Lagu terakhir tidak ada di playlist ini"); return false }
            else -> maxOf(1, q.size - 1 - from)
        }
        if (r.skips == 0) toast("Mencari \"${r.title}\"…")
        repeat(n) { k -> handler.postDelayed({ c.transportControls.skipToNext() }, k * 300L) }
        r.skips += n
        r.lastSkipAt = now + n * 300L
        r.batchUntil = now + n * 300L + 2000
        return true
    }

    private fun isTarget(r: Resume, c: MediaController, title: String?): Boolean {
        if (r.trackId != null) trackIdOf(c)?.let { return it == r.trackId }
        return norm(title) == norm(r.title)
    }

    /** One step of the resume state machine. Returns true to keep looping. */
    private fun stepResume(): Boolean {
        val r = pending ?: return false
        val now = SystemClock.elapsedRealtime()
        val limit = if (r.hasVid) 30_000 else 240_000
        if (now - r.started > limit) { finish("Lagu terakhir tidak ketemu, diputar dari awal"); return false }
        if (r.doneAt > 0) {
            if (now - r.doneAt > 2500) { finish(null); return false }
            return true
        }
        val c = controllerFor(r.service) ?: return true
        val title = c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
        val st = c.playbackState
        val playing = st?.state == PlaybackState.STATE_PLAYING

        // Wait until the app has actually switched to the new playlist.
        if (!r.seenChange) {
            val ctx = if (r.service == "spotify") contextOf(c) else null
            if (ctx != null) {
                // Spotify reports the playing playlist exactly — wait for it to be ours.
                if (ctx == r.listId) r.seenChange = true
                else if (now - r.started < 15_000) return true
                else { finish("Spotify belum memutar playlist ini — coba tekan ▶ lagi"); return false }
            }
            else if (title != null && norm(title) != norm(r.titleAtLaunch)) r.seenChange = true
            else if (now - r.started > 7000) r.seenChange = true
            else return true
        }

        if (r.service == "spotify") return stepSpotify(r, c, now)

        if (isTarget(r, c, title)) {
            if (!playing && now - r.started < 20_000) return true
            if (r.pos > 3000) {
                val dur = c.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0
                val target = if (dur > 0 && r.pos > dur - 5000) maxOf(0, dur - 5000) else r.pos
                c.transportControls.seekTo(target)
            }
            r.doneAt = now
            if (r.skips > 0) toast("Lanjut dari \"${r.title}\" (lompat ${r.skips} lagu)")
            return true
        }

        if (r.hasVid) return true // YT Music should land on it by itself; just wait.

        // Press "next" until the right track plays. The user pausing stops the search.
        if (!playing) {
            val stopped = st?.state == PlaybackState.STATE_PAUSED || st?.state == PlaybackState.STATE_STOPPED
            if (r.skips > 0 && stopped && now - r.lastSkipAt > 1500) { finish("Pencarian lagu dihentikan"); return false }
            return true
        }
        if (r.firstTitle == null) r.firstTitle = title
        else if (r.skips > 2 && norm(title) == norm(r.firstTitle)) {
            finish("Lagu terakhir tidak ada di playlist ini"); return false
        }
        val changed = norm(title) != norm(r.lastSkipTitle)
        if ((changed && now - r.lastSkipAt > 400) || now - r.lastSkipAt > 4000) {
            if (r.skips >= 150) { finish("Lagu terakhir tidak ketemu di playlist ini"); return false }
            if (r.skips == 0) toast("Mencari \"${r.title}\"…")
            r.lastSkipTitle = title
            r.lastSkipAt = now
            r.skips++
            c.transportControls.skipToNext()
        }
        return true
    }

    private fun toast(msg: String) =
        handler.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }

    // ---------------------------------------------------------------- diagnostics

    private val actionNames = listOf(
        "STOP", "PAUSE", "PLAY", "REWIND", "PREV", "NEXT", "FF", "RATING", "SEEK_TO", "PLAY_PAUSE",
        "PLAY_FROM_MEDIA_ID", "PLAY_FROM_SEARCH", "SKIP_TO_QUEUE_ITEM", "PLAY_FROM_URI", "PREPARE",
        "PREP_MEDIA_ID", "PREP_SEARCH", "PREP_URI", "SPEED"
    )

    private fun describe(c: MediaController, sb: StringBuilder) {
        sb.append("Paket: ").append(c.packageName).append('\n')
        sb.append("queueTitle: ").append(c.queueTitle).append('\n')
        val st = c.playbackState
        sb.append("state: ").append(st?.state).append("  pos: ").append(currentPos(st))
            .append("  activeQueueItemId: ").append(st?.activeQueueItemId).append('\n')
        val acts = st?.actions ?: 0
        sb.append("actions: ").append(actionNames.filterIndexed { i, _ -> acts and (1L shl i) != 0L }.joinToString(" "))
            .append('\n')
        sb.append("-- metadata --\n")
        c.metadata?.let { md ->
            for (k in md.keySet()) {
                val v: Any? = md.getText(k) ?: md.getLong(k).takeIf { it != 0L }
                if (v != null) sb.append(k.removePrefix("android.media.metadata.")).append(" = ").append(v).append('\n')
            }
        }
        val q = c.queue
        sb.append("-- queue (").append(q?.size ?: "null").append(") --\n")
        q?.take(5)?.forEach {
            sb.append("#").append(it.queueId).append(" id=").append(it.description.mediaId)
                .append(" | ").append(it.description.title).append(" | ").append(it.description.subtitle).append('\n')
        }
    }

    fun diagnostics(): String {
        val sb = StringBuilder()
        if (controllers.isEmpty()) {
            sb.append("Sesi YouTube Music / Spotify tidak aktif.\nPutar lagu dulu, lalu buka ini lagi.\n")
            try {
                val l = msm?.getActiveSessions(cn()) ?: emptyList()
                sb.append("Sesi aktif lain: ").append(l.joinToString { s -> s.packageName })
            } catch (_: Exception) {}
            return sb.toString()
        }
        for (p in listOf(YTM, SPOTIFY)) controllers[p]?.let { describe(it, sb); sb.append('\n') }
        val active = Store.activeId(this)?.let { Store.get(this, it) }
        sb.append("Playlist aktif: ").append(active?.name).append(" (").append(active?.service).append(")")
        active?.let {
            if (it.service == "ytm") sb.append("\nCache lagu: ").append(YtApi.cached(this, it.listId)?.size ?: "belum ada")
            else sb.append("\nqueueTitle tersimpan: ").append(it.queueTitle)
            sb.append("\nID lagu tersimpan: ").append(it.lastVideoId)
        }
        sb.append("\nAPI key: ").append(if (Store.apiKey(this) != null) "terisi" else "belum")
        return sb.toString()
    }
}
