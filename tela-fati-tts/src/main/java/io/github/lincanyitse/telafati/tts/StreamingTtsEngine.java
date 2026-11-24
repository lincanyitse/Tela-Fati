package io.github.lincanyitse.telafati.tts;

import io.github.lincanyitse.telafati.reactive.FlowCollectors;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;

/**
 * 语音合成（流式）：文本 → 音频块流。
 */
public interface StreamingTtsEngine extends TtsEngine {

    /**
     * 流式合成，按序输出音频块（PCM16）。
     */
    Flow.Publisher<byte[]> synthesizeStream(String text, Map<String, Object> options);

    @Override
    default byte[] synthesize(String text, Map<String, Object> options) {
        List<byte[]> chunks = FlowCollectors.collectList(synthesizeStream(text, options));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] chunk : chunks) {
            out.writeBytes(chunk);
        }
        return out.toByteArray();
    }
}
