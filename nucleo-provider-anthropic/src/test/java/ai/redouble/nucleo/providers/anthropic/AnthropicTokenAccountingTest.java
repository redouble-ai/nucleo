/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.providers.anthropic;

import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.tokens.*;
import org.junit.jupiter.api.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Anthropic's counting as the provider module states it: the usage ledger sums the three
 * additive input counters into the total the model read; the estimator counts a thinking block,
 * redacted or not, on every assistant turn, and on the newest one alone for an entry that
 * declares {@code strips_earlier_thinking}; text counts at {@code cl100k_base} times the
 * entry's {@code token_density}, 1.50 when it states none, one counter serving every entry of
 * a density; an image counts by Anthropic's rule, its pixels over 750 after
 * scaling to 1568 on the long side, capped at 1600, with 1600 or four tokens per KB, whichever
 * is more, when its size cannot be read, and a PDF at 450 per KB; a tool call and a tool result
 * count as their text form; what it counts is the rendering the Anthropic client sends,
 * formatter included; and a spec on the provider's key reaches that estimator and counter.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-10-09)
 */
class AnthropicTokenAccountingTest {

    private static StandardModelSpec claude() {
        StandardModelSpec spec = new StandardModelSpec();
        spec.setId("claude-test-direct");
        spec.setIdentity("claude-test");
        spec.setProviderKey("anthropic-direct");
        spec.setWireModelId("claude-test");
        spec.setMaxContextTokens(200_000);
        spec.setMaxOutputTokens(8_000);
        spec.setGrade(Grade.SMALL);
        return spec;
    }

    /** An entry of a model on the earlier tokenizer: it states its density and that Anthropic strips earlier thinking. */
    private static StandardModelSpec earlierTokenizer() {
        StandardModelSpec spec = claude();
        spec.setId("claude-earlier-test-direct");
        spec.setIdentity("claude-earlier-test");
        spec.setWireModelId("claude-earlier-test");
        spec.setTokenDensity(1.1);
        spec.setStripsEarlierThinking(true);
        return spec;
    }

    /** A conversation of two assistant turns, each with the thinking given for it, null for none. */
    private static ConversationContext twoTurns(ModelSpec spec, IncomingMessage<String> first, IncomingMessage<String> second) {
        ConversationContext conversation = conversation(spec);
        conversation.getMessages().add(first);
        conversation.getMessages().add(user("go on"));
        conversation.getMessages().add(second);
        conversation.getMessages().add(user("and then"));
        return conversation;
    }

    private static ConversationContext conversation(ModelSpec spec) {
        ConversationContext conversation = new ConversationContext();
        conversation.setModelBinding(ModelBinding.preResolved(spec));
        conversation.setDepth(Depth.IMMEDIATE);
        conversation.setOutputDeclaration(OutputDeclaration.of(OutputSize.COMPACT));
        OutgoingMessage<String> ask = new OutgoingMessage<>(StringResponseHandler.instance);
        ask.setRole("user");
        ask.addText("plan the migration");
        conversation.getMessages().add(ask);
        return conversation;
    }

    private static IncomingMessage<String> assistant(String text, String thinking) {
        IncomingMessage<String> message = new IncomingMessage<>(StringResponseHandler.instance);
        List<ContentBlock> blocks = new ArrayList<>();
        if (thinking != null) {
            blocks.add(new ThinkingBlock(thinking, "sig"));
        }
        blocks.add(new TextBlock(text));
        message.setContentBlocks(blocks);
        message.overwriteRawContent(text);
        return message;
    }

    private static OutgoingMessage<String> user(String text) {
        OutgoingMessage<String> message = new OutgoingMessage<>(StringResponseHandler.instance);
        message.setRole("user");
        message.addText(text);
        return message;
    }

