"""Personal memory, kept on this machine and open to inspection: memory.db next to chat.db.

Two layers:

    core block   a short text the user writes and edits, like a preset. It is added to the end of the
                 instructions (the system message), so llama-server reads it once and keeps it in its cache of
                 the conversation: no extra reading from one message to the next. core_section() is the exact
                 text the model is given; GET /api/memory/core shows it.
    facts        single sentences with the time they held in the world (valid_from, valid_to), the time memory
                 held them (created, expired) and the conversation they came from. Found by full-text search
                 (FTS5), and by meaning when a local embedding server is configured. The few that bear on a
                 message are attached to that message, within a budget, and stored with it (messages.memory):
                 the same text is sent every time after that, so the model's cache stays valid, and the app
                 can show which memories a reply was given.

Nothing gets into the facts by itself. What the model proposes after a conversation (memory_worker.py) waits
in `pending` until the user approves it; a rejected proposal leaves only a hash, so that it is not proposed
again. Nothing here leaves the machine: there is no network code in this file but the optional call to an
embedding server, which is refused unless it is on loopback.
"""

import hashlib
import json
import math
import os
import re
import sqlite3
import threading
import time
from array import array
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlsplit

MAX_CORE_CHARS = 4000
MAX_FACT_CHARS = 400
MAX_QUOTE_CHARS = 400
CORE_HISTORY = 50  # earlier versions of the core block that are kept
MAX_RECALLED = 6  # facts attached to one message
MAX_TERMS = 24
MIN_SIMILARITY = 0.55  # of a fact found by meaning (cosine), when an embedding server is configured

# The settings the user changes in the app (PATCH /api/memory). They live in memory.db itself, so that the
# voice server, which reads the core block from the same file, sees the same switches.
SETTINGS = {
    "core": True,            # the core block is part of the instructions
    "recall": True,          # facts that bear on a message are attached to it
    "extract": False,        # after a conversation, the idle model proposes facts for the approval queue
    "extract_wake": False,   # a model that went to sleep may be woken for that
    "recall_tokens": 256,    # the most the facts attached to one message may take
}

# What stands before the core block where the model reads it. Part of what GET /api/memory/core shows.
CORE_HEAD = ("About the user (notes the user keeps in the app's memory and can read and change there; "
             "use them where they help, without pointing them out):\n")
# What stands before the facts attached to a message.
RECALL_HEAD = ("[From the app's memory: notes the user approved in earlier conversations that may bear on this "
               "message. Use them only where they help.")

SCHEMA = """
CREATE TABLE IF NOT EXISTS meta (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
-- the core block is the row with the highest rev; the rows before it are its earlier versions
CREATE TABLE IF NOT EXISTS core (
    rev    INTEGER PRIMARY KEY AUTOINCREMENT,
    text   TEXT NOT NULL,
    at     REAL NOT NULL,
    origin TEXT NOT NULL DEFAULT 'user'
);
CREATE TABLE IF NOT EXISTS facts (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    text           TEXT NOT NULL,
    kind           TEXT NOT NULL DEFAULT '',
    valid_from     REAL,              -- when it became true in the world; NULL: not known
    valid_to       REAL,              -- when it stopped being true; NULL: still true
    created        REAL NOT NULL,     -- when memory took it in
    expired        REAL,              -- when memory let go of this wording (a newer row replaced it); NULL: in use
    observed       REAL,              -- when the user said it
    source_chat    TEXT,              -- the conversation it came from (chats.id in chat.db); NULL: written by hand
    source_message INTEGER,
    quote          TEXT,              -- the user's words it rests on
    origin         TEXT NOT NULL DEFAULT 'user',   -- 'user' (written by hand) or 'extracted' (proposed, then approved)
    supersedes     INTEGER,           -- the fact this one took the place of
    used           INTEGER NOT NULL DEFAULT 0,     -- how many messages it was attached to
    last_used      REAL
);
CREATE INDEX IF NOT EXISTS facts_live ON facts(expired, valid_to);
CREATE VIRTUAL TABLE IF NOT EXISTS facts_fts USING fts5(
    text, content='facts', content_rowid='id', tokenize='porter unicode61 remove_diacritics 2'
);
CREATE TRIGGER IF NOT EXISTS facts_ai AFTER INSERT ON facts BEGIN
    INSERT INTO facts_fts(rowid, text) VALUES (new.id, new.text);
END;
CREATE TRIGGER IF NOT EXISTS facts_ad AFTER DELETE ON facts BEGIN
    INSERT INTO facts_fts(facts_fts, rowid, text) VALUES ('delete', old.id, old.text);
END;
CREATE TRIGGER IF NOT EXISTS facts_au AFTER UPDATE OF text ON facts BEGIN
    INSERT INTO facts_fts(facts_fts, rowid, text) VALUES ('delete', old.id, old.text);
    INSERT INTO facts_fts(rowid, text) VALUES (new.id, new.text);
END;
-- what the model proposed and the user has not decided on yet
CREATE TABLE IF NOT EXISTS pending (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    op             TEXT NOT NULL,     -- 'add', 'update' (replaces fact `target`) or 'end' (fact `target` no longer holds)
    text           TEXT NOT NULL DEFAULT '',
    kind           TEXT NOT NULL DEFAULT '',
    valid_from     REAL,
    valid_to       REAL,
    target         INTEGER,
    observed       REAL,
    source_chat    TEXT,
    source_message INTEGER,
    quote          TEXT,
    quote_found    INTEGER NOT NULL DEFAULT 0,   -- the quote stands word for word in one of the user's messages
    created        REAL NOT NULL
);
-- a proposal the user rejected: only a hash of its wording, so that it is not proposed again
CREATE TABLE IF NOT EXISTS rejected (
    hash TEXT PRIMARY KEY,
    at   REAL NOT NULL
);
-- how far each conversation has been looked through for facts
CREATE TABLE IF NOT EXISTS extraction (
    chat_id TEXT PRIMARY KEY,
    upto    INTEGER NOT NULL DEFAULT 0,   -- the last message that was looked at
    at      REAL,
    found   INTEGER NOT NULL DEFAULT 0,
    error   TEXT,
    tries   INTEGER NOT NULL DEFAULT 0
);
-- only filled when an embedding server is configured (memory_embed_url)
CREATE TABLE IF NOT EXISTS vectors (
    fact_id INTEGER PRIMARY KEY REFERENCES facts(id) ON DELETE CASCADE,
    model   TEXT NOT NULL,
    vec     BLOB NOT NULL
);
"""

