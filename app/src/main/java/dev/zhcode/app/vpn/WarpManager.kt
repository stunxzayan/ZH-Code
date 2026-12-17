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
)

/**
 * Owns WARP identity lifecycle: register a fresh identity, persist it before
 * using it, and retry authenticated deletion of retired identities.
 */
class WarpManager(
    private val persistence: WarpPersistence,
    private val base: String = WarpClient.DEFAULT_BASE,
    private val register: suspend (String) -> WarpIdentity = { WarpClient.register(it) },
    private val delete: suspend (WarpIdentity, String) -> Boolean = { identity, endpoint ->
        WarpClient.delete(identity, endpoint)
    },
) {
    private val mutex = Mutex()

    suspend fun status(): WarpStatus = withContext(Dispatchers.IO) {
        mutex.withLock { persistence.load().toStatus() }
    }

    /**
     * Registers a new identity and atomically stores it, queueing the old
     * identity for authenticated deletion. A registration that cannot be
     * persisted or validated is deleted instead of being leaked.
     */
    suspend fun registerFresh(): WarpIdentity = withContext(Dispatchers.IO) {
        mutex.withLock {
            val previous = persistence.load()
            val created = register(base)
            try {
                WarpConfig.build(created)
            } catch (error: Exception) {
                bestEffortDelete(created)
                throw error
            }
            val queued = (previous.pendingDelete + listOfNotNull(previous.current))
                .filter { it.id != created.id }
                .distinctBy { it.id }
                .takeLast(WarpStore.MAX_PENDING)
            val next = WarpStoreData(current = created, pendingDelete = queued)
            try {
                persistence.save(next)
            } catch (error: Exception) {
                bestEffortDelete(created)
                throw error
            }
            created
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

    private suspend fun bestEffortDelete(identity: WarpIdentity) {
        try {
            delete(identity, base)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Caller is already handling the primary failure.
        }
    }

    private fun WarpStoreData.toStatus() = WarpStatus(
        registered = current != null,
        ipv6 = current?.ipv6,
        createdAtMs = current?.createdAtMs ?: 0L,
        pendingDelete = pendingDelete.size,
    )
}
