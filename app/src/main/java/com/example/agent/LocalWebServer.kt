package com.example.agent

import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight embedded HTTP/1.1 server bound strictly to loopback (127.0.0.1)
 * so web games and websites built by JARVIS can open directly in the device browser
 * via `http://127.0.0.1:<port>/<project>/index.html`.
 */
class LocalWebServer(private val rootDir: File) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var pool: ExecutorService? = null

    @Volatile
    var listeningPort: Int = 0
        private set

    fun ensureStarted(): Int {
        if (running.get() && listeningPort > 0) return listeningPort
        synchronized(this) {
            if (running.get() && listeningPort > 0) return listeningPort
            rootDir.mkdirs()
            val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            listeningPort = ss.localPort
            running.set(true)
            val exec = Executors.newCachedThreadPool()
            pool = exec
            acceptThread = Thread({
                while (running.get() && !ss.isClosed) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    exec.execute { handleClient(client) }
                }
            }, "JarvisLocalWebServer").apply { start() }
            return listeningPort
        }
    }

    fun urlFor(slug: String, fileName: String = "index.html"): String {
        val port = ensureStarted()
        return "http://127.0.0.1:$port/$slug/$fileName"
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            runCatching {
                sock.soTimeout = 5000
                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                val requestLine = reader.readLine() ?: return
                // Drain remaining headers
                while (true) {
                    val h = reader.readLine() ?: break
                    if (h.isBlank()) break
                }

                val parts = requestLine.split(" ")
                val fullTarget = parts.getOrNull(1) ?: "/"
                val rawPath = fullTarget.substringBefore("?")
                val query = fullTarget.substringAfter("?", "")
                val isDownload = query.contains("download=1")
                val decoded = URLDecoder.decode(rawPath, "UTF-8").trimStart('/')
                val relPath = if (decoded.isBlank()) "index.html" else decoded

                val rootCanon = rootDir.canonicalFile
                var target = File(rootCanon, relPath).canonicalFile
                if (target.isDirectory) {
                    target = File(target, "index.html").canonicalFile
                }

                val out = sock.getOutputStream()
                if (!target.path.startsWith(rootCanon.path) || !target.exists() || !target.isFile) {
                    writeResponse(out, "404 Not Found", "text/plain; charset=utf-8", "Not found".toByteArray())
                    return
                }

                val mime = guessMime(target.name)
                val bytes = BufferedInputStream(target.inputStream()).use { it.readBytes() }
                val downloadName = if (isDownload) "${target.parentFile?.name ?: "game"}.html" else null
                writeResponse(out, "200 OK", mime, bytes, downloadName)
            }
        }
    }

    private fun writeResponse(
        out: OutputStream,
        status: String,
        contentType: String,
        body: ByteArray,
        downloadFileName: String? = null
    ) {
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            if (!downloadFileName.isNullOrBlank()) {
                append("Content-Disposition: attachment; filename=\"").append(downloadFileName).append("\"\r\n")
            }
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    private fun guessMime(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase()) {
            "html", "htm" -> "text/html; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "js" -> "application/javascript; charset=utf-8"
            "json" -> "application/json; charset=utf-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            else -> "application/octet-stream"
        }
    }

    fun stop() {
        running.set(false)
        listeningPort = 0
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { pool?.shutdownNow() }
        pool = null
    }
}
