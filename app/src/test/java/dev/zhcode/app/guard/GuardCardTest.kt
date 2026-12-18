package dev.zhcode.app.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardCardTest {
    private val now = 1_800_000_000_000L

    private fun input(
        watching: Boolean = true,
        routeVerified: Boolean = true,
        tunnelUp: Boolean = true,
        laneHealthy: Boolean = true,
        wallType: String? = null,
        decision: String? = null,
        reason: String = "",
        decisionUntilMs: Long = 0L,
        hopActive: Boolean = false,
        hopState: String = "",
        keeperState: String = "",
        laneKeeperState: String = "",
        heldCount: Int = 0,
        resumableCount: Int = 0,
        hopsSpent: Int = 0,
        lastError: String? = null,
    ) = GuardCardInput(
        watching = watching,
        routeVerified = routeVerified,
        tunnelUp = tunnelUp,
        laneHealthy = laneHealthy,
        wallType = wallType,
        decision = decision,
        reason = reason,
        decisionUntilMs = decisionUntilMs,
        hopActive = hopActive,
        hopState = hopState,
        keeperState = keeperState,
        laneKeeperState = laneKeeperState,
        heldCount = heldCount,
        resumableCount = resumableCount,
        hopsSpent = hopsSpent,
        lastError = lastError,
    )

    @Test fun stoppedGuardIsParkedWithStartAction() {
        val card = GuardCardBuilder.build(input(watching = false), now)
        assertEquals(GuardPosture.PARKED, card.posture)
        assertEquals("Parked · guard stopped", card.headline)
        assertTrue(card.nextAction.contains("Start the watchdog"))
        assertEquals("No wall", card.wallTypeLabel)
    }

    @Test fun verifiedIdleRouteIsSolid() {
        val card = GuardCardBuilder.build(input(), now)
        assertEquals(GuardPosture.SOLID, card.posture)
        assertEquals("Solid · route verified", card.headline)
        assertTrue(card.nextAction.contains("keep working"))
        assertEquals("No wall", card.wallTypeLabel)
    }

    @Test fun solidCardMentionsHeldPromptAndResume() {
        val waiting = GuardCardBuilder.build(input(heldCount = 1), now)
        assertEquals(GuardPosture.SOLID, waiting.posture)
        assertTrue(waiting.nextAction.contains("held prompt waits"))

        val ready = GuardCardBuilder.build(input(heldCount = 1, resumableCount = 1), now)
        assertEquals(GuardPosture.SOLID, ready.posture)
        assertTrue(ready.nextAction.contains("resumes"))
    }

    @Test fun activeHopIsRunway() {
        val card = GuardCardBuilder.build(
            input(
                routeVerified = false,
                hopActive = true,
                hopState = "Rotating WARP identity…",
                wallType = "free",
                reason = "free limit on this address - hopping 1 of 2",
            ),
            now,
        )
        assertEquals(GuardPosture.RUNWAY, card.posture)
        assertEquals("Runway · changing route", card.headline)
        assertEquals("Rotating WARP identity…", card.reason)
        assertEquals("Free wall", card.wallTypeLabel)
        assertTrue(card.nextAction.contains("fresh route proof"))
    }

    @Test fun futurePauseAndCooldownCountDown() {
        val pause = GuardCardBuilder.build(
            input(
                routeVerified = false,
                wallType = "free",
                decision = "pause",
                reason = "free limit: 2 hops already spent",
                decisionUntilMs = now + 125_000L,
            ),
            now,
        )
        assertEquals(GuardPosture.PARKED, pause.posture)
        assertEquals("Parked · waiting", pause.headline)
        assertTrue(pause.nextAction.contains("2m05s"))
        assertTrue(pause.reason.contains("2 hops already spent"))

        val cooldown = GuardCardBuilder.build(
            input(
                routeVerified = false,
                wallType = "free",
                decision = "wait",
                reason = "wall noted - waiting out rotation cooldown",
                decisionUntilMs = now + 45_000L,
            ),
            now,
        )
        assertEquals(GuardPosture.PARKED, cooldown.posture)
        assertTrue(cooldown.nextAction.contains("45s"))
        assertTrue(cooldown.nextAction.contains("rotation cooldown"))
    }

    @Test fun accountWidePauseHasNoRotationHint() {
        val card = GuardCardBuilder.build(
            input(
                routeVerified = false,
                wallType = "budget",
                decision = "pause",
                reason = "budget limit is not address-scoped - rotation would not help",
            ),
            now,
        )
        assertEquals(GuardPosture.PARKED, card.posture)
        assertEquals("Budget wall", card.wallTypeLabel)
        assertTrue(card.nextAction.contains("rotation will not help"))
    }

    @Test fun expiredWaitFallsBackToRouteReadiness() {
        val card = GuardCardBuilder.build(
            input(
                wallType = "free",
                decision = "wait",
                decisionUntilMs = now - 1_000L,
            ),
            now,
        )
        assertEquals(GuardPosture.SOLID, card.posture)
    }

    @Test fun unverifiedRouteExplainsExactNextStep() {
        val down = GuardCardBuilder.build(
            input(tunnelUp = false, routeVerified = false, heldCount = 1),
            now,
        )
        assertEquals(GuardPosture.PARKED, down.posture)
        assertEquals("Parked · route not ready", down.headline)
        assertTrue(down.nextAction.startsWith("Connect the WARP tunnel."))
        assertTrue(down.nextAction.contains("Held prompt waits"))

        val lane = GuardCardBuilder.build(
            input(laneHealthy = false, routeVerified = false, keeperState = "Handshake stale"),
            now,
        )
        assertEquals("Handshake stale", lane.reason)
        assertTrue(lane.nextAction.contains("WARP mode"))

        val unverified = GuardCardBuilder.build(
            input(routeVerified = false),
            now,
        )
        assertEquals(GuardPosture.PARKED, unverified.posture)
        assertTrue(unverified.nextAction.contains("Request egress verification"))
        assertTrue(unverified.nextAction.contains("handshake alone is not proof"))
    }

    @Test fun laneRestartIsExplainedOnParkedCard() {
        val restarting = GuardCardBuilder.build(
            input(
                laneHealthy = false,
                routeVerified = false,
                laneKeeperState = "Lane unavailable; restarting the Termux lane",
            ),
            now,
        )
        assertEquals(GuardPosture.PARKED, restarting.posture)
        assertEquals("Lane unavailable; restarting the Termux lane", restarting.reason)
        assertTrue(restarting.nextAction.contains("Termux lane restart"))

        val waiting = GuardCardBuilder.build(
            input(
                laneHealthy = false,
                routeVerified = false,
                laneKeeperState = "Lane unavailable; confirming outage",
            ),
            now,
        )
        assertTrue(waiting.reason.contains("confirming outage"))
        assertTrue(waiting.nextAction.contains("Lane card"))
    }

    @Test fun wallLabelsAreBoundedAndReadable() {
        assertEquals("Free wall", GuardCardBuilder.wallLabel("free"))
        assertEquals("ChatGPT wall", GuardCardBuilder.wallLabel("chatgpt"))
        assertEquals("Custom wall", GuardCardBuilder.wallLabel("custom"))
        assertEquals("No wall", GuardCardBuilder.wallLabel(null))
        assertEquals("No wall", GuardCardBuilder.wallLabel("  "))
        val long = GuardCardBuilder.wallLabel("a".repeat(80))
        assertEquals("A".repeat(1) + ("a".repeat(15)) + " wall", long)
    }
}
