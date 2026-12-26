package io.github.lincanyitse.telafati.rag;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class HybridKnowledgeBaseTest {

    /** 确定性伪 Embedding：按中文字符维度（"灯"->dim0、"音"->dim1、"ota/配置"->dim2）计数并归一化， 另加固定 3 维，便于精确断言融合分。 */
    private static final class DeterministicEmbedding implements EmbeddingEngine {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger batchCalls = new AtomicInteger();

        @Override
        public float[] embed(String text) {
            calls.incrementAndGet();
            return vec(text);
        }

        @Override
        public List<float[]> embedBatch(List<String> texts) {
            batchCalls.incrementAndGet();
            List<float[]> out = new ArrayList<>(texts.size());
            for (String t : texts) out.add(vec(t));
            return out;
        }

        private static float[] vec(String text) {
            float a = 0;
            float b = 0;
            float c = 0;
            if (text.contains("灯") || text.contains("亮")) a += 1;
            if (text.contains("音") || text.contains("播放")) b += 1;
            if (text.contains("OTA") || text.contains("配置") || text.contains("ota")) c += 1;
            float norm = (float) Math.sqrt(a * a + b * b + c * c);
            if (norm == 0) return new float[] {0, 0, 1};
            return new float[] {a / norm, b / norm, c / norm};
        }

        @Override
        public int dimensions() {
            return 3;
        }

        @Override
        public String name() {
            return "det";
        }

        @Override
        public boolean isRunning() {
            return true;
        }

        @Override
        public void close() {}
    }

    private static final List<Document> DOCS =
            List.of(
                    new Document("ota", "OTA 配置", "怎么配置 OTA 服务器地址和固件版本？"),
                    new Document("lamp", "灯光控制", "如何调节客厅灯亮度与开关客厅灯"),
                    new Document("music", "音乐播放", "播放音乐和调整音量"));

    @Test
    void ingestChunksEmbedsAndSearchesBothIndexes() {
        DeterministicEmbedding emb = new DeterministicEmbedding();
        InMemoryVectorStore store = new InMemoryVectorStore();
        HybridKnowledgeBase kb = new HybridKnowledgeBase(emb, store);

        kb.ingest(DOCS);
        assertEquals(1, emb.batchCalls.get(), "ingest 应走批量 Embedding");
        assertEquals(3, kb.size());
        assertEquals(3, store.size());

        List<KnowledgeHit> hits = kb.search("灯", 2);
        assertFalse(hits.isEmpty());
        assertEquals("lamp#0", hits.get(0).id());
        assertEquals("灯光控制", hits.get(0).title());
        assertTrue(hits.get(0).text().contains("客厅灯"));
        assertTrue(hits.get(0).score() > 0);
    }

    @Test
    void weightedFusionScoreMatchesFixedFormula() {
        DeterministicEmbedding emb = new DeterministicEmbedding();
        InMemoryVectorStore store = new InMemoryVectorStore();
        HybridOptions opts =
                new HybridOptions(
                        0.6,
                        0.4,
                        HybridOptions.FUSION_WEIGHTED,
                        60,
                        3,
                        TextChunker.Options.defaults());
        HybridKnowledgeBase kb = new HybridKnowledgeBase(emb, store, opts);
        kb.ingest(List.of(new Document("lamp", "灯光", "客厅灯亮度")));

        // query "灯光"：向量与关键词（bigram "灯光"）都命中 lamp，唯一候选时关键词归一化为 1，向量 cos 1
        List<KnowledgeHit> hits = kb.search("灯光", 1);
        assertEquals(1, hits.size());
        assertEquals(0.6 * 1.0 + 0.4 * 1.0, hits.get(0).score(), 1e-5);
    }

    @Test
    void rrfModeProducesExpectedRankScores() {
        DeterministicEmbedding emb = new DeterministicEmbedding();
        InMemoryVectorStore store = new InMemoryVectorStore();
        HybridOptions opts =
                new HybridOptions(
                        0.6, 0.4, HybridOptions.FUSION_RRF, 60, 3, TextChunker.Options.defaults());
        HybridKnowledgeBase kb = new HybridKnowledgeBase(emb, store, opts);
        kb.ingest(DOCS);

        List<KnowledgeHit> hits = kb.search("灯光", 2);
        assertFalse(hits.isEmpty());
        assertEquals("lamp#0", hits.get(0).id());
        assertTrue(hits.get(0).score() > 0);
        // 两路都命中且均排第 1（keyword 单候选归一化/最终 RRF 排名均为 1）：0.6/61 + 0.4/61
        assertEquals(1.0 / 61, hits.get(0).score(), 1e-9);
    }

    @Test
    void emptyKeywordBranchFallsBackToVectorOnly() {
        DeterministicEmbedding emb = new DeterministicEmbedding();
        InMemoryVectorStore store = new InMemoryVectorStore();
        store.add(
                "vec",
                new float[] {1, 0, 0},
                Map.of(
                        HybridKnowledgeBase.META_TITLE,
                        "向量文档",
                        HybridKnowledgeBase.META_TEXT,
                        "向量正文"));
        // KeywordIndex 为空（没有 ingest），向量路命中
        HybridKnowledgeBase kb = new HybridKnowledgeBase(emb, store);
        List<KnowledgeHit> hits = kb.search("灯", 2);
        assertEquals(1, hits.size());
        assertEquals("vec", hits.get(0).id());
        assertEquals("向量文档", hits.get(0).title());
        assertEquals("向量正文", hits.get(0).text());
        assertTrue(hits.get(0).score() > 0.9);
    }

    @Test
    void emptyVectorBranchFallsBackToKeywordOnly() {
        DeterministicEmbedding emb = new DeterministicEmbedding();
        InMemoryVectorStore store = new InMemoryVectorStore();
        HybridKnowledgeBase kb = new HybridKnowledgeBase(emb, store);
        kb.ingest(DOCS);
        store.clear(); // 只留关键词路
        List<KnowledgeHit> hits = kb.search("配置 OTA", 2);
        assertFalse(hits.isEmpty());
        assertEquals("ota#0", hits.get(0).id());
        assertTrue(hits.get(0).score() > 0);
    }

    @Test
    void customRerankerIsInvokedAndDrivesOrdering() {
        DeterministicEmbedding emb = new DeterministicEmbedding();
        InMemoryVectorStore store = new InMemoryVectorStore();
        AtomicInteger rerankCalls = new AtomicInteger();
        Reranker reverse =
                (query, candidates, topK) -> {
                    rerankCalls.incrementAndGet();
                    List<KnowledgeHit> out = new ArrayList<>(candidates);
                    Collections.reverse(out);
                    return out.size() <= topK ? out : out.subList(0, topK);
                };
        HybridKnowledgeBase kb =
                new HybridKnowledgeBase(emb, store, HybridOptions.defaults(), reverse);
        kb.ingest(DOCS);
        List<KnowledgeHit> hits = kb.search("配置 灯 音乐", 3);
        assertEquals(1, rerankCalls.get());
        assertFalse(hits.isEmpty());
        assertEquals(3, hits.size());
    }

    @Test
    void topKTruncationAndBlankQuery() {
        DeterministicEmbedding emb = new DeterministicEmbedding();
        InMemoryVectorStore store = new InMemoryVectorStore();
        HybridKnowledgeBase kb = new HybridKnowledgeBase(emb, store);
        kb.ingest(DOCS);
        assertTrue(kb.search("  ", 3).isEmpty());
        assertTrue(kb.search("灯", 0).isEmpty());
        assertEquals(1, kb.search("灯 音乐 配置", 1).size());
    }

    @Test
    void clearWipesBothIndexes() {
        DeterministicEmbedding emb = new DeterministicEmbedding();
        InMemoryVectorStore store = new InMemoryVectorStore();
        HybridKnowledgeBase kb = new HybridKnowledgeBase(emb, store);
        kb.ingest(DOCS);
        kb.clear();
        assertEquals(0, kb.size());
        assertEquals(0, store.size());
        assertTrue(kb.search("灯", 3).isEmpty());
    }

    @Test
    void ingestSkipsEmptyDocuments() {
        DeterministicEmbedding emb = new DeterministicEmbedding();
        InMemoryVectorStore store = new InMemoryVectorStore();
        HybridKnowledgeBase kb = new HybridKnowledgeBase(emb, store);
        kb.ingest(List.of(new Document("empty", "空", "   ")));
        assertEquals(0, kb.size());
        assertTrue(kb.search("空", 3).isEmpty());
    }

    @Test
    void reingestSameDocumentsDoesNotDuplicateChunks() {
        DeterministicEmbedding emb = new DeterministicEmbedding();
        InMemoryVectorStore store = new InMemoryVectorStore();
        HybridKnowledgeBase kb = new HybridKnowledgeBase(emb, store);
        kb.ingest(DOCS);
        kb.ingest(DOCS);
        assertEquals(3, kb.size());
        assertEquals(3, store.size());
        List<KnowledgeHit> hits = kb.search("灯", 5);
        assertEquals(1, hits.stream().map(KnowledgeHit::id).distinct().count());
        assertEquals("lamp#0", hits.get(0).id());
    }

    @Test
    void reingestShorterDocumentDropsLeftoverChunks() {
        DeterministicEmbedding emb = new DeterministicEmbedding();
        InMemoryVectorStore store = new InMemoryVectorStore();
        HybridOptions opts =
                new HybridOptions(
                        0.6,
                        0.4,
                        HybridOptions.FUSION_WEIGHTED,
                        60,
                        3,
                        new TextChunker.Options(12, 0, true));
        HybridKnowledgeBase kb = new HybridKnowledgeBase(emb, store, opts);
        kb.ingest(List.of(new Document("guide", "指南", "第一句话内容。第二句话内容。第三句话内容。")));
        assertTrue(kb.size() >= 2, "长文档应切成多块");
        kb.ingest(List.of(new Document("guide", "指南", "只剩一句。")));
        assertEquals(1, kb.size());
        assertEquals(1, store.size());
        List<KnowledgeHit> hits = kb.search("第二句话", 5);
        assertTrue(hits.stream().noneMatch(h -> h.text().contains("第二句话")));
    }

    @Test
    void concurrentSearchDuringIngestAndClearDoesNotThrow() throws Exception {
        DeterministicEmbedding emb = new DeterministicEmbedding();
        InMemoryVectorStore store = new InMemoryVectorStore();
        HybridKnowledgeBase kb = new HybridKnowledgeBase(emb, store);
        kb.ingest(DOCS);
        AtomicInteger errors = new AtomicInteger();
        Thread searcher =
                new Thread(() -> {
                    for (int i = 0; i < 200; i++) {
                        try {
                            kb.search("灯 音乐 配置", 3);
                        } catch (RuntimeException e) {
                            errors.incrementAndGet();
                        }
                    }
                });
        searcher.start();
        for (int i = 0; i < 20; i++) {
            kb.clear();
            kb.ingest(DOCS);
        }
        searcher.join();
        assertEquals(0, errors.get());
        assertEquals(3, kb.size());
    }
}
