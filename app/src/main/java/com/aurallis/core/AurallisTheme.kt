package com.aurallis.core

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import kotlinx.coroutines.launch
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * Exact Obsidian + Anodized Graphite + Champagne Gold palette ported from Aurallis Core Windows (ThemeControls.cs).
 */
object AurallisColors {
    val BgChassis = Color(0xFF0B0E13)
    val BgHeader = Color(0xFF0F131B)
    val BgCard = Color(0xFF131822)
    val BgOled = Color(0xFF080B10)
    val BgControl = Color(0xFF19202E)
    val BgControlHov = Color(0xFF212A3C)

    val BorderSubtle = Color(0xFF242D3E)
    val BorderControl = Color(0xFF303C52)
    val BorderOled = Color(0xFF1E2838)

    val TextPrimary = Color(0xFFEEF2F7)
    val TextSecondary = Color(0xFF94A2B8)
    val TextMuted = Color(0xFF5F6E86)
    val TextDisabled = Color(0xFF546074)

    val Gold = Color(0xFFD4B06C)
    val GoldBright = Color(0xFFEACC90)
    val GoldDim = Color(0xFF6C5A38)
    val GoldDarkBg = Color(0xFF2C2416)

    val Emerald = Color(0xFF34D399)
    val EmeraldBg = Color(0xFF103027)
    val EmeraldBorder = Color(0xFF267058)

    val Amber = Color(0xFFEEA24A)
    val AmberBg = Color(0xFF362210)
    val AmberBorder = Color(0xFF7C4E22)

    val IceBlue = Color(0xFF7AB2F5)
    val IceBlueBg = Color(0xFF142236)
    val IceBlueBorder = Color(0xFF304E76)

    val DangerRed = Color(0xFFEF4444)
}

@Composable
fun AurallisTheme(content: @Composable () -> Unit) {
    val scheme = darkColorScheme(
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
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(AurallisColors.BgCard)
            .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(12.dp))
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
            val trackH = 3.5.dp.toPx()

            // Inactive obsidian groove
            drawLine(
                color = AurallisColors.BorderControl.copy(alpha = 0.7f),
                start = Offset(trackStart, cy),
                end = Offset(trackEnd, cy),
                strokeWidth = trackH,
                cap = StrokeCap.Round
            )

            if (displayFrac > 0.001f) {
                // Multi-layered soft ambient glow (Qobuz-like warm champagne bloom)
                drawLine(
                    brush = Brush.horizontalGradient(
                        listOf(
                            AurallisColors.GoldDim.copy(alpha = 0.14f),
                            AurallisColors.Gold.copy(alpha = 0.24f),
                            AurallisColors.GoldBright.copy(alpha = 0.34f)
                        ),
                        startX = trackStart,
                        endX = activeX
                    ),
                    start = Offset(trackStart, cy),
                    end = Offset(activeX, cy),
                    strokeWidth = trackH * 4.2f,
                    cap = StrokeCap.Round
                )
                drawLine(
                    brush = Brush.horizontalGradient(
                        listOf(
                            AurallisColors.Gold.copy(alpha = 0.28f),
                            AurallisColors.GoldBright.copy(alpha = 0.50f)
                        ),
                        startX = trackStart,
                        endX = activeX
                    ),
                    start = Offset(trackStart, cy),
                    end = Offset(activeX, cy),
                    strokeWidth = trackH * 2.1f,
                    cap = StrokeCap.Round
                )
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

            // Soft glowing thumb halo + jewel dot
            val thumbR = if (localDragging) 7.5.dp.toPx() else 5.5.dp.toPx()
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        AurallisColors.GoldBright.copy(alpha = if (localDragging) 0.55f else 0.36f),
                        Color.Transparent
                    ),
                    center = Offset(activeX, cy),
                    radius = thumbR * 2.6f
                ),
                radius = thumbR * 2.6f,
                center = Offset(activeX, cy)
            )
            drawCircle(
                color = AurallisColors.GoldBright,
                radius = thumbR,
                center = Offset(activeX, cy)
            )
            drawCircle(
                color = Color.White.copy(alpha = 0.7f),
                radius = thumbR * 0.38f,
                center = Offset(activeX, cy)
            )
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
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(AurallisColors.BgOled.copy(alpha = 0.88f))
            .border(0.75.dp, AurallisColors.Gold, RoundedCornerShape(4.dp))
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
