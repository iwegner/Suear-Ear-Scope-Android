package com.suearscope.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

interface StreamListener {
    fun onFrame(bitmap: Bitmap)
    fun onStatus(message: String)
    fun onConnectionLost()
}

/**
 * Speaks the Suear "smart" earwax-cleaner camera family's UDP protocol on
 * a background thread and hands decoded frames back to [listener] on the
 * main thread. This never talks to anything except the device's own fixed
 * local IP - no external servers, no analytics.
 *
 * Protocol reverse-engineered by Sean Pesce (GPL-2.0):
 * https://github.com/SeanPesce/Suear-Web-Viewer
 *
 * IMPORTANT: the device's Wi-Fi has no internet access. To make sure this
 * app's sockets actually go out over that network - rather than whatever
 * Android's default route happens to be, e.g. mobile data - every socket
 * is explicitly bound to the phone's Wi-Fi-assigned local IP address,
 * found by walking NetworkInterface directly.
 *
 * ALSO IMPORTANT: which local port the device pushes video chunks to is
 * apparently hardcoded per firmware build, not negotiated in the
 * protocol - some X6-family units use 22785, others 22789 (see
 * https://github.com/SeanPesce/Suear-Web-Viewer/issues/9). Rather than
 * guess, this listens on both simultaneously and just uses whichever one
 * actually receives data.
 */
