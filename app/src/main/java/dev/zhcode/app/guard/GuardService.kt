package dev.zhcode.app.guard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.zhcode.app.engine.DeviceIdentity
import dev.zhcode.app.engine.EngineClient
import dev.zhcode.app.engine.EngineEventStream
import dev.zhcode.app.engine.EngineHealth
import dev.zhcode.app.engine.EngineKeeperAction
import dev.zhcode.app.engine.EngineKeeperPolicy
import dev.zhcode.app.lane.LaneClient
import dev.zhcode.app.lane.LaneKeeperAction
import dev.zhcode.app.lane.LaneKeeperPolicy
import dev.zhcode.app.lane.LaneStatus
import dev.zhcode.app.termux.TermuxRelay
import dev.zhcode.app.vpn.KeeperAction
import dev.zhcode.app.vpn.TunnelController
import dev.zhcode.app.vpn.TunnelHandshake
import dev.zhcode.app.vpn.TunnelKeeper
import dev.zhcode.app.vpn.TunnelKeeperPolicy
import dev.zhcode.app.vpn.WarpIdentity
import dev.zhcode.app.vpn.WarpManager
import dev.zhcode.app.vpn.WarpProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Observable guard state for the UI and notification. */
data class GuardRuntimeStatus(
    val eventStream: String = "Stopped",
    val lastEventAtMs: Long = 0L,
    val wallType: String? = null,
    val decision: String? = null,
    val reason: String = "",
    val wallCount: Long = 0L,
    val heldCount: Int = 0,
    val resumableCount: Int = 0,
    val lastHeldAtMs: Long = 0L,
    val lastResumedAtMs: Long = 0L,
    val lastResumedSession: String? = null,
    val lastProofAtMs: Long = 0L,
    val lastProofSource: String? = null,
    val hopsSpent: Int = 0,
    val windowResetAtMs: Long = 0L,
    val hopState: String = "",
    val decisionUntilMs: Long = 0L,
    val hopActive: Boolean = false,
    val tunnelUp: Boolean = false,
    val laneHealthy: Boolean = false,
    val routeVerified: Boolean = false,
    val card: GuardCard = GuardCardBuilder.build(GuardCardInput(), 0L),
    val keeperState: String = "",
    val laneKeeperState: String = "",
    val engineKeeperState: String = "",
    val lastError: String? = null,
)

/**
 * Foreground watchdog that keeps the Termux lane and engine observable,
 * consumes authenticated engine SSE wall events, applies the bounded guard
 * policy, persists wall/policy/resume state, and replays held text-only
 * prompts only after a fresh route proof shows a different tunnel address
 * while the lane is idle and the session is not already running.
 */
