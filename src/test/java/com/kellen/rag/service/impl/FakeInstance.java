package com.kellen.rag.service.impl;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 假的实例：等待只拨时钟，不真睡；{@link #duringWait} 用来在等待中途插进别人的操作。 */
final class FakeInstance extends IngestionInstance {

    /** 每次等了多久。 */
    final List<Duration> waits = new ArrayList<>();
    int wakes;

    private final String id;
    private final TestClock clock;
    private Runnable duringWait = () -> { };

    FakeInstance(String id, TestClock clock) {
        this.id = id;
        this.clock = clock;
    }

    void duringWait(Runnable action) {
        duringWait = action;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public long nanoTime() {
        return Duration.between(Instant.EPOCH, clock.now()).toNanos();
    }

    @Override
    public Instant now() {
        return clock.now();
    }

    @Override
    public void await(Duration timeout) {
        waits.add(timeout);
        clock.advance(timeout);
        duringWait.run();
    }

    @Override
    public void wake() {
        wakes++;
    }
}
