package org.phoebus.olog.ai;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AiRateLimiterTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-09T12:00:00Z"));

    @Test
    void allowsTheLimitThenAnswers429WithRetryAfter() {
        AiRateLimiter limiter = new AiRateLimiter(2, 1, clock);
        limiter.acquire("alice", AiRateLimiter.Action.SEARCH);
        clock.advance(Duration.ofSeconds(10));
        limiter.acquire("alice", AiRateLimiter.Action.SEARCH);

        AiRateLimiter.LimitExceeded e = assertThrows(AiRateLimiter.LimitExceeded.class,
                () -> limiter.acquire("alice", AiRateLimiter.Action.SEARCH));

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, e.getStatusCode());
        assertEquals(50, e.retryAfterSeconds());
        assertEquals("50", e.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
    }

    @Test
    void countsEachUserOnItsOwn() {
        AiRateLimiter limiter = new AiRateLimiter(1, 1, clock);
        limiter.acquire("alice", AiRateLimiter.Action.SEARCH);

        assertDoesNotThrow(() -> limiter.acquire("bob", AiRateLimiter.Action.SEARCH));
    }

    @Test
    void countsEachActionOnItsOwn() {
        AiRateLimiter limiter = new AiRateLimiter(1, 1, clock);
        limiter.acquire("alice", AiRateLimiter.Action.SEARCH);

        assertDoesNotThrow(() -> limiter.acquire("alice", AiRateLimiter.Action.ANALYZE));
        assertThrows(AiRateLimiter.LimitExceeded.class, () -> limiter.acquire("alice", AiRateLimiter.Action.ANALYZE));
    }

    @Test
    void allowsAgainOnceTheOldestRequestIsAMinuteOld() {
        AiRateLimiter limiter = new AiRateLimiter(1, 1, clock);
        limiter.acquire("alice", AiRateLimiter.Action.SEARCH);
        clock.advance(Duration.ofSeconds(59));
        assertThrows(AiRateLimiter.LimitExceeded.class, () -> limiter.acquire("alice", AiRateLimiter.Action.SEARCH));

        clock.advance(Duration.ofSeconds(1));

        assertDoesNotThrow(() -> limiter.acquire("alice", AiRateLimiter.Action.SEARCH));
    }

    @Test
    void refusedRequestsAreNotCounted() {
        AiRateLimiter limiter = new AiRateLimiter(1, 1, clock);
        limiter.acquire("alice", AiRateLimiter.Action.SEARCH);
        clock.advance(Duration.ofSeconds(30));
        assertThrows(AiRateLimiter.LimitExceeded.class, () -> limiter.acquire("alice", AiRateLimiter.Action.SEARCH));

        clock.advance(Duration.ofSeconds(30));

        assertDoesNotThrow(() -> limiter.acquire("alice", AiRateLimiter.Action.SEARCH));
    }

    @Test
    void zeroOrLessMeansNoLimit() {
        AiRateLimiter limiter = new AiRateLimiter(0, -1, clock);

        for (int i = 0; i < 100; i++) {
            limiter.acquire("alice", AiRateLimiter.Action.SEARCH);
            limiter.acquire("alice", AiRateLimiter.Action.ANALYZE);
        }
    }

    private static final class MutableClock extends Clock {

        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
