package io.github.lincanyitse.telafati.local;

/**
 * 文本标点恢复器：给 ASR 识别出的无标点文本补充标点符号（例如调用本地 CT-Transformer 模型）。
 *
 * <p>函数式接口，支持 lambda 注入自定义实现；{@link #close()} 默认空实现。
 */
@FunctionalInterface
public interface PunctuationRestorer extends AutoCloseable {

    /**
     * 为输入文本补充标点。
     *
     * @param text 原始识别文本（非 null）
     * @return 补全标点后的文本
     */
    String addPunctuation(String text);

    /** 释放底层资源；默认空实现，由持有 native/模型句柄的实现覆盖。 */
    @Override
    default void close() {
        // 默认无资源需要释放
    }
}
