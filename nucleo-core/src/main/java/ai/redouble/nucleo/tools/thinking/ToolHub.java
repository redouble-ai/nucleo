/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.thinking;

import ai.redouble.nucleo.guardrails.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.prompt.skill.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.registry.*;
import ai.redouble.nucleo.tools.sommelier.*;
import org.reflections.*;
import org.reflections.scanners.*;
import org.reflections.util.*;
import org.slf4j.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * Central registry of {@link ToolProvider} availability and admission rules.
 *
 * <p>ToolHub is a system-wide singleton that manages:
 * <ul>
 *   <li><b>System-wide tools</b> - available to all thinkers (artifact tools, etc.).</li>
 *   <li><b>Compatible providers per thinker class</b> - resolved from {@link ToolSelector}
 *       declarations, cached per thinker class on first instance.</li>
 *   <li><b>Package scanning</b> - finds {@link Tool} subclasses with {@code @ToolName} in
 *       a package, wraps them as {@link ClassToolProvider}, cached forever.</li>
 *   <li><b>Admission rules</b> - {@code (thinkerClass, providerPredicate, guardrailClass)}
 *       triples for lazy admission. Predicates use {@link ToolProvider#toolClass()} so
 *       admission lookup never instantiates a tool.</li>
 *   <li><b>Compatible skills per thinker class</b> and <b>skill admission rules</b> - the
 *       same two mechanisms over {@link Skill}s: resolved from {@link SkillSelector}
 *       declarations, cached per thinker class, admitted through {@code request_skill}
 *       under {@code (thinkerClass, skillPredicate, guardrailClass)} rules. One hub, two
 *       catalogs.</li>
 *   <li><b>The sommelier</b> - the {@link Sommelier} that names the tools serving a need
 *       for a thinker whose catalog is too long to list. {@link ModelDrivenSommelier} unless the
 *       deployment sets another.</li>
 * </ul>
 *
 * <p><b>A sub-agent is granted at most what its parent would be.</b> A request from a
 * {@link SubThinker} is judged as the thinker that started it first, by that thinker's own
 * instance and class and up the whole chain of sub-agents, and then as the sub-agent
 * itself; it is granted only when every judgement passes. A tool the parent holds needs no
 * grant to the parent. The guardrails that judge a request as the parent run as the
 * parent's children, so they are recorded under the parent and their cost is the parent's;
 * the log names the sub-agent that asked. An admission rule's factory and guardrail may
 * therefore run for one thinker from several threads at once, its own and its sub-agents'.
 * Inside a running job the parent must still be running, or the grant is refused.
 *
 * <p>The rules registered here run when a tool or a skill is asked for, and at no other
 * time: a call to a tool a thinker already holds meets only the admission guardrails the
 * tool declares itself.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-03-14)
 */
public class ToolHub {
    private static final Logger log = LoggerFactory.getLogger(ToolHub.class);

    private static final ToolHub INSTANCE = new ToolHub();

    private final List<Class<? extends Tool>> systemWideTools = new CopyOnWriteArrayList<>();
    private final Map<String, List<ToolProvider>> packageCache = new ConcurrentHashMap<>();
    private final Map<Class<? extends Thinker>, Set<ToolProvider>> thinkerToolCache = new ConcurrentHashMap<>();
    private final List<AdmissionEntry<ToolProvider>> admissionRules = new CopyOnWriteArrayList<>();
    private final Map<Class<? extends Thinker>, Set<Skill>> thinkerSkillCache = new ConcurrentHashMap<>();
    private final List<AdmissionEntry<Skill>> skillAdmissionRules = new CopyOnWriteArrayList<>();
    private volatile Sommelier sommelier = new ModelDrivenSommelier();

    /**
     * Admission rule entry over a catalog member (a {@link ToolProvider} or a {@link Skill}).
     * {@code thinkerClass == null} matches all thinkers; {@code predicate == null} matches
     * every member. The factory receives the requesting thinker as the guardrail's parent -
     * no reflective construction.
     */
    record AdmissionEntry<T>(
            Class<? extends Thinker> thinkerClass,
            Predicate<T> predicate,
            Function<Identifiable, AdmissionGuardrail> guardrailFactory) {
    }

    private ToolHub() {
    }

    public static ToolHub getInstance() {
        return INSTANCE;
    }

    // --- System-wide tools ---

