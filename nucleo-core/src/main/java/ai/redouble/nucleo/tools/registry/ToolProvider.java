/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.registry;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.tools.*;
import com.fasterxml.jackson.databind.*;

import java.util.*;

/**
 * Single abstraction for "a tool the framework can present to an LLM and invoke," and the
 * {@link Capability} a tool is: named in the one name space of tools and skills, described
 * by a {@link ai.redouble.nucleo.prompt.Prompt}, with the capabilities it depends on.
 *
 * <p>Carries everything the thinker pipeline used to extract from a class via reflection:
 * name, description, schema, weight, display metadata, input parsing, and a factory
 * that builds the concrete {@link Tool} instance for a given parent.
 *
 * <p>Two concrete implementations live in this package:
 * <ul>
 *   <li>{@link ClassToolProvider} wraps a {@code Class<? extends Tool>} and reads its
 *       {@link ToolName}, {@link ai.redouble.nucleo.harness.schema.LLMDescription}, {@link Impact},
 *       {@link ai.redouble.nucleo.harness.DisplayName}, {@link ToolWeight} annotations. The native, framework-shipped path.</li>
 *   <li>{@code MCPToolProvider} (in {@code ai.redouble.nucleo.mcp}) wraps an MCP endpoint plus
 *       a tool descriptor, namespaces the name, and routes calls through the MCP client pool.</li>
 * </ul>
 *
 * <p>{@link ToolRegistry} is keyed by {@link #name()} and stores providers, never classes.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-05-08)
 */
public interface ToolProvider extends Capability {

    /** Unique name within a registry, and across tools and skills. Used for LLM-facing tool identity. */
    @Override
    String name();

    /**
     * What the tool does, as the model reads it: a {@link ai.redouble.nucleo.prompt.Prompt},
     * so the deployment's prompt guardrails read it and it carries its content hash. Never
     * null: a tool with no description is refused where it is registered.
     */
    @Override
    ai.redouble.nucleo.prompt.Prompt description();

    /**
     * The capabilities this tool depends on. A class-backed provider reads them from
     * {@link Requires} and {@link Suggests}; a tool an MCP server serves has none of its
     * own. Empty by default: a provider that declares nothing depends on nothing.
     */
    @Override
    default List<Dependency> dependencies() {
        return List.of();
    }

    /** JSON-Schema bytes that go into the {@code ToolDefinitionBlock} schema field. */
    String schemaJson();

    /** Effective weight metadata. */
    ToolWeight weight();

    /** Display name (human-facing UI). Falls back to {@link #name()} when no override. */
    String displayName();

    /** Action verb for status surfacing (e.g. "Searching"). Empty string when unset. */
    String actionVerb();

    /** Input POJO type, used for input-guardrail typing (instanceof matching). */
    Class<?> inputType();

    /**
     * Output POJO type, or null when the provider cannot know it. A class-backed provider
     * reads it off {@code Tool<I,O>}; an MCP-bound provider wraps someone else's tool and
     * has no Java output type, so it answers null.
     *
     * <p>Only the published-schema path consumes this. Nothing model-facing does: a model
     * is told what a tool takes, never what shape comes back, because the answer arrives
     * as a tool result it reads directly.
     */
    default Class<?> outputType() {
        return null;
    }

    /**
     * JSON Schema of {@link #outputType()}, or null when there is no output type. Published
     * as the MCP tool's {@code outputSchema} so a consumer knows what it is receiving.
     */
    default String outputSchemaJson() {
        return null;
    }

    /**
     * Concrete {@link Tool} class produced by {@link #create(Identifiable)}. Used by
     * admission predicates and guardrail registries to test class-assignability without
     * having to instantiate the tool. {@link ClassToolProvider} returns the wrapped class;
     * MCP-bound providers return {@code GenericMCPToolAdapter.class}.
     */
    Class<? extends Tool> toolClass();

    /**
     * Parses LLM-emitted input (already converted to {@link JsonNode} upstream by
     * {@code ThinkingResponseHandler}) into the typed input the tool's {@code execute}
     * expects. Class-based providers convert via the framework JSON serializer and refuse a
     * call that leaves a field the schema marks required null or blank, naming the field;
     * MCP-bound providers wrap the tree as an MCP input envelope without translation.
     *
     * @throws CorrectableLLMException when the LLM produced input the provider cannot parse,
     *     or input missing a required field; the LLM can correct and retry.
     */
    Object parseInput(JsonNode raw) throws CorrectableLLMException;

    /**
     * Builds the {@link Tool} instance for execution. May throw when the underlying
     * resource (e.g. an MCP client) cannot be obtained right now.
     */
    Tool<?, ?> create(Identifiable parent) throws LLMReadableCheckedException;

    /**
     * The impact of invoking this tool: whether it changes nothing, changes something that
     * can be undone, or changes something that cannot. Mirrors the {@link Impact} declaration
     * on the tool class for class-backed providers.
     *
     * <p>Null means that nothing declared one, and it is the correct answer for a provider
     * that cannot know: nothing vouches for the tool of an MCP server. Wherever a rule is
     * enforced an undeclared tool is held to be {@link ToolImpact#IRREVERSIBLE}; null is
     * kept apart from it so that the model and the log are told only what somebody
     * asserted. A provider returns an impact only where something asserted it.
     *
     * <p>The default reads the deprecated {@link #readOnly()}, so a provider written before
     * this method existed keeps its answer.
     *
     * <p>Consumed by {@link ImpactPalette} to bound a thinker's palette by its ceiling.
     *
     * @return the declared impact, or null when none was declared
     * @since 0.1.7
     */
    @SuppressWarnings("removal")
    default ToolImpact impact() {
        return readOnly() ? ToolImpact.READ_ONLY : null;
    }

    /**
     * Whether invoking this tool leaves the environment unchanged.
     *
     * @deprecated override and call {@link #impact()}, which the framework reads. A provider
     *     that overrides this method alone is read as before
     */
    @Deprecated(since = "0.1.7", forRemoval = true)
    default boolean readOnly() {
        return false;
    }

    /**
     * Open extension point for non-essential metadata (icons, categories, cost hints) -
     * the slot through which a host-defined provider carries tool information the
     * framework's own surface does not name. The framework reads nothing from it; a
     * deployment's catalog or UI is its consumer. Defaults to an empty map.
     */
    default Map<String, Object> metadata() {
        return Map.of();
    }
}
