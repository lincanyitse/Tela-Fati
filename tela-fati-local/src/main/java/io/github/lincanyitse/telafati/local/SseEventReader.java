package io.github.lincanyitse.telafati.local;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * 极简 SSE（Server-Sent Events，W3C 规范）帧读取器：按空行分帧，聚合多行 {@code data:}（以 {@code \n} 连接）， 识别 {@code
 * event:} 字段，忽略以 {@code :} 开头的注释/心跳行。EOF 时若缓冲区内还有未以空行收尾的数据帧则吐出最后一帧。
 */
final class SseEventReader {

    /** 一条完整 SSE 事件。 */
    record SseEvent(String event, String data) {
        SseEvent {
            if (event == null) event = "";
            if (data == null) data = "";
        }
    }

    private final BufferedReader reader;
    private boolean eof;

    SseEventReader(InputStream in) {
        this.reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
    }

    /**
     * 读取下一条 SSE 事件。
     *
     * @return 下一条事件；流结束且无剩余事件时返回 {@code null}
     * @throws IOException 读取流失败时
     */
    SseEvent next() throws IOException {
        if (eof) return null;
        StringBuilder data = new StringBuilder();
        String eventName = "";
        boolean hasData = false;
        String line;
        while ((line = reader.readLine()) != null) {
            if (hasData || eventName.isEmpty()) line = stripBom(line);
            if (line.isEmpty()) {
                if (hasData) {
                    return new SseEvent(eventName, stripTrailingNewline(data));
                }
                eventName = "";
                continue;
            }
            if (line.charAt(0) == ':') continue;
            if (line.startsWith("data:")) {
                int start = line.length() > 5 && line.charAt(5) == ' ' ? 6 : 5;
                if (hasData) data.append('\n');
                data.append(line, start, line.length());
                hasData = true;
            } else if (line.equals("data")) {
                if (hasData) data.append('\n');
                hasData = true;
            } else if (line.startsWith("event:")) {
                int start = line.length() > 6 && line.charAt(6) == ' ' ? 7 : 6;
                eventName = line.substring(start);
            }
        }
        eof = true;
        if (hasData) return new SseEvent(eventName, stripTrailingNewline(data));
        return null;
    }

    private static String stripTrailingNewline(StringBuilder sb) {
        int n = sb.length();
        while (n > 0 && sb.charAt(n - 1) == '\n') n--;
        return sb.substring(0, n);
    }

    private static String stripBom(String line) {
        return !line.isEmpty() && line.charAt(0) == '\uFEFF' ? line.substring(1) : line;
    }
}
