package com.djdeozz.mkmusic

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class MainActivity : AppCompatActivity() {

    private enum class Tab { SONGS, ALBUMS, ARTISTS, FOLDERS, PLAYLISTS }

    private data class RowGroup(val group: GroupInfo, val playlistId: Long? = null)

    private lateinit var db: Db
    private lateinit var recycler: RecyclerView
    private var allSongs: List<Song> = emptyList()
    private var tab = Tab.SONGS
    private var detailTitle: String? = null
    private var detailSongs: List<Song> = emptyList()
    private var detailPlaylistId: Long? = null
    private var displayedSongs: List<Song> = emptyList()
    private var displayedGroups: List<RowGroup> = emptyList()
    private var pendingM3uSongs: List<Song> = emptyList()
    private var pendingResumeSongs: List<Song> = emptyList()
    private var pendingResumeQueue: QueueInfo? = null

    private val handler = Handler(Looper.getMainLooper())
    private val miniTick = object : Runnable {
        override fun run() {
            updateMiniPlayer()
            handler.postDelayed(this, 700)
        }
    }

    private val exportBackup = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(db.exportJson().toByteArray()) }
            Toast.makeText(this, "Respaldo guardado", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "No se pudo guardar el respaldo", Toast.LENGTH_LONG).show()
        }
    }

    private val importBackup = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            val text = contentResolver.openInputStream(uri)?.bufferedReader()?.readText().orEmpty()
            db.importJson(text)
            Toast.makeText(this, "Respaldo importado", Toast.LENGTH_SHORT).show()
            refresh()
        } catch (e: Exception) {
            Toast.makeText(this, "Ese archivo no es un respaldo válido de MkMusic", Toast.LENGTH_LONG).show()
        }
    }

    private val exportM3u = registerForActivityResult(
        ActivityResultContracts.CreateDocument("audio/x-mpegurl")
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            val sb = StringBuilder("#EXTM3U\n")
            for (s in pendingM3uSongs) {
                sb.append("#EXTINF:${s.durationMs / 1000},${s.artist} - ${s.title}\n")
                sb.append(s.path).append("\n")
            }
            contentResolver.openOutputStream(uri)?.use { it.write(sb.toString().toByteArray()) }
            Toast.makeText(this, "Lista exportada (.m3u)", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "No se pudo exportar la lista", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SettingsActivity.applySavedTheme(this)
        setContentView(R.layout.activity_main)
        db = Db(this)
        recycler = findViewById(R.id.recycler)
        recycler.layoutManager = LinearLayoutManager(this)

        findViewById<Button>(R.id.tabSongs).setOnClickListener { selectTab(Tab.SONGS) }
        findViewById<Button>(R.id.tabAlbums).setOnClickListener { selectTab(Tab.ALBUMS) }
        findViewById<Button>(R.id.tabArtists).setOnClickListener { selectTab(Tab.ARTISTS) }
        findViewById<Button>(R.id.tabFolders).setOnClickListener { selectTab(Tab.FOLDERS) }
        findViewById<Button>(R.id.tabPlaylists).setOnClickListener { selectTab(Tab.PLAYLISTS) }
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { closeDetail() }
        findViewById<Button>(R.id.btnSort).setOnClickListener { showSortDialog() }
        findViewById<Button>(R.id.btnQueues).setOnClickListener { showQueuesDialog() }
        findViewById<Button>(R.id.btnEq).setOnClickListener { Dialogs.showEqualizer(this) }
        findViewById<Button>(R.id.btnBackup).setOnClickListener { showBackupDialog() }
        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<Button>(R.id.btnNewPlaylist).setOnClickListener { createPlaylistDialog(null) }
        findViewById<LinearLayout>(R.id.miniPlayer).setOnClickListener {
            if (PlaybackService.instance != null) {
                startActivity(Intent(this, PlayerActivity::class.java))
            }
        }
        findViewById<ImageButton>(R.id.miniPlay).setOnClickListener {
            val service = PlaybackService.instance
            val pending = pendingResumeQueue
            when {
                service != null -> service.toggle()
                pending != null && pendingResumeSongs.isNotEmpty() -> ensureService {
                    it.playQueue(
                        pendingResumeSongs, pending.index, pending.name,
                        autoplay = true, startPositionMs = pending.positionMs
                    )
                    pendingResumeQueue = null
                    pendingResumeSongs = emptyList()
                }
            }
        }
        findViewById<ImageButton>(R.id.miniNext).setOnClickListener { PlaybackService.instance?.next() }
        findViewById<ImageButton>(R.id.miniPrev).setOnClickListener { PlaybackService.instance?.prev() }

        findViewById<EditText>(R.id.etSearch).addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { refresh() }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        requestPermissionsIfNeeded()
        reloadLibrary()
        maybeResumeLastQueue()
    }

    override fun onResume() {
        super.onResume()
        handler.post(miniTick)
        applyAccent()
        // Recargar por si cambiaron ajustes (filtros) o permisos.
        reloadLibrary()
    }

    override fun onPause() {
        handler.removeCallbacks(miniTick)
        super.onPause()
    }

    override fun onBackPressed() {
        if (detailTitle != null) closeDetail() else super.onBackPressed()
    }

    // ---------- Permisos y biblioteca ----------
    private fun requestPermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) needed.add(Manifest.permission.READ_MEDIA_AUDIO)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (needed.isNotEmpty()) ActivityCompat.requestPermissions(this, needed.toTypedArray(), 100)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        reloadLibrary()
    }

    private fun reloadLibrary() {
        allSongs = Library.loadSongs(this, db)
        refresh()
    }

    private fun maybeResumeLastQueue() {
        val prefs = getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(Prefs.RESUME, true)) return
        if (PlaybackService.instance != null && PlaybackService.queue.isNotEmpty()) return
        val lastName = prefs.getString(Prefs.LAST_QUEUE, null) ?: return
        val saved = db.queues().firstOrNull { it.name == lastName } ?: return
        val byId = allSongs.associateBy { it.id }
        val songs = saved.songIds.mapNotNull { byId[it] }
        if (songs.isEmpty()) return
        // No se arranca el servicio en pausa (Android puede tumbarlo): la cola
        // queda lista en el mini reproductor y arranca al tocar play.
        pendingResumeSongs = songs
        pendingResumeQueue = saved
        updateMiniPlayer()
    }

    private fun ensureService(onReady: (PlaybackService) -> Unit) {
        PlaybackService.instance?.let {
            onReady(it)
            return
        }
        PlaybackService.start(this)
        var attempts = 0
        val poll = object : Runnable {
            override fun run() {
                val service = PlaybackService.instance
                if (service != null) {
                    onReady(service)
                } else if (++attempts < 30) {
                    handler.postDelayed(this, 100)
                } else {
                    Toast.makeText(this@MainActivity, "No se pudo iniciar el reproductor", Toast.LENGTH_LONG).show()
                }
            }
        }
        handler.post(poll)
    }

    // ---------- Navegación ----------
    private fun selectTab(newTab: Tab) {
        tab = newTab
        detailTitle = null
        detailPlaylistId = null
        refresh()
    }

    private fun openDetail(title: String, songs: List<Song>, playlistId: Long? = null) {
        detailTitle = title
        detailSongs = songs
        detailPlaylistId = playlistId
        refresh()
    }

    private fun closeDetail() {
        detailTitle = null
        detailPlaylistId = null
        refresh()
    }

    private fun searchQuery(): String =
        findViewById<EditText>(R.id.etSearch).text.toString().trim().lowercase()

    private fun filterSongs(songs: List<Song>): List<Song> {
        val q = searchQuery()
        if (q.isEmpty()) return songs
        return songs.filter {
            it.title.lowercase().contains(q) || it.artist.lowercase().contains(q) ||
                it.album.lowercase().contains(q)
        }
    }

    private fun sortKey(): String =
        getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).getString(Prefs.SORT, "title") ?: "title"

    private fun refresh() {
        val titleView = findViewById<TextView>(R.id.tvTitle)
        val back = findViewById<ImageButton>(R.id.btnBack)
        val newPlaylistBtn = findViewById<Button>(R.id.btnNewPlaylist)
        titleView.text = detailTitle ?: "MkMusic"
        back.visibility = if (detailTitle != null) View.VISIBLE else View.GONE
        newPlaylistBtn.visibility =
            if (tab == Tab.PLAYLISTS && detailTitle == null) View.VISIBLE else View.GONE
        applyAccent()

        when {
            detailTitle != null -> showSongs(filterSongs(detailSongs))
            tab == Tab.SONGS -> showSongs(filterSongs(Library.sortSongs(allSongs, sortKey())))
            tab == Tab.ALBUMS -> showGroups(Library.albums(allSongs).map { RowGroup(it) })
            tab == Tab.ARTISTS -> showGroups(Library.artists(allSongs).map { RowGroup(it) })
            tab == Tab.FOLDERS -> showGroups(Library.folders(allSongs).map { RowGroup(it) })
            tab == Tab.PLAYLISTS -> {
                val rows = mutableListOf<RowGroup>()
                rows.addAll(Library.smartPlaylists(allSongs, db).map { RowGroup(it) })
                val byId = allSongs.associateBy { it.id }
                for (p in db.playlists()) {
                    val songs = db.playlistSongIds(p.id).mapNotNull { byId[it] }
                    rows.add(
                        RowGroup(
                            GroupInfo(p.name, "${songs.size} canciones", songs, R.drawable.ic_playlist),
                            playlistId = p.id
                        )
                    )
                }
                showGroups(rows)
            }
        }
    }

    private fun showSongs(songs: List<Song>) {
        displayedSongs = songs
        findViewById<TextView>(R.id.tvEmpty).visibility =
            if (songs.isEmpty()) View.VISIBLE else View.GONE
        recycler.adapter = SongAdapter(songs,
            onClick = { _, index ->
                ensureService { service ->
                    service.playQueue(displayedSongs, index, detailTitle ?: PlaybackService.DEFAULT_QUEUE)
                    startActivity(Intent(this, PlayerActivity::class.java))
                }
            },
            onLongClick = { song -> showSongOptions(song) })
    }

    private fun showGroups(rows: List<RowGroup>) {
        val q = searchQuery()
        displayedGroups = if (q.isEmpty()) rows
        else rows.filter { it.group.title.lowercase().contains(q) }
        findViewById<TextView>(R.id.tvEmpty).visibility =
            if (displayedGroups.isEmpty()) View.VISIBLE else View.GONE
        recycler.adapter = GroupAdapter(displayedGroups.map { it.group },
            onClick = { group ->
                val row = displayedGroups.firstOrNull { it.group === group }
                openDetail(group.title, group.songs, row?.playlistId)
            },
            onLongClick = { group ->
                val row = displayedGroups.firstOrNull { it.group === group }
                showGroupOptions(group, row?.playlistId)
            })
    }

    private fun applyAccent() {
        val prefs = getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        val accent = try {
            Color.parseColor(prefs.getString(Prefs.ACCENT, "#E91E63"))
        } catch (e: Exception) {
            Color.parseColor("#E91E63")
        }
        val tabs = mapOf(
            Tab.SONGS to R.id.tabSongs, Tab.ALBUMS to R.id.tabAlbums,
            Tab.ARTISTS to R.id.tabArtists, Tab.FOLDERS to R.id.tabFolders,
            Tab.PLAYLISTS to R.id.tabPlaylists
        )
        for ((t, id) in tabs) {
            val btn = findViewById<Button>(id)
            if (t == tab && detailTitle == null) {
                btn.setBackgroundColor(accent)
                btn.setTextColor(Color.WHITE)
            } else {
                btn.setBackgroundColor(Color.TRANSPARENT)
                btn.setTextColor(accent)
            }
        }
    }

    private fun updateMiniPlayer() {
        val service = PlaybackService.instance
        val pending = pendingResumeQueue
        val song = service?.currentSong()
            ?: pending?.let { q -> pendingResumeSongs.getOrNull(q.index.coerceIn(0, pendingResumeSongs.lastIndex.coerceAtLeast(0))) }
        val bar = findViewById<LinearLayout>(R.id.miniPlayer)
        if (song == null) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        findViewById<TextView>(R.id.miniTitle).text = song.title
        findViewById<TextView>(R.id.miniArtist).text = song.artist
        CoverLoader.load(findViewById<ImageView>(R.id.miniCover), song.albumId)
        findViewById<ImageButton>(R.id.miniPlay)
            .setImageResource(
                if (service?.player?.isPlaying == true) R.drawable.ic_pause else R.drawable.ic_play
            )
    }

    // ---------- Opciones de canción / grupo ----------
    private fun showSongOptions(song: Song) {
        val options = mutableListOf(
            "Reproducir", "Reproducir siguiente", "Añadir a la cola",
            "Añadir a una lista", if (db.isFavorite(song.id)) "Quitar de Favoritos" else "Añadir a Favoritos",
            "Editar datos", "Detalles", "Compartir"
        )
        if (detailPlaylistId != null) options.add("Quitar de esta lista")
        AlertDialog.Builder(this)
            .setTitle(song.title)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Reproducir" -> ensureService { service ->
                        val idx = displayedSongs.indexOf(song).coerceAtLeast(0)
                        service.playQueue(displayedSongs, idx, detailTitle ?: PlaybackService.DEFAULT_QUEUE)
                        startActivity(Intent(this, PlayerActivity::class.java))
                    }
                    "Reproducir siguiente" -> ensureService { it.playNext(song) }
                    "Añadir a la cola" -> ensureService {
                        it.addToQueue(song)
                        Toast.makeText(this, "Añadida a la cola", Toast.LENGTH_SHORT).show()
                    }
                    "Añadir a una lista" -> addToPlaylistDialog(song)
                    "Añadir a Favoritos", "Quitar de Favoritos" -> {
                        db.setFavorite(song.id, !db.isFavorite(song.id))
                        refresh()
                    }
                    "Editar datos" -> Dialogs.showEditSong(this, song, db) { reloadLibrary() }
                    "Detalles" -> Dialogs.showSongDetails(this, song, db)
                    "Compartir" -> Dialogs.shareSong(this, song)
                    "Quitar de esta lista" -> {
                        detailPlaylistId?.let { pid ->
                            db.removeFromPlaylist(pid, song.id)
                            detailSongs = detailSongs.filter { it.id != song.id }
                            refresh()
                        }
                    }
                }
            }
            .show()
    }

    private fun showGroupOptions(group: GroupInfo, playlistId: Long?) {
        val options = mutableListOf(
            "Reproducir todo", "Añadir todo a la cola", "Crear lista con esto",
            "Exportar como .m3u", "Editar artista/álbum en lote"
        )
        if (playlistId != null) {
            options.add("Renombrar lista")
            options.add("Eliminar lista")
        }
        AlertDialog.Builder(this)
            .setTitle(group.title)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Reproducir todo" -> if (group.songs.isNotEmpty()) ensureService { service ->
                        service.playQueue(group.songs, 0, group.title)
                        startActivity(Intent(this, PlayerActivity::class.java))
                    }
                    "Añadir todo a la cola" -> ensureService { service ->
                        group.songs.forEach { service.addToQueue(it) }
                        Toast.makeText(this, "Añadidas ${group.songs.size} canciones", Toast.LENGTH_SHORT).show()
                    }
                    "Crear lista con esto" -> createPlaylistDialog(group.songs)
                    "Exportar como .m3u" -> {
                        pendingM3uSongs = group.songs
                        exportM3u.launch("${group.title}.m3u")
                    }
                    "Editar artista/álbum en lote" ->
                        Dialogs.showBatchEdit(this, group, db) { reloadLibrary() }
                    "Renombrar lista" -> playlistId?.let { renamePlaylistDialog(it, group.title) }
                    "Eliminar lista" -> playlistId?.let { pid ->
                        AlertDialog.Builder(this)
                            .setTitle("¿Eliminar \"${group.title}\"?")
                            .setMessage("Las canciones no se borran del teléfono, solo la lista.")
                            .setNegativeButton("Cancelar", null)
                            .setPositiveButton("Eliminar") { _, _ ->
                                db.deletePlaylist(pid)
                                refresh()
                            }
                            .show()
                    }
                }
            }
            .show()
    }

    private fun addToPlaylistDialog(song: Song) {
        val playlists = db.playlists()
        val names = playlists.map { it.name }.toMutableList()
        names.add("＋ Nueva lista")
        AlertDialog.Builder(this)
            .setTitle("Añadir a una lista")
            .setItems(names.toTypedArray()) { _, which ->
                if (which == names.lastIndex) {
                    createPlaylistDialog(listOf(song))
                } else {
                    db.addToPlaylist(playlists[which].id, song.id)
                    Toast.makeText(this, "Añadida a ${playlists[which].name}", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun createPlaylistDialog(songsToAdd: List<Song>?) {
        val edit = EditText(this).apply {
            hint = "Nombre de la lista"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Nueva lista")
            .setView(edit)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Crear") { _, _ ->
                val name = edit.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(this, "Ponle un nombre a la lista", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val id = db.createPlaylist(name)
                songsToAdd?.forEach { db.addToPlaylist(id, it.id) }
                Toast.makeText(this, "Lista \"$name\" creada", Toast.LENGTH_SHORT).show()
                if (tab == Tab.PLAYLISTS) refresh()
            }
            .show()
    }

    private fun renamePlaylistDialog(id: Long, currentName: String) {
        val edit = EditText(this).apply {
            setText(currentName)
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Renombrar lista")
            .setView(edit)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar") { _, _ ->
                val name = edit.text.toString().trim()
                if (name.isNotEmpty()) {
                    db.renamePlaylist(id, name)
                    refresh()
                }
            }
            .show()
    }

    // ---------- Ordenar / colas / respaldo ----------
    private fun showSortDialog() {
        val labels = arrayOf("Por título", "Por artista", "Por fecha agregada", "Por duración")
        val keys = arrayOf("title", "artist", "date", "duration")
        AlertDialog.Builder(this)
            .setTitle("Ordenar canciones")
            .setItems(labels) { _, which ->
                getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
                    .edit().putString(Prefs.SORT, keys[which]).apply()
                refresh()
            }
            .show()
    }

    private fun showQueuesDialog() {
        val queues = db.queues()
        val labels = queues.map {
            val active = if (it.name == PlaybackService.currentQueueName) " ▶" else ""
            "${it.name} (${it.songIds.size})$active"
        }.toMutableList()
        labels.add("＋ Guardar lo que se ve como cola nueva")
        AlertDialog.Builder(this)
            .setTitle("Colas (cada una recuerda dónde ibas)")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == labels.lastIndex) {
                    createQueueDialog()
                } else {
                    val q = queues[which]
                    val byId = allSongs.associateBy { it.id }
                    val songs = q.songIds.mapNotNull { byId[it] }
                    if (songs.isEmpty()) {
                        Toast.makeText(this, "Esa cola ya no tiene canciones en el teléfono", Toast.LENGTH_LONG).show()
                    } else {
                        ensureService { service ->
                            service.playQueue(songs, q.index, q.name, autoplay = true, startPositionMs = q.positionMs)
                            startActivity(Intent(this, PlayerActivity::class.java))
                        }
                    }
                }
            }
            .setNeutralButton("Eliminar una cola") { _, _ -> deleteQueueDialog() }
            .show()
    }

    private fun createQueueDialog() {
        val edit = EditText(this).apply {
            hint = "Nombre de la cola"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Nueva cola")
            .setView(edit)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Crear y reproducir") { _, _ ->
                val name = edit.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                val songs = if (detailTitle != null) detailSongs else displayedSongs
                if (songs.isEmpty()) {
                    Toast.makeText(this, "No hay canciones para guardar", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                ensureService { service ->
                    service.playQueue(songs, 0, name)
                    startActivity(Intent(this, PlayerActivity::class.java))
                }
            }
            .show()
    }

    private fun deleteQueueDialog() {
        val queues = db.queues()
        if (queues.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("Eliminar cola")
            .setItems(queues.map { it.name }.toTypedArray()) { _, which ->
                db.deleteQueue(queues[which].name)
                Toast.makeText(this, "Cola eliminada", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showBackupDialog() {
        AlertDialog.Builder(this)
            .setTitle("Respaldo")
            .setItems(arrayOf("Exportar respaldo (JSON)", "Importar respaldo (JSON)")) { _, which ->
                if (which == 0) exportBackup.launch("mkmusic-respaldo.json")
                else importBackup.launch(arrayOf("application/json", "*/*"))
            }
            .show()
    }
}
