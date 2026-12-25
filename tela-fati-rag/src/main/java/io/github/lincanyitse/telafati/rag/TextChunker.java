package io.github.lincanyitse.telafati.rag;

import io.github.lincanyitse.telafati.text.SentenceSplitter;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 文本切块器：把长文档切成适合 Embedding 的短块，支持相邻块重叠（overlap）与原文偏移记录。
 *
 * <p>默认先复用 {@code core} 的 {@link SentenceSplitter} 按句切分（中文句号/叹号/问号、英文 !?.、换行、小数点保护与闭引号归属）， 再按
 * {@code maxChars} 拼块并保留 {@code overlapChars} 个字符的相邻重叠；单句超过 {@code maxChars} 时优先在空白或逗号处软切、否则硬切。
 * 文档先把 CRLF/CR 归一化为 LF，因此 {@link Chunk#startOffset()} 相对归一化后的文本（无 {@code \r}）。
 */
public final class TextChunker {

    /**
     * 切块参数。
     *
     * @param maxChars 单块最大字符数（必须为正）
     * @param overlapChars 相邻块的重叠字符数（0 表示不重叠；必须小于 {@code maxChars}）
     * @param splitOnSentences 是否先用 {@link SentenceSplitter} 按句切分再拼块（false 时直接按 {@code maxChars} 硬切）
     */
    public record Options(int maxChars, int overlapChars, boolean splitOnSentences) {

        public Options {
            if (maxChars <= 0) throw new IllegalArgumentException("maxChars 必须为正");
            if (overlapChars < 0) throw new IllegalArgumentException("overlapChars 不能为负");
            if (overlapChars >= maxChars) {
                throw new IllegalArgumentException("overlapChars 必须小于 maxChars");
            }
        }

        /** 默认参数：单块 500 字符、重叠 50 字符、开启按句切分。 */
        public static Options defaults() {
            return new Options(500, 50, true);
        }
    }

    private final Options options;

    public TextChunker() {
        this(Options.defaults());
    }

    public TextChunker(Options options) {
        this.options = Objects.requireNonNull(options, "options");
    }

    public Options options() {
        return options;
    }

    /**
     * 把一份文档切块。空白（仅空格/换行）文本返回空列表。
     *
     * @param document 待切文档
     * @return 切块结果列表（块 ID 形如 {@code documentId#index}）
     */
    public List<Chunk> chunk(Document document) {
        Objects.requireNonNull(document, "document");
        String norm = normalizeNewlines(document.text());
        List<int[]> bounded = boundedUnits(norm);
        List<Chunk> out = new ArrayList<>();
        int len = norm.length();
        int cur = 0;
        while (cur < len) {
            while (cur < len && Character.isWhitespace(norm.charAt(cur))) cur++;
            if (cur >= len) break;
            int chunkStart = cur;
            int lastEnd = chunkStart;
            int j = firstUnitEndAfter(bounded, chunkStart);
            while (j < bounded.size() && bounded.get(j)[1] - chunkStart <= options.maxChars()) {
                lastEnd = bounded.get(j)[1];
                j++;
            }
            if (lastEnd == chunkStart) {
                lastEnd = softCut(norm, chunkStart, Math.min(len, chunkStart + options.maxChars()));
            }
            String text = norm.substring(chunkStart, lastEnd).strip();
            if (!text.isEmpty()) {
                int index = out.size();
                out.add(
                        new Chunk(
                                document.id() + "#" + index,
                                document.id(),
                                document.title(),
                                text,
                                index,
                                chunkStart));
            }
            if (lastEnd >= len) break;
            int next = lastEnd - options.overlapChars();
            if (next <= chunkStart) next = chunkStart + 1;
            cur = next;
        }
        return List.copyOf(out);
    }

    /**
     * 便捷切块：只返回块文本（使用默认切块参数）。
     *
     * @param text 原始文本
     * @return 块文本列表
     */
    public static List<String> split(String text) {
        return split(text, Options.defaults());
    }

    /**
     * 便捷切块：只返回块文本。
     *
     * @param text 原始文本
     * @param options 切块参数
     * @return 块文本列表
     */
    public static List<String> split(String text, Options options) {
        Document doc = new Document("doc", "", text == null ? "" : text);
        return new TextChunker(options).chunk(doc).stream().map(Chunk::text).toList();
    }

    private List<int[]> boundedUnits(String norm) {
        int max = options.maxChars();
        if (!options.splitOnSentences()) {
            List<int[]> hard = new ArrayList<>();
            for (int s = 0; s < norm.length(); s += max) {
                hard.add(new int[] {s, Math.min(norm.length(), s + max)});
            }
            return hard;
        }
        List<int[]> bounded = new ArrayList<>();
        for (int[] u : sentenceUnits(norm)) {
            int s = u[0];
            int e = u[1];
            while (e - s > max) {
                int cut = softCut(norm, s, Math.min(e, s + max));
                if (cut <= s) cut = Math.min(e, s + 1);
                bounded.add(new int[] {s, cut});
                s = cut;
                while (s < e && Character.isWhitespace(norm.charAt(s))) s++;
            }
            if (e > s) bounded.add(new int[] {s, e});
        }
        return bounded;
    }

    private List<int[]> sentenceUnits(String norm) {
        if (norm.isEmpty()) return List.of();
        SentenceSplitter splitter = new SentenceSplitter(options.maxChars());
        List<int[]> units = new ArrayList<>();
        int cursor = 0;
        int len = norm.length();
        for (int pos = 0; pos < len; pos += options.maxChars()) {
            String slice = norm.substring(pos, Math.min(len, pos + options.maxChars()));
            for (String s : splitter.offer(slice)) {
                cursor = appendUnit(norm, s, cursor, units);
            }
        }
        for (String s : splitter.complete()) {
            cursor = appendUnit(norm, s, cursor, units);
        }
        return units;
    }

    private static int appendUnit(String norm, String sentence, int cursor, List<int[]> units) {
        if (sentence == null || sentence.isEmpty()) return cursor;
        int idx = norm.indexOf(sentence, cursor);
        if (idx < 0) return cursor;
        int end = idx + sentence.length();
        units.add(new int[] {idx, end});
        return end;
    }

    /** 二分查找第一个 end > pos 的 unit 下标（unit 按 end 递增）。 */
    private static int firstUnitEndAfter(List<int[]> units, int pos) {
        int lo = 0;
        int hi = units.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (units.get(mid)[1] <= pos) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    /** 在 (start, limit] 内尽量靠后找空白/逗号切点，找不到则切在 limit；保证返回值 > start。 */
    private static int softCut(String text, int start, int limit) {
        int len = text.length();
        int lim = Math.min(len, limit);
        if (lim <= start) lim = Math.min(len, start + 1);
        for (int i = lim; i > start + 1; i--) {
            char c = text.charAt(i - 1);
            if (Character.isWhitespace(c)
                    || c == ','
                    || c == '，'
                    || c == '、'
                    || c == '；'
                    || c == ';') {
                return i;
            }
        }
        return lim;
    }

    private static String normalizeNewlines(String text) {
        if (text == null || text.isEmpty()) return "";
        if (text.indexOf('\r') < 0) return text;
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }
}
