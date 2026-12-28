package fr.mamusique

import android.Manifest
import android.content.ComponentName
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.shape.RelativeCornerSize
import com.google.android.material.shape.ShapeAppearanceModel
import com.google.android.material.tabs.TabLayout
import com.google.common.util.concurrent.ListenableFuture
import java.text.Normalizer
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    // ------------------------------------------------------------------ écrans

    private enum class Mode { HOME, GROUP, GROUPS, PLAYLISTS, DETAIL, PICK, QUEUE }

    /** Un écran : HOME (accueil Drive ou téléphone), GROUP (un album, un artiste…), GROUPS (tous les albums…), etc. */
    private data class Screen(
        val mode: Mode,
        val key: String = "",
        val kind: String = "",
        val drive: Boolean = true
    )

    private data class Group(val name: String, val sub: String, val tracks: List<Track>)

    private data class Card(
        val title: String,
        val sub: String,
        val cover: Track?,
        val round: Boolean,
        val onClick: () -> Unit
    )

    private sealed class Row {
        data class T(val track: Track, val pos: Int, val ctx: Mode, val list: List<Track>) : Row()
        data class P(val pl: Playlist) : Row()
        data class H(val title: String, val action: String?, val onAction: (() -> Unit)?) : Row()
        data class S(val cards: List<Card>) : Row()
        data class C(val chips: List<Pair<String, () -> Unit>>) : Row()
        data class G(val group: Group, val round: Boolean, val onClick: () -> Unit) : Row()
    }

    private var stack = mutableListOf(Screen(Mode.HOME, drive = true))
    private val cur get() = stack.last()

    // ------------------------------------------------------------------ données

    private lateinit var store: Store
    private var scanned = listOf<Track>()
    private var imports = mutableListOf<Track>()
    private var hidden = mutableSetOf<String>()
    private var playlists = mutableListOf<Playlist>()
    private var tracks = listOf<Track>()      // téléphone
    private var driveTracks = listOf<Track>() // Google Drive
    private var driveFiles = listOf<Drive.DFile>()
    private var trackMap = mapOf<String, Track>()
    private var durs = mutableMapOf<String, Long>()
    private var meta = mutableMapOf<String, List<String>>()  // infos lues dans les MP3 du Drive
    private var edits = mutableMapOf<String, List<String>>() // corrections à la main
    private var query = ""
    private var scanning = true
    private var permDenied = false
    private var driveLoading = false
    private var needReconnect = false
    private var driveError: String? = null
    private var downloading = 0
    private var tagging = 0

    private val io = Executors.newSingleThreadExecutor()
    private val tagIo = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var dragging = false
    private var lastKey = ""

    // ------------------------------------------------------------------ vues

    private lateinit var tabs: TabLayout
    private lateinit var search: EditText
    private lateinit var plBar: View
    private lateinit var detailBar: View
    private lateinit var plName: TextView
    private lateinit var playAllBtn: MaterialButton
    private lateinit var shuffleBtn: MaterialButton
    private lateinit var offlineBtn: MaterialButton
    private lateinit var clearQueueBtn: MaterialButton
    private lateinit var addTracksBtn: MaterialButton
    private lateinit var renameBtn: MaterialButton
    private lateinit var deletePlBtn: MaterialButton
    private lateinit var info: TextView
    private lateinit var list: RecyclerView
    private lateinit var empty: View
    private lateinit var emptyText: TextView
    private lateinit var emptyBtn: MaterialButton
    private lateinit var pTitle: TextView
    private lateinit var pArtist: TextView
    private lateinit var pCover: ShapeableImageView
    private lateinit var tCur: TextView
    private lateinit var tDur: TextView
    private lateinit var seek: SeekBar
    private lateinit var bPlay: ImageButton
    private lateinit var bShuf: ImageButton
    private lateinit var bRep: ImageButton
    private val adapter = Adapter()

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            permDenied = res[audioPerm()] == false &&
                ContextCompat.checkSelfPermission(this, audioPerm()) != PackageManager.PERMISSION_GRANTED
            scan()
        }

    private val pickLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) importUris(uris)
        }

    private val authLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
            try {
                val data = r.data ?: throw IllegalStateException("annulé")
                val res = Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data)
                Drive.setToken(res.accessToken)
                store.driveConnected = true
                needReconnect = false
                refreshDrive()
            } catch (e: Exception) {
                toast("Connexion à Google annulée")
                render()
            }
        }

    private fun audioPerm() =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    // ------------------------------------------------------------------ démarrage

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        store = Store(this)
        imports = store.loadImports()
        hidden = store.loadHidden()
        playlists = store.loadPlaylists()
        durs = store.loadDurs()
        meta = store.loadMeta("meta")
        edits = store.loadMeta("edits")
        driveFiles = store.loadDrive()

        tabs = findViewById(R.id.tabs)
        search = findViewById(R.id.search)
        plBar = findViewById(R.id.plBar)
        detailBar = findViewById(R.id.detailBar)
        plName = findViewById(R.id.plName)
        playAllBtn = findViewById(R.id.playAllBtn)
        shuffleBtn = findViewById(R.id.shuffleBtn)
        offlineBtn = findViewById(R.id.offlineBtn)
        clearQueueBtn = findViewById(R.id.clearQueueBtn)
        addTracksBtn = findViewById(R.id.addTracksBtn)
        renameBtn = findViewById(R.id.renameBtn)
        deletePlBtn = findViewById(R.id.deletePlBtn)
        info = findViewById(R.id.info)
        list = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        emptyText = findViewById(R.id.emptyText)
        emptyBtn = findViewById(R.id.emptyBtn)
        pTitle = findViewById(R.id.pTitle)
        pArtist = findViewById(R.id.pArtist)
        pCover = findViewById(R.id.pCover)
        tCur = findViewById(R.id.tCur)
        tDur = findViewById(R.id.tDur)
        seek = findViewById(R.id.seek)
        bPlay = findViewById(R.id.bPlay)
        bShuf = findViewById(R.id.bShuf)
        bRep = findViewById(R.id.bRep)

        val white = ColorStateList.valueOf(Color.WHITE)
        listOf(
            bPlay, bShuf, bRep, findViewById<ImageButton>(R.id.bPrev),
            findViewById<ImageButton>(R.id.bNext), findViewById<ImageButton>(R.id.bQueue)
        ).forEach { it.imageTintList = white }
        rounded(pCover, false)

        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        tabs.addTab(tabs.newTab().setText("Drive"))
        tabs.addTab(tabs.newTab().setText("Téléphone"))
        tabs.addTab(tabs.newTab().setText("Playlists"))
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                val root = when (tab.position) {
                    0 -> Screen(Mode.HOME, drive = true)
                    1 -> Screen(Mode.HOME, drive = false)
                    else -> Screen(Mode.PLAYLISTS)
                }
                stack = mutableListOf(root)
                clearSearch()
                render()
                list.scrollToPosition(0)
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) = onTabSelected(tab)
        })

        search.doAfterTextChanged {
            val q = it?.toString() ?: ""
            if (q != query) {
                query = q
                render()
                list.scrollToPosition(0)
            }
        }

        findViewById<MaterialButton>(R.id.importBtn).setOnClickListener { pickFiles() }
        findViewById<MaterialButton>(R.id.newPlBtn).setOnClickListener { newPlaylistDialog { } }
        findViewById<ImageButton>(R.id.backBtn).setOnClickListener { goBack() }
        playAllBtn.setOnClickListener { playList(screenTracks(), 0) }
        shuffleBtn.setOnClickListener { shuffleAll(screenTracks()) }
        offlineBtn.setOnClickListener {
            val todo = screenTracks().filter { it.drive && !isOffline(it) }
            if (todo.isEmpty()) toast("Tout est déjà disponible hors ligne") else downloadTracks(todo)
        }
        clearQueueBtn.setOnClickListener {
            val c = controller ?: return@setOnClickListener
            val from = c.currentMediaItemIndex + 1
            if (from < c.mediaItemCount) c.removeMediaItems(from, c.mediaItemCount)
        }
        addTracksBtn.setOnClickListener {
            val s = cur
            if (s.mode == Mode.PICK) goBack() else go(Screen(Mode.PICK, s.key))
        }
        renameBtn.setOnClickListener { renameDialog() }
        deletePlBtn.setOnClickListener { deletePlaylistDialog() }
        info.setOnClickListener {
            val s = cur
            when {
                s.mode == Mode.HOME && !s.drive && hidden.isNotEmpty() -> restoreHiddenDialog()
                s.mode == Mode.HOME && s.drive && needReconnect -> connectDrive(true)
                s.mode == Mode.HOME && s.drive && store.driveConnected -> refreshDrive()
            }
        }

        findViewById<ImageButton>(R.id.bPrev).setOnClickListener { controller?.seekToPrevious() }
        findViewById<ImageButton>(R.id.bNext).setOnClickListener { controller?.seekToNext() }
        findViewById<ImageButton>(R.id.bQueue).setOnClickListener { openQueue() }
        findViewById<View>(R.id.pInfo).setOnClickListener { openQueue() }
        bPlay.setOnClickListener { togglePlay() }
        bShuf.setOnClickListener { controller?.let { it.shuffleModeEnabled = !it.shuffleModeEnabled } }
        bRep.setOnClickListener {
            controller?.let {
                it.repeatMode = when (it.repeatMode) {
                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }
            }
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val d = controller?.duration ?: 0L
                    if (d > 0) tCur.text = fmt(progress * d / 1000)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(sb: SeekBar) {
                dragging = false
                val c = controller ?: return
                if (c.duration > 0) c.seekTo(sb.progress * c.duration / 1000)
            }
        })

        onBackPressedDispatcher.addCallback(this) { goBack() }

        val perms = mutableListOf(audioPerm())
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        permLauncher.launch(perms.toTypedArray())

        rebuild()
        if (store.driveConnected) connectDrive(false)
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            val c = try { future.get() } catch (e: Exception) { null } ?: return@addListener
            controller = c
            c.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) = updatePlayer()
            })
            updatePlayer()
        }, ContextCompat.getMainExecutor(this))
        main.post(ticker)
    }

    override fun onStop() {
        main.removeCallbacks(ticker)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        controller = null
        super.onStop()
    }

    // ------------------------------------------------------------------ navigation

    private fun go(s: Screen) {
        stack.add(s)
        if (s.mode != Mode.PICK) clearSearch()
        render()
        list.scrollToPosition(0)
    }

    private fun goBack() {
        if (stack.size > 1) {
            stack.removeAt(stack.size - 1)
            clearSearch()
            render()
        } else if (query.isNotEmpty()) {
            clearSearch()
            render()
        } else {
            moveTaskToBack(true) // la musique continue
        }
    }

    private fun clearSearch() {
        query = ""
        if (search.text.isNotEmpty()) search.setText("")
    }

    private fun openQueue() {
        if (cur.mode != Mode.QUEUE) go(Screen(Mode.QUEUE))
    }

    // ------------------------------------------------------------------ bibliothèque du téléphone

    private fun scan() {
        scanning = true
        render()
        io.execute {
            val found = queryMediaStore()
            main.post {
                scanned = found
                scanning = false
                rebuild()
            }
        }
    }

    private fun queryMediaStore(): List<Track> {
        val out = mutableListOf<Track>()
        val coll = if (Build.VERSION.SDK_INT >= 29)
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val proj = mutableListOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.TRACK
        )
        if (Build.VERSION.SDK_INT >= 30) proj.add(MediaStore.Audio.Media.GENRE)
        try {
            contentResolver.query(coll, proj.toTypedArray(), "${MediaStore.Audio.Media.IS_MUSIC} != 0", null, null)?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val iTitle = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val iArtist = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val iAlbum = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val iDur = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val iName = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val iAdded = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                val iTrack = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
                val iGenre = if (Build.VERSION.SDK_INT >= 30) c.getColumnIndex(MediaStore.Audio.Media.GENRE) else -1
                while (c.moveToNext()) {
                    val id = c.getLong(iId)
                    val (fa, ft) = parseName(c.getString(iName) ?: "")
                    val title = c.getString(iTitle)?.takeIf { it.isNotBlank() } ?: ft
                    val artist = c.getString(iArtist)?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: fa
                    val album = c.getString(iAlbum)?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: ""
                    val genre = if (iGenre >= 0) c.getString(iGenre) ?: "" else ""
                    out.add(
                        Track(
                            "ms:$id", ContentUris.withAppendedId(coll, id), title, artist, c.getLong(iDur), false,
                            album = album, genre = genre, added = c.getLong(iAdded) * 1000, trackNo = c.getInt(iTrack) % 1000
                        )
                    )
                }
            }
        } catch (e: Exception) {
            // pas d'autorisation : on garde seulement les fichiers importés
        }
        return out
    }

    private fun pickFiles() {
        try {
            pickLauncher.launch(arrayOf("audio/*"))
        } catch (e: Exception) {
            toast("Impossible d'ouvrir le sélecteur de fichiers")
        }
    }

    private fun importUris(uris: List<Uri>) {
        toast("Import en cours…")
        io.execute {
            val added = uris.mapNotNull { u ->
                try {
                    contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (e: Exception) { }
                readMeta(u)
            }
            main.post {
                val known = imports.map { it.id }.toSet()
                imports.addAll(added.filter { it.id !in known })
                hidden.removeAll(added.map { it.id }.toSet())
                store.saveImports(imports)
                store.saveHidden(hidden)
                rebuild()
                toast(if (added.size == 1) "1 morceau importé" else "${added.size} morceaux importés")
            }
        }
    }

    private fun readMeta(u: Uri): Track? {
        var name = "Sans titre"
        try {
            contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) name = it.getString(0) ?: name
            }
        } catch (e: Exception) { }
        val (fa, ft) = parseName(name)
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(this, u)
            val t = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            val a = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            val al = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM) ?: ""
            val g = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE) ?: ""
            val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            Track(
                u.toString(), u, t?.takeIf { it.isNotBlank() } ?: ft, a?.takeIf { it.isNotBlank() } ?: fa, d, true,
                album = al.trim(), genre = g.trim(), added = System.currentTimeMillis()
            )
        } catch (e: Exception) {
            Track(u.toString(), u, ft, fa, 0L, true, added = System.currentTimeMillis())
        } finally {
            try { r.release() } catch (e: Exception) { }
        }
    }

    private fun parseName(n: String): Pair<String, String> {
        val base = n.substringBeforeLast('.').replace('_', ' ').trim().ifEmpty { "Sans titre" }
        val parts = base.split(" - ", limit = 2)
        return if (parts.size == 2) Pair(parts[0].trim(), parts[1].trim()) else Pair("", base)
    }

    private fun applyEdit(t: Track): Track {
        val e = edits[t.id] ?: return t
        return t.copy(
            title = e.getOrNull(0)?.ifBlank { null } ?: t.title,
            artist = e.getOrNull(1) ?: t.artist,
            album = e.getOrNull(2) ?: t.album
        )
    }

    private fun rebuild() {
        buildDriveTracks()
        tracks = (scanned + imports)
            .map { applyEdit(it) }
            .filter { it.id !in hidden }
            .distinctBy { it.id }
            .sortedBy { it.title.lowercase() }
        trackMap = (tracks + driveTracks).associateBy { it.id }
        render()
    }

    // ------------------------------------------------------------------ Google Drive

    private fun buildDriveTracks() {
        driveTracks = driveFiles.map { f ->
            val (a, t) = parseName(f.name)
            val id = "gd:${f.id}"
            val m = meta[id]
            fun field(i: Int) = m?.getOrNull(i)?.takeIf { it.isNotBlank() }
            applyEdit(
                Track(
                    id, Uri.parse(Drive.mediaUrl(f.id)),
                    field(0) ?: t, field(1) ?: a, durs[id] ?: 0L, imported = false, drive = true,
                    album = field(2) ?: f.folder, genre = field(3) ?: "",
                    added = f.created, trackNo = field(4)?.toIntOrNull() ?: 0
                )
            )
        }.sortedBy { it.title.lowercase() }
    }

    private fun connectDrive(interactive: Boolean) {
        Identity.getAuthorizationClient(this).authorize(Drive.request())
            .addOnSuccessListener { res ->
                if (res.hasResolution()) {
                    val pi = res.pendingIntent
                    if (interactive && pi != null) {
                        authLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                    } else {
                        needReconnect = true
                        render()
                    }
                } else {
                    Drive.setToken(res.accessToken)
                    store.driveConnected = true
                    needReconnect = false
                    refreshDrive()
                }
            }
            .addOnFailureListener { e ->
                if (interactive) toast("Connexion Google impossible : ${e.message}")
                needReconnect = store.driveConnected
                render()
            }
    }

    private fun refreshDrive() {
        if (driveLoading) return
        driveLoading = true
        driveError = null
        render()
        io.execute {
            try {
                val files = try {
                    Drive.listAudio(Drive.tokenBlocking(this) ?: throw Drive.AuthException())
                } catch (e: Drive.AuthException) {
                    Drive.listAudio(Drive.tokenBlocking(this) ?: throw Drive.AuthException())
                }
                main.post {
                    driveFiles = files
                    store.saveDrive(files)
                    driveLoading = false
                    needReconnect = false
                    rebuild()
                    readDriveTags()
                }
            } catch (e: Drive.AuthException) {
                main.post { driveLoading = false; needReconnect = true; render() }
            } catch (e: Exception) {
                main.post {
                    driveLoading = false
                    driveError = "Impossible de charger ton Drive. Vérifie ta connexion internet."
                    render()
                }
            }
        }
    }

    /** Lit titre, artiste, album, genre, numéro et pochette des MP3 du Drive (une seule fois par fichier). */
    private fun readDriveTags() {
        val todo = driveFiles.filter { meta["gd:${it.id}"] == null }
        if (todo.isEmpty() || tagging > 0) return
        tagging = todo.size
        render()
        tagIo.execute {
            var n = 0
            for (f in todo) {
                val id = "gd:${f.id}"
                val tok = Drive.tokenBlocking(this) ?: break
                val local = Drive.offlineFile(this, id)
                val r = MediaMetadataRetriever()
                var fields = listOf("", "", "", "", "")
                var d = 0L
                try {
                    if (local.exists()) r.setDataSource(local.path)
                    else r.setDataSource(Drive.mediaUrl(f.id), mapOf("Authorization" to "Bearer $tok"))
                    fun get(k: Int) = r.extractMetadata(k)?.trim() ?: ""
                    fields = listOf(
                        get(MediaMetadataRetriever.METADATA_KEY_TITLE),
                        get(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                        get(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                        get(MediaMetadataRetriever.METADATA_KEY_GENRE),
                        get(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER).substringBefore('/')
                    )
                    d = get(MediaMetadataRetriever.METADATA_KEY_DURATION).toLongOrNull() ?: 0L
                    Covers.saveBytes(this, id, r.embeddedPicture)
                } catch (e: Exception) {
                } finally {
                    try { r.release() } catch (e: Exception) { }
                }
                n++
                val save = n % 10 == 0 || n == todo.size
                val result = fields
                val dur = d
                main.post {
                    meta[id] = result
                    if (dur > 0 && (durs[id] ?: 0L) == 0L) durs[id] = dur
                    tagging--
                    if (save) {
                        store.saveMeta("meta", meta)
                        store.saveDurs(durs)
                        Covers.forgetMissing()
                        rebuild()
                    }
                }
            }
            main.post {
                tagging = 0
                store.saveMeta("meta", meta)
                store.saveDurs(durs)
                Covers.forgetMissing()
                rebuild()
            }
        }
    }

    private fun isOffline(t: Track) = t.drive && Drive.offlineFile(this, t.id).exists()

    private fun downloadTracks(list: List<Track>) {
        downloading += list.size
        toast(if (list.size == 1) "Téléchargement…" else "Téléchargement de ${list.size} morceaux…")
        render()
        io.execute {
            var ok = 0
            var authFail = false
            for (t in list) {
                try {
                    val tok = Drive.tokenBlocking(this) ?: throw Drive.AuthException()
                    Drive.download(this, t.id, tok)
                    ok++
                } catch (e: Drive.AuthException) {
                    authFail = true
                } catch (e: Exception) { }
                main.post { downloading--; render() }
            }
            val done = ok
            main.post {
                if (authFail) {
                    needReconnect = true
                    toast("Reconnecte-toi à Google Drive pour télécharger")
                } else {
                    toast(if (done == list.size) "Disponible hors ligne ✓" else "$done / ${list.size} morceaux téléchargés")
                }
                Covers.forgetMissing()
                render()
            }
        }
    }

    private fun removeOffline(t: Track) {
        Drive.offlineFile(this, t.id).delete()
        toast("Retiré du téléphone (toujours sur Drive)")
        render()
    }

    // ------------------------------------------------------------------ regroupements et recherche

    private fun source(drive: Boolean) = if (drive) driveTracks else tracks

    private fun norm(s: String) =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")

    private fun matches(t: Track, q: String) =
        norm("${t.title} ${t.artist} ${t.album} ${t.genre}").contains(q)

    private fun artistsLabel(l: List<Track>): String {
        val a = l.map { it.artist }.filter { it.isNotBlank() }.distinct()
        return when (a.size) {
            0 -> plural(l.size, "titre", "titres")
            1 -> a[0]
            else -> "Artistes variés"
        }
    }

    private fun albums(src: List<Track>) = src.filter { it.album.isNotBlank() }
        .groupBy { it.album }
        .map { (n, l) -> Group(n, artistsLabel(l), l.sortedWith(compareBy({ it.trackNo }, { it.title.lowercase() }))) }
        .sortedBy { it.name.lowercase() }

    private fun artists(src: List<Track>) = src.filter { it.artist.isNotBlank() }
        .groupBy { it.artist }
        .map { (n, l) -> Group(n, plural(l.size, "titre", "titres"), l.sortedWith(compareBy({ it.album.lowercase() }, { it.trackNo }, { it.title.lowercase() }))) }
        .sortedBy { it.name.lowercase() }

    private fun genres(src: List<Track>) = src.filter { it.genre.isNotBlank() }
        .groupBy { it.genre }
        .map { (n, l) -> Group(n, plural(l.size, "titre", "titres"), l) }
        .sortedByDescending { it.tracks.size }

    private fun groupTracks(s: Screen): List<Track> {
        val src = source(s.drive)
        return when (s.kind) {
            "album" -> albums(src).find { it.name == s.key }?.tracks ?: emptyList()
            "artist" -> artists(src).find { it.name == s.key }?.tracks ?: emptyList()
            "genre" -> src.filter { it.genre == s.key }
            "recent" -> src.sortedByDescending { it.added }
            else -> src
        }
    }

    /** Les morceaux de l'écran affiché (pour « Tout lire », « Aléatoire », « Hors ligne »). */
    private fun screenTracks(): List<Track> {
        val s = cur
        return when (s.mode) {
            Mode.GROUP -> groupTracks(s)
            Mode.DETAIL -> playlists.find { it.id == s.key }?.let { resolve(it) } ?: emptyList()
            else -> emptyList()
        }
    }

    private fun openGroup(kind: String, name: String, drive: Boolean) =
        go(Screen(Mode.GROUP, name, kind, drive))

    private fun currentPl() = playlists.find { it.id == cur.key }
    private fun resolve(pl: Playlist) = pl.tracks.mapNotNull { trackMap[it] }

    // ------------------------------------------------------------------ affichage

    private fun render() {
        if (!::tabs.isInitialized) return
        var s = cur
        if ((s.mode == Mode.DETAIL || s.mode == Mode.PICK) && currentPl() == null) {
            stack = mutableListOf(Screen(Mode.PLAYLISTS))
            s = cur
        }
        val pl = currentPl()

        search.isVisible = s.mode == Mode.HOME || s.mode == Mode.PICK
        plBar.isVisible = s.mode == Mode.PLAYLISTS
        detailBar.isVisible = s.mode !in setOf(Mode.HOME, Mode.PLAYLISTS)

        val rows = mutableListOf<Row>()
        var emptyMsg = ""
        var emptyAction: Pair<String, () -> Unit>? = null
        info.isVisible = true

        when (s.mode) {
            Mode.HOME -> {
                val r = renderHome(s.drive, rows)
                emptyMsg = r.first
                emptyAction = r.second
            }
            Mode.GROUP -> {
                val l = groupTracks(s)
                plName.text = when (s.kind) {
                    "all" -> "Tous les morceaux"
                    "recent" -> "Ajoutés récemment"
                    else -> s.key
                }
                info.text = groupInfo(s, l)
                l.forEachIndexed { i, t -> rows.add(Row.T(t, i, Mode.GROUP, l)) }
                if (l.isEmpty()) emptyMsg = "Rien ici pour l'instant."
            }
            Mode.GROUPS -> {
                val src = source(s.drive)
                val groups = if (s.kind == "album") albums(src) else artists(src)
                plName.text = if (s.kind == "album") "Albums" else "Artistes"
                info.text = plural(groups.size, if (s.kind == "album") "album" else "artiste", if (s.kind == "album") "albums" else "artistes")
                groups.forEach { g ->
                    rows.add(Row.G(g, s.kind == "artist") { openGroup(s.kind, g.name, s.drive) })
                }
            }
            Mode.PLAYLISTS -> {
                playlists.forEach { rows.add(Row.P(it)) }
                info.text = plural(playlists.size, "playlist", "playlists")
                if (playlists.isEmpty()) {
                    emptyMsg = "Pas encore de playlist."
                    emptyAction = "Créer une playlist" to { newPlaylistDialog { } }
                }
            }
            Mode.DETAIL -> {
                val items = resolve(pl!!)
                plName.text = pl.name
                items.forEachIndexed { i, t -> rows.add(Row.T(t, i, Mode.DETAIL, items)) }
                info.text = "${plural(items.size, "morceau", "morceaux")} · ${fmtLong(items.sumOf { it.dur })}"
                if (items.isEmpty()) {
                    emptyMsg = "Playlist vide."
                    emptyAction = "Ajouter des morceaux" to { go(Screen(Mode.PICK, pl.id)) }
                }
            }
            Mode.PICK -> {
                plName.text = pl!!.name
                val q = norm(query.trim())
                val all = (driveTracks + tracks).sortedBy { it.title.lowercase() }
                val l = if (q.isEmpty()) all else all.filter { matches(it, q) }
                l.forEachIndexed { i, t -> rows.add(Row.T(t, i, Mode.PICK, l)) }
                info.text = "Touche un morceau pour l'ajouter à « ${pl.name} »"
                if (l.isEmpty()) emptyMsg = if (all.isEmpty()) "Aucun morceau disponible." else "Aucun résultat."
            }
            Mode.QUEUE -> {
                plName.text = "File d'attente"
                val c = controller
                val items = mutableListOf<Track>()
                if (c != null) {
                    for (i in 0 until c.mediaItemCount) {
                        val mi = c.getMediaItemAt(i)
                        val t = trackMap[mi.mediaId] ?: Track(
                            mi.mediaId, Uri.EMPTY, mi.mediaMetadata.title?.toString() ?: "Morceau",
                            mi.mediaMetadata.artist?.toString() ?: "", 0L, false
                        )
                        items.add(t)
                    }
                }
                items.forEachIndexed { i, t -> rows.add(Row.T(t, i, Mode.QUEUE, items)) }
                val left = if (c != null) (c.mediaItemCount - c.currentMediaItemIndex - 1).coerceAtLeast(0) else 0
                info.text = if (items.isEmpty()) "" else "${plural(left, "morceau", "morceaux")} à suivre"
                if (items.isEmpty()) emptyMsg = "La file d'attente est vide.\nLance un morceau, ou utilise « Lire ensuite » dans le menu ⋮ d'un morceau."
            }
        }

        // boutons de la barre du haut selon l'écran
        val driveInScreen = screenTracks().any { it.drive }
        playAllBtn.isVisible = s.mode == Mode.GROUP || s.mode == Mode.DETAIL
        shuffleBtn.isVisible = s.mode == Mode.GROUP || s.mode == Mode.DETAIL
        offlineBtn.isVisible = (s.mode == Mode.GROUP || s.mode == Mode.DETAIL) && driveInScreen
        clearQueueBtn.isVisible = s.mode == Mode.QUEUE
        addTracksBtn.isVisible = s.mode == Mode.DETAIL || s.mode == Mode.PICK
        addTracksBtn.text = if (s.mode == Mode.PICK) "Terminé" else "Ajouter des morceaux"
        renameBtn.isVisible = s.mode == Mode.DETAIL
        deletePlBtn.isVisible = s.mode == Mode.DETAIL
        info.isVisible = info.text.isNotEmpty()

        adapter.rows = rows
        adapter.notifyDataSetChanged()
        empty.isVisible = rows.isEmpty()
        emptyText.text = emptyMsg
        emptyBtn.isVisible = emptyAction != null
        emptyAction?.let { (label, action) ->
            emptyBtn.text = label
            emptyBtn.setOnClickListener { action() }
        }
    }

    private fun groupInfo(s: Screen, l: List<Track>): String {
        val base = "${plural(l.size, "titre", "titres")} · ${fmtLong(l.sumOf { it.dur })}"
        return if (s.kind == "album") "${artistsLabel(l)} · $base" else base
    }

    /** Page d'accueil façon Spotify. Renvoie le message à afficher si elle est vide. */
    private fun renderHome(drive: Boolean, rows: MutableList<Row>): Pair<String, Pair<String, () -> Unit>?> {
        val src = source(drive)

        // ligne d'état
        info.text = if (drive) when {
            !store.driveConnected -> ""
            needReconnect -> "⚠ Google demande de te reconnecter : touche ici"
            driveLoading -> "Chargement de ton Drive…"
            downloading > 0 -> "Téléchargement… encore $downloading"
            tagging > 0 -> "Lecture des titres et pochettes… encore $tagging"
            else -> "${plural(src.size, "morceau", "morceaux")} · ${src.count { isOffline(it) }} hors ligne · touche pour actualiser"
        } else {
            var t = "${plural(src.size, "morceau", "morceaux")} sur le téléphone"
            if (hidden.isNotEmpty()) t += " · ${hidden.size} masqué(s), touche pour réafficher"
            t
        }

        // états vides
        if (drive && !store.driveConnected) {
            return "Écoute la musique rangée dans ton Google Drive, sans qu'elle prenne de place sur ton téléphone." to
                ("Se connecter à Google Drive" to { connectDrive(true) })
        }
        if (src.isEmpty()) {
            return if (drive) {
                when {
                    driveLoading -> "Chargement de ton Drive…" to null
                    needReconnect -> "Google demande de te reconnecter." to ("Se reconnecter" to { connectDrive(true) })
                    driveError != null -> driveError!! to ("Réessayer" to { refreshDrive() })
                    else -> "Aucune musique trouvée dans ton Drive.\nAjoute des MP3 dans Google Drive, puis actualise." to
                        ("Actualiser" to { refreshDrive() })
                }
            } else {
                when {
                    scanning -> "Recherche de ta musique…" to null
                    permDenied -> "Autorise l'accès à ta musique dans Paramètres > Applis > Ma musique > Autorisations.\n\nTu peux aussi importer des fichiers." to
                        ("Importer des fichiers" to { pickFiles() })
                    else -> "Aucune musique trouvée sur ce téléphone." to ("Importer des fichiers" to { pickFiles() })
                }
            }
        }

        val q = norm(query.trim())
        val albumList = albums(src)
        val artistList = artists(src)

        if (q.isNotEmpty()) {
            // ---------- résultats de recherche
            val ar = artistList.filter { norm(it.name).contains(q) }
            val al = albumList.filter { norm(it.name).contains(q) || norm(it.sub).contains(q) }
            val ge = genres(src).filter { norm(it.name).contains(q) }
            val tr = src.filter { matches(it, q) }
                .sortedWith(compareBy({ !norm(it.title).startsWith(q) }, { it.title.lowercase() }))
            if (ar.isNotEmpty()) {
                rows.add(Row.H("Artistes", null, null))
                rows.add(Row.S(ar.take(20).map { g -> Card(g.name, g.sub, g.tracks.first(), true) { openGroup("artist", g.name, drive) } }))
            }
            if (al.isNotEmpty()) {
                rows.add(Row.H("Albums", null, null))
                rows.add(Row.S(al.take(20).map { g -> Card(g.name, g.sub, g.tracks.first(), false) { openGroup("album", g.name, drive) } }))
            }
            if (ge.isNotEmpty()) {
                rows.add(Row.H("Genres", null, null))
                rows.add(Row.C(ge.map { g -> g.name to { openGroup("genre", g.name, drive) } }))
            }
            if (tr.isNotEmpty()) {
                rows.add(Row.H("Morceaux (${tr.size})", null, null))
                val shown = tr.take(100)
                shown.forEachIndexed { i, t -> rows.add(Row.T(t, i, Mode.HOME, shown)) }
            }
            return (if (rows.isEmpty()) "Aucun résultat pour « ${query.trim()} »." else "") to null
        }

        // ---------- accueil
        rows.add(Row.C(listOf(
            "Tout lire" to { playList(src, 0) },
            "Lecture aléatoire" to { shuffleAll(src) },
            "Tous les morceaux (${src.size})" to { openGroup("all", "", drive) }
        )))

        val recent = src.sortedByDescending { it.added }.take(12)
        if (recent.isNotEmpty() && recent.first().added > 0) {
            rows.add(Row.H("Ajoutés récemment", "Tout voir") { openGroup("recent", "", drive) })
            rows.add(Row.S(recent.mapIndexed { i, t -> Card(t.title, t.artist.ifBlank { "Artiste inconnu" }, t, false) { playList(recent, i) } }))
        }
        if (albumList.isNotEmpty()) {
            rows.add(Row.H("Albums", if (albumList.size > 12) "Tout voir (${albumList.size})" else null) { go(Screen(Mode.GROUPS, kind = "album", drive = drive)) })
            rows.add(Row.S(albumList.take(12).map { g -> Card(g.name, g.sub, g.tracks.first(), false) { openGroup("album", g.name, drive) } }))
        }
        if (artistList.isNotEmpty()) {
            rows.add(Row.H("Artistes", if (artistList.size > 12) "Tout voir (${artistList.size})" else null) { go(Screen(Mode.GROUPS, kind = "artist", drive = drive)) })
            rows.add(Row.S(artistList.take(12).map { g -> Card(g.name, g.sub, g.tracks.first(), true) { openGroup("artist", g.name, drive) } }))
        }
        val genreList = genres(src)
        if (genreList.isNotEmpty()) {
            rows.add(Row.H("Genres", null, null))
            rows.add(Row.C(genreList.map { g -> g.name to { openGroup("genre", g.name, drive) } }))
        }
        if (playlists.isNotEmpty()) {
            rows.add(Row.H("Tes playlists", null, null))
            rows.add(Row.S(playlists.map { pl ->
                val items = resolve(pl)
                Card(pl.name, plural(items.size, "titre", "titres"), items.firstOrNull(), false) { go(Screen(Mode.DETAIL, pl.id)) }
            }))
        }
        if (albumList.isEmpty() && artistList.isEmpty()) {
            // aucun album ni artiste connu : on montre quelques morceaux
            rows.add(Row.H("Morceaux", "Tout voir") { openGroup("all", "", drive) })
            val few = src.take(20)
            few.forEachIndexed { i, t -> rows.add(Row.T(t, i, Mode.HOME, few)) }
        }
        return "" to null
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var rows = listOf<Row>()

        override fun getItemCount() = rows.size

        override fun getItemViewType(position: Int) = when (rows[position]) {
            is Row.T -> 0
            is Row.P -> 1
            is Row.H -> 2
            is Row.S -> 3
            is Row.C -> 4
            is Row.G -> 5
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val layout = when (viewType) {
                0 -> R.layout.item_track
                1 -> R.layout.item_group
                2 -> R.layout.item_header
                3 -> R.layout.item_shelf
                4 -> R.layout.item_chips
                else -> R.layout.item_group
            }
            val v = LayoutInflater.from(parent.context).inflate(layout, parent, false)
            return object : RecyclerView.ViewHolder(v) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val v = holder.itemView
            when (val r = rows[position]) {
                is Row.T -> bindTrack(v, r)
                is Row.P -> bindPlaylist(v, r.pl)
                is Row.H -> bindHeader(v, r)
                is Row.S -> bindShelf(v, r)
                is Row.C -> bindChips(v, r)
                is Row.G -> bindGroup(v, r)
            }
        }
    }

    private fun rounded(iv: ShapeableImageView, round: Boolean) {
        iv.shapeAppearanceModel = if (round) {
            ShapeAppearanceModel.builder().setAllCornerSizes(RelativeCornerSize(0.5f)).build()
        } else {
            ShapeAppearanceModel.builder().setAllCornerSizes(dp(6).toFloat()).build()
        }
    }

    private fun bindHeader(v: View, r: Row.H) {
        v.findViewById<TextView>(R.id.htitle).text = r.title
        val a = v.findViewById<TextView>(R.id.haction)
        a.isVisible = r.action != null
        a.text = r.action ?: ""
        a.setOnClickListener { r.onAction?.invoke() }
    }

    private fun bindShelf(v: View, r: Row.S) {
        val shelf = v.findViewById<LinearLayout>(R.id.shelf)
        shelf.removeAllViews()
        val inf = LayoutInflater.from(this)
        r.cards.forEach { c ->
            val card = inf.inflate(R.layout.item_card, shelf, false)
            val iv = card.findViewById<ShapeableImageView>(R.id.cover)
            rounded(iv, c.round)
            Covers.load(this, c.cover, iv)
            card.findViewById<TextView>(R.id.title).text = c.title
            card.findViewById<TextView>(R.id.sub).text = c.sub
            card.setOnClickListener { c.onClick() }
            shelf.addView(card)
        }
    }

    private fun bindChips(v: View, r: Row.C) {
        val box = v.findViewById<LinearLayout>(R.id.chips)
        box.removeAllViews()
        r.chips.forEach { (label, action) ->
            val chip = Chip(this)
            chip.text = label
            chip.setOnClickListener { action() }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginEnd = dp(8)
            box.addView(chip, lp)
        }
    }

    private fun bindGroup(v: View, r: Row.G) {
        val iv = v.findViewById<ShapeableImageView>(R.id.cover)
        rounded(iv, r.round)
        Covers.load(this, r.group.tracks.firstOrNull(), iv)
        v.findViewById<TextView>(R.id.title).text = r.group.name
        v.findViewById<TextView>(R.id.sub).text = r.group.sub
        v.setOnClickListener { r.onClick() }
    }

    private fun bindPlaylist(v: View, pl: Playlist) {
        val items = resolve(pl)
        val iv = v.findViewById<ShapeableImageView>(R.id.cover)
        rounded(iv, false)
        Covers.load(this, items.firstOrNull(), iv)
        v.findViewById<TextView>(R.id.title).text = pl.name
        v.findViewById<TextView>(R.id.sub).text =
            "${plural(items.size, "morceau", "morceaux")} · ${fmtLong(items.sumOf { it.dur })}"
        v.setOnClickListener { go(Screen(Mode.DETAIL, pl.id)) }
    }

    private fun bindTrack(v: View, r: Row.T) {
        val t = r.track
        val c = controller
        val isCur = if (r.ctx == Mode.QUEUE) c?.currentMediaItemIndex == r.pos
                    else r.ctx != Mode.PICK && c?.currentMediaItem?.mediaId == t.id
        val iv = v.findViewById<ShapeableImageView>(R.id.cover)
        rounded(iv, false)
        Covers.load(this, t, iv)
        val title = v.findViewById<TextView>(R.id.title)
        title.text = (if (isCur && c?.isPlaying == true) "♪ " else "") + t.title
        if (isCur) title.setTextColor(ContextCompat.getColor(this, R.color.accent))
        else title.setTextColor(v.findViewById<TextView>(R.id.dur).currentTextColor)
        val extra = when {
            !t.drive -> ""
            isOffline(t) -> " · hors ligne"
            else -> ""
        }
        val sub = listOf(t.artist.ifBlank { "Artiste inconnu" }, if (r.ctx == Mode.GROUP && cur.kind == "album") "" else t.album)
            .filter { it.isNotBlank() }.joinToString(" · ")
        v.findViewById<TextView>(R.id.artist).text = sub + extra
        v.findViewById<TextView>(R.id.dur).text = fmt(t.dur)
        v.background = null

        val actions = v.findViewById<LinearLayout>(R.id.actions)
        actions.removeAllViews()

        if (r.ctx == Mode.PICK) {
            val pl = currentPl()
            val has = pl?.tracks?.contains(t.id) == true
            val toggle = {
                if (pl != null) {
                    if (has) pl.tracks.remove(t.id) else pl.tracks.add(t.id)
                    savePl(); render()
                }
            }
            v.setOnClickListener { toggle() }
            v.setOnLongClickListener(null)
            val b = iconBtn(if (has) R.drawable.ic_check else R.drawable.ic_add, if (has) "Retirer" else "Ajouter") { toggle() }
            if (has) b.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent))
            actions.addView(b)
            return
        }

        if (r.ctx == Mode.QUEUE) {
            v.setOnClickListener { controller?.let { it.seekTo(r.pos, 0L); it.play() } }
        } else {
            v.setOnClickListener { playFrom(r.list, r.pos) }
        }
        v.setOnLongClickListener { trackMenu(t, r); true }
        actions.addView(iconBtn(R.drawable.ic_more, "Plus d'options") { trackMenu(t, r) })
    }

    private fun iconBtn(res: Int, desc: String, onClick: () -> Unit): ImageButton {
        val b = ImageButton(this)
        val size = dp(44)
        b.layoutParams = LinearLayout.LayoutParams(size, size)
        val tv = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
        b.setBackgroundResource(tv.resourceId)
        b.setImageResource(res)
        b.contentDescription = desc
        b.alpha = 0.8f
        b.setOnClickListener { onClick() }
        return b
    }

    // ------------------------------------------------------------------ menu d'un morceau

    private fun trackMenu(t: Track, r: Row.T) {
        val opts = mutableListOf<Pair<String, () -> Unit>>()
        if (r.ctx != Mode.QUEUE) {
            opts.add("Lire ensuite" to { playNext(t) })
            opts.add("Ajouter à la file d'attente" to { addToQueue(t) })
        }
        opts.add("Ajouter à une playlist" to { addToDialog(t) })
        val s = cur
        if (t.album.isNotBlank() && !(s.mode == Mode.GROUP && s.kind == "album" && s.key == t.album)) {
            opts.add("Voir l'album « ${t.album} »" to { openGroup("album", t.album, t.drive) })
        }
        if (t.artist.isNotBlank() && !(s.mode == Mode.GROUP && s.kind == "artist" && s.key == t.artist)) {
            opts.add("Voir l'artiste « ${t.artist} »" to { openGroup("artist", t.artist, t.drive) })
        }
        if (t.drive) {
            if (isOffline(t)) opts.add("Retirer du téléphone (rester sur Drive)" to { removeOffline(t) })
            else opts.add("Télécharger pour écouter hors ligne" to { downloadTracks(listOf(t)) })
        }
        if (r.ctx != Mode.QUEUE && trackMap.containsKey(t.id)) {
            opts.add("Modifier titre, artiste, album" to { editDialog(t) })
        }
        when (r.ctx) {
            Mode.DETAIL -> {
                opts.add("Monter" to { move(t, -1) })
                opts.add("Descendre" to { move(t, 1) })
                opts.add("Retirer de la playlist" to { currentPl()?.tracks?.remove(t.id); savePl(); render() })
            }
            Mode.QUEUE -> {
                val c = controller
                if (c != null) {
                    if (r.pos > 0) opts.add("Monter" to { c.moveMediaItem(r.pos, r.pos - 1) })
                    if (r.pos < c.mediaItemCount - 1) opts.add("Descendre" to { c.moveMediaItem(r.pos, r.pos + 1) })
                    opts.add("Retirer de la file d'attente" to { c.removeMediaItem(r.pos) })
                }
            }
            Mode.HOME, Mode.GROUP -> if (!t.drive) opts.add("Retirer de la bibliothèque" to { hideDialog(t) })
            else -> {}
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(t.title)
            .setItems(opts.map { it.first }.toTypedArray()) { _, w -> opts[w].second() }
            .show()
    }

    private fun move(t: Track, d: Int) {
        val pl = currentPl() ?: return
        val i = pl.tracks.indexOf(t.id)
        val j = i + d
        if (i < 0 || j < 0 || j >= pl.tracks.size) return
        val tmp = pl.tracks[i]; pl.tracks[i] = pl.tracks[j]; pl.tracks[j] = tmp
        savePl(); render()
    }

    // ------------------------------------------------------------------ dialogues

    private fun addToDialog(t: Track) {
        val labels = playlists.map { (if (t.id in it.tracks) "✓ " else "") + it.name } + "+ Nouvelle playlist…"
        MaterialAlertDialogBuilder(this)
            .setTitle("Ajouter « ${t.title} » à…")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == playlists.size) {
                    newPlaylistDialog { pl -> pl.tracks.add(t.id); savePl(); toast("Ajouté à « ${pl.name} »") }
                } else {
                    val pl = playlists[which]
                    if (t.id in pl.tracks) { pl.tracks.remove(t.id); toast("Retiré de « ${pl.name} »") }
                    else { pl.tracks.add(t.id); toast("Ajouté à « ${pl.name} »") }
                    savePl(); render()
                }
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun textDialog(title: String, initial: String, ok: String, onOk: (String) -> Unit) {
        val input = EditText(this)
        input.setText(initial)
        input.setSelection(initial.length)
        input.isSingleLine = true
        input.hint = "Nom de la playlist"
        val box = FrameLayout(this)
        box.setPadding(dp(24), dp(8), dp(24), 0)
        box.addView(input)
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(ok) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) onOk(name)
            }
            .setNegativeButton("Annuler", null)
            .show()
        input.requestFocus()
    }

    private fun editDialog(t: Track) {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(24), dp(8), dp(24), 0)
        fun field(label: String, value: String): EditText {
            box.addView(TextView(this).apply { text = label; setPadding(0, dp(10), 0, 0) })
            val e = EditText(this)
            e.setText(value)
            e.isSingleLine = true
            box.addView(e)
            return e
        }
        val title = field("Titre", t.title)
        val artist = field("Artiste", t.artist)
        val album = field("Album (les morceaux avec le même nom d'album sont regroupés)", t.album)
        val b = MaterialAlertDialogBuilder(this)
            .setTitle("Modifier le morceau")
            .setView(box)
            .setPositiveButton("Enregistrer") { _, _ ->
                val nt = title.text.toString().trim()
                if (nt.isEmpty()) return@setPositiveButton
                edits[t.id] = listOf(nt, artist.text.toString().trim(), album.text.toString().trim())
                store.saveMeta("edits", edits)
                rebuild()
            }
            .setNegativeButton("Annuler", null)
        if (edits.containsKey(t.id)) {
            b.setNeutralButton("D'origine") { _, _ ->
                edits.remove(t.id)
                store.saveMeta("edits", edits)
                rebuild()
            }
        }
        b.show()
    }

    private fun newPlaylistDialog(onCreated: (Playlist) -> Unit) {
        textDialog("Nouvelle playlist", "", "Créer") { name ->
            val pl = Playlist(System.currentTimeMillis().toString(36), name, mutableListOf())
            playlists.add(pl)
            onCreated(pl)
            savePl()
            if (cur.mode == Mode.PLAYLISTS) {
                go(Screen(Mode.DETAIL, pl.id))
                go(Screen(Mode.PICK, pl.id))
            } else {
                render()
            }
        }
    }

    private fun renameDialog() {
        val pl = currentPl() ?: return
        textDialog("Renommer la playlist", pl.name, "Renommer") { name ->
            pl.name = name; savePl(); render()
        }
    }

    private fun deletePlaylistDialog() {
        val pl = currentPl() ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle("Supprimer « ${pl.name} » ?")
            .setMessage("Les morceaux ne sont pas supprimés, seule la playlist disparaît.")
            .setPositiveButton("Supprimer") { _, _ ->
                playlists.remove(pl); savePl()
                goBack()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun hideDialog(t: Track) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Retirer « ${t.title} » ?")
            .setMessage("Il disparaît de la bibliothèque et des playlists. Le fichier reste sur ton téléphone.")
            .setPositiveButton("Retirer") { _, _ ->
                if (t.imported) {
                    imports.removeAll { it.id == t.id }
                    store.saveImports(imports)
                } else {
                    hidden.add(t.id)
                    store.saveHidden(hidden)
                }
                playlists.forEach { it.tracks.remove(t.id) }
                savePl()
                rebuild()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun restoreHiddenDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Réafficher les morceaux masqués ?")
            .setMessage(plural(hidden.size, "morceau masqué", "morceaux masqués") + " reviendront dans la bibliothèque.")
            .setPositiveButton("Réafficher") { _, _ ->
                hidden.clear(); store.saveHidden(hidden); rebuild()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun savePl() = store.savePlaylists(playlists)

    // ------------------------------------------------------------------ lecture

    private fun toItem(t: Track): MediaItem {
        val local = if (t.drive) Drive.offlineFile(this, t.id).takeIf { it.exists() } else null
        val uri = if (local != null) Uri.fromFile(local) else t.uri
        return MediaItem.Builder()
            .setMediaId(t.id)
            .setUri(uri)
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(t.title)
                    .setArtist(t.artist.ifBlank { null })
                    .setAlbumTitle(t.album.ifBlank { "Ma musique" })
                    .setArtworkUri(Covers.artworkUri(this, t.id))
                    .build()
            )
            .build()
    }

    private fun needsReconnectFor(t: Track?): Boolean {
        if (t != null && t.drive && !isOffline(t) && needReconnect) {
            toast("Reconnecte-toi à Google Drive")
            connectDrive(true)
            return true
        }
        return false
    }

    private fun playFrom(items: List<Track>, pos: Int) {
        val c = controller ?: return toast("Le lecteur démarre, réessaie dans une seconde")
        if (pos !in items.indices) return
        val same = c.mediaItemCount == items.size &&
            items.indices.all { c.getMediaItemAt(it).mediaId == items[it].id }
        if (same && c.currentMediaItemIndex == pos) {
            togglePlay()
            return
        }
        if (same) {
            c.seekTo(pos, 0L)
            c.play()
        } else {
            playList(items, pos)
        }
    }

    private fun playList(items: List<Track>, start: Int) {
        val c = controller ?: return toast("Le lecteur démarre, réessaie dans une seconde")
        if (items.isEmpty()) return
        if (needsReconnectFor(items.getOrNull(start))) return
        c.setMediaItems(items.map { toItem(it) }, start, 0L)
        c.prepare()
        c.play()
    }

    private fun shuffleAll(items: List<Track>) {
        if (items.isEmpty()) return
        val c = controller ?: return toast("Le lecteur démarre, réessaie dans une seconde")
        c.shuffleModeEnabled = true
        playList(items, items.indices.random())
    }

    private fun playNext(t: Track) {
        val c = controller ?: return toast("Le lecteur démarre, réessaie dans une seconde")
        if (c.mediaItemCount == 0) {
            playList(listOf(t), 0)
            return
        }
        c.addMediaItem(c.currentMediaItemIndex + 1, toItem(t))
        toast("Sera lu juste après")
    }

    private fun addToQueue(t: Track) {
        val c = controller ?: return toast("Le lecteur démarre, réessaie dans une seconde")
        if (c.mediaItemCount == 0) {
            playList(listOf(t), 0)
            return
        }
        c.addMediaItem(toItem(t))
        toast("Ajouté à la file d'attente")
    }

    private fun togglePlay() {
        val c = controller ?: return
        when {
            c.isPlaying -> c.pause()
            c.mediaItemCount == 0 -> {
                val s = cur
                val items = when (s.mode) {
                    Mode.HOME -> source(s.drive)
                    else -> screenTracks()
                }
                playList(items, 0)
            }
            else -> {
                if (c.playbackState == Player.STATE_ENDED) c.seekTo(0, 0L)
                c.play()
            }
        }
    }

    private fun updatePlayer() {
        val c = controller
        val item = c?.currentMediaItem
        val md = item?.mediaMetadata
        pTitle.text = md?.title ?: "Rien en cours"
        pArtist.text = md?.artist ?: if (md != null) "Artiste inconnu" else "Choisis un morceau"
        Covers.load(this, item?.mediaId?.let { trackMap[it] }, pCover)
        val playing = c?.isPlaying == true
        bPlay.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        bPlay.contentDescription = if (playing) "Pause" else "Lecture"
        val rep = c?.repeatMode ?: Player.REPEAT_MODE_OFF
        val accent = ContextCompat.getColor(this, R.color.accent)
        bShuf.alpha = if (c?.shuffleModeEnabled == true) 1f else 0.45f
        bShuf.imageTintList = ColorStateList.valueOf(if (c?.shuffleModeEnabled == true) accent else Color.WHITE)
        bRep.setImageResource(if (rep == Player.REPEAT_MODE_ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat)
        bRep.alpha = if (rep == Player.REPEAT_MODE_OFF) 0.45f else 1f
        bRep.imageTintList = ColorStateList.valueOf(if (rep != Player.REPEAT_MODE_OFF) accent else Color.WHITE)

        // on retient la durée des morceaux Drive dès qu'elle est connue
        val curId = item?.mediaId
        val d = c?.duration ?: 0L
        if (curId != null && curId.startsWith("gd:") && d > 0 && (durs[curId] ?: 0L) == 0L) {
            durs[curId] = d
            store.saveDurs(durs)
            driveTracks = driveTracks.map { if (it.id == curId) it.copy(dur = d) else it }
            trackMap = (tracks + driveTracks).associateBy { it.id }
        }

        if (cur.mode == Mode.QUEUE) {
            render()
        } else {
            val key = "$curId|$playing"
            if (key != lastKey) {
                lastKey = key
                adapter.notifyDataSetChanged()
            }
        }
        tick()
    }

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            main.postDelayed(this, 500)
        }
    }

    private fun tick() {
        val c = controller ?: return
        val d = c.duration
        if (d > 0) {
            tDur.text = fmt(d)
            if (!dragging) {
                tCur.text = fmt(c.currentPosition)
                seek.progress = (c.currentPosition * 1000 / d).toInt()
            }
        } else {
            tDur.text = "0:00"
            if (!dragging) { tCur.text = "0:00"; seek.progress = 0 }
        }
    }

    // ------------------------------------------------------------------ utilitaires

    private fun fmt(ms: Long): String {
        if (ms <= 0) return "–:––"
        val s = ms / 1000
        return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
    }

    private fun fmtLong(ms: Long): String {
        val m = Math.round(ms / 60000.0)
        return if (m < 60) "$m min" else "${m / 60} h ${(m % 60).toString().padStart(2, '0')}"
    }

    private fun plural(n: Int, one: String, many: String) = "$n ${if (n > 1) many else one}"

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