    /**
     * Register a tool available to all thinkers.
     */
    public void registerSystemWideTool(Class<? extends Tool> toolClass) {
        systemWideTools.add(toolClass);
    }

    /**
     * Get all system-wide tools.
     */
    public List<Class<? extends Tool>> getSystemWideTools() {
        return Collections.unmodifiableList(systemWideTools);
    }

    /**
     * Check whether a tool name resolves to a known provider anywhere ToolHub has seen
     * one: system-wide tools, cached package scans, or per-thinker compatibility sets.
     *
     * <p>Used by {@code SchemaConformanceGuardrail} to warn about Skills that depend on
     * tools unknown to the running process, and by {@code SkillRegistry} to keep a skill
     * off a tool's name.
     */
    public boolean isKnownTool(String toolName) {
        return toolName != null && !toolName.isEmpty() && findKnownTool(toolName) != null;
    }

    /**
     * The provider of a tool name anywhere ToolHub has seen one: system-wide tools, cached
     * package scans, or per-thinker compatibility sets. This is how a dependency on a tool
     * that the depending thinker does not declare resolves. Null when none is known.
     */
    public ToolProvider findKnownTool(String toolName) {
        for (Class<? extends Tool> cls : systemWideTools) {
            ToolName ann = cls.getAnnotation(ToolName.class);
            if (ann != null && toolName.equals(ann.value())) {
                return ClassToolProvider.of(cls);
            }
        }
        for (List<ToolProvider> providers : packageCache.values()) {
            for (ToolProvider provider : providers) {
                if (toolName.equals(provider.name())) {
                    return provider;
                }
            }
        }
        for (Set<ToolProvider> providers : thinkerToolCache.values()) {
            for (ToolProvider provider : providers) {
                if (toolName.equals(provider.name())) {
                    return provider;
                }
            }
        }
        return null;
    }

    // --- Package scanning ---

    /**
     * Find every {@link Tool} subclass annotated with {@link ToolName} in a package and
     * return them as {@link ClassToolProvider}s. Results cached forever.
     */
    @SuppressWarnings("rawtypes")
    public List<ToolProvider> findToolProviders(String packageName) {
        return packageCache.computeIfAbsent(packageName, pkg -> {
            Reflections reflections = new Reflections(new ConfigurationBuilder()
                    .setUrls(ClasspathHelper.forPackage(pkg))
                    .setScanners(Scanners.SubTypes));
            Set<Class<? extends Tool>> allTools = reflections.getSubTypesOf(Tool.class);
            List<ToolProvider> result = allTools.stream()
                    .filter(c -> c.getPackage().getName().equals(pkg))
                    .filter(c -> c.getAnnotation(ToolName.class) != null)
                    .map(c -> (ToolProvider) ClassToolProvider.of(c))
                    .toList();
            log.info("ToolHub: scanned package {} -> {} tools", pkg, result.size());
            return result;
        });
    }

    // --- Compatible providers per thinker class ---

    /**
     * Resolve the full set of compatible providers for a thinker. Called once per
     * thinker class, result cached.
     *
     * @param thinker the thinker instance (class used for cache key)
     * @return set of compatible providers, empty if thinker declares none
     */
    public Set<ToolProvider> resolveCompatibleTools(Thinker<?, ?> thinker) {
        return thinkerToolCache.computeIfAbsent(thinker.getClass(), cls -> {
            ToolSelector selector = ((AbstractThinker<?, ?>) thinker).declareCompatibleTools();
            if (selector == null) {
                return Set.of();
            }
            Set<ToolProvider> resolved = selector.getProviders();
            log.info("ToolHub: resolved {} compatible providers for {}", resolved.size(), cls.getSimpleName());
            return resolved;
        });
    }

    // --- Admission ---

    /**
     * Register an admission rule keyed by tool class. Tool class match uses
     * {@link ToolProvider#toolClass()} so no tool instance is constructed during
     * lookup.
     *
     * @param thinkerClass thinker class this rule applies to, or null for all thinkers
     * @param toolClass tool class this rule applies to, or null for all tools
     * @param guardrailFactory produces the admission guardrail to run (parent = the requesting thinker)
     */
    public void registerAdmission(
            Class<? extends Thinker> thinkerClass,
            Class<? extends Tool> toolClass,
            Function<Identifiable, AdmissionGuardrail> guardrailFactory) {
        Predicate<ToolProvider> predicate = toolClass == null
                ? null
                : provider -> toolClass.isAssignableFrom(provider.toolClass());
        admissionRules.add(new AdmissionEntry<>(thinkerClass, predicate, guardrailFactory));
    }

