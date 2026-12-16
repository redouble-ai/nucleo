/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools;

/**
 * How far the effect of a tool goes, in order from the least to the most: a tool that changes
 * nothing, a tool whose change can be undone, a tool whose change cannot. A tool class
 * declares its own with {@link Impact}, and a thinker can be bound to a ceiling, so that it
 * is offered and may call only the tools at or below it.
 *
 * <p>The order of the constants is the contract: {@link #within} compares by it.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-15)
 */
public enum ToolImpact {

    /**
     * The tool observes the environment without changing it: nothing anyone observes
     * afterwards is different. Bookkeeping a service creates in order to answer a read does
     * not count, and neither does deriving a new artifact from an input that stays untouched.
     */
    READ_ONLY,

    /**
     * The tool changes something and destroys nothing: whatever existed before the call still
     * exists after it, and whatever the call added can be taken away again. Adding a note is
     * reversible; so is changing a value whose earlier value is kept and can be restored.
     */
    REVERSIBLE,

    /**
     * What the tool changes cannot be put back: a value overwritten with no copy kept, a
     * record deleted for good, and anything that leaves the application, such as mail, a
     * message or a payment.
     */
    IRREVERSIBLE;

    /** Whether a tool of this impact may run under the given ceiling. */
    public boolean within(ToolImpact ceiling) {
        return compareTo(ceiling) <= 0;
    }
}
