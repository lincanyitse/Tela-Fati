package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.asr.StreamingAsrSession;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.TranscriptEvent;
import java.net.http.WebSocket;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * {@link StreamingAsrSession} 公共生命周期与串行命令队列骨架（包级私有）：所有轮次指令由单一 worker 串行消费， 保证底层一条 WS
 * 上不会并发跑两个任务或交错下一轮音频。子类只需实现 {@link #runLoop()} 处理 Push/End 指令。
 */
abstract class WsAsrSessionSupport implements StreamingAsrSession {

    protected record PushCommand(SpeechSegment segment) {}

    protected record EndCommand(CompletableFuture<String> future) {}

    protected final WebSocket ws;
    protected final Consumer<TranscriptEvent> listener;
    protected final Consumer<Throwable> onError;

    private final Set<StreamingAsrSession> registry;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final BlockingQueue<Object> commands = new LinkedBlockingQueue<>();
    private final Set<CompletableFuture<String>> pendingFutures = ConcurrentHashMap.newKeySet();
    private volatile Thread worker;

    WsAsrSessionSupport(
            WebSocket ws,
            Consumer<TranscriptEvent> listener,
            Consumer<Throwable> onError,
            Set<StreamingAsrSession> registry) {
        this.ws = Objects.requireNonNull(ws, "ws");
        this.listener = Objects.requireNonNull(listener, "listener");
        this.onError = onError;
        this.registry = registry;
    }

    protected abstract void runLoop() throws Exception;

    protected final void startWorker(String threadName) {
        Thread t = StreamingHttpSupport.newDaemonThread(threadName, this::runLoopGuarded);
        worker = t;
        t.start();
    }

    private void runLoopGuarded() {
        try {
            runLoop();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (isOpen()) failSession(new IllegalStateException("ASR 会话工作线程被中断", e));
        } catch (Exception e) {
            if (isOpen()) failSession(e);
        }
    }

    /** 最多等待 200ms 取一条命令，返回 null 便于循环复查 isOpen()。 */
    protected final Object pollCommand() throws InterruptedException {
        return commands.poll(200, TimeUnit.MILLISECONDS);
    }

    protected final void completeFuture(CompletableFuture<String> future, String value) {
        pendingFutures.remove(future);
        future.complete(value);
    }

    protected final void emitTranscript(TranscriptEvent event) {
        try {
            listener.accept(event);
        } catch (RuntimeException ignored) {
            // 调用方回调异常不应中断 WS 读取或会话 worker
        }
    }

    protected final void ensureOpen() {
        if (!isOpen()) throw new IllegalStateException("ASR 会话已关闭");
    }

    protected final void failSession(Throwable error) {
        Throwable cause = error != null ? error : new IllegalStateException("ASR 会话发生未知错误");
        shutdownInternal(cause, true);
    }

    @Override
    public final void push(SpeechSegment segment) {
        Objects.requireNonNull(segment, "segment");
        ensureOpen();
        byte[] pcm = segment.pcm();
        if ((pcm.length & 1) != 0) throw new IllegalArgumentException("PCM16 字节数必须为偶数");
        if (pcm.length == 0) return;
        commands.offer(new PushCommand(segment));
    }

    @Override
    public final CompletableFuture<String> endSegment() {
        ensureOpen();
        CompletableFuture<String> future = new CompletableFuture<>();
        pendingFutures.add(future);
        commands.offer(new EndCommand(future));
        if (closed.get()) {
            // 与 shutdown 竞态兜底：completeExceptionally 幂等先到先得，不会覆盖真实结果
            future.completeExceptionally(new IllegalStateException("ASR 会话已关闭"));
        }
        return future;
    }

    @Override
    public final boolean isOpen() {
        return !closed.get();
    }

    @Override
    public final void close() {
        shutdownInternal(new IllegalStateException("ASR 会话已关闭"), false);
    }

    private void shutdownInternal(Throwable futureCause, boolean notifyError) {
        if (!closed.compareAndSet(false, true)) return;
        if (registry != null) registry.remove(this);
        try {
            ws.abort();
        } catch (RuntimeException ignored) {
            // 强制释放底层连接时忽略已断开异常
        }
        Thread w = worker;
        if (w != null && w != Thread.currentThread()) w.interrupt();

        for (CompletableFuture<String> f : pendingFutures) {
            f.completeExceptionally(futureCause);
        }
        pendingFutures.clear();
        Object leftover;
        while ((leftover = commands.poll()) != null) {
            if (leftover instanceof EndCommand ec) {
                ec.future().completeExceptionally(futureCause);
            }
        }
        if (notifyError && onError != null) {
            try {
                onError.accept(futureCause);
            } catch (RuntimeException ignored) {
                // 调用方错误回调异常不外抛
            }
        }
    }
}
