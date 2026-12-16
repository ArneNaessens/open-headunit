package com.andrerinas.openheadunit.tesla

import android.util.Base64
import com.andrerinas.openheadunit.secondscreen.StreamBacklog
import com.andrerinas.openheadunit.utils.AppLog
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A tiny HTTP + WebSocket server for the Tesla browser. Plain HTTP serves the page and its
 * scripts from the app's assets; "/ws" upgrades to a WebSocket that carries the H.264 stream
 * (binary messages, one Annex-B access unit each) to the car and touch input (text) back.
 *
 * No dependencies on purpose: the app keeps minSdk 16, and this needs only sockets.
 */
class TeslaWebServer(
    private val port: Int,
    private val assets: (String) -> ByteArray?,
    private val onClientJoined: (Client) -> Unit,
    private val onText: (String) -> Unit,
) {
    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_QUEUED_UNITS = 90
        private const val MAX_QUEUED_BYTES = 4 * 1024 * 1024
        private const val MAX_HEADER_BYTES = 16 * 1024
    }

    @Volatile private var server: ServerSocket? = null
    private val clients = CopyOnWriteArrayList<Client>()

    val clientCount: Int get() = clients.size

    fun start() {
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(port))
        server = socket
        Thread({ acceptLoop(socket) }, "TeslaBridge:Accept").apply { isDaemon = true }.start()
        AppLog.i("TeslaBridge: listening on port $port")
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        server = null
        for (c in clients) c.close()
        clients.clear()
    }

    fun broadcastVideo(chunk: StreamBacklog.Chunk): Boolean {
        var overflowed = false
        for (c in clients) if (c.offerVideo(chunk)) overflowed = true
        return overflowed
    }

    fun broadcastText(text: String) {
        for (c in clients) c.sendText(text)
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val s = try { socket.accept() } catch (e: Exception) {
                if (!socket.isClosed) AppLog.w("TeslaBridge: accept failed: ${e.message}")
                continue
            }
            Thread({ handle(s) }, "TeslaBridge:Conn").apply { isDaemon = true }.start()
        }
    }

    private fun handle(s: Socket) {
        try {
            s.tcpNoDelay = true
            s.soTimeout = 10_000
            val input = BufferedInputStream(s.getInputStream())
            val header = readHeader(input) ?: run { s.close(); return }
            val lines = header.split("\r\n")
            val requestLine = lines.firstOrNull()?.split(" ") ?: run { s.close(); return }
            if (requestLine.size < 2) { s.close(); return }
            val path = requestLine[1].substringBefore('?')
            val headers = lines.drop(1).mapNotNull {
                val i = it.indexOf(':')
                if (i <= 0) null else it.substring(0, i).trim().lowercase() to it.substring(i + 1).trim()
            }.toMap()

            val out = s.getOutputStream()
            if (path == "/ws" && headers["upgrade"]?.lowercase() == "websocket") {
                val key = headers["sec-websocket-key"] ?: run { s.close(); return }
                val accept = Base64.encodeToString(
                    MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).toByteArray(Charsets.US_ASCII)),
                    Base64.NO_WRAP,
                )
                out.write((
                    "HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII))
                out.flush()
                s.soTimeout = 0
                val client = Client(s, input, out)
                clients.add(client)
                AppLog.i("TeslaBridge: browser connected from ${s.remoteSocketAddress} (${clients.size} connected)")
                client.start()
                onClientJoined(client)
                return
            }
            serveFile(out, path)
            s.close()
        } catch (e: Exception) {
            AppLog.i("TeslaBridge: connection ended: ${e.message}")
            try { s.close() } catch (_: Exception) {}
        }
    }

    private fun serveFile(out: OutputStream, rawPath: String) {
        val path = if (rawPath == "/" || rawPath.isEmpty()) "/index.html" else rawPath
        // Only plain names from our own asset folder; no traversal.
        val name = path.trimStart('/')
        val body = when {
            name == "ip" -> (TeslaBridge.addressReport() + "\n").toByteArray()
            name.matches(Regex("[A-Za-z0-9_.-]+")) -> assets(name)
            else -> null
        }
        if (body == null) {
            val msg = "Not found".toByteArray()
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: ${msg.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(msg)
            out.flush()
            return
        }
        val type = when (name.substringAfterLast('.')) {
            "html" -> "text/html; charset=utf-8"
            "js" -> "application/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "ip" -> "text/plain; charset=utf-8"
            else -> "application/octet-stream"
        }
        out.write((
            "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                "Cache-Control: no-cache\r\nConnection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    private fun readHeader(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var matched = 0
        val end = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (buf.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            matched = if (b.toByte() == end[matched]) matched + 1 else if (b.toByte() == end[0]) 1 else 0
            if (matched == 4) return String(buf.toByteArray(), Charsets.ISO_8859_1)
        }
        return null
    }

    inner class Client(private val socket: Socket, private val input: InputStream, private val out: OutputStream) {
        private val lock = Object()
        private val backlog = StreamBacklog(MAX_QUEUED_UNITS, MAX_QUEUED_BYTES)
        private val texts = ArrayDeque<String>()
        @Volatile private var closed = false

        fun start() {
            Thread({ writeLoop() }, "TeslaBridge:Writer").apply { isDaemon = true }.start()
            Thread({ readLoop() }, "TeslaBridge:Reader").apply { isDaemon = true }.start()
        }

        /** Returns true when this client overflowed and needs a fresh keyframe. */
        fun offerVideo(chunk: StreamBacklog.Chunk): Boolean {
            val result = synchronized(lock) { backlog.offer(chunk).also { lock.notifyAll() } }
            return result == StreamBacklog.Offer.OVERFLOWED
        }

        fun sendText(text: String) {
            synchronized(lock) {
                texts.addLast(text)
                lock.notifyAll()
            }
        }

        private fun writeLoop() {
            try {
                while (!closed) {
                    var text: String? = null
                    var chunk: StreamBacklog.Chunk? = null
                    synchronized(lock) {
                        while (!closed && texts.isEmpty() && backlog.size == 0) lock.wait()
                        text = texts.removeFirstOrNull()
                        if (text == null) chunk = backlog.poll()
                    }
                    text?.let { writeFrame(0x1, it.toByteArray(Charsets.UTF_8)) }
                    chunk?.let { writeFrame(0x2, it.bytes) }
                }
            } catch (e: Exception) {
                if (!closed) AppLog.i("TeslaBridge: browser left: ${e.message}")
            } finally {
                close()
            }
        }

        private fun writeFrame(opcode: Int, payload: ByteArray) {
            val n = payload.size
            val head = ByteArrayOutputStream(10)
            head.write(0x80 or opcode)
            when {
                n < 126 -> head.write(n)
                n < 65536 -> { head.write(126); head.write(n ushr 8 and 0xff); head.write(n and 0xff) }
                else -> {
                    head.write(127)
                    for (i in 7 downTo 0) head.write(((n.toLong() ushr (8 * i)) and 0xff).toInt())
                }
            }
            synchronized(out) {
                out.write(head.toByteArray())
                out.write(payload)
                out.flush()
            }
        }

        private fun readLoop() {
            try {
                val text = ByteArrayOutputStream()
                while (!closed) {
                    val b0 = input.read(); if (b0 < 0) break
                    val b1 = input.read(); if (b1 < 0) break
                    val fin = b0 and 0x80 != 0
                    val opcode = b0 and 0x0f
                    val masked = b1 and 0x80 != 0
                    var len = (b1 and 0x7f).toLong()
                    if (len == 126L) len = ((readByte() shl 8) or readByte()).toLong()
                    else if (len == 127L) { len = 0; repeat(8) { len = (len shl 8) or readByte().toLong() } }
                    if (len > 1_000_000) break
                    val mask = if (masked) ByteArray(4) { readByte().toByte() } else null
                    val payload = ByteArray(len.toInt())
                    var read = 0
                    while (read < payload.size) {
                        val r = input.read(payload, read, payload.size - read)
                        if (r < 0) throw java.io.EOFException()
                        read += r
                    }
                    if (mask != null) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                    when (opcode) {
                        0x8 -> break // close
                        0x9 -> writeFrame(0xA, payload) // ping -> pong
                        0x1, 0x0 -> {
                            text.write(payload)
                            if (fin) {
                                val msg = String(text.toByteArray(), Charsets.UTF_8)
                                text.reset()
                                try { onText(msg) } catch (e: Exception) { AppLog.w("TeslaBridge: bad input '$msg': ${e.message}") }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (!closed) AppLog.i("TeslaBridge: browser read ended: ${e.message}")
            } finally {
                close()
            }
        }

        private fun readByte(): Int {
            val b = input.read()
            if (b < 0) throw java.io.EOFException()
            return b
        }

        fun close() {
            if (closed) return
            closed = true
            synchronized(lock) { lock.notifyAll() }
            try { socket.close() } catch (_: Exception) {}
            clients.remove(this)
            AppLog.i("TeslaBridge: browser disconnected (${clients.size} connected)")
        }
    }
}
