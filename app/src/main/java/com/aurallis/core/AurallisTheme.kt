package com.aurallis.core

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import kotlinx.coroutines.launch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * Dynamic palette matching Aurallis Core Windows v1.4.0 (theme.hpp):
 * - Dark Mode : Obsidian + Anodized Graphite + Champagne Gold
 * - Light Mode: Airy Sky-Mist Frosted-Glass + Luminous Porcelain + Pastel Champagne Gold
 */
object AurallisColors {
    var isLightMode by mutableStateOf(true)

    val BgChassis: Color get() = if (isLightMode) Color(0xFFF4F8FE) else Color(0xFF0B0E13)
    val BgHeader: Color get() = if (isLightMode) Color(0xCCFFFFFF) else Color(0xFF0F131B)
    val BgCard: Color get() = if (isLightMode) Color(0xBDFFFFFF) else Color(0xFF131822)
    val BgDialog: Color get() = if (isLightMode) Color(0xFAFCFEFF) else Color(0xFF131822)
    val BgOled: Color get() = if (isLightMode) Color(0xDBFFFFFF) else Color(0xFF080B10)
    val BgControl: Color get() = if (isLightMode) Color(0xD8FFFFFF) else Color(0xFF19202E)
    val BgControlHov: Color get() = if (isLightMode) Color(0xF5F4F9FF) else Color(0xFF212A3C)

    val BorderSubtle: Color get() = if (isLightMode) Color(0xC7CAD7EA) else Color(0xFF242D3E)
    val BorderControl: Color get() = if (isLightMode) Color(0xDBBACAE0) else Color(0xFF303C52)
    val BorderOled: Color get() = if (isLightMode) Color(0xDBC4D4EA) else Color(0xFF1E2838)

    val TextPrimary: Color get() = if (isLightMode) Color(0xFF1E283A) else Color(0xFFEEF2F7)
    val TextSecondary: Color get() = if (isLightMode) Color(0xFF56647C) else Color(0xFF94A2B8)
    val TextMuted: Color get() = if (isLightMode) Color(0xFF8290A8) else Color(0xFF5F6E86)
    val TextDisabled: Color get() = if (isLightMode) Color(0xFFA8B2C4) else Color(0xFF546074)

    val Gold: Color get() = if (isLightMode) Color(0xFFE8BE5A) else Color(0xFFD4B06C)
    val GoldBright: Color get() = if (isLightMode) Color(0xFFDFA936) else Color(0xFFEACC90)
    val GoldDim: Color get() = if (isLightMode) Color(0xFFF2D998) else Color(0xFF6C5A38)
    val GoldDarkBg: Color get() = if (isLightMode) Color(0xF0FFF9E8) else Color(0xFF2C2416)

    val Emerald: Color get() = if (isLightMode) Color(0xFF2EAD7F) else Color(0xFF34D399)
    val EmeraldBg: Color get() = if (isLightMode) Color(0xEBE8FBF4) else Color(0xFF103027)
    val EmeraldBorder: Color get() = if (isLightMode) Color(0xFF9EE2C8) else Color(0xFF267058)

    val Amber: Color get() = if (isLightMode) Color(0xFFE8A23B) else Color(0xFFEEA24A)
    val AmberBg: Color get() = if (isLightMode) Color(0xEBFFF6E4) else Color(0xFF362210)
    val AmberBorder: Color get() = if (isLightMode) Color(0xFFF2C886) else Color(0xFF7C4E22)

    val IceBlue: Color get() = if (isLightMode) Color(0xFF4B96E8) else Color(0xFF7AB2F5)
    val IceBlueBg: Color get() = if (isLightMode) Color(0xEBEAF5FF) else Color(0xFF142236)
    val IceBlueBorder: Color get() = if (isLightMode) Color(0xFFA8D0FA) else Color(0xFF304E76)

    val DangerRed: Color get() = if (isLightMode) Color(0xFFE05259) else Color(0xFFEF4444)
}

/**
 * Full-screen luminous pastel sky-mist bokeh backdrop ported directly from Aurallis Core Windows v1.4.0.
 * In Dark Mode, renders solid Obsidian chassis.
 */
