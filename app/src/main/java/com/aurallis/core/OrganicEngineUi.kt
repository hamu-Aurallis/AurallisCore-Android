package com.aurallis.core

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * PC-faithful Aurallis Organic Engine OLED deck for Android:
 * - Deep OLED chassis with top warm amber-gold shimmer when active
 * - Header LED + title + PC-style Voicing ("質感 ON" / "フラット") and Power ("ON" / "OFF") pill toggles
 * - Left vector showcase: 300B SET Tube / KT88 Power Tube / Pure Class-A Semiconductor Heatsink
 *   (tap to toggle power; filament/bias glow smoothly responds to drive & iron/body)
 * - Right compressed controls: PC-style topology dropdown + 3 precision sliders with
 *   emerald sweet-spot range guides, optimal detent ticks, and tap-value-to-reset.
 */
@Composable
fun AurallisOrganicEngineDeck(
    settings: DspSettings,
    onUpdateOrganic: (OrganicSettings) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false
) {
    val org = settings.organic
    val lowRateBypass = settings.outputMode == OutputMode.PCM && settings.targetRateMode.mult in listOf(0, 2)
    val effectiveOn = org.enabled && !lowRateBypass
    val deckShape = RoundedCornerShape(12.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(deckShape)
            .background(AurallisColors.BgOled)
            .border(
                width = 1.dp,
                color = if (effectiveOn) AurallisColors.AmberBorder.copy(alpha = 0.78f) else AurallisColors.BorderOled,
                shape = deckShape
            )
            .drawWithContent {
                drawContent()
                if (effectiveOn) {
                    val pad = 16.dp.toPx()
                    val endX = (size.width - pad).coerceAtLeast(pad + 20f)
                    drawLine(
                        brush = Brush.horizontalGradient(
                            colorStops = arrayOf(
                                0f to Color.Transparent,
                                0.35f to AurallisColors.Amber.copy(alpha = 0.78f),
                                0.72f to AurallisColors.Gold.copy(alpha = 0.42f),
                                1f to Color.Transparent
                            ),
                            startX = pad,
                            endX = endX
                        ),
                        start = Offset(pad, 1.dp.toPx()),
                        end = Offset(endX, 1.dp.toPx()),
                        strokeWidth = 1.8.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }
            .padding(horizontal = if (compact) 10.dp else 12.dp, vertical = if (compact) 8.dp else 10.dp)
    ) {
        // Header: Glowing status LED + Title + PC-style Pill Toggles
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Status LED dot
            Canvas(modifier = Modifier.size(12.dp)) {
                val r = 3.6.dp.toPx()
                val ledCol = when {
                    effectiveOn -> Color(0xFFFFA842)
                    org.enabled -> AurallisColors.Amber.copy(alpha = 0.65f)
                    else -> Color(0xFF424E62)
                }
                if (effectiveOn) {
                    drawCircle(
                        color = ledCol.copy(alpha = 0.30f),
                        radius = r * 1.75f,
                        center = center
                    )
                }
                drawCircle(color = ledCol, radius = r, center = center)
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "Aurallis Organic Engine",
                color = if (effectiveOn) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(6.dp))
            OrganicPillToggle(
                label = if (org.enabled && org.voicing) tr("質感 ON", "Voicing ON") else tr("フラット", "Flat"),
                checked = org.enabled && org.voicing,
                enabled = org.enabled,
                primaryAmber = false,
                onClick = { onUpdateOrganic(org.copy(voicing = !org.voicing)) }
            )
            Spacer(modifier = Modifier.width(5.dp))
            OrganicPillToggle(
                label = if (org.enabled) "ON" else "OFF",
                checked = org.enabled,
                enabled = true,
                primaryAmber = true,
                onClick = { onUpdateOrganic(org.copy(enabled = !org.enabled)) }
            )
        }

        Spacer(modifier = Modifier.height(if (compact) 5.dp else 8.dp))
        HorizontalDivider(color = AurallisColors.BorderOled, thickness = 1.dp)

        if (org.enabled && lowRateBypass) {
            Spacer(modifier = Modifier.height(if (compact) 4.dp else 7.dp))
            Text(
                text = tr(
                    "※ PCM 176.4 kHz 未満は自動バイパス（4x 以上または DSD 推奨）",
                    "* Auto-bypassed below 176.4 kHz PCM (4x or DSD recommended)"
                ),
                color = AurallisColors.Amber.copy(alpha = 0.90f),
                fontSize = if (compact) 10.sp else 10.5.sp,
                lineHeight = 13.sp
            )
        }

        Spacer(modifier = Modifier.height(if (compact) 6.dp else 9.dp))

        // Split Body: Left Showcase Visual + Right Compressed Controls
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.Top
        ) {
            // Left: Tall recessed Vacuum Tube / Pure Class-A showcase window
            OrganicStageVisual(
                topology = org.topology,
                lit = org.enabled,
                bypassed = lowRateBypass,
                intensity = ((org.drive + org.iron) / 200.0).coerceIn(0.0, 1.0),
                showBadge = true,
                onClick = { onUpdateOrganic(org.copy(enabled = !org.enabled)) },
                modifier = Modifier
                    .width(if (compact) 84.dp else 92.dp)
                    .fillMaxHeight()
                    .heightIn(min = if (compact) 172.dp else 212.dp)
            )

            Spacer(modifier = Modifier.width(if (compact) 8.dp else 10.dp))

            // Right: Topology Dropdown + 3 Compressed Precision Sliders
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 7.dp)
            ) {
                OrganicTopologySelector(
                    selected = org.topology,
                    active = effectiveOn,
                    onSelect = { topo ->
                        onUpdateOrganic(
                            org.copy(
                                topology = topo,
                                drive = topo.recDrive,
                                iron = topo.recIron,
                                harmonic = topo.recHarmonic
                            )
                        )
                    }
                )

                val isClassA = org.topology == OrganicTopology.CLASS_A
                OrganicPrecisionSlider(
                    title = if (isClassA) "BIAS" else "TUBE",
                    subtitle = if (isClassA) tr("A級バイアス", "Class-A Bias") else tr("艶・ドライブ", "Tube Drive"),
                    value = org.drive,
                    defaultValue = org.topology.recDrive,
                    sweetRange = org.topology.sweetDrive,
                    lit = effectiveOn,
                    onValueChange = { onUpdateOrganic(org.copy(drive = it)) }
                )

                OrganicPrecisionSlider(
                    title = if (isClassA) "BODY" else "IRON",
                    subtitle = if (isClassA) tr("低域密度", "Low-End Density") else tr("太さ・鉄芯", "Transformer Iron"),
                    value = org.iron,
                    defaultValue = org.topology.recIron,
                    sweetRange = org.topology.sweetIron,
                    lit = effectiveOn,
                    onValueChange = { onUpdateOrganic(org.copy(iron = it)) }
                )

                OrganicPrecisionSlider(
                    title = "H2↔H3",
                    subtitle = tr("倍音バランス", "Harmonic Balance"),
                    value = org.harmonic,
                    defaultValue = org.topology.recHarmonic,
                    sweetRange = org.topology.sweetHarmonic,
                    lit = effectiveOn,
                    onValueChange = { onUpdateOrganic(org.copy(harmonic = it)) }
                )

                if (!compact) {
                    Text(
                        text = tr("左右ドラッグ調整 · %タップで推奨値", "Drag horizontally · Tap % for preset"),
                        color = AurallisColors.TextMuted,
                        fontSize = 9.5.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

@Composable
private fun OrganicPillToggle(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    primaryAmber: Boolean,
    onClick: () -> Unit
) {
    val light = AurallisColors.isLightMode
    val fillCol = if (light) {
        when {
            !enabled -> Color(0xB8F0F4FA)
            checked && primaryAmber -> AurallisColors.AmberBg
            checked -> AurallisColors.GoldDarkBg
            else -> Color(0xEBFFFFFF)
        }
    } else {
        when {
            !enabled -> Color(0xFF12161E)
            checked && primaryAmber -> Color(0xFF382410)
            checked -> Color(0xFF1E2634)
            else -> Color(0xFF141A24)
        }
    }
    val borderCol = when {
        !enabled -> if (light) AurallisColors.BorderSubtle else Color(0xFF222A38)
        checked && primaryAmber -> AurallisColors.Amber
        checked -> AurallisColors.Gold
        else -> if (light) AurallisColors.BorderControl else AurallisColors.BorderSubtle
    }
    val textCol = when {
        !enabled -> AurallisColors.TextDisabled
        checked -> AurallisColors.GoldBright
        else -> AurallisColors.TextSecondary
    }
    val dotCol = when {
        !enabled -> if (light) Color(0xFFB4C0D2) else Color(0xFF3E4654)
        checked && primaryAmber -> if (light) AurallisColors.Amber else Color(0xFFFFA842)
        checked -> AurallisColors.Gold
        else -> if (light) Color(0xFFA2B0C4) else Color(0xFF4A566A)
    }

    val shape = RoundedCornerShape(50)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(fillCol)
            .border(if (checked && enabled) 1.1.dp else 0.9.dp, borderCol, shape)
            .clickable(enabled = enabled, role = Role.Switch, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Canvas(modifier = Modifier.size(8.dp)) {
            val r = 2.6.dp.toPx()
            if (enabled && checked) {
                drawCircle(color = dotCol.copy(alpha = 0.30f), radius = r * 1.65f, center = center)
            }
            drawCircle(color = dotCol, radius = r, center = center)
        }
        Text(
            text = label,
            color = textCol,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}

@Composable
private fun OrganicTopologySelector(
    selected: OrganicTopology,
    active: Boolean,
    onSelect: (OrganicTopology) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val light = AurallisColors.isLightMode
    val shape = RoundedCornerShape(6.dp)
    Box(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(if (light) Color(0xF2FFFFFF) else Color(0xFF101620))
                .border(
                    width = 1.dp,
                    color = if (active) AurallisColors.Gold.copy(alpha = 0.85f) else AurallisColors.BorderControl,
                    shape = shape
                )
                .clickable(role = Role.DropdownList) { expanded = true }
                .padding(horizontal = 9.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = selected.pcTitle,
                color = AurallisColors.TextPrimary,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Canvas(modifier = Modifier.size(10.dp)) {
                val p = Path().apply {
                    moveTo(1.5.dp.toPx(), 3.2.dp.toPx())
                    lineTo(size.width * 0.5f, 7.0.dp.toPx())
                    lineTo(size.width - 1.5.dp.toPx(), 3.2.dp.toPx())
                }
                drawPath(
                    path = p,
                    color = if (active) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                    style = Stroke(width = 1.3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .background(AurallisColors.BgDialog)
                .border(1.dp, AurallisColors.BorderControl, RoundedCornerShape(8.dp))
        ) {
            OrganicTopology.entries.forEach { topo ->
                val isSel = topo == selected
                DropdownMenuItem(
                    text = {
                        Column(modifier = Modifier.padding(vertical = 2.dp)) {
                            Text(
                                text = topo.pcTitle,
                                color = if (isSel) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                                fontSize = 12.5.sp,
                                fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium
                            )
                            Text(
                                text = topo.desc,
                                color = AurallisColors.TextSecondary,
                                fontSize = 10.5.sp
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        onSelect(topo)
                    }
                )
            }
        }
    }
}

@Composable
private fun OrganicPrecisionSlider(
    title: String,
    subtitle: String,
    value: Double,
    defaultValue: Double,
    sweetRange: IntRange,
    lit: Boolean,
    onValueChange: (Double) -> Unit
) {
    val clampedVal = value.coerceIn(0.0, 100.0)
    val frac = (clampedVal / 100.0).toFloat()
    val defFrac = (defaultValue / 100.0).toFloat().coerceIn(0f, 1f)
    val sweetStartFrac = (sweetRange.first / 100f).coerceIn(0f, 1f)
    val sweetEndFrac = (sweetRange.last / 100f).coerceIn(sweetStartFrac, 1f)

    var dragging by remember { mutableStateOf(false) }
    val latestOnChange by rememberUpdatedState(onValueChange)

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = title,
                    color = if (lit) AurallisColors.Gold else AurallisColors.TextSecondary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = subtitle,
                    color = AurallisColors.TextMuted,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = "${clampedVal.roundToInt()}%",
                color = when {
                    !lit -> AurallisColors.TextMuted
                    dragging -> AurallisColors.GoldBright
                    else -> AurallisColors.TextPrimary
                },
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(role = Role.Button) { latestOnChange(defaultValue) }
                    .padding(horizontal = 4.dp, vertical = 1.dp)
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(26.dp)
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        val pad = 8.dp.toPx()
                        val usable = (size.width - pad * 2f).coerceAtLeast(1f)
                        val f = ((offset.x - pad) / usable).coerceIn(0f, 1f)
                        latestOnChange((f * 100f).roundToInt().toDouble())
                    }
                }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            dragging = true
                            val pad = 8.dp.toPx()
                            val usable = (size.width - pad * 2f).coerceAtLeast(1f)
                            val f = ((offset.x - pad) / usable).coerceIn(0f, 1f)
                            latestOnChange((f * 100f).roundToInt().toDouble())
                        },
                        onDragEnd = { dragging = false },
                        onDragCancel = { dragging = false },
                        onHorizontalDrag = { change, _ ->
                            change.consume()
                            val pad = 8.dp.toPx()
                            val usable = (size.width - pad * 2f).coerceAtLeast(1f)
                            val f = ((change.position.x - pad) / usable).coerceIn(0f, 1f)
                            latestOnChange((f * 100f).roundToInt().toDouble())
                        }
                    )
                }
        ) {
            val light = AurallisColors.isLightMode
            Canvas(modifier = Modifier.fillMaxSize()) {
                val pad = 8.dp.toPx()
                val trackStart = pad
                val trackEnd = (size.width - pad).coerceAtLeast(pad + 1f)
                val trackW = trackEnd - trackStart
                val cy = size.height * 0.56f
                val trackH = 4.0.dp.toPx()

                // 1. Emerald sweet-spot guide line just above the track (mirrors PC green outer arc)
                val swY = cy - 6.8.dp.toPx()
                val swX0 = trackStart + sweetStartFrac * trackW
                val swX1 = trackStart + sweetEndFrac * trackW
                drawLine(
                    color = if (lit) AurallisColors.Emerald.copy(alpha = 0.55f) else if (light) Color(0xFFBFD8D0) else Color(0xFF2E4E46),
                    start = Offset(swX0, swY),
                    end = Offset(swX1, swY),
                    strokeWidth = 2.0.dp.toPx(),
                    cap = StrokeCap.Round
                )

                // 2. Optimal default detent tick
                val defX = trackStart + defFrac * trackW
                drawLine(
                    color = if (lit) AurallisColors.GoldBright else if (light) Color(0xFFB0BDD0) else Color(0xFF444E60),
                    start = Offset(defX, swY - 2.2.dp.toPx()),
                    end = Offset(defX, swY + 2.2.dp.toPx()),
                    strokeWidth = 1.4.dp.toPx(),
                    cap = StrokeCap.Round
                )

                // 3. Recessed track
                drawLine(
                    color = if (light) Color(0xFFD6E0EE) else Color(0xFF181F2C),
                    start = Offset(trackStart, cy),
                    end = Offset(trackEnd, cy),
                    strokeWidth = trackH,
                    cap = StrokeCap.Round
                )

                // 4. Illuminated active fill
                val activeX = trackStart + frac * trackW
                if (activeX > trackStart + 0.5f) {
                    if (lit) {
                        drawLine(
                            color = AurallisColors.Amber.copy(alpha = if (dragging) 0.34f else 0.20f),
                            start = Offset(trackStart, cy),
                            end = Offset(activeX, cy),
                            strokeWidth = trackH * 2.1f,
                            cap = StrokeCap.Round
                        )
                    }
                    val fillCol = when {
                        !lit -> if (light) Color(0xFFAEBBD0) else Color(0xFF404C60)
                        dragging -> AurallisColors.GoldBright
                        else -> AurallisColors.Gold
                    }
                    drawLine(
                        color = fillCol,
                        start = Offset(trackStart, cy),
                        end = Offset(activeX, cy),
                        strokeWidth = trackH,
                        cap = StrokeCap.Round
                    )
                }

                // 5. Machined circular knob thumb
                val thumbR = if (dragging) 7.5.dp.toPx() else 6.5.dp.toPx()
                drawCircle(
                    color = Color.Black.copy(alpha = if (light) 0.16f else 0.55f),
                    radius = thumbR + 1.dp.toPx(),
                    center = Offset(activeX, cy + 1.dp.toPx())
                )
                drawCircle(
                    brush = Brush.verticalGradient(
                        if (light) listOf(Color(0xFFFFFFFF), Color(0xFFEAF0F8))
                        else listOf(Color(0xFF3E4A60), Color(0xFF141923)),
                        startY = cy - thumbR,
                        endY = cy + thumbR
                    ),
                    radius = thumbR,
                    center = Offset(activeX, cy)
                )
                drawCircle(
                    color = if (lit) AurallisColors.GoldBright else Color(0xFF5A6880),
                    radius = thumbR,
                    center = Offset(activeX, cy),
                    style = Stroke(width = 1.25.dp.toPx())
                )
                drawCircle(
                    color = if (lit) AurallisColors.GoldBright else Color(0xFF64748B),
                    radius = 2.0.dp.toPx(),
                    center = Offset(activeX, cy)
                )
            }
        }
    }
}

/**
 * Vector showcase ported directly from PC TubeAmpPanel.cs (VacuumTubeVisual):
 * - WARM    : ST-300B coke-bottle SET triode vacuum tube ("SET")
 * - RICH    : Straight-walled KT88 power pentode with silver getter & dual heaters ("POWER")
 * - CLASS_A : Machined anodized heatsink chassis + gold traces + glowing bias die ("CLASS A")
 */
@Composable
fun OrganicStageVisual(
    topology: OrganicTopology,
    lit: Boolean,
    bypassed: Boolean,
    intensity: Double,
    modifier: Modifier = Modifier,
    showBadge: Boolean = true,
    onClick: (() -> Unit)? = null
) {
    val activeGlow = lit && !bypassed
    val targetFactor = if (activeGlow) (0.42f + 0.58f * intensity.toFloat().coerceIn(0f, 1f)) else 0f
    val gFactor by animateFloatAsState(
        targetValue = targetFactor,
        animationSpec = tween(durationMillis = 360, easing = FastOutSlowInEasing),
        label = "organicGlow"
    )
    val isGlowing = gFactor > 0.02f

    val badgePaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
    }

    val shape = RoundedCornerShape(9.dp)
    val clickMod = if (onClick != null) {
        Modifier.clickable(role = Role.Button, onClick = onClick)
    } else {
        Modifier
    }

    Canvas(
        modifier = modifier
            .clip(shape)
            .then(clickMod)
    ) {
        val w = size.width
        val h = size.height
        if (w < 20f || h < 36f) return@Canvas

        val sc = (w / 72.dp.toPx()).coerceIn(0.45f, 1.35f)
        val corner = CornerRadius(9.dp.toPx(), 9.dp.toPx())

        // 1. Recessed showcase background
        drawRoundRect(
            brush = Brush.verticalGradient(
                colors = listOf(
                    if (isGlowing) Color(0xFF141210) else Color(0xFF0A0E14),
                    Color(0xFF070A0E)
                )
            ),
            cornerRadius = corner
        )

        // 2. Warm ambient bloom behind glass/chassis when ON
        if (isGlowing) {
            val cxG = w * 0.5f
            val cyG = h * 0.45f
            val radW = (w * 0.72f).coerceAtLeast(1f)
            val radH = (h * 0.54f).coerceAtLeast(1f)
            scale(scaleX = 1f, scaleY = radH / radW, pivot = Offset(cxG, cyG)) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xFFFF9434).copy(alpha = (0.34f * gFactor).coerceIn(0f, 1f)),
                            Color(0xFFFF8228).copy(alpha = 0f)
                        ),
                        center = Offset(cxG, cyG),
                        radius = radW
                    ),
                    radius = radW,
                    center = Offset(cxG, cyG)
                )
            }
        }

        // 3. Topology-specific artwork
        when (topology) {
            OrganicTopology.WARM -> drawSetTriodeTube(w, h, sc, isGlowing, gFactor, showBadge, badgePaint)
            OrganicTopology.RICH -> drawPowerTubeRich(w, h, sc, isGlowing, gFactor, showBadge, badgePaint)
            OrganicTopology.CLASS_A -> drawClassASemiconductor(w, h, sc, isGlowing, gFactor, showBadge, badgePaint)
        }

        // 4. Outer showcase frame border
        val borderCol = if (isGlowing) {
            val accent = if (topology == OrganicTopology.CLASS_A) AurallisColors.Gold else AurallisColors.Amber
            accent.copy(alpha = (0.42f * gFactor).coerceIn(0.18f, 0.55f))
        } else {
            Color(0xFF1C2432)
        }
        drawRoundRect(
            color = borderCol,
            topLeft = Offset(0.6f, 0.6f),
            size = Size(w - 1.2f, h - 1.2f),
            cornerRadius = corner,
            style = Stroke(width = 1.dp.toPx())
        )
    }
}

