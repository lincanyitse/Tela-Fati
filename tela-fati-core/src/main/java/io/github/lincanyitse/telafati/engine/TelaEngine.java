package io.github.lincanyitse.telafati.engine;

/** 引擎基础接口：统一 VAD / ASR / LLM / TTS / Codec 的生命周期与命名。 */
public interface TelaEngine extends AutoCloseable {

    /**
     * @return 引擎实现名称（用于日志与诊断）
     */
    String name();

    /**
     * @return 引擎是否处于可用（未关闭）状态
     */
    boolean isRunning();

    /** 释放引擎占用的资源；实现应保证幂等（重复调用无副作用）。 */
    @Override
    void close();
}
