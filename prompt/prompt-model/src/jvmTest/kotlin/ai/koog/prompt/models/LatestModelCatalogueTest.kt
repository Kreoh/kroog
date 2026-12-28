package ai.koog.prompt.models

import ai.koog.prompt.provider.HostedExecutionAcceptance
import ai.koog.prompt.provider.HostedExecutionAcceptanceUnsupportedReason
import ai.koog.prompt.provider.ProviderApi
import ai.koog.prompt.provider.ProviderCapabilityMatrix
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LatestModelCatalogueTest {
    @Test
    fun testDefaultCompactionThresholdsResolveIndependentlyOfProviderCapacity() {
        val expected = mapOf(
            "gpt-6.3-astra" to 244_800,
            "gpt-6.2-sol" to 450_000,
            "gpt-6.1-terra" to 450_000,
            "gpt-6-luna" to 244_800,
            "gpt-5.6-terra" to 244_800,
            "claude-opus-5-6" to 367_000,
            "claude-opus-4-7" to 367_000,
            "claude-sonnet-4-6" to 167_000,
            "gemini-4-neon" to 256_018,
            "gemini-4-hydrogen" to 256_018,
            "deepseek-v4.1-flash" to 256_018,
            "kimi-k3.1-pro" to 256_018,
            "glm-5.3-flash" to 256_018,
        )
        expected.forEach { (model, threshold) ->
            assertEquals(threshold, ModelCatalogue.compactionThresholdTokens(model), model)
        }
        assertEquals(256_018, ModelCatalogue.compactionThresholdTokens("deepseek-v4-flash-vision-exp"))
        assertNull(ModelCatalogue.compactionThresholdTokens("text-embedding-3-large"))
        assertNull(ModelCatalogue.compactionThresholdTokens("unknown-model"))
        assertNull(ModelCatalogue.find("kimi-k3.1-pro", ProviderApi.OPENAI_RESPONSES))
        assertNull(ModelCatalogue.find("glm-5.3-flash", ProviderApi.OPENAI_RESPONSES))
    }

    @Test
    fun testClaudeSharedContextReservesTheServingRouteOutputBudget() {
        val opus47 = assertNotNull(ModelCatalogue.find("claude-opus-4-7"))
        val opus56 = assertNotNull(ModelCatalogue.find("claude-opus-5-6"))
        val vertexSonnet = assertNotNull(ModelCatalogue.find("claude-sonnet-4-6", ProviderApi.VERTEX_ANTHROPIC_MESSAGES))
        listOf(opus47, opus56, vertexSonnet).forEach { profile ->
            assertEquals(872_000, profile.maxInputTokens)
            assertEquals(128_000, profile.maxOutputTokens)
            assertEquals(1_000_000, profile.maxInputTokens + profile.maxOutputTokens)
        }
        listOf(ProviderApi.BEDROCK_ANTHROPIC_MESSAGES, ProviderApi.BEDROCK_CONVERSE).forEach { api ->
            val bedrockSonnet = assertNotNull(ModelCatalogue.find("claude-sonnet-4-6", api))
            assertEquals(936_000, bedrockSonnet.maxInputTokens)
            assertEquals(64_000, bedrockSonnet.maxOutputTokens)
            assertEquals(1_000_000, bedrockSonnet.maxInputTokens + bedrockSonnet.maxOutputTokens)
        }
    }

    @Test
    fun testLatestModelsResolveWithoutProviderClientRegistration() {
        val ids = setOf(
            "gpt-6-sol", "gpt-6-luna", "gpt-6.1-sol",
            "claude-opus-5-5", "claude-opus-5-6", "claude-sonnet-5-5", "gemini-3.8-flash",
            "deepseek-flash", "deepseek-v4-pro",
            "gemma-4-31b", "gemma-4-26b-a4b", "gemma-4-e2b",
            "nova-2-multimodal-embeddings",
        )
        ids.forEach { id -> assertNotNull(ModelCatalogue.find(id), "Missing semantic profile: $id") }
        assertNull(ModelCatalogue.find("gpt-6-terra"))
        assertNull(ModelCatalogue.find("gpt-6.1-luna"))
        assertNotNull(ModelCatalogue.find("gpt-6.1-terra"))
    }

    @Test
    fun testSolAndLunaRetainInputBudgetAndConditionalSampling() {
        listOf("gpt-6-sol", "gpt-6-luna").forEach { id ->
            val model = assertNotNull(ModelCatalogue.find(id))
            assertEquals(ModelPublisher.OPENAI, model.publisher)
            assertEquals(922_000, model.maxInputTokens)
            assertEquals(128_000, model.maxOutputTokens)
            assertEquals(setOf("none", "low", "medium", "high", "xhigh", "max"), efforts(model))
            assertEquals(setOf("none"), model.temperature.allowedReasoningEfforts)
            assertEquals(setOf(ProviderApi.OPENAI_RESPONSES, ProviderApi.CODEX_RESPONSES), model.providerApis)
            assertTrue(model.supportsImages)
            assertTrue(model.structuredOutput)
            assertTrue(model.hostedExecution)
        }
    }

    @Test
    fun testSol61HasMandatoryReasoningAndNoSampling() {
        val model = assertNotNull(ModelCatalogue.find("gpt-6.1-sol"))
        assertEquals(922_000, model.maxInputTokens)
        assertEquals(128_000, model.maxOutputTokens)
        assertEquals(setOf("low", "medium", "high", "xhigh", "max"), efforts(model))
        assertEquals(setOf(ProviderApi.OPENAI_RESPONSES, ProviderApi.CODEX_RESPONSES), model.providerApis)
        assertEquals(model.providerApis, model.temperature.omittedProviderApis)
        assertTrue(model.supportsImages)
        assertTrue(model.structuredOutput)
        assertTrue(model.hostedExecution)
        assertEquals(ModelProviderApiCompatibility.Supported, model.compatibility(ProviderApi.CODEX_RESPONSES))
        assertEquals(ModelProviderApiCompatibility.Undeclared, model.compatibility(ProviderApi.AZURE_RESPONSES))
    }

    @Test
    fun testClaudeProfilesWithMandatoryThinking() {
        listOf("claude-opus-5-5", "claude-opus-5-6", "claude-sonnet-5-5", "claude-fable-5-2").forEach { id ->
            val model = assertNotNull(ModelCatalogue.find(id))
            assertEquals(ModelPublisher.ANTHROPIC, model.publisher)
            assertEquals(if (id == "claude-opus-5-6") 872_000L else 1_000_000L, model.maxInputTokens)
            assertEquals(128_000, model.maxOutputTokens)
            assertEquals(setOf("low", "medium", "high", "xhigh", "max"), efforts(model))
            assertEquals(
                setOf(ProviderApi.VERTEX_ANTHROPIC_MESSAGES, ProviderApi.BEDROCK_ANTHROPIC_MESSAGES, ProviderApi.BEDROCK_CONVERSE),
                model.providerApis - ProviderApi.ANTHROPIC_MESSAGES,
            )
            assertEquals(model.providerApis, model.temperature.omittedProviderApis)
            assertTrue("application/pdf" in model.supportedMimeTypes)
            assertTrue(model.supportsImages)
            assertTrue(model.structuredOutput)
            assertTrue(model.hostedExecution)
        }
    }

    @Test
    fun testGemini38RetainsMultimodalProfileAndExactThinkingLevels() {
        val model = assertNotNull(ModelCatalogue.find("gemini-3.8-flash"))
        val previous = assertNotNull(ModelCatalogue.find("gemini-3.7-flash"))
        assertEquals(ModelPublisher.GOOGLE, model.publisher)
        assertEquals(1_048_576, model.maxInputTokens)
        assertEquals(65_536, model.maxOutputTokens)
        assertEquals(setOf("low", "medium", "high"), efforts(model))
        assertEquals(previous.supportedMimeTypes, model.supportedMimeTypes)
        assertEquals(previous.temperature, model.temperature)
        assertEquals(previous.providerApis, model.providerApis)
        assertTrue(model.structuredOutput)
        assertTrue(model.hostedExecution)
    }

    @Test
    fun testDeepSeekAliasesResolveToFlashWithImagesWhileProStaysTextOnly() {
        val flash = assertNotNull(ModelCatalogue.find("deepseek-flash"))
        listOf("deepseek-v4-flash", "deepseek-v4-flash-vision-exp", "deepseek-v4.1-flash").forEach { alias ->
            assertEquals(flash, ModelCatalogue.find(alias))
        }
        val pro = assertNotNull(ModelCatalogue.find("deepseek-v4-pro"))
        listOf(flash, pro).forEach { model ->
            assertEquals(ModelPublisher.DEEPSEEK, model.publisher)
            assertEquals(655_360, model.maxInputTokens)
            assertEquals(393_216, model.maxOutputTokens)
            assertEquals(1_048_576, model.maxInputTokens + model.maxOutputTokens)
            assertEquals(setOf("none", "low", "high", "max"), efforts(model))
            assertEquals(setOf("none"), model.temperature.allowedReasoningEfforts)
            assertEquals(setOf(ProviderApi.OPENAI_COMPATIBLE_CHAT_COMPLETIONS, ProviderApi.OPENAI_COMPATIBLE_RESPONSES), model.providerApis)
            assertFalse(model.hostedExecution)
            assertTrue(model.structuredOutput)
        }
        assertTrue(flash.supportsImages)
        assertEquals(setOf("text/plain"), pro.supportedMimeTypes)
        assertEquals(ModelProviderApiCompatibility.Undeclared, flash.compatibility(ProviderApi.BEDROCK_CONVERSE))
    }

    @Test
    fun testGemmaProfilesOnlyDeclareMantleAndPreserveUnknownOutputLimit() {
        mapOf("gemma-4-31b" to 256_000L, "gemma-4-26b-a4b" to 256_000L, "gemma-4-e2b" to 128_000L)
            .forEach { (id, input) ->
                val model = assertNotNull(ModelCatalogue.find(id))
                assertEquals(ModelPublisher.GOOGLE, model.publisher)
                assertEquals(input, model.maxInputTokens)
                assertEquals(0, model.maxOutputTokens)
                assertNull(model.outputTokenLimit)
                assertEquals(setOf("none", "high"), efforts(model))
                assertEquals(setOf(ProviderApi.OPENAI_COMPATIBLE_RESPONSES, ProviderApi.OPENAI_COMPATIBLE_CHAT_COMPLETIONS), model.providerApis)
                assertTrue(model.supportsImages)
                assertFalse(model.structuredOutput)
                assertFalse(model.hostedExecution)
                assertEquals(
                    ModelProviderApiCompatibility.Unsupported(ModelProviderApiUnsupportedReason.MODEL_API_NOT_SUPPORTED),
                    model.compatibility(ProviderApi.BEDROCK_CONVERSE),
                )
                assertNull(ModelCatalogue.find(id, ProviderApi.BEDROCK_CONVERSE))
                assertNotNull(ModelCatalogue.find(id, ProviderApi.OPENAI_COMPATIBLE_RESPONSES))
            }
        assertEquals(128_000, assertNotNull(ModelCatalogue.find("gpt-6.1-sol")).outputTokenLimit)
    }

    @Test
    fun testNovaDeclaresTextEmbeddingOnRuntimeWithoutGenerationCapabilities() {
        val model = assertNotNull(ModelCatalogue.find("nova-2-multimodal-embeddings"))
        assertEquals(ModelPublisher.AMAZON, model.publisher)
        assertEquals(ModelKind.EMBEDDING, model.kind)
        assertEquals(setOf(ProviderApi.BEDROCK_EMBEDDINGS), model.providerApis)
        assertEquals(8_192, model.maxInputTokens)
        assertEquals(0, model.maxOutputTokens)
        assertEquals(0, model.outputTokenLimit)
        assertEquals(ReasoningSupport.Unsupported, model.reasoning)
        assertEquals(setOf("text/plain"), model.supportedMimeTypes)
        assertFalse(model.supportsImages)
        assertFalse(model.structuredOutput)
        assertFalse(model.hostedExecution)
        assertNull(ModelCatalogue.find(model.id, ProviderApi.BEDROCK_CONVERSE))
    }

    @Test
    fun testAstraProviderProfilesDoNotAdvertiseRuntimeStructuredOutputOrMantleHostedExecution() {
        val semantic = assertNotNull(ModelCatalogue.find("gpt-6-astra"))
        val openAi = assertNotNull(ModelCatalogue.find(semantic.id, ProviderApi.OPENAI_RESPONSES))
        val runtime = assertNotNull(ModelCatalogue.find(semantic.id, ProviderApi.BEDROCK_CONVERSE))
        val mantle = assertNotNull(ModelCatalogue.find(semantic.id, ProviderApi.OPENAI_COMPATIBLE_RESPONSES))
        assertTrue(openAi.structuredOutput)
        assertTrue(openAi.hostedExecution)
        assertFalse(runtime.structuredOutput)
        assertFalse(runtime.hostedExecution)
        assertTrue(mantle.structuredOutput)
        assertFalse(mantle.hostedExecution)
        assertEquals(semantic.maxInputTokens, runtime.maxInputTokens)
        assertEquals(semantic.maxOutputTokens, mantle.maxOutputTokens)
        assertEquals(semantic.providerApis, semantic.temperature.omittedProviderApis)
        listOf(runtime, mantle).forEach { model ->
            assertEquals(
                HostedExecutionAcceptance.Unsupported(HostedExecutionAcceptanceUnsupportedReason.MODEL_DOES_NOT_SUPPORT_HOSTED_EXECUTION),
                ProviderCapabilityMatrix.acceptHostedExecution(
                    if (model === runtime) ProviderApi.BEDROCK_CONVERSE else ProviderApi.OPENAI_COMPATIBLE_RESPONSES,
                    model.id,
                ),
            )
            assertTrue(ModelCatalogue.validate(listOf(model)).isEmpty())
        }
        assertNull(ModelCatalogue.find(semantic.id, ProviderApi.AZURE_RESPONSES))
        assertNull(ModelCatalogue.find("unknown-model", ProviderApi.OPENAI_RESPONSES))
        // Provider-aware lookups must not mutate the canonical profile.
        assertEquals(openAi, ModelCatalogue.find(semantic.id))
    }

    @Test
    fun testProviderLookupResolvesAliasesAndRejectsMismatchedRoutes() {
        val flash = assertNotNull(ModelCatalogue.find("deepseek-v4-flash", ProviderApi.OPENAI_COMPATIBLE_CHAT_COMPLETIONS))
        assertEquals("deepseek-flash", flash.id)
        assertNull(ModelCatalogue.find(flash.id, ProviderApi.BEDROCK_CONVERSE))
        assertNull(ModelCatalogue.find("deepseek-3.2", ProviderApi.AZURE_RESPONSES))
        assertTrue(ModelCatalogue.validate(ModelCatalogue.entries).isEmpty())
    }

    @Test
    fun testCodexProfilesPreserveRouteSpecificBudgetsAndCapabilities() {
        val ids = listOf(
            "gpt-6.3-astra",
            "gpt-6.1-sol",
            "gpt-6.1-terra",
            "gpt-6-astra",
            "gpt-6-sol",
            "gpt-6-luna",
            "gpt-5.6-sol",
            "gpt-5.6-terra",
            "gpt-5.6-luna"
        )
        ids.forEach { id ->
            val semantic = assertNotNull(ModelCatalogue.find(id))
            val route = assertNotNull(ModelCatalogue.find(id, ProviderApi.CODEX_RESPONSES))
            assertEquals(setOf("low", "medium", "high", "xhigh", "max"), efforts(route))
            assertEquals(if (id.startsWith("gpt-6.1-")) 500_000L else 272_000L, route.maxInputTokens)
            assertEquals(0, route.maxOutputTokens)
            assertNull(route.outputTokenLimit)
            assertEquals(setOf(ProviderApi.CODEX_RESPONSES), route.temperature.omittedProviderApis)
            assertEquals(1.0, route.temperature.minimum)
            assertEquals(1.0, route.temperature.maximum)
            assertFalse(route.hostedExecution)
            assertTrue(route.supportsImages)
            assertTrue(route.structuredOutput)
            assertEquals(semantic, ModelCatalogue.find(id))
            assertTrue(ModelCatalogue.validate(listOf(route)).isEmpty())
        }
    }

    @Test
    fun testHistoricalCodexRoutesDoNotInheritCurrentModelBudgets() {
        listOf("gpt-5.4", "gpt-5.5").forEach { id ->
            val semantic = assertNotNull(ModelCatalogue.find(id))
            val route = assertNotNull(ModelCatalogue.find(id, ProviderApi.CODEX_RESPONSES))
            assertEquals(semantic.maxInputTokens, route.maxInputTokens)
            assertEquals(semantic.maxOutputTokens, route.maxOutputTokens)
            assertEquals(semantic.reasoning, route.reasoning)
            assertEquals(semantic.temperature, route.temperature)
            assertFalse(route.hostedExecution)
        }
    }

    @Test
    fun testTerra61PreservesApiReasoningAndDeclaresAzureResponsesSupport() {
        val model = assertNotNull(ModelCatalogue.find("gpt-6.1-terra", ProviderApi.OPENAI_RESPONSES))
        assertEquals(922_000, model.maxInputTokens)
        assertEquals(128_000, model.maxOutputTokens)
        assertEquals(setOf("none", "low", "medium", "high", "xhigh", "max"), efforts(model))
        assertEquals(setOf("none"), model.temperature.allowedReasoningEfforts)
        assertTrue(model.hostedExecution)
        val azure = assertNotNull(ModelCatalogue.find(model.id, ProviderApi.AZURE_RESPONSES))
        assertEquals(model.maxInputTokens, azure.maxInputTokens)
        assertEquals(model.supportedMimeTypes, azure.supportedMimeTypes)
        assertEquals(efforts(model), efforts(azure))
        assertTrue(ProviderApi.AZURE_RESPONSES in azure.explicitPromptCachingApis)
        assertEquals(setOf(ProviderApi.OPENAI_RESPONSES, ProviderApi.AZURE_RESPONSES, ProviderApi.CODEX_RESPONSES), model.providerApis)
        assertNull(ModelCatalogue.find(model.id, ProviderApi.BEDROCK_CONVERSE))
    }

    @Test
    fun testArgonReservesUnaryOutputWithinSharedContext() {
        val model = assertNotNull(ModelCatalogue.find("gemini-4-argon", ProviderApi.VERTEX_GEMINI_GENERATE_CONTENT))
        assertEquals(ModelPublisher.GOOGLE, model.publisher)
        assertEquals(1_015_808, model.maxInputTokens)
        assertEquals(32_768, model.maxOutputTokens)
        assertEquals(1_048_576, model.maxInputTokens + model.maxOutputTokens)
        assertEquals(setOf("low", "medium", "high"), efforts(model))
        assertEquals(model.providerApis, model.temperature.omittedProviderApis)
        assertEquals(ModelCatalogue.find("gemini-3.8-flash")!!.supportedMimeTypes, model.supportedMimeTypes)
        assertTrue(model.structuredOutput)
        assertTrue(model.hostedExecution)
        assertNull(ModelCatalogue.find(model.id, ProviderApi.OPENAI_RESPONSES))
    }

    @Test
    fun testGpt62RouteProfiles() {
        for ((id, context) in mapOf("gpt-6.2-astra" to 272_000L, "gpt-6.2-sol" to 500_000L)) {
            val model = assertNotNull(ModelCatalogue.find(id))
            val responses = setOf(ProviderApi.OPENAI_RESPONSES, ProviderApi.AZURE_RESPONSES)
            assertEquals(922_000, model.maxInputTokens)
            assertEquals(128_000, model.maxOutputTokens)
            assertEquals(setOf("low", "medium", "high", "xhigh", "max"), efforts(model))
            assertEquals(model.providerApis, model.temperature.omittedProviderApis)
            assertEquals(responses, model.explicitPromptCachingApis)
            for (api in responses) {
                val route = assertNotNull(ModelCatalogue.find(id, api))
                assertTrue(route.structuredOutput)
                assertTrue(route.hostedExecution)
            }
            val codex = assertNotNull(ModelCatalogue.find(id, ProviderApi.CODEX_RESPONSES))
            assertEquals(context, codex.maxInputTokens)
            assertNull(codex.outputTokenLimit)
            assertFalse(codex.hostedExecution)
            val converse = assertNotNull(ModelCatalogue.find(id, ProviderApi.BEDROCK_CONVERSE))
            assertTrue(converse.forStreaming().structuredOutput)
            assertTrue(converse.structuredOutput)
            assertFalse(converse.hostedExecution)
            for (api in listOf(ProviderApi.OPENAI_COMPATIBLE_RESPONSES, ProviderApi.OPENAI_COMPATIBLE_CHAT_COMPLETIONS)) {
                val mantle = assertNotNull(ModelCatalogue.find(id, api))
                assertTrue(mantle.structuredOutput)
                assertFalse(mantle.hostedExecution)
            }
            assertNull(ModelCatalogue.find(id, ProviderApi.VERTEX_GEMINI_GENERATE_CONTENT))
        }
    }

    @Test
    fun testGpt63AstraRouteProfiles() {
        val id = "gpt-6.3-astra"
        val model = assertNotNull(ModelCatalogue.find(id))
        assertEquals(ModelPublisher.OPENAI, model.publisher)
        assertEquals(922_000, model.maxInputTokens)
        assertEquals(128_000, model.maxOutputTokens)
        assertEquals(setOf("low", "medium", "high", "xhigh", "max"), efforts(model))
        assertEquals(model.providerApis, model.temperature.omittedProviderApis)
        val visual = setOf("text/plain", "image/jpeg", "image/png", "image/gif", "image/webp")
        val withAudio = visual + setOf("audio/wav", "audio/mpeg", "audio/mp4", "audio/webm", "audio/ogg")
        assertEquals(withAudio, model.supportedMimeTypes)
        assertEquals(setOf(ProviderApi.OPENAI_RESPONSES), model.explicitPromptCachingApis)

        val responses = assertNotNull(ModelCatalogue.find(id, ProviderApi.OPENAI_RESPONSES))
        assertEquals(withAudio, responses.supportedMimeTypes)
        assertTrue(responses.structuredOutput)
        assertTrue(responses.hostedExecution)
        assertTrue(ModelCatalogue.supportsHostedShell(id, ProviderApi.OPENAI_RESPONSES))
        val codex = assertNotNull(ModelCatalogue.find(id, ProviderApi.CODEX_RESPONSES))
        assertEquals(withAudio, codex.supportedMimeTypes)
        assertEquals(272_000, codex.maxInputTokens)
        assertNull(codex.outputTokenLimit)
        assertFalse(codex.hostedExecution)
        val converse = assertNotNull(ModelCatalogue.find(id, ProviderApi.BEDROCK_CONVERSE))
        assertEquals(visual, converse.supportedMimeTypes)
        assertTrue(converse.structuredOutput)
        assertTrue(converse.forStreaming().structuredOutput)
        assertFalse(converse.hostedExecution)
        // Bedrock Mantle serves the OpenAI-compatible routes; GPT-6.3 Astra has not been verified there.
        for (api in listOf(
            ProviderApi.AZURE_RESPONSES,
            ProviderApi.OPENAI_COMPATIBLE_RESPONSES,
            ProviderApi.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
        )) {
            assertEquals(
                ModelProviderApiCompatibility.Unsupported(ModelProviderApiUnsupportedReason.MODEL_SUPPORT_NOT_ESTABLISHED),
                model.compatibility(api),
            )
            assertNull(ModelCatalogue.find(id, api))
        }
        assertEquals(ModelProviderApiCompatibility.Undeclared, model.compatibility(ProviderApi.VERTEX_GEMINI_GENERATE_CONTENT))
        assertNull(ModelCatalogue.find(id, ProviderApi.VERTEX_GEMINI_GENERATE_CONTENT))
    }

    @Test
    fun testGemini4VertexUnaryBudgetsAndThinkingLevels() {
        val api = ProviderApi.VERTEX_GEMINI_GENERATE_CONTENT
        for ((id, output) in mapOf("gemini-4-carbon" to 32_768L, "gemini-4-hydrogen" to 65_536L, "gemini-4-neon" to 65_536L)) {
            val profile = assertNotNull(ModelCatalogue.find(id, api))
            assertEquals(1_048_576 - output, profile.maxInputTokens)
            assertEquals(output, profile.maxOutputTokens)
            val stream = profile.forStreaming()
            assertEquals(65_536L, stream.maxOutputTokens)
            assertEquals(1_048_576L, stream.maxInputTokens + stream.maxOutputTokens)
            assertEquals(
                ModelProviderApiCompatibility.Unsupported(ModelProviderApiUnsupportedReason.MODEL_SUPPORT_NOT_ESTABLISHED),
                profile.compatibility(ProviderApi.GEMINI_GENERATE_CONTENT)
            )
            assertNull(ModelCatalogue.find(id, ProviderApi.GEMINI_GENERATE_CONTENT))
            val levels = setOf("low", "medium", "high")
            assertEquals(if (id == "gemini-4-carbon") levels else levels + "xhigh", efforts(profile))
            assertEquals(setOf(api), profile.temperature.omittedProviderApis)
            assertTrue("application/vnd.oasis.opendocument.text" in profile.supportedMimeTypes)
            assertTrue(profile.structuredOutput)
            assertTrue(profile.hostedExecution)
            assertNull(ModelCatalogue.find(id, ProviderApi.OPENAI_RESPONSES))
        }
    }

    @Test
    fun testClaudeDirectMessagesRoute() {
        for (id in listOf("claude-fable-5-2", "claude-opus-5-6")) {
            val direct = assertNotNull(ModelCatalogue.find(id, ProviderApi.ANTHROPIC_MESSAGES))
            assertEquals(128_000L, direct.maxOutputTokens)
            assertTrue(ProviderApi.ANTHROPIC_MESSAGES in direct.temperature.omittedProviderApis)
            assertTrue(direct.structuredOutput)
            assertFalse(direct.hostedExecution)
            assertNull(ModelCatalogue.find(direct.id, ProviderApi.GEMINI_GENERATE_CONTENT))
        }
    }

    private fun efforts(model: ModelCatalogueEntry): Set<String> =
        (model.reasoning as ReasoningSupport.Supported).efforts.keys
}
