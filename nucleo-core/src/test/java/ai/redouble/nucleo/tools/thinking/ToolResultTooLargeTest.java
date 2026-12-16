/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A tool result of more tokens than the window its thinker works within is not added to the
 * conversation: the model reads a {@link ToolResultTooLargeException} with both sizes in its
 * place. A result that fits the window is delivered, one of exactly the window's size
 * included, and so are the other results of the same turn.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-29)
 */
public class ToolResultTooLargeTest {

    private static final Identifiable TEST_ROOT = Job.workflow("test-user", "tool-result-too-large-test");
    /** What the large tool returns, and the text whose token count the windows below are set from. */
    private static final String LARGE_TEXT = "port 1/1 link down ".repeat(2000);

    @BeforeAll
    static void boot() {
        JobDispatcher.getInstance().start();
    }

    @Test
    void aResultLargerThanTheWindowIsReplacedByAnErrorThatStatesBothSizes() throws Exception {
        int resultTokens = resultTokens();
        int window = resultTokens - 1;
        Map<String, ToolResultBlock> results = run(window, call("large_tool", "id_large"));
        ToolResultBlock large = results.get("id_large");
        assertTrue(large.isError(), "a result of " + resultTokens + " tokens in a window of " + window + " is answered with an error");
        assertEquals(new ToolResultTooLargeException("large_tool", resultTokens, window).explainToLLM(), large.resultJson(),
                "the model reads the tool, the result's size and the window's size");
        assertFalse(large.resultJson().contains("link down"), "none of the result's text reaches the conversation");
    }

    @Test
    void theOtherResultsOfTheTurnAreDelivered() throws Exception {
        Map<String, ToolResultBlock> results = run(resultTokens() - 1, call("large_tool", "id_large"), call("small_tool", "id_small"));
        assertEquals(Set.of("id_large", "id_small"), results.keySet(), "both calls of the turn are answered");
        assertTrue(results.get("id_large").isError());
        assertFalse(results.get("id_small").isError(), "a result that fits is delivered beside a refused one");
    }

    @Test
    void aResultOfExactlyTheWindowsSizeIsDelivered() throws Exception {
        Map<String, ToolResultBlock> results = run(resultTokens(), call("large_tool", "id_large"));
        ToolResultBlock large = results.get("id_large");
        assertFalse(large.isError(), "a result as large as the window is not larger than it");
        assertTrue(large.resultJson().contains("link down"), "and is delivered as the tool returned it");
    }

    /** The large tool's result in tokens, counted as the thinker counts it: the serialized result under the conversation's model. */
    private static int resultTokens() {
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        String resultJson = NucleoJsonSerializer.writeSummarizedWithRefs(new LargeOutput(), conversation.getArtifactRegistry());
        return TestModels.small().tokenCounter().countTokens(resultJson);
    }

    private static Map<String, ToolResultBlock> run(int window, ToolCall... calls) throws Exception {
        TestThinker thinker = new TestThinker(TEST_ROOT);
        thinker.setComfortContextTokens(window);
        Message turn = JobDispatcher.getInstance().submit(new ExecuteToolsHarness(thinker, Arrays.asList(calls))).get();
        Map<String, ToolResultBlock> map = new LinkedHashMap<>();
        for (ContentBlock block : ((OutgoingMessage<?>)turn).getContentBlocks()) {
            if (block instanceof ToolResultBlock result) {
                map.put(result.toolUseId(), result);
            }
        }
        return map;
    }

    private static ToolCall call(String toolName, String toolUseId) {
        ToolCall call = new ToolCall();
        call.setToolName(toolName);
        call.setToolUseId(toolUseId);
        call.setInput(new StubInput());
        return call;
    }

    /** Runs executeTools inside a job, which gives it a live context, and returns the results turn. */
    private static class ExecuteToolsHarness extends AbstractDoer<Void, Message> {
        private final TestThinker thinker;
        private final List<ToolCall> toolCalls;

        ExecuteToolsHarness(TestThinker thinker, List<ToolCall> toolCalls) {
            super(TEST_ROOT, "execute-tools-harness");
            this.thinker = thinker;
            this.toolCalls = toolCalls;
        }

        @Override
        public Message execute(JobContext<Message> context) throws LLMReadableCheckedException {
            try {
                ConversationContext conversation = TestModels.conversation(TestModels.small());
                conversation.addTools(thinker.buildToolDefinitionBlocks());
                thinker.executeTools(toolCalls, conversation, JobDispatcher.getInstance(), "test-user", context, 0L);
                List<Message> messages = conversation.getMessages();
                return messages.get(messages.size() - 1);
            }
            catch (Exception e) {
                throw LLMReadableCheckedException.unwrap(e);
            }
        }
    }

    private static class TestThinker extends AbstractThinker<VoidThinkerInput, VoidThinkerOutput> {
        TestThinker(Identifiable parent) {
            super(parent, new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT));
        }

        @Override
        public Depth getDepth() {
            return Depth.STANDARD;
        }

        @Override
        protected List<Class<? extends Tool>> declareDefaultTools() {
            return List.of(LargeTool.class, SmallTool.class);
        }

        @Override
        protected void runThinkingLoop(ConversationContext conversation, JobContext<VoidThinkerOutput> context) {
            // Not used: the harness calls executeTools directly
        }

        @Override
        protected VoidThinkerOutput getResult() {
            return null;
        }
    }

    public static class StubInput {
        public String value;
    }

    public static class LargeOutput {
        public String lines = LARGE_TEXT;
    }

    public static class SmallOutput {
        public String result = "ok";
    }

    @ToolName("large_tool")
    @LLMDescription("Test tool that returns a long text")
    @Impact(ToolImpact.READ_ONLY)
    public static class LargeTool extends AbstractTool<StubInput, LargeOutput> {
        public LargeTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public JobRequirements getRequirements() {
            JobRequirements req = new JobRequirements();
            req.setRequiresTransaction(false);
            return req;
        }

        @Override
        public LargeOutput execute(JobResources resources, JobContext<LargeOutput> context) {
            return new LargeOutput();
        }
    }

    @ToolName("small_tool")
    @LLMDescription("Test tool that returns a short text")
    @Impact(ToolImpact.READ_ONLY)
    public static class SmallTool extends AbstractTool<StubInput, SmallOutput> {
        public SmallTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public JobRequirements getRequirements() {
            JobRequirements req = new JobRequirements();
            req.setRequiresTransaction(false);
            return req;
        }

        @Override
        public SmallOutput execute(JobResources resources, JobContext<SmallOutput> context) {
            return new SmallOutput();
        }
    }
}
