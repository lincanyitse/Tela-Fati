package io.github.lincanyitse.telafati.mqtt.codec;

import io.github.lincanyitse.telafati.mqtt.MqttTopics;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * MQTT 3.1.1 线报文编解码器（零第三方依赖）。 基于阻塞 {@link InputStream} 按精确帧长读取，天然处理 TCP 半包与粘包； 严格限定 MQTT 3.1.1（协议名
 * {@code MQTT}、协议级别 4），拒绝非 3.1.1 报文以避免与 MQTT 5 Properties 字段错位。
 */
public final class MqttPacketCodec {

    /** MQTT 3.1.1 协议名。 */
    public static final String PROTOCOL_NAME = "MQTT";

    /** MQTT 3.1.1 协议级别。 */
    public static final int PROTOCOL_LEVEL = 4;

    /** 默认最大报文大小（1 MiB）。 */
    public static final int DEFAULT_MAX_PACKET_SIZE = 1_048_576;

    /** SUBACK 返回码：订阅失败（MQTT 3.1.1 Table 3.1）。 */
    public static final int SUBACK_FAILURE = 0x80;

    private MqttPacketCodec() {}

    /**
     * 将报文编码为完整 MQTT 3.1.1 字节帧。
     *
     * @param packet 报文对象
     * @return 可直接写入 Socket 输出流的完整帧字节
     * @throws IllegalArgumentException 字段非法或超长时
     */
    public static byte[] encode(MqttPacket packet) {
        if (packet == null) throw new IllegalArgumentException("packet 不能为 null");
        int flags;
        ByteArrayOutputStream body;
        if (packet instanceof MqttPacket.Publish p) {
            byte[] rawPayload = p.rawPayload();
            body = new ByteArrayOutputStream(p.topic().length() * 2 + 4 + rawPayload.length);
        } else {
            body = new ByteArrayOutputStream(128);
        }

        if (packet instanceof MqttPacket.Connect c) {
            if (c.password() != null && c.username() == null) {
                throw new IllegalArgumentException("MQTT 3.1.1 规定携带 password 时必须同时携带 username");
            }
            if (c.will() != null && !MqttTopics.isValidPublishTopic(c.will().topic())) {
                throw new IllegalArgumentException("遗嘱 topic 非法: " + c.will().topic());
            }
            writeUtf8(body, PROTOCOL_NAME);
            body.write(PROTOCOL_LEVEL);
            int connectFlags = 0;
            if (c.username() != null) connectFlags |= 0x80;
            if (c.password() != null) connectFlags |= 0x40;
            if (c.will() != null) {
                connectFlags |=
                        0x04 | ((c.will().qos() & 0x03) << 3) | (c.will().retain() ? 0x20 : 0);
            }
            if (c.cleanSession()) connectFlags |= 0x02;
            body.write(connectFlags);
            writeU16(body, c.keepAlive());
            writeUtf8(body, c.clientId());
            if (c.will() != null) {
                writeUtf8(body, c.will().topic());
                writeBinary(body, c.will().payload());
            }
            if (c.username() != null) writeUtf8(body, c.username());
            if (c.password() != null) writeBinary(body, c.password());
            flags = MqttPacketType.CONNECT.fixedFlags();
        } else if (packet instanceof MqttPacket.ConnAck ack) {
            body.write(ack.sessionPresent() ? 1 : 0);
            body.write(ack.returnCode() & 0xFF);
            flags = MqttPacketType.CONNACK.fixedFlags();
        } else if (packet instanceof MqttPacket.Publish p) {
            if (!MqttTopics.isValidPublishTopic(p.topic())) {
                throw new IllegalArgumentException("PUBLISH topic 非法（不能为空或含通配符）: " + p.topic());
            }
            if (p.qos() == 0) {
                if (p.dup()) throw new IllegalArgumentException("QoS 0 PUBLISH 不允许设置 DUP=1");
                if (p.packetId() != 0)
                    throw new IllegalArgumentException("QoS 0 PUBLISH 不应携带非零 packetId");
            } else if (p.packetId() < 1 || p.packetId() > 0xFFFF) {
                throw new IllegalArgumentException("QoS>0 PUBLISH packetId 必须在 1..65535");
            }
            flags = (p.qos() << 1) | (p.dup() ? 0x08 : 0) | (p.retain() ? 0x01 : 0);
            writeUtf8(body, p.topic());
            if (p.qos() > 0) writeU16(body, p.packetId());
            byte[] payload = p.rawPayload();
            body.write(payload, 0, payload.length);
        } else if (packet instanceof MqttPacket.Ack a) {
            writeU16(body, a.packetId());
            flags = a.type().fixedFlags();
        } else if (packet instanceof MqttPacket.Subscribe s) {
            writeU16(body, s.packetId());
            for (MqttPacket.TopicFilter tf : s.subscriptions()) {
                if (tf.filter().isEmpty()) throw new IllegalArgumentException("订阅 filter 不能为空");
                writeUtf8(body, tf.filter());
                body.write(tf.qos());
            }
            flags = MqttPacketType.SUBSCRIBE.fixedFlags();
        } else if (packet instanceof MqttPacket.SubAck sa) {
            writeU16(body, sa.packetId());
            for (Integer code : sa.returnCodes()) {
                int c = code == null ? SUBACK_FAILURE : code;
                if (c != 0 && c != 1 && c != 2 && c != SUBACK_FAILURE) {
                    throw new IllegalArgumentException("非法 SUBACK 返回码: " + c);
                }
                body.write(c);
            }
            flags = MqttPacketType.SUBACK.fixedFlags();
        } else if (packet instanceof MqttPacket.Unsubscribe u) {
            writeU16(body, u.packetId());
            for (String t : u.topics()) writeUtf8(body, t);
            flags = MqttPacketType.UNSUBSCRIBE.fixedFlags();
        } else if (packet instanceof MqttPacket.UnsubAck ua) {
            writeU16(body, ua.packetId());
            flags = MqttPacketType.UNSUBACK.fixedFlags();
        } else if (packet instanceof MqttPacket.PingReq) {
            flags = MqttPacketType.PINGREQ.fixedFlags();
        } else if (packet instanceof MqttPacket.PingResp) {
            flags = MqttPacketType.PINGRESP.fixedFlags();
        } else if (packet instanceof MqttPacket.Disconnect) {
            flags = MqttPacketType.DISCONNECT.fixedFlags();
        } else {
            throw new IllegalArgumentException("不支持的报文类型: " + packet.getClass().getName());
        }

        byte[] bodyBytes = body.toByteArray();
        ByteArrayOutputStream head = new ByteArrayOutputStream(5);
        head.write((typeOf(packet).code() << 4) | (flags & 0x0F));
        writeRemainingLength(head, bodyBytes.length);
        byte[] headBytes = head.toByteArray();
        byte[] frame = new byte[headBytes.length + bodyBytes.length];
        System.arraycopy(headBytes, 0, frame, 0, headBytes.length);
        System.arraycopy(bodyBytes, 0, frame, headBytes.length, bodyBytes.length);
        return frame;
    }

