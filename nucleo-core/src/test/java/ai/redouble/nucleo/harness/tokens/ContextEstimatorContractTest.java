/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.tokens;

import ai.redouble.nucleo.harness.artifacts.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.llm.encode.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.prompt.*;
import ai.redouble.nucleo.prompt.skill.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What {@link ModelSpec#estimate} counts: the conversation as the client sends it. The
 * objective and every message count the moment they exist, a tool result with the artifacts
 * it shows, and an artifact no turn refers to counts nothing; a tool
 * result counts by its payload and a tool call by its input, not by a placeholder; a
 * reply format counts once, in the objective, however many turns ask for it; the
 * output side is the call's reserve. The rendering the estimate counts is the rendering the
 * next real render sends, with the head unfrozen and with it frozen, and estimating changes
 * nothing the model will see. The estimate renders with the thinking decision the client will
 * make, from the declared depth, thinking off when none is declared; every block kind counts
 * by the counter's rule for it. An artifact is rendered in the turn that refers to it and no
 * turn is appended for it; an undeclared seat has no depth and no refusal until something needs
 * one; a spec reaches its provider's estimator and counter by key, the core defaults when the
 * provider overrides nothing or is absent, and the core default answers with a
 * {@link DefaultTokenLedger}. A declared tool counts under the palette's part in its text form
 * while the head is unfrozen and as a message once it is announced in a turn; the walk hands a
 * provider's {@code countBlock} the place of every block, the newest assistant turn apart from
 * the earlier ones; an estimator refuses to exist without its
 * formatter or its counter. A skill block and a POJO block each cost the text the model reads
 * for them, as {@link ModelText} renders it.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-10-09)
 */
class ContextEstimatorContractTest {

    private static final ModelSpec MODEL = TestModels.small();

    private static ConversationContext conversation() {
        ConversationContext conversation = TestModels.conversation(MODEL);
        conversation.setDepth(Depth.IMMEDIATE);
        conversation.setOutputDeclaration(OutputDeclaration.of(OutputSize.COMPACT));
        return conversation;
    }

    private static OutgoingMessage<String> userText(String text) {
        OutgoingMessage<String> message = new OutgoingMessage<>(StringResponseHandler.instance);
        message.setRole("user");
        message.addText(text);
        return message;
    }

    private static IncomingMessage<String> assistantCalling(String toolUseId, String tool, String inputJson) {
        IncomingMessage<String> message = new IncomingMessage<>(StringResponseHandler.instance);
        message.setContentBlocks(List.of(new TextBlock("Let me look."), new ToolUseBlock(toolUseId, tool, inputJson)));
        message.overwriteRawContent("Let me look.");
        return message;
    }

    private static OutgoingMessage<String> toolResult(String toolUseId, String payload) {
        OutgoingMessage<String> message = new OutgoingMessage<>(StringResponseHandler.instance);
        message.setRole("user");
        message.addToolResult(toolUseId, payload, false);
        return message;
    }

    private static int input(ConversationContext conversation) {
        return MODEL.estimate(conversation).inputTokens();
    }

    @Test
    void objectiveAndMessagesEachCount_byPart_aToolResultWithItsArtifacts() {
        ConversationContext conversation = conversation();
        TokenLedger empty = MODEL.estimate(conversation);
        assertEquals(0, empty.inputTokens(), "an empty conversation costs nothing");
        assertEquals(0, empty.inputByPart().get(ContextPart.OBJECTIVE));
        conversation.putMainObjective("task", "extract every port label from the diagrams");
        TokenLedger withObjective = MODEL.estimate(conversation);
        assertTrue(withObjective.inputByPart().get(ContextPart.OBJECTIVE) > 0, "the objective is always sent, so it always counts");
        conversation.addMessage(userText("The ringports changed to five and seven yesterday."));
        TokenLedger withMessage = MODEL.estimate(conversation);
        assertTrue(withMessage.inputByPart().get(ContextPart.MESSAGES) > 0, "every message counts");
        assertTrue(withMessage.inputTokens() > withObjective.inputTokens());
        WebPageArtifact artifact = new WebPageArtifact();
        artifact.setUrl("https://example.org/ports");
        artifact.setTitle("Port assignments");
        String ref = conversation.getArtifactRegistry().register(artifact);
        assertEquals(withMessage.inputTokens(), MODEL.estimate(conversation).inputTokens(), "an artifact the conversation holds and no turn refers to costs nothing");
        String payload = "{\"page\":{\"@ref\":\"" + ref + "\"}}";
        conversation.addMessage(toolResult("call-1", payload));
        TokenLedger withArtifact = MODEL.estimate(conversation);
        assertTrue(withArtifact.inputByPart().get(ContextPart.MESSAGES) - withMessage.inputByPart().get(ContextPart.MESSAGES)
                        > MODEL.tokenCounter().countTokens(ToolResultBlockEncoder.renderText(new ToolResultBlock("call-1", payload, false))),
                "a tool result counts with the artifacts it shows, under the messages");
        int sum = withArtifact.inputByPart().values().stream().mapToInt(Integer::intValue).sum();
        assertEquals(withArtifact.inputTokens(), sum, "the parts are the whole input");
    }