@Composable
fun AurallisBackdrop(modifier: Modifier = Modifier) {
    val light = AurallisColors.isLightMode
    Canvas(modifier = modifier) {
        if (!light) {
            drawRect(color = AurallisColors.BgChassis)
            return@Canvas
        }
        val w = size.width
        val h = size.height
        // Luminous sky-pearl base gradient (morning sky white-blue -> pearl white -> porcelain mist)
        drawRect(
            brush = Brush.linearGradient(
                colorStops = arrayOf(
                    0.00f to Color(0xFFF0F7FF),
                    0.48f to Color(0xFFFAFCFF),
                    1.00f to Color(0xFFEEF5FD)
                ),
                start = Offset(0f, 0f),
                end = Offset(w * 0.25f, h)
            )
        )
        fun drawCloud(cx: Float, cy: Float, radius: Float, c0: Color, c1: Color) {
            if (radius <= 1f) return
            drawCircle(
                brush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0.00f to c0,
                        0.52f to c1,
                        1.00f to c1.copy(alpha = 0f)
                    ),
                    center = Offset(cx, cy),
                    radius = radius
                ),
                radius = radius,
                center = Offset(cx, cy)
            )
        }
        val ref = maxOf(w, h)
        // Clear sky cerulean (upper-left)
        drawCloud(w * 0.14f, h * 0.14f, ref * 0.56f, Color(0x407AC4FF), Color(0x1A94D2FF))
        // Sunlit warm champagne-peach (upper-right)
        drawCloud(w * 0.88f, h * 0.18f, ref * 0.52f, Color(0x3BFFD098), Color(0x16FFE0B6))
        // Whisper of iris-lavender mist (lower-left)
        drawCloud(w * 0.20f, h * 0.82f, ref * 0.54f, Color(0x2EBCA8FF), Color(0x12CEC0FF))
        // Airy aqua-mint sky reflection (lower-right)
        drawCloud(w * 0.82f, h * 0.84f, ref * 0.54f, Color(0x3376E0D4), Color(0x1296EAE0))
    }
}

@Composable
fun AurallisTheme(lightMode: Boolean = false, content: @Composable () -> Unit) {
    AurallisColors.isLightMode = lightMode
    val scheme = if (lightMode) {
        lightColorScheme(
            primary = AurallisColors.GoldBright,
            onPrimary = Color.White,
            secondary = AurallisColors.Amber,
            onSecondary = Color.White,
            tertiary = AurallisColors.IceBlue,
            background = AurallisColors.BgChassis,
            onBackground = AurallisColors.TextPrimary,
            surface = AurallisColors.BgDialog,
            onSurface = AurallisColors.TextPrimary,
            surfaceVariant = AurallisColors.BgControl,
            onSurfaceVariant = AurallisColors.TextSecondary,
            outline = AurallisColors.BorderSubtle
        )
    } else {
        darkColorScheme(
            primary = AurallisColors.Gold,
            onPrimary = AurallisColors.BgChassis,
            secondary = AurallisColors.Amber,
            onSecondary = AurallisColors.BgChassis,
            tertiary = AurallisColors.IceBlue,
            background = AurallisColors.BgChassis,
            onBackground = AurallisColors.TextPrimary,
            surface = AurallisColors.BgCard,
            onSurface = AurallisColors.TextPrimary,
            surfaceVariant = AurallisColors.BgControl,
            onSurfaceVariant = AurallisColors.TextSecondary,
            outline = AurallisColors.BorderSubtle
        )
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun AurallisCard(
    title: String? = null,
    accent: Color = AurallisColors.TextSecondary,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val light = AurallisColors.isLightMode
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(AurallisColors.BgCard)
            .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(12.dp))
            .drawWithContent {
                drawContent()
                val pad = 12.dp.toPx()
                if (size.width > pad * 2f) {
                    drawLine(
                        color = if (light) Color.White.copy(alpha = 0.92f) else Color.White.copy(alpha = 0.045f),
                        start = Offset(pad, 1.dp.toPx()),
                        end = Offset(size.width - pad, 1.dp.toPx()),
                        strokeWidth = 1.dp.toPx()
                    )
                }
            }
            .padding(14.dp)
    ) {
        if (title != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    color = accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.4.sp
                )
                trailing?.invoke()
            }
            Spacer(modifier = Modifier.height(10.dp))
        }
        content()
    }
}

/**
 * Qobuz-inspired softly luminous Champagne Gold seek bar with smooth touch/drag response.
 */
@Composable
fun GlowingSeekBar(
    progress: Float,
    enabled: Boolean,
    onSeekStart: () -> Unit = {},
    onSeekChange: (Float) -> Unit,
    onSeekFinish: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    var localDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(progress) }
    val displayFrac = (if (localDragging) dragFraction else progress).coerceIn(0f, 1f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(34.dp)
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset ->
                    val frac = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    onSeekChange(frac)
                    onSeekFinish(frac)
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        localDragging = true
                        onSeekStart()
                        val frac = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        dragFraction = frac
                        onSeekChange(frac)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val frac = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        dragFraction = frac
                        onSeekChange(frac)
                    },
                    onDragEnd = {
                        localDragging = false
                        onSeekFinish(dragFraction)
                    },
                    onDragCancel = {
                        localDragging = false
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cy = size.height / 2f
            val pad = 8.dp.toPx()
            val trackStart = pad
            val trackEnd = (size.width - pad).coerceAtLeast(trackStart + 1f)
            val trackLen = trackEnd - trackStart
            val activeX = trackStart + trackLen * displayFrac
            val trackH = if (localDragging) 6.dp.toPx() else 5.dp.toPx()

            // Inactive groove
            drawLine(
                color = AurallisColors.BorderControl.copy(alpha = 0.72f),
                start = Offset(trackStart, cy),
                end = Offset(trackEnd, cy),
                strokeWidth = trackH,
                cap = StrokeCap.Round
            )

            if (displayFrac > 0.001f) {
                // Smooth continuous Gaussian-blurred glow (no thumb dot, richer bloom)
                val glowRadiusPx = if (localDragging) 11.dp.toPx() else 9.dp.toPx()
                val glowAlpha = if (AurallisColors.isLightMode) {
                    if (localDragging) 0.84f else 0.70f
                } else {
                    if (localDragging) 0.94f else 0.82f
                }
                drawIntoCanvas { canvas ->
                    val blurPaint = android.graphics.Paint().apply {
                        isAntiAlias = true
                        style = android.graphics.Paint.Style.STROKE
                        strokeCap = android.graphics.Paint.Cap.ROUND
                        strokeWidth = trackH * 2.15f
                        color = AurallisColors.GoldBright.copy(alpha = glowAlpha).toArgb()
                        maskFilter = android.graphics.BlurMaskFilter(glowRadiusPx, android.graphics.BlurMaskFilter.Blur.NORMAL)
                    }
                    canvas.nativeCanvas.drawLine(trackStart, cy, activeX, cy, blurPaint)
                }
                // Crisp luminous core line
                drawLine(
                    brush = Brush.horizontalGradient(
                        listOf(AurallisColors.Gold, AurallisColors.GoldBright),
                        startX = trackStart,
                        endX = activeX
                    ),
                    start = Offset(trackStart, cy),
                    end = Offset(activeX, cy),
                    strokeWidth = trackH,
                    cap = StrokeCap.Round
                )
            }
        }
    }
}

