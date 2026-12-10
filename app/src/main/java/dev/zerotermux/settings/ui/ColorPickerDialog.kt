package dev.zerotermux.settings.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.stringResource
import dev.zerotermux.terminal.terminalColor
import android.graphics.Color as AndroidColor

private val HEX = Regex("#?[0-9A-Fa-f]{6}")

/**
 * Picks one color: a saturation and brightness square over a hue bar, and a hex field for an
 * exact value. Dragging updates the field and typing a full code moves the marks, so either way
 * shows the result in the swatch beside the old color before it is used.
 */
@Composable
internal fun ColorPickerDialog(title: String, initial: Int, onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    val start = FloatArray(3).also { AndroidColor.colorToHSV(initial, it) }
    var hue by rememberSaveable { mutableFloatStateOf(start[0]) }
    var saturation by rememberSaveable { mutableFloatStateOf(start[1]) }
    var value by rememberSaveable { mutableFloatStateOf(start[2]) }
    val picked = AndroidColor.HSVToColor(floatArrayOf(hue, saturation, value))
    var hex by rememberSaveable { mutableStateOf(hexOf(initial)) }
    fun fromMarks() { hex = hexOf(AndroidColor.HSVToColor(floatArrayOf(hue, saturation, value))) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                SaturationValueSquare(
                    hue, saturation, value,
                    label = stringResource(R.string.color_saturation_value),
                ) { s, v ->
                    saturation = s
                    value = v
                    fromMarks()
                }
                HueBar(hue, label = stringResource(R.string.color_hue)) {
                    hue = it
                    fromMarks()
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = hex,
                        onValueChange = { typed ->
                            hex = typed.take(7)
                            if (HEX.matches(typed)) {
                                val argb = (0xFF000000 or typed.removePrefix("#").toLong(16)).toInt()
                                val hsv = FloatArray(3).also { AndroidColor.colorToHSV(argb, it) }
                                hue = hsv[0]
                                saturation = hsv[1]
                                value = hsv[2]
                            }
                        },
                        label = { Text(stringResource(R.string.color_hex)) },
                        singleLine = true,
                        isError = !HEX.matches(hex),
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                        modifier = Modifier.weight(1f),
                    )
                    // The old color beside the new one, so the change is seen before it is used.
                    Column(Modifier.size(width = 56.dp, height = 56.dp).clip(RoundedCornerShape(12.dp))
                        .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))) {
                        Box(Modifier.fillMaxWidth().weight(1f).background(terminalColor(initial)))
                        Box(Modifier.fillMaxWidth().weight(1f).background(terminalColor(picked)))
                    }
                }
            }
        },
        dismissButton = { ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            ActionTextButton(onClick = { onPick(picked) }, enabled = HEX.matches(hex)) {
                Text(stringResource(R.string.use_color))
            }
        },
    )
}

/** Saturation grows to the right and brightness upward, over the current hue. */
@Composable
private fun SaturationValueSquare(
    hue: Float,
    saturation: Float,
    value: Float,
    label: String,
    onChange: (Float, Float) -> Unit,
) {
    val pure = terminalColor(AndroidColor.HSVToColor(floatArrayOf(hue, 1f, 1f)))
    val mark = if (value > 0.5f && saturation < 0.5f) Color.Black else Color.White
    val screenHeight = LocalConfiguration.current.screenHeightDp
    val report by rememberUpdatedState { at: Offset, width: Float, height: Float ->
        onChange((at.x / width).coerceIn(0f, 1f), 1f - (at.y / height).coerceIn(0f, 1f))
    }
    Canvas(
        // As wide as the dialog; on a short screen (landscape, large text) it gets flatter instead
        // of narrower, so the hue bar and the hex field below stay in view.
        Modifier.fillMaxWidth().layout { measurable, constraints ->
            val cap = (screenHeight * 0.15f).dp.roundToPx()
            val height = minOf((constraints.maxWidth / 1.6f).toInt(), cap)
            val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth, height))
            layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        }.clip(RoundedCornerShape(12.dp))
            .semantics {
                contentDescription = label
                stateDescription = "${Math.round(saturation * 100)}%, ${Math.round(value * 100)}%"
            }
            .pointerInput(Unit) {
                detectTapGestures { report(it, size.width.toFloat(), size.height.toFloat()) }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ -> report(change.position, size.width.toFloat(), size.height.toFloat()) }
            },
    ) {
        drawRect(Brush.horizontalGradient(listOf(Color.White, pure)))
        drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
        val at = Offset(saturation * size.width, (1f - value) * size.height)
        drawCircle(mark, radius = 10.dp.toPx(), center = at, style = Stroke(2.dp.toPx()))
    }
}

/** The hue circle laid out left to right. */
@Composable
private fun HueBar(hue: Float, label: String, onChange: (Float) -> Unit) {
    val hues = remember { (0..6).map { terminalColor(AndroidColor.HSVToColor(floatArrayOf(it * 60f, 1f, 1f))) } }
    val report by rememberUpdatedState { at: Offset, width: Float -> onChange((at.x / width).coerceIn(0f, 1f) * 360f) }
    Canvas(
        Modifier.fillMaxWidth().height(28.dp).clip(CircleShape)
            .semantics {
                contentDescription = label
                stateDescription = "${Math.round(hue)}°"
            }
            .pointerInput(Unit) { detectTapGestures { report(it, size.width.toFloat()) } }
            .pointerInput(Unit) { detectDragGestures { change, _ -> report(change.position, size.width.toFloat()) } },
    ) {
        drawRect(Brush.horizontalGradient(hues))
        val x = (hue / 360f) * size.width
        val center = Offset(x.coerceIn(size.height / 2, size.width - size.height / 2), size.height / 2)
        drawCircle(Color.White, radius = size.height / 2 - 2.dp.toPx(), center = center, style = Stroke(3.dp.toPx()))
    }
}
