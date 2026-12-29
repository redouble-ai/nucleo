/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools;

import java.lang.annotation.*;

/**
 * The capabilities, tools or skills by name, that a tool cannot do its job without
 * ({@link Dependency.Strength#REQUIRED}). Wherever the tool is offered they are in the
 * conversation from the first turn, each admitted as if the thinker had declared it itself;
 * when one is refused or not available the tool is not available either.
 *
 * <p>Inherited, so a base class declares what every tool built on it needs. Read from the
 * code alone: a deployment's annotation store cannot add or remove a dependency.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-28)
 */
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Requires {
    /** The names of the capabilities required. */
    String[] value();
}