    @Test
    void theLedgerSumsTheAdditiveCountersIntoTheTotalTheModelRead() {
        TokenLedger usage = new AnthropicTokenLedger(claude(), 100, 20, 30, 5);
        assertEquals(150, usage.inputTokens(), "input plus cache creation plus cache read");
        assertEquals(30, usage.cacheReadTokens());
        assertEquals(20, usage.cacheWriteTokens());
        assertEquals(100, usage.uncachedInputTokens());
        assertEquals(5, usage.outputTokens());
        TokenLedger uncached = new AnthropicTokenLedger(claude(), 100, null, null, 5);
        assertEquals(100, uncached.inputTokens(), "counters the response did not carry add nothing");
        assertNull(uncached.cacheReadTokens(), "and stay null as facets");
    }

    @Test
    void aThinkingBlockCountsOnEveryAssistantTurn() {
        ModelSpec claude = claude();
        AnthropicContextEstimator estimator = AnthropicContextEstimator.forSpec(claude);
        String thought = "weighing the options ".repeat(300);
        int thoughtTokens = AnthropicTokenCounter.forSpec(claude).countTokens(thought);
        int noThinking = estimator.estimate(twoTurns(claude, assistant("step one", null), assistant("step two", null)), claude).inputTokens();
        int earlierThinking = estimator.estimate(twoTurns(claude, assistant("step one", thought), assistant("step two", null)), claude).inputTokens();
        int newestThinking = estimator.estimate(twoTurns(claude, assistant("step one", null), assistant("step two", thought)), claude).inputTokens();
        int bothThinking = estimator.estimate(twoTurns(claude, assistant("step one", thought), assistant("step two", thought)), claude).inputTokens();
        assertTrue(thoughtTokens > 500, "the thinking is large enough to show in an estimate: " + thoughtTokens);
        assertEquals(thoughtTokens, earlierThinking - noThinking,
                "on an entry that does not declare strips_earlier_thinking Anthropic keeps an earlier turn's thinking and bills it as input, so it adds its tokens to the estimate");
        assertEquals(thoughtTokens, newestThinking - noThinking, "the newest assistant turn's thinking is replayed and billed");
        assertEquals(2 * thoughtTokens, bothThinking - noThinking, "thinking on two turns counts on both");
    }

    @Test
    void aRedactedThinkingBlockCountsLikeThinking_onEveryAssistantTurn() {
        ModelSpec claude = claude();
        AnthropicContextEstimator estimator = AnthropicContextEstimator.forSpec(claude);
        String opaque = "redacted-payload-".repeat(300);
        int opaqueTokens = AnthropicTokenCounter.forSpec(claude).countTokens(opaque);
        int noThinking = estimator.estimate(twoTurns(claude, assistant("step one", null), assistant("step two", null)), claude).inputTokens();
        int earlierRedacted = estimator.estimate(twoTurns(claude, redacted("step one", opaque), assistant("step two", null)), claude).inputTokens();
        int newestRedacted = estimator.estimate(twoTurns(claude, assistant("step one", null), redacted("step two", opaque)), claude).inputTokens();
        assertTrue(opaqueTokens > 500, "the redacted payload is large enough to show in an estimate: " + opaqueTokens);
        assertEquals(opaqueTokens, earlierRedacted - noThinking,
                "on an entry that does not declare strips_earlier_thinking an earlier turn's redacted thinking is billed as input and adds its tokens to the estimate");
        assertEquals(opaqueTokens, newestRedacted - noThinking, "the newest turn's redacted thinking is replayed and billed");
    }

    @Test
    void onAnEntryThatDeclaresStripsEarlierThinking_aThinkingBlockCountsOnTheNewestAssistantTurnOnly() {
        ModelSpec stripping = earlierTokenizer();
        AnthropicContextEstimator estimator = AnthropicContextEstimator.forSpec(stripping);
        String thought = "weighing the options ".repeat(300);
        int thoughtTokens = AnthropicTokenCounter.forSpec(stripping).countTokens(thought);
        int noThinking = estimator.estimate(twoTurns(stripping, assistant("step one", null), assistant("step two", null)), stripping).inputTokens();
        int earlierThinking = estimator.estimate(twoTurns(stripping, assistant("step one", thought), assistant("step two", null)), stripping).inputTokens();
        int newestThinking = estimator.estimate(twoTurns(stripping, assistant("step one", null), assistant("step two", thought)), stripping).inputTokens();
        int bothThinking = estimator.estimate(twoTurns(stripping, assistant("step one", thought), assistant("step two", thought)), stripping).inputTokens();
        assertEquals(noThinking, earlierThinking,
                "on an entry that declares strips_earlier_thinking Anthropic drops an earlier turn's thinking before it meters the request, so it adds nothing to the estimate");
        assertEquals(thoughtTokens, newestThinking - noThinking, "the newest assistant turn's thinking is replayed and billed there too");
        assertEquals(thoughtTokens, bothThinking - noThinking, "of thinking on two turns only the newest turn's counts");
    }

