package ai.koog.agents.core.dsl.extension

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.context.AIAgentLLMContext
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolException
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.InternalAgentToolsApi
import ai.koog.agents.testing.tools.MockEnvironment
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.AttachmentSource
import ai.koog.prompt.message.ExecutionOrigin
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.prompt.tokenizer.PromptTokenizer
import ai.koog.serialization.kotlinx.KotlinxSerializer
import ai.koog.serialization.kotlinx.toKoogJSONObject
import ai.koog.utils.time.KoogClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class, InternalAgentToolsApi::class)
class HistoryLookBackTest {
    private val serializer = KotlinxSerializer()
    private val start = Instant.parse("2026-01-01T00:00:00Z")
    private val clock = KoogClock { start }
    private val model = LLModel(LLMProvider.Anthropic, "test-model", listOf(LLMCapability.Tools))
    private val tokenizer = object : PromptTokenizer {
        override fun tokenCountFor(message: Message): Int = message.textContent().length
        override fun tokenCountFor(prompt: Prompt): Int = prompt.messages.sumOf(::tokenCountFor)
    }

    // Finds the messages which contain the query, in order.
    private val containing = HistoryLookBackSearch { messages, query, _ ->
        messages.mapIndexedNotNull { index, text ->
            text.indexOf(query).takeIf { it >= 0 }?.let { HistoryLookBackMatch(index, it) }
        }
    }

    // region Compression

    @Test
    fun testRunKeepsItsToolDefinitionsAndFindsMessagesWhichItCompressed() = runTest {
        val lookBack = HistoryLookBack(search = containing)
        val call = MessagePart.Tool.Call("call", "search_chat", """{"query":"Bluebird"}""")
        val replies = ArrayDeque(
            listOf(
                Message.Assistant(call, response(3)),
                assistant("Summary", 4),
                Message.Assistant(call, response(5)),
                assistant("Done", 6),
            )
        )
        val executor = ScriptedExecutor { replies.removeFirst() }
        val results = mutableListOf<String>()
        val graph = strategy<String, String>("look-back") {
            val answer by node<String, String> { question ->
                suspend fun request(message: Message): Message.Assistant = llm.writeSession {
                    prompt = prompt.copy(messages = prompt.messages + message)
                    requestLLM()
                }

                suspend fun runTool(reply: Message.Assistant): Message {
                    val result = environment.executeTool(reply.parts.filterIsInstance<MessagePart.Tool.Call>().single())
                    results += result.output
                    return Message.User(result.toMessagePart(), RequestMetaInfo(start))
                }

                val firstResult = runTool(request(user(question, 2)))
                llm.writeSession { replaceHistoryWithTLDR(budgeted(1, lookBack)) }
                val secondResult = runTool(request(firstResult))
                request(secondResult).textContent()
            }
            edge(nodeStart forwardTo answer)
            edge(answer forwardTo nodeFinish)
        }
        val history = Prompt.build("history", clock = clock) {
            system("System")
            user("The code name is Bluebird")
            assistant("Noted")
        }
        val agent = AIAgent(
            promptExecutor = executor,
            strategy = graph,
            agentConfig = AIAgentConfig(history, model, 10),
            toolRegistry = ToolRegistry { tools(lookBack.tools) },
        )

        assertEquals("Done", agent.run("What was the code name?"))
        agent.close()

        assertEquals(4, executor.requests.size)
        assertEquals(listOf("search_chat", "read_chat"), executor.requests.first().tools.map { it.name })
        assertTrue(executor.requests.all { it.tools == executor.requests.first().tools })
        assertEquals(0, results[0].json().total())
        assertEquals(listOf("The code name is Bluebird"), results[1].json().texts("matches"))
    }

    @Test
    fun testToolDefinitionsDoNotDependOnHistoryOrLimits() = runTest {
        val plain = HistoryLookBack(search = containing)
        val other = HistoryLookBack(
            earlier = listOf(user("Earlier", 1)),
            limits = HistoryLookBackLimits(1_000, 2, 1_000),
            prepare = { it },
            search = { _, _, _ -> emptyList() },
        )
        val before = plain.tools.map { it.descriptor }

        plain.record(listOf(user("Replaced", 2)))

        assertEquals(before, plain.tools.map { it.descriptor })
        assertEquals(before, other.tools.map { it.descriptor })
    }

