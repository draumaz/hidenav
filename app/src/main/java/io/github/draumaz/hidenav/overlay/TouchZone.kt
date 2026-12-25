package io.github.draumaz.hidenav.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import io.github.draumaz.hidenav.IHideNavService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * An invisible strip over where the pill used to be, so Circle to Search still works.
 *
 * It sits below the Taskbar window, which isn't touchable there in gesture mode, so the
 * strip gets the touch first while Launcher's input monitor sees it in parallel:
 *  - Swipes: Launcher recognises them and pilfers the pointer; the strip just gets CANCEL.
 *  - Holds: after [HOLD_MS] without moving, the shell service replays a long press that
 *    Launcher turns into Circle to Search.
 *  - Taps: re-injected underneath with the strip made untouchable for a moment, so apps
 *    with something clickable at the very bottom still get it.
 *
 * During a hold the strip draws its own copy of the pill and fades it in, so it's already
 * fully visible when the replay briefly un-hides Launcher's real pill. That hides the
 * real pill's hard one-frame flash. The copy then fades out again. Its colour follows
 * what's behind it, light or dark, the way Launcher picks the real pill's colour.
 *
 * With "show outside apps", [coverPill] reuses that fade when an app opens: the
 * copy appears over Launcher's still-visible pill, the real one is hidden underneath it,
 * and the copy fades out. On the home screen the strip stays untouchable ([interactive]),
 * so Launcher's own long press works there.
 *
 * [io.github.draumaz.hidenav.KeepAliveService] handles background survival when the overlay
 * window is hidden (on the lock screen, with the screen off, or inside secure apps).
 */
