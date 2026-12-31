package com.mobiinfer.demo

import android.os.Build
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.*

private enum class Palette(val title: String, val light: Color, val dark: Color, val complement: Color) {
    Apricot("Tangerine", Color(0xFF934732), Color(0xFFFFB49D), Color(0xFF705A1B)),
    Pine("Forest", Color(0xFF25694C), Color(0xFF94D8B1), Color(0xFF306378)),
    Tide("Ocean", Color(0xFF245E90), Color(0xFF9CCCFF), Color(0xFF675092)),
    Gold("Amber", Color(0xFF835500), Color(0xFFF9BD59), Color(0xFF71523E));

    fun colors(night: Boolean): ColorScheme {
        val ink = lerp(Color(0xFF141318), light, .13f)
        val paper = lerp(Color.White, dark, .08f)
        val bg = if (night) ink else paper
        val fg = if (night) paper else ink
        val accent = if (night) dark else light
        val contrast = if (night) ink else Color.White
        val tint = lerp(bg, dark, if (night) .23f else .52f)
        val secondary = lerp(accent, fg, .35f)
        val third = if (night) lerp(complement, paper, .67f) else complement
        fun tone(level: Float) = lerp(bg, if (night) dark else light, level)
        return (if (night) darkColorScheme() else lightColorScheme()).copy(
            primary = accent, onPrimary = contrast, primaryContainer = tint,
            onPrimaryContainer = lerp(fg, accent, .36f),
            secondary = secondary, onSecondary = contrast, secondaryContainer = tone(.16f),
            onSecondaryContainer = fg, tertiary = third, onTertiary = contrast,
            tertiaryContainer = lerp(bg, third, .16f), onTertiaryContainer = fg,
            background = bg, onBackground = fg, surface = bg, onSurface = fg, surfaceTint = accent,
            surfaceBright = if (night) tone(.18f) else Color.White,
            surfaceDim = if (night) lerp(bg, Color.Black, .2f) else tone(.18f),
            surfaceContainerLowest = if (night) lerp(bg, Color.Black, .24f) else Color.White,
            surfaceContainerLow = tone(.045f), surfaceContainer = tone(.08f),
            surfaceContainerHigh = tone(.115f), surfaceContainerHighest = tone(.15f),
            surfaceVariant = tone(.13f), onSurfaceVariant = lerp(fg, bg, .26f),
            outline = lerp(fg, bg, .48f), outlineVariant = lerp(fg, bg, .80f),
            inverseSurface = fg, inverseOnSurface = bg, inversePrimary = if (night) light else dark
        )
    }
}

private val weights = Typography().let {
    it.copy(displaySmall = it.displaySmall.copy(fontWeight = FontWeight.SemiBold),
        headlineMedium = it.headlineMedium.copy(fontWeight = FontWeight.Bold),
        headlineSmall = it.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
        titleLarge = it.titleLarge.copy(fontWeight = FontWeight.Medium))
}

@Composable
internal fun AgentTheme(content: @Composable (() -> Unit) -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("appearance", 0) }
    var mode by remember { mutableIntStateOf(prefs.getInt("mode", 0)) }
    var palette by remember { mutableIntStateOf(prefs.getInt("palette", 0)) }
    var dialog by remember { mutableStateOf(false) }
    val dark = when (mode) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
    val view = LocalView.current
    val window = (context as? android.app.Activity)?.window
    if (window != null) DisposableEffect(window, view, dark) {
        val bars = WindowCompat.getInsetsController(window, view)
        bars.isAppearanceLightStatusBars = !dark
        bars.isAppearanceLightNavigationBars = !dark
        onDispose { }
    }
    val colors = if (palette == -1 && Build.VERSION.SDK_INT >= 31) {
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else remember(palette, dark) { (Palette.entries.getOrNull(palette) ?: Palette.Apricot).colors(dark) }
    MaterialTheme(
        colorScheme = colors, typography = weights,
        shapes = Shapes(RoundedCornerShape(8.dp), RoundedCornerShape(12.dp),
            RoundedCornerShape(16.dp), RoundedCornerShape(20.dp), RoundedCornerShape(28.dp))
    ) {
        content { dialog = true }
        if (dialog) AlertDialog(
            onDismissRequest = { dialog = false }, title = { Text("Appearance") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    listOf("System", "Light", "Dark").forEachIndexed { index, label ->
                        ListItem(headlineContent = { Text(label) },
                            modifier = Modifier.selectable(mode == index, role = Role.RadioButton) {
                                mode = index
                                prefs.edit().putInt("mode", index).apply()
                            },
                            leadingContent = { RadioButton(mode == index, null) }, colors = ListItemDefaults.colors(containerColor = Color.Transparent))
                    }
                    HorizontalDivider()
                    Spacer(Modifier.height(8.dp))
                    fun select(index: Int) {
                        palette = index
                        prefs.edit().putInt("palette", index).apply()
                    }
                    Palette.entries.forEachIndexed { index, preset ->
                        TextButton({ select(index) }, Modifier.fillMaxWidth()) {
                            Canvas(Modifier.size(24.dp)) { drawCircle(if (dark) preset.dark else preset.light) }
                            Spacer(Modifier.width(12.dp))
                            Text(preset.title, Modifier.weight(1f))
                            if (index == palette) Text("Selected")
                        }
                    }
                    if (Build.VERSION.SDK_INT >= 31) TextButton({ select(-1) }) {
                        Text(if (palette == -1) "Wallpaper colors ✓" else "Wallpaper colors")
                    }
                }
            },
            confirmButton = { TextButton({ dialog = false }) { Text("Done") } })
    }
}

internal fun AnimatedContentTransitionScope<Page>.pageMotion(): ContentTransform {
    val step = if (targetState.ordinal > initialState.ordinal) 1 else -1
    val ease = CubicBezierEasing(.2f, 0f, 0f, 1f)
    return (slideInHorizontally(tween(400, easing = ease)) { step * it / 4 } +
        fadeIn(tween(300))) togetherWith (slideOutHorizontally(tween(300, easing = ease)) {
        -step * it / 5
    } + fadeOut(tween(180)))
}

// A scalloped seal around a four-point spark. Only running work sets it in motion.
@Composable
internal fun AgentMark(running: Boolean, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val angle = if (running) rememberInfiniteTransition(label = "Agent working").animateFloat(
        0f, 360f, infiniteRepeatable(tween(12000, easing = LinearEasing)), label = "Petals"
    ) else null
    Canvas(modifier) {
        val r = size.minDimension / 2
        rotate(angle?.value ?: 0f) {
            val flower = Path()
            for (i in 0..180) {
                val a = i * PI / 90
                val radius = r * (.93 + .07 * cos(10 * a))
                val x = center.x + (radius * cos(a)).toFloat()
                val y = center.y + (radius * sin(a)).toFloat()
                if (i == 0) flower.moveTo(x, y) else flower.lineTo(x, y)
            }
            flower.close()
            drawPath(flower, colors.primaryContainer)
        }
        val spark = Path().apply {
            moveTo(r, r * .34f)
            quadraticTo(r * 1.06f, r * .94f, r * 1.64f, r)
            quadraticTo(r * 1.06f, r * 1.06f, r, r * 1.66f)
            quadraticTo(r * .94f, r * 1.06f, r * .36f, r)
            quadraticTo(r * .94f, r * .94f, r, r * .34f)
        }
        drawPath(spark, colors.primary)
        drawCircle(colors.tertiary, r * .09f, Offset(r * 1.4f, r * .59f))
    }
}
