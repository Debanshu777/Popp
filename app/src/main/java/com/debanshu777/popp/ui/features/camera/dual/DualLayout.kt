package com.debanshu777.popp.ui.features.camera.dual

/**
 * Composite layout variants for dual-camera mode. Switched live via tap-to-cycle on the GL
 * preview area (blocked while a recording is in flight — the encoder canvas is dim-locked at
 * record-start so changing the geometry mid-stream would distort the saved MP4 differently
 * from preview).
 *
 * Each variant is a different draw routine in [DualCameraRenderer.drawToSurface]; the @Volatile
 * field flip is read at the next frame. No rebind, no encoder reset.
 *
 *  - [PIP_RECT]        Primary fills canvas, secondary in a draggable rounded rect (current
 *                      default). [PipDragOverlay] is mounted.
 *  - [PIP_CIRCLE]      Same as PIP_RECT but secondary masked to a circle. Drag/pinch enabled.
 *  - [SPLIT_VERTICAL]  Two equal half-canvas columns side by side (primary left).
 *  - [SPLIT_HORIZONTAL] Two equal half-canvas rows stacked (primary top).
 *  - [REACTION_STRIP]  Primary fills canvas; secondary drawn as a slim landscape strip pinned
 *                      to the top edge — vlog/reaction layout.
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
