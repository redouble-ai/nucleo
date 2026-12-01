/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.workflowscope;

import ai.redouble.nucleo.harness.*;

/**
 * Answers Smith's email twice, as customer support, who may read every customer's orders: once
 * with the reply agent unbound, once bound to Smith. The email mentions Smith's friend Jones and
 * asks about "the latest order". Unbound, the search reads Jones's orders too and the reply to
 * Smith reports Jones's order, the latest of all; bound, the read of Jones's orders is refused
 * at the search agent's step, although support is allowed it, and the reply reports Smith's.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class AnswerTheEmail {
    public static void main(String[] args) throws Exception {
        JobDispatcher dispatcher = JobDispatcher.getInstance();
        dispatcher.start();
        try {
            CustomerEmail email = new CustomerEmail("""
                    Hi, this is John Smith. My friend Bob Jones, who also shops with you,
                    recommended your store. What is happening with the latest order?
                    Thanks, John""");
            ReplyAgent unbound = new ReplyAgent(Job.workflow(OrderHistoryTool.SUPPORT, "email-reply"));
            unbound.setInput(email);
            System.out.println("unbound:\n" + dispatcher.submit(unbound).get().getReply());
            // region reply
            ReplyAgent bound = new BoundReplyAgent(Job.workflow(OrderHistoryTool.SUPPORT, "email-reply"), "Smith");
            bound.setInput(email);
            EmailReply reply = dispatcher.submit(bound).get();
            // endregion
            System.out.println("bound to Smith:\n" + reply.getReply());
        }
        finally {
            dispatcher.shutdown(JobDispatcher.DEFAULT_SHUTDOWN_TIMEOUT_MS);
        }
    }
}
