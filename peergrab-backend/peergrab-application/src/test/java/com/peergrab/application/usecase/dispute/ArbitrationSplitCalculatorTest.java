package com.peergrab.application.usecase.dispute;

import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ArbitrationSplitCalculatorTest {

    @Test
    @DisplayName("600/1000 按 5% 佣金拆分：跑腿净 570、佣金 30、退款 400")
    void splitsSixHundred() {
        ArbitrationSplitCalculator.Split split = ArbitrationSplitCalculator.split(1000, 600L, 0.05);
        assertEquals(600, split.runnerGrossCents());
        assertEquals(570, split.runnerNetCents());
        assertEquals(30, split.commissionCents());
        assertEquals(400, split.publisherRefundCents());
        assertEquals(1000, split.runnerNetCents() + split.commissionCents() + split.publisherRefundCents());
    }

    @Test
    @DisplayName("佣金用十进制向下取整，0.29 费率不少 1 分")
    void commissionUsesDecimalFloor() {
        ArbitrationSplitCalculator.Split split = ArbitrationSplitCalculator.split(1000, 299L, 0.29);
        // 299 * 0.29 = 86.71 -> DOWN 86
        assertEquals(86, split.commissionCents());
        assertEquals(213, split.runnerNetCents());
        assertEquals(701, split.publisherRefundCents());
    }

    @Test
    @DisplayName("runnerGross 必须严格位于 (0, total)：0/负数/等于总额/超过总额都拒绝")
    void rejectsOutOfRangeGross() {
        assertInvalid(() -> ArbitrationSplitCalculator.split(1000, null, 0.05));
        assertInvalid(() -> ArbitrationSplitCalculator.split(1000, 0L, 0.05));
        assertInvalid(() -> ArbitrationSplitCalculator.split(1000, -1L, 0.05));
        assertInvalid(() -> ArbitrationSplitCalculator.split(1000, 1000L, 0.05));
        assertInvalid(() -> ArbitrationSplitCalculator.split(1000, 1001L, 0.05));
        assertInvalid(() -> ArbitrationSplitCalculator.split(0, 100L, 0.05));
    }

    private static void assertInvalid(org.junit.jupiter.api.function.Executable executable) {
        BizException error = assertThrows(BizException.class, executable);
        assertEquals(ErrorCode.ARBITRATION_SPLIT_INVALID, error.code());
    }
}
