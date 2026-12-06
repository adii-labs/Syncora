package com.syncora.app

import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Syncora v1.0.0 — Fast Embedded Phone Storage Server (Port 8766)
 * Backs the Windows File Explorer FTP bridge with full Browse, Download,
 * Upload, New Folder, Rename, and Delete over local LAN (256 KB buffers).
 */
class PhoneFileServer(
    private val port: Int = 8766,
    val authToken: String
) {
    private val rootDir: File = Environment.getExternalStorageDirectory().canonicalFile
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null

    fun start() {
        if (running) return
        running = true
        pool.execute {
            try {
                serverSocket = ServerSocket(port)
                while (running) {
                    val client = serverSocket?.accept() ?: break
                    client.tcpNoDelay = true
                    pool.execute { handleClient(client) }
                }
            } catch (_: Exception) {}
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        pool.shutdownNow()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 30000
            val input = BufferedInputStream(s.getInputStream(), 262144)
            val out = s.getOutputStream()

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawTarget = parts[1]

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }

            if (method == "OPTIONS") {
                sendSimple(out, "204 No Content", "text/plain", ByteArray(0))
                return
            }

            val qIdx = rawTarget.indexOf('?')
            val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
            val query = parseQuery(if (qIdx >= 0) rawTarget.substring(qIdx + 1) else "")

            if (query["token"] != authToken) {
                sendSimple(out, "401 Unauthorized", "application/json", """{"error":"Unauthorized"}""".toByteArray())
                return
            }

            when (path) {
                "/api/list" -> handleList(out, query["path"] ?: "")
                "/api/stream" -> handleFileStream(out, query["path"] ?: "", headers["range"], asDownload = false)
                "/api/download" -> handleFileStream(out, query["path"] ?: "", headers["range"], asDownload = true)
                "/api/upload" -> if (method == "POST") {
                    val contentLen = headers["content-length"]?.toLongOrNull() ?: 0L
                    handleUpload(input, out, query["path"] ?: "", query["filename"] ?: "upload.bin", contentLen)
                }
                "/api/mkdir" -> if (method == "POST") handleMkdir(out, query["path"] ?: "", query["name"] ?: "New Folder")
                "/api/rename" -> if (method == "POST") handleRename(out, query["path"] ?: "", query["new_name"] ?: "")
                "/api/delete" -> if (method == "POST") handleDelete(out, query["path"] ?: "")
                else -> sendSimple(out, "404 Not Found", "text/plain", "Not Found".toByteArray())
            }
        }
    }

    private fun resolveSafe(reqPath: String): File {
        val target = if (reqPath.isBlank()) rootDir else File(reqPath).canonicalFile
        if (!target.path.startsWith(rootDir.path)) {
            throw SecurityException("Access denied outside Phone storage root")
        }
        return target
    }

    private fun safeName(raw: String): String =
        File(raw).name.replace(Regex("""[<>:"/\\|?*]"""), "_").ifBlank { "item" }

    private fun handleList(out: OutputStream, reqPath: String) {
        try {
            val dir = resolveSafe(reqPath)
            val arr = JSONArray()
            val children = dir.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) ?: emptyList()
            for (f in children.take(800)) {
                if (f.name.startsWith(".")) continue
                val obj = JSONObject()
                obj.put("name", f.name)
                obj.put("path", f.canonicalPath)
                obj.put("is_dir", f.isDirectory)
                obj.put("size", if (f.isDirectory) 0L else f.length())
                obj.put("mtime", f.lastModified() / 1000L)
                arr.put(obj)
            }
            val resp = JSONObject()
            resp.put("path", dir.canonicalPath)
            resp.put("parent", if (dir.canonicalPath == rootDir.canonicalPath) JSONObject.NULL else dir.parentFile?.canonicalPath)
            resp.put("items", arr)
            sendSimple(out, "200 OK", "application/json; charset=utf-8", resp.toString().toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            sendSimple(out, "403 Forbidden", "application/json", """{"error":${JSONObject.quote(e.message ?: "error")}}""".toByteArray())
        }
    }

    private fun handleMkdir(out: OutputStream, reqPath: String, name: String) {
        try {
            val dir = resolveSafe(reqPath)
            val created = File(dir, safeName(name)).canonicalFile
            if (!created.path.startsWith(rootDir.path)) throw SecurityException("Denied")
            val ok = created.exists() || created.mkdirs()
            sendSimple(out, "200 OK", "application/json", """{"ok":$ok}""".toByteArray())
        } catch (e: Exception) {
            sendSimple(out, "400 Bad Request", "application/json", """{"ok":false}""".toByteArray())
        }
    }

    private fun handleRename(out: OutputStream, reqPath: String, newName: String) {
        try {
            val src = resolveSafe(reqPath)
            if (src == rootDir || !src.exists() || newName.isBlank()) throw IllegalArgumentException("Invalid")
            val dst = File(src.parentFile, safeName(newName)).canonicalFile
            if (!dst.path.startsWith(rootDir.path)) throw SecurityException("Denied")
            val ok = src.renameTo(dst)
            sendSimple(out, "200 OK", "application/json", """{"ok":$ok}""".toByteArray())
        } catch (_: Exception) {
            sendSimple(out, "400 Bad Request", "application/json", """{"ok":false}""".toByteArray())
        }
    }

    private fun handleDelete(out: OutputStream, reqPath: String) {
        try {
            val target = resolveSafe(reqPath)
            if (target == rootDir || !target.exists()) throw IllegalArgumentException("Invalid")
            val ok = if (target.isDirectory) target.deleteRecursively() else target.delete()
            sendSimple(out, "200 OK", "application/json", """{"ok":$ok}""".toByteArray())
        } catch (_: Exception) {
            sendSimple(out, "400 Bad Request", "application/json", """{"ok":false}""".toByteArray())
        }
    }

    private fun handleFileStream(out: OutputStream, reqPath: String, rangeHdr: String?, asDownload: Boolean) {
        try {
            val file = resolveSafe(reqPath)
            if (!file.exists() || !file.isFile) {
                sendSimple(out, "404 Not Found", "text/plain", "Not found".toByteArray())
                return
            }
            val total = file.length()
            var start = 0L
            var end = (total - 1).coerceAtLeast(0L)
            var partial = false

            if (!rangeHdr.isNullOrBlank() && rangeHdr.startsWith("bytes=")) {
                val spec = rangeHdr.removePrefix("bytes=").split(",")[0].trim()
                val segs = spec.split("-")
                if (segs.size == 2) {
                    if (segs[0].isNotEmpty()) start = segs[0].toLong()
                    if (segs[1].isNotEmpty()) end = segs[1].toLong().coerceAtMost(total - 1)
                    partial = true
                }
            }
            val length = if (total > 0) (end - start + 1) else 0L
            val mime = guessMime(file.name)
            val sb = StringBuilder()
            sb.append("HTTP/1.1 ").append(if (partial) "206 Partial Content" else "200 OK").append("\r\n")
            sb.append("Content-Type: ").append(mime).append("\r\n")
            sb.append("Content-Length: ").append(length).append("\r\n")
            sb.append("Accept-Ranges: bytes\r\n")
            sb.append("Access-Control-Allow-Origin: *\r\n")
            if (partial) sb.append("Content-Range: bytes $start-$end/$total\r\n")
            if (asDownload) {
                val enc = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
                sb.append("Content-Disposition: attachment; filename*=UTF-8''$enc\r\n")
            }
            sb.append("Connection: close\r\n\r\n")
            out.write(sb.toString().toByteArray(Charsets.UTF_8))

            FileInputStream(file).use { fis ->
                fis.skip(start)
                val buf = ByteArray(262144)
                var rem = length
                while (rem > 0) {
                    val n = fis.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    rem -= n
                }
            }
            out.flush()
        } catch (e: Exception) {
            sendSimple(out, "500 Internal Server Error", "text/plain", (e.message ?: "Error").toByteArray())
        }
    }

    private fun handleUpload(input: BufferedInputStream, out: OutputStream, reqPath: String, filename: String, contentLen: Long) {
        try {
            val dir = resolveSafe(reqPath)
            val name = safeName(filename)
            val dest = File(dir, name)
            FileOutputStream(dest).use { fos ->
                val buf = ByteArray(262144)
                var rem = contentLen
                while (rem > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                    if (n <= 0) break
                    fos.write(buf, 0, n)
                    rem -= n
                }
            }
            sendSimple(out, "200 OK", "application/json", """{"ok":true,"name":${JSONObject.quote(name)}}""".toByteArray())
        } catch (e: Exception) {
            sendSimple(out, "400 Bad Request", "application/json", """{"ok":false}""".toByteArray())
        }
    }

    private fun sendSimple(out: OutputStream, status: String, contentType: String, body: ByteArray) {
        val hdr = "HTTP/1.1 $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
            "Connection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (prev == '\r'.code && sb.isNotEmpty()) sb.deleteCharAt(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
            prev = b
        }
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isBlank()) return emptyMap()
        return q.split("&").mapNotNull { pair ->
            val i = pair.indexOf('=')
            if (i <= 0) null
            else URLDecoder.decode(pair.substring(0, i), "UTF-8") to URLDecoder.decode(pair.substring(i + 1), "UTF-8")
        }.toMap()
    }

    private fun guessMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mp4" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "pdf" -> "application/pdf"
        else -> "application/octet-stream"
    }
}
