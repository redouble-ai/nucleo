/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools;

import java.lang.annotation.*;

/**
 * The capabilities, tools or skills by name, that a tool does its job without and better
 * with ({@link Dependency.Strength#SUGGESTED}). They are added to what the model may pull
 * in, each admitted as if the thinker had declared it itself, and the tool is offered
 * whether or not they are.
 *
 * <p>Inherited, so a base class declares what every tool built on it is better with. Read
 * from the code alone: a deployment's annotation store cannot add or remove a dependency.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-28)
 */
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Suggests {
    /** The names of the capabilities suggested. */
    String[] value();
}