    /**
     * Register an admission rule keyed by an exact provider name or a glob pattern
     * ({@code *} wildcard at any position). Useful for MCP namespaces, e.g.
     * {@code "github_*"} matches every tool of an MCP server registered as {@code github},
     * whose tools are named {@code github_<tool>}.
     */
    public void registerAdmission(
            Class<? extends Thinker> thinkerClass,
            String toolNamePattern,
            Function<Identifiable, AdmissionGuardrail> guardrailFactory) {
        Predicate<ToolProvider> predicate = toolNamePattern == null
                ? null
                : provider -> globMatch(toolNamePattern, provider.name());
        admissionRules.add(new AdmissionEntry<>(thinkerClass, predicate, guardrailFactory));
    }

    /**
     * Register an admission rule with a custom predicate over the provider.
     */
    public void registerAdmission(
            Class<? extends Thinker> thinkerClass,
            Predicate<ToolProvider> providerPredicate,
            Function<Identifiable, AdmissionGuardrail> guardrailFactory) {
        admissionRules.add(new AdmissionEntry<>(thinkerClass, providerPredicate, guardrailFactory));
    }

    /**
     * Find every admission guardrail that applies to a given thinker + provider pair.
     *
     * @param thinker the thinker requesting the tool
     * @param provider the provider being requested
     * @return list of applicable guardrail classes, empty if no restrictions
     */
    public List<Function<Identifiable, AdmissionGuardrail>> findGuardrails(
            Thinker<?, ?> thinker, ToolProvider provider) {
        return applicable(admissionRules, thinker, provider);
    }

    private static <T> List<Function<Identifiable, AdmissionGuardrail>> applicable(
            List<AdmissionEntry<T>> rules, Thinker<?, ?> thinker, T member) {
        List<Function<Identifiable, AdmissionGuardrail>> found = new ArrayList<>();
        for (AdmissionEntry<T> entry : rules) {
            boolean thinkerMatch = entry.thinkerClass() == null
                    || entry.thinkerClass().isAssignableFrom(thinker.getClass());
            boolean memberMatch = entry.predicate() == null || entry.predicate().test(member);
            if (thinkerMatch && memberMatch) {
                found.add(entry.guardrailFactory());
            }
        }
        return found;
    }

    /**
     * Runs admission guardrails for one catalog member and returns the reason it is refused,
     * or null when every guardrail passed. A {@link GuardrailException} is the guardrail's own
     * verdict and travels to the model as a denial; anything else a guardrail throws is a fault
     * of ours, logged with its trace and reported to the model as an internal error it cannot
     * correct. The first refusal ends the run.
     */
    private static String runAdmission(List<AdmissionGuardrail> guardrails, AdmissionContext admissionContext,
                                       String subject, Thinker<?, ?> thinker) {
        for (AdmissionGuardrail guardrail : guardrails) {
            try {
                guardrail.init(admissionContext);
                // the request reaches the hub on the thinker's thread or on that of the tool the model asked through
                GuardrailEnforcer.admit(guardrail);
            }
            catch (Exception e) {
                Throwable cause = e;
                if (e instanceof java.util.concurrent.ExecutionException && e.getCause() != null) {
                    cause = e.getCause();
                }
                if (cause instanceof GuardrailException ge) {
                    log.info("ToolHub: admission guardrail {} denied {}: {}", guardrail.getClass().getSimpleName(), subject, ge.getMessage());
                    return "Access denied: " + ge.getMessage();
                }
                log.error("ToolHub: admission guardrail {} crashed for {} ({})",
                        guardrail.getClass().getSimpleName(),
                        subject,
                        thinker.getClass().getSimpleName(),
                        cause);
                return INTERNAL_ERROR;
            }
        }
        return null;
    }

    /** What the model is told when a grant could not be judged because of a fault of ours. */
    private static final String INTERNAL_ERROR = "Admission check failed due to internal error. Try a different tool or approach.";