STOPWORDS = frozenset("""
a about above after again all also am an and any are as at be because been before being below between both but by
can could did do does doing down during each few for from further had has have having he her here hers him his how
i if in into is it its just me more most my no nor not now of off on once only or other our ours out over own same
she should so some such than that the their theirs them then there these they this those through to too under until
up very was we were what when where which while who whom why will with would you your yours user users please tell
know think want need like get got make made thing things something anything give show
""".split())

WORD = re.compile(r"[^\W_]+")
_UNSET = object()


class MemoryError_(Exception):
    """Something asked of the memory cannot be done. `status` is the HTTP status that says so."""

    def __init__(self, message, status=400):
        super().__init__(message)
        self.status = status


# ---- small pure functions ------------------------------------------------------------------------
def normal(text):
    """A wording reduced to what makes it the same statement: letters and digits, lower case, single spaces."""
    return " ".join(WORD.findall((text or "").casefold()))


def wording_hash(text):
    return hashlib.sha256(normal(text).encode()).hexdigest()


def clean_line(text, limit):
    """One line of text, or None when there is nothing usable."""
    if not isinstance(text, str) or "\x00" in text:
        return None
    text = " ".join(text.split())
    return text[:limit] if text else None


def query_terms(text):
    """The words of a message that are worth looking for: no function words, each once, in their order."""
    out, seen = [], set()
    for word in WORD.findall((text or "")[:4000].casefold()):
        if word in seen or word in STOPWORDS or (len(word) < 3 and not word.isdigit()):
            continue
        seen.add(word)
        out.append(word)
        if len(out) >= MAX_TERMS:
            break
    return out


def parse_when(value):
    """A point in time as the API and the model give it: seconds since 1970, or "2026", "2026-05", "2026-05-17"
    (also with a time after it). None when it is empty; ValueError when it is not a time."""
    if value is None or value == "":
        return None
    if isinstance(value, bool):
        raise ValueError("not a time")
    if isinstance(value, (int, float)):
        if not 0 <= value < 1e11:
            raise ValueError("not a time")
        return float(value)
    if not isinstance(value, str):
        raise ValueError("not a time")
    text = value.strip()
    match = re.fullmatch(r"(\d{4})(?:-(\d{1,2})(?:-(\d{1,2}))?)?", text)
    if match:
        year, month, day = (int(part) if part else 1 for part in match.groups())
        return datetime(year, month, day, tzinfo=timezone.utc).timestamp()
    stamp = datetime.fromisoformat(text.replace("Z", "+00:00"))
    if stamp.tzinfo is None:
        stamp = stamp.replace(tzinfo=timezone.utc)
    return stamp.timestamp()


def day(stamp):
    return datetime.fromtimestamp(stamp, timezone.utc).strftime("%Y-%m-%d")


def core_section(text):
    """The core block as the model reads it, at the end of the instructions. "" when the block is empty."""
    text = (text or "").strip()
    return CORE_HEAD + text if text else ""


def fact_line(fact):
    """A fact as the model reads it: its wording and, where known, when it held."""
    start, end = fact.get("valid_from"), fact.get("valid_to")
    if end is not None and start is not None:
        return f"{fact['text']} (from {day(start)} until {day(end)}; no longer true)"
    if end is not None:
        return f"{fact['text']} (until {day(end)}; no longer true)"
    if start is not None:
        return f"{fact['text']} (since {day(start)})"
    return fact["text"]


def recall_note(memory):
    """What is put after a message of the user's for the facts attached to it (messages.memory). "" without any."""
    facts = (memory or {}).get("facts") or ()
    if not facts:
        return ""
    return RECALL_HEAD + "\n" + "\n".join("- " + fact["text"] for fact in facts) + "]"