    /**
     * 从输入流读取并解析下一个完整 MQTT 3.1.1 报文。
     *
     * @param in 输入流
     * @param maxPacketSize 允许的最大剩余长度（字节），超限抛 {@link MqttProtocolException}
     * @return 解析出的报文；流在帧边界干净 EOF 时返回 {@code null}
     * @throws IOException 读取过程 IO 异常或帧中途 EOF（{@link EOFException}）
     * @throws MqttProtocolException 报文格式非法或协议版本不受支持
     */
    public static MqttPacket decode(InputStream in, int maxPacketSize) throws IOException {
        int firstByte = in.read();
        if (firstByte < 0) return null;

        int remainingLength = readRemainingLength(in);
        if (maxPacketSize > 0 && remainingLength > maxPacketSize) {
            throw new MqttProtocolException(
                    "MQTT 报文剩余长度 " + remainingLength + " 超过上限 " + maxPacketSize);
        }
        byte[] body = readFully(in, remainingLength);

        int typeCode = (firstByte >>> 4) & 0x0F;
        int flags = firstByte & 0x0F;
        MqttPacketType type = MqttPacketType.fromCode(typeCode);
        validateFixedFlags(type, flags, body);

        Cursor cur = new Cursor(body);
        return switch (type) {
            case CONNECT -> decodeConnect(cur);
            case CONNACK -> decodeConnAck(cur);
            case PUBLISH -> {
                int qos = (flags >>> 1) & 0x03;
                String topic = cur.utf8();
                if (!MqttTopics.isValidPublishTopic(topic)) {
                    throw new MqttProtocolException("PUBLISH topic 非法: " + topic);
                }
                int packetId = qos > 0 ? cur.u16() : 0;
                if (qos > 0 && packetId == 0) {
                    throw new MqttProtocolException("QoS>0 PUBLISH packetId 不能为 0");
                }
                byte[] payload = cur.restBytes();
                yield new MqttPacket.Publish(
                        topic, payload, qos, packetId, (flags & 0x08) != 0, (flags & 0x01) != 0);
            }
            case PUBACK, PUBREC, PUBREL, PUBCOMP -> {
                int pid = cur.u16NonZero("packetId");
                cur.requireEnd();
                yield new MqttPacket.Ack(type, pid);
            }
            case SUBSCRIBE -> {
                int pid = cur.u16NonZero("SUBSCRIBE packetId");
                List<MqttPacket.TopicFilter> subs = new ArrayList<>();
                while (cur.remaining() > 0) {
                    String filter = cur.utf8();
                    if (filter.isEmpty()) throw new MqttProtocolException("订阅 filter 不能为空");
                    int qos = cur.u8();
                    if (qos > 2) throw new MqttProtocolException("订阅请求 QoS 超过 2: " + qos);
                    subs.add(new MqttPacket.TopicFilter(filter, qos));
                }
                if (subs.isEmpty()) throw new MqttProtocolException("SUBSCRIBE 负载不能为空");
                yield new MqttPacket.Subscribe(pid, subs);
            }
            case SUBACK -> {
                int pid = cur.u16NonZero("SUBACK packetId");
                List<Integer> codes = new ArrayList<>();
                while (cur.remaining() > 0) {
                    int c = cur.u8();
                    if (c != 0 && c != 1 && c != 2 && c != SUBACK_FAILURE) {
                        throw new MqttProtocolException("非法 SUBACK 返回码: " + c);
                    }
                    codes.add(c);
                }
                if (codes.isEmpty()) throw new MqttProtocolException("SUBACK 返回码列表不能为空");
                yield new MqttPacket.SubAck(pid, codes);
            }
            case UNSUBSCRIBE -> {
                int pid = cur.u16NonZero("UNSUBSCRIBE packetId");
                List<String> topics = new ArrayList<>();
                while (cur.remaining() > 0) {
                    String t = cur.utf8();
                    if (t.isEmpty()) throw new MqttProtocolException("UNSUBSCRIBE 主题不能为空");
                    topics.add(t);
                }
                if (topics.isEmpty()) throw new MqttProtocolException("UNSUBSCRIBE 负载不能为空");
                yield new MqttPacket.Unsubscribe(pid, topics);
            }
            case UNSUBACK -> {
                int pid = cur.u16NonZero("UNSUBACK packetId");
                cur.requireEnd();
                yield new MqttPacket.UnsubAck(pid);
            }
            case PINGREQ -> {
                cur.requireEnd();
                yield new MqttPacket.PingReq();
            }
            case PINGRESP -> {
                cur.requireEnd();
                yield new MqttPacket.PingResp();
            }
            case DISCONNECT -> {
                cur.requireEnd();
                yield new MqttPacket.Disconnect();
            }
        };
    }

