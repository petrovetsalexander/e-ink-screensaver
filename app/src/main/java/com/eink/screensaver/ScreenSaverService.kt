package com.eink.screensaver

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.eink.screensaver.data.BookmateFetcher
import com.eink.screensaver.data.ImageCache
import com.eink.screensaver.data.NewsFetcher
import com.eink.screensaver.data.WeatherFetcher
import com.eink.screensaver.settings.SettingsActivity

class ScreenSaverService : Service() {

    companion object {
        const val TAG = "ScreenSaverSvc"
        const val CHANNEL_ID = "eink_screensaver_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.eink.screensaver.ACTION_STOP"

        /**
         * Wake lock tag that suppresses the frontlight on Bigme's xrz firmware.
         *
         * Not a name — a magic string. The vendor patched
         * `PowerManagerService.updateGlobalWakefulnessLocked` with, in effect:
         *
         *     mIsWakeUpOnly = (reason == WAKE_REASON_APPLICATION
         *                      && "com.xrz.screensaver".equals(details))
         *
         * and `DisplayPowerController` keeps the display at `state=1` while that
         * flag is set: the panel takes its update, the backlight is never
         * written. For a wake caused by an ACQUIRE_CAUSES_WAKEUP wake lock the
         * "details" string is the wake lock's own tag, so this exact tag buys
         * the stock screensaver's flash-free wake. Read out of
         * /system/framework/services.jar with dexdump.
         *
         * **The flag stays set for as long as the device is awake**, and in that
         * state the panel never properly powers on and the touchscreen ignores
         * input. So the tag may only ever be used when we can put the device
         * straight back to sleep — see [canUseVendorWake] and [scheduleSelfSleep].
         * An earlier attempt without that made the phone very hard to unlock.
         */
        private const val WAKE_TAG_NO_BACKLIGHT = "com.xrz.screensaver"

        /** How long after our own sleep an incoming SCREEN_OFF is still ours. */
        private const val SELF_SLEEP_GRACE_MS = 4_000L

        /** Time given to the panel to take the drawing before we sleep again. */
        private const val DRAW_SETTLE_MS = 900L

        /** Floor on how often the vendor wake path may run. */
        private const val MIN_VENDOR_WAKE_INTERVAL_MS = 5_000L

        /** Circuit breaker: more than this many vendor wakes in the window below
         *  means something is looping, and the path is dropped for the session. */
        private const val BREAKER_MAX_WAKES = 6
        private const val BREAKER_WINDOW_MS = 60_000L

        /**
         * Set when the vendor wake path has misbehaved. Sticky for the life of
         * the process: whatever went wrong, the fallback is a usable phone.
         * Read by [LockScreenActivity] too, which must know whether the panel
         * was already woken for it.
         */
        @Volatile
        var vendorWakeDisabled = false
            private set

        /** True when a tagged wake is safe: we can undo it. */
        fun canUseVendorWake(): Boolean =
            EinkCompat.isSupported && !vendorWakeDisabled && SleepAccessibilityService.isConnected

        /**
         * Set whenever the service itself wakes the panel to redraw. Lets
         * `LockScreenActivity` tell a redraw apart from the user reaching for
         * the phone — SCREEN_ON looks identical in both cases, and only the
         * second one should be answered with the keyguard prompt.
         */
        @Volatile
        private var selfWakeUntilMs = 0L

        private const val SELF_WAKE_WINDOW_MS = 3_000L

        fun markSelfWake() {
            selfWakeUntilMs = SystemClock.elapsedRealtime() + SELF_WAKE_WINDOW_MS
        }

        fun isSelfWake(): Boolean = SystemClock.elapsedRealtime() < selfWakeUntilMs

        private const val LAUNCH_DELAY_MS = 200L
        private const val WAKELOCK_TIMEOUT_MS = 5_000L
        private const val ALARM_WAKELOCK_TIMEOUT_MS = 3_000L
        private const val ACTION_UPDATE_CLOCK = "com.eink.screensaver.ACTION_UPDATE_CLOCK"
        private const val ALARM_REQUEST_CODE = 2001

        const val ACTION_DATA_UPDATED = "com.eink.screensaver.ACTION_DATA_UPDATED"

        /**
         * The lock screen saying it is done: the user is back and the cycle is
         * over. USER_PRESENT used to be the only sign of that, and it is not
         * one on every device — see [LockScreenActivity.isHoldingPanel].
         */
        const val ACTION_LOCK_ENDED = "com.eink.screensaver.ACTION_LOCK_ENDED"
        private const val ACTION_FETCH_DATA = "com.eink.screensaver.ACTION_FETCH_DATA"
        private const val FETCH_REQUEST_CODE = 2002
        private const val FETCH_WAKELOCK_TIMEOUT_MS = 20_000L
        private const val BOOKMATE_INTERVAL_MIN = 60
    }

