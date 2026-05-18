package com.debanshu777.popp.ui.features.camera.dual

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/**
 * SurfaceView wrapped for Compose. Callbacks fire when the underlying Surface is created /
 * changed / destroyed so [DualCameraSession] can wire it to its EGL context.
 *
 * The composable does NOT clip / pad — the caller's [modifier] controls layout so an overlay
 * (PiP drag/pinch hit box) can stack inside the SAME bounds without geometric drift between
 * renderer canvas dims and overlay hit dims.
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
                // Combined ready+changed: holder.surface is valid here even on first call.
                onSurfaceReady(holder.surface, width, height)
                onSurfaceChanged(width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                onSurfaceDestroyed()
            }
        }
    }

    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { ctx ->
            SurfaceView(ctx).apply {
                holder.addCallback(callback)
            }
        }
    )

    DisposableEffect(callback) {
        onDispose { }
    }
}
