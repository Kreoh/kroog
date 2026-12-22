package ai.koog.agents.core.agent.session

import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.config.MissingToolsConversionStrategy
import ai.koog.agents.core.annotation.InternalAgentsApi
import ai.koog.agents.core.feature.ContextualPromptExecutor
import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.utils.ActiveProperty
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.clients.openai.usesOpenAIResponses
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.executor.model.PromptExecutorOperation
import ai.koog.prompt.executor.model.StructureFixingParser
import ai.koog.prompt.executor.model.executeStructured
import ai.koog.prompt.executor.model.parseResponseToStructuredResponse
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.LLMChoice
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.processor.ResponseProcessor
import ai.koog.prompt.processor.ResponseProcessorConfig
import ai.koog.prompt.processor.executeProcessed
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.prompt.structure.StructuredRequestConfig
import ai.koog.prompt.structure.StructuredResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import kotlin.jvm.JvmSynthetic

/**
 * Common base implementation for read-only LLM sessions shared across platform-specific actual classes.
 */
@OptIn(ExperimentalStdlibApi::class)
public abstract class AIAgentLLMReadSessionCommon internal constructor(
    private val executor: PromptExecutor,
    tools: List<ToolDescriptor>,
    prompt: Prompt,
    model: LLModel,
    responseProcessor: ResponseProcessor?,
    /**
     * Config of the agent running the session.
     */
    public val config: AIAgentConfig,
    private var isActive: Boolean = true
) : AutoCloseable {
    /**
     * Represents the current prompt associated with the LLM session.
     * The prompt contains the input messages, model configuration, and parameters.
     */
    public val prompt: Prompt by ActiveProperty(prompt) { isActive }

    /**
     * Provides a list of available tools in the session.
     */
    public val tools: List<ToolDescriptor> by ActiveProperty(tools) { isActive }

    /**
     * Represents the active language model used within the session.
     */
    public val model: LLModel by ActiveProperty(model) { isActive }

    /**
     * Represents the active response processor within the session.
     */
    public val responseProcessor: ResponseProcessor? by ActiveProperty(responseProcessor) { isActive }

    protected fun validateSession() {
        check(isActive) { "Cannot use session after it was closed" }
    }

    protected fun preparePrompt(prompt: Prompt, tools: List<ToolDescriptor>): Prompt {
        return config.missingToolsConversionStrategy.convertPrompt(prompt, tools)
    }

    /** Structured requests cannot carry tool definitions, so Claude's reasoning from turns with tools is left out. */
    private fun prepareStructuredPrompt(): Prompt {
        val history = if (model.isClaudeWithTools()) prompt.withoutToolBoundReasoning(tools) else prompt
        return preparePrompt(history, tools = emptyList())
    }

    /**
     * Executes a streaming request for the provided prompt and tools.
     */
    protected fun executeStreaming(prompt: Prompt, tools: List<ToolDescriptor>): Flow<StreamFrame> {
        val preparedPrompt = preparePrompt(prompt, tools)
        return executor.executeStreaming(preparedPrompt, model, tools)
    }

    /**
     * Executes a request for the provided prompt and tools and returns all response messages.
     */
    @JvmSynthetic
    protected suspend fun execute(prompt: Prompt, tools: List<ToolDescriptor>): Message.Assistant {
        val preparedPrompt = preparePrompt(prompt, tools)
        return executor.executeProcessed(
            prompt = preparedPrompt,
            model = model,
            tools = tools,
            processorConfig = responseProcessor?.let { ResponseProcessorConfig(it, config.serializer) }
        )
    }

    /**
     * Sends a request to the underlying LLM and returns the first non-reasoning response.
     *
     * @return The first response message from the LLM after executing the request.
     */
    @JvmSynthetic
    public suspend fun requestLLM(): Message.Assistant {
        validateSession()
        return execute(prompt, tools)
    }

    /**
     * Sends a request with tool calls disabled for the model selected by the executor.
     *
     * For Claude on Anthropic, Vertex AI and Bedrock, and for OpenAI Responses models which support tool choice, the
     * request keeps the tool definitions and denies calls with [LLMParams.ToolChoice.None], so that the provider can
     * reuse its prompt cache. Requests to other models omit the definitions.
     *
     * Claude rejects a tool call without its result and a result without its call. If the history contains either, for
     * example because it was cut between them, the request omits the definitions, describes tool calls and results as text
     * and leaves out reasoning, which Claude binds to the tool definitions. The stored history keeps the original messages.
     */
    @JvmSynthetic
    @OptIn(InternalAgentsApi::class)
    public suspend fun requestLLMWithoutTools(): Message.Assistant {
        validateSession()

        val resolved = executor.resolveModel(model, PromptExecutorOperation.Execute)
        val (request, definitions) = prompt.forNoToolsTurn(
            resolved.effectiveModel,
            tools,
            config.missingToolsConversionStrategy
        )
        val response = if (executor is ContextualPromptExecutor) {
            executor.execute(request, resolved, definitions, withoutTools = true)
        } else {
            executor.execute(request, resolved, definitions)
        }
        return responseProcessor?.process(
            executor,
            request,
            resolved.effectiveModel,
            emptyList(),
            response,
            config.serializer
        ) ?: response
    }

    /**
     * Sends a request to the language model that enforces the usage of tools and retrieves all responses.
     *
     * @return A list of responses from the language model.
     */
    @JvmSynthetic
    public suspend fun requestLLMOnlyCallingTools(): Message.Assistant {
        validateSession()
        val promptWithOnlyCallingTools = prompt.withUpdatedParams {
            toolChoice = LLMParams.ToolChoice.Required
        }
        return execute(promptWithOnlyCallingTools, tools)
    }

    /**
     * Sends a request to the language model while enforcing the use of a specific tool.
     *
     * @param tool The tool descriptor to force in the request.
     * @return The response from the language model.
     */
    @JvmSynthetic
    public suspend fun requestLLMForceOneTool(tool: ToolDescriptor): Message.Assistant {
        validateSession()
        check(tools.contains(tool)) { "Unable to force call to tool `${tool.name}` because it is not defined" }
        val promptWithForcingOneTool = prompt.withUpdatedParams {
            toolChoice = LLMParams.ToolChoice.Named(tool.name)
        }
        return execute(promptWithForcingOneTool, tools)
    }

    /**
     * Sends a request to the language model while enforcing the use of a specific tool.
     *
     * @param tool The tool to force in the request.
     * @return The response from the language model.
     */
    @JvmSynthetic
    public suspend fun requestLLMForceOneTool(tool: ToolBase<*, *>): Message.Assistant {
        return requestLLMForceOneTool(tool.descriptor)
    }

    /**
     * Sends a streaming request to the underlying LLM and returns the streamed response.
     *
     * @return A flow of streamed response frames.
     */
    @JvmSynthetic
    public suspend fun requestLLMStreaming(): Flow<StreamFrame> {
        validateSession()
        return executeStreaming(prompt, tools)
    }

    /**
     * Sends a moderation request to the specified or default model.
     *
     * @param moderatingModel Optional model used for moderation.
     * @return Moderation result for the current prompt.
     */
    @JvmSynthetic
    public suspend fun requestModeration(moderatingModel: LLModel? = null): ModerationResult {
        validateSession()
        val preparedPrompt = preparePrompt(prompt, emptyList())
        return executor.moderate(preparedPrompt, moderatingModel ?: model)
    }

    /**
     * Sends a request to LLM and gets a structured response.
     *
     * @param config A configuration defining structures and behavior.
     */
    @JvmSynthetic
    public suspend fun <T> requestLLMStructured(
        config: StructuredRequestConfig<T>,
        fixingParser: StructureFixingParser? = null
    ): Result<StructuredResponse<T>> {
        validateSession()

        val preparedPrompt = prepareStructuredPrompt()

        return executor.executeStructured(
            prompt = preparedPrompt,
            model = model,
            config = config,
            fixingParser
        )
    }

    /**
     * Sends a request to LLM and gets a structured response.
     *
     * @param serializer Serializer for the requested structure type.
     * @param examples Optional examples that help the model follow the target format.
     * @param fixingParser Optional parser for malformed structured responses.
     */
    @JvmSynthetic
    public suspend fun <T> requestLLMStructured(
        serializer: KSerializer<T>,
        examples: List<T> = emptyList(),
        fixingParser: StructureFixingParser? = null
    ): Result<StructuredResponse<T>> {
        validateSession()

        val preparedPrompt = prepareStructuredPrompt()

        return executor.executeStructured(
            prompt = preparedPrompt,
            model = model,
            serializer = serializer,
            examples = examples,
            fixingParser = fixingParser,
        )
    }

    /**
     * Requests a structured response from the language model using a reified serializer.
     *
     * @param examples Optional examples that help the model follow the target format.
     * @param fixingParser Optional parser for malformed structured responses.
     */
    public suspend inline fun <reified T> requestLLMStructured(
        examples: List<T> = emptyList(),
        fixingParser: StructureFixingParser? = null
    ): Result<StructuredResponse<T>> = requestLLMStructured(
        serializer = serializer<T>(),
        examples = examples,
        fixingParser = fixingParser,
    )

    /**
     * Parses a structured response from a language model message using the specified configuration.
     *
     * @param response Assistant message to parse.
     * @param config Configuration describing the expected structure.
     * @param fixingParser Optional parser for malformed structured responses.
     */
    @JvmSynthetic
    public suspend fun <T> parseResponseToStructuredResponse(
        response: Message.Assistant,
        config: StructuredRequestConfig<T>,
        fixingParser: StructureFixingParser? = null
    ): StructuredResponse<T> = executor.parseResponseToStructuredResponse(response, config, model, fixingParser)

    /**
     * Sends a request to the language model and returns all available response choices.
     */
    @JvmSynthetic
    public suspend fun requestLLMMultipleChoices(): LLMChoice {
        validateSession()
        val preparedPrompt = preparePrompt(prompt, tools)
        return executor.executeMultipleChoices(preparedPrompt, model, tools)
    }

    override fun close() {
        isActive = false
    }
}

