package com.djdeozz.mkmusic

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.provider.MediaStore
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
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
        // El EQ DSP se puede ajustar aunque no suene nada: los ajustes se
        // guardan y se aplican al reproducir. Los efectos del sistema
        // (bajos/envolvente) se conectan si ya hay sesión de audio.
        EqManager.load(context)
        PlaybackService.instance?.let { service ->
            try { EqManager.attach(context, service.player.audioSessionId) } catch (e: Throwable) { }
        }
        val route = EqManager.routeLabel(EqManager.routeKey(context))
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val accent = UiTheme.primary(context)
        val secondary = ContextCompat.getColor(context, R.color.text_secondary)

        fun styleSeek(seek: SeekBar) {
            seek.progressTintList = ColorStateList.valueOf(accent)
            seek.thumbTintList = ColorStateList.valueOf(accent)
        }
        fun sectionTitle(text: String): TextView = TextView(context).apply {
            this.text = text
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(16), 0, dp(4))
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(12))
        }
        container.addView(TextView(context).apply {
            text = "Salida: $route · cada salida guarda su propio ajuste"
            textSize = 13f
            setTextColor(secondary)
        })

        val eqSwitch = Switch(context).apply {
            text = "Ecualizador"
            textSize = 16f
            isChecked = EqManager.isEnabled()
            setPadding(0, dp(10), 0, 0)
        }
        container.addView(eqSwitch)

        // ----- Preajustes clásicos -----
        container.addView(sectionTitle("Preajustes"))
        val presetRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        container.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(presetRow)
        })

        // ----- Número de bandas: 5, 10, 15 o 30 -----
        container.addView(sectionTitle("Número de bandas"))
        val bandCountRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        container.addView(bandCountRow)
        val bandCountButtons = mutableMapOf<Int, Button>()

        // ----- Bandas (se reconstruyen al cambiar el conteo) -----
        container.addView(sectionTitle("Bandas (graves → agudos)"))
        val bandsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        container.addView(bandsContainer)

        fun dbLabel(gainDb: Float): String = String.format("%+.1f dB", gainDb)

        lateinit var refreshEffects: () -> Unit

        fun rebuildBands() {
            bandsContainer.removeAllViews()
            val freqs = EqManager.frequencies()
            val gains = EqManager.gains()
            val compact = freqs.size > 10
            for (band in freqs.indices) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                row.addView(TextView(context).apply {
                    text = EqDsp.freqLabel(freqs[band])
                    textSize = if (compact) 11f else 13f
                    setTextColor(secondary)
                    layoutParams = LinearLayout.LayoutParams(
                        dp(if (compact) 56 else 64), LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                })
                val value = TextView(context).apply {
                    text = dbLabel(gains[band])
                    textSize = 12f
                    gravity = Gravity.END
                    layoutParams = LinearLayout.LayoutParams(dp(58), LinearLayout.LayoutParams.WRAP_CONTENT)
                }
                val seek = SeekBar(context).apply {
                    // -12.0 a +12.0 dB en pasos de 0.1, respuesta inmediata.
                    max = 240
                    progress = ((gains[band] + EqDsp.MAX_GAIN_DB) * 10).toInt().coerceIn(0, 240)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    styleSeek(this)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                            val gain = progress / 10f - EqDsp.MAX_GAIN_DB
                            value.text = dbLabel(gain)
                            if (fromUser) EqManager.setGain(context, band, gain)
                        }
                        override fun onStartTrackingTouch(sb: SeekBar?) {}
                        override fun onStopTrackingTouch(sb: SeekBar?) {}
                    })
                }
                row.addView(seek)
                row.addView(value)
                bandsContainer.addView(row)
            }
            for ((count, btn) in bandCountButtons) {
                val active = count == EqManager.bandCount()
                btn.background = if (active) UiTheme.gradient(context, 999f)
                    else ContextCompat.getDrawable(context, R.drawable.bg_chip)
                btn.setTextColor(
                    if (active) android.graphics.Color.WHITE
                    else ContextCompat.getColor(context, R.color.text_primary)
                )
            }
        }

        for (count in EqDsp.BAND_COUNTS) {
            val btn = Button(context).apply {
                text = "$count bandas"
                isAllCaps = false
                textSize = 13f
                minWidth = 0
                setPadding(dp(14), dp(6), dp(14), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                setOnClickListener {
                    EqManager.setBandCount(context, count)
                    rebuildBands()
                }
            }
            bandCountButtons[count] = btn
            bandCountRow.addView(btn)
        }

        // ----- Efectos con intensidad real -----
        container.addView(sectionTitle("Efectos"))

        fun effectBlock(
            title: String,
            description: String,
            initialStrength: Int,
            defaultStrength: Int,
            onStrength: (Int) -> Unit
        ): Pair<Switch, SeekBar> {
            val switch = Switch(context).apply {
                text = title
                textSize = 15f
                isChecked = initialStrength > 0
            }
            container.addView(switch)
            container.addView(TextView(context).apply {
                text = description
                textSize = 12f
                setTextColor(secondary)
                setPadding(dp(4), 0, 0, dp(2))
            })
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val pct = TextView(context).apply {
                text = "${initialStrength / 10}%"
                textSize = 12f
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(dp(44), LinearLayout.LayoutParams.WRAP_CONTENT)
            }
            val seek = SeekBar(context).apply {
                max = 1000
                progress = initialStrength
                isEnabled = initialStrength > 0
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                styleSeek(this)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        pct.text = "${progress / 10}%"
                        if (fromUser) {
                            onStrength(progress)
                            if (switch.isChecked != (progress > 0)) {
                                switch.isChecked = progress > 0
                            }
                        }
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            row.addView(seek)
            row.addView(pct)
            container.addView(row)
            switch.setOnCheckedChangeListener { _, checked ->
                seek.isEnabled = checked
                if (checked && seek.progress == 0) {
                    seek.progress = defaultStrength
                    onStrength(defaultStrength)
                } else if (!checked) {
                    onStrength(0)
                }
            }
            return switch to seek
        }

        val (bassSwitch, bassSeek) = effectBlock(
            "Refuerzo de bajos",
            "Amplifica los graves reales de la canción (no baja los agudos). " +
                "Súbelo y el golpe de bajo se nota de inmediato.",
            EqManager.getBassStrength(), 850
        ) { EqManager.setBassStrength(context, it) }

        val (virtSwitch, virtSeek) = effectBlock(
            "Sonido envolvente",
            "Abre el estéreo como si las bocinas estuvieran más separadas. " +
                "Se nota más con audífonos.",
            EqManager.getVirtualizerStrength(), 750
        ) { EqManager.setVirtualizerStrength(context, it) }

        refreshEffects = {
            bassSeek.progress = EqManager.getBassStrength()
            bassSeek.isEnabled = EqManager.getBassStrength() > 0
            bassSwitch.isChecked = EqManager.getBassStrength() > 0
            virtSeek.progress = EqManager.getVirtualizerStrength()
            virtSeek.isEnabled = EqManager.getVirtualizerStrength() > 0
            virtSwitch.isChecked = EqManager.getVirtualizerStrength() > 0
            eqSwitch.isChecked = EqManager.isEnabled()
        }

        eqSwitch.setOnCheckedChangeListener { _, checked ->
            EqManager.setEnabled(context, checked)
        }

        for (name in EqManager.presets.keys) {
            presetRow.addView(Button(context).apply {
                text = name
                isAllCaps = false
                textSize = 13f
                minWidth = 0
                setPadding(dp(14), dp(6), dp(14), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                setBackgroundResource(R.drawable.bg_chip)
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setOnClickListener {
                    EqManager.applyPreset(context, name)
                    rebuildBands()
                    refreshEffects()
                    Toast.makeText(context, "Preajuste: $name", Toast.LENGTH_SHORT).show()
                }
            })
        }

        rebuildBands()
        val scroll = ScrollView(context).apply { addView(container) }
        AlertDialog.Builder(context)
            .setTitle("Ecualizador")
            .setView(scroll)
            .setPositiveButton("Listo", null)
            .show()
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
