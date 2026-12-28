package fr.mamusique

import android.content.Context
import android.net.Uri
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** Tout ce qui parle à Google Drive : autorisation, liste des musiques, téléchargement. */
object Drive {
    private const val SCOPE = "https://www.googleapis.com/auth/drive.readonly"
    private const val TOKEN_LIFE = 45 * 60 * 1000L

    @Volatile private var token: String? = null
    @Volatile private var tokenTime = 0L

    class AuthException : Exception("Autorisation Google nécessaire")

    data class DFile(val id: String, val name: String, val size: Long, val folder: String = "", val created: Long = 0L)

    fun request(): AuthorizationRequest =
        AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE))).build()

    fun setToken(t: String?) {
        token = t
        tokenTime = System.currentTimeMillis()
    }

    fun forgetToken() {
        token = null
        tokenTime = 0L
    }

    fun mediaUrl(id: String) = "https://www.googleapis.com/drive/v3/files/$id?alt=media"

    fun isDrive(uri: Uri?) = uri?.host == "www.googleapis.com"

    fun fileId(trackId: String) = trackId.removePrefix("gd:")

    /** Renvoie un jeton valide, en le renouvelant sans rien afficher si possible. À appeler hors du thread principal. */
    fun tokenBlocking(ctx: Context): String? {
        val t = token
        if (t != null && System.currentTimeMillis() - tokenTime < TOKEN_LIFE) return t
        return try {
            val res = Tasks.await(
                Identity.getAuthorizationClient(ctx.applicationContext).authorize(request()),
                20, TimeUnit.SECONDS
            )
            if (res.hasResolution()) null else res.accessToken?.also { setToken(it) }
        } catch (e: Exception) {
            null
        }
    }

    private fun open(url: String, tok: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("Authorization", "Bearer $tok")
        c.connectTimeout = 20000
        c.readTimeout = 30000
        if (c.responseCode == 401 || c.responseCode == 403) {
            c.disconnect()
            forgetToken()
            throw AuthException()
        }
        if (c.responseCode !in 200..299) {
            val code = c.responseCode
            c.disconnect()
            throw IOException("erreur $code")
        }
        return c
    }

    private fun listRaw(tok: String, query: String, fieldList: String, each: (JSONObject) -> Unit) {
        var page: String? = null
        val q = URLEncoder.encode(query, "UTF-8")
        val fields = URLEncoder.encode("nextPageToken,files($fieldList)", "UTF-8")
        do {
            var url = "https://www.googleapis.com/drive/v3/files?q=$q&pageSize=1000&fields=$fields"
            if (page != null) url += "&pageToken=" + URLEncoder.encode(page, "UTF-8")
            val c = open(url, tok)
            val body = try { c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
            val j = JSONObject(body)
            val files = j.optJSONArray("files") ?: JSONArray()
            for (i in 0 until files.length()) each(files.getJSONObject(i))
            page = j.optString("nextPageToken").ifEmpty { null }
        } while (page != null)
    }

    /** Toutes les musiques du Drive (hors corbeille), avec le nom de leur dossier. */
    fun listAudio(tok: String): List<DFile> {
        val folders = mutableMapOf<String, String>()
        listRaw(tok, "mimeType = 'application/vnd.google-apps.folder' and trashed = false", "id,name") {
            folders[it.getString("id")] = it.optString("name")
        }
        val out = mutableListOf<DFile>()
        listRaw(tok, "mimeType contains 'audio/' and trashed = false", "id,name,size,parents,createdTime") { f ->
            val parent = f.optJSONArray("parents")?.optString(0) ?: ""
            val created = try {
                java.time.Instant.parse(f.optString("createdTime")).toEpochMilli()
            } catch (e: Exception) { 0L }
            out.add(
                DFile(
                    f.getString("id"), f.optString("name"),
                    f.optString("size").toLongOrNull() ?: 0L, folders[parent] ?: "", created
                )
            )
        }
        return out
    }

    fun offlineDir(ctx: Context) = File(ctx.filesDir, "hors-ligne").apply { mkdirs() }

    fun offlineFile(ctx: Context, trackId: String) = File(offlineDir(ctx), fileId(trackId) + ".audio")

    /** Télécharge un morceau pour l'écouter sans réseau. */
    fun download(ctx: Context, trackId: String, tok: String) {
        val dest = offlineFile(ctx, trackId)
        if (dest.exists()) return
        val tmp = File(dest.path + ".part")
        val c = open(mediaUrl(fileId(trackId)), tok)
        try {
            c.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
        } finally {
            c.disconnect()
        }
        if (!tmp.renameTo(dest)) {
            tmp.delete()
            throw IOException("écriture impossible")
        }
    }
}
