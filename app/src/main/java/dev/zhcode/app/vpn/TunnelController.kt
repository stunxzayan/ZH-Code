package dev.zhcode.app.vpn

import android.content.Context
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.Interface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class TunnelController private constructor(context: Context) {
    private val backend = GoBackend(context.applicationContext)
    private val mutex = Mutex()
    private val storage = SecureConfig(context)
    @Volatile private var connectedAtMs = 0L
    private val tunnel = object : Tunnel {
        override fun getName() = "zh-code"
        override fun onStateChange(newState: Tunnel.State) { /* State is read from the backend, never assumed. */ }
    }
    fun hasConfig() = storage.exists()
    suspend fun isUp(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock { backend.getState(tunnel) == Tunnel.State.UP }
    }
    suspend fun expectedIpv6(): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            Config.parse(storage.load().byteInputStream()).`interface`.addresses
                .firstOrNull { it.address is java.net.Inet6Address }?.address?.hostAddress
                ?: error("The imported tunnel has no IPv6 address")
        }
    }

    suspend fun importConfig(text: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            check(backend.getState(tunnel) != Tunnel.State.UP) { "Disconnect before replacing a tunnel config" }
            require(text.length <= 65536)
            val source = Config.parse(text.byteInputStream())
            require(source.peers.isNotEmpty() && source.`interface`.addresses.isNotEmpty()) { "The tunnel needs an address and peer" }
            // Override app selectors from imports. Only Termux belongs to this tunnel.
            val iface = Interface.Builder().setKeyPair(source.`interface`.keyPair)
                .addAddresses(source.`interface`.addresses).addDnsServers(source.`interface`.dnsServers)
                .includeApplication("com.termux").setMtu(1280).build()
            val config = Config.Builder().setInterface(iface).addPeers(source.peers).build()
            storage.save(config.toWgQuickString())
        }
    }

    suspend fun connect() = withContext(Dispatchers.IO) {
        mutex.withLock {
            backend.setState(tunnel, Tunnel.State.UP, Config.parse(storage.load().byteInputStream()))
            connectedAtMs = System.currentTimeMillis()
        }
    }
    suspend fun disconnect() = withContext(Dispatchers.IO) {
        mutex.withLock {
            backend.setState(tunnel, Tunnel.State.DOWN, null)
            connectedAtMs = 0L
        }
    }
    suspend fun snapshot(): TunnelSnapshot = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (backend.getState(tunnel) != Tunnel.State.UP) {
                TunnelSnapshot()
            } else {
                val config = Config.parse(storage.load().byteInputStream())
                val statistics = backend.getStatistics(tunnel)
                val peer = config.peers.firstOrNull()?.publicKey?.let { statistics.peer(it) }
                TunnelSnapshot(
                    up = true,
                    received = statistics.totalRx(),
                    sent = statistics.totalTx(),
                    lastHandshakeAtMs = peer?.latestHandshakeEpochMillis() ?: 0L,
                    connectedAtMs = connectedAtMs,
                )
            }
        }
    }

    companion object {
        @Volatile private var instance: TunnelController? = null
        fun get(context: Context): TunnelController = instance ?: synchronized(this) {
            instance ?: TunnelController(context).also { instance = it }
        }
    }
}
