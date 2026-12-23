package io.github.lincanyitse.telafati.audio;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * RIFF/WAVE 读写工具：支持解析 PCM(1) 16bit/32bit、IEEE float(3) 32bit（自动转 PCM16）与
 * WAVE_FORMAT_EXTENSIBLE(65534)； 支持多声道读取与混音到单声道。纯 Java 实现，不依赖 native 库。
 */
public final class WavFile {

    private WavFile() {}

    /**
     * 解析结果：统一为 16bit 有符号小端 PCM 数据及采样信息。
     *
     * @param pcm 16bit 有符号小端 PCM 数据（多声道交错，可用 {@link #monoPcm()} 转单声道）
     * @param sampleRate 采样率（Hz），必须为正
     * @param channels 声道数，必须为正
     */
    public record WavData(byte[] pcm, int sampleRate, int channels) {
        public WavData {
            if (sampleRate <= 0 || channels <= 0) {
                throw new IllegalArgumentException("invalid wav sampleRate/channels");
            }
        }

        /**
         * 将多声道 PCM 混音为单声道。
         *
         * @return 单声道 PCM16 字节数组（新数组）
         */
        public byte[] monoPcm() {
            return Pcm16.downmixToMono(pcm, channels);
        }
    }

    /**
     * 读取并解析 RIFF/WAVE 文件。
     *
     * @param path WAV 文件路径
     * @return 解析结果（PCM16、采样率、声道数）
     * @throws IOException 读取文件失败时抛出
     * @throws IllegalArgumentException 文件不是合法的 RIFF/WAVE 或格式不支持时抛出
     */
    public static WavData read(Path path) throws IOException {
        return parse(Files.readAllBytes(path));
    }

    /**
     * 解析 RIFF/WAVE 字节数组：支持 PCM(1) 16bit / 32bit / 8bit、IEEE float(3) 32bit（自动转 PCM16）与
     * WAVE_FORMAT_EXTENSIBLE(65534)，不支持压缩格式。
     *
     * @param bytes 完整 WAV 文件字节
     * @return 解析结果（统一为 PCM16）
     * @throws IllegalArgumentException 不是 RIFF/WAVE、缺少 fmt 或 data 块、或格式不支持时抛出
     */
    public static WavData parse(byte[] bytes) {
        if (bytes.length < 12 || !"RIFF".equals(tag(bytes, 0)) || !"WAVE".equals(tag(bytes, 8))) {
            throw new IllegalArgumentException("not a RIFF/WAVE file");
        }
        int pos = 12;
        int audioFormat = -1;
        int channels = 0;
        int sampleRate = 0;
        int bitsPerSample = 0;
        byte[] dataChunk = null;

        while (pos + 8 <= bytes.length) {
            String id = tag(bytes, pos);
            long rawSize = Integer.toUnsignedLong(le32(bytes, pos + 4));
            int dataStart = pos + 8;
            int avail = Math.max(0, bytes.length - dataStart);
            int chunkSize = rawSize > avail ? avail : (int) rawSize;

            if ("fmt ".equals(id) && chunkSize >= 16) {
                audioFormat = le16(bytes, dataStart) & 0xFFFF;
                channels = le16(bytes, dataStart + 2) & 0xFFFF;
                sampleRate = le32(bytes, dataStart + 4);
                bitsPerSample = le16(bytes, dataStart + 14) & 0xFFFF;
                if (audioFormat == 0xFFFE && chunkSize >= 40) {
                    // WAVE_FORMAT_EXTENSIBLE: SubFormat GUID first 2 bytes at offset +24
                    audioFormat = le16(bytes, dataStart + 24) & 0xFFFF;
                }
            } else if ("data".equals(id)) {
                dataChunk = Arrays.copyOfRange(bytes, dataStart, dataStart + chunkSize);
            }
            if ("data".equals(id) && rawSize > avail) {
                break; // truncated stream-sized data chunk
            }
            long next = (long) dataStart + rawSize + (rawSize & 1L);
            if (next <= pos) break;
            pos = next > Integer.MAX_VALUE ? bytes.length : (int) next;
        }

        if (dataChunk == null || channels <= 0 || sampleRate <= 0) {
            throw new IllegalArgumentException("WAV missing fmt or data chunk");
        }

        byte[] pcm16;
        if (audioFormat == 1 && bitsPerSample == 16) {
            pcm16 = dataChunk;
        } else if (audioFormat == 3 && bitsPerSample == 32) {
            ByteBuffer bb = ByteBuffer.wrap(dataChunk).order(ByteOrder.LITTLE_ENDIAN);
            int count = dataChunk.length / 4;
            float[] floats = new float[count];
            for (int i = 0; i < count; i++) floats[i] = bb.getFloat(i * 4);
            pcm16 = Pcm16.fromFloats(floats);
        } else if (audioFormat == 1 && bitsPerSample == 32) {
            ByteBuffer bb = ByteBuffer.wrap(dataChunk).order(ByteOrder.LITTLE_ENDIAN);
            int count = dataChunk.length / 4;
            short[] shorts = new short[count];
            for (int i = 0; i < count; i++) shorts[i] = (short) (bb.getInt(i * 4) >> 16);
            pcm16 = Pcm16.fromShorts(shorts);
        } else if (audioFormat == 1 && bitsPerSample == 8) {
            short[] shorts = new short[dataChunk.length];
            for (int i = 0; i < dataChunk.length; i++)
                shorts[i] = (short) ((dataChunk[i] & 0xFF) - 128 << 8);
            pcm16 = Pcm16.fromShorts(shorts);
        } else {
            throw new IllegalArgumentException(
                    "unsupported WAV format=" + audioFormat + " bits=" + bitsPerSample);
        }
        return new WavData(pcm16, sampleRate, channels);
    }

