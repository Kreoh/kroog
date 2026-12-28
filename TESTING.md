# Testing Guidelines

When making changes in the project, please make sure that the corresponding tests are not failing.

## JVM continuous integration

Pull requests to `master` and pushes to `master` lint changed Kotlin files first, then run the affected JVM tests on the same runner. Documentation-only changes outside build inputs skip Gradle. The required GitHub check is `JVM checks result`.

Use JDK 21 and run `bash .github/scripts/check-jvm.sh` for working tree changes against `HEAD`. Pass `--base origin/master` to include changes committed on your branch. The selector uses Gradle’s JVM source sets, test tasks and project dependencies. A change to test code or test resources selects its own module. A production change also selects downstream modules whose JVM code or tests depend on it. The integration tests and skills API consumer compilation run when affected. Shared build inputs such as the version catalogue and convention plugin implementation affect the entire suite. Gradle compiles dependencies as required and runs independent tasks with up to four workers.

CI uploads its Gradle profile and test reports when available. To exercise the test selector itself, run `bash .github/scripts/test-affected-jvm.sh`. Changes to the selector or its scripts run this regression automatically.

To run the complete JVM test suite explicitly, use `bash .github/scripts/check-jvm.sh --full`.

Maven release and snapshot publication remain manual workflows. The manual OpenAI hosted execution workflow runs paid tests only from `master` and requires `OPENAI_API_KEY` or `OPEN_AI_API_TEST_KEY` in repository secrets. Other credentialled provider checks can be run explicitly using the commands below. A2A protocol conformance runs separately for changes to its published protocol modules. Upstream example, documentation deployment and non-JVM workflows are not part of Kroog CI.

Run `bash .github/scripts/check-lint.sh origin/master` to lint changed Kotlin files, or append `ktlintFormat` to format them. CI compares PRs with their base commit and pushes with their previous commit, so unrelated upstream formatting does not block changes.

Enable the pre-commit hook once per clone with `git config --local core.hooksPath .githooks`. Use JDK 21 through `JAVA_HOME`, or set `git config --local kroog.javaHome /path/to/jdk-21` when your shell or IDE uses another JDK by default. The hook checks staged changes against `HEAD` with the same lint and affected-test scripts as CI. It can reuse local build outputs when the checkout matches the staged contents. For partial commits it checks the staged files in a temporary checkout and preserves local edits.

## Quality Gates

These rules are non-negotiable and apply to **every** change that touches production code.

### Definition of Done for any code change

A change is NOT done until ALL of the following are true:

1. **Tests exist for every newly added or modified code path.**
    - New public function/class → new unit test covering happy path + at least one edge case.
    - Bug fix → a regression test that fails WITHOUT the fix and passes WITH it.
    - Behavior change → existing tests updated to reflect the new contract.
2. **Tests actually run and pass locally** through the affected module-specific JVM test tasks.
   Do NOT report a task as complete based on "it compiles". Compilation ≠ tests pass.
3. **Changes to packaging are verified against the affected JVM artefact.** The stable release workflow builds and validates the complete publication inventory.
4. **No suppressed warnings, no `@Ignore`, no `@Disabled`, no commented-out assertions** were introduced to make tests pass.
5. **Public API changes** (new/removed/renamed public symbols) are documented with KDoc.

If any gate fails, fix the underlying issue. Do NOT weaken the test, disable it, or mark
the task complete with a caveat. If the gate genuinely cannot be satisfied, stop and ask the user.

### Model support gate

Every addition or change to a provider model requires a consumer-facing catalogue review.
The provider's `LLModel` definitions and registry and `ModelCatalogue` are separate contracts.
A successful provider request does not establish that catalogue consumers can discover the model.

Before declaring model support complete:

- [ ] List every affected canonical semantic ID, explicit alias and provider API.
- [ ] Verify that `ModelCatalogue.find()` resolves each semantic ID and supported alias to the intended profile.
      A new provider deployment of an existing model must use the established semantic ID and reviewed route compatibility.
- [ ] Check the profile's publisher, kind, input and output limits, reasoning efforts and budgets, temperature
      restrictions, supported MIME types, structured output and hosted execution against provider evidence.
      Check context-window and input-limit semantics explicitly.
