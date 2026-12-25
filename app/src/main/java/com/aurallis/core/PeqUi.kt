package com.aurallis.core

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Exact 64-bit RBJ Audio EQ Cookbook frequency response evaluator matching C++ pre_dsp.hpp
 * and Windows Aurallis Core PeqDspPanel / EqGraphPanel.
 */
object PeqMath {
    const val MIN_FREQ = 20.0
    const val MAX_FREQ = 20000.0
    const val MAX_DB = 12.0
    private const val REF_FS = 96000.0

    /**
     * Step size for Hz adjustment: 2 orders of magnitude lower than the band's default frequency.
     * Examples:
     *   32..500 Hz   -> 1 Hz
     *   1000..8000 Hz -> 10 Hz  (e.g. 4000 Hz -> 10 Hz steps)
     *   12000..16000 Hz -> 100 Hz
     */
    fun freqStepForDefault(defaultHz: Double): Double {
        val order = floor(log10(defaultHz.coerceAtLeast(10.0))).toInt()
        return 10.0.pow((order - 2).coerceAtLeast(0))
    }

    fun freqRangeForDefault(defaultHz: Double, currentHz: Double): ClosedFloatingPointRange<Double> {
        val step = freqStepForDefault(defaultHz)
        val rawMin = when {
            defaultHz <= 35.0 -> 20.0
            defaultHz <= 70.0 -> 20.0
            defaultHz <= 140.0 -> 40.0
            defaultHz <= 280.0 -> 80.0
            defaultHz <= 550.0 -> 150.0
            defaultHz <= 1100.0 -> 300.0
            defaultHz <= 2200.0 -> 600.0
            defaultHz <= 4500.0 -> 1200.0
            defaultHz <= 6500.0 -> 1500.0
            defaultHz <= 8500.0 -> 2500.0
            defaultHz <= 13000.0 -> 4000.0
            else -> 6000.0
        }
        val rawMax = when {
            defaultHz <= 35.0 -> 120.0
            defaultHz <= 70.0 -> 200.0
            defaultHz <= 140.0 -> 400.0
            defaultHz <= 280.0 -> 800.0
            defaultHz <= 550.0 -> 1500.0
            defaultHz <= 1100.0 -> 3000.0
            defaultHz <= 2200.0 -> 6000.0
            defaultHz <= 4500.0 -> 10000.0
            defaultHz <= 6500.0 -> 14000.0
            defaultHz <= 8500.0 -> 16000.0
            else -> 20000.0
        }
        val lo = min(rawMin, snapToStep(currentHz, step)).coerceAtLeast(20.0)
        val hi = max(rawMax, snapToStep(currentHz, step)).coerceAtMost(20000.0)
        return lo..hi
    }

    fun snapToStep(value: Double, step: Double): Double {
        if (step <= 0.0) return value
        return round(value / step) * step
    }

    fun snapHalfDb(value: Double, minDb: Double = -12.0, maxDb: Double = 12.0): Double {
        return ((value * 2.0).roundToInt() / 2.0).coerceIn(minDb, maxDb)
    }

    fun formatFreq(hz: Double): String {
        val rounded = round(hz)
        return if (rounded >= 1000.0) {
            val khz = rounded / 1000.0
            val text = when {
                abs(khz - round(khz)) < 0.001 -> String.format("%.0fk", khz)
                abs(khz * 10.0 - round(khz * 10.0)) < 0.001 -> String.format("%.1fk", khz)
                else -> String.format("%.2fk", khz)
            }
            text
        } else {
            "${rounded.toInt()}Hz"
        }
    }

    fun typeLabel(type: Int): String = when (type) {
        1 -> "LS"
        2 -> "HS"
        3 -> "LP"
        4 -> "HP"
        else -> "PK"
    }

    fun evaluateResponseDb(
        bands: List<PeqBandState>,
        freqsHz: DoubleArray,
        totalDb: DoubleArray,
        selectedDb: DoubleArray?,
        selectedIndex: Int
    ) {
        for (k in freqsHz.indices) {
            val w = 2.0 * PI * freqsHz[k] / REF_FS
            var sum = 0.0
            var sel = 0.0
            for (i in bands.indices) {
                val b = bands[i]
                if (!b.enabled) continue
                val mag = bandMagnitudeDb(b, w)
                sum += mag
                if (i == selectedIndex) sel = mag
            }
            totalDb[k] = sum
            if (selectedDb != null) selectedDb[k] = sel
        }
    }

