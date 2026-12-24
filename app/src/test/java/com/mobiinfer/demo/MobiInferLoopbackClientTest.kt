package com.mobiinfer.demo

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader

class MobiInferLoopbackClientTest {
    @Test fun endpointIsAlwaysLoopbackAndRejectsInvalidPorts() {
        assertEquals("http://127.0.0.1:8080/v1/chat/completions", MobiInferLoopbackClient.buildUrl(8080).toString())
        listOf(0, 80, 1023, 65536, -1).forEach { port ->
            try { MobiInferLoopbackClient.buildUrl(port); throw AssertionError("port " + port + " should have been rejected") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun requestSerializationCarriesVisionAndSamplingOptions() {
        val request = MobiInferLoopbackClient.Request(
            "qwen4-35b-a3b",
            listOf(
                MobiInferLoopbackClient.Message("system", "Answer briefly"),
                MobiInferLoopbackClient.Message("user", "Describe this", listOf("data:image/jpeg;base64,abc")),
            ),
            512, false,
            MobiInferLoopbackClient.Sampling(0.7f, 40, 0.9f, 0.05f, 1.1f, 64, 0.1f, 0.2f, 42),
        )
        val json = MobiInferLoopbackClient.serialize(request)
        assertEquals(json, MobiInferLoopbackClient.serialize(request))
        listOf("\"min_p\":0.05", "\"repeat_last_n\":64", "\"presence_penalty\":0.1",
            "\"frequency_penalty\":0.2", "\"seed\":42", "\"enable_thinking\":false", "\"image_url\"")
            .forEach { assertTrue("missing " + it + " in " + json, json.contains(it)) }
    }

    @Test fun sseParserEmitsReasoningContentProgressAndFinishReason() = runBlocking {
        val payload = """
            data: {"prompt_progress":{"processed":4,"total":8,"cache":2,"time_ms":12},"choices":[{"delta":{"reasoning_content":"think"}}]}

            data: {"choices":[{"delta":{"content":"hello"}}]}

            data: {"choices":[{"delta":{},"finish_reason":"length"}]}

            data: [DONE]

        """.trimIndent()
        val events = mutableListOf<MobiInferLoopbackClient.Event>()
        val completion = MobiInferLoopbackClient.parseSse(BufferedReader(StringReader(payload))) { events += it }
        assertEquals("length", completion.finishReason)
        assertTrue(events.any { it is MobiInferLoopbackClient.Event.PrefillProgress })
        assertTrue(events.any { it is MobiInferLoopbackClient.Event.ReasoningDelta && it.text == "think" })
        assertTrue(events.any { it is MobiInferLoopbackClient.Event.ContentDelta && it.text == "hello" })
    }
}
