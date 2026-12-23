package io.github.lincanyitse.telafati.local;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;
import io.github.lincanyitse.telafati.asr.StreamingAsrEngine;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TranscriptEvent;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.function.Consumer;

/** 基于 sherpa-onnx OnlineRecognizer（transducer / streaming zipformer）的流式 ASR。 */
public final class SherpaStreamingAsrEngine implements StreamingAsrEngine {

    private final OnlineRecognizer recognizer;
    private volatile boolean running = true;

    /**
     * 创建流式 ASR（transducer：encoder/decoder/joiner 与 tokens.txt 按目录约定命名）。
     *
     * @param modelDir 模型目录
     * @param sampleRate 音频采样率（Hz）
     */
    public SherpaStreamingAsrEngine(String modelDir, int sampleRate) {
        Path dir = Path.of(Objects.requireNonNull(modelDir, "modelDir"));
        OnlineRecognizerConfig config =
                OnlineRecognizerConfig.builder()
                        .setFeatureConfig(featureConfig(sampleRate))
                        .setOnlineModelConfig(onlineTransducerModel(dir))
                        .setEnableEndpoint(false)
                        .setDecodingMethod("greedy_search")
                        .build();
        this.recognizer = new OnlineRecognizer(config);
    }

    @Override
    public Flow.Publisher<TelaFatiEvent> transcribe(Flow.Publisher<SpeechSegment> segments) {
        Objects.requireNonNull(segments, "segments");
        return subscriber ->
                segments.subscribe(
                        new Flow.Subscriber<>() {
                            @Override
                            public void onSubscribe(Flow.Subscription subscription) {
                                subscriber.onSubscribe(subscription);
                                subscription.request(Long.MAX_VALUE);
                            }

                            @Override
                            public void onNext(SpeechSegment segment) {
                                try {
                                    String last =
                                            recognizeSegment(
                                                    segment,
                                                    text ->
                                                            subscriber.onNext(
                                                                    TranscriptEvent
                                                                            .partialTranscript(
                                                                                    text)));
                                    subscriber.onNext(TranscriptEvent.finalTranscript(last));
                                } catch (Throwable t) {
                                    subscriber.onError(t);
                                }
                            }

                            @Override
                            public void onError(Throwable throwable) {
                                subscriber.onError(throwable);
                            }

                            @Override
                            public void onComplete() {
                                subscriber.onComplete();
                            }
                        });
    }

    @Override
    public String transcribe(SpeechSegment segment) {
        return recognizeSegment(segment, null);
    }

    static OnlineModelConfig onlineTransducerModel(Path dir) {
        OnlineTransducerModelConfig transducer =
                OnlineTransducerModelConfig.builder()
                        .setEncoder(ModelFiles.requireModel(dir, "encoder"))
                        .setDecoder(ModelFiles.requireModel(dir, "decoder"))
                        .setJoiner(ModelFiles.requireModel(dir, "joiner"))
                        .build();
        return OnlineModelConfig.builder()
                .setTransducer(transducer)
                .setTokens(ModelFiles.requireText(dir, "tokens.txt"))
                .setNumThreads(1)
                .setProvider("cpu")
                .build();
    }

    static FeatureConfig featureConfig(int sampleRate) {
        return FeatureConfig.builder().setSampleRate(sampleRate).setFeatureDim(80).build();
    }

    private synchronized String recognizeSegment(
            SpeechSegment segment, Consumer<String> onPartial) {
        OnlineStream stream = recognizer.createStream();
        try {
            String lastText = "";
            byte[] pcm = segment.pcm();
            int frameBytes = PcmFrames.frameBytes(segment.sampleRate(), 1, 20);
            for (int offset = 0; offset < pcm.length; offset += frameBytes) {
                int end = Math.min(pcm.length, offset + frameBytes);
                stream.acceptWaveform(
                        Pcm16.toFloats(pcm, offset, end - offset), segment.sampleRate());
                while (recognizer.isReady(stream)) {
                    recognizer.decode(stream);
                    if (onPartial != null) {
                        String text = recognizer.getResult(stream).getText();
                        if (text != null && !text.isEmpty() && !text.equals(lastText)) {
                            onPartial.accept(text);
                            lastText = text;
                        }
                    }
                }
            }
            stream.inputFinished();
            while (recognizer.isReady(stream)) recognizer.decode(stream);
            String text = recognizer.getResult(stream).getText();
            return text == null ? "" : text.strip();
        } finally {
            stream.release();
        }
    }

    @Override
    public String name() {
        return "sherpa-onnx-streaming-asr";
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
