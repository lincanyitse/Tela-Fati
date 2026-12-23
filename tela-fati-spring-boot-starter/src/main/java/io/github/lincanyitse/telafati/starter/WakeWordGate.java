package io.github.lincanyitse.telafati.starter;

import io.github.lincanyitse.telafati.vad.KeywordSpotter;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * 唤醒词门：包住任意 {@link KeywordSpotter} 实现与"待唤醒 / 对话中"状态机。 待唤醒时音频只过 KWS，命中才放行；对话静默超时自动回到待唤醒状态。 无 spotter
 * 时门恒开放（{@link #isEnabled()} 为 false）。
 */
public final class WakeWordGate implements AutoCloseable {

    private static final long CHECK_INTERVAL_SECONDS = 2;

    private final KeywordSpotter spotter;
    private final long timeoutMs;
    private final Consumer<String> onWake;
    private final ScheduledExecutorService watchdog;
    private final boolean ownsWatchdog;
    private final LongSupplier clock;

    private volatile boolean awaitingWake;
    private volatile boolean conversing;
    private volatile long lastActivity;
    private volatile boolean closed;

    /**
     * 创建唤醒词门，内部自建守护看门狗线程（2 秒粒度检查静默超时）。
     *
     * @param spotter 关键词 spotter（{@code null} 表示不启用，门恒开放）
     * @param timeoutSeconds 对话静默超时秒数，必须为正
     * @param onWake 唤醒命中回调，参数为命中关键词（{@code null} 忽略）
     * @throws IllegalArgumentException 当 {@code timeoutSeconds} 非正时
     */
    public WakeWordGate(KeywordSpotter spotter, int timeoutSeconds, Consumer<String> onWake) {
        this(spotter, timeoutSeconds, onWake, System::currentTimeMillis, null);
    }

    /**
     * 创建唤醒词门。
     *
     * @param spotter 关键词 spotter（{@code null} 表示不启用，门恒开放）
     * @param timeoutSeconds 对话静默超时秒数，必须为正
     * @param onWake 唤醒命中回调，参数为命中关键词（{@code null} 忽略）
     * @param clock 时钟源（{@code null} 用系统当前时间）
     * @param externalWatchdog 外部调度器（{@code null} 时内部自建守护线程）
     * @throws IllegalArgumentException 当 {@code timeoutSeconds} 非正时
     */
    public WakeWordGate(
            KeywordSpotter spotter,
            int timeoutSeconds,
            Consumer<String> onWake,
            LongSupplier clock,
            ScheduledExecutorService externalWatchdog) {
        if (timeoutSeconds <= 0)
            throw new IllegalArgumentException("timeoutSeconds must be positive");
        this.spotter = spotter;
        this.timeoutMs = timeoutSeconds * 1000L;
        this.onWake = onWake == null ? hit -> {} : onWake;
        this.clock = clock != null ? clock : System::currentTimeMillis;
        if (externalWatchdog != null) {
            this.watchdog = externalWatchdog;
            this.ownsWatchdog = false;
        } else if (spotter != null) {
            this.watchdog =
                    Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "tela-wake-watchdog");
                        t.setDaemon(true);
                        return t;
                    });
            this.ownsWatchdog = true;
        } else {
            this.watchdog = null;
            this.ownsWatchdog = false;
        }
        if (this.watchdog != null) {
            this.watchdog.scheduleAtFixedRate(
                    this::checkTimeout,
                    CHECK_INTERVAL_SECONDS,
                    CHECK_INTERVAL_SECONDS,
                    TimeUnit.SECONDS);
        }
    }

    /**
     * 返回不启用唤醒词的门（{@link #isEnabled()} 为 false，音频全量放行）。
     *
     * @return 恒开放的门实例
     */
    public static WakeWordGate disabled() {
        return new WakeWordGate(null, 30, null);
    }

    /**
     * 是否启用唤醒词守门（即构造时传入了 spotter）。
     *
     * @return 启用返回 true
     */
    public boolean isEnabled() {
        return spotter != null;
    }

    /** 回到待唤醒状态：只过 KWS，音频不放行，直到命中唤醒词。 */
    public void arm() {
        if (spotter == null || closed) return;
        awaitingWake = true;
        conversing = false;
        lastActivity = clock.getAsLong();
        spotter.reset();
    }

    /**
     * 过滤一帧 PCM16 音频：待唤醒时只送 KWS，命中唤醒词触发 {@code onWake} 并放行该帧； 对话中直接放行并刷新活动时间。
     *
     * @param pcm16Frame 单声道 PCM16 帧
     * @return 该帧是否放行（待唤醒且未命中时为 false）
     */
    public boolean accept(byte[] pcm16Frame) {
        if (spotter == null || closed) return true;
        if (awaitingWake) {
            String hit = spotter.accept(pcm16Frame);
            if (hit != null && !hit.isEmpty()) {
                awaitingWake = false;
                lastActivity = clock.getAsLong();
                onWake.accept(hit);
                return true;
            }
            return false;
        }
        lastActivity = clock.getAsLong();
        return true;
    }

    /** 刷新活动时间（视为一次用户活动，推迟静默超时回待唤醒）。 */
    public void touch() {
        lastActivity = clock.getAsLong();
    }

    /**
     * 标记是否处于对话中：对话中看门狗不做静默超时回收。
     *
     * @param conversing true 表示对话进行中
     */
    public void setConversing(boolean conversing) {
        this.conversing = conversing;
        lastActivity = clock.getAsLong();
    }

    /**
     * 是否处于待唤醒状态（音频只过 KWS，不放行）。
     *
     * @return 待唤醒返回 true
     */
    public boolean isAwaitingWake() {
        return awaitingWake;
    }

    void checkTimeout() {
        if (spotter == null || closed || awaitingWake || conversing) return;
        if (clock.getAsLong() - lastActivity > timeoutMs) arm();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (spotter != null) spotter.close();
        if (watchdog != null && ownsWatchdog) watchdog.shutdownNow();
    }
}
