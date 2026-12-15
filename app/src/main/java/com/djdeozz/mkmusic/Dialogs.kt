package com.djdeozz.mkmusic

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.provider.MediaStore
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File

object Dialogs {

    fun showEqualizer(context: Context) {
      try {
        showEqualizerInternal(context)
      } catch (e: Throwable) {
        Toast.makeText(context, "El ecualizador no está disponible en este teléfono", Toast.LENGTH_LONG).show()
      }
    }

    private fun showEqualizerInternal(context: Context) {
        val service = PlaybackService.instance
        if (service == null || service.player.audioSessionId == 0) {
            Toast.makeText(context, "Reproduce una canción primero para usar el ecualizador", Toast.LENGTH_LONG).show()
            return
        }
        EqManager.attach(context, service.player.audioSessionId)
        val route = EqManager.routeLabel(EqManager.routeKey(context))

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        container.addView(TextView(context).apply {
            text = "Salida: $route (cada salida guarda su propio ajuste)"
        })

        val presetNames = EqManager.presets.keys.toList()
        val sliders = mutableListOf<SeekBar>()
        val (minMb, maxMb) = EqManager.bandRange()
        val range = (maxMb - minMb).coerceAtLeast(1)

        fun refreshSliders() {
            for (i in sliders.indices) {
                sliders[i].progress = EqManager.getBandLevel(i) - minMb
            }
        }

        for (band in 0 until EqManager.bandCount()) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(TextView(context).apply {
                text = EqManager.bandFreqLabel(band)
                width = 170
            })
            val seek = SeekBar(context).apply {
                max = range
                progress = EqManager.getBandLevel(band) - minMb
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (fromUser) EqManager.setBandLevel(context, band, progress + minMb)
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            sliders.add(seek)
            row.addView(seek)
            container.addView(row)
        }

        val bassSwitch = Switch(context).apply {
            text = "Refuerzo de bajos"
            isChecked = EqManager.isBassBoostOn()
            setOnCheckedChangeListener { _, checked -> EqManager.setBassBoost(context, checked) }
        }
        val virtSwitch = Switch(context).apply {
            text = "Sonido envolvente (virtualizer)"
            isChecked = EqManager.isVirtualizerOn()
            setOnCheckedChangeListener { _, checked -> EqManager.setVirtualizer(context, checked) }
        }
        container.addView(bassSwitch)
        container.addView(virtSwitch)

        AlertDialog.Builder(context)
            .setTitle("Ecualizador")
            .setView(container)
            .setNeutralButton("Preajustes") { _, _ ->
                AlertDialog.Builder(context)
                    .setTitle("Preajustes")
                    .setItems(presetNames.toTypedArray()) { _, which ->
                        EqManager.applyPreset(context, presetNames[which])
                        Toast.makeText(context, "Preajuste: ${presetNames[which]}", Toast.LENGTH_SHORT).show()
                    }
                    .show()
            }
            .setPositiveButton("Listo", null)
            .show()
        refreshSliders()
    }

    fun showSongDetails(context: Context, song: Song, db: Db) {
        val stats = db.stats()[song.id]
        val sizeMb = song.sizeBytes / (1024.0 * 1024.0)
        val text = buildString {
            appendLine("Título: ${song.title}")
            appendLine("Artista: ${song.artist}")
            appendLine("Álbum: ${song.album}")
            if (song.genre.isNotEmpty()) appendLine("Género: ${song.genre}")
            if (song.year != 0) appendLine("Año: ${song.year}")
            appendLine("Duración: ${formatDuration(song.durationMs)}")
            appendLine("Tamaño: ${String.format("%.1f", sizeMb)} MB")
            appendLine("Veces reproducida: ${stats?.first ?: 0}")
            appendLine("Ruta: ${song.path}")
        }
        AlertDialog.Builder(context)
            .setTitle("Detalles")
            .setMessage(text)
            .setPositiveButton("Cerrar", null)
            .show()
    }

