package com.djdeozz.mkmusic

import android.net.Uri

data class Song(
    val id: Long,
    var title: String,
    var artist: String,
    var album: String,
    val albumId: Long,
    val durationMs: Long,
    val path: String,
    val uri: Uri,
    val dateAdded: Long,
    val sizeBytes: Long,
    var genre: String = "",
    var year: Int = 0
) {
    // Calculados una sola vez: ordenar/agrupar miles de canciones no debe
    // recalcular minúsculas ni rutas en cada comparación (eso trababa el A10).
    val folder: String = run {
        val idx = path.lastIndexOf('/')
        if (idx > 0) path.substring(0, idx) else "/"
    }
    val folderName: String = folder.substringAfterLast('/').ifEmpty { folder }

    var titleLower: String = title.lowercase()
    var artistLower: String = artist.lowercase()
    var albumLower: String = album.lowercase()

    fun refreshLowercase() {
        titleLower = title.lowercase()
        artistLower = artist.lowercase()
        albumLower = album.lowercase()
    }
}

data class PlaylistInfo(val id: Long, var name: String, val songCount: Int = 0)

data class QueueInfo(
    val name: String,
    val songIds: List<Long>,
    val index: Int,
    val positionMs: Long
)

data class GroupInfo(
    val title: String,
    val subtitle: String,
    val songs: List<Song>,
    val iconRes: Int
)

object Prefs {
    const val FILE = "mkmusic_prefs"
    const val THEME = "theme" // system, light, dark
    const val ACCENT = "accent"
    const val KEEP_SCREEN = "keep_screen"
    const val RESUME = "resume"
    const val HIDE_SHORT = "hide_short"
    const val MIN_DURATION_SEC = "min_duration_sec"
    const val SORT = "sort"
    const val LAST_QUEUE = "last_queue"
    const val WIDGET_TITLE = "widget_title"
    const val WIDGET_ARTIST = "widget_artist"
    const val WIDGET_PLAYING = "widget_playing"
    const val SEEK_SECONDS = "seek_seconds" // adelantar/atrasar en notificación y reproductor
    const val PAUSE_NOISY = "pause_noisy" // pausa al desconectar audífonos
    const val DEFAULT_SPEED = "default_speed"
    const val EQ_BAND_COUNT = "eq_band_count" // 5, 10, 15 o 30
    const val SHOW_NEXT_NOTIF = "show_next_notif" // próximas canciones en la notificación
    const val OPEN_PLAYER_ON_TAP = "open_player_on_tap"
    const val COVER_STYLE = "cover_style" // completa / cuadrada

    fun seekSeconds(context: android.content.Context): Int =
        context.getSharedPreferences(FILE, android.content.Context.MODE_PRIVATE)
            .getInt(SEEK_SECONDS, 10).takeIf { it in listOf(5, 10, 15, 30) } ?: 10
}

fun formatDuration(ms: Long): String {
    if (ms <= 0) return "0:00"
    val totalSec = ms / 1000
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
    else String.format("%d:%02d", m, s)
}
