package io.github.lincanyitse.telafati.local;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Sec-MS-GEC v2 令牌生成，逐位移植自 edge-tts（Python 端 rany2/edge-tts）的 drm.py， 用于访问 Microsoft Edge 朗读 TTS
 * 服务。纯整数运算，与参考实现输出完全一致。
 */
final class EdgeTtsToken {

    static final String TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4";

    private static final long WIN_EPOCH = 11644473600L;
    private static final long MASK = 0xFFFFFFFFL;

    private static final long[] SHA256_INITIAL = {
        0x6A09E667L, 0xBB67AE85L, 0x3C6EF372L, 0xA54FF53AL,
        0x510E527FL, 0x9B05688CL, 0x1F83D9ABL, 0x5BE0CD19L
    };
    private static final long[] SHA256_STATE = {
        0xFD9FBEA2L, 0x91243CE7L, 0xBE499094L, 0xCD2E1E0AL,
        0x6C006F49L, 0x04BD35ABL, 0xFEB0A7E4L, 0x03EFFBD2L
    };
    private static final long[] SHA256_SCHEDULE = {
        0xEB24BF9EL, 0x1558691FL, 0xA0C09EE2L, 0x0CFA32BAL,
        0xA622EE8CL, 0xD1DD9491L, 0xC0DD25A0L, 0xF9E70AB6L,
        0xF0C31573L, 0x7058CE4EL, 0x7188E606L, 0x00E5AB33L,
        0xD258B060L, 0x72766564L
    };
    private static final long SHA256_ADJUSTMENT = 0xC9DC06A7L;
    private static final long SIGMA0_ADJUSTMENT = 0x059C0B80L;
    private static final long SIGMA1_ADJUSTMENT = 0x000B92C0L;

    private static final long[] K = {
        0x428A2F98L, 0x71374491L, 0xB5C0FBCFL, 0xE9B5DBA5L,
        0x3956C25BL, 0x59F111F1L, 0x923F82A4L, 0xAB1C5ED5L,
        0xD807AA98L, 0x12835B01L, 0x243185BEL, 0x550C7DC3L,
        0x72BE5D74L, 0x80DEB1FEL, 0x9BDC06A7L, 0xC19BF174L,
        0xE49B69C1L, 0xEFBE4786L, 0x0FC19DC6L, 0x240CA1CCL,
        0x2DE92C6FL, 0x4A7484AAL, 0x5CB0A9DCL, 0x76F988DAL,
        0x983E5152L, 0xA831C66DL, 0xB00327C8L, 0xBF597FC7L,
        0xC6E00BF3L, 0xD5A79147L, 0x06CA6351L, 0x14292967L,
        0x27B70A85L, 0x2E1B2138L, 0x4D2C6DFCL, 0x53380D13L,
        0x650A7354L, 0x766A0ABBL, 0x81C2C92EL, 0x92722C85L,
        0xA2BFE8A1L, 0xA81A664BL, 0xC24B8B70L, 0xC76C51A3L,
        0xD192E819L, 0xD6990624L, 0xF40E3585L, 0x106AA070L,
        0x19A4C116L, 0x1E376C08L, 0x2748774CL, 0x34B0BCB5L,
        0x391C0CB3L, 0x4ED8AA4AL, 0x5B9CCA4FL, 0x682E6FF3L,
        0x748F82EEL, 0x78A5636FL, 0x84C87814L, 0x8CC70208L,
        0x90BEFFFAL, 0xA4506CEBL, 0xBEF9A3F7L, 0xC67178F2L
    };

