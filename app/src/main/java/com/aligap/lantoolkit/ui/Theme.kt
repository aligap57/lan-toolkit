package com.aligap.lantoolkit.ui

import android.app.Activity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.aligap.lantoolkit.R

/**
 * Colours taken from Music Tag Fixer 1.53 (aligap57/music-tag-fixer, AccentColor.kt + AccentUi.kt):
 * the "Blue" accent preset seed #1986E3 run through MTF's deep (AMOLED) tonal recipe, plus MTF's metallic silver border brush.
 */
object Mtf {
    val Seed = Color(0xFF1986E3)        // AccentColor.PRESETS "blue"
    val GradTop = Color(0xFF34629B)     // deepTones.gradTop  (tone 41)
    val GradMid = Color(0xFF183150)     // deepTones.gradMid  (tone 20)
    val GradBottom = Color(0xFF102A49)  // deepTones.gradBottom (tone 17)
    val Accent = Color(0xFF6BA4F5)      // deepTones.accentText = dark-theme primary (tone 67)
    val OnAccent = Color(0xFF012444)    // roles.onPrimary (tone 14)
    val ChipFill = Color(0xFF183150)    // deepTones.chipFill = primaryContainer
    val OnChip = Color(0xFFD6E2FE)      // roles.onPrimaryContainer (tone 90)
    val Highlight = Color(0xFFA5ABB9)   // deepTones.highlight
    val Danger = Color(0xFFFF6B6B)
    val Ok = Color(0xFF4CD787)
    val Warn = Color(0xFFFFC857)
}

/** MTF 1.51 brushed-metal silver (light top-left fading to darker bottom-right). */
val MetallicSilverBrush: Brush = Brush.linearGradient(
    0.00f to Color(0xFFE6E9ED), 0.30f to Color(0xFF9AA1AA), 0.62f to Color(0xFF5E646C), 0.82f to Color(0xFFC9CED4), 1.00f to Color(0xFF7C828A),
    start = Offset.Zero, end = Offset.Infinite,
)
val BlueGlossBrush: Brush = Brush.verticalGradient(0f to Mtf.GradTop, 0.5f to Mtf.GradMid, 1f to Mtf.GradBottom)
val CardBrush: Brush = Brush.verticalGradient(listOf(Color(0xFF15171B), Color(0xFF0B0C0E), Color(0xFF060607)))
val SheenBrush: Brush = Brush.verticalGradient(0f to Color.White.copy(alpha = 0.10f), 0.35f to Color.White.copy(alpha = 0.025f), 0.36f to Color.Transparent, 1f to Color.Transparent)
val HeaderBrush: Brush = Brush.verticalGradient(listOf(Color(0xFF24272D), Color(0xFF111215), Color(0xFF050506)))

val Vazirmatn = FontFamily(Font(R.font.vazirmatn_regular, FontWeight.Normal), Font(R.font.vazirmatn_medium, FontWeight.Medium), Font(R.font.vazirmatn_bold, FontWeight.Bold))

private val AppTypography = Typography().let { t ->
    fun TextStyle.v(w: FontWeight? = null) = copy(fontFamily = Vazirmatn, fontWeight = w ?: fontWeight)
    Typography(
        displayLarge = t.displayLarge.v(), displayMedium = t.displayMedium.v(), displaySmall = t.displaySmall.v(),
        headlineLarge = t.headlineLarge.v(FontWeight.Bold), headlineMedium = t.headlineMedium.v(FontWeight.Bold), headlineSmall = t.headlineSmall.v(FontWeight.Bold),
        titleLarge = t.titleLarge.v(FontWeight.Bold).copy(fontSize = 21.sp), titleMedium = t.titleMedium.v(FontWeight.Medium), titleSmall = t.titleSmall.v(FontWeight.Medium),
        bodyLarge = t.bodyLarge.v(), bodyMedium = t.bodyMedium.v(), bodySmall = t.bodySmall.v(),
        labelLarge = t.labelLarge.v(FontWeight.Medium), labelMedium = t.labelMedium.v(FontWeight.Medium), labelSmall = t.labelSmall.v(FontWeight.Medium),
    )
}

private val AmoledScheme = darkColorScheme(
    primary = Mtf.Accent, onPrimary = Mtf.OnAccent, primaryContainer = Mtf.ChipFill, onPrimaryContainer = Mtf.OnChip,
    secondary = Mtf.Accent, onSecondary = Mtf.OnAccent, secondaryContainer = Mtf.ChipFill, onSecondaryContainer = Mtf.OnChip,
    tertiary = Color(0xFF9FC3FF), onTertiary = Color(0xFF00213F),
    background = Color.Black, onBackground = Color(0xFFF4F4F6), surface = Color.Black, onSurface = Color(0xFFF4F4F6),
    surfaceVariant = Color(0xFF161618), onSurfaceVariant = Color(0xFFC9C8CF),
    surfaceContainerLowest = Color.Black, surfaceContainerLow = Color(0xFF0A0A0B), surfaceContainer = Color(0xFF0F0F11),
    surfaceContainerHigh = Color(0xFF151517), surfaceContainerHighest = Color(0xFF1C1C1F),
    outline = Color(0xFF8A8D98), outlineVariant = Color(0xFF2E2F33), error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    inverseSurface = Color(0xFFF1F0F5), inverseOnSurface = Color.Black, inversePrimary = Mtf.GradTop, scrim = Color.Black,
)

