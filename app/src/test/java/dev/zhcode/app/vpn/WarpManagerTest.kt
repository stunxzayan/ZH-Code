package dev.zhcode.app.vpn

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class WarpManagerTest {
    private class FakePersistence(
        var data: WarpStoreData = WarpStoreData(),
        var failSave: Boolean = false,
    ) : WarpPersistence {
        var saves = 0
        override fun load(): WarpStoreData = data
        override fun save(value: WarpStoreData) {
            if (failSave) throw IOException("disk full")
            data = value
            saves += 1
        }
    }

    @Test fun registersNewIdentityAndQueuesPreviousForCleanup() = runBlocking {
        val old = identity("reg_old_0001", 1)
        val fresh = identity("reg_new_0002", 2)
        val store = FakePersistence(WarpStoreData(current = old))
        val manager = WarpManager(store, register = { fresh }, delete = { _, _ -> true })

        val result = manager.registerFresh()
        assertEquals(fresh, result)
        assertEquals(fresh, store.data.current)
        assertEquals(listOf(old), store.data.pendingDelete)
        assertEquals(1, store.saves)

        val status = manager.status()
        assertTrue(status.registered)
        assertEquals(fresh.ipv6, status.ipv6)
        assertEquals(fresh.createdAtMs, status.createdAtMs)
        assertEquals(1, status.pendingDelete)
    }

    @Test fun cleanupDeletesRetiredIdentitiesAndHonorsLimit() = runBlocking {
        val current = identity("reg_cur_0000", 0)
        val old1 = identity("reg_old_0001", 1)
        val old2 = identity("reg_old_0002", 2)
        val old3 = identity("reg_old_0003", 3)
        val store = FakePersistence(WarpStoreData(current, listOf(old1, old2, old3)))
        val attempted = mutableListOf<String>()
        val manager = WarpManager(
            store,
            register = { error("not used") },
            delete = { item, _ ->
                attempted.add(item.id)
                item.id != old2.id
            },
        )

        assertEquals(1, manager.cleanupPending(limit = 2))
        assertEquals(listOf(old1.id, old2.id), attempted)
        assertEquals(current, store.data.current)
        assertEquals(listOf(old2, old3), store.data.pendingDelete)

        attempted.clear()
        assertEquals(1, manager.cleanupPending(limit = 2))
        assertEquals(listOf(old2.id, old3.id), attempted)
        assertEquals(listOf(old2), store.data.pendingDelete)
        assertFalse(manager.status().pendingDelete == 0)
    }

    @Test fun cleanupStopsOnNetworkErrorAndKeepsQueue() = runBlocking {
        val old = identity("reg_old_0001", 1)
        val store = FakePersistence(WarpStoreData(pendingDelete = listOf(old)))
        var calls = 0
        val manager = WarpManager(
            store,
            register = { error("not used") },
            delete = { _, _ ->
                calls += 1
                throw IOException("offline")
            },
        )
        assertEquals(0, manager.cleanupPending(limit = 2))
        assertEquals(1, calls)
        assertEquals(listOf(old), store.data.pendingDelete)
        assertEquals(0, store.saves)
    }

    @Test fun cleanupWithLimitZeroDoesNothing() = runBlocking {
        val old = identity("reg_old_0001", 1)
        val store = FakePersistence(WarpStoreData(pendingDelete = listOf(old)))
        var calls = 0
        val manager = WarpManager(store, delete = { _, _ -> calls += 1; true })
        assertEquals(0, manager.cleanupPending(limit = 0))
        assertEquals(0, calls)
        assertEquals(listOf(old), store.data.pendingDelete)
    }

    @Test fun registerFailureKeepsCurrentIdentity() = runBlocking {
        val old = identity("reg_old_0001", 1)
        val store = FakePersistence(WarpStoreData(current = old))
        var deleted: WarpIdentity? = null
        val manager = WarpManager(
            store,
            register = { throw IOException("offline") },
            delete = { item, _ -> deleted = item; true },
        )
        assertThrows(IOException::class.java) { runBlocking { manager.registerFresh() } }
        assertEquals(old, store.data.current)
        assertEquals(null, deleted)
        assertEquals(0, store.saves)
    }

    @Test fun saveFailureDeletesNewRegistrationAndKeepsOldConfig() = runBlocking {
        val old = identity("reg_old_0001", 1)
        val fresh = identity("reg_new_0002", 2)
        val store = FakePersistence(WarpStoreData(current = old), failSave = true)
        var deleted: WarpIdentity? = null
        val manager = WarpManager(
            store,
            register = { fresh },
            delete = { item, _ -> deleted = item; true },
        )
        assertThrows(IOException::class.java) { runBlocking { manager.registerFresh() } }
        assertEquals(fresh, deleted)
        assertEquals(old, store.data.current)
        assertEquals(emptyList<WarpIdentity>(), store.data.pendingDelete)
    }

    @Test fun invalidRegistrationIsDeletedInsteadOfPersisted() = runBlocking {
        val old = identity("reg_old_0001", 1)
        val bad = identity("reg_bad_0002", 2).copy(endpoint = "evil.test:2408\n[Peer]")
        val store = FakePersistence(WarpStoreData(current = old))
        var deleted: WarpIdentity? = null
        val manager = WarpManager(
            store,
            register = { bad },
            delete = { item, _ -> deleted = item; true },
        )
        assertThrows(IllegalArgumentException::class.java) { runBlocking { manager.registerFresh() } }
        assertEquals(bad, deleted)
        assertEquals(old, store.data.current)
        assertEquals(0, store.saves)
    }

    @Test fun pendingQueueIsBoundedKeepingNewestRetirements() = runBlocking {
        val pending = (1..WarpStore.MAX_PENDING).map { identity("reg_pending_$it", it) }
        val old = identity("reg_old_0001", 20)
        val fresh = identity("reg_new_0002", 30)
        val store = FakePersistence(WarpStoreData(old, pending))
        val manager = WarpManager(store, register = { fresh }, delete = { _, _ -> true })

        manager.registerFresh()
        assertEquals(fresh, store.data.current)
        assertEquals(WarpStore.MAX_PENDING, store.data.pendingDelete.size)
        assertEquals(pending.drop(1) + old, store.data.pendingDelete)
        assertFalse(store.data.pendingDelete.contains(pending.first()))
    }

    private fun identity(id: String, n: Int) = WarpIdentity(
        id = id,
        token = "token_ABC123456789",
        privateKeyHex = "11".repeat(32),
        peerPublicKeyHex = "22".repeat(32),
        endpoint = "engage.cloudflareclient.com:2408",
        ipv6 = "2606:4700:110::$n",
        ipv4 = "172.16.0.$n",
        createdAtMs = n.toLong(),
        ports = listOf(2408),
    )
}
