package com.djdeozz.mkmusic

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/** Base de datos local: listas, favoritos, estadísticas, colas y datos editados. */
class Db(context: Context) : SQLiteOpenHelper(context.applicationContext, "mkmusic.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE playlists(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL)")
        db.execSQL(
            "CREATE TABLE playlist_songs(playlist_id INTEGER NOT NULL, song_id INTEGER NOT NULL, " +
                "position INTEGER NOT NULL, PRIMARY KEY(playlist_id, song_id))"
        )
        db.execSQL("CREATE TABLE favorites(song_id INTEGER PRIMARY KEY)")
        db.execSQL(
            "CREATE TABLE stats(song_id INTEGER PRIMARY KEY, play_count INTEGER NOT NULL DEFAULT 0, " +
                "last_played INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL(
            "CREATE TABLE queues(name TEXT PRIMARY KEY, song_ids TEXT NOT NULL, " +
                "idx INTEGER NOT NULL DEFAULT 0, position_ms INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL(
            "CREATE TABLE overrides(song_id INTEGER PRIMARY KEY, title TEXT, artist TEXT, " +
                "album TEXT, genre TEXT, year INTEGER)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Versión 1: nada que migrar todavía.
    }

    // ---------- Listas ----------
    fun playlists(): List<PlaylistInfo> {
        val out = mutableListOf<PlaylistInfo>()
        readableDatabase.rawQuery(
            "SELECT p.id, p.name, COUNT(ps.song_id) FROM playlists p " +
                "LEFT JOIN playlist_songs ps ON ps.playlist_id = p.id GROUP BY p.id, p.name ORDER BY p.name COLLATE NOCASE",
            null
        ).use { c ->
            while (c.moveToNext()) out.add(PlaylistInfo(c.getLong(0), c.getString(1), c.getInt(2)))
        }
        return out
    }

    fun createPlaylist(name: String): Long {
        val v = ContentValues().apply { put("name", name) }
        return writableDatabase.insert("playlists", null, v)
    }

    fun renamePlaylist(id: Long, name: String) {
        val v = ContentValues().apply { put("name", name) }
        writableDatabase.update("playlists", v, "id=?", arrayOf(id.toString()))
    }

    fun deletePlaylist(id: Long) {
        writableDatabase.delete("playlist_songs", "playlist_id=?", arrayOf(id.toString()))
        writableDatabase.delete("playlists", "id=?", arrayOf(id.toString()))
    }

    fun playlistSongIds(id: Long): List<Long> {
        val out = mutableListOf<Long>()
        readableDatabase.rawQuery(
            "SELECT song_id FROM playlist_songs WHERE playlist_id=? ORDER BY position",
            arrayOf(id.toString())
        ).use { c -> while (c.moveToNext()) out.add(c.getLong(0)) }
        return out
    }

    fun addToPlaylist(playlistId: Long, songId: Long) {
        val pos = playlistSongIds(playlistId).size
        val v = ContentValues().apply {
            put("playlist_id", playlistId); put("song_id", songId); put("position", pos)
        }
        writableDatabase.insertWithOnConflict("playlist_songs", null, v, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun removeFromPlaylist(playlistId: Long, songId: Long) {
        writableDatabase.delete(
            "playlist_songs", "playlist_id=? AND song_id=?",
            arrayOf(playlistId.toString(), songId.toString())
        )
    }

    // ---------- Favoritos ----------
    fun isFavorite(songId: Long): Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM favorites WHERE song_id=?", arrayOf(songId.toString()))
            .use { return it.moveToFirst() }
    }

    fun setFavorite(songId: Long, fav: Boolean) {
        if (fav) {
            val v = ContentValues().apply { put("song_id", songId) }
            writableDatabase.insertWithOnConflict("favorites", null, v, SQLiteDatabase.CONFLICT_IGNORE)
        } else {
            writableDatabase.delete("favorites", "song_id=?", arrayOf(songId.toString()))
        }
    }

    fun favoriteIds(): Set<Long> {
        val out = mutableSetOf<Long>()
        readableDatabase.rawQuery("SELECT song_id FROM favorites", null)
            .use { c -> while (c.moveToNext()) out.add(c.getLong(0)) }
        return out
    }

    // ---------- Estadísticas ----------
    fun recordPlay(songId: Long) {
        // Sin UPSERT para compatibilidad con SQLite viejo (Android 9).
        val v = ContentValues().apply {
            put("song_id", songId); put("play_count", 0); put("last_played", 0L)
        }
        writableDatabase.insertWithOnConflict("stats", null, v, SQLiteDatabase.CONFLICT_IGNORE)
        writableDatabase.execSQL(
            "UPDATE stats SET play_count = play_count + 1, last_played = ? WHERE song_id = ?",
            arrayOf<Any>(System.currentTimeMillis(), songId)
        )
    }

    /** songId -> (veces reproducida, última vez en ms) */
    fun stats(): Map<Long, Pair<Int, Long>> {
        val out = mutableMapOf<Long, Pair<Int, Long>>()
        readableDatabase.rawQuery("SELECT song_id, play_count, last_played FROM stats", null)
            .use { c -> while (c.moveToNext()) out[c.getLong(0)] = Pair(c.getInt(1), c.getLong(2)) }
        return out
    }

    // ---------- Colas múltiples ----------
    fun saveQueue(name: String, songIds: List<Long>, index: Int, positionMs: Long) {
        val arr = JSONArray()
        songIds.forEach { arr.put(it) }
        val v = ContentValues().apply {
            put("name", name); put("song_ids", arr.toString())
            put("idx", index); put("position_ms", positionMs)
        }
        writableDatabase.insertWithOnConflict("queues", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun queues(): List<QueueInfo> {
        val out = mutableListOf<QueueInfo>()
        readableDatabase.rawQuery("SELECT name, song_ids, idx, position_ms FROM queues ORDER BY name COLLATE NOCASE", null)
            .use { c ->
                while (c.moveToNext()) {
                    try {
                        val arr = JSONArray(c.getString(1) ?: "[]")
                        val ids = mutableListOf<Long>()
                        for (i in 0 until arr.length()) ids.add(arr.getLong(i))
                        out.add(QueueInfo(c.getString(0) ?: "", ids, c.getInt(2), c.getLong(3)))
                    } catch (e: Exception) {
                        // Cola corrupta: se ignora, no debe tumbar el arranque.
                    }
                }
            }
        return out
    }

    fun deleteQueue(name: String) {
        writableDatabase.delete("queues", "name=?", arrayOf(name))
    }

    // ---------- Datos editados (override local, no toca el archivo) ----------
    fun saveOverride(song: Song) {
        val v = ContentValues().apply {
            put("song_id", song.id); put("title", song.title); put("artist", song.artist)
            put("album", song.album); put("genre", song.genre); put("year", song.year)
        }
        writableDatabase.insertWithOnConflict("overrides", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun overrides(): Map<Long, Song> {
        // Devuelve canciones "plantilla" solo con los campos editados; Library los aplica.
        val out = mutableMapOf<Long, Song>()
        readableDatabase.rawQuery("SELECT song_id, title, artist, album, genre, year FROM overrides", null)
            .use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    out[id] = Song(
                        id = id,
                        title = c.getString(1) ?: "",
                        artist = c.getString(2) ?: "",
                        album = c.getString(3) ?: "",
                        albumId = 0, durationMs = 0, path = "",
                        uri = android.net.Uri.EMPTY, dateAdded = 0, sizeBytes = 0,
                        genre = c.getString(4) ?: "",
                        year = if (c.isNull(5)) 0 else c.getInt(5)
                    )
                }
            }
        return out
    }

    // ---------- Respaldo JSON ----------
    fun exportJson(): String {
        val root = JSONObject()
        val pls = JSONArray()
        for (p in playlists()) {
            val o = JSONObject()
            o.put("name", p.name)
            val ids = JSONArray(); playlistSongIds(p.id).forEach { ids.put(it) }
            o.put("songIds", ids)
            pls.put(o)
        }
        root.put("playlists", pls)
        val favs = JSONArray(); favoriteIds().forEach { favs.put(it) }
        root.put("favorites", favs)
        val qs = JSONArray()
        for (q in queues()) {
            val o = JSONObject()
            o.put("name", q.name)
            val ids = JSONArray(); q.songIds.forEach { ids.put(it) }
            o.put("songIds", ids); o.put("index", q.index); o.put("positionMs", q.positionMs)
            qs.put(o)
        }
        root.put("queues", qs)
        val st = JSONArray()
        for ((id, pair) in stats()) {
            val o = JSONObject()
            o.put("songId", id); o.put("playCount", pair.first); o.put("lastPlayed", pair.second)
            st.put(o)
        }
        root.put("stats", st)
        root.put("app", "MkMusic")
        root.put("version", 1)
        return root.toString(2)
    }

    fun importJson(text: String) {
        val root = JSONObject(text)
        val pls = root.optJSONArray("playlists") ?: JSONArray()
        for (i in 0 until pls.length()) {
            val o = pls.getJSONObject(i)
            val pid = createPlaylist(o.optString("name", "Lista importada"))
            val ids = o.optJSONArray("songIds") ?: JSONArray()
            for (j in 0 until ids.length()) addToPlaylist(pid, ids.getLong(j))
        }
        val favs = root.optJSONArray("favorites") ?: JSONArray()
        for (i in 0 until favs.length()) setFavorite(favs.getLong(i), true)
        val qs = root.optJSONArray("queues") ?: JSONArray()
        for (i in 0 until qs.length()) {
            val o = qs.getJSONObject(i)
            val ids = mutableListOf<Long>()
            val arr = o.optJSONArray("songIds") ?: JSONArray()
            for (j in 0 until arr.length()) ids.add(arr.getLong(j))
            saveQueue(o.optString("name", "Cola"), ids, o.optInt("index", 0), o.optLong("positionMs", 0))
        }
        val st = root.optJSONArray("stats") ?: JSONArray()
        for (i in 0 until st.length()) {
            val o = st.getJSONObject(i)
            val v = ContentValues().apply {
                put("song_id", o.getLong("songId"))
                put("play_count", o.optInt("playCount", 0))
                put("last_played", o.optLong("lastPlayed", 0))
            }
            writableDatabase.insertWithOnConflict("stats", null, v, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }
}
