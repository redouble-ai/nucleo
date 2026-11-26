/*
 * Copyright 2024-present Redouble AI, Inc. Authors
 *
 * Licensed under the Apache-2.0 license (https://www.apache.org/licenses/LICENSE-2.0).
 */

package ai.redouble.nucleo.harness;

import ai.redouble.nucleo.events.*;
import org.junit.jupiter.api.*;

import java.lang.reflect.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The dispatcher's identity and the jobs it holds: {@code getId()} is a value of its own,
 * the same on every read; a job is live, and in {@code getLiveJobs()} with its state, from
 * the moment {@code submit} accepted it until its last event is published; an orchestrator
 * that publishes its idle and resumed events is shown as idle and as running; a job
 * cancelled while it still runs stays live until it ends; a job is no longer live after it
 * completed, failed, timed out, was cancelled, or was taken out of a queue; a list already
 * returned is unaffected by jobs that end afterwards; an id the dispatcher never saw is not
 * live.
 *
 * @author Andrey Santrosyan
 * @since 0.1.6 (2026-11-25)
 */
class DispatcherLiveJobsTest {

    @BeforeAll
    static void startDispatcher() {
        JobDispatcher.getInstance().start();
    }

    private static Identifiable root() {
        return Job.workflow("live-jobs-test", "live-jobs-test");
    }

    /** Runs until released, and on request publishes an orchestrator's idle and resumed events. */
    static class HeldJob extends AbstractJob<String> {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch goIdle = new CountDownLatch(1);
        final CountDownLatch idle = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        final CountDownLatch resumed = new CountDownLatch(1);
        final CountDownLatch mayFinish = new CountDownLatch(1);
        final boolean orchestrates;

        HeldJob(Identifiable parent, boolean orchestrates) {
            super(parent, "held");
            this.orchestrates = orchestrates;
        }

        @Override
        public JobRequirements getRequirements() {
            return new JobRequirements();
        }

        @Override
        public String execute(JobResources resources, JobContext<String> context) throws Exception {
            started.countDown();
            if (orchestrates) {
                goIdle.await(10, TimeUnit.SECONDS);
                context.publish(new OrchestratorIdleEvent(context.getSnapshot().withState(JobState.IDLE), List.of(), Map.of()));
                idle.countDown();
                resume.await(10, TimeUnit.SECONDS);
                context.publish(new OrchestratorResumedEvent(context.getSnapshot().withState(JobState.RUNNING)));
                resumed.countDown();
            }
            mayFinish.await(10, TimeUnit.SECONDS);
            return "held";
        }
    }

    static class FailingJob extends AbstractJob<String> {
        FailingJob(Identifiable parent) {
            super(parent, "failing");
        }

        @Override
        public JobRequirements getRequirements() {
            return new JobRequirements();
        }

        @Override
        public String execute(JobResources resources, JobContext<String> context) {
            throw new IllegalStateException("fixture failure");
        }
    }

    static class OverdueJob extends AbstractJob<String> {
        OverdueJob(Identifiable parent) {
            super(parent, "overdue");
        }

        @Override
        public Duration getTimeout() {
            return Duration.ofMillis(200);
        }

        @Override
        public JobRequirements getRequirements() {
            return new JobRequirements();
        }

        @Override
        public String execute(JobResources resources, JobContext<String> context) throws Exception {
            Thread.sleep(5000);
            return "never";
        }
    }

    private static JobSnapshot liveSnapshot(String jobId) {
        for (JobSnapshot snapshot : JobDispatcher.getInstance().getLiveJobs()) {
            if (jobId.equals(snapshot.getJobId())) {
                return snapshot;
            }
        }
        return null;
    }

    @Test
    void theIdentityIsAValueOfItsOwn_andTheSameOnEveryRead() {
        String id = JobDispatcher.getInstance().getId();
        assertNotNull(id, "a started dispatcher has an identity");
        assertEquals(id, UUID.fromString(id).toString(), "generated, not derived from anything another process shares");
        assertEquals(id, JobDispatcher.getInstance().getId(), "the same for as long as the process lives");
    }

    @Test
    void aRunningJobIsLiveWithItsState_andNoLongerLiveOnceItCompleted() throws Exception {
        HeldJob job = new HeldJob(root(), false);
        JobHandle<String> handle = JobDispatcher.getInstance().submit(job);
        assertTrue(job.started.await(5, TimeUnit.SECONDS));
        assertTrue(JobDispatcher.getInstance().isLive(job.getId()), "a running job is live");
        JobSnapshot snapshot = liveSnapshot(job.getId());
        assertNotNull(snapshot, "and among the live jobs");
        assertEquals(JobState.RUNNING, snapshot.getState(), "with the state it is in");
        assertEquals(job.getWorkflowId(), snapshot.getWorkflowId(), "and the workflow a tree is drawn from");
        job.mayFinish.countDown();
        handle.get();
        assertFalse(JobDispatcher.getInstance().isLive(job.getId()), "a completed job is no longer live");
        assertNull(liveSnapshot(job.getId()), "nor among the live jobs");
    }

