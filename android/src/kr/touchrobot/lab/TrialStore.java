package kr.touchrobot.lab;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.content.ContentValues;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.List;

final class TrialStore extends SQLiteOpenHelper {
    static final String[] COLUMNS = {
        "trial_id", "time_ms", "layout_index", "target", "detected", "result", "x_px", "y_px",
        "target_x_px", "target_y_px", "distance_px", "board_left_px", "board_top_px",
        "board_width_px", "board_height_px", "contact_ms"
    };

    TrialStore(Context context) {
        super(context, "trials.db", null, 1);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE trials (_id INTEGER PRIMARY KEY, trial_id TEXT NOT NULL UNIQUE, time_ms INTEGER NOT NULL,"
            + " layout_index INTEGER NOT NULL, target TEXT NOT NULL, detected TEXT,"
            + " result TEXT NOT NULL, x_px REAL, y_px REAL, target_x_px REAL NOT NULL,"
            + " target_y_px REAL NOT NULL, distance_px REAL, board_left_px INTEGER NOT NULL,"
            + " board_top_px INTEGER NOT NULL, board_width_px INTEGER NOT NULL,"
            + " board_height_px INTEGER NOT NULL, contact_ms INTEGER)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        throw new IllegalStateException("Unsupported trial database version " + oldVersion);
    }

    void add(ContentValues values) {
        getWritableDatabase().insertOrThrow("trials", null, values);
    }

    boolean contains(String trialId) {
        try (Cursor cursor = getReadableDatabase().query("trials", new String[] {"_id"},
                "trial_id = ?", new String[] {trialId}, null, null, null, "1")) {
            return cursor.moveToFirst();
        }
    }

    int[] counts() {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT COUNT(*), SUM(CASE WHEN result = 'hit' THEN 1 ELSE 0 END) FROM trials", null)) {
            cursor.moveToFirst();
            return new int[] {cursor.getInt(0), cursor.getInt(1)};
        }
    }

    List<String[]> recent() {
        List<String[]> rows = new ArrayList<>();
        String[] fields = {"time_ms", "target", "detected", "result", "distance_px"};
        try (Cursor cursor = getReadableDatabase().query("trials", fields, null,
                null, null, null, "_id DESC", "40")) {
            while (cursor.moveToNext()) {
                String[] row = new String[fields.length];
                for (int i = 0; i < fields.length; i++) row[i] = cursor.getString(i);
                rows.add(row);
            }
        }
        return rows;
    }

    void export(Writer writer) throws IOException {
        writer.write('\uFEFF');
        writer.write(String.join(",", COLUMNS));
        writer.write("\r\n");
        try (Cursor cursor = getReadableDatabase().query("trials", COLUMNS, null,
                null, null, null, "_id ASC")) {
            while (cursor.moveToNext()) {
                for (int i = 0; i < COLUMNS.length; i++) {
                    if (i != 0) writer.write(',');
                    if (!cursor.isNull(i)) writer.write(cursor.getString(i));
                }
                writer.write("\r\n");
            }
        }
    }

    void clear() {
        getWritableDatabase().delete("trials", null, null);
    }
}
