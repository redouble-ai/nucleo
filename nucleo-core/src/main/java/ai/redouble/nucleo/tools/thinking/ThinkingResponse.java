/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.*;

import java.util.*;

/**
 * Response from a Thinker's LLM indicating next action.
 * <p>
 * Either contains tool calls to execute or a final answer.
 * The LLM decides when it has enough information to provide the final answer.
 * <p>
 * Whether the reply is final is the model's statement, and nothing assumes it: a reply that
 * calls no tool and does not state {@code final_answer} leaves it null and fails the
 * required-field check, so the model is told its reply was not in the format.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2025-09-22)
 */
@LLMDescription("Decide whether to call tools for more information or provide a final answer")
public class ThinkingResponse<O> extends StringReasonablePojo {
    @LLMDescription("Set to true when you have enough information to provide the final answer")
    @LLMRequired
    private Boolean finalAnswer;

    @LLMDescription("The final answer text (required when finalAnswer is true, null otherwise)")
    private O answer;

    @LLMDescription("Tools to call for more information (empty list when finalAnswer is true)")
    private List<ToolCall> toolCalls;

    public ThinkingResponse() {
        this.toolCalls = new ArrayList<>();
        // Set concrete SimpleReasoning type
        this.setReasoning(new SimpleReasoning());
    }

    /**
     * Whether the model stated that this reply is its final answer; null when the reply
     * did not say. A reply that reaches a thinker has passed the required-field check, so
     * there it is never null.
     */
    public Boolean getFinalAnswer() {
        return finalAnswer;
    }

    public void setFinalAnswer(Boolean finalAnswer) {
        this.finalAnswer = finalAnswer;
    }

    public O getAnswer() {
        return answer;
    }

    public void setAnswer(O answer) {
        this.answer = answer;
    }

    public List<ToolCall> getToolCalls() {
        return toolCalls;
    }

    public void setToolCalls(List<ToolCall> toolCalls) {
        this.toolCalls = toolCalls;
    }
}