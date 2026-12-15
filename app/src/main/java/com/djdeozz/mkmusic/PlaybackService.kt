package com.djdeozz.mkmusic

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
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
import androidx.media3.exoplayer.source.ShuffleOrder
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
        // CRÍTICO: el servicio se arranca con startForegroundService(), y
        // Android exige llamar startForeground() en ~5 s o MATA la app
        // (ForegroundServiceDidNotStartInTime). Media3 solo lo llama cuando
        // logra publicar su notificación; si la portada tarda o la
        // reproducción no arranca, la app se cerraba sola al poner una
        // canción. Por eso aquí se pasa a primer plano de inmediato con una
        // notificación simple; Media3 la reemplaza después con la suya
        // (mismo id 1001 que usa DefaultMediaNotificationProvider).
        startForegroundNow()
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

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                // Un archivo dañado o sin permiso no debe tumbar la app:
                // se salta a la siguiente si existe.
                try {
                    if (player.hasNextMediaItem()) {
                        player.seekToNextMediaItem()
                        player.prepare()
                        player.play()
                    }
                } catch (e: Throwable) { }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    // El ecualizador NO se toca al reproducir salvo que el
                    // usuario ya tenga ajustes guardados: crear efectos de
                    // audio (Equalizer/BassBoost/Virtualizer) en cada play
                    // es riesgoso en algunos Samsung y no hace falta si el
                    // EQ está plano. Se crea al abrir el diálogo de EQ.
                    try {
                        if (EqManager.hasSavedSettings(this@PlaybackService)) {
                            EqManager.attach(this@PlaybackService, player.audioSessionId)
                        }
                    } catch (e: Throwable) { }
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
        try { mediaSession?.release() } catch (e: Throwable) { }
        mediaSession = null
        try { if (::player.isInitialized) player.release() } catch (e: Throwable) { }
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
        startPositionMs: Long = 0L,
        shuffleEnabled: Boolean? = null
    ) {
        if (songs.isEmpty() || !::player.isInitialized) return
        queue = songs.toMutableList()
        currentQueueName = queueName
        val items = queue.map { mediaItemFor(it) }
        val safeIndex = startIndex.coerceIn(0, queue.lastIndex)
        player.setMediaItems(items, safeIndex, startPositionMs)
        // El aleatorio se aplica DESPUÉS de fijar la canción inicial: así
        // empieza la elegida y el resto sigue en el orden mezclado real de
        // ExoPlayer, que es el mismo que muestra la vista de cola.
        if (shuffleEnabled != null) {
            try { player.shuffleModeEnabled = shuffleEnabled } catch (e: Throwable) { }
        }
        player.prepare()
        player.playWhenReady = autoplay
        if (autoplay) {
            try { Db(this).recordPlay(queue[safeIndex].id) } catch (e: Exception) { }
        }
        saveCurrentQueue()
        updateWidget()
    }

    /**
     * Orden REAL de reproducción desde la canción actual: primero la que
     * suena y después las que seguirán, respetando aleatorio y repetición.
     * Se lee del Timeline de ExoPlayer (getNextWindowIndex con shuffle y
     * repeat), no del orden de la lista: antes la cola se pintaba en orden
     * de lista aunque el aleatorio estuviera prendido, y no coincidía con
     * lo que sonaba después. Con repetir-todo, al terminar vuelve a las
     * primeras (también es el orden real); con repetir-una, solo la actual.
     */
    fun queueOrderIndices(): List<Int> {
        if (queue.isEmpty() || !::player.isInitialized) return emptyList()
        val current = player.currentMediaItemIndex
        if (current !in queue.indices) return queue.indices.toList()
        val result = mutableListOf(current)
        val seen = mutableSetOf(current)
        try {
            val timeline = player.currentTimeline
            if (!timeline.isEmpty) {
                var idx = current
                while (result.size < queue.size) {
                    val next = timeline.getNextWindowIndex(
                        idx, player.repeatMode, player.shuffleModeEnabled
                    )
                    if (next == C.INDEX_UNSET || next !in queue.indices || next in seen) break
                    result.add(next)
                    seen.add(next)
                    idx = next
                }
                return result
            }
        } catch (e: Throwable) {
            // Si el Timeline falla, se cae al orden de lista de abajo.
        }
        for (i in current + 1 until queue.size) result.add(i)
        return result
    }

    fun playNext(song: Song) {
        if (queue.isEmpty()) {
            playQueue(listOf(song), 0, currentQueueName)
            return
        }
        if (player.shuffleModeEnabled) {
            // Con aleatorio, insertar "debajo" en la lista no garantiza que
            // suene siguiente (ExoPlayer mezcla el nuevo ítem donde quiere).
            // Se agrega al final y se fija un orden mezclado explícito:
            // actual → esta canción → el resto en el orden que ya seguía.
            val upcoming = queueOrderIndices()
            val current = player.currentMediaItemIndex
            queue.add(song)
            player.addMediaItem(mediaItemFor(song))
            val inserted = queue.lastIndex
            val rest = upcoming.drop(1)
            val played = queue.indices.filter { it != inserted && it !in upcoming }
            applyShuffleOrder(listOf(current, inserted) + rest + played)
        } else {
            val insertAt = (player.currentMediaItemIndex + 1).coerceIn(0, queue.size)
            queue.add(insertAt, song)
            player.addMediaItem(insertAt, mediaItemFor(song))
        }
        saveCurrentQueue()
    }

    fun addToQueue(song: Song) {
        if (queue.isEmpty()) {
            playQueue(listOf(song), 0, currentQueueName)
            return
        }
        if (player.shuffleModeEnabled) {
            // "Añadir a la cola" = al final de lo que sigue, también con
            // aleatorio: orden explícito actual → siguientes → esta → ya
            // reproducidas (que solo vuelven si repetir-todo está activo).
            val upcoming = queueOrderIndices()
            queue.add(song)
            player.addMediaItem(mediaItemFor(song))
            val inserted = queue.lastIndex
            val played = queue.indices.filter { it != inserted && it !in upcoming }
            applyShuffleOrder(upcoming + inserted + played)
        } else {
            queue.add(song)
            player.addMediaItem(mediaItemFor(song))
        }
        saveCurrentQueue()
    }

    /** Fija el orden mezclado exacto (permutación de todos los índices). */
    private fun applyShuffleOrder(order: List<Int>) {
        try {
            val clean = order.filter { it in queue.indices }.distinct()
            if (clean.size != queue.size) return
            player.setShuffleOrder(
                ShuffleOrder.DefaultShuffleOrder(clean.toIntArray(), System.nanoTime())
            )
        } catch (e: Throwable) {
            // Si falla, ExoPlayer conserva su orden; la cola lo refleja igual
            // porque se lee del Timeline.
        }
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
            // SIN setArtworkUri a propósito: el proveedor de notificación de
            // Media3 decodifica esa imagen a tamaño completo para la
            // notificación, y una portada grande puede agotar la memoria
            // (OOM) en un A10 justo al reproducir. La portada se sigue
            // viendo dentro de la app con CoverLoader (reducida).
            .setExtras(extras)
            .build()
        return MediaItem.Builder()
            .setMediaId(song.id.toString())
            .setUri(song.uri)
            .setMediaMetadata(metadata)
            .build()
    }

    private fun startForegroundNow() {
        try {
            val channelId = "mkmusic_playback"
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = getSystemService(NotificationManager::class.java)
                if (nm.getNotificationChannel(channelId) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(
                            channelId, "Reproducción", NotificationManager.IMPORTANCE_LOW
                        ).apply { setShowBadge(false) }
                    )
                }
            }
            val openIntent = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification: Notification =
                if (Build.VERSION.SDK_INT >= 26) {
                    Notification.Builder(this, channelId)
                } else {
                    @Suppress("DEPRECATION") Notification.Builder(this)
                }.setContentTitle("MkMusic")
                    .setContentText("Reproduciendo música")
                    .setSmallIcon(R.drawable.ic_note)
                    .setContentIntent(openIntent)
                    .setOngoing(true)
                    .build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(1001, notification)
            }
        } catch (e: Throwable) {
            // Si el sistema rechaza el primer plano, que al menos no tumbe
            // la app en este punto; Media3 intentará con su notificación.
        }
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
