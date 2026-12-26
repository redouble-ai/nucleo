/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.registry.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guards the parse-side half of the tool_use/tool_result pairing invariant:
 * {@link ThinkingResponseHandler#parse(List)} must turn EVERY native tool_use block into
 * exactly one {@link ToolCall}, even when the named tool is not registered. Before the fix
 * an unregistered tool made parse throw, which abandoned the whole turn's tool_use blocks -
 * they were already recorded on the assistant turn, so the next request 400'd with
 * "tool_use ids were found without tool_result blocks". Keeping the call lets executeTools
 * answer it with an LLM-readable error and the pairing stays intact. The text path has no
 * pairing to keep, so there a call the runtime cannot route - a nameless one included - is
 * refused at parse with a correctable error the correction loop replays.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-06-15)
 */
public class ThinkingResponseHandlerToolUseTest {

    public static class StubInput {
        public String value;
    }

    public static class StubOutput {
        public String result;
    }

    @ToolName("known_tool")
    @LLMDescription("A registered stub tool used only for parse resolution")
    @Impact(ToolImpact.READ_ONLY)
    public static class KnownTool extends AbstractTool<StubInput, StubOutput> {
        public KnownTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public JobRequirements getRequirements() {
            JobRequirements req = new JobRequirements();
            req.setRequiresTransaction(false);
            return req;
        }

        @Override
        public StubOutput execute(JobResources resources, JobContext<StubOutput> context) {
            throw new UnsupportedOperationException("not executed in a parse-only test");
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ThinkingResponseHandler<String> handler(ToolRegistry registry) {
        return new ThinkingResponseHandler<>(registry,
                new PojoResponseHandler<ThinkingResponse<String>>((Class)ThinkingResponse.class),
                StringResponseHandler.instance);
    }

    /**
     * A line that says only "reply" is read by a weaker model as an order to answer at once,
     * so a thinker with tools names both moves, in the wording of the channel the tool call
     * travels by; a thinker without tools has one move.
     */
    @Test
    void theLineAfterATurnNamesBothMovesOfAThinkerWithTools() {
        ToolRegistry registry = new ToolRegistry();
        registry.register(KnownTool.class);
        assertEquals("\n\nCall a tool, or reply in the JSON format ThinkingResponse_of_String, defined above.",
                handler(registry).replyInstructions(new ResponseRequirements(true, false)),
                "where the model calls tools natively, the tool call is outside the format");
        assertEquals("\n\nReply in the JSON format ThinkingResponse_of_String, defined above: either call tools through it, or give your final answer in it.",
                handler(registry).replyInstructions(new ResponseRequirements(false, false)),
                "where a tool call is a field of the format, both moves go through it");
        for (boolean nativeTools : new boolean[]{true, false}) {
            assertEquals("\n\nReply in the JSON format ThinkingResponse_of_String, defined above.",
                    handler(new ToolRegistry()).replyInstructions(new ResponseRequirements(nativeTools, false)),
                    "a thinker without tools has no tool call to name");
        }
    }

    @Test
    void unregisteredToolUseStillBecomesAToolCallInsteadOfAbortingTheBatch() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(KnownTool.class);
        List<ContentBlock> blocks = List.of(
                new ToolUseBlock("toolu_known", "known_tool", "{\"value\":\"x\"}"),
                new ToolUseBlock("toolu_ghost", "ghost_tool", "{\"foo\":1}"));

        ThinkingResponse<String> response = handler(registry).parse(blocks);

        List<ToolCall> calls = response.getToolCalls();
        assertEquals(2, calls.size(), "every tool_use block must yield a ToolCall, including the unregistered one");
        ToolCall known = calls.stream().filter(c -> "toolu_known".equals(c.getToolUseId())).findFirst().orElseThrow();
        ToolCall ghost = calls.stream().filter(c -> "toolu_ghost".equals(c.getToolUseId())).findFirst().orElseThrow();
        assertEquals("known_tool", known.getToolName());
        assertEquals("ghost_tool", ghost.getToolName());
        assertTrue(known.getInput() instanceof StubInput, "registered tool input is parsed to its typed POJO");
        assertNotNull(ghost.getInput(), "unregistered tool keeps its raw input so the call can still be answered");
        assertEquals(Boolean.FALSE, response.getFinalAnswer(), "a turn carrying tool calls is not a final answer");
    }

