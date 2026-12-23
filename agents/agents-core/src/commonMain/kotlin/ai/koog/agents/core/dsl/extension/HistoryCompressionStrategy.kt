package ai.koog.agents.core.dsl.extension

import ai.koog.agents.annotations.KtLintIgnoreNaming
import ai.koog.agents.core.agent.session.AIAgentLLMWriteSession
import ai.koog.agents.core.prompt.Prompts.summarizeInTLDR
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.tokenizer.PromptTokenizer
import kotlin.jvm.JvmField
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.time.Instant

/**
 * Represents an abstract strategy for compressing the history of messages in a `AIAgentLLMWriteSession`.
 * Different implementations define specific approaches to reducing the context size while maintaining key information.
 *
 * Example implementations:
 * - [HistoryCompressionStrategy.WholeHistory]
 * - [HistoryCompressionStrategy.Tiered]
 * - [HistoryCompressionStrategy.FromLastNMessages]
 * - [HistoryCompressionStrategy.FromTimestamp]
 * - [HistoryCompressionStrategy.Chunked]
 * - [HistoryCompressionStrategy.FactRetrieval]
 */
public abstract class HistoryCompressionStrategy {
    /**
     * Compresses a given collection of memory messages using a specified strategy.
     *
     * @param llmSession The current LLM session used for processing during compression.
     * @param memoryMessages A list of messages representing the memory to be compressed.
     */
    public abstract suspend fun compress(
        llmSession: AIAgentLLMWriteSession,
        memoryMessages: List<Message>
    )

    /**
     * Compresses the current conversation prompt into a concise "TL;DR" summary using the specified
     * AIAgentLLMWriteSession. The resulting summary will encapsulate the key details and context of the conversation
     * for further processing or continuation.
     *
     * If the request fails or the response has no text, the prompt is restored to its state before this call. A strategy
     * which changes the prompt beforehand has to restore its own changes.
     *
     * @param llmSession The session used to interact with the language model, providing functionality to update the prompt
     *                   and request a response without utilizing external tools.
     * @return A list of language model responses containing the summarized "TL;DR" of the conversation.
     * @throws IllegalStateException if the response has no text.
     */
    protected suspend fun compressPromptIntoTLDR(llmSession: AIAgentLLMWriteSession): List<Message.Assistant> {
        return llmSession.restorePromptOnFailure {
            // If there are any tool calls left in a history, we are not allowed to send a user message back
            llmSession.dropTrailingToolCalls()
            llmSession.appendPrompt {
                user {
                    summarizeInTLDR()
                }
            }
            listOf(llmSession.requestLLMWithoutTools().also { it.requireSummaryText() })
        }
    }

    /**
     * Composes a message history by combining specific message types and handling memory preservation.
     *
     * The compose method preserves all system messages as well as the first user message (if present), then adds
     * memory messages (if provided), then sorts all current messages by timestamp and then appends tldr messages.
     *
     * @param originalMessages The original list of messages from the conversation history.
     * @param tldrMessages A list of messages that represent summarized or compressed content to include in the prompt.
     * @param memoryMessages A list of memory messages that should be included in the prompt.
     */
    protected fun composeMessageHistory(
        originalMessages: List<Message>,
        tldrMessages: List<Message>,
        memoryMessages: List<Message>,
    ): List<Message> {
        val messages = mutableListOf<Message>()

        // Leave all the system messages
        val systemMessages = originalMessages.filterIsInstance<Message.System>()
        messages.addAll(systemMessages)

        // Leave the first user message with text content (skip pure tool-result messages)
        val firstUserMessage = originalMessages.firstOrNull { it is Message.User && it.parts.any { part -> part is MessagePart.Text } }
        firstUserMessage?.let { messages.add(it) }

        // Add the memory messages
        messages.addAll(memoryMessages)

        // Sort the messages by timestamp
        messages.sortWith { a, b -> a.metaInfo.timestamp.compareTo(b.metaInfo.timestamp) }

        // Add the tldr messages
        messages.addAll(tldrMessages)

        val lastMessage = originalMessages.lastOrNull()
        val trailingToolCalls = if (lastMessage is Message.Assistant && lastMessage.parts.any { it is MessagePart.Tool.Call }) {
            listOf(lastMessage)
        } else {
            emptyList()
        }

        messages.addAll(trailingToolCalls)

        return messages
    }

