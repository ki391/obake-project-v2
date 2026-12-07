package com.obakepet.companion

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

object ObakeColors {
    val canvasIndigoObsidian: Int = Color.parseColor("#131122")
    val textPrimary: Int = Color.parseColor("#F5F5F7")
    val textSecondary: Int = Color.parseColor("#B4B4BE")
    val textMuted: Int = Color.parseColor("#8A8A96")
    val glassSilver: Int = Color.parseColor("#E4E4E7")
    val glassInk: Int = Color.parseColor("#141320")
    val sageLive: Int = Color.parseColor("#A7C4B5")
    val warmAmber: Int = Color.parseColor("#D4B483")
}

/**
 * Ambient radial glow blobs behind the glass ScrollView so translucent cards refract depth.
 */
class AmbientBackdropView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var lastW = 0
    private var lastH = 0
    private var shaderIndigo: Shader? = null
    private var shaderSage: Shader? = null
    private var shaderAmber: Shader? = null

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (width != lastW || height != lastH) {
            lastW = width
            lastH = height
            shaderIndigo = RadialGradient(
                w * 0.50f, h * 0.16f, w * 0.65f,
                intArrayOf(Color.argb(54, 96, 86, 232), Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            shaderSage = RadialGradient(
                w * 0.14f, h * 0.48f, w * 0.58f,
                intArrayOf(Color.argb(40, 167, 196, 181), Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            shaderAmber = RadialGradient(
                w * 0.88f, h * 0.78f, w * 0.62f,
                intArrayOf(Color.argb(38, 212, 180, 131), Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        paint.shader = shaderIndigo
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = shaderSage
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = shaderAmber
        canvas.drawRect(0f, 0f, w, h, paint)
    }
}

object UiKit {

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun createAppleGlassCard(context: Context, radiusPx: Int): Drawable {
        val d = context.resources.displayMetrics.density
        val fill = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                Color.argb(28, 255, 255, 255),
                Color.argb(14, 255, 255, 255),
                Color.argb(22, 225, 225, 240)
            )
        ).apply {
            cornerRadius = radiusPx.toFloat()
        }

        val rim = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                Color.argb(74, 255, 255, 255),
                Color.argb(24, 255, 255, 255),
                Color.argb(46, 255, 255, 255)
            )
        ).apply {
            cornerRadius = radiusPx.toFloat()
            setColor(Color.TRANSPARENT)
            setStroke((1f * d).toInt().coerceAtLeast(1), Color.argb(54, 255, 255, 255))
        }

        return LayerDrawable(arrayOf(fill, rim))
    }

    fun createGlassPill(
        context: Context,
        radiusPx: Int,
        fillAlpha: Int,
        borderAlpha: Int,
        withRipple: Boolean = true
    ): Drawable {
        val d = context.resources.displayMetrics.density
        val base = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                Color.argb((fillAlpha + 10).coerceAtMost(255), 255, 255, 255),
                Color.argb(fillAlpha, 255, 255, 255)
            )
        ).apply {
            cornerRadius = radiusPx.toFloat()
            setStroke((1f * d).toInt().coerceAtLeast(1), Color.argb(borderAlpha, 255, 255, 255))
        }
        if (!withRipple) return base
        val mask = GradientDrawable().apply {
            cornerRadius = radiusPx.toFloat()
            setColor(Color.WHITE)
        }
        return RippleDrawable(
            ColorStateList.valueOf(Color.argb(46, 255, 255, 255)),
            base,
            mask
        )
    }

    fun createSolidSilverPill(context: Context, radiusPx: Int): Drawable {
        val base = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                Color.parseColor("#F4F4F6"),
                ObakeColors.glassSilver
            )
        ).apply {
            cornerRadius = radiusPx.toFloat()
        }
        val mask = GradientDrawable().apply {
            cornerRadius = radiusPx.toFloat()
            setColor(Color.WHITE)
        }
        return RippleDrawable(
            ColorStateList.valueOf(Color.argb(45, 20, 19, 32)),
            base,
            mask
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attachPressScale(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(80L).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                }
            }
            false
        }
    }

    fun createSectionLabel(context: Context, @StringRes textRes: Int): TextView {
        return TextView(context).apply {
            setText(textRes)
            textSize = 11f
            letterSpacing = 0.08f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(ObakeColors.textMuted)
            setPadding(dp(context, 4), dp(context, 14), dp(context, 4), dp(context, 6))
        }
    }

    fun createCardHeader(
        context: Context,
        @StringRes titleRes: Int,
        @DrawableRes iconRes: Int,
        trailingView: View? = null
    ): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                ImageView(context).apply {
                    setImageDrawable(ContextCompat.getDrawable(context, iconRes))
                    imageTintList = ColorStateList.valueOf(ObakeColors.glassSilver)
                    layoutParams = LinearLayout.LayoutParams(dp(context, 18), dp(context, 18)).apply {
                        marginEnd = dp(context, 8)
                    }
                }
            )
            addView(
                TextView(context).apply {
                    setText(titleRes)
                    textSize = 17f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(ObakeColors.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
            )
            if (trailingView != null) {
                addView(trailingView)
            }
        }
    }

    fun createTabularValueText(context: Context, initialText: String): TextView {
        return TextView(context).apply {
            text = initialText
            textSize = 14f
            fontFeatureSettings = "tnum"
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(ObakeColors.textPrimary)
        }
    }

    fun createSliderHeader(
        context: Context,
        @StringRes labelRes: Int,
        valueView: TextView,
        onReset: () -> Unit
    ): LinearLayout {
        val labelText = context.getString(labelRes)
        val resetPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 48)
            setPadding(dp(context, 10), dp(context, 6), dp(context, 6), dp(context, 6))
            background = createGlassPill(context, dp(context, 99), fillAlpha = 14, borderAlpha = 32)
            contentDescription = context.getString(R.string.slider_reset_desc, labelText)
            addView(valueView)
            addView(
                ImageView(context).apply {
                    setImageDrawable(ContextCompat.getDrawable(context, R.drawable.ic_reset))
                    imageTintList = ColorStateList.valueOf(ObakeColors.textMuted)
                    layoutParams = LinearLayout.LayoutParams(dp(context, 14), dp(context, 14)).apply {
                        marginStart = dp(context, 6)
                    }
                }
            )
            attachPressScale(this)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onReset()
            }
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                TextView(context).apply {
                    text = labelText
                    textSize = 14f
                    typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    setTextColor(ObakeColors.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
            )
            addView(resetPill)
        }
    }

    fun createCustomGlassSeekBar(
        context: Context,
        scope: CoroutineScope,
        maxVal: Int,
        initialVal: Int,
        defaultVal: Int,
        onLiveText: (Int) -> Unit,
        onCommit: (Int) -> Unit
    ): SeekBar {
        val d = context.resources.displayMetrics.density
        val trackHeight = (6 * d).toInt().coerceAtLeast(4)
        val trackRadius = trackHeight / 2f

        val bgTrack = GradientDrawable().apply {
            cornerRadius = trackRadius
            setColor(Color.argb(42, 255, 255, 255))
            setStroke((1 * d).toInt().coerceAtLeast(1), Color.argb(30, 255, 255, 255))
            setSize(-1, trackHeight)
        }
        val fgTrack = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.argb(200, 228, 228, 231), Color.WHITE)
        ).apply {
            cornerRadius = trackRadius
            setSize(-1, trackHeight)
        }
        val progressDrawable = LayerDrawable(
            arrayOf(
                bgTrack,
                ClipDrawable(fgTrack, Gravity.LEFT, ClipDrawable.HORIZONTAL)
            )
        ).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }

        val thumbSize = (24 * d).toInt()
        val thumbDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(thumbSize, thumbSize)
            setColor(Color.argb(245, 245, 245, 247))
            setStroke((2 * d).toInt().coerceAtLeast(1), Color.argb(200, 255, 255, 255))
        }

        var debounceJob: Job? = null
        var lastVal = initialVal

        return SeekBar(context).apply {
            max = maxVal
            progress = initialVal
            this.progressDrawable = progressDrawable
            thumb = thumbDrawable
            splitTrack = false
            minimumHeight = dp(context, 48)
            setPadding(dp(context, 8), dp(context, 8), dp(context, 8), dp(context, 14))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    onLiveText(p)
                    if (fromUser && p == defaultVal && lastVal != defaultVal) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    lastVal = p
                    if (fromUser) {
                        debounceJob?.cancel()
                        debounceJob = scope.launch {
                            delay(120L)
                            onCommit(p)
                        }
                    }
                }

                override fun onStartTrackingTouch(s: SeekBar?) {}

                override fun onStopTrackingTouch(s: SeekBar?) {
                    debounceJob?.cancel()
                    onCommit(s?.progress ?: progress)
                }
            })
        }
    }

    fun createGlassSwitch(
        context: Context,
        initialChecked: Boolean,
        onToggle: (Boolean) -> Unit
    ): SwitchCompat {
        return SwitchCompat(context).apply {
            isChecked = initialChecked
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(ObakeColors.glassInk, ObakeColors.textSecondary)
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(ObakeColors.glassSilver, Color.argb(52, 255, 255, 255))
            )
            setOnCheckedChangeListener { _, checked ->
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onToggle(checked)
            }
        }
    }

    fun createToggleRow(
        context: Context,
        @StringRes titleRes: Int,
        @StringRes subtitleRes: Int,
        toggle: SwitchCompat,
        topPadDp: Int,
        bottomPadDp: Int,
        withTopDivider: Boolean = false
    ): LinearLayout {
        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        if (withTopDivider) {
            wrapper.addView(
                View(context).apply {
                    setBackgroundColor(Color.argb(28, 255, 255, 255))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(context, 1).coerceAtLeast(1)
                    )
                }
            )
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 52)
            isClickable = true
            isFocusable = true
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(30, 255, 255, 255)),
                null,
                GradientDrawable().apply {
                    cornerRadius = dp(context, 12).toFloat()
                    setColor(Color.WHITE)
                }
            )
            setPadding(dp(context, 4), dp(context, topPadDp), dp(context, 4), dp(context, bottomPadDp))
            setOnClickListener {
                toggle.isChecked = !toggle.isChecked
            }
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(context, 12)
            }
        }
        textCol.addView(
            TextView(context).apply {
                setText(titleRes)
                textSize = 14f
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                setTextColor(ObakeColors.textPrimary)
            }
        )
        textCol.addView(
            TextView(context).apply {
                setText(subtitleRes)
                textSize = 12f
                setTextColor(ObakeColors.textSecondary)
            }
        )
        row.addView(textCol)
        row.addView(toggle)
        wrapper.addView(row)
        return wrapper
    }

    fun showGlassBottomSheet(
        context: Context,
        @StringRes titleRes: Int,
        @StringRes messageRes: Int,
        @StringRes primaryRes: Int,
        @StringRes cancelRes: Int,
        onPrimary: () -> Unit
    ) {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val sheet = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 22), dp(context, 14), dp(context, 22), dp(context, 24))
            background = LayerDrawable(
                arrayOf(
                    GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(Color.parseColor("#24223B"), Color.parseColor("#18162B"))
                    ).apply {
                        val r = dp(context, 26).toFloat()
                        cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                    },
                    GradientDrawable().apply {
                        val r = dp(context, 26).toFloat()
                        cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                        setColor(Color.TRANSPARENT)
                        setStroke(dp(context, 1).coerceAtLeast(1), Color.argb(65, 255, 255, 255))
                    }
                )
            )
        }

        // Handle bar
        sheet.addView(
            View(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(context, 99).toFloat()
                    setColor(Color.argb(72, 255, 255, 255))
                }
                layoutParams = LinearLayout.LayoutParams(dp(context, 38), dp(context, 4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(context, 18)
                }
            }
        )

        sheet.addView(
            TextView(context).apply {
                setText(titleRes)
                textSize = 17f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setTextColor(ObakeColors.textPrimary)
            }
        )
        sheet.addView(
            TextView(context).apply {
                setText(messageRes)
                textSize = 14f
                setTextColor(ObakeColors.textSecondary)
                setPadding(0, dp(context, 8), 0, dp(context, 20))
            }
        )

        val btnPrimary = Button(context).apply {
            setText(primaryRes)
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(ObakeColors.glassInk)
            background = createSolidSilverPill(context, dp(context, 14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(context, 48)
            )
            attachPressScale(this)
            setOnClickListener {
                dialog.dismiss()
                onPrimary()
            }
        }
        val btnCancel = Button(context).apply {
            setText(cancelRes)
            isAllCaps = false
            textSize = 14f
            setTextColor(ObakeColors.textSecondary)
            background = createGlassPill(context, dp(context, 14), fillAlpha = 18, borderAlpha = 42)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(context, 48)
            ).apply { topMargin = dp(context, 10) }
            attachPressScale(this)
            setOnClickListener { dialog.dismiss() }
        }

        sheet.addView(btnPrimary)
        sheet.addView(btnCancel)

        dialog.setContentView(sheet)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            attributes = attributes.apply {
                dimAmount = 0.55f
                flags = flags or WindowManager.LayoutParams.FLAG_DIM_BEHIND
            }
        }
        dialog.show()
    }
}

