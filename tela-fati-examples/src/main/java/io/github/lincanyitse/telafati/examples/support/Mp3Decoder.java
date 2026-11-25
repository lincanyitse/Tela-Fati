package io.github.lincanyitse.telafati.examples.support;

import javazoom.jl.decoder.Bitstream;
import javazoom.jl.decoder.Decoder;
import javazoom.jl.decoder.Header;
import javazoom.jl.decoder.SampleBuffer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

/**
 * MP3 → PCM16（小端）解码，用于播放 Edge TTS 输出。
 * 纯 Java（jlayer），无原生库。
 */
public final class Mp3Decoder {

    private Mp3Decoder() {
    }

    public record PcmAudio(byte[] pcm, int sampleRate) {
    }

    public static PcmAudio decode(byte[] mp3) throws Exception {
        Bitstream bitstream = new Bitstream(new ByteArrayInputStream(mp3));
        Decoder decoder = new Decoder();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int sampleRate = -1;
        try {
            Header header;
            while ((header = bitstream.readFrame()) != null) {
                if (sampleRate < 0) {
                    sampleRate = header.frequency();
                }
                SampleBuffer buffer = (SampleBuffer) decoder.decodeFrame(header, bitstream);
                short[] samples = buffer.getBuffer();
                int length = buffer.getBufferLength();
                for (int i = 0; i < length; i++) {
                    out.write(samples[i] & 0xFF);
                    out.write((samples[i] >> 8) & 0xFF);
                }
                bitstream.closeFrame();
            }
        } finally {
            bitstream.close();
        }
        if (sampleRate < 0) {
            throw new IllegalArgumentException("MP3 流中没有可解码的帧");
        }
        return new PcmAudio(out.toByteArray(), sampleRate);
    }
}