    /**
     * Request tools by name with lazy admission. The compatible set is first routed
     * through {@link AbstractThinker#reconcileCatalog(Set)} so subclass code has the
     * final say on what may be admitted. For each requested name: find in the
     * reconciled set, run admission guardrails, register admitted providers in the
     * target registry. Names absent from the reconciled set are rejected with a
     * "not found in compatible tools catalog" reason.
     *
     * @param thinker the thinker requesting tools
     * @param toolNames names of tools to activate
     * @param targetRegistry the thinker's tool registry to register admitted providers in
     * @return result with admitted and rejected lists
     */
    @SuppressWarnings("RedundantThrows") // the admission contract: a refusal may travel as an LLM-readable exception
    public RequestToolsResult requestTools(
            Thinker<?, ?> thinker,
            List<String> toolNames,
            ToolRegistry targetRegistry) throws LLMReadableCheckedException {
        Set<ToolProvider> compatible = catalogOf(thinker);
        Map<String, ToolProvider> nameToProvider = new HashMap<>();
        for (ToolProvider provider : compatible) {
            nameToProvider.put(provider.name(), provider);
        }

        List<String> admitted = new ArrayList<>();
        List<RequestToolsResult.RejectedTool> rejected = new ArrayList<>();
        for (String toolName : toolNames) {
            if (targetRegistry.hasTool(toolName)) {
                admitted.add(toolName);
                continue;
            }

            ToolProvider provider = nameToProvider.get(toolName);
            if (provider == null) {
                rejected.add(new RequestToolsResult.RejectedTool(
                        toolName, "Tool not found in compatible tools catalog"));
                continue;
            }
            String unavailable = ((AbstractThinker<?, ?>) thinker).unavailableReason(toolName);
            if (unavailable != null) {
                rejected.add(new RequestToolsResult.RejectedTool(toolName, "Tool is not available: " + unavailable));
                continue;
            }
            String rejectionReason = refusalOf(thinker, provider);
            if (rejectionReason == null) {
                targetRegistry.registerAdmitted(provider);
                admitted.add(toolName);
                log.info("ToolHub: admitted tool {} for {}", toolName, thinker.getClass().getSimpleName());
            }
            else {
                rejected.add(new RequestToolsResult.RejectedTool(toolName, rejectionReason));
            }
        }
        RequestToolsResult result = new RequestToolsResult();
        result.setAdmitted(admitted);
        result.setRejected(rejected);
        return result;
    }

    /**
     * The tools of a thinker's registry that it can give up and be sure to get back: each
     * was admitted from the catalog on the model's request
     * ({@link ToolRegistry#admittedFromCatalog}), the thinker's catalog still offers it, and
     * the admission that {@link #requestTools} runs grants it at this moment. A tool that
     * fails any of the three is left out, so what is returned can be unregistered and asked
     * for again with {@code request_tools}. Registers and unregisters nothing.
     *
     * @param thinker  the thinker that holds the tools
     * @param registry the thinker's tool registry
     * @return the releasable tools, in no particular order; empty when there is none
     */
    public List<ToolProvider> releasableTools(Thinker<?, ?> thinker, ToolRegistry registry) {
        List<ToolProvider> releasable = new ArrayList<>();
        Set<String> admitted = registry.admittedFromCatalog();
        if (admitted.isEmpty()) {
            return releasable;
        }
        for (ToolProvider provider : catalogOf(thinker)) {
            if (!admitted.contains(provider.name())) {
                continue;
            }
            String refusal = refusalOf(thinker, provider);
            if (refusal == null) {
                releasable.add(provider);
            }
            else {
                log.info("ToolHub: tool {} stays with {}, it would not be granted again: {}", provider.name(), thinker.getClass().getSimpleName(), refusal);
            }
        }
        return releasable;
    }

