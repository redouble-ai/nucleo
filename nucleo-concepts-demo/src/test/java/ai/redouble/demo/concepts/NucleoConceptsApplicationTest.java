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
 * browser, and the admission drill, which calls no model, runs whole. Its stream shows what the
 * admission section promises: postings that waited holding nothing, each granted its ledger
 * connection and its posting slot together, the pool never past its capacity, and every entry
 * posted. The sections that call a model are refused with the runtime's own message.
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
    }

    @Test
    void theDrillAdmitsEveryPostingWholeAndPostsThemAll() throws Exception {
        List<JsonNode> lines = run("/admission", "{\"entries\":12}");
        JsonNode last = lines.get(lines.size() - 1);
        assertEquals("workflow_complete", last.get("type").asText(), "the drill ends in its answer: " + last);
        assertEquals(12, last.get("answer").get("posted").asLong(), "every entry is posted");
        List<JsonNode> admission = lines.stream().filter(line -> "admission".equals(text(line, "kind"))).toList();
        assertTrue(admission.stream().anyMatch(line -> "held".equals(text(line, "state"))),
                "with twelve postings and four connections, some postings wait");
        assertTrue(admission.stream().anyMatch(line -> "granted_from_hold".equals(text(line, "state"))),
                "and a posting that waited is granted later");
        assertTrue(admission.stream().filter(line -> "ledger-db".equals(text(line, "limiter")))
                        .allMatch(line -> line.get("inUse").asLong() <= line.get("capacity").asLong()),
                "the ledger pool is never past its capacity");
        Map<String, Set<String>> grantedPerJob = new HashMap<>();
        for (JsonNode line : admission) {
            String state = text(line, "state");
            if ("granted_immediate".equals(state) || "granted_from_hold".equals(state)) {
                grantedPerJob.computeIfAbsent(line.get("job").get("id").asText(), id -> new HashSet<>()).add(text(line, "limiter"));
            }
        }
        assertEquals(12, grantedPerJob.size(), "every posting is granted");
        assertTrue(grantedPerJob.values().stream().allMatch(limits -> limits.containsAll(Set.of("ledger-db", "posting-rate"))),
                "every posting is granted both its connection and its posting slot: " + grantedPerJob);
    }

    @Test
    void aSectionThatCallsAModelIsRefusedWithTheRuntimesOwnMessage() throws Exception {
        List<JsonNode> lines = run("/exceptions", "{\"query\":\"Where is my order 1002?\"}");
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
