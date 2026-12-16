"""The model's calls on the folder qchat was opened in, carried out here, on this computer.

Every path is held inside that folder: it is resolved (links followed) and refused when it ends up
anywhere else. Reading needs nothing more than the chat's setting; qchat asks before a write unless
the chat was told otherwise.
"""
import difflib
import fnmatch
import os
import re
from pathlib import Path

MAX_FILE = 2_000_000    # bytes of a file that is read or searched
MAX_TEXT = 15_000       # characters given to the model from one call
MAX_ENTRIES = 600       # of a listing
MAX_MATCHES = 150       # of a search
SKIP_DIRS = {".git", "node_modules", "__pycache__", ".venv", "venv", ".mypy_cache", ".pytest_cache", "target", ".gradle"}


class Refused(Exception):
    pass


class Folder:
    def __init__(self, root=None):
        self.root = Path(root or os.getcwd()).resolve()

    def name(self):
        home = str(Path.home())
        text = str(self.root)
        return "~" + text[len(home):] if text == home or text.startswith(home + os.sep) else text

    def inside(self, path, must_exist=True):
        """The real path for what the model named, or Refused when that is not in the folder."""
        if not isinstance(path, str) or "\x00" in path:
            raise Refused("that is not a path")
        raw = Path(path or ".")
        full = (raw if raw.is_absolute() else self.root / raw).resolve()
        if full != self.root and self.root not in full.parents:
            raise Refused(f"{path} is outside the folder; only {self.name()} can be used")
        if must_exist and not full.exists():
            raise Refused(f"there is no {path} in the folder")
        return full

    def rel(self, full):
        return "." if full == self.root else str(full.relative_to(self.root))

    @staticmethod
    def text_of(full):
        if full.stat().st_size > MAX_FILE:
            raise Refused(f"{full.name} is too large to read ({full.stat().st_size:,} bytes)")
        data = full.read_bytes()
        if b"\x00" in data[:8000]:
            raise Refused(f"{full.name} is not a text file")
        return data.decode("utf-8", "replace")

    # ---- reading ---------------------------------------------------------------------------
    def list_files(self, path=".", deep=False, **_):
        top = self.inside(path)
        if not top.is_dir():
            raise Refused(f"{path} is a file, not a folder")
        out, more = [], 0
        for folder, dirs, files in os.walk(top):
            dirs[:] = sorted(d for d in dirs if not (deep and d in SKIP_DIRS))
            here = Path(folder)
            if self.root not in here.resolve().parents and here.resolve() != self.root:
                dirs[:] = []
                continue
            for name in sorted(dirs) + sorted(files):
                item = here / name
                if len(out) >= MAX_ENTRIES:
                    more += 1
                    continue
                try:
                    size = "" if item.is_dir() else f"  ({item.stat().st_size:,} bytes)"
                except OSError:
                    size = ""
                out.append(str(item.relative_to(top)) + ("/" if item.is_dir() else "") + size)
            if not deep:
                break
        head = f"{self.rel(top)} in {self.name()}: {len(out) + more} entries"
        return head + "\n" + "\n".join(out) + (f"\n… and {more} more" if more else "") if out else head + " (empty)"

    def read_file(self, path="", start=1, lines=400, **_):
        full = self.inside(path)
        if full.is_dir():
            raise Refused(f"{path} is a folder; list_files shows what is in it")
        rows = self.text_of(full).splitlines()
        start = max(1, start if isinstance(start, int) and not isinstance(start, bool) else 1)
        count = max(1, min(lines if isinstance(lines, int) and not isinstance(lines, bool) else 400, 2000))
        out, used = [], 0
        for n, row in enumerate(rows[start - 1:start - 1 + count], start):
            line = f"{n:>5}  {row}"
            used += len(line) + 1
            if used > MAX_TEXT:
                break
            out.append(line)
        last = start + len(out) - 1
        head = f"{self.rel(full)}: lines {start}-{last} of {len(rows)}" if out else f"{self.rel(full)}: {len(rows)} lines, nothing from line {start}"
        tail = f"\n(more: read_file with start={last + 1})" if out and last < len(rows) else ""
        return head + "\n" + "\n".join(out) + tail

    def search_files(self, regex="", path=".", glob=None, **_):
        try:
            wanted = re.compile(regex)
        except re.error as exc:
            raise Refused(f"the pattern is not a regular expression: {exc}")
        top = self.inside(path)
        files = [top] if top.is_file() else None
        out, used, seen = [], 0, 0
        walk = [(str(top.parent), [], [top.name])] if files else os.walk(top)
        for folder, dirs, names in walk:
            dirs[:] = sorted(d for d in dirs if d not in SKIP_DIRS)
            for name in sorted(names):
                if glob and not fnmatch.fnmatch(name, glob):
                    continue
                full = Path(folder) / name
                try:
                    real = full.resolve()
                    if self.root not in real.parents or not real.is_file() or real.stat().st_size > MAX_FILE:
                        continue
                    text = self.text_of(real)
                except (OSError, Refused):
                    continue
                seen += 1
                for n, row in enumerate(text.splitlines(), 1):
                    if wanted.search(row):
                        line = f"{self.rel(full)}:{n}: {row.strip()[:300]}"
                        used += len(line) + 1
                        if len(out) >= MAX_MATCHES or used > MAX_TEXT:
                            return "\n".join(out) + "\n… more matches: narrow the pattern or the path"
                        out.append(line)
        return "\n".join(out) if out else f"no match in {seen} files"

    # ---- writing ---------------------------------------------------------------------------
    def change(self, name, args):
        """What a write would do, without doing it: (real path, the text before or None, the text after)."""
        path = args.get("path", "")
        full = self.inside(path, must_exist=False)
        if full == self.root or full.is_dir():
            raise Refused(f"{path} is a folder")
        before = self.text_of(full) if full.exists() else None
        if name == "write_file":
            return full, before, args.get("content", "")
        if before is None:
            raise Refused(f"there is no {path} in the folder")
        old, new = args.get("old_text", ""), args.get("new_text", "")
        found = before.count(old) if old else 0
        if found != 1:
            raise Refused(f"old_text is in {path} {found} times; it has to be there exactly once" if found else f"old_text is not in {path}")
        return full, before, before.replace(old, new, 1)

    def diff(self, name, args, limit=400):
        """The change as lines starting with +, - or a space, for the question put to the user."""
        full, before, after = self.change(name, args)
        rows = list(difflib.unified_diff((before or "").splitlines(), after.splitlines(), lineterm="", n=2))[2:]
        head = f"{'change' if before is not None else 'new file'} {self.rel(full)}"
        if before is None:
            rows = ["+" + row for row in after.splitlines()]
        return head, rows[:limit] + ([f"… {len(rows) - limit} more lines"] if len(rows) > limit else [])

    def write(self, name, args):
        full, before, after = self.change(name, args)
        full.parent.mkdir(parents=True, exist_ok=True)
        if self.root not in full.parent.resolve().parents and full.parent.resolve() != self.root:
            raise Refused("that is outside the folder")
        part = full.with_name(full.name + ".qchat-part")
        part.write_text(after, encoding="utf-8")
        if before is not None:
            os.chmod(part, full.stat().st_mode & 0o7777)
        os.replace(part, full)
        was, now = len((before or "").splitlines()), len(after.splitlines())
        return f"{'Changed' if before is not None else 'Created'} {self.rel(full)} ({now} lines" + (f", was {was})" if before is not None else ")")

    # ---- one call ---------------------------------------------------------------------------
    WRITES = ("write_file", "edit_file")

    def run(self, call):
        """Carries out {"name", "args"}. Returns (text for the model, whether it failed)."""
        name, args = call.get("name"), call.get("args") if isinstance(call.get("args"), dict) else {}
        try:
            if name in self.WRITES:
                return self.write(name, args), False
            if name in ("list_files", "read_file", "search_files"):
                return getattr(self, name)(**args), False
            return f"there is no {name} here", True
        except Refused as exc:
            return str(exc), True
        except (OSError, TypeError, ValueError) as exc:
            return f"it did not work: {exc}", True
