package com.eink.screensaver.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Serialized on background threads so prefetch and display can share the same file. */
object ImageCache {
    private const val MAX_FILE = 8L * 1024 * 1024
    private const val MAX_CACHE = 32L * 1024 * 1024

    @Synchronized
    fun prefetch(context: Context, url: String): Boolean = cachedFile(context, url) != null

    @Synchronized
    fun load(context: Context, url: String, width: Int, height: Int): Bitmap? {
        repeat(2) {
            val file = cachedFile(context, url) ?: return null
            val bounds = bounds(file)
            var sample = 1
            while ((bounds.outWidth / sample > width * 2 || bounds.outHeight / sample > height * 2) ||
                (bounds.outWidth / sample).toLong() * (bounds.outHeight / sample) > 4_000_000L) {
                sample *= 2
            }
            val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
            if (bitmap != null) return bitmap
            file.delete()
        }
        return null
    }

    private fun bounds(file: File) = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
        BitmapFactory.decodeFile(file.path, this)
    }

    private fun cachedFile(context: Context, url: String): File? {
        if (url.isBlank()) return null
        val dir = File(context.cacheDir, "book-covers").apply { mkdirs() }
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        val file = File(dir, digest.joinToString("") { "%02x".format(it) })
        if (file.exists() && bounds(file).outWidth > 0) {
            file.setLastModified(System.currentTimeMillis())
            return file
        }
        var connection: HttpURLConnection? = null
        var temp: File? = null
        return try {
            val partial = File.createTempFile("cover-", ".tmp", dir)
            temp = partial
            // Reuse the previous version's offline cover on the first read.
            val legacy = File(context.filesDir, "img_cache/" + url.hashCode().toUInt() + ".png")
            if (legacy.isFile && legacy.length() <= MAX_FILE && bounds(legacy).outWidth > 0) {
                legacy.copyTo(partial, overwrite = true)
            } else {
                connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = 10_000
                connection.readTimeout = 15_000
                if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
                connection.inputStream.use { input ->
                    partial.outputStream().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var total = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > MAX_FILE || Thread.currentThread().isInterrupted) return null
                            output.write(buffer, 0, count)
                        }
                    }
                }
            }
            if (bounds(partial).outWidth <= 0 || !partial.renameTo(file)) return null
            legacy.delete()
            val files = dir.listFiles().orEmpty().sortedBy { it.lastModified() }
            var bytes = files.sumOf { it.length() }
            for (entry in files) {
                if (bytes <= MAX_CACHE) break
                val size = entry.length()
                if (entry != file && entry.delete()) bytes -= size
            }
            file
        } catch (e: Exception) {
            Log.w("ImageCache", "Cover unavailable", e)
            null
        } finally {
            temp?.delete()
            connection?.disconnect()
        }
    }
}