- [ ] Check supported, explicitly unsupported and undeclared routes through `compatibility()`. Do not assume
      that capabilities are identical across provider APIs.
- [ ] Add regression tests that fail when the affected profile, alias or route declaration is omitted or wrong.
      Verify that each shared window equals the available input plus the combined reasoning and answer allowance. Exercise model-specific compaction defaults, aliases, route limits and unknown models through public lookups. Cite the exact source next to each numerical limit and policy default in the implementation.
- [ ] Run the catalogue JVM tests and the affected provider JVM tests, and record their commands and results.
- [ ] Resolve any catalogue contract gap before release, including model kinds, publishers, unknown limits
      or restrictions that vary by route.

For Kreoh work, use module-qualified JVM tasks only:

```shell
./gradlew :prompt:prompt-model:jvmTest
./gradlew :prompt:prompt-executor:prompt-executor-clients:<provider-module>:jvmTest
```

The JVM-only scope in `AGENTS.md` overrides broader commands elsewhere in this document.
Provider unit tests, live inference, compilation and publication checks each cover different contracts.
Release validation must additionally exercise catalogue discovery from the staged artefacts as described in
`PUBLISHING.md`.

### Test planning checklist (use before writing any test)

Before writing a test, make sure these points are clear:

1. **What behavior is under test?** (not "what function" — what observable behavior)
2. **What are the inputs / preconditions?** Include the boundary and error cases.
3. **What is the expected observable outcome?** Return value, thrown exception, state change, emitted event.
4. **What is the minimal test double setup?** Prefer the framework's `getMockExecutor` / `mockTool` over hand-rolled
   mocks.
5. **Which source set does the test belong in?** (`commonTest` when platform-agnostic, else `jvmTest` / `jsTest`.)

If any of these is unclear, the implementation itself is probably under-specified — pause and clarify.

### Verification checklist

Before considering the change complete, confirm:

- [ ] Which tests were added or modified (file paths + test names).
- [ ] The exact Gradle command that was run and its result (pass/fail count).
- [ ] Whether any Quality Gate was skipped, and why.
- [ ] For model changes, the completed model support gate and catalogue test evidence.

If this checklist cannot be filled in truthfully, the task is not done.

## Running unit tests

This project uses Kotlin Multiplatform with JVM tests located in the `jvmTest` source sets.

### Running all JVM tests

To run all JVM tests in the project:

```bash
./gradlew jvmTest
```

### Running tests from a specific module

To run JVM tests from a specific module:

```bash
./gradlew :<module>:jvmTest
```

For example, to run JVM tests from the agents-test module:

```bash
./gradlew :agents:agents-test:jvmTest
```

### Running a specific test class

To run a specific test class:

```bash
./gradlew :<module>:jvmTest --tests "fully.qualified.TestClassName"
```

For example:

```bash
./gradlew :agents:agents-test:jvmTest --tests "ai.koog.agents.test.SimpleAgentMockedTest"
```

## Running integration tests

Integration tests are located in the `integration-tests` module and are used to test interactions with external LLM
services.

### Running all integration tests

To run all integration tests in the project:

```bash
./gradlew jvmIntegrationTest
```

### Running integration tests from a specific module

To run integration tests from a specific module:

```bash
./gradlew :<module>:jvmIntegrationTest
```

For example, to run integration tests from the integration-tests module:

```bash
./gradlew :integration-tests:jvmIntegrationTest
```

### Running a specific integration test

Integration test methods are prefixed with `integration_` to distinguish them from unit tests. To run a specific
integration test:

```bash
./gradlew :<module>:jvmIntegrationTest --tests "fully.qualified.TestClassName.integration_testMethodName"
```

For example:

```bash
./gradlew :integration-tests:jvmIntegrationTest --tests "ai.koog.integration.tests.SingleLLMPromptExecutorIntegrationTest.integration_testExecute"
```

### Cross-provider conversation replay

The compatibility gate has two parts. Run `./gradlew :integration-tests:replayRequestTest` for deterministic JVM checks of outgoing provider requests. These checks cover tool IDs, call/result pairing, order, status and compatible reasoning replay. Enabling the live suite also runs this gate. The live matrix generates histories on pinned source routes and submits them to the selected destinations. A conversion error or rejected destination request fails the live check. A missing source fixture leaves its destinations untested.

