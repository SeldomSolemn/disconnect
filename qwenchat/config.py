"""Settings: built-in defaults, then the config file, then QWEN_CHAT_* environment variables."""

import json
import os
from pathlib import Path


def _xdg(var, fallback):
    value = os.environ.get(var)
    return Path(value) if value else Path.home() / fallback


DEFAULTS = {
    # where the gateway listens; keep it on loopback and put the reverse proxy in front
    "listen_host": "127.0.0.1",
    "listen_port": 8642,
    # the llama-server this front end talks to
    "upstream": "http://127.0.0.1:8081",
    "data_dir": str(_xdg("XDG_DATA_HOME", ".local/share") / "qwen-chat"),
    # start/stop of the model from the UI
    "model_control": True,
    "launcher": str(Path.home() / ".local/bin/qwen-stack"),
    "modes": ["short", "everyday", "desk", "full"],
    # several models to choose from, one running at a time on the upstream port (model.py); empty: the one
    # launcher above. id -> {"label": "...", "launcher": "path", "modes": [...], "default_mode": "...",
    # "match": "a piece of the model file's path that tells this model apart"} and, when needed,
    # "contexts": {"mode": context size it starts the model with} (how the running mode is told; without it
    # the sizes of qwen-stack's modes), "efforts": {"thinking level": "the level this model is sent instead"},
    # "vram": MiB of graphics memory it takes, one number or {"mode": MiB} (shown where a model is chosen,
    # until the gateway has measured what the model really took)
    "models": {},
    # cookies are marked Secure; only turn this off for tests over plain http
    "cookie_secure": True,
    # take the client address from X-Forwarded-For, but only when the peer is loopback (the proxy)
    "trust_forwarded_for": True,
    # let the model search the web in chats where that is turned on; the search terms go to search_url
    "web_search": False,
    "search_url": "https://mcp.exa.ai/mcp",
    "search_api_key": "",
    "search_results": 5,
    "max_tool_calls": 300,  # tool calls in one reply before it is stopped as going in circles
    "files": False,  # let the model read (and, when allowed, write) the folder the terminal client was opened in
    "location": False,  # let the model ask the phone where it is, in chats where that is turned on
    # let the model run code in chats where that is turned on; the code runs in a box (sandbox.py)
    "code": False,
    "code_timeout": 60,      # seconds one run may take
    "code_memory_mb": 2048,  # memory one run may use
    "code_disk_mb": 256,     # what a chat's work folder may hold
    # folders with a SKILL.md each: instructions the model can load when a task calls for them
    "skills_dir": str(_xdg("XDG_CONFIG_HOME", ".config") / "qwen-chat" / "skills"),
    # tool servers (MCP): name -> {"command": ["program", "argument", ...]} or {"url": "http://..."}; see mcp.py
    "mcp_servers": {},
    "session_days": 30,
    "max_output_tokens": 16384,
    # model files the Android app can download and run on the phone itself (phone.py); the gateway only hands
    # them out. Also settable as DISCONNECT_PHONE_MODELS_DIR
    "phone_models_dir": "~/.local/share/qwen-chat/phone",
    # the message that asks the model for notes when a conversation is shortened; empty: the one in compact.py
    "compact_prompt": "",
    # memory (memory.py): how long nothing may have been asked of the model, and a conversation must have been
    # quiet, before the idle model is asked what in it is worth remembering (memory_worker.py); how often that
    # is checked; the message that asks (empty: the one in memory_worker.py)
    "memory_quiet_seconds": 180,
    "memory_poll_seconds": 30,
    "memory_extract_prompt": "",
    # an embedding server on this machine (http://127.0.0.1:port, the /v1/embeddings form), so that facts are
    # also found by meaning; empty: by their words only. Any address that is not loopback is refused
    "memory_embed_url": "",
    "memory_embed_model": "",
    "app_name": "Chat",
}

_FLOAT_KEYS = {"memory_quiet_seconds", "memory_poll_seconds"}
_INT_KEYS = {"max_tool_calls", "listen_port", "session_days", "max_output_tokens", "search_results", "code_timeout", "code_memory_mb",
             "code_disk_mb"}
_BOOL_KEYS = {"model_control", "cookie_secure", "trust_forwarded_for", "web_search", "code"}
_LIST_KEYS = {"modes"}
_JSON_KEYS = {"mcp_servers", "models"}


def config_path():
    return _xdg("XDG_CONFIG_HOME", ".config") / "qwen-chat" / "config.json"


def load():
    cfg = dict(DEFAULTS)
    path = Path(os.environ.get("QWEN_CHAT_CONFIG") or config_path())
    if path.is_file():
        with open(path, encoding="utf-8") as fh:
            data = json.load(fh)
        unknown = sorted(set(data) - set(DEFAULTS))
        if unknown:
            raise SystemExit(f"{path}: unknown setting(s): {', '.join(unknown)}")
        cfg.update(data)
    for key in DEFAULTS:
        raw = os.environ.get("QWEN_CHAT_" + key.upper())
        if raw is None:
            continue
        if key in _INT_KEYS:
            cfg[key] = int(raw)
        elif key in _FLOAT_KEYS:
            cfg[key] = float(raw)
        elif key in _BOOL_KEYS:
            cfg[key] = raw.strip().lower() in ("1", "true", "yes", "on")
        elif key in _LIST_KEYS:
            cfg[key] = [part for part in raw.split(",") if part]
        elif key in _JSON_KEYS:
            cfg[key] = json.loads(raw)
        else:
            cfg[key] = raw
    if os.environ.get("DISCONNECT_PHONE_MODELS_DIR") and "QWEN_CHAT_PHONE_MODELS_DIR" not in os.environ:
        cfg["phone_models_dir"] = os.environ["DISCONNECT_PHONE_MODELS_DIR"]
    cfg["phone_models_dir"] = str(Path(cfg["phone_models_dir"]).expanduser())
    cfg["data_dir"] = str(Path(cfg["data_dir"]).expanduser())
    cfg["launcher"] = str(Path(cfg["launcher"]).expanduser())
    cfg["skills_dir"] = str(Path(cfg["skills_dir"]).expanduser())
    cfg["upstream"] = cfg["upstream"].rstrip("/")
    return cfg
