package io.github.lincanyitse.telafati.rag;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地确定性融合重排器：对粗召回候选按 weighted（归一化加权）或 rrf（Reciprocal Rank Fusion）重打分后截断 topK。
 *
 * <p>公式统一由 {@link FusionMath} 实现（见该类 Javadoc）：{@code weighted} 把候选分数当作单路分数做 clamp/min-max 加权；{@code
 * rrf} 按候选分数降序排名（同分按 ID 稳定排序，rank 从 1 起）计算 {@code (vectorWeight + keywordWeight) / (rrfK +
 * rank)}。{@link HybridKnowledgeBase} 在双路候选场景直接调用 {@link FusionMath#weightedFuse} / {@link
 * FusionMath#rrfFuse} 按两路独立排名融合。
 */
public final class WeightedReranker implements Reranker {

    private final HybridOptions options;

    public WeightedReranker() {
        this(HybridOptions.defaults());
    }

    public WeightedReranker(HybridOptions options) {
        this.options = options == null ? HybridOptions.defaults() : options;
    }

    @Override
    public List<KnowledgeHit> rerank(String query, List<KnowledgeHit> candidates, int topK) {
        if (candidates == null || candidates.isEmpty() || topK <= 0) return List.of();
        List<KnowledgeHit> out;
        if (HybridOptions.FUSION_RRF.equals(options.fusion())) {
            out = rerankRrf(candidates);
        } else {
            out = rerankWeighted(candidates);
        }
        out.sort(Comparator.comparingDouble(KnowledgeHit::score).reversed());
        return out.size() <= topK ? List.copyOf(out) : List.copyOf(out.subList(0, topK));
    }

    private List<KnowledgeHit> rerankWeighted(List<KnowledgeHit> candidates) {
        Map<String, Double> scores = new HashMap<>();
        for (KnowledgeHit h : candidates) scores.putIfAbsent(h.id(), h.score());
        return FusionMath.weightedFuse(
                options.vectorWeight(), options.keywordWeight(), scores, scores, candidates);
    }

    private List<KnowledgeHit> rerankRrf(List<KnowledgeHit> candidates) {
        Map<String, Double> scores = new HashMap<>();
        for (KnowledgeHit h : candidates) scores.putIfAbsent(h.id(), h.score());
        return FusionMath.rrfFuse(
                options.vectorWeight(),
                options.keywordWeight(),
                scores,
                scores,
                options.rrfK(),
                candidates);
    }
}
