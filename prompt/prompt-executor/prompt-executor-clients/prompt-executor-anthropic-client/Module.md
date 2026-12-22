# Module prompt-executor-anthropic-client

A client implementation for executing prompts using Anthropic's Claude models with support for images, documents, and structured output.

### Overview

This module provides a client implementation for the Anthropic API, allowing you to execute prompts using Claude models.
It handles authentication, request formatting, response parsing, multimodal content encoding, and native structured output
(JSON Schema) specific to Anthropic's API requirements.

### Supported Models

### Claude Opus 5.5 and Sonnet 5.5

`AnthropicModels.Opus_5_5` and `Sonnet_5_5` support a 1,000,000-token context and 128,000 output tokens. Both support tools with automatic selection, vision, documents, structured output and prompt caching. They reject forced tool choice, assistant prefill and manual thinking budgets. The client omits custom sampling controls and validates thinking and tool-choice settings before sending requests.

Opus uses adaptive thinking with medium effort by default. Sonnet defaults to high effort and also accepts `additionalProperties["thinking"] = JsonObject(mapOf("type" to JsonPrimitive("between_tools")))` at high effort or below. This object accepts only `type`. Keep replayed thinking blocks and their conversation prefix unchanged.

See the [Opus specification](https://platform.claude.com/docs/en/models/opus-5-5/overview) and [Sonnet specification](https://platform.claude.com/docs/en/models/sonnet-5-5/overview).

### Claude Opus 5.6

`AnthropicModels.Opus_5_6` has the same limits, capabilities and request restrictions as Opus 5.5, including always-on adaptive thinking with medium effort by default. Input costs $4 and output costs $20 per million tokens. No other model can read its reasoning, so the client omits those blocks when a conversation moves to another model.

Keep the system prompt, tools and earlier messages unchanged while replaying its reasoning. The provider returns a 400 error if they differ from the request that produced it, including when a later request omits the tools. To disable tools for one turn, keep the definitions and set `LLMParams.ToolChoice.None`. `requestLLMWithoutTools` does this for every Claude model that supports tools.

The direct API requires 30-day data retention unless the organisation is approved for zero data retention. Vertex AI requires data sharing with Anthropic to be enabled for this model.

Structured output rejects schema keywords outside JSON Schema. Use `AnthropicStandardJsonSchemaGenerator`, which `executeStructured` selects by default. `AnthropicBasicJsonSchemaGenerator` writes `nullable` for nullable properties, and Opus 5.6 rejects that keyword. On the direct API and Vertex AI, a response that cannot match the schema has the finish reason `schema_enforcement_failed`. Check for it before parsing the output.

See the [Opus 5.6 specification](https://platform.claude.com/docs/en/models/opus-5-6/overview) and [migration guide](https://platform.claude.com/docs/en/models/opus-5-6/migration-guide).

### Prompt caching

Each request places automatic five-minute cache markers on the latest user or assistant content and at the end of the system prompt. The second marker keeps tools and system instructions cached when the message history is rewritten. Claude accepts four markers per request. Explicit markers count towards that limit, and the latest message takes the last free one. The client omits the automatic system marker when the system prompt already has an explicit marker or a one-hour marker follows it.

| Model              | Speed           | Context | Input Support     | Output Support                | Pricing (per 1M tokens) |
|--------------------|-----------------|---------|-------------------|-------------------------------|-------------------------|
| Claude Fable 5.1   | Moderate        | 1M      | Text, Images, PDF | Text, Tools, Structured (JSON)| See provider pricing    |
| Claude 3 Haiku     | Fast            | 200K    | Text, Images, PDF | Text, Tools                   | $0.25 / $1.25           |
| Claude Haiku 4.5   | Fastest         | 200K    | Text, Images, PDF | Text, Tools, Structured (JSON)| $1.00 / $5.00           |
| Claude Sonnet 4    | Fast            | 200K    | Text, Images, PDF | Text, Tools                   | $3.00 / $15.00          |
| Claude Sonnet 4.5  | Fast            | 200K    | Text, Images, PDF | Text, Tools, Structured (JSON)| $3.00 / $15.00          |
| Claude Sonnet 4.6  | Fast            | 200K    | Text, Images, PDF | Text, Tools, Structured (JSON)| $3.00 / $15.00          |
| Claude Sonnet 5    | Fast            | 1M      | Text, Images, PDF | Text, Tools, Structured (JSON)| $3.00 / $15.00          |
| Claude Opus 4      | Moderately fast | 200K    | Text, Images, PDF | Text, Tools                   | $15.00 / $75.00         |
| Claude Opus 4.1    | Moderately fast | 200K    | Text, Images, PDF | Text, Tools                   | $15.00 / $75.00         |
| Claude Opus 4.5    | Moderately fast | 200K    | Text, Images, PDF | Text, Tools, Structured (JSON)| $5.00 / $25.00          |
| Claude Opus 4.6    | Moderately fast | 200K    | Text, Images, PDF | Text, Tools, Structured (JSON)| $5.00 / $25.00          |

### Media Content Support

| Content Type | Supported Formats        | Max Size | Notes                                     |
|--------------|--------------------------|----------|-------------------------------------------|
| Images       | PNG, JPEG, WebP, GIF     | 5MB      | Base64 encoded or URL                     |
| Documents    | PDF (URL/local), TXT, MD | 5MB      | PDF passed directly, TXT/MD as plain text |
| Audio        | ❌ Not supported          | -        | -                                         |
| Video        | ❌ Not supported          | -        | -                                         |

**Document Support Details:**

- **PDF**: Supported via URL or local file (base64 encoded)
- **TXT/MD**: Read as plain text content
- **Other formats**: Not supported (HTML, CSV, XML, etc.)

### Using in your project

Add the dependency to your project:

```kotlin
dependencies {
    implementation("ai.koog.prompt:prompt-executor-anthropic-client:$version")
}
```

Configure the client with your API key:

```kotlin
val anthropicClient = AnthropicLLMClient(
    apiKey = "your-anthropic-api-key",
)
```

For Anthropic models served by Vertex AI, supply a pre-authenticated `KoogHttpClient` and an explicit model map:

```kotlin
val vertexClient = AnthropicVertexLLMClient(
    settings = AnthropicVertexClientSettings(
        projectId = "my-gcp-project",
        location = "europe-west1",
        modelVersionsMap = mapOf(
            AnthropicModels.Fable_5 to "claude-fable-5@20260701",
        ),
    ),
    httpClient = authenticatedVertexHttpClient,
)
```

The HTTP client must already provide Google authentication. The Vertex client sends Messages payloads through
`rawPredict` and `streamRawPredict` and does not add Anthropic API-key or version headers.

### Using in tests

For testing, you can use a mock implementation:

```kotlin
val mockAnthropicClient = MockAnthropicClient(
    responses = listOf("Mocked response 1", "Mocked response 2")
)
```

### Example of usage

```kotlin
suspend fun main() {
    val client = AnthropicLLMClient(
        apiKey = System.getenv("ANTHROPIC_API_KEY"),
    )

    // Text-only example
    val response = client.execute(
        prompt = prompt {
            system("You are helpful assistant")
            user("What time is it now?")
        },
        model = AnthropicModels.Opus_4_6
    )

    println(response)
}
```

### Multimodal Examples

```kotlin
// Image analysis
val imageResponse = client.execute(
    prompt = prompt {
        user {
            text("What do you see in this image?")
            image("/path/to/image.jpg")
        }
    },
    model = AnthropicModels.Opus_4_6
)

// PDF document processing
val pdfResponse = client.execute(
    prompt = prompt {
        user {
            text("Summarize this PDF document")
            document("/path/to/document.pdf")
        }
    },
    model = AnthropicModels.Opus_4_6
)

// PDF from URL
val pdfUrlResponse = client.execute(
    prompt = prompt {
        user {
            text("Analyze this research paper")
            document("https://example.com/paper.pdf")
        }
    },
    model = AnthropicModels.Opus_4_6
)

// Text file processing
val textResponse = client.execute(
    prompt = prompt {
        user {
            text("Review this markdown file")
            document("/path/to/readme.md")
        }
    },
    model = AnthropicModels.Opus_4_6
)

// Mixed content
val mixedResponse = client.execute(
    prompt = prompt {
        user {
            text("Compare this image with the PDF:")
            image("/path/to/chart.png")
            document("/path/to/report.pdf")
            text("What insights can you provide?")
        }
    },
    model = AnthropicModels.Opus_4_6
)
```
