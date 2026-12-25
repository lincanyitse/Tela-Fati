package io.github.lincanyitse.telafati.local;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import java.time.Duration;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * 带标点恢复的 ASR 装饰器：先调用底层 {@link AsrEngine#transcribe(SpeechSegment)} 得到整句文本， 再交给 {@link
 * PunctuationRestorer} 补充标点。适用于云端 ASR 或本地未开启标点输出的模型，直接接入 {@code VoicePipeline} 可改善下游 {@code
 * SentenceSplitter} 分句准确度。
 */
public final class PunctuatingAsrEngine implements AsrEngine {

    private final AsrEngine delegate;
    private final PunctuationRestorer restorer;
    private volatile boolean closed;

    /**
     * 创建标点恢复装饰器。
     *
     * @param delegate 底层 ASR 引擎
     * @param restorer 标点恢复器（{@code close} 时一并幂等关闭）
     */
    public PunctuatingAsrEngine(AsrEngine delegate, PunctuationRestorer restorer) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.restorer = Objects.requireNonNull(restorer, "restorer");
    }

    /**
     * 返回被包装的底层 ASR 引擎。
     *
     * @return 底层引擎
     */
    public AsrEngine delegate() {
        return delegate;
    }

    @Override
    public String transcribe(SpeechSegment segment) {
        return punctuate(delegate.transcribe(segment));
    }

    /** 转发可取消/限时重载到 delegate 并保持标点恢复（装饰器不把可取消能力降级回阻塞旧方法）。 */
    @Override
    public String transcribe(SpeechSegment segment, Duration timeout, BooleanSupplier cancelled) {
        return punctuate(delegate.transcribe(segment, timeout, cancelled));
    }

    private String punctuate(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String stripped = raw.strip();
        String punctuated = restorer.addPunctuation(stripped);
        if (punctuated == null || punctuated.isBlank()) return stripped;
        return punctuated.strip();
    }

    @Override
    public String name() {
        return "punctuating-asr(" + delegate.name() + ")";
    }

    @Override
    public boolean isRunning() {
        return !closed && delegate.isRunning();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            delegate.close();
        } finally {
            restorer.close();
        }
    }
}
