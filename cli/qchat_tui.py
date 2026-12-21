"""The full-screen side of qchat: takes over the terminal, shows the conversation formatted, a box to type in.

Loaded by ./qchat when it is run in a terminal without a question. Standard library only (curses).

Keys: Enter sends, Alt-Enter (or Ctrl-J) starts a new line, PgUp/PgDn (and the wheel, while the box is
empty) scroll, Up/Down recall earlier messages, Ctrl-C stops a reply or, when none is being written,
leaves. Ctrl-D leaves too. A line that starts with / is a command; /help lists them.
"""

import base64
import curses
import json
import locale
import os
import queue
import re
import shutil
import subprocess
import sys
import threading
import time
import unicodedata
from pathlib import Path

HELP = """**Commands**
- `/new` start a new chat · `/chats` list chats · `/open N` go to one of the list
- `/title TEXT` name this chat · `/delete` delete it
- `/file PATH` attach a text file to the next message
- `/think [LEVEL]` how hard the model thinks (off, low, medium, high, …; no level: the server's own)
- `/tools [SOURCE MODE]` what the model may use here; MODE is off, ask or allow
- `/expand` open or fold everything: thinking, tool calls, long messages (also Ctrl-O)
- `/redo` write the last reply again · `/stop` stop a reply
- `/context` what fills the context · `/compact` turn the older part into notes now
- `/model [NAME|MODE|off]` the model: state, switch to another model, start in a mode, stop
- `/quit` leave

**Keys** Enter sends · Alt-Enter new line · PgUp/PgDn scroll · Up/Down earlier messages ·
Ctrl-O opens or folds everything · Tab picks one block (Enter opens or folds it, Esc goes back) ·
Shift-Tab cycles the tools of this chat: off, ask first, without asking ·\nMark text with the mouse and it is copied · the wheel scrolls (Shift+mouse: the terminal's own marking) ·
Ctrl-C stops a reply, or leaves when none is being written · Ctrl-D leaves"""

KEYWORDS = set("""and as assert async await break case catch class const continue def default defer del do elif else
enum except export extends false finally fn for from func function go if impl import in interface is lambda let
local loop match mod module mut new nil none not null or package pass pub raise return self static struct super
switch then this throw true try type typedef use using var void while with yield int float str bool string char
double long unsigned public private protected final end echo fi done esac""".split())
TOKEN = re.compile(r"""(?P<com>(?:\#|//|--\s).*$)|(?P<str>"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|`[^`]*`)|(?P<num>\b\d[\d_.]*\b)|(?P<word>[A-Za-z_][A-Za-z0-9_]*)""")
HEX = re.compile(r"#[0-9a-fA-F]{6}")
INLINE = re.compile(r"(?P<code>`[^`\n]+`)|(?P<bold>\*\*[^*\n]+\*\*|__[^_\n]+__)|(?P<ital>(?<![\w*])\*[^*\s][^*\n]*\*(?!\w)|(?<!\w)_[^_\s][^_\n]*_(?!\w))"
                    r"|(?P<link>!?\[[^\]\n]*\]\([^)\s]+\))|(?P<strike>~~[^~\n]+~~)")


def width(text):
    return sum(0 if unicodedata.combining(ch) else 2 if unicodedata.east_asian_width(ch) in "WF" else 1 for ch in text)


def clip(text, limit):
    if width(text) <= limit:
        return text
    out, used = [], 0
    for ch in text:
        w = width(ch)
        if used + w > limit - 1:
            break
        out.append(ch)
        used += w
    return "".join(out) + "…"


DEFAULT_LABELS = {"app": "qchat", "you": "you", "prompt": ">", "tool": "⚙", "empty": "What do you want to ask?",
                  "thinking": "thinking…", "thought": "thought"}
# the names a theme can colour, and the terminal's own colour each falls back to
ROLES = {"accent": curses.COLOR_CYAN, "accent2": curses.COLOR_MAGENTA, "code": curses.COLOR_GREEN, "warn": curses.COLOR_YELLOW,
         "string": curses.COLOR_YELLOW, "keyword": curses.COLOR_MAGENTA, "number": curses.COLOR_CYAN, "user": curses.COLOR_BLUE,
         "text": -1, "dim": -1, "bar_fg": -1, "bar_bg": -1}


def theme_files():
    """Where the look comes from: qchat's own theme file."""
    return (Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "qchat" / "theme.json",)


def load_theme():
    """{"colors": {role: "#rrggbb"}, "labels": {...}}; both empty when there is nothing to read (the terminal's colours are used)."""
    (own,) = theme_files()
    try:
        data = json.loads(own.read_text())
        colors = {k: v for k, v in (data.get("colors") or {}).items() if k in ROLES and HEX.fullmatch(str(v))}
        labels = {k: str(v)[:60] for k, v in (data.get("labels") or {}).items() if k in DEFAULT_LABELS and v}
        return {"colors": colors, "labels": labels}
    except (OSError, ValueError, AttributeError):
        return {"colors": {}, "labels": {}}


def theme_stamp():
    out = []
    for path in theme_files():
        try:
            out.append(path.stat().st_mtime_ns)
        except OSError:
            out.append(0)
    return tuple(out)


def nearest_256(r, g, b):
    """The closest of the terminal's 256 fixed colours, for terminals whose colours cannot be set."""
    steps = (0, 95, 135, 175, 215, 255)
    cube = [min(range(6), key=lambda i: abs(steps[i] - v)) for v in (r, g, b)]
    grey = min(range(24), key=lambda i: abs(8 + 10 * i - (r + g + b) / 3))
    cube_rgb, grey_v = [steps[i] for i in cube], 8 + 10 * grey
    if sum((a - c) ** 2 for a, c in zip((r, g, b), cube_rgb)) <= sum((a - grey_v) ** 2 for a in (r, g, b)):
        return 16 + 36 * cube[0] + 6 * cube[1] + cube[2]
    return 232 + grey


def vram_lines(st):
    """One line for each model: what it takes of the graphics memory in each mode, as the server estimates it."""
    lines = []
    for m in st.get("models") or []:
        sizes = m.get("vram") or {}
        parts = [f"{mode} {sizes[mode]:,}" for mode in m.get("modes") or [] if sizes.get(mode)]
        if sizes.get("") and not m.get("modes"):
            parts = [f"{sizes['']:,}"]
        if parts:
            lines.append((m.get("label") or "The model") + ": " + " · ".join(parts) + " MiB")
    return lines


