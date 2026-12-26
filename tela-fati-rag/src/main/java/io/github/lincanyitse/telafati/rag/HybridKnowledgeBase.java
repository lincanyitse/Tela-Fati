package io.github.lincanyitse.telafati.rag;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 混合知识库：文档切块 → Embedding 向量索引 + 关键词索引，检索时双路召回并按 {@link HybridOptions} 融合重排。
 *
 * <p>所有权约定：{@link KeywordIndex} 由本类内部创建并独占管理，外部只能通过 {@link #ingest(List)} 写入文档（同时更新向量与关键词两路，
 * 避免双写不一致）；{@link VectorStore} 由调用方注入，可替换为外部向量库实现（Qdrant/Milvus/PGVector 等）。
 *
 * <p>融合公式统一由 {@link FusionMath} 实现（写死、确定性、测试固化）：{@code weighted} 向量分 clamp(cos, 0, 1) + 关键词 min-max
 * 归一化加权；{@code rrf} 按两路各自排名（同分按 ID 稳定排序，rank 从 1 起）计算 {@code vectorWeight/(k+rankV) +
 * keywordWeight/(k+rankK)}。任一路为空自动降级为另一路单路结果；可选的 {@link Reranker}
 * 在融合后做二次重排。检索与写入均线程安全（写入同步互斥，检索读不可变快照/线程安全存储）。
 */
public final class HybridKnowledgeBase implements KnowledgeBase {

    /** 向量元数据键：块标题。 */
    public static final String META_TITLE = "title";

    /** 向量元数据键：块正文。 */
    public static final String META_TEXT = "text";

    /** 向量元数据键：所属文档 ID。 */
    public static final String META_DOCUMENT_ID = "documentId";

    /** 向量元数据键：块序号。 */
    public static final String META_INDEX = "index";

    private final EmbeddingEngine embedder;
    private final VectorStore vectors;
    private final KeywordIndex keywords = new KeywordIndex();
    private final TextChunker chunker;
    private final HybridOptions options;
    private final Reranker reranker;
    private final Map<String, List<String>> chunkIdsByDocument = new LinkedHashMap<>();

    /** 创建混合知识库（默认选项：weighted 融合、向量 0.6 / 关键词 0.4、默认切块）。 */
    public HybridKnowledgeBase(EmbeddingEngine embedder, VectorStore vectors) {
        this(embedder, vectors, HybridOptions.defaults(), null);
    }

    /** 创建混合知识库（自定义选项，无二次 Reranker）。 */
    public HybridKnowledgeBase(
            EmbeddingEngine embedder, VectorStore vectors, HybridOptions options) {
        this(embedder, vectors, options, null);
    }

    /** 创建混合知识库（自定义选项与二次 Reranker；reranker 可为 null）。 */
    public HybridKnowledgeBase(
            EmbeddingEngine embedder,
            VectorStore vectors,
            HybridOptions options,
            Reranker reranker) {
        this.embedder = Objects.requireNonNull(embedder, "embedder");
        this.vectors = Objects.requireNonNull(vectors, "vectors");
        this.options = options == null ? HybridOptions.defaults() : options;
        this.reranker = reranker;
        this.chunker = new TextChunker(this.options.chunkerOptions());
    }

    /**
     * 写入一批知识文档：先切块，再批量 Embedding 写入向量存储，同时把切块写入内部关键词索引。同一文档 ID 再次写入时替换该文档旧切块（含缩短后残留块）；Embedding
     * 失败时保留旧索引。
     *
     * @param documents 待入库文档（null/空列表忽略）
     */
    public synchronized void ingest(List<Document> documents) {
        if (documents == null || documents.isEmpty()) return;
        LinkedHashSet<String> replacing = new LinkedHashSet<>();
        List<Chunk> chunks = new ArrayList<>();
        for (Document d : documents) {
            if (d == null) continue;
            replacing.add(d.id());
            chunks.addAll(chunker.chunk(d));
        }
        if (replacing.isEmpty()) return;
        List<float[]> embeddings = List.of();
        if (!chunks.isEmpty()) {
            List<String> texts = new ArrayList<>(chunks.size());
            for (Chunk c : chunks) texts.add(c.text());
            embeddings = embedder.embedBatch(texts);
            if (embeddings == null || embeddings.size() != chunks.size()) {
                throw new IllegalStateException(
                        "Embedding 批量返回数量不匹配：期望 "
                                + chunks.size()
                                + "，实际 "
                                + (embeddings == null ? "null" : embeddings.size()));
            }
        }
        for (String documentId : replacing) {
            removeDocumentChunksLocked(documentId);
        }
        if (chunks.isEmpty()) return;
        List<Document> chunkDocs = new ArrayList<>(chunks.size());
        Map<String, List<String>> newIds = new LinkedHashMap<>();
        for (int i = 0; i < chunks.size(); i++) {
            Chunk c = chunks.get(i);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put(META_TITLE, c.title());
            meta.put(META_TEXT, c.text());
            meta.put(META_DOCUMENT_ID, c.documentId());
            meta.put(META_INDEX, c.index());
            Document cd = new Document(c.id(), c.title(), c.text(), meta);
            chunkDocs.add(cd);
            newIds.computeIfAbsent(c.documentId(), k -> new ArrayList<>()).add(c.id());
            float[] v = embeddings.get(i);
            if (v != null && v.length > 0) vectors.add(c.id(), v, cd.metadata());
        }
        keywords.addAll(chunkDocs);
        chunkIdsByDocument.putAll(newIds);
    }

    private void removeDocumentChunksLocked(String documentId) {
        List<String> oldIds = chunkIdsByDocument.remove(documentId);
        if (oldIds == null) return;
        for (String chunkId : oldIds) {
            vectors.remove(chunkId);
            keywords.remove(chunkId);
        }
    }

    /**
     * @return 已入库的切块数（关键词索引条目数）
     */
    public synchronized int size() {
        return keywords.size();
    }

    /** 清空向量与关键词两路索引。 */
    public synchronized void clear() {
        vectors.clear();
        keywords.clear();
        chunkIdsByDocument.clear();
    }

    @Override
    public List<KnowledgeHit> search(String query, int topK) {
        if (query == null || query.isBlank() || topK <= 0) return List.of();
        int candK = Math.max(topK, topK * options.candidateMultiplier());
        List<KnowledgeHit> keywordHits = keywords.search(query, candK);

        List<KnowledgeHit> vectorHits = List.of();
        if (vectors.size() > 0) {
            float[] q = embedder.embed(query);
            if (q != null && q.length > 0) {
                List<SearchHit> raw = vectors.search(q, candK);
                vectorHits = new ArrayList<>(raw.size());
                for (SearchHit h : raw) {
                    vectorHits.add(
                            new KnowledgeHit(
                                    h.id(),
                                    stringMeta(h.metadata(), META_TITLE),
                                    stringMeta(h.metadata(), META_TEXT),
                                    h.score()));
                }
            }
        }

        if (keywordHits.isEmpty() && vectorHits.isEmpty()) return List.of();
        if (keywordHits.isEmpty()) return trim(vectorHits, topK);
        if (vectorHits.isEmpty()) return trim(keywordHits, topK);

        Map<String, KnowledgeHit> union = new LinkedHashMap<>();
        for (KnowledgeHit h : vectorHits) union.putIfAbsent(h.id(), h);
        for (KnowledgeHit h : keywordHits) union.putIfAbsent(h.id(), h);
        List<KnowledgeHit> candidates = new ArrayList<>(union.values());

        Map<String, Double> vScores = new HashMap<>();
        for (KnowledgeHit h : vectorHits) vScores.putIfAbsent(h.id(), h.score());
        Map<String, Double> kScores = new HashMap<>();
        for (KnowledgeHit h : keywordHits) kScores.putIfAbsent(h.id(), h.score());
        List<KnowledgeHit> fused =
                HybridOptions.FUSION_RRF.equals(options.fusion())
                        ? FusionMath.rrfFuse(
                                options.vectorWeight(),
                                options.keywordWeight(),
                                vScores,
                                kScores,
                                options.rrfK(),
                                candidates)
                        : FusionMath.weightedFuse(
                                options.vectorWeight(),
                                options.keywordWeight(),
                                vScores,
                                kScores,
                                candidates);
        if (reranker != null) {
            List<KnowledgeHit> reranked = reranker.rerank(query, fused, topK);
            return reranked == null ? List.of() : List.copyOf(reranked);
        }
        return trim(fused, topK);
    }

    private static String stringMeta(Map<String, Object> metadata, String key) {
        if (metadata == null) return "";
        Object v = metadata.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    private static List<KnowledgeHit> trim(List<KnowledgeHit> hits, int topK) {
        List<KnowledgeHit> sorted = new ArrayList<>(hits);
        sorted.sort(Comparator.comparingDouble(KnowledgeHit::score).reversed());
        return sorted.size() <= topK ? List.copyOf(sorted) : List.copyOf(sorted.subList(0, topK));
    }
}