class SuearStreamClient(
    private val listener: StreamListener,
    private val zoom: () -> Float,
    private val autoRotate: () -> Boolean,
    private val invertRotation: () -> Boolean,
) : Thread("suear-udp") {

    companion object {
        private const val DEVICE_IP = "192.168.1.1"
        private const val COMMAND_PORT = 10005
        private const val STREAM_INIT_PORT = 10006
        private val STREAM_RECV_PORTS = listOf(22785, 22789)
        private const val FRAME_CHUNK_SZ = 1456
        private const val UDP_READ_SZ = 8192

        private const val COMMAND_TIMEOUT_MS = 400
        private const val COMMAND_RETRIES = 3
        private const val OPEN_VIDEO_RETRY_MS = 500
        private const val QUEUE_POLL_MS = 25L
        private const val CONNECTION_LOST_AFTER_MS = 120_000L

        /** Interface name prefixes Android commonly uses for Wi-Fi. Tried
         * in order; if none match, falls back to any non-loopback
         * interface with a private-range IPv4 address. */
        private val WIFI_INTERFACE_PREFIXES = listOf("wlan", "swlan")
    }

    @Volatile private var running = true
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeSockets = mutableListOf<DatagramSocket>()

    /** Signals the loop to stop and closes sockets on its next check. */
    fun stopClient() {
        running = false
        synchronized(activeSockets) {
            activeSockets.forEach { try { it.close() } catch (_: Exception) {} }
            activeSockets.clear()
        }
    }

    /** A datagram received on one of the (possibly several) stream-recv
     * sockets, tagged with which port it came in on for diagnostics. */
    private class ReceivedPacket(val data: ByteArray, val length: Int, val port: Int)

    /** Accumulates chunks for a single frame, keyed by a corrected index
     * that undoes the 8-bit wraparound of the wire chunk index. */
    private class FrameAccumulator(private val firstChunkIdx: Int) {
        private val chunks = HashMap<Int, ByteArray>()
        private var totalChunks = 0

        fun addChunk(rawIdx: Int, data: ByteArray, finalMarker: Int) {
            var idx = rawIdx
            if (idx < firstChunkIdx) idx += 256
            chunks[idx - firstChunkIdx] = data
            if (finalMarker != 0) totalChunks = finalMarker
        }

        fun isComplete(): Boolean =
            totalChunks > 0 && (0 until totalChunks).all { chunks.containsKey(it) }

        fun assembledBytes(): ByteArray {
            val out = ByteArrayOutputStream()
            for (i in 0 until totalChunks) {
                out.write(chunks[i] ?: ByteArray(0))
            }
            return out.toByteArray()
        }
    }

    private fun isPrivateRange(addr: Inet4Address): Boolean {
        val b = addr.address
        val first = b[0].toInt() and 0xFF
        val second = b[1].toInt() and 0xFF
        return first == 10 ||
            (first == 172 && second in 16..31) ||
            (first == 192 && second == 168)
    }

    /** Finds the local IPv4 address assigned on the phone's Wi-Fi
     * interface by walking every network interface directly, rather than
     * relying on Android's higher-level (and, on some custom Android
     * builds, sometimes unreliable) multi-network APIs. */
    private fun findWifiLocalAddress(): Inet4Address? {
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList()
        } catch (_: Exception) {
            null
        } ?: return null

        val candidates = interfaces.filter { iface ->
            try {
                iface.isUp && !iface.isLoopback
            } catch (_: Exception) {
                false
            }
        }

        for (prefix in WIFI_INTERFACE_PREFIXES) {
            for (iface in candidates) {
                if (!iface.name.startsWith(prefix, ignoreCase = true)) continue
                val addr = iface.inetAddresses?.toList()
                    ?.filterIsInstance<Inet4Address>()
                    ?.firstOrNull()
                if (addr != null) return addr
            }
        }

        // Fall back to any non-loopback interface with a private-range
        // IPv4 address, in case the OEM names the Wi-Fi interface
        // something unexpected.
        for (iface in candidates) {
            val addr = iface.inetAddresses?.toList()
                ?.filterIsInstance<Inet4Address>()
                ?.firstOrNull { isPrivateRange(it) }
            if (addr != null) return addr
        }
        return null
    }

    override fun run() {
        post { listener.onStatus("Connecting…") }

        val localAddr = findWifiLocalAddress()
        if (localAddr == null) {
            post {
                listener.onStatus(
                    "Couldn't find a Wi-Fi IP address. Make sure you're joined to the device's Wi-Fi, then tap Reconnect."
                )
            }
            return
        }

        val deviceAddr: InetAddress
        try {
            deviceAddr = InetAddress.getByName(DEVICE_IP)
        } catch (e: Exception) {
            post { listener.onStatus("Could not resolve device address: ${e.message}") }
            return
        }

        /** Creates a UDP socket bound to the phone's Wi-Fi local address,
         * on an ephemeral port unless [port] is given. Tracked so
         * stopClient() can force-close everything immediately. */
        fun newBoundSocket(port: Int = 0): DatagramSocket {
            val sock = DatagramSocket(null)
            sock.reuseAddress = true
            sock.bind(InetSocketAddress(localAddr, port))
            synchronized(activeSockets) { activeSockets.add(sock) }
            return sock
        }

        var cmdId = 0
        fun nextId(): Int {
            cmdId = (cmdId + 1) and 0xFFFF
            return cmdId
        }

        /** Sends a header-only request and waits for a matching response,
         * retrying on timeout. Returns the response header plus payload,
         * or null if every retry timed out. */
        fun sendCommand(
            sock: DatagramSocket,
            type: Int,
            port: Int,
            timeoutMs: Int,
            retries: Int,
        ): Pair<SuearProtocol.ResponseHeader, ByteArray>? {
            val respBuf = ByteArray(4096)
            repeat(retries) {
                if (!running) return null
                try {
                    val req = SuearProtocol.buildRequest(nextId(), type)
                    sock.send(DatagramPacket(req, req.size, deviceAddr, port))
                    sock.soTimeout = timeoutMs
                    val packet = DatagramPacket(respBuf, respBuf.size)
                    sock.receive(packet)
                    if (packet.length >= SuearProtocol.HEADER_SIZE) {
                        val header = SuearProtocol.ResponseHeader(respBuf)
                        if (header.magic == SuearProtocol.MAGIC) {
                            val payload = if (header.length > 0 &&
                                packet.length >= SuearProtocol.HEADER_SIZE + header.length
                            ) {
                                respBuf.copyOfRange(
                                    SuearProtocol.HEADER_SIZE,
                                    SuearProtocol.HEADER_SIZE + header.length
                                )
                            } else ByteArray(0)
                            return header to payload
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    // fall through to next retry
                } catch (_: Exception) {
                    // fall through to next retry
                }
            }
            return null
        }

        // Step 1 (best-effort, not required to proceed): fetch device info
        // purely to show a friendlier connecting message.
        val commandSocket = newBoundSocket()
        val deviceInfoResult = sendCommand(
            commandSocket, SuearProtocol.TYPE_GET_DEVICE_INFO, COMMAND_PORT,
            COMMAND_TIMEOUT_MS, COMMAND_RETRIES
        )
        if (deviceInfoResult != null && deviceInfoResult.second.size >= 128) {
            try {
                val info = SuearProtocol.DeviceInfo(deviceInfoResult.second)
                post {
                    listener.onStatus(
                        "Connecting to ${info.vendor} ${info.model} (battery ${info.batteryPercent}%)…"
                    )
                }
            } catch (_: Exception) {
                // Non-fatal - just skip the friendlier message.
            }
        }
        commandSocket.close()

        // Step 2: OpenVideo, retried until it succeeds or the client is
        // stopped. Uses its own short-lived socket, matching the reference
        // client's behavior.
        var videoOpened = false
        while (running && !videoOpened) {
            val initSocket = newBoundSocket()
            val result = sendCommand(
                initSocket, SuearProtocol.TYPE_OPEN_VIDEO, STREAM_INIT_PORT,
                OPEN_VIDEO_RETRY_MS, 1
            )
            initSocket.close()
            if (result != null && result.first.errCode == 0) {
                videoOpened = true
            } else {
                post { listener.onStatus("Reconnecting…") }
            }
        }
        if (!running) return

        // Step 3: open a socket on every port the device might push
        // stream chunks to (this varies by firmware build - see the
        // class doc above), and merge whatever arrives into one queue.
        // A pump thread per port just reads raw datagrams as fast as
        // possible; all the actual protocol/frame logic stays on this
        // thread, reading from the shared queue.
        val packetQueue = LinkedBlockingQueue<ReceivedPacket>()
        val pumpThreads = mutableListOf<Thread>()
        for (port in STREAM_RECV_PORTS) {
            val sock = try {
                newBoundSocket(port)
            } catch (e: Exception) {
                post { listener.onStatus("Could not bind port $port: ${e.message}") }
                continue
            }
            val pump = Thread({
                val buf = ByteArray(UDP_READ_SZ)
                while (running) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        packetQueue.offer(
                            ReceivedPacket(packet.data.copyOfRange(0, packet.length), packet.length, port)
                        )
                    } catch (_: Exception) {
                        // Socket closed (stopClient) or genuine error - exit either way.
                        break
                    }
                }
            }, "suear-udp-recv-$port")
            pump.start()
            pumpThreads.add(pump)
        }
        if (pumpThreads.isEmpty()) {
            post { listener.onStatus("Could not open any stream socket.") }
            return
        }

        post { listener.onStatus("Live") }

        var currentFrameNum: Int? = null
        var currentFrame: FrameAccumulator? = null
        var lastMsgAt = System.currentTimeMillis()
        var activePort: Int? = null

        while (running) {
            val received = try {
                packetQueue.poll(QUEUE_POLL_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                null
            }

            if (received == null) {
                if (System.currentTimeMillis() - lastMsgAt > CONNECTION_LOST_AFTER_MS) {
                    post { listener.onConnectionLost() }
                    running = false
                }
                continue
            }

            lastMsgAt = System.currentTimeMillis()
            if (activePort == null) {
                activePort = received.port
            } else if (received.port != activePort) {
                // Data showed up on a port we're not treating as active
                // (shouldn't normally happen - the device uses one port
                // consistently) - ignore it rather than interleave two
                // unrelated frame streams.
                continue
            }

            try {
                var offset = 0
                val recvBuf = received.data
                while (offset + SuearProtocol.STREAM_CHUNK_HEADER_SIZE <= received.length) {
                    val header = SuearProtocol.StreamChunkHeader(recvBuf, offset)
                    offset += SuearProtocol.STREAM_CHUNK_HEADER_SIZE
                    val remaining = received.length - offset
                    if (remaining <= 0) break
                    val chunkLen = minOf(FRAME_CHUNK_SZ, remaining)
                    val chunkData = recvBuf.copyOfRange(offset, offset + chunkLen)
                    offset += chunkLen

                    if (currentFrameNum == null || header.nFrame != currentFrameNum) {
                        currentFrameNum = header.nFrame
                        currentFrame = FrameAccumulator(header.nChunk)
                    }
                    currentFrame?.addChunk(header.nChunk, chunkData, header.totalChunks)

                    if (currentFrame?.isComplete() == true) {
                        val jpeg = currentFrame!!.assembledBytes()
                        val frameNum = currentFrameNum
                        currentFrame = null
                        currentFrameNum = null
                        try {
                            var bmp: Bitmap? = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                            if (bmp != null) {
                                val z = zoom()
                                // EXPERIMENTAL auto-rotate (user-toggleable) -
                                // see rollDegrees() doc comment in
                                // SuearProtocol.kt. Uses the roll reading from
                                // this frame's last chunk. When disabled, the
                                // frame is shown unrotated (zoom still applies).
                                // The invert flag flips the rotation direction,
                                // which the unvalidated sign calibration in
                                // rollDegrees() may get wrong on some units.
                                val rollDeg = if (autoRotate()) {
                                    val deg = SuearProtocol.rollDegrees(header.roll).toFloat()
                                    if (invertRotation()) -deg else deg
                                } else {
                                    0f
                                }
                                if (rollDeg != 0f || z != 1.0f) {
                                    val cx = bmp.width / 2f
                                    val cy = bmp.height / 2f
                                    val matrix = Matrix().apply {
                                        postRotate(rollDeg, cx, cy)
                                        postScale(z, z, cx, cy)
                                    }
                                    bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
                                }
                                val finalBmp = bmp
                                post {
                                    listener.onFrame(finalBmp)
                                    listener.onStatus("Live · frame $frameNum")
                                }
                            }
                        } catch (e: Exception) {
                            post { listener.onStatus("Frame decode error: ${e.message}") }
                        }
                    }
                }
            } catch (e: Exception) {
                post { listener.onStatus("Frame parse error: ${e.message}") }
            }
        }

        stopClient()
        pumpThreads.forEach { it.join(200) }
    }

    private fun post(action: () -> Unit) {
        mainHandler.post(action)
    }
}
