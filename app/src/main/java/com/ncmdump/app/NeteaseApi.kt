package com.ncmdump.app

import org.json.JSONArray
import org.json.JSONObject
import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 网易云歌曲解析
 *
 * - 搜索：官方搜索接口
 * - 播放/下载：解析接口（按歌曲页面链接获取音频直链）
 * - 歌词：官方歌词接口
 */
object NeteaseApi {

    private const val SEARCH_API = "https://music.163.com/api/cloudsearch/pc?s="
    private const val LYRIC_API = "https://music.163.com/api/song/lyric?id="
    private const val PARSE_API = "https://api.yutangxiaowu.cn/api/music/Song_V1"
    private const val GD_API = "https://music-api.gdstudio.xyz/api.php"
    private const val PLAYER_URL_API = "https://music.163.com/api/song/enhance/player/url?ids=[%s]&br=%d"
    /** 备用直链接口（Meting 风格，302 到音频文件） */
    private val METING_APIS = listOf(
        "https://api.qijieya.cn/meting/?type=url&id=",
        "https://api.injahow.cn/meting/?type=url&id="
    )
    private const val SONG_PAGE = "https://music.163.com/song?id="
    /** 当前音质：standard / lossless / hires / sky / jyeffect / jymaster */
    @Volatile
    var level: String = "standard"
    private const val REFERER = "https://music.163.com/"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    data class Song(
        val id: String,
        val name: String,
        val artist: String,
        val album: String,
        val cover: String,
        val durationMs: Long
    )

    var lastError: String = ""
        private set

    private val streamCache = HashMap<String, Stream>()
    private val lyricCache = HashMap<String, Lyric>()

