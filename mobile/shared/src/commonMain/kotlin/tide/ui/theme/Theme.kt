package tide.ui.theme

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import org.jetbrains.compose.resources.Font
import tide.ThemeMode
import tide.resources.Res
import tide.resources.funnel_display_bold
import tide.resources.funnel_sans_regular
import tide.resources.funnel_sans_semibold
import tide.resources.funnel_sans_bold

/** Slint's `a.mix(b, keep)`: [keep] is how much of the receiver remains. */
fun Color.mix(other: Color, keep: Float) = Color(
    red * keep + other.red * (1 - keep),
    green * keep + other.green * (1 - keep),
    blue * keep + other.blue * (1 - keep),
    alpha * keep + other.alpha * (1 - keep),
)

/** Tide's tokens, the same values as `ui/theme.slint` on desktop. */
@Immutable
data class Palette(
    val light: Boolean, val window: Color, val chrome: Color, val surface: Color, val raised: Color, val pressed: Color,
    val outline: Color, val divider: Color, val text: Color, val muted: Color, val accent: Color, val accentInk: Color,
    val selected: Color, val selectedInk: Color, val focus: Color, val cover: Color, val coverInk: Color, val rail: Color,
    val scrim: Color, val onAccent: Color = Color(0xFFFFF8F6),
    /** The playing song's colour, when the listener lets it into every page. */
    val wash: Color? = null,
) {
    /** Text and glyphs over photographs. */
    val onPhoto = Color(0xFFFFF8F6)
    /** The top of a page coloured by its artwork, or by Tide's berry. */
    fun glow(art: Color?): Color = window.mix(art ?: wash ?: if (light) Color(0xFFCF7F78) else Color(0xFF9A4A6C), if (light) .74f else .60f)
}

/** Black, white or grey: no colour to dress a page in. */
internal val Color.plain get() = maxOf(red, green, blue) - minOf(red, green, blue) < .08f

/** Strong enough to fill a whole screen: brown and grey are not. */
internal val Color.vivid get() = maxOf(red, green, blue).let { top -> top > 0f && (top - minOf(red, green, blue)) / top > .50f }

/** The same page with its accent taken from a cover, so an album's buttons belong to the album. */
fun Palette.dressed(art: Color?): Palette {
    if (art == null) return this
    val accent = if (light) art.mix(Color.Black, .66f) else if (art.plain) Color(0xFFEFE7E1) else art.mix(Color.White, .50f)
    return copy(accent = accent, accentInk = accent, focus = accent, onAccent = if (light) Color(0xFFFFFBF8) else Color(0xFF141113))
}

/** [wash] tints every surface with the playing song's colour when the listener asks for it. */
fun palette(light: Boolean, wash: Color? = null): Palette {
    fun of(own: Long, dark: Long, bright: Long, keepDark: Float, keepLight: Float) =
        if (wash == null) Color(own) else if (light) Color(bright).mix(wash, keepLight) else Color(dark).mix(wash, keepDark)
    fun pick(l: Long, d: Long) = if (light) l else d
    val text = Color(pick(0xFF392E33, 0xFFF2F0F1))
    val muted = Color(pick(0xFF645B66, 0xFFA3A7B0))
    return Palette(
        light = light,
        window = of(pick(0xFFF4EEE6, 0xFF0E1014), 0xFF0F0F10, 0xFFF1EFEC, .88f, .86f),
        chrome = of(pick(0xFFEEE5DB, 0xFF13161B), 0xFF151516, 0xFFEBE8E4, .87f, .85f),
        surface = of(pick(0xFFF9F4EE, 0xFF191C22), 0xFF1B1B1D, 0xFFF8F6F4, .84f, .90f),
        raised = of(pick(0xFFF4EDE5, 0xFF1D2128), 0xFF202022, 0xFFF2EFEC, .80f, .86f),
        pressed = of(pick(0xFFDBC9C2, 0xFF2C2730), 0xFF2D2D2F, 0xFFDAD4CF, .82f, .88f),
        outline = of(pick(0xFFDED0C4, 0xFF2A2F38), 0xFF2E2E31, 0xFFDCD7D2, .88f, .90f),
        divider = of(pick(0xFFE1D7CE, 0xFF22262E), 0xFF272729, 0xFFDFDBD7, .90f, .91f),
        text = text,
        muted = if (wash == null) muted else muted.mix(text, if (light) .42f else .55f),
        accent = Color(pick(0xFFB45448, 0xFFC43F68)),
        // A shade deeper than desktop's #985955 so small text keeps 4.5:1 on coloured page tops.
        accentInk = Color(pick(0xFF8C4B46, 0xFFEC9AB4)),
        selected = if (wash == null) Color(pick(0xFFE8D5CB, 0xFF2E2029)) else of(0, 0xFF1B1B1D, 0xFFF8F6F4, .76f, .82f),
        selectedInk = if (wash == null) Color(pick(0xFF88463E, 0xFFF2B7C8)) else text,
        focus = Color(pick(0xFF68465D, 0xFFE88AA6)),
        cover = of(pick(0xFFE0D1C9, 0xFF262329), 0xFF2D2D2F, 0xFFDAD4CF, .86f, .90f),
        coverInk = Color(pick(0xFF956A61, 0xFFC4879A)),
        rail = Color(pick(0xFFB7A599, 0xFF3D414A)).let { if (wash == null) it else it.mix(wash, .9f) },
        scrim = Color(pick(0x52000000, 0x8C000000)),
        wash = wash,
    ).dressed(wash)
}

