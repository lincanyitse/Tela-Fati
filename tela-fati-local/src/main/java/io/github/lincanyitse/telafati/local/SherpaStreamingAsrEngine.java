package io.github.lincanyitse.telafati.local;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;
import io.github.lincanyitse.telafati.asr.StreamingAsrEngine;
import io.github.lincanyitse.telafati.audio.Pcm16;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.event.TelaFatiEvent;
import io.github.lincanyitse.telafati.event.TranscriptEvent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.function.Consumer;

/**
 * 基于 sherpa-onnx OnlineRecognizer 的流式 ASR（transducer 系模型，
 * 如 streaming-zipformer-zh-14M）。识别边界 = VAD 语音段边界；
 * 段内逐帧送入，文本变化即发 partial，段末发 final。
 */
public final class SherpaStreamingAsrEngine implements StreamingAsrEngine {

    private final OnlineRecognizer recognizer;
    private volatile boolean running = true;

    /**
     * @param modelDir  模型目录，内含 encoder/decoder/joiner（优先 int8）与 tokens.txt
     * @param sampleRate 特征采样率（通常 16000）
     */
    public SherpaStreamingAsrEngine(String modelDir, int sampleRate) {
        Path dir = Path.of(Objects.requireNonNull(modelDir, "modelDir must not be null"));
        String encoder = requireFile(dir, "encoder.int8.onnx", "encoder-epoch-99-avg-1.int8.onnx",
                "encoder.onnx", "encoder-epoch-99-avg-1.onnx");
        String decoder = requireFile(dir, "decoder.int8.onnx", "decoder-epoch-99-avg-1.int8.onnx",
                "decoder.onnx", "decoder-epoch-99-avg-1.onnx");
        String joiner = requireFile(dir, "joiner.int8.onnx", "joiner-epoch-99-avg-1.int8.onnx",
                "joiner.onnx", "joiner-epoch-99-avg-1.onnx");
        String tokens = requireFile(dir, "tokens.txt");

        OnlineTransducerModelConfig transducer = OnlineTransducerModelConfig.builder()
                .setEncoder(encoder)
                .setDecoder(decoder)
                .setJoiner(joiner)
                .build();
        OnlineModelConfig modelConfig = OnlineModelConfig.builder()
                .setTransducer(transducer)
                .setTokens(tokens)
                .setNumThreads(1)
                .setProvider("cpu")
                .build();
        FeatureConfig featureConfig = FeatureConfig.builder()
                .setSampleRate(sampleRate)
                .setFeatureDim(80)
                .build();
        OnlineRecognizerConfig config = OnlineRecognizerConfig.builder()
                .setFeatureConfig(featureConfig)
                .setOnlineModelConfig(modelConfig)
                .setEnableEndpoint(false)
                .setDecodingMethod("greedy_search")
                .build();
        this.recognizer = new OnlineRecognizer(config);
    }

    private static String requireFile(Path dir, String... candidates) {
        for (String name : candidates) {
            Path file = dir.resolve(name);
            if (Files.isRegularFile(file) && file.toFile().length() > 1024) {
                return file.toString();
            }
        }
        throw new IllegalArgumentException("模型目录 " + dir + " 中缺少 "
                + String.join(" / ", candidates));
    }

    @Override
    public Flow.Publisher<TelaFatiEvent> transcribe(Flow.Publisher<SpeechSegment> segments) {
        Objects.requireNonNull(segments, "segments must not be null");
        return subscriber -> segments.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscriber.onSubscribe(subscription);
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(SpeechSegment segment) {
                String lastText = recognizeSegment(segment, text ->
                        subscriber.onNext(TranscriptEvent.partialTranscript(text)));
                subscriber.onNext(TranscriptEvent.finalTranscript(lastText));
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
        return recognizeSegment(segment, text -> {
        });
    }

    /**
     * 逐帧送入识别；文本变化时回调 partial；返回段末定稿文本。
     */
    private String recognizeSegment(SpeechSegment segment, Consumer<String> onPartial) {
        OnlineStream stream = recognizer.createStream();
        try {
            String lastText = "";
            byte[] pcm = segment.pcm();
            int frameBytes = segment.sampleRate() * 20 / 1000 * 2;
            for (int offset = 0; offset + frameBytes <= pcm.length; offset += frameBytes) {
                stream.acceptWaveform(Pcm16.toFloats(pcm, offset, frameBytes), segment.sampleRate());
                if (recognizer.isReady(stream)) {
                    recognizer.decode(stream);
                    String text = recognizer.getResult(stream).getText();
                    if (!text.isEmpty() && !text.equals(lastText)) {
                        onPartial.accept(text);
                        lastText = text;
                    }
                }
            }
            stream.inputFinished();
            while (recognizer.isReady(stream)) {
                recognizer.decode(stream);
            }
            return recognizer.getResult(stream).getText().strip();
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
    public void close() {
        running = false;
        recognizer.release();
    }
}
