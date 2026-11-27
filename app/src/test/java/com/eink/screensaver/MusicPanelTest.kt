package com.eink.screensaver

import android.app.Application
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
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
import org.robolectric.android.controller.ActivityController

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w360dp-h800dp",
    shadows = [MusicPanelTest.RecordingKeyguard::class])
class MusicPanelTest {
    @org.robolectric.annotation.Implements(KeyguardManager::class)
    class RecordingKeyguard : org.robolectric.shadows.ShadowKeyguardManager() {
        var requests = 0
        @org.robolectric.annotation.Implementation
        override fun requestDismissKeyguard(activity: android.app.Activity, callback: KeyguardManager.KeyguardDismissCallback?) {
            requests++
        }
    }

    private lateinit var activity: ActivityController<LockScreenActivity>
    private lateinit var session: MediaSession
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val player get() = shadowOf(session.controller)
    private val controls get() = shadowOf(session.controller.transportControls)
    private val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
        PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS

    private fun state(value: Int, available: Long = actions) {
        val state = PlaybackState.Builder().setState(value, 30000, 1f)
            .setActions(available).setActiveQueueItemId(2L).build()
        player.setPlaybackState(state)
        player.callbacks.toList().forEach { it.onPlaybackStateChanged(state) }
    }
    private fun <T : View> view(id: Int): T = activity.get().findViewById(id)

