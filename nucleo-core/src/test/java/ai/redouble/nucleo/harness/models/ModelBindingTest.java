/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.models;

import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.tokens.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The binding cell's contract: write-once resolution, loud pre-resolution reads, the
 * three pricing forms (a wired binding holding the spec's estimate, a prompt or flat one a
 * ledger of its counts, and an overflow refused naming the counts and the window), the
 * prior stamp that makes stickiness survive restarts, and a conversation that changes model
 * continuing without the first model's thinking.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-08-28)
 */
class ModelBindingTest {

    @Test
    void resolveIsWriteOnce() {
        ModelBinding binding = new ModelBinding(Grade.SMALL, Depth.STANDARD, 100, OutputDeclaration.of(50));
        binding.resolve(TestModels.small());
        assertThrows(IllegalStateException.class, () -> binding.resolve(TestModels.micro()));
    }

    /** A conversation whose one model turn holds thinking, a redacted block and an answer. */
    private static ConversationContext thoughtThrough() {
        ConversationContext conversation = new ConversationContext();
        conversation.addText("question");
        IncomingMessage<String> turn = new IncomingMessage<>(StringResponseHandler.instance);
        turn.setContentBlocks(List.of(new ContentBlocks.ThinkingBlock("reasoning", "signature"),
                new ContentBlocks.RedactedThinkingBlock("redacted"), new ContentBlocks.TextBlock("answer")));
        conversation.addMessage(turn);
        return conversation;
    }

    private static List<ContentBlocks.ContentBlock> modelTurn(ConversationContext conversation) {
        return ((IncomingMessage<?>) conversation.getMessages().get(conversation.getMessages().size() - 1)).getContentBlocks();
    }

    private static void resolveOn(ConversationContext conversation, ModelSpec spec) {
        ModelBinding binding = new ModelBinding(Grade.SMALL, Depth.STANDARD);
        conversation.setModelBinding(binding);
        binding.resolve(spec);
    }

    @Test
    void aConversationMovedToAnotherModelContinuesWithoutTheFirstModelsThinking() {
        ConversationContext conversation = thoughtThrough();
        resolveOn(conversation, TestModels.small());
        assertEquals(3, modelTurn(conversation).size(), "a first resolution moves nothing");
        resolveOn(conversation, TestModels.small());
        assertEquals(3, modelTurn(conversation).size(), "the model that thought reads its own thinking back");
        assertNotEquals(TestModels.small().getIdentity(), TestModels.micro().getIdentity());
        resolveOn(conversation, TestModels.micro());
        assertEquals(List.of(new ContentBlocks.TextBlock("answer")), modelTurn(conversation),
                "another model would refuse the request that carries them, so the thinking and the redacted block are gone and the answer stays");
        assertEquals(TestModels.micro().getId(), conversation.getPriorSpecId());
    }

    @Test
    void theSameModelOnAnotherEndpointKeepsTheThinking() {
        ModelSpec first = null;
        ModelSpec sibling = null;
        for (ModelSpec spec : Models.all()) {
            for (ModelSpec variant : Models.variants(spec.getIdentity())) {
                if (!variant.getId().equals(spec.getId())) {
                    first = spec;
                    sibling = variant;
                }
            }
        }
        assertNotNull(sibling, "the suite's catalog serves a model from two endpoints");
        ConversationContext conversation = thoughtThrough();
        resolveOn(conversation, first);
        resolveOn(conversation, sibling);
        assertEquals(3, modelTurn(conversation).size(), "the entries share an identity: it is the model that thought");
    }

    @Test
    void aPriorEntryTheCatalogNoLongerHoldsCountsAsAnotherModel() {
        ConversationContext conversation = thoughtThrough();
        conversation.setPriorSpecId("an-entry-this-catalog-does-not-hold");
        resolveOn(conversation, TestModels.small());
        assertEquals(List.of(new ContentBlocks.TextBlock("answer")), modelTurn(conversation));
    }

    @Test
    void preResolutionGetModelThrows() {
        ModelBinding binding = new ModelBinding(Grade.SMALL, Depth.STANDARD, 100, OutputDeclaration.of(50));
        assertThrows(UncorrectableRuntimeLLMException.class, binding::getModel);
    }