/**
 * Safe FP64 Digital Volume slider with a hard visual ceiling indicator (blast protection).
 */
@Composable
fun SafeVolumeBar(
    volumeDb: Double,
    maxVolumeDb: Double,
    muted: Boolean,
    onVolumeChange: (Double) -> Unit,
    modifier: Modifier = Modifier,
    barHeight: Dp = 44.dp
) {
    val minDb = -99.0
    val topDb = 0.0
    val clampedVol = volumeDb.coerceIn(minDb, maxVolumeDb)
    val volFrac = ((clampedVol - minDb) / (topDb - minDb)).toFloat().coerceIn(0f, 1f)
    val maxFrac = ((maxVolumeDb - minDb) / (topDb - minDb)).toFloat().coerceIn(0f, 1f)

    fun fracToDb(frac: Float): Double {
        val raw = minDb + frac.coerceIn(0f, 1f) * (topDb - minDb)
        val stepped = (raw * 2.0).roundToInt() / 2.0
        return stepped.coerceIn(minDb, maxVolumeDb)
    }

    fun xToFrac(xPx: Float, widthPx: Float, padPx: Float): Float {
        val startX = padPx
        val endX = (widthPx - padPx).coerceAtLeast(startX + 1f)
        return ((xPx - startX) / (endX - startX)).coerceIn(0f, 1f)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(barHeight)
            .pointerInput(maxVolumeDb) {
                val padPx = 8.dp.toPx()
                detectTapGestures { offset ->
                    val f = xToFrac(offset.x, size.width.toFloat(), padPx)
                    onVolumeChange(fracToDb(f))
                }
            }
            .pointerInput(maxVolumeDb) {
                val padPx = 8.dp.toPx()
                detectHorizontalDragGestures { change, _ ->
                    change.consume()
                    val f = xToFrac(change.position.x, size.width.toFloat(), padPx)
                    onVolumeChange(fracToDb(f))
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cy = size.height / 2f
            val pad = 8.dp.toPx()
            val startX = pad
            val endX = (size.width - pad).coerceAtLeast(startX + 1f)
            val len = endX - startX
            val volX = startX + len * volFrac
            val maxX = startX + len * maxFrac
            val h = 4.dp.toPx()

            // Base groove up to max ceiling
            drawLine(
                color = AurallisColors.BorderControl,
                start = Offset(startX, cy),
                end = Offset(maxX, cy),
                strokeWidth = h,
                cap = StrokeCap.Round
            )
            // Locked blast-protection zone (above maxVolumeDb)
            if (maxFrac < 0.999f) {
                drawLine(
                    color = AurallisColors.DangerRed.copy(alpha = 0.28f),
                    start = Offset(maxX, cy),
                    end = Offset(endX, cy),
                    strokeWidth = h,
                    cap = StrokeCap.Round
                )
            }
            // Active volume bar
            val activeBrush = if (muted) {
                Brush.horizontalGradient(listOf(AurallisColors.TextMuted, AurallisColors.TextMuted))
            } else {
                Brush.horizontalGradient(listOf(AurallisColors.GoldDim, AurallisColors.Gold, AurallisColors.GoldBright))
            }
            drawLine(
                brush = activeBrush,
                start = Offset(startX, cy),
                end = Offset(volX, cy),
                strokeWidth = h,
                cap = StrokeCap.Round
            )
            // Ceiling limiter tick
            if (maxFrac < 0.999f) {
                drawLine(
                    color = AurallisColors.DangerRed,
                    start = Offset(maxX, cy - 8.dp.toPx()),
                    end = Offset(maxX, cy + 8.dp.toPx()),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
            // Thumb
            drawCircle(
                color = if (muted) AurallisColors.TextMuted else AurallisColors.GoldBright,
                radius = 6.dp.toPx(),
                center = Offset(volX, cy)
            )
        }
    }
}

/**
 * PC-style OLED Spectrum Analyzer with Champagne Gold + Ice Blue bars and L/R peak dB / OVR meter.
 */
@Composable
fun AurallisSpectrumOled(
    telemetry: SpectrumTelemetry,
    barHeight: Dp = 86.dp,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(AurallisColors.BgOled)
            .border(1.dp, AurallisColors.BorderOled, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            val lTxt = if (telemetry.dbLx10 <= -900) "-∞" else String.format("%.1f", telemetry.dbLx10 / 10.0)
            val rTxt = if (telemetry.dbRx10 <= -900) "-∞" else String.format("%.1f", telemetry.dbRx10 / 10.0)
            Text(
                text = "L $lTxt dB   R $rTxt dB",
                color = AurallisColors.TextSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
            if (telemetry.ovrMask != 0) {
                Text(
                    text = "OVR",
                    color = AurallisColors.DangerRed,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            } else {
                Text(
                    text = "32-BAND RTA",
                    color = AurallisColors.GoldDim,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(barHeight)
        ) {
            // Subtle OLED horizontal gridlines
            for (g in 1..3) {
                val gy = size.height * (g / 4f)
                drawLine(
                    color = AurallisColors.BorderOled.copy(alpha = 0.65f),
                    start = Offset(0f, gy),
                    end = Offset(size.width, gy),
                    strokeWidth = 0.75.dp.toPx()
                )
            }
            val bands = telemetry.bands
            val count = bands.size.coerceAtLeast(1)
            val gap = 2.5.dp.toPx()
            val barW = ((size.width - gap * (count - 1)) / count).coerceAtLeast(2f)
            val brush = Brush.verticalGradient(
                listOf(AurallisColors.Amber, AurallisColors.GoldBright, AurallisColors.Gold, AurallisColors.GoldDim)
            )
            for (i in 0 until count) {
                val frac = (bands[i].coerceIn(0, 99) / 99f)
                val barH = (size.height * frac).coerceAtLeast(2f)
                val x = i * (barW + gap)
                drawRoundRect(
                    brush = brush,
                    topLeft = Offset(x, size.height - barH),
                    size = Size(barW, barH),
                    cornerRadius = CornerRadius(2f, 2f)
                )
            }
        }
    }
}

fun formatTimeMs(seconds: Double): String {
    val total = seconds.toInt().coerceAtLeast(0)
    val m = total / 60
    val s = total % 60
    return String.format("%d:%02d", m, s)
}

fun formatKhzCompact(hz: Int): String {
    if (hz <= 0) return ""
    return if (hz % 1000 == 0) {
        "${hz / 1000}kHz"
    } else {
        val khz = hz / 1000.0
        String.format("%.1fkHz", khz)
    }
}

// =========================================================================
// Crisp Monochrome Vector Icons (Zero OS Emoji Rendering Inconsistencies!)
// =========================================================================

@Composable
fun PlayIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.28f, h * 0.18f)
            lineTo(w * 0.82f, h * 0.50f)
            lineTo(w * 0.28f, h * 0.82f)
            close()
        }
        drawPath(path, color = color)
    }
}

@Composable
fun PauseIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val barW = w * 0.20f
        val barH = h * 0.62f
        val top = h * 0.19f
        val r = CornerRadius(barW * 0.35f, barW * 0.35f)
        drawRoundRect(color = color, topLeft = Offset(w * 0.24f, top), size = Size(barW, barH), cornerRadius = r)
        drawRoundRect(color = color, topLeft = Offset(w * 0.56f, top), size = Size(barW, barH), cornerRadius = r)
    }
}

