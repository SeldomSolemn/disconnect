"""Model files for phones: what the Android app can download and then run on the phone itself.

The gateway does not run these. It lists the .gguf files of one folder and hands them out, in pieces when
asked (HTTP Range), so that a download that broke off goes on where it stopped.

    <phone_models_dir>/
        Qwen3.5-4B-Q4_K_M.gguf
        manifest.json          optional

Every .gguf in the folder is offered. manifest.json gives a file a better name or other values:

    {"models": [{"filename": "Qwen3.5-4B-Q4_K_M.gguf", "id": "qwen3.5-4b-q4_k_m", "name": "Qwen3.5 4B",
                 "context_default": 8192, "sha256": "..."}]}

"sha256" there pins the file: one that hashes to something else is listed with an error and not handed out.
Without it the gateway's own hash of the file is what the app checks its download against.

What a client gets (GET /api/phone-models) is the shape the app's downloader is built around:

    {"id", "name", "filename", "size_bytes", "sha256", "context_default", "download_url"}

"download_url" is a path on this gateway here. The app takes an absolute https address in the same place, so
a list that points at files hosted elsewhere, each pinned by its SHA-256, needs nothing new in the app.

manifest.json can point a model at such an address with "download_url": "https://...". For a file of the folder,
the app then downloads it from there and checks it against the entry's sha256 (the pinned one, or else the
gateway's own hash of the file). An entry whose file is not in the folder is offered all the same when it has a
file name (or an id), an https download_url, size_bytes and sha256. Only https addresses are passed on: any other
download_url is listed with an error.
"""

import hashlib
import json
import os
import re
import threading
from pathlib import Path
from urllib.parse import urlsplit

CONTEXT_DEFAULT = 8192  # the app lowers it on phones with little memory
ID = re.compile(r"[a-z0-9][a-z0-9._-]{0,79}")
SHA256 = re.compile(r"[0-9a-f]{64}")
CHUNK = 1024 * 1024


class RangeError(Exception):
    """The request asks for bytes the file does not have."""


def model_id(filename):
    """An id made from a file name: lower case, and only what is safe in a URL."""
    stem = filename[:-5] if filename.lower().endswith(".gguf") else filename
    out = re.sub(r"[^a-z0-9._-]+", "-", stem.lower()).strip("-._")
    return (out or "model")[:80]


def byte_range(header, size):
    """The (first, last) bytes a Range header asks for; None for the whole file.

    One range only: a request for several is answered with the whole file, which HTTP allows.
    Raises RangeError when the range lies outside the file.
    """
    if not header:
        return None
    match = re.fullmatch(r"\s*bytes\s*=\s*(\d*)\s*-\s*(\d*)\s*", header)
    if not match or (not match.group(1) and not match.group(2)):
        return None
    first, last = match.group(1), match.group(2)
    if not first:  # the last N bytes
        count = int(last)
        if count == 0:
            raise RangeError()
        return max(0, size - count), size - 1
    first = int(first)
    if first >= size:
        raise RangeError()
    last = min(int(last), size - 1) if last else size - 1
    if last < first:
        return None
    return first, last


