/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools;

import java.lang.annotation.*;

/**
 * Declares the {@link ToolImpact} of a tool: whether it changes nothing, changes something
 * that can be undone, or changes something that cannot.
 *
 * <p>The declaration is a promise the author makes and a reviewer can check. It decides where
 * the tool may run, since a thinker bound to a ceiling is offered and may call only the tools
 * at or below it; it is what the model reads about the tool; and it is what a client of an
 * MCP server is told.
 *
 * <p>A tool that carries no declaration is held to be {@link ToolImpact#IRREVERSIBLE}
 * wherever a rule is enforced, so a tool nobody reviewed and a tool that deletes never have
 * to be told apart. It is named in a warning in the log when it is first registered.
 *
 * <p>An orchestrator (a doer, a thinker) may declare {@link ToolImpact#READ_ONLY} or
 * {@link ToolImpact#REVERSIBLE} only when everything it can reach is at or below that impact,
 * transitively and through a closed tool palette.
 *
 * <p>The declaration lives in the code and nowhere else. It is never read through the
 * deployment's annotation store, so nothing stored outside the code can set or change it.
 * It is not inherited: a subclass of a tool declares its own.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-15)
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
@Documented
public @interface Impact {

    /** The impact of the tool. */
    ToolImpact value();
}
