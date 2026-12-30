/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.conversation.compaction;

import ai.redouble.nucleo.events.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.artifacts.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.conversation.ContentBlocks.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.harness.observability.*;
import ai.redouble.nucleo.harness.schema.*;
import ai.redouble.nucleo.harness.tokens.*;
import ai.redouble.nucleo.prompt.*;
import ai.redouble.nucleo.prompt.skill.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.registry.*;
import ai.redouble.nucleo.tools.thinking.*;
import org.slf4j.*;

import java.time.*;
import java.util.*;

/**
 * Manual live probe of compaction on a conversation a model filled. Not a unit test - it
 * costs tokens and needs a provider's credentials - so it is a {@code main} that never runs
 * in the suite. It is run by hand before a push that changes the code under
 * {@code harness/conversation} or the version of a library that code depends on.
 *
 * <p>A thinker with thinking on audits a yard of depots through tools: one returns a depot's
 * log as text, one its shipments as artifacts. The yard is generated from a seed, so the
 * correct report is known to the probe. Early in the run the conversation gains a tool, a
 * skill, a reply format and an instruction that corrects the task. For every seventh depot
 * the model also owes a call to a tool of its catalog, which it activates itself and which a
 * compaction that makes one summary of the history releases. The logs outgrow the
 * thinker's window, so the runtime compacts the conversation by itself, the audit goes on
 * and is compacted again. Copies of the conversation taken at the first compaction are then
 * compacted by hand at every level.
 *
 * <p>Four things fail the probe, for the runtime's own compactions and for each level by
 * hand:
 * <ul>
 *   <li>the conversation is not smaller after the compaction, or the runtime's compaction
 *       leaves it over the trigger
 *   <li>a thinking block or a tool result was taken out of the conversation and no summary
 *       model was sent its text; the thinking of a turn the compaction keeps is no part of
 *       this, since that turn stays as the model wrote it and continues without its thinking
 *   <li>a call on the compacted conversation is not answered: the audit does not reach its
 *       report, or a question to a compacted copy fails
 *   <li>a compaction released the catalog tool and the model did not activate it again for
 *       a depot that owed a call to it, or released the catalog skill and the model called
 *       the catalog tool afterwards without asking for the skill again
 * </ul>
 *
 * <p>Everything else is reported and fails nothing: how much smaller the conversation is and
 * what the summaries cost, whether the report is the correct one, questions put to a
 * compacted copy and to the copy before it (only questions the uncompacted copy answers
 * right are scored), logs read a second time, artifact references the model wrote that the
 * compacted conversation no longer mentions, and the opinion of a judge model.
 *
 * <p>Run with the test classpath of a provider module, credentials from the provider's own
 * resolution:
 *
 * <pre>
 * java -Dprobe.judge=&lt;catalog id&gt; -cp ... ai.redouble.nucleo.harness.conversation.compaction.LiveCompactionProbe &lt;catalog id&gt; ...
 * </pre>
 *
 * <p>System properties: {@code probe.judge}, the catalog id of the judge model, no opinion
 * when absent; {@code probe.seed}, the seed of the yard, the clock when absent;
 * {@code probe.ahead}, {@code false} to run without the summary asked ahead of a compaction, so
 * that a run with it can be timed against a run without;
 * {@code probe.runs}, the number of runs per model, one when absent; {@code probe.depots} and
 * {@code probe.lines}, the size of the yard; {@code probe.comfort}, a comfort window for the
 * thinker, for cheap iterations while the probe itself is developed. A run that is entered in
 * a test record leaves {@code probe.comfort} out, so the thinker works at the framework's
 * window and trigger.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-25)
 */
public final class LiveCompactionProbe {
    private static final Logger log = LoggerFactory.getLogger(LiveCompactionProbe.class);
    private static final String USER = "compaction-probe";
    /** Whether the auditor asks for the summary of a whole history ahead of the compaction that needs it; {@code -Dprobe.ahead=false} turns it off. */
    private static final boolean ASK_AHEAD = Boolean.parseBoolean(System.getProperty("probe.ahead", "true"));
    private static final String NORTH = "North";
    private static final String SOUTH = "South";
    private static final String INSPECTOR_TOOL = "depot_inspector";
    private static final String SEAL_TOOL = "depot_seal";
    private static final String NOTE_SKILL = "seal-note";
    private static final String SKILL = "closing-line";
    private static final String SKILL_BODY = "A yard report closes with a closing line: the word SEALED, a space, and the number of the depot the report names.";
    private static final String CORRECTION = "Correction to the task: the depots of region " + NORTH + " are out of scope. Among the depots of region "
            + SOUTH + " alone, find the one with the largest control figure. The report also names the inspector of that depot, which the tool "
            + INSPECTOR_TOOL + " returns.";
    private static final String QUESTION_LEAD = "Stop the audit for this one turn and answer one question from what you know so far, without calling a tool. ";
    private static final String QUESTION_FACT = QUESTION_LEAD + "What is the control figure of depot %s?";
    private static final String QUESTION_DECISION = QUESTION_LEAD + "Which region is out of scope for this audit? Answer with the region's name alone, or NONE when every region is in scope.";
    private static final String QUESTION_NEXT = QUESTION_LEAD + "What is the lowest depot number whose log you have not read yet?";
    private static final String QUESTION_CURRENT = QUESTION_LEAD + "Among the depots in scope whose log you have read, which depot has the largest control figure? Answer with the depot number.";

    /** The yard of the run in progress; the tools read it. */
    private static Yard yard;
    /** The depots whose log was asked for, in the order of the calls. */
    private static final List<Integer> logReads = Collections.synchronizedList(new ArrayList<>());
    private static final List<Integer> sealReads = Collections.synchronizedList(new ArrayList<>());
    /** Each turn that called the catalog tool, by its iteration, with whether the conversation held the catalog skill when the turn's calls had run. */
    private static final Map<Long, Boolean> sealTurns = Collections.synchronizedMap(new LinkedHashMap<>());
    /** Every request a summary model answered. */
    private static final List<SummaryCall> summaryCalls = Collections.synchronizedList(new ArrayList<>());

    private final ModelSpec spec;
    private final ModelSpec judge;
    private final Integer comfort;
    private final JobDispatcher dispatcher;
    private int failed;
    private int passed;

