/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation;

import ai.redouble.nucleo.harness.artifacts.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;

import java.io.*;
import java.nio.charset.*;
import java.time.*;
import java.util.*;

/**
 * Concrete outgoing message class for sending content to LLMs.
 * <p>
 * Content is stored as structured blocks (TextBlock, PojoBlock, ImageBlock, FileBlock)
 * allowing LLM clients to format them according to their API requirements.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2025-09-21)
 */
public class OutgoingMessage<T> implements Message, Serializable {
    private String messageId;
    private Instant timestamp;
    protected Cacheability cacheability;
    protected transient ResponseHandler<T> responseHandler;
    private String role = "user";
    private final List<ContentBlock> contentBlocks = new ArrayList<>();
    private transient String cachedRawContent = null;
    // The per-call output override: the first layer of ConversationContext.resolveOutputBudget,
    // and through outputReserve both the wire max_tokens and the reservation, so the two sides
    // of the boundary cannot drift apart.
    private Integer requestedOutputTokens;
    private boolean compactable = true;  // Whether this message can be compacted
    private boolean appAuthored = false;  // Application-injected context on the user channel, not a human utterance
    // The blocks are final as to artifacts: written in when the message was first sent, or removed by a compaction
    private boolean artifactsSettled = false;
    // A turn a model answered before the conversation was saved: restored without its handler, it is still a turn that asked for a reply
    private boolean answeredBeforeRestore = false;

    public OutgoingMessage(ResponseHandler<T> responseHandler) {
        this.responseHandler = responseHandler;
    }

    /**
     * A user turn with no handler yet: what {@link ConversationContext#pendingTurn()} opens for
     * blocks to be added to, the handler arriving with the ask
     * ({@link ConversationContext#setResponseHandler}). A turn is sent only once it has one.
     */
    public OutgoingMessage() {
    }

    // Core metadata methods
    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public String getMessageId() {
        return messageId;
    }

    public void setMessageId(String messageId) {
        this.messageId = messageId;
    }

    public Instant getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(Instant timestamp) {
        this.timestamp = timestamp;
    }

    // Response handler methods
    public ResponseHandler<T> getResponseHandler() {
        return responseHandler;
    }

    /** The handler the answer to this turn is parsed with; the last one set is the one that parses. */
    public void setResponseHandler(ResponseHandler<T> handler) {
        this.responseHandler = handler;
    }

    /**
     * True for a restored turn that a model had answered before the save. Its handler is not
     * restored, since nothing is parsed with it again, and it is rendered as the asking turn
     * it was: with the reply line of the handler the conversation is asked with now.
     */
    public boolean isAnsweredBeforeRestore() {
        return answeredBeforeRestore;
    }

    public void setAnsweredBeforeRestore(boolean answeredBeforeRestore) {
        this.answeredBeforeRestore = answeredBeforeRestore;
    }

    /**
     * Checks if this message has been dehydrated (ResponseHandler is null).
     * This typically happens after serialization and deserialization.
     */
    public boolean isDehydrated() {
        return responseHandler == null;
    }

    /**
     * Rehydrates this message by providing a new ResponseHandler.
     * Use this to restore parsing functionality after deserialization.
     */
    public void rehydrate(ResponseHandler<T> handler) {
        this.responseHandler = handler;
    }

    // Cache control
    public Cacheability getCacheability() {
        return cacheability;
    }

    public void setCacheability(Cacheability cacheability) {
        this.cacheability = cacheability;
    }

    // Content addition methods

    /** Adds a text block; null or blank text is skipped - an empty block is not content. */
    public void addText(String text) {
        if (text != null && !text.trim().isEmpty()) {
            contentBlocks.add(new TextBlock(text));
            cachedRawContent = null;

        }
    }

    public void addPojo(Object pojo) {
        if (pojo != null) {
            contentBlocks.add(new PojoBlock(pojo));
            cachedRawContent = null;

        }
    }

    public void addToolDefinition(ToolDefinitionBlock tool) {
        if (tool != null) {
            contentBlocks.add(tool);
            cachedRawContent = null;
        }
    }

    /**
     * Adds a note that is ready: one the conversation made ({@link ConversationContext#addInfo})
     * or one read back from storage. Nothing outside the package puts a note into a message.
     */
    void addInfo(InfoBlock info) {
        contentBlocks.add(Objects.requireNonNull(info));
        cachedRawContent = null;
    }

