package desu.inugram.helpers.privatenet

import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.SSLSocket

/**
 * Minimal dependency-free WebSocket client (RFC 6455) for the aboOthmanGram
 * private network. The app ships no OkHttp, so this talks raw sockets:
 * HTTP upgrade handshake, masked client frames, fragmentation reassembly,
 * ping/pong and close. Text messages only, exactly what the server speaks.
 */
class PnWs(
    private val url: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onOpen()
        fun onMessage(text: String)
        fun onBinary(data: ByteArray) {}
        /** Called for every terminal close, expected or not. Exactly once. */
        fun onClosed(reason: String)
    }

    @Volatile internal var verifiedOfficialTls = false
        private set

    private val running = AtomicBoolean(false)
    private val closedNotified = AtomicBoolean(false)
    private var socket: Socket? = null
    private var out: BufferedOutputStream? = null
    private val sendQueue = LinkedBlockingQueue<ByteArray>()
    private var writer: Thread? = null
    private var reader: Thread? = null

    fun connect() {
        if (!running.compareAndSet(false, true)) return
        reader = Thread({ runSession() }, "pn-ws-reader").also { it.start() }
    }

    fun send(text: String) {
        if (!running.get()) return
        sendQueue.offer(frame(0x1, text.toByteArray(Charsets.UTF_8)))
    }

    fun sendBinary(data: ByteArray) {
        if (!running.get()) return
        if (sendQueue.size > 50) return   // never queue stale audio
        sendQueue.offer(frame(0x2, data))
    }

    fun close(code: Int = 1000, reason: String = "") {
        if (!running.compareAndSet(true, false)) return
        val payload = byteArrayOf((code shr 8).toByte(), code.toByte()) + reason.toByteArray(Charsets.UTF_8)
        try { out?.write(frame(0x8, payload)); out?.flush() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        notifyClosed("closed by client")
    }

    private fun runSession() {
        try {
            val u = java.net.URI(url)
            val host = u.host ?: throw IllegalArgumentException("bad url")
            val tls = u.scheme.equals("wss", ignoreCase = true)
            val port = if (u.port > 0) u.port else if (tls) 443 else 80
            val path = if (u.rawPath.isNullOrEmpty()) "/" else u.rawPath

            val raw = if (tls) {
                SSLSocketFactory.getDefault().createSocket(host, port)
            } else {
                Socket(host, port)
            }
            socket = raw
            if (tls && url == PnClient.DEFAULT_SERVER_URL) {
                val secure = raw as SSLSocket
                secure.sslParameters = secure.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                secure.startHandshake()
                verifiedOfficialTls = true
            }
            raw.tcpNoDelay = true
            val inp = BufferedInputStream(raw.getInputStream())
            out = BufferedOutputStream(raw.getOutputStream())

            // ---- handshake ----
            val key = ByteArray(16).also { SecureRandom().nextBytes(it) }
                .let { Base64.encodeToString(it, Base64.NO_WRAP) }
            val req = buildString {
                append("GET ").append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(host).append(':').append(port).append("\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: ").append(key).append("\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                append("\r\n")
            }
            out!!.write(req.toByteArray(Charsets.US_ASCII))
            out!!.flush()

            val statusLine = readHttpLine(inp)
            if (!statusLine.contains(" 101")) throw IllegalStateException("upgrade refused: $statusLine")
            var acceptOk = false
            while (true) {
                val line = readHttpLine(inp)
                if (line.isEmpty()) break
                if (line.startsWith("Sec-WebSocket-Accept:", ignoreCase = true)) {
                    val expect = Base64.encodeToString(
                        MessageDigest.getInstance("SHA-1")
                            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII)),
                        Base64.NO_WRAP,
                    )
                    acceptOk = line.substringAfter(':').trim() == expect
                }
            }
            if (!acceptOk) throw IllegalStateException("bad accept hash")

            writer = Thread({ writeLoop() }, "pn-ws-writer").also { it.start() }
            listener.onOpen()
            readLoop(inp)
            notifyClosed("connection closed")
        } catch (e: Exception) {
            notifyClosed(e.message ?: "error")
        } finally {
            verifiedOfficialTls = false
            running.set(false)
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    private fun writeLoop() {
        try {
            while (running.get()) {
                val f = sendQueue.take()
                synchronized(out ?: return) {
                    out?.write(f)
                    out?.flush()
                }
            }
        } catch (_: InterruptedException) {
        } catch (_: Exception) {
            notifyClosed("write failed")
        }
    }

    private fun readLoop(inp: BufferedInputStream) {
        val msg = StringBuilder()
        while (running.get()) {
            val b0 = inp.read()
            if (b0 < 0) break
            val b1 = inp.read()
            if (b1 < 0) break
            val fin = b0 and 0x80 != 0
            val opcode = b0 and 0x0F
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) len = (inp.read() shl 8 or inp.read()).toLong()
            else if (len == 127L) {
                len = 0
                for (i in 0 until 8) len = (len shl 8) or inp.read().toLong()
            }
            if (len > 1_000_000) throw IllegalStateException("frame too large")
            val payload = ByteArray(len.toInt()).also { buf ->
                var off = 0
                while (off < buf.size) {
                    val n = inp.read(buf, off, buf.size - off)
                    if (n < 0) throw IllegalStateException("eof in frame")
                    off += n
                }
            }
            when (opcode) {
                0x0, 0x1 -> { // continuation / text
                    msg.append(String(payload, Charsets.UTF_8))
                    if (fin) {
                        listener.onMessage(msg.toString())
                        msg.setLength(0)
                    }
                }
                0x2 -> { listener.onBinary(payload) }
                0x8 -> { // close
                    try {
                        out?.write(frame(0x8, payload))
                        out?.flush()
                    } catch (_: Exception) {}
                    return
                }
                0x9 -> { // ping -> pong
                    synchronized(out ?: return) {
                        out?.write(frame(0xA, payload))
                        out?.flush()
                    }
                }
                0xA -> { /* pong: ignore */ }
            }
        }
    }

    private fun notifyClosed(reason: String) {
        if (closedNotified.compareAndSet(false, true)) {
            try { listener.onClosed(reason) } catch (_: Exception) {}
        }
    }

    private fun frame(opcode: Int, payload: ByteArray): ByteArray {
        val mask = ByteArray(4).also { SecureRandom().nextBytes(it) }
        val header = ArrayList<Byte>(14)
        header.add((0x80 or opcode).toByte()) // FIN + opcode
        when {
            payload.size < 126 -> header.add((0x80 or payload.size).toByte())
            payload.size <= 0xFFFF -> {
                header.add((0x80 or 126).toByte())
                header.add((payload.size shr 8).toByte())
                header.add(payload.size.toByte())
            }
            else -> {
                header.add((0x80 or 127).toByte())
                for (i in 7 downTo 0) header.add((payload.size.toLong() shr (i * 8)).toByte())
            }
        }
        header.addAll(mask.toList())
        val out = ByteArray(header.size + payload.size)
        header.forEachIndexed { i, b -> out[i] = b }
        for (i in payload.indices) out[header.size + i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        return out
    }

    private fun readHttpLine(inp: BufferedInputStream): String {
        val sb = StringBuilder()
        var prev = -1
        while (true) {
            val c = inp.read()
            if (c < 0) break
            if (c == '\n'.code) {
                if (prev == '\r'.code) sb.deleteCharAt(sb.length - 1)
                break
            }
            sb.append(c.toChar())
            prev = c
        }
        return sb.toString()
    }
}
