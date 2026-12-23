package ai.koog.prompt.executor.clients.openai

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.http.client.KoogHttpClient
import ai.koog.http.client.KoogHttpClientException
import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.clients.ImageInputException
import ai.koog.prompt.executor.clients.LLMClientException
import ai.koog.prompt.executor.clients.openai.azure.AzureOpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.base.models.ReasoningEffort
import ai.koog.prompt.executor.clients.openai.models.Item
import ai.koog.prompt.executor.clients.openai.models.OpenAIAnnotations
import ai.koog.prompt.executor.clients.openai.models.OpenAIInclude
import ai.koog.prompt.executor.clients.openai.models.OpenAIInputStatus
import ai.koog.prompt.executor.clients.openai.models.OpenAIResponsesAPIResponse
import ai.koog.prompt.executor.clients.openai.models.OpenAIStreamEvent
import ai.koog.prompt.executor.clients.openai.models.OpenAITextConfig
import ai.koog.prompt.executor.clients.openai.models.OutputContent
import ai.koog.prompt.executor.clients.openai.models.ReasoningConfig
import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.AttachmentSource
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.PromptCacheControl
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.prompt.streaming.toMessageResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

internal fun reversedParallelLookupPrompt(params: LLMParams, firstCallFailed: Boolean = false): Prompt = Prompt(
    id = "reversed-parallel-lookup",
    params = params,
    messages = listOf(
        Message.Assistant(
            parts = listOf(
                MessagePart.Tool.Call("call_1", "lookup", """{"label":"alpha"}""", providerItemId = "fc_first"),
                MessagePart.Tool.Call("call_2", "lookup", """{"label":"beta"}""", providerItemId = "fc_second"),
            ),
            metaInfo = ResponseMetaInfo.Empty,
        ),
        Message.User(
            parts = listOf(
                MessagePart.Tool.Result("call_2", "lookup", "A71", isError = !firstCallFailed),
                MessagePart.Tool.Result("call_1", "lookup", "B28", isError = firstCallFailed),
            ),
            metaInfo = RequestMetaInfo.Empty,
        ),
    ),
)

internal fun expectedParallelLookupResults(firstCallFailed: Boolean): List<Pair<String, String>> =
    if (firstCallFailed) {
        listOf("call_1" to """{"status":"error","output":"B28"}""", "call_2" to "A71")
    } else {
        listOf("call_1" to "B28", "call_2" to """{"status":"error","output":"A71"}""")
    }

class OpenAIResponsesParityTest {
    @Test
    fun testSnapshotSamplingUsesModelSpecificDefaultEffort() = runTest {
        val transport = ScriptedResponsesTransport(postResponses = ArrayDeque(List(3) { response() }))
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        val gpt54 = OpenAIModels.Chat.GPT5_4.copy(id = "gpt-5.4-2026-03-05")
        val gpt55 = OpenAIModels.Chat.GPT5_5.copy(id = "gpt-5.5-2026-04-23")
        val defaults = OpenAIResponsesParams(temperature = 0.7)
        val none = OpenAIResponsesParams(temperature = 0.7, reasoning = ReasoningConfig(effort = ReasoningEffort.NONE))

        client.execute(Prompt.build("gpt-5.4-default", defaults) { user("Hello") }, gpt54)
        client.execute(Prompt.build("gpt-5.5-default", defaults) { user("Hello") }, gpt55)
        client.execute(Prompt.build("gpt-5.5-none", none) { user("Hello") }, gpt55)

        val (default54, default55, explicitNone) = transport.requests.map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(0.7, default54.getValue("temperature").jsonPrimitive.double)
        assertTrue("temperature" !in default55)
        assertTrue("reasoning" !in default54)
        assertTrue("reasoning" !in default55)
        assertEquals(0.7, explicitNone.getValue("temperature").jsonPrimitive.double)
    }

    @Test
    fun testProSnapshotOmitsTemperatureWithDefaultEffort() = runTest {
        val transport = ScriptedResponsesTransport(postResponses = ArrayDeque(listOf(response())))
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        val model = OpenAIModels.Chat.GPT5_5Pro.copy(id = "gpt-5.5-pro-2026-04-23")
        val params = OpenAIResponsesParams(additionalProperties = mapOf("temperature" to JsonPrimitive(0.7)))

        client.execute(Prompt.build("pro-snapshot-default", params) { user("Hello") }, model)

        val request = Json.parseToJsonElement(transport.requests.single()).jsonObject
        assertEquals(model.id, request.getValue("model").jsonPrimitive.content)
        assertTrue("temperature" !in request)
        assertTrue("reasoning" !in request)
    }

    @Test
    fun testSnapshotResponsesFiltersTypedAndAdditionalSamplingFields() = runTest {
        val models = listOf(
            OpenAIModels.Chat.GPT5_4.copy(id = "gpt-5.4-2026-03-05"),
            OpenAIModels.Chat.GPT5_2.copy(id = "gpt-5.2-2025-12-11"),
        )
        val typed = OpenAIResponsesParams(
            topP = 0.8,
            topLogprobs = 3,
            logprobs = true,
            include = listOf(OpenAIInclude.OUTPUT_TEXT_LOGPROBS, OpenAIInclude.REASONING_ENCRYPTED_CONTENT),
            reasoning = ReasoningConfig(effort = ReasoningEffort.HIGH),
        )
        val raw = OpenAIResponsesParams(
            additionalProperties = Json.parseToJsonElement(
                """{"reasoning":{"effort":"high"},"temperature":0.7,"top_p":0.8,"top_logprobs":3,"logprobs":true,
                    "include":["message.output_text.logprobs","reasoning.encrypted_content"]}"""
            ).jsonObject,
        )
        val none = typed.copy(reasoning = ReasoningConfig(effort = ReasoningEffort.NONE))
        val params = listOf(typed, raw, none)
        val transport = ScriptedResponsesTransport(postResponses = ArrayDeque(List(models.size * params.size) { response() }))
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        for (model in models) {
            for (settings in params) {
                client.execute(Prompt.build("snapshot-sampling", settings) { user("Hello") }, model)
            }
        }

        for ((index, requests) in transport.requests.chunked(params.size).withIndex()) {
            val (typedHigh, rawHigh, explicitNone) = requests.map { Json.parseToJsonElement(it).jsonObject }
            for (request in listOf(typedHigh, rawHigh)) {
                assertEquals(models[index].id, request.getValue("model").jsonPrimitive.content)
                assertEquals("high", request.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)
                assertTrue(setOf("temperature", "top_p", "top_logprobs", "logprobs").none { it in request })
                assertEquals(listOf("reasoning.encrypted_content"), request.getValue("include").jsonArray.map { it.jsonPrimitive.content })
            }
            assertEquals(JsonPrimitive(0.8), explicitNone["top_p"])
            assertEquals(JsonPrimitive(3), explicitNone["top_logprobs"])
            assertEquals(
                listOf("message.output_text.logprobs", "reasoning.encrypted_content"),
                explicitNone.getValue("include").jsonArray.map { it.jsonPrimitive.content },
            )
        }
    }

    @Test
    fun testProviderFailuresPreserveDetailsAndDrainPartialOutput() = runTest {
        val error = OpenAIResponsesAPIResponse.ResponseError("server_error", "Provider could not finish")
        val failures = listOf(
            OpenAIStreamEvent.ResponseFailed(response(status = OpenAIInputStatus.FAILED, error = error), 2),
            OpenAIStreamEvent.Error(error.code, error.message, sequenceNumber = 2),
        )
        for (event in failures) {
            for (partialOutput in listOf(false, true)) {
                for (pendingTool in listOf(false, true)) {
                    val events = buildList {
                        if (partialOutput) add(OpenAIStreamEvent.ResponseOutputTextDelta("msg", 0, 0, "partial", sequenceNumber = 0))
                        if (pendingTool) add(OpenAIStreamEvent.ResponseFunctionCallArgumentsDelta("call", 1, "{", 1))
                        add(event)
                    }
                    val transport = ScriptedResponsesTransport(
                        streamAttempts = ArrayDeque(listOf(events)),
                        bufferStream = true,
                    )
                    val client = OpenAILLMClient(OpenAIClientSettings(), transport)
                    val frames = mutableListOf<StreamFrame>()
                    val failure = assertFailsWith<LLMClientException> {
                        client.executeStreaming(
                            Prompt.build("failure", OpenAIResponsesParams()) { user("Hello") },
                            OpenAIModels.Chat.GPT4o,
                        ).toList(frames)
                    }
                    assertTrue(failure.message.orEmpty().contains("server_error: Provider could not finish"))
                    assertEquals(
                        if (partialOutput) listOf("partial") else emptyList(),
                        frames.filterIsInstance<StreamFrame.TextDelta>().map { it.text }
                    )
                    assertTrue(frames.none { it is StreamFrame.End })
                }
            }
        }
    }