    private static final long[][] CS64_COEFFICIENTS = {
        {0xE82E91B1L, 0xB32700D0L}, {0x44DE24C6L, 0x88DFF51DL},
        {0x3BEB65BCL, 0x29514038L}, {0xC89C5933L, 0xB328CBDFL},
        {0x8D1EC211L, 0xD405B4D5L}, {0x314EF5D5L, 0x26E55F3CL},
        {0xE92491B1L, 0x607801C6L}, {0xF0A5B9D5L, 0x82B2C1FBL},
        {0x06064CF3L, 0xFA51A3DAL}, {0xDA79FA60L, 0x207CC464L},
        {0xBED20560L, 0x3C3C74F3L}, {0x89F9C9F8L, 0xD2D14B61L},
        {0x35FA38C6L, 0xBB04A2C1L}, {0xCB49E3C6L, 0xC5626167L}
    };
    private static final long CS64_FACTOR = 0x82893933L;
    private static final long CS64_ADJUSTMENT0 = 0xF2F90B1AL;
    private static final long CS64_ADJUSTMENT1 = 0x0B1A0000L;

    private EdgeTtsToken() {}

    static String generateSecMsGec() {
        return generateSecMsGec(System.currentTimeMillis() / 1000.0);
    }

    /** 与 Python 端 generate_sec_ms_gec_v2(unix_timestamp) 对齐;包级可见供交叉校验。 */
    static String generateSecMsGec(double unixTimestamp) {
        // 与 Python 一致：先以秒做 5 分钟窗口取整，再换算 100ns 单位；
        // 大数经过 double，字符串化时按 float64 精度舍入
        double ticks = unixTimestamp;
        ticks += WIN_EPOCH;
        ticks -= ticks % 300;
        ticks *= 1e7;
        String strToHash = String.format(Locale.ROOT, "%.0f", ticks) + TRUSTED_CLIENT_TOKEN;
        byte[] data = strToHash.getBytes(StandardCharsets.US_ASCII);

        byte[] digest = sha256Digest(data);
        long[] cs64 = cs64Digest(data, digest);
        StringBuilder token = new StringBuilder(81);
        appendLeHex(token, cs64[0]);
        appendLeHex(token, cs64[1]);
        token.append('-');
        for (byte b : digest) {
            token.append(String.format(Locale.ROOT, "%02X", b & 0xFF));
        }
        return token.toString();
    }

    /** {@code struct.pack("<I", w).hex()} 等价：小端字节序大写十六进制。 */
    private static void appendLeHex(StringBuilder sb, long word) {
        for (int i = 0; i < 4; i++) {
            sb.append(String.format(Locale.ROOT, "%02X", (word >>> (8 * i)) & 0xFF));
        }
    }

    private static long rol16(long value) {
        value &= MASK;
        return ((value << 16) | (value >>> 16)) & MASK;
    }

    private static long[] wordsLe4Even(byte[] data) {
        int paddedLength = (data.length + 3) / 4 * 4;
        int wordCount = paddedLength / 4;
        if (wordCount % 2 == 1) {
            wordCount++;
        }
        long[] words = new long[wordCount];
        for (int i = 0; i < wordCount; i++) {
            long word = 0;
            for (int b = 0; b < 4; b++) {
                int index = i * 4 + b;
                long value = index < data.length ? (data[index] & 0xFFL) : 0;
                word |= value << (8 * b);
            }
            words[i] = word;
        }
        return words;
    }

    private static long sigma0(long value) {
        return ((value >>> 7) ^ (value << 25) ^ (value >>> 18) ^ (value << 14) ^ (value >>> 3))
                & MASK;
    }

    private static long sigma1(long value) {
        return ((value >>> 17) ^ (value << 15) ^ (value >>> 19) ^ (value << 13) ^ (value >>> 10))
                & MASK;
    }

