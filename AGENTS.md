# Koog AI Agent Framework

Koog is a Kotlin multiplatform framework for building AI agents with graph-based workflows.
It supports JVM and JS targets and integrates with multiple LLM providers
(OpenAI, Anthropic, Google, OpenRouter, Ollama) and Model Context Protocol (MCP).

For new model support, follow [Adding models](docs/adding-models.md).

## Kroog release versioning

- Use `UPSTREAM_VERSION-kroog.REVISION`. The base must match the latest incorporated Koog release.
- On an upstream version change, update the base and reset the Kroog revision to `1`.
  Increment only the suffix for subsequent releases on that same upstream base.
- Compare `gradle.properties` with the upstream alignment audit before release preparation.
  A mismatch blocks release. Koog `1.3.0` corresponds to Kroog `1.3.0-kroog.1` for the first revision.
- Update current version documentation and dependency examples together. Preserve historical tags,
  published coordinates and validation records. Follow `VERSIONING.md` and `PUBLISHING.md`.

## Project Structure

The project follows a modular architecture with a clear separation of concerns:

```
koog/
├── agents/
│   ├── agents-core/           # Core abstractions (AIAgent, AIAgentStrategy, AIAgentEnvironment)
│   ├── agents-tools/          # Tool infrastructure (Tool<TArgs, TResult>, ToolRegistry, AIAgentTool)
│   ├── agents-features-*/     # Feature implementations (memory, tracing, event handling)
│   ├── agents-mcp/           # Model Context Protocol integration
│   └── agents-test/          # Testing utilities and framework
├── prompt-*/                 # LLM interaction layer (executors, models, structured data)
├── embeddings-*/             # Vector embedding support
├── examples/                 # Reference implementations and usage patterns
└── build.gradle.kts          # Root build configuration
```

## Build & Commands

### Kreoh JVM-only scope

Kreoh currently builds, validates, publishes, and consumes Kroog for the JVM only. For Kreoh work:

- Use affected JVM tests for ordinary changes. Use module-qualified JVM publication tasks when checking packaging changes or preparing release artefacts.
- Never run the root `build` or `assemble` tasks.
- Never run the aggregate `updateLegacyAbi` or `checkLegacyAbi` tasks for Kreoh work.
- Never compile Android, JavaScript, Wasm, Native, or iOS targets.
- Never regenerate or commit Android or KLIB ABI dumps unless the user explicitly requests cross-platform work.

This JVM-only rule overrides broader multiplatform commands and quality gates elsewhere in this repository, including
`TESTING.md`, unless the user explicitly requests cross-platform work.

### JVM development commands

```bash
# Test a specific JVM module
./gradlew :agents:agents-core:jvmTest

# Compile JVM test classes for a specific module
./gradlew :agents:agents-core:jvmTestClasses

# Build the JVM JAR for a specific module
./gradlew :agents:agents-core:jvmJar

# Generate JVM publication metadata for a specific module
./gradlew :agents:agents-core:generatePomFileForJvmPublication

# Run specific test class
./gradlew :agents:agents-core:jvmTest --tests "ai.koog.agents.test.SimpleAgentMockedTest"

# Run specific test method  
./gradlew :agents:agents-core:jvmTest --tests "ai.koog.agents.test.SimpleAgentMockedTest.test AIAgent doesn't call tools by default"
```

Use the JVM publication tasks selected by CI when validating or publishing artefacts. The snapshot workflow uses
`publishJvmPublicationToCentralPortalSnapshotsRepository` and
`publishMavenPublicationToCentralPortalSnapshotsRepository`. Scope publication tasks to the intended modules where
Gradle provides module tasks, and never publish unless the user explicitly requests publication.

### Explicit cross-platform commands

The following upstream commands compile multiplatform targets. Run them only when the user explicitly requests
cross-platform work:

```bash
./gradlew build
./gradlew assemble
./gradlew jvmTest
./gradlew jsTest
./gradlew jvmTestClasses jsTestClasses
./gradlew updateLegacyAbi
./gradlew checkLegacyAbi
```

### Development Environment

- **JDK**: 17+ required for JVM target
- **Build System**: Gradle with version catalogs for dependency management
- **Targets**: JVM, JavaScript (Kotlin Multiplatform), WASM
- **IDE**: IntelliJ IDEA recommended with Kotlin plugin

## Code Style