    @Test
    void onAnEntryThatDeclaresStripsEarlierThinking_aRedactedThinkingBlockCountsOnTheNewestAssistantTurnOnly() {
        ModelSpec stripping = earlierTokenizer();
        AnthropicContextEstimator estimator = AnthropicContextEstimator.forSpec(stripping);
        String opaque = "redacted-payload-".repeat(300);
        int opaqueTokens = AnthropicTokenCounter.forSpec(stripping).countTokens(opaque);
        int noThinking = estimator.estimate(twoTurns(stripping, assistant("step one", null), assistant("step two", null)), stripping).inputTokens();
        int earlierRedacted = estimator.estimate(twoTurns(stripping, redacted("step one", opaque), assistant("step two", null)), stripping).inputTokens();
        int newestRedacted = estimator.estimate(twoTurns(stripping, assistant("step one", null), redacted("step two", opaque)), stripping).inputTokens();
        assertEquals(noThinking, earlierRedacted,
                "on an entry that declares strips_earlier_thinking an earlier turn's redacted thinking is dropped before metering and adds nothing to the estimate");
        assertEquals(opaqueTokens, newestRedacted - noThinking, "the newest turn's redacted thinking is replayed and billed");
    }

    @Test
    void theDensityIsTheEntrys_andOneCounterServesEveryEntryOfADensity() {
        String text = "The quick brown fox jumps over the lazy dog. ".repeat(20);
        int neutral = TiktokenCounter.DEFAULT.countTokens(text);
        ModelSpec unstated = claude();
        StandardModelSpec stated = earlierTokenizer();
        assertEquals(1.50, AnthropicTokenCounter.CLAUDE_DENSITY, "the density of the tokenizer Anthropic introduced with Claude Opus 4.7");
        assertEquals((int)(neutral * 1.50), AnthropicTokenCounter.forSpec(unstated).countTokens(text),
                "an entry that states no token_density is counted at cl100k_base times 1.50");
        assertEquals((int)(neutral * 1.10), AnthropicTokenCounter.forSpec(stated).countTokens(text),
                "an entry that states a token_density of 1.1 is counted at cl100k_base times 1.10");
        assertEquals((int)(neutral * 1.10), new AnthropicTokenCounter(1.1).countTokens(text), "a counter built for a density counts at it");
        StandardModelSpec sameDensity = claude();
        sameDensity.setId("claude-other-test-direct");
        sameDensity.setTokenDensity(1.1);
        assertSame(AnthropicTokenCounter.forSpec(stated), AnthropicTokenCounter.forSpec(sameDensity), "two entries of the same density get the same counter");
        assertSame(AnthropicTokenCounter.forSpec(unstated), AnthropicTokenCounter.forSpec(claude()), "two entries that state none get the same counter");
        assertNotSame(AnthropicTokenCounter.forSpec(unstated), AnthropicTokenCounter.forSpec(stated), "entries of different densities get different counters");
        StandardModelSpec statesTheDefault = claude();
        statesTheDefault.setTokenDensity(AnthropicTokenCounter.CLAUDE_DENSITY);
        assertSame(AnthropicTokenCounter.forSpec(unstated), AnthropicTokenCounter.forSpec(statesTheDefault), "an entry that states 1.5 shares the counter of one that states none");
        assertSame(AnthropicContextEstimator.forSpec(stated), AnthropicContextEstimator.forSpec(earlierTokenizer()),
                "one estimator serves every entry that shares a density and a way with earlier thinking");
        assertSame(AnthropicTokenCounter.forSpec(stated), AnthropicContextEstimator.forSpec(stated).counter(), "the estimator counts with the counter of the entry's density");
        assertNotSame(AnthropicContextEstimator.forSpec(sameDensity), AnthropicContextEstimator.forSpec(stated),
                "entries of one density that differ in strips_earlier_thinking get different estimators");
        assertSame(AnthropicContextEstimator.forSpec(sameDensity).counter(), AnthropicContextEstimator.forSpec(stated).counter(), "which count with the same counter");
        assertNotSame(AnthropicContextEstimator.forSpec(unstated), AnthropicContextEstimator.forSpec(sameDensity), "entries of different densities get different estimators");
    }

