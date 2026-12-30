package com.nuvio.app.live

import android.content.Context
import android.content.SharedPreferences

import org.json.JSONArray
import org.json.JSONObject

internal fun SharedPreferences.ids(key: String): List<String> {
    val array = JSONArray(getString(key, "[]") ?: "[]")
    return List(array.length()) { array.getString(it) }
}

internal fun SharedPreferences.saveIds(key: String, ids: Collection<String>) {
    edit().putString(key, JSONArray(ids).toString()).apply()
}

internal fun sourceId(url: String) = android.util.Base64.encodeToString(
    java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray()),
    android.util.Base64.NO_WRAP
)

internal class LiveStore(context: Context) {
    val prefs = context.getSharedPreferences("live_tv", Context.MODE_PRIVATE)
    private val feed = ProviderFeed.channels(context)
    private val all = feed?.let { identify(context, it) }.orEmpty()
    private val ranks = prefs.ids("order").withIndex().associate { it.value to it.index }
    val ordered = all.sortedBy { ranks[it.id] ?: Int.MAX_VALUE }.toMutableList()
    val hidden = prefs.getStringSet("hidden", emptySet()).orEmpty().intersect(all.map { it.id }.toSet()).toMutableSet()
    val visible = ordered.filterNot { it.id in hidden }.ifEmpty { hidden.clear(); ordered }
    val numbers = ordered.indices.filter { ordered[it].id !in hidden }.map { it + 1 }.toIntArray()
    val favorites = prefs.getStringSet("stars", emptySet()).orEmpty().toMutableSet()
    private val locks = mutableMapOf<String, Int>()

    fun lockedSource(index: Int) = locks[visible[index].id]

    fun lock(index: Int, position: Int?) {
        val channel = visible[index]
        val key = "lock:${channel.id}"
        if (position == null) {
            locks.remove(channel.id)
            prefs.edit().remove(key).apply()
        } else {
            locks[channel.id] = position
            prefs.edit().putString(key, sourceId(channel.urls[position])).apply()
        }
    }

    init {
        if (feed != null) {
            val valid = all.mapTo(hashSetOf()) { it.id }
            val saved = prefs.all.filterKeys { it.startsWith("lock:") }
            if (saved.isNotEmpty()) {
                val byId = all.associateBy { it.id }
                val edit = prefs.edit()
                for ((key, hash) in saved) {
                    val id = key.removePrefix("lock:")
                    val pos = byId[id]?.urls?.indexOfFirst { sourceId(it) == hash } ?: -1
                    if (pos >= 0) locks[id] = pos else edit.remove(key)
                }
                edit.apply()
            }
            val recent = prefs.ids("recent")
            if (recent.any { it !in valid }) prefs.saveIds("recent", recent.filter { it in valid })
        }
    }

    // Match legacy feeds only by an unambiguous shared URL. Never store raw URLs.
    private fun identify(context: Context, rows: List<ProviderFeed.Channel>): List<ProviderFeed.Channel> {
        val registry = context.getSharedPreferences("live_identity", Context.MODE_PRIVATE)
        val names = JSONObject(registry.getString("names", "{}") ?: "{}")
        val changed = registry.getString("revision", null) != rows.hashCode().toString()
        val old = if (changed) JSONObject(registry.getString("links", "{}") ?: "{}") else null
        val links = JSONObject()
        val next = JSONObject()
        val reserved = rows.mapTo(hashSetOf()) { it.id }
        val used = hashSetOf<String>()
        val result = rows.map { channel ->
            val keys = if (changed) channel.urls.map(::sourceId) else emptyList()
            val previous = names.optString(channel.name).ifEmpty {
                keys.mapNotNull { old?.optString(it)?.takeIf(String::isNotEmpty) }.distinct().singleOrNull().orEmpty()
            }
            val id = if (channel.id == channel.name && previous.isNotBlank() &&
                previous !in reserved && previous !in used) previous else channel.id
            used.add(id)
            if (changed) {
                next.put(channel.name, id)
                keys.forEach { links.put(it, if (links.has(it)) "" else id) }
                if (id != channel.name && !prefs.contains("source:$id")) {
                    prefs.getString("source:${channel.name}", null)?.let {
                        prefs.edit().putString("source:$id", it).remove("source:${channel.name}").apply()
                    }
                }
            }
            if (id == channel.id) channel else channel.copy(id = id)
        }
        if (changed) registry.edit().putString("names", next.toString()).putString("links", links.toString())
            .putString("revision", rows.hashCode().toString()).apply()
        return result
    }

    fun record(id: String) {
        if (!prefs.getBoolean("history", true)) return
        val old = prefs.ids("recent")
        val recent = (listOf(id) + old.filterNot { it == id }).take(prefs.getInt("limit", 10))
        if (recent != old) prefs.saveIds("recent", recent)
    }
}
