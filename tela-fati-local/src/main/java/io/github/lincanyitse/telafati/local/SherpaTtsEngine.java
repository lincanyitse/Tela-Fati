package io.github.lincanyitse.telafati.local;

import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.function.Consumer;

/** 基于 sherpa-onnx 离线 TTS（Vits 系模型）的实现。 */
public final class SherpaTtsEngine implements StreamingTtsEngine {

    private final OfflineTts tts;
    private final int sampleRate;
    private volatile boolean running = true;

    /**
     * 创建 VITS 本地 TTS（单线程 CPU，单声道输出）。
     *
     * @param modelPath VITS {@code model*.onnx} 路径
     * @param tokensPath tokens.txt 路径
     * @param lexiconPath lexicon.txt 路径（无词典传 null 或空串）
     */
    public SherpaTtsEngine(String modelPath, String tokensPath, String lexiconPath) {
        Objects.requireNonNull(modelPath, "modelPath");
        Objects.requireNonNull(tokensPath, "tokensPath");
        OfflineTtsVitsModelConfig vits =
                OfflineTtsVitsModelConfig.builder()
                        .setModel(modelPath)
                        .setTokens(tokensPath)
                        .setLexicon(lexiconPath == null ? "" : lexiconPath)
                        .setDataDir("")
                        .setDictDir("")
                        .build();
        OfflineTtsModelConfig modelConfig =
                OfflineTtsModelConfig.builder()
                        .setVits(vits)
                        .setNumThreads(1)
                        .setProvider("cpu")
                        .build();
        this.tts = new OfflineTts(OfflineTtsConfig.builder().setModel(modelConfig).build());
        this.sampleRate = tts.getSampleRate();
    }

    /**
     * 按目录约定创建 VITS 本地 TTS：自动定位 {@code model*.onnx} 与 {@code tokens.txt}； 若目录下存在 {@code lexicon.txt}
     * 则一并传入。
     *
     * @param dir 模型目录
     * @return TTS 引擎实例
     */
    public static SherpaTtsEngine fromDir(Path dir) {
        Objects.requireNonNull(dir, "dir");
        Path lexicon = dir.resolve("lexicon.txt");
        return new SherpaTtsEngine(
                ModelFiles.requireModel(dir, "model"),
                ModelFiles.requireText(dir, "tokens.txt"),
                Files.isRegularFile(lexicon) ? lexicon.toString() : "");
    }

    /**
     * @return 模型输出采样率（Hz）
     */
    public int sampleRate() {
        return sampleRate;
    }

    @Override
    public int outputSampleRate() {
        return sampleRate;
    }

    @Override
    public int outputChannels() {
        return 1;
    }

    @Override
    public synchronized byte[] synthesize(String text, Map<String, Object> options) {
        GeneratedAudio audio = tts.generate(text, speaker(options), speed(options));
        return Pcm16.fromFloats(audio.getSamples());
    }

    @Override
    public Flow.Publisher<byte[]> synthesizeStream(String text, Map<String, Object> options) {
        Objects.requireNonNull(text, "text");
        int speaker = speaker(options);
        float speed = speed(options);
        return subscriber -> {
            subscriber.onSubscribe(
                    new Flow.Subscription() {
                        private volatile boolean cancelled;
                        private Thread worker;

                        {
                            Thread t =
                                    new Thread(
                                            () -> {
                                                try {
                                                    synchronized (SherpaTtsEngine.this) {
                                                        if (!cancelled) {
                                                            tts.generateWithCallback(
                                                                    text,
                                                                    speaker,
                                                                    speed,
                                                                    (Consumer<float[]>)
                                                                            samples -> {
                                                                                if (!cancelled)
                                                                                    subscriber
                                                                                            .onNext(
                                                                                                    Pcm16
                                                                                                            .fromFloats(
                                                                                                                    samples));
                                                                            });
                                                        }
                                                    }
                                                    if (!cancelled) subscriber.onComplete();
                                                } catch (Throwable err) {
                                                    if (!cancelled) subscriber.onError(err);
                                                }
                                            },
                                            "tela-sherpa-tts");
                            t.setDaemon(true);
                            worker = t;
                            if (!cancelled) t.start();
                        }

                        @Override
                        public void request(long n) {}

                        @Override
                        public void cancel() {
                            cancelled = true;
                            Thread t = worker;
                            if (t != null) t.interrupt();
                        }
                    });
        };
    }

    private int speaker(Map<String, Object> options) {
        Object s = options == null ? null : options.get("speaker");
        return s instanceof Number n ? n.intValue() : 0;
    }

    private float speed(Map<String, Object> options) {
        Object s = options == null ? null : options.get("speed");
        return s instanceof Number n ? n.floatValue() : 1.0f;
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
    public synchronized void close() {
        if (!running) return;
        running = false;
        tts.release();
    }
}
