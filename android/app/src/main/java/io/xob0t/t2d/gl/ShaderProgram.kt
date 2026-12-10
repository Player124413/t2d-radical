package io.xob0t.t2d.gl

import android.opengl.GLES20
import android.util.Log

/**
 * A linked shader program with full error reporting and ES 2.0/3.0 source handling.
 *
 * Sources are generated per context version: the same shader body is wrapped as either classic
 * GLES2 (`attribute`/`varying`/`gl_FragColor`) or `#version 300 es` (`in`/`out`), so one renderer
 * runs correctly on both dialects instead of silently miscompiling on one of them.
 */
class ShaderProgram(private val name: String) {
    var programId: Int = 0
        private set
    private val uniformCache = HashMap<String, Int>(8)

    val isValid: Boolean get() = programId != 0

    fun compile(vertexSource: String, fragmentSource: String, attribs: List<String>) {
        dispose()
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource, "$name.vs")
        try {
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource, "$name.fs")
            val prog = GLES20.glCreateProgram()
            if (prog == 0) throw GlException("$name: glCreateProgram failed")
            try {
                GLES20.glAttachShader(prog, vs)
                GLES20.glAttachShader(prog, fs)
                attribs.forEachIndexed { i, attr ->
                    GLES20.glBindAttribLocation(prog, i, attr)
                }
                GLES20.glLinkProgram(prog)
                val status = IntArray(1)
                GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
                if (status[0] != 1) {
                    val log = GLES20.glGetProgramInfoLog(prog) ?: ""
                    throw GlException("$name: link failed: $log")
                }
                programId = prog
            } catch (e: Throwable) {
                GLES20.glDeleteProgram(prog)
                throw e
            } finally {
                GLES20.glDeleteShader(fs)
            }
        } finally {
            GLES20.glDeleteShader(vs)
        }
        GlLog.check("$name.compile")
    }

    private fun compileShader(type: Int, source: String, tag: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) throw GlException("$tag: glCreateShader failed")
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != 1) {
            val log = GLES20.glGetShaderInfoLog(shader) ?: ""
            GLES20.glDeleteShader(shader)
            // Log the offending source with line numbers: shader errors on random Adreno/Mali
            // drivers are otherwise impossible to attribute to a line.
            Log.e("T2D-GL", "$tag compile failed: $log")
            source.lineSequence().forEachIndexed { i, l ->
                Log.e("T2D-GL", "$tag ${i + 1}: $l")
            }
            throw GlException("$tag: compile failed: $log")
        }
        return shader
    }

    fun use() {
        GLES20.glUseProgram(programId)
    }

    fun uniform(locationName: String): Int =
        uniformCache.getOrPut(locationName) {
            GLES20.glGetUniformLocation(programId, locationName)
        }

    fun setInt(n: String, v: Int) = GLES20.glUniform1i(uniform(n), v)

    fun setFloat(n: String, v: Float) = GLES20.glUniform1f(uniform(n), v)

    fun dispose() {
        if (programId != 0) {
            GLES20.glDeleteProgram(programId)
            programId = 0
            uniformCache.clear()
        }
    }

    companion object {
        /**
         * Fragment-shader prologue for the context version: ES 3 mandates highp in fragments, ES 2
         * only advertises it through the preprocessor, so ES 2 falls back to mediump where the
         * driver lacks highp — the classic source of "graphical bugs on old phones".
         */
        fun fragmentHeader(es: Int): String = when (es) {
            3 -> "#version 300 es\n" +
                "precision highp float;\n" +
                "precision highp int;\n"
            else ->
                "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
                    "precision highp float;\n" +
                    "#else\n" +
                    "precision mediump float;\n" +
                    "#endif\n" +
                    "precision mediump int;\n"
        }

        /** Vertex prologue: ES 3 needs #version, ES 2 must not have it. */
        fun vertexHeader(es: Int): String =
            if (es == 3) "#version 300 es\n" else ""

        /**
         * Wraps a body written once in GLSL that works for both dialects by using two small
         * prelude snippets. The body itself must use `OUT_COLOR` instead of gl_FragColor.
         */
        fun fragmentSource(es: Int, body: String): String =
            fragmentHeader(es) +
                (if (es == 3) "out vec4 OUT_COLOR;\n" else "#define OUT_COLOR gl_FragColor\n") +
                body
    }
}
