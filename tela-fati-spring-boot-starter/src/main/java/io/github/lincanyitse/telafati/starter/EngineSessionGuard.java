package io.github.lincanyitse.telafati.starter;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 引擎会话守卫：VAD 等引擎为单订阅，realtime / xiaozhi 等端点共享同一把
 * 守卫，保证全进程同时只有一条语音会话。
 */
public final class EngineSessionGuard {

    private final AtomicBoolean active = new AtomicBoolean(false);

    /** 尝试占用会话；已被占用返回 false。 */
    public boolean tryAcquire() {
        return active.compareAndSet(false, true);
    }

    /** 释放会话（仅占用方在连接关闭时调用）。 */
    public void release() {
        active.set(false);
    }
}
