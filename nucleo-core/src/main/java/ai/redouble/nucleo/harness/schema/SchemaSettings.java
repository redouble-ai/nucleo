/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.schema;

import ai.redouble.nucleo.*;

/**
 * How {@link NucleoJsonSerializer} writes the JSON a model reads.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-28)
 */
public class SchemaSettings extends Settings {

    /**
     * Whether the JSON written from an object for a model to read
     * ({@link NucleoJsonSerializer#writeSummarized} and
     * {@link NucleoJsonSerializer#writeSummarizedWithRefs}) is indented, one field per line.
     * As shipped it is compact: the line breaks and indentation are counted as tokens on every
     * call that carries them and tell a model nothing. Read at every write. The value of a
     * text field is written as it is either way.
     */
    public volatile boolean indentModelJson = false;
}
