/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation;

import ai.redouble.nucleo.events.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.prompt.skill.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;

import java.time.*;
import java.util.*;

/**
 * Data classes for storing multimodal content in messages.
 * These blocks store content separately, allowing each LLM client
 * to format them according to their API requirements.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2025-10-20)
 */
public class ContentBlocks {
    /**
     * Base interface for all content blocks.
     * Sealed to ensure exhaustive pattern matching.
     */
    public sealed interface ContentBlock
        permits TextBlock, PojoBlock, JsonBlock, ToolDefinitionBlock, ImageBlock, FileBlock, ToolUseBlock, ToolResultBlock, ThinkingBlock, RedactedThinkingBlock, SkillBlock, ReplyFormatBlock, InfoBlock {}
    /**
     * Plain text content.
     *
     * @param text The text content
     */
    public record TextBlock(String text) implements ContentBlock {}
    /**
     * Structured data that needs provider-specific formatting.
     * For example, Anthropic wraps JSON in code blocks while OpenAI uses raw JSON.
     *
     * @param pojo The object to be serialized
     */
    public record PojoBlock(Object pojo) implements ContentBlock {}
    /**
     * Raw JSON content that needs provider-specific formatting.
     * This is the base block for JSON data - PojoBlock delegates to this.
     *
     * @param json The raw JSON string
     */
    public record JsonBlock(String json) implements ContentBlock {}
    /**
     * Tool definition with schema for LLM tool calling.
     * Contains the tool name, description, and standard JSON Schema for parameters.
     * A definition is its own {@link DeclaredTool}, so pre-built and restored
     * definitions declare into a conversation directly.
     *
     * @param name The tool name
     * @param description The tool description
     * @param schemaJson standard JSON Schema (type/properties/required) for tool parameters
     */
    public record ToolDefinitionBlock(String name, String description, String schemaJson) implements ContentBlock, DeclaredTool {
        @Override
        public ToolDefinitionBlock definition() {
            return this;
        }
    }
    /**
     * Represents an image to be sent to the LLM.
     * The image data is stored as base64-encoded string. A block without its payload is
     * malformed and refused at construction, so nothing downstream meets one.
     *
     * @param base64 The base64-encoded image data, required
     * @param mimeType The MIME type of the image (e.g., "image/png", "image/jpeg")
     * @param description Optional description of the image for context
     */
    public record ImageBlock(String base64, String mimeType, String description) implements ContentBlock {
        public ImageBlock {
            if (base64 == null) {
                throw new IllegalArgumentException("ImageBlock requires its base64 payload");
            }
        }
    }
    /**
     * Represents a file (like PDF) to be sent to the LLM.
     * The file data is stored as base64-encoded string. A block without its payload is
     * malformed and refused at construction, so nothing downstream meets one.
     *
     * @param base64 The base64-encoded file data, required
     * @param mimeType The MIME type of the file (e.g., "application/pdf")
     * @param filename The original filename
     */
    public record FileBlock(String base64, String mimeType, String filename) implements ContentBlock {
        public FileBlock {
            if (base64 == null) {
                throw new IllegalArgumentException("FileBlock requires its base64 payload");
            }
        }
    }

    /**
     * Represents a tool invocation from the LLM.
     * When the LLM decides to call a tool, it provides the tool name,
     * a unique invocation ID, and the input parameters as JSON.
     *
     * <p>A model with no tool channel writes its call inside its text, and the call is parsed
     * out of that text. Such a call is recorded as a block too, with {@code fromText} set,
     * so that a conversation has one shape for every model: whatever walks it by its blocks
     * finds every call. The turn's text already holds the call, so a block that came from
     * text is never sent to a model and counts no tokens.
     *
     * @param toolUseId Unique identifier for this tool invocation: the provider's, or the one
     *                  minted for a call parsed out of text
     * @param toolName Name of the tool to invoke
     * @param inputJson Tool input parameters as JSON string
     * @param fromText Whether the call was parsed out of the turn's own text
     */
    public record ToolUseBlock(String toolUseId, String toolName, String inputJson, boolean fromText) implements ContentBlock {
        /** A call the provider returned as a block of its own. */
        public ToolUseBlock(String toolUseId, String toolName, String inputJson) {
            this(toolUseId, toolName, inputJson, false);
        }
    }

