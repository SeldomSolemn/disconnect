"""Command line: serve | set-password | sessions | sign-out-all | config | phone-models | memory"""

import argparse
import getpass
import json
import sys
import time

from . import config
from .auth import MIN_PASSWORD_LENGTH, Auth
from .db import Store


def main(argv=None):
    parser = argparse.ArgumentParser(prog="qwen-chat", description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("serve", help="run the web front end")
    setpw = sub.add_parser("set-password", help="set or change the sign-in password")
    setpw.add_argument("--stdin", action="store_true", help="read the password from standard input (one line)")
    sub.add_parser("sessions", help="list the browsers that are signed in")
    sub.add_parser("sign-out-all", help="sign every browser out")
    sub.add_parser("config", help="print the settings in effect")
    sub.add_parser("phone-models", help="list the model files offered to phones, and how to add the first one")
    mem = sub.add_parser("memory", help="show what the user's memory holds: the core block, the facts, what waits for approval")
    mem.add_argument("--json", action="store_true", help="all of it as one JSON document")
    args = parser.parse_args(argv)
    cfg = config.load()

    if args.command == "serve":
        from .app import serve
        serve(cfg)
        return 0

    if args.command == "config":
        print(json.dumps(cfg, indent=2))
        print(f"config file: {config.config_path()}")
        return 0

    if args.command == "phone-models":
        from .phone import describe
        print(describe(cfg))
        return 0

    if args.command == "memory":
        from .memory import MemoryStore, core_section, day, fact_line
        memory = MemoryStore(cfg["data_dir"])
        if args.json:
            print(json.dumps(memory.export(), indent=2, ensure_ascii=False))
            return 0
        settings, core = memory.settings(), memory.core()
        print(f"file: {memory.path}")
        print("switches: " + ", ".join(f"{key}={value}" for key, value in settings.items()))
        print(f"\ncore block (version {core['rev']}), as the model reads it:")
        print(core_section(core["text"]) or "(empty)")
        for state, title in (("current", "facts"), ("past", "facts that are no longer true")):
            rows = memory.facts(state, limit=100000)
            print(f"\n{title}: {len(rows)}")
            for row in reversed(rows):
                source = f"chat {row['source_chat']}" if row["source_chat"] else "written by hand"
                print(f"  [{row['id']}] {fact_line(row)}  ({source}, {day(row['created'])})")
        rows = memory.pending()
        print(f"\nwaiting for approval: {len(rows)}")
        for row in rows:
            what = row["text"] or (row["target_fact"] or {}).get("text", "")
            print(f"  [{row['id']}] {row['op']}: {what}  (chat {row['source_chat']})")
        return 0

    store = Store(cfg["data_dir"])
    auth = Auth(store, cfg)

    if args.command == "set-password":
        if args.stdin:
            password = sys.stdin.readline().rstrip("\n")
        else:
            password = getpass.getpass(f"New password (at least {MIN_PASSWORD_LENGTH} characters): ")
            if getpass.getpass("Again: ") != password:
                print("The two entries differ. Nothing changed.")
                return 1
        try:
            auth.set_password(password)
        except ValueError as exc:
            print(exc)
            return 1
        store.delete_other_sessions(None)
        print("Password set. Every browser has been signed out.")
        return 0

    if args.command == "sessions":
        rows = store.list_sessions()
        if not rows:
            print("No browser is signed in.")
        for row in rows:
            seen = time.strftime("%Y-%m-%d %H:%M", time.localtime(row["last_seen"]))
            print(f"{row['id']}  last seen {seen}  from {row['address'] or '?'}  {row['agent'][:70]}")
        return 0

    if args.command == "sign-out-all":
        store.delete_other_sessions(None)
        print("Every browser has been signed out.")
        return 0
    return 2


if __name__ == "__main__":
    sys.exit(main())
