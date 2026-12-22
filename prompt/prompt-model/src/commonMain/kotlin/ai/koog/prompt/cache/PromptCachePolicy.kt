package ai.koog.prompt.cache

import ai.koog.prompt.Prompt
import ai.koog.prompt.message.CacheControl
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.PromptCacheControl
import ai.koog.prompt.message.PromptCacheTtl

/** Pure request-time placement and validation for provider prompt-cache breakpoints. */
public object PromptCachePolicy {
    /** Maximum number of prompt-cache breakpoints accepted by Anthropic-compatible transports. */
    public const val MAX_BREAKPOINTS: Int = 4

    /**
     * Builds an immutable request view, validates explicit breakpoints, and adds up to two automatic five-minute
     * breakpoints while capacity remains:
     * - a rolling breakpoint on the latest eligible user or assistant part, which takes priority;
     * - a breakpoint on the last eligible system part, so that tools and system instructions stay reusable after the
     *   message history is rewritten. It is omitted when a system part already has a cacheable marker, or when a
     *   one-hour marker follows the system instructions.
     *
     * Set [automaticBreakpoint] to `false` to add neither.
     *
     * [leadingBreakpoints] represents provider-emittable markers which precede messages on the wire, such as cached
     * tool definitions. [trailingBreakpoints] represents request-level markers emitted after message content.
     * [metadata] lets a provider describe its legacy cache-control implementations while the default keeps existing
     * implementations compatible by treating an unknown control as a five-minute marker.
     */
    public fun requestView(
        prompt: Prompt,
        leadingBreakpoints: List<PromptCacheTtl> = emptyList(),
        automaticBreakpoint: Boolean = true,
        metadata: (CacheControl) -> PromptCacheControl? = ::defaultMetadata,
    ): Prompt = requestView(
        prompt = prompt,
        leadingBreakpoints = leadingBreakpoints,
        trailingBreakpoints = emptyList(),
        automaticBreakpoint = automaticBreakpoint,
        metadata = metadata,
    )

    /**
     * Builds a request view which also accounts for provider markers emitted after message content.
     */
    public fun requestView(
        prompt: Prompt,
        leadingBreakpoints: List<PromptCacheTtl>,
        trailingBreakpoints: List<PromptCacheTtl>,
        automaticBreakpoint: Boolean = true,
        metadata: (CacheControl) -> PromptCacheControl? = ::defaultMetadata,
    ): Prompt = requestView(
        prompt = prompt,
        leadingBreakpoints = leadingBreakpoints,
        trailingBreakpoints = trailingBreakpoints,
        automaticBreakpoint = automaticBreakpoint,
        automaticSystemBreakpoint = automaticBreakpoint,
        metadata = metadata,
    )

    /**
     * Builds a request view for providers which accept message breakpoints but may reject system ones.
     *
     * [automaticSystemBreakpoint] has no effect when [automaticBreakpoint] is `false`.
     */
    public fun requestView(
        prompt: Prompt,
        leadingBreakpoints: List<PromptCacheTtl>,
        trailingBreakpoints: List<PromptCacheTtl>,
        automaticBreakpoint: Boolean,
        automaticSystemBreakpoint: Boolean,
        metadata: (CacheControl) -> PromptCacheControl?,
    ): Prompt {
        val (systemMessages, conversation) = prompt.messages.partition { it is Message.System }
        val systemBreakpoints = systemMessages.breakpoints(metadata)
        val laterBreakpoints = conversation.breakpoints(metadata) + trailingBreakpoints
        val breakpoints = leadingBreakpoints + systemBreakpoints + laterBreakpoints
        validate(breakpoints)

        if (!automaticBreakpoint) return prompt
        val capacity = MAX_BREAKPOINTS - breakpoints.size

        val rolling = prompt.lastCandidate { it is Message.User || it is Message.Assistant }?.takeIf { (message, part) ->
            val existing = prompt.messages[message].parts[part].cacheControl?.let(metadata)
            existing?.cacheable != true && PromptCacheTtl.OneHour !in trailingBreakpoints
        }
        val system = prompt.lastCandidate { it is Message.System }?.takeIf {
            automaticSystemBreakpoint && systemBreakpoints.isEmpty() && PromptCacheTtl.OneHour !in laterBreakpoints
        }
        val targets = listOfNotNull(rolling, system).take(capacity)
        if (targets.isEmpty()) return prompt

        val messages = prompt.messages.toMutableList()
        targets.forEach { (message, part) ->
            messages[message] = messages[message].withPartCacheControl(
                part,
                PromptCacheControl(cacheable = true, ttl = PromptCacheTtl.FiveMinutes),
            )
        }
        return prompt.copy(messages = messages)
    }

