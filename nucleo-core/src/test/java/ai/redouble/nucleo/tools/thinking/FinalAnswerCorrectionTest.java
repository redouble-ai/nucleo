/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.errors.retry.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.registry.*;
import ai.redouble.nucleo.tools.thinking.LLMCallCorrectionTest.*;
import org.junit.jupiter.api.*;

import java.io.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A final answer that cannot be read is put to the model, whatever made it unreadable: the
 * model is told what was missing or wrong, and its next readable reply is accepted. A reply
 * that does not state {@code final_answer} is not in the format, and is refused naming the
 * field; a reply that states {@code final_answer: true} and carries no answer is refused
 * saying so. Both are corrected through the one budget every correction of a reply counts
 * against. A reply that states {@code final_answer: false} and calls no tool is the model's
 * own statement, read as it is, for the thinking loop to answer.
 *
 * <p>The exchange runs for real through {@link LLMCall}; only the provider is replaced by
 * {@link CannedClient}, whose replies come in turn the way the dispatcher's re-runs would
 * receive them.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-26)
 */
public class FinalAnswerCorrectionTest {
    /** A reply that well-formed final answers end with in every case here. */
    private static final String READABLE_FINAL = "{\"final_answer\": true, \"answer\": {\"verdict\": \"yes\"}, \"tool_calls\": []}";

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ThinkingResponseHandler<LLMCallCorrectionTest.StrictAnswer> handler() {
        return new ThinkingResponseHandler<>(new ToolRegistry(),
                new PojoResponseHandler<ThinkingResponse<LLMCallCorrectionTest.StrictAnswer>>((Class)ThinkingResponse.class),
                new PojoResponseHandler<>(LLMCallCorrectionTest.StrictAnswer.class));
    }

    private static TestableCall<ThinkingResponse<LLMCallCorrectionTest.StrictAnswer>> callAnswering(String... replies) {
        return new TestableCall<>(LLMCallCorrectionTest.conversationExpecting(handler()), new CannedClient(List.of(replies)));
    }

    /** What the model was told, by the correction the refused reply raised. */
    private static String correctionOf(TestableCall<?> call) {
        ResponseCorrectionRetryException retry = assertThrows(ResponseCorrectionRetryException.class, () -> call.execute(null, null),
                "an unreadable final answer is put back to the model as a correction");
        return ((LLMReadableException)retry.getCause()).explainToLLM();
    }

    @Test
    void aReplyThatLeavesOutFinalAnswerIsRefused_andTheCorrectionNamesIt() throws Exception {
        TestableCall<ThinkingResponse<LLMCallCorrectionTest.StrictAnswer>> call =
                callAnswering("{\"answer\": {\"verdict\": \"yes\"}, \"tool_calls\": []}", READABLE_FINAL);

        String told = correctionOf(call);
        assertTrue(told.contains("final_answer"), "the correction names the field the reply left out: " + told);
        ThinkingResponse<LLMCallCorrectionTest.StrictAnswer> next = call.execute(null, null);
        assertEquals(Boolean.TRUE, next.getFinalAnswer(), "the model's next readable reply is accepted");
    }

    @Test
    void aReplyWhoseObjectClosesBeforeItsLastFieldReachesTheModelAsACorrection_andItsNextReplyIsAccepted() throws Exception {
        // The root object closes one brace early, so the object read is the last one written,
        // the reasoning, which holds none of the format's fields
        TestableCall<ThinkingResponse<LLMCallCorrectionTest.StrictAnswer>> call = callAnswering(
                "{\"final_answer\": true, \"answer\": {\"verdict\": \"yes\"}}, \"tool_calls\": [], \"reasoning\": {\"thought\": \"done\"}}",
                READABLE_FINAL);

        String told = correctionOf(call);
        assertTrue(told.contains("final_answer"), "the model is told its reply was not in the format: " + told);
        ThinkingResponse<LLMCallCorrectionTest.StrictAnswer> next = call.execute(null, null);
        assertEquals(Boolean.TRUE, next.getFinalAnswer());
        assertEquals("yes", next.getAnswer().getVerdict(), "and the answer it gave again is the one the caller receives");
    }

    @Test
    void aFinalReplyWithANullAnswerIsRefused_andItsNextReplyWithAnAnswerIsAccepted() throws Exception {
        TestableCall<ThinkingResponse<LLMCallCorrectionTest.StrictAnswer>> call =
                callAnswering("{\"final_answer\": true, \"answer\": null, \"tool_calls\": []}", READABLE_FINAL);

        String told = correctionOf(call);
        assertTrue(told.contains(ThinkingResponseHandler.FINAL_REPLY_WITHOUT_ANSWER), "the correction says the final reply carries no answer: " + told);
        assertEquals("yes", call.execute(null, null).getAnswer().getVerdict());
    }

