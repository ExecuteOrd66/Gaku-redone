package io.gaku.ai

import com.google.gson.JsonParser
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.util.concurrent.TimeUnit

class HeliumExplainClientTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `enforces strict Helium payload invariants and streams SSE while ignoring thought events`() = runTest {
        val sseBody = buildString {
            appendLine(": keep-alive comment")
            appendLine()
            appendLine("event: interaction.started")
            appendLine("""data: {"id":"int_1","status":"in_progress"}""")
            appendLine()
            appendLine("event: step.delta")
            appendLine("""data: {"delta":{"type":"thought_summary","text":"Internal reasoning should be ignored"}}""")
            appendLine()
            appendLine("event: step.delta")
            appendLine("""data: {"delta":{"type":"thought_signature","signature":"opaque_sig_xyz"}}""")
            appendLine()
            appendLine("event: step.delta")
            appendLine("""data: {"delta":{"type":"future_unknown_delta","payload":123}}""")
            appendLine()
            appendLine("event: step.delta")
            appendLine("""data: {"delta":{"type":"text","text":"## Natural Translation\nIt's nothing to worry about.\n\n"}}""")
            appendLine()
            appendLine("event: step.delta")
            appendLine("""data: {"delta":{"type":"text","text":"## Literal Breakdown\n気にするな — don't mind it."}}""")
            appendLine()
            appendLine("event: interaction.completed")
            appendLine("""data: {"id":"int_1","status":"completed"}""")
            appendLine()
        }

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseBody),
        )

        val cache = InMemoryExplainCache(maxEntries = 500)
        val client = HeliumExplainClient(
            apiKeyProvider = { "helium-test-key" },
            cache = cache,
            baseUrl = server.url("/").toString(),
        )

        val request = ExplainRequest(
            sentence = "気にするなよ。",
            selectedWord = "気にする",
            previousLines = listOf("ごめん、遅れた。", "本当に悪かった。"),
            targetLanguage = "English",
        )

        val events = client.explain(request).toList()
        assertEquals(ExplainStreamEvent.Thinking, events[0])

        val deltas = events.filterIsInstance<ExplainStreamEvent.Delta>()
        assertEquals(2, deltas.size)
        val joined = deltas.joinToString("") { it.text }
        assertTrue(joined.contains("## Natural Translation"))
        assertTrue(joined.contains("## Literal Breakdown"))
        assertFalse("Thought summary must never leak into UI deltas", joined.contains("Internal reasoning"))
        assertFalse("Thought signature must never leak into UI deltas", joined.contains("opaque_sig_xyz"))

        val completed = events.last() as ExplainStreamEvent.Completed
        assertFalse(completed.fromCache)
        assertEquals("gemini-helium", completed.modelId)
        assertEquals(ThinkingLevel.LOW, completed.thinkingLevel)
        assertEquals(joined.trim(), completed.fullMarkdown)

        // Inspect exact HTTP wire request for Helium API invariants
        val recorded = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("POST", recorded.method)
        assertEquals("/v1beta/interactions", recorded.path)
        assertEquals("helium-test-key", recorded.getHeader("x-goog-api-key"))
        assertEquals("text/event-stream", recorded.getHeader("Accept"))
        assertNull("Api-Revision header MUST be omitted", recorded.getHeader("Api-Revision"))

        val rawBody = recorded.body.readUtf8()
        val json = JsonParser.parseString(rawBody).asJsonObject
        assertEquals("gemini-helium", json.get("model").asString)
        assertFalse("Must never use rumored gemini-4-helium string", rawBody.contains("gemini-4-helium"))
        assertEquals(false, json.get("store").asBoolean)
        assertEquals(true, json.get("stream").asBoolean)

        val genCfg = json.getAsJsonObject("generation_config")
        assertNotNull(genCfg)
        assertEquals("low", genCfg.get("thinking_level").asString)
        assertEquals(1200, genCfg.get("max_output_tokens").asInt)

        // CRITICAL INVARIANTS: temperature, top_p, top_k must NOT appear anywhere in payload
        assertFalse("temperature MUST be omitted", genCfg.has("temperature") || json.has("temperature"))
        assertFalse("top_p MUST be omitted", genCfg.has("top_p") || json.has("top_p"))
        assertFalse("top_k MUST be omitted", genCfg.has("top_k") || json.has("top_k"))
        assertFalse(rawBody.contains("\"temperature\""))
        assertFalse(rawBody.contains("\"top_p\""))
        assertFalse(rawBody.contains("\"top_k\""))

        // System prompt contains all 5 Markdown headings
        val sysPrompt = json.get("system_instruction").asString
        for (heading in HeliumPromptBuilder.EXPECTED_SECTIONS) {
            assertTrue("System prompt missing heading $heading", sysPrompt.contains(heading))
        }

        // User prompt contains sentence, focus word, and previous context lines
        val userPrompt = json.get("input").asString
        assertTrue(userPrompt.contains("気にするなよ。"))
        assertTrue(userPrompt.contains("気にする"))
        assertTrue(userPrompt.contains("ごめん、遅れた。"))
        assertTrue(userPrompt.contains("本当に悪かった。"))

        // Second identical request hits cache with zero extra HTTP requests!
        val cachedEvents = client.explain(request).toList()
        assertEquals(1, cachedEvents.size)
        val cachedCompleted = cachedEvents.single() as ExplainStreamEvent.Completed
        assertTrue(cachedCompleted.fromCache)
        assertEquals(completed.fullMarkdown, cachedCompleted.fullMarkdown)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `cache misses when thinking level changes and sends updated thinking_level`() = runTest {
        val sseLow = "event: step.delta\ndata: {\"delta\":{\"type\":\"text\",\"text\":\"Low reply\"}}\n\n" +
            "event: interaction.completed\ndata: {\"status\":\"completed\"}\n\n"
        val sseMedium = "event: step.delta\ndata: {\"delta\":{\"type\":\"text\",\"text\":\"Deeper medium reply\"}}\n\n" +
            "event: interaction.completed\ndata: {\"status\":\"completed\"}\n\n"

        server.enqueue(MockResponse().setResponseCode(200).setBody(sseLow))
        server.enqueue(MockResponse().setResponseCode(200).setBody(sseMedium))

        val cache = InMemoryExplainCache()
        val client = HeliumExplainClient(
            apiKeyProvider = { "key" },
            cache = cache,
            baseUrl = server.url("/").toString(),
        )

        val reqLow = ExplainRequest(sentence = "仕方がない。", thinkingLevel = ThinkingLevel.LOW)
        val reqMedium = reqLow.copy(thinkingLevel = ThinkingLevel.MEDIUM)

        val e1 = client.explain(reqLow).toList().last() as ExplainStreamEvent.Completed
        assertEquals("Low reply", e1.fullMarkdown)
        assertFalse(e1.fromCache)

        val e2 = client.explain(reqMedium).toList().last() as ExplainStreamEvent.Completed
        assertEquals("Deeper medium reply", e2.fullMarkdown)
        assertFalse(e2.fromCache)
        assertEquals(2, server.requestCount)

        server.takeRequest(2, TimeUnit.SECONDS)
        val secondReq = server.takeRequest(2, TimeUnit.SECONDS)!!
        val json2 = JsonParser.parseString(secondReq.body.readUtf8()).asJsonObject
        assertEquals("medium", json2.getAsJsonObject("generation_config").get("thinking_level").asString)
    }

    @Test
    fun `multimodal request attaches inline base64 JPEG crop while preserving Helium invariants`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("event: step.delta\ndata: {\"delta\":{\"type\":\"text\",\"text\":\"Visual correction applied.\"}}\n\n"),
        )

        val client = HeliumExplainClient(
            apiKeyProvider = { "mm-key" },
            baseUrl = server.url("/").toString(),
        )
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3)
        val req = ExplainRequest(
            sentence = "待つ",
            cropJpegBytes = fakeJpeg,
            modelId = HeliumModelPreset.GEMINI_HELIUM.modelId,
        )

        val completed = client.explain(req).toList().last() as ExplainStreamEvent.Completed
        assertEquals("Visual correction applied.", completed.fullMarkdown)

        val recorded = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertNull(recorded.getHeader("Api-Revision"))
        val rawBody = recorded.body.readUtf8()
        assertFalse(rawBody.contains("\"temperature\""))
        assertFalse(rawBody.contains("\"top_p\""))
        assertFalse(rawBody.contains("\"top_k\""))

        val json = JsonParser.parseString(rawBody).asJsonObject
        val inputArr = json.getAsJsonArray("input")
        assertNotNull(inputArr)
        val content = inputArr[0].asJsonObject.getAsJsonArray("content")
        assertEquals(2, content.size())
        assertEquals("text", content[0].asJsonObject.get("type").asString)
        val imgPart = content[1].asJsonObject
        assertEquals("image", imgPart.get("type").asString)
        assertEquals("image/jpeg", imgPart.get("mime_type").asString)
        assertEquals(Base64.getEncoder().encodeToString(fakeJpeg), imgPart.get("data").asString)
    }

    @Test
    fun `handles missing API key, HTTP 401, HTTP 429, and mid-stream interaction failed`() = runTest {
        // 1) Missing API key -> immediate onboarding error, zero network requests
        val noKeyClient = HeliumExplainClient(
            apiKeyProvider = { null },
            baseUrl = server.url("/").toString(),
        )
        val noKeyEvents = noKeyClient.explain(ExplainRequest("テスト")).toList()
        val noKeyErr = noKeyEvents.single() as ExplainStreamEvent.Error
        assertEquals(HeliumErrorCode.MISSING_API_KEY, noKeyErr.code)
        assertTrue(noKeyErr.needsApiKey)
        assertEquals(0, server.requestCount)

        // 2) HTTP 401 -> INVALID_API_KEY + needsApiKey = true
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"API key invalid"}}"""))
        val client = HeliumExplainClient(
            apiKeyProvider = { "bad-key" },
            cache = InMemoryExplainCache(),
            baseUrl = server.url("/").toString(),
        )
        val err401 = client.explain(ExplainRequest("テスト1")).toList().last() as ExplainStreamEvent.Error
        assertEquals(HeliumErrorCode.INVALID_API_KEY, err401.code)
        assertTrue(err401.needsApiKey)
        assertEquals(401, err401.httpCode)

        // 3) HTTP 429 rate limit -> RATE_LIMITED + needsApiKey = false
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .setBody("""{"error":{"status":"RESOURCE_EXHAUSTED","message":"rate_limit_exceeded"}}"""),
        )
        val err429 = client.explain(ExplainRequest("テスト2")).toList().last() as ExplainStreamEvent.Error
        assertEquals(HeliumErrorCode.RATE_LIMITED, err429.code)
        assertFalse(err429.needsApiKey)
        assertEquals(429, err429.httpCode)

        // 4) Mid-stream interaction.failed
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    "event: step.delta\ndata: {\"delta\":{\"type\":\"text\",\"text\":\"Partial\"}}\n\n" +
                        "event: interaction.failed\ndata: {\"error\":{\"code\":\"quota_exceeded\",\"message\":\"Daily quota exhausted\"}}\n\n",
                ),
        )
        val streamEvents = client.explain(ExplainRequest("テスト3")).toList()
        val failed = streamEvents.last() as ExplainStreamEvent.Error
        assertEquals(HeliumErrorCode.QUOTA_EXHAUSTED, failed.code)
        assertEquals("Daily quota exhausted", failed.message)
    }

    @Test
    fun `verifyApiKey validates key with minimal thinking and no forbidden params`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"ok_1","status":"completed"}"""))
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":{"message":"Forbidden"}}"""))

        val client = HeliumExplainClient(
            apiKeyProvider = { null },
            baseUrl = server.url("/").toString(),
        )

        val ok = client.verifyApiKey("good-key")
        assertTrue(ok.valid)
        assertEquals("gemini-helium", ok.modelId)

        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("good-key", req.getHeader("x-goog-api-key"))
        assertNull(req.getHeader("Api-Revision"))
        val raw = req.body.readUtf8()
        assertFalse(raw.contains("\"temperature\""))
        assertFalse(raw.contains("\"top_p\""))
        assertFalse(raw.contains("\"top_k\""))
        val json = JsonParser.parseString(raw).asJsonObject
        assertEquals("minimal", json.getAsJsonObject("generation_config").get("thinking_level").asString)
        assertEquals(false, json.get("stream").asBoolean)
        assertEquals(false, json.get("store").asBoolean)

        val forbidden = client.verifyApiKey("restricted-key")
        assertFalse(forbidden.valid)
        assertEquals(403, forbidden.httpCode)
    }
}
