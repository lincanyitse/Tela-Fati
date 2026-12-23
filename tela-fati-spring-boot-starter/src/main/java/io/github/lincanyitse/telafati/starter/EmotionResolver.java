package io.github.lincanyitse.telafati.starter;

/** 情感解析器：把用户文本映射为情绪标签，用于 xiaozhi 协议下行 {@code llm} 事件的 emotion 字段。 */
@FunctionalInterface
public interface EmotionResolver {

    /**
     * 解析用户文本的情绪。
     *
     * @param userText 用户文本（可能为 {@code null}）
     * @return 情绪词，取自词表：{@code neutral} / {@code happy} / {@code sad} / {@code angry} / {@code
     *     scared} / {@code surprised} / {@code sleepy} / {@code loving}
     */
    String resolve(String userText);

    /**
     * 基于关键词匹配的启发式实现：命中内置中文情绪词表返回对应情绪，否则返回 {@code neutral}。
     *
     * @return 关键词启发式解析器
     */
    static EmotionResolver keywordHeuristic() {
        return userText -> {
            if (userText == null) return "neutral";
            if (containsAny(userText, "哈哈", "开心", "太好了", "棒", "高兴", "笑话")) return "happy";
            if (containsAny(userText, "难过", "伤心", "哭", "委屈", "失落")) return "sad";
            if (containsAny(userText, "生气", "气死", "烦死", "讨厌")) return "angry";
            if (containsAny(userText, "害怕", "吓人", "恐怖", "怕")) return "scared";
            if (containsAny(userText, "惊讶", "哇", "竟然", "居然")) return "surprised";
            if (containsAny(userText, "累", "困", "想睡")) return "sleepy";
            if (containsAny(userText, "谢谢", "感谢", "爱你")) return "loving";
            return "neutral";
        };
    }

    private static boolean containsAny(String text, String... keywords) {
        for (String k : keywords) {
            if (text.contains(k)) return true;
        }
        return false;
    }
}