    @Test
    void aToolResultCountsByItsPayload_andAToolCallByItsInput() {
        ConversationContext conversation = conversation();
        conversation.addMessage(userText("find the standards"));
        int question = input(conversation);
        conversation.addMessage(assistantCalling("toolu_1", "search", "{\"query\":\"IEC 62439 redundancy protocols and their failover budgets\"}"));
        int withCall = input(conversation);
        assertTrue(withCall - question > 10, "the call's name and input are what the model reads, counted: " + (withCall - question));
        conversation.addMessage(toolResult("toolu_1", "{\"hits\":\"" + "redundancy ".repeat(2_000) + "\"}"));
        int withResult = input(conversation);
        assertTrue(withResult - withCall > 1_000,
                "a tool result of twenty thousand characters is thousands of tokens, never a placeholder: " + (withResult - withCall));
    }

    @Test
    void everyBlockKindCountsByTheCountersRuleForIt() throws Exception {
        ConversationContext conversation = conversation();
        OutgoingMessage<String> rich = userText("look at this");
        rich.addPojo(new ModelTextTest.Probe());
        rich.addImage(new java.io.ByteArrayInputStream(new byte[3 * 1024]), "image/png", "a probe");
        rich.addFile(new java.io.ByteArrayInputStream(new byte[10 * 1024]), "application/pdf", "doc.pdf");
        conversation.addMessage(rich);
        TokenCounter counter = MODEL.tokenCounter();
        PreparedConversation rendered = conversation.render(new GenericContentFormatter(), false);
        int expected = 0;
        boolean sawJson = false;
        for (ContentBlock block : rendered.turns().getLast().contentBlocks()) {
            switch (block) {
                case TextBlock tb -> expected += counter.countTokens(tb.text());
                case JsonBlock jb -> {
                    sawJson = true;
                    expected += counter.countTokens(jb.json());
                }
                case ImageBlock ib -> expected += counter.countImageTokens(ib);
                case FileBlock fb -> expected += counter.countFileTokens(fb);
                default -> fail("the rendered turn carries a kind this fixture did not send: " + block.getClass().getSimpleName());
            }
        }
        assertTrue(sawJson, "the POJO is lowered to JSON at render and counted as that text");
        assertEquals(expected, MODEL.estimate(conversation).inputByPart().get(ContextPart.MESSAGES),
                "text and JSON by the counter's text rule, the image by its image rule, the file by its file rule");
    }

    /** A handler whose instructions depend on whether a native thinking block will carry the reasoning. */
    private static final ResponseHandler<String> THINKING_AWARE = new ResponseHandler<>() {
        @Override
        public Class<String> getResponseClass() {
            return String.class;
        }

        @Override
        public String parse(String rawContent) {
            return rawContent;
        }

        @Override
        public String write(String response) {
            return response;
        }

        @Override
        public List<String> getValidationErrors(String response) {
            return List.of();
        }

        @Override
        public PojoDefinition writeDefinition() {
            return StringResponseHandler.instance.writeDefinition();
        }

        @Override
        public String formatName() {
            return "ThinkingAware";
        }

        @Override
        public String formatDefinition(ResponseRequirements requirements) {
            return requirements.nativeThinking() ? "Answer." : "Reason step by step before you answer, in prose. ".repeat(20);
        }

        @Override
        public String replyInstructions(ResponseRequirements requirements) {
            return NAMED_REPLY_INSTRUCTIONS.formatted(formatName());
        }
    };

