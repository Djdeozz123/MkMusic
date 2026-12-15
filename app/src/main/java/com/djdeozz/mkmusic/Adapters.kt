package com.djdeozz.mkmusic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

/**
 * Carga de carátulas ligera, pensada para teléfonos de gama baja (Galaxy A10):
 * - Caché acotada por BYTES (~6 MB), no por número de imágenes.
 * - Miniaturas decodificadas al tamaño de la vista (nunca a tamaño completo).
 * - Peticiones duplicadas de la misma carátula se fusionan en una sola.
 * - Si una vista ya muestra esa carátula, no se toca (sin parpadeos en cada tick).
 * - Respaldo: si el álbum no tiene arte en MediaStore, se lee la portada
 *   incrustada (thumbnail) del propio archivo de audio.
 */
object CoverLoader {
    const val THUMB_PX = 144   // listas y mini reproductor (~56dp)
    const val BIG_PX = 720     // pantalla del reproductor

    private const val CACHE_KB = 6 * 1024

    private val cache = object : LruCache<String, Bitmap>(CACHE_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.byteCount / 1024).coerceAtLeast(1)
    }
    private val executor = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val waiting = HashMap<String, MutableList<WeakReference<ImageView>>>()

    /** Carátula por álbum (listas). */
    fun load(imageView: ImageView, albumId: Long, targetPx: Int = THUMB_PX) {
        if (albumId <= 0) {
            showPlaceholder(imageView, "none")
            return
        }
        request(imageView, "a$albumId/$targetPx") { ctx ->
            decodeAlbumArt(ctx, albumId, targetPx)
        }
    }

    /** Portada de la canción que suena: arte del álbum o thumbnail incrustado. */
    fun loadSong(imageView: ImageView, song: Song, targetPx: Int = BIG_PX) {
        request(imageView, "s${song.id}/$targetPx") { ctx ->
            (if (song.albumId > 0) decodeAlbumArt(ctx, song.albumId, targetPx) else null)
                ?: decodeEmbeddedArt(ctx, song, targetPx)
        }
    }

    private fun showPlaceholder(imageView: ImageView, key: String) {
        if (imageView.tag == key) return
        imageView.tag = key
        imageView.setImageResource(R.drawable.cover_placeholder)
    }

    private fun request(imageView: ImageView, key: String, decode: (Context) -> Bitmap?) {
        if (imageView.tag == key) return // ya muestra (o ya pidió) esta carátula
        imageView.tag = key
        cache.get(key)?.let {
            imageView.setImageBitmap(it)
            return
        }
        imageView.setImageResource(R.drawable.cover_placeholder)
        val appContext = imageView.context.applicationContext
        synchronized(waiting) {
            val list = waiting[key]
            if (list != null) {
                list.add(WeakReference(imageView))
                return
            }
            waiting[key] = mutableListOf(WeakReference(imageView))
        }
        executor.execute {
            val bmp = try {
                decode(appContext)
            } catch (e: Throwable) {
                // Incluye OutOfMemoryError: una portada gigante jamás debe
                // tumbar la app; se muestra el placeholder y ya.
                null
            }
            if (bmp != null) cache.put(key, bmp)
            val targets: List<WeakReference<ImageView>>
            synchronized(waiting) {
                targets = waiting.remove(key) ?: emptyList()
            }
            if (bmp != null && targets.isNotEmpty()) {
                main.post {
                    for (ref in targets) {
                        val view = ref.get() ?: continue
                        if (view.tag == key) view.setImageBitmap(bmp)
                    }
                }
            }
        }
    }

    private fun decodeAlbumArt(context: Context, albumId: Long, targetPx: Int): Bitmap? {
        val uri = Library.albumArtUri(albumId)
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                context.contentResolver.loadThumbnail(uri, Size(targetPx, targetPx), null)
            } else {
                // Android 9: decodificar desde el stream en dos pasadas
                // (límites + muestreo). Antes se hacía readBytes() completo:
                // una portada de varios MB entraba entera a memoria y podía
                // matar la app en un A10.
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, bounds)
                }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sampleFor(bounds.outWidth, bounds.outHeight, targetPx)
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, opts)
                }
            }
        } catch (e: Throwable) {
            null
        }
    }

    private fun sampleFor(width: Int, height: Int, targetPx: Int): Int {
        var sample = 1
        while (width / (sample * 2) >= targetPx && height / (sample * 2) >= targetPx) {
            sample *= 2
        }
        return sample
    }

    private fun decodeEmbeddedArt(context: Context, song: Song, targetPx: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, song.uri)
            val bytes = retriever.embeddedPicture ?: return null
            // Portadas incrustadas absurdamente grandes se ignoran: no vale
            // la pena arriesgar un OOM por una imagen.
            if (bytes.size > 6 * 1024 * 1024) return null
            decodeSampled(bytes, targetPx)
        } catch (e: Throwable) {
            null
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                // ignorar
            }
        }
    }

    /** Decodifica reduciendo con inSampleSize para no cargar la imagen completa. */
    private fun decodeSampled(bytes: ByteArray, targetPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = sampleFor(bounds.outWidth, bounds.outHeight, targetPx)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }
}