    /** The framework's own blocks, the legend and a tool announcement, appended by the conversation's render. */
    void addBlocks(List<ContentBlock> blocks) {
        contentBlocks.addAll(blocks);
        cachedRawContent = null;
    }

    public void addImage(InputStream imageStream, String mimeType, String description) throws IOException {
        if (imageStream != null) {
            byte[] imageBytes = imageStream.readAllBytes();
            String base64 = Base64.getEncoder().encodeToString(imageBytes);
            ImageBlock block = new ImageBlock(base64, mimeType, description);
            contentBlocks.add(block);
            cachedRawContent = null;
        }
    }

    public void addFile(InputStream fileStream, String mimeType, String filename) throws IOException {
        if (fileStream != null) {
            if (mimeType != null && mimeType.startsWith("text/")) {
                String text = new String(fileStream.readAllBytes(), StandardCharsets.UTF_8);
                StringBuilder fileContent = new StringBuilder();
                fileContent.append("File '").append(filename).append("':\n");
                fileContent.append(text);
                addText(fileContent.toString());
            }
            else {
                byte[] fileBytes = fileStream.readAllBytes();
                String base64 = Base64.getEncoder().encodeToString(fileBytes);
                FileBlock block = new FileBlock(base64, mimeType, filename);
                contentBlocks.add(block);
                cachedRawContent = null;
            }
        }
    }

    public void addError(Throwable error) {
        if (error != null) {
            StringWriter sw = new StringWriter();
            error.printStackTrace(new PrintWriter(sw));
            StringBuilder errorContent = new StringBuilder();
            errorContent.append("Error: ").append(error.getMessage());
            errorContent.append("\n").append(sw);
            addText(errorContent.toString());
        }
    }

    public void addToolResult(String toolUseId, String resultJson, boolean isError) {
        if (toolUseId != null && resultJson != null) {
            contentBlocks.add(new ToolResultBlock(toolUseId, resultJson, isError));
            cachedRawContent = null;
        }
    }

    // Content retrieval methods

    /**
     * Gets all content blocks in the order they were added.
     * Clients can iterate these blocks and format according to their API requirements.
     */
    public List<ContentBlock> getContentBlocks() {
        return Collections.unmodifiableList(contentBlocks);
    }

    /**
     * Puts the given blocks in place of this message's. The conversation does this once, as
     * the message is first sent, to write the artifacts the message shows into it.
     */
    void replaceContentBlocks(List<ContentBlock> blocks) {
        List<ContentBlock> replacement = new ArrayList<>(blocks);
        contentBlocks.clear();
        contentBlocks.addAll(replacement);
        cachedRawContent = null;
    }

    public String getRawContent() {
        if (cachedRawContent == null) {
            StringBuilder sb = new StringBuilder();
            boolean first = true;
            for (ContentBlock block : contentBlocks) {
                if (!first && !(block instanceof ImageBlock) && !(block instanceof FileBlock)) {
                    sb.append("\n\n");
                }
                first = false;
                switch (block) {
                case TextBlock tb -> sb.append(tb.text());
                case PojoBlock pb -> {
                    if (pb.pojo() instanceof Artifact ap
                            && ap instanceof ai.redouble.nucleo.harness.artifacts.AbstractArtifact aa
                            && aa.hasReference()) {
                        sb.append("{\"@ref\":\"").append(aa.getArtifactRef()).append("\"}");
                    } else {
                        sb.append(ai.redouble.nucleo.harness.schema.NucleoJsonSerializer.writeSummarized(pb.pojo()));
                    }
                }
                case JsonBlock jb -> sb.append(jb.json());
                case ToolDefinitionBlock td ->
                    sb.append(ai.redouble.nucleo.harness.llm.encode.ToolDefinitionBlockEncoder.renderText(td));
                case ImageBlock ib -> {
                    if (ib.description() != null) {
                        sb.append("[Image: ").append(ib.description()).append("]");
                    }
                }
                case FileBlock fb -> {
                    sb.append("[File: ").append(fb.filename()).append("]");
                }
                case ToolUseBlock tu -> {
                    sb.append("[Tool Use: ").append(tu.toolName()).append(" (").append(tu.toolUseId()).append(")]");
                }
                case ToolResultBlock tr -> {
                    sb.append("[Tool Result: ").append(tr.toolUseId()).append("]");
                }
                case ThinkingBlock th -> {
                    // Thinking blocks are assistant-only. If an outgoing ever carries one, render a placeholder.
                    sb.append("[Thinking]");
                }
                case RedactedThinkingBlock rt -> {
                    sb.append("[Redacted Thinking]");
                }
                case SkillBlock sb2 -> {
                    sb.append("[Skill: ").append(sb2.skill().name()).append("]");
                }
                case ReplyFormatBlock format -> {
                    sb.append("[Reply format: ").append(format.name()).append("]");
                }
                case InfoBlock info -> {
                    // a placeholder, as for every block that is no words of the turn: the note's text is the model's to read
                    sb.append("[Info: ").append(info.severity()).append("]");
                }
                }
            }
            cachedRawContent = sb.toString();
        }
        return cachedRawContent;
    }

