package com.eink.screensaver

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.Spanned
import android.text.style.StrikethroughSpan
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import com.eink.screensaver.data.BookData
import com.eink.screensaver.data.ImageCache
import com.eink.screensaver.data.NewsFetcher
import com.eink.screensaver.data.NewsItem
import com.eink.screensaver.data.WeatherData
import com.eink.screensaver.data.WeatherFetcher
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class LockScreenActivity : AppCompatActivity() {

    companion object {
        const val TAG = "LockScreenAct"
        const val ACTION_FINISH = "com.eink.screensaver.ACTION_FINISH_LOCKSCREEN"
        const val ACTION_UPDATE_DISPLAY = "com.eink.screensaver.ACTION_UPDATE_DISPLAY"
        internal const val EXTRA_VENDOR_WAKE = "com.eink.screensaver.VENDOR_WAKE"

        /**
         * Opens the same screen as a preview from the app, so what is on show is
         * the real thing rather than a second copy of the layout that could
         * drift. Everything tied to being an actual lock screen is skipped: the
         * screen stays at its normal brightness, the unlock poll never runs (it
         * would finish the activity at once on an unlocked device), and
         * [isActive] is left alone so the service still knows to launch for a
         * genuine lock.
         */
        const val EXTRA_PREVIEW = "com.eink.screensaver.EXTRA_PREVIEW"
        private const val UNLOCK_POLL_INTERVAL_MS = 1000L
        private const val EINK_FULL_REFRESH_DELAY_MS = 100L

        /**
         * When the clearing passes after we finish are due, in milliseconds
         * from the moment we hand the screen over.
         *
         * The first one is immediate, while our content is still what the panel
         * holds. The rest are for what comes after us: the keyguard has to go
         * and the launcher has to draw, and neither happens on a fixed schedule
         * — an unlock that lands on a cold launcher takes far longer than one
         * that lands on a warm one. A single pass at 400 ms was catching the
         * transition itself often enough to leave the ghosting the user sees as
         * garbage under the launcher, so there is a late one as well. Each costs
         * one clearing waveform on a screen that is about to be redrawn anyway.
         */
        private val EXIT_REFRESH_DELAYS_MS = longArrayOf(400L, 1_200L)

        /**
         * How long to wait before asking the keyguard a second time. The first
         * request is refused outright when the activity has not been resumed
         * yet, which is exactly what happens when the request rides in on the
         * SCREEN_ON broadcast — that arrives before the window is back.
         */
        private const val PROMPT_RETRY_MS = 700L

        /** How many times a refused prompt is re-asked before giving up. */
        private const val PROMPT_MAX_RETRIES = 2

        /** Ignore repeat interactions this close to a prompt we already sent. */
        private const val PROMPT_DEBOUNCE_MS = 1_500L

        /**
         * Waveform the window is pinned to between full refreshes. REGAL keeps
         * the 16 grey levels the book cover needs and updates only the pixels
         * that changed, so a clock tick no longer flashes the whole panel
         * black. [EinkCompat.MODE_DU] is the harder, faster fallback if this
         * firmware's REGAL turns out to smear.
         */
        private const val PARTIAL_REFRESH_MODE = EinkCompat.MODE_REGAL

        /**
         * How long the panel may go on taking partial updates before it is owed
         * a full clearing pass. Every partial update leaves a little ghosting
         * behind and it accumulates; three hours of clock ticks between flashes
         * is the trade-off this screen is tuned for.
         */
        private const val FULL_REFRESH_INTERVAL_MS = 3 * 60 * 60 * 1000L

        /**
         * Static so it survives the activity: the service creates a fresh
         * instance on every lock, and a full refresh is owed against wall time,
         * not against how many times the screen has gone off. Elapsed-realtime
         * based, so it counts the time the device spent asleep.
         */
        @Volatile
        private var lastFullRefreshMs = 0L

        @Volatile
        var isActive = false
            private set

        /**
         * Whether a keyguard was up at any point during this lock session.
         *
         * Not every device has one. With the screen lock set to *None* — which
         * is how a HiBreak Pro Color turned up — there is no keyguard to show,
         * to dismiss or to ask about, and both `isKeyguardLocked` and
         * `isDeviceLocked` answer false for ever. Reading that as "the user is
         * already here" is what made the dashboard finish itself the instant it
         * resumed: three clearing passes and nothing drawn, every lock.
         *
         * So the keyguard is a signal, not the premise. Seen once, it is what
         * says whether the user is still away; never seen, the dashboard owns
         * the panel itself and leaves on a wake it did not cause — see
         * [ScreenSaverService.isSelfWake] — or on a touch.
         *
         * `isKeyguardLocked`, not `isDeviceLocked`: the latter is false on an
         * insecure keyguard, during the lock delay of a secure one and while a
         * trust agent holds the device unlocked, and in all three the lock
         * screen is still up and still ours.
         */
        @Volatile
        private var keyguardSeen = false

        /**
         * Is the dashboard still the thing in front of the user? The service
         * asks before putting the device back to sleep, and the answer has to
         * hold on a device with no keyguard to consult.
         */
        fun isHoldingPanel(keyguardManager: KeyguardManager): Boolean =
            isActive && (!keyguardSeen || keyguardManager.isKeyguardLocked)

        /** For the trace: which of the two exit conditions is in force. */
        fun lockMode(): String = if (keyguardSeen) "keyguard" else "self"
    }

    private lateinit var mainContainer: LinearLayout
    private lateinit var backgroundImage: ImageView
    private lateinit var headerRow: LinearLayout
    private lateinit var clockSection: LinearLayout
    private lateinit var clockText: TextView
    private lateinit var dateText: TextView

    // Battery
    private lateinit var batteryRow: LinearLayout
    private lateinit var batteryIcon: BatteryIndicatorView
    private lateinit var batteryText: TextView

    // Notifications
    private lateinit var notificationsRow: LinearLayout
    private lateinit var notifSmsText: TextView
    private lateinit var notifTelegramText: TextView
    private lateinit var notifCallsText: TextView

    // Weather

    private lateinit var weatherCurrentText: TextView
    private lateinit var weatherDayNightText: TextView
    private lateinit var weatherSummary: LinearLayout
    private lateinit var weatherForecastRow: LinearLayout

    // News
    private lateinit var newsSection: FrameLayout
    private lateinit var newsText: TextView

    /**
     * The headlines currently on the panel, and the cache they were picked
     * from. The selection is made once per lock cycle, not once per redraw:
     * with shuffle on, picking again in every [updateDisplay] meant the news
     * changed under the user on the wake that precedes an unlock, and again on
     * the redraw that follows the fetch at lock. It is re-picked only when the
     * cache itself changes — which is the fetch at lock — or when the number of
     * headlines to show does.
     */
    private var newsSelection: List<NewsItem> = emptyList()
    private var newsSelectionSource: String? = null
    private var newsSelectionCount = 0

    // Stickers
    private lateinit var stickersSection: LinearLayout

    // Book
    private lateinit var bookSlot: FrameLayout
    private lateinit var music: MusicPanel
    private var tapOutsidePlayer = false
    private var downX = 0f
    private var downY = 0f
    private val musicBounds = android.graphics.Rect()
    private lateinit var bookSection: FrameLayout
    private lateinit var bookCoverImage: ImageView
    private lateinit var bookTitleText: TextView
    private lateinit var bookAuthorText: TextView
    private lateinit var bookAnnotationText: TextView

    private lateinit var keyguardManager: KeyguardManager
    private val handler = Handler(Looper.getMainLooper())
    private var isPollingActive = false
    private var isPreview = false

    /**
     * Set in [onStop]: something took the foreground off us — an incoming call
     * is the one that happens on its own — and whatever it drew is still on the
     * panel. Coming back from that needs a clearing pass, not a partial update
     * over someone else's pixels.
     */
    private var wasBackgrounded = false

    /**
     * A wake we believe the user caused arrived while the activity was not in a
     * state to ask the keyguard anything. Cleared by whichever of [onResume] or
     * [onWindowFocusChanged] gets there first.
     */
    private var unlockPromptPending = false
    private var promptRetries = 0
    private var lastPromptMs = 0L

    /** Set by the first unlock path to get there; see [finishOnUnlock]. */
    private var unlockHandled = false

    private val unlockPollRunnable = object : Runnable {
        override fun run() {
            if (userDismissedKeyguard()) {
                Log.d(TAG, "POLL: device unlocked → vibrate + finish")
                vibrateConfirmation()
                finishOnUnlock("poll: the keyguard is gone")
                return
            }
            handler.postDelayed(this, UNLOCK_POLL_INTERVAL_MS)
        }
    }

    private var lastBattery: Intent? = null
    private var renderedCounts: NotificationCounts? = null
    private var refreshPending = false
    private val drawRequested = Runnable {
        refreshPending = false
        if (!isFinishing && !isDestroyed) refreshDisplay()
    }

    private fun requestDisplayRefresh() {
        if (!refreshPending) {
            refreshPending = true
            window.decorView.postOnAnimation(drawRequested)
        }
    }

    /**
     * Adopt the keyguard path the moment a keyguard is actually seen, and say
     * whether it is up right now.
     */
    private fun noteKeyguardState(): Boolean {
        val locked = keyguardManager.isKeyguardLocked
        if (locked) keyguardSeen = true
        return locked
    }

    /**
     * Has the user unlocked? Only a device that has a keyguard can answer this;
     * without one the question is meaningless and the exit comes from the user
     * waking the screen or touching the panel instead.
     */
    private fun userDismissedKeyguard(): Boolean = !noteKeyguardState() && keyguardSeen

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_BATTERY_CHANGED -> lastBattery = intent
                Intent.ACTION_USER_PRESENT -> {
                    Log.d(TAG, "USER_PRESENT broadcast → checking")
                    // Where there is no keyguard the system broadcasts this on
                    // every single wake, our own redraws included, so it only
                    // means anything once a keyguard has actually been seen.
                    if (userDismissedKeyguard()) {
                        vibrateConfirmation()
                        finishOnUnlock("USER_PRESENT: the keyguard is gone")
                    }
                }
                ACTION_FINISH -> {
                    Log.d(TAG, "ACTION_FINISH → closing")
                    clearPanelOnExit()
                    finish()
                }
                Intent.ACTION_SCREEN_OFF -> {
                    EventLog.log(EventLog.SRC_LOCK, "SCREEN_OFF", "polling stopped")
                    music.setInteractive(false)
                    unlockPromptPending = false
                    stopUnlockPolling()
                }
                Intent.ACTION_SCREEN_ON -> {
                    val selfWake = ScreenSaverService.isSelfWake()
                    noteKeyguardState()
                    EventLog.log(
                        EventLog.SRC_LOCK, "SCREEN_ON",
                        "selfWake=$selfWake mode=${lockMode()}"
                    )
                    if (!isPreview && !keyguardSeen && !selfWake) {
                        vibrateConfirmation()
                        finishOnUnlock("the user woke the screen and there is no keyguard")
                        return
                    }
                    if (PrefsManager.isBlockBookEnabled(context)) music.connect() else music.disconnect()
                    music.setInteractive(hasWindowFocus() && !selfWake)
                    requestDisplayRefresh()
                    if (!isPreview) {
                        startUnlockPolling()
                        promptForUnlockIfUserWoke()
                    }
                }
                ScreenSaverService.ACTION_DATA_UPDATED -> {
                    Log.d(TAG, "DATA_UPDATED → refresh display")
                    requestDisplayRefresh()
                }
                ACTION_UPDATE_DISPLAY -> {
                    Log.d(TAG, "UPDATE_DISPLAY → refresh display")
                    requestDisplayRefresh()
                }
            }
        }
    }

    // ════════ Lifecycle ════════

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        keyguardManager = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        isPreview = intent?.getBooleanExtra(EXTRA_PREVIEW, false) == true

        if (!isPreview) {
            // Set brightness to 0 FIRST, before turning screen on.
            // This minimizes frontlight flash on e-ink — the window's brightness
            // attribute is applied as the screen wakes. On xrz firmware the service
            // has already dropped the hardware frontlight in onScreenOff(), so this
            // is the second line of defence rather than the only one.
            window.attributes = window.attributes.apply {
                screenBrightness = 0.0f
            }
            EinkCompat.dimFrontlight(this)

            // A fresh lock session decides from scratch whether this device has
            // a keyguard — it is a user setting and it can change between one
            // lock and the next. By the time we are created the device has been
            // asleep, so any keyguard there is is already showing.
            keyguardSeen = false
            noteKeyguardState()
        }

        if (!isPreview) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(true)
                // setTurnScreenOn issues its own wake, carrying WindowManager's
                // details string rather than the service's — which clears the
                // vendor's wake-up-only flag and brings the frontlight straight
                // back up. When the service took the tagged wake lock the panel is
                // already on, so asking again is both redundant and the thing that
                // reintroduces the flash. Without that path we still need it.
                if (!intent.getBooleanExtra(EXTRA_VENDOR_WAKE, false)) {
                    setTurnScreenOn(true)
                }
            } else {
                @Suppress("DEPRECATION")
                window.addFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                )
            }

            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_ALLOW_LOCK_WHILE_SCREEN_ON)
        }

        @Suppress("DEPRECATION")
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)

        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        )

        setContentView(R.layout.activity_lockscreen)

        mainContainer = findViewById(R.id.mainContainer)
        backgroundImage = findViewById(R.id.backgroundImage)
        headerRow = findViewById(R.id.headerRow)
        clockSection = findViewById(R.id.clockSection)
        clockText = findViewById(R.id.clockText)
        dateText = findViewById(R.id.dateText)

        batteryRow = findViewById(R.id.batteryRow)
        batteryIcon = findViewById(R.id.batteryIcon)
        batteryText = findViewById(R.id.batteryText)

        notificationsRow = findViewById(R.id.notificationsRow)
        notifSmsText = findViewById(R.id.notifSmsText)
        notifTelegramText = findViewById(R.id.notifTelegramText)
        notifCallsText = findViewById(R.id.notifCallsText)


        weatherCurrentText = findViewById(R.id.weatherCurrentText)
        weatherDayNightText = findViewById(R.id.weatherDayNightText)
        weatherSummary = findViewById(R.id.weatherSummary)
        weatherForecastRow = findViewById(R.id.weatherForecastRow)

        newsSection = findViewById(R.id.newsSection)
        newsText = findViewById(R.id.newsText)

        stickersSection = findViewById(R.id.stickersSection)

        bookSlot = findViewById(R.id.bookSlot)
        bookSection = findViewById(R.id.bookSection)
        bookCoverImage = findViewById(R.id.bookCoverImage)
        bookTitleText = findViewById(R.id.bookTitleText)
        bookAuthorText = findViewById(R.id.bookAuthorText)
        bookAnnotationText = findViewById(R.id.bookAnnotationText)

        val hint = findViewById<TextView>(R.id.unlockHintText)
        val scroll = findViewById<View>(R.id.moduleScroll)
        fun reserveHintSpace(playing: Boolean) {
            val params = scroll.layoutParams as FrameLayout.LayoutParams
            val gap = (8 * resources.displayMetrics.density).toInt()
            val hintMargin = (hint.layoutParams as FrameLayout.LayoutParams).bottomMargin
            val bottom = if (playing) hintMargin + hint.height + gap else 0
            if (params.bottomMargin != bottom) {
                params.bottomMargin = bottom
                scroll.layoutParams = params
            }
        }
        hint.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reserveHintSpace(music.visible) }
        music = MusicPanel(findViewById(R.id.musicPanel), trackChanged = {
            if (!isPreview && !isFinishing && !isDestroyed && isActive) {
                ScreenSaverService.onTrackChanged?.invoke()
            }
        }) { playing ->
            if (!isDestroyed && !isFinishing) {
                val params = bookSlot.layoutParams as LinearLayout.LayoutParams
                params.height = if (playing) LinearLayout.LayoutParams.WRAP_CONTENT else 0
                params.weight = if (playing) 0f else 1f
                bookSlot.layoutParams = params
                if (playing) unlockPromptPending = false
                reserveHintSpace(playing)
                hint.setText(
                    if (playing && !isPreview) R.string.music_unlock else R.string.unlock_hint
                )
                updateBook()
            }
        }
        if (isPreview) {
            // The screen is immersive with no visible navigation, so a tap has to
            // close it as well as Back.
            findViewById<View>(R.id.touchInterceptor).setOnClickListener { finish() }
        }

        registerReceivers()

        // Pin the window to a partial waveform. Every redraw after the one below
        // is a clock tick or a data refresh — a few hundred pixels — and none of
        // them are worth flashing the whole panel for. No-op off xrz firmware,
        // where there is no waveform control and the flash in fullRefresh() is
        // the only lever we have.
        EinkCompat.setWindowRefreshMode(window, PARTIAL_REFRESH_MODE)

        // A launch always clears: the panel is still holding whatever was on
        // screen before the lock, and no partial waveform gets rid of that.
        fullRefresh()

        EventLog.log(
            EventLog.SRC_LOCK, "CREATE",
            "preview=$isPreview vendorWake=${ScreenSaverService.canUseVendorWake()} " +
                "turnScreenOn=${!isPreview && !intent.getBooleanExtra(EXTRA_VENDOR_WAKE, false)} " +
                "locked=${keyguardManager.isKeyguardLocked} mode=${lockMode()}"
        )
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        Log.d(TAG, "onNewIntent → updateDisplay")
        refreshDisplay()
    }

    override fun onResume() {
        super.onResume()
        Log.d(TAG, "onResume")

        if (PrefsManager.isBlockBookEnabled(this)) music.connect() else music.disconnect()
        music.setInteractive(!ScreenSaverService.isSelfWake())
        if (isPreview) {
            // isActive stays false: it is the service's guard for whether a real
            // lock screen is already up, and a preview must not suppress one.
            updateDisplay()
            return
        }

        isActive = true

        if (userDismissedKeyguard()) {
            EventLog.log(EventLog.SRC_LOCK, "RESUME", "the keyguard is gone → finish")
            vibrateConfirmation()
            finishOnUnlock("resume: the keyguard is gone")
            return
        }

        EventLog.log(
            EventLog.SRC_LOCK, "RESUME",
            "mode=${lockMode()} backgrounded=$wasBackgrounded " +
                "promptPending=$unlockPromptPending"
        )

        if (wasBackgrounded) {
            wasBackgrounded = false
            fullRefresh()
        } else {
            updateDisplay()
        }
        startUnlockPolling()
        // The activity is resumed now, which is the state the keyguard demands
        // before it will take a dismiss request; anything the SCREEN_ON handler
        // could not ask for is asked for here.
        if (unlockPromptPending) requestUnlockPrompt("resume")
    }

    override fun onPause() {
        music.setInteractive(false)
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        EventLog.log(EventLog.SRC_LOCK, "STOP", "preview=$isPreview")
        stopUnlockPolling()
        if (!isPreview) wasBackgrounded = true
        // The activity is singleTask, so a preview left in the background would be
        // handed to the service's next launch through onNewIntent and would keep
        // behaving like a preview — full brightness, no unlock poll. Ending it
        // here means only a real lock screen can ever be the live instance.
        if (isPreview) finish()
    }

    override fun onDestroy() {
        if (!isPreview) isActive = false
        window.decorView.removeCallbacks(drawRequested)
        music.close()
        coverExecutor.shutdownNow()
        handler.removeCallbacksAndMessages(null)
        unregisterReceivers()
        EventLog.log(EventLog.SRC_LOCK, "DESTROY", "preview=$isPreview")
        super.onDestroy()
    }

    // ════════ Touch blocking ════════

    /** Back is swallowed on the real lock screen; a preview has to be closable. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (isPreview) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    /**
     * This activity sits over the keyguard with setShowWhenLocked, so pressing
     * power used to light the panel on the dashboard and nothing else — no
     * pattern, no fingerprint hint. Asking the keyguard to dismiss brings its
     * own prompt up, and it takes the fingerprint as readily as the pattern.
     *
     * Only for wakes the user caused: the service marks its own redraw wakes,
     * which arrive as an identical SCREEN_ON every update interval and must not
     * put a prompt in front of nobody.
     *
     * The request itself cannot be made from here, though. It arrives on the
     * SCREEN_ON broadcast, which the system sends before our window is back —
     * and `requestDismissKeyguard` from an activity that is not resumed is
     * refused, silently as far as the app is concerned. That is the whole of
     * the "sometimes there is no pattern, but the fingerprint sensor still
     * unlocks": the sensor is the keyguard's own, it never needed us. So this
     * only records the intent, and [requestUnlockPrompt] is driven from the
     * lifecycle instead.
     */
    private fun promptForUnlockIfUserWoke() {
        if (ScreenSaverService.isSelfWake()) {
            EventLog.log(EventLog.SRC_LOCK, "PROMPT_SKIP", "SCREEN_ON was our own redraw")
            return
        }
        if (music.visible) return
        unlockPromptPending = true
        promptRetries = 0
        requestUnlockPrompt("screen_on")
    }

    /**
     * Ask the keyguard to put its unlock prompt up, if it is in a position to
     * and we are in a position to ask.
     *
     * The callback is the point of the exercise: `onDismissError` is what a
     * refusal looks like, and it is the only way to find out that the ask went
     * nowhere — the call itself is void and throws nothing. A refusal is
     * re-tried a couple of times, which covers the window between the screen
     * coming on and this activity actually being resumed.
     */
    private fun requestUnlockPrompt(source: String) {
        if (isPreview) return
        // No keyguard showing, nothing to ask. That is every wake in self mode
        // and every wake after an unlock in keyguard mode.
        if (!keyguardManager.isKeyguardLocked) {
            unlockPromptPending = false
            return
        }
        val now = SystemClock.elapsedRealtime()
        // One wake reaches this three times over — the broadcast, then onResume,
        // then the window regaining focus — and the keyguard only needs asking
        // once. Retries are exempt: they exist precisely to ask again.
        if (!source.startsWith("retry") && now - lastPromptMs < PROMPT_DEBOUNCE_MS) return
        if (source == "interaction") {
            // A deliberate touch starts a fresh attempt: retries spent on the
            // wake must not be what stops the user getting a prompt now.
            promptRetries = 0
        }

        lastPromptMs = now
        try {
            keyguardManager.requestDismissKeyguard(
                this,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissError() {
                        EventLog.log(
                            EventLog.SRC_LOCK, "PROMPT_REFUSED",
                            "src=$source retry=$promptRetries"
                        )
                        retryUnlockPrompt(source)
                    }

                    override fun onDismissSucceeded() {
                        unlockPromptPending = false
                        EventLog.log(EventLog.SRC_LOCK, "PROMPT_DISMISSED", "src=$source")
                    }

                    override fun onDismissCancelled() {
                        // The keyguard did answer, which is all the pending flag
                        // was waiting for; the user backing out of the bouncer
                        // is not something to re-ask about.
                        unlockPromptPending = false
                        EventLog.log(EventLog.SRC_LOCK, "PROMPT_CANCELLED", "src=$source")
                    }
                }
            )
            EventLog.log(
                EventLog.SRC_LOCK, "PROMPT",
                "src=$source focus=${hasWindowFocus()} secure=${keyguardManager.isKeyguardSecure}"
            )
        } catch (e: Throwable) {
            EventLog.log(EventLog.SRC_LOCK, "PROMPT_FAIL", "${e.javaClass.simpleName}: ${e.message}")
            Log.w(TAG, "requestDismissKeyguard failed: ${e.message}")
        }
    }

    private fun retryUnlockPrompt(source: String) {
        if (promptRetries >= PROMPT_MAX_RETRIES) {
            EventLog.log(EventLog.SRC_LOCK, "PROMPT_GIVE_UP", "src=$source")
            return
        }
        promptRetries++
        handler.postDelayed({
            if (!isFinishing && unlockPromptPending && keyguardManager.isKeyguardLocked) {
                requestUnlockPrompt("retry$promptRetries")
            }
        }, PROMPT_RETRY_MS)
    }

    /**
     * Any touch or key event that reaches us means the user is in front of the
     * panel with no way in — the prompt either never came up or was dismissed.
     * Asking again is the manual way out, and it costs nothing when the
     * keyguard is already showing its own UI, because then it is not us
     * receiving the events.
     */
    override fun onUserInteraction() {
        super.onUserInteraction()
        if (isPreview) return
        ScreenSaverService.userInteracted()
        if (!noteKeyguardState() && !keyguardSeen) {
            vibrateConfirmation()
            finishOnUnlock("the user touched the panel and there is no keyguard")
            return
        }
        if (!music.visible) {
            unlockPromptPending = true
            requestUnlockPrompt("interaction")
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (!::music.isInitialized) return super.dispatchTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val panel = findViewById<View>(R.id.musicPanel)
                val inside = music.visible && panel.getGlobalVisibleRect(musicBounds) &&
                    musicBounds.contains(event.rawX.toInt(), event.rawY.toInt())
                if (inside) unlockPromptPending = false
                tapOutsidePlayer = (music.visible || isPreview) && !inside
                downX = event.rawX
                downY = event.rawY
            }
            MotionEvent.ACTION_MOVE -> {
                val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
                if (kotlin.math.abs(event.rawX - downX) > slop || kotlin.math.abs(event.rawY - downY) > slop) {
                    tapOutsidePlayer = false
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> tapOutsidePlayer = false
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP && tapOutsidePlayer) {
            tapOutsidePlayer = false
            if (isPreview) finish() else {
                unlockPromptPending = true
                requestUnlockPrompt("interaction")
            }
            return true
        }
        return handled
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::music.isInitialized) music.setInteractive(hasFocus && !ScreenSaverService.isSelfWake())
        if (hasFocus && unlockPromptPending) requestUnlockPrompt("focus")
    }

    // ════════ Unlock polling ════════

    private fun startUnlockPolling() {
        if (isPollingActive) return
        isPollingActive = true
        handler.postDelayed(unlockPollRunnable, UNLOCK_POLL_INTERVAL_MS)
    }

    private fun stopUnlockPolling() {
        isPollingActive = false
        handler.removeCallbacks(unlockPollRunnable)
    }

    // ════════ Finish ════════

    private fun finishOnUnlock(reason: String) {
        // Three things race to notice an unlock — the poll, USER_PRESENT and
        // onResume — and finish() does not stop the other two from arriving, so
        // without this the panel got both sets of clearing passes: six flashes
        // instead of three, which is what the event log showed.
        if (unlockHandled) {
            EventLog.log(EventLog.SRC_LOCK, "UNLOCK_DUP", "already finishing, ignoring")
            return
        }
        unlockHandled = true
        // Before anything slow: the service's guards ask this before sleeping,
        // and an activity on its way out must not read as one holding the panel.
        isActive = false
        EventLog.log(EventLog.SRC_LOCK, "UNLOCK", "$reason → clearing the panel and finishing")
        stopUnlockPolling()
        // The poll is the reliable unlock signal here — USER_PRESENT proved flaky —
        // so restore the frontlight from this path too, not just from the service.
        EinkCompat.restoreFrontlight(this)
        // The service learnt about the end of a lock session from USER_PRESENT
        // alone, which a device with no keyguard sends on every wake and a
        // device with one does not send until the keyguard goes. Saying it
        // outright is what stops the alarms running on into the user's session.
        ScreenSaverService.onLockEnded?.invoke()
        clearPanelOnExit()
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    // ════════ Vibration ════════

    private fun vibrateConfirmation() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createOneShot(80, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) {
            Log.w(TAG, "Vibration failed: ${e.message}")
        }
    }

    // ════════ Battery ════════

    /** Consume the latest sticky battery status only when the panel redraws. */
    private fun updateBattery() {
        val status = lastBattery
        val level = status?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = status?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (status == null || level < 0 || scale <= 0) {
            batteryRow.visibility = View.GONE
            return
        }

        val percent = (level * 100f / scale).roundToInt().coerceIn(0, 100)
        val charging = status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0

        batteryIcon.level = percent
        val label = if (charging) "⚡$percent%" else "$percent%"
        if (batteryText.text != label) batteryText.text = label
        batteryRow.visibility = View.VISIBLE
    }

    // ════════ Notifications ════════

    /**
     * Missed SMS, Telegram and calls, one glyph and a number each, hidden when
     * the count is zero. The whole row goes with them, so an empty corner is
     * genuinely empty rather than three zeroes.
     *
     * The counting lives in [NotificationListener]; if the user has not granted
     * notification access it is never bound and every count stays 0.
     */
    private fun updateNotifications() {
        val counts = NotificationListener.snapshot(this)
        if (counts == renderedCounts) return
        renderedCounts = counts
        showCount(notifSmsText, "✉", counts.sms)
        showCount(notifTelegramText, "✈", counts.telegram)
        showCount(notifCallsText, "☎", counts.missedCalls)
        notificationsRow.visibility = if (counts.isEmpty) View.GONE else View.VISIBLE
    }

    private fun showCount(view: TextView, glyph: String, count: Int) {
        if (count <= 0) {
            view.visibility = View.GONE
            return
        }
        view.text = "$glyph $count"
        view.visibility = View.VISIBLE
    }

    // ════════ E-ink refresh ════════

    /**
     * The entry point for every redraw that is not the activity's first. It is
     * a plain [updateDisplay] — the window's partial waveform does the rest —
     * until [FULL_REFRESH_INTERVAL_MS] has gone by, and then one full pass
     * clears the ghosting the partial updates have piled up.
     */
    private fun refreshDisplay() {
        val since = SystemClock.elapsedRealtime() - lastFullRefreshMs
        if (since >= FULL_REFRESH_INTERVAL_MS) {
            EventLog.log(EventLog.SRC_LOCK, "DRAW", "mode=full due=${since / 60_000}min")
            fullRefresh()
        } else {
            EventLog.log(EventLog.SRC_LOCK, "DRAW", "mode=partial since=${since / 60_000}min")
            updateDisplay()
        }
    }

    /**
     * Clearing passes on the way out, which is the one moment the panel is
     * handed to something that does not know what we did to it.
     *
     * Between full refreshes the window runs on a partial waveform, so by the
     * time the user unlocks the panel is carrying whatever ghosting the clock
     * ticks since the last clearing pass have left — and it stays there under
     * the launcher, because nothing else on the device will clear it.
     *
     * Two passes: one now, while our content is still what the panel holds, and
     * one [EXIT_REFRESH_DELAY_MS] later, by which point the screen behind us has
     * drawn and any smearing from the transition itself goes with it. The second
     * gets a handler of its own — the activity's is emptied in `onDestroy`, long
     * before this is due.
     *
     * Vendor path only. Without the xrz framework there is no waveform to ask
     * for, and flashing the decor view black on the way out would look worse
     * than the ghosting it cleared.
     */
    private fun clearPanelOnExit() {
        if (!EinkCompat.isSupported) {
            EventLog.log(EventLog.SRC_LOCK, "EXIT_CLEAR_SKIP", "no vendor framework")
            return
        }
        lastFullRefreshMs = SystemClock.elapsedRealtime()
        EinkCompat.forceGlobalRefresh(EinkCompat.MODE_CLEAN)
        EventLog.log(EventLog.SRC_LOCK, "EXIT_CLEAR", "pass=0 delay=0ms")
        val exitHandler = Handler(Looper.getMainLooper())
        EXIT_REFRESH_DELAYS_MS.forEachIndexed { index, delay ->
            exitHandler.postDelayed({
                EinkCompat.forceGlobalRefresh(EinkCompat.MODE_CLEAN)
                EventLog.log(EventLog.SRC_LOCK, "EXIT_CLEAR", "pass=${index + 1} delay=${delay}ms")
            }, delay)
        }
    }

    /** Redraw plus one clearing pass over the whole panel. */
    private fun fullRefresh() {
        lastFullRefreshMs = SystemClock.elapsedRealtime()
        val root = window.decorView

        if (EinkCompat.isSupported) {
            // Vendor path: draw the content, then ask the HAL for one clearing
            // waveform pass. Saves the two extra full frames and the 100 ms of
            // wake lock the flash below costs on every launch.
            root.setBackgroundColor(0xFFFFFFFF.toInt())
            updateDisplay()
            root.post { EinkCompat.forceGlobalRefresh(EinkCompat.MODE_CLEAN) }
            return
        }

        val panel = findViewById<FrameLayout>(R.id.touchInterceptor)
        val flash = View(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        panel.addView(flash, FrameLayout.LayoutParams(-1, -1))
        flash.postOnAnimation {
            flash.postOnAnimation {
                handler.postDelayed({
                    panel.removeView(flash)
                    updateDisplay()
                }, EINK_FULL_REFRESH_DELAY_MS)
            }
        }
    }

    // ════════ Display ════════

    /** Accept both WMO codes and older OpenWeatherMap cache entries. */
    private fun weatherIconForCode(code: String, fallbackDesc: String, isDay: Boolean): Int {
        val clear = if (isDay && !code.endsWith("n")) R.drawable.ic_weather_sun else R.drawable.ic_weather_moon
        val condition = code.toIntOrNull() ?: when (code.take(2)) {
            "01" -> 0
            "02" -> 2
            "03", "04" -> 3
            "09", "10" -> 61
            "11" -> 95
            "13" -> 71
            "50" -> 45
            else -> {
                val desc = fallbackDesc.lowercase()
                when {
                    "гроз" in desc -> 95
                    "снег" in desc || "метел" in desc -> 71
                    "дожд" in desc || "ливен" in desc -> 61
                    "морос" in desc -> 51
                    "туман" in desc || "дымк" in desc -> 45
                    "пасмурн" in desc -> 3
                    "облачн" in desc -> 2
                    "ясн" in desc -> 0
                    else -> -1
                }
            }
        }
        return when (condition) {
            0 -> clear
            1, 2 -> R.drawable.ic_weather_partly
            3 -> R.drawable.ic_weather_cloud
            45, 48 -> R.drawable.ic_weather_fog
            in 51..57 -> R.drawable.ic_weather_drizzle
            in 61..67, in 80..82 -> R.drawable.ic_weather_rain
            in 71..77, 85, 86 -> R.drawable.ic_weather_snow
            95, 96, 99 -> R.drawable.ic_weather_storm
            else -> R.drawable.ic_weather_thermometer
        }
    }

    private fun TextView.setWeatherIcon(resource: Int, size: Int) {
        val icon = ContextCompat.getDrawable(context, resource) ?: return
        icon.setBounds(0, 0, size, size)
        compoundDrawablePadding = (4 * resources.displayMetrics.density).roundToInt()
        setCompoundDrawablesRelative(icon, null, null, null)
    }

    private fun degrees(temp: Int): String = if (temp > 0) "+$temp°" else "$temp°"

    private fun buildForecastSlot(item: WeatherData.ForecastItem, baseSp: Float): View {
        val slot = layoutInflater.inflate(R.layout.weather_forecast_slot, weatherForecastRow, false)
        slot.findViewById<TextView>(R.id.forecastHour).apply {
            text = item.hour
            textSize = baseSp
        }
        slot.findViewById<TextView>(R.id.forecastTemperature).apply {
            text = degrees(item.temp)
            textSize = baseSp + 2f
            setWeatherIcon(weatherIconForCode(item.icon, "", item.isDay), (textSize * 1.25f).roundToInt())
        }
        if (item.hasPrecip) slot.findViewById<TextView>(R.id.forecastPrecip).apply {
            text = if (item.precipMm > 0.0) "${item.pop}%\n" + getString(R.string.weather_precip_mm, item.precipMm)
                else "${item.pop}%"
            textSize = baseSp - 1f
            visibility = View.VISIBLE
        }
        return slot
    }

    private fun getModuleView(key: String): View? = when (key) {
        "clock" -> findViewById(R.id.headerModule)
        // Weather now lives inside the header row, so it owns no slot in the
        // stack. The key stays valid for saved orders; mapNotNull skips it.
        "weather" -> null
        "news" -> newsSection
        "notes" -> stickersSection
        "book" -> bookSlot
        else -> null
    }

    private fun reorderModules() {
        val order = PrefsManager.getModulesOrder(this)
        if (order == renderedOrder) return
        renderedOrder = order
        val moduleViews = order.mapNotNull { getModuleView(it) }

        // Remove all module views from container
        for (view in moduleViews) {
            mainContainer.removeView(view)
        }

        // Re-add in saved order
        for (view in moduleViews) {
            mainContainer.addView(view)
        }
    }

    /**
     * Applies the clock-position setting to the whole header row: the clock and
     * the weather always sit on opposite sides, so putting the clock on the
     * right swaps their order and mirrors the alignment of both.
     */
    private fun applyClockPosition() {
        val clockOnRight = PrefsManager.getClockPosition(this) == "right"
        if (renderedClockRight == clockOnRight) return
        renderedClockRight = clockOnRight
        val clockGravity = if (clockOnRight) Gravity.END else Gravity.START
        val weatherGravity = if (clockOnRight) Gravity.START else Gravity.END

        clockText.gravity = clockGravity
        dateText.gravity = clockGravity

        val lp = clockText.layoutParams as LinearLayout.LayoutParams
        lp.gravity = clockGravity
        clockText.layoutParams = lp

        val dlp = dateText.layoutParams as LinearLayout.LayoutParams
        dlp.gravity = clockGravity
        dateText.layoutParams = dlp

        weatherSummary.gravity = weatherGravity
        weatherCurrentText.gravity = weatherGravity
        weatherDayNightText.gravity = weatherGravity
        weatherForecastRow.gravity = weatherGravity

        // The 12dp gap belongs between the two columns, so it moves to whichever
        // side of the weather block faces the clock.
        val gap = (12 * resources.displayMetrics.density).toInt()
        (weatherSummary.layoutParams as LinearLayout.LayoutParams).apply {
            marginStart = if (clockOnRight) 0 else gap
            marginEnd = if (clockOnRight) gap else 0
            weatherSummary.layoutParams = this
        }

        // Re-add in the right order only when it actually changed; removeAllViews
        // on every redraw would throw away the forecast slots for nothing.
        val clockFirst = headerRow.getChildAt(0) === clockSection
        if (clockFirst == clockOnRight) {
            headerRow.removeView(clockSection)
            headerRow.removeView(weatherSummary)
            if (clockOnRight) {
                headerRow.addView(weatherSummary)
                headerRow.addView(clockSection)
            } else {
                headerRow.addView(clockSection)
                headerRow.addView(weatherSummary)
            }
        }
    }

    /**
     * The headlines to draw, held steady between redraws. A new selection is
     * made only when [json] differs from the one the current selection came
     * from — a fresh fetch, or the first draw of this lock cycle.
     */
    private fun pickNewsToShow(json: String, displayCount: Int): List<NewsItem> {
        val shuffle = PrefsManager.isNewsShuffle(this)
        if (json == newsSelectionSource && displayCount == newsSelectionCount && shuffle == previousShuffle) {
            return newsSelection
        }
        var items = NewsFetcher.itemsFromJson(json)
        previousShuffle = shuffle
        if (shuffle) {
            items = items.shuffled()
        }
        newsSelection = items.take(displayCount)
        newsSelectionSource = json
        newsSelectionCount = displayCount
        return newsSelection
    }

    private var previousShuffle = false
    private var renderedOrder: List<String>? = null
    private var renderedClockRight: Boolean? = null
    private data class WeatherStyle(val json: String, val size: Float)
    private data class NewsStyle(val json: String, val count: Int, val shuffle: Boolean,
                                val onlyHeader: Boolean, val titleSize: Float, val bodySize: Float)
    private data class NotesStyle(val json: String, val columns: Int, val size: Float)
    private data class BookStyle(val json: String, val showBook: Boolean, val background: Boolean, val size: Float)
    private var renderedWeather: WeatherStyle? = null
    private var renderedNews: NewsStyle? = null
    private var renderedNotes: NotesStyle? = null
    private var renderedBook: BookStyle? = null
    private val coverExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var coverTask: java.util.concurrent.Future<*>? = null
    private data class CoverRequest(val url: String, val width: Int, val height: Int)
    private var coverRequest: CoverRequest? = null
    private var currentCover: android.graphics.Bitmap? = null
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("dd.MM.yyyy, EEEE", Locale("ru"))

    private fun updateDisplay() {
        val now = Date()
        val ctx = this

        // Reorder modules according to saved order
        reorderModules()

        // Apply clock position (left/right)
        applyClockPosition()

        // Clock
        if (PrefsManager.isBlockClockEnabled(ctx)) {
            timeFormat.timeZone = java.util.TimeZone.getDefault()
            val time = timeFormat.format(now)
            if (clockText.text != time) clockText.text = time
            clockText.textSize = PrefsManager.getFontSizeClock(ctx).toFloat()
            clockText.visibility = View.VISIBLE
        } else {
            clockText.visibility = View.GONE
        }

        // Battery and the missed-notification corner
        updateBattery()
        updateNotifications()

        // Date
        if (PrefsManager.isBlockClockEnabled(ctx) && PrefsManager.isShowDate(ctx)) {
            dateFormat.timeZone = timeFormat.timeZone
            val date = dateFormat.format(now)
            if (dateText.text != date) dateText.text = date
            dateText.visibility = View.VISIBLE
        } else {
            dateText.visibility = View.GONE
        }

        updateWeather()
        updateNews()
        updateNotes()
        updateBook()
    }

    private fun updateWeather() {
        val style = WeatherStyle(if (PrefsManager.isBlockWeatherEnabled(this)) PrefsManager.getWeatherCacheJson(this) else "",
            PrefsManager.getFontSizeWeather(this).toFloat())
        if (style == renderedWeather) return
        renderedWeather = style
        weatherForecastRow.visibility = View.GONE
        val weatherJson = style.json
        if (weatherJson.isNotBlank()) {
            val weather = WeatherData.fromJson(weatherJson)
            if (weather != null) {
                val weatherFontSize = style.size
                val icon = weatherIconForCode(weather.currentIcon, weather.currentDesc, weather.currentIsDay)
                weatherCurrentText.text = degrees(weather.currentTemp) + "C"
                weatherCurrentText.textSize = weatherFontSize + 2f
                weatherCurrentText.setWeatherIcon(icon, (weatherCurrentText.textSize * 1.35f).roundToInt())
                weatherDayNightText.text = "↑ ${degrees(weather.dayTemp)}   ↓ ${degrees(weather.nightTemp)}"
                weatherDayNightText.textSize = (weatherFontSize - 3f).coerceAtLeast(10f)
                weatherSummary.visibility = View.VISIBLE

                val slotSize = (weatherFontSize - 5f).coerceIn(9f, 11f)
                weatherForecastRow.removeAllViews()
                if (weather.forecast.isNotEmpty()) {
                    for (item in weather.forecast) {
                        weatherForecastRow.addView(buildForecastSlot(item, slotSize))
                    }
                    weatherForecastRow.visibility = View.VISIBLE
                } else {
                    weatherForecastRow.visibility = View.GONE
                }
            } else {
                weatherSummary.visibility = View.GONE
            }
        } else {
            weatherSummary.visibility = View.GONE
        }
    }

    private fun updateNews() {
        val style = NewsStyle(if (PrefsManager.isBlockNewsEnabled(this)) PrefsManager.getNewsCacheJson(this) else "",
            PrefsManager.getNewsDisplayCount(this), PrefsManager.isNewsShuffle(this), PrefsManager.isNewsOnlyHeader(this),
            PrefsManager.getFontSizeNews(this).toFloat(), PrefsManager.getFontSizeNewsBody(this).toFloat())
        if (style == renderedNews) return
        renderedNews = style
        val newsJson = style.json
        if (newsJson.isNotBlank()) {
            val items = pickNewsToShow(newsJson, style.count)
            if (items.isNotEmpty()) {
                val onlyHeader = style.onlyHeader
                val headerSize = style.titleSize
                val bodySize = style.bodySize
                if (onlyHeader) {
                    newsText.text = items.joinToString("\n") { "\u2022 ${it.title}" }
                    newsText.textSize = headerSize
                } else {
                    val sb = android.text.SpannableStringBuilder()
                    for ((i, item) in items.withIndex()) {
                        if (i > 0) sb.append("\n\n")
                        val titleStart = sb.length
                        sb.append("\u2022 ${item.title}")
                        sb.setSpan(
                            android.text.style.RelativeSizeSpan(headerSize / bodySize),
                            titleStart, sb.length,
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        sb.setSpan(
                            android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                            titleStart, sb.length,
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        if (item.body.isNotBlank()) {
                            sb.append("\n")
                            sb.append(item.body)
                        }
                    }
                    newsText.text = sb
                    newsText.textSize = bodySize
                }
                newsSection.visibility = View.VISIBLE
            } else {
                newsSection.visibility = View.GONE
            }
        } else {
            newsSection.visibility = View.GONE
        }
    }

    private fun updateNotes() {
        val ctx = this
        val style = NotesStyle(if (PrefsManager.isBlockNotesEnabled(ctx)) PrefsManager.getStickersJson(ctx) else "[]",
            PrefsManager.getNotesColumns(ctx).coerceIn(1, 3), PrefsManager.getFontSizeNotes(ctx).toFloat())
        if (style == renderedNotes) return
        renderedNotes = style
        try {
            val stickersJson = style.json
            val allStickers = JSONArray(stickersJson)
            val visibleStickers = (0 until allStickers.length())
                .map { allStickers.getJSONObject(it) }
                .filter { it.optBoolean("visible", true) }

            if (visibleStickers.isNotEmpty()) {
                stickersSection.removeAllViews()
                val columns = style.columns
                val notesFontSize = style.size
                for (i in visibleStickers.indices step columns) {
                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = 8 }
                    }
                    for (col in 0 until columns) {
                        if (i + col < visibleStickers.size) {
                            row.addView(buildStickerView(visibleStickers[i + col], notesFontSize))
                        } else {
                            row.addView(View(ctx), LinearLayout.LayoutParams(0, 0, 1f))
                        }
                    }
                    stickersSection.addView(row)
                }
                stickersSection.visibility = View.VISIBLE
            } else {
                stickersSection.visibility = View.GONE
            }
        } catch (e: Exception) {
            stickersSection.visibility = View.GONE
        }
    }

    private fun updateBook() {
        val style = BookStyle(PrefsManager.getBookmateCacheJson(this), !music.visible && PrefsManager.isBlockBookEnabled(this),
            !music.visible && PrefsManager.isBookBackgroundEnabled(this), PrefsManager.getFontSizeBook(this).toFloat())
        if (style != renderedBook) {
            renderedBook = style
            val book = if (style.showBook || style.background) BookData.fromJson(style.json)?.takeIf { it.title.isNotBlank() } else null
            bookSection.visibility = if (book != null && style.showBook) View.VISIBLE else View.GONE
            bookSlot.visibility = if (music.visible || bookSection.visibility == View.VISIBLE) View.VISIBLE else View.GONE
            if (book != null && style.showBook) {
                bookTitleText.text = book.title
                bookTitleText.textSize = style.size
                bookAuthorText.text = book.author
                bookAuthorText.textSize = (style.size - 1f).coerceAtLeast(8f)
                bookAnnotationText.text = book.annotation
                bookAnnotationText.textSize = (style.size - 2f).coerceAtLeast(8f)
            }
            val metrics = resources.displayMetrics
            val width = if (style.background) metrics.widthPixels else bookCoverImage.layoutParams.width
            val height = if (style.background) metrics.heightPixels else width * 2
            val request = book?.coverUrl?.takeIf { it.isNotBlank() }?.let {
                CoverRequest(it, width.coerceAtLeast(1), height.coerceAtLeast(1))
            }
            if (request != coverRequest) {
                coverTask?.cancel(true)
                coverTask = null
                coverRequest = request
                currentCover = null
            }
            showCover()
        }
        val request = coverRequest ?: return
        if (currentCover != null || coverTask != null) return
        val ctx = applicationContext
        coverTask = coverExecutor.submit {
            val bitmap = ImageCache.load(ctx, request.url, request.width, request.height)
            handler.post {
                if (coverRequest !== request || isDestroyed || isFinishing) return@post
                coverTask = null
                currentCover = bitmap
                showCover()
            }
        }
    }

    private fun showCover() {
        val style = renderedBook ?: return
        bookCoverImage.setImageBitmap(if (style.showBook) currentCover else null)
        backgroundImage.setImageBitmap(if (style.background) currentCover else null)
        bookCoverImage.visibility = if (style.showBook && currentCover != null) View.VISIBLE else View.GONE
        backgroundImage.visibility = if (style.background && currentCover != null) View.VISIBLE else View.GONE
    }

    // ════════ Sticker view builder ════════

    @Suppress("SetTextI18n")
    private fun buildStickerView(sticker: org.json.JSONObject, notesFontSize: Float = 13f): FrameLayout {
        val ctx = this
        val frame = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 4
                marginEnd = 4
            }
            setBackgroundResource(R.drawable.section_border)
            setPadding(10, 10, 10, 10)
        }

        val nameLabel = TextView(ctx).apply {
            text = sticker.optString("name", "")
            textSize = 12f
            setTextColor(0xFF888888.toInt())
        }
        frame.addView(nameLabel)

        val notes = sticker.optJSONArray("notes") ?: JSONArray()
        if (notes.length() > 0) {
            val sb = android.text.SpannableStringBuilder()
            for (i in 0 until notes.length()) {
                val note = notes.getJSONObject(i)
                val text = note.optString("text", "")
                val completed = note.optBoolean("completed", false)
                if (i > 0) sb.append("\n")
                val line = "\u2022 $text"
                val start = sb.length
                sb.append(line)
                if (completed) {
                    sb.setSpan(StrikethroughSpan(), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            val notesView = TextView(ctx).apply {
                this.text = sb
                textSize = notesFontSize
                setTextColor(0xFF000000.toInt())
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                // 24dp in pixels, matching the offset the news and book sections
                // use. The old value was 20 raw pixels, which is shorter than the
                // 12sp name label on this density, so the notes overlapped it.
                ).apply { topMargin = (24 * resources.displayMetrics.density).toInt() }
                setLineSpacing(0f, 1.3f)
            }
            frame.addView(notesView)
        }

        return frame
    }

    // ════════ Receivers ════════

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerReceivers() {
        val system = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        system.addAction(Intent.ACTION_BATTERY_CHANGED)
        lastBattery = ContextCompat.registerReceiver(this, receiver, system, ContextCompat.RECEIVER_EXPORTED)
        val internal = IntentFilter().apply {
            addAction(ACTION_FINISH)
            addAction(ScreenSaverService.ACTION_DATA_UPDATED)
            addAction(ACTION_UPDATE_DISPLAY)
        }
        ContextCompat.registerReceiver(this, internalReceiver, internal, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private val internalReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = receiver.onReceive(context, intent)
    }

    private fun unregisterReceivers() {
        unregisterReceiver(receiver)
        unregisterReceiver(internalReceiver)
    }
}