    private static ConversationContext thinkingAwareAsk(ModelSpec spec, Depth depth) {
        ConversationContext conversation = TestModels.conversation(spec);
        if (depth != null) {
            conversation.setDepth(depth);
        }
        OutgoingMessage<String> ask = new OutgoingMessage<>(THINKING_AWARE);
        ask.setRole("user");
        ask.addText("what is the failover budget?");
        conversation.addMessage(ask);
        return conversation;
    }

    @Test
    void theEstimateRendersWithTheThinkingDecisionTheClientWillMake_fromTheDeclaredDepth() {
        StandardModelSpec thinking = new StandardModelSpec();
        thinking.setId("thinks");
        thinking.setIdentity("thinks");
        thinking.setProviderKey("provider-not-on-the-classpath");
        thinking.setWireModelId("thinks");
        thinking.setMaxContextTokens(200_000);
        thinking.setMaxOutputTokens(64_000);
        thinking.setThinkingMode(ThinkingMode.EXTENDED);
        int thinkingOn = thinking.estimate(thinkingAwareAsk(thinking, Depth.STANDARD)).inputByPart().get(ContextPart.OBJECTIVE);
        int thinkingOff = thinking.estimate(thinkingAwareAsk(thinking, Depth.IMMEDIATE)).inputByPart().get(ContextPart.OBJECTIVE);
        assertTrue(thinkingOn < thinkingOff, "a depth that turns native thinking on renders the shorter format definition the client will send: " + thinkingOn + " vs " + thinkingOff);
        assertEquals(thinkingOff, thinking.estimate(thinkingAwareAsk(thinking, null)).inputByPart().get(ContextPart.OBJECTIVE),
                "a conversation that declares no depth renders with thinking off");
        StandardModelSpec plain = new StandardModelSpec();
        plain.setId("plain");
        plain.setIdentity("plain");
        plain.setProviderKey("provider-not-on-the-classpath");
        plain.setWireModelId("plain");
        plain.setMaxContextTokens(200_000);
        plain.setMaxOutputTokens(64_000);
        assertEquals(thinkingOff, plain.estimate(thinkingAwareAsk(plain, Depth.STANDARD)).inputByPart().get(ContextPart.OBJECTIVE),
                "on a model with no native thinking the same depth renders with thinking off");
    }

    private static OutgoingMessage<ConversationPreparationTest.ProbeAnswer> structuredAsk(String text) {
        OutgoingMessage<ConversationPreparationTest.ProbeAnswer> ask =
                new OutgoingMessage<>(new PojoResponseHandler<>(ConversationPreparationTest.ProbeAnswer.class));
        ask.setRole("user");
        ask.addText(text);
        return ask;
    }

    @Test
    void theReplyFormatCounts_onceInTheObjective_howeverManyTurnsAskForIt() {
        ConversationContext prose = conversation();
        prose.addMessage(userText("summarize the incident"));
        ConversationContext structured = conversation();
        structured.addMessage(structuredAsk("summarize the incident"));
        assertTrue(MODEL.estimate(structured).inputByPart().get(ContextPart.OBJECTIVE) > MODEL.estimate(prose).inputByPart().get(ContextPart.OBJECTIVE),
                "a structured reply's format is defined in the system content the wire carries, so it is counted there");
        int objectiveOfOneAsk = MODEL.estimate(structured).inputByPart().get(ContextPart.OBJECTIVE);
        int messagesOfOneAsk = MODEL.estimate(structured).inputByPart().get(ContextPart.MESSAGES);
        structured.addMessage(structuredAsk("summarize the incident"));
        structured.addMessage(structuredAsk("summarize the incident"));
        assertEquals(objectiveOfOneAsk, MODEL.estimate(structured).inputByPart().get(ContextPart.OBJECTIVE),
                "three turns asking for one format carry one definition of it");
        assertEquals(3 * messagesOfOneAsk, MODEL.estimate(structured).inputByPart().get(ContextPart.MESSAGES),
                "each asking turn costs its text and the line naming the format, nothing that grows with the format");
    }

