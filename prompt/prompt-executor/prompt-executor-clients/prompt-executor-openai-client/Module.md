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

Select `OpenAIModels.Chat.GPT6_3Astra` for a 1,050,000-token context window, up to 922,000 input tokens and up to 128,000 output tokens. It defaults to Responses for tool calling, and explicit Chat Completions supports text generation. Reasoning efforts are `LOW`, `MEDIUM` (the provider default), `HIGH`, `XHIGH` and `MAX`; `NONE` and `MINIMAL` are rejected. Sampling controls and output log probabilities are omitted. Responses supports strict JSON Schema, encrypted reasoning replay and the hosted shell. It accepts text, images and [recordings](#recordings) as input; recordings require Responses. A Codex login also provides this model. Azure availability is not established. [Model page](https://developers.openai.com/api/docs/models/gpt-6.3-astra)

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
| Audio (Chat) | WAV, MP3             | 25MB     | Base64 encoded only (audio models)  |
| Audio (Responses) | WAV, MP3, MP4, WebM, Ogg | Set by the provider | Base64 encoded only (GPT-6.3 Astra) |
| Documents    | PDF                  | 20MB     | Base64 encoded only (vision models) |
| Video        | ❌ Not supported      | -        | -                                   |

**Important Details:**

- **Images**: Both URL and base64 supported
- **Audio**: Base64 only. Chat Completions accepts WAV and MP3; Responses also accepts MP4, WebM and Ogg. See [Recordings](#recordings)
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

## Recordings

`OpenAIModels.Chat.GPT6_3Astra` accepts recordings through the Responses API, with an OpenAI API key or a Codex login. The `OpenAIModels.Audio` models accept WAV and MP3 recordings through Chat Completions. Other OpenAI chat models reject recordings before a request is sent.

```kotlin
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.clients.openai.OpenAIModels
import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.AttachmentSource
import ai.koog.prompt.message.MessagePart

suspend fun transcribe(client: LLMClient, recording: ByteArray): String {
    val response = client.execute(
        prompt("transcribe") {
            user {
                audio(AttachmentSource.Audio(AttachmentContent.Binary.Bytes(recording), format = "webm"))
                text("Reply with only the words spoken in this recording.")
            }
        },
        OpenAIModels.Chat.GPT6_3Astra,
    )
    return response.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.text }
}
```

Pass an `OpenAILLMClient` or a [`CodexLLMClient`](../../../../docs/codex-and-argon.md#recordings-and-live-voice). To read a local file, use `audio(Path("recording.m4a"))` with `kotlinx.io.files.Path`; the file extension selects the audio type.

Responses accepts binary content of type `audio/wav`, `audio/mpeg`, `audio/mp4`, `audio/webm` or `audio/ogg`. Common aliases such as `mp3` and `m4a` are converted, and parameters such as `;codecs=opus` are removed. URLs, FLAC and raw PCM fail before a request is sent. Recordings in tool results are sent to models with the `Audio` capability; other models receive the tool result without them. GPT-6.3 Astra replies in text only.

## Live voice conversations

`LiveVoiceClient` sets up a spoken conversation between a browser and GPT-Live. It is available on the JVM only. `OpenAILiveVoiceClient` uses an OpenAI API key, and `CodexLiveVoiceClient` uses a [Codex login](../../../../docs/codex-and-argon.md#recordings-and-live-voice). The browser owns the microphone, playback and WebRTC connection. The server exchanges the browser's offer for an answer, and can follow and steer the call.

```kotlin
import ai.koog.prompt.executor.clients.openai.LiveVoiceClient
import ai.koog.prompt.executor.clients.openai.LiveVoiceEvent
import ai.koog.prompt.executor.clients.openai.LiveVoiceOptions
import ai.koog.prompt.executor.clients.openai.LiveVoiceSession
import ai.koog.prompt.executor.clients.openai.OpenAILiveVoiceClient

val voice: LiveVoiceClient = OpenAILiveVoiceClient(apiKey = System.getenv("OPENAI_API_KEY"))

/** Return sdpAnswer to the browser for RTCPeerConnection.setRemoteDescription. */
suspend fun startCall(browserSdpOffer: String): LiveVoiceSession = voice.createSession(
    sdpOffer = browserSdpOffer,
    options = LiveVoiceOptions(
        instructions = "You are a patient Spanish tutor. Answer by yourself, briefly and in Spanish.",
        openingInstructions = "Greet the learner, then pause and listen.",
    ),
)

suspend fun followCall(sessionId: String) {
    voice.connect(sessionId).use { call ->
        call.events.collect { event ->
            when (event) {
                is LiveVoiceEvent.UserTranscript -> print(event.text)
                is LiveVoiceEvent.AssistantTranscript -> print(event.text)
                is LiveVoiceEvent.Failure -> println("Rejected: ${event.code}")
                is LiveVoiceEvent.Ended -> println("Ended after ${event.seconds} seconds")
            }
        }
    }
}
```

The browser has these duties, which OpenAI's [WebRTC guide](https://developers.openai.com/api/docs/guides/voice-webrtc?api=live) shows in code:

- Add the microphone track and create the data channel `oai-events` before creating the offer.
- Finish gathering ICE candidates before sending the offer. Setup is a single exchange, so candidates found later are not sent.
- With an API key, wait for `session.started` on the data channel before relying on the session. An SDP answer alone does not show that the session is ready.
- Keep the microphone track active, even while the user is silent. Otherwise the voice may not speak its greeting.
- Stop the microphone track and close the peer connection when the call ends.

`connect` is optional, because the call works without it. Connect promptly, since earlier speech is not returned. The application must check that its user may access the session ID.

While one coroutine collects `events`, another can steer the call through the same `LiveVoiceConnection`:

```kotlin
import ai.koog.prompt.executor.clients.openai.LiveVoiceConnection

suspend fun finishLesson(call: LiveVoiceConnection) {
    call.say("We have one minute left.")
}

suspend fun simplify(call: LiveVoiceConnection) {
    call.instruct("Say that again more simply.")
}

suspend fun hangUp(call: LiveVoiceConnection) {
    call.end()
}
```

- `say` asks the voice to speak a sentence at once. The wording is not guaranteed. Call it after the browser reports that it is connected. The model receives the text as part of an instruction, so do not pass untrusted text. The OpenAI API accepts up to 500 tokens per call.
- `instruct` adds an instruction during the call. It does not replace the earlier ones, and the same limits apply as for `say`. The OpenAI API has a command for instructions, which influence the rest of the call. The Codex route has none: the voice receives the text as something to respond to, so use it there for the next answer only.
- `end` ends the call for everyone. Keep collecting `events` until the flow completes. `close` only detaches the server, and the browser's call continues.
- `events` supports one collector. Append the transcript fragments of each speaker unchanged. Both speakers can talk at once and fragments can arrive late, so place them by `startMs` and `endMs`, which count from the start of the call for both speakers. The OpenAI API sends no item ID and does not mark the end of a turn, so the application decides how to group fragments. With a Codex login, `itemId` holds the provider's item ID, and a fragment with `endsTurn` completes the speaker's turn. Its text can be empty. Neither route says which item came before another.
- The flow of `events` fails if the connection is reported lost, so an incomplete transcript is not mistaken for a finished one. Some losses are never reported: the JDK's WebSocket client can miss a connection that drops directly after a message, and a network can fall silent. The flow would then never complete, so use `withTimeout` or `close` to limit the wait.

`LiveVoiceOptions.voice` names the voice for one call. Null keeps the provider's default with an API key, or the voice chosen in the ChatGPT account with a Codex login. `model` defaults to `gpt-live-1.2` on the OpenAI API; a Codex login leaves the choice to the provider. `safetyIdentifier` is sent only to the OpenAI API. `userContext` gives the voice text from the user's side, such as what they want to talk about, as an earlier message of the user. Use it instead of the instruction texts for anything the user wrote. The browser may be able to read both instruction texts, so do not put secrets in them. Kroog does not answer the voice's requests for tools or delegated work, so tell the voice to answer by itself.

`createSession` fails if the provider does not answer within 30 seconds. The same limit applies to each attempt of `connect`, which tries again for about a second while a call is still starting. Use `withTimeout` for a shorter limit. OpenAI also limits the length of a call and ends it with the reason `expired` in `LiveVoiceEvent.Ended`. OpenAI documents a limit of two hours for a connected call and mentions it only with outbound telephone calls. For a browser call, rely on `session.expires_at` in the `session.started` event, which gives the time as a Unix timestamp in seconds.

A key that belongs to a regional OpenAI project needs the regional host, without `/v1`: `OpenAILiveVoiceClient(apiKey, baseUrl = "https://eu.api.openai.com")`. OpenAI's [data residency guide](https://developers.openai.com/api/docs/guides/data-residency) lists the regions and their voice models. Set `LiveVoiceOptions.model` if the default is not listed.

On the OpenAI API, the server's connection also carries copies of the audio in both directions. Kroog parses and drops them, so every attached connection costs bandwidth.

With an API key, the browser's data channel may only end the call and mute or unmute the microphone. No such limit is known for a Codex login.

`createSession` is not repeated after a timeout or server error, because that could start a second billed call. Cancelling it does not undo a call that the provider has accepted. OpenAI refusals are reported as `KoogHttpClientException`.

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
