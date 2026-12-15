package com.djdeozz.mkmusic

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.File

object Library {

    fun albumArtUri(albumId: Long): Uri =
        ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), albumId)

    fun loadSongs(context: Context, db: Db): List<Song> {
        val prefs = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        val hideShort = prefs.getBoolean(Prefs.HIDE_SHORT, true)
        val minSec = prefs.getInt(Prefs.MIN_DURATION_SEC, 0)
        val minMs = maxOf(if (hideShort) 30_000L else 0L, minSec * 1000L)

        val collection = if (Build.VERSION.SDK_INT >= 29) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.YEAR
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val songs = mutableListOf<Song>()
        try {
            context.contentResolver.query(collection, projection, selection, null, null)?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val albumIdCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val dataCol = c.getColumnIndex(MediaStore.Audio.Media.DATA)
                val dateCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val yearCol = c.getColumnIndex(MediaStore.Audio.Media.YEAR)
                while (c.moveToNext()) {
                    val duration = c.getLong(durCol)
                    if (duration in 1 until minMs) continue
                    val id = c.getLong(idCol)
                    val path = if (dataCol >= 0) c.getString(dataCol) ?: "" else ""
                    songs.add(
                        Song(
                            id = id,
                            title = c.getString(titleCol) ?: "Sin título",
                            artist = clean(c.getString(artistCol), "Artista desconocido"),
                            album = clean(c.getString(albumCol), "Álbum desconocido"),
                            albumId = c.getLong(albumIdCol),
                            durationMs = duration,
                            path = path,
                            uri = ContentUris.withAppendedId(collection, id),
                            dateAdded = c.getLong(dateCol),
                            sizeBytes = c.getLong(sizeCol),
                            year = if (yearCol >= 0 && !c.isNull(yearCol)) c.getInt(yearCol) else 0
                        )
                    )
                }
            }
        } catch (e: Exception) {
            // Sin permiso o MediaStore vacío: se devuelve lo que haya.
        }
        // Aplicar datos editados por el usuario (override local).
        val overrides = try { db.overrides() } catch (e: Exception) { emptyMap() }
        for (s in songs) {
            val o = overrides[s.id] ?: continue
            if (o.title.isNotEmpty()) s.title = o.title
            if (o.artist.isNotEmpty()) s.artist = o.artist
            if (o.album.isNotEmpty()) s.album = o.album
            if (o.genre.isNotEmpty()) s.genre = o.genre
            if (o.year != 0) s.year = o.year
        }
        for (s in songs) s.refreshLowercase()
        return songs
    }

    private fun clean(value: String?, fallback: String): String {
        val v = value?.trim().orEmpty()
        return if (v.isEmpty() || v.equals("<unknown>", ignoreCase = true)) fallback else v
    }

    fun sortSongs(songs: List<Song>, sortKey: String): List<Song> = when (sortKey) {
        "artist" -> songs.sortedWith(compareBy({ it.artistLower }, { it.titleLower }))
        "date" -> songs.sortedByDescending { it.dateAdded }
        "duration" -> songs.sortedByDescending { it.durationMs }
        else -> songs.sortedBy { it.titleLower }
    }

    fun albums(songs: List<Song>): List<GroupInfo> =
        songs.groupBy { it.album }
            .map { (album, list) ->
                GroupInfo(album, "${list.first().artist} • ${list.size} canciones",
                    list.sortedBy { it.titleLower }, R.drawable.ic_album)
            }
            .sortedBy { it.title.lowercase() }

    fun artists(songs: List<Song>): List<GroupInfo> =
        songs.groupBy { it.artist }
            .map { (artist, list) ->
                GroupInfo(artist, "${list.size} canciones",
                    list.sortedWith(compareBy({ it.albumLower }, { it.titleLower })),
                    R.drawable.ic_person)
            }
            .sortedBy { it.title.lowercase() }

    fun folders(songs: List<Song>): List<GroupInfo> =
        songs.groupBy { it.folder }
            .map { (folder, list) ->
                GroupInfo(list.first().folderName, "$folder • ${list.size} canciones",
                    list.sortedBy { it.titleLower }, R.drawable.ic_folder)
            }
            .sortedBy { it.title.lowercase() }

    /** Listas inteligentes calculadas al momento. */
    fun smartPlaylists(songs: List<Song>, db: Db): List<GroupInfo> {
        val byId = songs.associateBy { it.id }
        val stats = db.stats()
        val favIds = db.favoriteIds()
        val now = System.currentTimeMillis()
        val thirtyDays = 30L * 24 * 60 * 60 * 1000

        val favoritos = songs.filter { it.id in favIds }.sortedBy { it.titleLower }
        val masEscuchadas = songs.filter { (stats[it.id]?.first ?: 0) > 0 }
            .sortedByDescending { stats[it.id]?.first ?: 0 }
        val recientes = songs.sortedByDescending { it.dateAdded }.take(100)
        val historial = songs.filter { (stats[it.id]?.second ?: 0L) > 0 }
            .sortedByDescending { stats[it.id]?.second ?: 0L }
        val olvidadas = songs.filter {
            val last = stats[it.id]?.second ?: 0L
            last == 0L || now - last > thirtyDays
        }.sortedBy { it.titleLower }
        val duplicadas = duplicates(songs)

        // byId queda disponible para futuras listas por id; se usa para validar favoritos.
        val favoritosValidos = favoritos.filter { byId.containsKey(it.id) }
        return listOf(
            GroupInfo("❤ Favoritos", "${favoritosValidos.size} canciones", favoritosValidos, R.drawable.ic_favorite),
            GroupInfo("🔥 Más escuchadas", "${masEscuchadas.size} canciones", masEscuchadas, R.drawable.ic_playlist),
            GroupInfo("🆕 Recientes", "Agregadas hace poco", recientes, R.drawable.ic_playlist),
            GroupInfo("🕘 Historial", "${historial.size} canciones", historial, R.drawable.ic_timer),
            GroupInfo("💤 Olvidadas", "Sin escuchar en 30+ días", olvidadas, R.drawable.ic_playlist),
            GroupInfo("👯 Posibles duplicadas", "${duplicadas.size} canciones", duplicadas, R.drawable.ic_playlist)
        ).filter { it.songs.isNotEmpty() || it.title.contains("Favoritos") }
    }

    fun duplicates(songs: List<Song>): List<Song> {
        val result = mutableListOf<Song>()
        val byTitleArtist = songs.groupBy { it.titleLower.trim() + "|" + it.artistLower.trim() }
        for ((_, group) in byTitleArtist) if (group.size > 1) result.addAll(group)
        val seen = result.map { it.id }.toMutableSet()
        val byDurSize = songs.filter { it.durationMs > 0 && it.sizeBytes > 0 }
            .groupBy { it.durationMs / 1000 to it.sizeBytes }
        for ((_, group) in byDurSize) {
            if (group.size > 1) for (s in group) if (seen.add(s.id)) result.add(s)
        }
        return result.sortedBy { it.titleLower }
    }

    /** Busca letra .lrc o .txt junto al archivo de audio. */
    fun lyricsFile(song: Song): File? {
        if (song.path.isEmpty()) return null
        val base = song.path.substringBeforeLast('.')
        val lrc = File("$base.lrc")
        if (lrc.exists()) return lrc
        val txt = File("$base.txt")
        if (txt.exists()) return txt
        return null
    }
}