    private static void validateFixedFlags(MqttPacketType type, int flags, byte[] body) {
        if (type == MqttPacketType.PUBLISH) {
            int qos = (flags >>> 1) & 0x03;
            if (qos == 3) throw new MqttProtocolException("PUBLISH 固定头 QoS 位不能为 3");
            if (qos == 0 && (flags & 0x08) != 0) {
                throw new MqttProtocolException("QoS 0 PUBLISH 不允许 DUP=1");
            }
            if (body.length < 2) throw new MqttProtocolException("PUBLISH 剩余字节不足 2 字节主题长度");
            return;
        }
        if (flags != type.fixedFlags()) {
            throw new MqttProtocolException(
                    type + " 固定头低 4 位 flags 应为 " + type.fixedFlags() + "，实际为 " + flags);
        }
    }

    private static MqttPacket decodeConnect(Cursor cur) {
        String protoName = cur.utf8();
        int level = cur.u8();
        if (!PROTOCOL_NAME.equals(protoName) || level != PROTOCOL_LEVEL) {
            throw new UnsupportedMqttVersionException(protoName, level);
        }
        int connectFlags = cur.u8();
        if ((connectFlags & 0x01) != 0) {
            throw new MqttProtocolException("CONNECT Connect Flags 保留位 bit0 必须为 0");
        }
        boolean hasUsername = (connectFlags & 0x80) != 0;
        boolean hasPassword = (connectFlags & 0x40) != 0;
        boolean willRetain = (connectFlags & 0x20) != 0;
        int willQos = (connectFlags >>> 3) & 0x03;
        boolean willFlag = (connectFlags & 0x04) != 0;
        boolean cleanSession = (connectFlags & 0x02) != 0;
        if (!willFlag && (willQos != 0 || willRetain)) {
            throw new MqttProtocolException("willFlag=0 时 Will QoS 与 Will Retain 必须为 0");
        }
        if (willQos > 2) throw new MqttProtocolException("遗嘱 QoS 不能为 3");
        if (!hasUsername && hasPassword) {
            throw new MqttProtocolException("passwordFlag=1 而 usernameFlag=0 违反 MQTT-3.1.2-22");
        }
        int keepAlive = cur.u16();
        String clientId = cur.utf8();
        MqttPacket.Will will = null;
        if (willFlag) {
            String willTopic = cur.utf8();
            byte[] willPayload = cur.binary();
            if (!MqttTopics.isValidPublishTopic(willTopic)) {
                throw new MqttProtocolException("遗嘱 topic 非法: " + willTopic);
            }
            will = new MqttPacket.Will(willTopic, willPayload, willQos, willRetain);
        }
        String username = hasUsername ? cur.utf8() : null;
        byte[] password = hasPassword ? cur.binary() : null;
        cur.requireEnd();
        return new MqttPacket.Connect(clientId, username, password, cleanSession, keepAlive, will);
    }

