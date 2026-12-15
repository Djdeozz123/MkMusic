package com.djdeozz.mkmusic

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat

/**
 * Ajustes completos 1.4: apariencia con color de TODA la interfaz,
 * reproducción (segundos de adelanto/atraso, velocidad por defecto,
 * pausa al desconectar audífonos, próximas en notificación), sonido
 * (bandas del EQ) y biblioteca. Todo funciona de verdad y se guarda.
 */
class SettingsActivity : AppCompatActivity() {

    private var selectedPalette: UiTheme.Palette? = null
    private val paletteButtons = mutableMapOf<String, Button>()
    private lateinit var btnSave: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applySavedTheme(this)
        setContentView(R.layout.activity_settings)
        val prefs = getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        btnSave = findViewById(R.id.btnSaveSettings)

        val rgTheme = findViewById<RadioGroup>(R.id.rgTheme)
        when (prefs.getString(Prefs.THEME, "system")) {
            "light" -> rgTheme.check(R.id.rbLight)
            "dark" -> rgTheme.check(R.id.rbDark)
            else -> rgTheme.check(R.id.rbSystem)
        }

        // ----- Color de toda la interfaz: paletas combinadas -----
        selectedPalette = UiTheme.current(this)
        buildPaletteSelector()
        styleSaveButton()

