package com.debanshu777.popp.ui.features.camera.dual

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.layout
import kotlin.math.hypot
import kotlinx.coroutines.launch

/**
 * Transparent hit-box overlay sized + positioned to match the PiP rect rendered by
 * [DualCameraRenderer]. Owns LOCAL gesture state — drag/pinch never write Compose state on
 * the hot path, so the gesture frame loop bypasses recomposition entirely:
 *
 *   pointer event → local Float mutate → renderer @Volatile field write → next GL frame
 *
 * Only on gesture RELEASE does the overlay call [onPlacementCommit] (which writes UiState).
 * That's the design that keeps drag at 60+ FPS even with the GL composite running.
 *
 * Geometry reads happen inside [Modifier.layout] — that's the layout phase, not composition.
 * Float field reads in `layout {}` re-measure without re-composing.
 *
 * No visible border: the GL composite already draws the PiP quad with sharp edges; an overlay
 * border on top introduced a 2dp drift that made the rect look misaligned with the underlying
 * pixels. The hit zone is the full PiP rect — touch anywhere on the secondary feed grabs it.
 *
 * Why normalized coords? Renderer is canvas-agnostic; same normalized rect renders identically
 * to preview and encoder surfaces (encoder is dim-matched to viewport at record-start). One
 * drag updates both, including mid-recording.
 */
