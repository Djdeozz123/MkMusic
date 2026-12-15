package com.djdeozz.mkmusic

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Ecualizador con ajustes guardados por salida de audio:
 * altavoz, audífonos con cable o Bluetooth (como Musicolet).
 */
object EqManager {
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    private var sessionId: Int = 0

    // Intensidad real de los efectos (0..1000, como pide Android).
    // Antes solo se guardaba encendido/apagado y al reaplicar los ajustes
    // se encendía el efecto SIN fijar su fuerza: quedaba en 0 y el refuerzo
    // de bajos no se distinguía. Ahora la fuerza se guarda y se reaplica.
    private var bassStrength: Int = 0
    private var virtStrength: Int = 0
    private var cachedRoute: String? = null

    // Guardado con pausa: mover un slider genera muchos eventos; el sonido
    // cambia al instante pero las preferencias se escriben una sola vez.
    private val saveHandler = Handler(Looper.getMainLooper())
    private var pendingSave: Runnable? = null

    // Curvas en milibels (100 = 1 dB) para 5 bandas típicas
    // (60 Hz, 230 Hz, 910 Hz, 3.6 kHz, 14 kHz). Se interpolan si el
    // teléfono tiene otro número de bandas y se recortan a su rango real.
    val presets: Map<String, IntArray> = linkedMapOf(
        "Normal" to intArrayOf(0, 0, 0, 0, 0),
        "Bajos potentes" to intArrayOf(1100, 900, 300, 0, -100),
        "Reguetón / Trap" to intArrayOf(1100, 900, 200, -100, 400),
        "Electrónica" to intArrayOf(1000, 700, 0, 500, 800),
        "Fiesta" to intArrayOf(900, 700, 300, 400, 600),
        "Rock" to intArrayOf(700, 400, -200, 400, 700),
        "Pop" to intArrayOf(300, 500, 600, 500, 200),
        "Jazz" to intArrayOf(600, 400, -100, 300, 600),
        "Clásica" to intArrayOf(600, 400, -200, 400, 700),
        "Voz clara" to intArrayOf(-200, 0, 700, 600, 200),
        "Agudos" to intArrayOf(0, 0, 300, 800, 1100)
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
                if (prefs.getInt("eq_bass_strength_$route", 0) > 0) return true
                if (prefs.getInt("eq_virt_strength_$route", 0) > 0) return true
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
            cachedRoute = routeKey(context)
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
        val hz = try { eq.getCenterFreq(band.toShort()) / 1000 } catch (e: Exception) { 0 }
        return when {
            hz <= 0 -> "Banda ${band + 1}"
            hz < 1000 -> "$hz Hz"
            hz % 1000 == 0 -> "${hz / 1000} kHz"
            else -> String.format("%.1f kHz", hz / 1000f)
        }
    }

    fun getBandLevel(band: Int): Int =
        try { equalizer?.getBandLevel(band.toShort())?.toInt() ?: 0 } catch (e: Exception) { 0 }

    fun setBandLevel(context: Context, band: Int, levelMb: Int) {
        val (minMb, maxMb) = bandRange()
        val clamped = levelMb.coerceIn(minMb, maxMb)
        try { equalizer?.setBandLevel(band.toShort(), clamped.toShort()) } catch (e: Exception) { }
        saveSoon(context)
    }

    fun applyPreset(context: Context, name: String) {
        val levels = presets[name] ?: return
        val eq = equalizer ?: return
        val bands = eq.numberOfBands.toInt()
        val (minMb, maxMb) = bandRange()
        for (i in 0 until bands) {
            val idx = if (bands == 1) 2 else (i * (levels.size - 1)) / (bands - 1)
            val level = levels[idx].coerceIn(minMb, maxMb)
            try { eq.setBandLevel(i.toShort(), level.toShort()) } catch (e: Exception) { }
        }
        // Los preajustes de bajos también encienden el BassBoost real del
        // sistema (refuerza los graves, no baja los agudos). "Normal"
        // apaga los efectos para volver al sonido limpio.
        when (name) {
            "Bajos potentes" -> setBassStrength(context, 900, saveNow = false)
            "Reguetón / Trap", "Electrónica", "Fiesta" ->
                setBassStrength(context, 750, saveNow = false)
            "Normal" -> {
                setBassStrength(context, 0, saveNow = false)
                setVirtualizerStrength(context, 0, saveNow = false)
            }
        }
        save(context)
    }

    /**
     * Refuerzo de bajos con intensidad real (0..1000). Usa el BassBoost del
     * sistema, que amplifica los graves de verdad; la fuerza se fija ANTES
     * de encenderlo y se guarda por salida para reaplicarla al reproducir.
     */
    fun setBassStrength(context: Context, strength: Int, saveNow: Boolean = true) {
        bassStrength = strength.coerceIn(0, 1000)
        try {
            val fx = bassBoost
            if (fx != null) {
                if (bassStrength > 0) {
                    try { fx.setStrength(bassStrength.toShort()) } catch (e: Exception) { }
                    fx.enabled = true
                } else {
                    fx.enabled = false
                }
            }
        } catch (e: Exception) { }
        if (saveNow) saveSoon(context)
    }

