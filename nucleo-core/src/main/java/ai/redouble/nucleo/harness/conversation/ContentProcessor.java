/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation;

import ai.redouble.nucleo.harness.artifacts.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.schema.*;

import java.util.*;
import java.util.regex.*;

/**
 * Makes a conversation's content blocks into what a model reads, with the artifacts they hold.
 *
 * <p>An object block is written through {@code NucleoJsonSerializer.writeSummarizedWithRefs}:
 * every artifact in it becomes its reference and is registered in the conversation's
 * registry. The artifacts so written are then shown, each with its fields, right after the
 * text that refers to them: after the object in the same turn, and inside a tool's result
 * for the artifacts that result returned. An artifact is shown wherever a block refers to
 * it, so one returned by two tool calls is shown in both results, and nothing is appended
 * to the end of a request.
 *
 * <p>Only an artifact written as a field is shown. A reference a tool wrote into a text of
 * its own, a row of a table for one, is left as the tool wrote it.
 *
 * <p>It makes no summary that needs a model: an artifact is shown with the summaries it
 * keeps, which {@link ConversationContext#summarizeArtifacts} makes before a call is sent.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2025-11-13)
 */
public class ContentProcessor {
    /** What opens the artifacts shown after the text that refers to them. */
    public static final String ARTIFACTS_HEADER = "\n\n=== ARTIFACTS ===\n"
            + "A long field shows a summary, marked [SUMMARY: N chars], in place of its N characters; get_artifact_field(ref, fieldName) reads it whole.\n\n";
    /** An artifact written as a field: the one member of the object the serializer writes in its place. */
    private static final Pattern WRITTEN_AS_FIELD = Pattern.compile(
            "\"" + Pattern.quote(NucleoJsonSerializer.ARTIFACT_REF_AS_SHOWN) + "\"\\s*:\\s*\"(«artifact:[^»\"]+»)\"");
    private final ConversationContext context;
    private final Map<String, Artifact> shown = new LinkedHashMap<>();

    /**
     * Creates a new ContentProcessor.
     *
     * @param context the conversation context containing the artifact registry
     */
    public ContentProcessor(ConversationContext context) {
        this.context = context;
    }

    /**
     * Processes a single content block for LLM consumption.
     * PojoBlocks are processed through NucleoJsonSerializer.writeSummarizedWithRefs to handle artifacts,
     * while other blocks pass through unchanged. The artifacts the block refers to are not
     * shown by this method; {@link #processForLLM(List)} shows them.
     *
     * @param block the content block to process
     * @return the processed block ready for LLM consumption
     */
    public ContentBlock processForLLM(ContentBlock block) {
        if (block instanceof PojoBlock(Object pojo)) {
            String json = NucleoJsonSerializer.writeSummarizedWithRefs(pojo, context.getArtifactRegistry());
            return new JsonBlock(json);
        }
        return block;
    }

