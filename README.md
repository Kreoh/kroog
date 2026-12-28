# Kroog

[![Kotlin Stable](https://kotl.in/badges/stable.svg)](https://kotlinlang.org/docs/components-stability.html)
[![Kotlin](https://img.shields.io/badge/kotlin-2.3.10-blue.svg?logo=kotlin)](https://kotlinlang.org)
[![GitHub licence](https://img.shields.io/github/license/Kreoh/kroog)](LICENSE.txt)

Kroog is a JVM framework for building AI agents in Kotlin and Java. Define tools, connect a language model and build workflows that can call external services, retain conversation history and stream responses.

It is Kreoh's fork of [Koog](https://github.com/JetBrains/koog), based on Koog 1.4.0 as compared with upstream on 18 December 2026, with additional model support and improvements to provider replay, prompt caching and token accounting. Kotlin packages remain under `ai.koog`; Maven coordinates use `com.kreoh.kroog`.

## What you can build

- **Agents with tools:** define typed tool arguments and results, call external APIs and use MCP tools.
- **Agent workflows:** combine model calls, tool execution and branching in Kotlin graph workflows, with streaming and parallel tool calls.
- **Agents with memory:** retain conversation history, compress long conversations and retrieve knowledge through embeddings and RAG.
- **Applications with several providers:** select models through a shared catalogue and preserve provider-specific reasoning, tool calls and results across requests.
- **JVM services:** integrate agents with Spring Boot, Ktor and Bedrock AgentCore Runtime, or expose them through ACP.
- **Observable execution:** trace model requests and tool calls through OpenTelemetry, Langfuse and W&B Weave.

Kroog also provides prompt cache policies, separate cache-read and cache-write token counts, batch embeddings and reusable skills with immutable reference files. See the [skills guide](skills/README.md) for loading skills and configuring trusted filesystem sources.

Kroog `1.4.0-kroog.5` adds default conversation compaction thresholds to the model catalogue and corrects the split between input and output tokens for Claude Opus 5.6, Claude Opus 4.7, Claude Sonnet 4.6 and DeepSeek V4 Flash and Pro. Applications can override a threshold for their deployment. See the [release notes](CHANGELOG.md#kroog-140-kroog5).

Kroog `1.4.0-kroog.4` signs people in to ChatGPT with a code, renews their logins and reads their plan usage, so applications on the JVM no longer need the Codex CLI. Live voice transcripts say when each fragment was spoken, and an application can instruct the voice during a call. See the [Codex guide](docs/codex-and-argon.md#sign-in-without-the-codex-cli), the [live voice guide](prompt/prompt-executor/prompt-executor-clients/prompt-executor-openai-client/Module.md#live-voice-conversations) and the [`1.4.0-kroog.4` release notes](CHANGELOG.md#kroog-140-kroog4).

Kroog `1.4.0-kroog.3` accepts recordings with GPT-6.3 Astra and sets up live voice conversations through GPT-Live, with an OpenAI API key or a Codex login. Agents can also search and read the original messages that a history summary replaced. See the guides to [recordings and live voice](prompt/prompt-executor/prompt-executor-clients/prompt-executor-openai-client/Module.md#recordings) and [history compression](docs/docs/history-compression.md), and the [`1.4.0-kroog.3` release notes](CHANGELOG.md#kroog-140-kroog3).

Kroog `1.4.0-kroog.2` adds Claude Opus 5.6 and keeps Claude's cached tools and system prompt valid when an agent denies tools for one turn or compresses its history. See the [`1.4.0-kroog.2` release notes](CHANGELOG.md#kroog-140-kroog2).

Kroog `1.4.0-kroog.1` incorporates Koog 1.4.0, adds GPT-6.3 Astra and Gemini 4 Neon, decodes reasoning text parts in OpenAI Responses streams, and reads the `reasoning` field that some OpenAI-compatible providers use for Chat Completions reasoning. See the [`1.4.0-kroog.1` release notes](CHANGELOG.md#kroog-140-kroog1).

Kroog `1.3.0-kroog.10` reports OpenAI Responses status and incomplete reasons when history compression receives an empty summary. See the [revision 10 release notes](CHANGELOG.md#kroog-130-kroog10).

Kroog `1.3.0-kroog.9` adds shell execution in OpenAI-managed containers through direct OpenAI Responses, with streamed results and replay of completed shell calls. See the [hosted shell guide](prompt/prompt-executor/prompt-executor-clients/prompt-executor-openai-client/Module.md#hosted-shell-execution) and [revision 9 release notes](CHANGELOG.md#kroog-130-kroog9).

Kroog `1.3.0-kroog.8` preserves reusable prompt prefixes across OpenAI Responses turns and supports explicit cache lifetimes and breakpoints on tool results. See the [revision 8 release notes](CHANGELOG.md#kroog-130-kroog8).

Kroog `1.3.0-kroog.7` adds five models, exposes streaming token budgets in the catalogue and upgrades the SQL modules to Exposed 1.6.0. See the [release notes and SQL migration instructions](CHANGELOG.md#kroog-130-kroog7).

## Installation

Use JDK 17 or later and Kotlin 2.3.10 or later. Kroog publishes JVM artefacts only.

The examples below use the published `1.3.0-kroog.2` release. The stable `koog-agents-jvm` dependency supplies the main agent APIs; `koog-agents-additions-jvm` adds optional beta modules. Gradle needs the POM-based repository configuration shown below to resolve these JVM publications.

### Gradle (Kotlin DSL)

```kotlin
repositories {
    mavenCentral {
        metadataSources {
            mavenPom()
            artifact()
            ignoreGradleMetadataRedirection()
        }
    }
}

dependencies {
    implementation("com.kreoh.kroog:koog-agents-jvm:1.3.0-kroog.2")
    // Optional beta modules:
    implementation("com.kreoh.kroog:koog-agents-additions-jvm:1.3.0-beta-kroog.2")
}
```

### Gradle (Groovy)

```groovy
repositories {
    mavenCentral {
        metadataSources {
            mavenPom()
            artifact()
            ignoreGradleMetadataRedirection()
        }
    }
}

dependencies {
    implementation 'com.kreoh.kroog:koog-agents-jvm:1.3.0-kroog.2'
    // Optional beta modules:
    implementation 'com.kreoh.kroog:koog-agents-additions-jvm:1.3.0-beta-kroog.2'
}
```

### Maven

Maven Central is enabled by default. Add these entries inside `dependencies` in `pom.xml`:

```xml
<dependency>
    <groupId>com.kreoh.kroog</groupId>
    <artifactId>koog-agents-jvm</artifactId>
    <version>1.3.0-kroog.2</version>
</dependency>
<!-- Optional beta modules: -->
<dependency>
    <groupId>com.kreoh.kroog</groupId>
    <artifactId>koog-agents-additions-jvm</artifactId>
    <version>1.3.0-beta-kroog.2</version>
</dependency>
```

## Quickstart

Set `OPENAI_API_KEY` in your environment, then run:

```kotlin
import ai.koog.agents.core.agent.AIAgent
import ai.koog.prompt.executor.clients.openai.OpenAILLMClient
import ai.koog.prompt.executor.clients.openai.OpenAIModels
import ai.koog.prompt.executor.llms.MultiLLMPromptExecutor
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    val apiKey = requireNotNull(System.getenv("OPENAI_API_KEY"))

    val agent = AIAgent(
        promptExecutor = MultiLLMPromptExecutor(OpenAILLMClient(apiKey)),
        systemPrompt = "You are a helpful assistant. Answer user questions concisely.",
        llmModel = OpenAIModels.Chat.GPT4o
    )

    val result = agent.run("Hello! How can you help me?")
    println(result)
}
```

## Providers and models

Kroog supports OpenAI, Anthropic, Google, Amazon Bedrock, Azure OpenAI, DeepSeek, OpenRouter and Ollama. Model capabilities depend on the provider API used to access them.

| Model family | Integration |
| --- | --- |
| OpenAI GPT-6 Astra, Sol and Luna; GPT-6.1 Sol and Terra, GPT-6.2 Astra and Sol, GPT-6.3 Astra | OpenAI Responses. GPT-6.1 Terra and both GPT-6.2 models also support Azure Responses. Selected models additionally use Bedrock and compatible APIs |
| OpenAI GPT-5.2, GPT-5.4, GPT-5.4 mini and nano, GPT-5.5 and GPT-5.5 Pro | Direct OpenAI Responses supports hosted shell on these models and their registered snapshots. GPT-5.5 Pro supports non-streaming requests |
| OpenAI Codex models | Codex Responses with an explicitly selected account |
| Anthropic Claude Opus 5.6, Opus 5.5, Sonnet 5.5 and Fable 5.2 | Anthropic Messages, Vertex AI and Bedrock |
| Google Gemini 3.8 Flash and Gemini 4 Argon, Carbon, Hydrogen and Neon | Google client with Vertex AI support |
| DeepSeek | DeepSeek client and compatible APIs |
| Other hosted and local models | OpenRouter, Ollama and provider-specific clients |

The model table applies to `1.4.0-kroog.5`. GPT-6.3 Astra and Gemini 4 Neon were checked against the provider definitions and catalogue on 18 December 2026. Audio input and Codex support for GPT-6.3 Astra were added and checked on 23 December 2026. The other entries reflect the review of 25 November 2026. Claude Opus 5.6 was checked on 22 December 2026. See the [Koog 1.4.0 alignment audit](docs/upstream/koog-1.4.0-alignment.md).

Use `ModelCatalogue.find(id, api)` to look up token limits, reasoning settings, sampling restrictions, supported MIME types, structured output and hosted execution for a specific model and API. Check shell support with `ModelCatalogue.supportsHostedShell(id, api)`. See the [model catalogue](prompt/prompt-model/src/commonMain/kotlin/ai/koog/prompt/models/ModelCatalogue.kt) for the complete list.

Use `ModelCatalogue.compactionThresholdTokens(idOrAlias)` for the default input token count at which to compact history. If the catalogue has a default, the application can use it or supply another threshold within the serving route's input budget.

Use `ProviderApi.ANTHROPIC_MESSAGES` for direct Opus 5.6 and Fable 5.2 requests. For Carbon, Hydrogen and Neon, use `VERTEX_GEMINI_GENERATE_CONTENT`. Direct Gemini GenerateContent support for these models is pending verification. Call `forStreaming()` on the route profile for streaming token budgets and schema support.

For Codex account selection, supported models and Gemini 4 Argon configuration, see the [Codex and Argon guide](docs/codex-and-argon.md).

## Documentation

- [Koog documentation](https://docs.koog.ai/) for the framework's concepts and APIs.
- [Skills](skills/README.md) for reusable instructions and reference files.
- [Changelog](CHANGELOG.md) for release changes and migration notes.
- [Versioning](VERSIONING.md) for Kroog's release numbering.
- [Testing](TESTING.md) and [publishing](PUBLISHING.md) for contributors.

## Contributing

For changes that apply to Koog generally, contribute to [upstream Koog](https://github.com/JetBrains/koog). Issues and pull requests specific to Kroog are welcome here.

## Licence

Kroog is licensed under the [Apache 2.0 licence](LICENSE.txt).
