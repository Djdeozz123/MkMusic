package com.djdeozz.mkmusic

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

/** Carga de carátulas ligera con caché, pensado para teléfonos de gama baja. */
object CoverLoader {
    private val cache = LruCache<Long, Bitmap>(64)
    private val executor = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    fun load(imageView: ImageView, albumId: Long) {
        imageView.setImageResource(R.drawable.cover_placeholder)
        if (albumId <= 0) return
        cache.get(albumId)?.let {
            imageView.setImageBitmap(it)
            return
        }
        imageView.tag = albumId
        executor.execute {
            val bmp = try {
                if (Build.VERSION.SDK_INT >= 29) {
                    imageView.context.contentResolver.loadThumbnail(
                        Library.albumArtUri(albumId), Size(200, 200), null
                    )
                } else {
                    imageView.context.contentResolver
                        .openInputStream(Library.albumArtUri(albumId))?.use {
                            BitmapFactory.decodeStream(it)
                        }
                }
            } catch (e: Exception) {
                null
            }
            if (bmp != null) {
                cache.put(albumId, bmp)
                main.post {
                    if (imageView.tag == albumId) imageView.setImageBitmap(bmp)
                }
            }
        }
    }
}

class SongAdapter(
    private var songs: List<Song>,
    private val onClick: (Song, Int) -> Unit,
    private val onLongClick: (Song) -> Unit
) : RecyclerView.Adapter<SongAdapter.Holder>() {

    fun submit(newSongs: List<Song>) {
        songs = newSongs
        notifyDataSetChanged()
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val cover: ImageView = view.findViewById(R.id.ivCover)
        val title: TextView = view.findViewById(R.id.tvSongTitle)
        val artist: TextView = view.findViewById(R.id.tvSongArtist)
        val duration: TextView = view.findViewById(R.id.tvDuration)
        val more: ImageButton = view.findViewById(R.id.btnMore)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_song, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = songs.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val song = songs[position]
        holder.title.text = song.title
        holder.artist.text = "${song.artist} • ${song.album}"
        holder.duration.text = formatDuration(song.durationMs)
        CoverLoader.load(holder.cover, song.albumId)
        holder.itemView.setOnClickListener { onClick(song, holder.bindingAdapterPosition) }
        holder.itemView.setOnLongClickListener {
            onLongClick(song); true
        }
        holder.more.setOnClickListener { onLongClick(song) }
    }
}

class GroupAdapter(
    private var groups: List<GroupInfo>,
    private val onClick: (GroupInfo) -> Unit,
    private val onLongClick: (GroupInfo) -> Unit
) : RecyclerView.Adapter<GroupAdapter.Holder>() {

    fun submit(newGroups: List<GroupInfo>) {
        groups = newGroups
        notifyDataSetChanged()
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
            holder.icon.setImageResource(group.iconRes)
        }
        holder.itemView.setOnClickListener { onClick(group) }
        holder.itemView.setOnLongClickListener {
            onLongClick(group); true
        }
    }
}
