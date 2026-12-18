package dev.zhcode.app

import dev.zhcode.app.engine.SessionTransfer
import org.junit.Assert.*
import org.junit.Test

class SessionTransferTest {
    @Test fun acceptsEngineEnvelopeAndStripsUnrelatedOptions() {
        val transcript = SessionTransfer.validate("""{"data":{"info":{"id":"ses_example","title":"Test"},"messages":[],"location":{"directory":"/other"}}}""")
        assertEquals("ses_example", transcript.getJSONObject("info").getString("id"))
        assertFalse(transcript.has("location"))
        assertEquals(2, transcript.length())
    }
    @Test fun acceptsPlainTranscript() {
        val transcript = SessionTransfer.validate("""{"info":{"id":"ses_example"},"messages":[]}""")
        assertEquals(0, transcript.getJSONArray("messages").length())
    }
    @Test fun rejectsNonTranscriptAndUnsafeIdentifiers() {
        for (raw in listOf("{}", "[]", """{"info":{"id":"../../secret"},"messages":[]}""", """{"info":{"id":"ses_example"}}""")) {
            assertThrows(Exception::class.java) { SessionTransfer.validate(raw) }
        }
    }
}