    /** 关键词搜索 */
    fun search(keyword: String): List<Song> {
        lastError = ""
        return try {
            val url = SEARCH_API + URLEncoder.encode(keyword, "UTF-8") + "&type=1&limit=30&offset=0"
            val json = JSONObject(httpGet(url))
            val result = json.optJSONObject("result")
            if (result == null) {
                lastError = json.optString("message", "code=${json.optInt("code")}")
                return emptyList()
            }
            val arr = result.optJSONArray("songs") ?: return emptyList()
            val list = ArrayList<Song>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val album = o.optJSONObject("al")
                list.add(
                    Song(
                        id = o.optString("id", ""),
                        name = o.optString("name", ""),
                        artist = joinArtists(o.optJSONArray("ar")),
                        album = album?.optString("name", "").orEmpty(),
                        cover = normalizeCover(album?.optString("picUrl", "").orEmpty()),
                        durationMs = o.optLong("dt", 0L)
                    )
                )
            }
            list
        } catch (e: Exception) {
            lastError = e.message ?: "未知错误"
            emptyList()
        }
    }

    /** 一条可播放的音频流 */
    data class Stream(
        val url: String,
        val bitrate: Int,
        val type: String,
        val requestedLevel: String = "",
        val actualLevel: String = ""
    ) {
        /** 扩展名，type 未知时按 mp3，下载时会再按 Content-Type 纠正 */
        val ext: String get() = if (type.equals("flac", true)) ".flac" else ".mp3"

        /** 实际音质低于请求的档位 */
        val downgraded: Boolean
            get() = requestedLevel.isNotBlank() &&
                actualLevel.isNotBlank() &&
                requestedLevel != actualLevel

        /** 给用户看的提示文案 */
        val notice: String
            get() = if (downgraded) {
                "音质已降级：请求 ${levelLabel(requestedLevel)}，实际 ${levelLabel(actualLevel)}"
            } else {
                ""
            }
    }

    fun levelLabel(lv: String): String = when (lv) {
        "standard" -> "标准"
        "lossless" -> "无损"
        "hires" -> "Hi-Res"
        "sky" -> "沉浸环绕"
        "jyeffect" -> "高清环绕"
        "jymaster" -> "超清母带"
        else -> lv
    }

    /** 从请求档位开始的降级顺序 */
    private fun levelChain(lv: String): List<String> = when (lv) {
        "standard" -> listOf("standard")
        "lossless" -> listOf("lossless", "standard")
        "hires" -> listOf("hires", "lossless", "standard")
        else -> listOf(lv, "lossless", "standard")
    }

    /**
     * 解析音频直链。
     *
     * 先按用户选的档位取，取不到逐级往下降，最后才用官方接口 / 外部直链。
     * 发生降级时 [Stream.downgraded] 为 true，界面上会提示实际拿到的是什么音质。
     */
    fun resolveStream(id: String): Stream? {
        if (id.isBlank()) return null
        val requested = level
        val key = "$id:$requested"
        synchronized(streamCache) { streamCache[key]?.let { return it } }

        val errors = ArrayList<String>()
        for (lv in levelChain(requested)) {
            // 解析接口（带歌词）
            retry { fromParser(id, lv) }?.let { found ->
                val stream = found.copy(requestedLevel = requested, actualLevel = lv)
                synchronized(streamCache) { streamCache[key] = stream }
                return stream
            }

            retry { fromGdStudio(id, lv) }?.let { found ->
                val stream = found.copy(requestedLevel = requested, actualLevel = lv)
                synchronized(streamCache) { streamCache[key] = stream }
                return stream
            }

            if (lv == "standard") {
                // 到标准档位了，官方接口和外部直链都能用
                retry { fromOfficial(id, 320000) }?.let { found ->
                    val stream = found.copy(requestedLevel = requested, actualLevel = "standard")
                    synchronized(streamCache) { streamCache[key] = stream }
                    return stream
                }
                fromMeting(id)?.let { found ->
                    val stream = found.copy(requestedLevel = requested, actualLevel = "standard")
                    synchronized(streamCache) { streamCache[key] = stream }
                    return stream
                }
            }
            errors.add(levelLabel(lv))
        }

        lastError = "解析失败：${errors.joinToString("、")} 均不可用"
        return null
    }

    private fun fromOfficial(id: String, br: Int): Stream? {
        return try {
            val body = httpGet(PLAYER_URL_API.format(id, br))
            val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val row = json.optJSONArray("data")?.optJSONObject(0) ?: return null
            val url = row.optString("url", "")
            if (row.optInt("code", -1) != 200 || url.isBlank()) return null
            Stream(
                url = url,
                bitrate = row.optInt("br", br),
                type = row.optString("type", "mp3")
            )
        } catch (_: Exception) {
            null
        }
    }

    /** 失败重试一次，接口偶尔抖动 */
    private inline fun <T> retry(block: () -> T?): T? =
        block() ?: run { Thread.sleep(250); block() }

    /** Meting 风格接口：返回 302 到音频文件本身 */
    private fun fromMeting(id: String): Stream? {
        for (base in METING_APIS) {
            val stream = try {
                val conn = URL(base + id).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 10000
                conn.readTimeout = 15000
                conn.setRequestProperty("User-Agent", UA)
                val code = conn.responseCode
                val type = conn.contentType.orEmpty()
                val resolved = conn.url.toString()
                conn.disconnect()
                if (code in 200..399 && resolved != base + id) {
                    Stream(resolved, 0, if (type.contains("flac")) "flac" else "mp3")
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
            if (stream != null) return stream
        }
        return null
    }

    fun resolveDirectUrl(id: String): String? = resolveStream(id)?.url

    /** 解析接口：/api/music/Song_V1?url=<歌曲页>&level=&type=json */
    private fun fromParser(id: String, lv: String): Stream? {
        return try {
            val page = SONG_PAGE + id
            val url = PARSE_API +
                "?url=" + URLEncoder.encode(page, "UTF-8") +
                "&level=" + lv + "&type=json"
            val body = httpGet(url)
            val json = runCatching { JSONObject(body) }.getOrElse {
                lastError = "解析接口返回异常，请稍后重试"
                return null
            }
            val playUrl = json.optString("url", "")
            val status = json.optInt("status", -1)

            val lrc = json.optString("lyric", "")
            val tl = json.optString("tlyric", "")
            if (lrc.isNotBlank() || tl.isNotBlank()) {
                synchronized(lyricCache) { lyricCache[id] = Lyric(lrc, tl) }
            }

            if (status == 200 && playUrl.isNotBlank()) {
                // 接口不返回格式，按档位猜一个，下载时会按 Content-Type 纠正
                val type = if (lv == "lossless" || lv == "hires" || lv == "jymaster") "flac" else "mp3"
                Stream(playUrl, json.optLong("size", 0L).toInt(), type)
            } else {
                if (json.optString("msg").isNotBlank()) lastError = json.optString("msg")
                null
            }
        } catch (e: Exception) {
            lastError = e.message ?: "解析失败"
            null
        }
    }

    /** 备用解析：music-api.gdstudio.xyz，br 按档位请求，支持无损 */
    private fun fromGdStudio(id: String, lv: String): Stream? {
        val br = if (lv == "standard") "320" else "999"
        return try {
            val body = httpGet("$GD_API?types=url&source=netease&id=$id&br=$br")
            val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val url = json.optString("url", "")
            if (url.isBlank()) return null
            val actualBr = json.optInt("br", 0)
            val type = when {
                url.contains(".flac", true) -> "flac"
                actualBr >= 740 -> "flac"
                else -> "mp3"
            }
            Stream(url, actualBr * 1000, type)
        } catch (_: Exception) {
            null
        }
    }

    private fun joinArtists(arr: JSONArray?): String {
        if (arr == null) return ""
        val names = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val name = arr.optJSONObject(i)?.optString("name", "").orEmpty()
            if (name.isNotBlank()) names.add(name)
        }
        return names.joinToString(" / ")
    }

    fun formatDuration(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(total / 60, total % 60)
    }

    /** 歌词（原文 + 翻译） */
    data class Lyric(val lrc: String, val translation: String) {
        val isEmpty: Boolean get() = lrc.isBlank() && translation.isBlank()

        /** 按时间戳把翻译合并到原文下一行 */
        fun merged(): String {
            val origin = lrc.trim()
            if (translation.isBlank()) return origin
            val timeRegex = Regex("^\\[(\\d{1,2}:\\d{2}(?:[.:]\\d{1,3})?)\\](.*)$")
            val transMap = translation.lineSequence()
                .mapNotNull { line ->
                    val m = timeRegex.find(line.trim())
                    if (m != null) m.groupValues[1] to m.groupValues[2].trim() else null
                }
                .toMap()
            if (transMap.isEmpty()) return origin
            return origin.lineSequence().joinToString("\n") { line ->
                val m = timeRegex.find(line.trim())
                if (m == null) {
                    line.trim()
                } else {
                    val tr = transMap[m.groupValues[1]]
                    val text = m.groupValues[2].trim()
                    if (!tr.isNullOrBlank() && text.isNotBlank()) "$text\n$tr" else line.trim()
                }
            }.trim()
        }
    }

    /** 获取歌词：官方接口，原文 + 翻译 */
    fun fetchLyric(id: String): Lyric? {
        synchronized(lyricCache) { lyricCache[id]?.let { if (!it.isEmpty) return it } }

        val official = runCatching {
            val json = JSONObject(httpGet("$LYRIC_API$id&lv=-1&tv=-1&rv=-1"))
            Lyric(
                json.optJSONObject("lrc")?.optString("lyric", "").orEmpty(),
                json.optJSONObject("tlyric")?.optString("lyric", "").orEmpty()
            )
        }.getOrNull()

        val lyric = if (official != null && !official.isEmpty) {
            official
        } else {
            runCatching {
                val json = JSONObject(httpGet("$GD_API?types=lyric&source=netease&id=$id"))
                Lyric(
                    json.optString("lyric", "").ifBlank { json.optString("lrc", "") },
                    json.optString("tlyric", "")
                )
            }.getOrNull()
        }

        if (lyric == null || lyric.isEmpty) return null
        synchronized(lyricCache) { lyricCache[id] = lyric }
        return lyric
    }

    /** 保存 .lrc 到统一输出目录 */
    fun saveLyric(context: Context, song: Song, content: String): String? {
        return try {
            val f = OutputDir.file(context, fileNameFor(song, ".lrc"))
            f.writeText(content, Charsets.UTF_8)
            f.absolutePath
        } catch (_: Exception) {
            null
        }
    }

    /** 统一的文件名（歌名 - 歌手 + 扩展名），过滤非法字符 */
    fun fileNameFor(song: Song, ext: String): String {
        val base = listOf(song.name, song.artist).filter { it.isNotBlank() }.joinToString(" - ")
        val safe = base.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80).ifBlank { "netease_${song.id}" }
        return "$safe$ext"
    }

    /** 网易云 CDN 支持 ?param=WxH 取缩略图，减小列表内存占用 */
    private fun normalizeCover(raw: String): String {
        if (raw.isEmpty()) return ""
        var url = if (raw.startsWith("http://")) "https://" + raw.substring(7) else raw
        if (url.contains("music.126.net") && !url.contains("param=")) {
            url += if (url.contains("?")) "&param=120y120" else "?param=120y120"
        }
        return url
    }

    private fun httpGet(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 15000
        conn.readTimeout = 20000
        conn.setRequestProperty("User-Agent", UA)
        conn.setRequestProperty("Referer", REFERER)
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        } finally {
            conn.disconnect()
        }
    }
}
