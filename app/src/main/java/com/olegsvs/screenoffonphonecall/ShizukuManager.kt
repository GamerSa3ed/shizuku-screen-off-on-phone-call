package com.olegsvs.screenoffonphonecall

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.olegsvs.screenoffonphonecall.diag.DiagLog
import com.olegsvs.screenoffonphonecall.service.ScreenOffUserService
import rikka.shizuku.Shizuku
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Manages Shizuku connection and UserService binding.
 *
 * The binding can drop on its own: Shizuku's process is a shell process that the system may kill,
 * the user service dies with the client process, and crDroid/OnePlus battery handling is happy to
 * kill both. So this class never assumes a binding stays: it re-binds on every binder-received
 * event, on every disconnect, and on demand from the service watchdog, with a growing delay so a
 * dead Shizuku is not hammered.
 */
class ShizukuManager private constructor() {

    companion object {
        private const val TAG = "ShizukuManager"

        // Delay before each re-bind attempt, in milliseconds; the last value repeats.
        private val REBIND_DELAYS_MS = longArrayOf(1_000L, 2_000L, 5_000L, 10_000L, 30_000L)

        // If neither callback arrives after a bind attempt, try again.
        private const val BIND_TIMEOUT_MS = 10_000L

        @Volatile
        private var instance: ShizukuManager? = null

        fun getInstance(): ShizukuManager {
            return instance ?: synchronized(this) {
                instance ?: ShizukuManager().also { instance = it }
            }
        }
    }

    interface ShizukuStateListener {
        fun onShizukuAvailable()
        fun onShizukuUnavailable()
        fun onPermissionGranted()
        fun onPermissionDenied()
        fun onServiceConnected()
        fun onServiceDisconnected()
    }

    private val listeners = CopyOnWriteArrayList<ShizukuStateListener>()
    private val pendingActions = CopyOnWriteArrayList<(IScreenOffService) -> Unit>()

    @Volatile
    private var screenOffService: IScreenOffService? = null

    @Volatile
    private var isBinderAlive = false

    @Volatile
    private var isServiceBound = false

    @Volatile
    private var bindingInProgress = false

    @Volatile
    private var initialized = false

    private var rebindAttempt = 0
    private val handler = Handler(Looper.getMainLooper())

