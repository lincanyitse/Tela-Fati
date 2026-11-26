package io.github.lincanyitse.telafati.codec;

import io.github.lincanyitse.telafati.engine.TelaEngine;

import java.util.concurrent.Flow;

/**
 * 音频解码器：编码包流 → PCM16（小端）帧流。
 */
public interface AudioDecoder extends TelaEngine {

    /**
     * 订阅编码包流，输出解码后的 PCM16 帧。
     */
    Flow.Publisher<byte[]> decode(Flow.Publisher<byte[]> packets);
}
