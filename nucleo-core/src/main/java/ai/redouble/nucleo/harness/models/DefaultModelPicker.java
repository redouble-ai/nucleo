/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.models;

import ai.redouble.nucleo.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.llm.*;
import org.slf4j.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * The shipped picker: a deployment that has authored nothing runs on the entries it can
 * call, and one that has written {@code pins} into its {@code models.json} runs on its order,
 * with no picker class in either case.
 *
 * <p>A request declares its grade, the inputs beyond text it sends ({@link Situation#getSends()},
 * from {@code ModelBinding.setSends}) and, when it needs one, a context window
 * ({@link Situation#getContextWindow()}, from {@code ModelBinding.setContextWindow}). It is
 * served by the first entry, in this order, that can serve it - not closed, a provider artifact
 * on the classpath serving it, its data-share posture provisioned where it needs one, its
 * provider's credential in the store, permitted by the request's compliance envelope, not turned
 * off by the availability probe - accepts every declared input and has a context window at least
 * as large as the declared one:
 * <ol>
 *   <li>The grade's entries in the deployment's order ({@link CatalogPins#grades()}), the first
 *       being the grade's default. One that cannot serve is skipped, logged once naming it and
 *       why: the order names the fallback the deployment chose, so refusing would ignore it.
 *       One that does not accept a declared input, or is smaller than the declared window, is
 *       passed over silently; that is what the order is for.</li>
 *   <li>The grade's other entries, cheapest first by list price per million, input plus output
 *       (an unpriced entry after every priced one, in catalog order), logged once naming the
 *       entry and saying the choice was not the deployment's.</li>
 *   <li>Nothing of the grade qualifies: the same two steps at each grade above, nearest first,
 *       logged once per seat and grade. A deployment with one strong model runs every seat up
 *       to that model's grade on it. {@link ModelSettings#fallbackToStronger} off skips this
 *       step.</li>
 *   <li>Nothing at the grade or above, in a deployment that turned
 *       {@link ModelSettings#fallbackToWeaker} on: the same two steps at each grade below,
 *       nearest first, logged once per seat and grade, saying the request is served below the
 *       grade it declared. The setting is off by default, and the request is then refused
 *       naming what to provide: work that runs on a weaker model than it declared loses
 *       quality with nothing in its result to say why. On, the step is still skipped by a
 *       declared window that refused an entry at the grade or above: a window never moves a
 *       request to a weaker grade. Entries that could serve the request and are all too small
 *       refuse it with an {@code UncorrectableRuntimeLLMException} stating the declared window
 *       and the largest one available.</li>
 *   <li>Nothing the walk reached can serve the request: a {@link ModelResolutionError} naming,
 *       per provider in the pool, what to provide - the deployment cannot serve the seat,
 *       which is a broken deployment, not a correctable fault.</li>
 * </ol>
 * A request declaring {@link Grade#CEILING} asks for the strongest entry this application may
 * call: it is served from {@code MEGA} downward whatever the flags say, and finding its answer
 * below {@code MEGA} is not a fall worth a warning. The payload never chooses: a request that carries images or
 * files it did not declare is refused at the gate, and a window is declared, never measured from
 * what the request carries, so a conversation never changes model because of what its history
 * holds. Nothing is cached, so the choice follows the credentials,
 * the probe and the order as they change.
 *
 * <p>The embeddings declaration and the decision declaration are single pins: the pin, unless
 * no provider on this classpath serves it, else the first eligible embeddings entry (the warning
 * states that every stored vector is now tied to it) and the first eligible decision entry whose
 * provider serves its wire id, chosen once. The ceiling is never pinned: it is the highest rung
 * with an eligible entry, else null, which the gate refuses with its own message.
 *
 * <p>An {@link OpenModelPicker}: the framework's walls (deprecation, envelope, inputs, probe
 * state) and its overload substitution apply as to any picker. A deployment that wants per-seat
 * routing or a route policy of its own authors a class; that is the escalation, not the entry
 * ticket.
 *
 * @author Andrey Santrosyan
 * @since 0.1 (2026-09-11)
 */
public class DefaultModelPicker extends OpenModelPicker {
    private static final Logger log = LoggerFactory.getLogger(DefaultModelPicker.class);
    /** The injected "can this deployment call it" answer, or null for the credential store's. */
    private final Predicate<ModelSpec> callable;
    /** Every choice or skip already logged, by grade, inputs and entry, so a fan-out logs each once. */
    private final Set<String> logged = ConcurrentHashMap.newKeySet();
    private volatile ModelSpec chosenEmbeddings;
    private volatile ModelSpec chosenDecision;

    public DefaultModelPicker() {
        this.callable = null;
    }

    /** Over an explicit "can this deployment call it" answer, so the rules are testable without a credential store. */
    DefaultModelPicker(Predicate<ModelSpec> callable) {
        this.callable = callable;
    }

    @Override
    protected String whyNotCallable(ModelSpec candidate) {
        if (callable == null) {
            return super.whyNotCallable(candidate);
        }
        String why = whyNotProvisioned(candidate);
        if (why != null) {
            return why;
        }
        return callable.test(candidate) ? null : "its provider " + candidate.getProviderKey() + " has no credential";
    }

    @Override
    protected ModelSpec pick(Seat seat, Situation situation) {
        // a situation built without a binding declares nothing beyond text
        Set<Input> sends = situation.getSends() != null ? situation.getSends() : Set.of();
        boolean best = seat.grade() == Grade.CEILING;
        Grade asked = best ? Grade.MEGA : seat.grade();
        Integer window = situation.getContextWindow();
        List<Grade> walked = walk(asked, best);
        // the largest entry the declared window alone refused, or -1 while it has refused none
        int largestTooSmall = -1;
        for (Grade rung : walked) {
            // a declared window never moves a request to a weaker grade: once it has refused an
            // entry that could otherwise serve, the grades below the asked one are not walked
            if (largestTooSmall >= 0 && !best && !rung.atLeast(asked)) {
                break;
            }
            ModelSpec spec = fromGrade(rung, sends, window, situation.getEnvelope());
            if (spec == null) {
                if (window != null) {
                    largestTooSmall = Math.max(largestTooSmall, largestServing(rung, sends, situation.getEnvelope()));
                }
                continue;
            }
            if (rung != asked && !best && logged.add("walk/" + seat.jobClass().getName() + "/" + asked + "/" + rung + "/" + sends + "/" + window)) {
                boolean above = rung.atLeast(asked);
                log.warn("Nothing of grade {}{} can serve seat {} ({}): serving {} ({} via {}) of grade {}, the nearest {}{}."
                                + " Provide the credential for an entry of {}, or place one in the grade's order in models.json (\"pins\").",
                        asked, describe(sends, window), seat.jobClass().getSimpleName(), explain(qualifying(asked, sends)), spec.getId(),
                        spec.getIdentity(), spec.getProviderKey(), rung, above ? "above" : "below",
                        above ? "" : ", so the seat runs below the grade it declared", asked);
            }
            return spec;
        }
        if (largestTooSmall >= 0) {
            // entries can serve the seat and none is large enough: the request is refused, where
            // a seat nothing can serve at all is a broken deployment
            throw new UncorrectableRuntimeLLMException("Seat " + seat.jobClass().getSimpleName() + " (grade " + seat.grade()
                    + ") declares a context window of " + window + " tokens, and the largest entry" + describe(sends, null)
                    + " this deployment can call for it has " + largestTooSmall + ".");
        }
        List<ModelSpec> pool = new ArrayList<>();
        for (Grade rung : walked) {
            pool.addAll(qualifying(rung, sends));
        }
        throw new ModelResolutionError("No catalog entry of grade " + reach(asked, walked) + describe(sends, null) + " can serve seat "
                + seat.jobClass().getSimpleName() + " (grade " + seat.grade() + "). "
                + (pool.isEmpty() && !sends.isEmpty() ? "The catalog carries no entry of grade " + reach(asked, walked) + describe(sends, null) + " at all."
                : explain(pool))
                + " Or place an entry for " + asked + " in models.json (\"pins\").");
    }

    /** The grades a refusal searched, in words: "MEDIUM", "MEDIUM or above", "MEDIUM or below", or "MEDIUM, above or below". */
    private static String reach(Grade asked, List<Grade> walked) {
        boolean above = walked.stream().anyMatch(rung -> rung != asked && rung.atLeast(asked));
        boolean below = walked.stream().anyMatch(rung -> !rung.atLeast(asked));
        if (above && below) {
            return asked + ", above or below";
        }
        return asked + (above ? " or above" : below ? " or below" : "");
    }

    /**
     * The rungs a request of the grade is served from, in order: the grade, each above nearest
     * first while {@link ModelSettings#fallbackToStronger}, each below nearest first while
     * {@link ModelSettings#fallbackToWeaker}. A best-available request walks every rung below
     * whatever the flags say: the strongest entry this application may call is what it asked for.
     */
    private static List<Grade> walk(Grade grade, boolean best) {
        ModelSettings settings = Settings.get(ModelSettings.class);
        List<Grade> rungs = Grade.rungs();
        int at = rungs.indexOf(grade);
        List<Grade> order = new ArrayList<>();
        order.add(grade);
        if (settings.fallbackToStronger) {
            order.addAll(rungs.subList(at + 1, rungs.size()));
        }
        if (best || settings.fallbackToWeaker) {
            for (int i = at - 1; i >= 0; i--) {
                order.add(rungs.get(i));
            }
        }
        return order;
    }

    /**
     * The grade's server for a request sending these inputs and declaring this context window
     * (null for none): the first entry of the deployment's order that is eligible, permitted by
     * the envelope, accepts the inputs and is at least as large as the window, else the grade's
     * cheapest other such entry, else null when nothing of the grade qualifies. An entry the
     * envelope refuses is skipped like one that cannot be called: the order names the fallback,
     * so the grade is served by it rather than refused at the gate.
     */
    private ModelSpec fromGrade(Grade grade, Set<Input> sends, Integer window, ComplianceEnvelope envelope) {
        List<String> order = order(grade);
        for (String id : order) {
            ModelSpec spec = Models.spec(id);
            String why = whyNot(spec, envelope);
            if (why != null) {
                if (logged.add("skip/" + grade + "/" + id)) {
                    log.warn("The order for grade {} places {}, which this deployment cannot call ({}): serving the next entry that"
                            + " qualifies instead.", grade, id, why);
                }
                continue;
            }
            if (acceptsAll(spec, sends) && holds(spec, window)) {
                return spec;
            }
        }
        List<ModelSpec> others = new ArrayList<>();
        for (ModelSpec candidate : Models.pool(grade)) {
            if (!order.contains(candidate.getId()) && whyNot(candidate, envelope) == null && acceptsAll(candidate, sends) && holds(candidate, window)) {
                others.add(candidate);
            }
        }
        if (others.isEmpty()) {
            return null;
        }
        // stable: entries of equal price, and every unpriced one, keep their catalog order
        others.sort(Comparator.comparingDouble(DefaultModelPicker::listPrice));
        ModelSpec cheapest = others.get(0);
        if (logged.add("fill/" + grade + "/" + sends + "/" + window + "/" + cheapest.getId())) {
            log.warn("{} for grade {}{}: serving {} ({} via {}), the cheapest entry of the grade this deployment can call. Place an"
                            + " entry in the grade's order in models.json (\"pins\": {{\"{}\": [\"<catalog id>\"]}}) to make the choice deliberate.",
                    order.isEmpty() ? "No order" : "Nothing in the order qualifies", grade, describe(sends, window), cheapest.getId(),
                    cheapest.getIdentity(), cheapest.getProviderKey(), grade);
        }
        return cheapest;
    }

    /** Whether the entry's context window is at least the declared one; every entry holds a request that declared none. */
    private static boolean holds(ModelSpec spec, Integer window) {
        return window == null || spec.getMaxContextTokens() >= window;
    }

    /**
     * The largest context window among the grade's entries that could serve a request sending
     * these inputs (eligible, permitted by the envelope, accepting them), or -1 when the grade
     * has none: what a refusal for a declared window states beside the window.
     */
    private int largestServing(Grade grade, Set<Input> sends, ComplianceEnvelope envelope) {
        int largest = -1;
        for (ModelSpec candidate : Models.pool(grade)) {
            if (whyNot(candidate, envelope) == null && acceptsAll(candidate, sends)) {
                largest = Math.max(largest, candidate.getMaxContextTokens());
            }
        }
        return largest;
    }

    /** The grade's entries in the deployment's order, empty when the catalog places none. */
    private static List<String> order(Grade grade) {
        CatalogPins pins = Models.pins();
        return pins != null && pins.grades().containsKey(grade) ? pins.grades().get(grade) : List.of();
    }

    /** Every entry of the grade that accepts the inputs, for the refusal that names what to provide. */
    private static List<ModelSpec> qualifying(Grade grade, Set<Input> sends) {
        List<ModelSpec> pool = new ArrayList<>();
        for (ModelSpec candidate : Models.pool(grade)) {
            if (acceptsAll(candidate, sends)) {
                pool.add(candidate);
            }
        }
        return pool;
    }

    private static boolean acceptsAll(ModelSpec spec, Set<Input> sends) {
        for (Input input : sends) {
            if (!spec.accepts(input)) {
                return false;
            }
        }
        return true;
    }

    /**
     * What the request declared, in words for a message: nothing for a text-only request with no
     * window, " that accepts images and documents" for inputs, " with a context window of at
     * least N tokens" for a window, both when both are declared.
     */
    private static String describe(Set<Input> sends, Integer window) {
        String size = window == null ? "" : " with a context window of at least " + window + " tokens";
        if (sends.isEmpty()) {
            return size;
        }
        List<String> words = new ArrayList<>();
        for (Input input : Input.values()) {
            if (sends.contains(input)) {
                words.add(input.name().toLowerCase(Locale.ROOT));
            }
        }
        return " that accepts " + String.join(" and ", words) + size;
    }

    /** The entry's list price per million tokens, input plus output; an unpriced entry sorts after every priced one. */
    private static double listPrice(ModelSpec spec) {
        if (!spec.isPriced() || spec.getOutputPricePerMillion() == null) {
            return Double.MAX_VALUE;
        }
        return spec.getInputPricePerMillion() + spec.getOutputPricePerMillion();
    }

    /**
     * The pinned entry, or null when no provider on this classpath serves it (a catalog written by
     * a build that carried the provider): nothing here can call it, so its seat falls to the
     * picker's own choice, as it does for a pin the catalog loader dropped.
     */
    private ModelSpec servablePin(String id) {
        ModelSpec spec = Models.spec(id);
        return spec != null && whyNotProvisioned(spec) == null ? spec : null;
    }

    /** Callable now, under {@link AbstractModelPicker#whyNot(ModelSpec)}: open, provider on the classpath with a credential, data-share posture provisioned, not turned off. */
    private boolean eligible(ModelSpec candidate) {
        return whyNot(candidate) == null;
    }

    /** Why a request under this envelope cannot be served by the entry, in words for a log line, or null when it can. */
    private String whyNot(ModelSpec candidate, ComplianceEnvelope envelope) {
        String why = whyNot(candidate);
        if (why != null) {
            return why;
        }
        return envelope.permits(candidate) ? null : "the compliance envelope " + envelope.getClass().getSimpleName() + " refuses it";
    }

    /** Per provider present in the pool, what would make one of its entries callable. */
    private static String explain(Collection<ModelSpec> pool) {
        if (pool.isEmpty()) {
            return "The catalog carries no entry of that grade at all.";
        }
        Map<String, String> byProvider = new LinkedHashMap<>();
        for (ModelSpec candidate : pool) {
            if (candidate.getStatus() != ModelStatus.OPEN) {
                continue;
            }
            byProvider.computeIfAbsent(candidate.getProviderKey(), key -> {
                ClientProvider<?> provider = ClientProviders.find(key);
                if (provider == null) {
                    return "no provider artifact on the classpath declares this key - add the artifact that serves it";
                }
                String need = provider.describeCredential();
                if (candidate.requiresLax() && Settings.get(ModelSettings.class).mantleLaxProject == null) {
                    need += ", and a Bedrock Mantle project with data retention mode provider_data_share configured as ModelSettings.mantleLaxProject";
                }
                return need;
            });
        }
        if (byProvider.isEmpty()) {
            return "Every entry of that grade is closed.";
        }
        StringBuilder sb = new StringBuilder("To serve it, provide one of:");
        for (Map.Entry<String, String> entry : byProvider.entrySet()) {
            sb.append(" [").append(entry.getKey()).append("] ").append(entry.getValue()).append(';');
        }
        return sb.toString();
    }

    @Override
    public ModelSpec embeddingsSpec() {
        CatalogPins pins = Models.pins();
        ModelSpec pin = pins != null && pins.embeddings() != null ? servablePin(pins.embeddings()) : null;
        if (pin != null) {
            return pin;
        }
        ModelSpec spec = chosenEmbeddings;
        if (spec == null) {
            synchronized (this) {
                spec = chosenEmbeddings;
                if (spec == null) {
                    spec = firstEligibleEmbeddings();
                    chosenEmbeddings = spec;
                }
            }
        }
        return spec;
    }

    private ModelSpec firstEligibleEmbeddings() {
        Collection<ModelSpec> pool = Models.embeddingsPool();
        for (ModelSpec candidate : pool) {
            if (eligible(candidate)) {
                log.warn("No embeddings pin: serving {} ({} via {}), the first embeddings entry this deployment can call."
                        + " Every vector stored from now on is comparable only to vectors from this model; declare"
                        + " \"pins\": {{\"embeddings\": \"{}\"}} in models.json so the choice survives a catalog change.",
                        candidate.getId(), candidate.getIdentity(), candidate.getProviderKey(), candidate.getId());
                return candidate;
            }
        }
        log.warn("No embeddings entry can be called by this deployment; embeddings seats will refuse. {}", explain(pool));
        return null;
    }

    @Override
    public ModelSpec decisionSpec() {
        CatalogPins pins = Models.pins();
        ModelSpec pin = pins != null && pins.decision() != null ? servablePin(pins.decision()) : null;
        if (pin != null) {
            return pin;
        }
        ModelSpec spec = chosenDecision;
        if (spec == null) {
            synchronized (this) {
                spec = chosenDecision;
                if (spec == null) {
                    spec = firstEligibleDecision();
                    chosenDecision = spec;
                }
            }
        }
        return spec;
    }

    /**
     * The first decision entry this deployment can call whose provider serves its wire id: a
     * decision provider's endpoint is the credential's host, and one host serves one family
     * (a Kev server does not answer as Jev), so the catalog's other entry on the same key is
     * passed over rather than aimed at an endpoint that would refuse it.
     */
    private ModelSpec firstEligibleDecision() {
        Collection<ModelSpec> pool = Models.decisionPool();
        for (ModelSpec candidate : pool) {
            if (eligible(candidate) && ClientProviders.get(candidate.getProviderKey()).serves(candidate.getWireModelId())) {
                log.warn("No decision pin: serving {} ({} via {}), the first decision entry this deployment can call."
                        + " Declare \"pins\": {{\"decision\": \"{}\"}} in models.json to make the choice deliberate.",
                        candidate.getId(), candidate.getIdentity(), candidate.getProviderKey(), candidate.getId());
                return candidate;
            }
        }
        log.warn("No decision entry can be called by this deployment; decision seats will refuse. {}", explain(pool));
        return null;
    }

    /**
     * The highest rung with an entry this deployment can call, else null, for reporting and
     * for the benchmark's reference rung; no resolution reads it. Derived on every call, never
     * declared: it follows the credentials and the probe as they change.
     */
    @Override
    public Grade ceiling() {
        List<Grade> rungs = Grade.rungs();
        for (int i = rungs.size() - 1; i >= 0; i--) {
            Grade grade = rungs.get(i);
            if (Models.pool(grade).stream().anyMatch(this::eligible)) {
                return grade;
            }
        }
        return null;
    }

    /**
     * Per grade, the entry the order and the credentials choose for a text-only request now, the
     * nearest grade above, else the nearest below, standing in for one with nothing callable,
     * as {@link #pick} does; with nothing callable at all the map is empty. Declarative, as the
     * contract says: judged before any application's envelope, which only a resolution carries.
     */
    @Override
    public Map<Grade, ModelSpec> describePins() {
        Map<Grade, ModelSpec> result = new EnumMap<>(Grade.class);
        for (Grade grade : Grade.rungs()) {
            for (Grade rung : walk(grade, false)) {
                ModelSpec spec = fromGrade(rung, Set.of(), null, candidate -> true);
                if (spec != null) {
                    result.put(grade, spec);
                    break;
                }
            }
        }
        return result;
    }
}
