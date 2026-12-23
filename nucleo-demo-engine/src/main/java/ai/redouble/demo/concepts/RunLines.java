/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.nucleo.harness.*;

import java.util.function.*;

/**
 * A run that has been accepted and not started: {@link ConceptRuns} refuses a bad request before
 * it returns one, so a host opens its stream only for a run that can begin.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
@FunctionalInterface
public interface RunLines {
    /**
     * Starts the run and returns; its lines come from the run's own threads.
     *
     * @param toJson the host's JSON serializer, so the lines' fields are named as the page reads them
     * @param line   where a line goes, newline included
     * @param onEnd  closes the stream, called once after the last line
     */
    void start(JobDispatcher dispatcher, Function<Object, String> toJson, Consumer<String> line, Runnable onEnd);
}
