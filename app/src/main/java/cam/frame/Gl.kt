package cam.frame

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class Lut(val name: String, val size: Int, val rgb: ByteArray)

/**
 * Camera frames go through this class: camera -> OpenGL (colour correction + 3D LUT) -> preview
 * surface and encoder surface, so the look is identical on screen and in the RTSP stream.
 */
class Gl(val cam: Camera) {
    private val thread = HandlerThread("look-gl").apply { start() }
    private val h = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var camTex = 0
    private var lutTex = 0
    private var input: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private val texMatrix = FloatArray(16)
    private val flipY =
        floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 1f)
    private var logged = false
    private var ready = false

    @Volatile private var wanted: Lut? = null
    @Volatile private var uploadNeeded = false
    private var lutSize = 0

    private val quad: FloatBuffer =
        ByteBuffer.allocateDirect(16 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(
                    floatArrayOf(
                        -1f, -1f, 0f, 0f,
                        1f, -1f, 1f, 0f,
                        -1f, 1f, 0f, 1f,
                        1f, 1f, 1f, 1f,
                    )
                )
                position(0)
            }

    private var aPos = 0
    private var aTex = 0
    private var uTex = 0
    private var uCam = 0
    private var uLut = 0
    private var uExp = 0
    private var uCon = 0
    private var uSat = 0
    private var uGam = 0
    private var uTT = 0
    private var uMix = 0
    private var uSize = 0

    fun setLut(lut: Lut?) {
        wanted = lut
        uploadNeeded = true
    }

    /** Returns the Surface the camera should write to, or null if the GL engine failed. */
    fun prepare(w: Int, hgt: Int, preview: Surface?, encoder: Surface?): Surface? {
        val latch = CountDownLatch(1)
        var result: Surface? = null
        h.post {
            result =
                runCatching { setup(w, hgt, preview, encoder) }
                    .onFailure { Log.e("FrameLink", "GL setup failed", it) }
                    .getOrNull()
            latch.countDown()
        }
        latch.await(4, TimeUnit.SECONDS)
        return result
    }

    /** Stop drawing and drop all surfaces (called when the camera closes). */
    fun detach() {
        h.post {
            runCatching {
                input?.setOnFrameAvailableListener(null)
                destroyTargets()
                input?.release()
                input = null
                inputSurface?.release()
                inputSurface = null
            }
        }
    }

    private fun destroyTargets() {
        if (display == EGL14.EGL_NO_DISPLAY) return
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        if (previewEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, previewEgl)
        if (encoderEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encoderEgl)
        previewEgl = EGL14.EGL_NO_SURFACE
        encoderEgl = EGL14.EGL_NO_SURFACE
    }

    private fun setup(w: Int, hgt: Int, preview: Surface?, encoder: Surface?): Surface {
        if (display == EGL14.EGL_NO_DISPLAY) initEgl()
        input?.setOnFrameAvailableListener(null)
        destroyTargets()
        if (preview != null)
            previewEgl =
                EGL14.eglCreateWindowSurface(
                    display,
                    config,
                    preview,
                    intArrayOf(EGL14.EGL_NONE),
                    0,
                )
        if (encoder != null)
            encoderEgl =
                EGL14.eglCreateWindowSurface(
                    display,
                    config,
                    encoder,
                    intArrayOf(EGL14.EGL_NONE),
                    0,
                )
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        if (program == 0) initGl()
        input?.release()
        inputSurface?.release()
        val st = SurfaceTexture(camTex)
        st.setDefaultBufferSize(w, hgt)
        st.setOnFrameAvailableListener({ drawFrame() }, h)
        input = st
        val surface = Surface(st)
        inputSurface = surface
        ready = true
        logged = false
        return surface
    }

    private fun initEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "EGL init failed" }
        val attribs =
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE,
            )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0)
        check(count[0] > 0) { "No EGL config" }
        config = configs[0]
        context =
            EGL14.eglCreateContext(
                display,
                config,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE),
                0,
            )
        check(context != EGL14.EGL_NO_CONTEXT) { "No GLES3 context" }
        pbuffer =
            EGL14.eglCreatePbufferSurface(
                display,
                config,
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
                0,
            )
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(s)
            GLES20.glDeleteShader(s)
            error("Shader error: $log")
        }
        return s
    }

    private fun initGl() {
        val vs =
            compile(
                GLES20.GL_VERTEX_SHADER,
                """#version 300 es
in vec4 aPos;
in vec2 aTex;
uniform mat4 uTex;
out vec2 vTex;
void main() {
    gl_Position = aPos;
    vTex = (uTex * vec4(aTex, 0.0, 1.0)).xy;
}
""",
            )
        val fs =
            compile(
                GLES20.GL_FRAGMENT_SHADER,
                """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
precision highp sampler3D;
uniform samplerExternalOES uCam;
uniform sampler3D uLut;
uniform float uExp;
uniform float uCon;
uniform float uSat;
uniform float uGam;
uniform vec2 uTT;
uniform float uMix;
uniform float uSize;
in vec2 vTex;
out vec4 o;
void main() {
    vec3 c = texture(uCam, vTex).rgb;
    c *= vec3(1.0 + 0.25 * uTT.x + 0.10 * uTT.y, 1.0 - 0.20 * uTT.y, 1.0 - 0.25 * uTT.x + 0.10 * uTT.y);
    c *= exp2(uExp);
    c = (c - 0.5) * uCon + 0.5;
    float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
    c = mix(vec3(l), c, uSat);
    c = pow(clamp(c, 0.0, 1.0), vec3(1.0 / uGam));
    if (uSize > 1.0) {
        vec3 p = (c * (uSize - 1.0) + 0.5) / uSize;
        c = mix(c, texture(uLut, p).rgb, uMix);
    }
    o = vec4(clamp(c, 0.0, 1.0), 1.0);
}
""",
            )
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) error("Link error: " + GLES20.glGetProgramInfoLog(program))
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uTex = GLES20.glGetUniformLocation(program, "uTex")
        uCam = GLES20.glGetUniformLocation(program, "uCam")
        uLut = GLES20.glGetUniformLocation(program, "uLut")
        uExp = GLES20.glGetUniformLocation(program, "uExp")
        uCon = GLES20.glGetUniformLocation(program, "uCon")
        uSat = GLES20.glGetUniformLocation(program, "uSat")
        uGam = GLES20.glGetUniformLocation(program, "uGam")
        uTT = GLES20.glGetUniformLocation(program, "uTT")
        uMix = GLES20.glGetUniformLocation(program, "uMix")
        uSize = GLES20.glGetUniformLocation(program, "uSize")

        val ids = IntArray(2)
        GLES20.glGenTextures(2, ids, 0)
        camTex = ids[0]
        lutTex = ids[1]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
        for (p in
            intArrayOf(
                GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_TEXTURE_WRAP_T,
                GLES30.GL_TEXTURE_WRAP_R,
            )) GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, p, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGB8,
            1,
            1,
            1,
            0,
            GLES20.GL_RGB,
            GLES20.GL_UNSIGNED_BYTE,
            ByteBuffer.allocateDirect(3),
        )
    }

    private fun uploadLut() {
        uploadNeeded = false
        val lut = wanted
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
        if (lut == null) {
            lutSize = 0
            return
        }
        val buffer = ByteBuffer.allocateDirect(lut.rgb.size).order(ByteOrder.nativeOrder())
        buffer.put(lut.rgb)
        buffer.position(0)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGB8,
            lut.size,
            lut.size,
            lut.size,
            0,
            GLES20.GL_RGB,
            GLES20.GL_UNSIGNED_BYTE,
            buffer,
        )
        lutSize = lut.size
    }

    private fun drawFrame() {
        val st = input ?: return
        if (!ready || display == EGL14.EGL_NO_DISPLAY) return
        runCatching {
                EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
                st.updateTexImage()
                st.getTransformMatrix(texMatrix)
                if (!logged) {
                    logged = true
                    Log.i("FrameLink", "camera texMatrix=" + texMatrix.joinToString(","))
                }
                // Use the raw sensor orientation (only flip Y), exactly like the camera did when it
                // wrote straight to the encoder; the preview view rotates it for display itself.
                System.arraycopy(flipY, 0, texMatrix, 0, 16)
                val stamp = st.timestamp
                if (uploadNeeded) uploadLut()
                if (encoderEgl != EGL14.EGL_NO_SURFACE) {
                    if (!render(encoderEgl, stamp)) encoderEgl = EGL14.EGL_NO_SURFACE
                }
                if (previewEgl != EGL14.EGL_NO_SURFACE) {
                    if (!render(previewEgl, -1L)) previewEgl = EGL14.EGL_NO_SURFACE
                }
            }
            .onFailure { Log.e("FrameLink", "GL draw failed", it) }
    }

    private fun render(surface: EGLSurface, stamp: Long): Boolean {
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return false
        val size = IntArray(1)
        EGL14.eglQuerySurface(display, surface, EGL14.EGL_WIDTH, size, 0)
        val width = size[0]
        EGL14.eglQuerySurface(display, surface, EGL14.EGL_HEIGHT, size, 0)
        val height = size[0]
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
        GLES20.glUniform1i(uCam, 0)
        GLES20.glUniform1i(uLut, 1)
        GLES20.glUniformMatrix4fv(uTex, 1, false, texMatrix, 0)
        GLES20.glUniform1f(uExp, cam.exposure)
        GLES20.glUniform1f(uCon, cam.contrast)
        GLES20.glUniform1f(uSat, cam.saturation)
        GLES20.glUniform1f(uGam, cam.gamma.coerceAtLeast(0.1f))
        GLES20.glUniform2f(uTT, cam.temp, cam.tint)
        GLES20.glUniform1f(uMix, cam.lutMix)
        GLES20.glUniform1f(uSize, lutSize.toFloat())
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glEnableVertexAttribArray(aTex)
        quad.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        quad.position(2)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (stamp >= 0) EGLExt.eglPresentationTimeANDROID(display, surface, stamp)
        else EGL14.eglSwapInterval(display, 0)
        return EGL14.eglSwapBuffers(display, surface)
    }
}

