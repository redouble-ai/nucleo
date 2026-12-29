/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.registry.*;
import com.fasterxml.jackson.databind.*;

import java.util.*;

/**
 * {@code sub_thinker} as one thinker holds it. A sub-agent takes everything from the
 * thinker that calls it, the ceiling included, so what a call to {@code sub_thinker} can
 * change is what its holder can change:
 * <ul>
 *   <li>held by a thinker bound to a ceiling, its impact is that ceiling, and it stays in
 *       the palette: the sub-agent is sealed with the same ceiling at the submission door
 *       and is offered and may call only the tools within it</li>
 *   <li>held by a thinker nothing binds, its impact is
 *       {@link ToolImpact#IRREVERSIBLE}: the sub-agent can do whatever its holder can</li>
 * </ul>
 *
 * <p>The ceiling is read from the holder at each ask and never kept: a thinker's ceiling
 * is its own or one it inherited, and the inherited one is sealed onto it only when it is
 * dispatched, after this provider was registered. Everything else is
 * {@link ClassToolProvider}'s reading of {@link SubThinker}.
 *
 * @author Andrey Santrosyan
 * @since 0.1.7 (2026-12-15)
 */
final class SubThinkerProvider implements ToolProvider {
    private final AbstractThinker<?, ?> holder;
    private final ClassToolProvider declared;

    SubThinkerProvider(AbstractThinker<?, ?> holder) {
        this.holder = Objects.requireNonNull(holder, "holder");
        this.declared = ClassToolProvider.of(SubThinker.class);
    }

    @Override
    public ToolImpact impact() {
        ToolImpact ceiling = holder.getImpactCeiling();
        return ceiling != null ? ceiling : ToolImpact.IRREVERSIBLE;
    }

    @Override
    public String name() {
        return declared.name();
    }

    @Override
    public ai.redouble.nucleo.prompt.Prompt description() {
        return declared.description();
    }

    @Override
    public List<Dependency> dependencies() {
        return declared.dependencies();
    }

    @Override
    public String schemaJson() {
        return declared.schemaJson();
    }

    @Override
    public ToolWeight weight() {
        return declared.weight();
    }

    @Override
    public String displayName() {
        return declared.displayName();
    }

    @Override
    public String actionVerb() {
        return declared.actionVerb();
    }

    @Override
    public Class<?> inputType() {
        return declared.inputType();
    }

    @Override
    public Class<?> outputType() {
        return declared.outputType();
    }

    @Override
    public String outputSchemaJson() {
        return declared.outputSchemaJson();
    }

    @Override
    public Class<? extends Tool> toolClass() {
        return declared.toolClass();
    }

    @Override
    public Object parseInput(JsonNode raw) throws CorrectableLLMException {
        return declared.parseInput(raw);
    }

    @Override
    public Tool<?, ?> create(Identifiable parent) throws LLMReadableCheckedException {
        return declared.create(parent);
    }

    @Override
    public Map<String, Object> metadata() {
        return declared.metadata();
    }
}
