package io.github.lincanyitse.telafati.codec;

import io.github.lincanyitse.telafati.engine.TelaEngine;

import java.util.concurrent.Flow;

/**
 * 音频编码器：PCM16 帧流 → 编码包流。
 * 输入帧长由实现约定（Opus 为 20ms × 采样率 × 声道 × 2 字节）。
 */
public interface AudioEncoder extends TelaEngine {

    /**
     * 订阅 PCM16（小端）帧流，输出编码包。
     * 尾部不足一帧的部分由实现自行补齐或丢弃。
     */
    Flow.Publisher<byte[]> encode(Flow.Publisher<byte[]> pcm16Frames);
}
