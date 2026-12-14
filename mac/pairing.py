"""Authenticate TapPin requests without using the phone's address as its identity."""

from hashlib import sha256
from hmac import compare_digest, digest
import os
from pathlib import Path
import re
import secrets
from threading import Lock
from time import time

from .touch_monitor import BACKUP

KEY_FILE = BACKUP / "tappin-runtime" / "pairing.key"
KEY_PATTERN = re.compile(r"[0-9a-f]{32}")
NONCE_PATTERN = re.compile(r"[0-9a-f]{32}")
REQUEST_WINDOW = 30


def pairing_key(path=KEY_FILE):
    path = Path(path)
    path.parent.mkdir(exist_ok=True)
    try:
        with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as out:
            out.write(secrets.token_hex(16) + "\n")
    except FileExistsError:
        pass
    key = path.read_text(encoding="ascii").strip()
    if not KEY_PATTERN.fullmatch(key):
        raise ValueError("혁 연결 코드 파일을 확인해.")
    return key


def service_id(key):
    return sha256(key.encode("ascii")).hexdigest()[:16]


class Pairing:
    def __init__(self, key):
        self.key = key.encode("ascii")
        self.lock = Lock()
        self.used = {}

    def signature(self, message):
        return digest(self.key, message, "sha256").hex()

    def authorize(self, headers, method, path, body):
        timestamp, nonce, signature = (headers.get(f"X-TapPin-{name}", "")
                                       for name in ("Time", "Nonce", "Signature"))
        now = int(time())
        if (not re.fullmatch(r"[0-9]{1,12}", timestamp)
                or abs(now - int(timestamp)) > REQUEST_WINDOW
                or not NONCE_PATTERN.fullmatch(nonce)
                or not re.fullmatch(r"[0-9a-f]{64}", signature)):
            return False
        message = f"{method}\n{path}\n{timestamp}\n{nonce}\n".encode("ascii") + body
        if not compare_digest(signature, self.signature(message)):
            return False
        with self.lock:
            self.used = {value: expiry for value, expiry in self.used.items() if expiry >= now}
            if nonce in self.used:
                return False
            self.used[nonce] = int(timestamp) + REQUEST_WINDOW
        return True