    @Test
    fun testFailedResponsesNeverReturnPartialOrEmptySuccess() = runTest {
        for (output in listOf(emptyList(), response().output)) {
            val transport = ScriptedResponsesTransport(
                postResponses = ArrayDeque(
                    listOf(
                        response(
                            output,
                            status = OpenAIInputStatus.FAILED,
                            error = OpenAIResponsesAPIResponse.ResponseError("server_error", "Provider could not finish")
                        )
                    )
                )
            )
            val client = OpenAILLMClient(OpenAIClientSettings(), transport)
            val failure = assertFailsWith<LLMClientException> {
                client.execute(Prompt.build("failure", OpenAIResponsesParams()) { user("Hello") }, OpenAIModels.Chat.GPT4o)
            }
            assertTrue(failure.message.orEmpty().contains("server_error: Provider could not finish"))
        }
    }

    @Test
    fun testProviderFailuresWithoutMessagesUseFallback() = runTest {
        val missingMessage = Json.decodeFromString<OpenAIStreamEvent>(
            """{"type":"error","code":"server_error","sequenceNumber":1}"""
        )
        val missingResponseMessage = Json.decodeFromString<OpenAIResponsesAPIResponse.ResponseError>(
            """{"code":"server_error"}"""
        )
        val failures = listOf(
            missingMessage,
            OpenAIStreamEvent.ResponseFailed(response(status = OpenAIInputStatus.FAILED, error = missingResponseMessage), 1),
            OpenAIStreamEvent.ResponseFailed(response(status = OpenAIInputStatus.FAILED), 1),
            OpenAIStreamEvent.Error(message = " ", sequenceNumber = 1),
        )
        for (event in failures) {
            val transport = ScriptedResponsesTransport(streamAttempts = ArrayDeque(listOf(listOf(event))))
            val failure = assertFailsWith<LLMClientException> {
                OpenAILLMClient(OpenAIClientSettings(), transport).executeStreaming(
                    Prompt.build("failure", OpenAIResponsesParams()) { user("Hello") },
                    OpenAIModels.Chat.GPT4o,
                ).toList()
            }
            assertTrue(failure.message.orEmpty().contains("OpenAI response failed without an error message"))
        }
    }