class TouchZone(
    private val context: Context,
    private val service: () -> IHideNavService?,
) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    /** Screen sampling is a blocking binder call into the shell service; keep it off main. */
    private val sampler = Executors.newSingleThreadExecutor()
    private var view: ZoneView? = null
    private var params = layoutParams()
    private var pendingCover: (() -> Unit)? = null
    private var passThroughActive = false
    private val restoreTouchable = Runnable {
        passThroughActive = false
        setTouchable(interactive)
    }

    /**
     * Whether the strip takes touches. Off while Launcher's own pill is showing, and when
     * the strip is only there for [coverPill]'s animation.
     */
    var interactive = true
        set(value) {
            if (field == value) return
            field = value
            if (!passThroughActive) setTouchable(value)
        }

    fun show() {
        if (view != null) return
        params = layoutParams()
        // Re-sync in case hide() cancelled a passThroughTap() restore while FLAG_NOT_TOUCHABLE was set.
        applyTouchableFlag(interactive)
        val zone = ZoneView(context)
        try {
            windowManager.addView(zone, params)
            view = zone
            // The first capture is slow (reflection, graphics setup in the shell process).
            // Do it now so the first hold gets its colour in time.
            sampler.execute {
                try {
                    service()?.sampleLuminance(0, 0, 1, 1)
                } catch (_: Throwable) {
                    // Warm-up capture is best-effort.
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "addView failed", e)
        }
    }

    fun hide() {
        val zone = view ?: return
        view = null
        passThroughActive = false
        main.removeCallbacksAndMessages(null)
        try {
            windowManager.removeView(zone)
        } catch (_: Exception) {
            // View may already be detached.
        }
        finishCover()
    }

    /**
     * Hides Launcher's pill behind the same fade a Circle to Search hold ends with: our copy
     * appears on top of the real pill, [onCovered] then hides the real one, and the copy
     * fades out. Without a laid-out strip, [onCovered] runs straight away. It always runs
     * exactly once, even if the strip is removed or [uncover] is called first, so callers
     * should check it's still wanted.
     */
    fun coverPill(onCovered: () -> Unit) {
        finishCover()
        val zone = view
        if (zone == null || !zone.isLaidOut) {
            onCovered()
            return
        }
        pendingCover = onCovered
        zone.cover()
    }

    /** Launcher's pill is back; drop our copy. */
    fun uncover() {
        finishCover()
        view?.clear()
    }

    private fun finishCover() {
        val onCovered = pendingCover ?: return
        pendingCover = null
        onCovered()
    }

    private fun layoutParams(): WindowManager.LayoutParams {
        val density = context.resources.displayMetrics.density
        return WindowManager.LayoutParams(
            (ZONE_WIDTH_DP * density).roundToInt(),
            navBarHeight(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            fitInsetsTypes = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            title = "HideNav touch zone"
        }
    }

    private fun navBarHeight(): Int {
        val inset = windowManager.currentWindowMetrics.windowInsets
            .getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
            .bottom
        return if (inset > 0) inset else (24 * context.resources.displayMetrics.density).roundToInt()
    }

    private fun applyTouchableFlag(touchable: Boolean) {
        params.flags = if (touchable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
    }

    private fun setTouchable(touchable: Boolean) {
        applyTouchableFlag(touchable)
        val zone = view ?: return
        try {
            windowManager.updateViewLayout(zone, params)
        } catch (_: Exception) {
            // View may be detaching.
        }
    }

    private inner class ZoneView(context: Context) : View(context) {
        private var slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var tracking = false
        /** Set while our own replayed long press is in flight, so we ignore its events. */
        private var replaying = false

        private var pillWidth = PILL_WIDTH_DP * resources.displayMetrics.density
        private var pillHeight = PILL_HEIGHT_DP * resources.displayMetrics.density
        private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PILL_LIGHT }
        private val location = IntArray(2)

        init {
            alpha = 0f
        }

        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            slop = ViewConfiguration.get(context).scaledTouchSlop
            val density = resources.displayMetrics.density
            pillWidth = PILL_WIDTH_DP * density
            pillHeight = PILL_HEIGHT_DP * density
            params.width = (ZONE_WIDTH_DP * density).roundToInt()
            params.height = navBarHeight()
            if (view === this) {
                try {
                    windowManager.updateViewLayout(this, params)
                } catch (_: Exception) {
                    // View may be detaching.
                }
            }
            invalidate()
        }

        // A single opaque shape: fading it needs no offscreen layer.
        override fun hasOverlappingRendering() = false

        /**
         * Deferred from ACTION_DOWN: a screen capture makes SurfaceFlinger render an extra
         * pass, and doing that at the start of every home or back swipe competes with
         * Launcher's gesture animation. Most swipes are pilfered before this runs.
         */
        private val sample = Runnable { if (alpha == 0f) sampleColour(realPillShowing = false) }

        private val fadeIn = Runnable { animate().alpha(1f).setDuration(FADE_IN_MS).start() }
        private val fadeOut = Runnable {
            main.removeCallbacks(sample)
            main.removeCallbacks(fadeIn)
            animate().alpha(0f).setDuration(FADE_OUT_MS).start()
        }

        private val hold = Runnable {
            tracking = false
            val shell = service()
            if (shell == null) {
                fadeOut.run()
                return@Runnable
            }
            replaying = true
            try {
                shell.longPressHandle(downX, downY)
            } catch (_: Exception) {
                // Shell service may have disconnected mid-hold.
            }
            // Keep our pill up until Launcher's real one has flashed and gone again.
            main.postDelayed(fadeOut, PILL_DWELL_MS)
            main.postDelayed({ replaying = false }, REPLAY_GUARD_MS)
        }

        /** Our copy is on screen over Launcher's pill: hide the real one, then fade ours. */
        private val handOver = Runnable {
            finishCover()
            main.postDelayed(fadeOut, PILL_DWELL_MS)
        }

        /** Incremented on every [cover]/[clear] so stale async colour samples are ignored. */
        private var coverGen = 0

        fun cover() {
            cancelFades()
            val gen = ++coverGen
            sampleColour(realPillShowing = true) {
                if (gen != coverGen || view !== this) return@sampleColour
                alpha = 1f
                main.postDelayed(handOver, COVER_LEAD_MS)
            }
        }

        fun clear() {
            coverGen++
            cancelFades()
            alpha = 0f
        }

        private fun cancelFades() {
            main.removeCallbacks(sample)
            main.removeCallbacks(fadeIn)
            main.removeCallbacks(fadeOut)
            main.removeCallbacks(handOver)
            animate().cancel()
        }

        override fun onDraw(canvas: Canvas) {
            // Same size and place as Launcher's pill: centred in the navigation bar area.
            val left = (width - pillWidth) / 2
            val top = (height - pillHeight) / 2
            val radius = pillHeight / 2
            canvas.drawRoundRect(left, top, left + pillWidth, top + pillHeight, radius, radius, pillPaint)
        }

        /**
         * Picks our copy's colour, light or dark, then runs [then] on the main thread. Runs
         * while our copy is still invisible, so it doesn't sample itself. If sampling fails,
         * the last colour stays.
         *
         * With the pill hidden, it checks what's behind the pill and chooses like Launcher
         * does: a light pill over dark content, a dark one over light content. With
         * Launcher's pill still showing ([realPillShowing]), it samples that pill's middle
         * instead and copies it. Launcher's light pill reads above 0.9 and its dark one
         * below 0.4 whatever is behind them, so the same threshold tells them apart.
         */
        private fun sampleColour(realPillShowing: Boolean, then: (() -> Unit)? = null) {
            val shell = service()
            if (shell == null) {
                then?.invoke()
                return
            }
            getLocationOnScreen(location)
            val centreX = location[0] + width / 2
            val centreY = location[1] + height / 2
            val halfWidth = (if (realPillShowing) pillWidth / 4 else pillWidth / 2).roundToInt()
            val halfHeight = if (realPillShowing) 1 else (pillHeight / 2).roundToInt()
            sampler.execute {
                val luma = runCatching {
                    shell.sampleLuminance(centreX - halfWidth, centreY - halfHeight, centreX + halfWidth, centreY + halfHeight)
                }.getOrDefault(-1f)
                main.post {
                    if (luma >= 0) {
                        val light = (luma < LUMINANCE_THRESHOLD) != realPillShowing
                        val colour = if (light) PILL_LIGHT else PILL_DARK
                        if (pillPaint.color != colour) {
                            pillPaint.color = colour
                            invalidate()
                        }
                    }
                    then?.invoke()
                }
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (replaying) return true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (pendingCover != null) {
                        main.removeCallbacks(handOver)
                        finishCover()
                    }
                    main.removeCallbacks(sample)
                    main.removeCallbacks(fadeIn)
                    main.removeCallbacks(fadeOut)
                    main.removeCallbacks(hold)
                    animate().cancel()
                    downX = event.rawX
                    downY = event.rawY
                    tracking = true
                    main.postDelayed(sample, SAMPLE_DELAY_MS)
                    main.postDelayed(fadeIn, FADE_IN_DELAY_MS)
                    main.postDelayed(hold, HOLD_MS)
                }
                MotionEvent.ACTION_POINTER_DOWN -> if (tracking) {
                    tracking = false
                    main.removeCallbacks(hold)
                    fadeOut.run()
                }
                MotionEvent.ACTION_MOVE -> if (tracking &&
                    (abs(event.rawX - downX) > slop || abs(event.rawY - downY) > slop)
                ) {
                    // A swipe: Launcher will pilfer it. Stop treating it as a hold.
                    tracking = false
                    main.removeCallbacks(hold)
                    fadeOut.run()
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(hold)
                    if (tracking) {
                        fadeOut.run()
                        passThroughTap(event.rawX, event.rawY)
                    }
                    tracking = false
                }
                MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(hold)
                    if (tracking) fadeOut.run()
                    tracking = false
                }
            }
            return true
        }

        private fun passThroughTap(x: Float, y: Float) {
            val shell = service() ?: return
            passThroughActive = true
            setTouchable(false)
            // The delay lets the untouchable flag reach InputDispatcher before the tap does.
            try {
                shell.tap(x, y, TAP_DELAY_MS)
            } catch (_: Exception) {
                // Shell service may have disconnected.
            }
            main.removeCallbacks(restoreTouchable)
            main.postDelayed(restoreTouchable, TAP_DELAY_MS + 200)
        }
    }

    private companion object {
        const val TAG = "HideNavZone"
        /** Wide enough to cover the pill (about 108 dp) with some margin either side. */
        const val ZONE_WIDTH_DP = 180
        /**
         * Our part of the hold; Launcher's 450 ms long-press timer runs after this. Swipes
         * get pilfered well before it, and a tap held longer than this opens Circle to Search.
         */
        const val HOLD_MS = 150L
        const val TAP_DELAY_MS = 60L
        const val REPLAY_GUARD_MS = 1200L

        /**
         * Pixel Launcher's phone pill is 108 x 4 dp. Its colours (taskbar_stashed_handle_light_color
         * and _dark_color) are #EBFFFFFF and #99000000, but ours are opaque: two translucent
         * pills stacked during the real flash would show up as a blip.
         */
        const val PILL_WIDTH_DP = 108
        const val PILL_HEIGHT_DP = 4
        const val PILL_LIGHT = 0xFFFFFFFF.toInt()
        const val PILL_DARK = 0xFF000000.toInt()
        /** SystemUI's region sampling threshold: below this the area counts as dark. */
        const val LUMINANCE_THRESHOLD = 0.5f
        /**
         * The fade-in starts a little into the hold so quick taps mostly show nothing, and
         * finishes just before [HOLD_MS], when the real pill is about to flash.
         */
        const val FADE_IN_DELAY_MS = 40L
        /** Long enough for a quick swipe to be pilfered first; the colour still lands before [FADE_IN_DELAY_MS]. */
        const val SAMPLE_DELAY_MS = 20L
        const val FADE_IN_MS = 100L
        /** How long after the replay starts our pill stays up. The real flash is about 30 ms. */
        const val PILL_DWELL_MS = 150L
        /** For [coverPill]: lets our copy reach the screen before the real pill is hidden. */
        const val COVER_LEAD_MS = 32L
        const val FADE_OUT_MS = 200L
    }
}
