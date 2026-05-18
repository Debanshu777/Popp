package com.debanshu777.popp.ui.features.camera.dual

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

private const val TAG = "DualCameraRenderer"

private const val EGL_RECORDABLE_ANDROID = 0x3142

/**
 * Composites two camera SurfaceTextures (back + front) into one output surface.
 *
 * Owns a dedicated GL render thread + EGL14 context with a "primary" eglSurface backed by a
 * SurfaceView's Surface. Allocates 2 OES external textures (one per camera), each wrapped in
 * a SurfaceTexture handed to a CameraX `Preview.surfaceProvider`. Each frame draws the
 * primary camera fullscreen + the secondary in a PiP quad. Primary is a [Volatile] flag —
 * flippable from any thread without rebinding cameras or touching EGL state (live swap).
 *
 * Encoder support: a 2nd eglSurface (MediaCodec input) shares the EGL context, so each frame
 * is drawn to BOTH preview and encoder.
 */
class DualCameraRenderer {

    private val renderThread = HandlerThread("DualCamRenderer").apply { start() }
    private val handler = Handler(renderThread.looper)

    @Volatile
    var backPrimary: Boolean = true

    /** Active composite layout. Read once per frame; same field drives preview + encoder. */
    @Volatile
    var layout: DualLayout = DualLayout.PIP_RECT

    /**
     * PiP placement in canvas-normalized coords (TOP-LEFT origin). [pipNormW] is fraction of
     * canvas width; height derived to keep [PIP_ASPECT_W_OVER_H]. Volatile = lock-free writes
     * from UI thread, reads from GL render thread. Same fields drive preview + encoder so a
     * mid-record drag lands seamlessly in the MP4.
     */
    @Volatile
    var pipNormCenterX: Float = 1f - PIP_DEFAULT_MARGIN - PIP_DEFAULT_NORM_W / 2f

    @Volatile
    var pipNormCenterY: Float =
        1f - PIP_DEFAULT_MARGIN - PIP_DEFAULT_NORM_W / 2f

    @Volatile
    var pipNormW: Float = PIP_DEFAULT_NORM_W

    /**
     * Display rotation degrees (0/90/180/270). Used to rotate preview UV coords for upright
     * portrait. Encoder is unaffected — it stays sensor-native and the MP4 muxer's
     * orientationHint tells players to rotate on playback.
     */
    @Volatile
    var displayRotationDegrees: Int = 0

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var previewSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    /**
     * Track the Android Surface backing previewSurface. SurfaceHolder may deliver a new
     * Surface on visibility/rotation/size changes; identity comparison here lets us
     * re-create the eglSurface instead of rendering to a dead buffer. Render-thread-only.
     */
    private var currentPreviewAndroidSurface: Surface? = null

    private var encoderInputSurface: Surface? = null

    private var encoderWidth: Int = 0

    private var encoderHeight: Int = 0

    private var program = 0
    private var aPositionLoc = 0
    private var aTexCoordLoc = 0
    private var uMvpMatrixLoc = 0
    private var uTexMatrixLoc = 0
    private var uTextureLoc = 0
    private var uMaskCircleLoc = 0

    private val vertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(FULL_QUAD_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(FULL_QUAD_COORDS); position(0) }