    /**
     * Processes a list of content blocks for LLM consumption: an object becomes its JSON,
     * followed by a text block showing the artifacts written in it, and a tool result gains
     * the artifacts written in it at its end. A tool result that reports an error and every
     * other block pass through unchanged.
     *
     * @param blocks the blocks to process
     * @return list of processed blocks
     */
    public List<ContentBlock> processForLLM(List<ContentBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return blocks;
        }
        List<ContentBlock> processed = new ArrayList<>();
        for (int i = 0; i < blocks.size(); i++) {
            ContentBlock block = blocks.get(i);
            if (block instanceof PojoBlock) {
                JsonBlock written = (JsonBlock)processForLLM(block);
                processed.add(written);
                // The artifacts of an object whose turn was sent are the text block that follows it
                if (i + 1 < blocks.size() && blocks.get(i + 1) instanceof TextBlock next && showsArtifacts(next.text())) {
                    continue;
                }
                String artifacts = show(written.json());
                if (!artifacts.isEmpty()) {
                    processed.add(new TextBlock(artifacts));
                }
            }
            else if (block instanceof ToolResultBlock result && !result.isError() && !showsArtifacts(result.resultJson())) {
                String artifacts = show(result.resultJson());
                processed.add(artifacts.isEmpty() ? result : new ToolResultBlock(result.toolUseId(), result.resultJson() + artifacts, false));
            }
            else {
                processed.add(block);
            }
        }
        return processed;
    }

    /**
     * The blocks of a turn that is being sent, to be kept in place of the given ones: each
     * block with the artifacts it shows written into the turn, so every later rendering
     * shows the turn as it was first sent, whatever the registry holds by then. A tool result
     * is kept with its artifacts at its end, and an object is followed by a text block of
     * its artifacts. A block that already carries its artifacts, and a block that shows
     * none, are kept as they are.
     */
    public List<ContentBlock> withArtifactsKept(List<ContentBlock> blocks) {
        List<ContentBlock> kept = new ArrayList<>();
        for (int i = 0; i < blocks.size(); i++) {
            ContentBlock block = blocks.get(i);
            kept.add(block);
            if (block instanceof PojoBlock) {
                if (i + 1 < blocks.size() && blocks.get(i + 1) instanceof TextBlock next && showsArtifacts(next.text())) {
                    continue;
                }
                String artifacts = show(((JsonBlock)processForLLM(block)).json());
                if (!artifacts.isEmpty()) {
                    kept.add(new TextBlock(artifacts));
                }
            }
            else if (block instanceof ToolResultBlock result && !result.isError() && !showsArtifacts(result.resultJson())) {
                String artifacts = show(result.resultJson());
                if (!artifacts.isEmpty()) {
                    kept.set(kept.size() - 1, new ToolResultBlock(result.toolUseId(), result.resultJson() + artifacts, false));
                }
            }
        }
        return kept;
    }

    /**
     * The artifacts an object of the objective shows, as text, empty when it shows none.
     *
     * @param block a block of the objective
     */
    public String artifactsOf(ContentBlock block) {
        return block instanceof PojoBlock ? show(((JsonBlock)processForLLM(block)).json()) : "";
    }

    /**
     * Whether a text already carries the artifacts it shows. The header holds line breaks,
     * which the JSON a tool's result or an object is written as never does, so the header in
     * a text was put there by a turn that was sent.
     */
    public static boolean showsArtifacts(String text) {
        return text != null && text.contains(ARTIFACTS_HEADER);
    }

    /**
     * A tool's result with the artifacts it shows: the result as it is when its turn was
     * sent and it carries them already, and otherwise the result followed by the artifacts
     * written in it as the registry holds them now.
     */
    public static String withArtifacts(String resultJson, ArtifactRegistry registry) {
        return showsArtifacts(resultJson) ? resultJson : resultJson + showArtifacts(writtenAsFields(resultJson, registry));
    }

    /**
     * A text without the artifacts it shows: what stands before {@link #ARTIFACTS_HEADER},
     * where the artifacts are named by their references alone. A text that shows none is
     * returned as it is.
     */
    public static String withoutArtifacts(String text) {
        return showsArtifacts(text) ? text.substring(0, text.indexOf(ARTIFACTS_HEADER)) : text;
    }

    /**
     * Builds text content from processed blocks, applying the given formatter.
     * This combines processing and formatting in one step.
     *
     * @param blocks the blocks to process and format
     * @param formatter the formatter to use for text generation
     * @return formatted text content with artifacts as references
     */
    public String buildTextContent(List<ContentBlock> blocks, ContentFormatter formatter) {
        List<ContentBlock> processed = processForLLM(blocks);
        return formatter.buildTextContent(processed);
    }

    /** Every artifact this processor has shown so far, by reference, in the order first shown. */
    public Map<String, Artifact> getShown() {
        return Collections.unmodifiableMap(shown);
    }

    private String show(String json) {
        List<Artifact> written = writtenAsFields(json, context.getArtifactRegistry());
        for (Artifact artifact : written) {
            shown.putIfAbsent(ArtifactRegistry.normalizeToKey(artifact.getArtifactRef()), artifact);
        }
        return showArtifacts(written);
    }

    /**
     * The artifacts a text written by the serializer holds as fields, in the order they are
     * written, each once. A reference mentioned inside a string value is no field and is not
     * returned.
     *
     * @param json     an object or a tool's result as {@code writeSummarizedWithRefs} wrote it
     * @param registry the registry the artifacts were registered in when the text was written
     * @throws IllegalStateException when the text holds an artifact the registry does not:
     *         a text a conversation still shows keeps its artifacts in the registry, so this
     *         is a fault of the framework
     */
    public static List<Artifact> writtenAsFields(String json, ArtifactRegistry registry) {
        List<Artifact> written = new ArrayList<>();
        if (json == null) {
            return written;
        }
        Set<String> seen = new HashSet<>();
        Matcher matcher = WRITTEN_AS_FIELD.matcher(json);
        while (matcher.find()) {
            String ref = matcher.group(1);
            if (!seen.add(ArtifactRegistry.normalizeToKey(ref))) {
                continue;
            }
            Artifact artifact = registry.get(ref);
            if (artifact == null) {
                throw new IllegalStateException("The conversation shows " + ref + " and its registry does not hold it");
            }
            written.add(artifact);
        }
        return written;
    }

    /**
     * The given artifacts as a model is shown them: {@link #ARTIFACTS_HEADER}, then each
     * artifact under a line naming its reference, written by
     * {@code NucleoJsonSerializer.writeSummarized}, so a long field appears as
     * "[SUMMARY: X chars] Brief summary..." and a field marked {@code @LLMContextIgnore}
     * does not appear. Empty when there are no artifacts to show.
     */
    public static String showArtifacts(List<Artifact> artifacts) {
        if (artifacts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(ARTIFACTS_HEADER);
        for (Artifact artifact : artifacts) {
            sb.append("--- ").append(ArtifactRegistry.normalizeToKey(artifact.getArtifactRef())).append(" ---\n");
            sb.append(NucleoJsonSerializer.writeSummarized(artifact));
            sb.append("\n\n");
        }
        return sb.toString();
    }
}