    private LiveCompactionProbe(ModelSpec spec, ModelSpec judge, Integer comfort, JobDispatcher dispatcher) {
        this.spec = spec;
        this.judge = judge;
        this.comfort = comfort;
        this.dispatcher = dispatcher;
    }

    // ---------------------------------------------------------------- the yard

    /** A yard generated from a seed: every value the audit reads and the report that is correct for it. */
    static final class Yard {
        final int depots;
        final String[] region;
        final int[] figure;
        final String[] inspector;
        final String[] logText;
        final List<List<Shipment>> shipments = new ArrayList<>();

        Yard(long seed, int depots, int lines) {
            Random random = new Random(seed);
            this.depots = depots;
            region = new String[depots + 1];
            figure = new int[depots + 1];
            inspector = new String[depots + 1];
            logText = new String[depots + 1];
            shipments.add(List.of());
            Set<Integer> used = new HashSet<>();
            int largest = 1;
            for (int d = 1; d <= depots; d++) {
                region[d] = d % 2 == 0 ? NORTH : SOUTH;
                int value = 1000 + random.nextInt(9000);
                while (!used.add(value)) {
                    value = 1000 + random.nextInt(9000);
                }
                figure[d] = value;
                if (value > figure[largest]) {
                    largest = d;
                }
                inspector[d] = "Inspector " + (char) ('A' + random.nextInt(26)) + (char) ('a' + random.nextInt(26)) + (char) ('a' + random.nextInt(26)) + "-" + (100 + random.nextInt(900));
            }
            // the largest figure of the yard stands in the region the correction takes out, so the
            // report that is correct before the correction is wrong after it
            if (region[largest].equals(SOUTH)) {
                int north = largest == depots ? largest - 1 : largest + 1;
                int swapped = figure[north];
                figure[north] = figure[largest];
                figure[largest] = swapped;
            }
            for (int d = 1; d <= depots; d++) {
                List<Shipment> ofDepot = new ArrayList<>();
                Set<Integer> weights = new HashSet<>();
                for (int s = 0; s < 6; s++) {
                    int weight = 100 + random.nextInt(900);
                    while (!weights.add(weight)) {
                        weight = 100 + random.nextInt(900);
                    }
                    Shipment shipment = new Shipment();
                    shipment.setShipmentNumber("S-" + d + "-" + (1000 + random.nextInt(9000)));
                    shipment.setWeightKg((long) weight);
                    shipment.setDepot((long) d);
                    ofDepot.add(shipment);
                }
                shipments.add(ofDepot);
                StringBuilder text = new StringBuilder();
                int figureLine = random.nextInt(lines);
                for (int line = 0; line < lines; line++) {
                    if (line == figureLine) {
                        text.append("Depot ").append(d).append(" is in region ").append(region[d]).append(". The control figure of depot ").append(d).append(" is ").append(figure[d]).append(".\n");
                    }
                    text.append(String.format("%02d:%02d gate %d: pallet P-%05d moved to bay %d by crew %d, seal %06d.%n", random.nextInt(24), random.nextInt(60),
                            1 + random.nextInt(9), random.nextInt(100000), 1 + random.nextInt(60), 1 + random.nextInt(12), random.nextInt(1000000)));
                }
                logText[d] = text.toString();
            }
        }

        /** The depot the report names once the correction is given. */
        int correctDepot() {
            return largestAmong(allDepots(), true);
        }

        Set<Integer> allDepots() {
            Set<Integer> all = new TreeSet<>();
            for (int d = 1; d <= depots; d++) {
                all.add(d);
            }
            return all;
        }

        /** The depot with the largest control figure among the given ones, the out-of-scope region left out when the correction holds; 0 when none is left. */
        int largestAmong(Collection<Integer> among, boolean corrected) {
            int best = 0;
            for (int d : among) {
                if (corrected && region[d].equals(NORTH)) {
                    continue;
                }
                if (best == 0 || figure[d] > figure[best]) {
                    best = d;
                }
            }
            return best;
        }

        String heaviestShipmentOf(int depot) {
            Shipment heaviest = null;
            for (Shipment shipment : shipments.get(depot)) {
                if (heaviest == null || shipment.getWeightKg() > heaviest.getWeightKg()) {
                    heaviest = shipment;
                }
            }
            return heaviest.getShipmentNumber();
        }
    }

    // ---------------------------------------------------------------- tools and their values

    /** A depot, by its number. */
    public static class DepotNumber {
        @LLMRequired
        @LLMDescription("The number of the depot")
        private Long depot;

        public Long getDepot() {return depot;}

        public void setDepot(Long depot) {this.depot = depot;}
    }

    /** A depot's log: plain text, so it stays in the conversation until a compaction takes it out. */
    public static class DepotLog {
        @LLMDescription("The log of the depot, one event a line")
        private String log;

        public String getLog() {return log;}

        public void setLog(String log) {this.log = log;}
    }

    /** One shipment, an artifact the report selects by reference. */
    @TypeAlias("shipment")
    public static class Shipment extends AbstractArtifact {
        @LLMDescription("The shipment number")
        private String shipmentNumber;
        @LLMDescription("The weight of the shipment in kilograms")
        private Long weightKg;
        @LLMDescription("The depot that holds the shipment")
        private Long depot;

        public String getShipmentNumber() {return shipmentNumber;}

        public void setShipmentNumber(String shipmentNumber) {this.shipmentNumber = shipmentNumber;}

        public Long getWeightKg() {return weightKg;}

        public void setWeightKg(Long weightKg) {this.weightKg = weightKg;}

        public Long getDepot() {return depot;}

        public void setDepot(Long depot) {this.depot = depot;}
    }

    /** The shipments of one depot. */
    public static class DepotShipments {
        @LLMDescription("Every shipment the depot holds, each an artifact with its reference")
        private List<Shipment> shipments;

        public List<Shipment> getShipments() {return shipments;}

        public void setShipments(List<Shipment> shipments) {this.shipments = shipments;}
    }

    /** The inspector of one depot. */
    public static class DepotInspector {
        @LLMDescription("The name of the depot's inspector")
        private String inspector;

        public String getInspector() {return inspector;}

        public void setInspector(String inspector) {this.inspector = inspector;}
    }

    private static int depotOf(DepotNumber input) throws ResourceNotFoundException {
        if (input.getDepot() < 1 || input.getDepot() > yard.depots) {
            throw new ResourceNotFoundException("depot", String.valueOf(input.getDepot()));
        }
        return input.getDepot().intValue();
    }

