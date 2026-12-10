package org.phoebus.olog.ai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BearerTokenFileTest {

    private static final FileTime T0 = FileTime.from(Instant.parse("2026-12-09T12:00:00Z"));

    @TempDir
    Path dir;

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-09T12:00:00Z"));

    @Test
    void readsTheTokenWithoutTheTrailingNewline() throws IOException {
        Path file = write("abc.def.ghi\n", T0);

        assertEquals("abc.def.ghi", tokens(file).get());
    }

    @Test
    void keepsTheTokenWhileTheFileIsUnchanged() throws IOException {
        Path file = write("token-one", T0);
        BearerTokenFile tokens = tokens(file);
        assertEquals("token-one", tokens.get());

        write("token-two", T0); // same modification time: not seen yet
        clock.advance(Duration.ofSeconds(30));

        assertEquals("token-one", tokens.get());
    }

    @Test
    void readsAgainWhenTheFileChanges() throws IOException {
        Path file = write("token-one", T0);
        BearerTokenFile tokens = tokens(file);
        assertEquals("token-one", tokens.get());

        write("token-two", FileTime.from(T0.toInstant().plusSeconds(900)));

        assertEquals("token-two", tokens.get());
    }

    @Test
    void readsAgainAfterTheMaximumAge() throws IOException {
        Path file = write("token-one", T0);
        BearerTokenFile tokens = tokens(file);
        assertEquals("token-one", tokens.get());

        write("token-two", T0);
        clock.advance(Duration.ofSeconds(61));

        assertEquals("token-two", tokens.get());
    }

    @Test
    void refreshReadsTheFileEvenWhenUnchanged() throws IOException {
        Path file = write("token-one", T0);
        BearerTokenFile tokens = tokens(file);
        assertEquals("token-one", tokens.get());

        write("token-two", T0);

        assertEquals("token-two", tokens.refresh());
        assertEquals("token-two", tokens.get());
    }

    @Test
    void anEmptyFileIsReadAgainAndThenRefused() throws IOException {
        Path file = write("", T0);

        UncheckedIOException e = assertThrows(UncheckedIOException.class, () -> tokens(file).get());
        assertTrue(e.getMessage().contains("empty"), e.getMessage());
    }

    @Test
    void aFailedRefreshDropsTheCachedToken() throws IOException {
        Path file = write("token-one", T0);
        BearerTokenFile tokens = tokens(file);
        assertEquals("token-one", tokens.get());

        write("", T0);
        assertThrows(UncheckedIOException.class, tokens::refresh);

        write("token-two", T0);
        assertEquals("token-two", tokens.get());
    }

    @Test
    void waitsForTheWriterToFinishWritingTheFile() throws Exception {
        Path file = write("", T0);
        BearerTokenFile tokens = new BearerTokenFile(file, clock, BearerTokenFile.DEFAULT_MAX_AGE, 100,
                Duration.ofMillis(20));
        Thread writer = new Thread(() -> {
            try {
                Thread.sleep(100);
                Files.writeString(file, "token-one", StandardCharsets.US_ASCII);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        writer.start();

        assertEquals("token-one", tokens.get());
        writer.join();
    }

    @Test
    void refusesAFileThatIsNotASingleToken() throws IOException {
        Path file = write("token one\n", T0);

        assertThrows(UncheckedIOException.class, () -> tokens(file).get());
    }

    @Test
    void reportsAMissingFileWithoutTheToken() {
        Path file = dir.resolve("missing");

        UncheckedIOException e = assertThrows(UncheckedIOException.class, () -> tokens(file).get());
        assertTrue(e.getMessage().startsWith("Cannot read the AI gateway token"), e.getMessage());
        assertFalse(Files.exists(file));
    }

    private BearerTokenFile tokens(Path file) {
        return new BearerTokenFile(file, clock, BearerTokenFile.DEFAULT_MAX_AGE, 3, Duration.ZERO);
    }

    private Path write(String content, FileTime modified) throws IOException {
        Path file = dir.resolve("token");
        Files.writeString(file, content, StandardCharsets.US_ASCII);
        Files.setLastModifiedTime(file, modified);
        return file;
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
