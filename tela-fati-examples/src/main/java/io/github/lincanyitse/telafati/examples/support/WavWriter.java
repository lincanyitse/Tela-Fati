package io.github.lincanyitse.telafati.examples.support;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 极简 WAV 写出器：16bit 单声道 PCM。
 */
public final class WavWriter {

    private WavWriter() {
    }

    public static void write(Path path, byte[] pcm, int sampleRate) throws IOException {
        try (OutputStream out = Files.newOutputStream(path)) {
            ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            header.put("RIFF".getBytes());
            header.putInt(36 + pcm.length);
            header.put("WAVE".getBytes());
            header.put("fmt ".getBytes());
            header.putInt(16);
            header.putShort((short) 1);
            header.putShort((short) 1);
            header.putInt(sampleRate);
            header.putInt(sampleRate * 2);
            header.putShort((short) 2);
            header.putShort((short) 16);
            header.put("data".getBytes());
            header.putInt(pcm.length);
            out.write(header.array());
            out.write(pcm);
        }
    }
}
