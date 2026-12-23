/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.prompt.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.registry.*;

import java.util.*;

/**
 * Dynamic sub-agent that any thinker can spawn at runtime.
 *
 * <p>Inherits all tools from the parent thinker automatically. The parent provides
 * a natural language objective (which can reference artifacts), and the sub-agent
 * runs an independent thinking loop with its own conversation context.
 *
 * <p><b>Constraints travel with the capabilities.</b> The submission door seals the
 * spawning orchestrator's {@code ScopeGuard} onto this delegate at dispatch, and that
 * guard carries both the flow's identity axes and its read-only binding. A sub-agent
 * of a ticket-bound flow is bound to the same ticket; a sub-agent of a read-only flow
 * is read-only itself. Nothing here arranges it: inheritance is a property of the one
 * door every submission crosses.
 *
 * <p>A delegate declares no guardrails, its caller's included: those are written for the
 * caller's own input and answer, which a delegate's are not. What holds a delegate is the
 * scope and the ceiling it inherits and the guardrails of each tool it calls.
 *
 * <p>Typed artifacts produced by tool calls flow back to the parent through the
 * standard artifact registry pipeline - no data corruption, no parsing from prose.
 *
 * <p><b>Preventing convergence:</b> when the parent spawns multiple sub-agents
 * over the same corpus, it should populate {@link SubThinkerInput#getExclusions()}
 * on each call with topics the other sub-agents are already covering. The
 * exclusions are appended to the objective so each sub-agent steers toward
 * different retrieval queries instead of converging on the same top-ranked results.
 *
 * <p>Recursion control: a sub-agent is started at most one level of depth below its
 * caller, the step stopping at STANDARD
 * ({@link AbstractThinker#subAgentsWorkOneLevelBelow()}), and the delegate's
 * {@link #delegationThreshold()} is THOROUGH. A THOROUGH thinker's sub-agents therefore
 * work at STANDARD at most and do their work directly; only an ULTRA_THOROUGH thinker's
 * may delegate once more. Every chain of sub-agents ends, whatever depth the model asks
 * for. The sub-agent's own depth (passed by the parent on the tool call) controls how
 * hard <em>it</em> works, not whether it may run.
 *
 * <p><b>A delegate holds at most its parent's tools.</b> It starts with those its parent
 * holds when it is built: the tools every thinker registers for itself (the clock, the
 * artifact tools, the system-wide tools) are dropped where the parent gave them up, and
 * {@code sub_thinker} is offered only when the parent held it. It adds from the catalog only
 * what its parent would be granted at that moment and it is granted itself
 * ({@link ToolHub}). Three things are outside this: a named thinker in the parent's palette
 * is its own agent with its own palette, a tool that is handed its caller's registry and
 * writes to it is the application's own code, and a tool the parent removes after the
 * delegate was built stays with the running delegate.
 *
 * <p><b>The catalog travels with the tools.</b> At construction the delegate asks the
 * parent's {@link #reconcileCatalog} and {@link #reconcileSkillCatalog} hooks for its
 * {@code request_tools} and {@code request_skill} catalogs, and its own hooks answer with
 * what they returned, so its doors offer the parent's catalog. Unless the parent's hook
 * built a set of its own, that is the hub's set for the parent's class, which a later
 * registration widens for the delegate as for the parent. A thinker closes its catalog to
 * its delegates in {@code reconcileCatalog}; stripping its palette each turn in
 * {@link #reconcileToolRegistry} leaves the catalog open to them. The parent's door
 * instances themselves are not copied - they are per-turn catalog snapshots the delegate's
 * own reconcile rebuilds.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-03-29)
 */