    @Test
    void theOutputSideIsTheCallsReserve_readOnDemand() {
        ConversationContext conversation = conversation();
        conversation.addMessage(userText("hello"));
        assertEquals(conversation.outputReserve(MODEL), MODEL.estimate(conversation).outputTokens());
        ConversationContext undeclared = TestModels.conversation(MODEL);
        undeclared.addMessage(userText("hello"));
        TokenLedger estimate = MODEL.estimate(undeclared);
        assertTrue(estimate.inputTokens() > 0, "a conversation that declared no depth and no answer size still has its input counted");
        assertThrows(RuntimeException.class, estimate::outputTokens, "and meets the seat's refusal only when something asks for the reserve");
    }

    @Test
    void theEstimateRendersWhatTheNextRenderSends_unfrozenAndFrozen() {
        ConversationContext conversation = conversation();
        conversation.putMainObjective("task", "answer the question");
        conversation.addMessage(userText("what is the failover budget?"));
        conversation.addTool(new ToolDefinitionBlock("lookup", "Looks a standard up", "{\"type\":\"object\"}"));
        GenericContentFormatter formatter = new GenericContentFormatter();
        PreparedConversation estimated = conversation.render(formatter, false);
        assertEquals(1, estimated.toolDefinitions().size(), "a declared, unannounced tool renders in the head of an unfrozen conversation");
        PreparedConversation sent = conversation.prepareMessagesForLLM(formatter, false);
        assertEquals(sent, estimated, "the estimate's rendering IS the first render's payload");
        conversation.addTool(new ToolDefinitionBlock("fetch", "Fetches a page", "{\"type\":\"object\"}"));
        PreparedConversation estimatedAgain = conversation.render(formatter, false);
        assertEquals(1, estimatedAgain.toolDefinitions().size(), "a frozen head does not grow");
        assertEquals(1, estimatedAgain.turns().size(), "a tool declared after the freeze is announced inside the turn about to be sent");
        assertTrue(estimatedAgain.turns().getFirst().contentBlocks().stream().anyMatch(b -> b instanceof ToolDefinitionBlock td && td.name().equals("fetch")),
                "the turn renders with the announcement among its blocks");
        assertEquals(1, conversation.getMessages().size(), "estimating announced nothing: the stream is as it was");
        assertFalse(conversation.getLastOutgoingMessage().getContentBlocks().stream().anyMatch(b -> b instanceof ToolDefinitionBlock),
                "and the live turn carries no announcement until the real render");
        PreparedConversation sentAgain = conversation.prepareMessagesForLLM(formatter, false);
        assertEquals(sentAgain, estimatedAgain, "the estimate's rendering IS the next render's payload on a frozen head too");
    }

    @Test
    void theDefaultEstimatorCountsNothingForAThinkingBlock_becauseTheGenericEncodersSendNone() {
        ConversationContext withThinking = conversation();
        withThinking.addMessage(userText("think about it"));
        IncomingMessage<String> thought = new IncomingMessage<>(StringResponseHandler.instance);
        thought.setContentBlocks(List.of(new ThinkingBlock("x".repeat(4_000), "sig"), new TextBlock("done")));
        thought.overwriteRawContent("done");
        withThinking.addMessage(thought);
        ConversationContext without = conversation();
        without.addMessage(userText("think about it"));
        IncomingMessage<String> plain = new IncomingMessage<>(StringResponseHandler.instance);
        plain.setContentBlocks(List.of(new TextBlock("done")));
        plain.overwriteRawContent("done");
        without.addMessage(plain);
        assertEquals(input(without), input(withThinking), "a block the client does not send costs nothing");
    }

    @Test
    void anArtifactIsRenderedInTheTurnThatRefersToIt_andNoTurnIsAppended() {
        ConversationContext conversation = conversation();
        conversation.addMessage(userText("hello"));
        GenericContentFormatter formatter = new GenericContentFormatter();
        WebPageArtifact artifact = new WebPageArtifact();
        artifact.setUrl("https://example.org/ports");
        String ref = conversation.getArtifactRegistry().register(artifact);
        assertEquals(1, conversation.render(formatter, false).turns().size(), "an artifact no turn refers to appends nothing");
        conversation.addMessage(toolResult("call-1", "{\"page\":{\"@ref\":\"" + ref + "\"}}"));
        PreparedConversation prepared = conversation.render(formatter, false);
        assertEquals(2, prepared.turns().size(), "the artifact is part of the turn that returned it");
        assertTrue(prepared.turns().getLast().contentBlocks().get(1) instanceof TextBlock shown
                        && shown.text().contains(ContentProcessor.ARTIFACTS_NOTE) && shown.text().contains("https://example.org/ports"),
                "shown in a note of the same turn, after the tool's result, which the model is sent as its JSON");
    }

