/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness;

import ai.redouble.nucleo.harness.llm.*;

/**
 * For a test in another package: a scripted model client behind the wrapper every job's
 * client is handed in, so its calls are recorded on the job's context as a real call's are.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-29)
 */
public final class ObservedClients {

    private ObservedClients() {
    }

    /** The delegate behind the wrapper {@link JobResources} puts around a job's model client. */
    public static LLMClient observed(LLMClient delegate, JobContext<?> context) {
        return new ObservableLLMClient(delegate, context);
    }
}
