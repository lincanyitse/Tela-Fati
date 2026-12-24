package io.github.lincanyitse.telafati.local;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class IdleTimeoutInputStreamTest {

    @Test
    void stalledStreamFailsReadAfterIdleTimeout() throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        InputStream blocking = latchBlockingStream(closed);
        try (IdleTimeoutInputStream timed =
                new IdleTimeoutInputStream(blocking, Duration.ofMillis(200))) {
            IOException ex = assertThrows(IOException.class, timed::read);
            assertTrue(ex.getMessage().contains("空闲超时"), String.valueOf(ex));
        }
    }

    @Test
    void callerCloseIsNotMisreportedAsIdleTimeout() throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        InputStream blocking = latchBlockingStream(closed);
        IdleTimeoutInputStream timed = new IdleTimeoutInputStream(blocking, Duration.ofMillis(200));
        timed.close();
        IOException ex = assertThrows(IOException.class, timed::read);
        assertEquals("caller closed", ex.getMessage(), "主动 close 不应被误报成空闲超时");
    }

    @Test
    void eofDoesNotArmNewWatchdog() throws Exception {
        InputStream eof =
                new InputStream() {
                    @Override
                    public int read() {
                        return -1;
                    }
                };
        try (IdleTimeoutInputStream timed =
                new IdleTimeoutInputStream(eof, Duration.ofMillis(150))) {
            assertEquals(-1, timed.read());
            Thread.sleep(350);
            assertEquals(-1, timed.read(), "EOF 后不应再触发空闲超时关闭");
        }
    }

    private static InputStream latchBlockingStream(CountDownLatch closed) {
        return new InputStream() {
            @Override
            public int read() throws IOException {
                try {
                    if (!closed.await(5, TimeUnit.SECONDS)) {
                        throw new IOException("test stream still blocked");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted", e);
                }
                throw new IOException("caller closed");
            }

            @Override
            public void close() {
                closed.countDown();
            }
        };
    }
}
