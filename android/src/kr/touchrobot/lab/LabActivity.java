package kr.touchrobot.lab;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteException;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class LabActivity extends Activity {
    private static final int BACKGROUND = 0xff10141b;
    private static final int PANEL = 0xff1b2431;
    private static final int BORDER = 0xff344356;
    private static final int INK = 0xffedf5ff;
    private static final int MUTED = 0xffb0bace;
    private static final int ACCENT = 0xffb6e7ff;
    private static final int EXPORT = 1;
    private static final int MICROPHONE = 2;
    private static final int SCREEN_CAPTURE = 3;
    private static final int SCREEN_MIC = 4;
    private static final int SCREEN_NOTIFICATIONS = 5;
    private boolean screenPreview;

    private final TextView[] choices = new TextView[TouchBoard.IDS.length];
    private final ExecutorService monitorNetwork = Executors.newSingleThreadExecutor();
    private String monitorLayoutKey;
    private LinearLayout root;
    private TouchBoard board;
    private TextView resultTitle;
    private TextView resultDetail;
    private TextView countLabel;
    private TextView voiceButton;
    private TextView voiceStatus;
    private VoiceInput voice;
    private SpokenFeedback feedback;
    private boolean voiceEnabled;
    private boolean resumed;
    private boolean restoringVoice;
    private boolean configuringRobot;
    private boolean sendingRobotCommand;
    private SharedPreferences settings;
    private RobotLink robot;
    private TrialStore trials;
    private int expected;
    private int layout;
    private boolean showHistory;
    private String trialId;
    private float density;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        density = getResources().getDisplayMetrics().density;
        settings = getSharedPreferences("lab", MODE_PRIVATE);
        trials = new TrialStore(this);
        robot = new RobotLink(this);
        voiceEnabled = settings.getBoolean("voice_enabled", false);
        voice = new VoiceInput(this, new VoiceInput.Callbacks() {
            @Override public void ready() {
                if (restoringVoice) {
                    restoringVoice = false;
                    updateVoiceControls(null);
                }
            }

            @Override public void heard(VoiceCommand.Match match) {
                acceptVoice(match);
            }

            @Override public void failed(String message) {
                restoringVoice = true;
                updateVoiceControls(message);
            }
        });
        feedback = new SpokenFeedback(this, this::syncVoice);
        expected = settings.getInt("target", 0);
        layout = settings.getInt("layout", 0);
        trialId = settings.getString("trial_id", UUID.randomUUID().toString());
        if (trials.contains(trialId)) trialId = UUID.randomUUID().toString();
        persistSetup();
        showHistory = saved != null && saved.getBoolean("history");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setNavigationBarContrastEnforced(false);
        render();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        syncVoice();
        monitorLayoutKey = null;
        syncMonitorLayout();
    }

    @Override protected void onPause() {
        resumed = false;
        feedback.cancel();
        voice.stop();
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("history", showHistory);
        super.onSaveInstanceState(state);
    }

    @Override protected void onDestroy() {
        feedback.close();
        trials.close();
        monitorNetwork.shutdown();
        super.onDestroy();
    }

    private void render() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BACKGROUND);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left + dp(16), safe.top + dp(8),
                    safe.right + dp(16), safe.bottom + dp(8));
            return insets;
        });
        setContentView(root);
        root.requestApplyInsets();

        LinearLayout nav = row();
        addWeighted(nav, action("실험", !showHistory, () -> openTab(false)), 44, 8);
        addWeighted(nav, action("기록", showHistory, () -> openTab(true)), 44, 8);
        addWeighted(nav, action("로봇 연결", false, this::configureRobot), 44, 6);
        addWeighted(nav, action("다른 앱", false, this::configureScreenVoice), 44, 0);
        root.addView(nav, fullWidth());
        gap(root, 13);

        TextView title = text(showHistory ? "실험 기록" : "터치 로봇 실험실", 25, INK, true);
        root.addView(title, fullWidth());
        gap(root, 6);
        if (showHistory) renderHistory(); else renderExperiment();
        syncVoice();
    }

    private void openTab(boolean history) {
        if (showHistory == history) return;
        showHistory = history;
        if (history) feedback.cancel();
        render();
    }

    private void renderExperiment() {
        LinearLayout summary = row();
        voiceStatus = text("", 13, MUTED, true);
        voiceStatus.setSingleLine();
        voiceStatus.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams statusSize = new LinearLayout.LayoutParams(0, dp(23), 1);
        statusSize.setMarginEnd(dp(8));
        summary.addView(voiceStatus, statusSize);
        countLabel = text("", 13, ACCENT, true);
        summary.addView(countLabel, new LinearLayout.LayoutParams(-2, dp(23)));
        root.addView(summary, fullWidth());
        updateCounts();

        LinearLayout targets = row();
        for (int i = 0; i < choices.length; i++) {
            final int color = i;
            choices[i] = action(TouchBoard.NAMES[i], false, () -> selectTarget(color));
            addWeighted(targets, choices[i], 46, 6);
        }
        voiceButton = action("", false, this::toggleVoice);
        addWeighted(targets, voiceButton, 46, 0);
        root.addView(targets, fullWidth());
        updateChoices();
        updateVoiceControls(null);
        gap(root, 9);

        board = new TouchBoard(this, layout, this::registerTouch, this::syncMonitorLayout);
        root.addView(board, new LinearLayout.LayoutParams(-1, 0, 1));
        gap(root, 8);

        LinearLayout result = new LinearLayout(this);
        result.setOrientation(LinearLayout.VERTICAL);
        result.setBackground(surface(PANEL, BORDER, dp(12)));
        result.setPadding(dp(12), dp(5), dp(12), dp(5));
        resultTitle = text("", 14, INK, true);
        resultTitle.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        resultDetail = text("", 12, MUTED, false);
        resultTitle.setSingleLine();
        resultDetail.setSingleLine();
        resultTitle.setEllipsize(TextUtils.TruncateAt.END);
        resultDetail.setEllipsize(TextUtils.TruncateAt.END);
        result.addView(resultTitle, fullWidth());
        result.addView(resultDetail, fullWidth());
        root.addView(result, fullWidth());
        showWaiting();
        gap(root, 7);

        LinearLayout options = row();
        addWeighted(options, action("배치 변경", false, this::rotateLayout), 44, 6);
        addWeighted(options, action("좌표 복사", false, this::copyGeometry), 44, 6);
        addWeighted(options, action("미입력 기록", false, this::registerMissing), 44, 0);
        root.addView(options, fullWidth());
    }

    private void updateCounts() {
        int[] count = trials.counts();
        countLabel.setText("성공 " + count[1] + " / " + count[0] + "회");
    }

    private void updateChoices() {
        for (int i = 0; i < choices.length; i++) {
            boolean selected = i == expected;
            int color = TouchBoard.COLORS[i];
            choices[i].setTextColor(selected ? BACKGROUND : color);
            choices[i].setSelected(selected);
            choices[i].setBackground(buttonSurface(selected ? color : PANEL,
                    selected ? color : BORDER, selected ? BACKGROUND : INK));
        }
    }

    private void showWaiting() {
        resultTitle.setText(TouchBoard.NAMES[expected] + " 버튼 대기 중");
        resultTitle.setTextColor(INK);
        resultDetail.setText("격자 왼쪽 위가 (0, 0) · 단위 px");
    }

    private void selectTarget(int index) {
        if (expected != index) {
            expected = index;
            beginTrial();
        }
        board.clearMarker();
        updateChoices();
        showWaiting();
    }

    private void rotateLayout() {
        board.rotate();
        layout = board.layoutIndex();
        beginTrial();
        showWaiting();
    }

    private boolean microphoneAllowed() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void toggleVoice() {
        if (voiceEnabled && microphoneAllowed()) {
            setVoiceEnabled(false);
        } else if (microphoneAllowed()) {
            setVoiceEnabled(true);
        } else {
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, MICROPHONE);
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request == SCREEN_MIC || request == SCREEN_NOTIFICATIONS) {
            if (microphoneAllowed()) startScreenCapture(screenPreview);
            else toast("마이크 권한이 필요해요.");
            return;
        }
        if (request != MICROPHONE) return;
        if (microphoneAllowed()) {
            setVoiceEnabled(true);
        } else {
            updateVoiceControls("음성을 사용하려면 마이크 권한을 허용해 주세요");
        }
    }

    private void setVoiceEnabled(boolean enabled) {
        voiceEnabled = enabled;
        if (!enabled) feedback.cancel();
        settings.edit().putBoolean("voice_enabled", enabled).apply();
        updateVoiceControls(null);
        syncVoice();
    }

    private void syncVoice() {
        if (resumed && !showHistory && !configuringRobot && !sendingRobotCommand
                && !ScreenVoiceService.active
                && microphoneAllowed() && !feedback.busy()) {
            voice.start();
        } else {
            voice.stop();
        }
    }

    private void updateVoiceControls(String message) {
        if (showHistory || voiceStatus == null) return;
        boolean permitted = microphoneAllowed();
        boolean active = voiceEnabled && permitted;
        voiceButton.setText(active ? "명령 끄기" : permitted ? "명령 켜기" : "음성 켜기");
        voiceButton.setSelected(active);
        voiceButton.setTextColor(active ? BACKGROUND : INK);
        voiceButton.setBackground(buttonSurface(active ? ACCENT : PANEL,
                active ? ACCENT : BORDER, active ? BACKGROUND : INK));
        String status = active ? "음성 명령 대기 중" : permitted
                ? "호출어 대기 중 · 혁아 / 하이 혁" : "누를 목표 선택";
        voiceStatus.setText(message == null ? status : message);
    }

    private void acceptVoice(VoiceCommand.Match match) {
        int command = match.command();
        String phrase = match.phrase();
        if (command == VoiceCommand.WAKE) {
            setVoiceEnabled(true);
            updateVoiceControls("음성 모드 켜짐 · 버튼 색을 말해 주세요");
            return;
        }
        if (!voiceEnabled && !match.addressed()) return;
        if (command == VoiceCommand.STOP) {
            setVoiceEnabled(false);
            return;
        }
        if (command == VoiceCommand.AMBIGUOUS) {
            updateVoiceControls("명령이 여러 가지로 들렸어요 · 한 가지만 다시 말해 주세요");
            speakFeedback("한 가지 명령만 다시 말해 주세요.");
            return;
        }
        if (command == VoiceCommand.UNKNOWN) {
            updateVoiceControls(TextUtils.isEmpty(phrase) ? "음성을 알아듣지 못했어요"
                    : "인식 “" + phrase + "” · 버튼 색이나 원점 복귀를 말해 주세요");
            speakFeedback("버튼 색이나 원점 복귀를 다시 말해 주세요.");
            return;
        }
        if (sendingRobotCommand || configuringRobot || !resumed || showHistory) return;
        if (!voiceEnabled) setVoiceEnabled(true);
        if (command == VoiceCommand.HOME) {
            sendRobotCommand(command);
            return;
        }
        selectTarget(command);
        resultTitle.setText(TouchBoard.NAMES[command] + " 버튼 선택됨");
        updateVoiceControls("인식 “" + phrase + "”");
        sendRobotCommand(command);
    }

    private void configureScreenVoice() {
        if (ScreenVoiceService.active) {
            stopService(new Intent(this, ScreenVoiceService.class));
            toast("화면 공유와 음성 감지를 종료했어요.");
            return;
        }
        if (settings.getString("robot_pairing", "").isEmpty()) {
            toast("로봇 연결에서 맥 연결 코드를 먼저 저장해 주세요.");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("다른 앱 버튼 찾기")
                .setMessage("전체 화면 공유를 허용하고 누를 앱을 열어 주세요. "
                        + "그다음 ‘혁아 저장 눌러줘’처럼 화면에 적힌 이름을 말하세요.")
                .setNeutralButton("취소", null)
                .setNegativeButton("인식만 확인", (dialog, which) -> startScreenCapture(true))
                .setPositiveButton("실물 탭", (dialog, which) -> startScreenCapture(false))
                .show();
    }

    private void startScreenCapture(boolean preview) {
        screenPreview = preview;
        if (!microphoneAllowed()) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, SCREEN_MIC);
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !settings.getBoolean("screen_notification_asked", false)) {
            settings.edit().putBoolean("screen_notification_asked", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, SCREEN_NOTIFICATIONS);
            return;
        }
        var manager = getSystemService(android.media.projection.MediaProjectionManager.class);
        Intent request = android.os.Build.VERSION.SDK_INT >= 34
                ? manager.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig
                        .createConfigForDefaultDisplay())
                : manager.createScreenCaptureIntent();
        startActivityForResult(request, SCREEN_CAPTURE);
    }

    private void configureRobot() {
        configuringRobot = true;
        syncVoice();
        EditText address = new EditText(this);
        address.setSingleLine();
        address.setHint("수동 주소 (선택) · 192.168.0.10:8768");
        address.setText(settings.getString("robot_address", ""));
        EditText pairing = new EditText(this);
        pairing.setSingleLine();
        pairing.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pairing.setHint("맥 연결 코드");
        pairing.setText(settings.getString("robot_pairing", ""));
        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(dp(24), 0, dp(24), 0);
        fields.addView(pairing);
        fields.addView(address);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("노트북 연결")
                .setMessage("같은 Wi-Fi에서 맥을 자동으로 찾아요. 처음 한 번 맥 연결 코드를 입력하세요.")
                .setView(fields)
                .setNeutralButton("보정 초기화", (ignored, button) -> resetRobotCalibration())
                .setNegativeButton("취소", null)
                .setPositiveButton("저장", null)
                .create();
        dialog.setOnDismissListener(ignored -> {
            configuringRobot = false;
            syncVoice();
        });
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String value = address.getText().toString().trim();
            try {
                if (!value.isEmpty()) RobotLink.endpoint(value);
            } catch (IllegalArgumentException error) {
                address.setError("사설 IPv4 주소:포트 형식으로 입력해 주세요");
                return;
            }
            String key = pairing.getText().toString().trim().toLowerCase(Locale.ROOT);
            if (!key.isEmpty() && !key.matches("[0-9a-f]{32}")) {
                pairing.setError("맥에 표시된 32자리 연결 코드를 입력하세요");
                return;
            }
            settings.edit().putString("robot_address", value).putString("robot_pairing", key).apply();
            monitorLayoutKey = null;
            syncMonitorLayout();
            updateVoiceControls(value.isEmpty() && key.isEmpty() ? "로봇 연결 해제" : "로봇 연결 설정 저장됨");
            dialog.dismiss();
        });
    }

    private void resetRobotCalibration() {
        String pairing = settings.getString("robot_pairing", "");
        if (pairing.isEmpty()) {
            toast("먼저 맥 연결 코드를 저장하세요.");
            return;
        }
        String address = settings.getString("robot_address", "");
        monitorNetwork.execute(() -> {
            try {
                robot.resetCalibration(address, pairing);
                runOnUiThread(() -> toast("터치 보정 기록을 초기화했어요."));
            } catch (IOException | IllegalArgumentException error) {
                runOnUiThread(() -> toast("보정 초기화에 실패했어요. 맥 연결을 확인하세요."));
            }
        });
    }

    private void sendRobotCommand(int command) {
        String address = settings.getString("robot_address", "");
        String pairing = settings.getString("robot_pairing", "");
        if (address.isEmpty() && pairing.isEmpty()) return;
        boolean homing = command == VoiceCommand.HOME;
        String label = homing ? "원점 복귀" : TouchBoard.NAMES[command];
        if (!homing) beginTrial();
        String requestTrial = trialId;
        String geometry = pairing.isEmpty() ? null : robotGeometry();
        sendingRobotCommand = true;
        updateVoiceControls("노트북으로 " + label + " 명령 전송 중");
        syncVoice();
        new Thread(() -> {
            String message;
            try {
                if (homing) robot.home(address, pairing);
                else robot.send(address, pairing, TouchBoard.IDS[command], requestTrial, geometry);
                message = homing ? "원점 복귀 요청 접수" : "노트북 응답 받음 · 실제 터치 대기";
            } catch (IOException | IllegalArgumentException error) {
                message = error.getMessage() == null ? "명령 확인 실패 · 맥 상태 확인" : error.getMessage();
            }
            String status = message;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                sendingRobotCommand = false;
                if (resumed && !showHistory) updateVoiceControls(status);
                syncVoice();
            });
        }, "robot-command").start();
    }

    private void speakFeedback(String message) {
        if (voiceEnabled && resumed && !showHistory) feedback.speak(message, voice::stop);
    }

    private void copyGeometry() {
        if (!board.ready()) return;
        try {
            String json = board.geometry(expected).put("trial_id", trialId).toString();
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            clipboard.setPrimaryClip(ClipData.newPlainText("터치 로봇 좌표", json));
            if (android.os.Build.VERSION.SDK_INT < 33) toast("버튼과 기준점 좌표를 복사했습니다.");
        } catch (JSONException error) {
            toast("좌표를 복사하지 못했습니다.");
        }
    }

    private void registerTouch(float x, float y, int detected, String rejection, long duration) {
        if (!board.ready()) return;
        String result = rejection;
        if (result == null) {
            result = detected == expected ? "hit" : detected < 0 ? "outside" : "wrong";
        }
        register(result, x, y, detected, duration);
    }

    private void registerMissing() {
        if (board.ready()) register("missing", null, null, -1, null);
    }

    private void register(String outcome, Float x, Float y, int detected, Long duration) {
        float centerX = board.centerX(expected);
        float centerY = board.centerY(expected);
        Double distance = x == null ? null : Math.hypot(x - centerX, y - centerY);
        int[] origin = new int[2];
        board.getLocationOnScreen(origin);
        ContentValues values = new ContentValues();
        values.put("trial_id", trialId);
        values.put("time_ms", System.currentTimeMillis());
        values.put("layout_index", layout);
        values.put("target", TouchBoard.IDS[expected]);
        if (detected >= 0) values.put("detected", TouchBoard.IDS[detected]);
        values.put("result", outcome);
        values.put("x_px", x);
        values.put("y_px", y);
        values.put("target_x_px", centerX);
        values.put("target_y_px", centerY);
        values.put("distance_px", distance);
        values.put("board_left_px", origin[0]);
        values.put("board_top_px", origin[1]);
        values.put("board_width_px", board.getWidth());
        values.put("board_height_px", board.getHeight());
        values.put("contact_ms", duration);
        try {
            trials.add(values);
        } catch (SQLiteException error) {
            toast("터치 기록을 저장하지 못했습니다.");
            return;
        }
        if (x != null && y != null) sendTouchRecord(outcome, detected, x + origin[0], y + origin[1]);
        beginTrial();
        boolean hit = outcome.equals("hit");
        if (x == null) board.clearMarker(); else board.mark(x, y, hit);
        resultTitle.setText(status(outcome) + " · 목표 " + TouchBoard.NAMES[expected]);
        resultTitle.setTextColor(hit ? TouchBoard.COLORS[1] : 0xffffd292);
        resultDetail.setText(x == null ? "화면 입력 없이 종료한 시도" :
                String.format(Locale.US, "입력 (%.1f, %.1f) · 중심 거리 %.1f px", x, y, distance));
        updateCounts();
        switch (outcome) {
            case "hit":
                speakFeedback(TouchBoard.NAMES[expected] + " 버튼을 눌렀어요.");
                break;
            case "wrong":
                speakFeedback(TouchBoard.NAMES[detected] + " 버튼이 눌렸어요. 목표는 "
                        + TouchBoard.NAMES[expected] + "이에요.");
                break;
            case "outside":
                speakFeedback("버튼 바깥이 눌렸어요.");
                break;
            case "missing":
                speakFeedback("화면 터치를 확인하지 못했어요.");
                break;
            default:
                break;
        }
    }

    private void sendTouchRecord(String outcome, int detected, float screenX, float screenY) {
        String address = settings.getString("robot_address", "");
        String pairing = settings.getString("robot_pairing", "");
        if (address.isEmpty() && pairing.isEmpty()) return;
        JSONObject report = new JSONObject();
        try {
            report.put("trial_id", trialId);
            report.put("target", TouchBoard.IDS[expected]);
            report.put("detected", detected < 0 ? JSONObject.NULL : TouchBoard.IDS[detected]);
            report.put("result", outcome);
            report.put("x_px", screenX);
            report.put("y_px", screenY);
            report.put("layout", board.geometry(0));
            android.graphics.Rect display = getWindowManager().getMaximumWindowMetrics().getBounds();
            if (display.width() <= display.height()) {
                report.put("display_size", new org.json.JSONArray()
                        .put(display.width()).put(display.height()));
            }
        } catch (JSONException error) {
            android.util.Log.w("TapPin", "Invalid touch record", error);
            return;
        }
        monitorNetwork.execute(() -> {
            try {
                robot.reportTouch(address, pairing, report);
            } catch (IOException | IllegalArgumentException error) {
                android.util.Log.w("TapPin", "Could not report touch to Mac", error);
            }
        });
    }

    private void syncMonitorLayout() {
        if (!resumed || showHistory || board == null || !board.ready() || monitorNetwork.isShutdown()) return;
        String address = settings.getString("robot_address", "");
        String pairing = settings.getString("robot_pairing", "");
        if (address.isEmpty() && pairing.isEmpty()) return;
        String geometry = robotGeometry();
        if (geometry == null) return;
        String key = address + pairing + geometry;
        if (key.equals(monitorLayoutKey)) return;
        monitorLayoutKey = key;
        monitorNetwork.execute(() -> {
            try {
                robot.reportLayout(address, pairing, geometry);
            } catch (IOException | IllegalArgumentException error) {
                android.util.Log.w("TapPin", "Could not sync board layout to Mac", error);
                runOnUiThread(() -> {
                    if (key.equals(monitorLayoutKey)) monitorLayoutKey = null;
                });
            }
        });
    }

    private String robotGeometry() {
        if (board == null || !board.ready()) return null;
        try {
            return board.geometry(0).toString();
        } catch (JSONException error) {
            android.util.Log.w("TapPin", "Could not read board layout", error);
            return null;
        }
    }

    private void beginTrial() {
        trialId = UUID.randomUUID().toString();
        persistSetup();
    }

    private void persistSetup() {
        settings.edit().putString("trial_id", trialId).putInt("layout", layout)
                .putInt("target", expected).apply();
    }

    private void renderHistory() {
        int[] count = trials.counts();
        TextView summary = text("전체 " + count[0] + "회   ·   성공 " + count[1] + "회", 14, ACCENT, true);
        root.addView(summary, fullWidth());
        gap(root, 10);

        LinearLayout options = row();
        TextView export = action("CSV 저장", true, this::createExport);
        TextView clear = action("기록 지우기", false, this::confirmClear);
        export.setEnabled(count[0] > 0);
        clear.setEnabled(count[0] > 0);
        export.setAlpha(count[0] > 0 ? 1f : 0.55f);
        clear.setAlpha(count[0] > 0 ? 1f : 0.55f);
        addWeighted(options, export, 48, 8);
        addWeighted(options, clear, 48, 0);
        root.addView(options, fullWidth());
        gap(root, 12);

        ScrollView scroll = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        List<String[]> items = trials.recent();
        if (items.isEmpty()) {
            list.addView(text("실험 화면에서 터치를 기록하면 여기에 표시됩니다.", 15, MUTED, false));
            return;
        }
        if (count[0] > items.size()) {
            list.addView(text("최근 40회 · 전체 기록은 CSV에서 확인", 13, MUTED, false));
            gap(list, 8);
        }
        DateFormat format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM);
        for (String[] item : items) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(13), dp(9), dp(13), dp(9));
            card.setBackground(surface(PANEL, BORDER, dp(12)));
            card.addView(text(status(item[3]) + " · 목표 " + colorName(item[1]), 16,
                    item[3].equals("hit") ? TouchBoard.COLORS[1] : 0xffffd292, true));
            String detail = "입력 " + colorName(item[2]);
            if (item[4] != null) detail += String.format(Locale.US,
                    " · 중심 거리 %.1f px", Double.parseDouble(item[4]));
            card.addView(text(detail, 14, INK, false));
            card.addView(text(format.format(new Date(Long.parseLong(item[0]))), 12, MUTED, false));
            list.addView(card, fullWidth());
            gap(list, 7);
        }
    }

    private void confirmClear() {
        new AlertDialog.Builder(this).setTitle("모든 실험 기록을 지울까요?")
                .setMessage("필요한 기록을 CSV로 저장한 뒤 지울 수 있습니다.")
                .setNegativeButton("취소", null)
                .setPositiveButton("지우기", (dialog, which) -> {
                    trials.clear();
                    render();
                }).show();
    }

    private void createExport() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("text/csv")
                .putExtra(Intent.EXTRA_TITLE, "touch-robot-trials.csv");
        try {
            startActivityForResult(intent, EXPORT);
        } catch (ActivityNotFoundException unavailable) {
            toast("CSV를 저장할 파일 앱을 찾을 수 없습니다.");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == SCREEN_CAPTURE) {
            if (result == RESULT_OK && data != null) {
                voice.stop();
                android.graphics.Rect size = getWindowManager().getMaximumWindowMetrics().getBounds();
                startForegroundService(new Intent(this, ScreenVoiceService.class)
                        .putExtra("consent", data)
                        .putExtra("width", size.width()).putExtra("height", size.height())
                        .putExtra("preview", screenPreview));
                toast("혁아, 버튼 이름 눌러줘. 이제 대상 앱을 열어 주세요.");
            }
            return;
        }
        if (result != RESULT_OK || data == null) return;
        if (request == EXPORT && data.getData() != null) {
            try (OutputStream stream = getContentResolver().openOutputStream(data.getData(), "wt")) {
                if (stream == null) throw new IOException("No output stream");
                try (OutputStreamWriter writer = new OutputStreamWriter(stream, StandardCharsets.UTF_8)) {
                    trials.export(writer);
                }
                toast("CSV를 저장했습니다.");
            } catch (IOException | SQLiteException error) {
                toast("CSV를 저장하지 못했습니다.");
            }
        }
    }

    private String status(String key) {
        switch (key) {
            case "hit": return "성공";
            case "wrong": return "다른 버튼";
            case "outside": return "버튼 밖";
            case "missing": return "미입력";
            default: return "끌기 또는 여러 손가락";
        }
    }

    private String colorName(String id) {
        for (int i = 0; i < TouchBoard.IDS.length; i++) {
            if (TouchBoard.IDS[i].equals(id)) return TouchBoard.NAMES[i];
        }
        return "없음";
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private int dp(float value) {
        return Math.round(value * density);
    }

    private TextView text(String content, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(content);
        view.setTextColor(color);
        view.setTextSize(size);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    private TextView action(String name, boolean primary, Runnable listener) {
        TextView view = text(name, 14, primary ? BACKGROUND : INK, true);
        view.setGravity(Gravity.CENTER);
        view.setBackground(buttonSurface(primary ? ACCENT : PANEL, primary ? ACCENT : BORDER,
                primary ? BACKGROUND : INK));
        view.setOnClickListener(clicked -> listener.run());
        view.setFocusable(true);
        view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
        return view;
    }

    private RippleDrawable buttonSurface(int fill, int stroke, int ripple) {
        return new RippleDrawable(ColorStateList.valueOf((ripple & 0x00ffffff) | 0x33000000),
                surface(fill, stroke, dp(10)), null);
    }

    static GradientDrawable surface(int fill, int stroke, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setStroke(1, stroke);
        background.setCornerRadius(radius);
        return background;
    }

    private LinearLayout row() {
        LinearLayout view = new LinearLayout(this);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private LinearLayout.LayoutParams fullWidth() {
        return new LinearLayout.LayoutParams(-1, -2);
    }

    private void addWeighted(LinearLayout row, View view, int height, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(height), 1);
        params.setMarginEnd(dp(margin));
        row.addView(view, params);
    }

    private void gap(LinearLayout container, int height) {
        container.addView(new View(this), new LinearLayout.LayoutParams(-1, dp(height)));
    }
}
