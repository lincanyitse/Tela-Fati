package io.github.lincanyitse.telafati.local;

import com.k2fsa.sherpa.onnx.KeywordSpotter;
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import io.github.lincanyitse.telafati.audio.Pcm16;
import java.nio.file.Path;
import java.util.Objects;

/**
 * 基于 sherpa-onnx KeywordSpotter 的流式唤醒词检测（实现自研 {@link
 * io.github.lincanyitse.telafati.vad.KeywordSpotter} SPI）。 输入按实现内部缓冲重组（支持任意大小 PCM16 块）。单流实例，方法同步。
 */
public final class SherpaKeywordSpotter
        implements io.github.lincanyitse.telafati.vad.KeywordSpotter {

    private final KeywordSpotter spotter;
    private final OnlineStream stream;
    private final int sampleRate;
    private boolean closed;

    /**
     * 创建唤醒词检测器（复用流式 transducer 目录约定；keywordsFile 为空时读取目录下 {@code keywords.txt}）。
     *
     * @param modelDir 模型目录
     * @param keywordsFile 关键词文件路径（null 或空则自动定位）
     * @param sampleRate 音频采样率（Hz）
     */
    public SherpaKeywordSpotter(String modelDir, String keywordsFile, int sampleRate) {
        Path dir = Path.of(Objects.requireNonNull(modelDir, "modelDir"));
        KeywordSpotterConfig config =
                new KeywordSpotterConfig.Builder()
                        .setFeatureConfig(SherpaStreamingAsrEngine.featureConfig(sampleRate))
                        .setOnlineModelConfig(SherpaStreamingAsrEngine.onlineTransducerModel(dir))
                        .setKeywordsFile(
                                keywordsFile != null && !keywordsFile.isEmpty()
                                        ? keywordsFile
                                        : ModelFiles.requireText(dir, "keywords.txt"))
                        .setNumTrailingBlanks(1)
                        .build();
        this.spotter = new KeywordSpotter(config);
        this.stream = spotter.createStream();
        this.sampleRate = sampleRate;
    }

    @Override
    public synchronized String accept(byte[] pcm16) {
        if (closed) throw new IllegalStateException("SherpaKeywordSpotter 已关闭");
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

    @Override
    public synchronized void reset() {
        if (!closed) spotter.reset(stream);
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        stream.release();
        spotter.release();
    }
}