    private lateinit var powerManager: PowerManager
    private lateinit var keyguardManager: KeyguardManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var alarmManager: AlarmManager
    private lateinit var audioManager: AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var fetchWakeLock: PowerManager.WakeLock? = null

    // ── Interlock for the vendor wake path ──
    /** SCREEN_OFF arriving before this is the one we caused ourselves. */
    private var selfSleepUntilMs = 0L
    private var lastVendorWakeMs = 0L
    private var breakerWindowStartMs = 0L
    private var breakerWakeCount = 0

    /** Whether the notification currently carries the accessibility warning. */
    private var a11yWarningShown = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    EventLog.log(
                        EventLog.SRC_SERVICE, "SCREEN_OFF",
                        "lockActive=${LockScreenActivity.isActive} call=${isCallInProgress()}"
                    )
                    onScreenOff()
                }
                Intent.ACTION_SCREEN_ON -> {
                    EventLog.log(
                        EventLog.SRC_SERVICE, "SCREEN_ON",
                        "selfWake=${isSelfWake()} lockActive=${LockScreenActivity.isActive}"
                    )
                }
                Intent.ACTION_USER_PRESENT -> {
                    // A device with no keyguard to dismiss broadcasts this on
                    // every wake, ours included — and it arrives before the
                    // activity is even launched, so taking it at face value
                    // cancelled the alarms and dropped the wake lock in the
                    // middle of the lock cycle it had just started. Our own
                    // wake is the whole test: a real unlock inside the same
                    // window still reaches us as ACTION_LOCK_ENDED when the
                    // lock screen finishes.
                    if (isSelfWake()) {
                        EventLog.log(
                            EventLog.SRC_SERVICE, "USER_PRESENT",
                            "our own wake → ignored"
                        )
                        return
                    }
                    EventLog.log(EventLog.SRC_SERVICE, "USER_PRESENT")
                    onLockSessionEnded()
                }
                ACTION_LOCK_ENDED -> {
                    EventLog.log(EventLog.SRC_SERVICE, "LOCK_ENDED", "the lock screen is done")
                    onLockSessionEnded()
                }
            }
        }
    }

    /**
     * The user is back: stop driving the panel and give the frontlight back.
     * Reached from USER_PRESENT and from the lock screen's own exit, because
     * neither signal exists on every device.
     */
    private fun onLockSessionEnded() {
        cancelClockAlarm()
        cancelDataFetchAlarm()
        releaseWakeLock()
        EinkCompat.restoreFrontlight(this)
    }

    // ════════ Lifecycle ════════

    override fun onCreate() {
        super.onCreate()
        powerManager = getSystemService(POWER_SERVICE) as PowerManager
        keyguardManager = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        notificationManager = getSystemService(NotificationManager::class.java)
        alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager

        createNotificationChannels()
        startForeground(NOTIFICATION_ID, buildPersistentNotification())
        registerScreenReceiver()

        // If the process died while the frontlight was dimmed, the panel light is
        // still off. Put it back before anything else.
        EinkCompat.restoreFrontlight(this)

        EventLog.log(
            EventLog.SRC_SERVICE, "SERVICE_CREATE",
            "interactive=${powerManager.isInteractive} a11y=${SleepAccessibilityService.isConnected} " +
                "eink=${EinkCompat.isSupported} overlay=${Settings.canDrawOverlays(this)}"
        )

        if (!powerManager.isInteractive) {
            Log.d(TAG, "Service started with screen OFF → trigger lockscreen")
            onScreenOff()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                EventLog.log(EventLog.SRC_SERVICE, "SERVICE_STOP", "requested by the user")
                cancelClockAlarm()
                cancelDataFetchAlarm()
                sendBroadcast(Intent(LockScreenActivity.ACTION_FINISH).setPackage(packageName))
                releaseWakeLock()
                EinkCompat.restoreFrontlight(this)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE_CLOCK -> {
                EventLog.log(
                    EventLog.SRC_SERVICE, "ALARM_CLOCK",
                    "interactive=${powerManager.isInteractive} lockActive=${LockScreenActivity.isActive}"
                )
                onClockAlarmFired()
                return START_STICKY
            }
            ACTION_FETCH_DATA -> {
                EventLog.log(EventLog.SRC_SERVICE, "ALARM_FETCH")
                onDataFetchAlarmFired()
                return START_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        cancelClockAlarm()
        cancelDataFetchAlarm()
        releaseWakeLock()
        releaseFetchWakeLock()
        unregisterScreenReceiver()
        EinkCompat.restoreFrontlight(this)
        Log.d(TAG, "Service destroyed")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ════════ SCREEN_OFF → WakeLock → FullScreen Notification ════════

    @SuppressLint("WakelockTimeout")
    private fun onScreenOff() {
        // The latch. When we put the device to sleep ourselves the system hands
        // us the resulting SCREEN_OFF like any other, and answering it with
        // another wake is an endless loop — that is exactly what made the phone
        // unusable the first time this was tried.
        if (SystemClock.elapsedRealtime() < selfSleepUntilMs) {
            EventLog.log(EventLog.SRC_SERVICE, "SCREEN_OFF_OURS", "latched, ignoring")
            return
        }

        // A call owns the screen. The proximity sensor does not broadcast
        // SCREEN_OFF, but the power button and the screen timeout do, and
        // answering either by waking the panel and drawing a lock screen over
        // a ringing or connected call is the wrong thing every time. The alarm
        // is still rescheduled so the cycle resumes on its own afterwards.
        if (isCallInProgress()) {
            EventLog.log(EventLog.SRC_SERVICE, "CALL_GUARD", "at=screen_off, screen left alone")
            scheduleClockAlarm()
            return
        }

        // The whole shape of the cycle that follows is decided here, and when it
        // goes wrong it goes wrong quietly: with the accessibility service gone
        // the vendor wake is unavailable, the device wakes normally with the
        // frontlight up, and nothing puts it back to sleep before the system
        // screen timeout. Recorded on every lock so the trace says which path
        // ran rather than leaving it to be inferred.
        val a11yEnabled = SleepAccessibilityService.isEnabledInSettings(this)
        EventLog.log(
            EventLog.SRC_SERVICE, "PATH",
            "vendorWake=${canUseVendorWake()} a11yBound=${SleepAccessibilityService.isConnected} " +
                "a11yEnabled=$a11yEnabled eink=${EinkCompat.isSupported} " +
                "breakerOff=$vendorWakeDisabled overlay=${Settings.canDrawOverlays(this)}"
        )
        if (!SleepAccessibilityService.isConnected) {
            EventLog.log(
                EventLog.SRC_SERVICE, "A11Y_MISSING",
                if (a11yEnabled) "enabled in settings but not bound (crashed?)"
                else "switched off in system settings → backlight will stay on"
            )
        }
        // The system clears the accessibility toggle by itself; remembering that
        // it was once on is what lets the app say so instead of leaving the user
        // to wonder why the frontlight came back.
        if (a11yEnabled) {
            PrefsManager.setA11yGranted(this, true)
        } else if (PrefsManager.wasA11yGranted(this)) {
            EventLog.log(
                EventLog.SRC_SERVICE, "A11Y_LOST",
                "the toggle was on before and the system has cleared it"
            )
        }
        showA11yWarning(!SleepAccessibilityService.isConnected && PrefsManager.wasA11yGranted(this))

        // On a device with the vendor framework, waking without the tag is worse
        // than not drawing at all. Measured: the panel comes up at full
        // frontlight, nothing can put the device back to sleep, so it burns
        // until the system screen timeout — and while the device is interactive
        // with our window over the keyguard, the keyguard stops listening to the
        // fingerprint sensor, so the phone cannot even be unlocked by touch.
        // A dashboard is not worth either. Skip the cycle, keep the phone
        // asleep and usable, and let the notification say why.
        //
        // Only where the tagged wake is supposed to work: on hardware without
        // the xrz framework the plain wake IS the design, and skipping would
        // mean the app does nothing at all.
        if (EinkCompat.isSupported && !canUseVendorWake()) {
            EventLog.log(
                EventLog.SRC_SERVICE, "LOCK_SKIP",
                if (vendorWakeDisabled) "vendor path off for this process → not waking the panel"
                else "no way back to sleep → not waking the panel"
            )
            cancelClockAlarm()
            // The fetches never touch the screen, so the caches stay warm for
            // whenever the cycle can run again.
            triggerDataFetchIfStale()
            return
        }

        // Before the isActive guard: the screen goes off on every cycle, whether or
        // not the activity survived the last one. Largely vestigial on the HiBreak —
        // the system zeroes the xrz level before this broadcast reaches us, so the
        // call usually short-circuits — but other Bigme models may wire that level
        // up.
        EinkCompat.dimFrontlight(this)

        val vendorWake = acquireScreenWakeLock()

        if (LockScreenActivity.isActive) {
            EventLog.log(EventLog.SRC_SERVICE, "LAUNCH_SKIP", "lock screen already active")
            if (vendorWake) scheduleSelfSleep()
            return
        }

        val intent = Intent(this, LockScreenActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }

        // Small delay lets the system finish going to sleep before we launch;
        // the activity then turns the screen back on itself.
        handler.postDelayed({
            try {
                startActivity(intent)
                EventLog.log(EventLog.SRC_SERVICE, "LAUNCH", "startActivity issued")
            } catch (e: Throwable) {
                // The one that matters is SecurityException / BAL_BLOCK: from
                // Android 10 a background start needs an exemption, and without
                // the overlay grant there is none. It fails silently in logcat
                // under the system's tag, never under ours — hence this line.
                EventLog.log(
                    EventLog.SRC_SERVICE, "LAUNCH_FAIL",
                    "${e.javaClass.simpleName}: ${e.message}"
                )
            }
        }, LAUNCH_DELAY_MS)

        if (vendorWake) scheduleSelfSleep()

        scheduleClockAlarm()
        triggerDataFetchIfStale()
    }
    // ════════ Vendor wake path + its interlocks ════════

    /**
     * Take the wake lock that will turn the panel on, and report whether it was
     * the vendor one. The tagged wake is only taken when it can be undone and
     * when neither the rate limit nor the circuit breaker objects; otherwise
     * this is the old CPU-only lock and the activity wakes the display itself.
     */
    @SuppressLint("WakelockTimeout")
    private fun acquireScreenWakeLock(): Boolean {
        releaseWakeLock()
        val useVendor = canUseVendorWake() && rateLimitAllowsVendorWake()
        wakeLock = if (useVendor) {
            @Suppress("DEPRECATION")
            powerManager.newWakeLock(
                PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                WAKE_TAG_NO_BACKLIGHT
            )
        } else {
            // CPU-only: keeps this service alive long enough to launch the activity
            // and let it draw, but deliberately does NOT touch the display. The
            // activity's own setTurnScreenOn(true) wakes the display instead.
            powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "EinkScreensaver:ScreenOn"
            )
        }
        wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
        markSelfWake()
        EventLog.log(
            EventLog.SRC_SERVICE, "WAKE",
            "mode=${if (useVendor) "vendor(no backlight)" else "cpu-only(activity wakes)"} " +
                "timeout=${WAKELOCK_TIMEOUT_MS}ms"
        )
        return useVendor
    }

    /**
     * Floor on how often the vendor path may fire, plus a breaker that drops it
     * for good if it fires implausibly often. Neither should ever trigger in
     * normal use; they exist so that a bug here degrades into the old behaviour
     * rather than into a phone that will not unlock.
     */
    private fun rateLimitAllowsVendorWake(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastVendorWakeMs < MIN_VENDOR_WAKE_INTERVAL_MS) {
            EventLog.log(
                EventLog.SRC_SERVICE, "WAKE_RATELIMIT",
                "${now - lastVendorWakeMs}ms since the last vendor wake"
            )
            return false
        }
        if (now - breakerWindowStartMs > BREAKER_WINDOW_MS) {
            breakerWindowStartMs = now
            breakerWakeCount = 0
        }
        breakerWakeCount++
        if (breakerWakeCount > BREAKER_MAX_WAKES) {
            Log.w(TAG, "$breakerWakeCount vendor wakes in a minute → disabling the vendor path")
            EventLog.log(
                EventLog.SRC_SERVICE, "BREAKER_TRIP",
                "$breakerWakeCount vendor wakes in a minute → vendor path off for this process"
            )
            vendorWakeDisabled = true
            return false
        }
        lastVendorWakeMs = now
        return true
    }

    /**
     * Put the device back to sleep once the panel has taken the drawing. This is
     * what clears the vendor's wake-up-only flag; without it the panel stays
     * half-awake and the touchscreen ignores input.
     */
    private fun scheduleSelfSleep() {
        handler.postDelayed({
            // The user may have woken the phone in the meantime — never sleep on
            // them. A call that started inside the delay counts as the user being
            // here, and it is the one case where sleeping is actively harmful.
            // isHoldingPanel, not isDeviceLocked: where the screen lock is
            // None the keyguard answers false for ever, and asking it was what
            // kept this cycle from ever sleeping — the panel stayed awake and
            // the dashboard closed itself on top of that.
            if (!LockScreenActivity.isHoldingPanel(keyguardManager) || isCallInProgress()) {
                EventLog.log(
                    EventLog.SRC_SERVICE, "SLEEP_SKIP",
                    "lockActive=${LockScreenActivity.isActive} " +
                        "mode=${LockScreenActivity.lockMode()} " +
                        "locked=${keyguardManager.isKeyguardLocked} call=${isCallInProgress()}"
                )
                return@postDelayed
            }
            selfSleepUntilMs = SystemClock.elapsedRealtime() + SELF_SLEEP_GRACE_MS
            releaseWakeLock()
            if (!SleepAccessibilityService.sleepNow()) {
                Log.w(TAG, "could not sleep → disabling the vendor path")
                EventLog.log(
                    EventLog.SRC_SERVICE, "SLEEP_FAIL",
                    "lock action refused → vendor path off for this process"
                )
                vendorWakeDisabled = true
                selfSleepUntilMs = 0L
                return@postDelayed
            }
            EventLog.log(EventLog.SRC_SERVICE, "SLEEP", "lock action sent")
            // Trust nothing: confirm the device actually went down, or stop using
            // a wake we cannot undo.
            handler.postDelayed({
                if (powerManager.isInteractive) {
                    Log.w(TAG, "still awake after the lock action → disabling the vendor path")
                    EventLog.log(
                        EventLog.SRC_SERVICE, "SLEEP_NOT_TAKEN",
                        "still interactive 1.5s later → vendor path off for this process"
                    )
                    vendorWakeDisabled = true
                } else {
                    EventLog.log(EventLog.SRC_SERVICE, "SLEEP_OK", "device is down")
                }
            }, 1_500L)
        }, DRAW_SETTLE_MS)
    }

    /**
     * Whether a call — cellular or VoIP — has the audio path right now.
     *
     * Read off the audio mode rather than `TelephonyManager.getCallState`,
     * which needs READ_PHONE_STATE from Android 12 on and would still miss a
     * Telegram call. MODE_RINGTONE covers the ringing that has not been
     * answered yet, which is the moment it matters most.
     */
    private fun isCallInProgress(): Boolean = try {
        when (audioManager.mode) {
            AudioManager.MODE_RINGTONE,
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION -> true
            else -> false
        }
    } catch (e: Throwable) {
        Log.w(TAG, "could not read the audio mode: ${e.message}")
        false
    }

    // ════════ WakeLock ════════

    private fun acquireWakeLock() {
        releaseWakeLock()
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "EinkScreensaver:DrawClock"
        )
        wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
        Log.d(TAG, "WakeLock acquired (${WAKELOCK_TIMEOUT_MS}ms timeout)")
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                it.release()
                Log.d(TAG, "WakeLock released")
            }
        }
        wakeLock = null
    }

    private fun releaseFetchWakeLock() {
        fetchWakeLock?.let {
            if (it.isHeld) {
                it.release()
                Log.d(TAG, "Fetch WakeLock released")
            }
        }
        fetchWakeLock = null
    }

    // ════════ AlarmManager for periodic clock updates ════════

    private fun getAlarmPendingIntent(): PendingIntent {
        val intent = Intent(this, ScreenSaverService::class.java).apply {
            action = ACTION_UPDATE_CLOCK
        }
        return PendingIntent.getService(
            this, ALARM_REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun scheduleClockAlarm() {
        val intervalMs = PrefsManager.getUpdateIntervalMinutes(this) * 60_000L
        val triggerAt = SystemClock.elapsedRealtime() + intervalMs
        val pi = getAlarmPendingIntent()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
            alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            Log.d(TAG, "Clock alarm scheduled (inexact) in ${intervalMs / 1000}s")
        } else {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            Log.d(TAG, "Clock alarm scheduled (exact) in ${intervalMs / 1000}s")
        }
    }

    private fun cancelClockAlarm() {
        alarmManager.cancel(getAlarmPendingIntent())
        Log.d(TAG, "Clock alarm cancelled")
    }

    @SuppressLint("WakelockTimeout")
    private fun onClockAlarmFired() {
        // Never wake the panel out from under a call. The lock screen is in the
        // background behind the in-call UI at this point; redrawing it would be
        // invisible anyway, and the wake — plus the self-sleep that follows it —
        // would take the screen off the person on the phone.
        if (isCallInProgress()) {
            EventLog.log(EventLog.SRC_SERVICE, "CALL_GUARD", "at=clock_alarm, update skipped")
            scheduleClockAlarm()
            return
        }

        // Same bargain as in onScreenOff, and it matters more here: a redraw
        // every update interval means the frontlight coming up every update
        // interval, on a device that is in the user's pocket.
        if (EinkCompat.isSupported && !canUseVendorWake()) {
            EventLog.log(EventLog.SRC_SERVICE, "TICK_SKIP", "no way back to sleep → no redraw")
            showA11yWarning(PrefsManager.wasA11yGranted(this))
            return
        }

        releaseWakeLock()
        val useVendor = canUseVendorWake() && rateLimitAllowsVendorWake()
        EventLog.log(
            EventLog.SRC_SERVICE, "WAKE",
            "at=clock_alarm mode=${if (useVendor) "vendor(no backlight)" else "plain(backlight up)"}"
        )
        @Suppress("DEPRECATION")
        wakeLock = powerManager.newWakeLock(
            PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            if (useVendor) WAKE_TAG_NO_BACKLIGHT else "EinkScreensaver:AlarmUpdate"
        )
        wakeLock?.acquire(ALARM_WAKELOCK_TIMEOUT_MS)
        markSelfWake()

        // Send broadcast to active lockscreen
        sendBroadcast(
            Intent(LockScreenActivity.ACTION_UPDATE_DISPLAY)
                .setPackage(packageName)
        )

        // This path matters most for the flash: it fires every update interval
        // for as long as the device stays locked.
        if (useVendor) scheduleSelfSleep()

        scheduleClockAlarm()
    }

    // ════════ Data Fetch Alarm ════════

    private fun getDataFetchPendingIntent(): PendingIntent {
        val intent = Intent(this, ScreenSaverService::class.java).apply {
            action = ACTION_FETCH_DATA
        }
        return PendingIntent.getService(
            this, FETCH_REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun scheduleDataFetchAlarm() {
        val intervals = mutableListOf<Int>()
        if (PrefsManager.isWeatherEnabled(this)) {
            intervals.add(PrefsManager.getWeatherIntervalMin(this))
        }
        if (PrefsManager.isNewsEnabled(this)) {
            intervals.add(PrefsManager.getNewsIntervalMin(this))
        }
        if (PrefsManager.isBookmateEnabled(this)) {
            intervals.add(BOOKMATE_INTERVAL_MIN)
        }
        if (intervals.isEmpty()) return

        val minInterval = intervals.min()
        val intervalMs = minInterval * 60_000L
        val triggerAt = SystemClock.elapsedRealtime() + intervalMs
        alarmManager.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, getDataFetchPendingIntent()
        )
        Log.d(TAG, "Data fetch alarm scheduled in ${minInterval}min")
    }

    private fun cancelDataFetchAlarm() {
        alarmManager.cancel(getDataFetchPendingIntent())
        Log.d(TAG, "Data fetch alarm cancelled")
    }

    private fun triggerDataFetchIfStale() {
        val ctx = this
        val hasAnyData = PrefsManager.isWeatherEnabled(ctx) ||
                PrefsManager.isNewsEnabled(ctx) ||
                PrefsManager.isBookmateEnabled(ctx)
        if (!hasAnyData) return

        onDataFetchAlarmFired()
    }

    private fun onDataFetchAlarmFired() {
        releaseFetchWakeLock()
        fetchWakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "EinkScreensaver:DataFetch"
        )
        fetchWakeLock?.acquire(FETCH_WAKELOCK_TIMEOUT_MS)

        val ctx = applicationContext
        kotlin.concurrent.thread {
            try {
                val now = System.currentTimeMillis()

                // Weather
                if (PrefsManager.isWeatherEnabled(ctx)) {
                    val interval = PrefsManager.getWeatherIntervalMin(ctx) * 60_000L
                    if (now - PrefsManager.getWeatherCacheTimeMs(ctx) > interval) {
                        val data = WeatherFetcher.fetch(
                            PrefsManager.getWeatherCity(ctx),
                            PrefsManager.getWeatherStepHours(ctx),
                            PrefsManager.getWeatherSlots(ctx)
                        )
                        if (data != null) {
                            PrefsManager.setWeatherCache(ctx, data.toJson())
                            Log.d(TAG, "Weather cache updated")
                        }
                    }
                }

                // News
                if (PrefsManager.isNewsEnabled(ctx)) {
                    val interval = PrefsManager.getNewsIntervalMin(ctx) * 60_000L
                    if (now - PrefsManager.getNewsCacheTimeMs(ctx) > interval) {
                        val downloadCount = PrefsManager.getNewsDownloadCount(ctx)
                        val bodyTags = PrefsManager.getNewsBodyTagList(ctx)
                        val items = NewsFetcher.fetch(PrefsManager.getNewsRssUrl(ctx), downloadCount, bodyTags)
                        if (items != null) {
                            PrefsManager.setNewsCache(ctx, NewsFetcher.itemsToJson(items))
                            Log.d(TAG, "News cache updated")
                        }
                    }
                }

                // Bookmate
                if (PrefsManager.isBookmateEnabled(ctx)) {
                    val interval = BOOKMATE_INTERVAL_MIN * 60_000L
                    if (now - PrefsManager.getBookmateCacheTimeMs(ctx) > interval) {
                        val book = BookmateFetcher.fetch(PrefsManager.getBookmateUserId(ctx))
                        if (book != null) {
                            PrefsManager.setBookmateCache(ctx, book.toJson())
                            if (book.coverUrl.isNotBlank()) {
                                ImageCache.downloadAndCache(ctx, book.coverUrl)
                            }
                            Log.d(TAG, "Bookmate cache updated")
                        }
                    }
                }
                sendBroadcast(Intent(ACTION_DATA_UPDATED).setPackage(packageName))
                EventLog.log(EventLog.SRC_SERVICE, "FETCH_DONE")
            } catch (e: Exception) {
                EventLog.log(EventLog.SRC_SERVICE, "FETCH_FAIL", e.message ?: e.javaClass.simpleName)
                Log.w(TAG, "Data fetch error: ${e.message}")
            } finally {
                releaseFetchWakeLock()
                scheduleDataFetchAlarm()
            }
        }
    }

    // ════════ Receivers ════════

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerScreenReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(ACTION_LOCK_ENDED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(screenReceiver, filter)
        }
    }

    private fun unregisterScreenReceiver() {
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
    }

    // ════════ Notification channels ════════

    private fun createNotificationChannels() {
        val mainChannel = NotificationChannel(
            CHANNEL_ID, getString(R.string.channel_screensaver), NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.channel_screensaver_desc)
            setShowBadge(false)
        }

        notificationManager.createNotificationChannel(mainChannel)

        // Deleting the code that created a channel does not remove the channel:
        // it lives in the system until the app is uninstalled, so an upgrade
        // would keep showing an empty "Lock screen clock" entry in the app's
        // notification settings. This retires the one the fullScreenIntent
        // design left behind, and is a no-op on a fresh install.
        notificationManager.deleteNotificationChannel("eink_lockscreen_channel")
    }

    /**
     * The one place the user is guaranteed to see: the service's own
     * notification. When the accessibility toggle has gone away the app carries
     * on, but every lock from then on wakes the panel with the frontlight up and
     * leaves it on until the system screen timeout — silently, and the user's
     * only clue is a phone that is suddenly bright in a dark room. Saying it
     * here means the fix is one tap away.
     */
    private fun showA11yWarning(warn: Boolean) {
        if (warn == a11yWarningShown) return
        a11yWarningShown = warn
        try {
            notificationManager.notify(NOTIFICATION_ID, buildPersistentNotification(warn))
        } catch (e: Throwable) {
            Log.w(TAG, "could not update the notification: ${e.message}")
        }
    }

    private fun buildPersistentNotification(warn: Boolean = a11yWarningShown): Notification {
        // A warning is only useful if tapping it lands where the fix is; the
        // ordinary notification keeps opening the notes editor.
        val openIntent = PendingIntent.getActivity(
            this, 0,
            if (warn) {
                Intent(this, SettingsActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            } else {
                Intent(this, MainActivity::class.java)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ScreenSaverService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )
        val text = if (warn) {
            getString(R.string.notification_a11y_warning)
        } else {
            getString(R.string.notification_text)
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, getString(R.string.notification_stop), stopIntent).build())
            .setOngoing(true)
            .build()
    }
}
