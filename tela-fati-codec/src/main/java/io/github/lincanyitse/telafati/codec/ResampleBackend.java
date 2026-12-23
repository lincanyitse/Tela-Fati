package io.github.lincanyitse.telafati.codec;

import java.util.Locale;

/** PCM 重采样后端类型（对应 C 层 {@code TA_RESAMPLE_*} 常量）。 */
public enum ResampleBackend {
    /** 自动选择：优先 soxr（已编译时），否则回退 SpeexDSP。 */
    AUTO(0),
    /** libsoxr：高质量抗混叠 sinc 重采样。 */
    SOXR(1),
    /** SpeexDSP resampler：轻量备选后端。 */
    SPEEXDSP(2);

    private final int code;

    ResampleBackend(int code) {
        this.code = code;
    }

    /**
     * 返回 C 层对应的 {@code TA_RESAMPLE_*} 常量值。
     *
     * @return 后端类型码
     */
    public int code() {
        return code;
    }

    /**
     * 解析配置字符串为后端枚举（不区分大小写）。
     *
     * @param name {@code "auto"}、{@code "soxr"} 或 {@code "speexdsp"}
     * @return 对应后端；传入 {@code null}、空白或未识别值时回退为 {@link #AUTO}
     */
    public static ResampleBackend fromString(String name) {
        if (name == null) return AUTO;
        return switch (name.toLowerCase(Locale.ROOT)) {
            case "soxr" -> SOXR;
            case "speexdsp" -> SPEEXDSP;
            default -> AUTO;
        };
    }
}
