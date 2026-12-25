package com.bitdroid.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * One camera output, one GL context, two destinations. Starting the encoder
 * never changes the Camera2 session, output list, capture request or AE range.
 * Camera timestamps, not wall-clock guesses, become the encoder's video PTS.
 */
internal class FrameRelay60(
    private val preview: Surface,
    private val previewWidth: Int,
    private val previewHeight: Int,
    private val cameraSize: Size,
    private val sensorOrientation: Int,
    private val front: Boolean,
    private val onReady: (Surface) -> Unit,
    private val onError: (String) -> Unit,
    private val onEncodedRate: (Int) -> Unit
) {
    private val thread = HandlerThread("bitCamera60GL", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val worker = Handler(thread.looper)
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var previewEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var texture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null
    private var textureId = 0
    private var program = 0
    private var positionLoc = -1
    private var uvLoc = -1
    private var textureMatrixLoc = -1
    private var vertexMatrixLoc = -1
    private val textureMatrix = FloatArray(16)
    private val encoderMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private var encoderWidth = 0
    private var encoderHeight = 0
    private val previewMatrix = FloatArray(16).apply {
        Matrix.setIdentityM(this, 0)
        if (front) Matrix.scaleM(this, 0, -1f, 1f, 1f)
        Matrix.rotateM(this, 0, -sensorOrientation.toFloat(), 0f, 0f, 1f)
    }
    private val vertices = buffer(floatArrayOf(-1f,-1f, 1f,-1f, -1f,1f, 1f,1f))
    private val coords = buffer(floatArrayOf(0f,0f, 1f,0f, 0f,1f, 1f,1f))
    @Volatile private var closed = false
    @Volatile private var encodingEnabled = false
    private var wasEncoding = false
    private var rateStart = 0L
    private var rateCount = 0
    private var lastStamp = 0L

    private fun buffer(values: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(values); position(0)
        }

    fun open() {
        worker.post {
            try {
                display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                check(display != EGL14.EGL_NO_DISPLAY) { "No EGL display" }
                check(EGL14.eglInitialize(display, IntArray(1), 0, IntArray(1), 0)) { "EGL initialize failed" }
                val attrs = intArrayOf(
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    0x3142, 1, // EGL_RECORDABLE_ANDROID
                    EGL14.EGL_NONE
                )
                val configs = arrayOfNulls<EGLConfig>(1)
                val count = IntArray(1)
                check(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) && count[0] > 0) { "No recordable EGL config" }
                val cfg = configs[0] ?: error("No EGL config")
                config = cfg
                context = EGL14.eglCreateContext(display, cfg, EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
                check(context != EGL14.EGL_NO_CONTEXT) { "EGL context creation failed" }
                previewEgl = window(preview)
                makeCurrent(previewEgl)
                EGL14.eglSwapInterval(display, 0)
                setupShaders()
                val ids = IntArray(1)
                GLES20.glGenTextures(1, ids, 0)
                textureId = ids[0]
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE)
                val st = SurfaceTexture(textureId)
                texture = st
                st.setDefaultBufferSize(cameraSize.width, cameraSize.height)
                val input = Surface(st)
                cameraSurface = input
                st.setOnFrameAvailableListener({ render() }, worker)
                if (!closed) onReady(input)
            } catch (e: Exception) { fail("Full-HD GL preview setup failed: ${e.message}") }
        }
    }

    private fun window(surface: Surface): EGLSurface {
        val output = EGL14.eglCreateWindowSurface(display, config ?: error("EGL config missing"), surface,
            intArrayOf(EGL14.EGL_NONE), 0)
        check(output != EGL14.EGL_NO_SURFACE) { "EGL output surface failed (0x${EGL14.eglGetError().toString(16)})" }
        return output
    }

    private fun makeCurrent(target: EGLSurface) {
        check(EGL14.eglMakeCurrent(display, target, target, context)) { "EGL makeCurrent failed" }
    }

    private fun shader(type: Int, source: String): Int {
        val id = GLES20.glCreateShader(type)
        GLES20.glShaderSource(id, source)
        GLES20.glCompileShader(id)
        val status = IntArray(1)
        GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { GLES20.glGetShaderInfoLog(id) }
        return id
    }

    private fun setupShaders() {
        val vs = shader(GLES20.GL_VERTEX_SHADER, """
            attribute vec4 aPosition;
            attribute vec4 aUv;
            uniform mat4 uTextureMatrix;
            uniform mat4 uVertexMatrix;
            varying vec2 vUv;
            void main(){ gl_Position=uVertexMatrix*aPosition; vUv=(uTextureMatrix*aUv).xy; }
        """.trimIndent())
        val fs = shader(GLES20.GL_FRAGMENT_SHADER, """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vUv;
            uniform samplerExternalOES uCamera;
            void main(){ gl_FragColor=texture2D(uCamera,vUv); }
        """.trimIndent())
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs); GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { GLES20.glGetProgramInfoLog(program) }
        GLES20.glDeleteShader(vs); GLES20.glDeleteShader(fs)
        positionLoc = GLES20.glGetAttribLocation(program,"aPosition")
        uvLoc = GLES20.glGetAttribLocation(program,"aUv")
        textureMatrixLoc = GLES20.glGetUniformLocation(program,"uTextureMatrix")
        vertexMatrixLoc = GLES20.glGetUniformLocation(program,"uVertexMatrix")
        GLES20.glUseProgram(program)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program,"uCamera"),0)
    }

    private fun draw(target: EGLSurface, width: Int, height: Int, matrix: FloatArray, timestamp: Long?) {
        makeCurrent(target)
        GLES20.glViewport(0,0,width,height)
        GLES20.glClearColor(0f,0f,0f,1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,textureId)
        GLES20.glUniformMatrix4fv(textureMatrixLoc,1,false,textureMatrix,0)
        GLES20.glUniformMatrix4fv(vertexMatrixLoc,1,false,matrix,0)
        vertices.position(0); coords.position(0)
        GLES20.glEnableVertexAttribArray(positionLoc)
        GLES20.glVertexAttribPointer(positionLoc,2,GLES20.GL_FLOAT,false,0,vertices)
        GLES20.glEnableVertexAttribArray(uvLoc)
        GLES20.glVertexAttribPointer(uvLoc,2,GLES20.GL_FLOAT,false,0,coords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4)
        if (timestamp != null) check(EGLExt.eglPresentationTimeANDROID(display,target,timestamp)) { "Encoder timestamp rejected" }
        check(EGL14.eglSwapBuffers(display,target)) { "EGL swap failed (0x${EGL14.eglGetError().toString(16)})" }
    }

    private fun render() {
        if (closed) return
        try {
            val st = texture ?: return
            makeCurrent(previewEgl)
            st.updateTexImage()
            val stamp = st.timestamp
            if (stamp <= lastStamp) return
            lastStamp = stamp
            st.getTransformMatrix(textureMatrix)
            val encode = encoderEgl != EGL14.EGL_NO_SURFACE && encodingEnabled
            if (encode) {
                // Encoder gets first access to every new camera frame. Never
                // duplicate old frames to simulate 60 fps.
                draw(encoderEgl,encoderWidth,encoderHeight,encoderMatrix,stamp)
                if (!wasEncoding) { rateStart = stamp; rateCount = 0 }
                rateCount++
                val elapsed = stamp - rateStart
                if (elapsed >= 1_050_000_000L) {
                    onEncodedRate(((rateCount - 1) * 1_000_000_000.0 / elapsed).roundToInt())
                    rateStart = stamp; rateCount = 1
                }
            }
            wasEncoding = encode
            draw(previewEgl,previewWidth,previewHeight,previewMatrix,null)
        } catch (e: Exception) { fail("Camera GL frame relay failed: ${e.message}") }
    }

    fun attachEncoder(surface: Surface, outputSize: Size, rotationDegrees: Int, result: (String?) -> Unit) {
        worker.post {
            if (closed) { result("GL relay closed"); return@post }
            try {
                detachInternal()
                encoderEgl = window(surface)
                makeCurrent(encoderEgl)
                val w = IntArray(1); val h = IntArray(1)
                check(EGL14.eglQuerySurface(display,encoderEgl,EGL14.EGL_WIDTH,w,0) &&
                    EGL14.eglQuerySurface(display,encoderEgl,EGL14.EGL_HEIGHT,h,0)) { "Cannot query encoder surface size" }
                check(w[0] > 0 && h[0] > 0 && kotlin.math.abs(w[0] - outputSize.width) <= 16 &&
                    kotlin.math.abs(h[0] - outputSize.height) <= 16) {
                    "Encoder surface geometry ${w[0]}×${h[0]} did not match ${outputSize.width}×${outputSize.height}"
                }
                encoderWidth = w[0]; encoderHeight = h[0]
                // Bake the rotation into pixels. Match the working portrait
                // preview transform for rear camera; keep selfies unmirrored.
                Matrix.setIdentityM(encoderMatrix,0)
                // Accommodate small codec alignment padding without stretching.
                val intendedAspect = outputSize.width.toFloat()/outputSize.height
                val realAspect = encoderWidth.toFloat()/encoderHeight
                if (realAspect > intendedAspect) Matrix.scaleM(encoderMatrix,0,intendedAspect/realAspect,1f,1f)
                else if (realAspect < intendedAspect) Matrix.scaleM(encoderMatrix,0,1f,realAspect/intendedAspect,1f)
                Matrix.rotateM(encoderMatrix,0,-rotationDegrees.toFloat(),0f,0f,1f)
                EGL14.eglSwapInterval(display,0)
                makeCurrent(previewEgl)
                wasEncoding = false
                encodingEnabled = true
                result(null)
            } catch (e: Exception) {
                runCatching { detachInternal() }
                result("GL encoder attachment failed: ${e.message}")
            }
        }
    }

    fun setEncoding(enabled: Boolean) {
        // Pause relay immediately, and reset cadence accounting on the GL thread.
        encodingEnabled = enabled
        worker.post { wasEncoding = false }
    }

    fun detachEncoder() {
        encodingEnabled = false
        if (closed) return
        val latch = CountDownLatch(1)
        worker.post { try { detachInternal() } finally { latch.countDown() } }
        if (!latch.await(3,TimeUnit.SECONDS)) Log.w("BitCameraDirect60","Encoder EGL detach timed out")
    }

    private fun detachInternal() {
        encodingEnabled = false
        wasEncoding = false
        if (encoderEgl != EGL14.EGL_NO_SURFACE) {
            if (previewEgl != EGL14.EGL_NO_SURFACE) makeCurrent(previewEgl)
            EGL14.eglDestroySurface(display,encoderEgl)
            encoderEgl = EGL14.EGL_NO_SURFACE
        }
    }

    private fun fail(message: String) {
        if (closed) return
        Log.e("BitCameraDirect60",message)
        onError(message)
        close()
    }

    fun close() {
        if (closed) return
        closed = true
        encodingEnabled = false
        worker.post {
            runCatching { texture?.setOnFrameAvailableListener(null) }
            runCatching { cameraSurface?.release() }
            runCatching { texture?.release() }
            runCatching { detachInternal() }
            if (display != EGL14.EGL_NO_DISPLAY) {
                runCatching { EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT) }
                if (previewEgl != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(display,previewEgl) }
                if (context != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(display,context) }
                runCatching { EGL14.eglTerminate(display) }
                runCatching { EGL14.eglReleaseThread() }
            }
            thread.quitSafely()
        }
    }
}
