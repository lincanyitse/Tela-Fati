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

import java.util.Objects;

/**
 * 基于 sherpa-onnx 离线识别器（默认 SenseVoiceSmall）的非流式实现。
 */
public final class SherpaAsrEngine implements AsrEngine {

    private final OfflineRecognizer recognizer;
    private volatile boolean running = true;

    /**
     * @param modelPath   模型文件（如 SenseVoiceSmall 的 model.onnx）
     * @param tokensPath  tokens.txt 路径
     * @param sampleRate  输入音频采样率（应与识别器特征配置一致，通常 16000）
     */
    public SherpaAsrEngine(String modelPath, String tokensPath, int sampleRate) {
        Objects.requireNonNull(modelPath, "modelPath must not be null");
        Objects.requireNonNull(tokensPath, "tokensPath must not be null");

        OfflineSenseVoiceModelConfig senseVoice = OfflineSenseVoiceModelConfig.builder()
                .setModel(modelPath)
                .setLanguage("auto")
                .setInverseTextNormalization(true)
                .build();
        OfflineModelConfig modelConfig = OfflineModelConfig.builder()
                .setSenseVoice(senseVoice)
                .setTokens(tokensPath)
                .setNumThreads(1)
                .setProvider("cpu")
                .build();
        FeatureConfig featureConfig = FeatureConfig.builder()
                .setSampleRate(sampleRate)
                .setFeatureDim(80)
                .build();
        OfflineRecognizerConfig config = OfflineRecognizerConfig.builder()
                .setFeatureConfig(featureConfig)
                .setOfflineModelConfig(modelConfig)
                .setDecodingMethod("greedy_search")
                .build();
        this.recognizer = new OfflineRecognizer(config);
    }

    @Override
    public String transcribe(SpeechSegment segment) {
        OfflineStream stream = recognizer.createStream();
        try {
            stream.acceptWaveform(Pcm16.toFloats(segment.pcm()), segment.sampleRate());
            recognizer.decode(stream);
            return recognizer.getResult(stream).getText().trim();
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
    public void close() {
        running = false;
        recognizer.release();
    }
}