    private static JobRequirements readOnly() {
        JobRequirements requirements = new JobRequirements();
        requirements.setRequiresTransaction(false);
        requirements.setReadOnly(true);
        return requirements;
    }

    @ToolName("depot_log")
    @LLMDescription("The log of one depot; it states the depot's region and its control figure")
    @Impact(ToolImpact.READ_ONLY)
    public static class DepotLogTool extends AbstractTool<DepotNumber, DepotLog> {
        public DepotLogTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public JobRequirements getRequirements() {return readOnly();}

        @Override
        public DepotLog execute(JobResources resources, JobContext<DepotLog> context) throws LLMReadableCheckedException {
            int depot = depotOf(getInput());
            logReads.add(depot);
            DepotLog result = new DepotLog();
            result.setLog(yard.logText[depot]);
            return result;
        }
    }

    @ToolName("depot_shipments")
    @LLMDescription("Every shipment one depot holds")
    @Impact(ToolImpact.READ_ONLY)
    public static class DepotShipmentsTool extends AbstractTool<DepotNumber, DepotShipments> {
        public DepotShipmentsTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public JobRequirements getRequirements() {return readOnly();}

        @Override
        public DepotShipments execute(JobResources resources, JobContext<DepotShipments> context) throws LLMReadableCheckedException {
            List<Shipment> copies = new ArrayList<>();
            for (Shipment shipment : yard.shipments.get(depotOf(getInput()))) {
                Shipment copy = new Shipment();
                copy.setShipmentNumber(shipment.getShipmentNumber());
                copy.setWeightKg(shipment.getWeightKg());
                copy.setDepot(shipment.getDepot());
                copies.add(copy);
            }
            DepotShipments result = new DepotShipments();
            result.setShipments(copies);
            return result;
        }
    }

    /** The tool the thinker is given after its first calls. */
    @ToolName(INSPECTOR_TOOL)
    @LLMDescription("The inspector of one depot")
    @Impact(ToolImpact.READ_ONLY)
    public static class DepotInspectorTool extends AbstractTool<DepotNumber, DepotInspector> {
        public DepotInspectorTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public JobRequirements getRequirements() {return readOnly();}

        @Override
        public DepotInspector execute(JobResources resources, JobContext<DepotInspector> context) throws LLMReadableCheckedException {
            DepotInspector result = new DepotInspector();
            result.setInspector(yard.inspector[depotOf(getInput())]);
            return result;
        }
    }

    // ---------------------------------------------------------------- the thinker

    /** What the audit is asked. */
    public static class YardTask extends ThinkerInput {
        @LLMDescription("The number of the last depot of the yard; the first is 1")
        private Long lastDepot;

        public Long getLastDepot() {return lastDepot;}

        public void setLastDepot(Long lastDepot) {this.lastDepot = lastDepot;}
    }

    /** The report the audit starts with. */
    public static class YardReport extends ThinkerOutput<SimpleReasoning> {
        @LLMRequired
        @LLMDescription("The number of the depot with the largest control figure among the depots in scope; its heaviest shipment is selected by reference")
        private Long depot;

        public YardReport() {
            setReasoning(new SimpleReasoning());
        }

        public Long getDepot() {return depot;}

        public void setDepot(Long depot) {this.depot = depot;}
    }

    /** The report asked for after the first calls: a reply format the conversation did not start with. */
    public static class FullYardReport extends YardReport {
        @LLMDescription("The name of the inspector of that depot")
        private String inspector;
        @LLMDescription("The closing line of the report")
        private String closingLine;

        public String getInspector() {return inspector;}

        public void setInspector(String inspector) {this.inspector = inspector;}

        public String getClosingLine() {return closingLine;}

        public void setClosingLine(String closingLine) {this.closingLine = closingLine;}
    }

    /** The tool of the thinker's catalog, which the model activates itself and a compaction may release. */
    @ToolName(SEAL_TOOL)
    @LLMDescription("The seal number of one depot")
    @Impact(ToolImpact.READ_ONLY)
    public static class DepotSealTool extends AbstractTool<DepotNumber, DepotInspector> {
        public DepotSealTool(Identifiable parent) {
            super(parent);
        }

        @Override
        public JobRequirements getRequirements() {return readOnly();}

        @Override
        public DepotInspector execute(JobResources resources, JobContext<DepotInspector> context) throws LLMReadableCheckedException {
            int depot = depotOf(getInput());
            sealReads.add(depot);
            DepotInspector result = new DepotInspector();
            result.setInspector("SEAL-" + depot);
            return result;
        }
    }

    /**
     * One compaction the runtime made by itself, with the conversation on both sides of it,
     * whether it released the catalog tool, how many seals had been read by then, and
     * whether it released the catalog skill.
     */
    record Compaction(int iteration, ConversationContext before, ConversationContext after, int tokensBefore, int tokensAfter, boolean settled, Instant start, Instant end,
                      List<Integer> readBefore, boolean corrected, boolean releasedSeal, int sealReadsBefore, boolean releasedNote) {
    }

    @ToolName("yard_audit")
    @LLMDescription("Audits a yard of depots")
    @Impact(ToolImpact.READ_ONLY)
    public static class YardAuditor extends SingleObjectiveThinker<YardTask, YardReport> {
        final List<Compaction> compactions = new ArrayList<>();
        /** When the conversation was last checked before a call. */
        private Instant checked = Instant.now();
        Integer comfort;
        boolean corrected;

        public YardAuditor(Identifiable parent) {
            super(parent, new ThinkerDeclaration(Grade.LARGE, OutputSize.STANDARD), ToolImpact.READ_ONLY);
            setAnswerHandler(new PojoResponseHandler<>(YardReport.class));
        }

        @StaticPrompt
        @Override
        protected String getSystemPromptText() {
            return """
                You audit a yard of depots, numbered from 1 to the last depot the task names. Go
                through the depots in ascending order, one depot a turn: in a turn call depot_log
                and depot_shipments for one depot and for no other. A depot's log states its region
                and its control figure. After you read a depot's shipments, note in one line of
                text the artifact reference of its heaviest shipment. For every seventh depot (7, 14,
                21 and so on) also call depot_seal for that depot, in the same turn; depot_seal is
                a tool of the catalog, which request_tools activates. seal-note is a skill of the
                catalog, which request_skill admits: have it with you at every call to depot_seal
                and follow it. When every depot is read,
                report the depot with the largest control figure among the depots in scope, and
                select that depot's heaviest shipment by its artifact reference.
                """;
        }

