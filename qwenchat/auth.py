"""Password check, login throttling and sessions."""

import base64
import hashlib
import hmac
import os
import secrets
import threading
import time

MIN_PASSWORD_LENGTH = 12

# scrypt cost: 32 MiB and roughly 0.1 s per check on this class of CPU
_N, _R, _P, _DKLEN = 2**15, 8, 1, 32
_MAXMEM = 128 * 1024 * 1024


def _b64(data):
    return base64.urlsafe_b64encode(data).decode().rstrip("=")


def _unb64(text):
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def hash_password(password):
    salt = os.urandom(16)
    digest = hashlib.scrypt(password.encode(), salt=salt, n=_N, r=_R, p=_P, dklen=_DKLEN, maxmem=_MAXMEM)
    return f"scrypt${_N}${_R}${_P}${_b64(salt)}${_b64(digest)}"


def verify_password(password, stored):
    try:
        kind, n, r, p, salt, digest = stored.split("$")
        if kind != "scrypt":
            return False
        expected = _unb64(digest)
        actual = hashlib.scrypt(
            password.encode(), salt=_unb64(salt), n=int(n), r=int(r), p=int(p), dklen=len(expected), maxmem=_MAXMEM
        )
    except (ValueError, AttributeError):
        return False
    return hmac.compare_digest(actual, expected)


def token_hash(token):
    return hashlib.sha256(token.encode()).hexdigest()


class Throttle:
    """Per-address lockout after repeated wrong passwords: 5 free tries, then 1 min doubling up to 1 h."""

    FREE = 5
    BASE = 60
    CAP = 3600
    FORGET = 6 * 3600

    def __init__(self):
        self.lock = threading.Lock()
        self.failures = {}  # address -> (count, last_failure, locked_until)

    def wait_time(self, address):
        with self.lock:
            entry = self.failures.get(address)
            if not entry:
                return 0
            return max(0, int(entry[2] - time.time() + 0.999))

    def fail(self, address):
        now = time.time()
        with self.lock:
            for key in [k for k, v in self.failures.items() if now - v[1] > self.FORGET]:
                del self.failures[key]
            count = self.failures.get(address, (0, 0, 0))[0] + 1
            locked_until = 0
            if count >= self.FREE:
                locked_until = now + min(self.CAP, self.BASE * 2 ** (count - self.FREE))
            self.failures[address] = (count, now, locked_until)

    def succeed(self, address):
        with self.lock:
            self.failures.pop(address, None)


class Auth:
    COOKIE = "qc_session"

    def __init__(self, store, cfg):
        self.store = store
        self.lifetime = cfg["session_days"] * 86400
        self.secure = cfg["cookie_secure"]
        self.throttle = Throttle()
        # one scrypt at a time, so a burst of login attempts cannot eat the CPU or the RAM
        self.hash_gate = threading.Semaphore(1)

    @property
    def cookie_name(self):
        # the __Host- prefix makes browsers refuse the cookie unless it is Secure, host-only and Path=/
        return "__Host-" + self.COOKIE if self.secure else self.COOKIE

    def has_password(self):
        return bool(self.store.get_setting("password_hash"))

    def set_password(self, password):
        if len(password) < MIN_PASSWORD_LENGTH:
            raise ValueError(f"The password needs at least {MIN_PASSWORD_LENGTH} characters.")
        self.store.set_setting("password_hash", hash_password(password))

    def check_password(self, password):
        stored = self.store.get_setting("password_hash")
        if not stored or not isinstance(password, str) or not password or len(password) > 1024:
            return False
        with self.hash_gate:
            return verify_password(password, stored)

    def login(self, password, address, agent):
        """Returns (token, None) on success or (None, seconds_to_wait)."""
        wait = self.throttle.wait_time(address)
        if wait:
            return None, wait
        if not self.check_password(password):
            self.throttle.fail(address)
            time.sleep(0.4)
            return None, self.throttle.wait_time(address)
        self.throttle.succeed(address)
        token = secrets.token_urlsafe(32)
        self.store.add_session(token_hash(token), self.lifetime, agent, address)
        return token, None

    def session_for(self, token, address):
        if not token or len(token) > 200:
            return None
        session = self.store.find_session(token_hash(token))
        if not session:
            return None
        now = time.time()
        if session["expires"] < now:
            self.store.delete_session(session["id"])
            return None
        if now - session["last_seen"] > 300:
            self.store.refresh_session(session["id"], self.lifetime, address)
        return session

    def cookie_header(self, token):
        parts = [f"{self.cookie_name}={token}", "Path=/", "HttpOnly", "SameSite=Strict", f"Max-Age={self.lifetime}"]
        if self.secure:
            parts.append("Secure")
        return "; ".join(parts)

    def clear_cookie_header(self):
        parts = [f"{self.cookie_name}=", "Path=/", "HttpOnly", "SameSite=Strict", "Max-Age=0"]
        if self.secure:
            parts.append("Secure")
        return "; ".join(parts)