    /**
     * Represents the result of a tool execution being sent back to the LLM.
     * Links to the original tool invocation via toolUseId.
     *
     * @param toolUseId Reference to the ToolUseBlock that requested this
     * @param resultJson Tool output as JSON string; after LIGHT compaction, the summary prose that
     *                   replaced it inside this same block, so the id and the pairing with the call survive
     * @param isError Whether this result represents an error
     * @param summarized Whether {@code resultJson} is the summary a compaction wrote in place of the
     *                   tool's output; a later compaction leaves such a result as it is
     */
    public record ToolResultBlock(String toolUseId, String resultJson, boolean isError, boolean summarized) implements ContentBlock {
        /** A result as its tool returned it. */
        public ToolResultBlock(String toolUseId, String resultJson, boolean isError) {
            this(toolUseId, resultJson, isError, false);
        }
    }

    /**
     * Anthropic extended / adaptive thinking block. {@code text} carries the model's
     * readable reasoning (populated only when the request asked for it: EXTENDED models
     * return text by default; ADAPTIVE models require {@code display: "summarized"}).
     * {@code signature} is an opaque token that Anthropic requires be echoed back verbatim
     * when the block appears in a later turn's assistant history, or the request will 400.
     *
     * @param text readable thinking text, may be empty string but never null
     * @param signature opaque round-trip token
     */
    public record ThinkingBlock(String text, String signature) implements ContentBlock {}

    /**
     * Anthropic-redacted thinking block. The model produced reasoning that policy hid from
     * the caller; {@code data} is the opaque payload we must replay verbatim on later turns.
     * There is no readable text.
     *
     * @param data opaque round-trip payload
     */
    public record RedactedThinkingBlock(String data) implements ContentBlock {}

    /**
     * A skill admitted after the conversation's first call, carried by the turn it was
     * admitted in. A skill admitted before the first call is no block: it lives on
     * {@code ConversationContext.loadedSkills} and the provider's client writes it into the
     * system prompt. The Anthropic client sends the block as a system message after its turn
     * for a model that takes one there; every other client sends it as text of the turn.
     *
     * @param skill the admitted skill bundle
     */
    public record SkillBlock(Skill skill) implements ContentBlock {}

    /**
     * A reply format first asked for after the conversation's first call, carried by the turn
     * that asks for it. A format asked for at the first call is no block: its definition is
     * system content. The message holds the block with the format's name alone; a rendering
     * of the conversation hands a client the block with the definition written for the model
     * the rendering is for. Every client sends it as text of the turn, where it stands before
     * the turn's reply line, which says the format is defined above.
     *
     * @param name the format's name, its identity in the conversation
     * @param definition the definition's text in a rendering; null in a stored message
     */
    public record ReplyFormatBlock(String name, String definition) implements ContentBlock {}

    /**
     * A note the runtime or the application adds to a user turn for the model to read, which
     * no person typed: that an attempt ended without an answer, that a reply did not parse,
     * that further tools are available. It keeps its own type in a stored conversation, so
     * whatever shows that conversation to a person can tell the note from the person's words.
     *
     * <p>A person and the model read different text. {@code text} is written for the model
     * and is always there; {@code humanText} is what a person may be shown in its place, and
     * is null for a note that is the model's business alone. The model is sent the note as a
     * JSON object ({@link #toJsonNode}) holding its type, severity, time and {@code text},
     * then {@code details} when the note has any, and never {@code humanText}.
     *
     * <p>{@code details} is what a note says better as structure than as a sentence: an
     * example, a list of names. It is the text of a JSON value, and the model reads it as
     * that value, nested in the note's object and escaped nowhere.
     *
     * @param text what the model reads; the block does not police it
     * @param detailsJson what the note states as structure, as the text of a JSON value; null for a note of words alone
     * @param humanText what a person is shown, null when a person is shown nothing
     * @param severity how a person's text is to be read; never null
     * @param timestamp when the note was added to the conversation; never null
     */
    public record InfoBlock(String text, String detailsJson, String humanText, UserNotificationEvent.Severity severity, Instant timestamp) implements ContentBlock {
        public InfoBlock {
            Objects.requireNonNull(severity, "an info block states its severity");
            Objects.requireNonNull(timestamp, "an info block states when it was added");
        }