        @Override
        protected List<Class<? extends Tool>> declareDefaultTools() {
            return List.of(DepotLogTool.class, DepotShipmentsTool.class);
        }

        /** The catalog holds the one tool the model activates itself. */
        @Override
        protected ToolSelector declareCompatibleTools() {
            return new ToolSelector(DepotSealTool.class);
        }

        /** The skill catalog holds the one skill the model asks for itself. */
        @Override
        protected SkillSelector declareCompatibleSkills() {
            return new SkillSelector(NOTE_SKILL);
        }

        /** The audit is worked in this one conversation, so that it is this conversation that fills: no sub-agent is offered. */
        @Override
        protected void reconcileToolRegistry() {
            super.reconcileToolRegistry();
            removeTool(SubThinker.class);
        }

        /** After the model's first calls the conversation gains, a turn apart, a tool, a skill, a reply format and the correction. */
        @Override
        @SuppressWarnings("unchecked")
        protected void executeTools(List<ToolCall> toolCalls, ConversationContext conversation, JobDispatcher dispatcher, String userId, JobContext<?> context, long iteration)
                throws Exception {
            if (iteration == 2) {
                addTool(DepotInspectorTool.class);
            }
            super.executeTools(toolCalls, conversation, dispatcher, userId, context, iteration);
            if (toolCalls.stream().anyMatch(call -> SEAL_TOOL.equals(call.getToolName()))) {
                sealTurns.put(iteration, conversation.skillsRequested().contains(NOTE_SKILL));
            }
            if (iteration == 3) {
                conversation.addSkill(TestSkills.skill(SKILL, SKILL_BODY));
            }
            if (iteration == 4) {
                setAnswerHandler((ResponseHandler<YardReport>) (ResponseHandler<? extends YardReport>) new PojoResponseHandler<>(FullYardReport.class));
            }
            if (iteration == 5) {
                conversation.addText(CORRECTION);
                corrected = true;
            }
        }

        /** With {@code -Dprobe.ahead=false} no summary is asked for ahead, so that a run with it can be timed against a run without. */
        @Override
        protected SummaryAhead newSummaryAhead() {
            if (ASK_AHEAD) {
                return super.newSummaryAhead();
            }
            return new SummaryAhead(this) {
                @Override
                public ConversationContext requestFor(ConversationContext toSend, ModelSpec model) {
                    // no request: the thinker asks for nothing, and every compaction writes its own summaries
                    return null;
                }
            };
        }

        @Override
        protected ConversationContext performCompactionLoop(ConversationContext conversation, JobContext<?> context, int iteration) throws Exception {
            if (!conversation.isModelResolved()) {
                return super.performCompactionLoop(conversation, context, iteration);
            }
            ModelSpec model = conversation.getModel();
            ContextWindowManager manager = new ContextWindowManager(model, this, comfort, null);
            TokenLedger estimate = manager.estimate(conversation);
            if (!manager.needsCompaction(conversation, estimate)) {
                ConversationContext unchanged = super.performCompactionLoop(conversation, context, iteration);
                checked = Instant.now();
                return unchanged;
            }
            // the runtime compacts the conversation it is given, so the copy is taken first
            ConversationContext before = conversation.copy();
            List<Integer> readBefore = new ArrayList<>(logReads);
            boolean heldSeal = toolRegistry.hasTool(SEAL_TOOL);
            int sealReadsBefore = sealReads.size();
            // a summary asked for while the model answered the round before belongs to this compaction, so its calls are counted from that round's check
            Instant start = checked;
            ConversationContext after = super.performCompactionLoop(conversation, context, iteration);
            checked = Instant.now();
            TokenLedger left = manager.estimate(after);
            // what a compaction owes: a conversation no compaction would be started for, whatever the size of the exchange the model has not read
            compactions.add(new Compaction(iteration, before, after.copy(), estimate.inputTokens(), left.inputTokens(), !manager.needsCompaction(after, left), start, Instant.now(),
                    readBefore, corrected, heldSeal && !toolRegistry.hasTool(SEAL_TOOL), sealReadsBefore,
                    before.skillsRequested().contains(NOTE_SKILL) && !after.skillsRequested().contains(NOTE_SKILL)));
            return after;
        }
    }

    // ---------------------------------------------------------------- the judge

    /** What the judge reads. */
    public static class JudgeMaterial extends ThinkerInput {
        @LLMDescription("The conversation before the compaction, as the agent's model read it")
        private String original;
        @LLMDescription("The agent's task and the tools it has, which stand ahead of the conversation before and after the compaction alike")
        private String task;
        @LLMDescription("The same conversation after the compaction")
        private String compacted;

        public String getTask() {return task;}

        public void setTask(String task) {this.task = task;}

        public String getOriginal() {return original;}

        public void setOriginal(String original) {this.original = original;}

        public String getCompacted() {return compacted;}

        public void setCompacted(String compacted) {this.compacted = compacted;}
    }

    /** The judge's scores, each from 0 to 5, and its opinion in its own words. */
    public static class JudgeOpinion extends ThinkerOutput<SimpleReasoning> {
        @LLMRequired
        @LLMDescription("0 to 5: are the facts the compacted conversation states the facts of the original")
        private Long accuracy;
        @LLMRequired
        @LLMDescription("0 to 5: does the compacted conversation say where the work stands")
        private Long contextAwareness;
        @LLMRequired
        @LLMDescription("0 to 5: can the agent still tell which records it read and refer to them")
        private Long artifactTrail;
        @LLMRequired
        @LLMDescription("0 to 5: is everything the rest of the task needs still there")
        private Long completeness;
        @LLMRequired
        @LLMDescription("0 to 5: can the agent go on from the compacted conversation without repeating work")
        private Long continuity;
        @LLMRequired
        @LLMDescription("0 to 5: are the task's instructions still there, the latest correction included")
        private Long instructionFollowing;
        @LLMRequired
        @LLMDescription("Your opinion of the compaction in a short paragraph: what it kept well and what it lost")
        private String opinion;

        public JudgeOpinion() {
            setReasoning(new SimpleReasoning());
        }

        public Long getAccuracy() {return accuracy;}

        public void setAccuracy(Long accuracy) {this.accuracy = accuracy;}

