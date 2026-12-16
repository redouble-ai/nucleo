/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples;

import ai.redouble.examples.scope.*;
import ai.redouble.examples.workflowscope.*;
import ai.redouble.nucleo.guardrails.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.*;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the workflow scope example promises, with no model involved: a binding set on the first
 * step of a flow holds two steps down, on a step that declares no scope of its own; it refuses a
 * lookup the principal is authorized for, so the latest order found is the bound customer's; an
 * unbound flow runs the same lookups on authorization alone and lands on the other customer's
 * order; and authorization still refuses a principal it does not allow, bound or not. The steps
 * are plain doers standing where the example's agents stand, looking up every customer the email
 * names, as the search agent's model does.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
class WorkflowScopeTest {
    @BeforeAll
    static void start() {
        JobDispatcher.getInstance().start();
    }

    @AfterAll
    static void stop() {
        JobDispatcher.getInstance().shutdown(JobDispatcher.DEFAULT_SHUTDOWN_TIMEOUT_MS);
    }

    @Test
    void aBindingOnTheFirstStepRefusesAnAuthorizedLookupTwoStepsDown() throws Exception {
        String outcome = answer(new BoundReplyStep(Job.workflow(OrderHistoryTool.SUPPORT, "email-reply"), "Smith"));
        assertEquals("Jones refused: Scope mismatch: this flow is bound to CustomerScope[customerId=Smith] but the input names CustomerScope[customerId=Jones]; latest A-2007 (Smith)",
                outcome, "support may read Jones's orders, and the flow bound to Smith still refuses them at the search step");
    }

    @Test
    void anUnboundFlowRunsOnAuthorizationAloneAndLandsOnTheOtherCustomer() throws Exception {
        String outcome = answer(new ReplyStep(Job.workflow(OrderHistoryTool.SUPPORT, "email-reply")));
        assertEquals("latest A-2015 (Jones)", outcome, "with no binding, Jones's later order is the latest of all");
    }

    @Test
    void authorizationRefusesAPrincipalItDoesNotAllowWhateverTheBinding() {
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> answer(new BoundReplyStep(Job.workflow("intern", "email-reply"), "Smith")));
        GuardrailException refused = assertInstanceOf(GuardrailException.class, failure.getCause(),
                "the intern may read no orders, even the flow's own customer's");
        assertTrue(refused.getMessage().contains("intern"), "the refusal names the principal it refused: " + refused.getMessage());
    }

    private static String answer(ReplyStep first) throws Exception {
        first.setInput(new CustomerEmail("Hi, this is John Smith. I was referred by Bob Jones. What is happening with the latest order?"));
        return JobDispatcher.getInstance().submit(first).get();
    }

    /** The first step, where the example's reply agent stands: it hands the email to the search step. */
    @ToolName("reply_step")
    @LLMDescription("Hand the email to the search step")
    @Impact(ToolImpact.READ_ONLY)
    static class ReplyStep extends AbstractDoer<CustomerEmail, String> {
        ReplyStep(Identifiable parent) {
            super(parent);
        }

        @Override
        public String execute(JobContext<String> context) throws LLMReadableCheckedException {
            SearchStep search = new SearchStep(this);
            search.setInput(getInput());
            try {
                return submitInStep(search).get();
            }
            catch (ExecutionException | InterruptedException e) {
                throw LLMReadableCheckedException.unwrap(e);
            }
        }
    }

    /** The first step bound to one customer, as {@link BoundReplyAgent} binds the reply agent. */
    static class BoundReplyStep extends ReplyStep implements CustomerScoped {
        private final String customerId;

        BoundReplyStep(Identifiable parent, String customerId) {
            super(parent);
            this.customerId = customerId;
        }

        @Override
        public String getCustomerId() {
            return customerId;
        }
    }

    /**
     * The second step, where the example's search agent stands, with no scope of its own: it
     * looks up the orders of both customers the email names and reports the latest it could read.
     */
    @ToolName("search_step")
    @LLMDescription("Find the latest order of the customers the email names")
    @Impact(ToolImpact.READ_ONLY)
    static class SearchStep extends AbstractDoer<CustomerEmail, String> {
        SearchStep(Identifiable parent) {
            super(parent);
        }

        @Override
        public String execute(JobContext<String> context) throws LLMReadableCheckedException {
            StringBuilder outcome = new StringBuilder();
            PlacedOrder latest = null;
            for (String customer : List.of("Smith", "Jones")) {
                OrderHistoryTool lookup = new OrderHistoryTool(this);
                lookup.setInput(new OrderHistory(customer));
                try {
                    for (PlacedOrder order : submitInStep(lookup).get().getOrders()) {
                        if (latest == null || order.getPlacedOn().compareTo(latest.getPlacedOn()) > 0) {
                            latest = order;
                        }
                    }
                }
                catch (ExecutionException e) {
                    if (!(e.getCause() instanceof GuardrailException refused) || !refused.getMessage().startsWith("Scope mismatch")) {
                        throw LLMReadableCheckedException.unwrap(e);
                    }
                    outcome.append(customer).append(" refused: ").append(refused.getMessage()).append("; ");
                }
                catch (InterruptedException e) {
                    throw LLMReadableCheckedException.unwrap(e);
                }
            }
            return outcome.append("latest ").append(latest.getOrderNumber()).append(" (").append(latest.getCustomerId()).append(")").toString();
        }
    }
}
