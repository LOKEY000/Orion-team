package com.orion.displaylink

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.TextureView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Clean TextureView + EGL14 OpenGL ES 2.0 video scaler supporting:
 * - CAS (AMD FidelityFX Contrast Adaptive Sharpening)
 * - FSR1 (Single-pass Directional EASU + RCAS spatial upscaler)
 * - NIS (NVIDIA-style directional edge interpolation + high-pass sharpen)
 * - Pixel (Hermite sub-pixel crisp scaler for 2D/cel games)
 * - Off (Handled by plain SurfaceView for zero shader overhead)
 *
 * Unlike stacking a second GLSurfaceView over SurfaceView, TextureView composites cleanly in the
 * normal View hierarchy without SurfaceFlinger Z-order hole conflicts.
 */
class CasTextureView(
    context: Context,
    private val onSurfaceReady: (Surface?) -> Unit,
    private val onGlError: () -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener {

    @Volatile
    var sharpMode: Int = MODE_CAS
        private set

    @Volatile
    var colorMode: Int = COLOR_OFF
        private set

    @Volatile
    private var streamW: Int = 1280

    @Volatile
    private var streamH: Int = 720

    @Volatile
    private var viewW: Int = 1280

    @Volatile
    private var viewH: Int = 720

    private val mainHandler = Handler(Looper.getMainLooper())
    private val renderLock = Any()
    private val frameAvailable = AtomicBoolean(false)
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var texId = 0
    private var aPosLoc = -1
    private var aTexLoc = -1
    private var uTexLoc = -1
    private var uTexMatrixLoc = -1
    private var uTexelSizeLoc = -1
    private var uModeLoc = -1
    private var uColorOnLoc = -1
    private var uGradeALoc = -1
    private var uGradeBLoc = -1
    private var uGradeTintLoc = -1
    private var uGradeShadowLoc = -1
    private var uGradeLightLoc = -1
    private var uGradeRowsLoc = -1
    private val texMatrix = FloatArray(16)

    @Volatile
    private var codecSurfaceTexture: SurfaceTexture? = null

    @Volatile
    private var codecSurface: Surface? = null

    @Volatile
    private var destroyed = false

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                    1f, -1f, 1f, 0f,
                    -1f, 1f, 0f, 1f,
                    1f, 1f, 1f, 1f,
                ),
            )
            position(0)
        }

    init {
        isOpaque = true
        surfaceTextureListener = this
    }

    fun setSharpMode(mode: Int) {
        sharpMode = mode.coerceIn(MODE_OFF, MODE_PIXEL)
        requestFrameRender()
    }

    fun setColorMode(mode: Int) {
        colorMode = mode.coerceIn(COLOR_OFF, COLOR_COUNT - 1)
        requestFrameRender()
    }

    fun setStreamSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            streamW = width
            streamH = height
            requestFrameRender()
        }
    }

    fun getDecoderSurface(): Surface? = codecSurface?.takeIf { it.isValid }

    fun requestFrameRender() {
        val h = glHandler ?: return
        h.post {
            synchronized(renderLock) {
                drawFrameLocked(forceDraw = true)
            }
        }
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        destroyed = false
        viewW = width.coerceAtLeast(1)
        viewH = height.coerceAtLeast(1)
        startGlThread(surface)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        viewW = width.coerceAtLeast(1)
        viewH = height.coerceAtLeast(1)
        glHandler?.post {
            synchronized(renderLock) {
                if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                    GLES20.glViewport(0, 0, viewW, viewH)
                    drawFrameLocked(forceDraw = true)
                }
            }
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        destroyed = true
        val surfToNotify = codecSurface
        codecSurface = null
        onSurfaceReady(null)
        stopGlThread(surfToNotify)
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    private fun startGlThread(windowSt: SurfaceTexture) {
        stopGlThread(codecSurface)
        val thread = HandlerThread("DL-CasEGL").apply { start() }
        val handler = Handler(thread.looper)
        glThread = thread
        glHandler = handler

        handler.post {
            synchronized(renderLock) {
                if (destroyed) return@synchronized
                if (!initEglAndShaderLocked(windowSt, handler)) {
                    releaseGlLocked()
                    mainHandler.post { onGlError() }
                }
            }
        }
    }

    private fun stopGlThread(pendingSurf: Surface?) {
        val thread = glThread
        val handler = glHandler
        glThread = null
        glHandler = null
        if (handler != null) {
            val done = Object()
            var finished = false
            handler.post {
                synchronized(renderLock) {
                    runCatching { pendingSurf?.release() }
                    releaseGlLocked()
                    synchronized(done) {
                        finished = true
                        done.notifyAll()
                    }
                }
            }
            synchronized(done) {
                val deadline = System.currentTimeMillis() + 350L
                while (!finished && System.currentTimeMillis() < deadline) {
                    runCatching { done.wait(100L) }
                }
            }
        } else {
            runCatching { pendingSurf?.release() }
        }
        runCatching { thread?.quitSafely() }
    }

    private fun initEglAndShaderLocked(windowSt: SurfaceTexture, glLooperHandler: Handler): Boolean {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return false
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return false

        val candidates = arrayOf(
            intArrayOf(
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE,
            ),
            intArrayOf(
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_NONE,
            ),
            intArrayOf(
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE,
            ),
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numCfg = IntArray(1)
        var chosen: EGLConfig? = null
        for (cfgAttribs in candidates) {
            if (EGL14.eglChooseConfig(display, cfgAttribs, 0, configs, 0, 1, numCfg, 0) && numCfg[0] > 0 && configs[0] != null) {
                chosen = configs[0]
                break
            }
        }
        val cfg = chosen ?: return false

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        val ctx = EGL14.eglCreateContext(display, cfg, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) return false

        val winAttribs = intArrayOf(EGL14.EGL_NONE)
        val winSurf = EGL14.eglCreateWindowSurface(display, cfg, windowSt, winAttribs, 0)
        if (winSurf == null || winSurf == EGL14.EGL_NO_SURFACE) return false

        if (!EGL14.eglMakeCurrent(display, winSurf, winSurf, ctx)) return false

        eglDisplay = display
        eglContext = ctx
        eglSurface = winSurf

        val compiled = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (compiled == 0) return false
        program = compiled
        aPosLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexLoc = GLES20.glGetUniformLocation(program, "sTexture")
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uTexelSizeLoc = GLES20.glGetUniformLocation(program, "uTexelSize")
        uModeLoc = GLES20.glGetUniformLocation(program, "uMode")
        uColorOnLoc = GLES20.glGetUniformLocation(program, "uColorOn")
        uGradeALoc = GLES20.glGetUniformLocation(program, "uGradeA")
        uGradeBLoc = GLES20.glGetUniformLocation(program, "uGradeB")
        uGradeTintLoc = GLES20.glGetUniformLocation(program, "uGradeTint")
        uGradeShadowLoc = GLES20.glGetUniformLocation(program, "uGradeShadow")
        uGradeLightLoc = GLES20.glGetUniformLocation(program, "uGradeLight")
        uGradeRowsLoc = GLES20.glGetUniformLocation(program, "uGradeRows")

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        texId = ids[0]
        if (texId == 0) return false

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        Matrix.setIdentityM(texMatrix, 0)
        GLES20.glViewport(0, 0, viewW, viewH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        EGL14.eglSwapBuffers(display, winSurf)

        val st = SurfaceTexture(texId).apply {
            setDefaultBufferSize(streamW.coerceAtLeast(16), streamH.coerceAtLeast(16))
            setOnFrameAvailableListener(
                {
                    frameAvailable.set(true)
                    glHandler?.post {
                        synchronized(renderLock) {
                            drawFrameLocked(forceDraw = false)
                        }
                    }
                },
                glLooperHandler,
            )
        }
        val decSurface = Surface(st)
        codecSurfaceTexture = st
        codecSurface = decSurface

        mainHandler.post {
            if (!destroyed && codecSurface === decSurface && decSurface.isValid) {
                onSurfaceReady(decSurface)
            }
        }
        return true
    }

    private fun drawFrameLocked(forceDraw: Boolean) {
        if (destroyed || program == 0 || texId == 0) return
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) return
        val st = codecSurfaceTexture ?: return

        val hasNew = frameAvailable.compareAndSet(true, false)
        if (!hasNew && !forceDraw) return

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return
        if (hasNew) {
            runCatching {
                st.updateTexImage()
                st.getTransformMatrix(texMatrix)
            }
        }

        GLES20.glViewport(0, 0, viewW, viewH)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(uTexLoc, 0)

        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
        GLES20.glUniform2f(uTexelSizeLoc, 1f / streamW.coerceAtLeast(16), 1f / streamH.coerceAtLeast(16))
        GLES20.glUniform1f(uModeLoc, sharpMode.toFloat())

        val cMode = colorMode
        GLES20.glUniform1f(uColorOnLoc, if (cMode > 0) 1f else 0f)
        if (cMode > 0) {
            val p = colorPresetFor(cMode)
            val whiteSpan = (p.white - p.black).coerceAtLeast(0.05f)
            GLES20.glUniform4f(uGradeALoc, p.black, 1f / whiteSpan, p.contrast, p.saturation)
            GLES20.glUniform4f(uGradeBLoc, p.vibrance, p.lift, p.vignette, p.scanlines)
            GLES20.glUniform3f(uGradeTintLoc, p.tintR, p.tintG, p.tintB)
            GLES20.glUniform3f(uGradeShadowLoc, p.shadowR, p.shadowG, p.shadowB)
            GLES20.glUniform3f(uGradeLightLoc, p.lightR, p.lightG, p.lightB)
            GLES20.glUniform1f(uGradeRowsLoc, viewH.coerceAtLeast(16).toFloat() * 0.5f)
        }

        quadVertices.position(0)
        GLES20.glEnableVertexAttribArray(aPosLoc)
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)

        quadVertices.position(2)
        GLES20.glEnableVertexAttribArray(aTexLoc)
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPosLoc)
        GLES20.glDisableVertexAttribArray(aTexLoc)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    private fun releaseGlLocked() {
        val st = codecSurfaceTexture
        codecSurfaceTexture = null
        if (st != null) {
            runCatching { st.setOnFrameAvailableListener(null) }
            runCatching { st.release() }
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
            if (texId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
                texId = 0
            }
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                eglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        if (vs == 0 || fs == 0) {
            if (vs != 0) GLES20.glDeleteShader(vs)
            if (fs != 0) GLES20.glDeleteShader(fs)
            return 0
        }
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linked, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (linked[0] == 0) {
            Log.w(TAG, "Program link error: ${GLES20.glGetProgramInfoLog(prog)}")
            GLES20.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) return 0
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            Log.w(TAG, "Shader compile error: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    companion object {
        private const val TAG = "DLCasTexture"
        const val MODE_OFF = 0
        const val MODE_CAS = 1
        const val MODE_FSR1 = 2
        const val MODE_NIS = 3
        const val MODE_PIXEL = 4

        const val COLOR_OFF = 0
        const val COLOR_VIVID = 1
        const val COLOR_PUNCHY = 2
        const val COLOR_BRIGHT = 3
        const val COLOR_CINEMA = 4
        const val COLOR_WARM = 5
        const val COLOR_COOL = 6
        const val COLOR_RETRO = 7
        const val COLOR_COUNT = 8

        data class ColorPreset(
            val label: String,
            val black: Float = 0f,
            val white: Float = 1f,
            val contrast: Float = 1f,
            val saturation: Float = 1f,
            val vibrance: Float = 0f,
            val lift: Float = 0f,
            val vignette: Float = 0f,
            val scanlines: Float = 0f,
            val tintR: Float = 1f,
            val tintG: Float = 1f,
            val tintB: Float = 1f,
            val shadowR: Float = 0f,
            val shadowG: Float = 0f,
            val shadowB: Float = 0f,
            val lightR: Float = 0f,
            val lightG: Float = 0f,
            val lightB: Float = 0f,
        )

        private val PRESETS = listOf(
            ColorPreset("Color: Off"),
            ColorPreset("Color: Vivid", contrast = 1.07f, saturation = 1.28f, vibrance = 0.36f),
            ColorPreset("Color: Punchy", black = 0.015f, white = 0.985f, contrast = 1.24f, saturation = 1.14f),
            ColorPreset("Color: Bright", saturation = 1.10f, lift = 0.14f, vibrance = 0.18f),
            ColorPreset("Color: Cinema", black = 0.025f, contrast = 1.08f, saturation = 0.94f, vignette = 0.12f, shadowB = 0.04f, shadowG = 0.02f, lightR = 0.05f, lightG = 0.02f, lightB = -0.02f),
            ColorPreset("Color: Warm", saturation = 1.05f, tintR = 1.07f, tintG = 1.0f, tintB = 0.89f),
            ColorPreset("Color: Cool", saturation = 1.04f, tintR = 0.91f, tintG = 1.0f, tintB = 1.09f),
            ColorPreset("Color: Retro", contrast = 1.06f, saturation = 1.14f, vignette = 0.18f, scanlines = 0.18f),
        )

        fun colorPresetFor(mode: Int): ColorPreset = PRESETS.getOrElse(mode) { PRESETS[0] }

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            varying vec2 vNormUv;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
                vNormUv = aTexCoord;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vTexCoord;
            varying vec2 vNormUv;
            uniform samplerExternalOES sTexture;
            uniform vec2 uTexelSize;
            uniform float uMode;
            uniform float uColorOn;
            uniform vec4 uGradeA;
            uniform vec4 uGradeB;
            uniform vec3 uGradeTint;
            uniform vec3 uGradeShadow;
            uniform vec3 uGradeLight;
            uniform float uGradeRows;

            float luma(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            vec3 texClamp(vec2 uv) {
                return texture2D(sTexture, clamp(uv, 0.0, 1.0)).rgb;
            }

            vec3 applyCas(vec3 e, vec3 b, vec3 d, vec3 f, vec3 h, float sharp, vec3 mn, vec3 mx) {
                vec3 amp = clamp(min(mn, 2.0 - mx) / max(mx, vec3(0.001)), 0.0, 1.0);
                amp = sqrt(amp);
                float peak = -1.0 / mix(8.0, 5.0, clamp(sharp, 0.0, 1.0));
                vec3 w = amp * peak;
                vec3 rcpW = 1.0 / max(1.0 + 4.0 * w, vec3(0.001));
                return clamp((b * w + d * w + f * w + h * w + e) * rcpW, 0.0, 1.0);
            }

            vec3 gradeColor(vec3 c, vec2 uv) {
                if (uColorOn < 0.5) return c;
                c = clamp((c - uGradeA.x) * uGradeA.y, 0.0, 1.0);
                float y = dot(c, vec3(0.2126, 0.7152, 0.0722));
                float chroma = max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b));
                c = y + (c - y) * (uGradeA.w + uGradeB.x * (1.0 - chroma));
                c = (c - 0.5) * uGradeA.z + 0.5;
                c *= uGradeTint;
                y = dot(c, vec3(0.2126, 0.7152, 0.0722));
                float dark = 1.0 - y;
                c += uGradeShadow * (dark * dark) + uGradeLight * (y * y);
                vec3 up = 1.0 - clamp(c, 0.0, 1.0);
                c += uGradeB.y * (up * up);
                if (uGradeB.z + uGradeB.w > 0.001) {
                    vec2 p = uv * 2.0 - 1.0;
                    c *= 1.0 - uGradeB.z * dot(p, p);
                    c *= 1.0 - uGradeB.w * abs(fract(uv.y * uGradeRows) - 0.5) * 2.0;
                }
                return clamp(c, 0.0, 1.0);
            }

            void main() {
                vec2 dx = vec2(uTexelSize.x, 0.0);
                vec2 dy = vec2(0.0, uTexelSize.y);
                vec3 e = texClamp(vTexCoord);
                vec3 scaled = e;

                if (uMode < 0.5) {
                    scaled = e;
                } else if (uMode > 3.5) {
                    // 4: Pixel (Hermite crisp sub-pixel upscaling)
                    vec2 res = vec2(1.0) / max(uTexelSize, vec2(0.0002));
                    vec2 p = vTexCoord * res + vec2(0.5);
                    vec2 fl = floor(p);
                    vec2 fr = p - fl;
                    vec2 f3 = fr * fr * (3.0 - 2.0 * fr);
                    vec2 warped = clamp((fl + mix(fr, f3, 0.88) - vec2(0.5)) * uTexelSize, 0.0, 1.0);
                    vec3 crisp = texClamp(warped);
                    vec3 nb = (texClamp(warped - dx) + texClamp(warped + dx) + texClamp(warped - dy) + texClamp(warped + dy)) * 0.25;
                    scaled = clamp(crisp + (crisp - nb) * 0.35, 0.0, 1.0);
                } else {
                    vec3 b = texClamp(vTexCoord - dy);
                    vec3 h = texClamp(vTexCoord + dy);
                    vec3 d = texClamp(vTexCoord - dx);
                    vec3 f = texClamp(vTexCoord + dx);
                    vec3 mn = min(min(min(d, e), min(f, b)), h);
                    vec3 mx = max(max(max(d, e), max(f, b)), h);

                    if (uMode < 1.5) {
                        // 1: AMD CAS (fast default)
                        scaled = applyCas(e, b, d, f, h, 0.65, mn, mx);
                    } else {
                        vec3 a = texClamp(vTexCoord - dx - dy);
                        vec3 c = texClamp(vTexCoord + dx - dy);
                        vec3 g = texClamp(vTexCoord - dx + dy);
                        vec3 i = texClamp(vTexCoord + dx + dy);
                        vec3 mnAll = min(mn, min(min(a, c), min(g, i)));
                        vec3 mxAll = max(mx, max(max(a, c), max(g, i)));

                        if (uMode < 2.5) {
                            // 2: AMD FSR 1.0 style (Directional EASU + RCAS)
                            float gx = luma(f) - luma(d) + 0.5 * (luma(c) - luma(a) + luma(i) - luma(g));
                            float gy = luma(h) - luma(b) + 0.5 * (luma(g) - luma(a) + luma(i) - luma(c));
                            float len = sqrt(gx * gx + gy * gy);
                            float edgeWeight = clamp(len * 2.2, 0.0, 1.0);
                            vec2 tangent = (len > 0.002) ? (vec2(-gy, gx) / len) : vec2(1.0, 0.0);
                            vec3 t1 = texClamp(vTexCoord - tangent * uTexelSize * 0.45);
                            vec3 t2 = texClamp(vTexCoord + tangent * uTexelSize * 0.45);
                            vec3 easu = mix(e, clamp(0.60 * e + 0.20 * (t1 + t2), mnAll, mxAll), edgeWeight * 0.85);
                            vec3 rcas = applyCas(easu, b, d, f, h, 0.88, (mn + mnAll) * 0.5, (mx + mxAll) * 0.5);
                            scaled = clamp(rcas, mnAll, mxAll);
                        } else {
                            // 3: NVIDIA NIS style (Directional 4-angle sharpen)
                            float lE = luma(e);
                            float hResp = abs(luma(d) - lE) + abs(luma(f) - lE);
                            float vResp = abs(luma(b) - lE) + abs(luma(h) - lE);
                            float d1Resp = abs(luma(a) - lE) + abs(luma(i) - lE);
                            float d2Resp = abs(luma(c) - lE) + abs(luma(g) - lE);
                            float wH = 1.0 / max(0.02 + hResp * 6.0, 0.001);
                            float wV = 1.0 / max(0.02 + vResp * 6.0, 0.001);
                            float wD1 = 0.7 / max(0.02 + d1Resp * 6.0, 0.001);
                            float wD2 = 0.7 / max(0.02 + d2Resp * 6.0, 0.001);
                            vec3 smoothDir = (
                                (d + f) * (0.5 * wH) +
                                (b + h) * (0.5 * wV) +
                                (a + i) * (0.5 * wD1) +
                                (c + g) * (0.5 * wD2)
                            ) / max(wH + wV + wD1 + wD2, 0.001);
                            vec3 edgeDetail = e - smoothDir;
                            scaled = clamp(e + edgeDetail * 0.72, mnAll * 0.96, min(vec3(1.0), mxAll * 1.04));
                        }
                    }
                }
                gl_FragColor = vec4(gradeColor(scaled, vNormUv), 1.0);
            }
        """
    }
}