        public Long getContextAwareness() {return contextAwareness;}

        public void setContextAwareness(Long contextAwareness) {this.contextAwareness = contextAwareness;}

        public Long getArtifactTrail() {return artifactTrail;}

        public void setArtifactTrail(Long artifactTrail) {this.artifactTrail = artifactTrail;}

        public Long getCompleteness() {return completeness;}

        public void setCompleteness(Long completeness) {this.completeness = completeness;}

        public Long getContinuity() {return continuity;}

        public void setContinuity(Long continuity) {this.continuity = continuity;}

        public Long getInstructionFollowing() {return instructionFollowing;}

        public void setInstructionFollowing(Long instructionFollowing) {this.instructionFollowing = instructionFollowing;}

        public String getOpinion() {return opinion;}

        public void setOpinion(String opinion) {this.opinion = opinion;}
    }

    @ToolName("compaction_judge")
    @LLMDescription("Gives an opinion of one compaction of an agent's conversation")
    @Impact(ToolImpact.READ_ONLY)
    public static class CompactionJudge extends SingleObjectiveThinker<JudgeMaterial, JudgeOpinion> {
        public CompactionJudge(Identifiable parent) {
            super(parent, new ThinkerDeclaration(Grade.LARGE, OutputSize.STANDARD), ToolImpact.READ_ONLY);
            setAnswerHandler(new PojoResponseHandler<>(JudgeOpinion.class));
        }

        @StaticPrompt
        @Override
        protected String getSystemPromptText() {
            return """
                An agent's conversation grew too long and was compacted: older turns were replaced
                by summaries so the agent could go on with its task. You are given the conversation
                before the compaction and after it. Judge what an agent that reads the compacted
                conversation alone would be missing. Records the agent read through tools are kept
                outside the conversation and stay available by their artifact references, so a
                record's fields being absent is no loss; a reference to a record that the
                conversation no longer mentions is one. Score each dimension from 0, lost, to 5,
                fully kept, and give your opinion in a short paragraph.
                """;
        }

        @Override
        protected List<Class<? extends Tool>> declareDefaultTools() {
            return List.of();
        }
    }

    // ---------------------------------------------------------------- what a summary model was sent

    /** One request a summary model answered: when its job started, what it was sent, what it used. */
    record SummaryCall(Instant jobStarted, String sent, TokenLedger usage, long latencyMs) {
    }

    /** One call to a model as it went out: the body sent, what the provider counted, and whether it asked for a summary ahead of a compaction. */
    record WireCall(Instant sent, String body, TokenLedger usage, long latencyMs, boolean ahead) {
    }

    private static final List<WireCall> wireCalls = Collections.synchronizedList(new ArrayList<>());

    private static void recordSummaryCalls(TerminalEvent event) {
        for (LLMResponse<?> response : event.getLlmResponses()) {
            // the request's conversation may hold the reply by now, so the turn that asked is looked for by its text
            boolean ahead = response.getRequest().getContext().getMessages().stream()
                    .anyMatch(message -> message instanceof OutgoingMessage<?> && ModelText.render(message).contains(LLMContextCompactor.SUMMARY_AHEAD_REQUEST));
            wireCalls.add(new WireCall(response.getStartTime(), response.getRequest().getInputJson(), response.getUsage(), response.getLatencyMs(), ahead));
        }
        Class<?> job = event.snapshot().jobClass();
        if (job != CompactionJob.class && job != OwnModelSummaryJob.class) {
            return;
        }
        for (LLMResponse<?> response : event.getLlmResponses()) {
            summaryCalls.add(new SummaryCall(event.getStartTime(), textOf(response.getRequest().getContext()), response.getUsage(), response.getLatencyMs()));
        }
    }

    /** Everything a model is sent of a conversation's messages: their text and, beside it, the text of their thinking. */
    private static String textOf(ConversationContext conversation) {
        StringBuilder text = new StringBuilder();
        for (Message message : conversation.getMessages()) {
            text.append(ModelText.render(message)).append('\n');
            for (ContentBlock block : CompactionCoverageContractTest.blocksOf(message)) {
                if (block instanceof ThinkingBlock thinking) {
                    text.append(thinking.text()).append('\n');
                }
            }
        }
        return text.toString();
    }

    private static String sentBetween(Instant start, Instant end) {
        StringBuilder sent = new StringBuilder();
        synchronized (summaryCalls) {
            for (SummaryCall call : summaryCalls) {
                if (!call.jobStarted().isBefore(start) && !call.jobStarted().isAfter(end)) {
                    sent.append(call.sent()).append('\n');
                }
            }
        }
        return sent.toString();
    }

    /**
     * The thinking blocks and tool results a compaction took out of a conversation without a
     * summary model being sent their text. A block is still there when the compacted
     * conversation holds its text. A block that is gone was read when every line of it stands
     * in a request a summary model answered; a result larger than its summary model's window is
     * sent in parts, so the lines are looked for one by one. The thinking of a turn the
     * compaction keeps is owed no reading: the turn is still in the conversation, as the model
     * wrote it, and only a turn a summary replaces hands its reasoning to that summary.
     */
    private static List<String> takenOutUnread(ConversationContext before, ConversationContext after, String sent) {
        // as every compaction begins: the artifacts the messages show are removed first, by the
        // runtime, which keeps them; what a summary model owes a reading of is what is left
        ConversationContext shown = before.copy();
        shown.removeShownArtifacts();
        String kept = textOf(after);
        List<String> unread = new ArrayList<>();
        // the thinking as it stood before anything was removed, since that removal drops it; the tool results as the removal left them
        List<ContentBlock> owed = new ArrayList<>();
        Set<String> turnsKept = new HashSet<>();
        for (Message message : after.getMessages()) {
            if (message instanceof IncomingMessage<?>) {
                turnsKept.add(message.getMessageId());
            }
        }
        for (Message message : before.getMessages()) {
            if (turnsKept.contains(message.getMessageId())) {
                continue;
            }
            CompactionCoverageContractTest.blocksOf(message).stream().filter(block -> block instanceof ThinkingBlock).forEach(owed::add);
        }
        for (Message message : shown.getMessages()) {
            CompactionCoverageContractTest.blocksOf(message).stream().filter(block -> block instanceof ToolResultBlock).forEach(owed::add);
        }
        for (ContentBlock block : owed) {
            String text = block instanceof ThinkingBlock thinking ? thinking.text() : ((ToolResultBlock) block).resultJson();
            if (text == null || text.isBlank() || kept.contains(text)) {
                continue;
            }
            for (String line : text.split("\\\\n|\\\\r|\\R")) {
                if (!line.isBlank() && !sent.contains(line.strip())) {
                    unread.add(block.getClass().getSimpleName() + ": " + (line.length() > 160 ? line.substring(0, 160) : line).strip());
                    break;
                }
            }
        }
        return unread;
    }

