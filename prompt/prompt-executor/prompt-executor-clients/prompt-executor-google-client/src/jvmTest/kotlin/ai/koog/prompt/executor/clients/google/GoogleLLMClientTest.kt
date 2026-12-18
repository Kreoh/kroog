package ai.koog.prompt.executor.clients.google

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.http.client.KoogHttpClient
import ai.koog.http.client.ktor.KtorKoogHttpClient
import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.clients.ImageInputException
import ai.koog.prompt.executor.clients.google.models.GoogleCandidate
import ai.koog.prompt.executor.clients.google.models.GoogleContent
import ai.koog.prompt.executor.clients.google.models.GoogleData
import ai.koog.prompt.executor.clients.google.models.GoogleFunctionCallingMode
import ai.koog.prompt.executor.clients.google.models.GooglePart
import ai.koog.prompt.executor.clients.google.models.GoogleRequest
import ai.koog.prompt.executor.clients.google.models.GoogleResponse
import ai.koog.prompt.executor.clients.google.models.GoogleThinkingConfig
import ai.koog.prompt.executor.clients.google.models.GoogleThinkingLevel
import ai.koog.prompt.executor.clients.google.models.GoogleUsageMetadata
import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.AttachmentSource
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.prompt.streaming.toMessageResponse
import ai.koog.utils.time.KoogClock
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Instant

class GoogleLLMClientTest {

    @Test
    fun testVertexCountsInlineAndNestedToolImagesAcrossTurns() {
        val vertex = GoogleLLMClient(apiKey = "unused", settings = GoogleClientSettings(defaultPath = "v1/projects/p/locations/eu/publishers/google/models"))
        val image = MessagePart.Attachment(AttachmentSource.Image(AttachmentContent.Binary.Bytes(byteArrayOf(1)), "png"))
        val original = Message.User(List(3_000) { image }, RequestMetaInfo.Empty)
        val toolResult = Message.User(MessagePart.Tool.Result("call", "snapshot", listOf(image)), RequestMetaInfo.Empty)
        for (model in listOf(GoogleModels.Gemini3_8Flash, GoogleModels.Gemini4Argon, GoogleModels.Gemini4Carbon, GoogleModels.Gemini4Hydrogen, GoogleModels.Gemini4Neon)) {
            vertex.createGoogleRequest(Prompt(listOf(original), "boundary"), model, emptyList())
            val overLimit = Prompt(listOf(original, toolResult), "over-limit")
            assertFailsWith<ImageInputException> { vertex.createGoogleRequest(overLimit, model, emptyList()) }
            GoogleLLMClient(apiKey = "unused").createGoogleRequest(overLimit, model, emptyList())
        }
    }

    @Test
    fun testVertexCountsImagesAndDocumentsTogetherForCarbonHydrogenAndNeon() {
        val vertex = GoogleLLMClient(apiKey = "unused", settings = GoogleClientSettings(defaultPath = "v1/projects/p/locations/eu/publishers/google/models"))
        val bytes = AttachmentContent.Binary.Bytes(byteArrayOf(1))
        val document = MessagePart.Attachment(AttachmentSource.File(bytes, "pdf", "application/pdf"))
        val plainText = MessagePart.Attachment(AttachmentSource.File(bytes, "txt", "text/plain"))
        val image = MessagePart.Attachment(AttachmentSource.Image(bytes, "png"))
        val images = Message.User(List(3_000) { image }, RequestMetaInfo.Empty)
        for (model in listOf(GoogleModels.Gemini4Carbon, GoogleModels.Gemini4Hydrogen, GoogleModels.Gemini4Neon)) {
            fun request(extra: MessagePart.Attachment) = vertex.createGoogleRequest(
                Prompt(listOf(images, Message.User(extra, RequestMetaInfo.Empty)), "shared-limit"),
                model,
                emptyList(),
            )
            request(plainText)
            assertFailsWith<ImageInputException> { request(document) }
        }
    }

    @Test
    fun testVertexCountsPlainTextFilesAndNestedToolFilesTowardsTotal() {
        val vertex = GoogleLLMClient(
            apiKey = "unused",
            settings = GoogleClientSettings(
                defaultPath = "v1/projects/p/locations/eu/publishers/google/models",
            )
        )
        val textFile = MessagePart.Attachment(
            AttachmentSource.File(AttachmentContent.Binary.Bytes(byteArrayOf(1)), "txt", "text/plain"),
        )
        val files = Message.User(List(6_500) { textFile }, RequestMetaInfo.Empty)
        for (model in listOf(GoogleModels.Gemini4Carbon, GoogleModels.Gemini4Hydrogen, GoogleModels.Gemini4Neon)) {
            fun request(extra: MessagePart.RequestPart) = vertex.createGoogleRequest(
                Prompt(listOf(files, Message.User(extra, RequestMetaInfo.Empty)), "total-files"),
                model,
                emptyList(),
            )
            request(MessagePart.Text("plain message"))
            val toolFiles = MessagePart.Tool.Result("call", "read", listOf(textFile))
            assertFailsWith<IllegalArgumentException> { request(toolFiles) }.message shouldBe
                "Gemini on Vertex accepts up to 6,500 files per request. This request contains 6501."
        }
    }

    @Test
    fun testGeminiPayloadRejectionOffersImageRecoveryOnlyForRequestsWithImages() = runTest {
        val model = GoogleModels.Gemini3_8Flash
        val failure = ai.koog.http.client.KoogHttpClientException(statusCode = 413, errorBody = "private provider detail")
        val client = GoogleLLMClient(httpClient = googleStreamingTransport(model.id, emptyList(), failure))
        val image = MessagePart.Attachment(AttachmentSource.Image(AttachmentContent.Binary.Bytes(byteArrayOf(1)), "png"))
        val prompt = Prompt(listOf(Message.User(image, RequestMetaInfo.Empty)), "image")
        assertFailsWith<ImageInputException> { client.execute(prompt, model) }.message shouldBe
            "The request containing these images exceeds the size this Gemini endpoint accepts."
        assertFailsWith<ImageInputException> { client.executeStreaming(prompt, model).toList() }
        assertFailsWith<ai.koog.prompt.executor.clients.LLMClientException> {
            client.execute(Prompt.build("text") { user("hello") }, model)
        }
    }