class Look:
    """The colours, as curses attributes, and the words of the theme."""

    def __init__(self):
        curses.start_color()
        try:
            curses.use_default_colors()
            self.back = -1
        except curses.error:
            self.back = curses.COLOR_BLACK
        self.stamp = None
        self.load()

    def changed(self):
        return theme_stamp() != self.stamp

    def colour(self, slot, value):
        """A curses colour number for "#rrggbb"."""
        r, g, b = (int(value[i:i + 2], 16) for i in (1, 3, 5))
        if curses.COLORS >= 256 and curses.can_change_color():
            try:
                curses.init_color(slot, r * 1000 // 255, g * 1000 // 255, b * 1000 // 255)
                return slot
            except curses.error:
                pass
        return nearest_256(r, g, b) if curses.COLORS >= 256 else -1

    def load(self):
        self.stamp = theme_stamp()
        theme = load_theme()
        self.labels = dict(DEFAULT_LABELS, **theme["labels"])
        colors, themed = theme["colors"], bool(theme["colors"])
        numbers = {}
        for n, (role, fallback) in enumerate(ROLES.items()):
            numbers[role] = self.colour(200 + n, colors[role]) if role in colors else fallback
        self.a = a = {"": 0, "bold": curses.A_BOLD, "ital": getattr(curses, "A_ITALIC", curses.A_UNDERLINE), "under": curses.A_UNDERLINE}

        def pair(n, fg, bg=None):
            try:
                curses.init_pair(n, fg, self.back if bg is None else bg)
                return curses.color_pair(n)
            except curses.error:
                return 0

        for n, role in enumerate(("accent", "accent2", "code", "warn", "string", "keyword", "number", "user"), 1):
            a[role] = pair(n, numbers[role])
        a["str"], a["key"], a["num"] = a["string"], a["keyword"], a["number"]
        a["text"] = pair(20, numbers["text"]) if numbers["text"] != -1 else 0
        a["dim"] = pair(21, numbers["dim"]) if numbers["dim"] != -1 else curses.A_DIM
        a["bar"] = pair(22, numbers["bar_fg"], numbers["bar_bg"]) if themed and numbers["bar_bg"] != -1 else curses.A_REVERSE
        a[""] = a["text"]
        a["bold"] |= a["text"]
        a["ital"] |= a["text"]
        a["under"] |= a["text"]
        a["head"] = a["accent"] | curses.A_BOLD
        a["com"] = a["dim"]
        a["you"] = a["user"] | curses.A_BOLD


# ---- text to lines ------------------------------------------------------------------------------
# the commands, for the list that opens when a line starts with "/": name, what follows it, what it does
COMMANDS = [("new", "", "start a new chat"), ("chats", "", "list the chats"), ("open", "N", "go to a chat of the list"),
            ("title", "TEXT", "name this chat"), ("delete", "", "delete this chat"), ("file", "PATH", "attach a text file to the next message"),
            ("think", "[LEVEL]", "how hard the model thinks: off, low, medium, high…"),
            ("tools", "[SOURCE MODE]", "what the model may use here: off, ask or allow"),
            ("expand", "", "open or fold thinking, tool calls and long messages"), ("redo", "", "write the last reply again"),
            ("stop", "", "stop the reply"), ("context", "", "what fills the context"), ("compact", "", "turn the older part into notes now"),
            ("model", "[MODE|off]", "the model: state, start in a mode, stop"), ("help", "", "the commands and the keys"), ("quit", "", "leave")]


def span(seconds):
    """0.4s, 12s, 3m 05s."""
    if seconds < 10:
        return f"{seconds:.1f}s"
    return f"{seconds:.0f}s" if seconds < 60 else f"{int(seconds // 60)}m {int(seconds % 60):02d}s"


def inline(text, base=""):
    """Markdown inside a line -> [(text, style)]."""
    out, at = [], 0
    for m in INLINE.finditer(text):
        if m.start() > at:
            out.append((text[at:m.start()], base))
        kind, raw = m.lastgroup, m.group()
        if kind == "code":
            out.append((raw[1:-1], "code"))
        elif kind == "bold":
            out.append((raw[2:-2], "bold"))
        elif kind == "ital":
            out.append((raw[1:-1], "ital"))
        elif kind == "strike":
            out.append((raw[2:-2], "dim"))
        else:
            image = raw.startswith("!")
            label, url = raw[2 if image else 1:].split("](", 1)
            out.append((("image: " if image else "") + (label or url[:-1]), "under"))
            if url[:-1] != label:
                out.append((" (" + url[:-1] + ")", "dim"))
        at = m.end()
    if at < len(text):
        out.append((text[at:], base))
    return out


def wrap(segments, limit, first="", rest="", lead_style="dim"):
    """Word-wraps styled segments to lines of [(text, style)], with a prefix on the first and the later lines."""
    limit = max(8, limit)
    lines, line, used = [], [(first, lead_style)] if first else [], width(first)
    for text, style in segments:
        for piece in re.findall(r"\s+|\S+", text):
            w = width(piece)
            if piece.isspace():
                if used + w <= limit and line and used > width(rest if lines else first):
                    line.append((" ", style))
                    used += 1
                continue
            while w > limit - width(rest):  # a word longer than a line: cut it
                room = max(1, limit - used)
                line.append((piece[:room], style))
                lines.append(line)
                piece, line, used = piece[room:], [(rest, lead_style)] if rest else [], width(rest)
                w = width(piece)
            if used + w > limit:
                while line and line[-1][0] == " ":
                    line.pop()
                lines.append(line)
                line, used = [(rest, lead_style)] if rest else [], width(rest)
            line.append((piece, style))
            used += w
    lines.append(line)
    return lines


def code_line(text, limit):
    """One line of code, coloured, cut into pieces that fit."""
    segments, at = [], 0
    for m in TOKEN.finditer(text):
        if m.start() > at:
            segments.append((text[at:m.start()], "code"))
        kind, raw = m.lastgroup, m.group()
        style = "com" if kind == "com" else "str" if kind == "str" else "num" if kind == "num" else "key" if raw in KEYWORDS else "code"
        segments.append((raw, style))
        at = m.end()
    if at < len(text):
        segments.append((text[at:], "code"))
    lines, line, used = [], [("│ ", "dim")], 2
    for raw, style in segments:
        raw = raw.replace("\t", "    ")
        while raw:
            room = limit - used
            if room <= 0:
                lines.append(line)
                line, used, room = [("│ ", "dim")], 2, limit - 2
            part = raw[:room]
            line.append((part, style))
            used += width(part)
            raw = raw[len(part):]
    lines.append(line)
    return lines


def markdown(text, limit, base=""):
    lines, rows, i = [], text.split("\n"), 0
    while i < len(rows):
        row = rows[i]
        stripped = row.strip()
        fence = re.match(r"^\s*(```|~~~)\s*([\w+#.-]*)", row)
        if fence:
            lines.append([("┌ " + (fence.group(2) or "code"), "dim")])
            i += 1
            while i < len(rows) and not rows[i].strip().startswith(fence.group(1)):
                lines.extend(code_line(rows[i], limit))
                i += 1
            lines.append([("└", "dim")])
            i += 1
            continue
        heading = re.match(r"^(#{1,6})\s+(.*)", stripped)
        item = re.match(r"^(\s*)([-*+]|\d+[.)])\s+(.*)", row)
        if not stripped:
            lines.append([])
        elif heading:
            lines.extend(wrap([(re.sub(r"[*_`]", "", heading.group(2)), "head")], limit))
        elif re.fullmatch(r"([-*_])(\s*\1){2,}", stripped):
            lines.append([("─" * min(limit, 40), "dim")])
        elif stripped.startswith(">"):
            lines.extend(wrap(inline(stripped.lstrip("> "), "dim"), limit, "▏ ", "▏ "))
        elif stripped.startswith("|") and stripped.endswith("|"):
            if not re.fullmatch(r"[|:\-\s]+", stripped):
                cells = [c.strip() for c in stripped.strip("|").split("|")]
                lines.append([(clip("  " + "  │  ".join(re.sub(r"[*`]", "", c) for c in cells), limit), base)])
        elif item:
            indent = " " * min(len(item.group(1)), 8)
            mark = "• " if item.group(2) in "-*+" else item.group(2) + " "
            lines.extend(wrap(inline(item.group(3), base), limit, indent + mark, indent + " " * len(mark), "accent"))
        else:
            lines.extend(wrap(inline(stripped, base), limit))
        i += 1
    return lines


class Item:
    """One thing in the conversation: a message of yours, a reply, a note, a tool call."""

    def __init__(self, kind, text="", **more):
        self.kind, self.text = kind, text
        self.thoughts, self.think_s, self.live, self.extra = "", 0.0, False, ""
        # of a call: what it was given (the code, the arguments), a short form of that, whether it failed
        self.detail, self.summary, self.failed = "", "", False
        # how long the step took and what it cost: pieces of thinking, pieces of text, seconds writing or running
        self.think_n, self.text_n, self.took = 0, 0, 0.0
        self.open = None  # opened or folded by hand; None: as everything else is
        self.__dict__.update(more)
        self.cache = None

    FOLD_USER = 8   # a message of yours longer than this many lines is folded
    FOLD_OUT = 400  # the most lines of a call's output shown when it is open

    def foldable(self):
        """Whether there is something to open: thinking, what a call was given and gave back, a long message."""
        if self.kind == "model":
            return bool(self.thoughts.strip()) and not (self.live and not self.text)
        if self.kind == "call":
            return bool(self.detail) or len(self.extra.splitlines()) > 1
        return self.kind == "user" and self.text.count("\n") >= self.FOLD_USER

    def lines(self, limit, open_all, labels=DEFAULT_LABELS, stamp=None):
        opened = self.open if self.open is not None else open_all
        key = (limit, opened, len(self.text), len(self.thoughts), self.live, self.extra, stamp)
        if self.cache and self.cache[0] == key:
            return self.cache[1]
        out, hint = [], "ctrl+o"
        if self.kind == "user":
            lead = labels["you"] + "  "
            pad = " " * width(lead)
            rows = self.text.split("\n")
            folded = len(rows) > self.FOLD_USER and not opened
            for n, row in enumerate(rows[:4] if folded else rows):
                out.extend(wrap([(row, "")], limit, lead if n == 0 else pad, pad, "you"))
            if folded:
                out.append([(pad + f"… +{len(rows) - 4} lines ({hint} to expand)", "dim")])
            if self.extra:
                out.append([(pad + self.extra, "dim")])
        elif self.kind == "model":
            if self.thoughts.strip():
                writing = self.live and not self.text
                if writing:
                    out.append([("∴ " + labels["thinking"], "dim")])
                    rows = markdown(self.thoughts.strip(), limit - 2, "dim")
                    out.extend([[("  ", "dim")] + [(t, "dim") for t, _ in row] for row in (rows if opened else rows[-6:])])
                else:
                    took = (f" for {span(self.think_s)}" if self.think_s >= 1 else "") + (f" · {self.think_n:,} tokens" if self.think_n else "")
                    out.append([("∴ " + labels["thought"] + took, "dim")] + ([] if opened else [(f"  ({hint} to expand)", "dim")]))
                    if opened:
                        out.extend([[("  ", "dim")] + [(t, "dim") for t, _ in row] for row in markdown(self.thoughts.strip(), limit - 2, "dim")])
                if self.text or opened:
                    out.append([])
            if self.text.strip():
                for n, row in enumerate(markdown(self.text.strip("\n"), limit - 2)):
                    out.append([("● " if n == 0 else "  ", "accent")] + row)
            if self.extra:
                out.append([("  " + self.extra, "dim")])
        elif self.kind == "call":
            spent = f"  {span(self.took)}" if self.took >= 0.05 else ""
            head = [(self.text, "bold")] + ([("(" + clip(" ".join(self.summary.split()), max(10, limit - width(self.text) - width(spent) - 8)) + ")", "")] if self.summary else [])
            head += [(spent, "dim")] if spent else []
            out.extend(wrap(head, limit, labels["tool"] + " ", "  ", "warn" if self.failed else "accent2"))
            rows = self.extra.splitlines() or ["(no output)"]
            if opened:
                if self.detail:
                    out.extend([[("  ", "")] + row for row in markdown("```\n" + self.detail + "\n```", limit - 2)])
                for n, row in enumerate(rows[:self.FOLD_OUT]):
                    out.append([("  ⎿  " if n == 0 else "     ", "dim"), (clip(row, limit - 5), "warn" if self.failed else "dim")])
                if len(rows) > self.FOLD_OUT:
                    out.append([(f"     … +{len(rows) - self.FOLD_OUT} lines", "dim")])
            else:
                more = len(rows) - 1
                tail = f"  … +{more} line{'s' if more != 1 else ''} ({hint} to expand)" if more > 0 else f"  ({hint} to expand)" if self.detail else ""
                out.append([("  ⎿  ", "dim"), (clip(rows[0], max(10, limit - 5 - width(tail))), "warn" if self.failed else "dim"), (tail, "dim")])
        elif self.kind == "warn":
            out.extend(wrap([(self.text, "warn")], limit))
        else:
            out.extend(markdown(self.text, limit, "dim") if self.kind == "note" else markdown(self.text, limit))
        out.append([])
        self.cache = (key, out)
        return out


class Tui:
    def __init__(self, q, server, chat_id, files):
        self.q, self.server, self.chat_id = q, server, chat_id
        self.files = list(files)
        self.chat, self.items, self.listed = None, [], []
        self.inbox = queue.Queue()
        self.buf, self.cur, self.history, self.hist_at = "", 0, [], None
        self.scroll, self.show_thoughts, self.status = 0, False, {}
        self.sources, self.defaults, self.ctx = [], {}, None  # the server's tool sources; new chats' modes; context in use
        self.focus, self.details = None, {}
        self.menu_at, self.menu_for, self.menu_shut = 0, None, None  # the list of commands under a "/"
        self.step = None  # what is going on right now: [words, since when, tokens so far]
        self.sel, self.dragging, self.flash = None, False, ("", 0.0)  # text marked with the mouse; a word shown for a moment  # the block picked with Tab; what each call of the reply was asked with
        self.writing, self.asking, self.reply, self.started = False, None, None, 0.0
        self.said = 0  # how much of the reply's answer has arrived, to take back what turns out to be a step
        self.pasting, self.quit = False, False

    # ---- threads ---------------------------------------------------------------------------
    def bg(self, func, *args):
        def run():
            try:
                func(*args)
            except self.q.Failed as exc:
                self.inbox.put(("warn", str(exc)))
            except Exception as exc:  # noqa: BLE001  (a thread must not die silently)
                self.inbox.put(("warn", f"That did not work: {exc!r}"))
        threading.Thread(target=run, daemon=True).start()

    def poll(self):
        while not self.quit:
            try:
                self.inbox.put(("status", self.server.call("GET", "/api/status", timeout=8)))
            except self.q.Failed:
                self.inbox.put(("status", {"state": "unreachable"}))
            time.sleep(6)

    def do_send(self, text, more):
        if self.chat_id is None:
            chat = self.q.new_chat(self.server)
            self.chat_id = chat["id"]
            self.inbox.put(("chat", chat))
        body = dict(more, local_files=True)
        if text is not None:
            body["content"] = text
        if self.files:
            body["attachments"], self.files = self.files, []
        try:
            view = self.server.call("POST", f"/api/chats/{self.chat_id}/send", body)
        except self.q.Failed:
            self.inbox.put(("over", None))
            raise
        self.inbox.put(("chat", view.get("chat")))
        self.do_follow(self.chat_id)

    def do_follow(self, chat_id):
        try:
            again = True
            while again:
                again = False
                for event in self.server.events(chat_id):
                    self.inbox.put(("event", event))
                    if event.get("t") == "end" and event.get("next"):
                        again = True
        finally:
            self.inbox.put(("over", None))

    # ---- what arrives ----------------------------------------------------------------------
    def note(self, text, kind="note"):
        self.items.append(Item(kind, text))
        self.scroll = 0

    def take(self, what, data):
        if what == "status":
            self.status = data
        elif what == "sources":
            self.sources, self.defaults = data.get("sources") or [], data.get("default") or {}
        elif what == "ctx":
            self.ctx = data
        elif what == "warn":
            self.note(data, "warn")
        elif what == "note":
            self.note(data)
        elif what == "chat" and data:
            self.chat = data
            state = self.q.load_state()
            state["last_chat"] = data["id"]
            self.q.save_state(state)
        elif what == "view":
            self.open_view(data)
        elif what == "over":
            self.writing, self.asking, self.step, self.said = False, None, None, 0
            self.refresh_ctx()
            if self.reply:
                self.reply.live = False
                self.reply = None
        elif what == "job":
            self.items[-1].text = data
            self.items[-1].cache = None
        elif what == "event":
            self.event(data)

    def doing(self, words, count=0, more=""):
        """What is going on, for the line under the conversation. The clock starts when the words change."""
        if self.step is None or self.step[0] != words:
            self.step = [words, time.monotonic(), 0, more]
        self.step[2] += count
        self.step[3] = more

    def close_step(self):
        """The block being written is over (a call comes, or the end): what it took stands under it."""
        r, now = self.reply, time.monotonic()
        if r is None or not r.live:
            return
        r.live = False
        if r.thoughts and not r.think_s:
            r.think_s = now - self.started
        if r.text_n and not r.extra:
            r.took = now - (r.wrote_at or self.started)
            r.extra = f"{r.text_n:,} tokens · {span(r.took)}"

    def event(self, event):
        kind = event.get("t")
        if self.reply is None and kind in ("r", "c"):
            self.reply = Item("model", live=True)
            self.reply.wrote_at = None
            self.items.append(self.reply)
            self.started = time.monotonic()
        r = self.reply
        if kind == "r":
            if event.get("d", "").strip() or r.thoughts:
                r.thoughts += event.get("d", "")
                r.think_n += 1
            self.doing("Thinking", 1)
        elif kind == "c":
            if r.wrote_at is None:
                r.wrote_at = time.monotonic()
                if r.thoughts:
                    r.think_s = r.wrote_at - self.started
            r.text += event.get("d", "")
            r.text_n += 1
            self.said += len(event.get("d", ""))
            self.doing("Writing", 1)
        elif kind == "answer":
            # a line the model wrote before a tool call was a step, not the answer: the answer is now what
            # this event gives, and the line comes again as thinking
            keep = len(event.get("d") or "")
            drop, self.said = max(0, self.said - keep), keep
            if r is not None and drop:
                r.text = r.text[:max(0, len(r.text) - drop)]
                if not r.text.strip():
                    r.text, r.wrote_at, r.think_s = "", None, 0.0
                    r.think_n, r.text_n = r.think_n + r.text_n, 0
        elif kind == "phase":
            words = {"waking": "Waking the model", "switching": "Waiting for the model switch", "prompt": "Reading the conversation", "compacting": "Making notes of the older part"}.get(event.get("v"))
            if words:
                self.doing(words)
        elif kind == "p":
            self.doing("Reading the conversation", 0, f"{event.get('done') or 0:,} of {event.get('total') or 0:,} tokens")
        elif kind == "s":
            self.call(event)
        elif kind == "compact":
            self.note("The older part of the chat was turned into notes.")
        elif kind == "end":
            stats = event.get("stats") or {}
            self.close_step()
            self.step = None
            last = r or next((i for i in reversed(self.items) if i.kind == "model"), None)
            if last is not None:
                last.live = False
                last.extra = self.totals(stats, event.get("status") == "stopped") or last.extra
            if event.get("error"):
                self.note(event["error"], "warn")
            self.reply = None
            self.said = 0

    def call(self, event):
        state, describe = event.get("state"), self.q.describe(event)
        if state in ("ask", "run", "done", "failed", "need"):
            self.close_step()  # what it wrote so far stands as it is
        if state == "run":
            self.doing("Running " + self.call_title(event), 0, clip(" ".join((event.get("q") or "").split()), 40))
            self.ran_at = time.monotonic()
        elif state == "ask":
            self.step = None
        if event.get("detail"):
            self.details[event.get("i")] = event["detail"]
        if state == "ask":
            self.asking = event
            text = f"**The model wants to {describe}**"
            call = event.get("call") or {}
            if event.get("needs") == "files" and call.get("name") in ("write_file", "edit_file"):
                try:  # what would change, worked out here from the file as it is now
                    head, rows = self.q.folder().diff(call["name"], call.get("args") or {}, 200)
                    text += f"\n{head}\n```diff\n" + "\n".join(rows) + "\n```"
                except Exception as exc:  # the write will fail the same way and the model is told
                    text += f"\n{exc}"
            elif event.get("detail"):
                text += "\n```\n" + event["detail"] + "\n```"
            if event.get("note"):
                text += "\n" + event["note"]
            self.items.append(Item("ask", text))
        elif state == "need":
            self.answer(event, True, False)
        elif state in ("done", "failed"):
            if event.get("error"):
                extra = "not done: " + event["error"]
            elif event.get("kind", "web") == "web":
                extra = "\n".join(f"· {r.get('title') or r.get('url')}  {r.get('url', '')}" for r in (event.get("results") or [])[:8])
            else:
                extra = event.get("out") or ""
            self.items.append(Item("call", self.call_title(event), extra=extra, failed=bool(event.get("error")),
                                   summary=event.get("q") or "", detail=self.details.pop(event.get("i"), "")))
            self.items[-1].took = time.monotonic() - self.ran_at if getattr(self, "ran_at", None) else 0.0
            self.ran_at = None
            self.doing("Waiting for the model")
            self.reply = None  # what the model says next is a new block under the call
        self.scroll = 0

    @staticmethod
    def totals(stats, stopped=False):
        """The line under a finished reply: 2,140 tokens · 13s · 164 tok/s."""
        parts = ["stopped"] if stopped else []
        if stats.get("completion_tokens"):
            parts.append(f"{stats['completion_tokens']:,} tokens")
        if stats.get("total_s"):
            parts.append(span(stats["total_s"]))
        if stats.get("tok_s"):
            parts.append(f"{stats['tok_s']:.0f} tok/s")
        return " · ".join(parts)

    @staticmethod
    def call_title(call):
        kind, label = call.get("kind", "web"), call.get("label") or ""
        return {"web": "Web search", "code": label or "Code", "location": "Location", "skill": "Skill"}.get(kind, label or "Tool")

    def here(self):
        """The folder the model's file calls reach, when the server has them and this chat has them on."""
        if not any(s.get("key") == "files" for s in self.sources) or not ({"files", "edit"} & set(self.tool_modes())):
            return ""
        return self.q.folder().name()

    def answer(self, event, allow, always):
        body = {"index": event.get("i"), "allow": allow}
        if always:
            body["always"] = True
        self.asking = None
        chat = self.chat_id

        def run():
            if allow and event.get("needs") == "files":
                self.q.file_answer(event, body)  # carried out here, in the folder qchat was opened in
            elif allow and event.get("needs"):
                body["problem"] = "this is the terminal client on a computer, it has no position to give"
            self.server.call("POST", f"/api/chats/{chat}/tool", body)
        self.bg(run)

    def open_view(self, view):
        self.chat, self.chat_id, self.items, self.reply = view["chat"], view["chat"]["id"], [], None
        for message in view["messages"]:
            if message["role"] == "user":
                files = ", ".join(a["name"] for a in message.get("attachments") or [])
                self.items.append(Item("user", message.get("content") or "", extra="with " + files if files else ""))
            else:
                for call in message.get("searches") or []:
                    described = self.q.describe(call)
                    sources = "\n".join(f"· {r.get('title') or r.get('url')}  {r.get('url', '')}" for r in (call.get("results") or [])[:8])
                    self.items.append(Item("call", self.call_title(call), failed=bool(call.get("error")), detail=call.get("detail") or "",
                                           summary=call.get("query") or "",
                                           extra=("not done: " + call["error"]) if call.get("error") else call.get("out") or sources))
                stats = message.get("stats") or {}
                self.items.append(Item("model", message.get("content") or "", thoughts=message.get("reasoning") or "",
                                       think_s=stats.get("think_s") or 0.0, extra=self.totals(stats, message.get("status") == "stopped")))
        self.take("chat", view["chat"])
        self.scroll = 0
        self.refresh_ctx()
        if view.get("live"):
            self.items.pop()  # the reply being written is shown from its events, from the start
            self.writing = True
            self.bg(self.do_follow, self.chat_id)

    # ---- what is typed ---------------------------------------------------------------------
    def submit(self):
        text = self.buf.strip("\n")
        self.buf, self.cur, self.hist_at = "", 0, None
        if not text.strip():
            return
        self.history.append(text)
        if text.startswith("/") and not text.startswith("//"):
            try:
                self.command(text.strip())
            except (ValueError, IndexError, KeyError):
                self.note("That did not work. /help lists the commands.", "warn")
            return
        if self.writing:
            self.note("A reply is still being written. Ctrl-C stops it.", "warn")
            self.buf, self.cur = text, len(text)
            return
        files = ", ".join(f["name"] for f in self.files)
        self.items.append(Item("user", text, extra="with " + files if files else ""))
        self.scroll, self.writing = 0, True
        self.step = None
        self.doing("Sending")
        self.bg(self.do_send, text, {})

    def command(self, line):
        name, _, arg = line[1:].partition(" ")
        arg, call, chat = arg.strip(), self.server.call, self.chat_id
        needs_chat = name in ("title", "delete", "redo", "stop", "context", "compact")
        if name in ("quit", "q", "exit"):
            self.quit = True
        elif name == "help":
            self.note(HELP, "plain")
        elif name in ("thoughts", "expand"):
            self.toggle_all()
        elif name == "new":
            self.chat_id = self.chat = self.reply = self.ctx = None
            self.items = []
        elif name == "chats":
            def run():
                self.listed = call("GET", "/api/chats")["chats"][:30]
                rows = [f"{n:>3}{'*' if c.get('pinned') else ' '} {c.get('title') or 'New chat'}{'  (writing)' if c.get('live') else ''}"
                        for n, c in enumerate(self.listed, 1)]
                self.inbox.put(("note", "\n".join(rows) + "\n\n/open N goes to one of them." if rows else "No chats yet."))
            self.bg(run)
        elif name == "open":
            listed = self.listed
            target = listed[int(arg) - 1]["id"] if arg.isdigit() and 0 < int(arg) <= len(listed) else arg
            self.bg(lambda: self.inbox.put(("view", call("GET", f"/api/chats/{target}"))))
        elif name == "file":
            self.files.append(self.q.read_file(arg))
            self.note("Attached to the next message: " + ", ".join(f["name"] for f in self.files))
        elif needs_chat and chat is None:
            self.note("There is no chat yet: send a message first.", "warn")
        elif name == "title":
            self.bg(lambda: self.inbox.put(("chat", call("PATCH", f"/api/chats/{chat}", {"title": arg})["chat"])))
        elif name == "think":
            def run():
                cid = self.chat_id or self.q.new_chat(self.server)["id"]
                self.chat_id = cid
                got = call("PATCH", f"/api/chats/{cid}", {"effort": {"off": "none", "": None}.get(arg, arg or None)})["chat"]
                self.inbox.put(("chat", got))
                self.inbox.put(("note", f"Thinking: {got.get('effort') or 'the server default'}"))
            self.bg(run)
        elif name == "tools":
            def run():
                parts = arg.split()
                got = self.chat
                if len(parts) == 2:
                    cid = self.chat_id or self.q.new_chat(self.server)["id"]
                    self.chat_id = cid
                    body = {"web_search": {"allow": "auto"}.get(parts[1], parts[1])} if parts[0] == "web" else {"tools": {parts[0]: parts[1]}}
                    got = call("PATCH", f"/api/chats/{cid}", body)["chat"]
                    self.inbox.put(("chat", got))
                modes = dict((got or {}).get("tools") or {})
                rows = [f"- `{s['key']}` **{modes.get(s['key'], 'off')}** {s.get('label', '')}"
                        + ("" if s.get("available") else f" (not usable: {s.get('error')})") for s in call("GET", "/api/tools?client=terminal")["sources"]]
                self.inbox.put(("note", "\n".join(rows) + "\n\nChange with `/tools SOURCE off|ask|allow`."))
            self.bg(run)
        elif name == "redo":
            if self.items and self.items[-1].kind == "model":
                self.items.pop()
            self.writing = True
            self.bg(self.do_send, None, {"regenerate": True})
        elif name == "stop":
            self.bg(call, "POST", f"/api/chats/{chat}/stop")
        elif name == "context":
            def run():
                info = call("GET", f"/api/chats/{chat}/context")
                rows = [f"**{info.get('used', 0):,} of {info.get('n_ctx', 0):,} tokens**"]
                rows += [f"- {p.get('part')}: {p['tokens']:,}" for p in info.get("parts") or [] if p.get("tokens")]
                self.inbox.put(("note", "\n".join(rows)))
            self.bg(run)
        elif name == "compact":
            self.bg(call, "POST", f"/api/chats/{chat}/compact")
            self.note("Writing notes on the older part of the chat…")
        elif name == "model":
            def find_model(st, word):
                models = st.get("models") or []
                for m in models:
                    if word in (m.get("id", "").lower(), m.get("label", "").lower(), m.get("label", "").lower().replace(" ", "")):
                        return m
                hits = [m for m in models if m.get("label", "").lower().startswith(word) or m.get("id", "").lower().startswith(word)]
                return hits[0] if len(hits) == 1 else None

            def run():
                if arg:
                    word = arg.lower()
                    st = call("GET", "/api/status")
                    chosen = find_model(st, word) if len(st.get("models") or []) > 1 and word not in (st.get("modes") or []) else None
                    if word in ("off", "stop"):
                        call("POST", "/api/model/stop")
                    elif chosen is not None:
                        call("POST", "/api/model/switch", {"model": chosen["id"]})
                        self.inbox.put(("note", f"Switching to **{chosen.get('label')}**. Loading takes about half a minute to a minute."))
                    else:
                        call("POST", "/api/model/start", {"mode": arg, "replace": True})
                    self.inbox.put(("note", "…"))
                    began = time.monotonic()
                    while True:
                        time.sleep(1)
                        job = call("GET", "/api/status").get("job") or {}
                        phase = {"stopping": "stopping the old model", "starting": "loading", "restoring": "going back to the model that ran before"}.get(job.get("phase"), "")
                        self.inbox.put(("job", (f"*{phase}… {int(time.monotonic() - began)} s*\n\n" if job.get("running") and phase else "")
                                        + "```\n" + (job.get("output") or "…").strip()[-1500:] + "\n```"))
                        if not job.get("running"):
                            break
                    if job.get("error"):
                        self.inbox.put(("note", f"**{job['error']}**" + (" (the model that ran before is back)" if job.get("fell_back") else "")))
                st = call("GET", "/api/status?busy=1")
                self.inbox.put(("status", st))
                vram = st.get("vram") or {}
                models = st.get("models") or []
                listing = ""
                if len(models) > 1:
                    listing = "\n\nModels: " + ", ".join(
                        (f"**{m.get('label')}**" if m.get("id") == st.get("model") else m.get("label", "")) + f" (`{m.get('id')}`)"
                        for m in models) + " · `/model NAME`"
                costs = vram_lines(st)
                self.inbox.put(("note", f"Model: **{self.model_text(st)}**"
                                + (f" · graphics memory {vram['used']:,} of {vram['total']:,} MiB" if vram else "")
                                + (f", {vram['model']:,} of it held by the model" if vram.get("model") else "")
                                + listing
                                + ("\n\nGraphics memory each takes (estimated): " + "; ".join(costs) if costs else "")
                                + ("\n\nModes: " + ", ".join(st.get("modes") or []) + " · `/model MODE`, `/model off`" if st.get("control") else "")))
            self.bg(run)
        elif name == "delete":
            self.bg(call, "DELETE", f"/api/chats/{chat}")
            self.chat_id = self.chat = None
            self.items = [Item("note", "Deleted. The next message starts a new chat.")]
        else:
            self.note(f"No command called /{name}. /help lists them.", "warn")

    # ---- the line at the bottom: what the model may use, and how full the context is -------------
    def refresh_ctx(self):
        chat = self.chat_id
        if chat:
            self.bg(lambda: self.inbox.put(("ctx", dict(self.server.call("GET", f"/api/chats/{chat}/context"), chat=chat))))

    def tool_modes(self):
        """{source: "ask" | "allow"} of this chat, or what a new chat would start with; only sources the server has."""
        modes = (self.chat or {}).get("tools") if self.chat else self.defaults
        usable = {s["key"] for s in self.sources if s.get("available")}
        return {key: mode for key, mode in (modes or {}).items() if key in usable or not self.sources}

    def approval(self):
        """("off" | "ask" | "allow" | "mixed", the words for the bottom line)."""
        modes = self.tool_modes()
        if not self.sources:
            return "off", "no tools on this server"
        if not modes:
            return "off", "tools off"
        # writing files asks unless it was told otherwise by name, and a skill is only read:
        # neither makes a chat "mixed"
        rest = {key: mode for key, mode in modes.items() if key != "edit"} or modes
        names = ", ".join(sorted(key.replace("mcp:", "") for key in rest))
        writes = {"ask": " · writing files asks", "allow": " · writes files without asking"}.get(modes.get("edit") if "edit" in modes and rest is not modes else None, "")
        if set(rest.values()) == {"allow"}:
            return "allow", f"⏵⏵ tools run without asking: {names}{writes}"
        if all(mode == "ask" or key == "skills" for key, mode in rest.items()):
            return "ask", f"⏸ tools ask first: {names}" + (writes if modes.get("edit") == "allow" else "")
        return "mixed", "tools: " + " · ".join(f"{key.replace('mcp:', '')} {mode}" for key, mode in sorted(modes.items()))

    def cycle_approval(self):
        """Shift-Tab: every tool the server has off -> ask first -> without asking -> off, in this chat."""
        if not self.sources:
            return
        now = self.approval()[0]
        target = {"off": "ask", "ask": "allow", "allow": "off", "mixed": "ask"}[now]
        keys = [s["key"] for s in self.sources if s.get("available")]
        wanted = {key: ("allow" if key == "skills" and target == "ask" else target) for key in keys}
        if wanted.get("edit") == "allow":
            wanted["edit"] = "ask"  # writing files is never switched to "without asking" in passing: /tools edit allow says so

        def run():
            cid = self.chat_id or self.q.new_chat(self.server)["id"]
            self.chat_id = cid
            self.inbox.put(("chat", self.server.call("PATCH", f"/api/chats/{cid}", {"tools": wanted})["chat"]))
        self.bg(run)

    def context_text(self):
        """("12% · 8.9k of 72k context", share used or None)."""
        def k(n):
            return f"{n / 1000:.1f}k" if n < 10000 else f"{n / 1000:.0f}k"
        ctx = self.ctx if self.ctx and self.ctx.get("chat") == self.chat_id else None
        size = (ctx or {}).get("n_ctx") or self.status.get("n_ctx")
        if not size:
            return "", None
        if not ctx:
            return f"{k(size)} context", None
        used = ctx.get("used") or 0
        share = min(1.0, used / size)
        cells = round(share * 10)
        notes = " · notes for the older part" if ctx.get("notes") else ""
        return f"{'▰' * cells}{'▱' * (10 - cells)} {share:.0%} · {k(used)} of {k(size)} context{'' if ctx.get('exact', True) else ' (about)'}{notes}", share

    # ---- the mouse: mark text to copy it, wheel to scroll ----------------------------------------
    def mouse(self):
        """A mouse event that curses understood (terminals described as xterm)."""
        try:
            _, x, y, _, state = curses.getmouse()
        except curses.error:
            return
        wheel_down = getattr(curses, "BUTTON5_PRESSED", 0x200000)
        what = ("up" if state & curses.BUTTON4_PRESSED else "down" if state & wheel_down else "press" if state & curses.BUTTON1_PRESSED
                else "release" if state & curses.BUTTON1_RELEASED else "move")
        self.pointer(what, y, x)

    def mouse_report(self, seq):
        """The terminal's own report, "[<button;column;row" + M or m, where curses does not read it (kitty)."""
        try:
            button, x, y = (int(n) for n in seq[2:-1].split(";"))
        except ValueError:
            return
        what = (("down" if button & 1 else "up") if button & 64 else "move" if button & 32
                else ("press" if seq.endswith("M") else "release") if button & 3 == 0 else "")
        if what:
            self.pointer(what, y - 1, x - 1)

    def pointer(self, what, y, x):
        if what == "up":
            self.scroll += 3
        elif what == "down":
            self.scroll = max(0, self.scroll - 3)
        elif what == "press":
            self.sel, self.dragging = [(y, x), (y, x)], True
        elif self.dragging and what == "release":
            self.sel[1], self.dragging = (y, x), False
            text = self.selected()
            if text.strip():
                self.copy(text)
                self.flash = (f"copied {len(text)} characters", time.monotonic() + 2.5)
            else:
                self.sel = None
        elif self.dragging and what == "move":
            self.sel[1] = (y, x)

    def span(self):
        """The marked part of the screen, top to bottom: [(row, first column, last column)]."""
        if not self.sel:
            return []
        (y0, x0), (y1, x1) = sorted(self.sel)
        height, cols = self.screen.getmaxyx()
        y0, y1 = max(1, y0), min(height - 1, y1)
        return [(y, x0 if y == y0 else 0, x1 if y == y1 else cols - 2) for y in range(y0, y1 + 1)]

    def selected(self):
        rows = []
        for y, first, last in self.span():
            try:
                row = self.screen.instr(y, 0).decode("utf-8", "replace")
            except curses.error:
                continue
            rows.append(row[first:last + 1].rstrip())
        # what was marked is text of the conversation: the margin and the marks at its edge are not part of it
        low = min((len(r) - len(r.lstrip(" ▌")) for r in rows if r.strip()), default=0)
        return "\n".join(r[low:] if len(rows) > 1 else r.strip(" ▌") for r in rows).strip("\n")

    @staticmethod
    def copy(text):
        """To the clipboard: through the terminal (OSC 52), and through wl-copy or xclip when there is one."""
        sys.stdout.write("\033]52;c;" + base64.b64encode(text.encode()).decode() + "\a")
        sys.stdout.flush()
        for tool in (["wl-copy"], ["xclip", "-selection", "clipboard"]):
            if shutil.which(tool[0]):
                try:
                    subprocess.run(tool, input=text.encode(), timeout=2, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                except (OSError, subprocess.SubprocessError):
                    pass
                break

    # ---- the list of commands that opens under a "/" ---------------------------------------------
    def menu(self):
        """The commands that fit what is typed, or [] when the list is not open."""
        buf = self.buf
        if self.asking is not None or not buf.startswith("/") or buf.startswith("//") or any(c.isspace() for c in buf) or buf == self.menu_shut:
            return []
        if buf != self.menu_for:
            self.menu_for, self.menu_at = buf, 0
        typed = buf[1:].lower()
        found = [c for c in COMMANDS if c[0].startswith(typed)] + [c for c in COMMANDS if typed in c[0] and not c[0].startswith(typed)]
        self.menu_at = max(0, min(self.menu_at, len(found) - 1))
        return found

    def menu_take(self, run):
        """Tab: the picked command goes into the box. Enter: it runs, unless something has to follow it."""
        name, follows, _ = self.menu()[self.menu_at]
        self.buf = "/" + name + (" " if follows else "")
        self.cur = len(self.buf)
        if run and not (follows and not follows.startswith("[")):
            self.buf = self.buf.strip()
            self.submit()

    # ---- folding ---------------------------------------------------------------------------
    def toggle_all(self):
        """Everything open or everything folded (Ctrl-O); with a block picked, only that one."""
        if self.focus is not None and self.focus in self.items:
            item = self.focus
            item.open = not (item.open if item.open is not None else self.show_thoughts)
            self.reveal = True  # its first line stays in view
            return
        self.show_thoughts = not self.show_thoughts
        for item in self.items:
            item.open = None

    def pick(self, step):
        """Tab and Shift-Tab: move to the block before or after that can be opened."""
        can = [item for item in self.items if item.foldable()]
        if not can:
            self.focus = None
            return
        if self.focus not in can:
            self.focus = can[-1] if step < 0 else can[0]
        else:
            at = can.index(self.focus) + step
            self.focus = can[at] if 0 <= at < len(can) else None
        self.reveal = True

    @staticmethod
    def model_text(st):
        state = st.get("state")
        label = st.get("model_label") if len(st.get("models") or []) > 1 else None
        if state == "ready":
            what = " · ".join(part for part in (label, st.get("mode")) if part) or "running"
            return f"{what}{' · asleep' if st.get('sleeping') else ''}"
        if state == "starting":
            job = st.get("job") or {}
            return f"switching to {job.get('label')}" if job.get("label") else "starting"
        return {"loading": "loading", "unreachable": "server not reachable"}.get(state, "model off")

    def key(self, ch):
        if self.asking is not None:
            if ch in ("y", "Y"):
                self.answer(self.asking, True, False)
            elif ch in ("a", "A"):
                self.answer(self.asking, True, True)
            elif ch in ("n", "N", "\x1b"):
                self.answer(self.asking, False, False)
            elif ch == "\x03":
                self.bg(self.server.call, "POST", f"/api/chats/{self.chat_id}/stop")
            if ch not in ("\x0c", "\x0f", curses.KEY_PPAGE, curses.KEY_NPAGE):  # reading what is asked about still works
                return
        buf, cur = self.buf, self.cur
        if isinstance(ch, str) and ch.isprintable() and self.focus is not None:
            self.focus = None
        if isinstance(ch, int):
            if ch == curses.KEY_LEFT:
                self.cur = max(0, cur - 1)
            elif ch == curses.KEY_RIGHT:
                self.cur = min(len(buf), cur + 1)
            elif ch in (curses.KEY_HOME, curses.KEY_END) and not buf:
                self.scroll = 10 ** 9 if ch == curses.KEY_HOME else 0
            elif ch == curses.KEY_HOME:
                self.cur = buf.rfind("\n", 0, cur) + 1
            elif ch == curses.KEY_END:
                end = buf.find("\n", cur)
                self.cur = len(buf) if end < 0 else end
            elif ch == curses.KEY_BACKSPACE and cur:
                self.buf, self.cur = buf[:cur - 1] + buf[cur:], cur - 1
            elif ch == curses.KEY_DC:
                self.buf = buf[:cur] + buf[cur + 1:]
            elif ch == curses.KEY_BTAB:
                if self.focus is not None:
                    self.pick(1)
                else:
                    self.cycle_approval()
            elif ch == curses.KEY_PPAGE:
                self.scroll += max(1, self.page - 2)
            elif ch == curses.KEY_NPAGE:
                self.scroll = max(0, self.scroll - max(1, self.page - 2))
            elif ch in (curses.KEY_UP, curses.KEY_DOWN):
                up = ch == curses.KEY_UP
                found = self.menu()
                if found:
                    self.menu_at = (self.menu_at + (-1 if up else 1)) % len(found)
                elif not buf and self.hist_at is None and (self.scroll or not self.history or not up):
                    self.scroll = max(0, self.scroll + (3 if up else -3))  # the wheel, in most terminals
                elif "\n" not in buf and self.history:
                    at = len(self.history) if self.hist_at is None else self.hist_at
                    at = max(0, at - 1) if up else at + 1
                    self.hist_at = None if at >= len(self.history) else at
                    self.buf = "" if self.hist_at is None else self.history[at]
                    self.cur = len(self.buf)
            return
        if ch == "\x03":  # Ctrl-C
            if self.writing and self.chat_id:
                self.bg(self.server.call, "POST", f"/api/chats/{self.chat_id}/stop")
            else:
                self.quit = True
        elif ch == "\x04" and not buf:
            self.quit = True
        elif ch == "\x0f":  # Ctrl-O
            self.toggle_all()
        elif ch in ("\t", "\n", "\r") and not self.pasting and self.menu():
            self.menu_take(ch != "\t")
        elif ch == "\t" and not buf:
            self.pick(-1)
        elif ch in ("\n", "\r") and self.focus is not None and not buf:
            self.toggle_all()
        elif ch in ("\n", "\r") and not self.pasting:
            self.submit()
        elif ch in ("\x7f", "\b"):
            if cur:
                self.buf, self.cur = buf[:cur - 1] + buf[cur:], cur - 1
        elif ch == "\x01":
            self.cur = buf.rfind("\n", 0, cur) + 1
        elif ch == "\x05":
            end = buf.find("\n", cur)
            self.cur = len(buf) if end < 0 else end
        elif ch == "\x15":
            self.buf, self.cur = buf[cur:], 0
        elif ch == "\x0b":
            self.buf = buf[:cur]
        elif ch == "\x17":
            cut = len(buf[:cur].rstrip()) - len(buf[:cur].rstrip().rsplit(None, 1)[-1]) if buf[:cur].strip() else 0
            self.buf, self.cur = buf[:cut] + buf[cur:], cut
        elif ch == "\x0c":
            self.screen.clear()
            if os.environ.get("QCHAT_DUMP"):  # for tests: what is on the screen, as text
                self.draw()
                rows = [self.screen.instr(y, 0).decode("utf-8", "replace").rstrip() for y in range(self.screen.getmaxyx()[0])]
                Path(os.environ["QCHAT_DUMP"]).write_text("\n".join(rows) + "\n")
        elif ch in ("\n", "\r") or ch == "\t" or (isinstance(ch, str) and ch.isprintable()):
            ch = "\n" if ch == "\r" else "    " if ch == "\t" else ch
            self.buf, self.cur = buf[:cur] + ch + buf[cur:], cur + len(ch)
            self.hist_at = None

    def escape(self):
        """After an Esc: Alt-Enter (a new line), or the marks a terminal puts around pasted text."""
        self.screen.timeout(15)
        seq = ""
        try:
            while len(seq) < 24:
                ch = self.screen.get_wch()
                if isinstance(ch, int):
                    break
                seq += ch
                if seq in ("\n", "\r") or seq.endswith("~") or (len(seq) > 1 and seq[-1].isalpha()):
                    break
        except curses.error:
            pass
        self.screen.timeout(60)
        if seq in ("\n", "\r"):
            self.buf, self.cur = self.buf[:self.cur] + "\n" + self.buf[self.cur:], self.cur + 1
        elif seq.startswith("[<") and seq[-1] in "Mm":
            self.mouse_report(seq)
            return True
        elif seq == "[200~":
            self.pasting = True
        elif seq == "[201~":
            self.pasting = False
        elif seq == "" and self.asking is not None:
            self.key("\x1b")
        elif seq == "" and self.menu():
            self.menu_shut = self.buf  # Esc shuts the list until the line changes
        elif seq == "":
            self.focus = None  # a lone Esc: back to typing

    # ---- the screen ------------------------------------------------------------------------
    def put(self, y, x, text, attr=0):
        try:
            self.screen.addstr(y, x, text, attr)
        except curses.error:
            pass  # the bottom right corner, or a window that just got smaller

    def draw(self):
        scr, a = self.screen, self.look.a
        height, cols = scr.getmaxyx()
        scr.erase()
        if height < 8 or cols < 24:
            self.put(0, 0, "too small")
            scr.refresh()
            return
        inner = min(cols - 2, 110)
        left = (cols - inner) // 2
        # the box to type in, at the bottom
        prompt = "y yes · a always in this chat · n no" if self.asking is not None else None
        rows, cursor = [], (0, 0)
        if prompt is None:
            count = 0
            for n, part in enumerate(self.buf.split("\n")):
                pieces = [part[i:i + inner - 2] for i in range(0, len(part), inner - 2)] or [""]
                for k, piece in enumerate(pieces):
                    start = count + k * (inner - 2)
                    if start <= self.cur <= start + len(piece) and (k == len(pieces) - 1 or self.cur < start + inner - 2):
                        cursor = (len(rows), self.cur - start)
                    rows.append(piece)
                count += len(part) + 1
        shown = rows[-8:] if rows else [""]
        skipped = len(rows) - len(shown)
        box = len(shown) if prompt is None else 1
        self.page = height - box - 4
        # the top line
        title = (self.chat or {}).get("title") or "New chat"
        right = self.model_text(self.status) if self.status else ""
        files = f" · {len(self.files)} file{'s' if len(self.files) != 1 else ''} attached" if self.files else ""
        self.put(0, 0, " " * (cols - 1), a["bar"])
        self.put(0, 1, clip(f"{self.look.labels['app']} · {title}{files}" + (f" · {self.here()}" if self.here() else ""), cols - width(right) - 4), a["bar"] | curses.A_BOLD)
        self.put(0, max(1, cols - width(right) - 2), right, a["bar"])
        # the conversation
        lines, marked = [], (0, 0)
        for item in self.items:
            rows = item.lines(inner, self.show_thoughts, self.look.labels, self.look.stamp)
            if item is self.focus:
                marked = (len(lines), len(lines) + len(rows) - 1)
            lines.extend(rows)
        if getattr(self, "reveal", False) and self.focus is not None:  # bring the picked block into view
            self.reveal = False
            if not (len(lines) - self.scroll - self.page <= marked[0] and marked[1] <= len(lines) - self.scroll):
                self.scroll = max(0, len(lines) - marked[0] - self.page + 1)
        if self.writing and self.asking is None:  # what is going on, how long, how much: under the conversation while it runs
            words, since, count, more = self.step or ["Working", time.monotonic(), 0, ""]
            mark = "·✢✳✶✻✽✻✶✳✢"[int(time.monotonic() * 6) % 10]
            facts = [span(time.monotonic() - since)] + ([f"↓ {count:,} tokens"] if count else []) + ([more] if more else []) + ["ctrl+c to interrupt"]
            lines.append([(mark + " ", "accent"), (words + "… ", "accent"), ("(" + " · ".join(facts) + ")", "dim")])
            lines.append([])
        if not self.items:
            lines = [[], [(self.look.labels["empty"], "head")], [("/help lists the commands. Ctrl-C leaves.", "dim")]]
        self.scroll = max(0, min(self.scroll, max(0, len(lines) - self.page)))
        end = len(lines) - self.scroll
        top = max(0, end - self.page)
        for y, line in enumerate(lines[top:end], 1):
            if self.focus is not None and marked[0] <= top + y - 1 < marked[1]:
                self.put(y, max(0, left - 1), "▌", a["accent"])
            x = left
            for text, style in line:
                self.put(y, x, text, a.get(style, 0))
                x += width(text)
        # the line between, with what is going on
        folds = any(item.foldable() for item in self.items)
        state = ("waiting for your answer" if self.asking is not None else "enter opens or folds it · tab next · esc back" if self.focus is not None
                 else ("ctrl+o " + ("fold" if self.show_thoughts else "expand") + " all · tab pick one · " if folds else "") + "/help")
        if self.scroll:
            state = f"↑ {self.scroll} lines up · PgDn/End back down"
        if self.flash[1] > time.monotonic():
            state = self.flash[0]
        found = self.menu()
        if found:  # the commands, over the end of the conversation
            room = max(1, min(8, height - box - 5))
            first = max(0, min(self.menu_at - room + 1, len(found) - room)) if self.menu_at >= room else 0
            base = height - box - 2 - min(room, len(found))
            wide = max(width("/" + n + " " + f) for n, f, _ in found) + 3
            for n, (name, follows, what) in enumerate(found[first:first + room]):
                on = first + n == self.menu_at
                self.put(base + n, 0, " " * (cols - 1))
                self.put(base + n, left, ("❯ " if on else "  ") + clip(("/" + name + " " + follows).ljust(wide), inner - 2), (a["accent"] | curses.A_BOLD) if on else a[""])
                self.put(base + n, left + 2 + wide, clip(what, max(0, inner - wide - 3)), a[""] if on else a["dim"])
            state = "↑↓ choose · tab completes · enter runs · esc closes"
        for row, first, last in self.span():  # what the mouse has marked
            try:
                scr.chgat(row, first, max(1, last - first + 1), curses.A_REVERSE)
            except curses.error:
                pass
        y = height - box - 2
        self.put(y, 0, "─" * (cols - 1), a["dim"])
        # the bottom line: what the model may use here, and how full the context is
        kind, words = self.approval()
        fill, share = self.context_text()
        hint = "  (shift+tab to cycle)" if self.sources and cols - width(words) - width(fill) > 30 else ""
        self.put(height - 1, left, clip(words, max(8, cols - width(fill) - 4)), a["warn"] if kind == "allow" else a["accent2"] if kind != "off" else a["dim"])
        self.put(height - 1, left + width(words), hint, a["dim"])
        self.put(height - 1, max(left, cols - width(fill) - 2), fill, a["warn"] if share is not None and share >= 0.8 else a["dim"])
        self.put(y, max(1, cols - width(state) - 3), " " + state + " ", a["dim"])
        if prompt is not None:
            self.put(height - 2, left, prompt, a["warn"] | curses.A_BOLD)
            curses.curs_set(0)
        else:
            for n, row in enumerate(shown):
                self.put(y + 1 + n, left, (clip(self.look.labels["prompt"], 1) + " " if n + skipped == 0 else "  "), a["accent"] | curses.A_BOLD)
                self.put(y + 1 + n, left + 2, row, a[""])
            curses.curs_set(1)
            try:
                scr.move(y + 1 + max(0, cursor[0] - skipped), left + 2 + width(shown[max(0, cursor[0] - skipped)][:cursor[1]]))
            except (curses.error, IndexError):
                pass
        scr.refresh()

    def loop(self, screen):
        self.screen, self.look, self.page = screen, Look(), 10
        curses.raw()  # Ctrl-C arrives as a key: it stops a reply before it leaves
        screen.keypad(True)
        screen.timeout(60)
        curses.mousemask(curses.ALL_MOUSE_EVENTS | curses.REPORT_MOUSE_POSITION)
        curses.mouseinterval(0)
        print("\033[?1002h\033[?1006h", end="", flush=True)  # the mouse is reported while a button is held, to mark text
        print("\033[?2004h", end="", flush=True)  # pasted text is marked, so that its line ends do not send
        threading.Thread(target=self.poll, daemon=True).start()
        self.bg(lambda: self.inbox.put(("sources", self.server.call("GET", "/api/tools?client=terminal", timeout=40))))
        if self.chat_id:
            self.bg(lambda: self.inbox.put(("view", self.server.call("GET", f"/api/chats/{self.chat_id}"))))
        dirty, checked = True, time.monotonic()
        try:
            while not self.quit:
                try:
                    while True:
                        self.take(*self.inbox.get_nowait())
                        dirty = True
                except queue.Empty:
                    pass
                if time.monotonic() - checked > 2:  # the theme file was changed: take the new look at once
                    checked = time.monotonic()
                    if self.look.changed():
                        self.look.load()
                        screen.clear()
                        dirty = True
                if dirty or self.writing:
                    self.draw()
                    dirty = False
                try:
                    ch = screen.get_wch()
                except curses.error:
                    continue
                dirty = True
                if ch == curses.KEY_RESIZE:
                    continue
                if ch == curses.KEY_MOUSE:
                    self.mouse()
                    continue
                if not self.dragging:
                    self.sel = None  # a key: the marking has done its work
                if ch == "\x1b":
                    if self.escape():
                        continue  # the mouse: a marking stays as it is
                else:
                    self.key(ch)
        finally:
            print("\033[?1006l\033[?1002l\033[?2004l", end="", flush=True)


def run(q, server, chat_id=None, files=()):
    """q: the qchat module (its Server, Failed, describe, read_file, load_state, save_state)."""
    locale.setlocale(locale.LC_ALL, "")
    tui = Tui(q, server, chat_id, files)
    curses.wrapper(tui.loop)
