package com.witanime

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Local `127.0.0.1` chunked HTTP Range proxy for Google Drive downloads.
 *
 * Google Drive returns `200 text/html (Quota exceeded)` for unbounded `Range: bytes=0-`
 * or full-file requests, while bounded `Range: bytes=start-end` (e.g. 2 MB chunks)
 * returns `206 Partial Content (video/mp4)`. This proxy translates player requests into
 * consecutive 2 MB bounded upstream Range requests so ExoPlayer/mpv can stream & seek.
 */
object WitAnimeGDriveServer {
    private const val TAG = "WitAnimeGDriveServer"
    private const val CHUNK_SIZE = 2L * 1024L * 1024L
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    data class DriveEntry(
        val directUrl: String,
        val contentType: String,
        val totalSize: Long
    )

    private val entries = ConcurrentHashMap<String, DriveEntry>()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    private val authToken: String by lazy {
        val bytes = ByteArray(12)
        SecureRandom().nextBytes(bytes)
        bytes.joinToString("") { "%02x".format(it) }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var localPort: Int = 0

    private val executor = Executors.newCachedThreadPool()

    private fun ensureStarted(): Int {
        if (localPort > 0 && serverSocket?.isClosed == false) return localPort
        synchronized(this) {
            if (localPort > 0 && serverSocket?.isClosed == false) return localPort
            val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            localPort = ss.localPort
            val acceptThread = Thread {
                while (!ss.isClosed) {
                    try {
                        val client = ss.accept()
                        executor.execute { handleClient(client) }
                    } catch (_: Exception) {
                        if (ss.isClosed) break
                    }
                }
            }
            acceptThread.isDaemon = true
            acceptThread.name = "WitAnimeGDriveProxy"
            acceptThread.start()
            return localPort
        }
    }

    fun probeAndRegister(fileId: String, directUrl: String): String? {
        return try {
            val req = Request.Builder()
                .url(directUrl)
                .header("User-Agent", USER_AGENT)
                .header("Referer", "https://drive.google.com/")
                .header("Range", "bytes=0-1023")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val ct = resp.header("Content-Type")?.lowercase().orEmpty()
                if ((resp.code != 200 && resp.code != 206) || ct.contains("text/html")) {
                    Log.w(TAG, "Probe rejected for $fileId: code=${resp.code} ct=$ct")
                    return null
                }
                val totalSize = parseTotalSize(resp.header("Content-Range"))
                    ?: resp.header("Content-Length")?.toLongOrNull()
                    ?: -1L
                if (totalSize <= 0L) {
                    Log.w(TAG, "Unknown totalSize for $fileId")
                    return null
                }
                val cleanCt = ct.substringBefore(';').ifBlank { "video/mp4" }
                entries[fileId] = DriveEntry(directUrl, cleanCt, totalSize)
                val port = ensureStarted()
                "http://127.0.0.1:$port/$authToken/gdrive/$fileId.mp4"
            }
        } catch (e: Exception) {
            Log.w(TAG, "probeAndRegister failed for $fileId: ${e.message}")
            null
        }
    }

    private fun parseTotalSize(contentRange: String?): Long? {
        if (contentRange.isNullOrBlank()) return null
        val slashIdx = contentRange.lastIndexOf('/')
        if (slashIdx < 0) return null
        return contentRange.substring(slashIdx + 1).trim().toLongOrNull()
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')

            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(':').trim()
                }
            }

            val expectedPrefix = "/$authToken/gdrive/"
            if (!path.startsWith(expectedPrefix) || (method != "GET" && method != "HEAD")) {
                sendSimpleResponse(socket, "404 Not Found")
                return
            }
            val fileId = path.removePrefix(expectedPrefix).removeSuffix(".mp4")
            val entry = entries[fileId]
            if (entry == null) {
                sendSimpleResponse(socket, "404 Not Found")
                return
            }

            val total = entry.totalSize
            var start = 0L
            var end = total - 1L
            var isPartial = false

            if (rangeHeader != null && rangeHeader.startsWith("bytes=", ignoreCase = true)) {
                val spec = rangeHeader.substringAfter('=').substringBefore(',').trim()
                val dashIdx = spec.indexOf('-')
                if (dashIdx >= 0) {
                    val sStr = spec.substring(0, dashIdx).trim()
                    val eStr = spec.substring(dashIdx + 1).trim()
                    if (sStr.isNotEmpty()) {
                        start = sStr.toLongOrNull()?.coerceIn(0L, total - 1L) ?: 0L
                        end = if (eStr.isNotEmpty()) {
                            (eStr.toLongOrNull() ?: (total - 1L)).coerceIn(start, total - 1L)
                        } else {
                            total - 1L
                        }
                    } else if (eStr.isNotEmpty()) {
                        val suffix = eStr.toLongOrNull() ?: 0L
                        start = (total - suffix).coerceAtLeast(0L)
                        end = total - 1L
                    }
                    isPartial = true
                }
            }

            val contentLength = (end - start + 1L).coerceAtLeast(0L)
            val out = BufferedOutputStream(socket.getOutputStream(), 65536)
            val statusLine = if (isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
            val headers = buildString {
                append(statusLine).append("\r\n")
                append("Content-Type: ").append(entry.contentType).append("\r\n")
                append("Accept-Ranges: bytes\r\n")
                if (isPartial) {
                    append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(total).append("\r\n")
                }
                append("Content-Length: ").append(contentLength).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(headers.toByteArray(Charsets.US_ASCII))
            out.flush()

            if (method == "HEAD") return

            var cursor = start
            val buf = ByteArray(65536)
            while (cursor <= end) {
                val chunkEnd = minOf(cursor + CHUNK_SIZE - 1L, end)
                val upReq = Request.Builder()
                    .url(entry.directUrl)
                    .header("User-Agent", USER_AGENT)
                    .header("Referer", "https://drive.google.com/")
                    .header("Range", "bytes=$cursor-$chunkEnd")
                    .build()
                var bytesWrittenInChunk = 0L
                httpClient.newCall(upReq).execute().use { upResp ->
                    val ct = upResp.header("Content-Type")?.lowercase().orEmpty()
                    if ((upResp.code != 200 && upResp.code != 206) || ct.contains("text/html")) {
                        Log.w(TAG, "Upstream chunk failed ($cursor-$chunkEnd): code=${upResp.code} ct=$ct")
                        return
                    }
                    val stream = upResp.body.byteStream()
                    while (true) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        bytesWrittenInChunk += n
                    }
                }
                out.flush()
                if (bytesWrittenInChunk <= 0L) break
                cursor += bytesWrittenInChunk
            }
        } catch (_: Exception) {
            // Normal on player seek/close
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun sendSimpleResponse(socket: Socket, status: String) {
        try {
            val msg = "HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(msg.toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().flush()
        } catch (_: Exception) {}
    }
}
