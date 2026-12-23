package io.github.lincanyitse.telafati.local;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;
import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import java.nio.file.Path;
import java.util.Objects;

/** 基于 sherpa-onnx 离线识别器（默认 SenseVoiceSmall）的非流式实现。 */
public final class SherpaAsrEngine implements AsrEngine {

    private final OfflineRecognizer recognizer;
    private volatile boolean running = true;

    /**
     * 创建 SenseVoice 离线 ASR（greedy 解码、单线程 CPU、开启逆文本规范化）。
     *
     * @param modelPath SenseVoice {@code model*.onnx} 路径
     * @param tokensPath tokens.txt 路径
     * @param sampleRate 输入音频采样率（Hz）
     */
    public SherpaAsrEngine(String modelPath, String tokensPath, int sampleRate) {
        Objects.requireNonNull(modelPath, "modelPath");
        Objects.requireNonNull(tokensPath, "tokensPath");
        OfflineSenseVoiceModelConfig senseVoice =
                OfflineSenseVoiceModelConfig.builder()
                        .setModel(modelPath)
                        .setLanguage("auto")
                        .setInverseTextNormalization(true)
                        .build();
        OfflineModelConfig modelConfig =
                OfflineModelConfig.builder()
                        .setSenseVoice(senseVoice)
                        .setTokens(tokensPath)
                        .setNumThreads(1)
                        .setProvider("cpu")
                        .build();
        OfflineRecognizerConfig config =
                OfflineRecognizerConfig.builder()
                        .setFeatureConfig(
                                FeatureConfig.builder()
                                        .setSampleRate(sampleRate)
                                        .setFeatureDim(80)
                                        .build())
                        .setOfflineModelConfig(modelConfig)
                        .setDecodingMethod("greedy_search")
                        .build();
        this.recognizer = new OfflineRecognizer(config);
    }

    /**
     * 按目录约定创建 SenseVoice 离线 ASR：自动定位 {@code model*.onnx}（跳过 LFS 指针文件，优先 int8）与 {@code tokens.txt}。
     *
     * @param dir 模型目录
     * @param sampleRate 输入音频采样率（Hz）
     * @return ASR 引擎实例
     */
    public static SherpaAsrEngine fromDir(Path dir, int sampleRate) {
        Objects.requireNonNull(dir, "dir");
        return new SherpaAsrEngine(
                ModelFiles.requireModel(dir, "model"),
                ModelFiles.requireText(dir, "tokens.txt"),
                sampleRate);
    }

    @Override
    public synchronized String transcribe(SpeechSegment segment) {
        OfflineStream stream = recognizer.createStream();
        try {
            stream.acceptWaveform(Pcm16.toFloats(segment.pcm()), segment.sampleRate());
            recognizer.decode(stream);
            String text = recognizer.getResult(stream).getText();
            return text == null ? "" : text.trim();
        } finally {
            stream.release();
        }
    }

    @Override
    public String name() {
        return "sherpa-onnx-asr";
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public synchronized void close() {
        if (!running) return;
        running = false;
        recognizer.release();
    }
}