    @Test
    void aCallParsedFromTextGetsAnIdItsResultCanBeRecordedAgainst() throws Exception {
        // A dialect with no native tool channel: the model writes its calls into the JSON
        // envelope, so nothing upstream assigns an id, and a result needs one to be kept.
        ToolRegistry registry = new ToolRegistry();
        registry.register(KnownTool.class);
        ThinkingResponse<String> response = handler(registry).parse(
                "{ \"final_answer\": false, \"tool_calls\": ["
                        + " { \"tool_name\": \"known_tool\", \"input\": { \"value\": \"x\" } },"
                        + " { \"tool_name\": \"known_tool\", \"input\": { \"value\": \"y\" } } ] }");
        List<ToolCall> calls = response.getToolCalls();
        assertEquals(2, calls.size());
        assertEquals("known_tool#1", calls.get(0).getToolUseId());
        assertEquals("known_tool#2", calls.get(1).getToolUseId(), "the same tool twice in one turn gets distinct ids");
        assertTrue(calls.get(0).getInput() instanceof StubInput);
    }

    @Test
    void aTurnReadAgainWithItsRecordedTextCallYieldsTheCallOnce() throws Exception {
        // After its calls ran, a turn that wrote them as text carries each as a block marked as
        // taken from text. Reading the turn again must give the same calls under the same ids,
        // not the text's calls and the blocks' calls both.
        ToolRegistry registry = new ToolRegistry();
        registry.register(KnownTool.class);
        String text = "{ \"final_answer\": false, \"tool_calls\": [ { \"tool_name\": \"known_tool\", \"input\": { \"value\": \"x\" } } ] }";
        ThinkingResponse<String> response = handler(registry).parse(List.of(
                new TextBlock(text),
                new ToolUseBlock("known_tool#1", "known_tool", "{\"value\":\"x\"}", true)));
        List<ToolCall> calls = response.getToolCalls();
        assertEquals(1, calls.size(), "the block is the record of the call in the text, not a second call");
        assertEquals("known_tool#1", calls.get(0).getToolUseId(), "and the call has the id its result was recorded under");
        assertEquals(Boolean.FALSE, response.getFinalAnswer());
    }

    @Test
    void aNamelessCallFromTextIsRefusedCorrectably_neverAsANullKeyCrash() {
        // Seen live: a model answering the JSON envelope on a wire surface it barely speaks
        // wrote a tool_calls entry with no tool_name. The name is the model's own data, so
        // the refusal must be LLM-readable for the correction loop to replay - never a
        // NullPointerException out of the registry's backing map.
        ToolRegistry registry = new ToolRegistry();
        registry.register(KnownTool.class);
        assertThrows(InvalidInputException.class, () -> handler(registry).parse(
                "{ \"final_answer\": false, \"tool_calls\": [ { \"input\": { \"value\": \"x\" } } ] }"),
                "a nameless call is an unregistered tool, refused so the model can fix its call");
    }

    @Test
    void aCallFromTextToAToolTheThinkerAdmitsIsKeptRaw_whereAnyOtherUnregisteredNameIsRefused() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(KnownTool.class);
        ThinkingResponseHandler<String> handler = handler(registry);
        handler.setAdmissible("catalog_tool"::equals);
        ThinkingResponse<String> response = handler.parse(
                "{ \"final_answer\": false, \"tool_calls\": [ { \"tool_name\": \"catalog_tool\", \"input\": { \"value\": \"x\" } } ] }");
        assertEquals(1, response.getToolCalls().size());
        assertInstanceOf(Map.class, response.getToolCalls().get(0).getInput(),
                "the input waits, unread, for the thinker to admit the tool");
        assertThrows(InvalidInputException.class, () -> handler.parse(
                "{ \"final_answer\": false, \"tool_calls\": [ { \"tool_name\": \"ghost_tool\", \"input\": { \"value\": \"x\" } } ] }"),
                "a name the thinker does not admit is refused as before");
    }

