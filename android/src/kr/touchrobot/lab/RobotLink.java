package kr.touchrobot.lab;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Set;

final class RobotLink {
    private static final Set<String> COLORS = Set.of("red", "blue", "green");

    static URI endpoint(String address) {
        if (!address.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}:[0-9]{1,5}")) {
            throw new IllegalArgumentException("Expected a private IPv4 address and port");
        }
        String[] parts = address.split(":");
        String[] octets = parts[0].split("\\.");
        int[] ip = new int[4];
        for (int i = 0; i < ip.length; i++) {
            ip[i] = Integer.parseInt(octets[i]);
            if (ip[i] > 255 || !octets[i].equals(Integer.toString(ip[i]))) {
                throw new IllegalArgumentException("Invalid IPv4 address");
            }
        }
        int port = Integer.parseInt(parts[1]);
        boolean privateAddress = ip[0] == 10
                || (ip[0] == 172 && ip[1] >= 16 && ip[1] <= 31)
                || (ip[0] == 192 && ip[1] == 168);
        if (!privateAddress || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Expected a private IPv4 address and port");
        }
        return URI.create("http://" + parts[0] + ":" + port + "/tap");
    }

    static void send(String address, String target) throws IOException {
        if (!COLORS.contains(target)) throw new IllegalArgumentException("Unknown target");
        byte[] body = ("{\"target\":\"" + target + "\"}").getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = (HttpURLConnection) endpoint(address).toURL()
                .openConnection(java.net.Proxy.NO_PROXY);
        try {
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(4000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(body.length);
            try (var output = connection.getOutputStream()) {
                output.write(body);
            }
            if (connection.getResponseCode() != 200) {
                throw new IOException("Robot server rejected command");
            }
        } finally {
            connection.disconnect();
        }
    }

    private RobotLink() {}
}
