package com.swordfish.libretrodroid

import android.opengl.EGL14
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Small GLES temporal interpolation pass for renderers that expose only an EGL
 * framebuffer. This is deliberately a simple midpoint blend; it has no motion
 * vectors and does not claim the Xbox Vulkan optical-flow quality.
 */
internal class GlesFrameInterpolation {
    private var program = 0
    private var copyProgram = 0
    private val textures = IntArray(2)
    private var width = 0
    private var height = 0
    private var historyIndex = 0
    private var historyValid = false
    private var initializationAttempted = false
    private var previousUniform = -1
    private var currentUniform = -1
    private var amountUniform = -1
    private var copyTextureUniform = -1

    private val vertices: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f
            ))
            position(0)
        }

    fun onSurfaceCreated() {
        initializationAttempted = true
        historyValid = false
        width = 0
        height = 0
        // A surface-created callback means the old EGL context may already be
        // gone, so old object names must not be deleted in the new context.
        program = 0
        copyProgram = 0
        textures[0] = 0
        textures[1] = 0

        val vertex = compile(GLES30.GL_VERTEX_SHADER, """
            #version 300 es
            layout(location = 0) in vec2 aPosition;
            layout(location = 1) in vec2 aUv;
            out vec2 vUv;
            void main() { gl_Position = vec4(aPosition, 0.0, 1.0); vUv = aUv; }
        """.trimIndent())
        val fragment = compile(GLES30.GL_FRAGMENT_SHADER, """
            #version 300 es
            precision mediump float;
            in vec2 vUv;
            uniform sampler2D uPrevious;
            uniform sampler2D uCurrent;
            uniform float uCurrentAmount;
            out vec4 color;
            void main() {
                vec4 previous = texture(uPrevious, vUv);
                vec4 current = texture(uCurrent, vUv);
                // A full 50/50 blend duplicates moving edges. Keep the midpoint
                // in stable areas and bias changed pixels toward the latest frame
                // to contain trails without paying for a flow solver.
                // Mean absolute RGB difference avoids calculating luma twice
                // and still catches chroma-only changes that luma can miss.
                vec3 delta = abs(previous.rgb - current.rgb);
                float change = (delta.r + delta.g + delta.b) * 0.3333333;
                float motion = smoothstep(0.035, 0.19, change);
                float currentAmount = mix(uCurrentAmount, 1.0, motion);
                color = mix(previous, current, currentAmount);
            }
        """.trimIndent())
        val copyFragment = compile(GLES30.GL_FRAGMENT_SHADER, """
            #version 300 es
            precision mediump float;
            in vec2 vUv;
            uniform sampler2D uCurrent;
            out vec4 color;
            void main() { color = texture(uCurrent, vUv); }
        """.trimIndent())
        if (vertex == 0 || fragment == 0 || copyFragment == 0) {
            if (vertex != 0) GLES30.glDeleteShader(vertex)
            if (fragment != 0) GLES30.glDeleteShader(fragment)
            if (copyFragment != 0) GLES30.glDeleteShader(copyFragment)
            return
        }
        program = link(vertex, fragment)
        copyProgram = link(vertex, copyFragment)
        GLES30.glDeleteShader(vertex)
        GLES30.glDeleteShader(fragment)
        GLES30.glDeleteShader(copyFragment)
        if (program == 0 || copyProgram == 0) {
            if (program != 0) GLES30.glDeleteProgram(program)
            if (copyProgram != 0) GLES30.glDeleteProgram(copyProgram)
            program = 0
            copyProgram = 0
            return
        }
        previousUniform = GLES30.glGetUniformLocation(program, "uPrevious")
        currentUniform = GLES30.glGetUniformLocation(program, "uCurrent")
        amountUniform = GLES30.glGetUniformLocation(program, "uCurrentAmount")
        copyTextureUniform = GLES30.glGetUniformLocation(copyProgram, "uCurrent")
        // Sampler bindings never change; set them once instead of issuing
        // glUniform calls for each generated and real frame.
        GLES30.glUseProgram(program)
        GLES30.glUniform1i(previousUniform, 0)
        GLES30.glUniform1i(currentUniform, 1)
        GLES30.glUseProgram(copyProgram)
        GLES30.glUniform1i(copyTextureUniform, 0)
        GLES30.glUseProgram(0)
        GLES30.glGenTextures(2, textures, 0)
    }

    /** Called after LibretroDroid has rendered its current game frame. */
    fun draw(width: Int, height: Int, refreshRate: Float, sourceFrameRate: Float, forceDoublePresent: Boolean) {
        if (!initializationAttempted) onSurfaceCreated()
        if (program == 0 || width <= 0 || height <= 0 || !ensureTextures(width, height)) return
        val currentIndex = 1 - historyIndex
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textures[currentIndex])
        GLES30.glCopyTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, 0, 0, width, height)

        if (!historyValid) {
            historyIndex = currentIndex
            historyValid = true
            return
        }

        val previousTexture = textures[historyIndex]
        val currentTexture = textures[currentIndex]
        drawPair(previousTexture, currentTexture, 0.5f, width, height)

        // Two swaps are useful only when the panel can show both output frames.
        // On a 60 Hz panel, leave one midpoint for GLSurfaceView's normal swap;
        // the previous implementation's second FIFO swap cut game cadence in half.
        if (forceDoublePresent || refreshRate + 0.5f >= sourceFrameRate.coerceIn(10f, 120f) * 1.8f) {
            val display = EGL14.eglGetCurrentDisplay()
            val surface = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
            val generatedWasPresented = display != EGL14.EGL_NO_DISPLAY &&
                surface != EGL14.EGL_NO_SURFACE && EGL14.eglSwapBuffers(display, surface)
            // The real frame is only a copy. Avoid running the two-texture
            // motion-aware blend shader with identical inputs for this pass.
            if (generatedWasPresented) drawCurrent(currentTexture, width, height)
        }
        historyIndex = currentIndex
    }

    fun resetHistory() {
        historyValid = false
    }

    private fun ensureTextures(newWidth: Int, newHeight: Int): Boolean {
        if (textures[0] == 0 || textures[1] == 0) GLES30.glGenTextures(2, textures, 0)
        if (newWidth == width && newHeight == height) return true
        width = newWidth
        height = newHeight
        historyValid = false
        for (texture in textures) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, width, height, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        }
        return true
    }

    private fun drawPair(previous: Int, current: Int, amount: Float, width: Int, height: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glUseProgram(program)
        vertices.position(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, vertices)
        vertices.position(2)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, vertices)
        vertices.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, previous)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, current)
        GLES30.glUniform1f(amountUniform, amount)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun drawCurrent(current: Int, width: Int, height: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glUseProgram(copyProgram)
        vertices.position(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, vertices)
        vertices.position(2)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, vertices)
        vertices.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, current)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    private fun link(vertex: Int, fragment: Int): Int {
        val linkedProgram = GLES30.glCreateProgram()
        GLES30.glAttachShader(linkedProgram, vertex)
        GLES30.glAttachShader(linkedProgram, fragment)
        GLES30.glLinkProgram(linkedProgram)
        val status = IntArray(1)
        GLES30.glGetProgramiv(linkedProgram, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            GLES30.glDeleteProgram(linkedProgram)
            return 0
        }
        return linkedProgram
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }
}
