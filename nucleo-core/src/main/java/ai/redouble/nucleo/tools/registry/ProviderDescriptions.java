/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.registry;

import ai.redouble.nucleo.guardrails.*;
import ai.redouble.nucleo.prompt.*;

/**
 * The description of a tool the framework builds itself, such as {@code request_tools}, as
 * the {@link Prompt} every tool description is. A prompt guardrail that refuses one has
 * refused the framework's own text, which no model call can correct, so the refusal is
 * thrown unchecked where the provider is built.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-28)
 */
final class ProviderDescriptions {
    private ProviderDescriptions() {
    }

    /** The text as a Prompt under the tool's own key, {@code nucleo:<tool>:description}. */
    static Prompt of(String toolName, String text) {
        try {
            return Prompts.declared("nucleo:" + toolName + ":description", text);
        }
        catch (GuardrailException e) {
            throw new IllegalStateException("A prompt guardrail refused the description of the framework's tool " + toolName
                    + ": " + e.getMessage(), e);
        }
    }
}
