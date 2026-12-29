/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.*;
import ai.redouble.nucleo.guardrails.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.registry.*;
import ai.redouble.nucleo.tools.sommelier.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a thinker's catalog gives its model beyond a request. A tool of the catalog that the
 * model calls by name is admitted through the admission a {@code request_tools} goes through
 * and then runs; a refusal comes back with its reason and nothing runs; a name the thinker
 * narrowed out of its catalog, or one in no catalog, is unknown. A read-only thinker keeps
 * {@code request_tools} and {@code find_tools}, and both its catalog and a call by name
 * reach only the tools marked read-only.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-27)
 */
class CatalogCallTest {
    private static final Identifiable ROOT = Job.workflow("test-user", "catalog-call-test");
    private static final List<String> RAN = Collections.synchronizedList(new ArrayList<>());

    @BeforeAll
    static void startDispatcher() {
        JobDispatcher.getInstance().start();
    }

    @BeforeEach
    void fresh() {
        ToolHub.getInstance().resetAll();
        RAN.clear();
    }

    @Test
    void aCatalogToolCalledByNameIsAdmittedAndRuns() throws Exception {
        CatalogThinker thinker = new CatalogThinker(false);
        ToolResultBlock result = run(thinker, call("catalog_reader", "id_1")).get("id_1");
        assertFalse(result.isError(), "a tool of the catalog runs without a request first: " + result.resultJson());
        assertEquals(List.of("catalog_reader:north"), RAN, "the call's input was read as the tool's own");
        assertTrue(thinker.toolRegistry.hasTool("catalog_reader"), "the tool is in the palette from then on");
    }

    @Test
    void aCallAdmissionRefusesReturnsTheReasonAndRunsNothing() throws Exception {
        ToolHub.getInstance().registerAdmission(null, ReaderTool.class, DenyingGuard::new);
        CatalogThinker thinker = new CatalogThinker(false);
        ToolResultBlock result = run(thinker, call("catalog_reader", "id_1")).get("id_1");
        assertTrue(result.isError());
        assertTrue(result.resultJson().contains("not for this user"), "the refusal's reason reaches the model: " + result.resultJson());
        assertEquals(List.of(), RAN);
        assertFalse(thinker.toolRegistry.hasTool("catalog_reader"));
    }

    @Test
    void aToolNarrowedOutOfTheCatalogIsUnknown() throws Exception {
        CatalogThinker thinker = new CatalogThinker(false);
        thinker.withheld = "catalog_reader";
        ToolResultBlock result = run(thinker, call("catalog_reader", "id_1")).get("id_1");
        assertTrue(result.isError());
        assertTrue(result.resultJson().contains("Unknown tool"), result.resultJson());
        assertEquals(List.of(), RAN);
    }

    @Test
    void aNameInNoCatalogIsUnknown() throws Exception {
        ToolResultBlock result = run(new CatalogThinker(false), call("ghost_tool", "id_1")).get("id_1");
        assertTrue(result.isError());
        assertTrue(result.resultJson().contains("Unknown tool"), result.resultJson());
    }

    @Test
    void aReadOnlyThinkerIsOfferedTheReadOnlyToolsOfItsCatalog() throws Exception {
        CatalogThinker thinker = new CatalogThinker(true);
        thinker.buildToolDefinitionBlocks();
        ToolProvider door = thinker.toolRegistry.getProviderByName(RequestToolsProvider.NAME);
        assertNotNull(door, "a read-only thinker keeps request_tools");
        assertTrue(door.schemaJson().contains("catalog_reader"));
        assertFalse(door.schemaJson().contains("catalog_writer"), "a tool that changes something is not listed");
        Set<String> offered = new LinkedHashSet<>();
        for (ToolProvider provider : ToolHub.getInstance().catalogOf(thinker)) {
            offered.add(provider.name());
        }
        assertEquals(Set.of("catalog_reader"), offered, "the one catalog request_tools, find_tools and a call by name read");
    }

    @Test
    void aReadOnlyThinkerWithALongCatalogKeepsFindTools() {
        int listed = Settings.get(SommelierSettings.class).listedTools;
        Settings.get(SommelierSettings.class).listedTools = 0;
        try {
            CatalogThinker thinker = new CatalogThinker(true);
            thinker.buildToolDefinitionBlocks();
            assertTrue(thinker.toolRegistry.hasTool(FindToolsTool.NAME));
            assertTrue(thinker.toolRegistry.hasTool(RequestToolsProvider.NAME));
        }
        finally {
            Settings.get(SommelierSettings.class).listedTools = listed;
        }
    }

    @Test
    void aReadOnlyThinkerIsRefusedAToolThatChangesSomething() throws Exception {
        CatalogThinker thinker = new CatalogThinker(true);
        RequestToolsResult asked = ToolHub.getInstance().requestTools(thinker, List.of("catalog_writer", "catalog_reader"), thinker.toolRegistry);
        assertEquals(List.of("catalog_reader"), asked.getAdmitted());
        assertEquals("catalog_writer", asked.getRejected().get(0).getName(), "a request by name for a tool that is not read-only is refused");
        ToolResultBlock result = run(thinker, call("catalog_writer", "id_1")).get("id_1");
        assertTrue(result.isError(), "and so is a call to it by name");
        assertEquals(List.of(), RAN);
    }

