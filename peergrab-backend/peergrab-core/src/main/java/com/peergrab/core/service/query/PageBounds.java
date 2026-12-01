package com.peergrab.core.service.query;

/** Limit offset pagination before multiplying user-supplied values. */
public final class PageBounds {
    private static final int MAX_PAGE = 1_000;

    private PageBounds() {}

    public static int page(int page) {
        return Math.clamp(page, 0, MAX_PAGE);
    }

    public static int size(int size, int maximum) {
        return Math.clamp(size, 1, maximum);
    }

    public static int offset(int page, int boundedSize) {
        return Math.multiplyExact(page(page), boundedSize);
    }
}