    private val texCoordBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(TEX_COORDS); position(0) }

    private val texMatrix = FloatArray(16)
    private val tmpMatrix = FloatArray(16)

    /**
     * Per-camera negotiated buffer size (post-CameraX resolution selection). Defaults so
     * the first few frames before [setBufferSize] is called render sanely. Drives
     * aspect-correct UV crop math in [buildTexMatrix]. Render-thread-only.
     */
    var backBufferWidth: Int = 1280
    var backBufferHeight: Int = 720
    var frontBufferWidth: Int = 1280
    var frontBufferHeight: Int = 720

    /**
     * Per-camera sensor mount orientation in degrees. Real values come from
     * [CameraInfo.sensorRotationDegrees] after bind; defaults reflect typical Android phones
     * (back=90, front=270) so first frames are upright. Render-thread-only.
     */
    var backSensorRotationDegrees: Int = 90
    var frontSensorRotationDegrees: Int = 270

    private var backTexId = 0
    private var frontTexId = 0
    private var backSurfaceTexture: SurfaceTexture? = null
    private var frontSurfaceTexture: SurfaceTexture? = null

    @Volatile
    private var viewportWidth = 0

    @Volatile
    private var viewportHeight = 0

    /** Public read-only accessors so DualCameraSession can size the encoder to viewport aspect. */
    val viewportPixelWidth: Int get() = viewportWidth
    val viewportPixelHeight: Int get() = viewportHeight

    @Volatile
    private var released = false

    /** First frame timestamp ns; used to rebase camera SurfaceTexture timestamps to start at 0. */
    private var firstFrameTimestampNs: Long = -1L

    fun init(outputSurface: Surface, width: Int, height: Int, onReady: () -> Unit) {
        post {
            try {
                setupEgl(outputSurface)
                setupProgram()
                setupTextures()
                viewportWidth = width
                viewportHeight = height
                onReady()
            } catch (e: Exception) {
                Log.e(TAG, "init failed", e)
            }
        }
    }

    /** SurfaceTexture for a given facing. Caller wraps in [Surface] for `Preview.setSurfaceProvider`. */
    fun surfaceTextureFor(facing: CameraFacing): SurfaceTexture? = when (facing) {
        CameraFacing.BACK -> backSurfaceTexture
        CameraFacing.FRONT -> frontSurfaceTexture
    }

    fun onSurfaceSizeChanged(width: Int, height: Int) {
        post {
            viewportWidth = width
            viewportHeight = height
        }
    }

    /**
     * Called whenever Compose delivers a Surface. If the Android Surface identity changed,
     * destroy the stale previewSurface and re-create against the new one — without this,
     * rotating in dual mode shows a black/frozen preview because SurfaceHolder hands us a
     * fresh Surface but the eglSurface still points at the dead producer.
     */
    fun onPreviewSurface(surface: Surface, width: Int, height: Int) {
        post {
            val cfg = eglConfig
            if (cfg != null && surface !== currentPreviewAndroidSurface) {
                if (previewSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(
                        eglDisplay,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        eglContext
                    )
                    EGL14.eglDestroySurface(eglDisplay, previewSurface)
                    previewSurface = EGL14.EGL_NO_SURFACE
                }
                val attribs = intArrayOf(EGL14.EGL_NONE)
                val newSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay, cfg, surface, attribs, 0
                )
                if (newSurface == EGL14.EGL_NO_SURFACE) {
                    Log.e(TAG, "Failed to re-create previewSurface")
                    return@post
                }
                previewSurface = newSurface
                currentPreviewAndroidSurface = surface
                EGL14.eglMakeCurrent(eglDisplay, previewSurface, previewSurface, eglContext)
            }
            viewportWidth = width
            viewportHeight = height
        }
    }

    /**
     * Push the camera's actually-negotiated buffer size to the renderer. Call from
     * `Preview.setSurfaceProvider` after reading `SurfaceRequest.resolution`. Also sets the
     * SurfaceTexture default buffer size as a producer hint (Camera2 may override).
     */
    fun setBufferSize(facing: CameraFacing, width: Int, height: Int) {
        post {
            when (facing) {
                CameraFacing.BACK -> {
                    backBufferWidth = width
                    backBufferHeight = height
                    backSurfaceTexture?.setDefaultBufferSize(width, height)
                }

                CameraFacing.FRONT -> {
                    frontBufferWidth = width
                    frontBufferHeight = height
                    frontSurfaceTexture?.setDefaultBufferSize(width, height)
                }
            }
        }
    }

    /**
     * Per-camera sensor mount orientation, from `CameraInfo.sensorRotationDegrees`.
     * Effective UV rotation = `(sensor - display + 360) % 360`.
     */
    fun setSensorRotation(facing: CameraFacing, degrees: Int) {
        post {
            when (facing) {
                CameraFacing.BACK -> backSensorRotationDegrees = degrees
                CameraFacing.FRONT -> frontSensorRotationDegrees = degrees
            }
        }
    }

    /**
     * Attach a MediaCodec input Surface as a 2nd eglSurface in the same EGL context. After
     * this, every drawFrame() renders to BOTH preview AND encoder. Pass `null` to detach.
     */
    fun setEncoderSurface(surface: Surface?, width: Int, height: Int) {
        post {
            if (encoderSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderSurface)
                encoderSurface = EGL14.EGL_NO_SURFACE
            }
            encoderInputSurface = surface
            encoderWidth = width
            encoderHeight = height
            // Reset PTS baseline so first encoded frame is at timestamp 0.
            firstFrameTimestampNs = -1L
            if (surface != null && eglConfig != null) {
                val attribs = intArrayOf(EGL14.EGL_NONE)
                encoderSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay, eglConfig, surface, attribs, 0
                )
                if (encoderSurface == EGL14.EGL_NO_SURFACE) {
                    Log.e(TAG, "Failed to create encoder eglSurface")
                }
            }
        }
    }

    fun release() {
        released = true
        post {
            backSurfaceTexture?.release()
            frontSurfaceTexture?.release()
            if (backTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(backTexId), 0)
            if (frontTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(frontTexId), 0)
            if (program != 0) GLES20.glDeleteProgram(program)
            if (encoderSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderSurface)
                encoderSurface = EGL14.EGL_NO_SURFACE
            }
            if (previewSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, previewSurface)
                previewSurface = EGL14.EGL_NO_SURFACE
            }
            currentPreviewAndroidSurface = null
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglTerminate(eglDisplay)
            }
            renderThread.quitSafely()
        }
    }

    private fun post(block: () -> Unit) {
        if (released) return
        handler.post {
            if (!released) block()
        }
    }

    private fun setupEgl(outputSurface: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }

        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1, // required for the encoder eglSurface to be compatible
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(
            EGL14.eglChooseConfig(
                eglDisplay,
                configAttribs,
                0,
                configs,
                0,
                configs.size,
                numConfigs,
                0
            )
        ) { "eglChooseConfig failed" }
        eglConfig = configs[0]

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(
            eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0
        )
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        previewSurface = EGL14.eglCreateWindowSurface(
            eglDisplay, eglConfig, outputSurface, surfaceAttribs, 0
        )
        check(previewSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        currentPreviewAndroidSurface = outputSurface

        check(EGL14.eglMakeCurrent(eglDisplay, previewSurface, previewSurface, eglContext)) {
            "eglMakeCurrent failed"
        }
    }

    private fun setupProgram() {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER_SRC)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER_SRC)
        program = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vertexShader)
            GLES20.glAttachShader(it, fragmentShader)
            GLES20.glLinkProgram(it)
            val linkStatus = IntArray(1)
            GLES20.glGetProgramiv(it, GLES20.GL_LINK_STATUS, linkStatus, 0)
            check(linkStatus[0] == GLES20.GL_TRUE) {
                val log = GLES20.glGetProgramInfoLog(it)
                "Link failed: $log"
            }
        }
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)

        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uMvpMatrixLoc = GLES20.glGetUniformLocation(program, "uMvpMatrix")
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uTextureLoc = GLES20.glGetUniformLocation(program, "sTexture")
        uMaskCircleLoc = GLES20.glGetUniformLocation(program, "uMaskCircle")
    }

    private fun setupTextures() {
        val tex = IntArray(2)
        GLES20.glGenTextures(2, tex, 0)
        backTexId = tex[0]
        frontTexId = tex[1]
        configureOesTexture(backTexId)
        configureOesTexture(frontTexId)
        backSurfaceTexture = SurfaceTexture(backTexId).apply {
            setOnFrameAvailableListener { post { drawFrame() } }
        }
        frontSurfaceTexture = SurfaceTexture(frontTexId).apply {
            setOnFrameAvailableListener { post { drawFrame() } }
        }
    }

    private fun configureOesTexture(texId: Int) {
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameterf(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR.toFloat()
        )
        GLES20.glTexParameterf(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR.toFloat()
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            "Shader compile failed: $log"
        }
        return shader
    }

    private fun drawFrame() {
        if (released || program == 0) return
        if (viewportWidth == 0 || viewportHeight == 0) return

        val backST = backSurfaceTexture ?: return
        val frontST = frontSurfaceTexture ?: return

        try {
            backST.updateTexImage()
            frontST.updateTexImage()
        } catch (e: Exception) {
            Log.w(TAG, "updateTexImage failed", e)
            return
        }

        val rawFrameTs = backST.timestamp
        // Rebase: encoder PTS must start near zero, not at boot-time ns (~10^14).
        if (encoderSurface != EGL14.EGL_NO_SURFACE && firstFrameTimestampNs < 0L) {
            firstFrameTimestampNs = rawFrameTs
        }
        val encoderPtsNs = if (firstFrameTimestampNs > 0L) {
            (rawFrameTs - firstFrameTimestampNs).coerceAtLeast(0L)
        } else {
            0L
        }

        drawToSurface(
            target = previewSurface,
            width = viewportWidth,
            height = viewportHeight,
            displayRotationDeg = displayRotationDegrees,
            isPreview = true,
            presentationTimeNs = 0L
        )

        if (encoderSurface != EGL14.EGL_NO_SURFACE) {
            drawToSurface(
                target = encoderSurface,
                width = encoderWidth,
                height = encoderHeight,
                displayRotationDeg = displayRotationDegrees,
                isPreview = false,
                presentationTimeNs = encoderPtsNs
            )
        }
    }

    private data class Layer(
        val texId: Int,
        val st: SurfaceTexture,
        val isFront: Boolean,
        val bufW: Int,
        val bufH: Int,
        val sensorRot: Int,
    )

    private fun drawToSurface(
        target: EGLSurface,
        width: Int,
        height: Int,
        displayRotationDeg: Int,
        isPreview: Boolean,
        presentationTimeNs: Long
    ) {
        if (!EGL14.eglMakeCurrent(eglDisplay, target, target, eglContext)) {
            Log.w(TAG, "eglMakeCurrent failed")
            return
        }
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(program)

        val backPrim = backPrimary
        val backST = backSurfaceTexture!!
        val frontST = frontSurfaceTexture!!

        val backLayer = Layer(
            backTexId,
            backST,
            false,
            backBufferWidth,
            backBufferHeight,
            backSensorRotationDegrees
        )
        val frontLayer = Layer(
            frontTexId,
            frontST,
            true,
            frontBufferWidth,
            frontBufferHeight,
            frontSensorRotationDegrees
        )
        val primary = if (backPrim) backLayer else frontLayer
        val secondary = if (backPrim) frontLayer else backLayer

        when (layout) {
            DualLayout.PIP_RECT -> drawPipLayout(
                primary,
                secondary,
                width,
                height,
                displayRotationDeg,
                circle = false
            )

            DualLayout.PIP_CIRCLE -> drawPipLayout(
                primary,
                secondary,
                width,
                height,
                displayRotationDeg,
                circle = true
            )

            DualLayout.SPLIT_VERTICAL -> drawSplit(
                primary,
                secondary,
                width,
                height,
                displayRotationDeg,
                vertical = true
            )

            DualLayout.SPLIT_HORIZONTAL -> drawSplit(
                primary,
                secondary,
                width,
                height,
                displayRotationDeg,
                vertical = false
            )

            DualLayout.REACTION_STRIP -> drawReactionStrip(
                primary,
                secondary,
                width,
                height,
                displayRotationDeg
            )
        }

        if (!isPreview) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, target, presentationTimeNs)
        }
        EGL14.eglSwapBuffers(eglDisplay, target)
    }

    /** Primary fills viewport; secondary placed in a draggable rect (optionally circle-masked). */
    private fun drawPipLayout(
        primary: Layer,
        secondary: Layer,
        width: Int,
        height: Int,
        displayRotationDeg: Int,
        circle: Boolean,
    ) {
        val canvasAspect = width.toFloat() / height.toFloat()

        val fillMvp = buildPlacementMvp(1f, 1f, 0f, 0f)
        primary.st.getTransformMatrix(texMatrix)
        val primaryTex = buildTexMatrix(
            stMatrix = texMatrix,
            placementAspect = canvasAspect,
            bufferW = primary.bufW,
            bufferH = primary.bufH,
            sensorRotationDeg = primary.sensorRot,
            displayRotationDeg = displayRotationDeg,
            mirrorX = primary.isFront,
        )
        GLES20.glUniform1f(uMaskCircleLoc, 0f)
        drawQuad(primary.texId, fillMvp, primaryTex)

        // PiP: position + width driven by @Volatile fields so UI drag/pinch lands here every
        // frame. Position clamped here (not only in UI) so a stale caller can't push PiP
        // off-canvas. Coords are TOP-LEFT origin; clip-space Y flip applied below.
        val pipNormWLocal = pipNormW.coerceIn(PIP_MIN_NORM_W, PIP_MAX_NORM_W)
        // Circle variant uses square pixel aspect (1:1) so the disc isn't an ellipse.
        val pipPixelAspect = if (circle) 1f else PIP_ASPECT_W_OVER_H
        val pipNormH = (canvasAspect * pipNormWLocal) / pipPixelAspect
        val halfW = pipNormWLocal / 2f
        val halfH = pipNormH / 2f
        val cxClamped = pipNormCenterX.coerceIn(halfW, 1f - halfW)
        val cyClamped = pipNormCenterY.coerceIn(halfH, 1f - halfH)
        val pipCenterClipX = 2f * cxClamped - 1f
        val pipCenterClipY = 2f * (1f - cyClamped) - 1f
        val pipMvp = buildPlacementMvp(pipNormWLocal, pipNormH, pipCenterClipX, pipCenterClipY)
        secondary.st.getTransformMatrix(texMatrix)
        val secondaryTex = buildTexMatrix(
            stMatrix = texMatrix,
            placementAspect = pipPixelAspect,
            bufferW = secondary.bufW,
            bufferH = secondary.bufH,
            sensorRotationDeg = secondary.sensorRot,
            displayRotationDeg = displayRotationDeg,
            mirrorX = secondary.isFront,
        )
        // Circle mask: fragment shader discards fragments outside radius 0.5 in local UV.
        GLES20.glUniform1f(uMaskCircleLoc, if (circle) 1f else 0f)
        drawQuad(secondary.texId, pipMvp, secondaryTex)
        GLES20.glUniform1f(uMaskCircleLoc, 0f)
    }

    /** 50:50 split. [vertical] true = left/right columns; false = top/bottom rows. */
    private fun drawSplit(
        primary: Layer,
        secondary: Layer,
        width: Int,
        height: Int,
        displayRotationDeg: Int,
        vertical: Boolean,
    ) {
        val halfAspect = if (vertical) {
            (width / 2f) / height.toFloat()
        } else {
            width.toFloat() / (height / 2f)
        }
        val (primaryMvp, secondaryMvp) = if (vertical) {
            // Left half: scale x by 0.5, translate to -0.5 in clip space.
            buildPlacementMvp(0.5f, 1f, -0.5f, 0f) to
                    buildPlacementMvp(0.5f, 1f, 0.5f, 0f)
        } else {
            // Top half: clip Y is bottom-up so top = positive offset.
            buildPlacementMvp(1f, 0.5f, 0f, 0.5f) to
                    buildPlacementMvp(1f, 0.5f, 0f, -0.5f)
        }

        primary.st.getTransformMatrix(texMatrix)
        val primaryTex = buildTexMatrix(
            stMatrix = texMatrix,
            placementAspect = halfAspect,
            bufferW = primary.bufW,
            bufferH = primary.bufH,
            sensorRotationDeg = primary.sensorRot,
            displayRotationDeg = displayRotationDeg,
            mirrorX = primary.isFront,
        )
        secondary.st.getTransformMatrix(texMatrix)
        val secondaryTex = buildTexMatrix(
            stMatrix = texMatrix,
            placementAspect = halfAspect,
            bufferW = secondary.bufW,
            bufferH = secondary.bufH,
            sensorRotationDeg = secondary.sensorRot,
            displayRotationDeg = displayRotationDeg,
            mirrorX = secondary.isFront,
        )
        GLES20.glUniform1f(uMaskCircleLoc, 0f)
        drawQuad(primary.texId, primaryMvp, primaryTex)
        drawQuad(secondary.texId, secondaryMvp, secondaryTex)
    }

    /** Reaction strip: primary fills canvas, secondary as a landscape band on top edge. */
    private fun drawReactionStrip(
        primary: Layer,
        secondary: Layer,
        width: Int,
        height: Int,
        displayRotationDeg: Int,
    ) {
        val canvasAspect = width.toFloat() / height.toFloat()

        primary.st.getTransformMatrix(texMatrix)
        val primaryTex = buildTexMatrix(
            stMatrix = texMatrix,
            placementAspect = canvasAspect,
            bufferW = primary.bufW,
            bufferH = primary.bufH,
            sensorRotationDeg = primary.sensorRot,
            displayRotationDeg = displayRotationDeg,
            mirrorX = primary.isFront,
        )
        GLES20.glUniform1f(uMaskCircleLoc, 0f)
        drawQuad(primary.texId, buildPlacementMvp(1f, 1f, 0f, 0f), primaryTex)

        val stripNormH = REACTION_STRIP_NORM_H
        val stripCenterClipY = 1f - stripNormH
        val stripMvp = buildPlacementMvp(1f, stripNormH, 0f, stripCenterClipY)
        val stripPixelAspect = width.toFloat() / (height * stripNormH)

        secondary.st.getTransformMatrix(texMatrix)
        val secondaryTex = buildTexMatrix(
            stMatrix = texMatrix,
            placementAspect = stripPixelAspect,
            bufferW = secondary.bufW,
            bufferH = secondary.bufH,
            sensorRotationDeg = secondary.sensorRot,
            displayRotationDeg = displayRotationDeg,
            mirrorX = secondary.isFront,
        )
        drawQuad(secondary.texId, stripMvp, secondaryTex)
    }

    /**
     * MVP: per-axis scale + clip-space offset. Quad source is full clip space [-1,1]², so
     * scaling by (sx, sy) shrinks to (2*sx × 2*sy) and translating by (ox, oy) places its
     * center at that clip-space coord.
     */
    private fun buildPlacementMvp(
        scaleX: Float,
        scaleY: Float,
        offsetX: Float,
        offsetY: Float
    ): FloatArray {
        val mvp = FloatArray(16)
        Matrix.setIdentityM(mvp, 0)
        Matrix.translateM(mvp, 0, offsetX, offsetY, 0f)
        Matrix.scaleM(mvp, 0, scaleX, scaleY, 1f)
        return mvp
    }

    /**
     * Build a texture matrix for a layer placed inside a rect with [placementAspect].
     *
     * KEY INVARIANT: CameraX `Preview` already bakes the display-upright rotation into the
     * `SurfaceTexture.getTransformMatrix(...)` value (driven by `Preview.setTargetRotation`).
     * Sampling at unit UV after applying the ST matrix yields a display-upright frame. Adding
     * another rotation here double-rotates by [sensorRotationDeg] — was the cause of the 90°
     * CCW preview tilt seen in dual mode.
     *
     * Local steps:
     *   1. Apply ST matrix (handles GL Y-flip + CameraX-baked rotation).
     *   2. Center-crop UV against the PLACEMENT rect's aspect — display-upright dims depend
     *      on whether the ST matrix swaps axes (90/270 sensor∥display deltas, the common
     *      portrait case).
     *   3. For front-facing camera, mirror X in display space (selfie convention). Built as
     *      OUTERMOST UV transform so it always flips along the visible X axis regardless of
     *      how CameraX rotated the buffer.
     */
    private fun buildTexMatrix(
        stMatrix: FloatArray,
        placementAspect: Float,
        bufferW: Int,
        bufferH: Int,
        sensorRotationDeg: Int,
        displayRotationDeg: Int,
        mirrorX: Boolean
    ): FloatArray {
        // For typical phone in portrait (display=0, back=90 / front=270), axesSwapped=true →
        // display-upright dims = (bufH, bufW) i.e. portrait.
        val rotationDelta = ((sensorRotationDeg - displayRotationDeg) % 360 + 360) % 360
        val axesSwapped = rotationDelta == 90 || rotationDelta == 270
        val effectiveBufW = if (axesSwapped) bufferH.toFloat() else bufferW.toFloat()
        val effectiveBufH = if (axesSwapped) bufferW.toFloat() else bufferH.toFloat()
        val bufAspect = effectiveBufW / effectiveBufH

        var cropX = 1f
        var cropY = 1f
        if (bufAspect > placementAspect) {
            cropX = placementAspect / bufAspect
        } else {
            cropY = bufAspect / placementAspect
        }

        // Code build order: T(0.5) → Mirror → Crop → T(-0.5).
        // Vector flow (right→left): V → T(-0.5) → Crop → Mirror → T(0.5).
        // Mirror is OUTERMOST so it flips along the already-display-oriented X axis.
        val local = FloatArray(16)
        Matrix.setIdentityM(local, 0)
        Matrix.translateM(local, 0, 0.5f, 0.5f, 0f)
        if (mirrorX) {
            Matrix.scaleM(local, 0, -1f, 1f, 1f)
        }
        Matrix.scaleM(local, 0, cropX, cropY, 1f)
        Matrix.translateM(local, 0, -0.5f, -0.5f, 0f)

        val result = FloatArray(16)
        Matrix.multiplyMM(result, 0, stMatrix, 0, local, 0)
        return result
    }

    private fun drawQuad(texId: Int, mvp: FloatArray, tex: FloatArray) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(uTextureLoc, 0)
        GLES20.glUniformMatrix4fv(uMvpMatrixLoc, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, tex, 0)

        vertexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        texCoordBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }
}

