package com.resomi.chareditor.ui.panels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/**
 * Exact numeric transform dialog for selected stroke(s): integer translation (px),
 * X/Y percentage scaling, and clockwise rotation (degrees) applied as one Undo step.
 */
@Composable
fun NumericTransformDialog(
    selectedCount: Int,
    onApply: (dx: Int, dy: Int, scaleXPercent: Double, scaleYPercent: Double, rotateDegrees: Double) -> Unit,
    onDismiss: () -> Unit,
    hasHiddenStrokes: Boolean = false,
) {
    var dxText by rememberSaveable { mutableStateOf("0") }
    var dyText by rememberSaveable { mutableStateOf("0") }
    var scaleXText by rememberSaveable { mutableStateOf("100") }
    var scaleYText by rememberSaveable { mutableStateOf("100") }
    var rotateText by rememberSaveable { mutableStateOf("0") }
    var errorMessage by rememberSaveable { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text =
                    when (selectedCount) {
                        0 -> if (hasHiddenStrokes) "Transform Visible Strokes" else "Transform Whole Glyph"
                        1 -> "Numeric Transform (1 stroke)"
                        else -> "Numeric Transform ($selectedCount strokes)"
                    },
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = dxText,
                        onValueChange = {
                            dxText = it
                            errorMessage = null
                        },
                        label = { Text("Move X (px)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = dyText,
                        onValueChange = {
                            dyText = it
                            errorMessage = null
                        },
                        label = { Text("Move Y (px)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                        modifier = Modifier.weight(1f),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = scaleXText,
                        onValueChange = {
                            scaleXText = it
                            errorMessage = null
                        },
                        label = { Text("Scale X (%)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = scaleYText,
                        onValueChange = {
                            scaleYText = it
                            errorMessage = null
                        },
                        label = { Text("Scale Y (%)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                }

                OutlinedTextField(
                    value = rotateText,
                    onValueChange = {
                        rotateText = it
                        errorMessage = null
                    },
                    label = { Text("Rotate (° clockwise)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )

                val err = errorMessage
                if (err != null) {
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val dx = dxText.trim().toIntOrNull()
                    val dy = dyText.trim().toIntOrNull()
                    val sx = scaleXText.trim().toDoubleOrNull()
                    val sy = scaleYText.trim().toDoubleOrNull()
                    val rot = rotateText.trim().toDoubleOrNull()
                    when {
                        dx == null || dy == null ->
                            errorMessage = "Move X/Y must be whole numbers (-511..511)"
                        dx !in -511..511 || dy !in -511..511 ->
                            errorMessage = "Move X/Y must be between -511 and 511"
                        sx == null || sy == null || !sx.isFinite() || !sy.isFinite() ->
                            errorMessage = "Scale X/Y must be valid percentages"
                        sx !in 5.0..1600.0 || sy !in 5.0..1600.0 ->
                            errorMessage = "Scale X/Y must be between 5% and 1600%"
                        rot == null || !rot.isFinite() || rot !in -360.0..360.0 ->
                            errorMessage = "Rotation must be between -360° and 360°"
                        else -> {
                            onApply(dx, dy, sx, sy, rot)
                            onDismiss()
                        }
                    }
                },
            ) {
                Text("Apply")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