    /** SHA-256 压缩轮；firstRound 之前跳过；仅从预计算状态恢复时（firstRound==14） 第 14 轮用调整常量替换 K[14]，常规轮询用 K[14]。 */
    private static long[] sha256Rounds(long[] state, long[] words, int firstRound) {
        long a = state[0], b = state[1], c = state[2], d = state[3];
        long e = state[4], f = state[5], g = state[6], h = state[7];
        for (int i = firstRound; i < 64; i++) {
            long k = (firstRound == 14 && i == 14) ? SHA256_ADJUSTMENT : K[i];
            long rotE = e * 0x100000001L;
            long rotA = a * 0x100000001L;
            long t1 =
                    h
                            + ((rotE >>> 6) ^ (rotE >>> 11) ^ (rotE >>> 25))
                            + (g ^ (e & (f ^ g)))
                            + k
                            + words[i];
            long t2 = ((rotA >>> 2) ^ (rotA >>> 13) ^ (rotA >>> 22)) + ((a & b) | (c & (a | b)));
            h = g;
            g = f;
            f = e;
            e = (d + t1) & MASK;
            d = c;
            c = b;
            b = a;
            a = (t1 + t2) & MASK;
        }
        return new long[] {a, b, c, d, e, f, g, h};
    }

    private static void expandSchedule(long[] words, int firstWord) {
        for (int i = firstWord; i < 64; i++) {
            long x = words[i - 2];
            long y = words[i - 15];
            long s1 = (x >>> 17) ^ (x << 15) ^ (x >>> 19) ^ (x << 13) ^ (x >>> 10);
            long s0 = (y >>> 7) ^ (y << 25) ^ (y >>> 18) ^ (y << 14) ^ (y >>> 3);
            words[i] = (s1 + words[i - 7] + s0 + words[i - 16]) & MASK;
        }
    }

    private static long be24(byte[] data, int offset) {
        return ((data[offset] & 0xFFL) << 16)
                | ((data[offset + 1] & 0xFFL) << 8)
                | (data[offset + 2] & 0xFFL);
    }

    private static long be32(byte[] data, int offset) {
        return ((data[offset] & 0xFFL) << 24)
                | ((data[offset + 1] & 0xFFL) << 16)
                | ((data[offset + 2] & 0xFFL) << 8)
                | (data[offset + 3] & 0xFFL);
    }

    private static long le32(byte[] data, int offset) {
        return (data[offset] & 0xFFL)
                | ((data[offset + 1] & 0xFFL) << 8)
                | ((data[offset + 2] & 0xFFL) << 16)
                | ((data[offset + 3] & 0xFFL) << 24);
    }

    private static long[] sha256Init(byte[] first7) {
        long[] words = new long[64];
        words[14] = be24(first7, 0);
        words[15] = be32(first7, 3);
        for (int index = 16; index <= 29; index++) {
            long value = SHA256_SCHEDULE[index - 16];
            if (index - 2 >= 14) {
                value +=
                        (index == 16)
                                ? (sigma1(words[index - 2]) ^ SIGMA1_ADJUSTMENT)
                                : sigma1(words[index - 2]);
            }
            if (index - 7 >= 14) {
                value += words[index - 7];
            }
            if (index - 15 >= 14) {
                value +=
                        (index == 29)
                                ? (sigma0(words[index - 15]) ^ SIGMA0_ADJUSTMENT)
                                : sigma0(words[index - 15]);
            }
            words[index] = value & MASK;
        }
        words[30] =
                (sigma1(words[28])
                                + words[23]
                                + sigma0(words[15])
                                + words[14]
                                + SHA256_ADJUSTMENT
                                - K[14])
                        & MASK;
        expandSchedule(words, 31);

        long[] working = sha256Rounds(SHA256_STATE, words, 14);
        long[] out = new long[8];
        for (int i = 0; i < 8; i++) {
            out[i] = (SHA256_INITIAL[i] + working[i]) & MASK;
        }
        return out;
    }

