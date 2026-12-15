package com.djdeozz.mkmusic

import android.app.AlertDialog
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.Player
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

class PlayerActivity : AppCompatActivity() {

    private lateinit var db: Db
    private lateinit var ivBigCover: ImageView
    private lateinit var tvPlayerTitle: TextView
    private lateinit var tvPlayerArtist: TextView
    private lateinit var btnPlay: ImageButton
    private lateinit var btnShuffle: ImageButton
    private lateinit var btnRepeat: ImageButton
    private lateinit var btnFav: ImageButton
    private lateinit var seekBar: SeekBar
    private lateinit var tvPos: TextView
    private lateinit var tvDur: TextView
    private lateinit var tvLyrics: TextView
    private val ioExecutor = Executors.newSingleThreadExecutor()
    // Estado ya pintado: el tick de 500 ms solo mueve la barra de progreso;
    // portada, favorito (SQLite) y textos solo cambian con la canción/estado.
    // Antes cada tick recargaba la portada y consultaba SQLite en el hilo
    // principal, y eso trababa la pantalla.
    private var shownSongId: Long = Long.MIN_VALUE
    private var shownPlaying: Boolean? = null
    private var shownShuffle: Boolean? = null
    private var shownRepeat: Int = -1
    private var shownLyricsLine: Int = Int.MIN_VALUE
    private val handler = Handler(Looper.getMainLooper())
    private var seeking = false
    private var lyricsLines: List<Lyrics.Line> = emptyList()
    private var lyricsSongId: Long = -1L
    private var lyricsVisible = false