    @Test
    void anUndeclaredSeatHasNoDepth_andTheRefusalWaitsForWhoeverNeedsOne() {
        ConversationContext undeclared = TestModels.conversation(MODEL);
        assertNull(undeclared.declaredDepth(), "no seat declared a depth yet");
        assertThrows(RuntimeException.class, undeclared::resolveDepth, "resolving one is the refusal");
        undeclared.setDepth(Depth.IMMEDIATE);
        assertEquals(Depth.IMMEDIATE, undeclared.declaredDepth());
    }

    @Test
    void aProviderThatOverridesNothingHandsOutTheCoreDefaults_andTheSpecReachesThemByKey() {
        FakeLLMProvider provider = new FakeLLMProvider();
        StandardModelSpec spec = new StandardModelSpec();
        spec.setId("served-by-the-fake");
        spec.setIdentity("fake");
        spec.setProviderKey(provider.key());
        spec.setWireModelId("fake");
        spec.setMaxContextTokens(100_000);
        spec.setMaxOutputTokens(4_000);
        assertSame(DefaultContextEstimator.INSTANCE, provider.contextEstimator(spec), "ClientProvider's default estimator");
        assertSame(TiktokenCounter.DEFAULT, provider.tokenCounter(spec), "ClientProvider's default counter");
        assertSame(DefaultContextEstimator.INSTANCE, spec.contextEstimator(), "the spec finds its registered provider by key");
        assertSame(TiktokenCounter.DEFAULT, spec.tokenCounter());
    }

    @Test
    void aSpecWithNoProviderModuleEstimatesWithTheCoreDefault() {
        StandardModelSpec orphan = new StandardModelSpec();
        orphan.setId("nobody-serves-this");
        orphan.setIdentity("nobody");
        orphan.setProviderKey("provider-not-on-the-classpath");
        orphan.setWireModelId("nobody");
        orphan.setMaxContextTokens(100_000);
        orphan.setMaxOutputTokens(4_000);
        assertSame(DefaultContextEstimator.INSTANCE, orphan.contextEstimator());
        assertSame(TiktokenCounter.DEFAULT, orphan.tokenCounter());
        assertInstanceOf(DefaultTokenLedger.class, orphan.estimate(TestModels.conversation(orphan)),
                "the core default answers with the ledger that carries no provider knowledge");
    }

    @Test
    void aDeclaredToolCountsUnderThePalette_inItsTextForm_andAnAnnouncedOneAsAMessage() {
        ConversationContext conversation = conversation();
        conversation.addMessage(userText("what is the failover budget?"));
        TokenLedger bare = MODEL.estimate(conversation);
        assertEquals(0, bare.inputByPart().get(ContextPart.TOOL_DEFINITIONS), "no tool, nothing under the palette's part");
        ToolDefinitionBlock lookup = new ToolDefinitionBlock("lookup", "Looks a standard up", "{\"type\":\"object\",\"properties\":{\"standard\":{\"type\":\"string\"}}}");
        conversation.addTool(lookup);
        TokenLedger declared = MODEL.estimate(conversation);
        assertEquals(MODEL.tokenCounter().countTokens(ToolDefinitionBlockEncoder.renderText(lookup)), declared.inputByPart().get(ContextPart.TOOL_DEFINITIONS),
                "a definition in the palette counts in the text form the generic encoders send");
        conversation.prepareMessagesForLLM(new GenericContentFormatter(), false);
        ToolDefinitionBlock fetch = new ToolDefinitionBlock("fetch", "Fetches a page", "{\"type\":\"object\",\"properties\":{\"url\":{\"type\":\"string\"}}}");
        conversation.addTool(fetch);
        TokenLedger announced = MODEL.estimate(conversation);
        assertEquals(declared.inputByPart().get(ContextPart.TOOL_DEFINITIONS), announced.inputByPart().get(ContextPart.TOOL_DEFINITIONS),
                "a frozen head does not grow: the palette's part stays what it was");
        assertTrue(announced.inputByPart().get(ContextPart.MESSAGES) - declared.inputByPart().get(ContextPart.MESSAGES)
                        >= MODEL.tokenCounter().countTokens(ToolDefinitionBlockEncoder.renderText(fetch)),
                "a definition announced in a turn counts as a message, in the same text form");
    }

