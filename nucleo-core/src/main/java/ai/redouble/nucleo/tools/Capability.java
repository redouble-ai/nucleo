/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools;

import ai.redouble.nucleo.prompt.*;

import java.util.*;

/**
 * Something a thinker can be offered: a tool, through its
 * {@link ai.redouble.nucleo.tools.registry.ToolProvider}, or a skill. The rules a user relies on:
 *
 * <ol>
 *   <li>Tools and skills share one name space. A tool and a skill never share a name, and a
 *       capability registered under a name already taken is refused</li>
 *   <li>A capability depends on others by name ({@link #dependencies()}), each dependency
 *       required or suggested ({@link Dependency.Strength}). A required one is in the
 *       conversation from the first turn wherever the capability is offered; a suggested one
 *       is added to what the model may pull in</li>
 *   <li>A dependency grants nothing: it passes the admission it would pass had the thinker
 *       declared it itself. A capability whose required dependency is refused or not
 *       available is not available either, and the model that asks for it or calls it is
 *       told which dependency is missing and why</li>
 *   <li>A description is a {@link Prompt}, so the deployment's prompt guardrails read every
 *       one and each carries its content hash</li>
 * </ol>
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-28)
 */
public interface Capability {

    /** The name the model knows the capability by, unique across tools and skills. */
    String name();

    /** What the capability is and when to use it, as the model reads it. */
    Prompt description();

    /**
     * The capabilities this one depends on, in declaration order. Empty when it depends on
     * none.
     */
    List<Dependency> dependencies();

    /** The text of a capability's description. */
    static String descriptionText(Capability capability) {
        return capability.description().content().asText();
    }
}
