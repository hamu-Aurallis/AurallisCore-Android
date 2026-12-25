package com.aurallis.core

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.pow

@Composable
internal fun PeqButton(
    label: String,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    subtle: Boolean = false,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(7.dp)
    val bg = when {
        highlighted -> AurallisColors.GoldDarkBg
        subtle -> AurallisColors.BgChassis.copy(alpha = 0.45f)
        else -> AurallisColors.BgControl
    }
    val borderColor = when {
        highlighted -> AurallisColors.Gold
        subtle -> AurallisColors.BorderSubtle.copy(alpha = 0.72f)
        else -> AurallisColors.BorderControl
    }
    val textColor = when {
        highlighted -> AurallisColors.GoldBright
        subtle -> AurallisColors.TextSecondary.copy(alpha = 0.74f)
        else -> AurallisColors.TextPrimary
    }
    Box(
        modifier = modifier
            .clip(shape)
            .background(bg)
            .border(if (subtle) 0.75.dp else 1.dp, borderColor, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = if (subtle) 8.dp else 10.dp, vertical = if (subtle) 4.dp else 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            fontSize = if (subtle) 11.sp else 12.sp,
            fontWeight = if (subtle) FontWeight.Normal else FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = textColor
        )
    }
}

@Composable
internal fun PeqPresetControls(pre: PreDspSettings, onUpdate: (PreDspSettings) -> Unit) {
    val context = LocalContext.current
    val store = remember(context) {
        PeqPresetStore(context.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE))
    }
    var slots by remember(store) { mutableStateOf(store.load()) }
    var showQuickEq by rememberSaveable { mutableStateOf(false) }
    var showPresets by rememberSaveable { mutableStateOf(false) }
    val current = PeqCurve(pre.peqPreampDb, pre.bands)
    val count = slots.count { it != null }
    val activeQuick = remember(pre.peqEnabled, current) {
        if (pre.peqEnabled) quickPresets.firstOrNull { it.curve == current } else null
    }

    // Row 1: Master PEQ toggle + Flat (dB only) + Full Reset (Hz/Q/Type/dB)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Switch(checked = pre.peqEnabled, onCheckedChange = { onUpdate(pre.copy(peqEnabled = it)) })
        Spacer(Modifier.width(6.dp))
        Text(
            if (pre.peqEnabled) "ACTIVE" else "BYPASS",
            color = if (pre.peqEnabled) AurallisColors.GoldBright else AurallisColors.TextMuted,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp
        )
        Spacer(Modifier.weight(1f))
        PeqButton(
            label = tr("フラット", "Flat"),
            subtle = true,
            modifier = Modifier.heightIn(min = 30.dp)
        ) {
            onUpdate(
                pre.copy(
                    peqPreampDb = 0.0,
                    bands = pre.bands.map { it.copy(gainDb = 0.0) }
                )
            )
        }
        Spacer(Modifier.width(5.dp))
        PeqButton(
            label = tr("値をリセット", "Reset All"),
            subtle = true,
            modifier = Modifier.heightIn(min = 30.dp)
        ) {
            onUpdate(pre.copy(peqPreampDb = 0.0, bands = PreDspSettings.defaultPeqBands()))
        }
    }

    Spacer(Modifier.height(8.dp))

    // Row 2: Single consolidated Quick EQ button + My Presets button
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val quickLabel = if (activeQuick != null) {
            tr("かんたんEQ・${activeQuick.name} ▾", "Quick EQ • ${activeQuick.name} ▾")
        } else {
            tr("かんたんEQ (${quickPresets.size}種) ▾", "Quick EQ (${quickPresets.size}) ▾")
        }
        PeqButton(
            label = quickLabel,
            modifier = Modifier.weight(1.25f).heightIn(min = 38.dp),
            highlighted = activeQuick != null
        ) {
            showQuickEq = true
        }
        PeqButton(
            label = tr("マイプリセット $count/${slots.size}", "My Presets $count/${slots.size}"),
            modifier = Modifier.weight(1f).heightIn(min = 38.dp),
            highlighted = pre.peqEnabled && slots.any { it?.curve == current }
        ) {
            showPresets = true
        }
    }

    if (showQuickEq) {
        QuickEqDialog(
            peqEnabled = pre.peqEnabled,
            activePreset = activeQuick,
            onDismiss = { showQuickEq = false },
            onSelect = { preset ->
                onUpdate(preset.curve.applyTo(pre))
                showQuickEq = false
            },
            onFlatOff = {
                onUpdate(pre.copy(peqEnabled = false, peqPreampDb = 0.0, bands = PreDspSettings.defaultPeqBands()))
                showQuickEq = false
            }
        )
    }

    if (showPresets) {
        PresetDialog(
            slots = slots,
            current = current,
            onDismiss = { showPresets = false },
            onRecall = {
                onUpdate(it.applyTo(pre))
                showPresets = false
            },
            onChange = { index, preset ->
                store.save(index, preset)
                slots = slots.toMutableList().also { it[index] = preset }
            }
        )
    }
}