    private static String png(int width, int height) {
        byte[] header = new byte[]{(byte)0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 'I', 'H', 'D', 'R',
                (byte)(width >>> 24), (byte)(width >>> 16), (byte)(width >>> 8), (byte)width,
                (byte)(height >>> 24), (byte)(height >>> 16), (byte)(height >>> 8), (byte)height, 8, 6, 0, 0, 0};
        return Base64.getEncoder().encodeToString(header);
    }

    private static IncomingMessage<String> redacted(String text, String data) {
        IncomingMessage<String> message = new IncomingMessage<>(StringResponseHandler.instance);
        message.setContentBlocks(List.of(new RedactedThinkingBlock(data), new TextBlock(text)));
        message.overwriteRawContent(text);
        return message;
    }

    @Test
    void theDensityAndTheImageFloorAreAsStated_andTheSpecReachesThemByKey() {
        String text = "The quick brown fox jumps over the lazy dog. ".repeat(20);
        ModelSpec claude = claude();
        AnthropicTokenCounter counter = AnthropicTokenCounter.forSpec(claude);
        assertEquals((int)(TiktokenCounter.DEFAULT.countTokens(text) * 1.50), counter.countTokens(text),
                "cl100k_base at 1.50 for an entry that states no token_density");
        String noHeader = Base64.getEncoder().encodeToString(new byte[2 * 1024]);
        assertEquals(1600, counter.countImageTokens(new ImageBlock(noHeader, "image/png", null)),
                "an image whose size cannot be read is estimated at Anthropic's ceiling as a floor");
        assertEquals(2000, counter.countImageTokens(new ImageBlock(Base64.getEncoder().encodeToString(new byte[500 * 1024]), "image/png", null)),
                "or at four tokens per KB of its bytes when that is more, erring high");
        assertEquals(4500, counter.countFileTokens(new FileBlock(Base64.getEncoder().encodeToString(new byte[10 * 1024]), "application/pdf", "brief.pdf")),
                "a PDF costs 450 tokens per KB");
        assertEquals(14, counter.countImageTokens(new ImageBlock(png(100, 100), "image/png", null)), "pixels over 750, rounded up");
        assertEquals(1334, counter.countImageTokens(new ImageBlock(png(1000, 1000), "image/png", null)));
        assertEquals(1600, counter.countImageTokens(new ImageBlock(png(2000, 2000), "image/png", null)),
                "scaled to 1568 on the long side and capped at 1600, as Anthropic scales");
        assertEquals(820, counter.countImageTokens(new ImageBlock(png(4000, 1000), "image/png", null)),
                "a wide image is scaled to 1568 x 392 first, then priced by its pixels");
        assertEquals(1600, AnthropicTokenCounter.forSpec(earlierTokenizer()).countImageTokens(new ImageBlock(png(2000, 2000), "image/png", null)),
                "the image rule is the same at every density");
        assertSame(AnthropicContextEstimator.forSpec(claude), claude.contextEstimator(), "the spec finds the anthropic-direct provider by key");
        assertSame(counter, claude.tokenCounter());
        ModelSpec earlier = earlierTokenizer();
        assertSame(AnthropicContextEstimator.forSpec(earlier), earlier.contextEstimator(), "and reaches the estimator of its own density and way with earlier thinking");
        assertSame(AnthropicTokenCounter.forSpec(earlier), earlier.tokenCounter(), "and the counter of its own density");
    }

