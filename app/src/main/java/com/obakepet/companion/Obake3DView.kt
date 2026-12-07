package com.obakepet.companion

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.widget.FrameLayout
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Sculpted 3D Chibi Yokai Renderer (OpenGL ES 2.0 + 4x MSAA + Valley-Attenuated Adaptive Outline)
 * - Spine-lofted chibi yokai body with chubby cheeks, neck constriction & S-curve pointed spirit tail
 * - Articulated chibi mitten arms with shoulder AO and expression-reactive poses
 * - Tapered crown spirit wisp with velocity-reactive sway
 * - Specular eye catchlights + ambient hitodama spirit particles
 * - Serial single-thread custom PNG sprite loader & full synchronous GL resource lifecycle
 */
@SuppressLint("ViewConstructor")
class Obake3DView(
    context: Context,
    private val isPreviewStage: Boolean = false
) : FrameLayout(context) {

    enum class Expression(val labelRes: Int) {
        SIGNATURE_O(R.string.expr_signature_o),
        GENTLE_SMILE(R.string.expr_gentle_smile),
        CURIOUS_GAZE(R.string.expr_curious_gaze),
        COZY_SQUINT(R.string.expr_cozy_squint),
        SHY_BLUSH(R.string.expr_shy_blush),
        SOFT_BLINK(R.string.expr_soft_blink),
        QUIET_HUM(R.string.expr_quiet_hum),
        PEACEFUL_NAP(R.string.expr_peaceful_nap);

        fun getLabel(context: Context): String = context.getString(labelRes)
    }

    @Volatile var expression: Expression = Expression.SIGNATURE_O
    @Volatile var yawDegrees: Float = -17f
    @Volatile var pitchDegrees: Float = 9f
    @Volatile var rollDegrees: Float = 0f
    @Volatile var stretchX: Float = 1f
    @Volatile var stretchY: Float = 1f
    @Volatile var wavePhase: Float = 0f
    @Volatile var blinkProgress: Float = 0f
    @Volatile var tailLagX: Float = 0f
    @Volatile var floatHeightRatio: Float = 0f
    @Volatile var gyroLightX: Float = 0f
    @Volatile var gyroLightY: Float = 0f
    @Volatile var petHeartAlpha: Float = 0f
    @Volatile var modelScale: Float = 1f
    @Volatile var blushBoost: Float = 0f
    @Volatile var lookOffsetX: Float = 0f
    @Volatile var lookOffsetY: Float = 0f
    @Volatile var isDockedEdge: Boolean = false

    private val glView: GLSurfaceView
    private val renderer: ObakeMeshRenderer

    private val spriteLoaderExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ObakeSpriteLoader").apply { isDaemon = true }
    }
    private val spriteReloadQueued = AtomicBoolean(false)
    private val pendingCustomBitmapRef = AtomicReference<Bitmap?>(null)
    @Volatile private var clearCustomTextureFlag = false
    @Volatile private var hasCustomTexture = false
    @Volatile private var customAspectRatio = 1.0f
    @Volatile private var lastCustomExists = false
    @Volatile private var lastCustomModified = -1L

    init {
        renderer = ObakeMeshRenderer()
        glView = GLSurfaceView(context).apply {
            setEGLContextClientVersion(2)
            setEGLConfigChooser(MsaaConfigChooser())
            if (!isPreviewStage) {
                holder.setFormat(PixelFormat.TRANSLUCENT)
                setZOrderOnTop(true)
            }
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        }

        addView(glView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        reloadCustomSprite(force = true)
    }

    fun reloadCustomSprite(force: Boolean = false) {
        val appCtx = context.applicationContext
        val file = File(appCtx.filesDir, "custom_obake.png")
        val exists = file.exists()
        val modified = if (exists) file.lastModified() else -1L
        if (!force && exists == lastCustomExists && (!exists || modified == lastCustomModified)) {
            return
        }
        lastCustomExists = exists
        lastCustomModified = modified

        if (spriteLoaderExecutor.isShutdown) return
        if (!force && !spriteReloadQueued.compareAndSet(false, true)) {
            return
        }

        spriteLoaderExecutor.execute {
            spriteReloadQueued.set(false)
            val currentFile = File(appCtx.filesDir, "custom_obake.png")
            if (currentFile.exists()) {
                val bmp = runCatching { BitmapFactory.decodeFile(currentFile.absolutePath) }.getOrNull()
                if (bmp != null) {
                    customAspectRatio = (bmp.width.toFloat() / bmp.height.coerceAtLeast(1).toFloat())
                        .coerceIn(0.4f, 2.5f)
                    val previous = pendingCustomBitmapRef.getAndSet(bmp)
                    if (previous != null && previous !== bmp && !previous.isRecycled) {
                        previous.recycle()
                    }
                    clearCustomTextureFlag = false
                    hasCustomTexture = true
                    glView.post { glView.requestRender() }
                }
            } else {
                val previous = pendingCustomBitmapRef.getAndSet(null)
                if (previous != null && !previous.isRecycled) {
                    previous.recycle()
                }
                customAspectRatio = 1.0f
                clearCustomTextureFlag = true
                hasCustomTexture = false
                glView.post { glView.requestRender() }
            }
        }
    }

    fun requestFrame() {
        glView.requestRender()
    }

    fun onHostResume() {
        glView.onResume()
        glView.requestRender()
    }

    fun onHostPause() {
        glView.onPause()
    }

    fun releaseResources() {
        spriteLoaderExecutor.shutdownNow()
        val leftover = pendingCustomBitmapRef.getAndSet(null)
        if (leftover != null && !leftover.isRecycled) {
            leftover.recycle()
        }
        glView.queueEvent {
            renderer.releaseGlObjects()
        }
    }

    private class MsaaConfigChooser : GLSurfaceView.EGLConfigChooser {
        override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
            val msaaSpec = intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_DEPTH_SIZE, 16,
                EGL10.EGL_RENDERABLE_TYPE, 4,
                EGL10.EGL_SAMPLE_BUFFERS, 1,
                EGL10.EGL_SAMPLES, 4,
                EGL10.EGL_NONE
            )
            val numConfigs = IntArray(1)
            val configs = arrayOfNulls<EGLConfig>(1)
            if (egl.eglChooseConfig(display, msaaSpec, configs, 1, numConfigs) && numConfigs[0] > 0 && configs[0] != null) {
                return configs[0]!!
            }

            val fallbackSpec = intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_DEPTH_SIZE, 16,
                EGL10.EGL_RENDERABLE_TYPE, 4,
                EGL10.EGL_NONE
            )
            egl.eglChooseConfig(display, fallbackSpec, configs, 1, numConfigs)
            return configs[0] ?: throw IllegalStateException("No compatible EGLConfig found")
        }
    }

    private inner class ObakeMeshRenderer : GLSurfaceView.Renderer {
        private var backdropProgram = 0
        private var meshProgram = 0

        private var bPosLoc = -1
        private var bResLoc = -1
        private var bExtraLoc = -1
        private var bTimeLoc = -1

        private var mPosLoc = -1
        private var mNormLoc = -1
        private var mMetaLoc = -1
        private var mMvpLoc = -1
        private var mModelLoc = -1
        private var mOutlineLoc = -1
        private var mDeformLoc = -1
        private var mFaceLoc = -1
        private var mGyroLoc = -1
        private var mLookLoc = -1
        private var mCustomTexLoc = -1
        private var mCustomAspectLoc = -1

        private var vboId = 0
        private var iboId = 0
        private var customTexId = 0
        private var indexCount = 0

        private var viewportW = 1
        private var viewportH = 1

        private val projMatrix = FloatArray(16)
        private val viewMatrix = FloatArray(16)
        private val modelMatrix = FloatArray(16)
        private val mvpMatrix = FloatArray(16)
        private val tempMatrix = FloatArray(16)

        private val quadBuffer: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
                position(0)
            }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            if (isPreviewStage) {
                GLES20.glClearColor(0.075f, 0.067f, 0.133f, 1f)
            } else {
                GLES20.glClearColor(0f, 0f, 0f, 0f)
            }
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)

            backdropProgram = createProgram(BACKDROP_VS, BACKDROP_FS)
            if (backdropProgram != 0) {
                bPosLoc = GLES20.glGetAttribLocation(backdropProgram, "aPos")
                bResLoc = GLES20.glGetUniformLocation(backdropProgram, "uResolution")
                bExtraLoc = GLES20.glGetUniformLocation(backdropProgram, "uExtra")
                bTimeLoc = GLES20.glGetUniformLocation(backdropProgram, "uTime")
            }

            meshProgram = createProgram(MESH_VS, MESH_FS)
            if (meshProgram != 0) {
                mPosLoc = GLES20.glGetAttribLocation(meshProgram, "aPos")
                mNormLoc = GLES20.glGetAttribLocation(meshProgram, "aNormal")
                mMetaLoc = GLES20.glGetAttribLocation(meshProgram, "aMeta")
                mMvpLoc = GLES20.glGetUniformLocation(meshProgram, "uMVP")
                mModelLoc = GLES20.glGetUniformLocation(meshProgram, "uModel")
                mOutlineLoc = GLES20.glGetUniformLocation(meshProgram, "uOutline")
                mDeformLoc = GLES20.glGetUniformLocation(meshProgram, "uDeform")
                mFaceLoc = GLES20.glGetUniformLocation(meshProgram, "uFace")
                mGyroLoc = GLES20.glGetUniformLocation(meshProgram, "uGyro")
                mLookLoc = GLES20.glGetUniformLocation(meshProgram, "uLook")
                mCustomTexLoc = GLES20.glGetUniformLocation(meshProgram, "uCustomTex")
                mCustomAspectLoc = GLES20.glGetUniformLocation(meshProgram, "uCustomAspect")
            }

            buildSculptedObakeMesh()
            customTexId = 0
            if (hasCustomTexture && pendingCustomBitmapRef.get() == null) {
                reloadCustomSprite(force = true)
            }
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            viewportW = max(width, 1)
            viewportH = max(height, 1)
            GLES20.glViewport(0, 0, viewportW, viewportH)

            val aspect = viewportW.toFloat() / viewportH.toFloat()
            val fovDeg = if (isPreviewStage) 33f else 31f
            Matrix.perspectiveM(projMatrix, 0, fovDeg, aspect, 0.5f, 12f)
            val camZ = if (isPreviewStage) 2.86f else 2.64f
            Matrix.setLookAtM(
                viewMatrix, 0,
                0f, 0.22f, camZ,
                0f, 0.04f, 0f,
                0f, 1f, 0f
            )
        }

        private fun syncCustomTextureIfNeeded() {
            if (clearCustomTextureFlag) {
                clearCustomTextureFlag = false
                if (customTexId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(customTexId), 0)
                    customTexId = 0
                }
            }
            val bmp = pendingCustomBitmapRef.getAndSet(null) ?: return
            if (bmp.isRecycled) return

            if (customTexId == 0) {
                val ids = IntArray(1)
                GLES20.glGenTextures(1, ids, 0)
                customTexId = ids[0]
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, customTexId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            bmp.recycle()
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
            if (backdropProgram == 0 || meshProgram == 0 || indexCount == 0) return

            syncCustomTextureIfNeeded()

            // 1. Frosted Liquid Glass Orb (Preview) + Hitodama Orbs + Contact Shadow + Floating Hearts
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)
            GLES20.glDisable(GLES20.GL_CULL_FACE)
            GLES20.glDepthMask(false)

            GLES20.glUseProgram(backdropProgram)
            GLES20.glUniform2f(bResLoc, viewportW.toFloat(), viewportH.toFloat())
            val shadowVisibility = if (isPreviewStage) {
                0f
            } else if (isDockedEdge) {
                1f
            } else {
                floatHeightRatio.coerceIn(0f, 1f)
            }
            GLES20.glUniform4f(
                bExtraLoc,
                if (isPreviewStage) 1f else 0f,
                shadowVisibility,
                petHeartAlpha,
                if (isDockedEdge) 1f else 0f
            )
            GLES20.glUniform1f(bTimeLoc, wavePhase)
            GLES20.glEnableVertexAttribArray(bPosLoc)
            GLES20.glVertexAttribPointer(bPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadBuffer)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(bPosLoc)

            // 2. Compute 3D Model-View-Projection Matrix
            Matrix.setIdentityM(modelMatrix, 0)
            Matrix.translateM(modelMatrix, 0, 0f, -0.04f, 0f)
            Matrix.rotateM(modelMatrix, 0, rollDegrees, 0f, 0f, 1f)
            Matrix.rotateM(modelMatrix, 0, pitchDegrees, 1f, 0f, 0f)
            Matrix.rotateM(modelMatrix, 0, yawDegrees, 0f, 1f, 0f)
            val sx = (stretchX * modelScale).coerceIn(0.55f, 1.45f)
            val sy = (stretchY * modelScale).coerceIn(0.55f, 1.45f)
            Matrix.scaleM(modelMatrix, 0, sx, sy, sx)

            Matrix.multiplyMM(tempMatrix, 0, viewMatrix, 0, modelMatrix, 0)
            Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, tempMatrix, 0)

            GLES20.glEnable(GLES20.GL_DEPTH_TEST)
            GLES20.glDepthMask(true)
            GLES20.glEnable(GLES20.GL_CULL_FACE)

            GLES20.glUseProgram(meshProgram)
            GLES20.glUniformMatrix4fv(mMvpLoc, 1, false, mvpMatrix, 0)
            GLES20.glUniformMatrix4fv(mModelLoc, 1, false, modelMatrix, 0)
            GLES20.glUniform3f(mDeformLoc, wavePhase, tailLagX, (stretchY - 1f).coerceIn(-0.35f, 0.35f))
            GLES20.glUniform4f(
                mFaceLoc,
                expression.ordinal.toFloat(),
                blinkProgress,
                blushBoost,
                if (customTexId != 0) 1f else 0f
            )
            GLES20.glUniform2f(mGyroLoc, gyroLightX, gyroLightY)
            GLES20.glUniform2f(mLookLoc, lookOffsetX, lookOffsetY)
            GLES20.glUniform1f(mCustomAspectLoc, customAspectRatio)

            if (customTexId != 0) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, customTexId)
                GLES20.glUniform1i(mCustomTexLoc, 0)
            }

            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vboId)
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, iboId)

            val stride = 9 * 4
            GLES20.glEnableVertexAttribArray(mPosLoc)
            GLES20.glVertexAttribPointer(mPosLoc, 3, GLES20.GL_FLOAT, false, stride, 0)

            GLES20.glEnableVertexAttribArray(mNormLoc)
            GLES20.glVertexAttribPointer(mNormLoc, 3, GLES20.GL_FLOAT, false, stride, 3 * 4)

            GLES20.glEnableVertexAttribArray(mMetaLoc)
            GLES20.glVertexAttribPointer(mMetaLoc, 3, GLES20.GL_FLOAT, false, stride, 6 * 4)

            // Pass A: Viewport-Adaptive Valley-Attenuated #23110D Espresso Ink Outline
            GLES20.glDepthFunc(GLES20.GL_LESS)
            GLES20.glCullFace(GLES20.GL_FRONT)
            val minDimPx = min(viewportW, viewportH).toFloat().coerceAtLeast(48f)
            val hullWidth = if (isPreviewStage) {
                0.0205f
            } else {
                (5.0f / minDimPx).coerceIn(0.023f, 0.044f)
            }
            GLES20.glUniform2f(mOutlineLoc, 1f, hullWidth)
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, indexCount, GLES20.GL_UNSIGNED_INT, 0)

            // Pass B: Solid Matte-Clay 3D Chibi Yokai + Facial Features / 3D Decal
            GLES20.glDepthFunc(GLES20.GL_LEQUAL)
            GLES20.glCullFace(GLES20.GL_BACK)
            GLES20.glUniform2f(mOutlineLoc, 0f, 0f)
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, indexCount, GLES20.GL_UNSIGNED_INT, 0)

            GLES20.glDisableVertexAttribArray(mPosLoc)
            GLES20.glDisableVertexAttribArray(mNormLoc)
            GLES20.glDisableVertexAttribArray(mMetaLoc)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0)
            if (customTexId != 0) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            }
            GLES20.glDisable(GLES20.GL_CULL_FACE)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        }

        fun releaseGlObjects() {
            if (vboId != 0) {
                GLES20.glDeleteBuffers(1, intArrayOf(vboId), 0)
                vboId = 0
            }
            if (iboId != 0) {
                GLES20.glDeleteBuffers(1, intArrayOf(iboId), 0)
                iboId = 0
            }
            if (customTexId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(customTexId), 0)
                customTexId = 0
            }
            if (backdropProgram != 0) {
                GLES20.glDeleteProgram(backdropProgram)
                backdropProgram = 0
            }
            if (meshProgram != 0) {
                GLES20.glDeleteProgram(meshProgram)
                meshProgram = 0
            }
        }

        private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
            val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        private fun smootherstep(edge0: Float, edge1: Float, x: Float): Float {
            val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
            return t * t * t * (t * (t * 6f - 15f) + 10f)
        }

        private fun gaussian(x: Float, center: Float, sigma: Float): Float {
            val d = (x - center) / sigma
            return kotlin.math.exp(-0.5f * d * d)
        }

        /**
         * Evaluates C2-continuous spine-lofted chibi yokai body for meridian v in [0, 1] and azimuth phi in [0, 2*PI].
         * Features: rounded dome crown, chubby lower cheeks (v 0.20..0.34), soft neck waist (y ~ -0.02, r ~ 0.285),
         * organic cloak swell, and tapered S-curve pointed spirit tail (y = -0.46, z = -0.23, slight +X curl).
         */
        private fun evalObakeBodySurface(v: Float, phi: Float): FloatArray {
            val neckV = 0.42f
            val spineY: Float
            if (v <= neckV) {
                val uHead = v / neckV
                spineY = -0.02f + 0.54f * cos(uHead * (PI.toFloat() * 0.5f))
            } else {
                val t = ((v - neckV) / (1f - neckV)).coerceIn(0f, 1f)
                val t2 = t * t
                val t3 = t2 * t
                val h00 = 2f * t3 - 3f * t2 + 1f
                val h10 = t3 - 2f * t2 + t
                val h01 = -2f * t3 + 3f * t2
                val h11 = t3 - t2
                spineY = h00 * (-0.02f) + h10 * (-1.17f) + h01 * (-0.46f) + h11 * (-0.12f)
            }

            val tailCurve = smootherstep(0.40f, 1.0f, v)
            val spineZ = -0.23f * tailCurve.pow(1.45f) + 0.028f * sin(tailCurve * PI.toFloat())
            val spineX = 0.082f * tailCurve.pow(1.65f)

            // Cross-section radial profile: rounded crown -> chubby cheeks -> neck waist -> cloak swell -> tapered tip
            val crownOpen = sin((min(v / 0.27f, 1f)) * (PI.toFloat() * 0.5f))
            val neckPinch = gaussian(v, 0.42f, 0.075f)
            val cloakSwell = gaussian(v, 0.59f, 0.135f)
            val tailTaper = (1f - smootherstep(0.56f, 1.0f, v)).pow(0.84f)

            var baseR = (0.352f * crownOpen - 0.072f * neckPinch + 0.048f * cloakSwell) * tailTaper
            baseR = max(baseR, 0f)

            // Chubby lower cheeks around v in [0.20..0.34]
            val cheekBand = gaussian(v, 0.275f, 0.052f)
            val sinPhi = sin(phi)
            val cosPhi = cos(phi)
            val lateralCheek = sinPhi * sinPhi
            val frontBias = 0.65f + 0.35f * cosPhi
            val cheekBulge = cheekBand * (0.032f * lateralCheek * frontBias)

            // Subtle organic cloak drapery folds on mid-body (fades out cleanly before pointed tail tip)
            val cloakBand = smoothstep(0.42f, 0.54f, v) * (1f - smoothstep(0.74f, 0.94f, v))
            val primaryWave = 3.0f * phi + 0.42f
            val secondaryWave = 2.0f * phi - 0.35f
            val radialDrape = cloakBand * (0.028f * cos(primaryWave) + 0.009f * sin(secondaryWave))

            val rx = baseR + cheekBulge + radialDrape
            val rz = baseR * 0.94f + cheekBulge * 0.55f + radialDrape * 0.88f

            val x = spineX + rx * sinPhi
            val z = spineZ + rz * cosPhi
            val y = spineY

            val flexFactor = smootherstep(0.36f, 1.0f, v)
            val valley = (0.5f - 0.5f * cos(primaryWave)).coerceIn(0f, 1f)
            val neckAo = 0.08f * neckPinch
            val ao = (1.0f - cloakBand * (0.28f * valley + 0.08f) - neckAo).coerceIn(0.55f, 1.0f)

            return floatArrayOf(x, y, z, flexFactor, ao)
        }

        /**
         * Evaluates articulated chibi mitten arm surface (side = -1f for left, +1f for right).
         * Root anchored inside shoulder (x = +/-0.23, y = -0.035) extending to rounded mitten tip (x = +/-0.46, y = -0.105).
         */
        private fun evalMittenArmSurface(side: Float, u: Float, theta: Float): FloatArray {
            val uClamped = u.coerceIn(0f, 1f)
            val cx = side * (0.225f + 0.235f * uClamped)
            val cy = -0.032f - 0.073f * uClamped.pow(1.15f)
            val cz = 0.030f + 0.048f * sin(uClamped * PI.toFloat() * 0.72f)

            // Plush mitten capsule profile with smooth closed tips at u=0 and u=1
            val tipCap = sqrt(max(0f, 1f - ((uClamped - 0.32f) / 0.68f).coerceAtLeast(0f).pow(2)))
            val rootCap = smoothstep(-0.02f, 0.14f, uClamped)
            val mittenPuff = 1f + 0.14f * gaussian(uClamped, 0.66f, 0.22f)
            val rCross = 0.072f * tipCap * rootCap * mittenPuff
            val rY = rCross * 0.92f
            val rZ = rCross * 1.05f

            val cosT = cos(theta)
            val sinT = sin(theta)

            // Tangent along arm centerline for orthogonal cross-section frame
            val tx = side * 0.235f
            val ty = -0.078f
            val tLen = sqrt(tx * tx + ty * ty).coerceAtLeast(1e-5f)
            val ux = -ty / tLen
            val uy = tx / tLen

            val radialInPlane = rY * cosT
            val x = cx + ux * radialInPlane
            val y = cy + uy * radialInPlane
            val z = cz + rZ * sinT

            val flexFactor = smoothstep(0.12f, 1.0f, uClamped)
            val ao = (0.64f + 0.36f * smoothstep(0.05f, 0.45f, uClamped)).coerceIn(0.55f, 1.0f)
            return floatArrayOf(x, y, z, flexFactor, ao)
        }

        /**
         * Evaluates tapered crown spirit wisp atop the head (y = +0.48..0.70) with graceful backward & lateral curve.
         */
        private fun evalCrownWispSurface(u: Float, theta: Float): FloatArray {
            val uClamped = u.coerceIn(0f, 1f)
            val cx = 0.034f * sin(uClamped * PI.toFloat() * 1.15f)
            val cy = 0.475f + 0.225f * uClamped
            val cz = -0.015f - 0.115f * uClamped.pow(1.42f)

            val rootCap = smoothstep(-0.02f, 0.14f, uClamped)
            val tipTaper = (1f - uClamped).pow(0.80f)
            val r = 0.066f * rootCap * tipTaper

            val x = cx + r * sin(theta)
            val z = cz + r * cos(theta)
            val y = cy

            val flexFactor = uClamped.pow(1.30f)
            val ao = (0.72f + 0.28f * smoothstep(0.0f, 0.38f, uClamped)).coerceIn(0.55f, 1.0f)
            return floatArrayOf(x, y, z, flexFactor, ao)
        }

        private fun appendParametricSurface(
            rings: Int,
            sectors: Int,
            partId: Float,
            flipWinding: Boolean,
            vertsList: FloatArray,
            startVertOffset: Int,
            indicesList: IntArray,
            startIdxOffset: Int,
            evalFn: (u: Float, phi: Float) -> FloatArray
        ): Pair<Int, Int> {
            val strideFloats = 9
            val epsU = 0.0025f
            val epsPhi = 0.0040f
            var vPtr = startVertOffset * strideFloats

            for (i in 0..rings) {
                val u = i.toFloat() / rings.toFloat()
                for (j in 0..sectors) {
                    val phi = (j.toFloat() / sectors.toFloat()) * (2f * PI.toFloat())
                    val p = evalFn(u, phi)

                    val u0 = (u - epsU).coerceAtLeast(0.0005f)
                    val u1 = (u + epsU).coerceAtMost(0.9995f)
                    val pU0 = evalFn(u0, phi)
                    val pU1 = evalFn(u1, phi)

                    val pP0 = evalFn(u.coerceIn(0.001f, 0.999f), phi - epsPhi)
                    val pP1 = evalFn(u.coerceIn(0.001f, 0.999f), phi + epsPhi)

                    val dux = pU1[0] - pU0[0]
                    val duy = pU1[1] - pU0[1]
                    val duz = pU1[2] - pU0[2]

                    val dpx = pP1[0] - pP0[0]
                    val dpy = pP1[1] - pP0[1]
                    val dpz = pP1[2] - pP0[2]

                    var cx = duy * dpz - duz * dpy
                    var cy = duz * dpx - dux * dpz
                    var cz = dux * dpy - duy * dpx
                    if (flipWinding) {
                        cx = -cx
                        cy = -cy
                        cz = -cz
                    }
                    val len = sqrt(cx * cx + cy * cy + cz * cz).coerceAtLeast(1e-6f)
                    cx /= len
                    cy /= len
                    cz /= len

                    vertsList[vPtr++] = p[0]
                    vertsList[vPtr++] = p[1]
                    vertsList[vPtr++] = p[2]
                    vertsList[vPtr++] = cx
                    vertsList[vPtr++] = cy
                    vertsList[vPtr++] = cz
                    vertsList[vPtr++] = p[3]
                    vertsList[vPtr++] = p[4]
                    vertsList[vPtr++] = partId
                }
            }

            var iPtr = startIdxOffset
            val rowStride = sectors + 1
            for (i in 0 until rings) {
                for (j in 0 until sectors) {
                    val p00 = startVertOffset + i * rowStride + j
                    val p10 = startVertOffset + (i + 1) * rowStride + j
                    val p01 = startVertOffset + i * rowStride + (j + 1)
                    val p11 = startVertOffset + (i + 1) * rowStride + (j + 1)

                    if (!flipWinding) {
                        indicesList[iPtr++] = p00
                        indicesList[iPtr++] = p10
                        indicesList[iPtr++] = p01

                        indicesList[iPtr++] = p01
                        indicesList[iPtr++] = p10
                        indicesList[iPtr++] = p11
                    } else {
                        indicesList[iPtr++] = p00
                        indicesList[iPtr++] = p01
                        indicesList[iPtr++] = p10

                        indicesList[iPtr++] = p01
                        indicesList[iPtr++] = p11
                        indicesList[iPtr++] = p10
                    }
                }
            }

            val nextVertOffset = startVertOffset + (rings + 1) * (sectors + 1)
            return nextVertOffset to iPtr
        }

        private fun buildSculptedObakeMesh() {
            val strideFloats = 9

            val bodyRings = 96
            val bodySectors = 112
            val armRings = 28
            val armSectors = 32
            val wispRings = 32
            val wispSectors = 32

            val bodyVerts = (bodyRings + 1) * (bodySectors + 1)
            val armVerts = (armRings + 1) * (armSectors + 1)
            val wispVerts = (wispRings + 1) * (wispSectors + 1)
            val totalVerts = bodyVerts + armVerts * 2 + wispVerts

            val bodyIndices = bodyRings * bodySectors * 6
            val armIndices = armRings * armSectors * 6
            val wispIndices = wispRings * wispSectors * 6
            val totalIndices = bodyIndices + armIndices * 2 + wispIndices

            val verts = FloatArray(totalVerts * strideFloats)
            val indices = IntArray(totalIndices)

            // 1. Spine-Lofted Chibi Yokai Body + Tapered S-Curve Spirit Tail (partId = 0.0)
            var (vOff, iOff) = appendParametricSurface(
                rings = bodyRings,
                sectors = bodySectors,
                partId = 0.0f,
                flipWinding = false,
                vertsList = verts,
                startVertOffset = 0,
                indicesList = indices,
                startIdxOffset = 0
            ) { v, phi -> evalObakeBodySurface(v, phi) }

            // 2. Left Chibi Mitten Arm (partId = 1.0)
            val resLeftArm = appendParametricSurface(
                rings = armRings,
                sectors = armSectors,
                partId = 1.0f,
                flipWinding = true,
                vertsList = verts,
                startVertOffset = vOff,
                indicesList = indices,
                startIdxOffset = iOff
            ) { u, theta -> evalMittenArmSurface(-1.0f, u, theta) }
            vOff = resLeftArm.first
            iOff = resLeftArm.second

            // 3. Right Chibi Mitten Arm (partId = 2.0)
            val resRightArm = appendParametricSurface(
                rings = armRings,
                sectors = armSectors,
                partId = 2.0f,
                flipWinding = false,
                vertsList = verts,
                startVertOffset = vOff,
                indicesList = indices,
                startIdxOffset = iOff
            ) { u, theta -> evalMittenArmSurface(1.0f, u, theta) }
            vOff = resRightArm.first
            iOff = resRightArm.second

            // 4. Crown Spirit Wisp (partId = 3.0)
            val resWisp = appendParametricSurface(
                rings = wispRings,
                sectors = wispSectors,
                partId = 3.0f,
                flipWinding = false,
                vertsList = verts,
                startVertOffset = vOff,
                indicesList = indices,
                startIdxOffset = iOff
            ) { u, theta -> evalCrownWispSurface(u, theta) }

            indexCount = resWisp.second

            val vBuf = ByteBuffer.allocateDirect(verts.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(verts)
                    position(0)
                }

            val iBuf = ByteBuffer.allocateDirect(indices.size * 4)
                .order(ByteOrder.nativeOrder())
                .asIntBuffer()
                .apply {
                    put(indices)
                    position(0)
                }

            val buffers = IntArray(2)
            GLES20.glGenBuffers(2, buffers, 0)
            vboId = buffers[0]
            iboId = buffers[1]

            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vboId)
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, verts.size * 4, vBuf, GLES20.GL_STATIC_DRAW)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)

            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, iboId)
            GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, indices.size * 4, iBuf, GLES20.GL_STATIC_DRAW)
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0)
        }

        private fun createProgram(vsSrc: String, fsSrc: String): Int {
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

            val linkStatus = IntArray(1)
            GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
            GLES20.glDetachShader(prog, vs)
            GLES20.glDetachShader(prog, fs)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)

            if (linkStatus[0] == 0) {
                GLES20.glDeleteProgram(prog)
                return 0
            }
            return prog
        }

        private fun compileShader(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            val compiled = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
            if (compiled[0] == 0) {
                GLES20.glDeleteShader(shader)
                return 0
            }
            return shader
        }
    }

    companion object {
        private const val BACKDROP_VS = """
            attribute vec2 aPos;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
        """

        private const val BACKDROP_FS = """
            precision highp float;

            uniform vec2 uResolution;
            uniform vec4 uExtra; // x: isPreviewStage, y: floatHeight, z: heartAlpha, w: isDocked
            uniform float uTime;

            float sdHeart2D(vec2 p) {
                p.x = abs(p.x);
                if (p.y + p.x > 1.0) {
                    return sqrt(dot(p - vec2(0.25, 0.75), p - vec2(0.25, 0.75))) - 0.35355;
                }
                return sqrt(min(
                    dot(p - vec2(0.0, 1.0), p - vec2(0.0, 1.0)),
                    dot(p - 0.5 * max(p.x + p.y, 0.0), p - 0.5 * max(p.x + p.y, 0.0))
                )) * sign(p.x - p.y);
            }

            void main() {
                vec2 uv = (gl_FragCoord.xy - 0.5 * uResolution.xy) / min(uResolution.x, uResolution.y);

                vec3 canvasCol = vec3(0.075, 0.067, 0.133); // #131122
                vec3 col = (uExtra.x > 0.5) ? canvasCol : vec3(0.0);
                float alpha = (uExtra.x > 0.5) ? 1.0 : 0.0;

                float orbRadius = 0.482;
                float orbDist = length(uv) - orbRadius;

                // 1. Thick 3D Fresnel Frosted Apple Liquid Glass Orb (Preview Stage)
                if (uExtra.x > 0.5) {
                    float orbMask = smoothstep(0.004, -0.004, orbDist);
                    if (orbMask > 0.001) {
                        vec2 nUV = uv / orbRadius;
                        float r = clamp(length(nUV), 0.0, 1.0);
                        float domeZ = sqrt(max(0.0, 1.0 - r * r));
                        float fresnel = pow(1.0 - domeZ, 2.2);

                        float topLight = clamp(0.55 + nUV.y * 0.36 - nUV.x * 0.28, 0.0, 1.0);
                        vec3 innerGlass = mix(vec3(0.145, 0.142, 0.200), vec3(0.320, 0.318, 0.375), topLight);
                        innerGlass *= mix(0.84, 1.06, domeZ);
                        vec3 rimTint = mix(vec3(0.36, 0.36, 0.43), vec3(0.64, 0.65, 0.72), topLight);
                        vec3 glassCol = mix(innerGlass, rimTint, fresnel * 0.85);
                        col = mix(col, glassCol, orbMask);
                    }
                }

                // 1.2. Soft Ambient Hitodama Spirit Orbs
                float insideOrbMask = (uExtra.x > 0.5) ? smoothstep(0.004, -0.004, orbDist) : 1.0;
                float hitodamaScale = (uExtra.x > 0.5) ? 1.0 : 0.55;
                vec2 hPos1 = vec2(-0.31 + sin(uTime * 0.42) * 0.028, 0.24 + cos(uTime * 0.55) * 0.032);
                vec2 hPos2 = vec2(0.32 + cos(uTime * 0.38) * 0.025, -0.14 + sin(uTime * 0.48) * 0.030);
                float dH1 = length(uv - hPos1);
                float dH2 = length(uv - hPos2);
                float glow1 = (exp(-dH1 * dH1 * 950.0) * 0.42 + exp(-dH1 * dH1 * 180.0) * 0.14) * insideOrbMask * hitodamaScale;
                float glow2 = (exp(-dH2 * dH2 * 1250.0) * 0.34 + exp(-dH2 * dH2 * 230.0) * 0.11) * insideOrbMask * hitodamaScale;
                vec3 hitodamaCol1 = vec3(0.73, 0.90, 0.88);
                vec3 hitodamaCol2 = vec3(0.84, 0.80, 0.98);
                float totalHito = clamp(glow1 + glow2, 0.0, 0.65);
                if (totalHito > 0.002) {
                    vec3 hBlend = (hitodamaCol1 * glow1 + hitodamaCol2 * glow2) / max(glow1 + glow2, 0.0001);
                    col = mix(col, hBlend, totalHito);
                    if (uExtra.x < 0.5) alpha = max(alpha, totalHito * 0.72);
                }

                // 1.5. Docked Edge Visual Indicator (soft sage-silver aura when docked in overlay mode)
                if (uExtra.x < 0.5 && uExtra.w > 0.5) {
                    float dCenter = length(uv);
                    float dockHalo = exp(-pow(max(0.0, dCenter - 0.16), 2.0) * 24.0) * 0.42;
                    float dockRing = smoothstep(0.024, 0.0, abs(dCenter - 0.38)) * 0.48;
                    float dockMask = clamp(dockHalo + dockRing, 0.0, 0.72);
                    vec3 dockTint = vec3(0.655, 0.769, 0.710); // #A7C4B5 sageLive
                    col = mix(col, dockTint, dockMask);
                    alpha = max(alpha, dockMask * 0.85);
                }

                // 2. Grounded Contact Shadow (Only visible when near surface/floor, fades out in mid-air)
                float heightScale = clamp(1.0 - uExtra.y * 1.45, 0.0, 1.0);
                if (heightScale > 0.01) {
                    vec2 shadowCenter = (uExtra.x > 0.5) ? vec2(0.02, -0.345) : vec2(0.0, -0.375);
                    vec2 shadowRad = vec2(0.23 * heightScale, 0.048 * heightScale);
                    vec2 sUV = (uv - shadowCenter) / shadowRad;
                    float sDist = dot(sUV, sUV);
                    float shadowAlpha = exp(-sDist * 1.95) * 0.38 * heightScale;
                    if (uExtra.x > 0.5) {
                        col = mix(col, vec3(0.035, 0.032, 0.062), shadowAlpha * insideOrbMask);
                    } else {
                        col = mix(col, vec3(0.03, 0.025, 0.055), shadowAlpha);
                        alpha = max(alpha, shadowAlpha);
                    }
                }

                // 3. Cute Floating Heart Particles when Petted or Spun
                if (uExtra.z > 0.01) {
                    vec3 inkColor = vec3(0.137, 0.067, 0.051);
                    float lift = (1.0 - uExtra.z) * 0.14;
                    vec2 hUV = (uv - vec2(0.28, 0.25 + lift)) / 0.070;
                    hUV.y = -hUV.y;
                    float hd = sdHeart2D(hUV);
                    float hRim = smoothstep(0.08, 0.04, hd) * uExtra.z;
                    float hFill = smoothstep(0.03, -0.02, hd) * uExtra.z;
                    if (hRim > 0.001) {
                        vec3 heartFillCol = mix(vec3(0.93, 0.45, 0.51), vec3(0.99, 0.69, 0.73), clamp(-hUV.y * 0.5 + 0.5, 0.0, 1.0));
                        vec3 heartCol = mix(inkColor, heartFillCol, hFill);
                        col = mix(col, heartCol, hRim);
                        if (uExtra.x < 0.5) alpha = max(alpha, hRim);
                    }

                    float w2 = clamp((uExtra.z - 0.15) / 0.85, 0.0, 1.0);
                    if (w2 > 0.01) {
                        float lift2 = (1.0 - w2) * 0.17;
                        vec2 hUV2 = (uv - vec2(-0.27, 0.22 + lift2)) / 0.050;
                        hUV2.y = -hUV2.y;
                        float hd2 = sdHeart2D(hUV2);
                        float hRim2 = smoothstep(0.08, 0.04, hd2) * w2;
                        float hFill2 = smoothstep(0.03, -0.02, hd2) * w2;
                        if (hRim2 > 0.001) {
                            vec3 heartCol2 = mix(inkColor, vec3(0.96, 0.56, 0.61), hFill2);
                            col = mix(col, heartCol2, hRim2);
                            if (uExtra.x < 0.5) alpha = max(alpha, hRim2);
                        }
                    }
                }

                // 4. Soft Specular Glass Rim Bevel around Frosted Orb
                if (uExtra.x > 0.5) {
                    float rimBand = smoothstep(0.014, 0.0, abs(orbDist + 0.003));
                    vec2 rimDir = normalize(uv + vec2(0.0001));
                    float topLeftSpec = pow(clamp(dot(rimDir, normalize(vec2(-0.55, 0.83))), 0.0, 1.0), 1.8);
                    float bottomRightSpec = pow(clamp(dot(rimDir, normalize(vec2(0.55, -0.83))), 0.0, 1.0), 2.5) * 0.42;
                    float rimStrength = rimBand * (0.20 + 0.48 * topLeftSpec + 0.22 * bottomRightSpec);
                    col = mix(col, vec3(0.88, 0.89, 0.94), rimStrength);
                }

                gl_FragColor = (uExtra.x > 0.5) ? vec4(col, 1.0) : vec4(col * alpha, alpha);
            }
        """

        private const val MESH_VS = """
            attribute vec3 aPos;
            attribute vec3 aNormal;
            attribute vec3 aMeta; // x: flexFactor, y: bakedCreaseAO, z: partId (0=body, 1=leftArm, 2=rightArm, 3=wisp)

            uniform mat4 uMVP;
            uniform mat4 uModel;
            uniform vec2 uOutline; // x: isOutlinePass (1.0/0.0), y: worldThickness
            uniform vec3 uDeform;  // x: wavePhase, y: tailLagX, z: jumpLift
            uniform vec4 uFace;    // x: exprIdx, y: blinkProgress, z: blushBoost, w: hasCustomTex

            varying vec3 vLocalPos;
            varying vec3 vWorldNormal;
            varying float vCreaseAO;
            varying float vPartId;

            void main() {
                float flex = aMeta.x;
                float flex2 = flex * flex;
                float partId = aMeta.z;

                vec3 p = aPos;

                if (partId < 0.5) {
                    // Main spine-lofted body & tapered S-curve spirit tail
                    float clothRipple = flex2 * 0.010 * sin(p.x * 8.5 + uDeform.x) * cos(p.z * 6.0 - uDeform.x * 0.7);
                    p.y += clothRipple;

                    float tailDir = clamp(uDeform.y, -1.0, 1.0);
                    float tailBend = flex2 * (tailDir * 0.145 + sin(uDeform.x * 0.85) * 0.018);
                    p.x += tailBend;
                    p.z -= abs(tailDir) * flex2 * 0.032;
                } else if (partId < 2.5) {
                    // Articulated chibi mitten arms (1.0 = Left -X, 2.0 = Right +X)
                    float side = (partId < 1.5) ? -1.0 : 1.0;
                    float phase = (partId < 1.5) ? 0.0 : 3.14159;
                    float hoverSwing = sin(uDeform.x * 0.95 + phase) * 0.024 * flex;
                    float jumpLift = clamp(uDeform.z, -0.25, 0.35) * 0.24 * flex;
                    p.y += hoverSwing + jumpLift;
                    p.z += cos(uDeform.x * 0.95 + phase) * 0.016 * flex;

                    // Cup mitten hands gently toward cheeks during SHY_BLUSH / PEEKABOO (exprIdx == 4)
                    float shyMask = (uFace.x > 3.5 && uFace.x < 4.5) ? 1.0 : 0.0;
                    if (shyMask > 0.5) {
                        p.x -= side * 0.105 * flex;
                        p.y += 0.095 * flex;
                        p.z += 0.115 * flex;
                    }
                } else {
                    // Crown spirit wisp (partId == 3.0)
                    float tailDir = clamp(uDeform.y, -1.0, 1.0);
                    p.x += flex * (sin(uDeform.x * 1.15) * 0.034 + tailDir * 0.072);
                    p.z += flex * (cos(uDeform.x * 0.95) * 0.020 - abs(tailDir) * 0.022);
                }

                vLocalPos = p;
                vCreaseAO = aMeta.y;
                vPartId = partId;
                vWorldNormal = normalize(mat3(uModel) * aNormal);

                if (uOutline.x > 0.5) {
                    // Attenuate outline extrusion inside deep concave drape valleys & joints to prevent self-intersection
                    float valleyGuard = mix(0.28, 1.0, smoothstep(0.62, 0.96, aMeta.y));
                    p += aNormal * (uOutline.y * valleyGuard);
                }

                gl_Position = uMVP * vec4(p, 1.0);
            }
        """

        private const val MESH_FS = """
            #ifdef GL_OES_standard_derivatives
            #extension GL_OES_standard_derivatives : enable
            #endif
            precision highp float;

            varying vec3 vLocalPos;
            varying vec3 vWorldNormal;
            varying float vCreaseAO;
            varying float vPartId;

            uniform vec2 uOutline; // x: isOutlinePass, y: thickness
            uniform vec4 uFace;    // x: exprIdx, y: blinkProgress, z: blushBoost, w: hasCustomTex
            uniform vec2 uGyro;    // x: tiltX, y: tiltY
            uniform vec2 uLook;    // x: eyeLookX, y: eyeLookY
            uniform sampler2D uCustomTex;
            uniform float uCustomAspect;

            mat2 rot2(float a) {
                float c = cos(a);
                float s = sin(a);
                return mat2(c, -s, s, c);
            }

            float sdEllipse2D(vec2 p, vec2 r) {
                vec2 q = p / r;
                float k0 = length(q);
                float k1 = length(p / (r * r));
                return k0 * (k0 - 1.0) / max(k1, 0.0001);
            }

            float sdArc2D(vec2 p, float radius, float aperture, float thickness) {
                p.x = abs(p.x);
                vec2 sc = vec2(sin(aperture), cos(aperture));
                float l = (sc.y * p.x > sc.x * p.y) ? length(p - sc * radius) : abs(length(p) - radius);
                return l - thickness;
            }

            float aaMask(float d) {
                #ifdef GL_OES_standard_derivatives
                float w = max(fwidth(d) * 0.85, 0.0012);
                #else
                float w = 0.0025;
                #endif
                return 1.0 - smoothstep(-w, w, d);
            }

            void main() {
                vec3 inkColor = vec3(0.137, 0.067, 0.051); // #23110D deep espresso ink

                // Pass A: Crisp constant-width inverted-hull outline
                if (uOutline.x > 0.5) {
                    gl_FragColor = vec4(inkColor, 1.0);
                    return;
                }

                // Pass B: Sculpted 3D Studio Matte Toy-Clay Shading
                vec3 N = normalize(vWorldNormal);
                vec3 keyDir = normalize(vec3(-0.48 + uGyro.x * 0.30, 0.72 + uGyro.y * 0.24, 0.50));
                vec3 fillDir = normalize(vec3(0.55, -0.35, 0.40));
                vec3 rimDir = normalize(vec3(-0.20, 0.35, -0.88));

                float diffKey = max(dot(N, keyDir), 0.0);
                float wrapDiff = clamp((dot(N, keyDir) + 0.42) / 1.42, 0.0, 1.0);
                float fillLight = max(dot(N, fillDir), 0.0);
                float backRim = max(dot(N, rimDir), 0.0);

                // Rich 3D Dimensional Warm Ivory-to-Taupe Toy Clay Palette
                vec3 crownHighlight = vec3(1.000, 0.992, 0.976); // #FFFDF9
                vec3 ivoryCore      = vec3(0.968, 0.929, 0.890); // #F7EDE3
                vec3 warmTaupe      = vec3(0.835, 0.768, 0.714); // #D5C4B6
                vec3 deepCrease     = vec3(0.695, 0.615, 0.562); // #B19D8F

                vec3 clayCol = mix(deepCrease, warmTaupe, smoothstep(0.0, 0.42, wrapDiff));
                clayCol = mix(clayCol, ivoryCore, smoothstep(0.38, 0.78, wrapDiff));
                clayCol = mix(clayCol, crownHighlight, smoothstep(0.78, 0.98, diffKey));

                // Sculpted ambient occlusion inside cloak drape valleys, neck & shoulder joints
                clayCol *= mix(0.64, 1.0, vCreaseAO);

                // Warm studio bounce & soft rim separation
                clayCol += vec3(0.94, 0.86, 0.79) * (0.045 * (1.0 - diffKey) * fillLight);
                clayCol += vec3(0.98, 0.95, 0.92) * (0.040 * backRim);

                // Front-hemisphere smooth fade guard on main body (partId < 0.5)
                float frontFade = (vPartId < 0.5) ? smoothstep(0.03, 0.14, vLocalPos.z) : 0.0;

                if (frontFade > 0.001) {
                    if (uFace.w > 0.5) {
                        // Aspect-preserving 3D projection of custom PNG decal onto front body
                        float aspect = max(uCustomAspect, 0.25);
                        float spanX = (aspect >= 1.0) ? 0.56 : 0.56 * aspect;
                        float spanY = (aspect >= 1.0) ? (0.56 / aspect) : 0.56;
                        vec2 texUV = vec2(
                            (vLocalPos.x / spanX) + 0.5,
                            0.5 - ((vLocalPos.y - 0.11) / spanY)
                        );
                        if (texUV.x >= 0.0 && texUV.x <= 1.0 && texUV.y >= 0.0 && texUV.y <= 1.0) {
                            vec4 decal = texture2D(uCustomTex, texUV);
                            float shadeFactor = clamp(0.78 + 0.30 * wrapDiff, 0.72, 1.08);
                            clayCol = mix(clayCol, decal.rgb * shadeFactor, decal.a * frontFade);
                        }
                    } else {
                        float expr = uFace.x;
                        float blinkScale = clamp(1.0 - uFace.y, 0.12, 1.0);
                        vec2 gazeShift = uLook * 0.024;

                        // Soft cheek blush
                        float isBlushExpr = ((expr > 2.5 && expr < 3.5) || (expr > 3.5 && expr < 4.5)) ? 1.0 : 0.0;
                        float totalBlush = max(isBlushExpr * (expr > 3.5 ? 0.52 : 0.36), uFace.z * 0.52);
                        if (totalBlush > 0.01) {
                            float dBL = length((vLocalPos.xy - vec2(-0.215, 0.068) - gazeShift * 0.4) / vec2(0.068, 0.036));
                            float dBR = length((vLocalPos.xy - vec2(0.210, 0.058) - gazeShift * 0.4) / vec2(0.068, 0.036));
                            float blushMask = exp(-min(dBL, dBR) * 2.2) * totalBlush * frontFade;
                            clayCol = mix(clayCol, vec3(0.94, 0.53, 0.50), blushMask);
                        }

                        // Tilted Left & Right Eye Coordinates with live Look-At offset
                        vec2 lEyeP = rot2(0.26) * (vLocalPos.xy - vec2(-0.145, 0.155) - gazeShift);
                        vec2 rEyeP = rot2(-0.26) * (vLocalPos.xy - vec2(0.142, 0.142) - gazeShift);

                        float eyeMask = 0.0;
                        float catchlightMask = 0.0;
                        if (expr > 2.5 && expr < 3.5) {
                            float dL = sdArc2D(lEyeP - vec2(0.0, -0.010), 0.044, 1.05, 0.0125);
                            float dR = sdArc2D(rEyeP - vec2(0.0, -0.010), 0.044, 1.05, 0.0125);
                            eyeMask = aaMask(min(dL, dR));
                        } else if ((expr > 4.5 && expr < 5.5) || expr > 6.5) {
                            vec2 lLid = vec2(lEyeP.x, -lEyeP.y + 0.010);
                            vec2 rLid = vec2(rEyeP.x, -rEyeP.y + 0.010);
                            float dL = sdArc2D(lLid, 0.044, 1.05, 0.0125);
                            float dR = sdArc2D(rLid, 0.044, 1.05, 0.0125);
                            eyeMask = aaMask(min(dL, dR));
                        } else {
                            float curiousBoost = (expr > 1.5 && expr < 2.5) ? 1.13 : 1.0;
                            vec2 eyeRad = vec2(0.056 * curiousBoost, 0.043 * curiousBoost * blinkScale);
                            float dL = sdEllipse2D(lEyeP, eyeRad);
                            float dR = sdEllipse2D(rEyeP, eyeRad);
                            eyeMask = aaMask(min(dL, dR));

                            // Ivory specular catchlight (#FFFDF9) inside pupils tracking look direction
                            if (blinkScale > 0.45) {
                                vec2 specOffset1 = vec2(-0.017, 0.013 * blinkScale);
                                vec2 specOffset2 = vec2(0.017, -0.011 * blinkScale);
                                float c1L = length(lEyeP - specOffset1) - 0.0135 * curiousBoost;
                                float c1R = length(rEyeP - specOffset1) - 0.0135 * curiousBoost;
                                float c2L = length(lEyeP - specOffset2) - 0.0065 * curiousBoost;
                                float c2R = length(rEyeP - specOffset2) - 0.0065 * curiousBoost;
                                float specRaw = aaMask(min(min(c1L, c1R), min(c2L, c2R)));
                                catchlightMask = specRaw * eyeMask;
                            }
                        }
                        vec3 eyeCol = mix(inkColor, vec3(0.245, 0.135, 0.105), smoothstep(0.15, 0.85, wrapDiff) * 0.45);
                        clayCol = mix(clayCol, eyeCol, eyeMask * frontFade);
                        clayCol = mix(clayCol, crownHighlight, catchlightMask * frontFade * 0.96);

                        // Mouth Coordinates
                        vec2 mP = vLocalPos.xy - vec2(-0.002, 0.045) - gazeShift * 0.65;
                        if ((expr > 0.5 && expr < 1.5) || (expr > 2.5 && expr < 3.5)) {
                            vec2 smP = vec2(mP.x, -mP.y + 0.012);
                            float smileD = sdArc2D(smP, 0.044, 0.96, 0.0125);
                            clayCol = mix(clayCol, inkColor, aaMask(smileD) * frontFade);
                        } else if (expr > 5.5 && expr < 6.5) {
                            vec2 wL = vec2(mP.x + 0.021, -mP.y + 0.007);
                            vec2 wR = vec2(mP.x - 0.021, -mP.y + 0.007);
                            float humD = min(sdArc2D(wL, 0.023, 1.15, 0.011), sdArc2D(wR, 0.023, 1.15, 0.011));
                            clayCol = mix(clayCol, inkColor, aaMask(humD) * frontFade);
                        } else {
                            float mScale = 1.0;
                            if (expr > 1.5 && expr < 2.5) mScale = 0.78;
                            else if (expr > 3.5 && expr < 4.5) mScale = 0.80;
                            else if (expr > 6.5) mScale = 0.72;

                            vec2 coreRad = vec2(0.062 * mScale, 0.036 * mScale);
                            float coreD = sdEllipse2D(mP, coreRad);
                            float rimD = coreD - 0.013;

                            float rimMask = aaMask(rimD) * frontFade;
                            float coreMask = aaMask(coreD) * frontFade;
                            vec3 coralPink = vec3(0.933, 0.545, 0.525); // #EE8B86

                            clayCol = mix(clayCol, inkColor, rimMask);
                            clayCol = mix(clayCol, coralPink, coreMask);
                        }
                    }
                }

                gl_FragColor = vec4(clayCol, 1.0);
            }
        """
    }
}
