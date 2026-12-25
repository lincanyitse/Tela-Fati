package io.github.lincanyitse.telafati.rag;

import java.util.ArrayList;
import java.util.List;

/**
 * 轻量分词：英文/数字连续串取小写词（长度 >= 2），中文汉字取单字或 bigram。
 *
 * <p>与下游 {@code esp32-agent-server} 的 {@code InMemoryKeywordKnowledgeBase.tokenize}
 * 保持同一规则（改动需同步两处）， 零第三方分词依赖、完全确定性。
 */
final class Tokenizers {

    private Tokenizers() {}

    static List<String> tokenize(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        StringBuilder latin = new StringBuilder();
        StringBuilder han = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
                flushHan(han, out);
                latin.append(Character.toLowerCase(c));
            } else {
                if (latin.length() > 0) {
                    if (latin.length() >= 2) out.add(latin.toString());
                    latin.setLength(0);
                }
                if (Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN) {
                    han.append(c);
                } else {
                    flushHan(han, out);
                }
            }
        }
        if (latin.length() >= 2) out.add(latin.toString());
        flushHan(han, out);
        return out;
    }

    private static void flushHan(StringBuilder han, List<String> out) {
        if (han.length() == 1) {
            out.add(han.toString());
        } else if (han.length() > 1) {
            for (int i = 0; i < han.length() - 1; i++) {
                out.add(han.substring(i, i + 2));
            }
        }
        han.setLength(0);
    }
}
