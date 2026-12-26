package com.miracle.stream;

/** Coordinates in the video frame, including the black bars added by FFmpeg.
 * The surface can itself be cropped or stretched. Keep fractional precision
 * until encoding a position so slow movements do not disappear. */
final class PointerPosition {
    static final int UNITS = 1_000_000;
    private double left, top;
    double x = 0.5, y = 0.5;

    void fit(int fw, int fh, int dw, int dh) {
        if (dw <= 0 || dh <= 0 || fw <= 0 || fh <= 0) return;
        double scale = Math.min((double) fw / dw, (double) fh / dh);
        left = Math.max(0, (1 - dw * scale / fw) / 2);
        top = Math.max(0, (1 - dh * scale / fh) / 2);
        set(x, y);
    }

    void set(double fx, double fy) {
        x = Math.max(left, Math.min(1 - left, fx));
        y = Math.max(top, Math.min(1 - top, fy));
    }

    void move(double dx, double dy, int viewW, int viewH, double gain) {
        if (viewW > 0 && viewH > 0) set(x + dx * gain / viewW, y + dy * gain / viewH);
    }

    int wireX() { return (int) Math.round(x * UNITS); }
    int wireY() { return (int) Math.round(y * UNITS); }
}
