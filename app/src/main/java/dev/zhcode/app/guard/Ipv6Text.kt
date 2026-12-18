package dev.zhcode.app.guard

import java.net.Inet6Address
import java.net.InetAddress

/** Canonical RFC 5952 IPv6 text, matching Python's `ipaddress` spelling. */
object Ipv6Text {
    private val ALLOWED = Regex("[0-9a-fA-F:]{2,45}")

    fun normalize(raw: String?): String? {
        val text = raw?.trim() ?: return null
        if (text.length < 2 || !ALLOWED.matches(text) || ':' !in text) return null
        val parsed = try {
            InetAddress.getByName(text)
        } catch (_: Exception) {
            return null
        }
        if (parsed !is Inet6Address) return null
        return canonical(parsed.address)
    }

    private fun canonical(bytes: ByteArray): String? {
        if (bytes.size != 16) return null
        val groups = IntArray(8) {
            ((bytes[it * 2].toInt() and 0xff) shl 8) or (bytes[it * 2 + 1].toInt() and 0xff)
        }
        var bestStart = -1
        var bestLength = 0
        var index = 0
        while (index < 8) {
            if (groups[index] != 0) {
                index += 1
                continue
            }
            val start = index
            while (index < 8 && groups[index] == 0) index += 1
            val length = index - start
            if (length >= 2 && length > bestLength) {
                bestStart = start
                bestLength = length
            }
        }
        val out = StringBuilder()
        var position = 0
        while (position < 8) {
            if (position == bestStart) {
                out.append("::")
                position += bestLength
                continue
            }
            if (position > 0 && position != bestStart + bestLength) out.append(':')
            out.append(groups[position].toString(16))
            position += 1
        }
        return out.toString()
    }
}
