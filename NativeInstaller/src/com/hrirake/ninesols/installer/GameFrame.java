package com.hrirake.ninesols.installer;

/** Full-window surface; Unity's nsv1.4.1 camera policy expands the world view. */
public final class GameFrame {
    private GameFrame() {}

    public static int width(int availableWidth, int availableHeight) {
        return Math.max(0, availableWidth);
    }

    public static int left(int availableWidth, int availableHeight) {
        return 0;
    }

    public static boolean contains(float x, float y, int left, int top, int width, int height) {
        return x >= left && y >= top && x < (long) left + width && y < (long) top + height;
    }
}
