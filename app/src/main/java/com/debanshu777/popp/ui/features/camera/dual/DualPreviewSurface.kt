package com.debanshu777.popp.ui.features.camera.dual

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * SurfaceView wrapped for Compose. Calls back with the [SurfaceHolder] when the underlying
 * Surface is created/changed/destroyed so the [DualCameraSession] can wire it to its EGL
 * context.
 *
 * Fills the same area as the single-cam `CameraXViewfinder` — no aspect lock. The renderer
 * center-crops the camera buffer to match this viewport's aspect, and the encoder is sized
 * to the SAME viewport pixel aspect at record-start, so what you see is what gets saved.
 */
@Composable
fun DualPreviewSurface(
    onSurfaceReady: (Surface, Int, Int) -> Unit,
    onSurfaceChanged: (Int, Int) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    modifier: Modifier = Modifier
) {
    val callback = remember(onSurfaceReady, onSurfaceChanged, onSurfaceDestroyed) {
        object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = Unit

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                // Combined ready+changed callback: holder.surface is valid here even on first
                // call. Cleaner than tracking "ready" state across both methods.
                onSurfaceReady(holder.surface, width, height)
                onSurfaceChanged(width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                onSurfaceDestroyed()
            }
        }
    }

    AndroidView(
        modifier = modifier
            .fillMaxSize()
            .padding(bottom = 48.dp)
            .clip(RoundedCornerShape(20.dp)),
        factory = { ctx ->
            SurfaceView(ctx).apply {
                holder.addCallback(callback)
            }
        }
    )

    DisposableEffect(callback) {
        onDispose { /* SurfaceView is disposed by AndroidView; callback ref freed */ }
    }
}
