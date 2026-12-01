/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.examples.artifacts;

import ai.redouble.nucleo.tools.thinking.*;

/**
 * The input of {@link DelayNoticeAgent}, written by the calling agent's model: what to write, in
 * its own words, and the references of the orders it hands over ({@code artifactRefs}). The
 * orders themselves are not in it; the runtime carries them.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
public class NoticeRequest extends ThinkerInput {
}