    @Test
    fun testLookBackDoesNotChangeTheCompressedPrompt() = runTest {
        val messages = listOf(system("System", 0), user("Old", 1), assistant("Answer", 2), user("New", 3))
        val without = context(messages)
        val with = context(messages)

        without.compress(HistoryCompressionStrategy.Budgeted(1, 3_000, tokenizer, null, null))
        with.compress(budgeted(1, HistoryLookBack(search = containing)))

        assertNotEquals(messages, without.messages())
        assertEquals(without.messages(), with.messages())
    }

    @Test
    fun testRepeatedCompressionNumbersEachMessageOnceAfterTheEarlierOnes() = runTest {
        val memory = user("Remember this", 1)
        val summary = context(listOf(user("Before", 0), user("Next", 1))).also { it.compress(budgeted(1)) }.messages().first()
        val lookBack = HistoryLookBack(listOf(system("System", 0), summary, user("From a previous run", 0)), search = containing)
        val context = context(
            listOf(system("System", 0), memory, summary, user("One", 2), assistant("First", 3), user("Two", 4))
        )

        context.compress(budgeted(1, lookBack), listOf(memory))
        val firstTexts = lookBack.allTexts()
        context.append(assistant("Second", 5), user("Three", 6))
        context.compress(budgeted(1, lookBack), listOf(memory))
        context.compress(budgeted(1, lookBack), listOf(memory))

        assertEquals(listOf("From a previous run", "One", "First"), firstTexts)
        assertEquals(firstTexts + listOf("Two", "Second"), lookBack.allTexts())
        assertTrue(memory in context.messages())
    }

    @Test
    fun testUnsuccessfulCompressionRecordsNothing() = runTest {
        val messages = listOf(user("One", 1), assistant("First", 2), user("Two", 3))
        var prepareFails = false
        val lookBack = HistoryLookBack(
            prepare = { if (prepareFails && it.textContent() == "First") error("prepare") else it },
            search = containing,
        )
        var reply: () -> Message.Assistant = { error("request") }
        val context = context(messages) { reply() }
        val original = context.prompt()

        assertFailsWith<IllegalStateException> { context.compress(budgeted(1, lookBack)) }
        reply = { throw CancellationException("cancelled") }
        assertFailsWith<CancellationException> { context.compress(budgeted(1, lookBack)) }
        reply = { assistant("Summary", 9) }
        assertFailsWith<IllegalStateException> {
            context.compress(
                HistoryCompressionStrategy.Budgeted(1, 3_000, tokenizer, onCompression = { _, _, _ -> error("callback") }, lookBack = lookBack)
            )
        }
        prepareFails = true
        assertFailsWith<IllegalStateException> { context.compress(budgeted(1, lookBack)) }

        assertEquals(original, context.prompt())
        assertEquals(0, lookBack.read(1).total())

        prepareFails = false
        context.compress(budgeted(1, lookBack))
        assertEquals(listOf("One", "First"), lookBack.allTexts())
    }

    @Test
    fun testRecordsEveryTurnWhichShrinkingRetentionReplaced() = runTest {
        val turns = (1..5).map { user("turn$it " + "x".repeat(1_800), it) }
        val context = context(turns)
        val lookBack = HistoryLookBack(search = containing)
        var retained = -1

        context.compress(
            HistoryCompressionStrategy.Budgeted(3, 3_000, tokenizer, onCompression = { _, _, turnCount -> retained = turnCount }, lookBack = lookBack)
        )

        assertEquals(1, retained)
        assertEquals(turns.take(4).map(Message::textContent), lookBack.allTexts())
    }

