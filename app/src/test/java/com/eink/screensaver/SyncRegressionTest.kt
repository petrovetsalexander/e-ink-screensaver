package com.eink.screensaver

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import com.eink.screensaver.data.DataSync
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SyncRegressionTest {
    private lateinit var ctx: Application
    private val server = MockWebServer()
    private val started = CountDownLatch(1)
    private val respond = CountDownLatch(1)

    @Before fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        PrefsManager.setEnabled(ctx, true)
        PrefsManager.setBookmateUserId(ctx, "")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                started.countDown()
                respond.await(10, TimeUnit.SECONDS)
                return MockResponse().setBody("<rss><channel><item><title>Old feed</title></item></channel></rss>")
            }
        }
        PrefsManager.setNewsRssUrl(ctx, server.url("/feed").toString())
    }

    @After fun tearDown() {
        respond.countDown()
        server.shutdown()
    }

    @Test fun concurrentManualAndScheduledFetchShareOneResponse() {
        val scheduled = DataSync.start(ctx, manual = false) {}
        assertTrue(started.await(10, TimeUnit.SECONDS))
        val manual = DataSync.start(ctx, manual = true) {}
        respond.countDown()
        scheduled.get(10, TimeUnit.SECONDS)
        manual.get(10, TimeUnit.SECONDS)
        assertEquals(1, server.requestCount)
        assertTrue(PrefsManager.getNewsCacheJson(ctx).contains("Old feed"))
    }

    @Test fun clockRefreshReusesNotesUntilTheirContentChanges() {
        PrefsManager.setStickersJson(ctx, """[{"name":"Before","notes":[]}]""")
        // Android grants the app its own manifest-declared signature permission at install.
        shadowOf(ctx).grantPermissions(ctx.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val preview = Intent(ctx, LockScreenActivity::class.java)
            .putExtra(LockScreenActivity.EXTRA_PREVIEW, true)
        val activity = Robolectric.buildActivity(LockScreenActivity::class.java, preview).setup()
        val section = activity.get().findViewById<android.widget.LinearLayout>(R.id.stickersSection)
        val row = section.getChildAt(0)
        assertNotNull(row)
        fun tick() {
            ctx.sendBroadcast(Intent(LockScreenActivity.ACTION_UPDATE_DISPLAY).setPackage(ctx.packageName))
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        }
        tick()
        assertSame(row, section.getChildAt(0))
        PrefsManager.setStickersJson(ctx, """[{"name":"After","notes":[]}]""")
        tick()
        assertNotSame(row, section.getChildAt(0))
        activity.pause().stop().destroy()
    }

    @Test fun changingSourceWhileFetchingDiscardsItsReply() {
        val fetch = DataSync.start(ctx, manual = true) {}
        assertTrue(started.await(10, TimeUnit.SECONDS))
        PrefsManager.setNewsRssUrl(ctx, "")
        respond.countDown()
        fetch.get(10, TimeUnit.SECONDS)
        assertEquals("", PrefsManager.getNewsCacheJson(ctx))
        assertEquals(0L, PrefsManager.getNewsCacheTimeMs(ctx))
    }

    @Test fun unlockDuringFetchCannotRearmAlarm() {
        val service = Robolectric.buildService(ScreenSaverService::class.java).create()
        try {
            ctx.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(started.await(10, TimeUnit.SECONDS))
            ctx.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
            shadowOf(Looper.getMainLooper()).idle()
            // USER_PRESENT from our redraw is also sent on devices without a keyguard.
            assertFalse(shadowOf(ctx.getSystemService(AlarmManager::class.java)).scheduledAlarms.isEmpty())
            ScreenSaverService.onLockEnded?.invoke()
            respond.countDown()
            // The shared serial queue makes this a barrier after the cancelled request.
            DataSync.start(ctx, manual = false, active = { false }) {}.get(10, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            val alarms = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())
            assertEquals(0L, PrefsManager.getNewsCacheTimeMs(ctx))
        } finally {
            service.destroy()
        }
    }

    @Test fun changingBookIdExpiresCacheImmediatelyAndBackgroundCountsAsConsumer() {
        PrefsManager.setBlockNewsEnabled(ctx, false)
        PrefsManager.setBlockBookEnabled(ctx, false)
        PrefsManager.setBookmateUserId(ctx, "first")
        PrefsManager.setBookmateCache(ctx, "old book")
        PrefsManager.setBookmateUserId(ctx, "second")
        assertEquals("", PrefsManager.getBookmateCacheJson(ctx))
        assertEquals(0L, PrefsManager.getBookmateCacheTimeMs(ctx))
        assertNull(DataSync.nextDelay(ctx))
        PrefsManager.setBookBackgroundEnabled(ctx, true)
        assertEquals(0L, DataSync.nextDelay(ctx))
    }

    @Test fun notificationStopPersistsDisable() {
        val service = Robolectric.buildService(ScreenSaverService::class.java).create()
        service.get().onStartCommand(Intent(ScreenSaverService.ACTION_STOP), 0, 1)
        assertFalse(PrefsManager.isEnabled(ctx))
        service.destroy()
    }
}
