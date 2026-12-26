package io.github.lincanyitse.telafati.rag;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class InMemoryVectorStoreTest {

    @Test
    void cosineSimilarityOrdersHitsByScore() {
        InMemoryVectorStore store = new InMemoryVectorStore();
        store.add("x", new float[] {1, 0}, Map.of("k", "x"));
        store.add("y", new float[] {0, 1}, Map.of("k", "y"));
        store.add("diag", new float[] {1, 1}, Map.of("k", "d"));
        List<SearchHit> hits = store.search(new float[] {1, 0}, 2);
        assertEquals(2, hits.size());
        assertEquals("x", hits.get(0).id());
        assertEquals(1.0f, hits.get(0).score(), 1e-5f);
        assertEquals("diag", hits.get(1).id());
        assertEquals((float) (1 / Math.sqrt(2)), hits.get(1).score(), 1e-5f);
        assertEquals("x", hits.get(0).metadata().get("k"));
    }

    @Test
    void addWithSameIdOverwrites() {
        InMemoryVectorStore store = new InMemoryVectorStore();
        store.add("a", new float[] {1, 0}, Map.of());
        store.add("a", new float[] {0, 1}, Map.of("v", 2));
        assertEquals(1, store.size());
        List<SearchHit> hits = store.search(new float[] {0, 1}, 1);
        assertEquals("a", hits.get(0).id());
        assertEquals(1.0f, hits.get(0).score(), 1e-5f);
        assertEquals(2, hits.get(0).metadata().get("v"));
    }

    @Test
    void removeClearAndSizeWork() {
        InMemoryVectorStore store = new InMemoryVectorStore();
        store.add("a", new float[] {1, 0}, Map.of());
        store.add("b", new float[] {0, 1}, Map.of());
        assertEquals(2, store.size());
        assertTrue(store.remove("a"));
        assertFalse(store.remove("a"));
        assertEquals(1, store.size());
        store.clear();
        assertEquals(0, store.size());
        assertTrue(store.search(new float[] {1, 0}, 3).isEmpty());
    }

    @Test
    void dimensionMismatchThrows() {
        InMemoryVectorStore store = new InMemoryVectorStore();
        store.add("a", new float[] {1, 0}, Map.of());
        assertThrows(
                IllegalArgumentException.class,
                () -> store.add("b", new float[] {1, 0, 0}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> store.search(new float[] {1, 0, 0}, 2));
    }

    @Test
    void zeroVectorQueryOrStoredVectorScoresZeroAndIsSkipped() {
        InMemoryVectorStore store = new InMemoryVectorStore();
        store.add("z", new float[] {0, 0}, Map.of());
        store.add("a", new float[] {1, 0}, Map.of());
        assertTrue(store.search(new float[] {0, 0}, 3).isEmpty());
        List<SearchHit> hits = store.search(new float[] {1, 0}, 3);
        assertEquals(1, hits.size());
        assertEquals("a", hits.get(0).id());
    }

    @Test
    void negativeSimilarityIsNotReturnedAsHit() {
        InMemoryVectorStore store = new InMemoryVectorStore();
        store.add("neg", new float[] {-1, 0}, Map.of());
        assertTrue(store.search(new float[] {1, 0}, 3).isEmpty());
    }

    @Test
    void addAllHonorsRecords() {
        InMemoryVectorStore store = new InMemoryVectorStore();
        store.addAll(
                List.of(
                        new VectorRecord("a", new float[] {1, 0}, Map.of()),
                        new VectorRecord("b", new float[] {0, 1}, Map.of())));
        assertEquals(2, store.size());
    }

    @Test
    void addAllRejectsMixedDimensionsOnEmptyStore() {
        InMemoryVectorStore store = new InMemoryVectorStore();
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        store.addAll(
                                List.of(
                                        new VectorRecord("a", new float[] {1, 0}, Map.of()),
                                        new VectorRecord("b", new float[] {1, 0, 0}, Map.of()))));
        assertEquals(0, store.size(), "维度不一致的批量写入不得留下半成品记录");
    }
}
