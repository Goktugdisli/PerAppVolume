package com.cepheus.perappvolume.xposed

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.cepheus.perappvolume.shared.SharedContract
import kotlin.math.min
import kotlin.math.roundToInt

object SystemUiHook {
    private const val TAG = "PerAppVolume[SysUI]"
    private const val TYPE_VOLUME_OVERLAY = 2020
    private val mainHandler = Handler(Looper.getMainLooper())

    private class VerticalSliderView(
        context: Context,
        private val trackColor: Int,
        private val fillColor: Int,
        private val onProgressChanged: (progress: Int, fromUser: Boolean, isFinal: Boolean) -> Unit,
        private val onDragStateChanged: (dragging: Boolean) -> Unit
    ) : View(context) {
        var progress: Int = 100
            set(value) {
                val clamped = value.coerceIn(0, 100)
                if (field != clamped) {
                    field = clamped
                    invalidate()
                }
            }

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = trackColor
            style = Paint.Style.FILL
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fillColor
            style = Paint.Style.FILL
        }
        private val rect = RectF()
        private val fillRect = RectF()
        private val clipPath = android.graphics.Path()
        private var tracking = false

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val barW = (w * 0.56f).coerceAtLeast(16f)
            val left = (w - barW) / 2f
            val right = left + barW
            val radius = barW / 2f

            rect.set(left, 0f, right, h)
            canvas.drawRoundRect(rect, radius, radius, trackPaint)

