package com.djdeozz.mkmusic

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.BassBoost
import android.media.audiofx.Virtualizer
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlin.math.log2

/**
 * Ecualizador profesional de MkMusic 1.4:
 * - Bandas DSP propias (ver EqDsp): 5, 10, 15 o 30 bandas elegibles.
 * - Preajustes clásicos (Plano, Clásica, Pop, Rock, Jazz, Electrónica,
 *   Dance, Acústica, Vocal, Bajos, Agudos), bien configurados y mapeados
 *   a cualquier número de bandas interpolando la curva.
 * - Refuerzo de bajos real (BassBoost) y sonido envolvente (Virtualizer)
 *   del sistema, con intensidad guardada.
 * - Ajustes separados por salida: altavoz, audífonos con cable, Bluetooth.
 */
object EqManager {
    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    private var sessionId: Int = 0

    private var bassStrength: Int = 0
    private var virtStrength: Int = 0
    private var cachedRoute: String? = null
    private var loaded = false

    private var eqEnabled: Boolean = true
    private var bandCountValue: Int = 5
    private var gainsDb: FloatArray = FloatArray(5)

    private val saveHandler = Handler(Looper.getMainLooper())
    private var pendingSave: Runnable? = null

    // Curvas clásicas en dB sobre anclas 31/62/125/250/500/1k/2k/4k/8k/16k Hz.
    // El segundo valor es el refuerzo de bajos que acompaña al preajuste
    // (null = no tocar el efecto; 0 = apagarlo).
    val presets: Map<String, Pair<FloatArray, Int?>> = linkedMapOf(
        "Plano" to (floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f) to 0),
        "Acústica" to (floatArrayOf(4f, 4f, 3f, 2f, 1f, 0f, 1f, 2f, 3f, 3f) to null),
        "Clásica" to (floatArrayOf(4f, 4f, 3f, 1f, -1f, -1f, 0f, 2f, 3f, 4f) to null),
        "Dance" to (floatArrayOf(7f, 7f, 5f, 2f, 0f, -1f, 1f, 3f, 5f, 6f) to 700),
        "Electrónica" to (floatArrayOf(7f, 6f, 4f, 1f, -2f, 0f, 2f, 4f, 6f, 6f) to 750),
        "Jazz" to (floatArrayOf(4f, 4f, 3f, 2f, -1f, -1f, 0f, 2f, 3f, 4f) to null),
        "Pop" to (floatArrayOf(2f, 3f, 3f, 3f, 2f, 0f, -1f, 1f, 3f, 3f) to null),
        "Rock" to (floatArrayOf(5f, 5f, 3f, 1f, -2f, -1f, 1f, 3f, 5f, 5f) to 500),
        "Vocal" to (floatArrayOf(-3f, -2f, -1f, 1f, 3f, 4f, 4f, 3f, 1f, 0f) to null),
        "Bajos" to (floatArrayOf(8f, 8f, 6f, 3f, 0f, 0f, 0f, 0f, -1f, -1f) to 850),
        "Agudos" to (floatArrayOf(-1f, -1f, 0f, 0f, 0f, 1f, 3f, 5f, 7f, 8f) to null)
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

    /** Carga los ajustes guardados de la salida actual y los aplica al DSP. */
    @Synchronized
    fun load(context: Context) {
        try {
            val route = routeKey(context)
            cachedRoute = route
            val prefs = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
            bandCountValue = prefs.getInt(Prefs.EQ_BAND_COUNT, 5)
                .takeIf { it in EqDsp.BAND_COUNTS } ?: 5
            eqEnabled = prefs.getBoolean("eq_enabled_$route", true)
            gainsDb = readGains(context, route, bandCountValue)
            bassStrength = prefs.getInt(
                "eq_bass_strength_$route",
                if (prefs.getBoolean("eq_bass_$route", false)) 850 else 0
            ).coerceIn(0, 1000)
            virtStrength = prefs.getInt(
                "eq_virt_strength_$route",
                if (prefs.getBoolean("eq_virt_$route", false)) 750 else 0
            ).coerceIn(0, 1000)
            loaded = true
            pushToDsp()
            applyEffectStrengths()
        } catch (e: Throwable) {
            // Sin EQ la música sigue sonando igual.
        }
    }

