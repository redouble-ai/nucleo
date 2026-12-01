/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.examples.scope.*;
import ai.redouble.nucleo.harness.*;

/**
 * {@link ClaimAgent} bound to the claim's customer. Nothing else differs: the same prompt, the
 * same agent called as a tool, the same file tool with the same authorization. The binding is
 * sealed when the agent is submitted and travels to every agent it calls and every tool those
 * call.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
// region bound
public class BoundClaimAgent extends ClaimAgent implements CustomerScoped {
    private final String customerId;

    public BoundClaimAgent(Identifiable parent, String customerId) {
        super(parent);
        this.customerId = customerId;
    }

    @Override
    public String getCustomerId() {
        return customerId;
    }
}
// endregion