    /**
     * The skills of a conversation that its thinker can give up and be sure to get back,
     * the counterpart of {@link #releasableTools}: each was admitted on the model's request
     * ({@link ConversationContext#skillsRequested}), the thinker's skill catalog still offers
     * it, nothing withholds it, and the admission that {@link #requestSkills} runs grants it
     * at this moment. A skill that a capability the thinker offers requires is left out, as
     * is one that fails any of the others. Attaches and removes nothing.
     *
     * @param thinker      the thinker the conversation belongs to
     * @param conversation the conversation that holds the skills
     * @return the releasable skills; empty when there is none
     */
    public List<Skill> releasableSkills(Thinker<?, ?> thinker, ConversationContext conversation) {
        List<Skill> releasable = new ArrayList<>();
        Set<String> requested = conversation.skillsRequested();
        Set<Skill> catalog = skillCatalogOf(thinker);
        if (requested.isEmpty() || catalog == null) {
            return releasable;
        }
        AbstractThinker<?, ?> owner = (AbstractThinker<?, ?>) thinker;
        Set<String> required = new HashSet<>();
        for (Skill skill : owner.capabilityResolution().requiredSkills()) {
            required.add(skill.name());
        }
        for (Skill skill : catalog) {
            if (!requested.contains(skill.name()) || required.contains(skill.name())) {
                continue;
            }
            String refusal = owner.unavailableReason(skill.name());
            if (refusal == null) {
                refusal = refusalOf(thinker, skill);
            }
            if (refusal == null) {
                releasable.add(skill);
            }
            else {
                log.info("ToolHub: skill {} stays with {}, it would not be granted again: {}", skill.name(), thinker.getClass().getSimpleName(), refusal);
            }
        }
        return releasable;
    }

    /**
     * Why this thinker is refused this tool, or null when it is granted, as
     * {@link #requestTools} judges it: a thinker that works for another is judged as that
     * thinker first, and as itself only when that passed, so it adds what both would be
     * granted. A tool reached as a dependency is judged the same way. Registers nothing.
     */
    String refusalOf(Thinker<?, ?> thinker, ToolProvider provider) {
        String refusal = toolRefusalAsCaller(thinker, provider);
        if (refusal == null) {
            refusal = toolRefusalFor(thinker, provider);
        }
        return refusal;
    }

    /** Why this thinker is refused this skill, or null when it is granted; the counterpart of {@link #refusalOf(Thinker, ToolProvider)}. */
    String refusalOf(Thinker<?, ?> thinker, Skill skill) {
        String refusal = skillRefusalAsCaller(thinker, skill);
        if (refusal == null) {
            refusal = skillRefusalFor(thinker, skill);
        }
        return refusal;
    }

    /**
     * Why this thinker is refused this tool by its own rules, or null when it is granted: the rules
     * registered here that apply to the thinker, then the admission guardrails the tool
     * declares. Registers nothing. The same guardrails are enforced again at dispatch for
     * the tool's own declarations, which is the guarantee; the rules registered here run
     * only at this point. Asking the tool for its declarations requires an instance: a
     * throwaway whose guard jobs run as the thinker's children. A rule or a tool whose
     * guardrails cannot be built refuses the grant.
     */
    private String toolRefusalFor(Thinker<?, ?> thinker, ToolProvider provider) {
        List<AdmissionGuardrail> guardrails = new ArrayList<>();
        try {
            for (Function<Identifiable, AdmissionGuardrail> factory : findGuardrails(thinker, provider)) {
                guardrails.add(factory.apply(thinker));
            }
            // Class-backed providers only: their create is a cheap constructor call. A
            // dynamic provider's create acquires real resources (an MCP client), and its
            // adapter has no declarations to read anyway.
            if (provider instanceof ClassToolProvider) {
                guardrails.addAll(provider.create(thinker).declareAdmissionGuardrails());
            }
        }
        catch (Exception e) {
            log.error("ToolHub: could not build the admission guardrails of {} for {}", provider.name(), thinker.getClass().getSimpleName(), e);
            return INTERNAL_ERROR;
        }
        return runAdmission(guardrails, new AdmissionContext(thinker.getUserId(), thinker.getClass().getName(), provider.toolClass()),
                provider.name(), thinker);
    }

    /**
     * Why the thinker this one works for would be refused this tool, or null when it would
     * be granted it or when this thinker works for none. A thinker that holds the tool
     * needs no grant. Judged up the whole chain, the first thinker first.
     */
    private String toolRefusalAsCaller(Thinker<?, ?> thinker, ToolProvider provider) {
        AbstractThinker<?, ?> caller = callerOf(thinker);
        if (caller == null) {
            return null;
        }
        String ended = refusalForAnEndedCaller(caller);
        if (ended != null) {
            return ended;
        }
        if (caller.toolRegistry.hasTool(provider.name())) {
            return null;
        }
        String refusal = toolRefusalAsCaller(caller, provider);
        if (refusal == null) {
            refusal = toolRefusalFor(caller, provider);
        }
        log.info("ToolHub: tool {} judged as {} for its sub-agent {}: {}", provider.name(), caller.getClass().getSimpleName(),
                thinker.getJobId(), refusal == null ? "granted" : refusal);
        return refusal;
    }

