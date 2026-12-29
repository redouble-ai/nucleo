/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation;

import ai.redouble.nucleo.harness.artifacts.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;

import java.io.*;
import java.time.*;
import java.util.*;
import java.util.stream.*;

/**
 * Snapshot of a Message for persistence.
 * Handles both OutgoingMessage and IncomingMessage.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2025-11-15)
 */
public class MessageSnapshot  {
    private String messageType; // "outgoing" or "incoming"
    private String role;
    private String messageId;
    private Instant timestamp;
    private Cacheability cacheability;
    private CompactFrom compactFrom;  // The first level of compaction that may shorten this message; null in a record stored before the mark existed
    private boolean compactable = true;  // What a record stored before the mark existed says in its place: read, never written
    private boolean appAuthored = false;  // Application-injected context on the user channel
    private boolean artifactsSettled = false;  // The blocks are final as to the artifacts the message shows
    // For OutgoingMessage
    private List<ContentBlockSnapshot> contentBlocks;
    private Integer requestedOutputTokens;
    // For IncomingMessage
    private String rawContent;
    private Integer actualOutputTokens;
    public MessageSnapshot() {}
    /**
     * @param registry the registry of the conversation the message belongs to: a prompt
     *                 object is stored with its artifacts as references into it
     */
    public static MessageSnapshot fromMessage(Message message, ArtifactRegistry registry) {
        MessageSnapshot snapshot = new MessageSnapshot();
        snapshot.role = message.getRole();
        snapshot.messageId = message.getMessageId();
        snapshot.timestamp = message.getTimestamp();
        snapshot.cacheability = message.getCacheability();
        snapshot.compactFrom = message.getCompactFrom();
        snapshot.appAuthored = message.isAppAuthored();
        if (message instanceof OutgoingMessage<?> outgoing) {
            snapshot.messageType = "outgoing";
            snapshot.requestedOutputTokens = outgoing.getRequestedOutputTokens();
            snapshot.artifactsSettled = outgoing.isArtifactsSettled();
            // Convert ContentBlocks to snapshots
            snapshot.contentBlocks = outgoing.getContentBlocks().stream()
                .map(block -> ContentBlockSnapshot.fromBlock(block, registry))
                .collect(Collectors.toList());
        } else if (message instanceof IncomingMessage<?> incoming) {
            snapshot.messageType = "incoming";
            snapshot.rawContent = incoming.getRawContent();
            snapshot.actualOutputTokens = incoming.getActualOutputTokens();
            // The assistant's blocks, tool_use among them: the next message's tool_result blocks
            // answer them by id, and a provider refuses a tool_result whose tool_use is not in the
            // previous message, so a restored conversation needs both sides or it cannot continue.
            if (incoming.hasContentBlocks()) {
                snapshot.contentBlocks = incoming.getContentBlocks().stream()
                    .map(block -> ContentBlockSnapshot.fromBlock(block, registry))
                    .collect(Collectors.toList());
            }
        } else {
            throw new IllegalArgumentException("Unknown message type: " + message.getClass());
        }
        return snapshot;
    }
    /**
     * @param knownToolUseIds the tool_use ids present anywhere in the transcript being restored, or
     *                        null to restore every block as stored. A tool_result whose id is absent
     *                        is dropped: the provider refuses the entire conversation over one such
     *                        orphan, so keeping it would make the conversation unanswerable rather
     *                        than merely incomplete.
     * @param registry        the restored registry of the conversation: a prompt object's
     *                        artifacts are taken from it by their references
     */
    public Message toMessage(ResponseHandler<?> responseHandler, Set<String> knownToolUseIds, ArtifactRegistry registry) {
        if ("outgoing".equals(messageType)) {
            OutgoingMessage<?> message = new OutgoingMessage<>(responseHandler);
            message.setRole(role);
            message.setMessageId(messageId);
            message.setTimestamp(timestamp);
            message.setCacheability(cacheability);
            message.setCompactFrom(restoredMark());
            message.setAppAuthored(appAuthored);
            message.setArtifactsSettled(artifactsSettled);
            message.setRequestedOutputTokens(requestedOutputTokens);
            // Reconstruct content blocks
            if (contentBlocks != null) {
                for (ContentBlockSnapshot blockSnapshot : contentBlocks) {
                    ContentBlock block = blockSnapshot.toBlock(registry);
                    // Add blocks based on type
                    switch (block) {
                        case TextBlock tb -> message.addText(tb.text());
                        case JsonBlock jb -> {
                            // A JSON block restores as text; the model reads the two the same way
                            message.addText(jb.json());
                        }
                        case PojoBlock pb -> message.addPojo(pb.pojo());
                        case ToolDefinitionBlock td -> message.addToolDefinition(td);
                        case ImageBlock ib -> {
                            try {
                                // Convert base64 back to InputStream
                                byte[] imageBytes = Base64.getDecoder().decode(ib.base64());
                                ByteArrayInputStream stream = new ByteArrayInputStream(imageBytes);
                                message.addImage(stream, ib.mimeType(), ib.description());
                            } catch (IOException e) {
                                // Should not happen with ByteArrayInputStream
                                throw new RuntimeException("Failed to restore image block", e);
                            }
                        }
                        case FileBlock fb -> {
                            try {
                                // Convert base64 back to InputStream
                                byte[] fileBytes = Base64.getDecoder().decode(fb.base64());
                                ByteArrayInputStream stream = new ByteArrayInputStream(fileBytes);
                                message.addFile(stream, fb.mimeType(), fb.filename());
                            } catch (IOException e) {
                                // Should not happen with ByteArrayInputStream
                                throw new RuntimeException("Failed to restore file block", e);
                            }
                        }
                        case ToolUseBlock tu -> {
                        }
                        case ToolResultBlock tr -> {
                            if (knownToolUseIds == null || knownToolUseIds.contains(tr.toolUseId())) {
                                message.addToolResult(tr.toolUseId(), tr.resultJson(), tr.isError());
                            }
                        }
                        case ThinkingBlock th -> {
                            // Thinking blocks only appear on incoming (assistant) messages; outgoing never carries them.
                        }
                        case RedactedThinkingBlock rt -> {
                            // Same as ThinkingBlock: outgoing-only path, ignore.
                        }
                        // a skill admitted after the first call is carried by its turn, and the restored turn carries it again
                        case SkillBlock sb -> message.addBlocks(List.of(sb));
                        // and so does a reply format first asked for after the first call
                        case ReplyFormatBlock format -> message.addBlocks(List.of(format));
                        case InfoBlock info -> message.addInfo(info);
                    }
                }
            }
            return message;
        } else if ("incoming".equals(messageType)) {
            IncomingMessage<?> message = new IncomingMessage<>(responseHandler);
            message.setMessageId(messageId);
            message.setTimestamp(timestamp);
            message.setCacheability(cacheability);
            message.setCompactFrom(restoredMark());
            message.overwriteRawContent(rawContent);
            message.setActualOutputTokens(actualOutputTokens);
            // Restored so the tool_use blocks are present for the tool_result blocks that follow.
            // A snapshot that carries no blocks restores as text alone.
            if (contentBlocks != null && !contentBlocks.isEmpty()) {
                message.setContentBlocks(contentBlocks.stream()
                        .map(blockSnapshot -> blockSnapshot.toBlock(registry))
                        .collect(Collectors.toList()));
            }
            return message;
        } else {
            throw new IllegalStateException("Unknown message type: " + messageType);
        }
    }
    // Getters and setters
    public String getMessageType() {
        return messageType;
    }
    public void setMessageType(String messageType) {
        this.messageType = messageType;
    }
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
    public Cacheability getCacheability() {
        return cacheability;
    }
    public void setCacheability(Cacheability cacheability) {
        this.cacheability = cacheability;
    }
    /**
     * Reads the boolean a stored conversation carries in place of a {@link Cacheability}: {@code true}
     * asked for a breakpoint on the message while the provider's allowance lasted, which is
     * {@link Cacheability#PREFERRED}; {@code false} stated nothing. It is never read as
     * {@link Cacheability#ALWAYS}: that value is only ever an engineer's explicit statement, and
     * a stored conversation holding many flagged messages must stay sendable. There is no
     * getter, so the boolean is never written again.
     *
     * @deprecated read only for conversations a release before 0.1.3 stored; removed no later
     *             than 1.0, after which such a conversation loads with no cacheability stated
     */
    @Deprecated(since = "0.1.3", forRemoval = true)
    public void setEnableCache(boolean enableCache) {
        if (enableCache) {
            this.cacheability = Cacheability.PREFERRED;
        }
    }
    public CompactFrom getCompactFrom() {
        return compactFrom;
    }
    public void setCompactFrom(CompactFrom compactFrom) {
        this.compactFrom = compactFrom;
    }
    /**
     * Reads the yes or no a record stored before the mark existed carries in its place. It has
     * no getter, so it is never written.
     */
    public void setCompactable(boolean compactable) {
        this.compactable = compactable;
    }
    /**
     * The mark of the restored message: the stored one, or for a record stored before the
     * mark existed, what its yes or no meant: "no" was what a person's words carried
     * ({@link ConversationContext#OF_AN_UTTERANCE}), "yes" was a message nobody marked.
     */
    private CompactFrom restoredMark() {
        if (compactFrom != null) {
            return compactFrom;
        }
        return compactable ? CompactFrom.LIGHT : ConversationContext.OF_AN_UTTERANCE;
    }
    public boolean isAppAuthored() {
        return appAuthored;
    }
    public void setAppAuthored(boolean appAuthored) {
        this.appAuthored = appAuthored;
    }
    public boolean isArtifactsSettled() {
        return artifactsSettled;
    }
    public void setArtifactsSettled(boolean artifactsSettled) {
        this.artifactsSettled = artifactsSettled;
    }
    public List<ContentBlockSnapshot> getContentBlocks() {
        return contentBlocks;
    }
    public void setContentBlocks(List<ContentBlockSnapshot> contentBlocks) {
        this.contentBlocks = contentBlocks;
    }
    public Integer getRequestedOutputTokens() {
        return requestedOutputTokens;
    }
    public void setRequestedOutputTokens(Integer requestedOutputTokens) {
        this.requestedOutputTokens = requestedOutputTokens;
    }
    public String getRawContent() {
        return rawContent;
    }
    public void setRawContent(String rawContent) {
        this.rawContent = rawContent;
    }
    public Integer getActualOutputTokens() {
        return actualOutputTokens;
    }
    public void setActualOutputTokens(Integer actualOutputTokens) {
        this.actualOutputTokens = actualOutputTokens;
    }
}