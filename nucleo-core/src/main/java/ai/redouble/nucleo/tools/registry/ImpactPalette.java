/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.registry;

import ai.redouble.nucleo.guardrails.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.thinking.*;
import org.slf4j.*;
import java.util.*;

/**
 * The rules behind {@link AbstractThinker#getImpactCeiling()}: the sweep that removes the
 * tools above a ceiling from a registry, and the admission assertion that backs it. They
 * apply to a thinker bound at construction and to one that inherited the binding from the
 * flow that submitted it - the palette does not care where the binding came from.
 *
 * <p>The two are not redundant. {@link #sweep} decides what the model is offered;
 * {@link #require} decides what it is allowed to run. Only the second is a
 * guarantee, because the registry is rebuilt every turn and can be widened after the
 * definitions were built - by {@code request_tools}, by {@code ToolHub} system-wide tools,
 * or by a direct {@code addTool}. Both are called from {@code AbstractThinker}'s own call
 * path rather than from an overridable hook, so no subclass can drop either by failing to
 * chain {@code super}.
 *
 * <p>A tool that declared no impact is held to be {@link ToolImpact#IRREVERSIBLE} here: a
 * tool nobody vouched for is not one a bound thinker should run.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-08-06)
 */
public final class ImpactPalette {
    private static final Logger log = LoggerFactory.getLogger(ImpactPalette.class);

    private ImpactPalette() {
    }

    /**
     * Whether a ceiling withholds anything. No ceiling binds nothing, and neither does a
     * ceiling of {@link ToolImpact#IRREVERSIBLE}, which every tool is within.
     */
    public static boolean binds(ToolImpact ceiling) {
        return ceiling != null && ceiling != ToolImpact.IRREVERSIBLE;
    }

    /**
     * Whether a thinker held to the ceiling may be offered and may call the tool. A tool that
     * declared no impact is admitted only where nothing is withheld.
     */
    public static boolean admits(ToolImpact ceiling, ToolProvider provider) {
        if (!binds(ceiling)) {
            return true;
        }
        ToolImpact impact = provider.impact();
        return impact != null && impact.within(ceiling);
    }

    /**
     * Removes every provider above the ceiling from the registry, naming each removal.
     *
     * <p>Idempotent, as the reconcile-hook contract requires: it derives the registry
     * contents from the providers present, so running it twice on the same state produces
     * the same result.
     *
     * <p>Removals are logged rather than silent. A bound thinker is routinely handed a
     * superset - the whole toolbox of the doer's children - and subtraction is the point,
     * but a palette that quietly shrinks is indistinguishable from one that was never
     * populated, and that difference matters when a skeptic reports it could not verify
     * something. Filtering is the right response even for tools the thinker's own class
     * declared: the binding can be applied from outside, so a declaration is not by itself
     * a claim that the tool is within the ceiling.
     */
    public static void sweep(ToolRegistry registry, ToolImpact ceiling, String owner) {
        List<ToolProvider> above = new ArrayList<>();
        for (ToolProvider provider : registry.getAllProviders()) {
            if (!admits(ceiling, provider)) {
                above.add(provider);
            }
        }
        for (ToolProvider provider : above) {
            registry.unregister(provider.name());
            log.info("{} is bound to {}: withheld tool {}", owner, ceiling, provider.name());
        }
    }

    /**
     * Asserts a tool may run under a thinker held to the ceiling.
     *
     * <p>A missing provider is a violation, not an absence: the dispatcher is about to
     * resolve this name against a registry, and a name this check cannot evaluate is a name
     * whose impact is unknown.
     *
     * @throws GuardrailException always correctable - the model picked an unavailable tool
     *     and can pick another
     */
    public static void require(ToolRegistry registry, String toolName, ToolImpact ceiling, String owner)
            throws GuardrailException {
        if (!binds(ceiling)) {
            return;
        }
        ToolProvider provider = registry.getProviderByName(toolName);
        // the tool name is the model's own text: the log reads it, the model's message does not
        if (ceiling == ToolImpact.READ_ONLY) {
            if (provider == null) {
                throw new GuardrailException(owner + " is read-only and tool '" + toolName + "' is not in its palette",
                        owner + " is read-only and that tool is not in its palette. Use one of the tools you were given.");
            }
            if (!admits(ceiling, provider)) {
                throw new GuardrailException(owner + " is read-only and tool '" + toolName + "' changes something",
                        owner + " is read-only and may only call tools that change nothing, and that tool is not "
                                + "one of them. Observe and report instead of acting.");
            }
            return;
        }
        if (provider == null) {
            throw new GuardrailException(owner + " is bound to reversible tools and tool '" + toolName + "' is not in its palette",
                    owner + " may only call tools whose changes can be undone, and that tool is not in its palette. "
                            + "Use one of the tools you were given.");
        }
        if (!admits(ceiling, provider)) {
            throw new GuardrailException(owner + " is bound to reversible tools and tool '" + toolName + "' is not declared reversible",
                    owner + " may only call tools whose changes can be undone, and that tool is not one of them. "
                            + "Do the part of the task that can be undone and report what is left.");
        }
    }

}
