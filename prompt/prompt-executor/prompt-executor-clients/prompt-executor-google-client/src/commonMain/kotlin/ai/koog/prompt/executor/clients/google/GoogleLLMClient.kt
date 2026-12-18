package ai.koog.prompt.executor.clients.google

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.http.client.KoogHttpClient
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.clients.ConnectionTimeoutConfig
import ai.koog.prompt.executor.clients.ImageInputException
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.clients.LLMClientException
import ai.koog.prompt.executor.clients.ReasoningReplayFormat
import ai.koog.prompt.executor.clients.google.models.FunctionResponseInlineData
import ai.koog.prompt.executor.clients.google.models.GoogleCandidate
import ai.koog.prompt.executor.clients.google.models.GoogleCodeExecutionLanguage
import ai.koog.prompt.executor.clients.google.models.GoogleCodeExecutionOutcome
import ai.koog.prompt.executor.clients.google.models.GoogleCodeExecutionTool
import ai.koog.prompt.executor.clients.google.models.GoogleContent
import ai.koog.prompt.executor.clients.google.models.GoogleData
import ai.koog.prompt.executor.clients.google.models.GoogleEmbeddingBatchRequest
import ai.koog.prompt.executor.clients.google.models.GoogleEmbeddingBatchResponse
import ai.koog.prompt.executor.clients.google.models.GoogleEmbeddingRequest
import ai.koog.prompt.executor.clients.google.models.GoogleEmbeddingResponse
import ai.koog.prompt.executor.clients.google.models.GoogleFunctionCallingConfig
import ai.koog.prompt.executor.clients.google.models.GoogleFunctionCallingMode
import ai.koog.prompt.executor.clients.google.models.GoogleFunctionDeclaration
import ai.koog.prompt.executor.clients.google.models.GoogleGenerationConfig
import ai.koog.prompt.executor.clients.google.models.GoogleModelsResponse
import ai.koog.prompt.executor.clients.google.models.GooglePart
import ai.koog.prompt.executor.clients.google.models.GoogleRequest
import ai.koog.prompt.executor.clients.google.models.GoogleResponse
import ai.koog.prompt.executor.clients.google.models.GoogleThinkingLevel
import ai.koog.prompt.executor.clients.google.models.GoogleTool
import ai.koog.prompt.executor.clients.google.models.GoogleToolConfig
import ai.koog.prompt.executor.clients.google.models.GoogleUsageMetadata
import ai.koog.prompt.executor.clients.google.structure.GoogleBasicJsonSchemaGenerator
import ai.koog.prompt.executor.clients.google.structure.GoogleResponseFormat
import ai.koog.prompt.executor.clients.google.structure.GoogleStandardJsonSchemaGenerator
import ai.koog.prompt.executor.clients.modelsById
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.AttachmentSource
import ai.koog.prompt.message.LLMChoice
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.message.isClientManagedExecutionPresentation
import ai.koog.prompt.message.validateClientManagedExecutionPresentation
import ai.koog.prompt.models.ModelCatalogue
import ai.koog.prompt.models.ReasoningSupport
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.prompt.streaming.buildStreamFrameFlow
import ai.koog.prompt.streaming.requireEndFrame
import ai.koog.prompt.structure.annotations.InternalStructuredOutputApi
import ai.koog.utils.time.KoogClock
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.jvm.JvmOverloads
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Configuration settings for the Google AI client.
 *
 * @property baseUrl The base URL for the Google AI API.
 * @property timeoutConfig Timeout configuration for API requests.
 * @property fallbackThoughtSignature Default `thought_signature` used for thinking models
 */
public class GoogleClientSettings(
    public val baseUrl: String = "https://generativelanguage.googleapis.com",
    public val timeoutConfig: ConnectionTimeoutConfig = ConnectionTimeoutConfig(),
    public val defaultPath: String = "v1beta/models",
    public val generateContentMethod: String = "generateContent",
    public val streamGenerateContentMethod: String = "streamGenerateContent",
    public val embedContentMethod: String = "embedContent",
    public val batchEmbedContentsMethod: String = "batchEmbedContents",
    public val fallbackThoughtSignature: String = "context_engineering_is_the_way_to_go",
)

/**
 * Implementation of [LLMClient] for Google's Gemini API.
 *
 * This client supports both standard and streaming text generation with
 * optional tool calling capabilities.
 *
 * @param settings Custom client settings, defaults to standard API endpoint and timeouts
 * @param httpClient A preconfigured Koog HTTP client used for API calls. Must have authentication and other
 *   request defaults already embedded. To create a client with standard defaults, use the secondary
 *   constructor that accepts an API key and a [KoogHttpClient.Factory].
 * @param clock Clock instance used for tracking response metadata timestamps.
 */