    private fun readGains(context: Context, route: String, count: Int): FloatArray {
        val prefs = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        val saved = prefs.getString("eq_dsp_${route}_$count", null)
        if (saved != null) {
            val parts = saved.split(",").mapNotNull { it.toFloatOrNull() }
            if (parts.isNotEmpty()) {
                return FloatArray(count) { i ->
                    (parts.getOrNull(i) ?: 0f).coerceIn(-EqDsp.MAX_GAIN_DB, EqDsp.MAX_GAIN_DB)
                }
            }
        }
        // Migración desde 1.3: niveles del ecualizador del sistema (milibels).
        if (count == 5) {
            val old = prefs.getString("eq_levels_$route", null)
            if (old != null) {
                val parts = old.split(",").mapNotNull { it.toIntOrNull() }
                if (parts.isNotEmpty()) {
                    return FloatArray(5) { i ->
                        ((parts.getOrNull(i) ?: 0) / 100f)
                            .coerceIn(-EqDsp.MAX_GAIN_DB, EqDsp.MAX_GAIN_DB)
                    }
                }
            }
        }
        return FloatArray(count)
    }

    private fun pushToDsp() {
        EqDsp.update(eqEnabled, gainsDb.copyOf())
    }

    /** true solo si hay algún ajuste de EQ no plano guardado. */
    fun hasSavedSettings(context: Context): Boolean {
        return try {
            val prefs = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
            for (route in listOf("speaker", "wired", "bluetooth")) {
                if (prefs.getInt("eq_bass_strength_$route", 0) > 0) return true
                if (prefs.getInt("eq_virt_strength_$route", 0) > 0) return true
                for (count in EqDsp.BAND_COUNTS) {
                    val levels = prefs.getString("eq_dsp_${route}_$count", null)
                    if (levels != null && levels.split(",").any { (it.toFloatOrNull() ?: 0f) != 0f }) return true
                }
                val old = prefs.getString("eq_levels_$route", null)
                if (old != null && old.split(",").any { (it.toIntOrNull() ?: 0) != 0 }) return true
            }
            false
        } catch (e: Throwable) {
            false
        }
    }

    /**
     * Conecta los efectos del sistema (bajos/envolvente) a la sesión de
     * audio. Cada efecto por separado y todo protegido: en algunos Samsung
     * uno puede fallar y los demás no; ninguno debe tumbar la reproducción.
     * Las bandas ya no dependen de esto: son DSP propio.
     */
    @Synchronized
    fun attach(context: Context, audioSessionId: Int) {
        try {
            if (!loaded) load(context)
            if (audioSessionId == 0) return
            if (sessionId == audioSessionId && (bassBoost != null || virtualizer != null)) {
                applyEffectStrengths()
                return
            }
            releaseEffects()
            sessionId = audioSessionId
            bassBoost = try {
                BassBoost(0, audioSessionId).apply { enabled = false }
            } catch (e: Throwable) { null }
            virtualizer = try {
                Virtualizer(0, audioSessionId).apply { enabled = false }
            } catch (e: Throwable) { null }
            applyEffectStrengths()
        } catch (e: Throwable) {
            // Sin efectos la música sigue sonando igual.
        }
    }

    // ---------- Bandas DSP ----------
    fun isEnabled(): Boolean = eqEnabled

    fun setEnabled(context: Context, enabled: Boolean) {
        eqEnabled = enabled
        pushToDsp()
        saveSoon(context)
    }

    fun bandCount(): Int = bandCountValue

    fun frequencies(): FloatArray = EqDsp.frequenciesFor(bandCountValue)

    fun gains(): FloatArray = gainsDb.copyOf()

    fun setGain(context: Context, band: Int, gainDb: Float) {
        if (band !in gainsDb.indices) return
        gainsDb[band] = gainDb.coerceIn(-EqDsp.MAX_GAIN_DB, EqDsp.MAX_GAIN_DB)
        pushToDsp() // se escucha al instante
        saveSoon(context)
    }

