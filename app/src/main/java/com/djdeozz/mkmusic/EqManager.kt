package com.djdeozz.mkmusic

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer
import android.os.Build

/**
 * Ecualizador con ajustes guardados por salida de audio:
 * altavoz, audífonos con cable o Bluetooth (como Musicolet).
 */
object EqManager {
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    private var sessionId: Int = 0

    val presets: Map<String, IntArray> = linkedMapOf(
        "Normal" to intArrayOf(0, 0, 0, 0, 0),
        "Rock" to intArrayOf(500, 300, -100, 300, 500),
        "Pop" to intArrayOf(-100, 300, 500, 300, -100),
        "Jazz" to intArrayOf(400, 200, -200, 200, 400),
        "Clásica" to intArrayOf(500, 300, -200, 300, 500),
        "Bajos" to intArrayOf(800, 600, 200, 0, 0),
        "Agudos" to intArrayOf(0, 0, 200, 600, 800)
    )

    fun routeKey(context: Context): String {
      try {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= 23) {
            val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            for (d in devices) {
                when (d.type) {
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLE_SPEAKER -> return "bluetooth"
                }
            }
            for (d in devices) {
                when (d.type) {
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_USB_HEADSET -> return "wired"
                }
            }
        }
        @Suppress("DEPRECATION")
        if (am.isBluetoothA2dpOn) return "bluetooth"
        @Suppress("DEPRECATION")
        if (am.isWiredHeadsetOn) return "wired"
        return "speaker"
      } catch (e: Throwable) {
        return "speaker"
      }
    }

    fun routeLabel(key: String): String = when (key) {
        "bluetooth" -> "Bluetooth"
        "wired" -> "Audífonos con cable"
        else -> "Altavoz"
    }

    /** true solo si el usuario ya guardó algún ajuste de EQ no plano. */
    fun hasSavedSettings(context: Context): Boolean {
        return try {
            val prefs = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
            for (route in listOf("speaker", "wired", "bluetooth")) {
                if (prefs.getBoolean("eq_bass_$route", false)) return true
                if (prefs.getBoolean("eq_virt_$route", false)) return true
                val levels = prefs.getString("eq_levels_$route", null)
                if (levels != null && levels.split(",").any { (it.toIntOrNull() ?: 0) != 0 }) return true
            }
            false
        } catch (e: Throwable) {
            false
        }
    }

    @Synchronized
    fun attach(context: Context, audioSessionId: Int) {
        // Nunca debe tumbar la reproducción: cada efecto se crea por
        // separado (en algunos Samsung uno puede fallar y los demás no),
        // y todo el método va protegido.
        try {
            if (audioSessionId == 0) return
            if (sessionId == audioSessionId && equalizer != null) {
                applySaved(context)
                return
            }
            release()
            sessionId = audioSessionId
            equalizer = try { Equalizer(0, audioSessionId).apply { enabled = true } } catch (e: Throwable) { null }
            bassBoost = try { BassBoost(0, audioSessionId).apply { enabled = false } } catch (e: Throwable) { null }
            virtualizer = try { Virtualizer(0, audioSessionId).apply { enabled = false } } catch (e: Throwable) { null }
            applySaved(context)
        } catch (e: Throwable) {
            // Sin ecualizador la música sigue sonando igual.
        }
    }

    fun bandCount(): Int = equalizer?.numberOfBands?.toInt() ?: 5

    fun bandRange(): Pair<Int, Int> {
        val eq = equalizer ?: return Pair(-1500, 1500)
        val r = eq.bandLevelRange
        return Pair(r[0].toInt(), r[1].toInt())
    }

    fun bandFreqLabel(band: Int): String {
        val eq = equalizer ?: return "Banda ${band + 1}"
        val hz = eq.getCenterFreq(band.toShort()) / 1000
        return if (hz >= 1000) "${hz / 1000} kHz" else "$hz Hz"
    }

    fun getBandLevel(band: Int): Int =
        try { equalizer?.getBandLevel(band.toShort())?.toInt() ?: 0 } catch (e: Exception) { 0 }

    fun setBandLevel(context: Context, band: Int, levelMb: Int) {
        try { equalizer?.setBandLevel(band.toShort(), levelMb.toShort()) } catch (e: Exception) { }
        save(context)
    }

    fun applyPreset(context: Context, name: String) {
        val levels = presets[name] ?: return
        val eq = equalizer ?: return
        val bands = eq.numberOfBands.toInt()
        for (i in 0 until bands) {
            val idx = if (bands == 1) 2 else (i * (levels.size - 1)) / (bands - 1)
            try { eq.setBandLevel(i.toShort(), levels[idx].toShort()) } catch (e: Exception) { }
        }
        save(context)
    }

    fun setBassBoost(context: Context, on: Boolean) {
        try {
            bassBoost?.enabled = on
            if (on) bassBoost?.setStrength(600)
        } catch (e: Exception) { }
        save(context)
    }

    fun setVirtualizer(context: Context, on: Boolean) {
        try {
            virtualizer?.enabled = on
            if (on) virtualizer?.setStrength(600)
        } catch (e: Exception) { }
        save(context)
    }

    fun isBassBoostOn(): Boolean = try { bassBoost?.enabled ?: false } catch (e: Exception) { false }
    fun isVirtualizerOn(): Boolean = try { virtualizer?.enabled ?: false } catch (e: Exception) { false }

    private fun save(context: Context) {
        val route = routeKey(context)
        val prefs = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        val levels = (0 until bandCount()).joinToString(",") { getBandLevel(it).toString() }
        prefs.edit()
            .putString("eq_levels_$route", levels)
            .putBoolean("eq_bass_$route", isBassBoostOn())
            .putBoolean("eq_virt_$route", isVirtualizerOn())
            .apply()
    }

    private fun applySaved(context: Context) {
      try {
        val eq = equalizer ?: return
        val route = routeKey(context)
        val prefs = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        val saved = prefs.getString("eq_levels_$route", null)
        if (saved != null) {
            val parts = saved.split(",").mapNotNull { it.toIntOrNull() }
            for (i in 0 until minOf(parts.size, eq.numberOfBands.toInt())) {
                try { eq.setBandLevel(i.toShort(), parts[i].toShort()) } catch (e: Exception) { }
            }
        }
        try { bassBoost?.enabled = prefs.getBoolean("eq_bass_$route", false) } catch (e: Exception) { }
        try { virtualizer?.enabled = prefs.getBoolean("eq_virt_$route", false) } catch (e: Exception) { }
      } catch (e: Throwable) { }
    }

    /** Llamar cuando cambia la salida de audio para cargar su ecualizador. */
    fun onRouteChanged(context: Context) = applySaved(context)

    @Synchronized
    fun release() {
        try { equalizer?.release() } catch (e: Exception) { }
        try { bassBoost?.release() } catch (e: Exception) { }
        try { virtualizer?.release() } catch (e: Exception) { }
        equalizer = null; bassBoost = null; virtualizer = null; sessionId = 0
    }
}
