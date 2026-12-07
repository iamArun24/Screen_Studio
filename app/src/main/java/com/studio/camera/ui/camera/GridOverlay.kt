package com.studio.camera.ui.camera

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.studio.camera.camera.GridMode

@Composable
fun GridOverlay(
    gridMode: GridMode,
    modifier: Modifier = Modifier
) {
    if (gridMode == GridMode.OFF) return

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val lineColor = Color.White.copy(alpha = 0.35f)
        val stroke = 1.dp.toPx()

        when (gridMode) {
            GridMode.THIRDS -> {
                for (i in 1..2) {
                    val x = w * (i / 3f)
                    val y = h * (i / 3f)
                    drawLine(lineColor, Offset(x, 0f), Offset(x, h), stroke)
                    drawLine(lineColor, Offset(0f, y), Offset(w, y), stroke)
                }
            }

            GridMode.GOLDEN -> {
                val r1 = 0.382f
                val r2 = 0.618f
                listOf(r1, r2).forEach { f ->
                    drawLine(lineColor, Offset(w * f, 0f), Offset(w * f, h), stroke)
                    drawLine(lineColor, Offset(0f, h * f), Offset(w, h * f), stroke)
                }
            }

            GridMode.CROSSHAIR -> {
                val cx = w / 2f
                val cy = h / 2f
                val arm = 24.dp.toPx()
                drawLine(lineColor, Offset(cx - arm, cy), Offset(cx + arm, cy), stroke * 1.5f)
                drawLine(lineColor, Offset(cx, cy - arm), Offset(cx, cy + arm), stroke * 1.5f)
            }

            GridMode.OFF -> Unit
        }
    }
}
