package kr.touchrobot.lab;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.res.Configuration;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ScreenVoiceService extends Service {
    static volatile boolean active;
    private static final int NOTIFICATION = 71;
    private static final String CHANNEL = "external_screen";
    private static final String STOP = "kr.touchrobot.lab.STOP_SCREEN";
    private static final Pattern COMMAND = Pattern.compile(
            "^(?:탭\\s*핀아|탭\\s*핀|혁아)[,\\s]+(.{1,45}?)\\s*(?:눌러(?:\\s*줘|\\s*주세요)?|클릭(?:해\\s*줘|해\\s*주세요)?)[.!?]*$");
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private HandlerThread captureThread;
    private Handler capture;
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private Image latest;
    private VoiceInput voice;
    private RobotLink robot;
    private String pairing;
    private String address;
    private int width;
    private int height;
    private int captureWidth;
    private int captureHeight;
    private boolean preview;
    private boolean busy;
    private long armedAt;
    private volatile boolean ended;

    @Override public IBinder onBind(Intent intent) { return null; }

    @SuppressWarnings("deprecation")
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (active) return START_NOT_STICKY;
        Intent consent = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra("consent", Intent.class)
                : intent.getParcelableExtra("consent");
        var settings = getSharedPreferences("lab", MODE_PRIVATE);
        pairing = settings.getString("robot_pairing", "");
        address = settings.getString("robot_address", "");
        width = intent.getIntExtra("width", 0);
        height = intent.getIntExtra("height", 0);
        preview = intent.getBooleanExtra("preview", true);
        if (consent == null || pairing.isEmpty() || width < 320 || height < width || height > 5000) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            notifications().createNotificationChannel(new NotificationChannel(
                    CHANNEL, "혁 화면 공유", NotificationManager.IMPORTANCE_LOW));
            startForeground(NOTIFICATION, notification("대상 앱을 열고 혁아, 버튼 이름 눌러줘라고 말하세요."),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                            | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            float scale = Math.min(1f, 1800f / height);
            captureWidth = Math.round(width * scale);
            captureHeight = Math.round(height * scale);
            if (captureWidth < 320) {
                throw new IllegalArgumentException("지원하지 않는 화면 비율이에요.");
            }
            captureThread = new HandlerThread("tappin-screen-capture");
            captureThread.start();
            capture = new Handler(captureThread.getLooper());
            projection = getSystemService(MediaProjectionManager.class)
                    .getMediaProjection(android.app.Activity.RESULT_OK, consent);
            if (projection == null) throw new IllegalStateException("화면 공유 권한이 필요해요.");
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { stopSelf(); }
                @Override public void onCapturedContentResize(int screenWidth, int screenHeight) {
                    if (screenWidth != width || screenHeight != height) stopSelf();
                }
            }, main);
            reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 3);
            reader.setOnImageAvailableListener(this::keepLatest, capture);
            display = projection.createVirtualDisplay("TapPin", captureWidth, captureHeight,
                    getResources().getDisplayMetrics().densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, capture);
            if (display == null) throw new IllegalStateException("공유 화면을 만들 수 없어요.");
            robot = new RobotLink(this);
            armedAt = SystemClock.elapsedRealtime() + 2500;
            active = true;
            voice = new VoiceInput(this, new VoiceInput.Callbacks() {
                @Override public void ready() {}
                @Override public void heard(VoiceCommand.Match match) {}
                @Override public void failed(String message) { announce(message); }
            }, this::heard);
            voice.start();
        } catch (IllegalArgumentException | IllegalStateException | SecurityException error) {
            Toast.makeText(this, "화면 공유를 시작하지 못했어요. 공유 및 마이크 권한을 확인해 주세요.",
                    Toast.LENGTH_LONG).show();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void keepLatest(ImageReader source) {
        Image image = source.acquireLatestImage();
        if (image == null) return;
        if (latest != null) latest.close();
        latest = image;
    }

    private void heard(String phrase) {
        if (ended || busy || SystemClock.elapsedRealtime() < armedAt) return;
        Matcher match = COMMAND.matcher(phrase.trim());
        if (!match.matches()) return;
        String label = match.group(1).trim();
        if (label.isEmpty()) return;
        busy = true;
        announce("찾는 중 · " + label);
        capture.post(() -> captureCommand(label));
    }

    private void captureCommand(String label) {
        if (ended) return;
        if (latest == null) {
            complete("공유 중인 화면이 아직 없어요.");
            return;
        }
        Bitmap frame = null;
        try {
            Image.Plane plane = latest.getPlanes()[0];
            int rowBytes = captureWidth * 4;
            ByteBuffer input = plane.getBuffer();
            ByteBuffer pixels = ByteBuffer.allocate(rowBytes * captureHeight);
            for (int row = 0; row < captureHeight; row++) {
                int start = row * plane.getRowStride();
                input.limit(input.capacity()).position(start).limit(start + rowBytes);
                pixels.put(input);
            }
            frame = Bitmap.createBitmap(captureWidth, captureHeight, Bitmap.Config.ARGB_8888);
            frame.copyPixelsFromBuffer(pixels.rewind());
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
            if (!frame.compress(Bitmap.CompressFormat.JPEG, 80, jpeg)) {
                complete("화면 이미지를 만들지 못했어요.");
                return;
            }
            byte[] bytes = jpeg.toByteArray();
            if (bytes.length > 540_000) {
                complete("화면 이미지가 너무 커서 보낼 수 없어요.");
                return;
            }
            network.submit(() -> send(label, bytes));
        } catch (RuntimeException error) {
            complete("공유 화면을 읽지 못했어요.");
        } finally {
            if (frame != null) frame.recycle();
        }
    }

    private void send(String label, byte[] jpeg) {
        if (ended) return;
        try {
            JSONObject body = new JSONObject().put("label", label).put("preview", preview)
                    .put("display_size", new JSONArray().put(width).put(height))
                    .put("frame", encrypt(jpeg, pairing));
            if (ended) return;
            JSONObject result = robot.screenCommand(address, pairing, body);
            String note = result.optString("status").equals("screen_tap_accepted")
                    ? "실물 탭 요청 접수 · " + label
                    : "찾았어요 · " + label + " " + result.optString("screen_px");
            complete(note);
        } catch (Exception error) {
            complete(error.getMessage() == null ? "맥 화면 명령을 확인해 주세요." : error.getMessage());
        }
    }

    private static String encrypt(byte[] jpeg, String pairing) throws Exception {
        byte[] key = MessageDigest.getInstance("SHA-256")
                .digest(("tappin-screen-v1\n" + pairing).getBytes(StandardCharsets.UTF_8));
        byte[] nonce = new byte[12];
        new SecureRandom().nextBytes(nonce);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        byte[] encrypted = cipher.doFinal(jpeg);
        ByteArrayOutputStream sealed = new ByteArrayOutputStream();
        sealed.write(nonce);
        sealed.write(encrypted);
        return Base64.encodeToString(sealed.toByteArray(), Base64.NO_WRAP);
    }

    private void complete(String message) {
        main.post(() -> {
            if (ended) return;
            busy = false;
            announce(message);
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        });
    }

    private NotificationManager notifications() { return getSystemService(NotificationManager.class); }

    private void announce(String message) {
        if (!ended && active) notifications().notify(NOTIFICATION, notification(message));
    }

    private Notification notification(String message) {
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, ScreenVoiceService.class).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent lab = PendingIntent.getActivity(this, 0, new Intent(this, LabActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(preview ? "혁 · 화면 인식 확인" : "혁 · 다른 앱 실물 탭")
                .setContentText(message).setStyle(new Notification.BigTextStyle().bigText(message))
                .setOngoing(true).setContentIntent(lab)
                .addAction(new Notification.Action.Builder(null, "화면 공유 종료", stop).build())
                .build();
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (config.orientation != Configuration.ORIENTATION_PORTRAIT) stopSelf();
    }

    @Override public void onDestroy() {
        ended = true;
        active = false;
        if (voice != null) voice.stop();
        if (projection != null) projection.stop();
        if (display != null) display.release();
        if (capture != null) {
            capture.post(() -> {
                if (latest != null) latest.close();
                if (reader != null) reader.close();
                captureThread.quitSafely();
            });
        }
        network.shutdownNow();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
