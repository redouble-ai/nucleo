/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.*;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * The concepts demo as a process with no credential: the page is where {@code /} sends a
 * browser, and the admission drill, whose model is a fake one, runs whole. Its stream shows what
 * the admission section promises: every call sent once and none refused, while the work that
 * needs no model goes ahead. The sections that call a real model are refused with the runtime's
 * own message. The engine's {@code RetryRunTest} holds the section's other side.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
@SpringBootTest
@AutoConfigureMockMvc
class NucleoConceptsApplicationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @Autowired
    private MockMvc mvc;

    @Test
    void theRootSendsTheBrowserToTheConceptsPage() throws Exception {
        mvc.perform(get("/")).andExpect(status().isFound()).andExpect(header().string("Location", "/concepts.html"));
        mvc.perform(get("/concepts.html")).andExpect(status().isOk());
        mvc.perform(get("/docs")).andExpect(status().isFound()).andExpect(header().string("Location", "/docs/index.html"));
    }

    @Test
    void thisApplicationHasNoPageToSetModelsUpOn() throws Exception {
        mvc.perform(get("/concepts/setup")).andExpect(status().isOk()).andExpect(content().json("{\"setupPage\":null}"));
    }

    @Test
    void admissionSendsEveryCallOnceAndTheModelRefusesNone() throws Exception {
        List<BatchItem> items = CallBatch.demo().getItems();
        List<JsonNode> lines = run("/concepts/admission", "{}");
        JsonNode last = lines.get(lines.size() - 1);
        assertEquals("workflow_complete", last.get("type").asText(), "the drill ends in its answer: " + last);
        assertEquals(items.stream().filter(item -> item.getTokens() > 0).count(), last.get("answer").get("requests").asLong(), "each call is sent once");
        assertEquals(0, last.get("answer").get("refused").asLong(), "and the model refuses none");
        assertTrue(lines.stream().anyMatch(line -> "admission".equals(text(line, "kind")) && "held".equals(text(line, "state"))),
                "the limit starts empty, so calls wait at admission");
        // the page numbers the jobs by their first line, so the batch must appear in the order it was submitted
        List<String> appeared = lines.stream().filter(line -> "queued".equals(text(line, "kind")) && "batch_item".equals(text(line.get("job"), "tool")))
                .map(line -> line.get("job").get("id").asText()).toList();
        List<JsonNode> completed = lines.stream().filter(line -> "completed".equals(text(line, "kind")) && "batch_item".equals(text(line.get("job"), "tool"))).toList();
        assertEquals(items.size(), completed.size(), "every item is done");
        for (JsonNode line : completed) {
            assertEquals(line.get("result").get("number").asLong(), appeared.indexOf(line.get("job").get("id").asText()) + 1, "the n-th job is the n-th item");
        }
        // of sixty calls at most a few are served in the moment the thirty short items take
        long withoutModel = items.stream().filter(item -> item.getTokens() == 0).count();
        assertEquals(withoutModel, completed.stream().limit(withoutModel + 10).filter(line -> line.get("result").get("tokens").asLong() == 0).count(),
                "work that needs no model does not wait behind the calls that do");
    }

    @Test
    void thePageIsToldTheBatchBeforeItRuns() throws Exception {
        String body = mvc.perform(get("/concepts/admission/batch")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertEquals(90, JSON.readTree(body).get("items").size());
    }

    @Test
    void aThreadPoolOfNoThreadsIsRefused() throws Exception {
        mvc.perform(post("/concepts/admission/retry").contentType(MediaType.APPLICATION_JSON).content("{\"workers\":0}")).andExpect(status().isBadRequest());
    }

    @Test
    void aSectionThatCallsAModelIsRefusedWithTheRuntimesOwnMessage() throws Exception {
        List<JsonNode> lines = run("/concepts/exceptions", "{\"query\":\"Where is my order 1002?\"}");
        JsonNode last = lines.get(lines.size() - 1);
        assertEquals("workflow_failed", last.get("type").asText(), "with no credential the run ends in the refusal: " + last);
        assertTrue(last.get("message").asText().contains("AWS_REGION"), "the refusal names what to provide: " + last);
    }

    private List<JsonNode> run(String path, String body) throws Exception {
        MvcResult started = mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(request().asyncStarted())
                .andReturn();
        // the stream has no timeout of its own: wait here for the run to end it
        started.getAsyncResult(60_000);
        String text = mvc.perform(asyncDispatch(started)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        List<JsonNode> lines = new ArrayList<>();
        for (String line : text.strip().split("\n")) {
            lines.add(JSON.readTree(line));
        }
        return lines;
    }

    private static String text(JsonNode line, String field) {
        return line.has(field) ? line.get(field).asText() : null;
    }
}
