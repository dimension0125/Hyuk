package kr.touchrobot.lab;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class TouchBoard extends FrameLayout {
    static final String[] IDS = {"blue", "green", "red"};
    static final String[] NAMES = {"파랑", "초록", "빨강"};
    static final int[] COLORS = {0xff9fd0ff, 0xff88ecbd, 0xffffa5a0};

    interface TapListener {
        void tapped(float x, float y, int detected, String rejection, long duration);
    }

    private final float density;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextView[] tiles = new TextView[IDS.length];
    private final float touchSlop;
    private final TapListener listener;
    private final Runnable layoutChanged;
    private int layoutIndex;
    private boolean tracking;
    private boolean moved;
    private boolean multiTouch;
    private float downX;
    private float downY;
    private float markerX = Float.NaN;
    private float markerY;
    private int markerColor;

    TouchBoard(Context context, int layoutIndex, TapListener listener, Runnable layoutChanged) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        this.listener = listener;
        this.layoutChanged = layoutChanged;
        this.layoutIndex = layoutIndex;
        setWillNotDraw(false);
        setClipToOutline(true);
        setBackground(LabActivity.surface(0xff151c27, 0xff344356, dp(18)));
        for (int i = 0; i < tiles.length; i++) {
            TextView tile = new TextView(context);
            tile.setGravity(Gravity.CENTER);
            tile.setText(NAMES[i]);
            tile.setTextSize(19);
            tile.setTextColor(0xff10141b);
            tile.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            GradientDrawable background = LabActivity.surface(COLORS[i], COLORS[i], dp(12));
            tile.setBackground(background);
            tiles[i] = tile;
            addView(tile, new LayoutParams(dp(106), dp(59)));
        }
    }

    private int dp(float value) {
        return Math.round(value * density);
    }

    int layoutIndex() {
        return layoutIndex;
    }

    void rotate() {
        layoutIndex = (layoutIndex + 1) % tiles.length;
        clearMarker();
        requestLayout();
    }

    void clearMarker() {
        markerX = Float.NaN;
        invalidate();
    }

    void mark(float x, float y, boolean hit) {
        markerX = x;
        markerY = y;
        markerColor = hit ? 0xffbfffe1 : 0xffffd292;
        invalidate();
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        int width = right - left;
        int height = bottom - top;
        float[] columns = {0.32f, 0.68f, 0.43f};
        for (int i = 0; i < tiles.length; i++) {
            int slot = (i + layoutIndex) % tiles.length;
            TextView tile = tiles[i];
            int tileWidth = Math.min(tile.getMeasuredWidth(), width / 2);
            int tileHeight = Math.min(tile.getMeasuredHeight(), height / 5);
            int x = Math.round(width * columns[slot] - tileWidth / 2f);
            int y = Math.round(height * (0.23f + slot * 0.27f) - tileHeight / 2f);
            tile.layout(x, y, x + tileWidth, y + tileHeight);
        }
        post(layoutChanged);
    }

    private float fiducialInset() {
        return dp(27);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (getWidth() < dp(60) || getHeight() < dp(60)) return;
        int step = dp(20);
        paint.setColor(0xff253141);
        paint.setStrokeWidth(dp(1));
        for (int x = step; x < getWidth(); x += step) canvas.drawLine(x, 0, x, getHeight(), paint);
        for (int y = step; y < getHeight(); y += step) canvas.drawLine(0, y, getWidth(), y, paint);
        float inset = fiducialInset();
        float right = getWidth() - inset;
        float bottom = getHeight() - inset;
        drawFiducial(canvas, inset, inset, "A", true);
        drawFiducial(canvas, right, inset, "B", false);
        drawFiducial(canvas, right, bottom, "C", false);
        drawFiducial(canvas, inset, bottom, "D", true);
    }

    private void drawFiducial(Canvas canvas, float x, float y, String label, boolean left) {
        paint.setColor(0xffa4b8ce);
        paint.setStrokeWidth(dp(1));
        canvas.drawLine(x - dp(6), y, x + dp(6), y, paint);
        canvas.drawLine(x, y - dp(6), x, y + dp(6), paint);
        paint.setTypeface(Typeface.MONOSPACE);
        paint.setTextSize(dp(12));
        canvas.drawText(label, x + dp(left ? 11 : -18), y + dp(5), paint);
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (!Float.isFinite(markerX)) return;
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(Color.BLACK);
        paint.setStrokeWidth(dp(4));
        canvas.drawCircle(markerX, markerY, dp(10), paint);
        paint.setColor(markerColor);
        paint.setStrokeWidth(dp(2));
        canvas.drawCircle(markerX, markerY, dp(10), paint);
        paint.setStyle(Paint.Style.FILL);
    }

    float centerX(int index) {
        return (tiles[index].getLeft() + tiles[index].getRight()) / 2f;
    }

    float centerY(int index) {
        return (tiles[index].getTop() + tiles[index].getBottom()) / 2f;
    }

    boolean ready() {
        return !isLayoutRequested() && tiles[0].getWidth() > 0 && tiles[0].getHeight() > 0;
    }

    private int tileAt(float x, float y) {
        for (int i = 0; i < tiles.length; i++) {
            TextView tile = tiles[i];
            if (x < tile.getLeft() || x >= tile.getRight()
                    || y < tile.getTop() || y >= tile.getBottom()) continue;
            float radius = Math.min(dp(12), Math.min(tile.getWidth(), tile.getHeight()) / 2f);
            float fromSide = Math.min(x - tile.getLeft(), tile.getRight() - x);
            float fromEnd = Math.min(y - tile.getTop(), tile.getBottom() - y);
            if (Math.hypot(Math.max(0, radius - fromSide), Math.max(0, radius - fromEnd)) <= radius) {
                return i;
            }
        }
        return -1;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                tracking = true;
                moved = false;
                multiTouch = false;
                downX = event.getX();
                downY = event.getY();
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                multiTouch = true;
                return true;
            case MotionEvent.ACTION_MOVE:
                if (tracking && !multiTouch) {
                    for (int i = 0; i < event.getHistorySize(); i++) {
                        checkMotion(event.getHistoricalX(i), event.getHistoricalY(i));
                    }
                    checkMotion(event.getX(), event.getY());
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (tracking) {
                    tracking = false;
                    float x = event.getX();
                    float y = event.getY();
                    int detected = tileAt(downX, downY);
                    checkMotion(x, y);
                    String rejection = null;
                    if (multiTouch || moved || detected != tileAt(x, y)) rejection = "gesture";
                    listener.tapped(downX, downY, detected, rejection,
                            event.getEventTime() - event.getDownTime());
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                tracking = false;
                return true;
            default:
                return true;
        }
    }

    private void checkMotion(float x, float y) {
        if (Math.hypot(x - downX, y - downY) > touchSlop) moved = true;
    }

    JSONObject geometry(int expected) throws JSONException {
        int[] origin = new int[2];
        getLocationOnScreen(origin);
        JSONObject data = new JSONObject();
        data.put("layout_index", layoutIndex);
        data.put("target", IDS[expected]);
        data.put("units", "px");
        data.put("board_origin_on_screen", point(origin[0], origin[1]));
        data.put("board_size", new JSONObject().put("width", getWidth()).put("height", getHeight()));
        JSONArray targets = new JSONArray();
        for (int i = 0; i < tiles.length; i++) {
            TextView tile = tiles[i];
            RectF box = new RectF(tile.getLeft(), tile.getTop(), tile.getRight(), tile.getBottom());
            targets.put(point(centerX(i), centerY(i)).put("id", IDS[i])
                    .put("left", box.left).put("top", box.top)
                    .put("right", box.right).put("bottom", box.bottom));
        }
        data.put("targets", targets);
        float p = fiducialInset();
        float r = getWidth() - p;
        float b = getHeight() - p;
        data.put("fiducials", new JSONArray().put(point(p, p).put("id", "A"))
            .put(point(r, p).put("id", "B")).put(point(r, b).put("id", "C"))
            .put(point(p, b).put("id", "D")));
        return data;
    }

    private JSONObject point(float x, float y) throws JSONException {
        return new JSONObject().put("x", x).put("y", y);
    }
}
