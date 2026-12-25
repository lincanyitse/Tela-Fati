package io.github.lincanyitse.telafati.rag;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WeightedRerankerTest {

    private static KnowledgeHit hit(String id, double score) {
        return new KnowledgeHit(id, id, "text-" + id, score);
    }

    @Test
    void weightedFusionNormalizesKeywordScoresAndClampsVectorScore() {
        WeightedReranker reranker =
                new WeightedReranker(
                        new HybridOptions(
                                0.6,
                                0.4,
                                HybridOptions.FUSION_WEIGHTED,
                                60,
                                3,
                                TextChunker.Options.defaults()));
        List<KnowledgeHit> out =
                reranker.rerank("q", List.of(hit("a", 0.9), hit("b", 0.5), hit("c", 0.1)), 3);
        assertEquals(3, out.size());
        // keyword min-max: a=1, b=0.5, c=0; vector clamp: a=0.9, b=0.5, c=0.1
        assertEquals(0.6 * 0.9 + 0.4 * 1.0, out.get(0).score(), 1e-9);
        assertEquals(0.6 * 0.5 + 0.4 * 0.5, out.get(1).score(), 1e-9);
        assertEquals(0.6 * 0.1 + 0.4 * 0.0, out.get(2).score(), 1e-9);
    }

    @Test
    void weightedFusionSingleCandidateGetsKeywordNormOne() {
        WeightedReranker reranker = new WeightedReranker();
        List<KnowledgeHit> out = reranker.rerank("q", List.of(hit("only", 0.5)), 5);
        assertEquals(1, out.size());
        assertEquals(0.6 * 0.5 + 0.4 * 1.0, out.get(0).score(), 1e-9);
    }

    @Test
    void weightedClampsNegativeVectorScoreToZero() {
        WeightedReranker reranker =
                new WeightedReranker(
                        new HybridOptions(
                                1.0,
                                0.0,
                                HybridOptions.FUSION_WEIGHTED,
                                60,
                                3,
                                TextChunker.Options.defaults()));
        List<KnowledgeHit> out = reranker.rerank("q", List.of(hit("neg", -0.5)), 1);
        assertEquals(0.0, out.get(0).score(), 1e-9);
    }

    @Test
    void rrfFusionUsesRankWithK60() {
        WeightedReranker reranker =
                new WeightedReranker(
                        new HybridOptions(
                                0.6,
                                0.4,
                                HybridOptions.FUSION_RRF,
                                60,
                                3,
                                TextChunker.Options.defaults()));
        List<KnowledgeHit> out = reranker.rerank("q", List.of(hit("a", 0.9), hit("b", 0.5)), 2);
        assertEquals("a", out.get(0).id());
        assertEquals(1.0 / 61, out.get(0).score(), 1e-9);
        assertEquals(1.0 / 62, out.get(1).score(), 1e-9);
    }

    @Test
    void rrfFuseCombinesIndependentRanksFromBothSources() {
        List<KnowledgeHit> candidates =
                List.of(
                        new KnowledgeHit("a", "", "", 0),
                        new KnowledgeHit("b", "", "", 0),
                        new KnowledgeHit("c", "", "", 0));
        List<KnowledgeHit> fused =
                FusionMath.rrfFuse(
                        0.6,
                        0.4,
                        Map.of("a", 0.9, "b", 0.5),
                        Map.of("b", 0.8, "c", 0.4),
                        60,
                        candidates);
        assertEquals(3, fused.size());
        // a: vector rank 1 only => 0.6/61
        // b: vector rank 2 + keyword rank 1 => 0.6/62 + 0.4/61
        // c: keyword rank 2 only => 0.4/62
        assertEquals("b", fused.get(0).id());
        assertEquals(0.6 / 62 + 0.4 / 61, fused.get(0).score(), 1e-9);
        assertEquals("a", fused.get(1).id());
        assertEquals(0.6 / 61, fused.get(1).score(), 1e-9);
        assertEquals("c", fused.get(2).id());
        assertEquals(0.4 / 62, fused.get(2).score(), 1e-9);
    }

    @Test
    void rerankerHandlesEmptyAndTopK() {
        WeightedReranker reranker = new WeightedReranker();
        assertTrue(reranker.rerank("q", List.of(), 3).isEmpty());
        assertTrue(reranker.rerank("q", null, 3).isEmpty());
        assertEquals(1, reranker.rerank("q", List.of(hit("a", 1), hit("b", 0.5)), 1).size());
    }
}
