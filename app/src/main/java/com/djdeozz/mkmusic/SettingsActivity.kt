package com.djdeozz.mkmusic

import android.content.Context
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.Switch
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate

class SettingsActivity : AppCompatActivity() {

    private val accentNames = listOf("Violeta", "Rosa", "Verde azulado", "Azul", "Verde", "Morado", "Naranja")
    private val accentValues = listOf("#7C3AED", "#E91E63", "#0F766E", "#2196F3", "#4CAF50", "#9C27B0", "#FF9800")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        val prefs = getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)

        val rgTheme = findViewById<RadioGroup>(R.id.rgTheme)
        when (prefs.getString(Prefs.THEME, "system")) {
            "light" -> rgTheme.check(R.id.rbLight)
            "dark" -> rgTheme.check(R.id.rbDark)
            else -> rgTheme.check(R.id.rbSystem)
        }

        val spAccent = findViewById<Spinner>(R.id.spAccent)
        spAccent.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, accentNames)
        val currentAccent = prefs.getString(Prefs.ACCENT, accentValues[0])
        spAccent.setSelection(accentValues.indexOf(currentAccent).coerceAtLeast(0))

        val swKeep = findViewById<Switch>(R.id.swKeepScreen)
        val swResume = findViewById<Switch>(R.id.swResume)
        val swHide = findViewById<Switch>(R.id.swHideShort)
        val etMin = findViewById<EditText>(R.id.etMinDuration)
        swKeep.isChecked = prefs.getBoolean(Prefs.KEEP_SCREEN, false)
        swResume.isChecked = prefs.getBoolean(Prefs.RESUME, true)
        swHide.isChecked = prefs.getBoolean(Prefs.HIDE_SHORT, true)
        etMin.setText(prefs.getInt(Prefs.MIN_DURATION_SEC, 0).toString())

        findViewById<Button>(R.id.btnSaveSettings).setOnClickListener {
            val theme = when (rgTheme.checkedRadioButtonId) {
                R.id.rbLight -> "light"
                R.id.rbDark -> "dark"
                else -> "system"
            }
            prefs.edit()
                .putString(Prefs.THEME, theme)
                .putString(Prefs.ACCENT, accentValues[spAccent.selectedItemPosition])
                .putBoolean(Prefs.KEEP_SCREEN, swKeep.isChecked)
                .putBoolean(Prefs.RESUME, swResume.isChecked)
                .putBoolean(Prefs.HIDE_SHORT, swHide.isChecked)
                .putInt(Prefs.MIN_DURATION_SEC, etMin.text.toString().toIntOrNull()?.coerceAtLeast(0) ?: 0)
                .apply()
            applyTheme(theme)
            Toast.makeText(this, "Ajustes guardados", Toast.LENGTH_SHORT).show()
            finish()
        }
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
