package com.lucrezia.fotolocale

import android.graphics.Bitmap
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.palette.graphics.Palette

// Rubik variable font: the weight axis is picked per FontWeight automatically.
val Rubik = FontFamily(
    Font(R.font.rubik, weight = FontWeight.Normal),
    Font(R.font.rubik, weight = FontWeight.Medium),
    Font(R.font.rubik, weight = FontWeight.SemiBold),
    Font(R.font.rubik, weight = FontWeight.Bold)
)

fun rubikTypography(): Typography {
    val d = Typography()
    return Typography(
        displayLarge = d.displayLarge.copy(fontFamily = Rubik),
        displayMedium = d.displayMedium.copy(fontFamily = Rubik),
        displaySmall = d.displaySmall.copy(fontFamily = Rubik),
        headlineLarge = d.headlineLarge.copy(fontFamily = Rubik),
        headlineMedium = d.headlineMedium.copy(fontFamily = Rubik),
        headlineSmall = d.headlineSmall.copy(fontFamily = Rubik),
        titleLarge = d.titleLarge.copy(fontFamily = Rubik),
        titleMedium = d.titleMedium.copy(fontFamily = Rubik),
        titleSmall = d.titleSmall.copy(fontFamily = Rubik),
        bodyLarge = d.bodyLarge.copy(fontFamily = Rubik),
        bodyMedium = d.bodyMedium.copy(fontFamily = Rubik),
        bodySmall = d.bodySmall.copy(fontFamily = Rubik),
        labelLarge = d.labelLarge.copy(fontFamily = Rubik),
        labelMedium = d.labelMedium.copy(fontFamily = Rubik),
        labelSmall = d.labelSmall.copy(fontFamily = Rubik)
    )
}

fun onColorFor(c: Color): Color =
    if (c.luminance() > 0.5f) Color(0xFF181818) else Color.White

fun colorToLong(c: Color): Long = c.toArgb().toLong() and 0xFFFFFFFFL

/**
 * Builds a full Material color scheme out of exactly four colors:
 * primary, secondary, tertiary, background.
 */
fun customScheme(colors: List<Color>): ColorScheme {
    val p = colors.getOrElse(0) { Color(0xFF4A6FA5) }
    val s = colors.getOrElse(1) { p }
    val t = colors.getOrElse(2) { s }
    val bg = colors.getOrElse(3) { Color.White }

    val dark = bg.luminance() < 0.5f
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val pc = lerp(bg, p, 0.30f)
    val sc = lerp(bg, s, 0.25f)
    val tc = lerp(bg, t, 0.25f)

    return base.copy(
        primary = p, onPrimary = onColorFor(p),
        primaryContainer = pc, onPrimaryContainer = onColorFor(pc),
        secondary = s, onSecondary = onColorFor(s),
        secondaryContainer = sc, onSecondaryContainer = onColorFor(sc),
        tertiary = t, onTertiary = onColorFor(t),
        tertiaryContainer = tc, onTertiaryContainer = onColorFor(tc),
        background = bg, onBackground = onColorFor(bg),
        surface = lerp(bg, if (dark) Color.White else Color.Black, 0.03f),
        onSurface = onColorFor(bg),
        surfaceVariant = lerp(bg, p, 0.10f),
        onSurfaceVariant = onColorFor(bg).copy(alpha = 0.75f),
        surfaceContainerLowest = bg,
        surfaceContainerLow = lerp(bg, p, 0.04f),
        surfaceContainer = lerp(bg, p, 0.06f),
        surfaceContainerHigh = lerp(bg, p, 0.10f),
        surfaceContainerHighest = lerp(bg, p, 0.14f),
        outline = onColorFor(bg).copy(alpha = 0.40f),
        outlineVariant = onColorFor(bg).copy(alpha = 0.20f)
    )
}

/**
 * On-device palette extraction from an image (androidx.palette, fully local).
 * Returns three named palette options, each of four colors
 * (primary, secondary, tertiary, background).
 */
fun extractPaletteOptions(bmp: Bitmap): List<Pair<String, List<Long>>> {
    val p = Palette.from(bmp).maximumColorCount(24).generate()
    fun sw(s: Palette.Swatch?, fallback: Long): Long =
        s?.rgb?.let { 0xFF000000L or (it.toLong() and 0xFFFFFFL) } ?: fallback

    val vibrant = sw(p.vibrantSwatch, 0xFF4A6FA5L)
    val lightVibrant = sw(p.lightVibrantSwatch, 0xFF9BB8D3L)
    val darkVibrant = sw(p.darkVibrantSwatch, 0xFF2C4870L)
    val muted = sw(p.mutedSwatch, 0xFF7A8B7FL)
    val lightMuted = sw(p.lightMutedSwatch, 0xFFEFEAE2L)
    val darkMuted = sw(p.darkMutedSwatch, 0xFF25302AL)

    fun lighten(c: Long): Long = colorToLong(lerp(Color(c), Color.White, 0.85f))

    return listOf(
        "Vivid light" to listOf(vibrant, darkVibrant, lightVibrant, lighten(lightMuted)),
        "Soft light" to listOf(muted, darkMuted, lightVibrant, lighten(lightMuted)),
        "Dark" to listOf(vibrant, lightVibrant, muted, darkMuted)
    )
}