        /** The JSON object the model is sent for this note, as text. */
        public String modelJson() {
            return toJsonNode(this).toString();
        }
    }

    /**
     * Serializes a content block to a JSON node with a type discriminator.
     * JSON string fields (JsonBlock.json, ToolUseBlock.inputJson, etc.) are parsed
     * into the tree so the entire document is navigable without double-escaping.
     *
     * @param block the content block to serialize
     * @return an ObjectNode representing the block
     */
    public static ObjectNode toJsonNode(ContentBlock block) {
        ObjectNode node = NucleoJsonSerializer.createObjectNode();
        switch (block) {
            case TextBlock tb -> {
                node.put("type", "text");
                node.put("text", tb.text());
            }
            case PojoBlock pb -> {
                node.put("type", "pojo");
                node.set("json", parseJsonString(NucleoJsonSerializer.writeSummarized(pb.pojo())));
            }
            case JsonBlock jb -> {
                node.put("type", "json");
                node.set("json", parseJsonString(jb.json()));
            }
            case ToolDefinitionBlock td -> {
                node.put("type", "tool_definition");
                node.put("name", td.name());
                node.put("description", td.description());
                if (td.schemaJson() != null) {
                    node.set("schema", parseJsonString(td.schemaJson()));
                }
            }
            case ImageBlock ib -> {
                node.put("type", "image");
                node.put("mimeType", ib.mimeType());
                if (ib.description() != null) {
                    node.put("description", ib.description());
                }
                node.put("base64", ib.base64());
            }
            case FileBlock fb -> {
                node.put("type", "file");
                node.put("mimeType", fb.mimeType());
                node.put("filename", fb.filename());
                node.put("base64", fb.base64());
            }
            case ToolUseBlock tu -> {
                node.put("type", "tool_use");
                node.put("toolUseId", tu.toolUseId());
                node.put("toolName", tu.toolName());
                node.set("input", parseJsonString(tu.inputJson()));
                if (tu.fromText()) {
                    node.put("fromText", true);
                }
            }
            case ToolResultBlock tr -> {
                node.put("type", "tool_result");
                node.put("toolUseId", tr.toolUseId());
                node.put("isError", tr.isError());
                node.set("result", parseJsonString(tr.resultJson()));
            }
            case ThinkingBlock th -> {
                node.put("type", "thinking");
                node.put("text", th.text());
                node.put("signature", th.signature());
            }
            case RedactedThinkingBlock rt -> {
                node.put("type", "redacted_thinking");
                node.put("data", rt.data());
            }
            case SkillBlock sb -> {
                node.put("type", "skill");
                node.put("name", sb.skill().name());
                node.set("skill", parseJsonString(NucleoJsonSerializer.writeSummarized(sb.skill())));
            }
            case ReplyFormatBlock format -> {
                node.put("type", "reply_format");
                node.put("name", format.name());
                if (format.definition() != null) {
                    node.put("definition", format.definition());
                }
            }
            case InfoBlock ib -> {
                // what the model is sent, in this order: a later request's cached prefix holds these bytes
                node.put("type", "info");
                node.put("severity", ib.severity().name());
                node.put("timestamp", ib.timestamp().toString());
                node.put("text", ib.text());
                if (ib.detailsJson() != null) {
                    node.set("details", parseJsonString(ib.detailsJson()));
                }
            }
        }
        return node;
    }

    /**
     * Serializes a list of content blocks to a JSON array string.
     *
     * @param blocks the content blocks to serialize
     * @return JSON array string
     */
    public static String toJson(List<ContentBlock> blocks) {
        ArrayNode array = NucleoJsonSerializer.createArrayNode();
        for (ContentBlock block : blocks) {
            array.add(toJsonNode(block));
        }
        return array.toString();
    }

    /**
     * Parses a JSON string into a JsonNode for embedding in the tree.
     * If the string is not valid JSON, wraps it as a text value node.
     */
    private static JsonNode parseJsonString(String json) {
        if (json == null) {
            return NullNode.getInstance();
        }
        try {
            return NucleoJsonSerializer.readTree(json);
        }
        catch (Exception e) {
            // Not valid JSON - embed as raw text
            return TextNode.valueOf(json);
        }
    }
}