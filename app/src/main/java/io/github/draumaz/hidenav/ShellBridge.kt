package io.github.draumaz.hidenav

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.util.Log
import io.github.draumaz.hidenav.overlay.TouchZone
import io.github.draumaz.hidenav.shell.HideNavUserService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

enum class ShizukuState { NOT_RUNNING, NEEDS_PERMISSION, CONNECTING, READY, UNSUPPORTED }

/**
 * Owns the connection to the shell-side [HideNavUserService] and keeps the device in sync
 * with [Prefs]: the disable flag lives in the service, the touch zone lives in this process.
 */
class ShellBridge(private val context: Context, private val prefs: Prefs) {

    private val _state = MutableStateFlow(ShizukuState.NOT_RUNNING)
    val state: StateFlow<ShizukuState> = _state.asStateFlow()

    private val _nativeGestures = MutableStateFlow(false)
    val nativeGestures = _nativeGestures.asStateFlow()
    private val refreshCount = MutableStateFlow(0)
    private val _service = MutableStateFlow<IHideNavService?>(null)
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val touchZone = TouchZone(context) { _service.value }

    /** From the shell service, while "show outside apps" is on; null until first report. */
    private val appInFront = MutableStateFlow<Boolean?>(null)
    private val foregroundListener = object : IForegroundListener.Stub() {
        override fun onAppInFrontChanged(appInFront: Boolean) {
            main.post {
                val service = listeningTo ?: return@post
                if (_service.value !== service || _nativeGestures.value) return@post
                this@ShellBridge.appInFront.value = appInFront
                apply(service, prefs.settings.value, appInFront)
            }
        }
    }
    /** The service [foregroundListener] is registered with, if any. */
    private var listeningTo: IHideNavService? = null
    /** The last service we synced [IHideNavService.setShowOnHome] to, and the value sent. */
    private var showOnHomeService: IHideNavService? = null
    private var lastShowOnHome = false
    /** Handed to the service so it can tell when this process dies and restart it. */
    private val appToken = android.os.Binder()
    /** The service that's watching [appToken], if any. */
    private var watchedBy: IHideNavService? = null
    /** Whether we've asked the current shell service to grant Doze / background exemption. */
    private var exemptedBy: IHideNavService? = null
    /** Service currently running an async [IHideNavService.grantBackgroundExemption] call. */
    private var exemptingFor: IHideNavService? = null
    /** Service we've already tried [IHideNavService.grantOverlayPermission] with. */
    private var overlayAttemptedFor: IHideNavService? = null
    /** Whether a bindUserService call is currently in flight. */
    private var binding = false
    private val bindTimeout = Runnable {
        if (binding && _service.value == null) {
            binding = false
            refresh()
        }
    }
    /** Whether the foreground keep-alive service should currently be running. */
    @Volatile private var wantKeepAlive = false
    private var keepAliveStarted = false
    /** Whether the pill should be hidden right now; checked again once [TouchZone.coverPill] is done. */
    private var wantHidden = false
    private var covering = false