class SongAdapter(
    private val onClick: (Song, Int) -> Unit,
    private val onLongClick: (Song) -> Unit
) : RecyclerView.Adapter<SongAdapter.Holder>() {

    private var songs: List<Song> = emptyList()
    private var currentSongId: Long = -1L

    init {
        setHasStableIds(true)
    }

    fun submit(newSongs: List<Song>) {
        val old = songs
        if (old === newSongs) return
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = old.size
            override fun getNewListSize() = newSongs.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int) =
                old[oldPos].id == newSongs[newPos].id

            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean {
                val a = old[oldPos]
                val b = newSongs[newPos]
                return a.title == b.title && a.artist == b.artist &&
                    a.album == b.album && a.albumId == b.albumId &&
                    a.durationMs == b.durationMs
            }
        })
        songs = newSongs
        diff.dispatchUpdatesTo(this)
    }

    /** Resalta la canción que está sonando, actualizando solo 2 filas. */
    fun setCurrentSongId(id: Long) {
        if (id == currentSongId) return
        val oldIndex = songs.indexOfFirst { it.id == currentSongId }
        currentSongId = id
        val newIndex = songs.indexOfFirst { it.id == id }
        if (oldIndex >= 0) notifyItemChanged(oldIndex)
        if (newIndex >= 0) notifyItemChanged(newIndex)
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val cover: ImageView = view.findViewById(R.id.ivCover)
        val title: TextView = view.findViewById(R.id.tvSongTitle)
        val artist: TextView = view.findViewById(R.id.tvSongArtist)
        val duration: TextView = view.findViewById(R.id.tvDuration)
        val more: ImageButton = view.findViewById(R.id.btnMore)
        val playingBar: View = view.findViewById(R.id.playingBar)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_song, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = songs.size

    override fun getItemId(position: Int): Long = songs[position].id

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val song = songs[position]
        holder.title.text = song.title
        holder.artist.text = if (song.album.isEmpty()) song.artist else "${song.artist} • ${song.album}"
        holder.duration.text = formatDuration(song.durationMs)
        holder.playingBar.visibility = if (song.id == currentSongId) View.VISIBLE else View.INVISIBLE
        CoverLoader.load(holder.cover, song.albumId)
        holder.itemView.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onClick(song, pos)
        }
        holder.itemView.setOnLongClickListener {
            onLongClick(song); true
        }
        holder.more.setOnClickListener { onLongClick(song) }
    }
}

class GroupAdapter(
    private val onClick: (GroupInfo) -> Unit,
    private val onLongClick: (GroupInfo) -> Unit
) : RecyclerView.Adapter<GroupAdapter.Holder>() {

    private var groups: List<GroupInfo> = emptyList()

    fun submit(newGroups: List<GroupInfo>) {
        val old = groups
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = old.size
            override fun getNewListSize() = newGroups.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int) =
                old[oldPos].title == newGroups[newPos].title

            override fun areContentsTheSame(oldPos: Int, newPos: Int) =
                old[oldPos].subtitle == newGroups[newPos].subtitle &&
                    old[oldPos].songs.size == newGroups[newPos].songs.size
        })
        groups = newGroups
        diff.dispatchUpdatesTo(this)
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val icon: ImageView = view.findViewById(R.id.ivGroupIcon)
        val title: TextView = view.findViewById(R.id.tvGroupTitle)
        val sub: TextView = view.findViewById(R.id.tvGroupSub)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_group, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = groups.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val group = groups[position]
        holder.title.text = group.title
        holder.sub.text = group.subtitle
        val first = group.songs.firstOrNull()
        if (first != null && first.albumId > 0) {
            CoverLoader.load(holder.icon, first.albumId)
        } else {
            holder.icon.tag = "icon${group.iconRes}"
            holder.icon.setImageResource(group.iconRes)
        }
        holder.itemView.setOnClickListener { onClick(group) }
        holder.itemView.setOnLongClickListener {
            onLongClick(group); true
        }
    }
}
