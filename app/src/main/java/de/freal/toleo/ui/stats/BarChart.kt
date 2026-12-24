package de.freal.toleo.ui.stats

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp

/** A bar: [value] null means there is no measurement, as opposed to zero. */
data class Bar(val label: String, val name: String, val value: Long?)

/**
 * One series of bars from a shared baseline. The line beside the title reads out the bar that is touched,
 * or the highest one; the axis labels are thinned out to what fits.
 */
@Composable
fun BarChart(title: String, bars: List<Bar>, format: (Long) -> String, modifier: Modifier = Modifier) {
    var touched by remember(bars) { mutableStateOf<Int?>(null) }
    val highest = bars.indices.filter { (bars[it].value ?: 0) > 0 }.maxByOrNull { bars[it].value ?: 0 }
    val max = highest?.let { bars[it].value } ?: 0
    val readout = (touched ?: highest)?.let { i -> bars[i].name + ": " + (bars[i].value?.let(format) ?: "not measured") }.orEmpty()

    val barColor = MaterialTheme.colorScheme.primary
    val restColor = barColor.copy(alpha = 0.4f)
    val lineColor = MaterialTheme.colorScheme.outlineVariant
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
    val measurer = rememberTextMeasurer()
    val description = title + ". " + bars.filter { (it.value ?: 0) > 0 }.joinToString { "${it.name} ${format(it.value ?: 0)}" }

    Column(modifier) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text((if (touched == null && highest != null) "Highest: " else "") + readout, style = labelStyle)
        }
        Canvas(
            Modifier.fillMaxWidth().height(140.dp)
                .semantics { contentDescription = description }
                .pointerInput(bars) {
                    // The whole column is the target, not just the bar, which may be tiny.
                    detectTapGestures { p -> touched = barAt(p.x, size.width, bars.size).takeIf { it != touched } }
                }
                .pointerInput(bars) {
                    detectHorizontalDragGestures { change, _ -> touched = barAt(change.position.x, size.width, bars.size) }
                },
        ) {
            val labels = bars.map { measurer.measure(it.label, labelStyle, maxLines = 1) }
            val base = size.height - (labels.maxOfOrNull { it.size.height } ?: 0) - 4.dp.toPx()
            val top = 8.dp.toPx()
            val slot = size.width / bars.size
            val width = (slot - 2.dp.toPx()).coerceIn(1f, 24.dp.toPx())
            val radius = CornerRadius(minOf(4.dp.toPx(), width / 2))

            drawLine(lineColor, Offset(0f, base), Offset(size.width, base), 1.dp.toPx())
            bars.forEachIndexed { i, bar ->
                val value = bar.value ?: 0
                if (value <= 0 || max <= 0) return@forEachIndexed
                val height = ((base - top) * value / max).coerceAtLeast(2.dp.toPx())
                val left = slot * i + (slot - width) / 2
                val path = Path().apply {
                    addRoundRect(RoundRect(Rect(Offset(left, base - height), Size(width, height)), topLeft = radius, topRight = radius))
                }
                drawPath(path, if (touched == null || touched == i) barColor else restColor)
            }

            val widest = (labels.maxOfOrNull { it.size.width } ?: 0) + 8.dp.toPx()
            val step = kotlin.math.ceil(widest / slot).toInt().coerceAtLeast(1)
            var free = 0f
            for (i in bars.indices step step) {
                val x = (slot * i + (slot - labels[i].size.width) / 2).coerceIn(0f, (size.width - labels[i].size.width).coerceAtLeast(0f))
                // Labels at the edges are moved inwards and may then run into their neighbour.
                if (x < free) continue
                free = x + labels[i].size.width + 4.dp.toPx()
                drawText(labels[i], topLeft = Offset(x, base + 4.dp.toPx()))
            }
        }
    }
}

private fun barAt(x: Float, width: Int, count: Int): Int = (x / width * count).toInt().coerceIn(0, count - 1)
