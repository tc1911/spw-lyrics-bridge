package dev.tc191.spw.lyricsbridge

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.LyricsLine
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.WorkshopApi
import org.pf4j.Extension
import java.io.File
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Salt Player for Windows (SPW) Workshop 插件：把当前曲目、歌词时间轴、逐字时间、
 * 播放进度和封面推给本地的歌词显示端。
 *
 * 目前接两个接收端：
 * - Noctalia 的 lyrics 插件（外部推送协议：`noctalia msg plugin <service> all push-state '<json>'`）
 * - Kotonoha 的 adapter 协议（`POST http://127.0.0.1:<port>/kotonoha/adapter`，
 *   `kotonoha.adapter` v1 的 snapshot / clock）
 *
 * 路径和端口是常量，分叉时可改顶部常量或按 README 说明调整。
 */
object LyricsBridge {
    private const val NOCTALIA = "/usr/bin/noctalia"
    private const val PLAYERCTL = "/usr/bin/playerctl"
    private const val PLAYER_ID = "salt-player"
    private const val SERVICE = "h465855hgg/lyrics:service"
    private const val PLAYER_NAME = "Salt Player"
    private const val PUSH_TIMEOUT_MS = 3000L
    private const val ADAPTER_ID = "spw-lyricsbridge"
    private const val KOTONOHA_PORT = 28745
    private const val KOTONOHA_PATH = "/kotonoha/adapter"
    private const val HTTP_HOST = "127.0.0.1"
    private const val HTTP_PORT = 28746

    private data class Track(
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
        val id: String,
        val path: String
    )

    @Volatile
    private var executor: ExecutorService? = null

    @Volatile
    private var ticker: java.util.concurrent.ScheduledExecutorService? = null

    @Volatile
    private var httpServer: ServerSocket? = null

    private var tickCount = 0

    @Volatile
    private var active = false

    @Volatile
    private var track: Track? = null

    @Volatile
    private var lines: List<LyricsLine> = emptyList()

    @Volatile
    private var positionMs = 0L

    @Volatile
    private var playing = false

    @Volatile
    private var cover: String? = null

    @Volatile
    private var kotonohaTrackRef: String? = null

    private val positionQueued = AtomicBoolean(false)
    private val sendLock = Any()
    private val kotonohaSequence = AtomicLong(System.currentTimeMillis())

