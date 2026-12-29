/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.prompt.skill.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.registry.*;
import org.slf4j.*;

import java.util.*;

/**
 * Resolves, for one thinker and one turn, the dependencies of every capability it is offered:
 * the tools of its palette and of its catalog, its default skills and the skills of its skill
 * catalog. The rules:
 *
 * <ul>
 *   <li>A dependency resolves by name to the tool or the skill that holds it. A tool is looked
 *       for in the thinker's palette, its catalog, then among every tool the process has seen;
 *       a skill in the {@link SkillRegistry}</li>
 *   <li>A dependency that resolves is admitted as if the thinker had declared it itself: the
 *       admission rules and guardrails of {@link ToolHub}, judged as the thinker a sub-agent
 *       works for too, and for a tool the thinker's impact ceiling. It grants nothing a
 *       declaration would not</li>
 *   <li>A capability whose required dependency is refused, is missing, or is itself not
 *       available is not available, with the reason its model is told. An offered capability
 *       that is available makes its dependencies offered in turn: a required one is held from
 *       the start, a suggested one joins the catalog. A suggested dependency that is refused or
 *       missing is left out</li>
 * </ul>
 *
 * Each dependency name is resolved and judged once per turn, so two capabilities that depend
 * on each other resolve like any other pair.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-28)
 */
final class DependencyResolver {
    private static final Logger log = LoggerFactory.getLogger(DependencyResolver.class);

    private final AbstractThinker<?, ?> thinker;
    private final ToolHub hub;
    private final Map<String, ToolProvider> palette = new LinkedHashMap<>();
    private final Map<String, ToolProvider> catalog = new LinkedHashMap<>();
    /** Every capability offered or reached, by name. */
    private final Map<String, Capability> reached = new LinkedHashMap<>();
    /** What each dependency name came to. */
    private final Map<String, Verdict> verdicts = new HashMap<>();

    /**
     * What one dependency name came to: the capability, admitted for this thinker, or the
     * reason it cannot be had, in words the model reads after the dependency's name.
     */
    private record Verdict(Capability capability, String refusal) {
    }

    private DependencyResolver(AbstractThinker<?, ?> thinker, ToolHub hub) {
        this.thinker = thinker;
        this.hub = hub;
    }

    /**
     * The resolution for this turn.
     *
     * @param thinker          the thinker whose capabilities are resolved
     * @param hub              the hub that knows the tools of the process and judges admission
     * @param paletteTools     the tools the thinker holds now
     * @param catalogTools     the tools of its catalog before any dependency is added
     * @param defaultSkills    the skills it declared to start with
     * @param catalogSkills    the skills of its skill catalog before any dependency is added
     */
    static CapabilityResolution resolve(AbstractThinker<?, ?> thinker, ToolHub hub, Collection<ToolProvider> paletteTools,
                                        Collection<ToolProvider> catalogTools, Collection<Skill> defaultSkills,
                                        Collection<Skill> catalogSkills) {
        return new DependencyResolver(thinker, hub).run(paletteTools, catalogTools, defaultSkills, catalogSkills);
    }

    private CapabilityResolution run(Collection<ToolProvider> paletteTools, Collection<ToolProvider> catalogTools,
                                     Collection<Skill> defaultSkills, Collection<Skill> catalogSkills) {
        List<Capability> offered = new ArrayList<>();
        for (ToolProvider provider : paletteTools) {
            palette.put(provider.name(), provider);
            offered.add(provider);
        }
        if (catalogTools != null) {
            for (ToolProvider provider : catalogTools) {
                catalog.put(provider.name(), provider);
                offered.add(provider);
            }
        }
        offered.addAll(defaultSkills);
        if (catalogSkills != null) {
            offered.addAll(catalogSkills);
        }
        // Walk every dependency of every capability reached, so each name has its verdict
        Deque<Capability> work = new ArrayDeque<>();
        for (Capability capability : offered) {
            if (reached.putIfAbsent(capability.name(), capability) == null) {
                work.add(capability);
            }
        }
        while (!work.isEmpty()) {
            Capability capability = work.poll();
            for (Dependency dependency : capability.dependencies()) {
                Capability found = verdictOf(dependency.name()).capability();
                if (found != null && reached.putIfAbsent(found.name(), found) == null) {
                    work.add(found);
                }
            }
        }
        Map<String, String> unavailable = unavailable();
        // From the offered capabilities that are available, follow each dependency that is
        // available too: one reached through a requirement is held from the start, one reached
        // only through suggestions joins the catalog
        Set<String> offeredNames = new HashSet<>();
        for (Capability capability : offered) {
            offeredNames.add(capability.name());
        }
        Set<String> required = new LinkedHashSet<>();
        Set<String> suggested = new LinkedHashSet<>();
        Set<String> visited = new HashSet<>();
        Deque<Capability> reachable = new ArrayDeque<>();
        for (Capability capability : offered) {
            if (!unavailable.containsKey(capability.name()) && visited.add(capability.name())) {
                reachable.add(capability);
            }
        }
        while (!reachable.isEmpty()) {
            Capability capability = reachable.poll();
            for (Dependency dependency : capability.dependencies()) {
                Capability found = verdicts.get(dependency.name()).capability();
                if (found == null || unavailable.containsKey(found.name())) {
                    continue;
                }
                if (dependency.strength() == Dependency.Strength.REQUIRED) {
                    required.add(found.name());
                }
                else {
                    suggested.add(found.name());
                }
                if (visited.add(found.name())) {
                    reachable.add(found);
                }
            }
        }
        suggested.removeAll(required);
        List<ToolProvider> requiredTools = new ArrayList<>();
        List<Skill> requiredSkills = new ArrayList<>();
        for (String name : required) {
            Capability capability = reached.get(name);
            if (capability instanceof ToolProvider provider && !palette.containsKey(name)) {
                requiredTools.add(provider);
            }
            else if (capability instanceof Skill skill) {
                requiredSkills.add(skill);
            }
        }
        Set<ToolProvider> suggestedTools = new LinkedHashSet<>();
        Set<Skill> suggestedSkills = new LinkedHashSet<>();
        for (String name : suggested) {
            if (offeredNames.contains(name)) {
                continue;
            }
            Capability capability = reached.get(name);
            if (capability instanceof ToolProvider provider) {
                suggestedTools.add(provider);
            }
            else if (capability instanceof Skill skill) {
                suggestedSkills.add(skill);
            }
        }
        return new CapabilityResolution(requiredTools, requiredSkills, suggestedTools, suggestedSkills, unavailable);
    }

