package kr.touchrobot.lab;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import android.os.Build;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONException;
import org.json.JSONObject;

final class RobotLink {
    private static final Set<String> COLORS = Set.of("red", "blue", "green");
    private static final String TYPE = "_tappin._tcp.";
    private final NsdManager discovery;
    private final WifiManager wifi;
    private String lastAddress;
    private String lastKey = "";

    RobotLink(Context context) {
        discovery = context.getSystemService(NsdManager.class);
        wifi = context.getApplicationContext().getSystemService(WifiManager.class);
    }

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

    void send(String address, String key, String target, String trialId, String layout) throws IOException {
        if (!COLORS.contains(target)) throw new IllegalArgumentException("Unknown target");
        String body = "{\"target\":" + JSONObject.quote(target) + ",\"trial_id\":" + JSONObject.quote(trialId)
                + (layout == null ? "" : ",\"layout\":" + layout) + "}";
        request(connect(address, key), key, "/tap", body);
    }

    void home(String address, String key) throws IOException {
        request(connect(address, key), key, "/home", "{}");
    }

    void reportTouch(String address, String key, JSONObject report) throws IOException {
        request(connect(address, key), key, "/touch", report.toString());
    }

    void resetCalibration(String address, String key) throws IOException {
        request(connect(address, key), key, "/reset-calibration", "{}");
    }

    void reportLayout(String address, String key, String geometry) throws IOException {
        request(connect(address, key), key, "/layout", geometry);
    }

    private synchronized String connect(String manual, String key) throws IOException {
        if (key.isEmpty()) return manual;
        if (!key.equals(lastKey)) {
            lastAddress = null;
            lastKey = key;
        }
        if (reachable(lastAddress, key)) return lastAddress;
        lastAddress = discover(key);
        if (reachable(lastAddress, key)) return lastAddress;
        if (!manual.equals(lastAddress) && reachable(manual, key)) {
            lastAddress = manual;
            return manual;
        }
        lastAddress = null;
        throw new IOException("등록된 맥을 찾지 못했어요 · 같은 Wi-Fi와 연결 코드 확인");
    }

    private boolean reachable(String address, String key) {
        if (address == null || address.isEmpty()) return false;
        try {
            request(address, key, "/status", null);
            return true;
        } catch (IOException | IllegalArgumentException e) {
            return false;
        }
    }