    @Test
    fun testGemini4OutputBoundsAndExplicitCacheRejection() {
        val client = GoogleLLMClient(apiKey = "unused")
        for ((model, unaryLimit) in listOf(
            GoogleModels.Gemini4Argon to 32_768,
            GoogleModels.Gemini4Carbon to 32_768,
            GoogleModels.Gemini4Hydrogen to 65_536,
            GoogleModels.Gemini4Neon to 65_536,
        )) {
            fun request(params: GoogleParams = GoogleParams(), streaming: Boolean = false) = client.createGoogleRequest(
                Prompt(messages = emptyList(), id = "gemini4", params = params),
                model.copy(maxOutputTokens = 1),
                emptyList(),
                streaming,
            )
            request().generationConfig!!.maxOutputTokens shouldBe unaryLimit
            request(streaming = true).generationConfig!!.maxOutputTokens shouldBe unaryLimit
            request(GoogleParams(maxTokens = unaryLimit)).generationConfig!!.maxOutputTokens shouldBe unaryLimit
            request(GoogleParams(maxTokens = 65_536), true).generationConfig!!.maxOutputTokens shouldBe 65_536
            listOf(0, -1, unaryLimit + 1).forEach {
                assertFailsWith<IllegalArgumentException> { request(GoogleParams(maxTokens = it)) }
            }
            assertFailsWith<IllegalArgumentException> { request(GoogleParams(maxTokens = 65_537), true) }
            listOf("cachedContent", "cached_content", "maxOutputTokens", "max_output_tokens").forEach {
                assertFailsWith<IllegalArgumentException> {
                    request(GoogleParams(additionalProperties = mapOf(it to JsonPrimitive("override"))))
                }
            }
            val penalties = listOf("frequencyPenalty", "frequency_penalty", "presencePenalty", "presence_penalty")
            request(GoogleParams(additionalProperties = penalties.associateWith { JsonPrimitive(1) }))
                .generationConfig!!.additionalProperties shouldBe null
        }
    }

    @Test
    fun testOlderModelsRejectXhigh() {
        val client = GoogleLLMClient(apiKey = "unused")
        val configs = listOf(
            GoogleParams(thinkingConfig = GoogleThinkingConfig(thinkingLevel = GoogleThinkingLevel.XHIGH)),
            GoogleParams(
                additionalProperties = mapOf(
                    "thinking_config" to buildJsonObject {
                        put("thinking_level", JsonPrimitive("XHIGH"))
                    }
                )
            ),
        )
        for (model in listOf(GoogleModels.Gemini3_7Flash, GoogleModels.Gemini2_5Pro)) {
            configs.forEach { params ->
                assertFailsWith<IllegalArgumentException> {
                    client.createGoogleRequest(Prompt(messages = emptyList(), id = "thinking", params = params), model, emptyList())
                }
            }
        }
    }

    @Test
    fun testThinkingLevelsAndBudgetRestrictions() {
        val client = GoogleLLMClient(apiKey = "unused")
        for (model in listOf(
            GoogleModels.Gemini3_8Flash,
            GoogleModels.Gemini4Argon,
            GoogleModels.Gemini4Carbon,
            GoogleModels.Gemini4Hydrogen,
            GoogleModels.Gemini4Neon,
        )) {
            fun request(params: GoogleParams) = client.createGoogleRequest(
                Prompt(messages = emptyList(), id = "thinking", params = params),
                model,
                emptyList(),
            )
            listOf(GoogleThinkingLevel.LOW, GoogleThinkingLevel.MEDIUM, GoogleThinkingLevel.HIGH).forEach { level ->
                request(GoogleParams(thinkingConfig = GoogleThinkingConfig(thinkingLevel = level)))
                    .generationConfig!!.thinkingConfig!!.thinkingLevel shouldBe level
            }
            listOf(
                GoogleParams(thinkingConfig = GoogleThinkingConfig(thinkingLevel = GoogleThinkingLevel.MINIMAL)),
                GoogleParams(thinkingConfig = GoogleThinkingConfig(thinkingBudget = 1024)),
                GoogleParams(
                    additionalProperties = mapOf(
                        "thinkingConfig" to buildJsonObject {
                            put("thinkingLevel", JsonPrimitive("minimal"))
                        }
                    )
                ),
                GoogleParams(
                    additionalProperties = mapOf(
                        "thinking_config" to buildJsonObject {
                            put("thinking_budget", JsonPrimitive(1024))
                        }
                    )
                ),
                GoogleParams(
                    additionalProperties = mapOf(
                        "thinkingConfig" to buildJsonObject {
                            put("thinkingLevel", JsonPrimitive("extreme"))
                        }
                    )
                ),
                GoogleParams(
                    additionalProperties = mapOf(
                        "thinkingConfig" to buildJsonObject { put("thinkingLevel", JsonPrimitive("low")) },
                        "thinking_config" to buildJsonObject { put("thinking_budget", JsonPrimitive(1)) },
                    )
                ),
            ).forEach { assertFailsWith<IllegalArgumentException> { request(it) } }
            val xhigh = GoogleParams(thinkingConfig = GoogleThinkingConfig(thinkingLevel = GoogleThinkingLevel.XHIGH))
            val raw = GoogleParams(
                additionalProperties = mapOf(
                    "thinkingConfig" to buildJsonObject {
                        put("thinkingLevel", JsonPrimitive("XHIGH"))
                    }
                )
            )
            if (model == GoogleModels.Gemini4Hydrogen || model == GoogleModels.Gemini4Neon) {
                request(xhigh).generationConfig!!.thinkingConfig!!.thinkingLevel shouldBe GoogleThinkingLevel.XHIGH
                request(raw).generationConfig!!.additionalProperties shouldBe raw.additionalProperties
            } else {
                assertFailsWith<IllegalArgumentException> { request(xhigh) }
                assertFailsWith<IllegalArgumentException> { request(raw) }
            }
        }
    }

