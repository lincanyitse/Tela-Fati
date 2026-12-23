package io.github.lincanyitse.telafati.codec;

import io.github.lincanyitse.telafati.engine.TelaEngine;
import java.util.concurrent.Flow;

/** 音频编码器：PCM16（小端 16bit）流 -> 编码包流（Opus/Speex 为逐包，MP3 为字节流块）。 */
public interface AudioEncoder extends TelaEngine {

    /**
     * 编码 PCM16 帧流为编码包流。
     *
     * @param pcm16Frames PCM16 小端帧字节流发布者
     * @return 编码包流发布者
     */
    Flow.Publisher<byte[]> encode(Flow.Publisher<byte[]> pcm16Frames);

    /** 参考单帧 PCM 字节数。 */
    int frameBytes();

    /**
     * @return 编码目标采样率（Hz）
     */
    int sampleRate();

    /**
     * @return 声道数
     */
    int channels();
}