    private val tick = object : Runnable {
        override fun run() {
            // El tick jamás debe tumbar la pantalla: si algo falla al
            // pintar, se ignora ese ciclo y se sigue.
            try { refresh() } catch (e: Throwable) { }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SettingsActivity.applySavedTheme(this)
        setContentView(R.layout.activity_player)
        db = Db(this)
        ivBigCover = findViewById(R.id.ivBigCover)
        tvPlayerTitle = findViewById(R.id.tvPlayerTitle)
        tvPlayerArtist = findViewById(R.id.tvPlayerArtist)
        btnPlay = findViewById(R.id.btnPlay)
        btnShuffle = findViewById(R.id.btnShuffle)
        btnRepeat = findViewById(R.id.btnRepeat)
        btnFav = findViewById(R.id.btnFav)
        seekBar = findViewById(R.id.seekBar)
        tvPos = findViewById(R.id.tvPos)
        tvDur = findViewById(R.id.tvDur)
        tvLyrics = findViewById(R.id.tvLyrics)

        val prefs = getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        if (prefs.getBoolean(Prefs.KEEP_SCREEN, false)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        // Si el servicio aún no existe (o murió), la pantalla NO se cierra:
        // antes hacía finish() y parecía que la app te sacaba. Se muestra
        // el reproductor vacío y el tick recoge el servicio cuando exista.
        findViewById<TextView>(R.id.tvQueueName).text = PlaybackService.currentQueueName
        findViewById<ImageButton>(R.id.btnBackPlayer).setOnClickListener { finish() }
        val service = PlaybackService.instance
        if (service == null) {
            tvPlayerTitle.text = "MkMusic"
            tvPlayerArtist.text = "No hay nada reproduciéndose"
            PlaybackService.start(this)
        }

        btnPlay.setOnClickListener { svc()?.toggle() }
        findViewById<ImageButton>(R.id.btnNext).setOnClickListener { svc()?.next() }
        findViewById<ImageButton>(R.id.btnPrev).setOnClickListener { svc()?.prev() }
        btnShuffle.setOnClickListener {
            val svc = svc() ?: return@setOnClickListener
            try { svc.player.shuffleModeEnabled = !svc.player.shuffleModeEnabled } catch (e: Throwable) { }
            refresh()
        }
        btnRepeat.setOnClickListener {
            val svc = svc() ?: return@setOnClickListener
            try {
                svc.player.repeatMode = when (svc.player.repeatMode) {
                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                    else -> Player.REPEAT_MODE_OFF
                }
            } catch (e: Throwable) { }
            refresh()
        }
        btnFav.setOnClickListener {
            // Favorito protegido: un fallo de SQLite no cierra el reproductor.
            try {
                val song = svc()?.currentSong() ?: return@setOnClickListener
                val fav = !db.isFavorite(song.id)
                db.setFavorite(song.id, fav)
                btnFav.setImageResource(if (fav) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
                Toast.makeText(this, if (fav) "Agregada a Favoritos" else "Quitada de Favoritos", Toast.LENGTH_SHORT).show()
            } catch (e: Throwable) {
                Toast.makeText(this, "No se pudo guardar el favorito", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<ImageButton>(R.id.btnSleep).setOnClickListener {
            svc()?.let { showSleepDialog(it) }
        }
        findViewById<ImageButton>(R.id.btnQueue).setOnClickListener {
            svc()?.let { showQueueDialog(it) }
        }
        findViewById<ImageButton>(R.id.btnLyrics).setOnClickListener {
            lyricsVisible = !lyricsVisible
            findViewById<ScrollView>(R.id.lyricsScroll).visibility =
                if (lyricsVisible) View.VISIBLE else View.GONE
            if (lyricsVisible) svc()?.let { loadLyrics(it) }
        }
        findViewById<ImageButton>(R.id.btnEqPlayer).setOnClickListener {
            try { Dialogs.showEqualizer(this) } catch (e: Throwable) {
                Toast.makeText(this, "El ecualizador no está disponible en este teléfono", Toast.LENGTH_LONG).show()
            }
        }
        findViewById<ImageButton>(R.id.btnMorePlayer).setOnClickListener { showMoreOptions() }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    tvPos.text = formatDuration(progress.toLong())
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { seeking = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                seeking = false
                try { svc()?.player?.seekTo((sb?.progress ?: 0).toLong()) } catch (e: Throwable) { }
            }
        })
    }

    private fun svc(): PlaybackService? = PlaybackService.instance

    /** Velocidad, A-B, compartir y detalles: discretos, en un solo menú. */
    private fun showMoreOptions() {
        val service = svc() ?: return
        val speedLabel = try { String.format("%.2fx", service.speed()) } catch (e: Throwable) { "1.00x" }
        val options = arrayOf(
            "Velocidad ($speedLabel)", "Repetir tramo A-B", "Compartir", "Detalles"
        )
        AlertDialog.Builder(this)
            .setTitle(service.currentSong()?.title ?: "MkMusic")
            .setItems(options) { _, which ->
                try {
                    when (which) {
                        0 -> showSpeedDialog(service)
                        1 -> {
                            val msg = service.toggleAB()
                            val info = findViewById<TextView>(R.id.tvABInfo)
                            info.text = msg
                            info.visibility = if (msg.isEmpty()) View.GONE else View.VISIBLE
                        }
                        2 -> service.currentSong()?.let { Dialogs.shareSong(this, it) }
                        3 -> service.currentSong()?.let { Dialogs.showSongDetails(this, it, db) }
                    }
                } catch (e: Throwable) { }
            }
            .show()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        try { ioExecutor.shutdownNow() } catch (e: Throwable) { }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        handler.post(tick)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        super.onPause()
    }

    private fun refresh() {
        val service = PlaybackService.instance ?: return
        val song = service.currentSong()
        val player = service.player

        if ((song?.id ?: -1L) != shownSongId) {
            shownSongId = song?.id ?: -1L
            tvPlayerTitle.text = song?.title ?: "MkMusic"
            tvPlayerArtist.text = if (song == null) "" else "${song.artist} • ${song.album}"
            // Portada/thumbnail de la canción que suena (arte del álbum o
            // imagen incrustada en el archivo), a tamaño acotado para el A10.
            if (song != null) {
                CoverLoader.loadSong(ivBigCover, song, CoverLoader.BIG_PX)
            } else {
                ivBigCover.tag = "none"
                ivBigCover.setImageResource(R.drawable.cover_placeholder)
            }
            val fav = try { song != null && db.isFavorite(song.id) } catch (e: Throwable) { false }
            btnFav.setImageResource(if (fav) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
            shownLyricsLine = Int.MIN_VALUE
        }
        if (player.isPlaying != shownPlaying) {
            shownPlaying = player.isPlaying
            btnPlay.setImageResource(if (player.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        }
        if (player.shuffleModeEnabled != shownShuffle) {
            shownShuffle = player.shuffleModeEnabled
            btnShuffle.alpha = if (player.shuffleModeEnabled) 1f else 0.4f
        }
        if (player.repeatMode != shownRepeat) {
            shownRepeat = player.repeatMode
            when (player.repeatMode) {
                Player.REPEAT_MODE_ONE -> { btnRepeat.setImageResource(R.drawable.ic_repeat_one); btnRepeat.alpha = 1f }
                Player.REPEAT_MODE_ALL -> { btnRepeat.setImageResource(R.drawable.ic_repeat); btnRepeat.alpha = 1f }
                else -> { btnRepeat.setImageResource(R.drawable.ic_repeat); btnRepeat.alpha = 0.4f }
            }
        }
        val dur = player.duration.coerceAtLeast(0)
        val pos = player.currentPosition.coerceAtLeast(0)
        if (!seeking) {
            if (seekBar.max != dur.toInt().coerceAtLeast(1)) {
                seekBar.max = dur.toInt().coerceAtLeast(1)
            }
            seekBar.progress = pos.toInt()
            tvPos.text = formatDuration(pos)
        }
        tvDur.text = formatDuration(dur)

        if (lyricsVisible && song != null) {
            if (lyricsSongId != song.id) loadLyrics(service)
            highlightLyrics(pos)
        }
    }

    private fun loadLyrics(service: PlaybackService) {
        val song = service.currentSong() ?: return
        lyricsSongId = song.id
        tvLyrics.text = "Buscando la letra…"
        try {
        ioExecutor.execute {
            val file = try { Library.lyricsFile(song) } catch (e: Throwable) { null }
            val lines = if (file == null) null else try { Lyrics.parse(file) } catch (e: Throwable) { emptyList() }
            handler.post {
                if (lyricsSongId != song.id || isFinishing) return@post
                when {
                    lines == null -> {
                        lyricsLines = emptyList()
                        tvLyrics.text = "No se encontró letra para esta canción.\n\n" +
                            "Pon un archivo .lrc con el mismo nombre que la canción, en la misma carpeta, " +
                            "y MkMusic lo mostrará sincronizado."
                    }
                    lines.isEmpty() -> {
                        lyricsLines = emptyList()
                        tvLyrics.text = "El archivo de letra está vacío o no se pudo leer."
                    }
                    else -> {
                        lyricsLines = lines
                        shownLyricsLine = Int.MIN_VALUE
                        highlightLyrics(service.player.currentPosition)
                    }
                }
            }
        }
        } catch (e: Throwable) {
            tvLyrics.text = "No se pudo leer la letra."
        }
    }

    private fun highlightLyrics(positionMs: Long) {
        if (lyricsLines.isEmpty()) return
        var current = -1
        for (i in lyricsLines.indices) {
            val t = lyricsLines[i].timeMs
            if (t in 0..positionMs) current = i
        }
        if (current == shownLyricsLine) return // no reconstruir el texto en cada tick
        shownLyricsLine = current
        val builder = SpannableStringBuilder()
        for (i in lyricsLines.indices) {
            val start = builder.length
            builder.append(lyricsLines[i].text).append("\n")
            if (i == current) {
                builder.setSpan(
                    ForegroundColorSpan(Color.parseColor("#0F766E")),
                    start, builder.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                builder.setSpan(
                    StyleSpan(Typeface.BOLD),
                    start, builder.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        tvLyrics.text = builder
    }

    private fun showSpeedDialog(service: PlaybackService) {
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
        val labels = speeds.map { String.format("%.2fx", it) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Velocidad (sin cambiar el tono)")
            .setItems(labels) { _, which -> service.setSpeed(speeds[which]) }
            .show()
    }

    private fun showSleepDialog(service: PlaybackService) {
        val options = arrayOf(
            "5 minutos", "10 minutos", "15 minutos", "30 minutos",
            "45 minutos", "60 minutos", "Al terminar esta canción", "Cancelar temporizador"
        )
        val minutes = listOf(5, 10, 15, 30, 45, 60)
        AlertDialog.Builder(this)
            .setTitle("Temporizador de sueño")
            .setItems(options) { _, which ->
                when {
                    which < minutes.size -> {
                        service.setSleepMinutes(minutes[which])
                        Toast.makeText(this, "La música se detendrá en ${minutes[which]} minutos", Toast.LENGTH_SHORT).show()
                    }
                    which == minutes.size -> {
                        service.setSleepAtEnd()
                        Toast.makeText(this, "La música se detendrá al terminar esta canción", Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        service.cancelSleep()
                        Toast.makeText(this, "Temporizador cancelado", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun showQueueDialog(service: PlaybackService) {
        val queue = PlaybackService.queue
        if (queue.isEmpty()) {
            Toast.makeText(this, "La cola está vacía", Toast.LENGTH_SHORT).show()
            return
        }
        val recycler = RecyclerView(this)
        recycler.layoutManager = LinearLayoutManager(this)
        lateinit var dialog: AlertDialog
        val adapter = SongAdapter(
            onClick = { _, index ->
                service.jumpTo(index)
                dialog.dismiss()
            },
            onLongClick = { song ->
                AlertDialog.Builder(this)
                    .setTitle(song.title)
                    .setItems(arrayOf("Quitar de la cola")) { _, _ ->
                        val idx = PlaybackService.queue.indexOf(song)
                        if (idx >= 0) service.removeFromQueue(idx)
                        dialog.dismiss()
                        showQueueDialog(service)
                    }
                    .show()
            })
        adapter.submit(queue.toList())
        adapter.setCurrentSongId(service.currentSong()?.id ?: -1L)
        recycler.adapter = adapter
        dialog = AlertDialog.Builder(this)
            .setTitle("Cola: ${PlaybackService.currentQueueName} (${queue.size})")
            .setView(recycler)
            .setNeutralButton("Vaciar cola") { _, _ -> service.clearQueue() }
            .setPositiveButton("Cerrar", null)
            .create()
        dialog.show()
        val current = service.player.currentMediaItemIndex
        if (current in queue.indices) recycler.scrollToPosition(current)
    }
}