object Luts {
    val presets = listOf("Warm film", "Teal & orange", "Cool", "Faded", "Punchy", "Black & white")

    private fun curve(x: Float) = x * x * (3f - 2f * x)

    private fun luma(r: Float, g: Float, b: Float) = 0.2126f * r + 0.7152f * g + 0.0722f * b

    private fun contrast(c: FloatArray, amount: Float): FloatArray =
        FloatArray(3) { c[it] + (curve(c[it].coerceIn(0f, 1f)) - c[it]) * amount }

    private fun look(name: String, r: Float, g: Float, b: Float): FloatArray {
        val l = luma(r, g, b)
        return when (name) {
            "Warm film" -> contrast(floatArrayOf(r * 1.05f + 0.01f, g, b * 0.9f), 0.25f)
            "Teal & orange" -> {
                val shadow = (1f - l) * (1f - l) * 0.5f
                val high = l * l * 0.5f
                val teal = floatArrayOf(0.0f, 0.55f, 0.6f)
                val orange = floatArrayOf(1.0f, 0.62f, 0.35f)
                val c = floatArrayOf(r, g, b)
                contrast(
                    FloatArray(3) {
                        c[it] + shadow * (teal[it] - c[it]) * 0.5f + high * (orange[it] - c[it]) * 0.5f
                    },
                    0.3f,
                )
            }
            "Cool" -> floatArrayOf(r * 0.93f, g * 0.99f, b * 1.08f)
            "Faded" -> {
                val c = floatArrayOf(r * 0.85f + 0.08f, g * 0.85f + 0.08f, b * 0.85f + 0.08f)
                val fl = luma(c[0], c[1], c[2])
                FloatArray(3) { fl + (c[it] - fl) * 0.85f }
            }
            "Punchy" ->
                contrast(
                    floatArrayOf(l + (r - l) * 1.25f, l + (g - l) * 1.25f, l + (b - l) * 1.25f),
                    0.5f,
                )
            "Black & white" -> contrast(floatArrayOf(l, l, l), 0.3f)
            else -> floatArrayOf(r, g, b)
        }
    }

