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

class PlayerActivity : AppCompatActivity() {

    private lateinit var db: Db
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

        findViewById<ImageButton>(R.id.btnPlay).setOnClickListener { service.toggle() }
        findViewById<ImageButton>(R.id.btnNext).setOnClickListener { service.next() }
        findViewById<ImageButton>(R.id.btnPrev).setOnClickListener { service.prev() }
        findViewById<ImageButton>(R.id.btnShuffle).setOnClickListener {
            service.player.shuffleModeEnabled = !service.player.shuffleModeEnabled
            refresh()
        }
        findViewById<ImageButton>(R.id.btnRepeat).setOnClickListener {
            service.player.repeatMode = when (service.player.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
            refresh()
        }
        findViewById<ImageButton>(R.id.btnFav).setOnClickListener {
            val song = service.currentSong() ?: return@setOnClickListener
            val fav = !db.isFavorite(song.id)
            db.setFavorite(song.id, fav)
            Toast.makeText(this, if (fav) "Agregada a Favoritos" else "Quitada de Favoritos", Toast.LENGTH_SHORT).show()
            refresh()
        }
        findViewById<Button>(R.id.btnSpeed).setOnClickListener { showSpeedDialog(service) }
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

        val seekBar = findViewById<SeekBar>(R.id.seekBar)
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    findViewById<TextView>(R.id.tvPos).text = formatDuration(progress.toLong())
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
        findViewById<TextView>(R.id.tvPlayerTitle).text = song?.title ?: "MkMusic"
        findViewById<TextView>(R.id.tvPlayerArtist).text =
            if (song == null) "" else "${song.artist} • ${song.album}"
        if (song != null) CoverLoader.load(findViewById<ImageView>(R.id.ivBigCover), song.albumId)

        findViewById<ImageButton>(R.id.btnPlay)
            .setImageResource(if (player.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        findViewById<ImageButton>(R.id.btnShuffle).alpha = if (player.shuffleModeEnabled) 1f else 0.4f
        val repeatBtn = findViewById<ImageButton>(R.id.btnRepeat)
        when (player.repeatMode) {
            Player.REPEAT_MODE_ONE -> { repeatBtn.setImageResource(R.drawable.ic_repeat_one); repeatBtn.alpha = 1f }
            Player.REPEAT_MODE_ALL -> { repeatBtn.setImageResource(R.drawable.ic_repeat); repeatBtn.alpha = 1f }
            else -> { repeatBtn.setImageResource(R.drawable.ic_repeat); repeatBtn.alpha = 0.4f }
        }
        val fav = song != null && db.isFavorite(song.id)
        findViewById<ImageButton>(R.id.btnFav)
            .setImageResource(if (fav) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
        findViewById<Button>(R.id.btnSpeed).text = String.format("%.2fx", service.speed())

        val dur = player.duration.coerceAtLeast(0)
        val pos = player.currentPosition.coerceAtLeast(0)
        val seekBar = findViewById<SeekBar>(R.id.seekBar)
        if (!seeking) {
            seekBar.max = dur.toInt().coerceAtLeast(1)
            seekBar.progress = pos.toInt()
            findViewById<TextView>(R.id.tvPos).text = formatDuration(pos)
        }
        findViewById<TextView>(R.id.tvDur).text = formatDuration(dur)

        if (lyricsVisible && song != null) {
            if (lyricsSongId != song.id) loadLyrics(service)
            highlightLyrics(pos)
        }
    }

    private fun loadLyrics(service: PlaybackService) {
        val song = service.currentSong() ?: return
        lyricsSongId = song.id
        val tv = findViewById<TextView>(R.id.tvLyrics)
        val file = Library.lyricsFile(song)
        if (file == null) {
            lyricsLines = emptyList()
            tv.text = "No se encontró letra para esta canción.\n\n" +
                "Pon un archivo .lrc con el mismo nombre que la canción, en la misma carpeta, " +
                "y MkMusic lo mostrará sincronizado."
            return
        }
        lyricsLines = Lyrics.parse(file)
        if (lyricsLines.isEmpty()) {
            tv.text = "El archivo de letra está vacío o no se pudo leer."
        } else {
            highlightLyrics(service.player.currentPosition)
        }
    }

    private fun highlightLyrics(positionMs: Long) {
        if (lyricsLines.isEmpty()) return
        var current = -1
        for (i in lyricsLines.indices) {
            val t = lyricsLines[i].timeMs
            if (t in 0..positionMs) current = i
        }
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
        findViewById<TextView>(R.id.tvLyrics).text = builder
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
        val adapter = SongAdapter(queue.toList(),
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
