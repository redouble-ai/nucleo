/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.demo.concepts;

import ai.redouble.nucleo.harness.admission.*;

/**
 * The database connections of the admission section, as admission counts them. Every item of
 * the batch runs in one transaction and holds a connection for it. The database is as fake as
 * the model: a connection here is a permit and nothing more.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-16)
 */
public class BatchConnections extends CountingGate {
    /** One connection for each of the eight threads the retrying side runs on, so on threads the pool is never what it waits for. */
    static final int CAPACITY = 8;

    BatchConnections() {
        super(CAPACITY);
    }

    @Override
    public String limiterName() {
        return "db-connections";
    }
}
