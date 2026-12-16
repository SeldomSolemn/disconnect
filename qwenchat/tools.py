"""The tools a chat can give the model, and who decides whether a call is made.

There are four kinds of source, each off in a chat until it is turned on there:

    web           web search (search.py); the search terms go to the search service
    code          run code in a box (sandbox.py)
    skills        load one of the user's skills (below)
    mcp:<name>    the tools of an MCP server from the config (mcp.py)

A chat holds a mode per source: "ask" (every call waits for the user's yes) or "allow". A single
tool of an MCP server can be set apart as "mcp:<name>/<tool>": that is what "always" does when the
user answers a question about it. Loading a skill never asks: it only reads text the user put
there. In a chat with nothing turned on, the request to the model carries no tools at all.

What the model is told about a tool is its definition (name, description, parameters), which the
model's own chat template turns into its tool instructions. The definitions written here are the
three at the top of this file; those of an MCP server come from that server. Nothing else is added
to a prompt.

Skills: a skill is a folder in "skills_dir" holding a SKILL.md, the same layout other assistants
use. The file starts with a header between two lines of "---" giving `name:` and `description:`;
the rest is the instructions. The model is shown each skill's name and description (in the
definition of load_skill) and loads the instructions when a task calls for them. Other files in
the folder can be read through the same tool, and are at /skills/<name>/ for code run in the box.
"""

import json
import re
import threading
from pathlib import Path

from . import geo, mcp
from .sandbox import Sandbox, SandboxError
from .search import SearchError

MODES = ("off", "ask", "allow")
MAX_SKILLS = 64
MAX_SKILL_CHARS = 200_000
MAX_RESULT_CHARS = 16_000  # what the model is given from one call
MAX_OUT_CHARS = 6_000      # what the app is shown of it
MAX_DETAIL_CHARS = 20_000  # what the app is shown of the request (code, arguments)
SKILL_NAME = re.compile(r"[a-z0-9][a-z0-9_-]{0,63}")
SPECIFIC = re.compile(r"mcp:[A-Za-z0-9][A-Za-z0-9_-]{0,31}/.{1,200}")

WEB_SEARCH_TOOL = {
    "type": "function",
    "function": {
        "name": "web_search",
        "description": "Search the web. Returns the top results with title, URL and excerpts.",
        "parameters": {
            "type": "object",
            "properties": {"query": {"type": "string", "description": "What to search for."}},
            "required": ["query"],
        },
    },
}


LOCATION_TOOL = {
    "type": "function",
    "function": {
        "name": "get_location",
        "description": "Get where the user is right now, from their phone: the nearest town or city, region, country, "
                       "time zone and local time. Use it when the answer depends on where the user is.",
        "parameters": {"type": "object", "properties": {}},
    },
}


def _fn(name, description, properties, required=()):
    return {"type": "function", "function": {"name": name, "description": description,
                                             "parameters": {"type": "object", "properties": properties, "required": list(required)}}}


# The folder the user opened the terminal client in. The client itself carries these out, on the user's computer,
# and holds every path inside that folder; the gateway never touches the files.
_PATH = {"type": "string", "description": "Path inside the folder, relative to it."}
FILE_TOOLS = {
    "files": [
        _fn("list_files", "List what is in the folder the user is working in on their computer, or in a folder inside it. "
                          "Folders end with /.",
            {"path": dict(_PATH, description="Folder inside the working folder, relative to it. Default: the working folder itself."),
             "deep": {"type": "boolean", "description": "Also list what is in the folders inside, all the way down."}}),
        _fn("read_file", "Read a text file from the folder the user is working in. Lines come numbered.",
            {"path": _PATH, "start": {"type": "integer", "description": "First line to read, from 1. Default 1."},
             "lines": {"type": "integer", "description": "How many lines. Default 400."}}, ["path"]),
        _fn("search_files", "Search the text files in the folder the user is working in for a regular expression. "
                            "Gives the matching lines with file and line number.",
            {"regex": {"type": "string", "description": "Regular expression (Python syntax)."},
             "path": dict(_PATH, description="File or folder to search in, relative to the working folder. Default: all of it."),
             "glob": {"type": "string", "description": "Only files whose name fits this, such as *.py."}}, ["regex"]),
    ],
    "edit": [
        _fn("write_file", "Create a text file in the folder the user is working in, or replace all of an existing one.",
            {"path": _PATH, "content": {"type": "string", "description": "The whole text of the file."}}, ["path", "content"]),
        _fn("edit_file", "Change part of a text file in the folder the user is working in: old_text, which must be in the "
                         "file exactly once, is replaced with new_text.",
            {"path": _PATH, "old_text": {"type": "string"}, "new_text": {"type": "string"}}, ["path", "old_text", "new_text"]),
    ],
}
FILE_LABELS = {"list_files": "List", "read_file": "Read", "search_files": "Search", "write_file": "Write", "edit_file": "Edit"}
MAX_FILE_ARG = 400_000  # characters of a file the model may write in one call


