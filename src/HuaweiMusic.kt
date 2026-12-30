package huawei.music

data class Track(
    val id: String,
    val name: String,
    val artists: String,
    val album: String,
    val coverUrl: String,
    val durationMs: Long,
    val extraId: String
)

data class Album(val id: String, val name: String, val artist: String, val coverUrl: String, val extraId: String)

data class Artist(
    val id: String,
    val name: String,
    val avatarUrl: String,
    val albumCount: Int,
    val musicCount: Int,
    val extraId: String
)

data class Playlist(
    val id: String,
    val name: String,
    val coverUrl: String,
    val trackCount: Int,
    val playCount: Long,
    val extraId: String
)

data class LyricSyllable(val text: String, val startMs: Long, val endMs: Long)

data class LyricLine(
    val timeMs: Long,
    val text: String,
    val syllables: List<LyricSyllable> = emptyList()
)


import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.GZIPInputStream

object HuaweiMusic {
    @Volatile var token: String = ""
    @Volatile var snsUserId: String = ""
    @Volatile var loginAtMs: Long = 0L
    @Volatile var onSessionInvalid: (() -> Unit)? = null

    val sessionExpired: Boolean
        get() = token.isNotBlank() && loginAtMs > 0 &&
            System.currentTimeMillis() - loginAtMs > 7L * 24 * 60 * 60 * 1000

    fun clearSession() {
        token = ""
        snsUserId = ""
        loginAtMs = 0L
        likedCache = emptyList()
        likedCacheOwner = ""
    }

    private fun noteAuthResult(root: JSONObject) {
        val code = root.optJSONObject("result")?.optString("resultCode").orEmpty()
        if (code in listOf("990006", "100300", "401", "403") && token.isNotBlank()) {
            onSessionInvalid?.invoke()
        }
    }