    @Test
    void unpricedReservationThrows() {
        ModelBinding binding = new ModelBinding(Grade.SMALL, Depth.STANDARD, 100, OutputDeclaration.of(50));
        binding.resolve(TestModels.small());
        assertThrows(IllegalStateException.class, binding::getReservation);
    }

    @Test
    void flatAndPromptFormsRequireTheirDeclarations() {
        // the input count is an int: the type refuses a missing one at compile time
        assertThrows(IllegalArgumentException.class,
                () -> new ModelBinding(Grade.SMALL, Depth.STANDARD, 100, (OutputDeclaration) null),
                "no form has a default output");
        assertThrows(IllegalArgumentException.class,
                () -> new ModelBinding(Grade.SMALL, Depth.STANDARD, "prompt", (OutputDeclaration) null),
                "the prompt form declares its output too");
    }

    @Test
    void llmFormsRequireGradeAndDepth() {
        assertThrows(IllegalArgumentException.class, () -> new ModelBinding((Grade) null, Depth.STANDARD));
        assertThrows(IllegalArgumentException.class, () -> new ModelBinding(Grade.SMALL, null));
    }

    @Test
    void flatPricingIsInputPlusDeclaredOutputPlusTheDepthsThinking() {
        ModelSpec small = TestModels.small();
        ModelBinding noThinking = new ModelBinding(Grade.SMALL, Depth.IMMEDIATE, 100, OutputDeclaration.of(200));
        noThinking.resolve(small);
        assertEquals(300, noThinking.price(), "IMMEDIATE books no reasoning on an Anthropic mode");
        assertInstanceOf(DefaultTokenLedger.class, noThinking.getReservation(), "a flat binding holds a ledger of its counts");
        assertEquals(100, noThinking.getReservation().inputTokens(), "the declared input");
        assertEquals(200, noThinking.getReservation().outputTokens(), "the declared output");
        ModelBinding thinking = new ModelBinding(Grade.SMALL, Depth.STANDARD, 100, OutputDeclaration.of(200));
        thinking.resolve(small);
        assertEquals(100 + ConversationContext.outputReserve(small, 200, Depth.STANDARD), thinking.price(),
                "STANDARD books the spec's thinking budget above the declared output, as the wire will");
        ModelBinding rung = new ModelBinding(Grade.SMALL, Depth.IMMEDIATE, 100, OutputDeclaration.of(OutputSize.COMPACT));
        rung.resolve(small);
        assertEquals(100 + small.getOutputBudget(OutputSize.COMPACT), rung.price(),
                "a rung is translated by the resolved entry");
    }

    @Test
    void promptPricingCountsUnderResolvedSpecPlusDeclaredOutput() {
        String prompt = "Summarize the quarterly numbers in one sentence.";
        ModelBinding binding = new ModelBinding(Grade.SMALL, Depth.IMMEDIATE, prompt, OutputDeclaration.of(500));
        binding.resolve(TestModels.small());
        int counted = TestModels.small().tokenCounter().countTokens(prompt);
        assertEquals(counted + 500, binding.price());
        assertInstanceOf(DefaultTokenLedger.class, binding.getReservation(), "a prompt binding holds a ledger of its counts");
        assertEquals(counted, binding.getReservation().inputTokens(), "the prompt as the resolved spec's counter counts it");
        assertEquals(500, binding.getReservation().outputTokens(), "the declared output");
    }

    @Test
    void wiredPricingMatchesTheConversationFormula() {
        ConversationContext conversation = new ConversationContext();
        conversation.setOutputDeclaration(OutputDeclaration.of(OutputSize.COMPACT));
        ModelBinding binding = new ModelBinding(Grade.SMALL, Depth.STANDARD);
        conversation.setModelBinding(binding);
        OutgoingMessage<String> message = new OutgoingMessage<>(StringResponseHandler.instance);
        message.setRole("user");
        message.addText("What is the capital of France?");
        conversation.getMessages().add(message);
        binding.resolve(TestModels.small());
        int expected = TestModels.small().estimate(conversation).inputTokens()
                + conversation.resolveOutputBudget() + conversation.resolveThinkingBudget();
        assertEquals(expected, binding.price());
        assertEquals(TestModels.small().estimate(conversation).inputTokens(), binding.getReservation().inputTokens(),
                "the reservation holds the estimate itself, facet by facet");
        assertEquals(binding.getReservation().meteredTokens(), binding.getReservedTokens(),
                "what the bucket is asked for is what the ledger says the model's limit meters");
    }

