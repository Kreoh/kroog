package ai.koog.prompt.executor.clients.anthropic

import ai.koog.prompt.executor.clients.LLModelDefinitions
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Fable_5
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Fable_5_1
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Fable_5_2
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Haiku_4_5
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Opus_4
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Opus_4_1
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Opus_4_5
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Opus_4_6
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Opus_4_7
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Opus_4_8
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Opus_5
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Opus_5_5
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Opus_5_6
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Sonnet_4
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Sonnet_4_5
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Sonnet_4_6
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Sonnet_5
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels.Sonnet_5_5
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import kotlin.collections.plus
import kotlin.jvm.JvmField

/**
 * Anthropic models for text generation and embeddings.
 *
 * | Name         | Speed           | Price (MTok) | Input                        | Output      |
 * |--------------|-----------------|--------------|------------------------------|-------------|
 * | [Fable_5]    | Moderate        | $10-$50      | Text, Image, Tools, Document | Text, Tools |
 * | [Fable_5_1]  | Moderate        | $10-$50      | Text, Image, Tools, Document | Text, Tools |
 * | [Fable_5_2]  | Moderate        | $8-$40      | Text, Image, Tools, Document | Text, Tools |
 * | [Haiku_4_5]  | Fastest         | $1-$5        | Text, Image, Tools, Document | Text, Tools |
 * | [Sonnet_4]   | Fast            | $3-$15       | Text, Image, Tools, Document | Text, Tools |
 * | [Sonnet_4_5] | Fast            | $3-$15       | Text, Image, Tools, Document | Text, Tools |
 * | [Sonnet_4_6] | Fast            | $3-$15       | Text, Image, Tools, Document | Text, Tools |
 * | [Sonnet_5]   | Fast            | $3-$15       | Text, Image, Tools, Document | Text, Tools |
 * | [Opus_4]     | Moderately fast | $15-$75      | Text, Image, Tools, Document | Text, Tools |
 * | [Opus_4_1]   | Moderately fast | $15-$75      | Text, Image, Tools, Document | Text, Tools |
 * | [Opus_4_5]   | Moderately fast | $5-$25       | Text, Image, Tools, Document | Text, Tools |
 * | [Opus_4_6]   | Moderately fast | $5-$25       | Text, Image, Tools, Document | Text, Tools |
 * | [Opus_4_7]   | Moderately fast | $5-$25       | Text, Image, Tools, Document | Text, Tools |
 * | [Opus_4_8]   | Moderately fast | $5-$25       | Text, Image, Tools, Document | Text, Tools |
 * | [Opus_5]     | Moderately fast | $5-$25       | Text, Image, Tools, Document | Text, Tools |
 * | [Opus_5_6]   | Moderate        | $4-$20       | Text, Image, Tools, Document | Text, Tools |
 */
public object AnthropicModels : LLModelDefinitions {
    /**
     * Claude Fable 5 is Anthropic's most capable widely released model, built for the most demanding
     * reasoning and long-horizon agentic work.
     *
     * 1M context window
     * 128K max output tokens
     * Reliable knowledge cutoff: January 2026
     *
     * @see <a href="https://www.anthropic.com/news/claude-fable-5-mythos-5">
     * @see <a href="https://platform.claude.com/docs/en/about-claude/models/introducing-claude-fable-5-and-claude-mythos-5">
     */
    @JvmField
    public val Fable_5: LLModel = LLModel(
        provider = LLMProvider.Anthropic,
        id = "claude-fable-5",
        capabilities = listOf(
            LLMCapability.Tools,
            LLMCapability.ToolChoice,
            LLMCapability.Vision.Image,
            LLMCapability.Document,
            LLMCapability.Completion,
            LLMCapability.Schema.JSON.Basic,
            LLMCapability.Schema.JSON.Standard,
            LLMCapability.Thinking,
            LLMCapability.PromptCaching,
        ),
        contextLength = 1_000_000,
        maxOutputTokens = 128_000,
    )

