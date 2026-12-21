"""One question for the model that runs here, asked from outside a chat.

The model on the phone uses this when it wants the bigger one's help (its ask_desktop tool). The model is
given the question and nothing else: no instructions, no tools, no earlier messages. Nothing is stored.

The answer is produced by a worker thread and read through next(), so that the request that asked can send
a keep-alive while the model reads or thinks, and notices when the phone has gone away.
"""

import http.client
import json
import queue
import threading
import time

from .gen import FIRST_BYTE_TIMEOUT, THINK_TAGS, UpstreamError, _error_from

MAX_PROMPT_CHARS = 200_000


class Ask:
    """Events: {"t": "phase", "v": "switching" | "waking" | "prompt" | "thinking" | "answering"},
    {"t": "c", "d": a piece of the answer}, and last {"t": "end", "status": "done" | "stopped" | "error",
    "content", "error", "model", "stats"}."""

    def __init__(self, upstream, model, prompt, max_tokens, effort=None):
        self.upstream, self.model = upstream, model
        self.prompt, self.max_tokens, self.effort = prompt, max_tokens, effort
        self.events = queue.Queue()
        self.cancel = threading.Event()
        self.conn = None
        self.phase = None
        threading.Thread(target=self._run, daemon=True, name="ask").start()

    def next(self, timeout):
        """The next event, or None when there is none within `timeout` seconds."""
        try:
            return self.events.get(timeout=timeout)
        except queue.Empty:
            return None

    def stop(self):
        self.cancel.set()
        conn = self.conn
        if conn is not None:
            try:
                conn.sock and conn.sock.close()  # ends the read the worker is waiting in
            except OSError:
                pass

    def _phase(self, phase):
        if phase != self.phase:
            self.phase = phase
            self.events.put({"t": "phase", "v": phase})

    def _run(self):
        started = time.time()
        content, stats, status, error = [], {}, "done", None
        try:
            problem = self.model.gate(None, self.cancel, lambda: self._phase("switching"))
            if problem:
                raise UpstreamError(problem, "switching")
            if not self.cancel.is_set() and self.upstream.sleeping():
                self._phase("waking")
                self.upstream.wake(self.cancel)
            if not self.cancel.is_set():
                stats = self._stream(content)
        except UpstreamError as exc:
            status, error = "error", str(exc)
        except ConnectionRefusedError:
            status, error = "error", "The model is not running."
        except (OSError, http.client.HTTPException) as exc:
            status, error = "error", f"Lost the connection to the model ({type(exc).__name__})."
        except Exception as exc:  # noqa: BLE001 - the one who asked must always get an end
            status, error = "error", f"Unexpected error: {type(exc).__name__}: {exc}"
        if self.cancel.is_set():
            status, error = "stopped", None
        elif status == "done" and stats.get("finish") == "length":
            error = "The answer stopped at the length limit."
        stats["total_s"] = round(time.time() - started, 1)
        label = None
        try:
            label = self.model.status().get("model_label")
        except Exception:  # noqa: BLE001 - a name for the answer is not worth failing for
            pass
        self.events.put({"t": "end", "status": status, "error": error, "content": THINK_TAGS.sub("", "".join(content)).strip(),
                         "model": label, "stats": stats})

    def _stream(self, content):
        payload = {"messages": [{"role": "user", "content": self.prompt}], "stream": True,
                   "stream_options": {"include_usage": True}, "max_tokens": self.max_tokens}
        if self.effort:
            payload["reasoning_effort"] = self.effort
        conn = self.upstream.connect(timeout=FIRST_BYTE_TIMEOUT)
        self.conn = conn
        stats = {}
        try:
            conn.request("POST", "/v1/chat/completions", body=json.dumps(payload).encode(),
                         headers={"Content-Type": "application/json", "Accept": "text/event-stream"})
            resp = conn.getresponse()
            if resp.status != 200:
                raise _error_from(resp.read(256 * 1024), resp.status)
            self._phase("prompt")
            finish = None
            while not self.cancel.is_set():
                line = resp.readline(4 * 1024 * 1024)
                if not line:
                    if finish is None and not self.cancel.is_set():
                        raise UpstreamError("The model closed the connection before it finished.", "connection")
                    break
                line = line.strip()
                if line.startswith(b"error:"):
                    raise _error_from(line[6:].strip(), 500)
                if not line.startswith(b"data:"):
                    continue
                data = line[5:].strip()
                if data == b"[DONE]":
                    break
                try:
                    chunk = json.loads(data)
                except ValueError:
                    continue
                if "error" in chunk:
                    raise _error_from(data, 500)
                timings, usage = chunk.get("timings"), chunk.get("usage")
                if timings and timings.get("predicted_per_second"):
                    stats["tok_s"] = round(timings["predicted_per_second"], 1)
                if usage:
                    stats["prompt_tokens"], stats["completion_tokens"] = usage.get("prompt_tokens"), usage.get("completion_tokens")
                for choice in chunk.get("choices") or []:
                    delta = choice.get("delta") or {}
                    if delta.get("reasoning_content"):
                        self._phase("thinking")
                    text = delta.get("content")
                    if text:
                        self._phase("answering")
                        content.append(text)
                        self.events.put({"t": "c", "d": text})
                    if choice.get("finish_reason"):
                        finish = choice["finish_reason"]
            if finish:
                stats["finish"] = finish
            return stats
        except (OSError, http.client.HTTPException):
            if self.cancel.is_set():
                return stats
            raise
        finally:
            self.conn = None
            try:
                conn.close()
            except OSError:
                pass
