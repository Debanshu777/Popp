package com.debanshu777.popp.ui.features.camera.dual

/**
 * Composite layout variants for dual-camera mode. Cycled via tap on the GL preview area;
 * blocked while a recording is in flight (encoder canvas is dim-locked at record-start, so
 * geometry change mid-stream would distort the saved MP4 differently from preview).
 *
 * Each variant is a different draw routine in [DualCameraRenderer.drawToSurface].
 */
enum class DualLayout {
    PIP_RECT,
    PIP_CIRCLE,
    SPLIT_VERTICAL,
    SPLIT_HORIZONTAL,
    REACTION_STRIP;

    fun next(): DualLayout {
        val values = entries
        return values[(ordinal + 1) % values.size]
    }

    /** Layouts that expose a draggable/resizable secondary rect. */
    val supportsPipGesture: Boolean
        get() = this == PIP_RECT || this == PIP_CIRCLE
}