@Composable
fun LanTheme(content: @Composable () -> Unit) {
    val view = LocalView.current
    if (!view.isInEditMode) SideEffect {
        (view.context as? Activity)?.window?.let { w ->
            @Suppress("DEPRECATION") run { w.statusBarColor = Color.Black.toArgb(); w.navigationBarColor = Color.Black.toArgb() }
            WindowCompat.getInsetsController(w, view).apply { isAppearanceLightStatusBars = false; isAppearanceLightNavigationBars = false }
        }
    }
    MaterialTheme(colorScheme = AmoledScheme, typography = AppTypography,
        shapes = Shapes(small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(16.dp), large = RoundedCornerShape(22.dp)), content = content)
}

fun Modifier.metallicBorder(shape: Shape, width: Dp = 1.25.dp) = this.border(BorderStroke(width, MetallicSilverBrush), shape)

/** Glossy metallic card: dark graphite gradient, glass sheen on the top third, silver rim. */
@Composable
fun MetalCard(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, padding: Dp = 14.dp, shape: Shape = RoundedCornerShape(18.dp), content: @Composable ColumnScope.() -> Unit) {
    Box(modifier.clip(shape).background(CardBrush).metallicBorder(shape).let { if (onClick != null) it.clickable(onClick = onClick) else it }) {
        Box(Modifier.matchParentSize().background(SheenBrush))
        Column(Modifier.padding(padding), content = content)
    }
}


/** MTF-style filled button: blue gradient (tone 41 → 20 → 17), white text, silver border. */
@Composable
fun MetalButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true, danger: Boolean = false) {
    val shape = RoundedCornerShape(50)
    val fill = if (!enabled) Brush.verticalGradient(listOf(Color(0xFF1A1A1C), Color(0xFF141416)))
        else if (danger) Brush.verticalGradient(listOf(Color(0xFF8E3434), Color(0xFF4A1515), Color(0xFF3A1010))) else BlueGlossBrush
    Button(onClick = onClick, enabled = enabled, shape = shape, modifier = modifier.background(fill, shape).metallicBorder(shape),
        colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent, contentColor = Color.White, disabledContainerColor = Color.Transparent, disabledContentColor = Color(0xFF8A8A8E)),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp)) {
        if (icon != null) { Icon(icon, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)) }
        Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Secondary button: near-black (#131313) with silver border (MTF SecondaryDarkButton). */
@Composable
fun MetalOutlinedButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true) {
    val shape = RoundedCornerShape(50)
    Button(onClick = onClick, enabled = enabled, shape = shape, modifier = modifier.metallicBorder(shape),
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF131313), contentColor = Color.White, disabledContainerColor = Color(0xFF0C0C0C), disabledContentColor = Color(0xFF7A7A7E)),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        if (icon != null) { Icon(icon, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)) }
        Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Circular glossy icon badge (blue gradient + silver rim). */
@Composable
fun IconBadge(icon: ImageVector, modifier: Modifier = Modifier, size: Dp = 42.dp, tint: Color = Color.White, brush: Brush = BlueGlossBrush) {
    Box(modifier.size(size).clip(CircleShape).background(brush).metallicBorder(CircleShape, 1.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.size(size).background(Brush.verticalGradient(0f to Color.White.copy(alpha = 0.22f), 0.45f to Color.Transparent)))
        Icon(icon, null, tint = tint, modifier = Modifier.size(size * 0.52f))
    }
}

/** Brushed-metal header strip used by top bars. */
@Composable
fun MetalHeaderBox(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    Box(modifier.fillMaxWidth().background(HeaderBrush)) {
        content()
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(1.dp).background(MetallicSilverBrush))
    }
}

@Composable
fun Chip(text: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(50)
    Box(modifier.clip(shape).background(if (selected) Mtf.ChipFill else Color(0xFF0E0E10))
        .let { if (selected) it.border(1.25.dp, Mtf.Accent.copy(alpha = 0.9f), shape) else it.metallicBorder(shape) }
        .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 7.dp)) {
        Text(text, color = if (selected) Mtf.OnChip else Color(0xFFDADBE0), style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text.uppercase(), modifier.padding(start = 4.dp, top = 14.dp, bottom = 6.dp), color = Mtf.Accent, style = MaterialTheme.typography.labelLarge, letterSpacing = 1.2.sp)
}

@Composable
fun KeyValue(k: String, v: String?, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(k, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(0.42f))
        Text(v ?: "—", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(0.58f))
    }
}

@Composable
fun RowScope.Gap(w: Dp = 8.dp) = Spacer(Modifier.width(w))
@Composable
fun ColumnScope.VGap(h: Dp = 8.dp) = Spacer(Modifier.height(h))