    private String discover(String key) throws IOException {
        String id;
        try {
            id = hex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.US_ASCII)))
                    .substring(0, 16);
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<String> address = new AtomicReference<>();
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override public void onDiscoveryStarted(String type) {}
            @Override public void onDiscoveryStopped(String type) {}
            @Override public void onStopDiscoveryFailed(String type, int error) {}
            @Override public void onServiceLost(NsdServiceInfo service) {}
            @Override public void onStartDiscoveryFailed(String type, int error) { completed.countDown(); }

            @Override public void onServiceFound(NsdServiceInfo service) {
                if (!service.getServiceName().startsWith("TapPin")) return;
                discovery.resolveService(service, new NsdManager.ResolveListener() {
                    @Override public void onResolveFailed(NsdServiceInfo service, int error) {}
                    @Override public void onServiceResolved(NsdServiceInfo resolved) {
                        byte[] advertised = resolved.getAttributes().get("id");
                        if (!Arrays.equals(id.getBytes(StandardCharsets.US_ASCII), advertised)) return;
                        List<InetAddress> hosts = Build.VERSION.SDK_INT >= 34
                                ? resolved.getHostAddresses() : Collections.singletonList(resolved.getHost());
                        for (InetAddress host : hosts) {
                            if (!(host instanceof Inet4Address)) continue;
                            String candidate = host.getHostAddress() + ":" + resolved.getPort();
                            try {
                                endpoint(candidate);
                            } catch (IllegalArgumentException invalidAddress) {
                                continue;
                            }
                            address.compareAndSet(null, candidate);
                            completed.countDown();
                            return;
                        }
                    }
                });
            }
        };
        WifiManager.MulticastLock multicast = wifi.createMulticastLock("TapPin");
        multicast.acquire();
        boolean started = false;
        try {
            discovery.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, listener);
            started = true;
            completed.await(4, TimeUnit.SECONDS);
            return address.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("맥 검색이 중단됐어요", e);
        } catch (RuntimeException e) {
            return null;
        } finally {
            if (started) {
                try {
                    discovery.stopServiceDiscovery(listener);
                } catch (IllegalArgumentException ignored) {
                    // The system already stopped this discovery.
                }
            }
            multicast.release();
        }
    }

    JSONObject screenCommand(String address, String key, JSONObject body) throws IOException {
        return request(connect(address, key), key, "/screen-command", body.toString());
    }

    private static JSONObject request(String address, String key, String route, String json) throws IOException {
        byte[] body = json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = (HttpURLConnection) endpoint(address).resolve(route).toURL()
                .openConnection(java.net.Proxy.NO_PROXY);
        try {
            connection.setConnectTimeout(1800);
            connection.setReadTimeout(route.equals("/screen-command") ? 12000 : 3000);
            connection.setInstanceFollowRedirects(false);
            String method = json == null ? "GET" : "POST";
            connection.setRequestMethod(method);
            String nonce = UUID.randomUUID().toString().replace("-", "");
            if (!key.isEmpty()) {
                String timestamp = Long.toString(System.currentTimeMillis() / 1000);
                String prefix = method + "\n" + route + "\n" + timestamp + "\n" + nonce + "\n";
                connection.setRequestProperty("X-TapPin-Time", timestamp);
                connection.setRequestProperty("X-TapPin-Nonce", nonce);
                connection.setRequestProperty("X-TapPin-Signature", signature(key, prefix, body));
            }
            if (json != null) {
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(body.length);
                try (var output = connection.getOutputStream()) {
                    output.write(body);
                }
            }
            int code = connection.getResponseCode();
            if (code != 200) {
                if (code == 422) {
                    try (var input = connection.getErrorStream()) {
                        if (input != null) throw new IOException(new JSONObject(responseText(input, 4096))
                                .optString("error", "화면 명령을 처리하지 못했어요"));
                    } catch (JSONException ignored) {
                        // A malformed response still reports the HTTP code.
                    }
                }
                if (code == 409) {
                    String condition = "";
                    try (var input = connection.getErrorStream()) {
                        if (input != null) {
                            String response = responseText(input, 4096);
                            condition = new JSONObject(response).optString("error");
                        }
                    } catch (JSONException ignored) {
                        // Fall back to the server status message.
                    }
                    if ("recovery_required".equals(condition) || "failed".equals(condition)) {
                        throw new IOException("로봇 점검이 필요해요 · 맥에서 원점 상태 확인");
                    }
                    throw new IOException("로봇이 다른 명령을 수행 중이거나 대기 상태예요 · 맥 상태 확인");
                }
                if (code == 403) throw new IOException("맥에서 연결을 거절했어요 · 연결 코드 확인");
                throw new IOException("맥 응답 오류 (" + code + ")");
            }
            if (json == null && !key.isEmpty()) {
                try (var input = connection.getInputStream()) {
                    String response = responseText(input, 32768);
                    String actual = new JSONObject(response).optString("server_proof");
                    String expected = signature(key, "status\n" + nonce, body);
                    if (!MessageDigest.isEqual(actual.getBytes(StandardCharsets.US_ASCII),
                            expected.getBytes(StandardCharsets.US_ASCII))) throw new IOException("맥 확인 실패");
                } catch (JSONException e) {
                    throw new IOException("맥 확인 실패", e);
                }
            }
            if (route.equals("/screen-command")) {
                try (var input = connection.getInputStream()) {
                    return new JSONObject(responseText(input, 8192));
                } catch (JSONException e) {
                    throw new IOException("맥에서 화면 결과를 읽지 못했어요", e);
                }
            }
            return null;
        } finally {
            connection.disconnect();
        }
    }

    private static String responseText(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        while (bytes.size() < limit) {
            int read = input.read(buffer, 0, Math.min(buffer.length, limit - bytes.size()));
            if (read < 0) break;
            bytes.write(buffer, 0, read);
        }
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String signature(String key, String prefix, byte[] body) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
            mac.update(prefix.getBytes(StandardCharsets.US_ASCII));
            return hex(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    private static String hex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] encoded = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            encoded[i * 2] = digits[(bytes[i] & 255) >>> 4];
            encoded[i * 2 + 1] = digits[bytes[i] & 15];
        }
        return new String(encoded);
    }
}
