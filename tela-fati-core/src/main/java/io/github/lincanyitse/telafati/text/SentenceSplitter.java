package io.github.lincanyitse.telafati.text;

import java.util.ArrayList;
import java.util.List;

/**
 * 分句器：把 LLM 吐出的连续文本按句子边界切成完整句子，供 TTS 逐句合成。
 * 边界：{@code 。！？!?.\n}；超过最大长度也强制切分，避免长句卡缓冲。
 * 非线程安全。
 */
public final class SentenceSplitter {

    /** 默认强制切分长度 */
    public static final int DEFAULT_MAX_LENGTH = 50;

    private static final String BOUNDARIES = "。！？!?.\n";

    private final StringBuilder buffer = new StringBuilder();
    private final int maxLength;

    public SentenceSplitter() {
        this(DEFAULT_MAX_LENGTH);
    }

    public SentenceSplitter(int maxLength) {
        if (maxLength <= 0) {
            throw new IllegalArgumentException("maxLength must be positive");
        }
        this.maxLength = maxLength;
    }

    /**
     * 追加一段文本，返回本次切出的完整句子（可能为空列表）。
     */
    public List<String> offer(String text) {
        List<String> sentences = new ArrayList<>();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            buffer.append(c);
            if (isBoundary(c) || buffer.length() >= maxLength) {
                sentences.add(take());
            }
        }
        return sentences;
    }

    /**
     * 输入结束：冲刷剩余缓冲，非空时作为最后一句返回。
     */
    public List<String> complete() {
        List<String> sentences = new ArrayList<>();
        if (buffer.length() > 0) {
            sentences.add(take());
        }
        return sentences;
    }

    private boolean isBoundary(char c) {
        return BOUNDARIES.indexOf(c) >= 0;
    }

    private String take() {
        String sentence = buffer.toString().strip();
        buffer.setLength(0);
        return sentence.isEmpty() ? null : sentence;
    }
}
