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
    val imported: Boolean
)

data class Playlist(val id: String, var name: String, val tracks: MutableList<String>)

/** Sauvegarde locale : playlists, fichiers importés, morceaux masqués. */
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
            Track(u, Uri.parse(u), o.optString("title"), o.optString("artist"), o.optLong("dur"), true)
        }
    } catch (e: Exception) {
        mutableListOf()
    }

    fun saveImports(list: List<Track>) {
        val a = JSONArray()
        list.forEach { t ->
            a.put(JSONObject().put("uri", t.id).put("title", t.title).put("artist", t.artist).put("dur", t.dur))
        }
        p.edit().putString("imports", a.toString()).apply()
    }

    fun loadHidden(): MutableSet<String> = (p.getStringSet("hidden", emptySet()) ?: emptySet()).toMutableSet()

    fun saveHidden(s: Set<String>) {
        p.edit().putStringSet("hidden", HashSet(s)).apply()
    }
}
