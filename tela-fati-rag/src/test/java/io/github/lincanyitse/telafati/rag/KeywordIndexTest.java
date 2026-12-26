package io.github.lincanyitse.telafati.rag;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class KeywordIndexTest {

    private static KeywordIndex index() {
        return new KeywordIndex(
                List.of(
                        new Document("ota", "OTA 配置", "怎么配置 OTA 服务器地址和固件版本？"),
                        new Document("lamp", "灯光控制", "如何调节客厅灯亮度与开关客厅灯"),
                        new Document("music", "音乐播放", "播放音乐和调整音量")));
    }

    @Test
    void chineseBigramQueryHitsRelevantDocumentFirst() {
        List<KnowledgeHit> hits = index().search("怎么配置 OTA 服务器", 3);
        assertFalse(hits.isEmpty());
        assertEquals("ota", hits.get(0).id());
        assertTrue(hits.get(0).score() > 0);
        assertEquals("OTA 配置", hits.get(0).title());
    }

    @Test
    void englishWordsAreLowercasedAndMatched() {
        List<KnowledgeHit> hits = index().search("OTA SERVER", 3);
        assertFalse(hits.isEmpty());
        assertEquals("ota", hits.get(0).id());
    }

    @Test
    void phraseBonusPrefersExactSubstringMatch() {
        KeywordIndex idx =
                new KeywordIndex(
                        List.of(
                                new Document("a", "", "灯光控制说明"),
                                new Document("b", "", "客厅灯光控制与亮度")));
        List<KnowledgeHit> hits = idx.search("客厅灯光控制", 2);
        assertEquals("b", hits.get(0).id());
    }

    @Test
    void topKTruncatesAndEmptyQueryReturnsEmpty() {
        KeywordIndex idx = index();
        assertTrue(idx.search("", 3).isEmpty());
        assertTrue(idx.search("   ", 3).isEmpty());
        assertTrue(idx.search("配置", 0).isEmpty());
        List<KnowledgeHit> hits = idx.search("灯光", 1);
        assertEquals(1, hits.size());
        assertEquals("lamp", hits.get(0).id());
    }

    @Test
    void incrementalAddAndRemoveUpdateIndex() {
        KeywordIndex idx = index();
        idx.add(new Document("new", "新文档", "量子纠缠与区块链"));
        assertFalse(idx.search("量子纠缠", 2).isEmpty());
        assertEquals("new", idx.search("量子纠缠", 2).get(0).id());

        assertTrue(idx.remove("new"));
        assertFalse(idx.remove("new"));
        assertTrue(idx.search("量子纠缠", 2).isEmpty());
        assertEquals(3, idx.size());
    }

    @Test
    void addSameIdReplacesPreviousDocument() {
        KeywordIndex idx = index();
        idx.add(new Document("lamp", "灯光控制", "旧正文只有台灯"));
        assertEquals(3, idx.size(), "同 ID 写入必须覆盖而不是追加");
        List<KnowledgeHit> hits = idx.search("台灯", 3);
        assertFalse(hits.isEmpty());
        assertEquals("lamp", hits.get(0).id());
        assertTrue(hits.get(0).text().contains("台灯"));
        assertTrue(idx.search("客厅灯", 3).stream().noneMatch(h -> "lamp".equals(h.id())));
    }

    @Test
    void addAllRebuildsOnceAndAcceptsNullEntries() {
        KeywordIndex idx = new KeywordIndex();
        idx.addAll(Arrays.asList(null, new Document("x", "", "hello world")));
        assertEquals(1, idx.size());
        assertEquals("x", idx.search("hello", 1).get(0).id());
    }

    @Test
    void tokenizerContractMatchesDownstreamRules() {
        assertEquals(List.of("hello", "world"), Tokenizers.tokenize("Hello, world! a"));
        assertEquals(List.of("你好", "好世", "世界"), Tokenizers.tokenize("你好世界"));
        assertEquals(List.of("单"), Tokenizers.tokenize("单"));
        assertEquals(List.of("abc", "123"), Tokenizers.tokenize("abc 123"));
    }

    @Test
    void metadataMapIsNotRequiredForKeywordIndex() {
        KeywordIndex idx = new KeywordIndex();
        idx.add(new Document("m", "标题", "正文内容", Map.of("source", "x")));
        assertEquals("m", idx.search("正文", 1).get(0).id());
    }
}
