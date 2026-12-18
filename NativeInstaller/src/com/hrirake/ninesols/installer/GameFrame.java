package com.hrirake.ninesols.installer;

/** Integer pixel geometry; only landscape windows wider than 16:9 are limited. */
public final class GameFrame {
    private GameFrame() {}

    public static int width(int availableWidth, int availableHeight) {
        if (availableWidth <= 0 || availableHeight <= 0) return Math.max(0, availableWidth);
        if ((long) availableWidth * 9 <= (long) availableHeight * 16) return availableWidth;
        return (int) Math.max(1L, (long) availableHeight * 16 / 9);
    }

    public static int left(int availableWidth, int availableHeight) {
        return (availableWidth - width(availableWidth, availableHeight)) / 2;
    }

    public static boolean contains(float x, float y, int left, int top, int width, int height) {
        return x >= left && y >= top && x < (long) left + width && y < (long) top + height;
    }
}
