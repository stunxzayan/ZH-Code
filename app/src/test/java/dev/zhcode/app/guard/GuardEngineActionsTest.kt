package dev.zhcode.app.guard

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardEngineActionsTest {
    private fun validData(): JSONObject = JSONObject()
        .put("id", "msg_abc123")
        .put("sessionID", "ses_1")
        .put("type", "user")
        .put("time", JSONObject().put("created", 1_700_000_000_000L))
        .put("delivery", "queue")
        .put("payload", JSONObject().put("text", "fix the bug"))

    private fun validResponse(): JSONObject = JSONObject().put("data", validData())

    @Test fun permanentClientErrorsDropAndTransientErrorsRetry() {
        for (code in listOf(400, 402, 404, 409, 410, 422, 451)) {
            assertEquals("HTTP $code", ResumeOutcome.DROP, GuardEngineActions.outcomeForStatus(code))
        }
        for (code in listOf(401, 403, 408, 425, 429, 500, 502, 503, 0, 302)) {
            assertEquals("HTTP $code", ResumeOutcome.RETRY, GuardEngineActions.outcomeForStatus(code))
        }
    }

    @Test fun admittedRequiresSessionInboxUserShape() {
        assertTrue(GuardEngineActions.admitted(validResponse(), "ses_1"))

        val withOptional = validResponse()
        val payload = withOptional.getJSONObject("data").getJSONObject("payload")
        payload.put("files", JSONArray())
        payload.put("agents", JSONArray())
        payload.put("skills", JSONArray())
        payload.put("metadata", JSONObject().put("source", "guard"))
        assertTrue(GuardEngineActions.admitted(withOptional, "ses_1"))

        assertFalse(GuardEngineActions.admitted(validResponse(), "ses_2"))
        assertFalse(GuardEngineActions.admitted(JSONObject(), "ses_1"))
        assertFalse(GuardEngineActions.admitted(JSONObject().put("data", "nope"), "ses_1"))
    }

    @Test fun malformedSuccessShapesAreRejected() {
        fun rejected(mutate: (JSONObject) -> Unit) {
            val data = validData()
            mutate(data)
            assertFalse(GuardEngineActions.admitted(JSONObject().put("data", data), "ses_1"))
        }

        rejected { it.put("type", "assistant") }
        rejected { it.remove("type") }
        rejected { it.put("sessionID", "ses_other") }
        rejected { it.remove("sessionID") }
        rejected { it.put("id", "bad_id") }
        rejected { it.remove("id") }
        rejected { it.put("time", "yesterday") }
        rejected { it.put("time", JSONObject()) }
        rejected { it.put("time", JSONObject().put("created", "soon")) }
        rejected { it.put("time", JSONObject().put("created", 0)) }
        rejected { it.put("delivery", "push") }
        rejected { it.remove("delivery") }
        rejected { it.remove("payload") }
        rejected { it.put("payload", JSONObject()) }
        rejected { it.put("payload", JSONObject().put("text", 42)) }
        rejected { it.put("payload", JSONObject().put("text", " ")) }
        rejected { it.put("payload", JSONObject().put("text", "x".repeat(ResumeQueue.MAX_PROMPT_CHARS + 1))) }
        rejected { it.getJSONObject("payload").put("files", "none") }
        rejected { it.getJSONObject("payload").put("files", JSONObject.NULL) }
        rejected { it.getJSONObject("payload").put("agents", JSONObject()) }
        rejected { it.getJSONObject("payload").put("skills", 42) }
        rejected { it.getJSONObject("payload").put("metadata", "plain") }
    }

    @Test fun activeSessionsParseRunningSessionsAndFailClosedOnMalformedData() {
        val running = JSONObject()
            .put("data", JSONObject()
                .put("ses_1", JSONObject().put("type", "running"))
                .put("ses_2", JSONObject().put("type", "running")))
        assertEquals(setOf("ses_1", "ses_2"), GuardEngineActions.parseActiveSessions(running))
        assertEquals(emptySet<String>(), GuardEngineActions.parseActiveSessions(JSONObject().put("data", JSONObject())))

        val invalid = listOf(
            JSONObject(),
            JSONObject().put("data", JSONArray()),
            JSONObject().put("data", JSONObject().put("bad", JSONObject().put("type", "running"))),
            JSONObject().put("data", JSONObject().put("ses_1", "running")),
            JSONObject().put("data", JSONObject().put("ses_1", JSONObject())),
            JSONObject().put("data", JSONObject().put("ses_1", JSONObject().put("type", "idle"))),
        )
        for (response in invalid) {
            assertThrows(response.toString(), IllegalStateException::class.java) {
                GuardEngineActions.parseActiveSessions(response)
            }
        }
    }
}
