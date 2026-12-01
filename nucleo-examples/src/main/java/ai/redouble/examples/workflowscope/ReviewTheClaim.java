/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.nucleo.harness.*;

/**
 * Reviews claim CL-1001 of customer Smith twice, as the adjuster, who may read every
 * customer's file: once with the claim agent unbound, once bound to Smith. Smith's file points
 * at Jones's. Unbound, the reviewing agent follows the pointer and reads Jones's file; bound,
 * that read is refused at the reviewing agent's step, although the adjuster is allowed it.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class ReviewTheClaim {
    public static void main(String[] args) throws Exception {
        JobDispatcher dispatcher = JobDispatcher.getInstance();
        dispatcher.start();
        try {
            ClaimQuestion question = new ClaimQuestion("Can claim CL-1001 of customer Smith be approved?");
            ClaimAgent unbound = new ClaimAgent(Job.workflow(CustomerFileTool.ADJUSTER, "claim-review"));
            unbound.setInput(question);
            ReviewFindings open = dispatcher.submit(unbound).get();
            System.out.println("unbound: " + open.getFindings() + " (files read: " + open.getFilesRead() + ")");
            // region review
            ClaimAgent bound = new BoundClaimAgent(Job.workflow(CustomerFileTool.ADJUSTER, "claim-review"), "Smith");
            bound.setInput(question);
            ReviewFindings scoped = dispatcher.submit(bound).get();
            // endregion
            System.out.println("bound to Smith: " + scoped.getFindings() + " (files read: " + scoped.getFilesRead() + ")");
        }
        finally {
            dispatcher.shutdown(JobDispatcher.DEFAULT_SHUTDOWN_TIMEOUT_MS);
        }
    }
}
