package org.phoebus.olog.ai;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    /**
     * Two requests of one user at the same moment. The first reads the clock (0 s) and is held
     * there until the second (1 s) is done, or 200 ms have passed. If the clock were read
     * outside the lock, the second would be stored before the first, and a minute later the
     * first, although expired, would still be counted behind it.
     */
    @Test
    void simultaneousRequestsAreStoredInTimeOrder() throws InterruptedException {
        CountDownLatch firstReadsTheClock = new CountDownLatch(1);
        CountDownLatch secondIsDone = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        AtomicLong later = new AtomicLong();
        Clock scripted = new Clock() {
            @Override
            public Instant instant() {
                switch (reads.getAndIncrement()) {
                    case 0:
                        firstReadsTheClock.countDown();
                        try {
                            secondIsDone.await(200, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return Instant.ofEpochMilli(0);
                    case 1:
                        return Instant.ofEpochMilli(1_000);
                    default:
                        return Instant.ofEpochMilli(later.get());
                }
            }

            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }
        };
        AiRateLimiter limiter = new AiRateLimiter(2, 2, scripted);
        Thread first = new Thread(() -> limiter.acquire("alice", AiRateLimiter.Action.SEARCH));
        Thread second = new Thread(() -> {
            limiter.acquire("alice", AiRateLimiter.Action.SEARCH);
            secondIsDone.countDown();
        });

        first.start();
        assertTrue(firstReadsTheClock.await(5, TimeUnit.SECONDS));
        second.start();
        first.join(5_000);
        second.join(5_000);
        assertFalse(first.isAlive() || second.isAlive());

        // one minute after the first request: it has expired, so one of the two slots is free
        later.set(60_000);
        assertDoesNotThrow(() -> limiter.acquire("alice", AiRateLimiter.Action.SEARCH));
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
