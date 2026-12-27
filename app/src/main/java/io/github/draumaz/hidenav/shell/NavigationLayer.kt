package io.github.draumaz.hidenav.shell

import android.annotation.SuppressLint
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceControl
import kotlin.math.roundToInt

/**
 * Pixel Launcher's handle shares a display area with the back gesture animation.
 * Clip only the bottom 16dp (the 4dp handle is centred 12dp from the bottom).
 * Leave the app, IME, input monitors and the rest of the display area alone.
 *
 * The organizer owns a temporary leash. WindowManager replaces it on binder death,
 * including when Shizuku is stopped without calling close().
 */
@SuppressLint("PrivateApi")
internal class NavigationLayer(
    private val handler: Handler,
    private val tasks: Any,
    private val overlays: Any,
    private val observer: Any,
) {
    private val organizer = Class.forName("android.window.IDisplayAreaOrganizer")
    private val controller by lazy {
        val windows = tasks.javaClass.getMethod("getWindowOrganizerController").invoke(tasks)!!
        windows.javaClass.getMethod("getDisplayAreaOrganizerController").invoke(windows)!!
    }
    private var registered = false
    private var surface: SurfaceControl? = null
    private var crop: Rect? = null
    private var hidden = false
    private val refresh = Runnable {
        if (surface != null) {
            crop = runCatching { handleCrop() }.onFailure { Log.w(TAG, "Display changed", it) }.getOrNull()
            handler.removeCallbacks(fade)
            render()
        }
    }

    fun onDisplayChanged() {
        handler.removeCallbacks(refresh)
        handler.post(refresh)
    }

    fun open() {
        crop = checkNotNull(handleCrop())
        val feature = Class.forName("android.window.DisplayAreaOrganizer")
            .getField("FEATURE_WINDOW_TOKENS").getInt(null)
        val result = controller.javaClass.getMethod("registerOrganizer", organizer, Int::class.java)
            .invoke(controller, observer, feature)!!
        registered = true
        val areas = result.javaClass.getMethod("getList").invoke(result) as List<*>
        for (area in areas.filterNotNull()) {
            val leash = area.javaClass.getMethod("getLeash").invoke(area) as SurfaceControl
            val info = area.javaClass.getMethod("getDisplayAreaInfo").invoke(area)!!
            if (info.javaClass.getField("displayId").getInt(info) == 0 &&
                leash.toString().startsWith("Surface(name=Leaf:24:25#")
            ) {
                surface = leash
            } else {
                leash.release()
            }
        }
        val target = checkNotNull(surface)
        val id = SurfaceControl::class.java.getMethod("getLayerId").invoke(target) as Int
        // Layer numbers are private implementation details. Verify the navigation bar
        // token really is a direct child before touching this particular Pixel layout.
        val parent = "parentId=$id"
        val process = ProcessBuilder("dumpsys", "-t", "2", "SurfaceFlinger", "--list").start()
        val found = process.inputStream.bufferedReader().useLines { lines ->
            lines.fold(false) { matched, line ->
                matched || (line.startsWith("RequestedLayerState{WindowToken{") &&
                    line.contains(" type=2019 ") &&
                    (line.contains(" $parent ") || line.endsWith(" $parent}")))
            }
        }
        check(process.waitFor() == 0 && found)
        Log.i(TAG, "Using native gestures with $target")
    }

    private fun handleCrop(): Rect? {
        val mode = overlays.javaClass.getMethod("getOverlayInfo", String::class.java, Int::class.java)
            .invoke(overlays, "com.android.internal.systemui.navbar.gestural", 0) ?: return null
        if (mode.javaClass.getMethod("isEnabled").invoke(mode) != true) return null
        val manager = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val display = manager.getMethod("getDisplayInfo", Int::class.java)
            .invoke(manager.getMethod("getInstance").invoke(null), 0) ?: return null
        fun field(name: String) = display.javaClass.getField(name).getInt(display)
        val width = field("logicalWidth")
        val height = field("logicalHeight")
        val density = field("logicalDensityDpi") / 160f
        if (density <= 0 || minOf(width, height) / density !in 300f..599f) return null
        return Rect(0, 0, width, height - (16 * density).roundToInt())
    }

    private var fadeStart = 0L
    private val fade = object : Runnable {
        override fun run() {
            val remaining = 1f - (SystemClock.uptimeMillis() - fadeStart) / 150f
            if (remaining > 0f && crop != null) {
                render(remaining)
                handler.postDelayed(this, 16)
            } else {
                render()
            }
        }
    }

    fun setHidden(value: Boolean, animate: Boolean = false) {
        handler.removeCallbacks(fade)
        val enteringApp = animate && value && !hidden
        hidden = value
        if (enteringApp) {
            fadeStart = SystemClock.uptimeMillis()
            fade.run()
        } else {
            render()
        }
    }

    private fun render(fadeAlpha: Float? = null) {
        val target = surface ?: return
        if (Build.VERSION.SDK_INT < 33 || !target.isValid) return
        SurfaceControl.Transaction().use {
            // Reset alpha after the fade so back gestures remain visible above the crop.
            it.setAlpha(target, fadeAlpha ?: 1f)
                .setCrop(target, if (hidden && fadeAlpha == null) crop else null).apply()
        }
    }

    fun close() {
        handler.removeCallbacks(refresh)
        runCatching { setHidden(false) }.onFailure { Log.w(TAG, "Cannot restore layer", it) }
        surface?.release()
        surface = null
        if (registered) {
            registered = false
            controller.javaClass.getMethod("unregisterOrganizer", organizer).invoke(controller, observer)
        }
    }

    private companion object {
        const val TAG = "HideNavLayer"
    }
}
