"""SQLite storage: chats, messages, queued messages, settings, sessions. One connection, one lock."""

import json
import os
import secrets
import sqlite3
import threading
import time
from pathlib import Path

# chats.web_search: whether the model may search the web in a chat, and whether it has to ask each time
WEB_MODES = ("off", "ask", "auto")
# the same three under the names every other tool uses (chats.tools holds those as JSON: source -> mode)
TOOL_MODES = ("off", "ask", "allow")

SCHEMA = """
CREATE TABLE IF NOT EXISTS chats (
    id            TEXT PRIMARY KEY,
    title         TEXT NOT NULL DEFAULT '',
    system_prompt TEXT,
    effort        TEXT,
    created       REAL NOT NULL,
    updated       REAL NOT NULL,
    web_search    INTEGER NOT NULL DEFAULT 0,
    compaction    TEXT,
    tools         TEXT,
    pinned        REAL NOT NULL DEFAULT 0,
    memory        INTEGER NOT NULL DEFAULT 1
);
CREATE TABLE IF NOT EXISTS messages (
    id        INTEGER PRIMARY KEY AUTOINCREMENT,
    chat_id   TEXT NOT NULL REFERENCES chats(id) ON DELETE CASCADE,
    role      TEXT NOT NULL,
    content   TEXT NOT NULL DEFAULT '',
    reasoning TEXT NOT NULL DEFAULT '',
    status    TEXT NOT NULL DEFAULT 'done',
    error     TEXT,
    stats     TEXT,
    created   REAL NOT NULL,
    attachments TEXT,
    searches  TEXT,
    voice     INTEGER NOT NULL DEFAULT 0,
    memory    TEXT
);
CREATE INDEX IF NOT EXISTS messages_chat ON messages(chat_id, id);
CREATE TABLE IF NOT EXISTS queue (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    chat_id     TEXT NOT NULL REFERENCES chats(id) ON DELETE CASCADE,
    content     TEXT NOT NULL DEFAULT '',
    attachments TEXT,
    search      TEXT,
    steer       INTEGER NOT NULL DEFAULT 0,
    created     REAL NOT NULL,
    voice       INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS settings (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS sessions (
    id         TEXT PRIMARY KEY,
    token_hash TEXT NOT NULL UNIQUE,
    created    REAL NOT NULL,
    last_seen  REAL NOT NULL,
    expires    REAL NOT NULL,
    agent      TEXT NOT NULL DEFAULT '',
    address    TEXT NOT NULL DEFAULT ''
);
"""