@Composable
fun PrevTrackIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val barW = w * 0.11f
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.20f, h * 0.24f),
            size = Size(barW, h * 0.52f),
            cornerRadius = CornerRadius(2f, 2f)
        )
        val path = Path().apply {
            moveTo(w * 0.78f, h * 0.24f)
            lineTo(w * 0.35f, h * 0.50f)
            lineTo(w * 0.78f, h * 0.76f)
            close()
        }
        drawPath(path, color = color)
    }
}

@Composable
fun NextTrackIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val barW = w * 0.11f
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.69f, h * 0.24f),
            size = Size(barW, h * 0.52f),
            cornerRadius = CornerRadius(2f, 2f)
        )
        val path = Path().apply {
            moveTo(w * 0.22f, h * 0.24f)
            lineTo(w * 0.65f, h * 0.50f)
            lineTo(w * 0.22f, h * 0.76f)
            close()
        }
        drawPath(path, color = color)
    }
}

@Composable
fun ChevronIcon(up: Boolean, color: Color, strokeWidthDp: Dp = 2.2.dp, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            if (up) {
                moveTo(w * 0.20f, h * 0.65f)
                lineTo(w * 0.50f, h * 0.35f)
                lineTo(w * 0.80f, h * 0.65f)
            } else {
                moveTo(w * 0.20f, h * 0.35f)
                lineTo(w * 0.50f, h * 0.65f)
                lineTo(w * 0.80f, h * 0.35f)
            }
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = strokeWidthDp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

@Composable
fun HiResBadge(modifier: Modifier = Modifier) {
    val light = AurallisColors.isLightMode
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(if (light) Color.White.copy(alpha = 0.92f) else AurallisColors.BgOled.copy(alpha = 0.88f))
            .border(0.85.dp, AurallisColors.Gold, RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 2.dp)
    ) {
        Text(
            text = "Hi-Res",
            color = AurallisColors.GoldBright,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.4.sp
        )
    }
}

