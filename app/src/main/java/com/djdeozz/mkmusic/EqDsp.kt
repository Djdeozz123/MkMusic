package com.djdeozz.mkmusic

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Ecualizador DSP propio de MkMusic (filtros biquad "peaking" en cascada),
 * insertado como AudioProcessor de ExoPlayer.
 *
 * Por qué propio: el Equalizer del sistema tiene bandas fijas (normalmente
 * 5) y Luis pidió poder elegir 5, 10, 15 o 30 bandas. Con DSP propio el
 * conteo es libre y el sonido es el mismo en cualquier teléfono.
 *
 * Ligero para el Galaxy A10:
 * - Sin asignaciones dentro del bucle de audio (buffers y estados reutilizados).
 * - Coeficientes recalculados solo cuando cambian los ajustes o el sample rate.
 * - Si está plano/apagado, solo copia el buffer (bypass), sin filtrar.
 * - Preamp automático con headroom para no saturar al subir bandas.
 * - Todo protegido: si algo fallara, el audio pasa sin procesar.
 */
object EqDsp {

    val BAND_COUNTS = listOf(5, 10, 15, 30)
    const val MAX_GAIN_DB = 12f

    /** Estado inmutable que lee el hilo de audio (sin bloqueos). */
    class Snapshot(
        val version: Long,
        val enabled: Boolean,
        val freqs: FloatArray,
        val gainsDb: FloatArray
    ) {
        val isFlat: Boolean get() = !enabled || gainsDb.all { it == 0f }
    }

    @Volatile
    var snapshot: Snapshot = Snapshot(0L, true, frequenciesFor(5), FloatArray(5))
        private set

    private var versionCounter = 0L

    /** Frecuencias centrales logarítmicas según el número de bandas. */
    fun frequenciesFor(count: Int): FloatArray {
        if (count == 5) return floatArrayOf(60f, 230f, 910f, 3600f, 14000f)
        val low = 31f
        val high = 16000f
        return FloatArray(count) { i ->
            low * (high / low).pow(i.toFloat() / (count - 1))
        }
    }

    fun freqLabel(hz: Float): String = when {
        hz < 1000f -> "${hz.toInt()} Hz"
        hz < 10000f -> String.format("%.1f kHz", hz / 1000f).replace(".0", "")
        else -> "${(hz / 1000f).toInt()} kHz"
    }

    @Synchronized
    fun update(enabled: Boolean, gainsDb: FloatArray) {
        val count = if (gainsDb.size in BAND_COUNTS) gainsDb.size else 5
        val gains = FloatArray(count) { i ->
            (gainsDb.getOrNull(i) ?: 0f).coerceIn(-MAX_GAIN_DB, MAX_GAIN_DB)
        }
        versionCounter++
        snapshot = Snapshot(versionCounter, enabled, frequenciesFor(count), gains)
    }

    /**
     * Curva de un preajuste definida en frecuencias ancla, interpolada en
     * escala logarítmica a las bandas elegidas (5/10/15/30 suenan igual).
     */
    fun presetGains(anchorsDb: FloatArray, count: Int): FloatArray {
        val anchorFreqs = floatArrayOf(31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
        val freqs = frequenciesFor(count)
        return FloatArray(count) { i ->
            val f = freqs[i]
            when {
                f <= anchorFreqs.first() -> anchorsDb.first()
                f >= anchorFreqs.last() -> anchorsDb.last()
                else -> {
                    var j = 0
                    while (j < anchorFreqs.size - 2 && anchorFreqs[j + 1] < f) j++
                    val t = (log2(f / anchorFreqs[j]) / log2(anchorFreqs[j + 1] / anchorFreqs[j]))
                        .coerceIn(0f, 1f)
                    anchorsDb[j] + (anchorsDb[j + 1] - anchorsDb[j]) * t
                }
            }.coerceIn(-MAX_GAIN_DB, MAX_GAIN_DB)
        }
    }
}

/** AudioProcessor que aplica el EQ DSP al PCM que sale de ExoPlayer. */
class EqAudioProcessor : AudioProcessor {

    private var inputFormat: AudioProcessor.AudioFormat = AudioProcessor.AudioFormat.NOT_SET
    private var outputBuffer: ByteBuffer = AudioProcessor.EMPTY_BUFFER
    private var outputReady = false
    private var ended = false

    // Coeficientes y estado por banda/canal, reutilizados entre buffers.
    private var coeffVersion = -1L
    private var coeffSampleRate = 0
    private var b0 = FloatArray(0)
    private var b1 = FloatArray(0)
    private var b2 = FloatArray(0)
    private var a1 = FloatArray(0)
    private var a2 = FloatArray(0)
    private var state = FloatArray(0) // [banda][canal][x1,x2,y1,y2]
    private var preamp = 1f

    override fun configure(
        inputAudioFormat: AudioProcessor.AudioFormat
    ): AudioProcessor.AudioFormat {
        inputFormat = inputAudioFormat
        coeffVersion = -1L // recalcular con el nuevo sample rate
        return inputAudioFormat
    }

