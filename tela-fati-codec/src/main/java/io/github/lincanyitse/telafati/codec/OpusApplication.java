package io.github.lincanyitse.telafati.codec;

/** Opus 编码应用模式：映射 libopus 的 {@code OPUS_APPLICATION_*} 配置， 影响编码器的默认码率分配与算法取舍。 */
public enum OpusApplication {
    /** 语音通话模式（OPUS_APPLICATION_VOIP，抗丢包优先）。 */
    VOIP(0),
    /** 通用音频/音乐模式（OPUS_APPLICATION_AUDIO，音质优先）。 */
    AUDIO(1),
    /** 低延迟模式（OPUS_APPLICATION_RESTRICTED_LOWDELAY，禁用 SILK 长帧）。 */
    LOWDELAY(2);

    private final int code;

    OpusApplication(int code) {
        this.code = code;
    }

    /**
     * 返回 C 层对应的 {@code OPUS_APPLICATION_*} 常量值。
     *
     * @return 应用模式码
     */
    public int code() {
        return code;
    }
}
