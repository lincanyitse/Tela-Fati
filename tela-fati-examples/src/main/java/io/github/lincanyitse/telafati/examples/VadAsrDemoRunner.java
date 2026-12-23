package io.github.lincanyitse.telafati.examples;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.SpeechSegment;
import io.github.lincanyitse.telafati.audio.WavFile;
import io.github.lincanyitse.telafati.codec.AudioResampler;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import io.github.lincanyitse.telafati.starter.TelaFatiProperties;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * VAD → ASR 闭环 Demo：输入任意采样率 WAV（自动混单声道并用 libsoxr 重采样至 16k）， VAD 优先 silero（存在 silero_vad.onnx
 * 时），否则使用内置自研 AdaptiveVadEngine（零模型）。
 */
@Component
@ConditionalOnProperty("tela.fati.demo.vad-asr")
public class VadAsrDemoRunner implements CommandLineRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(VadAsrDemoRunner.class);

    private final TelaFatiProperties telaProperties;

    /** 构造器注入全局配置（读取 providers 注册表）。 */
    public VadAsrDemoRunner(TelaFatiProperties telaProperties) {
        this.telaProperties = telaProperties;
    }

    @Value("${tela.fati.demo.models:}")
    private String modelsDir;

    @Value("${tela.fati.demo.wav:}")
    private String wavPath;

    @Value("${tela.fati.demo.vad.provider:auto}")
    private String vadProvider;

    @Value("${tela.fati.demo.vad-asr.asr:auto}")
    private String asrProvider;

    @Override
    public void run(String... args) throws Exception {
        if (wavPath.isEmpty() || !Files.isRegularFile(Path.of(wavPath))) {
            LOGGER.error("请指定 --tela.fati.demo.wav=<音频 WAV 路径>");
            return;
        }
        WavFile.WavData wav = WavFile.read(Path.of(wavPath));
        byte[] mono = wav.monoPcm();
        byte[] pcm16k =
                wav.sampleRate() == 16000
                        ? mono
                        : AudioResampler.resample(mono, wav.sampleRate(), 16000);
        LOGGER.info(
                "输入 WAV: {}Hz {}ch -> 16kHz mono ({} 字节)",
                wav.sampleRate(),
                wav.channels(),
                pcm16k.length);

        Path root = Path.of(modelsDir);
        try (StreamingVadEngine vad = DemoEngines.createVad(root, vadProvider, 16000);
                AsrEngine asr =
                        DemoEngines.createAsr(
                                root, asrProvider, 16000, telaProperties.getProviders())) {
            List<SpeechSegment> segments =
                    FlowCollectors.collectList(
                            vad.detect(FlowPublishers.fromIterable(List.of(pcm16k))));
            LOGGER.info("VAD ({}) 切分出 {} 段语音，开始识别…", vad.name(), segments.size());
            int i = 1;
            for (SpeechSegment seg : segments) {
                String text = asr.transcribe(seg);
                LOGGER.info("[{}] {} ~ {} ms : {}", i++, seg.startMs(), seg.endMs(), text);
            }
        }
    }
}
