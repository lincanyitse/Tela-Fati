package io.github.lincanyitse.telafati.examples;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.MicrophoneInput;
import io.github.lincanyitse.telafati.audio.SpeakerOutput;
import io.github.lincanyitse.telafati.audio.WavFile;
import io.github.lincanyitse.telafati.codec.AudioResampler;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.PcmTtsEngine;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import io.github.lincanyitse.telafati.starter.TelaFatiProperties;
import io.github.lincanyitse.telafati.starter.VoicePipeline;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 语音对话 Demo：支持 sherpa 本地 ASR / 内置 Adaptive VAD、本地 vits 或 Edge TTS（MP3 自动经自研解码转 PCM 播放）， Edge TTS
 * 也可直接参与 barge-in 全双工（原项目 Edge TTS 因 MP3 输出不支持打断模式）。
 */
@Component
@ConditionalOnProperty("tela.fati.demo.voice-chat")
public class VoiceChatDemoRunner implements CommandLineRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoiceChatDemoRunner.class);
    private static final int MIC_RATE = 16000;

    private final TelaFatiProperties telaProperties;

    /** 构造器注入全局配置（读取 providers 注册表）。 */
    public VoiceChatDemoRunner(TelaFatiProperties telaProperties) {
        this.telaProperties = telaProperties;
    }

    @Value("${tela.fati.demo.models:}")
    private String modelsDir;

    @Value("${tela.fati.demo.ollama.base-url:http://localhost:11434}")
    private String ollamaBaseUrl;

    @Value("${tela.fati.demo.ollama.model:qwen2.5:7b}")
    private String ollamaModel;

    @Value("${tela.fati.demo.llm.provider:ollama}")
    private String llmProvider;

    @Value("${tela.fati.demo.llm.base-url:}")
    private String llmBaseUrl;

    @Value("${tela.fati.demo.llm.api-key:}")
    private String llmApiKey;

    @Value("${tela.fati.demo.llm.model:}")
    private String llmModel;

    @Value("${tela.fati.demo.voice.input:wav}")
    private String inputMode;

    @Value("${tela.fati.demo.voice.wav:}")
    private String wavPath;

    @Value("${tela.fati.demo.voice.play:true}")
    private boolean play;

    @Value("${tela.fati.demo.voice.asr:auto}")
    private String asrProvider;

    @Value("${tela.fati.demo.voice.vad:auto}")
    private String vadProvider;

    @Value("${tela.fati.demo.voice.tts:auto}")
    private String ttsProvider;

    @Value("${tela.fati.demo.voice.playback-rate:24000}")
    private int playbackRate;

    @Value("${tela.fati.demo.voice.output:voice-output.wav}")
    private String output;

    @Override
    public void run(String... args) throws Exception {
        Path root = Path.of(modelsDir);
        StreamingTtsEngine rawTts =
                DemoEngines.createTts(root, ttsProvider, telaProperties.getProviders());
        if (rawTts == null) return;
        try (StreamingVadEngine vad = DemoEngines.createVad(root, vadProvider, MIC_RATE);
                AsrEngine asr =
                        DemoEngines.createAsr(
                                root, asrProvider, MIC_RATE, telaProperties.getProviders());
                StreamingLlmEngine llm =
                        DemoEngines.createLlm(
                                llmProvider,
                                ollamaBaseUrl,
                                ollamaModel,
                                llmBaseUrl,
                                llmApiKey,
                                llmModel,
                                telaProperties.getProviders());
                StreamingTtsEngine pcmTts = new PcmTtsEngine(rawTts, playbackRate)) {
            VoicePipeline voice = new VoicePipeline(vad, asr, llm, pcmTts);
            if ("wav".equalsIgnoreCase(inputMode)) {
                if (wavPath.isEmpty()) {
                    LOGGER.error("wav 模式需要 --tela.fati.demo.voice.wav=<路径>");
                    return;
                }
                runWavRound(voice, pcmTts);
            } else {
                runMicDuplex(voice);
            }
        }
    }

    private void runWavRound(VoicePipeline voice, StreamingTtsEngine pcmTts) throws Exception {
        WavFile.WavData wav = WavFile.read(Path.of(wavPath));
        byte[] mono = wav.monoPcm();
        byte[] pcm16k =
                wav.sampleRate() == MIC_RATE
                        ? mono
                        : AudioResampler.resample(mono, wav.sampleRate(), MIC_RATE);
        List<byte[]> audio =
                FlowCollectors.collectList(
                        voice.listenAndRespond(
                                FlowPublishers.of(pcm16k), text -> LOGGER.info("用户说: {}", text)));
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        audio.forEach(all::writeBytes);
        handlePcmOutput(all.toByteArray());
    }

    private void runMicDuplex(VoicePipeline voice) throws Exception {
        LOGGER.info("麦克风全双工模式：请说话，说“再见/拜拜”结束");
        ByteArrayOutputStream recorded = new ByteArrayOutputStream();
        AtomicReference<Flow.Subscription> subRef = new AtomicReference<>();
        AtomicReference<SpeakerOutput> speakerRef = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);

        try (MicrophoneInput mic = MicrophoneInput.open(MIC_RATE)) {
            SpeakerOutput speaker = play ? SpeakerOutput.open(playbackRate) : null;
            speakerRef.set(speaker);
            if (speaker != null) speaker.startStreaming();
            voice.listenAndRespond(
                            mic,
                            new VoicePipeline.Callbacks(
                                    text -> {
                                        LOGGER.info("用户说: {}", text);
                                        if (text.contains("再见") || text.contains("拜拜")) {
                                            if (speakerRef.get() != null)
                                                speakerRef.get().stopPlayback();
                                            Flow.Subscription s = subRef.get();
                                            if (s != null) s.cancel();
                                            done.countDown();
                                        }
                                    },
                                    () -> {
                                        SpeakerOutput sp = speakerRef.get();
                                        if (sp != null) {
                                            sp.stopPlayback();
                                            sp.startStreaming();
                                        }
                                        LOGGER.info("（已打断，听你讲）");
                                    }))
                    .subscribe(
                            new Flow.Subscriber<>() {
                                @Override
                                public void onSubscribe(Flow.Subscription s) {
                                    subRef.set(s);
                                    s.request(Long.MAX_VALUE);
                                }

                                @Override
                                public void onNext(byte[] chunk) {
                                    try {
                                        if (speakerRef.get() != null)
                                            speakerRef.get().writeChunk(chunk);
                                        else recorded.writeBytes(chunk);
                                    } catch (SpeakerOutput.PlaybackStoppedException ignored) {
                                        // 打断瞬间丢弃剩余块
                                    }
                                }

                                @Override
                                public void onError(Throwable throwable) {
                                    LOGGER.error("语音会话异常", throwable);
                                    done.countDown();
                                }

                                @Override
                                public void onComplete() {
                                    done.countDown();
                                }
                            });
            done.await();
        } finally {
            if (speakerRef.get() != null) speakerRef.get().close();
        }
        if (!play && recorded.size() > 0) writeWav(recorded.toByteArray());
    }

    private void handlePcmOutput(byte[] pcm) throws Exception {
        if (play) {
            try (SpeakerOutput speaker = SpeakerOutput.open(playbackRate)) {
                speaker.play(pcm);
            }
        } else {
            writeWav(pcm);
        }
    }

    private void writeWav(byte[] pcm) throws Exception {
        Path out = Path.of(output).toAbsolutePath();
        if (out.getParent() != null) Files.createDirectories(out.getParent());
        WavFile.write(out, pcm, playbackRate, 1);
        LOGGER.info("回答 PCM 已写出: {} ({} Hz, {} 字节)", out, playbackRate, pcm.length);
    }
}