def with_recall(content, memory):
    note = recall_note(memory)
    return f"{content}\n\n{note}" if note else content


def tokens_of(text):
    return len(text) // 3 + 2


def read_core(path):
    """The core block for a program that only reads memory.db (the voice server): {"text", "rev", "on"}, or None
    when there is no such file or it cannot be read. `on`: the user has not switched the core block off."""
    if not path or not os.path.exists(path):
        return None
    try:
        db = sqlite3.connect(f"file:{path}?mode=ro", uri=True, timeout=1.0)
        try:
            row = db.execute("SELECT rev, text FROM core ORDER BY rev DESC LIMIT 1").fetchone()
            raw = db.execute("SELECT value FROM meta WHERE key='settings'").fetchone()
        finally:
            db.close()
    except sqlite3.Error:
        return None
    try:
        on = bool(json.loads(raw[0]).get("core", True)) if raw else True
    except (ValueError, AttributeError):
        on = True
    return {"text": row[1] if row else "", "rev": row[0] if row else 0, "on": on}


# ---- embeddings (optional) -----------------------------------------------------------------------
class Embedder:
    """Asks an embedding server on this machine (the OpenAI /v1/embeddings form, as llama-server offers it with
    --embeddings) for the vectors of texts. Refuses any address that is not loopback."""

    def __init__(self, url, model=""):
        parts = urlsplit(url)
        if parts.scheme != "http" or parts.hostname not in ("127.0.0.1", "::1", "localhost"):
            raise SystemExit(f"memory_embed_url must be an http address on this machine (127.0.0.1), got {url!r}")
        self.host, self.port = parts.hostname, parts.port or 80
        self.path = parts.path.rstrip("/") + "/v1/embeddings"
        self.model = model or "default"

    def embed(self, texts, timeout=10.0):
        """One unit-length vector (array of floats) per text; None when the server cannot give them."""
        import http.client
        conn = http.client.HTTPConnection(self.host, self.port, timeout=timeout)
        try:
            conn.request("POST", self.path, body=json.dumps({"input": list(texts), "model": self.model}).encode(),
                         headers={"Content-Type": "application/json"})
            resp = conn.getresponse()
            body = json.loads(resp.read(64 * 1024 * 1024))
            if resp.status != 200:
                return None
            rows = sorted(body["data"], key=lambda item: item.get("index", 0))
            out = []
            for row in rows:
                vec = array("f", row["embedding"])
                length = math.sqrt(sum(x * x for x in vec)) or 1.0
                out.append(array("f", (x / length for x in vec)))
            return out if len(out) == len(texts) else None
        except (OSError, http.client.HTTPException, ValueError, KeyError, TypeError):
            return None
        finally:
            conn.close()


def _dot(a, b):
    return sum(x * y for x, y in zip(a, b))