        // ----- Reproducción -----
        val seekOptions = listOf(5, 10, 15, 30)
        val spSeek = findViewById<Spinner>(R.id.spSeekSeconds)
        spSeek.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            seekOptions.map { "$it segundos" }
        )
        spSeek.setSelection(seekOptions.indexOf(Prefs.seekSeconds(this)).coerceAtLeast(0))

        val speedOptions = listOf(0.75f, 1.0f, 1.25f, 1.5f)
        val spSpeed = findViewById<Spinner>(R.id.spDefaultSpeed)
        spSpeed.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            speedOptions.map { if (it == 1.0f) "Normal (1.00x)" else String.format("%.2fx", it) }
        )
        val savedSpeed = prefs.getFloat(Prefs.DEFAULT_SPEED, 1f)
        spSpeed.setSelection(speedOptions.indexOfFirst { it == savedSpeed }.coerceAtLeast(1))

        val swPauseNoisy = findViewById<Switch>(R.id.swPauseNoisy)
        val swShowNext = findViewById<Switch>(R.id.swShowNext)
        val swOpenPlayer = findViewById<Switch>(R.id.swOpenPlayer)
        val swKeep = findViewById<Switch>(R.id.swKeepScreen)
        val swResume = findViewById<Switch>(R.id.swResume)
        swPauseNoisy.isChecked = prefs.getBoolean(Prefs.PAUSE_NOISY, true)
        swShowNext.isChecked = prefs.getBoolean(Prefs.SHOW_NEXT_NOTIF, true)
        swOpenPlayer.isChecked = prefs.getBoolean(Prefs.OPEN_PLAYER_ON_TAP, true)
        swKeep.isChecked = prefs.getBoolean(Prefs.KEEP_SCREEN, false)
        swResume.isChecked = prefs.getBoolean(Prefs.RESUME, true)

        // ----- Sonido -----
        val spEqBands = findViewById<Spinner>(R.id.spEqBands)
        spEqBands.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            EqDsp.BAND_COUNTS.map { "$it bandas" }
        )
        val savedBands = prefs.getInt(Prefs.EQ_BAND_COUNT, 5)
        spEqBands.setSelection(EqDsp.BAND_COUNTS.indexOf(savedBands).coerceAtLeast(0))
        findViewById<Button>(R.id.btnOpenEq).setOnClickListener {
            Dialogs.showEqualizer(this)
        }

        // ----- Biblioteca -----
        val swHide = findViewById<Switch>(R.id.swHideShort)
        val etMin = findViewById<EditText>(R.id.etMinDuration)
        swHide.isChecked = prefs.getBoolean(Prefs.HIDE_SHORT, true)
        etMin.setText(prefs.getInt(Prefs.MIN_DURATION_SEC, 0).toString())

        btnSave.setOnClickListener {
            val theme = when (rgTheme.checkedRadioButtonId) {
                R.id.rbLight -> "light"
                R.id.rbDark -> "dark"
                else -> "system"
            }
            prefs.edit()
                .putString(Prefs.THEME, theme)
                .putString(Prefs.ACCENT, selectedPalette?.name ?: "Violeta")
                .putInt(Prefs.SEEK_SECONDS, seekOptions[spSeek.selectedItemPosition])
                .putFloat(Prefs.DEFAULT_SPEED, speedOptions[spSpeed.selectedItemPosition])
                .putBoolean(Prefs.PAUSE_NOISY, swPauseNoisy.isChecked)
                .putBoolean(Prefs.SHOW_NEXT_NOTIF, swShowNext.isChecked)
                .putBoolean(Prefs.OPEN_PLAYER_ON_TAP, swOpenPlayer.isChecked)
                .putBoolean(Prefs.KEEP_SCREEN, swKeep.isChecked)
                .putBoolean(Prefs.RESUME, swResume.isChecked)
                .putBoolean(Prefs.HIDE_SHORT, swHide.isChecked)
                .putInt(Prefs.MIN_DURATION_SEC, etMin.text.toString().toIntOrNull()?.coerceAtLeast(0) ?: 0)
                .apply()
            // Bandas del EQ: aplicar de inmediato conservando la curva.
            try {
                EqManager.load(this)
                EqManager.setBandCount(this, EqDsp.BAND_COUNTS[spEqBands.selectedItemPosition])
            } catch (e: Throwable) { }
            applyTheme(theme)
            Toast.makeText(this, "Ajustes guardados", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    /** Selector visual de paletas: cada botón lleva su degradado real. */
    private fun buildPaletteSelector() {
        val container = findViewById<LinearLayout>(R.id.paletteContainer)
        container.removeAllViews()
        paletteButtons.clear()
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val perRow = 4
        var row: LinearLayout? = null
        UiTheme.palettes.forEachIndexed { index, palette ->
            if (index % perRow == 0) {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { if (index > 0) topMargin = dp(10) }
                }
                container.addView(row)
            }
            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val swatch = Button(this).apply {
                text = "♪"
                textSize = 20f
                setTextColor(Color.WHITE)
                minWidth = 0
                minHeight = 0
                layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
                setOnClickListener {
                    selectedPalette = palette
                    refreshPaletteSelection()
                    styleSaveButton()
                }
            }
            paletteButtons[palette.name] = swatch
            column.addView(swatch)
            column.addView(TextView(this).apply {
                text = palette.name
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_secondary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            })
            row?.addView(column)
        }
        refreshPaletteSelection()
    }

    private fun refreshPaletteSelection() {
        val density = resources.displayMetrics.density
        for (palette in UiTheme.palettes) {
            val btn = paletteButtons[palette.name] ?: continue
            val selected = palette.name == selectedPalette?.name
            btn.background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(palette.primary, palette.secondary)
            ).apply {
                shape = GradientDrawable.OVAL
                if (selected) {
                    setStroke((3 * density).toInt(), palette.primary)
                }
            }
            btn.text = if (selected) "✓" else "♪"
            btn.setTypeface(null, Typeface.BOLD)
        }
    }

    private fun styleSaveButton() {
        val palette = selectedPalette ?: return
        val density = resources.displayMetrics.density
        btnSave.background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(palette.primary, palette.secondary)
        ).apply { cornerRadius = 999f * density }
    }

    companion object {
        fun applyTheme(theme: String) {
            AppCompatDelegate.setDefaultNightMode(
                when (theme) {
                    "light" -> AppCompatDelegate.MODE_NIGHT_NO
                    "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            )
        }

        fun applySavedTheme(context: Context) {
            val theme = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
                .getString(Prefs.THEME, "system") ?: "system"
            applyTheme(theme)
        }
    }
}
