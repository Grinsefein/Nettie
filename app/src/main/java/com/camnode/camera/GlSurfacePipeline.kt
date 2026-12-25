package com.camnode.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import com.camnode.service.AspectFitMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Zero-copy EGL 1.4 / OpenGL ES 2.0 passthrough pipeline:
 * Camera2 -> SurfaceTexture (GL_TEXTURE_EXTERNAL_OES) -> rotated & aspect-corrected quad
 * (+ optional aspect-correct 1 Hz alpha OSD) -> MediaCodec InputSurface.
 *
 * Inspects SurfaceTexture.getTransformMatrix() directly so it NEVER double-rotates or
 * double-mirrors across Back/Front cameras, HAL quirks, or any resolution/orientation:
 * - If SurfaceTexture already rotated sensor -> natural portrait (ROTATION_0), apply only
 *   (360 - targetDeviceRotDeg) % 360.
 * - If SurfaceTexture stayed in raw sensor space, apply the full Camera2 sensor+device formula.
 */
class GlSurfacePipeline(
    private val camWidth: Int,
    private val camHeight: Int,
    private val encWidth: Int,
    private val encHeight: Int,
    private val sensorOrientationDeg: Int,
    private val isFront: Boolean,
    targetDeviceRotDeg: Int,
    initialMirrorX: Boolean,
    initialFitMode: AspectFitMode,
    private val osdEnabled: Boolean,
    private val clockOffsetNs: Long,
    private val onThreadStarted: (String, Int) -> Unit,
    private val onThreadStopped: (String) -> Unit,
    private val onFrameRendered: (Long) -> Unit,
    private val tempProvider: () -> Float
) {
    private val tag = "GlSurfacePipeline"
    private val threadName = "GL"

    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderOutputSurface: Surface? = null

    private var cameraTexId = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    @Volatile var cameraInputSurface: Surface? = null
        private set

    private var oesProgram = 0
    private var oesPosLoc = 0
    private var oesTexLoc = 0
    private var oesMvpLoc = 0
    private var oesTexMatLoc = 0
    private var oesSamplerLoc = 0

    private var osdProgram = 0
    private var osdPosLoc = 0
    private var osdTexLoc = 0
    private var osdSamplerLoc = 0
    private var osdTexId = 0
    private var osdBitmap: Bitmap? = null
    private var osdCanvas: Canvas? = null
    private var osdPaint: Paint? = null
    private var osdBgPaint: Paint? = null
    private var osdLastSecond = -1L
    private val osdDateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    private val texMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val released = AtomicBoolean(false)

    @Volatile private var targetRotDeg = ((targetDeviceRotDeg % 360) + 360) % 360
    @Volatile private var mirrorX = initialMirrorX
    @Volatile private var fitMode = initialFitMode
    @Volatile private var osdRuntimeEnabled = osdEnabled
    @Volatile private var lastPresentationNs = 0L

    private var matrixInitialized = false
    private var lastStSwapsAxes = false
    private var lastStHasRot180 = false
    private var lastStMirrored = false
    private var loggedTexMatrix = false

    private val quadVertices: FloatBuffer = createFloatBuffer(
        floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )
    )

    private val osdVertices: FloatBuffer = buildOsdVertices(encWidth, encHeight)

    fun start(outputSurface: Surface): Surface? {
        encoderOutputSurface = outputSurface
        val latch = CountDownLatch(1)
        val thread = HandlerThread("CamNode-GL", Process.THREAD_PRIORITY_URGENT_DISPLAY)
        thread.start()
        renderThread = thread
        val handler = Handler(thread.looper)
        renderHandler = handler

        handler.post {
            try {
                onThreadStarted(threadName, Process.myTid())
                initEgl(outputSurface)
                initShaders()
                initCameraTexture()
                if (osdEnabled) initOsdResources()
                Matrix.setIdentityM(mvpMatrix, 0)
            } catch (t: Throwable) {
                Log.e(tag, "GL pipeline init failed", t)
                releaseInternal()
            } finally {
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
        return cameraInputSurface
    }

    /** Updates orientation/mirror/fit mode when explicitly called (locked during active stream). */
    fun updateTransform(newTargetDeviceRotDeg: Int, newMirrorX: Boolean, newFitMode: AspectFitMode) {
        targetRotDeg = ((newTargetDeviceRotDeg % 360) + 360) % 360
        mirrorX = newMirrorX
        fitMode = newFitMode
        renderHandler?.post {
            matrixInitialized = false
            recomputeMvpMatrix(lastStSwapsAxes, lastStHasRot180, lastStMirrored)
        }
    }

    fun setOsdEnabled(enabled: Boolean) {
        osdRuntimeEnabled = enabled
    }

    fun updateOutputSurface(newSurface: Surface) {
        val handler = renderHandler ?: return
        val latch = CountDownLatch(1)
        handler.post {
            try {
                if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    eglSurface = EGL14.EGL_NO_SURFACE
                }
                val cfg = eglConfig ?: return@post
                encoderOutputSurface = newSurface
                val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
                eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg, newSurface, surfaceAttribs, 0)
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                    GLES20.glViewport(0, 0, encWidth, encHeight)
                    matrixInitialized = false
                    recomputeMvpMatrix(lastStSwapsAxes, lastStHasRot180, lastStMirrored)
                }
            } catch (t: Throwable) {
                Log.e(tag, "Failed to rebind EGL output surface", t)
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        val handler = renderHandler
        val thread = renderThread
        if (handler != null && thread != null) {
            val latch = CountDownLatch(1)
            handler.post {
                releaseInternal()
                onThreadStopped(threadName)
                latch.countDown()
            }
            latch.await(2, TimeUnit.SECONDS)
            thread.quitSafely()
        }
        renderHandler = null
        renderThread = null
    }

    private fun initEgl(outputSurface: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }

        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
            "eglChooseConfig failed"
        }
        val cfg = configs[0] ?: error("No matching EGLConfig")
        eglConfig = cfg

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, cfg, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg, outputSurface, surfAttribs, 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }

        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            "eglMakeCurrent failed"
        }
        GLES20.glViewport(0, 0, encWidth, encHeight)
    }

    /**
     * Exact rotation + mirror + aspect-ratio matrix (v' = S * R * v).
     * Decomposes SurfaceTexture's own 2x2 transform so we NEVER double-rotate or double-mirror
     * across Back/Front cameras or vendor HAL differences, and applies scale AFTER rotation so
     * non-square frames are never sheared or squished.
     */
    private fun recomputeMvpMatrix(stSwapsAxes: Boolean, stHasRot180: Boolean, stMirrored: Boolean) {
        val baseW: Float
        val baseH: Float
        val glRotCw: Int

        if (stSwapsAxes) {
            // Camera2 HAL already rotated raw sensor -> natural portrait (ROTATION_0) in texMatrix
            baseW = camHeight.toFloat()
            baseH = camWidth.toFloat()
            glRotCw = (360 - targetRotDeg) % 360
        } else {
            baseW = camWidth.toFloat()
            baseH = camHeight.toFloat()
            glRotCw = when {
                sensorOrientationDeg == 0 || stHasRot180 -> (360 - targetRotDeg) % 360
                isFront -> (sensorOrientationDeg + targetRotDeg) % 360
                else -> (sensorOrientationDeg - targetRotDeg + 360) % 360
            }
        }

        val srcAspect = if (glRotCw == 90 || glRotCw == 270) {
            baseH / baseW.coerceAtLeast(1f)
        } else {
            baseW / baseH.coerceAtLeast(1f)
        }
        val dstAspect = encWidth.toFloat() / encHeight.coerceAtLeast(1).toFloat()

        val scaleX: Float
        val scaleY: Float
        if (fitMode == AspectFitMode.FIT_CENTER) {
            if (srcAspect > dstAspect) {
                scaleX = 1f
                scaleY = dstAspect / srcAspect
            } else {
                scaleX = srcAspect / dstAspect
                scaleY = 1f
            }
        } else {
            // CENTER_CROP
            if (srcAspect > dstAspect) {
                scaleX = srcAspect / dstAspect
                scaleY = 1f
            } else {
                scaleX = 1f
                scaleY = dstAspect / srcAspect
            }
        }

        // Only flip horizontally if SurfaceTexture's current mirror state differs from desired mirrorX
        val applyFlipX = (stMirrored != mirrorX)
        val finalScaleX = if (applyFlipX) -scaleX else scaleX

        Matrix.setIdentityM(mvpMatrix, 0)
        Matrix.scaleM(mvpMatrix, 0, finalScaleX, scaleY, 1f)
        if (glRotCw != 0) {
            // Negative angle converts clockwise physical rotation into OpenGL right-handed Z rotation
            Matrix.rotateM(mvpMatrix, 0, -glRotCw.toFloat(), 0f, 0f, 1f)
        }

        lastStSwapsAxes = stSwapsAxes
        lastStHasRot180 = stHasRot180
        lastStMirrored = stMirrored
        matrixInitialized = true
    }

    private fun initShaders() {
        val oesVert = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uMvpMatrix;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uMvpMatrix * aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """.trimIndent()

        val oesFrag = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """.trimIndent()

        oesProgram = buildProgram(oesVert, oesFrag)
        oesPosLoc = GLES20.glGetAttribLocation(oesProgram, "aPosition")
        oesTexLoc = GLES20.glGetAttribLocation(oesProgram, "aTexCoord")
        oesMvpLoc = GLES20.glGetUniformLocation(oesProgram, "uMvpMatrix")
        oesTexMatLoc = GLES20.glGetUniformLocation(oesProgram, "uTexMatrix")
        oesSamplerLoc = GLES20.glGetUniformLocation(oesProgram, "sTexture")

        if (osdEnabled) {
            val osdVert = """
                attribute vec4 aPosition;
                attribute vec2 aTexCoord;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = aPosition;
                    vTexCoord = aTexCoord;
                }
            """.trimIndent()
            val osdFrag = """
                precision mediump float;
                varying vec2 vTexCoord;
                uniform sampler2D sTexture;
                void main() {
                    gl_FragColor = texture2D(sTexture, vTexCoord);
                }
            """.trimIndent()
            osdProgram = buildProgram(osdVert, osdFrag)
            osdPosLoc = GLES20.glGetAttribLocation(osdProgram, "aPosition")
            osdTexLoc = GLES20.glGetAttribLocation(osdProgram, "aTexCoord")
            osdSamplerLoc = GLES20.glGetUniformLocation(osdProgram, "sTexture")
        }
    }

    private fun initCameraTexture() {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        cameraTexId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(cameraTexId)
        // Always set buffer size to the Camera2 source dimensions (not swapped encoder dimensions!)
        st.setDefaultBufferSize(camWidth, camHeight)
        st.setOnFrameAvailableListener({ drawFrame() }, renderHandler)
        cameraSurfaceTexture = st
        cameraInputSurface = Surface(st)
    }

    private fun initOsdResources() {
        val bmp = Bitmap.createBitmap(OSD_WIDTH, OSD_HEIGHT, Bitmap.Config.ARGB_8888)
        osdBitmap = bmp
        osdCanvas = Canvas(bmp)
        osdPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 26f
            typeface = Typeface.MONOSPACE
        }
        osdBgPaint = Paint().apply {
            color = Color.argb(155, 0, 0, 0)
        }
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        osdTexId = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, osdTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
    }

    private fun drawFrame() {
        if (released.get()) return
        val st = cameraSurfaceTexture ?: return
        if (eglSurface == EGL14.EGL_NO_SURFACE) return

        try {
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)

            val m0 = texMatrix[0]
            val m1 = texMatrix[1]
            val m4 = texMatrix[4]
            val m5 = texMatrix[5]
            val stSwapsAxes = abs(m1) > abs(m0)
            val stHasRot180 = !stSwapsAxes && m0 < -0.5f
            val stMirrored = (m0 * m5 - m4 * m1) > 0f
            if (!matrixInitialized ||
                stSwapsAxes != lastStSwapsAxes ||
                stHasRot180 != lastStHasRot180 ||
                stMirrored != lastStMirrored
            ) {
                recomputeMvpMatrix(stSwapsAxes, stHasRot180, stMirrored)
                if (!loggedTexMatrix) {
                    loggedTexMatrix = true
                    Log.i(
                        tag,
                        "GL orient: cam=${camWidth}x${camHeight} enc=${encWidth}x${encHeight} " +
                            "sensor=${sensorOrientationDeg}° front=$isFront target=${targetRotDeg}° " +
                            "stSwaps=$stSwapsAxes stRot180=$stHasRot180 stMirror=$stMirrored " +
                            "m=[$m0, $m1, $m4, $m5]"
                    )
                }
            }

            // Guarantee strictly monotonic presentation timestamps (prevents encoder QP spikes & stutter)
            var ptsNs = st.timestamp - clockOffsetNs
            if (ptsNs <= 0L) ptsNs = System.nanoTime()
            if (ptsNs <= lastPresentationNs) ptsNs = lastPresentationNs + 1_000_000L
            lastPresentationNs = ptsNs

            GLES20.glViewport(0, 0, encWidth, encHeight)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glUseProgram(oesProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
            GLES20.glUniform1i(oesSamplerLoc, 0)
            GLES20.glUniformMatrix4fv(oesMvpLoc, 1, false, mvpMatrix, 0)
            GLES20.glUniformMatrix4fv(oesTexMatLoc, 1, false, texMatrix, 0)

            quadVertices.position(0)
            GLES20.glVertexAttribPointer(oesPosLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)
            GLES20.glEnableVertexAttribArray(oesPosLoc)
            quadVertices.position(2)
            GLES20.glVertexAttribPointer(oesTexLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)
            GLES20.glEnableVertexAttribArray(oesTexLoc)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            if (osdEnabled && osdRuntimeEnabled && osdProgram != 0 && osdTexId != 0) {
                maybeUpdateOsdTexture()
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                GLES20.glUseProgram(osdProgram)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, osdTexId)
                GLES20.glUniform1i(osdSamplerLoc, 0)

                osdVertices.position(0)
                GLES20.glVertexAttribPointer(osdPosLoc, 2, GLES20.GL_FLOAT, false, 16, osdVertices)
                GLES20.glEnableVertexAttribArray(osdPosLoc)
                osdVertices.position(2)
                GLES20.glVertexAttribPointer(osdTexLoc, 2, GLES20.GL_FLOAT, false, 16, osdVertices)
                GLES20.glEnableVertexAttribArray(osdTexLoc)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glDisable(GLES20.GL_BLEND)
            }

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            onFrameRendered(ptsNs)
        } catch (t: Throwable) {
            Log.w(tag, "GL draw error: ${t.message}")
        }
    }

    private fun maybeUpdateOsdTexture() {
        val nowSec = System.currentTimeMillis() / 1000L
        if (nowSec == osdLastSecond) return
        osdLastSecond = nowSec
        val bmp = osdBitmap ?: return
        val canvas = osdCanvas ?: return
        val paint = osdPaint ?: return
        val bg = osdBgPaint ?: return

        val tempC = tempProvider()
        val label = "${osdDateFmt.format(Date(nowSec * 1000L))}  CAM-01  ${String.format(Locale.US, "%.1fC", tempC)}"
        bmp.eraseColor(Color.TRANSPARENT)
        canvas.drawRect(0f, 2f, bmp.width.toFloat(), bmp.height - 2f, bg)
        canvas.drawText(label, 12f, 33f, paint)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, osdTexId)
        GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bmp)
    }

    private fun releaseInternal() {
        try {
            cameraSurfaceTexture?.setOnFrameAvailableListener(null)
            cameraInputSurface?.release()
            cameraInputSurface = null
            cameraSurfaceTexture?.release()
            cameraSurfaceTexture = null

            if (oesProgram != 0) { GLES20.glDeleteProgram(oesProgram); oesProgram = 0 }
            if (osdProgram != 0) { GLES20.glDeleteProgram(osdProgram); osdProgram = 0 }
            if (cameraTexId != 0) { GLES20.glDeleteTextures(1, intArrayOf(cameraTexId), 0); cameraTexId = 0 }
            if (osdTexId != 0) { GLES20.glDeleteTextures(1, intArrayOf(osdTexId), 0); osdTexId = 0 }
            osdBitmap?.recycle(); osdBitmap = null

            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
            eglConfig = null
        } catch (t: Throwable) {
            Log.w(tag, "GL release error: ${t.message}")
        }
    }

    private fun buildProgram(vertSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragSrc)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        check(linkStatus[0] == GLES20.GL_TRUE) { "Program link failed: ${GLES20.glGetProgramInfoLog(prog)}" }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { "Shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}" }
        return shader
    }

    /** Computes an undistorted top-left OSD quad in NDC for any output resolution/orientation. */
    private fun buildOsdVertices(outW: Int, outH: Int): FloatBuffer {
        val targetWFrac = if (outW >= outH) 0.56f else 0.90f
        val osdW = outW.coerceAtLeast(320) * targetWFrac
        val osdH = osdW * (OSD_HEIGHT.toFloat() / OSD_WIDTH.toFloat())
        val marginX = 0.03f
        val marginY = 0.03f
        val left = -1f + marginX
        val right = (left + (osdW / outW.coerceAtLeast(1)) * 2f).coerceAtMost(0.97f)
        val top = 1f - marginY
        val bottom = (top - (osdH / outH.coerceAtLeast(1)) * 2f).coerceAtLeast(0.50f)
        return createFloatBuffer(
            floatArrayOf(
                left,  bottom, 0f, 1f,
                right, bottom, 1f, 1f,
                left,  top,    0f, 0f,
                right, top,    1f, 0f
            )
        )
    }

    private fun createFloatBuffer(data: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(data); position(0) }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val OSD_WIDTH = 512
        private const val OSD_HEIGHT = 48
    }
}
