@file:Suppress("MagicNumber") // velikosti složek vektorů a směry světel

package app.pulse4.android.ui

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.view.Surface
import app.pulse4.figure.BodyMesh
import app.pulse4.figure.Camera
import app.pulse4.figure.Effect
import app.pulse4.figure.FigureScene
import app.pulse4.figure.Frame
import app.pulse4.figure.Muscle
import app.pulse4.figure.Shape
import app.pulse4.figure.V3
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Kreslí figurínu grafickým čipem do [surface]. Vytvořit, používat i zavřít se musí na jednom vlákně. */
internal class FigureRenderer(surface: Surface) : AutoCloseable {
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val context: android.opengl.EGLContext
    private val target: android.opengl.EGLSurface
    private val body: Program
    private val gear: Program
    private val floor: Program
    private val shapes = HashMap<Shape, Pair<Int, Int>>()
    private var bodyBuffer = 0
    private val corners: Int
    private val triangles: Int
    private var dressed: Any? = null

    init {
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "EGL: ${EGL14.eglGetError()}" }
        // Vyhlazené hrany a jemná hloubka, a když je čip neumí, aspoň to základní.
        val config = listOf(4 to 24, 4 to 16, 0 to 16).firstNotNullOf { (samples, depth) -> config(samples, depth) }
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        target = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, target, target, context)) { "EGL: ${EGL14.eglGetError()}" }
        val parts = shaders()
        body = Program(parts, "body", lit = true, "position" to 3, "normal" to 3, "joint" to 4, "weight" to 4, "effect" to 4, "mark" to 4)
        gear = Program(parts, "gear", lit = true, "position" to 3, "normal" to 3, "paint" to 4)
        floor = Program(parts, "floor", lit = false, "corner" to 2)
        corners = buffer(GLES20.GL_ARRAY_BUFFER, floats(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)))
        triangles = buffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, BodyMesh.body.indices.let { s -> bytes(s.size * 2).also { it.asShortBuffer().put(s) } })
        GLES20.glClearColor(BACKGROUND[0], BACKGROUND[1], BACKGROUND[2], 1f)
    }

    private fun config(samples: Int, depth: Int): EGLConfig? {
        val wanted = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, depth, EGL14.EGL_SAMPLE_BUFFERS, if (samples > 0) 1 else 0, EGL14.EGL_SAMPLES, samples, EGL14.EGL_NONE,
        )
        val found = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        return if (EGL14.eglChooseConfig(display, wanted, 0, found, 0, 1, count, 0) && count[0] > 0) found[0] else null
    }

    /** Nakreslí jeden snímek; `false`, když plocha mezitím zmizela. */
    fun draw(scene: FigureScene, frame: Frame, effects: Map<Muscle, Effect>, yaw: Double, width: Int, height: Int): Boolean {
        if (dressed != scene to effects) {
            if (bodyBuffer != 0) GLES20.glDeleteBuffers(1, intArrayOf(bodyBuffer), 0)
            bodyBuffer = buffer(GLES20.GL_ARRAY_BUFFER, floats(BodyMesh.body.vertices(effects, frame.palms)))
            dressed = scene to effects
        }
        val aspect = width.toDouble() / height
        val camera = scene.camera(yaw, aspect)
        val view = camera.matrix(aspect)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        floor.use(corners)
        GLES20.glUniformMatrix4fv(floor["view"], 1, false, view, 0)
        floor.set("center", camera.target)
        GLES20.glUniform3fv(floor["background"], 1, BACKGROUND, 0)
        GLES20.glUniform4fv(floor["shadows"], FigureScene.SHADOWS, frame.shadows, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        body.use(bodyBuffer)
        body.light(camera, view)
        GLES20.glUniform4fv(body["bones"], frame.bones.size / 4, frame.bones, 0)
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, triangles)
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, BodyMesh.body.indices.size, GLES20.GL_UNSIGNED_SHORT, 0)

        frame.parts.groupBy { it.shape }.forEach { (shape, parts) ->
            val (buffer, count) = shapes.getOrPut(shape) { FigureScene.mesh(shape).let { buffer(GLES20.GL_ARRAY_BUFFER, floats(it)) to it.size / gear.stride } }
            gear.use(buffer)
            gear.light(camera, view)
            parts.forEach {
                GLES20.glUniformMatrix4fv(gear["place"], 1, false, it.matrix(), 0)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, count)
            }
        }
        return EGL14.eglSwapBuffers(display, target)
    }

    override fun close() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, target)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
    }

    private fun Program.light(camera: Camera, view: FloatArray) {
        GLES20.glUniformMatrix4fv(this["view"], 1, false, view, 0)
        set("eye", camera.eye)
        // Světla drží s kamerou, aby figurína vypadala stejně ze všech stran.
        set("key", (camera.right * 0.62 + camera.up * 0.75 + camera.back * 0.62).unit)
        set("rim", (camera.right * -0.9 + camera.up * 0.15 - camera.back * 0.25).unit)
        set("fill", (camera.right * -0.6 + camera.back * 0.8).unit)
    }

    private class Program(parts: Map<String, String>, name: String, lit: Boolean, vararg val inputs: Pair<String, Int>) {
        private val id = GLES20.glCreateProgram()
        private val places = HashMap<String, Int>()
        val stride = inputs.sumOf { it.second }

        init {
            shader(GLES20.GL_VERTEX_SHADER, parts.getValue("$name.vert"))
            shader(GLES20.GL_FRAGMENT_SHADER, (if (lit) parts.getValue("light") else "") + parts.getValue("$name.frag"))
            inputs.forEachIndexed { i, (input, _) -> GLES20.glBindAttribLocation(id, i, input) }
            GLES20.glLinkProgram(id)
            val ok = IntArray(1).also { GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, it, 0) }
            check(ok[0] != 0) { "GLSL $name: ${GLES20.glGetProgramInfoLog(id)}" }
        }

        private fun shader(kind: Int, source: String) = GLES20.glCreateShader(kind).let {
            GLES20.glShaderSource(it, "precision highp float;\n$source")
            GLES20.glCompileShader(it)
            GLES20.glAttachShader(id, it)
        }

        operator fun get(uniform: String): Int = places.getOrPut(uniform) { GLES20.glGetUniformLocation(id, uniform) }
        fun set(uniform: String, v: V3) = GLES20.glUniform3f(this[uniform], v.x.toFloat(), v.y.toFloat(), v.z.toFloat())

        fun use(buffer: Int) {
            GLES20.glUseProgram(id)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, buffer)
            var offset = 0
            repeat(MAX_INPUTS) { i ->
                val size = inputs.getOrNull(i)?.second
                if (size == null) return@repeat GLES20.glDisableVertexAttribArray(i)
                GLES20.glEnableVertexAttribArray(i)
                GLES20.glVertexAttribPointer(i, size, GLES20.GL_FLOAT, false, stride * 4, offset * 4)
                offset += size
            }
        }
    }

    private companion object {
        /** Stejná barva jako [FIGURE_BACKGROUND], jen pro shader. */
        val BACKGROUND = floatArrayOf(.043f, .071f, .125f)
        const val MAX_INPUTS = 6

        /** Některé ovladače odmítnou háčky a čárky i v komentáři. */
        val COMMENT = Regex("//.*")

        /** Části souboru oddělují řádky `//# název`. */
        fun shaders(): Map<String, String> = FigureScene::class.java.getResourceAsStream("/app/pulse4/figure/shaders.glsl")!!.bufferedReader().use { it.readText() }
            .split("//# ").drop(1).associate { it.substringBefore('\n').trim() to it.substringAfter('\n').replace(COMMENT, "") }

        fun bytes(size: Int): ByteBuffer = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
        fun floats(values: FloatArray): ByteBuffer = bytes(values.size * 4).also { it.asFloatBuffer().put(values) }
        fun buffer(kind: Int, data: ByteBuffer): Int {
            val id = IntArray(1).also { GLES20.glGenBuffers(1, it, 0) }[0]
            GLES20.glBindBuffer(kind, id)
            GLES20.glBufferData(kind, data.capacity(), data, GLES20.GL_STATIC_DRAW)
            return id
        }
    }
}
