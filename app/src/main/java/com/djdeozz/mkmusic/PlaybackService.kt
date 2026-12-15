package com.djdeozz.mkmusic

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    lateinit var player: ExoPlayer
        private set

    private val handler = Handler(Looper.getMainLooper())
    private var tickCount = 0

    var sleepAtEndOfSong = false
        private set
    private var sleepDeadlineMs = 0L
    var abA = -1L
        private set
    var abB = -1L
        private set

    private val tick = object : Runnable {
        override fun run() {
            try {
                if (::player.isInitialized) {
                    val pos = player.currentPosition
                    val dur = player.duration
                    // Repetir tramo A-B
                    if (abA >= 0 && abB > abA && pos >= abB) player.seekTo(abA)
                    // Temporizador: fin de la canción
                    if (sleepAtEndOfSong && dur > 0 && dur - pos in 1..600 && player.isPlaying) {
                        player.pause()
                        sleepAtEndOfSong = false
                    }
                    // Temporizador por minutos
                    if (sleepDeadlineMs > 0 && System.currentTimeMillis() >= sleepDeadlineMs) {
                        player.pause()
                        sleepDeadlineMs = 0L
                    }
                    tickCount++
                    if (tickCount % 20 == 0) saveCurrentQueue() // cada ~10 s
                }
            } catch (e: Exception) {
                // Nunca tumbar el servicio por el tick.
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        player = ExoPlayer.Builder(this)
            .setAudioAttributes(audioAttributes, true) // maneja el foco de audio
            .setHandleAudioBecomingNoisy(true) // pausa al desconectar audífonos
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                abA = -1L; abB = -1L
                val song = currentSong()
                if (song != null && reason != Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) {
                    try { Db(this@PlaybackService).recordPlay(song.id) } catch (e: Exception) { }
                }
                saveCurrentQueue()
                updateWidget()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    try { EqManager.attach(this@PlaybackService, player.audioSessionId) } catch (e: Exception) { }
                } else {
                    saveCurrentQueue()
                }
                updateWidget()
            }
        })
        mediaSession = try {
            MediaSession.Builder(this, player).build()
        } catch (e: Exception) {
            null
        }
        try {
            setMediaNotificationProvider(DefaultMediaNotificationProvider(this))
        } catch (e: Exception) {
            // Sin notificación personalizada el servicio sigue funcionando.
        }
        handler.post(tick)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> toggle()
            ACTION_NEXT -> next()
            ACTION_PREV -> prev()
            else -> return super.onStartCommand(intent, flags, startId)
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        saveCurrentQueue()
        if (::player.isInitialized && !player.isPlaying) stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        saveCurrentQueue()
        handler.removeCallbacks(tick)
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        EqManager.release()
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ---------- Cola ----------
    fun playQueue(
        songs: List<Song>,
        startIndex: Int,
        queueName: String = DEFAULT_QUEUE,
        autoplay: Boolean = true,
        startPositionMs: Long = 0L
    ) {
        if (songs.isEmpty()) return
        queue = songs.toMutableList()
        currentQueueName = queueName
        val items = queue.map { mediaItemFor(it) }
        val safeIndex = startIndex.coerceIn(0, queue.lastIndex)
        player.setMediaItems(items, safeIndex, startPositionMs)
        player.prepare()
        player.playWhenReady = autoplay
        if (autoplay) {
            try { Db(this).recordPlay(queue[safeIndex].id) } catch (e: Exception) { }
        }
        saveCurrentQueue()
        updateWidget()
    }

    fun playNext(song: Song) {
        if (queue.isEmpty()) {
            playQueue(listOf(song), 0, currentQueueName)
            return
        }
        val insertAt = (player.currentMediaItemIndex + 1).coerceIn(0, queue.size)
        queue.add(insertAt, song)
        player.addMediaItem(insertAt, mediaItemFor(song))
        saveCurrentQueue()
    }

    fun addToQueue(song: Song) {
        if (queue.isEmpty()) {
            playQueue(listOf(song), 0, currentQueueName)
            return
        }
        queue.add(song)
        player.addMediaItem(mediaItemFor(song))
        saveCurrentQueue()
    }

    fun removeFromQueue(index: Int) {
        if (index !in queue.indices) return
        queue.removeAt(index)
        player.removeMediaItem(index)
        saveCurrentQueue()
        updateWidget()
    }

    fun clearQueue() {
        queue.clear()
        player.stop()
        player.clearMediaItems()
        saveCurrentQueue()
        updateWidget()
    }

    fun jumpTo(index: Int) {
        if (index !in queue.indices) return
        player.seekTo(index, 0L)
        player.playWhenReady = true
        player.play()
    }

    fun currentSong(): Song? {
        if (!::player.isInitialized) return null
        val idx = player.currentMediaItemIndex
        return if (idx in queue.indices) queue[idx] else null
    }

    fun saveCurrentQueue() {
        if (queue.isEmpty() || !::player.isInitialized) return
        try {
            Db(this).saveQueue(
                currentQueueName,
                queue.map { it.id },
                player.currentMediaItemIndex.coerceAtLeast(0),
                player.currentPosition.coerceAtLeast(0L)
            )
            getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
                .edit().putString(Prefs.LAST_QUEUE, currentQueueName).apply()
        } catch (e: Exception) { }
    }

    // ---------- Controles ----------
    fun toggle() {
        if (!::player.isInitialized) return
        if (player.isPlaying) player.pause() else player.play()
    }

    fun next() {
        if (::player.isInitialized && player.hasNextMediaItem()) player.seekToNextMediaItem()
    }

    fun prev() {
        if (!::player.isInitialized) return
        if (player.currentPosition > 3000 || !player.hasPreviousMediaItem()) player.seekTo(0L)
        else player.seekToPreviousMediaItem()
    }

    fun setSpeed(speed: Float) {
        if (::player.isInitialized) {
            // pitch = 1.0: cambia la velocidad sin cambiar el tono.
            player.playbackParameters = PlaybackParameters(speed, 1.0f)
        }
    }

    fun speed(): Float = if (::player.isInitialized) player.playbackParameters.speed else 1f

    fun setSleepMinutes(minutes: Int) {
        sleepAtEndOfSong = false
        sleepDeadlineMs = if (minutes > 0) System.currentTimeMillis() + minutes * 60_000L else 0L
    }

    fun setSleepAtEnd() {
        sleepDeadlineMs = 0L
        sleepAtEndOfSong = true
    }

    fun cancelSleep() {
        sleepDeadlineMs = 0L
        sleepAtEndOfSong = false
    }

    /** Primer toque marca A, segundo marca B, tercero cancela. Devuelve texto para la UI. */
    fun toggleAB(): String {
        if (!::player.isInitialized) return ""
        return when {
            abA < 0 -> {
                abA = player.currentPosition
                "Punto A: ${formatDuration(abA)} — toca otra vez para marcar B"
            }
            abB < 0 -> {
                abB = player.currentPosition
                if (abB <= abA) {
                    abA = -1L; abB = -1L
                    "A-B cancelado (B debe ir después de A)"
                } else {
                    "Repitiendo ${formatDuration(abA)} → ${formatDuration(abB)}"
                }
            }
            else -> {
                abA = -1L; abB = -1L
                "A-B cancelado"
            }
        }
    }

    private fun updateWidget() {
        try {
            updateWidgetInternal()
        } catch (e: Exception) {
            // El widget nunca debe tumbar la reproducción.
        }
    }

    private fun updateWidgetInternal() {
        val song = currentSong()
        getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).edit()
            .putString(Prefs.WIDGET_TITLE, song?.title ?: "MkMusic")
            .putString(Prefs.WIDGET_ARTIST, song?.artist ?: "Toca para abrir")
            .putBoolean(Prefs.WIDGET_PLAYING, ::player.isInitialized && player.isPlaying)
            .apply()
        MusicWidget.updateAll(this)
    }

    private fun mediaItemFor(song: Song): MediaItem {
        val extras = Bundle().apply {
            putLong("albumId", song.albumId)
            putLong("durationMs", song.durationMs)
            putString("path", song.path)
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(song.title)
            .setArtist(song.artist)
            .setAlbumTitle(song.album)
            .setArtworkUri(Library.albumArtUri(song.albumId))
            .setExtras(extras)
            .build()
        return MediaItem.Builder()
            .setMediaId(song.id.toString())
            .setUri(song.uri)
            .setMediaMetadata(metadata)
            .build()
    }

    companion object {
        const val DEFAULT_QUEUE = "Cola principal"
        const val ACTION_TOGGLE = "com.djdeozz.mkmusic.TOGGLE"
        const val ACTION_NEXT = "com.djdeozz.mkmusic.NEXT"
        const val ACTION_PREV = "com.djdeozz.mkmusic.PREV"

        @Volatile
        var instance: PlaybackService? = null
            private set

        var queue: MutableList<Song> = mutableListOf()
        var currentQueueName: String = DEFAULT_QUEUE

        fun start(context: Context) {
            try {
                val intent = Intent(context, PlaybackService::class.java)
                androidx.core.content.ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                // Android puede rechazar el foreground service según el estado;
                // que eso no tumbe la app.
            }
        }
    }
}
