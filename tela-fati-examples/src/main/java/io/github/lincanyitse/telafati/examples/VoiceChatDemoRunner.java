package io.github.lincanyitse.telafati.examples;

import io.github.lincanyitse.telafati.asr.AsrEngine;
import io.github.lincanyitse.telafati.audio.MicrophoneInput;
import io.github.lincanyitse.telafati.audio.PcmFrames;
import io.github.lincanyitse.telafati.audio.SpeakerOutput;
import io.github.lincanyitse.telafati.examples.support.Mp3Decoder;
import io.github.lincanyitse.telafati.examples.support.WavReader;
import io.github.lincanyitse.telafati.examples.support.WavWriter;
import io.github.lincanyitse.telafati.llm.StreamingLlmEngine;
import io.github.lincanyitse.telafati.local.EdgeTtsEngine;
import io.github.lincanyitse.telafati.local.OllamaLlmEngine;
import io.github.lincanyitse.telafati.local.SherpaAsrEngine;
import io.github.lincanyitse.telafati.local.SherpaStreamingAsrEngine;
import io.github.lincanyitse.telafati.local.SherpaTtsEngine;
import io.github.lincanyitse.telafati.local.SherpaVadEngine;
import io.github.lincanyitse.telafati.reactive.FlowCollectors;
import io.github.lincanyitse.telafati.reactive.FlowPublishers;
import io.github.lincanyitse.telafati.starter.VoicePipeline;
import io.github.lincanyitse.telafati.tts.StreamingTtsEngine;
import io.github.lincanyitse.telafati.vad.StreamingVadEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 语音对话 Demo：语音输入 → VAD → ASR → LLM → TTS 播放。
 *
 * <p>启动参数：{@code --tela.fati.demo.voice-chat=true --tela.fati.demo.models=<模型目录>}
 * 模型目录约定：{@code silero_vad.onnx}、{@code streaming-zipformer-zh-14M/}
 * （或 sense-voice 结构，取决于 voice.asr）、{@code vits-melo-tts-zh_en/}
 * （voice.tts=sherpa 时需要）。</p>
 */
