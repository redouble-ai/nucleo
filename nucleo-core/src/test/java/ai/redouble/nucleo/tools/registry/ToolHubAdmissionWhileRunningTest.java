/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.tools.registry;

import ai.redouble.nucleo.guardrails.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.models.*;
import ai.redouble.nucleo.prompt.skill.*;
import ai.redouble.nucleo.tools.*;
import ai.redouble.nucleo.tools.builtin.*;
import ai.redouble.nucleo.tools.thinking.*;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A rule registered on {@link ToolHub} decides the grant while the thinker runs, whichever
 * way the request reaches the hub: on the thinker's own thread, as a catalog tool called by
 * name does, or on the thread of a job of the thinker, as {@code request_tools} and
 * {@code request_skill} do. The rule's own verdict is the answer each way, for a tool and
 * for a skill. A guardrail whose live parent is no ancestor of the job that submits it is
 * refused.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-29)
 */
public class ToolHubAdmissionWhileRunningTest {
    private static final Skill CITE = SkillFixtures.skill("running.cite", "How to cite.", "ai.example.running");

    @BeforeAll
    static void startDispatcher() {
        // admission guardrails are jobs; nothing here ever calls a model
        JobDispatcher.getInstance().start();
    }

    @BeforeEach
    void freshHub() {
        ToolHub.getInstance().resetAll();
        SkillRegistry.register(CITE);
        PassingGuard.parents.clear();
    }

    /** What the hub is asked while the thinker runs. */
    private interface Asking<R> {
        R ask(RunningThinker thinker, ConversationContext conversation) throws Exception;
    }

    /** A thinker that asks the hub from inside its own run, on its own thread or through a job of its own. */
    static class RunningThinker extends AbstractThinker<VoidThinkerInput, VoidThinkerOutput> {
        private final Asking<?> asking;
        private final boolean throughAJob;
        Object answered;

        RunningThinker(Asking<?> asking, boolean throughAJob) {
            super(Job.workflow("u1", "admission-while-running-test"), new ThinkerDeclaration(Grade.SMALL, OutputSize.COMPACT), false);
            this.asking = asking;
            this.throughAJob = throughAJob;
        }

        @Override
        protected List<Class<? extends Tool>> declareDefaultTools() {
            return List.of();
        }

        @Override
        protected ToolSelector declareCompatibleTools() {
            return new ToolSelector(DateCalculatorTool.class);
        }

        @Override
        protected SkillSelector declareCompatibleSkills() {
            return new SkillSelector("running.cite");
        }

        @Override
        public Depth getDepth() {
            return Depth.STANDARD;
        }

        ToolRegistry registry() {
            return toolRegistry;
        }

        @Override
        protected void runThinkingLoop(ConversationContext conversation, JobContext<VoidThinkerOutput> context) throws LLMReadableCheckedException {
            try {
                answered = throughAJob
                        ? JobDispatcher.getInstance().submit(new Asker(this, conversation)).get()
                        : asking.ask(this, conversation);
            }
            catch (Exception e) {
                throw LLMReadableCheckedException.unwrap(e);
            }
        }

        @Override
        protected VoidThinkerOutput getResult() {
            return null;
        }
    }

    /** A job of the running thinker that asks the hub on its own thread, as the tool a model asks through does. */
    static class Asker extends AbstractDoer<Void, Object> {
        private final RunningThinker thinker;
        private final ConversationContext conversation;

        Asker(RunningThinker thinker, ConversationContext conversation) {
            super(thinker, "admission-asker");
            this.thinker = thinker;
            this.conversation = conversation;
        }

        @Override
        public Object execute(JobContext<Object> context) throws LLMReadableCheckedException {
            try {
                return thinker.asking.ask(thinker, conversation);
            }
            catch (Exception e) {
                throw LLMReadableCheckedException.unwrap(e);
            }
        }
    }

    static class PassingGuard extends AbstractAdmissionGuardrail {
        static final List<String> parents = Collections.synchronizedList(new ArrayList<>());

        PassingGuard(Identifiable parent) {
            super(parent);
        }

        @Override
        protected void checkAdmission() {
            parents.add(getParentJobId());
        }
    }

    static class DenyingGuard extends AbstractAdmissionGuardrail {
        DenyingGuard(Identifiable parent) {
            super(parent);
        }

        @Override
        protected void checkAdmission() throws GuardrailException {
            throw new GuardrailException("no clearance");
        }
    }

    private static final Asking<RequestToolsResult> TOOL =
            (thinker, conversation) -> ToolHub.getInstance().requestTools(thinker, List.of("calculate_dates"), thinker.registry());
    private static final Asking<RequestSkillResult> SKILL =
            (thinker, conversation) -> ToolHub.getInstance().requestSkills(thinker, List.of("running.cite"), conversation);

