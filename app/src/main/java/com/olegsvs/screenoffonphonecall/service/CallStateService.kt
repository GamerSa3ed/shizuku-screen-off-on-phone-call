package com.olegsvs.screenoffonphonecall.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.telephony.PhoneStateListener
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.olegsvs.screenoffonphonecall.MainActivity
import com.olegsvs.screenoffonphonecall.R
import com.olegsvs.screenoffonphonecall.ShizukuManager
import com.olegsvs.screenoffonphonecall.diag.DiagLog
import com.olegsvs.screenoffonphonecall.motion.AtEarDetector
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Foreground service that turns the screen off while a call is going on.
 *
 * Three independent detection paths, each with its own switch:
 *  1. Cellular call state - TelephonyCallback (Android 12+) or PhoneStateListener below, registered
 *     on the default TelephonyManager and on every active subscription, because a callback on the
 *     default-subscription instance never reports calls on the other SIM.
 *  2. VoIP call - AudioManager mode MODE_IN_COMMUNICATION, polled once a second. This is what
 *     WhatsApp and other VoIP calls set; they never reach telephony call state.
 *  3. WhatsApp audio playback (a voice note or anything else playing in WhatsApp) - the active
 *     playback configurations, queried through the Shizuku UserService because a normal app only
 *     receives anonymized copies without the player's package name.
 *
 * Screen rules:
 *  - The service never wakes the screen. Waking is the user's power button.
 *  - While a call is active, if the screen comes back on for any reason it is turned off again
 *    after a short delay, so a momentary false "call ended" cannot leave it on for the rest of
 *    the call.
 *  - A call counts as over only after several consecutive polls with no source active.
 */
class CallStateService : Service() {

    companion object {
        private const val TAG = "CallStateService"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "call_state_service"

        // How often the poller looks at audio mode, screen state and playback state
        private const val POLL_INTERVAL_MS = 1000L

        // How many polls between Shizuku link checks (10 x 1 s)
        private const val WATCHDOG_TICKS = 10

        // Consecutive polls of audio activity needed before a call counts as started
        private const val START_CONFIRM_POLLS = 2

        // Consecutive polls with no active source before a call counts as over
        private const val END_CONFIRM_POLLS = 5

        // Delay before the screen is turned off again during an active call
        private const val SCREEN_REASSERT_DELAY_MS = 2500L

        const val PREFS_NAME = "app_prefs"
        private const val KEY_LAST_EVENT = "last_call_event"

        const val KEY_ENABLE_CELLULAR = "enable_cellular"
        const val KEY_ENABLE_VOIP = "enable_voip"
        const val KEY_ENABLE_PLAYBACK = "enable_playback"

        const val DEFAULT_ENABLE_CELLULAR = true
        const val DEFAULT_ENABLE_VOIP = true
        const val DEFAULT_ENABLE_PLAYBACK = true

        const val KEY_MOTION_GATING = "motion_gating"
        const val KEY_BLUNT = "blunt_screen_off"
        const val KEY_ANGLE_DEG = "motion_angle_deg"
        const val KEY_LIGHT_LUX = "motion_light_lux"

        const val DEFAULT_MOTION_GATING = true
        const val DEFAULT_BLUNT = false

        const val MOTION_IDLE = "idle"
        const val MOTION_AT_EAR = "at_ear"
        const val MOTION_NOT_AT_EAR = "not_at_ear"

        private const val PKG_WHATSAPP = "com.whatsapp"
        private const val PKG_WHATSAPP_BUSINESS = "com.whatsapp.w4b"

        // AudioPlaybackConfiguration.PLAYER_STATE_STARTED
        private const val PLAYER_STATE_STARTED = 2

        // A voice note must stay playing for this many polls before the screen goes off,
        // so a two-second note does not flicker the screen
        private const val PLAYBACK_CONFIRM_POLLS = 3

        private const val SRC_CELLULAR = "cellular call state"
        private const val SRC_VOIP = "VoIP audio mode (MODE_IN_COMMUNICATION)"
        private const val SRC_PLAYBACK = "WhatsApp audio playback"

        @Volatile
        private var lastEventText: String? = null

        @Volatile
        private var motionState: String = MOTION_IDLE
        private val statusListeners = CopyOnWriteArrayList<(String) -> Unit>()

        fun start(context: Context) {
            val intent = Intent(context, CallStateService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, CallStateService::class.java)
            context.stopService(intent)
        }

        /** Last detection reported by the service, or null if it has not reported anything yet. */
        fun currentStatus(): String? = lastEventText

        /** What the motion detector thinks right now: idle, at_ear or not_at_ear. */
        fun currentMotionState(): String = motionState

        fun addStatusListener(listener: (String) -> Unit) {
            statusListeners.add(listener)
            lastEventText?.let { listener(it) }
        }

        fun removeStatusListener(listener: (String) -> Unit) {
            statusListeners.remove(listener)
        }
    }

