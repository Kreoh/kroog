# History compression

AI agents maintain a message history that includes user messages, assistant responses, tool calls, and tool responses.
This history grows with each interaction as the agent follows its strategy.

For long-running conversations, the history can become large and consume a lot of tokens.
History compression helps reduce this by summarizing the full list of messages into one or several messages that contain
only important information necessary for further agent operation.

History compression addresses key challenges in agent systems:

- Optimizes context usage. Focused and smaller contexts improve LLM performance and prevent failures from exceeding
  token limits.
- Improves performance. Compressing history reduces the number of messages the LLM processes, resulting in faster
  responses.
- Enhances accuracy. Focusing on relevant information helps the LLM remain focused and complete tasks without
  distractions.
- Reduces costs. Reducing irrelevant messages lowers token usage, decreasing the overall cost of API calls.

## When to compress history

History compression is performed at specific steps in the agent workflow:

- Between logical steps (subgraphs) of the agent strategy.
- When context becomes too long.

## History compression implementation

There are two main approaches to implementing history compression in your agent:

- In a strategy graph
- In a custom node

### History compression in a strategy graph

To compress the history in a strategy graph, you need to use the pre-defined node that compresses the current message
history into a concise summary:

* **Kotlin**: `nodeLLMCompressHistory`
* **Java**: `AIAgentNode.llmCompressHistory()`

