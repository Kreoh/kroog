# Codex account transport and Gemini 4 Argon

## Codex on the JVM

`CodexLLMClient` reuses the OpenAI Responses serialisation and streaming pipeline.
Kroog continues to own tool execution. It does not launch a second agent process.
Select credentials explicitly so an application can use a separate account from
an interactive Codex session:

```kotlin
import ai.koog.prompt.executor.clients.openai.CodexAuthFileSource
import ai.koog.prompt.executor.clients.openai.CodexLLMClient
import ai.koog.http.client.java.JavaKoogHttpClient
import java.nio.file.Path

val client = CodexLLMClient(
    CodexAuthFileSource(Path.of("/configured/account/auth.json")),
    JavaKoogHttpClient.Factory(),
)
```

`CodexAuthFileSource` reads a file that the Codex CLI signs in and renews, so the CLI must be installed and use file-based credential storage under the chosen `CODEX_HOME`. To sign people in without the CLI, see [Sign in without the Codex CLI](#sign-in-without-the-codex-cli).

Expired or rejected credentials produce an actionable authentication failure.
Credentials must not be committed or included in diagnostics. HTTP decorators
must redact authentication headers.

Select the Java HTTP factory explicitly and include `http-client-java` in the
application dependencies. The Codex endpoint can omit the SSE content-type header,
which Ktor rejects. When multiple HTTP factories are installed, select factories
explicitly for other clients too; automatic discovery requires a single provider.

Use `OpenAIResponsesParams`. Ordinary `execute` also consumes a streaming
response. The route forces `store=false`, omits unsupported sampling and output
limit fields, and supports caller-managed function tools. Hosted Code Interpreter,
embeddings and moderation are unavailable. Low, medium, high, xhigh and max are
provider reasoning levels. Codex Ultra orchestration is not a raw reasoning value.

The target models are `gpt-6.3-astra`, `gpt-6.2-astra`, `gpt-6.2-sol`, `gpt-6.1-sol`, `gpt-6.1-terra`, `gpt-6-astra`, `gpt-6-sol`,
`gpt-6-luna`, `gpt-5.6-sol`, `gpt-5.6-terra` and `gpt-5.6-luna`. Account access can
vary. Query the catalogue with `ProviderApi.CODEX_RESPONSES` for route-specific
capabilities rather than using the ordinary OpenAI API profile. Codex's shared
context includes output; an unknown output ceiling is not an unlimited allowance.
Token usage is reported when supplied by the backend. Subscription allowance is
not an API-dollar price, and unavailable monetary cost must not be treated as zero.

## Sign in without the Codex CLI

Kroog can sign people in to ChatGPT with a code, keep their logins renewed and sign them out. This is available on the JVM only and suits a server with several people as well as a single person.

```kotlin
import ai.koog.http.client.java.JavaKoogHttpClient
import ai.koog.prompt.executor.clients.openai.CodexAuthFileStore
import ai.koog.prompt.executor.clients.openai.CodexLLMClient
import ai.koog.prompt.executor.clients.openai.CodexLoginClient
import ai.koog.prompt.executor.clients.openai.CodexLoginSource
import java.nio.file.Path

val logins = CodexLoginClient()
val store = CodexAuthFileStore(Path.of("/configured/account/auth.json"))
val source = CodexLoginSource(store, logins)

suspend fun signIn(show: (page: String, code: String) -> Unit) {
    val code = logins.requestDeviceCode()
    show(code.verificationUrl, code.userCode)
    store.replace(logins.awaitLogin(code))
}

val client = CodexLLMClient(source, JavaKoogHttpClient.Factory())

suspend fun showUsage() {
    logins.usage(source).windows.forEach { println("${it.usedPercent}% used, resets at ${it.resetsAt}") }
}
```

- `awaitLogin` waits until the person has entered the code, for at most 15 minutes. Cancel its coroutine to stop earlier. Show a code only to the person who asked for it, because entering it gives the application access to their account.
- `CodexLogin` provides the account ID, email address and plan. Its email address, plan and tokens are personal data, and the refresh token gives lasting access, so store it like a password.
- `CodexLoginSource` works with `CodexLLMClient` and `CodexLiveVoiceClient`. It renews the login five minutes before the access token expires and after a 401. Each renewal replaces the refresh token, and the new login is stored before it is used.
- Share one source per login among all clients and requests. Two sources, two server processes or a running Codex CLI with the same login could renew it twice, which can end the login.
- `signOut` revokes the login at OpenAI and removes it from the store, even if OpenAI cannot be reached.

Implement `CodexLoginStore` to keep logins elsewhere, with one store per person. Its two functions read and replace one login, for example in a database row that holds the three tokens and the account ID. `CodexAuthFileStore` uses the format of the Codex CLI's `auth.json` and keeps fields it does not know. It replaces the file atomically and makes it readable by its owner only. The folder must exist and be writable.

A `CodexAuthenticationException` needs a person. Its `reason` tells a missing, expired or refused code from a login that is too old, already used, revoked or missing. A `CodexTransportException` is a failure that may pass, and the stored login stays as it was. Neither contains tokens, codes or text from the provider.

OpenAI does not document these requests, so they can change without notice. Some workspaces do not allow sign-in with a code, and a person may first have to enable it in the ChatGPT security settings.

## Recordings and live voice

`gpt-6.3-astra` accepts recordings through `CodexLLMClient`. Build the prompt as described in [Recordings](../prompt/prompt-executor/prompt-executor-clients/prompt-executor-openai-client/Module.md#recordings). If the recordings in a request are too large, the error says so; other provider error text is withheld.

`CodexLiveVoiceClient` opens spoken conversations with the same login. It is available on the JVM only:

```kotlin
import ai.koog.prompt.executor.clients.openai.CodexAuthFileSource
import ai.koog.prompt.executor.clients.openai.CodexLiveVoiceClient
import ai.koog.prompt.executor.clients.openai.LiveVoiceOptions
import ai.koog.prompt.executor.clients.openai.LiveVoiceSession
import java.nio.file.Path

val voice = CodexLiveVoiceClient(CodexAuthFileSource(Path.of("/configured/account/auth.json")))

suspend fun startCall(browserSdpOffer: String): LiveVoiceSession = voice.createSession(
    sdpOffer = browserSdpOffer,
    options = LiveVoiceOptions(
        instructions = "You are a patient Spanish tutor. Answer by yourself, briefly and in Spanish.",
        voice = "ambar",
    ),
)
```

Events, `say`, `instruct` and `end` work as described in [Live voice conversations](../prompt/prompt-executor/prompt-executor-clients/prompt-executor-openai-client/Module.md#live-voice-conversations). The Codex route differs in these ways:

- `voice` names the voice for one call. Null keeps the voice chosen in the ChatGPT account.
- Kroog sends `instructions` as a developer message, because the voice does not follow the instructions field on this route.
- Transcript fragments carry the provider's item ID, and `endsTurn` marks the end of a speaker's turn.
- The route has no command for instructions during a call. `instruct` sends the text as something to respond to, like `say`, so its effect is limited to the next answer and is not guaranteed.
- The provider may close the connection without an `Ended` event, and `Failure` contains only the error code.
- Refusals are reported as `CodexAuthenticationException` or `CodexTransportException`, without the provider's text.
- The account token is sent to `chatgpt.com` for setup and to `api.openai.com` for `connect`.
- The provider does not document this route, so it can change without notice.

## Gemini 4 Argon on Vertex

`GoogleModels.Gemini4Argon` uses the existing Google client and caller-configured
Vertex HTTP authentication and endpoint. The model ID is `gemini-4-argon`.
Use the supported `global`, `us` or `eu` location for an authorised project.

Argon has a shared 1,048,576-token context. The conservative catalogue budget
reserves 32,768 tokens for output. A normal non-streaming request is limited to
32,768 output tokens; streaming can request up to 65,536. Low, medium and high
thinking are supported. Thinking budgets and minimal thinking are rejected.
Sampling controls are omitted, explicit caching is rejected, and a conversation
must not end with a prefilled model response.

Million-token output continuation is not implemented. A large context window
does not imply that a single request can generate a million tokens.

## Gemini 4 Carbon and Hydrogen

Use `GoogleModels.Gemini4Carbon` or `GoogleModels.Gemini4Hydrogen` with the Google client.
Both share a 1,048,576-token context and support up to 65,536 output tokens when streaming.
For a non-streaming request, Carbon supports 32,768 output tokens and Hydrogen supports 65,536.
Both accept low, medium and high thinking. Hydrogen also accepts xhigh.
See the Vertex model cards for [Carbon](https://docs.cloud.google.com/gemini-enterprise-agent-platform/models/gemini/4-carbon) and [Hydrogen](https://docs.cloud.google.com/gemini-enterprise-agent-platform/models/gemini/4-hydrogen).

## Gemini 4 Neon

Use `GoogleModels.Gemini4Neon` with the Google client on Vertex. Neon shares a 1,048,576-token context and supports
up to 65,536 output tokens per unary or streaming request. It accepts low, medium, high (the default) and xhigh
thinking; minimal thinking and thinking budgets are rejected. Sampling is fixed, so sampling controls are omitted,
and only implicit caching is available. Images and documents share the 3,000-file limit per prompt.
See the [Neon model card](https://docs.cloud.google.com/gemini-enterprise-agent-platform/models/gemini/4-neon).

## Explicit live validation

The integration tests make paid provider calls and must be selected explicitly.
`CodexModelsIntegrationTest` requires `CODEX_AUTH_FILE`; it exercises all eleven
models, plus tool continuation and structured output on 6.1 Sol and Terra and 6.2 Astra and Sol.
`LatestModelsIntegrationTest.integration_testVertexGemini4Argon` requires
`VERTEX_PROJECT_ID`, `VERTEX_ACCESS_TOKEN` and optionally `VERTEX_LOCATION`.
Run Codex checks through the OpenAI client module’s `jvmIntegrationTest` task;
run Vertex checks through `:integration-tests:jvmIntegrationTest`. Select the class
or method with `--tests`;
the ordinary `jvmTest` task excludes live checks. Keep test logs outside the repository.

Implementation tests and actual account access are separate checks. See the
current validation record for results; this document does not assert that a model
has passed live validation merely because it is registered.

Sources: [Codex authentication](https://learn.chatgpt.com/docs/auth),
[Argon specification](https://docs.cloud.google.com/gemini-enterprise-agent-platform/models/gemini/4-argon),
[Argon guide](https://docs.cloud.google.com/gemini-enterprise-agent-platform/models/guides/gemini-4-argon).

## Validation status, 28 October 2026

The Google JVM suite passed 78 tests with no skips. The catalogue suite passed
298 tests with three existing skips. The final OpenAI suite passed 356 tests with no skips, including 13 Codex
regressions. Scoped new-file lint and JVM JAR generation passed.
An external JVM consumer passed 133 assertions against final local staged binary
artefacts, including the catalogue fixture and provider registrations. These
checks cover the working-tree candidate, not a clean release archive or complete
Maven dependency resolution. New public JVM signatures were checked against
compiled output; older unrelated OpenAI API-dump drift remains outside this change.

The Argon Vertex live check passed streaming, tool calls, tool-result continuation
and structured JSON. Its four requests recorded 449 input and 59 output tokens.

Ten Codex live tests passed: all eight target models returned a response, and
6.1 Sol and Terra both completed tool-call continuation and structured JSON checks.
Those 14 requests recorded 444 input and 116 output tokens. Separate synthetic
smoke requests also succeeded. These token counts exclude earlier failed
transport attempts whose usage could not be captured, so they are not a total
cost statement. Neither route supplied monetary cost metadata.

The susometer review found no material issues. The correctness review found one
credential-reload error-classification issue; the local fix and regression test
preserve the authentication error and external-refresh guidance after a 401.
