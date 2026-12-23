package ai.koog.prompt.executor.clients.openai

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.http.client.KoogHttpClient
import ai.koog.http.client.KoogHttpClientException
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationCategory
import ai.koog.prompt.dsl.ModerationCategoryResult
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.clients.ConnectionTimeoutConfig
import ai.koog.prompt.executor.clients.ImageInputException
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.clients.LLMClientException
import ai.koog.prompt.executor.clients.ReasoningReplayFormat
import ai.koog.prompt.executor.clients.modelsById
import ai.koog.prompt.executor.clients.openai.base.AbstractOpenAILLMClient
import ai.koog.prompt.executor.clients.openai.base.OpenAIBaseSettings
import ai.koog.prompt.executor.clients.openai.base.OpenAICompatibleToolDescriptorSchemaGenerator
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIAudioConfig
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIAudioFormat
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIAudioVoice
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIContentPart
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIMessage
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIModalities
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIStaticContent
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIStreamOptions
import ai.koog.prompt.executor.clients.openai.base.models.OpenAITool
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIToolChoice
import ai.koog.prompt.executor.clients.openai.base.models.ReasoningEffort
import ai.koog.prompt.executor.clients.openai.models.InputContent
import ai.koog.prompt.executor.clients.openai.models.Item
import ai.koog.prompt.executor.clients.openai.models.OpenAIAnnotations
import ai.koog.prompt.executor.clients.openai.models.OpenAIChatCompletionRequest
import ai.koog.prompt.executor.clients.openai.models.OpenAIChatCompletionRequestSerializer
import ai.koog.prompt.executor.clients.openai.models.OpenAIChatCompletionResponse
import ai.koog.prompt.executor.clients.openai.models.OpenAIChatCompletionStreamResponse
import ai.koog.prompt.executor.clients.openai.models.OpenAICodeInterpreterContainer
import ai.koog.prompt.executor.clients.openai.models.OpenAIEmbeddingBatchRequest
import ai.koog.prompt.executor.clients.openai.models.OpenAIEmbeddingRequest
import ai.koog.prompt.executor.clients.openai.models.OpenAIEmbeddingResponse
import ai.koog.prompt.executor.clients.openai.models.OpenAIHostedShellEnvironment
import ai.koog.prompt.executor.clients.openai.models.OpenAIInclude
import ai.koog.prompt.executor.clients.openai.models.OpenAIInputStatus
import ai.koog.prompt.executor.clients.openai.models.OpenAIModelsResponse
import ai.koog.prompt.executor.clients.openai.models.OpenAIPromptCacheBreakpoint
import ai.koog.prompt.executor.clients.openai.models.OpenAIResponsesAPIRequest
import ai.koog.prompt.executor.clients.openai.models.OpenAIResponsesAPIRequestSerializer
import ai.koog.prompt.executor.clients.openai.models.OpenAIResponsesAPIResponse
import ai.koog.prompt.executor.clients.openai.models.OpenAIResponsesTool
import ai.koog.prompt.executor.clients.openai.models.OpenAIResponsesTool.Function
import ai.koog.prompt.executor.clients.openai.models.OpenAIResponsesToolChoice
import ai.koog.prompt.executor.clients.openai.models.OpenAIStreamEvent
import ai.koog.prompt.executor.clients.openai.models.OutputContent
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.AttachmentSource
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.message.isClientManagedExecutionPresentation
import ai.koog.prompt.message.validateClientManagedExecutionPresentation
import ai.koog.prompt.models.ModelCatalogue
import ai.koog.prompt.models.ModelPublisher
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.provider.HostedExecutionAcceptance
import ai.koog.prompt.provider.ProviderApi
import ai.koog.prompt.provider.ProviderCapabilityMatrix
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.prompt.streaming.buildStreamFrameFlow
import ai.koog.prompt.streaming.requireEndFrame
import ai.koog.utils.io.SuitableForIO
import ai.koog.utils.time.KoogClock
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmOverloads
import ai.koog.prompt.executor.clients.openai.base.models.Content as OpenAIContent

private class OpenAIFunctionCallOrderBuffer(
    private val clientName: String,
) {
    private sealed interface Entry {
        val retainedBytes: Int

        data class Unresolved(
            val event: OpenAIStreamEvent.ResponseFunctionCallArgumentsDelta,
            override val retainedBytes: Int,
        ) : Entry

        data class Ready(
            val frame: StreamFrame,
            override val retainedBytes: Int,
        ) : Entry
    }

    private val entries = mutableListOf<Entry>()
    private var retainedBytes: Int = 0

    fun retain(event: OpenAIStreamEvent.ResponseFunctionCallArgumentsDelta) {
        val bytes = event.itemId.encodeToByteArray().size + event.delta.encodeToByteArray().size
        append(Entry.Unresolved(event, bytes))
    }

    fun resolve(itemId: String, toolCall: Item.FunctionToolCall): List<StreamFrame> {
        entries.indices.forEach { index ->
            val entry = entries[index]
            if (entry is Entry.Unresolved && entry.event.itemId == itemId) {
                val frame = entry.event.toFrame(toolCall)
                replace(index, Entry.Ready(frame, frame.retainedSize()))
            }
        }
        return drainReadyPrefix()
    }

    fun emitOrRetain(frames: List<StreamFrame>): List<StreamFrame> {
        if (entries.isEmpty()) return frames
        frames.forEach { frame -> append(Entry.Ready(frame, frame.retainedSize())) }
        return drainReadyPrefix()
    }

    fun requireResolved() {
        if (entries.any { it is Entry.Unresolved }) {
            throw protocolFailure("OpenAI function-call stream ended before canonical call identity arrived")
        }
    }

    fun clear() {
        entries.clear()
        retainedBytes = 0
    }

    private fun append(entry: Entry) {
        checkCapacity(entries.size + 1, retainedBytes.toLong() + entry.retainedBytes)
        entries += entry
        retainedBytes += entry.retainedBytes
    }

    private fun replace(index: Int, entry: Entry) {
        val previous = entries[index]
        val nextBytes = retainedBytes.toLong() - previous.retainedBytes + entry.retainedBytes
        checkCapacity(entries.size, nextBytes)
        entries[index] = entry
        retainedBytes = nextBytes.toInt()
    }

    private fun checkCapacity(count: Int, bytes: Long) {
        if (count > MAX_RETAINED_ENTRIES || bytes > MAX_RETAINED_BYTES) {
            throw protocolFailure("OpenAI function-call identity buffer limit exceeded")
        }
    }

    private fun drainReadyPrefix(): List<StreamFrame> = buildList {
        while (entries.firstOrNull() is Entry.Ready) {
            val entry = entries.removeAt(0) as Entry.Ready
            retainedBytes -= entry.retainedBytes
            add(entry.frame)
        }
    }

    private fun OpenAIStreamEvent.ResponseFunctionCallArgumentsDelta.toFrame(
        toolCall: Item.FunctionToolCall,
    ): StreamFrame.ToolCallDelta = StreamFrame.ToolCallDelta(
        id = toolCall.callId,
        name = toolCall.name,
        content = delta,
        index = outputIndex,
        providerItemId = itemId,
    )

    private fun StreamFrame.retainedSize(): Int = toString().encodeToByteArray().size

    private fun protocolFailure(message: String): LLMClientException =
        LLMClientException(clientName, message)

    private companion object {
        const val MAX_RETAINED_ENTRIES: Int = 256
        const val MAX_RETAINED_BYTES: Long = 1_048_576
    }
}

/** Wire dialect used by the Responses client. Compatible endpoints must declare Responses support explicitly. */
public enum class OpenAIResponsesDialect { OpenAI, Azure, Compatible }

/** Authentication header mechanism applied by the factory-backed client constructor. */
public enum class OpenAICredentialMechanism { Bearer, ApiKey }

/** Closed declaration of Responses support for one configured source. */
public sealed interface OpenAIResponsesCapability {
    /** The source supports the Responses API. */
    public data object Supported : OpenAIResponsesCapability

    /** The source does not declare Responses support and cannot serve a Responses request. */
    public data class Unsupported(public val reason: String) : OpenAIResponsesCapability
}

/** Typed configuration failure raised before an unsupported Responses source performs inference. */
public class OpenAIResponsesConfigurationException(public val reason: String) : IllegalArgumentException(reason)

/**
 * Represents the settings for configuring an OpenAI client.
 *
 * @property responsesAPIPath Explicit Responses endpoint path.
 * @property embeddingsPath Explicit embeddings endpoint path.
 * @property moderationsPath Explicit moderation endpoint path.
 * @property modelsPath Explicit model-catalogue endpoint path.
 * @property responsesDialect Provider wire dialect, never inferred from the hostname.
 * @property credentialMechanism Authentication header mechanism used by the factory constructor.
 * @property queryParameters Provider query parameters, including an explicit Azure API version.
 * @property deployment Explicit Azure deployment name when the dialect is Azure.
 * @property apiVersion Explicit Azure API version when the dialect is Azure.
 */
public class OpenAIClientSettings(
    baseUrl: String = "https://api.openai.com",
    timeoutConfig: ConnectionTimeoutConfig = ConnectionTimeoutConfig(),
    chatCompletionsPath: String = "v1/chat/completions",
    public val responsesAPIPath: String = "v1/responses",
    public val embeddingsPath: String = "v1/embeddings",
    public val moderationsPath: String = "v1/moderations",
    public val modelsPath: String = "v1/models",
    public val responsesDialect: OpenAIResponsesDialect = OpenAIResponsesDialect.OpenAI,
    declaredResponsesCapability: OpenAIResponsesCapability? = null,
    public val credentialMechanism: OpenAICredentialMechanism = OpenAICredentialMechanism.Bearer,
    public val queryParameters: Map<String, String> = emptyMap(),
    public val deployment: String? = null,
    public val apiVersion: String? = null,
) : OpenAIBaseSettings(baseUrl, chatCompletionsPath, timeoutConfig) {
    /** Preserves the pre-Responses-settings JVM constructor for already compiled callers. */
    public constructor(
        baseUrl: String,
        timeoutConfig: ConnectionTimeoutConfig = ConnectionTimeoutConfig(),
        chatCompletionsPath: String = "v1/chat/completions",
        responsesAPIPath: String = "v1/responses",
        embeddingsPath: String = "v1/embeddings",
        moderationsPath: String = "v1/moderations",
        modelsPath: String = "v1/models",
    ) : this(
        baseUrl = baseUrl,
        timeoutConfig = timeoutConfig,
        chatCompletionsPath = chatCompletionsPath,
        responsesAPIPath = responsesAPIPath,
        embeddingsPath = embeddingsPath,
        moderationsPath = moderationsPath,
        modelsPath = modelsPath,
        responsesDialect = OpenAIResponsesDialect.OpenAI,
    )

    /** Effective capability. Compatible endpoints default to unsupported until callers declare support. */
    public val responsesCapability: OpenAIResponsesCapability = declaredResponsesCapability ?: when (responsesDialect) {
        OpenAIResponsesDialect.OpenAI,
        OpenAIResponsesDialect.Azure -> OpenAIResponsesCapability.Supported
        OpenAIResponsesDialect.Compatible -> OpenAIResponsesCapability.Unsupported(
            "OpenAI-compatible source must declare Responses support"
        )
    }
}

