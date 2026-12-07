package com.obakepet.companion

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : AppCompatActivity() {

    private lateinit var btnToggle: Button
    private lateinit var statusDot: View
    private lateinit var statusLabel: TextView
    private lateinit var statusBadge: LinearLayout
    private lateinit var previewObake: Obake3DView
    private lateinit var currentExprText: TextView
    private lateinit var gestureBadge: TextView
    private lateinit var passThroughBanner: TextView
    private lateinit var btnResetSprite: Button
    private lateinit var segFly: TextView
    private lateinit var segBottom: TextView
    private lateinit var exprScroll: HorizontalScrollView
    private lateinit var autoMoodSwitch: SwitchCompat
    private lateinit var floatingToast: FloatingToastController
    private val exprChips = mutableListOf<TextView>()

    private var userOrbitYaw = -17f
    private var userOrbitPitch = 9f
    private var previewSpinRemaining = 0f
    private var previewTargetScale = 1f
    private var isOrbitDragging = false
    private var pendingAutoLaunchAfterPermission = false
    private var lastPreviewTapMs = 0L
    private var pendingPreviewTapJob: Job? = null
    private var gestureBadgeJob: Job? = null

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            saveCustomSpriteAsync(uri)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        if (savedInstanceState != null) {
            userOrbitYaw = savedInstanceState.getFloat("orbit_yaw", -17f)
            userOrbitPitch = savedInstanceState.getFloat("orbit_pitch", 9f)
            pendingAutoLaunchAfterPermission = savedInstanceState.getBoolean("pending_auto_launch", false)
        }

        val prefs = getSharedPreferences("obake_prefs", MODE_PRIVATE)
        val dp = { v: Int -> UiKit.dp(this, v) }
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat().coerceAtLeast(14f)

        val rootFrame = FrameLayout(this).apply {
            setBackgroundColor(ObakeColors.canvasIndigoObsidian)
            addView(
                AmbientBackdropView(this@MainActivity),
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(36))
        }

        ViewCompat.setOnApplyWindowInsetsListener(rootFrame) { _, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            root.setPadding(
                dp(20) + sysBars.left,
                dp(16) + sysBars.top,
                dp(20) + sysBars.right,
                dp(40) + sysBars.bottom
            )
            insets
        }

        // 1. Editorial Spatial Header
        root.addView(buildHeader(dp))

        // 2. Hero Liquid Glass Orb Stage
        val expressions = Obake3DView.Expression.values()
        val initialExprIdx = prefs.getInt("selected_expr", 0).coerceIn(0, expressions.lastIndex)
        root.addView(buildHeroStage(dp, touchSlop, prefs, expressions, initialExprIdx))

        // 3. Interactive Tricks (2x2 grid)
        root.addView(UiKit.createSectionLabel(this, R.string.section_interaction))
        root.addView(buildInteractionCard(dp, prefs))

        // 4. Movement Area Segmented Control
        root.addView(UiKit.createSectionLabel(this, R.string.section_movement))
        root.addView(buildMovementCard(dp, prefs))
        val savedMode = prefs.getString("movement_mode", ObakeOverlayService.MODE_FLY_ANYWHERE)
            ?: ObakeOverlayService.MODE_FLY_ANYWHERE
        refreshSegments(savedMode)

        // 5. Subtle Expressions
        root.addView(UiKit.createSectionLabel(this, R.string.section_personality))
        root.addView(buildMoodCard(dp, prefs, expressions, initialExprIdx))

        // 6. Motion & Behavior Tuning
        root.addView(UiKit.createSectionLabel(this, R.string.section_tuning))
        root.addView(buildTuningCard(dp, prefs))

        // 7. Appearance & System
        root.addView(UiKit.createSectionLabel(this, R.string.section_customization))
        root.addView(buildCustomizationCard(dp))

        scroll.addView(root)
        rootFrame.addView(scroll)
        floatingToast = FloatingToastController(this, lifecycleScope, rootFrame)
        setContentView(rootFrame)

        updateResetVisibility()
        observeServiceState()
        startLifecycleAwarePreviewLoop()
        requestNotifPermissionIfNeeded()
    }

    private fun buildHeader(dp: (Int) -> Int): LinearLayout {
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(14))
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val appTitle = TextView(this).apply {
            setText(R.string.app_name)
            textSize = 30f
            letterSpacing = -0.025f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(ObakeColors.textPrimary)
        }

        val appSub = TextView(this).apply {
            setText(R.string.app_subtitle)
            textSize = 14f
            setTextColor(ObakeColors.textSecondary)
        }

        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                marginEnd = dp(7)
            }
        }

        statusLabel = TextView(this).apply {
            textSize = 12f
            letterSpacing = 0.04f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }

        statusBadge = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            contentDescription = getString(R.string.status_desc)
            setPadding(dp(12), dp(6), dp(13), dp(6))
            addView(statusDot)
            addView(statusLabel)
        }

        titleCol.addView(appTitle)
        titleCol.addView(appSub)
        headerRow.addView(titleCol)
        headerRow.addView(statusBadge)
        return headerRow
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildHeroStage(
        dp: (Int) -> Int,
        touchSlop: Float,
        prefs: SharedPreferences,
        expressions: Array<Obake3DView.Expression>,
        initialExprIdx: Int
    ): LinearLayout {
        val orbContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(4), 0, dp(6))
        }

        val orbStage = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(250), dp(242))
        }

        // Soft radial glow behind the 3D orb
        val orbGlow = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                gradientType = GradientDrawable.RADIAL_GRADIENT
                gradientRadius = dp(122).toFloat()
                colors = intArrayOf(
                    Color.argb(64, 124, 114, 240),
                    Color.argb(26, 167, 196, 181),
                    Color.TRANSPARENT
                )
            }
            layoutParams = FrameLayout.LayoutParams(dp(244), dp(244), Gravity.CENTER)
        }

        val orbFrame = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(218), dp(218), Gravity.CENTER)
            contentDescription = getString(R.string.orb_desc)
        }

        previewObake = Obake3DView(this, isPreviewStage = true).apply {
            expression = expressions[initialExprIdx]
            yawDegrees = userOrbitYaw
            pitchDegrees = userOrbitPitch
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        var lastTouchX = 0f
        var lastTouchY = 0f
        var dragDist = 0f
        var downTimeMs = 0L
        var isHeadRub = false

        orbFrame.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    isOrbitDragging = true
                    lastTouchX = event.x
                    lastTouchY = event.y
                    dragDist = 0f
                    downTimeMs = SystemClock.elapsedRealtime()
                    isHeadRub = event.y < v.height * 0.44f

                    val relX = ((event.x / v.width) - 0.5f) * 2f
                    val relY = ((event.y / v.height) - 0.5f) * 2f
                    previewObake.lookOffsetX = relX.coerceIn(-1f, 1f)
                    previewObake.lookOffsetY = (-relY).coerceIn(-1f, 1f)

                    if (isHeadRub) {
                        previewObake.expression = Obake3DView.Expression.COZY_SQUINT
                        previewObake.petHeartAlpha = 1.0f
                        previewObake.blushBoost = 1.0f
                        previewObake.stretchX = 1.10f
                        previewObake.stretchY = 0.90f
                        orbFrame.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        showGestureIndicator(R.string.gesture_head_rubbed)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - lastTouchX
                    val dy = event.y - lastTouchY
                    dragDist += abs(dx) + abs(dy)
                    lastTouchX = event.x
                    lastTouchY = event.y

                    if (isHeadRub && dragDist < v.width * 0.30f) {
                        previewObake.petHeartAlpha = 1.0f
                        previewObake.blushBoost = 1.0f
                        previewObake.rollDegrees = (dx * 0.9f).coerceIn(-14f, 14f)
                    } else {
                        isHeadRub = false
                        userOrbitYaw = (userOrbitYaw + dx * 0.75f).coerceIn(-78f, 78f)
                        userOrbitPitch = (userOrbitPitch + dy * 0.48f).coerceIn(-32f, 32f)
                        previewObake.yawDegrees = userOrbitYaw
                        previewObake.pitchDegrees = userOrbitPitch
                        previewObake.tailLagX = (-dx / 32f).coerceIn(-0.9f, 0.9f)
                    }
                    previewObake.requestFrame()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    isOrbitDragging = false
                    previewObake.lookOffsetX = 0f
                    previewObake.lookOffsetY = 0f
                    val heldMs = SystemClock.elapsedRealtime() - downTimeMs

                    if (dragDist < touchSlop) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastPreviewTapMs < 260L) {
                            pendingPreviewTapJob?.cancel()
                            lastPreviewTapMs = 0L
                            triggerPreviewAction(ObakeOverlayService.INTERACT_SPIN, prefs)
                        } else if (heldMs > 400L) {
                            pendingPreviewTapJob?.cancel()
                            lastPreviewTapMs = 0L
                            triggerPreviewAction(ObakeOverlayService.INTERACT_PEEKABOO, prefs)
                        } else {
                            lastPreviewTapMs = now
                            pendingPreviewTapJob?.cancel()
                            pendingPreviewTapJob = lifecycleScope.launch {
                                delay(240L)
                                orbFrame.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                previewObake.petHeartAlpha = 1.0f
                                previewObake.blushBoost = 0.8f
                                showGestureIndicator(R.string.gesture_pet)
                                val next = (expressions.indexOf(previewObake.expression) + 1) % expressions.size
                                selectExpression(next, prefs, userInitiated = false)
                            }
                        }
                    }
                    true
                }
                else -> false
            }
        }

        orbFrame.addView(previewObake)

        gestureBadge = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(ObakeColors.textPrimary)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = UiKit.createGlassPill(this@MainActivity, dp(99), fillAlpha = 52, borderAlpha = 96, withRipple = false)
            visibility = View.GONE
            alpha = 0f
        }

        orbStage.addView(orbGlow)
        orbStage.addView(orbFrame)
        orbStage.addView(
            gestureBadge,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(4) }
        )

        currentExprText = TextView(this).apply {
            text = getString(R.string.orb_hint_format, expressions[initialExprIdx].getLabel(this@MainActivity))
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(ObakeColors.textSecondary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnResetView = TextView(this).apply {
            setText(R.string.btn_reset_view)
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(ObakeColors.textPrimary)
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = UiKit.createGlassPill(this@MainActivity, dp(99), fillAlpha = 24, borderAlpha = 54)
            contentDescription = getString(R.string.btn_reset_view_desc)
            UiKit.attachPressScale(this)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                userOrbitYaw = -17f
                userOrbitPitch = 9f
                previewObake.yawDegrees = userOrbitYaw
                previewObake.pitchDegrees = userOrbitPitch
                previewObake.requestFrame()
            }
        }

        val stageMetaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(10))
            addView(currentExprText)
            addView(btnResetView)
        }

        btnToggle = Button(this).apply {
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(52)
            )
            UiKit.attachPressScale(this)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    showOverlayPermissionDialog()
                    return@setOnClickListener
                }
                if (ObakeOverlayService.isRunning) {
                    stopService(Intent(this@MainActivity, ObakeOverlayService::class.java))
                } else {
                    startObakeService()
                }
            }
        }

        orbContainer.addView(orbStage)
        orbContainer.addView(stageMetaRow)
        orbContainer.addView(btnToggle)
        return orbContainer
    }

    private fun buildInteractionCard(dp: (Int) -> Int, prefs: SharedPreferences): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.createAppleGlassCard(this@MainActivity, dp(22))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val btnCenterObake = TextView(this).apply {
            setText(R.string.btn_summon_center)
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(ObakeColors.textPrimary)
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            background = UiKit.createGlassPill(this@MainActivity, dp(99), fillAlpha = 28, borderAlpha = 60)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            contentDescription = getString(R.string.btn_summon_center_desc)
            UiKit.attachPressScale(this)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                userOrbitYaw = -17f
                userOrbitPitch = 9f
                if (ObakeOverlayService.isRunning) {
                    val intent = Intent(this@MainActivity, ObakeOverlayService::class.java).apply {
                        action = ObakeOverlayService.ACTION_CENTER_OBAKE
                    }
                    startService(intent)
                    floatingToast.show(R.string.msg_obake_centered)
                } else {
                    triggerPreviewAction(ObakeOverlayService.INTERACT_BOUNCE, prefs)
                }
            }
        }

        val header = UiKit.createCardHeader(this, R.string.card_tricks_title, R.drawable.ic_sparkles, btnCenterObake)

        val sub = TextView(this).apply {
            setText(R.string.card_tricks_sub)
            textSize = 12f
            setTextColor(ObakeColors.textSecondary)
            setPadding(0, dp(4), 0, dp(10))
        }

        passThroughBanner = TextView(this).apply {
            setText(R.string.banner_passthrough)
            textSize = 12f
            setTextColor(ObakeColors.warmAmber)
            background = UiKit.createGlassPill(this@MainActivity, dp(10), fillAlpha = 22, borderAlpha = 50, withRipple = false)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            visibility = if (prefs.getBoolean("ghost_mode", false)) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        // 2x2 grid for trick pills so labels never clip at 360dp or large font scales
        val tricks = listOf(
            R.string.trick_pet to ObakeOverlayService.INTERACT_PET,
            R.string.trick_spin to ObakeOverlayService.INTERACT_SPIN,
            R.string.trick_bounce to ObakeOverlayService.INTERACT_BOUNCE,
            R.string.trick_peekaboo to ObakeOverlayService.INTERACT_PEEKABOO
        )

        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        for (rowIdx in 0 until 2) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                if (rowIdx == 0) {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }
            }
            for (colIdx in 0 until 2) {
                val (labelRes, actionType) = tricks[rowIdx * 2 + colIdx]
                val pill = TextView(this).apply {
                    setText(labelRes)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    textSize = 14f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(ObakeColors.textPrimary)
                    minimumHeight = dp(48)
                    background = UiKit.createGlassPill(this@MainActivity, dp(14), fillAlpha = 26, borderAlpha = 52)
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (colIdx == 0) marginEnd = dp(8)
                    }
                    UiKit.attachPressScale(this)
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        triggerPreviewAction(actionType, prefs)
                    }
                }
                row.addView(pill)
            }
            grid.addView(row)
        }

        card.addView(header)
        card.addView(sub)
        card.addView(passThroughBanner)
        card.addView(grid)
        return card
    }

    private fun buildMovementCard(dp: (Int) -> Int, prefs: SharedPreferences): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.createAppleGlassCard(this@MainActivity, dp(22))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val header = UiKit.createCardHeader(this, R.string.card_movement_title, R.drawable.ic_compass)
        header.setPadding(0, 0, 0, dp(12))

        val segmentTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.argb(65, 10, 9, 20))
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1).coerceAtLeast(1), Color.argb(36, 255, 255, 255))
            }
        }

        segFly = TextView(this).apply {
            setText(R.string.mode_fly_anywhere)
            gravity = Gravity.CENTER
            textSize = 14f
            minimumHeight = dp(48)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            UiKit.attachPressScale(this)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                prefs.edit().putString("movement_mode", ObakeOverlayService.MODE_FLY_ANYWHERE).apply()
                refreshSegments(ObakeOverlayService.MODE_FLY_ANYWHERE)
                notifyServiceUpdate()
            }
        }

        segBottom = TextView(this).apply {
            setText(R.string.mode_bottom_area)
            gravity = Gravity.CENTER
            textSize = 14f
            minimumHeight = dp(48)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            UiKit.attachPressScale(this)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                prefs.edit().putString("movement_mode", ObakeOverlayService.MODE_BOTTOM_ONLY).apply()
                refreshSegments(ObakeOverlayService.MODE_BOTTOM_ONLY)
                notifyServiceUpdate()
            }
        }

        segmentTrack.addView(segFly)
        segmentTrack.addView(segBottom)
        card.addView(header)
        card.addView(segmentTrack)
        return card
    }

    private fun buildMoodCard(
        dp: (Int) -> Int,
        prefs: SharedPreferences,
        expressions: Array<Obake3DView.Expression>,
        initialExprIdx: Int
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.createAppleGlassCard(this@MainActivity, dp(22))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val moodHint = TextView(this).apply {
            setText(R.string.card_mood_hint)
            textSize = 12f
            setTextColor(ObakeColors.textMuted)
        }
        val header = UiKit.createCardHeader(this, R.string.card_mood_title, R.drawable.ic_mood, moodHint)
        header.setPadding(0, 0, 0, dp(10))

        exprScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(28))
        }
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        exprChips.clear()
        expressions.forEachIndexed { index, expr ->
            val chip = TextView(this).apply {
                text = expr.getLabel(this@MainActivity)
                textSize = 12f
                gravity = Gravity.CENTER
                minimumHeight = dp(48)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                UiKit.attachPressScale(this)
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    selectExpression(index, prefs, userInitiated = true)
                }
            }
            exprChips.add(chip)
            chipRow.addView(chip)
        }
        exprScroll.addView(chipRow)
        updateChipHighlights(initialExprIdx, scrollToChip = true)

        autoMoodSwitch = UiKit.createGlassSwitch(this, prefs.getBoolean("auto_expressions", true)) { checked ->
            prefs.edit().putBoolean("auto_expressions", checked).apply()
            notifyServiceUpdate()
        }

        val autoMoodRow = UiKit.createToggleRow(
            context = this,
            titleRes = R.string.toggle_auto_mood_title,
            subtitleRes = R.string.toggle_auto_mood_sub,
            toggle = autoMoodSwitch,
            topPadDp = 14,
            bottomPadDp = 2
        )

        card.addView(header)
        card.addView(exprScroll)
        card.addView(autoMoodRow)
        return card
    }

    private fun buildTuningCard(dp: (Int) -> Int, prefs: SharedPreferences): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.createAppleGlassCard(this@MainActivity, dp(22))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val header = UiKit.createCardHeader(this, R.string.card_tuning_title, R.drawable.ic_tune)
        header.setPadding(0, 0, 0, dp(10))

        val speedInitial = prefs.getInt("speed", 33)
        val speedValue = UiKit.createTabularValueText(
            this,
            String.format(Locale.US, getString(R.string.format_speed), 0.34f + (speedInitial / 100f) * 2.0f)
        )
        lateinit var speedBar: SeekBar
        val speedHeader = UiKit.createSliderHeader(this, R.string.slider_speed, speedValue) {
            speedBar.progress = 33
            prefs.edit().putInt("speed", 33).apply()
            notifyServiceUpdate()
            floatingToast.show(R.string.msg_speed_reset)
        }
        speedBar = UiKit.createCustomGlassSeekBar(
            context = this,
            scope = lifecycleScope,
            maxVal = 100,
            initialVal = speedInitial,
            defaultVal = 33,
            onLiveText = { p ->
                val mult = 0.34f + (p / 100f) * 2.0f
                speedValue.text = String.format(Locale.US, getString(R.string.format_speed), mult)
            },
            onCommit = { p ->
                prefs.edit().putInt("speed", p).apply()
                notifyServiceUpdate()
            }
        )

        val sizeInitial = prefs.getInt("size_dp", 76)
        val sizeValue = UiKit.createTabularValueText(this, getString(R.string.format_dp, sizeInitial))
        lateinit var sizeBar: SeekBar
        val sizeHeader = UiKit.createSliderHeader(this, R.string.slider_size, sizeValue) {
            sizeBar.progress = 30
            prefs.edit().putInt("size_dp", 76).apply()
            notifyServiceUpdate()
            floatingToast.show(R.string.msg_size_reset)
        }
        sizeBar = UiKit.createCustomGlassSeekBar(
            context = this,
            scope = lifecycleScope,
            maxVal = 88,
            initialVal = (sizeInitial - 46).coerceIn(0, 88),
            defaultVal = 30,
            onLiveText = { p ->
                sizeValue.text = getString(R.string.format_dp, p + 46)
            },
            onCommit = { p ->
                prefs.edit().putInt("size_dp", p + 46).apply()
                notifyServiceUpdate()
            }
        )

        val opacityInitial = prefs.getInt("opacity_pct", 96)
        val opacityValue = UiKit.createTabularValueText(this, getString(R.string.format_pct, opacityInitial))
        lateinit var opacityBar: SeekBar
        val opacityHeader = UiKit.createSliderHeader(this, R.string.slider_opacity, opacityValue) {
            opacityBar.progress = 56
            prefs.edit().putInt("opacity_pct", 96).apply()
            notifyServiceUpdate()
            floatingToast.show(R.string.msg_opacity_reset)
        }
        opacityBar = UiKit.createCustomGlassSeekBar(
            context = this,
            scope = lifecycleScope,
            maxVal = 60,
            initialVal = (opacityInitial - 40).coerceIn(0, 60),
            defaultVal = 56,
            onLiveText = { p ->
                opacityValue.text = getString(R.string.format_pct, p + 40)
            },
            onCommit = { p ->
                prefs.edit().putInt("opacity_pct", p + 40).apply()
                notifyServiceUpdate()
            }
        )

        val keyboardGuardSwitch = UiKit.createGlassSwitch(this, prefs.getBoolean("keyboard_safe_guard", true)) { checked ->
            prefs.edit().putBoolean("keyboard_safe_guard", checked).apply()
            notifyServiceUpdate()
        }
        val keyboardGuardRow = UiKit.createToggleRow(
            this, R.string.toggle_kbd_title, R.string.toggle_kbd_sub, keyboardGuardSwitch, 8, 12
        )

        val ghostSwitch = UiKit.createGlassSwitch(this, prefs.getBoolean("ghost_mode", false)) { checked ->
            prefs.edit().putBoolean("ghost_mode", checked).apply()
            passThroughBanner.visibility = if (checked) View.VISIBLE else View.GONE
            notifyServiceUpdate()
        }
        val ghostRow = UiKit.createToggleRow(
            this, R.string.toggle_ghost_title, R.string.toggle_ghost_sub, ghostSwitch, 12, 12, withTopDivider = true
        )

        val soundSwitch = UiKit.createGlassSwitch(this, prefs.getBoolean("sound_fx", false)) { checked ->
            prefs.edit().putBoolean("sound_fx", checked).apply()
            if (checked) {
                ObakeSoundEngine.play(this, lifecycleScope, ObakeSoundEngine.Cue.PET)
            }
        }
        val soundRow = UiKit.createToggleRow(
            this, R.string.toggle_sound_title, R.string.toggle_sound_sub, soundSwitch, 12, 12, withTopDivider = true
        )

        val bootSwitch = UiKit.createGlassSwitch(this, prefs.getBoolean("auto_boot", false)) { checked ->
            prefs.edit().putBoolean("auto_boot", checked).apply()
        }
        val bootRow = UiKit.createToggleRow(
            this, R.string.toggle_boot_title, R.string.toggle_boot_sub, bootSwitch, 12, 2, withTopDivider = true
        )

        card.addView(header)
        card.addView(speedHeader)
        card.addView(speedBar)
        card.addView(sizeHeader)
        card.addView(sizeBar)
        card.addView(opacityHeader)
        card.addView(opacityBar)
        card.addView(keyboardGuardRow)
        card.addView(ghostRow)
        card.addView(soundRow)
        card.addView(bootRow)
        return card
    }

    private fun buildCustomizationCard(dp: (Int) -> Int): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.createAppleGlassCard(this@MainActivity, dp(22))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val header = UiKit.createCardHeader(this, R.string.card_custom_title, R.drawable.ic_image)
        header.setPadding(0, 0, 0, dp(12))

        val btnPickImage = Button(this).apply {
            setText(R.string.btn_pick_image)
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(ObakeColors.textPrimary)
            background = UiKit.createGlassPill(this@MainActivity, dp(13), fillAlpha = 28, borderAlpha = 56)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            )
            UiKit.attachPressScale(this)
            setOnClickListener { pickImageLauncher.launch("image/*") }
        }

        btnResetSprite = Button(this).apply {
            setText(R.string.btn_reset_sprite)
            isAllCaps = false
            textSize = 14f
            setTextColor(ObakeColors.textSecondary)
            background = UiKit.createGlassPill(this@MainActivity, dp(13), fillAlpha = 18, borderAlpha = 36)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { topMargin = dp(8) }
            UiKit.attachPressScale(this)
            setOnClickListener {
                File(filesDir, "custom_obake.png").delete()
                previewObake.reloadCustomSprite()
                notifyServiceUpdate()
                updateResetVisibility()
                floatingToast.show(R.string.msg_restored_face)
            }
        }

        val btnBattery = Button(this).apply {
            setText(R.string.btn_battery)
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(ObakeColors.textSecondary)
            background = UiKit.createGlassPill(this@MainActivity, dp(13), fillAlpha = 20, borderAlpha = 42)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { topMargin = dp(8) }
            UiKit.attachPressScale(this)
            setOnClickListener { requestIgnoreBattery() }
        }

        card.addView(header)
        card.addView(btnPickImage)
        card.addView(btnResetSprite)
        card.addView(btnBattery)
        return card
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putFloat("orbit_yaw", userOrbitYaw)
        outState.putFloat("orbit_pitch", userOrbitPitch)
        outState.putBoolean("pending_auto_launch", pendingAutoLaunchAfterPermission)
    }

    override fun onResume() {
        super.onResume()
        previewObake.onHostResume()
        if (pendingAutoLaunchAfterPermission && Settings.canDrawOverlays(this)) {
            pendingAutoLaunchAfterPermission = false
            if (!ObakeOverlayService.isRunning) {
                startObakeService()
            }
        }
    }

    override fun onPause() {
        previewObake.onHostPause()
        super.onPause()
    }

    override fun onDestroy() {
        pendingPreviewTapJob?.cancel()
        gestureBadgeJob?.cancel()
        previewObake.releaseResources()
        super.onDestroy()
    }

    private fun showGestureIndicator(@StringRes labelRes: Int) {
        gestureBadgeJob?.cancel()
        gestureBadge.setText(labelRes)
        gestureBadge.visibility = View.VISIBLE
        gestureBadge.animate().cancel()
        gestureBadge.animate().alpha(1f).setDuration(140L).start()
        gestureBadgeJob = lifecycleScope.launch {
            delay(1300L)
            gestureBadge.animate().alpha(0f).setDuration(180L).withEndAction {
                gestureBadge.visibility = View.GONE
            }.start()
        }
    }

    private fun showOverlayPermissionDialog() {
        UiKit.showGlassBottomSheet(
            context = this,
            titleRes = R.string.dialog_overlay_title,
            messageRes = R.string.dialog_overlay_msg,
            primaryRes = R.string.dialog_open_settings,
            cancelRes = R.string.dialog_cancel,
            onPrimary = { requestOverlayPermission() }
        )
    }

    private fun triggerPreviewAction(actionType: String, prefs: SharedPreferences) {
        when (actionType) {
            ObakeOverlayService.INTERACT_PET -> {
                val idx = Obake3DView.Expression.COZY_SQUINT.ordinal
                selectExpression(idx, prefs, userInitiated = false)
                previewObake.petHeartAlpha = 1.0f
                previewObake.blushBoost = 1.0f
                previewObake.stretchX = 1.13f
                previewObake.stretchY = 0.88f
                showGestureIndicator(R.string.gesture_pet)
                ObakeSoundEngine.play(this, lifecycleScope, ObakeSoundEngine.Cue.PET)
            }
            ObakeOverlayService.INTERACT_SPIN -> {
                val idx = Obake3DView.Expression.COZY_SQUINT.ordinal
                selectExpression(idx, prefs, userInitiated = false)
                previewObake.petHeartAlpha = 1.0f
                previewObake.blushBoost = 0.85f
                previewSpinRemaining = 360f
                previewObake.stretchX = 0.90f
                previewObake.stretchY = 1.12f
                showGestureIndicator(R.string.gesture_spin)
                ObakeSoundEngine.play(this, lifecycleScope, ObakeSoundEngine.Cue.SPIN)
            }
            ObakeOverlayService.INTERACT_BOUNCE -> {
                val idx = Obake3DView.Expression.CURIOUS_GAZE.ordinal
                selectExpression(idx, prefs, userInitiated = false)
                previewObake.stretchX = 0.86f
                previewObake.stretchY = 1.16f
                showGestureIndicator(R.string.gesture_bounce)
                ObakeSoundEngine.play(this, lifecycleScope, ObakeSoundEngine.Cue.BOUNCE)
            }
            ObakeOverlayService.INTERACT_PEEKABOO -> {
                val idx = Obake3DView.Expression.SHY_BLUSH.ordinal
                selectExpression(idx, prefs, userInitiated = false)
                previewObake.blushBoost = 1.0f
                previewTargetScale = 0.84f
                userOrbitPitch = -16f
                showGestureIndicator(R.string.gesture_peekaboo)
                ObakeSoundEngine.play(this, lifecycleScope, ObakeSoundEngine.Cue.PEEKABOO)
            }
        }
        previewObake.requestFrame()

        if (ObakeOverlayService.isRunning) {
            val intent = Intent(this, ObakeOverlayService::class.java).apply {
                action = ObakeOverlayService.ACTION_TRIGGER_INTERACTION
                putExtra(ObakeOverlayService.EXTRA_INTERACTION_TYPE, actionType)
            }
            startService(intent)
        }
    }

    private fun observeServiceState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ObakeOverlayService.stateFlow.collect { state ->
                    refreshStatusUI(state)
                    refreshSegments(state.movementMode)
                    if (state.isRunning) {
                        val expressions = Obake3DView.Expression.values()
                        val idx = state.expressionOrdinal.coerceIn(0, expressions.lastIndex)
                        if (previewObake.expression != expressions[idx]) {
                            previewObake.expression = expressions[idx]
                            previewObake.requestFrame()
                            currentExprText.text = getString(
                                R.string.orb_hint_format,
                                expressions[idx].getLabel(this@MainActivity)
                            )
                            updateChipHighlights(idx, scrollToChip = true)
                        }
                    }
                }
            }
        }
    }

    private fun startLifecycleAwarePreviewLoop() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var t = 0f
                var lastNs = SystemClock.elapsedRealtimeNanos()
                while (isActive) {
                    val nowNs = SystemClock.elapsedRealtimeNanos()
                    val dt = ((nowNs - lastNs) / 1_000_000_000f).coerceIn(0.004f, 0.08f)
                    lastNs = nowNs

                    t += dt * 2.75f
                    previewObake.wavePhase = t * 2.1f
                    previewObake.rollDegrees = sin(t * 0.65f) * 4.5f

                    if (previewSpinRemaining > 1f) {
                        val nextRemaining = ObakePhysics.decay(previewSpinRemaining, 9.5f, dt)
                        val delta = minOf(previewSpinRemaining, (previewSpinRemaining - nextRemaining) + 360f * dt)
                        userOrbitYaw += delta
                        previewSpinRemaining = (previewSpinRemaining - delta).coerceAtLeast(0f)
                        previewObake.yawDegrees = userOrbitYaw
                    } else if (!isOrbitDragging) {
                        val targetY = -17f + sin(t * 0.65f) * 9f
                        val targetP = 9f + cos(t) * 2.5f
                        userOrbitYaw = ObakePhysics.damp(userOrbitYaw, targetY, 4.2f, dt)
                        userOrbitPitch = ObakePhysics.damp(userOrbitPitch, targetP, 4.2f, dt)
                        previewObake.yawDegrees = userOrbitYaw
                        previewObake.pitchDegrees = userOrbitPitch
                        previewObake.tailLagX = -sin(t * 0.65f) * 0.25f
                    }

                    previewObake.modelScale = ObakePhysics.damp(previewObake.modelScale, previewTargetScale, 7.5f, dt)
                    if (abs(previewObake.modelScale - previewTargetScale) < 0.02f && previewTargetScale < 1f) {
                        previewTargetScale = 1f
                    }

                    if (previewObake.petHeartAlpha > 0f) {
                        previewObake.petHeartAlpha = (previewObake.petHeartAlpha - dt * 0.90f).coerceAtLeast(0f)
                    }
                    if (previewObake.blushBoost > 0f) {
                        previewObake.blushBoost = (previewObake.blushBoost - dt * 0.75f).coerceAtLeast(0f)
                    }
                    previewObake.stretchX = ObakePhysics.damp(previewObake.stretchX, 1f, 7.5f, dt)
                    previewObake.stretchY = ObakePhysics.damp(previewObake.stretchY, 1f, 7.5f, dt)
                    previewObake.requestFrame()
                    delay(16L)
                }
            }
        }
    }

    private fun selectExpression(index: Int, prefs: SharedPreferences, userInitiated: Boolean) {
        val expressions = Obake3DView.Expression.values()
        if (index !in expressions.indices) return
        val expr = expressions[index]
        prefs.edit().putInt("selected_expr", index).apply()

        if (userInitiated && autoMoodSwitch.isChecked) {
            autoMoodSwitch.isChecked = false
            prefs.edit().putBoolean("auto_expressions", false).apply()
            notifyServiceUpdate()
            floatingToast.show(getString(R.string.msg_mood_locked, expr.getLabel(this)))
        }

        previewObake.expression = expr
        previewObake.stretchX = 1.09f
        previewObake.stretchY = 0.91f
        previewObake.requestFrame()
        currentExprText.text = getString(R.string.orb_hint_format, expr.getLabel(this))
        updateChipHighlights(index, scrollToChip = true)

        if (ObakeOverlayService.isRunning) {
            val intent = Intent(this, ObakeOverlayService::class.java).apply {
                action = ObakeOverlayService.ACTION_SET_EXPRESSION
                putExtra(ObakeOverlayService.EXTRA_EXPRESSION_ORDINAL, index)
            }
            startService(intent)
        }
    }

    private fun updateChipHighlights(selectedIdx: Int, scrollToChip: Boolean) {
        val radius = UiKit.dp(this, 99)
        exprChips.forEachIndexed { i, chip ->
            val selected = i == selectedIdx
            chip.setTextColor(if (selected) ObakeColors.textPrimary else ObakeColors.textSecondary)
            chip.background = if (selected) {
                UiKit.createGlassPill(this, radius, fillAlpha = 48, borderAlpha = 115)
            } else {
                UiKit.createGlassPill(this, radius, fillAlpha = 16, borderAlpha = 36)
            }
        }
        if (scrollToChip && selectedIdx in exprChips.indices) {
            val targetChip = exprChips[selectedIdx]
            exprScroll.post {
                val targetX = (targetChip.left - (exprScroll.width - targetChip.width) / 2).coerceAtLeast(0)
                exprScroll.smoothScrollTo(targetX, 0)
            }
        }
    }

    private fun saveCustomSpriteAsync(uri: Uri) {
        lifecycleScope.launch {
            val success = withContext(Dispatchers.IO) {
                runCatching {
                    val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    contentResolver.openInputStream(uri)?.use { input ->
                        BitmapFactory.decodeStream(input, null, boundsOpts)
                    }
                    if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return@runCatching false

                    var sampleSize = 1
                    val targetMax = 512
                    while ((boundsOpts.outWidth / sampleSize) > targetMax * 2 ||
                        (boundsOpts.outHeight / sampleSize) > targetMax * 2
                    ) {
                        sampleSize *= 2
                    }

                    val decodeOpts = BitmapFactory.Options().apply {
                        inSampleSize = sampleSize
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }

                    val sampled = contentResolver.openInputStream(uri)?.use { input ->
                        BitmapFactory.decodeStream(input, null, decodeOpts)
                    } ?: return@runCatching false

                    val trimmed = trimTransparentBorders(sampled)
                    val maxDim = 256
                    val scale = minOf(maxDim.toFloat() / trimmed.width, maxDim.toFloat() / trimmed.height, 1f)
                    val finalBmp = if (scale < 1f) {
                        Bitmap.createScaledBitmap(
                            trimmed,
                            (trimmed.width * scale).toInt().coerceAtLeast(1),
                            (trimmed.height * scale).toInt().coerceAtLeast(1),
                            true
                        )
                    } else {
                        trimmed
                    }

                    val tmpFile = File(filesDir, "custom_obake.tmp.png")
                    val outFile = File(filesDir, "custom_obake.png")
                    FileOutputStream(tmpFile).use { fos ->
                        finalBmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                    }
                    if (!tmpFile.renameTo(outFile)) {
                        tmpFile.copyTo(outFile, overwrite = true)
                        tmpFile.delete()
                    }

                    if (finalBmp !== trimmed) finalBmp.recycle()
                    if (trimmed !== sampled) trimmed.recycle()
                    sampled.recycle()
                    true
                }.getOrDefault(false)
            }

            if (success) {
                previewObake.reloadCustomSprite()
                notifyServiceUpdate()
                updateResetVisibility()
                floatingToast.show(R.string.msg_custom_projected)
            } else {
                floatingToast.show(R.string.msg_image_failed)
            }
        }
    }

    private fun trimTransparentBorders(src: Bitmap): Bitmap {
        var minX = src.width
        var minY = src.height
        var maxX = -1
        var maxY = -1
        val pixels = IntArray(src.width * src.height)
        src.getPixels(pixels, 0, src.width, 0, 0, src.width, src.height)
        for (y in 0 until src.height) {
            val rowOffset = y * src.width
            for (x in 0 until src.width) {
                val alpha = (pixels[rowOffset + x] ushr 24) and 0xFF
                if (alpha > 16) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        return if (maxX >= minX && maxY >= minY) {
            Bitmap.createBitmap(src, minX, minY, maxX - minX + 1, maxY - minY + 1)
        } else {
            src
        }
    }

    private fun updateResetVisibility() {
        val hasCustom = File(filesDir, "custom_obake.png").exists()
        btnResetSprite.visibility = if (hasCustom) View.VISIBLE else View.GONE
    }

    private fun refreshSegments(mode: String) {
        val radius = UiKit.dp(this, 12)
        val isFly = mode == ObakeOverlayService.MODE_FLY_ANYWHERE

        segFly.setTextColor(if (isFly) ObakeColors.textPrimary else ObakeColors.textSecondary)
        segFly.background = if (isFly) {
            UiKit.createGlassPill(this, radius, fillAlpha = 48, borderAlpha = 95)
        } else {
            null
        }

        segBottom.setTextColor(if (!isFly) ObakeColors.textPrimary else ObakeColors.textSecondary)
        segBottom.background = if (!isFly) {
            UiKit.createGlassPill(this, radius, fillAlpha = 48, borderAlpha = 95)
        } else {
            null
        }
    }

    private fun refreshStatusUI(state: ObakeOverlayService.OverlayState) {
        val active = state.isRunning
        val paused = state.isPaused
        val radius = UiKit.dp(this, 16)

        if (active) {
            btnToggle.setText(R.string.btn_stop_obake)
            btnToggle.setTextColor(ObakeColors.textPrimary)
            btnToggle.background = UiKit.createGlassPill(this, radius, fillAlpha = 28, borderAlpha = 68)
        } else {
            btnToggle.setText(R.string.btn_launch_obake)
            btnToggle.setTextColor(ObakeColors.glassInk)
            btnToggle.background = UiKit.createSolidSilverPill(this, radius)
        }

        statusLabel.setText(
            when {
                active && paused -> R.string.status_hidden
                active && state.isDocked -> R.string.status_docked
                active -> R.string.status_live
                else -> R.string.status_idle
            }
        )
        statusLabel.setTextColor(if (active) ObakeColors.textPrimary else ObakeColors.textMuted)

        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(
                when {
                    active && paused -> ObakeColors.warmAmber
                    active -> ObakeColors.sageLive
                    else -> ObakeColors.textMuted
                }
            )
        }

        statusBadge.background = UiKit.createGlassPill(this, UiKit.dp(this, 99), fillAlpha = 24, borderAlpha = 56, withRipple = false)
    }

    private fun startObakeService() {
        startForegroundService(Intent(this, ObakeOverlayService::class.java))
    }

    private fun notifyServiceUpdate() {
        if (ObakeOverlayService.isRunning) {
            val intent = Intent(this, ObakeOverlayService::class.java).apply {
                action = ObakeOverlayService.ACTION_UPDATE_PREFS
            }
            startService(intent)
        }
    }

    private fun requestOverlayPermission() {
        pendingAutoLaunchAfterPermission = true
        val directIntent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(directIntent) }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            }.onFailure {
                floatingToast.show(R.string.msg_enable_overlay_settings)
            }
        }
    }

    private fun requestIgnoreBattery() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }.onFailure {
                floatingToast.show(R.string.msg_battery_open_settings)
            }
        } else {
            floatingToast.show(R.string.msg_battery_already_exempt)
        }
    }

    private fun requestNotifPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }
}