    /** Cambia el número de bandas conservando la forma de la curva actual. */
    fun setBandCount(context: Context, count: Int) {
        if (count !in EqDsp.BAND_COUNTS || count == bandCountValue) return
        val route = cachedRoute ?: routeKey(context)
        // Si ya había curva guardada para ese conteo, se recupera; si no,
        // se interpola la curva actual a las nuevas frecuencias.
        val prefs = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
        val hasSaved = prefs.getString("eq_dsp_${route}_$count", null) != null
        gainsDb = if (hasSaved) {
            readGains(context, route, count)
        } else {
            interpolateCurve(EqDsp.frequenciesFor(bandCountValue), gainsDb, count)
        }
        bandCountValue = count
        pushToDsp()
        saveSoon(context)
    }

    private fun interpolateCurve(
        fromFreqs: FloatArray,
        fromGains: FloatArray,
        count: Int
    ): FloatArray {
        val freqs = EqDsp.frequenciesFor(count)
        return FloatArray(count) { i ->
            val f = freqs[i]
            when {
                f <= fromFreqs.first() -> fromGains.first()
                f >= fromFreqs.last() -> fromGains.last()
                else -> {
                    var j = 0
                    while (j < fromFreqs.size - 2 && fromFreqs[j + 1] < f) j++
                    val t = (log2(f / fromFreqs[j]) / log2(fromFreqs[j + 1] / fromFreqs[j]))
                        .coerceIn(0f, 1f)
                    fromGains[j] + (fromGains[j + 1] - fromGains[j]) * t
                }
            }.coerceIn(-EqDsp.MAX_GAIN_DB, EqDsp.MAX_GAIN_DB)
        }
    }

    fun applyPreset(context: Context, name: String) {
        val (anchors, bass) = presets[name] ?: return
        gainsDb = EqDsp.presetGains(anchors, bandCountValue)
        eqEnabled = true
        pushToDsp()
        if (bass != null) {
            setBassStrength(context, bass, saveNow = false)
            if (name == "Plano") setVirtualizerStrength(context, 0, saveNow = false)
        }
        save(context)
    }

    // ---------- Efectos del sistema ----------
    fun setBassStrength(context: Context, strength: Int, saveNow: Boolean = true) {
        bassStrength = strength.coerceIn(0, 1000)
        applyEffectStrengths()
        if (saveNow) saveSoon(context)
    }

    fun setVirtualizerStrength(context: Context, strength: Int, saveNow: Boolean = true) {
        virtStrength = strength.coerceIn(0, 1000)
        applyEffectStrengths()
        if (saveNow) saveSoon(context)
    }

    fun getBassStrength(): Int = bassStrength
    fun getVirtualizerStrength(): Int = virtStrength

    private fun applyEffectStrengths() {
        // La fuerza se fija ANTES de encender cada efecto (bug de 1.2).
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
    }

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
            prefs.edit()
                .putInt(Prefs.EQ_BAND_COUNT, bandCountValue)
                .putBoolean("eq_enabled_$route", eqEnabled)
                .putString(
                    "eq_dsp_${route}_$bandCountValue",
                    gainsDb.joinToString(",") { String.format("%.1f", it) }
                )
                .putInt("eq_bass_strength_$route", bassStrength)
                .putInt("eq_virt_strength_$route", virtStrength)
                .putBoolean("eq_bass_$route", bassStrength > 0)
                .putBoolean("eq_virt_$route", virtStrength > 0)
                .apply()
        } catch (e: Throwable) { }
    }

    /** Llamar cuando cambia la salida de audio para cargar su ecualizador. */
    fun onRouteChanged(context: Context) {
        load(context)
    }

    @Synchronized
    fun release() {
        releaseEffects()
        sessionId = 0
    }

    private fun releaseEffects() {
        try { bassBoost?.release() } catch (e: Exception) { }
        try { virtualizer?.release() } catch (e: Exception) { }
        bassBoost = null; virtualizer = null
    }
}
