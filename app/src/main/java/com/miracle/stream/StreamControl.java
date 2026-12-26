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

        /** 协商完成后主机回报实际视频格式（codec="hevc"|"h264", hdr=true|false）。 */
        default void onVideoFormat(String codec, boolean hdr) {
        }

        /** 视频接收端检测到不可恢复丢帧：解码器应丢弃后续断链 P 帧，等下一个 IDR 帧恢复，杜绝花屏。 */
        default void onVideoLoss() {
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

    /** 请求电脑显示器支持的真实分辨率列表。 */
    default boolean requestDesktopResolutions() {
        return false;
    }

    /** 切换电脑主屏真实分辨率（断开串流自动恢复）。 */
    default boolean setDesktopResolution(int width, int height) {
        return false;
    }

    long audioPackets();

    long videoPackets();

    long videoFrames();

    long videoDropped();
}