object Lyrics {
    data class Line(val timeMs: Long, val text: String)

    fun parse(file: File): List<Line> {
        val lines = mutableListOf<Line>()
        val regex = Regex("""\[(\d+):(\d+)(?:[.:](\d+))?]""")
        try {
            file.readLines().forEach { raw ->
                val matches = regex.findAll(raw).toList()
                val text = raw.replace(regex, "").trim()
                if (matches.isEmpty()) {
                    if (text.isNotEmpty()) lines.add(Line(-1, text))
                } else {
                    for (m in matches) {
                        val min = m.groupValues[1].toLongOrNull() ?: 0
                        val sec = m.groupValues[2].toLongOrNull() ?: 0
                        val fracRaw = m.groupValues[3]
                        val frac = when (fracRaw.length) {
                            0 -> 0L
                            1 -> (fracRaw.toLongOrNull() ?: 0) * 100
                            2 -> (fracRaw.toLongOrNull() ?: 0) * 10
                            else -> (fracRaw.take(3).toLongOrNull() ?: 0)
                        }
                        lines.add(Line(min * 60_000 + sec * 1000 + frac, text))
                    }
                }
            }
        } catch (e: Exception) {
            return emptyList()
        }
        return lines.sortedBy { if (it.timeMs < 0) Long.MAX_VALUE else it.timeMs }
    }
}