    private static MqttPacket decodeConnAck(Cursor cur) {
        int ackFlags = cur.u8();
        if ((ackFlags & 0xFE) != 0) throw new MqttProtocolException("CONNACK 连接确认标志位非法");
        int code = cur.u8();
        if (code > 5) throw new MqttProtocolException("CONNACK 保留返回码非法: " + code);
        cur.requireEnd();
        return new MqttPacket.ConnAck((ackFlags & 0x01) != 0, code);
    }

    private static MqttPacketType typeOf(MqttPacket packet) {
        if (packet instanceof MqttPacket.Connect) return MqttPacketType.CONNECT;
        if (packet instanceof MqttPacket.ConnAck) return MqttPacketType.CONNACK;
        if (packet instanceof MqttPacket.Publish) return MqttPacketType.PUBLISH;
        if (packet instanceof MqttPacket.Ack a) return a.type();
        if (packet instanceof MqttPacket.Subscribe) return MqttPacketType.SUBSCRIBE;
        if (packet instanceof MqttPacket.SubAck) return MqttPacketType.SUBACK;
        if (packet instanceof MqttPacket.Unsubscribe) return MqttPacketType.UNSUBSCRIBE;
        if (packet instanceof MqttPacket.UnsubAck) return MqttPacketType.UNSUBACK;
        if (packet instanceof MqttPacket.PingReq) return MqttPacketType.PINGREQ;
        if (packet instanceof MqttPacket.PingResp) return MqttPacketType.PINGRESP;
        return MqttPacketType.DISCONNECT;
    }

