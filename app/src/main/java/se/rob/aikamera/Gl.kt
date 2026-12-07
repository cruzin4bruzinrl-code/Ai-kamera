package se.rob.aikamera

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.view.Surface

/** Minimal EGL wrapper: one ES3 context, a 1x1 pbuffer, and window surfaces for display/encoder. */
class Egl {
    var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private set
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE

    fun init() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        EGL14.eglInitialize(display, v, 0, v, 1)
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(display, attrs, 0, cfgs, 0, 1, n, 0)
        config = cfgs[0] ?: error("Ingen EGL-konfiguration")
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
        )
        pbuffer = EGL14.eglCreatePbufferSurface(
            display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        makeCurrent(pbuffer)
    }

    fun windowSurface(s: Surface): EGLSurface =
        EGL14.eglCreateWindowSurface(display, config, s, intArrayOf(EGL14.EGL_NONE), 0)

    fun makeCurrent(s: EGLSurface) {
        EGL14.eglMakeCurrent(display, s, s, context)
    }

    fun makeIdle() = makeCurrent(pbuffer)

    fun swap(s: EGLSurface) = EGL14.eglSwapBuffers(display, s)

    fun presentationTime(s: EGLSurface, ns: Long) = EGLExt.eglPresentationTimeANDROID(display, s, ns)

    fun destroy(s: EGLSurface) {
        EGL14.eglDestroySurface(display, s)
    }

    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, pbuffer)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
    }

    companion object {
        const val EGL_RECORDABLE_ANDROID = 0x3142
    }
}

class Prog(vs: String, fs: String) {
    val id: Int
    private val locs = HashMap<String, Int>()

    init {
        val v = compile(GLES30.GL_VERTEX_SHADER, vs)
        val f = compile(GLES30.GL_FRAGMENT_SHADER, fs)
        id = GLES30.glCreateProgram()
        GLES30.glAttachShader(id, v)
        GLES30.glAttachShader(id, f)
        GLES30.glLinkProgram(id)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) error("Länkfel: " + GLES30.glGetProgramInfoLog(id))
        GLES30.glDeleteShader(v)
        GLES30.glDeleteShader(f)
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) error("Shaderfel: " + GLES30.glGetShaderInfoLog(s))
        return s
    }

    fun use() = GLES30.glUseProgram(id)
    fun u(name: String): Int = locs.getOrPut(name) { GLES30.glGetUniformLocation(id, name) }
    fun f(name: String, a: Float) = GLES30.glUniform1f(u(name), a)
    fun f2(name: String, a: Float, b: Float) = GLES30.glUniform2f(u(name), a, b)
    fun f3(name: String, a: Float, b: Float, c: Float) = GLES30.glUniform3f(u(name), a, b, c)
    fun f4(name: String, a: Float, b: Float, c: Float, d: Float) = GLES30.glUniform4f(u(name), a, b, c, d)
    fun i(name: String, a: Int) = GLES30.glUniform1i(u(name), a)
    fun tex(name: String, unit: Int, tex: Int, oes: Boolean = false) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(if (oes) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES30.GL_TEXTURE_2D, tex)
        GLES30.glUniform1i(u(name), unit)
    }

    fun release() = GLES30.glDeleteProgram(id)
}

/** RGBA8 render target. */
class Fbo(val w: Int, val h: Int, half: Boolean = false) {
    var complete = false
        private set
    val tex: Int
    val fb: Int

    init {
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        tex = t[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        if (half) GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
        else GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        linearClamp(GLES30.GL_TEXTURE_2D)
        val f = IntArray(1)
        GLES30.glGenFramebuffers(1, f, 0)
        fb = f[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fb)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        complete = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    fun bind() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fb)
        GLES30.glViewport(0, 0, w, h)
    }

    fun release() {
        GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
        GLES30.glDeleteFramebuffers(1, intArrayOf(fb), 0)
    }

    companion object {
        fun linearClamp(target: Int) {
            GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }
    }
}

fun drawTriangle() = GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
