package io.github.lincanyitse.telafati.examples.support;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * 极简 RIFF/WAVE 解析器：仅支持 PCM（format 1）16bit 单声道。
 */
public final class WavReader {

    private WavReader() {
    }

    public record WavData(byte[] pcm, int sampleRate) {
    }

    public static WavData read(Path path) throws IOException {
        byte[] bytes = Files.readAllBytes(path);
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (bytes.length < 44
                || !"RIFF".equals(tag(buf, 0))
                || !"WAVE".equals(tag(buf, 8))) {
            throw new IllegalArgumentException("不是有效的 WAV 文件: " + path);
        }

        Integer sampleRate = null;
        int channels = -1;
        int bitsPerSample = -1;
        int audioFormat = -1;
        byte[] pcm = null;

        int pos = 12;
        while (pos + 8 <= bytes.length) {
            String chunkId = tag(buf, pos);
            int chunkSize = buf.getInt(pos + 4);
            if ("fmt ".equals(chunkId) && chunkSize >= 16) {
                audioFormat = buf.getShort(pos + 8);
                channels = buf.getShort(pos + 10);
                sampleRate = buf.getInt(pos + 12);
                bitsPerSample = buf.getShort(pos + 22);
            } else if ("data".equals(chunkId)) {
                pcm = Arrays.copyOfRange(bytes, pos + 8, Math.min(pos + 8 + chunkSize, bytes.length));
            }
            pos += 8 + chunkSize + (chunkSize & 1);
        }

        if (audioFormat != 1) {
            throw new IllegalArgumentException("仅支持 PCM（format=1）WAV，实际: " + audioFormat);
        }
        if (channels != 1) {
            throw new IllegalArgumentException("仅支持单声道 WAV，实际: " + channels);
        }
        if (bitsPerSample != 16) {
            throw new IllegalArgumentException("仅支持 16bit WAV，实际: " + bitsPerSample);
        }
        if (sampleRate == null || pcm == null) {
            throw new IllegalArgumentException("WAV 缺少 fmt 或 data 块: " + path);
        }
        return new WavData(pcm, sampleRate);
    }

    private static String tag(ByteBuffer buf, int offset) {
        return new String(new byte[]{
                buf.get(offset), buf.get(offset + 1), buf.get(offset + 2), buf.get(offset + 3)});
    }
}
