package dev.zhcode.app.engine

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/** One dispatchable Server-Sent Events frame. */
data class SseFrame(val event: String?, val id: String?, val data: String)

/**
 * Incremental, bounded Server-Sent Events parser (LF, CRLF and CR line endings,
 * comments/heartbeats, multi-line data).
 *
 * Oversized lines or events are discarded as a whole instead of allocating or
 * terminating the stream, so a huge unrelated engine event (for example a
 * large tool output) cannot disconnect wall-event ingestion.
 */
class SseParser(
    private val maxLineBytes: Int = DEFAULT_MAX_LINE_BYTES,
    private val maxDataChars: Int = DEFAULT_MAX_DATA_CHARS,
    private val onFrame: (SseFrame) -> Unit,
) {
    init {
        require(maxLineBytes in 1..16 * 1024 * 1024) { "Invalid SSE line limit" }
        require(maxDataChars in 1..16 * 1024 * 1024) { "Invalid SSE data limit" }
    }

    private val line = ByteArrayOutputStream()
    private val data = StringBuilder()
    private var event: String? = null
    private var id: String? = null
    private var hasData = false
    private var pendingCr = false
    private var finished = false
    private var lineBytes = 0
    private var lineFirstByte = -1
    private var lineOverflow = false
    private var discardEvent = false

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        check(!finished) { "SSE parser is finished" }
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) { "Invalid SSE buffer range" }
        for (index in offset until offset + length) {
            val byte = bytes[index].toInt() and 0xff
            if (pendingCr) {
                pendingCr = false
                if (byte == '\n'.code) continue
            }
            when (byte) {
                '\r'.code -> {
                    pendingCr = true
                    endLine()
                }
                '\n'.code -> endLine()
                else -> appendByte(byte)
            }
        }
    }

    fun finish() {
        if (finished) return
        finished = true
        if (lineBytes > 0 || lineOverflow) endLine()
        dispatch()
    }

    private fun appendByte(byte: Int) {
        if (lineBytes == 0) lineFirstByte = byte
        if (!discardEvent && !lineOverflow) {
            if (lineBytes < maxLineBytes) {
                line.write(byte)
            } else {
                lineOverflow = true
                line.reset()
                if (lineFirstByte != ':'.code) {
                    discardEvent = true
                    clearEvent()
                }
            }
        }
        if (lineBytes <= maxLineBytes) lineBytes += 1
    }

    private fun endLine() {
        val blank = lineBytes == 0
        val overflow = lineOverflow
        lineBytes = 0
        lineFirstByte = -1
        lineOverflow = false
        if (discardEvent) {
            line.reset()
            if (blank) discardEvent = false
            return
        }
        if (overflow) {
            line.reset()
            return
        }
        val text = line.toString(StandardCharsets.UTF_8.name())
        line.reset()
        if (text.isEmpty()) {
            dispatch()
            return
        }
        if (text.startsWith(":")) return
        val colon = text.indexOf(':')
        val field: String
        var value: String
        if (colon < 0) {
            field = text
            value = ""
        } else {
            field = text.substring(0, colon)
            value = text.substring(colon + 1)
            if (value.startsWith(" ")) value = value.substring(1)
        }
        when (field) {
            "event" -> event = value
            "data" -> {
                if (hasData) data.append('\n')
                data.append(value)
                hasData = true
                if (data.length > maxDataChars) {
                    discardEvent = true
                    clearEvent()
                }
            }
            "id" -> if (value.length <= 256 && '\u0000' !in value) id = value
        }
    }

    private fun clearEvent() {
        event = null
        id = null
        data.setLength(0)
        hasData = false
    }

    private fun dispatch() {
        if (!hasData) {
            event = null
            return
        }
        val frame = SseFrame(event ?: "message", id, data.toString())
        clearEvent()
        onFrame(frame)
    }

    companion object {
        const val DEFAULT_MAX_LINE_BYTES = 65_536
        const val DEFAULT_MAX_DATA_CHARS = 1_048_576
    }
}
