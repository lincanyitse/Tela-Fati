package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.local.SherpaKeywordSpotter;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * 唤醒词门：包住 sherpa-onnx KWS 与"待唤醒/对话中"状态机，
 * 以 {@code byte[] pcm16} 帧为粒度守门。待唤醒时帧只过 KWS，
 * 命中后放行；对话静默超时自动回到待唤醒。
 * 无 KWS 模型时 {@link #isEnabled()} 为 false，门恒开放。
 */
public final class WakeWordGate implements AutoCloseable {

    private static final long CHECK_INTERVAL_SECONDS = 2;

    private final SherpaKeywordSpotter spotter;
    private final long timeoutMs;
    private final Consumer<String> onWake;
    private final ScheduledExecutorService watchdog;
    private final LongSupplier clock;
    private volatile boolean awaitingWake;
    private volatile boolean conversing;
    private volatile long lastActivity;

    public WakeWordGate(String modelDir, String keywordsFile, int sampleRate,
                        int timeoutSeconds, Consumer<String> onWake) {
        this(modelDir, keywordsFile, sampleRate, timeoutSeconds, onWake, System::currentTimeMillis);
    }

    WakeWordGate(String modelDir, String keywordsFile, int sampleRate,
                 int timeoutSeconds, Consumer<String> onWake, LongSupplier clock) {
        this.onWake = onWake == null ? hit -> { } : onWake;
        this.clock = clock;
        this.timeoutMs = timeoutSeconds * 1000L;
        if (modelDir == null || modelDir.isEmpty()) {
            this.spotter = null;
            this.watchdog = null;
            return;
        }
        this.spotter = new SherpaKeywordSpotter(modelDir,
                keywordsFile == null || keywordsFile.isEmpty() ? null : keywordsFile, sampleRate);
        this.watchdog = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "tela-fati-wake-word-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        this.watchdog.scheduleAtFixedRate(this::checkTimeout,
                CHECK_INTERVAL_SECONDS, CHECK_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    public boolean isEnabled() {
        return spotter != null;
    }

    /** 进入待唤醒（开始一轮监听时调用）。 */
    public void arm() {
        if (spotter == null) {
            return;
        }
        awaitingWake = true;
        lastActivity = clock.getAsLong();
        spotter.reset();
    }

    /**
     * 喂入一帧；返回 true 表示该帧应进入对话处理，
     * false 表示被门拦下（待唤醒中未命中）。
     */
    public boolean accept(byte[] pcm16Frame) {
        if (spotter == null) {
            return true;
        }
        if (awaitingWake) {
            String hit = spotter.accept(pcm16Frame);
            if (hit != null) {
                awaitingWake = false;
                lastActivity = clock.getAsLong();
                onWake.accept(hit);
                return true;      // 命中帧同时进入对话
            }
            return false;
        }
        lastActivity = clock.getAsLong();
        return true;
    }

    /** 标记对话活动中（回答开始/结束时刷新静默计时）。 */
    public void touch() {
        lastActivity = clock.getAsLong();
    }

    /** 回答进行中时抑制超时回收。 */
    public void setConversing(boolean conversing) {
        this.conversing = conversing;
        lastActivity = clock.getAsLong();
    }

    public boolean isAwaitingWake() {
        return awaitingWake;
    }

    void checkTimeout() {
        if (spotter == null || awaitingWake || conversing) {
            return;
        }
        if (clock.getAsLong() - lastActivity > timeoutMs) {
            arm();
        }
    }

    @Override
    public void close() {
        if (spotter != null) {
            spotter.close();
        }
        if (watchdog != null) {
            watchdog.shutdown();
        }
    }
}
