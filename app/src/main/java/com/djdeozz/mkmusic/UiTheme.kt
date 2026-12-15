package com.djdeozz.mkmusic

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/**
 * Temas de color completos de MkMusic 1.4.
 *
 * Antes el "color de acento" solo cambiaba el color de unas letras. Ahora
 * cada paleta se aplica a TODA la interfaz de forma coherente: encabezado,
 * pestañas, bordes y resaltados, banner de mix, filas que suenan,
 * mini-reproductor, reproductor (botón play, barra de progreso, toggles),
 * ecualizador y ajustes, en claro y en oscuro.
 *
 * Todo es dibujo estático generado una vez por pantalla (sin trabajo por
 * frame), así que no afecta la fluidez en el A10.
 */
object UiTheme {

    data class Palette(
        val name: String,
        val primary: Int,
        val secondary: Int,
        val softLight: Int,
        val softDark: Int
    )

    val palettes: List<Palette> = listOf(
        Palette("Violeta", c("#7C3AED"), c("#EC4899"), c("#EFE9FF"), c("#2C2148")),
        Palette("Rosa", c("#DB2777"), c("#F97316"), c("#FCE7F3"), c("#3D1D2E")),
        Palette("Azul", c("#2563EB"), c("#06B6D4"), c("#DBEAFE"), c("#1E2A4A")),
        Palette("Turquesa", c("#0D9488"), c("#22C55E"), c("#CCFBF1"), c("#14332E")),
        Palette("Verde", c("#16A34A"), c("#84CC16"), c("#DCFCE7"), c("#1C3320")),
        Palette("Naranja", c("#EA580C"), c("#EAB308"), c("#FFEDD5"), c("#3A2716")),
        Palette("Rojo", c("#DC2626"), c("#F97316"), c("#FEE2E2"), c("#3A1E1E")),
        Palette("Índigo", c("#4F46E5"), c("#8B5CF6"), c("#E0E7FF"), c("#25224A"))
    )

    private fun c(hex: String): Int = Color.parseColor(hex)

    /** Paleta guardada; migra los hex de versiones anteriores. */
    fun current(context: Context): Palette {
        val saved = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
            .getString(Prefs.ACCENT, null)
        palettes.firstOrNull { it.name == saved }?.let { return it }
        // Migración: antes se guardaba el hex del acento.
        val legacy = mapOf(
            "#7C3AED" to "Violeta", "#E91E63" to "Rosa", "#0F766E" to "Turquesa",
            "#2196F3" to "Azul", "#4CAF50" to "Verde", "#9C27B0" to "Violeta",
            "#FF9800" to "Naranja"
        )
        val name = legacy[saved?.uppercase()] ?: "Violeta"
        return palettes.first { it.name == name }
    }

    fun isDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    fun primary(context: Context): Int = current(context).primary
    fun secondary(context: Context): Int = current(context).secondary

    /** Fondo suave de resaltado (pestaña activa, fila que suena, toggles). */
    fun soft(context: Context): Int {
        val p = current(context)
        return if (isDark(context)) p.softDark else p.softLight
    }

    /** Degradado principal→secundario con esquinas redondeadas. */
    fun gradient(context: Context, radiusDp: Float): GradientDrawable {
        val p = current(context)
        val density = context.resources.displayMetrics.density
        return GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(p.primary, p.secondary)
        ).apply { cornerRadius = radiusDp * density }
    }

    /** Círculo con degradado (botón play). */
    fun circleGradient(context: Context): GradientDrawable {
        val p = current(context)
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(p.primary, p.secondary)
        ).apply { shape = GradientDrawable.OVAL }
    }

    /** Píldora de fondo suave (pestañas, chips activos, fila que suena). */
    fun softPill(context: Context, radiusDp: Float): GradientDrawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(soft(context))
            cornerRadius = radiusDp * density
        }
    }

    /** Círculo suave para toggles activos del reproductor. */
    fun softCircle(context: Context): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(soft(context))
        }
}