private fun DrawScope.drawSetTriodeTube(
    w: Float,
    h: Float,
    sc: Float,
    activeGlow: Boolean,
    gFactor: Float,
    showBadge: Boolean,
    badgePaint: Paint
) {
    val cx = w * 0.5f
    val topY = h * 0.06f
    val baseTopY = if (showBadge) h * 0.68f else h * 0.74f
    val baseBotY = if (showBadge) h * 0.78f else h * 0.87f
    val pinBotY = if (showBadge) h * 0.83f else h * 0.94f
    val bulbH = baseTopY - topY
    val maxHalfW = min(w * 0.34f, bulbH * 0.33f)
    val domeHalfW = maxHalfW * 0.54f
    val waistHalfW = maxHalfW * 0.82f

    // Classic ST-300B "coke-bottle" glass silhouette
    val glassPath = Path().apply {
        moveTo(cx - waistHalfW, baseTopY)
        cubicTo(
            cx - maxHalfW * 1.08f, baseTopY - bulbH * 0.25f,
            cx - maxHalfW * 1.05f, topY + bulbH * 0.38f,
            cx - domeHalfW, topY + bulbH * 0.20f
        )
        cubicTo(
            cx - domeHalfW * 0.85f, topY,
            cx + domeHalfW * 0.85f, topY,
            cx + domeHalfW, topY + bulbH * 0.20f
        )
        cubicTo(
            cx + maxHalfW * 1.05f, topY + bulbH * 0.38f,
            cx + maxHalfW * 1.08f, baseTopY - bulbH * 0.25f,
            cx + waistHalfW, baseTopY
        )
        close()
    }

    // Subtle glass body fill
    drawPath(
        path = glassPath,
        brush = Brush.horizontalGradient(
            colors = listOf(
                if (activeGlow) Color(0xFFF0AF69).copy(alpha = 0.18f * gFactor + 0.04f) else Color(0xFF7894BC).copy(alpha = 0.12f),
                Color(0xFF0E121A).copy(alpha = 0.35f)
            ),
            startX = cx - maxHalfW,
            endX = cx + maxHalfW
        )
    )

    // Internal anode plate cylinder
    val plateW = maxHalfW * 0.96f
    val plateH = bulbH * 0.44f
    val plateX = cx - plateW * 0.5f
    val plateY = topY + bulbH * 0.32f
    drawRect(
        brush = Brush.horizontalGradient(
            listOf(Color(0xFF303846), Color(0xFF141821)),
            startX = plateX,
            endX = plateX + plateW
        ),
        topLeft = Offset(plateX, plateY),
        size = Size(plateW, plateH)
    )
    drawRect(
        color = if (activeGlow) Color(0xFFB9824E).copy(alpha = 0.52f) else Color(0xFF48566C).copy(alpha = 0.7f),
        topLeft = Offset(plateX, plateY),
        size = Size(plateW, plateH),
        style = Stroke(width = 1.dp.toPx() * sc)
    )

    // Mica top & bottom spacer discs
    val micaStroke = (1.1.dp.toPx() * sc).coerceAtLeast(1f)
    drawLine(
        color = Color(0xFF9BAAC3).copy(alpha = 0.38f),
        start = Offset(cx - maxHalfW * 0.66f, plateY - 2.5.dp.toPx() * sc),
        end = Offset(cx + maxHalfW * 0.66f, plateY - 2.5.dp.toPx() * sc),
        strokeWidth = micaStroke
    )
    drawLine(
        color = Color(0xFF9BAAC3).copy(alpha = 0.38f),
        start = Offset(cx - maxHalfW * 0.66f, plateY + plateH + 2.5.dp.toPx() * sc),
        end = Offset(cx + maxHalfW * 0.66f, plateY + plateH + 2.5.dp.toPx() * sc),
        strokeWidth = micaStroke
    )

    // Support rods
    val rodStroke = (1.0.dp.toPx() * sc).coerceAtLeast(1f)
    drawLine(
        color = Color(0xFF8291A8).copy(alpha = 0.38f),
        start = Offset(cx - plateW * 0.28f, plateY + plateH),
        end = Offset(cx - plateW * 0.28f, baseTopY),
        strokeWidth = rodStroke
    )
    drawLine(
        color = Color(0xFF8291A8).copy(alpha = 0.38f),
        start = Offset(cx + plateW * 0.28f, plateY + plateH),
        end = Offset(cx + plateW * 0.28f, baseTopY),
        strokeWidth = rodStroke
    )

    // Internal glowing tungsten-amber filament core
    val coreY0 = plateY + plateH * 0.14f
    val coreY1 = plateY + plateH * 0.86f
    if (activeGlow) {
        val fgW = (maxHalfW * 0.94f).coerceAtLeast(1f)
        val fgH = (plateH * 0.86f).coerceAtLeast(1f)
        val fgCy = (coreY0 + coreY1) * 0.5f
        scale(scaleX = 1f, scaleY = fgH / fgW, pivot = Offset(cx, fgCy)) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFFFFA23E).copy(alpha = (0.82f * gFactor).coerceIn(0f, 1f)),
                        Color(0xFFFF781E).copy(alpha = 0f)
                    ),
                    center = Offset(cx, fgCy),
                    radius = fgW
                ),
                radius = fgW,
                center = Offset(cx, fgCy)
            )
        }
        drawLine(
            color = Color(0xFFFFAF4E).copy(alpha = (0.58f * gFactor).coerceIn(0f, 1f)),
            start = Offset(cx, coreY0),
            end = Offset(cx, coreY1),
            strokeWidth = (3.8.dp.toPx() * sc).coerceAtLeast(2.5f),
            cap = StrokeCap.Round
        )
        drawLine(
            color = Color(0xFFFFE2A4).copy(alpha = (0.96f * gFactor).coerceIn(0f, 1f)),
            start = Offset(cx, coreY0),
            end = Offset(cx, coreY1),
            strokeWidth = (1.6.dp.toPx() * sc).coerceAtLeast(1.2f),
            cap = StrokeCap.Round
        )
        val tipR = (2.5.dp.toPx() * sc).coerceAtLeast(1.8f)
        val tipCol = Color(0xFFFFC05C).copy(alpha = (0.90f * gFactor).coerceIn(0f, 1f))
        drawOval(tipCol, topLeft = Offset(cx - tipR, plateY - tipR * 0.9f), size = Size(tipR * 2f, tipR * 1.8f))
        drawOval(tipCol, topLeft = Offset(cx - tipR * 0.85f, plateY + plateH - tipR * 0.5f), size = Size(tipR * 1.7f, tipR * 1.6f))
    } else {
        drawLine(
            color = Color(0xFF64768E).copy(alpha = 0.45f),
            start = Offset(cx, coreY0),
            end = Offset(cx, coreY1),
            strokeWidth = (1.2.dp.toPx() * sc).coerceAtLeast(1f)
        )
    }

    // Specular glass highlight arc on left wall
    val specPath = Path().apply {
        moveTo(cx - maxHalfW * 0.78f, baseTopY - bulbH * 0.14f)
        cubicTo(
            cx - maxHalfW * 0.88f, baseTopY - bulbH * 0.36f,
            cx - maxHalfW * 0.84f, topY + bulbH * 0.36f,
            cx - domeHalfW * 0.65f, topY + bulbH * 0.18f
        )
    }
    drawPath(
        path = specPath,
        color = Color(0xFFEBF5FF).copy(alpha = if (activeGlow) 0.42f else 0.28f),
        style = Stroke(width = (1.4.dp.toPx() * sc).coerceAtLeast(1f), cap = StrokeCap.Round)
    )

    // Outer glass rim
    drawPath(
        path = glassPath,
        color = if (activeGlow) Color(0xFFEBC38A).copy(alpha = 0.70f) else Color(0xFF829CBC).copy(alpha = 0.45f),
        style = Stroke(width = (1.2.dp.toPx() * sc).coerceAtLeast(1f))
    )

    // Machined anodized base collar + gold ring trim
    val baseW = waistHalfW * 2.08f
    val baseX = cx - baseW * 0.5f
    val baseH = baseBotY - baseTopY
    val baseCorner = CornerRadius(2.5.dp.toPx() * sc, 2.5.dp.toPx() * sc)
    drawRoundRect(
        brush = Brush.horizontalGradient(
            listOf(Color(0xFF343C4C), Color(0xFF12161E)),
            startX = baseX,
            endX = baseX + baseW
        ),
        topLeft = Offset(baseX, baseTopY),
        size = Size(baseW, baseH),
        cornerRadius = baseCorner
    )
    drawRoundRect(
        color = Color(0xFF4E5C72),
        topLeft = Offset(baseX, baseTopY),
        size = Size(baseW, baseH),
        cornerRadius = baseCorner,
        style = Stroke(width = 0.9.dp.toPx() * sc)
    )
    drawLine(
        color = if (activeGlow) AurallisColors.Gold else AurallisColors.GoldDim,
        start = Offset(baseX + 2.dp.toPx() * sc, baseTopY + 2.5.dp.toPx() * sc),
        end = Offset(baseX + baseW - 2.dp.toPx() * sc, baseTopY + 2.5.dp.toPx() * sc),
        strokeWidth = (1.3.dp.toPx() * sc).coerceAtLeast(1f)
    )

    // 3 tube pins at bottom
    val pinCol = if (activeGlow) AurallisColors.GoldDim else Color(0xFF3E485A)
    for (p in -1..1) {
        val px = cx + p * (baseW * 0.25f)
        drawLine(
            color = pinCol,
            start = Offset(px, baseBotY),
            end = Offset(px, pinBotY),
            strokeWidth = (1.5.dp.toPx() * sc).coerceAtLeast(1.1f),
            cap = StrokeCap.Round
        )
    }

    if (showBadge) {
        drawStageBadge("SET", w, pinBotY, h, activeGlow, badgePaint)
    }
}