The number, text and error code-output cases send a portable transcript containing the executed code and output. Native file, image and expired-container cases target Responses. User-image support alone does not qualify a route for native image-bearing tool results. Failure diagnostics report exception class and HTTP status without provider error text.

The model’s answer is a separate diagnostic. A refusal, an extra tool call, malformed JSON or a wrong receipt can help identify a request worth inspecting. An answer mismatch alone does not fail provider acceptance. The status case submits both the original and inverted flags. The request tests use deterministic fixtures; live acceptance alone does not prove that every field in a particular live request was correct.

For example, replay parallel tool calls between the two Sonnet routes:

```bash
KROOG_REPLAY_LIVE=1 \
KROOG_REPLAY_CASES=parallel-repeated-tool \
KROOG_REPLAY_SOURCES=vertex-sonnet,bedrock-sonnet \
KROOG_REPLAY_DESTINATIONS=vertex-sonnet,bedrock-sonnet \
./gradlew :integration-tests:jvmIntegrationTest --rerun \
  --tests 'ai.koog.integration.tests.client.CrossProviderReplayIntegrationTest.integration_testReplayMatrix'
```

Omit the source and destination filters to select all eight routes as sources and destinations. A history can exercise up to 64 ordered pairs. Capability checks and unsuccessful source generations reduce the number of destination checks. Omit the case filter to run every applicable history plus sampled three-route continuations. Each run calls paid endpoints. The Gradle task's `--rerun` option requests fresh live results.

| Route | Connection settings |
|---|---|
| `openai-responses` | `OPENAI_API_KEY`, optionally `OPENAI_BASE_URL` |
| `vertex-gemini`, `vertex-sonnet` | `VERTEX_PROJECT_ID`, `VERTEX_ACCESS_TOKEN`, optionally `VERTEX_GEMINI_LOCATION` and `VERTEX_ANTHROPIC_LOCATION` |
| `bedrock-sonnet` | `AWS_REGION`, `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN` for temporary credentials and `BEDROCK_SONNET_MODEL_ID` for a specific inference profile |
| `tensorx-glm`, `tensorx-kimi`, `tensorx-qwen`, `tensorx-deepseek` | `TENSORX_BASE_URL`, `TENSORX_API_KEY` |

For the focused parallel-call regression, use the same opt-in flag and run `--tests '*VertexBedrockParallelReplayIntegrationTest*'`. This exercises Sonnet and Opus on Vertex and Bedrock. Set `BEDROCK_OPUS_MODEL_ID` if Opus requires a specific inference profile. Each case checks that Bedrock accepts both grouped and split results from the same Vertex turn. It reports the labelled answer for each shape as a diagnostic.

The expired-container case requires an expired container ID in `KROOG_REPLAY_EXPIRED_CONTAINER_ID`. File lookup and cited search use test tools with controlled records. Hosted execution cases call the provider's execution tool.

Case names and their source and destination capability checks are in `ReplayHistories.kt`. Standard output records the case and actual route for each attempt.

### OpenAI hosted shell live checks

Run the opt-in hosted shell checks with a direct OpenAI API key in `OPENAI_API_KEY` or `OPEN_AI_API_TEST_KEY`. These tests call paid endpoints and create temporary provider containers. They verify automatic container creation, streamed shell output, file persistence, native history replay, a follow-up with execution disabled, file download integrity and container deletion. The Python Code Interpreter case provides a baseline using the same model.

```shell
KROOG_HOSTED_EXECUTION_LIVE=1 ./gradlew :integration-tests:jvmIntegrationTest --rerun \
  --tests 'ai.koog.integration.tests.client.HostedExecutionLiveIntegrationTest*'
```

Timing output separates explicit container provisioning, the first streamed result, the complete cold response, a warm non-streamed response and file download. One sample per path is a functionality check, not a latency guarantee. Timeouts guard against hangs; elapsed time is not a correctness assertion. Missing credentials fail an explicitly enabled run. Tests delete observed test-owned containers in cleanup and report when provider failure prevents confirming deletion.

### Required API tokens for integration tests

