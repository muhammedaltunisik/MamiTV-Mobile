package com.nuvio.app.live

import android.content.Context
import com.nuvio.app.features.plugins.PluginScraper
import com.nuvio.app.ManagedSources
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal object ProviderFeed {
    const val ID = "MamiTV"
    private const val DEFAULT = ""
    private var searchCatalogs = emptyList<String>()
    fun repo(context: Context) = prefs(context).getString("repo", "").orEmpty()
    fun local(context: Context) = repo(context).isBlank() && prefs(context).contains("channels")
    private val slots = Semaphore(3)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    fun initialize(context: Context) {
        ManagedSources.scanSeconds = context.getSharedPreferences("live_tv",0).getInt("scanSeconds",40).coerceIn(15,60)
        if ((context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            ManagedSources.report = { android.util.Log.d("MamiScan",it) }
        }
        ManagedSources.manifest = { url ->
            withContext(Dispatchers.IO) { download(url).decodeToString() }
        }
        ManagedSources.resolve = { scraper ->
            slots.withPermit { withContext(Dispatchers.IO) { script(context, scraper) } }
        }
        scope.launch {
            synchronized(this@ProviderFeed) {
                val store = prefs(context)
                val raw = store.getString("good", null)
                if (raw != null) {
                    ManagedSources.entries = runCatching { parse(raw) }.getOrDefault(emptyList())
                    ManagedSources.catalogs = searchCatalogs
                }
            }
            runCatching { sync(context) }
        }
    }

    private fun download(url: String, token: String? = null, limit: Int = 1048576): ByteArray {
        val conn = URL(url).openConnection() as HttpsURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 5000
            conn.readTimeout = 9000
            if (token != null) {
                conn.setRequestProperty("Accept", "application/vnd.github.raw+json")
                conn.setRequestProperty("Authorization", "Bearer $token")
            }
            when (conn.responseCode) {
                200 -> Unit
                401,403,404 -> error("Depo adını, main dalını ve okuma iznini kontrol et.")
                else -> error("GitHub yanıt vermedi.")
            }
            return conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    require(out.size() + n <= limit)
                    out.write(buf,0,n)
                }
                out.toByteArray()
            }
        } finally { conn.disconnect() }
    }

    private fun script(context: Context, scraper: PluginScraper): String {
        val hash = scraper.filename.substringAfterLast('#')
        require(hash.matches(Regex("[0-9a-f]{64}")))
        val file = File(context.cacheDir, "provider-$hash.js")
        fun valid(bytes: ByteArray) = java.math.BigInteger(1,
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes)).toString(16).padStart(64,'0') == hash
        if (file.isFile && file.length() <= 2097152) {
            val bytes = file.readBytes()
            if (valid(bytes)) return bytes.decodeToString()
        }
        val bytes = download(scraper.filename.substringBefore('#'), limit = 2097152)
        require(valid(bytes))
        runCatching { file.writeBytes(bytes) }
        return bytes.decodeToString()
    }

    @Synchronized fun disconnect(context: Context) {
        guideFile(context)?.delete()
        prefs(context).edit().clear().commit()
        context.getSharedPreferences("live_tv",0).edit().clear().commit()
        context.getSharedPreferences("live_identity",0).edit().clear().commit()
        channelCache = null
        ManagedSources.entries = emptyList()
        ManagedSources.catalogs = emptyList()
    }

    @Synchronized fun sync(context: Context, target: String = repo(context), input: String = "", force: Boolean = false) {
        val store = prefs(context)
        if (!force && target != repo(context)) return
        if (target.isBlank() && !force) return
        require(target.matches(Regex("[a-zA-Z0-9-]+/[a-zA-Z0-9_.-]+")) && target.substringAfter('/') !in listOf(".",".."))
        if (!force && System.currentTimeMillis()-store.getLong("updated",0) in 0..900000L) return
        val same = repo(context) == target
        val token = input.ifBlank { if (same) store.getString("token",null)?.let(::reveal).orEmpty() else "" }
        require(token.isNotBlank() && token.none { it.isWhitespace() })
        fun fetch(name: String) = download("https://api.github.com/repos/$target/contents/$name.json?ref=main", token).decodeToString()
        val channels = fetch("channels")
        parseChannels(channels)
        val providers = fetch("providers")
        val entries = parse(providers)
        val nextCatalogs = searchCatalogs
        val encrypted = protect(token)
        if (!same && repo(context).isNotBlank()) disconnect(context)
        if (!same) File(context.cacheDir,"local-guide.zip").delete()
        check(store.edit().putString("repo",target).putString("token",encrypted)
            .putString("channels",channels).putString("good",providers)
            .putLong("updated",System.currentTimeMillis()).commit())
        ManagedSources.entries = entries
        ManagedSources.catalogs = nextCatalogs
    }

    private fun key(): javax.crypto.SecretKey {
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ID, null) as? javax.crypto.SecretKey)?.let { return it }
        val gen = javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore")
        gen.init(android.security.keystore.KeyGenParameterSpec.Builder(ID, 3)
            .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
        return gen.generateKey()
    }

    private fun protect(token: String): String {
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key())
        return android.util.Base64.encodeToString(cipher.iv + cipher.doFinal(token.toByteArray()), 2)
    }

    private fun reveal(value: String): String {
        val bytes = android.util.Base64.decode(value, 2)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key(), javax.crypto.spec.GCMParameterSpec(128, bytes, 0, 12))
        return String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    }

    private fun prefs(context: Context) = context.getSharedPreferences(ID, Context.MODE_PRIVATE)

    private fun parse(raw: String): List<PluginScraper> {
        val json = JSONObject(raw)
        val sources = json.optJSONArray("searchCatalogs")
        val catalogs = (0 until (sources?.length() ?: 0)).map { i ->
            val base = URL(requireNotNull(sources).getString(i))
            require(base.protocol == "https" && base.host.isNotBlank() &&
                base.userInfo == null && base.query == null && base.ref == null)
            base.toString().trimEnd('/').removeSuffix("/manifest.json")
        }.distinct()
        val rev = json.getString("revision")
        require(rev.matches(Regex("[0-9a-f]{40}")))
        val list = json.getJSONArray("providers")
        return (0 until list.length()).map { index ->
            val row = list.getJSONObject(index)
            val id = row.getString("id")
            val hash = row.getString("sha256")
            require(id.matches(Regex("[a-zA-Z0-9_-]+")) && hash.matches(Regex("[0-9a-f]{64}")))
            val types = row.getJSONArray("types")
            require(types.length() in 1..3 && (0 until types.length()).all {
                types.getString(it) in setOf("movie", "tv", "series")
            })
            PluginScraper(id = "$ID:$id", repositoryUrl = ID, code = "", name = row.getString("name"),
                version = rev, description = "BigBull", enabled = true, manifestEnabled = true,
                filename = "https://raw.githubusercontent.com/F0Rextasy/bigbullapp-cs/$rev/nuvio/providers/$id.js#$hash",
                supportedTypes = (0 until types.length()).map { types.getString(it) },
                contentLanguage = listOf("tr"), logo = null, formats = null)
        }.also { items ->
            require(items.map { it.id }.toSet().size == items.size)
            searchCatalogs = catalogs
        }
    }

    data class Channel(
        val name: String,
        val urls: List<String>,
        val headers: List<Map<String, String>> = emptyList(),
        val id: String = name
    )

    @Volatile private var channelCache: Pair<String, List<Channel>>? = null

    private fun parseChannels(raw: String): List<Channel> {
        channelCache?.let { if (it.first == raw) return it.second }
        val rows = JSONObject(raw).getJSONArray("channels")
        require(rows.length() in 1..999)
        val channels = (0 until rows.length()).map { i ->
            val row = rows.getJSONObject(i)
            val urls = row.getJSONArray("urls")
            require(urls.length() in 1..8)
            val name = row.getString("name").trim()
            require(name.isNotBlank())
            val links = (0 until urls.length()).map { index ->
                urls.getString(index).also { rawUrl ->
                    val parsed = URL(rawUrl)
                    require(parsed.protocol in setOf("https", "http") && parsed.host.isNotBlank() &&
                        parsed.userInfo == null && rawUrl.none { it.isISOControl() })
                }
            }
            require(links.toSet().size == links.size)
            val options = row.optJSONArray("headers")
            val headers = if (options == null) emptyList() else {
                require(options.length() == links.size)
                links.indices.map { index ->
                    val obj = options.getJSONObject(index)
                    obj.keys().asSequence().associateWith { key ->
                        require(key == "User-Agent" || key == "Referer")
                        obj.getString(key).also { value ->
                            require(value.length <= 1024 && value.none { it.isISOControl() })
                        }
                    }
                }
            }
            Channel(name, links, headers, row.optString("id").trim().ifEmpty { name })
        }
        require(channels.distinctBy { it.name }.size == channels.size)
        require(channels.distinctBy { it.id }.size == channels.size)
        channelCache = raw to channels
        return channels
    }

    fun channels(context: Context): List<Channel>? =
        prefs(context).getString("channels", null)?.let { runCatching { parseChannels(it) }.getOrNull() }

    fun guideFile(context: Context): java.io.File? {
        val repo = prefs(context).getString("repo", DEFAULT).orEmpty()
        if (repo.isBlank()) {
            return if (local(context)) File(context.cacheDir,"local-guide.zip") else null
        }
        val id = java.util.UUID.nameUUIDFromBytes(repo.toByteArray())
        return java.io.File(context.cacheDir, "guide-$id.zip")
    }

    @Synchronized
    fun refreshGuide(context: Context, force: Boolean = false): Boolean {
        val store = prefs(context)
        val repo = store.getString("repo", DEFAULT).orEmpty()
        if (repo.isBlank()) return false
        val file = guideFile(context) ?: return false
        val tagKey = "etag-${file.name}"
        val checkedKey = "checked-${file.name}"
        val present = file.isFile && file.length() > 0
        val checked = maxOf(file.lastModified(), store.getLong(checkedKey, 0L))
        if (!force && present && System.currentTimeMillis() - checked in 0L..21600000L) return false
        val tag = if (present) store.getString(tagKey, null) else null
        var newTag: String?
        val tmp = java.io.File.createTempFile("epg", ".part", context.cacheDir)
        try {
            val conn = URL("https://api.github.com/repos/$repo/contents/guide.zip?ref=main")
                .openConnection() as HttpsURLConnection
            try {
                conn.setRequestProperty("Accept", "application/vnd.github.raw+json")
                store.getString("token", null)?.let { conn.setRequestProperty("Authorization", "Bearer ${reveal(it)}") }
                conn.connectTimeout = 5000
                conn.readTimeout = 10000
                conn.instanceFollowRedirects = false
                if (tag != null) conn.setRequestProperty("If-None-Match", tag)
                if (conn.responseCode == 304 && tag != null && file.isFile) {
                    store.edit().putLong(checkedKey, System.currentTimeMillis()).apply()
                    return false
                }
                newTag = conn.getHeaderField("ETag")
                require(conn.responseCode == 200)
                conn.inputStream.use { input ->
                    tmp.outputStream().use { out ->
                        val buffer = ByteArray(16384)
                        var size = 0
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            size += n
                            require(size <= 8000000)
                            out.write(buffer, 0, n)
                        }
                    }
                }
            } finally { conn.disconnect() }
            java.util.zip.ZipFile(tmp).use { zip ->
                require(zip.size() in 2..2000)
                val marker = requireNotNull(zip.getEntry("version"))
                require(marker.size == 1L && zip.getInputStream(marker).use { it.read() } == 49)
                var total = 0L
                val buffer = ByteArray(8192)
                var schedules = 0
                for (entry in zip.entries()) {
                    require(entry.size in 0L..131072L)
                    total += entry.size
                    require(total <= 18000000L)
                    if (entry.name.endsWith(".json")) schedules++
                    val crc = java.util.zip.CRC32()
                    zip.getInputStream(entry).use { stream ->
                        var decoded = 0L
                        while (true) {
                            val n = stream.read(buffer)
                            if (n < 0) break
                            decoded += n
                            require(decoded <= entry.size)
                            crc.update(buffer, 0, n)
                        }
                        require(decoded == entry.size && crc.value == entry.crc)
                    }
                }
                require(schedules > 0)
            }
            if (file != guideFile(context) || !tmp.renameTo(file)) return false
            store.edit().putString(tagKey, newTag).putLong(checkedKey, System.currentTimeMillis()).apply()
            return true
        } finally { tmp.delete() }
    }

}
