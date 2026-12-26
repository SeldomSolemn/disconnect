"""A stand-in for llama-server, for tests and for looking at the UI without loading the model.

    python3 tests/fake_llama.py [port] [n_ctx]

What it answers depends on words in the last user message:
    SLOW     a long reply (about 20 s) to try stop, resume and reconnect
    MARKDOWN a reply with headings, lists, a table and code blocks
    MATH     a reply with formulas, in text and in code
    LOOP     never ends until the client goes away
    PAUSE    waits six seconds before it starts
    SEARCH   (only when the request offers tools) asks for a web search of the words after it, then
             answers from the result; SEARCHTWICE searches two times, SEARCHFOREVER never stops asking
    RUNPY    (with tools) calls run_code with the rest of the message as a Python script; RUNSH: as a shell script
    USESKILL (with tools) calls load_skill with the word after it
    CALL     (with tools) "CALL name {json}" calls that tool with those arguments
    NARRATE  along with one of the calls above: a line of text is written before the call
             each of these three makes one call, then answers from what came back
A request whose tools have a "pattern" in their parameters is refused, the way a model server refuses
parameters it cannot turn into a grammar.
    anything else: a short echo
It rejects prompts that are longer than n_ctx (estimated as characters / 3) the way llama-server does.
GET /_requests returns the chat requests it has received.
FAKE_EFFORTS and FAKE_EFFORTS_REJECTED (comma-separated) are the thinking levels its template has and
refuses; a request for a refused one is answered with an error, as llama-server does.
"""

import json
import re
import os
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MATH = r"""The roots of $ax^2 + bx + c = 0$ are

$$x = \frac{-b \pm \sqrt{b^2 - 4ac}}{2a}$$

and Euler's identity is \(e^{i\pi} + 1 = 0\). Prices such as $5 and $10 stay as they are, and so does `$x^2$` in code.

\[
\sum_{k=1}^{n} k^2 = \frac{n(n+1)(2n+1)}{6}, \qquad \int_{0}^{\infty} e^{-x^2}\,dx = \frac{\sqrt{\pi}}{2}
\]

- Limit: $\lim_{x \to 0} \frac{\sin x}{x} = 1$, and $\vec{v} \cdot \hat{n} \le \|v\|$, $\bar{x} \in \mathbb{R}^n$
- Matrix: $$A = \begin{pmatrix} a_{11} & a_{12} \\ a_{21} & a_{22} \end{pmatrix}, \quad \det A = a_{11}a_{22} - a_{12}a_{21}$$

$$
f(x) = \begin{cases} x^2 & \text{if } x \ge 0 \\ -x & \text{otherwise} \end{cases}
\qquad \binom{n}{k} = \frac{n!}{k!\,(n-k)!}
$$

$$
\begin{aligned}
\nabla \cdot \mathbf{E} &= \frac{\rho}{\varepsilon_0} \\
\nabla \times \mathbf{B} &= \mu_0 \mathbf{J} + \mu_0 \varepsilon_0 \frac{\partial \mathbf{E}}{\partial t}
\end{aligned}
$$

| Name | Formula |
|---|---|
| Circle | $A = \pi r^2$ |
| Root | $\sqrt[3]{x^2 + 1}$ |

```python
# in code the formula stays as written
latex = r"$$E = mc^2$$ and \(a_i^2\)"
cost = "$5 * $x$"
```

A long one that needs sideways scrolling:

$$\left( \sum_{i=1}^{n} a_i b_i \right)^2 \le \left( \sum_{i=1}^{n} a_i^2 \right) \left( \sum_{i=1}^{n} b_i^2 \right) + \mathcal{O}\left(\frac{1}{n^2}\right) + \prod_{j=1}^{m} \left\lfloor \frac{x_j}{2} \right\rfloor$$

Not a formula: \unknowncommand stays text, as in $\foo{x} + 1$.
"""

