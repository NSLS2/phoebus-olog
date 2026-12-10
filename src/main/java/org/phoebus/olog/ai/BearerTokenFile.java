package org.phoebus.olog.ai;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * An access token that another process keeps up to date in a file, such as a short-lived token
 * for an AI gateway that a token agent or sidecar rewrites before it expires.
 * <p>
 * The token is read again when the file's modification time changes, and at least every
 * {@code maxAge}. That process may rewrite the file in place, so a read can find it empty for a moment:
 * an empty read is tried again a few times, and an empty token is never returned or kept.
 * The token is never logged.
 */
final class BearerTokenFile {

    static final Duration DEFAULT_MAX_AGE = Duration.ofSeconds(60);
    static final int DEFAULT_ATTEMPTS = 5;
    static final Duration DEFAULT_WAIT = Duration.ofMillis(100);

    private final Path path;
    private final Clock clock;
    private final Duration maxAge;
    private final int attempts;
    private final Duration wait;

    private String token;
    private FileTime tokenModified;
    private Instant tokenReadAt;

    BearerTokenFile(Path path) {
        this(path, Clock.systemUTC(), DEFAULT_MAX_AGE, DEFAULT_ATTEMPTS, DEFAULT_WAIT);
    }

    BearerTokenFile(Path path, Clock clock, Duration maxAge, int attempts, Duration wait) {
        this.path = path;
        this.clock = clock;
        this.maxAge = maxAge;
        this.attempts = Math.max(1, attempts);
        this.wait = wait;
    }

    Path path() {
        return path;
    }

    /**
     * The current token: the cached one while the file is unchanged and the cache is younger than
     * {@code maxAge}, otherwise read from the file.
     *
     * @throws UncheckedIOException if the file cannot be read, or holds no usable token
     */
    synchronized String get() {
        if (token != null && clock.instant().isBefore(tokenReadAt.plus(maxAge))) {
            try {
                if (Files.getLastModifiedTime(path).equals(tokenModified)) {
                    return token;
                }
            } catch (IOException e) {
                // fall through to a full read, which reports the problem
            }
        }
        return read();
    }

    /**
     * Drops the cached token and reads the file again, for example after the gateway refused it.
     */
    synchronized String refresh() {
        token = null;
        return read();
    }

    private String read() {
        for (int attempt = 1; ; attempt++) {
            try {
                // the time is taken before the content, so a rewrite during the read is seen next time
                FileTime modified = Files.getLastModifiedTime(path);
                String value = Files.readString(path, StandardCharsets.US_ASCII).strip();
                if (!value.isEmpty()) {
                    if (value.chars().anyMatch(c -> c <= ' ' || c > '~')) {
                        throw new IOException("the token file " + path + " does not hold a single token");
                    }
                    token = value;
                    tokenModified = modified;
                    tokenReadAt = clock.instant();
                    return value;
                }
                if (attempt >= attempts) {
                    throw new IOException("the token file " + path + " is empty");
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot read the AI gateway token: " + e.getMessage(), e);
            }
            pause();
        }
    }

    private void pause() {
        try {
            Thread.sleep(wait.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new IOException("interrupted while waiting for the token file " + path));
        }
    }
}
