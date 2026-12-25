package io.github.lincanyitse.telafati.asr;

import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.engine.TelaEngine;
import io.github.lincanyitse.telafati.event.TranscriptEvent;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** 自动语音识别（非流式）：一段语音 → 识别文本。 */
public interface AsrEngine extends TelaEngine {

    /**
     * 识别一段完整语音。
     *
     * @param segment 语音段（PCM 数据与采样率见 {@link SpeechSegment}）
     * @return 识别文本
     */
    String transcribe(SpeechSegment segment);

    /**
     * 带超时与外部取消信号的识别。默认委托 {@link #transcribe(SpeechSegment)}（不保证中止底层 IO，旧实现行为完全不变）； 覆写实现应在 {@code
     * timeout} 到期或 {@code cancelled} 返回 true 时尽快中止底层请求并抛出异常。
     *
     * @param segment 语音段（PCM 数据与采样率见 {@link SpeechSegment}）
     * @param timeout 本次调用允许的最长耗时（覆写实现要求为正）
     * @param cancelled 外部取消信号（true 表示立即放弃本次识别；可为 null 表示不监听外部取消）
     * @return 识别文本
     */
    default String transcribe(SpeechSegment segment, Duration timeout, BooleanSupplier cancelled) {
        return transcribe(segment);
    }

    /**
     * 是否支持通过 {@link #openStreamingSession(Consumer, Consumer)} 打开复用长连接的流式会话。默认 {@code false}。
     *
     * @return 支持长连接流式会话时返回 true
     */
    default boolean supportsStreamingSession() {
        return false;
    }

    /**
     * 打开复用长连接的流式识别会话（不支持时默认抛 {@link UnsupportedOperationException}）。
     *
     * @param listener 识别事件回调（partial 与 final 均为 {@link TranscriptEvent}，用 {@code isPartial()}
     *     区分），不可为 null
     * @return 打开的会话
     */
    default StreamingAsrSession openStreamingSession(Consumer<TranscriptEvent> listener) {
        return openStreamingSession(listener, null);
    }

    /**
     * 打开复用长连接的流式识别会话（不支持时默认抛 {@link UnsupportedOperationException}）。
     *
     * @param listener 识别事件回调（partial 与 final 均为 {@link TranscriptEvent}，用 {@code isPartial()}
     *     区分），不可为 null
     * @param onError 会话级异常断连回调（可为 null；用户主动 {@link StreamingAsrSession#close()} 不触发）
     * @return 打开的会话
     */
    default StreamingAsrSession openStreamingSession(
            Consumer<TranscriptEvent> listener, Consumer<Throwable> onError) {
        throw new UnsupportedOperationException(name() + " 不支持流式 ASR 会话");
    }
}