    private static Object asked(Asking<?> asking, boolean throughAJob) throws Exception {
        RunningThinker thinker = new RunningThinker(asking, throughAJob);
        JobDispatcher.getInstance().submit(thinker).get();
        assertEquals(thinker.getJobId(), PassingGuard.parents.isEmpty() ? thinker.getJobId() : PassingGuard.parents.getLast(),
                "the guardrail is the thinker's child, as the rule's factory made it");
        return thinker.answered;
    }

    @Test
    void aPassingToolRuleGrantsOnTheThinkersThreadAndThroughAJobOfIt() throws Exception {
        ToolHub.getInstance().registerAdmission(null, DateCalculatorTool.class, PassingGuard::new);
        for (boolean throughAJob : List.of(false, true)) {
            RequestToolsResult result = (RequestToolsResult) asked(TOOL, throughAJob);
            assertEquals(List.of("calculate_dates"), result.getAdmitted(), "through a job: " + throughAJob);
        }
        assertEquals(2, PassingGuard.parents.size(), "the rule ran each time");
    }

    @Test
    void aDenyingToolRuleGivesItsOwnReasonOnTheThinkersThreadAndThroughAJobOfIt() throws Exception {
        ToolHub.getInstance().registerAdmission(null, "calculate_*", DenyingGuard::new);
        for (boolean throughAJob : List.of(false, true)) {
            RequestToolsResult result = (RequestToolsResult) asked(TOOL, throughAJob);
            assertTrue(result.getAdmitted().isEmpty());
            assertEquals("Access denied: no clearance", result.getRejected().get(0).getReason(), "through a job: " + throughAJob);
        }
    }

    @Test
    void aPassingSkillRuleGrantsOnTheThinkersThreadAndThroughAJobOfIt() throws Exception {
        ToolHub.getInstance().registerSkillAdmission(null, "running.*", PassingGuard::new);
        for (boolean throughAJob : List.of(false, true)) {
            RequestSkillResult result = (RequestSkillResult) asked(SKILL, throughAJob);
            assertEquals(List.of("running.cite"), result.getAdmitted(), "through a job: " + throughAJob);
        }
        assertEquals(2, PassingGuard.parents.size(), "the rule ran each time");
    }

    @Test
    void aDenyingSkillRuleGivesItsOwnReasonOnTheThinkersThreadAndThroughAJobOfIt() throws Exception {
        ToolHub.getInstance().registerSkillAdmission(null, "running.*", DenyingGuard::new);
        for (boolean throughAJob : List.of(false, true)) {
            RequestSkillResult result = (RequestSkillResult) asked(SKILL, throughAJob);
            assertTrue(result.getAdmitted().isEmpty());
            assertEquals("Access denied: no clearance", result.getRejected().get(0).getReason(), "through a job: " + throughAJob);
        }
    }

    /** A job that stays live until released, and one that submits a guardrail naming it as parent. */
    static class Waiting extends AbstractDoer<Void, Void> {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        Waiting() {
            super(Job.workflow("u1", "admission-stranger-test"), "waiting");
        }

        @Override
        public Void execute(JobContext<Void> context) throws LLMReadableCheckedException {
            started.countDown();
            try {
                release.await();
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw LLMReadableCheckedException.unwrap(e);
            }
            return null;
        }
    }

    static class Stranger extends AbstractDoer<Void, Void> {
        private final Identifiable other;

        Stranger(Identifiable other) {
            super(Job.workflow("u1", "admission-stranger-test"), "stranger");
            this.other = other;
        }

        @Override
        public Void execute(JobContext<Void> context) throws LLMReadableCheckedException {
            try {
                GuardrailEnforcer.admit(new PassingGuard(other));
            }
            catch (Exception e) {
                throw LLMReadableCheckedException.unwrap(e);
            }
            return null;
        }
    }

    @Test
    void aGuardrailWhoseLiveParentIsNoAncestorOfTheSubmittingJobIsRefused() throws Exception {
        Waiting live = new Waiting();
        JobHandle<Void> waiting = JobDispatcher.getInstance().submit(live);
        assertTrue(live.started.await(10, TimeUnit.SECONDS));
        try {
            ExecutionException refused = assertThrows(ExecutionException.class, () -> JobDispatcher.getInstance().submit(new Stranger(live)).get());
            assertTrue(refused.getCause().getMessage().contains("neither that job nor a descendant of it"), refused.getCause().getMessage());
            assertTrue(PassingGuard.parents.isEmpty(), "the guardrail never ran");
        }
        finally {
            live.release.countDown();
            waiting.get();
        }
    }
}
