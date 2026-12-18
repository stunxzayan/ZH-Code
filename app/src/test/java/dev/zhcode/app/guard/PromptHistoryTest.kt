package dev.zhcode.app.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PromptHistoryTest {
    private fun page(vararg messages: String): String = """{"data":[${messages.joinToString(",")}],"cursor":{"next":null}}"""

    private fun user(
        text: String,
        extra: String = "",
        id: String = "msg_1",
    ): String = """{"id":"$id","type":"user","time":{"created":1},"text":${jsonString(text)}$extra}"""

    private fun jsonString(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    @Test fun findsNewestTextOnlyUserMessageAmongOtherTypes() {
        val raw = page(
            """{"id":"msg_3","type":"assistant","time":{"created":3},"text":"assistant reply"}""",
            user("newest user prompt", id = "msg_2"),
            """{"id":"msg_1","type":"user","time":{"created":1},"text":"older prompt"}""",
        )
        assertEquals("newest user prompt", PromptHistory.latestTextPrompt(raw))

        val older = page(
            """{"id":"msg_2","type":"assistant","time":{"created":2},"text":"reply"}""",
            user("fallback prompt", id = "msg_1"),
        )
        assertEquals("fallback prompt", PromptHistory.latestTextPrompt(older))
    }

    @Test fun attachmentsAndMalformedAttachmentFieldsFailClosed() {
        assertEquals(
            "plain text",
            PromptHistory.latestTextPrompt(
                page(user("plain text", extra = ""","files":[],"agents":[],"skills":[],"metadata":{"source":"cli"}""")),
            ),
        )
        assertNull(PromptHistory.latestTextPrompt(page(user("has file", extra = ""","files":[{"name":"a"}]"""))))
        assertNull(PromptHistory.latestTextPrompt(page(user("has agent", extra = ""","agents":[{"name":"a"}]"""))))
        assertNull(PromptHistory.latestTextPrompt(page(user("has skill", extra = ""","skills":[{"id":"s"}]"""))))
        assertNull(PromptHistory.latestTextPrompt(page(user("null files", extra = ""","files":null"""))))
        assertNull(PromptHistory.latestTextPrompt(page(user("bad files", extra = ""","files":"none""""))))
        assertNull(PromptHistory.latestTextPrompt(page(user("bad agents", extra = ""","agents":{}"""))))
        assertNull(PromptHistory.latestTextPrompt(page(user("bad skills", extra = ""","skills":42"""))))

        // A newest attachment prompt must not fall back to an older text-only prompt.
        val raw = page(
            user("with attachment", extra = ""","files":[{"name":"a"}]""", id = "msg_3"),
            user("older text", id = "msg_2"),
        )
        assertNull(PromptHistory.latestTextPrompt(raw))
    }

    @Test fun malformedDataEntriesFailClosedInsteadOfBeingSkipped() {
        assertNull(PromptHistory.latestTextPrompt("not json"))
        assertNull(PromptHistory.latestTextPrompt(""))
        assertNull(PromptHistory.latestTextPrompt("""{"cursor":{}}"""))
        assertNull(PromptHistory.latestTextPrompt("""{"data":{}}"""))
        assertNull(PromptHistory.latestTextPrompt("""{"data":[]}"""))
        assertNull(PromptHistory.latestTextPrompt("""{"data":[42]}"""))
        assertNull(PromptHistory.latestTextPrompt("""{"data":[null]}"""))
        assertNull(PromptHistory.latestTextPrompt("""{"data":["text"]}"""))
        // Malformed entries before a valid one are not silently skipped.
        assertNull(
            PromptHistory.latestTextPrompt(
                """{"data":[null,{"id":"msg_1","type":"user","time":{"created":1},"text":"later"}]}""",
            ),
        )
        assertNull(
            PromptHistory.latestTextPrompt(
                page("""{"id":"msg_1","text":"missing type"}""", user("later", id = "msg_2")),
            ),
        )
        // Unknown non-user entries are simply not user prompts.
        assertNull(
            PromptHistory.latestTextPrompt(
                """{"data":[{"id":"msg_1","type":"assistant","time":{"created":1},"text":"reply"}]}""",
            ),
        )
    }

    @Test fun userTextMustBeBoundedNonBlankString() {
        assertNull(PromptHistory.latestTextPrompt(page("""{"id":"msg_1","type":"user","time":{"created":1}}""")))
        assertNull(PromptHistory.latestTextPrompt(page("""{"id":"msg_1","type":"user","time":{"created":1},"text":42}""")))
        assertNull(PromptHistory.latestTextPrompt(page(user(""))))
        assertNull(PromptHistory.latestTextPrompt(page(user("   "))))
        assertNull(PromptHistory.latestTextPrompt(page(user("x".repeat(ResumeQueue.MAX_PROMPT_CHARS + 1)))))

        val exact = "y".repeat(ResumeQueue.MAX_PROMPT_CHARS)
        assertEquals(exact, PromptHistory.latestTextPrompt(page(user(exact))))
        assertNull(PromptHistory.latestTextPrompt("x".repeat(PromptHistory.MAX_RESPONSE_CHARS + 1)))
    }
}