    fun setBassBoost(context: Context, on: Boolean) {
        // Al encenderlo se usa una fuerza alta y notoria por defecto.
        setBassStrength(context, if (on) maxOf(bassStrength, 850) else 0)
    }

    fun setVirtualizerStrength(context: Context, strength: Int, saveNow: Boolean = true) {
        virtStrength = strength.coerceIn(0, 1000)
        try {
            val fx = virtualizer
            if (fx != null) {
                if (virtStrength > 0) {
                    try { fx.setStrength(virtStrength.toShort()) } catch (e: Exception) { }
                    fx.enabled = true
                } else {
                    fx.enabled = false
                }
            }
        } catch (e: Exception) { }
        if (saveNow) saveSoon(context)
    }

    fun setVirtualizer(context: Context, on: Boolean) {
        setVirtualizerStrength(context, if (on) maxOf(virtStrength, 750) else 0)
    }

    fun getBassStrength(): Int = bassStrength
    fun getVirtualizerStrength(): Int = virtStrength
    fun isBassBoostOn(): Boolean = bassStrength > 0
    fun isVirtualizerOn(): Boolean = virtStrength > 0

    private fun saveSoon(context: Context) {
        val appContext = context.applicationContext
        pendingSave?.let { saveHandler.removeCallbacks(it) }
        val runnable = Runnable { save(appContext) }
        pendingSave = runnable
        saveHandler.postDelayed(runnable, 400)
    }

    private fun save(context: Context) {
        try {
            val route = cachedRoute ?: routeKey(context).also { cachedRoute = it }
            val prefs = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
            val levels = (0 until bandCount()).joinToString(",") { getBandLevel(it).toString() }
            prefs.edit()
                .putString("eq_levels_$route", levels)
                .putInt("eq_bass_strength_$route", bassStrength)
                .putInt("eq_virt_strength_$route", virtStrength)
                .putBoolean("eq_bass_$route", isBassBoostOn())
                .putBoolean("eq_virt_$route", isVirtualizerOn())
                .apply()
        } catch (e: Throwable) { }
    }

    private fun applySaved(context: Context) {
      try {
        val route = routeKey(context)
        cachedRoute = route
        val prefs = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        val eq = equalizer
        val saved = prefs.getString("eq_levels_$route", null)
        if (eq != null && saved != null) {
            val parts = saved.split(",").mapNotNull { it.toIntOrNull() }
            val (minMb, maxMb) = bandRange()
            for (i in 0 until minOf(parts.size, eq.numberOfBands.toInt())) {
                try {
                    eq.setBandLevel(i.toShort(), parts[i].coerceIn(minMb, maxMb).toShort())
                } catch (e: Exception) { }
            }
        }
        // Intensidades guardadas; si viene de la versión anterior (solo
        // encendido/apagado), se migra a una fuerza notoria.
        bassStrength = prefs.getInt(
            "eq_bass_strength_$route",
            if (prefs.getBoolean("eq_bass_$route", false)) 850 else 0
        ).coerceIn(0, 1000)
        virtStrength = prefs.getInt(
            "eq_virt_strength_$route",
            if (prefs.getBoolean("eq_virt_$route", false)) 750 else 0
        ).coerceIn(0, 1000)
        // La fuerza se fija ANTES de encender cada efecto: encenderlo sin
        // fuerza era el bug que hacía que los bajos no se distinguieran.
        try {
            val fx = bassBoost
            if (fx != null) {
                if (bassStrength > 0) {
                    try { fx.setStrength(bassStrength.toShort()) } catch (e: Exception) { }
                    fx.enabled = true
                } else fx.enabled = false
            }
        } catch (e: Exception) { }
        try {
            val fx = virtualizer
            if (fx != null) {
                if (virtStrength > 0) {
                    try { fx.setStrength(virtStrength.toShort()) } catch (e: Exception) { }
                    fx.enabled = true
                } else fx.enabled = false
            }
        } catch (e: Exception) { }
      } catch (e: Throwable) { }
    }

    /** Llamar cuando cambia la salida de audio para cargar su ecualizador. */
    fun onRouteChanged(context: Context) {
        cachedRoute = null
        applySaved(context)
    }

    @Synchronized
    fun release() {
        try { equalizer?.release() } catch (e: Exception) { }
        try { bassBoost?.release() } catch (e: Exception) { }
        try { virtualizer?.release() } catch (e: Exception) { }
        equalizer = null; bassBoost = null; virtualizer = null; sessionId = 0
    }
}
