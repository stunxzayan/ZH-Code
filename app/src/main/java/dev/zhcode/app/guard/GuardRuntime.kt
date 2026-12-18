package dev.zhcode.app.guard

data class WallOutcome(val event: GuardWallEvent, val decision: GuardDecision)

/**
 * Pure guard runtime: dedupes wall events, applies the bounded policy,
 * persists state, and only holds prompts that can be released by a newer
 * route proof for a different tunnel address.
 */
class GuardRuntime(
    private val ledger: WallLedger,
    private val resume: ResumeQueue,
    private val store: GuardStateStore,
    val policy: GuardPolicy = GuardPolicy(store.load()),
) {
    @Synchronized
    fun onWall(event: GuardWallEvent, nowMs: Long): WallOutcome? {
        if (!ledger.claim(event, nowMs)) return null
        val decision = policy.onWall(event.wall, nowMs)
        store.save(policy.state)
        return WallOutcome(event, decision)
    }

    @Synchronized
    fun hold(event: GuardWallEvent, prompt: String, address: String?, nowMs: Long): Boolean {
        if (event.wall.kind != WallKind.FREE) return false
        val sessionId = event.sessionId ?: return false
        if (!HELD_SESSION_ID.matches(sessionId)) return false
        if (!HELD_WALL_TYPE.matches(event.wall.kind.wire)) return false
        if (prompt.isBlank() || prompt.length > ResumeQueue.MAX_PROMPT_CHARS) return false
        if (nowMs <= 0L) return false
        val heldAddress = address?.let(Ipv6Text::normalize) ?: return false
        return runCatching {
            resume.hold(
                sessionId = sessionId,
                prompt = prompt,
                wallType = event.wall.kind.wire,
                nowMs = nowMs,
                assistantMessageId = event.assistantMessageId,
                address = heldAddress,
            )
        }.getOrDefault(false)
    }

    @Synchronized
    fun tick(nowMs: Long): Boolean {
        if (!policy.poll(nowMs)) return false
        store.save(policy.state)
        return true
    }

    @Synchronized
    fun markHopOk(nowMs: Long) {
        policy.onHopOk(nowMs)
        store.save(policy.state)
    }

    @Synchronized
    fun markHopFailed() {
        policy.onHopFailed()
        store.save(policy.state)
    }

    @Synchronized
    fun markProven(atMs: Long, source: String): Boolean = resume.markProven(atMs, source)

    @Synchronized
    fun resumable(nowMs: Long): List<HeldPrompt> = resume.resumable(nowMs)

    @Synchronized
    fun markResumed(sessionIds: Collection<String>, nowMs: Long) {
        resume.markResumed(sessionIds, nowMs)
    }

    @Synchronized
    fun snapshot(nowMs: Long): ResumeQueue.Snapshot = resume.snapshot(nowMs)

    @Synchronized
    fun state(): GuardState = policy.state.copy()
}
