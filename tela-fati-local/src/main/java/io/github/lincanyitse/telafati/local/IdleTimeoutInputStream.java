package io.github.lincanyitse.telafati.local;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 在底层流超过空闲时限仍无新字节时关闭该流，使阻塞中的 {@code read} 失败。用于 LLM SSE 中途停住、HTTP {@code request.timeout}
 * 管不到响应体的场景。
 */
final class IdleTimeoutInputStream extends FilterInputStream {

    private static final ScheduledExecutorService SCHEDULER =
            Executors.newScheduledThreadPool(
                    2,
                    r -> {
                        Thread t = new Thread(r, "tela-http-idle-timeout");
                        t.setDaemon(true);
                        return t;
                    });

    private final long idleNanos;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile boolean idleTimedOut;
    private volatile ScheduledFuture<?> watch;

    IdleTimeoutInputStream(InputStream in, Duration idleTimeout) {
        super(Objects.requireNonNull(in, "in"));
        Objects.requireNonNull(idleTimeout, "idleTimeout");
        if (idleTimeout.isZero() || idleTimeout.isNegative()) {
            throw new IllegalArgumentException("idleTimeout 必须为正");
        }
        this.idleNanos = idleTimeout.toNanos();
        arm();
    }

    @Override
    public int read() throws IOException {
        final int v;
        try {
            v = super.read();
        } catch (IOException e) {
            throw wrapIfIdle(e);
        }
        return afterRead(v);
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        final int n;
        try {
            n = super.read(b, off, len);
        } catch (IOException e) {
            throw wrapIfIdle(e);
        }
        return afterRead(n);
    }

    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            cancelWatch();
            super.close();
        }
    }

    private int afterRead(int n) throws IOException {
        if (idleTimedOut) throw new IOException("HTTP 流空闲超时");
        if (n < 0) cancelWatch();
        else if (!closed.get()) arm();
        return n;
    }

    private void arm() {
        if (closed.get()) return;
        cancelWatch();
        watch = SCHEDULER.schedule(this::onIdleTimeout, idleNanos, TimeUnit.NANOSECONDS);
    }

    private void cancelWatch() {
        ScheduledFuture<?> f = watch;
        if (f != null) f.cancel(false);
    }

    private void onIdleTimeout() {
        if (!closed.compareAndSet(false, true)) return;
        idleTimedOut = true;
        try {
            super.close();
        } catch (IOException ignored) {
            // 空闲关闭底层流以解除阻塞读
        }
    }

    private IOException wrapIfIdle(IOException e) {
        if (idleTimedOut) return new IOException("HTTP 流空闲超时", e);
        return e;
    }
}
