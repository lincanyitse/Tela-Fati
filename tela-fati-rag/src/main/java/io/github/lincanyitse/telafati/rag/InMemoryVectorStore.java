package io.github.lincanyitse.telafati.rag;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 纯内存向量存储：基于余弦相似度做精确 topK 检索（零第三方依赖，线程安全）。
 *
 * <p>同 ID 写入会覆盖旧记录；同一存储内向量维度必须一致（首次写入决定维度，后续不一致抛 {@link
 * IllegalArgumentException}）；查询向量为零向量时直接返回空列表。外部 Qdrant/Milvus 等可用自己的客户端实现 {@link VectorStore}
 * 替换本类。
 *
 * <p>读路径无锁：写入时换入不可变快照（{@code volatile}），检索只对最终 topK 构造 {@link SearchHit}（避免为全量命中复制 metadata）。
 */
public final class InMemoryVectorStore implements VectorStore {

    private record Entry(String id, float[] vector, float norm, Map<String, Object> metadata) {}

    private static final class Snapshot {
        static final Snapshot EMPTY = new Snapshot(List.of(), -1);
        final List<Entry> entries;
        final int dim;

        Snapshot(List<Entry> entries, int dim) {
            this.entries = entries;
            this.dim = dim;
        }
    }

    private final Object lock = new Object();
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private volatile Snapshot snapshot = Snapshot.EMPTY;

    @Override
    public void add(String id, float[] vector, Map<String, Object> metadata) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(vector, "vector");
        synchronized (lock) {
            checkDimLocked(vector.length);
            float[] copy = vector.clone();
            entries.put(
                    id,
                    new Entry(
                            id,
                            copy,
                            norm(copy),
                            metadata == null || metadata.isEmpty()
                                    ? Map.of()
                                    : Collections.unmodifiableMap(new LinkedHashMap<>(metadata))));
            refreshSnapshotLocked();
        }
    }

    @Override
    public void addAll(List<VectorRecord> records) {
        if (records == null || records.isEmpty()) return;
        synchronized (lock) {
            // 空库时 snapshot.dim 仍为 -1，必须在本批次内自行推进维度，否则混维记录会全部写入。
            int dim = snapshot.dim;
            for (VectorRecord r : records) {
                int len = r.vector().length;
                if (dim < 0) dim = len;
                else if (len != dim) {
                    throw new IllegalArgumentException("向量维度不一致：期望 " + dim + "，实际 " + len);
                }
            }
            for (VectorRecord r : records) {
                float[] copy = r.vector();
                entries.put(r.id(), new Entry(r.id(), copy, norm(copy), r.metadata()));
            }
            refreshSnapshotLocked();
        }
    }

    @Override
    public boolean remove(String id) {
        if (id == null) return false;
        synchronized (lock) {
            if (entries.remove(id) == null) return false;
            refreshSnapshotLocked();
            return true;
        }
    }

    @Override
    public List<SearchHit> search(float[] query, int topK) {
        if (query == null || topK <= 0) return List.of();
        Snapshot snap = snapshot;
        if (snap.entries.isEmpty()) return List.of();
        if (query.length != snap.dim) {
            throw new IllegalArgumentException("查询向量维度不一致：期望 " + snap.dim + "，实际 " + query.length);
        }
        float qNorm = norm(query);
        if (qNorm == 0f) return List.of();
        List<Scored> hits = new ArrayList<>(snap.entries.size());
        for (Entry entry : snap.entries) {
            if (entry.norm() == 0f) continue;
            double dot = 0;
            for (int i = 0; i < query.length; i++) dot += query[i] * entry.vector()[i];
            float score = (float) (dot / (qNorm * entry.norm()));
            if (score > 0f) hits.add(new Scored(entry, score));
        }
        hits.sort(
                Comparator.comparingDouble(Scored::score)
                        .reversed()
                        .thenComparing(s -> s.entry().id()));
        int n = Math.min(topK, hits.size());
        List<SearchHit> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Scored s = hits.get(i);
            out.add(new SearchHit(s.entry().id(), s.score(), s.entry().metadata()));
        }
        return List.copyOf(out);
    }

    private record Scored(Entry entry, float score) {}

    @Override
    public int size() {
        return snapshot.entries.size();
    }

    @Override
    public void clear() {
        synchronized (lock) {
            entries.clear();
            snapshot = Snapshot.EMPTY;
        }
    }

    private void checkDimLocked(int len) {
        if (snapshot.dim < 0) return;
        if (len != snapshot.dim) {
            throw new IllegalArgumentException("向量维度不一致：期望 " + snapshot.dim + "，实际 " + len);
        }
    }

    private void refreshSnapshotLocked() {
        if (entries.isEmpty()) {
            snapshot = Snapshot.EMPTY;
            return;
        }
        int dim = entries.values().iterator().next().vector().length;
        snapshot = new Snapshot(List.copyOf(entries.values()), dim);
    }

    private static float norm(float[] v) {
        double sum = 0;
        for (float x : v) sum += (double) x * x;
        return (float) Math.sqrt(sum);
    }
}
