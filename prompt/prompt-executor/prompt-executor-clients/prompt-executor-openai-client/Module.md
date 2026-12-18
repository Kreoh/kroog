# Module prompt-executor-openai-client

Chat Completions and Responses usage maps `cached_tokens` to `ResponseMetaInfo.cacheReadTokensCount`
and `cache_write_tokens` to `cacheWriteTokensCount`, including streamed responses and Azure routes.
Both counts are subsets of input tokens. Missing counts remain `null`; reported zero values remain zero.
Cache writes must be priced separately when the provider charges a different rate.

A client implementation for executing prompts using OpenAI's GPT models with support for images, audio, and custom
parameters. Includes support for both Chat Completions and Responses APIs.

### Overview

This module provides a client implementation for the OpenAI API, allowing you to execute prompts using GPT models. It
handles authentication, request formatting, response parsing, and multimodal content encoding specific to OpenAI's API
requirements.

### Supported Models

### GPT-6.3 Astra

Select `OpenAIModels.Chat.GPT6_3Astra` for a 1,050,000-token context window, up to 922,000 input tokens and up to 128,000 output tokens. It defaults to Responses for tool calling, and explicit Chat Completions supports text generation. Reasoning efforts are `LOW`, `MEDIUM` (the provider default), `HIGH`, `XHIGH` and `MAX`; `NONE` and `MINIMAL` are rejected. Sampling controls and output log probabilities are omitted. Responses supports strict JSON Schema, encrypted reasoning replay and the hosted shell. The OpenAI API also accepts audio input on Responses, but this client has no Responses audio path, so Kroog declares text and image input only. Azure and Codex availability is not established. [Model page](https://developers.openai.com/api/docs/models/gpt-6.3-astra)

### GPT-6.2 Astra and Sol

Select `OpenAIModels.Chat.GPT6_2Astra` or `OpenAIModels.Chat.GPT6_2Sol` for a 1,050,000-token context window
and up to 128,000 output tokens. Both default to Responses for tool calling. Explicit Chat Completions supports
text generation. Both accept reasoning efforts from `LOW` through `MAX` and omit sampling controls and output
log probabilities. [GPT-6.2 migration guide](https://developers.openai.com/api/docs/guides/latest-model)

On the direct Responses API, put reusable instructions in the first `system` message and append each new turn. Kroog sends that first message with the `developer` role. Use `openAIConfigurationUpdate` before the next user message to change reasoning effort, set a JSON schema or restore plain text. Keep the initial request parameters when replaying the conversation. For example:

```kotlin
val followUp = Prompt.build(previousPrompt) {
    openAIConfigurationUpdate(effort = ReasoningEffort.HIGH, schema = reportSchema)
    user("Prepare the report")
}
```

Implicit prompt caching is the default. Mark the last reusable content block with `PromptCacheControl(cacheable = true)` to set an explicit breakpoint. A marker on a tool result applies to its last emitted content block. To limit writes to explicit breakpoints, use `OpenAIResponsesParams().withPromptCacheOptions(OpenAIPromptCacheMode.Explicit)`. The optional `ttl` selects the request-wide cache lifetime. Use the response's cache-read and cache-write token counts to measure reuse. The Codex adapter strips these cache options and rejects conversation configuration updates before dispatch.

### GPT-6.1 Sol

`OpenAIModels.Chat.GPT6_1Sol` uses `gpt-6.1-sol`, with a 1,050,000-token context window and a 128,000-token output limit. It defaults to Responses, which is required for tool calling. Explicit Chat Completions supports text generation without tools. Reasoning efforts are `LOW`, `MEDIUM` (the provider default), `HIGH`, `XHIGH` and `MAX`; `NONE` and `MINIMAL` are rejected, including raw overrides. Sampling controls and output log probabilities are omitted. Deployment aliases retain these rules.

See the [official GPT-6.1 Sol specification](https://developers.openai.com/api/docs/models/gpt-6.1-sol).

### GPT-6 Sol and Luna

`OpenAIModels.Chat.GPT6Sol` and `GPT6Luna` have a 1,050,000-token context window, a 922,000-token input limit and a 128,000-token output limit. They default to Responses. Explicit Chat Completions supports function calling with `ReasoningEffort.NONE`; reasoning with tools requires Responses. Both support `NONE`, `LOW`, `MEDIUM`, `HIGH`, `XHIGH` and `MAX`. Sampling controls are retained with `NONE` and omitted otherwise. Deployment aliases created with `model.copy(id = deploymentId)` retain these rules.

See the [Sol specification](https://developers.openai.com/api/docs/models/gpt-6-sol), [Luna specification](https://developers.openai.com/api/docs/models/gpt-6-luna) and [migration guidance](https://developers.openai.com/api/docs/guides/latest-model). `gpt-6-terra` has no verified public profile and is not added.

#### Reasoning Models

| Model   | Speed   | Context | Input Support       | Output Support | Pricing (per 1M tokens) | APIs Support    |
|---------|---------|---------|---------------------|----------------|-------------------------|-----------------|
| o4-mini | Medium  | 200K    | Text, Images, Tools | Text, Tools    | $1.1-$4.4               | Chat, Responses |
| o3-mini | Medium  | 200K    | Text, Tools         | Text, Tools    | $1.1-$4.4               | Chat, Responses |
| o1-mini | Slow    | 128K    | Text                | Text           | $1.1-$4.4               | Chat            |
| o3      | Slowest | 200K    | Text, Images, Tools | Text, Tools    | $10-$40                 | Chat, Responses |
| o1      | Slowest | 200K    | Text, Images, Tools | Text, Tools    | $15-$60                 | Chat, Responses |

#### Chat Models

| Model       | Speed     | Context | Input Support                  | Output Support | Pricing (per 1M tokens) | APIs Support    |
|-------------|-----------|---------|--------------------------------|----------------|-------------------------|-----------------|
| GPT-4o      | Medium    | 128K    | Text, Images, Tools            | Text, Tools    | $2.5-$10                | Chat, Responses |
| GPT-4.1     | Medium    | 1M      | Text, Images, Tools            | Text, Tools    | $2-$8                   | Chat, Responses |
| GPT-5       | Medium    | 400K    | Text, Images, Documents        | Text, Tools    | $1.25-$10               | Chat, Responses |
| GPT-5 Mini  | Fast      | 400K    | Text, Images, Documents        | Text, Tools    | $0.25-$2                | Chat, Responses |
| GPT-5 Nano  | Very fast | 400K    | Text, Images, Documents        | Text, Tools    | $0.05-$0.4              | Chat, Responses |
| GPT-5 Codex | Medium    | 400K    | Text, Images, Documents        | Text, Tools    | $1.25-$10               | Responses       |
| GPT-5.5     | Fast      | 1.05M   | Text, Images, Tools, Documents | Text, Tools    | $5-$30                  | Chat, Responses |
| GPT-5.5 pro | Slowest   | 1.05M   | Text, Images, Tools, Documents | Text, Tools    | $30-$180                | Responses only  |
| GPT-5.6 Sol | Fast      | 1.05M   | Text, Images, Tools, Documents | Text, Tools    | Varies                   | Chat, Responses |
| GPT-5.6 Terra | Fast    | 1.05M   | Text, Images, Tools, Documents | Text, Tools    | Varies                   | Chat, Responses |
| GPT-5.6 Luna | Fast     | 1.05M   | Text, Images, Tools, Documents | Text, Tools    | Varies                   | Chat, Responses |

#### Audio Models

| Model             | Speed  | Context | Input Support      | Output Support     | Pricing (per 1M tokens) |
|-------------------|--------|---------|--------------------|--------------------|-------------------------|
| GPT Audio         | Medium | 128K    | Text, Audio, Tools | Text, Audio, Tools | $2.5-$10                |
| GPT-4o Mini Audio | Fast   | 128K    | Text, Audio, Tools | Text, Audio, Tools | $0.15-$0.6/$10-$20      |
| GPT-4o Audio      | Medium | 128K    | Text, Audio, Tools | Text, Audio, Tools | $2.5-$10/$40-$80        |

#### Cost-Optimized Models

| Model        | Speed     | Context | Input Support       | Output Support | Pricing (per 1M tokens) | APIs Support    |
|--------------|-----------|---------|---------------------|----------------|-------------------------|-----------------|
| o4-mini      | Medium    | 200K    | Text, Images, Tools | Text, Tools    | $1.1-$4.4               | Chat, Responses |
| GPT-4o Mini  | Medium    | 128K    | Text, Images, Tools | Text, Tools    | $0.15-$0.6              | Chat, Responses |
| GPT-4.1-nano | Very fast | 1M      | Text, Images, Tools | Text, Tools    | $0.1-$0.4               | Chat, Responses |
| GPT-4.1-mini | Fast      | 1M      | Text, Images, Tools | Text, Tools    | $0.4-$1.6               | Chat, Responses |
| o3-mini      | Medium    | 200K    | Text, Tools         | Text, Tools    | $1.1-$4.4               | Chat, Responses |

#### Embedding Models

| Model                  | Speed  | Dimensions | Input Support | Pricing (per 1M tokens) |
|------------------------|--------|------------|---------------|-------------------------|
| text-embedding-3-small | Medium | 1536       | Text          | $0.02                   |
| text-embedding-3-large | Slow   | 3072       | Text          | $0.13                   |
| text-embedding-ada-002 | Slow   | 1536       | Text          | $0.1                    |

### Media Content Support

| Content Type | Supported Formats    | Max Size | Notes                               |
|--------------|----------------------|----------|-------------------------------------|
| Images       | PNG, JPEG, WebP, GIF | 20MB     | Base64 encoded or URL               |
| Audio        | WAV, MP3             | 25MB     | Base64 encoded only (audio models)  |
| Documents    | PDF                  | 20MB     | Base64 encoded only (vision models) |
| Video        | ❌ Not supported      | -        | -                                   |

**Important Details:**

- **Images**: Both URL and base64 supported
- **Audio**: Only WAV and MP3 formats, base64 only
- **PDF Documents**: Only PDF format, requires vision capability
- **Model Requirements**: Audio needs Audio capability, PDF needs Vision.Image capability

### Model-Specific Parameters Support

#### OpenAI Chat Parameters

The client supports OpenAI-specific parameters through `OpenAIChatParams` class:

```kotlin
val chatParams = OpenAIChatParams(
    temperature = 0.7,
    maxTokens = 1000,
    frequencyPenalty = 0.5,
    presencePenalty = 0.5,
    topP = 0.9,
    stop = listOf("\\n", "END"),
    logprobs = true,
    topLogprobs = 5,
    reasoningEffort = ReasoningEffort.MEDIUM,
    parallelToolCalls = true,
    audio = OpenAIAudioConfig(voice = "alloy", format = "mp3"),
    webSearchOptions = OpenAIWebSearchOptions(enabled = true)
).withChatTemplateKwargs(
    buildJsonObject {
        put("thinking", true)
    }
)
```

`withChatTemplateKwargs` accepts any `JsonObject` and sends it unchanged as `chat_template_kwargs`. This supports
OpenAI-compatible providers whose model families use different chat template controls, without encoding those
provider-specific keys in Kroog's public API.

#### OpenAI Responses API Parameters

For the Responses API, use `OpenAIResponsesParams`:

```kotlin
val responsesParams = OpenAIResponsesParams(
    temperature = 0.7,
    maxTokens = 1000,
    background = true,
    include = listOf("sources", "citations"),
    maxToolCalls = 10,
    reasoning = ReasoningConfig(effort = ReasoningEffort.HIGH),
    truncation = Truncation(type = "auto")
)
```

GPT-5.6 Sol, Terra and Luna support `ReasoningEffort.MAX`. Responses API requests preserve `max`. Chat Completions
requests map `MAX` to `XHIGH`, which is the highest Chat value for these models. Positive GPT-5.6 reasoning effort
omits temperature on both endpoints; `ReasoningEffort.NONE` keeps the configured temperature. A copied model keeps
these capabilities and limits while its copied `id` remains the request wire model, which supports named deployment
IDs without changing GPT-5.6 request behaviour. Create deployment aliases with `model.copy(id = deploymentId)`
and retain the catalogue capability list. Canonical model IDs are recognised independently of that list;
reconstructing an alias from serialised metadata loses its family identity because GPT-5.5 and GPT-5.6 share
capability values and token limits.

For direct OpenAI Chat Completions and Responses, GPT-5.2 and GPT-5.4 accept temperature, `top_p` and output log probabilities with reasoning effort `NONE`. Kroog omits those settings at higher efforts. GPT-5.5 defaults to `MEDIUM`, so set `NONE` to send a temperature. These rules also apply to the registered dated snapshots. See the [OpenAI parameter compatibility guide](https://developers.openai.com/api/docs/guides/latest-model?model=gpt-5.4) and [GPT-5.5 model reference](https://developers.openai.com/api/docs/models/gpt-5.5).

### API Endpoints Support

The client now supports both OpenAI API endpoints:

- **Chat Completions API**: Traditional chat completions with streaming support
- **Responses API**: Enhanced API with background processing, built-in tools, and structured outputs

For the latest OpenAI model details, see the official model pages:

- [GPT-5.5](https://developers.openai.com/api/docs/models/gpt-5.5)
- [GPT-5.5 pro](https://developers.openai.com/api/docs/models/gpt-5.5-pro)

### Using in your project

Add the dependency to your project:

```kotlin
dependencies {
    implementation("ai.koog.prompt:prompt-executor-openai-client:$version")
}
```

Configure the client with your API key:

```kotlin
val openaiClient = OpenAILLMClient(
    apiKey = "your-openai-api-key",
)
```

### Example of usage

```kotlin
suspend fun main() {
    val client = OpenAILLMClient(
        apiKey = System.getenv("OPENAI_API_KEY"),
    )

    // Text-only example with Chat API
    val response = client.execute(
        prompt = prompt {
            system("You are helpful assistant")
            user("What time is it now?")
        },
        model = OpenAIModels.Chat.GPT5,
        params = OpenAIChatParams(
            temperature = 0.7,
            reasoningEffort = ReasoningEffort.MEDIUM
        )
    )

    // Using Responses API
    val responsesResponse = client.execute(
        prompt = prompt {
            system("You are helpful assistant")
            user("Research the latest developments in AI")
        },
        model = OpenAIModels.Chat.GPT5,
        params = OpenAIResponsesParams(
            background = true,
            include = listOf("sources", "citations"),
            maxToolCalls = 5
        )
    )

    println(response)
}
```

### Multimodal Examples

```kotlin
// Image analysis with GPT-5
val imageResponse = client.execute(
    prompt = prompt {
        user {
            text("What do you see in this image?")
            image("/path/to/image.jpg")
        }
    },
    model = OpenAIModels.Chat.GPT5,
    params = OpenAIChatParams(
        temperature = 0.3,
        reasoningEffort = ReasoningEffort.HIGH
    )
)

// Audio transcription (requires audio models)
val audioData = File("/path/to/audio.wav").readBytes()
val transcriptionResponse = client.execute(
    prompt = prompt {
        user {
            text("Transcribe this audio")
            audio(audioData, "wav")
        }
    },
    model = OpenAIModels.Audio.GPT4oAudio,
    params = OpenAIChatParams(
        audio = OpenAIAudioConfig(voice = "alloy", format = "mp3")
    )
)

// PDF document processing with Responses API
val pdfResponse = client.execute(
    prompt = prompt {
        user {
            text("Summarize this PDF document with citations")
            document("/path/to/document.pdf")
        }
    },
    model = OpenAIModels.Chat.GPT5,
    params = OpenAIResponsesParams(
        include = listOf("sources", "citations"),
        reasoning = ReasoningConfig(effort = ReasoningEffort.MEDIUM)
    )
)

// Embedding example
val embedding = client.embed(
    text = "This is a sample text for embedding",
    model = OpenAIModels.Embeddings.TextEmbedding3Small
)

// Mixed content with custom parameters
val mixedResponse = client.execute(
    prompt = prompt {
        user {
            text("Compare this image with the PDF:")
            image("/path/to/chart.png")
            document("/path/to/report.pdf")
            text("What insights can you provide?")
        }
    },
    model = OpenAIModels.Chat.GPT5,
    params = OpenAIChatParams(
        temperature = 0.5,
        maxTokens = 4000,
        reasoningEffort = ReasoningEffort.HIGH,
        parallelToolCalls = true
    )
)

// Background processing with Responses API
val backgroundResponse = client.execute(
    prompt = prompt {
        user("Research and analyze market trends for renewable energy")
    },
    model = OpenAIModels.Chat.GPT5,
    params = OpenAIResponsesParams(
        background = true,
        include = listOf("sources", "citations", "steps"),
        maxToolCalls = 20,
        reasoning = ReasoningConfig(effort = ReasoningEffort.HIGH)
    )
)
```

## Live transcription WebRTC setup

`OpenAILiveTranscriptionClient` sets up a transcription-only WebRTC session through an authenticated `KoogHttpClient`. It sends the browser's SDP offer and transcription settings together in one multipart request and returns the SDP answer. The transport's base URL, project authentication, optional `OpenAI-Safety-Identifier` header, timeouts and lifecycle remain caller-owned, as with `OpenAIImagesClient`. The default path includes `v1/` and assume a base URL such as `https://api.openai.com/`; override the path when using a versioned base URL or gateway.

```kotlin
val transcription = OpenAILiveTranscriptionClient(authenticatedHttpClient)
val answer = transcription.createSession(
    sdpOffer = browserSdpOffer,
    options = OpenAILiveTranscriptionOptions(
        languages = listOf("en", "ru"),
        delay = OpenAITranscriptionDelay.LOW,
    ),
)
// Return the answer to the browser for RTCPeerConnection.setRemoteDescription.
```

The default model is `gpt-live-transcribe`. Language hints, context, keywords and delay are optional; omitted settings preserve provider defaults. Use compatible live-transcription snapshots when overriding the model. WebRTC negotiates audio format, and server turn detection is explicitly disabled. HTTP failures retain `KoogHttpClientException`, including status and request ID; cancellation propagates and no retries are added by this client.

This API only performs setup. The browser must create its data channel before the offer, wait for session readiness, handle partial and final transcript events, commit audio turns and close the connection. Stopping a media track or receiving an SDP answer does not prove that audio has been fully transcribed. Applications must verify final audio delivery and final transcript handling before submitting dictated text. Cancelling setup does not undo a provider request already accepted; close any abandoned browser peer connection too.

Setup uses the unified multipart [call endpoint](https://developers.openai.com/api/reference/resources/realtime/subresources/calls/methods/create). Its reference currently declares conversational configuration only; transcription-only setup was verified against the live endpoint. See the [transcription guide](https://developers.openai.com/api/docs/guides/realtime-transcription) for browser event semantics. No agent loop, audio relay or browser library is introduced by this setup API.

### Hosted shell execution

Use `OpenAIResponsesParams().withHostedShell(OpenAIHostedShellConfig())` to enable shell execution in an OpenAI-managed container. This implementation supports direct OpenAI Responses only. `ModelCatalogue.supportsHostedShell(modelId, ProviderApi.OPENAI_RESPONSES)` and `ProviderCapabilityMatrix.acceptHostedShell` expose the verified model support independently of the existing Code Interpreter capability. Unsupported models and routes fail before the request is sent. Local shell execution is not enabled by this option.

Use `execute` for hosted shell requests with GPT-5.5 Pro, including the `gpt-5.5-pro-2026-04-23` snapshot. OpenAI supports non-streaming Responses requests for this model. See the [GPT-5.5 Pro model page](https://developers.openai.com/api/docs/models/gpt-5.5-pro).

```kotlin
val params = OpenAIResponsesParams(maxToolCalls = 2).withHostedShell(
    OpenAIHostedShellConfig(fileIds = listOf(providerFileId))
)
val request = prompt("process-file", params = params) {
    user("Use the shell to inspect the supplied file and report its format.")
}
val reply = client.execute(request, OpenAIModels.Chat.GPT6Luna, emptyList())
```

Automatic containers have outbound networking disabled. To reuse a workspace, pass its provider ID as `containerId`. The caller must authorise that container and its files for the current user and retain control of its network policy. Do not share containers between unrelated users. A request with `withHostedShell()` rejects Code Interpreter and any explicit `additionalProperties["tools"]` array before dispatch. The existing `OpenAIContainersClient` handles container creation, file retrieval and deletion.

Shell commands and results are returned as `MessagePart.HostedExecution.Request`, `Result` and `Error`, including container and call identities. Streaming emits `StreamFrame.HostedExecutionUpdate`. Results expose display output and exit status. Timeouts and unfinished calls or outputs produce an error part. If the stream ends before a command is available, callers can still collect earlier text and terminal usage. File citations use the existing generated-file representation.

Use direct OpenAI Responses to continue a conversation with native shell history. Keep the complete assistant message for a finished call so its command array, stdout, stderr and exit outcomes can be replayed. Response-only fields such as `created_by` stay in history and are omitted from the follow-up request. The client checks item types and identities before dispatch. If a call is unfinished, is missing its output or has an output still in progress, omit that call and its associated output before continuing.

Container startup, model generation, execution and file transfer are separate latency costs. Hosted shell support makes no latency guarantee relative to Code Interpreter. See the provider's [shell guide](https://developers.openai.com/api/docs/guides/tools-shell) for runtime and container limits.