    override fun isActive(): Boolean {
        // Activo siempre que el formato sea PCM procesable: así encender el
        // EQ a mitad de canción se escucha al instante (si está plano, el
        // proceso es solo copiar el buffer, costo mínimo).
        return inputFormat != AudioProcessor.AudioFormat.NOT_SET &&
            (inputFormat.encoding == C.ENCODING_PCM_16BIT ||
                inputFormat.encoding == C.ENCODING_PCM_FLOAT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        ensureOutputCapacity(remaining)
        try {
            val snap = EqDsp.snapshot
            if (snap.isFlat) {
                outputBuffer.put(inputBuffer)
            } else {
                process(inputBuffer, snap)
            }
        } catch (e: Throwable) {
            // Jamás dejar la música muda por el EQ: pasar el audio tal cual.
            try {
                outputBuffer.clear()
                outputBuffer.put(inputBuffer)
            } catch (ignored: Throwable) {
                outputBuffer.clear()
            }
        }
        outputBuffer.flip()
        outputReady = true
    }

    override fun queueEndOfStream() {
        ended = true
    }

    override fun getOutput(): ByteBuffer {
        // Se devuelve el buffer reutilizable: la cadena lo consume antes de
        // pedir el siguiente, así no se asigna memoria por cada bloque.
        if (!outputReady) return AudioProcessor.EMPTY_BUFFER
        outputReady = false
        return outputBuffer
    }

    override fun isEnded(): Boolean = ended && !outputReady

    override fun flush() {
        outputReady = false
        ended = false
        state.fill(0f)
    }

    override fun reset() {
        flush()
        inputFormat = AudioProcessor.AudioFormat.NOT_SET
        coeffVersion = -1L
    }

    private fun ensureOutputCapacity(size: Int) {
        if (outputBuffer.capacity() < size) {
            outputBuffer = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
        } else {
            outputBuffer.clear()
        }
    }

    private fun ensureCoefficients(snap: EqDsp.Snapshot) {
        val sampleRate = inputFormat.sampleRate
        if (coeffVersion == snap.version && coeffSampleRate == sampleRate) return
        val bands = snap.freqs.size
        val channels = inputFormat.channelCount.coerceAtLeast(1)
        b0 = FloatArray(bands); b1 = FloatArray(bands); b2 = FloatArray(bands)
        a1 = FloatArray(bands); a2 = FloatArray(bands)
        state = FloatArray(bands * channels * 4)
        // Ancho de banda según separación entre bandas (en octavas).
        val spacingOctaves = if (bands > 1) {
            log2(snap.freqs[1] / snap.freqs[0]).coerceIn(0.2f, 2.5f)
        } else 1f
        val q = (sqrt(2.0.pow(spacingOctaves.toDouble())) /
            (2.0.pow(spacingOctaves.toDouble()) - 1.0)).toFloat().coerceIn(0.5f, 4f)
        var maxGain = 0f
        for (i in 0 until bands) {
            val gainDb = snap.gainsDb[i]
            if (gainDb > maxGain) maxGain = gainDb
            val freq = snap.freqs[i].coerceAtMost(sampleRate * 0.45f)
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freq / sampleRate
            val alpha = sin(w0) / (2.0 * q)
            val cosW0 = cos(w0)
            val a0 = 1.0 + alpha / a
            b0[i] = ((1.0 + alpha * a) / a0).toFloat()
            b1[i] = ((-2.0 * cosW0) / a0).toFloat()
            b2[i] = ((1.0 - alpha * a) / a0).toFloat()
            a1[i] = ((-2.0 * cosW0) / a0).toFloat()
            a2[i] = ((1.0 - alpha / a) / a0).toFloat()
        }
        // Headroom: bajar el nivel general según la banda más subida para
        // que el refuerzo no sature (clipping) en el A10.
        val headroomDb = -(maxGain * 0.7f).coerceAtMost(9f)
        preamp = 10f.pow(headroomDb / 20f)
        coeffVersion = snap.version
        coeffSampleRate = sampleRate
    }

    private fun process(input: ByteBuffer, snap: EqDsp.Snapshot) {
        ensureCoefficients(snap)
        val channels = inputFormat.channelCount.coerceAtLeast(1)
        val bands = b0.size
        val isFloat = inputFormat.encoding == C.ENCODING_PCM_FLOAT
        val inOrder = input.order()
        input.order(ByteOrder.nativeOrder())
        while (input.hasRemaining()) {
            for (ch in 0 until channels) {
                if (!input.hasRemaining()) break
                var sample: Float = if (isFloat) {
                    if (input.remaining() < 4) { input.position(input.limit()); 0f }
                    else input.float
                } else {
                    if (input.remaining() < 2) { input.position(input.limit()); 0f }
                    else input.short / 32768f
                }
                sample *= preamp
                for (band in 0 until bands) {
                    if (snap.gainsDb[band] == 0f) continue
                    val base = (band * channels + ch) * 4
                    val x1 = state[base]; val x2 = state[base + 1]
                    val y1 = state[base + 2]; val y2 = state[base + 3]
                    val y = b0[band] * sample + b1[band] * x1 + b2[band] * x2 -
                        a1[band] * y1 - a2[band] * y2
                    state[base] = sample; state[base + 1] = x1
                    state[base + 2] = y; state[base + 3] = y1
                    sample = y
                }
                // Limitador suave: rodilla a partir de 0.92, techo 1.0.
                sample = when {
                    sample > 0.92f -> 0.92f + (sample - 0.92f) / (1f + (sample - 0.92f) * 4f)
                    sample < -0.92f -> -0.92f + (sample + 0.92f) / (1f - (sample + 0.92f) * 4f)
                    else -> sample
                }.coerceIn(-1f, 1f)
                if (isFloat) {
                    outputBuffer.putFloat(sample)
                } else {
                    outputBuffer.putShort((sample * 32767f).toInt().toShort())
                }
            }
        }
        input.order(inOrder)
    }
}
