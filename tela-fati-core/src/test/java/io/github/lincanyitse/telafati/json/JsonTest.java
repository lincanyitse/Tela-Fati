package io.github.lincanyitse.telafati.json;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JsonTest {

    @Test
    void parsesNestedObjectsArraysEscapesAndNumbers() {
        String text =
                "{\"name\":\"小智\\n你好 \\u4e16\\u754c\",\"age\":18,\"pi\":3.14,\"ok\":true,\"nil\":null,"
                        + "\"arr\":[1,-2,0.5,\"x\",{\"k\":\"v\"}]}";
        Map<String, Object> obj = Json.parseObject(text);
        assertEquals("小智\n你好 世界", obj.get("name"));
        assertEquals(18L, obj.get("age"));
        assertEquals(3.14, (Double) obj.get("pi"), 1e-9);
        assertEquals(Boolean.TRUE, obj.get("ok"));
        assertNull(obj.get("nil"));
        assertTrue(obj.containsKey("nil"));
        List<Object> arr = Json.asList(obj.get("arr"));
        assertEquals(5, arr.size());
        assertEquals("v", Json.strAt(arr.get(4), null, "k"));
    }

    @Test
    void roundTripsStringifyWithEscapesAndUnicode() {
        Map<String, Object> m =
                Map.of(
                        "text",
                        "你好 \"quoted\" \\ \n\t\u0001",
                        "n",
                        -42L,
                        "list",
                        List.of(1L, true, "z"));
        String encoded = Json.stringify(m);
        Map<String, Object> back = Json.parseObject(encoded);
        assertEquals("你好 \"quoted\" \\ \n\t\u0001", back.get("text"));
        assertEquals(-42L, back.get("n"));
        assertEquals(List.of(1L, true, "z"), back.get("list"));
    }

    @Test
    void rejectsMalformedJsonAndToleratesViaTryParse() {
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{\"a\":}"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("[1,2"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{\"a\":1} extra"));
        assertNull(Json.tryParseObject("not-json"));
        assertNull(Json.tryParseObject("[1,2]"));
        assertNotNull(Json.tryParseObject("{\"type\":\"hello\"}"));
    }

    @Test
    void pathHelpersWorkOnDeepTrees() {
        Map<String, Object> m = Json.parseObject("{\"choices\":[{\"delta\":{\"content\":\"嗨\"}}]}");
        assertEquals("嗨", Json.str(Json.at(m, "choices", "0", "delta", "content"), null));
        assertEquals("default", Json.strAt(m, "default", "choices", "99", "delta", "content"));
    }
}
