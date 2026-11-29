package io.github.lincanyitse.telafati.starter;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WakeWordGateTest {

    @Test
    void disabledGateAlwaysPasses() {
        try (WakeWordGate gate = new WakeWordGate("", null, 16000, 30, null)) {
            assertFalse(gate.isEnabled());
            gate.arm();
            assertTrue(gate.accept(new byte[320]));
            assertFalse(gate.isAwaitingWake());
        }
    }

    @Test
    void conversingSuppressesTimeoutAndTouchExtends() {
        AtomicLong now = new AtomicLong(1_000_000);
        List<String> wakes = new ArrayList<>();
        // 用真实模型目录跑不现实,单独验证计时逻辑成员
        try (WakeWordGate gate = new WakeWordGate("", null, 16000, 30, wakes::add, now::get)) {
            gate.setConversing(true);
            now.addAndGet(60_000);
            gate.checkTimeout();
            assertFalse(gate.isAwaitingWake(), "会话中不应回待唤醒");

            gate.setConversing(false);
            gate.touch();
            now.addAndGet(10_000);
            gate.checkTimeout();
            assertFalse(gate.isAwaitingWake(), "未超时不应回待唤醒");
        }
    }

    @Test
    void armIsNoOpWhenDisabled() {
        try (WakeWordGate gate = new WakeWordGate(null, null, 16000, 30, null)) {
            gate.arm();
            assertEquals(false, gate.isAwaitingWake());
            assertTrue(gate.accept(new byte[320]));
        }
    }
}