            val ratio = progress / 100f
            if (ratio > 0f) {
                val fillH = (h * ratio).coerceAtLeast(barW * 0.65f).coerceAtMost(h)
                fillRect.set(left, h - fillH, right, h)
                canvas.save()
                clipPath.reset()
                clipPath.addRoundRect(rect, radius, radius, android.graphics.Path.Direction.CW)
                canvas.clipPath(clipPath)
                canvas.drawRoundRect(fillRect, radius, radius, fillPaint)
                canvas.restore()
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    tracking = true
                    onDragStateChanged(true)
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    updateFromY(event.y, isFinal = false)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (tracking) {
                        val prev = progress
                        updateFromY(event.y, isFinal = false)
                        if (prev != progress && (progress == 0 || progress == 100)) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (tracking) {
                        tracking = false
                        updateFromY(event.y, isFinal = true)
                        onDragStateChanged(false)
                    }
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (tracking) {
                        tracking = false
                        onProgressChanged(progress, true, true)
                        onDragStateChanged(false)
                    }
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun updateFromY(y: Float, isFinal: Boolean) {
            val h = height.toFloat().coerceAtLeast(1f)
            val pct = (((h - y) / h) * 100f).roundToInt().coerceIn(0, 100)
            progress = pct
            onProgressChanged(pct, true, isFinal)
        }
    }

    private class BoundedHorizontalScrollView(
        context: Context,
        private val maxWidthProvider: () -> Int
    ) : HorizontalScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxW = maxWidthProvider()
            val mode = MeasureSpec.getMode(widthMeasureSpec)
            val size = MeasureSpec.getSize(widthMeasureSpec)
            val boundedSpec = when (mode) {
                MeasureSpec.UNSPECIFIED -> MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST)
                else -> MeasureSpec.makeMeasureSpec(min(size, maxW), mode)
            }
            super.onMeasure(boundedSpec, heightMeasureSpec)
        }
    }

    private class OverlayHolder(
        val dialogImpl: Any,
        val context: Context,
        val windowManager: WindowManager,
        val rootContainer: LinearLayout,
        val mixPill: TextView,
        val mixerCard: LinearLayout,
        val columnsContainer: LinearLayout,
        var windowAttached: Boolean = false,
        var observer: ContentObserver? = null,
        var expandedByUser: Boolean? = null,
        var lastRenderedKey: String = "",
        var lastSliderHeightPx: Int = 0,
        var lastNightMode: Boolean = false,
        var lastScalePct: Int = SharedContract.DEFAULT_OVERLAY_SCALE_PCT,
        var lastOpacityPct: Int = SharedContract.DEFAULT_OVERLAY_OPACITY_PCT,
        var lastColumnsScalePct: Int = SharedContract.DEFAULT_OVERLAY_SCALE_PCT,
        var lastColumnsOpacityPct: Int = SharedContract.DEFAULT_OVERLAY_OPACITY_PCT,
        var observerRegistered: Boolean = false,
        var lastRawState: String? = null,
        var lastParsedState: SharedContract.ModuleState? = null,
        var draggingPkg: String? = null
    )

    private var holder: OverlayHolder? = null
    private var lastCommandSentMs = 0L
    private val iconCache = LruCache<String, Drawable>(10)

    fun hook(lpparam: XC_LoadPackage.LoadPackageParam) {
        val vdiClass = XposedHelpers.findClassIfExists(
            "com.android.systemui.volume.VolumeDialogImpl", lpparam.classLoader
        ) ?: run {
            XposedBridge.log("$TAG: VolumeDialogImpl not found")
            return
        }

        XposedBridge.hookAllMethods(vdiClass, "initDialog", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    initOverlay(param.thisObject)
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG: initDialog error: $t")
                }
            }
        })

        val showHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    holder?.let {
                        it.expandedByUser = null
                        showWindow(it)
                        refreshOverlay(it, onShow = true)
                    }
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG: showH error: $t")
                }
            }
        }

        var showHooks = XposedBridge.hookAllMethods(vdiClass, "-$\$Nest\$mshowH", showHook)
        if (showHooks.isEmpty()) {
            showHooks = XposedBridge.hookAllMethods(vdiClass, "showH", showHook)
        }
        if (showHooks.isEmpty()) {
            XposedBridge.log("$TAG: showH/-\$Nest\$mshowH not found, using onStateChangedH fallback")
            XposedBridge.hookAllMethods(vdiClass, "onStateChangedH", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val h = holder ?: return
                        val showing = XposedHelpers.getBooleanField(param.thisObject, "mShowing")
                        if (showing && !h.windowAttached) {
                            h.expandedByUser = null
                            showWindow(h)
                            refreshOverlay(h, onShow = true)
                        }
                    } catch (_: Throwable) {
                    }
                }
            })
        }

        XposedBridge.hookAllMethods(vdiClass, "updateRowsH", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    holder?.let {
                        if (it.windowAttached) {
                            refreshOverlay(it, onShow = false)
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        })

        XposedBridge.hookAllMethods(vdiClass, "dismissH", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    holder?.let {
                        it.expandedByUser = null
                        hideWindow(it)
                    }
                } catch (_: Throwable) {
                }
            }
        })

        XposedBridge.hookAllMethods(vdiClass, "onConfigChanged", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                iconCache.evictAll()
                try {
                    holder?.let {
                        applyCardThemeAndGravity(it)
                        it.lastRenderedKey = ""
                        if (it.windowAttached) {
                            updateWindowLayout(it)
                            refreshOverlay(it, onShow = true)
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        })

        XposedBridge.hookAllMethods(vdiClass, "destroy", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    iconCache.evictAll()
                    val h = holder ?: return
                    hideWindow(h)
                    h.observerRegistered = false
                    holder = null
                } catch (_: Throwable) {
                }
            }
        })
    }

    private fun initOverlay(dialogImpl: Any) {
        val ctx = XposedHelpers.getObjectField(dialogImpl, "mContext") as? Context ?: return
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return

        holder?.let { old ->
            hideWindow(old)
            ensureObserverRegistered(old, false)
        }

        val dark = isNightMode(ctx)
        val rootContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            clipToPadding = false
        }

        val mixerCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 10), dp(ctx, 10), dp(ctx, 10), dp(ctx, 10))
            visibility = View.GONE
        }

        val columnsContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val columnsScroll = BoundedHorizontalScrollView(ctx) {
            (ctx.resources.displayMetrics.widthPixels - dp(ctx, 112)).coerceIn(dp(ctx, 140), dp(ctx, 440))
        }.apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(
                columnsContainer,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        mixerCard.addView(
            columnsScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val mixPill = TextView(ctx).apply {
            text = "Mix"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6))
        }

        val cardLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(ctx, 6)
        }
        rootContainer.addView(mixerCard, cardLp)
        rootContainer.addView(
            mixPill,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val initialState = SharedContract.ModuleState.fromJson(
            Settings.Global.getString(ctx.contentResolver, SharedContract.SETTINGS_STATE_KEY)
        )
        val newHolder = OverlayHolder(
            dialogImpl = dialogImpl,
            context = ctx,
            windowManager = wm,
            rootContainer = rootContainer,
            mixPill = mixPill,
            mixerCard = mixerCard,
            columnsContainer = columnsContainer,
            lastSliderHeightPx = computeSliderHeightPx(ctx, initialState.overlayScalePct),
            lastNightMode = dark,
            lastScalePct = initialState.overlayScalePct,
            lastOpacityPct = initialState.overlayOpacityPct
        )
        applyCardThemeAndGravity(newHolder)

        mixPill.setOnClickListener {
            rescheduleDialogTimeout(dialogImpl)
            val currentlyOpen = mixerCard.visibility == View.VISIBLE
            newHolder.expandedByUser = !currentlyOpen
            refreshOverlay(newHolder, onShow = false)
        }

        mixPill.setOnLongClickListener {
            try {
                val launch = ctx.packageManager.getLaunchIntentForPackage(SharedContract.MODULE_PKG)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(launch)
                    XposedHelpers.callMethod(dialogImpl, "dismissH", 1)
                }
            } catch (_: Throwable) {
            }
            true
        }

        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                holder?.let {
                    if (it.windowAttached) refreshOverlay(it, onShow = false)
                }
            }
        }
        newHolder.observer = observer
        holder = newHolder

        try {
            SharedContract.sendCmd(ctx, SharedContract.CMD_PING_SYSUI)
        } catch (_: Throwable) {
        }
    }

    private fun ensureObserverRegistered(h: OverlayHolder, register: Boolean) {
        val obs = h.observer ?: return
        if (register) {
            if (h.observerRegistered) return
            try {
                h.context.contentResolver.registerContentObserver(
                    Settings.Global.getUriFor(SharedContract.SETTINGS_STATE_KEY),
                    false,
                    obs
                )
                h.observerRegistered = true
            } catch (_: Throwable) {
            }
        } else {
            if (!h.observerRegistered) return
            try {
                h.context.contentResolver.unregisterContentObserver(obs)
            } catch (_: Throwable) {
            } finally {
                h.observerRegistered = false
            }
        }
    }

    private fun isDialogOnLeft(dialogImpl: Any): Boolean {
        return try {
            XposedHelpers.getBooleanField(dialogImpl, "mVolumePanelOnLeft")
        } catch (_: Throwable) {
            false
        }
    }

    private fun applyCardThemeAndGravity(h: OverlayHolder) {
        val ctx = h.context
        val dark = isNightMode(ctx)
        val scalePct = h.lastScalePct
        val cardAlpha = computeCardAlpha(h.lastOpacityPct)
        val surfaceColor = withAlpha(
            resolveThemeColor(
                ctx,
                if (dark) android.R.color.system_neutral1_900 else android.R.color.system_neutral1_50,
                if (dark) Color.parseColor("#1E2025") else Color.parseColor("#F4F5F8")
            ),
            cardAlpha
        )
        val cardColor = withAlpha(
            resolveThemeColor(
                ctx,
                if (dark) android.R.color.system_neutral1_800 else android.R.color.system_neutral1_100,
                if (dark) Color.parseColor("#2A2D34") else Color.parseColor("#E6E8EE")
            ),
            cardAlpha
        )
        val textColor = if (dark) Color.parseColor("#F1F3F6") else Color.parseColor("#181A1F")
        val strokeColor = if (dark) Color.parseColor("#38FFFFFF") else Color.parseColor("#26000000")

        val cardPad = scaledDp(ctx, 10, scalePct)
        h.mixerCard.setPadding(cardPad, cardPad, cardPad, cardPad)
        (h.mixerCard.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val gap = scaledDp(ctx, 6, scalePct)
            if (lp.bottomMargin != gap) {
                lp.bottomMargin = gap
                h.mixerCard.layoutParams = lp
            }
        }
        h.mixPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f * (scalePct / 100f))
        h.mixPill.setPadding(
            scaledDp(ctx, 12, scalePct),
            scaledDp(ctx, 6, scalePct),
            scaledDp(ctx, 12, scalePct),
            scaledDp(ctx, 6, scalePct)
        )

        h.rootContainer.gravity = if (isDialogOnLeft(h.dialogImpl)) Gravity.END else Gravity.START
        h.mixerCard.background = roundedBgPx(ctx, surfaceColor, scaledDp(ctx, 20, scalePct), strokeColor)
        h.mixPill.background = roundedBgPx(ctx, cardColor, scaledDp(ctx, 16, scalePct), strokeColor)
        h.mixPill.setTextColor(textColor)
    }

    private fun buildLayoutParams(h: OverlayHolder): WindowManager.LayoutParams {
        val ctx = h.context
        val placeOnRight = isDialogOnLeft(h.dialogImpl)
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            TYPE_VOLUME_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = (if (placeOnRight) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL
            x = dp(ctx, 16)
            y = 0
        }
    }

    private fun updateWindowLayout(h: OverlayHolder) {
        if (!h.windowAttached) return
        try {
            h.windowManager.updateViewLayout(h.rootContainer, buildLayoutParams(h))
        } catch (_: Throwable) {
        }
    }

    private fun showWindow(h: OverlayHolder) {
        if (h.windowAttached) return
        try {
            applyCardThemeAndGravity(h)
            h.windowManager.addView(h.rootContainer, buildLayoutParams(h))
            h.windowAttached = true
            ensureObserverRegistered(h, true)
        } catch (t: Throwable) {
            ensureObserverRegistered(h, false)
            XposedBridge.log("$TAG: addView error: $t")
        }
    }

    private fun hideWindow(h: OverlayHolder) {
        ensureObserverRegistered(h, false)
        if (!h.windowAttached) return
        try {
            h.windowManager.removeViewImmediate(h.rootContainer)
        } catch (_: Throwable) {
            try {
                h.windowManager.removeView(h.rootContainer)
            } catch (_: Throwable) {
            }
        } finally {
            h.windowAttached = false
            h.draggingPkg = null
        }
    }

    private fun refreshOverlay(h: OverlayHolder, onShow: Boolean) {
        if (h.draggingPkg != null && !onShow) return

        val raw = Settings.Global.getString(h.context.contentResolver, SharedContract.SETTINGS_STATE_KEY)
        val cached = h.lastParsedState
        val state = if (raw != null && raw == h.lastRawState && cached != null) {
            cached
        } else {
            SharedContract.ModuleState.fromJson(raw, parsePresets = false).also {
                h.lastRawState = raw
                h.lastParsedState = it
            }
        }
        if (state.overlayScalePct != h.lastScalePct || state.overlayOpacityPct != h.lastOpacityPct) {
            h.lastScalePct = state.overlayScalePct
            h.lastOpacityPct = state.overlayOpacityPct
            applyCardThemeAndGravity(h)
        }
        val visibleApps = if (state.ignoreSystem) {
            state.active.filter { !it.isSystemNoise }
        } else {
            state.active
        }

        if (visibleApps.isEmpty()) {
            h.mixPill.visibility = View.GONE
            h.mixerCard.visibility = View.GONE
            return
        }

        h.mixPill.visibility = View.VISIBLE
        h.mixPill.text = "Mix (${visibleApps.size})"

        val shouldExpand = h.expandedByUser ?: state.autoExpand
        h.mixerCard.visibility = if (shouldExpand) View.VISIBLE else View.GONE

        if (shouldExpand) {
            val renderKey = "${state.overlayScalePct}:${state.overlayOpacityPct}|" +
                visibleApps.joinToString("|") {
                    "${it.pkg}:${(it.vol * 100).roundToInt()}:${it.muted}"
                }
            if (onShow || renderKey != h.lastRenderedKey) {
                h.lastRenderedKey = renderKey
                populateVerticalColumns(h, visibleApps, state.overlayScalePct, state.overlayOpacityPct)
            }
        }
    }

    private fun populateVerticalColumns(
        h: OverlayHolder,
        apps: List<SharedContract.ActiveApp>,
        scalePct: Int,
        opacityPct: Int
    ) {
        val ctx = h.context
        val dark = isNightMode(ctx)
        val sliderH = computeSliderHeightPx(ctx, scalePct)

        val canUpdateInPlace = sliderH == h.lastSliderHeightPx &&
            dark == h.lastNightMode &&
            scalePct == h.lastColumnsScalePct &&
            opacityPct == h.lastColumnsOpacityPct &&
            h.columnsContainer.childCount == apps.size &&
            apps.indices.all { idx ->
                h.columnsContainer.getChildAt(idx)?.tag == apps[idx].pkg
            }

        if (canUpdateInPlace) {
            for ((idx, app) in apps.withIndex()) {
                val col = h.columnsContainer.getChildAt(idx) as? LinearLayout ?: continue
                val slider = col.getChildAt(0) as? VerticalSliderView
                val iconView = col.getChildAt(1) as? ImageView
                val effectivePct = if (app.muted) 0 else (app.vol * 100f).roundToInt()
                slider?.progress = effectivePct
                iconView?.alpha = if (app.muted) 0.45f else 1f
                iconView?.setOnClickListener {
                    rescheduleDialogTimeout(h.dialogImpl)
                    SharedContract.sendSetVolume(h.context, app.pkg, app.vol, !app.muted)
                }
            }
            return
        }

        h.lastSliderHeightPx = sliderH
        h.lastNightMode = dark
        h.lastColumnsScalePct = scalePct
        h.lastColumnsOpacityPct = opacityPct

        val trackColor = withAlpha(
            resolveThemeColor(
                ctx,
                if (dark) android.R.color.system_neutral1_700 else android.R.color.system_neutral1_200,
                if (dark) Color.parseColor("#383C46") else Color.parseColor("#D5D9E2")
            ),
            computeTrackAlpha(opacityPct)
        )
        val accentColor = resolveThemeColor(
            ctx,
            if (dark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600,
            Color.parseColor("#4C9EFF")
        )

        h.columnsContainer.removeAllViews()

        val colW = scaledDp(ctx, 46, scalePct)
        val colGap = scaledDp(ctx, 6, scalePct)
        val sliderW = scaledDp(ctx, 40, scalePct)
        val sliderMarginBottom = scaledDp(ctx, 10, scalePct)
        val iconSize = scaledDp(ctx, 28, scalePct)

        val pm = ctx.packageManager
        for ((idx, app) in apps.withIndex()) {
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                tag = app.pkg
            }
            val colLp = LinearLayout.LayoutParams(
                colW,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (idx > 0) leftMargin = colGap
            }

            val effectivePct = if (app.muted) 0 else (app.vol * 100f).roundToInt()

            val slider = VerticalSliderView(
                context = ctx,
                trackColor = trackColor,
                fillColor = accentColor,
                onProgressChanged = { progress, fromUser, isFinal ->
                    if (!fromUser) return@VerticalSliderView
                    rescheduleDialogTimeout(h.dialogImpl)
                    val now = SystemClock.uptimeMillis()
                    if (isFinal || now - lastCommandSentMs >= 40L) {
                        lastCommandSentMs = now
                        SharedContract.sendSetVolume(ctx, app.pkg, progress / 100f, false)
                    }
                },
                onDragStateChanged = { dragging ->
                    h.draggingPkg = if (dragging) app.pkg else null
                }
            ).apply {
                progress = effectivePct
            }

            val iconView = ImageView(ctx).apply {
                val icon: Drawable? = iconCache.get(app.pkg) ?: try {
                    pm.getApplicationIcon(app.pkg)?.also { iconCache.put(app.pkg, it) }
                } catch (_: Throwable) {
                    null
                }
                setImageDrawable(icon)
                alpha = if (app.muted) 0.45f else 1f
                setOnClickListener {
                    rescheduleDialogTimeout(h.dialogImpl)
                    SharedContract.sendSetVolume(ctx, app.pkg, app.vol, !app.muted)
                }
            }

            col.addView(
                slider,
                LinearLayout.LayoutParams(sliderW, sliderH).apply {
                    bottomMargin = sliderMarginBottom
                }
            )
            col.addView(
                iconView,
                LinearLayout.LayoutParams(iconSize, iconSize)
            )

            h.columnsContainer.addView(col, colLp)
        }
    }

    private fun rescheduleDialogTimeout(dialogImpl: Any) {
        try {
            XposedHelpers.callMethod(dialogImpl, "rescheduleTimeoutH")
        } catch (_: Throwable) {
        }
    }

    private fun isNightMode(ctx: Context): Boolean {
        val uiMode = ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return uiMode == Configuration.UI_MODE_NIGHT_YES
    }

    private fun resolveThemeColor(ctx: Context, resId: Int, fallback: Int): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                ctx.getColor(resId)
            } catch (_: Throwable) {
                fallback
            }
        } else {
            fallback
        }
    }

    private fun computeCardAlpha(opacityPct: Int): Int {
        return ((opacityPct.coerceIn(20, 100) / 100f) * 255f).roundToInt().coerceIn(51, 255)
    }

    private fun computeTrackAlpha(opacityPct: Int): Int {
        return (computeCardAlpha(opacityPct) * 0.92f).roundToInt().coerceIn(45, 235)
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun computeSliderHeightPx(ctx: Context, scalePct: Int = 100): Int {
        val dm = ctx.resources.displayMetrics
        val screenHdp = dm.heightPixels / dm.density.coerceAtLeast(1f)
        val baseDp = ((screenHdp * 0.58f) - 82f).roundToInt().coerceIn(120, 264)
        val maxSafeDp = (screenHdp * 0.72f).roundToInt().coerceAtLeast(120)
        val scaledTargetDp = ((baseDp * scalePct) / 100f).roundToInt().coerceIn(96, maxSafeDp)
        return dp(ctx, scaledTargetDp)
    }

    private fun scaledDp(ctx: Context, value: Int, scalePct: Int): Int {
        return ((dp(ctx, value) * scalePct) / 100f).roundToInt().coerceAtLeast(1)
    }

    private fun roundedBgPx(ctx: Context, color: Int, radiusPx: Int, strokeColor: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusPx.toFloat()
            if (strokeColor != 0) {
                setStroke(dp(ctx, 1).coerceAtLeast(1), strokeColor)
            }
        }
    }

    private fun dp(ctx: Context, value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            ctx.resources.displayMetrics
        ).roundToInt()
    }
}