class PhoneModels:
    SUFFIXES = (".gguf",)  # the files of the folder that are offered
    ROUTE = "/api/phone-models"  # where the gateway hands them out
    CACHE = "phone-models.json"  # their hashes, kept in the data folder

    def __init__(self, cfg):
        self.dir = self._folder(cfg)
        self.cache_path = Path(cfg["data_dir"]) / self.CACHE
        self.lock = threading.Lock()
        self.hashes = {}  # file name -> {"size", "mtime_ns", "sha256"}
        self.hashing = set()  # file names being read by a worker
        try:
            with open(self.cache_path, encoding="utf-8") as fh:
                data = json.load(fh)
            if isinstance(data, dict):
                self.hashes = {name: row for name, row in data.items() if isinstance(row, dict)}
        except (OSError, ValueError):
            pass

    # ---- the folder ------------------------------------------------------------------------
    @staticmethod
    def _folder(cfg):
        return Path(cfg["phone_models_dir"]).expanduser()

    def _declared(self):
        """manifest.json as {file name: its entry}, and what is wrong with it, if anything."""
        path = self.dir / "manifest.json"
        try:
            with open(path, encoding="utf-8") as fh:
                data = json.load(fh)
        except FileNotFoundError:
            return {}, None
        except (OSError, ValueError) as exc:
            return {}, f"manifest.json could not be read ({type(exc).__name__})"
        rows = data.get("models") if isinstance(data, dict) else data
        if not isinstance(rows, list):
            return {}, 'manifest.json must be {"models": [...]}'
        out = {}
        for row in rows:
            if isinstance(row, dict) and isinstance(row.get("filename"), str):
                out[row["filename"]] = row
            elif isinstance(row, dict) and "filename" not in row and isinstance(row.get("id"), str):
                out.setdefault(None, []).append(row)  # named by its id only: matched to a file below, or remote only
        return out, None

    @staticmethod
    def _https(url):
        """Whether url is an absolute https address with a host."""
        if not isinstance(url, str) or url != url.strip() or any(ch.isspace() for ch in url):
            return False
        try:
            parts = urlsplit(url)
        except ValueError:
            return False
        return parts.scheme == "https" and bool(parts.hostname)

    def _files(self):
        try:
            names = sorted(os.listdir(self.dir), key=str.lower)
        except OSError:
            return []
        out = []
        for name in names:
            path = self.dir / name
            # a file of the folder itself: nothing hidden, and no link that leads out of it
            if name.startswith(".") or not name.lower().endswith(self.SUFFIXES) or path.is_symlink() or not path.is_file():
                continue
            out.append((name, path))
        return out

    def _sha256(self, name, path, stat):
        """The file's hash when it is known; otherwise None, and a worker starts reading the file."""
        with self.lock:
            row = self.hashes.get(name)
            if row and row.get("size") == stat.st_size and row.get("mtime_ns") == stat.st_mtime_ns:
                return row.get("sha256")
            if name in self.hashing:
                return None
            self.hashing.add(name)
        threading.Thread(target=self._hash, args=(name, path, stat), daemon=True, name="phone-model-hash").start()
        return None

    def _hash(self, name, path, stat):
        digest = hashlib.sha256()
        try:
            with open(path, "rb") as fh:
                while True:
                    chunk = fh.read(CHUNK)
                    if not chunk:
                        break
                    digest.update(chunk)
            after = path.stat()
            done = after.st_size == stat.st_size and after.st_mtime_ns == stat.st_mtime_ns  # not written to meanwhile
        except OSError:
            done = False
        with self.lock:
            self.hashing.discard(name)
            if not done:
                return
            self.hashes[name] = {"size": stat.st_size, "mtime_ns": stat.st_mtime_ns, "sha256": digest.hexdigest()}
            snapshot = dict(self.hashes)
        try:
            tmp = self.cache_path.with_suffix(".tmp")
            with open(tmp, "w", encoding="utf-8") as fh:
                json.dump(snapshot, fh)
            os.replace(tmp, self.cache_path)
        except OSError:
            pass  # it is read again after a restart, that is all

    def _entries(self):
        declared, problem = self._declared()
        by_id = list(declared.pop(None, []))
        out, seen, used = [], set(), set()
        for name, path in self._files():
            try:
                stat = path.stat()
            except OSError:
                continue
            row = declared.get(name)
            if row is None:  # an entry that gives only the id the file name makes
                row = next((r for r in by_id if r["id"] == model_id(name) and id(r) not in used), None)
                if row is not None:
                    used.add(id(row))
            row = row or {}
            ident = row.get("id") if isinstance(row.get("id"), str) and ID.fullmatch(row["id"]) else model_id(name)
            base, count = ident, 1
            while ident in seen:  # two files whose names differ only in what an id leaves out
                count += 1
                ident = f"{base[:76]}-{count}"
            seen.add(ident)
            context = row.get("context_default")
            sha = self._sha256(name, path, stat)
            entry = {
                "id": ident,
                "name": row["name"].strip()[:80] if isinstance(row.get("name"), str) and row["name"].strip() else Path(name).stem,
                "filename": name,
                "size_bytes": stat.st_size,
                # null while the gateway is still reading the file for the first time; ask again in a moment
                "sha256": sha,
                "context_default": context if isinstance(context, int) and 256 <= context <= 1_000_000 else CONTEXT_DEFAULT,
                "download_url": f"{self.ROUTE}/{ident}/file",
            }
            pinned = row.get("sha256")
            if pinned is not None:
                pinned = pinned.strip().lower() if isinstance(pinned, str) else ""
                if not SHA256.fullmatch(pinned):
                    entry["error"] = "manifest.json has a sha256 for this file that is not 64 hex digits."
                elif sha is not None and sha != pinned:
                    entry["error"] = "The file on the server does not match the sha256 in manifest.json."
            if stat.st_size == 0:
                entry["error"] = "The file on the server is empty."
            if "download_url" in row:  # downloaded from somewhere else, checked against the sha256 here
                if self._https(row["download_url"]):
                    entry["download_url"] = row["download_url"]
                else:
                    entry["error"] = "manifest.json has a download_url for this file that is not an https:// address."
            out.append((entry, path, stat))

        # entries whose file is not in the folder: offered only when they say where to download it from
        present = {name for name, _ in self._files()}
        remote = [row for name, row in declared.items() if name not in present and "download_url" in row]
        remote += [row for row in by_id if id(row) not in used and "download_url" in row]
        for row in remote:
            out.append((self._remote(row, seen), None, None))
        return out, problem

    def _remote(self, row, seen):
        """The list entry of a model that is only hosted elsewhere."""
        filename = row.get("filename") if isinstance(row.get("filename"), str) else ""
        given = row.get("id") if isinstance(row.get("id"), str) and ID.fullmatch(row["id"]) else None
        ident = given or model_id(filename or "model")
        base, count = ident, 1
        while ident in seen:
            count += 1
            ident = f"{base[:76]}-{count}"
        seen.add(ident)
        size = row.get("size_bytes")
        sha = row.get("sha256")
        context = row.get("context_default")
        fallback = Path(filename).name[:-5] if filename.lower().endswith(".gguf") else (Path(filename).name or ident)
        entry = {
            "id": ident,
            "name": row["name"].strip()[:80] if isinstance(row.get("name"), str) and row["name"].strip() else fallback,
            "filename": Path(filename).name if filename else f"{ident}.gguf",
            "size_bytes": size if isinstance(size, int) and not isinstance(size, bool) and size > 0 else 0,
            "sha256": sha.strip().lower() if isinstance(sha, str) else None,
            "context_default": context if isinstance(context, int) and 256 <= context <= 1_000_000 else CONTEXT_DEFAULT,
            "download_url": row["download_url"] if self._https(row["download_url"]) else "",
        }
        if not self._https(row["download_url"]):
            entry["error"] = "manifest.json has a download_url for this model that is not an https:// address."
        elif not entry["size_bytes"]:
            entry["error"] = "manifest.json needs a size_bytes (a positive whole number) for this model."
        elif not SHA256.fullmatch(entry["sha256"] or ""):
            entry["error"] = "manifest.json needs a sha256 of 64 hex digits for this model."
        return entry

    # ---- what the routes use ---------------------------------------------------------------
    def list(self):
        """{"models": [...]} as the app gets it."""
        entries, problem = self._entries()
        out = {"models": [entry for entry, _, _ in entries]}
        if problem:
            out["error"] = problem
        return out

    def find(self, ident):
        """(entry, path, stat) of one model, or None."""
        for entry, path, stat in self._entries()[0]:
            if entry["id"] == ident and path is not None:  # a model hosted elsewhere is not handed out from here
                return entry, path, stat
        return None