    @Test
    void resolveStampsThePriorOnTheWiredConversation() {
        ConversationContext conversation = new ConversationContext();
        ModelBinding binding = new ModelBinding(Grade.SMALL, Depth.STANDARD);
        conversation.setModelBinding(binding);
        assertNull(conversation.getPriorSpecId());
        binding.resolve(TestModels.small());
        assertEquals(TestModels.small().getId(), conversation.getPriorSpecId());
    }

    @Test
    void wiredInputExceedingTheContextWindowFailsAtPricing() {
        StandardModelSpec tiny = new StandardModelSpec();
        tiny.setId("tiny-window-fake");
        tiny.setIdentity("tiny-window");
        tiny.setProviderKey("openai");
        tiny.setWireModelId("tiny");
        tiny.setMaxContextTokens(5);
        tiny.setMaxOutputTokens(100);
        tiny.setTpm(1000);
        ConversationContext conversation = new ConversationContext();
        conversation.setOutputDeclaration(OutputDeclaration.of(1));
        ModelBinding binding = new ModelBinding(Grade.SMALL, Depth.IMMEDIATE);
        conversation.setModelBinding(binding);
        OutgoingMessage<String> message = new OutgoingMessage<>(StringResponseHandler.instance);
        message.setRole("user");
        message.addText("a payload comfortably larger than a five token context window, by any tokenizer");
        conversation.getMessages().add(message);
        binding.resolve(tiny);
        UncorrectableRuntimeLLMException overflow = assertThrows(UncorrectableRuntimeLLMException.class, binding::price);
        assertTrue(overflow.getMessage().matches("Input \\(\\d+ tokens\\) plus the declared output reserve \\(\\d+\\) exceeds the context window of tiny-window-fake \\(5\\)"),
                "the refusal names the input count, the output reserve, the model and its window: " + overflow.getMessage());
    }

    @Test
    void pinnedFormSetsTheKindAndValidatesTheSpecAtMint() {
        // The declaration form decides the kind; a wrong-kind spec is a mint-time error
        assertThrows(IllegalArgumentException.class,
                () -> new ModelBinding(TestModels.embeddings(), Depth.STANDARD, 10, OutputDeclaration.of(10)));
        assertThrows(IllegalArgumentException.class,
                () -> ModelBinding.embeddingsPinned(TestModels.small(), 10));
        assertThrows(IllegalArgumentException.class, () -> new ModelBinding((ModelSpec) null, Depth.STANDARD));
        assertThrows(IllegalArgumentException.class, () -> new ModelBinding(TestModels.small(), null));
        ModelBinding pinned = new ModelBinding(TestModels.small(), Depth.IMMEDIATE, 64, OutputDeclaration.of(16));
        assertTrue(pinned.isPinned());
        assertFalse(pinned.isEmbeddings());
        assertEquals(TestModels.small().getId(), pinned.getPinnedSpec().getId());
        assertFalse(pinned.isResolved(), "a pin is a declaration - the gate still resolves it");
        pinned.resolve(TestModels.small());
        assertEquals(80, pinned.price());
        ModelBinding embeddingsPin = ModelBinding.embeddingsPinned(TestModels.embeddings(), 16);
        assertTrue(embeddingsPin.isPinned());
        assertTrue(embeddingsPin.isEmbeddings());
    }

    @Test
    void embeddingsBindingHasNoGrade() {
        ModelBinding binding = ModelBinding.embeddings(500);
        assertTrue(binding.isEmbeddings());
        assertNull(binding.getGrade());
        binding.resolve(TestModels.embeddings());
        assertEquals(500, binding.price());
    }
}
