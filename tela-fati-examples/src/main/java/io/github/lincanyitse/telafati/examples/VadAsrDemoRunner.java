package io.github.lincanyitse.telafati.examples;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.examples.support.WavReader;
import io.github.lincanyitse.telafati.local.SherpaAsrEngine;
import io.github.lincanyitse.telafati.local.SherpaVadEngine;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * VAD → ASR 最小闭环：读取 WAV，流式切分语音段，逐段识别并打印。
 *
 * <p>启动参数：{@code --tela.fati.demo.vad-asr=true --tela.fati.demo.models=<模型目录> --tela.fati.demo.wav=<录音>}
 * 模型目录结构：{@code silero_vad.onnx}、{@code sense-voice/model.onnx}（或 model.int8.onnx）、{@code sense-voice/tokens.txt}。</p>
 */
@Component
@ConditionalOnProperty("tela.fati.demo.vad-asr")
public class VadAsrDemoRunner implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(VadAsrDemoRunner.class);

    @Value("${tela.fati.demo.models:}")
    private String modelsDir;

    @Value("${tela.fati.demo.wav:}")
    private String wavPath;

    @Override
    public void run(String... args) throws Exception {
        Path vadModel;
        Path asrModel;
        Path tokens;
        try {
            vadModel = requireFile(Path.of(modelsDir, "silero_vad.onnx"));
            Path senseVoiceDir = Path.of(modelsDir, "sense-voice");
            Path int8Model = senseVoiceDir.resolve("model.int8.onnx");
            asrModel = Files.exists(int8Model) ? int8Model
                    : requireFile(senseVoiceDir.resolve("model.onnx"));
            tokens = requireFile(senseVoiceDir.resolve("tokens.txt"));
        } catch (IllegalArgumentException e) {
            log.error("{}。模型请从 https://github.com/k2-fsa/sherpa-onnx/releases 下载（silero_vad.onnx 与 sense-voice 模型包），按 README 目录结构放置。", e.getMessage());
            return;
        }

        WavReader.WavData wav = WavReader.read(Path.of(wavPath));
        log.info("WAV: {} Hz, {} 字节 PCM", wav.sampleRate(), wav.pcm().length);

        try (StreamingVadEngine vad = new SherpaVadEngine(vadModel.toString(), wav.sampleRate());
             AsrEngine asr = new SherpaAsrEngine(asrModel.toString(), tokens.toString(), wav.sampleRate())) {
            List<byte[]> frames = PcmFrames.split(wav.pcm(), vad.frameBytes());
            log.info("切成 {} 帧（每帧 {} 字节），送入 VAD…", frames.size(), vad.frameBytes());

            List<SpeechSegment> segments = FlowCollectors.collectList(
                    vad.detect(FlowPublishers.fromIterable(frames)));
            log.info("VAD 切分出 {} 段语音，开始逐段识别…", segments.size());

            int index = 1;
            for (SpeechSegment segment : segments) {
                String text = asr.transcribe(segment);
                log.info("[{}] {} ~ {} ms : {}", index++, segment.startMs(), segment.endMs(), text);
            }
            log.info("闭环完成。");
        }
    }

    private Path requireFile(Path path) {
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("模型文件缺失: " + path);
        }
        return path;
    }
}
