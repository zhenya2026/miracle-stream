package com.miracle.stream;

/** 串流会话接口：自研协议实现（StreamSession）。 */
interface StreamControl {
    interface Callback {
        void onStatus(String status);

        void onFrame(byte[] annexB, long frameIndex, boolean containsIdr);

        void onError(String message);

        void onTerminated(String message);

        /** 主机回报光标在串流帧中的分数坐标（虚拟光标对齐用）。 */
        default void onCursorSync(double x01, double y01, int desktopW, int desktopH) {
        }
    }

    void start() throws Exception;

    void stop(boolean cancelSession);

    void mouseMoveRel(int dx, int dy);

    void mouseMoveAbs(int x, int y, int width, int height);

    void mouseButton(boolean down, int button);

    void mouseScroll(int amount);

    void keyEvent(int vkCode, boolean down, int modifiers);

    void keyTap(int vkCode, int modifiers);

    void sendUtf8Text(String text);

    void gamepadState(int buttons, float lx, float ly, float rx, float ry, float lt, float rt);

    void requestIdrThrottled();

    boolean isControlConnected();

    void setMuted(boolean muted);

    /** 实时改帧率/分辨率/码率（0=不变）；不支持返回 false。 */
    default boolean reconfigure(int width, int height, int fps, int bitrateKbps) {
        return false;
    }

    long audioPackets();

    long videoPackets();

    long videoFrames();

    long videoDropped();
}
