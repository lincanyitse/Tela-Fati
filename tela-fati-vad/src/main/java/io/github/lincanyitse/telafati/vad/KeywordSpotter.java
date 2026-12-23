package io.github.lincanyitse.telafati.vad;

/** 唤醒词检测器 SPI：与具体模型运行时解耦，便于测试与替换实现。 输入约定为单声道 16kHz PCM16 小端音频（各实现自行切帧）。 */
public interface KeywordSpotter extends AutoCloseable {

    /** 喂入一段 PCM16 音频；命中唤醒词返回关键词文本并重置内部流，未命中返回 null。 */
    String accept(byte[] pcm16);

    /** 重置内部流状态（丢弃已缓存的音频历史）。 */
    void reset();

    /** 释放唤醒词检测占用的资源（模型、线程等）。 */
    @Override
    void close();
}
