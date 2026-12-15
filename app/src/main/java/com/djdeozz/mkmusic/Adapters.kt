package com.djdeozz.mkmusic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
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
import androidx.core.content.ContextCompat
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
    // Color medio de cada portada (calculado en segundo plano, una vez):
    // sirve de fondo acorde cuando la imagen no es cuadrada y se muestra
    // completa con fitCenter, sin zoom ni recorte feo.
    private val colorCache = HashMap<String, Int>()

    // Canciones sin ninguna portada: no reintentar la lectura en cada
    // reciclaje de fila (eso costaría fluidez en listas largas).
    private val noArt = HashSet<String>()

    /**
     * Portada DE ESTA CANCIÓN (listas, mini, reproductor, notificación).
     *
     * Corrección 1.4 — thumbnails cruzados: antes las listas pedían la
     * carátula POR ÁLBUM (clave albumId) y el reproductor prefería el arte
     * del álbum sobre la imagen incrustada. Muchas canciones descargadas
     * comparten el mismo "álbum" en MediaStore (sin álbum, "Unknown" o el
     * mismo nombre), así que todas mostraban el thumbnail de OTRA canción
     * de ese grupo. Ahora la clave es por canción (id) y se lee PRIMERO la
     * imagen incrustada en el propio archivo —el thumbnail real de esa
     * canción— y solo si no tiene se cae al arte del álbum.
     */
    fun loadSong(imageView: ImageView, song: Song, targetPx: Int = BIG_PX) {
        request(imageView, "s${song.id}/$targetPx", tintBackground = true) { ctx ->
            decodeEmbeddedArt(ctx, song, targetPx)
                ?: if (song.albumId > 0) decodeAlbumArt(ctx, song.albumId, targetPx) else null
        }
    }

    /** Bitmap de la canción actual para la notificación (miniatura reducida). */
    fun loadBitmap(song: Song, targetPx: Int, context: Context, onReady: (Bitmap?) -> Unit) {
        val key = "s${song.id}/$targetPx"
        cache.get(key)?.let { onReady(it); return }
        synchronized(noArt) { if (key in noArt) { onReady(null); return } }
        val appContext = context.applicationContext
        executor.execute {
            val bmp = try {
                decodeEmbeddedArt(appContext, song, targetPx)
                    ?: if (song.albumId > 0) decodeAlbumArt(appContext, song.albumId, targetPx) else null
            } catch (e: Throwable) { null }
            if (bmp != null) cache.put(key, bmp)
            else { synchronized(noArt) { if (noArt.size > 2000) noArt.clear(); noArt.add(key) } }
            main.post { onReady(bmp) }
        }
    }

    private fun showPlaceholder(imageView: ImageView, key: String) {
        if (imageView.tag == key) return
        imageView.tag = key
        imageView.setBackgroundResource(R.drawable.bg_cover_round)
        imageView.setImageResource(R.drawable.cover_placeholder)
    }

    private fun request(
        imageView: ImageView,
        key: String,
        tintBackground: Boolean,
        decode: (Context) -> Bitmap?
    ) {
        if (imageView.tag == key) return // ya muestra (o ya pidió) esta carátula
        imageView.tag = key
        synchronized(noArt) {
            if (key in noArt) {
                imageView.setBackgroundResource(R.drawable.bg_cover_round)
                imageView.setImageResource(R.drawable.cover_placeholder)
                return
            }
        }
        cache.get(key)?.let {
            imageView.setImageBitmap(it)
            if (tintBackground) colorCache[key]?.let { c -> imageView.setBackgroundColor(c) }
            return
        }
        imageView.setBackgroundResource(R.drawable.bg_cover_round)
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
            else { synchronized(noArt) { if (noArt.size > 2000) noArt.clear(); noArt.add(key) } }
            val avgColor = if (bmp != null && tintBackground) averageColor(bmp) else null
            if (avgColor != null) synchronized(colorCache) {
                if (colorCache.size > 600) colorCache.clear()
                colorCache[key] = avgColor
            }
            val targets: List<WeakReference<ImageView>>
            synchronized(waiting) {
                targets = waiting.remove(key) ?: emptyList()
            }
            if (bmp != null && targets.isNotEmpty()) {
                main.post {
                    for (ref in targets) {
                        val view = ref.get() ?: continue
                        if (view.tag == key) {
                            view.setImageBitmap(bmp)
                            if (avgColor != null) view.setBackgroundColor(avgColor)
                        }
                    }
                }
            }
        }
    }

    /**
     * Color medio oscurecido de la portada, para el fondo detrás de la
     * imagen completa (fitCenter). Se calcula en el hilo de carga reduciendo
     * a 1x1: barato y una sola vez por portada.
     */
    private fun averageColor(bmp: Bitmap): Int? {
        return try {
            val tiny = Bitmap.createScaledBitmap(bmp, 1, 1, true)
            val px = tiny.getPixel(0, 0)
            if (tiny !== bmp) tiny.recycle()
            // Oscurecer un poco para que se vea como fondo, no como bloque.
            Color.rgb(
                (Color.red(px) * 0.72f).toInt(),
                (Color.green(px) * 0.72f).toInt(),
                (Color.blue(px) * 0.72f).toInt()
            )
        } catch (e: Throwable) {
            null
        }
    }

    private fun decodeAlbumArt(context: Context, albumId: Long, targetPx: Int): Bitmap? {
        val uri = Library.albumArtUri(albumId)
        return try {
            // Decodificar el arte original desde el stream en dos pasadas
            // (límites + muestreo) en TODAS las versiones: loadThumbnail()
            // recorta a cuadrado y por eso los thumbnails se veían con zoom.
            // Así se conserva la relación de aspecto real de la imagen.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                // Respaldo: miniatura del sistema si el stream no dio imagen.
                return if (Build.VERSION.SDK_INT >= 29) {
                    try {
                        context.contentResolver.loadThumbnail(uri, Size(targetPx, targetPx), null)
                    } catch (e: Throwable) {
                        null
                    }
                } else null
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleFor(bounds.outWidth, bounds.outHeight, targetPx)
                inPreferredConfig =
                    if (targetPx >= 512) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
            }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
        } catch (e: Throwable) {
            null
        }
    }

    private fun sampleFor(width: Int, height: Int, targetPx: Int): Int {
        // Muestreo según el lado mayor: una imagen 16:9 se reduce igual de
        // bien que una cuadrada, sin cargar píxeles de más en el A10.
        val longest = maxOf(width, height)
        var sample = 1
        while (longest / (sample * 2) >= targetPx) {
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
            inPreferredConfig =
                if (targetPx >= 512) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }
}