def describe(cfg):
    """What `qwen-chat phone-models` prints: the folder, what is in it, and how to put the first model there."""
    models = PhoneModels(cfg)
    lines = [f"Folder: {models.dir}" + ("" if models.dir.is_dir() else "  (does not exist yet)")]
    entries, problem = models._entries()
    if problem:
        lines.append(f"Problem: {problem}")
    for entry, _, _ in entries:
        size = entry["size_bytes"] / 2**30
        lines.append(f"  {entry['id']}  {entry['name']}  {size:.2f} GiB  context {entry['context_default']}"
                     + (f"  !! {entry['error']}" if entry.get("error") else ""))
    if not entries:
        lines.append("  no .gguf file in it")
    lines += [
        "",
        "The first model the app was built for is Qwen3.5 4B, Q4_K_M (about 2.55 GiB), from the Hugging Face",
        "repository unsloth/Qwen3.5-4B-GGUF. To put it there (this downloads the file):",
        "",
        f"  mkdir -p {models.dir}",
        f"  curl -L --fail -C - -o {models.dir}/Qwen3.5-4B-Q4_K_M.gguf \\",
        "    https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf",
        "",
        "Compare its SHA-256 with the one on the file's page there (sha256sum FILE). The gateway needs no restart:",
        "the app lists the file as soon as the gateway has read it once.",
    ]
    return "\n".join(lines)
