package dev.zhcode.app.guard

enum class GuardPosture(val wire: String, val label: String) {
    SOLID("solid", "Solid"),
    PARKED("parked", "Parked"),
    RUNWAY("runway", "Runway"),
}

data class GuardCard(
    val posture: GuardPosture,
    val headline: String,
    val wallType: String?,
    val wallTypeLabel: String,
    val reason: String,
    val nextAction: String,
)

data class GuardCardInput(
    val watching: Boolean = false,
    val routeVerified: Boolean = false,
    val tunnelUp: Boolean = false,
    val laneHealthy: Boolean = false,
    val wallType: String? = null,
    val decision: String? = null,
    val reason: String = "",
    val decisionUntilMs: Long = 0L,
    val hopActive: Boolean = false,
    val hopState: String = "",
    val keeperState: String = "",
    val laneKeeperState: String = "",
    val heldCount: Int = 0,
    val resumableCount: Int = 0,
    val hopsSpent: Int = 0,
    val lastError: String? = null,
)

/**
 * Pure projection of measured guard state into a single card:
 * `solid` (verified route, nothing to do), `parked` (waiting on a wall,
 * cooldown, or an unverified route) or `runway` (a hop is queued/in flight).
 * Every field is derived from provided measurements; no clock, I/O or
 * Android dependency is used beyond the supplied `nowMs`.
 */
object GuardCardBuilder {
    fun build(input: GuardCardInput, nowMs: Long): GuardCard {
        val wallLabel = wallLabel(input.wallType)
        if (!input.watching) {
            val reason = input.lastError?.takeIf { it.isNotBlank() }
                ?: "Watchdog is off; walls and route proof are not being watched."
            return GuardCard(
                posture = GuardPosture.PARKED,
                headline = "Parked · guard stopped",
                wallType = input.wallType,
                wallTypeLabel = wallLabel,
                reason = reason.take(240),
                nextAction = "Start the watchdog to watch walls and route proof.",
            )
        }

        if (input.hopActive) {
            val reason = input.hopState.takeIf { it.isNotBlank() }
                ?: input.reason.takeIf { it.isNotBlank() }
                ?: "Switching to a fresh WARP address."
            return GuardCard(
                posture = GuardPosture.RUNWAY,
                headline = "Runway · changing route",
                wallType = input.wallType,
                wallTypeLabel = wallLabel,
                reason = reason.take(240),
                nextAction = "Wait for a fresh route proof before starting another turn.",
            )
        }

        val waiting = input.decision == "wait" || input.decision == "pause"
        val until = input.decisionUntilMs
        val waitActive = waiting && (until == 0L || until > nowMs) &&
            (until > 0L || input.wallType != null)
        if (waitActive) {
            val action = when {
                input.decision == "wait" && until > nowMs ->
                    "Wait ${waitText(until - nowMs)} for the rotation cooldown."
                input.decision == "wait" ->
                    "Rotation cooldown finished; the next request can proceed."
                until > nowMs ->
                    "Wait ${waitText(until - nowMs)} before retrying."
                else ->
                    "Switch model or wait for the account reset; rotation will not help."
            }
            val fallback = when (input.decision) {
                "wait" -> "Wall noted; waiting for the rotation cooldown."
                else -> "Wall is not address-scoped; rotation would not help."
            }
            return GuardCard(
                posture = GuardPosture.PARKED,
                headline = "Parked · waiting",
                wallType = input.wallType,
                wallTypeLabel = wallLabel,
                reason = input.reason.takeIf { it.isNotBlank() }?.take(240) ?: fallback,
                nextAction = action,
            )
        }

        if (input.routeVerified && input.tunnelUp && input.laneHealthy) {
            val next = when {
                input.resumableCount > 0 ->
                    "No action needed; the held prompt resumes when the route is idle."
                input.heldCount > 0 ->
                    "No action needed; the held prompt waits for a fresh proven address."
                else -> "No action needed - keep working."
            }
            return GuardCard(
                posture = GuardPosture.SOLID,
                headline = "Solid · route verified",
                wallType = input.wallType,
                wallTypeLabel = wallLabel,
                reason = input.reason.takeIf { it.isNotBlank() }?.take(240)
                    ?: "Fresh WARP proof matches the tunnel address.",
                nextAction = next,
            )
        }

        val reason = when {
            input.wallType != null && input.reason.isNotBlank() -> input.reason
            !input.laneHealthy && input.laneKeeperState.isNotBlank() -> input.laneKeeperState
            input.keeperState.isNotBlank() -> input.keeperState
            input.lastError?.isNotBlank() == true -> input.lastError
            else -> "Route is not verified."
        }
        val next = when {
            !input.tunnelUp -> "Connect the WARP tunnel."
            !input.laneHealthy -> when {
                input.laneKeeperState.contains("restart", ignoreCase = true) ->
                    "Wait for the Termux lane restart, then verify the route."
                input.laneKeeperState.isNotBlank() ->
                    "Check the Lane card; the guard is watching the Termux lane."
                else -> "Start the lane in WARP mode and check for errors."
            }
            !input.routeVerified -> "Request egress verification; a handshake alone is not proof."
            else -> "Check the guard diagnostics."
        }
        val withHeld = if (input.heldCount > 0 && input.resumableCount == 0) {
            "$next Held prompt waits for a fresh proven address."
        } else {
            next
        }
        return GuardCard(
            posture = GuardPosture.PARKED,
            headline = "Parked · route not ready",
            wallType = input.wallType,
            wallTypeLabel = wallLabel,
            reason = reason.take(240),
            nextAction = withHeld,
        )
    }

    fun wallLabel(wallType: String?): String {
        if (wallType.isNullOrBlank()) return "No wall"
        val known = when (wallType) {
            "free" -> "Free wall"
            "go" -> "Go wall"
            "budget" -> "Budget wall"
            "workspace" -> "Workspace wall"
            "rate" -> "Rate wall"
            "chatgpt" -> "ChatGPT wall"
            "other" -> "Other wall"
            else -> null
        }
        if (known != null) return known
        val cleaned = wallType.take(16)
        return cleaned.replaceFirstChar { it.uppercase() } + " wall"
    }
}