private fun DrawScope.drawPowerTubeRich(
    w: Float,
    h: Float,
    sc: Float,
    activeGlow: Boolean,
    gFactor: Float,
    showBadge: Boolean,
    badgePaint: Paint
) {
    val cx = w * 0.5f
    val topY = h * 0.06f
    val baseTopY = if (showBadge) h * 0.67f else h * 0.73f
    val baseBotY = if (showBadge) h * 0.79f else h * 0.87f
    val pinBotY = if (showBadge) h * 0.83f else h * 0.94f
    val bulbH = baseTopY - topY
    val halfW = min(w * 0.38f, bulbH * 0.36f)
    val shoulderR = halfW * 0.55f
    val left = cx - halfW
    val right = cx + halfW

    val glassPath = Path().apply {
        arcTo(
            rect = Rect(left, topY, left + shoulderR * 2f, topY + shoulderR * 2f),
            startAngleDegrees = 180f,
            sweepAngleDegrees = 90f,
            forceMoveTo = true
        )
        arcTo(
            rect = Rect(right - shoulderR * 2f, topY, right, topY + shoulderR * 2f),
            startAngleDegrees = 270f,
            sweepAngleDegrees = 90f,
            forceMoveTo = false
        )
        lineTo(right, baseTopY)
        lineTo(left, baseTopY)
        close()
    }

    // Glass body tint (warmer copper-amber when ON)
    drawPath(
        path = glassPath,
        brush = Brush.horizontalGradient(
            colors = listOf(
                if (activeGlow) Color(0xFFF59852).copy(alpha = 0.21f * gFactor + 0.04f) else Color(0xFF7D94BA).copy(alpha = 0.12f),
                Color(0xFF0E121A).copy(alpha = 0.35f)
            ),
            startX = left,
            endX = right
        )
    )

    // Metallic silver getter flash dome clipped at top crown
    clipPath(glassPath) {
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color(0xFFBCCADC).copy(alpha = if (activeGlow) 0.46f else 0.34f),
                    Color(0xFF5A6478).copy(alpha = 0f)
                ),
                startY = topY,
                endY = topY + shoulderR * 1.18f
            ),
            topLeft = Offset(left, topY),
            size = Size(halfW * 2f, shoulderR * 1.18f)
        )
    }

    // Twin heavy-duty ribbed anode boxes
    val plateY = topY + bulbH * 0.25f
    val plateH = bulbH * 0.50f
    val boxW = halfW * 0.62f
    val gap = halfW * 0.16f
    val leftBoxX = cx - gap * 0.5f - boxW
    val rightBoxX = cx + gap * 0.5f

    val plateBrush = Brush.horizontalGradient(
        listOf(Color(0xFF343A48), Color(0xFF12161E)),
        startX = leftBoxX,
        endX = rightBoxX + boxW
    )
    val plateBorderCol = if (activeGlow) Color(0xFFD28A4C).copy(alpha = 0.58f) else Color(0xFF4A586E)
    drawRect(plateBrush, topLeft = Offset(leftBoxX, plateY), size = Size(boxW, plateH))
    drawRect(plateBorderCol, topLeft = Offset(leftBoxX, plateY), size = Size(boxW, plateH), style = Stroke(width = 1.dp.toPx() * sc))
    drawRect(plateBrush, topLeft = Offset(rightBoxX, plateY), size = Size(boxW, plateH))
    drawRect(plateBorderCol, topLeft = Offset(rightBoxX, plateY), size = Size(boxW, plateH), style = Stroke(width = 1.dp.toPx() * sc))

    // Horizontal cooling rib lines
    val ribCol = Color(0xFFA5B4CD).copy(alpha = 0.24f)
    for (r in 1..3) {
        val ry = plateY + plateH * (r / 4f)
        drawLine(ribCol, Offset(leftBoxX + 1.5.dp.toPx() * sc, ry), Offset(leftBoxX + boxW - 1.5.dp.toPx() * sc, ry), 0.85.dp.toPx() * sc)
        drawLine(ribCol, Offset(rightBoxX + 1.5.dp.toPx() * sc, ry), Offset(rightBoxX + boxW - 1.5.dp.toPx() * sc, ry), 0.85.dp.toPx() * sc)
    }

    // Heavy mica top & bottom spacers
    val micaCol = Color(0xFFA5B4CD).copy(alpha = 0.40f)
    val micaW = (1.2.dp.toPx() * sc).coerceAtLeast(1f)
    drawLine(micaCol, Offset(cx - halfW * 0.82f, plateY - 2.2.dp.toPx() * sc), Offset(cx + halfW * 0.82f, plateY - 2.2.dp.toPx() * sc), micaW)
    drawLine(micaCol, Offset(cx - halfW * 0.82f, plateY + plateH + 2.2.dp.toPx() * sc), Offset(cx + halfW * 0.82f, plateY + plateH + 2.2.dp.toPx() * sc), micaW)

    // Dual glowing copper-amber heater columns
    val coreY0 = plateY + plateH * 0.12f
    val coreY1 = plateY + plateH * 0.88f
    val lx = leftBoxX + boxW * 0.5f
    val rx = rightBoxX + boxW * 0.5f
    if (activeGlow) {
        val fgW = (halfW * 0.96f).coerceAtLeast(1f)
        val fgH = (plateH * 0.84f).coerceAtLeast(1f)
        val fgCy = (coreY0 + coreY1) * 0.5f
        scale(scaleX = 1f, scaleY = fgH / fgW, pivot = Offset(cx, fgCy)) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFFFF8630).copy(alpha = (0.84f * gFactor).coerceIn(0f, 1f)),
                        Color(0xFFF5661A).copy(alpha = 0f)
                    ),
                    center = Offset(cx, fgCy),
                    radius = fgW
                ),
                radius = fgW,
                center = Offset(cx, fgCy)
            )
        }
        val glowCol = Color(0xFFFF943E).copy(alpha = (0.60f * gFactor).coerceIn(0f, 1f))
        val coreCol = Color(0xFFFFD690).copy(alpha = (0.96f * gFactor).coerceIn(0f, 1f))
        val glowStroke = (3.2.dp.toPx() * sc).coerceAtLeast(2.2f)
        val coreStroke = (1.4.dp.toPx() * sc).coerceAtLeast(1.0f)
        drawLine(glowCol, Offset(lx, coreY0), Offset(lx, coreY1), glowStroke, cap = StrokeCap.Round)
        drawLine(glowCol, Offset(rx, coreY0), Offset(rx, coreY1), glowStroke, cap = StrokeCap.Round)
        drawLine(coreCol, Offset(lx, coreY0), Offset(lx, coreY1), coreStroke, cap = StrokeCap.Round)
        drawLine(coreCol, Offset(rx, coreY0), Offset(rx, coreY1), coreStroke, cap = StrokeCap.Round)

        val tipR = (2.1.dp.toPx() * sc).coerceAtLeast(1.5f)
        val tipCol = Color(0xFFFFB252).copy(alpha = (0.88f * gFactor).coerceIn(0f, 1f))
        drawOval(tipCol, Offset(lx - tipR, plateY - tipR * 0.8f), Size(tipR * 2f, tipR * 1.6f))
        drawOval(tipCol, Offset(rx - tipR, plateY - tipR * 0.8f), Size(tipR * 2f, tipR * 1.6f))
    } else {
        val coldCol = Color(0xFF62768E).copy(alpha = 0.45f)
        val coldW = (1.1.dp.toPx() * sc).coerceAtLeast(1f)
        drawLine(coldCol, Offset(lx, coreY0), Offset(lx, coreY1), coldW)
        drawLine(coldCol, Offset(rx, coreY0), Offset(rx, coreY1), coldW)
    }

    // Vertical glass specular highlight
    drawLine(
        color = Color(0xFFEBF5FF).copy(alpha = if (activeGlow) 0.42f else 0.28f),
        start = Offset(cx - halfW * 0.78f, topY + shoulderR * 0.9f),
        end = Offset(cx - halfW * 0.78f, baseTopY - bulbH * 0.10f),
        strokeWidth = (1.4.dp.toPx() * sc).coerceAtLeast(1f),
        cap = StrokeCap.Round
    )

    // Outer glass rim
    drawPath(
        path = glassPath,
        color = if (activeGlow) Color(0xFFF0B67E).copy(alpha = 0.72f) else Color(0xFF829CBC).copy(alpha = 0.45f),
        style = Stroke(width = (1.2.dp.toPx() * sc).coerceAtLeast(1f))
    )

    // Wide octal bakelite base collar + double gold trim bands
    val baseW = halfW * 2.12f
    val baseX = cx - baseW * 0.5f
    val baseH = baseBotY - baseTopY
    val baseCorner = CornerRadius(2.5.dp.toPx() * sc, 2.5.dp.toPx() * sc)
    drawRoundRect(
        brush = Brush.horizontalGradient(
            listOf(Color(0xFF2E3442), Color(0xFF10141C)),
            startX = baseX,
            endX = baseX + baseW
        ),
        topLeft = Offset(baseX, baseTopY),
        size = Size(baseW, baseH),
        cornerRadius = baseCorner
    )
    drawRoundRect(
        color = Color(0xFF505C72),
        topLeft = Offset(baseX, baseTopY),
        size = Size(baseW, baseH),
        cornerRadius = baseCorner,
        style = Stroke(width = 0.9.dp.toPx() * sc)
    )
    val goldTrim = if (activeGlow) AurallisColors.Gold else AurallisColors.GoldDim
    val trimW = (1.3.dp.toPx() * sc).coerceAtLeast(1f)
    drawLine(goldTrim, Offset(baseX + 2.dp.toPx() * sc, baseTopY + 2.5.dp.toPx() * sc), Offset(baseX + baseW - 2.dp.toPx() * sc, baseTopY + 2.5.dp.toPx() * sc), trimW)
    drawLine(goldTrim, Offset(baseX + 2.dp.toPx() * sc, baseBotY - 2.5.dp.toPx() * sc), Offset(baseX + baseW - 2.dp.toPx() * sc, baseBotY - 2.5.dp.toPx() * sc), trimW)

    // 5 octal pins
    val pinCol = if (activeGlow) AurallisColors.GoldDim else Color(0xFF3E485A)
    for (p in -2..2) {
        val px = cx + p * (baseW * 0.17f)
        drawLine(pinCol, Offset(px, baseBotY), Offset(px, pinBotY), (1.4.dp.toPx() * sc).coerceAtLeast(1f), cap = StrokeCap.Round)
    }

    if (showBadge) {
        drawStageBadge("POWER", w, pinBotY, h, activeGlow, badgePaint)
    }
}

