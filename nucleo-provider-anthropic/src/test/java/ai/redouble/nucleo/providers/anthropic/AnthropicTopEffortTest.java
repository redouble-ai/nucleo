/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.providers.anthropic;

import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.schema.*;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The {@code output_config.effort} word an adaptive-thinking call sends for its depth: the
 * catalog entry's top effort ({@code top_effort}) at {@link Depth#ULTRA_THOROUGH}, {@code high}
 * there on an entry that declares none, and the three-word ladder at every other depth.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
class AnthropicTopEffortTest {

    @Test
    void ultraThoroughSendsTheDeclaredTopEffort() {
        assertEquals("max", AnthropicSDKClient.depthToAnthropicEffort(model("max"), Depth.ULTRA_THOROUGH));
    }

    @Test
    void ultraThoroughSendsHighOnAnEntryThatDeclaresNoTopEffort() {
        assertEquals("high", AnthropicSDKClient.depthToAnthropicEffort(model(null), Depth.ULTRA_THOROUGH));
    }

    @Test
    void theOtherDepthsKeepTheirWordsWhateverTheEntryDeclares() {
        StandardModelSpec model = model("max");
        assertEquals("low", AnthropicSDKClient.depthToAnthropicEffort(model, Depth.QUICK));
        assertEquals("medium", AnthropicSDKClient.depthToAnthropicEffort(model, Depth.STANDARD));
        assertEquals("high", AnthropicSDKClient.depthToAnthropicEffort(model, Depth.THOROUGH));
    }

    @Test
    void immediateNeverAsksForAnEffort() {
        assertThrows(IllegalArgumentException.class, () -> AnthropicSDKClient.depthToAnthropicEffort(model("max"), Depth.IMMEDIATE),
                "IMMEDIATE attaches no thinking, so it has no effort word");
    }

    private static StandardModelSpec model(String topEffort) {
        StandardModelSpec model = NucleoJsonSerializer.convert(NucleoJsonSerializer.valueToTree(TestModels.onProvider("anthropic-direct")), StandardModelSpec.class);
        model.setTopEffort(topEffort);
        return model;
    }
}