    private val args = Shizuku.UserServiceArgs(ComponentName(context, HideNavUserService::class.java))
        // Daemon: the service (and with it the hidden pill) outlives this app's process.
        .daemon(true)
        .processNameSuffix("shell")
        .tag("hidenav")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
            main.post {
                binding = false
                main.removeCallbacks(bindTimeout)
                if (binder == null || !binder.pingBinder()) {
                    refresh()
                    return@post
                }
                _service.value = IHideNavService.Stub.asInterface(binder)
                _state.value = ShizukuState.READY
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            main.post {
                binding = false
                main.removeCallbacks(bindTimeout)
                _service.value = null
                refresh()
            }
        }
    }

    fun start() {
        KeepAliveService.onStopped = { main.post { keepAliveStarted = false } }
        Shizuku.addBinderReceivedListenerSticky { main.post(::refresh) }
        Shizuku.addBinderDeadListener {
            main.post {
                binding = false
                main.removeCallbacks(bindTimeout)
                _service.value = null
                refresh()
            }
        }
        Shizuku.addRequestPermissionResultListener { _, _ ->
            main.post(::refresh)
        }
        scope.launch {
            combine(_service, prefs.settings, refreshCount) { service, settings, _ -> service to settings }
                .collect { (service, settings) ->
                    val native = service != null && withContext(Dispatchers.IO) {
                        runCatching { service.configureNative(settings.hidePill, settings.showOnHome) }
                            .onFailure { Log.w(TAG, "Native configuration failed", it) }
                            .getOrDefault(false)
                    }
                    if (_service.value !== service || prefs.settings.value != settings) return@collect
                    _nativeGestures.value = native
                    if (native) {
                        stopKeepAlive()
                        touchZone.hide()
                    } else {
                        apply(service, settings, appInFront.value)
                    }
                }
        }
    }

    fun requestPermission() {
        if (Shizuku.pingBinder() && !Shizuku.isPreV11()) Shizuku.requestPermission(REQUEST_CODE)
    }

    private fun onServiceDead(service: IHideNavService) {
        if (_service.value === service) {
            _service.value = null
            refresh()
        }
    }

    /** Re-reads Shizuku's state; called on binder events and whenever the UI resumes. */
    fun refresh() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(::refresh)
            return
        }
        val current = _service.value
        val liveService = current?.takeIf { runCatching { it.asBinder().pingBinder() }.getOrDefault(false) }
        if (current != null && liveService == null) {
            _service.value = null
        }
        val next = when {
            !Shizuku.pingBinder() -> ShizukuState.NOT_RUNNING
            Shizuku.isPreV11() -> ShizukuState.UNSUPPORTED
            Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED -> ShizukuState.NEEDS_PERMISSION
            liveService != null -> ShizukuState.READY
            else -> {
                if (!binding) {
                    binding = true
                    val bound = runCatching { Shizuku.bindUserService(args, connection) }
                        .onFailure { Log.w(TAG, "bindUserService failed", it) }
                        .isSuccess
                    if (bound) {
                        main.removeCallbacks(bindTimeout)
                        main.postDelayed(bindTimeout, BIND_TIMEOUT_MS)
                    } else {
                        binding = false
                    }
                }
                if (binding || Shizuku.pingBinder()) ShizukuState.CONNECTING else ShizukuState.NOT_RUNNING
            }
        }
        if (next != ShizukuState.READY && next != ShizukuState.CONNECTING) {
            binding = false
            main.removeCallbacks(bindTimeout)
            _service.value = null
            _state.value = next
            stopKeepAlive()
            return
        }
        _state.value = next
        if (liveService != null) {
            overlayAttemptedFor = null
            refreshCount.value++
        }
    }

    private fun apply(service: IHideNavService?, settings: Settings, appInFront: Boolean?) {
        val showOnHome = settings.hidePill && settings.showOnHome
        val needed = showOnHome || (settings.hidePill && settings.keepCircleToSearch)
        if (!needed) {
            stopKeepAlive()
        }
        if (service == null) {
            listeningTo = null
            showOnHomeService = null
            watchedBy = null
            exemptedBy = null
            exemptingFor = null
            overlayAttemptedFor = null
            wantHidden = false
            covering = false
            this.appInFront.value = null
            touchZone.hide()
            return
        }
        // Keep the process alive with a special-use foreground service + battery exemption,
        // and have the shell service respawn it if the system still kills it.
        if (needed) {
            wantKeepAlive = true
            ensureKeepAlive(service)
        }
        if (needed != (watchedBy === service)) {
            try {
                service.watchApp(if (needed) appToken else null, context.packageName)
                watchedBy = if (needed) service else null
            } catch (_: DeadObjectException) {
                onServiceDead(service)
                return
            } catch (e: Exception) {
                Log.w(TAG, "watchApp failed", e)
            }
        }
        if (showOnHomeService !== service || lastShowOnHome != showOnHome) {
            try {
                service.setShowOnHome(showOnHome)
                showOnHomeService = service
                lastShowOnHome = showOnHome
            } catch (_: DeadObjectException) {
                onServiceDead(service)
                return
            } catch (e: Exception) {
                Log.w(TAG, "setShowOnHome failed", e)
            }
        }
        if (showOnHome != (listeningTo === service)) {
            try {
                if (showOnHome) {
                    this.appInFront.value = null
                    service.setForegroundListener(foregroundListener)
                    listeningTo = service
                } else {
                    service.setForegroundListener(null)
                    listeningTo = null
                    this.appInFront.value = null
                }
            } catch (_: DeadObjectException) {
                onServiceDead(service)
                return
            } catch (e: Exception) {
                Log.w(TAG, "setForegroundListener failed", e)
            }
        }

        if (needed) {
            if (AndroidSettings.canDrawOverlays(context)) {
                touchZone.show()
            } else {
                requestOverlayPermission(service)
            }
        } else {
            touchZone.hide()
        }

        // Wait for the immediate onAppInFrontChanged callback so startup/respawn on Home or
        // the lock screen doesn't briefly hide and un-hide the pill.
        if (showOnHome && (appInFront == null || listeningTo !== service)) {
            touchZone.interactive = false
            return
        }

        val hide = settings.hidePill && (!showOnHome || appInFront == true)
        wantHidden = hide

        // The strip draws the hand-over animation, and with Circle to Search kept it takes
        // touches too, but only while the pill (and Launcher's own long press) is gone.
        touchZone.interactive = hide && settings.keepCircleToSearch

        if (!hide) touchZone.uncover()
        val hidden = try {
            service.isPillHidden
        } catch (_: DeadObjectException) {
            onServiceDead(service)
            return
        } catch (e: Exception) {
            Log.w(TAG, "isPillHidden failed", e)
            return
        }
        when {
            hide == hidden -> Unit
            // Going into an app: fade the pill out the way a Circle to Search hold ends.
            hide && showOnHome -> if (!covering) {
                covering = true
                touchZone.coverPill {
                    covering = false
                    if (wantHidden && _service.value === service) setPillHidden(service, true)
                }
            }
            hide -> setPillHidden(service, true)
            else -> setPillHidden(service, false)
        }
    }

    private fun setPillHidden(service: IHideNavService, hidden: Boolean) {
        try {
            service.setPillHidden(hidden)
        } catch (_: DeadObjectException) {
            onServiceDead(service)
        } catch (e: Exception) {
            Log.w(TAG, "setPillHidden failed", e)
        }
    }

    private fun ensureKeepAlive(service: IHideNavService) {
        if (exemptedBy === service) {
            if (!keepAliveStarted) {
                keepAliveStarted = KeepAliveService.start(context)
            }
            return
        }
        if (exemptingFor === service) return
        exemptingFor = service
        scope.launch(Dispatchers.IO) {
            val granted = try {
                service.grantBackgroundExemption(context.packageName)
            } catch (_: DeadObjectException) {
                main.post {
                    if (exemptingFor === service) exemptingFor = null
                    onServiceDead(service)
                }
                return@launch
            } catch (e: Exception) {
                Log.w(TAG, "grantBackgroundExemption failed", e)
                false
            }
            main.post {
                if (exemptingFor === service) exemptingFor = null
                if (granted && _service.value === service) {
                    exemptedBy = service
                }
                if (wantKeepAlive && !keepAliveStarted) {
                    keepAliveStarted = KeepAliveService.start(context)
                }
            }
        }
    }

    private fun stopKeepAlive() {
        wantKeepAlive = false
        keepAliveStarted = false
        KeepAliveService.stop(context)
    }

    private fun requestOverlayPermission(service: IHideNavService) {
        if (overlayAttemptedFor === service) return
        overlayAttemptedFor = service
        scope.launch(Dispatchers.IO) {
            val granted = try {
                service.grantOverlayPermission(context.packageName)
            } catch (_: DeadObjectException) {
                main.post { onServiceDead(service) }
                return@launch
            } catch (e: Exception) {
                Log.w(TAG, "grantOverlayPermission failed", e)
                false
            }
            main.post {
                if (_service.value === service && (granted || AndroidSettings.canDrawOverlays(context))) {
                    apply(service, prefs.settings.value, appInFront.value)
                }
            }
        }
    }

    private companion object {
        const val TAG = "HideNav"
        const val REQUEST_CODE = 7
        const val BIND_TIMEOUT_MS = 5_000L
    }
}
