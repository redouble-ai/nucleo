/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.quarkus;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import io.quarkus.runtime.annotations.*;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.*;

import java.io.*;
import java.nio.charset.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * How this host's endpoints answer: a run as a stream of JSON lines, and a refusal as its status
 * code with the rule it broke.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
final class RunResponses {
    /** The line that ends a streamed run's queue. */
    private static final String END = "\u0000";

    private RunResponses() {
    }

    /**
     * Starts a run and answers with its lines as they come: the run writes them to a queue, and
     * the response drains the queue until the run closes it.
     *
     * @param run starts the run, given where a line goes and what closes the stream
     */
    static Response stream(BiConsumer<Consumer<String>, Runnable> run) {
        BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        run.accept(lines::add, () -> lines.add(END));
        StreamingOutput drain = out -> {
            try {
                for (String line = lines.take(); !END.equals(line); line = lines.take()) {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while streaming the run", e);
            }
        };
        return Response.ok(drain).build();
    }

    /**
     * The container's Jackson mapper as an unchecked serializer, so the traces can name a line
     * without a checked exception. A serialization failure is thrown as a plain runtime exception,
     * not the {@link UncheckedIOException} or {@link IllegalStateException} the trace takes for a
     * reader that left, so a real failure propagates rather than being mistaken for a lost stream.
     */
    static Function<Object, String> serializer(ObjectMapper json) {
        return value -> {
            try {
                return json.writeValueAsString(value);
            }
            catch (JsonProcessingException e) {
                throw new RuntimeException("Could not serialize a run's line to JSON", e);
            }
        };
    }

    /**
     * Maps the engine's refusals to this framework's status codes, carrying the rule it
     * broke as {@code {"message": ...}} - the shape the Spring host returns and the page reads.
     */
    static <T> T mapped(Supplier<T> op) {
        try {
            return op.get();
        }
        catch (IllegalArgumentException refused) {
            throw refusal(Response.Status.BAD_REQUEST, refused.getMessage());
        }
        catch (IllegalStateException conflict) {
            throw refusal(Response.Status.CONFLICT, conflict.getMessage());
        }
        catch (UncheckedIOException failed) {
            throw refusal(Response.Status.INTERNAL_SERVER_ERROR, failed.getMessage());
        }
    }

    static WebApplicationException refusal(Response.Status status, String message) {
        return refusal(status, message, null);
    }

    static WebApplicationException refusal(Response.Status status, String message, Throwable cause) {
        return new WebApplicationException(cause, Response.status(status).entity(new ErrorBody(message)).type(MediaType.APPLICATION_JSON).build());
    }

    /**
     * A refusal body in the shape the page reads: the rule it broke under {@code message}. It is
     * only ever the entity of a {@link Response} built at runtime, never a declared endpoint type,
     * so Quarkus's build-time scan never sees it; it is registered for reflection here so the native
     * image can serialize it.
     */
    @RegisterForReflection
    public record ErrorBody(String message) {}
}
