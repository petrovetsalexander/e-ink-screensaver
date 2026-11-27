package com.eink.screensaver

import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.format.DateUtils
import android.view.KeyEvent
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.eink.screensaver.data.ImageCache
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.roundToInt

/** Observes the players exposed to our enabled notification listener. All controller callbacks run on main. */
internal class MusicPanel(
    private val root: View,
    private val trackChanged: () -> Unit,
    private val visibilityChanged: (Boolean) -> Unit
) {
    private val ctx = root.context
    private val manager = ctx.getSystemService(MediaSessionManager::class.java)
    private val listener = ComponentName(ctx, NotificationListener::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val title = root.findViewById<TextView>(R.id.musicTitle)
    private val artist = root.findViewById<TextView>(R.id.musicArtist)
    private val cover = root.findViewById<ImageView>(R.id.musicCover)
    private val previous = root.findViewById<ImageButton>(R.id.musicPrevious)
    private val toggle = root.findViewById<ImageButton>(R.id.musicToggle)
    private val next = root.findViewById<ImageButton>(R.id.musicNext)
    private val seek = root.findViewById<SeekBar>(R.id.musicSeek)
    private val time = root.findViewById<TextView>(R.id.musicTime)
    private val queue = root.findViewById<LinearLayout>(R.id.musicQueue)
    private val nextTitle = queue.findViewById<TextView>(R.id.queueTitle)
    private val nextArtist = queue.findViewById<TextView>(R.id.queueArtist)
    private val nextCover = queue.findViewById<ImageView>(R.id.queueCover)

    private val controllers = linkedMapOf<MediaSession.Token, MediaController>()
    private val callbacks = mutableMapOf<MediaSession.Token, MediaController.Callback>()
    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { replaceSessions(it.orEmpty()) }
    private var registered = false
    private var selected: MediaController? = null
    private var state: PlaybackState? = null
    private var metadata: MediaMetadata? = null
    private var duration = 0L
    private var interactive = false
    private var dragging = false
    private var seekTarget: MediaSession.Token? = null
    private var lastQueueId = MediaSession.QueueItem.UNKNOWN_ID.toLong()
    private val artworkExecutor = Executors.newSingleThreadExecutor()
    private class ArtworkRequest(val uri: Uri)
    private val artworkTasks = mutableMapOf<ImageView, Future<*>>()
    private val tick = Runnable { updatePosition() }
    val visible get() = selected != null

    init {
        previous.setOnClickListener { selected?.transportControls?.skipToPrevious() }
        next.setOnClickListener { selected?.transportControls?.skipToNext() }
        toggle.setOnClickListener {
            val player = selected ?: return@setOnClickListener
            val playing = isPlaying(state?.state)
            val action = if (playing) PlaybackState.ACTION_PAUSE else PlaybackState.ACTION_PLAY
            when {
                supports(action) -> if (playing) player.transportControls.pause() else player.transportControls.play()
                supports(PlaybackState.ACTION_PLAY_PAUSE) -> {
                    for (event in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                        player.dispatchMediaButtonEvent(KeyEvent(event, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
                    }
                }
            }
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) {
                dragging = true
                seekTarget = selected?.sessionToken
            }
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser || duration <= 0) return
                val position = (duration * (value.toDouble() / bar.max)).toLong()
                showTime(position)
                if (!dragging && supports(PlaybackState.ACTION_SEEK_TO)) selected?.transportControls?.seekTo(position)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                if (seekTarget != null && seekTarget == selected?.sessionToken && duration > 0 &&
                    supports(PlaybackState.ACTION_SEEK_TO)) {
                    selected?.transportControls?.seekTo((duration * (bar.progress.toDouble() / bar.max)).toLong())
                }
                seekTarget = null
                updatePosition()
            }
        })
    }

    fun connect() {
        try {
            if (!registered) {
                manager.addOnActiveSessionsChangedListener(sessionsChanged, listener, main)
                registered = true
            }
            replaceSessions(manager.getActiveSessions(listener))
        } catch (_: SecurityException) {
            disconnect()
        }
    }

    fun disconnect() {
        if (registered) manager.removeOnActiveSessionsChangedListener(sessionsChanged)
        registered = false
        replaceSessions(emptyList())
    }

    fun close() {
        disconnect()
        artworkTasks.values.forEach { it.cancel(true) }
        artworkTasks.clear()
        main.removeCallbacks(tick)
        artworkExecutor.shutdownNow()
    }

    fun setInteractive(value: Boolean) {
        interactive = value
        updatePosition()
    }

    private fun replaceSessions(players: List<MediaController>) {
        val active = if (registered) players else emptyList()
        val tokens = active.map { it.sessionToken }.toSet()
        for (token in controllers.keys.toList() - tokens) remove(token)
        for (player in active) {
            val token = player.sessionToken
            if (token in controllers) continue
            val callback = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) = selectPlayer()
                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    if (selected?.sessionToken == token) updateMetadata(metadata)
                }
                override fun onQueueChanged(queue: MutableList<MediaSession.QueueItem>?) {
                    if (selected?.sessionToken == token) updateQueue(queue)
                }
                override fun onSessionDestroyed() {
                    remove(token)
                    selectPlayer()
                }
            }
            controllers[token] = player
            callbacks[token] = callback
            player.registerCallback(callback, main)
        }
        selectPlayer(active.mapNotNull { controllers[it.sessionToken] })
    }

    private fun remove(token: MediaSession.Token) {
        val player = controllers.remove(token)
        callbacks.remove(token)?.let { player?.unregisterCallback(it) }
    }

    private fun selectPlayer(players: List<MediaController> = controllers.values.toList()) {
        val candidate = players.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: players.firstOrNull { isPlaying(it.playbackState?.state) }
            ?: selected?.takeIf { it.sessionToken in controllers && it.playbackState?.state == PlaybackState.STATE_PAUSED }
        val changed = candidate?.sessionToken != selected?.sessionToken
        val wasVisible = visible
        selected = candidate
        state = candidate?.playbackState
        if (changed) {
            seekTarget = null
            root.visibility = if (visible) View.VISIBLE else View.GONE
            updateMetadata(candidate?.metadata, playerChanged = candidate != null)
            if (visible != wasVisible) visibilityChanged(visible)
        }
        if (candidate == null) {
            main.removeCallbacks(tick)
            return
        }
        val playing = isPlaying(state?.state)
        toggle.setImageResource(if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
        toggle.contentDescription = ctx.getString(if (playing) R.string.music_pause else R.string.music_play)
        val action = if (playing) PlaybackState.ACTION_PAUSE else PlaybackState.ACTION_PLAY
        enable(toggle, supports(action) || supports(PlaybackState.ACTION_PLAY_PAUSE))
        enable(previous, supports(PlaybackState.ACTION_SKIP_TO_PREVIOUS))
        enable(next, supports(PlaybackState.ACTION_SKIP_TO_NEXT))
        if (lastQueueId != state?.activeQueueItemId) {
            updateQueue(candidate.queue)
            if (playing) trackChanged()
        }
        updatePosition()
    }

    private fun enable(button: ImageButton, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else 0.35f
    }

    private fun supports(action: Long) = ((state?.actions ?: 0L) and action) != 0L

    private fun updateMetadata(value: MediaMetadata?, playerChanged: Boolean = false) {
        val old = metadata?.description
        val description = value?.description
        val changed = playerChanged || description != null && (old?.mediaId != description.mediaId ||
            old?.title?.toString() != description.title?.toString() ||
            old?.subtitle?.toString() != description.subtitle?.toString() ||
            old?.iconUri != description.iconUri || (old?.iconBitmap == null && description.iconBitmap != null))
        metadata = value
        seekTarget = null
        duration = value?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        title.text = description?.title ?: ctx.getString(R.string.music_playing)
        artist.text = value?.getText(MediaMetadata.METADATA_KEY_ARTIST) ?: description?.subtitle
        artist.visibility = if (artist.text.isNullOrBlank()) View.GONE else View.VISIBLE
        val bitmap = value?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: description?.iconBitmap
        val uri = value?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)?.let(Uri::parse) ?: description?.iconUri
        if (changed || bitmap != null || uri == null || (cover.tag as? ArtworkRequest)?.uri != uri) {
            setArtwork(cover, bitmap, uri, ctx.resources.displayMetrics.widthPixels / 2)
        }
        updateQueue(selected?.queue)
        updatePosition()
        if (changed) trackChanged()
    }

    private fun setArtwork(target: ImageView, bitmap: Bitmap?, uri: Uri?, pixels: Int) {
        artworkTasks.remove(target)?.cancel(true)
        val request = if (bitmap == null && uri != null) ArtworkRequest(uri) else null
        target.tag = request
        val thumbnail = target !== cover
        if (thumbnail && bitmap == null) target.setImageResource(R.drawable.ic_queue_music)
        else target.setImageBitmap(bitmap)
        target.visibility = if (thumbnail || bitmap != null) View.VISIBLE else View.GONE
        if (bitmap != null || uri == null) return
        artworkTasks[target] = artworkExecutor.submit {
            val image = try {
                when (uri.scheme) {
                    "content", "android.resource" -> ImageDecoder.decodeBitmap(
                        ImageDecoder.createSource(ctx.contentResolver, uri)
                    ) { decoder, info, _ ->
                        val longest = maxOf(info.size.width, info.size.height)
                        if (longest > pixels) {
                            val scale = pixels.toDouble() / longest
                            decoder.setTargetSize((info.size.width * scale).roundToInt().coerceAtLeast(1),
                                (info.size.height * scale).roundToInt().coerceAtLeast(1))
                        }
                    }
                    "https" -> ImageCache.load(ctx, uri.toString(), pixels, pixels)
                    else -> null
                }
            } catch (_: Exception) { null }
            main.post {
                if (!artworkExecutor.isShutdown && target.tag === request && image != null) {
                    target.setImageBitmap(image)
                    target.visibility = View.VISIBLE
                    if (target === cover) trackChanged()
                } else if (target.tag === request && image == null) {
                    target.tag = null
                }
            }
        }
    }

    private fun updateQueue(items: List<MediaSession.QueueItem>?) {
        lastQueueId = state?.activeQueueItemId ?: MediaSession.QueueItem.UNKNOWN_ID.toLong()
        val list = items.orEmpty()
        val id = metadata?.description?.mediaId
        var index = list.indexOfFirst { it.queueId == lastQueueId }
        if (index < 0 && id != null && list.count { it.description.mediaId == id } == 1) {
            index = list.indexOfFirst { it.description.mediaId == id }
        }
        val track = if (index >= 0) list.getOrNull(index + 1)?.description else null
        queue.visibility = if (track?.title.isNullOrBlank()) View.GONE else View.VISIBLE
        nextTitle.text = track?.title
        val performer = track?.extras?.getCharSequence(MediaMetadata.METADATA_KEY_ARTIST)
            ?.takeIf { it.isNotBlank() } ?: track?.subtitle
        nextArtist.text = performer
        nextArtist.visibility = if (performer.isNullOrBlank()) View.GONE else View.VISIBLE
        setArtwork(nextCover, track?.iconBitmap, track?.iconUri, nextCover.layoutParams.width)
    }

    private fun showTime(position: Long) {
        val label = DateUtils.formatElapsedTime(position / 1000) + " / " + DateUtils.formatElapsedTime(duration / 1000)
        if (time.text != label) time.text = label
    }

    private fun updatePosition() {
        main.removeCallbacks(tick)
        val playback = state ?: return
        val known = duration > 0 && playback.position >= 0
        seek.visibility = if (known) View.VISIBLE else View.GONE
        time.visibility = seek.visibility
        seek.isEnabled = known && supports(PlaybackState.ACTION_SEEK_TO)
        if (!known || dragging) return
        val elapsed = if (playback.state == PlaybackState.STATE_PLAYING && playback.lastPositionUpdateTime > 0)
            (SystemClock.elapsedRealtime() - playback.lastPositionUpdateTime).coerceAtLeast(0) else 0
        val position = (playback.position + (elapsed * playback.playbackSpeed.toDouble()).toLong()).coerceIn(0, duration)
        seek.progress = (position.toDouble() / duration * seek.max).roundToInt()
        showTime(position)
        if (interactive && playback.state == PlaybackState.STATE_PLAYING) main.postDelayed(tick, 1000)
    }

    private fun isPlaying(state: Int?): Boolean = when (state) {
        PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING,
        PlaybackState.STATE_SKIPPING_TO_NEXT, PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
        PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> true
        else -> false
    }
}