    /**
     * The capabilities that are not available, each with the reason the model is told: a
     * required dependency refused or missing, then, until nothing changes, a required
     * dependency that is itself not available.
     */
    private Map<String, String> unavailable() {
        Map<String, String> unavailable = new LinkedHashMap<>();
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Capability capability : reached.values()) {
                if (unavailable.containsKey(capability.name())) {
                    continue;
                }
                for (Dependency dependency : capability.dependencies()) {
                    if (dependency.strength() != Dependency.Strength.REQUIRED) {
                        continue;
                    }
                    String reason = whyNotAvailable(dependency.name(), unavailable);
                    if (reason != null) {
                        unavailable.put(capability.name(), reason);
                        log.info("{}: {} is not available: {}", thinker.getClass().getSimpleName(), capability.name(), reason);
                        changed = true;
                        break;
                    }
                }
            }
        }
        return unavailable;
    }

    /** Why a required dependency cannot be had, in words the model reads, or null when it can. */
    private String whyNotAvailable(String name, Map<String, String> unavailable) {
        Verdict verdict = verdicts.get(name);
        if (verdict.refusal() != null) {
            return "its required dependency '" + name + "' " + verdict.refusal();
        }
        String nested = unavailable.get(name);
        if (nested != null) {
            return "its required dependency '" + name + "' is not available: " + nested;
        }
        return null;
    }

    /**
     * What a dependency name comes to, judged once: the capability, admitted for this
     * thinker, or the reason it cannot be had.
     */
    private Verdict verdictOf(String name) {
        Verdict verdict = verdicts.get(name);
        if (verdict == null) {
            verdict = judge(name);
            verdicts.put(name, verdict);
        }
        return verdict;
    }

    private Verdict judge(String name) {
        ToolProvider tool = toolNamed(name);
        Skill skill = SkillRegistry.lookup(name);
        if (tool != null && skill != null) {
            throw new IllegalStateException("'" + name + "' names both a tool and a skill, which share one name space");
        }
        if (tool == null && skill == null) {
            return new Verdict(null, "is not available");
        }
        String refusal = tool != null ? toolRefusal(tool) : hub.refusalOf(thinker, skill);
        if (refusal != null) {
            return new Verdict(null, "is refused: " + refusal);
        }
        return new Verdict(tool != null ? tool : skill, null);
    }

    /** Why the thinker may not have the tool: its admission, then its impact ceiling. */
    private String toolRefusal(ToolProvider tool) {
        if (palette.containsKey(tool.name())) {
            return null;
        }
        String refusal = hub.refusalOf(thinker, tool);
        if (refusal != null) {
            return refusal;
        }
        ToolImpact ceiling = thinker.getImpactCeiling();
        if (ImpactPalette.binds(ceiling) && !ImpactPalette.admits(ceiling, tool)) {
            return "its impact is above what this agent may use";
        }
        return null;
    }

    private ToolProvider toolNamed(String name) {
        ToolProvider provider = palette.get(name);
        if (provider != null) {
            return provider;
        }
        provider = catalog.get(name);
        if (provider != null) {
            return provider;
        }
        return hub.findKnownTool(name);
    }
}
