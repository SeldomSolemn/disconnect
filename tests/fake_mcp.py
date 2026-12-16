"""A stand-in MCP server for the tests: over standard input and output, or over HTTP with --http PORT.

Tools: echo(text), fail(), slow(seconds), die() (the server exits without answering), strict(code)
(its parameters carry a "pattern", which the stand-in model server refuses). With --plain there is
no strict. Every call is appended to the file named by FAKE_MCP_LOG, when that is set.
"""

import json
import os
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TOOLS = [
    {"name": "echo", "description": "Says the text back.", "annotations": {"readOnlyHint": True},
     "inputSchema": {"type": "object", "properties": {"text": {"type": "string"}}, "required": ["text"]}},
    {"name": "fail", "description": "Always reports an error.", "inputSchema": {"type": "object", "properties": {}}},
    {"name": "slow", "description": "Waits.", "inputSchema": {"type": "object", "properties": {"seconds": {"type": "number"}}}},
    {"name": "die", "description": "Ends the server.", "inputSchema": {"type": "object"}},
    {"name": "strict", "description": "Takes a code.",
     "inputSchema": {"type": "object", "properties": {"code": {"type": "string", "pattern": "^[A-Z]{3}$"}}, "required": ["code"]}},
]


def handle(message, tools):
    """The answer to one message, or None for a note."""
    method, request_id = message.get("method"), message.get("id")
    if request_id is None:
        return None
    if method == "initialize":
        result = {"protocolVersion": "2025-06-18", "capabilities": {"tools": {}}, "serverInfo": {"name": "fake", "version": "1"}}
    elif method == "tools/list":
        cursor = (message.get("params") or {}).get("cursor")
        # two pages, to see that the client asks for the second
        result = {"tools": tools[2:]} if cursor == "more" else {"tools": tools[:2], "nextCursor": "more"}
    elif method == "tools/call":
        params = message.get("params") or {}
        name, args = params.get("name"), params.get("arguments") or {}
        if os.environ.get("FAKE_MCP_LOG"):
            with open(os.environ["FAKE_MCP_LOG"], "a", encoding="utf-8") as fh:
                fh.write(json.dumps({"pid": os.getpid(), "name": name, "arguments": args}) + "\n")
        if name == "echo":
            result = {"content": [{"type": "text", "text": "echo: " + str(args.get("text"))},
                                  {"type": "image", "data": "AAAA", "mimeType": "image/png"}]}
        elif name == "fail":
            result = {"content": [{"type": "text", "text": "it broke"}], "isError": True}
        elif name == "slow":
            time.sleep(float(args.get("seconds") or 1))
            result = {"content": [{"type": "text", "text": "waited"}]}
        elif name == "die":
            os._exit(3)
        elif name == "strict":
            result = {"content": [], "structuredContent": {"code": args.get("code")}}
        else:
            return {"jsonrpc": "2.0", "id": request_id, "error": {"code": -32602, "message": f"Unknown tool: {name}"}}
    elif method == "ping":
        result = {}
    else:
        return {"jsonrpc": "2.0", "id": request_id, "error": {"code": -32601, "message": "Method not found"}}
    return {"jsonrpc": "2.0", "id": request_id, "result": result}


def stdio(tools):
    print("some servers print a banner here", flush=True)  # not JSON: the client has to skip it
    sys.stderr.write("fake mcp server started\n")
    sys.stderr.flush()
    for line in sys.stdin:
        answer = handle(json.loads(line), tools)
        if answer is not None:
            sys.stdout.write(json.dumps(answer) + "\n")
            sys.stdout.flush()


def http(port, tools):
    sessions = set()

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            pass

        def do_POST(self):
            message = json.loads(self.rfile.read(int(self.headers.get("Content-Length") or 0)))
            first = message.get("method") == "initialize"
            if self.headers.get("Authorization") != "Bearer test-token" or (
                    not first and self.headers.get("Mcp-Session-Id") not in sessions):
                self.send_response(401 if self.headers.get("Authorization") != "Bearer test-token" else 404)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            answer = handle(message, tools)
            if answer is None:
                self.send_response(202)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            if message.get("method") == "tools/call":  # as an event stream, with a note of its own first
                note = {"jsonrpc": "2.0", "method": "notifications/message", "params": {"level": "info", "data": "working"}}
                data = "".join(f"event: message\ndata: {json.dumps(m)}\n\n" for m in (note, answer)).encode()
                kind = "text/event-stream"
            else:
                data, kind = json.dumps(answer).encode(), "application/json"
            self.send_response(200)
            self.send_header("Content-Type", kind)
            self.send_header("Content-Length", str(len(data)))
            if first:
                session = "session-" + str(len(sessions) + 1)
                sessions.add(session)
                self.send_header("Mcp-Session-Id", session)
            self.end_headers()
            self.wfile.write(data)

    server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    server.daemon_threads = True
    server.sessions = sessions
    return server


if __name__ == "__main__":
    wanted = [t for t in TOOLS if t["name"] != "strict"] if "--plain" in sys.argv else TOOLS
    if "--http" in sys.argv:
        http(int(sys.argv[sys.argv.index("--http") + 1]), wanted).serve_forever()
    else:
        stdio(wanted)