    fun preset(name: String): Lut? {
        if (name !in presets) return null
        val n = 17
        val out = ByteArray(n * n * n * 3)
        var i = 0
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val c = look(name, r / (n - 1f), g / (n - 1f), b / (n - 1f))
            for (k in 0..2) out[i++] = (c[k].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
        }
        return Lut(name, n, out)
    }

    fun parseCube(lines: List<String>, name: String): Lut {
        var n = 0
        var lo = 0f
        var hi = 1f
        val data = ArrayList<Float>()
        for (raw in lines) {
            val t = raw.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            val p = t.split(Regex("\\s+"))
            when (p[0]) {
                "TITLE" -> {}
                "LUT_3D_SIZE" -> n = p[1].toInt()
                "LUT_1D_SIZE" -> error("1D LUTs are not supported")
                "DOMAIN_MIN" -> lo = p[1].toFloat()
                "DOMAIN_MAX" -> hi = p[1].toFloat()
                else ->
                    if (p.size >= 3 && (p[0][0].isDigit() || p[0][0] == '-' || p[0][0] == '.')) {
                        data.add(p[0].toFloat())
                        data.add(p[1].toFloat())
                        data.add(p[2].toFloat())
                    }
            }
        }
        require(n in 2..65 && data.size == n * n * n * 3) { "Not a valid 3D .cube file" }
        val span = if (hi > lo) hi - lo else 1f
        val bytes =
            ByteArray(data.size) { (((data[it] - lo) / span).coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte() }
        return Lut(name, n, bytes)
    }
}
