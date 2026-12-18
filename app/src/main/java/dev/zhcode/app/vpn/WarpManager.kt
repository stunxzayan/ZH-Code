package dev.zhcode.app.vpn

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class WarpStatus(
    val registered: Boolean = false,
    val ipv6: String? = null,
    val createdAtMs: Long = 0L,
    val pendingDelete: Int = 0,
    val spares: Int = 0,
    val burned: Int = 0,
)

/**
 * Owns WARP identity lifecycle: consume a parked spare or register a fresh
 * identity, persist it before using it, keep a bounded reserve of pre-verified
 * spares, and retry authenticated deletion of retired identities.
 *
 * Every address that becomes active is recorded in the encrypted burn book so
 * a reused IPv6 or `/64` is rejected instead of silently reusing a spent
 * free-tier allowance.
 */
class WarpManager(
    private val persistence: WarpPersistence,
    private val base: String = WarpClient.DEFAULT_BASE,
    private val register: suspend (String) -> WarpIdentity = { WarpClient.register(it) },
    private val delete: suspend (WarpIdentity, String) -> Boolean = { identity, endpoint ->
        WarpClient.delete(identity, endpoint)
    },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val mutex = Mutex()

    suspend fun status(): WarpStatus = withContext(Dispatchers.IO) {
        mutex.withLock {
            val data = persistence.load()
            data.toStatus(WarpAddressBook.prune(data.burns, nowMs()).size)
        }
    }

    /**
     * Returns a fresh WARP identity for the active tunnel. A valid parked
     * spare is preferred (its config was validated at registration); otherwise
     * a new registration is made. The previous identity is queued for
     * authenticated deletion and the used addresses enter the burn book.
     * Anything that cannot be validated or persisted is deleted, never leaked.
     */
    suspend fun registerFresh(): WarpIdentity = withContext(Dispatchers.IO) {
        mutex.withLock {
            val loaded = persistence.load()
            val now = nowMs()
            val pruned = WarpAddressBook.prune(loaded.burns, now)
            val current = loaded.current
            val guardBurns = WarpAddressBook.record(pruned, current?.ipv6, now)

            val currentAddress = WarpAddressBook.normalize(current?.ipv6)
            val doomed = mutableListOf<WarpIdentity>()
            val kept = mutableListOf<WarpIdentity>()
            var chosen: WarpIdentity? = null
            for (spare in loaded.spares) {
                val canonical = WarpAddressBook.normalize(spare.ipv6)
                val usable = canonical != null &&
                    runCatching { WarpConfig.build(spare) }.isSuccess &&
                    canonical != currentAddress &&
                    !WarpAddressBook.isBlocked(guardBurns, canonical, now)
                if (!usable || canonical == null) {
                    doomed.add(spare)
                    continue
                }
                val selected = chosen
                if (selected == null) {
                    chosen = spare.copy(ipv6 = canonical)
                } else if (WarpAddressBook.prefix64(selected.ipv6) == WarpAddressBook.prefix64(canonical)) {
                    doomed.add(spare)
                } else {
                    kept.add(spare)
                }
            }

            chosen?.let { selected ->
                val queued = queueRetired(loaded.pendingDelete, doomed + listOfNotNull(current), selected.id)
                val burns = WarpAddressBook.record(guardBurns, selected.ipv6, now)
                val next = loaded.copy(
                    current = selected,
                    spares = kept,
                    pendingDelete = queued,
                    burns = burns,
                )
                persistence.save(next)
                return@withLock selected
            }

            val created = register(base)
            val validated = try {
                WarpConfig.build(created)
                created
            } catch (error: Exception) {
                bestEffortDelete(created)
                throw error
            }
            val canonical = WarpAddressBook.normalize(validated.ipv6)
            if (canonical == null) {
                bestEffortDelete(validated)
                throw IllegalArgumentException("WARP registration returned an invalid IPv6 address")
            }
            val normalized = validated.copy(ipv6 = canonical)
            if (WarpAddressBook.isBlocked(guardBurns, canonical, now)) {
                bestEffortDelete(normalized)
                throw IllegalStateException("WARP registration reused a burned or active address")
            }
            val queued = queueRetired(loaded.pendingDelete, doomed + listOfNotNull(current), normalized.id)
            val burns = WarpAddressBook.record(guardBurns, canonical, now)
            val next = loaded.copy(
                current = normalized,
                spares = kept,
                pendingDelete = queued,
                burns = burns,
            )
            try {
                persistence.save(next)
            } catch (error: Exception) {
                bestEffortDelete(normalized)
                throw error
            }
            normalized
        }
    }

    /**
     * Registers and parks one spare for a later hop if the pool is not full.
     * Returns true when a spare was added, false when the pool is already full.
     * The spare is validated and persisted before this returns; failures delete
     * the unused registration and leave the store unchanged.
     */
    suspend fun reserveSpare(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val loaded = persistence.load()
            if (loaded.spares.size >= WarpStore.MAX_SPARES) return@withLock false
            val now = nowMs()
            val pruned = WarpAddressBook.prune(loaded.burns, now)
            val guardBurns = WarpAddressBook.record(pruned, loaded.current?.ipv6, now)

            val created = register(base)
            val validated = try {
                WarpConfig.build(created)
                created
            } catch (error: Exception) {
                bestEffortDelete(created)
                throw error
            }
            val canonical = WarpAddressBook.normalize(validated.ipv6)
            if (canonical == null) {
                bestEffortDelete(validated)
                throw IllegalArgumentException("WARP registration returned an invalid IPv6 address")
            }
            val normalized = validated.copy(ipv6 = canonical)
            val prefix = WarpAddressBook.prefix64(canonical)
            val conflicts = WarpAddressBook.isBlocked(guardBurns, canonical, now) ||
                loaded.spares.any { spare ->
                    val other = WarpAddressBook.normalize(spare.ipv6)
                    other == canonical || (prefix != null && WarpAddressBook.prefix64(other) == prefix)
                }
            if (conflicts) {
                bestEffortDelete(normalized)
                throw IllegalStateException("WARP registration reused a burned or parked address")
            }
            val next = loaded.copy(
                spares = (loaded.spares + normalized).takeLast(WarpStore.MAX_SPARES),
                burns = guardBurns,
            )
            try {
                persistence.save(next)
            } catch (error: Exception) {
                bestEffortDelete(normalized)
                throw error
            }
            true
        }
    }

    /**
     * Tries to delete at most [limit] retired registrations. Network errors
     * stop the pass; HTTP failures leave the identity queued for a later try.
     */
    suspend fun cleanupPending(limit: Int = 2): Int = withContext(Dispatchers.IO) {
        require(limit >= 0) { "Invalid cleanup limit" }
        mutex.withLock {
            val data = persistence.load()
            if (data.pendingDelete.isEmpty() || limit == 0) return@withLock 0
            val remaining = data.pendingDelete.toMutableList()
            var removed = 0
            for (item in data.pendingDelete.take(limit)) {
                val gone = try {
                    delete(item, base)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    break
                }
                if (gone) {
                    remaining.remove(item)
                    removed += 1
                }
            }
            if (removed > 0) {
                try {
                    persistence.save(data.copy(pendingDelete = remaining))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Persistence will reload the same queue next time; deletion is idempotent.
                }
            }
            removed
        }
    }

    private fun queueRetired(
        previous: List<WarpIdentity>,
        retiring: List<WarpIdentity>,
        newId: String,
    ): List<WarpIdentity> = (previous + retiring)
        .filter { it.id != newId }
        .distinctBy { it.id }
        .takeLast(WarpStore.MAX_PENDING)

    private suspend fun bestEffortDelete(identity: WarpIdentity) {
        try {
            delete(identity, base)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Caller is already handling the primary failure.
        }
    }

    private fun WarpStoreData.toStatus(burned: Int) = WarpStatus(
        registered = current != null,
        ipv6 = current?.ipv6,
        createdAtMs = current?.createdAtMs ?: 0L,
        pendingDelete = pendingDelete.size,
        spares = spares.size,
        burned = burned,
    )
}
