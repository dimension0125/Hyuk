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
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public final class LabActivity extends Activity {
    private static final int BACKGROUND = 0xfff5f6ee;
    private static final int PANEL = 0xffffffff;
    private static final int BORDER = 0xffdbe1d7;
    private static final int INK = 0xff172b22;
    private static final int MUTED = 0xff55685e;
    private static final int ACCENT = 0xffd6ed80;
    private static final int DEEP_GREEN = 0xff183b2f;
    private static final int SUCCESS = 0xff226044;
    private static final int WARNING = 0xff8b4827;
    private static final int EXPORT = 1;
    private static final int MICROPHONE = 2;

    private final TextView[] choices = new TextView[TouchBoard.IDS.length];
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
        voiceEnabled = settings.getBoolean("voice_enabled", false);
        voice = new VoiceInput(this, new VoiceInput.Callbacks() {
            @Override public void ready() {
                if (restoringVoice) {
                    restoringVoice = false;
                    updateVoiceControls(null);
                }
            }

            @Override public void heard(String phrase) {
                acceptVoice(phrase);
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
        super.onDestroy();
    }

    private void render() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BACKGROUND);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left + dp(18), safe.top + dp(8),
                    safe.right + dp(18), safe.bottom + dp(8));
            return insets;
        });
        setContentView(root);
        root.requestApplyInsets();

        LinearLayout header = row();
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.brand_mark);
        logo.setBackground(surface(DEEP_GREEN, DEEP_GREEN, dp(13)));
        logo.setPadding(dp(7), dp(7), dp(7), dp(7));
        header.addView(logo, new LinearLayout.LayoutParams(dp(38), dp(38)));
        TextView title = text(getString(R.string.app_name), 25, INK, true);
        title.setAccessibilityHeading(true);
        LinearLayout.LayoutParams titleSize = new LinearLayout.LayoutParams(0, -2, 1);
        titleSize.setMarginStart(dp(9));
        header.addView(title, titleSize);

        TextView connect = action("로봇 연결", false, this::configureRobot);
        connect.setPadding(dp(13), 0, dp(13), 0);
        header.addView(connect, new LinearLayout.LayoutParams(-2, dp(48)));
        root.addView(header, fullWidth());
        gap(root, 10);

        LinearLayout nav = row();
        nav.setPadding(dp(3), dp(3), dp(3), dp(3));
        int track = 0xffe8ece2;
        nav.setBackground(surface(track, track, dp(17)));
        TextView experiment = action("터치 실험", false, () -> openTab(false));
        TextView history = action("기록", false, () -> openTab(true));
        styleTab(experiment, !showHistory, track);
        styleTab(history, showHistory, track);
        addWeighted(nav, experiment, 44, 4);
        addWeighted(nav, history, 44, 0);
        root.addView(nav, fullWidth());
        gap(root, 12);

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
        LinearLayout voiceCard = row();
        voiceCard.setPadding(dp(13), dp(6), dp(6), dp(6));
        voiceCard.setBackground(surface(DEEP_GREEN, DEEP_GREEN, dp(18)));
        LinearLayout voiceCopy = new LinearLayout(this);
        voiceCopy.setOrientation(LinearLayout.VERTICAL);
        voiceCopy.addView(text("음성 제어", 15, 0xffffffff, true), fullWidth());
        voiceStatus = text("", 12, 0xffc9ddcf, false);
        voiceStatus.setMaxLines(2);
        voiceStatus.setEllipsize(TextUtils.TruncateAt.END);
        voiceStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        voiceCopy.addView(voiceStatus, fullWidth());
        LinearLayout.LayoutParams voiceCopySize = new LinearLayout.LayoutParams(0, -2, 1);
        voiceCopySize.setMarginEnd(dp(8));
        voiceCard.addView(voiceCopy, voiceCopySize);

        voiceButton = action("", true, this::toggleVoice);
        voiceButton.setPadding(dp(12), 0, dp(12), 0);
        voiceCard.addView(voiceButton, new LinearLayout.LayoutParams(-2, dp(48)));
        root.addView(voiceCard, fullWidth());
        updateVoiceControls(null);
        gap(root, 12);

        LinearLayout summary = row();
        TextView targetLabel = text("목표 색상", 15, INK, true);
        targetLabel.setAccessibilityHeading(true);
        summary.addView(targetLabel, new LinearLayout.LayoutParams(0, -2, 1));
        countLabel = text("", 12, MUTED, true);
        summary.addView(countLabel, new LinearLayout.LayoutParams(-2, -2));
        root.addView(summary, fullWidth());
        updateCounts();
        gap(root, 5);

        LinearLayout targets = row();
        for (int i = 0; i < choices.length; i++) {
            final int color = i;
            choices[i] = action(TouchBoard.NAMES[i], false, () -> selectTarget(color));
            addWeighted(targets, choices[i], 48, i == choices.length - 1 ? 0 : 6);
        }
        root.addView(targets, fullWidth());
        updateChoices();
        gap(root, 8);

        board = new TouchBoard(this, layout, this::registerTouch);
        root.addView(board, new LinearLayout.LayoutParams(-1, 0, 1));
        gap(root, 8);

        LinearLayout result = new LinearLayout(this);
        result.setOrientation(LinearLayout.VERTICAL);
        result.setBackground(surface(PANEL, BORDER, dp(16)));
        result.setPadding(dp(12), dp(7), dp(12), dp(7));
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
        addWeighted(options, action("배치 변경", false, this::rotateLayout), 48, 6);
        addWeighted(options, action("좌표 복사", false, this::copyGeometry), 48, 6);
        addWeighted(options, action("미입력 기록", false, this::registerMissing), 48, 0);
        root.addView(options, fullWidth());
    }

    private void styleTab(TextView tab, boolean selected, int track) {
        tab.setSelected(selected);
        tab.setTextColor(selected ? INK : MUTED);
        tab.setBackground(buttonSurface(selected ? PANEL : track, selected ? BORDER : track, INK));
    }

    private void updateCounts() {
        int[] count = trials.counts();
        countLabel.setText("성공 " + count[1] + " / " + count[0] + "회");
    }

    private void updateChoices() {
        for (int i = 0; i < choices.length; i++) {
            boolean selected = i == expected;
            int color = TouchBoard.COLORS[i];
            choices[i].setText(selected ? "✓  " + TouchBoard.NAMES[i] : TouchBoard.NAMES[i]);
            choices[i].setTextColor(INK);
            choices[i].setSelected(selected);
            choices[i].setBackground(buttonSurface(selected ? color : PANEL,
                    selected ? color : BORDER, INK));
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
        voiceButton.setTextColor(active ? 0xffffffff : INK);
        voiceButton.setBackground(buttonSurface(active ? 0xff284b3d : ACCENT,
                active ? 0xff668774 : ACCENT, active ? 0xffffffff : INK));
        String status = active ? "음성 명령 대기 중" : permitted
                ? "호출어 대기 · 하이 탭핀" : "색을 말해서 목표를 선택해요";
        voiceStatus.setText(message == null ? status : message);
    }

    private void acceptVoice(String phrase) {
        int command = VoiceCommand.parse(phrase);
        if (command == VoiceCommand.WAKE) {
            setVoiceEnabled(true);
            updateVoiceControls("음성 모드 켜짐 · 버튼 색을 말해 주세요");
            return;
        }
        if (!voiceEnabled) return;
        if (command == VoiceCommand.STOP) {
            setVoiceEnabled(false);
            return;
        }
        if (command == VoiceCommand.UNKNOWN) {
            updateVoiceControls(TextUtils.isEmpty(phrase) ? "음성을 알아듣지 못했어요"
                    : "인식 “" + phrase + "” · 색 이름 하나를 말해 주세요");
            speakFeedback("잘 못 알아들었어요. 버튼 색을 다시 말해 주세요.");
            return;
        }
        if (sendingRobotCommand || configuringRobot || !resumed || showHistory) return;
        selectTarget(command);
        resultTitle.setText(TouchBoard.NAMES[command] + " 버튼 선택됨");
        updateVoiceControls("인식 “" + phrase + "”");
        sendRobotCommand(command);
    }

    private void configureRobot() {
        configuringRobot = true;
        syncVoice();
        EditText address = new EditText(this);
        address.setSingleLine();
        address.setHint("192.168.0.10:8765");
        address.setText(settings.getString("robot_address", ""));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("노트북 연결")
                .setMessage("같은 Wi-Fi의 노트북 IP와 포트를 입력하세요. 비워 두면 앱에서 색만 선택합니다.")
                .setView(address)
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
            settings.edit().putString("robot_address", value).apply();
            updateVoiceControls(value.isEmpty() ? "로봇 연결 해제" : "로봇 주소 저장됨");
            dialog.dismiss();
        });
    }

    private void sendRobotCommand(int command) {
        String address = settings.getString("robot_address", "");
        if (address.isEmpty()) return;
        String target = TouchBoard.IDS[command];
        sendingRobotCommand = true;
        updateVoiceControls("노트북으로 " + TouchBoard.NAMES[command] + " 명령 전송 중");
        syncVoice();
        new Thread(() -> {
            String message;
            try {
                RobotLink.send(address, target);
                message = "노트북 응답 받음 · 실제 터치 대기";
            } catch (IOException | IllegalArgumentException error) {
                message = "명령 전송 실패 · 주소와 노트북 서버 확인";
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
        beginTrial();
        boolean hit = outcome.equals("hit");
        if (x == null) board.clearMarker(); else board.mark(x, y, hit);
        resultTitle.setText(status(outcome) + " · 목표 " + TouchBoard.NAMES[expected]);
        resultTitle.setTextColor(hit ? SUCCESS : WARNING);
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
        LinearLayout summary = row();
        addWeighted(summary, statistic("전체 시도", count[0], PANEL), 76, 8);
        addWeighted(summary, statistic("성공", count[1], 0xffe5f0d0), 76, 0);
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
            TextView empty = text("터치 실험을 하면 여기에 기록이 쌓여요.", 15, MUTED, false);
            empty.setPadding(dp(16), dp(18), dp(16), dp(18));
            empty.setBackground(surface(PANEL, BORDER, dp(16)));
            list.addView(empty, fullWidth());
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
                    item[3].equals("hit") ? SUCCESS : WARNING, true));
            String detail = "입력 " + colorName(item[2]);
            if (item[4] != null) detail += String.format(Locale.US,
                    " · 중심 거리 %.1f px", Double.parseDouble(item[4]));
            card.addView(text(detail, 14, INK, false));
            card.addView(text(format.format(new Date(Long.parseLong(item[0]))), 12, MUTED, false));
            list.addView(card, fullWidth());
            gap(list, 7);
        }
    }

    private LinearLayout statistic(String label, int count, int color) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), 0, dp(14), 0);
        card.setBackground(surface(color, BORDER, dp(16)));
        card.addView(text(label, 12, MUTED, true));
        card.addView(text(count + "회", 23, INK, true));
        return card;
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
        TextView view = text(name, 14, INK, true);
        view.setGravity(Gravity.CENTER);
        view.setBackground(buttonSurface(primary ? ACCENT : PANEL, primary ? ACCENT : BORDER,
                INK));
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
                surface(fill, stroke, dp(13)), null);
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