Integration tests that interact with LLM services require API tokens to be set as environment variables:

- `ANTHROPIC_API_TEST_KEY` - Required for tests using Anthropic's Claude models
- `DEEPSEEK_API_TEST_KEY` - Required for tests using DeepSeek
- `GEMINI_API_TEST_KEY` - Required for tests using Google's Gemini models
- `MISTRAL_AI_API_TEST_KEY` - Required for tests using MistralAI
- `OPEN_AI_API_TEST_KEY` - Required for tests using OpenAI's models
- `OPEN_ROUTER_API_TEST_KEY` - Required for tests using OpenRouter

You need to set these environment variables before running the integration tests that use the corresponding LLM clients.
To simplify development, you can also create `env.properties` file (already gitignored) using [env.template.propertes](./integration-tests/env.template.properties) as a template.
Then properties specified there would be automatically applied as environment variables when you run any test task.

### Skipping tests for specific LLM providers

If you don't have API keys for certain LLM providers, you can skip the tests for those providers using the `skip.llm.providers` system property. This is useful when you want to run integration tests but only have API keys for some of the providers.

To skip tests for specific providers, use the `-Dskip.llm.providers` flag with a comma-separated list of provider IDs:

```bash
./gradlew :integration-tests:jvmIntegrationTest -Dskip.llm.providers=openai,google
```

This will skip all tests that use OpenAI and Google models, but still run tests for other providers like Anthropic.

Available provider IDs:
- `openai` - Skip tests using OpenAI models
- `anthropic` - Skip tests using Anthropic models
- `google` - Skip tests using Google models
- `deepseek` - Skip tests using DeepSeek models
- `openrouter` - Skip tests using OpenRouter models

You can also run a specific test class with provider skipping:

```bash
./gradlew :integration-tests:jvmIntegrationTest --tests "ai.koog.integration.tests.AIAgentIntegrationTest" -Dskip.llm.providers=anthropic,gemini
```

When tests are skipped due to provider filtering, they will be reported as "skipped" in the test results rather than "failed".

## Running Ollama tests

Ollama tests are integration tests that use the Ollama LLM client. These tests are located in the `integration-tests`
module and are prefixed with `ollama_` to distinguish them from other integration tests.

### Running Ollama tests with jvmOllamaTest

To run all Ollama tests in the project:

```bash
./gradlew jvmOllamaTest
```

To run Ollama tests from a specific module:

```bash
./gradlew :integration-tests:jvmOllamaTest
```

### Running a specific Ollama test

To run a specific Ollama test:

```bash
./gradlew :integration-tests:jvmOllamaTest --tests "fully.qualified.TestClassName.ollama_testMethodName"
```

For example:

```bash
./gradlew :integration-tests:jvmOllamaTest --tests "ai.koog.integration.tests.OllamaClientIntegrationTest.ollama_test execute simple prompt"
```

### Requirements for running Ollama tests

#### Option 1: Using Docker (default)

By default, Ollama tests use a Docker container to run the Ollama server. You need to:

1. Have Docker installed and running on your machine
2. Set the `OLLAMA_IMAGE_URL` environment variable to the URL of the Ollama image to use

For example:

```bash
export OLLAMA_IMAGE_URL="ollama/ollama:latest"
```

#### Option 2: Using a local Ollama client

Alternatively, you can use a local Ollama client:

1. Install Ollama from [https://ollama.com/download](https://ollama.com/download)
2. Pull the required model (e.g., `llama3`)
3. Comment out the `@field:InjectOllamaTestFixture` annotation in the test class
4. Manually specify the executor and model in the test

Example of modifying a test to use a local Ollama client:

```kotlin
// @ExtendWith(OllamaTestFixtureExtension::class)
class OllamaClientIntegrationTest {
    companion object {
        // @field:InjectOllamaTestFixture  // Comment out this line
        private lateinit var fixture: OllamaTestFixture

        // Manually initialize executor and model
        private val executor = SingleLLMPromptExecutor(OllamaClient("http://localhost:11434"))
        private val model = OllamaModels.Meta.LLAMA_3_2
    }

    // Test methods...
}
```

Note that when using a local Ollama client, you need to ensure that the model specified in the test is pulled and
available in your local Ollama installation.