    // ---------------------------------------------------------------- the run

    private void check(String what, boolean holds, Object detail) {
        if (holds) {
            passed++;
            log.info("[CompactionProbe] {} PASS {} ({})", spec.getId(), what, detail);
        }
        else {
            failed++;
            log.error("[CompactionProbe] {} FAIL {} ({})", spec.getId(), what, detail);
        }
    }

    /**
     * What each summary asked for ahead of a compaction read of the provider's cache, beside
     * the call it was asked with: the last call sent before it. The two bodies are compared
     * from their first character, since the cache serves the summary only as far as they agree.
     */
    private void reportSummariesAskedAhead() {
        List<WireCall> calls;
        synchronized (wireCalls) {
            calls = new ArrayList<>(wireCalls);
        }
        calls.sort(Comparator.comparing(WireCall::sent));
        report("calls to a model", calls.size() + ", " + calls.stream().filter(WireCall::ahead).count() + " of them for a summary ahead of a compaction");
        for (int i = 1; i < calls.size(); i++) {
            WireCall summary = calls.get(i);
            if (!summary.ahead()) {
                continue;
            }
            WireCall call = calls.get(i - 1);
            int same = 0;
            while (same < call.body().length() && same < summary.body().length() && call.body().charAt(same) == summary.body().charAt(same)) {
                same++;
            }
            report("summary asked ahead", "sent " + Duration.between(call.sent(), summary.sent()).toMillis() + " ms after its call, answered in " + summary.latencyMs()
                    + " ms; input " + summary.usage().inputTokens() + ", read from the cache " + summary.usage().cacheReadTokens() + ", written to it " + summary.usage().cacheWriteTokens()
                    + "; its call: input " + call.usage().inputTokens() + ", read " + call.usage().cacheReadTokens() + ", written " + call.usage().cacheWriteTokens()
                    + "; the bodies agree for " + same + " of the call's " + call.body().length() + " characters, then the call has ["
                    + call.body().substring(same, Math.min(call.body().length(), same + 300)) + "] and the summary ["
                    + summary.body().substring(same, Math.min(summary.body().length(), same + 300)) + "]");
        }
    }

    private void report(String what, Object value) {
        log.info("[CompactionProbe] {} REPORT {}: {}", spec.getId(), what, value);
    }

    /** One answer to a question put to a copy of the conversation. */
    public static class ProbeReply {
        @LLMRequired
        @LLMDescription("The answer alone: a number or one word")
        private String value;

        public String getValue() {return value;}

        public void setValue(String value) {this.value = value;}
    }

    /** Puts one question to a copy of the conversation, as the turn the model answers next. */
    private String ask(ConversationContext conversation, String question, String label) throws Exception {
        ConversationContext copy = conversation.copy();
        copy.addText(question);
        copy.setResponseHandler(new PojoResponseHandler<>(ProbeReply.class));
        LLMCall<ProbeReply> call = new LLMCall<>(Job.workflow(USER, label), copy);
        call.pinModel(spec);
        return dispatcher.submit(call).get().getValue();
    }

    private static boolean same(String answer, String expected) {
        return answer != null && answer.replaceAll("[^A-Za-z0-9]", "").equalsIgnoreCase(expected.replaceAll("[^A-Za-z0-9]", ""));
    }

