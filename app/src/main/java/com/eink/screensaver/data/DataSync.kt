package com.eink.screensaver.data

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.eink.screensaver.PrefsManager as Prefs
import com.eink.screensaver.R
import com.eink.screensaver.ScreenSaverService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** One writer for manual and scheduled refreshes. Settings edits and cache commits
 * share a short lock, while all network work runs outside it. */
internal object DataSync {
    const val BOOK_INTERVAL_MIN = 60
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private data class Weather(val city: String, val step: Int, val slots: Int)
    private data class News(val url: String, val count: Int, val tags: List<String>)

    /** Null means no visible consumer. Failed sources retry at their configured interval. */
    fun nextDelay(ctx: Context, retryOverdue: Boolean = false): Long? {
        val now = System.currentTimeMillis()
        val delays = mutableListOf<Long>()
        fun add(time: Long, minutes: Int) {
            val interval = minutes.coerceAtLeast(1) * 60_000L
            val remaining = if (time in 1..now) (interval - (now - time)).coerceAtLeast(0) else 0L
            delays.add(if (remaining == 0L && retryOverdue) interval else remaining)
        }
        if (Prefs.isWeatherEnabled(ctx)) add(Prefs.getWeatherCacheTimeMs(ctx), Prefs.getWeatherIntervalMin(ctx))
        if (Prefs.isNewsEnabled(ctx)) add(Prefs.getNewsCacheTimeMs(ctx), Prefs.getNewsIntervalMin(ctx))
        if (Prefs.isBookmateEnabled(ctx)) {
            val time = if (Prefs.getBookmateCacheJson(ctx).isBlank()) 0L else Prefs.getBookmateCacheTimeMs(ctx)
            add(time, BOOK_INTERVAL_MIN)
        }
        return delays.minOrNull()
    }

    fun start(ctx: Context, manual: Boolean, active: () -> Boolean = { true },
              done: (List<Int>) -> Unit): Future<*> {
        val requested = System.currentTimeMillis()
        return executor.submit {
            val results = mutableListOf<Int>()
            var changed = false

            fun <K : Any> refresh(key: () -> K?, minutes: Int, time: () -> Long,
                                  cached: () -> String, save: (String) -> Unit,
                                  ok: Int, failure: Int, fetch: (K) -> String?) {
                if (!active()) return
                val source = synchronized(Prefs) { key() } ?: return
                val timestamp = time()
                if (cached().isNotBlank() && timestamp in 1..System.currentTimeMillis()) {
                    if (manual && timestamp >= requested) {
                        results.add(ok)
                        return
                    }
                    if (!manual && System.currentTimeMillis() - timestamp < minutes * 60_000L) return
                }
                val json = fetch(source)
                synchronized(Prefs) {
                    if (!active() || key() != source) return
                    if (json == null) {
                        results.add(failure)
                    } else {
                        if (json != cached()) changed = true
                        save(json)
                        results.add(ok)
                    }
                }
            }

            try {
                refresh({
                    Prefs.getWeatherCity(ctx).takeIf { it.isNotBlank() && (manual || Prefs.isWeatherEnabled(ctx)) }
                        ?.let { Weather(it, Prefs.getWeatherStepHours(ctx), Prefs.getWeatherSlots(ctx)) }
                }, Prefs.getWeatherIntervalMin(ctx), { Prefs.getWeatherCacheTimeMs(ctx) },
                    { Prefs.getWeatherCacheJson(ctx) }, { Prefs.setWeatherCache(ctx, it) },
                    R.string.weather_ok, R.string.weather_fail) {
                    WeatherFetcher.fetch(it.city, it.step, it.slots)?.toJson()
                }
                refresh({
                    Prefs.getNewsRssUrl(ctx).takeIf { it.isNotBlank() && (manual || Prefs.isNewsEnabled(ctx)) }
                        ?.let { News(it, Prefs.getNewsDownloadCount(ctx), Prefs.getNewsBodyTagList(ctx)) }
                }, Prefs.getNewsIntervalMin(ctx), { Prefs.getNewsCacheTimeMs(ctx) },
                    { Prefs.getNewsCacheJson(ctx) }, { Prefs.setNewsCache(ctx, it) },
                    R.string.news_ok, R.string.news_fail) {
                    NewsFetcher.fetch(it.url, it.count, it.tags)?.takeIf { items -> items.isNotEmpty() }
                        ?.let(NewsFetcher::itemsToJson)
                }
                refresh({
                    Prefs.getBookmateUserId(ctx).takeIf { it.isNotBlank() && (manual || Prefs.isBookmateEnabled(ctx)) }
                }, BOOK_INTERVAL_MIN, { Prefs.getBookmateCacheTimeMs(ctx) },
                    { Prefs.getBookmateCacheJson(ctx) }, { Prefs.setBookmateCache(ctx, it) },
                    R.string.book_ok, R.string.book_fail) { BookmateFetcher.fetch(it)?.toJson() }

                if (R.string.book_ok in results && active()) {
                    val url = BookData.fromJson(Prefs.getBookmateCacheJson(ctx))?.coverUrl
                    if (!url.isNullOrBlank()) {
                        results.add(if (ImageCache.prefetch(ctx, url)) R.string.cover_ok else R.string.cover_fail)
                    }
                }
            } finally {
                main.post {
                    if (active()) {
                        if (changed) ctx.sendBroadcast(Intent(ScreenSaverService.ACTION_DATA_UPDATED).setPackage(ctx.packageName))
                        done(results)
                    }
                }
            }
        }
    }
}