/**
 * Prepares a request which denies tool calls. Removing the definitions would change the start of the prompt and lose the
 * provider's cache, so models known to accept [LLMParams.ToolChoice.None] keep them. Claude also needs every tool call to
 * be paired with its result, and otherwise receives the tool messages as text.
 */
internal fun Prompt.forNoToolsTurn(
    model: LLModel,
    tools: List<ToolDescriptor>,
    conversion: MissingToolsConversionStrategy,
): Pair<Prompt, List<ToolDescriptor>> {
    val retainDefinitions = when (model.provider) {
        LLMProvider.OpenAI -> model.supports(LLMCapability.ToolChoice) && model.usesOpenAIResponses(params)
        else ->
            model.isClaudeWithTools() &&
                tools.isNotEmpty() &&
                conversion.convertPrompt(this, tools).hasPairedToolMessages()
    }
    val definitions = if (retainDefinitions) tools else emptyList()
    val raw = params.additionalProperties?.minus("tool_choice")
    val restricted = params.copy(
        toolChoice = if (retainDefinitions) LLMParams.ToolChoice.None else null,
        additionalProperties = if (retainDefinitions) raw else raw?.minus("tools"),
    )
    val history = if (model.isClaudeWithTools() && !retainDefinitions) withoutToolBoundReasoning(tools) else this
    return conversion.convertPrompt(history.withParams(restricted), definitions) to definitions
}