    @Test
    void anOrchestratorIsShownIdleBetweenItsIdleAndResumedEvents() throws Exception {
        HeldJob job = new HeldJob(root(), true);
        JobHandle<String> handle = JobDispatcher.getInstance().submit(job);
        assertTrue(job.started.await(5, TimeUnit.SECONDS));
        assertEquals(JobState.RUNNING, liveSnapshot(job.getId()).getState(), "running before it goes idle");
        job.goIdle.countDown();
        assertTrue(job.idle.await(5, TimeUnit.SECONDS));
        assertTrue(JobDispatcher.getInstance().isLive(job.getId()), "an idle orchestrator is live");
        assertEquals(JobState.IDLE, liveSnapshot(job.getId()).getState(), "and shown as idle once it published its idle event");
        job.resume.countDown();
        assertTrue(job.resumed.await(5, TimeUnit.SECONDS));
        assertEquals(JobState.RUNNING, liveSnapshot(job.getId()).getState(), "and as running once it published its resumed event");
        job.mayFinish.countDown();
        handle.get();
        assertFalse(JobDispatcher.getInstance().isLive(job.getId()));
    }

    @Test
    void aJobCancelledWhileItRunsStaysLiveUntilItEnds() throws Exception {
        HeldJob job = new HeldJob(root(), false);
        JobHandle<String> handle = JobDispatcher.getInstance().submit(job);
        assertTrue(job.started.await(5, TimeUnit.SECONDS));
        assertTrue(JobDispatcher.getInstance().cancel(job.getId(), "fixture"));
        assertTrue(JobDispatcher.getInstance().isLive(job.getId()), "cancelled and still executing: the dispatcher still holds it");
        assertEquals(JobState.CANCELLED, liveSnapshot(job.getId()).getState(), "shown with the state it reached");
        job.mayFinish.countDown();
        assertThrows(ExecutionException.class, handle::get);
        assertFalse(JobDispatcher.getInstance().isLive(job.getId()), "a cancelled job that ended is no longer live");
    }

    @Test
    void aFailedJobAndATimedOutJobAreNoLongerLive() {
        FailingJob failing = new FailingJob(root());
        assertThrows(ExecutionException.class, () -> JobDispatcher.getInstance().submit(failing).get());
        assertFalse(JobDispatcher.getInstance().isLive(failing.getId()), "a failed job is no longer live");
        OverdueJob overdue = new OverdueJob(root());
        JobHandle<String> handle = JobDispatcher.getInstance().submit(overdue);
        assertThrows(ExecutionException.class, handle::get);
        assertEquals(JobState.TIMED_OUT, handle.getContext().getState());
        assertFalse(JobDispatcher.getInstance().isLive(overdue.getId()), "a timed-out job is no longer live");
    }

    /**
     * A job is in a queue for an instant no test can hold open, so the job is entered among
     * the live jobs the way {@code submit} enters it and then settled by the method every
     * removal from a queue goes through.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aJobTakenOutOfAQueueIsNoLongerLive() throws Exception {
        HeldJob job = new HeldJob(root(), false);
        JobDispatcher.QueuedJob<String> queued = new JobDispatcher.QueuedJob<>(job);
        JobContext<String> context = new JobContext<>(job, "live-jobs-test", job.getTimeout(), job.getRequirements());
        JobHandle<String> handle = new JobHandle<>(context);
        queued.setContext(context);
        queued.setJobHandle(handle);
        Field liveJobs = JobDispatcher.class.getDeclaredField("liveJobs");
        liveJobs.setAccessible(true);
        ((Map<String, JobContext<?>>) liveJobs.get(JobDispatcher.getInstance())).put(job.getId(), context);
        assertTrue(JobDispatcher.getInstance().isLive(job.getId()), "a queued job is live");
        JobDispatcher.getInstance().settleCancelledWhileQueued(queued, "Cancelled while queued: fixture");
        assertFalse(JobDispatcher.getInstance().isLive(job.getId()), "a job cancelled in its queue never runs, and is no longer live");
        assertNull(liveSnapshot(job.getId()));
    }

    @Test
    void aListAlreadyReturnedIsUnaffectedByJobsThatEndAfterwards() throws Exception {
        HeldJob job = new HeldJob(root(), false);
        JobHandle<String> handle = JobDispatcher.getInstance().submit(job);
        assertTrue(job.started.await(5, TimeUnit.SECONDS));
        List<JobSnapshot> before = JobDispatcher.getInstance().getLiveJobs();
        job.mayFinish.countDown();
        handle.get();
        JobSnapshot kept = before.stream().filter(s -> job.getId().equals(s.getJobId())).findFirst().orElseThrow();
        assertEquals(JobState.RUNNING, kept.getState(), "the list is the picture at the moment of the call");
        assertNull(liveSnapshot(job.getId()), "and a new call gives the new picture");
    }

    @Test
    void anIdTheDispatcherNeverSawIsNotLive() {
        assertFalse(JobDispatcher.getInstance().isLive("no-such-job"));
    }
}
