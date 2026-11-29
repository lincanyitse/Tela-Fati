package io.github.lincanyitse.telafati.local;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotter;
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;
import io.github.lincanyitse.telafati.audio.Pcm16;

import java.nio.file.Path;
import java.util.Objects;

/**
 * 基于 sherpa-onnx KeywordSpotter 的流式唤醒词检测
 * (如 kws-zipformer-wenetspeech 中文模型)。逐帧喂入 PCM16,
 * 命中唤醒词时返回关键词文本。单流实例,非线程安全(accept 已同步)。
 */
public final class SherpaKeywordSpotter implements AutoCloseable {

    private final KeywordSpotter spotter;
    private final OnlineStream stream;
    private final int sampleRate;

    /**
     * @param modelDir 模型目录:encoder/decoder/joiner(int8 优先)、tokens.txt
     * @param keywordsFile 唤醒词定义文件(音素序列 @显示文本,每行一条);
     *                     null 时用 modelDir/keywords.txt
     * @param sampleRate 特征采样率(通常 16000)
     */
    public SherpaKeywordSpotter(String modelDir, String keywordsFile, int sampleRate) {
        Path dir = Path.of(Objects.requireNonNull(modelDir, "modelDir must not be null"));
        OnlineTransducerModelConfig transducer = OnlineTransducerModelConfig.builder()
                .setEncoder(ModelFiles.requireModel(dir, "encoder"))
                .setDecoder(ModelFiles.requireModel(dir, "decoder"))
                .setJoiner(ModelFiles.requireModel(dir, "joiner"))
                .build();
        OnlineModelConfig modelConfig = OnlineModelConfig.builder()
                .setTransducer(transducer)
                .setTokens(ModelFiles.requireText(dir, "tokens.txt"))
                .setNumThreads(1)
                .setProvider("cpu")
                .build();
        KeywordSpotterConfig config = new KeywordSpotterConfig.Builder()
                .setFeatureConfig(FeatureConfig.builder()
                        .setSampleRate(sampleRate)
                        .setFeatureDim(80)
                        .build())
                .setOnlineModelConfig(modelConfig)
                .setKeywordsFile(keywordsFile != null && !keywordsFile.isEmpty()
                        ? keywordsFile : ModelFiles.requireText(dir, "keywords.txt"))
                .setNumTrailingBlanks(1)
                .build();
        this.spotter = new KeywordSpotter(config);
        this.stream = spotter.createStream();
        this.sampleRate = sampleRate;
    }

    /**
     * 喂入一段 PCM16(小端)音频;命中唤醒词返回其文本(随后内部流自动 reset),
     * 未命中返回 null。
     */
    public synchronized String accept(byte[] pcm16) {
        stream.acceptWaveform(Pcm16.toFloats(pcm16), sampleRate);
        String hit = null;
        while (spotter.isReady(stream)) {
            spotter.decode(stream);
            String keyword = spotter.getResult(stream).getKeyword();
            if (keyword != null && !keyword.isEmpty()) {
                hit = keyword;
                spotter.reset(stream);
            }
        }
        return hit;
    }

    /** 清空内部流状态(重新进入待唤醒时调用)。 */
    public synchronized void reset() {
        spotter.reset(stream);
    }

    @Override
    public void close() {
        stream.release();
        spotter.release();
    }
}
