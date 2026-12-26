package com.miracle.stream;

import java.lang.reflect.Method;

/** Pure JVM checks. Run with assertions enabled and android.jar on the classpath. */
public final class ClientRegression {
    private static void positions() {
        PointerPosition p = new PointerPosition();
        p.fit(2340, 1080, 1920, 1080);
        p.move(117, -54, 1170, 540, 1);
        assert p.wireX() == 600000 && p.wireY() == 400000;
        p.move(10000, 0, 1170, 540, 1);
        assert Math.abs(p.x * 2340 - 2130) < 0.001;
        p.move(-1, 0, 1170, 540, 1);
        assert Math.abs(p.x * 2340 - 2128) < 0.001;
        p.move(-10000, 0, 1170, 540, 1);
        assert Math.abs(p.x * 2340 - 210) < 0.001;
        p.fit(1920, 1080, 2560, 1080);
        p.set(0, 1);
        assert p.wireX() == 0 && p.wireY() == 875000;
        p.set(0.5, 0.5);
        for (int i = 0; i < 100; i++) p.move(0.25, -0.125, 1000, 500, 1);
        assert p.wireX() == 525000 && p.wireY() == 475000;
    }

    private static VideoReceiver receiver() {
        return new VideoReceiver("localhost", 48991, message -> {}, new VideoReceiver.Callback() {
            public void onLoss() {}
            public void onFrame(byte[] data, long index, boolean key) {}
        });
    }

    private static void packet(VideoReceiver receiver, int id, int index, int count, int flags)
            throws Exception {
        byte[] data = new byte[28];
        data[0] = 'M';
        data[1] = 'V';
        data[2] = Protocol.VERSION;
        data[3] = (byte) flags;
        Protocol.putLe32(data, 4, 42);
        Protocol.putLe32(data, 8, id);
        Protocol.putLe16(data, 12, index);
        Protocol.putLe16(data, 14, count);
        Protocol.putLe16(data, 20, 4);
        Method m = VideoReceiver.class.getDeclaredMethod("onPacket", byte[].class, int.class, int.class);
        m.setAccessible(true);
        m.invoke(receiver, data, 0, data.length);
    }

    public static void main(String[] args) throws Exception {
        if (!ClientRegression.class.desiredAssertionStatus()) throw new AssertionError("Enable -ea");
        positions();
        assert new ControlEndpoint("pc.local").port == 48990;
        assert new ControlEndpoint("example.org:12345").port == 12345;
        assert new ControlEndpoint("[::1]:12345").host.equals("::1");
        assert new ControlEndpoint("2001:db8::1").host.equals("2001:db8::1");
        assert HelperClient.looksLan("192.168.1.3:5010");

        VideoReceiver v = receiver();
        packet(v, 1, 0, 1, 1);
        packet(v, 2, 0, 3, 0);
        packet(v, 3, 0, 1, 1);
        assert v.framesDropped == 1 && v.framesComplete == 2;

        v = receiver();
        packet(v, 1, 0, 1, 1);
        packet(v, 2, 0, 2, 0);
        packet(v, 3, 0, 2, 0);
        packet(v, 3, 1, 2, 0);
        packet(v, 3, 0, 2, Protocol.FLAG_PARITY);
        packet(v, 2, 1, 2, 0);
        packet(v, 4, 0, 1, 0);
        assert v.framesDropped == 0 && v.framesComplete == 4;
        System.out.println("Pointer, endpoint and packet checks passed.");
    }
}
