/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.guardrails.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.prompt.*;
import ai.redouble.nucleo.prompt.skill.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.builtin.*;
import ai.redouble.nucleo.tools.registry.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A delegate holds at most its parent's tools. It starts with those its parent holds:
 * the tools it registered for itself that the parent gave up are dropped, and
 * {@code sub_thinker} is offered only where the parent held it and only at THOROUGH. Its
 * {@code request_tools}/{@code request_skill} doors are rebuilt from what the parent's
 * catalog hooks answered when it was built (the parent's door instances, being per-turn
 * snapshots, are never copied), and a delegate of a delegate still sees the original
 * catalog. From that catalog it is granted only what its parent would be granted and it is
 * granted itself: the hub judges its request as the parent, up the whole chain, and then
 * as the delegate, for tools and for skills, and a rule whose guardrail cannot be built
 * refuses. A parent closes its catalog to its delegates in {@code reconcileCatalog}.
 *
 * <p>A delegate is started at most one level of depth below its caller, so a chain of
 * delegates ends; a named thinker called as a tool keeps its caller's depth as
 * its ceiling, and a thinker may opt its own delegates out of the step down.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-09-18)
 */
class SubThinkerCatalogTest {
    private static final Skill BRIEF = skill("subcat.brief", "Be brief.");

    @BeforeAll
    static void startDispatcher() {
        JobDispatcher.getInstance().start();
    }

    @BeforeEach
    void freshHub() {
        ToolHub.getInstance().resetAll();
        SkillRegistry.register(BRIEF);
    }

    private static Skill skill(String name, String description) {
        SkillMetadata metadata = new SkillMetadata();
        metadata.setBundleId("subcat.bundle");
        metadata.setOrigin("test");
        return new TextSkill(name, new TextPrompt(name + ":description", TextNode.valueOf(description)),
                new TextPrompt(name + ":body", TextNode.valueOf("Body of " + name)), Map.of(), List.of(), metadata);
    }

    private static Identifiable root() {
        return Job.workflow("subthinker-catalog-test", "subthinker-catalog-test");
    }

    /** A parent with a palette (the clock), a tool catalog (the two calculators) and a skill catalog. */
    static class ParentThinker extends AbstractThinker<ThinkerInput, VoidThinkerOutput> {
        ParentThinker(Identifiable parent) {
            super(parent, new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT));
        }

        @Override
        protected List<Class<? extends Tool>> declareDefaultTools() {
            return List.of(CurrentTimeTool.class);
        }

        @Override
        protected ToolSelector declareCompatibleTools() {
            return new ToolSelector(DateCalculatorTool.class, DurationCalculatorTool.class);
        }

        @Override
        protected SkillSelector declareCompatibleSkills() {
            return new SkillSelector("subcat.brief");
        }

        @Override
        public Depth getDepth() {
            return Depth.STANDARD;
        }

        @Override
        protected void runThinkingLoop(ConversationContext conversation, JobContext<VoidThinkerOutput> context) {
        }

