package io.github.lincanyitse.telafati.codec;

/** 原生音频编解码错误：携带 C wrapper 错误码与底层库（libopus / LAME / soxr / Speex）的具体错误描述。 */
public class AudioCodecException extends RuntimeException {

    private final int errorCode;

    /**
     * @param errorCode C wrapper 错误码（如 {@code TA_ERR_*})
     * @param message 具体错误描述
     */
    public AudioCodecException(int errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    /**
     * 返回 C wrapper 错误码。
     *
     * @return 错误码
     */
    public int errorCode() {
        return errorCode;
    }
}
