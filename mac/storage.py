"""Local SQLite storage for TapPin telemetry, separate from controller state."""

from contextlib import closing, contextmanager
import json
import os
from pathlib import Path
import sqlite3

BACKUP = Path(__file__).resolve().parents[1] / "uno-backup"
DATABASE = BACKUP / "tappin-runtime" / "tappin.sqlite3"
TOUCH_LOG = BACKUP / "tappin-touch-log.jsonl"
LAYOUT = BACKUP / "tappin-screen-layout.json"

SCHEMA = """
CREATE TABLE IF NOT EXISTS layouts (
    id INTEGER PRIMARY KEY,
    geometry TEXT NOT NULL UNIQUE
);
CREATE TABLE IF NOT EXISTS settings (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS touches (
    id INTEGER PRIMARY KEY,
    trial_id TEXT NOT NULL UNIQUE,
    time TEXT NOT NULL,
    target TEXT NOT NULL,
    detected TEXT,
    result TEXT NOT NULL,
    x_px REAL NOT NULL,
    y_px REAL NOT NULL,
    layout_id INTEGER REFERENCES layouts(id),
    display_width INTEGER,
    display_height INTEGER
);
CREATE TABLE IF NOT EXISTS commands (
    id TEXT PRIMARY KEY,
    started TEXT NOT NULL,
    source TEXT NOT NULL,
    label TEXT NOT NULL,
    phase TEXT NOT NULL,
    data TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS commands_by_time ON commands(started DESC);
"""


def encode(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


class Store:
    def __init__(self, path=DATABASE):
        self.path = Path(path)

    @contextmanager
    def connection(self):
        with closing(sqlite3.connect(self.path, timeout=4)) as connection, connection:
            connection.row_factory = sqlite3.Row
            connection.execute("PRAGMA foreign_keys=ON")
            yield connection

    def initialize(self, touch_log=TOUCH_LOG, layout_path=LAYOUT):
        self.path.parent.mkdir(parents=True, exist_ok=True)
        descriptor = os.open(self.path, os.O_CREAT | os.O_RDWR, 0o600)
        os.close(descriptor)
        with self.connection() as db:
            db.execute("PRAGMA journal_mode=WAL")
            db.executescript(SCHEMA)
            db.execute("BEGIN IMMEDIATE")
            if touch_log is not None and touch_log.exists():
                marker = "legacy_touches:" + str(touch_log.resolve())
                if not db.execute("SELECT 1 FROM settings WHERE key=?", (marker,)).fetchone():
                    for line in touch_log.read_text(encoding="utf-8").splitlines():
                        try:
                            record = json.loads(line)
                            if isinstance(record, dict) and record.get("event") == "phone_touch":
                                self.insert_touch(db, record)
                        except (ValueError, KeyError, TypeError, sqlite3.IntegrityError):
                            continue
                    db.execute("INSERT INTO settings VALUES (?, 'done')", (marker,))
            if layout_path.exists() and not db.execute(
                    "SELECT 1 FROM settings WHERE key='current_layout'").fetchone():
                self.put_layout(db, json.loads(layout_path.read_text(encoding="utf-8")))

    @staticmethod
    def layout_id(db, layout):
        if layout is None:
            return None
        geometry = encode(layout)
        db.execute("INSERT INTO layouts(geometry) VALUES (?) ON CONFLICT DO NOTHING", (geometry,))
        return db.execute("SELECT id FROM layouts WHERE geometry=?", (geometry,)).fetchone()[0]

    def put_layout(self, db, layout):
        key = self.layout_id(db, layout)
        db.execute("""INSERT INTO settings(key,value) VALUES ('current_layout',?)
                      ON CONFLICT(key) DO UPDATE SET value=excluded.value""", (str(key),))

    def insert_touch(self, db, record):
        layout_key = self.layout_id(db, record.get("layout"))
        width, height = record.get("display_size", (None, None))
        cursor = db.execute("""
            INSERT INTO touches(trial_id,time,target,detected,result,x_px,y_px,layout_id,display_width,display_height)
            VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT(trial_id) DO NOTHING
        """, (record["trial_id"], record["time"], record["target"], record.get("detected"),
              record["result"], record["x_px"], record["y_px"], layout_key, width, height))
        return cursor.rowcount == 1

    def record_touch(self, record):
        with self.connection() as db:
            if not self.insert_touch(db, record):
                return False
            if "layout" in record:
                self.put_layout(db, record["layout"])
            return True

    def store_layout(self, layout):
        with self.connection() as db:
            self.put_layout(db, layout)

    def dashboard(self, limit=40):
        with self.connection() as db:
            layout = db.execute("""
                SELECT geometry FROM layouts JOIN settings ON layouts.id=settings.value
                WHERE settings.key='current_layout'
            """).fetchone()
            rows = db.execute("""
                SELECT trial_id,time,target,detected,result,x_px,y_px,geometry,display_width,display_height
                FROM touches LEFT JOIN layouts ON touches.layout_id=layouts.id ORDER BY touches.id DESC LIMIT ?
            """, (limit,)).fetchall()
            commands = db.execute("SELECT data FROM commands ORDER BY started DESC LIMIT 20").fetchall()
        records = []
        for row in rows:
            record = dict(row, event="phone_touch")
            geometry = record.pop("geometry")
            width, height = record.pop("display_width"), record.pop("display_height")
            if geometry is not None:
                record["layout"] = json.loads(geometry)
            if width is not None and height is not None:
                record["display_size"] = [width, height]
            records.append(record)
        return {"layout": json.loads(layout[0]) if layout else None, "records": records,
                "commands": [json.loads(row[0]) for row in commands]}

    def store_command(self, command):
        # Captures are session-local; the database stores coordinates and outcomes.
        data = {key: value for key,value in command.items() if key != "frame_id"}
        with self.connection() as db:
            db.execute("""
                INSERT INTO commands(id,started,source,label,phase,data) VALUES (?,?,?,?,?,?)
                ON CONFLICT(id) DO UPDATE SET phase=excluded.phase, data=excluded.data
            """, (data["id"], data["started"], data["source"], data["label"], data["phase"], encode(data)))
