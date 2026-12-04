package com.douyin.tv.utils

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Tiny poster loader for the search results list.
 *
 * A full image library (Glide / Coil) pulls in OkHttp and far more memory than
 * a 1GB TV box can spare, so this downloads a handful of small JPEGs with a
 * fixed thread pool and keeps them in an in-memory LRU.
 */
object ThumbLoader {

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    private val pending = java.util.Collections.synchronizedSet(HashSet<String>())

    /** Warm the next screen's posters so D-pad scrolling never shows blanks. */
    fun prefetch(urls: List<String>) {
        for (url in urls) {
            if (url.isEmpty() || cache.get(url) != null) continue
            if (!pending.add(url)) continue
            pool.execute {
                runCatching { download(url) }.getOrNull()?.let { cache.put(url, it) }
                pending.remove(url)
            }
        }
    }

    fun clear() {
        cache.evictAll()
        pending.clear()
    }

    /** 系统内存紧张时主动吐图，低配电视上能避免被系统直接杀进程。 */
    fun trim(level: Int) {
        when {
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> clear()
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ->
                cache.evictAll()
            else -> cache.trimToSize(cache.size() / 2)
        }
    }

    fun load(view: ImageView, url: String, onRatio: ((Float) -> Unit)? = null) {
        // Tag check: recycled rows must never show the previous poster.
        view.tag = url
        if (url.isEmpty()) {
            view.setImageDrawable(null)
            return
        }
        val hit = cache.get(url)
        if (hit != null) {
            view.setImageBitmap(hit)
            onRatio?.invoke(hit.width.toFloat() / hit.height.toFloat())
            return
        }
        view.setImageDrawable(null)
        pool.execute {
            val bmp = download(url) ?: return@execute
            cache.put(url, bmp)
            main.post {
                if (view.tag == url) {
                    view.setImageBitmap(bmp)
                    onRatio?.invoke(bmp.width.toFloat() / bmp.height.toFloat())
                }
            }
        }
    }

    private fun download(url: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Referer", "https://www.douyin.com/")
                setRequestProperty(
                    "Accept",
                    "image/avif,image/webp,image/apng,image/*,*/*;q=0.8"
                )
            }
            val bytes = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream(64 * 1024)
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 320) sample *= 2
            BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample }
            )
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