@Composable
private fun MiniEqCurvePreview(
    bands: List<PeqBandState>,
    highlighted: Boolean,
    dimmed: Boolean = false,
    modifier: Modifier = Modifier
) {
    val samples = 48
    val freqs = remember {
        DoubleArray(samples) { i ->
            val t = i.toDouble() / (samples - 1)
            PeqMath.MIN_FREQ * (PeqMath.MAX_FREQ / PeqMath.MIN_FREQ).pow(t)
        }
    }
    val response = remember(bands, dimmed) {
        DoubleArray(samples).also { out ->
            if (!dimmed) PeqMath.evaluateResponseDb(bands, freqs, out, null, -1)
        }
    }

    Canvas(
        modifier = modifier
            .size(width = 62.dp, height = 30.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(AurallisColors.BgOled)
            .border(
                0.75.dp,
                if (highlighted) AurallisColors.Gold else AurallisColors.BorderOled,
                RoundedCornerShape(6.dp)
            )
    ) {
        val padX = 4.dp.toPx()
        val padY = 4.dp.toPx()
        val plotW = (size.width - padX * 2f).coerceAtLeast(8f)
        val plotH = (size.height - padY * 2f).coerceAtLeast(8f)
        val zeroY = padY + plotH * 0.5f

        val zeroCol = if (AurallisColors.isLightMode) Color(0xFFC5D5EA) else Color(0xFF283448)
        drawLine(
            color = zeroCol,
            start = Offset(padX, zeroY),
            end = Offset(padX + plotW, zeroY),
            strokeWidth = 1f
        )

        if (dimmed) {
            drawLine(
                color = AurallisColors.TextMuted.copy(alpha = 0.55f),
                start = Offset(padX, zeroY),
                end = Offset(padX + plotW, zeroY),
                strokeWidth = 1.6.dp.toPx(),
                cap = StrokeCap.Round
            )
            return@Canvas
        }

        val maxScaleDb = 5.0
        val path = Path()
        val fill = Path()
        for (i in response.indices) {
            val x = padX + (i.toFloat() / (samples - 1)) * plotW
            val clamped = response[i].coerceIn(-maxScaleDb, maxScaleDb)
            val y = padY + ((maxScaleDb - clamped) / (2.0 * maxScaleDb)).toFloat() * plotH
            if (i == 0) {
                path.moveTo(x, y)
                fill.moveTo(x, zeroY)
                fill.lineTo(x, y)
            } else {
                path.lineTo(x, y)
                fill.lineTo(x, y)
            }
        }
        fill.lineTo(padX + plotW, zeroY)
        fill.close()

        val col = if (highlighted) AurallisColors.GoldBright else AurallisColors.Gold
        drawPath(fill, color = col.copy(alpha = 0.20f))
        drawPath(
            path,
            color = col,
            style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

@Composable
internal fun QuickEqDialog(
    peqEnabled: Boolean,
    activePreset: QuickEqPreset?,
    onDismiss: () -> Unit,
    onSelect: (QuickEqPreset) -> Unit,
    onFlatOff: () -> Unit
) {
    val scroll = rememberScrollState()
    val flatBands = remember { PreDspSettings.defaultPeqBands() }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AurallisColors.BgDialog,
        titleContentColor = AurallisColors.GoldBright,
        textContentColor = AurallisColors.TextSecondary,
        title = {
            Column {
                Text(tr("かんたんEQ", "Quick EQ"), fontSize = 17.sp, fontWeight = FontWeight.Bold, color = AurallisColors.GoldBright)
                Text(
                    tr("Aurallis Core チューニング済み（自動プリアンプ保護）", "Aurallis Core tuned (auto preamp protection)"),
                    fontSize = 11.sp,
                    color = AurallisColors.TextMuted
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // Flat (OFF) entry at the top of Quick EQ
                val offSelected = !peqEnabled
                val offShape = RoundedCornerShape(9.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(offShape)
                        .background(if (offSelected) AurallisColors.BgOled else AurallisColors.BgControl)
                        .border(
                            1.dp,
                            if (offSelected) AurallisColors.TextMuted else AurallisColors.BorderSubtle,
                            offShape
                        )
                        .clickable(role = Role.Button) { onFlatOff() }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = tr("フラット (OFF)", "Flat (OFF)"),
                            color = if (offSelected) AurallisColors.TextPrimary else AurallisColors.TextSecondary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = tr("EQ をオフにして全バンドをフラット（0 dB）に戻します", "Turns EQ off and resets all bands to flat (0 dB)"),
                            color = AurallisColors.TextMuted,
                            fontSize = 10.5.sp,
                            lineHeight = 14.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    MiniEqCurvePreview(bands = flatBands, highlighted = false, dimmed = true)
                }

                quickPresets.forEach { preset ->
                    val selected = peqEnabled && activePreset?.nameJa == preset.nameJa
                    val shape = RoundedCornerShape(9.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(if (selected) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
                            .border(
                                1.dp,
                                if (selected) AurallisColors.Gold else AurallisColors.BorderSubtle,
                                shape
                            )
                            .clickable(role = Role.Button) { onSelect(preset) }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = preset.name,
                                color = if (selected) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = preset.description,
                                color = if (selected) AurallisColors.Gold.copy(alpha = 0.9f) else AurallisColors.TextSecondary,
                                fontSize = 10.5.sp,
                                lineHeight = 14.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        MiniEqCurvePreview(bands = preset.curve.bands, highlighted = selected)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(tr("閉じる", "Close"), color = AurallisColors.GoldBright)
            }
        }
    )
}

private enum class PresetAction { Save, Rename, Overwrite, Delete }

@Composable
internal fun PresetDialog(
    slots: List<PeqPreset?>,
    current: PeqCurve,
    onDismiss: () -> Unit,
    onRecall: (PeqCurve) -> Unit,
    onChange: (Int, PeqPreset?) -> Unit
) {
    var index by rememberSaveable { mutableIntStateOf(0) }
    var action by rememberSaveable { mutableStateOf<PresetAction?>(null) }
    val scroll = rememberScrollState()
    val edit = action
    if (edit == null) {
        AlertDialog(
            onDismissRequest = onDismiss,
            containerColor = AurallisColors.BgDialog,
            titleContentColor = AurallisColors.GoldBright,
            textContentColor = AurallisColors.TextSecondary,
            title = { Text(tr("マイプリセット", "My Presets"), fontSize = 17.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(scroll)
                ) {
                    Text(
                        tr("名前をタップすると、保存した12バンドとプリアンプを呼び出してEQをオンにします。", "Tap a preset name to recall its saved 12 bands and preamp and enable EQ."),
                        fontSize = 11.5.sp,
                        color = AurallisColors.TextSecondary
                    )
                    Spacer(Modifier.height(10.dp))
                    slots.forEachIndexed { i, preset ->
                        HorizontalDivider(color = AurallisColors.BorderSubtle)
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 50.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                (i + 1).toString().padStart(2, '0'),
                                color = AurallisColors.Gold,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace
                            )
                            if (preset == null) {
                                Text(
                                    tr("未保存", "Empty"),
                                    Modifier.weight(1f).padding(start = 10.dp),
                                    fontSize = 13.sp,
                                    color = AurallisColors.TextMuted
                                )
                                TextButton(onClick = {
                                    index = i
                                    action = PresetAction.Save
                                }) { Text(tr("保存", "Save"), color = AurallisColors.GoldBright) }
                            } else {
                                Text(
                                    preset.name,
                                    Modifier.weight(1f)
                                        .clickable(role = Role.Button, onClickLabel = tr("呼び出す", "Recall")) { onRecall(preset.curve) }
                                        .padding(horizontal = 10.dp, vertical = 14.dp),
                                    color = if (preset.curve == current) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    fontSize = 13.5.sp,
                                    fontWeight = if (preset.curve == current) FontWeight.Bold else FontWeight.Normal
                                )
                                TextButton(onClick = {
                                    index = i
                                    action = PresetAction.Rename
                                }) { Text(tr("編集", "Edit"), fontSize = 12.sp, color = AurallisColors.TextSecondary) }
                                TextButton(onClick = {
                                    index = i
                                    action = PresetAction.Overwrite
                                }) { Text(tr("上書き", "Overwrite"), fontSize = 12.sp, color = AurallisColors.Gold) }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text(tr("閉じる", "Close"), color = AurallisColors.GoldBright) } }
        )
        return
    }

    val saved = slots[index]
    var name by rememberSaveable(index) { mutableStateOf(saved?.name ?: "") }
    val naming = edit == PresetAction.Save || edit == PresetAction.Rename
    val verb = when (edit) {
        PresetAction.Save -> tr("保存", "Save")
        PresetAction.Rename -> tr("名前を変更", "Rename")
        PresetAction.Overwrite -> tr("上書き", "Overwrite")
        PresetAction.Delete -> tr("削除", "Delete")
    }
    AlertDialog(
        onDismissRequest = { action = null },
        containerColor = AurallisColors.BgDialog,
        titleContentColor = AurallisColors.GoldBright,
        textContentColor = AurallisColors.TextSecondary,
        title = { Text(tr("プリセット ${index + 1}  •  $verb", "Preset ${index + 1}  •  $verb"), fontSize = 17.sp, fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (naming) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { if (it.length <= 32) name = it },
                        singleLine = true,
                        label = { Text(tr("プリセット名", "Preset name")) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (edit == PresetAction.Rename) {
                        TextButton(onClick = { action = PresetAction.Delete }) {
                            Text(tr("このプリセットを削除", "Delete this preset"), color = AurallisColors.DangerRed)
                        }
                    }
                } else {
                    Text(
                        if (edit == PresetAction.Delete) tr("「${saved?.name}」を削除しますか？", "Delete \"${saved?.name}\"?")
                        else tr("「${saved?.name}」を現在のEQ設定で上書きしますか？", "Overwrite \"${saved?.name}\" with the current EQ settings?")
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !naming || name.isNotBlank(),
                onClick = {
                    val updated = when (edit) {
                        PresetAction.Save -> PeqPreset(name.trim(), current)
                        PresetAction.Rename -> requireNotNull(saved).copy(name = name.trim())
                        PresetAction.Overwrite -> requireNotNull(saved).copy(curve = current)
                        PresetAction.Delete -> null
                    }
                    onChange(index, updated)
                    action = null
                }
            ) { Text(verb, color = AurallisColors.GoldBright) }
        },
        dismissButton = { TextButton(onClick = { action = null }) { Text(tr("キャンセル", "Cancel"), color = AurallisColors.TextSecondary) } }
    )
}
