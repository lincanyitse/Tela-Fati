package io.github.lincanyitse.telafati.starter;

/**
 * 情感推断：把用户话语映射为设备表情（xiaozhi 协议 {@code llm} 消息）。
 * 默认实现为关键词共情镜像；可替换为基于 LLM 输出文本的精确判别。
 */
@FunctionalInterface
public interface EmotionResolver {

    /** 情感名（xiaozhi 固件支持的字符串，如 happy/sad/neutral）。 */
    String resolve(String userText);

    /** 默认实现：关键词共情镜像（无 LLM 调用）。 */
    static EmotionResolver keywordHeuristic() {
        return userText -> {
            if (userText == null) {
                return "neutral";
            }
            if (containsAny(userText, "哈哈", "开心", "太好了", "棒", "高兴", "笑话")) {
                return "happy";
            }
            if (containsAny(userText, "难过", "伤心", "哭", "委屈", "失落")) {
                return "sad";
            }
            if (containsAny(userText, "生气", "气死", "烦死", "讨厌")) {
                return "angry";
            }
            if (containsAny(userText, "害怕", "吓人", "恐怖", "怕")) {
                return "scared";
            }
            if (containsAny(userText, "惊讶", "哇", "竟然", "居然")) {
                return "surprised";
            }
            if (containsAny(userText, "累", "困", "想睡")) {
                return "sleepy";
            }
            if (containsAny(userText, "谢谢", "感谢", "爱你")) {
                return "loving";
            }
            return "neutral";
        };
    }

    static boolean containsAny(String text, String... keywords) {
        for (String keyword : keywords) {
            if (text.contains(keyword)) {
                return true;
            }
        }
        return false;
    }
}