/**
 * Implementation of [LLMClient] for OpenAI API.
 *
 * @param settings The base URL and timeouts for the OpenAI API, defaults to "https://api.openai.com" and 900 s
 * @param httpClient A fully configured [KoogHttpClient] for making API requests. Use the secondary constructor
 *   that accepts an API key and a [KoogHttpClient.Factory] to create a client with standard defaults.
 * @param clock Clock instance used for tracking response metadata timestamps.
 */
@OptIn(ExperimentalAtomicApi::class)
public open class OpenAILLMClient @JvmOverloads constructor(
    private val settings: OpenAIClientSettings = OpenAIClientSettings(),
    httpClient: KoogHttpClient,
    clock: KoogClock = KoogClock.System,
    private val toolsConverter: OpenAICompatibleToolDescriptorSchemaGenerator = OpenAICompatibleToolDescriptorSchemaGenerator(),
) : AbstractOpenAILLMClient<OpenAIChatCompletionResponse, OpenAIChatCompletionStreamResponse>(
    settings = settings,
    httpClient = httpClient,
    clock = clock,
    logger = staticLogger,
    toolsConverter = toolsConverter
) {

    @JvmOverloads
    public constructor(
        apiKey: String,
        settings: OpenAIClientSettings = OpenAIClientSettings(),
        httpClientFactory: KoogHttpClient.Factory,
        clock: KoogClock = KoogClock.System,
        toolsConverter: OpenAICompatibleToolDescriptorSchemaGenerator = OpenAICompatibleToolDescriptorSchemaGenerator(),
    ) : this(
        settings = settings,
        httpClient = httpClientFactory.create(
            clientName = OPENAI_CLIENT_NAME,
            baseUrl = settings.baseUrl,
            headers = when (settings.credentialMechanism) {
                OpenAICredentialMechanism.Bearer -> mapOf("Authorization" to "Bearer $apiKey")
                OpenAICredentialMechanism.ApiKey -> mapOf("api-key" to apiKey)
            },
            queryParameters = settings.queryParameters,
            requestTimeoutMillis = settings.timeoutConfig.requestTimeoutMillis,
            connectTimeoutMillis = settings.timeoutConfig.connectTimeoutMillis,
            socketTimeoutMillis = settings.timeoutConfig.socketTimeoutMillis,
            json = defaultOpenAIJson,
        ),
        clock = clock,
        toolsConverter = toolsConverter
    )

    /**
     * Returns the specific implementation of the `LLMProvider` associated with this client.
     *
     * In this case, it identifies the `OpenAI` provider as the designated LLM provider
     * for the client.
     *
     * @return The `LLMProvider` instance representing OpenAI.
     */
    override fun llmProvider(): LLMProvider = LLMProvider.OpenAI

    override fun serializeProviderChatRequest(
        messages: List<OpenAIMessage>,
        model: LLModel,
        tools: List<OpenAITool>?,
        toolChoice: OpenAIToolChoice?,
        params: LLMParams,
        stream: Boolean
    ): String {
        val chatParams = params.toOpenAIChatParams()
        // GPT-6 accepts audio on Responses only and never returns it.
        val audioOutput = model.supports(LLMCapability.Audio) && !model.isGpt6()
        val modalities = if (audioOutput) {
            listOf(OpenAIModalities.Text, OpenAIModalities.Audio)
        } else {
            null
        }
        val audioConfig = if (chatParams.audio == null && audioOutput) {
            OpenAIAudioConfig(OpenAIAudioFormat.MP3, OpenAIAudioVoice.Alloy)
        } else {
            chatParams.audio
        }

        val responseFormat = createResponseFormat(chatParams.schema, model)
        val streamOptions = if (stream) {
            OpenAIStreamOptions(includeUsage = true)
        } else {
            null
        }
        val reasoningEffort = chatParams.reasoningEffort?.let { effort ->
            if (model.isGpt56() && effort == ReasoningEffort.MAX) ReasoningEffort.XHIGH else effort
        }

        val request = OpenAIChatCompletionRequest(
            messages = messages,
            model = model.id,
            audio = audioConfig,
            frequencyPenalty = chatParams.frequencyPenalty,
            logprobs = chatParams.logprobs,
            maxCompletionTokens = chatParams.maxTokens,
            modalities = modalities,
            numberOfChoices = model.takeIf { it.supports(LLMCapability.MultipleChoices) }
                ?.let { chatParams.numberOfChoices },
            parallelToolCalls = chatParams.parallelToolCalls,
            prediction = chatParams.speculation?.let { OpenAIStaticContent(OpenAIContent.Text(it)) },
            presencePenalty = chatParams.presencePenalty,
            promptCacheKey = chatParams.promptCacheKey?.let { legacyKey ->
                OpenAIPromptCacheKey.deriveLegacy(
                    dialect = settings.responsesDialect,
                    model = settings.deployment ?: model.id,
                    legacyKey = legacyKey,
                )
            },
            reasoningEffort = model.takeIf { it.supports(LLMCapability.Thinking) }
                ?.let { reasoningEffort },
            responseFormat = responseFormat,
            safetyIdentifier = chatParams.safetyIdentifier,
            serviceTier = chatParams.serviceTier,
            stop = chatParams.stop,
            store = chatParams.store,
            stream = stream,
            streamOptions = streamOptions,
            temperature = model.reasoningTemperature(chatParams.temperature, chatParams.reasoningEffort),
            toolChoice = toolChoice,
            tools = tools,
            topLogprobs = chatParams.topLogprobs,
            topP = chatParams.topP,
            user = chatParams.user,
            webSearchOptions = chatParams.webSearchOptions,
            chatTemplateKwargs = chatParams.chatTemplateKwargs,
            additionalProperties = chatParams.additionalProperties
                ?.minus(OPENAI_PROMPT_CACHE_KEY_PROPERTY)
                ?.minus(OPENAI_CHAT_TEMPLATE_KWARGS_PROPERTY),
        )

        return serialiseRequest(OpenAIChatCompletionRequestSerializer, request, model, responses = false)
    }

    private fun List<Item>.imageCount(): Int = sumOf { item ->
        when (item) {
            is Item.InputMessage -> item.content.count { it is InputContent.Image }
            is Item.ComputerToolCallOutput -> 1
            is Item.FunctionToolCallOutput -> (item.output as? JsonArray)?.count {
                ((it as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull == "input_image"
            } ?: 0
            else -> 0
        }
    }

    private fun List<Item>.checkImagePayloadFailure(failure: Throwable) {
        val status = generateSequence(failure) { it.cause }.filterIsInstance<KoogHttpClientException>().firstOrNull()?.statusCode
        if (status == 413 && imageCount() > 0) {
            throw ImageInputException("The request containing these images exceeds the size this Responses endpoint accepts.")
        }
    }

    internal fun serializeResponsesAPIRequest(
        messages: List<Item>,
        model: LLModel,
        tools: List<OpenAIResponsesTool>?,
        toolChoice: OpenAIResponsesToolChoice?,
        params: OpenAIResponsesParams,
        stream: Boolean
    ): String {
        val imageLimit = when (settings.responsesDialect) {
            OpenAIResponsesDialect.Azure -> 50
            OpenAIResponsesDialect.OpenAI -> {
                val host = settings.baseUrl.removePrefix("https://").substringBefore('/').removeSuffix(":443").lowercase()
                if (host == "api.openai.com" || host.endsWith(".api.openai.com")) 1_500 else null
            }
            OpenAIResponsesDialect.Compatible -> null
        }
        if (imageLimit != null) {
            val images = messages.imageCount()
            if (images > imageLimit) {
                throw ImageInputException(
                    "This request contains $images images. The selected endpoint accepts up to $imageLimit images per request."
                )
            }
        }
        if (params.stateless) {
            require(params.store != true) { "Stateless Responses requests require store=false" }
        }
        val responseFormat = params.schema?.toResponsesTextConfig(model)

        val responsesTools = buildList {
            addAll(tools.orEmpty())
            params.codeInterpreter?.let { add(it.toOpenAIResponsesTool()) }
            params.hostedShell?.let { config ->
                val environment = config.containerId?.let { OpenAIHostedShellEnvironment.Reference(it) }
                    ?: OpenAIHostedShellEnvironment.Auto(config.fileIds.takeIf { it.isNotEmpty() })
                add(OpenAIResponsesTool.HostedShell(environment))
            }
        }.ifEmpty { null }

        val request = OpenAIResponsesAPIRequest(
            background = params.background,
            include = params.include.withEncryptedReasoningForStateless(params.stateless),
            input = messages,
            maxOutputTokens = params.maxTokens,
            maxToolCalls = params.maxToolCalls,
            model = settings.deployment ?: model.id,
            parallelToolCalls = params.parallelToolCalls,
            promptCacheKey = params.promptCacheIdentity?.let { identity ->
                OpenAIPromptCacheKey.derive(
                    dialect = settings.responsesDialect,
                    model = settings.deployment ?: model.id,
                    identity = identity,
                )
            } ?: params.promptCacheKey?.let { legacyKey ->
                OpenAIPromptCacheKey.deriveLegacy(
                    dialect = settings.responsesDialect,
                    model = settings.deployment ?: model.id,
                    legacyKey = legacyKey,
                )
            },
            reasoning = model.takeIf { it.supports(LLMCapability.Thinking) }
                ?.let { params.reasoning },
            safetyIdentifier = params.safetyIdentifier,
            serviceTier = params.serviceTier,
            store = if (params.stateless) false else params.store,
            stream = stream,
            temperature = model.reasoningTemperature(params.temperature, params.reasoning?.effort),
            text = responseFormat,
            toolChoice = toolChoice,
            tools = responsesTools,
            topLogprobs = params.topLogprobs,
            topP = params.topP,
            truncation = params.truncation,
            additionalProperties = params.additionalProperties.withoutReservedPromptCacheKey(),
        )

        return serialiseRequest(OpenAIResponsesAPIRequestSerializer, request, model, responses = true)
    }

    private fun List<OpenAIInclude>?.withEncryptedReasoningForStateless(stateless: Boolean): List<OpenAIInclude>? {
        if (!stateless) return this
        return (orEmpty() + OpenAIInclude.REASONING_ENCRYPTED_CONTENT).distinct()
    }

    private fun Map<String, JsonElement>?.withoutReservedPromptCacheKey(): Map<String, JsonElement>? =
        this?.minus(OPENAI_PROMPT_CACHE_KEY_PROPERTY)

    private fun LLModel.reasoningTemperature(
        temperature: Double?,
        effort: ReasoningEffort?,
    ): Double? = temperature.takeUnless { isGpt56() && effort != null && effort != ReasoningEffort.NONE }

    // Check the flattened request so additional properties obey the same model restrictions.
    private fun <T> serialiseRequest(
        serializer: SerializationStrategy<T>,
        value: T,
        model: LLModel,
        responses: Boolean,
    ): String {
        val gpt6 = model.isGpt6()
        val responsesApi = if (responses) responsesSamplingApi() else null
        val profile = when {
            gpt6 -> null
            responsesApi != null -> ModelCatalogue.find(model.id, responsesApi)
            !responses && settings.responsesDialect == OpenAIResponsesDialect.OpenAI -> ModelCatalogue.find(model.id)
            else -> null
        }?.takeIf { it.publisher == ModelPublisher.OPENAI }
        val temperatureEfforts = profile?.temperature?.allowedReasoningEfforts
        val omitTemperature = responsesApi in profile?.temperature?.omittedProviderApis.orEmpty()
        if (!gpt6 && !omitTemperature && temperatureEfforts == null) return json.encodeToString(serializer, value)

        val request = json.encodeToJsonElement(serializer, value).jsonObject
        val semanticId = profile?.id
        val effort = request.reasoningEffort(responses) ?: defaultSamplingEfforts[semanticId]
        val restrictSampling = effort != null && temperatureEfforts != null && effort !in temperatureEfforts
        val compatible = when {
            gpt6 -> normaliseGpt6Request(request, model, responses, effort)
            restrictSampling && semanticId in conditionalSamplingModels -> request.withoutSamplingParameters(responses)
            omitTemperature || restrictSampling -> JsonObject(request - "temperature")
            else -> request
        }
        return json.encodeToString(JsonObject.serializer(), compatible)
    }

    private fun responsesSamplingApi(): ProviderApi? = when (settings.responsesDialect) {
        OpenAIResponsesDialect.OpenAI -> ProviderApi.OPENAI_RESPONSES
        OpenAIResponsesDialect.Azure -> ProviderApi.AZURE_RESPONSES
        OpenAIResponsesDialect.Compatible -> null
    }

    private fun JsonObject.reasoningEffort(responses: Boolean): String? {
        val effort = if (responses) (get("reasoning") as? JsonObject)?.get("effort") else get("reasoning_effort")
        return (effort as? JsonPrimitive)?.contentOrNull
    }

    private fun normaliseGpt6Request(
        request: JsonObject,
        model: LLModel,
        responses: Boolean,
        effort: String?,
    ): JsonObject {
        require(
            effort == null ||
                effort in setOf("low", "medium", "high", "xhigh", "max") ||
                (!model.isGpt6ReasoningOnly() && effort == "none")
        ) {
            if (model.isGpt6ReasoningOnly()) {
                "Use low instead of none or minimal for ${model.id}."
            } else {
                "${model.id} does not support reasoning effort $effort. Use low instead of minimal."
            }
        }
        if (!responses && (model.isGpt6ReasoningOnly() || effort != "none")) {
            require(
                request["tools"]?.jsonArray.isNullOrEmpty() &&
                    "tool_choice" !in request &&
                    "parallel_tool_calls" !in request &&
                    request["messages"]?.jsonArray.orEmpty().none { item ->
                        val message = item.jsonObject
                        message["role"]?.jsonPrimitive?.content == "tool" ||
                            !message["tool_calls"]?.jsonArray.isNullOrEmpty()
                    }
            ) { "GPT-6 tool calling with reasoning requires Responses. Use OpenAIResponsesParams. GPT-6 Sol and Luna also allow Chat with effort none." }
        }
        if (!model.isGpt6ReasoningOnly() && effort == "none") return request
        return request.withoutSamplingParameters(responses)
    }

    private fun JsonObject.withoutSamplingParameters(responses: Boolean): JsonObject {
        val compatible = toMutableMap()
        compatible.keys.removeAll(samplingParameters)
        if (responses) {
            (get("include") as? JsonArray)?.let { includes ->
                compatible["include"] =
                    JsonArray(includes.filterNot { (it as? JsonPrimitive)?.contentOrNull == "message.output_text.logprobs" })
            }
        }
        return JsonObject(compatible)
    }

    private fun OpenAICodeInterpreterConfig.toOpenAIResponsesTool(): OpenAIResponsesTool.CodeInterpreter {
        val validated = OpenAICodeInterpreterConfig(fileIds = fileIds.toList(), containerId = containerId)
        val container = when {
            validated.containerId != null -> OpenAICodeInterpreterContainer.Reused(validated.containerId)
            validated.fileIds.isEmpty() -> OpenAICodeInterpreterContainer.Auto
            else -> OpenAICodeInterpreterContainer.AutoWithFiles(fileIds = validated.fileIds)
        }
        return OpenAIResponsesTool.CodeInterpreter(container)
    }

    private fun LLModel.isGpt56(): Boolean =
        id == OpenAIModels.Chat.GPT5_6Sol.id ||
            id == OpenAIModels.Chat.GPT5_6Terra.id ||
            id == OpenAIModels.Chat.GPT5_6Luna.id ||
            // A deployment copy retains the catalogue list. Equal capability values also occur on GPT-5.5.
            capabilities === OpenAIModels.Chat.GPT5_6Sol.capabilities

    override val clientName: String = OPENAI_CLIENT_NAME

    private companion object {
        private const val OPENAI_CLIENT_NAME = "OpenAILLMClient"
        private const val OPENAI_PROMPT_CACHE_KEY_PROPERTY = "prompt_cache_key"
        private val jsonContentHeaders = mapOf("Content-Type" to "application/json")
        private val responsesAudioTypes = setOf("audio/wav", "audio/mpeg", "audio/mp4", "audio/webm", "audio/ogg")
        private val samplingParameters = setOf("temperature", "top_p", "top_logprobs", "logprobs")

        // https://developers.openai.com/api/docs/guides/latest-model?model=gpt-5.4
        private val conditionalSamplingModels = setOf("gpt-5.2", "gpt-5.4")

        // The model pages document defaults for the canonical models and their snapshots.
        private val defaultSamplingEfforts = mapOf(
            "gpt-5.2" to "none",
            "gpt-5.4" to "none",
            "gpt-5.4-mini" to "none",
            "gpt-5.4-nano" to "none",
            "gpt-5.5" to "medium",
        )
        private val staticLogger = KotlinLogging.logger { }
        private val defaultOpenAIJson = kotlinx.serialization.json.Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
            explicitNulls = false
            namingStrategy = kotlinx.serialization.json.JsonNamingStrategy.SnakeCase
        }
    }

    override fun processProviderChatResponse(response: OpenAIChatCompletionResponse): List<Message.Assistant> {
        require(response.choices.isNotEmpty()) { "Empty choices in response" }
        return response.choices.map {
            it.message.toMessageResponse(
                it.finishReason,
                createMetaInfo(response.usage),
            )
        }
    }

    override fun decodeStreamingResponse(data: String): OpenAIChatCompletionStreamResponse =
        json.decodeFromString(data)

    override fun decodeResponse(data: String): OpenAIChatCompletionResponse =
        json.decodeFromString(data)

    override fun processStreamingResponse(
        response: Flow<OpenAIChatCompletionStreamResponse>
    ): Flow<StreamFrame> = buildStreamFrameFlow {
        var finishReason: String? = null
        var metaInfo: ResponseMetaInfo? = null

        response.collect { chunk ->
            chunk.choices.firstOrNull()?.let { choice ->

                choice.delta.content?.let { emitTextDelta(it, choice.index) }

                choice.delta.toolCalls?.forEach { openAIToolCall ->
                    val index = openAIToolCall.index
                    val id = openAIToolCall.id
                    val functionName = openAIToolCall.function?.name
                    val functionArgs = openAIToolCall.function?.arguments
                    emitToolCallDelta(id, functionName, functionArgs, index)
                }

                choice.delta.reasoningContent
                    ?.takeIf { it.isNotBlank() }
                    ?.let { emitReasoningDelta(text = it, index = choice.index) }

                choice.finishReason?.let { finishReason = it }
            }

            chunk.usage?.let {
                val update = createMetaInfo(it)
                val countsChanged =
                    (update.inputTokensCount != null && update.inputTokensCount != metaInfo?.inputTokensCount) ||
                        (update.outputTokensCount != null && update.outputTokensCount != metaInfo?.outputTokensCount)
                val input = update.inputTokensCount ?: metaInfo?.inputTokensCount
                val output = update.outputTokensCount ?: metaInfo?.outputTokensCount
                metaInfo = update.copy(
                    inputTokensCount = input,
                    outputTokensCount = output,
                    totalTokensCount = input?.let { i -> output?.let { o -> i + o } }
                        ?: update.totalTokensCount ?: metaInfo?.totalTokensCount.takeUnless { countsChanged },
                    cacheReadTokensCount = update.cacheReadTokensCount ?: metaInfo?.cacheReadTokensCount,
                    cacheWriteTokensCount = update.cacheWriteTokensCount ?: metaInfo?.cacheWriteTokensCount,
                    reasoningTokensCount = update.reasoningTokensCount ?: metaInfo?.reasoningTokensCount,
                )
            }
        }

        emitEnd(finishReason, metaInfo)
    }

    override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant {
        prompt.validateClientManagedExecutionPresentation()
        return selectExecutionStrategy(prompt, model) { request, params ->
            when (params) {
                is OpenAIResponsesParams -> {
                    model.requireCapability(LLMCapability.OpenAIEndpoint.Responses)
                    val result = getResponseWithResponsesAPI(request, params, model, tools)
                    ReasoningReplayFormat.RESPONSES.record(
                        processResponsesAPIResponse(result),
                        model
                    )
                }

                is OpenAIChatParams -> {
                    model.requireCapability(LLMCapability.OpenAIEndpoint.Completions)
                    super.execute(request, model, tools)
                }
            }
        }
    }

    override fun executeStreaming(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>
    ): Flow<StreamFrame> {
        prompt.validateClientManagedExecutionPresentation()
        return selectExecutionStrategy(prompt, model) { request, params ->
            when (params) {
                is OpenAIResponsesParams -> ReasoningReplayFormat.RESPONSES.record(
                    flow { emitAll(executeResponsesStreaming(request, model, tools, params)) },
                    model
                )
                is OpenAIChatParams -> super.executeStreaming(request, model, tools)
            }
        }
    }

    private fun executeResponsesStreaming(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>,
        params: OpenAIResponsesParams
    ): Flow<StreamFrame> {
        logger.debug { "Executing streaming prompt: $prompt with model: $model" }

        if (tools.isNotEmpty() || params.codeInterpreter != null || params.hostedShell != null) {
            model.requireCapability(LLMCapability.Tools)
        }
        val llmTools = tools.takeIf { it.isNotEmpty() }?.map {
            Function(
                name = it.name,
                parameters = toolsConverter.generate(it),
                description = it.description
            )
        }

        val messages = convertPromptToResponsesMessages(prompt, model)
        val request = serializeResponsesAPIRequest(
            messages = messages,
            model = model,
            tools = llmTools,
            toolChoice = prompt.params.toolChoice?.toOpenAIResponseToolChoice(),
            params = params,
            stream = true
        )
        val toolCallsByItemId = mutableMapOf<String, Item.FunctionToolCall>()
        val orderedFrames = OpenAIFunctionCallOrderBuffer(clientName)
        val codeContainerByItemId = mutableMapOf<String, String>()
        val shell = OpenAIHostedShellExecution(json, params.hostedShell)
        val completedShellItems = mutableSetOf<Int>()
        val pendingShellProgress = mutableMapOf<String, MessagePart.HostedExecution.Progress>()
        val citationsByItemId = mutableMapOf<String, MutableList<MessagePart.GeneratedFileCitation>>()
        var providerEventSeen = false

        fun MutableList<StreamFrame>.addShellCall(item: Item.ShellCall, index: Int) {
            val update = shell.call(item)
            val progress = pendingShellProgress.remove(item.callId)
            val updates = if (update is MessagePart.HostedExecution.Request) {
                listOfNotNull(update, progress)
            } else {
                listOfNotNull(progress, update)
            }
            updates.forEach { add(StreamFrame.HostedExecutionUpdate(it, index)) }
        }

        return httpClient.sse(
            path = settings.responsesAPIPath,
            requestBody = request,
            requestBodyType = String::class,
            headers = jsonContentHeaders,
            // Some gateways end a Responses stream with the Chat Completions end marker.
            dataFilter = { it != "[DONE]" },
            decodeStreamingResponse = {
                json.decodeFromString<OpenAIStreamEvent>(it)
            },
            processStreamingChunk = { event ->
                providerEventSeen = true
                // Carry provider failures through the transport so previously queued frames drain first.
                when (event) {
                    is OpenAIStreamEvent.ResponseFailed -> return@sse Result.failure<List<StreamFrame>>(
                        responsesFailure(event.response.error?.code, event.response.error?.message)
                    )
                    is OpenAIStreamEvent.Error -> return@sse Result.failure<List<StreamFrame>>(
                        responsesFailure(event.code, event.message)
                    )
                    else -> Unit
                }
                val drained = mutableListOf<StreamFrame>()
                val currentFrames = buildList {
                    when (event) {
                        is OpenAIStreamEvent.ResponseOutputItemAdded -> {
                            when (val item = event.item) {
                                is Item.FunctionToolCall -> {
                                    val itemId = requireNotNull(item.id) {
                                        "OpenAI function-call output item omitted its provider item ID"
                                    }
                                    require(item.callId.isNotBlank()) {
                                        "OpenAI function-call output item omitted its call ID"
                                    }
                                    toolCallsByItemId[itemId] = item
                                    drained += orderedFrames.resolve(itemId, item)
                                }
                                is Item.ShellCall -> {
                                    // Wait for the final item to introduce a complete request before showing its progress.
                                    pendingShellProgress[item.callId] = shell.started(item, event.sequenceNumber)
                                }
                                is Item.CodeInterpreterToolCall -> {
                                    codeContainerByItemId[item.id] = item.containerId
                                    add(
                                        StreamFrame.CodeExecutionStart(
                                            id = "execution:${item.id}",
                                            containerId = item.containerId,
                                            index = event.outputIndex,
                                            providerItemId = item.id,
                                        )
                                    )
                                }
                                else -> Unit
                            }
                        }

                        is OpenAIStreamEvent.ResponseOutputTextDelta -> {
                            add(
                                StreamFrame.TextDelta(
                                    text = event.delta,
                                    index = event.outputIndex,
                                    providerItemId = event.itemId,
                                )
                            )
                        }

                        is OpenAIStreamEvent.ResponseOutputTextDone -> {
                            add(
                                StreamFrame.TextComplete(
                                    text = event.text,
                                    index = event.outputIndex,
                                    providerItemId = event.itemId,
                                    generatedFileCitations = citationsByItemId.remove(event.itemId).orEmpty(),
                                )
                            )
                        }

                        is OpenAIStreamEvent.ResponseOutputTextAnnotationAdded -> {
                            event.annotation.toGeneratedFileCitation(event.itemId)?.let { citation ->
                                citationsByItemId.getOrPut(event.itemId, ::mutableListOf).add(citation)
                            }
                        }

                        is OpenAIStreamEvent.ResponseReasoningTextDelta -> {
                            // https://developers.openai.com/api/reference/resources/responses/streaming-events#response.reasoning_text.delta
                            add(
                                StreamFrame.ReasoningDelta(
                                    text = event.delta,
                                    index = event.outputIndex,
                                    providerItemId = event.itemId,
                                )
                            )
                        }

                        is OpenAIStreamEvent.ResponseReasoningSummaryTextDelta -> {
                            // https://developers.openai.com/api/reference/resources/responses/streaming-events#response.reasoning_text.delta
                            add(
                                StreamFrame.ReasoningDelta(
                                    summary = event.delta,
                                    index = event.outputIndex,
                                    providerItemId = event.itemId,
                                )
                            )
                        }

                        is OpenAIStreamEvent.ResponseFunctionCallArgumentsDelta -> {
                            val toolCall = toolCallsByItemId[event.itemId]
                            if (toolCall == null) {
                                orderedFrames.retain(event)
                            } else {
                                add(
                                    StreamFrame.ToolCallDelta(
                                        id = toolCall.callId,
                                        name = toolCall.name,
                                        content = event.delta,
                                        index = event.outputIndex,
                                        providerItemId = event.itemId,
                                    )
                                )
                            }
                        }

                        is OpenAIStreamEvent.ResponseCodeInterpreterCallCodeDelta -> {
                            val containerId = requireNotNull(codeContainerByItemId[event.itemId]) {
                                "Code Interpreter delta arrived before its output item was added"
                            }
                            add(
                                StreamFrame.CodeExecutionCodeDelta(
                                    id = "execution:${event.itemId}",
                                    containerId = containerId,
                                    code = event.delta,
                                    index = event.outputIndex,
                                    providerItemId = event.itemId,
                                )
                            )
                        }

                        is OpenAIStreamEvent.ResponseOutputItemDone -> {
                            when (val item = event.item) {
                                is Item.Text -> {
                                    add(StreamFrame.TextComplete(item.value, event.outputIndex))
                                }

                                is Item.Reasoning -> {
                                    // https://developers.openai.com/api/reference/resources/responses/streaming-events#response.reasoning_text.done
                                    if (
                                        item.summary.isEmpty() &&
                                        item.content.isNullOrEmpty() &&
                                        item.encryptedContent == null
                                    ) {
                                        logger.debug { "Got and empty (hidden) reasoning from the model, ignoring it." }
                                    } else {
                                        add(
                                            StreamFrame.ReasoningComplete(
                                                id = null,
                                                content = item.content?.map { content -> content.text } ?: emptyList(),
                                                summary = item.summary.map { content -> content.text },
                                                encrypted = item.encryptedContent,
                                                index = event.outputIndex,
                                                providerItemId = item.id,
                                            )
                                        )
                                    }
                                }

                                is Item.FunctionToolCall -> {
                                    item.id?.let { itemId -> toolCallsByItemId.remove(itemId) }
                                    val itemId = requireNotNull(item.id) {
                                        "OpenAI completed function call omitted its provider item ID"
                                    }
                                    require(item.callId.isNotBlank()) {
                                        "OpenAI completed function call omitted its call ID"
                                    }
                                    drained += orderedFrames.resolve(itemId, item)
                                    add(
                                        StreamFrame.ToolCallComplete(
                                            id = item.callId,
                                            name = item.name,
                                            content = item.arguments,
                                            index = event.outputIndex,
                                            providerItemId = item.id,
                                        )
                                    )
                                }

                                is Item.ShellCall -> {
                                    if (completedShellItems.add(event.outputIndex)) {
                                        addShellCall(item, event.outputIndex)
                                    }
                                }

                                is Item.ShellCallOutput -> {
                                    if (completedShellItems.add(event.outputIndex)) {
                                        add(StreamFrame.HostedExecutionUpdate(shell.result(item), event.outputIndex))
                                    }
                                }

                                is Item.CodeInterpreterToolCall -> {
                                    codeContainerByItemId.remove(item.id)
                                    val part = item.toMessagePart()
                                    part.outputs.forEach { output ->
                                        add(
                                            StreamFrame.CodeExecutionOutput(
                                                id = part.id,
                                                containerId = part.containerId,
                                                output = output,
                                                index = event.outputIndex,
                                                providerItemId = item.id,
                                            )
                                        )
                                    }
                                    part.failure?.let { failure ->
                                        add(
                                            StreamFrame.CodeExecutionFailure(
                                                id = part.id,
                                                containerId = part.containerId,
                                                failure = failure,
                                                index = event.outputIndex,
                                                providerItemId = item.id,
                                            )
                                        )
                                    }
                                    add(
                                        StreamFrame.CodeExecutionComplete(
                                            id = part.id,
                                            code = part.code,
                                            containerId = part.containerId,
                                            outputs = part.outputs,
                                            failure = part.failure,
                                            index = event.outputIndex,
                                            providerItemId = item.id,
                                        )
                                    )
                                    item.toHostedExecutionParts().forEach { hostedPart ->
                                        add(StreamFrame.HostedExecutionUpdate(hostedPart, event.outputIndex))
                                    }
                                }

                                else -> Unit
                            }
                        }

                        // Completed output items hold the full commands and outputs for presentation and replay.
                        is OpenAIStreamEvent.ResponseShellCallCommandAdded,
                        is OpenAIStreamEvent.ResponseShellCallCommandDelta,
                        is OpenAIStreamEvent.ResponseShellCallCommandDone,
                        is OpenAIStreamEvent.ResponseShellCallOutputContentDelta,
                        is OpenAIStreamEvent.ResponseShellCallOutputContentDone -> Unit

                        is OpenAIStreamEvent.ResponseCompleted,
                        is OpenAIStreamEvent.ResponseIncomplete -> {
                            val terminalResponse = when (event) {
                                is OpenAIStreamEvent.ResponseCompleted -> event.response
                                is OpenAIStreamEvent.ResponseIncomplete -> event.response
                                else -> error("Unexpected terminal event")
                            }
                            orderedFrames.requireResolved()
                            terminalResponse.output.forEachIndexed { index, item ->
                                if (index !in completedShellItems) {
                                    when (item) {
                                        is Item.ShellCall -> addShellCall(item, index)
                                        is Item.ShellCallOutput -> add(StreamFrame.HostedExecutionUpdate(shell.result(item), index))
                                        else -> Unit
                                    }
                                }
                            }
                            add(
                                StreamFrame.End(
                                    finishReason = null,
                                    metaInfo = createResponsesMetaInfo(terminalResponse.usage),
                                )
                            )
                        }

                        else -> Unit
                    }
                }
                Result.success(drained + orderedFrames.emitOrRetain(currentFrames))
            }
        ).transform { frames ->
            frames.getOrThrow().forEach { emit(it) }
        }.onCompletion { failure ->
            if (failure is CancellationException) {
                orderedFrames.clear()
            } else if (failure == null) {
                orderedFrames.requireResolved()
            }
        }.catch { failure ->
            if (failure is CancellationException) {
                orderedFrames.clear()
                throw failure
            }
            messages.checkImagePayloadFailure(failure)
            val typedFailure = params.containerFailure(failure) ?: failure
            val recoveryParams = params.staleContainerRecoveryParams(typedFailure, providerEventSeen)
            if (recoveryParams != null) {
                val recoveryPrompt = recoveryPrompt(prompt, recoveryParams, typedFailure)
                val staleContainerId = requireNotNull(params.hostedContainerId)
                emit(
                    StreamFrame.HostedExecutionUpdate(
                        MessagePart.HostedExecution.Progress(
                            message = "stale_container_recovered",
                            executionId = staleContainerRecoveryExecutionId(staleContainerId),
                            containerId = staleContainerId,
                        )
                    )
                )
                emitAll(executeResponsesStreaming(recoveryPrompt, model, tools, recoveryParams))
            } else {
                if (typedFailure is LLMClientException) throw typedFailure
                throw LLMClientException(clientName = clientName, message = typedFailure.message, cause = typedFailure)
            }
        }.requireEndFrame()
    }

    override suspend fun executeMultipleChoices(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>
    ): List<Message.Assistant> = selectExecutionStrategy(prompt, model) { request, params ->
        when (params) {
            is OpenAIChatParams -> super.executeMultipleChoices(request, model, tools)

            is OpenAIResponsesParams -> {
                /*
                Responses API does not currently expose a native "n" parameter,
                 so we issue multiple independent responses and aggregate them.
                 This path is required for models like gpt-5.1-codex that only
                 support the Responses endpoint and return 404 on Chat Completions.
                 */
                val choices = (params.numberOfChoices ?: 1).coerceAtLeast(1)
                coroutineScope {
                    List(choices) {
                        async {
                            val result = getResponseWithResponsesAPI(request, params, model, tools)
                            ReasoningReplayFormat.RESPONSES.record(
                                processResponsesAPIResponse(result),
                                model
                            )
                        }
                    }.awaitAll()
                }
            }
        }
    }

    /**
     * Embeds the given text using the OpenAI embeddings API.
     *
     * @param text The text to embed.
     * @param model The model to use for embedding. Must have the Embed capability.
     * @return A list of floating-point values representing the embedding.
     * @throws IllegalArgumentException if the model does not have the Embed capability.
     */
    override suspend fun embed(text: String, model: LLModel): List<Double> {
        model.requireCapability(LLMCapability.Embed)

        logger.debug { "Embedding text with model: ${model.id}" }

        val request = OpenAIEmbeddingRequest(
            model = model.id,
            input = text
        )

        val openAIResponse = try {
            httpClient.post(
                path = settings.embeddingsPath,
                requestBody = request,
                requestBodyType = OpenAIEmbeddingRequest::class,
                responseType = OpenAIEmbeddingResponse::class
            )
        } catch (e: Exception) {
            throw LLMClientException(
                clientName = clientName,
                message = e.message,
                cause = e
            )
        }
        if (openAIResponse.data.isEmpty()) {
            val exception = LLMClientException(clientName, "Empty data in OpenAI embedding response")
            logger.error(exception) { exception.message }
            throw exception
        }
        return openAIResponse.data.first().embedding
    }

    /**
     * Embeds all [inputs] in one request and returns vectors in input order.
     * Empty inputs return an empty list without contacting the provider.
     *
     * @throws IllegalArgumentException If [model] lacks embedding support or the response indices
     * do not contain exactly one entry for each input.
     */
    override suspend fun embed(inputs: List<String>, model: LLModel): List<List<Double>> {
        model.requireCapability(LLMCapability.Embed)
        if (inputs.isEmpty()) return emptyList()

        val response = try {
            httpClient.post(
                path = settings.embeddingsPath,
                requestBody = OpenAIEmbeddingBatchRequest(model = model.id, input = inputs),
                requestBodyType = OpenAIEmbeddingBatchRequest::class,
                responseType = OpenAIEmbeddingResponse::class,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw LLMClientException(clientName = clientName, message = e.message, cause = e)
        }
        require(response.data.size == inputs.size) {
            "Expected ${inputs.size} embeddings but received ${response.data.size}"
        }
        val indices = response.data.map { it.index }
        require(indices.all { it in inputs.indices } && indices.distinct().size == inputs.size) {
            "Embedding response must contain each input index exactly once"
        }
        return response.data.sortedBy { it.index }.map { it.embedding }
    }

    /**
     * Moderates text and image content based on the provided model's capabilities.
     *
     * @param prompt The prompt containing text messages and optional attachments to be moderated.
     * @param model The language model to use for moderation. Must have the `Moderation` capability.
     * @return The moderation result, including flagged content, categories, scores, and associated metadata.
     * @throws IllegalArgumentException If the specified model does not support moderation.
     */
    public override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult {
        logger.debug { "Moderating text and image content with model: $model" }

        model.requireCapability(LLMCapability.Moderation)

        require(prompt.messages.isNotEmpty()) { "Can't moderate an empty prompt" }

        val input = prompt.messages
            .map { message ->
                require(message.parts.all { it is MessagePart.Text || (it is MessagePart.Attachment && it.source is AttachmentSource.Image) }) {
                    "Only image attachments are supported for moderation"
                }

                message.parts.filterIsInstance<MessagePart.Text>().toMessageContent(model)
            }
            .let { contents ->
                /*
                 If all messages contain only text, merge it all in a single text input,
                 to support OpenAI-compatible providers that do not support attachments.

                 Otherwise create a single content instance with all the parts
                 */
                if (contents.all { it is OpenAIContent.Text }) {
                    val text = contents.joinToString(separator = "\n\n") { (it as OpenAIContent.Text).value }

                    OpenAIContent.Text(text)
                } else {
                    val parts = contents.flatMap { content ->
                        when (content) {
                            is OpenAIContent.Parts -> content.value
                            is OpenAIContent.Text -> listOf(OpenAIContentPart.Text(content.value))
                        }
                    }

                    OpenAIContent.Parts(parts)
                }
            }

        val request = OpenAIModerationRequest(
            input = input,
            model = model.id
        )

        val openAIResponse = withContext(Dispatchers.SuitableForIO) {
            try {
                httpClient.post(
                    path = settings.moderationsPath,
                    requestBody = request,
                    requestBodyType = OpenAIModerationRequest::class,
                    responseType = OpenAIModerationResponse::class
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw LLMClientException(
                    clientName = clientName,
                    message = e.message,
                    cause = e
                )
            }
        }

        if (openAIResponse.results.isEmpty()) {
            val exception = LLMClientException(clientName, "Empty results in OpenAI moderation response")
            logger.error(exception) { exception.message }
            throw exception
        }
        val result = openAIResponse.results.first()

        // Convert OpenAI categories to a map
        return convertModerationResult(result)
    }

    /**
     * Retrieves the list of available models from OpenAI.
     * https://platform.openai.com/docs/api-reference/models/list
     *
     * @return A list of model identifiers available from OpenAI.
     */
    override suspend fun models(): List<LLModel> {
        logger.debug { "Fetching available models from OpenAI" }

        val models = httpClient.get(
            path = settings.modelsPath,
            responseType = OpenAIModelsResponse::class
        )

        val modelsById = OpenAIModels.modelsById()

        return models.data.map { (id) ->
            modelsById[id] ?: ModelCatalogue.find(id)
                ?.takeIf { it.publisher == ModelPublisher.OPENAI }
                ?.let { modelsById[it.id]?.copy(id = id) }
                ?: LLModel(provider = llmProvider(), id = id)
        }
    }

    private fun convertModerationResult(result: OpenAIModerationResult): ModerationResult {
        // Convert OpenAI categories to a map
        val categories = mapOf(
            ModerationCategory.Harassment to result.categories.harassment,
            ModerationCategory.HarassmentThreatening to result.categories.harassmentThreatening,
            ModerationCategory.Hate to result.categories.hate,
            ModerationCategory.HateThreatening to result.categories.hateThreatening,
            ModerationCategory.Sexual to result.categories.sexual,
            ModerationCategory.SexualMinors to result.categories.sexualMinors,
            ModerationCategory.Violence to result.categories.violence,
            ModerationCategory.ViolenceGraphic to result.categories.violenceGraphic,
            ModerationCategory.SelfHarm to result.categories.selfHarm,
            ModerationCategory.SelfHarmIntent to result.categories.selfHarmIntent,
            ModerationCategory.SelfHarmInstructions to result.categories.selfHarmInstructions,
            ModerationCategory.Illicit to (result.categories.illicit ?: false),
            ModerationCategory.IllicitViolent to (result.categories.illicitViolent ?: false)
        )

        // Convert OpenAI category scores to a map
        val categoryScores = mapOf(
            ModerationCategory.Harassment to result.categoryScores.harassment,
            ModerationCategory.HarassmentThreatening to result.categoryScores.harassmentThreatening,
            ModerationCategory.Hate to result.categoryScores.hate,
            ModerationCategory.HateThreatening to result.categoryScores.hateThreatening,
            ModerationCategory.Sexual to result.categoryScores.sexual,
            ModerationCategory.SexualMinors to result.categoryScores.sexualMinors,
            ModerationCategory.Violence to result.categoryScores.violence,
            ModerationCategory.ViolenceGraphic to result.categoryScores.violenceGraphic,
            ModerationCategory.SelfHarm to result.categoryScores.selfHarm,
            ModerationCategory.SelfHarmIntent to result.categoryScores.selfHarmIntent,
            ModerationCategory.SelfHarmInstructions to result.categoryScores.selfHarmInstructions,
            ModerationCategory.Illicit to (result.categoryScores.illicit ?: 0.0),
            ModerationCategory.IllicitViolent to (result.categoryScores.illicitViolent ?: 0.0)
        )

        // Convert category applied input types if available
        val categoryAppliedInputTypes = result.categoryAppliedInputTypes?.let { appliedTypes ->
            buildMap {
                appliedTypes.harassment?.map { ModerationResult.InputType.valueOf(it.uppercase()) }
                    ?.let { put(ModerationCategory.Harassment, it) }
                appliedTypes.harassmentThreatening?.map {
                    ModerationResult.InputType.valueOf(it.uppercase())
                }
                    ?.let { put(ModerationCategory.HarassmentThreatening, it) }
                appliedTypes.hate?.map { ModerationResult.InputType.valueOf(it.uppercase()) }
                    ?.let { put(ModerationCategory.Hate, it) }
                appliedTypes.hateThreatening?.map { ModerationResult.InputType.valueOf(it.uppercase()) }
                    ?.let { put(ModerationCategory.HateThreatening, it) }
                appliedTypes.sexual?.map { ModerationResult.InputType.valueOf(it.uppercase()) }
                    ?.let { put(ModerationCategory.Sexual, it) }
                appliedTypes.sexualMinors?.map { ModerationResult.InputType.valueOf(it.uppercase()) }
                    ?.let { put(ModerationCategory.SexualMinors, it) }
                appliedTypes.violence?.map { ModerationResult.InputType.valueOf(it.uppercase()) }
                    ?.let { put(ModerationCategory.Violence, it) }
                appliedTypes.violenceGraphic?.map { ModerationResult.InputType.valueOf(it.uppercase()) }
                    ?.let { put(ModerationCategory.ViolenceGraphic, it) }
                appliedTypes.selfHarm?.map { ModerationResult.InputType.valueOf(it.uppercase()) }
                    ?.let { put(ModerationCategory.SelfHarm, it) }
                appliedTypes.selfHarmIntent?.map { ModerationResult.InputType.valueOf(it.uppercase()) }
                    ?.let { put(ModerationCategory.SelfHarmIntent, it) }
                appliedTypes.selfHarmInstructions?.map {
                    ModerationResult.InputType.valueOf(it.uppercase())
                }
                    ?.let { put(ModerationCategory.SelfHarmInstructions, it) }
                appliedTypes.illicit?.map { ModerationResult.InputType.valueOf(it.uppercase()) }
                    ?.let { put(ModerationCategory.Illicit, it) }
                appliedTypes.illicitViolent?.map { ModerationResult.InputType.valueOf(it.uppercase()) }
                    ?.let { put(ModerationCategory.IllicitViolent, it) }
            }
        } ?: emptyMap()

        return ModerationResult(
            isHarmful = result.flagged,
            categories = categories.mapValues { (category, detected) ->
                ModerationCategoryResult(
                    detected,
                    categoryScores[category],
                    categoryAppliedInputTypes[category] ?: emptyList()
                )
            }
        )
    }

    private data class ResponsesExecutionResult(
        val response: OpenAIResponsesAPIResponse,
        val recoveredContainerId: String? = null,
        val hostedShell: OpenAIHostedShellConfig? = null,
    )

    private suspend fun getResponseWithResponsesAPI(
        prompt: Prompt,
        params: OpenAIResponsesParams,
        model: LLModel,
        tools: List<ToolDescriptor>
    ): ResponsesExecutionResult {
        logger.debug { "Executing prompt: $prompt with tools: $tools and model: $model" }

        if (tools.isNotEmpty() || params.codeInterpreter != null || params.hostedShell != null) {
            model.requireCapability(LLMCapability.Tools)
        }

        val llmTools = tools.takeIf { it.isNotEmpty() }?.map {
            Function(
                name = it.name,
                parameters = toolsConverter.generate(it),
                description = it.description
            )
        }

        suspend fun post(requestParams: OpenAIResponsesParams, requestPrompt: Prompt = prompt): OpenAIResponsesAPIResponse {
            val messages = convertPromptToResponsesMessages(requestPrompt, model)
            val request = serializeResponsesAPIRequest(
                messages,
                model,
                llmTools,
                requestParams.toolChoice?.toOpenAIResponseToolChoice(),
                requestParams,
                false
            )
            return try {
                httpClient.post(
                    path = settings.responsesAPIPath,
                    requestBody = request,
                    requestBodyType = String::class,
                    responseType = OpenAIResponsesAPIResponse::class,
                    headers = jsonContentHeaders,
                )
            } catch (failure: KoogHttpClientException) {
                messages.checkImagePayloadFailure(failure)
                throw failure
            }
        }

        return try {
            ResponsesExecutionResult(post(params), hostedShell = params.hostedShell)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            val typedFailure = params.containerFailure(failure) ?: failure
            val recoveryParams = params.staleContainerRecoveryParams(typedFailure, providerEventSeen = false)
                ?: throw typedFailure
            val recoveryPrompt = recoveryPrompt(prompt, recoveryParams, typedFailure)
            ResponsesExecutionResult(
                response = try {
                    post(recoveryParams, recoveryPrompt)
                } catch (retryFailure: Exception) {
                    if (retryFailure is CancellationException) throw retryFailure
                    throw recoveryParams.containerFailure(retryFailure) ?: retryFailure
                },
                recoveredContainerId = params.hostedContainerId,
                hostedShell = recoveryParams.hostedShell,
            )
        }
    }

    private fun convertPromptToResponsesMessages(prompt: Prompt, model: LLModel): List<Item> {
        prompt.validateClientManagedExecutionPresentation()
        return buildList {
            prompt.messages.forEach { message ->
                when (message) {
                    is Message.System -> {
                        message.configurationUpdate()?.let { update ->
                            require(settings.responsesDialect == OpenAIResponsesDialect.OpenAI && model.isGpt6()) {
                                "Configuration updates require the direct OpenAI GPT-6 Responses API"
                            }
                            require(update.effort != ReasoningEffort.MINIMAL && !(model.isGpt6ReasoningOnly() && update.effort == ReasoningEffort.NONE)) {
                                "Unsupported configuration update effort for ${model.id}"
                            }
                            add(update.toItem(model))
                            return@forEach
                        }
                        add(
                            Item.InputMessage(
                                role = "developer",
                                content = message.parts.toResponsesMessageContent(model)
                            )
                        )
                    }

                    is Message.User -> {
                        // First add tool results
                        message.parts.filterIsInstance<MessagePart.Tool.Result>().forEach { part ->
                            if (model.supports(LLMCapability.Tools)) {
                                add(
                                    Item.FunctionToolCallOutput(
                                        callId = requireNotNull(part.id) {
                                            "OpenAI function-result replay requires a call ID"
                                        },
                                        output = part.toResponsesToolOutput(model),
                                        id = part.providerItemId,
                                    )
                                )
                            } else {
                                logger.debug { "Model does not support tools, ignoring tool result message" }
                            }
                        }

                        // Only after add user texts if not empty
                        message.parts.filterIsInstance<MessagePart.ContentPart>().let {
                            if (it.isNotEmpty()) {
                                add(
                                    Item.InputMessage(
                                        role = "user",
                                        content = it.toResponsesMessageContent(model)
                                    )
                                )
                            }
                        }
                    }

                    is Message.Assistant -> {
                        val history = ReasoningReplayFormat.RESPONSES.requestView(message, model) ?: return@forEach
                        val codeInterpreterReplay = history.parts.canonicalOpenAICodeInterpreterReplay()
                        val shellReplay = OpenAIHostedShellReplay(json)
                        val emittedCodeInterpreterIds = mutableSetOf<String>()
                        history.parts.forEach { part ->
                            when (part) {
                                is MessagePart.ContentPart -> {
                                    when (part) {
                                        is MessagePart.Text -> {
                                            add(
                                                Item.OutputMessage(
                                                    content = listOf(
                                                        OutputContent.Text(
                                                            text = part.text,
                                                            annotations = part.generatedFileCitations.map {
                                                                it.toOpenAIAnnotation()
                                                            },
                                                        )
                                                    ),
                                                    id = part.providerItemId,
                                                )
                                            )
                                        }

                                        is MessagePart.Attachment -> {
                                            // TODO: implement
                                        }
                                    }
                                }

                                is MessagePart.Tool.Call -> {
                                    if (model.supports(LLMCapability.Tools)) {
                                        add(
                                            Item.FunctionToolCall(
                                                callId = requireNotNull(part.id) {
                                                    "OpenAI function-call replay requires a call ID"
                                                },
                                                name = part.tool,
                                                // `args` already holds the JSON-encoded arguments; re-encoding here would
                                                // double-encode it into a quoted string that strict backends (e.g. DashScope) reject.
                                                arguments = part.args,
                                                id = part.providerItemId,
                                            )
                                        )
                                    } else {
                                        logger.debug { "Model does not support tools, ignoring tool call message" }
                                    }
                                }

                                is MessagePart.CodeExecution -> {
                                    model.requireCapability(LLMCapability.Tools)
                                    val replayId = part.openAIReplayId()
                                    if (emittedCodeInterpreterIds.add(replayId)) {
                                        addAll(codeInterpreterReplay.getValue(replayId))
                                    }
                                }

                                is MessagePart.Reasoning -> {
                                    if (model.supports(LLMCapability.Thinking)) {
                                        add(
                                            Item.Reasoning(
                                                id = requireNotNull(part.providerItemId) {
                                                    "OpenAI reasoning replay requires a provider item ID"
                                                },
                                                content = part.content.map { Item.Reasoning.Content(text = it) }
                                                    .ifEmpty { null },
                                                encryptedContent = part.encrypted,
                                                summary = part.summary?.map { Item.Reasoning.Summary(text = it) }
                                                    ?: emptyList(),
                                            )
                                        )
                                    } else {
                                        logger.debug { "Model does not support reasoning, ignoring reasoning message" }
                                    }
                                }

                                is MessagePart.GeneratedFile -> {
                                    if (!part.isClientManagedExecutionPresentation()) {
                                        add(part.toOpenAIItem())
                                    }
                                }

                                is MessagePart.HostedExecution -> {
                                    val replay = part.nativeReplay()
                                    if (replay != null) {
                                        require(!part.isClientManagedExecutionPresentation()) {
                                            "Client-managed execution presentation cannot carry native hosted shell replay"
                                        }
                                        requireHostedShellCapability(model)
                                        add(shellReplay.item(part, replay))
                                    } else if (
                                        !part.isClientManagedExecutionPresentation() &&
                                        (part !is MessagePart.HostedExecution.Progress || part.providerItemId != null)
                                    ) {
                                        val replayId = part.openAIReplayId()
                                        if (emittedCodeInterpreterIds.add(replayId)) {
                                            addAll(codeInterpreterReplay.getValue(replayId))
                                        }
                                    }
                                }
                            }
                        }
                        shellReplay.requireResolved()
                    }
                }
            }
        }
    }

    private fun MessagePart.Tool.Result.toResponsesToolOutput(model: LLModel): JsonElement {
        val resultMarker = openAIBreakpoint(model, settings.responsesDialect)
        val single = parts.singleOrNull() as? MessagePart.Text
        if (single != null && resultMarker == null && single.openAIBreakpoint(model, settings.responsesDialect) == null) {
            return JsonPrimitive(single.text)
        }
        val blocks = parts.mapNotNull { part ->
            val marker = part.openAIBreakpoint(model, settings.responsesDialect)
            val block = when (part) {
                is MessagePart.Text -> InputContent.Text(part.text, marker)
                is MessagePart.Attachment -> when (val source = part.source) {
                    is AttachmentSource.Image -> when (val content = source.content) {
                        is AttachmentContent.URL -> InputContent.Image(imageUrl = content.url, promptCacheBreakpoint = marker)
                        is AttachmentContent.Binary -> InputContent.Image(
                            imageUrl = "data:${source.mimeType};base64,${content.asBase64()}",
                            promptCacheBreakpoint = marker,
                        )
                        else -> null
                    }
                    is AttachmentSource.File -> when (val content = source.content) {
                        is AttachmentContent.URL -> InputContent.File(fileUrl = content.url, filename = source.fileName, promptCacheBreakpoint = marker)
                        is AttachmentContent.Binary -> InputContent.File(
                            fileData = "data:${source.mimeType};base64,${content.asBase64()}",
                            filename = source.fileName,
                            promptCacheBreakpoint = marker,
                        )
                        else -> null
                    }
                    is AttachmentSource.Audio ->
                        if (model.supports(LLMCapability.Audio)) source.toResponsesAudio(marker) else null
                    else -> null
                }
            }
            if (block == null) logger.warn { "Skipping unsupported attachment in OpenAI tool result" }
            block?.let { json.encodeToJsonElement(InputContent.serializer(), it).jsonObject }
        }.toMutableList()
        if (resultMarker != null && blocks.isNotEmpty()) {
            val last = blocks.last()
            blocks[blocks.lastIndex] = JsonObject(last + ("prompt_cache_breakpoint" to json.encodeToJsonElement(resultMarker)))
        }
        return JsonArray(blocks)
    }

    /** Returns null when the Responses API does not accept the content or its type. */
    private fun AttachmentSource.Audio.toResponsesAudio(marker: OpenAIPromptCacheBreakpoint?): InputContent.Audio? {
        val binary = content as? AttachmentContent.Binary ?: return null
        val type = when (val declared = mimeType.substringBefore(';').trim().lowercase()) {
            "audio/x-wav", "audio/wave", "audio/vnd.wave" -> "audio/wav"
            "audio/mp3" -> "audio/mpeg"
            "audio/m4a", "audio/x-m4a" -> "audio/mp4"
            else -> declared
        }
        if (type !in responsesAudioTypes) return null
        return InputContent.Audio("data:$type;base64,${binary.asBase64()}", marker)
    }

    private fun List<MessagePart.ContentPart>.toResponsesMessageContent(model: LLModel): List<InputContent> {
        val contentParts = this
        return buildList {
            contentParts.forEach { part ->
                when (part) {
                    is MessagePart.Text -> {
                        add(InputContent.Text(part.text, part.openAIBreakpoint(model, settings.responsesDialect)))
                    }

                    is MessagePart.Attachment -> {
                        when (val source = part.source) {
                            is AttachmentSource.Image -> {
                                model.requireCapability(LLMCapability.Vision.Image)

                                val imageUrl: String = when (val content = source.content) {
                                    is AttachmentContent.URL -> content.url
                                    is AttachmentContent.Binary -> "data:${source.mimeType};base64,${content.asBase64()}"
                                    else -> throw IllegalArgumentException("Unsupported image attachment content: ${content::class}")
                                }

                                add(InputContent.Image(imageUrl = imageUrl, promptCacheBreakpoint = part.openAIBreakpoint(model, settings.responsesDialect)))
                            }

                            is AttachmentSource.File -> {
                                model.requireCapability(LLMCapability.Document)

                                val fileData = when (val content = source.content) {
                                    is AttachmentContent.Binary -> "data:${source.mimeType};base64,${content.asBase64()}"
                                    else -> null
                                }

                                val fileUrl = when (val content = source.content) {
                                    is AttachmentContent.URL -> content.url
                                    else -> null
                                }

                                add(
                                    InputContent.File(
                                        fileData = fileData,
                                        fileUrl = fileUrl,
                                        filename = source.fileName,
                                        promptCacheBreakpoint = part.openAIBreakpoint(model, settings.responsesDialect),
                                    )
                                )
                            }

                            is AttachmentSource.Audio -> {
                                model.requireCapability(LLMCapability.Audio)

                                add(
                                    source.toResponsesAudio(part.openAIBreakpoint(model, settings.responsesDialect))
                                        ?: throw LLMClientException(
                                            clientName,
                                            "Unsupported audio attachment of type ${source.mimeType}. " +
                                                "Supply binary content of type ${responsesAudioTypes.joinToString()}."
                                        )
                                )
                            }

                            else -> throw LLMClientException(
                                clientName,
                                "Unsupported attachment type: $part, for model: $model with Responses API"
                            )
                        }
                    }
                }
            }
        }
    }

    private fun createResponsesMetaInfo(usage: OpenAIResponsesAPIResponse.Usage?): ResponseMetaInfo =
        ResponseMetaInfo.create(
            clock = clock,
            inputTokensCount = usage?.inputTokens,
            outputTokensCount = usage?.outputTokens,
            totalTokensCount = usage?.inputTokens?.let { input -> usage.outputTokens?.let { input + it } }
                ?: usage?.totalTokens,
            cacheReadTokensCount = usage?.inputTokensDetails?.cachedTokens,
            cacheWriteTokensCount = usage?.inputTokensDetails?.cacheWriteTokens,
            reasoningTokensCount = usage?.outputTokensDetails?.reasoningTokens,
        )

    private fun responsesFailure(code: String?, message: String?): LLMClientException {
        val detail = message?.takeIf { it.isNotBlank() } ?: "OpenAI response failed without an error message"
        return LLMClientException(clientName, code?.takeIf { it.isNotBlank() }?.let { "$it: $detail" } ?: detail)
    }

    private fun processResponsesAPIResponse(result: ResponsesExecutionResult): Message.Assistant {
        val response = result.response
        val shell = OpenAIHostedShellExecution(json, result.hostedShell)
        if (response.status == OpenAIInputStatus.FAILED) {
            throw responsesFailure(response.error?.code, response.error?.message)
        }
        require(response.output.isNotEmpty()) { "Empty output in response" }

        val responseStatus = response.status.name.lowercase()
        val incompleteReason = when (val reason = response.incompleteDetails?.reason) {
            null, "max_output_tokens", "max_messages", "content_filter", "steered" -> reason
            else -> "unknown"
        }
        val metaInfo = createResponsesMetaInfo(response.usage).copy(
            metadata = buildJsonObject {
                put("responseStatus", responseStatus)
                incompleteReason?.let { put("incompleteReason", it) }
            },
        )

        var finishReason: String? = null

        val parts = buildList {
            result.recoveredContainerId?.let { staleContainerId ->
                add(
                    MessagePart.HostedExecution.Progress(
                        message = "stale_container_recovered",
                        executionId = staleContainerRecoveryExecutionId(staleContainerId),
                        containerId = staleContainerId,
                    )
                )
            }
            response.output.forEach { output ->
                when (output) {
                    is Item.Reasoning -> {
                        add(
                            MessagePart.Reasoning(
                                id = null,
                                encrypted = output.encryptedContent,
                                content = output.content?.map { it.text } ?: emptyList(),
                                summary = output.summary.map { it.text },
                                providerItemId = output.id,
                            )
                        )
                    }

                    is Item.OutputMessage -> {
                        finishReason = output.status?.name
                        output.content.forEach { content ->
                            when (content) {
                                is OutputContent.Text -> {
                                    add(
                                        MessagePart.Text(
                                            text = content.text,
                                            providerItemId = output.id,
                                            generatedFileCitations = content.annotations.mapNotNull {
                                                it.toGeneratedFileCitation(output.id)
                                            },
                                        )
                                    )
                                }

                                is OutputContent.Refusal -> {
                                    add(MessagePart.Text(content.refusal, providerItemId = output.id))
                                }
                            }
                        }
                    }

                    is Item.FunctionToolCall -> {
                        add(
                            MessagePart.Tool.Call(
                                id = output.callId,
                                tool = output.name,
                                args = output.arguments,
                                providerItemId = output.id,
                            )
                        )
                    }

                    is Item.ShellCall -> add(shell.call(output))
                    is Item.ShellCallOutput -> add(shell.result(output))

                    is Item.CodeInterpreterToolCall -> {
                        add(output.toMessagePart())
                        addAll(output.toHostedExecutionParts())
                    }

                    else -> throw LLMClientException(
                        clientName,
                        "Unexpected response from $clientName: no tool calls and no content"
                    )
                }
            }
        }

        return Message.Assistant(
            parts = parts,
            finishReason = finishReason,
            metaInfo = metaInfo
        )
    }

    private fun MessagePart.CodeExecution.toOpenAIItem(): Item.CodeInterpreterToolCall =
        Item.CodeInterpreterToolCall(
            code = code,
            containerId = requireNotNull(containerId) {
                "OpenAI code execution replay requires a provider container ID"
            },
            id = requireNotNull(providerItemId) {
                "OpenAI code execution replay requires a provider item ID"
            },
            outputs =
            outputs.map { output ->
                when (output) {
                    is MessagePart.CodeExecution.Output.Logs ->
                        Item.CodeInterpreterToolCall.Output.Logs(output.logs)
                    is MessagePart.CodeExecution.Output.Image ->
                        Item.CodeInterpreterToolCall.Output.Image(output.url)
                }
            },
            status =
            when (failure) {
                null -> OpenAIInputStatus.COMPLETED
                MessagePart.CodeExecution.Failure.FAILED -> OpenAIInputStatus.FAILED
                MessagePart.CodeExecution.Failure.INCOMPLETE -> OpenAIInputStatus.INCOMPLETE
            },
        )

    private fun Item.CodeInterpreterToolCall.toMessagePart(): MessagePart.CodeExecution =
        MessagePart.CodeExecution(
            id = "execution:$id",
            code = code.orEmpty(),
            containerId = containerId,
            outputs =
            outputs.orEmpty().map { output ->
                when (output) {
                    is Item.CodeInterpreterToolCall.Output.Logs ->
                        MessagePart.CodeExecution.Output.Logs(output.logs)
                    is Item.CodeInterpreterToolCall.Output.Image ->
                        MessagePart.CodeExecution.Output.Image(output.url)
                }
            },
            failure =
            when (status) {
                OpenAIInputStatus.FAILED -> MessagePart.CodeExecution.Failure.FAILED
                OpenAIInputStatus.INCOMPLETE -> MessagePart.CodeExecution.Failure.INCOMPLETE
                else -> null
            },
            providerItemId = id,
        )

    private fun Item.CodeInterpreterToolCall.toHostedExecutionParts(): List<MessagePart.HostedExecution> {
        val executionId = "execution:$id"
        val request = MessagePart.HostedExecution.Request(
            code = code.orEmpty(),
            executionId = executionId,
            containerId = containerId,
            providerItemId = id,
        )
        val terminal = when (status) {
            OpenAIInputStatus.FAILED,
            OpenAIInputStatus.INCOMPLETE -> MessagePart.HostedExecution.Error(
                message = requireNotNull(status).name.lowercase(),
                code = status.name.lowercase(),
                executionId = executionId,
                containerId = containerId,
                providerItemId = id,
            )

            else -> MessagePart.HostedExecution.Result(
                output = outputs.orEmpty().joinToString(separator = "") { output ->
                    when (output) {
                        is Item.CodeInterpreterToolCall.Output.Logs -> output.logs
                        is Item.CodeInterpreterToolCall.Output.Image -> output.url
                    }
                },
                executionId = executionId,
                containerId = containerId,
                providerItemId = id,
            )
        }
        return listOf(request, terminal)
    }

    private fun MessagePart.CodeExecution.openAIReplayId(): String = requireNotNull(providerItemId) {
        "OpenAI code execution replay requires a provider item ID"
    }

    private fun MessagePart.HostedExecution.openAIReplayId(): String = requireNotNull(providerItemId) {
        "OpenAI hosted execution replay requires a provider item ID"
    }

    private fun List<MessagePart.ResponsePart>.canonicalOpenAICodeInterpreterReplay(): Map<String, List<Item>> =
        filter {
            it is MessagePart.CodeExecution ||
                (it is MessagePart.HostedExecution && !it.isClientManagedExecutionPresentation() && it.nativeReplay() == null)
        }
            .filterNot {
                it is MessagePart.HostedExecution.Progress && it.providerItemId == null
            }
            .groupBy { part ->
                when (part) {
                    is MessagePart.CodeExecution -> part.openAIReplayId()
                    is MessagePart.HostedExecution -> part.openAIReplayId()
                    else -> error("Only code execution parts are grouped")
                }
            }
            .mapValues { (wireId, parts) ->
                val codeExecution = parts.filterIsInstance<MessagePart.CodeExecution>().lastOrNull()
                val hostedParts = parts.filterIsInstance<MessagePart.HostedExecution>()
                val generatedFiles = hostedParts.filterIsInstance<MessagePart.HostedExecution.Result>()
                    .flatMap { it.generatedFiles }
                buildList {
                    if (codeExecution != null) {
                        add(codeExecution.toOpenAIItem())
                    } else {
                        val request = hostedParts.filterIsInstance<MessagePart.HostedExecution.Request>().lastOrNull()
                        val error = hostedParts.filterIsInstance<MessagePart.HostedExecution.Error>().lastOrNull()
                        val result = hostedParts.filterIsInstance<MessagePart.HostedExecution.Result>().lastOrNull()
                        val cumulativeOutput = hostedParts
                            .filterIsInstance<MessagePart.HostedExecution.CumulativeOutput>()
                            .lastOrNull()
                        val progress = hostedParts.filterIsInstance<MessagePart.HostedExecution.Progress>().lastOrNull()
                        val resultOutput = result?.output
                        val progressMessage = progress?.message
                        val output = when {
                            error != null -> listOf(Item.CodeInterpreterToolCall.Output.Logs(error.message))
                            resultOutput != null -> listOf(Item.CodeInterpreterToolCall.Output.Logs(resultOutput))
                            cumulativeOutput != null -> {
                                listOf(Item.CodeInterpreterToolCall.Output.Logs(cumulativeOutput.output))
                            }
                            progressMessage != null -> {
                                listOf(Item.CodeInterpreterToolCall.Output.Logs(progressMessage))
                            }
                            else -> emptyList()
                        }
                        add(
                            Item.CodeInterpreterToolCall(
                                code = request?.code,
                                containerId = requireNotNull(hostedParts.mapNotNull { it.containerId }.lastOrNull()) {
                                    "OpenAI hosted execution replay requires a provider container ID"
                                },
                                id = wireId,
                                outputs = output,
                                status = when {
                                    error != null -> OpenAIInputStatus.FAILED
                                    result != null -> OpenAIInputStatus.COMPLETED
                                    else -> OpenAIInputStatus.IN_PROGRESS
                                },
                            )
                        )
                    }
                    generatedFiles.forEach { add(it.toOpenAIItem()) }
                }
            }

    private fun MessagePart.GeneratedFile.toOpenAIItem(): Item.OutputMessage = Item.OutputMessage(
        content = listOf(
            OutputContent.Text(
                text = "",
                annotations = listOf(asCitation().toOpenAIAnnotation()),
            )
        ),
        id = providerItemId,
        status = OpenAIInputStatus.COMPLETED,
    )

    private fun MessagePart.GeneratedFile.asCitation(): MessagePart.GeneratedFileCitation =
        MessagePart.GeneratedFileCitation(
            providerFileId = providerFileId,
            containerId = containerId,
            filename = filename,
            mediaType = mediaType,
            sizeBytes = sizeBytes,
            producingExecutionId = producingExecutionId,
            providerItemId = providerItemId,
        )

    private fun MessagePart.GeneratedFileCitation.toOpenAIAnnotation(): OpenAIAnnotations = when {
        containerId != null && filename != null -> OpenAIAnnotations.ContainerFileCitation(
            containerId = requireNotNull(containerId),
            fileId = providerFileId,
            filename = requireNotNull(filename),
            startIndex = startIndex ?: 0,
            endIndex = endIndex ?: startIndex ?: 0,
        )
        filename != null -> OpenAIAnnotations.FileCitation(
            fileId = providerFileId,
            filename = requireNotNull(filename),
            index = startIndex ?: 0,
        )
        else -> OpenAIAnnotations.FilePath(fileId = providerFileId, index = startIndex ?: 0)
    }

    private fun OpenAIAnnotations.toGeneratedFileCitation(providerItemId: String?): MessagePart.GeneratedFileCitation? =
        when (this) {
            is OpenAIAnnotations.ContainerFileCitation -> MessagePart.GeneratedFileCitation(
                providerFileId = fileId,
                containerId = containerId,
                filename = filename,
                providerItemId = providerItemId,
                startIndex = startIndex,
                endIndex = endIndex,
            )
            is OpenAIAnnotations.FileCitation -> MessagePart.GeneratedFileCitation(
                providerFileId = fileId,
                filename = filename,
                providerItemId = providerItemId,
                startIndex = index,
            )
            is OpenAIAnnotations.FilePath -> MessagePart.GeneratedFileCitation(
                providerFileId = fileId,
                providerItemId = providerItemId,
                startIndex = index,
            )
            is OpenAIAnnotations.UrlCitation -> null
        }

    private fun JsonObject.toGeneratedFileCitation(providerItemId: String): MessagePart.GeneratedFileCitation? {
        fun string(name: String): String? = get(name)?.jsonPrimitive?.content
        fun integer(name: String): Int? = get(name)?.jsonPrimitive?.intOrNull
        return when (string("type")) {
            "container_file_citation" -> MessagePart.GeneratedFileCitation(
                providerFileId = string("file_id") ?: return null,
                containerId = string("container_id"),
                filename = string("filename"),
                providerItemId = providerItemId,
                startIndex = integer("start_index"),
                endIndex = integer("end_index"),
            )
            "file_citation" -> MessagePart.GeneratedFileCitation(
                providerFileId = string("file_id") ?: return null,
                filename = string("filename"),
                providerItemId = providerItemId,
                startIndex = integer("index"),
            )
            "file_path" -> MessagePart.GeneratedFileCitation(
                providerFileId = string("file_id") ?: return null,
                providerItemId = providerItemId,
                startIndex = integer("index"),
            )
            else -> null
        }
    }

    private fun LLMParams.ToolChoice.toOpenAIResponseToolChoice() = when (this) {
        LLMParams.ToolChoice.Auto -> OpenAIResponsesToolChoice.Mode("auto")
        LLMParams.ToolChoice.None -> OpenAIResponsesToolChoice.Mode("none")
        LLMParams.ToolChoice.Required -> OpenAIResponsesToolChoice.Mode("required")
        is LLMParams.ToolChoice.Named -> OpenAIResponsesToolChoice.FunctionTool(name = name)
    }

    internal fun determineParams(params: LLMParams, model: LLModel): OpenAIParams = when {
        params is OpenAIResponsesParams -> {
            settings.requireResponsesCapability()
            if (params.hostedShell != null) {
                requireHostedShellCapability(model)
                require(params.codeInterpreter == null) { "Choose either hosted shell or Code Interpreter" }
                require(params.additionalProperties?.containsKey("tools") != true) {
                    "withHostedShell cannot be combined with an explicit tools array in additionalProperties"
                }
            }
            model.requireCapability(
                LLMCapability.OpenAIEndpoint.Responses,
                message = "Must be supported to use OpenAI responses params."
            )
            params
        }

        params is OpenAIChatParams -> {
            model.requireCapability(
                LLMCapability.OpenAIEndpoint.Completions,
                message = "Must be supported to use OpenAI chat params."
            )
            params
        }

        model.usesOpenAIResponses(params) -> {
            settings.requireResponsesCapability()
            model.requireCapability(LLMCapability.OpenAIEndpoint.Responses)
            params.toOpenAIResponsesParams()
        }
        model.supports(LLMCapability.OpenAIEndpoint.Completions) -> params.toOpenAIChatParams()
        else -> throw LLMClientException(clientName, "Cannot determine proper LLM params for OpenAI model: ${model.id}")
    }

    private fun requireHostedShellCapability(model: LLModel) {
        if (settings.responsesDialect != OpenAIResponsesDialect.OpenAI) {
            throw OpenAIResponsesConfigurationException("Hosted shell requires direct OpenAI Responses")
        }
        if (ProviderCapabilityMatrix.acceptHostedShell(ProviderApi.OPENAI_RESPONSES, model.id)
                !is HostedExecutionAcceptance.NativeInline
        ) {
            throw OpenAIResponsesConfigurationException("Hosted shell is unavailable for OpenAI model ${model.id}")
        }
    }

    private fun OpenAIClientSettings.requireResponsesCapability() {
        when (val capability = responsesCapability) {
            OpenAIResponsesCapability.Supported -> Unit
            is OpenAIResponsesCapability.Unsupported -> throw OpenAIResponsesConfigurationException(capability.reason)
        }
    }

    private suspend fun recoveryPrompt(
        prompt: Prompt,
        params: OpenAIResponsesParams,
        failure: Throwable,
    ): Prompt {
        val retryPrompt = prompt.copy(params = params)
        return params.containerRecovery?.invoke(retryPrompt, failure as OpenAIContainerUnavailableException)
            ?.copy(params = params) ?: retryPrompt
    }

    private val OpenAIResponsesParams.hostedContainerId: String?
        get() = codeInterpreter?.containerId ?: hostedShell?.containerId

    private fun OpenAIResponsesParams.staleContainerRecoveryParams(
        failure: Throwable,
        providerEventSeen: Boolean,
    ): OpenAIResponsesParams? {
        if (hostedContainerId == null || !stateless || providerEventSeen) return null
        if (failure !is OpenAIContainerUnavailableException) return null
        return hostedShell?.let { withHostedShell(it.copy(containerId = null)) }
            ?: withCodeInterpreter(OpenAICodeInterpreterConfig(fileIds = requireNotNull(codeInterpreter).fileIds))
    }

    private fun OpenAIResponsesParams.containerFailure(failure: Throwable): OpenAIContainerUnavailableException? {
        val httpFailure = generateSequence(failure as Throwable?) { it.cause }
            .filterIsInstance<KoogHttpClientException>()
            .firstOrNull() ?: return null
        if ((codeInterpreter == null && hostedShell == null) || httpFailure.statusCode !in setOf(400, 404)) return null
        val reason = runCatching {
            val envelope = json.parseToJsonElement(httpFailure.errorBody ?: return null).jsonObject
            val error = envelope["error"]?.jsonObject ?: envelope
            val code = error["code"]?.jsonPrimitive?.contentOrNull?.lowercase()
            val param = error["param"]?.jsonPrimitive?.contentOrNull?.lowercase()
            val message = error["message"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            val containerParam = if (hostedShell != null) {
                param == "container_id" || param?.matches(Regex("tools\\[\\d+]\\.environment(?:\\.container_id)?")) == true
            } else {
                param == "container" || param?.matches(Regex("tools\\[\\d+]\\.container")) == true
            }
            when {
                (param == null || containerParam) && message == "container is expired." ->
                    OpenAIContainerUnavailableReason.Expired
                containerParam && code == "container_expired" -> OpenAIContainerUnavailableReason.Expired
                containerParam && code in setOf("container_not_found", "invalid_container") ->
                    OpenAIContainerUnavailableReason.Missing
                else -> null
            }
        }.getOrNull() ?: return null
        return OpenAIContainerUnavailableException(hostedContainerId, reason, failure)
    }

    private fun staleContainerRecoveryExecutionId(containerId: String): String =
        "stale-container-recovery:$containerId"

    private inline fun <T> selectExecutionStrategy(
        prompt: Prompt,
        model: LLModel,
        action: (Prompt, OpenAIParams) -> T
    ): T {
        val params = determineParams(prompt.params, model)
        if (params is OpenAIChatParams) {
            prompt.requireNoNativeShellReplay()
            require(prompt.messages.none { it is Message.System && it.metaInfo.metadata?.containsKey(RequestMetaInfo.OPENAI_CONFIGURATION_UPDATE) == true }) {
                "Configuration updates require the OpenAI Responses API"
            }
            if (model.isGpt6() && model.supports(LLMCapability.Audio)) {
                val parts = prompt.messages.flatMap { it.parts }
                require(parts.none { (it as? MessagePart.Attachment)?.source is AttachmentSource.Audio }) {
                    "${model.id} accepts audio only on Responses. Use OpenAIResponsesParams."
                }
            }
        }
        val preserveMarkers = params is OpenAIResponsesParams &&
            settings.responsesDialect != OpenAIResponsesDialect.Compatible &&
            model.supports(LLMCapability.OpenAIExplicitPromptCaching)
        return action(prompt.forOpenAIToolReplay(preserveMarkers), params)
    }
}

/** Whether OpenAI routes these parameters and this model to the Responses API. */
public fun LLModel.usesOpenAIResponses(params: LLMParams): Boolean = when (params) {
    is OpenAIResponsesParams -> true
    is OpenAIChatParams -> false
    else -> isGpt6() || (!supports(LLMCapability.OpenAIEndpoint.Completions) && supports(LLMCapability.OpenAIEndpoint.Responses))
}

private fun LLModel.isGpt6ReasoningOnly(): Boolean {
    val semanticId = if (provider == LLMProvider.Bedrock) id.removePrefix("openai.") else id
    return when (semanticId) {
        OpenAIModels.Chat.GPT6Astra.id, OpenAIModels.Chat.GPT6_1Sol.id,
        OpenAIModels.Chat.GPT6_2Astra.id, OpenAIModels.Chat.GPT6_2Sol.id,
        OpenAIModels.Chat.GPT6_3Astra.id -> true
        else -> matchesGpt6Profile(OpenAIModels.Chat.GPT6Astra) || matchesGpt6Profile(OpenAIModels.Chat.GPT6_3Astra)
    }
}

private fun LLModel.isGpt6(): Boolean = isGpt6ReasoningOnly() ||
    id == OpenAIModels.Chat.GPT6Sol.id ||
    id == OpenAIModels.Chat.GPT6Luna.id ||
    matchesGpt6Profile(OpenAIModels.Chat.GPT6Sol)

private fun LLModel.matchesGpt6Profile(profile: LLModel): Boolean =
    contextLength == profile.contextLength &&
        maxOutputTokens == profile.maxOutputTokens &&
        capabilities == profile.capabilities
