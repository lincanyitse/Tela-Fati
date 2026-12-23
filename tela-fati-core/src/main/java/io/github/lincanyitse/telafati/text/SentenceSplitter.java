package io.github.lincanyitse.telafati.text;

import java.util.ArrayList;
import java.util.List;

/**
 * LLM 流式分句器（增量字符流 → 完整句子）：
 *
 * <ul>
 *   <li>边界：中文句号/叹号/问号、英文 !?、换行；英文小数点（如 3.14）不切分。
 *   <li>句末紧跟的引号/括号闭合符归入前一句。
 *   <li>超过 maxLength 优先在空格或逗号处软切，避免长句一直积压。
 *   <li>纯空白片段不会产出 null 或空字符串（修复上游空白分句产生 null 的问题）。
 * </ul>
 *
 * 非线程安全，单条流串行使用。
 */
public final class SentenceSplitter {

    public static final int DEFAULT_MAX_LENGTH = 50;
    private static final String CLOSING_CHARS = "\"”'’）)】]》」』";

    private final StringBuilder buffer = new StringBuilder();
    private final int maxLength;

    /** 使用默认最大句长 {@link #DEFAULT_MAX_LENGTH}（50 字符）创建分句器。 */
    public SentenceSplitter() {
        this(DEFAULT_MAX_LENGTH);
    }

    /**
     * @param maxLength 单句最大长度（字符数），超过时优先在空格或逗号处软切；必须为正
     * @throws IllegalArgumentException maxLength 非正时抛出
     */
    public SentenceSplitter(int maxLength) {
        if (maxLength <= 0) {
            throw new IllegalArgumentException("maxLength must be positive");
        }
        this.maxLength = maxLength;
    }

    /**
     * 喂入一段增量文本，返回当前已切分出的完整句子（可能为空列表）。
     *
     * @param text 增量文本片段；null 或空串不产生任何输出
     * @return 本次切出的句子列表
     */
    public List<String> offer(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '\r') buffer.append(c);
        }
        drainReady(out, false);
        return out;
    }

    /**
     * 流结束：冲刷缓冲区，返回剩余内容切出的句子（若有可朗读字符则作为最后一句）。
     *
     * @return 收尾句子列表
     */
    public List<String> complete() {
        List<String> out = new ArrayList<>();
        drainReady(out, true);
        String tail = buffer.toString().strip();
        buffer.setLength(0);
        if (hasSpeakableChar(tail)) out.add(tail);
        return out;
    }

    private void drainReady(List<String> out, boolean eof) {
        for (; ; ) {
            int cut = findCutIndex(buffer, eof);
            if (cut < 0) return;
            String sentence = buffer.substring(0, cut).strip();
            buffer.delete(0, cut);
            if (hasSpeakableChar(sentence)) out.add(sentence);
        }
    }

    /** 至少包含一个字母/数字/汉字等可朗读字符才成句，避免 "。。" / "！！" 切出裸标点送给 TTS。 */
    static boolean hasSpeakableChar(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLetterOrDigit(s.charAt(i))) return true;
        }
        return false;
    }

    private int findCutIndex(CharSequence s, boolean eof) {
        int n = s.length();
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (isHardBoundary(c)) {
                if (c == '.' && isDecimalDot(s, i, eof)) continue;
                int end = i + 1;
                while (end < n && CLOSING_CHARS.indexOf(s.charAt(end)) >= 0) end++;
                return end;
            }
        }
        if (n >= maxLength) {
            int limit = Math.min(n, maxLength);
            for (int i = limit; i >= Math.max(1, maxLength / 2); i--) {
                char c = s.charAt(i - 1);
                if (Character.isWhitespace(c)
                        || c == ','
                        || c == '，'
                        || c == '、'
                        || c == '；'
                        || c == ';') {
                    return i;
                }
            }
            return limit;
        }
        return -1;
    }

    private static boolean isHardBoundary(char c) {
        return c == '。' || c == '！' || c == '？' || c == '!' || c == '?' || c == '.' || c == '\n';
    }

    private static boolean isDecimalDot(CharSequence s, int dotIdx, boolean eof) {
        if (dotIdx <= 0 || !Character.isDigit(s.charAt(dotIdx - 1))) return false;
        if (dotIdx + 1 < s.length()) {
            return Character.isDigit(s.charAt(dotIdx + 1));
        }
        // '.' 位于当前缓冲末尾：若不是流结束，等待下一包数字再判断，避免把 "3." 误切
        return !eof;
    }
}