    fun start() {
        if (active) return
        active = true
        val ex = Executors.newSingleThreadExecutor { r ->
            Thread(r, "spw-noctalia-lyrics").apply { isDaemon = true }
        }
        executor = ex
        positionQueued.set(false)
        val se = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "spw-lyricsbridge-clock").apply { isDaemon = true }
        }
        ticker = se
        se.scheduleAtFixedRate({
            submit {
                tickCount += 1
                if (tickCount % 10 == 0) pushFull(lines) else sendKotonohaClock()
            }
        }, 1000L, 1000L, TimeUnit.MILLISECONDS)
        startHttpServer()
        ex.execute {
            try {
                playing = WorkshopApi.playback.isPlaying()
            } catch (_: Throwable) {
            }
            try {
                lines = WorkshopApi.playback.getLyricsLines()
            } catch (_: Throwable) {
            }
            if (track == null) {
                track = fetchPlayerctlTrack()
            }
            cover = fetchCover()
            pushFull(lines)
        }
    }

    fun stop() {
        active = false
        stopHttpServer()
        ticker?.shutdownNow()
        ticker = null
        executor?.shutdownNow()
        executor = null
    }

    fun onTrack(mediaItem: MediaItem) {
        track = Track(
            title = mediaItem.title,
            artist = mediaItem.artist,
            album = mediaItem.album,
            durationMs = mediaItem.duration,
            id = mediaItem.id.ifEmpty { mediaItem.path },
            path = mediaItem.path
        )
        lines = emptyList()
        positionMs = 0L
        submit {
            if ((track?.durationMs ?: 0L) <= 0L) {
                val lengthMs = fetchPlayerctlLengthMs()
                if (lengthMs > 0L) track = track?.copy(durationMs = lengthMs)
            }
            cover = fetchCover()
            pushFull(emptyList())
        }
    }

    fun onLyrics(lyricsLines: List<LyricsLine>) {
        lines = lyricsLines
        submit { pushFull(lyricsLines) }
    }

    fun onPosition(position: Long) {
        positionMs = position
        if (positionQueued.compareAndSet(false, true)) {
            submit {
                positionQueued.set(false)
                val latestCover = fetchCover()
                if (latestCover != cover) {
                    cover = latestCover
                    pushFull(lines)
                } else {
                    pushPosition()
                }
            }
        }
    }

    fun onSeek(position: Long) {
        positionMs = position
        submit { pushPosition() }
    }

    fun onPlaying(isPlaying: Boolean) {
        playing = isPlaying
        submit { pushPosition() }
    }

    private fun submit(task: () -> Unit) {
        if (!active) return
        val ex = executor ?: return
        try {
            ex.execute(task)
        } catch (_: Throwable) {
        }
    }

    private fun pushPosition() {
        val json = "{\"position\":${positionMs * 1000},\"playing\":$playing}"
        send("push-state", json)
        sendKotonohaClock()
    }

    private fun pushFull(lines: List<LyricsLine>) {
        val current = track ?: return
        val sb = StringBuilder(1024)
        sb.append("{\"track\":").append(trackJson(current))
        sb.append(",\"lines\":").append(linesJson(lines))
        sb.append(",\"position\":").append(positionMs * 1000)
        sb.append(",\"playing\":").append(playing)
        cover?.takeIf { it.isNotEmpty() }?.let { sb.append(",\"cover\":").append(jsonString(it)) }
        sb.append('}')
        send("push-state", sb.toString())
        sendKotonohaSnapshot()
    }

    private fun trackJson(track: Track): String {
        val durationUs = track.durationMs.coerceAtLeast(0L) * 1000
        val sb = StringBuilder(256)
        sb.append('{')
        sb.append("\"title\":").append(jsonString(track.title)).append(',')
        sb.append("\"artist\":").append(jsonString(track.artist)).append(',')
        sb.append("\"album\":").append(jsonString(track.album)).append(',')
        sb.append("\"duration\":").append(durationUs).append(',')
        sb.append("\"position\":").append(positionMs * 1000).append(',')
        sb.append("\"status\":").append(jsonString(if (playing) "Playing" else "Paused")).append(',')
        sb.append("\"playerInstance\":").append(jsonString(PLAYER_ID)).append(',')
        sb.append("\"playerName\":").append(jsonString(PLAYER_NAME)).append(',')
        sb.append("\"trackId\":").append(jsonString(track.id)).append(',')
        sb.append("\"mediaUrl\":").append(jsonString(track.path))
        sb.append('}')
        return sb.toString()
    }

    private fun linesJson(lines: List<LyricsLine>): String {
        if (lines.isEmpty()) return "[]"
        val sb = StringBuilder(4096)
        sb.append('[')
        for ((index, line) in lines.withIndex()) {
            if (index > 0) sb.append(',')
            val duration = (line.endTime - line.startTime).coerceAtLeast(0L)
            sb.append('{')
            sb.append("\"time\":").append(line.startTime).append(',')
            sb.append("\"duration\":").append(duration).append(',')
            sb.append("\"text\":").append(jsonString(line.pureMainText)).append(',')
            sb.append("\"translation\":").append(jsonString(line.pureSubText ?: "")).append(',')
            sb.append("\"romanization\":\"\",")
            sb.append("\"chars\":")
            val chars = buildChars(line)
            if (chars == null) {
                sb.append("[]")
            } else {
                sb.append('[')
                for ((i, t) in chars.withIndex()) {
                    if (i > 0) sb.append(',')
                    sb.append(t)
                }
                sb.append(']')
            }
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    /**
     * 把 SPW 的逐字单元展开成 Noctalia 期望的逐字符时间（码点数与文本一致，单位毫秒）。
     * 对齐不了时返回 null，组件会退回整行高亮。
     */
    private fun buildChars(line: LyricsLine): List<Long>? {
        val text = line.pureMainText
        if (text.isEmpty() || line.lyricsCells.isEmpty()) return null
        val codePoints = text.codePoints().toArray()
        val out = LongArray(codePoints.size) { Long.MIN_VALUE }
        var cursor = 0
        for (cell in line.lyricsCells) {
            if (cell.text.isEmpty()) continue
            val cellPoints = cell.text.codePoints().toArray()
            val pos = findSequence(codePoints, cellPoints, cursor)
            if (pos < 0) return null
            for (i in cursor until pos) out[i] = cell.startTime
            val start = cell.startTime
            val end = cell.endTime.coerceAtLeast(start)
            for (k in cellPoints.indices) {
                out[pos + k] = if (cellPoints.size == 1) {
                    start
                } else {
                    start + (end - start) * k / cellPoints.size
                }
            }
            cursor = pos + cellPoints.size
        }
        if (cursor == 0) return null
        for (i in cursor until out.size) out[i] = out[cursor - 1]
        var previous = -1L
        for (value in out) {
            if (value < 0 || value < previous) return null
            previous = value
        }
        return out.toList()
    }

    private fun findSequence(haystack: IntArray, needle: IntArray, from: Int): Int {
        if (needle.isEmpty()) return from
        var i = from
        while (i <= haystack.size - needle.size) {
            var ok = true
            for (k in needle.indices) {
                if (haystack[i + k] != needle[k]) {
                    ok = false
                    break
                }
            }
            if (ok) return i
            i++
        }
        return -1
    }

    private fun runPlayerctl(format: String): String? {
        return try {
            val pb = ProcessBuilder(PLAYERCTL, "-p", PLAYER_ID, "metadata", "--format", format)
            pb.redirectErrorStream(true)
            val process = pb.start()
            val raw = process.inputStream.bufferedReader().use { it.readText() }.trim()
            process.waitFor(2, TimeUnit.SECONDS)
            raw
        } catch (_: Throwable) {
            null
        }
    }

    private fun fetchPlayerctlTrack(): Track? {
        val sep = "\u001f"
        val format = "{{title}}$sep{{artist}}$sep{{album}}$sep{{mpris:length}}$sep{{xesam:url}}$sep{{mpris:trackid}}"
        val raw = runPlayerctl(format) ?: return null
        if (raw.isEmpty()) return null
        val parts = raw.split(sep)
        if (parts.size < 6) return null
        val title = parts[0].trim()
        if (title.isEmpty() && parts[1].trim().isEmpty()) return null
        val durationUs = parts[3].trim().toLongOrNull() ?: 0L
        val path = parts[4].trim()
        return Track(
            title = title,
            artist = parts[1].trim(),
            album = parts[2].trim(),
            durationMs = durationUs / 1000,
            id = parts[5].trim().ifEmpty { path },
            path = path
        )
    }

    private fun fetchCover(): String? {
        val raw = runPlayerctl("{{mpris:artUrl}}") ?: return null
        if (raw.isEmpty()) return null
        val source = File(uriToPath(raw))
        if (!source.isFile) return null
        return try {
            val dir = File(System.getProperty("user.home"), ".cache/spw-noctalia-lyrics")
            if (!dir.isDirectory && !dir.mkdirs()) return null
            val dest = File(dir, source.name)
            if (!dest.isFile || dest.length() != source.length() || dest.lastModified() < source.lastModified()) {
                Files.copy(source.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            dest.absolutePath
        } catch (_: Throwable) {
            null
        }
    }

    private fun fetchPlayerctlLengthMs(): Long {
        val raw = runPlayerctl("{{mpris:length}}") ?: return 0L
        val lengthUs = raw.trim().toLongOrNull() ?: return 0L
        return if (lengthUs > 0L) lengthUs / 1000 else 0L
    }

    private fun uriToPath(uri: String): String {
        if (!uri.startsWith("file://")) return uri
        return try {
            URLDecoder.decode(uri.removePrefix("file://"), StandardCharsets.UTF_8.name())
        } catch (_: Throwable) {
            uri.removePrefix("file://")
        }
    }

    private fun send(event: String, payload: String) {
        if (!active) return
        try {
            synchronized(sendLock) {
                val pb = ProcessBuilder(NOCTALIA, "msg", "plugin", SERVICE, "all", event, payload)
                pb.redirectErrorStream(true)
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
                ensureRuntimeDir(pb)
                val process = pb.start()
                process.outputStream.close()
                if (!process.waitFor(PUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun ensureRuntimeDir(pb: ProcessBuilder) {
        val env = pb.environment()
        if (!env["XDG_RUNTIME_DIR"].isNullOrEmpty()) return
        val uid = try {
            File("/proc/self/status").useLines { lines ->
                lines.firstOrNull { it.startsWith("Uid:") }
            }?.trim()?.split(Regex("\\s+"))?.getOrNull(1)
        } catch (_: Throwable) {
            null
        }
        if (uid != null) env["XDG_RUNTIME_DIR"] = "/run/user/$uid"
    }

    private fun sendKotonohaSnapshot() {
        val current = track ?: return
        val ref = "$ADAPTER_ID:$PLAYER_ID:${current.id}"
        kotonohaTrackRef = ref
        val sb = StringBuilder(2048)
        sb.append("{\"protocol\":\"kotonoha.adapter\",\"version\":1,\"type\":\"snapshot\"")
        sb.append(",\"adapter\":").append(jsonString(ADAPTER_ID))
        sb.append(",\"sequence\":").append(kotonohaSequence.incrementAndGet())
        sb.append(",\"capturedAt\":").append(jsonString(Instant.now().toString()))
        sb.append(",\"playback\":{")
        sb.append("\"playerId\":").append(jsonString(PLAYER_ID))
        sb.append(",\"status\":").append(jsonString(if (playing) "Playing" else "Paused"))
        sb.append(",\"positionS\":").append(seconds(positionMs))
        if (current.durationMs > 0) sb.append(",\"durationS\":").append(seconds(current.durationMs))
        sb.append(",\"track\":{")
        sb.append("\"stableId\":").append(jsonString(current.id))
        sb.append(",\"title\":").append(jsonString(current.title))
        sb.append(",\"rawTitle\":").append(jsonString(current.title))
        sb.append(",\"artist\":").append(jsonString(current.artist))
        sb.append(",\"album\":").append(jsonString(current.album))
        if (current.path.isNotEmpty()) {
            val url = if (current.path.startsWith("/")) "file://${current.path}" else current.path
            sb.append(",\"url\":").append(jsonString(url))
        }
        if (current.durationMs > 0) sb.append(",\"durationS\":").append(seconds(current.durationMs))
        sb.append("}}")
        sb.append(",\"lyrics\":").append(kotonohaLyrics(current))
        sb.append('}')
        postKotonoha(sb.toString())
    }

    private fun sendKotonohaClock() {
        val ref = kotonohaTrackRef ?: return
        val sb = StringBuilder(512)
        sb.append("{\"protocol\":\"kotonoha.adapter\",\"version\":1,\"type\":\"clock\"")
        sb.append(",\"adapter\":").append(jsonString(ADAPTER_ID))
        sb.append(",\"sequence\":").append(kotonohaSequence.incrementAndGet())
        sb.append(",\"capturedAt\":").append(jsonString(Instant.now().toString()))
        sb.append(",\"trackRef\":").append(jsonString(ref))
        sb.append(",\"positionS\":").append(seconds(positionMs))
        sb.append(",\"status\":").append(jsonString(if (playing) "Playing" else "Paused"))
        sb.append('}')
        postKotonoha(sb.toString())
    }

    private fun kotonohaLyrics(current: Track): String {
        val source = lines.filter { it.startTime >= 0 }.sortedBy { it.startTime }
        if (source.isEmpty()) return "null"
        val wordTimed = source.any { buildWords(it) != null }
        val sb = StringBuilder(4096)
        sb.append('{')
        sb.append("\"source\":\"spw\"")
        sb.append(",\"sourceName\":\"Salt Player\"")
        if (current.id.isNotEmpty()) sb.append(",\"songId\":").append(jsonString(current.id))
        sb.append(",\"timing\":").append(jsonString(if (wordTimed) "Word" else "Line"))
        if (current.durationMs > 0) sb.append(",\"durationS\":").append(seconds(current.durationMs))
        sb.append(",\"lines\":[")
        for ((index, line) in source.withIndex()) {
            if (index > 0) sb.append(',')
            val startMs = line.startTime.coerceAtLeast(0)
            val endMs = line.endTime.coerceAtLeast(startMs)
            val words = buildWords(line)
            sb.append('{')
            sb.append("\"index\":").append(index)
            sb.append(",\"id\":").append(jsonString(index.toString()))
            sb.append(",\"start\":").append(seconds(startMs))
            sb.append(",\"end\":").append(seconds(endMs))
            sb.append(",\"text\":").append(jsonString(line.pureMainText))
            sb.append(",\"translation\":").append(jsonString(line.pureSubText ?: ""))
            sb.append(",\"words\":[")
            if (words != null) {
                for ((i, word) in words.withIndex()) {
                    if (i > 0) sb.append(',')
                    sb.append("{\"start\":").append(seconds(word.first))
                    sb.append(",\"end\":").append(seconds(word.second))
                    sb.append(",\"text\":").append(jsonString(word.third)).append('}')
                }
            }
            sb.append("]}")
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun buildWords(line: LyricsLine): List<Triple<Long, Long, String>>? {
        val cells = line.lyricsCells
        if (cells.isEmpty()) return null
        val out = ArrayList<Triple<Long, Long, String>>(cells.size)
        val joined = StringBuilder()
        for (cell in cells) {
            if (cell.startTime < 0 || cell.endTime < cell.startTime) return null
            out.add(Triple(cell.startTime, cell.endTime, cell.text))
            joined.append(cell.text)
        }
        if (joined.toString() != line.pureMainText) return null
        return out
    }

    private fun seconds(valueMs: Long): String {
        val value = valueMs.coerceAtLeast(0L) / 1000.0
        return String.format(Locale.ROOT, "%.3f", value)
    }

    private fun postKotonoha(json: String) {
        try {
            val body = json.toByteArray(StandardCharsets.UTF_8)
            Socket().use { socket ->
                socket.soTimeout = 800
                socket.connect(InetSocketAddress("127.0.0.1", KOTONOHA_PORT), 400)
                val head = "POST $KOTONOHA_PATH HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$KOTONOHA_PORT\r\n" +
                    "Content-Type: application/json; charset=utf-8\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n"
                val out = socket.getOutputStream()
                out.write(head.toByteArray(StandardCharsets.US_ASCII))
                out.write(body)
                out.flush()
                socket.getInputStream().read(ByteArray(256))
            }
        } catch (_: Throwable) {
        }
    }

    private data class HttpResp(val status: Int, val body: String)

    private fun startHttpServer() {
        if (httpServer != null) return
        try {
            val server = ServerSocket()
            server.reuseAddress = true
            server.bind(InetSocketAddress(HTTP_HOST, HTTP_PORT))
            httpServer = server
            Thread({ httpLoop(server) }, "spw-lyricsbridge-http").apply { isDaemon = true }.start()
        } catch (_: Throwable) {
        }
    }

    private fun stopHttpServer() {
        try {
            httpServer?.close()
        } catch (_: Throwable) {
        }
        httpServer = null
    }

    private fun httpLoop(server: ServerSocket) {
        while (active && !server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: Throwable) {
                break
            }
            try {
                socket.use { client ->
                    client.soTimeout = 2000
                    val reader = client.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                    val requestLine = reader.readLine()
                    if (requestLine != null) {
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val parts = requestLine.split(" ", limit = 3)
                        val method = parts.getOrNull(0) ?: ""
                        val target = parts.getOrNull(1) ?: ""
                        val response = when (method) {
                            "GET", "HEAD" -> route(target)
                            else -> HttpResp(405, "{\"error\":\"method_not_allowed\"}")
                        }
                        writeHttp(client.getOutputStream(), response, method == "HEAD")
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun route(target: String): HttpResp {
        val queryIndex = target.indexOf('?')
        val path = if (queryIndex >= 0) target.substring(0, queryIndex) else target
        val query = if (queryIndex >= 0) parseQuery(target.substring(queryIndex + 1)) else emptyMap()
        return when (path) {
            "/spw/current" -> HttpResp(200, currentJson())
            "/spw/lyrics" -> lyricsResponse(query)
            else -> HttpResp(404, "{\"error\":\"not_found\"}")
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        val result = HashMap<String, String>()
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val key = if (eq >= 0) part.substring(0, eq) else part
            val value = if (eq >= 0) part.substring(eq + 1) else ""
            try {
                result[URLDecoder.decode(key, StandardCharsets.UTF_8.name())] =
                    URLDecoder.decode(value, StandardCharsets.UTF_8.name())
            } catch (_: Throwable) {
            }
        }
        return result
    }

    private fun currentJson(): String {
        val current = track
        val sb = StringBuilder(256)
        sb.append('{')
        sb.append("\"playing\":").append(playing).append(',')
        sb.append("\"positionMs\":").append(positionMs).append(',')
        sb.append("\"track\":")
        if (current == null) sb.append("null") else sb.append(trackPlainJson(current))
        sb.append('}')
        return sb.toString()
    }

    private fun trackPlainJson(track: Track): String {
        val sb = StringBuilder(256)
        sb.append('{')
        sb.append("\"id\":").append(jsonString(track.id)).append(',')
        sb.append("\"title\":").append(jsonString(track.title)).append(',')
        sb.append("\"artist\":").append(jsonString(track.artist)).append(',')
        sb.append("\"album\":").append(jsonString(track.album)).append(',')
        sb.append("\"durationMs\":").append(track.durationMs.coerceAtLeast(0L)).append(',')
        sb.append("\"path\":").append(jsonString(track.path))
        sb.append('}')
        return sb.toString()
    }

    private fun lyricsResponse(query: Map<String, String>): HttpResp {
        val current = track ?: return HttpResp(404, "{\"error\":\"no_track\"}")
        val requestedId = query["id"]?.trim().orEmpty()
        if (requestedId.isNotEmpty() && requestedId != current.id) {
            return HttpResp(404, "{\"error\":\"track_mismatch\"}")
        }
        val sorted = lines.filter { it.startTime >= 0 }.sortedBy { it.startTime }
        val lrc = lrcText(current, sorted, translation = false)
        val tlyric = lrcText(current, sorted, translation = true)
        val awlyric = yrcText(sorted)
        val sb = StringBuilder(1024)
        sb.append('{')
        sb.append("\"id\":").append(jsonString(current.id)).append(',')
        sb.append("\"title\":").append(jsonString(current.title)).append(',')
        sb.append("\"artist\":").append(jsonString(current.artist)).append(',')
        sb.append("\"album\":").append(jsonString(current.album)).append(',')
        sb.append("\"durationMs\":").append(current.durationMs.coerceAtLeast(0L)).append(',')
        sb.append("\"lrc\":").append(jsonString(lrc)).append(',')
        sb.append("\"tlyric\":").append(jsonString(tlyric)).append(',')
        sb.append("\"awlyric\":").append(jsonString(awlyric)).append(',')
        sb.append("\"wordTimed\":").append(awlyric.isNotEmpty())
        sb.append('}')
        return HttpResp(200, sb.toString())
    }

    private fun lrcText(track: Track, lines: List<LyricsLine>, translation: Boolean): String {
        val sb = StringBuilder(2048)
        if (!translation) {
            if (track.title.isNotEmpty()) sb.append("[ti:").append(lrcMeta(track.title)).append("]\n")
            if (track.artist.isNotEmpty()) sb.append("[ar:").append(lrcMeta(track.artist)).append("]\n")
            if (track.album.isNotEmpty()) sb.append("[al:").append(lrcMeta(track.album)).append("]\n")
            if (track.durationMs > 0) sb.append("[length:").append(lrcMeta(lrcLength(track.durationMs))).append("]\n")
        }
        for (line in lines) {
            val text = if (translation) (line.pureSubText ?: "") else line.pureMainText
            if (text.isEmpty()) continue
            sb.append('[').append(lrcTime(line.startTime)).append(']')
                .append(text.replace('\n', ' ').replace('\r', ' ')).append('\n')
        }
        return sb.toString()
    }

    private fun lrcMeta(value: String): String = value.replace('[', '(').replace(']', ')').replace('\n', ' ').replace('\r', ' ')

    private fun lrcTime(ms: Long): String {
        val total = ms.coerceAtLeast(0L)
        val minutes = total / 60000
        val seconds = (total % 60000) / 1000
        val centis = (total % 1000) / 10
        return String.format(Locale.ROOT, "%02d:%02d.%02d", minutes, seconds, centis)
    }

    private fun lrcLength(ms: Long): String {
        val total = ms.coerceAtLeast(0L)
        return String.format(Locale.ROOT, "%02d:%02d", total / 60000, (total % 60000) / 1000)
    }

    /**
     * 把 SPW 的歌词时间轴写成 YRC 逐字文本：`[行起始ms,行时长ms](词起始ms,词时长ms,0)词...`。
     * 没有合法逐字单元的行退化成一个覆盖整行的 "词"。
     */
    private fun yrcText(lines: List<LyricsLine>): String {
        val sb = StringBuilder(4096)
        for (line in lines) {
            val text = line.pureMainText
            if (text.isEmpty()) continue
            val start = line.startTime.coerceAtLeast(0L)
            val end = line.endTime.coerceAtLeast(start)
            val duration = end - start
            sb.append('[').append(start).append(',').append(duration).append(']')
            val words = buildWords(line)
            if (words != null) {
                for (word in words) {
                    sb.append('(').append(word.first).append(',')
                        .append((word.second - word.first).coerceAtLeast(0L)).append(",0)")
                        .append(yrcText(word.third))
                }
            } else {
                sb.append('(').append(start).append(',').append(duration).append(",0)")
                    .append(yrcText(text))
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    private fun yrcText(value: String): String = value
        .replace('\n', ' ')
        .replace('\r', ' ')
        .replace('(', '（')
        .replace(')', '）')

    private fun writeHttp(out: OutputStream, response: HttpResp, headOnly: Boolean) {
        val body = response.body.toByteArray(StandardCharsets.UTF_8)
        val reason = when (response.status) {
            200 -> "OK"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            else -> "Internal Server Error"
        }
        val head = "HTTP/1.1 ${response.status} $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(StandardCharsets.US_ASCII))
        if (!headOnly) out.write(body)
        out.flush()
    }

    private fun jsonString(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append(String.format("\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }
}

@Extension
class LyricsBridgeExtension : PlaybackExtensionPoint {
    override fun onBeforeLoadLyrics(mediaItem: MediaItem): String? {
        LyricsBridge.onTrack(mediaItem)
        return null
    }

    override fun onLyricsLinesUpdated(lyricsLines: List<LyricsLine>) {
        LyricsBridge.onLyrics(lyricsLines)
    }

    override fun onSeekTo(position: Long) {
        LyricsBridge.onSeek(position)
    }

    override fun onPositionUpdated(position: Long) {
        LyricsBridge.onPosition(position)
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        LyricsBridge.onPlaying(isPlaying)
    }
}
