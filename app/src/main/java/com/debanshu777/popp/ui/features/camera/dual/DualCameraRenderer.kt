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
 * Composites two camera SurfaceTextures (back + front) into a single output surface.
 *
 * Architecture:
 *  - Owns a dedicated GL render thread.
 *  - Sets up EGL14 context with a "primary" eglSurface backed by a SurfaceView's Surface.
 *  - Allocates 2 OES external textures, one per camera. Each is wrapped in a SurfaceTexture
 *    that gets handed to a CameraX `Preview.surfaceProvider`.
 *  - Each frame: draws fullscreen quad with the *primary* camera's texture, then a smaller
 *    PiP quad with the *secondary* camera's texture, then swaps buffers.
 *  - The "primary" decision is a [Volatile] [Boolean] — flippable from any thread without
 *    rebinding cameras or touching EGL state. This is what enables live mid-recording swap.
 *
 * Phase 2 will add a 2nd eglSurface (encoder input) so each frame draws to BOTH preview
 * AND encoder. Phase 1 implements preview-only.
 */
class DualCameraRenderer {

    private val renderThread = HandlerThread("DualCamRenderer").apply { start() }
    private val handler = Handler(renderThread.looper)

    @Volatile
    var backPrimary: Boolean = true

    /**
     * Display rotation in degrees (0/90/180/270). Camera sensor is landscape natively;
     * when device is portrait we rotate the preview UV coords by this angle so the user
     * sees an upright frame. Encoder is unaffected — it stays sensor-native landscape and
     * the MP4 muxer's orientationHint tells players to rotate on playback.
     */
    @Volatile
    var displayRotationDegrees: Int = 0

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var previewSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    @Volatile
    private var encoderInputSurface: Surface? = null

    @Volatile
    private var encoderWidth: Int = 0

    @Volatile
    private var encoderHeight: Int = 0

    private var program = 0
    private var aPositionLoc = 0
    private var aTexCoordLoc = 0
    private var uMvpMatrixLoc = 0
    private var uTexMatrixLoc = 0
    private var uTextureLoc = 0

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

    /** Camera native buffer size (sensor). Used for aspect-correct viewport math. */
    private val cameraBufferWidth = 1280
    private val cameraBufferHeight = 720

    private var backTexId = 0
    private var frontTexId = 0
    private var backSurfaceTexture: SurfaceTexture? = null
    private var frontSurfaceTexture: SurfaceTexture? = null

    @Volatile
    private var viewportWidth = 0

    @Volatile
    private var viewportHeight = 0

    @Volatile
    private var released = false

    /** First frame timestamp ns; used to rebase camera SurfaceTexture timestamps to start at 0. */
    @Volatile
    private var firstFrameTimestampNs: Long = -1L

    /** Initialize EGL + GL state. Must be called before [surfaceTextureFor] / draws. */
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

    /**
     * Returns the SurfaceTexture for a given facing. Caller wraps in [Surface] and hands to
     * `Preview.setSurfaceProvider`. Safe to call after [init]'s onReady fires.
     */
    fun surfaceTextureFor(facing: CameraFacing): SurfaceTexture? = when (facing) {
        CameraFacing.BACK -> backSurfaceTexture
        CameraFacing.FRONT -> frontSurfaceTexture
    }

    /** Updates viewport size (call from SurfaceHolder.surfaceChanged). */
    fun onSurfaceSizeChanged(width: Int, height: Int) {
        post {
            viewportWidth = width
            viewportHeight = height
        }
    }

    /**
     * Attach a MediaCodec input Surface as a 2nd eglSurface in the same EGL context. After
     * this, every drawFrame() will render to BOTH preview AND encoder. Pass `null` to
     * detach (recording stopped).
     */
    fun setEncoderSurface(surface: Surface?, width: Int, height: Int) {
        post {
            // Detach old encoder surface if any.
            if (encoderSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderSurface)
                encoderSurface = EGL14.EGL_NO_SURFACE
            }
            encoderInputSurface = surface
            encoderWidth = width
            encoderHeight = height
            // Reset PTS baseline so the first encoded frame is at timestamp 0.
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
            }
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

    // ---------------- EGL setup ----------------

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
            EGL_RECORDABLE_ANDROID, 1, // for Phase 2 encoder eglSurface compat
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(
            EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, configs.size, numConfigs, 0)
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
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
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

    // ---------------- Render ----------------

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

        // Preview: portrait viewport. Apply rotation so portrait device shows upright frame.
        drawToSurface(
            target = previewSurface,
            width = viewportWidth,
            height = viewportHeight,
            rotationDegrees = displayRotationDegrees,
            isPreview = true,
            presentationTimeNs = 0L
        )

