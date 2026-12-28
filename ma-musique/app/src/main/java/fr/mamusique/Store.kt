package fr.mamusique

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

data class Track(
    val id: String,
    val uri: Uri,
    val title: String,
    val artist: String,
    val dur: Long,
    val imported: Boolean,
    val drive: Boolean = false,
    val album: String = "",
    val genre: String = "",
    val added: Long = 0L,
    val trackNo: Int = 0
)

data class Playlist(val id: String, var name: String, val tracks: MutableList<String>)

/** Sauvegarde locale : playlists, fichiers importés, morceaux masqués, infos Drive. */
class Store(ctx: Context) {
    private val p = ctx.getSharedPreferences("data", Context.MODE_PRIVATE)

    fun loadPlaylists(): MutableList<Playlist> = try {
        val a = JSONArray(p.getString("playlists", "[]"))
        MutableList(a.length()) { i ->
            val o = a.getJSONObject(i)
            val t = o.getJSONArray("tracks")
            Playlist(o.getString("id"), o.getString("name"), MutableList(t.length()) { t.getString(it) })
        }
    } catch (e: Exception) {
        mutableListOf()
    }

    fun savePlaylists(list: List<Playlist>) {
        val a = JSONArray()
        list.forEach { pl ->
            a.put(JSONObject().put("id", pl.id).put("name", pl.name).put("tracks", JSONArray(pl.tracks)))
        }
        p.edit().putString("playlists", a.toString()).apply()
    }

    fun loadImports(): MutableList<Track> = try {
        val a = JSONArray(p.getString("imports", "[]"))
        MutableList(a.length()) { i ->
            val o = a.getJSONObject(i)
            val u = o.getString("uri")
            Track(
                u, Uri.parse(u), o.optString("title"), o.optString("artist"), o.optLong("dur"), true,
                album = o.optString("album"), genre = o.optString("genre"), added = o.optLong("added")
            )
        }
    } catch (e: Exception) {
        mutableListOf()
    }

    fun saveImports(list: List<Track>) {
        val a = JSONArray()
        list.forEach { t ->
            a.put(
                JSONObject().put("uri", t.id).put("title", t.title).put("artist", t.artist).put("dur", t.dur)
                    .put("album", t.album).put("genre", t.genre).put("added", t.added)
            )
        }
        p.edit().putString("imports", a.toString()).apply()
    }

    var driveConnected: Boolean
        get() = p.getBoolean("driveConnected", false)
        set(v) { p.edit().putBoolean("driveConnected", v).apply() }

    fun loadDrive(): List<Drive.DFile> = try {
        val a = JSONArray(p.getString("drive", "[]"))
        List(a.length()) { i ->
            val o = a.getJSONObject(i)
            Drive.DFile(o.getString("id"), o.optString("name"), o.optLong("size"), o.optString("folder"), o.optLong("created"))
        }
    } catch (e: Exception) {
        emptyList()
    }

    fun saveDrive(list: List<Drive.DFile>) {
        val a = JSONArray()
        list.forEach { f ->
            a.put(
                JSONObject().put("id", f.id).put("name", f.name).put("size", f.size)
                    .put("folder", f.folder).put("created", f.created)
            )
        }
        p.edit().putString("drive", a.toString()).apply()
    }

    fun loadDurs(): MutableMap<String, Long> = try {
        val o = JSONObject(p.getString("durs", "{}"))
        o.keys().asSequence().associateWith { o.getLong(it) }.toMutableMap()
    } catch (e: Exception) {
        mutableMapOf()
    }

    fun saveDurs(m: Map<String, Long>) {
        p.edit().putString("durs", JSONObject(m as Map<*, *>).toString()).apply()
    }

    /** Listes de textes par morceau : infos lues dans les fichiers ("meta") ou corrigées à la main ("edits"). */
    fun loadMeta(key: String): MutableMap<String, List<String>> = try {
        val o = JSONObject(p.getString(key, "{}"))
        o.keys().asSequence().associateWith { k ->
            val a = o.getJSONArray(k)
            List(a.length()) { a.optString(it) }
        }.toMutableMap()
    } catch (e: Exception) {
        mutableMapOf()
    }

    fun saveMeta(key: String, m: Map<String, List<String>>) {
        val o = JSONObject()
        m.forEach { (k, v) -> o.put(k, JSONArray(v)) }
        p.edit().putString(key, o.toString()).apply()
    }

    fun loadHidden(): MutableSet<String> = (p.getStringSet("hidden", emptySet()) ?: emptySet()).toMutableSet()

    fun saveHidden(s: Set<String>) {
        p.edit().putStringSet("hidden", HashSet(s)).apply()
    }
}
