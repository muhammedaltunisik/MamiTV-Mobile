package com.nuvio.app.live

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.datasource.okhttp.OkHttpDataSource
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

// Main-thread owner. Only one decoder and one network stream, even during rapid zapping.
internal class LiveSession(context: Context, val store: LiveStore) {
    val channels = store.visible
    val guide = TvGuide(context.applicationContext)
    private val prefs = store.prefs
    private val app = context.applicationContext
    private val manager = app.getSystemService(ConnectivityManager::class.java)
    private val client = OkHttpClient.Builder()
        .connectTimeout(5,TimeUnit.SECONDS).readTimeout(9,TimeUnit.SECONDS)
        .connectionPool(okhttp3.ConnectionPool(8, 45, TimeUnit.SECONDS)).build()
    private var warming: Job? = null
    var burst = false
        private set
    private var lastTap = 0L
    private var zapStart = 0L
    private var fast = true
    private fun preferred(i: Int): Int {
        val row = channels[i]
        val old = prefs.getString("source:${row.id}",null)
        return store.lockedSource(i) ?: row.urls.indexOfFirst { sourceId(it) == old }.coerceAtLeast(0)
    }

    private fun warmNeighbors() {
        if (!fast || !prefs.getBoolean("warmWifi",true)) return
        val hosts = listOf(1,-1).mapNotNull { offset ->
            val i = (index + offset).mod(channels.size)
            android.net.Uri.parse(channels[i].urls[preferred(i)]).host
        }.distinct()
        warming?.cancel()
        warming = CoroutineScope(Dispatchers.IO).launch {
            delay(300)
            val connectivity = manager ?: return@launch
            val network = connectivity.activeNetwork ?: return@launch
            val caps = connectivity.getNetworkCapabilities(network) ?: return@launch
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) return@launch
            for (host in hosts) {
                ensureActive()
                runCatching { network.getAllByName(host) }
            }
        }
    }
    private val handler = Handler(Looper.getMainLooper())
    private val window = Timeline.Window()
    private var attempt = 0L
    private var started = 0L
    private var alternate = false
    private var audio = false
    private var confirmed = false
    private var tried = mutableSetOf<Int>()
    private var temporary = false
    private var lastRetry = 0
    var index by mutableIntStateOf(channels.indexOfFirst { it.id == prefs.getString("last",null) }.coerceAtLeast(0))
        private set
    val channel get() = channels[index]
    var source by mutableIntStateOf(0)
        private set
    var locked by mutableStateOf<Int?>(null)
        private set
    var stars by mutableStateOf(store.favorites.toSet())
    var recent by mutableStateOf(prefs.ids("recent"))
    var frame by mutableStateOf(false)
    var message by mutableStateOf("")
    var failed by mutableStateOf(false)
    val pinned get() = !temporary && locked == source
    var player by mutableStateOf<ExoPlayer?>(null)
        private set

    fun start(context: Context) {
        if (player != null || channels.isEmpty()) return
        fast = prefs.getBoolean("fastZap",true)
        val render = DefaultRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)
        player = ExoPlayer.Builder(context,render).setLoadControl(DefaultLoadControl.Builder()
            .setBufferDurationsMs(5000,20000,if (fast) 230 else 800,1600).build()).build().apply {
            setAudioAttributes(AudioAttributes.DEFAULT, true)
            setHandleAudioBecomingNoisy(true)
            addAnalyticsListener(events)
        }
        select(index)
    }

    fun stop() {
        warming?.cancel()
        lastTap = 0
        burst = false
        handler.removeCallbacksAndMessages(null)
        attempt++
        player?.removeAnalyticsListener(events)
        player?.release()
        player = null
        // Closing idle TLS sockets may write close_notify. Never do that on the UI thread.
        val pool = client.connectionPool
        client.dispatcher.executorService.execute { pool.evictAll() }
        frame = false
    }

    fun star(id: String) {
        stars = if (id in stars) stars - id else stars + id
        prefs.edit().putStringSet("stars",stars).apply()
    }

    fun toggleLock() {
        locked = if (locked == source) null else source
        store.lock(index,locked)
        temporary = false
        if (confirmed && locked == null) rememberSource()
        if (!confirmed || failed || player?.playbackState == Player.STATE_BUFFERING) retry()
    }

    fun select(next: Int) {
        index = (next + channels.size) % channels.size
        warming?.cancel()
        locked = store.lockedSource(index)
        temporary = false
        tried.clear()
        val now = SystemClock.elapsedRealtime()
        val rapid = fast && lastTap != 0L && now-lastTap < 300
        burst = rapid
        zapStart = now
        lastTap = now
        val chosen = preferred(index)
        if (rapid) {
            handler.removeCallbacksAndMessages(null)
            attempt++
            player?.let { if (it.playbackState != Player.STATE_IDLE) it.stop() }
            source = chosen
            frame = false
            confirmed = false
            failed = false
            message = "Yayın açılıyor…"
            handler.postDelayed({ tune(chosen) }, 65L)
        } else tune(chosen)
    }

    fun retry() {
        zapStart = SystemClock.elapsedRealtime()
        tried.clear()
        tune(source)
    }

    fun choose(position: Int) {
        store.lock(index,null)
        locked = null
        temporary = false
        tried.clear()
        zapStart = SystemClock.elapsedRealtime()
        tune(position)
    }

    fun backup(unlock: Boolean) {
        zapStart = SystemClock.elapsedRealtime()
        if (unlock) {
            store.lock(index,null)
            locked = null
        }
        temporary = !unlock && locked != null
        tried.clear()
        tried.add(source)
        advance()
    }

    private fun advance() {
        val next = (1 until channel.urls.size).map { (source + it) % channel.urls.size }
            .firstOrNull { it !in tried }
        if (next == null) fail() else tune(next)
    }

    private fun fail() {
        handler.removeCallbacksAndMessages(null)
        attempt++
        failed = true
        frame = false
        message = "Yayına bağlanılamadı"
        player?.stop()
    }

    private fun tune(position: Int) {
        source = position
        tried.add(position)
        lastRetry = 0
        alternate = false
        started = SystemClock.elapsedRealtime()
        load()
    }

    private fun load() {
        val exo = player ?: return
        handler.removeCallbacksAndMessages(null)
        val id = ++attempt
        failed = false
        confirmed = false
        frame = false
        audio = false
        message = "Yayın açılıyor…"
        val url = channel.urls[source]
        val headers = channel.headers.getOrNull(source).orEmpty()
        val http = OkHttpDataSource.Factory(client).apply {
            setDefaultRequestProperties(headers)
            headers["User-Agent"]?.let { setUserAgent(it) }
        }
        val item = MediaItem.Builder().setUri(url).setMediaId(id.toString())
        if (alternate) item.setMimeType(if (url.substringBefore('?').endsWith(".m3u8",true))
            MimeTypes.VIDEO_MP2T else MimeTypes.APPLICATION_M3U8)
        exo.setMediaSource(DefaultMediaSourceFactory(http).createMediaSource(item.build()))
        exo.prepare()
        exo.play()
        arm()
    }

    private fun arm() {
        handler.removeCallbacksAndMessages(null)
        if (pinned) {
            val deadline = when (lastRetry) { 0 -> 5000L; 1 -> 12000L; else -> prefs.getInt("lockSeconds",25).coerceIn(15,60)*1000L }
            handler.postDelayed({
                if (lastRetry >= 2) fail()
                else { lastRetry++; load() }
            }, (started + deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        } else handler.postDelayed({ advance() }, if (frame && !audio) 10000L else prefs.getInt("waitSeconds",12).coerceIn(8,25)*1000L)
    }

    private fun rememberSource() {
        if (locked == null && !temporary)
            prefs.edit().putString("source:${channel.id}",sourceId(channel.urls[source])).apply()
    }

    private fun checkReady() {
        if (!frame || !audio || confirmed) return
        confirmed = true
        message = ""
        handler.removeCallbacksAndMessages(null)
        rememberSource()
        warmNeighbors()
        if ((app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)
            android.util.Log.d("MamiZap","ready channel=${index+1} source=${source+1} elapsedMs=${SystemClock.elapsedRealtime()-zapStart}")
        prefs.edit().putString("last",channel.id).apply()
        store.record(channel.id)
        recent = prefs.ids("recent")
    }

    private val events = object : AnalyticsListener {
        private fun current(e: AnalyticsListener.EventTime): Boolean =
            player != null && e.windowIndex in 0 until e.timeline.windowCount &&
                e.timeline.getWindow(e.windowIndex,window).mediaItem.mediaId == attempt.toString()

        override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
            if (!current(eventTime) || frame) return
            frame = true
            if ((app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)
                android.util.Log.d("MamiZap","frame channel=${index+1} elapsedMs=${SystemClock.elapsedRealtime()-zapStart}")
            message = ""
            if (!audio) arm()
            checkReady()
        }
        override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
            if (!current(eventTime)) return
            audio = true
            checkReady()
        }
        override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
            if (!current(eventTime)) return
            when (state) {
                Player.STATE_BUFFERING -> if (confirmed) {
                    started = SystemClock.elapsedRealtime()
                    lastRetry = 0
                    message = "Yayın bekleniyor…"
                    arm()
                }
                Player.STATE_READY -> if (confirmed) {
                    handler.removeCallbacksAndMessages(null)
                    message = ""
                }
                Player.STATE_ENDED -> recover()
            }
        }
        override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) {
            if (!current(eventTime)) return
            if (!alternate && error.errorCode in 3001..3004) {
                alternate = true
                handler.post { load() }
            } else recover()
        }
        private fun recover() {
            if (confirmed && message.isEmpty()) {
                started = SystemClock.elapsedRealtime()
                lastRetry = 0
            }
            message = "Yeniden bağlanılıyor…"
            if (pinned) arm() else handler.post { advance() }
        }
    }
}