public open class GoogleLLMClient @JvmOverloads constructor(
    private val settings: GoogleClientSettings = GoogleClientSettings(),
    private val httpClient: KoogHttpClient,
    private val clock: KoogClock = KoogClock.System
) : LLMClient() {

    /**
     * Secondary constructor for creating a GoogleLLMClient backed by an HTTP client factory.
     *
     * @param apiKey The API key sent in the `x-goog-api-key` request header
     * @param settings Custom client settings, defaults to standard API endpoint and timeouts
     * @param httpClientFactory Factory used to create an HTTP client for making API requests.
     * @param clock Clock instance used for tracking response metadata timestamps.
     */
    @JvmOverloads
    public constructor(
        apiKey: String,
        settings: GoogleClientSettings = GoogleClientSettings(),
        httpClientFactory: KoogHttpClient.Factory,
        clock: KoogClock = KoogClock.System
    ) : this(
        settings,
        httpClientFactory.create(
            clientName = GOOGLE_CLIENT_NAME,
            baseUrl = settings.baseUrl,
            headers = mapOf("x-goog-api-key" to apiKey),
            queryParameters = emptyMap(),
            requestTimeoutMillis = settings.timeoutConfig.requestTimeoutMillis,
            connectTimeoutMillis = settings.timeoutConfig.connectTimeoutMillis,
            socketTimeoutMillis = settings.timeoutConfig.socketTimeoutMillis,
            json = json,
        ),
        clock
    )

    @OptIn(InternalStructuredOutputApi::class)
    private companion object {
        private const val GOOGLE_CLIENT_NAME = "GoogleLLMClient"

        private val GEMINI_4_MODEL_IDS = setOf(
            GoogleModels.Gemini4Argon.id,
            GoogleModels.Gemini4Carbon.id,
            GoogleModels.Gemini4Hydrogen.id,
            GoogleModels.Gemini4Neon.id,
        )
        private val DOCUMENT_SHARED_LIMIT_MODEL_IDS = setOf(
            GoogleModels.Gemini4Carbon.id,
            GoogleModels.Gemini4Hydrogen.id,
            GoogleModels.Gemini4Neon.id,
        )
        private val FIXED_SAMPLING_MODEL_IDS = setOf(
            "gemini-3.5-flash-lite",
            "gemini-3.6-flash",
            "gemini-3.7-flash",
            "gemini-3.8-flash",
        ) + GEMINI_4_MODEL_IDS
        private val UNSUPPORTED_SAMPLING_PROPERTY_NAMES = setOf(
            "temperature",
            "candidateCount",
            "candidate_count",
            "topP",
            "top_p",
            "topK",
            "top_k",
        )

        private val logger = KotlinLogging.logger { }
        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
            explicitNulls = false
        }
    }

    override fun getBasicJsonSchemaGenerator(): GoogleBasicJsonSchemaGenerator {
        return GoogleBasicJsonSchemaGenerator
    }

    override fun getStandardJsonSchemaGenerator(): GoogleStandardJsonSchemaGenerator {
        return GoogleStandardJsonSchemaGenerator
    }

    /**
     * Provides the Large Language Model (LLM) provider associated with this client.
     *
     * @return The LLM provider, which is Google for this implementation.
     */
    override val clientName: String = GOOGLE_CLIENT_NAME

    override fun llmProvider(): LLMProvider = LLMProvider.Google

    override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant {
        logger.debug { "Executing prompt: $prompt with tools: $tools and model: $model" }
        require(model.supports(LLMCapability.Completion)) {
            "Model ${model.id} does not support chat completions"
        }
        require(
            model.supports(LLMCapability.Tools) ||
                (tools.isEmpty() && prompt.params.toGoogleParams().hostedExecution == null)
        ) {
            "Model ${model.id} does not support tools"
        }

        val response = getGoogleResponse(prompt, model, tools)
        return ReasoningReplayFormat.GEMINI.record(processGoogleResponse(response).first(), model)
    }

    override fun executeStreaming(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>
    ): Flow<StreamFrame> = buildStreamFrameFlow {
        logger.debug { "Executing streaming prompt: $prompt with model: $model" }
        require(model.supports(LLMCapability.Completion)) {
            "Model ${model.id} does not support chat completions"
        }
        require(
            model.supports(LLMCapability.Tools) ||
                (tools.isEmpty() && prompt.params.toGoogleParams().hostedExecution == null)
        ) {
            "Model ${model.id} does not support tools"
        }

        val request = createGoogleRequest(prompt, model, tools, streaming = true)

        try {
            var latestMeta: ResponseMetaInfo? = null
            var latestUsage = GoogleUsageMetadata()
            var finishReason: String? = null
            var nextPartIndex = 0
            var previousChunkParts = emptyMap<Pair<Int, Int>, GoogleStreamingPart>()
            val latestExecutionByCandidate = mutableMapOf<Int, Pair<String, String?>>()
            var executionOrdinal = 0

            suspend fun emitBufferedHostedPart(streamingPart: GoogleStreamingPart) {
                val part = streamingPart.part
                part.thoughtSignature?.let { signature ->
                    attachReasoningEncrypted(
                        encrypted = signature,
                        index = streamingPart.index,
                    )
                }
                when (part) {
                    is GooglePart.ExecutableCode -> {
                        require(part.executableCode.language == GoogleCodeExecutionLanguage.PYTHON) {
                            "Unsupported Gemini hosted execution language: ${part.executableCode.language}"
                        }
                        val executionId = part.executableCode.id
                            ?: "google-execution-${streamingPart.candidateIndex}-${executionOrdinal++}"
                        latestExecutionByCandidate[streamingPart.candidateIndex] =
                            executionId to part.executableCode.id
                        emitHostedExecutionUpdate(
                            MessagePart.HostedExecution.Request(
                                code = part.executableCode.code,
                                language = "python",
                                executionId = executionId,
                                providerItemId = part.executableCode.id,
                            ),
                            index = streamingPart.index,
                        )
                    }

                    is GooglePart.CodeExecutionResult -> {
                        val latestExecution = latestExecutionByCandidate[streamingPart.candidateIndex]
                        val providerItemId = part.codeExecutionResult.id ?: latestExecution?.second
                        val executionId = part.codeExecutionResult.id ?: latestExecution?.first
                            ?: "google-execution-${streamingPart.candidateIndex}-${executionOrdinal++}"
                        emitHostedExecutionUpdate(
                            part.codeExecutionResult.toHostedExecution(executionId, providerItemId),
                            index = streamingPart.index,
                        )
                    }

                    else -> error("Expected a buffered Gemini hosted execution part")
                }
            }

            suspend fun flushBufferedHostedParts(parts: Collection<GoogleStreamingPart>) {
                parts
                    .filter { it.part.isHostedExecutionPart() }
                    .distinctBy { it.index }
                    .sortedBy { it.index }
                    .forEach { emitBufferedHostedPart(it) }
            }

            var blockedResponse: GoogleResponse? = null
            httpClient.sse(
                path = "${settings.defaultPath}/${model.id}:${settings.streamGenerateContentMethod}",
                requestBody = request,
                requestBodyType = GoogleRequest::class,
                dataFilter = { it != "[DONE]" },
                decodeStreamingResponse = { json.decodeFromString<GoogleResponse>(it) },
                parameters = mapOf("alt" to "sse"),
                processStreamingChunk = { it }
            ).collect { response ->
                if (response.candidates.isEmpty() && response.promptFeedback?.blockReason != null) {
                    blockedResponse = response
                }
                response.usageMetadata?.let { update ->
                    val countsChanged =
                        (update.promptTokenCount != null && update.promptTokenCount != latestUsage.promptTokenCount) ||
                            (update.candidatesTokenCount != null && update.candidatesTokenCount != latestUsage.candidatesTokenCount) ||
                            (update.thoughtsTokenCount != null && update.thoughtsTokenCount != latestUsage.thoughtsTokenCount) ||
                            (update.toolUsePromptTokenCount != null && update.toolUsePromptTokenCount != latestUsage.toolUsePromptTokenCount)
                    latestUsage = GoogleUsageMetadata(
                        promptTokenCount = update.promptTokenCount ?: latestUsage.promptTokenCount,
                        candidatesTokenCount = update.candidatesTokenCount ?: latestUsage.candidatesTokenCount,
                        thoughtsTokenCount = update.thoughtsTokenCount ?: latestUsage.thoughtsTokenCount,
                        cachedContentTokenCount = update.cachedContentTokenCount ?: latestUsage.cachedContentTokenCount,
                        toolUsePromptTokenCount = update.toolUsePromptTokenCount ?: latestUsage.toolUsePromptTokenCount,
                        totalTokenCount = update.totalTokenCount ?: latestUsage.totalTokenCount.takeUnless { countsChanged },
                    )
                    latestMeta = latestUsage.toMetaInfo()
                }
                response.candidates.firstOrNull()?.let { candidate ->
                    candidate.content?.parts?.let { parts ->
                        val candidateIndex = candidate.index ?: 0
                        val incomingParts = parts.mapIndexed { localIndex, part ->
                            (candidateIndex to localIndex) to part
                        }.toMap()
                        flushBufferedHostedParts(
                            previousChunkParts
                                .filter { (key, previous) ->
                                    val incoming = incomingParts[key]
                                    incoming == null || !previous.part.canContinueStreamingWith(incoming)
                                }
                                .values
                        )
                        val currentChunkParts = mutableMapOf<Pair<Int, Int>, GoogleStreamingPart>()
                        parts.forEachIndexed { localIndex, part ->
                            val key = candidateIndex to localIndex
                            val previous = previousChunkParts[key]
                            val index =
                                if (previous != null && previous.part.canContinueStreamingWith(part)) {
                                    previous.index
                                } else {
                                    nextPartIndex++
                                }
                            val accumulatedPart = if (previous != null &&
                                previous.part.canContinueStreamingWith(part) &&
                                part.isHostedExecutionPart()
                            ) {
                                previous.part.mergeStreamingPart(part)
                            } else {
                                part
                            }
                            currentChunkParts[key] = GoogleStreamingPart(accumulatedPart, index, candidateIndex)
                            val precedingHostedParts = currentChunkParts.filterValues { buffered ->
                                buffered.part.isHostedExecutionPart() && buffered.index < index
                            }
                            flushBufferedHostedParts(precedingHostedParts.values)
                            precedingHostedParts.keys.forEach(currentChunkParts::remove)
                            when (accumulatedPart) {
                                is GooglePart.ExecutableCode, is GooglePart.CodeExecutionResult -> Unit

                                is GooglePart.Text -> {
                                    if (accumulatedPart.thought == true) {
                                        emitReasoningDelta(
                                            id = accumulatedPart.thoughtSignature,
                                            text = accumulatedPart.text,
                                            index = index,
                                        )
                                        accumulatedPart.thoughtSignature?.let { signature ->
                                            attachReasoningEncrypted(
                                                encrypted = signature,
                                                id = signature,
                                                index = index,
                                            )
                                        }
                                    } else {
                                        emitTextDelta(accumulatedPart.text, index)
                                    }
                                }

                                is GooglePart.FunctionCall -> {
                                    accumulatedPart.thoughtSignature?.let { signature ->
                                        attachReasoningEncrypted(signature, index = index)
                                    }
                                    emitToolCallDelta(
                                        id = accumulatedPart.functionCall.id,
                                        name = accumulatedPart.functionCall.name,
                                        args = accumulatedPart.functionCall.args?.toString() ?: "{}",
                                        index = index,
                                    )
                                }

                                else -> Unit
                            }
                        }
                        previousChunkParts = currentChunkParts
                    }
                    candidate.finishReason?.let {
                        finishReason = it
                        flushBufferedHostedParts(previousChunkParts.values)
                        previousChunkParts = previousChunkParts.filterValues {
                            !it.part.isHostedExecutionPart()
                        }
                    }
                }
            }
            // Raise provider errors after collection so HTTP transports preserve the block reason.
            blockedResponse?.let { throw noCandidatesException(it) }
            flushBufferedHostedParts(previousChunkParts.values)
            finishReason?.let { emitEnd(it, latestMeta) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw requestException(e, request)
        }
    }.requireEndFrame().let { ReasoningReplayFormat.GEMINI.record(it, model) }

    private data class GoogleStreamingPart(
        val part: GooglePart,
        val index: Int,
        val candidateIndex: Int,
    )

    private fun GooglePart.canContinueStreamingWith(next: GooglePart): Boolean =
        when {
            this is GooglePart.Text && next is GooglePart.Text ->
                (thought == true) == (next.thought == true) &&
                    (thoughtSignature == null || next.thoughtSignature == null || thoughtSignature == next.thoughtSignature)
            this is GooglePart.FunctionCall && next is GooglePart.FunctionCall ->
                functionCall.id != null && functionCall.id == next.functionCall.id
            this is GooglePart.ExecutableCode && next is GooglePart.ExecutableCode ->
                executableCode.language == next.executableCode.language &&
                    idsCanContinue(executableCode.id, next.executableCode.id)
            this is GooglePart.CodeExecutionResult && next is GooglePart.CodeExecutionResult ->
                codeExecutionResult.outcome == next.codeExecutionResult.outcome &&
                    idsCanContinue(codeExecutionResult.id, next.codeExecutionResult.id)
            else -> false
        }

    private fun GooglePart.isHostedExecutionPart(): Boolean =
        this is GooglePart.ExecutableCode || this is GooglePart.CodeExecutionResult

    private fun GooglePart.mergeStreamingPart(next: GooglePart): GooglePart = when {
        this is GooglePart.ExecutableCode && next is GooglePart.ExecutableCode -> GooglePart.ExecutableCode(
            executableCode = GoogleData.ExecutableCode(
                id = next.executableCode.id ?: executableCode.id,
                language = executableCode.language,
                code = mergeStreamingFragment(executableCode.code, next.executableCode.code).orEmpty(),
            ),
            thought = next.thought ?: thought,
            thoughtSignature = mergeStreamingFragment(thoughtSignature, next.thoughtSignature),
        )

        this is GooglePart.CodeExecutionResult && next is GooglePart.CodeExecutionResult ->
            GooglePart.CodeExecutionResult(
                codeExecutionResult = GoogleData.CodeExecutionResult(
                    id = next.codeExecutionResult.id ?: codeExecutionResult.id,
                    outcome = next.codeExecutionResult.outcome,
                    output = mergeStreamingFragment(
                        codeExecutionResult.output,
                        next.codeExecutionResult.output,
                    ).orEmpty(),
                ),
                thought = next.thought ?: thought,
                thoughtSignature = mergeStreamingFragment(thoughtSignature, next.thoughtSignature),
            )

        else -> next
    }

    private fun idsCanContinue(previous: String?, next: String?): Boolean =
        previous == null || next == null || previous == next

    private fun mergeStreamingFragment(previous: String?, next: String?): String? = when {
        previous == null -> next
        next == null || next == previous || previous.startsWith(next) -> previous
        next.startsWith(previous) -> next
        else -> previous + next
    }

    override suspend fun executeMultipleChoices(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>
    ): LLMChoice {
        logger.debug { "Executing prompt with multiple choices: $prompt with tools: $tools and model: $model" }
        require(model.supports(LLMCapability.Completion)) {
            "Model ${model.id} does not support chat completions"
        }
        require(
            model.supports(LLMCapability.Tools) ||
                (tools.isEmpty() && prompt.params.toGoogleParams().hostedExecution == null)
        ) {
            "Model ${model.id} does not support tools"
        }
        require(model.supports(LLMCapability.MultipleChoices)) {
            "Model ${model.id} does not support multiple choices"
        }

        return processGoogleResponse(getGoogleResponse(prompt, model, tools)).map { ReasoningReplayFormat.GEMINI.record(it, model) }
    }

    /**
     * Gets a response from the Google AI API.
     *
     * @param prompt The prompt to execute
     * @param model The model to use
     * @param tools The tools to include in the request
     * @return The raw response from the Google AI API
     */
    private suspend fun getGoogleResponse(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): GoogleResponse {
        val request = createGoogleRequest(prompt, model, tools)

        try {
            httpClient.post(
                path = "${settings.defaultPath}/${model.id}:${settings.generateContentMethod}",
                requestBody = request,
                requestBodyType = GoogleRequest::class,
                responseType = GoogleResponse::class,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw requestException(e, request)
        }.let { response ->

            // https://discuss.ai.google.dev/t/gemini-2-5-pro-with-empty-response-text/81175/219
            if (response.candidates.isNotEmpty() && response.candidates.all { it.content?.parts?.isEmpty() == true }) {
                logger.warn { "Content `parts` field is missing in the response from GoogleAI API: $response" }
            }

            return response
        }
    }

    private fun List<GoogleContent>.countFiles(matches: (String) -> Boolean): Int = sumOf { content ->
        content.parts.orEmpty().sumOf { part ->
            when (part) {
                is GooglePart.InlineData -> if (matches(part.inlineData.mimeType)) 1 else 0
                is GooglePart.FileData -> if (matches(part.fileData.mimeType)) 1 else 0
                is GooglePart.FunctionResponse -> part.functionResponse.parts.orEmpty().count { matches(it.inlineData.mimeType) }
                else -> 0
            }
        }
    }

    private fun requestException(error: Exception, request: GoogleRequest): Exception {
        if (error is ai.koog.http.client.KoogHttpClientException &&
            (error.statusCode == 413 || error.statusCode == 400 && error.errorBody.orEmpty().contains("request payload size exceeds the limit", ignoreCase = true)) &&
            request.contents.countFiles { it.startsWith("image/") } > 0
        ) {
            return ImageInputException("The request containing these images exceeds the size this Gemini endpoint accepts.")
        }
        return LLMClientException(clientName, error.message, error)
    }

    /**
     * Creates a GoogleAI API request from a prompt.
     *
     * @param prompt The prompt to convert
     * @param model The model to use
     * @param tools Tools to include in the request
     * @return A formatted GoogleAI request
     */
    internal fun createGoogleRequest(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>,
        streaming: Boolean = false,
    ): GoogleRequest {
        prompt.validateClientManagedExecutionPresentation()
        val systemMessageParts = mutableListOf<GooglePart.Text>()
        val contents = mutableListOf<GoogleContent>()
        val googleParams = prompt.params.toGoogleParams()

        for (message in prompt.messages) {
            when (message) {
                is Message.System -> {
                    message.parts.forEach { part ->
                        systemMessageParts.add(GooglePart.Text(part.text))
                    }
                }

                is Message.User -> {
                    contents.add(message.toGoogleContent(model))
                }

                is Message.Assistant -> {
                    ReasoningReplayFormat.GEMINI.requestView(message, model)?.let { contents.add(it.toGoogleContent(model)) }
                }
            }
        }

        require(model.id !in FIXED_SAMPLING_MODEL_IDS || contents.lastOrNull()?.role != "model") {
            "Model ${model.id} does not accept a GenerateContent request whose final content role is model"
        }

        val isGemini4 = model.id in GEMINI_4_MODEL_IDS
        val profile = if (isGemini4 || model.id == GoogleModels.Gemini3_8Flash.id) {
            checkNotNull(ModelCatalogue.find(model.id))
        } else {
            null
        }
        if (settings.defaultPath.trimEnd('/').endsWith("/publishers/google/models") &&
            profile != null
        ) {
            // Vertex counts Office, OpenDocument and PDF inputs against the image limit on Carbon, Hydrogen and Neon.
            val sharesDocumentLimit = model.id in DOCUMENT_SHARED_LIMIT_MODEL_IDS
            val count = contents.countFiles { mime ->
                mime.startsWith("image/") || sharesDocumentLimit && mime.startsWith("application/")
            }
            if (count > 3_000) {
                val inputs = if (sharesDocumentLimit) "images and documents combined" else "images"
                throw ImageInputException("Gemini on Vertex accepts up to 3,000 $inputs per request. This request contains $count.")
            }
            if (sharesDocumentLimit) {
                val totalFiles = contents.countFiles { true }
                require(totalFiles <= 6_500) {
                    "Gemini on Vertex accepts up to 6,500 files per request. This request contains $totalFiles."
                }
            }
        }

        val customGoogleTool = tools
            .map { tool ->
                val properties = (tool.requiredParameters + tool.optionalParameters)
                    .associate { it.name to buildGoogleParamType(it) }
                GoogleFunctionDeclaration(
                    name = tool.name,
                    description = tool.description,
                    parameters = buildJsonObject {
                        put("type", "object")
                        put("properties", JsonObject(properties))
                        putJsonArray("required") {
                            addAll(tool.requiredParameters.map { JsonPrimitive(it.name) })
                        }
                    }
                )
            }
            .takeIf { it.isNotEmpty() }
            ?.let { declarations -> GoogleTool(functionDeclarations = declarations) }

        val hostedExecutionDecision = hostedExecutionDecision(googleParams, tools.isNotEmpty())
        val googleTools = buildList {
            customGoogleTool?.let(::add)
            if (hostedExecutionDecision is GoogleHostedExecutionDecision.Included) {
                add(GoogleTool(codeExecution = GoogleCodeExecutionTool()))
            }
        }.ifEmpty { null }

        val googleSystemInstruction = systemMessageParts
            .takeIf { it.isNotEmpty() }
            ?.let { GoogleContent(parts = it) }

        val responseFormat: GoogleResponseFormat? = googleParams.schema?.let { schema ->
            require(model.supports(schema.capability)) {
                "Model ${model.id} does not support structured output schema ${schema.name}"
            }

            @Suppress("REDUNDANT_ELSE_IN_WHEN") // if more formats are added later
            when (schema) {
                is LLMParams.Schema.JSON.Basic -> GoogleResponseFormat(
                    responseMimeType = "application/json",
                    responseSchema = schema.schema,
                )

                is LLMParams.Schema.JSON.Standard -> GoogleResponseFormat(
                    responseMimeType = "application/json",
                    responseJsonSchema = schema.schema,
                )

                else -> throw IllegalArgumentException("Unsupported schema type: $schema")
            }
        }

        val rawThinkingConfigs = listOfNotNull(
            googleParams.additionalProperties?.get("thinkingConfig"),
            googleParams.additionalProperties?.get("thinking_config"),
        )
        if (profile == null) {
            val requestsXhigh = googleParams.thinkingConfig?.thinkingLevel == GoogleThinkingLevel.XHIGH ||
                rawThinkingConfigs.any { config ->
                    val fields = config as? JsonObject
                    listOf(fields?.get("thinkingLevel"), fields?.get("thinking_level")).any {
                        (it as? JsonPrimitive)?.content.equals("xhigh", ignoreCase = true)
                    }
                }
            require(
                !requestsXhigh ||
                    (ModelCatalogue.find(model.id)?.reasoning as? ReasoningSupport.Supported)
                        ?.efforts?.containsKey("xhigh") == true
            ) { "Model ${model.id} does not support xhigh thinking." }
        }
        if (profile != null) {
            val allowedLevels = (profile.reasoning as ReasoningSupport.Supported).efforts.keys
            require(googleParams.thinkingConfig?.thinkingBudget == null) {
                "Model ${model.id} requires thinkingLevel instead of thinkingBudget."
            }
            googleParams.thinkingConfig?.thinkingLevel?.let { level ->
                require(level.name.lowercase() in allowedLevels) {
                    "Model ${model.id} supports thinking levels ${allowedLevels.joinToString()}."
                }
            }
            rawThinkingConfigs.forEach { rawThinking ->
                val thinking = rawThinking.jsonObject
                require(
                    "thinkingBudget" !in thinking &&
                        "thinking_budget" !in thinking &&
                        listOfNotNull(thinking["thinkingLevel"], thinking["thinking_level"]).all {
                            it.jsonPrimitive.content.lowercase() in allowedLevels
                        }
                ) {
                    "Model ${model.id} requires one of ${allowedLevels.joinToString()} without a manual thinking budget."
                }
            }
        }
        val maxOutputTokens = if (isGemini4) {
            val unaryLimit = checkNotNull(profile).maxOutputTokens.toInt()
            val limit = if (streaming) profile.forStreaming().maxOutputTokens.toInt() else unaryLimit
            require(
                googleParams.additionalProperties.orEmpty().keys.none {
                    it in setOf("cachedContent", "cached_content", "maxOutputTokens", "max_output_tokens")
                }
            ) {
                "Model ${model.id} does not support explicit caching; set the output limit using maxTokens."
            }
            (googleParams.maxTokens ?: unaryLimit).also {
                require(it in 1..limit) {
                    "Model ${model.id} supports 1..$limit output tokens for this request; long decodes are unsupported."
                }
            }
        } else {
            googleParams.maxTokens
        }
        val supportsCustomSampling = model.id !in FIXED_SAMPLING_MODEL_IDS
        val generationConfig = GoogleGenerationConfig(
            responseMimeType = responseFormat?.responseMimeType,
            responseSchema = responseFormat?.responseSchema,
            responseJsonSchema = responseFormat?.responseJsonSchema,
            maxOutputTokens = maxOutputTokens,
            temperature = if (model.supports(LLMCapability.Temperature)) googleParams.temperature else null,
            candidateCount = if (model.supports(LLMCapability.MultipleChoices)) googleParams.numberOfChoices else null,
            topP = googleParams.topP.takeIf { supportsCustomSampling },
            topK = googleParams.topK.takeIf { supportsCustomSampling },
            thinkingConfig = googleParams.thinkingConfig,
            additionalProperties = googleParams.additionalProperties
                ?.filterKeys { supportsCustomSampling || it !in UNSUPPORTED_SAMPLING_PROPERTY_NAMES }
                ?.filterKeys {
                    !isGemini4 ||
                        it !in setOf(
                            "frequencyPenalty",
                            "frequency_penalty",
                            "presencePenalty",
                            "presence_penalty"
                        )
                }
                ?.takeIf { it.isNotEmpty() }
        )

        val functionCallingConfig = when (val toolChoice = googleParams.toolChoice) {
            LLMParams.ToolChoice.Auto -> GoogleFunctionCallingConfig(GoogleFunctionCallingMode.AUTO)

            LLMParams.ToolChoice.None -> GoogleFunctionCallingConfig(GoogleFunctionCallingMode.NONE)

            LLMParams.ToolChoice.Required -> GoogleFunctionCallingConfig(GoogleFunctionCallingMode.ANY)

            is LLMParams.ToolChoice.Named -> {
                GoogleFunctionCallingConfig(
                    GoogleFunctionCallingMode.ANY,
                    allowedFunctionNames = listOf(toolChoice.name)
                )
            }

            null -> null
        }

        return GoogleRequest(
            contents = contents,
            systemInstruction = googleSystemInstruction,
            tools = googleTools,
            generationConfig = generationConfig,
            toolConfig = GoogleToolConfig(functionCallingConfig),
        )
    }

    /**
     * Resolves a hosted execution request against the configured custom-tool combination support.
     *
     * The returned decision is deterministic and is the same decision used by [createGoogleRequest].
     */
    public fun hostedExecutionDecision(
        params: LLMParams,
        hasCustomTools: Boolean,
    ): GoogleHostedExecutionDecision {
        val config = params.toGoogleParams().hostedExecution
            ?: return GoogleHostedExecutionDecision.NotRequested
        return if (hasCustomTools &&
            config.toolCombination == GoogleHostedExecutionToolCombination.CUSTOM_TOOLS_TAKE_PRECEDENCE
        ) {
            GoogleHostedExecutionDecision.CustomToolsTakePrecedence
        } else {
            GoogleHostedExecutionDecision.Included(combinedWithCustomTools = hasCustomTools)
        }
    }

    private fun Message.Assistant.toGoogleContent(model: LLModel): GoogleContent {
        var lastSignature: String? = null

        return GoogleContent(
            role = "model",
            parts = buildList {
                parts.forEach { part ->
                    when (part) {
                        is MessagePart.Reasoning -> {
                            if (part.content.isEmpty()) {
                                // If the reasoning message is empty, it only contains the signature for the next message.
                                // Saving the signature for the next message and do not adding reasoning part.
                                lastSignature = part.encrypted
                            } else {
                                // If the reasoning message is not empty, it contains the actual reasoning content.
                                // TODO replace exception with if
                                add(
                                    GooglePart.Text(
                                        text = part.content.singleOrNull()
                                            // TODO: Improve exception messages
                                            ?: throw IllegalArgumentException("Only single content is required for reasoning messages"),
                                        thought = true,
                                        thoughtSignature = part.encrypted
                                    )
                                )
                            }
                        }

                        is MessagePart.Text -> {
                            add(GooglePart.Text(part.text, thoughtSignature = lastSignature))
                            lastSignature = null
                        }

                        is MessagePart.Attachment -> {
                            // TODO: implement attachments in assistant messages
                            throw IllegalArgumentException("No attachments are supported in assistant messages")
                        }

                        is MessagePart.CodeExecution -> {
                            require(part.outputs.all { it is MessagePart.CodeExecution.Output.Logs }) {
                                "Gemini hosted execution replay supports textual outputs only"
                            }
                            val providerItemId = part.providerItemId
                            add(
                                GooglePart.ExecutableCode(
                                    executableCode = GoogleData.ExecutableCode(
                                        id = providerItemId,
                                        language = GoogleCodeExecutionLanguage.PYTHON,
                                        code = part.code,
                                    ),
                                    thoughtSignature = lastSignature,
                                )
                            )
                            lastSignature = null
                            add(
                                GooglePart.CodeExecutionResult(
                                    codeExecutionResult = GoogleData.CodeExecutionResult(
                                        id = providerItemId,
                                        outcome = part.failure.toGoogleOutcome(),
                                        output = part.outputs
                                            .filterIsInstance<MessagePart.CodeExecution.Output.Logs>()
                                            .joinToString(separator = "") { it.logs },
                                    )
                                )
                            )
                        }

                        is MessagePart.HostedExecution -> {
                            if (!part.isClientManagedExecutionPresentation()) {
                                add(part.toGooglePart(lastSignature))
                                lastSignature = null
                            }
                        }

                        is MessagePart.GeneratedFile -> {
                            if (!part.isClientManagedExecutionPresentation()) {
                                throw IllegalArgumentException(
                                    "Gemini hosted execution cannot replay generated-file metadata"
                                )
                            }
                        }

                        is MessagePart.Tool.Call -> {
                            // Use signature from preceding Reasoning message
                            val signature = lastSignature
                            lastSignature = null // Consume: only first call gets the signature

                            // For thinking models (e.g., Gemini 3), thought_signature is required for all function calls.
                            // If no signature is available from a Reasoning message, use the official workaround dummy signature.
                            // See: https://ai.google.dev/gemini-api/docs/thought-signatures
                            val effectiveSignature = signature ?: if (model.supports(LLMCapability.Thinking)) {
                                settings.fallbackThoughtSignature
                            } else {
                                null
                            }

                            add(
                                GooglePart.FunctionCall(
                                    functionCall = GoogleData.FunctionCall(
                                        id = part.id,
                                        name = part.tool,
                                        args = part.argsJson
                                    ),
                                    thoughtSignature = effectiveSignature
                                )
                            )
                        }
                    }
                }
            }
        )
    }

    private fun MessagePart.HostedExecution.toGooglePart(thoughtSignature: String?): GooglePart = when (this) {
        is MessagePart.HostedExecution.Request -> {
            require(language.equals("python", ignoreCase = true)) {
                "Gemini hosted execution supports Python only"
            }
            GooglePart.ExecutableCode(
                executableCode = GoogleData.ExecutableCode(
                    id = providerItemId,
                    language = GoogleCodeExecutionLanguage.PYTHON,
                    code = code,
                ),
                thoughtSignature = thoughtSignature,
            )
        }

        is MessagePart.HostedExecution.CumulativeOutput -> GooglePart.CodeExecutionResult(
            codeExecutionResult = GoogleData.CodeExecutionResult(
                id = providerItemId,
                outcome = GoogleCodeExecutionOutcome.OUTCOME_OK,
                output = output,
            ),
            thoughtSignature = thoughtSignature,
        )

        is MessagePart.HostedExecution.Result -> {
            require(generatedFiles.isEmpty()) {
                "Gemini hosted execution cannot replay generated-file metadata"
            }
            GooglePart.CodeExecutionResult(
                codeExecutionResult = GoogleData.CodeExecutionResult(
                    id = providerItemId,
                    outcome = if (exitCode == null || exitCode == 0) {
                        GoogleCodeExecutionOutcome.OUTCOME_OK
                    } else {
                        GoogleCodeExecutionOutcome.OUTCOME_FAILED
                    },
                    output = output.orEmpty(),
                ),
                thoughtSignature = thoughtSignature,
            )
        }

        is MessagePart.HostedExecution.Error -> GooglePart.CodeExecutionResult(
            codeExecutionResult = GoogleData.CodeExecutionResult(
                id = providerItemId,
                outcome = when (code) {
                    GoogleCodeExecutionOutcome.OUTCOME_DEADLINE_EXCEEDED.name ->
                        GoogleCodeExecutionOutcome.OUTCOME_DEADLINE_EXCEEDED
                    else -> GoogleCodeExecutionOutcome.OUTCOME_FAILED
                },
                output = message,
            ),
            thoughtSignature = thoughtSignature,
        )

        is MessagePart.HostedExecution.Progress -> throw IllegalArgumentException(
            "Gemini hosted execution cannot replay a progress-only item"
        )
    }

    private fun MessagePart.CodeExecution.Failure?.toGoogleOutcome(): GoogleCodeExecutionOutcome = when (this) {
        null -> GoogleCodeExecutionOutcome.OUTCOME_OK
        MessagePart.CodeExecution.Failure.FAILED -> GoogleCodeExecutionOutcome.OUTCOME_FAILED
        MessagePart.CodeExecution.Failure.INCOMPLETE -> GoogleCodeExecutionOutcome.OUTCOME_DEADLINE_EXCEEDED
    }

    private fun Message.User.toGoogleContent(model: LLModel): GoogleContent {
        return GoogleContent(
            role = "user",
            parts = buildList {
                parts.forEach { part ->
                    when (part) {
                        is MessagePart.Text -> {
                            add(GooglePart.Text(part.text))
                        }

                        is MessagePart.Attachment -> {
                            when (val source = part.source) {
                                is AttachmentSource.Image -> {
                                    require(model.supports(LLMCapability.Vision.Image)) {
                                        "Model ${model.id} does not support images"
                                    }

                                    val blob: GoogleData.Blob = when (val content = source.content) {
                                        is AttachmentContent.Binary -> GoogleData.Blob(
                                            source.mimeType,
                                            content.asBytes()
                                        )

                                        else -> throw IllegalArgumentException(
                                            "Unsupported image attachment content: ${content::class}"
                                        )
                                    }

                                    add(GooglePart.InlineData(blob))
                                }

                                is AttachmentSource.Audio -> {
                                    require(model.supports(LLMCapability.Audio)) {
                                        "Model ${model.id} does not support audio"
                                    }

                                    val blob: GoogleData.Blob = when (val content = source.content) {
                                        is AttachmentContent.Binary -> GoogleData.Blob(
                                            source.mimeType,
                                            content.asBytes()
                                        )

                                        else -> throw IllegalArgumentException(
                                            "Unsupported audio attachment content: ${content::class}"
                                        )
                                    }

                                    add(GooglePart.InlineData(blob))
                                }

                                is AttachmentSource.File -> {
                                    require(model.supports(LLMCapability.Document)) {
                                        "Model ${model.id} does not support documents"
                                    }

                                    val blob: GoogleData.Blob = when (val content = source.content) {
                                        is AttachmentContent.Binary -> GoogleData.Blob(
                                            source.mimeType,
                                            content.asBytes()
                                        )

                                        else -> throw IllegalArgumentException(
                                            "Unsupported file attachment content: ${content::class}"
                                        )
                                    }

                                    add(GooglePart.InlineData(blob))
                                }

                                is AttachmentSource.Video -> {
                                    require(model.supports(LLMCapability.Vision.Video)) {
                                        "Model ${model.id} does not support video"
                                    }

                                    val blob: GoogleData.Blob = when (val content = source.content) {
                                        is AttachmentContent.Binary -> GoogleData.Blob(
                                            source.mimeType,
                                            content.asBytes()
                                        )

                                        else -> throw IllegalArgumentException(
                                            "Unsupported video attachment content: ${content::class}"
                                        )
                                    }

                                    add(GooglePart.InlineData(blob))
                                }
                            }
                        }

                        is MessagePart.Tool.Result -> {
                            val text = part.parts.filterIsInstance<MessagePart.Text>()
                            val response = buildJsonObject {
                                if (part.isError || text.isNotEmpty()) {
                                    put(if (part.isError) "error" else "result", text.joinToString("\n") { it.text })
                                }
                            }
                            val inlineParts = part.parts.filterIsInstance<MessagePart.Attachment>().mapNotNull { attachment ->
                                when (val content = attachment.source.content) {
                                    is AttachmentContent.Binary ->
                                        FunctionResponseInlineData(GoogleData.Blob(attachment.source.mimeType, content.asBytes()))
                                    else -> {
                                        logger.warn { "Unsupported attachment content type in tool result for Google: ${content::class}, skipping" }
                                        null
                                    }
                                }
                            }
                            add(
                                GooglePart.FunctionResponse(
                                    functionResponse = GoogleData.FunctionResponse(
                                        id = part.id,
                                        name = part.tool,
                                        response = response,
                                        parts = inlineParts.ifEmpty { null },
                                    )
                                )
                            )
                        }
                    }
                }
            }
        )
    }

    /**
     * Builds a parameter type definition for Google tools.
     *
     * @param param The tool parameter descriptor
     * @return A JSON element representing the parameter type
     */
    private fun buildGoogleParamType(param: ToolParameterDescriptor): JsonObject = buildJsonObject {
        put("description", JsonPrimitive(param.description))

        fun JsonObjectBuilder.putType(type: ToolParameterType) {
            when (type) {
                ToolParameterType.Boolean -> put("type", "boolean")

                ToolParameterType.Float -> put("type", "number")

                ToolParameterType.Integer -> put("type", "integer")

                ToolParameterType.String -> put("type", "string")

                ToolParameterType.Null -> put("type", "null")

                is ToolParameterType.Enum -> {
                    put("type", "string")
                    putJsonArray("enum") { type.entries.forEach { add(it) } }
                }

                is ToolParameterType.List -> {
                    put("type", "array")
                    put("items", buildJsonObject { putType(type.itemsType) })
                }

                is ToolParameterType.AnyOf -> {
                    put(
                        "anyOf",
                        buildJsonArray {
                            addAll(
                                type.types.map { parameterType ->
                                    buildGoogleParamType(parameterType)
                                }
                            )
                        }
                    )
                }

                is ToolParameterType.Object -> {
                    put("type", "object")
                    put(
                        "properties",
                        buildJsonObject {
                            type.properties.forEach { property ->
                                put(
                                    property.name,
                                    buildJsonObject {
                                        putType(property.type)
                                        put("description", property.description)
                                    }
                                )
                            }
                        }
                    )
                }
            }
        }

        putType(param.type)
    }

    /**
     * Processes a single Google AI API candidate into internal message format.
     *
     * @param candidate The candidate from the Google AI API response
     * @param metaInfo The metadata for the response
     * @return A list of response messages
     */
    @OptIn(ExperimentalUuidApi::class)
    internal fun processGoogleCandidate(
        candidate: GoogleCandidate,
        metaInfo: ResponseMetaInfo
    ): Message.Assistant {
        var executionOrdinal = 0
        var latestExecutionId: String? = null
        var latestProviderItemId: String? = null
        val parts = buildList {
            candidate.content?.parts.orEmpty().forEach { part ->
                val signature = part.thoughtSignature
                val isThought = part.thought == true
                if (signature != null && !isThought) {
                    // If the part has signature but is not a thought,
                    // adding a Reasoning part with signature and empty reasoining content.
                    add(MessagePart.Reasoning(content = listOf(), encrypted = signature))
                }

                when (part) {
                    is GooglePart.Text -> {
                        if (isThought) {
                            // If the part is a thought, adding a Reasoning part with signature and reasoning content.
                            add(
                                MessagePart.Reasoning(
                                    content = part.text,
                                    encrypted = signature,
                                )
                            )
                        } else {
                            add(
                                MessagePart.Text(
                                    text = part.text,
                                )
                            )
                        }
                    }

                    is GooglePart.FunctionCall -> {
                        add(
                            MessagePart.Tool.Call(
                                id = Uuid.random().toString(),
                                tool = part.functionCall.name,
                                args = part.functionCall.args ?: JsonObject(emptyMap())
                            )
                        )
                    }

                    is GooglePart.ExecutableCode -> {
                        val executable = part.executableCode
                        require(executable.language == GoogleCodeExecutionLanguage.PYTHON) {
                            "Unsupported Gemini hosted execution language: ${executable.language}"
                        }
                        val executionId = executable.id
                            ?: "google-execution-${candidate.index ?: 0}-${executionOrdinal++}"
                        latestExecutionId = executionId
                        latestProviderItemId = executable.id
                        add(
                            MessagePart.HostedExecution.Request(
                                code = executable.code,
                                language = "python",
                                executionId = executionId,
                                providerItemId = executable.id,
                            )
                        )
                    }

                    is GooglePart.CodeExecutionResult -> {
                        val result = part.codeExecutionResult
                        val providerItemId = result.id ?: latestProviderItemId
                        val executionId = result.id ?: latestExecutionId
                            ?: "google-execution-${candidate.index ?: 0}-${executionOrdinal++}"
                        add(result.toHostedExecution(executionId, providerItemId))
                    }

                    is GooglePart.InlineData -> {
                        val inlineData = part.inlineData
                        val source = when (val mimeType = inlineData.mimeType) {
                            "image/png", "image/jpeg", "image/webp" -> AttachmentSource.Image(
                                content = AttachmentContent.Binary.Bytes(inlineData.data),
                                format = mimeType.substringAfter("image/"),
                                mimeType = mimeType,
                            )

                            else -> AttachmentSource.File(
                                content = AttachmentContent.Binary.Bytes(inlineData.data),
                                mimeType = mimeType,
                                format = mimeType.substringAfterLast('.'),
                            )
                        }
                        add(
                            MessagePart.Attachment(
                                source = source,
                            )
                        )
                    }

                    else -> throw LLMClientException(clientName, "Not supported part type: $part")
                }
            }
        }

        return Message.Assistant(
            parts = parts,
            finishReason = candidate.finishReason?.let { candidate.finishReason },
            metaInfo = metaInfo
        )
    }

    private fun GoogleData.CodeExecutionResult.toHostedExecution(
        executionId: String,
        providerItemId: String?,
    ): MessagePart.HostedExecution = when (outcome) {
        GoogleCodeExecutionOutcome.OUTCOME_OK -> MessagePart.HostedExecution.Result(
            output = output,
            exitCode = 0,
            executionId = executionId,
            providerItemId = providerItemId,
        )

        GoogleCodeExecutionOutcome.OUTCOME_FAILED -> MessagePart.HostedExecution.Error(
            message = output,
            code = outcome.name,
            executionId = executionId,
            providerItemId = providerItemId,
        )

        GoogleCodeExecutionOutcome.OUTCOME_DEADLINE_EXCEEDED -> MessagePart.HostedExecution.Error(
            message = output,
            code = outcome.name,
            executionId = executionId,
            providerItemId = providerItemId,
        )

        GoogleCodeExecutionOutcome.OUTCOME_UNSPECIFIED -> throw IllegalArgumentException(
            "Gemini returned an unspecified hosted execution outcome"
        )
    }

    private fun GoogleUsageMetadata.toMetaInfo(): ResponseMetaInfo {
        // Vertex counts tool results fed back to the model as additional input.
        val input = promptTokenCount?.let { it + (toolUsePromptTokenCount ?: 0) }
        val output = candidatesTokenCount?.let { it + (thoughtsTokenCount ?: 0) }
        val knownTotal = input?.let { i -> output?.let { o -> i + o } }
        return ResponseMetaInfo.create(
            clock = clock,
            inputTokensCount = input,
            outputTokensCount = output,
            totalTokensCount = if (knownTotal == null) {
                totalTokenCount
            } else {
                knownTotal.takeIf { totalTokenCount == null || it == totalTokenCount }
            },
            metadata = buildJsonObject {
                cachedContentTokenCount?.let { put("cachedContentTokenCount", it) }
                thoughtsTokenCount?.let { put("thoughtsTokenCount", it) }
            }.takeIf { it.isNotEmpty() },
            cacheReadTokensCount = cachedContentTokenCount,
            reasoningTokensCount = thoughtsTokenCount,
        )
    }

    /**
     * Processes the Google AI API response into a list of choices.
     *
     * @param response The raw response from the Google AI API
     * @return A list of choices, where each choice is a list of response messages
     */
    private fun processGoogleResponse(response: GoogleResponse): List<Message.Assistant> {
        if (response.candidates.isEmpty()) {
            throw noCandidatesException(response)
        }

        val metaInfo = (response.usageMetadata ?: GoogleUsageMetadata()).toMetaInfo()

        return response.candidates.map { candidate ->
            processGoogleCandidate(candidate, metaInfo)
        }
    }

    /**
     * Reports a missing candidate response, including the reason when Google blocks the prompt.
     */
    private fun noCandidatesException(response: GoogleResponse): LLMClientException {
        val blockReason = response.promptFeedback?.blockReason
        val message = if (blockReason != null) {
            "Google API returned no candidates: the prompt was blocked (reason: $blockReason)"
        } else {
            "Google API returned no candidates"
        }
        logger.error { message }
        return LLMClientException(clientName, message)
    }

    /**
     * Moderates the given prompt using the specified language model.
     * This method is not supported by the Google API and will throw an exception when invoked.
     *
     * @param prompt The prompt to be evaluated for moderation.
     * @param model The language model to use for moderation.
     * @return This method does not return a result as moderation is not supported by the Google API.
     * @throws UnsupportedOperationException Always thrown since moderation is not supported.
     */
    public override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult {
        logger.warn { "Moderation is not supported by Google API" }
        throw UnsupportedOperationException("Moderation is not supported by Google API.")
    }

    /**
     * Retrieves a list of available language models supported by the Google LLM client.
     * https://ai.google.dev/api/models#method:-models.list
     *
     * @return A list of strings, each representing a model identifier available for use.
     */
    public override suspend fun models(): List<LLModel> {
        var response: GoogleModelsResponse? = null
        val models = mutableListOf<String>()

        while ((response == null) || response.nextPageToken != null) {
            val parameters = response?.nextPageToken?.let {
                mapOf("pageToken" to it)
            } ?: emptyMap()
            try {
                response = httpClient.get(
                    settings.defaultPath,
                    GoogleModelsResponse::class,
                    parameters = parameters
                )
                models.addAll(response.models.map { it.name })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw LLMClientException(clientName, e.message, e)
            }
        }

        val modelsById = GoogleModels.modelsById()

        return models.map { id -> modelsById[id] ?: LLModel(provider = llmProvider(), id = id) }
    }

    /**
     * Embeds the given text using the Google AI embeddings API.
     *
     * @param text The text to embed.
     * @param model The model to use for embedding. Must have the [LLMCapability.Embed] capability.
     * @return A list of floating-point values representing the embedding vector.
     * @throws IllegalArgumentException if the model does not have the Embed capability.
     */
    override suspend fun embed(text: String, model: LLModel): List<Double> {
        require(model.supports(LLMCapability.Embed)) {
            "Model ${model.id} does not support embedding."
        }

        logger.debug { "Embedding text with model: ${model.id}" }

        val request = GoogleEmbeddingRequest(
            model = "models/${model.id}",
            content = GoogleContent(
                parts = listOf(GooglePart.Text(text))
            )
        )

        try {
            val response = httpClient.post(
                path = "${settings.defaultPath}/${model.id}:${settings.embedContentMethod}",
                requestBody = request,
                requestBodyType = GoogleEmbeddingRequest::class,
                responseType = GoogleEmbeddingResponse::class,
            )

            return response.embedding.values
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

    /**
     * Embeds the given inputs using the Google AI batch embeddings API.
     *
     * @param inputs The list of texts to embed.
     * @param model The model to use for embedding. Must have the [LLMCapability.Embed] capability.
     * @return A list of embedding vectors, one per input string.
     * @throws IllegalArgumentException if the model does not have the Embed capability.
     */
    override suspend fun embed(inputs: List<String>, model: LLModel): List<List<Double>> {
        require(model.supports(LLMCapability.Embed)) {
            "Model ${model.id} does not support embedding."
        }

        logger.debug { "Embedding input with model: ${model.id}" }

        val request = GoogleEmbeddingBatchRequest(
            requests = inputs.map {
                GoogleEmbeddingRequest(
                    model = "models/${model.id}",
                    content = GoogleContent(
                        parts = listOf(GooglePart.Text(it))
                    )
                )
            }
        )

        try {
            val response = httpClient.post(
                path = "${settings.defaultPath}/${model.id}:${settings.batchEmbedContentsMethod}",
                requestBody = request,
                requestBodyType = GoogleEmbeddingBatchRequest::class,
                responseType = GoogleEmbeddingBatchResponse::class,
            )

            return response.embeddings.map { it.values }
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

    override fun close() {
        httpClient.close()
    }
}
