package io.github.lincanyitse.telafati.tts;

import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import java.io.ByteArrayOutputStream;
import java.util.Map;
import java.util.concurrent.Flow;

/** 语音合成（流式）：文本 → 音频块流。默认非流式方法收集完整流。 */
public interface StreamingTtsEngine extends TtsEngine {

    /**
     * 流式合成：输出音频块流（编码与采样率见 {@link TtsEngine} 的 output* 方法）。
     *
     * @param text 待合成文本
     * @param options 实现相关的选项（如音色、语速等）；可为 null，含义由实现定义
     * @return 音频块发布者
     */
    Flow.Publisher<byte[]> synthesizeStream(String text, Map<String, Object> options);

    /**
     * 以流式方式合成整段文本：收集全部音频块拼接返回。
     *
     * @param text 待合成文本
     * @param options 实现相关的选项
     * @return 完整音频字节
     */
    @Override
    default byte[] synthesize(String text, Map<String, Object> options) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] chunk : FlowCollectors.collectList(synthesizeStream(text, options))) {
            out.writeBytes(chunk);
        }
        return out.toByteArray();
    }
}
