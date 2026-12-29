package com.kellen.rag.service.impl;

import java.time.Duration;
import java.time.Instant;

/** 用例里的时钟，只由用例往前拨。 */
final class TestClock {

    private Instant now = Instant.parse("2026-01-05T02:00:00Z");

    Instant now() {
        return now;
    }

    void advance(Duration duration) {
        now = now.plus(duration);
    }
}