private fun DrawScope.drawClassASemiconductor(
    w: Float,
    h: Float,
    sc: Float,
    activeGlow: Boolean,
    gFactor: Float,
    showBadge: Boolean,
    badgePaint: Paint
) {
    val cx = w * 0.5f
    val padX = (w * 0.14f).coerceAtLeast(6.dp.toPx() * sc)
    val topY = h * 0.09f
    val botY = if (showBadge) h * 0.81f else h * 0.91f
    val bodyH = botY - topY
    val bodyW = (w - padX * 2f).coerceAtLeast(12f)
    val sinkCorner = CornerRadius(4.5.dp.toPx() * sc, 4.5.dp.toPx() * sc)

    // Machined dark-anodized heatsink chassis block
    drawRoundRect(
        brush = Brush.verticalGradient(
            listOf(Color(0xFF242C3A), Color(0xFF0E121A)),
            startY = topY,
            endY = botY
        ),
        topLeft = Offset(padX, topY),
        size = Size(bodyW, bodyH),
        cornerRadius = sinkCorner
    )
    drawRoundRect(
        color = if (activeGlow) AurallisColors.Gold.copy(alpha = 0.60f) else Color(0xFF404E62),
        topLeft = Offset(padX, topY),
        size = Size(bodyW, bodyH),
        cornerRadius = sinkCorner,
        style = Stroke(width = 1.dp.toPx() * sc)
    )

    // Left & right precision heatsink fins
    val finMargin = 3.2.dp.toPx() * sc
    val finW = (bodyW * 0.16f).coerceAtLeast(2.2.dp.toPx() * sc)
    val finCount = 6
    val finStep = (bodyH - finMargin * 2f) / finCount
    val finFill = Color(0xFF141A24)
    val finHi = if (activeGlow) AurallisColors.Gold.copy(alpha = 0.40f) else Color(0xFF48566C)
    for (i in 0 until finCount) {
        val fy = topY + finMargin + i * finStep + 1.2.dp.toPx() * sc
        val fh = (finStep - 3.0.dp.toPx() * sc).coerceAtLeast(2f)
        val lx = padX + 2.dp.toPx() * sc
        drawRect(finFill, Offset(lx, fy), Size(finW, fh))
        drawLine(finHi, Offset(lx, fy), Offset(lx + finW, fy), 0.9.dp.toPx() * sc)
        val rx = padX + bodyW - 2.dp.toPx() * sc - finW
        drawRect(finFill, Offset(rx, fy), Size(finW, fh))
        drawLine(finHi, Offset(rx, fy), Offset(rx + finW, fy), 0.9.dp.toPx() * sc)
    }

    // Gold discrete PCB bus traces running into the central transistor die
    val dieSize = min(bodyW * 0.56f, bodyH * 0.36f)
    val dieX = cx - dieSize * 0.5f
    val dieY = topY + (bodyH - dieSize) * 0.46f
    val traceCol = if (activeGlow) AurallisColors.GoldBright.copy(alpha = (0.78f * gFactor).coerceIn(0f, 1f)) else Color(0xFF404C5E)
    val traceW = (1.35.dp.toPx() * sc).coerceAtLeast(1f)
    for (leg in -1..1) {
        val lx = cx + leg * (dieSize * 0.28f)
        drawLine(traceCol, Offset(lx, topY + 3.dp.toPx() * sc), Offset(lx, dieY), traceW, cap = StrokeCap.Round)
        drawLine(traceCol, Offset(lx, dieY + dieSize), Offset(lx, botY - 3.dp.toPx() * sc), traceW, cap = StrokeCap.Round)
    }

    // Warm champagne-gold Class-A idle-bias halo
    val hCy = dieY + dieSize * 0.5f
    if (activeGlow) {
        val rHalo = (dieSize * 1.18f).coerceAtLeast(4f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color(0xFFF5C86E).copy(alpha = (0.64f * gFactor).coerceIn(0f, 1f)),
                    Color(0xFFDCA548).copy(alpha = 0f)
                ),
                center = Offset(cx, hCy),
                radius = rHalo
            ),
            radius = rHalo,
            center = Offset(cx, hCy)
        )
    }

    // Central discrete Class-A transistor package
    val dieCorner = CornerRadius(3.5.dp.toPx() * sc, 3.5.dp.toPx() * sc)
    drawRoundRect(
        brush = Brush.linearGradient(
            colors = listOf(
                if (activeGlow) Color(0xFF38342E) else Color(0xFF1E2531),
                Color(0xFF0E121A)
            ),
            start = Offset(dieX, dieY),
            end = Offset(dieX + dieSize, dieY + dieSize)
        ),
        topLeft = Offset(dieX, dieY),
        size = Size(dieSize, dieSize),
        cornerRadius = dieCorner
    )
    drawRoundRect(
        color = if (activeGlow) AurallisColors.GoldBright else Color(0xFF5C6C84),
        topLeft = Offset(dieX, dieY),
        size = Size(dieSize, dieSize),
        cornerRadius = dieCorner,
        style = Stroke(width = (1.3.dp.toPx() * sc).coerceAtLeast(1f))
    )

    // Glowing micro-bias LED jewel inside transistor cap
    val jewelR = (dieSize * 0.16f).coerceAtLeast(2.4.dp.toPx() * sc)
    if (activeGlow) {
        drawCircle(
            color = Color(0xFFFFCE70).copy(alpha = (0.48f * gFactor).coerceIn(0f, 1f)),
            radius = jewelR * 2.0f,
            center = Offset(cx, hCy)
        )
        drawCircle(
            color = Color(0xFFFFF0C0),
            radius = jewelR,
            center = Offset(cx, hCy)
        )
    } else {
        drawCircle(
            color = Color(0xFF3A4658),
            radius = jewelR,
            center = Offset(cx, hCy)
        )
    }

    if (showBadge) {
        drawStageBadge("CLASS A", w, botY, h, activeGlow, badgePaint)
    }
}

private fun DrawScope.drawStageBadge(
    text: String,
    w: Float,
    topY: Float,
    h: Float,
    activeGlow: Boolean,
    paint: Paint
) {
    val availH = (h - topY - 2.dp.toPx()).coerceAtLeast(10f)
    paint.textSize = (8.5.sp.toPx()).coerceAtMost(availH * 0.72f)
    paint.color = (if (activeGlow) AurallisColors.GoldBright else AurallisColors.TextMuted).toArgb()
    val baseline = topY + availH * 0.5f - (paint.descent() + paint.ascent()) * 0.5f
    drawIntoCanvas { canvas ->
        canvas.nativeCanvas.drawText(text, w * 0.5f, baseline, paint)
    }
}
