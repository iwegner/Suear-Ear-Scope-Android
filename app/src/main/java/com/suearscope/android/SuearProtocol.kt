package com.suearscope.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.tan

/**
 * Wire format for the Suear "smart" earwax-cleaner camera family. This
 * device (sold under many rebrands - LEIPUT, BEBIRD, AIDELF, COSLUS,
 * and others - all built on the vendor's libWifiCamera.so) is a
 * DIFFERENT product from the natfire NE3/NE7 earpick, and speaks a
 * completely different protocol.
 *
 * Reverse-engineered by Sean Pesce: https://github.com/SeanPesce/Suear-Web-Viewer
 * (GPL-2.0). Ported to Kotlin from that project's suear_struct.py and
 * suear_mirror.py, matching its wire format exactly.
 */
object SuearProtocol {
    const val MAGIC = 0xffeeffee.toInt()

    const val TYPE_GET_DEVICE_INFO = 0x0001
    const val TYPE_GET_LICENSE = 0x0002
    const val TYPE_SET_LICENSE = 0x0003
    const val TYPE_OPEN_VIDEO = 0x0004
    const val TYPE_UPDATE_FIRMWARE = 0x0006
    const val TYPE_CAMERA_COMMAND = 0x000c
    const val TYPE_GET_CAMERA_CONFIG = 0x000d
    const val TYPE_SET_CAMERA_CONFIG = 0x000e

    const val HEADER_SIZE = 12

    /**
     * Builds a 12-byte request header. GetDeviceInfo and OpenVideo carry
     * no payload, so length is always 0.
     */
    fun buildRequest(id: Int, type: Int): ByteArray =
        buildRequestWithPayload(id, type, ByteArray(0))

    /** Header + payload for commands that carry one (e.g. SetLED). */
    fun buildRequestWithPayload(id: Int, type: Int, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_SIZE + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(MAGIC)
        buf.putShort(id.toShort())
        buf.putShort(type.toShort())
        buf.put(1)          // unk: always 1 in requests, per reference client
        buf.put(0)           // err_code: unused in requests
        buf.putShort(payload.size.toShort())
        buf.put(payload)
        return buf.array()
    }

    /** Parsed from the first 12 bytes of any response from the device. */
    class ResponseHeader(data: ByteArray, offset: Int = 0) {
        val magic: Int
        val id: Int
        val type: Int
        val errCode: Int
        val length: Int

        init {
            val buf = ByteBuffer.wrap(data, offset, HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            magic = buf.int
            id = buf.short.toInt() and 0xFFFF
            type = buf.short.toInt() and 0xFFFF
            buf.get() // unk
            errCode = buf.get().toInt() and 0xFF
            length = buf.short.toInt() and 0xFFFF
        }
    }

    /** Parsed from the 128-byte payload of a GetDeviceInfo response. */
    class DeviceInfo(data: ByteArray) {
        val vendor: String
        val model: String
        val firmwareVersion: String
        val ssid: String
        val batteryPercent: Int
        val isCharging: Boolean

        init {
            val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            buf.get() // unk0
            val vendorBytes = ByteArray(32).also { buf.get(it) }
            val modelBytes = ByteArray(32).also { buf.get(it) }
            val fwBytes = ByteArray(16).also { buf.get(it) }
            val ssidBytes = ByteArray(32).also { buf.get(it) }
            buf.int   // unk113
            buf.short // unk117
            val powerInfo = buf.short.toInt() and 0xFFFF
            // capacity / workmode1 / workmode2 / unk124 follow but aren't
            // needed by this app.

            vendor = trimCString(vendorBytes)
            model = trimCString(modelBytes)
            firmwareVersion = trimCString(fwBytes)
            ssid = trimCString(ssidBytes)
            // Matches the reference client's bit math exactly:
            // battery = power_info >> 9; is_charging = bit 8 of power_info.
            batteryPercent = powerInfo ushr 9
            isCharging = ((powerInfo shr 8) and 0x1) != 0
        }

        private fun trimCString(bytes: ByteArray): String {
            val end = bytes.indexOf(0).let { if (it == -1) bytes.size else it }
            return String(bytes, 0, end, Charsets.US_ASCII)
        }
    }