    @Test
    fun testCompressionKeepsCodeExecutionReadable() = runTest {
        val executed = Message.Assistant(
            listOf(
                MessagePart.Reasoning("private thought", encrypted = "signature"),
                MessagePart.CodeExecution(
                    id = "run",
                    code = "print(6 * 7)",
                    containerId = null,
                    outputs = listOf(
                        MessagePart.CodeExecution.Output.Logs("42"),
                        MessagePart.CodeExecution.Output.Image("data:image/png;base64,AAAA"),
                    ),
                    failure = MessagePart.CodeExecution.Failure.INCOMPLETE,
                ),
            ),
            response(2),
        )
        // The summary request leaves out the second message, so every later message moves forward in the portable history.
        val messages = listOf(user("Calculate", 1), executed, assistant("It is 42", 3), user("Retained", 4), executed)

        for (retained in listOf(0, 1)) {
            val lookBack = HistoryLookBack(search = containing)
            context(messages).compress(budgeted(retained, lookBack))

            assertEquals(listOf("Calculate", "It is 42"), lookBack.allTexts().take(2))
            assertEquals(
                "[Code execution: python]\nprint(6 * 7)\n\n[Code output]\n42\n\n[Code error]\nincomplete\n\n[Message]\nIt is 42",
                lookBack.text(2, includeTools = true),
            )
            assertEquals(if (retained == 1) 2 else 3, lookBack.read(1).total())
        }
    }

    // endregion

    // region Messages and tool activity

    @Test
    fun testToolActivityBelongsToTheReplyOrTheMessageBefore() = runTest {
        val lookBack = HistoryLookBack(
            listOf(
                user("Question", 1),
                call("lookup", 2),
                result("lookup", "found", 3),
                assistant("Answer", 4),
                call("save", 5),
                result("save", "disk full", 6, isError = true),
                user("Stop", 7),
            ),
            search = containing,
        )

        assertEquals(listOf("Question", "Answer", "Stop"), lookBack.allTexts())
        assertEquals("Question", lookBack.text(1, includeTools = true))
        assertEquals(
            "[Tool call: lookup]\n{}\n\n[Tool result: lookup]\nfound\n\n[Message]\nAnswer\n\n" +
                "[Tool call: save]\n{}\n\n[Tool error: save]\ndisk full",
            lookBack.text(2, includeTools = true),
        )
        assertEquals("Stop", lookBack.text(3, includeTools = true))
    }

    @Test
    fun testToolActivityMovesToAReplyWhichIsReplacedLater() = runTest {
        val lookBack = HistoryLookBack(search = containing)
        val activity = "[Tool call: lookup]\n{}\n\n[Tool result: lookup]\nfound"

        lookBack.record(listOf(user("Question", 1), call("lookup", 2), result("lookup", "found", 3)))
        assertEquals("[Message]\nQuestion\n\n$activity", lookBack.text(1, includeTools = true))

        lookBack.record(listOf(assistant("Answer", 4)))
        assertEquals("Question", lookBack.text(1, includeTools = true))
        assertEquals("$activity\n\n[Message]\nAnswer", lookBack.text(2, includeTools = true))
    }

    @Test
    fun testPartsAroundTheTextOfOneMessageKeepTheirOrder() = runTest {
        val image = MessagePart.Attachment(
            AttachmentSource.Image(AttachmentContent.Binary.Base64("SECRETIMAGE"), format = "png")
        )
        val mixedReply = Message.Assistant(
            listOf(
                MessagePart.Text(" "),
                MessagePart.Tool.Call("a", "first", "{}"),
                MessagePart.Reasoning("private thought"),
                MessagePart.Text("Checking"),
                MessagePart.Tool.Call("b", "second", "{}"),
            ),
            response(2),
        )
        val mixedRequest = Message.User(
            listOf(
                MessagePart.Tool.Result("b", "second", listOf(MessagePart.Text("done"), image)),
                MessagePart.Text("Also this"),
                image,
            ),
            request(3),
        )
        val lookBack = HistoryLookBack(listOf(user("Go", 1), mixedReply, mixedRequest), search = containing)

        assertEquals(
            "[Tool call: first]\n{}\n\n[Message]\n \nChecking\n\n[Tool call: second]\n{}\n\n[Tool result: second]\ndone",
            lookBack.text(2, includeTools = true),
        )
        assertEquals("Also this", lookBack.text(3, includeTools = true))
    }