    /**
     * Splits the provided list of messages into blocks of messages related to the same system message.
     * [User, System, User, Assistant, ToolCall, ToolResult, System, User, Assistant, System] ->
     * [[User, System, User, Assistant, ToolCall, ToolResult], [System, User, Assistant, Tool], [System, ]]
     *
     * @param messages The list of messages to be split.
     * @return A list of message blocks, each containing a list of messages related to the same system message.
     */
    protected fun splitHistoryBySystemMessages(messages: List<Message>): List<List<Message>> {
        val result = mutableListOf<MutableList<Message>>()
        var currentBlock = mutableListOf<Message>()
        var beforeSystemMessage = true

        for (message in messages) {
            if (message is Message.System) {
                if (beforeSystemMessage) {
                    beforeSystemMessage = false
                } else {
                    result.add(currentBlock)
                    currentBlock = mutableListOf()
                }
            }
            currentBlock.add(message)
        }

        if (currentBlock.isNotEmpty()) {
            result.add(currentBlock)
        }

        return result
    }

    /**
     * Companion object for [HistoryCompressionStrategy] with easy access to default implementations.
     */
    public companion object {
        /**
         * Represents a no-operation strategy for memory message compression within the history of a conversation.
         *
         * This strategy does not apply any compression to the provided messages, leaving them unchanged.
         * It is useful when compression is not required or when all messages should remain unaltered.
         */
        @JvmField
        public val NoCompression: HistoryCompressionStrategy = object : HistoryCompressionStrategy() {
            override suspend fun compress(llmSession: AIAgentLLMWriteSession, memoryMessages: List<Message>) {}
        }

        /**
         * WholeHistory is a concrete implementation of the HistoryCompressionStrategy
         * that encapsulates the logic for compressing entire conversation history into
         * a succinct summary (TL;DR) and composing the necessary messages to create a
         * streamlined prompt suitable for language model interactions.
         *
         * This strategy preserves all system messages as well as the first user message
         * (if presented) and memory messages (if provided) and then appends
         * tldr of the whole original history (except trailing tool calls).
         *
         * [System, User, Assistant, ToolCall1, ToolResult, ToolCall2]
         * ->
         * [System, User, Memory, TLDR(System, User, Assistant, ToolCall1, ToolResult)]
         */
        @JvmField
        public val WholeHistory: HistoryCompressionStrategy = WholeHistoryCompressionStrategy

        /**
         * Creates a two-tier history strategy that summarises older user-led turns and retains the newest
         * [preserveRecentTurns] turns, alongside system messages and explicitly preserved memory.
         *
         * Both tiers omit provider-specific replay state. Ordinary text, user attachments, and complete custom-tool
         * exchanges retain their typed representation, so the compressed history can be reused when a later request
         * selects a different provider.
         *
         * @param preserveRecentTurns Exact number of newest user-led turns to retain when compressing, in addition to
         * explicitly preserved memory. Must be positive.
         */
        @JvmStatic
        @KtLintIgnoreNaming
        public fun Tiered(preserveRecentTurns: Int): HistoryCompressionStrategy =
            TieredHistoryCompressionStrategy(preserveRecentTurns)

        /**
         * Creates a tiered continuation strategy with optional summary settings and token metrics.
         *
         * @param preserveRecentTurns Number of newest user-led turns to retain. Must be positive.
         * @param summaryParams Full typed replacement for the temporary summary request parameters. Null inherits the
         * current parameters. The model stays unchanged; answer parameters are restored after compression, apart from
         * clearing saved OpenAI code-interpreter container identifiers in both requests independently.
         * @param tokenizer Optional estimator for the exact original and final prompts, including the handover frame and
         * retained turns. No token counts are requested when compression is a no-op.
         * @param onCompression Optional callback invoked once after successful compression and both token counts.
         * Requires [tokenizer]. Counts may show expansion. Estimator or callback failures restore the original prompt
         * and propagate the same exception; external callback side effects cannot be rolled back.
         */
        @JvmStatic
        @JvmOverloads
        @KtLintIgnoreNaming
        public fun Tiered(
            preserveRecentTurns: Int,
            summaryParams: LLMParams?,
            tokenizer: PromptTokenizer? = null,
            onCompression: ((beforeTokens: Int, afterTokens: Int) -> Unit)? = null,
        ): HistoryCompressionStrategy =
            ConfiguredTieredHistoryCompressionStrategy(preserveRecentTurns, summaryParams, tokenizer, onCompression)

        /**
         * Summarises history within [maxInputTokens], retaining up to [preserveRecentTurns] newest turns.
         * Retention shrinks to zero when necessary. Oversized summary inputs are processed in bounded pieces.
         * Tool exchanges retained verbatim stay paired; compressed exchanges become attributed historical text.
         * [tokenizer] measures every summary request and the final prompt. Provider-specific state is removed.
         * [summaryParams] overrides temporary summary parameters; output is capped to a quarter of the input budget.
         * [onCompression] receives before tokens, after tokens and the actual retained turn count after success.
         * Failures, cancellation and callback errors restore the original prompt. Impossible system or summary
         * budgets fail explicitly rather than sending an oversized request. Retention may be zero.
         */
        @JvmStatic
        @JvmOverloads
        @KtLintIgnoreNaming
        public fun Budgeted(
            preserveRecentTurns: Int,
            maxInputTokens: Int,
            tokenizer: PromptTokenizer,
            summaryParams: LLMParams? = null,
            onCompression: ((Int, Int, Int) -> Unit)? = null,
        ): HistoryCompressionStrategy =
            BudgetedHistoryCompressionStrategy(preserveRecentTurns, maxInputTokens, tokenizer, summaryParams, onCompression)

        /**
         * Same as the overload without [lookBack], and also lets the model look up the messages which were replaced.
         * No other strategy offers this.
         *
         * Replaced messages are recorded in [lookBack] after [onCompression] returns. A failed or cancelled compression
         * restores the original prompt and records nothing. Explicit memory is not recorded, because it stays in the
         * prompt. Register [HistoryLookBack.tools] from the first request of every conversation.
         */
        @JvmStatic
        @KtLintIgnoreNaming
        public fun Budgeted(
            preserveRecentTurns: Int,
            maxInputTokens: Int,
            tokenizer: PromptTokenizer,
            summaryParams: LLMParams? = null,
            onCompression: ((Int, Int, Int) -> Unit)? = null,
            lookBack: HistoryLookBack,
        ): HistoryCompressionStrategy = BudgetedHistoryCompressionStrategy(
            preserveRecentTurns,
            maxInputTokens,
            tokenizer,
            summaryParams,
            onCompression,
            lookBack,
        )

        /**
         * [WholeHistoryMultipleSystemMessages] is a concrete implementation of the [HistoryCompressionStrategy]
         * that handles scenarios where the conversation history contains multiple system messages.
         *
         * This strategy:
         * 1. Splits the history into blocks based on system message boundaries
         * 2. Processes each block separately to generate TL;DR summaries
         * 3. Maintains the chronological order of system messages while compressing the conversation
         * 4. Preserves memory messages only in the first block to maintain context
         *
         * [System1, User1, Assistant, ToolCall, ToolResult, System2, User2, Assistant, User3, System3, Assistant, System4 ]
         * ->
         * [System1, User1, Memory, TLDR(System1, User1, Assistant, ToolCall, ToolResult),
         * System2, User2, TLDR(System2, User2, Assistant, User3),
         * System3, Assistant, TLDR(System3, Assistant)
         * System4, TLDR(System4)]
         */
        @JvmField
        public val WholeHistoryMultipleSystemMessages: HistoryCompressionStrategy =
            WholeCompressionStrategyWithMultipleSystemMessages

        /**
         * A strategy for compressing history by retaining only the last `n` messages in a session.
         *
         * This class removes all but the last `n` messages from the current prompt history and then
         * compresses the retained messages into a summary (TL;DR). It also allows integration of
         * specific memory messages back into the prompt if needed.
         *
         * @param n The number of most recent messages to retain during compression.
         */
        @JvmStatic
        @KtLintIgnoreNaming
        public fun FromLastNMessages(n: Int): HistoryCompressionStrategy =
            FromLastNMessagesHistoryCompressionStrategy(n)

        /**
         * A strategy for compressing message histories using a specified timestamp as a reference point.
         * This strategy removes messages that occurred before a given timestamp and creates a summarized
         * context for further interactions.
         *
         * This strategy preserves all system messages as well as the first user message
         * (if presented) and memory messages (if provided) and then appends
         * tldr of the subset of messages starting from the provided timestamp (except trailing tool calls).
         *
         * @param timestamp The timestamp indicating the earliest point to retain messages from.
         */
        @JvmStatic
        @KtLintIgnoreNaming
        public fun FromTimestamp(timestamp: Instant): HistoryCompressionStrategy =
            FromTimestampHistoryCompressionStrategy(timestamp)

        /**
         * A concrete implementation of the `HistoryCompressionStrategy` that splits the session's prompt
         * into chunks of a predefined size and generates summaries (TL;DR) for each chunk.
         *
         * This strategy preserves all system messages as well as the first user message
         * (if presented) and memory messages (if provided) and then appends
         * tldr of each chuck of messages from initial history (except trailing tool calls for each chunk).
         *
         * @param chunkSize The size of chunks into which the prompt messages are divided.
         */
        @JvmStatic
        @KtLintIgnoreNaming
        public fun Chunked(chunkSize: Int): HistoryCompressionStrategy = ChunkedHistoryCompressionStrategy(chunkSize)

        /**
         * A strategy for compressing history by extracting structured facts about predefined concepts
         * from the current conversation history using an LLM, then replacing the full history with a
         * compact assistant message that contains those extracted facts.
         *
         * This strategy preserves all system messages as well as the first user message
         * (if present) and memory messages (if provided), then appends a single assistant message
         * summarising the extracted facts and the approximate number of tool interactions that occurred.
         *
         * [System, User, Assistant, ToolCall, ToolResult, Assistant]
         * ->
         * [System, User, Memory, Assistant([CONTEXT RESTORATION] facts about configured concepts)]
         *
         * @param concepts The list of [Concept] objects that define which topics to extract facts about.
         */
        @JvmStatic
        @KtLintIgnoreNaming
        public fun FactRetrieval(concepts: List<Concept>): HistoryCompressionStrategy =
            FactRetrievalHistoryCompressionStrategy(concepts)

        /**
         * A strategy for compressing history by extracting structured facts about predefined concepts
         * fro m the current conversation history using an LLM, then replacing the full history with a
         * compact assistant message that contains those extracted facts.
         *
         * This strategy preserves all system messages as well as the first user message
         * (if present) and memory messages (if provided), then appends a single assistant message
         * summarising the extracted facts and the approximate number of tool interactions that occurred.
         *
         * [System, User, Assistant, ToolCall, ToolResult, Assistant]
         * ->
         * [System, User, Memory, Assistant([CONTEXT RESTORATION] facts about configured concepts)]
         *
         * @param concepts A variable number of [Concept] objects that define the topics for which facts
         *                 are to be extracted from the conversation history.
         * @return A [HistoryCompressionStrategy] configured for fact-based history compression.
         */
        @JvmStatic
        @JvmOverloads
        @KtLintIgnoreNaming
        public fun FactRetrieval(vararg concepts: Concept): HistoryCompressionStrategy = FactRetrieval(concepts.toList())
    }
}
