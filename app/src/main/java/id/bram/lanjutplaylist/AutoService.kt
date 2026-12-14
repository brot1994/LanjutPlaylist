package id.bram.lanjutplaylist

import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.media.MediaBrowserServiceCompat
import id.bram.lanjutplaylist.Store.holdAuto
import id.bram.lanjutplaylist.Store.jumpStep

/**
 * Makes Lanjut Playlist show up in Android Auto as a media app.
 * It plays no audio itself: picking a playlist tells YouTube Music / Spotify (through its media
 * session) to play it from the last track, and this app's player screen mirrors that app
 * and forwards play/pause/next/prev/seek to it.
 */
class AutoService : MediaBrowserServiceCompat() {

    private lateinit var session: MediaSessionCompat
    private val handler = Handler(Looper.getMainLooper())
    private var errorText: String? = null
    private var watcherHooked: MediaWatcher? = null
    /** What the car screen shows/controls: "music" (YT Music/Spotify) or "radio". */
    private var lastSource = "music"

    private val ACTIONS = PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
        PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_SEEK_TO or
        PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID or PlaybackStateCompat.ACTION_STOP

    private val mirror: () -> Unit = { handler.post { pushState(); maybeHold() } }

    // ------------------------------------------------------------ experiment: stay on screen

    private var holdTrack: String? = null
    private var lastHold = 0L

    /**
     * Android Auto shows the app whose media session was most recently active & playing —
     * that's YT Music / Spotify once they start. Re-activating our own (mirror) session
     * a few times per track moves it back to the top of that list.
     */
    private var holdState = -1

    private fun maybeHold() {
        if (!holdAuto || radio()) return
        val c = MediaWatcher.instance?.currentController() ?: return
        val state = c.playbackState?.state ?: return
        val t = c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
        // New track or play/pause: YT Music / Spotify just grabbed the screen → take it back
        // right away, then a few quick repeats while they settle.
        if (t != holdTrack || state != holdState) {
            holdTrack = t; holdState = state
            handler.removeCallbacks(burst)
            reassert(); lastHold = SystemClock.elapsedRealtime()
            for (d in longArrayOf(500, 1500, 3000, 5000, 8000, 12000)) handler.postDelayed(burst, d)
        }
        // Steady guard while music plays: every 10 s, so a late grab by YT Music / Spotify
        // (e.g. after a song ends by itself) doesn't stick.
        handler.removeCallbacks(guard)
        if (state == android.media.session.PlaybackState.STATE_PLAYING) handler.postDelayed(guard, 10_000)
    }

    private val guard = object : Runnable {
        override fun run() {
            if (!holdAuto || radio()) return
            val st = MediaWatcher.instance?.currentController()?.playbackState?.state
            if (st != android.media.session.PlaybackState.STATE_PLAYING) return
            reassert()
            handler.postDelayed(this, 10_000)
        }
    }

    private val burst = Runnable { if (holdAuto && !radio()) reassert() }

    private fun reassert() {
        AaLog.log(this, "KLAIM ULANG")
        AaLog.orderIfChanged(this, "sebelum klaim", force = true)
        handler.postDelayed({ AaLog.orderIfChanged(this, "0,5 dtk sesudah klaim", force = true) }, 500)
        // Look like a player that just *started* playing (buffering → playing), which is what
        // Android Auto seems to rank its dashboard pages by — not merely "became active".
        session.isActive = false
        session.setPlaybackState(PlaybackStateCompat.Builder().setActions(ACTIONS)
            .setState(PlaybackStateCompat.STATE_BUFFERING, 0, 0f, SystemClock.elapsedRealtime()).build())
        session.isActive = true
        handler.postDelayed({ pushState() }, 120)
    }

    private fun holdSoon() {
        if (!holdAuto) return
        holdTrack = null
        for (d in longArrayOf(800, 1500, 3000, 6000)) handler.postDelayed({ if (!radio()) reassert() }, d)
    }

    override fun onCreate() {
        super.onCreate()
        session = MediaSessionCompat(this, "LanjutPlaylist")
        session.setCallback(callback)
        sessionToken = session.sessionToken
        session.isActive = true
        RadioClient.listeners.add(mirror)
        hookWatcher()
        pushState()
    }

    override fun onDestroy() {
        AaLog.log(this, "Android Auto TERPUTUS")
        watcherHooked?.listeners?.remove(mirror)
        RadioClient.listeners.remove(mirror)
        handler.removeCallbacksAndMessages(null)
        session.release()
        super.onDestroy()
    }

    /** The watcher may (re)start after us; keep trying to hook into it. */
    private fun hookWatcher() {
        val w = MediaWatcher.instance
        if (w !== watcherHooked) {
            watcherHooked?.listeners?.remove(mirror)
            w?.listeners?.add(mirror)
            watcherHooked = w
            pushState()
        }
        handler.postDelayed({ hookWatcher() }, 3000)
    }