@Composable
fun DsdBadge(modifier: Modifier = Modifier) {
    val light = AurallisColors.isLightMode
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(if (light) Color(0xF0ECFDF5) else AurallisColors.EmeraldBg.copy(alpha = 0.92f))
            .border(0.85.dp, AurallisColors.Emerald, RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 2.dp)
    ) {
        Text(
            text = "DSD",
            color = AurallisColors.Emerald,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.5.sp
        )
    }
}

/**
 * Clean Explorer-style folder vector icon (classic top tab + body).
 */
@Composable
fun FolderIcon(color: Color = AurallisColors.Gold, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val tabPath = Path().apply {
            moveTo(w * 0.08f, h * 0.22f)
            lineTo(w * 0.38f, h * 0.22f)
            lineTo(w * 0.47f, h * 0.33f)
            lineTo(w * 0.92f, h * 0.33f)
            lineTo(w * 0.92f, h * 0.82f)
            lineTo(w * 0.08f, h * 0.82f)
            close()
        }
        drawPath(tabPath, color = color.copy(alpha = 0.24f))
        drawPath(
            tabPath,
            color = color,
            style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
        // Subtle front flap line
        drawLine(
            color = color.copy(alpha = 0.55f),
            start = Offset(w * 0.12f, h * 0.42f),
            end = Offset(w * 0.88f, h * 0.42f),
            strokeWidth = 1.0.dp.toPx()
        )
    }
}

/**
 * Monochrome Heart vector icon: outline-only when unfavorited, filled Champagne Gold when favorited.
 */
@Composable
fun HeartIcon(
    filled: Boolean,
    color: Color = if (filled) AurallisColors.GoldBright else AurallisColors.TextSecondary,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.50f, h * 0.84f)
            cubicTo(w * 0.14f, h * 0.60f, w * 0.08f, h * 0.34f, w * 0.24f, h * 0.21f)
            cubicTo(w * 0.34f, h * 0.13f, w * 0.46f, h * 0.18f, w * 0.50f, h * 0.29f)
            cubicTo(w * 0.54f, h * 0.18f, w * 0.66f, h * 0.13f, w * 0.76f, h * 0.21f)
            cubicTo(w * 0.92f, h * 0.34f, w * 0.86f, h * 0.60f, w * 0.50f, h * 0.84f)
            close()
        }
        if (filled) {
            drawPath(path, color = color)
        }
        drawPath(
            path,
            color = color,
            style = Stroke(width = 1.65.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

/**
 * Monochrome 3-dot vertical overflow menu icon (⋮).
 */
@Composable
fun MoreVertIcon(color: Color = AurallisColors.TextSecondary, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val cx = size.width * 0.50f
        val r = (size.minDimension * 0.095f).coerceAtLeast(1.6.dp.toPx())
        drawCircle(color = color, radius = r, center = Offset(cx, size.height * 0.24f))
        drawCircle(color = color, radius = r, center = Offset(cx, size.height * 0.50f))
        drawCircle(color = color, radius = r, center = Offset(cx, size.height * 0.76f))
    }
}

/**
 * Monochrome 5-bar Audio Waveform vector icon (Now Playing RTA + EQ toggle).
 */
@Composable
fun WaveformIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = (size.minDimension * 0.115f).coerceAtLeast(1.7.dp.toPx())
        val xs = floatArrayOf(0.16f, 0.33f, 0.50f, 0.67f, 0.84f)
        val halfHeights = floatArrayOf(0.16f, 0.31f, 0.42f, 0.26f, 0.14f)
        val cy = h * 0.50f
        for (i in xs.indices) {
            val x = w * xs[i]
            val hh = h * halfHeights[i]
            drawLine(
                color = color,
                start = Offset(x, cy - hh),
                end = Offset(x, cy + hh),
                strokeWidth = sw,
                cap = StrokeCap.Round
            )
        }
    }
}

/**
 * Monochrome Plus (+) vector icon (Add to Playlist).
 */
@Composable
fun PlusIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = 1.9.dp.toPx()
        drawLine(
            color = color,
            start = Offset(w * 0.50f, h * 0.20f),
            end = Offset(w * 0.50f, h * 0.80f),
            strokeWidth = sw,
            cap = StrokeCap.Round
        )
        drawLine(
            color = color,
            start = Offset(w * 0.20f, h * 0.50f),
            end = Offset(w * 0.80f, h * 0.50f),
            strokeWidth = sw,
            cap = StrokeCap.Round
        )
    }
}

/**
 * Monochrome Shuffle vector icon.
 */