class SongAdapter(
    private val onClick: (Song, Int) -> Unit,
    private val onLongClick: (Song) -> Unit,
    // Posición exacta de la fila (la cola puede tener la misma canción
    // repetida; quitar por objeto quitaría la primera, no la tocada).
    private val onLongClickIndex: ((Song, Int) -> Unit)? = null,
    stableIds: Boolean = true
) : RecyclerView.Adapter<SongAdapter.Holder>() {

    private var songs: List<Song> = emptyList()
    private var currentSongId: Long = -1L
    // La fila que suena se marca por posición cuando se conoce (cola con
    // repetidas); -1 = marcar por id de canción (listas normales).
    private var currentPosition: Int = -1

    init {
        setHasStableIds(stableIds)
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
        if (id == currentSongId && currentPosition < 0) return
        val oldIndex = if (currentPosition >= 0) currentPosition
            else songs.indexOfFirst { it.id == currentSongId }
        currentSongId = id
        currentPosition = -1
        val newIndex = songs.indexOfFirst { it.id == id }
        if (oldIndex >= 0) notifyItemChanged(oldIndex)
        if (newIndex >= 0) notifyItemChanged(newIndex)
    }

    /** Resalta una fila exacta (vista de cola: la primera es la que suena). */
    fun setCurrentPosition(position: Int) {
        if (position == currentPosition) return
        val old = currentPosition
        currentPosition = position
        if (old >= 0) notifyItemChanged(old)
        if (position >= 0) notifyItemChanged(position)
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
        val isCurrent = if (currentPosition >= 0) position == currentPosition
            else song.id == currentSongId
        holder.title.text = song.title
        holder.artist.text = if (song.album.isEmpty()) song.artist else "${song.artist} • ${song.album}"
        holder.duration.text = formatDuration(song.durationMs)
        holder.playingBar.visibility = if (isCurrent) View.VISIBLE else View.INVISIBLE
        // Estado activo con el tema de color elegido: fondo suave de la
        // paleta, título en color principal y punto en secundario.
        val ctx = holder.itemView.context
        if (isCurrent) {
            holder.itemView.background = UiTheme.softPill(ctx, 14f)
            holder.title.setTextColor(UiTheme.primary(ctx))
            holder.playingBar.background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(UiTheme.secondary(ctx))
            }
        } else {
            holder.itemView.setBackgroundResource(R.drawable.bg_row)
            holder.title.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
        }
        CoverLoader.loadSong(holder.cover, song, CoverLoader.THUMB_PX)
        holder.itemView.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onClick(song, pos)
        }
        holder.itemView.setOnLongClickListener {
            val pos = holder.bindingAdapterPosition
            if (onLongClickIndex != null && pos != RecyclerView.NO_POSITION) {
                onLongClickIndex.invoke(song, pos)
            } else {
                onLongClick(song)
            }
            true
        }
        holder.more.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (onLongClickIndex != null && pos != RecyclerView.NO_POSITION) {
                onLongClickIndex.invoke(song, pos)
            } else {
                onLongClick(song)
            }
        }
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
        if (first != null) {
            CoverLoader.loadSong(holder.icon, first, CoverLoader.THUMB_PX)
        } else {
            holder.icon.tag = "icon${group.iconRes}"
            holder.icon.setBackgroundResource(R.drawable.bg_cover_round)
            holder.icon.setImageResource(group.iconRes)
        }
        holder.itemView.setOnClickListener { onClick(group) }
        holder.itemView.setOnLongClickListener {
            onLongClick(group); true
        }
    }
}
