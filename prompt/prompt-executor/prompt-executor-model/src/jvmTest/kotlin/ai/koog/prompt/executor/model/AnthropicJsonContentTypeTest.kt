package ai.koog.prompt.executor.model

import ai.koog.http.client.java.JavaKoogHttpClient
import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.clients.anthropic.AnthropicClientSettings
import ai.koog.prompt.executor.clients.anthropic.AnthropicLLMClient
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.streaming.StreamFrame
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** Lives here because this module's tests already combine the Anthropic client with the Java transport. */
class AnthropicJsonContentTypeTest {
    @Test
    fun testJavaTransportSendsMessageAsJson() =
        assertJsonRequest(MESSAGE, responseType = "application/json", stream = false) { client ->
            client.execute(prompt, model, emptyList()).parts
                .filterIsInstance<MessagePart.Text>().joinToString("") { it.text }
        }

    @Test
    fun testJavaTransportSendsStreamingMessageAsJson() =
        assertJsonRequest(EVENTS, responseType = "text/event-stream", stream = true) { client ->
            client.executeStreaming(prompt, model, emptyList()).toList()
                .filterIsInstance<StreamFrame.TextDelta>().joinToString("") { it.text }
        }

    private fun assertJsonRequest(
        response: String,
        responseType: String,
        stream: Boolean,
        call: suspend (AnthropicLLMClient) -> String,
    ) = runTest {
        val requests = CopyOnWriteArrayList<ReceivedRequest>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/messages") { exchange ->
            requests += ReceivedRequest(
                method = exchange.requestMethod,
                contentTypes = exchange.requestHeaders["Content-Type"].orEmpty(),
                apiKeys = exchange.requestHeaders["x-api-key"].orEmpty(),
                body = exchange.requestBody.use { it.readBytes() }.decodeToString(),
            )
            val payload = response.encodeToByteArray()
            exchange.responseHeaders.add("Content-Type", responseType)
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.start()
        try {
            val client = AnthropicLLMClient(
                apiKey = "test-key",
                settings = AnthropicClientSettings(baseUrl = "http://127.0.0.1:${server.address.port}"),
                httpClientFactory = JavaKoogHttpClient.Factory(),
            )
            // Real sockets need real time, so the transport must not see the virtual clock.
            assertEquals("ok", withContext(Dispatchers.IO) { client.use { call(it) } })
        } finally {
            server.stop(0)
        }

        val request = requests.single()
        assertEquals("POST", request.method)
        assertEquals(listOf("application/json"), request.contentTypes)
        assertEquals(listOf("test-key"), request.apiKeys)
        val json = Json.parseToJsonElement(request.body).jsonObject
        assertEquals(stream, json["stream"]?.jsonPrimitive?.boolean ?: false)
        assertContains(request.body, "Hello from the test")
    }

    private class ReceivedRequest(
        val method: String,
        val contentTypes: List<String>,
        val apiKeys: List<String>,
        val body: String,
    )

    private companion object {
        val model = AnthropicModels.Opus_5_6
        val prompt = Prompt.build("content-type") { user("Hello from the test") }

        const val MESSAGE =
            """{"id":"msg_1","type":"message","role":"assistant","content":[{"type":"text","text":"ok"}],"model":"claude-opus-5-6","stop_reason":"end_turn","usage":{"input_tokens":4,"output_tokens":1}}"""
        val EVENTS = listOf(
            """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}""",
            """{"type":"message_stop"}""",
        ).joinToString("") { "data: $it\n\n" }
    }
}
