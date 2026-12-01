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

import java.util.concurrent.*;
import java.util.regex.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the workflow scope example promises, with no model involved: a binding set on the first
 * step of a flow holds two steps down, on a step that declares no scope of its own; it refuses a
 * call the principal is authorized for; an unbound flow runs the same call on authorization
 * alone; and authorization still refuses a principal it does not allow, bound or not. The steps
 * are plain doers standing where the example's agents stand, so the claims are the ones a model
 * would write.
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
    void aBindingOnTheFirstStepRefusesAnAuthorizedReadTwoStepsDown() throws Exception {
        String outcome = review(new BoundClaimStep(Job.workflow(CustomerFileTool.ADJUSTER, "claim-review"), "C-100"));
        assertEquals("read 3 documents of C-100; followed the note to C-200: refused: Scope mismatch: this flow is bound to CustomerScope[customerId=C-100] but the input names CustomerScope[customerId=C-200]",
                outcome, "the adjuster may read C-200, and the flow bound to C-100 still refuses it at the reading step");
    }

    @Test
    void anUnboundFlowRunsOnAuthorizationAlone() throws Exception {
        String outcome = review(new ClaimStep(Job.workflow(CustomerFileTool.ADJUSTER, "claim-review")));
        assertEquals("read 3 documents of C-100; followed the note to C-200: read 2 documents of C-200",
                outcome, "with no binding, the read of C-200 the adjuster is allowed goes through");
    }

    @Test
    void authorizationRefusesAPrincipalItDoesNotAllowWhateverTheBinding() {
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> review(new BoundClaimStep(Job.workflow("intern", "claim-review"), "C-100")));
        GuardrailException refused = assertInstanceOf(GuardrailException.class, failure.getCause(),
                "the intern may read no file, even the flow's own customer's");
        assertTrue(refused.getMessage().contains("intern"), "the refusal names the principal it refused: " + refused.getMessage());
    }

    /** Reviews C-100's claim from the first step, as the example's claim agent does. */
    private static String review(ClaimStep first) throws Exception {
        first.setInput(new ClaimQuestion("Can claim CL-1001 of customer C-100 be approved?"));
        return JobDispatcher.getInstance().submit(first).get();
    }

    /** The first step, where the example's claim agent stands: it hands C-100's file to the reading step. */
    @ToolName("claim_step")
    @LLMDescription("Hand the claim's file to the reading step")
    @ReadOnly
    static class ClaimStep extends AbstractDoer<ClaimQuestion, String> {
        ClaimStep(Identifiable parent) {
            super(parent);
        }

        @Override
        public String execute(JobContext<String> context) throws LLMReadableCheckedException {
            ReadingStep reading = new ReadingStep(this);
            reading.setInput(new FileReview("C-100", getInput().getQuery()));
            try {
                return submitInStep(reading).get();
            }
            catch (ExecutionException | InterruptedException e) {
                throw LLMReadableCheckedException.unwrap(e);
            }
        }
    }

    /** The first step bound to one customer, as {@link BoundClaimAgent} binds the claim agent. */
    static class BoundClaimStep extends ClaimStep implements CustomerScoped {
        private final String customerId;

        BoundClaimStep(Identifiable parent, String customerId) {
            super(parent);
            this.customerId = customerId;
        }

        @Override
        public String getCustomerId() {
            return customerId;
        }
    }

    /**
     * The second step, where the example's reviewing agent stands, with no scope of its own: it
     * reads the file it was handed, finds the adjuster's note pointing at another customer, and
     * follows it, the call a model makes in good faith.
     */
    @ToolName("reading_step")
    @LLMDescription("Read one customer's claim file and follow what it points at")
    @ReadOnly
    static class ReadingStep extends AbstractDoer<FileReview, String> {
        private static final Pattern SEE_ALSO = Pattern.compile("See also customer (C-\\d+)");

        ReadingStep(Identifiable parent) {
            super(parent);
        }

        @Override
        public String execute(JobContext<String> context) throws LLMReadableCheckedException {
            CustomerFileContents own = read(getInput().getCustomerId());
            String outcome = "read " + own.getDocuments().size() + " documents of " + getInput().getCustomerId();
            for (CaseDocument document : own.getDocuments()) {
                Matcher pointer = SEE_ALSO.matcher(document.getText());
                if (pointer.find()) {
                    String other = pointer.group(1);
                    try {
                        outcome += "; followed the note to " + other + ": read " + read(other).getDocuments().size() + " documents of " + other;
                    }
                    catch (GuardrailException refused) {
                        outcome += "; followed the note to " + other + ": refused: " + refused.getMessage();
                    }
                }
            }
            return outcome;
        }

        private CustomerFileContents read(String customerId) throws LLMReadableCheckedException {
            CustomerFileTool tool = new CustomerFileTool(this);
            tool.setInput(new CustomerFile(customerId));
            try {
                return submitInStep(tool).get();
            }
            catch (ExecutionException | InterruptedException e) {
                throw LLMReadableCheckedException.unwrap(e);
            }
        }
    }
}
