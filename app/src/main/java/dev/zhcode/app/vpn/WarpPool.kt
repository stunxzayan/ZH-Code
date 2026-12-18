package dev.zhcode.app.vpn

import dev.zhcode.app.guard.Ipv6Text
import java.net.InetAddress

/**
 * Bounded, encrypted address history for WARP identities.
 *
 * A free-tier allowance is scoped to the egress IPv6 `/64`, so an identity
 * whose address (or `/64`) was already used must never be selected again
 * while its burn entry is fresh. Entries expire after 24 hours and the list is
 * capped; a reused address fails closed instead of silently repeating a used
 * allowance. The global WARP prefix is shared between unrelated clients, so
 * we never poison a whole `/48`.
 */
data class WarpBurn(
    val ipv6: String,
    val prefix64: String,
    val atMs: Long,
)

object WarpAddressBook {
    const val BURN_MS = 24L * 60 * 60 * 1000
    const val MAX_BURNS = 200

    fun normalize(raw: String?): String? = Ipv6Text.normalize(raw)

    fun prefix64(raw: String?): String? {
        val canonical = normalize(raw) ?: return null
        val bytes = try {
            InetAddress.getByName(canonical).address
        } catch (_: Exception) {
            return null
        }
        if (bytes.size != 16) return null
        return (0 until 4).joinToString(":") { index ->
            val high = bytes[index * 2].toInt() and 0xff
            val low = bytes[index * 2 + 1].toInt() and 0xff
            ((high shl 8) or low).toString(16)
        }
    }

    fun isFresh(entry: WarpBurn, nowMs: Long): Boolean {
        val age = nowMs - entry.atMs
        return age in 0 until BURN_MS
    }

    fun prune(burns: List<WarpBurn>, nowMs: Long): List<WarpBurn> =
        burns.filter { isFresh(it, nowMs) }.takeLast(MAX_BURNS)

    fun isBlocked(burns: List<WarpBurn>, raw: String?, nowMs: Long): Boolean {
        val canonical = normalize(raw) ?: return true
        val prefix = prefix64(canonical) ?: return true
        return burns.any { entry ->
            isFresh(entry, nowMs) && (entry.ipv6 == canonical || entry.prefix64 == prefix)
        }
    }

    fun record(burns: List<WarpBurn>, raw: String?, nowMs: Long): List<WarpBurn> {
        val pruned = prune(burns, nowMs)
        val canonical = normalize(raw) ?: return pruned
        val prefix = prefix64(canonical) ?: return pruned
        val kept = pruned.filterNot { it.ipv6 == canonical && it.prefix64 == prefix }
        return (kept + WarpBurn(canonical, prefix, nowMs)).takeLast(MAX_BURNS)
    }
}
