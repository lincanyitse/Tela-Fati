package io.github.lincanyitse.telafati.starter;

import java.util.concurrent.Semaphore;

/**
 * 引擎会话守卫：限制 realtime / xiaozhi 等端点同时占用的语音会话数（默认 1）。 多路并发需底层 VAD/ASR 支持多流（如 AdaptiveVadEngine
 * 或引擎池化）。
 */
public final class EngineSessionGuard {

    private final Semaphore permits;

    /** 创建守卫，默认同时只允许 1 路会话。 */
    public EngineSessionGuard() {
        this(1);
    }

    /**
     * 创建守卫。
     *
     * @param maxConcurrent 同时允许的会话数，必须为正
     * @throws IllegalArgumentException 当 {@code maxConcurrent} 非正时
     */
    public EngineSessionGuard(int maxConcurrent) {
        if (maxConcurrent <= 0)
            throw new IllegalArgumentException("maxConcurrent must be positive");
        this.permits = new Semaphore(maxConcurrent);
    }

    /**
     * 非阻塞尝试占用一个会话名额，立即返回。
     *
     * @return 成功占用返回 true；名额已满返回 false（调用方应拒绝新连接）
     */
    public boolean tryAcquire() {
        return permits.tryAcquire();
    }

    /** 释放一个会话名额，必须与成功 {@link #tryAcquire()} 配对调用。 */
    public void release() {
        permits.release();
    }
}