    /**
     * Computes recommended auto-preamp dB (0.5 dB steps) to avoid clipping on positive EQ boosts.
     */
    fun computeAutoPreampDb(bands: List<PeqBandState>): Double {
        val n = 160
        val freqs = DoubleArray(n) { i ->
            val t = i.toDouble() / (n - 1)
            MIN_FREQ * (MAX_FREQ / MIN_FREQ).pow(t)
        }
        val total = DoubleArray(n)
        evaluateResponseDb(bands, freqs, total, null, -1)
        val peak = total.maxOrNull() ?: 0.0
        if (peak <= 0.05) return 0.0
        return snapHalfDb(-(peak + 0.5), -12.0, 0.0)
    }

    fun bandMagnitudeDb(band: PeqBandState, w: Double): Double {
        val fc = band.freqHz.coerceIn(10.0, 0.48 * REF_FS)
        val q = band.q.coerceIn(0.1, 20.0)
        val w0 = 2.0 * PI * fc / REF_FS
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val alpha = sinW0 / (2.0 * q)
        val a = 10.0.pow(band.gainDb / 40.0)

        var b0 = 1.0
        var b1 = 0.0
        var b2 = 0.0
        var a0 = 1.0
        var a1 = 0.0
        var a2 = 0.0

        when (band.type) {
            0 -> { // Peaking
                if (abs(band.gainDb) < 1e-6) return 0.0
                b0 = 1.0 + alpha * a
                b1 = -2.0 * cosW0
                b2 = 1.0 - alpha * a
                a0 = 1.0 + alpha / a
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha / a
            }
            1 -> { // Low Shelf
                if (abs(band.gainDb) < 1e-6) return 0.0
                val s = 2.0 * sqrt(a) * alpha
                b0 = a * ((a + 1.0) - (a - 1.0) * cosW0 + s)
                b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0)
                b2 = a * ((a + 1.0) - (a - 1.0) * cosW0 - s)
                a0 = (a + 1.0) + (a - 1.0) * cosW0 + s
                a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW0)
                a2 = (a + 1.0) + (a - 1.0) * cosW0 - s
            }
            2 -> { // High Shelf
                if (abs(band.gainDb) < 1e-6) return 0.0
                val s = 2.0 * sqrt(a) * alpha
                b0 = a * ((a + 1.0) + (a - 1.0) * cosW0 + s)
                b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)
                b2 = a * ((a + 1.0) + (a - 1.0) * cosW0 - s)
                a0 = (a + 1.0) - (a - 1.0) * cosW0 + s
                a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW0)
                a2 = (a + 1.0) - (a - 1.0) * cosW0 - s
            }
            3 -> { // Low Pass
                b0 = 0.5 * (1.0 - cosW0)
                b1 = 1.0 - cosW0
                b2 = 0.5 * (1.0 - cosW0)
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }
            4 -> { // High Pass
                b0 = 0.5 * (1.0 + cosW0)
                b1 = -(1.0 + cosW0)
                b2 = 0.5 * (1.0 + cosW0)
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }
        }

        val nb0 = b0 / a0
        val nb1 = b1 / a0
        val nb2 = b2 / a0
        val na1 = a1 / a0
        val na2 = a2 / a0

        val cos1 = cos(w)
        val sin1 = sin(w)
        val cos2 = cos(2.0 * w)
        val sin2 = sin(2.0 * w)

        val numRe = nb0 + nb1 * cos1 + nb2 * cos2
        val numIm = -(nb1 * sin1 + nb2 * sin2)
        val denRe = 1.0 + na1 * cos1 + na2 * cos2
        val denIm = -(na1 * sin1 + na2 * sin2)

        val numSq = numRe * numRe + numIm * numIm
        val denSq = (denRe * denRe + denIm * denIm).coerceAtLeast(1e-24)
        return 10.0 * log10((numSq / denSq).coerceAtLeast(1e-12))
    }
}

/**
 * Always-visible PC-grade OLED Frequency Response Graph (20 Hz .. 20 kHz, ±12 dB)
 * with champagne-gold combined curve, selected-band ice-blue overlay, and numbered interactive band nodes.
 */
