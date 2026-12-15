/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation;

import ai.redouble.nucleo.events.*;
import ai.redouble.nucleo.harness.artifacts.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.schema.*;

import java.time.*;
import java.util.*;
import java.util.regex.*;

/**
 * Makes a conversation's content blocks into what a model reads, with the artifacts they hold.
 *
 * <p>An object block is written through {@code NucleoJsonSerializer.writeSummarizedWithRefs}:
 * every artifact in it becomes its reference and is registered in the conversation's
 * registry. The artifacts so written are then shown, each with its fields, right after the
 * text that refers to them: in a note after the object in the same turn, in a note after a
 * turn's tool results for the artifacts those results returned, and after the objective in
 * the system text. An artifact is shown wherever a block refers to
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
    /** How a long field of an artifact is shown, which the model reads before the artifacts. */
    private static final String SUMMARIES = "A long field shows a summary, marked [SUMMARY: N chars], in place of its N characters; get_artifact_field(ref, fieldName) reads it whole.";
    /** What opens the artifacts the objective shows, in the system text. */
    public static final String ARTIFACTS_HEADER = "\n\n=== ARTIFACTS ===\n" + SUMMARIES + "\n\n";
    /** The text of the note that shows the artifacts of a turn, which holds them in its details. */
    public static final String ARTIFACTS_NOTE = "The artifacts referred to above are in details, each with its reference and its fields. " + SUMMARIES;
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
     * an InfoBlock becomes a text block holding the JSON the model reads for it,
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
        if (block instanceof InfoBlock info) {
            // a note travels as the text of its JSON, so every provider client is sent text
            return new TextBlock(info.modelJson());
        }
        return block;
    }

    /**
     * Processes a list of content blocks for LLM consumption: an object becomes its JSON,
     * followed by a note showing the artifacts written in it, and the tool results of
     * the list are followed by one note showing the artifacts written in them, each
     * once ({@link #withArtifactsKept}). The results themselves, and every other block, pass through unchanged; a result
     * that reports an error shows no artifact.
     *
     * @param blocks the blocks of a message whose artifacts are not settled
     * @return list of processed blocks
     */
    public List<ContentBlock> processForLLM(List<ContentBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return blocks;
        }
        List<ContentBlock> processed = withArtifactsKept(blocks);
        processed.replaceAll(this::processForLLM);
        return processed;
    }

    /**
     * The blocks of a message as a model is sent them. A message whose artifacts are settled
     * ({@link OutgoingMessage#isArtifactsSettled}) is sent as it stands, its objects written
     * as JSON and nothing added; any other message as {@link #processForLLM(List)} gives it.
     */
    public List<ContentBlock> processForLLM(OutgoingMessage<?> message) {
        if (!message.isArtifactsSettled()) {
            return processForLLM(message.getContentBlocks());
        }
        List<ContentBlock> processed = new ArrayList<>(message.getContentBlocks());
        processed.replaceAll(this::processForLLM);
        return processed;
    }

    /**
     * The blocks of a turn that is being sent, to be kept in place of the given ones: the
     * artifacts the turn shows written into it as notes of their own ({@link #artifactsNote}),
     * so every later rendering shows the turn as it was first sent, whatever the registry
     * holds by then, and whatever shows the stored turn to a person can tell the note from
     * the person's words. An object is followed by a note of its artifacts, and the turn's
     * tool results are followed, after the last of them, by one note of the artifacts written
     * in them. Every given block is kept as it is.
     */
    public List<ContentBlock> withArtifactsKept(List<ContentBlock> blocks) {
        List<ContentBlock> kept = new ArrayList<>();
        Map<String, Artifact> returned = new LinkedHashMap<>();
        int afterResults = 0;
        for (ContentBlock block : blocks) {
            kept.add(block);
            if (block instanceof PojoBlock) {
                List<Artifact> written = writtenAsFields(((JsonBlock)processForLLM(block)).json(), context.getArtifactRegistry());
                if (!written.isEmpty()) {
                    for (Artifact artifact : written) {
                        shown.putIfAbsent(ArtifactRegistry.normalizeToKey(artifact.getArtifactRef()), artifact);
                    }
                    kept.add(artifactsNote(written));
                }
            }
            else if (block instanceof ToolResultBlock result) {
                afterResults = kept.size();
                if (!result.isError()) {
                    for (Artifact artifact : writtenAsFields(result.resultJson(), context.getArtifactRegistry())) {
                        returned.putIfAbsent(ArtifactRegistry.normalizeToKey(artifact.getArtifactRef()), artifact);
                    }
                }
            }
        }
        if (!returned.isEmpty()) {
            returned.forEach(shown::putIfAbsent);
            kept.add(afterResults, artifactsNote(new ArrayList<>(returned.values())));
        }
        return kept;
    }

    /**
     * The given blocks without the artifacts a sent turn shows: every note written by
     * {@link #withArtifactsKept} is left out, and every other block is kept as it is.
     */
    public static List<ContentBlock> withoutShownArtifacts(List<ContentBlock> blocks) {
        List<ContentBlock> without = new ArrayList<>();
        for (ContentBlock block : blocks) {
            if (!isArtifactsNote(block)) {
                without.add(block);
            }
        }
        return without;
    }

    /** Whether the block is a note {@link #withArtifactsKept} wrote, which shows a turn's artifacts. */
    public static boolean isArtifactsNote(ContentBlock block) {
        return block instanceof InfoBlock info && info.text().equals(ARTIFACTS_NOTE);
    }

    /**
     * The note that shows the given artifacts in a turn: {@link #ARTIFACTS_NOTE} for the model,
     * the artifacts as its details, an array of them, each as
     * {@code NucleoJsonSerializer.writeSummarized} writes it, its reference included, and
     * nothing for a person.
     */
    static InfoBlock artifactsNote(List<Artifact> artifacts) {
        StringJoiner details = new StringJoiner(",", "[", "]");
        for (Artifact artifact : artifacts) {
            details.add(NucleoJsonSerializer.writeSummarized(artifact));
        }
        return new InfoBlock(ARTIFACTS_NOTE, details.toString(), null, UserNotificationEvent.Severity.INFO, Instant.now());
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