    @Test
    fun testHostedExecutionReportsEachOutputOnce() = runTest {
        fun hosted(vararg parts: MessagePart.ResponsePart) = Message.Assistant(parts.toList(), response(2))
        val lookBack = HistoryLookBack(
            listOf(
                user("Go", 1),
                // One execution reported in both forms, as OpenAI's code interpreter does.
                hosted(
                    MessagePart.CodeExecution("both", "both()", null, listOf(MessagePart.CodeExecution.Output.Logs("both output"))),
                    MessagePart.HostedExecution.Request("both()", executionId = "both"),
                    MessagePart.HostedExecution.Result("both output", executionId = "both"),
                ),
                hosted(
                    MessagePart.HostedExecution.Request("ls", "bash", executionId = "shell"),
                    MessagePart.HostedExecution.Progress("running", executionId = "shell"),
                    MessagePart.HostedExecution.CumulativeOutput("a", executionId = "shell"),
                    MessagePart.HostedExecution.CumulativeOutput("a b", executionId = "shell"),
                    MessagePart.HostedExecution.Result("a b c", exitCode = 0, executionId = "shell"),
                    MessagePart.HostedExecution.Request("sleep", "bash", executionId = "cut"),
                    MessagePart.HostedExecution.CumulativeOutput("x", executionId = "cut"),
                    MessagePart.HostedExecution.CumulativeOutput("x", executionId = "cut"),
                    MessagePart.HostedExecution.Error("timeout", executionId = "cut"),
                    MessagePart.HostedExecution.Request("check", "bash", executionId = "failed"),
                    MessagePart.HostedExecution.Result(exitCode = 1, executionId = "failed"),
                ),
                // Client-managed execution accompanies an ordinary tool call and result.
                hosted(
                    MessagePart.Tool.Call("m", "managed_execution", "{}"),
                    MessagePart.HostedExecution.Request("managed()", executionId = "m", origin = ExecutionOrigin.CLIENT_MANAGED),
                    MessagePart.HostedExecution.Result("managed", executionId = "m", origin = ExecutionOrigin.CLIENT_MANAGED),
                ),
                result("managed_execution", "managed", 3),
                assistant("Finished", 4),
            ),
            search = containing,
        )

        assertEquals(
            listOf(
                "[Code execution: python]\nboth()",
                "[Code output]\nboth output",
                "[Code execution: bash]\nls",
                "[Code output]\na b c",
                "[Code execution: bash]\nsleep",
                "[Code output]\nx",
                "[Code error]\ntimeout",
                "[Code execution: bash]\ncheck",
                "[Code error]\nexit code 1",
                "[Tool call: managed_execution]\n{}",
                "[Tool result: managed_execution]\nmanaged",
                "[Message]\nFinished",
            ).joinToString("\n\n"),
            lookBack.text(2, includeTools = true),
        )
    }

    @Test
    fun testPrepareCanDropChangeAndReattributeMessages() = runTest {
        val lookBack = HistoryLookBack(
            earlier = listOf(user("note: hidden", 1), user("Hello <marker>", 2)),
            prepare = { message ->
                when {
                    message.textContent().startsWith("note:") -> null
                    message.textContent() == "Written by the user" -> user("Written by the user", 3)
                    message is Message.User -> user(message.textContent().removeSuffix(" <marker>"), 3)
                    else -> message
                }
            },
            search = containing,
        )

        context(listOf(assistant("Written by the user", 3), user("Again <marker>", 4), user("note: also hidden", 5), user("New", 6)))
            .compress(budgeted(1, lookBack))

        val page = lookBack.read(1, count = 20)
        assertEquals(listOf("Hello", "Written by the user", "Again"), page.texts("messages"))
        assertEquals(listOf("user", "user", "user"), page.entries("messages").map { it.getValue("role").jsonPrimitive.content })
    }

    // endregion

    // region Limits, paging and excerpts

    @Test
    fun testNothingReplacedReturnsANoteAndUsesNoLimit() = runTest {
        var searches = 0
        val lookBack = HistoryLookBack(
            limits = HistoryLookBackLimits(perAnswer = 1_000),
            search = { _, _, _ ->
                searches += 1
                listOf(HistoryLookBackMatch(0))
            },
        )

        for ((result, list) in listOf(lookBack.search("anything") to "matches", lookBack.read(1) to "messages")) {
            assertEquals(setOf(list, "total_messages", "note"), result.keys)
            assertEquals(emptyList(), result.entries(list))
            assertEquals(0, result.total())
        }
        assertEquals(0, searches)

        // The whole limit is still available.
        lookBack.record(listOf(user("x".repeat(1_000), 1)))
        assertEquals("x".repeat(1_000), lookBack.search("x").texts("matches").single())
    }

