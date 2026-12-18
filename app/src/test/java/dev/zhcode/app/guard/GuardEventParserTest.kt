package dev.zhcode.app.guard

import dev.zhcode.app.engine.SseFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardEventParserTest {
    @Test fun parsesRealRetryScheduledStructuredError() {
        val raw = """
            {"id":"evt_1","created":1700000000000,"type":"session.retry.scheduled",
             "data":{"sessionID":"ses_abc","assistantMessageID":"msg_xyz","attempt":1,"at":1700000001000,
                     "error":{"type":"provider.free-limit","message":"Free usage limit reached",
                              "status":429,"retryAfterMs":600000}}}
        """.trimIndent()
        val event = GuardEventParser.parseData(raw)!!
        assertEquals("session.retry.scheduled", event.eventType)
        assertEquals("evt_1", event.eventId)
        assertEquals("ses_abc", event.sessionId)
        assertEquals("msg_xyz", event.assistantMessageId)
        assertEquals(1700000000000L, event.createdAtMs)
        assertEquals(WallKind.FREE, event.wall.kind)
        assertEquals(429, event.wall.status)
        assertEquals(600_000L, event.wall.retryAfterMs)
        assertTrue(event.wall.accountWide)
        assertTrue(event.wall.addressScoped)
    }

    @Test fun parsesStepAndExecutionAndCompactionFailures() {
        val step = GuardEventParser.parseData(
            """{"id":"e1","type":"session.step.failed","data":{"sessionID":"ses_1","assistantMessageID":"msg_1",
               "error":{"type":"provider.model-budget-limit","message":"limit","status":400}}}""",
        )!!
        assertEquals(WallKind.BUDGET, step.wall.kind)
        assertTrue(step.wall.perModel)
        assertFalse(step.wall.addressScoped)
        assertEquals("msg_1", step.assistantMessageId)
        assertEquals(400, step.wall.status)

        val execution = GuardEventParser.parseData(
            """{"id":"e2","type":"session.execution.failed","data":{"sessionID":"ses_2",
               "error":{"type":"provider.go-limit","message":"monthly limit"}}}""",
        )!!
        assertEquals(WallKind.GO, execution.wall.kind)
        assertEquals("ses_2", execution.sessionId)
        assertNull(execution.assistantMessageId)

        val compaction = GuardEventParser.parseData(
            """{"id":"e3","type":"session.compaction.failed","data":{"sessionID":"ses_3",
               "reason":"auto","error":{"type":"provider.rate-limit","message":"slow down","status":429}}}""",
        )!!
        assertEquals(WallKind.RATE, compaction.wall.kind)
        assertEquals(429, compaction.wall.status)
    }

    @Test fun parsesZappCodeShapeUsingSseEventFallbackAndNestedProperties() {
        val frame = SseFrame(
            event = "session.error",
            id = null,
            data = """{"sessionID":"ses_zapp","properties":{"error":{"message":"Free usage limit reached","retryAfter":3600}}}""",
        )
        val event = GuardEventParser.parseFrame(frame)!!
        assertEquals("session.error", event.eventType)
        assertEquals("ses_zapp", event.sessionId)
        assertEquals(WallKind.FREE, event.wall.kind)
        assertEquals(3_600_000L, event.wall.retryAfterMs)
        assertTrue(event.wall.accountWide)
    }

    @Test fun ignoresNonWallAndMalformedFrames() {
        assertNull(
            GuardEventParser.parseData(
                """{"id":"e1","type":"session.step.failed","data":{"sessionID":"ses_1","assistantMessageID":"msg_1",
                   "error":{"type":"provider.other","message":"invalid api key"}}}""",
            ),
        )
        assertNull(GuardEventParser.parseData("not json"))
        assertNull(GuardEventParser.parseData("""{"type":"session.text.delta","data":{"delta":"free usage limit reached"}}"""))
        assertNull(
            GuardEventParser.parseData(
                """{"type":"session.step.ended","data":{"sessionID":"ses_1","assistantMessageID":"msg_1","finish":"stop"}}""",
            ),
        )
        assertNull(
            GuardEventParser.parseFrame(
                SseFrame("message.delta", null, """{"type":"message.delta","data":{"text":"free usage limit reached"}}"""),
            ),
        )
        assertNull(GuardEventParser.parseData("x".repeat(1_048_577)))
    }

    @Test fun stepEndedWithErrorFinishStillRequiresRecognizedWallText() {
        val noDetails = """{"type":"session.step.ended","data":{"sessionID":"ses_1","assistantMessageID":"msg_1","finish":"error"}}"""
        assertNull(GuardEventParser.parseData(noDetails))
        val typed = """{"type":"session.step.ended","data":{"sessionID":"ses_1","assistantMessageID":"msg_1","finish":"error","rawFinish":"provider.workspace-limit"}}"""
        val event = GuardEventParser.parseData(typed)
        assertNotNull(event)
        assertEquals(WallKind.WORKSPACE, event!!.wall.kind)

        val typedError = GuardEventParser.parseData(
            """{"type":"session.step.ended","data":{"sessionID":"ses_1","assistantMessageID":"msg_1",
               "finish":"error","error":{"type":"provider.model-budget-limit","message":"limit","status":400}}}""",
        )!!
        assertEquals(WallKind.BUDGET, typedError.wall.kind)
        assertTrue(typedError.wall.perModel)
        assertEquals(400, typedError.wall.status)
    }

    @Test fun parsesDurableSessionFallbackAndProviderQuotaBody() {
        val raw = """
            {"id":"evt_4","type":"session.step.failed","durable":{"aggregateID":"ses_durable"},
             "data":{"assistantMessageID":"msg_1",
               "error":{"type":"provider.quota","message":"x","status":402,
                 "response":{"body":"{\"error\":{\"type\":\"BudgetLimitError\"},\"coverage\":\"models\"}"}}}}
        """.trimIndent()
        val event = GuardEventParser.parseData(raw)!!
        assertEquals("ses_durable", event.sessionId)
        assertEquals("msg_1", event.assistantMessageId)
        assertEquals(WallKind.BUDGET, event.wall.kind)
        assertTrue(event.wall.perModel)
        assertEquals(402, event.wall.status)
    }

    @Test fun parsesLegacyMessageErrorAndNameShapedProviderErrors() {
        val messageError = GuardEventParser.parseData(
            """{"id":"e1","type":"message.error","error":{"name":"FreeUsageLimitError","message":"limit"}}""",
        )!!
        assertEquals("message.error", messageError.eventType)
        assertEquals(WallKind.FREE, messageError.wall.kind)
        assertNull(messageError.sessionId)

        val named = GuardEventParser.parseData(
            """{"type":"session.error","data":{"sessionID":"ses_1","error":{"name":"GoUsageLimitError","message":"cap"}}}""",
        )!!
        assertEquals(WallKind.GO, named.wall.kind)
        assertEquals("ses_1", named.sessionId)
    }

    @Test fun invalidIdentifiersAndStatusesAreDroppedWithoutLosingWall() {
        val event = GuardEventParser.parseData(
            """{"id":"bad id!","type":"session.step.failed","data":{"sessionID":"bad","assistantMessageID":"bad",
               "error":{"type":"provider.go-limit","message":"limit","status":999}}}""",
        )!!
        assertEquals(WallKind.GO, event.wall.kind)
        assertNull(event.sessionId)
        assertNull(event.assistantMessageId)
        assertNull(event.eventId)
        assertNull(event.wall.status)

        assertNull(
            GuardEventParser.parseData(
                """{"type":"session.error","error":{"message":"internal server error"}}""",
            ),
        )
    }
}
