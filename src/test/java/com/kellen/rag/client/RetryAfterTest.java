package com.kellen.rag.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RetryAfterTest {

    private static final Instant NOW = Instant.parse("2026-12-29T07:00:00Z");

    @Test
    void readsSecondsAndDates() {
        assertThat(parse("60")).isEqualTo(Duration.ofSeconds(60));
        assertThat(parse(" 0 ")).isEqualTo(Duration.ZERO);
        assertThat(parse("Tue, 29 Dec 2026 07:01:30 GMT")).isEqualTo(Duration.ofSeconds(90));
        assertThat(parse("Tue, 29 Dec 2026 06:59:00 GMT")).as("已经过了就不用等").isEqualTo(Duration.ZERO);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "-1", "1.5", "soon", "99999999999999999999"})
    void ignoresWhatItCannotRead(String value) {
        assertThat(parse(value)).isNull();
    }

    @Test
    void aMissingHeaderMeansNoHint() {
        assertThat(RetryAfter.parse(HttpHeaders.of(Map.of(), (name, value) -> true), NOW)).isNull();
    }

    private static Duration parse(String value) {
        return RetryAfter.parse(HttpHeaders.of(Map.of("retry-after", List.of(value)), (name, given) -> true), NOW);
    }
}
