package ai.koog.prompt.executor.clients.bedrock

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.http.client.KoogHttpClient
import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.OpenAILLMClient
import ai.koog.prompt.executor.clients.openai.OpenAIModels
import ai.koog.prompt.executor.clients.openai.OpenAIResponsesCapability
import ai.koog.prompt.executor.clients.openai.OpenAIResponsesDialect
import ai.koog.prompt.executor.clients.openai.usesOpenAIResponses
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.models.ModelCatalogue
import ai.koog.prompt.models.ModelProviderApiCompatibility
import ai.koog.prompt.provider.ProviderApi
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.flow.Flow

/**
 * Bedrock Mantle client for OpenAI-compatible Chat Completions and Responses endpoints.
 * Supports Gemma 4, GPT-6 Astra and GPT-6.2 Astra and Sol using an Amazon Bedrock API key.
 * GPT-6.3 Astra is rejected before any request is sent because its Mantle support is not established.
 * Configure Responses behaviour with OpenAI parameters, including explicit stateless mode where needed.
 * AWS credential signing and the Runtime Converse API belong to [BedrockLLMClient].
 */
public class BedrockMantleLLMClient : OpenAILLMClient {
    private val region: BedrockRegions

    /** Creates a Mantle client using a Bedrock API key and the selected AWS region. */
    public constructor(
        apiKey: String,
        httpClientFactory: KoogHttpClient.Factory,
        region: BedrockRegions = BedrockRegions.US_WEST_2,
    ) : super(apiKey = apiKey, settings = mantleSettings(region), httpClientFactory = httpClientFactory) {
        this.region = region
    }

    /** Creates a Mantle client with an authenticated HTTP client configured for the selected region. */
    public constructor(
        httpClient: KoogHttpClient,
        region: BedrockRegions = BedrockRegions.US_WEST_2,
    ) : super(settings = mantleSettings(region), httpClient = httpClient) {
        this.region = region
    }

    override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant =
        super.execute(prompt, mantleModel(prompt, model), tools)

    override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> =
        super.executeStreaming(prompt, mantleModel(prompt, model), tools)

    override suspend fun executeMultipleChoices(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>,
    ): List<Message.Assistant> = super.executeMultipleChoices(prompt, mantleModel(prompt, model), tools)

    private fun mantleModel(prompt: Prompt, model: LLModel): LLModel {
        val profile = BedrockModels.openAiGpt6Profile(model.id) ?: return model
        // The catalogue records which OpenAI models are established on Mantle's compatible routes.
        val api = if (profile.usesOpenAIResponses(prompt.params)) {
            ProviderApi.OPENAI_COMPATIBLE_RESPONSES
        } else {
            ProviderApi.OPENAI_COMPATIBLE_CHAT_COMPLETIONS
        }
        val compatibility = ModelCatalogue.find(profile.id)?.compatibility(api)
        require(compatibility == ModelProviderApiCompatibility.Supported) {
            "${profile.id} is not supported on Bedrock Mantle ($api): $compatibility"
        }
        val requiredRegion = if (profile == OpenAIModels.Chat.GPT6Astra) BedrockRegions.US_WEST_2 else BedrockRegions.US_EAST_1
        require(region == requiredRegion) { "${profile.id} on Mantle requires the ${requiredRegion.regionCode} region." }
        return profile.copy(
            provider = LLMProvider.Bedrock,
            id = "openai.${profile.id}",
            capabilities = if (BedrockModels.isGpt62OrLater(model.id)) {
                profile.capabilities.orEmpty() - LLMCapability.OpenAIExplicitPromptCaching
            } else {
                profile.capabilities
            },
        )
    }

    override fun llmProvider(): LLMProvider = LLMProvider.Bedrock
}

private fun mantleSettings(region: BedrockRegions): OpenAIClientSettings = OpenAIClientSettings(
    baseUrl = "https://bedrock-mantle.${region.regionCode}.api.aws",
    chatCompletionsPath = "openai/v1/chat/completions",
    responsesAPIPath = "openai/v1/responses",
    modelsPath = "openai/v1/models",
    responsesDialect = OpenAIResponsesDialect.Compatible,
    declaredResponsesCapability = OpenAIResponsesCapability.Supported,
)
