package ai.koog.prompt.executor.clients.deepseek

import ai.koog.http.client.KoogHttpClient
import ai.koog.prompt.Prompt
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The shared Chat Completions choice models read a string `reasoning` field as `reasoning_content`
 * unless `reasoning_content` is present.
 */
class DeepSeekReasoningFieldTest {
    @Test
    fun testStreamedReasoningFieldIsEmittedAndReasoningContentWins() = runTest {
        val frames = client(
            stream = listOf(
                chunk("""{"reasoning":"Add "}"""),
                chunk("""{"reasoning":"Alias.","reasoning_content":"the numbers."}"""),
                chunk("""{"reasoning":{"effort":"low"},"content":"18"}"""),
            ),
        ).executeStreaming(prompt, DeepSeekModels.DeepSeekV4Flash).toList()

        assertEquals(listOf("Add ", "the numbers."), frames.filterIsInstance<StreamFrame.ReasoningDelta>().map { it.text })
        assertEquals(listOf("18"), frames.filterIsInstance<StreamFrame.TextDelta>().map { it.text })
    }

    @Test
    fun testNonStreamingReasoningFieldBecomesReasoningPart() = runTest {
        for ((fields, expected) in listOf(
            """"reasoning":"Add the numbers."""" to listOf(listOf("Add the numbers.")),
            """"reasoning":"Alias.","reasoning_content":"Primary."""" to listOf(listOf("Primary.")),
            """"reasoning":{"effort":"low"}""" to emptyList(),
        )) {
            val response = client(body = completion(fields)).execute(prompt, DeepSeekModels.DeepSeekV4Flash)

            assertEquals(expected, response.parts.filterIsInstance<MessagePart.Reasoning>().map { it.content }, fields)
            assertEquals(listOf("18"), response.parts.filterIsInstance<MessagePart.Text>().map { it.text }, fields)
        }
    }

    private val prompt = Prompt.build("reasoning-field") { user("Add 9 and 9") }

    private fun client(body: String? = null, stream: List<String> = emptyList()) =
        DeepSeekLLMClient(httpClient = ReasoningFixtureHttp(body, stream))

    private fun chunk(delta: String) =
        """{"id":"stream","object":"chat.completion.chunk","system_fingerprint":"fixture","created":0,"model":"test","choices":[{"index":0,"delta":$delta,"finish_reason":null}]}"""

    private fun completion(fields: String) =
        """{"id":"chat","object":"chat.completion","system_fingerprint":"fixture","created":0,"model":"test",
            "choices":[{"index":0,"message":{"role":"assistant",$fields,"content":"18"},"finish_reason":"stop"}],
            "usage":{"prompt_tokens":5,"completion_tokens":5,"total_tokens":10}}"""
}

private class ReasoningFixtureHttp(private val body: String?, private val events: List<String>) : KoogHttpClient {
    override val clientName: String = "reasoning-fixture"
    override suspend fun <R : Any> get(path: String, responseType: KClass<R>, parameters: Map<String, String>, headers: Map<String, String>): R = error("GET not expected")

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Any, R : Any> post(path: String, requestBody: T, requestBodyType: KClass<T>, responseType: KClass<R>, parameters: Map<String, String>, headers: Map<String, String>): R =
        checkNotNull(body) { "POST not expected" } as R

    override fun <T : Any, R : Any, O : Any> sse(path: String, requestBody: T, requestBodyType: KClass<T>, dataFilter: (String?) -> Boolean, decodeStreamingResponse: (String) -> R, processStreamingChunk: (R) -> O?, parameters: Map<String, String>, headers: Map<String, String>): Flow<O> = flow {
        events.forEach { raw ->
            if (dataFilter(raw)) processStreamingChunk(decodeStreamingResponse(raw))?.let { emit(it) }
        }
    }

    override fun <T : Any> lines(path: String, requestBody: T, requestBodyType: KClass<T>, parameters: Map<String, String>, headers: Map<String, String>): Flow<String> = error("lines not expected")
    override fun close() = Unit
}
