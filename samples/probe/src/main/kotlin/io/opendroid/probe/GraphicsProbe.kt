package io.opendroid.probe

import android.opengl.EGL14
import android.opengl.GLES20
import android.os.Debug
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Exercise both CPU uploads and GPU readback. Renderer names alone cannot validate either. */
internal fun checkGraphics(clicked: Long): String {
    val started = System.nanoTime()
    val cpuStart = Debug.threadCpuTimeNanos()
    val eglReady: Long
    val prepared: Long
    val rendered: Long
    var draw = 0L
    var read = 0L
    var firstDraw = 0L
    var firstRead = 0L
    val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    check(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, null, 0, null, 0))
    var surface = EGL14.EGL_NO_SURFACE
    var context = EGL14.EGL_NO_CONTEXT
    val result = try {
        val attrs = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) && count[0] == 1)
        val size = intArrayOf(EGL14.EGL_WIDTH, 32, EGL14.EGL_HEIGHT, 32, EGL14.EGL_NONE)
        surface = EGL14.eglCreatePbufferSurface(display, configs[0], size, 0)
        val version = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, version, 0)
        check(surface != EGL14.EGL_NO_SURFACE && context != EGL14.EGL_NO_CONTEXT)
        check(EGL14.eglMakeCurrent(display, surface, surface, context))
        val renderer = GLES20.glGetString(GLES20.GL_RENDERER)
        Log.i("GraphicsProbe", "renderer=$renderer")
        eglReady = System.nanoTime()
        val program = GLES20.glCreateProgram()
        fun attach(type: Int, source: String) {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            GLES20.glAttachShader(program, shader)
            GLES20.glDeleteShader(shader)
        }
        attach(GLES20.GL_VERTEX_SHADER, "attribute vec2 p; void main(){gl_Position=vec4(p,0.,1.);}")
        attach(GLES20.GL_FRAGMENT_SHADER, "precision mediump float; uniform vec3 color; void main(){gl_FragColor=vec4(color,1.);}")
        GLES20.glBindAttribLocation(program, 0, "p")
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { GLES20.glGetProgramInfoLog(program) }
        GLES20.glUseProgram(program)
        val location = GLES20.glGetUniformLocation(program, "color")
        val vertices = ByteBuffer.allocateDirect(24).order(ByteOrder.nativeOrder()).asFloatBuffer()
        vertices.put(floatArrayOf(-1f, -1f, 3f, -1f, -1f, 3f)).rewind()
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, vertices)
        GLES20.glEnableVertexAttribArray(0)
        val pixels = ByteBuffer.allocateDirect(32 * 32 * 4)
        prepared = System.nanoTime()
        repeat(12) { frame ->
            val rgb = intArrayOf(frame * 19 + 7, 230 - frame * 17, 31 + frame * 11)
            val drawStart = System.nanoTime()
            GLES20.glUniform3f(location, rgb[0] / 255f, rgb[1] / 255f, rgb[2] / 255f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
            val submitted = System.nanoTime()
            GLES20.glReadPixels(0, 0, 32, 32, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
            val returned = System.nanoTime()
            draw += submitted - drawStart
            read += returned - submitted
            if (frame == 0) {
                firstDraw = draw
                firstRead = read
            }
            check(GLES20.glGetError() == GLES20.GL_NO_ERROR) { "GL error, frame=$frame" }
            repeat(32 * 32) { i ->
                for (c in 0..2) {
                    val actual = pixels[i * 4 + c].toInt() and 255
                    check(abs(actual - rgb[c]) <= 1) { "frame=$frame pixel=$i channel=$c expected=${rgb[c]} got=$actual" }
                }
            }
        }
        rendered = System.nanoTime()
        "12/12 帧 · $renderer"
    } finally {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
        EGL14.eglReleaseThread()
        EGL14.eglTerminate(display)
    }
    // No logging or extra GPU synchronization inside the frame loop. The
    // time in glReadPixels includes pending draw work and transfer waits.
    val finished = System.nanoTime()
    val cpu = Debug.threadCpuTimeNanos() - cpuStart
    Log.i(
        "GraphicsTiming",
        "queue_us=${(started - clicked) / 1000} egl_us=${(eglReady - started) / 1000} " +
            "setup_us=${(prepared - eglReady) / 1000} draw_us=${draw / 1000} read_us=${read / 1000} " +
            "verify_us=${(rendered - prepared - draw - read) / 1000} release_us=${(finished - rendered) / 1000} " +
            "total_us=${(finished - clicked) / 1000} cpu_us=${cpu / 1000} " +
            "first_draw_us=${firstDraw / 1000} first_read_us=${firstRead / 1000}",
    )
    return result
}
