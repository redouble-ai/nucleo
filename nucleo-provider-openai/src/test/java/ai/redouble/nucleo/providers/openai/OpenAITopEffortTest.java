/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.providers.openai;

import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.schema.*;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A call at {@link Depth#ULTRA_THOROUGH} sends the top reasoning effort its catalog entry
 * declares ({@code top_effort}), on Chat Completions and on Responses alike; an entry that
 * declares none sends {@code high}, and {@link Depth#THOROUGH} sends {@code high} whatever the
 * entry declares.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-30)
 */
class OpenAITopEffortTest {

    private static final String TOP = "max";

    @Test
    void ultraThoroughSendsTheDeclaredTopEffortOnChatCompletions() {
        assertEquals(TOP, chatCompletions(TOP, Depth.ULTRA_THOROUGH).get("reasoning_effort").asText(),
                "the deepest depth reasons at the entry's top effort");
    }

    @Test
    void ultraThoroughSendsTheDeclaredTopEffortOnResponses() {
        assertEquals(TOP, responses(TOP, Depth.ULTRA_THOROUGH).get("reasoning").get("effort").asText(),
                "the deepest depth reasons at the entry's top effort");
    }

    @Test
    void ultraThoroughSendsHighOnAnEntryThatDeclaresNoTopEffort() {
        assertEquals("high", chatCompletions(null, Depth.ULTRA_THOROUGH).get("reasoning_effort").asText());
        assertEquals("high", responses(null, Depth.ULTRA_THOROUGH).get("reasoning").get("effort").asText());
    }

    @Test
    void thoroughSendsHighWhateverTheEntryDeclares() {
        assertEquals("high", chatCompletions(TOP, Depth.THOROUGH).get("reasoning_effort").asText(),
                "the top effort belongs to the deepest depth only");
        assertEquals("high", responses(TOP, Depth.THOROUGH).get("reasoning").get("effort").asText());
    }

    @Test
    void theTopEffortIsReadFromTheCatalogEntry() {
        ObjectNode entry = (ObjectNode) NucleoJsonSerializer.valueToTree(TestModels.onProvider("openai"));
        assertFalse(entry.has("top_effort"), "an entry that declares none writes no field");
        entry.put("top_effort", TOP);
        assertEquals(TOP, NucleoJsonSerializer.convert(entry, StandardModelSpec.class).getTopEffort());
    }

    private static ObjectNode chatCompletions(String topEffort, Depth depth) {
        StandardModelSpec model = model(topEffort);
        ConversationContext conversation = conversation(model, depth);
        OpenAISDKClient client = new OpenAISDKClient(WireApi.CHAT_COMPLETIONS);
        client.setModel(model);
        return client.buildRequestJson(new LLMRequest<>(conversation), LlmTestDoors.prepare(client, conversation));
    }

    private static ObjectNode responses(String topEffort, Depth depth) {
        StandardModelSpec model = model(topEffort);
        ConversationContext conversation = conversation(model, depth);
        OpenAISDKClient client = new OpenAISDKClient(WireApi.RESPONSES, "unused");
        client.setModel(model);
        return client.buildResponsesJson(new LLMRequest<>(conversation), LlmTestDoors.prepare(client, conversation));
    }

    private static StandardModelSpec model(String topEffort) {
        StandardModelSpec model = NucleoJsonSerializer.convert(NucleoJsonSerializer.valueToTree(TestModels.onProvider("openai")), StandardModelSpec.class);
        model.setTopEffort(topEffort);
        return model;
    }

    private static ConversationContext conversation(ModelSpec model, Depth depth) {
        ConversationContext conversation = TestModels.conversation(model);
        conversation.setDepth(depth);
        conversation.setOutputDeclaration(OutputDeclaration.of(1000));
        conversation.putMainObjective("task", "answer");
        OutgoingMessage<String> ask = new OutgoingMessage<>(StringResponseHandler.instance);
        ask.setRole("user");
        ask.addText("what time is it");
        conversation.getMessages().add(ask);
        return conversation;
    }
}
