package io.github.lincanyitse.telafati.starter;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lincanyitse.telafati.vad.KeywordSpotter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class WakeWordGateTest {

    /** 假关键词检测：帧内容包含字节 0x55 视为命中“你好小智”，否则未命中。 */
    private static final class FakeSpotter implements KeywordSpotter {
        int resetCount;
        int closeCount;
        boolean closed;

        @Override
        public String accept(byte[] pcm16) {
            for (byte b : pcm16) if (b == 0x55) return "你好小智";
            return null;
        }

        @Override
        public void reset() {
            resetCount++;
        }

        @Override
        public void close() {
            closeCount++;
            closed = true;
        }
    }

    @Test
    void disabledGateAlwaysPassesAndClosesCleanly() {
        try (WakeWordGate gate = WakeWordGate.disabled()) {
            assertFalse(gate.isEnabled());
            gate.arm();
            assertFalse(gate.isAwaitingWake());
            assertTrue(gate.accept(new byte[320]));
        }
    }

    @Test
    void fullArmHitConverseTimeoutRearmCycle() {
        AtomicLong now = new AtomicLong(1_000_000);
        FakeSpotter spotter = new FakeSpotter();
        List<String> hits = new ArrayList<>();

        try (WakeWordGate gate = new WakeWordGate(spotter, 10, hits::add, now::get, null)) {
            assertTrue(gate.isEnabled());
            gate.arm();
            assertTrue(gate.isAwaitingWake());
            assertTrue(spotter.resetCount >= 1);

            // 未命中被拦截
            assertFalse(gate.accept(new byte[320]));
            assertTrue(gate.isAwaitingWake());

            // 命中放行并回调一次，命中帧同时进入对话
            assertTrue(gate.accept(new byte[] {1, 0x55, 2}));
            assertFalse(gate.isAwaitingWake());
            assertEquals(List.of("你好小智"), hits);

            // 对话中抑制超时
            gate.setConversing(true);
            now.addAndGet(60_000);
            gate.checkTimeout();
            assertFalse(gate.isAwaitingWake(), "conversing 期间不应回待唤醒");

            // 结束对话后未超时保持开放
            gate.setConversing(false);
            gate.touch();
            now.addAndGet(5_000);
            gate.checkTimeout();
            assertFalse(gate.isAwaitingWake());

            // 静默超过 10s 回到待唤醒
            now.addAndGet(6_000);
            gate.checkTimeout();
            assertTrue(gate.isAwaitingWake(), "静默超时应重新进入待唤醒");
            assertFalse(gate.accept(new byte[320]));
        }
        assertTrue(spotter.closed, "close 应关闭底层 spotter");
    }
}
