/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.demo.*;
import ai.redouble.examples.scope.*;
import ai.redouble.examples.workflowscope.*;
import ai.redouble.nucleo.guardrails.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.*;
import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the scope section draws is what the runtime reported: a call refused at submission
 * reaches the stream as that job's failure, with the refusal the model reads, and the job never
 * starts. A bound doer stands where the claim agent stands, so no model is involved.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
class ScopeRefusalStreamTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @BeforeAll
    static void start() {
        JobDispatcher.getInstance().start();
    }

    @AfterAll
    static void stop() {
        JobDispatcher.getInstance().shutdown(JobDispatcher.DEFAULT_SHUTDOWN_TIMEOUT_MS);
    }

    @Test
    void aRefusedCallReachesTheStreamAsItsJobsFailureWithTheRefusalTheModelReads() throws Exception {
        Identifiable workflow = Job.workflow(OrderHistoryTool.SUPPORT, "email-reply");
        BoundReader reader = new BoundReader(workflow, "Smith");
        reader.setInput(new OrderHistory("Jones"));
        List<JsonNode> lines = new CopyOnWriteArrayList<>();
        AgentTrace trace = new AgentTrace(ScopeRefusalStreamTest::json, workflow.getWorkflowId(), reader.getId(), line -> lines.add(read(line)), () -> { });
        RunStream.start(JobDispatcher.getInstance(), reader, trace, "scope-refusal");
        assertTrue(trace.awaitEnd(Duration.ofSeconds(30)), "the run ends");
        List<JsonNode> lookupLines = lines.stream()
                .filter(line -> line.has("job") && "order_history".equals(line.get("job").get("tool").asText())).toList();
        assertEquals(1, lookupLines.size(), "the refused call is one line: " + lookupLines);
        JsonNode refused = lookupLines.get(0);
        assertEquals("failed", refused.get("kind").asText(), "the refusal is published as the job's failure; it never queued or started");
        assertEquals("Guardrail violation: Scope mismatch: this flow is bound to CustomerScope[customerId=Smith] but the input names CustomerScope[customerId=Jones]",
                refused.get("llmMessage").asText().lines().findFirst().orElseThrow(), "the text the model reads, word for word, is on the line");
        assertTrue(refused.get("correctable").asBoolean(), "a refused claim is a mistake the model may correct");
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        }
        catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode read(String line) {
        try {
            return JSON.readTree(line);
        }
        catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Code bound to one customer, looking up whichever customer's orders it was handed. */
    @ToolName("bound_reader")
    @LLMDescription("Look up orders inside one customer's case")
    @ReadOnly
    static class BoundReader extends AbstractDoer<OrderHistory, String> implements CustomerScoped {
        private final String customerId;

        BoundReader(Identifiable parent, String customerId) {
            super(parent);
            this.customerId = customerId;
        }

        @Override
        public String getCustomerId() {
            return customerId;
        }

        @Override
        public String execute(JobContext<String> context) throws LLMReadableCheckedException {
            OrderHistoryTool tool = new OrderHistoryTool(this);
            tool.setInput(getInput());
            try {
                return "read " + submitInStep(tool).get().getOrders().size();
            }
            catch (ExecutionException e) {
                if (e.getCause() instanceof GuardrailException) {
                    return "refused";
                }
                throw LLMReadableCheckedException.unwrap(e);
            }
            catch (InterruptedException e) {
                throw LLMReadableCheckedException.unwrap(e);
            }
        }
    }
}