    private static IncomingMessage<String> assistantSaying(String text) {
        IncomingMessage<String> message = new IncomingMessage<>(StringResponseHandler.instance);
        message.setContentBlocks(List.of(new TextBlock(text)));
        message.overwriteRawContent(text);
        return message;
    }

    @Test
    void theWalkTellsAProviderWhereEachBlockSits_andNeverHandsItTheRegistryTurn() {
        List<String> seen = new ArrayList<>();
        AbstractContextEstimator recording = new AbstractContextEstimator(new GenericContentFormatter(), TiktokenCounter.DEFAULT) {
            @Override
            protected int countBlock(ContentBlock block, TurnPlace place) {
                if (block instanceof TextBlock tb) {
                    seen.add(place + ":" + tb.text());
                }
                return super.countBlock(block, place);
            }
        };
        ConversationContext conversation = conversation();
        conversation.addMessage(userText("first question"));
        conversation.addMessage(assistantSaying("first answer"));
        conversation.addMessage(userText("second question"));
        conversation.addMessage(assistantSaying("second answer"));
        recording.estimate(conversation, MODEL);
        assertTrue(seen.contains("USER:first question"), "a user turn is USER: " + seen);
        assertTrue(seen.contains("EARLIER_ASSISTANT:first answer"), "an assistant turn before the newest is EARLIER_ASSISTANT: " + seen);
        assertTrue(seen.contains("USER:second question"), seen.toString());
        assertTrue(seen.contains("LAST_ASSISTANT:second answer"), "the newest assistant turn is LAST_ASSISTANT: " + seen);
    }

    @Test
    void aSkillBlockAndAPojoBlockCostTheTextTheModelReads() {
        AbstractContextEstimator estimator = new AbstractContextEstimator(new GenericContentFormatter(), TiktokenCounter.DEFAULT) {};
        Skill skill = new Skill() {
            public String name() {
                return "doc.search";
            }

            public Prompt description() {
                return prompt("Finds docs.");
            }

            public Prompt body() {
                return prompt("Do the search, then read the first hit.");
            }

            public Map<String, Prompt> resources() {
                return Map.of();
            }

            public List<ai.redouble.nucleo.tools.Dependency> dependencies() {
                return List.of();
            }

            public SkillMetadata metadata() {
                return null;
            }
        };
        SkillBlock skillBlock = new SkillBlock(skill);
        PojoBlock pojoBlock = new PojoBlock(new ModelTextTest.Probe());
        assertEquals(TiktokenCounter.DEFAULT.countTokens(ModelText.render(skillBlock)), estimator.countBlock(skillBlock, TurnPlace.USER),
                "a skill costs its rendered body, the text the model reads");
        assertTrue(estimator.countBlock(skillBlock, TurnPlace.USER) > 0, "a skill with a body is never free");
        assertEquals(TiktokenCounter.DEFAULT.countTokens(ModelText.render(pojoBlock)), estimator.countBlock(pojoBlock, TurnPlace.USER),
                "a POJO costs its summarized JSON, the text the model reads");
    }

    private static Prompt prompt(String text) {
        return new Prompt() {
            public String key() {
                return "k";
            }

            public JsonNode content() {
                return TextNode.valueOf(text);
            }

            public PromptContext context() {
                return null;
            }
        };
    }

    @Test
    void anEstimatorRequiresAFormatterAndACounter() {
        assertThrows(IllegalArgumentException.class, () -> new AbstractContextEstimator(null, TiktokenCounter.DEFAULT) {}, "no formatter, no estimator");
        assertThrows(IllegalArgumentException.class, () -> new AbstractContextEstimator(new GenericContentFormatter(), null) {}, "no counter, no estimator");
    }
}