    fun shareSong(context: Context, song: Song) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "audio/*"
                putExtra(Intent.EXTRA_STREAM, song.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Compartir canción"))
        } catch (e: Exception) {
            Toast.makeText(context, "No se pudo compartir", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Editar datos: se guarda como ajuste local de MkMusic (no reescribe las
     * etiquetas del archivo). También intenta renombrar el archivo vía MediaStore.
     */
    fun showEditSong(context: Context, song: Song, db: Db, onSaved: () -> Unit) {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 8)
        }
        fun field(label: String, value: String): EditText {
            container.addView(TextView(context).apply { text = label })
            val edit = EditText(context).apply { setText(value); setSingleLine(true) }
            container.addView(edit)
            return edit
        }
        val titleEdit = field("Título", song.title)
        val artistEdit = field("Artista", song.artist)
        val albumEdit = field("Álbum", song.album)
        val genreEdit = field("Género", song.genre)
        val yearEdit = field("Año", if (song.year == 0) "" else song.year.toString())
        container.addView(TextView(context).apply {
            text = "Nota: los cambios se guardan dentro de MkMusic; el archivo original no se modifica."
            textSize = 12f
        })

        AlertDialog.Builder(context)
            .setTitle("Editar datos")
            .setView(container)
            .setNegativeButton("Cancelar", null)
            .setNeutralButton("Renombrar archivo") { _, _ -> renameFile(context, song) }
            .setPositiveButton("Guardar") { _, _ ->
                song.title = titleEdit.text.toString().trim().ifEmpty { song.title }
                song.artist = artistEdit.text.toString().trim().ifEmpty { song.artist }
                song.album = albumEdit.text.toString().trim().ifEmpty { song.album }
                song.genre = genreEdit.text.toString().trim()
                song.year = yearEdit.text.toString().trim().toIntOrNull() ?: 0
                db.saveOverride(song)
                Toast.makeText(context, "Datos guardados", Toast.LENGTH_SHORT).show()
                onSaved()
            }
            .show()
    }

    /** Edición por lote: artista y/o álbum para todas las canciones del grupo. */
    fun showBatchEdit(context: Context, group: GroupInfo, db: Db, onSaved: () -> Unit) {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 8)
        }
        container.addView(TextView(context).apply { text = "Artista para las ${group.songs.size} canciones" })
        val artistEdit = EditText(context).apply {
            setText(group.songs.firstOrNull()?.artist ?: ""); setSingleLine(true)
        }
        container.addView(artistEdit)
        container.addView(TextView(context).apply { text = "Álbum para las ${group.songs.size} canciones" })
        val albumEdit = EditText(context).apply {
            setText(group.songs.firstOrNull()?.album ?: ""); setSingleLine(true)
        }
        container.addView(albumEdit)

        AlertDialog.Builder(context)
            .setTitle("Editar en lote: ${group.title}")
            .setView(container)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Guardar") { _, _ ->
                val artist = artistEdit.text.toString().trim()
                val album = albumEdit.text.toString().trim()
                for (s in group.songs) {
                    if (artist.isNotEmpty()) s.artist = artist
                    if (album.isNotEmpty()) s.album = album
                    db.saveOverride(s)
                }
                Toast.makeText(context, "Cambios guardados", Toast.LENGTH_SHORT).show()
                onSaved()
            }
            .show()
    }

    private fun renameFile(context: Context, song: Song) {
        val currentName = File(song.path).name
        val edit = EditText(context).apply { setText(currentName); setSingleLine(true) }
        AlertDialog.Builder(context)
            .setTitle("Renombrar archivo")
            .setView(edit)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Renombrar") { _, _ ->
                val newName = edit.text.toString().trim()
                if (newName.isEmpty() || newName == currentName) return@setPositiveButton
                val ok = try {
                    val values = android.content.ContentValues().apply {
                        put(MediaStore.Audio.Media.DISPLAY_NAME, newName)
                    }
                    context.contentResolver.update(song.uri, values, null, null) > 0
                } catch (e: Exception) {
                    false
                }
                Toast.makeText(
                    context,
                    if (ok) "Archivo renombrado" else "Android no permitió renombrar este archivo",
                    Toast.LENGTH_LONG
                ).show()
            }
            .show()
    }
}
