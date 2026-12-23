package io.github.lincanyitse.telafati.codec;

import io.github.lincanyitse.telafati.engine.TelaEngine;
import java.util.concurrent.Flow;

/** 音频解码器：编码包/字节流 -> PCM16（小端 16bit）音频块。 */
public interface AudioDecoder extends TelaEngine {

    /**
     * 解码编码包/字节流为 PCM16 音频块流。
     *
     * @param packets 编码包流发布者
     * @return PCM16 小端字节流发布者
     */
    Flow.Publisher<byte[]> decode(Flow.Publisher<byte[]> packets);
}