# ---- the database --------------------------------------------------------------------------------
class MemoryStore:
    """memory.db. One connection, one lock, like the chats' store."""

    def __init__(self, data_dir):
        folder = Path(data_dir)
        folder.mkdir(parents=True, exist_ok=True)
        self.path = folder / "memory.db"
        self.lock = threading.RLock()
        self.db = sqlite3.connect(self.path, check_same_thread=False, isolation_level=None)
        self.db.row_factory = sqlite3.Row
        os.chmod(self.path, 0o600)
        with self.lock:
            self.db.execute("PRAGMA journal_mode=WAL")
            self.db.execute("PRAGMA foreign_keys=ON")
            self.db.execute("PRAGMA synchronous=NORMAL")
            self.db.execute("PRAGMA secure_delete=ON")  # what is deleted is overwritten, not just unlinked
            self.db.executescript(SCHEMA)
            try:  # the search index forgets the words of a deleted fact at once, not at its next merge
                self.db.execute("INSERT INTO facts_fts(facts_fts, rank) VALUES('secure-delete', 1)")
            except sqlite3.Error:
                pass  # an SQLite older than 3.42

    def _scrub(self):
        """After something was deleted for good: the write-ahead log still holds the pages as they were before,
        so it is folded into the database and emptied. (Copies outside this file, such as file system
        snapshots and backups, are beyond the gateway's reach.)"""
        with self.lock:
            try:
                self.db.execute("PRAGMA wal_checkpoint(TRUNCATE)")
            except sqlite3.Error:
                pass  # another program is reading the file right now: the next deletion does it

    def _all(self, sql, args=()):
        with self.lock:
            return [dict(row) for row in self.db.execute(sql, args).fetchall()]

    def _one(self, sql, args=()):
        with self.lock:
            row = self.db.execute(sql, args).fetchone()
            return dict(row) if row else None

    def _run(self, sql, args=()):
        with self.lock:
            return self.db.execute(sql, args)

    # ---- meta ------------------------------------------------------------------------------
    def _meta(self, key, default=None):
        row = self._one("SELECT value FROM meta WHERE key=?", (key,))
        return json.loads(row["value"]) if row else default

    def _set_meta(self, key, value):
        self._run("INSERT INTO meta(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                  (key, json.dumps(value)))

    def rev(self):
        """Goes up with every change to the core block or the facts: what a phone compares its copy with."""
        return int(self._meta("rev", 0))

    def _bump(self):
        with self.lock:
            rev = self.rev() + 1
            self._set_meta("rev", rev)
            return rev

    def settings(self):
        stored = self._meta("settings", {})
        return {key: stored.get(key, default) if isinstance(stored, dict) else default
                for key, default in SETTINGS.items()}

    def set_settings(self, changes):
        with self.lock:
            now = self.settings()
            for key, value in changes.items():
                if key not in SETTINGS:
                    raise MemoryError_(f"There is no memory setting {key!r}.")
                if key == "recall_tokens":
                    if not isinstance(value, int) or isinstance(value, bool) or not 32 <= value <= 4096:
                        raise MemoryError_("The room for memories in a message is 32 to 4096 tokens.")
                elif not isinstance(value, bool):
                    raise MemoryError_(f"{key} is true or false.")
                now[key] = value
            if now["extract"] and not self.settings()["extract"]:
                # proposing starts with the conversations that go on from here; the ones before it are only gone
                # through when the user asks for one (POST /api/memory/extract)
                self._set_meta("extract_since", time.time())
            self._set_meta("settings", now)
            if "core" in changes:
                self._bump()  # a phone's copy says whether the block is in use
            return now

    # ---- the core block --------------------------------------------------------------------
    def core(self):
        row = self._one("SELECT rev, text, at, origin FROM core ORDER BY rev DESC LIMIT 1")
        return row or {"rev": 0, "text": "", "at": None, "origin": "user"}

    def set_core(self, text, origin="user", base_rev=None):
        """Replaces the core block. base_rev: the version the writer had in front of them; when the block has
        changed since, nothing is written (409), so one device does not overwrite what another just saved."""
        if not isinstance(text, str) or "\x00" in text:
            raise MemoryError_("That text is not usable.")
        text = text.strip()
        if len(text) > MAX_CORE_CHARS:
            raise MemoryError_(f"The core block holds at most {MAX_CORE_CHARS} characters. Keep it to what "
                               "every conversation should know; the rest belongs in the facts.", 413)
        with self.lock:
            now = self.core()
            if base_rev is not None and base_rev != now["rev"]:
                raise MemoryError_("The core block was changed somewhere else in the meantime.", 409)
            if text == now["text"]:
                return now
            self._run("INSERT INTO core(text, at, origin) VALUES(?, ?, ?)", (text, time.time(), origin))
            self._run("DELETE FROM core WHERE rev <= (SELECT MAX(rev) FROM core) - ?", (CORE_HISTORY,))
            self._bump()
            return self.core()

    def core_history(self):
        return self._all("SELECT rev, text, at, origin FROM core ORDER BY rev DESC")

    # ---- facts -----------------------------------------------------------------------------
    @staticmethod
    def _view(row, now=None):
        if not row:
            return None
        now = now or time.time()
        if row["expired"] is not None:
            state = "replaced"
        elif row["valid_to"] is not None and row["valid_to"] <= now:
            state = "past"
        else:
            state = "current"
        return {**row, "state": state}

    def fact(self, fact_id):
        return self._view(self._one("SELECT * FROM facts WHERE id=?", (fact_id,)))

    def facts(self, state="current", chat=None, limit=200, offset=0):
        """state: "current" (held now), "past" (ended in the world), "replaced" (an earlier wording), "all"."""
        now, where, args = time.time(), [], []
        if state == "current":
            where.append("expired IS NULL AND (valid_to IS NULL OR valid_to > ?)")
            args.append(now)
        elif state == "past":
            where.append("expired IS NULL AND valid_to IS NOT NULL AND valid_to <= ?")
            args.append(now)
        elif state == "replaced":
            where.append("expired IS NOT NULL")
        elif state != "all":
            raise MemoryError_("state is current, past, replaced or all.")
        if chat:
            where.append("source_chat = ?")
            args.append(chat)
        sql = "SELECT * FROM facts" + (" WHERE " + " AND ".join(where) if where else "") + " ORDER BY id DESC LIMIT ? OFFSET ?"
        return [self._view(row, now) for row in self._all(sql, (*args, limit, offset))]

    def counts(self):
        now = time.time()
        row = self._one(
            "SELECT COALESCE(SUM(expired IS NULL AND (valid_to IS NULL OR valid_to > ?)), 0) AS current, "
            "COALESCE(SUM(expired IS NULL AND valid_to IS NOT NULL AND valid_to <= ?), 0) AS past, "
            "COALESCE(SUM(expired IS NOT NULL), 0) AS replaced FROM facts", (now, now))
        row["pending"] = self._one("SELECT COUNT(*) AS n FROM pending")["n"]
        return row

    def add_fact(self, text, kind="", valid_from=None, valid_to=None, origin="user", source_chat=None,
                 source_message=None, quote=None, observed=None, supersedes=None):
        text = clean_line(text, MAX_FACT_CHARS)
        if not text:
            raise MemoryError_("A fact is one sentence of text.")
        if valid_from is not None and valid_to is not None and valid_to < valid_from:
            raise MemoryError_("A fact cannot end before it began.")
        with self.lock:
            cur = self._run(
                "INSERT INTO facts(text, kind, valid_from, valid_to, created, observed, source_chat, source_message, "
                "quote, origin, supersedes) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                (text, clean_line(kind, 32) or "", valid_from, valid_to, time.time(), observed, source_chat,
                 source_message, clean_line(quote, MAX_QUOTE_CHARS), origin, supersedes))
            self._bump()
            return self.fact(cur.lastrowid)

    def edit_fact(self, fact_id, text=_UNSET, kind=_UNSET, valid_from=_UNSET, valid_to=_UNSET):
        """A new wording does not overwrite the old one: the old row is closed (expired) and a new row takes its
        place, so what memory held at any time can still be seen. Dates and kind are set on the row itself."""
        with self.lock:
            old = self.fact(fact_id)
            if not old:
                raise MemoryError_("That fact does not exist any more.", 404)
            if old["expired"] is not None:
                raise MemoryError_("That is an earlier wording; change the current one.", 409)
            start = old["valid_from"] if valid_from is _UNSET else valid_from
            end = old["valid_to"] if valid_to is _UNSET else valid_to
            if start is not None and end is not None and end < start:
                raise MemoryError_("A fact cannot end before it began.")
            new_kind = old["kind"] if kind is _UNSET else (clean_line(kind, 32) or "")
            if text is not _UNSET:
                text = clean_line(text, MAX_FACT_CHARS)
                if not text:
                    raise MemoryError_("A fact is one sentence of text.")
            if text is _UNSET or text == old["text"]:
                self._run("UPDATE facts SET kind=?, valid_from=?, valid_to=? WHERE id=?", (new_kind, start, end, fact_id))
                self._bump()
                return self.fact(fact_id)
            now = time.time()
            self._run("UPDATE facts SET expired=? WHERE id=?", (now, fact_id))
            cur = self._run(
                "INSERT INTO facts(text, kind, valid_from, valid_to, created, observed, source_chat, source_message, "
                "quote, origin, supersedes, used, last_used) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (text, new_kind, start, end, now, old["observed"], old["source_chat"], old["source_message"],
                 old["quote"], old["origin"], fact_id, old["used"], old["last_used"]))
            self._bump()
            return self.fact(cur.lastrowid)

    def delete_fact(self, fact_id):
        """Gone for good, with its earlier wordings. (To keep it as something that used to be true, end it.)"""
        with self.lock:
            if not self.fact(fact_id):
                raise MemoryError_("That fact does not exist any more.", 404)
            ids, at = [fact_id], fact_id
            while True:  # the wordings it took the place of
                row = self._one("SELECT supersedes FROM facts WHERE id=?", (at,))
                older = self._one("SELECT id, expired FROM facts WHERE id=?", (row["supersedes"],)) if row and row["supersedes"] else None
                if not older or older["expired"] is None or older["id"] in ids:
                    break
                ids.append(older["id"])
                at = older["id"]
            marks = ",".join("?" * len(ids))
            self._run(f"DELETE FROM facts WHERE id IN ({marks})", ids)
            self._run(f"UPDATE facts SET supersedes=NULL WHERE supersedes IN ({marks})", ids)
            self._run(f"DELETE FROM pending WHERE target IN ({marks})", ids)
            self._bump()
            self._scrub()

    def history(self, fact_id):
        """A fact and what it took the place of, the newest first."""
        out, seen = [], set()
        row = self.fact(fact_id)
        while row and row["id"] not in seen:
            out.append(row)
            seen.add(row["id"])
            row = self.fact(row["supersedes"]) if row["supersedes"] else None
        return out

    def mark_used(self, ids):
        if ids:
            marks = ",".join("?" * len(ids))
            self._run(f"UPDATE facts SET used=used+1, last_used=? WHERE id IN ({marks})", (time.time(), *ids))

    # ---- finding facts ---------------------------------------------------------------------
    def find(self, text, limit=50):
        """Plain full-text search over the facts in use, for the app's search box."""
        terms = query_terms(text)
        if not terms:
            return []
        query = " OR ".join('"' + term.replace('"', '""') + '"' for term in terms)
        now = time.time()
        rows = self._all(
            "SELECT f.* FROM facts_fts JOIN facts f ON f.id = facts_fts.rowid WHERE facts_fts MATCH ? "
            "AND f.expired IS NULL ORDER BY bm25(facts_fts) LIMIT ?", (query, limit))
        return [self._view(row, now) for row in rows]

    def matches(self, text):
        """The facts in use that share a telling word with a text, the best first, each with why it was found.

        A fact counts when it shares a word that few facts have, or three words of any kind: one common word
        ("work", "home") is not a reason to bring a fact up. Word forms are matched by the index's stemmer.
        Returns [(fact row, {"terms": [...], "score": n})].
        """
        terms = query_terms(text)
        if not terms:
            return []
        with self.lock:
            total = self._one("SELECT COUNT(*) AS n FROM facts WHERE expired IS NULL")["n"]
            if not total:
                return []
            found, weight, rare = {}, {}, set()
            for term in terms:
                rows = self.db.execute(
                    "SELECT f.id FROM facts_fts JOIN facts f ON f.id = facts_fts.rowid "
                    "WHERE facts_fts MATCH ? AND f.expired IS NULL", ('"' + term.replace('"', '""') + '"',)).fetchall()
                if not rows:
                    continue
                count = len(rows)
                weight[term] = math.log(1 + (total - count + 0.5) / (count + 0.5))
                if count <= max(1, round(0.15 * total)):
                    rare.add(term)
                for row in rows:
                    found.setdefault(row[0], []).append(term)
            kept = {fact_id: hit for fact_id, hit in found.items() if len(hit) >= 3 or rare.intersection(hit)}
            if not kept:
                return []
            marks = ",".join("?" * len(kept))
            rows = {row["id"]: row for row in self._all(f"SELECT * FROM facts WHERE id IN ({marks})", list(kept))}
        out = [(rows[fact_id], {"terms": hit, "score": round(sum(weight[t] for t in hit), 3)})
               for fact_id, hit in kept.items() if fact_id in rows]
        out.sort(key=lambda item: (-item[1]["score"], -item[0]["id"]))
        return out

    def similar(self, vector, model, floor=MIN_SIMILARITY, limit=20):
        """The facts in use whose stored vector lies close to this one: [(fact row, similarity)], the closest first."""
        rows = self._all("SELECT f.*, v.vec FROM vectors v JOIN facts f ON f.id = v.fact_id "
                         "WHERE v.model = ? AND f.expired IS NULL", (model,))
        out = []
        for row in rows:
            stored = array("f")
            stored.frombytes(row.pop("vec"))
            if len(stored) == len(vector):
                score = _dot(vector, stored)
                if score >= floor:
                    out.append((row, round(score, 3)))
        out.sort(key=lambda item: -item[1])
        return out[:limit]

    def without_vector(self, model, limit=32):
        return self._all("SELECT f.id, f.text FROM facts f LEFT JOIN vectors v ON v.fact_id = f.id AND v.model = ? "
                         "WHERE f.expired IS NULL AND v.fact_id IS NULL LIMIT ?", (model, limit))

    def set_vector(self, fact_id, model, vector):
        self._run("INSERT INTO vectors(fact_id, model, vec) SELECT id, ?, ? FROM facts WHERE id=? "
                  "ON CONFLICT(fact_id) DO UPDATE SET model=excluded.model, vec=excluded.vec",
                  (model, vector.tobytes(), fact_id))

    # ---- the approval queue ----------------------------------------------------------------
    def pending(self, chat=None):
        rows = self._all("SELECT * FROM pending" + (" WHERE source_chat=?" if chat else "") + " ORDER BY id",
                         (chat,) if chat else ())
        for row in rows:
            row["quote_found"] = bool(row["quote_found"])
            # for a change to a fact: the fact as it stands, so the user sees what would be replaced or ended
            row["target_fact"] = self.fact(row["target"]) if row["target"] else None
        return rows

    def pending_item(self, pending_id):
        return next((row for row in self.pending() if row["id"] == pending_id), None)

    @staticmethod
    def _proposal_hash(op, text, target):
        return wording_hash(f"end {target}" if op == "end" else text)

    def known_wording(self, text):
        """Whether memory already holds this statement: as a fact in use, in the queue, or as a line of the core block."""
        wanted = normal(text)
        if not wanted:
            return True
        with self.lock:
            for row in self._all("SELECT text FROM facts WHERE expired IS NULL UNION ALL SELECT text FROM pending WHERE op<>'end'"):
                if normal(row["text"]) == wanted:
                    return True
            return any(normal(line) == wanted for line in self.core()["text"].splitlines())

    def add_pending(self, op, text="", kind="", valid_from=None, valid_to=None, target=None, observed=None,
                    source_chat=None, source_message=None, quote=None, quote_found=False):
        """Puts a proposal in the queue. None when it says nothing new, or was rejected before."""
        text = clean_line(text, MAX_FACT_CHARS) or ""
        with self.lock:
            if op == "end":
                if self._one("SELECT 1 FROM pending WHERE op='end' AND target=?", (target,)):
                    return None
            elif not text or self.known_wording(text):
                return None
            if self._one("SELECT 1 FROM rejected WHERE hash=?", (self._proposal_hash(op, text, target),)):
                return None
            cur = self._run(
                "INSERT INTO pending(op, text, kind, valid_from, valid_to, target, observed, source_chat, source_message, "
                "quote, quote_found, created) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                (op, text, clean_line(kind, 32) or "", valid_from, valid_to, target, observed, source_chat, source_message,
                 clean_line(quote, MAX_QUOTE_CHARS), int(bool(quote_found)), time.time()))
            return cur.lastrowid

    def approve(self, pending_id, text=None, to="facts", valid_from=_UNSET, valid_to=_UNSET):
        """The user accepts a proposal, as it is or in their own words. Only now does it become memory.

        to "facts": add: a new fact. update: the fact it replaces is ended (it was true until then and stays
        on record as past) and the new one points back at it. end: the fact gets its end date.
        to "core": the wording is added to the core block as a line of its own instead.
        Returns {"fact": the new or changed fact or None, "core": the core block when it was changed}.
        """
        if to not in ("facts", "core"):
            raise MemoryError_("A proposal goes to the facts or to the core block.")
        with self.lock:
            item = self._one("SELECT * FROM pending WHERE id=?", (pending_id,))
            if not item:
                raise MemoryError_("That proposal is not waiting any more.", 404)
            op, now = item["op"], time.time()
            wording = clean_line(text, MAX_FACT_CHARS) if text is not None else item["text"]
            start = item["valid_from"] if valid_from is _UNSET else valid_from
            end = item["valid_to"] if valid_to is _UNSET else valid_to
            target = self.fact(item["target"]) if item["target"] else None
            if target and target["expired"] is not None:
                target = None  # replaced in the meantime
            if op != "end" and not wording:
                raise MemoryError_("A fact is one sentence of text.")
            out = {"fact": None, "core": None}
            if op == "end":
                if to == "core":
                    raise MemoryError_("This proposal ends a fact; there is nothing to add to the core block.")
                if not target:
                    raise MemoryError_("The fact this was about does not exist any more.", 409)
                stop = end if end is not None else item["observed"] or now
                if target["valid_from"] is not None and stop < target["valid_from"]:
                    stop = target["valid_from"]
                self._run("UPDATE facts SET valid_to=? WHERE id=?", (stop, target["id"]))
                out["fact"] = self.fact(target["id"])
            else:
                if to == "core":
                    block = self.core()["text"]
                    out["core"] = self.set_core((block + "\n" if block else "") + wording, origin="approved")
                else:
                    out["fact"] = self.add_fact(
                        wording, item["kind"], start, end, "extracted", item["source_chat"], item["source_message"],
                        item["quote"], item["observed"], target["id"] if op == "update" and target else None)
                if op == "update" and target:
                    stop = start if start is not None else item["observed"] or now
                    if target["valid_from"] is not None and stop < target["valid_from"]:
                        stop = target["valid_from"]
                    self._run("UPDATE facts SET valid_to=? WHERE id=? AND valid_to IS NULL", (stop, target["id"]))
            self._run("DELETE FROM pending WHERE id=?", (pending_id,))
            self._bump()
            return out

    def reject(self, pending_id):
        """The user does not want this remembered. Its text is deleted; a hash stays, so it is not proposed again."""
        with self.lock:
            item = self._one("SELECT * FROM pending WHERE id=?", (pending_id,))
            if not item:
                raise MemoryError_("That proposal is not waiting any more.", 404)
            self._run("INSERT OR REPLACE INTO rejected(hash, at) VALUES(?, ?)",
                      (self._proposal_hash(item["op"], item["text"], item["target"]), time.time()))
            self._run("DELETE FROM pending WHERE id=?", (pending_id,))
            self._scrub()

    # ---- how far conversations were looked through -------------------------------------------
    def extract_since(self):
        """When proposing was last turned on: older conversations are left alone."""
        return float(self._meta("extract_since", 0))

    def extraction(self, chat_id):
        return self._one("SELECT * FROM extraction WHERE chat_id=?", (chat_id,)) or {
            "chat_id": chat_id, "upto": 0, "at": None, "found": 0, "error": None, "tries": 0}

    def extractions(self):
        return {row["chat_id"]: row for row in self._all("SELECT * FROM extraction")}

    def set_extraction(self, chat_id, upto, found=0, error=None):
        with self.lock:
            tries = self.extraction(chat_id)["tries"] + 1 if error else 0
            self._run(
                "INSERT INTO extraction(chat_id, upto, at, found, error, tries) VALUES(?,?,?,?,?,?) "
                "ON CONFLICT(chat_id) DO UPDATE SET upto=excluded.upto, at=excluded.at, found=excluded.found, "
                "error=excluded.error, tries=excluded.tries", (chat_id, upto, time.time(), found, error, tries))

    def forget_chat(self, chat_id):
        """A chat was deleted: what it proposed and how far it was read go with it. Facts the user approved stay;
        they are the user's memory now, and say which (deleted) conversation they came from."""
        self._run("DELETE FROM pending WHERE source_chat=?", (chat_id,))
        self._run("DELETE FROM extraction WHERE chat_id=?", (chat_id,))
        self._scrub()

    # ---- everything at once ----------------------------------------------------------------
    def snapshot(self, since=None):
        """What a phone keeps a copy of for its own model: the core block and the facts in use.
        {"rev", "unchanged": true} when the phone's copy (since) is the current one."""
        with self.lock:
            rev = self.rev()
            if since is not None and since == rev:
                return {"rev": rev, "unchanged": True}
            core, settings = self.core(), self.settings()
            facts = [{key: row[key] for key in ("id", "text", "kind", "valid_from", "valid_to", "created", "observed", "state")}
                     for row in self.facts("all", limit=5000) if row["state"] != "replaced"]
            return {"rev": rev, "core": {"text": core["text"], "rev": core["rev"], "at": core["at"], "on": settings["core"]},
                    "recall": settings["recall"], "recall_tokens": settings["recall_tokens"], "facts": facts}

    def export(self):
        with self.lock:
            return {"exported": time.time(), "rev": self.rev(), "settings": self.settings(), "core": self.core(),
                    "core_history": self.core_history(), "facts": self.facts("all", limit=1_000_000),
                    "pending": self.pending(), "extraction": list(self.extractions().values())}

    def wipe(self):
        """Deletes all of memory: the core block with its history, every fact, the queue, the hashes."""
        with self.lock:
            rev, settings = self.rev(), self.settings()
            for table in ("vectors", "pending", "rejected", "extraction", "facts", "core"):
                self._run(f"DELETE FROM {table}")
            self._run("INSERT INTO facts_fts(facts_fts) VALUES('rebuild')")
            self._set_meta("settings", settings)
            self._set_meta("rev", rev + 1)
            self.db.execute("VACUUM")
            self._scrub()


