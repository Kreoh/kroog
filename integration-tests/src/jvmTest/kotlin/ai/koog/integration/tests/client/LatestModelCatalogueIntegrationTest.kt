package ai.koog.integration.tests.client

import ai.koog.prompt.executor.clients.anthropic.AnthropicModels
import ai.koog.prompt.executor.clients.bedrock.BedrockModels
import ai.koog.prompt.executor.clients.deepseek.DeepSeekModels
import ai.koog.prompt.executor.clients.google.GoogleModels
import ai.koog.prompt.executor.clients.openai.OpenAIModels
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.models.ModelCatalogue
import ai.koog.prompt.models.ModelKind
import ai.koog.prompt.provider.ProviderApi
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Checks discovery across module boundaries without credentials or provider requests. */
class LatestModelCatalogueIntegrationTest {
    @Test
    fun testRecentProviderDefinitionsHaveConsumerCatalogueProfiles() {
        listOf(
            OpenAIModels.Chat.GPT6Sol,
            OpenAIModels.Chat.GPT6Luna,
            OpenAIModels.Chat.GPT6_1Sol,
            OpenAIModels.Chat.GPT6_2Astra,
            OpenAIModels.Chat.GPT6_2Sol,
            OpenAIModels.Chat.GPT6_3Astra,
        ).forEach {
            assertProfile(it, it.id, ProviderApi.OPENAI_RESPONSES)
        }
        listOf(
            AnthropicModels.Opus_5_5,
            AnthropicModels.Opus_5_6,
            AnthropicModels.Sonnet_5_5,
            AnthropicModels.Fable_5_2,
        ).forEach {
            assertProfile(it, it.id, ProviderApi.VERTEX_ANTHROPIC_MESSAGES)
        }
        listOf(AnthropicModels.Opus_5_6, AnthropicModels.Fable_5_2).forEach {
            assertProfile(it, it.id, ProviderApi.ANTHROPIC_MESSAGES)
        }
        listOf(
            GoogleModels.Gemini3_8Flash,
            GoogleModels.Gemini4Carbon,
            GoogleModels.Gemini4Hydrogen,
            GoogleModels.Gemini4Neon,
        ).forEach {
            assertProfile(it, it.id, ProviderApi.VERTEX_GEMINI_GENERATE_CONTENT)
        }
        listOf(
            DeepSeekModels.DeepSeekV4_1Flash,
            DeepSeekModels.DeepSeekV4Flash,
            DeepSeekModels.DeepSeekV4FlashVisionExp,
            DeepSeekModels.DeepSeekV4Pro,
        ).forEach { assertProfile(it, it.id, ProviderApi.OPENAI_COMPATIBLE_CHAT_COMPLETIONS) }
    }

    @Test
    fun testBedrockDeploymentDefinitionsHaveMatchingSemanticRouteProfiles() {
        assertProfile(BedrockModels.AnthropicClaudeFable5_2, "claude-fable-5-2", ProviderApi.BEDROCK_CONVERSE)
        assertProfile(BedrockModels.AnthropicClaude55Opus, "claude-opus-5-5", ProviderApi.BEDROCK_CONVERSE)
        assertProfile(BedrockModels.AnthropicClaude56Opus, "claude-opus-5-6", ProviderApi.BEDROCK_CONVERSE)
        assertProfile(BedrockModels.AnthropicClaude55Sonnet, "claude-sonnet-5-5", ProviderApi.BEDROCK_CONVERSE)
        assertProfile(BedrockModels.OpenAIGpt6_2Astra, "gpt-6.2-astra", ProviderApi.BEDROCK_CONVERSE)
        assertProfile(BedrockModels.OpenAIGpt6_2Sol, "gpt-6.2-sol", ProviderApi.BEDROCK_CONVERSE)
        assertProfile(BedrockModels.OpenAIGpt6_3Astra, "gpt-6.3-astra", ProviderApi.BEDROCK_CONVERSE)
        assertProfile(BedrockModels.OpenAIGpt6Astra, "gpt-6-astra", ProviderApi.BEDROCK_CONVERSE)
        assertProfile(BedrockModels.GoogleGemma4_31B, "gemma-4-31b", ProviderApi.OPENAI_COMPATIBLE_RESPONSES)
        assertProfile(BedrockModels.GoogleGemma4_26BA4B, "gemma-4-26b-a4b", ProviderApi.OPENAI_COMPATIBLE_RESPONSES)
        assertProfile(BedrockModels.GoogleGemma4E2B, "gemma-4-e2b", ProviderApi.OPENAI_COMPATIBLE_RESPONSES)
        assertProfile(
            BedrockModels.Embeddings.AmazonNova2MultimodalEmbeddings,
            "nova-2-multimodal-embeddings",
            ProviderApi.BEDROCK_EMBEDDINGS,
        )
    }

    @Test
    fun testSharedContextRoutesReserveTheirFullOutputBudget() {
        val routes = listOf(
            Triple(AnthropicModels.Sonnet_4_6, "claude-sonnet-4-6", ProviderApi.VERTEX_ANTHROPIC_MESSAGES),
            Triple(AnthropicModels.Opus_4_7, "claude-opus-4-7", ProviderApi.VERTEX_ANTHROPIC_MESSAGES),
            Triple(AnthropicModels.Opus_5_6, "claude-opus-5-6", ProviderApi.VERTEX_ANTHROPIC_MESSAGES),
            Triple(BedrockModels.AnthropicClaude4_6Sonnet, "claude-sonnet-4-6", ProviderApi.BEDROCK_CONVERSE),
            Triple(BedrockModels.AnthropicClaude47Opus, "claude-opus-4-7", ProviderApi.BEDROCK_CONVERSE),
            Triple(BedrockModels.AnthropicClaude56Opus, "claude-opus-5-6", ProviderApi.BEDROCK_CONVERSE),
            Triple(DeepSeekModels.DeepSeekV4_1Flash, "deepseek-flash", ProviderApi.OPENAI_COMPATIBLE_CHAT_COMPLETIONS),
        )
        routes.forEach { (definition, id, api) ->
            val route = assertNotNull(ModelCatalogue.find(id, api), "Missing profile for $id on $api")
            val fullOutput = assertNotNull(definition.maxOutputTokens, "Missing output limit for $id on $api")
            assertEquals(fullOutput, route.outputTokenLimit, "Output limit for $id on $api")
            assertEquals(definition.contextLength, route.maxInputTokens + fullOutput, "Shared context for $id on $api")
        }
    }

    private fun assertProfile(definition: LLModel, semanticId: String, api: ProviderApi) {
        val profile = assertNotNull(ModelCatalogue.find(semanticId, api), "Missing profile for ${definition.id} on $api")
        assertTrue(profile.maxInputTokens <= assertNotNull(definition.contextLength), "Input exceeds context for ${definition.id}")
        if (profile.kind == ModelKind.EMBEDDING) {
            assertEquals(0, profile.maxOutputTokens)
        } else {
            assertEquals(definition.maxOutputTokens, profile.outputTokenLimit, "Output limit for ${definition.id}")
        }
        assertEquals(
            LLMCapability.Vision.Image in definition.capabilities.orEmpty(),
            profile.supportsImages,
            "Image capability for ${definition.id}",
        )
        assertEquals(
            LLMCapability.Schema.JSON.Standard in definition.capabilities.orEmpty(),
            profile.structuredOutput,
            "Structured output for ${definition.id}",
        )
    }
}
