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

    private val identityMvp = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val pipMvp = FloatArray(16)
    private val texMatrix = FloatArray(16)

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

    /** Initialize EGL + GL state. Must be called before [surfaceTextureFor] / draws. */
    fun init(outputSurface: Surface, width: Int, height: Int, onReady: () -> Unit) {
        post {
            try {
                setupEgl(outputSurface)
                setupProgram()
                setupTextures()
                viewportWidth = width
                viewportHeight = height
                computePipMvp()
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

        // Pull latest frames; updateTexImage is required even if we won't draw it this pass.
        try {
            backST.updateTexImage()
            frontST.updateTexImage()
        } catch (e: Exception) {
            Log.w(TAG, "updateTexImage failed", e)
            return
        }

        // Use back's frame timestamp as PTS for encoder (close enough; both feeds are <1ms apart
        // in steady-state).
        val frameTimestampNs = backST.timestamp

        // Draw to preview eglSurface.
        drawToSurface(previewSurface, viewportWidth, viewportHeight, frameTimestampNs)

        // If recording, draw the SAME composite to the encoder eglSurface.
        if (encoderSurface != EGL14.EGL_NO_SURFACE) {
            drawToSurface(encoderSurface, encoderWidth, encoderHeight, frameTimestampNs)
        }
    }

    private fun drawToSurface(target: EGLSurface, width: Int, height: Int, presentationTimeNs: Long) {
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
        val (primaryTexId, primaryST) = if (backPrim) backTexId to backST else frontTexId to frontST
        val (secondaryTexId, secondaryST) = if (backPrim) frontTexId to frontST else backTexId to backST

        primaryST.getTransformMatrix(texMatrix)
        drawQuad(primaryTexId, identityMvp, texMatrix)

        secondaryST.getTransformMatrix(texMatrix)
        drawQuad(secondaryTexId, pipMvp, texMatrix)

        // PTS only matters for encoder surface — preview ignores it.
        if (target == encoderSurface) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, target, presentationTimeNs)
        }
        EGL14.eglSwapBuffers(eglDisplay, target)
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

    private fun computePipMvp() {
        // Match existing CompositionSettings PiP layout:
        // offset = (2/3 - 0.1, -2/3 + 0.1) in [-1,1] center-origin coords
        // scale  = (1/3, 1/3)
        // GL clip space y is positive-up — same convention as CameraX offset, so signs match.
        Matrix.setIdentityM(pipMvp, 0)
        Matrix.translateM(pipMvp, 0, 2f / 3f - 0.1f, 2f / 3f - 0.1f, 0f)
        Matrix.scaleM(pipMvp, 0, 1f / 3f, 1f / 3f, 1f)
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