    @Test
    fun testFailedResultPreservesAttachmentsAndEmptyOutputs() = runTest {
        val mockUrl = "https://example.test/plot.png"
        val attachment = MessagePart.Attachment(AttachmentSource.Image(AttachmentContent.URL(mockUrl), "png"))
        val results = listOf(
            MessagePart.Tool.Result("call_1", "lookup", emptyList(), isError = true),
            MessagePart.Tool.Result("call_2", "lookup", listOf(MessagePart.Text("details"), attachment), isError = true),
        )
        val saved = reversedParallelLookupPrompt(OpenAIResponsesParams(stateless = true))
        val prompt = saved.copy(messages = saved.messages.dropLast(1) + Message.User(results, RequestMetaInfo.Empty))
        val transport = ScriptedResponsesTransport(postResponses = ArrayDeque(listOf(response())))
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        client.execute(prompt, OpenAIModels.Chat.GPT6Luna)
        val items = Json.parseToJsonElement(transport.requests.single()).jsonObject.getValue("input").jsonArray
        assertEquals("""{"status":"error","output":""}""", items[2].jsonObject.getValue("output").jsonPrimitive.content)
        val mixed = items[3].jsonObject.getValue("output").jsonArray
        assertEquals("""{"status":"error"}""", mixed[0].jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals("details", mixed[1].jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals(mockUrl, mixed[2].jsonObject.getValue("image_url").jsonPrimitive.content)
    }

    @Test
    fun testRecordingAndTextKeepTheirOrderInBothExecutionModes() = runTest {
        val transport = ScriptedResponsesTransport(
            postResponses = ArrayDeque(listOf(response())),
            streamAttempts = ArrayDeque(listOf(listOf(OpenAIStreamEvent.ResponseCompleted(response(), 1)))),
        )
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        val prompt = recordingPrompt(recording("webm", "audio/webm;codecs=opus"))
        client.execute(prompt, OpenAIModels.Chat.GPT6_3Astra)
        client.executeStreaming(prompt, OpenAIModels.Chat.GPT6_3Astra).toList()

        assertEquals(2, transport.requests.size)
        transport.requests.forEach { request ->
            assertEquals(
                Json.parseToJsonElement(
                    """[{"type":"input_audio","audio_url":"data:audio/webm;base64,AQID"},{"type":"input_text","text":"Transcribe this recording."}]"""
                ),
                Json.parseToJsonElement(request).jsonObject.getValue("input").jsonArray.single().jsonObject["content"],
            )
        }
    }

    @Test
    fun testRecordingsCarryCacheBreakpointsInMessagesAndToolResults() = runTest {
        val attachment = MessagePart.Attachment(recording("wav"), PromptCacheControl(cacheable = true))
        val prompt = Prompt.build("cached-recording", OpenAIResponsesParams()) {
            user(listOf(MessagePart.Tool.Result("call_1", "record", listOf(attachment)), attachment))
        }
        val transport = ScriptedResponsesTransport(postResponses = ArrayDeque(listOf(response())))
        OpenAILLMClient(OpenAIClientSettings(), transport).execute(prompt, OpenAIModels.Chat.GPT6_3Astra)
        val input = Json.parseToJsonElement(transport.requests.single()).jsonObject.getValue("input").jsonArray
        val expected = Json.parseToJsonElement(
            """[{"type":"input_audio","audio_url":"data:audio/wav;base64,AQID","prompt_cache_breakpoint":{"mode":"explicit"}}]"""
        )
        assertEquals(expected, input[0].jsonObject["output"])
        assertEquals(expected, input[1].jsonObject["content"])
    }

    @Test
    fun testRecordingTypesUseTheNamesResponsesAccepts() = runTest {
        val expected = mapOf(
            recording("wav") to "audio/wav",
            recording("x-wav") to "audio/wav",
            recording("wav", "audio/wave") to "audio/wav",
            recording("wav", "audio/vnd.wave") to "audio/wav",
            recording("mp3") to "audio/mpeg",
            recording("mp3", "audio/mpeg") to "audio/mpeg",
            recording("m4a") to "audio/mp4",
            recording("m4a", "audio/x-m4a") to "audio/mp4",
            recording("mp4") to "audio/mp4",
            recording("webm", "Audio/WebM; codecs=opus") to "audio/webm",
            recording("ogg", "audio/ogg;codecs=opus") to "audio/ogg",
        )
        expected.forEach { (source, type) ->
            val transport = ScriptedResponsesTransport(postResponses = ArrayDeque(listOf(response())))
            OpenAILLMClient(OpenAIClientSettings(), transport).execute(recordingPrompt(source), OpenAIModels.Chat.GPT6_3Astra)
            val content = Json.parseToJsonElement(transport.requests.single()).jsonObject.getValue("input")
                .jsonArray.single().jsonObject.getValue("content").jsonArray
            assertEquals("data:$type;base64,AQID", content.first().jsonObject.getValue("audio_url").jsonPrimitive.content)
        }
    }

    @Test
    fun testUnusableRecordingsFailBeforeDispatch() = runTest {
        val url = AttachmentSource.Audio(AttachmentContent.URL("https://example.test/speech.mp3"), "mp3", "audio/mpeg")
        val transport = ScriptedResponsesTransport()
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        listOf(recording("flac"), recording("pcm"), url).forEach { source ->
            val prompt = recordingPrompt(source)
            listOf<suspend () -> Unit>(
                { client.execute(prompt, OpenAIModels.Chat.GPT6_3Astra) },
                { client.executeStreaming(prompt, OpenAIModels.Chat.GPT6_3Astra).toList() },
            ).forEach { send ->
                val message = assertFailsWith<LLMClientException> { send() }.message.orEmpty()
                listOf("audio/wav", "audio/mpeg", "audio/mp4", "audio/webm", "audio/ogg").forEach {
                    assertTrue(it in message, message)
                }
            }
        }
        assertFails { client.execute(recordingPrompt(recording("wav")), OpenAIModels.Chat.GPT6_2Astra) }
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun testToolResultRecordingRequiresAudioCapability() = runTest {
        val result = MessagePart.Tool.Result(
            "call_1",
            "record",
            listOf(
                MessagePart.Text("details"),
                MessagePart.Attachment(recording("m4a")),
                MessagePart.Attachment(recording("flac")),
            ),
        )
        val prompt = Prompt.build("tool-recording", OpenAIResponsesParams()) { user(listOf(result)) }
        val text = """{"type":"input_text","text":"details"}"""
        mapOf(
            OpenAIModels.Chat.GPT6_3Astra to """[$text,{"type":"input_audio","audio_url":"data:audio/mp4;base64,AQID"}]""",
            OpenAIModels.Chat.GPT6_2Astra to "[$text]",
        ).forEach { (model, expected) ->
            val transport = ScriptedResponsesTransport(postResponses = ArrayDeque(listOf(response())))
            OpenAILLMClient(OpenAIClientSettings(), transport).execute(prompt, model)
            val item = Json.parseToJsonElement(transport.requests.single()).jsonObject.getValue("input").jsonArray.single()
            assertEquals(Json.parseToJsonElement(expected), item.jsonObject["output"])
        }
    }

    @Test
    fun testGpt63ChatRejectsRecordingsBeforeDispatch() = runTest {
        val transport = ScriptedResponsesTransport()
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        val prompt = recordingPrompt(recording("wav"), OpenAIChatParams())
        listOf(
            OpenAIModels.Chat.GPT6_3Astra,
            OpenAIModels.Chat.GPT6_3Astra.copy(id = "astra63-deployment"),
        ).forEach { model ->
            listOf<suspend () -> Unit>(
                { client.execute(prompt, model) },
                { client.executeStreaming(prompt, model).toList() },
            ).forEach { send ->
                assertTrue("OpenAIResponsesParams" in assertFails { send() }.message.orEmpty())
            }
        }
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun testGptAudioChatStillAcceptsRecordings() = runTest {
        val completion =
            """{"id":"chat_1","object":"chat.completion","created":1,"model":"gpt-audio","choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}]}"""
        val transport = ScriptedResponsesTransport(postResponses = ArrayDeque(listOf(completion)))
        OpenAILLMClient(OpenAIClientSettings(), transport)
            .execute(recordingPrompt(recording("wav"), OpenAIChatParams()), OpenAIModels.Audio.GptAudio)
        val message = Json.parseToJsonElement(transport.requests.single()).jsonObject.getValue("messages").jsonArray.single()
        assertEquals(
            Json.parseToJsonElement("""{"type":"input_audio","input_audio":{"data":"AQID","format":"wav"}}"""),
            message.jsonObject.getValue("content").jsonArray.first(),
        )
    }

    private fun recording(format: String, mimeType: String = "audio/$format"): AttachmentSource.Audio =
        AttachmentSource.Audio(AttachmentContent.Binary.Bytes(byteArrayOf(1, 2, 3)), format, mimeType)

    private fun recordingPrompt(source: AttachmentSource.Audio, params: LLMParams = OpenAIResponsesParams()): Prompt =
        Prompt.build("recording", params) {
            user {
                audio(source)
                text("Transcribe this recording.")
            }
        }

    @Test
    fun testSuccessfulLiteralErrorEnvelopeRemainsDistinguishable() {
        val literal = """{"status":"error","output":"receipt"}"""
        val failed = MessagePart.Tool.Result("call_1", "lookup", "receipt", isError = true)
        val successful = MessagePart.Tool.Result("call_2", "lookup", literal)
        val saved = Prompt(listOf(Message.User(listOf(failed, successful), RequestMetaInfo.Empty)), "collision")
        val parts = saved.forOpenAIToolReplay().messages.single().parts.filterIsInstance<MessagePart.Tool.Result>()
        assertEquals(literal, parts.first().output)
        val escaped = Json.parseToJsonElement(parts.last().output).jsonObject
        assertEquals("success", escaped.getValue("status").jsonPrimitive.content)
        assertEquals(literal, escaped.getValue("output").jsonPrimitive.content)
    }

    @Test
    fun testParallelResultOrderingChangesOnlyCompleteBatchesInRequest() {
        val original = reversedParallelLookupPrompt(OpenAIResponsesParams())
        val assistant = original.messages.first()
        val turn = original.messages.last() as Message.User
        val split = turn.parts.filterIsInstance<MessagePart.Tool.Result>().map { turn.copy(parts = listOf(it.copy(isError = false))) }
        val msgs = listOf(assistant) + split
        val request = original.copy(messages = msgs + msgs).forOpenAIToolReplay()
        val expected = listOf(assistant) + split.reversed()
        assertEquals(expected + expected, request.messages)
        val text = MessagePart.Text("continue")
        val mixed = turn.copy(parts = split.flatMap { it.parts } + text)
        val mixedRequest = original.copy(messages = listOf(assistant, mixed)).forOpenAIToolReplay()
        assertEquals(split.reversed().flatMap { it.parts } + text, mixedRequest.messages.last().parts)
        assertEquals(split, msgs.drop(1))
        for (history in listOf(
            listOf(assistant, split.first()),
            listOf(assistant, split.first(), split.first()),
            listOf(assistant, split.first(), Message.User("interrupt", RequestMetaInfo.Empty), split.last()),
        )) {
            val incomplete = original.copy(messages = history)
            assertEquals(incomplete, incomplete.forOpenAIToolReplay())
        }
    }

    @Test
    fun testReversedParallelResultsKeepCallIdentityInResponsesRequest() = runTest {
        for (firstCallFailed in listOf(false, true)) {
            val transport = ScriptedResponsesTransport(postResponses = ArrayDeque(listOf(response())))
            val client = OpenAILLMClient(OpenAIClientSettings(), transport)
            val saved = reversedParallelLookupPrompt(OpenAIResponsesParams(stateless = true), firstCallFailed)
            client.execute(saved, OpenAIModels.Chat.GPT6Luna)
            val original = (saved.messages.last() as Message.User).parts.first() as MessagePart.Tool.Result
            assertEquals("A71", original.output)
            assertEquals(!firstCallFailed, original.isError)

            assertEquals("v1/responses", transport.paths.single())
            val items = Json.parseToJsonElement(transport.requests.single()).jsonObject.getValue("input").jsonArray
                .map { it.jsonObject }
            assertEquals(
                listOf("function_call", "function_call", "function_call_output", "function_call_output"),
                items.map { it.getValue("type").jsonPrimitive.content },
            )
            val calls = items.take(2)
            assertEquals(listOf("lookup", "lookup"), calls.map { it.getValue("name").jsonPrimitive.content })
            assertEquals(
                listOf("call_1" to "alpha", "call_2" to "beta"),
                calls.map {
                    val args = Json.parseToJsonElement(it.getValue("arguments").jsonPrimitive.content).jsonObject
                    it.getValue("call_id").jsonPrimitive.content to args.getValue("label").jsonPrimitive.content
                }
            )
            assertEquals(
                expectedParallelLookupResults(firstCallFailed),
                items.drop(2).map {
                    it.getValue("call_id").jsonPrimitive.content to it.getValue("output").jsonPrimitive.content
                }
            )
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun testUsageSurvivesCompleteAndIncompleteResponses() = runTest {
        val json = Json { namingStrategy = JsonNamingStrategy.SnakeCase }
        val settings = listOf(
            OpenAIClientSettings(),
            AzureOpenAIClientSettings("https://resource.openai.azure.com", "chat-deployment", "v1"),
        )
        val counts = listOf(null, 0, 12)
        val cases = settings.flatMap { config -> counts.flatMap { read -> counts.map { write -> Triple(config, read, write) } } }
        cases.forEach { (config, breakdown, cacheWrite) ->
            val inputDetails = listOfNotNull(
                breakdown?.let { "\"cached_tokens\":$it" },
                cacheWrite?.let { "\"cache_write_tokens\":$it" },
            ).joinToString(",")
            val details = if (inputDetails.isEmpty()) {
                ""
            } else {
                ""","input_tokens_details":{$inputDetails},"output_tokens_details":{"reasoning_tokens":${breakdown ?: "null"}}"""
            }
            val usage = json.decodeFromString<OpenAIResponsesAPIResponse.Usage>(
                """{"input_tokens":100,"output_tokens":40,"total_tokens":140$details}"""
            )
            val output = response(usage = usage)
            val transport = ScriptedResponsesTransport(
                postResponses = ArrayDeque(listOf(output)),
                streamAttempts = ArrayDeque(
                    listOf(
                        listOf(OpenAIStreamEvent.ResponseCompleted(output, 1)),
                        listOf(OpenAIStreamEvent.ResponseIncomplete(output, 1)),
                    )
                ),
            )
            val client = OpenAILLMClient(config, transport)
            val prompt = Prompt.build("usage", params = OpenAIResponsesParams()) { user("Hello") }
            val metadata = listOf(
                client.execute(prompt, OpenAIModels.Chat.GPT4o).metaInfo,
                client.executeStreaming(prompt, OpenAIModels.Chat.GPT4o).toList().filterIsInstance<StreamFrame.End>().single().metaInfo!!,
                client.executeStreaming(prompt, OpenAIModels.Chat.GPT4o).toList().filterIsInstance<StreamFrame.End>().single().metaInfo!!,
            )
            metadata.forEach { meta ->
                assertEquals(100, meta.inputTokensCount)
                assertEquals(40, meta.outputTokensCount)
                assertEquals(140, meta.totalTokensCount)
                assertEquals(breakdown, meta.cacheReadTokensCount)
                assertEquals(breakdown, meta.reasoningTokensCount)
                assertEquals(cacheWrite, meta.cacheWriteTokensCount)
            }
        }
    }

    @Test
    fun testAstraDefaultResponsesToolCallsAndStreamingAgree() = runTest {
        val toolCall = Item.FunctionToolCall(
            arguments = "{}",
            callId = "call_lookup",
            name = "lookup",
            id = "function_provider",
            status = OpenAIInputStatus.COMPLETED,
        )
        val output = response(listOf(toolCall))
        val transport = ScriptedResponsesTransport(
            postResponses = ArrayDeque(listOf(output)),
            streamAttempts = ArrayDeque(
                listOf(
                    listOf(
                        OpenAIStreamEvent.ResponseOutputItemDone(item = toolCall, outputIndex = 0, sequenceNumber = 1),
                        OpenAIStreamEvent.ResponseCompleted(response = output, sequenceNumber = 2),
                    )
                )
            ),
        )
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        val prompt = Prompt.build("astra-tools", params = LLMParams(temperature = 0.4)) { user("Look this up") }
        val tools = listOf(ToolDescriptor("lookup", "Look up the answer"))
        val nonStream = client.execute(prompt, OpenAIModels.Chat.GPT6Astra, tools)
        val streamed = client.executeStreaming(prompt, OpenAIModels.Chat.GPT6Astra, tools).toList().toMessageResponse()
        assertEquals(nonStream.parts, streamed.parts)
        val call = assertIs<MessagePart.Tool.Call>(nonStream.parts.single())
        assertEquals("lookup", call.tool)
        assertEquals("call_lookup", call.id)
        assertEquals(listOf("v1/responses", "v1/responses"), transport.paths)
        transport.requests.forEach { payload ->
            val request = Json.parseToJsonElement(payload).jsonObject
            assertEquals("gpt-6-astra", request.getValue("model").jsonPrimitive.content)
            assertTrue("temperature" !in request)
            val tool = request.getValue("tools").jsonArray.single().jsonObject
            assertEquals("function", tool.getValue("type").jsonPrimitive.content)
            assertEquals("lookup", tool.getValue("name").jsonPrimitive.content)
        }
    }

    @Test
    fun testAstraReplaysToolResultsAndEncryptedReasoning() = runTest {
        val transport = ScriptedResponsesTransport(postResponses = ArrayDeque(listOf(response())))
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        val prompt = Prompt(
            messages = listOf(
                Message.Assistant(
                    parts = listOf(
                        MessagePart.Reasoning(content = emptyList(), encrypted = "opaque", providerItemId = "reason_1"),
                        MessagePart.Tool.Call("call_1", "lookup", "{}", providerItemId = "function_1"),
                    ),
                    metaInfo = ResponseMetaInfo.Empty,
                ),
                Message.User(
                    parts = listOf(MessagePart.Tool.Result("call_1", "lookup", "found")),
                    metaInfo = RequestMetaInfo.Empty,
                ),
            ),
            id = "astra-tool-result",
            params = OpenAIResponsesParams(stateless = true, include = listOf(OpenAIInclude.OUTPUT_TEXT_LOGPROBS)),
        )
        val result = client.execute(prompt, OpenAIModels.Chat.GPT6Astra)
        assertEquals("ok", assertIs<MessagePart.Text>(result.parts.single()).text)
        val request = Json.parseToJsonElement(transport.requests.single()).jsonObject
        assertEquals(
            listOf("reasoning.encrypted_content"),
            request.getValue("include").jsonArray.map {
                it.jsonPrimitive.content
            }
        )
        val input = request.getValue("input").jsonArray.map { it.jsonObject }
        assertEquals("opaque", input[0].getValue("encrypted_content").jsonPrimitive.content)
        assertEquals("function_call", input[1].getValue("type").jsonPrimitive.content)
        assertEquals("function_call_output", input[2].getValue("type").jsonPrimitive.content)
        assertEquals("call_1", input[2].getValue("call_id").jsonPrimitive.content)
        assertEquals("found", input[2].getValue("output").jsonPrimitive.content)
    }

    @Test
    fun testStatelessRequestReplaysCompleteTypedHistoryWithProviderIdentities() = runTest {
        val transport = ScriptedResponsesTransport(postResponses = ArrayDeque(listOf(response())))
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        val prompt = Prompt(
            messages = listOf(
                Message.Assistant(
                    parts = listOf(
                        MessagePart.Text("prior text", providerItemId = "msg_provider"),
                        MessagePart.Reasoning(
                            content = emptyList(),
                            encrypted = "opaque+bytes==",
                            providerItemId = "reason_provider",
                        ),
                        MessagePart.Tool.Call(
                            id = "call_function",
                            tool = "lookup",
                            args = "{}",
                            providerItemId = "function_provider",
                        ),
                        MessagePart.CodeExecution(
                            id = "execution_local",
                            code = "print(1)",
                            containerId = "container_prior",
                            providerItemId = "code_provider",
                        ),
                        MessagePart.HostedExecution.Result(
                            output = "done",
                            generatedFiles = listOf(
                                MessagePart.GeneratedFile(
                                    providerFileId = "file_nested",
                                    containerId = "container_prior",
                                    filename = "nested.csv",
                                    providerItemId = "nested_file_provider",
                                )
                            ),
                            executionId = "hosted_local",
                            containerId = "container_prior",
                            providerItemId = "hosted_provider",
                        ),
                        MessagePart.GeneratedFile(
                            providerFileId = "file_generated",
                            containerId = "container_prior",
                            filename = "result.csv",
                            providerItemId = "file_provider",
                        ),
                    ),
                    metaInfo = ResponseMetaInfo.Empty,
                ),
                Message.User(
                    parts = listOf(
                        MessagePart.Tool.Result(
                            id = "call_function",
                            tool = "lookup",
                            output = "result",
                            providerItemId = "result_provider",
                        ),
                        MessagePart.Text("next question"),
                    ),
                    metaInfo = RequestMetaInfo.Empty,
                ),
            ),
            id = "stateless-replay",
            params = OpenAIResponsesParams(
                store = false,
                include = listOf(OpenAIInclude.OUTPUT_TEXT_LOGPROBS),
                codeInterpreter = OpenAICodeInterpreterConfig(containerId = "container_active"),
                stateless = true,
            ),
        )

        client.execute(prompt, OpenAIModels.Chat.GPT5_5Pro)

        val request = Json.parseToJsonElement(transport.requests.single()).jsonObject
        assertEquals(false, request.getValue("store").jsonPrimitive.content.toBoolean())
        assertTrue("previous_response_id" !in request)
        assertEquals(
            listOf("message.output_text.logprobs", "reasoning.encrypted_content"),
            request.getValue("include").jsonArray.map { it.jsonPrimitive.content },
        )
        val input = request.getValue("input").jsonArray.map { it.jsonObject }
        assertEquals(
            listOf(
                "msg_provider",
                "reason_provider",
                "function_provider",
                "code_provider",
                "hosted_provider",
                "nested_file_provider",
                "file_provider",
                "result_provider",
                null,
            ),
            input.map { it["id"]?.jsonPrimitive?.content },
        )
        assertEquals("call_function", input[2].getValue("call_id").jsonPrimitive.content)
        assertEquals("call_function", input[7].getValue("call_id").jsonPrimitive.content)
        assertEquals("opaque+bytes==", input[1].getValue("encrypted_content").jsonPrimitive.content)
        assertEquals(
            "container_active",
            request.getValue("tools").jsonArray.single().jsonObject
                .getValue("container").jsonPrimitive.content
        )
    }

    @Test
    fun testEncryptedOnlyStreamingAndNonStreamingConvergeLosslessly() = runTest {
        val encrypted = "AAECAwQF+/=="
        val response = response(
            listOf(
                Item.Reasoning(
                    id = "reason_provider",
                    summary = emptyList(),
                    content = null,
                    encryptedContent = encrypted,
                    status = OpenAIInputStatus.COMPLETED,
                ),
                Item.OutputMessage(
                    content = listOf(
                        OutputContent.Text(
                            text = "file ready",
                            annotations = listOf(
                                OpenAIAnnotations.ContainerFileCitation(
                                    containerId = "container_1",
                                    fileId = "file_1",
                                    filename = "result.csv",
                                    startIndex = 0,
                                    endIndex = 10,
                                )
                            ),
                        )
                    ),
                    id = "message_provider",
                    status = OpenAIInputStatus.COMPLETED,
                ),
                Item.CodeInterpreterToolCall(
                    code = "print('ready')",
                    containerId = "container_1",
                    id = "code_provider",
                    outputs = listOf(Item.CodeInterpreterToolCall.Output.Logs("ready\n")),
                    status = OpenAIInputStatus.COMPLETED,
                ),
            )
        )
        val nonStream = OpenAILLMClient(
            OpenAIClientSettings(),
            ScriptedResponsesTransport(postResponses = ArrayDeque(listOf(response))),
        ).execute(prompt(), OpenAIModels.Chat.GPT4o)

        val events = listOf(
            OpenAIStreamEvent.ResponseOutputItemDone(
                item = response.output[0],
                outputIndex = 0,
                sequenceNumber = 1,
            ),
            OpenAIStreamEvent.ResponseOutputTextAnnotationAdded(
                itemId = "message_provider",
                outputIndex = 1,
                contentIndex = 0,
                annotationIndex = 0,
                annotation = Json.parseToJsonElement(
                    """{"type":"container_file_citation","container_id":"container_1","file_id":"file_1","filename":"result.csv","start_index":0,"end_index":10}"""
                ).jsonObject,
                sequenceNumber = 2,
            ),
            OpenAIStreamEvent.ResponseOutputTextDone(
                itemId = "message_provider",
                outputIndex = 1,
                contentIndex = 0,
                text = "file ready",
                sequenceNumber = 3,
            ),
            OpenAIStreamEvent.ResponseOutputItemDone(
                item = response.output[2],
                outputIndex = 2,
                sequenceNumber = 4,
            ),
            OpenAIStreamEvent.ResponseCompleted(response, sequenceNumber = 5),
        )
        val streamed = OpenAILLMClient(
            OpenAIClientSettings(),
            ScriptedResponsesTransport(streamAttempts = ArrayDeque(listOf(events))),
        ).executeStreaming(prompt(), OpenAIModels.Chat.GPT4o).toList().toMessageResponse()

        assertEquals(nonStream.parts, streamed.parts)
        val reasoning = assertIs<MessagePart.Reasoning>(streamed.parts[0])
        assertEquals(encrypted, reasoning.encrypted)
        assertEquals("reason_provider", reasoning.providerItemId)
        val text = assertIs<MessagePart.Text>(streamed.parts[1])
        assertEquals("message_provider", text.providerItemId)
        assertEquals("file_1", text.generatedFileCitations.single().providerFileId)
        assertIs<MessagePart.CodeExecution>(streamed.parts[2])
        assertIs<MessagePart.HostedExecution.Request>(streamed.parts[3])
        assertIs<MessagePart.HostedExecution.Result>(streamed.parts[4])
        assertEquals(5, streamed.parts.size)
    }

    @Test
    fun testCodeInterpreterResponseRoundTripsAsOneReplayItem() = runTest {
        val providerItem = Item.CodeInterpreterToolCall(
            code = "print('round trip')",
            containerId = "container_round_trip",
            id = "code_round_trip",
            outputs = listOf(Item.CodeInterpreterToolCall.Output.Logs("round trip\n")),
            status = OpenAIInputStatus.COMPLETED,
        )
        val transport = ScriptedResponsesTransport(
            postResponses = ArrayDeque(
                listOf(
                    response(listOf(providerItem)),
                    response(),
                )
            ),
        )
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        val firstResponse = client.execute(prompt(), OpenAIModels.Chat.GPT4o)

        assertEquals(3, firstResponse.parts.size)
        val canonicalPart = assertIs<MessagePart.CodeExecution>(firstResponse.parts.first())
        assertIs<MessagePart.HostedExecution.Request>(firstResponse.parts[1])
        assertIs<MessagePart.HostedExecution.Result>(firstResponse.parts[2])
        assertEquals("code_round_trip", canonicalPart.providerItemId)

        client.execute(
            Prompt(
                messages = listOf(
                    firstResponse,
                    Message.User("continue", RequestMetaInfo.Empty),
                ),
                id = "responses-round-trip",
                params = OpenAIResponsesParams(store = false, stateless = true),
            ),
            OpenAIModels.Chat.GPT4o,
        )

        val replayInput = Json.parseToJsonElement(transport.requests[1]).jsonObject
            .getValue("input").jsonArray.map { it.jsonObject }
        val replayedCodeItems = replayInput.filter {
            it["type"]?.jsonPrimitive?.content == "code_interpreter_call"
        }
        assertEquals(1, replayedCodeItems.size)
        assertEquals("code_round_trip", replayedCodeItems.single().getValue("id").jsonPrimitive.content)
        assertEquals(
            "print('round trip')",
            replayedCodeItems.single().getValue("code").jsonPrimitive.content,
        )
        assertEquals(
            "round trip\n",
            replayedCodeItems.single().getValue("outputs").jsonArray.single().jsonObject
                .getValue("logs").jsonPrimitive.content,
        )
    }

    @Test
    fun testLegacyAndHostedViewsWithOneProviderIdCanonicaliseToOneReplayItem() = runTest {
        val providerItemId = "code_shared"
        val executionId = "execution:code_shared"
        val transport = ScriptedResponsesTransport(postResponses = ArrayDeque(listOf(response())))
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)

        client.execute(
            Prompt(
                messages = listOf(
                    Message.Assistant(
                        parts = listOf(
                            MessagePart.CodeExecution(
                                id = executionId,
                                code = "print('canonical')",
                                containerId = "container_shared",
                                outputs = listOf(MessagePart.CodeExecution.Output.Logs("canonical\n")),
                                providerItemId = providerItemId,
                            ),
                            MessagePart.HostedExecution.Request(
                                code = "print('canonical')",
                                executionId = executionId,
                                containerId = "container_shared",
                                providerItemId = providerItemId,
                            ),
                            MessagePart.HostedExecution.Result(
                                output = "canonical\n",
                                executionId = executionId,
                                containerId = "container_shared",
                                providerItemId = providerItemId,
                            ),
                        ),
                        metaInfo = ResponseMetaInfo.Empty,
                    ),
                    Message.User("continue", RequestMetaInfo.Empty),
                ),
                id = "canonical-code-replay",
                params = OpenAIResponsesParams(store = false, stateless = true),
            ),
            OpenAIModels.Chat.GPT4o,
        )

        val replayedCodeItems = Json.parseToJsonElement(transport.requests.single()).jsonObject
            .getValue("input").jsonArray.map { it.jsonObject }
            .filter { it["type"]?.jsonPrimitive?.content == "code_interpreter_call" }
        assertEquals(1, replayedCodeItems.size)
        assertEquals(providerItemId, replayedCodeItems.single().getValue("id").jsonPrimitive.content)
    }

    @Test
    fun testStaleContainerRetriesOnceBeforeFirstProviderFrame() = runTest {
        val stale = KoogHttpClientException(
            clientName = "fixture",
            statusCode = 404,
            errorBody = staleContainerError(),
        )
        val transport = ScriptedResponsesTransport(
            postResponses = ArrayDeque(listOf(stale, response())),
        )
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)

        val result = client.execute(
            prompt(
                OpenAIResponsesParams(
                    store = false,
                    stateless = true,
                    codeInterpreter = OpenAICodeInterpreterConfig(
                        fileIds = listOf("file_1"),
                        containerId = "stale_container",
                    ),
                )
            ),
            OpenAIModels.Chat.GPT4o,
        )

        assertEquals(2, transport.requests.size)
        val retryTool = Json.parseToJsonElement(transport.requests[1]).jsonObject
            .getValue("tools").jsonArray.single().jsonObject
        assertEquals(
            listOf("file_1"),
            retryTool.getValue("container").jsonObject.getValue("file_ids").jsonArray.map {
                it.jsonPrimitive.content
            },
        )
        assertEquals(
            "stale_container_recovered",
            assertIs<MessagePart.HostedExecution.Progress>(result.parts.first()).message,
        )
        assertEquals(
            "stale-container-recovery:stale_container",
            assertIs<MessagePart.HostedExecution.Progress>(result.parts.first()).executionId,
        )
    }

    @Test
    fun testStaleContainerNeverRetriesAfterFirstProviderFrame() = runTest {
        val failure = KoogHttpClientException(
            clientName = "fixture",
            statusCode = 404,
            errorBody = staleContainerError(),
        )
        val firstFrameThenFailure = listOf<Any>(
            OpenAIStreamEvent.ResponseOutputTextDelta(
                itemId = "message_provider",
                outputIndex = 0,
                contentIndex = 0,
                delta = "partial",
                sequenceNumber = 1,
            ),
            failure,
        )
        val transport = ScriptedResponsesTransport(
            streamAttempts = ArrayDeque(listOf(firstFrameThenFailure)),
        )
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)

        assertFailsWith<LLMClientException> {
            client.executeStreaming(
                prompt(
                    OpenAIResponsesParams(
                        store = false,
                        stateless = true,
                        codeInterpreter = OpenAICodeInterpreterConfig(containerId = "stale_container"),
                    )
                ),
                OpenAIModels.Chat.GPT4o,
            ).toList()
        }
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun testUnrelatedNotFoundDoesNotReconstructContainer() = runTest {
        val unrelated = KoogHttpClientException(
            clientName = "fixture",
            statusCode = 404,
            errorBody =
            """{"error":{"message":"route for stale_container was not found","type":"invalid_request_error","param":"route","code":"container_not_found"}}""",
        )
        val transport = ScriptedResponsesTransport(
            postResponses = ArrayDeque(listOf(unrelated)),
        )
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)

        assertFailsWith<KoogHttpClientException> {
            client.execute(
                prompt(
                    OpenAIResponsesParams(
                        store = false,
                        stateless = true,
                        codeInterpreter = OpenAICodeInterpreterConfig(
                            fileIds = listOf("file_1"),
                            containerId = "stale_container",
                        ),
                    )
                ),
                OpenAIModels.Chat.GPT4o,
            )
        }
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun testStreamingStaleContainerRetriesOnceBeforeFirstProviderFrame() = runTest {
        val stale = KoogHttpClientException(
            clientName = "fixture",
            statusCode = 404,
            errorBody = staleContainerError(),
        )
        val completed = response()
        val transport = ScriptedResponsesTransport(
            streamAttempts = ArrayDeque(
                listOf(
                    listOf(stale),
                    listOf(
                        OpenAIStreamEvent.ResponseOutputTextDone(
                            itemId = "message_provider",
                            outputIndex = 0,
                            contentIndex = 0,
                            text = "ok",
                            sequenceNumber = 1,
                        ),
                        OpenAIStreamEvent.ResponseCompleted(completed, sequenceNumber = 2),
                    ),
                )
            ),
        )
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)

        val frames = client.executeStreaming(
            prompt(
                OpenAIResponsesParams(
                    store = false,
                    stateless = true,
                    codeInterpreter = OpenAICodeInterpreterConfig(containerId = "stale_container"),
                )
            ),
            OpenAIModels.Chat.GPT4o,
        ).toList()

        assertEquals(2, transport.requests.size)
        assertEquals(
            "stale_container_recovered",
            assertIs<StreamFrame.HostedExecutionUpdate>(frames.first()).let {
                assertIs<MessagePart.HostedExecution.Progress>(it.update).message
            },
        )
        assertEquals(
            "stale-container-recovery:stale_container",
            assertIs<StreamFrame.HostedExecutionUpdate>(frames.first()).let {
                assertIs<MessagePart.HostedExecution.Progress>(it.update).executionId
            },
        )
        assertIs<StreamFrame.End>(frames.last())
    }

    @Test
    fun testRecoveredNonStreamingResponseCanBeReplayed() = runTest {
        val transport = ScriptedResponsesTransport(
            postResponses = ArrayDeque(
                listOf(
                    KoogHttpClientException("fixture", 404, staleContainerError()),
                    response(),
                    response(),
                )
            ),
        )
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        val recovered = client.execute(
            prompt(
                OpenAIResponsesParams(
                    store = false,
                    stateless = true,
                    codeInterpreter = OpenAICodeInterpreterConfig(containerId = "stale_container"),
                )
            ),
            OpenAIModels.Chat.GPT4o,
        )

        assertLocalRecoveryProgressAvailable(recovered)
        client.execute(replayPrompt(recovered), OpenAIModels.Chat.GPT4o)

        assertEquals(3, transport.requests.size)
        assertLocalRecoveryProgressOmittedFromReplay(transport.requests.last())
    }

    @Test
    fun testRecoveredStreamingResponseCanBeReplayed() = runTest {
        val completed = response()
        val transport = ScriptedResponsesTransport(
            postResponses = ArrayDeque(listOf(response())),
            streamAttempts = ArrayDeque(
                listOf(
                    listOf(KoogHttpClientException("fixture", 404, staleContainerError())),
                    listOf(
                        OpenAIStreamEvent.ResponseOutputTextDone(
                            itemId = "message_provider",
                            outputIndex = 0,
                            contentIndex = 0,
                            text = "ok",
                            sequenceNumber = 1,
                        ),
                        OpenAIStreamEvent.ResponseCompleted(completed, sequenceNumber = 2),
                    ),
                )
            ),
        )
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        val recovered = client.executeStreaming(
            prompt(
                OpenAIResponsesParams(
                    store = false,
                    stateless = true,
                    codeInterpreter = OpenAICodeInterpreterConfig(containerId = "stale_container"),
                )
            ),
            OpenAIModels.Chat.GPT4o,
        ).toList().toMessageResponse()

        assertLocalRecoveryProgressAvailable(recovered)
        client.execute(replayPrompt(recovered), OpenAIModels.Chat.GPT4o)

        assertEquals(3, transport.requests.size)
        assertLocalRecoveryProgressOmittedFromReplay(transport.requests.last())
    }

    @Test
    fun testUnavailableContainerReprojectsHistoryBeforeRetry() = runTest {
        for (streaming in listOf(false, true)) {
            for (expired in listOf(false, true)) {
                val failure = if (expired) expiredContainerError() else KoogHttpClientException("fixture", 404, staleContainerError())
                val transport = ScriptedResponsesTransport(
                    postResponses = ArrayDeque(listOf(failure, response())),
                    streamAttempts = ArrayDeque(listOf(listOf(failure), listOf(OpenAIStreamEvent.ResponseCompleted(response(), 1)))),
                )
                val client = OpenAILLMClient(OpenAIClientSettings(), transport)
                var recoveries = 0
                val params = OpenAIResponsesParams(
                    stateless = true,
                    codeInterpreter = OpenAICodeInterpreterConfig(listOf("file_1"), "stale_container"),
                ).withContainerRecovery { retryPrompt, unavailable ->
                    recoveries++
                    assertEquals(1, transport.requests.size)
                    assertEquals("stale_container", unavailable.containerId)
                    assertEquals(
                        if (expired) OpenAIContainerUnavailableReason.Expired else OpenAIContainerUnavailableReason.Missing,
                        unavailable.reason,
                    )
                    val retryParams = assertIs<OpenAIResponsesParams>(retryPrompt.params)
                    assertEquals(OpenAICodeInterpreterConfig(listOf("file_1")), retryParams.codeInterpreter)
                    retryPrompt.withMessages { messages ->
                        messages.map { message ->
                            if (message is Message.Assistant) Message.Assistant("Historical code: print(1). Old workspace unavailable.", message.metaInfo) else message
                        }
                    }.copy(params = OpenAIResponsesParams())
                }
                val original = Prompt.build("history", params = params) {
                    user("Earlier question")
                    message(
                        Message.Assistant(
                            parts = listOf(
                                MessagePart.CodeExecution(
                                    id = "old_execution",
                                    providerItemId = "code_provider",
                                    code = "print(1)",
                                    containerId = "stale_container",
                                )
                            ),
                            metaInfo = ResponseMetaInfo.Empty,
                        )
                    )
                    user("Continue")
                }
                if (streaming) {
                    client.executeStreaming(original, OpenAIModels.Chat.GPT4o).toList()
                } else {
                    client.execute(original, OpenAIModels.Chat.GPT4o)
                }
                assertEquals(1, recoveries)
                assertEquals(2, transport.requests.size)
                assertTrue(transport.requests.first().contains("code_interpreter_call"))
                val retry = Json.parseToJsonElement(transport.requests.last()).jsonObject
                assertTrue(retry.getValue("input").toString().contains("Historical code:"))
                assertTrue(!retry.getValue("input").toString().contains("code_interpreter_call"))
                val container = retry.getValue("tools").jsonArray.single().jsonObject.getValue("container").jsonObject
                assertEquals("auto", container.getValue("type").jsonPrimitive.content)
                assertEquals("file_1", container.getValue("file_ids").jsonArray.single().jsonPrimitive.content)
                assertIs<MessagePart.CodeExecution>(assertIs<Message.Assistant>(original.messages[1]).parts.single())
                assertEquals("stale_container", params.codeInterpreter?.containerId)
            }
        }
    }

    @Test
    fun testContainerRecoveryCallbackFailureAndCancellationAbortRetry() = runTest {
        for (streaming in listOf(false, true)) {
            for (callbackFailure in listOf(IllegalStateException("projection failed"), CancellationException("cancelled"))) {
                val transport = ScriptedResponsesTransport(
                    postResponses = ArrayDeque(listOf(expiredContainerError())),
                    streamAttempts = ArrayDeque(listOf(listOf(expiredContainerError()))),
                )
                val client = OpenAILLMClient(OpenAIClientSettings(), transport)
                val params = recoveryParams().withContainerRecovery { _, _ -> throw callbackFailure }
                val actual = assertFailsWith<Exception> {
                    if (streaming) {
                        client.executeStreaming(prompt(params), OpenAIModels.Chat.GPT4o).toList()
                    } else {
                        client.execute(prompt(params), OpenAIModels.Chat.GPT4o)
                    }
                }
                assertTrue(actual === callbackFailure)
                assertEquals(1, transport.requests.size)
            }
        }
    }

    @Test
    fun testContainerRecoveryDoesNotRetrySecondFailure() = runTest {
        for (streaming in listOf(false, true)) {
            val transport = ScriptedResponsesTransport(
                postResponses = ArrayDeque(listOf(expiredContainerError(), expiredContainerError())),
                streamAttempts = ArrayDeque(listOf(listOf(expiredContainerError()), listOf(expiredContainerError()))),
            )
            val client = OpenAILLMClient(OpenAIClientSettings(), transport)
            var recoveries = 0
            val params = recoveryParams().withContainerRecovery { retry, _ ->
                recoveries++
                retry
            }
            val failure = assertFailsWith<Exception> {
                if (streaming) {
                    client.executeStreaming(prompt(params), OpenAIModels.Chat.GPT4o).toList()
                } else {
                    client.execute(prompt(params), OpenAIModels.Chat.GPT4o)
                }
            }
            assertIs<OpenAIContainerUnavailableException>(if (streaming) failure.cause else failure)
            assertEquals(1, recoveries)
            assertEquals(2, transport.requests.size)
        }
    }

    @Test
    fun testExpiryAfterProviderEventIsTypedWithoutRecovery() = runTest {
        val transport = ScriptedResponsesTransport(
            streamAttempts = ArrayDeque(
                listOf(
                    listOf(
                        OpenAIStreamEvent.ResponseOutputTextDelta("message", 0, 0, "partial", sequenceNumber = 1),
                        expiredContainerError(),
                    )
                )
            )
        )
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        val params = recoveryParams().withContainerRecovery { _, _ -> error("Must not recover") }
        val frames = mutableListOf<StreamFrame>()
        val failure = assertFailsWith<LLMClientException> {
            client.executeStreaming(prompt(params), OpenAIModels.Chat.GPT4o).collect { frames += it }
        }
        assertEquals(OpenAIContainerUnavailableReason.Expired, assertIs<OpenAIContainerUnavailableException>(failure.cause).reason)
        assertTrue(frames.isNotEmpty())
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun testUnrecognisedContainerErrorsAndCancellationNeverRecover() = runTest {
        val bodies = listOf(
            "not json",
            "[]",
            """{"error":{"message":{"text":"Container is expired."}}}""",
            """{"error":{"message":"Container is expired.","param":"route"}}""",
            """{"error":{"message":"File is expired.","param":"file"}}""",
            """{"error":{"code":"invalid_container","param":"not_a_container"}}""",
        )
        val failures = bodies.map { KoogHttpClientException("fixture", 400, it) } +
            KoogHttpClientException("fixture", 500, """{"error":{"message":"Container is expired."}}""") +
            CancellationException("cancelled")
        for (streaming in listOf(false, true)) {
            for (failure in failures) {
                val transport = ScriptedResponsesTransport(
                    postResponses = ArrayDeque(listOf(failure)),
                    streamAttempts = ArrayDeque(listOf(listOf(failure))),
                )
                val params = recoveryParams().withContainerRecovery { _, _ -> error("Must not recover") }
                val client = OpenAILLMClient(OpenAIClientSettings(), transport)
                val actual = assertFailsWith<Exception> {
                    if (streaming) {
                        client.executeStreaming(prompt(params), OpenAIModels.Chat.GPT4o).toList()
                    } else {
                        client.execute(prompt(params), OpenAIModels.Chat.GPT4o)
                    }
                }
                assertTrue(actual !is OpenAIContainerUnavailableException)
                assertTrue(actual.cause !is OpenAIContainerUnavailableException)
                assertEquals(1, transport.requests.size)
            }
        }
    }

    @Test
    fun testStatefulExpiryIsTypedWithoutRecovery() = runTest {
        val transport = ScriptedResponsesTransport(postResponses = ArrayDeque(listOf(expiredContainerError())))
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        val params = OpenAIResponsesParams(codeInterpreter = OpenAICodeInterpreterConfig(containerId = "stale_container"))
            .withContainerRecovery { _, _ -> error("Must not recover") }
        val failure = assertFailsWith<OpenAIContainerUnavailableException> {
            client.execute(prompt(params), OpenAIModels.Chat.GPT4o)
        }
        assertEquals("stale_container", failure.containerId)
        assertEquals(OpenAIContainerUnavailableReason.Expired, failure.reason)
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun testProviderKeepalivePreventsRecoveryBeforeVisibleOutput() = runTest {
        val transport = ScriptedResponsesTransport(
            streamAttempts = ArrayDeque(
                listOf(
                    listOf(
                        OpenAIStreamEvent.ResponseKeepalive(1),
                        expiredContainerError(),
                    )
                )
            )
        )
        val client = OpenAILLMClient(OpenAIClientSettings(), transport)
        val params = recoveryParams().withContainerRecovery { _, _ -> error("Must not recover") }
        val frames = mutableListOf<StreamFrame>()
        assertFailsWith<LLMClientException> {
            client.executeStreaming(prompt(params), OpenAIModels.Chat.GPT4o).collect { frames += it }
        }
        assertTrue(frames.isEmpty())
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun testTypedContainerErrorCodes() = runTest {
        for ((code, reason) in listOf(
            "container_expired" to OpenAIContainerUnavailableReason.Expired,
            "container_not_found" to OpenAIContainerUnavailableReason.Missing,
            "invalid_container" to OpenAIContainerUnavailableReason.Missing,
        )) {
            val transport = ScriptedResponsesTransport(
                postResponses = ArrayDeque(
                    listOf(
                        LLMClientException(
                            "fixture",
                            cause = KoogHttpClientException(
                                "fixture",
                                400,
                                """{"code":"$code","param":"container"}""",
                            )
                        ),
                    )
                )
            )
            val client = OpenAILLMClient(OpenAIClientSettings(), transport)
            val params = OpenAIResponsesParams(codeInterpreter = OpenAICodeInterpreterConfig(containerId = "stale_container"))
            val failure = assertFailsWith<OpenAIContainerUnavailableException> {
                client.execute(prompt(params), OpenAIModels.Chat.GPT4o)
            }
            assertEquals(reason, failure.reason)
            assertEquals("stale_container", failure.containerId)
            assertIs<KoogHttpClientException>(assertIs<LLMClientException>(failure.cause).cause)
            assertEquals(1, transport.requests.size)
        }
    }

    @Test
    fun testRecoveryCallbackSurvivesParameterCopies() {
        val source = recoveryParams().withContainerRecovery { retry, _ -> retry }
        val copies = listOf(
            source.copy(),
            (source as LLMParams).copy(maxTokens = 123),
            source.withCodeInterpreter(null),
            source.withPromptCacheIdentity(OpenAIPromptCacheIdentity("user", "chat")),
            source.asStateless(),
        )
        copies.forEach { assertTrue(assertIs<OpenAIResponsesParams>(it).containerRecovery === source.containerRecovery) }
        assertEquals(source, source.copy())
        assertEquals(source.hashCode(), source.copy().hashCode())
        assertTrue(source != source.withContainerRecovery(null))
        assertEquals(null, source.withContainerRecovery(null).containerRecovery)
    }

    @Test
    fun testPayloadTooLargeUsesImagesInTheActualAttempt() = runTest {
        val image = Message.User(
            MessagePart.Attachment(AttachmentSource.Image(AttachmentContent.Binary.Bytes(byteArrayOf(1)), "png")),
            RequestMetaInfo.Empty,
        )
        for (stream in listOf(false, true)) {
            for (recover in listOf(false, true)) {
                for (includeImage in listOf(false, true)) {
                    val tooLarge = KoogHttpClientException("fixture", 413, "private provider detail")
                    val failures = listOfNotNull(expiredContainerError().takeIf { recover }, tooLarge)
                    val transport = ScriptedResponsesTransport(
                        postResponses = ArrayDeque(failures),
                        streamAttempts = ArrayDeque(failures.map { listOf(it) }),
                    )
                    val client = OpenAILLMClient(settings = OpenAIClientSettings(), httpClient = transport)
                    fun request(withImage: Boolean): List<Message> =
                        if (withImage) listOf(image) else listOf(Message.User("hello", RequestMetaInfo.Empty))
                    val params = if (recover) {
                        recoveryParams().withContainerRecovery { retry, _ ->
                            retry.copy(messages = request(includeImage))
                        }
                    } else {
                        OpenAIResponsesParams(stateless = true)
                    }
                    val prompt = prompt(params).copy(messages = request(if (recover) !includeImage else includeImage))
                    suspend fun send() {
                        if (stream) {
                            client.executeStreaming(prompt, OpenAIModels.Chat.GPT5).toList()
                        } else {
                            client.execute(prompt, OpenAIModels.Chat.GPT5)
                        }
                    }
                    if (includeImage) {
                        assertEquals(
                            "The request containing these images exceeds the size this Responses endpoint accepts.",
                            assertFailsWith<ImageInputException> { send() }.message
                        )
                    } else if (stream) {
                        assertEquals(tooLarge, assertFailsWith<LLMClientException> { send() }.cause)
                    } else {
                        assertEquals(tooLarge, assertFailsWith<KoogHttpClientException> { send() })
                    }
                    assertEquals(failures.size, transport.requests.size)
                }
            }
        }
    }

    private fun recoveryParams(): OpenAIResponsesParams = OpenAIResponsesParams(
        stateless = true,
        codeInterpreter = OpenAICodeInterpreterConfig(containerId = "stale_container"),
    )

    private fun expiredContainerError(): KoogHttpClientException = KoogHttpClientException(
        "fixture",
        400,
        """{"error":{"message":"Container is expired.","type":"invalid_request_error","param":null,"code":null}}""",
    )

    private fun prompt(params: OpenAIResponsesParams = OpenAIResponsesParams(store = false, stateless = true)): Prompt =
        Prompt(
            messages = listOf(Message.User("hello", RequestMetaInfo.Empty)),
            id = "responses-parity",
            params = params,
        )

    private fun replayPrompt(response: Message.Assistant): Prompt = Prompt(
        messages = listOf(response, Message.User("continue", RequestMetaInfo.Empty)),
        id = "recovered-response-replay",
        params = OpenAIResponsesParams(store = false, stateless = true),
    )

    private fun assertLocalRecoveryProgressAvailable(response: Message.Assistant) {
        val progress = assertIs<MessagePart.HostedExecution.Progress>(response.parts.first())
        assertEquals("stale_container_recovered", progress.message)
        assertEquals("stale-container-recovery:stale_container", progress.executionId)
        assertEquals(null, progress.providerItemId)
    }

    private fun assertLocalRecoveryProgressOmittedFromReplay(requestBody: String) {
        val replayItems = Json.parseToJsonElement(requestBody).jsonObject
            .getValue("input").jsonArray.map { it.jsonObject }
        assertEquals(
            emptyList(),
            replayItems.filter { item ->
                item["id"]?.jsonPrimitive?.content == "stale-container-recovery:stale_container"
            }
        )
        assertEquals(
            1,
            replayItems.count { item ->
                item["id"]?.jsonPrimitive?.content == "message_provider"
            },
        )
    }

    private fun staleContainerError(): String =
        """{"error":{"message":"container stale_container was not found","type":"invalid_request_error","param":"tools[0].container","code":"container_not_found"}}"""

    private fun response(
        output: List<Item> = listOf(
            Item.OutputMessage(
                content = listOf(OutputContent.Text(emptyList(), "ok")),
                id = "message_provider",
                status = OpenAIInputStatus.COMPLETED,
            )
        ),
        usage: OpenAIResponsesAPIResponse.Usage? = null,
        status: OpenAIInputStatus = OpenAIInputStatus.COMPLETED,
        error: OpenAIResponsesAPIResponse.ResponseError? = null,
    ): OpenAIResponsesAPIResponse = OpenAIResponsesAPIResponse(
        usage = usage,
        created = 1,
        id = "response_1",
        model = "gpt-4o",
        output = output,
        parallelToolCalls = false,
        status = status,
        error = error,
        text = OpenAITextConfig(),
    )

    internal class ScriptedResponsesTransport(
        private val postResponses: ArrayDeque<Any> = ArrayDeque(),
        private val streamAttempts: ArrayDeque<List<Any>> = ArrayDeque(),
        private val bufferStream: Boolean = false,
    ) : KoogHttpClient {
        override val clientName: String = "ScriptedResponsesTransport"
        val requests: MutableList<String> = mutableListOf()
        val paths: MutableList<String> = mutableListOf()

        override suspend fun <R : Any> get(
            path: String,
            responseType: KClass<R>,
            parameters: Map<String, String>,
            headers: Map<String, String>,
        ): R = error("GET is not expected")

        override suspend fun <T : Any, R : Any> post(
            path: String,
            requestBody: T,
            requestBodyType: KClass<T>,
            responseType: KClass<R>,
            parameters: Map<String, String>,
            headers: Map<String, String>,
        ): R {
            requests += requestBody.toString()
            paths += path
            return when (val next = postResponses.removeFirst()) {
                is Throwable -> throw next
                else -> next as R
            }
        }

        override fun <T : Any, R : Any, O : Any> sse(
            path: String,
            requestBody: T,
            requestBodyType: KClass<T>,
            dataFilter: (String?) -> Boolean,
            decodeStreamingResponse: (String) -> R,
            processStreamingChunk: (R) -> O?,
            parameters: Map<String, String>,
            headers: Map<String, String>,
        ): Flow<O> {
            requests += requestBody.toString()
            paths += path
            val attempt = streamAttempts.removeFirst()
            val stream = flow {
                attempt.forEach { next ->
                    when (next) {
                        is Throwable -> throw next
                        is String -> if (dataFilter(next)) processStreamingChunk(decodeStreamingResponse(next))?.let { emit(it) }
                        else -> processStreamingChunk(next as R)?.let { emit(it) }
                    }
                }
            }
            return if (bufferStream) stream.buffer(Channel.UNLIMITED) else stream
        }

        override fun <T : Any> lines(
            path: String,
            requestBody: T,
            requestBodyType: KClass<T>,
            parameters: Map<String, String>,
            headers: Map<String, String>,
        ): Flow<String> = error("lines is not expected")

        override fun close(): Unit = Unit
    }
}