    /**
     * 将 PCM16 数据写成 RIFF/WAVE 文件（PCM 16bit 小端标准头）。
     *
     * @param path 输出文件路径
     * @param pcm 16bit 有符号小端 PCM 数据
     * @param sampleRate 采样率（Hz），必须为正
     * @param channels 声道数，必须为正
     * @throws IOException 写文件失败时抛出
     */
    public static void write(Path path, byte[] pcm, int sampleRate, int channels)
            throws IOException {
        byte[] header = header(pcm.length, sampleRate, channels);
        try (OutputStream out = Files.newOutputStream(path)) {
            out.write(header);
            out.write(pcm);
        }
    }

    /**
     * 将 PCM16 数据编码为完整的 RIFF/WAVE 字节数组（44 字节标准头 + 数据）。
     *
     * @param pcm 16bit 有符号小端 PCM 数据
     * @param sampleRate 采样率（Hz），必须为正
     * @param channels 声道数，必须为正
     * @return 完整 WAV 文件字节
     */
    public static byte[] toBytes(byte[] pcm, int sampleRate, int channels) {
        byte[] out = new byte[44 + pcm.length];
        System.arraycopy(header(pcm.length, sampleRate, channels), 0, out, 0, 44);
        System.arraycopy(pcm, 0, out, 44, pcm.length);
        return out;
    }

    private static byte[] header(int dataLen, int sampleRate, int channels) {
        if (sampleRate <= 0 || channels <= 0) {
            throw new IllegalArgumentException("sampleRate/channels must be positive");
        }
        ByteBuffer b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        b.putInt(36 + dataLen);
        b.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        b.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        b.putInt(16);
        b.putShort((short) 1);
        b.putShort((short) channels);
        b.putInt(sampleRate);
        b.putInt(sampleRate * channels * 2);
        b.putShort((short) (channels * 2));
        b.putShort((short) 16);
        b.put("data".getBytes(StandardCharsets.US_ASCII));
        b.putInt(dataLen);
        return b.array();
    }

    private static String tag(byte[] b, int off) {
        return new String(b, off, 4, StandardCharsets.US_ASCII);
    }

    private static int le16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }
}