@Composable
fun ShuffleIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = 1.8.dp.toPx()
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)

        // Upper-left -> lower-right crossing line
        val p1 = Path().apply {
            moveTo(w * 0.14f, h * 0.28f)
            lineTo(w * 0.34f, h * 0.28f)
            lineTo(w * 0.64f, h * 0.72f)
            lineTo(w * 0.84f, h * 0.72f)
        }
        drawPath(p1, color = color, style = stroke)

        // Lower-left -> upper-right crossing line
        val p2 = Path().apply {
            moveTo(w * 0.14f, h * 0.72f)
            lineTo(w * 0.34f, h * 0.72f)
            lineTo(w * 0.64f, h * 0.28f)
            lineTo(w * 0.84f, h * 0.28f)
        }
        drawPath(p2, color = color, style = stroke)

        // Arrow heads
        val a1 = Path().apply {
            moveTo(w * 0.74f, h * 0.18f)
            lineTo(w * 0.86f, h * 0.28f)
            lineTo(w * 0.74f, h * 0.38f)
        }
        val a2 = Path().apply {
            moveTo(w * 0.74f, h * 0.62f)
            lineTo(w * 0.86f, h * 0.72f)
            lineTo(w * 0.74f, h * 0.82f)
        }
        drawPath(a1, color = color, style = stroke)
        drawPath(a2, color = color, style = stroke)
    }
}

/**
 * Monochrome Repeat vector icon (supports Repeat All and Repeat One with crisp '1' glyph).
 */
@Composable
fun RepeatIcon(one: Boolean, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = 1.8.dp.toPx()
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)

        // Top forward loop
        val top = Path().apply {
            moveTo(w * 0.16f, h * 0.48f)
            lineTo(w * 0.16f, h * 0.32f)
            quadraticTo(w * 0.16f, h * 0.24f, w * 0.26f, h * 0.24f)
            lineTo(w * 0.82f, h * 0.24f)
        }
        drawPath(top, color = color, style = stroke)
        val topArrow = Path().apply {
            moveTo(w * 0.72f, h * 0.14f)
            lineTo(w * 0.84f, h * 0.24f)
            lineTo(w * 0.72f, h * 0.34f)
        }
        drawPath(topArrow, color = color, style = stroke)

        // Bottom return loop
        val bot = Path().apply {
            moveTo(w * 0.84f, h * 0.52f)
            lineTo(w * 0.84f, h * 0.68f)
            quadraticTo(w * 0.84f, h * 0.76f, w * 0.74f, h * 0.76f)
            lineTo(w * 0.18f, h * 0.76f)
        }
        drawPath(bot, color = color, style = stroke)
        val botArrow = Path().apply {
            moveTo(w * 0.28f, h * 0.66f)
            lineTo(w * 0.16f, h * 0.76f)
            lineTo(w * 0.28f, h * 0.86f)
        }
        drawPath(botArrow, color = color, style = stroke)

        if (one) {
            // Crisp '1' indicator centered inside loop
            drawLine(
                color = color,
                start = Offset(w * 0.50f, h * 0.39f),
                end = Offset(w * 0.50f, h * 0.61f),
                strokeWidth = 1.9.dp.toPx(),
                cap = StrokeCap.Round
            )
            drawLine(
                color = color,
                start = Offset(w * 0.45f, h * 0.43f),
                end = Offset(w * 0.50f, h * 0.39f),
                strokeWidth = 1.6.dp.toPx(),
                cap = StrokeCap.Round
            )
        }
    }
}

/**
 * Monochrome circled 'i' vector icon for feature explanations.
 */
@Composable
fun InfoCircleIcon(color: Color = AurallisColors.TextMuted, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val r = (minOf(size.width, size.height) / 2f) - 1.dp.toPx()
        val cx = size.width / 2f
        val cy = size.height / 2f
        drawCircle(
            color = color,
            radius = r,
            center = Offset(cx, cy),
            style = Stroke(width = 1.35.dp.toPx())
        )
        // Dot of 'i'
        drawCircle(
            color = color,
            radius = 1.15.dp.toPx(),
            center = Offset(cx, cy - r * 0.36f)
        )
        // Stem of 'i'
        drawLine(
            color = color,
            start = Offset(cx, cy - r * 0.06f),
            end = Offset(cx, cy + r * 0.48f),
            strokeWidth = 1.55.dp.toPx(),
            cap = StrokeCap.Round
        )
    }
}

/**
 * Compact circled 'i' info button that shows a clean popup dialog explaining the setting.
 */