    /**
     * Claude Fable 5.1 supports adaptive thinking with low, medium, high, xhigh, and max effort levels.
     * Thinking is always enabled, with high as the default effort. Custom temperature and forced tool choice
     * are unsupported.
     *
     * 1M context window
     * 128K max output tokens
     *
     * @see <a href="https://platform.claude.com/docs/en/about-claude/models/overview">
     */
    @JvmField
    public val Fable_5_1: LLModel = LLModel(
        provider = LLMProvider.Anthropic,
        id = "claude-fable-5-1",
        capabilities = listOf(
            LLMCapability.Tools,
            LLMCapability.Vision.Image,
            LLMCapability.Document,
            LLMCapability.Completion,
            LLMCapability.Schema.JSON.Basic,
            LLMCapability.Schema.JSON.Standard,
            LLMCapability.Thinking,
            LLMCapability.PromptCaching,
        ),
        contextLength = 1_000_000,
        maxOutputTokens = 128_000,
    )

    /**
     * Claude Fable 5.2 has the same context window, output limit and capabilities as [Fable_5_1].
     * Adaptive thinking is always enabled, with low, medium, high (default), xhigh and max effort.
     *
     * @see <a href="https://platform.claude.com/docs/en/models/fable-5-2/migration-guide">Fable 5.2 migration guide</a>
     */
    @JvmField
    public val Fable_5_2: LLModel = Fable_5_1.copy(id = "claude-fable-5-2")

    /**
     * Claude Haiku 4.5 is Anthropic's fastest and most intelligent Haiku model.
     * It has the near-frontier intelligence at blazing speeds with extended thinking and exceptional cost-efficiency.
     *
     * 200K context window
     * Knowledge cutoff: July 2025
     *
     * @see <a href="https://docs.anthropic.com/claude/docs/models-overview">
     */
    @JvmField
    public val Haiku_4_5: LLModel = LLModel(
        provider = LLMProvider.Anthropic,
        id = "claude-haiku-4-5",
        capabilities = listOf(
            LLMCapability.Temperature,
            LLMCapability.Tools,
            LLMCapability.ToolChoice,
            LLMCapability.Vision.Image,
            LLMCapability.Document,
            LLMCapability.Completion,
            LLMCapability.Schema.JSON.Basic,
            LLMCapability.Schema.JSON.Standard,
            LLMCapability.Thinking,
            LLMCapability.PromptCaching,
        ),
        contextLength = 200_000,
        maxOutputTokens = 64_000,
    )

    /**
     * Claude Sonnet 4 is Anthropic's high-performance model with exceptional reasoning and efficiency.
     *
     * 200K context window
     * Knowledge cutoff: March 2025
     *
     * @see <a href="https://docs.anthropic.com/claude/docs/models-overview">
     */
    @JvmField
    public val Sonnet_4: LLModel = LLModel(
        provider = LLMProvider.Anthropic,
        id = "claude-sonnet-4-0",
        capabilities = listOf(
            LLMCapability.Temperature,
            LLMCapability.Tools,
            LLMCapability.ToolChoice,
            LLMCapability.Vision.Image,
            LLMCapability.Document,
            LLMCapability.Completion,
            LLMCapability.Thinking,
            LLMCapability.PromptCaching
        ),
        contextLength = 200_000,
        maxOutputTokens = 64_000,
    )

    /**
     * Claude Sonnet 4.5 is Anthropic's best model for complex agents and coding.
     * It has the highest level of intelligence across most tasks with exceptional agent and coding capabilities.
     *
     * 200K context window
     * Knowledge cutoff: July 2025
     *
     * @see <a href="https://docs.anthropic.com/claude/docs/models-overview">
     */
    @JvmField
    public val Sonnet_4_5: LLModel = LLModel(
        provider = LLMProvider.Anthropic,
        id = "claude-sonnet-4-5",
        capabilities = listOf(
            LLMCapability.Temperature,
            LLMCapability.Tools,
            LLMCapability.ToolChoice,
            LLMCapability.Vision.Image,
            LLMCapability.Document,
            LLMCapability.Completion,
            LLMCapability.Schema.JSON.Basic,
            LLMCapability.Schema.JSON.Standard,
            LLMCapability.Thinking,
            LLMCapability.PromptCaching,
        ),
        contextLength = 200_000,
        maxOutputTokens = 64_000,
    )