For more information and specific examples,
see [History compression node](nodes-and-components.md#history-compression-node).

Depending on which step you decide to perform compression, the following scenarios are available:

* To compress the history when it becomes too long, check the message count in your edge
  conditions and add a history compression node. To check the history length, do the following:

* **Kotlin**: Define a helper extension.
* **Java**: Use inline lambda expressions in `.onCondition()`.

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.agent.context.AIAgentContext
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.builder.subgraph
    import ai.koog.agents.core.dsl.extension.nodeExecuteTools
    import ai.koog.agents.core.dsl.extension.nodeLLMCompressHistory
    import ai.koog.agents.core.dsl.extension.nodeLLMRequest
    import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
    import ai.koog.agents.core.dsl.extension.onTextMessage
    import ai.koog.agents.core.dsl.extension.onToolCalls
    import ai.koog.agents.core.dsl.extension.ReceivedToolResults
    -->
    ```kotlin
    // Define that the history is too long if there are more than 100 messages
    private suspend fun AIAgentContext.historyIsTooLong(): Boolean = llm.readSession { prompt.messages.size > 100 }
    
    val strategy = strategy<String, String>("execute-with-history-compression") {
        val callLLM by nodeLLMRequest()
        val executeTool by nodeExecuteTools()
        val sendToolResult by nodeLLMSendToolResults()
    
        // Compress the LLM history and keep the current ReceivedToolResults for the next node
        val compressHistory by nodeLLMCompressHistory<ReceivedToolResults>()
    
        edge(nodeStart forwardTo callLLM)
        edge(callLLM forwardTo nodeFinish onTextMessage { true })
        edge(callLLM forwardTo executeTool onToolCalls { true })
    
        // Compress history after executing any tool if the history is too long 
        edge(executeTool forwardTo compressHistory onCondition { historyIsTooLong() })
        edge(compressHistory forwardTo sendToolResult)
        // Otherwise, proceed to the next LLM request
        edge(executeTool forwardTo sendToolResult onCondition { !historyIsTooLong() })
    
        edge(sendToolResult forwardTo executeTool onToolCalls { true })
        edge(sendToolResult forwardTo nodeFinish onTextMessage { true })
    }
    ```
    <!--- KNIT example-history-compression-01.kt -->

=== "Java"

    <!--- INCLUDE
    import ai.koog.agents.core.agent.entity.AIAgentEdge;
    import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy;
    import ai.koog.agents.core.agent.entity.AIAgentNode;
    import ai.koog.prompt.message.Message;
    import ai.koog.agents.core.dsl.extension.ReceivedToolResults;
    class exampleHistoryCompressionJava01 {
        public static void main(String[] args) {
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```java
    var graph = AIAgentGraphStrategy.builder("execute-with-history-compression")
        .withInput(String.class)
        .withOutput(String.class);

    var callLLM = AIAgentNode.llmRequest(null);
    var executeTool = AIAgentNode.executeTools(null);
    var sendToolResult = AIAgentNode.llmSendToolResults(null);

    // Compress the LLM history; the carried ReceivedToolResults flows into the next node.
    var compressHistory = AIAgentNode
        .llmCompressHistory("compressHistory")
        .withInput(ReceivedToolResults.class)
        .build();

    // Edge from start to callLLM
    graph.edge(AIAgentEdge.builder()
        .from(graph.nodeStart)
        .to(callLLM)
        .build());

    // Edge from callLLM to finish on text response
    graph.edge(AIAgentEdge.builder()
        .from(callLLM)
        .to(graph.nodeFinish)
        .onTextMessage()
        .build());

    // Edge from callLLM to executeTool on tool call
    graph.edge(AIAgentEdge.builder()
        .from(callLLM)
        .to(executeTool)
        .onToolCalls()
        .build());

    // Compress history after executing any tool if the history is too long
    graph.edge(AIAgentEdge.builder()
        .from(executeTool)
        .to(compressHistory)
        .onCondition((message, ctx) ->
            ctx.getLlm().readSession(session ->
                session.getPrompt().getMessages().size() > 100
            )
        )
        .build());

    graph.edge(compressHistory, sendToolResult);

    // Otherwise, proceed to the next LLM request
    graph.edge(AIAgentEdge.builder()
        .from(executeTool)
        .to(sendToolResult)
        .onCondition((message, ctx) ->
            ctx.getLlm().readSession(session ->
                session.getPrompt().getMessages().size() <= 100
            )
        )
        .build());

    // Edge from sendToolResult to executeTool on tool call
    graph.edge(AIAgentEdge.builder()
        .from(sendToolResult)
        .to(executeTool)
        .onToolCalls()
        .build());

    // Edge from sendToolResult to finish on text response
    graph.edge(AIAgentEdge.builder()
        .from(sendToolResult)
        .to(graph.nodeFinish)
        .onTextMessage()
        .build());
    ```
    <!--- KNIT exampleHistoryCompressionJava01.java -->

In this example, the strategy checks if the history is too long after each tool call.
The history is compressed before sending the tool result back to the LLM. This prevents the context from growing during
long conversations.

* To compress the history between the logical steps (subgraphs) of your strategy, you can implement your strategy as
  follows:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.builder.subgraph
    import ai.koog.agents.core.dsl.extension.nodeLLMCompressHistory
    -->
    ```kotlin
    val strategy = strategy<String, String>("execute-with-history-compression") {
        val collectInformation by subgraph<String, String> {
            // Some steps to collect the information
        }
        val compressHistory by nodeLLMCompressHistory<String>()
        val makeTheDecision by subgraph<String, String> {
            // Some steps to make the decision based on the current compressed history and collected information
        }
        
        nodeStart then collectInformation then compressHistory then makeTheDecision
    }
    ```
    <!--- KNIT example-history-compression-02.kt -->

=== "Java"

    <!--- INCLUDE
    import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy;
    import ai.koog.agents.core.agent.entity.AIAgentNode;
    import ai.koog.agents.core.agent.entity.AIAgentSubgraph;
    import java.util.Collections;
    class exampleHistoryCompressionJava02 {
        public static void main(String[] args) {
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```java
    var graph = AIAgentGraphStrategy.builder("execute-with-history-compression")
        .withInput(String.class)
        .withOutput(String.class);

    // Subgraph to collect information
    var collectInformation = AIAgentSubgraph.builder("collectInformation")
        .withInput(String.class)
        .withOutput(String.class)
        .limitedTools(Collections.emptyList())
        .withTask(input -> "Collect information based on: " + input)
        .build();

    // Compress history after collecting information
    var compressHistory = AIAgentNode
        .llmCompressHistory("compressHistory")
        .withInput(String.class)
        .build();

    // Subgraph to make decision based on compressed history
    var makeTheDecision = AIAgentSubgraph.builder("makeTheDecision")
        .withInput(String.class)
        .withOutput(String.class)
        .limitedTools(Collections.emptyList())
        .withTask(input -> "Make a decision based on the information")
        .build();

    // Build the flow: start -> collectInformation -> compressHistory -> makeTheDecision -> finish
    graph.edge(graph.nodeStart, collectInformation);
    graph.edge(collectInformation, compressHistory);
    graph.edge(compressHistory, makeTheDecision);
    graph.edge(makeTheDecision, graph.nodeFinish);
    ```
    <!--- KNIT exampleHistoryCompressionJava02.java -->

In this example, the history is compressed after completing the information collection phase, but before proceeding to
the decision-making phase.

### History compression in a custom node

If you are implementing a custom node, you can compress history using the `replaceHistoryWithTLDR()` function (Kotlin)
as follows:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.builder.subgraph
    val strategy = strategy<String, String>("strategy_name") {
        val node by node<Unit, Unit> {
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```kotlin
    llm.writeSession {
        replaceHistoryWithTLDR()
    }
    ```
    <!--- KNIT example-history-compression-03.kt -->

This approach gives you more flexibility to implement compression at any point in your custom node logic, based on your
specific requirements.

To learn more about custom nodes, see [Custom nodes](custom-nodes.md).

## History compression strategies

You can customize the compression process using the optional `strategy` parameter:

* **Kotlin**: Pass the strategy to `nodeLLMCompressHistory(strategy=...)` or `replaceHistoryWithTLDR(strategy=...)`.
* **Java**: Use the `.compressionStrategy()` builder method.

The framework provides several built-in strategies.

If a summary request fails, is cancelled or returns no text, the summarising strategies throw an exception and restore the
original prompt.

### WholeHistory (Default)

The default strategy that compresses the entire history into one TLDR message that summarizes what has been achieved so
far.
This strategy works well for most general use cases where you want to maintain awareness of the entire conversation
context while reducing token usage.

You can use it as follows:

* In a strategy graph:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.builder.subgraph
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
    import ai.koog.agents.core.dsl.extension.nodeLLMCompressHistory
    typealias ProcessedInput = String
    val strategy = strategy<String, String>("strategy_name") {
        val node by node<Unit, Unit> {
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```kotlin
    val compressHistory by nodeLLMCompressHistory<ProcessedInput>(
        strategy = HistoryCompressionStrategy.WholeHistory
    )
    ```
    <!--- KNIT example-history-compression-04.kt -->

=== "Java"

    <!--- INCLUDE
    import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy;
    import ai.koog.agents.core.agent.entity.AIAgentNode;
    import ai.koog.agents.core.agent.entity.AIAgentSubgraph;
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy;
    class exampleHistoryCompressionJava03 {
        public static void main(String[] args) {
            var graph = AIAgentGraphStrategy.builder("execute-with-history-compression")
                .withInput(String.class)
                .withOutput(String.class);
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```java
    // Using WholeHistory strategy in a compression node
    var compressHistory = AIAgentNode
        .llmCompressHistory("compressHistory")
        .withInput(String.class)
        .compressionStrategy(HistoryCompressionStrategy.WholeHistory)
        .build();

    // Note: This example only shows the node creation.
    // You would need to add edges and other nodes to complete the graph.
    ```
    <!--- KNIT exampleHistoryCompressionJava03.java -->

* In a custom node:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.builder.subgraph
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
    val strategy = strategy<String, String>("strategy_name") {
        val node by node<Unit, Unit> {
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```kotlin
    llm.writeSession {
        replaceHistoryWithTLDR(strategy = HistoryCompressionStrategy.WholeHistory)
    }
    ```
    <!--- KNIT example-history-compression-05.kt -->

=== "Java"

    <!--- INCLUDE
    import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy;
    import ai.koog.agents.core.agent.entity.AIAgentNode;
    import ai.koog.agents.core.agent.entity.AIAgentSubgraph;
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy;
    class exampleHistoryCompressionJava05 {
        public static void main(String[] args) {
            var graph = AIAgentGraphStrategy.builder("execute-with-history-compression")
                .withInput(String.class)
                .withOutput(String.class);
        var compressHistory = AIAgentNode.builder()
            .withInput(String.class)
            .withOutput(String.class)
            .withAction((input, ctx) -> {
    -->
    <!--- SUFFIX
                    return null;
            })
            .build();
        }
    }
    -->
    ```java
    ctx.getLlm().writeSession(session -> {
        session.replaceHistoryWithTLDR(HistoryCompressionStrategy.WholeHistory);
        return null;
    });
    ```
    <!--- KNIT exampleHistoryCompressionJava04.java -->

### Tiered

The tiered strategy summarises older conversation turns into one compact message and retains the newest user-led turns
as a recent tier. Set `preserveRecentTurns` to the minimum number of recent turns that must remain uncompressed. Turn
boundaries start at ordinary user messages, so each retained custom tool call stays with its result.

Both tiers use Koog's provider-neutral message representation. The strategy removes provider response identifiers,
encrypted reasoning, reasoning replay data, raw responses, cache directives, and provider-hosted execution items before
requesting or storing the summary. Ordinary text, user attachments, and complete custom-tool exchanges keep their typed
representation. The resulting history can be sent through any Koog provider without replaying another provider's
private state. The session's configured missing-tool conversion still applies when sending the summary request;
by default, tool calls and results whose definitions are absent from the request are described as attributed JSON text.

The continuation prompt asks for concise context: the objective, constraints, decisions, exact facts and identifiers,
unfinished work, and attribution to the user, assistant and tools. It distinguishes completed actions from proposals,
omits empty or repeated sections, and excludes summarisation directions and runtime commentary from the user's task.

The runtime prefixes the text-only assistant summary with `[Kroog conversation handover]` followed by a newline and a
receiving frame. The frame identifies historical context followed by recent turns. It preserves source attribution,
distinguishes completed work from proposals, and explains that historical tool use does not establish current tool
capabilities. The summary remains an assistant message and gains no system instruction authority.

On later compression, a text-only assistant message with that exact prefix before the first user message is recognised
as a previous handover, including after a plain-text round trip. Its body is supplied once, separately labelled from
newly covered typed messages. The model is asked to retain valid prior state, replace superseded decisions and remove
resolved work. Unmarked preambles and embedded marker mentions remain ordinary covered messages. The runtime removes
its exact receiving frame if the model echoes it, so repeated compression does not nest frames.

`HistoryCompressionStrategy.Tiered(preserveRecentTurns, summaryParams, tokenizer, onCompression)` adds optional settings.
The second argument is required for this overload and may be null; the original one-argument factory and
`TieredHistoryCompressionStrategy(Int)` remain available. `preserveRecentTurns` must be positive.

- `summaryParams` is a full typed `LLMParams` replacement used only for the summary request. Null inherits the current
  settings. Use supported provider parameter types to select summary reasoning and `maxTokens`; no reasoning default
  or model override is introduced. An explicit summary `maxTokens` is described as a ceiling, with shorter output
  encouraged. Answer parameters are restored after compression. Both inherited and overridden OpenAI Responses
  parameters independently clear saved code-interpreter container identifiers while preserving execution settings,
  input files and other parameters.
- `tokenizer` optionally estimates tokens using `PromptTokenizer.tokenCountFor(Prompt)` on the exact original and final
  full prompts, including the receiving frame and retained turns.
- `onCompression` optionally receives `(beforeTokens, afterTokens)` once after successful compression and both counts.
  It requires a tokenizer. Expansion is reported and accepted; counts do not enforce a budget.

If there are no older turns to summarise, the strategy leaves the prompt unchanged and performs no summary request,
token counts or callback. Summary failures, blank output, cancellation, estimator errors and callback errors restore
the exact original prompt and propagate the same exception. External callback side effects cannot be rolled back.

Use the same strategy with a compression node or `replaceHistoryWithTLDR()`:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
    import ai.koog.agents.core.dsl.extension.nodeLLMCompressHistory
    typealias ProcessedInput = String
    val strategy = strategy<String, String>("strategy_name") {
        val node by node<Unit, Unit> {
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```kotlin
    val compressHistory by nodeLLMCompressHistory<ProcessedInput>(
        strategy = HistoryCompressionStrategy.Tiered(preserveRecentTurns = 3)
    )
    ```
    <!--- KNIT example-history-compression-06.kt -->

=== "Java"

    <!--- INCLUDE
    import ai.koog.agents.core.agent.entity.AIAgentNode;
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy;
    class exampleHistoryCompressionTieredJava {
        public static void main(String[] args) {
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```java
    var compressHistory = AIAgentNode
        .llmCompressHistory("compressHistory")
        .withInput(String.class)
        .compressionStrategy(HistoryCompressionStrategy.Tiered(3))
        .build();
    ```
    <!--- KNIT exampleHistoryCompressionJava05.java -->

### FromLastNMessages

The strategy compresses only the last `n` messages into a TLDR message and completely discards earlier messages.
This is useful when only the latest achievements of the agent (or the latest discovered facts, the latest context) are
relevant for solving the problem.

You can use it as follows:

* In a strategy graph:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.builder.subgraph
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
    import ai.koog.agents.core.dsl.extension.nodeLLMCompressHistory
    typealias ProcessedInput = String
    val strategy = strategy<String, String>("strategy_name") {
    val node by node<Unit, Unit> {
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```kotlin
    val compressHistory by nodeLLMCompressHistory<ProcessedInput>(
        strategy = HistoryCompressionStrategy.FromLastNMessages(5)
    )
    ```
    <!--- KNIT example-history-compression-07.kt -->

=== "Java"

    <!--- INCLUDE
    import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy;
    import ai.koog.agents.core.agent.entity.AIAgentNode;
    import ai.koog.agents.core.agent.entity.AIAgentSubgraph;
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy;
    class exampleHistoryCompressionJava04 {
        public static void main(String[] args) {
            var graph = AIAgentGraphStrategy.builder("execute-with-history-compression")
                .withInput(String.class)
                .withOutput(String.class);
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```java
    // Using FromLastNMessages strategy to compress only the last 5 messages
    var compressHistory = AIAgentNode
        .llmCompressHistory("compressHistory")
        .withInput(String.class)
        .compressionStrategy(HistoryCompressionStrategy.FromLastNMessages(5))
        .build();

    // Note: This example only shows the node creation.
    // You would need to add edges and other nodes to complete the graph.
    ```
    <!--- KNIT exampleHistoryCompressionJava06.java -->

* In a custom node:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.builder.subgraph
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
    typealias ProcessedInput = String
    val strategy = strategy<String, String>("strategy_name") {
    val node by node<Unit, Unit> {
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```kotlin
    llm.writeSession {
        replaceHistoryWithTLDR(strategy = HistoryCompressionStrategy.FromLastNMessages(5))
    }
    ```
    <!--- KNIT example-history-compression-08.kt -->

=== "Java"

    <!--- INCLUDE
    import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy;
    import ai.koog.agents.core.agent.entity.AIAgentNode;
    import ai.koog.agents.core.agent.entity.AIAgentSubgraph;
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy;
    class exampleHistoryCompressionJava07 {
        public static void main(String[] args) {
            var graph = AIAgentGraphStrategy.builder("execute-with-history-compression")
                .withInput(String.class)
                .withOutput(String.class);
        var compressHistory = AIAgentNode.builder()
            .withInput(String.class)
            .withOutput(String.class)
            .withAction((input, ctx) -> {
    -->
    <!--- SUFFIX
                    return null;
            })
            .build();
        }
    }
    -->
    ```java
    ctx.getLlm().writeSession(session -> {
        session.replaceHistoryWithTLDR(HistoryCompressionStrategy.FromLastNMessages(5));
        return null;
    });
    ```
    <!--- KNIT exampleHistoryCompressionJava07.java -->

### Chunked

The strategy splits the whole message history into chunks of a fixed size and compresses each chunk independently into a
TLDR message.
This is useful when you need not only the concise TLDR of what has been done so far but also want to keep track of the
overall progress, and some older information might also be important.

You can use it as follows:

* In a strategy graph:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.builder.subgraph
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
    import ai.koog.agents.core.dsl.extension.nodeLLMCompressHistory
    typealias ProcessedInput = String
    val strategy = strategy<String, String>("strategy_name") {
    val node by node<Unit, Unit> {
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```kotlin
    val compressHistory by nodeLLMCompressHistory<ProcessedInput>(
        strategy = HistoryCompressionStrategy.Chunked(10)
    )
    ```
    <!--- KNIT example-history-compression-09.kt -->

=== "Java"

    <!--- INCLUDE
    import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy;
    import ai.koog.agents.core.agent.entity.AIAgentNode;
    import ai.koog.agents.core.agent.entity.AIAgentSubgraph;
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy;
    class exampleHistoryCompressionJava08 {
    public static void main(String[] args) {
        var graph = AIAgentGraphStrategy.builder("execute-with-history-compression")
            .withInput(String.class)
            .withOutput(String.class);
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```java
    // Using Chunked strategy to compress history in chunks of 10 messages
    var compressHistory = AIAgentNode
        .llmCompressHistory("compressHistory")
        .withInput(String.class)
        .compressionStrategy(HistoryCompressionStrategy.Chunked(10))
        .build();

    // Note: This example only shows the node creation.
    // You would need to add edges and other nodes to complete the graph.
    ```
    <!--- KNIT exampleHistoryCompressionJava08.java -->

* In a custom node:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.builder.subgraph
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
    typealias ProcessedInput = String
    val strategy = strategy<String, String>("strategy_name") {
    val node by node<Unit, Unit> {
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```kotlin
    llm.writeSession {
        replaceHistoryWithTLDR(strategy = HistoryCompressionStrategy.Chunked(10))
    }
    ```
    <!--- KNIT example-history-compression-10.kt -->

=== "Java"

    <!--- INCLUDE
    import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy;
    import ai.koog.agents.core.agent.entity.AIAgentNode;
    import ai.koog.agents.core.agent.entity.AIAgentSubgraph;
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy;
    class exampleHistoryCompressionJava09 {
        public static void main(String[] args) {
            var graph = AIAgentGraphStrategy.builder("execute-with-history-compression")
                .withInput(String.class)
                .withOutput(String.class);
        var compressHistory = AIAgentNode.builder()
            .withInput(String.class)
            .withOutput(String.class)
            .withAction((input, ctx) -> {
    -->
    <!--- SUFFIX
                    return null;
            })
            .build();
        }
    }
    -->
    ```java
    ctx.getLlm().writeSession(session -> {
        session.replaceHistoryWithTLDR(HistoryCompressionStrategy.Chunked(10));
        return null;
    });
    ```
    <!--- KNIT exampleHistoryCompressionJava09.java -->

### FactRetrievalHistoryCompressionStrategy

The strategy searches for specific facts relevant to the provided list of concepts in the history and retrieves them.
It changes the whole history to just these facts and leaves them as context for future LLM requests.
This is useful when you have an idea of what exact facts will be relevant for the LLM to perform better on the task.

You can use it as follows:

* In a strategy graph:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.builder.subgraph
    import ai.koog.agents.core.dsl.extension.nodeLLMCompressHistory
    import ai.koog.agents.core.dsl.extension.FactRetrievalHistoryCompressionStrategy
    import ai.koog.agents.core.dsl.extension.Concept
    import ai.koog.agents.core.dsl.extension.FactType
    typealias ProcessedInput = String
    val strategy = strategy<String, String>("strategy_name") {
    val node by node<Unit, Unit> {
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```kotlin
    val compressHistory by nodeLLMCompressHistory<ProcessedInput>(
        strategy = FactRetrievalHistoryCompressionStrategy(
            Concept(
                keyword = "user_preferences",
                // Description to the LLM -- what specifically to search for
                description = "User's preferences for the recommendation system, including the preferred conversation style, theme in the application, etc.",
                // LLM would search for multiple relevant facts related to this concept:
                factType = FactType.MULTIPLE
            ),
            Concept(
                keyword = "product_details",
                // Description to the LLM -- what specifically to search for
                description = "Brief details about products in the catalog the user has been checking",
                // LLM would search for multiple relevant facts related to this concept:
                factType = FactType.MULTIPLE
            ),
            Concept(
                keyword = "issue_solved",
                // Description to the LLM -- what specifically to search for
                description = "Was the initial user's issue resolved?",
                // LLM would search for a single answer to the question:
                factType = FactType.SINGLE
            )
        )
    )
    ```
    <!--- KNIT example-history-compression-11.kt -->

=== "Java"

    <!--- INCLUDE
    import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy;
    import ai.koog.agents.core.agent.entity.AIAgentNode;
    import ai.koog.agents.core.environment.ReceivedToolResult;
    import ai.koog.agents.core.dsl.extension.FactRetrievalHistoryCompressionStrategy;
    import ai.koog.agents.core.dsl.extension.Concept;
    import ai.koog.agents.core.dsl.extension.FactType;
    class exampleHistoryCompressionJava06 {
    public static void main(String[] args) {
        var graph = AIAgentGraphStrategy.builder("execute-with-history-compression")
            .withInput(String.class)
            .withOutput(String.class);
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```java
    // Using FactRetrievalHistoryCompressionStrategy strategy to extract specific facts
    var compressHistory = AIAgentNode
        .llmCompressHistory("compressHistory")
        .withInput(ReceivedToolResult.class)
        .compressionStrategy(new FactRetrievalHistoryCompressionStrategy(
            new Concept(
                "user_preferences",
                "User's preferences for the recommendation system, including the preferred conversation style, theme in the application, etc.",
                FactType.MULTIPLE
            ),
            new Concept(
                "product_details",
                "Brief details about products in the catalog the user has been checking",
                FactType.MULTIPLE
            ),
            new Concept(
                "issue_solved",
                "Was the initial user's issue resolved?",
                FactType.SINGLE
            )
        ))
        .build();

        // Note: This example only shows the node creation.
        // You would need to add edges and other nodes to complete the graph.
    ```
    <!--- KNIT exampleHistoryCompressionJava10.java -->

* In a custom node:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.builder.subgraph
    import ai.koog.agents.core.dsl.extension.FactRetrievalHistoryCompressionStrategy
    import ai.koog.agents.core.dsl.extension.Concept
    import ai.koog.agents.core.dsl.extension.FactType
    typealias ProcessedInput = String
    val strategy = strategy<String, String>("strategy_name") {
    val node by node<Unit, Unit> {
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```kotlin
    llm.writeSession {
        replaceHistoryWithTLDR(
            strategy = FactRetrievalHistoryCompressionStrategy(
                Concept(
                    keyword = "user_preferences", 
                    // Description to the LLM -- what specifically to search for
                    description = "User's preferences for the recommendation system, including the preferred conversation style, theme in the application, etc.",
                    // LLM would search for multiple relevant facts related to this concept:
                    factType = FactType.MULTIPLE
                ),
                Concept(
                    keyword = "product_details",
                    // Description to the LLM -- what specifically to search for
                    description = "Brief details about products in the catalog the user has been checking",
                    // LLM would search for multiple relevant facts related to this concept:
                    factType = FactType.MULTIPLE
                ),
                Concept(
                    keyword = "issue_solved",
                    // Description to the LLM -- what specifically to search for
                    description = "Was the initial user's issue resolved?",
                    // LLM would search for a single answer to the question:
                    factType = FactType.SINGLE
                )
            )
        )
    }
    ```
    <!--- KNIT example-history-compression-12.kt -->

=== "Java"

    <!--- INCLUDE
    import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy;
    import ai.koog.agents.core.agent.entity.AIAgentNode;
    import ai.koog.agents.core.agent.entity.AIAgentSubgraph;
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy;
    import ai.koog.agents.core.dsl.extension.FactRetrievalHistoryCompressionStrategy;
    import ai.koog.agents.core.dsl.extension.Concept;
    import ai.koog.agents.core.dsl.extension.FactType;
    class exampleHistoryCompressionJava11 {
        public static void main(String[] args) {
            var graph = AIAgentGraphStrategy.builder("execute-with-history-compression")
                .withInput(String.class)
                .withOutput(String.class);
        var compressHistory = AIAgentNode.builder()
            .withInput(String.class)
            .withOutput(String.class)
            .withAction((input, ctx) -> {
    -->
    <!--- SUFFIX
                    return null;
            })
            .build();
        }
    }
    -->
    ```java
    ctx.getLlm().writeSession(session -> {
        session.replaceHistoryWithTLDR(new FactRetrievalHistoryCompressionStrategy(
                new Concept(
                    "user_preferences", 
                    // Description to the LLM -- what specifically to search for
                    "User's preferences for the recommendation system, including the preferred conversation style, theme in the application, etc.",
                    // LLM would search for multiple relevant facts related to this concept:
                    FactType.MULTIPLE
                ),
                new Concept(
                    "product_details",
                    // Description to the LLM -- what specifically to search for
                    "Brief details about products in the catalog the user has been checking",
                    // LLM would search for multiple relevant facts related to this concept:
                    FactType.MULTIPLE
                ),
                new Concept(
                    "issue_solved",
                    // Description to the LLM -- what specifically to search for
                    "Was the initial user's issue resolved?",
                    // LLM would search for a single answer to the question:
                    FactType.SINGLE
                )
            ));
        return null;
    });
    ```
    <!--- KNIT exampleHistoryCompressionJava11.java -->

## Custom history compression strategy implementation

!!! warning
Custom history compression strategies are available only in Kotlin.

You can create your own history compression strategy by extending the `HistoryCompressionStrategy` abstract class and
implementing the `compress` method.

Here is an example:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.agent.session.AIAgentLLMWriteSession
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
    import ai.koog.prompt.message.Message
    import ai.koog.prompt.message.MessagePart
    -->
    ```kotlin
    class MyCustomCompressionStrategy : HistoryCompressionStrategy() {
        override suspend fun compress(
            llmSession: AIAgentLLMWriteSession,
            memoryMessages: List<Message>
        ) {
            // 1. Process the current history in llmSession.prompt.messages
            // 2. Create new compressed messages
            // 3. Update the prompt with the compressed messages
    
            // Save original messages to preserve them
            val originalMessages = llmSession.prompt.messages
            
            // Example implementation:
            val importantMessages = llmSession.prompt.messages
                .filterIsInstance<Message.Assistant>()
                .filter { message ->
                    // Your custom filtering logic
                    message.parts.filterIsInstance<MessagePart.Text>().any { it.text.contains("important") }
                }
            
            // Note: you can also make LLM requests using the `llmSession` and ask the LLM to do some job for you using, for example, `llmSession.requestLLMWithoutTools()`
            // Or you can change the current model: `llmSession.model = AnthropicModels.Opus_4_6` and ask some other LLM model -- but don't forget to change it back after
    
            // Compose the prompt with the filtered messages
            val compressedMessages = composeMessageHistory(
                originalMessages,
                importantMessages,
                memoryMessages
            )
        }
    }
    ```
    <!--- KNIT example-history-compression-13.kt -->

In this example, the custom strategy filters messages that contain the word "important" and keeps only those in the
compressed history.

Then you can use it as follows:

* In a strategy graph:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.builder.subgraph
    import ai.koog.agents.core.dsl.extension.nodeLLMCompressHistory
    import ai.koog.agents.example.exampleHistoryCompression13.MyCustomCompressionStrategy
    typealias ProcessedInput = String
    val strategy = strategy<String, String>("strategy_name") {
    -->
    <!--- SUFFIX
    }
    -->
    ```kotlin
    val compressHistory by nodeLLMCompressHistory<ProcessedInput>(
        strategy = MyCustomCompressionStrategy()
    )
    ```
    <!--- KNIT example-history-compression-14.kt -->

* In a custom node:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.builder.subgraph
    import ai.koog.agents.example.exampleHistoryCompression13.MyCustomCompressionStrategy
    typealias ProcessedInput = String
    val strategy = strategy<String, String>("strategy_name") {
    val node by node<Unit, Unit> {
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```kotlin
    llm.writeSession {
        replaceHistoryWithTLDR(strategy = MyCustomCompressionStrategy())
    }
    ```
    <!--- KNIT example-history-compression-15.kt -->

## Memory preservation during compression

All history compression methods support memory preservation, which determines whether memory-related messages should be
preserved during compression. In Kotlin, use the `preserveMemory` parameter. In Java, use the `.preserveMemory()`
builder method.
These are messages that contain facts retrieved from memory or indicate that the memory feature is not enabled.

To enable memory preservation:

* **Kotlin**: Use the `preserveMemory` parameter.
* **Java**: Use the `.preserveMemory()` builder method.

* In a strategy graph:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.builder.subgraph
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
    import ai.koog.agents.core.dsl.extension.nodeLLMCompressHistory
    typealias ProcessedInput = String
    val strategy = strategy<String, String>("strategy_name") {
    -->
    <!--- SUFFIX
    }
    -->
    ```kotlin
    val compressHistory by nodeLLMCompressHistory<ProcessedInput>(
        strategy = HistoryCompressionStrategy.WholeHistory,
        preserveMemory = true
    )
    ```
    <!--- KNIT example-history-compression-16.kt -->

=== "Java"

    <!--- INCLUDE
    import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy;
    import ai.koog.agents.core.agent.entity.AIAgentNode;
    import ai.koog.agents.core.agent.entity.AIAgentSubgraph;
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy;
    class exampleHistoryCompressionJava15 {
    public static void main(String[] args) {
        var graph = AIAgentGraphStrategy.builder("execute-with-history-compression")
            .withInput(String.class)
            .withOutput(String.class);
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```java
    // Using WholeHistory strategy with preserveMemory=true
    var compressHistory = AIAgentNode
        .llmCompressHistory("compressHistory")
        .withInput(String.class)
        .compressionStrategy(HistoryCompressionStrategy.WholeHistory)
        .preserveMemory(true)
        .build();

    // Note: This example only shows the node creation.
    // You would need to add edges and other nodes to complete the graph.
    ```
    <!--- KNIT exampleHistoryCompressionJava12.java -->

* In a custom node:

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.builder.strategy
    import ai.koog.agents.core.dsl.builder.node
    import ai.koog.agents.core.dsl.builder.subgraph
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
    typealias ProcessedInput = String
    val strategy = strategy<String, String>("strategy_name") {
    val node by node<Unit, Unit> {
    -->
    <!--- SUFFIX
        }
    }
    -->
    ```kotlin
    llm.writeSession {
        replaceHistoryWithTLDR(
            strategy = HistoryCompressionStrategy.WholeHistory,
            preserveMemory = true
        )
    }
    ```
    <!--- KNIT example-history-compression-17.kt -->

=== "Java"

    <!--- INCLUDE
    import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy;
    import ai.koog.agents.core.agent.entity.AIAgentNode;
    import ai.koog.agents.core.agent.entity.AIAgentSubgraph;
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy;
    class exampleHistoryCompressionJava16 {
        public static void main(String[] args) {
            var graph = AIAgentGraphStrategy.builder("execute-with-history-compression")
                .withInput(String.class)
                .withOutput(String.class);
        var compressHistory = AIAgentNode.builder()
            .withInput(String.class)
            .withOutput(String.class)
            .withAction((input, ctx) -> {
    -->
    <!--- SUFFIX
                    return null;
            })
            .build();
        }
    }
    -->
    ```java
    ctx.getLlm().writeSession(session -> {
        session.replaceHistoryWithTLDR(
            /** strategy */ HistoryCompressionStrategy.WholeHistory,
            /** preserveMemory */ true
        );
        return null;
    });
    ```
    <!--- KNIT exampleHistoryCompressionJava13.java -->

## Compression within an input budget

`HistoryCompressionStrategy.Budgeted(preserveRecentTurns, maxInputTokens, tokenizer, summaryParams, onCompression)`
retains up to the requested number of newest user-led turns. If their combined size and the generated handover exceed
`maxInputTokens`, it folds older retained turns into the handover until the prompt fits. Retention can reach zero.
System instructions and explicit memory remain present. Retained custom tool calls and results stay paired.

The strategy also bounds each summary request. It processes long histories in pieces and splits individual oversized
text messages, carrying the accumulated summary into the next piece. Compressed tool exchanges become attributed
historical content. A message that cannot be split, unavoidable system content or a generated summary that cannot fit
causes an explicit failure. Failure and cancellation restore the original prompt. Bounds use the supplied tokenizer's
estimates, so their coverage depends on that tokenizer, including its treatment of binary attachments.

Call compression before the initial model request and again after tools return. The
`nodeLLMSendToolResultsStreaming(beforeRequest = { ... })` overload invokes its callback after appending all tool
results and before requesting a stream. A callback failure prevents that model request. The original overload retains
its existing behaviour. The compression callback reports before tokens, after tokens and the actual retained turn count.

Every text fragment repeats its original speaker or tool identity. Tool-result fragments also carry success or failure
status, including when one result spans several summary requests. Explicit memory is deduplicated; memory already in
the retained tail keeps its position there. A prefix containing only explicit memory needs no extra summary request.

Callers should distinguish the trigger from the desired size after compression. Passing a target below the trigger
leaves room for subsequent messages and tool output. For example, a 180,000-token trigger and a 162,000-token target
avoid accepting a 195,000-token retained tail merely because the overall input allowance is 200,000.

An empty summary fails compression and restores the original prompt. The error includes the provider finish reason
and reported output-token count to distinguish a filtered response from output exhaustion.

## Looking up replaced messages

A summary leaves out details. With `HistoryLookBack`, the model can search and read the original messages which the
`Budgeted` strategy replaced. This is optional, and no other strategy offers it. Without it, the tools, the prompt and
the retained history stay as they are.

The application supplies the search, because Kroog has no default engine. `HistoryLookBackSearch` receives the text of
the replaced messages and returns the index of each match, best first, with the character where the match starts. Kroog
cuts the excerpts and enforces the limits.

=== "Kotlin"

    <!--- INCLUDE
    import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
    import ai.koog.agents.core.dsl.extension.HistoryLookBack
    import ai.koog.agents.core.dsl.extension.HistoryLookBackMatch
    import ai.koog.agents.core.tools.ToolRegistry
    import ai.koog.prompt.message.Message
    import ai.koog.prompt.tokenizer.PromptTokenizer
    fun configure(replacedEarlier: List<Message>, tokenizer: PromptTokenizer) {
    -->
    <!--- SUFFIX
    }
    -->
    ```kotlin
    // Create one look-back for each agent run
    val lookBack = HistoryLookBack(
        earlier = replacedEarlier,
        // A simple example: messages which contain most of the words come first
        search = { messages, query, limit ->
            val words = query.split(" ").filter { it.isNotBlank() }
            messages
                .map { text -> words.map { text.indexOf(it, ignoreCase = true) }.filter { it >= 0 } }
                .withIndex()
                .filter { (_, positions) -> positions.isNotEmpty() }
                .sortedByDescending { (_, positions) -> positions.size }
                .take(limit)
                .map { (index, positions) -> HistoryLookBackMatch(index, positions.min()) }
        },
    )

    // Register the tools from the first request, even when there is nothing to look up yet
    val toolRegistry = ToolRegistry { tools(lookBack.tools) }

    val compression = HistoryCompressionStrategy.Budgeted(
        preserveRecentTurns = 3,
        maxInputTokens = 160_000,
        tokenizer = tokenizer,
        lookBack = lookBack,
    )
    ```
    <!--- KNIT example-history-compression-18.kt -->

The model receives two tools. `search_chat` returns excerpts with message numbers, and `read_chat` returns messages in
full, in pages, optionally with the tool calls and code execution behind them.

Register the tools from the first request of every conversation. Providers cache the start of a prompt, which contains
the tool definitions, so adding the tools after the first compression would invalidate the cache. The definitions never
change with the history or the configured limits. Until a summary replaces a message, both tools return an empty result
with a note that there is nothing to look up.

Create one `HistoryLookBack` for each agent run, because the `perAnswer` limit of `HistoryLookBackLimits` covers the
life of the object. Pass the messages which previous runs replaced as `earlier`, oldest first. Messages replaced during
the run are added after a successful compression and can be found in the same run. The optional `prepare` function
receives every message before it is kept. It can clean the message, change who it is attributed to, or return null to
leave it out.

Messages are recorded as soon as compression succeeds, but a write session keeps its prompt only when it completes. If
a strategy retries failed model requests, append the tool results and compress in one write session, then send the
request in another. Otherwise a retry compresses and records the same messages again.

Kroog keeps the messages as plain text in memory for the life of the object and never stores them. An application which
needs them in a later run has to store them and pass them as `earlier`. System messages, explicit memory, previous
summaries, reasoning and attachments are left out. The strategy also removes provider-hosted code execution from the
turns it retains, so the model cannot look up that execution if a later compression in the same run replaces those turns.
