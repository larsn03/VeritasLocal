package com.veritas.localresearch.llm

import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteLlmTest {

    @Test
    fun extractJsonFromFencedReply() {
        val reply = "<think>plan first</think>\nHere is the result:\n```json\n{\"queries\": [\"solar panel output\"]}\n```\nDone."
        assertEquals("{\"queries\": [\"solar panel output\"]}", RemoteLlm.extractJson(reply))
    }

    @Test
    fun stripUnclosedThinkBlock() {
        assertEquals("", RemoteLlm.stripThink("<think>still thinking"))
        assertEquals("Answer", RemoteLlm.stripThink("<think>a</think>Answer"))
    }

    @Test
    fun thinkFilterPassesShortPiecesAndHidesThinking() {
        val f = RemoteLlm.ThinkFilter()
        val out = listOf("A", "<thi", "nk>hidden", " still</th", "ink>Vis", "ible", " a<b").mapNotNull { f.feed(it) }.joinToString("")
        assertEquals("AVisible a<b", out)
    }

    @Test
    fun endpointUrlJoinsPaths() {
        val a = EndpointConfig("http://localhost:8080/v1/", "", "m")
        assertEquals("http://localhost:8080/v1/chat/completions", a.url("chat/completions"))
        val b = EndpointConfig("https://api.example.org/v1/chat/completions", "", "m")
        assertEquals("https://api.example.org/v1/models", b.url("models"))
    }
}
