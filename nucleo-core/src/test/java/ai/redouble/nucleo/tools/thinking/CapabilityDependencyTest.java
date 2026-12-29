/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.guardrails.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.mcp.*;
import ai.redouble.nucleo.prompt.*;
import ai.redouble.nucleo.prompt.skill.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.guardrails.*;
import ai.redouble.nucleo.tools.registry.*;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The contract of a capability's dependencies, as a thinker resolves them each turn:
 *
 * <ul>
 *   <li>Tools and skills share one name space, so a dependency names exactly one capability</li>
 *   <li>A required dependency is held from the first turn wherever the capability is offered,
 *       in the palette or in the catalog; a suggested one joins what the model may pull in,
 *       and the capability is offered regardless</li>
 *   <li>Dependencies are transitive, and two capabilities may depend on each other</li>
 *   <li>A dependency grants nothing: it passes the admission a declaration would</li>
 *   <li>A capability whose required dependency is refused or missing is not available, and
 *       the model that asks for it or calls it is told which dependency and why</li>
 *   <li>{@link Requires} and {@link Suggests} are inherited, and a name both required and
 *       suggested is refused</li>
 * </ul>
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-28)
 */
class CapabilityDependencyTest {
    private static final Identifiable ROOT = Job.workflow("test-user", "capability-dependency-test");

    @BeforeAll
    static void startDispatcher() {
        JobDispatcher.getInstance().start();
    }

    @BeforeEach
    void fresh() {
        ToolHub.getInstance().resetAll();
        SkillRegistry.resetAll();
        // The process knows the dependency tools without this test's thinker declaring them
        ToolHub.getInstance().registerCompatible(Elsewhere.class, ClassToolProvider.of(HelperTool.class),
                ClassToolProvider.of(HintTool.class), ClassToolProvider.of(DeepTool.class), ClassToolProvider.of(ChainTool.class),
                ClassToolProvider.of(WriterTool.class));
    }

    // --- One name space ---