        // Encoder: stay sensor-native landscape (1280×720). orientationHint on the muxer
        // tells the player to rotate.
        if (encoderSurface != EGL14.EGL_NO_SURFACE) {
            drawToSurface(
                target = encoderSurface,
                width = encoderWidth,
                height = encoderHeight,
                rotationDegrees = 0,
                isPreview = false,
                presentationTimeNs = encoderPtsNs
            )
        }
    }

    private fun drawToSurface(
        target: EGLSurface,
        width: Int,
        height: Int,
        rotationDegrees: Int,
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
        val (primaryTexId, primaryST, primaryIsFront) = if (backPrim) {
            Triple(backTexId, backST, false)
        } else {
            Triple(frontTexId, frontST, true)
        }
        val (secondaryTexId, secondaryST, secondaryIsFront) = if (backPrim) {
            Triple(frontTexId, frontST, true)
        } else {
            Triple(backTexId, backST, false)
        }

        // Primary fills viewport edge-to-edge.
        val fillMvp = buildPlacementMvp(scale = 1f, offsetX = 0f, offsetY = 0f)
        primaryST.getTransformMatrix(texMatrix)
        val primaryTex = buildTexMatrix(
            stMatrix = texMatrix,
            viewportW = width,
            viewportH = height,
            rotationDegrees = rotationDegrees,
            mirrorX = primaryIsFront
        )
        drawQuad(primaryTexId, fillMvp, primaryTex)

        // PiP: top-right, 1/3 size. Aspect-correct crop applied inside the PiP rect using
        // the PiP's own aspect ratio (which equals viewport's since scale is uniform).
        val pipMvp = buildPlacementMvp(
            scale = 1f / 3f,
            offsetX = 2f / 3f - 0.1f,
            offsetY = 2f / 3f - 0.1f
        )
        secondaryST.getTransformMatrix(texMatrix)
        val secondaryTex = buildTexMatrix(
            stMatrix = texMatrix,
            viewportW = width,
            viewportH = height,
            rotationDegrees = rotationDegrees,
            mirrorX = secondaryIsFront
        )
        drawQuad(secondaryTexId, pipMvp, secondaryTex)

        if (!isPreview) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, target, presentationTimeNs)
        }
        EGL14.eglSwapBuffers(eglDisplay, target)
    }

    /** MVP: pure offset + scale for placing the quad inside viewport. No rotation, no aspect. */
    private fun buildPlacementMvp(scale: Float, offsetX: Float, offsetY: Float): FloatArray {
        val mvp = FloatArray(16)
        Matrix.setIdentityM(mvp, 0)
        Matrix.translateM(mvp, 0, offsetX, offsetY, 0f)
        Matrix.scaleM(mvp, 0, scale, scale, 1f)
        return mvp
    }

    /**
     * Build a texture matrix that:
     *   1. Applies SurfaceTexture's native transform (handles GL Y-flip and any
     *      CameraX-set orientation hint).
     *   2. Rotates UV space around (0.5, 0.5) so the sensor's landscape buffer appears
     *      upright on a portrait viewport.
     *   3. Center-crops UV range so the rotated image fills the viewport without stretching.
     *      Critically the crop is in UV SAMPLING space — vertex quad stays at [-1,1]^2 so
     *      the texture isn't geometrically distorted.
     *   4. For front-facing camera, flips horizontally (selfie convention).
     */
    private fun buildTexMatrix(
        stMatrix: FloatArray,
        viewportW: Int,
        viewportH: Int,
        rotationDegrees: Int,
        mirrorX: Boolean
    ): FloatArray {
        // After rotation, the buffer's effective dims (as displayed) swap when rotation is 90/270.
        val rotated = rotationDegrees == 90 || rotationDegrees == 270
        val effectiveBufW = if (rotated) cameraBufferHeight.toFloat() else cameraBufferWidth.toFloat()
        val effectiveBufH = if (rotated) cameraBufferWidth.toFloat() else cameraBufferHeight.toFloat()

        val viewportAspect = viewportW.toFloat() / viewportH.toFloat()
        val bufAspect = effectiveBufW / effectiveBufH

        // Center-crop in UV space: SHRINK the sampled UV range in the over-sized direction so
        // the visible texture matches viewport aspect with no stretching.
        var cropX = 1f
        var cropY = 1f
        if (bufAspect > viewportAspect) {
            // Buffer wider than viewport — sample only center horizontal portion.
            cropX = viewportAspect / bufAspect
        } else {
            // Buffer taller than viewport — sample only center vertical portion.
            cropY = bufAspect / viewportAspect
        }

        // Build local UV transform around UV center (0.5, 0.5):
        //   result = T(0.5) * R * Crop * T(-0.5)
        val local = FloatArray(16)
        Matrix.setIdentityM(local, 0)
        Matrix.translateM(local, 0, 0.5f, 0.5f, 0f)
        Matrix.rotateM(local, 0, rotationDegrees.toFloat(), 0f, 0f, 1f)
        Matrix.scaleM(local, 0, cropX, cropY, 1f)
        if (mirrorX) {
            Matrix.scaleM(local, 0, -1f, 1f, 1f)
        }
        Matrix.translateM(local, 0, -0.5f, -0.5f, 0f)

        // Final = ST * local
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

// Fullscreen quad in clip space (TRIANGLE_STRIP order).
private val FULL_QUAD_COORDS = floatArrayOf(
    -1f, -1f,
    1f, -1f,
    -1f, 1f,
    1f, 1f
)

// UV coords (origin bottom-left for OES); transformed by uTexMatrix at draw time.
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
void main() {
    gl_Position = uMvpMatrix * aPosition;
    vTexCoord = (uTexMatrix * aTexCoord).xy;
}
"""

private const val FRAGMENT_SHADER_SRC = """
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES sTexture;
varying vec2 vTexCoord;
void main() {
    gl_FragColor = texture2D(sTexture, vTexCoord);
}
"""
