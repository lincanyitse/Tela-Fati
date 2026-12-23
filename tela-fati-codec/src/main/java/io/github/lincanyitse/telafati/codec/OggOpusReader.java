package io.github.lincanyitse.telafati.codec;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 纯 Java Ogg/Opus 解封装器：解析 OggS 页、校验 CRC、跨页重组 lacing 包、解析 OpusHead， 并可配合自研 {@link OpusDecoder} 与
 * {@link AudioResampler} 直接还原为任意采样率的 PCM16 音频。
 */
public final class OggOpusReader {

    private OggOpusReader() {}

    /**
     * 解析出的 Ogg Opus 流数据。
     *
     * @param channels 声道数（来自 OpusHead）
     * @param preSkip 解码前需跳过的 48kHz 采样点数（来自 OpusHead）
     * @param inputSampleRate OpusHead 中声明的原始输入采样率（仅元数据）
     * @param packets 音频 Opus 包列表（已剔除 OpusHead/OpusTags 头包）
     * @param endGranule48k 最后一个非 -1 的 granule position（48kHz 时间基；无 EOS 页时为 -1）
     */
    public record OggOpusData(
            int channels,
            int preSkip,
            int inputSampleRate,
            List<byte[]> packets,
            long endGranule48k) {}

    /**
     * 解析 Ogg/Opus 字节流：按 serial 过滤逻辑流、校验页 CRC、跨页重组 lacing 包并解析 OpusHead。
     *
     * @param ogg 完整 .opus 文件字节
     * @return 解封装后的流数据
     * @throws IllegalArgumentException 非 Ogg 文件、页 CRC 不匹配或缺少 OpusHead/OpusTags 时
     */
    public static OggOpusData read(byte[] ogg) {
        if (ogg == null || ogg.length < 27) throw new IllegalArgumentException("not an Ogg file");

        List<byte[]> logicalPackets = new ArrayList<>();
        ByteArrayOutputStream partial = new ByteArrayOutputStream();
        long endGranule = -1;
        Integer serialFilter = null;
        int pos = 0;

        while (pos + 27 <= ogg.length) {
            if (ogg[pos] != 'O'
                    || ogg[pos + 1] != 'g'
                    || ogg[pos + 2] != 'g'
                    || ogg[pos + 3] != 'S') {
                pos++;
                continue;
            }
            int segCount = ogg[pos + 26] & 0xFF;
            int headerLen = 27 + segCount;
            if (pos + headerLen > ogg.length) break;

            long dataLen = 0;
            for (int i = 0; i < segCount; i++) dataLen += ogg[pos + 27 + i] & 0xFF;
            if (pos + headerLen + dataLen > ogg.length) break;

            int serial = OggFormat.le32(ogg, pos + 14);
            if (serialFilter == null) serialFilter = serial;
            if (serial != serialFilter) {
                pos += (int) (headerLen + dataLen);
                continue;
            }

            int expectedCrc = OggFormat.le32(ogg, pos + 22);
            if (OggFormat.pageCrc(ogg, pos, (int) (headerLen + dataLen))
                    != (expectedCrc & 0xFFFFFFFFL)) {
                throw new IllegalArgumentException("Ogg page CRC mismatch at offset " + pos);
            }

            int flags = ogg[pos + 5] & 0xFF;
            long pageGranule = OggFormat.le64(ogg, pos + 6);
            if (pageGranule != -1L) {
                endGranule = pageGranule;
            }

            boolean continued = (flags & 1) != 0;
            if (!continued && partial.size() > 0) {
                partial.reset(); // 上一个逻辑包中断未完成（文件截断），丢弃残包
            }

            int dataOffset = pos + headerLen;
            int laceOffset = pos + 27;
            for (int s = 0; s < segCount; s++) {
                int lace = ogg[laceOffset + s] & 0xFF;
                partial.write(ogg, dataOffset, lace);
                dataOffset += lace;
                if (lace < 255) {
                    logicalPackets.add(partial.toByteArray());
                    partial.reset();
                }
            }
            pos += (int) (headerLen + dataLen);
        }

        if (logicalPackets.size() < 2) {
            throw new IllegalArgumentException("Ogg Opus stream missing OpusHead/OpusTags headers");
        }
        byte[] head = logicalPackets.get(0);
        if (head.length < 19
                || !"OpusHead".equals(new String(head, 0, 8, StandardCharsets.US_ASCII))) {
            throw new IllegalArgumentException("missing OpusHead packet");
        }
        int channels = head[9] & 0xFF;
        int preSkip = (head[10] & 0xFF) | ((head[11] & 0xFF) << 8);
        int inputRate = OggFormat.le32(head, 12);

        List<byte[]> audio = new ArrayList<>(logicalPackets.subList(2, logicalPackets.size()));
        return new OggOpusData(channels, preSkip, inputRate, List.copyOf(audio), endGranule);
    }

    /** 解析 .opus 文件并通过自研 C wrapper 解码为指定采样率的 PCM16。 */
    public static PcmAudio decodeToPcm(byte[] oggBytes, int outputSampleRate) {
        OggOpusData data = read(oggBytes);
        ByteArrayOutputStream pcm48 = new ByteArrayOutputStream();
        long totalFrames48 = 0;
        try (OpusDecoder decoder = new OpusDecoder(48000, data.channels())) {
            for (byte[] pkt : data.packets()) {
                byte[] pcm = decoder.decodePacket(pkt);
                pcm48.writeBytes(pcm);
                totalFrames48 += pcm.length / 2 / data.channels();
            }
        }
        byte[] all = pcm48.toByteArray();
        int totalSamples = all.length / 2;
        long preSkipFrames = data.preSkip();
        long playableFrames = totalFrames48 - Math.min(preSkipFrames, totalFrames48);
        if (data.endGranule48k() > 0 && data.endGranule48k() - preSkipFrames < playableFrames) {
            playableFrames = Math.max(0, data.endGranule48k() - preSkipFrames);
        }

        int startSample = (int) Math.min(preSkipFrames, totalFrames48) * data.channels();
        int lenSamples =
                (int)
                                Math.min(
                                        playableFrames,
                                        Math.max(0, totalSamples - startSample) / data.channels())
                        * data.channels();
        byte[] pcm48Trimmed =
                Arrays.copyOfRange(all, startSample * 2, (startSample + lenSamples) * 2);
        byte[] outPcm =
                outputSampleRate == 48000
                        ? pcm48Trimmed
                        : AudioResampler.resample(
                                pcm48Trimmed, 48000, outputSampleRate, data.channels());
        return new PcmAudio(outPcm, outputSampleRate, data.channels());
    }
}