    private val rebindRunnable = Runnable { attemptBind("scheduled") }
    private val bindTimeoutRunnable = Runnable {
        if (bindingInProgress && !isServiceBound) {
            bindingInProgress = false
            DiagLog.add("shizuku bind timed out, will retry")
            scheduleBind()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Binder received")
        isBinderAlive = true
        rebindAttempt = 0
        DiagLog.add("shizuku binder received")
        listeners.forEach { it.onShizukuAvailable() }
        // Shizuku is back (or was already there at startup): bind without waiting for anything else.
        scheduleBind(0L)
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.i(TAG, "Binder dead")
        isBinderAlive = false
        screenOffService = null
        isServiceBound = false
        bindingInProgress = false
        DiagLog.add("shizuku binder dead")
        listeners.forEach { it.onShizukuUnavailable() }
        // Keep trying: the binder-received listener fires when Shizuku comes back, but if that
        // event is missed on this device the retries below are the only way back.
        scheduleBind()
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            Log.i(TAG, "Permission result: requestCode=$requestCode, grantResult=$grantResult")
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                DiagLog.add("shizuku permission granted")
                listeners.forEach { it.onPermissionGranted() }
                scheduleBind(0L)
            } else {
                DiagLog.add("shizuku permission denied")
                listeners.forEach { it.onPermissionDenied() }
            }
        }

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(BuildConfig.APPLICATION_ID, ScreenOffUserService::class.java.name)
    )
        .daemon(false)
        .processNameSuffix("screen_off_service")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            Log.i(TAG, "UserService connected: $name")
            bindingInProgress = false
            handler.removeCallbacks(bindTimeoutRunnable)
            if (binder != null && binder.pingBinder()) {
                screenOffService = IScreenOffService.Stub.asInterface(binder)
                isServiceBound = true
                rebindAttempt = 0
                DiagLog.add("shizuku user service connected")
                listeners.forEach { it.onServiceConnected() }

                // Execute pending actions
                pendingActions.forEach { action ->
                    screenOffService?.let { service ->
                        try {
                            action(service)
                        } catch (e: Exception) {
                            Log.e(TAG, "Error executing pending action", e)
                        }
                    }
                }
                pendingActions.clear()
            } else {
                DiagLog.add("shizuku user service binder not alive")
                scheduleBind()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.i(TAG, "UserService disconnected: $name")
            screenOffService = null
            isServiceBound = false
            bindingInProgress = false
            DiagLog.add("shizuku user service disconnected")
            listeners.forEach { it.onServiceDisconnected() }
            scheduleBind()
        }
    }

    fun init() {
        if (initialized) return
        initialized = true
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        Log.i(TAG, "Listeners registered")
    }

    fun destroy() {
        handler.removeCallbacks(rebindRunnable)
        handler.removeCallbacks(bindTimeoutRunnable)
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        initialized = false
    }

    fun addListener(listener: ShizukuStateListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: ShizukuStateListener) {
        listeners.remove(listener)
    }

    fun isShizukuAvailable(): Boolean {
        return try {
            isBinderAlive && !Shizuku.isPreV11()
        } catch (e: Exception) {
            false
        }
    }

    fun hasPermission(): Boolean {
        return try {
            isShizukuAvailable() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }
    }

    fun requestPermission(requestCode: Int) {
        if (!isShizukuAvailable()) {
            Log.e(TAG, "Shizuku not available")
            return
        }

        if (Shizuku.shouldShowRequestPermissionRationale()) {
            Log.w(TAG, "User denied permission permanently")
            listeners.forEach { it.onPermissionDenied() }
            return
        }

        Shizuku.requestPermission(requestCode)
    }

    /** Binds now if that is possible; safe to call as often as you like. */
    fun ensureConnected() {
        if (isServiceConnected()) return
        if (!hasPermission()) return
        scheduleBind(0L)
    }

    fun bindService() {
        if (!hasPermission()) {
            Log.e(TAG, "No Shizuku permission")
            return
        }
        if (bindingInProgress || isServiceBound) return

        try {
            if (Shizuku.getVersion() < 10) {
                Log.e(TAG, "Shizuku version too old")
                return
            }
            bindingInProgress = true
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
            handler.removeCallbacks(bindTimeoutRunnable)
            handler.postDelayed(bindTimeoutRunnable, BIND_TIMEOUT_MS)
            Log.i(TAG, "Binding UserService...")
        } catch (e: Exception) {
            bindingInProgress = false
            Log.e(TAG, "Failed to bind UserService", e)
            DiagLog.add("shizuku bind failed: ${e.message}")
            scheduleBind()
        }
    }

    private fun scheduleBind(delayMs: Long = -1L) {
        val delay = if (delayMs >= 0L) delayMs else nextDelay()
        handler.removeCallbacks(rebindRunnable)
        handler.postDelayed(rebindRunnable, delay)
    }

    private fun nextDelay(): Long {
        val index = rebindAttempt.coerceAtMost(REBIND_DELAYS_MS.size - 1)
        rebindAttempt++
        return REBIND_DELAYS_MS[index]
    }

    private fun attemptBind(reason: String) {
        if (isServiceConnected()) return
        if (!hasPermission()) {
            // Shizuku itself is gone. Nothing to bind to; the binder-received event brings us back.
            Log.i(TAG, "Rebind skipped ($reason): no Shizuku permission or binder")
            return
        }
        DiagLog.add("shizuku rebind attempt ${rebindAttempt.coerceAtLeast(1)} ($reason)")
        bindService()
    }

    fun unbindService() {
        try {
            if (isServiceBound) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
                Log.i(TAG, "UserService unbound")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to unbind UserService", e)
        }
        screenOffService = null
        isServiceBound = false
        bindingInProgress = false
    }

    fun isServiceConnected(): Boolean = isServiceBound && screenOffService != null

    fun getService(): IScreenOffService? = screenOffService

    /**
     * Execute action with service, or queue it if not yet connected
     */
    fun executeWithService(action: (IScreenOffService) -> Unit) {
        val service = screenOffService
        if (service != null) {
            try {
                action(service)
            } catch (e: Exception) {
                Log.e(TAG, "Error executing action", e)
            }
        } else {
            Log.w(TAG, "Service not connected, queueing action")
            pendingActions.add(action)

            // Try to bind if we have permission
            if (hasPermission() && !isServiceBound) {
                scheduleBind(0L)
            }
        }
    }

    fun getShizukuUid(): Int {
        return try {
            Shizuku.getUid()
        } catch (e: Exception) {
            -1
        }
    }

    fun getShizukuVersion(): Int {
        return try {
            Shizuku.getVersion()
        } catch (e: Exception) {
            -1
        }
    }
}