/** The full player's colours: white on dark over the cover, with one light accent taken from [art]. */
fun playerPalette(art: Color?): Palette {
    val base = palette(false)
    // A cover without colour gets a warm white: grey would look switched off.
    val tint = if (art != null && art.plain) Color(0xFFEFE7E1) else (art ?: Color(0xFFD9698C)).mix(Color.White, .46f)
    val text = Color(0xFFFAF7F5)
    return Palette(
        light = false, window = (art ?: Color(0xFF7D3A55)).mix(Color(0xFF0B0B0D), .24f), chrome = base.chrome, surface = base.surface,
        raised = (art ?: Color(0xFF7D3A55)).mix(Color(0xFF17171A), .22f), pressed = base.pressed, outline = base.outline, divider = base.divider,
        text = text, muted = text.copy(alpha = .70f), accent = tint, accentInk = tint, selected = text.copy(alpha = .12f), selectedInk = text,
        focus = tint, cover = base.cover, coverInk = base.coverInk, rail = text.copy(alpha = .24f), scrim = base.scrim, onAccent = Color(0xFF151214),
    )
}

/** The lyrics page: white on the cover's own colours. */
fun lyricsPalette(art: Color?): Palette {
    val ground = (if (art != null && art.plain) Color(0xFF6E6862) else art ?: Color(0xFFB0506F)).mix(Color.Black, .80f)
    return playerPalette(art).copy(
        window = ground, raised = ground.mix(Color.Black, .80f), accent = Color.White, accentInk = Color.White, onAccent = Color(0xFF151214),
        muted = Color.White.copy(alpha = .78f), rail = Color.White.copy(alpha = .26f), focus = Color.White,
    )
}

/** Placeholder art: a stable pair per title instead of a grey square. */
val ArtGradients = listOf(
    Color(0xFFC43F68) to Color(0xFF6A3FB5), Color(0xFF2F6FD6) to Color(0xFF45B8E0), Color(0xFFF0904A) to Color(0xFFD9475A),
    Color(0xFF0F7F73) to Color(0xFF4CB98A), Color(0xFF8A55E0) to Color(0xFF4570DC), Color(0xFFB8667F) to Color(0xFF3A5D7C),
)

/** FNV-1a, as on desktop, so the same playlist wears the same default cover everywhere. */
fun stableSeed(text: String): Int = text.encodeToByteArray().fold(-2128831035) { h, b -> (h xor (b.toInt() and 0xFF)) * 16777619 } and 0x7FFFFFFF

