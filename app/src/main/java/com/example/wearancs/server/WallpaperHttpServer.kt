package com.example.wearancs.server

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale

@Immutable
data class HttpServerUiState(
    val running: Boolean = false,
    val url: String? = null,
    val secondsRemaining: Int = 0,
    val statusMessage: String = "Đang tắt để tiết kiệm pin",
)

/**
 * Local HTTP Server nhẹ (zero-dependency) chạy theo nhu cầu để Safari trên iPhone cùng Wi-Fi upload ảnh nền:
 * - Giới hạn kích thước upload tối đa [MAX_UPLOAD_BYTES] (5 MB).
 * - Kiểm tra magic bytes (JPEG / PNG / WEBP) và downsample ảnh xuống tối đa 600x600 px để nhẹ RAM.
 * - Tự xóa file ảnh nền cũ, chỉ giữ đúng 1 ảnh hiện tại.
 * - Tự tắt khi hết timeout không hoạt động ([IDLE_TIMEOUT_SECONDS] = 180s) để không hao pin.
 */
class WallpaperHttpServer(
    private val context: Context,
    private val onWallpaperSaved: suspend (String?) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var countdownJob: Job? = null

    @Volatile
    private var deadlineMs: Long = 0L

    private val _state = MutableStateFlow(HttpServerUiState())
    val state: StateFlow<HttpServerUiState> = _state.asStateFlow()

    fun start(): Boolean {
        if (_state.value.running) {
            extendTimeout()
            return true
        }
        val ip = findLocalIpv4Address(context)
        if (ip == null) {
            _state.update {
                it.copy(
                    running = false,
                    url = null,
                    secondsRemaining = 0,
                    statusMessage = "Hãy bật Wi-Fi đồng hồ cùng mạng iPhone",
                )
            }
            return false
        }

        val socket = runCatching { ServerSocket(PREFERRED_PORT) }
            .getOrElse { runCatching { ServerSocket(0) }.getOrNull() }
            ?: run {
                _state.update { it.copy(statusMessage = "Không mở được cổng HTTP") }
                return false
            }

        serverSocket = socket
        val url = "http://$ip:${socket.localPort}/"
        extendTimeout()
        _state.value = HttpServerUiState(
            running = true,
            url = url,
            secondsRemaining = IDLE_TIMEOUT_SECONDS,
            statusMessage = "Quét QR bằng Camera iPhone",
        )

        acceptJob = scope.launch {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                launch { handleClient(client) }
            }
        }

        countdownJob = scope.launch {
            while (_state.value.running) {
                val remain = ((deadlineMs - System.currentTimeMillis()) / 1000L).toInt().coerceAtLeast(0)
                _state.update { it.copy(secondsRemaining = remain) }
                if (remain <= 0) {
                    stop("Hết thời gian chờ, đã tự tắt server")
                    break
                }
                delay(1000L)
            }
        }
        return true
    }

    fun stop(reason: String = "Đã tắt server") {
        countdownJob?.cancel()
        countdownJob = null
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        _state.value = HttpServerUiState(
            running = false,
            url = null,
            secondsRemaining = 0,
            statusMessage = reason,
        )
    }

    fun release() {
        stop()
        scope.cancel()
    }

    private fun extendTimeout() {
        deadlineMs = System.currentTimeMillis() + IDLE_TIMEOUT_SECONDS * 1000L
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = CLIENT_TIMEOUT_MS
            try {
                val input = BufferedInputStream(s.getInputStream())
                val requestLine = readAsciiLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    writeTextResponse(s, 400, "Bad Request", "text/plain; charset=utf-8", "Yêu cầu không hợp lệ")
                    return
                }
                val method = parts[0].uppercase(Locale.US)
                val path = parts[1].substringBefore('?')

                val headers = HashMap<String, String>()
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                            line.substring(colon + 1).trim()
                    }
                }

                extendTimeout()

                when {
                    method == "GET" && path == "/" -> {
                        writeTextResponse(s, 200, "OK", "text/html; charset=utf-8", UPLOAD_PAGE_HTML)
                    }

                    method == "POST" && path == "/reset" -> {
                        clearAllWallpapers(context)
                        onWallpaperSaved(null)
                        _state.update { it.copy(statusMessage = "Đã đặt lại nền mặc định") }
                        writeTextResponse(s, 200, "OK", "application/json; charset=utf-8", """{"ok":true,"msg":"Đã đặt lại nền mặc định"}""")
                    }

                    method == "POST" && path == "/upload" -> {
                        handleUpload(s, input, headers)
                    }

                    else -> {
                        writeTextResponse(s, 404, "Not Found", "text/plain; charset=utf-8", "Not found")
                    }
                }
            } catch (_: SocketTimeoutException) {
                // Bỏ qua kết nối rỗi
            } catch (e: Exception) {
                runCatching {
                    writeTextResponse(s, 500, "Error", "application/json; charset=utf-8", """{"ok":false,"msg":"${escapeJson(e.message ?: "Lỗi server")}"}""")
                }
            }
        }
    }

    private suspend fun handleUpload(
        socket: Socket,
        input: BufferedInputStream,
        headers: Map<String, String>,
    ) {
        val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
        if (contentLength <= 0L) {
            writeTextResponse(socket, 400, "Bad Request", "application/json; charset=utf-8", """{"ok":false,"msg":"Thiếu dữ liệu ảnh"}""")
            return
        }
        if (contentLength > MAX_UPLOAD_BYTES) {
            writeTextResponse(
                socket,
                413,
                "Payload Too Large",
                "application/json; charset=utf-8",
                """{"ok":false,"msg":"Ảnh vượt quá giới hạn 5 MB"}""",
            )
            return
        }

        val body = readExactBytes(input, contentLength.toInt(), MAX_UPLOAD_BYTES)
        if (body == null) {
            writeTextResponse(socket, 400, "Bad Request", "application/json; charset=utf-8", """{"ok":false,"msg":"Đọc dữ liệu thất bại"}""")
            return
        }

        val contentType = headers["content-type"].orEmpty()
        val imageBytes = if (contentType.contains("multipart/form-data", ignoreCase = true)) {
            extractMultipartFile(body, contentType)
        } else {
            body
        }

        if (imageBytes == null || !isSupportedImageMagic(imageBytes)) {
            writeTextResponse(
                socket,
                415,
                "Unsupported Media Type",
                "application/json; charset=utf-8",
                """{"ok":false,"msg":"Chỉ hỗ trợ ảnh JPG, PNG hoặc WEBP"}""",
            )
            return
        }

        val saved = saveOptimizedWallpaper(imageBytes)
        if (saved == null) {
            writeTextResponse(
                socket,
                422,
                "Unprocessable Entity",
                "application/json; charset=utf-8",
                """{"ok":false,"msg":"Không giải mã được ảnh"}""",
            )
            return
        }

        onWallpaperSaved(saved.absolutePath)
        _state.update { it.copy(statusMessage = "Đã lưu ảnh mới (${saved.length() / 1024} KB)") }
        writeTextResponse(
            socket,
            200,
            "OK",
            "application/json; charset=utf-8",
            """{"ok":true,"msg":"Đã cập nhật ảnh nền mặt đồng hồ!"}""",
        )
    }

    private fun saveOptimizedWallpaper(rawBytes: ByteArray): File? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (bounds.outWidth / (sample * 2) >= TARGET_MAX_PX &&
                bounds.outHeight / (sample * 2) >= TARGET_MAX_PX
            ) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts) ?: return null

            val dir = wallpaperDir(context).apply { mkdirs() }
            val outFile = File(dir, "bg_${System.currentTimeMillis()}.jpg")
            FileOutputStream(outFile).use { fos ->
                decoded.compress(Bitmap.CompressFormat.JPEG, 84, fos)
            }
            decoded.recycle()

            // Dọn toàn bộ ảnh cũ, chỉ giữ duy nhất ảnh nền mới nhất
            dir.listFiles()?.forEach { file ->
                if (file.absolutePath != outFile.absolutePath) {
                    runCatching { file.delete() }
                }
            }
            outFile
        }.getOrNull()
    }

    private fun extractMultipartFile(body: ByteArray, contentType: String): ByteArray? {
        val boundaryToken = contentType.substringAfter("boundary=", "").trim().trim('"')
        if (boundaryToken.isEmpty()) return null
        val boundary = "--$boundaryToken".toByteArray(Charsets.ISO_8859_1)
        val headerEndMarker = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)

        var pos = indexOfBytes(body, boundary, 0)
        while (pos >= 0) {
            val partStart = pos + boundary.size
            if (partStart + 2 <= body.size && body[partStart] == '-'.code.toByte() && body[partStart + 1] == '-'.code.toByte()) {
                break
            }
            val headersStart = if (partStart + 2 <= body.size && body[partStart] == '\r'.code.toByte()) partStart + 2 else partStart
            val headersEnd = indexOfBytes(body, headerEndMarker, headersStart)
            if (headersEnd < 0) break

            val partHeaders = String(body, headersStart, headersEnd - headersStart, Charsets.UTF_8)
            val dataStart = headersEnd + headerEndMarker.size
            val nextBoundary = indexOfBytes(body, boundary, dataStart)
            if (nextBoundary < 0) break

            // Trim CRLF ngay trước boundary kế tiếp
            val dataEnd = if (nextBoundary >= 2 &&
                body[nextBoundary - 2] == '\r'.code.toByte() &&
                body[nextBoundary - 1] == '\n'.code.toByte()
            ) {
                nextBoundary - 2
            } else {
                nextBoundary
            }

            if (partHeaders.contains("filename=", ignoreCase = true) && dataEnd > dataStart) {
                return body.copyOfRange(dataStart, dataEnd)
            }
            pos = nextBoundary
        }
        return null
    }

    private fun isSupportedImageMagic(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        // JPEG: FF D8 FF
        if ((bytes[0].toInt() and 0xFF) == 0xFF &&
            (bytes[1].toInt() and 0xFF) == 0xD8 &&
            (bytes[2].toInt() and 0xFF) == 0xFF
        ) {
            return true
        }
        // PNG: 89 50 4E 47
        if ((bytes[0].toInt() and 0xFF) == 0x89 &&
            bytes[1].toInt() == 0x50 &&
            bytes[2].toInt() == 0x4E &&
            bytes[3].toInt() == 0x47
        ) {
            return true
        }
        // WEBP: "RIFF"...."WEBP"
        if (bytes[0].toInt() == 'R'.code && bytes[1].toInt() == 'I'.code &&
            bytes[2].toInt() == 'F'.code && bytes[3].toInt() == 'F'.code &&
            bytes[8].toInt() == 'W'.code && bytes[9].toInt() == 'E'.code &&
            bytes[10].toInt() == 'B'.code && bytes[11].toInt() == 'P'.code
        ) {
            return true
        }
        return false
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, start: Int): Int {
        outer@ for (i in start..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        var b = input.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
            if (out.size() > 8192) break
            b = input.read()
        }
        return out.toString(Charsets.ISO_8859_1.name())
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int, maxLen: Int): ByteArray? {
        if (length > maxLen) return null
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read == -1) return null
            offset += read
        }
        return buffer
    }

    private fun writeTextResponse(
        socket: Socket,
        code: Int,
        reason: String,
        contentType: String,
        body: String,
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        socket.getOutputStream().apply {
            write(header)
            write(bytes)
            flush()
        }
    }

    private fun escapeJson(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")

    companion object {
        const val PREFERRED_PORT = 8080
        const val MAX_UPLOAD_BYTES = 5 * 1024 * 1024 // 5 MB
        const val IDLE_TIMEOUT_SECONDS = 180 // Tự tắt sau 3 phút
        private const val CLIENT_TIMEOUT_MS = 10_000
        private const val TARGET_MAX_PX = 600

        private fun wallpaperDir(context: Context): File = File(context.filesDir, "watchface_bg")

        fun clearAllWallpapers(context: Context) {
            wallpaperDir(context).listFiles()?.forEach { file ->
                runCatching { file.delete() }
            }
        }

        fun findLocalIpv4Address(context: Context): String? {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val linkProps = cm?.activeNetwork?.let { cm.getLinkProperties(it) }
            val activeIp = linkProps?.linkAddresses
                ?.mapNotNull { it.address as? Inet4Address }
                ?.firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                ?.hostAddress
            if (!activeIp.isNullOrBlank()) return activeIp

            return runCatching {
                NetworkInterface.getNetworkInterfaces().toList()
                    .asSequence()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { it.inetAddresses.toList().asSequence() }
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                    ?.hostAddress
            }.getOrNull()
        }

        private val UPLOAD_PAGE_HTML = """
            <!doctype html>
            <html lang="vi">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover" />
              <title>ANCS Watch Wallpaper</title>
              <style>
                * { box-sizing: border-box; font-family: -apple-system, BlinkMacSystemFont, sans-serif; }
                body {
                  margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center;
                  padding: 20px; color: #f5f7ff;
                  background: radial-gradient(circle at 20% 10%, #244070 0%, #0b1020 55%, #000 100%);
                }
                .glass {
                  width: 100%; max-width: 380px; padding: 24px; border-radius: 28px;
                  background: linear-gradient(155deg, rgba(255,255,255,0.16), rgba(255,255,255,0.05));
                  border: 1px solid rgba(255,255,255,0.28);
                  box-shadow: inset 0 1px 0 rgba(255,255,255,0.35), 0 20px 50px rgba(0,0,0,0.45);
                  backdrop-filter: blur(22px); -webkit-backdrop-filter: blur(22px);
                }
                h1 { margin: 0 0 6px; font-size: 20px; }
                p { margin: 0 0 18px; font-size: 13px; color: rgba(245,247,255,0.75); }
                input[type=file] {
                  width: 100%; padding: 12px; border-radius: 16px; margin-bottom: 14px;
                  background: rgba(255,255,255,0.08); color: #fff; border: 1px dashed rgba(255,255,255,0.3);
                }
                button {
                  width: 100%; padding: 13px; border-radius: 16px; border: 0; font-weight: 600;
                  font-size: 15px; cursor: pointer; margin-bottom: 10px;
                }
                .primary { background: linear-gradient(135deg, #8ab4f8, #5c9df5); color: #051630; }
                .secondary { background: rgba(255,255,255,0.12); color: #fff; }
                #msg { margin-top: 8px; font-size: 13px; min-height: 18px; text-align: center; }
              </style>
            </head>
            <body>
              <div class="glass">
                <h1>ANCS Liquid Glass</h1>
                <p>Chọn ảnh JPG / PNG / WEBP (tối đa 5 MB) để đặt làm nền mặt đồng hồ.</p>
                <form id="f">
                  <input id="file" type="file" accept="image/jpeg,image/png,image/webp" required />
                  <button class="primary" type="submit">Tải lên đồng hồ</button>
                </form>
                <button class="secondary" id="reset" type="button">Đặt lại nền mặc định</button>
                <div id="msg"></div>
              </div>
              <script>
                const msg = document.getElementById('msg');
                document.getElementById('f').addEventListener('submit', async (e) => {
                  e.preventDefault();
                  const file = document.getElementById('file').files[0];
                  if (!file) return;
                  if (file.size > 5 * 1024 * 1024) { msg.textContent = 'Ảnh vượt quá 5 MB!'; return; }
                  msg.textContent = 'Đang gửi lên đồng hồ...';
                  const fd = new FormData();
                  fd.append('file', file);
                  try {
                    const r = await fetch('/upload', { method: 'POST', body: fd });
                    const j = await r.json();
                    msg.textContent = j.msg || (j.ok ? 'Thành công!' : 'Thất bại');
                  } catch { msg.textContent = 'Không kết nối được đồng hồ'; }
                });
                document.getElementById('reset').addEventListener('click', async () => {
                  try {
                    const r = await fetch('/reset', { method: 'POST' });
                    const j = await r.json();
                    msg.textContent = j.msg || 'Đã đặt lại';
                  } catch { msg.textContent = 'Lỗi kết nối'; }
                });
              </script>
            </body>
            </html>
        """.trimIndent()
    }
}
