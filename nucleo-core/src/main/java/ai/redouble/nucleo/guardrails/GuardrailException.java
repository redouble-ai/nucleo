/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.guardrails;

import ai.redouble.nucleo.harness.errors.*;

/**
 * Exception thrown when a guardrail validation fails.
 *
 * <p>This is a correctable exception - the LLM can adjust its approach based on
 * the guardrail violation and retry the operation successfully. The model reads it as
 * {@code Guardrail violation: } followed by the message the guard wrote for it, and the log
 * reads the guard's message; a cause, when one was given, is kept. A guard whose message
 * names what the model sent writes the two apart with
 * {@link #GuardrailException(String, String)}, so the model never reads its own value back.</p>
 *
 * <p><strong>Examples:</strong></p>
 * <ul>
 *   <li>PII detected in tool input (LLM can redact and retry)</li>
 *   <li>Prohibited content in response (LLM can rephrase)</li>
 *   <li>Output format violations (LLM can restructure)</li>
 * </ul>
 *
 * @see CorrectableLLMException
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2025-10-08)
 */
public class GuardrailException extends CorrectableLLMException {
    private final String llmMessage;

    /**
     * Create a guardrail exception whose message the model and the log both read.
     *
     * @param message the violation message
     */
    public GuardrailException(String message) {
        super(message);
        this.llmMessage = message;
    }

    /**
     * Create a guardrail exception that tells the log and the model apart: the log reads
     * everything, values the model sent included; the model reads what was refused and why.
     *
     * @param message the violation message for the log
     * @param llmMessage the violation message for the model
     */
    public GuardrailException(String message, String llmMessage) {
        super(message);
        this.llmMessage = llmMessage;
    }

    /**
     * Create a guardrail exception with cause, whose message the model and the log both read.
     *
     * @param message the violation message
     * @param cause the underlying cause
     */
    public GuardrailException(String message, Throwable cause) {
        super(message, cause);
        this.llmMessage = message;
    }

    @Override
    public String getLLMMessage() {
        return "Guardrail violation: " + llmMessage;
    }
}
