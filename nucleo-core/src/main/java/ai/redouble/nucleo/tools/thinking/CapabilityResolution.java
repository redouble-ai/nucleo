/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.prompt.skill.*;
import ai.redouble.nucleo.tools.registry.*;

import java.util.*;

/**
 * What the dependencies of a thinker's capabilities came to for one turn
 * ({@link DependencyResolver}): the required tools and skills to hold from the start, the
 * suggested ones to add to what the model may pull in, and the capabilities that are not
 * available because a dependency they require is refused or missing, each with the reason
 * its model is told.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-28)
 */
final class CapabilityResolution {
    /** The resolution of a thinker whose dependencies were not resolved yet: nothing added, nothing withheld. */
    static final CapabilityResolution NONE = new CapabilityResolution(List.of(), List.of(), Set.of(), Set.of(), Map.of());

    private final List<ToolProvider> requiredTools;
    private final List<Skill> requiredSkills;
    private final Set<ToolProvider> suggestedTools;
    private final Set<Skill> suggestedSkills;
    private final Map<String, String> unavailable;

    CapabilityResolution(List<ToolProvider> requiredTools, List<Skill> requiredSkills, Set<ToolProvider> suggestedTools,
                         Set<Skill> suggestedSkills, Map<String, String> unavailable) {
        this.requiredTools = List.copyOf(requiredTools);
        this.requiredSkills = List.copyOf(requiredSkills);
        this.suggestedTools = Collections.unmodifiableSet(new LinkedHashSet<>(suggestedTools));
        this.suggestedSkills = Collections.unmodifiableSet(new LinkedHashSet<>(suggestedSkills));
        this.unavailable = Collections.unmodifiableMap(new LinkedHashMap<>(unavailable));
    }

    /** The tools some offered capability requires, admitted: the thinker holds them from the start. */
    List<ToolProvider> requiredTools() {
        return requiredTools;
    }

    /** The skills some offered capability requires, admitted: the conversation holds them from the start. */
    List<Skill> requiredSkills() {
        return requiredSkills;
    }

    /** The tools some offered capability suggests, admitted: added to the catalog. */
    Set<ToolProvider> suggestedTools() {
        return suggestedTools;
    }

    /** The skills some offered capability suggests, admitted: added to the skill catalog. */
    Set<Skill> suggestedSkills() {
        return suggestedSkills;
    }

    /**
     * Why a capability is not available, as its model is told, or null when nothing withholds
     * it: it names the required dependency that is refused or missing, and why.
     */
    String unavailableReason(String capabilityName) {
        return unavailable.get(capabilityName);
    }

    /** The names of the capabilities withheld, with the reason of each. */
    Map<String, String> unavailable() {
        return unavailable;
    }
}