/**
 * Checks Claude's rule that the results of an assistant message open the user turn right after it. Clients send system
 * messages separately and skip empty assistant messages, and results may be split over consecutive user messages.
 */
private fun Prompt.hasPairedToolMessages(): Boolean {
    val unanswered = mutableSetOf<String>()
    for (message in messages) {
        when (message) {
            is Message.System -> Unit

            is Message.Assistant -> {
                if (message.parts.isEmpty()) continue
                if (unanswered.isNotEmpty()) return false
                for (call in message.parts.filterIsInstance<MessagePart.Tool.Call>()) {
                    val id = call.id ?: return false
                    if (!unanswered.add(id)) return false
                }
            }

            is Message.User -> for (part in message.parts) {
                if (part is MessagePart.Tool.Result) {
                    if (!unanswered.remove(part.id)) return false
                } else if (unanswered.isNotEmpty()) {
                    return false
                }
            }
        }
    }
    return unanswered.isEmpty()
}

/**
 * Removes reasoning when the session has [tools] or the history has tool messages. Claude rejects such reasoning when the
 * request does not carry the tool definitions it was produced with.
 */
private fun Prompt.withoutToolBoundReasoning(tools: List<ToolDescriptor>): Prompt {
    if (tools.isEmpty() && messages.none { message -> message.parts.any { it is MessagePart.Tool } }) return this
    return withMessages { messages ->
        messages.mapNotNull { message ->
            if (message !is Message.Assistant || message.parts.none { it is MessagePart.Reasoning }) return@mapNotNull message
            val parts = message.parts.filterNot { it is MessagePart.Reasoning }
            if (parts.isEmpty()) null else message.copy(parts = parts)
        }
    }
}

/**
 * Newer Claude models lack [LLMCapability.ToolChoice] because they reject forced calls. They still accept
 * [LLMParams.ToolChoice.None], so that capability is not required here.
 */
private fun LLModel.isClaudeWithTools(): Boolean = when (provider) {
    LLMProvider.Anthropic -> supports(LLMCapability.Tools)
    // Inference profiles add a prefix, such as "us." or "global.", to the model ID.
    LLMProvider.Bedrock -> supports(LLMCapability.Tools) && "anthropic.claude" in id
    else -> false
}