@Composable
fun InfoPopupButton(
    title: String,
    description: String,
    modifier: Modifier = Modifier
) {
    var open by remember { mutableStateOf(false) }
    Box(
        modifier = modifier
            .size(24.dp)
            .clip(CircleShape)
            .clickable { open = true },
        contentAlignment = Alignment.Center
    ) {
        InfoCircleIcon(
            color = AurallisColors.TextMuted,
            modifier = Modifier.size(16.dp)
        )
    }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            containerColor = AurallisColors.BgDialog,
            title = {
                Text(
                    text = title,
                    color = AurallisColors.GoldBright,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = description,
                    color = AurallisColors.TextPrimary,
                    fontSize = 13.sp,
                    lineHeight = 20.sp
                )
            },
            confirmButton = {
                TextButton(onClick = { open = false }) {
                    Text(
                        text = tr("閉じる", "Close"),
                        color = AurallisColors.GoldBright,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        )
    }
}

/**
 * Monochrome minimal Home house vector icon for bottom navigation.
 */
@Composable
fun HomeNavIcon(color: Color = AurallisColors.TextMuted, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = 1.75.dp.toPx()
        val path = Path().apply {
            moveTo(w * 0.14f, h * 0.48f)
            lineTo(w * 0.50f, h * 0.14f)
            lineTo(w * 0.86f, h * 0.48f)
            moveTo(w * 0.24f, h * 0.42f)
            lineTo(w * 0.24f, h * 0.86f)
            lineTo(w * 0.76f, h * 0.86f)
            lineTo(w * 0.76f, h * 0.42f)
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

/**
 * Monochrome notebook-style Lyrics icon (rounded page with horizontal lines).
 */
@Composable
fun LyricsNoteIcon(color: Color = AurallisColors.TextSecondary, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = 1.6.dp.toPx()
        val rectLeft = w * 0.16f
        val rectTop = h * 0.10f
        val rectW = w * 0.68f
        val rectH = h * 0.80f
        drawRoundRect(
            color = color,
            topLeft = Offset(rectLeft, rectTop),
            size = Size(rectW, rectH),
            cornerRadius = CornerRadius(2.4.dp.toPx(), 2.4.dp.toPx()),
            style = Stroke(width = sw)
        )
        val lineLeft = rectLeft + rectW * 0.20f
        val lineRightFull = rectLeft + rectW * 0.80f
        val lineRightShort = rectLeft + rectW * 0.60f
        val lineSw = 1.4.dp.toPx()
        drawLine(color, Offset(lineLeft, rectTop + rectH * 0.28f), Offset(lineRightFull, rectTop + rectH * 0.28f), lineSw, StrokeCap.Round)
        drawLine(color, Offset(lineLeft, rectTop + rectH * 0.46f), Offset(lineRightFull, rectTop + rectH * 0.46f), lineSw, StrokeCap.Round)
        drawLine(color, Offset(lineLeft, rectTop + rectH * 0.64f), Offset(lineRightFull, rectTop + rectH * 0.64f), lineSw, StrokeCap.Round)
        drawLine(color, Offset(lineLeft, rectTop + rectH * 0.80f), Offset(lineRightShort, rectTop + rectH * 0.80f), lineSw, StrokeCap.Round)
    }
}

/**
 * Monochrome Playlist icon.
 */
@Composable
fun PlaylistIcon(color: Color = AurallisColors.Gold, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = 1.8.dp.toPx()
        drawLine(color, Offset(w * 0.14f, h * 0.26f), Offset(w * 0.76f, h * 0.26f), sw, StrokeCap.Round)
        drawLine(color, Offset(w * 0.14f, h * 0.50f), Offset(w * 0.76f, h * 0.50f), sw, StrokeCap.Round)
        drawLine(color, Offset(w * 0.14f, h * 0.74f), Offset(w * 0.56f, h * 0.74f), sw, StrokeCap.Round)
        val note = Path().apply {
            moveTo(w * 0.70f, h * 0.62f)
            lineTo(w * 0.88f, h * 0.74f)
            lineTo(w * 0.70f, h * 0.86f)
            close()
        }
        drawPath(note, color = color)
    }
}

/**
 * Monochrome NAS / LAN Server vector icon (2 stacked drive chassis with LED dots).
 */
@Composable
fun ServerIcon(color: Color = AurallisColors.Gold, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = 1.5.dp.toPx()
        val r = CornerRadius(2.5.dp.toPx(), 2.5.dp.toPx())
        // Top bay
        drawRoundRect(
            color = color.copy(alpha = 0.18f),
            topLeft = Offset(w * 0.12f, h * 0.14f),
            size = Size(w * 0.76f, h * 0.30f),
            cornerRadius = r
        )
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.12f, h * 0.14f),
            size = Size(w * 0.76f, h * 0.30f),
            cornerRadius = r,
            style = Stroke(width = sw)
        )
        drawCircle(color = color, radius = w * 0.045f, center = Offset(w * 0.27f, h * 0.29f))
        drawLine(color, Offset(w * 0.44f, h * 0.29f), Offset(w * 0.76f, h * 0.29f), sw * 0.85f, StrokeCap.Round)

        // Bottom bay
        drawRoundRect(
            color = color.copy(alpha = 0.18f),
            topLeft = Offset(w * 0.12f, h * 0.54f),
            size = Size(w * 0.76f, h * 0.30f),
            cornerRadius = r
        )
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.12f, h * 0.54f),
            size = Size(w * 0.76f, h * 0.30f),
            cornerRadius = r,
            style = Stroke(width = sw)
        )
        drawCircle(color = color, radius = w * 0.045f, center = Offset(w * 0.27f, h * 0.69f))
        drawLine(color, Offset(w * 0.44f, h * 0.69f), Offset(w * 0.76f, h * 0.69f), sw * 0.85f, StrokeCap.Round)
    }
}