    @Test
    void aSkillCannotTakeTheNameOfAKnownTool() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> SkillRegistry.register(skill("dep_helper", List.of())));
        assertTrue(refused.getMessage().contains("one name space"), refused.getMessage());
    }

    @Test
    void aToolCannotTakeTheNameOfASkill() {
        SkillRegistry.register(skill("taken-name", List.of()));
        ToolRegistry registry = new ToolRegistry();
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> registry.register(TakenNameTool.class));
        assertTrue(refused.getMessage().contains("one name space"), refused.getMessage());
    }

    // --- Required and suggested ---

    @Test
    void aRequiredToolOfAPaletteToolIsHeldFromTheFirstTurn() {
        DependencyThinker thinker = new DependencyThinker(List.of(NeedsHelperTool.class), null);
        thinker.buildToolDefinitionBlocks();
        assertTrue(thinker.toolRegistry.hasTool("dep_helper"), "the tool its palette tool requires is in the palette");
    }

    @Test
    void aRequiredToolOfACatalogToolIsHeldFromTheFirstTurn() {
        DependencyThinker thinker = new DependencyThinker(List.of(), new ToolSelector(NeedsHelperTool.class));
        thinker.buildToolDefinitionBlocks();
        assertFalse(thinker.toolRegistry.hasTool("dep_needs_helper"), "the catalog tool itself waits for the model to pull it in");
        assertTrue(thinker.toolRegistry.hasTool("dep_helper"), "what it requires is held from the first turn");
    }

    @Test
    void aSuggestedToolJoinsTheCatalogAndTheCapabilityIsOfferedRegardless() throws Exception {
        DependencyThinker thinker = new DependencyThinker(List.of(SuggestsHintTool.class), null);
        thinker.buildToolDefinitionBlocks();
        assertTrue(thinker.toolRegistry.hasTool("dep_suggests_hint"));
        assertFalse(thinker.toolRegistry.hasTool("dep_hint"), "a suggested tool is not held");
        assertTrue(names(ToolHub.getInstance().catalogOf(thinker)).contains("dep_hint"), "it is in the catalog");
        RequestToolsResult asked = ToolHub.getInstance().requestTools(thinker, List.of("dep_hint"), thinker.toolRegistry);
        assertEquals(List.of("dep_hint"), asked.getAdmitted(), "and the model may pull it in");
    }

    @Test
    void aRefusedSuggestedToolIsLeftOutAndTheCapabilityStaysOffered() {
        ToolHub.getInstance().registerAdmission(null, HintTool.class, Denying::new);
        DependencyThinker thinker = new DependencyThinker(List.of(SuggestsHintTool.class), null);
        thinker.buildToolDefinitionBlocks();
        assertTrue(thinker.toolRegistry.hasTool("dep_suggests_hint"));
        assertFalse(names(ToolHub.getInstance().catalogOf(thinker)).contains("dep_hint"));
    }

    @Test
    void aRequiredSkillOfAToolIsInTheConversationFromTheFirstTurn() {
        SkillRegistry.register(skill("dep-guide", List.of()));
        DependencyThinker thinker = new DependencyThinker(List.of(NeedsGuideTool.class), null);
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addTools(thinker.buildToolDefinitionBlocks());
        thinker.admitConfiguredSkills(conversation);
        assertEquals(List.of("dep-guide"), skillNames(conversation));
    }

    @Test
    void aSkillsRequiredToolIsHeldAndItsSuggestedSkillJoinsTheSkillCatalog() {
        SkillRegistry.register(skill("dep-extra", List.of()));
        SkillRegistry.register(skill("dep-reader", List.of(Dependency.required("dep_helper"), Dependency.suggested("dep-extra"))));
        DependencyThinker thinker = new DependencyThinker(List.of(), null);
        thinker.defaultSkills = List.of("dep-reader");
        thinker.buildToolDefinitionBlocks();
        assertTrue(thinker.toolRegistry.hasTool("dep_helper"), "the tool the default skill requires is in the palette");
        assertTrue(names(ToolHub.getInstance().skillCatalogOf(thinker)).contains("dep-extra"), "the skill it suggests may be pulled in");
    }

    // --- Transitive, cycles ---

    @Test
    void dependenciesAreTransitive() {
        DependencyThinker thinker = new DependencyThinker(List.of(NeedsChainTool.class), null);
        thinker.buildToolDefinitionBlocks();
        assertTrue(thinker.toolRegistry.hasTool("dep_chain"));
        assertTrue(thinker.toolRegistry.hasTool("dep_deep"), "what a dependency requires is held too");
    }

    @Test
    void twoCapabilitiesMayRequireEachOther() {
        SkillRegistry.register(skill("dep-loop", List.of(Dependency.required("dep_loop_tool"))));
        DependencyThinker thinker = new DependencyThinker(List.of(LoopTool.class), null);
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addTools(thinker.buildToolDefinitionBlocks());
        thinker.admitConfiguredSkills(conversation);
        assertTrue(thinker.toolRegistry.hasTool("dep_loop_tool"));
        assertEquals(List.of("dep-loop"), skillNames(conversation));
    }

    // --- A dependency grants nothing; unavailable capabilities ---

    @Test
    void aRefusedRequiredToolMakesTheDependentUnavailableAndTheModelIsToldWhy() throws Exception {
        ToolHub.getInstance().registerAdmission(null, HelperTool.class, Denying::new);
        DependencyThinker thinker = new DependencyThinker(List.of(), new ToolSelector(NeedsHelperTool.class));
        thinker.buildToolDefinitionBlocks();
        assertFalse(thinker.toolRegistry.hasTool("dep_helper"), "a dependency grants nothing a declaration would not");
        assertTrue(names(ToolHub.getInstance().catalogOf(thinker)).contains("dep_needs_helper"), "the dependent stays listed, so the model can ask");
        RequestToolsResult asked = ToolHub.getInstance().requestTools(thinker, List.of("dep_needs_helper"), thinker.toolRegistry);
        assertEquals(List.of(), asked.getAdmitted());
        String reason = asked.getRejected().get(0).getReason();
        assertTrue(reason.contains("'dep_helper'") && reason.contains("not for this user"), "the answer names the dependency and why: " + reason);
        ToolResultBlock called = CatalogCallTest.run(thinker, CatalogCallTest.call("dep_needs_helper", "id_1")).get("id_1");
        assertTrue(called.isError());
        assertTrue(called.resultJson().contains("dep_helper"), "a call by name is told the same: " + called.resultJson());
    }

    @Test
    void aPaletteToolWhoseRequiredToolIsMissingIsWithheldAndACallIsToldWhy() throws Exception {
        DependencyThinker thinker = new DependencyThinker(List.of(NeedsGhostTool.class), null);
        thinker.buildToolDefinitionBlocks();
        assertFalse(thinker.toolRegistry.hasTool("dep_needs_ghost"), "a tool that cannot work is not offered");
        assertTrue(thinker.unavailableReason("dep_needs_ghost").contains("'dep_ghost' is not available"), thinker.unavailableReason("dep_needs_ghost"));
        ToolResultBlock called = CatalogCallTest.run(thinker, CatalogCallTest.call("dep_needs_ghost", "id_1")).get("id_1");
        assertTrue(called.isError());
        assertTrue(called.resultJson().contains("dep_ghost"), "the model is told which dependency is missing: " + called.resultJson());
    }

    @Test
    void aRequiredToolAboveTheThinkersImpactCeilingMakesTheDependentUnavailable() {
        DependencyThinker thinker = new DependencyThinker(List.of(NeedsWriterTool.class), null, ToolImpact.READ_ONLY);
        thinker.buildToolDefinitionBlocks();
        assertFalse(thinker.toolRegistry.hasTool("dep_writer"), "a read-only thinker is not given a writer through a dependency");
        assertFalse(thinker.toolRegistry.hasTool("dep_needs_writer"));
        assertTrue(thinker.unavailableReason("dep_needs_writer").contains("'dep_writer' is refused"), thinker.unavailableReason("dep_needs_writer"));
    }

    @Test
    void anUnavailableDependencyMakesEveryCapabilityAboveItUnavailable() {
        ToolHub.getInstance().registerAdmission(null, DeepTool.class, Denying::new);
        DependencyThinker thinker = new DependencyThinker(List.of(NeedsChainTool.class), null);
        thinker.buildToolDefinitionBlocks();
        assertFalse(thinker.toolRegistry.hasTool("dep_needs_chain"));
        assertTrue(thinker.unavailableReason("dep_needs_chain").contains("'dep_chain' is not available"), thinker.unavailableReason("dep_needs_chain"));
    }

    @Test
    void aSkillWhoseRequiredToolIsRefusedIsNotAdmittedAndTheModelIsToldWhy() throws Exception {
        ToolHub.getInstance().registerAdmission(null, HelperTool.class, Denying::new);
        SkillRegistry.register(skill("dep-reader", List.of(Dependency.required("dep_helper"))));
        DependencyThinker thinker = new DependencyThinker(List.of(), null);
        thinker.defaultSkills = List.of("dep-reader");
        thinker.compatibleSkills = new SkillSelector("dep-reader");
        ConversationContext conversation = TestModels.conversation(TestModels.small());
        conversation.addTools(thinker.buildToolDefinitionBlocks());
        thinker.admitConfiguredSkills(conversation);
        assertEquals(List.of(), skillNames(conversation), "a default skill that cannot work is not loaded");
        RequestSkillResult asked = ToolHub.getInstance().requestSkills(thinker, List.of("dep-reader"), conversation);
        String reason = asked.getRejected().get(0).getReason();
        assertTrue(reason.contains("'dep_helper'") && reason.contains("not for this user"), reason);
    }

    // --- Declarations ---

    @Test
    void dependenciesAreInherited() {
        assertEquals(List.of(Dependency.required("dep_helper")), ClassToolProvider.of(InheritsHelperTool.class).dependencies());
    }

    @Test
    void aNameBothRequiredAndSuggestedIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> ClassToolProvider.of(ContradictoryTool.class));
    }

    @Test
    void aToolWithNoDescriptionIsRefused() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> ClassToolProvider.of(UndescribedTool.class));
        assertTrue(refused.getMessage().contains("@LLMDescription"), refused.getMessage());
    }

    @Test
    void anMcpToolListedWithNoDescriptionIsRefused() {
        MCPToolDescriptor listed = new MCPToolDescriptor();
        listed.setName("undescribed");
        assertThrows(IllegalArgumentException.class, () -> new MCPToolProvider(new MCPHandle("fs"), null, listed));
    }

    @Test
    void aToolDescriptionIsAPromptTheGuardrailsCheck() {
        java.util.function.Supplier<ai.redouble.nucleo.guardrails.Guardrail<Prompt>> cap = () -> new SizeCapGuardrail(ROOT, 5);
        Prompts.addBaselineGuardrail(cap);
        try {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> ClassToolProvider.of(HelperTool.class));
            assertTrue(refused.getMessage().contains("guardrail"), refused.getMessage());
            MCPToolDescriptor listed = new MCPToolDescriptor();
            listed.setName("long_described");
            listed.setDescription("A description longer than five characters");
            assertThrows(IllegalArgumentException.class, () -> new MCPToolProvider(new MCPHandle("fs"), null, listed),
                    "a server's description is guarded as the code's is");
        }
        finally {
            Prompts.removeBaselineGuardrail(cap);
        }
    }

    // ======================== Harness ========================

    private static Set<String> names(Collection<? extends Capability> capabilities) {
        Set<String> names = new LinkedHashSet<>();
        for (Capability capability : capabilities) {
            names.add(capability.name());
        }
        return names;
    }

    private static List<String> skillNames(ConversationContext conversation) {
        List<String> names = new ArrayList<>();
        for (Skill skill : conversation.getLoadedSkills()) {
            names.add(skill.name());
        }
        return names;
    }

    private static Skill skill(String name, List<Dependency> dependencies) {
        return new TextSkill(name, new TextPrompt(name + ":description", TextNode.valueOf("What " + name + " is for")),
                new TextPrompt(name + ":body", TextNode.valueOf("How to do " + name)), Map.of(), dependencies, new SkillMetadata());
    }

    /** A thinker class that declares the dependency tools, so the process knows them. */
    private abstract static class Elsewhere extends DependencyThinker {
        Elsewhere() {
            super(List.of(), null);
        }
    }

    private static class DependencyThinker extends AbstractThinker<VoidThinkerInput, VoidThinkerOutput> {
        private final List<Class<? extends Tool>> palette;
        private final ToolSelector catalog;
        List<String> defaultSkills;
        SkillSelector compatibleSkills;

        DependencyThinker(List<Class<? extends Tool>> palette, ToolSelector catalog) {
            this(palette, catalog, null);
        }

        DependencyThinker(List<Class<? extends Tool>> palette, ToolSelector catalog, ToolImpact ceiling) {
            super(ROOT, new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT), ceiling);
            this.palette = palette;
            this.catalog = catalog;
            for (Class<? extends Tool> toolClass : palette) {
                toolRegistry.register(toolClass);
            }
        }

        @Override
        public Depth getDepth() {
            return Depth.STANDARD;
        }

        @Override
        protected List<Class<? extends Tool>> declareDefaultTools() {
            return palette;
        }

        @Override
        protected ToolSelector declareCompatibleTools() {
            return catalog;
        }

        @Override
        protected List<String> declareDefaultSkills() {
            return defaultSkills;
        }

        @Override
        protected SkillSelector declareCompatibleSkills() {
            return compatibleSkills;
        }

        @Override
        protected void runThinkingLoop(ConversationContext conversation, JobContext<VoidThinkerOutput> context) {
        }

        @Override
        protected VoidThinkerOutput getResult() {
            return null;
        }
    }

    static class Denying extends AbstractAdmissionGuardrail {
        Denying(Identifiable parent) {
            super(parent);
        }

        @Override
        protected void checkAdmission() throws GuardrailException {
            throw new GuardrailException("not for this user");
        }
    }

    @ToolName("taken-name")
    @LLMDescription("A tool under a skill's name")
    public static class TakenNameTool extends FixtureTool {
        public TakenNameTool(Identifiable parent) {
            super(parent);
        }
    }

    /** The one body every fixture tool shares: it answers. */
    public abstract static class FixtureTool extends AbstractTool<CatalogCallTest.Input, CatalogCallTest.Output> {
        FixtureTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public JobRequirements getRequirements() {
            JobRequirements requirements = new JobRequirements();
            requirements.setRequiresTransaction(false);
            return requirements;
        }

        @Override
        public CatalogCallTest.Output execute(JobResources resources, JobContext<CatalogCallTest.Output> context) {
            return new CatalogCallTest.Output();
        }
    }

    @ToolName("dep_helper")
    @LLMDescription("A tool another tool requires")
    public static class HelperTool extends FixtureTool {
        public HelperTool(Identifiable parent) {
            super(parent);
        }
    }

    @ToolName("dep_hint")
    @LLMDescription("A tool another tool suggests")
    public static class HintTool extends FixtureTool {
        public HintTool(Identifiable parent) {
            super(parent);
        }
    }

    @ToolName("dep_deep")
    @LLMDescription("A tool at the end of a chain")
    public static class DeepTool extends FixtureTool {
        public DeepTool(Identifiable parent) {
            super(parent);
        }
    }

    @ToolName("dep_chain")
    @LLMDescription("A tool in the middle of a chain")
    @Requires("dep_deep")
    public static class ChainTool extends FixtureTool {
        public ChainTool(Identifiable parent) {
            super(parent);
        }
    }

    @ToolName("dep_needs_helper")
    @LLMDescription("A tool that requires dep_helper")
    @Requires("dep_helper")
    public static class NeedsHelperTool extends FixtureTool {
        public NeedsHelperTool(Identifiable parent) {
            super(parent);
        }
    }

    @ToolName("dep_suggests_hint")
    @LLMDescription("A tool that suggests dep_hint")
    @Suggests("dep_hint")
    public static class SuggestsHintTool extends FixtureTool {
        public SuggestsHintTool(Identifiable parent) {
            super(parent);
        }
    }

    @ToolName("dep_needs_chain")
    @LLMDescription("A tool at the start of a chain")
    @Requires("dep_chain")
    public static class NeedsChainTool extends FixtureTool {
        public NeedsChainTool(Identifiable parent) {
            super(parent);
        }
    }

    @ToolName("dep_needs_guide")
    @LLMDescription("A tool that requires a skill")
    @Requires("dep-guide")
    public static class NeedsGuideTool extends FixtureTool {
        public NeedsGuideTool(Identifiable parent) {
            super(parent);
        }
    }

    @ToolName("dep_loop_tool")
    @LLMDescription("A tool that requires the skill that requires it")
    @Requires("dep-loop")
    public static class LoopTool extends FixtureTool {
        public LoopTool(Identifiable parent) {
            super(parent);
        }
    }

    @ToolName("dep_writer")
    @LLMDescription("A tool that changes something")
    @Impact(ToolImpact.IRREVERSIBLE)
    public static class WriterTool extends FixtureTool {
        public WriterTool(Identifiable parent) {
            super(parent);
        }
    }

    @ToolName("dep_needs_writer")
    @LLMDescription("A tool that only reads and requires a writer")
    @Impact(ToolImpact.READ_ONLY)
    @Requires("dep_writer")
    public static class NeedsWriterTool extends FixtureTool {
        public NeedsWriterTool(Identifiable parent) {
            super(parent);
        }
    }

    @ToolName("dep_needs_ghost")
    @LLMDescription("A tool that requires a tool nobody has")
    @Requires("dep_ghost")
    public static class NeedsGhostTool extends FixtureTool {
        public NeedsGhostTool(Identifiable parent) {
            super(parent);
        }
    }

    @Requires("dep_helper")
    public abstract static class RequiresHelperBase extends FixtureTool {
        RequiresHelperBase(Identifiable parent) {
            super(parent);
        }
    }

    @ToolName("dep_inherits_helper")
    @LLMDescription("A tool whose parent class requires dep_helper")
    public static class InheritsHelperTool extends RequiresHelperBase {
        public InheritsHelperTool(Identifiable parent) {
            super(parent);
        }
    }

    @ToolName("dep_contradictory")
    @LLMDescription("A tool that requires and suggests one name")
    @Requires("dep_helper")
    @Suggests("dep_helper")
    public static class ContradictoryTool extends FixtureTool {
        public ContradictoryTool(Identifiable parent) {
            super(parent);
        }
    }

    @ToolName("dep_undescribed")
    public static class UndescribedTool extends FixtureTool {
        public UndescribedTool(Identifiable parent) {
            super(parent);
        }
    }
}
