package com.kellen.rag.client;

import java.net.http.HttpHeaders;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/** 读响应头 {@code Retry-After}（RFC 9110：秒数或日期）。 */
final class RetryAfter {

    private RetryAfter() {
    }

    /**
     * @param headers 响应头
     * @param now     现在，日期写法按它换算
     * @return 要等多久；没有这个头或看不懂时为空，已经过了的日期算 0
     */
    static Duration parse(HttpHeaders headers, Instant now) {
        String value = headers.firstValue("Retry-After").orElse("");
        if (value.matches("[0-9]{1,9}")) {
            return Duration.ofSeconds(Long.parseLong(value));
        }
        try {
            Duration wait = Duration.between(now, ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME));
            return wait.isNegative() ? Duration.ZERO : wait;
        } catch (DateTimeException exception) {
            return null;
        }
    }
}
