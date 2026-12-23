package ai.koog.prompt.executor.clients.openai

import ai.koog.http.client.ktor.KtorKoogHttpClient
import ai.koog.prompt.executor.clients.openai.base.models.ReasoningEffort
import ai.koog.prompt.executor.clients.openai.models.OpenAIInclude
import ai.koog.prompt.executor.clients.openai.models.ReasoningConfig
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.Stream
import kotlin.reflect.KClass
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OpenAILLMClientTest {

    @Test
    fun testMandatoryReasoningModelsRoutingAndRawToolRestrictions() {
        val original = OpenAIModels.Chat.GPT6_1Sol
        listOf(
            original,
            original.copy(id = "sol61-deployment"),
            original.copy(id = "rebuilt-sol61", capabilities = original.capabilities.orEmpty().toList()),
            OpenAIModels.Chat.GPT6_2Astra,
            OpenAIModels.Chat.GPT6_2Sol,
            OpenAIModels.Chat.GPT6_2Sol.copy(capabilities = OpenAIModels.Chat.GPT6_2Sol.capabilities.orEmpty() - LLMCapability.OpenAIExplicitPromptCaching),
            OpenAIModels.Chat.GPT6_3Astra,
            OpenAIModels.Chat.GPT6_3Astra.copy(id = "astra63-deployment"),
        ).forEach { model ->
            assertIs<OpenAIResponsesParams>(client.determineParams(LLMParams(), model))
            assertIs<OpenAIChatParams>(client.determineParams(OpenAIChatParams(), model))
            listOf(null, "low", "medium", "high", "xhigh", "max").forEach { effort ->
                val additional = mapOf(
                    "temperature" to JsonPrimitive(0.4),
                    "top_p" to JsonPrimitive(0.8),
                    "logprobs" to JsonPrimitive(true),
                    "top_logprobs" to JsonPrimitive(5)
                )
                val chat = chatRequest(
                    model,
                    OpenAIChatParams(
                        additionalProperties = additional +
                            (effort?.let { mapOf("reasoning_effort" to JsonPrimitive(it)) } ?: emptyMap())
                    )
                )
                val responses = responsesRequest(
                    model,
                    OpenAIResponsesParams(
                        additionalProperties = additional +
                            (
                                effort?.let { mapOf("reasoning" to buildJsonObject { put("effort", JsonPrimitive(it)) }) }
                                    ?: emptyMap()
                                ),
                        include = listOf(OpenAIInclude.OUTPUT_TEXT_LOGPROBS, OpenAIInclude.INPUT_IMAGE_URL)
                    )
                )
                chat["reasoning_effort"]?.jsonPrimitive?.content shouldBe effort
                responses["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content shouldBe effort
                listOf(chat, responses).forEach { request ->
                    request["model"]?.jsonPrimitive?.content shouldBe model.id
                    additional.keys.forEach { request.containsKey(it) shouldBe false }
                }
                responses["include"]?.jsonArray?.map { it.jsonPrimitive.content } shouldBe
                    listOf("message.input_image.image_url")
            }
            listOf(ReasoningEffort.NONE, ReasoningEffort.MINIMAL).forEach { effort ->
                assertFailsWith<IllegalArgumentException> {
                    chatRequest(model, OpenAIChatParams(reasoningEffort = effort))
                }
                assertFailsWith<IllegalArgumentException> {
                    responsesRequest(model, OpenAIResponsesParams(reasoning = ReasoningConfig(effort = effort)))
                }
            }
            listOf("none", "minimal", "ultra").forEach { effort ->
                assertFailsWith<IllegalArgumentException> {
                    chatRequest(
                        model,
                        OpenAIChatParams(
                            additionalProperties =
                            mapOf("reasoning_effort" to JsonPrimitive(effort))
                        )
                    )
                }
                assertFailsWith<IllegalArgumentException> {
                    responsesRequest(
                        model,
                        OpenAIResponsesParams(
                            additionalProperties =
                            mapOf("reasoning" to buildJsonObject { put("effort", JsonPrimitive(effort)) })
                        )
                    )
                }
            }
            val tools = Json.parseToJsonElement("""[{"type":"function","function":{"name":"lookup"}}]""")
            listOf(
                "tools" to tools,
                "tool_choice" to JsonPrimitive("auto"),
                "parallel_tool_calls" to JsonPrimitive(false)
            ).forEach { property ->
                assertFailsWith<IllegalArgumentException> {
                    chatRequest(model, OpenAIChatParams(additionalProperties = mapOf(property)))
                }
            }
            responsesRequest(model, OpenAIResponsesParams(additionalProperties = mapOf("tools" to tools)))
                .get("tools") shouldBe tools
        }
    }

    @Test
    fun testSolAndLunaProfilesRoutingAndReasoningRestrictions() {
        listOf(OpenAIModels.Chat.GPT6Sol, OpenAIModels.Chat.GPT6Luna).forEach { original ->
            original.contextLength shouldBe 1_050_000
            original.maxOutputTokens shouldBe 128_000
            OpenAIModels.models.contains(original) shouldBe true
            listOf(
                original,
                original.copy(id = "deployment-${original.id}"),
                original.copy(id = "rebuilt-${original.id}", capabilities = original.capabilities.orEmpty().toList()),
            ).forEach { model ->
                assertIs<OpenAIResponsesParams>(client.determineParams(LLMParams(), model))
                assertIs<OpenAIChatParams>(client.determineParams(OpenAIChatParams(), model))
                listOf(
                    null,
                    ReasoningEffort.LOW,
                    ReasoningEffort.MEDIUM,
                    ReasoningEffort.HIGH,
                    ReasoningEffort.XHIGH,
                    ReasoningEffort.MAX,
                    ReasoningEffort.NONE
                ).forEach { effort ->
                    val params = OpenAIChatParams(reasoningEffort = effort, temperature = 0.4)
                    val chat = chatRequest(model, params)
                    val responses = responsesRequest(
                        model,
                        OpenAIResponsesParams(
                            reasoning = effort?.let { ReasoningConfig(effort = it) },
                            temperature = 0.4,
                        )
                    )
                    chat["reasoning_effort"]?.jsonPrimitive?.content shouldBe effort?.name?.lowercase()
                    responses["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content shouldBe
                        effort?.name?.lowercase()
                    listOf(chat, responses).forEach {
                        it.containsKey("temperature") shouldBe (effort == ReasoningEffort.NONE)
                    }
                }
                assertFailsWith<IllegalArgumentException> {
                    chatRequest(model, OpenAIChatParams(reasoningEffort = ReasoningEffort.MINIMAL))
                }
                assertFailsWith<IllegalArgumentException> {
                    responsesRequest(model, OpenAIResponsesParams(reasoning = ReasoningConfig(effort = ReasoningEffort.MINIMAL)))
                }
            }
        }
        OpenAIModels.Chat.GPT6Sol.id shouldBe "gpt-6-sol"
        OpenAIModels.Chat.GPT6Luna.id shouldBe "gpt-6-luna"
    }

    @Test
    fun testSolAndLunaRawToolAndSamplingControlsObeyEffectiveEffort() {
        val tools = Json.parseToJsonElement("""[{"type":"function","function":{"name":"lookup"}}]""")
        listOf(OpenAIModels.Chat.GPT6Sol, OpenAIModels.Chat.GPT6Luna).forEach { model ->
            val raw = mapOf("tools" to tools, "top_p" to JsonPrimitive(0.8), "logprobs" to JsonPrimitive(true))
            val accepted = chatRequest(
                model,
                OpenAIChatParams(
                    additionalProperties = raw + ("reasoning_effort" to JsonPrimitive("none")),
                )
            )
            accepted["tools"] shouldBe tools
            accepted["top_p"] shouldBe JsonPrimitive(0.8)
            accepted["logprobs"] shouldBe JsonPrimitive(true)
            listOf(null, "low", "max").forEach { effort ->
                assertFailsWith<IllegalArgumentException> {
                    chatRequest(
                        model,
                        OpenAIChatParams(
                            additionalProperties = raw +
                                (effort?.let { mapOf("reasoning_effort" to JsonPrimitive(it)) } ?: emptyMap())
                        )
                    )
                }
            }
            val response = responsesRequest(
                model,
                OpenAIResponsesParams(
                    additionalProperties = mapOf("top_p" to JsonPrimitive(0.8)),
                    include = listOf(OpenAIInclude.OUTPUT_TEXT_LOGPROBS, OpenAIInclude.INPUT_IMAGE_URL),
                )
            )
            response.containsKey("top_p") shouldBe false
            response["include"]?.jsonArray?.map { it.jsonPrimitive.content } shouldBe
                listOf("message.input_image.image_url")
        }
    }

    @Test
    fun testAstraDefaultsToResponsesAndHonoursExplicitChat() {
        val model = OpenAIModels.Chat.GPT6Astra
        assertIs<OpenAIResponsesParams>(client.determineParams(LLMParams(), model))
        assertIs<OpenAIChatParams>(client.determineParams(OpenAIChatParams(), model))
        assertIs<OpenAIResponsesParams>(client.determineParams(LLMParams(), model.copy(id = "astra-deployment")))
        assertIs<OpenAIResponsesParams>(
            client.determineParams(
                LLMParams(),
                model.copy(
                    id = "rebuilt-astra",
                    capabilities = model.capabilities.orEmpty().toList(),
                )
            )
        )
    }

    @Test
    fun testOnlyAudioOutputModelsRequestAudioFromChat() {
        listOf(
            OpenAIModels.Chat.GPT6_3Astra,
            OpenAIModels.Chat.GPT6_3Astra.copy(id = "astra63-deployment"),
        ).forEach { model ->
            val request = chatRequest(model, OpenAIChatParams())
            request.containsKey("modalities") shouldBe false
            request.containsKey("audio") shouldBe false
        }
        val request = chatRequest(OpenAIModels.Audio.GptAudio, OpenAIChatParams())
        request["modalities"] shouldBe Json.parseToJsonElement("""["text","audio"]""")
        request["audio"] shouldBe Json.parseToJsonElement("""{"format":"mp3","voice":"alloy"}""")
    }

    @Test
    fun testAstraPreservesSupportedReasoningAndOmitsSamplingOnBothEndpoints() {
        val efforts = listOf(
            null,
            ReasoningEffort.LOW,
            ReasoningEffort.MEDIUM,
            ReasoningEffort.HIGH,
            ReasoningEffort.XHIGH,
            ReasoningEffort.MAX
        )
        val additional = mapOf(
            "temperature" to JsonPrimitive(0.5),
            "top_p" to JsonPrimitive(0.9),
            "top_logprobs" to JsonPrimitive(5),
            "logprobs" to JsonPrimitive(true),
            "custom_option" to JsonPrimitive("preserved"),
        )
        listOf(
            OpenAIModels.Chat.GPT6Astra,
            OpenAIModels.Chat.GPT6Astra.copy(id = "astra-deployment"),
            OpenAIModels.Chat.GPT6Astra.copy(
                id = "rebuilt-astra",
                capabilities = OpenAIModels.Chat.GPT6Astra.capabilities.orEmpty().toList(),
            ),
        )
            .forEach { model ->
                efforts.forEach { effort ->
                    val chat = chatRequest(
                        model,
                        OpenAIChatParams(
                            reasoningEffort = effort,
                            temperature = 0.4,
                            topLogprobs = 5,
                            logprobs = true,
                            additionalProperties = additional,
                        )
                    )
                    val responses = responsesRequest(
                        model,
                        OpenAIResponsesParams(
                            reasoning = effort?.let { ReasoningConfig(effort = it) },
                            temperature = 0.4,
                            topLogprobs = 5,
                            logprobs = true,
                            include = listOf(OpenAIInclude.OUTPUT_TEXT_LOGPROBS, OpenAIInclude.INPUT_IMAGE_URL),
                            stateless = true,
                            additionalProperties = additional,
                        )
                    )
                    listOf(chat, responses).forEach { request ->
                        request["model"]?.jsonPrimitive?.content shouldBe model.id
                        listOf("temperature", "top_p", "top_logprobs", "logprobs").forEach {
                            request.containsKey(it) shouldBe false
                        }
                        request["custom_option"]?.jsonPrimitive?.content shouldBe "preserved"
                    }
                    chat["reasoning_effort"]?.jsonPrimitive?.content shouldBe effort?.name?.lowercase()
                    responses["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content shouldBe
                        effort?.name?.lowercase()
                    responses["include"]?.jsonArray?.map { it.jsonPrimitive.content } shouldBe
                        listOf("message.input_image.image_url", "reasoning.encrypted_content")
                    chatRequest(model, OpenAIChatParams(topP = 0.9)).containsKey("top_p") shouldBe false
                    responsesRequest(model, OpenAIResponsesParams(topP = 0.9)).containsKey("top_p") shouldBe false
                }
            }
    }

    @Test
    fun testAstraRejectsUnsupportedReasoningEfforts() {
        listOf(ReasoningEffort.NONE, ReasoningEffort.MINIMAL).forEach { effort ->
            val chatFailure = assertFailsWith<IllegalArgumentException> {
                chatRequest(OpenAIModels.Chat.GPT6Astra, OpenAIChatParams(reasoningEffort = effort))
            }
            val responsesFailure = assertFailsWith<IllegalArgumentException> {
                responsesRequest(
                    OpenAIModels.Chat.GPT6Astra,
                    OpenAIResponsesParams(
                        reasoning = ReasoningConfig(effort = effort),
                    )
                )
            }
            chatFailure.message shouldBe responsesFailure.message
            chatFailure.message?.contains("Use low instead of none or minimal") shouldBe true
        }
    }

    @Test
    fun testAstraRawPropertiesCannotBypassReasoningToolsOrIncludeRestrictions() {
        val model = OpenAIModels.Chat.GPT6Astra
        listOf("none", "minimal", "ultra").forEach { effort ->
            assertFailsWith<IllegalArgumentException> {
                chatRequest(
                    model,
                    OpenAIChatParams(
                        additionalProperties = mapOf(
                            "reasoning_effort" to JsonPrimitive(effort),
                        )
                    )
                )
            }
            assertFailsWith<IllegalArgumentException> {
                responsesRequest(
                    model,
                    OpenAIResponsesParams(
                        additionalProperties = mapOf(
                            "reasoning" to buildJsonObject { put("effort", JsonPrimitive(effort)) },
                        )
                    )
                )
            }
        }
        listOf(
            "tools" to Json.parseToJsonElement("""[{"type":"function","function":{"name":"lookup"}}]"""),
            "tool_choice" to JsonPrimitive("auto"),
            "parallel_tool_calls" to JsonPrimitive(false),
        ).forEach { property ->
            assertFailsWith<IllegalArgumentException> {
                chatRequest(model, OpenAIChatParams(additionalProperties = mapOf(property)))
            }
        }
        val include = mapOf(
            "include" to buildJsonArray {
                add(JsonPrimitive("message.output_text.logprobs"))
                add(JsonPrimitive("message.input_image.image_url"))
            }
        )
        responsesRequest(model, OpenAIResponsesParams(additionalProperties = include))
            .get("include")?.jsonArray?.map { it.jsonPrimitive.content } shouldBe listOf("message.input_image.image_url")
        responsesRequest(OpenAIModels.Chat.GPT4o, OpenAIResponsesParams(additionalProperties = include))
            .get("include") shouldBe include["include"]
        chatRequest(
            OpenAIModels.Chat.GPT4o,
            OpenAIChatParams(
                additionalProperties = mapOf(
                    "reasoning_effort" to JsonPrimitive("none"),
                )
            )
        )["reasoning_effort"]?.jsonPrimitive?.content shouldBe "none"
    }

    @Test
    fun testOlderModelsRetainSamplingAndLogprobControls() {
        val chat = chatRequest(
            OpenAIModels.Chat.GPT4o,
            OpenAIChatParams(
                temperature = 0.4,
                topLogprobs = 5,
                logprobs = true,
            )
        )
        val responses = responsesRequest(
            OpenAIModels.Chat.GPT4o,
            OpenAIResponsesParams(
                temperature = 0.4,
                topLogprobs = 5,
                logprobs = true,
                include = listOf(OpenAIInclude.OUTPUT_TEXT_LOGPROBS),
            )
        )
        listOf(chat, responses).forEach { request ->
            request["temperature"]?.jsonPrimitive?.double shouldBe 0.4
            request["top_logprobs"]?.jsonPrimitive?.content shouldBe "5"
        }
        chat["logprobs"]?.jsonPrimitive?.content shouldBe "true"
        responses["include"]?.jsonArray?.single()?.jsonPrimitive?.content shouldBe "message.output_text.logprobs"
        chatRequest(OpenAIModels.Chat.GPT4o, OpenAIChatParams(topP = 0.9))
            .get("top_p")?.jsonPrimitive?.double shouldBe 0.9
        responsesRequest(OpenAIModels.Chat.GPT4o, OpenAIResponsesParams(topP = 0.9))
            .get("top_p")?.jsonPrimitive?.double shouldBe 0.9
    }

    fun openAiClientTestCases(): Stream<Arguments> =
        Stream.of(
            Arguments.of(
                LLMParams(),
                OpenAIModels.Chat.GPT4o,
                OpenAIChatParams::class,
            ),
            Arguments.of(
                LLMParams(),
                OpenAIModels.Chat.GPT5_5,
                OpenAIChatParams::class,
            ),
            Arguments.of(
                LLMParams(),
                OpenAIModels.Chat.GPT5_5Pro,
                OpenAIResponsesParams::class,
            ),
            Arguments.of(
                LLMParams(),
                OpenAIModels.Chat.GPT5_6Sol,
                OpenAIChatParams::class,
            ),
            Arguments.of(
                OpenAIChatParams(),
                OpenAIModels.Chat.GPT4o,
                OpenAIChatParams::class,
            ),
            Arguments.of(
                OpenAIResponsesParams(),
                OpenAIModels.Chat.GPT4o,
                OpenAIResponsesParams::class,
            ),
            Arguments.of(
                OpenAIChatParams(),
                OpenAIModels.Audio.GPT4oMiniAudio,
                OpenAIChatParams::class,
            )
        )

    @ParameterizedTest
    @MethodSource("openAiClientTestCases")
    fun `Should use determine Params by input params and model`(
        inputParams: LLMParams,
        model: LLModel,
        expectedClass: KClass<out OpenAIChatParams>
    ) {
        val client = OpenAILLMClient(apiKey = "dummy-key", httpClientFactory = KtorKoogHttpClient.Factory())
        val result = client.determineParams(
            params = inputParams,
            model = model,
        )

        result::class shouldBe expectedClass
    }

    @Test
    fun `GPT-5_6 Responses preserves max and suppresses temperature for positive reasoning`() {
        gpt5_6Models().forEach { model ->
            val request = responsesRequest(
                model,
                OpenAIResponsesParams(
                    temperature = 0.4,
                    reasoning = ReasoningConfig(effort = ReasoningEffort.MAX),
                ),
            )

            request["model"]?.jsonPrimitive?.content shouldBe model.id
            request["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content shouldBe "max"
            request.containsKey("temperature") shouldBe false
        }
    }

    @Test
    fun `GPT-5_6 Chat clamps max to xhigh and suppresses temperature`() {
        gpt5_6Models().forEach { model ->
            val request = chatRequest(
                model,
                OpenAIChatParams(temperature = 0.4, reasoningEffort = ReasoningEffort.MAX),
            )

            request["model"]?.jsonPrimitive?.content shouldBe model.id
            request["reasoning_effort"]?.jsonPrimitive?.content shouldBe "xhigh"
            request.containsKey("temperature") shouldBe false
        }
    }

    @Test
    fun `GPT-5_6 none preserves temperature on both endpoints`() {
        gpt5_6Models().forEach { model ->
            chatRequest(
                model,
                OpenAIChatParams(temperature = 0.4, reasoningEffort = ReasoningEffort.NONE),
            )["temperature"]?.jsonPrimitive?.double shouldBe 0.4
            responsesRequest(
                model,
                OpenAIResponsesParams(
                    temperature = 0.4,
                    reasoning = ReasoningConfig(effort = ReasoningEffort.NONE),
                ),
            )["temperature"]?.jsonPrimitive?.double shouldBe 0.4
        }
    }

    @Test
    fun testGpt56FamilyDetectionPreservesOlderDeploymentSampling() {
        val olderDeployment = OpenAIModels.Chat.GPT5_5.copy(id = "older-deployment")
        chatRequest(
            olderDeployment,
            OpenAIChatParams(temperature = 0.4, reasoningEffort = ReasoningEffort.XHIGH),
        )["temperature"]?.jsonPrimitive?.double shouldBe 0.4
        responsesRequest(
            olderDeployment,
            OpenAIResponsesParams(temperature = 0.4, reasoning = ReasoningConfig(effort = ReasoningEffort.XHIGH)),
        )["temperature"]?.jsonPrimitive?.double shouldBe 0.4

        gpt5_6Models().forEach { model ->
            val rebuilt = model.copy(capabilities = model.capabilities?.toMutableList())
            chatRequest(
                rebuilt,
                OpenAIChatParams(temperature = 0.4, reasoningEffort = ReasoningEffort.MAX),
            ).let { request ->
                request["reasoning_effort"]?.jsonPrimitive?.content shouldBe "xhigh"
                request.containsKey("temperature") shouldBe false
            }
        }
    }

    @Test
    fun testResponsesSnapshotTemperatureUsesEffectiveReasoningEffort() {
        val model = OpenAIModels.Chat.GPT5_4.copy(id = "gpt-5.4-2026-03-05")
        val rawHighEffort = mapOf(
            "reasoning" to buildJsonObject { put("effort", JsonPrimitive("high")) },
            "temperature" to JsonPrimitive(0.7),
        )
        val high = responsesRequest(model, OpenAIResponsesParams(additionalProperties = rawHighEffort))
        high.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content shouldBe "high"
        high.containsKey("temperature") shouldBe false

        val none = responsesRequest(
            model,
            OpenAIResponsesParams(
                reasoning = ReasoningConfig(effort = ReasoningEffort.NONE),
                additionalProperties = rawHighEffort,
            ),
        )
        none.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content shouldBe "none"
        none.getValue("temperature").jsonPrimitive.double shouldBe 0.7

        val defaultEffort = responsesRequest(model, OpenAIResponsesParams(temperature = 0.7))
        defaultEffort.getValue("temperature").jsonPrimitive.double shouldBe 0.7
    }

    @Test
    fun testGpt56DeploymentKeepsWireIdAndClampsEffort() {
        val deployment = OpenAIModels.Chat.GPT5_6Terra.copy(id = "azure-terra-deployment")
        chatRequest(
            deployment,
            OpenAIChatParams(temperature = 0.4, reasoningEffort = ReasoningEffort.MAX),
        ).let { request ->
            request["model"]?.jsonPrimitive?.content shouldBe "azure-terra-deployment"
            request["reasoning_effort"]?.jsonPrimitive?.content shouldBe "xhigh"
            request.containsKey("temperature") shouldBe false
        }
    }

    @Test
    fun testGpt55ChatPreservesHighEffortAndOmitsTemperature() {
        val request = chatRequest(
            OpenAIModels.Chat.GPT5_5,
            OpenAIChatParams(temperature = 0.4, reasoningEffort = ReasoningEffort.XHIGH),
        )
        request["model"]?.jsonPrimitive?.content shouldBe "gpt-5.5"
        request["reasoning_effort"]?.jsonPrimitive?.content shouldBe "xhigh"
        request.containsKey("temperature") shouldBe false
    }

    @Test
    fun `Chat Completions passes arbitrary chat template kwargs unchanged`() {
        val chatTemplateKwargs = buildJsonObject {
            put("thinking", JsonPrimitive(true))
            put("thinking_mode", JsonPrimitive("adaptive"))
            put(
                "provider_options",
                buildJsonArray {
                    add(JsonPrimitive(7))
                    add(buildJsonObject { put("nested", JsonPrimitive("value")) })
                },
            )
        }

        val request = chatRequest(
            OpenAIModels.Chat.GPT4o,
            OpenAIChatParams().withChatTemplateKwargs(chatTemplateKwargs),
        )

        request["chat_template_kwargs"]?.jsonObject shouldBe chatTemplateKwargs
        request["chat_template_kwargs"]?.jsonObject
            ?.get("provider_options")?.jsonArray?.size shouldBe 2
    }

    private fun chatRequest(model: LLModel, params: OpenAIChatParams): JsonObject =
        Json.parseToJsonElement(
            client.serializeChatRequest(model, params),
        ).jsonObject

    private fun responsesRequest(model: LLModel, params: OpenAIResponsesParams): JsonObject =
        Json.parseToJsonElement(
            client.serializeResponsesAPIRequest(
                messages = emptyList(),
                model = model,
                tools = null,
                toolChoice = null,
                params = params,
                stream = false,
            ),
        ).jsonObject

    private fun gpt5_6Models(): List<LLModel> = listOf(
        OpenAIModels.Chat.GPT5_6Sol,
        OpenAIModels.Chat.GPT5_6Terra,
        OpenAIModels.Chat.GPT5_6Luna,
    )

    private val client = RequestSerializingOpenAIClient()

    private class RequestSerializingOpenAIClient :
        OpenAILLMClient(apiKey = "dummy-key", httpClientFactory = KtorKoogHttpClient.Factory()) {
        fun serializeChatRequest(model: LLModel, params: OpenAIChatParams): String =
            serializeProviderChatRequest(
                messages = emptyList(),
                model = model,
                tools = null,
                toolChoice = null,
                params = params,
                stream = false,
            )
    }
}