    private fun List<Message>.breakpoints(metadata: (CacheControl) -> PromptCacheControl?): List<PromptCacheTtl> =
        flatMap(Message::parts)
            .flatMap { it.providerWireParts() }
            .filter { it.isProviderEmittableBreakpoint() }
            .mapNotNull { it.cacheControl?.let(metadata)?.takeIf(PromptCacheControl::cacheable)?.ttl }

    /** Returns the message and part index of the last part which can carry an automatic breakpoint. */
    private fun Prompt.lastCandidate(accepts: (Message) -> Boolean): Pair<Int, Int>? =
        messages.indices.reversed().firstNotNullOfOrNull { messageIndex ->
            messages[messageIndex].takeIf(accepts)?.parts
                ?.indexOfLast { it.isProviderEmittableBreakpoint() }
                ?.takeIf { it >= 0 }
                ?.let { messageIndex to it }
        }

    /** Validates the provider wire-order constraints without constructing a request. */
    public fun validate(breakpoints: List<PromptCacheTtl>) {
        require(breakpoints.size <= MAX_BREAKPOINTS) {
            "Prompt caching allows at most $MAX_BREAKPOINTS provider-emittable breakpoints"
        }
        var fiveMinuteSeen = false
        breakpoints.forEach { ttl ->
            when (ttl) {
                PromptCacheTtl.FiveMinutes -> fiveMinuteSeen = true
                PromptCacheTtl.OneHour -> require(!fiveMinuteSeen) {
                    "Prompt cache TTLs must place one-hour breakpoints before five-minute breakpoints"
                }
            }
        }
    }

    private fun defaultMetadata(control: CacheControl): PromptCacheControl =
        control as? PromptCacheControl ?: PromptCacheControl(cacheable = true)

    /**
     * Anthropic emits tool-result content blocks before the enclosing tool-result breakpoint. Keep this traversal in
     * the shared policy so validation sees every marker in the same order as the provider request.
     */
    private fun MessagePart.providerWireParts(): List<MessagePart> = when (this) {
        is MessagePart.Tool.Result -> parts + this
        else -> listOf(this)
    }

    private fun MessagePart.isProviderEmittableBreakpoint(): Boolean = when (this) {
        is MessagePart.Text -> text.isNotBlank()
        is MessagePart.Attachment -> true
        is MessagePart.Tool.Call -> true
        is MessagePart.Tool.Result -> parts.any { it.isProviderEmittableBreakpoint() }
        is MessagePart.Reasoning,
        is MessagePart.CodeExecution,
        is MessagePart.HostedExecution,
        is MessagePart.GeneratedFile -> false
    }

    @Suppress("UNCHECKED_CAST")
    private fun Message.withPartCacheControl(index: Int, cacheControl: CacheControl): Message {
        val updatedParts = parts.toMutableList()
        updatedParts[index] = updatedParts[index].withCacheControl(cacheControl)
        return when (this) {
            is Message.System -> copy(parts = updatedParts as List<MessagePart.Text>)
            is Message.User -> copy(parts = updatedParts as List<MessagePart.RequestPart>)
            is Message.Assistant -> copy(parts = updatedParts as List<MessagePart.ResponsePart>)
        }
    }

    private fun MessagePart.withCacheControl(cacheControl: CacheControl): MessagePart = when (this) {
        is MessagePart.Text -> copy(cacheControl = cacheControl)
        is MessagePart.Attachment -> copy(cacheControl = cacheControl)
        is MessagePart.Reasoning -> copy(cacheControl = cacheControl)
        is MessagePart.CodeExecution -> copy(cacheControl = cacheControl)
        is MessagePart.Tool.Call -> copy(cacheControl = cacheControl)
        is MessagePart.Tool.Result -> copy(cacheControl = cacheControl)
        is MessagePart.HostedExecution.Request -> copy(cacheControl = cacheControl)
        is MessagePart.HostedExecution.Progress -> copy(cacheControl = cacheControl)
        is MessagePart.HostedExecution.CumulativeOutput -> copy(cacheControl = cacheControl)
        is MessagePart.HostedExecution.Result -> copy(cacheControl = cacheControl)
        is MessagePart.HostedExecution.Error -> copy(cacheControl = cacheControl)
        is MessagePart.GeneratedFile -> copy(cacheControl = cacheControl)
    }
}
