package dev.tc191.spw.lyricsbridge

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.LyricsLine
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.WorkshopApi
import org.pf4j.Extension
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Salt Player for Windows (SPW) 的歌词提供方插件。
 *
 * 插件只负责把 SPW 当前解析好的曲目 / 歌词 / 进度上报给本机的 lyrics hub：
 * `POST http://127.0.0.1:28747/ingest/spw`，由 hub 再分发给 Noctalia、Kotonoha 等显示端。
 * 协议（规范格式）：
 *   full:  {"playing": bool, "positionMs": int, "track": {...}, "cover": path?, "lines": [...]}
 *   clock: {"playing": bool, "positionMs": int}
 * lines 里每行 {"startMs","endMs","text","translation","words":[{"startMs","endMs","text"}]}
 */
object LyricsBridge {
    private const val HUB_HOST = "127.0.0.1"
    private const val HUB_PORT = 28747
    private const val HUB_PATH = "/ingest/spw"
    private const val PLAYERCTL = "/usr/bin/playerctl"
    private const val PLAYER_ID = "salt-player"
    private const val POST_TIMEOUT_MS = 800L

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
    private var ticker: ScheduledExecutorService? = null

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

    private val positionQueued = AtomicBoolean(false)

    fun start() {
        if (active) return
        active = true
        val ex = Executors.newSingleThreadExecutor { r ->
            Thread(r, "spw-lyrics-hub").apply { isDaemon = true }
        }
        executor = ex
        positionQueued.set(false)
        val se = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "spw-lyrics-hub-clock").apply { isDaemon = true }
        }
        ticker = se
        se.scheduleAtFixedRate({
            submit {
                tickCount += 1
                if (tickCount % 10 == 0) postFull() else postClock()
            }
        }, 1000L, 1000L, TimeUnit.MILLISECONDS)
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
            postFull()
        }
    }

    fun stop() {
        active = false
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
            postFull()
        }
    }

    fun onLyrics(lyricsLines: List<LyricsLine>) {
        lines = lyricsLines
        submit { postFull() }
    }

    fun onPosition(position: Long) {
        positionMs = position
        if (positionQueued.compareAndSet(false, true)) {
            submit {
                positionQueued.set(false)
                val latestCover = fetchCover()
                if (latestCover != cover) {
                    cover = latestCover
                    postFull()
                } else {
                    postClock()
                }
            }
        }
    }

    fun onSeek(position: Long) {
        positionMs = position
        submit { postClock() }
    }

    fun onPlaying(isPlaying: Boolean) {
        playing = isPlaying
        submit { postClock() }
    }

    private fun submit(task: () -> Unit) {
        if (!active) return
        val ex = executor ?: return
        try {
            ex.execute(task)
        } catch (_: Throwable) {
        }
    }

    private fun postClock() {
        if (!active) return
        postHub("{\"playing\":$playing,\"positionMs\":$positionMs}")
    }

    private fun postFull() {
        if (!active) return
        val current = track ?: return
        val sb = StringBuilder(2048)
        sb.append('{')
        sb.append("\"playing\":").append(playing).append(',')
        sb.append("\"positionMs\":").append(positionMs).append(',')
        sb.append("\"track\":{")
        sb.append("\"id\":").append(jsonString(current.id)).append(',')
        sb.append("\"title\":").append(jsonString(current.title)).append(',')
        sb.append("\"artist\":").append(jsonString(current.artist)).append(',')
        sb.append("\"album\":").append(jsonString(current.album)).append(',')
        sb.append("\"durationMs\":").append(current.durationMs.coerceAtLeast(0L)).append(',')
        sb.append("\"path\":").append(jsonString(current.path)).append("},")
        cover?.takeIf { it.isNotEmpty() }?.let {
            sb.append("\"cover\":").append(jsonString(it)).append(',')
        }
        sb.append("\"lines\":").append(linesJson()).append('}')
        postHub(sb.toString())
    }

    private fun linesJson(): String {
        val sorted = lines.filter { it.startTime >= 0 }.sortedBy { it.startTime }
        if (sorted.isEmpty()) return "[]"
        val sb = StringBuilder(4096)
        sb.append('[')
        for ((index, line) in sorted.withIndex()) {
            if (index > 0) sb.append(',')
            val start = line.startTime.coerceAtLeast(0L)
            val end = line.endTime.coerceAtLeast(start)
            sb.append('{')
            sb.append("\"startMs\":").append(start).append(',')
            sb.append("\"endMs\":").append(end).append(',')
            sb.append("\"text\":").append(jsonString(line.pureMainText)).append(',')
            sb.append("\"translation\":").append(jsonString(line.pureSubText ?: "")).append(',')
            sb.append("\"words\":")
            val words = buildWords(line)
            if (words == null) {
                sb.append("[]")
            } else {
                sb.append('[')
                for ((wordIndex, word) in words.withIndex()) {
                    if (wordIndex > 0) sb.append(',')
                    sb.append("{\"startMs\":").append(word.first)
                    sb.append(",\"endMs\":").append(word.second)
                    sb.append(",\"text\":").append(jsonString(word.third)).append('}')
                }
                sb.append(']')
            }
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    /**
     * 逐词时间：取自 SPW 的 lyricsCells，要求单元文本拼起来与整行文本一致；
     * 对不齐时返回 null，由 hub 退回整行高亮。
     */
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

    private fun fetchPlayerctlLengthMs(): Long {
        val raw = runPlayerctl("{{mpris:length}}") ?: return 0L
        val lengthUs = raw.trim().toLongOrNull() ?: return 0L
        return if (lengthUs > 0L) lengthUs / 1000 else 0L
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

    private fun uriToPath(uri: String): String {
        if (!uri.startsWith("file://")) return uri
        return try {
            URLDecoder.decode(uri.removePrefix("file://"), StandardCharsets.UTF_8.name())
        } catch (_: Throwable) {
            uri.removePrefix("file://")
        }
    }

    private fun postHub(json: String) {
        if (!active) return
        try {
            val body = json.toByteArray(StandardCharsets.UTF_8)
            Socket().use { socket ->
                socket.soTimeout = POST_TIMEOUT_MS.toInt()
                socket.connect(InetSocketAddress(HUB_HOST, HUB_PORT), 400)
                val head = "POST $HUB_PATH HTTP/1.1\r\n" +
                    "Host: $HUB_HOST:$HUB_PORT\r\n" +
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