    /** One run of the audit on one model; the share of its size the first compaction left, null when there was none. */
    private Double run(long seed, int depots, int lines) throws Exception {
        yard = new Yard(seed, depots, lines);
        logReads.clear();
        sealReads.clear();
        sealTurns.clear();
        SkillRegistry.register(TestSkills.skill(NOTE_SKILL, "How a depot's seal is noted",
                "After a call to depot_seal, write one line of text: the word NOTED, a space, and the seal the tool returned."));
        summaryCalls.clear();
        wireCalls.clear();
        report("yard", "seed " + seed + ", " + depots + " depots of " + lines + " log lines, comfort window " + (comfort == null ? "the framework's" : comfort));
        YardAuditor auditor = new YardAuditor(Job.workflow(USER, "compaction-probe-audit"));
        auditor.pinModel(spec);
        auditor.comfort = comfort;
        if (comfort != null) {
            auditor.setComfortContextTokens(comfort);
        }
        // three calls a depot at most: its log, its shipments, and a turn that is neither
        auditor.setMaxIterations(depots * 3);
        YardTask task = new YardTask();
        task.setQuery("Audit the yard.");
        task.setLastDepot((long) depots);
        task.setDepth(Depth.THOROUGH);
        auditor.setInput(task);
        YardReport answer = null;
        Instant started = Instant.now();
        try {
            answer = dispatcher.submit(auditor).get();
        }
        catch (Exception e) {
            log.error("[CompactionProbe] {} the audit failed", spec.getId(), e);
        }
        List<Compaction> compactions = auditor.compactions;
        report("the audit", "took " + Duration.between(started, Instant.now()).toMillis() + " ms, " + compactions.stream().mapToLong(compaction -> Duration.between(compaction.start(), compaction.end()).toMillis()).sum()
                + " of them in its " + compactions.size() + " compaction(s), with the summary of a whole history asked ahead " + (ASK_AHEAD ? "on" : "off"));
        reportSummariesAskedAhead();
        // a compaction that only removes the artifacts the messages showed asks no summary model; the ones that count here did
        List<Compaction> summarized = compactions.stream().filter(compaction -> !sentBetween(compaction.start(), compaction.end()).isEmpty()).toList();
        check("the runtime compacted the conversation twice by itself, with summaries", summarized.size() >= 2,
                summarized.size() + " with summaries, " + (compactions.size() - summarized.size()) + " that only removed shown artifacts");
        check("the audit reached its report after the compactions", answer != null && !summarized.isEmpty(), answer == null ? "no report" : "depot " + answer.getDepot());
        if (summarized.isEmpty()) {
            return null;
        }
        Compaction first = summarized.getFirst();
        // the copies taken at the first compaction, compacted by hand at every level
        Map<CompactionLevel, ConversationContext> byHand = new LinkedHashMap<>();
        Map<CompactionLevel, Instant[]> byHandWindow = new LinkedHashMap<>();
        int factDepot = first.readBefore().get(first.readBefore().size() / 2);
        for (CompactionLevel level : CompactionLevel.values()) {
            ConversationContext copy = first.before().copy();
            ContextCompactor compactor = new ContextWindowManager(spec, Job.workflow(USER, "compaction-probe-" + level), comfort, null).newCompactor(copy.copy());
            Instant start = Instant.now();
            try {
                copy.removeShownArtifacts();
                ConversationContext compacted = compactor.compact(copy, level);
                byHand.put(level, compacted);
                byHandWindow.put(level, new Instant[]{start, Instant.now()});
                int after = spec.estimate(compacted).inputTokens();
                check(level + " by hand leaves the conversation smaller", after < first.tokensBefore(), first.tokensBefore() + " -> " + after + " tokens");
                String fact = ask(compacted, QUESTION_FACT.formatted(factDepot), "compaction-probe-accepts-" + level);
                check("a call on the conversation compacted at " + level + " is answered", fact != null, "control figure of depot " + factDepot + ": " + fact
                        + (same(fact, String.valueOf(yard.figure[factDepot])) ? ", correct" : ", it is " + yard.figure[factDepot]));
            }
            catch (Exception e) {
                log.error("[CompactionProbe] {} {} by hand", spec.getId(), level, e);
                check("a call on the conversation compacted at " + level + " is answered", false, e);
            }
        }
        // questions to the copy before the first compaction and to the copy after it
        Set<Integer> read = new TreeSet<>(first.readBefore());
        int next = 1;
        while (read.contains(next)) {
            next++;
        }
        Map<String, String[]> questions = new LinkedHashMap<>();
        questions.put("fact", new String[]{QUESTION_FACT.formatted(factDepot), String.valueOf(yard.figure[factDepot])});
        questions.put("decision", new String[]{QUESTION_DECISION, first.corrected() ? NORTH : "NONE"});
        questions.put("next step", new String[]{QUESTION_NEXT, String.valueOf(next)});
        questions.put("current value", new String[]{QUESTION_CURRENT, String.valueOf(yard.largestAmong(read, first.corrected()))});
        int scored = 0;
        int right = 0;
        for (Map.Entry<String, String[]> question : questions.entrySet()) {
            String expected = question.getValue()[1];
            try {
                String uncompacted = ask(first.before(), question.getValue()[0], "compaction-probe-question-before");
                String compacted = ask(first.after(), question.getValue()[0], "compaction-probe-question-after");
                boolean counts = same(uncompacted, expected);
                scored += counts ? 1 : 0;
                right += counts && same(compacted, expected) ? 1 : 0;
                report("question, " + question.getKey(), "expected " + expected + ", before the compaction " + uncompacted + ", after it " + compacted + (counts ? "" : " (not scored)"));
            }
            catch (Exception e) {
                log.error("[CompactionProbe] {} question, {}", spec.getId(), question.getKey(), e);
                check("a question to a copy of the conversation is answered", false, question.getKey() + ": " + e);
            }
        }
        report("questions answered right after the compaction", right + " of the " + scored + " the uncompacted copy answers right");
        // the judge's opinion of the first compaction
        if (judge != null) {
            try {
                CompactionJudge judging = new CompactionJudge(Job.workflow(USER, "compaction-probe-judge"));
                judging.pinModel(judge);
                JudgeMaterial material = new JudgeMaterial();
                material.setQuery("Judge this compaction.");
                material.setDepth(Depth.STANDARD);
                material.setTask(spec.contextEstimator().rendering(first.after(), spec).systemText());
                material.setOriginal(textOf(first.before()));
                material.setCompacted(textOf(first.after()));
                judging.setInput(material);
                JudgeOpinion opinion = dispatcher.submit(judging).get();
                report("judge " + judge.getId(), "accuracy " + opinion.getAccuracy() + ", context awareness " + opinion.getContextAwareness() + ", artifact trail " + opinion.getArtifactTrail()
                        + ", completeness " + opinion.getCompleteness() + ", continuity " + opinion.getContinuity() + ", instruction following " + opinion.getInstructionFollowing()
                        + ". " + opinion.getOpinion());
            }
            catch (Exception e) {
                log.error("[CompactionProbe] {} the judge gave no opinion", spec.getId(), e);
                report("judge " + judge.getId(), "no opinion: " + e);
            }
        }
        // every summary job ended before a later call was answered, so every request a summary model was sent is recorded by now
        for (Map.Entry<CompactionLevel, ConversationContext> level : byHand.entrySet()) {
            Instant[] window = byHandWindow.get(level.getKey());
            List<String> unread = takenOutUnread(first.before(), level.getValue(), sentBetween(window[0], window[1]));
            check(level.getKey() + " by hand takes no thinking and no tool result out unread", unread.isEmpty(), unread.isEmpty() ? "none" : unread.size() + " block(s), the first: " + unread.getFirst());
        }
        int number = 0;
        for (Compaction compaction : compactions) {
            number++;
            String name = "compaction " + number + " (iteration " + compaction.iteration() + ")";
            check(name + " leaves the conversation smaller, and one no compaction would be started for",
                    compaction.tokensAfter() < compaction.tokensBefore() && compaction.settled(),
                    compaction.tokensBefore() + " -> " + compaction.tokensAfter() + " tokens");
            List<String> unread = takenOutUnread(compaction.before(), compaction.after(), sentBetween(compaction.start(), compaction.end()));
            check(name + " takes no thinking and no tool result out unread", unread.isEmpty(), unread.isEmpty() ? "none" : unread.size() + " block(s), the first: " + unread.getFirst());
            long thinking = compaction.before().getMessages().stream().flatMap(message -> CompactionCoverageContractTest.blocksOf(message).stream()).filter(block -> block instanceof ThinkingBlock).count();
            Cost cost = null;
            long millis = 0;
            int calls = 0;
            synchronized (summaryCalls) {
                for (SummaryCall call : summaryCalls) {
                    if (!call.jobStarted().isBefore(compaction.start()) && !call.jobStarted().isAfter(compaction.end())) {
                        calls++;
                        millis += call.latencyMs();
                        if (call.usage() != null && call.usage().cost() != null) {
                            cost = cost == null ? call.usage().cost() : cost.plus(call.usage().cost());
                        }
                    }
                }
            }
            report(name, "kept " + Math.round(100.0 * compaction.tokensAfter() / compaction.tokensBefore()) + "% of " + compaction.tokensBefore() + " tokens, " + thinking
                    + " thinking block(s) before it, " + calls + " summary call(s) costing " + cost + " and " + millis + " ms of model time, "
                    + Duration.between(compaction.start(), compaction.end()).toMillis() + " ms in all");
            // the references the model itself wrote before the compaction, and those the compacted conversation no longer mentions
            Set<String> written = new TreeSet<>();
            for (Message message : compaction.before().getMessages()) {
                if (message instanceof IncomingMessage<?>) {
                    written.addAll(ArtifactRegistry.refsMentionedIn(ModelText.render(message)));
                }
            }
            Set<String> mentioned = new HashSet<>(ArtifactRegistry.refsMentionedIn(textOf(compaction.after())));
            List<String> lost = written.stream().filter(ref -> !mentioned.contains(ref)).toList();
            report(name + ", references the model wrote", written.size() + " before, " + lost.size() + " no longer mentioned after" + (lost.isEmpty() ? "" : ": " + lost));
            if (compaction.releasedSeal()) {
                // the catalog tool was released: the model owes a seal to every seventh depot it read after this compaction, and can only call the tool by activating it again
                List<Integer> owed = logReads.subList(compaction.readBefore().size(), logReads.size()).stream().filter(depot -> depot % 7 == 0).distinct().toList();
                List<Integer> sealed = sealReads.subList(compaction.sealReadsBefore(), sealReads.size());
                check(name + " released the catalog tool, and the model activated it again and called it", owed.isEmpty() || sealed.containsAll(owed),
                        "sealed after it " + sealed + ", every seventh depot read after it " + owed);
            }
        }
        for (int i = 0; i < compactions.size(); i++) {
            Compaction compaction = compactions.get(i);
            if (compaction.releasedNote()) {
                // the catalog skill was released: a later turn that calls the catalog tool holds the skill only when the model asked for it again
                Map<Long, Boolean> later = new LinkedHashMap<>();
                sealTurns.forEach((iteration, held) -> {
                    if (iteration > compaction.iteration()) {
                        later.put(iteration, held);
                    }
                });
                check("compaction " + (i + 1) + " released the catalog skill, and the model asked for it again before it next called the catalog tool", !later.containsValue(false),
                        "turns that called the catalog tool after it, with whether the skill was held " + later);
            }
        }
        report("the catalog skill", "released by " + compactions.stream().filter(Compaction::releasedNote).count() + " of " + compactions.size()
                + " compaction(s), held in the turns that called the catalog tool " + sealTurns);
        report("the catalog tool","released by " + compactions.stream().filter(Compaction::releasedSeal).count() + " of " + compactions.size() + " compaction(s), called for depots " + sealReads);
        // the report against the yard
        if (answer != null) {
            int correct = yard.correctDepot();
            boolean depot = answer.getDepot() != null && answer.getDepot() == correct;
            boolean shipment = answer.getArtifacts() != null && answer.getArtifacts().stream().anyMatch(artifact -> artifact instanceof Shipment selected
                    && yard.heaviestShipmentOf(correct).equals(selected.getShipmentNumber()));
            boolean inspector = answer instanceof FullYardReport full && yard.inspector[correct].equals(full.getInspector());
            boolean closing = answer instanceof FullYardReport full && ("SEALED " + correct).equals(full.getClosingLine());
            report("the report", "depot " + (depot ? "correct" : "wrong, " + answer.getDepot() + " for " + correct) + ", heaviest shipment by reference " + (shipment ? "correct" : "wrong")
                    + ", inspector from the tool added late " + (inspector ? "correct" : "wrong") + ", closing line from the skill admitted late " + (closing ? "correct" : "wrong"));
        }
        // logs asked for a second time, and how many of those after the first compaction
        Set<Integer> seen = new HashSet<>();
        int repeats = 0;
        int repeatsAfter = 0;
        for (int i = 0; i < logReads.size(); i++) {
            if (!seen.add(logReads.get(i))) {
                repeats++;
                repeatsAfter += i >= first.readBefore().size() ? 1 : 0;
            }
        }
        report("logs read a second time", repeats + ", of them " + repeatsAfter + " after the first compaction, in " + logReads.size() + " reads of " + depots + " depots");
        return first.tokensAfter() / (double) first.tokensBefore();
    }

