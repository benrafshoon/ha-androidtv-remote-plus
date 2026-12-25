package io.github.benrafshoon.androidtvremoteplus

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64

object WebSocketCodec {
    private const val WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    private const val MAX_FRAME_BYTES = 1024 * 1024

    const val OPCODE_TEXT = 0x1
    const val OPCODE_CLOSE = 0x8
    const val OPCODE_PING = 0x9
    const val OPCODE_PONG = 0xA

    data class Frame(val opcode: Int, val payload: ByteArray) {
        val text: String get() = payload.toString(Charsets.UTF_8)
    }

    fun computeAcceptKey(clientKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((clientKey.trim() + WS_MAGIC_GUID).toByteArray(Charsets.US_ASCII))
        return Base64.getEncoder().encodeToString(digest)
    }

    fun readFrame(input: InputStream): Frame? {
        val dataIn = DataInputStream(input)
        val first = try {
            dataIn.readUnsignedByte()
        } catch (_: EOFException) {
            return null
        }
        val second = dataIn.readUnsignedByte()
        val opcode = first and 0x0F
        val masked = (second and 0x80) != 0
        var length = (second and 0x7F).toLong()

        if (length == 126L) {
            length = dataIn.readUnsignedShort().toLong()
        } else if (length == 127L) {
            length = dataIn.readLong()
        }
        if (length < 0 || length > MAX_FRAME_BYTES) {
            return null
        }

        val maskKey = if (masked) ByteArray(4).also { dataIn.readFully(it) } else null
        val payload = ByteArray(length.toInt())
        if (payload.isNotEmpty()) {
            dataIn.readFully(payload)
        }
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }
        return Frame(opcode, payload)
    }

    fun encodeFrame(opcode: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(payload.size + 10)
        out.write(0x80 or (opcode and 0x0F))
        val len = payload.size
        when {
            len <= 125 -> out.write(len)
            len <= 0xFFFF -> {
                out.write(126)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(127)
                val longLen = len.toLong()
                for (shift in 56 downTo 0 step 8) {
                    out.write(((longLen ushr shift) and 0xFF).toInt())
                }
            }
        }
        out.write(payload)
        return out.toByteArray()
    }
}
