package com.undatech.opaque;

import java.util.Arrays;
import java.util.Comparator;

public final class RdpMonitorLayout {
    public static final int MAX_MONITORS = 16;
    public static final int MAX_DESKTOP_DIMENSION = 32766;

    public record Monitor(int x, int y, int width, int height) {
        public Region intersect(int left, int top, int width, int height) {
            int clippedLeft = Math.max(left, x);
            int clippedTop = Math.max(top, y);
            int right = Math.min(left + width, x + this.width);
            int bottom = Math.min(top + height, y + this.height);
            return clippedLeft < right && clippedTop < bottom
                    ? new Region(clippedLeft, clippedTop, clippedLeft - x, clippedTop - y,
                            right - clippedLeft, bottom - clippedTop)
                    : null;
        }
    }

    private RdpMonitorLayout() {
    }

    static Monitor[] fromServer(int[] rectangles, int count) {
        if (rectangles.length != count * 4) {
            return null;
        }
        Monitor[] monitors = new Monitor[count];
        for (int i = 0; i < count; i++) {
            int offset = i * 4;
            int x = rectangles[offset];
            int y = rectangles[offset + 1];
            int width = rectangles[offset + 2];
            int height = rectangles[offset + 3];
            monitors[i] = new Monitor(x, y, width, height);
        }
        Arrays.sort(monitors, Comparator.comparingInt(Monitor::x));
        int nextX = 0;
        for (Monitor monitor : monitors) {
            if (monitor.x() != nextX || monitor.y() != 0 ||
                    monitor.width() <= 0 || monitor.height() <= 0 ||
                    monitor.width() > MAX_DESKTOP_DIMENSION - nextX ||
                    monitor.height() > MAX_DESKTOP_DIMENSION) {
                return null;
            }
            nextX += monitor.width();
        }
        return monitors;
    }

    static boolean matchesDesktop(Monitor[] monitors, int width, int height) {
        if (monitors == null) {
            return false;
        }
        Monitor last = monitors[monitors.length - 1];
        int maxHeight = 0;
        for (Monitor monitor : monitors) {
            maxHeight = Math.max(maxHeight, monitor.height());
        }
        return last.x() + last.width() == width && maxHeight == height;
    }

    public static int clampCount(int count) {
        return Math.max(1, Math.min(MAX_MONITORS, count));
    }

    public static int maxMonitorWidth(int count) {
        return MAX_DESKTOP_DIMENSION / clampCount(count);
    }

    public static final class Region {
        public final int sourceX;
        public final int sourceY;
        public final int destinationX;
        public final int destinationY;
        public final int width;
        public final int height;

        Region(int sourceX, int sourceY, int destinationX, int destinationY,
               int width, int height) {
            this.sourceX = sourceX;
            this.sourceY = sourceY;
            this.destinationX = destinationX;
            this.destinationY = destinationY;
            this.width = width;
            this.height = height;
        }
    }
}