    private const val BASE = "https://api-drcn.music.dbankcloud.cn"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun authHeader(authenticated: Boolean): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        val created = fmt.format(Date())
        val nonce = UUID.randomUUID().toString().replace("-", "")
        var value = "Digest username=app-music-baseline, nonce=$nonce, created=$created"
        if (authenticated && token.isNotBlank() && !sessionExpired) value += ", token=$token"
        return value
    }

    private fun request(path: String, body: JSONObject?, authenticated: Boolean = false): JSONObject {
        return runCatching {
            val url = if (body == null) {
                path
            } else BASE + path
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Authorization", authHeader(authenticated))
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36"
            )
            if (body != null) {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val stream = if (conn.responseCode in 200..399) conn.inputStream else conn.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            val text = if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                GZIPInputStream(bytes.inputStream()).bufferedReader().use { it.readText() }
            } else String(bytes, Charsets.UTF_8)
            if (text.isBlank()) JSONObject() else JSONObject(text)
        }.getOrDefault(JSONObject())
    }

    private fun post(path: String, body: JSONObject, authenticated: Boolean = false): JSONObject =
        request(path, body, authenticated)

    private fun get(path: String, params: Map<String, String>, authenticated: Boolean = false): JSONObject {
        val query = params.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        return request("$BASE$path?$query", null, authenticated)
    }

    private fun ok(root: JSONObject): Boolean =
        root.optJSONObject("result")?.optString("resultCode") == "000000"

    private fun exInfo(o: JSONObject): JSONObject {
        val raw = o.opt("contentExInfo")
        return when (raw) {
            is JSONObject -> raw
            is String -> runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
            else -> JSONObject()
        }
    }

    private fun coverOf(o: JSONObject): String {
        val pic = o.optJSONObject("picture") ?: return o.optString("picture").replace("http://", "https://")
        return pic.optString("middleImgURL").ifBlank { pic.optString("bigImgURL") }
            .ifBlank { pic.optString("smallImgURL") }.replace("http://", "https://")
    }

    private fun durationMs(o: JSONObject): Long {
        val ex = exInfo(o)
        val files = ex.optJSONObject("completeFileInfos")
        if (files != null) {
            val keys = files.keys()
            while (keys.hasNext()) {
                val item = files.optJSONObject(keys.next()) ?: continue
                val sec = item.optString("duration").toLongOrNull() ?: 0
                if (sec > 0) return sec * 1000
            }
        }
        val direct = o.optString("duration").toLongOrNull() ?: o.optLong("duration")
        return if (direct in 1..100000) direct * 1000 else direct
    }

    private fun trackOf(o: JSONObject): Track? {
        val id = o.optString("contentID").ifBlank { o.optString("contentCode") }
        val name = o.optString("contentName").ifBlank { o.optString("songName") }
        if (id.isBlank() || name.isBlank()) return null
        val ex = exInfo(o)
        val lyricsRaw = ex.opt("lyrics")
        val lyricsObj = when (lyricsRaw) {
            is JSONObject -> lyricsRaw
            is String -> runCatching { JSONObject(lyricsRaw) }.getOrDefault(JSONObject())
            else -> JSONObject()
        }
        val lrc = o.optString("lyricAddress")
            .ifBlank { ex.optString("lyricAddres") }
            .ifBlank { lyricsObj.optString("lineByLineLyric") }
        val word = lyricsObj.optString("wordByWordLyric")
        val artist = o.optString("artistName").ifBlank { ex.optString("artistNames") }
            .ifBlank { o.optString("subTitle").substringBefore(" - ") }
        return Track(
            id = id,
            name = name,
            artists = artist,
            album = o.optString("albumName").ifBlank { ex.optString("albumName") },
            coverUrl = coverOf(o),
            durationMs = durationMs(o),
            extraId = listOf(id, enc(lrc), enc(word)).joinToString("|")
        )
    }

    private fun tracksOf(arr: JSONArray?): List<Track> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::trackOf) }
    }

    private fun searchRaw(keyword: String, type: String, limit: Int = 30): JSONObject =
        post(
            "/music-search-service/v10/service/fuzzysearch",
            JSONObject()
                .put("contentType", type)
                .put("correct", "1")
                .put("limit", limit.toString())
                .put("queryWord", keyword)
                .put("start", "0")
        )

    fun search(keyword: String): List<Track> =
        tracksOf(searchRaw(keyword, "1", 30).optJSONArray("songSimpleInfos"))

    fun searchAlbums(keyword: String): List<Album> {
        val arr = searchRaw(keyword, "2", 30).optJSONArray("albumSimpleInfos") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("contentID")
            if (id.isBlank()) null else Album(
                id = id,
                name = o.optString("contentName"),
                artist = o.optString("artistName").ifBlank { o.optString("subTitle") },
                coverUrl = coverOf(o),
                extraId = id
            )
        }
    }

    fun searchArtists(keyword: String): List<Artist> {
        val arr = searchRaw(keyword, "3", 30).optJSONArray("artistSimpleInfos") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("contentID")
            if (id.isBlank()) null else Artist(
                id = id,
                name = o.optString("contentName"),
                avatarUrl = coverOf(o),
                albumCount = o.optString("onlineAlbumNum").toIntOrNull() ?: 0,
                musicCount = o.optString("onlineCount").toIntOrNull() ?: 0,
                extraId = id
            )
        }
    }

    fun searchPlaylists(keyword: String): List<Playlist> {
        val arr = searchRaw(keyword, "4", 30).optJSONArray("musicListSimpleInfos") ?: return emptyList()
        return playlistsOf(arr, "playlist")
    }

    private fun playlistsOf(arr: JSONArray?, extra: String): List<Playlist> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("contentID").ifBlank { o.optString("playListID") }
            val name = o.optString("contentName").ifBlank { o.optString("playListName") }
            if (id.isBlank() || name.isBlank()) null else Playlist(
                id = id,
                name = name,
                coverUrl = coverOf(o),
                trackCount = o.optString("totalCount").toIntOrNull() ?: o.optInt("totalCount"),
                playCount = o.optString("times").toLongOrNull() ?: 0,
                extraId = "$extra:$id"
            )
        }
    }

    fun homeSections(): List<Pair<String, List<Playlist>>> {
        val sections = mutableListOf<Pair<String, List<Playlist>>>()
        for ((title, word) in listOf(
            "华为热歌歌单" to "热歌",
            "华为流行歌单" to "流行",
            "华为华语歌单" to "华语",
            "华为经典歌单" to "经典"
        )) {
            val list = runCatching { searchPlaylists(word) }.getOrDefault(emptyList())
                .distinctBy { it.extraId }.take(18)
            if (list.isNotEmpty()) sections.add(title to list)
        }
        return sections
    }

    fun playlistTracks(extraId: String): List<Track> {
        val kind = extraId.substringBefore(":", "playlist")
        val id = extraId.substringAfter(":", extraId)
        if (kind == "owned") {
            val out = mutableListOf<Track>()
            var start = 0
            while (start < 5000) {
                val root = get(
                    "/music-userbehavior-service/v1/service/playlist/detail/all",
                    mapOf("playListID" to id, "start" to start.toString(), "limit" to "50"),
                    authenticated = true
                )
                val arr = root.optJSONObject("playListInfoEx")?.optJSONArray("playListSongInfoList")
                val page = tracksOf(arr)
                out.addAll(page)
                if (page.isEmpty() || (arr?.length() ?: 0) < 50) break
                start += 50
            }
            return out.distinctBy { it.extraId }
        }
        val out = mutableListOf<Track>()
        var start = 0
        while (start < 5000) {
            val root = post(
                "/music-operation-service/v2/service/musiclist/detail/bymusiclistid",
                JSONObject()
                    .put("musicListID", id)
                    .put("copyrightSwitch", "1")
                    .put("start", start)
                    .put("limit", "50"),
                authenticated = token.isNotBlank()
            )
            val arr = root.optJSONObject("musicListInfoEx")?.optJSONArray("songSimpleInfos")
            val page = tracksOf(arr)
            out.addAll(page)
            if (page.isEmpty() || (arr?.length() ?: 0) < 50) break
            start += 50
        }
        return out.distinctBy { it.extraId }
    }

    fun albumTracks(albumId: String): List<Track> {
        val out = mutableListOf<Track>()
        var start = 0
        while (start < 300) {
            val root = get(
                "/music-metacontent-service/v1/service/album/detail/byalbumcode",
                mapOf("albumCode" to albumId, "start" to start.toString(), "limit" to "50")
            )
            val arr = root.optJSONObject("albumInfoEx")?.optJSONArray("songSimpleInfos")
            val page = tracksOf(arr)
            out.addAll(page)
            if (page.isEmpty() || (arr?.length() ?: 0) < 50) break
            start += 50
        }
        return out.distinctBy { it.extraId }
    }

    fun artistTracks(artistId: String): List<Track> {
        val root = post(
            "/music-metacontent-service/v2/service/artist/detail/byartistcode",
            JSONObject().put("artistCode", artistId).put("songNum", 50).put("albumNum", 20)
        )
        return tracksOf(root.optJSONObject("artistInfoEx")?.optJSONArray("songSimpleInfos"))
    }

    private fun findTrack(node: Any?, depth: Int = 0): Track? {
        if (depth > 6) return null
        return when (node) {
            is JSONObject -> {
                trackOf(node)?.let { return it }
                val keys = node.keys()
                var found: Track? = null
                while (found == null && keys.hasNext()) {
                    found = findTrack(node.opt(keys.next()), depth + 1)
                }
                found
            }
            is JSONArray -> {
                var found: Track? = null
                var i = 0
                while (found == null && i < node.length()) {
                    found = findTrack(node.opt(i), depth + 1)
                    i++
                }
                found
            }
            else -> null
        }
    }

    fun songDetail(songId: String): Track? {
        if (songId.isBlank()) return null
        val attempts = listOf(
            {
                get(
                    "/music-metacontent-service/v1/service/song/detail/bysongcode",
                    mapOf("songCode" to songId)
                )
            },
            {
                post(
                    "/music-metacontent-service/v2/service/song/detail/bysongcode",
                    JSONObject().put("songCode", songId)
                )
            },
            {
                get(
                    "/music-metacontent-service/v1/service/content/detail/bycontentcode",
                    mapOf("contentCode" to songId, "contentType" to "1")
                )
            }
        )
        for (attempt in attempts) {
            val track = runCatching { findTrack(attempt()) }.getOrNull()
            if (track != null) return track
        }
        return search(songId).firstOrNull {
            it.extraId.substringBefore("|") == songId
        }
    }

    fun albumInfo(albumId: String): Album? = runCatching {
        val root = get(
            "/music-metacontent-service/v1/service/album/detail/byalbumcode",
            mapOf("albumCode" to albumId, "start" to "0", "limit" to "1")
        )
        val ex = root.optJSONObject("albumInfoEx") ?: return@runCatching null
        val info = ex.optJSONObject("albumSimpleInfo") ?: ex.optJSONObject("albumInfo") ?: ex
        val name = info.optString("contentName").ifBlank { info.optString("albumName") }
            .ifBlank { info.optString("name") }
        if (name.isBlank()) return@runCatching null
        Album(
            id = albumId,
            name = name,
            artist = info.optString("artistName").ifBlank { info.optString("subTitle") },
            coverUrl = coverOf(info).ifBlank { coverOf(ex) },
            extraId = albumId
        )
    }.getOrNull()

    fun artistInfo(artistId: String): Artist? = runCatching {
        val root = post(
            "/music-metacontent-service/v2/service/artist/detail/byartistcode",
            JSONObject().put("artistCode", artistId).put("songNum", 1).put("albumNum", 1)
        )
        val ex = root.optJSONObject("artistInfoEx") ?: return@runCatching null
        val info = ex.optJSONObject("artistSimpleInfo") ?: ex.optJSONObject("artistInfo") ?: ex
        val name = info.optString("contentName").ifBlank { info.optString("artistName") }
            .ifBlank { info.optString("name") }
        if (name.isBlank()) return@runCatching null
        Artist(
            id = artistId,
            name = name,
            avatarUrl = coverOf(info).ifBlank { coverOf(ex) },
            albumCount = info.optString("onlineAlbumNum").toIntOrNull() ?: 0,
            musicCount = info.optString("onlineCount").toIntOrNull() ?: 0,
            extraId = artistId
        )
    }.getOrNull()

    fun playlistInfo(playlistId: String): Playlist? = runCatching {
        val root = post(
            "/music-operation-service/v2/service/musiclist/detail/bymusiclistid",
            JSONObject()
                .put("musicListID", playlistId)
                .put("copyrightSwitch", "1")
                .put("start", 0)
                .put("limit", "1"),
            authenticated = token.isNotBlank()
        )
        val ex = root.optJSONObject("musicListInfoEx") ?: return@runCatching null
        val info = ex.optJSONObject("musicListSimpleInfo") ?: ex.optJSONObject("musicListInfo") ?: ex
        val name = info.optString("contentName").ifBlank { info.optString("musicListName") }
            .ifBlank { info.optString("playListName") }.ifBlank { info.optString("name") }
        if (name.isBlank()) return@runCatching null
        Playlist(
            id = playlistId,
            name = name,
            coverUrl = coverOf(info).ifBlank { coverOf(ex) },
            trackCount = info.optString("totalCount").toIntOrNull() ?: 0,
            playCount = info.optString("times").toLongOrNull() ?: 0,
            extraId = "playlist:$playlistId"
        )
    }.getOrNull()

    fun userPlaylists(): List<Playlist> {
        if (token.isBlank() || snsUserId.isBlank() || sessionExpired) return emptyList()
        if (likedCacheOwner != snsUserId) {
            likedCache = emptyList()
            likedCacheOwner = snsUserId
        }
        val out = mutableListOf<Playlist>()
        val liked = mutableListOf<Track>()
        var start = 0
        while (start < 1000) {
            val root = post(
                "/music-userbehavior-service/v3/service/favorite/simple/all",
                JSONObject()
                    .put("targetSnsUserID", snsUserId)
                    .put("start", start)
                    .put("limit", 50)
                    .put("contentTypes", JSONArray(listOf("1", "4", "5", "7"))),
                authenticated = true
            )
            if (!ok(root)) {
                noteAuthResult(root)
                break
            }
            val arr = root.optJSONArray("favoriteInfos") ?: JSONArray()
            if (arr.length() == 0) break
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val info = item.optJSONObject("contentSimpleInfo")
                    ?: item.optJSONObject("simpleInfo")
                    ?: item.optJSONObject("contentInfo")
                    ?: item
                val type = info.optString("contentType").ifBlank { item.optString("contentType") }
                when (type) {
                    "1" -> trackOf(info)?.let { liked.add(it) }
                    "4", "7" -> playlistsOf(JSONArray().put(info), "playlist").firstOrNull()?.let { out.add(it) }
                    "5" -> playlistsOf(JSONArray().put(info), "owned").firstOrNull()?.let { out.add(it) }
                }
            }
            if (arr.length() < 50) break
            start += 50
        }
        val result = mutableListOf<Playlist>()
        if (liked.isNotEmpty()) {
            result.add(
                Playlist(
                    id = "liked", name = "我喜欢的音乐", coverUrl = liked.first().coverUrl,
                    trackCount = liked.size, playCount = 0, extraId = "liked"
                )
            )
            likedCache = liked.distinctBy { it.extraId }
        }
        result.addAll(out.distinctBy { it.extraId })
        return result
    }

    @Volatile private var likedCache: List<Track> = emptyList()
    @Volatile private var likedCacheOwner: String = ""

    fun likedTracks(): List<Track> {
        if (likedCacheOwner != snsUserId) {
            likedCache = emptyList()
            likedCacheOwner = snsUserId
        }
        if (likedCache.isEmpty()) userPlaylists()
        return if (likedCacheOwner == snsUserId) likedCache else emptyList()
    }

    fun playUrl(extraId: String): Pair<String?, String> {
        val contentId = extraId.substringBefore("|")
        if (contentId.isBlank()) return null to "华为歌曲 ID 无效"
        var lastError = "华为音乐取链失败"
        val tiers = listOf(
            "7" to "超清无损 FLAC",
            "3" to "无损 FLAC",
            "2" to "HQ 320k",
            "1" to "标准 128k"
        )
        for ((quality, label) in tiers) {
            val root = post(
                "/music-play-service/v3/service/file/bycontentcode",
                JSONObject()
                    .put("contentCode", contentId)
                    .put("contentType", "1")
                    .put("qualityType", quality),
                authenticated = token.isNotBlank()
            )
            val url = root.optString("fileURL")
            if (ok(root) && url.isNotBlank()) {
                val audition = root.optLong("auditionTime")
                val auditionBegin = root.optLong("auditionBegin", -1L)
                val auditionEnd = root.optLong("auditionEnd", -1L)
                val fragment = auditionEnd > auditionBegin && auditionBegin >= 0 &&
                    auditionEnd - auditionBegin in 1..90000
                val trial = fragment || audition in 1..90000
                if (trial) {
                    lastError = if (sessionExpired) "华为音乐登录已过期，请重新登录有会员的华为账号"
                        else "华为音乐会员歌曲，登录有会员的华为账号后可完整播放"
                    continue
                }
                val actualQuality = root.optString("playQuality").ifBlank { quality }
                val actualLabel = tiers.firstOrNull { it.first == actualQuality }?.second ?: label
                return url.replace("http://", "https://") to actualLabel
            }
            noteAuthResult(root)
            val code = root.optJSONObject("result")?.optString("resultCode").orEmpty()
            lastError = when (code) {
                "142400" -> "华为音乐会员歌曲，登录有会员的华为账号后可播放"
                "142411" -> "华为音乐超清无损需超钻会员，已自动降档"
                "142409" -> "华为音乐超清无损需超级音乐会员，已自动降档"
                else -> root.optJSONObject("result")?.optString("resultMessage")
                    ?.takeIf { it.isNotBlank() } ?: "华为音乐取链失败"
            }
        }
        return null to lastError
    }

    fun lyrics(extraId: String): List<LyricLine> {
        val parts = extraId.split("|")
        val wordUrl = parts.getOrNull(2)?.let {
            runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault("")
        }.orEmpty()
        if (wordUrl.isNotBlank()) {
            val parsed = runCatching { parseHmrc(fetchText(wordUrl)) }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) return parsed
        }
        val lrcUrl = parts.getOrNull(1)?.let {
            runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault("")
        }.orEmpty()
        if (lrcUrl.isBlank()) return emptyList()
        return runCatching { parseLrcLines(fetchText(lrcUrl)) }.getOrDefault(emptyList())
    }

    private fun fetchText(url: String): String {
        val conn = URL(url.replace("http://", "https://")).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36")
        val stream = if (conn.responseCode in 200..399) conn.inputStream else conn.errorStream
        val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        return if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            GZIPInputStream(bytes.inputStream()).bufferedReader().use { it.readText() }
        } else String(bytes, Charsets.UTF_8)
    }

    private fun parseHmrc(text: String): List<LyricLine> {
        val linePattern = Regex("""^\[(\d+),(\d+)]""")
        val wordPattern = Regex("""<(\d+),(\d+)>""")
        val lines = mutableListOf<LyricLine>()
        text.lineSequence().forEach { raw ->
            val lineMatch = linePattern.find(raw.trim()) ?: return@forEach
            val start = lineMatch.groupValues[1].toLongOrNull() ?: return@forEach
            val body = raw.trim().substring(lineMatch.range.last + 1)
            val matches = wordPattern.findAll(body).toList()
            if (matches.isEmpty()) {
                val plain = body.trim()
                if (plain.isNotEmpty()) lines.add(LyricLine(start, plain))
                return@forEach
            }
            val syllables = mutableListOf<LyricSyllable>()
            matches.forEachIndexed { i, m ->
                val offset = m.groupValues[1].toLongOrNull() ?: 0
                val dur = m.groupValues[2].toLongOrNull() ?: 0
                val textEnd = if (i + 1 < matches.size) matches[i + 1].range.first else body.length
                val word = body.substring(m.range.last + 1, textEnd)
                if (word.isNotEmpty()) {
                    val wordStart = if (offset >= start) offset else start + offset
                    syllables.add(
                        LyricSyllable(word, wordStart, wordStart + dur.coerceAtLeast(1))
                    )
                }
            }
            val plain = syllables.joinToString("") { it.text }.trim()
            if (plain.isNotEmpty()) {
                lines.add(LyricLine(start, plain, syllables = syllables))
            }
        }
        return lines.sortedBy { it.timeMs }
    }

    data class LoginAttempt(val verifier: String, val state: String, val url: String)

    fun createLoginAttempt(): LoginAttempt {
        val verifier = base64Url(randomBytes(48))
        val state = base64Url(randomBytes(32))
        val challenge = base64Url(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8))
        )
        val params = linkedMapOf(
            "client_id" to "101444301",
            "redirect_uri" to "hms://redirect_uri",
            "response_type" to "code",
            "access_type" to "offline",
            "scope" to "openid",
            "countryCode" to "cn",
            "ui_locales" to "zh-cn",
            "state" to state,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256"
        )
        val query = params.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        return LoginAttempt(
            verifier, state,
            "https://oauth-login.platform.hicloud.com/oauth2/v3/authorize?$query"
        )
    }

    private fun randomBytes(size: Int): ByteArray {
        val bytes = ByteArray(size)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes
    }

    private fun base64Url(bytes: ByteArray): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun isCallback(url: String): Boolean =
        url.startsWith("hms://redirect_uri")

    fun completeLogin(callbackUrl: String, attempt: LoginAttempt): Pair<String, String> {
        val query = callbackUrl.substringAfter('?', "")
        fun param(name: String): String = query.split('&').firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')?.let { java.net.URLDecoder.decode(it, "UTF-8") }.orEmpty()
        val state = param("state")
        if (state != attempt.state) throw IllegalStateException("华为登录状态校验失败，请重试")
        val code = param("code")
        if (code.isBlank()) throw IllegalStateException("华为登录没有返回授权码")
        val form = linkedMapOf(
            "grant_type" to "authorization_code",
            "client_id" to "101444301",
            "redirect_uri" to "hms://redirect_uri",
            "code" to code,
            "code_verifier" to attempt.verifier
        )
        val tokenRoot = postForm("https://oauth-login.cloud.huawei.com/oauth2/v3/token", form)
        val accessToken = tokenRoot.optString("access_token")
        if (accessToken.isBlank()) throw IllegalStateException("华为登录换取令牌失败")
        val session = post(
            "/music-odpapp-service/v5/service/userinfo/loginex",
            JSONObject().put("accessToken", accessToken)
        )
        val musicToken = session.optString("token")
        val sns = session.optString("snsUserID")
        if (!ok(session) || musicToken.isBlank()) {
            throw IllegalStateException("华为音乐会话换取失败")
        }
        return musicToken to sns
    }

    private fun postForm(url: String, form: Map<String, String>): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 15000
        conn.readTimeout = 20000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36")
        val body = form.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val stream = if (conn.responseCode in 200..399) conn.inputStream else conn.errorStream
        val text = stream?.use { it.readBytes() }?.let { String(it, Charsets.UTF_8) }.orEmpty()
        return runCatching { JSONObject(text) }.getOrDefault(JSONObject())
    }

    private fun parseLrcLines(text: String): List<LyricLine> {
        val pattern = Regex("""\[(\d+):(\d+)(?:\.(\d+))?]""")
        val lines = mutableListOf<LyricLine>()
        text.lineSequence().forEach { raw ->
            val matches = pattern.findAll(raw).toList()
            if (matches.isEmpty()) return@forEach
            val content = raw.substring(matches.last().range.last + 1).trim()
            if (content.isEmpty()) return@forEach
            matches.forEach { m ->
                val min = m.groupValues[1].toLongOrNull() ?: 0
                val sec = m.groupValues[2].toLongOrNull() ?: 0
                val fracRaw = m.groupValues[3]
                val frac = when (fracRaw.length) {
                    0 -> 0L
                    1 -> (fracRaw.toLongOrNull() ?: 0) * 100
                    2 -> (fracRaw.toLongOrNull() ?: 0) * 10
                    else -> fracRaw.take(3).toLongOrNull() ?: 0
                }
                lines.add(LyricLine((min * 60 + sec) * 1000 + frac, content))
            }
        }
        return lines.sortedBy { it.timeMs }
    }
}
