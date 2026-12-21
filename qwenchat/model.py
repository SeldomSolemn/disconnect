"""State of the model server, and starting, stopping or switching it through the launchers.

One model server runs at a time, on the upstream port. With "models" in the config there are several
models to choose from, each with its own launcher. A switch is one job at a time: it stops whatever
runs on the port, waits until that server is gone, starts the chosen model and waits until it answers.
If the chosen model does not come up, the one that ran before is started again. Two models never
share the graphics memory.
"""

import http.client
import json
import os
import shutil
import socket
import subprocess
import threading
import time
from pathlib import Path

# the launcher's modes by the context size they start the model with; a model in "models" can name its own
# ("contexts"), which come first
MODE_BY_CONTEXT = {32768: "short", 73728: "everyday", 145408: "desk", 131072: "full"}
EFFORT_ORDER = ("minimal", "low", "medium", "high", "xhigh", "max")  # thinking levels, the weakest first
OUTPUT_KEEP = 6000
READY_LIMIT = 300  # seconds a started model may take to answer /health before the start counts as failed
STOP_LIMIT = 45    # seconds the old server may take to leave the port
GATE_LIMIT = READY_LIMIT * 2 + STOP_LIMIT * 2 + 60  # how long a reply waits for a switch (with a fallback)


def read_vram():
    """(used_MiB, total_MiB) of the graphics card with the most memory, or None."""
    best = None
    for total_file in Path("/sys/class/drm").glob("card[0-9]*/device/mem_info_vram_total"):
        try:
            total = int(total_file.read_text())
            used = int((total_file.parent / "mem_info_vram_used").read_text())
        except (OSError, ValueError):
            continue
        if best is None or total > best[1]:
            best = (used, total)
    if best is None:
        return None
    return {"used": best[0] // 1048576, "total": best[1] // 1048576}


def server_vram(pids, proc=Path("/proc")):
    """MiB of graphics memory these processes hold, as the kernel's graphics drivers count it, or None.

    Each time a process opens the card it becomes a "client" with a count of its own (/proc/PID/fdinfo).
    The same client can show under several file descriptors, so each is counted once. Drivers that
    do not give the numbers (NVIDIA's own) leave nothing to add up: None.
    """
    seen, total, found = set(), 0, False
    for pid in pids:
        try:
            entries = list((proc / str(pid) / "fdinfo").iterdir())
        except OSError:
            continue
        for entry in entries:
            try:
                text = entry.read_text()
            except OSError:
                continue
            if "drm-client-id" not in text:
                continue
            fields = dict((key.strip(), value.strip()) for key, value in
                          (line.split(":", 1) for line in text.splitlines() if ":" in line))
            client = (fields.get("drm-pdev"), fields.get("drm-client-id"))
            if client in seen:
                continue
            seen.add(client)
            value = (fields.get("drm-resident-vram") or fields.get("drm-total-vram") or fields.get("drm-memory-vram") or "").split()
            if not value or not value[0].isdigit():
                continue
            unit = value[1].lower() if len(value) > 1 else ""
            total += int(value[0]) * {"kib": 1024, "mib": 1048576, "gib": 1073741824}.get(unit, 1)
            found = True
    return total // 1048576 if found else None


def llama_servers(port=None):
    """Process ids of the running llama-server processes; with a port, only those started for it."""
    found = []
    for proc in Path("/proc").iterdir():
        if not proc.name.isdigit():
            continue
        try:
            if (proc / "comm").read_text().strip() != "llama-server":
                continue
            args = [part.decode("utf-8", "replace") for part in (proc / "cmdline").read_bytes().split(b"\0")]
        except OSError:
            continue
        if port is not None and not any(args[i] == "--port" and args[i + 1] == str(port) for i in range(len(args) - 1)):
            continue
        found.append(int(proc.name))
    return sorted(found)


def fit_effort(wanted, levels, rejected, table=None):
    """The thinking level to ask a model for when the chat is set to `wanted`.

    Models differ in the levels they have, and a chat keeps its level when the model is switched.
    table: the model's "efforts" in the config, a level -> what this model is sent in its place.
    Without an entry there, a level the model's template refuses (llama-server answers such a request
    with an error) becomes the nearest one the model has, the stronger of two that are equally near.
    Everything else is sent as it is.
    """
    if not wanted:
        return wanted
    if table and wanted in table:
        return table[wanted]
    if wanted not in rejected or wanted not in EFFORT_ORDER:
        return wanted
    have = [level for level in levels if level in EFFORT_ORDER]
    if not have:
        return wanted
    at = EFFORT_ORDER.index(wanted)
    return min(have, key=lambda level: (abs(EFFORT_ORDER.index(level) - at), -EFFORT_ORDER.index(level)))


def _contexts(spec, modes):
    """{context size: mode} from a model's "contexts" ({mode: context size}) in the config."""
    out = {}
    given = spec.get("contexts")
    for mode, size in (given.items() if isinstance(given, dict) else ()):
        if str(mode) in modes and isinstance(size, int) and not isinstance(size, bool):
            out[size] = str(mode)
    return out


def _vram(spec, modes):
    """{mode: MiB} from a model's "vram" in the config: a number for every way it runs, or one for each mode.

    A model without modes has the one way to run, under the key "".
    """
    given = spec.get("vram")
    number = lambda value: isinstance(value, (int, float)) and not isinstance(value, bool) and value > 0  # noqa: E731
    if number(given):
        return {mode: int(given) for mode in (modes or [""])}
    if isinstance(given, dict):
        return {str(mode): int(size) for mode, size in given.items() if str(mode) in (modes or [""]) and number(size)}
    return {}


def model_list(cfg):
    """The models to choose from. Without "models" in the config: the one launcher and its modes."""
    models = cfg.get("models") or {}
    if not models:
        return [{"id": "default", "label": "", "launcher": cfg["launcher"], "modes": list(cfg["modes"]),
                 "default_mode": None, "match": "", "contexts": {}, "efforts": {}, "vram": {}}]
    out = []
    for key, spec in models.items():
        spec = spec or {}
        modes = [str(mode) for mode in spec.get("modes") or []]
        default = spec.get("default_mode")
        efforts = spec.get("efforts")
        out.append({
            "id": str(key),
            "label": str(spec.get("label") or key),
            "launcher": str(Path(spec.get("launcher") or cfg["launcher"]).expanduser()),
            "modes": modes,
            "default_mode": default if default in modes else (modes[0] if modes else None),
            # a piece of the model file's path that tells this model apart (llama-server /props model_path)
            "match": str(spec.get("match") or ""),
            # the context size each mode starts the model with, by which the running mode is told
            "contexts": _contexts(spec, modes),
            # thinking levels this model is sent another level for (fit_effort)
            "efforts": {str(level): str(sent) for level, sent in efforts.items() if sent}
                       if isinstance(efforts, dict) else {},
            # MiB of graphics memory each mode takes, as far as the config says; what is measured comes first
            "vram": _vram(spec, modes),
        })
    return out


class Model:
    def __init__(self, cfg, upstream):
        self.cfg = cfg
        self.upstream = upstream
        self.models = model_list(cfg)
        self.by_id = {m["id"]: m for m in self.models}
        self.lock = threading.Lock()
        self.switching = threading.Lock()  # held by the worker for the whole of a start, stop or switch
        self.job = None  # {"action", "model", "label", "mode", "phase", "started", "output", "running", "code", "error"}
        self.last = None  # (model id, mode) this gateway last started
        # What each model took of the graphics memory when it ran, measured from its server process:
        # {model id: {mode or "": [MiB at most in the run before, MiB at most in this run]}}. The larger
        # of the two is the estimate, so a new run that has not filled its context yet does not lower it.
        self.vram_file = Path(cfg["data_dir"]) / "vram.json" if cfg.get("data_dir") else None
        self.vram_seen = self._load_vram()
        self.vram_pids, self.vram_noted = None, set()  # the server processes being measured; (model, mode) noted for them
        self.vram_at, self.vram_held = 0.0, None  # when their memory was last read, and what they held

    # ---- which model ----------------------------------------------------------------------
    def _identify(self, props):
        if len(self.models) == 1:
            return self.models[0]["id"]
        path = str(props.get("model_path") or "").lower()
        if path:
            for m in self.models:
                if m["match"] and m["match"].lower() in path:
                    return m["id"]
            return None
        return self.last[0] if self.last else None

    def _all_modes(self):
        modes = []
        for m in self.models:
            modes += [mode for mode in m["modes"] if mode not in modes]
        return modes

    def models_view(self):
        return [{"id": m["id"], "label": m["label"], "modes": m["modes"], "default_mode": m["default_mode"],
                 "vram": self.vram_estimates(m)}
                for m in self.models]

    # ---- what a model takes of the graphics memory ------------------------------------------
    def _load_vram(self):
        try:
            data = json.loads(self.vram_file.read_text()) if self.vram_file else {}
        except (OSError, ValueError):
            return {}
        seen = {}
        for model, modes in (data.items() if isinstance(data, dict) else ()):
            for mode, pair in (modes.items() if isinstance(modes, dict) else ()):
                if isinstance(pair, list) and len(pair) == 2 and all(isinstance(n, int) and not isinstance(n, bool) for n in pair):
                    seen.setdefault(str(model), {})[str(mode)] = pair
        return seen

    def vram_estimates(self, spec):
        """{mode or "": MiB} for a model: what it took when it last ran, else what the config says."""
        out = dict(spec["vram"])
        with self.lock:  # another request may be noting a reading
            seen = {mode: list(pair) for mode, pair in self.vram_seen.get(spec["id"], {}).items()}
        for mode, pair in seen.items():
            if (mode in spec["modes"] or (not mode and not spec["modes"]) or spec["id"] == "default") and max(pair) > 0:
                out[mode] = max(pair)
        return out

    def _measure(self, pids, model, mode, settled):
        """MiB the model server holds right now, or None where the driver does not say. Read at most every
        few seconds. `settled`: the model is loaded and awake, so the figure counts as what this model takes."""
        pids = tuple(pids)
        with self.lock:
            now, fresh = time.time(), self.vram_pids != pids
            if not fresh and now - self.vram_at < 4:
                return self.vram_held
            self.vram_at, self.vram_pids = now, pids
        held = server_vram(pids)
        with self.lock:
            self.vram_held = held
            if fresh:
                self.vram_noted = set()
            if held and settled and model is not None:
                key = (model, mode or "")
                pair = self.vram_seen.setdefault(key[0], {}).setdefault(key[1], [0, 0])
                if key not in self.vram_noted:
                    # another run of this model in this mode: what the last one reached is kept beside it
                    self.vram_noted.add(key)
                    pair[0], pair[1] = pair[1], 0
                if held >= pair[1] + 16:  # a context filling up adds a few MiB at a time: not worth a write each
                    pair[1] = held
                    self._save_vram()
        return held

    def _save_vram(self):
        if not self.vram_file:
            return
        try:
            self.vram_file.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.vram_file.with_suffix(".tmp")
            tmp.write_text(json.dumps(self.vram_seen))
            os.replace(tmp, self.vram_file)
        except OSError:
            pass  # the estimate is then only kept while the gateway runs

    # ---- status ----------------------------------------------------------------------------
    def status(self, slots=False):
        """What the app shows about the model. `slots` also asks whether it is answering a request right now.

        Only /health and /props are asked as a matter of course: llama-server answers those without
        waking a model that sleeps and without counting them as use. /slots does both, so a client
        that polls the status would otherwise keep the model from ever going to sleep.
        """
        out = {"state": "down", "control": bool(self.cfg["model_control"]), "modes": self._all_modes(),
               "models": self.models_view(), "model": None}
        try:
            code, _ = self.upstream.get_json("/health", timeout=1.5)
            out["state"] = "ready" if code == 200 else "loading"
        except (OSError, http.client.HTTPException):
            self.upstream.forget_props()
        if out["state"] == "ready":
            props = self.upstream.props() or {}
            active = self._identify(props)
            out["model"] = active
            if active:
                out["model_label"] = self.by_id[active]["label"]
            settings = props.get("default_generation_settings") or {}
            n_ctx = settings.get("n_ctx")
            if n_ctx:
                out["n_ctx"] = n_ctx
                mode = (self.by_id[active]["contexts"].get(n_ctx) if active else None) or MODE_BY_CONTEXT.get(n_ctx)
                if active and mode not in self.by_id[active]["modes"]:
                    mode = None  # a model without modes that happens to have a mode's context size
                out["mode"] = mode
            caps = props.get("chat_template_caps") or {}
            levels = caps.get("reasoning_effort_levels")
            if isinstance(levels, list):
                out["efforts"] = [str(level) for level in levels]
            props = self.upstream.props(max_age=1.0) or props
            if props.get("is_sleeping"):
                out["sleeping"] = True  # unloaded after being idle; the next message loads it again
            elif slots:
                try:
                    code, slots = self.upstream.get_json("/slots", timeout=1.5)
                    if code == 200 and isinstance(slots, list):
                        out["busy"] = any(slot.get("is_processing") for slot in slots)
                except (OSError, http.client.HTTPException):
                    pass
        vram = read_vram()
        if vram:
            out["vram"] = vram
        pids = llama_servers(self.upstream.port)
        out["servers"] = len(pids)
        if pids and vram:
            # what stopping the model would give back, and the estimate for the next time it is started
            settled = out["state"] == "ready" and not out.get("sleeping")
            held = self._measure(pids, out.get("model"), out.get("mode"), settled)
            if held is not None:
                vram["model"] = held
                out["models"] = self.models_view()
        with self.lock:
            if self.job:
                job = dict(self.job)
                job["age"] = round(time.time() - job["started"])
                out["job"] = job
                if job["running"] and job["action"] in ("start", "switch"):
                    out["state"] = "starting"  # the old model may still answer while it is being stopped
                    out["switching"] = True
        return out

    def effort(self, wanted):
        """What a reply sends as its thinking level: the chat's, fitted to the model that runs (fit_effort)."""
        if not wanted:
            return wanted
        props = self.upstream.props() or {}
        caps = props.get("chat_template_caps") or {}
        active = self._identify(props)
        levels, rejected = caps.get("reasoning_effort_levels"), caps.get("reasoning_effort_rejected")
        return fit_effort(wanted, levels if isinstance(levels, list) else [],
                          rejected if isinstance(rejected, list) else [],
                          self.by_id[active]["efforts"] if active else None)

    def is_switching(self):
        with self.lock:
            return bool(self.job and self.job["running"])

    # ---- start / stop / switch -------------------------------------------------------------
    def _env(self):
        env = dict(os.environ)
        env["QWEN_STACK_NO_UI"] = "1"
        if self.upstream.port != 8081:
            env["QWEN_STACK_PORT"] = str(self.upstream.port)
        home_bin = str(Path.home() / ".local/bin")
        if home_bin not in env.get("PATH", "").split(":"):
            env["PATH"] = home_bin + ":" + env.get("PATH", "/usr/local/bin:/usr/bin:/bin")
        return env

    def _check(self, launchers):
        if not self.cfg["model_control"]:
            raise PermissionError("Starting and stopping the model from here is turned off.")
        for launcher in launchers:
            if not os.access(launcher, os.X_OK):
                raise FileNotFoundError("The launcher was not found.")
        if self.job and self.job["running"]:
            raise RuntimeError("The model is already being started, stopped or switched.")

    def resolve(self, model=None, mode=None):
        """(model id, mode) for a request that names a model, a mode or both."""
        if model is None:
            if mode is None:
                raise ValueError("Name a model or a mode.")
            match = next((m for m in self.models if mode in m["modes"]), None)
            if match is None:
                raise ValueError("Unknown mode.")
            return match["id"], mode
        if model not in self.by_id:
            raise ValueError("Unknown model.")
        spec = self.by_id[model]
        if mode is None:
            return model, spec["default_mode"]
        if mode not in spec["modes"]:
            raise ValueError("Unknown mode.")
        return model, mode

    def start(self, mode=None, replace=False, model=None):
        """Starts a model, stopping whatever runs on the port first. False when it already runs as asked.

        `replace` is still accepted from older clients; a running server is always stopped first.
        """
        target, mode = self.resolve(model, mode)
        with self.lock:
            self._check([m["launcher"] for m in self.models])
        st = self.status()
        if st.get("switching"):
            raise RuntimeError("The model is already being started, stopped or switched.")
        if st["state"] == "ready" and st.get("model") == target and (mode is None or st.get("mode") == mode):
            return False
        occupied = st["state"] != "down" or bool(llama_servers(self.upstream.port))
        previous = (st["model"], st.get("mode") or self.by_id[st["model"]]["default_mode"]) \
            if occupied and st.get("model") else None
        spec = self.by_id[target]
        with self.lock:
            self._check([m["launcher"] for m in self.models])
            self.job = {"action": "switch" if occupied else "start", "model": target, "label": spec["label"],
                        "mode": mode or spec["label"] or None, "phase": "stopping" if occupied else "starting",
                        "from": previous[0] if previous else None, "started": time.time(), "output": "",
                        "running": True, "code": None, "error": None}
            job = self.job
        threading.Thread(target=self._run_switch, args=(job, target, mode, previous, occupied),
                         name="model-switch", daemon=True).start()
        return True

    def stop(self):
        with self.lock:
            self._check([m["launcher"] for m in self.models])
            self.job = {"action": "stop", "model": None, "label": None, "mode": None, "phase": "stopping",
                        "from": None, "started": time.time(), "output": "", "running": True, "code": None,
                        "error": None}
            job = self.job
        threading.Thread(target=self._run_stop, args=(job,), name="model-stop", daemon=True).start()

    def _run_stop(self, job):
        with self.switching:
            code = 0
            try:
                error = self._stop_all(job)
                if error:
                    job["error"], code = error, 1
            except Exception as exc:  # noqa: BLE001 - the job must always end
                job["error"], code = f"{type(exc).__name__}: {exc}", 1
            self._finish(job, code)

    def _run_switch(self, job, target, mode, previous, occupied):
        with self.switching:
            code = 0
            try:
                error = self._stop_all(job) if occupied else None
                if error:
                    job["error"], code = error, 1  # the old server would not go: nothing new is started
                else:
                    self._phase(job, "starting")
                    error = self._start_one(job, target, mode)
                    if error:
                        code = 1
                        job["error"] = f"{self.by_id[target]['label'] or 'The model'} did not start: {error}"
                        self._append(job, f"\n{job['error']}\n")
                        self._stop_all(job)  # whatever is left of the failed start
                        if previous and previous != (target, mode):
                            self._phase(job, "restoring")
                            self._append(job, f"\ngoing back to {self.by_id[previous[0]]['label']}\n")
                            again = self._start_one(job, *previous)
                            if again:
                                job["error"] += f"; going back to {self.by_id[previous[0]]['label']} failed too: {again}"
                            else:
                                job["fell_back"] = previous[0]
            except Exception as exc:  # noqa: BLE001 - the job must always end
                job["error"], code = f"{type(exc).__name__}: {exc}", 1
            self._finish(job, code)

    def _start_one(self, job, model, mode):
        """Runs a model's launcher and waits until that model answers. None, or what went wrong."""
        spec = self.by_id[model]
        command = [spec["launcher"]] + ([f"--{mode}"] if mode else [])
        code = self._run(job, command, scope=True)
        if code != 0:
            return f"the launcher ended with code {code}"
        deadline = time.time() + READY_LIMIT
        while time.time() < deadline:
            try:
                status, _ = self.upstream.get_json("/health", timeout=1.5)
            except (OSError, http.client.HTTPException):
                status = None
            if status == 200:
                self.upstream.forget_props()
                found = self._identify(self.upstream.props(max_age=0) or {})
                if len(self.models) > 1 and found != model:
                    return "a different model answered on the port"
                self.last = (model, mode)
                return None
            if status is None and not llama_servers(self.upstream.port) and not self._port_open():
                return "the model server is not running"
            time.sleep(1)
        return f"it did not answer within {READY_LIMIT} seconds"

    def _port_open(self):
        try:
            socket.create_connection((self.upstream.host, self.upstream.port), timeout=0.5).close()
            return True
        except OSError:
            return False

    def _stop_all(self, job):
        """Stops whatever model server runs on the port, through every launcher. None, or what went wrong."""
        self._phase(job, "stopping")
        launchers = []
        for m in self.models:
            if m["launcher"] not in launchers:
                launchers.append(m["launcher"])
        for launcher in launchers:
            self._run(job, [launcher, "--stop"], scope=False)
        deadline = time.time() + STOP_LIMIT
        while llama_servers(self.upstream.port) or self._port_open():
            if time.time() > deadline:
                return f"a model server is still running on port {self.upstream.port}"
            time.sleep(0.5)
        self.upstream.forget_props()
        # the graphics memory is handed back a moment after the process ends; a launcher that measures
        # the free memory to choose its layout must not see the old model's share
        before, settle = None, time.time() + 10
        while time.time() < settle:
            vram = read_vram()
            used = vram["used"] if vram else None
            if used is None or used == before:
                break
            before = used
            time.sleep(0.7)
        return None

    def _phase(self, job, phase):
        with self.lock:
            job["phase"] = phase

    def _finish(self, job, code):
        self.upstream.forget_props()
        with self.lock:
            job["code"] = code
            job["running"] = False
            job["phase"] = "done" if code == 0 else "failed"

    # ---- replies wait for a switch ---------------------------------------------------------
    def gate(self, want=None, cancel=None, on_wait=None, limit=GATE_LIMIT):
        """Called by a reply before it asks the model anything. None, or the error the reply ends with.

        A reply that comes in during a switch waits for it. `want`: the model the reply asked for;
        when another one runs, the switch is started here.
        """
        if want is not None:
            if want not in self.by_id:
                return "There is no such model."
            st = self.status()
            if not st.get("switching") and (st["state"] != "ready" or st.get("model") != want):
                try:
                    self.start(model=want)
                except RuntimeError:
                    pass  # a switch is under way: wait for it below
                except (PermissionError, FileNotFoundError, ValueError) as exc:
                    return str(exc)
        deadline, waited = time.time() + limit, False
        while self.is_switching():
            if not waited:
                waited = True
                if on_wait:
                    on_wait()
            if cancel is not None and cancel.is_set():
                return None
            if time.time() > deadline:
                return "The model is still being switched. Try again in a moment."
            time.sleep(0.5)
        with self.lock:
            job = dict(self.job) if self.job else {}
        if want is not None:
            st = self.status()
            if st.get("model") != want:
                return job.get("error") or f"{self.by_id[want]['label']} is not running."
        elif waited and job.get("error") and not job.get("fell_back") and job.get("action") != "stop":
            return job["error"]
        return None

    # ---- running a launcher ----------------------------------------------------------------
    def _run(self, job, command, scope):
        # The launcher leaves llama-server running in the background. A systemd scope keeps that
        # server out of this service's process group, so restarting the gateway does not stop the model.
        if scope and shutil.which("systemd-run") and os.environ.get("XDG_RUNTIME_DIR"):
            unit = f"qwen-llama-{int(time.time())}"
            command = ["systemd-run", "--user", "--scope", "--quiet", "--collect", f"--unit={unit}", "--", *command]
        self._append(job, "$ " + " ".join(Path(command[0]).name if i == 0 else part for i, part in enumerate(command)) + "\n")
        try:
            proc = subprocess.Popen(
                command,
                stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                env=self._env(),
                start_new_session=True,
            )
        except OSError as exc:
            self._append(job, f"could not run the launcher: {exc}\n")
            return 127
        while True:
            chunk = proc.stdout.read1(4096)
            if not chunk:
                break
            self._append(job, chunk.decode("utf-8", "replace"))
        return proc.wait()

    def _append(self, job, text):
        with self.lock:
            job["output"] = (job["output"] + text)[-OUTPUT_KEEP:]