        @Override
        protected VoidThinkerOutput getResult() {
            return null;
        }
    }

    private static SubThinker delegateOf(AbstractThinker<?, ?> parent, Depth depth) {
        return delegateOf(parent, null, depth);
    }

    /** A delegate of the thinker, or of the given parent when there is no thinker. */
    private static SubThinker delegateOf(AbstractThinker<?, ?> thinker, Identifiable other, Depth depth) {
        SubThinker sub = new SubThinker(thinker != null ? thinker : other);
        SubThinkerInput input = new SubThinkerInput();
        input.setQuery("investigate");
        input.setDepth(depth);
        sub.setInput(input);
        return sub;
    }

    private static Set<String> catalogEnum(ToolRegistry registry, String doorName, String field) throws Exception {
        ToolProvider door = registry.getProviderByName(doorName);
        assertNotNull(door, doorName + " must be on the palette");
        JsonNode oneOf = NucleoJsonSerializer.readTree(door.schemaJson())
                .path("properties").path(field).path("items").path("oneOf");
        Set<String> offered = new LinkedHashSet<>();
        for (JsonNode entry : oneOf) {
            offered.add(entry.path("const").asText());
        }
        return offered;
    }

    @Test
    void theDelegatesDoorsOfferExactlyTheParentsCatalogs() throws Exception {
        ParentThinker parent = new ParentThinker(root());
        parent.reconcileToolRegistry();
        SubThinker sub = delegateOf(parent, Depth.STANDARD);
        assertFalse(sub.toolRegistry.hasTool(RequestToolsProvider.NAME),
                "the parent's door instance is a per-turn snapshot and must not arrive by copy");
        assertFalse(sub.toolRegistry.hasTool(RequestSkillProvider.NAME));
        assertSame(parent.toolRegistry.getProviderByName("get_current_time"),
                sub.toolRegistry.getProviderByName("get_current_time"),
                "the parent's palette arrives as the SAME provider instances, never a class re-wrap"
                        + " - a dynamically wired provider re-wrapped by class would lose its runtime state");

        sub.reconcileToolRegistry();
        assertEquals(Set.of("calculate_dates", "calculate_duration"),
                catalogEnum(sub.toolRegistry, RequestToolsProvider.NAME, RequestToolsProvider.TOOL_NAMES),
                "the delegate's request_tools offers the parent's catalog");
        assertEquals(Set.of("subcat.brief"),
                catalogEnum(sub.toolRegistry, RequestSkillProvider.NAME, RequestSkillProvider.SKILL_NAMES),
                "the delegate's request_skill offers the parent's skill catalog");
    }

    @Test
    void theHubAdmitsAParentCatalogToolIntoTheDelegatesRegistry() throws LLMReadableCheckedException {
        ParentThinker parent = new ParentThinker(root());
        SubThinker sub = delegateOf(parent, Depth.STANDARD);
        RequestToolsResult result = ToolHub.getInstance().requestTools(
                sub, List.of("calculate_dates", "web_fetch"), sub.toolRegistry);
        assertEquals(List.of("calculate_dates"), result.getAdmitted(),
                "admission looks the name up in the parent's catalog, never in the empty one of the SubThinker class");
        assertEquals("web_fetch", result.getRejected().get(0).getName());
        assertTrue(result.getRejected().get(0).getReason().contains("not found in compatible tools catalog"),
                "a name the parent could not reach, the delegate cannot reach either");
        assertTrue(sub.toolRegistry.hasTool("calculate_dates"));
    }

    @Test
    void aDelegateOfADelegateStillSeesTheOriginalCatalog() throws Exception {
        ParentThinker parent = new ParentThinker(root());
        SubThinker child = delegateOf(parent, Depth.THOROUGH);
        SubThinker grandchild = delegateOf(child, Depth.STANDARD);
        grandchild.reconcileToolRegistry();
        assertEquals(Set.of("calculate_dates", "calculate_duration"),
                catalogEnum(grandchild.toolRegistry, RequestToolsProvider.NAME, RequestToolsProvider.TOOL_NAMES),
                "the catalog chains: a delegate's delegate asks from the same catalog, undiminished and unwidened");
    }

    @Test
    void aDelegateMayDelegateOnlyAtThorough() {
        ParentThinker parent = new ParentThinker(root());
        SubThinker working = delegateOf(parent, Depth.STANDARD);
        working.reconcileToolRegistry();
        assertFalse(working.toolRegistry.hasTool("sub_thinker"),
                "a STANDARD delegate does its work directly - one level of delegation, never a chain");
        SubThinker delegating = delegateOf(parent, Depth.THOROUGH);
        delegating.reconcileToolRegistry();
        assertTrue(delegating.toolRegistry.hasTool("sub_thinker"),
                "at THOROUGH the delegate may itself delegate");
    }

    /** Refuses whatever it is asked to admit. */
    static class DenyingGuard extends AbstractAdmissionGuardrail {
        DenyingGuard(Identifiable parent) {
            super(parent);
        }

        @Override
        protected void checkAdmission() throws GuardrailException {
            throw new GuardrailException("not for this agent");
        }
    }

    @Test
    void aToolTheHubRefusesTheParentIsRefusedToItsDelegate() throws LLMReadableCheckedException {
        ToolHub.getInstance().registerAdmission(ParentThinker.class, "calculate_dates", DenyingGuard::new);
        ParentThinker parent = new ParentThinker(root());
        RequestToolsResult asked = ToolHub.getInstance().requestTools(parent, List.of("calculate_dates"), parent.toolRegistry);
        assertTrue(asked.getAdmitted().isEmpty(), "the control: the rule registered for the parent's class refuses the parent");
        SubThinker sub = delegateOf(parent, Depth.STANDARD);
        RequestToolsResult delegated = ToolHub.getInstance().requestTools(sub, List.of("calculate_dates"), sub.toolRegistry);
        assertTrue(delegated.getAdmitted().isEmpty(),
                "a tool reaches a delegate with the guardrails it has for the parent: what the parent is refused, its delegate is refused");
        assertFalse(sub.toolRegistry.hasTool("calculate_dates"));
    }

    /** Records the class each grant is judged for, and refuses the one it was told to. */
    static class AskerClassGuard extends AbstractAdmissionGuardrail {
        static final List<String> JUDGED_AS = new CopyOnWriteArrayList<>();
        static volatile String refused;

        AskerClassGuard(Identifiable parent) {
            super(parent);
        }

        @Override
        protected void checkAdmission() throws GuardrailException {
            JUDGED_AS.add(getAdmissionContext().callerClassName());
            if (getAdmissionContext().callerClassName().equals(refused)) {
                throw new GuardrailException("not for " + refused);
            }
        }
    }

    private static void judgeByAskerClass(String refusedClassName) {
        AskerClassGuard.JUDGED_AS.clear();
        AskerClassGuard.refused = refusedClassName;
        ToolHub.getInstance().registerAdmission(null, "calculate_*", AskerClassGuard::new);
    }

    /** A parent that gives up the clock and {@code sub_thinker} each turn, and keeps its catalog. */
    static class StrippedParent extends ParentThinker {
        StrippedParent(Identifiable parent) {
            super(parent);
        }

        @Override
        protected void reconcileToolRegistry() {
            super.reconcileToolRegistry();
            toolRegistry.unregister("get_current_time");
            toolRegistry.unregister("sub_thinker");
        }
    }

    /** A parent that closes its catalog where a thinker closes it: in {@code reconcileCatalog}. */
    static class ClosedCatalogParent extends ParentThinker {
        ClosedCatalogParent(Identifiable parent) {
            super(parent);
        }

        @Override
        protected Set<ToolProvider> reconcileCatalog(Set<ToolProvider> compatible) {
            return Set.of();
        }
    }

    private static Set<String> names(ToolRegistry registry) {
        Set<String> names = new TreeSet<>();
        for (ToolProvider provider : registry.getAllProviders()) {
            names.add(provider.name());
        }
        return names;
    }

    @Test
    void aDelegateStartsWithNoToolItsParentDoesNotHold() {
        StrippedParent parent = new StrippedParent(root());
        parent.reconcileToolRegistry();
        assertFalse(parent.toolRegistry.hasTool("get_current_time"), "the control: the parent gave the clock up");
        SubThinker sub = delegateOf(parent, Depth.STANDARD);
        assertFalse(sub.toolRegistry.hasTool("get_current_time"),
                "every thinker registers the clock for itself; a delegate whose parent gave it up does not keep it");
        assertTrue(names(parent.toolRegistry).containsAll(names(sub.toolRegistry)),
                "a delegate starts with at most its parent's tools: " + names(sub.toolRegistry) + " against " + names(parent.toolRegistry));
    }

    @Test
    void aDelegateOfAParentWithoutSubThinkerDoesNotDelegate() {
        StrippedParent parent = new StrippedParent(root());
        parent.reconcileToolRegistry();
        SubThinker sub = delegateOf(parent, Depth.THOROUGH);
        sub.reconcileToolRegistry();
        assertFalse(sub.toolRegistry.hasTool("sub_thinker"),
                "a delegate started by code from a thinker that holds no sub_thinker is not offered one, at any depth");
    }

    @Test
    void aDelegateWhoseParentIsNoThinkerHasNoCatalogToAskFrom() {
        SummarizationTool doer = new SummarizationTool(root());
        doer.setGrade(Grade.SMALL);
        SubThinker sub = delegateOf(null, doer, Depth.STANDARD);
        sub.reconcileToolRegistry();
        assertNull(sub.worksFor(), "a doer is no thinker to be judged as");
        assertFalse(sub.toolRegistry.hasTool(RequestToolsProvider.NAME), "with no parent catalog there is no request_tools");
        assertFalse(sub.toolRegistry.hasTool(RequestSkillProvider.NAME));
    }

    @Test
    void aGuardrailThatRefusesTheParentByItsClassRefusesItsDelegate() throws LLMReadableCheckedException {
        judgeByAskerClass(ParentThinker.class.getName());
        ParentThinker parent = new ParentThinker(root());
        SubThinker sub = delegateOf(parent, Depth.STANDARD);
        RequestToolsResult delegated = ToolHub.getInstance().requestTools(sub, List.of("calculate_dates"), sub.toolRegistry);
        assertTrue(delegated.getAdmitted().isEmpty(), "the delegate's request is judged as its parent, by the parent's class");
        assertEquals(List.of(ParentThinker.class.getName()), AskerClassGuard.JUDGED_AS,
                "refused as the parent, the request is never judged as the delegate");
    }

    @Test
    void aGuardrailThatGrantsTheParentAndRefusesSubAgentsRefusesItsDelegate() throws LLMReadableCheckedException {
        judgeByAskerClass(SubThinker.class.getName());
        ParentThinker parent = new ParentThinker(root());
        SubThinker sub = delegateOf(parent, Depth.STANDARD);
        RequestToolsResult delegated = ToolHub.getInstance().requestTools(sub, List.of("calculate_dates"), sub.toolRegistry);
        assertTrue(delegated.getAdmitted().isEmpty(), "granted as its parent, the delegate is still judged as itself");
        assertEquals(List.of(ParentThinker.class.getName(), SubThinker.class.getName()), AskerClassGuard.JUDGED_AS);
        assertEquals(List.of("calculate_dates"),
                ToolHub.getInstance().requestTools(parent, List.of("calculate_dates"), parent.toolRegistry).getAdmitted(),
                "the control: the same rule grants the parent");
    }

    @Test
    void aGrantToADelegateIsJudgedUpTheWholeChainAndLeavesTheParentsPaletteAlone() throws LLMReadableCheckedException {
        judgeByAskerClass(null);
        ParentThinker parent = new ParentThinker(root());
        SubThinker child = delegateOf(parent, Depth.THOROUGH);
        SubThinker grandchild = delegateOf(child, Depth.STANDARD);
        RequestToolsResult delegated = ToolHub.getInstance().requestTools(grandchild, List.of("calculate_dates"), grandchild.toolRegistry);
        assertEquals(List.of("calculate_dates"), delegated.getAdmitted());
        assertEquals(List.of(ParentThinker.class.getName(), SubThinker.class.getName(), SubThinker.class.getName()), AskerClassGuard.JUDGED_AS,
                "judged as the first thinker, then as each delegate down to the one that asked");
        assertFalse(parent.toolRegistry.hasTool("calculate_dates"), "judging a request as the parent grants the parent nothing");
        assertFalse(child.toolRegistry.hasTool("calculate_dates"));
    }

    @Test
    void aRuleForTheFirstThinkerReachesADelegateOfItsDelegate() throws LLMReadableCheckedException {
        ToolHub.getInstance().registerAdmission(ParentThinker.class, "calculate_dates", DenyingGuard::new);
        ParentThinker parent = new ParentThinker(root());
        SubThinker grandchild = delegateOf(delegateOf(parent, Depth.THOROUGH), Depth.STANDARD);
        assertTrue(ToolHub.getInstance().requestTools(grandchild, List.of("calculate_dates"), grandchild.toolRegistry).getAdmitted().isEmpty(),
                "what the first thinker is refused, no delegate down the chain is granted");
    }

    @Test
    void aToolTheParentHoldsNeedsNoGrantToTheParentAndARuleForSubAgentsGovernsWhatTheyAdd() throws LLMReadableCheckedException {
        AskerClassGuard.JUDGED_AS.clear();
        AskerClassGuard.refused = null;
        ToolHub.getInstance().registerAdmission(ParentThinker.class, "calculate_*", AskerClassGuard::new);
        ToolHub.getInstance().registerAdmission(SubThinker.class, "calculate_duration", DenyingGuard::new);
        ToolHub.getInstance().registerAdmission(SubThinker.class, "get_current_time", DenyingGuard::new);
        ParentThinker parent = new ParentThinker(root());
        SubThinker sub = delegateOf(parent, Depth.STANDARD);
        ToolHub.getInstance().requestTools(parent, List.of("calculate_dates", "calculate_duration"), parent.toolRegistry);
        assertEquals(2, AskerClassGuard.JUDGED_AS.size(), "the control: the parent was granted both after its delegate was built");
        RequestToolsResult delegated = ToolHub.getInstance().requestTools(sub, List.of("calculate_dates", "calculate_duration"), sub.toolRegistry);
        assertEquals(2, AskerClassGuard.JUDGED_AS.size(), "a tool the parent holds by now is not judged for the parent again");
        assertEquals(List.of("calculate_dates"), delegated.getAdmitted());
        assertEquals("calculate_duration", delegated.getRejected().get(0).getName(),
                "a rule registered for sub-agents governs what a delegate adds, also where its parent holds the tool");
        assertTrue(sub.toolRegistry.hasTool("get_current_time"), "and leaves alone what the delegate started with");
    }

    @Test
    void aParentClosesItsCatalogToItsDelegatesInReconcileCatalog() throws LLMReadableCheckedException {
        SubThinker closed = delegateOf(new ClosedCatalogParent(root()), Depth.STANDARD);
        assertTrue(ToolHub.getInstance().requestTools(closed, List.of("calculate_dates"), closed.toolRegistry).getAdmitted().isEmpty(),
                "a catalog closed in reconcileCatalog is closed to the delegate");
        StrippedParent stripping = new StrippedParent(root());
        stripping.reconcileToolRegistry();
        SubThinker open = delegateOf(stripping, Depth.STANDARD);
        assertEquals(List.of("calculate_dates"),
                ToolHub.getInstance().requestTools(open, List.of("calculate_dates"), open.toolRegistry).getAdmitted(),
                "a parent that only strips its palette each turn leaves its catalog open to its delegates");
    }

    @Test
    void aRuleWhoseGuardrailCannotBeBuiltRefusesTheGrant() throws LLMReadableCheckedException {
        ToolHub.getInstance().registerAdmission(ParentThinker.class, "calculate_dates", asker -> {
            throw new IllegalStateException("this rule's factory is broken");
        });
        ToolHub.getInstance().registerSkillAdmission(ParentThinker.class, "subcat.brief", asker -> {
            throw new IllegalStateException("this rule's factory is broken");
        });
        ParentThinker parent = new ParentThinker(root());
        SubThinker sub = delegateOf(parent, Depth.STANDARD);
        for (AbstractThinker<?, ?> asker : List.of(parent, sub)) {
            RequestToolsResult tools = ToolHub.getInstance().requestTools(asker, List.of("calculate_dates"), asker.toolRegistry);
            assertTrue(tools.getAdmitted().isEmpty(), "a rule that cannot be consulted refuses; it is never skipped");
            assertTrue(tools.getRejected().get(0).getReason().contains("internal error"), tools.getRejected().get(0).getReason());
            ConversationContext conversation = new ConversationContext();
            RequestSkillResult skills = ToolHub.getInstance().requestSkills(asker, List.of("subcat.brief"), conversation);
            assertTrue(skills.getAdmitted().isEmpty());
            assertTrue(skills.getRejected().get(0).getReason().contains("internal error"), skills.getRejected().get(0).getReason());
            assertTrue(conversation.getLoadedSkills().isEmpty());
        }
    }

    @Test
    void aSkillTheHubRefusesTheParentIsRefusedToItsDelegate() throws LLMReadableCheckedException {
        ToolHub.getInstance().registerSkillAdmission(ParentThinker.class, "subcat.brief", DenyingGuard::new);
        ParentThinker parent = new ParentThinker(root());
        SubThinker sub = delegateOf(parent, Depth.STANDARD);
        ConversationContext conversation = new ConversationContext();
        RequestSkillResult delegated = ToolHub.getInstance().requestSkills(sub, List.of("subcat.brief"), conversation);
        assertTrue(delegated.getAdmitted().isEmpty(), "a skill reaches a delegate under the rules it has for the parent");
        assertTrue(conversation.getLoadedSkills().isEmpty());
    }

    @Test
    void aSkillIsJudgedAsTheParentAndThenAsTheDelegate() throws LLMReadableCheckedException {
        AskerClassGuard.JUDGED_AS.clear();
        AskerClassGuard.refused = null;
        ToolHub.getInstance().registerSkillAdmission(null, "subcat.*", AskerClassGuard::new);
        SubThinker sub = delegateOf(new ParentThinker(root()), Depth.STANDARD);
        ConversationContext conversation = new ConversationContext();
        assertEquals(List.of("subcat.brief"), ToolHub.getInstance().requestSkills(sub, List.of("subcat.brief"), conversation).getAdmitted());
        assertEquals(List.of(ParentThinker.class.getName(), SubThinker.class.getName()), AskerClassGuard.JUDGED_AS);
    }

    /** One thinker's rule is run from its own thread and from those of its delegates, at once. */
    @Test
    void twoDelegatesOfOneParentAskAtTheSameTime() throws Exception {
        judgeByAskerClass(null);
        ParentThinker parent = new ParentThinker(root());
        List<SubThinker> delegates = List.of(delegateOf(parent, Depth.STANDARD), delegateOf(parent, Depth.STANDARD));
        CountDownLatch together = new CountDownLatch(1);
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            List<Future<RequestToolsResult>> asked = new ArrayList<>();
            for (SubThinker sub : delegates) {
                asked.add(threads.submit(() -> {
                    together.await();
                    return ToolHub.getInstance().requestTools(sub, List.of("calculate_dates"), sub.toolRegistry);
                }));
            }
            together.countDown();
            for (Future<RequestToolsResult> each : asked) {
                assertEquals(List.of("calculate_dates"), each.get().getAdmitted());
            }
        }
        assertEquals(4, AskerClassGuard.JUDGED_AS.size(), "each request was judged as the parent and as its own delegate: " + AskerClassGuard.JUDGED_AS);
        assertFalse(parent.toolRegistry.hasTool("calculate_dates"));
    }

    /** A parent whose author asked for sub-agents at its own depth. */
    static class SameDepthParent extends ParentThinker {
        SameDepthParent(Identifiable parent) {
            super(parent);
        }

        @Override
        protected boolean subAgentsWorkOneLevelBelow() {
            return false;
        }
    }

    @Test
    void aSubAgentWorksAtMostOneLevelBelowItsCaller() {
        ParentThinker parent = new ParentThinker(root());
        SubThinker sub = delegateOf(parent, Depth.THOROUGH);
        assertEquals(Depth.STANDARD, parent.depthCeilingFor(sub, Depth.THOROUGH),
                "a THOROUGH caller's sub-agent works at STANDARD at most, where it cannot delegate: the chain ends");
        assertEquals(Depth.THOROUGH, parent.depthCeilingFor(sub, Depth.ULTRA_THOROUGH),
                "an ULTRA_THOROUGH caller gets one more level");
    }

    /** A chat: a thinker that runs with no input and holds its depth itself. */
    static class Chat extends ChatThinker<ChatAnswer> {
        Chat(Identifiable parent, Depth depth) {
            super(parent, new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT), ChatAnswer.class);
            setDepth(depth);
        }

        @Override
        protected List<Class<? extends Tool>> declareDefaultTools() {
            return List.of(CurrentTimeTool.class);
        }
    }

    /**
     * The ceiling is applied from the caller's own depth, so a chat, which has no input to
     * carry one, holds its sub-agents to it like any other caller: a STANDARD chat's
     * sub-agent asked to work at ULTRA_THOROUGH works at STANDARD, and a THOROUGH chat's at
     * STANDARD too, one level below.
     */
    @Test
    void aChatsSubAgentIsHeldToTheChatsDepth() {
        Chat standard = new Chat(root(), Depth.STANDARD);
        assertNull(standard.getInput(), "a chat runs with no input");
        SubThinker asked = delegateOf(standard, Depth.ULTRA_THOROUGH);
        standard.applyDepthCeiling(asked, asked.getInput());
        assertEquals(Depth.STANDARD, asked.getInput().getDepth(), "a STANDARD chat's sub-agent never works deeper than the chat");
        Chat thorough = new Chat(root(), Depth.THOROUGH);
        SubThinker deeper = delegateOf(thorough, Depth.ULTRA_THOROUGH);
        thorough.applyDepthCeiling(deeper, deeper.getInput());
        assertEquals(Depth.STANDARD, deeper.getInput().getDepth(), "a THOROUGH chat's sub-agent works one level below it");
        Chat deepest = new Chat(root(), Depth.ULTRA_THOROUGH);
        SubThinker below = delegateOf(deepest, Depth.ULTRA_THOROUGH);
        deepest.applyDepthCeiling(below, below.getInput());
        assertEquals(Depth.THOROUGH, below.getInput().getDepth(), "an ULTRA_THOROUGH chat's sub-agent gets one level more");
    }

    @Test
    void theStepDownStopsAtStandard() {
        ParentThinker parent = new ParentThinker(root());
        SubThinker sub = delegateOf(parent, Depth.STANDARD);
        assertEquals(Depth.STANDARD, parent.depthCeilingFor(sub, Depth.STANDARD),
                "a STANDARD sub-agent already cannot delegate, so a STANDARD caller's sub-agents keep its depth");
        assertEquals(Depth.QUICK, parent.depthCeilingFor(sub, Depth.QUICK),
                "the stop at STANDARD never raises a sub-agent above its caller");
    }

    @Test
    void aSubAgentOfASubAgentStepsDownAgain() {
        ParentThinker parent = new ParentThinker(root());
        SubThinker child = delegateOf(parent, Depth.THOROUGH);
        SubThinker grandchild = delegateOf(child, Depth.THOROUGH);
        assertEquals(Depth.STANDARD, child.depthCeilingFor(grandchild, Depth.THOROUGH),
                "a sub-agent keeps the rule for its own sub-agents, so no chain holds its depth");
    }

    @Test
    void aNamedThinkerCalledAsAToolIsCappedAtItsCallersDepth() {
        ParentThinker parent = new ParentThinker(root());
        assertEquals(Depth.THOROUGH, parent.depthCeilingFor(new ParentThinker(parent), Depth.THOROUGH),
                "the step down is the sub-agent's alone");
    }

    @Test
    void aThinkerMayKeepItsSubAgentsAtItsOwnDepthAndTheirsStillStepDown() {
        SameDepthParent parent = new SameDepthParent(root());
        SubThinker child = delegateOf(parent, Depth.THOROUGH);
        assertEquals(Depth.THOROUGH, parent.depthCeilingFor(child, Depth.THOROUGH),
                "the author's choice: sub-agents capped at the caller's own depth");
        SubThinker grandchild = delegateOf(child, Depth.THOROUGH);
        assertEquals(Depth.STANDARD, child.depthCeilingFor(grandchild, Depth.THOROUGH),
                "the choice is the thinker's own and is not inherited by the sub-agents it starts");
    }
}