@Composable
fun PeqResponseGraph(
    pre: PreDspSettings,
    selectedBand: Int,
    onSelectBand: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val samples = 180
    val freqs = remember {
        DoubleArray(samples) { i ->
            val t = i.toDouble() / (samples - 1)
            PeqMath.MIN_FREQ * (PeqMath.MAX_FREQ / PeqMath.MIN_FREQ).pow(t)
        }
    }
    val totalDb = remember(pre.bands) {
        DoubleArray(samples).also { out ->
            PeqMath.evaluateResponseDb(pre.bands, freqs, out, null, -1)
        }
    }
    val selDb = remember(pre.bands, selectedBand) {
        DoubleArray(samples).also { out ->
            val tmp = DoubleArray(samples)
            PeqMath.evaluateResponseDb(pre.bands, freqs, tmp, out, selectedBand)
        }
    }

    val logSpan = remember { ln(PeqMath.MAX_FREQ / PeqMath.MIN_FREQ) }
    val isLight = AurallisColors.isLightMode
    val gridPaint = remember(isLight) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AurallisColors.TextMuted.toArgb()
            typeface = Typeface.MONOSPACE
        }
    }
    val nodeTextPaint = remember(isLight) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = (if (isLight) Color.White else Color(0xFF0A0E14)).toArgb()
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
    }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(152.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(
                Brush.verticalGradient(
                    if (isLight) listOf(Color(0xF0FFFFFF), AurallisColors.BgOled)
                    else listOf(Color(0xFF080C12), AurallisColors.BgOled)
                )
            )
            .border(1.dp, AurallisColors.BorderOled, RoundedCornerShape(10.dp))
            .pointerInput(pre.bands) {
                detectTapGestures { offset ->
                    val padL = 28.dp.toPx()
                    val padR = 10.dp.toPx()
                    val padT = 10.dp.toPx()
                    val padB = 20.dp.toPx()
                    val plotW = (size.width - padL - padR).coerceAtLeast(40f)
                    val plotH = (size.height - padT - padB).coerceAtLeast(30f)

                    var bestIdx = -1
                    var bestDist = 34.dp.toPx()
                    pre.bands.forEachIndexed { idx, b ->
                        if (!b.enabled) return@forEachIndexed
                        val normX = (ln(b.freqHz.coerceIn(PeqMath.MIN_FREQ, PeqMath.MAX_FREQ) / PeqMath.MIN_FREQ) / logSpan).toFloat()
                        val nx = padL + normX * plotW
                        val yDb = if (b.type == 3 || b.type == 4) 0.0 else b.gainDb
                        val normY = ((PeqMath.MAX_DB - yDb.coerceIn(-PeqMath.MAX_DB, PeqMath.MAX_DB)) / (2.0 * PeqMath.MAX_DB)).toFloat()
                        val ny = padT + normY * plotH
                        val dx = offset.x - nx
                        val dy = offset.y - ny
                        val dist = sqrt(dx * dx + dy * dy)
                        if (dist < bestDist) {
                            bestDist = dist
                            bestIdx = idx
                        }
                    }
                    if (bestIdx >= 0) onSelectBand(bestIdx)
                }
            }
    ) {
        val padL = 28.dp.toPx()
        val padR = 10.dp.toPx()
        val padT = 10.dp.toPx()
        val padB = 20.dp.toPx()
        val plotW = (size.width - padL - padR).coerceAtLeast(40f)
        val plotH = (size.height - padT - padB).coerceAtLeast(30f)

        fun freqToX(hz: Double): Float {
            val norm = ln(hz.coerceIn(PeqMath.MIN_FREQ, PeqMath.MAX_FREQ) / PeqMath.MIN_FREQ) / logSpan
            return padL + (norm * plotW).toFloat()
        }

        fun dbToY(db: Double): Float {
            val clamped = db.coerceIn(-PeqMath.MAX_DB, PeqMath.MAX_DB)
            val norm = (PeqMath.MAX_DB - clamped) / (2.0 * PeqMath.MAX_DB)
            return padT + (norm * plotH).toFloat()
        }

        val minorCol = if (isLight) Color(0xFFDDE7F5) else Color(0xFF141B28)
        val majorCol = if (isLight) Color(0xFFC2D3EA) else Color(0xFF242E42)
        val zeroCol = if (isLight) Color(0xFF96ACC9) else Color(0xFF42526E)

        // Logarithmic frequency grid lines
        val decades = doubleArrayOf(10.0, 100.0, 1000.0, 10000.0)
        for (d in decades) {
            for (m in 1..9) {
                val f = d * m
                if (f < PeqMath.MIN_FREQ || f > PeqMath.MAX_FREQ) continue
                val x = freqToX(f)
                drawLine(
                    color = if (m == 1 || f == PeqMath.MIN_FREQ) majorCol else minorCol,
                    start = Offset(x, padT),
                    end = Offset(x, padT + plotH),
                    strokeWidth = 1f
                )
            }
        }
        val x20k = freqToX(20000.0)
        drawLine(majorCol, Offset(x20k, padT), Offset(x20k, padT + plotH), strokeWidth = 1f)

        // Horizontal dB lines (+10, +5, 0, -5, -10 dB)
        gridPaint.textSize = 8.5.sp.toPx()
        val dbTicks = intArrayOf(10, 5, 0, -5, -10)
        for (tick in dbTicks) {
            val y = dbToY(tick.toDouble())
            drawLine(
                color = if (tick == 0) zeroCol else minorCol,
                start = Offset(padL, y),
                end = Offset(padL + plotW, y),
                strokeWidth = if (tick == 0) 1.3f else 1f
            )
            val lbl = if (tick > 0) "+$tick" else "$tick"
            drawIntoCanvas { canvas ->
                gridPaint.textAlign = Paint.Align.RIGHT
                canvas.nativeCanvas.drawText(lbl, padL - 4.dp.toPx(), y + 3.dp.toPx(), gridPaint)
            }
        }

        // Frequency axis labels
        val freqLabels = listOf(
            20.0 to "20",
            50.0 to "50",
            100.0 to "100",
            200.0 to "200",
            500.0 to "500",
            1000.0 to "1k",
            2000.0 to "2k",
            5000.0 to "5k",
            10000.0 to "10k",
            20000.0 to "20k"
        )
        drawIntoCanvas { canvas ->
            gridPaint.textAlign = Paint.Align.CENTER
            val yLbl = padT + plotH + 13.dp.toPx()
            for ((f, text) in freqLabels) {
                canvas.nativeCanvas.drawText(text, freqToX(f), yLbl, gridPaint)
            }
        }

        val enabled = pre.peqEnabled
        val zeroY = dbToY(0.0)

        clipRect(padL, padT, padL + plotW, padT + plotH) {
            // Selected band highlight curve (IceBlue)
            if (enabled && selectedBand in pre.bands.indices && pre.bands[selectedBand].enabled) {
                val selPath = Path()
                for (i in freqs.indices) {
                    val x = freqToX(freqs[i])
                    val y = dbToY(selDb[i])
                    if (i == 0) selPath.moveTo(x, y) else selPath.lineTo(x, y)
                }
                drawPath(
                    path = selPath,
                    color = AurallisColors.IceBlue.copy(alpha = 0.50f),
                    style = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }

            // Combined EQ response curve + fill + glow
            val curvePath = Path()
            val fillPath = Path()
            for (i in freqs.indices) {
                val x = freqToX(freqs[i])
                val y = dbToY(totalDb[i])
                if (i == 0) {
                    curvePath.moveTo(x, y)
                    fillPath.moveTo(x, zeroY)
                    fillPath.lineTo(x, y)
                } else {
                    curvePath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
            }
            fillPath.lineTo(freqToX(freqs.last()), zeroY)
            fillPath.close()

            val curveCol = if (enabled) AurallisColors.GoldBright else if (isLight) Color(0xFFA0AEC2) else Color(0xFF5C687C)
            drawPath(
                path = fillPath,
                color = curveCol.copy(alpha = if (enabled) 0.16f else 0.08f)
            )
            if (enabled) {
                drawPath(
                    path = curvePath,
                    color = AurallisColors.Gold.copy(alpha = 0.24f),
                    style = Stroke(width = 4.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }
            drawPath(
                path = curvePath,
                color = curveCol,
                style = Stroke(width = 2.0.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            )

            // Numbered band nodes on the curve
            nodeTextPaint.textSize = 7.5.sp.toPx()
            pre.bands.forEachIndexed { i, b ->
                if (!b.enabled) return@forEachIndexed
                val nx = freqToX(b.freqHz)
                val yDb = if (b.type == 3 || b.type == 4) 0.0 else b.gainDb
                val ny = dbToY(yDb)
                val isSel = (i == selectedBand)
                val nr = (if (isSel) 7.5f else 5.8f).dp.toPx()
                val nodeCol = when {
                    !enabled -> if (isLight) Color(0xFFB4C0D2) else Color(0xFF3A4454)
                    isSel -> AurallisColors.IceBlue
                    else -> AurallisColors.Gold
                }
                drawCircle(color = nodeCol.copy(alpha = 0.92f), radius = nr, center = Offset(nx, ny))
                drawCircle(color = AurallisColors.BgOled, radius = nr, center = Offset(nx, ny), style = Stroke(width = 1.2.dp.toPx()))
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawText("${i + 1}", nx, ny + 2.7.dp.toPx(), nodeTextPaint)
                }
            }
        }
    }
}

/**
 * Compact stepper button (- / +) for precise 0.5 dB, dynamic Hz step, or Q adjustments.
 */
@Composable
fun StepSquareButton(
    text: String,
    enabled: Boolean = true,
    accent: Color = AurallisColors.GoldBright,
    muted: Boolean = false,
    onClick: () -> Unit
) {
    val bg = when {
        !enabled -> AurallisColors.BgOled
        muted -> AurallisColors.BgChassis.copy(alpha = 0.55f)
        else -> AurallisColors.BgControl
    }
    val border = when {
        !enabled -> AurallisColors.BorderSubtle
        muted -> AurallisColors.BorderSubtle.copy(alpha = 0.7f)
        else -> AurallisColors.BorderControl
    }
    val fg = when {
        !enabled -> AurallisColors.TextMuted
        muted -> AurallisColors.TextSecondary.copy(alpha = 0.78f)
        else -> accent
    }
    Box(
        modifier = Modifier
            .size(width = if (muted) 26.dp else 30.dp, height = if (muted) 24.dp else 28.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .border(0.75.dp, border, RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = fg,
            fontSize = if (muted) 13.sp else 14.sp,
            fontWeight = if (muted) FontWeight.Medium else FontWeight.Bold,
            textAlign = TextAlign.Center
        )
    }
}

/**
 * Full PC-equivalent 12-band FP64 Parametric EQ card:
 * - Always shows dB gain values + sliders (0.5 dB step) + -/+ 0.5 dB stepper buttons
 * - Per-band detail controls for LS / PK / HS filter type, dynamic-order Hz adjustment
 *   (default-freq order - 2, e.g. 4000 Hz -> 10 Hz step, 12 kHz -> 100 Hz step), and Q factor
 * - Auto Preamp & Flat reset buttons
 */
@Composable
fun PeqBandsControlCard(
    pre: PreDspSettings,
    selectedBand: Int,
    onSelectBand: (Int) -> Unit,
    onUpdatePreDsp: (PreDspSettings) -> Unit
) {
    val context = LocalContext.current
    val prefs = remember(context) {
        context.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE)
    }
    val defaultBands = remember { PreDspSettings.defaultPeqBands() }
    val activeBandCount = remember(pre.bands) { pre.bands.count { it.enabled } }
    var compactMode by remember(prefs) {
        mutableStateOf(prefs.getBoolean("peqCompactMode", true))
    }

    AurallisCard(
        title = tr("パラメトリック EQ", "Parametric EQ"),
        trailing = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = tr("有効 $activeBandCount/${pre.bands.size}", "Active $activeBandCount/${pre.bands.size}"),
                    color = AurallisColors.TextMuted,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
                val light = AurallisColors.isLightMode
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (light) Color.White.copy(alpha = 0.86f) else Color.White.copy(alpha = 0.08f))
                        .border(
                            0.85.dp,
                            if (light) AurallisColors.BorderControl else Color.White.copy(alpha = 0.36f),
                            RoundedCornerShape(6.dp)
                        )
                        .clickable {
                            val next = !compactMode
                            compactMode = next
                            prefs.edit().putBoolean("peqCompactMode", next).apply()
                        }
                        .padding(horizontal = 9.dp, vertical = 3.5.dp)
                ) {
                    Text(
                        text = if (compactMode) tr("全バンド表示", "Show All") else tr("縮小表示", "Compact"),
                        color = AurallisColors.TextPrimary,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    ) {
        PeqPresetControls(pre, onUpdatePreDsp)
        Spacer(modifier = Modifier.height(8.dp))

        // Subdued Preamp Row (visually recessed so the active EQ band controls stand out cleanly)
        val hasPreamp = abs(pre.peqPreampDb) > 0.01
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(AurallisColors.BgChassis.copy(alpha = 0.42f))
                .border(0.6.dp, AurallisColors.BorderSubtle.copy(alpha = 0.58f), RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(tr("プリアンプ", "Preamp"), color = AurallisColors.TextMuted, fontSize = 10.5.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(AurallisColors.BgControl.copy(alpha = 0.55f))
                            .border(0.6.dp, AurallisColors.BorderSubtle.copy(alpha = 0.78f), RoundedCornerShape(5.dp))
                            .clickable {
                                val auto = PeqMath.computeAutoPreampDb(pre.bands)
                                onUpdatePreDsp(pre.copy(peqPreampDb = auto))
                            }
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = tr("自動補正", "Auto"),
                            color = AurallisColors.TextSecondary.copy(alpha = 0.85f),
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    Text(
                        text = String.format("%+.1f dB", pre.peqPreampDb),
                        color = if (hasPreamp) AurallisColors.Gold.copy(alpha = 0.82f) else AurallisColors.TextMuted,
                        fontSize = 11.5.sp,
                        fontWeight = if (hasPreamp) FontWeight.SemiBold else FontWeight.Normal,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                StepSquareButton("−", muted = true) {
                    val next = PeqMath.snapHalfDb(pre.peqPreampDb - 0.5, -12.0, 6.0)
                    onUpdatePreDsp(pre.copy(peqPreampDb = next))
                }
                Slider(
                    value = pre.peqPreampDb.toFloat().coerceIn(-12f, 6f),
                    onValueChange = { v ->
                        val stepped = PeqMath.snapHalfDb(v.toDouble(), -12.0, 6.0)
                        if (stepped != pre.peqPreampDb) {
                            onUpdatePreDsp(pre.copy(peqPreampDb = stepped))
                        }
                    },
                    valueRange = -12f..6f,
                    colors = SliderDefaults.colors(
                        thumbColor = AurallisColors.TextSecondary.copy(alpha = 0.78f),
                        activeTrackColor = AurallisColors.TextSecondary.copy(alpha = 0.42f),
                        inactiveTrackColor = AurallisColors.BorderSubtle.copy(alpha = 0.48f)
                    ),
                    modifier = Modifier.weight(1f)
                )
                StepSquareButton("+", muted = true) {
                    val next = PeqMath.snapHalfDb(pre.peqPreampDb + 0.5, -12.0, 6.0)
                    onUpdatePreDsp(pre.copy(peqPreampDb = next))
                }
            }
        }

        HorizontalDivider(
            color = AurallisColors.BorderSubtle.copy(alpha = 0.55f),
            thickness = 0.75.dp,
            modifier = Modifier.padding(vertical = 9.dp)
        )

        // In compact mode, show a quick 1..12 band selector strip + ONLY the selected band!
        if (compactMode) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                pre.bands.forEachIndexed { bIdx, b ->
                    val sel = bIdx == selectedBand
                    val hasGain = b.enabled && abs(b.gainDb) > 0.01
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(30.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(
                                when {
                                    sel -> AurallisColors.GoldDarkBg
                                    b.enabled -> AurallisColors.BgChassis.copy(alpha = 0.75f)
                                    else -> AurallisColors.BgChassis.copy(alpha = 0.35f)
                                }
                            )
                            .border(
                                if (sel) 1.dp else 0.65.dp,
                                when {
                                    sel -> AurallisColors.Gold
                                    hasGain -> AurallisColors.GoldDim.copy(alpha = 0.7f)
                                    b.enabled -> AurallisColors.BorderSubtle.copy(alpha = 0.7f)
                                    else -> AurallisColors.BorderSubtle.copy(alpha = 0.35f)
                                },
                                RoundedCornerShape(6.dp)
                            )
                            .clickable { onSelectBand(bIdx) },
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = "${bIdx + 1}",
                                color = when {
                                    sel -> AurallisColors.GoldBright
                                    hasGain -> AurallisColors.TextPrimary
                                    b.enabled -> AurallisColors.TextSecondary.copy(alpha = 0.8f)
                                    else -> AurallisColors.TextMuted.copy(alpha = 0.55f)
                                },
                                fontSize = 10.sp,
                                fontWeight = if (sel || hasGain) FontWeight.Bold else FontWeight.Medium,
                                fontFamily = FontFamily.Monospace
                            )
                            if (hasGain) {
                                Box(
                                    modifier = Modifier
                                        .size(3.dp)
                                        .clip(CircleShape)
                                        .background(if (sel) AurallisColors.GoldBright else AurallisColors.Gold)
                                )
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
        }

        val visibleIndices = if (compactMode) {
            listOf(selectedBand.coerceIn(0, (pre.bands.size - 1).coerceAtLeast(0)))
        } else {
            pre.bands.indices.toList()
        }

        // Parametric EQ Bands (all 12 or selected-only in compact mode)
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            visibleIndices.forEach { idx ->
                val band = pre.bands[idx]
                var expanded by rememberSaveable(idx) { mutableStateOf(false) }
                val defaultBand = defaultBands.getOrNull(idx) ?: band
                val freqStep = PeqMath.freqStepForDefault(defaultBand.freqHz)
                val freqRange = PeqMath.freqRangeForDefault(defaultBand.freqHz, band.freqHz)
                val isSel = (idx == selectedBand)
                val typeTag = PeqMath.typeLabel(band.type)
                val freqStr = PeqMath.formatFreq(band.freqHz)

                fun updateBand(nextBand: PeqBandState) {
                    val list = pre.bands.toMutableList()
                    list[idx] = nextBand
                    onSelectBand(idx)
                    onUpdatePreDsp(pre.copy(bands = list))
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (isSel) AurallisColors.BgOled else AurallisColors.BgControl)
                        .border(
                            0.75.dp,
                            if (isSel) AurallisColors.Gold.copy(alpha = 0.7f) else AurallisColors.BorderSubtle,
                            RoundedCornerShape(9.dp)
                        )
                        .clickable { onSelectBand(idx) }
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    // Always-visible top line: Band # toggle + Type/Freq tag + dB readout
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(
                                modifier = Modifier
                                    .size(width = 26.dp, height = 22.dp)
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(if (band.enabled) AurallisColors.EmeraldBg else AurallisColors.BgHeader)
                                    .border(
                                        0.75.dp,
                                        if (band.enabled) AurallisColors.EmeraldBorder else AurallisColors.BorderSubtle,
                                        RoundedCornerShape(5.dp)
                                    )
                                    .clickable { updateBand(band.copy(enabled = !band.enabled)) },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "${idx + 1}",
                                    color = if (band.enabled) AurallisColors.Emerald else AurallisColors.TextMuted,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            Text(
                                text = typeTag,
                                color = if (band.enabled) AurallisColors.Gold else AurallisColors.TextMuted,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace
                            )
                            Text(
                                text = freqStr,
                                color = if (band.enabled) AurallisColors.TextPrimary else AurallisColors.TextMuted,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                        Text(
                            text = String.format("%+.1f dB", band.gainDb),
                            color = when {
                                !band.enabled -> AurallisColors.TextMuted
                                abs(band.gainDb) > 0.01 -> AurallisColors.GoldBright
                                else -> AurallisColors.TextSecondary
                            },
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        PeqButton(
                            label = if (expanded) tr("詳細 ▲", "Details ▲") else tr("詳細 ▼", "Details ▼"),
                            highlighted = expanded,
                            subtle = !expanded,
                            modifier = Modifier.heightIn(min = 28.dp)
                        ) {
                            expanded = !expanded
                            onSelectBand(idx)
                        }
                    }

                    // Always-visible dB gain control row (- 0.5 dB / Slider / + 0.5 dB)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        StepSquareButton("−", enabled = band.enabled) {
                            val nextDb = PeqMath.snapHalfDb(band.gainDb - 0.5)
                            updateBand(band.copy(gainDb = nextDb))
                        }
                        Slider(
                            value = band.gainDb.toFloat().coerceIn(-12f, 12f),
                            onValueChange = { v ->
                                val stepped = PeqMath.snapHalfDb(v.toDouble())
                                if (stepped != band.gainDb) {
                                    updateBand(band.copy(gainDb = stepped))
                                }
                            },
                            valueRange = -12f..12f,
                            enabled = band.enabled,
                            modifier = Modifier.weight(1f)
                        )
                        StepSquareButton("+", enabled = band.enabled) {
                            val nextDb = PeqMath.snapHalfDb(band.gainDb + 0.5)
                            updateBand(band.copy(gainDb = nextDb))
                        }
                    }

                    // Expandable EQ Detail Settings (LS / PK / HS + Hz adjustment + Q factor)
                    AnimatedVisibility(visible = expanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            HorizontalDivider(color = AurallisColors.BorderSubtle, thickness = 0.5.dp)

                            // Filter Type Selector: LS / PK / HS
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(tr("タイプ", "Type"), color = AurallisColors.TextMuted, fontSize = 10.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                    listOf(1 to "LS", 0 to "PK", 2 to "HS").forEach { (typeId, label) ->
                                        val activeType = band.type == typeId
                                        Box(
                                            modifier = Modifier
                                                .width(46.dp)
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(if (activeType) AurallisColors.GoldDarkBg else AurallisColors.BgHeader)
                                                .border(
                                                    0.75.dp,
                                                    if (activeType) AurallisColors.Gold else AurallisColors.BorderControl,
                                                    RoundedCornerShape(6.dp)
                                                )
                                                .clickable(enabled = band.enabled) {
                                                    updateBand(band.copy(type = typeId))
                                                }
                                                .padding(vertical = 4.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = label,
                                                color = if (activeType) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold,
                                                fontFamily = FontFamily.Monospace
                                            )
                                        }
                                    }
                                }
                            }

                            // Frequency (Hz) adjustment with 2-order-lower step size + -/+ buttons
                            val stepInt = freqStep.toInt().coerceAtLeast(1)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(tr("周波数 (±${stepInt} Hz)", "Freq (±${stepInt} Hz)"), color = AurallisColors.TextMuted, fontSize = 10.sp)
                                Text(
                                    text = "${band.freqHz.roundToInt()} Hz",
                                    color = if (band.enabled) AurallisColors.IceBlue else AurallisColors.TextMuted,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                StepSquareButton("−", enabled = band.enabled, accent = AurallisColors.IceBlue) {
                                    val nextHz = PeqMath.snapToStep(band.freqHz - freqStep, freqStep)
                                        .coerceIn(freqRange.start, freqRange.endInclusive)
                                    updateBand(band.copy(freqHz = nextHz))
                                }
                                Slider(
                                    value = band.freqHz.toFloat().coerceIn(freqRange.start.toFloat(), freqRange.endInclusive.toFloat()),
                                    onValueChange = { v ->
                                        val snapped = PeqMath.snapToStep(v.toDouble(), freqStep)
                                            .coerceIn(freqRange.start, freqRange.endInclusive)
                                        if (abs(snapped - band.freqHz) >= 0.5) {
                                            updateBand(band.copy(freqHz = snapped))
                                        }
                                    },
                                    valueRange = freqRange.start.toFloat()..freqRange.endInclusive.toFloat(),
                                    enabled = band.enabled,
                                    modifier = Modifier.weight(1f)
                                )
                                StepSquareButton("+", enabled = band.enabled, accent = AurallisColors.IceBlue) {
                                    val nextHz = PeqMath.snapToStep(band.freqHz + freqStep, freqStep)
                                        .coerceIn(freqRange.start, freqRange.endInclusive)
                                    updateBand(band.copy(freqHz = nextHz))
                                }
                            }

                            // Q factor adjustment (0.2 .. 10.0, 0.1 step)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(tr("Q 値 (±0.1)", "Q (±0.1)"), color = AurallisColors.TextMuted, fontSize = 10.sp)
                                Text(
                                    text = String.format("%.1f", band.q),
                                    color = if (band.enabled) AurallisColors.TextPrimary else AurallisColors.TextMuted,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                StepSquareButton("−", enabled = band.enabled, accent = AurallisColors.TextPrimary) {
                                    val nextQ = ((band.q - 0.1) * 10.0).roundToInt() / 10.0
                                    updateBand(band.copy(q = nextQ.coerceIn(0.2, 10.0)))
                                }
                                Slider(
                                    value = band.q.toFloat().coerceIn(0.2f, 10f),
                                    onValueChange = { v ->
                                        val snapped = ((v * 10.0).roundToInt() / 10.0).coerceIn(0.2, 10.0)
                                        if (abs(snapped - band.q) >= 0.05) {
                                            updateBand(band.copy(q = snapped))
                                        }
                                    },
                                    valueRange = 0.2f..10f,
                                    enabled = band.enabled,
                                    modifier = Modifier.weight(1f)
                                )
                                StepSquareButton("+", enabled = band.enabled, accent = AurallisColors.TextPrimary) {
                                    val nextQ = ((band.q + 0.1) * 10.0).roundToInt() / 10.0
                                    updateBand(band.copy(q = nextQ.coerceIn(0.2, 10.0)))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
