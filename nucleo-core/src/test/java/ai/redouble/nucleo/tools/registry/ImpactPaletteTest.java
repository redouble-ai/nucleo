/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.registry;

import ai.redouble.nucleo.guardrails.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.mcp.*;
import ai.redouble.nucleo.mcp.server.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.thinking.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ImpactPalette}, the enforcement behind a thinker bound to a ceiling,
 * and for the declaration it reads: {@link Impact} on a tool class.
 *
 * <p>What these pin down is that the two enforcement points disagree in the one way that
 * matters: the sweep only shapes what a thinker offers, while the admission check is what
 * actually holds when the registry is widened after the offer was built. A test that only
 * exercised the sweep would pass against an implementation with no guarantee at all.
 *
 * <p>They also pin the rule for a tool that declared nothing and the one-way latch, because
 * both are load bearing: an undeclared tool must be held to be irreversible under every
 * ceiling that withholds anything, and a binding must not be revocable.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-08-06)
 */
public class ImpactPaletteTest {

    private static final String OWNER = "TestSkeptic";

    public static class Input {
        private String value;

        public String getValue() {
            return value;
        }

        public void setValue(String value) {
            this.value = value;
        }
    }

    @ToolName("reader")
    @LLMDescription("Reads a thing and changes nothing")
    @Impact(ToolImpact.READ_ONLY)
    public static class ReaderTool extends AbstractTool<Input, String> {
        public ReaderTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public String execute(JobResources resources, JobContext<String> context) {
            return "read";
        }
    }

    @ToolName("second_reader")
    @LLMDescription("Also reads a thing")
    @Impact(ToolImpact.READ_ONLY)
    public static class SecondReaderTool extends AbstractTool<Input, String> {
        public SecondReaderTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public String execute(JobResources resources, JobContext<String> context) {
            return "read";
        }
    }

    @ToolName("noter")
    @LLMDescription("Adds a note that can be removed again")
    @Impact(ToolImpact.REVERSIBLE)
    public static class NoterTool extends AbstractTool<Input, String> {
        public NoterTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public String execute(JobResources resources, JobContext<String> context) {
            return "noted";
        }
    }

    @ToolName("deleter")
    @LLMDescription("Deletes a thing for good")
    @Impact(ToolImpact.IRREVERSIBLE)
    public static class DeleterTool extends AbstractTool<Input, String> {
        public DeleterTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public String execute(JobResources resources, JobContext<String> context) {
            return "deleted";
        }
    }

    /** Declares nothing: nobody vouched for it. */
    @ToolName("writer")
    @LLMDescription("Writes a thing")
    public static class WriterTool extends AbstractTool<Input, String> {
        public WriterTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public String execute(JobResources resources, JobContext<String> context) {
            return "wrote";
        }
    }

    /** Still carries the deprecated mark and nothing else. */
    @SuppressWarnings("removal")
    @ToolName("old_reader")
    @LLMDescription("Reads a thing, marked the earlier way")
    @ReadOnly
    public static class OldReaderTool extends AbstractTool<Input, String> {
        public OldReaderTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public String execute(JobResources resources, JobContext<String> context) {
            return "read";
        }
    }

    /** Carries the deprecated mark and an agreeing declaration, as a class does mid-migration. */
    @SuppressWarnings("removal")
    @ToolName("both_reader")
    @LLMDescription("Reads a thing, marked both ways")
    @ReadOnly
    @Impact(ToolImpact.READ_ONLY)
    public static class BothReaderTool extends AbstractTool<Input, String> {
        public BothReaderTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public String execute(JobResources resources, JobContext<String> context) {
            return "read";
        }
    }

    /** Contradicts itself: marked read-only and declared reversible. */
    @SuppressWarnings("removal")
    @ToolName("contradiction")
    @LLMDescription("Says two things about itself")
    @ReadOnly
    @Impact(ToolImpact.REVERSIBLE)
    public static class ContradictingTool extends AbstractTool<Input, String> {
        public ContradictingTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public String execute(JobResources resources, JobContext<String> context) {
            return "confused";
        }
    }

