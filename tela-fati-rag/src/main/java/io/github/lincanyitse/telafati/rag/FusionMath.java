package io.github.lincanyitse.telafati.rag;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 混合检索融合公式唯一实现（包级私有；{@link HybridKnowledgeBase} 与 {@link WeightedReranker} 共用，避免两处公式漂移）。
 *
 * <p>{@code weighted}：向量分 {@code clamp(cos, 0, 1)}，关键词分在本次关键词候选内 min-max 归一化（全相等或仅 1 条时为 1）， 最终分
 * {@code vectorWeight*v + keywordWeight*k}；{@code rrf}：按两路各自分数降序排名（同分按 ID 稳定排序，rank 从 1 起），{@code
 * score = vectorWeight/(k+rankV) + keywordWeight/(k+rankK)}，缺一路贡献 0。
 */
final class FusionMath {

    private FusionMath() {}

    static double clamp01(double v) {
        if (Double.isNaN(v)) return 0.0;
        return Math.max(0.0, Math.min(1.0, v));
    }

    /** 两路独立分数的加权融合（候选集合为两路并集）。 */
    static List<KnowledgeHit> weightedFuse(
            double vectorWeight,
            double keywordWeight,
            Map<String, Double> vectorScores,
            Map<String, Double> keywordScores,
            List<KnowledgeHit> candidates) {
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (double s : keywordScores.values()) {
            min = Math.min(min, s);
            max = Math.max(max, s);
        }
        double span = max - min;
        List<KnowledgeHit> out = new ArrayList<>(candidates.size());
        for (KnowledgeHit h : candidates) {
            double v = clamp01(vectorScores.getOrDefault(h.id(), 0.0));
            Double ks = keywordScores.get(h.id());
            double k;
            if (ks == null) k = 0.0;
            else if (span <= 0 || Double.isInfinite(span)) k = 1.0;
            else k = (ks - min) / span;
            out.add(
                    new KnowledgeHit(
                            h.id(), h.title(), h.text(), vectorWeight * v + keywordWeight * k));
        }
        out.sort(Comparator.comparingDouble(KnowledgeHit::score).reversed());
        return out;
    }

    /** 两路独立排名的 RRF 融合。 */
    static List<KnowledgeHit> rrfFuse(
            double vectorWeight,
            double keywordWeight,
            Map<String, Double> vectorScores,
            Map<String, Double> keywordScores,
            int rrfK,
            List<KnowledgeHit> candidates) {
        Map<String, Integer> vectorRank = ranks(vectorScores);
        Map<String, Integer> keywordRank = ranks(keywordScores);
        List<KnowledgeHit> out = new ArrayList<>(candidates.size());
        for (KnowledgeHit h : candidates) {
            double fused = 0;
            Integer vRank = vectorRank.get(h.id());
            if (vRank != null) fused += vectorWeight / (rrfK + vRank);
            Integer kRank = keywordRank.get(h.id());
            if (kRank != null) fused += keywordWeight / (rrfK + kRank);
            if (fused > 0) out.add(new KnowledgeHit(h.id(), h.title(), h.text(), fused));
        }
        out.sort(Comparator.comparingDouble(KnowledgeHit::score).reversed());
        return out;
    }

    private static Map<String, Integer> ranks(Map<String, Double> scores) {
        List<Map.Entry<String, Double>> list = new ArrayList<>(scores.entrySet());
        list.sort(
                Map.Entry.<String, Double>comparingByValue()
                        .reversed()
                        .thenComparing(Map.Entry::getKey));
        Map<String, Integer> ranks = new HashMap<>();
        int rank = 1;
        for (Map.Entry<String, Double> e : list) ranks.put(e.getKey(), rank++);
        return ranks;
    }
}
