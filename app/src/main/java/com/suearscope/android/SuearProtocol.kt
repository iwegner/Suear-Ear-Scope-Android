package com.suearscope.android

import java.nio.ByteBuffer
import java.nio.ByteOrder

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
    const val TYPE_SET_LED = 0x000a
    const val TYPE_CAMERA_COMMAND = 0x000c
    const val TYPE_GET_CAMERA_CONFIG = 0x000d
    const val TYPE_SET_CAMERA_CONFIG = 0x000e

    const val HEADER_SIZE = 12

    /**
     * Builds a 12-byte request header. Every command this app sends
     * (GetDeviceInfo, OpenVideo) carries no payload, so length is always 0.
     */
    fun buildRequest(id: Int, type: Int): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(MAGIC)
        buf.putShort(id.toShort())
        buf.putShort(type.toShort())
        buf.put(1)          // unk: always 1 in requests, per reference client
        buf.put(0)           // err_code: unused in requests
        buf.putShort(0)      // length: 0, no payload on any request we send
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

    /** Parsed from the 16-byte header prefixed to every video-stream chunk. */
    class StreamChunkHeader(data: ByteArray, offset: Int) {
        val nChunk: Int
        val nFrame: Int
        val totalChunks: Int // nonzero only on the final chunk of a frame
        val roll: Int // raw position[0] - see rollDegrees() below

        init {
            val buf = ByteBuffer.wrap(data, offset, STREAM_CHUNK_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buf.get()                       // unk1, always 0x01
            nChunk = buf.get().toInt() and 0xFF
            nFrame = buf.get().toInt() and 0xFF
            buf.get()                       // last_chunk
            totalChunks = buf.get().toInt() and 0xFF
            buf.get()                       // unk5
            roll = buf.short.toInt() and 0xFFFF   // position[0] - empirically tracks roll
            buf.short; buf.short             // position[1], position[2] - unconfirmed, unused
            buf.short                        // res_width
            buf.short                        // res_height
        }
    }

    // EXPERIMENTAL: position[0] appears to track device roll around the lens
    // axis, based on limited manual testing (not from vendor documentation
    // or decompiled app analysis - nobody else appears to have published
    // this). Working model: a 16-bit value spanning a full 0-360 degree
    // turn, calibrated against one confirmed reference reading (13374 =
    // upright, no rotation needed). Rotating the device clockwise both
    // increases the raw value AND is the direction the displayed image
    // needs rotating to compensate, so no sign flip is needed - just this
    // scale and offset. This has not been validated across a full rotation
    // or on a second unit, so treat the output as a first attempt, not a
    // confirmed formula.
    private const val ROLL_ZERO_OFFSET = 13374

    fun rollDegrees(rawRoll: Int): Double {
        val diff = (((rawRoll - ROLL_ZERO_OFFSET) % 65536) + 65536) % 65536
        return diff * 360.0 / 65536.0
    }
}
