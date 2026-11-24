package io.github.lincanyitse.telafati.text;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SentenceSplitterTest {

    @Test
    void splitsOnPunctuation() {
        SentenceSplitter splitter = new SentenceSplitter();
        List<String> sentences = new ArrayList<>(splitter.offer("你好。世界！还好吗？"));
        sentences.addAll(splitter.complete());
        assertEquals(List.of("你好。", "世界！", "还好吗？"), sentences);
    }

    @Test
    void splitsAcrossOffers() {
        SentenceSplitter splitter = new SentenceSplitter();
        assertTrue(splitter.offer("Tela ").isEmpty());
        assertTrue(splitter.offer("Fati 是").isEmpty());
        List<String> last = splitter.offer("一个语音工具集。下一句");
        assertEquals(List.of("Tela Fati 是一个语音工具集。"), last);
        assertEquals(List.of("下一句"), splitter.complete());
    }

    @Test
    void newlineIsBoundary() {
        SentenceSplitter splitter = new SentenceSplitter();
        List<String> sentences = new ArrayList<>(splitter.offer("第一行\n第二行\n"));
        sentences.addAll(splitter.complete());
        assertEquals(List.of("第一行", "第二行"), sentences);
    }

    @Test
    void forcesSplitBeyondMaxLength() {
        SentenceSplitter splitter = new SentenceSplitter(5);
        List<String> sentences = new ArrayList<>(splitter.offer("一二三四五六七。"));
        sentences.addAll(splitter.complete());
        assertEquals(List.of("一二三四五", "六七。"), sentences);
    }

    @Test
    void completeWithEmptyBufferReturnsNothing() {
        SentenceSplitter splitter = new SentenceSplitter();
        assertTrue(splitter.offer("已完整。").size() == 1);
        assertTrue(splitter.complete().isEmpty());
    }
}