@ToolName(SubThinker.NAME)
@LLMDescription("Spawn a focused sub-agent to investigate a specific aspect of the problem. " +
        "Use for decomposition by aspect (different angles on one subject), never to apply " +
        "the same operation to every iterand of a list - that belongs to the fan-out tools " +
        "when available (see the 'delegation' skill). " +
        "Provide a clear objective in the query field, and set depth to tell the sub-agent " +
        "how hard to work (QUICK for a fast lookup, STANDARD for normal effort, " +
        "THOROUGH if it should itself delegate further). " +
        "A sub-agent works at most one level below your own depth, and at STANDARD when you work at STANDARD: " +
        "a deeper request is lowered to that. " +
        "The sub-agent has access to all your tools and works independently, " +
        "returning findings with preserved artifacts. " +
        "When spawning multiple sub-agents over the same data, use the exclusions field " +
        "to list topics or angles that other sub-agents are already covering - " +
        "this prevents them from converging on the same findings.")
@Impact(ToolImpact.IRREVERSIBLE)
public class SubThinker extends SingleObjectiveThinker<SubThinkerInput, SubThinkerOutput> {
    /** The name the model calls this tool by. */
    static final String NAME = "sub_thinker";
    private final String parentDisplayName;
    /** The thinker that started this delegate; null when its parent is no thinker. */
    private final AbstractThinker<?, ?> caller;
    /** Whether the thinker that started this delegate held {@code sub_thinker} when it did. */
    private final boolean callerDelegates;
    /**
     * What the parent's {@link #reconcileCatalog} hook answered when this delegate was
     * built; what this delegate's request_tools offers. It is the hub's own set for the
     * parent's class, which a later registration widens, unless the parent's hook built a
     * set of its own.
     */
    private final Set<ToolProvider> parentCatalog;
    /** What the parent's {@link #reconcileSkillCatalog} hook answered when this delegate was built, as {@link #parentCatalog}. */
    private final Set<ai.redouble.nucleo.prompt.skill.Skill> parentSkillCatalog;

    /** The spawning seat's grade; a sub-agent has no seat of its own to declare one from. */
    private static Grade inheritedGrade(Identifiable parent) {
        if (parent instanceof ModelDependent parentSeat && parentSeat.getGrade() != null) {
            return parentSeat.getGrade();
        }
        throw new IllegalArgumentException("SubThinker needs a spawning seat with a grade to inherit; parent "
                + (parent != null ? parent.getClass().getSimpleName() : "null") + " declares none");
    }

    public SubThinker(Identifiable parent) {
        // A delegate works at its parent's grade: the aspect it investigates is a slice of
        // the parent's problem, and the parent chose its rung for that problem (the parent
        // may still raise or lower it after construction). Its answer size is its OWN:
        // SubThinkerOutput is a findings POJO with a list of results, the typical structured
        // thinker answer, and the parent's rung was sized to the PARENT's answer - an
        // EXTENDED report writer must not book EXTENDED on every delegate turn.
        super(parent, new ThinkerDeclaration(inheritedGrade(parent), OutputSize.STANDARD));
        this.parentDisplayName = JobSnapshot.extractDisplayName(parent instanceof Job<?> j ? j.getClass() : null);
        this.setAnswerHandler(new PojoResponseHandler<>(SubThinkerOutput.class));
        if (parent instanceof Thinker<?, ?> parentThinker) {
            // Inherit the parent's provider INSTANCES, not their classes. A
            // provider can capture run-time wiring the bare class cannot
            // reconstruct - an McpLoaderProvider's private MCP registry, a
            // TableLoaderProvider's query id, an ActionGatedMcpProvider's gate,
            // or an MCP-backed provider's dynamic tool name. Re-registering by
            // class (ClassToolProvider.of(...)) drops all of it, so the
            // sub-agent inherits a tool that throws the moment it runs. A
            // provider is an immutable descriptor plus a factory whose create()
            // binds each tool instance to ITS caller, so sharing the descriptor
            // shares no live state. Copying the instances makes "the sub-agent
            // has access to all your tools" actually hold.
            for (ToolProvider provider : parentThinker.getProviders()) {
                if (RequestToolsProvider.NAME.equals(provider.name()) || RequestSkillProvider.NAME.equals(provider.name())) {
                    // per-turn catalog snapshots, rebuilt by this delegate's own reconcile
                    continue;
                }
                if (provider instanceof SubThinkerProvider) {
                    // the parent's sub_thinker answers the PARENT's ceiling; this delegate
                    // registered its own, which answers the ceiling sealed onto it
                    continue;
                }
                addTool(provider);
            }
        }
        if (parent instanceof AbstractThinker<?, ?> parentThinker) {
            this.caller = parentThinker;
            this.callerDelegates = parentThinker.toolRegistry.hasTool(NAME);
            this.parentCatalog = parentThinker.reconcileCatalog(ToolHub.getInstance().resolveCompatibleTools(parentThinker));
            this.parentSkillCatalog = parentThinker.reconcileSkillCatalog(ToolHub.getInstance().resolveCompatibleSkills(parentThinker));
            // At most the caller's tools: every thinker registers the clock, the artifact
            // tools and the system-wide tools for itself, and a caller may have removed any
            // of them. What the caller does not hold now, this delegate does not start with
            for (ToolProvider provider : List.copyOf(toolRegistry.getAllProviders())) {
                if (!parentThinker.toolRegistry.hasTool(provider.name())) {
                    toolRegistry.unregister(provider.name());
                }
            }
        }
        else {
            this.caller = null;
            this.callerDelegates = false;
            this.parentCatalog = Set.of();
            this.parentSkillCatalog = Set.of();
        }
    }

