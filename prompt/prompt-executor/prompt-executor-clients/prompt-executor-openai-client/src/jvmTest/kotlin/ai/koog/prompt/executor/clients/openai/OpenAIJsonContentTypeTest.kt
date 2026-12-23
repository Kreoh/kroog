package ai.koog.prompt.executor.clients.openai

import ai.koog.http.client.KoogHttpClient
import ai.koog.http.client.java.JavaKoogHttpClient
import ai.koog.http.client.ktor.KtorKoogHttpClient
import ai.koog.http.client.okhttp.OkHttpKoogHttpClient
import ai.koog.http.client.test.MockWebServer
import ai.koog.prompt.Prompt
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.streaming.StreamFrame
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class OpenAIJsonContentTypeTest {
    @Test
    fun testJavaTransportSendsChatCompletionAsJson() = assertChatCompletionIsJson(JavaKoogHttpClient.Factory())

    @Test
    fun testJavaTransportSendsStreamingChatCompletionAsJson() =
        assertStreamingChatCompletionIsJson(JavaKoogHttpClient.Factory())

    @Test
    fun testJavaTransportSendsResponsesRequestAsJson() = assertResponsesRequestIsJson(JavaKoogHttpClient.Factory())

    @Test
    fun testJavaTransportSendsStreamingResponsesRequestAsJson() =
        assertStreamingResponsesRequestIsJson(JavaKoogHttpClient.Factory())

    @Test
    fun testOkHttpTransportSendsOneJsonContentType() {
        assertChatCompletionIsJson(OkHttpKoogHttpClient.Factory())
        assertStreamingChatCompletionIsJson(OkHttpKoogHttpClient.Factory())
        assertResponsesRequestIsJson(OkHttpKoogHttpClient.Factory())
        assertStreamingResponsesRequestIsJson(OkHttpKoogHttpClient.Factory())
    }

    @Test
    fun testKtorTransportSendsOneJsonContentType() {
        HttpClient(CIO).use { base ->
            val factory = KtorKoogHttpClient.Factory(baseClient = base)
            assertChatCompletionIsJson(factory)
            assertStreamingChatCompletionIsJson(factory)
            assertResponsesRequestIsJson(factory)
            assertStreamingResponsesRequestIsJson(factory)
        }
    }

    private fun assertChatCompletionIsJson(factory: KoogHttpClient.Factory) =
        assertJsonRequest(factory, "/v1/chat/completions", CHAT_RESPONSE, stream = false) { it.text(chatPrompt) }

    private fun assertStreamingChatCompletionIsJson(factory: KoogHttpClient.Factory) =
        assertJsonRequest(factory, "/v1/chat/completions", CHAT_EVENTS, stream = true) { it.streamedText(chatPrompt) }

    private fun assertResponsesRequestIsJson(factory: KoogHttpClient.Factory) =
        assertJsonRequest(factory, "/v1/responses", RESPONSE, stream = false) { it.text(responsesPrompt) }

    private fun assertStreamingResponsesRequestIsJson(factory: KoogHttpClient.Factory) =
        assertJsonRequest(factory, "/v1/responses", RESPONSE_EVENTS, stream = true) { it.streamedText(responsesPrompt) }

    private fun assertJsonRequest(
        factory: KoogHttpClient.Factory,
        path: String,
        response: String,
        stream: Boolean,
        call: suspend (OpenAILLMClient) -> String,
    ) = runTest {
        val requests = CopyOnWriteArrayList<MockWebServer.RawRequest>()
        val server = MockWebServer()
        server.start(
            rawEndpoints = listOf(
                MockWebServer.RawEndpointConfig(
                    path = path,
                    method = HttpMethod.Post,
                    responseBody = response.encodeToByteArray(),
                    contentType = if (stream) ContentType.Text.EventStream else ContentType.Application.Json,
                    onRequest = { requests += it },
                )
            )
        )
        try {
            val client = OpenAILLMClient(
                apiKey = "test-key",
                settings = OpenAIClientSettings(baseUrl = server.url()),
                httpClientFactory = factory,
            )
            // Real sockets need real time, so the transport must not see the virtual clock.
            assertEquals("ok", withContext(Dispatchers.IO) { client.use { call(it) } })
        } finally {
            server.stop()
        }

        val request = requests.single()
        assertEquals(HttpMethod.Post, request.method)
        val contentType = assertNotNull(request.headers.getAll(HttpHeaders.ContentType)).single()
        assertEquals(ContentType.Application.Json, ContentType.parse(contentType).withoutParameters())
        assertEquals(listOf("Bearer test-key"), request.headers.getAll(HttpHeaders.Authorization))
        val body = request.body.decodeToString()
        val json = Json.parseToJsonElement(body).jsonObject
        assertEquals(model.id, json.getValue("model").jsonPrimitive.content)
        assertEquals(stream, json["stream"]?.jsonPrimitive?.boolean ?: false)
        assertContains(body, "Hello from the test")
    }

    private suspend fun OpenAILLMClient.text(prompt: Prompt): String =
        execute(prompt, model, emptyList()).parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.text }

    private suspend fun OpenAILLMClient.streamedText(prompt: Prompt): String =
        executeStreaming(prompt, model, emptyList()).toList()
            .filterIsInstance<StreamFrame.TextDelta>().joinToString("") { it.text }

    private companion object {
        val model = OpenAIModels.Chat.GPT4o
        val chatPrompt = prompt(OpenAIChatParams())
        val responsesPrompt = prompt(OpenAIResponsesParams())

        fun prompt(params: LLMParams) = Prompt.build("content-type", params) { user("Hello from the test") }

        fun events(vararg data: String) = data.joinToString("") { "data: $it\n\n" }

        const val CHAT_RESPONSE =
            """{"id":"chat_1","object":"chat.completion","created":1,"model":"gpt-4o","choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}]}"""
        val CHAT_EVENTS = events(
            """{"id":"chat_1","object":"chat.completion.chunk","created":1,"model":"gpt-4o","choices":[{"index":0,"delta":{"role":"assistant","content":"ok"},"finish_reason":null}]}""",
            """{"id":"chat_1","object":"chat.completion.chunk","created":1,"model":"gpt-4o","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
            "[DONE]",
        )

        const val MESSAGE =
            """{"type":"message","id":"msg_1","role":"assistant","status":"completed","content":[{"type":"output_text","text":"ok","annotations":[]}]}"""
        const val RESPONSE =
            """{"id":"resp_1","object":"response","created_at":1,"status":"completed","model":"gpt-4o","output":[$MESSAGE],"parallel_tool_calls":true,"text":{"format":{"type":"text"}}}"""
        val RESPONSE_EVENTS = events(
            """{"type":"response.output_text.delta","item_id":"msg_1","output_index":0,"content_index":0,"delta":"ok","sequence_number":1}""",
            """{"type":"response.completed","sequence_number":2,"response":$RESPONSE}""",
        )
    }
}
