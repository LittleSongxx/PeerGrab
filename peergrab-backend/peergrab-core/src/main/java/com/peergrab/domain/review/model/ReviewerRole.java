package com.peergrab.domain.review.model;

/**
 * 评价者角色：一个任务里只有两个交易当事人，评价方向只有两种。
 * 落库值参与 CHECK 约束（V4__review.sql），不允许出现第三种。
 */
public enum ReviewerRole {

    /** 发单人评价跑腿 */
    PUBLISHER,
    /** 跑腿评价发单人 */
    RUNNER;

    public static ReviewerRole fromWire(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("评价者角色不能为空");
        }
        return switch (value.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "PUBLISHER" -> PUBLISHER;
            case "RUNNER" -> RUNNER;
            default -> throw new IllegalArgumentException("未知评价者角色: " + value);
        };
    }
}