@Immutable
class Type(display: FontFamily, sans: FontFamily, lyrics: FontFamily) {
    private fun style(family: FontFamily, size: Int, line: Int, weight: FontWeight, tracking: TextUnit = 0.em) = TextStyle(
        fontFamily = family, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight, letterSpacing = tracking,
        // Hebrew and Arabic titles order themselves correctly inside an English page and the other way round.
        textDirection = TextDirection.Content,
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
    )
    val hero = style(display, 28, 33, FontWeight.Bold, (-.02).em)
    val page = style(display, 25, 30, FontWeight.Bold, (-.02).em)
    /** Not the display face: the small feet on its b and n look like stray dots at this size. */
    val lyric = style(lyrics, 27, 35, FontWeight.Bold, (-.015).em)
    val section = style(display, 19, 24, FontWeight.Bold, (-.01).em)
    val card = style(display, 17, 22, FontWeight.Bold, (-.005).em)
    val row = style(sans, 15, 20, FontWeight.Normal)
    val strong = style(sans, 14, 18, FontWeight.SemiBold)
    val body = style(sans, 15, 22, FontWeight.Normal)
    val meta = style(sans, 13, 17, FontWeight.Normal)
    val label = style(sans, 13, 17, FontWeight.SemiBold)
    val tiny = style(sans, 11, 14, FontWeight.SemiBold)
    val time = style(sans, 13, 16, FontWeight.Normal).copy(fontFeatureSettings = "tnum")
}

val LocalPalette = staticCompositionLocalOf<Palette> { error("TideTheme is missing") }
val LocalType = staticCompositionLocalOf<Type> { error("TideTheme is missing") }
/** False when the listener or the phone asked for less motion. */
val LocalMotion = staticCompositionLocalOf { true }

object Tide {
    val colors: Palette @Composable @ReadOnlyComposable get() = LocalPalette.current
    val type: Type @Composable @ReadOnlyComposable get() = LocalType.current
    val motion: Boolean @Composable @ReadOnlyComposable get() = LocalMotion.current
}

@Composable
fun isLight(mode: ThemeMode) = when (mode) { ThemeMode.Light -> true; ThemeMode.Dark -> false; ThemeMode.System -> !isSystemInDarkTheme() }

@Composable
fun TideTheme(light: Boolean, wash: Color? = null, motion: Boolean = true, content: @Composable () -> Unit) {
    val colors = remember(light, wash) { palette(light, wash) }
    val display = FontFamily(Font(Res.font.funnel_display_bold, FontWeight.Bold))
    val sans = FontFamily(Font(Res.font.funnel_sans_regular, FontWeight.Normal), Font(Res.font.funnel_sans_semibold, FontWeight.SemiBold))
    val lyrics = FontFamily(Font(Res.font.funnel_sans_bold, FontWeight.Bold))
    val type = remember(display, sans, lyrics) { Type(display, sans, lyrics) }
    val scheme = remember(colors) {
        (if (light) lightColorScheme() else darkColorScheme()).copy(
            primary = colors.accent, onPrimary = colors.onAccent, background = colors.window, onBackground = colors.text,
            surface = colors.surface, onSurface = colors.text, onSurfaceVariant = colors.muted, outline = colors.outline,
            secondaryContainer = colors.selected, onSecondaryContainer = colors.selectedInk, surfaceContainerHigh = colors.raised,
        )
    }
    // For the few stock parts, and screens written before this theme.
    val stock = remember(type) {
        Typography(
            displayLarge = type.hero, displayMedium = type.hero, displaySmall = type.hero, headlineLarge = type.hero, headlineMedium = type.hero, headlineSmall = type.page, titleLarge = type.section, titleMedium = type.card, titleSmall = type.strong,
            bodyLarge = type.body, bodyMedium = type.body, bodySmall = type.meta, labelLarge = type.strong, labelMedium = type.label, labelSmall = type.tiny,
        )
    }
    MaterialTheme(colorScheme = scheme, typography = stock) {
        CompositionLocalProvider(
            LocalPalette provides colors, LocalType provides type, LocalMotion provides motion,
            LocalContentColor provides colors.text, LocalTextStyle provides type.body, LocalIndication provides ripple(),
            content = content,
        )
    }
}
