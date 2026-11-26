package io.github.lincanyitse.telafati.codec;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 最小 Ogg 复用写出器：把 Opus 包封装为标准 {@code .opus} 文件
 * （OggS 页 + OpusHead/OpusTags，granule 按 48kHz 累计）。
 * 输入应为 48kHz 编码的包（先经 {@link io.github.lincanyitse.telafati.audio.PcmResampler}）。
 */
public final class OggOpusWriter {

    private static final int OGG_SAMPLE_RATE = 48000;
    /** RFC 7845 推荐的 pre-skip（80ms @ 48kHz） */
    private static final int PRE_SKIP = 3840;
    private static final int PACKETS_PER_PAGE = 50;
    /** Ogg 页 CRC：多项式 0x04C11DB7，MSB 优先，初值 0，无反射/异或 */
    private static final long OGG_CRC_POLY = 0x04C11DB7L;

    private OggOpusWriter() {
    }

    public static void write(OutputStream out, List<byte[]> packets, int channels) throws IOException {
        writePage(out, 0, 0, List.of(opusHead(channels)), true, false);
        writePage(out, 1, 0, List.of(opusTags()), false, false);
        int seq = 2;
        long granule = 0;
        for (int start = 0; start < packets.size(); start += PACKETS_PER_PAGE) {
            int end = Math.min(start + PACKETS_PER_PAGE, packets.size());
            List<byte[]> pagePackets = packets.subList(start, end);
            granule += (long) pagePackets.size() * OGG_SAMPLE_RATE * 20 / 1000;
            writePage(out, seq++, granule, pagePackets, false, end == packets.size());
        }
    }

    private static byte[] opusHead(int channels) {
        byte[] head = new byte[19];
        System.arraycopy("OpusHead".getBytes(StandardCharsets.US_ASCII), 0, head, 0, 8);
        head[8] = 1;                                   // version
        head[9] = (byte) channels;
        putLe16(head, 10, PRE_SKIP);
        putLe32(head, 12, OGG_SAMPLE_RATE);            // input sample rate
        putLe16(head, 16, 0);                          // output gain
        head[18] = 0;                                  // channel mapping family
        return head;
    }

    private static byte[] opusTags() {
        byte[] vendor = "Tela Fati".getBytes(StandardCharsets.UTF_8);
        byte[] tags = new byte[8 + 4 + vendor.length + 4];
        System.arraycopy("OpusTags".getBytes(StandardCharsets.US_ASCII), 0, tags, 0, 8);
        putLe32(tags, 8, vendor.length);
        System.arraycopy(vendor, 0, tags, 12, vendor.length);
        putLe32(tags, 12 + vendor.length, 0);          // comment count
        return tags;
    }

    private static void writePage(OutputStream out, int sequence, long granule,
                                  List<byte[]> packets, boolean bos, boolean eos) throws IOException {
        int segmentCount = 0;
        int totalData = 0;
        for (byte[] packet : packets) {
            segmentCount += packet.length / 255 + 1;
            totalData += packet.length;
        }
        if (segmentCount > 255) {
            throw new IllegalArgumentException("单页分片数超过 Ogg 上限: " + segmentCount);
        }

        ByteArrayOutputStream buf = new ByteArrayOutputStream(27 + segmentCount + totalData);
        byte[] header = new byte[27 + segmentCount];
        System.arraycopy("OggS".getBytes(StandardCharsets.US_ASCII), 0, header, 0, 4);
        header[4] = 0;                                 // stream structure version
        header[5] = (byte) ((bos ? 2 : 0) | (eos ? 4 : 0));
        putLe64(header, 6, granule);
        putLe32(header, 14, 1);                        // stream serial
        putLe32(header, 18, sequence);
        putLe32(header, 22, 0);                        // CRC 占位
        header[26] = (byte) segmentCount;
        int lace = 27;
        for (byte[] packet : packets) {
            int remaining = packet.length;
            while (remaining >= 255) {
                header[lace++] = (byte) 255;
                remaining -= 255;
            }
            header[lace] = (byte) remaining;
        }
        buf.write(header);
        for (byte[] packet : packets) {
            buf.write(packet);
        }

        byte[] page = buf.toByteArray();
        putLe32(page, 22, (int) oggCrc(page));
        out.write(page);
    }

    private static long oggCrc(byte[] data) {
        long crc = 0;
        for (byte b : data) {
            crc ^= (b & 0xFFL) << 24;
            for (int i = 0; i < 8; i++) {
                crc = (crc & 0x80000000L) != 0
                        ? ((crc << 1) ^ OGG_CRC_POLY) & 0xFFFFFFFFL
                        : (crc << 1) & 0xFFFFFFFFL;
            }
        }
        return crc;
    }

    private static void putLe16(byte[] buf, int offset, int value) {
        buf[offset] = (byte) (value & 0xFF);
        buf[offset + 1] = (byte) ((value >> 8) & 0xFF);
    }

    private static void putLe32(byte[] buf, int offset, int value) {
        for (int i = 0; i < 4; i++) {
            buf[offset + i] = (byte) ((value >>> (8 * i)) & 0xFF);
        }
    }

    private static void putLe64(byte[] buf, int offset, long value) {
        for (int i = 0; i < 8; i++) {
            buf[offset + i] = (byte) ((value >>> (8 * i)) & 0xFF);
        }
    }
}
