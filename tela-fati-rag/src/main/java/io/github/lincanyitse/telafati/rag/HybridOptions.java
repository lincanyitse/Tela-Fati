package io.github.lincanyitse.telafati.rag;

import java.util.Locale;

/**
 * 混合检索参数。
 *
 * @param vectorWeight 向量路权重（>= 0，默认 0.6）
 * @param keywordWeight 关键词路权重（>= 0，默认 0.4）
 * @param fusion 融合模式：{@code "weighted"}（默认，加权归一化分数）或 {@code "rrf"}（Reciprocal Rank Fusion）
 * @param rrfK RRF 常数 k（默认 60，仅 {@code fusion="rrf"} 时使用）
 * @param candidateMultiplier 每路粗召回候选数相对 topK 的倍数（默认 3，至少 1）
 * @param chunkerOptions 文档切块参数（默认 {@link TextChunker.Options#defaults()}）
 */
public record HybridOptions(
        double vectorWeight,
        double keywordWeight,
        String fusion,
        int rrfK,
        int candidateMultiplier,
        TextChunker.Options chunkerOptions) {

    public static final String FUSION_WEIGHTED = "weighted";
    public static final String FUSION_RRF = "rrf";
    public static final int DEFAULT_RRF_K = 60;

    public HybridOptions {
        if (vectorWeight < 0 || Double.isNaN(vectorWeight)) {
            throw new IllegalArgumentException("vectorWeight 不能为负");
        }
        if (keywordWeight < 0 || Double.isNaN(keywordWeight)) {
            throw new IllegalArgumentException("keywordWeight 不能为负");
        }
        if (vectorWeight == 0 && keywordWeight == 0) {
            throw new IllegalArgumentException("vectorWeight 与 keywordWeight 不能同时为 0");
        }
        String f = fusion == null ? FUSION_WEIGHTED : fusion.strip().toLowerCase(Locale.ROOT);
        if (!FUSION_WEIGHTED.equals(f) && !FUSION_RRF.equals(f)) {
            throw new IllegalArgumentException("fusion 仅支持 weighted 或 rrf，实际: " + fusion);
        }
        fusion = f;
        if (rrfK <= 0) rrfK = DEFAULT_RRF_K;
        if (candidateMultiplier <= 0) candidateMultiplier = 3;
        if (chunkerOptions == null) chunkerOptions = TextChunker.Options.defaults();
    }

    /** 默认参数：向量权重 0.6、关键词权重 0.4、weighted 融合、RRF k=60、候选倍数 3、默认切块。 */
    public static HybridOptions defaults() {
        return new HybridOptions(
                0.6, 0.4, FUSION_WEIGHTED, DEFAULT_RRF_K, 3, TextChunker.Options.defaults());
    }
}
