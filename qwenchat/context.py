"""What takes up the model's context window in a chat, for the app's "Context" sheet."""

import json

from .compact import NOTES_HEAD
from .gen import DEFAULT_CHARS_PER_TOKEN, with_attachments, with_searches
from .memory import recall_note

# the order the parts are listed in
PARTS = ("instructions", "memory", "tool", "notes", "user", "files", "replies", "searches", "thoughts")


def _units(row):
    """One stored message as the messages the model is sent, each as [(part, text)]."""
    if row["role"] == "assistant" and row.get("searches"):
        units = []
        for message in with_searches(row["content"], row["searches"]):
            if message["role"] == "tool":
                units.append([("searches", message.get("content") or "")])
            else:
                unit = [("replies", message.get("content") or "")]
                if message.get("tool_calls"):
                    unit.append(("searches", json.dumps(message["tool_calls"], ensure_ascii=False)))
                units.append(unit)
        return units
    if row["role"] == "user":
        files = with_attachments("", row.get("attachments"))
        if row["content"].strip() or files:
            return [[("files", files), ("user", row["content"]), ("memory", recall_note(row.get("memory")))]]
    elif row["role"] == "assistant" and row["content"].strip():
        return [[("replies", row["content"])]]
    return []


def breakdown(store, upstream, cfg, chat, tools, writing=False, memory=None):
    """The window as it stands after the last reply.

    Sizes come from the model's own tokenizer while it is running, and from the length of the
    text otherwise ("exact" says which). "formatting" is what the server counted beyond the
    texts themselves: the chat template's markers and the like.
    """
    rows = store.list_messages(chat["id"])
    last = None  # the last reply the server gave numbers for
    for index, row in enumerate(rows):
        stats = row.get("stats") or {}
        if row["role"] == "assistant" and stats.get("prompt_tokens", 0) > 0:
            last = index
    stats = rows[last].get("stats") or {} if last is not None else {}
    compaction = chat.get("compaction") or None
    upto = compaction["upto"] if compaction else 0
    # the numbers of the last reply only describe the window if nothing was put in notes since
    current = stats.get("notes_upto", 0) == upto
    settled = last is not None and last == len(rows) - 1 and not writing and current

    texts = {part: [] for part in PARTS}
    system = chat.get("system_prompt")
    if system is None:
        system = store.get_setting("system_prompt", "")
    texts["instructions"].append((system or "").strip())
    if memory is not None:  # the core block, and (per message, in _units) the facts attached from memory
        texts["memory"].append(memory.core_for(chat))
    files = [a for row in rows if row["role"] == "user" for a in row.get("attachments") or ()]
    for definition in tools.offered(chat.get("tools"), chat["id"], files)[0]:
        texts["tool"].append(json.dumps(definition, ensure_ascii=False))
    units = []  # (it was part of the last request, [(part, text)]) in the order the model is given them
    if compaction:
        units.append((True, [("notes", NOTES_HEAD + compaction["text"])]))
    for index, row in enumerate(rows):
        if row["id"] > upto:  # the notes stand in for the others
            units.extend((last is not None and index < last, unit) for unit in _units(row))
    # messages the last request had to leave out to make it fit are not in the window
    dropped = int(stats.get("dropped") or 0) if current else 0
    left_out = dropped
    for old, unit in units:
        if left_out > 0 and old:
            left_out -= 1
            continue
        for part, text in unit:
            texts[part].append(text)
    if settled:
        # still in the window, but not sent again with the next message
        texts["thoughts"].append(rows[last].get("reasoning") or "")

    ratio = DEFAULT_CHARS_PER_TOKEN
    if stats.get("prompt_tokens", 0) >= 400 and stats.get("prompt_chars"):
        ratio = min(5.0, max(2.0, stats["prompt_chars"] / stats["prompt_tokens"]))
    exact, parts, total = not upstream.sleeping(), [], 0  # counting would wake a model that sleeps
    for part in PARTS:
        text = "\n".join(t for t in texts[part] if t)
        tokens = upstream.count_tokens(text) if exact else None  # one failure: stop asking
        if tokens is None:
            exact = False
            tokens = round(len(text) / ratio)
        if tokens:
            parts.append({"part": part, "tokens": tokens})
            total += tokens

    counted = stats.get("prompt_tokens", 0) + stats.get("completion_tokens", 0) if settled else 0
    if counted > total:
        parts.append({"part": "formatting", "tokens": counted - total})
        total = counted
    n_ctx = upstream.context_size() or int(stats.get("n_ctx") or 0)
    max_out = int(store.get_setting("max_output_tokens", cfg["max_output_tokens"]))
    return {
        "n_ctx": n_ctx,
        "used": total,
        "exact": exact and settled,
        "parts": parts,
        # the room the gateway keeps for the reply: beyond it, the oldest messages are left out
        "reserve": min(max_out, n_ctx // 4) + 512 if n_ctx else 0,
        "left_out": dropped,
        # how many messages the notes stand in for, and whether there is an exchange they could still take in
        "notes": compaction["messages"] if compaction else 0,
        "can_compact": sum(1 for row in rows if row["id"] > upto and row["role"] == "user") > 1,
        "max_output_tokens": max_out,
    }
