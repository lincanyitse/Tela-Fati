package io.github.lincanyitse.telafati.starter.xiaozhi;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * xiaozhi-esp32 WebSocket 二进制帧 v1/v2/v3 编解码（纯函数，按官方 BinaryProtocol2 / BinaryProtocol3 布局）。
 *
 * <ul>
 *   <li>v1：裸 Opus 包，无额外头部。
 *   <li>v2（16 字节大端头）：{@code version:u16 | type:u16 | reserved:u32 | timestamp:u32 |
 *       payload_size:u32 | payload}。 解码时不死磕头部 {@code version} 字段必须等于 2（兼容官方 MQTT 网关桥接帧前 8 字节全 0
 *       的实现）。
 *   <li>v3（4 字节头）：{@code type:u8 | reserved:u8 | payload_size:u16(BE) | payload}。
 * </ul>
 *
 * 畸形短帧、长度越界或未知 type 的 {@link #decode} 一律返回 {@code null}，由调用方宽容忽略而不抛异常断连。
 */
public final class XiaozhiBinaryCodec {

    /** v2 固定头长度（字节）。 */
    public static final int V2_HEADER_BYTES = 16;

    /** v3 固定头长度（字节）。 */
    public static final int V3_HEADER_BYTES = 4;

    /** 二进制负载类型：Opus 音频。 */
    public static final int TYPE_OPUS = 0;

    /** 二进制负载类型：JSON 文本（UTF-8）。 */
    public static final int TYPE_JSON = 1;

    private XiaozhiBinaryCodec() {}

    /**
     * 解码结果帧（拷贝防御后的精确负载）。
     *
     * @param type 负载类型（0=Opus 音频，1=JSON 文本）
     * @param timestamp 时间戳（毫秒，v1/v3 恒为 0）
     * @param payload 负载字节（Opus 包或 UTF-8 JSON）
     */
    public record Frame(int type, int timestamp, byte[] payload) {
        public Frame {
            payload = payload == null ? new byte[0] : payload.clone();
        }

        @Override
        public byte[] payload() {
            return payload.clone();
        }
    }

    /**
     * 按指定二进制版本把一帧 Opus 音频封装为可发送的二进制帧字节。
     *
     * @param version 二进制版本（1/2/3）
     * @param opus Opus 包字节
     * @param timestampMs 媒体时间戳（毫秒；仅 v2 写入头部）
     * @return 封装后的帧字节（v1 原样返回入参数组）
     */
    public static byte[] encodeAudio(int version, byte[] opus, int timestampMs) {
        byte[] data = opus == null ? new byte[0] : opus;
        return switch (version) {
            case 1 -> opus;
            case 2 -> {
                ByteBuffer buf = ByteBuffer.allocate(V2_HEADER_BYTES + data.length);
                buf.putShort((short) 2);
                buf.putShort((short) TYPE_OPUS);
                buf.putInt(0);
                buf.putInt(timestampMs);
                buf.putInt(data.length);
                buf.put(data);
                yield buf.array();
            }
            case 3 -> {
                if (data.length > 0xFFFF) {
                    throw new IllegalArgumentException("v3 二进制帧负载超过 uint16 上限: " + data.length);
                }
                ByteBuffer buf = ByteBuffer.allocate(V3_HEADER_BYTES + data.length);
                buf.put((byte) TYPE_OPUS);
                buf.put((byte) 0);
                buf.putShort((short) data.length);
                buf.put(data);
                yield buf.array();
            }
            default -> throw new IllegalArgumentException("不支持的 xiaozhi 二进制版本: " + version);
        };
    }

    /**
     * 按指定版本解析上行二进制帧。
     *
     * @param version 当前会话二进制版本（1/2/3）
     * @param frame 收到的完整 WebSocket 二进制帧字节
     * @return 解析出的帧；空帧、过短、长度不符或未知 type 返回 {@code null}（宽容忽略）
     */
    public static Frame decode(int version, byte[] frame) {
        if (frame == null) return null;
        return switch (version) {
            case 1 -> frame.length == 0 ? null : new Frame(TYPE_OPUS, 0, frame);
            case 2 -> decodeV2(frame);
            case 3 -> decodeV3(frame);
            default -> null;
        };
    }

    private static Frame decodeV2(byte[] frame) {
        if (frame.length < V2_HEADER_BYTES) return null;
        ByteBuffer buf = ByteBuffer.wrap(frame);
        buf.getShort(); // 跳过头部 version 字段（兼容官方网关写 0 的桥接帧）
        int type = Short.toUnsignedInt(buf.getShort());
        if (type != TYPE_OPUS && type != TYPE_JSON) return null;
        buf.getInt(); // reserved
        int timestamp = buf.getInt();
        long payloadSize = Integer.toUnsignedLong(buf.getInt());
        if (payloadSize <= 0 || V2_HEADER_BYTES + payloadSize > frame.length) return null;
        byte[] payload =
                Arrays.copyOfRange(frame, V2_HEADER_BYTES, (int) (V2_HEADER_BYTES + payloadSize));
        return new Frame(type, timestamp, payload);
    }

    private static Frame decodeV3(byte[] frame) {
        if (frame.length < V3_HEADER_BYTES) return null;
        int type = frame[0] & 0xFF;
        if (type != TYPE_OPUS && type != TYPE_JSON) return null;
        ByteBuffer buf = ByteBuffer.wrap(frame);
        int payloadSize = Short.toUnsignedInt(buf.getShort(2));
        if (payloadSize <= 0 || V3_HEADER_BYTES + (long) payloadSize > frame.length) return null;
        byte[] payload = Arrays.copyOfRange(frame, V3_HEADER_BYTES, V3_HEADER_BYTES + payloadSize);
        return new Frame(type, 0, payload);
    }
}
