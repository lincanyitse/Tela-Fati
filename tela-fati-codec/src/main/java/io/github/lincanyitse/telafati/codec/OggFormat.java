package io.github.lincanyitse.telafati.codec;

/** Ogg 页 CRC 与小端整数读写的包内共享工具（封装规则参考 RFC 3533 / Ogg Opus 映射）。 */
final class OggFormat {

    private static final long[] CRC_TABLE = buildCrcTable();

    private OggFormat() {}

    /** 计算一个完整 Ogg 页（页头 + 段表 + 页数据）的 CRC。 按 Ogg 规范计算时页内偏移 22..25 的 CRC 字段按 0 处理，因此无需在调用方拷贝并清零页面。 */
    static long pageCrc(byte[] b, int off, int len) {
        long crc = 0;
        for (int i = 0; i < len; i++) {
            int v = i >= 22 && i < 26 ? 0 : b[off + i] & 0xFF;
            int idx = (int) ((crc >>> 24) & 0xFF ^ v);
            crc = ((crc << 8) & 0xFFFFFFFFL) ^ CRC_TABLE[idx];
        }
        return crc;
    }

    private static long[] buildCrcTable() {
        long[] table = new long[256];
        for (int i = 0; i < 256; i++) {
            long r = (long) i << 24;
            for (int j = 0; j < 8; j++) {
                r =
                        (r & 0x80000000L) != 0
                                ? ((r << 1) ^ 0x04C11DB7L) & 0xFFFFFFFFL
                                : (r << 1) & 0xFFFFFFFFL;
            }
            table[i] = r;
        }
        return table;
    }

    static int le32(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    static long le64(byte[] b, int off) {
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (b[off + i] & 0xFFL);
        return v;
    }

    static void putLe16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
    }

    static void putLe32(byte[] b, int off, int v) {
        for (int i = 0; i < 4; i++) b[off + i] = (byte) ((v >>> (8 * i)) & 0xFF);
    }

    static void putLe64(byte[] b, int off, long v) {
        for (int i = 0; i < 8; i++) b[off + i] = (byte) ((v >>> (8 * i)) & 0xFF);
    }
}