def code_tool(sandbox, files):
    names = list(sandbox.languages)
    where = " Files attached in this chat are in /work/attached." if files else ""
    return {
        "type": "function",
        "function": {
            "name": "run_code",
            "description": (
                "Run a script and get back what it printed and its exit code. It runs in a sandbox with no network; "
                "the working directory /work keeps its files for the rest of this chat." + where
                + f" One run may take {sandbox.timeout} seconds."
            ),
            "parameters": {
                "type": "object",
                "properties": {
                    "language": {"type": "string", "enum": names},
                    "code": {"type": "string", "description": "The whole script."},
                },
                "required": ["language", "code"],
            },
        },
    }


def skill_tool(skills):
    listing = "\n".join(f"- {s['name']}: {s['description']}" for s in skills)
    return {
        "type": "function",
        "function": {
            "name": "load_skill",
            "description": (
                "Load a skill: the user's own instructions for a kind of task. Load the one that fits before "
                "starting such a task. Available skills:\n" + listing
            ),
            "parameters": {
                "type": "object",
                "properties": {
                    "name": {"type": "string", "enum": [s["name"] for s in skills]},
                    "file": {"type": "string", "description": "Optional: another file of the skill to read, by its path."},
                },
                "required": ["name"],
            },
        },
    }


def loosen(schema, depth=0):
    """A tool's parameters cut down to what every model server takes: types, properties, required, items, enum."""
    if not isinstance(schema, dict) or depth > 6:
        return {}
    out = {}
    kind = schema.get("type")
    if isinstance(kind, list):
        kind = next((k for k in kind if isinstance(k, str) and k != "null"), None)
    if kind in ("object", "array", "string", "number", "integer", "boolean"):
        out["type"] = kind
    if isinstance(schema.get("description"), str):
        out["description"] = schema["description"][:1000]
    if isinstance(schema.get("enum"), list) and all(isinstance(v, (str, int, float, bool)) for v in schema["enum"]):
        out["enum"] = schema["enum"]
    if isinstance(schema.get("properties"), dict):
        out["type"] = "object"
        out["properties"] = {str(key): loosen(value, depth + 1) for key, value in schema["properties"].items()}
        if isinstance(schema.get("required"), list):
            out["required"] = [key for key in schema["required"] if key in out["properties"]]
    if isinstance(schema.get("items"), dict):
        out["items"] = loosen(schema["items"], depth + 1)
    return out


def loosened(definitions):
    return [{"type": "function", "function": dict(d["function"], parameters=loosen(d["function"].get("parameters")) or
                                                  {"type": "object", "properties": {}})} for d in definitions]


class Skills:
    def __init__(self, cfg):
        self.dir = Path(cfg.get("skills_dir") or "")

    def list(self):
        """[{"name", "description"}] of the skills in the folder, read afresh each time."""
        found = []
        try:
            folders = sorted(path for path in self.dir.iterdir() if path.is_dir())
        except OSError:
            return found
        for folder in folders:
            if not SKILL_NAME.fullmatch(folder.name):
                continue
            try:
                head, _ = self._split((folder / "SKILL.md").read_text(encoding="utf-8", errors="replace")[:MAX_SKILL_CHARS])
            except OSError:
                continue
            found.append({"name": folder.name,
                          "description": " ".join((head.get("description") or head.get("name") or "").split())[:600]})
            if len(found) >= MAX_SKILLS:
                break
        return found

    @staticmethod
    def _split(text):
        """A SKILL.md as (header fields, instructions)."""
        head = {}
        if text.startswith("---"):
            lines = text.split("\n")
            for index in range(1, len(lines)):
                line = lines[index]
                if line.strip() == "---":
                    return head, "\n".join(lines[index + 1:]).strip()
                key, colon, value = line.partition(":")
                if colon and key.strip() and not line[:1].isspace():
                    last = key.strip().lower()
                    value = value.strip()
                    head[last] = "" if value in (">", "|", ">-", "|-") else value.strip("\"'")
                elif line[:1].isspace() and head:
                    head[last] = (head[last] + " " + line.strip()).strip()  # a value that runs over several lines
        return head, text.strip()

    def body(self, name):
        """The instructions of a skill, or None when there is no such skill."""
        if not isinstance(name, str) or not SKILL_NAME.fullmatch(name):
            return None
        try:
            return self._split((self.dir / name / "SKILL.md").read_text(encoding="utf-8", errors="replace")[:MAX_SKILL_CHARS])[1]
        except OSError:
            return None

    def read(self, name, file=None):
        """What load_skill returns. Raises ValueError with what to tell the model."""
        body = self.body(name)
        if body is None:
            raise ValueError(f"there is no skill called {str(name)[:60]!r}")
        folder = (self.dir / name).resolve()
        if file:
            target = (folder / str(file)).resolve()
            if not target.is_relative_to(folder) or not target.is_file():
                raise ValueError(f"the skill has no file {str(file)[:200]!r}")
            raw = target.read_bytes()[:MAX_SKILL_CHARS * 4]
            if b"\x00" in raw:
                raise ValueError(f"{str(file)[:200]!r} is not a text file")
            return raw.decode("utf-8", "replace")[:MAX_SKILL_CHARS]
        others = sorted(str(path.relative_to(folder)) for path in folder.rglob("*")
                        if path.is_file() and path.name != "SKILL.md")[:200]
        if others:
            body += "\n\nOther files of this skill (folder /skills/" + name + "):\n" + "\n".join("- " + path for path in others)
        return body


