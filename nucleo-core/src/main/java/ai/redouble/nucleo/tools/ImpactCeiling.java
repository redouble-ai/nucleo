/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools;

import ai.redouble.nucleo.guardrails.*;
import java.util.*;

/**
 * The binding of a flow to a {@link ToolImpact} ceiling, carried as a {@link Scope} so it
 * travels exactly like every other binding: composed into the effective guard at an
 * orchestrator's dispatch, sealed for its lifetime, and inherited by everything that flow
 * submits. A delegate or an agent-as-tool of a bound flow is therefore bound itself,
 * transitively, without any class arranging it.
 *
 * <p>It judges no candidate. What the binding means is enforced where the palette is: a bound
 * thinker withholds the tools above its ceiling from its offer and refuses them at the call
 * ({@code ImpactPalette}). Riding the guard is what makes the binding unforgeable and
 * inherited; the palette is what makes it bite.
 *
 * <p>A guard may come to hold several ceilings, its own and those of the flows above it.
 * The lowest one holds ({@link #lowest}), so a flow can narrow what it inherited and can
 * never widen it.
 *
 * <p>Value-equal by ceiling: two bindings to the same ceiling are the same binding, so
 * merging guards never accumulates duplicates.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-15)
 */
public final class ImpactCeiling implements Scope {
    private final ToolImpact ceiling;

    public ImpactCeiling(ToolImpact ceiling) {
        this.ceiling = Objects.requireNonNull(ceiling, "ceiling");
    }

    public ToolImpact getCeiling() {
        return ceiling;
    }

    /** A ceiling constrains the palette, never a candidate scope value. */
    @Override
    public void pass(Scope candidate) {
    }

    /**
     * The ceiling a guard holds its flow to: the lowest of the ceilings among its scopes.
     * The deprecated {@link ReadOnlyScope} counts as a ceiling of {@link ToolImpact#READ_ONLY}.
     *
     * @return the ceiling, or null when the guard is null or carries none
     */
    @SuppressWarnings("removal")
    public static ToolImpact lowest(ScopeGuard guard) {
        if (guard == null) {
            return null;
        }
        ToolImpact lowest = null;
        for (Scope scope : guard.getScopes()) {
            ToolImpact held = null;
            if (scope instanceof ImpactCeiling binding) {
                held = binding.ceiling;
            }
            else if (scope instanceof ReadOnlyScope) {
                held = ToolImpact.READ_ONLY;
            }
            if (held != null && (lowest == null || held.compareTo(lowest) < 0)) {
                lowest = held;
            }
        }
        return lowest;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ImpactCeiling other && other.ceiling == ceiling;
    }

    @Override
    public int hashCode() {
        return ceiling.hashCode();
    }

    @Override
    public String toString() {
        return "ImpactCeiling(" + ceiling + ")";
    }
}