class GuardService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var tunnel: TunnelController
    private lateinit var warp: WarpManager
    private lateinit var orchestrator: RotationOrchestrator
    private lateinit var runtime: GuardRuntime
    private lateinit var events: Channel<GuardWallEvent>
    private lateinit var resumeSignals: Channel<Unit>
    private lateinit var rotationSignals: Channel<Unit>
    private lateinit var repairSignals: Channel<Unit>

    private data class AwaitingHop(
        val expectedIpv6: String,
        val startedAtMs: Long,
        val countsHop: Boolean = true,
    )
    private val hopLock = Any()
    private var hopRequestedAtMs = 0L
    private var rotating = false
    private var resuming = false
    private var spareInFlight = false
    private var keeperReconnecting = false
    private var liveTurnUntilMs = 0L
    private var awaitingHop: AwaitingHop? = null
    private val keeperPolicy = TunnelKeeperPolicy()
    private val laneKeeperPolicy = LaneKeeperPolicy()
    private val engineKeeperPolicy = EngineKeeperPolicy()
    @Volatile private var verifyAfterLaneRestart = false

    @Volatile private var latestToken = ""
    @Volatile private var latestLane: LaneStatus? = null
    @Volatile private var latestEngine: EngineHealth = EngineHealth.UNAVAILABLE
    @Volatile private var resumeNotBeforeMs = 0L
    @Volatile private var resumeBackoffMs = RESUME_RETRY_MS
    @Volatile private var lastHealthText = "Starting guard…"
    @Volatile private var lastNotificationText = ""

    override fun onCreate() {
        super.onCreate()
        mutableRunning.value = true
        createChannel()
        startForegroundCompat(buildNotification("Starting guard…"))
        updateStatus { it.copy(eventStream = "Starting", lastError = null) }
        tunnel = TunnelController.get(this)
        val stateStore = GuardStateStore(EncryptedTextStore(applicationContext, "guard-state.enc", "zh-guard-state"))
        val ledgerStore = EncryptedTextStore(applicationContext, "wall-ledger.enc", "zh-ledger")
        val resumeStore = EncryptedTextStore(applicationContext, "resume.enc", "zh-resume")
        runtime = GuardRuntime(WallLedger(ledgerStore), ResumeQueue(resumeStore), stateStore)
        val now = System.currentTimeMillis()
        val restored = runtime.snapshot(now)
        val restoredState = runtime.state()
        updateStatus {
            it.copy(
                heldCount = restored.held.size,
                resumableCount = runtime.resumable(now).size,
                lastProofAtMs = restored.lastProvenAtMs,
                lastProofSource = restored.lastProvenAddress,
                hopsSpent = restoredState.freeHopsSpent,
                windowResetAtMs = restoredState.windowResetAtMs,
            )
        }
        events = Channel(capacity = 64)
        resumeSignals = Channel(Channel.CONFLATED)
        rotationSignals = Channel(Channel.CONFLATED)
        repairSignals = Channel(Channel.CONFLATED)
        warp = WarpProvider.get(applicationContext)
        orchestrator = RotationOrchestrator(AndroidRotationIo())
        scope.launch { runWallWorker() }
        scope.launch { runResumeWorker() }
        scope.launch { runRotationWorker() }
        scope.launch { runRepairWorker() }
        scope.launch { runWarpCleanupLoop() }
        scope.launch { runSpareKeeperLoop() }
        scope.launch { runTunnelKeeperLoop() }
        scope.launch { runLaneKeeperLoop() }
        scope.launch { runEngineKeeperLoop() }
        scope.launch { runEventStream() }
        scope.launch { runStatusLoop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REPAIR -> repairSignals.trySend(Unit)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (::events.isInitialized) events.close()
        if (::resumeSignals.isInitialized) resumeSignals.close()
        if (::rotationSignals.isInitialized) rotationSignals.close()
        if (::repairSignals.isInitialized) repairSignals.close()
        mutableRunning.value = false
        updateStatus { it.copy(eventStream = "Stopped") }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private suspend fun runStatusLoop() {
        while (scope.isActive) {
            try {
                val token = DeviceIdentity.token(this)
                val lane = LaneClient.laneStatus()
                val engine = EngineClient.health(token)
                // Read the clock after the probes so a fresh proof timestamp is
                // never newer than the tick time that checks it.
                val now = System.currentTimeMillis()
                latestToken = token
                latestLane = lane
                latestEngine = engine
                runtime.tick(now)
                val routeVerified = handleProof(lane, now)
                checkAwaitingHop(lane, now)
                val snapshot = runtime.snapshot(now)
                val resumableCount = runtime.resumable(now).size
                val state = runtime.state()
                val tunnelUp = tunnelUpOrFalse()
                val laneHealthy = lane?.ok == true && lane.mode == "warp" && !lane.paused
                updateStatus {
                    it.copy(
                        heldCount = snapshot.held.size,
                        resumableCount = resumableCount,
                        hopsSpent = state.freeHopsSpent,
                        windowResetAtMs = state.windowResetAtMs,
                        tunnelUp = tunnelUp,
                        laneHealthy = laneHealthy,
                        routeVerified = routeVerified,
                    )
                }
                val up = lane?.ok == true && engine == EngineHealth.READY
                lastHealthText = if (up) {
                    "Engine connected · lane ${lane?.mode}"
                } else {
                    "${engine.label} · lane ${if (lane?.ok == true) "connected" else "unavailable"}"
                }
                // Resume work runs on its own worker so a slow POST can never
                // block health checks, route-proof handling or notifications.
                resumeSignals.trySend(Unit)
                refreshNotification()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                updateStatus { it.copy(lastError = error.message?.take(160) ?: "Guard status check failed") }
                refreshNotification()
            }
            delay(TICK_MS)
        }
    }

    private suspend fun expectedTunnelIpv6OrNull(): String? = try {
        Ipv6Text.normalize(tunnel.expectedIpv6())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun tunnelUpOrFalse(): Boolean = try {
        tunnel.isUp()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private suspend fun handleProof(lane: LaneStatus?, nowMs: Long): Boolean {
        val status = lane ?: return false
        val expected = expectedTunnelIpv6OrNull() ?: return false
        val source = RouteProofGate.verifiedSource(status, expected, nowMs) ?: return false
        val proofAtMs = status.proofAt * 1_000L
        if (runtime.markProven(proofAtMs, source)) {
            updateStatus {
                it.copy(
                    lastProofAtMs = proofAtMs,
                    lastProofSource = source,
                    resumableCount = runtime.resumable(nowMs).size,
                )
            }
        }
        return true
    }

    private suspend fun maybeResume(engine: EngineHealth, lane: LaneStatus?, token: String, nowMs: Long) {
        if (engine != EngineHealth.READY || token.isEmpty()) return
        if (nowMs < resumeNotBeforeMs) return
        if (routeBusy(nowMs)) return
        if (!RouteProofGate.isIdle(lane)) return
        val expected = expectedTunnelIpv6OrNull() ?: return
        if (RouteProofGate.resumableSource(lane, expected, nowMs) == null) return

        // First fresh read: never start network work from a stale tick.
        val first = readLaneOrNull() ?: return
        val firstAt = System.currentTimeMillis()
        if (firstAt < resumeNotBeforeMs) return
        val firstExpected = expectedTunnelIpv6OrNull() ?: return
        val firstSource = RouteProofGate.resumableSource(first, firstExpected, firstAt) ?: return
        if (!tunnelUpOrFalse()) return
        runtime.markProven(first.proofAt * 1_000L, firstSource)
        if (runtime.resumable(firstAt).isEmpty()) return

        val active = try {
            GuardEngineActions.activeSessions(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            postponeResume(firstAt)
            updateStatus { it.copy(lastError = error.message?.take(160) ?: "Could not check active sessions") }
            refreshNotification()
            return
        }

        // Re-check the lane immediately before the POST: the session list call
        // may have taken long enough for a connection to start or a proof to
        // expire. Resume at most one held prompt per cycle so the next replay
        // always sees a fresh idle/proof/active check.
        val finalLane = readLaneOrNull() ?: return
        if (finalLane.proofAt < first.proofAt) return
        val before = System.currentTimeMillis()
        if (before < resumeNotBeforeMs) return
        // Re-read the tunnel address too: a hot swap between the first check
        // and the POST would otherwise validate the proof against an old
        // expected address that is no longer the tunnel's IPv6 identity.
        val finalExpected = expectedTunnelIpv6OrNull() ?: return
        val source = RouteProofGate.resumableSource(finalLane, finalExpected, before) ?: return
        if (!tunnelUpOrFalse()) return
        if (expectedTunnelIpv6OrNull() != finalExpected) return
        runtime.markProven(finalLane.proofAt * 1_000L, source)
        val item = runtime.resumable(before).firstOrNull { it.sessionId !in active } ?: return
        val claimed = synchronized(hopLock) {
            if (rotating || awaitingHop != null || hopRequestedAtMs != 0L || resuming || spareInFlight ||
                keeperReconnecting || System.currentTimeMillis() < liveTurnUntilMs) {
                false
            } else {
                resuming = true
                true
            }
        }
        if (!claimed) return
        var outcome: ResumeOutcome? = null
        try {
            outcome = GuardEngineActions.resume(token, item)
        } finally {
            synchronized(hopLock) {
                if (outcome == ResumeOutcome.RESUMED) {
                    liveTurnUntilMs = System.currentTimeMillis() + LIVE_TURN_LEASE_MS
                }
                resuming = false
            }
        }
        when (outcome) {
            ResumeOutcome.RESUMED -> {
                val done = System.currentTimeMillis()
                runtime.markResumed(listOf(item.sessionId), done)
                resumeBackoffMs = RESUME_RETRY_MS
                resumeNotBeforeMs = done + RESUME_SUCCESS_COOLDOWN_MS
                updateStatus {
                    it.copy(
                        lastResumedAtMs = done,
                        lastResumedSession = item.sessionId,
                        heldCount = runtime.snapshot(done).held.size,
                        resumableCount = runtime.resumable(done).size,
                        lastError = null,
                    )
                }
                refreshNotification()
            }
            ResumeOutcome.DROP -> {
                val done = System.currentTimeMillis()
                runtime.markResumed(listOf(item.sessionId), done)
                resumeBackoffMs = RESUME_RETRY_MS
                updateStatus {
                    it.copy(
                        heldCount = runtime.snapshot(done).held.size,
                        resumableCount = runtime.resumable(done).size,
                        lastError = "Held prompt for ${item.sessionId} was rejected; entry discarded.",
                    )
                }
                refreshNotification()
            }
            ResumeOutcome.RETRY -> {
                val done = System.currentTimeMillis()
                postponeResume(done)
                updateStatus { it.copy(lastError = "Resume of ${item.sessionId} will be retried.") }
                refreshNotification()
            }
        }
    }

    /** A rotation, a resume POST or the lease of a just-resumed turn owns the route. */
    private fun routeBusy(nowMs: Long): Boolean = synchronized(hopLock) {
        rotating || awaitingHop != null || hopRequestedAtMs != 0L || resuming || keeperReconnecting ||
            nowMs < liveTurnUntilMs
    }

    private suspend fun readLaneOrNull(): LaneStatus? = try {
        LaneClient.laneStatus()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun postponeResume(nowMs: Long) {
        resumeNotBeforeMs = nowMs + resumeBackoffMs
        resumeBackoffMs = minOf(resumeBackoffMs * 2, RESUME_MAX_BACKOFF_MS)
    }

    private suspend fun runRepairWorker() {
        for (ignored in repairSignals) {
            try {
                manualRepair()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                updateStatus {
                    it.copy(
                        hopState = "Repair failed: ${error.message?.take(160) ?: "unexpected error"}",
                        lastError = error.message?.take(160) ?: "Repair failed",
                    )
                }
                refreshNotification()
            }
        }
    }

    /**
     * One-tap manual repair: under the same route lock as automatic hops and
     * resumes, disconnect, invalidate proof, register a fresh WARP identity,
     * install/connect its config and request verification. It waits for a
     * fresh proof like a hop but never consumes or resets the policy hop
     * budget. Only runs for an existing WARP tunnel while engine-ready, idle
     * and with no active session.
     */
    private suspend fun manualRepair() {
        val token = DeviceIdentity.token(this)
        if (token.isEmpty()) {
            updateStatus { it.copy(hopState = "Repair deferred: device token unavailable") }
            refreshNotification()
            return
        }
        val engine = try {
            EngineClient.health(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            EngineHealth.UNAVAILABLE
        }
        if (engine != EngineHealth.READY) {
            updateStatus { it.copy(hopState = "Repair deferred: engine is ${engine.label}") }
            refreshNotification()
            return
        }
        if (routeBusy(System.currentTimeMillis())) {
            updateStatus { it.copy(hopState = "Repair deferred: another route change is in progress") }
            refreshNotification()
            return
        }
        val lane = readLaneOrNull()
        if (lane == null || !lane.ok || lane.mode != "warp" || lane.paused || lane.busyConnections != 0L) {
            updateStatus { it.copy(hopState = "Repair deferred: lane must be healthy, idle and in WARP mode") }
            refreshNotification()
            return
        }
        if (expectedTunnelIpv6OrNull() == null) {
            updateStatus { it.copy(hopState = "Repair deferred: no WARP tunnel address is saved") }
            refreshNotification()
            return
        }
        if (!tunnelUpOrFalse()) {
            updateStatus { it.copy(hopState = "Repair deferred: connect the WARP tunnel first") }
            refreshNotification()
            return
        }
        val active = try {
            GuardEngineActions.activeSessions(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            updateStatus { it.copy(hopState = "Repair deferred: could not check active sessions") }
            refreshNotification()
            return
        }
        if (active.isNotEmpty()) {
            updateStatus { it.copy(hopState = "Repair deferred: wait for the active coding session to finish") }
            refreshNotification()
            return
        }
        val recheck = readLaneOrNull()
        if (recheck == null || !recheck.ok || recheck.mode != "warp" || recheck.paused || recheck.busyConnections != 0L) {
            updateStatus { it.copy(hopState = "Repair deferred: lane is no longer idle") }
            refreshNotification()
            return
        }
        if (!tunnelUpOrFalse()) {
            updateStatus { it.copy(hopState = "Repair deferred: tunnel is no longer connected") }
            refreshNotification()
            return
        }
        val claimed = synchronized(hopLock) {
            if (rotating || awaitingHop != null || hopRequestedAtMs != 0L || resuming || spareInFlight ||
                keeperReconnecting || System.currentTimeMillis() < liveTurnUntilMs) {
                false
            } else {
                rotating = true
                true
            }
        }
        if (!claimed) {
            updateStatus { it.copy(hopState = "Repair deferred: another route change is in progress") }
            refreshNotification()
            return
        }
        updateStatus { it.copy(hopState = "Repairing: rotating to a fresh WARP identity…", lastError = null) }
        refreshNotification()
        var nextAwaiting: AwaitingHop? = null
        val outcome = try {
            orchestrator.rotate().also { result ->
                if (result is RotationOutcome.Started) {
                    nextAwaiting = AwaitingHop(
                        result.expectedIpv6,
                        result.startedAtMs,
                        countsHop = false,
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            RotationOutcome.Failed(error.message?.take(160) ?: "Rotation failed")
        } finally {
            synchronized(hopLock) {
                nextAwaiting?.let { awaitingHop = it }
                rotating = false
            }
        }
        when (outcome) {
            is RotationOutcome.Started -> {
                updateStatus {
                    it.copy(
                        hopState = "Repair: awaiting fresh route proof · ${outcome.expectedIpv6}",
                        lastError = null,
                    )
                }
            }
            is RotationOutcome.Failed -> {
                updateStatus {
                    it.copy(
                        hopState = "Repair failed: ${outcome.reason}".take(240),
                        lastError = outcome.reason.take(160),
                    )
                }
            }
        }
        refreshNotification()
    }

    private suspend fun runResumeWorker() {
        for (signal in resumeSignals) {
            try {
                val token = latestToken
                if (token.isNotEmpty()) {
                    maybeResume(latestEngine, latestLane, token, System.currentTimeMillis())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                updateStatus { it.copy(lastError = error.message?.take(160) ?: "Guard resume failed") }
                refreshNotification()
            }
        }
    }

    private fun requestHop(nowMs: Long) {
        synchronized(hopLock) {
            if (hopRequestedAtMs != 0L) return
            hopRequestedAtMs = nowMs
        }
        updateStatus { it.copy(hopState = "Hop queued; waiting for an idle route") }
        refreshNotification()
        rotationSignals.trySend(Unit)
    }

    private suspend fun runRotationWorker() {
        for (ignored in rotationSignals) {
            while (scope.isActive) {
                val pendingAt = synchronized(hopLock) { hopRequestedAtMs }
                if (pendingAt == 0L) break
                val now = System.currentTimeMillis()
                if (now - pendingAt > PENDING_HOP_MAX_AGE_MS) {
                    synchronized(hopLock) {
                        if (hopRequestedAtMs == pendingAt) hopRequestedAtMs = 0L
                    }
                    updateStatus { it.copy(hopState = "Hop request expired while waiting for an idle lane") }
                    refreshNotification()
                    break
                }
                val busy = synchronized(hopLock) { rotating || awaitingHop != null }
                if (busy) break
                if (tryRotateOnce()) break
                delay(ROTATION_RETRY_MS)
            }
        }
    }

    /**
     * Runs one hop only while the engine is ready, lane admission is healthy
     * and idle, the WARP tunnel is up, and no engine session is active.
     * Returns true once the request reached a disposition (started/failed).
     */
    private suspend fun tryRotateOnce(): Boolean {
        val token = DeviceIdentity.token(this)
        if (token.isEmpty()) return false
        val engine = try {
            EngineClient.health(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            EngineHealth.UNAVAILABLE
        }
        if (engine != EngineHealth.READY) return false
        if (routeBusy(System.currentTimeMillis())) return false
        val lane = readLaneOrNull() ?: return false
        if (!lane.ok || lane.mode != "warp" || lane.paused || lane.busyConnections != 0L) return false
        if (expectedTunnelIpv6OrNull() == null) return false
        if (!tunnelUpOrFalse()) return false
        val active = try {
            GuardEngineActions.activeSessions(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        if (active.isNotEmpty()) return false
        // Re-check lane and tunnel immediately before mutating the route.
        val recheck = readLaneOrNull() ?: return false
        if (!recheck.ok || recheck.mode != "warp" || recheck.paused || recheck.busyConnections != 0L) return false
        if (!tunnelUpOrFalse()) return false
        val requestAt = synchronized(hopLock) {
            if (rotating || awaitingHop != null || resuming || spareInFlight || keeperReconnecting ||
                hopRequestedAtMs == 0L || System.currentTimeMillis() < liveTurnUntilMs) {
                return false
            }
            rotating = true
            hopRequestedAtMs
        }
        updateStatus { it.copy(hopState = "Rotating WARP identity…", lastError = null) }
        refreshNotification()
        var nextAwaiting: AwaitingHop? = null
        val outcome = try {
            orchestrator.rotate().also { result ->
                if (result is RotationOutcome.Started) {
                    nextAwaiting = AwaitingHop(result.expectedIpv6, result.startedAtMs)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            RotationOutcome.Failed(error.message?.take(160) ?: "Rotation failed")
        } finally {
            synchronized(hopLock) {
                nextAwaiting?.let { awaitingHop = it }
                rotating = false
            }
        }
        return when (outcome) {
            is RotationOutcome.Started -> {
                synchronized(hopLock) {
                    if (hopRequestedAtMs == requestAt) hopRequestedAtMs = 0L
                }
                updateStatus {
                    it.copy(
                        hopState = "Awaiting fresh route proof · ${outcome.expectedIpv6}",
                        lastError = null,
                    )
                }
                refreshNotification()
                true
            }
            is RotationOutcome.Failed -> {
                runtime.markHopFailed()
                synchronized(hopLock) {
                    if (hopRequestedAtMs == requestAt) hopRequestedAtMs = 0L
                }
                val state = runtime.state()
                updateStatus {
                    it.copy(
                        hopState = outcome.reason.take(240),
                        lastError = outcome.reason.take(160),
                        hopsSpent = state.freeHopsSpent,
                        windowResetAtMs = state.windowResetAtMs,
                    )
                }
                refreshNotification()
                true
            }
        }
    }

    private suspend fun checkAwaitingHop(lane: LaneStatus?, nowMs: Long) {
        val awaiting = synchronized(hopLock) { awaitingHop } ?: return
        val expected = expectedTunnelIpv6OrNull()
        if (expected == null || expected != awaiting.expectedIpv6 || !tunnelUpOrFalse()) {
            finishHopFailure(awaiting, "Tunnel changed or disconnected before the new route was proven.")
            return
        }
        if (HopProof.proven(lane, awaiting.expectedIpv6, awaiting.startedAtMs, nowMs)) {
            val stillAwaiting = synchronized(hopLock) {
                if (awaitingHop == awaiting) {
                    awaitingHop = null
                    true
                } else {
                    false
                }
            }
            if (!stillAwaiting) return
            if (awaiting.countsHop) runtime.markHopOk(nowMs)
            updateStatus {
                it.copy(
                    hopState = (if (awaiting.countsHop) "Route proven · " else "Repair proven · ") +
                        awaiting.expectedIpv6,
                    routeVerified = true,
                    lastError = null,
                )
            }
            refreshNotification()
            scope.launch {
                try {
                    warp.cleanupPending(limit = 2)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Retired identities stay encrypted for the cleanup loop.
                }
                try {
                    maybeReserveSpare()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The keeper loop will retry later.
                }
            }
            val pending = synchronized(hopLock) { hopRequestedAtMs != 0L }
            if (pending) rotationSignals.trySend(Unit)
            return
        }
        if (HopProof.timedOut(awaiting.startedAtMs, nowMs)) {
            finishHopFailure(awaiting, "Timed out waiting for a fresh route proof on the new WARP address.")
        }
    }

    private fun finishHopFailure(awaiting: AwaitingHop, reason: String) {
        val cleared = synchronized(hopLock) {
            if (awaitingHop == awaiting) {
                awaitingHop = null
                true
            } else {
                false
            }
        }
        if (!cleared) return
        if (awaiting.countsHop) runtime.markHopFailed()
        val state = runtime.state()
        updateStatus {
            it.copy(
                hopState = (if (awaiting.countsHop) reason else "Repair failed: $reason").take(240),
                lastError = reason.take(160),
                hopsSpent = state.freeHopsSpent,
                windowResetAtMs = state.windowResetAtMs,
            )
        }
        refreshNotification()
        val pending = synchronized(hopLock) { hopRequestedAtMs != 0L }
        if (pending) rotationSignals.trySend(Unit)
    }

    private suspend fun runWarpCleanupLoop() {
        while (scope.isActive) {
            try {
                warp.cleanupPending(limit = 2)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Retired identities remain encrypted for a bounded later pass.
            }
            delay(WARP_CLEANUP_INTERVAL_MS)
        }
    }

    private suspend fun runSpareKeeperLoop() {
        while (scope.isActive) {
            try {
                maybeReserveSpare()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Never let a background reserve failure stop the guard.
            }
            delay(SPARE_CHECK_MS)
        }
    }

    /**
     * Parks one validated spare identity while the engine is ready, the WARP
     * lane is idle and connected to the expected tunnel address, and no turn
     * is active. Reserving never touches the tunnel or interrupts a request.
     */
    private suspend fun maybeReserveSpare() {
        if (warp.status().spares >= SPARE_TARGET) return
        var claimed = false
        synchronized(hopLock) {
            if (!spareInFlight) {
                spareInFlight = true
                claimed = true
            }
        }
        if (!claimed) return
        try {
            if (warp.status().spares >= SPARE_TARGET) return
            val token = DeviceIdentity.token(this)
            if (token.isEmpty()) return
            val engine = try {
                EngineClient.health(token)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return
            }
            if (engine != EngineHealth.READY) return
            if (routeBusy(System.currentTimeMillis())) return
            val lane = readLaneOrNull() ?: return
            if (!lane.ok || lane.mode != "warp" || lane.paused || lane.busyConnections != 0L) return
            val expected = expectedTunnelIpv6OrNull() ?: return
            if (!tunnelUpOrFalse()) return
            val active = try {
                GuardEngineActions.activeSessions(token)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return
            }
            if (active.isNotEmpty()) return
            // Re-check the route immediately before registering so a turn or
            // rotation that just started is never preempted by reserve work.
            if (routeBusy(System.currentTimeMillis())) return
            val recheck = readLaneOrNull() ?: return
            if (!recheck.ok || recheck.mode != "warp" || recheck.paused || recheck.busyConnections != 0L) return
            if (expectedTunnelIpv6OrNull() != expected || !tunnelUpOrFalse()) return
            try {
                warp.reserveSpare()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                updateStatus { it.copy(lastError = error.message?.take(160) ?: "Could not park a WARP spare.") }
                refreshNotification()
            }
        } finally {
            synchronized(hopLock) { spareInFlight = false }
        }
    }

    private suspend fun runLaneKeeperLoop() {
        while (scope.isActive) {
            try {
                laneKeeperTick()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                setLaneKeeperState(error.message?.take(160) ?: "Lane keeper check failed")
            }
            delay(LANE_CHECK_MS)
        }
    }

    private fun setLaneKeeperState(text: String) {
        val clean = text.take(160)
        if (mutableStatus.value.laneKeeperState == clean) return
        updateStatus { it.copy(laneKeeperState = clean) }
        refreshNotification()
    }

    /**
     * Observes the lane and asks Termux to run the idempotent launcher only
     * after a confirmed outage while the engine is ready and no other route
     * change is in flight. Once the lane answers again, a pending verification
     * is requested for the current WARP tunnel address. It never kills or
     * scans processes and never changes the tunnel or WARP identity.
     */
    private suspend fun laneKeeperTick() {
        val token = DeviceIdentity.token(this)
        val engine = if (token.isEmpty()) {
            EngineHealth.UNAVAILABLE
        } else {
            try {
                EngineClient.health(token)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                EngineHealth.UNAVAILABLE
            }
        }
        val lane = readLaneOrNull()
        val healthy = lane?.ok == true
        val now = System.currentTimeMillis()
        laneKeeperPolicy.observe(healthy, now)
        if (healthy && verifyAfterLaneRestart) {
            verifyAfterLaneRestart = false
            val expected = if (lane?.mode == "warp") expectedTunnelIpv6OrNull() else null
            if (expected != null && tunnelUpOrFalse()) {
                val requested = try {
                    TermuxRelay.verify(this, expected)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                setLaneKeeperState(
                    if (requested) "Lane restarted; route verification requested"
                    else "Lane restarted, but Termux refused the route probe",
                )
            } else {
                setLaneKeeperState("Lane restarted and healthy")
            }
            return
        }
        val eligible = synchronized(hopLock) {
            !rotating && !resuming && !spareInFlight && !keeperReconnecting
        }
        val decision = laneKeeperPolicy.decide(healthy, engine == EngineHealth.READY, eligible, now)
        if (decision.action != LaneKeeperAction.RESTART) {
            setLaneKeeperState(decision.reason)
            return
        }
        verifyAfterLaneRestart = true
        val sent = try {
            TermuxRelay.restartLane(this)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        laneKeeperPolicy.recordAttempt(now)
        setLaneKeeperState(
            if (sent) "Lane unavailable; restart requested in Termux"
            else "Lane unavailable; Termux refused the restart command",
        )
    }

    /**
     * Observes the authenticated engine health. Only a confirmed unreachable
     * engine asks Termux to run the idempotent `serve.sh` with the per-install
     * token; token rejection and an unexpected server on the port are never
     * auto-restarted because `serve.sh` fails closed on those conflicts. It
     * never kills another process or touches the route/tunnel/WARP state.
     */
    private suspend fun engineKeeperTick() {
        val token = DeviceIdentity.token(this)
        if (token.isEmpty()) {
            setEngineKeeperState("Device token unavailable")
            return
        }
        val health = try {
            EngineClient.health(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            EngineHealth.UNAVAILABLE
        }
        val now = System.currentTimeMillis()
        engineKeeperPolicy.observe(health, now)
        val decision = engineKeeperPolicy.decide(health, now)
        if (decision.action != EngineKeeperAction.START_HOST) {
            setEngineKeeperState(decision.reason)
            return
        }
        val sent = try {
            TermuxRelay.startHost(this, token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        engineKeeperPolicy.recordAttempt(now)
        setEngineKeeperState(
            if (sent) "Engine unavailable; start requested in Termux"
            else "Engine unavailable; Termux refused the start command",
        )
    }

    private suspend fun runEngineKeeperLoop() {
        while (scope.isActive) {
            try {
                engineKeeperTick()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                setEngineKeeperState(error.message?.take(160) ?: "Engine keeper check failed")
            }
            delay(ENGINE_CHECK_MS)
        }
    }

    private fun setEngineKeeperState(text: String) {
        val clean = text.take(160)
        if (mutableStatus.value.engineKeeperState == clean) return
        updateStatus { it.copy(engineKeeperState = clean) }
        refreshNotification()
    }

    private suspend fun runTunnelKeeperLoop() {
        while (scope.isActive) {
            try {
                keeperTick()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                updateStatus {
                    it.copy(
                        keeperState = error.message?.take(160) ?: "Tunnel keeper check failed",
                        lastError = error.message?.take(160) ?: "Tunnel keeper check failed",
                    )
                }
                refreshNotification()
            }
            delay(KEEPER_CHECK_MS)
        }
    }

    /** True only when the route is healthy, idle, WARP-mode and has no active session. */
    private suspend fun keeperEligible(token: String, requireTunnelUp: Boolean): Boolean {
        val engine = try {
            EngineClient.health(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        if (engine != EngineHealth.READY) return false
        val lane = readLaneOrNull() ?: return false
        if (!lane.ok || lane.mode != "warp" || lane.paused || lane.busyConnections != 0L) return false
        if (expectedTunnelIpv6OrNull() == null) return false
        if (requireTunnelUp && !tunnelUpOrFalse()) return false
        val active = try {
            GuardEngineActions.activeSessions(token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        return active.isEmpty()
    }

    private suspend fun keeperTick() {
        val snapshot = try {
            tunnel.snapshot()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }
        val now = System.currentTimeMillis()
        val health = TunnelKeeper.evaluate(snapshot.up, snapshot.lastHandshakeAtMs, snapshot.connectedAtMs, now)
        val token = DeviceIdentity.token(this)
        val eligible = token.isNotEmpty() &&
            !routeBusy(System.currentTimeMillis()) &&
            keeperEligible(token, requireTunnelUp = health.state != TunnelHandshake.DOWN)
        val decision = keeperPolicy.decide(health, eligible, now)
        if (decision.action != KeeperAction.RECONNECT) {
            updateStatus { it.copy(keeperState = decision.reason.take(160)) }
            return
        }
        val claimed = synchronized(hopLock) {
            if (rotating || awaitingHop != null || hopRequestedAtMs != 0L || resuming || spareInFlight ||
                keeperReconnecting || System.currentTimeMillis() < liveTurnUntilMs) {
                false
            } else {
                keeperReconnecting = true
                true
            }
        }
        if (!claimed) return
        var connected = false
        var interrupted = false
        var attempted = false
        var error: String? = null
        try {
            // Re-check immediately before touching the tunnel: a session or
            // route change may have started during the health probes.
            if (!keeperEligible(token, requireTunnelUp = health.state != TunnelHandshake.DOWN)) {
                updateStatus { it.copy(keeperState = "Keeper repair deferred: route no longer idle") }
                return
            }
            val expected = expectedTunnelIpv6OrNull()
            if (expected == null) {
                error = "Tunnel has no canonical IPv6 address"
            } else {
                attempted = true
                val invalidated = try {
                    TermuxRelay.control(this, "invalidate-proof")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (!invalidated) {
                    error = "Termux refused to invalidate the route proof"
                } else {
                    try {
                        tunnel.disconnect()
                        interrupted = true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = failure.message?.take(160) ?: "Could not disconnect the tunnel"
                    }
                    if (error == null) {
                        try {
                            tunnel.connect()
                            connected = true
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            error = failure.message?.take(160) ?: "Could not reconnect the tunnel"
                        }
                    }
                    if (connected) {
                        val verifyRequested = try {
                            TermuxRelay.verify(this, expected)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            false
                        }
                        if (!verifyRequested) {
                            error = "Tunnel reconnected, but Termux refused the route probe"
                        }
                    }
                }
            }
        } finally {
            synchronized(hopLock) { keeperReconnecting = false }
            if (attempted) {
                keeperPolicy.recordAttempt(System.currentTimeMillis(), recoveryFailed = interrupted && !connected)
                val state = when {
                    connected && error == null -> "Tunnel reconnected after a stale handshake; waiting for proof"
                    connected -> error ?: "Tunnel reconnected"
                    else -> error ?: "Tunnel repair failed"
                }
                updateStatus {
                    it.copy(
                        keeperState = state.take(160),
                        lastError = error?.take(160),
                    )
                }
                refreshNotification()
            }
        }
    }

    private inner class AndroidRotationIo : RotationIo {
        override suspend fun registerFresh(): WarpIdentity = warp.registerFresh()
        override suspend fun expectedIpv6(): String? = tunnel.expectedIpv6()
        override suspend fun disconnect() { tunnel.disconnect() }
        override suspend fun importConfig(text: String) { tunnel.importConfig(text) }
        override suspend fun connect() { tunnel.connect() }
        override suspend fun invalidateProof() {
            check(TermuxRelay.control(this@GuardService, "invalidate-proof")) {
                "Termux command permission is required"
            }
        }
        override suspend fun requestVerify(ipv6: String): Boolean = TermuxRelay.verify(this@GuardService, ipv6)
    }

    private suspend fun runEventStream() {
        var backoff = 1_000L
        while (scope.isActive) {
            val token = DeviceIdentity.token(this)
            val health = EngineClient.health(token)
            if (health != EngineHealth.READY) {
                updateStatus { it.copy(eventStream = "Waiting for engine") }
                delay(HEALTH_RETRY_MS)
                continue
            }
            val startedAt = System.currentTimeMillis()
            try {
                EngineEventStream.watch(
                    token,
                    onOpen = { updateStatus { it.copy(eventStream = "Connected", lastError = null) } },
                ) { frame ->
                    val event = GuardEventParser.parseFrame(frame) ?: return@watch
                    updateStatus { it.copy(lastEventAtMs = System.currentTimeMillis()) }
                    if (!events.trySend(event).isSuccess) {
                        updateStatus { it.copy(lastError = "Guard event queue is full; a wall frame was dropped.") }
                    }
                }
                updateStatus { it.copy(eventStream = "Reconnecting") }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                updateStatus {
                    it.copy(
                        eventStream = "Reconnecting",
                        lastError = error.message?.take(160) ?: "Engine event stream disconnected",
                    )
                }
            }
            val aliveMs = System.currentTimeMillis() - startedAt
            backoff = if (aliveMs >= STABLE_STREAM_MS) 1_000L else minOf(backoff * 2, MAX_BACKOFF_MS)
            delay(backoff)
        }
    }

    private suspend fun runWallWorker() {
        for (event in events) {
            try {
                val now = System.currentTimeMillis()
                val outcome = runtime.onWall(event, now) ?: continue
                val decision = outcome.decision
                var held = false
                var note: String? = null
                if (event.wall.kind == WallKind.FREE) {
                    val sessionId = event.sessionId
                    if (sessionId == null) {
                        note = "Free-limit wall had no session id; no prompt was held."
                    } else {
                        // Capture the tunnel address at wall time, before the
                        // prompt fetch, so a concurrent config change cannot
                        // mislabel which address hit the limit.
                        val lane = try {
                            LaneClient.laneStatus()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                        val address = if (lane?.mode == "warp" && tunnelUpOrFalse()) {
                            expectedTunnelIpv6OrNull()
                        } else {
                            null
                        }
                        if (address == null) {
                            note = "Free-limit prompt was not held (WARP lane or tunnel unavailable)."
                        } else {
                            val prompt = try {
                                GuardEngineActions.latestPrompt(DeviceIdentity.token(this), sessionId)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                null
                            }
                            if (prompt != null) {
                                held = runtime.hold(event, prompt, address, now)
                                if (!held) note = "Free-limit prompt was not held (invalid session data)."
                            } else {
                                note = "Free-limit prompt was not held (attachments, unknown message shape, or unavailable)."
                            }
                        }
                    }
                }
                when (decision.action) {
                    GuardAction.HOP -> requestHop(now)
                    GuardAction.PAUSE -> synchronized(hopLock) {
                        if (!rotating) hopRequestedAtMs = 0L
                    }
                    else -> {}
                }
                val state = runtime.state()
                updateStatus {
                    it.copy(
                        wallType = event.wall.kind.wire,
                        decision = decision.action.wire,
                        reason = decision.reason.take(240),
                        wallCount = it.wallCount + 1,
                        lastHeldAtMs = if (held) now else it.lastHeldAtMs,
                        heldCount = runtime.snapshot(now).held.size,
                        resumableCount = runtime.resumable(now).size,
                        hopsSpent = state.freeHopsSpent,
                        windowResetAtMs = state.windowResetAtMs,
                        decisionUntilMs = decision.untilMs,
                        lastError = note ?: it.lastError,
                    )
                }
                refreshNotification()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                updateStatus { it.copy(lastError = error.message?.take(160) ?: "Guard event handling failed") }
                refreshNotification()
            }
        }
    }

    @Synchronized
    private fun refreshNotification() {
        val s = mutableStatus.value
        val text = buildString {
            if (s.wallType != null) {
                append("Guard: ").append(s.wallType).append(" wall · ").append(s.decision ?: "idle")
                append(" · held ").append(s.heldCount)
                if (s.resumableCount > 0) append(" (").append(s.resumableCount).append(" ready)")
            } else if (!s.lastError.isNullOrBlank()) {
                append("Guard: ").append(s.lastError.take(90))
            } else {
                append(lastHealthText)
            }
        }
        if (text == lastNotificationText) return
        lastNotificationText = text
        runCatching { updateNotification(text) }
    }

    private fun hopActiveNow(): Boolean = synchronized(hopLock) {
        rotating || awaitingHop != null || hopRequestedAtMs != 0L
    }

    private fun updateStatus(block: (GuardRuntimeStatus) -> GuardRuntimeStatus) {
        mutableStatus.update { current ->
            val next = block(current)
            val hopActive = hopActiveNow()
            val now = System.currentTimeMillis()
            val card = GuardCardBuilder.build(
                GuardCardInput(
                    watching = mutableRunning.value,
                    routeVerified = next.routeVerified,
                    tunnelUp = next.tunnelUp,
                    laneHealthy = next.laneHealthy,
                    wallType = next.wallType,
                    decision = next.decision,
                    reason = next.reason,
                    decisionUntilMs = next.decisionUntilMs,
                    hopActive = hopActive,
                    hopState = next.hopState,
                    keeperState = next.keeperState,
                    laneKeeperState = next.laneKeeperState,
                    heldCount = next.heldCount,
                    resumableCount = next.resumableCount,
                    hopsSpent = next.hopsSpent,
                    lastError = next.lastError,
                ),
                now,
            )
            next.copy(hopActive = hopActive, card = card)
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Guard", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("ZH Code")
            .setContentText(text)
            .setOngoing(true)
        return builder.build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        const val ACTION_STOP = "dev.zhcode.app.action.STOP_GUARD"
        const val ACTION_REPAIR = "dev.zhcode.app.action.REPAIR_ROUTE"
        private val mutableRunning = MutableStateFlow(false)
        val running = mutableRunning.asStateFlow()
        private val mutableStatus = MutableStateFlow(GuardRuntimeStatus())
        val status = mutableStatus.asStateFlow()
        private const val CHANNEL_ID = "zh_guard"
        private const val NOTIFICATION_ID = 1
        private const val TICK_MS = 3_000L
        private const val HEALTH_RETRY_MS = 3_000L
        private const val STABLE_STREAM_MS = 15_000L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val RESUME_RETRY_MS = 15_000L
        private const val RESUME_MAX_BACKOFF_MS = 120_000L
        private const val RESUME_SUCCESS_COOLDOWN_MS = 10_000L
        private const val ROTATION_RETRY_MS = 5_000L
        private const val PENDING_HOP_MAX_AGE_MS = 300_000L
        private const val WARP_CLEANUP_INTERVAL_MS = 300_000L
        private const val SPARE_CHECK_MS = 30_000L
        private const val SPARE_TARGET = 1
        private const val KEEPER_CHECK_MS = 15_000L
        private const val LANE_CHECK_MS = 10_000L
        private const val ENGINE_CHECK_MS = 15_000L
        private const val LIVE_TURN_LEASE_MS = 30_000L

        fun start(context: Context) {
            launch(context, Intent(context, GuardService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GuardService::class.java))
        }

        /** Starts the foreground guard if needed and requests a manual repair. */
        fun repair(context: Context) {
            launch(context, Intent(context, GuardService::class.java).setAction(ACTION_REPAIR))
        }

        private fun launch(context: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