enum class CameraFacing { BACK, FRONT }

/** PiP defaults / bounds. Width values are FRACTIONS of canvas width. */
const val PIP_MIN_NORM_W: Float = 0.20f
const val PIP_MAX_NORM_W: Float = 0.55f
const val PIP_DEFAULT_NORM_W: Float = 0.35f
const val PIP_DEFAULT_MARGIN: Float = 0.03f

/** PiP rect's aspect (W/H). 9:16 portrait matches camera buffer display-upright aspect. */
const val PIP_ASPECT_W_OVER_H: Float = 9f / 16f

/** Reaction-strip layout: secondary occupies this fraction of canvas height pinned to top. */
const val REACTION_STRIP_NORM_H: Float = 0.28f

private val FULL_QUAD_COORDS = floatArrayOf(
    -1f, -1f,
    1f, -1f,
    -1f, 1f,
    1f, 1f
)

private val TEX_COORDS = floatArrayOf(
    0f, 0f,
    1f, 0f,
    0f, 1f,
    1f, 1f
)

private const val VERTEX_SHADER_SRC = """
uniform mat4 uMvpMatrix;
uniform mat4 uTexMatrix;
attribute vec4 aPosition;
attribute vec4 aTexCoord;
varying vec2 vTexCoord;
varying vec2 vLocalCoord;
void main() {
    gl_Position = uMvpMatrix * aPosition;
    vTexCoord = (uTexMatrix * aTexCoord).xy;
    vLocalCoord = aTexCoord.xy;
}
"""

private const val FRAGMENT_SHADER_SRC = """
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES sTexture;
uniform float uMaskCircle;   // 1.0 = discard fragments outside center disc; 0.0 = no mask
varying vec2 vTexCoord;
varying vec2 vLocalCoord;
void main() {
    if (uMaskCircle > 0.5) {
        vec2 d = vLocalCoord - vec2(0.5, 0.5);
        if (dot(d, d) > 0.25) discard;   // radius 0.5 in local UV
    }
    gl_FragColor = texture2D(sTexture, vTexCoord);
}
"""
