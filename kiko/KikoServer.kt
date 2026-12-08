package com.nuvio.tv.kiko

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * A tiny Stremio-style addon that lives inside the app and only answers to this TV (127.0.0.1).
 * Add http://127.0.0.1:48765/manifest.json once under Nuvio's addons: the matched local movies and
 * series then appear as catalog rows on the Home screen, open like any other title, and their stream
 * is the local file. The lists are built from the metadata cache on every request, so a new scan
 * (or an unplugged drive) is reflected immediately.
 */
object KikoServer {
    const val PORT = 48765
    private const val SELF = "http://127.0.0.1:$PORT"

    @Volatile
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    @Synchronized
    fun start(context: Context) {
        if (server != null) return
        try {
            val socket = ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))
            server = socket
            val app = context.applicationContext
            Thread({
                while (!socket.isClosed) {
                    try {
                        val client = socket.accept()
                        pool.execute { handle(app, client) }
                    } catch (_: Exception) {
                        // keep serving
                    }
                }
            }, "kiko-addon").apply { isDaemon = true }.start()
        } catch (_: Exception) {
            server = null // port busy: the addon is simply unavailable
        }
    }

    private fun handle(context: Context, client: Socket) {
        client.use { socket ->
            try {
                socket.soTimeout = 30000
                val input = BufferedInputStream(socket.getInputStream())
                val requestLine = readLine(input) ?: return
                var range: String? = null
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
                }
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val head = parts[0].equals("HEAD", ignoreCase = true)
                val path = parts[1].substringBefore('?')
                val out = socket.getOutputStream()
                when {
                    path == "/manifest.json" -> json(out, manifest())
                    path.startsWith("/catalog/") -> json(out, catalog(context, path))
                    path.startsWith("/stream/") -> json(out, streams(context, path))
                    path.startsWith("/file/") -> file(context, out, path, range, head)
                    else -> text(out, 404, "Not found")
                }
            } catch (_: Exception) {
                // client went away
            }
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 8192) return null
        }
    }

    private fun write(out: OutputStream, status: String, type: String, body: ByteArray) {
        val head = "HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray())
        out.write(body)
        out.flush()
    }

    private fun json(out: OutputStream, body: JSONObject) =
        write(out, "200 OK", "application/json; charset=utf-8", body.toString().toByteArray(Charsets.UTF_8))

    private fun text(out: OutputStream, code: Int, message: String) =
        write(out, "$code $message", "text/plain", message.toByteArray())

    // ---------- addon documents ----------

    private fun manifest(): JSONObject = JSONObject().apply {
        put("id", "com.kiko.localfiles")
        put("version", "1.0.0")
        put("name", "Local Files")
        put("description", "Movies and series found on this TV's drives")
        put("resources", JSONArray().put("catalog").put("stream"))
        put("types", JSONArray().put("movie").put("series"))
        put("idPrefixes", JSONArray().put("tt"))
        put("catalogs", JSONArray()
            .put(JSONObject().put("type", "movie").put("id", "kikolocal").put("name", "Local Movies")
                .put("extra", JSONArray().put(JSONObject().put("name", "skip"))))
            .put(JSONObject().put("type", "series").put("id", "kikolocal").put("name", "Local Series")
                .put("extra", JSONArray().put(JSONObject().put("name", "skip")))))
    }

    private fun catalog(context: Context, path: String): JSONObject {
        // /catalog/<type>/<id>[/<extra>].json
        val segments = path.removePrefix("/catalog/").removeSuffix(".json").split('/')
        val type = segments.getOrNull(0) ?: return JSONObject().put("metas", JSONArray())
        val skip = segments.drop(2).firstOrNull { it.startsWith("skip=") }?.removePrefix("skip=")?.toIntOrNull() ?: 0
        val metas = JSONArray()
        if (skip == 0) {
            val wantSeries = type == "series"
            val seen = HashSet<String>()
            val items = KikoMetadata.entries(context)
                .filter { it.meta.isEpisode == wantSeries }
                .sortedBy { it.meta.title.lowercase() }
            for (entry in items) {
                val m = entry.meta
                val id = m.imdbId ?: continue
                if (!seen.add(id)) continue
                metas.put(JSONObject().apply {
                    put("id", id)
                    put("type", type)
                    put("name", m.title)
                    m.poster?.let { put("poster", it) }
                    (m.backdrop)?.let { put("background", it) }
                    m.overview?.let { put("description", it) }
                    m.year?.let { put("releaseInfo", it) }
                })
            }
        }
        return JSONObject().put("metas", metas)
    }

    private fun streams(context: Context, path: String): JSONObject {
        // /stream/<type>/<id>.json where id is "tt1234567" or "tt1234567:season:episode"
        val id = URLDecoder.decode(path.removePrefix("/stream/").substringAfter('/').removeSuffix(".json"), "UTF-8")
        val pieces = id.split(':')
        val imdb = pieces[0]
        val season = pieces.getOrNull(1)?.toIntOrNull()
        val episode = pieces.getOrNull(2)?.toIntOrNull()
        val result = JSONArray()
        val file = KikoMetadata.findFile(context, imdb, season, episode)
        if (file != null) {
            val encoded = android.util.Base64.encodeToString(
                file.absolutePath.toByteArray(Charsets.UTF_8),
                android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
            )
            result.put(JSONObject().apply {
                put("name", "Local Files")
                put("title", file.name)
                put("url", "$SELF/file/$encoded/${Uri_encode(file.name)}")
                put("behaviorHints", JSONObject().put("filename", file.name).put("videoSize", file.length()))
            })
        }
        return JSONObject().put("streams", result)
    }

    @Suppress("FunctionName")
    private fun Uri_encode(name: String): String = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")

    // ---------- file streaming with Range support ----------

    private fun mime(file: File): String = when (file.extension.lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "ts", "m2ts", "mts" -> "video/mp2t"
        else -> "application/octet-stream"
    }

    private fun file(context: Context, out: OutputStream, path: String, range: String?, head: Boolean) {
        val encoded = path.removePrefix("/file/").substringBefore('/')
        val file = try {
            File(String(android.util.Base64.decode(encoded, android.util.Base64.URL_SAFE), Charsets.UTF_8))
        } catch (_: Exception) {
            return text(out, 400, "Bad request")
        }
        // Only files that belong to the scanned library are served.
        val allowed = KikoMetadata.entries(context).any { it.file.absolutePath == file.absolutePath }
        if (!allowed || !file.isFile || !file.canRead()) return text(out, 404, "Not found")

        val length = file.length()
        var start = 0L
        var end = length - 1
        var partial = false
        val match = range?.let { Regex("""bytes=(\d*)-(\d*)""").find(it) }
        if (match != null) {
            val a = match.groupValues[1]
            val b = match.groupValues[2]
            if (a.isNotEmpty()) {
                start = a.toLong()
                if (b.isNotEmpty()) end = minOf(b.toLong(), length - 1)
            } else if (b.isNotEmpty()) {
                start = maxOf(0L, length - b.toLong())
            }
            if (start > end) {
                out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$length\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }
            partial = true
        }
        val size = end - start + 1
        val status = if (partial) "206 Partial Content" else "200 OK"
        val header = StringBuilder("HTTP/1.1 $status\r\nContent-Type: ${mime(file)}\r\nContent-Length: $size\r\nAccept-Ranges: bytes\r\n")
        if (partial) header.append("Content-Range: bytes $start-$end/$length\r\n")
        header.append("Connection: close\r\n\r\n")
        out.write(header.toString().toByteArray())
        if (head) {
            out.flush()
            return
        }
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buffer = ByteArray(64 * 1024)
            var left = size
            while (left > 0) {
                val read = raf.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (read < 0) break
                out.write(buffer, 0, read)
                left -= read
            }
        }
        out.flush()
    }
}