class Store:
    def __init__(self, data_dir):
        path = Path(data_dir)
        path.mkdir(parents=True, exist_ok=True)
        os.chmod(path, 0o700)
        self.path = path / "chat.db"
        self.lock = threading.RLock()
        self.db = sqlite3.connect(self.path, check_same_thread=False, isolation_level=None)
        self.db.row_factory = sqlite3.Row
        os.chmod(self.path, 0o600)
        with self.lock:
            self.db.execute("PRAGMA journal_mode=WAL")
            self.db.execute("PRAGMA foreign_keys=ON")
            self.db.execute("PRAGMA synchronous=NORMAL")
            self.db.executescript(SCHEMA)
            # databases made before files could be attached, or before web search, lack these columns
            have = [row["name"] for row in self.db.execute("PRAGMA table_info(messages)")]
            if "attachments" not in have:
                self.db.execute("ALTER TABLE messages ADD COLUMN attachments TEXT")
            if "searches" not in have:
                self.db.execute("ALTER TABLE messages ADD COLUMN searches TEXT")
            # spoken messages (voice mode) came later still
            if "voice" not in have:
                self.db.execute("ALTER TABLE messages ADD COLUMN voice INTEGER NOT NULL DEFAULT 0")
            # the facts from memory that were attached to a message of the user's (memory.py)
            if "memory" not in have:
                self.db.execute("ALTER TABLE messages ADD COLUMN memory TEXT")
            have = [row["name"] for row in self.db.execute("PRAGMA table_info(queue)")]
            if "voice" not in have:
                self.db.execute("ALTER TABLE queue ADD COLUMN voice INTEGER NOT NULL DEFAULT 0")
            have = [row["name"] for row in self.db.execute("PRAGMA table_info(chats)")]
            if "web_search" not in have:
                self.db.execute("ALTER TABLE chats ADD COLUMN web_search INTEGER NOT NULL DEFAULT 0")
            if "compaction" not in have:
                self.db.execute("ALTER TABLE chats ADD COLUMN compaction TEXT")
            if "tools" not in have:
                self.db.execute("ALTER TABLE chats ADD COLUMN tools TEXT")
            if "pinned" not in have:
                self.db.execute("ALTER TABLE chats ADD COLUMN pinned REAL NOT NULL DEFAULT 0")
            # 0: the chat is kept out of memory (no core block, no facts attached, nothing proposed from it)
            if "memory" not in have:
                self.db.execute("ALTER TABLE chats ADD COLUMN memory INTEGER NOT NULL DEFAULT 1")
            # a generation cannot survive a restart: close any message a previous run left open
            self.db.execute(
                "UPDATE messages SET status='stopped', error='The gateway restarted while this was being written.' "
                "WHERE status='generating'"
            )

    # ---- helpers -------------------------------------------------------------------------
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

    # ---- settings ------------------------------------------------------------------------
    def get_setting(self, key, default=None):
        row = self._one("SELECT value FROM settings WHERE key=?", (key,))
        return json.loads(row["value"]) if row else default

    def set_setting(self, key, value):
        self._run(
            "INSERT INTO settings(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
            (key, json.dumps(value)),
        )

    # ---- chats ---------------------------------------------------------------------------
    def list_chats(self):
        """Pinned chats first, in the order they were pinned; then the others, the latest first."""
        rows = self._all("SELECT id, title, created, updated, pinned FROM chats "
                         "ORDER BY pinned > 0 DESC, CASE WHEN pinned > 0 THEN pinned END, updated DESC")
        for row in rows:
            row["pinned"] = row["pinned"] > 0
        return rows

    def create_chat(self, title="", tools=None):
        """tools: the modes a new chat starts with, as {source: "ask" | "allow"}."""
        chat_id = secrets.token_urlsafe(9)
        now = time.time()
        self._run("INSERT INTO chats(id, title, created, updated) VALUES(?, ?, ?, ?)", (chat_id, title, now, now))
        if tools:
            self.set_tools(chat_id, tools)
        return self.get_chat(chat_id)

    def get_chat(self, chat_id):
        chat = self._one("SELECT * FROM chats WHERE id=?", (chat_id,))
        if chat:
            web = chat["web_search"] if 0 <= chat["web_search"] < len(WEB_MODES) else 0
            chat["web_search"] = WEB_MODES[web]
            # every source that is on in the chat, web search among them: {"web": "ask", "code": "allow", ...}
            try:
                tools = json.loads(chat["tools"]) if chat["tools"] else {}
            except ValueError:
                tools = {}
            tools = {key: mode for key, mode in tools.items() if mode in ("ask", "allow")} if isinstance(tools, dict) else {}
            if web:
                tools["web"] = TOOL_MODES[web]
            chat["tools"] = tools
            chat["pinned"] = chat["pinned"] > 0
            chat["memory"] = bool(chat["memory"])
            # the notes that stand in for the older messages when the model is asked: see compact.py
            try:
                chat["compaction"] = json.loads(chat["compaction"]) if chat["compaction"] else None
            except ValueError:
                chat["compaction"] = None
        return chat

    def update_chat(self, chat_id, **fields):
        allowed = {"title", "system_prompt", "effort", "web_search", "memory"}
        sets, args = [], []
        for key, value in fields.items():
            if key in allowed:
                sets.append(f"{key}=?")
                args.append(value)
        if sets:
            self._run(f"UPDATE chats SET {', '.join(sets)} WHERE id=?", (*args, chat_id))

    def set_tools(self, chat_id, modes):
        """Sets the mode of the given sources in a chat; "off" removes one. The others stay as they are."""
        with self.lock:
            row = self._one("SELECT tools, web_search FROM chats WHERE id=?", (chat_id,))
            if not row:
                return
            try:
                tools = json.loads(row["tools"]) if row["tools"] else {}
            except ValueError:
                tools = {}
            web = row["web_search"]
            for key, mode in modes.items():
                if key == "web":
                    web = TOOL_MODES.index(mode)
                elif mode == "off":
                    tools.pop(key, None)
                    for other in [k for k in tools if k.startswith(key + "/")]:
                        del tools[other]  # the single tools of a source that is turned off
                else:
                    tools[key] = mode
            self._run("UPDATE chats SET tools=?, web_search=? WHERE id=?",
                      (json.dumps(tools, ensure_ascii=False) if tools else None, web, chat_id))

    def set_pinned(self, chat_id, pinned):
        self._run("UPDATE chats SET pinned=? WHERE id=?", (time.time() if pinned else 0, chat_id))

    def touch_chat(self, chat_id):
        self._run("UPDATE chats SET updated=? WHERE id=?", (time.time(), chat_id))

    def set_compaction(self, chat_id, compaction):
        """compaction: {"upto": message id, "text": notes, ...}, or None to use every message again."""
        self._run("UPDATE chats SET compaction=? WHERE id=?",
                  (json.dumps(compaction, ensure_ascii=False) if compaction else None, chat_id))

    def delete_chat(self, chat_id):
        self._run("DELETE FROM chats WHERE id=?", (chat_id,))

    # ---- messages ------------------------------------------------------------------------
    @staticmethod
    def _message(row):
        if row and row.get("stats"):
            row["stats"] = json.loads(row["stats"])
        if row:
            row["attachments"] = json.loads(row["attachments"]) if row.get("attachments") else []
            row["searches"] = json.loads(row["searches"]) if row.get("searches") else []
            row["voice"] = bool(row.get("voice"))
            # None: not decided yet; {"facts": [{"id", "text"}]} once the reply to it has begun (memory.py)
            try:
                row["memory"] = json.loads(row["memory"]) if row.get("memory") else None
            except ValueError:
                row["memory"] = None
        return row

    def list_messages(self, chat_id):
        rows = self._all("SELECT * FROM messages WHERE chat_id=? ORDER BY id", (chat_id,))
        return [self._message(row) for row in rows]

    def get_message(self, message_id):
        return self._message(self._one("SELECT * FROM messages WHERE id=?", (message_id,)))

    def add_message(self, chat_id, role, content="", status="done", attachments=None, voice=False):
        """attachments: text files sent along with a message, as [{"name": ..., "text": ...}].
        voice: the message was spoken, and its reply is read aloud (gen.VOICE_NOTE)."""
        with self.lock:
            cur = self._run(
                "INSERT INTO messages(chat_id, role, content, status, created, attachments, voice) "
                "VALUES(?, ?, ?, ?, ?, ?, ?)",
                (chat_id, role, content, status, time.time(), json.dumps(attachments) if attachments else None,
                 int(bool(voice))),
            )
            self.touch_chat(chat_id)
            return cur.lastrowid

    def save_message(self, message_id, content, reasoning, status, error=None, stats=None):
        self._run(
            "UPDATE messages SET content=?, reasoning=?, status=?, error=?, stats=? WHERE id=?",
            (content, reasoning, status, error, json.dumps(stats) if stats else None, message_id),
        )

    def save_searches(self, message_id, searches):
        """The tool calls made while writing a reply (web searches were the first kind), with what each returned."""
        self._run("UPDATE messages SET searches=? WHERE id=?", (json.dumps(searches) if searches else None, message_id))

    def set_message_memory(self, message_id, memory):
        """The facts from memory that go with a message of the user's, as the model is given them from now on."""
        self._run("UPDATE messages SET memory=? WHERE id=?",
                  (json.dumps(memory, ensure_ascii=False) if memory is not None else None, message_id))

    def delete_messages_from(self, chat_id, message_id):
        """Delete message_id and everything after it in the chat."""
        self._run("DELETE FROM messages WHERE chat_id=? AND id>=?", (chat_id, message_id))

    # ---- messages waiting for the reply in progress to end ---------------------------------
    @staticmethod
    def _queued(row):
        if row:
            row["attachments"] = json.loads(row["attachments"]) if row.get("attachments") else []
            row["steer"] = bool(row["steer"])
            row["voice"] = bool(row.get("voice"))
        return row

    def list_queue(self, chat_id):
        """In the order they will be sent: one that is to cut in first."""
        rows = self._all("SELECT * FROM queue WHERE chat_id=? ORDER BY steer DESC, id", (chat_id,))
        return [self._queued(row) for row in rows]

    def add_queued(self, chat_id, content, attachments=None, search=None, steer=False, voice=False):
        cur = self._run(
            "INSERT INTO queue(chat_id, content, attachments, search, steer, created, voice) VALUES(?, ?, ?, ?, ?, ?, ?)",
            (chat_id, content, json.dumps(attachments) if attachments else None, search, int(bool(steer)), time.time(),
             int(bool(voice))),
        )
        return cur.lastrowid

    def take_queued(self, chat_id, queue_id=None):
        """Removes and returns the next queued message of a chat, or the given one. None when there is none."""
        with self.lock:
            if queue_id is None:
                row = self._one("SELECT * FROM queue WHERE chat_id=? ORDER BY steer DESC, id LIMIT 1", (chat_id,))
            else:
                row = self._one("SELECT * FROM queue WHERE chat_id=? AND id=?", (chat_id, queue_id))
            if row:
                self._run("DELETE FROM queue WHERE id=?", (row["id"],))
            return self._queued(row)

    def set_steer(self, chat_id, queue_id=None, steer=True):
        """Marks one queued message (or, with no id, all of a chat's) as cutting in or not. True when one changed."""
        if queue_id is None:
            return self._run("UPDATE queue SET steer=? WHERE chat_id=?", (int(steer), chat_id)).rowcount > 0
        return self._run("UPDATE queue SET steer=? WHERE chat_id=? AND id=?", (int(steer), chat_id, queue_id)).rowcount > 0

    # ---- sessions ------------------------------------------------------------------------
    def add_session(self, token_hash, lifetime, agent, address):
        now = time.time()
        session_id = secrets.token_urlsafe(6)
        self._run(
            "INSERT INTO sessions(id, token_hash, created, last_seen, expires, agent, address) VALUES(?,?,?,?,?,?,?)",
            (session_id, token_hash, now, now, now + lifetime, agent[:200], address[:64]),
        )
        return session_id

    def find_session(self, token_hash):
        return self._one("SELECT * FROM sessions WHERE token_hash=?", (token_hash,))

    def refresh_session(self, session_id, lifetime, address):
        now = time.time()
        self._run(
            "UPDATE sessions SET last_seen=?, expires=?, address=? WHERE id=?",
            (now, now + lifetime, address[:64], session_id),
        )

    def list_sessions(self):
        self._run("DELETE FROM sessions WHERE expires<?", (time.time(),))
        return self._all("SELECT id, created, last_seen, expires, agent, address FROM sessions ORDER BY last_seen DESC")

    def delete_session(self, session_id):
        self._run("DELETE FROM sessions WHERE id=?", (session_id,))

    def delete_other_sessions(self, keep_id):
        self._run("DELETE FROM sessions WHERE id<>?", (keep_id or "",))
