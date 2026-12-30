package com.sixgod.tvlite

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class TvChannel(
    val id: String,
    val number: Int,
    val name: String,
    val group: String,
    val latencyMs: Long,
    val lineCount: Int,
    val format: String,
    val playUrl: String
)

data class ChannelPayload(
    val updatedAt: String,
    val refreshing: Boolean,
    val groups: List<String>,
    val channels: List<TvChannel>
)

data class HubHealth(
    val version: String,
    val uptimeSecs: Long,
    val refreshing: Boolean,
    val updatedAt: String,
    val aliveChannels: Int,
    val aliveLines: Int
)

class HubClient(private val context: Context) {

    private val prefs = context.getSharedPreferences("sixgod_tv_lite", Context.MODE_PRIVATE)
    private val cacheFile = File(context.filesDir, "channels_cache.json")

    companion object {
        const val DEFAULT_HUB_URL = "http://192.168.9.3:8088"
        private const val KEY_HUB_URL = "hub_url"
        private const val KEY_LAST_CHANNEL_ID = "last_channel_id"
        private const val KEY_RESIZE_MODE = "resize_mode"
    }

    fun getHubUrl(): String {
        val raw = prefs.getString(KEY_HUB_URL, DEFAULT_HUB_URL)?.trim().orEmpty()
        return raw.ifEmpty { DEFAULT_HUB_URL }.trimEnd('/')
    }

    fun setHubUrl(url: String) {
        val cleaned = url.trim().trimEnd('/')
        if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
            prefs.edit().putString(KEY_HUB_URL, cleaned).apply()
        }
    }

    fun getLastChannelId(): String = prefs.getString(KEY_LAST_CHANNEL_ID, "") ?: ""

    fun setLastChannelId(id: String) {
        prefs.edit().putString(KEY_LAST_CHANNEL_ID, id).apply()
    }

    fun getResizeMode(): Int = prefs.getInt(KEY_RESIZE_MODE, 0)

    fun setResizeMode(mode: Int) {
        prefs.edit().putInt(KEY_RESIZE_MODE, mode).apply()
    }

    fun loadCachedChannels(): ChannelPayload? {
        if (!cacheFile.exists()) return null
        return try {
            parseChannelsJson(cacheFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    fun fetchChannels(): Result<ChannelPayload> {
        val endpoint = "${getHubUrl()}/api/channels"
        return try {
            val body = httpRequest(endpoint, "GET", 6000)
            val parsed = parseChannelsJson(body)
            if (parsed.channels.isNotEmpty()) {
                runCatching { cacheFile.writeText(body, Charsets.UTF_8) }
            }
            Result.success(parsed)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun fetchHealth(): Result<HubHealth> {
        val endpoint = "${getHubUrl()}/api/health"
        return try {
            val body = httpRequest(endpoint, "GET", 4000)
            val obj = JSONObject(body)
            Result.success(
                HubHealth(
                    version = obj.optString("version", "-"),
                    uptimeSecs = obj.optLong("uptime_secs", 0L),
                    refreshing = obj.optBoolean("refreshing", false),
                    updatedAt = obj.optString("updated_at", ""),
                    aliveChannels = obj.optInt("alive_channels", 0),
                    aliveLines = obj.optInt("alive_lines", 0)
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun triggerHubRefresh(): Result<Boolean> {
        val endpoint = "${getHubUrl()}/api/refresh"
        return try {
            val body = httpRequest(endpoint, "POST", 4000)
            val obj = JSONObject(body)
            Result.success(obj.optBoolean("started", false))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun parseChannelsJson(raw: String): ChannelPayload {
        val root = JSONObject(raw)
        val updatedAt = root.optString("updated_at", "")
        val refreshing = root.optBoolean("refreshing", false)

        val groups = mutableListOf<String>()
        val gArr = root.optJSONArray("groups")
        if (gArr != null) {
            for (i in 0 until gArr.length()) {
                val g = gArr.optString(i).trim()
                if (g.isNotEmpty()) groups.add(g)
            }
        }

        val channels = mutableListOf<TvChannel>()
        val cArr = root.optJSONArray("channels")
        val hubBase = getHubUrl()
        if (cArr != null) {
            for (i in 0 until cArr.length()) {
                val item = cArr.optJSONObject(i) ?: continue
                val id = item.optString("id")
                val name = item.optString("name")
                if (id.isEmpty() || name.isEmpty()) continue
                val playUrl = item.optString("play_url").ifEmpty { "$hubBase/stream/$id.m3u8" }
                val format = item.optString("format", "").ifEmpty {
                    if (playUrl.contains(".m3u8", ignoreCase = true)) "hls" else "auto"
                }
                channels.add(
                    TvChannel(
                        id = id,
                        number = item.optInt("number", i + 1),
                        name = name,
                        group = item.optString("group", "其他频道"),
                        latencyMs = item.optLong("latency_ms", 0L),
                        lineCount = item.optInt("line_count", 1).coerceAtLeast(1),
                        format = format,
                        playUrl = playUrl
                    )
                )
            }
        }

        return ChannelPayload(
            updatedAt = updatedAt,
            refreshing = refreshing,
            groups = groups,
            channels = channels
        )
    }

    private fun httpRequest(urlStr: String, method: String, timeoutMs: Int): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/json")
            if (method == "POST") {
                doOutput = false
            }
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code: $text")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }
}
