package io.github.lincanyitse.telafati.starter.xiaozhi;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * xiaozhi MQTT+UDP 音频 UDP 包编解码与 AES-128-CTR 加解密（纯函数工具，依据官方 {@code mqtt_protocol.cc} 与官方网关 {@code
 * app.js}）。
 *
 * <p>包格式：16 字节明文头（兼作本包 IV）{@code
 * |type(1)|flags(1)|payload_len(2,BE)|ssrc(4,BE)|timestamp(4,BE)|sequence(4,BE)|} 紧跟密文 {@code
 * AES/CTR/NoPadding(payload, key16, iv=header16)}，每个数据包都以本包包头作为独立 IV 初始化密码器。
 */
public final class XiaozhiUdpCodec {

    /** 固定头长度（字节）。 */
    public static final int HEADER_SIZE = 16;

    /** 音频包类型标记。 */
    public static final int TYPE_AUDIO = 0x01;

    /** 官方加密算法标识字符串。 */
    public static final String ENCRYPTION_AES_128_CTR = "aes-128-ctr";

    private static final String CIPHER_TRANSFORMATION = "AES/CTR/NoPadding";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    private XiaozhiUdpCodec() {}

    /**
     * 已解析并校验长度的 UDP 音频包头。
     *
     * @param ssrc 会话流标识（取自包头 bytes 4..7 大端，初始值由服务端 nonce 下发）
     * @param timestamp 毫秒媒体时间戳（原始 32 位位模式）
     * @param sequence 包序列号（原始 32 位位模式，比较时请用无符号语义）
     */
    public record Header(int ssrc, int timestamp, int sequence) {}

    /**
     * @return 新生成的 16 字节随机 AES-128 密钥
     */
    public static byte[] newKey() {
        byte[] key = new byte[16];
        RANDOM.nextBytes(key);
        return key;
    }

    /**
     * 按官方 {@code generateUdpHeader(0,0,0)} 结构生成 16 字节 nonce（首字节 0x01，bytes 4..7 携带会话 ssrc）。
     *
     * @param ssrc 会话流标识
     * @return 16 字节 nonce
     */
    public static byte[] newNonce(int ssrc) {
        byte[] nonce = new byte[HEADER_SIZE];
        ByteBuffer.wrap(nonce).put(0, (byte) TYPE_AUDIO).putInt(4, ssrc);
        return nonce;
    }

    /**
     * 解析并校验 UDP 数据报头部与长度一致性。
     *
     * @param datagram 数据报字节数组
     * @param length 有效数据报长度
     * @return 音频包返回头信息；非音频类型（含 0x02/0x03 探活包）、过短或长度字段与数据报长度不符返回 {@code null}
     */
    public static Header parseHeader(byte[] datagram, int length) {
        if (datagram == null || length < HEADER_SIZE || datagram.length < HEADER_SIZE) return null;
        if ((datagram[0] & 0xFF) != TYPE_AUDIO) return null;
        ByteBuffer b = ByteBuffer.wrap(datagram, 0, HEADER_SIZE);
        b.get(); // type 已校验
        b.get(); // flags 忽略
        int payloadLen = Short.toUnsignedInt(b.getShort());
        if (HEADER_SIZE + (long) payloadLen != length) return null;
        int ssrc = b.getInt();
        int timestamp = b.getInt();
        int sequence = b.getInt();
        return new Header(ssrc, timestamp, sequence);
    }

    /**
     * 用会话 key 与数据报前 16 字节头作为 IV 解密密文 payload。
     *
     * @param key16 16 字节 AES-128 密钥
     * @param datagram 完整 UDP 数据报（已通过 {@link #parseHeader} 校验）
     * @param length 数据报有效长度
     * @return 解密后的明文字节（Opus 包）
     */
    public static byte[] decrypt(byte[] key16, byte[] datagram, int length) {
        if (key16 == null || key16.length != 16)
            throw new IllegalArgumentException("AES-128 key 必须为 16 字节");
        if (datagram == null || length < HEADER_SIZE || length > datagram.length) {
            throw new IllegalArgumentException("UDP 数据报长度非法: " + length);
        }
        byte[] iv = Arrays.copyOf(datagram, HEADER_SIZE);
        return applyCipher(
                cipher(Cipher.DECRYPT_MODE, key16, iv),
                datagram,
                HEADER_SIZE,
                length - HEADER_SIZE);
    }

    /**
     * 组包并加密一帧 UDP 音频（16 字节头 + 密文）。
     *
     * @param key16 16 字节 AES-128 密钥
     * @param payload 明文 Opus 包
     * @param ssrc 会话流标识
     * @param timestamp 毫秒时间戳
     * @param sequence 包序列号
     * @return 完整 UDP 数据报字节
     */
    public static byte[] encryptPacket(
            byte[] key16, byte[] payload, int ssrc, int timestamp, int sequence) {
        if (key16 == null || key16.length != 16)
            throw new IllegalArgumentException("AES-128 key 必须为 16 字节");
        byte[] data = payload == null ? new byte[0] : payload;
        if (data.length > 0xFFFF) throw new IllegalArgumentException("UDP 音频负载超过 uint16 上限");
        byte[] out = new byte[HEADER_SIZE + data.length];
        ByteBuffer.wrap(out)
                .put(0, (byte) TYPE_AUDIO)
                .put(1, (byte) 0)
                .putShort(2, (short) data.length)
                .putInt(4, ssrc)
                .putInt(8, timestamp)
                .putInt(12, sequence);
        byte[] headerIv = Arrays.copyOf(out, HEADER_SIZE);
        Cipher c = cipher(Cipher.ENCRYPT_MODE, key16, headerIv);
        try {
            int written = c.doFinal(data, 0, data.length, out, HEADER_SIZE);
            return written == data.length ? out : Arrays.copyOf(out, HEADER_SIZE + written);
        } catch (Exception e) {
            throw new IllegalStateException("AES-CTR 加密失败: " + e.getMessage(), e);
        }
    }

    /**
     * 字节数组转小写 hex 字符串。
     *
     * @param bytes 字节
     * @return hex 字符串
     */
    public static String toHex(byte[] bytes) {
        return HEX.formatHex(bytes);
    }

    /**
     * hex 字符串转字节数组（key/nonce 为 32 个 hex 字符即 16 字节，亦可解码任意偶数长度 hex）。
     *
     * @param hex hex 文本
     * @return 解码字节
     */
    public static byte[] fromHex(String hex) {
        if (hex == null) throw new IllegalArgumentException("hex 不能为 null");
        return HEX.parseHex(hex);
    }

    private static byte[] applyCipher(Cipher c, byte[] input, int offset, int len) {
        try {
            return c.doFinal(input, offset, len);
        } catch (Exception e) {
            throw new IllegalStateException("AES-CTR 加解密失败: " + e.getMessage(), e);
        }
    }

    private static Cipher cipher(int mode, byte[] key16, byte[] iv16) {
        try {
            Cipher c = Cipher.getInstance(CIPHER_TRANSFORMATION);
            c.init(mode, new SecretKeySpec(key16, "AES"), new IvParameterSpec(iv16));
            return c;
        } catch (Exception e) {
            throw new IllegalStateException("AES-CTR 密码器初始化失败: " + e.getMessage(), e);
        }
    }
}
