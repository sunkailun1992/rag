package com.kellen.rag.service.impl;

import com.kellen.rag.mapper.RagIngestionTaskMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 摄取任务的线程与定时：一条线程逐份处理文档，另外定时看图谱进度、续归属、清过期任务。
 *
 * <p>不用应用共用的 {@code @Scheduled} 线程：看图谱要等引擎响应，不能挡着续归属。比 Web 服务先起、后停，停机时最后几个上传请求存下的任务
 * 也能一并交还。</p>
 */
@Slf4j
@Component
public class RagIngestionWorker implements SmartLifecycle {

    /** 归属两分钟到期，隔这么久续一次；连着两三次没续上也不会被别的实例抢走。 */
    static final Duration RENEWAL = Duration.ofSeconds(30);

    /** 没活时多久查一次；新任务会叫醒它，这只管归属到期、换别的实例接手的任务。 */
    private static final Duration IDLE = Duration.ofSeconds(10);

    /** Web 服务在 DEFAULT_PHASE - 2048 启停。 */
    private static final int PHASE = DEFAULT_PHASE - 4096;

    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(5);

    private final RagIngestionProcessor processor;
    private final RagIngestionGraphTracker graphs;
    private final RagIngestionTaskMapper tasks;
    private final IngestionInstance instance;
    private volatile boolean running;
    private Thread documents;
    private ScheduledExecutorService timers;

    public RagIngestionWorker(RagIngestionProcessor processor, RagIngestionGraphTracker graphs,
                              RagIngestionTaskMapper tasks, IngestionInstance instance) {
        this.processor = processor;
        this.graphs = graphs;
        this.tasks = tasks;
        this.instance = instance;
    }

    @Override
    public synchronized void start() {
        running = true;
        documents = Thread.ofPlatform().name("rag-ingestion-document").daemon().start(this::processDocuments);
        timers = Executors.newScheduledThreadPool(2, Thread.ofPlatform().name("rag-ingestion-timer-", 0).daemon().factory());
        every(timers, 5, TimeUnit.SECONDS, "graph tracking", graphs::track);
        every(timers, RENEWAL.toSeconds(), TimeUnit.SECONDS, "lease renewal", () -> tasks.renew(instance.id()));
        every(timers, 60, TimeUnit.MINUTES, "expired task cleanup", () -> {
            tasks.dismissStaleFailures();
            tasks.purgeFinished();
        });
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        timers.shutdownNow();
        documents.interrupt();
        try {
            documents.join(STOP_TIMEOUT);
            timers.awaitTermination(STOP_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
        // 正好停在解析这类打断不了的地方也不要紧：没人接手时它还能存进度，有人接手了它存不进去。
        guarded("lease release", () -> tasks.release(instance.id())).run();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }

    private void processDocuments() {
        try {
            while (running) {
                if (!processNext()) {
                    instance.await(IDLE);
                }
            }
        } catch (InterruptedException exception) {
            log.debug("Ingestion worker stopped");
        }
    }

    /** @return false 表示现在没有要做的，或者出了没料到的错，都歇一会儿再来 */
    private boolean processNext() throws InterruptedException {
        try {
            return processor.processNext();
        } catch (RuntimeException | Error failure) {
            // 数据库断了、内存不够等。任务还停在处理中，歇完接着领；反复没有进展的由中断次数挡住。
            log.error("Ingestion worker hit an unexpected failure", failure);
            return false;
        }
    }

    /** 定时任务抛一次异常就不会再跑，所以都接住。 */
    static void every(ScheduledExecutorService timers, long period, TimeUnit unit, String name, Runnable task) {
        timers.scheduleWithFixedDelay(guarded(name, task), 0, period, unit);
    }

    private static Runnable guarded(String name, Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (RuntimeException | Error failure) {
                log.warn("Ingestion {} failed, trying again next time", name, failure);
            }
        };
    }
}