    @Test
    fun testSearchStopsAtItsLimitsAndFailsWithoutRoomForAnExcerpt() = runTest {
        val lookBack = HistoryLookBack(
            earlier = (1..12).map { user("$it" + "x".repeat(599), it) },
            limits = HistoryLookBackLimits(perSearch = 1_500, perAnswer = 2_300),
            search = containing,
        )

        val first = lookBack.search("x")
        assertEquals(2, first.entries("matches").size)
        assertEquals(12, first.total())
        assertTrue(first.texts("matches").sumOf(String::length) <= 1_500)

        // About 1,100 characters are left, which is room for one more message, and then for less than one excerpt.
        assertEquals(1, lookBack.search("x").entries("matches").size)
        assertTrue(lookBack.failure { search("x") }.startsWith("No more earlier messages"))

        // Reading can still use what is left.
        val left = 2_300 - (first.texts("matches").sumOf(String::length) + 600)
        assertEquals(left, lookBack.text(1, count = 2).length)
        assertEquals(
            "No more earlier messages can be read for this answer. Use what you have and say what is missing.",
            lookBack.failure { read(1) },
        )
    }

    @Test
    fun testSearchUsesDistinctValidMatchesUpToTheRequestedLimit() = runTest {
        var matches = listOf(0, 0, 2, 1).map { HistoryLookBackMatch(it) }
        val lookBack = HistoryLookBack(
            earlier = listOf(user("one", 1), user("two", 2), user("three", 3)),
            search = { _, _, _ -> matches },
        )

        assertEquals(listOf("one", "three"), lookBack.search("any", limit = 2).texts("matches"))

        for (invalid in listOf(-1, 3)) {
            matches = listOf(HistoryLookBackMatch(invalid))
            val failure = assertFailsWith<IllegalStateException> { lookBack.search("any") }
            assertTrue("$invalid" in failure.message.orEmpty())
        }
    }

    @Test
    fun testExcerptSurroundsTheMatchWithoutSplittingSurrogatePairs() = runTest {
        // Emoji take two characters each, so odd and even positions test both sides of a pair.
        val text = "😀".repeat(1_500)
        var position = 0
        val lookBack = HistoryLookBack(
            earlier = listOf(user(text, 1), user("a".repeat(1_500) + "MATCH" + "b".repeat(1_500), 2)),
            limits = HistoryLookBackLimits(perAnswer = 100_000),
            search = { _, query, _ -> listOf(HistoryLookBackMatch(if (query == "emoji") 0 else 1, position)) },
        )

        for (candidate in listOf(-5, 0, 221, 222, 1_500, 1_501, 2_999, 9_999)) {
            position = candidate
            val excerpt = lookBack.search("emoji").texts("matches").single()
            assertTrue(excerpt.length in 990..1_000, "length ${excerpt.length} at $candidate")
            assertEquals("", excerpt.removePrefix("…").removeSuffix("…").replace("😀", ""))
        }

        position = 1_500
        val excerpt = lookBack.search("word").texts("matches").single()
        assertEquals(1_000, excerpt.length)
        assertEquals("…" + "a".repeat(220) + "MATCH", excerpt.substringBefore("b"))
        assertTrue(excerpt.endsWith("b…"))
    }

    @Test
    fun testFollowingNextReadsBackTheWholeText() = runTest {
        val messages = listOf("😀".repeat(20), "short", "x" + "😀".repeat(9), "end")
        val lookBack = HistoryLookBack(
            earlier = messages.mapIndexed { index, text -> user(text, index) },
            limits = HistoryLookBackLimits(perPage = 7),
            search = containing,
        )
        val read = messages.map { StringBuilder() }
        var next: JsonObject? = buildJsonObject {
            put("start_message", 1)
            put("offset", 0)
        }
        while (next != null) {
            val page = lookBack.read(
                startMessage = next.getValue("start_message").jsonPrimitive.int,
                count = messages.size,
                offset = next.getValue("offset").jsonPrimitive.int,
            )
            assertTrue(page.texts("messages").sumOf(String::length) in 1..7)
            for (entry in page.entries("messages")) {
                val text = entry.getValue("text").jsonPrimitive.content
                assertFalse(text.first().isLowSurrogate() || text.last().isHighSurrogate())
                read[entry.getValue("message").jsonPrimitive.int - 1].append(text)
            }
            next = page["next"]?.jsonObject
        }

        assertEquals(messages, read.map { it.toString() })
        // Reaching the requested count is not a reason to continue.
        assertNull(lookBack.read(2)["next"])
        // An offset inside a pair starts at the pair.
        assertEquals("😀", lookBack.text(1, offset = 39))
    }