    @Test
    void aFinalReplyThatLeavesTheAnswerOutIsRefused_andItsNextReplyWithAnAnswerIsAccepted() throws Exception {
        TestableCall<ThinkingResponse<LLMCallCorrectionTest.StrictAnswer>> call =
                callAnswering("{\"final_answer\": true, \"tool_calls\": []}", READABLE_FINAL);

        String told = correctionOf(call);
        assertTrue(told.contains(ThinkingResponseHandler.FINAL_REPLY_WITHOUT_ANSWER), "the correction says the final reply carries no answer: " + told);
        assertEquals("yes", call.execute(null, null).getAnswer().getVerdict());
    }

    @Test
    void anUnreadableFinalAnswerCountsAgainstTheBudgetOfEveryCorrection_thenSurfaces() {
        TestableCall<ThinkingResponse<LLMCallCorrectionTest.StrictAnswer>> call = callAnswering("{\"final_answer\": true}");

        for (int attempt = 1; attempt <= LLMCall.MAX_CORRECTIONS; attempt++) {
            assertThrows(ResponseCorrectionRetryException.class, () -> call.execute(null, null));
        }
        assertThrows(ResponseValidationException.class, () -> call.execute(null, null),
                "past the budget the call fails: a final reply with no answer is never returned as one");
    }

    @Test
    void aReplyThatStatesFinalAnswerFalseAndCallsNoToolIsReadAsStated_forTheLoopToAnswer() throws Exception {
        TestableCall<ThinkingResponse<LLMCallCorrectionTest.StrictAnswer>> call = callAnswering("{\"final_answer\": false, \"tool_calls\": []}");

        ThinkingResponse<LLMCallCorrectionTest.StrictAnswer> reply = call.execute(null, null);
        assertEquals(Boolean.FALSE, reply.getFinalAnswer(),
                "a stated false is no format error: the thinking loop answers it with its message that the reply called no tool and gave no final answer");
        assertTrue(reply.getToolCalls().isEmpty());
    }

    @Test
    void aFinalReplyWithAReadableAnswerIsAcceptedOnItsFirstReading() throws Exception {
        ThinkingResponse<LLMCallCorrectionTest.StrictAnswer> reply = callAnswering(READABLE_FINAL).execute(null, null);
        assertEquals(Boolean.TRUE, reply.getFinalAnswer());
        assertEquals("yes", reply.getAnswer().getVerdict());
    }

    @Test
    void aTurnThatCallsAToolIsNotFinal_evenWhenItsTextLeavesFinalAnswerOut() throws Exception {
        ThinkingResponseHandler<LLMCallCorrectionTest.StrictAnswer> handler = handler();
        // a catalog tool: admitted by name, kept with its raw input
        handler.setAdmissible("catalog_tool"::equals);
        ThinkingResponse<LLMCallCorrectionTest.StrictAnswer> reply = handler.parse(
                "{\"tool_calls\": [{\"tool_name\": \"catalog_tool\", \"input\": {}}]}");
        assertEquals(Boolean.FALSE, reply.getFinalAnswer(), "the call says what the turn is");
        assertTrue(handler.getValidationErrors(reply).isEmpty(), "and the turn is in the format: " + handler.getValidationErrors(reply));
    }

    @Test
    void aThinkingBlockBesideUnreadableTextDoesNotHideIt() {
        assertThrows(IOException.class, () -> handler().parse(List.of(
                        new ThinkingBlock("considered the evidence", "sig"),
                        new TextBlock("the verdict is yes"))),
                "with no tool call the text is the reply, and a reply that cannot be read goes to the correction");
    }

    @Test
    void aTurnOfThinkingAloneStatesNoFinalAnswer() throws Exception {
        ThinkingResponse<LLMCallCorrectionTest.StrictAnswer> reply = handler().parse(List.of(new ThinkingBlock("considered the evidence", "sig")));
        assertNull(reply.getFinalAnswer(), "a turn with no text states nothing, and nothing is assumed for it");
        assertTrue(handler().getValidationErrors(reply).stream().anyMatch(error -> error.contains("final_answer")),
                "so the required-field check tells the model: " + handler().getValidationErrors(reply));
    }
}
