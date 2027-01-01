package io.opendroid.probe

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Canvas
import android.graphics.Paint
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Debug-only finite workloads. Leave the surface stationary between taps. */
class PaceActivity : Activity() {
    private var surface: GLSurfaceView? = null
    private val running = AtomicBoolean()
    private val starts = LongArray(108)
    private var frame = 0
    private var down = 0L
    private var received = 0L
    private var scene = "scroll"

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val landscape = intent.getBooleanExtra("landscape", false)
        if (landscape) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        val immersive = intent.getBooleanExtra("immersive", false)
        if (immersive) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
            }
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                )
        }
        scene = when (intent.getStringExtra("scene")) {
            "spheres" -> "spheres"
            "draws" -> "draws"
            else -> "scroll"
        }
        val view = if (scene == "scroll") Rows(this) else {
            GLSurfaceView(this).also { gl ->
                surface = gl
                gl.setEGLContextClientVersion(3)
                gl.setEGLConfigChooser(8, 8, 8, 8, 24, 0)
                gl.setRenderer(Spheres(gl))
                gl.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                if (landscape) gl.holder.setFixedSize(1600, 720)
                else gl.holder.setFixedSize(720, 1600)
            }
        }
        view.setOnTouchListener { target, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN && !running.get()) {
                down = event.eventTime
                received = System.nanoTime()
                frame = 0
                running.set(true)
                surface?.requestRender() ?: target.postInvalidateOnAnimation()
            }
            true
        }
        setContentView(view)
        if (immersive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.systemBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    override fun onResume() {
        super.onResume()
        surface?.onResume()
    }

    override fun onPause() {
        surface?.onPause()
        running.set(false)
        super.onPause()
    }

    private fun begin(): Int {
        if (!running.get()) return -1
        starts[frame] = System.nanoTime()
        return frame
    }

    private fun next(index: Int): Boolean {
        if (index < 0 || !running.get()) return false
        frame = index + 1
        if (frame < starts.size) return true
        val end = System.nanoTime()
        Log.i("OdPace", "done $scene down=$down received=$received end=$end starts=" + starts.joinToString(","))
        running.set(false)
        return false
    }

    private inner class Rows(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val labels = Array(128) { "OpenDroid  /  Item ${it + 1}" }

        override fun onDraw(canvas: Canvas) {
            val i = begin()
            canvas.drawColor(0xff0d1825.toInt())
            canvas.scale(width / 720f, height / 1600f)
            val offset = (i + 1) * 23
            for (row in 0..16) {
                val id = (row + offset / 104) % labels.size
                val y = (row * 104 - offset % 104).toFloat()
                paint.color = if (id % 2 == 0) 0xff224265.toInt() else 0xff203855.toInt()
                canvas.drawRoundRect(12f, y + 4, 708f, y + 100, 12f, 12f, paint)
                paint.color = 0xff65dacd.toInt()
                canvas.drawCircle(66f, y + 52, 27f, paint)
                paint.color = 0xfff0f7ff.toInt()
                paint.textSize = 26f
                canvas.drawText(labels[id], 124f, y + 44, paint)
                paint.textSize = 19f
                canvas.drawText("Frame pacing and touch response", 124f, y + 77, paint)
            }
            if (next(i)) postInvalidateOnAnimation()
        }
    }

    // Both 3D scenes render the same 96 moving, lit spheres (147456 triangles).
    // Only the number of draw submissions changes. No readback or glFinish.
    private inner class Spheres(private val view: GLSurfaceView) : GLSurfaceView.Renderer {
        private var time = -1
        private var base = -1
        private var count = 0

        override fun onSurfaceCreated(gl: GL10, config: EGLConfig) {
            val program = glCreateProgram()
            fun shader(kind: Int, text: String) {
                val id = glCreateShader(kind)
                glShaderSource(id, text.trimIndent())
                glCompileShader(id)
                val ok = IntArray(1)
                glGetShaderiv(id, GL_COMPILE_STATUS, ok, 0)
                check(ok[0] == GL_TRUE) { glGetShaderInfoLog(id) }
                glAttachShader(program, id)
                glDeleteShader(id)
            }
            shader(GL_VERTEX_SHADER, """
                #version 300 es
                layout(location = 0) in vec3 position;
                uniform float t;
                uniform int base;
                out vec3 normal;
                out vec3 color;
                void main() {
                    float id = float(base + gl_InstanceID);
                    float a = id * 0.43 + t;
                    vec3 center = vec3(mod(id, 8.) - 3.5 + sin(a)*.22,
                                       (floor(id/8.) - 5.5)*1.38 + cos(a)*.35,
                                       11. + 1.5*sin(t+id));
                    vec3 p = center + position * .51;
                    gl_Position = vec4(p.x * 2.35, p.y * 1.0575, 1.1*p.z - 2.1, p.z);
                    normal = position;
                    color = .53 + .4*cos(id * .32 + vec3(0.,2.,4.));
                }
            """)
            shader(GL_FRAGMENT_SHADER, """
                #version 300 es
                precision highp float;
                in vec3 normal;
                in vec3 color;
                uniform float t;
                out vec4 result;
                void main() {
                    vec3 n = normalize(normal);
                    vec3 light = normalize(vec3(cos(t), .75, -1.));
                    float d = max(dot(light,n),0.);
                    float s = pow(max(dot(n,normalize(light+vec3(0.,0.,-1.))),0.),32.);
                    float stripe = .85 + .15*sin(25.*n.y + 8.*n.x + t);
                    result = vec4(color * stripe * (.18 + .82*d) + .65*s, 1.);
                }
            """)
            glLinkProgram(program)
            val ok = IntArray(1)
            glGetProgramiv(program, GL_LINK_STATUS, ok, 0)
            check(ok[0] == GL_TRUE) { glGetProgramInfoLog(program) }
            glUseProgram(program)
            time = glGetUniformLocation(program, "t")
            base = glGetUniformLocation(program, "base")
            val vertices = ByteBuffer.allocateDirect(25 * 33 * 12).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val indices = ByteBuffer.allocateDirect(24 * 32 * 12).order(ByteOrder.nativeOrder()).asShortBuffer()
            for (y in 0..24) for (x in 0..32) {
                val a = PI * y / 24
                val b = PI * x / 16
                vertices.put((sin(a) * cos(b)).toFloat()).put(cos(a).toFloat()).put((sin(a) * sin(b)).toFloat())
                if (y == 24 || x == 32) continue
                val k = y * 33 + x
                for (v in intArrayOf(k, k + 1, k + 33, k + 1, k + 34, k + 33)) indices.put(v.toShort())
            }
            count = indices.position()
            vertices.rewind()
            indices.rewind()
            val buffers = IntArray(2)
            glGenBuffers(2, buffers, 0)
            glBindBuffer(GL_ARRAY_BUFFER, buffers[0])
            glBufferData(GL_ARRAY_BUFFER, vertices.capacity() * 4, vertices, GL_STATIC_DRAW)
            glEnableVertexAttribArray(0)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 12, 0)
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buffers[1])
            glBufferData(GL_ELEMENT_ARRAY_BUFFER, count * 2, indices, GL_STATIC_DRAW)
            glEnable(GL_DEPTH_TEST)
            glClearColor(.04f, .08f, .15f, 1f)
            check(glGetError() == GL_NO_ERROR)
        }

        override fun onSurfaceChanged(gl: GL10, width: Int, height: Int) {
            check((width == 720 && height == 1600) || (width == 1600 && height == 720))
            glViewport(0, 0, width, height)
            Log.i("OdPace", "surface ${width}x$height ${glGetString(GL_RENDERER)}")
        }

        override fun onDrawFrame(gl: GL10) {
            val i = begin()
            glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
            glUniform1f(time, (i + 1) * .055f)
            val batch = if (scene == "draws") 1 else 96
            for (index in 0 until 96 step batch) {
                glUniform1i(base, index)
                glDrawElementsInstanced(GL_TRIANGLES, count, GL_UNSIGNED_SHORT, 0, batch)
            }
            if (i <= 0 || i == starts.lastIndex) check(glGetError() == GL_NO_ERROR)
            if (next(i)) view.requestRender()
        }
    }
}