    @Test
    void aThinkerThatIsNotReadOnlyIsOfferedItsWholeCatalog() {
        CatalogThinker thinker = new CatalogThinker(false);
        thinker.buildToolDefinitionBlocks();
        String schema = thinker.toolRegistry.getProviderByName(RequestToolsProvider.NAME).schemaJson();
        assertTrue(schema.contains("catalog_reader") && schema.contains("catalog_writer"));
    }

    // ======================== Harness ========================

    static ToolCall call(String toolName, String toolUseId) throws Exception {
        ToolCall call = new ToolCall();
        call.setToolName(toolName);
        call.setToolUseId(toolUseId);
        // raw, as the response handler leaves the input of a tool that is not in the palette
        call.setInput(NucleoJsonSerializer.readTree("{\"value\":\"north\"}"));
        return call;
    }

    /** Runs the calls as one turn of the thinker and returns their results by tool-use id. */
    static Map<String, ToolResultBlock> run(AbstractThinker<?, ?> thinker, ToolCall... calls) throws Exception {
        Message turn = JobDispatcher.getInstance().submit(new Harness(thinker, Arrays.asList(calls))).get();
        Map<String, ToolResultBlock> byId = new LinkedHashMap<>();
        for (ContentBlock block : ((OutgoingMessage<?>) turn).getContentBlocks()) {
            if (block instanceof ToolResultBlock result) {
                byId.put(result.toolUseId(), result);
            }
        }
        return byId;
    }

    /** Runs executeTools inside a job, as an orchestrator, and returns the results turn. */
    private static class Harness extends AbstractDoer<Void, Message> {
        private final AbstractThinker<?, ?> thinker;
        private final List<ToolCall> calls;

        Harness(AbstractThinker<?, ?> thinker, List<ToolCall> calls) {
            super(ROOT, "catalog-call-harness");
            this.thinker = thinker;
            this.calls = calls;
        }

        @Override
        public Message execute(JobContext<Message> context) throws LLMReadableCheckedException {
            try {
                ConversationContext conversation = TestModels.conversation(TestModels.small());
                conversation.addTools(thinker.buildToolDefinitionBlocks());
                thinker.executeTools(calls, conversation, JobDispatcher.getInstance(), "test-user", context, 0L);
                List<Message> messages = conversation.getMessages();
                return messages.get(messages.size() - 1);
            }
            catch (Exception e) {
                throw LLMReadableCheckedException.unwrap(e);
            }
        }
    }

    /** A thinker with an empty palette and a catalog of one reader and one writer. */
    private static class CatalogThinker extends AbstractThinker<VoidThinkerInput, VoidThinkerOutput> {
        /** A tool this thinker narrows out of its catalog, when set. */
        String withheld;

        CatalogThinker(boolean readOnly) {
            super(ROOT, new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT), readOnly);
        }

        @Override
        public Depth getDepth() {
            return Depth.STANDARD;
        }

        @Override
        protected List<Class<? extends Tool>> declareDefaultTools() {
            return List.of();
        }

        @Override
        protected ToolSelector declareCompatibleTools() {
            return new ToolSelector(ReaderTool.class, WriterTool.class);
        }

        @Override
        protected Set<ToolProvider> reconcileCatalog(Set<ToolProvider> compatible) {
            Set<ToolProvider> kept = new LinkedHashSet<>();
            for (ToolProvider provider : compatible) {
                if (!provider.name().equals(withheld)) {
                    kept.add(provider);
                }
            }
            return kept;
        }

        @Override
        protected void runThinkingLoop(ConversationContext conversation, JobContext<VoidThinkerOutput> context) {
        }

        @Override
        protected VoidThinkerOutput getResult() {
            return null;
        }
    }

    static class DenyingGuard extends AbstractAdmissionGuardrail {
        DenyingGuard(Identifiable parent) {
            super(parent);
        }

        @Override
        protected void checkAdmission() throws GuardrailException {
            throw new GuardrailException("not for this user");
        }
    }

    public static class Input {
        private String value;

        public String getValue() {
            return value;
        }

        public void setValue(String value) {
            this.value = value;
        }
    }

    public static class Output {
        public String result = "ok";
    }

    @Impact(ToolImpact.READ_ONLY)
    @ToolName("catalog_reader")
    @LLMDescription("Test tool that reads")
    public static class ReaderTool extends AbstractTool<Input, Output> {
        public ReaderTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public JobRequirements getRequirements() {
            JobRequirements requirements = new JobRequirements();
            requirements.setRequiresTransaction(false);
            return requirements;
        }

        @Override
        public Output execute(JobResources resources, JobContext<Output> context) {
            RAN.add("catalog_reader:" + getInput().getValue());
            return new Output();
        }
    }

    @ToolName("catalog_writer")
    @LLMDescription("Test tool that writes")
    @Impact(ToolImpact.IRREVERSIBLE)
    public static class WriterTool extends AbstractTool<Input, Output> {
        public WriterTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public JobRequirements getRequirements() {
            JobRequirements requirements = new JobRequirements();
            requirements.setRequiresTransaction(false);
            return requirements;
        }

        @Override
        public Output execute(JobResources resources, JobContext<Output> context) {
            RAN.add("catalog_writer:" + getInput().getValue());
            return new Output();
        }
    }
}
