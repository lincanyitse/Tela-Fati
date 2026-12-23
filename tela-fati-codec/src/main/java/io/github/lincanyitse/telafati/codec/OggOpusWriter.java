package io.github.lincanyitse.telafati.codec;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 纯 Java Ogg/Opus 复用封装器（造轮子，替代简易固定帧长假设写法）：
 *
 * <ul>
 *   <li>granule position 由每个包的 Opus TOC 真实解码时长累计（支持 20ms/60ms/任意合法帧长混排）。
 *   <li>pre-skip 建议传 {@link OpusEncoder#lookahead48k()}，实现首尾无损对齐。
 *   <li>支持流式逐包写入与批量一次写出；自动按不超过 255 lacing 分片分页并计算表驱动 Ogg CRC。
 * </ul>
 */
public final class OggOpusWriter implements AutoCloseable {

    private final OutputStream out;
    private final int channels;
    private final int preSkip48k;
    private final int inputSampleRate;
    private final int serial;

    private boolean headersWritten;
    private boolean closed;
    private int sequence;
    private long granule;
    private final List<byte[]> pending = new ArrayList<>();
    private int pendingSegments;

    /**
     * 创建写出器：preSkip 取 libopus 典型默认值 312（48kHz 采样点），输入采样率 48kHz。
     *
     * @param out 目标输出流
     * @param channels 声道数（1 或 2）
     */
    public OggOpusWriter(OutputStream out, int channels) {
        this(out, channels, 312, 48000);
    }

    /**
     * 创建写出器，输入采样率 48kHz。
     *
     * @param out 目标输出流
     * @param channels 声道数（1 或 2）
     * @param preSkip48k 预跳过采样数（48kHz 时间基）；建议传 {@link OpusEncoder#lookahead48k()}
     */
    public OggOpusWriter(OutputStream out, int channels, int preSkip48k) {
        this(out, channels, preSkip48k, 48000);
    }

    /**
     * 创建写出器。
     *
     * @param out 目标输出流
     * @param channels 声道数（1 或 2）
     * @param preSkip48k 预跳过采样数（48kHz 时间基）；建议传 {@link OpusEncoder#lookahead48k()}
     * @param inputSampleRate OpusHead 中声明的原始输入采样率（仅元数据用途）
     * @throws IllegalArgumentException 参数非法时
     */
    public OggOpusWriter(OutputStream out, int channels, int preSkip48k, int inputSampleRate) {
        if (out == null
                || (channels != 1 && channels != 2)
                || preSkip48k < 0
                || inputSampleRate <= 0) {
            throw new IllegalArgumentException("invalid OggOpusWriter arguments");
        }
        this.out = out;
        this.channels = channels;
        this.preSkip48k = preSkip48k;
        this.inputSampleRate = inputSampleRate;
        this.serial = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
    }

    /** 写入一个 Opus 包（任意帧时长，自动计算 granule 贡献）。 */
    public void writePacket(byte[] opusPacket) throws IOException {
        if (closed) throw new IllegalStateException("OggOpusWriter 已关闭");
        if (opusPacket == null || opusPacket.length == 0) return;
        int samples48k = OpusPacketInfo.samplesPerPacket48k(opusPacket);

        ensureHeaders();
        int packetSegments = opusPacket.length / 255 + 1;
        if (!pending.isEmpty() && pendingSegments + packetSegments > 255) {
            flushPendingPage(false);
        }
        pending.add(opusPacket);
        pendingSegments += packetSegments;
        granule += samples48k;
    }

    /**
     * 批量写出：依次写入全部包后自动关闭（preSkip 取默认 312）。
     *
     * @param out 目标输出流
     * @param packets Opus 包列表
     * @param channels 声道数（1 或 2）
     * @throws IOException 写出失败时
     */
    public static void write(OutputStream out, List<byte[]> packets, int channels)
            throws IOException {
        write(out, packets, channels, 312);
    }

    /**
     * 批量写出：依次写入全部包后自动关闭。
     *
     * @param out 目标输出流
     * @param packets Opus 包列表
     * @param channels 声道数（1 或 2）
     * @param preSkip48k 预跳过采样数（48kHz 时间基）
     * @throws IOException 写出失败时
     */
    public static void write(OutputStream out, List<byte[]> packets, int channels, int preSkip48k)
            throws IOException {
        try (OggOpusWriter writer = new OggOpusWriter(out, channels, preSkip48k)) {
            for (byte[] p : packets) writer.writePacket(p);
        }
    }

    /** 结束写出：补写带 EOS 的空页（如有未落页数据则连同数据一起），并冲刷输出流；幂等。 */
    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        ensureHeaders();
        if (!pending.isEmpty()) {
            flushPendingPage(true);
        } else {
            // 无尾包时写一页带 EOS 的空页（或最后一页已带包，保底写一个 0 分片 EOS 页）
            writePage(List.of(), granule, false, true);
        }
        out.flush();
    }

    private void ensureHeaders() throws IOException {
        if (headersWritten) return;
        headersWritten = true;
        writePage(List.of(opusHead()), 0, true, false);
        writePage(List.of(opusTags()), 0, false, false);
    }

    private void flushPendingPage(boolean eos) throws IOException {
        if (pending.isEmpty() && !eos) return;
        List<byte[]> batch = new ArrayList<>(pending);
        pending.clear();
        pendingSegments = 0;
        writePage(batch, granule, false, eos);
    }

    private byte[] opusHead() {
        byte[] head = new byte[19];
        System.arraycopy("OpusHead".getBytes(StandardCharsets.US_ASCII), 0, head, 0, 8);
        head[8] = 1;
        head[9] = (byte) channels;
        OggFormat.putLe16(head, 10, preSkip48k);
        OggFormat.putLe32(head, 12, inputSampleRate);
        OggFormat.putLe16(head, 16, 0);
        head[18] = 0;
        return head;
    }

    private byte[] opusTags() {
        byte[] vendor = "TelaFati-JNA-CWrapper".getBytes(StandardCharsets.UTF_8);
        byte[] tags = new byte[8 + 4 + vendor.length + 4];
        System.arraycopy("OpusTags".getBytes(StandardCharsets.US_ASCII), 0, tags, 0, 8);
        OggFormat.putLe32(tags, 8, vendor.length);
        System.arraycopy(vendor, 0, tags, 12, vendor.length);
        OggFormat.putLe32(tags, 12 + vendor.length, 0);
        return tags;
    }

    private void writePage(List<byte[]> pagePackets, long pageGranule, boolean bos, boolean eos)
            throws IOException {
        int segmentCount = 0;
        int totalData = 0;
        for (byte[] p : pagePackets) {
            segmentCount += p.length / 255 + 1;
            totalData += p.length;
        }
        if (segmentCount > 255) {
            throw new IllegalStateException("Ogg 单页分片数超限: " + segmentCount);
        }

        byte[] page = new byte[27 + segmentCount + totalData];
        page[0] = 'O';
        page[1] = 'g';
        page[2] = 'g';
        page[3] = 'S';
        page[4] = 0;
        page[5] = (byte) ((bos ? 2 : 0) | (eos ? 4 : 0));
        OggFormat.putLe64(page, 6, pageGranule);
        OggFormat.putLe32(page, 14, serial);
        OggFormat.putLe32(page, 18, sequence++);
        page[26] = (byte) segmentCount;
        int lace = 27;
        for (byte[] p : pagePackets) {
            int remaining = p.length;
            while (remaining >= 255) {
                page[lace++] = (byte) 255;
                remaining -= 255;
            }
            page[lace++] = (byte) remaining;
        }
        int dataPos = page.length - totalData;
        for (byte[] p : pagePackets) {
            System.arraycopy(p, 0, page, dataPos, p.length);
            dataPos += p.length;
        }

        OggFormat.putLe32(page, 22, (int) OggFormat.pageCrc(page, 0, page.length));
        out.write(page);
    }
}
