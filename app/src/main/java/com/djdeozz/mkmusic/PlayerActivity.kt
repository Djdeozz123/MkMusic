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
import android.widget.Button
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
    private lateinit var btnSpeed: Button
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
    private var shownSpeed: Float = -1f
    private var shownLyricsLine: Int = Int.MIN_VALUE
    private val handler = Handler(Looper.getMainLooper())
    private var seeking = false
    private var lyricsLines: List<Lyrics.Line> = emptyList()
    private var lyricsSongId: Long = -1L
    private var lyricsVisible = false

    private val tick = object : Runnable {
        override fun run() {
            refresh()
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
        btnSpeed = findViewById(R.id.btnSpeed)
        seekBar = findViewById(R.id.seekBar)
        tvPos = findViewById(R.id.tvPos)
        tvDur = findViewById(R.id.tvDur)
        tvLyrics = findViewById(R.id.tvLyrics)

        val prefs = getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        if (prefs.getBoolean(Prefs.KEEP_SCREEN, false)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        val service = PlaybackService.instance
        if (service == null) {
            Toast.makeText(this, "No hay nada reproduciéndose", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        btnPlay.setOnClickListener { service.toggle() }
        findViewById<ImageButton>(R.id.btnNext).setOnClickListener { service.next() }
        findViewById<ImageButton>(R.id.btnPrev).setOnClickListener { service.prev() }
        btnShuffle.setOnClickListener {
            service.player.shuffleModeEnabled = !service.player.shuffleModeEnabled
            refresh()
        }
        btnRepeat.setOnClickListener {
            service.player.repeatMode = when (service.player.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
            refresh()
        }
        btnFav.setOnClickListener {
            val song = service.currentSong() ?: return@setOnClickListener
            val fav = !db.isFavorite(song.id)
            db.setFavorite(song.id, fav)
            btnFav.setImageResource(if (fav) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
            Toast.makeText(this, if (fav) "Agregada a Favoritos" else "Quitada de Favoritos", Toast.LENGTH_SHORT).show()
        }
        btnSpeed.setOnClickListener { showSpeedDialog(service) }
        findViewById<Button>(R.id.btnAB).setOnClickListener {
            val msg = service.toggleAB()
            val info = findViewById<TextView>(R.id.tvABInfo)
            info.text = msg
            info.visibility = if (msg.isEmpty()) View.GONE else View.VISIBLE
        }
        findViewById<ImageButton>(R.id.btnSleep).setOnClickListener { showSleepDialog(service) }
        findViewById<ImageButton>(R.id.btnQueue).setOnClickListener { showQueueDialog(service) }
        findViewById<Button>(R.id.btnLyrics).setOnClickListener {
            lyricsVisible = !lyricsVisible
            findViewById<ScrollView>(R.id.lyricsScroll).visibility =
                if (lyricsVisible) View.VISIBLE else View.GONE
            if (lyricsVisible) loadLyrics(service)
        }
        findViewById<Button>(R.id.btnEqPlayer).setOnClickListener { Dialogs.showEqualizer(this) }
        findViewById<Button>(R.id.btnShare).setOnClickListener {
            service.currentSong()?.let { Dialogs.shareSong(this, it) }
        }
        findViewById<Button>(R.id.btnDetails).setOnClickListener {
            service.currentSong()?.let { Dialogs.showSongDetails(this, it, db) }
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    tvPos.text = formatDuration(progress.toLong())
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { seeking = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                seeking = false
                service.player.seekTo((sb?.progress ?: 0).toLong())
            }
        })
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
            val fav = song != null && db.isFavorite(song.id)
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
        val speed = service.speed()
        if (speed != shownSpeed) {
            shownSpeed = speed
            btnSpeed.text = String.format("%.2fx", speed)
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
        ioExecutor.execute {
            val file = Library.lyricsFile(song)
            val lines = if (file == null) null else Lyrics.parse(file)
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
                    ForegroundColorSpan(Color.parseColor("#E91E63")),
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