    @Test
    void theEstimateRendersWhatTheAnthropicClientSends() {
        ModelSpec claude = claude();
        ConversationContext conversation = conversation(claude);
        conversation.putMainObjective("task", "answer briefly");
        AnthropicContentFormatter formatter = new AnthropicContentFormatter();
        PreparedConversation estimated = conversation.render(formatter, ThinkingMode.thinkingActive(claude, conversation.resolveDepth()));
        PreparedConversation sent = conversation.prepareMessagesForLLM(formatter, ThinkingMode.thinkingActive(claude, conversation.resolveDepth()));
        assertEquals(sent, estimated, "the provider's estimator counts the payload the provider's client carries");
    }

    @Test
    void aToolCallAndAToolResultCountAsTheirTextForm() {
        ModelSpec claude = claude();
        ConversationContext conversation = conversation(claude);
        IncomingMessage<String> call = new IncomingMessage<>(StringResponseHandler.instance);
        call.setContentBlocks(List.of(new TextBlock("looking"), new ToolUseBlock("t1", "search", "{\"q\":\"ports\"}")));
        call.overwriteRawContent("looking");
        conversation.getMessages().add(call);
        OutgoingMessage<String> result = new OutgoingMessage<>(StringResponseHandler.instance);
        result.setRole("user");
        result.addToolResult("t1", "{\"hits\":3}", false);
        conversation.getMessages().add(result);
        AnthropicTokenCounter counter = AnthropicTokenCounter.forSpec(claude);
        PreparedConversation rendered = conversation.render(new AnthropicContentFormatter(), ThinkingMode.thinkingActive(claude, conversation.declaredDepth()));
        int textForms = 0;
        int toolBlocks = 0;
        for (ProcessedMessageData turn : rendered.turns()) {
            for (ContentBlock block : turn.contentBlocks()) {
                if (block instanceof ToolUseBlock || block instanceof ToolResultBlock) {
                    toolBlocks++;
                }
                textForms += counter.countTokens(ModelText.render(block));
            }
        }
        assertEquals(2, toolBlocks, "the rendered turns carry the call and its result as native blocks");
        assertEquals(textForms, AnthropicContextEstimator.forSpec(claude).estimate(conversation, claude).inputByPart().get(ContextPart.MESSAGES),
                "the call, name and input, and the result, id and payload, count as the text a model reads for them");
        assertTrue(counter.countTokens(ModelText.render(new ToolUseBlock("t1", "search", "{\"q\":\"ports\"}"))) > counter.countTokens("search"),
                "the text form carries the JSON, so a call costs more than its name");
    }

    @Test
    void theProviderSuppliesItsCounterAndEstimator() {
        AnthropicProvider<?> provider = new AnthropicDirectProvider();
        assertSame(AnthropicContextEstimator.forSpec(claude()), provider.contextEstimator(claude()), "the provider hands out the estimator of the entry");
        assertSame(AnthropicTokenCounter.forSpec(claude()), provider.tokenCounter(claude()), "and the counter of the entry's density");
        assertSame(AnthropicContextEstimator.forSpec(earlierTokenizer()), provider.contextEstimator(earlierTokenizer()), "an entry that states its density and strips earlier thinking gets its own estimator");
        assertSame(AnthropicTokenCounter.forSpec(earlierTokenizer()), provider.tokenCounter(earlierTokenizer()), "and its own counter");
        assertNotSame(provider.tokenCounter(claude()), provider.tokenCounter(earlierTokenizer()), "which is another counter than the one of an entry that states none");
        assertTrue(provider.tokenCounter(earlierTokenizer()).countTokens("The quick brown fox jumps over the lazy dog. ".repeat(20))
                        > TiktokenCounter.DEFAULT.countTokens("The quick brown fox jumps over the lazy dog. ".repeat(20)),
                "Claude's density is above the neutral encoding's on either tokenizer");
    }
}