    private static void writeU16(ByteArrayOutputStream out, int value) {
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void writeUtf8(ByteArrayOutputStream out, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (value.indexOf('\0') >= 0)
            throw new IllegalArgumentException("MQTT UTF-8 字符串不允许包含 U+0000");
        if (bytes.length > 0xFFFF) throw new IllegalArgumentException("MQTT UTF-8 字段超过 65535 字节");
        writeU16(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static void writeBinary(ByteArrayOutputStream out, byte[] bytes) {
        if (bytes.length > 0xFFFF) throw new IllegalArgumentException("MQTT 二进制字段超过 65535 字节");
        writeU16(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static void writeRemainingLength(ByteArrayOutputStream out, int length) {
        if (length < 0 || length > 268_435_455) {
            throw new IllegalArgumentException("MQTT Remaining Length 超出合法范围: " + length);
        }
        int value = length;
        do {
            int digit = value % 128;
            value /= 128;
            if (value > 0) digit |= 0x80;
            out.write(digit);
        } while (value > 0);
    }

    private static int readRemainingLength(InputStream in) throws IOException {
        int multiplier = 1;
        int value = 0;
        int count = 0;
        int digit;
        do {
            if (count >= 4) throw new MqttProtocolException("Remaining Length 编码超过 4 字节");
            int b = in.read();
            if (b < 0) throw new EOFException("读取 Remaining Length 时连接提前关闭");
            digit = b & 0xFF;
            value += (digit & 0x7F) * multiplier;
            multiplier *= 128;
            count++;
        } while ((digit & 0x80) != 0);
        return value;
    }

    private static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        int offset = 0;
        while (offset < length) {
            int n = in.read(buf, offset, length - offset);
            if (n < 0) throw new EOFException("读取报文体时连接提前关闭（还差 " + (length - offset) + " 字节）");
            offset += n;
        }
        return buf;
    }

    private static final class Cursor {
        private final byte[] buf;
        private int pos;

        Cursor(byte[] buf) {
            this.buf = buf;
        }

        int remaining() {
            return buf.length - pos;
        }

        void requireEnd() {
            if (remaining() != 0) {
                throw new MqttProtocolException("报文尾部存在 " + remaining() + " 个多余字节");
            }
        }

        int u8() {
            requireAvailable(1);
            return buf[pos++] & 0xFF;
        }

        int u16() {
            requireAvailable(2);
            int v = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
            pos += 2;
            return v;
        }

        int u16NonZero(String label) {
            int v = u16();
            if (v == 0) throw new MqttProtocolException(label + " 不能为 0");
            return v;
        }

        byte[] binary() {
            int len = u16();
            return slice(len);
        }

        byte[] restBytes() {
            return slice(remaining());
        }

        String utf8() {
            byte[] bytes = binary();
            try {
                String s =
                        StandardCharsets.UTF_8
                                .newDecoder()
                                .onMalformedInput(CodingErrorAction.REPORT)
                                .onUnmappableCharacter(CodingErrorAction.REPORT)
                                .decode(ByteBuffer.wrap(bytes))
                                .toString();
                if (s.indexOf('\0') >= 0) {
                    throw new MqttProtocolException("UTF-8 字符串包含禁止的 U+0000 字符");
                }
                return s;
            } catch (CharacterCodingException e) {
                throw new MqttProtocolException("非法 UTF-8 编码字符串", e);
            }
        }

        private byte[] slice(int len) {
            requireAvailable(len);
            byte[] out = new byte[len];
            System.arraycopy(buf, pos, out, 0, len);
            pos += len;
            return out;
        }

        private void requireAvailable(int n) {
            if (n < 0 || remaining() < n) {
                throw new MqttProtocolException("报文剩余字节不足（需要 " + n + "，剩余 " + remaining() + "）");
            }
        }
    }
}
