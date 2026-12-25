package io.github.lincanyitse.telafati.rag;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class TextChunkerTest {

    private static Document doc(String text) {
        return new Document("d1", "标题", text);
    }

    @Test
    void emptyAndBlankTextReturnNoChunks() {
        TextChunker chunker = new TextChunker();
        assertTrue(chunker.chunk(doc("")).isEmpty());
        assertTrue(chunker.chunk(doc("   \n\n  ")).isEmpty());
        assertTrue(TextChunker.split(null).isEmpty());
    }

    @Test
    void shortChineseSentencesStayInOneChunkWhenUnderMaxChars() {
        String text = "第一句话。第二句话！第三句话？";
        List<Chunk> chunks =
                new TextChunker(new TextChunker.Options(100, 0, true)).chunk(doc(text));
        assertEquals(1, chunks.size());
        assertEquals(text, chunks.get(0).text());
        assertEquals("d1#0", chunks.get(0).id());
        assertEquals(0, chunks.get(0).startOffset());
        assertEquals(0, chunks.get(0).index());
    }

    @Test
    void splitsSentencesIntoMultipleChunksWithoutExceedingMaxChars() {
        String text = "第一句话。第二句话。第三句话。第四句话。";
        TextChunker chunker = new TextChunker(new TextChunker.Options(15, 0, true));
        List<Chunk> chunks = chunker.chunk(doc(text));
        assertTrue(chunks.size() >= 2, "超过 maxChars 应切成多块");
        for (Chunk c : chunks) {
            assertTrue(c.text().length() <= 15, "块长不得超过 maxChars: " + c.text());
            assertEquals(
                    text.substring(c.startOffset(), c.startOffset() + c.text().length()), c.text());
        }
        for (int i = 1; i < chunks.size(); i++) {
            assertTrue(chunks.get(i).startOffset() >= chunks.get(i - 1).startOffset());
        }
    }

    @Test
    void overlapCharsRepeatTailBetweenAdjacentChunks() {
        String text = "甲乙丙丁戊己庚辛壬癸。子丑寅卯辰巳午未申酉。";
        List<Chunk> chunks = new TextChunker(new TextChunker.Options(14, 4, true)).chunk(doc(text));
        assertTrue(chunks.size() >= 2);
        for (int i = 1; i < chunks.size(); i++) {
            Chunk prev = chunks.get(i - 1);
            Chunk cur = chunks.get(i);
            assertTrue(
                    prev.startOffset() + prev.text().length() > cur.startOffset(), "相邻块应有重叠字符区域");
        }
    }

    @Test
    void veryLongTextWithoutPunctuationIsHardCutAndNeverLoops() {
        String text = "甲乙丙丁戊己庚辛壬癸".repeat(50); // 500 chars no punctuation
        List<Chunk> chunks = new TextChunker(new TextChunker.Options(30, 5, true)).chunk(doc(text));
        assertTrue(chunks.size() >= 10);
        for (Chunk c : chunks) {
            assertTrue(c.text().length() <= 30, "硬切块长不得超过 maxChars: " + c.text().length());
        }
    }

    @Test
    void singleCharacterTextProducesOneChunk() {
        List<Chunk> chunks = new TextChunker(new TextChunker.Options(10, 2, true)).chunk(doc("好"));
        assertEquals(1, chunks.size());
        assertEquals("好", chunks.get(0).text());
    }

    @Test
    void splitOnSentencesFalseHardCutsDirectly() {
        String text = "abcdefghijklmnopqrstuvwxyz";
        List<Chunk> chunks =
                new TextChunker(new TextChunker.Options(10, 0, false)).chunk(doc(text));
        assertEquals(3, chunks.size());
        assertEquals("abcdefghij", chunks.get(0).text());
        assertEquals("klmnopqrst", chunks.get(1).text());
        assertEquals("uvwxyz", chunks.get(2).text());
    }

    @Test
    void crlfNormalizedBeforeOffsets() {
        String text = "第一句。\r\n第二句。";
        List<Chunk> chunks =
                new TextChunker(new TextChunker.Options(100, 0, true)).chunk(doc(text));
        assertEquals(1, chunks.size());
        assertFalse(chunks.get(0).text().contains("\r"));
        assertEquals(0, chunks.get(0).startOffset());
    }

    @Test
    void optionsValidation() {
        assertThrows(IllegalArgumentException.class, () -> new TextChunker.Options(0, 0, true));
        assertThrows(IllegalArgumentException.class, () -> new TextChunker.Options(10, -1, true));
        assertThrows(IllegalArgumentException.class, () -> new TextChunker.Options(10, 10, true));
    }
}
