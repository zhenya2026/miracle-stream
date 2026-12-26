package com.miracle.stream;

/** One address parser for pairing, streaming and helper connections. */
final class ControlEndpoint {
    final String host;
    final int port;

    ControlEndpoint(String input) {
        String value = input == null ? "" : input.trim();
        int end = value.startsWith("[") ? value.indexOf(']') : -1;
        int colon = value.lastIndexOf(':');
        int number = Protocol.TCP_CONTROL_PORT;
        if (colon > 0 && (end >= 0 ? colon == end + 1 : value.indexOf(':') == colon)) {
            try {
                number = Integer.parseInt(value.substring(colon + 1));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("控制端口必须为数字");
            }
            if (number < 1 || number > 65535) throw new IllegalArgumentException("控制端口应为 1 至 65535");
            value = value.substring(0, colon);
        }
        host = end >= 0 && end == value.length() - 1 ? value.substring(1, end) : value;
        port = number;
    }
}
