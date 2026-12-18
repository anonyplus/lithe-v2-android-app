package com.homeinfra.airplay2caster.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt

@Composable
internal fun ToneEditor(
    values: List<Int?>,
    enabled: Boolean,
    commit: (String, Int) -> Unit
) {
    val bands = listOf("bass", "mid", "treble")
    var drag by remember(values, enabled) { mutableStateOf<Pair<Int, Int>?>(null) }
    val levels = values.mapIndexed { i, value -> drag?.takeIf { it.first == i }?.second ?: value }
    val colors = MaterialTheme.colorScheme
    if (levels.all { it != null }) {
        Canvas(Modifier.fillMaxWidth().height(80.dp)) {
            val mid = size.height / 2f
            val points = levels.mapIndexed { i, value ->
                Offset(size.width * (0.08f + i * 0.42f), mid - mid * checkNotNull(value) / 8f)
            }
            val curve = Path().apply {
                moveTo(0f, points.first().y)
                lineTo(points.first().x, points.first().y)
                points.zipWithNext { a, b ->
                    val x = (a.x + b.x) / 2
                    cubicTo(x, a.y, x, b.y, b.x, b.y)
                }
                lineTo(size.width, points.last().y)
            }
            drawLine(colors.outlineVariant, Offset(0f, mid), Offset(size.width, mid), 1.dp.toPx())
            drawPath(curve, colors.primary, style = Stroke(2.dp.toPx()))
            curve.lineTo(size.width, size.height)
            curve.lineTo(0f, size.height)
            curve.close()
            drawPath(curve, Brush.verticalGradient(listOf(colors.primary.copy(alpha = .30f), colors.primary.copy(alpha = 0f))))
            points.forEach {
                drawCircle(colors.primary, 5.dp.toPx(), it)
                drawCircle(colors.surface, 2.dp.toPx(), it)
            }
        }
    }
    bands.forEachIndexed { i, field ->
        val name = field.replaceFirstChar { it.uppercase() }
        val value = levels[i]
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(name)
            Text(if (value == null) "Awaiting speaker" else "%+d dB".format(value), color = colors.primary)
        }
        if (value != null) {
            Slider(
                value = value.toFloat(), valueRange = -6f..6f, steps = 11, enabled = enabled,
                modifier = Modifier.semantics { contentDescription = name },
                onValueChange = { drag = i to it.roundToInt() },
                onValueChangeFinished = {
                    val change = drag
                    drag = null
                    if (change != null && change.first == i && change.second != values[i]) commit(field, change.second)
                }
            )
        }
    }
}

@Composable
internal fun MicrophoneControls(model: ManagedSpeakerViewModel) {
    val sensitivity by model.micSensitivity.collectAsStateWithLifecycle(50)
    val damping by model.micDamping.collectAsStateWithLifecycle(95)
    val level by model.micLevel.collectAsStateWithLifecycle(100)
    Text("Phone microphone", style = MaterialTheme.typography.titleSmall)
    MicSlider("Sensitivity", sensitivity, 100, model::setMicSensitivity)
    Text("Raise to pick up softer words. Lower to reject room noise.", style = MaterialTheme.typography.bodySmall)
    MicSlider("Noise damping", damping, 100, model::setMicDamping)
    Text("Reduces sound between words. Set to 0% to leave the gate open.", style = MaterialTheme.typography.bodySmall)
    MicSlider("Voice level", level, 200, model::setMicLevel)
    Text("100% keeps normal mic gain. This applies to all selected rooms. Each room has a separate announcement volume.",
        style = MaterialTheme.typography.bodySmall)
    Text("The phone sends mono speech to both channels over RTP. The AES67 input temporarily takes over from music. Rooms buffer audio independently, so starts can differ. AirPlay timing adjustments only affect music.",
        style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun MicSlider(name: String, current: Int, max: Int, save: (Int) -> Unit) {
    var pos by remember(current) { mutableFloatStateOf(current.toFloat()) }
    Text("$name · ${pos.roundToInt()}%")
    Slider(value = pos, onValueChange = { pos = it }, valueRange = 0f..max.toFloat(),
        modifier = Modifier.semantics { contentDescription = name },
        onValueChangeFinished = { save(pos.roundToInt()) })
}
