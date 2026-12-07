package com.studio.camera.ui.camera

import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.camera.core.MeteringPointFactory
import androidx.camera.core.Preview
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@Composable
fun CameraPreviewSurface(
    modifier: Modifier = Modifier,
    currentZoomRatio: Float,
    minZoomRatio: Float,
    maxZoomRatio: Float,
    onSurfaceProviderReady: (Preview.SurfaceProvider?) -> Unit,
    onTapToFocus: (MeteringPointFactory, Float, Float) -> Unit,
    onPinchZoom: (Float) -> Unit
) {
    var focusIndicator by remember { mutableStateOf<Offset?>(null) }

    LaunchedEffect(focusIndicator) {
        if (focusIndicator != null) {
            delay(1400L)
            focusIndicator = null
        }
    }

    val ringColor = MaterialTheme.colorScheme.primary
    val density = LocalDensity.current

    Box(modifier = modifier) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val previewView = PreviewView(ctx).apply {
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    scaleType = PreviewView.ScaleType.FIT_CENTER
                }

                var zoomAcc = currentZoomRatio
                val scaleDetector = ScaleGestureDetector(
                    ctx,
                    object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                            zoomAcc = currentZoomRatio
                            return true
                        }

                        override fun onScale(detector: ScaleGestureDetector): Boolean {
                            zoomAcc = (zoomAcc * detector.scaleFactor).coerceIn(minZoomRatio, maxZoomRatio)
                            onPinchZoom(zoomAcc)
                            return true
                        }
                    }
                )

                previewView.setOnTouchListener { v, event ->
                    scaleDetector.onTouchEvent(event)
                    if (!scaleDetector.isInProgress && event.action == MotionEvent.ACTION_UP) {
                        focusIndicator = Offset(event.x, event.y)
                        onTapToFocus(previewView.meteringPointFactory, event.x, event.y)
                        v.performClick()
                    }
                    true
                }

                onSurfaceProviderReady(previewView.surfaceProvider)
                previewView
            }
        )

        DisposableEffect(Unit) {
            onDispose {
                onSurfaceProviderReady(null)
            }
        }

        AnimatedVisibility(
            visible = focusIndicator != null,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            focusIndicator?.let { pt ->
                val radiusPx = with(density) { 28.dp.toPx() }
                Canvas(
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                (pt.x - radiusPx).roundToInt(),
                                (pt.y - radiusPx).roundToInt()
                            )
                        }
                        .size(56.dp)
                ) {
                    drawCircle(
                        color = ringColor,
                        style = Stroke(width = 2.dp.toPx())
                    )
                }
            }
        }
    }
}
