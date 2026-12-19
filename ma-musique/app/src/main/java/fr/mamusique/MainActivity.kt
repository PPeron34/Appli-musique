package fr.mamusique

import android.Manifest
import android.content.ComponentName
import android.content.ContentUris
import android.content.Intent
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private enum class Mode { LIB, DRIVE, PLAYLISTS, DETAIL, PICK }

    private sealed class Row {
        data class T(val track: Track, val pos: Int, val ctx: Mode) : Row()
        data class P(val pl: Playlist) : Row()
    }

    private lateinit var store: Store
    private var scanned = listOf<Track>()
    private var imports = mutableListOf<Track>()
    private var hidden = mutableSetOf<String>()
    private var playlists = mutableListOf<Playlist>()
    private var tracks = listOf<Track>()      // morceaux du téléphone
    private var driveTracks = listOf<Track>() // morceaux de Google Drive
    private var driveFiles = listOf<Drive.DFile>()
    private var durs = mutableMapOf<String, Long>()
    private var driveLoading = false
    private var needReconnect = false
    private var driveError: String? = null
    private var downloading = 0
    private var tags = mutableMapOf<String, Pair<String, String>>()  // lus dans les MP3 du Drive
    private var edits = mutableMapOf<String, Pair<String, String>>() // corrigés à la main
    private var tagging = 0
    private val tagIo = Executors.newSingleThreadExecutor()
    private var trackMap = mapOf<String, Track>()
    private var mode = Mode.LIB
    private var openId: String? = null
    private var query = ""
    private var scanning = true
    private var permDenied = false

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var dragging = false
    private var lastKey = ""

    private lateinit var tabs: TabLayout
    private lateinit var search: EditText
    private lateinit var plBar: View
    private lateinit var detailBar: View
    private lateinit var plName: TextView
    private lateinit var addTracksBtn: MaterialButton
    private lateinit var info: TextView
    private lateinit var list: RecyclerView
    private lateinit var empty: View
    private lateinit var emptyText: TextView
    private lateinit var emptyBtn: MaterialButton
    private lateinit var pTitle: TextView
    private lateinit var pArtist: TextView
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
                ContextCompat.checkSelfPermission(this, audioPerm()) != android.content.pm.PackageManager.PERMISSION_GRANTED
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

    // ---------------------------------------------------------------- démarrage

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        store = Store(this)
        imports = store.loadImports()
        hidden = store.loadHidden()
        playlists = store.loadPlaylists()
        durs = store.loadDurs()
        tags = store.loadPairs("tags")
        edits = store.loadPairs("edits")
        driveFiles = store.loadDrive()
        buildDriveTracks()

        tabs = findViewById(R.id.tabs)
        search = findViewById(R.id.search)
        plBar = findViewById(R.id.plBar)
        detailBar = findViewById(R.id.detailBar)
        plName = findViewById(R.id.plName)
        addTracksBtn = findViewById(R.id.addTracksBtn)
        info = findViewById(R.id.info)
        list = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        emptyText = findViewById(R.id.emptyText)
        emptyBtn = findViewById(R.id.emptyBtn)
        pTitle = findViewById(R.id.pTitle)
        pArtist = findViewById(R.id.pArtist)
        tCur = findViewById(R.id.tCur)
        tDur = findViewById(R.id.tDur)
        seek = findViewById(R.id.seek)
        bPlay = findViewById(R.id.bPlay)
        bShuf = findViewById(R.id.bShuf)
        bRep = findViewById(R.id.bRep)

        val white = ColorStateList.valueOf(Color.WHITE)
        listOf(bPlay, bShuf, bRep, findViewById<ImageButton>(R.id.bPrev), findViewById<ImageButton>(R.id.bNext))
            .forEach { it.imageTintList = white }

        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        tabs.addTab(tabs.newTab().setText("Téléphone"))
        tabs.addTab(tabs.newTab().setText("Drive"))
        tabs.addTab(tabs.newTab().setText("Playlists"))
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                mode = when (tab.position) {
                    0 -> Mode.LIB
                    1 -> Mode.DRIVE
                    else -> Mode.PLAYLISTS
                }
                openId = null
                render()
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) = onTabSelected(tab)
        })

        search.doAfterTextChanged {
            query = it?.toString() ?: ""
            render()
        }

        findViewById<MaterialButton>(R.id.importBtn).setOnClickListener { pickFiles() }
        findViewById<MaterialButton>(R.id.newPlBtn).setOnClickListener { newPlaylistDialog { } }
        findViewById<ImageButton>(R.id.backBtn).setOnClickListener { goBack() }
        findViewById<MaterialButton>(R.id.playAllBtn).setOnClickListener {
            currentPl()?.let { pl -> playList(resolve(pl), 0) }
        }
        addTracksBtn.setOnClickListener {
            mode = if (mode == Mode.PICK) Mode.DETAIL else Mode.PICK
            render()
        }
        findViewById<MaterialButton>(R.id.renameBtn).setOnClickListener { renameDialog() }
        findViewById<MaterialButton>(R.id.deletePlBtn).setOnClickListener { deletePlaylistDialog() }
        info.setOnClickListener {
            when {
                mode == Mode.LIB && hidden.isNotEmpty() -> restoreHiddenDialog()
                mode == Mode.DRIVE && needReconnect -> connectDrive(true)
                mode == Mode.DRIVE && store.driveConnected -> refreshDrive()
            }
        }
        findViewById<MaterialButton>(R.id.offlineBtn).setOnClickListener {
            val pl = currentPl() ?: return@setOnClickListener
            val todo = resolve(pl).filter { it.drive && !isOffline(it) }
            if (todo.isEmpty()) toast("Tout est déjà disponible hors ligne")
            else downloadTracks(todo)
        }

        findViewById<ImageButton>(R.id.bPrev).setOnClickListener { controller?.seekToPrevious() }
        findViewById<ImageButton>(R.id.bNext).setOnClickListener { controller?.seekToNext() }
        bPlay.setOnClickListener { togglePlay() }
        bShuf.setOnClickListener {
            controller?.let { it.shuffleModeEnabled = !it.shuffleModeEnabled }
        }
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

    private fun goBack() {
        when (mode) {
            Mode.PICK -> { mode = Mode.DETAIL; render() }
            Mode.DETAIL -> { mode = Mode.PLAYLISTS; openId = null; render() }
            else -> moveTaskToBack(true) // la musique continue
        }
    }

    // ---------------------------------------------------------------- bibliothèque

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
        val proj = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DISPLAY_NAME
        )
        try {
            contentResolver.query(coll, proj, "${MediaStore.Audio.Media.IS_MUSIC} != 0", null, null)?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val iTitle = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val iArtist = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val iDur = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val iName = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                while (c.moveToNext()) {
                    val id = c.getLong(iId)
                    val (fa, ft) = parseName(c.getString(iName) ?: "")
                    val title = c.getString(iTitle)?.takeIf { it.isNotBlank() } ?: ft
                    val artist = c.getString(iArtist)?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: fa
                    out.add(Track("ms:$id", ContentUris.withAppendedId(coll, id), title, artist, c.getLong(iDur), false))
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
            val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            Track(u.toString(), u, t?.takeIf { it.isNotBlank() } ?: ft, a?.takeIf { it.isNotBlank() } ?: fa, d, true)
        } catch (e: Exception) {
            Track(u.toString(), u, ft, fa, 0L, true)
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
        return t.copy(title = e.first.ifBlank { t.title }, artist = e.second)
    }

    private fun rebuild() {
        buildDriveTracks()
        tracks = (scanned + imports).map { applyEdit(it) }
            .filter { it.id !in hidden }
            .distinctBy { it.id }
            .sortedBy { it.title.lowercase() }
        trackMap = (tracks + driveTracks).associateBy { it.id }
        render()
    }

    private fun lib(): List<Track> {
        val src = when (mode) {
            Mode.DRIVE -> driveTracks
            Mode.PICK -> (tracks + driveTracks).sortedBy { it.title.lowercase() }
            else -> tracks
        }
        val q = query.trim().lowercase()
        return if (q.isEmpty()) src
        else src.filter { (it.title + " " + it.artist).lowercase().contains(q) }
    }

    // ---------------------------------------------------------------- Google Drive

    private fun buildDriveTracks() {
        driveTracks = driveFiles.map { f ->
            val (a, t) = parseName(f.name)
            val id = "gd:${f.id}"
            val tg = tags[id]
            val title = tg?.first?.takeIf { it.isNotBlank() } ?: t
            val artist = tg?.second?.takeIf { it.isNotBlank() } ?: a
            applyEdit(Track(id, Uri.parse(Drive.mediaUrl(f.id)), title, artist, durs[id] ?: 0L, imported = false, drive = true))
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
                    // jeton périmé : on en redemande un, une seule fois
                    Drive.listAudio(Drive.tokenBlocking(this) ?: throw Drive.AuthException())
                }
                main.post {
                    driveFiles = files
                    store.saveDrive(files)
                    buildDriveTracks()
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

    /** Lit le titre, l'artiste et la durée enregistrés dans les MP3 du Drive (une seule fois par fichier). */
    private fun readDriveTags() {
        val todo = driveFiles.filter { tags["gd:${it.id}"] == null }
        if (todo.isEmpty() || tagging > 0) return
        tagging = todo.size
        render()
        tagIo.execute {
            var n = 0
            for (f in todo) {
                val id = "gd:${f.id}"
                val tok = Drive.tokenBlocking(this)
                if (tok == null) break
                val local = Drive.offlineFile(this, id)
                val r = MediaMetadataRetriever()
                var pair = Pair("", "")
                var d = 0L
                try {
                    if (local.exists()) r.setDataSource(local.path)
                    else r.setDataSource(Drive.mediaUrl(f.id), mapOf("Authorization" to "Bearer $tok"))
                    pair = Pair(
                        r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim() ?: "",
                        r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim() ?: ""
                    )
                    d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                } catch (e: Exception) {
                } finally {
                    try { r.release() } catch (e: Exception) { }
                }
                n++
                val save = n % 10 == 0 || n == todo.size
                main.post {
                    tags[id] = pair
                    if (d > 0 && (durs[id] ?: 0L) == 0L) durs[id] = d
                    tagging--
                    if (save) {
                        store.savePairs("tags", tags)
                        store.saveDurs(durs)
                        rebuild()
                    }
                }
            }
            main.post { tagging = 0; store.savePairs("tags", tags); store.saveDurs(durs); rebuild() }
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
            main.post {
                if (authFail) { needReconnect = true; toast("Reconnecte-toi à Google Drive pour télécharger") }
                else toast(if (ok == list.size) "Disponible hors ligne ✓" else "$ok / ${list.size} morceaux téléchargés")
                render()
            }
        }
    }

    private fun removeOffline(t: Track) {
        Drive.offlineFile(this, t.id).delete()
        toast("Retiré du téléphone (toujours sur Drive)")
        render()
    }

    private fun currentPl() = playlists.find { it.id == openId }
    private fun resolve(pl: Playlist) = pl.tracks.mapNotNull { trackMap[it] }

    // ---------------------------------------------------------------- affichage

    private fun render() {
        if (!::tabs.isInitialized) return
        search.isVisible = mode == Mode.LIB || mode == Mode.PICK || mode == Mode.DRIVE
        plBar.isVisible = mode == Mode.PLAYLISTS
        detailBar.isVisible = mode == Mode.DETAIL || mode == Mode.PICK
        val pl = currentPl()
        if ((mode == Mode.DETAIL || mode == Mode.PICK) && pl == null) mode = Mode.PLAYLISTS

        val rows: List<Row>
        var emptyMsg = ""
        var emptyAction: Pair<String, () -> Unit>? = null

        when (mode) {
            Mode.LIB, Mode.PICK -> {
                val l = lib()
                rows = l.mapIndexed { i, t -> Row.T(t, i, mode) }
                val n = tracks.size
                var txt = "${plural(n, "morceau", "morceaux")} · ${fmtLong(tracks.sumOf { it.dur })}"
                if (mode == Mode.LIB && hidden.isNotEmpty()) txt += " · ${hidden.size} masqué(s), touche pour réafficher"
                if (mode == Mode.PICK) txt = "Touche + pour ajouter à « ${pl?.name} »"
                info.text = txt
                if (tracks.isEmpty()) {
                    emptyMsg = when {
                        scanning -> "Recherche de ta musique…"
                        permDenied -> "Autorise l'accès à ta musique dans Paramètres > Applis > Ma musique > Autorisations.\n\nTu peux aussi importer des fichiers."
                        else -> "Aucune musique trouvée sur ce téléphone.\nImporte tes fichiers MP3."
                    }
                    if (!scanning) emptyAction = "Importer des fichiers" to { pickFiles() }
                } else if (l.isEmpty()) emptyMsg = "Aucun résultat."
            }
            Mode.DRIVE -> {
                val l = lib()
                rows = l.mapIndexed { i, t -> Row.T(t, i, Mode.DRIVE) }
                val off = driveTracks.count { isOffline(it) }
                info.text = when {
                    !store.driveConnected -> ""
                    needReconnect -> "⚠ Google demande de te reconnecter : touche ici"
                    driveLoading -> "Chargement de ton Drive…"
                    downloading > 0 -> "Téléchargement… encore $downloading"
                    tagging > 0 -> "Lecture des titres et artistes… encore $tagging"
                    else -> "${plural(driveTracks.size, "morceau", "morceaux")} · $off hors ligne · touche pour actualiser"
                }
                if (!store.driveConnected) {
                    emptyMsg = "Écoute la musique rangée dans ton Google Drive, sans qu'elle prenne de place sur ton téléphone."
                    emptyAction = "Se connecter à Google Drive" to { connectDrive(true) }
                } else if (driveTracks.isEmpty()) {
                    emptyMsg = when {
                        driveLoading -> "Chargement de ton Drive…"
                        needReconnect -> "Google demande de te reconnecter."
                        driveError != null -> driveError!!
                        else -> "Aucune musique trouvée dans ton Drive.\nAjoute des MP3 dans Google Drive, puis actualise."
                    }
                    if (!driveLoading) emptyAction = if (needReconnect) "Se reconnecter" to { connectDrive(true) }
                                                     else "Actualiser" to { refreshDrive() }
                } else if (l.isEmpty()) emptyMsg = "Aucun résultat."
            }
            Mode.PLAYLISTS -> {
                rows = playlists.map { Row.P(it) }
                info.text = plural(playlists.size, "playlist", "playlists")
                if (playlists.isEmpty()) {
                    emptyMsg = "Pas encore de playlist."
                    emptyAction = "Créer une playlist" to { newPlaylistDialog { } }
                }
            }
            Mode.DETAIL -> {
                val items = resolve(pl!!)
                rows = items.mapIndexed { i, t -> Row.T(t, i, Mode.DETAIL) }
                info.text = "${plural(items.size, "morceau", "morceaux")} · ${fmtLong(items.sumOf { it.dur })}"
                if (items.isEmpty()) {
                    emptyMsg = "Playlist vide."
                    emptyAction = "Ajouter des morceaux" to { mode = Mode.PICK; render() }
                }
            }
        }

        if (pl != null) plName.text = pl.name
        addTracksBtn.text = if (mode == Mode.PICK) "Terminé" else "Ajouter des morceaux"
        findViewById<MaterialButton>(R.id.offlineBtn).isVisible =
            mode == Mode.DETAIL && pl != null && resolve(pl).any { it.drive }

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

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var rows = listOf<Row>()

        override fun getItemCount() = rows.size
        override fun getItemViewType(position: Int) = if (rows[position] is Row.T) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val layout = if (viewType == 0) R.layout.item_track else R.layout.item_playlist
            val v = LayoutInflater.from(parent.context).inflate(layout, parent, false)
            return object : RecyclerView.ViewHolder(v) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val v = holder.itemView
            when (val r = rows[position]) {
                is Row.T -> bindTrack(v, r)
                is Row.P -> bindPlaylist(v, r.pl)
            }
        }
    }

    private fun bindTrack(v: View, r: Row.T) {
        val t = r.track
        val c = controller
        val isCur = c?.currentMediaItem?.mediaId == t.id && r.ctx != Mode.PICK
        v.findViewById<TextView>(R.id.num).text = if (isCur && c?.isPlaying == true) "♪" else "${r.pos + 1}"
        v.findViewById<TextView>(R.id.title).text = t.title
        val src = when {
            !t.drive -> ""
            isOffline(t) -> " · Drive, hors ligne"
            else -> " · Drive"
        }
        v.findViewById<TextView>(R.id.artist).text = t.artist.ifBlank { "Artiste inconnu" } + (if (r.ctx == Mode.DRIVE) "" else src)
        v.findViewById<TextView>(R.id.dur).text = fmt(t.dur)
        if (isCur) v.setBackgroundResource(R.drawable.bg_current) else v.background = null

        if (r.ctx != Mode.PICK) {
            v.setOnLongClickListener { editDialog(t); true }
        } else {
            v.setOnLongClickListener(null)
        }

        val actions = v.findViewById<LinearLayout>(R.id.actions)
        actions.removeAllViews()
        val pl = currentPl()
        when (r.ctx) {
            Mode.LIB -> {
                v.setOnClickListener { playFrom(lib(), r.pos) }
                actions.addView(iconBtn(R.drawable.ic_add, "Ajouter à une playlist") { addToDialog(t) })
                actions.addView(iconBtn(R.drawable.ic_delete, "Retirer de la bibliothèque") { hideDialog(t) })
            }
            Mode.DRIVE -> {
                v.setOnClickListener { playFrom(lib(), r.pos) }
                actions.addView(iconBtn(R.drawable.ic_add, "Ajouter à une playlist") { addToDialog(t) })
                if (isOffline(t)) {
                    val b = iconBtn(R.drawable.ic_offline, "Disponible hors ligne, toucher pour retirer du téléphone") { removeOffline(t) }
                    b.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent))
                    actions.addView(b)
                } else {
                    actions.addView(iconBtn(R.drawable.ic_download, "Télécharger pour écouter hors ligne") { downloadTracks(listOf(t)) })
                }
            }
            Mode.DETAIL -> {
                v.setOnClickListener { pl?.let { playFrom(resolve(it), r.pos) } }
                actions.addView(iconBtn(R.drawable.ic_up, "Monter") { move(t, -1) })
                actions.addView(iconBtn(R.drawable.ic_down, "Descendre") { move(t, 1) })
                actions.addView(iconBtn(R.drawable.ic_close, "Retirer de la playlist") {
                    pl?.tracks?.remove(t.id); savePl(); render()
                })
            }
            Mode.PICK -> {
                val has = pl?.tracks?.contains(t.id) == true
                val toggle = {
                    if (pl != null) {
                        if (has) pl.tracks.remove(t.id) else pl.tracks.add(t.id)
                        savePl(); render()
                    }
                }
                v.setOnClickListener { toggle() }
                val b = iconBtn(if (has) R.drawable.ic_check else R.drawable.ic_add, if (has) "Retirer" else "Ajouter") { toggle() }
                if (has) b.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent))
                actions.addView(b)
            }
            else -> {}
        }
    }

    private fun bindPlaylist(v: View, pl: Playlist) {
        val items = resolve(pl)
        v.findViewById<TextView>(R.id.name).text = pl.name
        v.findViewById<TextView>(R.id.pinfo).text =
            "${plural(items.size, "morceau", "morceaux")} · ${fmtLong(items.sumOf { it.dur })}"
        v.setOnClickListener { openId = pl.id; mode = Mode.DETAIL; render() }
        val play = v.findViewById<ImageButton>(R.id.playBtn)
        play.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent))
        play.setOnClickListener {
            if (items.isEmpty()) toast("Cette playlist est vide") else playList(items, 0)
        }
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

    private fun move(t: Track, d: Int) {
        val pl = currentPl() ?: return
        val i = pl.tracks.indexOf(t.id)
        val j = i + d
        if (i < 0 || j < 0 || j >= pl.tracks.size) return
        val tmp = pl.tracks[i]; pl.tracks[i] = pl.tracks[j]; pl.tracks[j] = tmp
        savePl(); render()
    }

    // ---------------------------------------------------------------- dialogues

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
        val title = EditText(this)
        title.hint = "Titre"
        title.setText(t.title)
        title.isSingleLine = true
        val artist = EditText(this)
        artist.hint = "Artiste"
        artist.setText(t.artist)
        artist.isSingleLine = true
        box.addView(TextView(this).apply { text = "Titre" })
        box.addView(title)
        box.addView(TextView(this).apply { text = "Artiste"; setPadding(0, dp(12), 0, 0) })
        box.addView(artist)
        val b = MaterialAlertDialogBuilder(this)
            .setTitle("Modifier le morceau")
            .setView(box)
            .setPositiveButton("Enregistrer") { _, _ ->
                val nt = title.text.toString().trim()
                if (nt.isEmpty()) return@setPositiveButton
                edits[t.id] = Pair(nt, artist.text.toString().trim())
                store.savePairs("edits", edits)
                rebuild()
            }
            .setNegativeButton("Annuler", null)
        if (edits.containsKey(t.id)) {
            b.setNeutralButton("D'origine") { _, _ ->
                edits.remove(t.id)
                store.savePairs("edits", edits)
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
            if (mode == Mode.PLAYLISTS) { openId = pl.id; mode = Mode.PICK }
            render()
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
            .setMessage("Les morceaux restent sur ton téléphone, seule la playlist disparaît.")
            .setPositiveButton("Supprimer") { _, _ ->
                playlists.remove(pl); savePl()
                openId = null; mode = Mode.PLAYLISTS; render()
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

    // ---------------------------------------------------------------- lecture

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
                    .setAlbumTitle("Ma musique")
                    .build()
            )
            .build()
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
        val first = items.getOrNull(start)
        if (first != null && first.drive && !isOffline(first) && needReconnect) {
            toast("Reconnecte-toi à Google Drive")
            connectDrive(true)
            return
        }
        c.setMediaItems(items.map { toItem(it) }, start, 0L)
        c.prepare()
        c.play()
    }

    private fun togglePlay() {
        val c = controller ?: return
        when {
            c.isPlaying -> c.pause()
            c.mediaItemCount == 0 -> {
                val items = if (mode == Mode.DETAIL) currentPl()?.let { resolve(it) } ?: lib() else lib()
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
        val md = c?.currentMediaItem?.mediaMetadata
        pTitle.text = md?.title ?: "Rien en cours"
        pArtist.text = md?.artist ?: if (md != null) "Artiste inconnu" else "Choisis un morceau"
        val playing = c?.isPlaying == true
        bPlay.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        bPlay.contentDescription = if (playing) "Pause" else "Lecture"
        bShuf.alpha = if (c?.shuffleModeEnabled == true) 1f else 0.45f
        val rep = c?.repeatMode ?: Player.REPEAT_MODE_OFF
        bRep.setImageResource(if (rep == Player.REPEAT_MODE_ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat)
        bRep.alpha = if (rep == Player.REPEAT_MODE_OFF) 0.45f else 1f
        bShuf.imageTintList = ColorStateList.valueOf(
            if (c?.shuffleModeEnabled == true) ContextCompat.getColor(this, R.color.accent) else Color.WHITE
        )
        bRep.imageTintList = ColorStateList.valueOf(
            if (rep != Player.REPEAT_MODE_OFF) ContextCompat.getColor(this, R.color.accent) else Color.WHITE
        )
        val curId = c?.currentMediaItem?.mediaId
        val d = c?.duration ?: 0L
        if (curId != null && curId.startsWith("gd:") && d > 0 && (durs[curId] ?: 0L) == 0L) {
            durs[curId] = d
            store.saveDurs(durs)
            driveTracks = driveTracks.map { if (it.id == curId) it.copy(dur = d) else it }
            trackMap = (tracks + driveTracks).associateBy { it.id }
        }
        val key = "${c?.currentMediaItem?.mediaId}|$playing"
        if (key != lastKey) {
            lastKey = key
            adapter.notifyDataSetChanged()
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

    // ---------------------------------------------------------------- utilitaires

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
