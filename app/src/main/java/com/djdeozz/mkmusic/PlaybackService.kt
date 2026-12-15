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
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.collect.ImmutableList

class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    lateinit var player: ExoPlayer
        private set

    private val handler = Handler(Looper.getMainLooper())
    private var tickCount = 0
    private var lastRoute: String? = null
    private var lastNotifSignature: String? = null
    private var notifCoverSongId: Long = Long.MIN_VALUE
    private var notifCoverBitmap: android.graphics.Bitmap? = null
    private val eqProcessor = EqAudioProcessor()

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
                    if (tickCount % 10 == 0) {
                        // Si cambió la salida (altavoz/audífonos/Bluetooth),
                        // cargar el EQ guardado para esa salida.
                        val route = EqManager.routeKey(this@PlaybackService)
                        if (lastRoute != null && route != lastRoute) {
                            EqManager.onRouteChanged(this@PlaybackService)
                        }
                        lastRoute = route
                    }
                    // La notificación se refresca solo si cambió algo visible
                    // (canción, play/pausa, favorito, próximas, ajustes).
                    refreshNotificationIfChanged()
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
        // EQ DSP: cargar ajustes guardados (bandas/presets por salida) para
        // que el procesador ya suene como el usuario lo dejó.
        try { EqManager.load(this) } catch (e: Throwable) { }
        lastRoute = try { EqManager.routeKey(this) } catch (e: Throwable) { null }
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val prefs = getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        // Renderers con el EQ DSP propio insertado en la cadena de audio.
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(eqProcessor))
                    .build()
            }
        }
        player = ExoPlayer.Builder(this)
            .setRenderersFactory(renderersFactory)
            .setAudioAttributes(audioAttributes, true) // maneja el foco de audio
            // Pausa al desconectar audífonos (configurable en Ajustes).
            .setHandleAudioBecomingNoisy(prefs.getBoolean(Prefs.PAUSE_NOISY, true))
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
            // Notificación completa propia (1.4): favorito, anterior,
            // atrasar/adelantar X segundos, pausa, siguiente, cerrar y
            // próximas canciones, como pidió Luis.
            setMediaNotificationProvider(object : MediaNotification.Provider {
                override fun createNotification(
                    mediaSession: MediaSession,
                    customLayout: ImmutableList<androidx.media3.session.CommandButton>,
                    actionFactory: MediaNotification.ActionFactory,
                    onNotificationChangedCallback: MediaNotification.Provider.Callback
                ): MediaNotification {
                    return MediaNotification(NOTIFICATION_ID, buildNotification())
                }

                override fun handleCustomCommand(
                    mediaSession: MediaSession,
                    action: String,
                    extras: Bundle
                ): Boolean = false
            })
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
            ACTION_FAVORITE -> toggleFavorite()
            ACTION_REWIND -> seekBy(-Prefs.seekSeconds(this) * 1000L)
            ACTION_FORWARD -> seekBy(Prefs.seekSeconds(this) * 1000L)
            ACTION_CLOSE -> closePlayback()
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
        // Velocidad por defecto de Ajustes (1.0 = normal).
        try {
            val speed = getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
                .getFloat(Prefs.DEFAULT_SPEED, 1f)
            if (speed in 0.5f..2f) player.playbackParameters = PlaybackParameters(speed, 1.0f)
        } catch (e: Throwable) { }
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


    // ---------- Notificación completa (1.4) ----------
    /** Adelanta/atrasa la canción actual (botones de triangulitos). */
    fun seekBy(deltaMs: Long) {
        if (!::player.isInitialized) return
        try {
            val dur = player.duration
            var target = player.currentPosition + deltaMs
            if (target < 0) target = 0
            if (dur > 0 && target > dur) target = dur
            player.seekTo(target)
        } catch (e: Throwable) { }
    }

    /** Favorito desde la notificación: se refleja en la app al instante. */
    fun toggleFavorite() {
        try {
            val song = currentSong() ?: return
            val db = Db(this)
            db.setFavorite(song.id, !db.isFavorite(song.id))
            favoriteVersion++
            lastNotifSignature = null
            refreshNotificationIfChanged()
        } catch (e: Throwable) { }
    }

    fun isCurrentFavorite(): Boolean = try {
        val song = currentSong()
        song != null && Db(this).isFavorite(song.id)
    } catch (e: Throwable) { false }

    /** Botón X de la notificación: pausa, quita la notificación y cierra. */
    fun closePlayback() {
        try {
            saveCurrentQueue()
            if (::player.isInitialized) player.pause()
            lastNotifSignature = null
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION") stopForeground(true)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.cancel(NOTIFICATION_ID)
        } catch (e: Throwable) { }
        stopSelf()
    }

    private fun notifSignature(): String {
        val song = currentSong()
        val nextIds = try {
            queueOrderIndices().drop(1).take(2)
                .mapNotNull { queue.getOrNull(it)?.id }.joinToString(",")
        } catch (e: Throwable) { "" }
        val showNext = getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
            .getBoolean(Prefs.SHOW_NEXT_NOTIF, true)
        return listOf(
            song?.id ?: -1L,
            ::player.isInitialized && player.isPlaying,
            favoriteVersion,
            nextIds,
            Prefs.seekSeconds(this),
            showNext,
            notifCoverSongId == (song?.id ?: -2L)
        ).joinToString("|")
    }

    private fun refreshNotificationIfChanged() {
        try {
            if (currentSong() == null) return
            val signature = notifSignature()
            if (signature == lastNotifSignature) return
            lastNotifSignature = signature
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(NOTIFICATION_ID, buildNotification())
        } catch (e: Throwable) {
            // La notificación jamás debe tumbar la reproducción.
        }
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, PlaybackService::class.java).setAction(action)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= 26) {
            PendingIntent.getForegroundService(this, requestCode, intent, flags)
        } else {
            PendingIntent.getService(this, requestCode, intent, flags)
        }
    }

    /**
     * Notificación estilo Musicolet que pidió Luis: portada reducida (nunca
     * a tamaño completo, para no saturar la memoria del A10), título,
     * artista, álbum, favorito, anterior, atrasar/adelantar los segundos
     * configurados en Ajustes, pausa/play, siguiente, cerrar, y abajo las
     * próximas 2 canciones de la cola real.
     */
    fun buildNotification(): Notification {
        ensureChannel()
        val song = currentSong()
        val playing = ::player.isInitialized && player.isPlaying
        val fav = isCurrentFavorite()
        val seekSec = Prefs.seekSeconds(this)
        val showNext = getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
            .getBoolean(Prefs.SHOW_NEXT_NOTIF, true)
        val nextSongs = try {
            queueOrderIndices().drop(1).take(2).mapNotNull { queue.getOrNull(it) }
        } catch (e: Throwable) { emptyList() }

        // Portada de ESTA canción, reducida; si aún no está, se pide en
        // segundo plano y la notificación se refresca al llegar.
        var cover: android.graphics.Bitmap? = null
        if (song != null) {
            if (notifCoverSongId == song.id) {
                cover = notifCoverBitmap
            } else {
                val songId = song.id
                CoverLoader.loadBitmap(song, 256, this) { bmp ->
                    if (currentSong()?.id == songId) {
                        notifCoverSongId = songId
                        notifCoverBitmap = bmp
                        lastNotifSignature = null
                        refreshNotificationIfChanged()
                    }
                }
            }
        }

        fun fillViews(views: RemoteViews, expanded: Boolean) {
            views.setTextViewText(R.id.notifTitle, song?.title ?: "MkMusic")
            views.setTextViewText(R.id.notifArtist, song?.artist ?: "Reproduciendo música")
            if (expanded) {
                views.setTextViewText(R.id.notifAlbum, song?.album ?: "")
                val showSection = showNext && nextSongs.isNotEmpty()
                views.setViewVisibility(
                    R.id.notifNextSection,
                    if (showSection) android.view.View.VISIBLE else android.view.View.GONE
                )
                if (showSection) {
                    views.setTextViewText(
                        R.id.notifNext1,
                        nextSongs.getOrNull(0)?.let { "${it.title} - ${it.artist}" } ?: ""
                    )
                    views.setTextViewText(
                        R.id.notifNext2,
                        nextSongs.getOrNull(1)?.let { "${it.title} - ${it.artist}" } ?: ""
                    )
                    views.setViewVisibility(
                        R.id.notifNext2,
                        if (nextSongs.size > 1) android.view.View.VISIBLE else android.view.View.GONE
                    )
                }
                views.setOnClickPendingIntent(
                    R.id.notifRewind, servicePendingIntent(ACTION_REWIND, 13)
                )
                views.setOnClickPendingIntent(
                    R.id.notifForward, servicePendingIntent(ACTION_FORWARD, 14)
                )
                views.setContentDescription(R.id.notifRewind, "Atrasar $seekSec segundos")
                views.setContentDescription(R.id.notifForward, "Adelantar $seekSec segundos")
            }
            if (cover != null) {
                views.setImageViewBitmap(R.id.notifCover, cover)
            } else {
                views.setImageViewResource(R.id.notifCover, R.drawable.cover_placeholder)
            }
            views.setImageViewResource(
                R.id.notifFav,
                if (fav) R.drawable.ic_favorite else R.drawable.ic_favorite_border
            )
            views.setImageViewResource(
                R.id.notifPlay,
                if (playing) R.drawable.ic_pause else R.drawable.ic_play
            )
            views.setOnClickPendingIntent(R.id.notifFav, servicePendingIntent(ACTION_FAVORITE, 10))
            views.setOnClickPendingIntent(R.id.notifPrev, servicePendingIntent(ACTION_PREV, 11))
            views.setOnClickPendingIntent(R.id.notifPlay, servicePendingIntent(ACTION_TOGGLE, 12))
            views.setOnClickPendingIntent(R.id.notifNext, servicePendingIntent(ACTION_NEXT, 15))
            views.setOnClickPendingIntent(R.id.notifClose, servicePendingIntent(ACTION_CLOSE, 16))
        }

        val collapsed = RemoteViews(packageName, R.layout.notification_collapsed)
        fillViews(collapsed, expanded = false)
        val expanded = RemoteViews(packageName, R.layout.notification_expanded)
        fillViews(expanded, expanded = true)

        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, PlayerActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle(song?.title ?: "MkMusic")
            .setContentText(song?.artist ?: "Reproduciendo música")
            .setContentIntent(openIntent)
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (cover != null) builder.setLargeIcon(cover)
        // Acciones también como acciones de notificación (pantalla de
        // bloqueo / superficies que no muestran la vista personalizada).
        builder.addAction(R.drawable.ic_favorite_border, "Favorito", servicePendingIntent(ACTION_FAVORITE, 10))
        builder.addAction(R.drawable.ic_prev, "Anterior", servicePendingIntent(ACTION_PREV, 11))
        builder.addAction(R.drawable.ic_rewind, "Atrasar $seekSec s", servicePendingIntent(ACTION_REWIND, 13))
        builder.addAction(
            if (playing) R.drawable.ic_pause else R.drawable.ic_play,
            if (playing) "Pausa" else "Reproducir",
            servicePendingIntent(ACTION_TOGGLE, 12)
        )
        builder.addAction(R.drawable.ic_forward, "Adelantar $seekSec s", servicePendingIntent(ACTION_FORWARD, 14))
        builder.addAction(R.drawable.ic_next, "Siguiente", servicePendingIntent(ACTION_NEXT, 15))
        builder.addAction(R.drawable.ic_close, "Cerrar", servicePendingIntent(ACTION_CLOSE, 16))
        try {
            val style = androidx.media.app.NotificationCompat.MediaStyle()
                .setShowActionsInCompactView(1, 3, 5)
            mediaSession?.let { style.setMediaSession(it.sessionCompatToken) }
            builder.setStyle(style)
        } catch (e: Throwable) { }
        return builder.build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                val nm = getSystemService(NotificationManager::class.java)
                if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(
                            CHANNEL_ID, "Reproducción", NotificationManager.IMPORTANCE_LOW
                        ).apply { setShowBadge(false) }
                    )
                }
            } catch (e: Throwable) { }
        }
    }

    private fun startForegroundNow() {
        try {
            ensureChannel()
            // Notificación inmediata (la completa si ya hay canción; si no,
            // la misma vista con textos genéricos) para cumplir el plazo
            // de Android de llamar startForeground() en ~5 segundos.
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Throwable) {
            // Si el sistema rechaza el primer plano, que al menos no tumbe
            // la app en este punto; Media3 intentará con su notificación.
            try {
                val openIntent = PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val fallback = NotificationCompat.Builder(this, CHANNEL_ID)
                    .setContentTitle("MkMusic")
                    .setContentText("Reproduciendo música")
                    .setSmallIcon(R.drawable.ic_note)
                    .setContentIntent(openIntent)
                    .setOngoing(true)
                    .build()
                startForeground(NOTIFICATION_ID, fallback)
            } catch (ignored: Throwable) { }
        }
    }

    companion object {
        const val DEFAULT_QUEUE = "Cola principal"
        const val ACTION_TOGGLE = "com.djdeozz.mkmusic.TOGGLE"
        const val ACTION_NEXT = "com.djdeozz.mkmusic.NEXT"
        const val ACTION_PREV = "com.djdeozz.mkmusic.PREV"
        const val ACTION_FAVORITE = "com.djdeozz.mkmusic.FAVORITE"
        const val ACTION_REWIND = "com.djdeozz.mkmusic.REWIND"
        const val ACTION_FORWARD = "com.djdeozz.mkmusic.FORWARD"
        const val ACTION_CLOSE = "com.djdeozz.mkmusic.CLOSE"
        const val NOTIFICATION_ID = 1001
        const val CHANNEL_ID = "mkmusic_playback"

        /** Sube cada vez que cambia un favorito (notificación o app). */
        @Volatile
        var favoriteVersion: Int = 0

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
