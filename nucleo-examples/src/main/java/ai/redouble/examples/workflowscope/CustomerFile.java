/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.examples.scope.*;
import ai.redouble.nucleo.harness.schema.*;

/**
 * The input of {@link CustomerFileTool}: the customer whose file to read. The model fills it
 * in on every call, so the customer id is the model's claim, judged against the flow's
 * binding before the tool runs.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
// region claim
public class CustomerFile implements CustomerScoped {
    @LLMRequired
    @LLMDescription("The customer whose claim file to read, like Smith")
    private String customerId;
    // endregion

    public CustomerFile() {
    }

    public CustomerFile(String customerId) {
        this.customerId = customerId;
    }

    @Override
    public String getCustomerId() {
        return customerId;
    }

    public void setCustomerId(String customerId) {
        this.customerId = customerId;
    }
}
