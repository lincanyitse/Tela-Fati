package io.github.lincanyitse.telafati.examples;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.audio.WavFile;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CodecDemoRunnerTest {

    @Test
    void codecDemoProducesAllSixArtifactsAndDecodesBack(@TempDir Path tempDir) throws Exception {
        CodecDemoRunner runner = new CodecDemoRunner();
        Field f = CodecDemoRunner.class.getDeclaredField("outputDir");
        f.setAccessible(true);
        f.set(runner, tempDir.toString());

        runner.run();

        Path wav = tempDir.resolve("01-source.wav");
        Path opus = tempDir.resolve("02-opus.opus");
        Path opusWav = tempDir.resolve("02-opus-roundtrip.wav");
        Path mp3 = tempDir.resolve("03-mp3.mp3");
        Path mp3Wav = tempDir.resolve("03-mp3-roundtrip.wav");
        Path spx = tempDir.resolve("04-speex-wb.spxraw");
        Path spxWav = tempDir.resolve("04-speex-roundtrip.wav");
        Path rs24 = tempDir.resolve("05-resampled-24k.wav");
        Path den = tempDir.resolve("06-denoised.wav");

        for (Path p : new Path[] {wav, opus, opusWav, mp3, mp3Wav, spx, spxWav, rs24, den}) {
            assertTrue(Files.isRegularFile(p) && Files.size(p) > 0, "缺少输出文件: " + p);
        }

        assertEquals(16000, WavFile.read(opusWav).sampleRate());
        assertEquals(16000, WavFile.read(mp3Wav).sampleRate());
        assertEquals(16000, WavFile.read(spxWav).sampleRate());
        WavFile.WavData resampled = WavFile.read(rs24);
        assertEquals(24000, resampled.sampleRate());
        assertEquals(48000, resampled.pcm().length / 2, "2s 16k(32000 样本) 1.5x -> 24k(48000 样本)");

        // Speex 裸流头应为 SpeexHeader
        byte[] spxRaw = Files.readAllBytes(spx);
        assertEquals("Speex   ", new String(spxRaw, 0, 8, StandardCharsets.US_ASCII));
    }
}
