package com.obakepet.companion

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class ObakeOverlayService : Service(), SensorEventListener {

    data class OverlayState(
        val isRunning: Boolean = false,
        val isPaused: Boolean = false,
        val movementMode: String = MODE_FLY_ANYWHERE,
        val expressionOrdinal: Int = 0,
        val isDocked: Boolean = false
    )

    companion object {
        const val ACTION_UPDATE_PREFS = "UPDATE_OBAKE_PREFS"
        const val ACTION_SET_EXPRESSION = "SET_OBAKE_EXPRESSION"
        const val ACTION_TRIGGER_INTERACTION = "TRIGGER_OBAKE_INTERACTION"
        const val ACTION_TOGGLE_PAUSE = "TOGGLE_OBAKE_PAUSE"
        const val ACTION_TOGGLE_ZONE = "TOGGLE_OBAKE_ZONE"
        const val ACTION_CENTER_OBAKE = "CENTER_OBAKE"
        const val ACTION_STOP_SERVICE = "STOP_OBAKE_SERVICE"
        const val EXTRA_EXPRESSION_ORDINAL = "expr_ordinal"
        const val EXTRA_INTERACTION_TYPE = "interaction_type"

        const val INTERACT_PET = "PET"
        const val INTERACT_SPIN = "SPIN"
        const val INTERACT_BOUNCE = "BOUNCE"
        const val INTERACT_PEEKABOO = "PEEKABOO"

        const val MODE_FLY_ANYWHERE = "FLY_ANYWHERE"
        const val MODE_BOTTOM_ONLY = "BOTTOM_ONLY"

        private const val CHANNEL_ID = "obake_overlay_channel_v2"
        private const val NOTIF_ID = 101

        private val _stateFlow = MutableStateFlow(OverlayState())
        val stateFlow: StateFlow<OverlayState> = _stateFlow.asStateFlow()

        val isRunning: Boolean get() = _stateFlow.value.isRunning
    }

    private lateinit var windowManager: WindowManager
    private lateinit var params: WindowManager.LayoutParams
    private lateinit var obakeView: Obake3DView

    private var sensorManager: SensorManager? = null
    private var accelSensor: Sensor? = null

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var animJob: Job? = null
    private var pendingSingleTapJob: Job? = null

    private var isScreenOn = true
    private var isPaused = false
    private var isDragging = false
    private var isBatteryLow = false

    private var speedMultiplier = 1.0f
    private var sizePx = 200
    private var opacityAlpha = 0.96f
    private var ghostMode = false
    private var keyboardSafeGuard = true
    private var autoExpressions = true
    private var movementMode = MODE_FLY_ANYWHERE

    private var posX = 40f
    private var posY = 600f
    private var velX = 110f
    private var velY = 0f
    private var targetVelX = 110f
    private var targetVelY = 0f
    private var baseHoverY = 600f

    private var currentYaw = 14f
    private var targetYaw = 14f
    private var currentPitch = 4f
    private var spinRemainingDeg = 0f
    private var targetScale = 1f
    private var shyHideTimer = 0f
    private var lastTapElapsedMs = 0L
    private var lastShakeElapsedMs = 0L
    private var lastPetHapticMs = 0L
    private var lastGyroTimeNs = 0L
    private var dockSide = 0
    private var lastNotifState: Pair<Boolean, String>? = null

    private var insetImeBottomPx = 0
    private var cachedImeHeightPx = 0
    private var imeCheckCounter = 0

    // Dirty-check cache to eliminate redundant WindowManager IPC calls
    private var lastWindowX = Int.MIN_VALUE
    private var lastWindowY = Int.MIN_VALUE
    private var lastAppliedFlags = 0
    private var lastAppliedAlpha = -1f

    private enum class Behavior {
        SOAR_FREE, SWOOP_ARC, BOTTOM_PATROL, PLAYFUL_HOP, EDGE_PEEK,
        GENTLE_SWAY, COZY_NAP, FLUNG, SPIN_TRICK, SHY_HIDE, EDGE_DOCKED
    }

    private var behavior = Behavior.SOAR_FREE
    private var behaviorTimer = 0f
    private var totalTime = 0f
    private var blinkTimer = 2.8f

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenOn = false
                    animJob?.cancel()
                    unregisterSensors()
                    if (::obakeView.isInitialized) obakeView.onHostPause()
                }
                Intent.ACTION_SCREEN_ON -> {
                    isScreenOn = true
                    if (!isPaused) {
                        if (::obakeView.isInitialized) obakeView.onHostResume()
                        registerSensors()
                        startPhysicsLoop()
                    }
                }
                Intent.ACTION_BATTERY_CHANGED -> {
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                    val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL
                    val pct = (level * 100) / scale
                    val wasLow = isBatteryLow
                    isBatteryLow = !isCharging && pct in 1..15
                    if (isBatteryLow && !wasLow && ::obakeView.isInitialized) {
                        behavior = Behavior.COZY_NAP
                        behaviorTimer = 10f
                        obakeView.expression = Obake3DView.Expression.PEACEFUL_NAP
                        emitState()
                    }
                }
            }
        }
    }

    private val configCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            val (w, h) = getScreenBounds()
            val maxX = (w - sizePx).coerceAtLeast(0).toFloat()
            val floorY = computeEffectiveFloorY(h)
            posX = posX.coerceIn(0f, maxX)
            posY = posY.coerceIn(getTopSafeMargin(), floorY)
            baseHoverY = baseHoverY.coerceIn(getTopSafeMargin(), floorY)
            if (::obakeView.isInitialized) {
                syncWindowPosition(force = true)
                obakeView.requestFrame()
            }
        }

        override fun onLowMemory() {}
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        // Always promote to foreground immediately so startForegroundService() never throws
        // ForegroundServiceDidNotStartInTimeException on Android 12-16 if permission was revoked.
        loadPrefs()
        ensureNotificationChannel()
        updateNotification(force = true)

        // Safety Guard: Prevent BadTokenException crash loop if overlay permission was revoked
        if (!Settings.canDrawOverlays(this)) {
            getSharedPreferences("obake_prefs", MODE_PRIVATE)
                .edit().putBoolean("service_active", false).apply()
            stopSelf()
            return
        }

        sensorManager = getSystemService(SENSOR_SERVICE) as? SensorManager
        accelSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        getSharedPreferences("obake_prefs", MODE_PRIVATE)
            .edit().putBoolean("service_active", true).apply()
        setupOverlayView()
        registerSensors()

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(systemReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(systemReceiver, filter)
        }
        registerComponentCallbacks(configCallbacks)

        pickNextBehavior(initial = true)
        emitState()
        ObakeTileService.requestSync(this)
        startPhysicsLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!::obakeView.isInitialized) return START_NOT_STICKY

        when (intent?.action) {
            ACTION_UPDATE_PREFS -> {
                val oldMode = movementMode
                loadPrefs()
                obakeView.reloadCustomSprite()
                if (oldMode != movementMode) {
                    dockSide = 0
                    obakeView.isDockedEdge = false
                    pickNextBehavior(initial = true)
                } else if (dockSide != 0 || behavior == Behavior.EDGE_DOCKED) {
                    val (screenW, screenH) = getScreenBounds()
                    posX = if (dockSide < 0) -sizePx * 0.34f else (screenW - sizePx * 0.66f)
                    posY = posY.coerceIn(getTopSafeMargin(), computeEffectiveFloorY(screenH))
                }
                applyWindowLayout()
                obakeView.requestFrame()
                updateNotification()
                emitState()
            }
            ACTION_SET_EXPRESSION -> {
                val idx = intent.getIntExtra(EXTRA_EXPRESSION_ORDINAL, 0)
                val list = Obake3DView.Expression.values()
                if (idx in list.indices) {
                    obakeView.expression = list[idx]
                    obakeView.stretchX = 1.11f
                    obakeView.stretchY = 0.89f
                    obakeView.requestFrame()
                    emitState()
                }
            }
            ACTION_TRIGGER_INTERACTION -> {
                val type = intent.getStringExtra(EXTRA_INTERACTION_TYPE) ?: INTERACT_PET
                undockIfNeeded()
                performInteractiveAction(type)
            }
            ACTION_CENTER_OBAKE -> {
                val (w, h) = getScreenBounds()
                undockIfNeeded()
                posX = ((w - sizePx) * 0.5f).coerceAtLeast(0f)
                posY = (h * 0.36f).coerceIn(getTopSafeMargin(), computeEffectiveFloorY(h))
                velX = 0f
                velY = -180f
                behavior = Behavior.GENTLE_SWAY
                behaviorTimer = 2.2f
                obakeView.expression = Obake3DView.Expression.GENTLE_SMILE
                obakeView.stretchX = 1.12f
                obakeView.stretchY = 0.89f
                syncWindowPosition(force = true)
                obakeView.requestFrame()
                emitState()
            }
            ACTION_TOGGLE_PAUSE -> {
                isPaused = !isPaused
                obakeView.visibility = if (isPaused) View.GONE else View.VISIBLE
                if (isPaused) {
                    animJob?.cancel()
                    unregisterSensors()
                    obakeView.onHostPause()
                } else {
                    obakeView.onHostResume()
                    registerSensors()
                    startPhysicsLoop()
                }
                updateNotification()
                emitState()
            }
            ACTION_TOGGLE_ZONE -> {
                val nextMode = if (movementMode == MODE_FLY_ANYWHERE) MODE_BOTTOM_ONLY else MODE_FLY_ANYWHERE
                getSharedPreferences("obake_prefs", MODE_PRIVATE)
                    .edit()
                    .putString("movement_mode", nextMode)
                    .apply()
                movementMode = nextMode
                undockIfNeeded()
                pickNextBehavior(initial = true)
                updateNotification()
                emitState()
            }
            ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    private fun undockIfNeeded() {
        if (dockSide != 0 || behavior == Behavior.EDGE_DOCKED) {
            dockSide = 0
            obakeView.isDockedEdge = false
            val (w, _) = getScreenBounds()
            posX = posX.coerceIn(12f, (w - sizePx - 12f).coerceAtLeast(12f))
        }
    }

    private fun performInteractiveAction(type: String) {
        when (type) {
            INTERACT_PET -> {
                obakeView.expression = Obake3DView.Expression.COZY_SQUINT
                obakeView.petHeartAlpha = 1.0f
                obakeView.blushBoost = 1.0f
                obakeView.stretchX = 1.13f
                obakeView.stretchY = 0.88f
                behavior = Behavior.GENTLE_SWAY
                behaviorTimer = 2.4f
                triggerSoftHaptic(22L, 75)
                ObakeSoundEngine.play(this, serviceScope, ObakeSoundEngine.Cue.PET)
            }
            INTERACT_SPIN -> {
                obakeView.expression = Obake3DView.Expression.COZY_SQUINT
                obakeView.petHeartAlpha = 1.0f
                obakeView.blushBoost = 0.85f
                obakeView.stretchX = 0.90f
                obakeView.stretchY = 1.12f
                spinRemainingDeg = 360f
                velY = -260f
                behavior = Behavior.SPIN_TRICK
                behaviorTimer = 1.5f
                triggerSoftHaptic(28L, 95)
                ObakeSoundEngine.play(this, serviceScope, ObakeSoundEngine.Cue.SPIN)
            }
            INTERACT_BOUNCE -> {
                obakeView.expression = Obake3DView.Expression.CURIOUS_GAZE
                obakeView.stretchX = 0.88f
                obakeView.stretchY = 1.15f
                velY = -380f * speedMultiplier
                behavior = Behavior.PLAYFUL_HOP
                behaviorTimer = 2.4f
                triggerSoftHaptic(18L, 70)
                ObakeSoundEngine.play(this, serviceScope, ObakeSoundEngine.Cue.BOUNCE)
            }
            INTERACT_PEEKABOO -> {
                obakeView.expression = Obake3DView.Expression.SHY_BLUSH
                obakeView.blushBoost = 1.0f
                targetScale = 0.84f
                shyHideTimer = 1.8f
                behavior = Behavior.SHY_HIDE
                behaviorTimer = 1.9f
                triggerSoftHaptic(16L, 60)
                ObakeSoundEngine.play(this, serviceScope, ObakeSoundEngine.Cue.PEEKABOO)
            }
        }
        obakeView.requestFrame()
        emitState()
    }

    private fun emitState() {
        val exprIdx = if (::obakeView.isInitialized) obakeView.expression.ordinal else 0
        _stateFlow.value = OverlayState(
            isRunning = true,
            isPaused = isPaused,
            movementMode = movementMode,
            expressionOrdinal = exprIdx,
            isDocked = dockSide != 0
        )
    }

    private fun registerSensors() {
        val sm = sensorManager ?: return
        val sensor = accelSensor ?: return
        sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
    }

    private fun unregisterSensors() {
        sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || !::obakeView.isInitialized) return
        val ax = event.values[0]
        val ay = event.values[1]
        val az = event.values[2]

        val gx = (-ax / 9.81f).coerceIn(-1f, 1f)
        val gy = ((ay - 4.5f) / 9.81f).coerceIn(-1f, 1f)
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val gyroDt = if (lastGyroTimeNs == 0L) 0.016f else ((nowNs - lastGyroTimeNs) / 1_000_000_000f).coerceIn(0.004f, 0.1f)
        lastGyroTimeNs = nowNs
        obakeView.gyroLightX = ObakePhysics.damp(obakeView.gyroLightX, gx, 10f, gyroDt)
        obakeView.gyroLightY = ObakePhysics.damp(obakeView.gyroLightY, gy, 10f, gyroDt)

        val mag = sqrt(ax * ax + ay * ay + az * az)
        if (mag > 21.0f && !isDragging) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastShakeElapsedMs > 1800L) {
                lastShakeElapsedMs = now
                undockIfNeeded()
                obakeView.expression = Obake3DView.Expression.SIGNATURE_O
                obakeView.stretchX = 1.16f
                obakeView.stretchY = 0.85f
                spinRemainingDeg = 360f
                behavior = Behavior.SPIN_TRICK
                behaviorTimer = 1.4f
                triggerSoftHaptic(32L, 100)
                ObakeSoundEngine.play(this, serviceScope, ObakeSoundEngine.Cue.SPIN)
                emitState()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun getScreenBounds(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun getTopSafeMargin(): Float {
        return (28f * resources.displayMetrics.density).coerceAtLeast(56f)
    }

    private fun loadPrefs() {
        val p = getSharedPreferences("obake_prefs", MODE_PRIVATE)
        val speedProgress = p.getInt("speed", 33)
        speedMultiplier = 0.34f + (speedProgress / 100f) * 2.0f
        val sizeDp = p.getInt("size_dp", 76).coerceIn(46, 134)
        sizePx = (sizeDp * resources.displayMetrics.density).toInt()
        val opacityPct = p.getInt("opacity_pct", 96).coerceIn(40, 100)
        opacityAlpha = opacityPct / 100f
        ghostMode = p.getBoolean("ghost_mode", false)
        keyboardSafeGuard = p.getBoolean("keyboard_safe_guard", true)
        autoExpressions = p.getBoolean("auto_expressions", true)
        movementMode = p.getString("movement_mode", MODE_FLY_ANYWHERE) ?: MODE_FLY_ANYWHERE

        if (::obakeView.isInitialized) {
            val savedExpr = p.getInt("selected_expr", 0)
            val values = Obake3DView.Expression.values()
            if (savedExpr in values.indices) {
                obakeView.expression = values[savedExpr]
            }
        }
    }

    /**
     * Pure public-API IME height detection (zero non-SDK reflection).
     */
    private fun detectKeyboardHeightPx(): Int {
        var maxIme = insetImeBottomPx
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val imeBottom = windowManager.currentWindowMetrics.windowInsets
                    .getInsets(WindowInsets.Type.ime()).bottom
                if (imeBottom > maxIme) maxIme = imeBottom
            }
        }
        return maxIme.coerceAtLeast(0)
    }

    private fun computeEffectiveFloorY(screenHeight: Int): Float {
        return ObakePhysics.computeEffectiveFloorY(
            screenHeight = screenHeight,
            sizePx = sizePx,
            density = resources.displayMetrics.density,
            keyboardSafeGuard = keyboardSafeGuard,
            imeHeightPx = cachedImeHeightPx
        )
    }

    private fun isOverlappingOpenKeyboard(screenHeight: Int): Boolean {
        if (cachedImeHeightPx <= 0) return false
        val keyboardTopY = screenHeight - cachedImeHeightPx
        return (posY + sizePx) > keyboardTopY
    }

    private fun setupOverlayView() {
        obakeView = Obake3DView(this, isPreviewStage = false)
        val p = getSharedPreferences("obake_prefs", MODE_PRIVATE)
        val savedExpr = p.getInt("selected_expr", 0)
        val values = Obake3DView.Expression.values()
        if (savedExpr in values.indices) {
            obakeView.expression = values[savedExpr]
        }

        ViewCompat.setOnApplyWindowInsetsListener(obakeView) { _, insets ->
            insetImeBottomPx = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            insets
        }

        val (screenW, screenH) = getScreenBounds()
        val marginPx = (18 * resources.displayMetrics.density)
        // Spawn in clean top-right area so it never blocks MainActivity's primary CTA button
        posX = (screenW - sizePx - marginPx).coerceAtLeast(16f)
        posY = if (movementMode == MODE_BOTTOM_ONLY) {
            computeEffectiveFloorY(screenH)
        } else {
            (getTopSafeMargin() + 48 * resources.displayMetrics.density)
        }
        baseHoverY = posY

        lastAppliedFlags = buildFlags(screenH)
        lastAppliedAlpha = opacityAlpha
        lastWindowX = posX.toInt()
        lastWindowY = posY.toInt()

        params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            lastAppliedFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = lastWindowX
            y = lastWindowY
            alpha = opacityAlpha
        }

        setupTouchPhysics()
        windowManager.addView(obakeView, params)
    }

    private fun buildFlags(screenHeight: Int): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        // Only disable touches when Full Pass-Through is ON or an OPEN keyboard actually overlaps Obake
        val overlappingActiveKeyboard = keyboardSafeGuard && !isDragging && isOverlappingOpenKeyboard(screenHeight)
        if (ghostMode || overlappingActiveKeyboard) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return flags
    }

    private fun applyWindowLayout() {
        val (_, screenH) = getScreenBounds()
        val newFlags = buildFlags(screenH)
        lastAppliedFlags = newFlags
        lastAppliedAlpha = opacityAlpha
        lastWindowX = posX.toInt()
        lastWindowY = posY.toInt()
        params.width = sizePx
        params.height = sizePx
        params.flags = newFlags
        params.alpha = opacityAlpha
        params.x = lastWindowX
        params.y = lastWindowY
        if (obakeView.isAttachedToWindow) {
            windowManager.updateViewLayout(obakeView, params)
        }
    }

    private fun triggerSoftHaptic(durationMs: Long = 18L, amplitude: Int = 65) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (vibrator.hasVibrator()) {
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs, amplitude))
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchPhysics() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat().coerceAtLeast(16f)
        var activePointerId = MotionEvent.INVALID_POINTER_ID
        var startX = 0f
        var startY = 0f
        var touchStartX = 0f
        var touchStartY = 0f
        var lastMoveX = 0f
        var lastMoveY = 0f
        var lastMoveTimeMs = 0L
        var totalDragDist = 0f
        var downTimeMs = 0L
        var beganOnHead = false
        var modeLocked = 0

        fun getPointerRawX(ev: MotionEvent, pointerIndex: Int): Float =
            ev.rawX + (ev.getX(pointerIndex) - ev.getX(0))

        fun getPointerRawY(ev: MotionEvent, pointerIndex: Int): Float =
            ev.rawY + (ev.getY(pointerIndex) - ev.getY(0))

        obakeView.setOnTouchListener { _, event ->
            if (ghostMode) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!ObakePhysics.isRadialHit(event.x, event.y, sizePx)) {
                        return@setOnTouchListener false
                    }
                    activePointerId = event.getPointerId(0)
                    isDragging = true
                    totalDragDist = 0f
                    modeLocked = 0
                    downTimeMs = SystemClock.elapsedRealtime()
                    lastMoveTimeMs = downTimeMs
                    startX = posX
                    startY = posY
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    lastMoveX = event.rawX
                    lastMoveY = event.rawY
                    velX = 0f
                    velY = 0f
                    beganOnHead = event.y < sizePx * 0.42f

                    val relX = ((event.x / sizePx) - 0.5f) * 2f
                    val relY = ((event.y / sizePx) - 0.5f) * 2f
                    obakeView.lookOffsetX = relX.coerceIn(-1f, 1f)
                    obakeView.lookOffsetY = (-relY).coerceIn(-1f, 1f)
                    currentYaw = (relX * 24f).coerceIn(-28f, 28f)
                    currentPitch = (-relY * 16f).coerceIn(-18f, 18f)
                    obakeView.yawDegrees = currentYaw
                    obakeView.pitchDegrees = currentPitch

                    if (beganOnHead) {
                        obakeView.expression = Obake3DView.Expression.COZY_SQUINT
                        obakeView.petHeartAlpha = 1.0f
                        obakeView.blushBoost = 0.9f
                        obakeView.stretchX = 1.08f
                        obakeView.stretchY = 0.92f
                        triggerSoftHaptic(16L, 60)
                    } else {
                        obakeView.expression = Obake3DView.Expression.CURIOUS_GAZE
                        obakeView.stretchX = 0.91f
                        obakeView.stretchY = 1.10f
                        triggerSoftHaptic(12L, 45)
                    }
                    obakeView.requestFrame()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val ptrIndex = event.findPointerIndex(activePointerId)
                    if (ptrIndex < 0) return@setOnTouchListener true

                    val ptrRawX = getPointerRawX(event, ptrIndex)
                    val ptrRawY = getPointerRawY(event, ptrIndex)
                    val now = SystemClock.elapsedRealtime()
                    val dtSec = ((now - lastMoveTimeMs).coerceAtLeast(4L)) / 1000f
                    val dx = ptrRawX - lastMoveX
                    val dy = ptrRawY - lastMoveY
                    totalDragDist += abs(dx) + abs(dy)
                    lastMoveX = ptrRawX
                    lastMoveY = ptrRawY
                    lastMoveTimeMs = now

                    val instVx = (dx / dtSec).coerceIn(-2600f, 2600f)
                    val instVy = (dy / dtSec).coerceIn(-2600f, 2600f)
                    velX = velX * 0.45f + instVx * 0.55f
                    velY = velY * 0.45f + instVy * 0.55f

                    if (modeLocked == 0 && totalDragDist >= touchSlop) {
                        val totalDx = abs(ptrRawX - touchStartX)
                        val totalDy = abs(ptrRawY - touchStartY)
                        modeLocked = if (beganOnHead && totalDy < touchSlop * 1.15f && totalDx < sizePx * 0.55f) {
                            1
                        } else {
                            2
                        }
                    }

                    if (modeLocked == 1) {
                        obakeView.expression = Obake3DView.Expression.COZY_SQUINT
                        obakeView.petHeartAlpha = 1.0f
                        obakeView.blushBoost = 1.0f
                        obakeView.rollDegrees = (dx * 1.1f).coerceIn(-14f, 14f)
                        obakeView.stretchX = 1.08f + abs(dx) * 0.002f
                        obakeView.stretchY = 0.92f - abs(dx) * 0.002f
                        if (now - lastPetHapticMs > 180L && abs(dx) + abs(dy) > 2f) {
                            lastPetHapticMs = now
                            triggerSoftHaptic(10L, 40)
                        }
                        obakeView.requestFrame()
                    } else if (modeLocked == 2) {
                        undockIfNeeded()
                        posX = startX + (ptrRawX - touchStartX)
                        posY = startY + (ptrRawY - touchStartY)
                        obakeView.rollDegrees = (-velX * 0.014f).coerceIn(-22f, 22f)
                        obakeView.tailLagX = (-velX / 900f).coerceIn(-1f, 1f)
                        obakeView.lookOffsetX = (velX / 900f).coerceIn(-1f, 1f)
                        if (abs(velX) > 40f) {
                            targetYaw = if (velX > 0f) 24f else -24f
                            currentYaw += (targetYaw - currentYaw) * 0.22f
                            obakeView.yawDegrees = currentYaw
                        }
                        syncWindowPosition(force = false)
                        obakeView.requestFrame()
                    }
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val liftedIdx = event.actionIndex
                    val liftedId = event.getPointerId(liftedIdx)
                    if (liftedId == activePointerId && event.pointerCount > 1) {
                        val newIdx = if (liftedIdx == 0) 1 else 0
                        activePointerId = event.getPointerId(newIdx)
                        val newRawX = getPointerRawX(event, newIdx)
                        val newRawY = getPointerRawY(event, newIdx)
                        startX = posX
                        startY = posY
                        touchStartX = newRawX
                        touchStartY = newRawY
                        lastMoveX = newRawX
                        lastMoveY = newRawY
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    isDragging = false
                    velX = 0f
                    velY = 0f
                    targetVelX = 0f
                    targetVelY = 0f
                    obakeView.lookOffsetX = 0f
                    obakeView.lookOffsetY = 0f
                    behavior = Behavior.GENTLE_SWAY
                    behaviorTimer = 2.0f
                    obakeView.requestFrame()
                    emitState()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    isDragging = false
                    obakeView.lookOffsetX = 0f
                    obakeView.lookOffsetY = 0f
                    val heldMs = SystemClock.elapsedRealtime() - downTimeMs

                    if (modeLocked == 0 && totalDragDist < touchSlop) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastTapElapsedMs < 260L) {
                            pendingSingleTapJob?.cancel()
                            lastTapElapsedMs = 0L
                            undockIfNeeded()
                            performInteractiveAction(INTERACT_SPIN)
                        } else if (heldMs > 420L) {
                            pendingSingleTapJob?.cancel()
                            lastTapElapsedMs = 0L
                            undockIfNeeded()
                            performInteractiveAction(INTERACT_PEEKABOO)
                        } else {
                            lastTapElapsedMs = now
                            pendingSingleTapJob?.cancel()
                            pendingSingleTapJob = serviceScope.launch {
                                delay(240L)
                                if (dockSide != 0) {
                                    undockIfNeeded()
                                    performInteractiveAction(INTERACT_BOUNCE)
                                } else if (beganOnHead) {
                                    performInteractiveAction(INTERACT_PET)
                                } else {
                                    val nextOrd = (obakeView.expression.ordinal + 1) % Obake3DView.Expression.values().size
                                    obakeView.expression = Obake3DView.Expression.values()[nextOrd]
                                    obakeView.petHeartAlpha = 0.95f
                                    obakeView.stretchX = 1.14f
                                    obakeView.stretchY = 0.87f
                                    velY = -220f
                                    behavior = Behavior.GENTLE_SWAY
                                    behaviorTimer = 2.1f
                                    triggerSoftHaptic(18L, 65)
                                    ObakeSoundEngine.play(this@ObakeOverlayService, serviceScope, ObakeSoundEngine.Cue.PET)
                                    emitState()
                                }
                            }
                        }
                    } else if (modeLocked == 1) {
                        behavior = Behavior.GENTLE_SWAY
                        behaviorTimer = 2.0f
                        emitState()
                    } else {
                        val (screenW, _) = getScreenBounds()
                        val dockThreshold = 14f * resources.displayMetrics.density
                        val speedMag = sqrt(velX * velX + velY * velY)
                        if (speedMag < 550f && posX <= dockThreshold) {
                            dockSide = -1
                            posX = -sizePx * 0.34f
                            obakeView.isDockedEdge = true
                            obakeView.expression = Obake3DView.Expression.COZY_SQUINT
                            behavior = Behavior.EDGE_DOCKED
                            behaviorTimer = 12f
                            triggerSoftHaptic(15L, 55)
                            ObakeSoundEngine.play(this, serviceScope, ObakeSoundEngine.Cue.DOCK)
                            syncWindowPosition(force = true)
                            emitState()
                        } else if (speedMag < 550f && posX >= (screenW - sizePx - dockThreshold)) {
                            dockSide = 1
                            posX = screenW - sizePx * 0.66f
                            obakeView.isDockedEdge = true
                            obakeView.expression = Obake3DView.Expression.COZY_SQUINT
                            behavior = Behavior.EDGE_DOCKED
                            behaviorTimer = 12f
                            triggerSoftHaptic(15L, 55)
                            ObakeSoundEngine.play(this, serviceScope, ObakeSoundEngine.Cue.DOCK)
                            syncWindowPosition(force = true)
                            emitState()
                        } else {
                            behavior = Behavior.FLUNG
                            behaviorTimer = 2.4f
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun startPhysicsLoop() {
        animJob?.cancel()
        animJob = serviceScope.launch {
            var lastNs = SystemClock.elapsedRealtimeNanos()
            while (isActive && isScreenOn && !isPaused) {
                val isLowPowerState = !isDragging && (behavior == Behavior.COZY_NAP || behavior == Behavior.EDGE_DOCKED || isBatteryLow)
                val stepMs = if (isLowPowerState) 48L else 16L

                val nowNs = SystemClock.elapsedRealtimeNanos()
                val dt = ((nowNs - lastNs) / 1_000_000_000f).coerceIn(0.004f, 0.08f)
                lastNs = nowNs

                imeCheckCounter++
                if (imeCheckCounter >= 6) {
                    imeCheckCounter = 0
                    cachedImeHeightPx = detectKeyboardHeightPx()
                }

                if (!isDragging) {
                    updatePhysics(dt)
                }
                delay(stepMs)
            }
        }
    }

    private fun pickSubtleExpressionForBehavior(b: Behavior) {
        if (!autoExpressions) return
        if (b == Behavior.COZY_NAP || isBatteryLow) {
            obakeView.expression = Obake3DView.Expression.PEACEFUL_NAP
            emitState()
            return
        }
        val roll = Random.nextInt(100)
        obakeView.expression = when {
            roll < 42 -> Obake3DView.Expression.SIGNATURE_O
            roll < 56 -> Obake3DView.Expression.GENTLE_SMILE
            roll < 68 -> Obake3DView.Expression.CURIOUS_GAZE
            roll < 78 -> Obake3DView.Expression.COZY_SQUINT
            roll < 88 -> Obake3DView.Expression.SHY_BLUSH
            roll < 95 -> Obake3DView.Expression.QUIET_HUM
            else -> Obake3DView.Expression.SOFT_BLINK
        }
        emitState()
    }

    private fun pickNextBehavior(initial: Boolean = false) {
        val (screenW, screenH) = getScreenBounds()
        val minY = getTopSafeMargin()
        val floorY = computeEffectiveFloorY(screenH)
        val baseSpeed = 115f * speedMultiplier

        if (isBatteryLow) {
            behavior = Behavior.COZY_NAP
            behaviorTimer = 8f
            pickSubtleExpressionForBehavior(behavior)
            return
        }

        val roll = Random.nextInt(100)
        if (movementMode == MODE_BOTTOM_ONLY) {
            behavior = when {
                initial -> Behavior.BOTTOM_PATROL
                roll < 45 -> Behavior.BOTTOM_PATROL
                roll < 72 -> Behavior.PLAYFUL_HOP
                roll < 86 -> Behavior.EDGE_PEEK
                roll < 94 -> Behavior.GENTLE_SWAY
                else -> Behavior.COZY_NAP
            }
            baseHoverY = (floorY - Random.nextFloat() * (sizePx * 0.28f)).coerceAtLeast(minY)
        } else {
            behavior = when {
                initial -> Behavior.SOAR_FREE
                roll < 46 -> Behavior.SOAR_FREE
                roll < 74 -> Behavior.SWOOP_ARC
                roll < 87 -> Behavior.EDGE_PEEK
                roll < 95 -> Behavior.GENTLE_SWAY
                else -> Behavior.COZY_NAP
            }
            val span = (floorY - minY).coerceAtLeast(20f)
            baseHoverY = minY + Random.nextFloat() * span
        }

        behaviorTimer = when (behavior) {
            Behavior.SOAR_FREE -> Random.nextFloat() * 3.5f + 2.8f
            Behavior.SWOOP_ARC -> Random.nextFloat() * 3.2f + 2.5f
            Behavior.BOTTOM_PATROL -> Random.nextFloat() * 3.5f + 2.6f
            Behavior.PLAYFUL_HOP -> Random.nextFloat() * 2.5f + 2.0f
            Behavior.EDGE_PEEK -> Random.nextFloat() * 2.8f + 2.2f
            Behavior.GENTLE_SWAY -> Random.nextFloat() * 2.2f + 1.8f
            Behavior.COZY_NAP -> Random.nextFloat() * 3.0f + 2.4f
            Behavior.EDGE_DOCKED -> 10.0f
            Behavior.FLUNG, Behavior.SPIN_TRICK, Behavior.SHY_HIDE -> 2.0f
        }

        pickSubtleExpressionForBehavior(behavior)

        when (behavior) {
            Behavior.SOAR_FREE -> {
                val angle = Random.nextFloat() * (2f * PI.toFloat())
                targetVelX = cos(angle) * baseSpeed * 1.1f
                targetVelY = sin(angle) * baseSpeed * 0.8f
            }
            Behavior.SWOOP_ARC -> {
                val dir = if (Random.nextBoolean()) 1f else -1f
                targetVelX = dir * baseSpeed * 1.25f
                targetVelY = 0f
            }
            Behavior.BOTTOM_PATROL -> {
                val dir = if (Random.nextBoolean()) 1f else -1f
                targetVelX = dir * baseSpeed
                targetVelY = 0f
            }
            Behavior.PLAYFUL_HOP -> {
                val dir = if (velX >= 0f) 1f else -1f
                targetVelX = dir * baseSpeed * 1.1f
                velY = -330f * speedMultiplier
            }
            Behavior.EDGE_PEEK -> {
                val goRight = posX > screenW * 0.5f
                targetVelX = (if (goRight) 1f else -1f) * baseSpeed * 1.2f
                targetVelY = 0f
            }
            Behavior.GENTLE_SWAY, Behavior.COZY_NAP, Behavior.FLUNG,
            Behavior.SPIN_TRICK, Behavior.SHY_HIDE, Behavior.EDGE_DOCKED -> {
                targetVelX = 0f
                targetVelY = 0f
            }
        }
    }

    private fun updatePhysics(dt: Float) {
        if (!::obakeView.isInitialized || !obakeView.isAttachedToWindow) return

        val (screenW, screenH) = getScreenBounds()
        val minY = getTopSafeMargin()
        val floorY = computeEffectiveFloorY(screenH)

        if (behavior == Behavior.EDGE_DOCKED && dockSide != 0) {
            posX = if (dockSide < 0) -sizePx * 0.34f else (screenW - sizePx * 0.66f)
            posY = posY.coerceIn(minY, floorY)
            blinkTimer -= dt
            if (blinkTimer <= 0f) {
                blinkTimer = Random.nextFloat() * 3.4f + 2.0f
            }
            obakeView.blinkProgress = if (blinkTimer < 0.13f) {
                sin((blinkTimer / 0.13f) * PI).toFloat()
            } else {
                0f
            }
            val breath = sin(totalTime * 2.2f) * 0.03f
            obakeView.stretchX = 1f + breath
            obakeView.stretchY = 1f - breath
            obakeView.yawDegrees = if (dockSide < 0) 28f else -28f
            obakeView.rollDegrees = if (dockSide < 0) 10f else -10f
            obakeView.lookOffsetX = if (dockSide < 0) 0.45f else -0.45f
            totalTime += dt
            syncWindowPosition(force = false)
            obakeView.requestFrame()
            return
        }

        val minX = if (behavior == Behavior.EDGE_PEEK) -sizePx * 0.28f else 0f
        val maxX = if (behavior == Behavior.EDGE_PEEK) {
            (screenW - sizePx * 0.72f)
        } else {
            (screenW - sizePx).coerceAtLeast(0).toFloat()
        }

        val topLimitY = if (movementMode == MODE_BOTTOM_ONLY && cachedImeHeightPx <= 0) {
            (floorY - sizePx * 1.4f).coerceAtLeast(minY)
        } else {
            minY
        }

        if (posY > floorY) {
            posY = ObakePhysics.damp(posY, floorY, 18f, dt)
            if (targetVelY > 0f) targetVelY = -abs(targetVelY)
            if (velY > 0f) velY = -abs(velY) * 0.5f
        }

        totalTime += dt * (0.72f + speedMultiplier * 0.45f)
        behaviorTimer -= dt
        if (behaviorTimer <= 0f) {
            targetScale = 1f
            pickNextBehavior()
        }

        if (obakeView.petHeartAlpha > 0f) {
            obakeView.petHeartAlpha = (obakeView.petHeartAlpha - dt * 0.65f).coerceAtLeast(0f)
        }
        if (obakeView.blushBoost > 0f && behavior != Behavior.SHY_HIDE) {
            obakeView.blushBoost = (obakeView.blushBoost - dt * 0.55f).coerceAtLeast(0f)
        }
        obakeView.modelScale = ObakePhysics.damp(obakeView.modelScale, targetScale, 10.5f, dt)

        blinkTimer -= dt
        if (blinkTimer <= 0f) {
            blinkTimer = Random.nextFloat() * 3.4f + 2.0f
        }
        obakeView.blinkProgress = if (blinkTimer < 0.13f) {
            sin((blinkTimer / 0.13f) * PI).toFloat()
        } else {
            0f
        }

        when (behavior) {
            Behavior.SOAR_FREE -> {
                velX = ObakePhysics.damp(velX, targetVelX, 3.8f, dt)
                velY = ObakePhysics.damp(velY, targetVelY, 3.8f, dt)
                posX += velX * dt
                posY += (velY + sin(totalTime * 2.6f) * 24f) * dt

                if (posX <= minX) {
                    posX = minX
                    targetVelX = abs(targetVelX)
                } else if (posX >= maxX) {
                    posX = maxX
                    targetVelX = -abs(targetVelX)
                }
                if (posY <= topLimitY) {
                    posY = topLimitY
                    targetVelY = abs(targetVelY)
                } else if (posY >= floorY) {
                    posY = floorY
                    targetVelY = -abs(targetVelY)
                }
                obakeView.stretchX = ObakePhysics.damp(obakeView.stretchX, 1f, 9f, dt)
                obakeView.stretchY = ObakePhysics.damp(obakeView.stretchY, 1f, 9f, dt)
            }

            Behavior.SWOOP_ARC -> {
                velX = ObakePhysics.damp(velX, targetVelX, 5.2f, dt)
                posX += velX * dt
                val clampedBase = baseHoverY.coerceIn(topLimitY, floorY)
                val arcY = clampedBase + sin(totalTime * 2.2f) * (screenH * 0.11f)
                posY = ObakePhysics.damp(posY, arcY.coerceIn(topLimitY, floorY), 4.5f, dt)

                if (posX <= minX) {
                    posX = minX
                    targetVelX = abs(targetVelX)
                } else if (posX >= maxX) {
                    posX = maxX
                    targetVelX = -abs(targetVelX)
                }
                obakeView.stretchX = ObakePhysics.damp(obakeView.stretchX, 1f, 9f, dt)
                obakeView.stretchY = ObakePhysics.damp(obakeView.stretchY, 1f, 9f, dt)
            }

            Behavior.BOTTOM_PATROL -> {
                velX = ObakePhysics.damp(velX, targetVelX, 5.2f, dt)
                posX += velX * dt
                val patrolY = floorY - sizePx * 0.08f + sin(totalTime * 3.2f) * (sizePx * 0.06f)
                posY = ObakePhysics.damp(posY, patrolY.coerceIn(topLimitY, floorY), 6.5f, dt)

                if (posX <= minX) {
                    posX = minX
                    targetVelX = abs(targetVelX)
                } else if (posX >= maxX) {
                    posX = maxX
                    targetVelX = -abs(targetVelX)
                }
                obakeView.stretchX = ObakePhysics.damp(obakeView.stretchX, 1f, 10f, dt)
                obakeView.stretchY = ObakePhysics.damp(obakeView.stretchY, 1f, 10f, dt)
            }

            Behavior.PLAYFUL_HOP -> {
                velX = ObakePhysics.damp(velX, targetVelX, 5.2f, dt)
                velY += 940f * dt
                posX += velX * dt
                posY += velY * dt

                if (posX <= minX) {
                    posX = minX
                    targetVelX = abs(targetVelX)
                    velX = abs(velX)
                } else if (posX >= maxX) {
                    posX = maxX
                    targetVelX = -abs(targetVelX)
                    velX = -abs(velX)
                }

                if (posY >= floorY) {
                    posY = floorY
                    velY = -310f * speedMultiplier
                    obakeView.stretchX = 1.13f
                    obakeView.stretchY = 0.87f
                } else {
                    obakeView.stretchX = ObakePhysics.damp(obakeView.stretchX, 1f, 9f, dt)
                    obakeView.stretchY = ObakePhysics.damp(obakeView.stretchY, 1f, 9f, dt)
                }
            }

            Behavior.EDGE_PEEK -> {
                velX = ObakePhysics.damp(velX, targetVelX, 6.5f, dt)
                posX += velX * dt
                posY += sin(totalTime * 2.4f) * 24f * dt

                if (posX <= minX) {
                    posX = minX
                    velX = 0f
                    targetYaw = 28f
                } else if (posX >= maxX) {
                    posX = maxX
                    velX = 0f
                    targetYaw = -28f
                }
                obakeView.stretchX = ObakePhysics.damp(obakeView.stretchX, 1f, 10f, dt)
                obakeView.stretchY = ObakePhysics.damp(obakeView.stretchY, 1f, 10f, dt)
            }

            Behavior.GENTLE_SWAY -> {
                velX = ObakePhysics.decay(velX, 9.4f, dt)
                velY = ObakePhysics.decay(velY, 9.4f, dt)
                val sway = sin(totalTime * 4.5f)
                posX += sway * 36f * dt
                posY += velY * dt + cos(totalTime * 9f) * 27f * dt
                obakeView.stretchX = 1f + sway * 0.045f
                obakeView.stretchY = 1f - abs(sway) * 0.04f
            }

            Behavior.COZY_NAP -> {
                velX = ObakePhysics.decay(velX, 8.0f, dt)
                posX += velX * dt
                if (movementMode == MODE_BOTTOM_ONLY) {
                    posY = ObakePhysics.damp(posY, floorY, 3.8f, dt)
                }
                val breath = sin(totalTime * 2.1f) * 0.032f
                obakeView.stretchX = 1f + breath
                obakeView.stretchY = 1f - breath
            }

            Behavior.SPIN_TRICK -> {
                velY += 680f * dt
                posY += velY * dt
                if (posY > floorY) {
                    posY = floorY
                    velY = 0f
                }
                if (spinRemainingDeg > 1f) {
                    val nextRemaining = ObakePhysics.decay(spinRemainingDeg, 10.5f, dt)
                    val delta = minOf(spinRemainingDeg, (spinRemainingDeg - nextRemaining) + 360f * dt)
                    currentYaw += delta
                    spinRemainingDeg = (spinRemainingDeg - delta).coerceAtLeast(0f)
                }
                obakeView.stretchX = ObakePhysics.damp(obakeView.stretchX, 1f, 9f, dt)
                obakeView.stretchY = ObakePhysics.damp(obakeView.stretchY, 1f, 9f, dt)
            }

            Behavior.SHY_HIDE -> {
                shyHideTimer -= dt
                if (shyHideTimer <= 0f) {
                    targetScale = 1f
                    obakeView.blushBoost = 0f
                }
                val bashful = sin(totalTime * 6f) * 0.03f
                obakeView.stretchX = 1f + bashful
                obakeView.stretchY = 1f - bashful
            }

            Behavior.FLUNG -> {
                velY += 1350f * dt
                velX = ObakePhysics.decay(velX, 0.9f, dt)
                posX += velX * dt
                posY += velY * dt

                val maxBoundX = (screenW - sizePx).coerceAtLeast(0).toFloat()
                if (posX <= 0f) {
                    posX = 0f
                    velX = abs(velX) * 0.65f
                } else if (posX >= maxBoundX) {
                    posX = maxBoundX
                    velX = -abs(velX) * 0.65f
                }
                if (posY >= floorY) {
                    posY = floorY
                    velY = -abs(velY) * 0.52f
                    velX *= 0.78f
                    obakeView.stretchX = 1.15f
                    obakeView.stretchY = 0.85f
                    if (abs(velY) < 75f) {
                        pickNextBehavior()
                    }
                } else {
                    obakeView.stretchX = ObakePhysics.damp(obakeView.stretchX, 1f, 9f, dt)
                    obakeView.stretchY = ObakePhysics.damp(obakeView.stretchY, 1f, 9f, dt)
                }
            }

            Behavior.EDGE_DOCKED -> Unit
        }

        posX = posX.coerceIn(minX, maxX)
        posY = posY.coerceIn(topLimitY, floorY)

        if (behavior != Behavior.SPIN_TRICK) {
            if (behavior != Behavior.EDGE_PEEK && abs(velX) > 12f) {
                targetYaw = if (velX > 0f) 24f else -24f
            } else if (behavior == Behavior.GENTLE_SWAY || behavior == Behavior.COZY_NAP) {
                targetYaw = 10f
            }
            currentYaw = ObakePhysics.damp(currentYaw, targetYaw, 6.5f, dt)
        }

        val targetPitch = if (behavior == Behavior.SHY_HIDE && shyHideTimer > 0f) {
            -18f
        } else {
            (-velY * 0.025f).coerceIn(-16f, 16f)
        }
        currentPitch = ObakePhysics.damp(currentPitch, targetPitch, 7.8f, dt)

        val heightNorm = ((floorY - posY) / (floorY - minY).coerceAtLeast(1f)).coerceIn(0f, 1f)
        obakeView.floatHeightRatio = heightNorm
        obakeView.yawDegrees = currentYaw
        obakeView.pitchDegrees = currentPitch

        val targetTailLag = (-velX / 260f).coerceIn(-0.95f, 0.95f)
        obakeView.tailLagX = ObakePhysics.damp(obakeView.tailLagX, targetTailLag, 9.0f, dt)

        obakeView.lookOffsetX = ObakePhysics.damp(obakeView.lookOffsetX, (velX / 300f).coerceIn(-0.75f, 0.75f), 7.8f, dt)
        obakeView.lookOffsetY = ObakePhysics.damp(obakeView.lookOffsetY, (-velY / 420f).coerceIn(-0.55f, 0.55f), 7.8f, dt)

        val targetRoll = if (behavior == Behavior.GENTLE_SWAY) {
            sin(totalTime * 4.5f) * 9f
        } else {
            (-velX * 0.048f).coerceIn(-14f, 14f)
        }
        obakeView.rollDegrees = ObakePhysics.damp(obakeView.rollDegrees, targetRoll, 10.5f, dt)
        obakeView.wavePhase = totalTime * 4.6f

        syncWindowPosition(force = false)
        obakeView.requestFrame()
    }

    private fun syncWindowPosition(force: Boolean) {
        val (_, screenH) = getScreenBounds()
        val desiredFlags = buildFlags(screenH)
        val nextX = posX.toInt()
        val nextY = posY.toInt()

        if (!force && nextX == lastWindowX && nextY == lastWindowY && desiredFlags == lastAppliedFlags) {
            return
        }

        lastWindowX = nextX
        lastWindowY = nextY
        lastAppliedFlags = desiredFlags
        params.flags = desiredFlags
        params.x = nextX
        params.y = nextY
        if (obakeView.isAttachedToWindow) {
            windowManager.updateViewLayout(obakeView, params)
        }
    }

    private fun ensureNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        mgr.createNotificationChannel(ch)
    }

    private fun updateNotification(force: Boolean = false) {
        val currentState = isPaused to movementMode
        if (!force && lastNotifState == currentState) {
            return
        }
        lastNotifState = currentState

        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val pauseIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ObakeOverlayService::class.java).apply { action = ACTION_TOGGLE_PAUSE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val centerIntent = PendingIntent.getService(
            this, 2,
            Intent(this, ObakeOverlayService::class.java).apply { action = ACTION_CENTER_OBAKE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 3,
            Intent(this, ObakeOverlayService::class.java).apply { action = ACTION_STOP_SERVICE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(if (isPaused) R.string.notif_title_hidden else R.string.notif_title_active))
            .setContentText(getString(R.string.notif_text))
            .setSmallIcon(R.drawable.ic_tile_obake)
            .setContentIntent(openIntent)
            .addAction(0, getString(if (isPaused) R.string.notif_action_show else R.string.notif_action_hide), pauseIntent)
            .addAction(0, getString(R.string.notif_action_center), centerIntent)
            .addAction(0, getString(R.string.notif_action_stop), stopIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onDestroy() {
        isPaused = false
        animJob?.cancel()
        pendingSingleTapJob?.cancel()
        serviceScope.cancel()
        unregisterSensors()
        runCatching { unregisterReceiver(systemReceiver) }
        runCatching { unregisterComponentCallbacks(configCallbacks) }
        getSharedPreferences("obake_prefs", MODE_PRIVATE)
            .edit().putBoolean("service_active", false).apply()

        _stateFlow.value = OverlayState(
            isRunning = false,
            isPaused = false,
            movementMode = movementMode,
            expressionOrdinal = 0,
            isDocked = false
        )

        ObakeTileService.requestSync(this)
        if (::obakeView.isInitialized) {
            obakeView.releaseResources()
            if (obakeView.isAttachedToWindow) {
                windowManager.removeView(obakeView)
            }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