# ---- what the rest of the gateway uses -------------------------------------------------------------
class Memory:
    def __init__(self, cfg):
        self.cfg = cfg
        self.store = MemoryStore(cfg["data_dir"])
        url = (cfg.get("memory_embed_url") or "").strip()
        self.embedder = Embedder(url, cfg.get("memory_embed_model") or "") if url else None

    @staticmethod
    def on_in(chat):
        """A chat can be kept out of memory altogether (chats.memory): no core block, no facts, no proposals."""
        return bool((chat or {}).get("memory", True))

    def core_for(self, chat):
        """The core block as this chat's model is given it, or "" when it is empty or switched off."""
        try:
            if not self.on_in(chat) or not self.store.settings()["core"]:
                return ""
            return core_section(self.store.core()["text"])
        except sqlite3.Error:
            return ""  # a memory file that cannot be read must not keep a chat from being answered

    def with_core(self, system, chat):
        """The instructions with the core block after them. The block comes last so that the instructions, which
        change least, stay the very front of every request."""
        section = self.core_for(chat)
        if not section:
            return system
        return f"{system}\n\n{section}" if system else section

    def recall(self, text, skip=(), budget=None):
        """The facts to attach to a message: [{"id", "text" (as the model reads it), "why": {...}}].

        Found by shared words, and by meaning when an embedding server is configured; the two lists are merged
        by rank. Facts in `skip` (already in this conversation) are left out, and the whole stays within
        `budget` tokens.
        """
        store = self.store
        budget = store.settings()["recall_tokens"] if budget is None else budget
        lexical = store.matches(text)
        ranked = {}  # fact id -> [row, why, merged score]
        for rank, (row, why) in enumerate(lexical):
            ranked[row["id"]] = [row, dict(why), 1.0 / (60 + rank)]
        if self.embedder is not None and (text or "").strip():
            vectors = self.embedder.embed([text[:4000]])
            if vectors:
                for rank, (row, score) in enumerate(store.similar(vectors[0], self.embedder.model)):
                    entry = ranked.setdefault(row["id"], [row, {}, 0.0])
                    entry[1]["similarity"] = score
                    entry[2] += 1.0 / (60 + rank)
        now, out, room = time.time(), [], budget - tokens_of(RECALL_HEAD)
        for row, why, _ in sorted(ranked.values(), key=lambda entry: (-entry[2], -entry[0]["id"])):
            if row["id"] in skip or len(out) >= MAX_RECALLED:
                continue
            if row["valid_from"] is not None and row["valid_from"] > now:
                continue
            line = fact_line(row)
            if tokens_of(line) > room:
                continue
            room -= tokens_of(line)
            out.append({"id": row["id"], "text": line, "why": why})
        return out

    def recall_for(self, chats, chat, reply_id=None, upto=0):
        """Before a reply: decides, once, which facts go with the message being answered, and stores them with it.

        chats: the chats' store. upto: the messages up to this id are in notes (compaction) and not given to the
        model any more. Returns what this reply is given of memory, for the app: {"core": the block's version
        or 0, "facts": [{"id", "text"}]}.
        """
        settings = self.store.settings()
        on = self.on_in(chat)
        core = self.store.core()
        used = {"core": core["rev"] if on and settings["core"] and core["text"].strip() else 0, "facts": []}
        rows = [m for m in chats.list_messages(chat["id"]) if m["id"] != reply_id]
        last = next((m for m in reversed(rows) if m["role"] == "user"), None)
        if last is None:
            return used
        if last.get("memory") is None:  # not decided yet; a reply that is written again keeps what it had
            found = []
            if on and settings["recall"] and last["content"].strip():
                given = {fact["id"] for m in rows if m["id"] > upto for fact in (m.get("memory") or {}).get("facts", ())}
                found = [{"id": f["id"], "text": f["text"]} for f in self.recall(last["content"], given)]
                self.store.mark_used([f["id"] for f in found])
            chats.set_message_memory(last["id"], {"facts": found})
            used["facts"] = found
        else:
            used["facts"] = list(last["memory"].get("facts") or ())
        return used

    def index(self, limit=32):
        """Gives the facts that have no vector yet one (only with an embedding server). True when some were made."""
        if self.embedder is None:
            return False
        rows = self.store.without_vector(self.embedder.model, limit)
        if not rows:
            return False
        vectors = self.embedder.embed([row["text"] for row in rows])
        if not vectors:
            return False
        for row, vector in zip(rows, vectors):
            self.store.set_vector(row["id"], self.embedder.model, vector)
        return True
