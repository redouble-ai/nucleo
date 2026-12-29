/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools;

import java.util.*;

/**
 * One capability's dependency on another, by the other's name. A name and not a class, so
 * that a dependency can name a tool an MCP server serves, which has no class: such a
 * dependency is available while the server offers the tool.
 *
 * @param name     the name of the capability depended on, a tool's or a skill's
 * @param strength whether the depending capability can do its job without it
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-28)
 */
public record Dependency(String name, Strength strength) {

    /** How much a capability needs a dependency. Its author chooses. */
    public enum Strength {
        /**
         * The capability cannot do its job without it. Wherever the capability is offered
         * the dependency is in the conversation from the first turn, and when the dependency
         * is refused or not available the capability is not available either.
         */
        REQUIRED,
        /**
         * The capability does its job without it, and better with it. The dependency is
         * added to what the model may pull in, and the capability is offered whether or not
         * it is.
         */
        SUGGESTED
    }

    public Dependency {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(strength, "strength");
        if (name.isBlank()) {
            throw new IllegalArgumentException("A dependency names a capability, and this one names none");
        }
    }

    /** A dependency the capability cannot do its job without. */
    public static Dependency required(String name) {
        return new Dependency(name, Strength.REQUIRED);
    }

    /** A dependency the capability does its job without, and better with. */
    public static Dependency suggested(String name) {
        return new Dependency(name, Strength.SUGGESTED);
    }
}
