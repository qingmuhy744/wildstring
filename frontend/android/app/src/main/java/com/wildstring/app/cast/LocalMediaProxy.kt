package com.wildstring.app.cast

import com.wildstring.app.data.RequestOwner
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import okhttp3.OkHttpClient
import okhttp3.Request

sealed class ProxySource {
    data class LocalFile(
        val file: File,
        val mimeType: String,
        val dlnaFeatures: String,
        val coverBytes: ByteArray? = null,
        val coverMimeType: String = "image/jpeg",
    ) : ProxySource()

    data class UpstreamTrack(
        val streamUrl: String,
        val coverUrl: String?,
        val mimeType: String,
        val dlnaFeatures: String,
        val upstreamClient: OkHttpClient,
        val requestOwner: String? = null,
    ) : ProxySource()
}

class LocalMediaProxy {
    private val sessions = ConcurrentHashMap<String, ProxySource>()
    private val rng = SecureRandom()
    private val lock = Any()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var executor: ExecutorService? = null
    @Volatile private var acceptThread: Thread? = null

    val port: Int get() = serverSocket?.localPort ?: 0

    fun start(): Int {
        synchronized(lock) {
            serverSocket?.takeIf { !it.isClosed }?.let { return it.localPort }
            val sock = ServerSocket(0, 32, InetAddress.getByName("0.0.0.0"))
            val pool = Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "wildstring-dlna-proxy-worker").apply { isDaemon = true }
            }
            serverSocket = sock
            executor = pool
            acceptThread = Thread({
                while (!sock.isClosed) {
                    val client = try {
                        sock.accept()
                    } catch (_: Exception) {
                        break
                    }
                    try {
                        pool.execute { handleConnection(client) }
                    } catch (_: Exception) {
                        runCatching { client.close() }
                    }
                }
            }, "wildstring-dlna-proxy-accept").apply {
                isDaemon = true
                start()
            }
            return sock.localPort
        }
    }

    fun stop() {
        synchronized(lock) {
            sessions.clear()
            runCatching { serverSocket?.close() }
            serverSocket = null
            acceptThread?.interrupt()
            acceptThread = null
            executor?.shutdownNow()
            executor = null
        }
    }

    fun register(source: ProxySource): String {
        val bytes = ByteArray(18)
        rng.nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        sessions[token] = source
        return token
    }

    fun revoke(token: String) {
        sessions.remove(token)
    }

    fun revokeAll() {
        sessions.clear()
    }

    fun streamUrl(lanIp: String, token: String): String = "http://$lanIp:$port/stream/$token"

    fun coverUrl(lanIp: String, token: String): String = "http://$lanIp:$port/cover/$token"

    private fun handleConnection(socket: Socket) {
        socket.use { client ->
            runCatching {
                client.soTimeout = 15_000
                val input = client.getInputStream()
                val headerBytes = readHeaderBlock(input) ?: return
                val headerText = String(headerBytes, Charsets.ISO_8859_1)
                val lines = headerText.split("\r\n")
                val requestLine = lines.firstOrNull().orEmpty().trim()
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeSimpleStatus(client.getOutputStream(), 400, "Bad Request")
                    return
                }
                val method = parts[0].uppercase(Locale.US)
                val rawTarget = parts[1].substringBefore('?')
                if (method != "GET" && method != "HEAD") {
                    writeSimpleStatus(client.getOutputStream(), 405, "Method Not Allowed")
                    return
                }

                var rangeHeader: String? = null
                for (line in lines.drop(1)) {
                    val idx = line.indexOf(':')
                    if (idx <= 0) continue
                    val name = line.substring(0, idx).trim().lowercase(Locale.US)
                    if (name == "range") {
                        rangeHeader = line.substring(idx + 1).trim()
                    }
                }

                val out = BufferedOutputStream(client.getOutputStream())
                when {
                    rawTarget.startsWith("/stream/") -> {
                        val token = rawTarget.removePrefix("/stream/")
                        val source = sessions[token]
                        if (source == null) {
                            writeSimpleStatus(out, 404, "Not Found")
                        } else {
                            serveStream(out, method, source, rangeHeader)
                        }
                    }
                    rawTarget.startsWith("/cover/") -> {
                        val token = rawTarget.removePrefix("/cover/")
                        val source = sessions[token]
                        if (source == null) {
                            writeSimpleStatus(out, 404, "Not Found")
                        } else {
                            serveCover(out, method, source)
                        }
                    }
                    else -> writeSimpleStatus(out, 404, "Not Found")
                }
                out.flush()
            }
        }
    }

    private fun serveStream(
        out: OutputStream,
        method: String,
        source: ProxySource,
        rangeHeader: String?,
    ) {
        when (source) {
            is ProxySource.LocalFile -> serveLocalFile(out, method, source, rangeHeader)
            is ProxySource.UpstreamTrack -> serveUpstream(
                out = out,
                method = method,
                targetUrl = source.streamUrl,
                defaultMime = source.mimeType,
                dlnaFeatures = source.dlnaFeatures,
                upstreamClient = source.upstreamClient,
                requestOwner = source.requestOwner,
                rangeHeader = rangeHeader,
            )
        }
    }

    private fun serveCover(out: OutputStream, method: String, source: ProxySource) {
        when (source) {
            is ProxySource.LocalFile -> {
                val bytes = source.coverBytes
                if (bytes == null) {
                    writeSimpleStatus(out, 404, "Not Found")
                    return
                }
                val headers = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: ${source.coverMimeType}\r\n")
                    append("Content-Length: ${bytes.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray(Charsets.ISO_8859_1))
                if (method == "GET") out.write(bytes)
            }
            is ProxySource.UpstreamTrack -> {
                val url = source.coverUrl
                if (url.isNullOrBlank()) {
                    writeSimpleStatus(out, 404, "Not Found")
                    return
                }
                serveUpstream(
                    out = out,
                    method = method,
                    targetUrl = url,
                    defaultMime = "image/jpeg",
                    dlnaFeatures = null,
                    upstreamClient = source.upstreamClient,
                    requestOwner = source.requestOwner,
                    rangeHeader = null,
                )
            }
        }
    }

    private fun serveLocalFile(
        out: OutputStream,
        method: String,
        source: ProxySource.LocalFile,
        rangeHeader: String?,
    ) {
        if (!source.file.isFile) {
            writeSimpleStatus(out, 404, "Not Found")
            return
        }
        RandomAccessFile(source.file, "r").use { raf ->
            val totalLen = raf.length()
            val byteRange = if (rangeHeader != null) parseByteRange(rangeHeader, totalLen) else null
            if (rangeHeader != null && byteRange == null) {
                val headers = buildString {
                    append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                    append("Content-Range: bytes */$totalLen\r\n")
                    append("Content-Length: 0\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray(Charsets.ISO_8859_1))
                return
            }

            val start = byteRange?.first ?: 0L
            val end = byteRange?.last ?: (totalLen - 1L).coerceAtLeast(0L)
            val contentLength = if (totalLen == 0L) 0L else (end - start + 1L).coerceAtLeast(0L)
            val statusLine = if (byteRange != null) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"

            val headers = buildString {
                append("$statusLine\r\n")
                append("Content-Type: ${source.mimeType}\r\n")
                append("Content-Length: $contentLength\r\n")
                append("Accept-Ranges: bytes\r\n")
                if (byteRange != null) {
                    append("Content-Range: bytes $start-$end/$totalLen\r\n")
                }
                append("transferMode.dlna.org: Streaming\r\n")
                append("contentFeatures.dlna.org: ${source.dlnaFeatures}\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(headers.toByteArray(Charsets.ISO_8859_1))
            if (method == "HEAD" || contentLength <= 0L) return

            raf.seek(start)
            val buf = ByteArray(8192)
            var remaining = contentLength
            while (remaining > 0L) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val read = raf.read(buf, 0, toRead)
                if (read <= 0) break
                out.write(buf, 0, read)
                remaining -= read.toLong()
            }
        }
    }

    private fun serveUpstream(
        out: OutputStream,
        method: String,
        targetUrl: String,
        defaultMime: String,
        dlnaFeatures: String?,
        upstreamClient: OkHttpClient,
        requestOwner: String?,
        rangeHeader: String?,
    ) {
        val builder = Request.Builder().url(targetUrl).method(method, null)
        if (requestOwner != null) {
            builder.tag(RequestOwner::class.java, RequestOwner(requestOwner))
        }
        if (!rangeHeader.isNullOrBlank()) {
            builder.header("Range", rangeHeader)
        }
        val response = try {
            upstreamClient.newCall(builder.build()).execute()
        } catch (_: Exception) {
            writeSimpleStatus(out, 502, "Bad Gateway")
            return
        }

        response.use { resp ->
            if (resp.code == 416) {
                val contentRange = resp.header("Content-Range")
                val headers = buildString {
                    append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                    if (!contentRange.isNullOrBlank()) append("Content-Range: $contentRange\r\n")
                    append("Content-Length: 0\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray(Charsets.ISO_8859_1))
                return
            }
            if (!resp.isSuccessful) {
                writeSimpleStatus(out, resp.code, resp.message.ifBlank { "Upstream Error" })
                return
            }

            // Emit only sanitized playback headers; never forward cookies or upstream auth headers.
            val mime = resp.header("Content-Type")?.takeIf { it.isNotBlank() } ?: defaultMime
            val contentLength = resp.header("Content-Length")?.toLongOrNull()
            val contentRange = resp.header("Content-Range")
            val statusText = if (resp.code == 206) "Partial Content" else "OK"

            val headers = buildString {
                append("HTTP/1.1 ${resp.code} $statusText\r\n")
                append("Content-Type: $mime\r\n")
                if (contentLength != null) {
                    append("Content-Length: $contentLength\r\n")
                }
                if (!contentRange.isNullOrBlank()) {
                    append("Content-Range: $contentRange\r\n")
                }
                append("Accept-Ranges: bytes\r\n")
                if (!dlnaFeatures.isNullOrBlank()) {
                    append("transferMode.dlna.org: Streaming\r\n")
                    append("contentFeatures.dlna.org: $dlnaFeatures\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            out.write(headers.toByteArray(Charsets.ISO_8859_1))
            if (method == "HEAD") return

            val bodyStream = resp.body.byteStream()
            val buf = ByteArray(8192)
            while (true) {
                val read = bodyStream.read(buf)
                if (read < 0) break
                out.write(buf, 0, read)
            }
        }
    }

    private fun readHeaderBlock(input: java.io.InputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        var matched = 0
        while (out.size() < 16_384) {
            val b = input.read()
            if (b < 0) return if (out.size() > 0) out.toByteArray() else null
            out.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) return out.toByteArray()
        }
        return out.toByteArray()
    }

    private fun writeSimpleStatus(out: OutputStream, code: Int, message: String) {
        val headers = "HTTP/1.1 $code $message\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(Charsets.ISO_8859_1))
    }

    companion object {
        internal fun parseByteRange(header: String, totalLength: Long): LongRange? {
            if (totalLength <= 0L) return null
            val spec = header.trim()
            if (!spec.startsWith("bytes=", ignoreCase = true)) return null
            val rangePart = spec.substring(6).substringBefore(',').trim()
            val dash = rangePart.indexOf('-')
            if (dash < 0) return null
            val startStr = rangePart.substring(0, dash).trim()
            val endStr = rangePart.substring(dash + 1).trim()
            return if (startStr.isEmpty()) {
                val suffix = endStr.toLongOrNull() ?: return null
                if (suffix <= 0L) return null
                val start = (totalLength - suffix).coerceAtLeast(0L)
                start..(totalLength - 1L)
            } else {
                val start = startStr.toLongOrNull() ?: return null
                if (start < 0L || start >= totalLength) return null
                val end = if (endStr.isEmpty()) {
                    totalLength - 1L
                } else {
                    val parsedEnd = endStr.toLongOrNull() ?: return null
                    if (parsedEnd < start) return null
                    minOf(parsedEnd, totalLength - 1L)
                }
                start..end
            }
        }
    }
}