/**
 * Interactive right-edge fast scrollbar ("位置バー") for LazyColumn.
 */
@Composable
fun FastListScrollbar(
    state: LazyListState,
    totalItems: Int,
    modifier: Modifier = Modifier
) {
    if (totalItems <= 6) return
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }

    val visibleCount = state.layoutInfo.visibleItemsInfo.size.coerceAtLeast(1)
    val maxScrollIdx = (totalItems - visibleCount).coerceAtLeast(1)
    val fraction = (state.firstVisibleItemIndex.toFloat() / maxScrollIdx.toFloat()).coerceIn(0f, 1f)
    val thumbFrac = (visibleCount.toFloat() / totalItems.toFloat()).coerceIn(0.08f, 0.38f)

    Box(
        modifier = modifier
            .width(22.dp)
            .fillMaxHeight()
            .padding(vertical = 8.dp)
            .pointerInput(totalItems) {
                detectTapGestures { offset ->
                    val f = (offset.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                    val target = (f * (totalItems - 1)).roundToInt().coerceIn(0, totalItems - 1)
                    scope.launch { state.scrollToItem(target) }
                }
            }
            .pointerInput(totalItems) {
                detectVerticalDragGestures(
                    onDragStart = { dragging = true },
                    onDragEnd = { dragging = false },
                    onDragCancel = { dragging = false },
                    onVerticalDrag = { change, _ ->
                        change.consume()
                        val f = (change.position.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                        val target = (f * (totalItems - 1)).roundToInt().coerceIn(0, totalItems - 1)
                        scope.launch { state.scrollToItem(target) }
                    }
                )
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val trackW = if (dragging) 5.dp.toPx() else 3.5.dp.toPx()
            val x = size.width - trackW - 3.dp.toPx()
            // Subtle rail
            drawRoundRect(
                color = AurallisColors.BorderSubtle.copy(alpha = 0.45f),
                topLeft = Offset(x, 0f),
                size = Size(trackW, size.height),
                cornerRadius = CornerRadius(trackW, trackW)
            )
            // Luminous Champagne Gold thumb
            val thumbH = (size.height * thumbFrac).coerceAtLeast(28.dp.toPx())
            val thumbY = (size.height - thumbH) * fraction
            drawRoundRect(
                color = if (dragging) AurallisColors.GoldBright else AurallisColors.Gold.copy(alpha = 0.85f),
                topLeft = Offset(x, thumbY),
                size = Size(trackW, thumbH),
                cornerRadius = CornerRadius(trackW, trackW)
            )
        }
    }
}

/**
 * Interactive right-edge fast scrollbar ("位置バー") for LazyVerticalGrid (2..6-column Album Grid).
 */
@Composable
fun FastGridScrollbar(
    state: LazyGridState,
    totalItems: Int,
    columns: Int = 2,
    modifier: Modifier = Modifier
) {
    if (totalItems <= columns * 2) return
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }

    val visibleCount = state.layoutInfo.visibleItemsInfo.size.coerceAtLeast(1)
    if (totalItems <= visibleCount && !dragging) return
    val maxScrollIdx = (totalItems - visibleCount).coerceAtLeast(1)
    val fraction = (state.firstVisibleItemIndex.toFloat() / maxScrollIdx.toFloat()).coerceIn(0f, 1f)
    val thumbFrac = (visibleCount.toFloat() / totalItems.toFloat()).coerceIn(0.08f, 0.38f)

    Box(
        modifier = modifier
            .width(22.dp)
            .fillMaxHeight()
            .padding(vertical = 8.dp)
            .pointerInput(totalItems) {
                detectTapGestures { offset ->
                    val f = (offset.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                    val target = (f * (totalItems - 1)).roundToInt().coerceIn(0, totalItems - 1)
                    scope.launch { state.scrollToItem(target) }
                }
            }
            .pointerInput(totalItems) {
                detectVerticalDragGestures(
                    onDragStart = { dragging = true },
                    onDragEnd = { dragging = false },
                    onDragCancel = { dragging = false },
                    onVerticalDrag = { change, _ ->
                        change.consume()
                        val f = (change.position.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                        val target = (f * (totalItems - 1)).roundToInt().coerceIn(0, totalItems - 1)
                        scope.launch { state.scrollToItem(target) }
                    }
                )
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val trackW = if (dragging) 5.dp.toPx() else 3.5.dp.toPx()
            val x = size.width - trackW - 3.dp.toPx()
            drawRoundRect(
                color = AurallisColors.BorderSubtle.copy(alpha = 0.45f),
                topLeft = Offset(x, 0f),
                size = Size(trackW, size.height),
                cornerRadius = CornerRadius(trackW, trackW)
            )
            val thumbH = (size.height * thumbFrac).coerceAtLeast(28.dp.toPx())
            val thumbY = (size.height - thumbH) * fraction
            drawRoundRect(
                color = if (dragging) AurallisColors.GoldBright else AurallisColors.Gold.copy(alpha = 0.85f),
                topLeft = Offset(x, thumbY),
                size = Size(trackW, thumbH),
                cornerRadius = CornerRadius(trackW, trackW)
            )
        }
    }
}
