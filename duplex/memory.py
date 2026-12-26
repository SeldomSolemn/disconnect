"""The user's core memory block in a voice call.

The gateway keeps the user's memory in memory.db (qwenchat/memory.py). Its core block, a short text the user
writes and edits in the app, is put after the voice preset, so a call knows the same things about the user as a
chat does. It is part of the text that is preloaded into the model's prompt cache before "ready", so it costs
nothing per turn. The file is opened read-only; nothing here writes to it.

What a call is given can always be seen: GET /preset and /healthz show the whole text, and the phone is sent
{"type": "memory", "core": true, "rev": n} after "ready". A start message with "memory": false leaves the
block out of that call; --no-memory leaves it out of all of them.
"""

import os

MEMORY_DB = os.path.expanduser("~/.local/share/qwen-chat/memory.db")


def core(cfg):
    """{"rev", "section"} of the core block as the model reads it, or None: no memory file, the block is empty,
    or the user has switched it off."""
    path = cfg.get("memory_db")
    if not path:
        return None
    try:
        from qwenchat.memory import core_section, read_core
    except ImportError:  # the voice server is run without the gateway's code next to it
        return None
    found = read_core(path)
    if not found or not found["on"] or not found["text"].strip():
        return None
    return {"rev": found["rev"], "section": core_section(found["text"])}


def system_text(cfg, start=None):
    """The system prompt of a call: the client's own prompt if its start message has one, otherwise the preset,
    and after it the core block. Returns (the text or None, {"core": bool, "rev": n})."""
    start = start or {}
    own = start.get("system")
    base = own if isinstance(own, str) and own.strip() else cfg.get("preset_text")
    block = core(cfg) if start.get("memory") is not False else None
    if not block:
        return base, {"core": False, "rev": 0}
    return (f"{base}\n\n{block['section']}" if base else block["section"]), {"core": True, "rev": block["rev"]}