    @Test
    fun `createGoogleRequest should use null maxTokens if unspecified`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "apiKey")
        val model = GoogleModels.Gemini2_5Pro
        val request = client.createGoogleRequest(
            prompt = Prompt(
                messages = emptyList(),
                id = "id"
            ),
            model = model,
            tools = emptyList()
        )
        request.generationConfig!!.maxOutputTokens shouldBe null
    }

    @Test
    fun `createGoogleRequest should use maxTokens from user specified parameters when available`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "apiKey")
        val model = GoogleModels.Gemini2_5Pro
        val request = client.createGoogleRequest(
            prompt = Prompt(
                messages = emptyList(),
                id = "id",
                params = LLMParams(maxTokens = 100)
            ),
            model = model,
            tools = emptyList()
        )
        request.generationConfig!!.maxOutputTokens shouldBe 100
    }

    @Test
    fun `createGoogleRequest should handle Null parameter type`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "apiKey")
        val model = GoogleModels.Gemini2_5Pro

        val tool = ToolDescriptor(
            name = "test_tool",
            description = "A test tool with null parameter",
            requiredParameters = listOf(
                ToolParameterDescriptor(
                    name = "nullParam",
                    description = "A null parameter",
                    type = ToolParameterType.Null
                )
            )
        )

        val request = client.createGoogleRequest(
            prompt = Prompt(
                messages = emptyList(),
                id = "id"
            ),
            model = model,
            tools = listOf(tool)
        )

        val tools = request.tools
        tools shouldNotBe null
        tools!!.size shouldBe 1
        val functionDeclarations = tools.first().functionDeclarations!!
        val functionDeclaration = functionDeclarations.first()
        functionDeclaration.name shouldBe "test_tool"

        val parameters = functionDeclaration.parameters!!
        val properties = parameters["properties"]?.jsonObject!!

        val nullParam = properties["nullParam"]?.jsonObject!!
        nullParam["type"]?.jsonPrimitive?.content shouldBe "null"
        nullParam["description"]?.jsonPrimitive?.content shouldBe "A null parameter"
    }

    @Test
    fun `createGoogleRequest should handle AnyOf parameter type`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "apiKey")
        val model = GoogleModels.Gemini2_5Pro

        val tool = ToolDescriptor(
            name = "test_tool",
            description = "A test tool with anyOf parameter",
            requiredParameters = listOf(
                ToolParameterDescriptor(
                    name = "value",
                    description = "A value that can be string or number",
                    type = ToolParameterType.AnyOf(
                        types = arrayOf(
                            ToolParameterDescriptor(
                                name = "",
                                description = "String option",
                                type = ToolParameterType.String
                            ),
                            ToolParameterDescriptor(
                                name = "",
                                description = "Number option",
                                type = ToolParameterType.Float
                            )
                        )
                    )
                )
            )
        )

        val request = client.createGoogleRequest(
            prompt = Prompt(
                messages = emptyList(),
                id = "id"
            ),
            model = model,
            tools = listOf(tool)
        )

        val tools = request.tools
        tools shouldNotBe null
        tools!!.size shouldBe 1
        val functionDeclarations = tools.first().functionDeclarations!!
        val functionDeclaration = functionDeclarations.first()
        functionDeclaration.name shouldBe "test_tool"

        val parameters = functionDeclaration.parameters!!
        val properties = parameters["properties"]?.jsonObject!!

        val valueParam = properties["value"]?.jsonObject!!
        valueParam["description"]?.jsonPrimitive?.content shouldBe "A value that can be string or number"

        val anyOf = valueParam["anyOf"]?.jsonArray
        anyOf shouldNotBe null
        anyOf!!.size shouldBe 2

        // Verify the first option (String)
        val stringOption = anyOf[0].jsonObject
        stringOption["type"]?.jsonPrimitive?.content shouldBe "string"
        stringOption["description"]?.jsonPrimitive?.content shouldBe "String option"

        // Verify the second option (Number)
        val numberOption = anyOf[1].jsonObject
        numberOption["type"]?.jsonPrimitive?.content shouldBe "number"
        numberOption["description"]?.jsonPrimitive?.content shouldBe "Number option"
    }

    @Test
    fun `createGoogleRequest should handle complex AnyOf with Null`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "apiKey")
        val model = GoogleModels.Gemini2_5Pro

        val tool = ToolDescriptor(
            name = "test_tool",
            description = "A test tool with complex anyOf",
            requiredParameters = listOf(
                ToolParameterDescriptor(
                    name = "complexValue",
                    description = "String, number, or null",
                    type = ToolParameterType.AnyOf(
                        types = arrayOf(
                            ToolParameterDescriptor(name = "", description = "", type = ToolParameterType.String),
                            ToolParameterDescriptor(name = "", description = "", type = ToolParameterType.Float),
                            ToolParameterDescriptor(name = "", description = "", type = ToolParameterType.Null)
                        )
                    )
                )
            )
        )

        val request = client.createGoogleRequest(
            prompt = Prompt(
                messages = emptyList(),
                id = "id"
            ),
            model = model,
            tools = listOf(tool)
        )

        val tools = request.tools
        tools shouldNotBe null
        val functionDeclarations = tools!!.first().functionDeclarations!!
        val parameters = functionDeclarations.first().parameters!!
        val properties = parameters["properties"]?.jsonObject!!
        val complexValue = properties["complexValue"]?.jsonObject!!

        val anyOf = complexValue["anyOf"]?.jsonArray
        anyOf shouldNotBe null
        anyOf!!.size shouldBe 3

        // Verify the types
        val types = anyOf.map { it.jsonObject["type"]?.jsonPrimitive?.content }
        types shouldContain "string"
        types shouldContain "number"
        types shouldContain "null"
    }

    @Test
    fun `createGoogleRequest should map GoogleParams to generationConfig`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "apiKey")
        val model = GoogleModels.Gemini2_5Pro

        val params = GoogleParams(
            temperature = 0.4,
            maxTokens = 1024,
            numberOfChoices = 2,
            topP = 0.8,
            topK = 10,
            thinkingConfig = GoogleThinkingConfig(
                includeThoughts = true,
                thinkingBudget = 99
            ),
            additionalProperties = mapOf("custom" to JsonPrimitive("v"))
        )

        val request = client.createGoogleRequest(
            prompt = Prompt(messages = emptyList(), id = "id", params = params),
            model = model,
            tools = emptyList()
        )

        val gen = request.generationConfig!!
        gen.maxOutputTokens shouldBe 1024
        gen.temperature shouldBe 0.4
        gen.candidateCount shouldBe 2
        gen.topP shouldBe 0.8
        gen.topK shouldBe 10
        gen.thinkingConfig?.includeThoughts shouldBe true
        gen.thinkingConfig?.thinkingBudget shouldBe 99
        gen.additionalProperties shouldNotBe null
        gen.additionalProperties!!["custom"]?.jsonPrimitive?.content shouldBe "v"
    }

    @Test
    fun testNewGeminiModelsOmitUnsupportedSamplingParameters() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "apiKey")
        val params = GoogleParams(
            temperature = 0.4,
            numberOfChoices = 3,
            topP = 0.8,
            topK = 10,
            additionalProperties = mapOf(
                "temperature" to JsonPrimitive(0.6),
                "candidateCount" to JsonPrimitive(2),
                "topP" to JsonPrimitive(0.7),
                "topK" to JsonPrimitive(20),
                "kept" to JsonPrimitive(true),
            ),
        )

        listOf(
            GoogleModels.Gemini3_5FlashLite,
            GoogleModels.Gemini3_6Flash,
            GoogleModels.Gemini3_7Flash,
            GoogleModels.Gemini3_8Flash,
            GoogleModels.Gemini4Argon,
            GoogleModels.Gemini4Carbon,
            GoogleModels.Gemini4Hydrogen,
            GoogleModels.Gemini4Neon,
        ).forEach { model ->
            val config = client.createGoogleRequest(
                prompt = Prompt(messages = emptyList(), id = "id", params = params),
                model = model,
                tools = emptyList(),
            ).generationConfig!!

            config.temperature shouldBe null
            config.candidateCount shouldBe null
            config.topP shouldBe null
            config.topK shouldBe null
            config.additionalProperties shouldBe mapOf("kept" to JsonPrimitive(true))
        }
    }

    @Test
    fun testNewGeminiModelsRejectFinalModelContentButAllowToolResults() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "apiKey")

        listOf(
            GoogleModels.Gemini3_5FlashLite,
            GoogleModels.Gemini3_6Flash,
            GoogleModels.Gemini3_7Flash,
            GoogleModels.Gemini3_8Flash,
            GoogleModels.Gemini4Argon,
            GoogleModels.Gemini4Carbon,
            GoogleModels.Gemini4Hydrogen,
            GoogleModels.Gemini4Neon,
        ).forEach { model ->
            assertFailsWith<IllegalArgumentException> {
                client.createGoogleRequest(
                    prompt = Prompt.build("final-model") {
                        user("question")
                        assistant("answer")
                    },
                    model = model,
                    tools = emptyList(),
                )
            }

            client.createGoogleRequest(
                prompt = Prompt.build("tool-result") {
                    user("question")
                    toolCall(tool = "lookup", args = "{}", id = "call-1")
                    toolResult(tool = "lookup", output = "result", id = "call-1")
                },
                model = model,
                tools = emptyList(),
            ).contents.last().role shouldBe "user"
        }
    }

    @Test
    fun testNewGeminiModelsRejectMultipleChoicesBeforeNetworkWork() = runTest {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "apiKey")

        listOf(
            GoogleModels.Gemini3_5FlashLite,
            GoogleModels.Gemini3_6Flash,
            GoogleModels.Gemini3_7Flash,
            GoogleModels.Gemini3_8Flash,
            GoogleModels.Gemini4Argon,
            GoogleModels.Gemini4Carbon,
            GoogleModels.Gemini4Hydrogen,
            GoogleModels.Gemini4Neon,
        ).forEach { model ->
            assertFailsWith<IllegalArgumentException> {
                client.executeMultipleChoices(
                    prompt = Prompt(messages = emptyList(), id = "id"),
                    model = model,
                    tools = emptyList(),
                )
            }
        }
    }

    @Test
    fun `createGoogleRequest should map JSON Basic schema to responseSchema`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "apiKey")
        val model = GoogleModels.Gemini2_5Pro

        val schema = LLMParams.Schema.JSON.Basic(
            name = "out",
            schema = JsonObject(mapOf("type" to JsonPrimitive("object")))
        )

        val request = client.createGoogleRequest(
            prompt = Prompt(messages = emptyList(), id = "id", params = GoogleParams(schema = schema)),
            model = model,
            tools = emptyList()
        )

        val gen = request.generationConfig!!
        gen.responseMimeType shouldBe "application/json"
        gen.responseSchema shouldNotBe null
        gen.responseJsonSchema shouldBe null
    }

    @Test
    fun `createGoogleRequest should map JSON Standard schema to responseJsonSchema`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "apiKey")
        val model = GoogleModels.Gemini2_5Pro

        val schema = LLMParams.Schema.JSON.Standard(
            name = "out",
            schema = JsonObject(mapOf("type" to JsonPrimitive("object")))
        )

        val request = client.createGoogleRequest(
            prompt = Prompt(messages = emptyList(), id = "id", params = GoogleParams(schema = schema)),
            model = model,
            tools = emptyList()
        )

        val gen = request.generationConfig!!
        gen.responseMimeType shouldBe "application/json"
        gen.responseJsonSchema shouldNotBe null
        gen.responseSchema shouldBe null
    }

    @Test
    fun `toolChoice Auto None Required should map to Google function calling modes`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "apiKey")
        val model = GoogleModels.Gemini2_5Pro

        fun getMode(tc: LLMParams.ToolChoice): GoogleFunctionCallingMode? {
            val req = client.createGoogleRequest(
                prompt = Prompt(messages = emptyList(), id = "id", params = GoogleParams(toolChoice = tc)),
                model = model,
                tools = emptyList()
            )
            return req.toolConfig?.functionCallingConfig?.mode
        }

        getMode(LLMParams.ToolChoice.Auto) shouldBe GoogleFunctionCallingMode.AUTO
        getMode(LLMParams.ToolChoice.None) shouldBe GoogleFunctionCallingMode.NONE
        getMode(LLMParams.ToolChoice.Required) shouldBe GoogleFunctionCallingMode.ANY
    }

    @Test
    fun `toolChoice Named should set ANY with allowedFunctionNames`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "apiKey")
        val model = GoogleModels.Gemini2_5Pro
        val req = client.createGoogleRequest(
            prompt = Prompt(
                messages = emptyList(),
                id = "id",
                params = GoogleParams(toolChoice = LLMParams.ToolChoice.Named("weather"))
            ),
            model = model,
            tools = emptyList()
        )
        val fc = req.toolConfig?.functionCallingConfig
        fc shouldNotBe null
        fc!!.mode shouldBe GoogleFunctionCallingMode.ANY
        fc.allowedFunctionNames shouldBe listOf("weather")
    }

    @Test
    fun `processGoogleCandidate should handle InlineData image part`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "apiKey")
        val imageData = "png-bytes".encodeToByteArray()
        val candidate = GoogleCandidate(
            content = GoogleContent(
                role = "model",
                parts = listOf(
                    GooglePart.InlineData(
                        inlineData = GoogleData.Blob("image/png", imageData)
                    )
                )
            )
        )

        val response = client.processGoogleCandidate(candidate, ResponseMetaInfo.Empty)

        val attachmentPart = response.parts.single() as MessagePart.Attachment
        val imagePart = attachmentPart.source as AttachmentSource.Image
        imagePart.format shouldBe "png"
        (imagePart.content as AttachmentContent.Binary.Bytes).asBytes() shouldBe imageData
    }

    @Test
    fun `processGoogleCandidate should handle InlineData generic file part`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "apiKey")
        val fileData = "pdf-bytes".encodeToByteArray()
        val candidate = GoogleCandidate(
            content = GoogleContent(
                role = "model",
                parts = listOf(
                    GooglePart.InlineData(
                        inlineData = GoogleData.Blob("application/pdf", fileData)
                    )
                )
            )
        )

        val response = client.processGoogleCandidate(candidate, ResponseMetaInfo.Empty)

        val attachmentPart = response.parts.single() as MessagePart.Attachment
        val filePart = attachmentPart.source as AttachmentSource.File
        filePart.mimeType shouldBe "application/pdf"
        (filePart.content as AttachmentContent.Binary.Bytes).asBytes() shouldBe fileData
    }

    @Test
    fun testToolResultImageKeepsItsBytesOnGemini() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "test")
        val bytes = byteArrayOf(11, 12, 13)
        val image = MessagePart.Attachment(AttachmentSource.Image(AttachmentContent.Binary.Bytes(bytes), "png"))
        val call = Message.Assistant(MessagePart.Tool.Call("call", "lookup", "{}"), ResponseMetaInfo.Empty)
        val result = Message.User(MessagePart.Tool.Result("call", "lookup", listOf(image)), RequestMetaInfo.Empty)
        val request = client.createGoogleRequest(Prompt(listOf(call, result), "tool-image"), GoogleModels.Gemini3_8Flash, emptyList())
        val response = (request.contents.last().parts!!.single() as GooglePart.FunctionResponse).functionResponse
        response.id shouldBe "call"
        val sent = response.parts!!.single().inlineData
        sent.mimeType shouldBe "image/png"
        sent.data.toList() shouldBe bytes.toList()
    }

    @Test
    fun testToolErrorStatusAndTextReachGemini() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "test")
        val text = listOf(MessagePart.Text("receipt"), MessagePart.Text("details"))
        val calls = listOf("a", "b", "c").map {
            MessagePart.Tool.Call(it, "lookup", """{"label":"$it"}""")
        }
        for (failed in listOf("a", "b")) {
            val results = listOf(
                MessagePart.Tool.Result("b", "lookup", text, isError = failed == "b"),
                MessagePart.Tool.Result("a", "lookup", "other", isError = failed == "a"),
                MessagePart.Tool.Result("c", "lookup", emptyList(), isError = true),
            )
            val request = client.createGoogleRequest(
                Prompt(listOf(Message.Assistant(calls, ResponseMetaInfo.Empty), Message.User(results, RequestMetaInfo.Empty)), "errors"),
                GoogleModels.Gemini3_8Flash,
                emptyList(),
            )
            val sent = request.contents.first().parts!!.map { (it as GooglePart.FunctionCall).functionCall }
            sent.map { Triple(it.id, it.name, it.args!!.getValue("label").jsonPrimitive.content) } shouldBe
                listOf(Triple("a", "lookup", "a"), Triple("b", "lookup", "b"), Triple("c", "lookup", "c"))
            val responses = request.contents.last().parts!!.map { (it as GooglePart.FunctionResponse).functionResponse }
            responses.map { it.id to it.name } shouldBe listOf("b" to "lookup", "a" to "lookup", "c" to "lookup")
            responses.map { it.response.toString() } shouldBe if (failed == "a") {
                listOf(
                    """{"result":"receipt\ndetails"}""",
                    """{"error":"other"}""",
                    """{"error":""}""",
                )
            } else {
                listOf(
                    """{"error":"receipt\ndetails"}""",
                    """{"result":"other"}""",
                    """{"error":""}""",
                )
            }
        }
    }

    @Test
    fun `createGoogleRequest groups parallel Tool Results into single content`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "test")
        val request = client.createGoogleRequest(
            Prompt(
                messages = listOf(
                    Message.User("query", RequestMetaInfo.Empty),
                    Message.Assistant(
                        parts = listOf(
                            MessagePart.Reasoning(encrypted = "sig", content = ""),
                            MessagePart.Tool.Call(id = "1", tool = "t1", args = JsonObject(mapOf())),
                            MessagePart.Tool.Call(id = "2", tool = "t2", args = JsonObject(mapOf())),
                        ),
                        metaInfo = ResponseMetaInfo.Empty
                    ),
                    Message.User(
                        parts = listOf(
                            MessagePart.Tool.Result(id = "1", tool = "t1", output = "r1"),
                            MessagePart.Tool.Result(id = "2", tool = "t2", output = "r2")
                        ),
                        metaInfo = RequestMetaInfo.Empty
                    )
                ),
                id = "id"
            ),
            GoogleModels.Gemini3_1Pro_Preview,
            emptyList()
        )

        // Structure: User, FunctionCalls(grouped), FunctionResponses(grouped)
        request.contents shouldHaveSize 3
        request.contents[0].role shouldBe "user"
        request.contents[1].role shouldBe "model"
        request.contents[2].role shouldBe "user"

        // FunctionResponses are grouped
        val responsesParts = request.contents[2].parts!!
        responsesParts shouldHaveSize 2
        responsesParts.forEach { it.shouldBeInstanceOf<GooglePart.FunctionResponse>() }
    }

    @Test
    fun `createGoogleRequest attaches signature from Reasoning and fallback to subsequent calls`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "test")
        val request = client.createGoogleRequest(
            Prompt(
                messages = listOf(
                    Message.User("query", RequestMetaInfo.Empty),
                    Message.Assistant(
                        parts = listOf(
                            MessagePart.Reasoning(encrypted = "my-sig", content = emptyList()),
                            MessagePart.Tool.Call(id = "1", tool = "t1", args = JsonObject(mapOf())),
                            MessagePart.Tool.Call(id = "2", tool = "t2", args = JsonObject(mapOf())),
                        ),
                        metaInfo = ResponseMetaInfo.Empty
                    ),
                ),
                id = "id"
            ),
            GoogleModels.Gemini3_1Pro_Preview,
            emptyList()
        )

        val callsParts = request.contents[1].parts!!
        callsParts shouldHaveSize 2

        val fc1 = callsParts[0] as GooglePart.FunctionCall
        val fc2 = callsParts[1] as GooglePart.FunctionCall

        fc1.thoughtSignature shouldBe "my-sig"
        fc2.thoughtSignature shouldBe "context_engineering_is_the_way_to_go"
    }

    @Test
    fun `createGoogleRequest uses configurable fallback thought signature`() {
        val client = GoogleLLMClient(
            apiKey = "test",
            settings = GoogleClientSettings(fallbackThoughtSignature = "custom-fallback"),
            httpClientFactory = KtorKoogHttpClient.Factory()
        )
        val request = client.createGoogleRequest(
            Prompt(
                messages = listOf(
                    Message.User("query", RequestMetaInfo.Empty),
                    Message.Assistant(
                        parts = listOf(
                            MessagePart.Tool.Call(id = "1", tool = "t1", args = JsonObject(mapOf())),
                        ),
                        metaInfo = ResponseMetaInfo.Empty
                    ),
                ),
                id = "id"
            ),
            GoogleModels.Gemini3_1Pro_Preview,
            emptyList()
        )

        val call = request.contents[1].parts!!.single() as GooglePart.FunctionCall
        call.thoughtSignature shouldBe "custom-fallback"
    }

    @Test
    fun `processGoogleCandidate creates Reasoning before FunctionCall with signature`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "test")
        val candidate = GoogleCandidate(
            content = GoogleContent(
                role = "model",
                parts = listOf(
                    GooglePart.FunctionCall(
                        functionCall = GoogleData.FunctionCall(name = "tool", args = buildJsonObject {}),
                        thoughtSignature = "sig-123"
                    )
                )
            ),
            finishReason = "STOP"
        )

        val response = client.processGoogleCandidate(candidate, ResponseMetaInfo.Empty)

        response.parts shouldHaveSize 2
        response.parts[0].shouldBeInstanceOf<MessagePart.Reasoning>()
        response.parts[1].shouldBeInstanceOf<MessagePart.Tool.Call>()
        (response.parts[0] as MessagePart.Reasoning).encrypted shouldBe "sig-123"
        (response.parts[0] as MessagePart.Reasoning).content shouldHaveSize 0
    }

    @Test
    fun `processGoogleCandidate creates Reasoning from Text with thought=true`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "test")
        val candidate = GoogleCandidate(
            content = GoogleContent(
                role = "model",
                parts = listOf(
                    GooglePart.Text(
                        text = "I am thinking...",
                        thought = true,
                        thoughtSignature = "thought-sig"
                    )
                )
            ),
            finishReason = "STOP"
        )

        val response = client.processGoogleCandidate(candidate, ResponseMetaInfo.Empty)

        response.parts shouldHaveSize 1
        response.parts[0].shouldBeInstanceOf<MessagePart.Reasoning>()
        val reasoning = response.parts[0] as MessagePart.Reasoning
        reasoning.content.single() shouldBe "I am thinking..."
        reasoning.encrypted shouldBe "thought-sig"
    }

    @Test
    fun `execute maps cachedContentTokenCount and thoughtsTokenCount from usage metadata`() = runTest {
        val model = GoogleModels.Gemini2_5Pro

        val transport = object : KoogHttpClient {
            override val clientName: String = "GoogleCachedTokensTestClient"

            override suspend fun <R : Any> get(
                path: String,
                responseType: KClass<R>,
                parameters: Map<String, String>,
                headers: Map<String, String>,
            ): R = error("GET is not expected in this test")

            @Suppress("UNCHECKED_CAST")
            override suspend fun <T : Any, R : Any> post(
                path: String,
                requestBody: T,
                requestBodyType: KClass<T>,
                responseType: KClass<R>,
                parameters: Map<String, String>,
                headers: Map<String, String>,
            ): R = GoogleResponse(
                candidates = listOf(
                    GoogleCandidate(
                        content = GoogleContent(role = "model", parts = listOf(GooglePart.Text(text = "answer"))),
                        finishReason = "STOP",
                        index = 0
                    )
                ),
                usageMetadata = GoogleUsageMetadata(
                    promptTokenCount = 31911,
                    candidatesTokenCount = 42,
                    totalTokenCount = 31953,
                    cachedContentTokenCount = 28643,
                    thoughtsTokenCount = 517,
                )
            ) as R

            override fun <T : Any, R : Any, O : Any> sse(
                path: String,
                requestBody: T,
                requestBodyType: KClass<T>,
                dataFilter: (String?) -> Boolean,
                decodeStreamingResponse: (String) -> R,
                processStreamingChunk: (R) -> O?,
                parameters: Map<String, String>,
                headers: Map<String, String>,
            ): Flow<O> = error("sse is not expected in this test")

            override fun <T : Any> lines(
                path: String,
                requestBody: T,
                requestBodyType: KClass<T>,
                parameters: Map<String, String>,
                headers: Map<String, String>,
            ): Flow<String> = error("lines is not expected in this test")

            override fun close(): Unit = Unit
        }

        val client = GoogleLLMClient(httpClient = transport)

        val result = client.execute(
            prompt = Prompt(messages = listOf(Message.User("Hi", RequestMetaInfo.Empty)), id = "id"),
            model = model,
            tools = emptyList(),
        )

        result.metaInfo.metadata?.get("cachedContentTokenCount")?.jsonPrimitive?.int shouldBe 28643
        result.metaInfo.metadata?.get("thoughtsTokenCount")?.jsonPrimitive?.int shouldBe 517
        // Kroog reports output inclusively: 42 candidate tokens plus 517 thought tokens.
        result.metaInfo.outputTokensCount shouldBe 559
        result.metaInfo.reasoningTokensCount shouldBe 517
        result.metaInfo.cacheReadTokensCount shouldBe 28643
    }

    @Test
    fun `executeStreaming emits reasoning delta for thought text parts`() = runTest {
        val model = GoogleModels.Gemini2_5Pro
        val thoughtSignature = "thought-signature-dummy"
        val finalAnswer = "final answer"
        val thoughtText = "internal thinking"
        val finishReason = "STOP"

        val transport = googleStreamingTransport(
            modelId = model.id,
            chunks = listOf(
                """
                {
                  "candidates": [{
                    "content": {
                      "role": "model",
                      "parts": [
                        {
                          "text": "$thoughtText",
                          "thought": true,
                          "thoughtSignature": "$thoughtSignature"
                        },
                        {"text": "$finalAnswer"}
                      ]
                    },
                    "finishReason": "$finishReason",
                    "index": 0
                  }]
                }
                """.trimIndent()
            ),
        )

        val client = GoogleLLMClient(httpClient = transport)

        val frames = client.executeStreaming(
            prompt = Prompt(messages = listOf(Message.User("Hi", RequestMetaInfo.Empty)), id = "id"),
            model = model,
        ).toList()

        frames shouldBe listOf(
            StreamFrame.ReasoningDelta(id = thoughtSignature, text = thoughtText, index = 0),
            StreamFrame.ReasoningComplete(
                id = thoughtSignature,
                content = listOf(thoughtText),
                encrypted = thoughtSignature,
                index = 0,
            ),
            StreamFrame.TextDelta(finalAnswer, 1),
            StreamFrame.TextComplete(finalAnswer, 1),
            StreamFrame.End(
                finishReason,
                ResponseMetaInfo.Empty.copy(
                    modelId = model.id,
                    metadata = JsonObject(mapOf("reasoningReplayFormat" to JsonPrimitive("GEMINI"))),
                )
            ),
        )
    }

    @Test
    fun `executeStreaming separates cross-chunk thought and tool signatures with terminal usage`() = runTest {
        val model = GoogleModels.Gemini2_5Pro
        val thoughtText = "Check the request"
        val thoughtSignature = "thought-text-signature"
        val firstSignature = "first-tool-signature"
        val secondSignature = "second-tool-signature"
        val fixedClock = KoogClock { Instant.fromEpochSeconds(1_700_000_000) }
        val transport = googleStreamingTransport(
            modelId = model.id,
            chunks = listOf(
                """
                {
                  "candidates": [{
                    "content": {
                      "role": "model",
                      "parts": [{
                        "text": "$thoughtText",
                        "thought": true,
                        "thoughtSignature": "$thoughtSignature"
                      }]
                    },
                    "index": 0
                  }]
                }
                """.trimIndent(),
                """
                {
                  "candidates": [{
                    "content": {
                      "role": "model",
                      "parts": [
                        {
                          "functionCall": {
                            "id": "call-1",
                            "name": "read_file",
                            "args": {"path": "one"}
                          },
                          "thoughtSignature": "$firstSignature"
                        },
                        {
                          "functionCall": {
                            "id": "call-2",
                            "name": "read_file",
                            "args": {"path": "two"}
                          },
                          "thoughtSignature": "$secondSignature"
                        }
                      ]
                    },
                    "index": 0
                  }]
                }
                """.trimIndent(),
                """
                {
                  "candidates": [{"finishReason": "STOP", "index": 0}]
                }
                """.trimIndent(),
                """
                {
                  "candidates": [],
                  "usageMetadata": {
                    "promptTokenCount": 11,
                    "candidatesTokenCount": 7,
                    "totalTokenCount": 18
                  }
                }
                """.trimIndent(),
            ),
        )
        val client = GoogleLLMClient(httpClient = transport, clock = fixedClock)

        val frames = client.executeStreaming(
            prompt = Prompt(messages = listOf(Message.User("Use both tools", RequestMetaInfo.Empty)), id = "id"),
            model = model,
        ).toList()

        val expectedMeta = ResponseMetaInfo.create(
            clock = fixedClock,
            totalTokensCount = 18,
            inputTokensCount = 11,
            outputTokensCount = 7,
            modelId = model.id,
            metadata = JsonObject(mapOf("reasoningReplayFormat" to JsonPrimitive("GEMINI"))),
        )
        frames shouldBe listOf(
            StreamFrame.ReasoningDelta(
                id = thoughtSignature,
                text = thoughtText,
                index = 0,
            ),
            StreamFrame.ReasoningComplete(
                id = thoughtSignature,
                content = listOf(thoughtText),
                encrypted = thoughtSignature,
                index = 0,
            ),
            StreamFrame.ReasoningComplete(
                id = null,
                content = emptyList(),
                encrypted = firstSignature,
                index = 1,
            ),
            StreamFrame.ToolCallDelta("call-1", "read_file", "{\"path\":\"one\"}", 1),
            StreamFrame.ToolCallComplete("call-1", "read_file", "{\"path\":\"one\"}", 1),
            StreamFrame.ReasoningComplete(
                id = null,
                content = emptyList(),
                encrypted = secondSignature,
                index = 2,
            ),
            StreamFrame.ToolCallDelta("call-2", "read_file", "{\"path\":\"two\"}", 2),
            StreamFrame.ToolCallComplete("call-2", "read_file", "{\"path\":\"two\"}", 2),
            StreamFrame.End("STOP", expectedMeta),
        )

        val streamedMessage = frames.toMessageResponse()
        val roundTripRequest = client.createGoogleRequest(
            prompt = Prompt(messages = listOf(streamedMessage), id = "round-trip"),
            model = model,
            tools = emptyList(),
        )
        val roundTripParts = roundTripRequest.contents.single().parts.orEmpty()
        val roundTripThought = roundTripParts[0].shouldBeInstanceOf<GooglePart.Text>()
        roundTripThought.text shouldBe thoughtText
        roundTripThought.thought shouldBe true
        roundTripThought.thoughtSignature shouldBe thoughtSignature

        val roundTripCalls = roundTripParts.filterIsInstance<GooglePart.FunctionCall>()
        roundTripCalls shouldHaveSize 2
        roundTripCalls[0].functionCall.id shouldBe "call-1"
        roundTripCalls[0].thoughtSignature shouldBe firstSignature
        roundTripCalls[1].functionCall.id shouldBe "call-2"
        roundTripCalls[1].thoughtSignature shouldBe secondSignature
    }

    @Test
    fun testExecuteStreamingMapsCachedAndThoughtsTokenCountsIntoEndFrame() = runTest {
        val model = GoogleModels.Gemini2_5Pro

        val transport = object : KoogHttpClient {
            override val clientName: String = "GoogleStreamingTokenDetailsTestClient"

            override suspend fun <R : Any> get(
                path: String,
                responseType: KClass<R>,
                parameters: Map<String, String>,
                headers: Map<String, String>,
            ): R = error("GET is not expected in this test")

            override suspend fun <T : Any, R : Any> post(
                path: String,
                requestBody: T,
                requestBodyType: KClass<T>,
                responseType: KClass<R>,
                parameters: Map<String, String>,
                headers: Map<String, String>,
            ): R = error("POST is not expected in this test")

            @Suppress("UNCHECKED_CAST")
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
                val response = GoogleResponse(
                    candidates = listOf(
                        GoogleCandidate(
                            content = GoogleContent(role = "model", parts = listOf(GooglePart.Text(text = "answer"))),
                            finishReason = "STOP",
                            index = 0
                        )
                    ),
                    usageMetadata = GoogleUsageMetadata(
                        promptTokenCount = 31911,
                        candidatesTokenCount = 42,
                        totalTokenCount = 32470,
                        cachedContentTokenCount = 28643,
                        thoughtsTokenCount = 517,
                    )
                )

                val chunk = processStreamingChunk(response as R)
                return if (chunk != null) flowOf(chunk) else emptyFlow()
            }

            override fun <T : Any> lines(
                path: String,
                requestBody: T,
                requestBodyType: KClass<T>,
                parameters: Map<String, String>,
                headers: Map<String, String>,
            ): Flow<String> = error("lines is not expected in this test")

            override fun close(): Unit = Unit
        }

        val client = GoogleLLMClient(httpClient = transport)

        val end = client.executeStreaming(
            prompt = Prompt(messages = listOf(Message.User("Hi", RequestMetaInfo.Empty)), id = "id"),
            model = model,
        ).toList().filterIsInstance<StreamFrame.End>().single()

        end.metaInfo.metadata?.get("cachedContentTokenCount")?.jsonPrimitive?.int shouldBe 28643
        end.metaInfo.metadata?.get("thoughtsTokenCount")?.jsonPrimitive?.int shouldBe 517
        // Kroog reports output inclusively: 42 candidate tokens plus 517 thought tokens.
        end.metaInfo.outputTokensCount shouldBe 559
        end.metaInfo.reasoningTokensCount shouldBe 517
        end.metaInfo.cacheReadTokensCount shouldBe 28643
    }

    @Test
    fun `createGoogleRequest includes Reasoning as Text part with thought=true`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "test")
        val request = client.createGoogleRequest(
            Prompt(
                messages = listOf(
                    Message.User("query", RequestMetaInfo.Empty),
                    Message.Assistant(
                        parts = listOf(
                            MessagePart.Reasoning(encrypted = "prev-sig", content = "Previous thought"),
                        ),
                        metaInfo = ResponseMetaInfo.Empty
                    ),
                ),
                id = "id"
            ),
            GoogleModels.Gemini3_1Pro_Preview,
            emptyList()
        )

        request.contents shouldHaveSize 2
        val thoughtContent = request.contents[1]
        thoughtContent.role shouldBe "model"
        thoughtContent.parts!!.single().shouldBeInstanceOf<GooglePart.Text>()
        val textPart = thoughtContent.parts.single() as GooglePart.Text
        textPart.text shouldBe "Previous thought"
        textPart.thought shouldBe true
        textPart.thoughtSignature shouldBe "prev-sig"
    }

    @Test
    fun `processGoogleCandidate creates Reasoning for InlineData with signature`() {
        val client = GoogleLLMClient(httpClientFactory = KtorKoogHttpClient.Factory(), apiKey = "test")
        val candidate = GoogleCandidate(
            content = GoogleContent(
                role = "model",
                parts = listOf(
                    GooglePart.InlineData(
                        inlineData = GoogleData.Blob("image/png", "png-bytes".encodeToByteArray()),
                        thoughtSignature = "image-sig"
                    )
                )
            ),
            finishReason = "STOP"
        )

        val response = client.processGoogleCandidate(candidate, ResponseMetaInfo.Empty)

        response.parts shouldHaveSize 2
        response.parts[0].shouldBeInstanceOf<MessagePart.Reasoning>()
        (response.parts[0] as MessagePart.Reasoning).encrypted shouldBe "image-sig"

        response.parts[1].shouldBeInstanceOf<MessagePart.Attachment>()
        val filePart = (response.parts[1] as MessagePart.Attachment).source as AttachmentSource.Image
        filePart.format shouldBe "png"
    }
}

