package io.github.benrafshoon.androidtvremoteplus

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class WebSocketCodecTest {
    @Test
    fun computeAcceptKeyMatchesRfc6455Vector() {
        val accept = WebSocketCodec.computeAcceptKey("dGhlIHNhbXBsZSBub25jZQ==")
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", accept)
    }

    @Test
    fun roundTripUnmaskedSmallAndMediumFrames() {
        val small = WebSocketCodec.encodeFrame(WebSocketCodec.OPCODE_TEXT, "hello".toByteArray())
        val parsedSmall = WebSocketCodec.readFrame(ByteArrayInputStream(small))
        assertNotNull(parsedSmall)
        assertEquals(WebSocketCodec.OPCODE_TEXT, parsedSmall!!.opcode)
        assertEquals("hello", parsedSmall.text)

        val largeText = "a".repeat(300)
        val medium = WebSocketCodec.encodeFrame(WebSocketCodec.OPCODE_TEXT, largeText.toByteArray())
        val parsedMedium = WebSocketCodec.readFrame(ByteArrayInputStream(medium))
        assertNotNull(parsedMedium)
        assertEquals(largeText, parsedMedium!!.text)
    }

    @Test
    fun decodesMaskedClientFrame() {
        val payload = """{"action":"play"}""".toByteArray(Charsets.UTF_8)
        val mask = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        val wire = ByteArrayOutputStream().apply {
            write(0x81) // FIN + text
            write(0x80 or payload.size) // MASK + len
            write(mask)
            for (i in payload.indices) {
                write(payload[i].toInt() xor mask[i % 4].toInt())
            }
        }.toByteArray()

        val frame = WebSocketCodec.readFrame(ByteArrayInputStream(wire))
        assertNotNull(frame)
        assertEquals(WebSocketCodec.OPCODE_TEXT, frame!!.opcode)
        assertArrayEquals(payload, frame.payload)
    }

    @Test
    fun returnsNullOnEof() {
        assertNull(WebSocketCodec.readFrame(ByteArrayInputStream(ByteArray(0))))
    }
}