class Plan:
    """One call the model made, worked out: what it is, what the user is shown, and how to run it."""

    def __init__(self, kind="other", label="", query="", detail=None, source=None, perm=None, asks=True, run=None, error=None,
                 note=None, device=None, exact=False, call=None):
        self.kind, self.label, self.query, self.detail = kind, label, query, detail
        self.source, self.perm, self.asks, self.run, self.error = source, perm or source, asks, run, error
        self.note = note  # said under the question when the user is asked: where what is passed would go
        # what the app itself has to supply for this call ("location"); run() is then given what it sent
        self.device = device
        self.call = call  # for a call the app carries out itself ("files"): {"name", "args"}, sent to it with the question
        self.exact = exact  # of a position: whether the model is given the coordinates (the app then asks for a precise fix)


def _first_line(text, limit=120):
    line = next((line.strip() for line in text.splitlines() if line.strip()), "")
    return line[:limit] + ("…" if len(line) > limit else "")


def _cut(text, limit):
    return text if len(text) <= limit else text[:limit].rstrip() + "\n[cut here]"


class Tools:
    def __init__(self, cfg, search):
        self.search = search
        self.location = bool(cfg.get("location"))
        self.files = bool(cfg.get("files"))
        self.sandbox = Sandbox(cfg)
        self.skills = Skills(cfg)
        servers = cfg.get("mcp_servers") or {}
        if not isinstance(servers, dict):
            raise SystemExit("mcp_servers must be an object: name -> server")
        self.servers = {name: mcp.make(name, spec) for name, spec in servers.items()}

    def close(self):
        for server in self.servers.values():
            server.close()

    # ---- what there is ---------------------------------------------------------------------
    def keys(self):
        """The sources a chat can turn on here."""
        keys = []
        if self.search.available:
            keys.append("web")
        if self.location:
            keys.append("location")
        if self.files:
            keys += ["files", "edit"]
        if self.sandbox.available:
            keys.append("code")
        if self.skills.list():
            keys.append("skills")
        return keys + ["mcp:" + name for name in self.servers]

    def valid_key(self, key):
        """Whether a mode can be stored under this key: a source, or one tool of a configured MCP server."""
        if not isinstance(key, str):
            return False
        if key in self.keys():
            return True
        return bool(SPECIFIC.fullmatch(key)) and key[4:].split("/", 1)[0] in self.servers

    def sources(self, terminal=False):
        """The list for the app. Starts the MCP servers that are not running yet, to ask them for their tools."""
        out = []
        if self.search.available:
            out.append({"key": "web", "kind": "web", "label": "Web search", "available": True,
                        "outside": self.search.service, "detail": f"The search terms go to {self.search.service}."})
        if self.location:
            out.append({"key": "location", "kind": "location", "label": "Location", "available": True,
                        "detail": "Where your phone is, when the model asks for it. It goes from the phone to this "
                                  "server and the model."})
        if self.files and terminal:  # only the terminal client is shown these: it alone can carry them out
            where = "Only in a chat used from the terminal client (qchat), and only inside the folder it was opened in."
            out.append({"key": "files", "kind": "files", "label": "Read files", "available": True, "client": "terminal",
                        "detail": "The model can list, read and search the files of the folder. " + where})
            out.append({"key": "edit", "kind": "files", "label": "Write files", "available": True, "client": "terminal",
                        "detail": "The model can create and change files in the folder. " + where})
        if self.sandbox.enabled:
            out.append({"key": "code", "kind": "code", "label": "Run code", "available": self.sandbox.available,
                        "error": self.sandbox.problem, "detail": self.sandbox.describe() if self.sandbox.available else None})
        skills = self.skills.list()
        if skills:
            out.append({"key": "skills", "kind": "skills", "label": "Skills", "available": True, "items": skills,
                        "detail": f"{len(skills)} in {self.skills.dir}"})
        entries = {}

        def ask(name, server):
            try:
                entries[name] = {"available": True, "items": [
                    {"name": t["name"], "description": " ".join(t["description"].split())[:300], "read_only": t["read_only"]}
                    for t in server.tools()]}
            except mcp.McpError as exc:
                entries[name] = {"available": False, "error": str(exc), "items": []}

        threads = [threading.Thread(target=ask, args=item, daemon=True) for item in self.servers.items()]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(mcp.START_TIMEOUT + 5)
        for name, server in self.servers.items():
            entry = entries.get(name) or {"available": False, "error": "it did not answer in time", "items": []}
            out.append({"key": "mcp:" + name, "kind": "mcp", "label": name, "outside": server.outside,
                        "detail": f"What the model passes to it goes to {server.outside}." if server.outside else None, **entry})
        return out

    # ---- for one chat ----------------------------------------------------------------------
    def offered(self, modes, chat_id=None, files=(), local=False):
        """The definitions sent to the model in a chat with these modes, and what each name stands for.

        Returns (definitions, {function name: (kind, ...)}). A server that cannot be reached is left out.
        """
        definitions, table = [], {}
        modes = modes or {}

        def on(key):
            return modes.get(key) in ("ask", "allow")

        if on("web") and self.search.available:
            definitions.append(WEB_SEARCH_TOOL)
            table["web_search"] = ("web",)
        if on("location") and self.location:
            definitions.append(LOCATION_TOOL)
            table["get_location"] = ("location",)
        if local and self.files:  # only for a reply asked for from the terminal client, which carries these out
            for key in ("files", "edit"):
                if on(key):
                    for tool in FILE_TOOLS[key]:
                        definitions.append(tool)
                        table[tool["function"]["name"]] = (key, tool["function"]["name"])
        if on("code") and self.sandbox.available:
            definitions.append(code_tool(self.sandbox, files))
            table["run_code"] = ("code",)
        if on("skills"):
            skills = self.skills.list()
            if skills:
                definitions.append(skill_tool(skills))
                table["load_skill"] = ("skills",)
        for name, server in self.servers.items():
            if not on("mcp:" + name):
                continue
            try:
                tools = server.tools()
            except mcp.McpError:
                continue
            for tool in tools:
                fn = re.sub(r"[^A-Za-z0-9_-]", "_", f"{name}__{tool['name']}")[:64]
                while fn in table:
                    fn = fn[:60] + "_" + str(len(table))
                parameters = tool["schema"] if tool["schema"].get("type") == "object" else {"type": "object", "properties": {}}
                definitions.append({"type": "function", "function": {
                    "name": fn, "description": tool["description"], "parameters": parameters}})
                table[fn] = ("mcp", name, tool["name"])
        return definitions, table

    def plan(self, table, name, arguments, ctx):
        """Works out a call the model made. ctx: chat_id, files (the chat's attached files), cancel, hold."""
        target = table.get(name)
        if target is None:
            return Plan(label=str(name)[:60], query=str(name)[:60], error=f"there is no tool called {str(name)[:40]!r}")
        try:
            args = json.loads(arguments or "{}")
            if not isinstance(args, dict):
                raise ValueError
        except ValueError:
            args = None

        if target[0] == "web":
            query = args.get("query") if args else None
            query = " ".join(query.split())[:400] if isinstance(query, str) else ""

            def run_search():
                try:
                    found = self.search.run(query, on_connection=ctx["hold"])
                except SearchError as exc:
                    return {"error": str(exc)}
                return {"text": found["text"], "results": found["results"]}

            return Plan("web", "Web search", query, None, "web", run=run_search,
                        error=None if query else "the search had no query",
                        note=f"If you allow it, these words go to {self.search.service}.")

        if target[0] == "location":
            exact = ctx.get("location_detail") == "exact"

            def run_location(given):
                fix = (given or {}).get("location")
                if not fix:
                    return {"error": (given or {}).get("problem") or "the app did not send a position"}
                text = geo.describe(fix, exact)
                return {"text": text, "out": text}

            note = ("The model gets the exact coordinates." if exact else "The model gets the nearest town and the time zone, not the coordinates.")
            if "web_search" in table:
                note += " Web search is on in this chat: the model can put the place into a search."
            return Plan("location", "Location", "", None, "location", run=run_location, note=note, device="location", exact=exact)

        if target[0] in ("files", "edit"):
            fn, label = target[1], FILE_LABELS[target[1]]
            args = args or {}
            path = args.get("path") if isinstance(args.get("path"), str) else ""
            shown = " ".join((args.get("regex") if fn == "search_files" else path) .split())[:300] if isinstance(args.get("pattern") if fn == "search_files" else path, str) else ""
            needed = {"read_file": ("path",), "search_files": ("regex",), "write_file": ("path", "content"),
                      "edit_file": ("path", "old_text", "new_text")}.get(fn, ())
            missing = [k for k in needed if not isinstance(args.get(k), str) or (k in ("path", "regex", "old_text") and not args[k])]
            if missing:
                return Plan("files", label, shown, None, target[0], error="the call needs " + " and ".join(missing))
            if sum(len(v) for v in args.values() if isinstance(v, str)) > MAX_FILE_ARG:
                return Plan("files", label, shown, None, target[0], error="that is too much text for one call")
            detail = None
            if fn == "write_file":
                detail = _cut(args["content"], 6000)
            elif fn == "edit_file":
                detail = "- " + _cut(args["old_text"], 3000).replace("\n", "\n- ") + "\n+ " + _cut(args["new_text"], 3000).replace("\n", "\n+ ")

            def run_local(given):
                text = (given or {}).get("result")
                if not isinstance(text, str):
                    return {"error": (given or {}).get("problem") or "this app cannot reach the folder; that takes the terminal client"}
                if (given or {}).get("failed"):
                    return {"error": _first_line(text, 200) or "it did not work", "text": text}
                return {"text": text, "out": text}

            note = "It changes a file on your computer." if target[0] == "edit" else "What it reads goes to the model."
            return Plan("files", label, shown, detail, target[0], run=run_local, note=note, device="files",
                        call={"name": fn, "args": {k: v for k, v in args.items() if isinstance(v, (str, int, bool))}})

        if target[0] == "code":
            language, code = (args.get("language"), args.get("code")) if args else (None, None)
            label = self.sandbox.languages.get(language, (str(language)[:20],))[0] if isinstance(language, str) else "Code"
            if not isinstance(code, str) or not code.strip() or not isinstance(language, str):
                return Plan("code", label, "", None, "code", error="the call needs a language and the code")

            def run_code():
                try:
                    done = self.sandbox.run(ctx["chat_id"], language, code, ctx["files"], ctx["cancel"])
                except SandboxError as exc:
                    return {"error": str(exc)}
                return {"text": done["text"], "out": done["out"], "error": done["error"], "stopped": done.get("stopped")}

            return Plan("code", label, _first_line(code), _cut(code, MAX_DETAIL_CHARS), "code", run=run_code,
                        note="It runs in a box on your server: no network, no access to your files.")

        if target[0] == "skills":
            skill, file = (args.get("name"), args.get("file")) if args else (None, None)
            shown = str(skill)[:64] + (f" · {str(file)[:100]}" if file else "")

            def run_skill():
                try:
                    return {"text": self.skills.read(skill, file)}
                except ValueError as exc:
                    return {"error": str(exc)}

            return Plan("skill", "Skill", shown, None, "skills", asks=False, run=run_skill,
                        error=None if isinstance(skill, str) else "the call needs the name of a skill")

        _, server_name, tool = target
        server = self.servers[server_name]
        source = "mcp:" + server_name
        label = f"{server_name} · {tool}"
        if args is None:
            return Plan("mcp", label, "", None, source, f"{source}/{tool}", error="the arguments were not valid JSON")
        compact = json.dumps(args, ensure_ascii=False)

        def run_mcp():
            try:
                text, failed = server.call(tool, args, ctx["cancel"], ctx["hold"])
            except mcp.Stopped:
                return {"stopped": True}
            except mcp.McpError as exc:
                return {"error": str(exc)}
            return {"text": text, "out": text, "error": "the tool reported an error" if failed else None}

        return Plan("mcp", label, compact[:200] + ("…" if len(compact) > 200 else ""),
                    _cut(json.dumps(args, ensure_ascii=False, indent=2), MAX_DETAIL_CHARS), source, f"{source}/{tool}",
                    run=run_mcp, note=f"What is passed to it goes to {server.outside}." if server.outside else None)