MARKDOWN = """# Heading one

Some **bold**, *italic*, ~~struck~~ and `inline code`, plus a [link](https://example.com/page).

## A list

1. First item
2. Second item with `code`
   - nested bullet
   - another one
3. Third item

> A quoted line that is long enough to wrap on a phone screen so the quote bar can be checked.

| Mode | Context | Speed |
|:-----|--------:|:-----:|
| short | 32,768 | 155 |
| everyday | 73,728 | 158 |
| full | 131,072 | 160 |

```python
def fib(n: int) -> int:
    # a comment that is long enough to need horizontal scrolling on a narrow phone screen for sure
    a, b = 0, 1
    for _ in range(n):
        a, b = b, a + b
    return a
```

```
plain block without a language
```

<script>alert("this must show as text")</script>

![an image](https://example.com/beacon.png)

Done.
"""


EFFORTS = [x for x in os.environ.get("FAKE_EFFORTS", "low,medium,high,xhigh").split(",") if x]
REJECTED = [x for x in os.environ.get("FAKE_EFFORTS_REJECTED", "").split(",") if x]


class State:
    n_ctx = 32768
    requests = []
    busy = False
    sleeping = False  # as after --sleep-idle-seconds: set with POST /_sleep {"wake": seconds}
    wake_s = 0.0
    woke = []  # the paths of the requests that arrived while it slept
    embedded = []  # the texts /v1/embeddings was asked for
    wake_lock = threading.Lock()


def wake(path):
    """What llama-server does with a request that is not exempt while it sleeps: load the model, then answer."""
    with State.wake_lock:
        if State.sleeping:
            State.woke.append(path)
            time.sleep(State.wake_s)
            State.sleeping = False


MEMORY_MARK = "[From the app's memory, not from the user."
# words that mean about the same, for the stand-in embeddings: each group is one direction
CONCEPTS = [{"cook", "dinner", "recipe", "eat", "vegetarian", "meat", "food", "meal"},
            {"dog", "pet", "puppy", "walk", "vet"},
            {"lisbon", "berlin", "city", "live", "lives", "moved", "home"}]


def embedding(text):
    """A small vector that is the same for the same text and close for texts about the same thing."""
    vec = [0.0] * 16
    for word in re.findall(r"[a-z]+", text.lower()):
        slot = next((i for i, group in enumerate(CONCEPTS) if word in group), None)
        if slot is not None:
            vec[slot] += 1.0
    if not any(vec):
        vec[3 + sum(map(ord, text)) % 13] = 1.0
    return vec


def proposals(messages):
    """What the stand-in model lists when it is asked what is worth remembering: the user's messages say it.

    MEMFACT text            a fact, quoted from the message      MEMFACT@2024-03 text   with the time it began
    MEMUPDATE 3 text        replaces fact 3                       MEMEND 3               fact 3 is over
    MEMINVENT text          a fact with a quote the user never wrote
    MEMGARBAGE              no list at all
    """
    ask = messages[-1]["content"]
    said = [m.get("content") or "" for m in messages[:-1] if m["role"] == "user"]
    if "Only consider what the user said after that message." in ask:
        begins = ask.split("that begins:\n\"", 1)[1].split("\"\n", 1)[0]
        for index, text in enumerate(said):
            if " ".join(text.split()).startswith(begins):
                said = said[index + 1:]
                break
    if any("MEMGARBAGE" in text for text in said):
        return "I could not find anything to list."
    out = []
    for text in said:
        for line in text.splitlines():
            line = line.split("\n\n[From the app", 1)[0].strip()
            word, _, rest = line.partition(" ")
            if word.startswith("MEMFACT"):
                item = {"op": "add", "text": rest, "quote": line}
                if "@" in word:
                    item["valid_from"] = word.split("@", 1)[1]
                out.append(item)
            elif word == "MEMINVENT":
                out.append({"op": "add", "text": rest, "quote": "words the user never wrote"})
            elif word == "MEMUPDATE":
                number, _, new = rest.partition(" ")
                out.append({"op": "update", "id": int(number), "text": new, "quote": line})
            elif word == "MEMEND":
                out.append({"op": "end", "id": int(rest.split()[0]), "quote": line})
    return "Here is the list.\n```json\n" + json.dumps(out) + "\n```"


