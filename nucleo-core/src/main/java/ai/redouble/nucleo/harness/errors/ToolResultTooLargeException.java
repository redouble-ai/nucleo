/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.errors;

/**
 * A tool call completed, and its result is larger than the context window of the thinker
 * that made the call. The result is not added to the conversation; the model reads this
 * error in its place and may call again for less: a narrower range, a smaller page, a more
 * specific filter.
 *
 * <p>Correctable: the call was well formed and it ran, but it asked for more than its
 * caller can read. Raised by the thinker, never by a tool: a tool does not know the window
 * of the model that called it.
 *
 * <p><strong>LLM sees:</strong></p>
 * <pre>
 * The call to get_log_window completed, but its result is about 683620 tokens and this conversation holds 128000, so the result was not delivered. Call again for less: a narrower range, a smaller page or a more specific filter.
 * [This error may be correctable - you can retry with different parameters or try a different approach]
 * </pre>
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-29)
 */
public class ToolResultTooLargeException extends CorrectableLLMException {
    private final String toolName;
    private final int resultTokens;
    private final int windowTokens;

    /**
     * @param toolName     the tool whose result was withheld
     * @param resultTokens the result's size in tokens, as the calling model's tokenizer counts it
     * @param windowTokens the context window the thinker works within, in tokens
     */
    public ToolResultTooLargeException(String toolName, int resultTokens, int windowTokens) {
        super("Result of " + toolName + " is " + resultTokens + " tokens, more than the context window of " + windowTokens);
        this.toolName = toolName;
        this.resultTokens = resultTokens;
        this.windowTokens = windowTokens;
    }

    @Override
    public String getLLMMessage() {
        return String.format(
                "The call to %s completed, but its result is about %d tokens and this conversation holds %d, so the result was not delivered. "
                        + "Call again for less: a narrower range, a smaller page or a more specific filter.",
                toolName, resultTokens, windowTokens);
    }

    public String getToolName() {
        return toolName;
    }

    public int getResultTokens() {
        return resultTokens;
    }

    public int getWindowTokens() {
        return windowTokens;
    }
}