    /**
     * Claude Sonnet 4.6 suggests the best combination of speed and intelligence.
     * It's a full upgrade of the model's skills across coding, computer use, long-context reasoning, agent planning, knowledge work, and design.
     *
     * 1M context window
     * Knowledge cutoff: Aug 2025
     *
     * @see <a href="https://docs.anthropic.com/claude/docs/models-overview">
     */
    @JvmField
    public val Sonnet_4_6: LLModel = LLModel(
        provider = LLMProvider.Anthropic,
        id = "claude-sonnet-4-6",
        capabilities = listOf(
            LLMCapability.Temperature,
            LLMCapability.Tools,
            LLMCapability.ToolChoice,
            LLMCapability.Vision.Image,
            LLMCapability.Document,
            LLMCapability.Completion,
            LLMCapability.Schema.JSON.Basic,
            LLMCapability.Schema.JSON.Standard,
            LLMCapability.Thinking,
            LLMCapability.PromptCaching,
        ),
        // https://platform.claude.com/docs/en/models/overview (1M shared context, 128K output).
        contextLength = 1_000_000,
        maxOutputTokens = 128_000,
    )

    /**
     * Claude Sonnet 5 is the first Sonnet model of Anthropic's fifth generation, delivering
     * near-Opus quality on coding and agentic work at Sonnet pricing.
     * Adaptive thinking is enabled by default on this model.
     *
     * 1M context window
     * 128K max output tokens
     *
     * @see <a href="https://platform.claude.com/docs/en/about-claude/models/whats-new-sonnet-5">
     * @see <a href="https://platform.claude.com/docs/en/about-claude/models/overview">
     */
    @JvmField
    public val Sonnet_5: LLModel = LLModel(
        provider = LLMProvider.Anthropic,
        id = "claude-sonnet-5",
        capabilities = listOf(
            LLMCapability.Temperature,
            LLMCapability.Tools,
            LLMCapability.ToolChoice,
            LLMCapability.Vision.Image,
            LLMCapability.Document,
            LLMCapability.Completion,
            LLMCapability.Schema.JSON.Basic,
            LLMCapability.Schema.JSON.Standard,
            LLMCapability.Thinking,
            LLMCapability.PromptCaching,
        ),
        contextLength = 1_000_000,
        maxOutputTokens = 128_000,
    )

    /**
     * Claude Opus 4 is Anthropic's previous flagship model.
     * It has very high intelligence and capability.
     *
     * 200K context window
     * Knowledge cutoff: March 2025
     *
     * @see <a href="https://docs.anthropic.com/claude/docs/models-overview">
     */
    @JvmField
    public val Opus_4: LLModel = LLModel(
        provider = LLMProvider.Anthropic,
        id = "claude-opus-4-0",
        capabilities = listOf(
            LLMCapability.Temperature,
            LLMCapability.Tools,
            LLMCapability.ToolChoice,
            LLMCapability.Vision.Image,
            LLMCapability.Document,
            LLMCapability.Completion,
            LLMCapability.Thinking,
            LLMCapability.PromptCaching,
        ),
        contextLength = 200_000,
        maxOutputTokens = 32_000,
    )

    /**
     * Claude Opus 4.1 is Anthropic's exceptional model for specialized complex tasks.
     * It has a very high level of intelligence and capability.
     *
     * 200K context window
     * Knowledge cutoff: March 2025
     *
     * @see <a href="https://docs.anthropic.com/claude/docs/models-overview">
     */
    @JvmField
    public val Opus_4_1: LLModel = LLModel(
        provider = LLMProvider.Anthropic,
        id = "claude-opus-4-1",
        capabilities = listOf(
            LLMCapability.Temperature,
            LLMCapability.Tools,
            LLMCapability.ToolChoice,
            LLMCapability.Vision.Image,
            LLMCapability.Document,
            LLMCapability.Completion,
            LLMCapability.Thinking,
            LLMCapability.PromptCaching,
        ),
        contextLength = 200_000,
        maxOutputTokens = 32_000,
    )

    /**
     * Claude Opus 4.5 is Anthropic's premium model with the best combination of speed and intelligence.
     * It's intelligent, efficient, and the best model in the world for coding, agents, and computer use.
     * It's also meaningfully better at everyday tasks like deep research and working with slides and spreadsheets.
     *
     * 200K context window
     * Knowledge cutoff: August 2025
     *
     * @see <a href="https://docs.anthropic.com/claude/docs/models-overview">
     */
    @JvmField
    public val Opus_4_5: LLModel = LLModel(
        provider = LLMProvider.Anthropic,
        id = "claude-opus-4-5",
        capabilities = listOf(
            LLMCapability.Temperature,
            LLMCapability.Tools,
            LLMCapability.ToolChoice,
            LLMCapability.Vision.Image,
            LLMCapability.Document,
            LLMCapability.Completion,
            LLMCapability.Schema.JSON.Basic,
            LLMCapability.Schema.JSON.Standard,
            LLMCapability.Thinking,
            LLMCapability.PromptCaching,
        ),
        contextLength = 200_000,
        maxOutputTokens = 64_000,
    )

