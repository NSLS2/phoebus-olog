package org.phoebus.olog.ai;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Limits how many AI requests each signed-in user may make per minute.
 * <p>
 * Every Olog user reaches the AI gateway with the one identity of the service, so the gateway
 * cannot tell them apart; this keeps one user from using up the service's share. The count is
 * kept in memory, per user and per action, over a sliding minute, so it starts again when the
 * service restarts. A limit of zero or less turns the limit off for that action, and both limits
 * are off unless {@code olog.ai.rate-limit.search-per-minute} and
 * {@code olog.ai.rate-limit.analyze-per-minute} are set.
 */
@Component
public class AiRateLimiter {

    /** What the limit is counted for. */
    public enum Action {
        /** A semantic search: one call to the query planner and one embedding. */
        SEARCH,
        /** An analysis of the results: one chat call. */
        ANALYZE
    }

    private static final Duration WINDOW = Duration.ofMinutes(1);

    private final Clock clock;
    private final Map<Action, Integer> limits;
    private final Map<String, Deque<Long>> recent = new ConcurrentHashMap<>();

    @Autowired
    public AiRateLimiter(@Value("${olog.ai.rate-limit.search-per-minute:0}") int searchPerMinute,
                         @Value("${olog.ai.rate-limit.analyze-per-minute:0}") int analyzePerMinute) {
        this(searchPerMinute, analyzePerMinute, Clock.systemUTC());
    }

    AiRateLimiter(int searchPerMinute, int analyzePerMinute, Clock clock) {
        this.clock = clock;
        this.limits = Map.of(Action.SEARCH, searchPerMinute, Action.ANALYZE, analyzePerMinute);
    }

    /**
     * Counts one request of {@code user} for {@code action}.
     *
     * @throws ResponseStatusException 429 Too Many Requests, with a Retry-After header, when the
     *                                 user has used up the limit of the last minute
     */
    public void acquire(String user, Action action) {
        int limit = limits.get(action);
        if (limit <= 0) {
            return;
        }
        Deque<Long> times = recent.computeIfAbsent(action + "\u0000" + user, k -> new ArrayDeque<>());
        synchronized (times) {
            // read under the lock: requests of one user are then stored in time order, which the
            // expiry below relies on (it only looks at the oldest entry)
            long now = clock.millis();
            long windowStart = now - WINDOW.toMillis();
            while (!times.isEmpty() && times.peekFirst() <= windowStart) {
                times.pollFirst();
            }
            if (times.size() >= limit) {
                long retryAfterMillis = times.peekFirst() + WINDOW.toMillis() - now;
                throw new LimitExceeded(action, limit, Math.max(1, (retryAfterMillis + 999) / 1000));
            }
            times.addLast(now);
        }
    }

    /** 429 with a Retry-After header, in seconds. */
    static final class LimitExceeded extends ResponseStatusException {

        private final long retryAfterSeconds;

        LimitExceeded(Action action, int limit, long retryAfterSeconds) {
            super(HttpStatus.TOO_MANY_REQUESTS, "At most " + limit + " AI " + action.name().toLowerCase()
                    + " requests per minute, try again in " + retryAfterSeconds + " s");
            this.retryAfterSeconds = retryAfterSeconds;
        }

        long retryAfterSeconds() {
            return retryAfterSeconds;
        }

        @Override
        public HttpHeaders getHeaders() {
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
            return headers;
        }
    }
}
