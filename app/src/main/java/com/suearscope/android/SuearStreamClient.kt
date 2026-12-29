package com.suearscope.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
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
import java.util.concurrent.atomic.AtomicInteger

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
    private val circleMode: () -> Boolean,
    private val rotationOffset: () -> Float,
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
        // Bounded receive queue: at most a few frames' worth of
        // datagrams. An unbounded queue let the backlog grow without
        // limit whenever per-frame transforms slowed the frame loop
        // (zoom on the user's tablet), and the stale backlog then
        // drained so slowly the stream looked permanently frozen.
        private const val QUEUE_CAPACITY = 200

        // Rotation: bytes 6..9 of each chunk header are a packed 3-axis
        // gravity sample (see SuearProtocol.StreamChunkHeader). Roll is
        // atan2(y, z): a continuous angle in degrees, so no 
        // counts-per-degree scale and no clamp are needed. Applied 
        // relative to the first valid sample after
        // the stream starts (the device's rest orientation varies with
        // how it is held). No smoothing - raw angle 1:1

        /** Interface name prefixes Android commonly uses for Wi-Fi. Tried
         * in order; if none match, falls back to any non-loopback
         * interface with a private-range IPv4 address. */
        private val WIFI_INTERFACE_PREFIXES = listOf("wlan", "swlan")
    }

    @Volatile private var running = true
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeSockets = mutableListOf<DatagramSocket>()

    // Rotation state - only touched from the stream thread inside run(),
    // so no synchronization needed. Reset per client instance, i.e. the
    // reference re-zeros on every reconnect.
    /** Last valid gravity sample; not every chunk may carry one. */
    private var gx = 0
    private var gy = 0
    private var gz = 0
    private var haveGravity = false
    /** Roll angle (deg) at stream start; the correction is applied
     * relative to this, since the device's rest orientation varies. */
    private var rollRef: Double? = null
    /** Last valid roll angle; held while the probe is near-vertical,
     * where roll is undefined. */
    private var lastRoll: Double? = null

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
        val packetQueue = LinkedBlockingQueue<ReceivedPacket>(QUEUE_CAPACITY)
        // Counts datagrams dropped because the queue was full; the frame
        // loop uses it to abandon partially assembled frames instead of
        // waiting forever for chunks that will never arrive.
        val drops = AtomicInteger()
        var lastDropCount = 0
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
                        // Bounded queue: if the frame loop is falling behind,
                        // drop this datagram rather than letting the backlog
                        // grow without bound.
                        if (!packetQueue.offer(
                                ReceivedPacket(packet.data.copyOfRange(0, packet.length), packet.length, port)
                            )) {
                            drops.incrementAndGet()
                        }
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
        // Display-size stabiliser: the size of the first frame decoded.
        // If the device changes its streaming resolution mid-session
        // (the chunk header even carries per-frame res_width/res_height,
        // which were previously ignored), every later frame is scaled
        // back to this size, so the fitCenter ImageView keeps showing
        // the image - and the circular view's circle - at one constant
        // size instead of it shrinking and growing. src= in the status
        // line still reports the size the device actually sent, so a
        // fluctuating src= here is the fingerprint of this case.
        var targetW = 0
        var targetH = 0

        while (running) {
            val received = try {
                packetQueue.poll(QUEUE_POLL_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                null
            }

            // If datagrams were dropped while we were behind, the frame
            // being assembled is missing chunks that will never arrive:
            // abandon it and wait for the next frame start instead of
            // stalling on it.
            val dropCount = drops.get()
            if (dropCount != lastDropCount) {
                lastDropCount = dropCount
                currentFrame = null
                currentFrameNum = null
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
                                val srcW = bmp.width
                                val srcH = bmp.height
                                // Keep the displayed size stable even if
                                // the device changes resolution
                                // mid-session: normalise every frame to
                                // the first frame's size (src= above and
                                // in the status line still shows the size
                                // the device actually sent).
                                if (targetW == 0) {
                                    targetW = srcW
                                    targetH = srcH
                                } else if (srcW != targetW || srcH != targetH) {
                                    val norm = Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
                                    bmp.recycle()
                                    bmp = norm
                                }
                                val z = zoom()
                                // Auto-rotate (user-toggleable), RELATIVE
                                // mode, RAW (no filtering): roll comes from
                                // the packed gravity vector in the chunk
                                // header via atan2(y, z) - a continuous
                                // angle in degrees, so the old
                                // counts-per-degree scale and clamp are
                                // gone. Applied relative to the first
                                // valid sample after stream start (the
                                // device's rest orientation varies between
                                // sessions), wrapped to the shortest
                                // +-180° path. Near-vertical probe: roll
                                // is undefined, hold the last valid angle.
                                // A manual rotation offset can be added
                                // on top (mount offsets / fine-tuning),
                                // and circular view masks the image to a
                                // stable circle. When auto-rotate is off,
                                // zoom/offset/circle still apply.
                                if (header.gravityValid) {
                                    gx = header.gx
                                    gy = header.gy
                                    gz = header.gz
                                    haveGravity = true
                                }
                                val rollVal: Double? =
                                    if (haveGravity && !SuearProtocol.rollIsUndefined(gx, gy, gz)) {
                                        val r = SuearProtocol.rollDegrees(gy, gz)
                                        lastRoll = r
                                        r
                                    } else {
                                        lastRoll // hold while undefined
                                    }
                                val rollDeg: Float
                                if (rollVal != null) {
                                    val ref = rollRef ?: rollVal.also { rollRef = it }
                                    // shortest-path wrap to (-180, 180]
                                    val delta = (((rollVal - ref) + 540.0) % 360.0) - 180.0
                                    // Compensating device roll needs the
                                    // opposite image rotation; invert
                                    // stays as a sign fallback.
                                    val corr = if (invertRotation()) delta else -delta
                                    rollDeg = if (autoRotate()) corr.toFloat() else 0f
                                } else {
                                    rollDeg = 0f
                                }
                                // Manual offset applies on top of the
                                // auto-rotation correction, so the image
                                // can be adjusted by hand even with
                                // auto-rotate off.
                                val totalDeg = rollDeg + rotationOffset()
                                val circle = circleMode()
                                if (totalDeg != 0f || z != 1.0f || circle) {
                                    // Zoom first, and deliberately NOT as a
                                    // matrix scale: on some OEM Android builds
                                    // matrix scaling stalls the stream above
                                    // ~2x or silently produces an unchanged
                                    // image (the user's tablet showed both).
                                    // Crop + scale is a plain, fast path.
                                    var work = bmp
                                    if (z != 1.0f) {
                                        val zoomed = applyZoom(work, z)
                                        work.recycle()
                                        work = zoomed
                                    }
                                    // Circular view BEFORE rotation: the
                                    // image is masked to the largest
                                    // inscribed circle first, then rotated.
                                    // A disc is rotation-invariant, so the
                                    // visible region stays exactly the same
                                    // at every angle. Masking after rotation
                                    // instead clipped the image's corners
                                    // against the circle at oblique angles -
                                    // the image visibly shrank and turned
                                    // square-black again on the tablet.
                                    if (circle) {
                                        val circled = circularize(work)
                                        work.recycle()
                                        work = circled
                                    }
                                    // Rotation: deliberately NOT a matrix -
                                    // this device's OEM graphics stack
                                    // misrenders the matrix path (the
                                    // circle came out at varying sizes
                                    // while the source stayed 480x480,
                                    // next to earlier matrix-scale stalls
                                    // and an ignored PorterDuff mode). A
                                    // pure-CPU pixel remap - plain int
                                    // array reads and float math, no Skia
                                    // involved - always produces exactly
                                    // the requested size, at every angle.
                                    if (totalDeg != 0f) {
                                        val rotated = rotateRemap(work, totalDeg)
                                        work.recycle()
                                        work = rotated
                                    }
                                    bmp = work
                                }
                                val finalBmp = bmp
                                post {
                                    listener.onFrame(finalBmp)
                                    listener.onStatus(
                                        // Self-report: shows exactly what
                                        // the client is applying per frame,
                                        // so a control that "does nothing"
                                        // can be traced to UI wiring vs.
                                        // rendering. q/d = receive-queue
                                        // depth / datagrams dropped (backlog
                                        // diagnostics), src = decoded frame
                                        // size as the device actually sent
                                        // it, out = the final bitmap size
                                        // handed to the view (after
                                        // normalisation and all transforms;
                                        // it must match src - if it ever
                                        // doesn't, a transform misfired).
                                        "Live · f%d · zoom=%.1fx · circle=%s · applied=%.1f° · roll=%s · g=(%d,%d,%d) · q%d/d%d · src=%dx%d · out=%dx%d".format(
                                            frameNum, z,
                                            if (circleMode()) "on" else "off",
                                            totalDeg,
                                            if (rollVal != null) "%.1f°".format(rollVal) else "n/a",
                                            gx, gy, gz,
                                            packetQueue.size, drops.get(), srcW, srcH,
                                            finalBmp.width, finalBmp.height
                                        )
                                    )
                                }
                            } else {
                                // decodeByteArray returned null: either the
                                // JPEG was malformed or memory was too tight.
                                // Say so instead of silently dropping the
                                // frame - this is what a stalled stream
                                // looks like from the inside.
                                post { listener.onStatus("Frame decode failed (%d bytes)".format(jpeg.size)) }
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

    /** Zoom without a matrix scale. z >= 1: crop the central region
     * (1/z of each side) and scale it back up to the full size - a
     * plain, fast magnification. z < 1: scale the whole image down and
     * center it on a full-size black canvas, because the ImageView
     * would otherwise rescale a smaller bitmap back up to fill the
     * view (net zoom of 1). */
    private fun applyZoom(src: Bitmap, z: Float): Bitmap {
        if (z >= 1.0f) {
            val cw = (src.width / z).toInt().coerceAtLeast(1)
            val ch = (src.height / z).toInt().coerceAtLeast(1)
            val left = (src.width - cw) / 2
            val top = (src.height - ch) / 2
            val region = Bitmap.createBitmap(src, left, top, cw, ch)
            val out = Bitmap.createScaledBitmap(region, src.width, src.height, true)
            region.recycle()
            return out
        }
        val nw = (src.width * z).toInt().coerceAtLeast(1)
        val nh = (src.height * z).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(src, nw, nh, true)
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(small, (src.width - nw) / 2f, (src.height - nh) / 2f, null)
        small.recycle()
        return out
    }

    /** Crops to the largest square that fits and clips everything
     * outside a circle of that square's side, so only the circular
     * region is ever drawn. Uses clipPath rather than a PorterDuff
     * xfermode: xfermode masking is silently ignored on some Android
     * builds - which is why circular view previously showed the
     * unchanged square image on the tablet - while clip paths are
     * core Skia and work everywhere. */
    private fun circularize(src: Bitmap): Bitmap {
        val side = minOf(src.width, src.height)
        val left = (src.width - side) / 2
        val top = (src.height - side) / 2
        val crop = Bitmap.createBitmap(src, left, top, side, side)
        val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.BLACK)
        val clip = Path().apply {
            addCircle(side / 2f, side / 2f, side / 2f, Path.Direction.CW)
        }
        canvas.clipPath(clip)
        canvas.drawBitmap(crop, 0f, 0f, null)
        crop.recycle()
        return out
    }

    // Reused across frames by rotateRemap: rotation runs on every
    // frame, and allocating two full-size int arrays each time would
    // churn the garbage collector on this low-end tablet for nothing.
    // Only the stream thread touches these.
    private var remapSrc: IntArray? = null
    private var remapDst: IntArray? = null

    /** Rotates without touching the graphics stack's matrix path: on
     * this device's OEM build that path misrenders (the circular view
     * came out at varying sizes while the source stayed 480x480, next
     * to earlier matrix-scale stalls and an ignored PorterDuff mode).
     * Pure-CPU remap instead - plain int array reads and float math,
     * no Skia involvement - so the output is always exactly the size
     * asked for, at every angle. Nearest-neighbour sampling keeps it
     * fast enough for live video; areas mapping outside the source are
     * black. Sampling direction matches Matrix.postRotate's convention
     * (y-down, positive angle = clockwise on screen). */
    private fun rotateRemap(src: Bitmap, deg: Float): Bitmap {
        val w = src.width
        val h = src.height
        val need = w * h
        var srcPixels = remapSrc
        if (srcPixels == null || srcPixels.size != need) {
            srcPixels = IntArray(need)
            remapSrc = srcPixels
        }
        var outPixels = remapDst
        if (outPixels == null || outPixels.size != need) {
            outPixels = IntArray(need)
            remapDst = outPixels
        }
        val rad = Math.toRadians(deg.toDouble())
        val cos = Math.cos(rad).toFloat()
        val sin = Math.sin(rad).toFloat()
        val cx = (w - 1) / 2f
        val cy = (h - 1) / 2f
        src.getPixels(srcPixels, 0, w, 0, 0, w, h)
        for (y in 0 until h) {
            val dy = y - cy
            val rowBase = y * w
            for (x in 0 until w) {
                val dx = x - cx
                // Inverse rotation: where output (x, y) samples from.
                val sx = cx + dx * cos + dy * sin
                val sy = cy - dx * sin + dy * cos
                outPixels[rowBase + x] = if (sx < 0f || sy < 0f || sx >= w || sy >= h) {
                    0 // black
                } else {
                    srcPixels[sy.toInt() * w + sx.toInt()]
                }
            }
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(outPixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun post(action: () -> Unit) {
        mainHandler.post(action)
    }
}