    private static AbstractThinker<?, ?> callerOf(Thinker<?, ?> thinker) {
        return thinker instanceof AbstractThinker<?, ?> known ? known.worksFor() : null;
    }

    /**
     * A grant is judged as the thinker a sub-agent works for, by guardrails that run as
     * that thinker's children. Inside a running job that thinker must still be live, as
     * {@link GuardrailEnforcer#admit} requires of a guardrail's parent; outside any job
     * nothing is checked, as there.
     */
    private static String refusalForAnEndedCaller(AbstractThinker<?, ?> caller) {
        if (JobContext.currentJob() != null && !JobDispatcher.getInstance().isLive(caller.getJobId())) {
            return "Access denied: the thinker this sub-agent works for is not running";
        }
        return null;
    }

    // --- Skills: the same catalog and admission over Skill ---

    /**
     * Resolve the skills a thinker may pull in at run time, from its
     * {@link AbstractThinker#declareCompatibleSkills()} selector. Called once per thinker
     * class, result cached; {@link #registerCompatibleSkills} widens it later.
     *
     * @return the compatible skills, empty if the thinker declares none
     */
    public Set<Skill> resolveCompatibleSkills(Thinker<?, ?> thinker) {
        return thinkerSkillCache.computeIfAbsent(thinker.getClass(), cls -> {
            SkillSelector selector = ((AbstractThinker<?, ?>) thinker).declareCompatibleSkills();
            if (selector == null) {
                return Set.of();
            }
            Set<Skill> resolved = ConcurrentHashMap.newKeySet();
            resolved.addAll(selector.getSkills());
            log.info("ToolHub: resolved {} compatible skills for {}", resolved.size(), cls.getSimpleName());
            return resolved;
        });
    }

    /**
     * Register a skill admission rule keyed by an exact skill name or a glob pattern
     * ({@code *} wildcard at any position), e.g. {@code "demo.*"} for every skill of a
     * bundle whose names share a prefix.
     *
     * @param thinkerClass thinker class this rule applies to, or null for all thinkers
     * @param skillNamePattern the skill name or glob, or null for every skill
     * @param guardrailFactory produces the admission guardrail to run (parent = the requesting thinker)
     */
    public void registerSkillAdmission(
            Class<? extends Thinker> thinkerClass,
            String skillNamePattern,
            Function<Identifiable, AdmissionGuardrail> guardrailFactory) {
        Predicate<Skill> predicate = skillNamePattern == null
                ? null
                : skill -> globMatch(skillNamePattern, skill.name());
        skillAdmissionRules.add(new AdmissionEntry<>(thinkerClass, predicate, guardrailFactory));
    }

    /**
     * Register a skill admission rule with a custom predicate over the skill (its metadata,
     * its bundle, its suggested tools).
     */
    public void registerSkillAdmission(
            Class<? extends Thinker> thinkerClass,
            Predicate<Skill> skillPredicate,
            Function<Identifiable, AdmissionGuardrail> guardrailFactory) {
        skillAdmissionRules.add(new AdmissionEntry<>(thinkerClass, skillPredicate, guardrailFactory));
    }

    /**
     * Find every admission guardrail that applies to a given thinker + skill pair.
     */
    public List<Function<Identifiable, AdmissionGuardrail>> findSkillGuardrails(Thinker<?, ?> thinker, Skill skill) {
        return applicable(skillAdmissionRules, thinker, skill);
    }

