/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.spring.shared;

import org.springframework.http.*;
import org.springframework.web.server.*;
import org.springframework.web.servlet.mvc.method.annotation.*;

import java.io.*;
import java.security.*;
import java.util.function.*;

/**
 * How the demo's Spring MVC endpoints answer: a run as a stream of JSON lines, a refusal as its
 * status code, and the caller as the owner of the workflow.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
public final class RunResponses {
    private RunResponses() {
    }

    /**
     * The response a run writes its lines to, with no timeout of its own: the run ends it.
     *
     * @param run starts the run, given where a line goes and what closes the stream
     */
    public static ResponseBodyEmitter stream(BiConsumer<Consumer<String>, Runnable> run) {
        ResponseBodyEmitter emitter = new ResponseBodyEmitter(0L);
        run.accept(line -> {
            try {
                emitter.send(line, MediaType.APPLICATION_NDJSON);
            }
            catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, emitter::complete);
        return emitter;
    }

    /** Maps the engine's refusals to this framework's status codes. */
    public static <T> T mapped(Supplier<T> op) {
        try {
            return op.get();
        }
        catch (IllegalArgumentException refused) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, refused.getMessage(), refused);
        }
        catch (IllegalStateException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, conflict.getMessage(), conflict);
        }
        catch (UncheckedIOException failed) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, failed.getMessage(), failed);
        }
    }

    /**
     * The workflow's owner is the caller. The demo has no login, so the container hands it no
     * principal; a host with one puts its authenticated user here and never a constant.
     */
    public static String user(Principal principal) {
        return principal != null ? principal.getName() : "anonymous";
    }
}
