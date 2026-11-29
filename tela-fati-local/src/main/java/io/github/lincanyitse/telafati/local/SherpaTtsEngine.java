package io.github.lincanyitse.telafati.local;

import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.function.Consumer;

/**
 * 基于 sherpa-onnx 离线 TTS（Vits 系模型，如 vits-melo-tts-zh_en）的实现。
 * 离线生成整句音频；流式接口按合成回调逐块发射。
 *
 * <p>options 支持的键：{@code speaker}（Integer，说话人 id）、
 * {@code speed}（Number，语速倍率，默认 1.0）。</p>
 */
public final class SherpaTtsEngine implements StreamingTtsEngine {

    private final OfflineTts tts;
    private volatile boolean running = true;

    /**
     * @param modelPath   模型文件（如 model.onnx / model.int8.onnx）
     * @param tokensPath  tokens.txt 路径
     * @param lexiconPath lexicon.txt 路径（模型无词表时可传空字符串）
     */
    public SherpaTtsEngine(String modelPath, String tokensPath, String lexiconPath) {
        Objects.requireNonNull(modelPath, "modelPath must not be null");
        OfflineTtsVitsModelConfig vits = OfflineTtsVitsModelConfig.builder()
                .setModel(modelPath)
                .setTokens(Objects.requireNonNull(tokensPath, "tokensPath must not be null"))
                .setLexicon(lexiconPath == null ? "" : lexiconPath)
                .setDataDir("")
                .setDictDir("")
                .build();
        OfflineTtsModelConfig modelConfig = OfflineTtsModelConfig.builder()
                .setVits(vits)
                .setNumThreads(1)
                .setProvider("cpu")
                .build();
        this.tts = new OfflineTts(OfflineTtsConfig.builder()
                .setModel(modelConfig)
                .build());
    }

    /** TTS 输出采样率（写 WAV 等场景使用）。 */
    public int sampleRate() {
        return tts.getSampleRate();
    }

    @Override
    public int outputSampleRate() {
        return sampleRate();
    }

    @Override
    public byte[] synthesize(String text, Map<String, Object> options) {
        GeneratedAudio audio = tts.generate(text, speaker(options), speed(options));
        return Pcm16.fromFloats(audio.getSamples());
    }

    @Override
    public Flow.Publisher<byte[]> synthesizeStream(String text, Map<String, Object> options) {
        Objects.requireNonNull(text, "text must not be null");
        int speaker = speaker(options);
        float speed = speed(options);
        return subscriber -> CompletableFuture.runAsync(() -> {
            try {
                Consumer<float[]> emit = samples -> {
                    subscriber.onNext(Pcm16.fromFloats(samples));
                };
                tts.generateWithCallback(text, speaker, speed, emit);
                subscriber.onComplete();
            } catch (Throwable t) {
                subscriber.onError(t);
            }
        });
    }

    private int speaker(Map<String, Object> options) {
        Object speaker = options == null ? null : options.get("speaker");
        return speaker instanceof Number number ? number.intValue() : 0;
    }

    private float speed(Map<String, Object> options) {
        Object speed = options == null ? null : options.get("speed");
        return speed instanceof Number number ? number.floatValue() : 1.0f;
    }

    @Override
    public String name() {
        return "sherpa-onnx-tts";
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void close() {
        running = false;
        tts.release();
    }
}