/**
 * Floating frosted-glass confirmation pill replacing stock Toast in MainActivity.
 */
class FloatingToastController(
    private val context: Context,
    private val scope: CoroutineScope,
    parent: FrameLayout
) {
    private val pill: TextView = TextView(context).apply {
        textSize = 12.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(ObakeColors.textPrimary)
        gravity = Gravity.CENTER
        setPadding(
            UiKit.dp(context, 18),
            UiKit.dp(context, 11),
            UiKit.dp(context, 18),
            UiKit.dp(context, 11)
        )
        background = LayerDrawable(
            arrayOf(
                GradientDrawable().apply {
                    cornerRadius = UiKit.dp(context, 99).toFloat()
                    setColor(Color.argb(232, 32, 30, 52))
                },
                GradientDrawable().apply {
                    cornerRadius = UiKit.dp(context, 99).toFloat()
                    setColor(Color.TRANSPARENT)
                    setStroke(UiKit.dp(context, 1).coerceAtLeast(1), Color.argb(72, 255, 255, 255))
                }
            )
        )
        elevation = UiKit.dp(context, 6).toFloat()
        visibility = View.GONE
        alpha = 0f
    }

    private var hideJob: Job? = null

    init {
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            bottomMargin = UiKit.dp(context, 28)
            marginStart = UiKit.dp(context, 20)
            marginEnd = UiKit.dp(context, 20)
        }
        parent.addView(pill, lp)
    }

    fun show(@StringRes resId: Int) = show(context.getString(resId))

    fun show(message: String) {
        hideJob?.cancel()
        pill.text = message
        pill.visibility = View.VISIBLE
        pill.animate().cancel()
        pill.translationY = UiKit.dp(context, 12).toFloat()
        pill.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(180L)
            .start()

        hideJob = scope.launch {
            delay(2100L)
            pill.animate()
                .alpha(0f)
                .translationY(UiKit.dp(context, 8).toFloat())
                .setDuration(180L)
                .withEndAction { pill.visibility = View.GONE }
                .start()
        }
    }
}
