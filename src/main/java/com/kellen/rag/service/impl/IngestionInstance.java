package com.kellen.rag.service.impl;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 本进程在摄取任务里的身份，以及文档处理线程的等待与叫醒。
 *
 * <p>每次启动换一个新号：上次没做完的任务靠归属到期或停机时的交还被重新领走，不靠认出“还是自己”。</p>
 */
@Component
public class IngestionInstance {

    private final String id = UUID.randomUUID().toString();
    private final Semaphore signal = new Semaphore(0);

    public String id() {
        return id;
    }

    /** 只用来量时长，不受改钟影响。 */
    public long nanoTime() {
        return System.nanoTime();
    }

    public Instant now() {
        return Instant.now();
    }

    /** 等到时间到，或有新任务、有任务被放弃时被叫醒。 */
    public void await(Duration timeout) throws InterruptedException {
        signal.tryAcquire(timeout.toNanos(), TimeUnit.NANOSECONDS);
        signal.drainPermits();
    }

    public void wake() {
        signal.release();
    }
}
