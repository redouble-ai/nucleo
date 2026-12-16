/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The retrying side of the admission section, on a batch small enough to end in a second or
 * two: a refused call sleeps and tries again until it is served, and keeps its thread while it
 * sleeps, so on one thread the work behind it waits. On virtual threads it does not, until the
 * sleepers hold every connection.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
class RetryRunTest {
    @Test
    void aSleepingCallKeepsTheOnlyThreadFromTheWorkBehindIt() throws Exception {
        List<String> states = run(1);
        assertEquals(List.of("1 running", "1 asleep", "1 running", "1 done", "2 running", "2 done", "complete"), states);
    }

    @Test
    void onVirtualThreadsTheWorkBehindASleepingCallGoesAhead() throws Exception {
        List<String> states = run(null);
        assertTrue(states.indexOf("2 done") < states.indexOf("1 done"), "the second item needs no model: " + states);
        assertEquals("complete", states.get(states.size() - 1));
    }

    @Test
    void asleepOrNotACallKeepsItsConnectionSoVirtualThreadsWaitForOne() throws Exception {
        CallBatch batch = new CallBatch();
        List<BatchItem> items = new ArrayList<>();
        for (long number = 1; number <= 3 * BatchConnections.CAPACITY; number++) {
            items.add(new BatchItem(number, 100L, 10L));
        }
        batch.setItems(items);
        Set<String> holding = new HashSet<>();
        int most = 0;
        List<String> states = run(batch, null);
        for (String state : states) {
            String[] parts = state.split(" ");
            if (state.endsWith(" running")) {
                holding.add(parts[0]);
            }
            else if (state.endsWith(" done")) {
                holding.remove(parts[0]);
            }
            most = Math.max(most, holding.size());
        }
        assertEquals(BatchConnections.CAPACITY, most, "every connection is held, and never more than there are: " + states);
        assertTrue(states.stream().anyMatch(state -> state.endsWith(" asleep")), "by calls that sleep: " + states);
        assertTrue(states.stream().anyMatch(state -> state.endsWith(" waiting")), "while others wait for one: " + states);
    }

    @Test
    void theWaitIsAtRandomBetweenASecondAndADoublingCeilingOfAMinuteAtMost() {
        long[] ceilings = {1_000, 2_000, 4_000, 8_000, 16_000, 32_000, 60_000, 60_000};
        for (int refusals = 1; refusals <= ceilings.length; refusals++) {
            for (int i = 0; i < 1_000; i++) {
                long wait = RetryRun.backoffMs(refusals);
                assertTrue(wait >= 1_000 && wait <= ceilings[refusals - 1], "after " + refusals + " refusals: " + wait);
            }
        }
    }

    /** A call of 100 tokens, refused at first because the limit starts empty and served after one wait, then work that needs no model. */
    private static List<String> run(Integer workers) throws Exception {
        CallBatch batch = new CallBatch();
        batch.setItems(List.of(new BatchItem(1L, 100L, 10L), new BatchItem(2L, 0L, 10L)));
        return run(batch, workers);
    }

    private static List<String> run(CallBatch batch, Integer workers) throws Exception {
        List<String> states = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch ended = new CountDownLatch(1);
        new RetryRun(batch, workers, line -> states.add("item".equals(line.get("type")) ? line.get("number") + " " + line.get("state")
                : line.get("type").toString().replace("workflow_", "")), ended::countDown).start();
        assertTrue(ended.await(30, TimeUnit.SECONDS), "the run ends: " + states);
        return states;
    }
}