    const val STREAM_CHUNK_HEADER_SIZE = 16

    /** Parsed from the 16-byte header prefixed to every video-stream chunk.
     *
     * Layout documented and hardware-verified for this firmware family
     * (i4season; ships under LMECHN/Suear/inskam/Bebird/LEIPUT) in
     * earcam/docs/protocol.md, and independently reverse-engineered from
     * the vendor's libWifiCamera.so in alexbrickwedde/otoscope's
     * I4seasonProtocol.kt:
     *
     *  0      unknown, always 0x01
     *  1      chunk index within the frame
     *  2      frame number
     *  3      last-chunk flag
     *  4      total chunks in the frame
     *  5      flags: bit0 = gravity vector present in bytes 6..9,
     *              bit3 = temperature/humidity sent instead of gravity
     *  6..9   gravity vector packed as little-endian uint32:
     *              z = bits 0..9, y = bits 10..19, x = bits 20..29,
     *              each field a 9-bit magnitude with the sign in bit 9
     *  10..11 last two bytes of the camera's MAC (constant per device)
     *  12..13 frame width
     *  14..15 frame height
     *
     * The previous reading of bytes 6..7 as a 16-bit "roll" was wrong:
     * those bits are the z component with the low 6 bits of y mixed in,
     * which is why repeated upright measurements jumped wildly and the
     * signal was non-monotonic over physical rotation. The true roll is
     * a continuous angle computed from (y, z) - see [rollDegrees]. */
    class StreamChunkHeader(data: ByteArray, offset: Int) {
        val nChunk: Int
        val nFrame: Int
        val totalChunks: Int // nonzero only on the final chunk of a frame
        val flags: Int
        /** True when [gx]/[gy]/[gz] carry a valid gravity sample. */
        val gravityValid: Boolean
        val gx: Int // gravity component along the probe axis
        val gy: Int
        val gz: Int

        init {
            val buf = ByteBuffer.wrap(data, offset, STREAM_CHUNK_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buf.get()                       // unknown, always 0x01
            nChunk = buf.get().toInt() and 0xFF
            nFrame = buf.get().toInt() and 0xFF
            buf.get()                       // last_chunk
            totalChunks = buf.get().toInt() and 0xFF
            flags = buf.get().toInt() and 0xFF
            val packed = buf.int             // bytes 6..9, little-endian
            gravityValid = (flags and 0x09) == 0x01
            gz = unpackAxis(packed and 0x3FF)
            gy = unpackAxis((packed shr 10) and 0x3FF)
            gx = unpackAxis((packed shr 20) and 0x3FF)
            buf.short                       // camera MAC tail
            buf.short                       // res_width
            buf.short                       // res_height
        }

        /** One 10-bit axis field: bits 0..8 magnitude, bit 9 sign
         * (sign-magnitude, NOT two's complement). */
        private fun unpackAxis(field: Int): Int {
            val magnitude = field and 0x1FF
            return if ((field and 0x200) != 0) -magnitude else magnitude
        }
    }

    /** Roll angle in degrees derived from a gravity sample: atan2(y, z).
     *
     * ~0° while the probe sits in its rest position and continuous,
     * linear over the full 360° of roll - unlike the raw packed bits.
     * earcam draws its image at `-90° - roll` because its sensor image
     * comes out a quarter-turn off; this app applies the correction
     * relative to a stream-start reference instead (see
     * SuearStreamClient), with an invert toggle in case the sign or the
     * 180° mount offset (the vendor app adds 180° for FBPRO/R1 products)
     * differs on this unit. */
    fun rollDegrees(gy: Int, gz: Int): Double =
        Math.toDegrees(atan2(gy.toDouble(), gz.toDouble()))

    /** True when the probe is tilted so far off the gravity axis that
     * roll is undefined: gravity then runs along x and (y, z) collapse
     * toward zero. earcam holds the last valid angle beyond 85°. */
    fun rollIsUndefined(gx: Int, gy: Int, gz: Int, thresholdDeg: Double = 85.0): Boolean {
        val horiz = hypot(gy.toDouble(), gz.toDouble())
        if (horiz == 0.0) return true
        return abs(gx.toDouble()) > horiz * tan(Math.toRadians(thresholdDeg))
    }
}