    /** Extends a declared tool and declares nothing itself. */
    @ToolName("reader_child")
    @LLMDescription("A subclass of a read-only tool")
    public static class ReaderChildTool extends ReaderTool {
        public ReaderChildTool(Identifiable parent) {
            super(parent);
        }
    }

    @Test
    void aToolsImpactIsTheOneItDeclares() {
        assertEquals(ToolImpact.READ_ONLY, ClassToolProvider.of(ReaderTool.class).impact());
        assertEquals(ToolImpact.REVERSIBLE, ClassToolProvider.of(NoterTool.class).impact());
        assertEquals(ToolImpact.IRREVERSIBLE, ClassToolProvider.of(DeleterTool.class).impact());
    }

    @Test
    void aToolThatDeclaresNothingHasNoImpact() {
        assertNull(ClassToolProvider.of(WriterTool.class).impact(),
                "a tool that carries no @Impact must not be given one: undeclared and irreversible are told apart for the model and the log");
    }

    /** Declares nothing and is wrapped by one test alone, so that test sees its first registration. */
    @ToolName("unvouched")
    @LLMDescription("A tool nobody declared an impact for")
    public static class UnvouchedTool extends AbstractTool<Input, String> {
        public UnvouchedTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public String execute(JobResources resources, JobContext<String> context) {
            return "done";
        }
    }

    @Test
    void aToolThatDeclaresNothingIsNamedInTheLogOnce() {
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> captured = new ch.qos.logback.core.read.ListAppender<>();
        ch.qos.logback.classic.Logger root = (ch.qos.logback.classic.Logger)org.slf4j.LoggerFactory.getLogger(ch.qos.logback.classic.Logger.ROOT_LOGGER_NAME);
        captured.setContext(root.getLoggerContext());
        captured.start();
        root.addAppender(captured);
        try {
            ClassToolProvider.of(UnvouchedTool.class);
            ClassToolProvider.of(UnvouchedTool.class);
            ClassToolProvider.of(NoterTool.class);
        }
        finally {
            root.detachAppender(captured);
        }
        List<String> warnings = new ArrayList<>();
        for (ch.qos.logback.classic.spi.ILoggingEvent event : captured.list) {
            if (event.getLevel() == ch.qos.logback.classic.Level.WARN && event.getFormattedMessage().contains("@Impact")) {
                warnings.add(event.getFormattedMessage());
            }
        }
        assertEquals(1, warnings.size(), "an undeclared tool is named once however often it is registered, a declared one never: " + warnings);
        assertTrue(warnings.get(0).contains("unvouched") && warnings.get(0).contains(UnvouchedTool.class.getName()),
                "the warning names the tool and its class: " + warnings.get(0));
    }

    @Test
    void aDeclarationIsNotInherited() {
        assertNull(ClassToolProvider.of(ReaderChildTool.class).impact(),
                "a subclass can do what its parent does not, so it declares its own impact");
    }

    @Test
    void theDeprecatedMarkIsReadAsReadOnly() {
        assertEquals(ToolImpact.READ_ONLY, ClassToolProvider.of(OldReaderTool.class).impact());
        assertEquals(ToolImpact.READ_ONLY, ClassToolProvider.of(BothReaderTool.class).impact(), "an agreeing pair is one declaration");
    }