    private static byte[] sha256Digest(byte[] data) {
        int length = 57 + data.length;
        ByteArrayOutputStream padded = new ByteArrayOutputStream();
        padded.write(data, 7, data.length - 7);
        padded.write(0x80);
        int zeros = Math.floorMod(55 - length, 64);
        for (int i = 0; i < zeros; i++) {
            padded.write(0);
        }
        long bitLength = length * 8L;
        for (int shift = 56; shift >= 0; shift -= 8) {
            padded.write((int) ((bitLength >>> shift) & 0xFF));
        }
        byte[] message = padded.toByteArray();

        long[] state = sha256Init(Arrays.copyOfRange(data, 0, 7));
        for (int offset = 0; offset + 64 <= message.length; offset += 64) {
            long[] words = new long[64];
            for (int i = 0; i < 16; i++) {
                words[i] = be32(message, offset + i * 4);
            }
            expandSchedule(words, 16);
            long[] working = sha256Rounds(state, words, 0);
            for (int i = 0; i < 8; i++) {
                state[i] = (state[i] + working[i]) & MASK;
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (long word : state) {
            out.write((int) ((word >>> 24) & 0xFF));
            out.write((int) ((word >>> 16) & 0xFF));
            out.write((int) ((word >>> 8) & 0xFF));
            out.write((int) (word & 0xFF));
        }
        return out.toByteArray();
    }

    private static long[] cs64Digest(byte[] data, byte[] digest) {
        long keyA = le32(digest, 0) | 1;
        long keyB = le32(digest, 4) | 1;
        long factorA = (keyA * CS64_FACTOR) & MASK;
        long factorB = (keyB * CS64_FACTOR) & MASK;

        List<Long> terms = new ArrayList<>();
        List<Long> offsets = new ArrayList<>();
        for (int i = 0; i < CS64_COEFFICIENTS.length; i++) {
            terms.add((CS64_COEFFICIENTS[i][0] * (i % 2 == 0 ? factorA : factorB)) & MASK);
            offsets.add(CS64_COEFFICIENTS[i][1]);
        }
        byte[] prefixed = new byte[data.length + 1];
        System.arraycopy(data, 0, prefixed, 1, data.length);
        long[] words = wordsLe4Even(prefixed);
        for (int i = 0; i < words.length; i++) {
            long word = words[i];
            long term = word * (i % 2 == 0 ? keyA : keyB);
            long offset = rol16(word) * (i % 2 == 0 ? 0xEF0569FBL : 0xC31713DBL);
            if (i == 0) {
                term += CS64_ADJUSTMENT0 * factorA;
                offset += CS64_ADJUSTMENT1;
            }
            terms.add(term & MASK);
            offsets.add(offset & MASK);
        }

        long swapAcc = 0;
        long swapLast = 0;
        long state = 0;
        long acc = 0;
        for (int i = 0; i < terms.size(); i += 2) {
            long x = terms.get(i);
            long y = terms.get(i + 1);
            long t = rol16((offsets.get(i) + x) & MASK);
            long q = (t * 0x76F50F34L) & MASK;
            swapAcc = (swapAcc + ((rol16(q) * 0xC3EFEA97L + q) & MASK)) & MASK;
            t = rol16((offsets.get(i + 1) + y) & MASK);
            q = (t * 0x1881CE3CL) & MASK;
            swapLast = (rol16(q) * 0x35BD1EC9L + q) & MASK;
            swapAcc = (swapAcc + swapLast) & MASK;

            state = (state * keyA + x) & MASK;
            state = (rol16(state) * 0xCF98B111L) & MASK;
            state = (rol16(state) * 0x87085B9FL) & MASK;
            state = (rol16(state) * 0x12CEB96DL) & MASK;
            state = (rol16(state) * 0x257E1D83L) & MASK;
            acc = (acc + state) & MASK;
            t = (state * keyB + y) & MASK;
            t = (rol16(t) * 0xA27416F5L) & MASK;
            t = (rol16(t) * 0xD38396FFL) & MASK;
            state = (rol16((rol16(t) * 0x7C932B89L) & MASK) * 0xBFA49F69L) & MASK;
            acc = (acc + state) & MASK;
        }
        return new long[] {swapLast ^ state, swapAcc ^ acc};
    }
}