    @Before fun setup() {
        shadowOf(app).grantPermissions(app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java))
        keyguard.setIsDeviceLocked(true)
        keyguard.setKeyguardLocked(true)
        PrefsManager.setBookmateCache(app, """{"title":"My book"}""")
        PrefsManager.setBlockBookEnabled(app, true)
        session = MediaSession(app, "test-player")
        player.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, "Track two")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "Artist")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, 120000)
            .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888))
            .build())
        state(PlaybackState.STATE_PLAYING)
        shadowOf(app.getSystemService(MediaSessionManager::class.java)).addController(session.controller)
        activity = Robolectric.buildActivity(LockScreenActivity::class.java, Intent(app, LockScreenActivity::class.java)).setup()
    }

    @After fun teardown() {
        activity.pause().stop().destroy()
        session.release()
    }

    @Test fun transportAndSeekWorkOnLockedScreenAndPauseKeepsResumeAvailable() {
        assertEquals(View.VISIBLE, view<View>(R.id.musicPanel).visibility)
        assertEquals(View.GONE, view<View>(R.id.bookSection).visibility)
        assertNotNull(view<ImageView>(R.id.musicCover).drawable)
        assertEquals("Track two", view<TextView>(R.id.musicTitle).text)
        view<ImageButton>(R.id.musicNext).performClick()
        assertEquals(PlaybackState.ACTION_SKIP_TO_NEXT, controls.lastPerformedAction)
        view<ImageButton>(R.id.musicPrevious).performClick()
        assertEquals(PlaybackState.ACTION_SKIP_TO_PREVIOUS, controls.lastPerformedAction)
        view<ImageButton>(R.id.musicToggle).performClick()
        assertEquals(PlaybackState.ACTION_PAUSE, controls.lastPerformedAction)
        state(PlaybackState.STATE_PAUSED)
        view<ImageButton>(R.id.musicToggle).performClick()
        assertEquals(PlaybackState.ACTION_PLAY, controls.lastPerformedAction)
        val bar = view<SeekBar>(R.id.musicSeek)
        val args = android.os.Bundle().apply {
            putFloat(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 750f)
        }
        bar.performAccessibilityAction(android.R.id.accessibilityActionSetProgress, args)
        assertEquals(90000L, controls.seekToPositionMs)
        assertTrue(app.getSystemService(KeyguardManager::class.java).isDeviceLocked)
    }

    @Test fun tapInsidePanelControlsPlaybackAndOutsideRequestsUnlock() {
        val looper = shadowOf(android.os.Looper.getMainLooper())
        looper.idleFor(2, java.util.concurrent.TimeUnit.SECONDS)
        fun tap(view: View) {
            val bounds = android.graphics.Rect()
            assertTrue(view.getGlobalVisibleRect(bounds))
            val t = android.os.SystemClock.uptimeMillis()
            for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                val event = android.view.MotionEvent.obtain(t, t, action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
                activity.get().dispatchTouchEvent(event)
                event.recycle()
            }
            looper.idle()
        }
        val keyguard = shadowOf(activity.get().getSystemService(KeyguardManager::class.java)) as RecordingKeyguard
        val before = keyguard.requests
        tap(view(R.id.musicNext))
        assertEquals(PlaybackState.ACTION_SKIP_TO_NEXT, controls.lastPerformedAction)
        assertEquals(before, keyguard.requests)
        tap(view(R.id.unlockHintText))
        assertEquals(before + 1, keyguard.requests)
    }

    @Test fun sleepingPanelRefreshesForNewTrackButNotRepeatedMetadataOrPosition() {
        val root = activity.get().layoutInflater.inflate(R.layout.music_panel, null)
        var requests = 0
        val panel = MusicPanel(root, { requests++ }) { }
        try {
            panel.connect()
            panel.setInteractive(false)
            val before = requests
            val cover = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            val next = MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, "Track three")
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, cover).build()
            player.callbacks.toList().forEach { it.onMetadataChanged(next) }
            assertEquals(before + 1, requests)
            assertEquals("Track three", root.findViewById<TextView>(R.id.musicTitle).text)
            val image = root.findViewById<ImageView>(R.id.musicCover).drawable as android.graphics.drawable.BitmapDrawable
            assertSame(cover, image.bitmap)
            player.callbacks.toList().forEach { it.onMetadataChanged(next) }
            state(PlaybackState.STATE_PLAYING)
            assertEquals(before + 1, requests)
        } finally {
            panel.close()
        }
    }

    @Test fun upcomingQueueStartsAfterCurrentItemAndStoppedSessionRestoresBook() {
        val icons = (0..7).map { Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888) }
        val queue = (1L..7L).map {
            val description = MediaDescription.Builder().setTitle("Track " + it)
                .setSubtitle("Performer " + it).setIconBitmap(icons[it.toInt()]).build()
            MediaSession.QueueItem(description, it)
        }
        player.callbacks.single().onQueueChanged(queue)
        val rows = view<android.widget.LinearLayout>(R.id.musicQueue)
        assertEquals(2, rows.childCount) // Heading and one upcoming track.
        assertEquals("Track 3", view<TextView>(R.id.queueTitle).text)
        val nextArtist = view<TextView>(R.id.queueArtist)
        assertEquals("Performer 3", nextArtist.text)
        assertEquals(View.VISIBLE, nextArtist.visibility)
        val icon = view<ImageView>(R.id.queueCover).drawable as android.graphics.drawable.BitmapDrawable
        assertSame(icons[3], icon.bitmap)
        val other = MediaDescription.Builder().setTitle("Encore").setSubtitle("Album")
            .setExtras(android.os.Bundle().apply { putString(MediaMetadata.METADATA_KEY_ARTIST, "Guest") })
        player.callbacks.single().onQueueChanged(queue.take(2) + MediaSession.QueueItem(other.build(), 8))
        assertEquals("Guest", nextArtist.text)
        val untitledArtist = MediaDescription.Builder().setTitle("Solo").build()
        player.callbacks.single().onQueueChanged(queue.take(2) + MediaSession.QueueItem(untitledArtist, 9))
        assertEquals("Solo", view<TextView>(R.id.queueTitle).text)
        assertEquals(View.GONE, nextArtist.visibility)
        player.callbacks.single().onQueueChanged(queue.take(2))
        assertEquals(View.GONE, rows.visibility)
        val cover = view<ImageView>(R.id.musicCover)
        cover.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        assertEquals(cover.resources.displayMetrics.widthPixels / 2, cover.measuredWidth)
        assertEquals(cover.measuredWidth, cover.measuredHeight)
        player.callbacks.single().onQueueChanged(null)
        assertEquals(View.GONE, view<View>(R.id.musicQueue).visibility)
        state(PlaybackState.STATE_PLAYING, PlaybackState.ACTION_PAUSE)
        assertFalse(view<View>(R.id.musicNext).isEnabled)
        assertFalse(view<View>(R.id.musicSeek).isEnabled)
        state(PlaybackState.STATE_STOPPED)
        assertEquals(View.GONE, view<View>(R.id.musicPanel).visibility)
        assertEquals(View.VISIBLE, view<View>(R.id.bookSection).visibility)
    }
}
