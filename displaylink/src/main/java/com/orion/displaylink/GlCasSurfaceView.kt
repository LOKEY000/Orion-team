package com.orion.displaylink

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Hardware-accelerated OpenGL ES 2.0 video view running single-pass AMD FidelityFX CAS
 * (Contrast Adaptive Sharpening) directly on the decoded MediaCodec OES texture.
 * Renders only when a fresh frame arrives (RENDERMODE_WHEN_DIRTY) so idle power/GPU cost is 0.
 */
class GlCasSurfaceView(
    context: Context,
    private val onSurfaceReady: (Surface?) -> Unit,
    private val onGlError: () -> Unit,
) : GLSurfaceView(context) {

    @Volatile
    var sharpMode: Int = MODE_CAS
        private set

    @Volatile
    private var streamW: Int = 1280

    @Volatile
    private var streamH: Int = 720

    private val mainHandler = Handler(Looper.getMainLooper())
    private val framePending = AtomicBoolean(false)
    private val rendererImpl = CasRenderer()

    @Volatile
    private var activeSurfaceTexture: SurfaceTexture? = null

    @Volatile
    private var activeSurface: Surface? = null

    init {
        setEGLContextClientVersion(2)
        preserveEGLContextOnPause = true
        setRenderer(rendererImpl)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun setSharpMode(mode: Int) {
        sharpMode = mode.coerceIn(MODE_OFF, MODE_PIXEL)
        requestRender()
    }

    fun setStreamSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            streamW = width
            streamH = height
        }
    }

    fun getDecoderSurface(): Surface? = activeSurface?.takeIf { it.isValid }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        releaseSurfaceObjects()
        super.surfaceDestroyed(holder)
    }

    private fun releaseSurfaceObjects() {
        val oldSurf = activeSurface
        val oldSt = activeSurfaceTexture
        activeSurface = null
        activeSurfaceTexture = null
        if (oldSurf != null) {
            mainHandler.post {
                onSurfaceReady(null)
                runCatching { oldSurf.release() }
            }
        }
        if (oldSt != null) {
            runCatching { oldSt.setOnFrameAvailableListener(null) }
            runCatching { oldSt.release() }
        }
    }

    private inner class CasRenderer : Renderer {
        private var program = 0
        private var texId = 0
        private var uTexMatrixLoc = -1
        private var uTexelSizeLoc = -1
        private var uSharpnessLoc = -1
        private var uModeLoc = -1
        private var aPosLoc = -1
        private var aTexLoc = -1
        private val texMatrix = FloatArray(16)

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

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            Matrix.setIdentityM(texMatrix, 0)
            val compiled = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            if (compiled == 0) {
                Log.w(TAG, "CAS shader compile failed, falling back to plain SurfaceView")
                mainHandler.post { onGlError() }
                return
            }
            program = compiled
            aPosLoc = GLES20.glGetAttribLocation(program, "aPosition")
            aTexLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
            uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
            uTexelSizeLoc = GLES20.glGetUniformLocation(program, "uTexelSize")
            uSharpnessLoc = GLES20.glGetUniformLocation(program, "uSharpness")
            uModeLoc = GLES20.glGetUniformLocation(program, "uMode")

            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            texId = ids[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            releaseSurfaceObjectsImmediate()
            val st = SurfaceTexture(texId).apply {
                setDefaultBufferSize(streamW.coerceAtLeast(16), streamH.coerceAtLeast(16))
                setOnFrameAvailableListener {
                    framePending.set(true)
                    requestRender()
                }
            }
            val surf = Surface(st)
            activeSurfaceTexture = st
            activeSurface = surf
            mainHandler.post {
                if (activeSurface === surf && surf.isValid) {
                    onSurfaceReady(surf)
                }
            }
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            GLES20.glViewport(0, 0, width.coerceAtLeast(1), height.coerceAtLeast(1))
        }

        override fun onDrawFrame(gl: GL10?) {
            if (program == 0 || texId == 0) {
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                return
            }
            val st = activeSurfaceTexture ?: return
            if (framePending.compareAndSet(true, false)) {
                runCatching {
                    st.updateTexImage()
                    st.getTransformMatrix(texMatrix)
                }
            }

            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)

            val mode = sharpMode
            val sharpness = if (mode >= MODE_ULTRA) 0.96f else 0.62f
            GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
            GLES20.glUniform2f(uTexelSizeLoc, 1f / streamW.coerceAtLeast(16), 1f / streamH.coerceAtLeast(16))
            GLES20.glUniform1f(uSharpnessLoc, sharpness)
            GLES20.glUniform1f(uModeLoc, mode.toFloat())

            quadVertices.position(0)
            GLES20.glEnableVertexAttribArray(aPosLoc)
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)

            quadVertices.position(2)
            GLES20.glEnableVertexAttribArray(aTexLoc)
            GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, quadVertices)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glDisableVertexAttribArray(aPosLoc)
            GLES20.glDisableVertexAttribArray(aTexLoc)
        }

        private fun releaseSurfaceObjectsImmediate() {
            val oldSurf = activeSurface
            val oldSt = activeSurfaceTexture
            activeSurface = null
            activeSurfaceTexture = null
            runCatching { oldSurf?.release() }
            runCatching { oldSt?.setOnFrameAvailableListener(null) }
            runCatching { oldSt?.release() }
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
        private const val TAG = "DLCasSurface"
        const val MODE_OFF = 0
        const val MODE_CAS = 1
        const val MODE_ULTRA = 2
        const val MODE_PIXEL = 3

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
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
            uniform samplerExternalOES sTexture;
            uniform vec2 uTexelSize;
            uniform float uSharpness;
            uniform float uMode;

            void main() {
                vec3 e = texture2D(sTexture, vTexCoord).rgb;
                if (uMode < 0.5) {
                    gl_FragColor = vec4(e, 1.0);
                    return;
                }
                if (uMode > 2.5) {
                    vec2 res = vec2(1.0) / max(uTexelSize, vec2(0.0001));
                    vec2 p = vTexCoord * res + vec2(0.5);
                    vec2 fl = floor(p);
                    vec2 fr = p - fl;
                    vec2 f3 = fr * fr * (3.0 - 2.0 * fr);
                    vec2 warped = clamp((fl + mix(fr, f3, 0.85) - vec2(0.5)) * uTexelSize, 0.0, 1.0);
                    vec3 crisp = texture2D(sTexture, warped).rgb;
                    vec3 nb = (
                        texture2D(sTexture, clamp(warped - vec2(uTexelSize.x, 0.0), 0.0, 1.0)).rgb +
                        texture2D(sTexture, clamp(warped + vec2(uTexelSize.x, 0.0), 0.0, 1.0)).rgb +
                        texture2D(sTexture, clamp(warped - vec2(0.0, uTexelSize.y), 0.0, 1.0)).rgb +
                        texture2D(sTexture, clamp(warped + vec2(0.0, uTexelSize.y), 0.0, 1.0)).rgb
                    ) * 0.25;
                    gl_FragColor = vec4(clamp(crisp + (crisp - nb) * 0.35, 0.0, 1.0), 1.0);
                    return;
                }
                vec2 dx = vec2(uTexelSize.x, 0.0);
                vec2 dy = vec2(0.0, uTexelSize.y);
                vec3 b = texture2D(sTexture, clamp(vTexCoord - dy, 0.0, 1.0)).rgb;
                vec3 h = texture2D(sTexture, clamp(vTexCoord + dy, 0.0, 1.0)).rgb;
                vec3 d = texture2D(sTexture, clamp(vTexCoord - dx, 0.0, 1.0)).rgb;
                vec3 f = texture2D(sTexture, clamp(vTexCoord + dx, 0.0, 1.0)).rgb;

                vec3 mn = min(min(min(d, e), min(f, b)), h);
                vec3 mx = max(max(max(d, e), max(f, b)), h);

                if (uMode > 1.5) {
                    vec3 a = texture2D(sTexture, clamp(vTexCoord - dx - dy, 0.0, 1.0)).rgb;
                    vec3 c = texture2D(sTexture, clamp(vTexCoord + dx - dy, 0.0, 1.0)).rgb;
                    vec3 g = texture2D(sTexture, clamp(vTexCoord - dx + dy, 0.0, 1.0)).rgb;
                    vec3 i = texture2D(sTexture, clamp(vTexCoord + dx + dy, 0.0, 1.0)).rgb;
                    mn = (mn + min(mn, min(min(a, c), min(g, i)))) * 0.5;
                    mx = (mx + max(mx, max(max(a, c), max(g, i)))) * 0.5;
                }

                vec3 amp = clamp(min(mn, 2.0 - mx) / max(mx, vec3(0.0001)), 0.0, 1.0);
                amp = sqrt(amp);
                float peak = -1.0 / mix(8.0, 5.0, clamp(uSharpness, 0.0, 1.0));
                vec3 w = amp * peak;
                vec3 rcpW = 1.0 / (1.0 + 4.0 * w);
                vec3 casOut = clamp((b * w + d * w + f * w + h * w + e) * rcpW, 0.0, 1.0);
                gl_FragColor = vec4(casOut, 1.0);
            }
        """
    }
}