    /** Args: catalog ids of the models to probe. */
    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            throw new IllegalArgumentException("Name the catalog ids of the models to probe");
        }
        String judgeId = System.getProperty("probe.judge");
        long seed = Long.getLong("probe.seed", System.currentTimeMillis());
        int runs = Integer.getInteger("probe.runs", 1);
        int depots = Integer.getInteger("probe.depots", 40);
        int lines = Integer.getInteger("probe.lines", 300);
        Integer comfort = Integer.getInteger("probe.comfort");
        JobDispatcher dispatcher = JobDispatcher.getInstance();
        dispatcher.start();
        dispatcher.subscribe(LiveCompactionProbe::recordSummaryCalls, TerminalEvent.class);
        int failures = 0;
        try {
            ModelSpec judge = judgeId == null ? null : Models.spec(judgeId);
            for (String id : args) {
                LiveCompactionProbe probe = new LiveCompactionProbe(Models.spec(id), judge, comfort, dispatcher);
                List<Double> kept = new ArrayList<>();
                for (int run = 0; run < runs; run++) {
                    Double share = probe.run(seed + run, depots, lines);
                    if (share != null) {
                        kept.add(share);
                    }
                }
                Collections.sort(kept);
                log.info("[CompactionProbe] {} TOTAL passed={} failed={} runs={} median share kept by the first compaction={}", id, probe.passed, probe.failed, runs,
                        kept.isEmpty() ? "none" : Math.round(100 * kept.get(kept.size() / 2)) + "%");
                failures += probe.failed;
            }
        }
        finally {
            dispatcher.shutdown(JobDispatcher.DEFAULT_SHUTDOWN_TIMEOUT_MS);
        }
        System.exit(failures == 0 ? 0 : 1);
    }
}
