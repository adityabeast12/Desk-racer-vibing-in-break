package com.example.render

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import com.example.game.DynamicHazardKind
import com.example.game.GameConstants
import com.example.game.GameMode
import com.example.game.ItemType
import com.example.game.KartBodyType
import com.example.game.ProjectileKind
import com.example.game.PropKind
import com.example.game.RacePhase
import com.example.game.RenderDynamicHazardSnapshot
import com.example.game.RenderGhostSnapshot
import com.example.game.RenderKartSnapshot
import com.example.game.SplineSample
import com.example.game.Track
import com.example.game.TrackDecal
import com.example.game.TrackJsonLoader
import com.example.game.TrackProp
import com.example.game.Tracks
import com.example.game.WorldRenderSnapshot
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class GameRenderer(
    private val snapshotRef: AtomicReference<WorldRenderSnapshot>,
    private val appContext: Context? = null
) : GLSurfaceView.Renderer {

    private companion object {
        const val PASS_MAIN = 0; const val PASS_SHADOW = 1; const val PASS_MIRROR = 2
        const val MIRROR_Y = 0.02f
        /** 0 below 92 % of top speed, ramping to 1 at boost speed. */
        fun blurAmount(speed: Float): Float = ((speed / GameConstants.TOP_SPEED - 0.92f) / 0.33f).coerceIn(0f, 1f)
    }

    @Volatile
    var allowHighParticles: Boolean = true

    @Volatile
    var allowContactShadows: Boolean = true

    /** Accessibility: the Reduced motion setting also removes motion blur. */
    @Volatile
    var reducedMotion: Boolean = false

    @Volatile
    var allowPostFx: Boolean = true

    /**
     * Part D2: 0 = Low (normal maps off), 1 = Medium (strength 0.8), 2 = High (strength 1.0)
     */
    @Volatile
    var qualityLevel: Int = 2

    // ---- v7.5 adaptive graphics ----
    @Volatile var budget: RenderBudget = RenderBudget.of(RenderBudget.MAX_LEVEL)
        private set
    /** Non-null in AUTO mode. Set from the UI thread; read on the GL thread. */
    @Volatile var governor: PerfGovernor? = null
    /** What the display + user setting allow (Hz), before any governor cap. */
    @Volatile var userTargetHz: Float = 60f
    /** GL-thread callback: budget or governor refresh cap changed (apply resolution / refresh on UI thread). */
    @Volatile var onBudgetChanged: ((RenderBudget, Float) -> Unit)? = null
    /** GL-thread callback with the GPU name once the context exists. */
    @Volatile var onGpuDetected: ((String) -> Unit)? = null

    @Volatile private var trimGovernor: PerfGovernor? = null
    @Volatile private var presetLevel = 4

    fun applyFixedBudget(level: Int) {
        // a preset picked by hand is guarded too: below 60 fps its effects drop to cheaper versions
        trimGovernor = if (governor == null) PerfGovernor(RenderBudget.MAX_TRIM, RenderBudget.MAX_TRIM) else null
        presetLevel = level
        PerfReadout.trimSteps = 0
        val b = RenderBudget.of(level)
        budget = b
        qualityLevel = if (b.normalMaps <= 0f) 0 else if (b.normalMaps < 0.9f) 1 else 2
        allowHighParticles = b.fullParticles
        onBudgetChanged?.invoke(b, governor?.capHz ?: 0f)
    }

    /**
     * Part E1-E3: Garage stage mode & interactive turntable state
     */
    @Volatile
    var isGarageStageActive: Boolean = false

    @Volatile
    var garageTurntableYawRad: Float = 0.55f
    private var lastDrawFrameNs: Long = 0L
    private var lastRealFrameNs: Long = 0L

    /** v6.2: 0 = render every vsync (max device refresh); otherwise minimum ns between frames. */
    @Volatile
    var minFrameIntervalNs: Long = 0L

    /** Measured render rate (EMA), exposed for the Settings readout. */
    @Volatile
    var measuredFps: Float = 0f
    private var statWindowStartNs = 0L
    private var statFrames = 0
    private var statWorstDt = 0f

    @Volatile
    var garageZoomFactor: Float = 1.0f

    private val pendingUnloadTrackAssets = AtomicBoolean(false)

    val assetRepo = AssetRepository(appContext)
    private val camera = Camera()
    private val particles = Particles(maxParticles = 480)

    // Lit program currently in use. v8: one compiled variant per effect mask, see [useLit].
    private var L = LitProgram.NONE
    private val litVariants = HashMap<Int, LitProgram>()
    private var es3 = false
    /** QA only: force the v7 shader. */
    var qaLegacy = false

    // Equirectangular backdrop dome program
    private var backdropProgram = 0
    private var backdropPosLoc = 0
    private var backdropTexCoordLoc = 0
    private var backdropMvpLoc = 0
    private var backdropTexLoc = 0
    private var backdropTintLoc = 0
    private var backdropIsSrgbLoc = 0
    private var backdropAlphaLoc = -1

    // Unlit particle & contact AO program
    private var unlitProgram = 0
    private var unlitPosLoc = 0
    private var unlitColorLoc = 0
    private var unlitMvpLoc = 0
    private var unlitTintLoc = 0

    private val projMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val vpMatrix = FloatArray(16)
    private val modelMatrix = FloatArray(16)
    private val partMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    private lateinit var unitCube: GlMesh
    private lateinit var flatQuadXZ: GlMesh
    private lateinit var rainbowCube: GlMesh
    private lateinit var unitSphere: GlMesh
    private lateinit var wheelCylinder: GlMesh
    private lateinit var backdropSphere: GlMesh
    private lateinit var contactShadowDisc: GlMesh
    private val trackMeshes = HashMap<Int, TrackRenderMeshes>()

    // Part D3: Ring buffer of 2,000 drift skid mark quads fading over 20 seconds
    private val maxSkidMarks = 2000
    private val skidBatch: java.nio.FloatBuffer = java.nio.ByteBuffer
        .allocateDirect(maxSkidMarks * 6 * 7 * 4)
        .order(java.nio.ByteOrder.nativeOrder())
        .asFloatBuffer()
    private val skidX = FloatArray(maxSkidMarks)
    private val skidY = FloatArray(maxSkidMarks)
    private val skidZ = FloatArray(maxSkidMarks)
    private val skidYawDeg = FloatArray(maxSkidMarks)
    private val skidBirthSec = FloatArray(maxSkidMarks) { -100f }
    private val skidLen = FloatArray(maxSkidMarks) { 1.2f }
    private val skidWheelX = FloatArray(GameConstants.MAX_RACERS * 2)
    private val skidWheelZ = FloatArray(GameConstants.MAX_RACERS * 2)
    private val skidWheelActive = BooleanArray(GameConstants.MAX_RACERS * 2)
    private var skidWriteCursor = 0
    private var skidTotalCount = 0
    private val lastKartSkidX = FloatArray(GameConstants.MAX_RACERS)
    private val lastKartSkidZ = FloatArray(GameConstants.MAX_RACERS)

    // Pre-allocated index array for back-to-front decal sorting (zero frame allocation)
    private var sortedDecalIndices = IntArray(64)
    private var sortedDecalDistSq = FloatArray(64)

    private var viewportWidth = 1280
    private var viewportHeight = 720
    private var surfaceFrameCount = 0
    private var coreAssetsWarmed = false
    private var currentEnvIsSrgb = 1f

    init {
        if (appContext != null) {
            TrackJsonLoader.appContext = appContext.applicationContext
        }
    }

    fun requestUnloadRaceAssets() {
        pendingUnloadTrackAssets.set(true)
    }

    private var hasStencil = false

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        run {
            val bits = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_STENCIL_BITS, bits, 0)
            hasStencil = bits[0] > 0
            val gpu = GLES20.glGetString(GLES20.GL_RENDERER) ?: ""
            android.util.Log.i("DRPERF", "gpu=$gpu stencil=${bits[0]}")
            onGpuDetected?.invoke(gpu)
        }
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthFunc(GLES20.GL_LEQUAL)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

        assetRepo.onGlContextRecreated()

        GpuBuffer.generation++
        post.onContext(); depthProgram = LitProgram.NONE
        litVariants.clear()
        L = LitProgram.NONE
        es3 = !qaLegacy && (GLES20.glGetString(GLES20.GL_VERSION) ?: "").contains("OpenGL ES 3")
        useLit(activeFx())
        noiseTexId = if (es3) NoiseTexture.create() else 0

        backdropProgram = Shaders.compileProgram(Shaders.BACKDROP_VERTEX_SHADER, Shaders.BACKDROP_FRAGMENT_SHADER)
        backdropPosLoc = GLES20.glGetAttribLocation(backdropProgram, "aPosition")
        backdropTexCoordLoc = GLES20.glGetAttribLocation(backdropProgram, "aTexCoord")
        backdropMvpLoc = GLES20.glGetUniformLocation(backdropProgram, "uMvpMatrix")
        backdropTexLoc = GLES20.glGetUniformLocation(backdropProgram, "uBackdropTex")
        backdropTintLoc = GLES20.glGetUniformLocation(backdropProgram, "uTint")
        backdropAlphaLoc = GLES20.glGetUniformLocation(backdropProgram, "uAlpha")
        backdropIsSrgbLoc = GLES20.glGetUniformLocation(backdropProgram, "uIsHardwareSrgb")

        unlitProgram = Shaders.compileProgram(Shaders.UNLIT_VERTEX_SHADER, Shaders.UNLIT_FRAGMENT_SHADER)
        unlitPosLoc = GLES20.glGetAttribLocation(unlitProgram, "aPosition")
        unlitColorLoc = GLES20.glGetAttribLocation(unlitProgram, "aColor")
        unlitMvpLoc = GLES20.glGetUniformLocation(unlitProgram, "uMvpMatrix")
        unlitTintLoc = GLES20.glGetUniformLocation(unlitProgram, "uTintColor")

        unitCube = Meshes.buildUnitCube()
        flatQuadXZ = Meshes.buildFlatQuadXZ()
        rainbowCube = Meshes.buildRainbowItemCube()
        unitSphere = Meshes.buildSphere(10, 14)
        wheelCylinder = Meshes.buildWheelCylinder(14)
        backdropSphere = Meshes.buildBackdropSphere(radius = 900f, stacks = 18, slices = 28)
        contactShadowDisc = Meshes.buildContactShadowDisc(18)

        trackMeshes.clear()
        surfaceFrameCount = 0
        coreAssetsWarmed = false
        clearSkidMarks()
    }

    /** Effects wanted by the preset, minus what the user or the device rules out. */
    private fun activeFx(): Int {
        if (!es3) return 0
        var m = qaFxMask ?: budget.fx
        if (reducedMotion) m = m and Fx.MOTION_BLUR.inv()
        if (!allowPostFx) m = m and Fx.POST_BITS.inv()
        if (!allowContactShadows) m = m and Fx.SHADOW.inv()
        return m
    }
    /** QA only: overrides the preset's effect mask (before/after shots of one frozen frame). */
    @Volatile var qaFxMask: Int? = null
    /** QA only: draw the current moment again without advancing camera or particles. */
    @Volatile var qaFreeze = false
    private var fx = 0
    private var noiseTexId = 0

    private fun useLit(mask: Int, clip: Boolean = false) {
        val bits = mask and Fx.LIT_BITS
        val tier = budget.tier
        L = litVariants.getOrPut(bits or (tier shl 16) or (if (clip) 1 shl 20 else 0)) { LitProgram.compile(es3, bits, tier, clip) }
        GLES20.glUseProgram(L.id)
    }

    private fun clearSkidMarks() {
        skidWriteCursor = 0
        skidTotalCount = 0
        for (i in 0 until maxSkidMarks) {
            skidBirthSec[i] = -100f
        }
    }

    private fun warmCoreAssetsIfNeeded() {
        if (coreAssetsWarmed) return
        coreAssetsWarmed = true
        // compile this preset's shaders and the next cheaper set now, not mid-race
        if (es3) {
            val b = budget
            for (n in listOf(b, b.trimmed(1), RenderBudget.of(b.level - 1), RenderBudget.of(b.level + 1))) {
                val m = n.fx and Fx.LIT_BITS
                litVariants.getOrPut(m or (n.tier shl 16)) { LitProgram.compile(true, m, n.tier) }
                if (n.tier >= 2) { val c = m and (Fx.EMISSIVE or Fx.AO); litVariants.getOrPut(c or (n.tier shl 16) or (1 shl 20)) { LitProgram.compile(true, c, n.tier, true) } }
                if (n.fx and Fx.POST_BITS != 0) post.warm(n.tier)
            }
        }
        for (body in KartBodyType.entries) {
            if (body.isDrm2) {
                val m2 = assetRepo.getDrm2Model(body.drmAssetPath)
                assetRepo.preloadModelTextures(m2)
            } else {
                assetRepo.getDrm1Model(body.drmAssetPath)
            }
        }
        assetRepo.getDrm1Model("models/coin.drm")
        assetRepo.getDrm1Model("models/flag.drm")
        assetRepo.getDrm1Model("models/cloud.drm")

        val itemPaths = arrayOf(
            "models/items/battery.drm",
            "models/items/eraser.drm",
            "models/items/magnet.drm",
            "models/items/marble.drm",
            "models/items/marble_homing.drm",
            "models/items/paper_plane.drm",
            "models/items/star_sticker.drm",
            "models/items/thumbtack.drm"
        )
        for (p in itemPaths) {
            val m = assetRepo.getDrm2Model(p)
            assetRepo.preloadModelTextures(m)
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width.coerceAtLeast(1)
        viewportHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
    }

    // ---- QA capture (emulator playtest): deterministic game time + per-frame JPEG dump ----
    @Volatile var captureStepper: (() -> Long)? = null
    @Volatile var captureDir: java.io.File? = null
    private var captureIndex = 0
    private var lastDrawnPhase: RacePhase? = null
    private var captureRacingFrames = 0
    private val CAPTURE_MAX_FRAMES = 420

    override fun onDrawFrame(gl: GL10?) {
        drawFrameInternal()
        maybeCaptureFrame()
    }

    private fun maybeCaptureFrame() {
        val dir = captureDir ?: return
        if (lastDrawnPhase != RacePhase.RACING) return
        captureRacingFrames++
        if (captureRacingFrames < 75) return // skip the first 2.5 s of the race (launch from grid)
        if (captureIndex >= CAPTURE_MAX_FRAMES) return
        val w = viewportWidth; val h = viewportHeight
        if (w <= 0 || h <= 0) return
        try {
            val buf = java.nio.ByteBuffer.allocateDirect(w * h * 4).order(java.nio.ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            buf.rewind(); bmp.copyPixelsFromBuffer(buf)
            val outW = 960; val outH = (h * outW.toFloat() / w).toInt()
            val m = android.graphics.Matrix().apply { postScale(outW.toFloat() / w, -outH.toFloat() / h) }
            val flipped = android.graphics.Bitmap.createBitmap(bmp, 0, 0, w, h, m, true)
            dir.mkdirs()
            java.io.FileOutputStream(java.io.File(dir, "f%04d.jpg".format(captureIndex))).use {
                flipped.compress(android.graphics.Bitmap.CompressFormat.JPEG, 84, it)
            }
            bmp.recycle(); flipped.recycle()
            captureIndex++
            if (captureIndex >= CAPTURE_MAX_FRAMES) java.io.File(dir, "done.txt").writeText("frames=$captureIndex")
        } catch (e: Exception) {
            android.util.Log.e("DRCAP", "capture failed: ${e.message}")
            captureDir = null
        }
    }

    private fun drawFrameInternal() {
        surfaceFrameCount++
        if (pendingUnloadTrackAssets.compareAndSet(true, false)) {
            assetRepo.unloadRaceTrackAssets()
            clearSkidMarks()
        }

        // v6.2: optional pacing for the 30 fps battery mode (max mode renders on every vsync)
        val cap = minFrameIntervalNs
        if (cap > 0L && lastRealFrameNs != 0L && captureStepper == null) {
            val waitNs = lastRealFrameNs + cap - System.nanoTime() - 1_500_000L
            if (waitNs > 0L) {
                try {
                    Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                } catch (_: InterruptedException) {
                }
            }
        }
        // v6: measure the real frame time and draw a snapshot interpolated between sim steps
        val prevRealNs = lastRealFrameNs
        lastRealFrameNs = System.nanoTime() // pacing always uses the real clock (capture uses a virtual one)
        val gov = governor
        if (gov != null && captureStepper == null && prevRealNs != 0L && lastDrawnPhase == RacePhase.RACING) {
            if (gov.onFrame((lastRealFrameNs - prevRealNs) / 1e9f, userTargetHz)) {
                val b = RenderBudget.of(gov.level)
                budget = b
                qualityLevel = if (b.normalMaps <= 0f) 0 else if (b.normalMaps < 0.9f) 1 else 2
                allowHighParticles = b.fullParticles
                android.util.Log.i("DRPERF", "governor -> level=${gov.level} cap=${gov.capHz} (window fps=%.1f)".format(gov.lastWindowFps))
                onBudgetChanged?.invoke(b, gov.capHz)
            }
        }
        val trim = trimGovernor
        if (trim != null && captureStepper == null && prevRealNs != 0L && lastDrawnPhase == RacePhase.RACING) {
            if (trim.onFrame((lastRealFrameNs - prevRealNs) / 1e9f, minOf(userTargetHz, 60f))) {
                val steps = RenderBudget.MAX_TRIM - trim.level
                val b = RenderBudget.of(presetLevel).trimmed(steps)
                PerfReadout.trimSteps = steps
                if (b != budget) {
                    budget = b
                    android.util.Log.i("DRPERF", "preset $presetLevel trimmed by $steps (window fps=%.1f)".format(trim.lastWindowFps))
                    onBudgetChanged?.invoke(b, 0f)
                }
            }
        }
        (gov ?: trim)?.lastWindowFps?.let { if (it > 0f) PerfReadout.raceFps = it }
        val stepper = captureStepper
        val frameNowNs = stepper?.invoke() ?: lastRealFrameNs
        val frameDt = if (qaFreeze) 0f else if (stepper != null) 1f / 30f
            else if (lastDrawFrameNs == 0L) GameConstants.SIM_DT
            else ((frameNowNs - lastDrawFrameNs) / 1_000_000_000f).coerceIn(0.001f, 0.1f)
        lastDrawFrameNs = frameNowNs
        if (frameDt > 0f) measuredFps = if (measuredFps == 0f) 1f / frameDt else measuredFps * 0.95f + (1f / frameDt) * 0.05f
        // QA telemetry (read by the emulator playtest job): fps + worst frame per 2 s window
        statFrames++
        if (frameDt > statWorstDt) statWorstDt = frameDt
        if (frameNowNs - statWindowStartNs > 2_000_000_000L) {
            if (statWindowStartNs != 0L) {
                val secs = (frameNowNs - statWindowStartNs) / 1e9f
                android.util.Log.i("DRPERF", "fps=%.1f worstMs=%.1f".format(statFrames / secs, statWorstDt * 1000f))
            }
            statWindowStartNs = frameNowNs; statFrames = 0; statWorstDt = 0f
        }
        val snap = RenderInterp.resolve(snapshotRef.get(), frameNowNs)
        if (snap == null) {
            GLES20.glClearColor(0.043f, 0.063f, 0.125f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT or (if (hasStencil) GLES20.GL_STENCIL_BUFFER_BIT else 0))
            return
        }
        lastDrawnPhase = snap.phase
        fx = activeFx()
        val track = Tracks.byId(snap.trackId)
        val fogRgb = Meshes.hexToRgb(track.fogHex)

        // iOS (and some wrappers) draw into a framebuffer that isn't 0
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, fboQuery, 0)
        post.defaultFbo = fboQuery[0]
        offscreen = es3 && (budget.msaa > 0 || fx and Fx.POST_BITS != 0) && surfaceFrameCount > 1 && post.ensure(viewportWidth, viewportHeight, budget.msaa, budget.tier)
        maskOn = offscreen && fx and Fx.BLOOM != 0

        GLES20.glClearColor(fogRgb[0], fogRgb[1], fogRgb[2], 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT or (if (hasStencil) GLES20.GL_STENCIL_BUFFER_BIT else 0))
        if (L.id == 0) return

        // Complete Frame 1 immediately so WindowManager SurfaceSyncGroup finishes in <10ms
        if (surfaceFrameCount == 1) {
            return
        }
        if (surfaceFrameCount >= 3 && !coreAssetsWarmed) {
            warmCoreAssetsIfNeeded()
        }

        val localKart = snap.karts.firstOrNull { it.slotIndex == snap.localSlotIndex }
            ?: snap.karts.firstOrNull()

        val garageActive = isGarageStageActive && snap.phase == RacePhase.SHOWROOM_MENU
        val effectiveShowroomAngle = if (garageActive) garageTurntableYawRad else snap.showroomCameraAngleRad

        camera.updateChase(
            dt = frameDt,
            targetKart = localKart,
            phase = snap.phase,
            track = track,
            flybyProgress01 = snap.flybyProgress,
            showroomAngleRad = effectiveShowroomAngle,
            landingShakeSignal = snap.landingShakeSignal,
            isGarageStage = garageActive,
            garageZoom = garageZoomFactor,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight
        )

        val aspect = viewportWidth.toFloat() / viewportHeight.toFloat()
        Camera.buildOffCenterPerspectiveMatrix(
            outProj = projMatrix,
            fovYDeg = camera.currentFovDeg,
            aspect = aspect,
            near = 0.5f,
            far = 1400f,
            lensShiftX = camera.currentLensShiftX
        )
        Matrix.setLookAtM(
            viewMatrix, 0,
            camera.posX, camera.posY + camera.renderPosYOffset, camera.posZ,
            camera.lookX, camera.lookY + camera.renderLookYOffset, camera.lookZ,
            0f, 1f, 0f
        )
        Matrix.multiplyMM(vpMatrix, 0, projMatrix, 0, viewMatrix, 0)

        val lp = if (garageActive) com.example.game.LightingPreset.SUNNY_STUDIO else track.lightingPreset
        shadowValid = false; mirrorValid = false
        if (fx and Fx.SHADOW != 0 && localKart != null) renderShadowMap(track, snap, localKart, garageActive, lp)

        // 1. Draw Equirectangular Room Backdrop Sphere (depth write OFF)
        val backdropPath = if (garageActive) "textures/backdrops/room_studio.jpg" else track.backdropEquirect
        val backdropTexId = assetRepo.getTextureId(backdropPath, repeatWrap = false)
        currentEnvIsSrgb = if (assetRepo.isTextureHardwareSrgb(backdropTexId)) 1f else 0f
        if (fx and Fx.REFLECT != 0 && budget.tier >= 2) renderMirror(track, snap, localKart, garageActive, lp, backdropTexId, fogRgb)
        if (offscreen) {
            post.beginScene()
            GLES20.glClearColor(fogRgb[0], fogRgb[1], fogRgb[2], 0f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT or GLES20.GL_STENCIL_BUFFER_BIT)
        } else if (es3) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, post.defaultFbo)
            GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
        }
        if (maskOn) GLES20.glDisable(GLES20.GL_BLEND) else GLES20.glEnable(GLES20.GL_BLEND)
        drawBackdropDome(backdropTexId, track)

        // 2. Setup Unified PBR-Lite Shader & Lighting Preset Uniforms
        useLit(fx)
        setupLit(track, localKart, garageActive, lp, backdropTexId, fogRgb)

        // Part D2: Normal map strength based on quality setting (0.0 Low, 0.8 Medium, 1.0 High)
        val normalStrength = budget.normalMaps

        // 3. Draw Textured Desk Tabletop Slab, Road Ribbon, Kerbs, Finish Banner & Bridge Supports
        val tMeshes = trackMeshes.getOrPut(track.id) {
            Meshes.buildTrackMeshes(track)
        }
        val surfaceTexId = assetRepo.getTextureId(track.surfaceTexture, repeatWrap = true)
        val surfaceNormId = if (normalStrength > 0f) {
            assetRepo.getTextureId(track.surfaceNormal, repeatWrap = true, isNormalMap = true)
        } else {
            assetRepo.getFlatNormalTexture()
        }
        val roadTexId = assetRepo.getTextureId(track.roadTexture, repeatWrap = true)
        val roadNormId = if (normalStrength > 0f) {
            assetRepo.getTextureId(track.roadNormal, repeatWrap = true, isNormalMap = true)
        } else {
            assetRepo.getFlatNormalTexture()
        }
        val kerbTexId = assetRepo.getTextureId(track.kerbTexture, repeatWrap = true)
        val finishTexId = assetRepo.getTextureId(track.finishTexture, repeatWrap = true)
        val walnutTexId = assetRepo.getTextureId("textures/surfaces/wood_walnut.jpg", repeatWrap = true)

        Matrix.setIdentityM(modelMatrix, 0)
        // Desk surface with tangent = world +X (1, 0, 0) and surfaceNormal
        setGround(1, track.surfaceTexture, wet = !garageActive)
        renderLitMeshBuffer(
            mesh = tMeshes.deskSlabMesh,
            texId = surfaceTexId,
            r = 1f, g = 1f, b = 1f, a = 1f,
            roughness = 0.62f,
            normalTexId = surfaceNormId,
            normalMapStrength = normalStrength
        )

        if (!garageActive) {
            // Road surface with spline tangent buffer and roadNormal
            setGround(2, track.roadTexture)
            renderLitMeshBuffer(
                mesh = tMeshes.roadRibbonMesh,
                texId = roadTexId,
                r = 1f, g = 1f, b = 1f, a = 1f,
                roughness = 0.72f,
                normalTexId = roadNormId,
                normalMapStrength = normalStrength
            )
            setGround(3, track.kerbTexture)
            renderLitMeshBuffer(tMeshes.kerbRibbonMesh, kerbTexId, 1f, 1f, 1f, 1f, roughness = 0.50f)
            setGround(0)
            renderLitMeshBuffer(tMeshes.finishBannerMesh, finishTexId, 1f, 1f, 1f, 1f, roughness = 0.45f)
            if (tMeshes.bridgeSupportMesh.vertexCount > 0) {
                renderLitMeshBuffer(tMeshes.bridgeSupportMesh, walnutTexId, 1f, 1f, 1f, 1f, roughness = 0.58f)
            }
        }

        setGround(0)
        // Part D3: Track Decals, Start Grid Boxes, Boost Pad Chevrons, and Drift Skid Trails
        if (!garageActive) {
            drawTrackDecalsAndGridBoxes(track, snap)
        } else if (localKart != null) {
            // Part E3: Garage glowing turntable disc (`textures/ui/garage_turntable.png`)
            val turntableTexId = assetRepo.getTextureId("textures/ui/garage_turntable.png", repeatWrap = false)
            GLES20.glEnable(GLES20.GL_POLYGON_OFFSET_FILL)
            GLES20.glPolygonOffset(-1f, -2f)
            val spinDeg = Math.toDegrees((garageTurntableYawRad * 0.5f).toDouble()).toFloat()
            drawLitMeshRotated(
                mesh = flatQuadXZ,
                texId = turntableTexId,
                x = localKart.x, y = localKart.y + 0.02f, z = localKart.z,
                rxDeg = 0f, ryDeg = spinDeg, rzDeg = 0f,
                sx = 5.4f, sy = 1f, sz = 5.4f,
                r = 1f, g = 1f, b = 1f, a = 0.96f,
                metallic = 0.35f, roughness = 0.18f
            )
            GLES20.glDisable(GLES20.GL_POLYGON_OFFSET_FILL)
        }

        // Part D4 & E3: In Main Menu showroom or Garage stage, render velvet_sofa & damask_chair in the background room
        if (snap.phase == RacePhase.SHOWROOM_MENU && localKart != null) {
            val sofaModel = assetRepo.getDrm2Model("models/props/velvet_sofa.drm")
            if (sofaModel != null) {
                drawDrm2Model(
                    model = sofaModel,
                    x = localKart.x - 28f, y = -0.02f, z = localKart.z - 34f,
                    yawDeg = 28f, pitchDeg = 0f, rollDeg = 0f,
                    scale = 18f,
                    useLod = true
                )
            }
            val chairModel = assetRepo.getDrm2Model("models/props/damask_chair.drm")
            if (chairModel != null) {
                drawDrm2Model(
                    model = chairModel,
                    x = localKart.x + 24f, y = -0.02f, z = localKart.z - 28f,
                    yawDeg = -35f, pitchDeg = 0f, rollDeg = 0f,
                    scale = 18f,
                    useLod = true
                )
            }
        }

        if (!garageActive) {
            // Elevated Track Support Columns (Textured Walnut Pillars)
            for (i in track.samples.indices step 10) {
                val s = track.samples[i]
                if (s.pos.y > 1.2f) {
                    val colH = s.pos.y
                    drawLitMesh(
                        mesh = unitCube,
                        texId = walnutTexId,
                        x = s.pos.x, y = colH * 0.5f, z = s.pos.z,
                        sx = 1.4f, sy = colH, sz = 1.4f,
                        r = 0.88f, g = 0.76f, b = 0.62f, a = 1f,
                        roughness = 0.6f
                    )
                }
            }

            // Kitchen Counter Dark Sink Gap Cutout
            if (track.hasSinkGapZone) {
                val cx = (track.sinkGapMinX + track.sinkGapMaxX) * 0.5f
                val cz = (track.sinkGapMinZ + track.sinkGapMaxZ) * 0.5f
                val sx = track.sinkGapMaxX - track.sinkGapMinX
                val sz = track.sinkGapMaxZ - track.sinkGapMinZ
                drawLitMesh(
                    unitCube, assetRepo.getWhiteTexture(),
                    cx, 0.02f, cz, sx, 0.06f, sz,
                    0.04f, 0.06f, 0.10f, 1f,
                    metallic = 0.7f, roughness = 0.25f
                )
            }

            // Art Desk Paint Puddles
            for (puddle in track.paintPuddles) {
                val prgb = Meshes.hexToRgb(puddle.tintColorHex)
                drawLitMesh(
                    unitSphere, assetRepo.getWhiteTexture(),
                    x = puddle.x, y = 0.04f, z = puddle.z,
                    sx = puddle.radius * 2f, sy = 0.05f, sz = puddle.radius * 2f,
                    r = prgb[0], g = prgb[1], b = prgb[2], a = 0.92f,
                    roughness = 0.18f
                )
            }

            // Bathtub Rim Soap Slippery Zones
            for (soap in track.slipperyZones) {
                drawLitMesh(
                    unitSphere, assetRepo.getWhiteTexture(),
                    x = soap.x, y = 0.04f, z = soap.z,
                    sx = soap.radius * 2f, sy = 0.05f, sz = soap.radius * 2f,
                    r = 0.76f, g = 0.94f, b = 1.0f, a = 0.74f,
                    roughness = 0.15f
                )
            }
        }

        // 4. Draw Contact AO Shadow Rings under Landmarks, Pylons & Karts (Part D9)
        if (allowContactShadows) {
            blendUnlit(0f)
            drawAllContactShadows(track, snap, garageActive)
            GLES20.glUseProgram(L.id)
        }

        drawObjects(track, snap, localKart, garageActive, PASS_MAIN)

        if (!garageActive) {
            // Bathtub Rim translucent water plane (Track ID 5)
            if (track.id == 5) {
                drawLitMesh(
                    unitCube, assetRepo.getWhiteTexture(),
                    x = 0f, y = -0.35f, z = 0f,
                    sx = track.deskHalfExtentX * 1.4f, sy = 0.08f, sz = track.deskHalfExtentZ * 1.4f,
                    r = 0.22f, g = 0.80f, b = 0.98f, a = 0.48f,
                    roughness = 0.10f
                )
            }

            // 15. Update & Draw Pooled Unlit Particles (Sparks, Flames, Stall Smoke, Confetti, Dust)
            particles.setBillboardBasis(viewMatrix[0], viewMatrix[4], viewMatrix[8], viewMatrix[1], viewMatrix[5], viewMatrix[9])
            particles.emitForKarts(
                dt = frameDt,
                karts = snap.karts,
                allowFullParticles = allowHighParticles,
                celebrationConfettiActive = snap.celebrationConfettiActive,
                focusKart = localKart
            )
            if (particles.activeVertexCount > 0) {
                GLES20.glUseProgram(unlitProgram)
                GLES20.glUniformMatrix4fv(unlitMvpLoc, 1, false, vpMatrix, 0)
                GLES20.glUniform4f(unlitTintLoc, 1f, 1f, 1f, 1f)

                val stride = Meshes.UNLIT_STRIDE_BYTES
                val buf = particles.vertexBuffer
                buf.position(0)
                GLES20.glEnableVertexAttribArray(unlitPosLoc)
                GLES20.glVertexAttribPointer(unlitPosLoc, 3, GLES20.GL_FLOAT, false, stride, buf)

                buf.position(3)
                GLES20.glEnableVertexAttribArray(unlitColorLoc)
                GLES20.glVertexAttribPointer(unlitColorLoc, 4, GLES20.GL_FLOAT, false, stride, buf)

                GLES20.glDepthMask(false) // translucent puffs must not punch holes in each other
                blendUnlit(0f)
                if (particles.glowStartVertex > 0) GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, particles.glowStartVertex)
                val glowing = particles.activeVertexCount - particles.glowStartVertex
                if (glowing > 0) {
                    blendUnlit(if (fx and Fx.EMISSIVE != 0) 1f else 0f)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLES, particles.glowStartVertex, glowing)
                }
                GLES20.glDepthMask(true)
                GLES20.glDisableVertexAttribArray(unlitColorLoc)
                GLES20.glDisableVertexAttribArray(unlitPosLoc)
            }
        }
        if (offscreen) finishFrame(snap, track, localKart, lp, garageActive, frameDt)
    }

    private fun farFromCamera(x: Float, z: Float, d: Float): Boolean {
        val dx = x - camera.posX; val dz = z - camera.posZ
        return dx * dx + dz * dz > d * d
    }

    /** Everything standing on the desk. Shared by the main view, the shadow map and the mirror pass. */
    private fun drawObjects(track: Track, snap: WorldRenderSnapshot, localKart: RenderKartSnapshot?, garageActive: Boolean, pass: Int) {
        if (!garageActive) {
            // 5. Start/Finish Overhead Gantry + 3 Countdown Lights + Flags
            drawStartFinishGantry(track.samples.first(), track.roadWidth, snap.countdownLightsLit)

            // 6. Draw Functional Ramps & Sticky Boost Pads (with boost_chevrons.png decal)
            for (prop in track.props) {
                if (pass != PASS_MAIN && farFromCamera(prop.x, prop.z, 60f)) continue
                drawFunctionalTrackProp(prop, track)
            }

            // 7. Draw Real-World Textured DRM2 Landmark Props from Track JSON (Part D4, D9, D10)
            for (placed in track.placedProps) {
                if (placed.isPylon) continue
                val dx = placed.x - camera.posX
                val dz = placed.z - camera.posZ
                val distSq = dx * dx + dz * dz
                val far = when (pass) { PASS_SHADOW -> if (budget.tier >= 2) 42f else 0f; PASS_MIRROR -> 170f; else -> budget.propDrawDist }
                if (distSq > far * far) continue
                val drm2 = assetRepo.getDrm2Model(placed.model)
                if (drm2 != null) {
                    val yawDeg = Math.toDegrees(placed.yawRad.toDouble()).toFloat()
                    drawDrm2Model(
                        model = drm2,
                        x = placed.x, y = placed.y, z = placed.z,
                        yawDeg = yawDeg, pitchDeg = 0f, rollDeg = 0f,
                        scale = placed.scale,
                        useLod = pass == PASS_MAIN && budget.tier == 0 && (distSq > budget.lodDist * budget.lodDist)
                    )
                }
            }

            // 8. Draw Knockable Pylons (`chess_pawn_w`, `chess_pawn_b`, `traffic_cone`) with Tumble State (Part D10)
            for (pylon in snap.pylons) {
                val dx = pylon.x - camera.posX
                val dz = pylon.z - camera.posZ
                val distSq = dx * dx + dz * dz
                val far = when (pass) { PASS_SHADOW -> 40f; PASS_MIRROR -> 70f; else -> budget.pylonDrawDist }
                if (distSq > far * far) continue
                val drm2 = assetRepo.getDrm2Model(pylon.modelPath)
                if (drm2 != null) {
                    val yawDeg = Math.toDegrees(pylon.yawRad.toDouble()).toFloat()
                    val pitchDeg = Math.toDegrees(pylon.pitchRad.toDouble()).toFloat()
                    val rollDeg = Math.toDegrees(pylon.rollRad.toDouble()).toFloat()
                    drawDrm2Model(
                        model = drm2,
                        x = pylon.x, y = pylon.y, z = pylon.z,
                        yawDeg = yawDeg, pitchDeg = pitchDeg, rollDeg = rollDeg,
                        scale = pylon.scale,
                        useLod = pass == PASS_MAIN && budget.tier == 0 && (distSq > budget.lodDist * budget.lodDist)
                    )
                }
            }

            // 9. Draw Dynamic Hazards
            for (haz in snap.dynamicHazards) {
                drawDynamicHazard(haz)
            }

            // 10. Draw Active Gold Coins (`models/coin.drm`)
            val drmCoin = assetRepo.getDrm1Model("models/coin.drm")
            for (coin in snap.coins) {
                if (!coin.active || pass != PASS_MAIN && farFromCamera(coin.x, coin.z, 38f)) continue
                val deg = Math.toDegrees(coin.rotationRad.toDouble()).toFloat()
                if (drmCoin != null) {
                    drawDrm1ModelSimple(
                        model = drmCoin,
                        x = coin.x, y = coin.y, z = coin.z,
                        yawDeg = deg,
                        scale = 2.4f,
                        paintRgb = floatArrayOf(1f, 0.84f, 0.1f),
                        alpha = 1f,
                        metallic = 0.75f,
                        roughness = 0.22f
                    )
                } else {
                    drawLitMeshRotated(
                        unitSphere, assetRepo.getWhiteTexture(),
                        x = coin.x, y = coin.y + 0.35f, z = coin.z,
                        rxDeg = 0f, ryDeg = deg, rzDeg = 0f,
                        sx = 0.85f, sy = 0.85f, sz = 0.25f,
                        r = 1.0f, g = 0.84f, b = 0.08f, a = 1f,
                        metallic = 0.75f, roughness = 0.22f
                    )
                }
            }

            // 11. Draw Item Boxes (`models/items/star_sticker.drm` spinning inside translucent crystal frame)
            val starModel = assetRepo.getDrm2Model("models/items/star_sticker.drm")
            for (box in snap.itemBoxes) {
                if (!box.active || pass != PASS_MAIN && farFromCamera(box.x, box.z, 60f)) continue
                val deg = Math.toDegrees(box.rotationRad.toDouble()).toFloat()
                val bobY = box.y + sin(box.rotationRad * 2f) * 0.18f
                if (starModel != null) {
                    drawDrm2Model(
                        model = starModel,
                        x = box.x, y = bobY - 0.55f, z = box.z,
                        yawDeg = deg * 1.4f, pitchDeg = 0f, rollDeg = 0f,
                        scale = 85f
                    )
                }
                if (pass != PASS_SHADOW) drawLitMeshRotated(
                    rainbowCube, assetRepo.getWhiteTexture(),
                    x = box.x, y = bobY, z = box.z,
                    rxDeg = deg * 0.6f, ryDeg = deg, rzDeg = 25f,
                    sx = 1.25f, sy = 1.25f, sz = 1.25f,
                    r = 1f, g = 1f, b = 1f, a = if (starModel != null) 0.28f else 0.82f,
                    roughness = 0.18f
                )
            }

            // 12. Draw Time Trial Ghost Kart (translucent 42% alpha)
            val ghost = snap.ghostKart
            if (ghost != null && pass != PASS_SHADOW) {
                drawGhostKart3D(ghost)
            }
        }

        // 13. Draw All Karts (DRM1 karts + 6th `CLASSIC_TOY` DRM2 kart + 3D held items)
        setDynamic(true)
        val isBattle = snap.gameMode == GameMode.BATTLE_BALLOONS
        for (kart in snap.karts) {
            if (garageActive && localKart != null && kart.slotIndex != localKart.slotIndex) continue
            if (pass != PASS_MAIN && farFromCamera(kart.x, kart.z, 80f)) continue
            if (pass == PASS_SHADOW && kart.isGhostMode) continue
            if (!kart.isInvulnerableFlashing) {
                var alpha = if (kart.isGhostMode) 0.50f else 1.0f
                if (localKart != null && kart.slotIndex != localKart.slotIndex && !garageActive && pass == PASS_MAIN) {
                    alpha = minOf(alpha, occluderFade(kart, localKart))
                }
                drawKart3D(
                    kart = kart,
                    forceAlpha = alpha,
                    isBattleMode = isBattle,
                    paintFinishIndex = kart.paintFinishIndex
                )
            }
        }

        if (!garageActive) {
            // 14. Draw Active Projectiles using Real DRM2 Item Models
            for (proj in snap.projectiles) {
                val yawDeg = Math.toDegrees(proj.headingRad.toDouble()).toFloat()
                when (proj.kind) {
                    ProjectileKind.MARBLE -> {
                        val m = assetRepo.getDrm2Model("models/items/marble.drm")
                        // roll angle = distance / radius (0.6 u) so it rolls without sliding
                        val rollDeg = Math.toDegrees((proj.distanceTravelled / 0.6f).toDouble()).toFloat()
                        if (m != null) {
                            drawDrm2Model(m, proj.x, proj.y - 0.5f, proj.z, yawDeg, rollDeg, 0f, 100f, spinAboutCenter = true)
                        } else {
                            drawLitMesh(unitSphere, assetRepo.getWhiteTexture(), proj.x, proj.y, proj.z, 0.7f, 0.7f, 0.7f, 0.13f, 0.85f, 0.42f, 1f, roughness = 0.12f)
                        }
                    }
                    ProjectileKind.MARBLE_HOMING -> {
                        val m = assetRepo.getDrm2Model("models/items/marble_homing.drm")
                        // roll angle = distance / radius (0.6 u) so it rolls without sliding
                        val rollDeg = Math.toDegrees((proj.distanceTravelled / 0.6f).toDouble()).toFloat()
                        if (m != null) {
                            drawDrm2Model(m, proj.x, proj.y - 0.5f, proj.z, yawDeg, rollDeg, 0f, 100f, spinAboutCenter = true)
                        } else {
                            drawLitMesh(unitSphere, assetRepo.getWhiteTexture(), proj.x, proj.y, proj.z, 0.7f, 0.7f, 0.7f, 0.95f, 0.20f, 0.35f, 1f, roughness = 0.12f)
                        }
                    }
                    ProjectileKind.ERASER -> {
                        val m = assetRepo.getDrm2Model("models/items/eraser.drm")
                        if (m != null) {
                            drawDrm2Model(m, proj.x, proj.y - 0.3f, proj.z, yawDeg, 0f, 0f, 100f)
                        } else {
                            drawLitMesh(unitCube, assetRepo.getWhiteTexture(), proj.x, proj.y, proj.z, 1.3f, 0.55f, 0.85f, 0.96f, 0.35f, 0.55f, 1f)
                        }
                    }
                    ProjectileKind.TACK -> {
                        val m = assetRepo.getDrm2Model("models/items/thumbtack.drm")
                        if (m != null) {
                            drawDrm2Model(m, proj.x, proj.y - 0.3f, proj.z, yawDeg, 0f, 0f, 100f)
                        } else {
                            drawLitMesh(unitSphere, assetRepo.getWhiteTexture(), proj.x, proj.y, proj.z, 0.48f, 0.48f, 0.48f, 0.98f, 0.82f, 0.12f, 1f)
                        }
                    }
                    ProjectileKind.PAPER_PLANE -> {
                        val m = assetRepo.getDrm2Model("models/items/paper_plane.drm")
                        if (m != null) {
                            drawDrm2Model(m, proj.x, proj.y - 0.2f, proj.z, yawDeg, 0f, sin(snap.elapsedTimeSec * 6f) * 14f, 100f)
                        } else {
                            drawLitMeshRotated(
                                unitCube, assetRepo.getWhiteTexture(),
                                proj.x, proj.y, proj.z,
                                0f, yawDeg, 0f,
                                1.4f, 0.15f, 1.8f,
                                0.96f, 0.98f, 1.0f, 1f
                            )
                        }
                    }
                }
            }
        }
        setDynamic(false)
    }

    private val post = PostFx()
    private val frame = PostFx.Frame()
    private val fboQuery = IntArray(1)
    private var offscreen = false
    /** The scene's alpha channel is a glow mask (for bloom), not coverage. */
    private var maskOn = false
    private var shadowValid = false
    private var mirrorValid = false
    private var bakeFlag = 0f
    private var dynamicFlag = 0f
    private var depthProgram = LitProgram.NONE
    private val shadowTexMatrix = FloatArray(16)
    private val lightView = FloatArray(16); private val lightProj = FloatArray(16)
    private val savedVp = FloatArray(16); private val tmpM = FloatArray(16)

    private fun shadowResFor(tier: Int) = when (tier) { 0, 1 -> 768; 2 -> 1280; else -> 2048 }

    /** Opaque draws overwrite (and store their glow in alpha); see-through ones blend and only dim the glow behind them. */
    private fun setBlend(alpha: Float, textureHasAlpha: Boolean = false) {
        if (!maskOn) { GLES20.glEnable(GLES20.GL_BLEND); return }
        if (alpha >= 0.995f && !textureHasAlpha) { GLES20.glDisable(GLES20.GL_BLEND); setMask(true) }
        else {
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendColor(0f, 0f, 0f, currentGlow)
            GLES20.glBlendFuncSeparate(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_CONSTANT_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            setMask(false)
        }
    }
    /** Blend state for draws that don't use the lit shader (particles, skid marks, contact shadows). */
    private fun blendUnlit(glow: Float) {
        GLES20.glEnable(GLES20.GL_BLEND)
        if (!maskOn) return
        GLES20.glBlendColor(0f, 0f, 0f, glow)
        GLES20.glBlendFuncSeparate(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_CONSTANT_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
    }
    private var currentGlow = 0f
    private var decalMode = false
    private fun setMask(opaque: Boolean) {
        if (L.mask >= 0) GLES20.glUniform4f(L.mask, if (maskOn && opaque) 1f else 0f, dynamicFlag, bakeFlag, 0f)
    }
    private fun setDynamic(on: Boolean) { dynamicFlag = if (on) 1f else 0f; setMask(true) }

    /** The next plain lit draws glow with this linear colour; k = 0 switches it off. */
    private fun setEmissive(r: Float, g: Float, b: Float, k: Float) {
        currentGlow = (k * 0.5f).coerceIn(0f, 1f)
        if (L.emissive >= 0) GLES20.glUniform4f(L.emissive, r, g, b, k)
    }
    private fun clearMaterial() {
        if (L.mat >= 0) GLES20.glUniform4f(L.mat, 0f, 0f, 0f, 0f)
        if (L.sss >= 0) GLES20.glUniform4f(L.sss, 0f, 0f, 0f, 0f)
        setEmissive(0f, 0f, 0f, 0f)
    }

    /** Depth of everything that moves (and nearby landmarks) from the key light, in a box around the player. */
    private fun renderShadowMap(track: Track, snap: WorldRenderSnapshot, me: RenderKartSnapshot, garageActive: Boolean, lp: com.example.game.LightingPreset) {
        val res = shadowResFor(budget.tier)
        val t = post.ensureShadow(res) ?: return
        if (depthProgram.id == 0) depthProgram = LitProgram.depthOnly()
        if (depthProgram.id == 0) return
        var lx = lp.keyLightDir[0]; var ly = lp.keyLightDir[1]; var lz = lp.keyLightDir[2]
        val ll = kotlin.math.sqrt(lx * lx + ly * ly + lz * lz); lx /= ll; ly /= ll; lz /= ll
        // centre the box ahead of the camera, where the visible cars are
        var fx0 = me.x - camera.posX; var fz0 = me.z - camera.posZ
        val fl = hypot(fx0, fz0).coerceAtLeast(0.01f); fx0 /= fl; fz0 /= fl
        val half = if (garageActive) 5f else if (budget.tier >= 2) 21f else 17f
        val ahead = if (garageActive) 0f else half * 0.62f
        var cx = me.x + fx0 * ahead; var cz = me.z + fz0 * ahead; val cy = me.y
        Matrix.setLookAtM(lightView, 0, lx * 60f, ly * 60f, lz * 60f, 0f, 0f, 0f, 0f, 0f, 1f)
        // snap to whole texels so shadow edges don't crawl as the box follows the car
        val texel = 2f * half / res
        val vx = lightView[0] * cx + lightView[4] * cy + lightView[8] * cz
        val vy = lightView[1] * cx + lightView[5] * cy + lightView[9] * cz
        val sx = kotlin.math.floor(vx / texel) * texel; val sy = kotlin.math.floor(vy / texel) * texel
        val vz = lightView[2] * cx + lightView[6] * cy + lightView[10] * cz + lightView[14]
        Matrix.orthoM(lightProj, 0, sx - half, sx + half, sy - half, sy + half, -vz - 70f, -vz + 70f)
        System.arraycopy(vpMatrix, 0, savedVp, 0, 16)
        Matrix.multiplyMM(vpMatrix, 0, lightProj, 0, lightView, 0)
        Matrix.setIdentityM(tmpM, 0); Matrix.translateM(tmpM, 0, 0.5f, 0.5f, 0.5f); Matrix.scaleM(tmpM, 0, 0.5f, 0.5f, 0.5f)
        Matrix.multiplyMM(shadowTexMatrix, 0, tmpM, 0, vpMatrix, 0)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, t.fbo)
        GLES20.glViewport(0, 0, res, res)
        GLES20.glClear(GLES20.GL_DEPTH_BUFFER_BIT)
        GLES20.glEnable(GLES20.GL_POLYGON_OFFSET_FILL); GLES20.glPolygonOffset(2f, 4f)
        L = depthProgram
        GLES20.glUseProgram(L.id)
        inDepthPass = true
        drawObjects(track, snap, me, garageActive, PASS_SHADOW)
        inDepthPass = false
        GLES20.glDisable(GLES20.GL_POLYGON_OFFSET_FILL)
        System.arraycopy(savedVp, 0, vpMatrix, 0, 16)
        shadowValid = true
    }
    private var inDepthPass = false

    /** The scene mirrored in the desk plane, at a third of the resolution, for wet and polished ground. */
    private fun renderMirror(track: Track, snap: WorldRenderSnapshot, me: RenderKartSnapshot?, garageActive: Boolean, lp: com.example.game.LightingPreset, backdropTexId: Int, fogRgb: FloatArray) {
        val scale = if (budget.tier >= 3) 2 else 3
        val t = post.ensureMirror(viewportWidth / scale, viewportHeight / scale) ?: return
        System.arraycopy(vpMatrix, 0, savedVp, 0, 16)
        Matrix.setIdentityM(tmpM, 0); tmpM[5] = -1f; tmpM[13] = 2f * MIRROR_Y
        Matrix.multiplyMM(vpMatrix, 0, savedVp, 0, tmpM, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, t.fbo)
        GLES20.glViewport(0, 0, t.w, t.h)
        GLES20.glClearColor(fogRgb[0], fogRgb[1], fogRgb[2], 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT or GLES20.GL_STENCIL_BUFFER_BIT)
        val wasMask = maskOn; maskOn = false
        GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        drawBackdropDome(backdropTexId, track)
        useLit(fx and (Fx.EMISSIVE or Fx.AO), clip = true)
        setupLit(track, me, garageActive, lp, backdropTexId, fogRgb)
        if (L.clipY >= 0) GLES20.glUniform1f(L.clipY, MIRROR_Y - 0.02f)
        drawObjects(track, snap, me, garageActive, PASS_MIRROR)
        GLES30.glInvalidateFramebuffer(GLES20.GL_FRAMEBUFFER, 1, intArrayOf(GLES30.GL_DEPTH_STENCIL_ATTACHMENT), 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t.tex)
        GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
        maskOn = wasMask
        System.arraycopy(savedVp, 0, vpMatrix, 0, 16)
        mirrorValid = true
    }

    private fun finishFrame(snap: WorldRenderSnapshot, track: Track, me: RenderKartSnapshot?, lp: com.example.game.LightingPreset, garageActive: Boolean, dt: Float) {
        val fr = frame
        fr.fx = fx
        val moving = fx and Fx.MOTION_BLUR != 0 && me != null && !garageActive && snap.phase == RacePhase.RACING
        // only at high speed: nothing below ~92 % of top speed, full effect when boosting
        fr.blur = if (moving) blurAmount(abs(me!!.speed)) else 0f
        val needDepth = post.hasDepth && (fx and Fx.FOG != 0 || fr.blur > 0.01f)
        post.endScene(needDepth)
        Matrix.invertM(fr.invVp, 0, vpMatrix, 0)
        if (!qaFreeze) { // velocity over one 60 Hz frame, whatever the real frame rate is
            System.arraycopy(lastVp, 0, fr.prevVp, 0, 16)
            blurDtScale = if (dt > 0f) ((1f / 60f) / dt).coerceIn(0.2f, 2.5f) else 1f
            System.arraycopy(vpMatrix, 0, lastVp, 0, 16)
        }
        if (!lastVpValid) { System.arraycopy(vpMatrix, 0, fr.prevVp, 0, 16); lastVpValid = true }
        fr.blur *= blurDtScale
        fr.camX = camera.posX; fr.camY = camera.posY + camera.renderPosYOffset; fr.camZ = camera.posZ
        val l = lp.keyLightDir; val ll = kotlin.math.sqrt(l[0] * l[0] + l[1] * l[1] + l[2] * l[2])
        fr.lightX = l[0] / ll; fr.lightY = l[1] / ll; fr.lightZ = l[2] / ll
        val lamp = track.placedProps.firstOrNull { it.isEmissiveLamp }
        val air = AirFx.of(lp)
        fr.lampK = if (lamp != null && !garageActive) air.lamp else 0f
        if (lamp != null) { fr.lampX = lamp.x; fr.lampY = lamp.y + 24f; fr.lampZ = lamp.z }
        for (i in 0..2) { fr.lampRgb[i] = lp.pointLightRgb[i]; fr.shaftRgb[i] = lp.keyLightRgb[i] }
        fr.shaftK = if (garageActive) 0f else air.shafts
        fr.time = snap.elapsedTimeSec; fr.noiseTex = noiseTexId
        System.arraycopy(shadowTexMatrix, 0, fr.shadowMat, 0, 16); fr.shadowOn = shadowValid
        if (me != null) {
            val px = me.x; val py = me.y + 0.55f; val pz = me.z; val m = vpMatrix
            val cw = m[3] * px + m[7] * py + m[11] * pz + m[15]
            if (cw > 0.1f) {
                fr.kx = (m[0] * px + m[4] * py + m[8] * pz + m[12]) / cw * 0.5f + 0.5f
                fr.ky = (m[1] * px + m[5] * py + m[9] * pz + m[13]) / cw * 0.5f + 0.5f
                fr.krx = projMatrix[0] * 1.75f / cw * 0.5f; fr.kry = projMatrix[5] * 1.35f / cw * 0.5f
            }
        }
        post.finish(fr)
    }
    private val lastVp = FloatArray(16); private var lastVpValid = false; private var blurDtScale = 1f

    /** Per-frame uniforms and textures for whichever lit variant is current. */
    private fun setupLit(track: Track, localKart: RenderKartSnapshot?, garageActive: Boolean, lp: com.example.game.LightingPreset, backdropTexId: Int, fogRgb: FloatArray) {
        GLES20.glUniform3f(L.skyAmbient, lp.skyAmbientRgb[0], lp.skyAmbientRgb[1], lp.skyAmbientRgb[2])
        GLES20.glUniform3f(L.groundAmbient, lp.groundAmbientRgb[0], lp.groundAmbientRgb[1], lp.groundAmbientRgb[2])
        GLES20.glUniform3f(L.keyLightDir, lp.keyLightDir[0], lp.keyLightDir[1], lp.keyLightDir[2])
        GLES20.glUniform3f(L.keyLightColor, lp.keyLightRgb[0], lp.keyLightRgb[1], lp.keyLightRgb[2])

        val lampProp = track.placedProps.firstOrNull { it.isEmissiveLamp }
        val ptX = if (garageActive && localKart != null) localKart.x - 4f else (lampProp?.x ?: -80f)
        val ptY = if (garageActive && localKart != null) localKart.y + 8f else ((lampProp?.y ?: 0f) + 32f)
        val ptZ = if (garageActive && localKart != null) localKart.z + 4f else (lampProp?.z ?: 0f)
        GLES20.glUniform3f(L.pointLightPos, ptX, ptY, ptZ)
        GLES20.glUniform3f(L.pointLightColor, lp.pointLightRgb[0], lp.pointLightRgb[1], lp.pointLightRgb[2])
        GLES20.glUniform3f(L.fogColor, fogRgb[0], fogRgb[1], fogRgb[2])
        GLES20.glUniform3f(L.camPos, camera.posX, camera.posY, camera.posZ)

        // Bind environment equirectangular texture to unit 1, flat normal to unit 2
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, backdropTexId)
        GLES20.glUniform1i(L.envEquirectTex, 1)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, assetRepo.getFlatNormalTexture())
        GLES20.glUniform1i(L.normalTex, 2)

        bindUnit(3, noiseTexId, L.noiseTex)
        val bakeOn = !garageActive && fx and (Fx.AO or Fx.SHADOW) != 0
        if (L.bakeTex >= 0) {
            bindUnit(5, if (bakeOn) assetRepo.getDataTexture(GroundBake.assetPath(track), repeatWrap = false) else assetRepo.getWhiteTexture(), L.bakeTex)
            GLES20.glUniform4f(L.bakeRect, 0.5f / track.deskHalfExtentX, 0.5f / track.deskHalfExtentZ, 0f, 0f)
        }
        bakeFlag = if (bakeOn) 1f else 0f
        bindUnit(4, assetRepo.getWhiteTexture(), L.roughTex)
        if (L.shadowTex >= 0) {
            bindUnit(6, post.ensureShadow(shadowResFor(budget.tier))?.depthTex ?: 0, L.shadowTex)
            GLES20.glUniformMatrix4fv(L.shadowMat, 1, false, shadowTexMatrix, 0)
            GLES20.glUniform4f(L.shadowParams, 1f / shadowResFor(budget.tier), 0.05f, if (shadowValid) 1f else 0f, 0f)
        }
        if (L.planarParams >= 0) {
            if (mirrorValid) bindUnit(7, post.mirror!!.tex, L.planarTex) else bindUnit(7, assetRepo.getWhiteTexture(), L.planarTex)
            GLES20.glUniform4f(L.planarParams, 1f / viewportWidth, 1f / viewportHeight, if (mirrorValid) 1f else 0f, post.mirrorMips.toFloat())
        }
        if (L.envTint >= 0) { val t = backdropTint(track); GLES20.glUniform3f(L.envTint, t[0] * t[0], t[1] * t[1], t[2] * t[2]) }
        if (L.aoScale >= 0) GLES20.glUniform1f(L.aoScale, if (fx and Fx.AO != 0) 1f else 0f)
        dynamicFlag = 0f; setMask(true)
        clearMaterial()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniform1i(L.baseColorTex, 0)
        if (L.ground >= 0) GLES20.glUniform4f(L.ground, 0f, 0f, 0f, 0f)
        if (L.mat >= 0) GLES20.glUniform4f(L.mat, 0f, 0f, 0f, 0f)

        if (L.paintMask >= 0) {
            GLES20.glDisableVertexAttribArray(L.paintMask)
            GLES20.glVertexAttrib1f(L.paintMask, 0f)
        }
        if (L.tangent >= 0) {
            GLES20.glDisableVertexAttribArray(L.tangent)
            GLES20.glVertexAttrib3f(L.tangent, 1f, 0f, 0f)
        }
    }

    /**
     * Part D3: Renders start grid slot decals (`grid_box.png`), track surface decals (`track.decals`,
     * sorted back-to-front, 0.05 u above the desk with polygon offset), and drift skid trails
     * (`skid_mark.png`, 2000-quad ring buffer fading over 20 s).
     */
    private fun drawTrackDecalsAndGridBoxes(track: Track, snap: WorldRenderSnapshot) {
        GLES20.glEnable(GLES20.GL_POLYGON_OFFSET_FILL)
        GLES20.glPolygonOffset(-1f, -2f)
        GLES20.glDepthMask(false)

        decalMode = true
        // 1. Start Grid Slot Boxes (`textures/decals/grid_box.png`)
        val gridBoxTexId = assetRepo.getTextureId("textures/decals/grid_box.png", repeatWrap = false)
        for (slot in track.startGrid) {
            val yawDeg = Math.toDegrees(slot.headingRad.toDouble()).toFloat()
            drawLitMeshRotated(
                mesh = flatQuadXZ,
                texId = gridBoxTexId,
                x = slot.x,
                y = slot.y + 0.01f,
                z = slot.z,
                rxDeg = 0f,
                ryDeg = yawDeg,
                rzDeg = 0f,
                sx = 2.1f,
                sy = 1f,
                sz = 2.8f,
                r = 1f, g = 1f, b = 1f, a = 0.85f,
                roughness = 0.55f
            )
        }

        // 2. Track Decals (`track.decals`) sorted back-to-front, 0.05 u above desk
        val decals: List<TrackDecal> = track.decals
        val decalCount = decals.size
        if (decalCount > 0) {
            if (sortedDecalIndices.size < decalCount) {
                sortedDecalIndices = IntArray(decalCount)
                sortedDecalDistSq = FloatArray(decalCount)
            }
            for (i in 0 until decalCount) {
                val d = decals[i]
                val dx = d.x - camera.posX
                val dz = d.z - camera.posZ
                sortedDecalIndices[i] = i
                sortedDecalDistSq[i] = dx * dx + dz * dz
            }
            // Insertion sort back-to-front (descending distance squared)
            for (i in 1 until decalCount) {
                val keyIdx = sortedDecalIndices[i]
                val keyDist = sortedDecalDistSq[i]
                var j = i - 1
                while (j >= 0 && sortedDecalDistSq[j] < keyDist) {
                    sortedDecalIndices[j + 1] = sortedDecalIndices[j]
                    sortedDecalDistSq[j + 1] = sortedDecalDistSq[j]
                    j--
                }
                sortedDecalIndices[j + 1] = keyIdx
                sortedDecalDistSq[j + 1] = keyDist
            }

            for (i in 0 until decalCount) {
                val distSq = sortedDecalDistSq[i]
                if (distSq > 360f * 360f) continue
                val d = decals[sortedDecalIndices[i]]
                val texId = assetRepo.getTextureId(d.texture, repeatWrap = false)
                val yawDeg = Math.toDegrees(d.yawRad.toDouble()).toFloat()
                drawLitMeshRotated(
                    mesh = flatQuadXZ,
                    texId = texId,
                    x = d.x,
                    y = 0.03f, // 0.05 u above desk (-0.02f + 0.05f = 0.03f)
                    z = d.z,
                    rxDeg = 0f,
                    ryDeg = yawDeg,
                    rzDeg = 0f,
                    sx = d.size,
                    sy = 1f,
                    sz = d.size,
                    r = 1f, g = 1f, b = 1f, a = 0.92f,
                    roughness = 0.65f
                )
            }
        }

        decalMode = false
        // 3. Emit & Render Drift Skid Marks (`textures/decals/skid_mark.png`, 2000-quad ring buffer, 20 s fade)
        val nowSec = snap.elapsedTimeSec
        // v7.3: continuous tyre trails — each mark is a segment from the wheel's previous position
        // to its current one (fixed-spacing stamps left dashed gaps whenever a frame covered > 1 u)
        for (k in snap.karts) {
            val slot = k.slotIndex.coerceIn(0, GameConstants.MAX_RACERS - 1)
            val drifting = budget.skidMarks && k.isDrifting && abs(k.speed) > 6f && !k.isOffTrack
            val yawRad = k.headingRad + k.visualYawOffsetRad
            val rightX = cos(yawRad); val rightZ = -sin(yawRad)
            val fwdX = sin(yawRad); val fwdZ = cos(yawRad)
            for (side in 0..1) {
                val sgn = if (side == 0) -1f else 1f
                val wx = k.x + rightX * (0.80f * sgn) - fwdX * 1.0f
                val wz = k.z + rightZ * (0.80f * sgn) - fwdZ * 1.0f
                val i = slot * 2 + side
                if (!drifting || !skidWheelActive[i]) {
                    skidWheelActive[i] = drifting
                    skidWheelX[i] = wx; skidWheelZ[i] = wz
                    continue
                }
                val dx = wx - skidWheelX[i]; val dz = wz - skidWheelZ[i]
                val d = hypot(dx, dz)
                if (d < 0.6f) continue
                if (d > 6f) { skidWheelX[i] = wx; skidWheelZ[i] = wz; continue } // teleport / respawn
                val c = skidWriteCursor
                skidX[c] = (wx + skidWheelX[i]) * 0.5f
                skidY[c] = k.y + 0.04f
                skidZ[c] = (wz + skidWheelZ[i]) * 0.5f
                skidYawDeg[c] = Math.toDegrees(kotlin.math.atan2(dx, dz).toDouble()).toFloat()
                skidLen[c] = d + 0.12f
                skidBirthSec[c] = nowSec
                skidWriteCursor = (skidWriteCursor + 1) % maxSkidMarks
                if (skidTotalCount < maxSkidMarks) skidTotalCount++
                skidWheelX[i] = wx; skidWheelZ[i] = wz
            }
        }

        // v7: all skid marks in ONE batched draw (was one draw call + uniform upload per quad —
        // up to ~2000 calls per frame with a full field drifting, a real frame-time spike).
        if (skidTotalCount > 0 && budget.skidMarks) {
            val fb = skidBatch
            fb.clear()
            var verts = 0
            for (i in 0 until skidTotalCount) {
                val age = nowSec - skidBirthSec[i]
                if (age < 0f || age >= 20f) continue
                val dx = skidX[i] - camera.posX
                val dz = skidZ[i] - camera.posZ
                if (dx * dx + dz * dz > 140f * 140f) continue
                val alpha = (1f - age / 20f).coerceIn(0f, 1f) * 0.55f
                val yaw = Math.toRadians(skidYawDeg[i].toDouble()).toFloat()
                val hl = skidLen[i] * 0.5f
                val fx = sin(yaw) * hl; val fz = cos(yaw) * hl
                val rx = cos(yaw) * 0.17f; val rz = -sin(yaw) * 0.17f
                val cx = skidX[i]; val cy = skidY[i]; val cz = skidZ[i]
                val ax = cx - fx - rx; val az = cz - fz - rz
                val bx = cx - fx + rx; val bz = cz - fz + rz
                val ccx = cx + fx + rx; val ccz = cz + fz + rz
                val dx2 = cx + fx - rx; val dz2 = cz + fz - rz
                fun v(x: Float, z: Float) { fb.put(x); fb.put(cy); fb.put(z); fb.put(0.07f); fb.put(0.07f); fb.put(0.08f); fb.put(alpha) }
                v(ax, az); v(bx, bz); v(ccx, ccz)
                v(ax, az); v(ccx, ccz); v(dx2, dz2)
                verts += 6
            }
            if (verts > 0) {
                blendUnlit(0f)
                GLES20.glUseProgram(unlitProgram)
                GLES20.glUniformMatrix4fv(unlitMvpLoc, 1, false, vpMatrix, 0)
                GLES20.glUniform4f(unlitTintLoc, 1f, 1f, 1f, 1f)
                val stride = Meshes.UNLIT_STRIDE_BYTES
                fb.position(0)
                GLES20.glEnableVertexAttribArray(unlitPosLoc)
                GLES20.glVertexAttribPointer(unlitPosLoc, 3, GLES20.GL_FLOAT, false, stride, fb)
                fb.position(3)
                GLES20.glEnableVertexAttribArray(unlitColorLoc)
                GLES20.glVertexAttribPointer(unlitColorLoc, 4, GLES20.GL_FLOAT, false, stride, fb)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, verts)
                GLES20.glDisableVertexAttribArray(unlitColorLoc)
                GLES20.glDisableVertexAttribArray(unlitPosLoc)
                GLES20.glUseProgram(L.id)
            }
        }

        GLES20.glDepthMask(true)
        GLES20.glDisable(GLES20.GL_POLYGON_OFFSET_FILL)
    }

    private fun backdropTint(track: Track): FloatArray = when {
        isGarageStageActive -> floatArrayOf(0.88f, 0.90f, 0.96f)
        track.lightingPreset == com.example.game.LightingPreset.NIGHT_RGB -> floatArrayOf(0.55f, 0.62f, 0.85f)
        track.lightingPreset == com.example.game.LightingPreset.MIDNIGHT_CITY -> floatArrayOf(0.52f, 0.58f, 0.78f)
        track.lightingPreset == com.example.game.LightingPreset.DUSK_LAMP ||
            track.lightingPreset == com.example.game.LightingPreset.LIBRARY_WARM -> floatArrayOf(0.95f, 0.86f, 0.76f)
        else -> floatArrayOf(1.0f, 1.0f, 1.0f)
    }

    private fun drawBackdropDome(texId: Int, track: Track) {
        if (backdropProgram == 0) return
        GLES20.glDepthMask(false)
        GLES20.glUseProgram(backdropProgram)

        Matrix.setIdentityM(modelMatrix, 0)
        Matrix.translateM(modelMatrix, 0, camera.posX, camera.posY * 0.25f, camera.posZ)
        Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, modelMatrix, 0)
        GLES20.glUniformMatrix4fv(backdropMvpLoc, 1, false, mvpMatrix, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glUniform1i(backdropTexLoc, 0)
        if (backdropIsSrgbLoc >= 0) {
            GLES20.glUniform1f(backdropIsSrgbLoc, if (assetRepo.isTextureHardwareSrgb(texId)) 1f else 0f)
        }

        val tint = backdropTint(track)
        if (backdropAlphaLoc >= 0) GLES20.glUniform1f(backdropAlphaLoc, if (maskOn) 0f else 1f)
        GLES20.glUniform3f(backdropTintLoc, tint[0], tint[1], tint[2])

        backdropSphere.vbo.bind()
        attr(backdropPosLoc, 3, Meshes.BACKDROP_STRIDE_BYTES, 0)
        attr(backdropTexCoordLoc, 2, Meshes.BACKDROP_STRIDE_BYTES, 3)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, backdropSphere.vertexCount)
        GpuBuffer.unbind()
        GLES20.glDisableVertexAttribArray(backdropPosLoc)
        GLES20.glDisableVertexAttribArray(backdropTexCoordLoc)
        GLES20.glDepthMask(true)
    }

    private val shadowMatrix = FloatArray(16)
    private val shadowModelMatrix = FloatArray(16)
    private val kartShadowSampleIdx = IntArray(GameConstants.MAX_RACERS) { -1 }

    /** Road height under a kart (interpolated + banked), with a per-slot cached spline window. */
    private fun kartGroundY(k: com.example.game.RenderKartSnapshot, track: Track): Float {
        val slot = k.slotIndex.coerceIn(0, GameConstants.MAX_RACERS - 1)
        val near = track.findNearestSampleWindowed(k.x, k.y, k.z, kartShadowSampleIdx[slot], 30)
        kartShadowSampleIdx[slot] = near.sample.index
        val f = track.surfaceFrame(near.sample, k.x, k.z)
        return com.example.game.KartPhysics.bankedSurfaceY(f, track.roadWidth * 0.5f)
    }

    /** Projects geometry onto the plane y = groundY along directional light L (column-major). */
    private fun buildPlanarShadowMatrix(out: FloatArray, groundY: Float, lx: Float, ly: Float, lz: Float) {
        val plane = floatArrayOf(0f, 1f, 0f, -groundY)
        val light = floatArrayOf(lx, ly, lz, 0f)
        val dot = ly
        for (col in 0 until 4) for (row in 0 until 4) {
            out[col * 4 + row] = (if (row == col) dot else 0f) - light[row] * plane[col]
        }
    }

    private fun drawAllContactShadows(track: Track, snap: WorldRenderSnapshot, garageActive: Boolean) {
        if (unlitProgram == 0) return
        GLES20.glUseProgram(unlitProgram)
        GLES20.glDepthMask(false)

        contactShadowDisc.vbo.bind()
        attr(unlitPosLoc, 3, Meshes.UNLIT_STRIDE_BYTES, 0)
        attr(unlitColorLoc, 4, Meshes.UNLIT_STRIDE_BYTES, 3)

        fun drawDisc(x: Float, y: Float, z: Float, sx: Float, sz: Float, yawDeg: Float, alphaScale: Float) {
            Matrix.setIdentityM(modelMatrix, 0)
            Matrix.translateM(modelMatrix, 0, x, y, z)
            if (yawDeg != 0f) Matrix.rotateM(modelMatrix, 0, yawDeg, 0f, 1f, 0f)
            Matrix.scaleM(modelMatrix, 0, sx, 1f, sz)
            Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, modelMatrix, 0)
            GLES20.glUniformMatrix4fv(unlitMvpLoc, 1, false, mvpMatrix, 0)
            GLES20.glUniform4f(unlitTintLoc, 1f, 1f, 1f, alphaScale)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, contactShadowDisc.vertexCount)
        }

        if (!garageActive) {
            // Contact AO under placed landmarks (0.6 u halo + prop radius, Part D9)
            for (p in track.placedProps) {
                if (fx and Fx.AO != 0) break // baked into the ground map
                if (p.isPylon) continue
                val dx = p.x - camera.posX
                val dz = p.z - camera.posZ
                if (dx * dx + dz * dz > 220f * 220f) continue
                val diam = (p.radius * 2.0f + 1.2f).coerceIn(2.5f, 36f)
                drawDisc(p.x, p.y + 0.025f, p.z, diam, diam, 0f, 0.85f)
            }

            // Contact AO under knockable pylons
            for (py in snap.pylons) {
                val dx = py.x - camera.posX
                val dz = py.z - camera.posZ
                if (dx * dx + dz * dz > 160f * 160f) continue
                val diam = (py.radius * 2.0f + 0.6f).coerceIn(2.2f, 6.0f)
                drawDisc(py.x, py.y.coerceAtLeast(0f) + 0.045f, py.z, diam, diam, 0f, 0.78f)
            }
        }

        // Soft oval AO under every kart (v7.3: lighter — the real projected shadow is drawn below)
        val lp = if (garageActive) com.example.game.LightingPreset.SUNNY_STUDIO else track.lightingPreset
        for (k in snap.karts) {
            if (garageActive && k.slotIndex != snap.localSlotIndex) continue
            val yawDeg = Math.toDegrees((k.headingRad + k.visualYawOffsetRad).toDouble()).toFloat()
            val groundY = if (garageActive) k.y else kartGroundY(k, track)
            val heightAboveRoad = (k.y - groundY).coerceAtLeast(0f)
            val fade = (1f - heightAboveRoad * 0.14f).coerceIn(0.25f, 1f)
            val shrink = (1f - heightAboveRoad * 0.06f).coerceIn(0.65f, 1f)
            val alpha = (if (k.isGhostMode) 0.30f else if (fx and Fx.SHADOW != 0) 0.80f else 0.62f) * fade
            drawDisc(
                x = k.x,
                y = groundY + 0.055f,
                z = k.z,
                sx = 2.1f * shrink,
                sz = 3.4f * shrink,
                yawDeg = yawDeg,
                alphaScale = alpha
            )
        }

        // v7.3: real car-shaped shadows — each DRM1 kart flattened onto the road along the key light
        // (planar projection). Depth-tested against itself so overlapping triangles darken once.
        // stencil: each pixel gets darkened at most once (no dark rims where projected faces overlap)
        GLES20.glDepthMask(!hasStencil)
        if (hasStencil) {
            GLES20.glEnable(GLES20.GL_STENCIL_TEST)
            GLES20.glStencilFunc(GLES20.GL_EQUAL, 0, 0xFF)
            GLES20.glStencilOp(GLES20.GL_KEEP, GLES20.GL_KEEP, GLES20.GL_INCR)
        }
        GLES20.glEnable(GLES20.GL_POLYGON_OFFSET_FILL)
        GLES20.glPolygonOffset(-3f, -6f)
        GLES20.glDisableVertexAttribArray(unlitColorLoc)
        GLES20.glUniform4f(unlitTintLoc, 1f, 1f, 1f, 1f)
        var lx = lp.keyLightDir[0]; var ly = lp.keyLightDir[1]; var lz = lp.keyLightDir[2]
        val ll = kotlin.math.sqrt(lx * lx + ly * ly + lz * lz).coerceAtLeast(1e-3f)
        lx /= ll; ly /= ll; lz /= ll
        if (ly < 0.55f) { // keep shadows compact under low sun so they read as contact, not smears
            val t = (0.55f - ly) / 0.55f
            lx *= (1f - t * 0.5f); lz *= (1f - t * 0.5f); ly = 0.55f
        }
        for (k in snap.karts) {
            if (fx and Fx.SHADOW != 0) break // the shadow map does this, softly
            if (!budget.planarShadows && !garageActive) break
            if (garageActive && k.slotIndex != snap.localSlotIndex) continue
            if (k.bodyType.isDrm2 || k.isInvulnerableFlashing) continue
            val dx = k.x - camera.posX; val dz = k.z - camera.posZ
            if (dx * dx + dz * dz > 70f * 70f) continue
            val model = assetRepo.getDrm1Model(k.bodyType.drmAssetPath) ?: continue
            val groundY = if (garageActive) k.y else kartGroundY(k, track)
            val h = (k.y - groundY).coerceAtLeast(0f)
            val a = (0.40f * (1f - h * 0.12f)).coerceIn(0.12f, 0.40f) * (if (k.isGhostMode) 0.5f else 1f)
            GLES20.glVertexAttrib4f(unlitColorLoc, 0.02f, 0.02f, 0.05f, a)
            buildPlanarShadowMatrix(shadowMatrix, groundY + 0.075f, lx, ly, lz)
            val yawDeg = Math.toDegrees((k.headingRad + k.visualYawOffsetRad).toDouble()).toFloat()
            val pitchDeg = Math.toDegrees(k.visualPitchRad.toDouble()).toFloat()
            val rollDeg = Math.toDegrees(k.visualRollRad.toDouble()).toFloat()
            for (part in model.parts) {
                Matrix.setIdentityM(partMatrix, 0)
                Matrix.translateM(partMatrix, 0, k.x, k.y, k.z)
                Matrix.rotateM(partMatrix, 0, yawDeg, 0f, 1f, 0f)
                if (pitchDeg != 0f) Matrix.rotateM(partMatrix, 0, pitchDeg, 1f, 0f, 0f)
                if (rollDeg != 0f) Matrix.rotateM(partMatrix, 0, rollDeg, 0f, 0f, 1f)
                Matrix.scaleM(partMatrix, 0, 1.32f, 1.32f, 1.32f)
                Matrix.translateM(partMatrix, 0, part.pivotX, part.pivotY, part.pivotZ)
                Matrix.multiplyMM(shadowModelMatrix, 0, shadowMatrix, 0, partMatrix, 0)
                Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, shadowModelMatrix, 0)
                GLES20.glUniformMatrix4fv(unlitMvpLoc, 1, false, mvpMatrix, 0)
                part.vbo.bind()
                attr(unlitPosLoc, 3, DrmModelLoader.DRM_STRIDE_BYTES, 0)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, part.vertexCount)
            }
        }
        GLES20.glDisable(GLES20.GL_POLYGON_OFFSET_FILL)
        if (hasStencil) GLES20.glDisable(GLES20.GL_STENCIL_TEST)
        GLES20.glDepthMask(true)
        GLES20.glDisableVertexAttribArray(unlitPosLoc)
        GpuBuffer.unbind()
    }

    private fun drawStartFinishGantry(s0: SplineSample, roadWidth: Float, countdownLightsLit: Int) {
        val sYawDeg = Math.toDegrees(s0.headingRad.toDouble()).toFloat()
        val halfW = roadWidth * 0.5f + 1.15f
        val leftX = s0.pos.x - s0.rightX * halfW
        val leftZ = s0.pos.z - s0.rightZ * halfW
        val rightX = s0.pos.x + s0.rightX * halfW
        val rightZ = s0.pos.z + s0.rightZ * halfW
        val whiteTex = assetRepo.getWhiteTexture()

        drawLitMesh(
            unitCube, whiteTex,
            x = leftX, y = s0.pos.y + 3.0f, z = leftZ,
            sx = 0.7f, sy = 6.0f, sz = 0.7f,
            r = 0.95f, g = 0.18f, b = 0.36f, a = 1f,
            metallic = 0.4f, roughness = 0.35f
        )
        drawLitMesh(
            unitCube, whiteTex,
            x = rightX, y = s0.pos.y + 3.0f, z = rightZ,
            sx = 0.7f, sy = 6.0f, sz = 0.7f,
            r = 0.95f, g = 0.18f, b = 0.36f, a = 1f,
            metallic = 0.4f, roughness = 0.35f
        )
        drawLitMeshRotated(
            unitCube, assetRepo.getTextureId("textures/surfaces/checker_finish.png", repeatWrap = true),
            x = s0.pos.x, y = s0.pos.y + 5.6f, z = s0.pos.z,
            rxDeg = 0f, ryDeg = sYawDeg, rzDeg = 0f,
            sx = halfW * 2.15f, sy = 0.95f, sz = 0.75f,
            r = 1f, g = 1f, b = 1f, a = 1f,
            roughness = 0.4f
        )

        for (lightIdx in 0..2) {
            val offsetLat = (lightIdx - 1) * 2.2f
            val lx = s0.pos.x + s0.rightX * offsetLat
            val lz = s0.pos.z + s0.rightZ * offsetLat
            val isGreen = countdownLightsLit >= 4
            val isRedLit = countdownLightsLit in (lightIdx + 1)..3
            val (lr, lg, lb) = when {
                isGreen -> Triple(0.10f, 0.98f, 0.42f)
                isRedLit -> Triple(1.0f, 0.15f, 0.22f)
                else -> Triple(0.25f, 0.28f, 0.32f)
            }
            if (isGreen || isRedLit) setEmissive(lr * lr, lg * lg, lb * lb, 2.2f)
            drawLitMesh(
                unitSphere, whiteTex,
                x = lx, y = s0.pos.y + 4.9f, z = lz,
                sx = 0.85f, sy = 0.85f, sz = 0.85f,
                r = lr, g = lg, b = lb, a = 1f,
                roughness = 0.2f
            )
        }

        setEmissive(0f, 0f, 0f, 0f)
        val drmFlag = assetRepo.getDrm1Model("models/flag.drm")
        if (drmFlag != null) {
            drawDrm1ModelSimple(drmFlag, leftX, s0.pos.y + 6.0f, leftZ, sYawDeg, 2.2f, floatArrayOf(1f, 0.8f, 0.1f), 1f)
            drawDrm1ModelSimple(drmFlag, rightX, s0.pos.y + 6.0f, rightZ, sYawDeg, 2.2f, floatArrayOf(0f, 0.95f, 0.82f), 1f)
        }
    }

    private fun drawDynamicHazard(haz: RenderDynamicHazardSnapshot) {
        val c = Meshes.hexToRgb(haz.colorHex)
        val yawDeg = Math.toDegrees(haz.rotationRad.toDouble()).toFloat()
        when (haz.kind) {
            DynamicHazardKind.ROLLING_PEA -> {
                val m = assetRepo.getDrm2Model("models/items/marble.drm")
                if (m != null) {
                    val sc = (haz.radius * 2f / m.sizeMetersY).coerceIn(40f, 400f)
                    drawDrm2Model(m, haz.x, haz.y - haz.radius, haz.z, yawDeg, yawDeg * 2f, 0f, sc, spinAboutCenter = true)
                } else {
                    drawLitMesh(unitSphere, assetRepo.getWhiteTexture(), haz.x, haz.y, haz.z, haz.radius * 2f, haz.radius * 2f, haz.radius * 2f, c[0], c[1], c[2], 1f)
                }
            }
            DynamicHazardKind.SCISSORS_GATE -> {
                drawLitMeshRotated(
                    unitCube, assetRepo.getWhiteTexture(),
                    haz.x, haz.y + 0.8f, haz.z,
                    0f, yawDeg, 25f,
                    haz.radius * 2.4f, 1.8f, 0.35f,
                    c[0], c[1], c[2], 1f,
                    metallic = 0.8f, roughness = 0.22f
                )
            }
            DynamicHazardKind.SPINNING_TOP -> {
                val pawn = assetRepo.getDrm2Model("models/props/chess_queen_b.drm")
                if (pawn != null) {
                    drawDrm2Model(pawn, haz.x, haz.y - 0.8f, haz.z, yawDeg * 4f, 10f, 0f, 45f)
                } else {
                    drawLitMeshRotated(
                        unitSphere, assetRepo.getWhiteTexture(),
                        haz.x, haz.y + 0.6f, haz.z,
                        12f, yawDeg, 0f,
                        haz.radius * 2.1f, 1.4f, haz.radius * 2.1f,
                        c[0], c[1], c[2], 1f
                    )
                }
            }
        }
    }

    /**
     * v6: boost pad chevrons must point in the DRIVING direction. The chevron texture points to
     * v=0 (quad local -Z) while kart forward is local +Z, and hand-authored pad yaws didn't always
     * match the track — so derive the yaw from the spline tangent and add PI to flip the decal.
     */
    private val boostPadYawCache = HashMap<Long, Float>()

    private fun boostPadDecalYawDeg(prop: TrackProp, track: Track): Float {
        val key = (track.id.toLong() shl 40) xor (java.lang.Float.floatToIntBits(prop.x).toLong() shl 20) xor java.lang.Float.floatToIntBits(prop.z).toLong()
        val yawRad = boostPadYawCache.getOrPut(key) {
            if (track.samples.isEmpty()) {
                prop.yawRad + PI.toFloat()
            } else {
                val nearest = track.findNearestSample(prop.x, prop.z).first
                atan2(nearest.tangentX, nearest.tangentZ) + PI.toFloat()
            }
        }
        return Math.toDegrees(yawRad.toDouble()).toFloat()
    }

    /**
     * v7: ramps are drawn as the same slope the physics drives on — rising along the driving
     * direction from road level to the lip, with a solid riser under the lip.
     */
    private fun drawSlopedRamp(prop: TrackProp, ramp: com.example.game.RampFrame, c1: FloatArray) {
        val length = ramp.halfLength * 2f
        val slopeRad = atan2(ramp.rise, length)
        val slabLen = kotlin.math.sqrt(length * length + ramp.rise * ramp.rise)
        val thickness = 0.16f
        val yawDeg = Math.toDegrees(atan2(ramp.tangentX, ramp.tangentZ).toDouble()).toFloat()
        val pitchDeg = -Math.toDegrees(slopeRad.toDouble()).toFloat()
        val isRuler = prop.kind == PropKind.RULER_RAMP
        val tex = if (isRuler) assetRepo.getTextureId("textures/surfaces/ruler_strip.png", repeatWrap = false) else assetRepo.getWhiteTexture()
        val r = if (isRuler) 1f else c1[0]
        val g = if (isRuler) 1f else c1[1]
        val b = if (isRuler) 1f else c1[2]
        // slab: its top face runs from (entry, baseY) to (lip, baseY + rise)
        val cy = ramp.baseY + ramp.rise * 0.5f - (thickness * 0.5f) * cos(slopeRad) + 0.02f
        drawLitMeshRotated(
            unitCube, tex,
            ramp.centerX, cy, ramp.centerZ,
            pitchDeg, yawDeg, 0f,
            ramp.halfWidth * 2f, thickness, slabLen,
            r, g, b, 1f,
            metallic = if (isRuler) 0.05f else 0.6f, roughness = if (isRuler) 0.4f else 0.3f
        )
        // riser block under the lip so the ramp reads as a solid wedge, not a floating plank
        val riserLen = length * 0.10f
        val off = ramp.halfLength - riserLen * 0.5f
        val sec = Meshes.hexToRgb(prop.secondaryHex)
        drawLitMeshRotated(
            unitCube, assetRepo.getWhiteTexture(),
            ramp.centerX + ramp.tangentX * off, ramp.baseY + ramp.rise * 0.47f, ramp.centerZ + ramp.tangentZ * off,
            0f, yawDeg, 0f,
            ramp.halfWidth * 2f * 0.96f, ramp.rise * 0.94f, riserLen,
            sec[0], sec[1], sec[2], 1f,
            metallic = 0.1f, roughness = 0.6f
        )
    }

    private fun drawFunctionalTrackProp(prop: TrackProp, track: Track) {
        val c1 = Meshes.hexToRgb(prop.colorHex)
        val yawDeg = Math.toDegrees(prop.yawRad.toDouble()).toFloat()
        val pitchDeg = Math.toDegrees(prop.pitchRad.toDouble()).toFloat()

        val ramp = if (prop.isRamp) track.rampFrames[prop] else null
        if (ramp != null && (prop.kind == PropKind.RULER_RAMP || prop.kind == PropKind.LAPTOP_BRIDGE || prop.kind == PropKind.CUTTING_BOARD)) {
            drawSlopedRamp(prop, ramp, c1)
            return
        }

        when (prop.kind) {
            PropKind.RULER_RAMP -> {
                val rulerTex = assetRepo.getTextureId("textures/surfaces/ruler_strip.png", repeatWrap = false)
                drawLitMeshRotated(
                    unitCube, rulerTex,
                    prop.x, prop.y + prop.sy * 0.35f, prop.z,
                    pitchDeg, yawDeg, 0f,
                    prop.sx, prop.sy * 0.3f, prop.sz,
                    1f, 1f, 1f, 1f,
                    roughness = 0.4f
                )
            }
            PropKind.LAPTOP_BRIDGE, PropKind.CUTTING_BOARD -> {
                drawLitMeshRotated(
                    unitCube, assetRepo.getWhiteTexture(),
                    prop.x, prop.y + prop.sy * 0.35f, prop.z,
                    pitchDeg, yawDeg, 0f,
                    prop.sx, prop.sy * 0.3f, prop.sz,
                    c1[0], c1[1], c1[2], 1f,
                    metallic = 0.6f, roughness = 0.3f
                )
            }
            PropKind.STICKY_BOOST_PAD -> {
                // Part D3: Use `textures/decals/boost_chevrons.png` on boost pads
                val boostChevronTex = assetRepo.getTextureId("textures/decals/boost_chevrons.png", repeatWrap = false)
                drawLitMeshRotated(
                    unitCube, assetRepo.getWhiteTexture(),
                    prop.x, prop.y + prop.sy * 0.4f, prop.z,
                    0f, yawDeg, 0f,
                    prop.sx, prop.sy * 0.8f, prop.sz,
                    c1[0], c1[1], c1[2], 0.85f,
                    roughness = 0.25f
                )
                GLES20.glEnable(GLES20.GL_POLYGON_OFFSET_FILL)
                GLES20.glPolygonOffset(-1f, -2f)
                decalMode = true
                setEmissive(0.10f, 0.85f, 0.95f, 0.9f)
                drawLitMeshRotated(
                    flatQuadXZ, boostChevronTex,
                    prop.x, prop.y + prop.sy + 0.02f, prop.z,
                    0f, boostPadDecalYawDeg(prop, track), 0f,
                    prop.sx * 0.92f, 1f, prop.sz * 0.92f,
                    1f, 1f, 1f, 0.98f,
                    roughness = 0.20f
                )
                decalMode = false
                setEmissive(0f, 0f, 0f, 0f)
                GLES20.glDisable(GLES20.GL_POLYGON_OFFSET_FILL)
            }
            PropKind.PENNANT_FLAG -> {
                val drmFlag = assetRepo.getDrm1Model("models/flag.drm")
                if (drmFlag != null) {
                    drawDrm1ModelSimple(drmFlag, prop.x, prop.y, prop.z, yawDeg, prop.sy * 0.45f, c1, 1f)
                }
            }
            PropKind.STEAM_CLOUD -> {
                val drmCloud = assetRepo.getDrm1Model("models/cloud.drm")
                if (drmCloud != null) {
                    drawDrm1ModelSimple(drmCloud, prop.x, prop.y, prop.z, yawDeg, prop.sx * 0.45f, c1, 0.82f)
                }
            }
            else -> Unit
        }
    }

    private fun drawGhostKart3D(ghost: RenderGhostSnapshot) {
        val yawDeg = Math.toDegrees(ghost.headingRad.toDouble()).toFloat()
        val bodyRgb = Meshes.hexToRgb(ghost.colorHex)
        if (ghost.bodyType.isDrm2) {
            val drm2 = assetRepo.getDrm2Model(ghost.bodyType.drmAssetPath)
            if (drm2 != null) {
                drawDrm2Model(drm2, ghost.x, ghost.y, ghost.z, yawDeg, 0f, 0f, scale = 58f, forceAlpha = 0.42f)
                return
            }
        }
        val drmModel = assetRepo.getDrm1Model(ghost.bodyType.drmAssetPath)
        if (drmModel != null) {
            drawDrm1ModelSimple(
                model = drmModel,
                x = ghost.x, y = ghost.y, z = ghost.z,
                yawDeg = yawDeg,
                scale = 1.32f,
                paintRgb = bodyRgb,
                alpha = 0.42f
            )
        } else {
            drawLitMeshRotated(
                unitCube, assetRepo.getWhiteTexture(),
                x = ghost.x, y = ghost.y + 0.4f, z = ghost.z,
                rxDeg = 0f, ryDeg = yawDeg, rzDeg = 0f,
                sx = 1.42f, sy = 0.45f, sz = 2.20f,
                r = bodyRgb[0], g = bodyRgb[1], b = bodyRgb[2], a = 0.42f
            )
        }
    }

    /**
     * Rivals that sit *on the line* between the camera and your kart fade so they never hide you.
     * v7.3 faded anything closer to the camera than you — a car running alongside or just behind
     * you (small ones especially) dropped to ~25% opacity and looked like it vanished. Now the fade
     * needs real overlap: inside the camera→you corridor (about a kart wide), and it never goes
     * below 45%.
     */
    private fun occluderFade(kart: RenderKartSnapshot, me: RenderKartSnapshot): Float {
        val px = me.x - camera.posX
        val pz = me.z - camera.posZ
        val dPlayer = kotlin.math.sqrt(px * px + pz * pz)
        if (dPlayer < 0.5f) return 1f
        val dirX = px / dPlayer
        val dirZ = pz / dPlayer
        val kx = kart.x - camera.posX
        val kz = kart.z - camera.posZ
        val along = kx * dirX + kz * dirZ
        if (along <= 0.3f || along >= dPlayer - 0.6f) return 1f
        val lateral = kotlin.math.abs(kx * dirZ - kz * dirX)
        val corridor = 1.35f
        if (lateral >= corridor) return 1f
        val overlap = 1f - lateral / corridor          // 1 = dead centre of your view line
        val nearness = (1f - (along - 0.3f) / 4.5f).coerceIn(0f, 1f)
        return (1f - 0.55f * overlap * (0.4f + 0.6f * nearness)).coerceIn(0.45f, 1f)
    }

    private fun drawKart3D(
        kart: RenderKartSnapshot,
        forceAlpha: Float,
        isBattleMode: Boolean,
        paintFinishIndex: Int = 0
    ) {
        val totalYawRad = kart.headingRad + kart.visualYawOffsetRad
        val yawDeg = Math.toDegrees(totalYawRad.toDouble()).toFloat()
        val rollDeg = Math.toDegrees(kart.visualRollRad.toDouble()).toFloat()
        val pitchDeg = Math.toDegrees(kart.visualPitchRad.toDouble()).toFloat()
        val activeColorHex = if (kart.paintTintHex != 0L) kart.paintTintHex else kart.colorHex
        val baseRgb = Meshes.hexToRgb(activeColorHex)

        // Part E5: Paint Finish (0=Gloss, 1=Matte, 2=Metallic, 3=Pearl). v7: on DRM1 cars the finish
        // only applies to painted panels (PaintSpec); this pair is used for the DRM2 toy car.
        val (finishMetallic, finishRoughness) = when (paintFinishIndex % 4) {
            1 -> Pair(0.08f, 0.78f) // Matte
            2 -> Pair(0.88f, 0.16f) // Metallic
            3 -> Pair(0.62f, 0.12f) // Pearl
            else -> Pair(0.28f, 0.22f) // Gloss
        }

        // DRM2 toy car keeps its hue-shift liveries; DRM1 cars get real livery patterns in the shader
        val hueShiftRad = (kart.liveryIndex % 3) * 2.094395f // 0°, +120°, +240°
        val bodyRgb = baseRgb

        if (kart.bodyType.isDrm2) {
            val toyCarModel = assetRepo.getDrm2Model(kart.bodyType.drmAssetPath)
            if (toyCarModel != null) {
                drawDrm2Model(
                    model = toyCarModel,
                    x = kart.x, y = kart.y, z = kart.z,
                    yawDeg = yawDeg, pitchDeg = pitchDeg, rollDeg = rollDeg,
                    scale = 58f,
                    hueShiftRad = hueShiftRad,
                    forceAlpha = forceAlpha,
                    overrideMetallic = finishMetallic,
                    overrideRoughness = finishRoughness
                )
            }
        } else {
            val drmModel = assetRepo.getDrm1Model(kart.bodyType.drmAssetPath)
            if (drmModel != null) {
                val steerDeg = Math.toDegrees(kart.frontWheelSteerRad.toDouble()).toFloat()
                val spinDeg = Math.toDegrees(kart.wheelSpinRad.toDouble()).toFloat()
                val kartScale = 1.32f
                val paintSpec = buildPaintSpec(drmModel, bodyRgb, kart.liveryIndex, paintFinishIndex)

                for (part in drmModel.parts) {
                    Matrix.setIdentityM(partMatrix, 0)
                    Matrix.translateM(partMatrix, 0, kart.x, kart.y, kart.z)
                    Matrix.rotateM(partMatrix, 0, yawDeg, 0f, 1f, 0f)
                    if (pitchDeg != 0f) Matrix.rotateM(partMatrix, 0, pitchDeg, 1f, 0f, 0f)
                    if (rollDeg != 0f) Matrix.rotateM(partMatrix, 0, rollDeg, 0f, 0f, 1f)
                    Matrix.scaleM(partMatrix, 0, kartScale, kartScale, kartScale)
                    Matrix.translateM(partMatrix, 0, part.pivotX, part.pivotY, part.pivotZ)

                    if (part.isFrontSteered && steerDeg != 0f) {
                        Matrix.rotateM(partMatrix, 0, steerDeg, 0f, 1f, 0f)
                    }
                    if (part.isWheel && spinDeg != 0f) {
                        Matrix.rotateM(partMatrix, 0, spinDeg, 1f, 0f, 0f)
                    }

                    renderDrm1PartBuffer(
                        part = part,
                        matrix = partMatrix,
                        paintR = bodyRgb[0],
                        paintG = bodyRgb[1],
                        paintB = bodyRgb[2],
                        alpha = forceAlpha,
                        metallic = if (part.isWheel) 0.1f else 0.12f,
                        roughness = if (part.isWheel) 0.78f else 0.42f,
                        paint = paintSpec
                    )
                }
            } else {
                // Procedural Fallback if DRM asset is missing
                val whiteTex = assetRepo.getWhiteTexture()
                fun drawLocalPart(lx: Float, ly: Float, lz: Float, sx: Float, sy: Float, sz: Float, r: Float, g: Float, b: Float, mesh: GlMesh = unitCube) {
                    Matrix.setIdentityM(modelMatrix, 0)
                    Matrix.translateM(modelMatrix, 0, kart.x, kart.y, kart.z)
                    Matrix.rotateM(modelMatrix, 0, yawDeg, 0f, 1f, 0f)
                    if (pitchDeg != 0f) Matrix.rotateM(modelMatrix, 0, pitchDeg, 1f, 0f, 0f)
                    if (rollDeg != 0f) Matrix.rotateM(modelMatrix, 0, rollDeg, 0f, 0f, 1f)
                    Matrix.translateM(modelMatrix, 0, lx, ly, lz)
                    Matrix.scaleM(modelMatrix, 0, sx, sy, sz)
                    renderLitMeshBuffer(mesh, whiteTex, r, g, b, forceAlpha, metallic = finishMetallic, roughness = finishRoughness)
                }

                drawLocalPart(0f, 0.40f, 0f, 1.42f, 0.45f, 2.20f, bodyRgb[0], bodyRgb[1], bodyRgb[2])
                drawLocalPart(0f, 0.32f, 1.15f, 1.05f, 0.28f, 0.50f, bodyRgb[0] * 0.9f, bodyRgb[1] * 0.9f, bodyRgb[2] * 0.9f)
                drawLocalPart(0f, 0.90f, -0.95f, 1.50f, 0.12f, 0.40f, 0.98f, 0.80f, 0.08f)

                val wheelCoords = arrayOf(
                    floatArrayOf(-0.85f, 0.35f, 0.74f),
                    floatArrayOf(0.85f, 0.35f, 0.74f),
                    floatArrayOf(-0.85f, 0.35f, -0.74f),
                    floatArrayOf(0.85f, 0.35f, -0.74f)
                )
                for (wp in wheelCoords) {
                    drawLocalPart(wp[0], wp[1], wp[2], 0.34f, 0.36f, 0.36f, 0.12f, 0.14f, 0.18f, wheelCylinder)
                }
            }
        }

        // Rider helmet & visor — v7: only for the motorbike. Closed cars (Vortex V10, GTs, trucks)
        // used to get a floating body-coloured sphere on the roof ("round button on top").
        val whiteTex = assetRepo.getWhiteTexture()
        fun drawKartAccessory(lx: Float, ly: Float, lz: Float, sx: Float, sy: Float, sz: Float, r: Float, g: Float, b: Float, mesh: GlMesh) {
            Matrix.setIdentityM(modelMatrix, 0)
            Matrix.translateM(modelMatrix, 0, kart.x, kart.y, kart.z)
            Matrix.rotateM(modelMatrix, 0, yawDeg, 0f, 1f, 0f)
            if (pitchDeg != 0f) Matrix.rotateM(modelMatrix, 0, pitchDeg, 1f, 0f, 0f)
            if (rollDeg != 0f) Matrix.rotateM(modelMatrix, 0, rollDeg, 0f, 0f, 1f)
            Matrix.translateM(modelMatrix, 0, lx, ly, lz)
            Matrix.scaleM(modelMatrix, 0, sx, sy, sz)
            renderLitMeshBuffer(mesh, whiteTex, r, g, b, forceAlpha, metallic = finishMetallic, roughness = finishRoughness)
        }

        if (kart.bodyType.hasRider) {
            drawKartAccessory(0f, 1.06f, -0.10f, 0.32f, 0.33f, 0.34f, bodyRgb[0], bodyRgb[1], bodyRgb[2], unitSphere)
            drawKartAccessory(0f, 1.08f, 0.04f, 0.26f, 0.10f, 0.10f, 0.15f, 0.75f, 0.98f, unitCube)
        }

        // Held 3D Items using Real DRM2 Item Models
        val fwdX = sin(totalYawRad)
        val fwdZ = cos(totalYawRad)

        if (kart.shieldEraserHeld || kart.heldItem == ItemType.ERASER) {
            val eraserModel = assetRepo.getDrm2Model("models/items/eraser.drm")
            // v7.4: trail it a little further back and smaller — it read as a block bolted to the car
            val ex = kart.x - fwdX * 2.25f
            val ez = kart.z - fwdZ * 2.25f
            if (eraserModel != null) {
                drawDrm2Model(eraserModel, ex, kart.y + 0.12f, ez, yawDeg, 0f, 0f, 68f, forceAlpha = forceAlpha)
            } else {
                drawKartAccessory(0f, 0.42f, -1.75f, 1.2f, 0.5f, 0.7f, 0.96f, 0.35f, 0.55f, unitCube)
            }
        }

        if (kart.orbitingTacksCount > 0) {
            val tackModel = assetRepo.getDrm2Model("models/items/thumbtack.drm")
            for (i in 0 until kart.orbitingTacksCount) {
                val ang = (System.currentTimeMillis() * 0.005 + i * 2.09).toFloat()
                val tx = kart.x + cos(ang) * 1.65f
                val tz = kart.z + sin(ang) * 1.65f
                if (tackModel != null) {
                    drawDrm2Model(tackModel, tx, kart.y + 0.15f, tz, ang * 57f, 0f, 0f, 95f, forceAlpha = forceAlpha)
                } else {
                    drawKartAccessory(cos(ang) * 1.65f, 0.45f, sin(ang) * 1.65f, 0.35f, 0.35f, 0.35f, 0.98f, 0.82f, 0.12f, unitSphere)
                }
            }
        }

        if (kart.heldItem == ItemType.BATTERY || kart.isBoosting) {
            val batteryModel = assetRepo.getDrm2Model("models/items/battery.drm")
            if (batteryModel != null) {
                val bx = kart.x - fwdX * 1.35f
                val bz = kart.z - fwdZ * 1.35f
                drawDrm2Model(batteryModel, bx, kart.y + 0.35f, bz, yawDeg, 0f, 0f, 85f, forceAlpha = forceAlpha)
            }
        }

        if (kart.heldItem == ItemType.MAGNET) {
            val magnetModel = assetRepo.getDrm2Model("models/items/magnet.drm")
            if (magnetModel != null) {
                val mx = kart.x + fwdX * 1.45f
                val mz = kart.z + fwdZ * 1.45f
                drawDrm2Model(magnetModel, mx, kart.y + 0.45f, mz, yawDeg, 0f, 0f, 85f, forceAlpha = forceAlpha)
            }
        }

        // Battle Mode Balloons floating above rear bumper
        if (isBattleMode && kart.balloonsRemaining > 0) {
            for (b in 0 until kart.balloonsRemaining) {
                val bx = (b - 1) * 0.55f
                drawKartAccessory(bx, 1.65f, -1.1f, 0.48f, 0.58f, 0.48f, bodyRgb[0], bodyRgb[1], bodyRgb[2], unitSphere)
            }
        }
    }

    private fun drawDrm2Model(
        model: Drm2Model,
        x: Float, y: Float, z: Float,
        yawDeg: Float, pitchDeg: Float, rollDeg: Float,
        scale: Float,
        useLod: Boolean = false,
        hueShiftRad: Float = 0f,
        forceAlpha: Float = 1f,
        overrideMetallic: Float = -1f,
        overrideRoughness: Float = -1f,
        spinAboutCenter: Boolean = false
    ) {
        // v7.5: rolling items rotate about their own centre. Models have their origin at the base, so
        // the marble used to orbit its contact point — swinging down through the road and back up
        // every revolution ("marbles keep going in and out").
        val cy = if (spinAboutCenter) (model.aabbMeters[1] + model.aabbMeters[4]) * 0.5f else 0f
        if (L.tangent >= 0) {
            GLES20.glDisableVertexAttribArray(L.tangent)
            GLES20.glVertexAttrib3f(L.tangent, 1f, 0f, 0f)
        }
        for (part in model.parts) {
            Matrix.setIdentityM(partMatrix, 0)
            Matrix.translateM(partMatrix, 0, x, y + cy * scale, z)
            if (yawDeg != 0f) Matrix.rotateM(partMatrix, 0, yawDeg, 0f, 1f, 0f)
            if (pitchDeg != 0f) Matrix.rotateM(partMatrix, 0, pitchDeg, 1f, 0f, 0f)
            if (rollDeg != 0f) Matrix.rotateM(partMatrix, 0, rollDeg, 0f, 0f, 1f)
            Matrix.scaleM(partMatrix, 0, scale, scale, scale)
            if (cy != 0f) Matrix.translateM(partMatrix, 0, 0f, -cy, 0f)
            Matrix.translateM(partMatrix, 0, part.pivotX, part.pivotY, part.pivotZ)

            Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, partMatrix, 0)
            GLES20.glUniformMatrix4fv(L.mvp, 1, false, mvpMatrix, 0)
            GLES20.glUniformMatrix4fv(L.model, 1, false, partMatrix, 0)

            val texId = if (part.texPath.isNotEmpty()) {
                assetRepo.getTextureId(part.texPath, repeatWrap = true)
            } else {
                assetRepo.getWhiteTexture()
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)

            val bcf = part.baseColorFactor
            GLES20.glUniform4f(L.baseColorFactor, bcf[0], bcf[1], bcf[2], bcf[3] * forceAlpha)
            GLES20.glUniform3f(L.paintColor, 1f, 1f, 1f)
            GLES20.glUniform4f(L.tint, 1f, 1f, 1f, 1f)

            val alphaCutoff = if (part.alphaMode == 1) 0.5f else 0.0f
            val pm = PropMaterial.of(model, part)
            val real = fx and Fx.ROUGH != 0
            val m = if (overrideMetallic >= 0f) overrideMetallic else if (real && pm.metallic >= 0f) pm.metallic else part.metallic
            val r = if (overrideRoughness >= 0f) overrideRoughness else if (real && pm.roughness >= 0f) pm.roughness else part.roughness
            GLES20.glUniform4f(L.materialParams, m, r, alphaCutoff, hueShiftRad)
            if (L.mat >= 0) GLES20.glUniform4f(L.mat, pm.sss, pm.emissive, if (part.texPath.isEmpty()) 0f else pm.bump, pm.coat)
            if (L.sss >= 0) GLES20.glUniform4f(L.sss, pm.sssR, pm.sssG, pm.sssB, if (part.texPath.isEmpty()) 0f else pm.roughVar)
            setEmissive(pm.emR, pm.emG, pm.emB, pm.emissive * glowScale)
            setBlend(if (part.alphaMode == 2) 0.5f else bcf[3] * forceAlpha)
            if (L.normalParams >= 0) {
                val texSrgb = if (assetRepo.isTextureHardwareSrgb(texId)) 1f else 0f
                GLES20.glUniform4f(L.normalParams, 0f, texSrgb, currentEnvIsSrgb, if (budget.liteShading) 1f else 0f)
            }

            part.vbo.bind()
            val stride = Drm2Loader.DRM2_STRIDE_BYTES
            attr(L.pos, 3, stride, 0)
            attr(L.norm, 3, stride, 3)
            attr(L.texCoord, 2, stride, 6)
            attr(L.vertColor, 3, stride, 8)
            attr(L.paintMask, 1, stride, 11)
            aoAttr(part.aoVbo)

            (if (useLod) part.lodIbo else part.ibo).bind()
            val iCount = if (useLod) part.lodIndexCount else part.indexCount
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, iCount, GLES20.GL_UNSIGNED_SHORT, 0)
        }
        GpuBuffer.unbind()
        if (L.mat >= 0) GLES20.glUniform4f(L.mat, 0f, 0f, 0f, 0f)
        if (L.sss >= 0) GLES20.glUniform4f(L.sss, 0f, 0f, 0f, 0f)
        setEmissive(0f, 0f, 0f, 0f)

        if (L.paintMask >= 0) {
            GLES20.glDisableVertexAttribArray(L.paintMask)
            GLES20.glVertexAttrib1f(L.paintMask, 0f)
        }
    }

    private fun drawDrm1ModelSimple(
        model: DrmModel,
        x: Float, y: Float, z: Float,
        yawDeg: Float,
        scale: Float,
        paintRgb: FloatArray,
        alpha: Float,
        metallic: Float = 0.25f,
        roughness: Float = 0.35f
    ) {
        for (part in model.parts) {
            Matrix.setIdentityM(partMatrix, 0)
            Matrix.translateM(partMatrix, 0, x, y, z)
            if (yawDeg != 0f) Matrix.rotateM(partMatrix, 0, yawDeg, 0f, 1f, 0f)
            Matrix.scaleM(partMatrix, 0, scale, scale, scale)
            Matrix.translateM(partMatrix, 0, part.pivotX, part.pivotY, part.pivotZ)
            renderDrm1PartBuffer(part, partMatrix, paintRgb[0], paintRgb[1], paintRgb[2], alpha, metallic, roughness)
        }
    }

    private fun renderDrm1PartBuffer(
        part: DrmPartMesh,
        matrix: FloatArray,
        paintR: Float,
        paintG: Float,
        paintB: Float,
        alpha: Float,
        metallic: Float = 0.25f,
        roughness: Float = 0.35f,
        paint: PaintSpec? = null
    ) {
        if (paint != null) {
            if (L.paintMat >= 0) GLES20.glUniform3f(L.paintMat, paint.metallic, paint.roughness, if (paint.pearl) 2f else 1f)
            if (L.livery >= 0) GLES20.glUniform4f(L.livery, paint.liveryMode.toFloat(), paint.splitY, paint.stripeHalfW, paint.fadeInv)
            if (L.liveryColor >= 0) GLES20.glUniform3f(L.liveryColor, paint.liveryRgb[0], paint.liveryRgb[1], paint.liveryRgb[2])
            if (L.partOffset >= 0) GLES20.glUniform3f(L.partOffset, part.pivotX, part.pivotY, part.pivotZ)
        }
        Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, matrix, 0)
        GLES20.glUniformMatrix4fv(L.mvp, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(L.model, 1, false, matrix, 0)

        val whiteTex = assetRepo.getWhiteTexture()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, whiteTex)

        GLES20.glUniform4f(L.baseColorFactor, 1f, 1f, 1f, 1f)
        GLES20.glUniform3f(L.paintColor, paintR, paintG, paintB)
        GLES20.glUniform4f(L.tint, 1f, 1f, 1f, alpha)
        GLES20.glUniform4f(L.materialParams, metallic, roughness, 0f, 0f)
        if (L.normalParams >= 0) {
            val texSrgb = if (assetRepo.isTextureHardwareSrgb(whiteTex)) 1f else 0f
            GLES20.glUniform4f(L.normalParams, 0f, texSrgb, currentEnvIsSrgb, if (budget.liteShading) 1f else 0f)
        }

        part.vbo.bind()
        val stride = DrmModelLoader.DRM_STRIDE_BYTES
        attr(L.pos, 3, stride, 0)
        attr(L.norm, 3, stride, 3)

        if (L.texCoord >= 0) {
            GLES20.glDisableVertexAttribArray(L.texCoord)
            GLES20.glVertexAttrib2f(L.texCoord, 0f, 0f)
        }
        if (L.tangent >= 0) {
            GLES20.glDisableVertexAttribArray(L.tangent)
            GLES20.glVertexAttrib3f(L.tangent, 1f, 0f, 0f)
        }

        attr(L.vertColor, 3, stride, 6)
        attr(L.paintMask, 1, stride, 9)
        // wheels spin, so their baked light would spin with them: use a flat value instead
        aoAttr(if (part.isWheel) null else part.aoVbo, if (part.isWheel) 0.62f else 1f)
        setBlend(alpha)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, part.vertexCount)
        GpuBuffer.unbind()

        if (L.paintMask >= 0) {
            GLES20.glDisableVertexAttribArray(L.paintMask)
            GLES20.glVertexAttrib1f(L.paintMask, 0f)
        }
        if (paint != null) {
            if (L.paintMat >= 0) GLES20.glUniform3f(L.paintMat, 0f, 0.5f, 0f)
            if (L.livery >= 0) GLES20.glUniform4f(L.livery, 0f, 0f, 0f, 0f)
            if (L.partOffset >= 0) GLES20.glUniform3f(L.partOffset, 0f, 0f, 0f)
        }
    }

    /** v7: per-kart paint job — finish applies to painted panels only; trim/glass/tyres keep their own. */
    class PaintSpec(
        val metallic: Float,
        val roughness: Float,
        val liveryMode: Int,
        val splitY: Float,
        val stripeHalfW: Float,
        val fadeInv: Float,
        val liveryRgb: FloatArray,
        val pearl: Boolean = false
    )

    private fun buildPaintSpec(model: DrmModel, paintRgb: FloatArray, liveryIndex: Int, finishIndex: Int): PaintSpec {
        val (m, r) = when (finishIndex % 4) {
            1 -> 0.02f to 0.82f   // Matte
            2 -> 0.85f to 0.24f   // Metallic
            3 -> 0.55f to 0.10f   // Pearl
            else -> 0.10f to 0.18f // Gloss (clear-coat look)
        }
        val b = model.paintBounds
        val lum = 0.299f * paintRgb[0] + 0.587f * paintRgb[1] + 0.114f * paintRgb[2]
        val mode = liveryIndex.coerceIn(0, 3)
        val accent = when (mode) {
            1 -> floatArrayOf(0.11f, 0.12f, 0.15f)                                         // graphite lower body
            2 -> if (lum < 0.62f) floatArrayOf(0.96f, 0.96f, 0.97f) else floatArrayOf(0.07f, 0.07f, 0.09f) // stripes
            3 -> floatArrayOf(                                                              // fade to a deep shade
                (paintRgb[2] * 0.55f + 0.05f).coerceIn(0f, 1f),
                (paintRgb[0] * 0.25f + 0.04f).coerceIn(0f, 1f),
                (paintRgb[1] * 0.55f + 0.10f).coerceIn(0f, 1f)
            )
            else -> paintRgb
        }
        val height = (b[1] - b[0]).coerceAtLeast(0.05f)
        val len = (b[4] - b[3]).coerceAtLeast(0.2f)
        return PaintSpec(
            metallic = m, roughness = r, liveryMode = mode,
            splitY = b[0] + height * 0.40f,
            stripeHalfW = (b[2] * 0.20f).coerceAtLeast(0.06f),
            fadeInv = 1f / len,
            liveryRgb = accent,
            pearl = finishIndex % 4 == 3
        )
    }

    private fun bindUnit(unit: Int, tex: Int, loc: Int) {
        if (loc < 0) return
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glUniform1i(loc, unit)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    /** Kerbs are painted plastic: a flat mid roughness is right. */
    private fun kerbRoughTex(): Int = assetRepo.getGreyTexture()

    /** Marks the following lit draws as ground of [kind] (1 desk, 2 road, 3 kerb); 0 ends it. */
    private fun setGround(kind: Int, texturePath: String = "", wet: Boolean = true) {
        if (L.ground < 0) return
        val s = SurfaceFx.of(texturePath)
        if (kind == 0) GLES20.glUniform4f(L.ground, 0f, 0f, 0f, 0f)
        else GLES20.glUniform4f(L.ground, kind.toFloat(), s.noise, s.tileBreak, if (!wet || kind == 3) 0f else if (kind == 2) s.wetRoad else s.wetDesk)
        if (kind != 0 && L.roughTex >= 0) bindUnit(4, if (kind == 3) kerbRoughTex() else assetRepo.getDataTexture(texturePath.substringBeforeLast('.') + "_r.jpg", repeatWrap = true), L.roughTex)
    }

    /** Baked per-vertex AO (one byte), or a constant when the mesh has none. */
    private fun aoAttr(vbo: GpuBuffer?, constant: Float = 1f) {
        if (L.ao < 0) return
        if (vbo != null) {
            vbo.bind()
            GLES20.glEnableVertexAttribArray(L.ao)
            GLES20.glVertexAttribPointer(L.ao, 1, GLES20.GL_UNSIGNED_BYTE, true, 1, 0)
        } else {
            GLES20.glDisableVertexAttribArray(L.ao)
            GLES20.glVertexAttrib1f(L.ao, constant)
        }
    }
    private var glowScale = 1f

    /** Attribute from the bound VBO, [floatOffset] floats into the vertex. */
    private fun attr(loc: Int, size: Int, strideBytes: Int, floatOffset: Int) {
        if (loc < 0) return
        GLES20.glEnableVertexAttribArray(loc)
        GLES20.glVertexAttribPointer(loc, size, GLES20.GL_FLOAT, false, strideBytes, floatOffset * 4)
    }

    private fun drawLitMesh(
        mesh: GlMesh,
        texId: Int,
        x: Float, y: Float, z: Float,
        sx: Float, sy: Float, sz: Float,
        r: Float, g: Float, b: Float, a: Float,
        metallic: Float = 0.05f,
        roughness: Float = 0.55f
    ) {
        Matrix.setIdentityM(modelMatrix, 0)
        Matrix.translateM(modelMatrix, 0, x, y, z)
        Matrix.scaleM(modelMatrix, 0, sx, sy, sz)
        renderLitMeshBuffer(mesh, texId, r, g, b, a, metallic, roughness)
    }

    private fun drawLitMeshRotated(
        mesh: GlMesh,
        texId: Int,
        x: Float, y: Float, z: Float,
        rxDeg: Float, ryDeg: Float, rzDeg: Float,
        sx: Float, sy: Float, sz: Float,
        r: Float, g: Float, b: Float, a: Float,
        metallic: Float = 0.05f,
        roughness: Float = 0.55f
    ) {
        Matrix.setIdentityM(modelMatrix, 0)
        Matrix.translateM(modelMatrix, 0, x, y, z)
        if (ryDeg != 0f) Matrix.rotateM(modelMatrix, 0, ryDeg, 0f, 1f, 0f)
        if (rxDeg != 0f) Matrix.rotateM(modelMatrix, 0, rxDeg, 1f, 0f, 0f)
        if (rzDeg != 0f) Matrix.rotateM(modelMatrix, 0, rzDeg, 0f, 0f, 1f)
        Matrix.scaleM(modelMatrix, 0, sx, sy, sz)
        renderLitMeshBuffer(mesh, texId, r, g, b, a, metallic, roughness)
    }

    private fun renderLitMeshBuffer(
        mesh: GlMesh,
        texId: Int,
        r: Float, g: Float, b: Float, a: Float,
        metallic: Float = 0.05f,
        roughness: Float = 0.55f,
        normalTexId: Int = 0,
        normalMapStrength: Float = 0f
    ) {
        Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, modelMatrix, 0)
        GLES20.glUniformMatrix4fv(L.mvp, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(L.model, 1, false, modelMatrix, 0)

        if (normalMapStrength > 0.01f && normalTexId != 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, normalTexId)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)

        GLES20.glUniform4f(L.baseColorFactor, 1f, 1f, 1f, 1f)
        GLES20.glUniform3f(L.paintColor, 1f, 1f, 1f)
        GLES20.glUniform4f(L.tint, r, g, b, a)
        GLES20.glUniform4f(L.materialParams, metallic, roughness, 0f, 0f)
        if (L.normalParams >= 0) {
            val texSrgb = if (assetRepo.isTextureHardwareSrgb(texId)) 1f else 0f
            val effNormStr = if (normalTexId != 0) normalMapStrength else 0f
            GLES20.glUniform4f(L.normalParams, effNormStr, texSrgb, currentEnvIsSrgb, if (budget.liteShading) 1f else 0f)
        }

        aoAttr(null)
        setBlend(a, decalMode)
        mesh.vbo.bind()
        val stride = Meshes.LIT_STRIDE_BYTES
        attr(L.pos, 3, stride, 0)
        attr(L.norm, 3, stride, 3)
        attr(L.texCoord, 2, stride, 6)
        attr(L.vertColor, 3, stride, 8)

        if (L.paintMask >= 0) {
            GLES20.glDisableVertexAttribArray(L.paintMask)
            GLES20.glVertexAttrib1f(L.paintMask, 0f)
        }

        if (L.tangent >= 0) {
            val tanBuf = mesh.tangentVbo
            if (tanBuf != null) {
                tanBuf.bind()
                attr(L.tangent, 3, 3 * 4, 0)
            } else {
                GLES20.glDisableVertexAttribArray(L.tangent)
                GLES20.glVertexAttrib3f(L.tangent, 1f, 0f, 0f)
            }
        }

        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, mesh.vertexCount)
        GpuBuffer.unbind()

        if (L.tangent >= 0 && mesh.tangentBuffer != null) {
            GLES20.glDisableVertexAttribArray(L.tangent)
            GLES20.glVertexAttrib3f(L.tangent, 1f, 0f, 0f)
        }
    }
}
