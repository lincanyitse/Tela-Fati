package io.github.lincanyitse.telafati.text;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SentenceSplitterTest {

    @Test
    void splitsChineseAndEnglishSentencesAcrossChunks() {
        SentenceSplitter splitter = new SentenceSplitter();
        assertEquals(List.of(), splitter.offer("你好，我是"));
        assertEquals(List.of("你好，我是小智。"), splitter.offer("小智。"));
        assertEquals(List.of("今天天气不错！", "真的吗？"), splitter.offer("今天天气不错！真的吗？\n\n   "));
        assertEquals(List.of(), splitter.complete());
    }

    @Test
    void neverEmitsNullOrEmptySentencesOnWhitespace() {
        SentenceSplitter splitter = new SentenceSplitter();
        List<String> all = new ArrayList<>();
        all.addAll(splitter.offer("   \n\n  \r\n \n"));
        all.addAll(splitter.offer("Hello."));
        all.addAll(splitter.complete());
        assertEquals(List.of("Hello."), all);
    }

    @Test
    void doesNotSplitDecimalNumbersAndKeepsClosingQuotes() {
        SentenceSplitter splitter = new SentenceSplitter();
        List<String> a = splitter.offer("圆周率是 3.");
        assertTrue(a.isEmpty(), "trailing decimal dot must wait for next chunk");
        List<String> b = splitter.offer("14159，别问为什么。她说“你好。”下一句");
        assertEquals(List.of("圆周率是 3.14159，别问为什么。", "她说“你好。”"), b);
        assertEquals(List.of("下一句"), splitter.complete());
    }

    @Test
    void forceCutsLongSentencesAtSoftBreak() {
        SentenceSplitter splitter = new SentenceSplitter(10);
        List<String> out = splitter.offer("这是一段没有任何句号但包含逗号，后面还有很多很多内容");
        assertFalse(out.isEmpty());
        assertTrue(out.get(0).length() <= 10);
    }

    @Test
    void repeatedPunctuationDoesNotEmitBarePunctuationSentence() {
        SentenceSplitter splitter = new SentenceSplitter();
        assertEquals(List.of("太好了！"), splitter.offer("太好了！！"));
        assertEquals(List.of(), splitter.complete());
    }
}