    private var telephonyManager: TelephonyManager? = null
    private var phoneStateListener: PhoneStateListener? = null
    private val telephonyCallbacks = LinkedHashMap<String, TelephonyCallback>()
    private val telephonyManagers = LinkedHashMap<String, TelephonyManager>()
    private val telephonyStates = HashMap<String, Int>()

    private var audioManager: AudioManager? = null
    private var powerManager: PowerManager? = null
    private var pollHandler: Handler? = null

    private val stateLock = Any()
    private var isInCall = false
    private var callLabel = ""
    private var cellularActive = false
    private var voipActive = false
    private var playbackActive = false

    private var audioActiveStreak = 0
    private var atEarDetector: AtEarDetector? = null
    private var lastPlaybackLog: String? = null
    private var watchdogTick = 0
    private var lastShizukuConnected = true
    private var playbackStreak = 0
    private var endStreak = 0

    private var reassertPending = false

    private var notificationText: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Service created")

        createNotificationChannel()
        notificationText = getString(R.string.status_waiting_for_call)
        startForeground(NOTIFICATION_ID, createNotification())

        setupPhoneStateListener()
        startPolling()

        // The service can be restarted by the system long after the activity is gone, so the
        // Shizuku listeners have to be installed here too, not only in MainActivity.
        val shizuku = ShizukuManager.getInstance()
        shizuku.init()
        if (shizuku.hasPermission()) {
            shizuku.ensureConnected()
            lastShizukuConnected = shizuku.isServiceConnected()
            DiagLog.add("service start: shizuku connected=$lastShizukuConnected")
        } else {
            lastShizukuConnected = false
            DiagLog.add(
                "service start: no Shizuku permission " +
                    "(available=${shizuku.isShizukuAvailable()})"
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "Service started")
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "Service destroyed")
        stopPolling()
        removePhoneStateListener()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(channel)
    }

    private fun createNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(notificationText.ifEmpty { getString(R.string.notification_text) })
            .setSmallIcon(R.drawable.ic_phone)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(text: String) {
        notificationText = text
        try {
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.notify(NOTIFICATION_ID, createNotification())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update notification", e)
        }
    }

    /**
     * Reports what the service is doing right now: the last detection, its source,
     * and whether the screen was turned off. Shown in the notification and in the UI.
     */
    private fun publishEvent(text: String) {
        Log.i(TAG, "Event: $text")
        lastEventText = text
        try {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY_LAST_EVENT, text).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to store last event", e)
        }
        statusListeners.forEach { listener ->
            try {
                listener(text)
            } catch (e: Exception) {
                Log.e(TAG, "Status listener failed", e)
            }
        }
        updateNotification(text)
    }

    /**
     * Keeps the Shizuku link alive on its own. Every ten seconds it checks the binding and asks
     * for a rebind when it is gone, so a killed user service or a restarted Shizuku recovers
     * without the user touching anything.
     */
    private fun checkShizukuLink() {
        val shizuku = ShizukuManager.getInstance()
        shizuku.init()
        val connected = shizuku.isServiceConnected()
        if (connected) {
            if (!lastShizukuConnected) {
                lastShizukuConnected = true
                DiagLog.add("shizuku link up again")
                updateNotification(getString(R.string.status_waiting_for_call))
            }
            return
        }
        if (lastShizukuConnected) {
            lastShizukuConnected = false
            DiagLog.add(
                "shizuku link down (binder=${shizuku.isShizukuAvailable()}, " +
                    "permission=${shizuku.hasPermission()})"
            )
            updateNotification(
                if (shizuku.hasPermission()) {
                    getString(R.string.status_rebinding)
                } else {
                    getString(R.string.status_shizuku_gone)
                }
            )
        }
        if (shizuku.hasPermission()) {
            shizuku.ensureConnected()
        }
    }

    // ---------------------------------------------------------------- switches

    private fun cellularEnabled(): Boolean = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .getBoolean(KEY_ENABLE_CELLULAR, DEFAULT_ENABLE_CELLULAR)

    private fun voipEnabled(): Boolean = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .getBoolean(KEY_ENABLE_VOIP, DEFAULT_ENABLE_VOIP)

    private fun playbackEnabled(): Boolean = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .getBoolean(KEY_ENABLE_PLAYBACK, DEFAULT_ENABLE_PLAYBACK)

    private fun bluntMode(): Boolean = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .getBoolean(KEY_BLUNT, DEFAULT_BLUNT)

    // ---------------------------------------------------------------- telephony path

    private fun setupPhoneStateListener() {
        telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "READ_PHONE_STATE permission not granted, call state listener not registered")
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            registerTelephonyCallbacks()
        } else {
            setupLegacyPhoneStateListener()
        }
    }

    /**
     * Registers a call state callback on the default TelephonyManager and on one
     * TelephonyManager per active subscription. On a dual-SIM phone the default instance
     * only reports the default subscription, so calls on the other SIM are invisible to it.
     */
    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerTelephonyCallbacks() {
        val base = telephonyManager ?: return
        if (telephonyCallbacks.isNotEmpty()) return

        val targets = LinkedHashMap<String, TelephonyManager>()
        targets["default"] = base
        for (subId in activeSubscriptionIds()) {
            try {
                targets["sub $subId"] = base.createForSubscriptionId(subId)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create TelephonyManager for sub $subId", e)
            }
        }

        for ((label, manager) in targets) {
            val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    handleTelephonyCallState(label, state)
                }
            }
            try {
                manager.registerTelephonyCallback(mainExecutor, callback)
                telephonyCallbacks[label] = callback
                telephonyManagers[label] = manager
                Log.i(TAG, "TelephonyCallback registered ($label)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to register TelephonyCallback ($label)", e)
            }
        }

        Log.i(TAG, "Call state listeners active: ${telephonyCallbacks.keys}")
    }

    private fun activeSubscriptionIds(): List<Int> {
        return try {
            val subscriptionManager =
                getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            subscriptionManager?.activeSubscriptionInfoList
                ?.map { it.subscriptionId }
                ?.distinct()
                ?: emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read active subscriptions", e)
            emptyList()
        }
    }

    @Suppress("DEPRECATION")
    private fun setupLegacyPhoneStateListener() {
        phoneStateListener = object : PhoneStateListener() {
            @Deprecated("Deprecated in API 31")
            override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                handleTelephonyCallState("legacy", state)
            }
        }

        try {
            telephonyManager?.listen(phoneStateListener, PhoneStateListener.LISTEN_CALL_STATE)
            Log.i(TAG, "PhoneStateListener registered")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register PhoneStateListener", e)
        }
    }

    /**
     * Keeps the last state per subscription instead of one global flag: with two SIMs, one SIM
     * reporting idle must not clear a call that is still up on the other SIM.
     */
    private fun handleTelephonyCallState(label: String, state: Int) {
        Log.i(TAG, "Call state changed: $state (${getStateName(state)}) from $label")
        synchronized(telephonyStates) {
            telephonyStates[label] = state
        }
    }

    private fun telephonyOffHook(): Boolean = synchronized(telephonyStates) {
        telephonyStates.values.any { it == TelephonyManager.CALL_STATE_OFFHOOK }
    }

    private fun removePhoneStateListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            for ((label, callback) in telephonyCallbacks) {
                try {
                    telephonyManagers[label]?.unregisterTelephonyCallback(callback)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to unregister TelephonyCallback ($label)", e)
                }
            }
            telephonyCallbacks.clear()
            telephonyManagers.clear()
        } else {
            @Suppress("DEPRECATION")
            telephonyManager?.listen(phoneStateListener, PhoneStateListener.LISTEN_NONE)
        }
    }

    // ---------------------------------------------------------------- poller

    private fun startPolling() {
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (audioManager == null) {
            Log.e(TAG, "AudioManager unavailable, audio mode path disabled")
        }
        val handler = Handler(Looper.getMainLooper())
        pollHandler = handler
        handler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
        Log.i(TAG, "Polling started (every $POLL_INTERVAL_MS ms)")
    }

    private fun stopPolling() {
        pollHandler?.removeCallbacksAndMessages(null)
        pollHandler = null
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            try {
                poll()
            } catch (e: Exception) {
                Log.e(TAG, "Poll failed", e)
            }
            pollHandler?.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    private fun poll() {
        // If the call state listeners could not be registered at startup (permission granted
        // after the service started), try again instead of staying deaf for the whole session.
        if (telephonyCallbacks.isEmpty() && phoneStateListener == null &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE)
            == PackageManager.PERMISSION_GRANTED) {
            registerTelephonyCallbacks()
        }

        watchdogTick++
        if (watchdogTick >= WATCHDOG_TICKS) {
            watchdogTick = 0
            checkShizukuLink()
        }

        val cellular = cellularEnabled()
        val voip = voipEnabled()
        val playback = playbackEnabled()

        val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        val audioInCall = mode == AudioManager.MODE_IN_CALL
        val audioInCommunication = mode == AudioManager.MODE_IN_COMMUNICATION
        if (audioInCall || audioInCommunication) {
            audioActiveStreak++
        } else {
            audioActiveStreak = 0
        }
        // Once a call is running, a single poll is enough to keep the audio path alive; the
        // longer end-of-call confirmation below is what protects against a momentary blip.
        val audioConfirmed = if (isInCall) {
            audioInCall || audioInCommunication
        } else {
            audioActiveStreak >= START_CONFIRM_POLLS
        }

        val telephony = cellular && telephonyOffHook()
        val cellularNow = cellular && (telephony || (audioConfirmed && audioInCall))
        val voipNow = voip && audioConfirmed && audioInCommunication
        if (playback && whatsAppPlaybackActive()) {
            playbackStreak++
        } else {
            playbackStreak = 0
        }
        val playbackNow = playback && playbackStreak >= PLAYBACK_CONFIRM_POLLS

        synchronized(stateLock) {
            cellularActive = cellularNow
            voipActive = voipNow
            playbackActive = playbackNow

            val anyActive = cellularNow || voipNow || playbackNow

            if (!isInCall && anyActive) {
                isInCall = true
                endStreak = 0
                callLabel = buildLabel(cellularNow, voipNow, playbackNow)
                publishEvent(getString(R.string.event_call_started, callLabel))
                startScreenHandling(cellularNow || voipNow)
            } else if (isInCall) {
                if (anyActive) {
                    endStreak = 0
                } else {
                    endStreak++
                    if (endStreak >= END_CONFIRM_POLLS) {
                        endCall()
                        return
                    }
                }
            }
        }

        if (isInCall) {
            keepScreenOff()
        }
    }

    private fun buildLabel(cellular: Boolean, voip: Boolean, playback: Boolean): String {
        val parts = mutableListOf<String>()
        if (cellular) parts.add(SRC_CELLULAR)
        if (voip) parts.add(SRC_VOIP)
        if (playback) parts.add(SRC_PLAYBACK)
        return if (parts.isEmpty()) SRC_CELLULAR else parts.joinToString(", ")
    }

    /** Ends the call: no wake-up, just reset for the next one. Caller holds stateLock. */
    private fun endCall() {
        isInCall = false
        endStreak = 0
        audioActiveStreak = 0
        playbackStreak = 0
        reassertPending = false
        stopScreenHandling()
        pollHandler?.removeCallbacks(reassertRunnable)
        DiagLog.add("call end sw=${activeSwitchLabel()} label=$callLabel screen=${screenWord()}")
        publishEvent(getString(R.string.event_call_ended, callLabel))
        callLabel = ""
    }

    // ---------------------------------------------------------------- at-ear gating

    /**
     * Decides how the screen is driven for this call: motion gating (screen off only at the ear)
     * for calls, or a plain blank for playback. Falls back to the blunt behaviour when the phone
     * has no accelerometer/light sensor or the user asked for it.
     */
    private fun startScreenHandling(callType: Boolean) {
        val switch = activeSwitchLabel()
        if (!callType) {
            val result = turnScreenOffNow("playback")
            DiagLog.add("start sw=$switch blank for playback: $result")
            return
        }
        if (bluntMode()) {
            val result = turnScreenOffNow("blunt")
            DiagLog.add("start sw=$switch blunt mode: $result")
            return
        }
        val detector = atEarDetector ?: AtEarDetector(this).also { atEarDetector = it }
        if (!detector.hasSensors) {
            val result = turnScreenOffNow("no sensors")
            DiagLog.add("start sw=$switch no motion sensors, blanked whole call: $result")
            return
        }
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        detector.angleThresholdDeg =
            prefs.getFloat(KEY_ANGLE_DEG, AtEarDetector.DEFAULT_ANGLE_DEG)
        detector.lightThresholdLux =
            prefs.getFloat(KEY_LIGHT_LUX, AtEarDetector.DEFAULT_LIGHT_LUX)
        detector.listener = object : AtEarDetector.Listener {
            override fun onAtEarChanged(atEar: Boolean) {
                handleAtEarChanged(atEar)
            }
        }
        detector.start()
        DiagLog.add(
            "start sw=$switch motion gating: angle=${fmt(detector.angleThresholdDeg.toDouble(), 0)} " +
                "lux=${fmt(detector.lightThresholdLux.toDouble(), 0)} screen=${screenWord()}"
        )
    }

    private fun activeSwitchLabel(): String = when {
        cellularActive && voipActive -> "cellular+voip"
        cellularActive -> "cellular"
        voipActive -> "voip"
        playbackActive -> "playback"
        else -> "none"
    }

    private fun stopScreenHandling() {
        atEarDetector?.listener = null
        atEarDetector?.stop()
        motionState = MOTION_IDLE
    }

    private fun handleAtEarChanged(atEar: Boolean) {
        if (!isInCall) return
        if (!(cellularActive || voipActive)) return
        val previous = motionState
        motionState = if (atEar) MOTION_AT_EAR else MOTION_NOT_AT_EAR
        val detector = atEarDetector
        val screenBefore = screenWord()
        val startedAt = SystemClock.elapsedRealtime()
        val result = if (atEar) turnScreenOffNow("at-ear") else turnScreenOnNow("lowered")
        val elapsedMs = SystemClock.elapsedRealtime() - startedAt
        DiagLog.add(
            "motion ${if (atEar) "AT-EAR" else "LOWERED"} sw=${activeSwitchLabel()} " +
                "tilt=${fmt(detector?.tiltDeg ?: -1.0, 1)} var=${fmt(detector?.variance ?: -1.0, 2)} " +
                "lux=${fmt((detector?.lux ?: -1f).toDouble(), 1)} " +
                "amb=${fmt((detector?.ambientLux ?: -1f).toDouble(), 1)} " +
                "state=$previous->$motionState screen=$screenBefore $result now=${screenWord()} " +
                "(${elapsedMs}ms)"
        )
        val base = getString(if (atEar) R.string.event_at_ear else R.string.event_lowered)
        publishEvent("$base ($elapsedMs ms)")
    }

    private fun screenWord(): String = if (isScreenInteractive()) "on" else "off"

    private fun isScreenInteractive(): Boolean = try {
        powerManager?.isInteractive ?: true
    } catch (e: Exception) {
        true
    }

    private fun fmt(value: Double, digits: Int): String =
        String.format(Locale.US, "%.${digits}f", value)

    /**
     * Commands the screen off, but only when it really is on, and reports what happened.
     * Reading the real screen state first is what keeps the app from fighting the power button
     * or logging a command that did nothing.
     */
    private fun turnScreenOffNow(reason: String): String {
        if (!isScreenInteractive()) return "off skipped(already off)"
        val manager = ShizukuManager.getInstance()
        if (!manager.isServiceConnected()) return "off failed(no Shizuku service)"
        val started = SystemClock.elapsedRealtime()
        var result = "off no-result"
        manager.executeWithService { service ->
            result = try {
                service.turnScreenOff()
                "off ok"
            } catch (e: Exception) {
                "off error ${e.message}"
            }
        }
        return "$result ${SystemClock.elapsedRealtime() - started}ms ($reason)"
    }

    /** Commands the screen on, but only when it really is off, and reports what happened. */
    private fun turnScreenOnNow(reason: String): String {
        if (isScreenInteractive()) return "on skipped(already on)"
        val manager = ShizukuManager.getInstance()
        if (!manager.isServiceConnected()) return "on failed(no Shizuku service)"
        val started = SystemClock.elapsedRealtime()
        var result = "on no-result"
        manager.executeWithService { service ->
            result = try {
                service.turnScreenOn()
                "on ok"
            } catch (e: Exception) {
                "on error ${e.message}"
            }
        }
        return "$result ${SystemClock.elapsedRealtime() - started}ms ($reason)"
    }

    // ---------------------------------------------------------------- screen control

    /**
     * The screen must never come back on by itself. While a call is up, a screen that becomes
     * interactive again (a false "call ended" that woke it, a stray key) is turned off again
     * after a short delay. Call sources only: during WhatsApp playback the user may want to pick
     * the phone up, and forcing it off again would fight the power button.
     */
    private fun keepScreenOff() {
        val callTypeActive = cellularActive || voipActive
        if (!callTypeActive) return
        // Blunt mode: the whole call should be blank. Motion mode: only while the detector says
        // the phone is still at the ear. Either way, a screen that came back on is put back off,
        // which also covers a power-button press during the call.
        if (!screenShouldBeOff()) return
        val interactive = try {
            powerManager?.isInteractive ?: false
        } catch (e: Exception) {
            false
        }
        if (!interactive || reassertPending) return

        reassertPending = true
        pollHandler?.postDelayed(reassertRunnable, SCREEN_REASSERT_DELAY_MS)
    }

    private fun screenShouldBeOff(): Boolean =
        if (bluntMode()) true else atEarDetector?.isAtEar == true

    private val reassertRunnable = Runnable {
        reassertPending = false
        val stillInCall = isInCall && (cellularActive || voipActive)
        if (stillInCall && screenShouldBeOff() && isScreenInteractive()) {
            val result = turnScreenOffNow("reassert")
            DiagLog.add(
                "reassert sw=${activeSwitchLabel()} " +
                    "atEar=${atEarDetector?.isAtEar} screen=on $result"
            )
        }
    }

    // ---------------------------------------------------------------- playback path

    /**
     * True when WhatsApp is playing audio right now and it is not a call's voice stream.
     *
     * The query runs in the Shizuku UserService because a regular app only receives anonymized
     * playback configurations (no uid, no package name), while the shell uid gets the real one.
     */
    private fun whatsAppPlaybackActive(): Boolean {
        val manager = ShizukuManager.getInstance()
        if (!manager.isServiceConnected()) {
            logPlayback("unavailable: Shizuku service not connected")
            return false
        }
        val clients = try {
            manager.getService()?.getActivePlaybackClients()
        } catch (e: Exception) {
            logPlayback("failed: ${e.message}")
            return false
        }
        if (clients == null) {
            logPlayback("returned nothing")
            return false
        }

        val whatsApp = clients.filter { entry ->
            val pkg = entry.substringBefore("|")
            pkg == PKG_WHATSAPP || pkg == PKG_WHATSAPP_BUSINESS
        }
        val summary = when {
            clients.isEmpty() -> "no active playback configs at all"
            whatsApp.isEmpty() -> "configs seen, none from WhatsApp: " +
                clients.joinToString(", ") { it.substringBefore("|").ifEmpty { "<no package name>" } }
            else -> "WhatsApp: " + whatsApp.joinToString(", ")
        }
        logPlayback(summary)

        // Any playback from WhatsApp counts now, whatever the usage type; the player still has
        // to be in the started state so a paused note does not keep the screen off.
        return whatsApp.any { entry ->
            val parts = entry.split("|")
            (parts.getOrNull(1)?.toIntOrNull() ?: -1) == PLAYER_STATE_STARTED
        }
    }

    /** Only logs when the picture changes, so the diagnostics log is not flooded once a second. */
    private fun logPlayback(summary: String) {
        if (summary == lastPlaybackLog) return
        lastPlaybackLog = summary
        DiagLog.add("playback probe: $summary")
    }

    private fun getStateName(state: Int): String = when (state) {
        TelephonyManager.CALL_STATE_IDLE -> "IDLE"
        TelephonyManager.CALL_STATE_RINGING -> "RINGING"
        TelephonyManager.CALL_STATE_OFFHOOK -> "OFFHOOK"
        else -> "UNKNOWN"
    }
}
