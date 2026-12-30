package com.nuvio.app.live

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache

import java.security.MessageDigest
import java.util.zip.ZipFile
import org.json.JSONArray

internal class TvGuide(private val context: Context) {
    data class Show(val start: Long, val end: Long, val title: String)
    data class Schedule(val logo: Bitmap?, val programs: List<Show>) {
        fun current(now: Long) = programs.firstOrNull { now >= it.start && now < it.end }
    }

    private val cache = LruCache<String, Schedule>(24)
    private var revision = -1L

    fun cached(name: String): Schedule? = cache.get(name)

    fun invalidate() = cache.evictAll()

    // Called only from the IO dispatcher. No playback or network operations here.
    @Synchronized
    fun read(names: List<String>, active: () -> Boolean = { true }) {
        if (!active()) return
        val file = ProviderFeed.guideFile(context) ?: return
        if (!file.isFile) return
        if (revision != file.lastModified()) {
            cache.evictAll()
            revision = file.lastModified()
        }
        val missing = names.filter { cache.get(it) == null }
        if (missing.isNotEmpty()) ZipFile(file).use { zip ->
            for (name in missing) {
                if (!active()) break
                val hash = MessageDigest.getInstance("SHA-256").digest(name.toByteArray())
                val key = java.math.BigInteger(1, hash).toString(16).padStart(64, '0')
                fun bytes(ext: String): ByteArray? {
                    val entry = zip.getEntry(key + ext) ?: return null
                    require(entry.size in 1L..131072L)
                    return zip.getInputStream(entry).use { java.io.DataInputStream(it).run {
                        ByteArray(entry.size.toInt()).also { data -> readFully(data) }
                    } }
                }
                val logo = bytes(".webp")?.let { raw ->
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
                    if (bounds.outWidth in 1..108 && bounds.outHeight in 1..60)
                        BitmapFactory.decodeByteArray(raw, 0, raw.size) else null
                }
                val list = bytes(".json")?.let { JSONArray(String(it, Charsets.UTF_8)) }
                val shows = mutableListOf<Show>()
                if (list != null) for (i in 0 until minOf(list.length(), 1024)) {
                    val row = list.optJSONArray(i) ?: continue
                    shows.add(Show(row.optLong(0), row.optLong(1), row.optString(2)))
                }
                cache.put(name, Schedule(logo, shows))
            }
        }
    }
}