@Component
@ConditionalOnProperty("tela.fati.demo.voice-chat")
public class VoiceChatDemoRunner implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(VoiceChatDemoRunner.class);
    private static final int SAMPLE_RATE = 16000;

    @Value("${tela.fati.demo.models:}")
    private String modelsDir;

    @Value("${tela.fati.demo.ollama.base-url:http://localhost:11434}")
    private String baseUrl;

    @Value("${tela.fati.demo.ollama.model:qwen2.5:7b}")
    private String model;

    /** mic 或 wav（默认 wav，无头环境可用） */
    @Value("${tela.fati.demo.voice.input:wav}")
    private String inputMode;

    /** wav 模式必填：输入录音（16kHz 单声道 16bit） */
    @Value("${tela.fati.demo.voice.wav:}")
    private String wavPath;

    /** 是否播放回答（false 时写文件，供无头验证） */
    @Value("${tela.fati.demo.voice.play:true}")
    private boolean play;

    /** streaming（流式 zipformer）或 offline（SenseVoice） */
    @Value("${tela.fati.demo.voice.asr:streaming}")
    private String asrProvider;

    /** sherpa（本地 vits）或 edge（云端 Edge TTS） */
    @Value("${tela.fati.demo.voice.tts:sherpa}")
    private String ttsProvider;

    @Value("${tela.fati.demo.voice.output:voice-output.wav}")
    private String output;

    @Override
    public void run(String... args) throws Exception {
        Path vadModel = Path.of(modelsDir, "silero_vad.onnx");
        if (!Files.isRegularFile(vadModel)) {
            log.error("VAD 模型缺失: {}。请下载 silero_vad.onnx 放到 <模型目录>。", vadModel);
            return;
        }
        if ("wav".equals(inputMode) && (wavPath.isEmpty() || !Files.isRegularFile(Path.of(wavPath)))) {
            log.error("wav 输入模式需要 --tela.fati.demo.voice.wav=<16kHz 单声道 16bit WAV>");
            return;
        }

        try (StreamingVadEngine vad = new SherpaVadEngine(vadModel.toString(), SAMPLE_RATE);
             AsrEngine asr = createAsr();
             StreamingLlmEngine llm = new OllamaLlmEngine(baseUrl, model);
             StreamingTtsEngine tts = createTts()) {
            VoicePipeline voice = new VoicePipeline(vad, asr, llm, tts);

            if ("wav".equals(inputMode)) {
                runRound(voice, wavFrames(), tts);
            } else if ("pcm16".equalsIgnoreCase(tts.outputEncoding())) {
                runDuplex(voice, tts.outputSampleRate());
            } else {
                log.error("麦克风打断模式需要 PCM16 输出的 TTS(流式播放);"
                        + "当前引擎 {} 输出 {},请改用 --tela.fati.demo.voice.tts=sherpa",
                        tts.name(), tts.outputEncoding());
            }
        }
    }

    private Flow.Publisher<byte[]> wavFrames() throws Exception {
        WavReader.WavData wav = WavReader.read(Path.of(wavPath));
        if (wav.sampleRate() != SAMPLE_RATE) {
            log.warn("WAV 采样率 {}Hz 与引擎 {}Hz 不一致，识别可能异常", wav.sampleRate(), SAMPLE_RATE);
        }
        return FlowPublishers.fromIterable(PcmFrames.split(wav.pcm(), SAMPLE_RATE * 20 / 1000 * 2));
    }

    private void runRound(VoicePipeline voice, Flow.Publisher<byte[]> frames,
                          StreamingTtsEngine tts) throws Exception {
        runRound(voice, frames, tts, new AtomicReference<>());
    }

    private void runRound(VoicePipeline voice, Flow.Publisher<byte[]> frames,
                          StreamingTtsEngine tts, AtomicReference<String> heard) throws Exception {
        long t0 = System.currentTimeMillis();
        List<byte[]> audio = FlowCollectors.collectList(voice.listenAndRespond(frames, text -> {
            heard.set(text);
            log.info("用户说：{}", text);
        }));
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        audio.forEach(pcm::writeBytes);
        log.info("回答合成完成：{} 字节，{} ms", pcm.size(), System.currentTimeMillis() - t0);
        handleOutput(pcm.toByteArray(), tts);
    }

    /**
     * 麦克风打断模式:单条长会话,边收音频边播放;用户开口即打断当前播报。
     * 说"再见/拜拜"结束会话。
     */
    private void runDuplex(VoicePipeline voice, int playbackRate) throws Exception {
        log.info("麦克风模式(可打断):请说话,说“再见”结束");
        ByteArrayOutputStream recorded = new ByteArrayOutputStream();
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        AtomicReference<SpeakerOutput> speakerRef = new AtomicReference<>();
        CountDownLatch sessionDone = new CountDownLatch(1);

        try (MicrophoneInput mic = MicrophoneInput.open(SAMPLE_RATE)) {
            SpeakerOutput speaker = play ? SpeakerOutput.open(playbackRate) : null;
            speakerRef.set(speaker);
            if (speaker != null) {
                speaker.startStreaming();
            }
            voice.listenAndRespond(mic, new VoicePipeline.Callbacks(
                    text -> {
                        log.info("用户说：{}", text);
                        if (text.contains("再见") || text.contains("拜拜")) {
                            log.info("再见！");
                            SpeakerOutput sp = speakerRef.get();
                            if (sp != null) {
                                sp.stopPlayback();
                            }
                            subscription.get().cancel();
                            sessionDone.countDown();
                        }
                    },
                    () -> {
                        SpeakerOutput sp = speakerRef.get();
                        if (sp != null) {
                            sp.stopPlayback();
                            sp.startStreaming();
                        }
                        log.info("（已打断，听你讲）");
                    }))
                    .subscribe(new Flow.Subscriber<>() {
                        @Override
                        public void onSubscribe(Flow.Subscription s) {
                            subscription.set(s);
                            s.request(Long.MAX_VALUE);
                        }

                        @Override
                        public void onNext(byte[] chunk) {
                            if (speakerRef.get() != null) {
                                speakerRef.get().writeChunk(chunk);
                            } else {
                                recorded.writeBytes(chunk);
                            }
                        }

                        @Override
                        public void onError(Throwable throwable) {
                            log.error("会话异常", throwable);
                            sessionDone.countDown();
                        }

                        @Override
                        public void onComplete() {
                            sessionDone.countDown();
                        }
                    });
            sessionDone.await();
            if (speaker != null) {
                speaker.finishStreaming();
            }
        } finally {
            SpeakerOutput speaker = speakerRef.get();
            if (speaker != null) {
                speaker.close();
            }
        }
        if (!play && recorded.size() > 0) {
            Path out = Path.of(output);
            WavWriter.write(out, recorded.toByteArray(), playbackRate);
            log.info("已写出 {}", out.toAbsolutePath());
        }
    }

    private void handleOutput(byte[] audio, StreamingTtsEngine tts) throws Exception {
        if ("pcm16".equalsIgnoreCase(tts.outputEncoding())) {
            if (play) {
                try (SpeakerOutput speaker = SpeakerOutput.open(tts.outputSampleRate())) {
                    speaker.play(audio);
                }
            } else {
                Path out = Path.of(output);
                WavWriter.write(out, audio, tts.outputSampleRate());
                log.info("已写出 {}", out.toAbsolutePath());
            }
        } else {
            // MP3 输出(如 Edge TTS)
            if (play) {
                Mp3Decoder.PcmAudio decoded = Mp3Decoder.decode(audio);
                try (SpeakerOutput speaker = SpeakerOutput.open(decoded.sampleRate())) {
                    speaker.play(decoded.pcm());
                }
            } else {
                Path out = Path.of(output);
                Files.write(out, audio);
                log.info("已写出 {}（MP3）", out.toAbsolutePath());
            }
        }
    }

    private AsrEngine createAsr() {
        if ("offline".equals(asrProvider)) {
            Path dir = Path.of(modelsDir, "sense-voice");
            Path int8 = dir.resolve("model.int8.onnx");
            Path asrModel = Files.isRegularFile(int8) && int8.toFile().length() > 1024
                    ? int8 : dir.resolve("model.onnx");
            return new SherpaAsrEngine(asrModel.toString(),
                    dir.resolve("tokens.txt").toString(), SAMPLE_RATE);
        }
        return new SherpaStreamingAsrEngine(
                Path.of(modelsDir, "streaming-zipformer-zh-14M").toString(), SAMPLE_RATE);
    }

    private StreamingTtsEngine createTts() {
        if ("edge".equals(ttsProvider)) {
            return new EdgeTtsEngine("zh-CN-XiaoxiaoNeural");
        }
        Path dir = Path.of(modelsDir, "vits-melo-tts-zh_en");
        Path modelFile = dir.resolve("model.onnx");
        if (!Files.isRegularFile(modelFile)) {
            modelFile = dir.resolve("model.int8.onnx");
        }
        Path lexicon = dir.resolve("lexicon.txt");
        return new SherpaTtsEngine(modelFile.toString(), dir.resolve("tokens.txt").toString(),
                Files.isRegularFile(lexicon) ? lexicon.toString() : "");
    }
}
