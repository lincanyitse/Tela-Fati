package io.github.lincanyitse.telafati.codec;

/**
 * RFC 6716 / libopus {@code opus_packet_get_nb_samples} 等价纯 Java 实现： 直接从 Opus 包 TOC 字节计算帧数与采样点数（无需
 * native，供 Ogg 封装计算精确 granule position）。
 */
public final class OpusPacketInfo {

    private OpusPacketInfo() {}

    /**
     * 从 Opus 包 TOC 字节计算单帧对应的 48kHz 采样点数（每声道）， 等价 libopus {@code opus_packet_get_samples_per_frame}。
     *
     * @param data Opus 包字节
     * @param offset TOC 字节偏移
     * @param length 包长度
     * @return 单帧 48kHz 时间基采样点数
     * @throws IllegalArgumentException 长度或偏移越界时
     */
    public static int samplesPerFrame48k(byte[] data, int offset, int length) {
        if (length < 1 || offset < 0 || offset + length > data.length) {
            throw new IllegalArgumentException("invalid Opus packet length");
        }
        int toc = data[offset] & 0xFF;
        if ((toc & 0x80) != 0) {
            // CELT-only: 2.5ms << idx
            int idx = (toc >> 3) & 3;
            return (48000 << idx) / 400;
        }
        if ((toc & 0x60) == 0x60) {
            // Hybrid: 10ms or 20ms
            return (toc & 0x08) != 0 ? 960 : 480;
        }
        // SILK: 10/20/40/60ms
        int cfg = (toc >> 3) & 3;
        if (cfg == 3) return 2880;
        return (48000 << cfg) / 100;
    }

    /**
     * 解析 Opus 包内的帧数，等价 libopus {@code opus_packet_get_nb_frames}。
     *
     * @param data Opus 包字节
     * @param offset TOC 字节偏移
     * @param length 包长度
     * @return 帧数（code-3 包取低 6 位帧数）
     * @throws IllegalArgumentException 包长不足或为非法 code-3 包时
     */
    public static int frameCount(byte[] data, int offset, int length) {
        if (length < 1 || offset < 0 || offset + length > data.length) {
            throw new IllegalArgumentException("invalid Opus packet length");
        }
        int c = data[offset] & 3;
        switch (c) {
            case 0:
                return 1;
            case 1:
            case 2:
                return 2;
            default:
                {
                    if (length < 2)
                        throw new IllegalArgumentException(
                                "Opus code-3 packet shorter than 2 bytes");
                    int count = data[offset + 1] & 0x3F;
                    if (count == 0)
                        throw new IllegalArgumentException("Opus code-3 packet has 0 frames");
                    return count;
                }
        }
    }

    /** 单个 Opus 包解码后在 48kHz 时钟下对应的采样点数（每声道）。 */
    public static int samplesPerPacket48k(byte[] packet) {
        return samplesPerPacket48k(packet, 0, packet.length);
    }

    /**
     * 单个 Opus 包解码后在 48kHz 时钟下对应的总采样点数（每声道）。
     *
     * @param data Opus 包字节
     * @param offset TOC 字节偏移
     * @param length 包长度
     * @return 48kHz 时间基采样点数
     * @throws IllegalArgumentException 单包时长超过 120ms 上限或包非法时
     */
    public static int samplesPerPacket48k(byte[] data, int offset, int length) {
        int perFrame = samplesPerFrame48k(data, offset, length);
        int count = frameCount(data, offset, length);
        long total = (long) perFrame * count;
        if (total > 5760) { // 120ms @ 48kHz 上限
            throw new IllegalArgumentException("Opus 单包时长超过 120ms 上限: " + total + " samples@48k");
        }
        return (int) total;
    }
}