    @Test
    void allUnregisteredToolUsesArePreservedSoNoneAreOrphaned() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        List<ContentBlock> blocks = List.of(
                new ToolUseBlock("toolu_a", "ghost_a", "{}"),
                new ToolUseBlock("toolu_b", "ghost_b", "{}"),
                new ToolUseBlock("toolu_c", "ghost_c", "{}"));

        ThinkingResponse<String> response = handler(registry).parse(blocks);

        Set<String> ids = new HashSet<>();
        for (ToolCall c : response.getToolCalls()) {
            ids.add(c.getToolUseId());
        }
        assertEquals(Set.of("toolu_a", "toolu_b", "toolu_c"), ids,
                "a batch of unregistered tool_use blocks must all survive parse, not be abandoned by a throw");
    }

    public static class CitingInput {
        public ai.redouble.nucleo.harness.artifacts.CitationArtifact source;
    }

    @ToolName("citing_tool")
    @LLMDescription("A registered stub tool whose input takes an artifact")
    @Impact(ToolImpact.READ_ONLY)
    public static class CitingTool extends AbstractTool<CitingInput, StubOutput> {
        public CitingTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public JobRequirements getRequirements() {
            JobRequirements req = new JobRequirements();
            req.setRequiresTransaction(false);
            return req;
        }

        @Override
        public StubOutput execute(JobResources resources, JobContext<StubOutput> context) {
            throw new UnsupportedOperationException("not executed in a parse-only test");
        }
    }

    @Test
    void anArtifactInAToolCallsInputIsTheRegistrysOwn_andOneItDoesNotHoldRefusesThatCallAlone() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(CitingTool.class);
        ai.redouble.nucleo.harness.artifacts.ArtifactRegistry artifacts = new ai.redouble.nucleo.harness.artifacts.ArtifactRegistry();
        ai.redouble.nucleo.harness.artifacts.CitationArtifact held = new ai.redouble.nucleo.harness.artifacts.CitationArtifact();
        held.setDoi("10.1038/s41586-024-07386-0");
        String ref = artifacts.register(held);
        List<ContentBlock> blocks = List.of(
                new ToolUseBlock("toolu_held", "citing_tool", "{\"source\":{\"@ref\":\"" + ref + "\",\"doi\":\"10.9999/invented\"}}"),
                new ToolUseBlock("toolu_invented", "citing_tool", "{\"source\":{\"artifact_ref\":\"«artifact:link:cite~never1»\",\"doi\":\"10.9999/invented\"}}"));
        ThinkingResponseHandler<String> handler = handler(registry);
        List<String> violations = new ArrayList<>();
        ThinkingResponse<String> response = handler.heldArtifacts(handler.parse(blocks), artifacts, violations);

        assertTrue(violations.isEmpty(), "a tool call's refusal is that call's own, never the whole reply's: " + violations);
        ToolCall withHeld = response.getToolCalls().stream().filter(c -> "toolu_held".equals(c.getToolUseId())).findFirst().orElseThrow();
        ToolCall withInvented = response.getToolCalls().stream().filter(c -> "toolu_invented".equals(c.getToolUseId())).findFirst().orElseThrow();
        assertSame(held, ((CitingInput)withHeld.getInput()).source, "the tool receives the registry's object, whatever content the model wrote beside the reference");
        assertNull(withHeld.getParseError());
        assertNotNull(withInvented.getParseError(), "the call naming an artifact the registry does not hold is kept and carries its refusal, so its tool_use is answered");
        assertTrue(withInvented.getParseError().getLLMMessage().contains("source"), "the refusal names the place: " + withInvented.getParseError().getLLMMessage());
        assertFalse(withInvented.getParseError().getLLMMessage().contains("invented"), "and never what the model wrote there");
    }
}