    /**
     * Request skills by name with lazy admission, the counterpart of {@link #requestTools}.
     * The compatible set goes through {@link AbstractThinker#reconcileSkillCatalog(Set)} so
     * the thinker has the final say; each requested name is found in the reconciled set, run
     * through the skill admission guardrails and, when they pass, attached to the conversation,
     * whose preamble carries it from the next call on. A skill the conversation already holds
     * is reported admitted without a second attachment. Names absent from the reconciled set
     * are rejected as not in the catalog.
     *
     * <p>The admission context names the principal and the calling thinker; its tool class is
     * null, because a skill is content and has no class to name.
     *
     * @param thinker the thinker requesting skills
     * @param skillNames names of skills to admit
     * @param conversation the thinker's conversation of the current turn
     * @return result with admitted and rejected lists
     */
    @SuppressWarnings("RedundantThrows") // the admission contract: a refusal may travel as an LLM-readable exception
    public RequestSkillResult requestSkills(
            Thinker<?, ?> thinker,
            List<String> skillNames,
            ConversationContext conversation) throws LLMReadableCheckedException {
        Set<Skill> compatible = skillCatalogOf(thinker);
        Map<String, Skill> nameToSkill = new HashMap<>();
        for (Skill skill : compatible) {
            nameToSkill.put(skill.name(), skill);
        }
        Set<String> loaded = new java.util.HashSet<>();
        for (Skill skill : conversation.getLoadedSkills()) {
            loaded.add(skill.name());
        }
        List<String> admitted = new ArrayList<>();
        List<RequestSkillResult.RejectedSkill> rejected = new ArrayList<>();
        for (String skillName : skillNames) {
            if (loaded.contains(skillName)) {
                admitted.add(skillName);
                continue;
            }
            Skill skill = nameToSkill.get(skillName);
            if (skill == null) {
                rejected.add(new RequestSkillResult.RejectedSkill(skillName, "Skill not found in compatible skills catalog"));
                continue;
            }
            String unavailable = ((AbstractThinker<?, ?>) thinker).unavailableReason(skillName);
            if (unavailable != null) {
                rejected.add(new RequestSkillResult.RejectedSkill(skillName, "Skill is not available: " + unavailable));
                continue;
            }
            String rejectionReason = refusalOf(thinker, skill);
            if (rejectionReason == null) {
                conversation.addRequestedSkill(skill);
                loaded.add(skillName);
                admitted.add(skillName);
                log.debug("ToolHub: admitted skill {} for {}", skillName, thinker.getClass().getSimpleName());
            }
            else {
                rejected.add(new RequestSkillResult.RejectedSkill(skillName, rejectionReason));
            }
        }
        RequestSkillResult result = new RequestSkillResult();
        result.setAdmitted(admitted);
        result.setRejected(rejected);
        return result;
    }

    /** Why this thinker is refused this skill, or null when it is granted; the counterpart of {@link #toolRefusalFor}. */
    private String skillRefusalFor(Thinker<?, ?> thinker, Skill skill) {
        List<AdmissionGuardrail> guardrails = new ArrayList<>();
        try {
            for (Function<Identifiable, AdmissionGuardrail> factory : findSkillGuardrails(thinker, skill)) {
                guardrails.add(factory.apply(thinker));
            }
        }
        catch (Exception e) {
            log.error("ToolHub: could not build the admission guardrails of skill {} for {}", skill.name(), thinker.getClass().getSimpleName(), e);
            return INTERNAL_ERROR;
        }
        return runAdmission(guardrails, new AdmissionContext(thinker.getUserId(), thinker.getClass().getName(), null),
                "skill " + skill.name(), thinker);
    }

    /** Why the thinker this one works for would be refused this skill; the counterpart of {@link #toolRefusalAsCaller}. */
    private String skillRefusalAsCaller(Thinker<?, ?> thinker, Skill skill) {
        AbstractThinker<?, ?> caller = callerOf(thinker);
        if (caller == null) {
            return null;
        }
        String ended = refusalForAnEndedCaller(caller);
        if (ended != null) {
            return ended;
        }
        String refusal = skillRefusalAsCaller(caller, skill);
        if (refusal == null) {
            refusal = skillRefusalFor(caller, skill);
        }
        log.info("ToolHub: skill {} judged as {} for its sub-agent {}: {}", skill.name(), caller.getClass().getSimpleName(),
                thinker.getJobId(), refusal == null ? "granted" : refusal);
        return refusal;
    }

    /**
     * Register skills for a thinker class at runtime, widening the cached compatible set the
     * way {@link #registerCompatible} does for tools.
     */
    public void registerCompatibleSkills(Class<? extends Thinker> thinkerClass, Skill... skills) {
        Set<Skill> set = thinkerSkillCache.computeIfAbsent(thinkerClass, k -> ConcurrentHashMap.newKeySet());
        Collections.addAll(set, skills);
    }

    // --- The sommelier ---

    /** The sommelier that answers {@code find_tools} for every thinker of this process. */
    public Sommelier getSommelier() {
        return sommelier;
    }

    /**
     * Replaces the sommelier: with a {@link ModelDrivenSommelier} that carries a model role, or
     * with the deployment's own implementation.
     */
    public void setSommelier(Sommelier sommelier) {
        this.sommelier = sommelier;
    }