- Follow [Kotlin Coding Conventions](https://kotlinlang.org/docs/coding-conventions.html)
- Use four spaces for indentation (consistent across all files)
- Name test functions as `testXxx` (no backticks for readability)
- Use descriptive variable and function names
- Prefer functional programming patterns where appropriate
- Use type-safe builders and DSLs for configuration
- Document public APIs with KDoc comments
- NEVER suppress compiler warnings without a good reason

## Quality Gates
Read and follow the Quality Gates section in /TESTING.md before considering any code change complete.

### Model support must reach consumers

For every model addition or change to capabilities, limits, reasoning, sampling or provider routes, review both the
provider model definitions and `ModelCatalogue` in `prompt/prompt-model`. Provider registration alone does not
complete model support. Applications consume the central catalogue for capabilities and limits.
Keep repository documentation self-contained: do not name consuming projects or include their internal setup.

- Add or update the canonical semantic profile, explicit aliases and supported provider APIs in the same change.
  For a new deployment of an existing semantic model, update its route compatibility instead of duplicating the profile.
  Keep deployment names separate from semantic IDs. When a provider uses a deployment name or versioned model ID, test the public client with that identifier and verify that the model’s limits and request restrictions still apply.
- Verify token limits, reasoning efforts, temperature restrictions, MIME types, structured output and hosted execution
  against provider evidence. Record the exact provider URL and applicable route next to each changed numerical limit. Include the calculation where a value is derived. For policy defaults cite the maintained decision or upstream implementation and distinguish chosen values from provider limits.
  Do not invent limits or declare an API supported merely because another route supports the model.
- If the catalogue cannot represent a supported model or a route-specific restriction, resolve that contract gap
  before declaring support complete. Record the unresolved gap as a release blocker.
- For a shared context window, reserve the full supported output once. The context window equals maximum input plus maximum output. Maximum output includes reasoning tokens and answer tokens together. Keep the provider's shared window in the client model and the remaining input allowance in the catalogue. Never subtract an output reservation twice. Verify the units, including decimal and binary token counts, on each route. If a separate output cap is unknown, explain the exception beside the value and do not invent a limit.
- Keep automatic compaction thresholds independent of model capacity. Document the source of each default beside it, allow callers to override it and respect smaller deployment budgets.
- Add behavioural tests for catalogue lookups, limits and supported routes, and run
  `:prompt:prompt-model:jvmTest` alongside the affected provider's module-specific JVM tests.
- Before tagging, verify catalogue lookups and profiles through the staged JVM artefacts. Follow the model support
  gates in `TESTING.md` and `PUBLISHING.md`. Passing provider tests or live inference alone does not satisfy them.

## Architecture

### Core Framework Components

**AIAgent** — Main orchestrator that executes strategies in coroutine scopes, manages tools via ToolRegistry,
runs features through AIAgentPipeline, and handles LLM communication via PromptExecutor.

**AIAgentStrategy** — Graph-based execution logic that defines workflows as subgraphs with start/finish nodes,
manages tool selection strategy, and handles termination/error reporting.

**ToolRegistry** — Centralized, type-safe tool management using a builder pattern: `ToolRegistry { tool(MyTool()) }`.
Supports registry merging with `+` operator.

**AIAgentFeature** — Extensible capabilities installed into AIAgentPipeline with configuration.
Features have unique storage keys and can intercept agent lifecycle events.

### Module Organization

1. **agents-core**: Core abstractions (`AIAgent`, `AIAgentStrategy`, `AIAgentEnvironment`)
2. **agents-tools**: Tool infrastructure (`Tool<TArgs, TResult>`, `ToolRegistry`, `AIAgentTool`)
3. **agents-features-***: Feature implementations (memory, tracing, event handling)
4. **agents-mcp**: Model Context Protocol integration
5. **prompt-***: LLM interaction layer (executors, models, structured data)
6. **embeddings-***: Vector embedding support
7. **examples**: Reference implementations and usage patterns

### Key Architectural Patterns

- **State Machine Graphs**: Agents execute as node graphs with typed edges
- **Feature Pipeline**: Extensible behavior via installable features with lifecycle hooks
- **Environment Abstraction**: Safe tool execution context preventing direct tool calls
- **Type Safety**: Generics ensure compile-time correctness for tool arguments/results
- **Builder Patterns**: Fluent APIs for configuration throughout the framework

## Testing

The framework provides comprehensive testing utilities in `agents-test` module:

### LLM Response Mocking

```kotlin
val mockLLMApi = getMockExecutor(toolRegistry, eventHandler) {
    mockLLMAnswer("Hello!") onRequestContains "Hello"
    mockLLMToolCall(CreateTool, CreateTool.Args("solve")) onRequestEquals "Solve task"
    mockLLMAnswer("Default response").asDefaultResponse
}
```

### Tool Behavior Mocking

```kotlin
// Simple return value
mockTool(PositiveToneTool) alwaysReturns "The text has a positive tone."

// With additional actions
mockTool(NegativeToneTool) alwaysTells {
    println("Tool called")
    "The text has a negative tone."
}

// Conditional responses
mockTool(SearchTool) returns SearchTool.Result("Found") onArgumentsMatching {
    args.query.contains("important")
}
```

### Graph Structure Testing

```kotlin
AIAgent(...) {
    withTesting()

    testGraph("test") {
        val firstSubgraph = assertSubgraphByName<String, String>("first")
        val secondSubgraph = assertSubgraphByName<String, String>("second")

        assertEdges {
            startNode() alwaysGoesTo firstSubgraph
            firstSubgraph alwaysGoesTo secondSubgraph
        }

        verifySubgraph(firstSubgraph) {
            val askLLM = assertNodeByName<String, Message.Response>("callLLM")
            assertNodes {
                askLLM withInput "Hello" outputs Message.Assistant("Hello!")
            }
        }
    }
}
```

For comprehensive testing examples, see `agents/agents-test/TESTING.md`.

## Security

### API Key Management

- **NEVER** commit API keys or secrets to the repository
- Use environment variables for all sensitive configuration
- Store test API keys in a local environment only
- Required environment variables for integration tests:
    - `ANTHROPIC_API_TEST_KEY`
    - `GEMINI_API_TEST_KEY`
    - `MISTRAL_AI_API_TEST_KEY`
    - `OLLAMA_IMAGE_URL`
    - `OPEN_AI_API_TEST_KEY`
    - `OPEN_ROUTER_API_TEST_KEY`

### Tool Execution Safety

- Tools execute within controlled `AIAgentEnvironment` contexts
- Direct tool calls are prevented outside agent execution
- Use type-safe tool arguments to prevent injection attacks
- Validate all external inputs in tool implementations

### Dependency Security

- Regularly update dependencies using Gradle version catalogs
- Use specific version ranges to avoid supply chain attacks
- Review dependencies for known vulnerabilities
- Follow the principle of the least privilege in tool implementations

## Configuration

### Environment Setup

Set environment variables for integration testing (never commit API keys):

```bash
# Export in your shell or IDE run configuration
export ANTHROPIC_API_TEST_KEY=your_key_here
export DEEPSEEK_API_TEST_KEY=your_key_here
export GEMINI_API_TEST_KEY=your_key_here
export MISTRAL_AI_API_TEST_KEY=your_key_here
export OLLAMA_IMAGE_URL=http://localhost:11434
export OPEN_AI_API_TEST_KEY=your_key_here
export OPEN_ROUTER_API_TEST_KEY=your_key_here

# Or add to ~/.bashrc, ~/.zshrc, or IDE environment variables
```

### Gradle Configuration

- Uses version catalogs (`gradle/libs.versions.toml`) for dependency management
- Multiplatform configuration in `build.gradle.kts`
- Test configuration supports both JVM and JS targets

### Development Environment Requirements

- **JDK**: 17+ (OpenJDK recommended)
- **IDE**: IntelliJ IDEA with Kotlin Multiplatform plugin
- **Optional**: Docker for Ollama local testing

## Development Workflow

### Branch Strategy

- Base development PRs for features and bug fixes on `master`, the branch checked by JVM CI.
- Use descriptive branch names: `feature/agent-memory`, `fix/tool-registry-bug`

### Code Quality

- For Kreoh work, run the narrowest module-specific JVM tests that cover the change. The tagged release workflow builds the publication inventory.
- Do not run root builds or compile non-JVM targets unless the user explicitly requests cross-platform work.
- For explicitly requested upstream cross-platform work, run the applicable multiplatform tests and build checks.
- Follow established patterns in existing code
- Add tests for new functionality
- Update documentation for API changes

### Commit Guidelines

- Use conventional commit format: `feat:`, `fix:`, `docs:`, `test:`
- Include issue references where applicable
- Keep commits focused and atomic