    @Test
    fun testInvalidArgumentsTellTheModelTheValidRange() = runTest {
        val lookBack = HistoryLookBack(listOf(user("four", 1), user("two", 2)), search = containing)

        assertTrue("blank" in lookBack.failure { search(" ") })
        for (limit in listOf(0, 11)) assertTrue("1 to 10" in lookBack.failure { search("x", limit) })
        for (start in listOf(0, 3)) assertTrue("1 to 2" in lookBack.failure { read(start) })
        for (count in listOf(0, 21)) assertTrue("1 to 20" in lookBack.failure { read(1, count) })
        for (offset in listOf(-1, 4)) assertTrue("0 to 3" in lookBack.failure { read(1, offset = offset) })
    }

    @Test
    fun testLimitsMustLeaveRoomForAnExcerptAndASurrogatePair() {
        assertFailsWith<IllegalArgumentException> { HistoryLookBackLimits(perSearch = 999) }
        assertFailsWith<IllegalArgumentException> { HistoryLookBackLimits(perPage = 1) }
        assertFailsWith<IllegalArgumentException> { HistoryLookBackLimits(perAnswer = 999) }
        HistoryLookBackLimits(1_000, 2, 1_000)
    }

    @Test
    fun testCallsMadeDuringASearchWaitAndShareTheLimit() = runTest {
        val searching = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val lookBack = HistoryLookBack(
            earlier = listOf(user("x".repeat(900), 1), user("y".repeat(5_000), 2)),
            limits = HistoryLookBackLimits(perPage = 300, perAnswer = 1_000),
            search = { _, _, _ ->
                searching.complete(Unit)
                release.await()
                listOf(HistoryLookBackMatch(0))
            },
        )
        val search = async { lookBack.search("x") }
        searching.await()
        val reads = List(3) { async { runCatching { lookBack.text(2) } } }
        runCurrent()
        assertTrue(reads.none { it.isCompleted })

        release.complete(Unit)

        assertEquals(900, search.await().texts("matches").single().length)
        assertEquals(listOf(100, 0, 0), reads.awaitAll().map { it.getOrNull()?.length ?: 0 })
    }

    @Test
    fun testParallelReadsReturnExactlyTheAnswerLimit() = runTest {
        val lookBack = HistoryLookBack(
            earlier = listOf(user("x".repeat(5_000), 1)),
            limits = HistoryLookBackLimits(perPage = 70, perAnswer = 1_000),
            search = containing,
        )
        val waiting = List(32) { CompletableDeferred<Unit>() }
        val release = CompletableDeferred<Unit>()
        val reads = waiting.map { ready ->
            async(Dispatchers.Default) {
                ready.complete(Unit)
                release.await()
                runCatching { lookBack.text(1) }
            }
        }
        waiting.awaitAll()
        release.complete(Unit)

        val results = reads.awaitAll()
        assertEquals(1_000, results.sumOf { it.getOrNull()?.length ?: 0 })
        assertTrue(results.filter { it.isFailure }.all { it.exceptionOrNull() is ToolException })
    }

    // endregion

    private fun budgeted(preserveRecentTurns: Int, lookBack: HistoryLookBack? = null): HistoryCompressionStrategy =
        if (lookBack == null) {
            HistoryCompressionStrategy.Budgeted(preserveRecentTurns, 3_000, tokenizer)
        } else {
            HistoryCompressionStrategy.Budgeted(preserveRecentTurns, 3_000, tokenizer, lookBack = lookBack)
        }