internal fun googleStreamingTransport(
    modelId: String,
    chunks: List<String>,
    failure: Exception? = null,
): KoogHttpClient = object : KoogHttpClient {
    override val clientName: String = "GoogleStreamingTestClient"

    override suspend fun <R : Any> get(
        path: String,
        responseType: KClass<R>,
        parameters: Map<String, String>,
        headers: Map<String, String>,
    ): R = error("GET is not expected in this test")

    override suspend fun <T : Any, R : Any> post(
        path: String,
        requestBody: T,
        requestBodyType: KClass<T>,
        responseType: KClass<R>,
        parameters: Map<String, String>,
        headers: Map<String, String>,
    ): R = throw failure ?: error("POST is not expected in this test")

    override fun <T : Any, R : Any, O : Any> sse(
        path: String,
        requestBody: T,
        requestBodyType: KClass<T>,
        dataFilter: (String?) -> Boolean,
        decodeStreamingResponse: (String) -> R,
        processStreamingChunk: (R) -> O?,
        parameters: Map<String, String>,
        headers: Map<String, String>,
    ): Flow<O> = flow {
        failure?.let { throw it }
        path shouldBe "v1beta/models/$modelId:streamGenerateContent"
        requestBody.shouldBeInstanceOf<GoogleRequest>()
        chunks.forEach { chunk ->
            if (dataFilter(chunk)) {
                processStreamingChunk(decodeStreamingResponse(chunk))?.let { emit(it) }
            }
        }
    }

    override fun <T : Any> lines(
        path: String,
        requestBody: T,
        requestBodyType: KClass<T>,
        parameters: Map<String, String>,
        headers: Map<String, String>,
    ): Flow<String> = error("lines is not expected in this test")

    override fun close(): Unit = Unit
}