def pieces(text, size=6):
    return [text[i:i + size] for i in range(0, len(text), size)]


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _json(self, status, obj):
        data = json.dumps(obj).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path == "/health":
            self._json(200, {"status": "ok"})
        elif self.path == "/props":
            self._json(200, {
                "default_generation_settings": {"n_ctx": State.n_ctx},
                "chat_template_caps": {"reasoning_effort_levels": EFFORTS, "reasoning_effort_rejected": REJECTED},
                "is_sleeping": State.sleeping,
                "model_path": os.environ.get("FAKE_MODEL_PATH", ""),
            })
        elif self.path == "/slots":
            wake(self.path)
            self._json(200, [{"id": 0, "is_processing": State.busy}])
        elif self.path == "/_woke":
            self._json(200, {"sleeping": State.sleeping, "woke": State.woke})
        elif self.path == "/_requests":
            self._json(200, State.requests)
        elif self.path == "/_embedded":
            self._json(200, State.embedded)
        else:
            self._json(404, {"error": {"message": "not found"}})

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers.get("Content-Length") or 0)) or b"{}")
        if self.path == "/_sleep":
            State.sleeping, State.wake_s, State.woke = True, float(body.get("wake") or 0), []
            self._json(200, {})
            return
        wake(self.path)
        if self.path == "/apply-template":
            self._json(200, {"prompt": "".join(m.get("content") or "" for m in body.get("messages", []))})
            return
        if self.path == "/tokenize":
            self._json(200, {"tokens": [1] * (len(body.get("content") or "") // 3)})
            return
        if self.path == "/v1/embeddings":
            State.embedded.append(body.get("input"))
            self._json(200, {"data": [{"index": i, "embedding": embedding(text)}
                                      for i, text in enumerate(body.get("input") or [])]})
            return
        if self.path != "/v1/chat/completions":
            self._json(404, {"error": {"message": "not found"}})
            return
        State.requests.append(body)
        del State.requests[:-50]
        if body.get("reasoning_effort") in REJECTED:
            self._json(400, {"error": {"code": 400, "type": "invalid_request_error",
                                       "message": f"reasoning_effort \"{body['reasoning_effort']}\" is not supported "
                                                  "by the chat template"}})
            return
        if '"pattern"' in json.dumps(body.get("tools") or []):
            self._json(400, {"error": {"code": 400, "type": "invalid_request_error",
                                       "message": "failed to build a grammar from the tool parameters"}})
            return
        messages = body.get("messages", [])
        prompt_tokens = sum(len(m.get("content") or "") for m in messages) // 3
        if prompt_tokens > State.n_ctx:
            self._json(400, {"error": {
                "code": 400, "type": "exceed_context_size_error",
                "message": f"request ({prompt_tokens} tokens) exceeds the available context size ({State.n_ctx} tokens)",
                "n_prompt_tokens": prompt_tokens, "n_ctx": State.n_ctx,
            }})
            return
        last = next((m["content"] for m in reversed(messages) if m["role"] == "user"), "")
        effort = body.get("reasoning_effort")
        thinking = [] if effort == "none" else pieces("Let me think about this request. " * 4)
        delay = 0.01
        call = None
        results = 0  # search results since the last user message
        for m in reversed(messages):
            if m["role"] == "user":
                break
            results += m["role"] == "tool"
        wanted = 99 if "SEARCHFOREVER" in last else 2 if "SEARCHTWICE" in last else 1 if "SEARCH" in last else 0
        other = None  # a call of another tool: (name, arguments)
        if "RUNPY" in last:
            other = ("run_code", {"language": "python", "code": last.split("RUNPY", 1)[1].strip()})
        elif "RUNSH" in last:
            other = ("run_code", {"language": "bash", "code": last.split("RUNSH", 1)[1].strip()})
        elif "USESKILL" in last:
            other = ("load_skill", {"name": (last.split("USESKILL", 1)[1].split() or [""])[0]})
        elif "CALL " in last:
            name, _, arguments = last.split("CALL ", 1)[1].strip().partition(" ")
            other = (name, arguments.strip() or "{}")
        if body.get("tools") and other and not results:
            call = other
        elif body.get("tools") and results < wanted:
            rest = last.split("SEARCH", 1)[1]
            if rest[:1].isalpha():  # the TWICE or FOREVER of the keyword
                rest = rest.split(None, 1)[1] if len(rest.split(None, 1)) > 1 else ""
            call = ("web_search", {"query": (rest.strip() or "nothing")[:80] + (f" {results + 1}" if wanted > 1 else "")})
        if last.startswith(MEMORY_MARK):
            # asked what is worth remembering (memory_worker.py)
            answer = pieces(proposals(messages), 12)
            if any("MEMSLOW" in (m.get("content") or "") for m in messages[:-1]):
                delay = 0.2
            call = None
        elif last.startswith("This conversation is getting too long"):
            # asked for notes (compaction): say what was asked, so tests can tell
            if any("NONOTES" in (m.get("content") or "") for m in messages[:-1]):
                answer = pieces("no")
            else:
                focus = last.split("attention to: ", 1)[1] if "attention to: " in last else "none"
                again = "updated, " if "notes from an earlier shortening" in last else ""
                answer = pieces(f"## Goal\nNotes ({again}messages: {len(messages) - 1}, focus: {focus}, "
                                f"effort: {effort}, tool_choice: {body.get('tool_choice')}). " + "Kept detail. " * 6)
        elif call:
            # NARRATE: a line to the user before the call, as some models write one
            answer = pieces("Looking that up now.") if "NARRATE" in last else []
        elif results:
            what = "tool" if other else "search"
            answer = pieces(f"From the {what}: {messages[-1]['content'][:400 if other else 160]} (messages: {len(messages)})")
        elif "MATH" in last:
            answer = pieces(MATH, 9)
        elif "MARKDOWN" in last:
            answer = pieces(MARKDOWN, 9)
        elif "SLOW" in last:
            answer, delay = pieces("word " * 400, 5), 0.05
        elif "LOOP" in last:
            answer, delay = None, 0.05
        else:
            answer = pieces(f"You said: {last[:200]} (messages: {len(messages)}, effort: {effort})")

        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        State.busy = True
        started = time.time()
        sent = 0
        try:
            def send(obj):
                self.wfile.write(b"data: " + json.dumps(obj).encode() + b"\n\n")
                self.wfile.flush()

            def chunk(delta, finish=None, **extra):
                send({"choices": [{"index": 0, "delta": delta, "finish_reason": finish}], **extra})

            if body.get("return_progress"):
                for done in (0, prompt_tokens // 2, prompt_tokens):
                    chunk({}, prompt_progress={"total": prompt_tokens, "cache": 0, "processed": done, "time_ms": 1})
                    time.sleep(delay)
            chunk({"role": "assistant", "content": None})
            if "PAUSE" in last and not results:
                time.sleep(6)
            for piece in thinking:
                chunk({"reasoning_content": piece})
                sent += 1
                time.sleep(delay)
            if answer is None:
                while True:
                    chunk({"content": "again "})
                    sent += 1
                    time.sleep(delay)
            for piece in answer:
                chunk({"content": piece})
                sent += 1
                time.sleep(delay)
            if call:
                arguments = call[1] if isinstance(call[1], str) else json.dumps(call[1])
                chunk({"tool_calls": [{"index": 0, "id": "abc123", "type": "function",
                                       "function": {"name": call[0], "arguments": ""}}]})
                for piece in pieces(arguments, 7):
                    chunk({"tool_calls": [{"index": 0, "function": {"arguments": piece}}]})
                    sent += 1
            took = max(time.time() - started, 0.001)
            chunk({}, finish="tool_calls" if call else "stop", timings={
                "prompt_n": prompt_tokens, "prompt_per_second": 2000.0, "predicted_n": sent,
                "predicted_per_second": sent / took, "cache_n": 0,
            })
            if (body.get("stream_options") or {}).get("include_usage"):
                send({"choices": [], "usage": {
                    "prompt_tokens": prompt_tokens, "completion_tokens": sent, "total_tokens": prompt_tokens + sent,
                    "prompt_tokens_details": {"cached_tokens": 0},
                }})
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            State.busy = False


def main():
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8099
    if len(sys.argv) > 2:
        State.n_ctx = int(sys.argv[2])
    server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    server.daemon_threads = True
    print(f"fake llama-server on http://127.0.0.1:{port} (n_ctx {State.n_ctx})", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