    private suspend fun HistoryLookBack.call(name: String, args: JsonObjectBuilder.() -> Unit): JsonObject {
        val tool = tools.single { it.name == name }
        val result = tool.executeUnsafe(tool.decodeArgs(buildJsonObject(args).toKoogJSONObject(), serializer))
        return tool.encodeResultToStringUnsafe(result, serializer).json()
    }

    private suspend fun HistoryLookBack.search(query: String, limit: Int? = null): JsonObject = call("search_chat") {
        put("query", query)
        limit?.let { put("limit", it) }
    }

    private suspend fun HistoryLookBack.read(
        startMessage: Int,
        count: Int? = null,
        includeTools: Boolean? = null,
        offset: Int? = null,
    ): JsonObject = call("read_chat") {
        put("start_message", startMessage)
        count?.let { put("count", it) }
        includeTools?.let { put("include_tools", it) }
        offset?.let { put("offset", it) }
    }

    private suspend fun HistoryLookBack.text(
        startMessage: Int,
        count: Int? = null,
        includeTools: Boolean? = null,
        offset: Int? = null,
    ): String = read(startMessage, count, includeTools, offset).texts("messages").joinToString("")

    private suspend fun HistoryLookBack.allTexts(): List<String> = read(1, count = 20).texts("messages")

    private suspend fun HistoryLookBack.failure(block: suspend HistoryLookBack.() -> JsonObject): String =
        assertNotNull(assertFailsWith<ToolException> { block() }.message)

    private fun String.json(): JsonObject = Json.parseToJsonElement(this).jsonObject

    private fun JsonObject.entries(list: String): List<JsonObject> = getValue(list).jsonArray.map { it.jsonObject }

    private fun JsonObject.texts(list: String): List<String> = entries(list).map { it.getValue("text").jsonPrimitive.content }

    private fun JsonObject.total(): Int = getValue("total_messages").jsonPrimitive.int

    private fun context(
        messages: List<Message>,
        reply: () -> Message.Assistant = { assistant("Summary", 9) },
    ): AIAgentLLMContext {
        val executor = ScriptedExecutor(reply)
        return AIAgentLLMContext(
            tools = emptyList(),
            prompt = Prompt.build("look-back-test") { messages.forEach { message(it) } },
            model = model,
            responseProcessor = null,
            promptExecutor = executor,
            environment = MockEnvironment(ToolRegistry.EMPTY, executor, serializer),
            config = AIAgentConfig(Prompt.Empty, model, 10),
            clock = clock,
        )
    }

    private suspend fun AIAgentLLMContext.compress(strategy: HistoryCompressionStrategy, memory: List<Message> = emptyList()) =
        writeSession { strategy.compress(this, memory) }

    private suspend fun AIAgentLLMContext.append(vararg messages: Message) =
        writeSession { prompt = prompt.copy(messages = prompt.messages + messages) }

    private suspend fun AIAgentLLMContext.prompt(): Prompt = readSession { prompt }

    private suspend fun AIAgentLLMContext.messages(): List<Message> = prompt().messages

    private fun request(minute: Int) = RequestMetaInfo(start + minute.minutes)

    private fun response(minute: Int) = ResponseMetaInfo(start + minute.minutes)

    private fun system(text: String, minute: Int) = Message.System(text, request(minute))

    private fun user(text: String, minute: Int) = Message.User(text, request(minute))

    private fun assistant(text: String, minute: Int) = Message.Assistant(text, response(minute))

    private fun call(tool: String, minute: Int) =
        Message.Assistant(MessagePart.Tool.Call(id = tool, tool = tool, args = "{}"), response(minute))

    private fun result(tool: String, output: String, minute: Int, isError: Boolean = false) =
        Message.User(MessagePart.Tool.Result(id = tool, tool = tool, output = output, isError = isError), request(minute))

    private data class Request(val prompt: Prompt, val tools: List<ToolDescriptor>)

    private class ScriptedExecutor(private val reply: () -> Message.Assistant) : PromptExecutor() {
        val requests = mutableListOf<Request>()

        override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant {
            requests += Request(prompt, tools)
            return reply()
        }

        override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Flow<StreamFrame> =
            throw UnsupportedOperationException("Streaming is not needed for this test")

        override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult =
            throw UnsupportedOperationException("Moderation is not needed for this test")

        override fun close() {}
    }
}