    // Multimodal content getters
    public List<ImageBlock> getImageBlocks() {
        return contentBlocks.stream().filter(ImageBlock.class::isInstance).map(ImageBlock.class::cast).toList();
    }

    public List<FileBlock> getFileBlocks() {
        return contentBlocks.stream().filter(FileBlock.class::isInstance).map(FileBlock.class::cast).toList();
    }

    /**
     * Creates an incoming message for the response to this outgoing message.
     */
    public IncomingMessage<T> createIncomingMessage() {
        return new IncomingMessage<>(responseHandler);
    }

    /**
     * A new message carrying the given blocks and everything else this one has: id, timestamp,
     * role, cache flag, requested output, compactability, authorship and the response handler.
     * Compaction builds a message's shrunken form this way, because blocks are immutable records
     * and the block list is not exposed for editing.
     */
    public static <T> OutgoingMessage<T> copyWithBlocks(OutgoingMessage<T> original, List<ContentBlock> blocks) {
        OutgoingMessage<T> copy = new OutgoingMessage<>(original.responseHandler);
        copy.messageId = original.messageId;
        copy.timestamp = original.timestamp;
        copy.cacheability = original.cacheability;
        copy.role = original.role;
        copy.requestedOutputTokens = original.requestedOutputTokens;
        copy.compactable = original.compactable;
        copy.appAuthored = original.appAuthored;
        copy.artifactsSettled = original.artifactsSettled;
        copy.contentBlocks.addAll(blocks);
        return copy;
    }

    /** The per-call output override, or null when this message declares none. */
    @Override
    public Integer getRequestedOutputTokens() {
        return requestedOutputTokens;
    }

    /**
     * Sets the output token budget for this call: the first layer of
     * {@link ConversationContext#resolveOutputBudget()}, which
     * {@link ConversationContext#outputReserve(ai.redouble.nucleo.harness.models.ModelSpec)} carries
     * to both the wire {@code max_tokens} and the reservation
     * ({@link ai.redouble.nucleo.tools.thinking.LLMCall#getRequirements()}), so the response is
     * capped upstream and the same tokens are pre-debited locally.
     */
    public void setRequestedOutputTokens(Integer tokens) {
        this.requestedOutputTokens = tokens;
    }

    /**
     * Checks if this message can be compacted during context window management.
     * Non-compactable messages (like user inputs and final answers) are preserved verbatim.
     *
     * @return true if compactable, false to preserve verbatim
     */
    @Override
    public boolean isCompactable() {
        return compactable;
    }

    /**
     * Sets whether this message can be compacted.
     * Set to false for user messages and final assistant answers that should be preserved.
     *
     * @param compactable true if compactable, false to preserve verbatim
     */
    @Override
    public void setCompactable(boolean compactable) {
        this.compactable = compactable;
    }

    @Override
    public boolean isAppAuthored() {
        return appAuthored;
    }

    @Override
    public void setAppAuthored(boolean appAuthored) {
        this.appAuthored = appAuthored;
    }

    /**
     * Whether this message's blocks are final as to the artifacts it shows: they were written
     * into it as a text block when it was first sent, or a compaction removed them. A
     * rendering adds no artifact to such a message, whatever the registry holds.
     */
    public boolean isArtifactsSettled() {
        return artifactsSettled;
    }

    public void setArtifactsSettled(boolean artifactsSettled) {
        this.artifactsSettled = artifactsSettled;
    }
}