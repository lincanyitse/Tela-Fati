package io.github.lincanyitse.telafati.rag;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 纯 Java 零模型关键词索引：中文汉字 bigram + 英文/数字词元做 TF-IDF 余弦相似度，外加整句短语命中加权（+0.25）。
 *
 * <p>与下游 {@code esp32-agent-server} 的 {@code InMemoryKeywordKnowledgeBase} 对齐分词与加权规则（改动需同步两处）；
 * 线程安全（写操作同步并重建不可变快照，检索无锁读快照），支持增量 {@link #add(Document)} / {@link #addAll(List)} / {@link
 * #remove(String)} 以便文档热更新；同一文档 ID 再次写入时覆盖旧文档。
 */
public final class KeywordIndex implements KnowledgeBase {

    private record Entry(Document doc, Map<String, Double> weights, double norm) {}

    private record State(List<Entry> entries, Map<String, Double> idf) {
        static final State EMPTY = new State(List.of(), Map.of());
    }

    private final List<Document> documents = new ArrayList<>();
    private volatile State state = State.EMPTY;

    public KeywordIndex() {}

    public KeywordIndex(List<Document> initialDocuments) {
        this();
        addAll(initialDocuments);
    }

    /** 新增/更新一条文档并重建索引。同 ID 覆盖旧文档。 */
    public synchronized void add(Document document) {
        Objects.requireNonNull(document, "document");
        upsertLocked(document);
        rebuildLocked();
    }

    /** 批量新增/更新文档并只重建一次索引。同 ID 覆盖旧文档，批次内重复 ID 以后写为准。 */
    public synchronized void addAll(List<Document> docs) {
        if (docs == null || docs.isEmpty()) return;
        boolean changed = false;
        for (Document d : docs) {
            if (d != null) {
                upsertLocked(d);
                changed = true;
            }
        }
        if (changed) rebuildLocked();
    }

    private void upsertLocked(Document document) {
        documents.removeIf(existing -> document.id().equals(existing.id()));
        documents.add(document);
    }

    /** 按文档 ID 删除并重建索引。 */
    public synchronized boolean remove(String id) {
        if (id == null) return false;
        boolean removed = documents.removeIf(d -> id.equals(d.id()));
        if (removed) rebuildLocked();
        return removed;
    }

    /** 清空全部文档。 */
    public synchronized void clear() {
        documents.clear();
        state = State.EMPTY;
    }

    /**
     * @return 当前索引文档数
     */
    public int size() {
        return state.entries().size();
    }

    @Override
    public List<KnowledgeHit> search(String query, int topK) {
        if (query == null || query.isBlank() || topK <= 0) return List.of();
        State st = state;
        if (st.entries().isEmpty()) return List.of();
        Map<String, Integer> queryCounts = new HashMap<>();
        for (String t : Tokenizers.tokenize(query)) queryCounts.merge(t, 1, Integer::sum);
        Map<String, Double> qVec = new LinkedHashMap<>();
        double qSq = 0;
        for (Map.Entry<String, Integer> e : queryCounts.entrySet()) {
            double w = e.getValue() * st.idf().getOrDefault(e.getKey(), 1.0);
            qVec.put(e.getKey(), w);
            qSq += w * w;
        }
        double qNorm = Math.sqrt(qSq);
        String phrase = query.strip();
        List<KnowledgeHit> hits = new ArrayList<>();
        for (Entry entry : st.entries()) {
            double dot = 0;
            for (Map.Entry<String, Double> qe : qVec.entrySet()) {
                Double dv = entry.weights().get(qe.getKey());
                if (dv != null) dot += qe.getValue() * dv;
            }
            double score = qNorm > 0 && entry.norm() > 0 ? dot / (qNorm * entry.norm()) : 0;
            if (phrase.length() >= 2 && entry.doc().text().contains(phrase)) score += 0.25;
            if (score > 0) {
                hits.add(
                        new KnowledgeHit(
                                entry.doc().id(), entry.doc().title(), entry.doc().text(), score));
            }
        }
        hits.sort(
                Comparator.comparingDouble(KnowledgeHit::score)
                        .reversed()
                        .thenComparing(KnowledgeHit::id));
        return hits.size() <= topK ? List.copyOf(hits) : List.copyOf(hits.subList(0, topK));
    }

    private void rebuildLocked() {
        List<Document> docs = List.copyOf(documents);
        if (docs.isEmpty()) {
            state = State.EMPTY;
            return;
        }
        List<Map<String, Integer>> rawTfs = new ArrayList<>(docs.size());
        Map<String, Integer> df = new HashMap<>();
        for (Document d : docs) {
            Map<String, Integer> tf = new HashMap<>();
            for (String t : Tokenizers.tokenize(d.title() + " " + d.text())) {
                tf.merge(t, 1, Integer::sum);
            }
            rawTfs.add(tf);
            for (String t : tf.keySet()) df.merge(t, 1, Integer::sum);
        }
        double n = docs.size();
        Map<String, Double> idf = new HashMap<>();
        for (Map.Entry<String, Integer> e : df.entrySet()) {
            idf.put(e.getKey(), Math.log(1.0 + n / (1.0 + e.getValue())) + 1.0);
        }
        List<Entry> entries = new ArrayList<>(docs.size());
        for (int i = 0; i < docs.size(); i++) {
            Map<String, Double> weighted = new HashMap<>();
            double sumSq = 0;
            for (Map.Entry<String, Integer> e : rawTfs.get(i).entrySet()) {
                double w = e.getValue() * idf.getOrDefault(e.getKey(), 1.0);
                weighted.put(e.getKey(), w);
                sumSq += w * w;
            }
            entries.add(new Entry(docs.get(i), weighted, Math.sqrt(sumSq)));
        }
        state = new State(List.copyOf(entries), Map.copyOf(idf));
    }
}
