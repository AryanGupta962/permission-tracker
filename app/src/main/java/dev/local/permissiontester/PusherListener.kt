package dev.local.permissiontester

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.security.SecureRandom
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

internal data class RelayConfig(val id: String, val key: String, val cluster: String)

internal object PusherListener {
    private val random = SecureRandom()

    suspend fun listen(
        config: RelayConfig,
        shouldContinue: () -> Boolean,
        onEvent: suspend (event: String, data: String) -> Unit
    ) {
        val host = "ws-${config.cluster}.pusher.com"
        val path = "/app/${config.key}?protocol=7&client=android&version=1.0&flash=false"
        while (currentCoroutineContext().isActive && shouldContinue()) {
            var socket: SSLSocket? = null
            try {
                socket = (SSLSocketFactory.getDefault().createSocket(host, 443) as SSLSocket).apply {
                    soTimeout = 50_000
                    startHandshake()
                }
                val out = socket.outputStream
                val wsKey = ByteArray(16).also { random.nextBytes(it) }.let {
                    android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)
                }
                val handshake = buildString {
                    append("GET $path HTTP/1.1\r\n")
                    append("Host: $host\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Key: $wsKey\r\n")
                    append("Sec-WebSocket-Version: 13\r\n\r\n")
                }
                out.write(handshake.toByteArray(Charsets.US_ASCII))
                out.flush()

                val input = DataInputStream(BufferedInputStream(socket.inputStream))
                val statusLine = readHttpHeaders(input)
                if (!statusLine.startsWith("HTTP/1.1 101")) {
                    throw IllegalStateException("WebSocket upgrade failed: $statusLine")
                }

                val subMsg = JSONObject()
                    .put("event", "pusher:subscribe")
                    .put("data", JSONObject().put("channel", "snapshot-${config.id}"))
                    .toString()
                sendTextFrame(out, subMsg)

                coroutineScope {
                    val pingJob = launch(Dispatchers.IO) {
                        while (isActive && shouldContinue()) {
                            delay(30_000L)
                            runCatching { sendTextFrame(out, """{"event":"pusher:ping","data":{}}""") }
                        }
                    }

                    try {
                        while (isActive && shouldContinue()) {
                            val frame = readFrame(input) ?: break
                            when (frame.first) {
                                0x8 -> break // close
                                0x9 -> sendControlFrame(out, 0xA, frame.second) // pong
                                0x1 -> {
                                    val text = frame.second.toString(Charsets.UTF_8)
                                    val json = runCatching { JSONObject(text) }.getOrNull() ?: continue
                                    val ev = json.optString("event")
                                    val data = json.optString("data")
                                    if (ev.isNotEmpty() && !ev.startsWith("pusher:") && !ev.startsWith("pusher_internal:")) {
                                        onEvent(ev, data)
                                    }
                                }
                            }
                        }
                    } finally {
                        pingJob.cancel()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Retry after short backoff.
            } finally {
                runCatching { socket?.close() }
            }
            if (currentCoroutineContext().isActive && shouldContinue()) {
                delay(5_000L)
            }
        }
    }

    private fun readHttpHeaders(input: DataInputStream): String {
        val sb = StringBuilder()
        var prev = 0
        var lineEnd = 0
        while (true) {
            val b = input.read()
            if (b < 0) break
            sb.append(b.toChar())
            if (sb.length > 8192) break
            if (b == '\n'.code && prev == '\r'.code) {
                if (lineEnd == sb.length - 2) break
                lineEnd = sb.length
            }
            prev = b
        }
        return sb.toString().lineSequence().firstOrNull().orEmpty()
    }

    private fun readFrame(input: DataInputStream): Pair<Int, ByteArray>? {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) return null
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            len = input.readUnsignedShort().toLong()
        } else if (len == 127L) {
            len = input.readLong()
        }
        if (len < 0 || len > 1_048_576L) return null
        val mask = if (masked) ByteArray(4).also { input.readFully(it) } else null
        val payload = ByteArray(len.toInt())
        input.readFully(payload)
        if (mask != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
        }
        return opcode to payload
    }

    @Synchronized
    private fun sendTextFrame(out: OutputStream, text: String) {
        sendControlFrame(out, 0x1, text.toByteArray(Charsets.UTF_8))
    }

    @Synchronized
    private fun sendControlFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        val mask = ByteArray(4).also { random.nextBytes(it) }
        val header = mutableListOf<Byte>()
        header += (0x80 or (opcode and 0x0F)).toByte()
        when {
            payload.size <= 125 -> header += (0x80 or payload.size).toByte()
            payload.size <= 65535 -> {
                header += (0x80 or 126).toByte()
                header += ((payload.size ushr 8) and 0xFF).toByte()
                header += (payload.size and 0xFF).toByte()
            }
            else -> {
                header += (0x80 or 127).toByte()
                val len = payload.size.toLong()
                for (shift in 56 downTo 0 step 8) {
                    header += ((len ushr shift) and 0xFF).toByte()
                }
            }
        }
        val frame = ByteArray(header.size + 4 + payload.size)
        for (i in header.indices) frame[i] = header[i]
        System.arraycopy(mask, 0, frame, header.size, 4)
        for (i in payload.indices) {
            frame[header.size + 4 + i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        out.write(frame)
        out.flush()
    }
}
