package dev.zhcode.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SseParserTest {
    private fun parse(
        input: ByteArray,
        maxLine: Int = SseParser.DEFAULT_MAX_LINE_BYTES,
        maxData: Int = SseParser.DEFAULT_MAX_DATA_CHARS,
        chunkSize: Int = input.size.coerceAtLeast(1),
        finish: Boolean = true,
    ): List<SseFrame> {
        val frames = mutableListOf<SseFrame>()
        val parser = SseParser(maxLine, maxData) { frames += it }
        var offset = 0
        while (offset < input.size) {
            val count = minOf(chunkSize, input.size - offset)
            parser.feed(input, offset, count)
            offset += count
        }
        if (finish) parser.finish()
        return frames
    }

    @Test fun parsesEventIdAndDataAndIgnoresHeartbeats() {
        val frames = parse(
            ": heartbeat\n\nevent: session.step.failed\nid: evt_1\ndata: {\"a\":1}\n\n".toByteArray(),
        )
        assertEquals(1, frames.size)
        assertEquals("session.step.failed", frames[0].event)
        assertEquals("evt_1", frames[0].id)
        assertEquals("{\"a\":1}", frames[0].data)
    }

    @Test fun handlesLfCrLfAndCrLineEndingsIncludingTrailingEof() {
        val frames = parse("data: one\r\n\r\ndata: two\r\rdata: three".toByteArray())
        assertEquals(listOf("one", "two", "three"), frames.map { it.data })
        assertTrue(frames.all { it.event == "message" && it.id == null })
    }

    @Test fun multilineDataJoinsWithNewlineAndStripsOneOptionalSpace() {
        val frames = parse("data: line 1\ndata:line 2\n\ndata\n\n".toByteArray())
        assertEquals(2, frames.size)
        assertEquals("line 1\nline 2", frames[0].data)
        assertEquals("", frames[1].data)
    }

    @Test fun eventAndIdDoNotLeakIntoNextFrame() {
        val frames = parse("event: foo\nid: 9\ndata: x\n\ndata: y\n\n".toByteArray())
        assertEquals(2, frames.size)
        assertEquals("foo", frames[0].event)
        assertEquals("9", frames[0].id)
        assertEquals("message", frames[1].event)
        assertNull(frames[1].id)
    }

    @Test fun parsesUtf8AndCrLfAcrossSingleByteChunks() {
        val text = "data: héllo 🌍\r\n\r\n"
        val frames = parse(text.toByteArray(Charsets.UTF_8), chunkSize = 1)
        assertEquals(1, frames.size)
        assertEquals("héllo 🌍", frames[0].data)
    }

    @Test fun skipsOversizedDataLineAndRecoversAtNextBlankLine() {
        val input = "data: " + "a".repeat(100) + "\n\ndata: ok\n\n"
        val frames = parse(input.toByteArray(), maxLine = 32)
        assertEquals(1, frames.size)
        assertEquals("ok", frames[0].data)
    }

    @Test fun oversizedCommentDoesNotDiscardPendingEvent() {
        val input = "data: ok\n: " + "x".repeat(100) + "\ndata: more\n\n"
        val frames = parse(input.toByteArray(), maxLine = 32)
        assertEquals(1, frames.size)
        assertEquals("ok\nmore", frames[0].data)
    }

    @Test fun oversizedMultilineDataIsDiscardedWithoutLosingNextFrame() {
        val input = "data: 123456\ndata: 123456\n\ndata: ok\n\n"
        val frames = parse(input.toByteArray(), maxData = 10)
        assertEquals(1, frames.size)
        assertEquals("ok", frames[0].data)
    }

    @Test fun finishIsIdempotentAndFeedAfterFinishFails() {
        val frames = mutableListOf<SseFrame>()
        val parser = SseParser { frames += it }
        parser.feed("data: once".toByteArray())
        parser.finish()
        parser.finish()
        assertEquals(listOf("once"), frames.map { it.data })
        assertThrows(IllegalStateException::class.java) { parser.feed("data: again".toByteArray()) }
    }

    @Test fun rejectsInvalidLimitsAndRanges() {
        assertThrows(IllegalArgumentException::class.java) { SseParser(maxLineBytes = 0) {} }
        assertThrows(IllegalArgumentException::class.java) { SseParser(maxDataChars = 0) {} }
        val parser = SseParser {}
        assertThrows(IllegalArgumentException::class.java) { parser.feed(ByteArray(2), 1, 2) }
    }
}
