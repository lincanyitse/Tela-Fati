package io.github.lincanyitse.telafati.tts;

import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import java.io.ByteArrayOutputStream;
import java.util.Map;
import java.util.concurrent.Flow;

/** 语音合成（流式）：文本 → 音频块流。默认非流式方法收集完整流。 */
public interface StreamingTtsEngine extends TtsEngine {

    /**
     * 流式合成：输出音频块流（编码与采样率见 {@link TtsEngine} 的 {@code outputEncoding()}、{@code outputSampleRate()}、
     * {@code outputChannels()}，裸 PCM16 输出保证每个块为偶数字节长度）。
     *
     * <p><b>块粒度与首块延迟取决于底层模型与协议</b>：真正的流式模型可逐步下发小块音频；非流式模型（或先整句生成再返回的服务端） 可能在整句合成完成后只回调一次 {@code
     * onNext} 再 {@code onComplete}；<b>HTTP chunked / SSE 分块传输不等于模型流式生成</b>
     * （服务端仍可能攒齐整句后才一次性分块下发）。调用方不应假设固定块大小或固定首块延迟。
     *
     * <p><b>取消契约</b>：下游调用 {@link Flow.Subscription#cancel()} 时，实现应尽快中止上游 HTTP/WS 读取（取消在途请求、
     * 关闭响应体或中止 WebSocket 连接）并停止后续 {@code onNext}；取消之后不得再发出 {@code onNext}、{@code onComplete} 或
     * {@code onError}。默认 {@link #synthesize} 收集全部音频块，因此非流式模型通过默认 {@code synthesize} 或逐句调用 {@code
     * synthesizeStream} 时首音频延迟同样取决于模型本身。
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