    /**
     * Claude Opus 4.6 is a frontier model with strong capabilities in software engineering,
     * agentic tasks, and long context reasoning, as well as in knowledge work—including financial
     * analysis, document creation, and multi-step research workflows.
     *
     * thinking: {type: "enabled", budget_tokens: N} is deprecated on Opus 4.6.
     * Migrate to thinking: {type: "adaptive"} with the effort parameter.
     *
     * 200K context window
     * Knowledge cutoff: August 2025
     *
     * @see <a href="https://docs.anthropic.com/claude/docs/models-overview">
     */
    @JvmField
    public val Opus_4_6: LLModel = LLModel(
        provider = LLMProvider.Anthropic,
        id = "claude-opus-4-6",
        capabilities = listOf(
            LLMCapability.Temperature,
            LLMCapability.Tools,
            LLMCapability.ToolChoice,
            LLMCapability.Vision.Image,
            LLMCapability.Document,
            LLMCapability.Completion,
            LLMCapability.Schema.JSON.Basic,
            LLMCapability.Schema.JSON.Standard,
            LLMCapability.Thinking,
            LLMCapability.PromptCaching,
        ),
        contextLength = 200_000,
        maxOutputTokens = 128_000,
    )

    /**
     * Claude Opus 4.7 is Anthropic's latest generally available Opus model.
     * It improves on Opus 4.6 for advanced software engineering, long-running agents,
     * knowledge work, and higher-resolution vision tasks.
     *
     * 1M context window
     *
     * @see <a href="https://www.anthropic.com/news/claude-opus-4-7">
     * @see <a href="https://platform.claude.com/docs/en/about-claude/models/overview">
     */
    @JvmField
    public val Opus_4_7: LLModel = LLModel(
        provider = LLMProvider.Anthropic,
        id = "claude-opus-4-7",
        capabilities = listOf(
            LLMCapability.Tools,
            LLMCapability.ToolChoice,
            LLMCapability.Vision.Image,
            LLMCapability.Document,
            LLMCapability.Completion,
            LLMCapability.Schema.JSON.Basic,
            LLMCapability.Schema.JSON.Standard,
            LLMCapability.Thinking,
            LLMCapability.PromptCaching,
        ),
        contextLength = 1_000_000,
        maxOutputTokens = 128_000,
    )

    /**
     * Claude Opus 4.8 is Anthropic's Opus 4.8 model.
     *
     * 1M context window
     */
    @JvmField
    public val Opus_4_8: LLModel = LLModel(
        provider = LLMProvider.Anthropic,
        id = "claude-opus-4-8",
        capabilities = listOf(
            LLMCapability.Tools,
            LLMCapability.ToolChoice,
            LLMCapability.Vision.Image,
            LLMCapability.Document,
            LLMCapability.Completion,
            LLMCapability.Schema.JSON.Basic,
            LLMCapability.Schema.JSON.Standard,
            LLMCapability.Thinking,
            LLMCapability.PromptCaching,
        ),
        contextLength = 1_000_000,
        maxOutputTokens = 128_000,
    )

    /**
     * Claude Opus 5 is Anthropic's flagship model for complex reasoning and agentic work.
     * It supports adaptive thinking with low, medium, high, xhigh, and max effort levels.
     * Thinking is enabled by default with high effort. Custom temperature is unsupported.
     *
     * 1M context window
     * 128K max output tokens
     *
     * @see <a href="https://platform.claude.com/docs/en/about-claude/models/overview">
     * @see <a href="https://platform.claude.com/docs/en/about-claude/models/whats-new-opus-5">
     */
    @JvmField
    public val Opus_5: LLModel = LLModel(
        provider = LLMProvider.Anthropic,
        id = "claude-opus-5",
        capabilities = listOf(
            LLMCapability.Tools,
            LLMCapability.ToolChoice,
            LLMCapability.Vision.Image,
            LLMCapability.Document,
            LLMCapability.Completion,
            LLMCapability.Schema.JSON.Basic,
            LLMCapability.Schema.JSON.Standard,
            LLMCapability.Thinking,
            LLMCapability.PromptCaching,
        ),
        contextLength = 1_000_000,
        maxOutputTokens = 128_000,
    )

