package com.kellen.rag.service.impl;

import com.kellen.rag.mapper.RagIngestionTaskMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 文档线程的启停。替身都在被叫到时放行，不靠睡眠等待。 */
@Timeout(30)
class RagIngestionWorkerTest {

    private final RagIngestionProcessor processor = mock(RagIngestionProcessor.class);
    private final RagIngestionGraphTracker graphs = mock(RagIngestionGraphTracker.class);
    private final RagIngestionTaskMapper tasks = mock(RagIngestionTaskMapper.class);
    private final IngestionInstance instance = mock(IngestionInstance.class);
    private final RagIngestionWorker worker = new RagIngestionWorker(processor, graphs, tasks, instance);

    @AfterEach
    void stopWorker() {
        worker.stop();
    }

    @Test
    void stoppingInterruptsTheDocumentAtHandThenGivesTheTasksBack() throws Exception {
        CountDownLatch working = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        when(instance.id()).thenReturn("me");
        when(processor.processNext()).thenAnswer(call -> {
            working.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException exception) {
                interrupted.countDown();
                throw exception;
            }
            return true;
        });
        worker.start();
        assertThat(working.await(10, SECONDS)).isTrue();

        assertTimeout(Duration.ofSeconds(4), () -> worker.stop(), "定时器没停的话要等满 5 秒");

        assertThat(interrupted.getCount()).isZero();
        assertThat(worker.isRunning()).isFalse();
        var ordered = inOrder(processor, tasks);
        ordered.verify(processor).processNext();
        ordered.verify(tasks).release("me");
    }

    @Test
    void anUnexpectedFailureDoesNotEndTheThread() throws Exception {
        CountDownLatch triedAgain = new CountDownLatch(1);
        doThrow(new IllegalStateException("synthetic")).doThrow(new OutOfMemoryError("synthetic")).doAnswer(call -> {
            triedAgain.countDown();
            throw new InterruptedException();
        }).when(processor).processNext();

        worker.start();

        assertThat(triedAgain.await(10, SECONDS)).isTrue();
        verify(instance, times(2)).await(any()); // 每次都歇一会儿，不空转
    }

    @Test
    void graphsLeasesAndCleanupAreLookedAfterFromTheStart() throws Exception {
        when(instance.id()).thenReturn("me");
        when(processor.processNext()).thenThrow(new InterruptedException());

        worker.start();

        verify(graphs, timeout(10_000).atLeastOnce()).track();
        verify(tasks, timeout(10_000).atLeastOnce()).renew("me");
        verify(tasks, timeout(10_000).atLeastOnce()).dismissStaleFailures();
        verify(tasks, timeout(10_000).atLeastOnce()).purgeFinished();
    }

    @Test
    void twoMissedRenewalsStillLeaveTimeForAThird() {
        assertThat(RagIngestionWorker.RENEWAL.multipliedBy(3)).isLessThan(InMemoryIngestionTasks.LEASE);
    }

    /** 定时任务只要抛出一次就不会再跑：续归属停了，任务会被别的实例抢走。 */
    @Test
    void aTimerGoesOnWhateverItsWorkThrows() throws Exception {
        CountDownLatch thirdTime = new CountDownLatch(1);
        doThrow(new IllegalStateException("synthetic")).doThrow(new OutOfMemoryError("synthetic")).doAnswer(call -> {
            thirdTime.countDown();
            return null;
        }).when(graphs).track();
        try (ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor()) {
            RagIngestionWorker.every(timers, 1, MILLISECONDS, "graph tracking", graphs::track);

            assertThat(thirdTime.await(10, SECONDS)).isTrue();
        }
    }

    @Test
    void outlivesTheWebServerSoTheLastUploadsAreGivenBackToo() {
        assertThat(worker.getPhase()).isLessThan(WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE);
        assertThat(worker.getPhase()).isLessThan(WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE);
    }
}