    // ------------------------------------------------------------ browse tree

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot {
        AaLog.log(this, "TERSAMBUNG oleh $clientPackageName")
        AaLog.orderIfChanged(this, "tersambung", force = true)
        return BrowserRoot("root", null)
    }

    private fun folder(id: String, title: String, sub: String) = MediaBrowserCompat.MediaItem(
        MediaDescriptionCompat.Builder().setMediaId(id).setTitle(title).setSubtitle(sub).build(),
        MediaBrowserCompat.MediaItem.FLAG_BROWSABLE
    )

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowserCompat.MediaItem>>) {
        val items = ArrayList<MediaBrowserCompat.MediaItem>()
        val all = Store.all(this)
        when (parentId) {
            "root" -> {
                items.add(folder("ytm", "YouTube Music", "${all.count { it.service == "ytm" }} playlist"))
                items.add(folder("spotify", "Spotify", "${all.count { it.service == "spotify" }} playlist"))
                items.add(folder("radio", "Radio", "${RadioStore.all(this).size} stasiun"))
            }
            "ytm", "spotify" -> {
                val active = Store.activeId(this)
                for (p in all.filter { it.service == parentId }) {
                    val sub = p.lastTitle?.let { "Lanjut: $it" + (p.lastArtist?.let { a -> " – $a" } ?: "") } ?: "Mulai dari awal"
                    val desc = MediaDescriptionCompat.Builder()
                        .setMediaId(p.id)
                        .setTitle((if (p.id == active) "♫ " else "") + p.name)
                        .setSubtitle(sub)
                        .build()
                    items.add(MediaBrowserCompat.MediaItem(desc, MediaBrowserCompat.MediaItem.FLAG_PLAYABLE))
                }
            }
            "radio" -> {
                val cur = RadioClient.stationId
                for (st in RadioStore.all(this)) {
                    val desc = MediaDescriptionCompat.Builder()
                        .setMediaId("radio:" + st.id)
                        .setTitle((if (st.id == cur) "📻 " else "") + st.name)
                        .setSubtitle(st.info)
                        .build()
                    items.add(MediaBrowserCompat.MediaItem(desc, MediaBrowserCompat.MediaItem.FLAG_PLAYABLE))
                }
            }
        }
        result.sendResult(items)
    }

    // ------------------------------------------------------------ controls

    private val callback = object : MediaSessionCompat.Callback() {
        override fun onCustomAction(action: String?, extras: Bundle?) {
            AaLog.log(this@AutoService, "TOMBOL $action")
            if (action != "jump" || radio()) return
            val w = MediaWatcher.instance ?: return
            if (w.jumpLeft > 0) { w.cancelJump(); return }
            w.jumpForward(w.nowService ?: "ytm", jumpStep)
        }

        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            AaLog.log(this@AutoService, "PILIH dari Android Auto: $mediaId")
            if (mediaId?.startsWith("radio:") == true) {
                val st = RadioStore.get(this@AutoService, mediaId.removePrefix("radio:")) ?: return
                lastSource = "radio"
                errorText = null
                RadioClient.play(this@AutoService, st)
                handler.postDelayed({ notifyChildrenChanged("radio") }, 1500)
                return
            }
            val p = mediaId?.let { Store.get(this@AutoService, it) } ?: return
            lastSource = "music"
            // Close the radio entirely (not just pause) so Android Auto stops treating us as radio.
            RadioClient.shutdown()
            errorText = null
            showMessage("Memutar ${p.name}…")
            MediaWatcher.start(this@AutoService, p, fromStart = false, viaSession = true) { m ->
                handler.post { showMessage(m) }
            }
            handler.postDelayed({ notifyChildrenChanged(p.service) }, 8000)
            holdSoon()
        }

        override fun onPlay() {
            if (radio()) RadioClient.resume(this@AutoService) else yt()?.play() ?: resumeActive()
        }
        override fun onPause() { if (radio()) RadioClient.pause() else yt()?.pause() }
        override fun onStop() { if (radio()) RadioClient.pause() else yt()?.pause() }
        override fun onSkipToNext() { if (radio()) RadioClient.step(this@AutoService, 1) else yt()?.skipToNext() }
        override fun onSkipToPrevious() { if (radio()) RadioClient.step(this@AutoService, -1) else yt()?.skipToPrevious() }
        override fun onSeekTo(pos: Long) { if (!radio()) yt()?.seekTo(pos) }
    }

    private fun yt() = MediaWatcher.instance?.currentController()?.transportControls

    /** Is the radio what's on (or was last chosen)? */
    private fun radio(): Boolean {
        if (RadioClient.isPlaying || RadioClient.isBuffering) { lastSource = "radio"; return true }
        val musicPlaying = MediaWatcher.instance?.currentController()?.playbackState?.state ==
            android.media.session.PlaybackState.STATE_PLAYING
        if (musicPlaying) {
            if (lastSource == "radio") handler.post { fromRadioToMusic() }
            lastSource = "music"; return false
        }
        return lastSource == "radio"
    }

    /**
     * YT Music / Spotify took over from the radio. Let go of the paused radio player completely
     * (otherwise Android Auto keeps treating us as "the radio") and claim the screen for music.
     */
    private fun fromRadioToMusic() {
        AaLog.log(this, "RADIO → MUSIK (radio ditutup)")
        if (!RadioClient.isPlaying && !RadioClient.isBuffering) RadioClient.shutdown()
        holdTrack = null; holdState = -1
        pushState()
        holdSoon()
    }

    /** "Play" with YT Music not running → resume the active (or first) playlist. */
    private fun resumeActive() {
        val p = Store.activeId(this)?.let { Store.get(this, it) } ?: Store.all(this).firstOrNull() ?: return
        callback.onPlayFromMediaId(p.id, null)
    }

    // ------------------------------------------------------------ mirroring

    private fun showMessage(m: String) {
        errorText = m
        pushState()
        handler.postDelayed({ if (errorText == m) { errorText = null; pushState() } }, 6000)
    }

    private fun pushRadioState() {
        val st = RadioClient.stationId?.let { RadioStore.get(this, it) }
        val mb = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, RadioClient.nowTitle ?: st?.name ?: "Radio")
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, (st?.name ?: "") + (st?.info?.let { " · $it" } ?: ""))
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_DESCRIPTION, "Radio")
        st?.let { mb.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, Viz.stationArt(it.name, it.info)) }
        session.setMetadata(mb.build())
        val state = when {
            RadioClient.isBuffering -> PlaybackStateCompat.STATE_BUFFERING
            RadioClient.isPlaying -> PlaybackStateCompat.STATE_PLAYING
            else -> PlaybackStateCompat.STATE_PAUSED
        }
        val sb = PlaybackStateCompat.Builder()
            .setActions(ACTIONS and PlaybackStateCompat.ACTION_SEEK_TO.inv())
            .setState(state, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1f, SystemClock.elapsedRealtime())
        RadioClient.status?.let { sb.setErrorMessage(PlaybackStateCompat.ERROR_CODE_APP_ERROR, it) }
        session.setPlaybackState(sb.build())
    }

    private fun pushState() {
        if (radio()) { pushRadioState(); return }
        val c = MediaWatcher.instance?.currentController()
        val md = c?.metadata
        val st = c?.playbackState

        val mb = MediaMetadataCompat.Builder()
        if (md != null) {
            mb.putString(MediaMetadataCompat.METADATA_KEY_TITLE, md.getString(MediaMetadata.METADATA_KEY_TITLE))
            // "Artist · Lagu 12/48" — the artist line shows on both the full player and the dashboard card.
            val playing = Store.activeId(this)?.let { Store.get(this, it) }
            val num = playing?.let { MediaWatcher.instance?.trackNumber(it) }
            val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: ""
            val tag = num?.let { (n, total) -> if (total > 0) "Lagu $n/$total" else "Lagu $n" }
            mb.putString(MediaMetadataCompat.METADATA_KEY_ARTIST,
                listOf(artist, tag ?: "").filter { it.isNotEmpty() }.joinToString("  ·  "))
            mb.putString(MediaMetadataCompat.METADATA_KEY_ALBUM, md.getString(MediaMetadata.METADATA_KEY_ALBUM))
            mb.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, md.getLong(MediaMetadata.METADATA_KEY_DURATION))
            (md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART))
                ?.let { mb.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it) }
        } else {
            mb.putString(MediaMetadataCompat.METADATA_KEY_TITLE, "Lanjut Playlist")
            mb.putString(MediaMetadataCompat.METADATA_KEY_ARTIST, "Pilih playlist dari daftar")
        }
        val active = Store.activeId(this)?.let { Store.get(this, it) }
        active?.let { mb.putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_DESCRIPTION, it.name) }
        session.setMetadata(mb.build())

        val sb = PlaybackStateCompat.Builder().setActions(ACTIONS)
        val err = errorText
        if (st != null) {
            sb.setState(st.state, st.position, st.playbackSpeed, st.lastPositionUpdateTime)
        } else {
            sb.setState(PlaybackStateCompat.STATE_PAUSED, 0, 1f, SystemClock.elapsedRealtime())
        }
        val step = jumpStep
        sb.addCustomAction(PlaybackStateCompat.CustomAction.Builder(
            "jump", "Maju $step lagu", R.drawable.ic_jump).build())
        if (err != null) {
            // Shown by Android Auto as a short message while keeping controls usable.
            sb.setErrorMessage(PlaybackStateCompat.ERROR_CODE_APP_ERROR, err)
        }
        session.setPlaybackState(sb.build())
    }
}