    /**
     * Claude Opus 5.5 supports a 1,000,000-token context and 128,000 output tokens.
     * Uses adaptive thinking and rejects forced tool choice, assistant prefill and custom sampling.
     * Thinking is always on; the default effort is medium.
     *
     * @see <a href="https://platform.claude.com/docs/en/models/opus-5-5/overview">Model page</a>
     */
    @JvmField
    public val Opus_5_5: LLModel = Opus_5.copy(
        id = "claude-opus-5-5",
        capabilities = Opus_5.capabilities.orEmpty().filterNot { it == LLMCapability.ToolChoice },
    )

    /**
     * Claude Opus 5.6 has the same context window, output limit and capabilities as [Opus_5_5].
     * Uses adaptive thinking and rejects forced tool choice, assistant prefill and custom sampling.
     * Thinking is always on, with low, medium (default), high, xhigh and max effort.
     * Its reasoning can be replayed only to Opus 5.6 itself.
     *
     * @see <a href="https://platform.claude.com/docs/en/models/opus-5-6/overview">Model page</a>
     */
    @JvmField
    public val Opus_5_6: LLModel = Opus_5_5.copy(id = "claude-opus-5-6")

    /**
     * Claude Sonnet 5.5 supports a 1,000,000-token context and 128,000 output tokens.
     * Uses adaptive thinking and rejects forced tool choice, assistant prefill and custom sampling.
     * Default effort is high. Use raw thinking type `between_tools` to disable up-front thinking.
     *
     * @see <a href="https://platform.claude.com/docs/en/models/sonnet-5-5/overview">Model page</a>
     */
    @JvmField
    public val Sonnet_5_5: LLModel = Opus_5.copy(
        id = "claude-sonnet-5-5",
        capabilities = Opus_5.capabilities.orEmpty().filterNot { it == LLMCapability.ToolChoice },
    )

    /**
     * List of the supported models by the Anthropic provider.
     */
    private val supportedModels: List<LLModel> = listOf(
        Fable_5,
        Fable_5_1,
        Fable_5_2,
        Sonnet_4,
        Sonnet_4_5,
        Sonnet_4_6,
        Sonnet_5,
        Opus_4,
        Opus_4_1,
        Opus_4_5,
        Opus_4_6,
        Opus_4_7,
        Opus_4_8,
        Opus_5,
        Opus_5_5,
        Opus_5_6,
        Sonnet_5_5,
        Haiku_4_5
    )

    /**
     * Custom models added to the Anthropic provider.
     */
    private val customModels: MutableList<LLModel> = mutableListOf()

    override val models: List<LLModel>
        get() = supportedModels + customModels

    override fun addCustomModel(model: LLModel) {
        require(model.provider == LLMProvider.Anthropic) { "Model provider must be Anthropic" }
        customModels.add(model)
    }
}

internal val DEFAULT_ANTHROPIC_MODEL_VERSIONS_MAP: Map<LLModel, String> = mapOf(
    Fable_5 to "claude-fable-5",
    Fable_5_1 to "claude-fable-5-1",
    Fable_5_2 to "claude-fable-5-2",
    Haiku_4_5 to "claude-haiku-4-5-20251001",
    Sonnet_4 to "claude-sonnet-4-20250514",
    Sonnet_4_5 to "claude-sonnet-4-5-20250929",
    Sonnet_4_6 to "claude-sonnet-4-6",
    Sonnet_5 to "claude-sonnet-5",
    Opus_4 to "claude-opus-4-20250514",
    Opus_4_1 to "claude-opus-4-1-20250805",
    Opus_4_5 to "claude-opus-4-5-20251101",
    Opus_4_6 to "claude-opus-4-6",
    Opus_4_7 to "claude-opus-4-7",
    Opus_4_8 to "claude-opus-4-8",
    Opus_5 to "claude-opus-5",
    Opus_5_5 to "claude-opus-5-5",
    Opus_5_6 to "claude-opus-5-6",
    Sonnet_5_5 to "claude-sonnet-5-5",
)