@Composable
fun PipDragOverlay(
    pipNormCenterX: Float,
    pipNormCenterY: Float,
    pipNormW: Float,
    onPlacementLive: (normCenterX: Float, normCenterY: Float, normW: Float) -> Unit,
    onPlacementCommit: (normCenterX: Float, normCenterY: Float, normW: Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val canvasW = constraints.maxWidth.toFloat()
        val canvasH = constraints.maxHeight.toFloat()
        if (canvasW <= 0f || canvasH <= 0f) return@BoxWithConstraints

        val canvasAspect = canvasW / canvasH

        // Local gesture state. Mutated each pointer frame WITHOUT triggering recomposition of
        // the parent — the only Compose readers are inside Modifier.layout below (layout phase
        // reads re-measure, don't re-compose).
        var localCx by remember { mutableFloatStateOf(pipNormCenterX) }
        var localCy by remember { mutableFloatStateOf(pipNormCenterY) }
        var localW by remember { mutableFloatStateOf(pipNormW) }

        // Animatables for snap-on-release. We drive localCx/Cy from these during the animation
        // and also push every animated value to the renderer so the GL composite slides with
        // the overlay border.
        val animCx = remember { Animatable(pipNormCenterX) }
        val animCy = remember { Animatable(pipNormCenterY) }
        val scope = rememberCoroutineScope()

        // First-canvas seed: when we learn the real canvas aspect, recompute the canonical
        // bottom-right anchor so the initial rect lines up with the renderer's first draw.
        // Runs once per canvas-size change.
        LaunchedEffect(canvasAspect) {
            val normH = (canvasAspect * localW) / PIP_ASPECT_W_OVER_H
            val halfW = localW / 2f
            val halfH = normH / 2f
            // Bottom-right anchor with PIP_DEFAULT_MARGIN, unless user has already moved
            // somewhere meaningfully different (skip if already inside the canvas).
            val needsReseed = localCy < halfH || localCy > 1f - halfH ||
                localCx < halfW || localCx > 1f - halfW
            if (needsReseed) {
                localCx = 1f - PIP_DEFAULT_MARGIN - halfW
                localCy = 1f - PIP_DEFAULT_MARGIN - halfH
                animCx.snapTo(localCx)
                animCy.snapTo(localCy)
                onPlacementCommit(localCx, localCy, localW)
            }
        }

        Box(
            modifier = Modifier
                // Size + offset computed in LAYOUT phase from local state. State reads in
                // layout {} re-measure on change, no recomposition cost — this is what makes
                // drag smooth.
                .layout { measurable, _ ->
                    val normH = (canvasAspect * localW) / PIP_ASPECT_W_OVER_H
                    val wPx = (canvasW * localW).toInt().coerceAtLeast(1)
                    val hPx = (canvasH * normH).toInt().coerceAtLeast(1)
                    val placeable = measurable.measure(
                        androidx.compose.ui.unit.Constraints.fixed(wPx, hPx)
                    )
                    val xPx = (localCx * canvasW - wPx / 2f).toInt()
                    val yPx = (localCy * canvasH - hPx / 2f).toInt()
                    layout(canvasW.toInt(), canvasH.toInt()) {
                        placeable.place(xPx, yPx)
                    }
                }
                .pointerInput(canvasW, canvasH) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        // Stop any in-flight snap animation so user takes over instantly.
                        scope.launch { animCx.stop(); animCy.stop() }

                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val active = event.changes.filter { it.pressed }
                            if (active.isEmpty()) break

                            // ZOOM (2+ fingers): distance ratio vs previous frame.
                            if (active.size >= 2) {
                                val p0 = active[0]
                                val p1 = active[1]
                                val curDx = p0.position.x - p1.position.x
                                val curDy = p0.position.y - p1.position.y
                                val prevDx = (p0.position.x - p0.positionChange().x) -
                                    (p1.position.x - p1.positionChange().x)
                                val prevDy = (p0.position.y - p0.positionChange().y) -
                                    (p1.position.y - p1.positionChange().y)
                                val curDist = hypot(curDx, curDy)
                                val prevDist = hypot(prevDx, prevDy)
                                if (prevDist > 1f && curDist > 1f) {
                                    val zoom = curDist / prevDist
                                    localW = (localW * zoom)
                                        .coerceIn(PIP_MIN_NORM_W, PIP_MAX_NORM_W)
                                }
                            }

                            // PAN: centroid delta.
                            var dx = 0f
                            var dy = 0f
                            active.forEach {
                                dx += it.positionChange().x
                                dy += it.positionChange().y
                            }
                            dx /= active.size
                            dy /= active.size
                            localCx += dx / canvasW
                            localCy += dy / canvasH

                            // Clamp center using current width so PiP stays inside canvas.
                            val curNormH = (canvasAspect * localW) / PIP_ASPECT_W_OVER_H
                            val halfW = localW / 2f
                            val halfH = curNormH / 2f
                            localCx = localCx.coerceIn(halfW, 1f - halfW)
                            localCy = localCy.coerceIn(halfH, 1f - halfH)

                            active.forEach { it.consume() }
                            // Push to GL renderer every frame — no UiState write, no recompose.
                            onPlacementLive(localCx, localCy, localW)
                        }

                        // SNAP on release: nearest corner by quadrant of released center.
                        val finalNormH = (canvasAspect * localW) / PIP_ASPECT_W_OVER_H
                        val halfW = localW / 2f
                        val halfH = finalNormH / 2f
                        val snapCx = if (localCx < 0.5f) PIP_DEFAULT_MARGIN + halfW
                            else 1f - PIP_DEFAULT_MARGIN - halfW
                        val snapCy = if (localCy < 0.5f) PIP_DEFAULT_MARGIN + halfH
                            else 1f - PIP_DEFAULT_MARGIN - halfH

                        // Animate both axes to snap target. Each frame: update local state +
                        // push to GL so the rendered PiP slides with the hit box.
                        scope.launch {
                            animCx.snapTo(localCx)
                            animCx.animateTo(snapCx, spring()) {
                                localCx = value
                                onPlacementLive(localCx, localCy, localW)
                            }
                        }
                        scope.launch {
                            animCy.snapTo(localCy)
                            animCy.animateTo(snapCy, spring()) {
                                localCy = value
                                onPlacementLive(localCx, localCy, localW)
                            }
                            // Commit AFTER Y settles (X usually shorter). One UiState write per
                            // gesture — that's the entire recomposition cost of dragging PiP.
                            onPlacementCommit(snapCx, snapCy, localW)
                        }
                    }
                }
        )
    }
}
