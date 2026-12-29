/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness.models;

import ai.redouble.nucleo.*;
import ai.redouble.nucleo.events.*;
import ai.redouble.nucleo.events.retry.*;
import ai.redouble.nucleo.harness.*;
import ai.redouble.nucleo.harness.conversation.*;
import ai.redouble.nucleo.harness.errors.*;
import ai.redouble.nucleo.harness.errors.retry.*;
import ai.redouble.nucleo.harness.llm.*;
import ai.redouble.nucleo.harness.observability.*;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A failed model call is the deployment's picker's to interpret, end to end through real job
 * submission. The dispatcher asks the picker again with the failed attempt in
 * {@link Situation#getAttempts()}, whatever the failure: another entry runs the job again on
 * it and is published as a {@link ModelChangeRetryEvent}; the entry that failed ends the job
 * with the failure, which is what the pickers Nucleo ships answer. Every re-run counts on
 * {@link Job#getUpstreamRetries()}. The picker is not asked about a call that delivered
 * streamed text, a provider's refusal of the content, a pinned seat, or a job that ended on
 * anything but a model call.
 *
 * @author Andrey Santrosyan
 * @since 0.1.8 (2026-12-29)
 */
class FailedModelCallPickerTest {

    private Class<? extends ModelPicker> configured;

    @BeforeAll
    static void startDispatcher() {
        JobDispatcher.getInstance().start();
    }

    @BeforeEach
    void useTheMovingPicker() {
        configured = Settings.get(ModelSettings.class).pickerClass;
        Settings.get(ModelSettings.class).pickerClass = MovingPicker.class;
        ModelPickers.resetForTests();
        MovingPicker.SITUATIONS.clear();
        MovingPicker.moveTo = null;
    }

    @AfterEach
    void restoreThePicker() {
        MovingPicker.moveTo = null;
        Settings.get(ModelSettings.class).pickerClass = configured;
        ModelPickers.resetForTests();
    }

    /**
     * The suite's picker, recording every situation it is asked with. Once a test names an
     * entry to move to, it answers a situation that carries a failed attempt with that entry,
     * as a deployment's own policy would.
     */
    public static class MovingPicker implements ModelPicker {
        static final List<Situation> SITUATIONS = new CopyOnWriteArrayList<>();
        static volatile ModelSpec moveTo;
        private final ModelPicker delegate = new SuiteModelPicker();

        @Override
        public ModelSpec provide(Seat seat, Situation situation) {
            SITUATIONS.add(situation);
            if (moveTo != null && situation.getAttempts() != null) {
                return moveTo;
            }
            return delegate.provide(seat, situation);
        }

        /** The situations that carried a failed attempt: the times the picker was asked about a failure. */
        static List<Situation> askedAboutAFailure() {
            List<Situation> asked = new ArrayList<>();
            for (Situation situation : SITUATIONS) {
                if (situation.getAttempts() != null) {
                    asked.add(situation);
                }
            }
            return asked;
        }
    }

    /** A model client that fails every call with the exception it was handed, after one chunk when it streams. */
    private static class FailingClient implements LLMClient {
        private final RuntimeException failure;

        FailingClient(RuntimeException failure) {
            this.failure = failure;
        }

        @Override
        public <T> LLMResponse<T> singleResponse(LLMRequest<T> request) {
            throw failure;
        }

        @Override
        public <T> LLMResponse<T> streamResponse(LLMRequest<T> request, Consumer<StreamChunk> chunkHandler) {
            chunkHandler.accept(StreamChunk.of("partial"));
            throw failure;
        }

        @Override
        public Double getTemperature() {
            return null;
        }

        @Override
        public void setTemperature(Double temperature) {
        }

        @Override
        public String getModelIdentifier() {
            return "failing-model";
        }

        @Override
        public <T> OutgoingMessage<T> createOutgoingMessage(ResponseHandler<T> responseHandler) {
            return null;
        }

        @Override
        public ContentFormatter getFormatter() {
            return null;
        }

        @Override
        public APIDialect getDialect() {
            return null;
        }

        @Override
        public ModelSpec getModel() {
            return null;
        }

        @Override
        public void setModel(ModelSpec model) {
        }

        @Override
        public String providerRequestId(Exception failure) {
            return null;
        }
    }

    /**
     * A job with one model seat. Each execution takes the next scripted failure and makes a
     * model call that raises it, through the client wrapper every job's calls go through; with
     * no failure left it answers the id of the entry it ran on.
     */
    private static class CallingJob extends AbstractJob<String> {
        final Deque<RuntimeException> callFailures = new ArrayDeque<>();
        ModelSpec pinned;
        boolean streamed;
        RuntimeException ownFailure;
        int upstreamRetries = Job.DEFAULT_UPSTREAM_RETRIES;
        int executions;
        ModelBinding binding;

        CallingJob(Identifiable parent) {
            super(parent, "failed-call-test");
        }

        @Override
        public JobRequirements getRequirements() {
            JobRequirements req = new JobRequirements();
            binding = pinned != null
                    ? req.requireModel(pinned, Depth.IMMEDIATE, 10, OutputDeclaration.of(10))
                    : req.requireModel(Grade.SMALL, Depth.STANDARD, 100, OutputDeclaration.of(50));
            req.setRequiresTransaction(false);
            return req;
        }

        @Override
        public int getUpstreamRetries() {
            return upstreamRetries;
        }

        @Override
        public String execute(JobResources resources, JobContext<String> context) throws Exception {
            executions++;
            if (ownFailure != null) {
                throw ownFailure;
            }
            RuntimeException failure = callFailures.poll();
            if (failure != null) {
                LLMClient client = ObservedClients.observed(new FailingClient(failure), context);
                if (streamed) {
                    client.streamResponse(request(), chunk -> { });
                }
                else {
                    client.singleResponse(request());
                }
            }
            return binding.getModel().getId();
        }

        private static LLMRequest<String> request() {
            ConversationContext conversation = new ConversationContext();
            OutgoingMessage<String> message = new OutgoingMessage<>(StringResponseHandler.instance);
            message.setRole("user");
            message.addText("question");
            conversation.getMessages().add(message);
            return new LLMRequest<>(conversation);
        }
    }

    private static CallingJob job(String name) {
        return new CallingJob(Job.workflow("test-user", name));
    }

    private static Throwable failureOf(CallingJob job) {
        return assertThrows(ExecutionException.class, () -> JobDispatcher.getInstance().submit(job).get()).getCause();
    }

    @Test
    void aFailedCallThatIsNoRetrySignalReachesThePickerWithItsEntryAndItsFailure() {
        for (RuntimeException failure : List.of(
                new UncorrectableRuntimeLLMException("HTTP 401: the key was rejected"),
                new IllegalStateException("an exception of the provider's SDK"))) {
            MovingPicker.SITUATIONS.clear();
            CallingJob job = job("failed-call-reaches-picker");
            job.callFailures.add(failure);
            assertSame(failure, failureOf(job), "the picker answered the entry that failed, so the job ends with the failure as it did before");
            assertEquals(1, job.executions, "and is not run again");
            List<Situation> asked = MovingPicker.askedAboutAFailure();
            assertEquals(1, asked.size(), "the picker is asked once about the failed call");
            assertEquals(1, asked.get(0).getAttempts().size());
            Situation.Attempt attempt = asked.get(0).getAttempts().get(0);
            assertEquals(TestModels.small().getId(), attempt.spec().getId(), "the entry that was called");
            assertSame(failure, attempt.failure(), "the exception it raised");
        }
    }

    @Test
    void anotherEntryFromThePickerRunsTheJobAgainOnItAndIsPublished() throws Exception {
        List<ModelChangeRetryEvent> changes = new CopyOnWriteArrayList<>();
        MessageBus.Subscription subscription = JobDispatcher.getInstance().subscribe(changes::add, ModelChangeRetryEvent.class);
        try {
            MovingPicker.moveTo = TestModels.micro();
            CallingJob job = job("failed-call-moves");
            job.callFailures.add(new UncorrectableRuntimeLLMException("HTTP 401: the key was rejected"));
            assertEquals(TestModels.micro().getId(), JobDispatcher.getInstance().submit(job).get(), "the job ran again on the entry the picker answered");
            assertEquals(2, job.executions);
            long deadline = System.currentTimeMillis() + 5_000;
            while (System.currentTimeMillis() < deadline && changes.isEmpty()) {
                Thread.sleep(20);
            }
            assertEquals(1, changes.size(), "one event for the one seat that moved");
            ModelChangeRetryEvent change = changes.get(0);
            assertEquals(job.getId(), change.snapshot().getJobId());
            assertEquals(TestModels.small().getId(), change.getFromModel());
            assertEquals(TestModels.micro().getId(), change.getToModel());
            assertEquals("UncorrectableRuntimeLLMException", change.getFailureSummary());
        }
        finally {
            subscription.unsubscribe();
        }
    }

    @Test
    void everyReRunCountsOnTheJobsUpstreamRetries() {
        MovingPicker.moveTo = TestModels.micro();
        CallingJob none = job("failed-call-no-budget");
        none.upstreamRetries = 0;
        RuntimeException only = new UncorrectableRuntimeLLMException("HTTP 401");
        none.callFailures.add(only);
        assertSame(only, failureOf(none), "a job that allows no re-run fails on its first failed call");
        assertEquals(1, none.executions);
        assertTrue(MovingPicker.askedAboutAFailure().isEmpty(), "and the picker is not asked what it would run it on");
        CallingJob one = job("failed-call-one-re-run");
        one.upstreamRetries = 1;
        RuntimeException second = new UncorrectableRuntimeLLMException("HTTP 404: no such model");
        one.callFailures.add(new UncorrectableRuntimeLLMException("HTTP 401"));
        one.callFailures.add(second);
        assertSame(second, failureOf(one), "the one re-run is spent on the first failure, so the second ends the job");
        assertEquals(2, one.executions);
    }

    @Test
    void aCallThatDeliveredStreamedTextIsNotRunAgain() {
        MovingPicker.moveTo = TestModels.micro();
        CallingJob job = job("failed-call-streamed");
        job.streamed = true;
        RuntimeException midStream = new UncorrectableRuntimeLLMException("the stream broke after text was delivered");
        job.callFailures.add(midStream);
        assertSame(midStream, failureOf(job));
        assertEquals(1, job.executions, "the consumer already rendered what it was given");
        assertTrue(MovingPicker.askedAboutAFailure().isEmpty(), "so the picker is not asked");
    }

    @Test
    void aRefusalOfTheContentIsNotRoutedToAnotherEntry() {
        MovingPicker.moveTo = TestModels.micro();
        CallingJob job = job("failed-call-refused");
        RuntimeException refusal = new ProviderRefusalException(TestModels.small().getId(), "safety", "refused");
        job.callFailures.add(refusal);
        assertSame(refusal, failureOf(job));
        assertEquals(1, job.executions);
        assertTrue(MovingPicker.askedAboutAFailure().isEmpty(), "routing around a refusal would defeat it");
    }

    @Test
    void aPinnedSeatIsNotThePickersToAnswer() {
        MovingPicker.moveTo = TestModels.micro();
        CallingJob job = job("failed-call-pinned");
        job.pinned = TestModels.small();
        RuntimeException failure = new UncorrectableRuntimeLLMException("HTTP 401");
        job.callFailures.add(failure);
        assertSame(failure, failureOf(job), "the job fails on the entry it was pinned to");
        assertEquals(1, job.executions);
        assertTrue(MovingPicker.SITUATIONS.isEmpty(), "the picker is asked neither when the seat resolves nor when its call fails");
    }

    @Test
    void aJobThatEndedOnAnythingButAModelCallIsNotThePickersToAnswer() {
        MovingPicker.moveTo = TestModels.micro();
        CallingJob job = job("own-failure");
        job.ownFailure = new IllegalStateException("the job's own logic");
        assertSame(job.ownFailure, failureOf(job));
        assertEquals(1, job.executions);
        assertTrue(MovingPicker.askedAboutAFailure().isEmpty(), "no model call failed");
    }

    @Test
    void aRetrySignalThePickerAnswersWithAnotherEntryIsPublishedAsAModelChangeToo() throws Exception {
        List<RetryEvent> retries = new CopyOnWriteArrayList<>();
        MessageBus.Subscription subscription = JobDispatcher.getInstance().subscribe(retries::add, RetryEvent.class);
        try {
            MovingPicker.moveTo = TestModels.micro();
            CallingJob job = job("retry-signal-moves");
            job.callFailures.add(new TransientErrorRetryException("simulated upstream fault", "test-provider", "boom", 503, 1, null));
            assertEquals(TestModels.micro().getId(), JobDispatcher.getInstance().submit(job).get());
            long deadline = System.currentTimeMillis() + 5_000;
            while (System.currentTimeMillis() < deadline && retries.size() < 2) {
                Thread.sleep(20);
            }
            List<Class<?>> published = new ArrayList<>();
            for (RetryEvent retry : retries) {
                if (job.getId().equals(retry.snapshot().getJobId())) {
                    published.add(retry.getClass());
                }
            }
            assertEquals(List.of(TransientErrorRetryEvent.class, ModelChangeRetryEvent.class), published,
                    "the signal's own event while the job waits, then the change of entry once it is resolved");
        }
        finally {
            subscription.unsubscribe();
        }
    }
}
