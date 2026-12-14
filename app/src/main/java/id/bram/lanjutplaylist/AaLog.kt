package id.bram.lanjutplaylist

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Small on-device log for the Android Auto experiments: what we did, and the order of all
 * media sessions as Android ranks them (most likely what Android Auto's dashboard follows).
 * Kept in a file so it survives the app being closed; trimmed to the last ~600 lines.
 */
object AaLog {
    private const val MAX = 600
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var file: File? = null
    private val lines = ArrayList<String>()
    private var lastOrder = ""

    private fun init(c: Context) {
        if (file != null) return
        val f = File(c.applicationContext.filesDir, "aa_log.txt")
        file = f
        if (f.exists()) lines.addAll(f.readLines().takeLast(MAX))
    }

    @Synchronized
    fun log(c: Context, msg: String) {
        init(c)
        val line = fmt.format(Date()) + "  " + msg
        lines.add(line)
        if (lines.size > MAX + 100) {
            val keep = lines.takeLast(MAX); lines.clear(); lines.addAll(keep)
            try { file?.writeText(lines.joinToString("\n", postfix = "\n")) } catch (_: Exception) {}
        } else {
            try { file?.appendText(line + "\n") } catch (_: Exception) {}
        }
    }

    @Synchronized
    fun text(c: Context): String { init(c); return lines.joinToString("\n") }

    @Synchronized
    fun clear(c: Context) { init(c); lines.clear(); lastOrder = ""; try { file?.writeText("") } catch (_: Exception) {} }

    private fun short(pkg: String) = when (pkg) {
        "id.bram.lanjutplaylist" -> "LANJUT"
        MediaWatcher.YTM -> "YTMusic"
        MediaWatcher.SPOTIFY -> "Spotify"
        else -> pkg.substringAfterLast('.')
    }

    private fun st(s: Int?) = when (s) {
        PlaybackState.STATE_PLAYING -> "play"
        PlaybackState.STATE_PAUSED -> "pause"
        PlaybackState.STATE_BUFFERING -> "buf"
        PlaybackState.STATE_STOPPED -> "stop"
        PlaybackState.STATE_NONE, null -> "-"
        else -> s.toString()
    }

    /** "1.LANJUT(play) 2.YTMusic(play) 3.Spotify(pause)" — Android's own ranking of sessions. */
    fun order(c: Context): String = try {
        val m = c.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        m.getActiveSessions(ComponentName(c, MediaWatcher::class.java)).mapIndexed { i, s ->
            "${i + 1}.${short(s.packageName)}(${st(s.playbackState?.state)})"
        }.joinToString(" ")
    } catch (e: Exception) { "(urutan tidak terbaca: ${e.javaClass.simpleName})" }

    /** Log the session order only when it changed (or always, with force). */
    fun orderIfChanged(c: Context, why: String, force: Boolean = false) {
        val o = order(c)
        if (!force && o == lastOrder) return
        lastOrder = o
        log(c, "URUTAN [$why]  $o")
    }
}
