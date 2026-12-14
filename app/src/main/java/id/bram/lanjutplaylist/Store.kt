package id.bram.lanjutplaylist

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class Playlist(
    val id: String,
    var name: String,
    var listId: String,
    var nameAuto: Boolean = false,
    /** "ytm" or "spotify". For Spotify, listId is a full URI like spotify:playlist:ID */
    var service: String = "ytm",
    var queueTitle: String? = null,
    var lastTitle: String? = null,
    var lastArtist: String? = null,
    var lastVideoId: String? = null,
    var lastPos: Long = 0,
    var lastDuration: Long = 0,
    var updatedAt: Long = 0,
) {
    fun toJson() = JSONObject().apply {
        put("id", id); put("name", name); put("listId", listId); put("nameAuto", nameAuto); put("service", service)
        put("queueTitle", queueTitle ?: JSONObject.NULL)
        put("lastTitle", lastTitle ?: JSONObject.NULL)
        put("lastArtist", lastArtist ?: JSONObject.NULL)
        put("lastVideoId", lastVideoId ?: JSONObject.NULL)
        put("lastPos", lastPos); put("lastDuration", lastDuration); put("updatedAt", updatedAt)
    }

    companion object {
        private fun JSONObject.str(k: String): String? =
            if (isNull(k)) null else optString(k).ifEmpty { null }

        fun fromJson(o: JSONObject) = Playlist(
            id = o.getString("id"),
            name = o.optString("name"),
            listId = o.optString("listId"),
            nameAuto = o.optBoolean("nameAuto"),
            service = o.optString("service", "ytm").ifEmpty { "ytm" },
            queueTitle = o.str("queueTitle"),
            lastTitle = o.str("lastTitle"),
            lastArtist = o.str("lastArtist"),
            lastVideoId = o.str("lastVideoId"),
            lastPos = o.optLong("lastPos"),
            lastDuration = o.optLong("lastDuration"),
            updatedAt = o.optLong("updatedAt"),
        )
    }
}

object Store {
    private const val PREF = "lanjut"

    private fun prefs(c: Context) = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun all(c: Context): MutableList<Playlist> {
        val raw = prefs(c).getString("playlists", "[]") ?: "[]"
        val arr = JSONArray(raw)
        return MutableList(arr.length()) { Playlist.fromJson(arr.getJSONObject(it)) }
    }

    fun saveAll(c: Context, list: List<Playlist>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        prefs(c).edit().putString("playlists", arr.toString()).apply()
    }

    fun get(c: Context, id: String) = all(c).firstOrNull { it.id == id }

    fun update(c: Context, id: String, block: (Playlist) -> Unit) {
        val list = all(c)
        list.firstOrNull { it.id == id }?.let { block(it); saveAll(c, list) }
    }

    fun add(c: Context, name: String, listId: String, nameAuto: Boolean, service: String = "ytm"): Playlist {
        val list = all(c)
        list.firstOrNull { it.listId == listId }?.let {
            if (!nameAuto) { it.name = name; it.nameAuto = false }
            saveAll(c, list); return it
        }
        val p = Playlist(UUID.randomUUID().toString(), name, listId, nameAuto, service)
        list.add(p); saveAll(c, list)
        return p
    }

    fun remove(c: Context, id: String) {
        saveAll(c, all(c).filterNot { it.id == id })
        if (activeId(c) == id) setActive(c, null)
    }

    fun move(c: Context, id: String, delta: Int) {
        val list = all(c)
        val i = list.indexOfFirst { it.id == id }
        val j = i + delta
        if (i < 0 || j < 0 || j >= list.size) return
        val p = list.removeAt(i); list.add(j, p); saveAll(c, list)
    }

    fun activeId(c: Context): String? = prefs(c).getString("active", null)
    fun setActive(c: Context, id: String?) = prefs(c).edit().putString("active", id).apply()

    fun apiKey(c: Context): String? = prefs(c).getString("apiKey", null)?.trim()?.ifEmpty { null }
    fun setApiKey(c: Context, k: String?) = prefs(c).edit().putString("apiKey", k?.trim()).apply()

    /** Track titles we've seen while a playlist was active (to detect switches made inside YT Music). */
    fun seen(c: Context, id: String): MutableSet<String> =
        HashSet(c.getSharedPreferences("seen", Context.MODE_PRIVATE).getStringSet(id, emptySet()) ?: emptySet())

    fun addSeen(c: Context, id: String, titles: Collection<String>) {
        val sp = c.getSharedPreferences("seen", Context.MODE_PRIVATE)
        val set = HashSet(sp.getStringSet(id, emptySet()) ?: emptySet())
        val before = set.size
        set.addAll(titles.filter { it.isNotEmpty() })
        if (set.size != before && set.size <= 1500) sp.edit().putStringSet(id, set).apply()
    }

    /** How many tracks the "⏩ Maju" button skips (10, 20, 30…). */
    var Context.jumpStep: Int
        get() = prefs(this).getInt("jumpStep", 10)
        set(v) = prefs(this).edit().putInt("jumpStep", v).apply()

    /** Loop the playlist instead of letting YT Music / Spotify continue with other songs. Default on. */
    var Context.loopPlaylist: Boolean
        get() = prefs(this).getBoolean("loop", true)
        set(v) = prefs(this).edit().putBoolean("loop", v).apply()

    /** Experiment: keep Lanjut Playlist's player on the Android Auto screen. Default off. */
    var Context.holdAuto: Boolean
        get() = prefs(this).getBoolean("holdAuto", false)
        set(v) = prefs(this).edit().putBoolean("holdAuto", v).apply()

    /** Experiment: pause → claim → play at a song's start. Off by default — it made YT Music go silent. */
    var Context.holdManeuver: Boolean
        get() = prefs(this).getBoolean("holdManeuver", false)
        set(v) = prefs(this).edit().putBoolean("holdManeuver", v).apply()

    var Context.seekToPos: Boolean
        get() = prefs(this).getBoolean("seek", true)
        set(v) = prefs(this).edit().putBoolean("seek", v).apply()

    /** Recognise a YT Music / YouTube or Spotify playlist (or Spotify album) link. Returns service to listId. */
    fun parseLink(text: String): Pair<String, String>? {
        Regex("open\\.spotify\\.com/(?:intl-[a-z]+/)?(playlist|album)/([A-Za-z0-9]+)").find(text)?.let {
            return "spotify" to "spotify:${it.groupValues[1]}:${it.groupValues[2]}"
        }
        Regex("spotify:(playlist|album):([A-Za-z0-9]+)").find(text)?.let {
            return "spotify" to "spotify:${it.groupValues[1]}:${it.groupValues[2]}"
        }
        return parseListId(text)?.let { "ytm" to it }
    }

    /** Pull a YouTube playlist id (list=...) out of any shared text / link. */
    fun parseListId(text: String): String? {
        Regex("[?&]list=([A-Za-z0-9_-]+)").find(text)?.let { return it.groupValues[1] }
        val t = text.trim()
        if (Regex("^(PL|OL|RD|LM|VL|UU|FL)[A-Za-z0-9_-]*$").matches(t)) return t.removePrefix("VL")
        return null
    }
}