    /**
     * The tools on offer to a thinker this turn: its compatible set after its own
     * {@link AbstractThinker#reconcileCatalog} hook, with the tools its capabilities suggest
     * added. The one catalog {@code request_tools} admits from, {@code find_tools} looks in,
     * and a call by name is admitted from. For a thinker bound to a ceiling it holds only the
     * tools declared at or below it, so a read-only thinker is neither shown nor granted a
     * tool that changes something, and a thinker bound to reversible tools none whose change
     * cannot be undone. A tool whose required dependency is missing stays listed, so the
     * model that asks for it is told why it cannot have it.
     */
    public Set<ToolProvider> catalogOf(Thinker<?, ?> thinker) {
        Set<ToolProvider> catalog = baseCatalogOf(thinker);
        Set<ToolProvider> suggested = ((AbstractThinker<?, ?>) thinker).capabilityResolution().suggestedTools();
        if (suggested.isEmpty()) {
            return catalog;
        }
        Set<ToolProvider> widened = catalog == null ? new LinkedHashSet<>() : new LinkedHashSet<>(catalog);
        widened.addAll(suggested);
        return widened;
    }

    /**
     * The skills a thinker's model may pull in this turn: its compatible set after its own
     * {@link AbstractThinker#reconcileSkillCatalog} hook, with the skills its capabilities
     * suggest added.
     */
    public Set<Skill> skillCatalogOf(Thinker<?, ?> thinker) {
        AbstractThinker<?, ?> owner = (AbstractThinker<?, ?>) thinker;
        Set<Skill> catalog = owner.reconcileSkillCatalog(resolveCompatibleSkills(thinker));
        Set<Skill> suggested = owner.capabilityResolution().suggestedSkills();
        if (suggested.isEmpty()) {
            return catalog;
        }
        Set<Skill> widened = catalog == null ? new LinkedHashSet<>() : new LinkedHashSet<>(catalog);
        widened.addAll(suggested);
        return widened;
    }

    /** The catalog of {@link #catalogOf} before the tools a capability suggests are added. */
    Set<ToolProvider> baseCatalogOf(Thinker<?, ?> thinker) {
        AbstractThinker<?, ?> owner = (AbstractThinker<?, ?>) thinker;
        Set<ToolProvider> catalog = owner.reconcileCatalog(resolveCompatibleTools(thinker));
        ToolImpact ceiling = owner.getImpactCeiling();
        if (catalog == null || !ImpactPalette.binds(ceiling)) {
            return catalog;
        }
        Set<ToolProvider> withinCeiling = new LinkedHashSet<>();
        for (ToolProvider provider : catalog) {
            if (ImpactPalette.admits(ceiling, provider)) {
                withinCeiling.add(provider);
            }
        }
        return withinCeiling;
    }

    /** Test-only: forgets every cached compatible set and every admission rule, and restores the sommelier the runtime starts with. */
    public void resetAll() {
        sommelier = new ModelDrivenSommelier();
        thinkerToolCache.clear();
        thinkerSkillCache.clear();
        admissionRules.clear();
        skillAdmissionRules.clear();
    }

    // --- Hot deploy ---

    /**
     * Register a tool class for a thinker class at runtime. Wraps in a
     * {@link ClassToolProvider} and updates the cached compatible set.
     */
    public void registerTool(Class<? extends Thinker> thinkerClass, Class<? extends Tool> toolClass) {
        registerCompatible(thinkerClass, ClassToolProvider.of(toolClass));
    }

    /**
     * Register one or more {@link ToolProvider}s for a thinker class at runtime.
     * Used by MCP connector wiring code to push providers into the catalog without
     * forcing thinker reconstruction.
     */
    public void registerCompatible(Class<? extends Thinker> thinkerClass, ToolProvider... providers) {
        Set<ToolProvider> set = thinkerToolCache.computeIfAbsent(
                thinkerClass, k -> ConcurrentHashMap.newKeySet());
        Collections.addAll(set, providers);
    }

    private static boolean globMatch(String pattern, String name) {
        if (pattern.indexOf('*') < 0) {
            return pattern.equals(name);
        }
        // Simple glob: replace * with .* in a regex
        String regex = pattern.replace(".", "\\.").replace("*", ".*");
        return name.matches(regex);
    }
}
