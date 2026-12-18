package dev.zhcode.app.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class GuardPolicyTest {
    @Test fun freeTextAndTypedErrorAreRecognized() {
        val plain = WallParser.classify("Free usage limit reached. Try again later.")
        assertNotNull(plain)
        assertEquals(WallKind.FREE, plain!!.kind)
        assertTrue(plain.addressScoped)
        assertEquals("free", plain.kind.wire)

        val typed = WallParser.classifyJson(
            """{"type":"session.error","properties":{"error":{"name":"FreeUsageLimitError","message":"limit"}}}""",
            429,
        )
        assertNotNull(typed)
        assertEquals(WallKind.FREE, typed!!.kind)
        assertEquals(429, typed.status)
    }

    @Test fun specificKindsAndChatGptAreClassified() {
        val budget = WallParser.classifyResponse(
            """{"error":{"message":"You've reached the spend limit for this model. Switch models to keep going."}}""",
        )
        assertEquals(WallKind.BUDGET, budget!!.kind)
        assertTrue(budget.perModel)
        assertFalse(budget.addressScoped)

        val go = WallParser.classify("GoUsageLimitError: monthly cap reached")
        assertEquals(WallKind.GO, go!!.kind)

        val chatgpt = WallParser.classifyResponse("""{"error":{"message":"ChatGPT subscription limit reached"}}""")
        assertEquals(WallKind.CHATGPT, chatgpt!!.kind)
        assertFalse(chatgpt.addressScoped)

        val workspace = WallParser.classify("Workspace usage limit reached. Model use is paused.")
        assertEquals(WallKind.WORKSPACE, workspace!!.kind)

        val rate = WallParser.classify("rate limit exceeded")
        assertEquals(WallKind.RATE, rate!!.kind)

        val other = WallParser.classify("This requires more credits")
        assertEquals(WallKind.OTHER, other!!.kind)
    }

    @Test fun ordinaryErrorAndGarbageAreNotWalls() {
        assertNull(WallParser.classify("Connection reset by peer"))
        assertNull(WallParser.classify(""))
        assertNull(WallParser.classifyResponse("""{"error":{"message":"invalid api key"}}"""))
        assertNull(WallParser.classifyJson("not json"))
        assertNull(WallParser.classifyJson("""{"error":42}"""))
        assertNull(WallParser.classifyResponse(JSON_NUMBER))
    }

    @Test fun providerQuotaBodiesAndBudgetCoverageAreClassified() {
        val freeBody = WallParser.classifyJson(
            """{"type":"provider.quota","message":"x","response":{"body":"{\"error\":{\"type\":\"FreeUsageLimitError\"}}"}}""",
            429,
        )!!
        assertEquals(WallKind.FREE, freeBody.kind)
        assertTrue(freeBody.addressScoped)
        assertEquals(429, freeBody.status)

        val budgetBody = WallParser.classifyJson(
            """{"type":"provider.quota","message":"x","response":{"body":"{\"coverage\":\"models\",\"type\":\"BudgetLimitError\"}"}}""",
        )!!
        assertEquals(WallKind.BUDGET, budgetBody.kind)
        assertTrue(budgetBody.perModel)
        assertFalse(budgetBody.addressScoped)

        val accountBudgetBody = WallParser.classifyJson(
            """{"type":"provider.quota","message":"x","response":{"body":"{\"type\":\"BudgetLimitError\"}"}}""",
        )!!
        assertEquals(WallKind.BUDGET, accountBudgetBody.kind)
        assertFalse(accountBudgetBody.perModel)

        val goBody = WallParser.classifyJson(
            """{"type":"provider.quota","message":"x","response":{"body":"{\"error\":{\"type\":\"GoUsageLimitError\"}}"}}""",
        )!!
        assertEquals(WallKind.GO, goBody.kind)
        assertFalse(goBody.addressScoped)

        val bareQuota = WallParser.classifyJson("""{"type":"provider.quota","message":"x"}""")!!
        assertEquals(WallKind.OTHER, bareQuota.kind)
        assertFalse(bareQuota.addressScoped)

        // The body signature takes precedence over a contradictory wrapper type.
        val bodyWins = WallParser.classifyJson(
            """{"type":"provider.free-limit","message":"x","response":{"body":"{\"type\":\"BudgetLimitError\"}"}}""",
        )!!
        assertEquals(WallKind.BUDGET, bodyWins.kind)

        val coverageText = WallParser.classify(
            """{"coverage":"models","type":"BudgetLimitError"}""",
        )!!
        assertEquals(WallKind.BUDGET, coverageText.kind)
        assertTrue(coverageText.perModel)
    }

    @Test fun retryAfterBecomesAccountWideOnlyWhenLongEnough() {
        val long = WallParser.classifyJson("""{"error":{"message":"Free usage limit reached","retryAfter":3600}}""")
        assertEquals(3_600_000L, long!!.retryAfterMs)
        assertTrue(long.accountWide)

        val nestedList = WallParser.classifyJson(
            """[{"error":{"message":"Free usage limit reached","retryAfter":3600}}]""",
        )
        assertEquals(WallKind.FREE, nestedList!!.kind)
        assertEquals(3_600_000L, nestedList.retryAfterMs)
        assertTrue(nestedList.accountWide)

        val short = WallParser.classifyJson(
            """{"error":{"message":"Free usage limit reached","retryAfterMs":30000}}""",
        )
        assertEquals(30_000L, short!!.retryAfterMs)
        assertFalse(short.accountWide)

        val zero = WallParser.classifyJson(
            """{"error":{"message":"Free usage limit reached","retryAfterMs":0}}""",
        )
        assertNotNull(zero)
        assertNull(zero!!.retryAfterMs)
        assertFalse(zero.accountWide)
    }

    @Test fun twoHopsThenPause() {
        val policy = GuardPolicy()
        val free = Wall(WallKind.FREE, "free")
        val now = 1_000_000L

        val first = policy.onWall(free, now)
        assertEquals(GuardAction.HOP, first.action)
        policy.onHopOk(now)

        val waiting = policy.onWall(free, now + 10_000L)
        assertEquals(GuardAction.WAIT, waiting.action)
        assertEquals(now + COOLDOWN_MS, waiting.untilMs)

        val second = policy.onWall(free, now + COOLDOWN_MS)
        assertEquals(GuardAction.HOP, second.action)
        assertTrue(second.reason.contains("2 of 2"))
        policy.onHopOk(now + COOLDOWN_MS)

        val third = policy.onWall(free, now + 2 * COOLDOWN_MS)
        assertEquals(GuardAction.PAUSE, third.action)
        assertEquals(now + 2 * COOLDOWN_MS + 15_000L, third.untilMs)
        assertTrue(policy.paused(now + 2 * COOLDOWN_MS + 1))
        assertEquals(2, policy.state.freeHopsSpent)
    }

    @Test fun accountWidePausesQuicklyAndEscalatesLadder() {
        val policy = GuardPolicy()
        val wall = Wall(WallKind.FREE, "account", retryAfterMs = 3_600_000L)
        val now = 5_000_000L

        assertEquals(GuardAction.HOP, policy.onWall(wall, now).action)
        policy.onHopOk(now)
        assertEquals(GuardAction.HOP, policy.onWall(wall, now + COOLDOWN_MS).action)
        policy.onHopOk(now + COOLDOWN_MS)

        val third = policy.onWall(wall, now + 2 * COOLDOWN_MS)
        assertEquals(GuardAction.PAUSE, third.action)
        assertEquals(now + 2 * COOLDOWN_MS + 15_000L, third.untilMs)
        assertTrue(third.untilMs <= now + 2 * COOLDOWN_MS + FREE_WALL_PAUSE_CAP_MS)
        assertEquals(1, policy.state.rungsTaken)

        val blocked = policy.onWall(wall, now + 2 * COOLDOWN_MS + 1)
        assertEquals(GuardAction.WAIT, blocked.action)
        assertTrue(blocked.reason.startsWith("paused for"))

        // Once the pause expires, the next wall moves to the next ladder rung.
        val afterPause = third.untilMs
        val fourth = policy.onWall(wall, afterPause)
        assertEquals(GuardAction.PAUSE, fourth.action)
        assertEquals(afterPause + 60_000L, fourth.untilMs)
    }

    @Test fun nonAddressWallsNeverHop() {
        val kinds = listOf(
            WallKind.GO, WallKind.BUDGET, WallKind.WORKSPACE,
            WallKind.RATE, WallKind.CHATGPT, WallKind.OTHER,
        )
        for (kind in kinds) {
            val decision = GuardPolicy().onWall(Wall(kind, "wall"), 123_456L)
            assertEquals(kind.name, GuardAction.PAUSE, decision.action)
            assertEquals(0L, decision.untilMs)
            assertTrue(decision.reason.contains("not address-scoped"))
        }
        val perModel = Wall(WallKind.BUDGET, "spend", perModel = true)
        assertEquals(GuardAction.PAUSE, GuardPolicy().onWall(perModel, 1_000L).action)
    }

    @Test fun newWindowResetsCountsAndPause() {
        val policy = GuardPolicy()
        val free = Wall(WallKind.FREE, "free")
        val now = 1_000L
        policy.onWall(free, now)
        policy.onWall(free, now + COOLDOWN_MS)
        assertEquals(2, policy.state.freeHopsSpent)
        policy.onNewFreeWindow()
        assertEquals(0, policy.state.freeHopsSpent)
        assertEquals(0, policy.state.rungsTaken)
        assertEquals(0L, policy.state.pauseUntilMs)
        assertEquals(0L, policy.state.accountWideUntilMs)
        assertEquals(
            GuardAction.HOP,
            policy.onWall(free, now + 10 * COOLDOWN_MS).action,
        )
    }

    @Test fun failedHopsRaiseRetryAndBackoff() {
        val policy = GuardPolicy()
        assertEquals(COOLDOWN_MS, policy.rotationWaitMs("warp"))
        assertEquals(COOLDOWN_MS, policy.rotationWaitMs("custom"))
        assertEquals(COOLDOWN_MS, policy.rotationWaitMs("tor"))
        assertEquals(BACKOFF_MS, policy.rotationWaitMs("direct"))

        policy.state.lastHopMs = 1_000L
        policy.onHopFailed()
        assertEquals(ROTATION_RETRY_MS, policy.rotationWaitMs("warp"))
        repeat(FAILED_HOPS_MAX - 1) { policy.onHopFailed() }
        assertEquals(FAILED_HOPS_MAX, policy.state.failedHops)
        assertEquals(BACKOFF_MS, policy.rotationWaitMs("warp"))
        assertEquals(1_000L + BACKOFF_MS, policy.state.pauseUntilMs)
        assertTrue(policy.paused(1_000L + BACKOFF_MS - 1))
        assertFalse(policy.paused(1_000L + BACKOFF_MS))

        policy.onHopOk(2_000L)
        assertEquals(0, policy.state.failedHops)
        assertEquals(2_000L, policy.state.lastOkHopMs)
        assertEquals(COOLDOWN_MS, policy.rotationWaitMs("warp"))
    }

    @Test fun utcMidnightIsClampedToOneMinute() {
        val oneMinuteBefore = Instant.parse("2026-12-15T23:59:00Z").toEpochMilli()
        assertEquals(60_000L, msUntilUtcMidnight(oneMinuteBefore))
        val halfAfter = Instant.parse("2026-12-15T23:59:30Z").toEpochMilli()
        assertEquals(60_000L, msUntilUtcMidnight(halfAfter))
        val noon = Instant.parse("2026-12-15T12:00:00Z").toEpochMilli()
        assertEquals(12L * 3_600_000L, msUntilUtcMidnight(noon))
    }

    @Test fun freeDeadlineUsesRetryGraceAndCap() {
        assertEquals(
            121_000L,
            freeLimitDeadlineMs(Wall(WallKind.FREE, "", retryAfterMs = 120_000L), 1_000L),
        )
        assertEquals(
            16_000L,
            freeLimitDeadlineMs(Wall(WallKind.FREE, "", retryAfterMs = 1_000L), 1_000L),
        )
        assertEquals(
            1_000L + FREE_LIMIT_MAX_WAIT_MS,
            freeLimitDeadlineMs(Wall(WallKind.FREE, "", retryAfterMs = 100_000_000L), 1_000L),
        )
        val now = Instant.parse("2026-12-15T23:59:00Z").toEpochMilli()
        assertEquals(
            now + 60_000L,
            freeLimitDeadlineMs(Wall(WallKind.FREE, ""), now),
        )
    }

    @Test fun ladderAndWaitTextMatchSpec() {
        assertEquals(15_000L, freeWallLadderMs(-5))
        assertEquals(15_000L, freeWallLadderMs(0))
        assertEquals(60_000L, freeWallLadderMs(1))
        assertEquals(120_000L, freeWallLadderMs(2))
        assertEquals(180_000L, freeWallLadderMs(3))
        assertEquals(300_000L, freeWallLadderMs(4))
        assertEquals(FREE_WALL_PAUSE_CAP_MS, freeWallLadderMs(99))

        assertEquals(0L, ceilS(0))
        assertEquals(1L, ceilS(1))
        assertEquals(1L, ceilS(1_000))
        assertEquals(2L, ceilS(1_001))
        assertEquals("0s", waitText(-500))
        assertEquals("59s", waitText(59_000))
        assertEquals("1m00s", waitText(60_000))
        assertEquals("1m15s", waitText(75_000))
    }

    private companion object {
        val JSON_NUMBER: Any = 42
    }
}