    @Override
    AbstractThinker<?, ?> worksFor() {
        return caller;
    }

    /**
     * As every thinker's, and then without {@code sub_thinker} when the thinker that
     * started this delegate did not hold it: a delegate started by code, from a thinker
     * whose palette has no {@code sub_thinker}, does not delegate either.
     */
    @Override
    protected void reconcileToolRegistry() {
        super.reconcileToolRegistry();
        if (caller != null && !callerDelegates) {
            toolRegistry.unregister(NAME);
        }
    }

    /**
     * The parent's tool catalog, as the parent's own hook answered it when this delegate
     * was built. The hub resolves a catalog per thinker CLASS, which for SubThinker would
     * freeze the first parent's catalog process-wide; answering with the parent's keeps
     * each delegate's catalog its own parent's.
     */
    @Override
    protected Set<ToolProvider> reconcileCatalog(Set<ToolProvider> compatible) {
        return parentCatalog;
    }

    /** The parent's skill catalog, as its hook answered it when this delegate was built, for the same reason as {@link #reconcileCatalog}. */
    @Override
    protected Set<ai.redouble.nucleo.prompt.skill.Skill> reconcileSkillCatalog(Set<ai.redouble.nucleo.prompt.skill.Skill> compatible) {
        return parentSkillCatalog;
    }

    @Override
    public String getDisplayName() {
        return parentDisplayName != null ? "Sub-Agent of " + parentDisplayName : "Sub-Agent";
    }

    @Override
    protected List<Class<? extends Tool>> declareDefaultTools() {
        return List.of();
    }

    /**
     * Stricter than the default: a sub-agent may only spawn further sub-agents when
     * its own depth is THOROUGH or above. A SubThinker dispatched at QUICK/STANDARD does
     * its work directly, and since a sub-agent is started one level below its caller,
     * each further level of delegation needs a caller one level deeper.
     */
    @Override
    protected Depth delegationThreshold() {
        return Depth.THOROUGH;
    }

    @StaticPrompt
    @Override
    protected String getSystemPromptText() {
        return """
            You are a sub-agent investigating a specific aspect of a larger research effort.
            Focus on the query provided in the input.

            If the input contains an 'exclusions' list, those topics are being investigated
            by other sub-agents. Do NOT cover them; focus exclusively on aspects not in that
            list, and pick retrieval queries that steer away from their expected results.
            """;
    }
}
