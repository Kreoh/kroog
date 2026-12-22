package ai.koog.prompt.models

import ai.koog.prompt.provider.ProviderApi
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ModelCatalogueTest {
    @Test
    fun testExplicitPromptCachingCoversGpt56AndLaterOnOpenAIAndAzureResponses() {
        val responses = setOf(ProviderApi.OPENAI_RESPONSES, ProviderApi.AZURE_RESPONSES)
        val terra = assertNotNull(ModelCatalogue.find("gpt-6.1-terra"))
        assertEquals(responses, terra.explicitPromptCachingApis)
        assertEquals(ModelProviderApiCompatibility.Supported, terra.compatibility(ProviderApi.AZURE_RESPONSES))
        assertEquals(responses, assertNotNull(ModelCatalogue.find("gpt-5.6-luna")).explicitPromptCachingApis)
        // Bedrock and compatible routes are not OpenAI's own Responses API.
        assertEquals(setOf(ProviderApi.OPENAI_RESPONSES), assertNotNull(ModelCatalogue.find("gpt-6-astra")).explicitPromptCachingApis)
        listOf("gpt-5.5", "gpt-5.4", "gpt-5-mini", "gpt-4.1", "gpt-realtime").forEach { id ->
            assertTrue(assertNotNull(ModelCatalogue.find(id)).explicitPromptCachingApis.isEmpty(), id)
        }
    }

    @Test
    fun testCatalogueMatchesNormalisedBaselineAndProviderVerifiedGolden() {
        val expected = assertNotNull(
            javaClass.getResourceAsStream("/model-catalogue/model-catalogue.txt")
        ).bufferedReader().use { it.readText().trimEnd() }

        assertEquals(expected, ModelCatalogue.normalisedSnapshot())
    }

    @Test
    fun testCatalogueContainsEveryExpectedSemanticId() {
        assertEquals(expectedIds, ModelCatalogue.entries.map { it.id }.toSet())
        assertEquals(61, ModelCatalogue.entries.size)
        assertTrue(ModelCatalogue.validate(ModelCatalogue.entries).isEmpty())
    }

    @Test
    fun testGpt55ProProfileAndSnapshotAreAvailableForDirectResponses() {
        val api = ProviderApi.OPENAI_RESPONSES
        val profile = assertNotNull(ModelCatalogue.find("gpt-5.5-pro", api))
        assertEquals(profile, ModelCatalogue.find("gpt-5.5-pro-2026-04-23", api))
        assertEquals(ModelPublisher.OPENAI, profile.publisher)
        assertEquals(ModelKind.TEXT, profile.kind)
        assertEquals(922_000, profile.maxInputTokens)
        assertEquals(128_000, profile.maxOutputTokens)
        assertEquals(
            ReasoningSupport.Supported(
                ReasoningMode.CATEGORICAL,
                mapOf("medium" to 0.5, "high" to 0.9, "xhigh" to 1.0),
            ),
            profile.reasoning,
        )
        assertEquals(TemperatureSupport(1.0, 1.0, omittedProviderApis = setOf(api)), profile.temperature)
        assertEquals(
            setOf("text/plain", "image/jpeg", "image/png", "image/gif", "image/webp", "application/pdf"),
            profile.supportedMimeTypes,
        )
        assertTrue(profile.structuredOutput)
        assertTrue(profile.hostedExecution)
        assertEquals(setOf(api), profile.providerApis)
        assertEquals(ModelProviderApiCompatibility.Supported, profile.compatibility(api))
        val unverifiedApis = listOf(
            ProviderApi.AZURE_RESPONSES,
            ProviderApi.CODEX_RESPONSES,
            ProviderApi.OPENAI_COMPATIBLE_RESPONSES,
        )
        for (unverifiedApi in unverifiedApis) {
            assertEquals(ModelProviderApiCompatibility.Undeclared, profile.compatibility(unverifiedApi))
            assertEquals(null, ModelCatalogue.find(profile.id, unverifiedApi))
        }
    }

    @Test
    fun testAstraDeclaresVerifiedOpenAIResponsesCapabilities() {
        val astra = assertNotNull(ModelCatalogue.find("gpt-6-astra"))
        assertEquals(ModelPublisher.OPENAI, astra.publisher)
        assertEquals(ModelKind.TEXT, astra.kind)
        assertEquals(922_000, astra.maxInputTokens)
        assertEquals(128_000, astra.maxOutputTokens)
        assertEquals(
            setOf(
                ProviderApi.OPENAI_RESPONSES,
                ProviderApi.BEDROCK_CONVERSE,
                ProviderApi.OPENAI_COMPATIBLE_RESPONSES,
                ProviderApi.OPENAI_COMPATIBLE_CHAT_COMPLETIONS,
                ProviderApi.CODEX_RESPONSES
            ),
            astra.providerApis,
        )
        assertEquals(
            mapOf("low" to 0.2, "medium" to 0.4, "high" to 0.6, "xhigh" to 0.8, "max" to 1.0),
            (astra.reasoning as ReasoningSupport.Supported).efforts,
        )
        assertEquals(astra.providerApis, astra.temperature.omittedProviderApis)
        assertEquals(setOf("text/plain", "image/jpeg", "image/png", "image/gif", "image/webp"), astra.supportedMimeTypes)
        assertTrue(astra.structuredOutput)
        assertTrue(astra.hostedExecution)
        assertEquals(ModelProviderApiCompatibility.Undeclared, astra.compatibility(ProviderApi.AZURE_RESPONSES))
        assertEquals(ModelProviderApiCompatibility.Supported, astra.compatibility(ProviderApi.CODEX_RESPONSES))
    }

    @Test
    fun testNamedNewModelsRetainExactCapabilities() {
        val sonnet = assertNotNull(ModelCatalogue.find("claude-sonnet-5"))
        assertEquals(1_000_000, sonnet.maxInputTokens)
        assertEquals(128_000, sonnet.maxOutputTokens)
        assertTrue(sonnet.supportsImages)
        assertTrue(sonnet.structuredOutput)
        assertTrue(sonnet.hostedExecution)
        assertEquals(
            setOf(
                ProviderApi.VERTEX_ANTHROPIC_MESSAGES,
                ProviderApi.BEDROCK_ANTHROPIC_MESSAGES,
                ProviderApi.BEDROCK_CONVERSE,
            ),
            sonnet.providerApis,
        )
        assertEquals(
            mapOf(
                "off" to 0.0,
                "low" to 0.2,
                "medium" to 0.4,
                "high" to 0.6,
                "xhigh" to 0.8,
                "max" to 1.0,
            ),
            (sonnet.reasoning as ReasoningSupport.Supported).efforts,
        )

        val flashLite = assertNotNull(ModelCatalogue.find("gemini-3.1-flash-lite"))
        assertEquals(1_048_576, flashLite.maxInputTokens)
        assertEquals(65_535, flashLite.maxOutputTokens)
        assertEquals(
            mapOf("minimal" to 0.0, "low" to 0.25, "medium" to 0.5, "high" to 1.0),
            (flashLite.reasoning as ReasoningSupport.Supported).efforts,
        )
        assertEquals(
            setOf(ProviderApi.VERTEX_GEMINI_GENERATE_CONTENT),
            flashLite.providerApis,
        )
    }

    @Test
    fun testProviderVerifiedPostBaselineModelsRetainExactSemantics() {
        listOf("gemini-3.5-flash-lite", "gemini-3.6-flash").forEach { id ->
            val gemini = assertNotNull(ModelCatalogue.find(id))
            assertEquals(ModelPublisher.GOOGLE, gemini.publisher)
            assertEquals(1_048_576, gemini.maxInputTokens)
            assertEquals(65_536, gemini.maxOutputTokens)
            assertEquals(
                mapOf("minimal" to 0.0, "low" to 0.25, "medium" to 0.5, "high" to 1.0),
                (gemini.reasoning as ReasoningSupport.Supported).efforts,
            )
            assertEquals(
                setOf(ProviderApi.VERTEX_GEMINI_GENERATE_CONTENT),
                gemini.providerApis,
            )
            assertEquals(gemini.providerApis, gemini.temperature.omittedProviderApis)
            assertEquals(expectedGoogleMultimodalMimeTypes, gemini.supportedMimeTypes)
            assertTrue(gemini.structuredOutput)
            assertTrue(gemini.hostedExecution)
        }

        val gemini37 = assertNotNull(ModelCatalogue.find("gemini-3.7-flash"))
        assertEquals(ModelPublisher.GOOGLE, gemini37.publisher)
        assertEquals(1_048_576, gemini37.maxInputTokens)
        assertEquals(65_536, gemini37.maxOutputTokens)
        assertEquals(
            mapOf("low" to 0.0, "medium" to 0.5, "high" to 1.0),
            (gemini37.reasoning as ReasoningSupport.Supported).efforts,
        )
        assertEquals(
            setOf(ProviderApi.VERTEX_GEMINI_GENERATE_CONTENT),
            gemini37.providerApis,
        )
        assertEquals(gemini37.providerApis, gemini37.temperature.omittedProviderApis)
        assertEquals(expectedGoogleMultimodalMimeTypes, gemini37.supportedMimeTypes)
        assertTrue(gemini37.structuredOutput)
        assertTrue(gemini37.hostedExecution)

        val opus = assertNotNull(ModelCatalogue.find("claude-opus-5"))
        assertEquals(ModelPublisher.ANTHROPIC, opus.publisher)
        assertEquals(1_000_000, opus.maxInputTokens)
        assertEquals(128_000, opus.maxOutputTokens)
        assertEquals(
            mapOf(
                "off" to 0.0,
                "low" to 0.2,
                "medium" to 0.4,
                "high" to 0.6,
                "xhigh" to 0.8,
                "max" to 1.0,
            ),
            (opus.reasoning as ReasoningSupport.Supported).efforts,
        )
        assertEquals(
            setOf(
                ProviderApi.VERTEX_ANTHROPIC_MESSAGES,
                ProviderApi.BEDROCK_ANTHROPIC_MESSAGES,
                ProviderApi.BEDROCK_CONVERSE,
            ),
            opus.providerApis,
        )
        assertEquals(opus.providerApis, opus.temperature.omittedProviderApis)
        assertEquals(expectedMultimodalMimeTypes, opus.supportedMimeTypes)
        assertTrue(opus.structuredOutput)
        assertTrue(opus.hostedExecution)

        val fable = assertNotNull(ModelCatalogue.find("claude-fable-5-1"))
        assertEquals(ModelPublisher.ANTHROPIC, fable.publisher)
        assertEquals(1_000_000, fable.maxInputTokens)
        assertEquals(128_000, fable.maxOutputTokens)
        assertEquals(
            mapOf(
                "low" to 0.0,
                "medium" to 0.25,
                "high" to 0.5,
                "xhigh" to 0.75,
                "max" to 1.0,
            ),
            (fable.reasoning as ReasoningSupport.Supported).efforts,
        )
        assertEquals(
            setOf(
                ProviderApi.VERTEX_ANTHROPIC_MESSAGES,
                ProviderApi.BEDROCK_ANTHROPIC_MESSAGES,
                ProviderApi.BEDROCK_CONVERSE,
            ),
            fable.providerApis,
        )
        assertEquals(fable.providerApis, fable.temperature.omittedProviderApis)
        assertEquals(expectedMultimodalMimeTypes, fable.supportedMimeTypes)
        assertTrue(fable.structuredOutput)
        assertTrue(fable.hostedExecution)
    }

    @Test
    fun testAliasesAreExplicitAndCanonicalIdsResolve() {
        ModelCatalogue.entries.forEach { entry ->
            assertEquals(entry, ModelCatalogue.find(entry.id))
            entry.aliases.forEach { alias -> assertEquals(entry, ModelCatalogue.find(alias)) }
        }
        assertEquals(null, ModelCatalogue.find("unknown-model"))
    }

    @Test
    fun testValidationReportsDuplicateIdsAliasesAndAliasIdCollisions() {
        val base = ModelCatalogue.entries.first()
        val entries = listOf(
            base.copy(aliases = setOf("shared", "gpt-4.1-mini")),
            base.copy(aliases = setOf("shared")),
            ModelCatalogue.entries[1],
        )
        val kinds = ModelCatalogue.validate(entries).map { it.kind }.toSet()

        assertTrue(ModelCatalogueIssueKind.DUPLICATE_MODEL_ID in kinds)
        assertTrue(ModelCatalogueIssueKind.DUPLICATE_ALIAS in kinds)
        assertTrue(ModelCatalogueIssueKind.MODEL_ID_ALIAS_COLLISION in kinds)
    }

    @Test
    fun testValidationReportsLimitsEffortsTemperatureAndProviderContradictions() {
        val base = ModelCatalogue.entries.first()
        val invalidReasoning = ReasoningSupport.Supported(
            mode = ReasoningMode.TOKEN_BUDGET,
            efforts = mapOf("bad" to 1.5),
            minBudgetTokens = 10,
            maxBudgetTokens = 5,
        )
        val invalid = base.copy(
            maxInputTokens = 0,
            reasoning = invalidReasoning,
            temperature = TemperatureSupport(
                minimum = 2.0,
                maximum = 1.0,
                allowedReasoningEfforts = setOf("missing"),
                omittedProviderApis = setOf(ProviderApi.CODEX_RESPONSES),
            ),
            providerApis = setOf(ProviderApi.OPENAI_EMBEDDINGS),
        )
        val kinds = ModelCatalogue.validate(listOf(invalid)).map { it.kind }.toSet()

        assertTrue(ModelCatalogueIssueKind.INVALID_TOKEN_LIMIT in kinds)
        assertTrue(ModelCatalogueIssueKind.INVALID_REASONING in kinds)
        assertTrue(ModelCatalogueIssueKind.INVALID_REASONING_EFFORT in kinds)
        assertTrue(ModelCatalogueIssueKind.INVALID_TEMPERATURE in kinds)
        assertTrue(ModelCatalogueIssueKind.TEMPERATURE_PROVIDER_CONTRADICTION in kinds)
        assertTrue(ModelCatalogueIssueKind.PROVIDER_API_CONTRADICTION in kinds)
    }

    @Test
    fun testDeepSeekAzureRouteIsExplicitlyUnavailableWithoutResponsesEvidence() {
        val deepSeek = assertNotNull(ModelCatalogue.find("deepseek-3.2"))

        assertEquals(
            ModelProviderApiCompatibility.Unsupported(
                ModelProviderApiUnsupportedReason.MODEL_SUPPORT_NOT_ESTABLISHED
            ),
            deepSeek.compatibility(ProviderApi.AZURE_RESPONSES),
        )
        assertFalse(ProviderApi.OPENAI_COMPATIBLE_CHAT_COMPLETIONS in deepSeek.providerApis)
        assertEquals(
            ModelProviderApiCompatibility.Undeclared,
            deepSeek.compatibility(ProviderApi.OPENAI_COMPATIBLE_CHAT_COMPLETIONS),
        )
    }

    @Test
    fun testValidationRejectsProviderApiMarkedSupportedAndUnsupported() {
        val base = ModelCatalogue.entries.first()
        val invalid = base.copy(
            unsupportedProviderApis = mapOf(
                ProviderApi.OPENAI_RESPONSES to
                    ModelProviderApiUnsupportedReason.MODEL_SUPPORT_NOT_ESTABLISHED
            )
        )

        assertTrue(
            ModelCatalogue.validate(listOf(invalid)).any {
                it.kind == ModelCatalogueIssueKind.PROVIDER_API_SUPPORT_CONTRADICTION
            }
        )
    }

    @Test
    fun testValidationReportsUnsatisfiedExecutionRequirement() {
        val invalid = ModelCatalogue.entries.first().copy(
            providerApis = setOf(ProviderApi.OPENAI_COMPATIBLE_CHAT_COMPLETIONS),
            hostedExecution = true,
        )

        assertTrue(
            ModelCatalogue.validate(listOf(invalid)).any {
                it.kind == ModelCatalogueIssueKind.EXECUTION_REQUIREMENT_CONTRADICTION
            }
        )
    }

    @Test
    fun testNonGenerativeModelsDoNotDeclareTextCapabilities() {
        ModelCatalogue.entries.filter { it.kind != ModelKind.TEXT }.forEach { entry ->
            assertFalse(entry.structuredOutput)
            assertFalse(entry.hostedExecution)
        }
    }

    private companion object {
        val expectedMultimodalMimeTypes = setOf(
            "text/plain",
            "image/jpeg",
            "image/png",
            "image/gif",
            "image/webp",
            "application/pdf",
        )
        val expectedGoogleMultimodalMimeTypes = setOf(
            "image/png",
            "image/jpeg",
            "image/webp",
            "image/heic",
            "image/heif",
            "application/pdf",
            "text/plain",
            "audio/x-aac",
            "audio/flac",
            "audio/m4a",
            "audio/mp3",
            "audio/mp4",
            "audio/mpga",
            "audio/mpeg",
            "audio/ogg",
            "audio/pcm",
            "audio/wav",
            "audio/webm",
            "video/x-flv",
            "video/quicktime",
            "video/mpeg",
            "video/mpegs",
            "video/mpg",
            "video/mp4",
            "video/webm",
            "video/wmv",
            "video/3gpp",
        )

        val expectedIds = setOf(
            "gpt-4.1",
            "gpt-4.1-mini",
            "gpt-4.1-nano",
            "gpt-5",
            "gpt-5.1",
            "gpt-5.2",
            "gpt-5.4",
            "gpt-5.4-mini",
            "gpt-5.4-nano",
            "gpt-5.5",
            "gpt-5.5-pro",
            "gpt-5.6-sol",
            "gpt-5.6-terra",
            "gpt-5.6-luna",
            "gpt-6-astra",
            "gpt-6-sol",
            "gpt-6-luna",
            "gpt-6.1-sol",
            "gpt-6.1-terra",
            "gpt-6.2-astra",
            "gpt-6.2-sol",
            "gpt-6.3-astra",
            "claude-opus-5-5",
            "claude-opus-5-6",
            "claude-sonnet-5-5",
            "gemini-3.8-flash",
            "gemini-4-argon",
            "gemini-4-carbon",
            "gemini-4-hydrogen",
            "gemini-4-neon",
            "deepseek-flash",
            "deepseek-v4-pro",
            "gemma-4-31b",
            "gemma-4-26b-a4b",
            "gemma-4-e2b",
            "nova-2-multimodal-embeddings",
            "gpt-5-mini",
            "gpt-5-nano",
            "claude-4.5-haiku",
            "claude-4.6-sonnet",
            "claude-4.6-opus",
            "claude-4.7-opus",
            "claude-4.8-opus",
            "claude-fable-5",
            "claude-fable-5-1",
            "claude-fable-5-2",
            "claude-sonnet-5",
            "claude-opus-5",
            "deepseek-3.2",
            "gemini-2.5-pro",
            "gemini-2.5-flash",
            "gemini-3.1-pro",
            "gemini-3.1-flash-lite",
            "gemini-3.5-flash",
            "gemini-3.5-flash-lite",
            "gemini-3.6-flash",
            "gemini-3.7-flash",
            "gemini-3-flash",
            "text-embedding-3-large",
            "gpt-realtime",
            "gpt-realtime-whisper",
        )
    }
}