    @Test
    void aToolMarkedReadOnlyThatDeclaresAnotherImpactIsRefused() {
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> ClassToolProvider.of(ContradictingTool.class));
        assertTrue(thrown.getMessage().contains(ContradictingTool.class.getName()), "the refusal names the class: " + thrown.getMessage());
    }

    @SuppressWarnings("removal")
    @Test
    void theDeprecatedQuestionFollowsTheImpact() {
        assertTrue(ClassToolProvider.of(ReaderTool.class).readOnly());
        assertFalse(ClassToolProvider.of(NoterTool.class).readOnly());
        assertFalse(ClassToolProvider.of(WriterTool.class).readOnly(), "a tool that declares nothing must not be treated as read-only");
    }

    @SuppressWarnings("removal")
    @Test
    void aProviderThatOverridesOnlyTheDeprecatedQuestionKeepsItsAnswer() {
        ToolProvider old = new DelegatingProvider(ClassToolProvider.of(WriterTool.class)) {
            @Override
            public boolean readOnly() {
                return true;
            }
        };
        assertEquals(ToolImpact.READ_ONLY, old.impact(), "a provider written before impact() existed is read as before");
        ToolProvider silent = new DelegatingProvider(ClassToolProvider.of(WriterTool.class));
        assertNull(silent.impact(), "a provider that asserts nothing has no impact");
    }

    @Test
    void theOrderOfTheImpactsIsTheContract() {
        assertTrue(ToolImpact.READ_ONLY.within(ToolImpact.READ_ONLY));
        assertTrue(ToolImpact.READ_ONLY.within(ToolImpact.REVERSIBLE));
        assertTrue(ToolImpact.REVERSIBLE.within(ToolImpact.REVERSIBLE));
        assertTrue(ToolImpact.REVERSIBLE.within(ToolImpact.IRREVERSIBLE));
        assertFalse(ToolImpact.REVERSIBLE.within(ToolImpact.READ_ONLY));
        assertFalse(ToolImpact.IRREVERSIBLE.within(ToolImpact.REVERSIBLE));
    }

    @Test
    void noCeilingAndTheHighestCeilingWithholdNothing() {
        assertFalse(ImpactPalette.binds(null));
        assertFalse(ImpactPalette.binds(ToolImpact.IRREVERSIBLE));
        assertTrue(ImpactPalette.binds(ToolImpact.REVERSIBLE));
        assertTrue(ImpactPalette.binds(ToolImpact.READ_ONLY));
        assertTrue(ImpactPalette.admits(null, ClassToolProvider.of(WriterTool.class)));
        assertTrue(ImpactPalette.admits(ToolImpact.IRREVERSIBLE, ClassToolProvider.of(WriterTool.class)),
                "an undeclared tool is held to be irreversible, which the highest ceiling admits");
    }

    @Test
    void sweepWithholdsMutatingToolsAndKeepsReaders() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(ReaderTool.class);
        registry.register(WriterTool.class);
        registry.register(NoterTool.class);
        registry.register(SecondReaderTool.class);

        ImpactPalette.sweep(registry, ToolImpact.READ_ONLY, OWNER);

        assertEquals(2, registry.getAllProviders().size());
        assertTrue(registry.hasTool("reader"));
        assertTrue(registry.hasTool("second_reader"));
        assertFalse(registry.hasTool("writer"));
        assertFalse(registry.hasTool("noter"), "a reversible tool changes something, so a read-only thinker is not offered it");
    }

    @Test
    void sweepUnderAReversibleCeilingKeepsReadersAndReversibleToolsAndNoOther() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(ReaderTool.class);
        registry.register(NoterTool.class);
        registry.register(DeleterTool.class);
        registry.register(WriterTool.class);

        ImpactPalette.sweep(registry, ToolImpact.REVERSIBLE, OWNER);

        assertEquals(2, registry.getAllProviders().size());
        assertTrue(registry.hasTool("reader"));
        assertTrue(registry.hasTool("noter"));
        assertFalse(registry.hasTool("deleter"), "a tool declared irreversible is above the ceiling");
        assertFalse(registry.hasTool("writer"), "a tool that declared nothing is held to be irreversible");
    }

    @Test
    void sweepIsIdempotent() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(ReaderTool.class);
        registry.register(WriterTool.class);

        ImpactPalette.sweep(registry, ToolImpact.READ_ONLY, OWNER);
        ImpactPalette.sweep(registry, ToolImpact.READ_ONLY, OWNER);

        assertEquals(1, registry.getAllProviders().size());
        assertTrue(registry.hasTool("reader"));
    }

    @Test
    void subThinkerRegisteredByItsClassAloneIsWithheldLikeAnyIrreversibleTool() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(SubThinker.class);
        registry.register(ReaderTool.class);

        ImpactPalette.sweep(registry, ToolImpact.READ_ONLY, OWNER);

        assertFalse(registry.hasTool("sub_thinker"),
                "the class alone names no holder whose ceiling the sub-agent would take, so it is held to be irreversible");
    }

    @Test
    void aBoundThinkerKeepsSubThinkerAtItsOwnCeiling() {
        for (ToolImpact ceiling : List.of(ToolImpact.READ_ONLY, ToolImpact.REVERSIBLE)) {
            Map<String, String> definitions = definitionsOf(new PaletteThinker(Job.workflow("test-user", "impact-palette-test"), ceiling));
            String tag = ", " + ceiling.name().toLowerCase().replace('_', '-') + "]";
            assertTrue(definitions.containsKey("sub_thinker"), "a sub-agent inherits its caller's ceiling, so delegating stays within it, under " + ceiling);
            assertTrue(definitions.get("sub_thinker").endsWith(tag), "a call to sub_thinker can change what its holder can: " + definitions.get("sub_thinker"));
        }
    }

    @Test
    void anUnboundThinkersSubThinkerIsIrreversible() {
        Map<String, String> definitions = definitionsOf(new PaletteThinker(Job.workflow("test-user", "impact-palette-test"), null));
        assertTrue(definitions.get("sub_thinker").endsWith(", irreversible]"),
                "nothing binds the holder, so its sub-agent can do whatever it can: " + definitions.get("sub_thinker"));
    }

    @Test
    void aSubAgentHoldsItsOwnSubThinkerAndNeverItsParents() {
        PaletteThinker parent = new PaletteThinker(Job.workflow("test-user", "impact-palette-test"), ToolImpact.REVERSIBLE);
        SubThinker delegate = new SubThinker(parent);
        int held = 0;
        for (ToolProvider provider : delegate.getProviders()) {
            if ("sub_thinker".equals(provider.name())) {
                held++;
                assertNotSame(providerNamed(parent, "sub_thinker"), provider,
                        "the parent's sub_thinker answers the parent's ceiling; the delegate's answers its own");
            }
        }
        assertEquals(1, held);
    }

    private static ToolProvider providerNamed(AbstractThinker<?, ?> thinker, String name) {
        for (ToolProvider provider : thinker.getProviders()) {
            if (name.equals(provider.name())) {
                return provider;
            }
        }
        throw new AssertionError(name + " is not among the thinker's tools");
    }

    @Test
    void admissionAllowsAReadOnlyTool() throws GuardrailException {
        ToolRegistry registry = new ToolRegistry();
        registry.register(ReaderTool.class);

        ImpactPalette.require(registry, "reader", ToolImpact.READ_ONLY, OWNER);
    }

    @Test
    void admissionUnderAReversibleCeilingAllowsWhatIsWithinIt() throws GuardrailException {
        ToolRegistry registry = new ToolRegistry();
        registry.register(ReaderTool.class);
        registry.register(NoterTool.class);

        ImpactPalette.require(registry, "reader", ToolImpact.REVERSIBLE, OWNER);
        ImpactPalette.require(registry, "noter", ToolImpact.REVERSIBLE, OWNER);
    }

    @Test
    void admissionRefusesAMutatingToolEvenWhenTheSweepNeverRan() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(WriterTool.class);
        registry.register(NoterTool.class);

        GuardrailException thrown = assertThrows(GuardrailException.class,
                () -> ImpactPalette.require(registry, "writer", ToolImpact.READ_ONLY, OWNER));
        assertTrue(thrown.getMessage().contains("writer"));
        assertThrows(GuardrailException.class, () -> ImpactPalette.require(registry, "noter", ToolImpact.READ_ONLY, OWNER),
                "a reversible tool changes something, so a read-only thinker may not call it");
    }

    @Test
    void admissionUnderAReversibleCeilingRefusesWhatIsAboveIt() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(DeleterTool.class);
        registry.register(WriterTool.class);

        GuardrailException declared = assertThrows(GuardrailException.class,
                () -> ImpactPalette.require(registry, "deleter", ToolImpact.REVERSIBLE, OWNER));
        assertTrue(declared.getMessage().contains("deleter"));
        assertThrows(GuardrailException.class, () -> ImpactPalette.require(registry, "writer", ToolImpact.REVERSIBLE, OWNER),
                "a call to a tool that declared nothing is refused under a reversible ceiling");
    }

    @Test
    void admissionRefusesAToolAddedAfterTheDefinitionsWereBuilt() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(ReaderTool.class);
        ImpactPalette.sweep(registry, ToolImpact.READ_ONLY, OWNER);
        // Whatever widens the registry mid-turn - request_tools, a ToolHub system-wide
        // tool, a direct addTool - lands after the offer was made. Admission is the only
        // point that still sees it.
        registry.register(WriterTool.class);

        assertThrows(GuardrailException.class,
                () -> ImpactPalette.require(registry, "writer", ToolImpact.READ_ONLY, OWNER));
    }

    @Test
    void admissionRefusesAnUnknownToolName() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(ReaderTool.class);

        assertThrows(GuardrailException.class,
                () -> ImpactPalette.require(registry, "never_registered", ToolImpact.READ_ONLY, OWNER));
        assertThrows(GuardrailException.class,
                () -> ImpactPalette.require(registry, "never_registered", ToolImpact.REVERSIBLE, OWNER));
    }

    @Test
    void admissionChecksNothingWhereNothingBinds() throws GuardrailException {
        ToolRegistry registry = new ToolRegistry();
        registry.register(WriterTool.class);

        ImpactPalette.require(registry, "writer", null, OWNER);
        ImpactPalette.require(registry, "writer", ToolImpact.IRREVERSIBLE, OWNER);
    }

    @Test
    void aRefusalRepeatsTheToolNameToTheLogAndNotToTheModel() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(DeleterTool.class);

        GuardrailException thrown = assertThrows(GuardrailException.class,
                () -> ImpactPalette.require(registry, "deleter", ToolImpact.REVERSIBLE, OWNER));
        assertTrue(thrown.getMessage().contains("deleter"), "the log reads the name");
        assertFalse(thrown.getLLMMessage().contains("deleter"), "the tool name is the model's own text and is not repeated to it");
    }

    @Test
    void requestToolsIsReadOnlyWhateverItsCatalogHolds() {
        assertEquals(ToolImpact.READ_ONLY, new RequestToolsProvider(Set.of()).impact());
        assertEquals(ToolImpact.READ_ONLY,
                new RequestToolsProvider(Set.of(ClassToolProvider.of(NoterTool.class), ClassToolProvider.of(DeleterTool.class))).impact(),
                "listing and activating tools changes nothing, however much the tools themselves can change");
        assertEquals(ToolImpact.READ_ONLY,
                new RequestToolsProvider(Set.of(ClassToolProvider.of(ReaderTool.class), ClassToolProvider.of(WriterTool.class))).impact(),
                "an undeclared tool in the catalog says nothing about request_tools itself");
        assertEquals(ToolImpact.READ_ONLY, ClassToolProvider.of(RequestToolsTool.class).impact());
    }

    @Test
    void requestToolsStaysInABoundPaletteAndTheToolsAboveTheCeilingDoNot() {
        for (ToolImpact ceiling : List.of(ToolImpact.READ_ONLY, ToolImpact.REVERSIBLE)) {
            ToolRegistry registry = new ToolRegistry();
            registry.register(new RequestToolsProvider(Set.of(ClassToolProvider.of(ReaderTool.class), ClassToolProvider.of(DeleterTool.class),
                    ClassToolProvider.of(WriterTool.class))));
            registry.register(ReaderTool.class);
            registry.register(DeleterTool.class);
            registry.register(WriterTool.class);

            ImpactPalette.sweep(registry, ceiling, OWNER);

            assertTrue(registry.hasTool(RequestToolsProvider.NAME), "request_tools is within every ceiling, under " + ceiling);
            assertTrue(registry.hasTool("reader"));
            assertFalse(registry.hasTool("deleter"), "a tool above the ceiling is withheld however it came, under " + ceiling);
            assertFalse(registry.hasTool("writer"), "an undeclared tool is withheld, under " + ceiling);
        }
    }

    @Test
    void aToolGrantedAboveTheCeilingIsStillRefusedWhenCalled() {
        // request_tools is offered to a bound thinker whatever its catalog holds, so the
        // guarantee is the check at the call: a grant cannot carry a tool past the ceiling
        ToolRegistry registry = new ToolRegistry();
        registry.register(new RequestToolsProvider(Set.of(ClassToolProvider.of(DeleterTool.class))));
        registry.register(DeleterTool.class);

        assertThrows(GuardrailException.class, () -> ImpactPalette.require(registry, "deleter", ToolImpact.REVERSIBLE, OWNER));
        assertThrows(GuardrailException.class, () -> ImpactPalette.require(registry, "deleter", ToolImpact.READ_ONLY, OWNER));
    }

    /** A thinker that holds one tool of every kind and never runs: only its definitions are read. */
    static class PaletteThinker extends SingleObjectiveThinker<VoidThinkerInput, VoidThinkerOutput> {
        PaletteThinker(Identifiable parent, ToolImpact ceiling) {
            super(parent, new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT), ceiling);
            setAnswerHandler(new PojoResponseHandler<>(VoidThinkerOutput.class));
            setInput(new VoidThinkerInput());
        }

        @Override
        protected List<Class<? extends Tool>> declareDefaultTools() {
            return List.of(ReaderTool.class, NoterTool.class, DeleterTool.class, WriterTool.class);
        }

        @Override
        protected String getSystemPromptText() {
            return "palette fixture";
        }
    }

    private static Map<String, String> definitionsOf(PaletteThinker thinker) {
        Map<String, String> descriptions = new LinkedHashMap<>();
        for (ContentBlocks.ToolDefinitionBlock block : thinker.buildToolDefinitionBlocks()) {
            descriptions.put(block.name(), block.description());
        }
        return descriptions;
    }

    @Test
    void theModelReadsADeclaredImpactAndIsToldWhenNoneWasDeclared() {
        Map<String, String> definitions = definitionsOf(new PaletteThinker(Job.workflow("test-user", "impact-palette-test"), null));
        assertTrue(definitions.get("reader").endsWith(", read-only]"), definitions.get("reader"));
        assertTrue(definitions.get("noter").endsWith(", reversible]"), definitions.get("noter"));
        assertTrue(definitions.get("deleter").endsWith(", irreversible]"), definitions.get("deleter"));
        assertTrue(definitions.get("writer").endsWith(", impact unspecified]"),
                "a tool that declared nothing is said to have declared nothing, never to be irreversible: " + definitions.get("writer"));
    }

    @Test
    void aThinkerBoundToReversibleToolsOffersThoseAndReadersAndNoOther() {
        Map<String, String> definitions = definitionsOf(new PaletteThinker(Job.workflow("test-user", "impact-palette-test"), ToolImpact.REVERSIBLE));
        assertTrue(definitions.containsKey("reader"));
        assertTrue(definitions.containsKey("noter"));
        assertFalse(definitions.containsKey("deleter"), "declared irreversible, so above the ceiling");
        assertFalse(definitions.containsKey("writer"), "declared nothing, so held to be irreversible");
        for (Map.Entry<String, String> definition : definitions.entrySet()) {
            assertTrue(definition.getValue().endsWith(", read-only]") || definition.getValue().endsWith(", reversible]"),
                    "every tool offered under the ceiling is within it: " + definition.getKey() + " " + definition.getValue());
        }
    }

    @Test
    void aToolServedOverMcpPublishesItsDeclaredImpactInTheStandardHints() {
        var reader = McpSchemaPublisher.publish(ClassToolProvider.of(ReaderTool.class), SchemaDialect.CANONICAL).annotations();
        assertTrue(reader.readOnlyHint());
        assertNull(reader.destructiveHint(), "the protocol gives the destructive hint no meaning on a read-only tool");
        var noter = McpSchemaPublisher.publish(ClassToolProvider.of(NoterTool.class), SchemaDialect.CANONICAL).annotations();
        assertFalse(noter.readOnlyHint());
        assertEquals(Boolean.FALSE, noter.destructiveHint(), "a reversible tool is not destructive");
        var deleter = McpSchemaPublisher.publish(ClassToolProvider.of(DeleterTool.class), SchemaDialect.CANONICAL).annotations();
        assertFalse(deleter.readOnlyHint());
        assertEquals(Boolean.TRUE, deleter.destructiveHint());
        var writer = McpSchemaPublisher.publish(ClassToolProvider.of(WriterTool.class), SchemaDialect.CANONICAL).annotations();
        assertFalse(writer.readOnlyHint());
        assertNull(writer.destructiveHint(), "nothing is asserted about a tool that declared no impact");
    }

    @Test
    void theCeilingIsFixedAtConstruction() throws NoSuchFieldException {
        // The binding must cover the thinker's whole life, not the part after someone
        // remembered to ask for it: a supervisor is trustworthy because it never ran
        // anything above its ceiling, not because it stopped. A final field is what makes
        // that true, so nothing may reintroduce a way to change it after construction.
        java.lang.reflect.Field field = AbstractThinker.class.getDeclaredField("impactCeiling");
        assertTrue(java.lang.reflect.Modifier.isFinal(field.getModifiers()),
                "AbstractThinker.impactCeiling must be final");
        for (java.lang.reflect.Method method : AbstractThinker.class.getMethods()) {
            Class<?>[] params = method.getParameterTypes();
            boolean takesBoolean = params.length == 1
                    && (params[0] == boolean.class || params[0] == Boolean.class);
            assertFalse(takesBoolean && method.getName().toLowerCase().contains("readonly"),
                    "AbstractThinker must expose no way to change read-only after construction");
            boolean takesImpact = params.length == 1 && params[0] == ToolImpact.class;
            assertFalse(takesImpact, "AbstractThinker must expose no way to change its ceiling after construction: " + method.getName());
        }
    }

    /** A provider that answers every question from another and asserts nothing of its own. */
    private static class DelegatingProvider implements ToolProvider {
        private final ToolProvider delegate;

        DelegatingProvider(ToolProvider delegate) {
            this.delegate = delegate;
        }

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public ai.redouble.nucleo.prompt.Prompt description() {
            return delegate.description();
        }

        @Override
        public String schemaJson() {
            return delegate.schemaJson();
        }

        @Override
        public ToolWeight weight() {
            return delegate.weight();
        }

        @Override
        public String displayName() {
            return delegate.displayName();
        }

        @Override
        public String actionVerb() {
            return delegate.actionVerb();
        }

        @Override
        public Class<?> inputType() {
            return delegate.inputType();
        }

        @Override
        public Class<? extends Tool> toolClass() {
            return delegate.toolClass();
        }

        @Override
        public Object parseInput(com.fasterxml.jackson.databind.JsonNode raw) throws ai.redouble.nucleo.harness.errors.CorrectableLLMException {
            return delegate.parseInput(raw);
        }

        @Override
        public Tool<?, ?> create(Identifiable parent) throws ai.redouble.nucleo.harness.errors.LLMReadableCheckedException {
            return delegate.create(parent);
        }
    }
}
