package fr.mamusique

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors

/** Pochettes des morceaux : lues dans les fichiers, gardées en petites images sur le téléphone. */
object Covers {
    private const val SIZE = 256
    private val mem = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val missing = Collections.synchronizedSet(HashSet<String>())
    private val pool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    private fun dir(ctx: Context) = File(ctx.filesDir, "pochettes").apply { mkdirs() }
    private fun key(id: String) = id.replace(Regex("[^A-Za-z0-9]"), "_")
    fun file(ctx: Context, id: String) = File(dir(ctx), key(id) + ".jpg")
    private fun noneFile(ctx: Context, id: String) = File(dir(ctx), key(id) + ".none")

    fun artworkUri(ctx: Context, id: String): Uri? = file(ctx, id).takeIf { it.exists() }?.let { Uri.fromFile(it) }

    /** À appeler quand de nouvelles pochettes ont été enregistrées. */
    fun forgetMissing() = missing.clear()

    /** Enregistre l'image trouvée dans un fichier (ou note qu'il n'y en a pas). */
    fun saveBytes(ctx: Context, id: String, bytes: ByteArray?) {
        val bmp = bytes?.let { decode(it) }
        if (bmp == null) {
            try { noneFile(ctx, id).createNewFile() } catch (e: Exception) { }
            return
        }
        save(ctx, id, bmp)
    }

    private fun save(ctx: Context, id: String, bmp: Bitmap) {
        try {
            file(ctx, id).outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        } catch (e: Exception) { }
        mem.put(id, bmp)
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        val o = BitmapFactory.Options()
        o.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        var s = 1
        while (o.outWidth / (s * 2) >= SIZE && o.outHeight / (s * 2) >= SIZE) s *= 2
        val o2 = BitmapFactory.Options()
        o2.inSampleSize = s
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2) ?: return null
        return ThumbnailUtils.extractThumbnail(b, SIZE, SIZE)
    }

    private fun picture(setup: (MediaMetadataRetriever) -> Unit): ByteArray? {
        val r = MediaMetadataRetriever()
        return try {
            setup(r)
            r.embeddedPicture
        } catch (e: Exception) {
            null
        } finally {
            try { r.release() } catch (e: Exception) { }
        }
    }

    /** Affiche la pochette d'un morceau dans une image (ou l'image par défaut). */
    fun load(ctx: Context, t: Track?, iv: ImageView) {
        iv.tag = t?.id
        if (t == null) {
            iv.setImageResource(R.drawable.cover_placeholder)
            return
        }
        val cached = mem.get(t.id)
        if (cached != null) {
            iv.setImageBitmap(cached)
            return
        }
        iv.setImageResource(R.drawable.cover_placeholder)
        if (missing.contains(t.id)) return
        val app = ctx.applicationContext
        pool.execute {
            val bmp = try { fetch(app, t) } catch (e: Exception) { null }
            if (bmp == null) {
                missing.add(t.id)
            } else {
                mem.put(t.id, bmp)
                main.post { if (iv.tag == t.id) iv.setImageBitmap(bmp) }
            }
        }
    }

    private fun fetch(ctx: Context, t: Track): Bitmap? {
        val f = file(ctx, t.id)
        if (f.exists()) return BitmapFactory.decodeFile(f.path)
        if (noneFile(ctx, t.id).exists()) return null
        if (t.drive) {
            // Les pochettes Drive sont lues pendant la lecture des infos ; sinon depuis le fichier hors ligne.
            val local = Drive.offlineFile(ctx, t.id)
            if (!local.exists()) return null
            saveBytes(ctx, t.id, picture { it.setDataSource(local.path) })
            return if (f.exists()) BitmapFactory.decodeFile(f.path) else null
        }
        val bmp: Bitmap? = if (Build.VERSION.SDK_INT >= 29 && !t.imported) {
            try { ctx.contentResolver.loadThumbnail(t.uri, Size(SIZE, SIZE), null) } catch (e: Exception) { null }
        } else {
            picture { it.setDataSource(ctx, t.uri) }?.let { decode(it) }
        }
        if (bmp == null) {
            try { noneFile(ctx, t.id).createNewFile() } catch (e: Exception) { }
            return null
        }
        save(ctx, t.id, bmp)
        return bmp
    }
}
